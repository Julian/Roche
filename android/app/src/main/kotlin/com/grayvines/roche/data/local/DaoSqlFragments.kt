@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.model.IN_PROGRESS_MAX_PROGRESS
import com.grayvines.roche.model.IN_PROGRESS_MIN_PROGRESS

internal const val DEFAULT_FTS_SEARCH_LIMIT = 150
internal const val DEFAULT_EXTRA_SEARCH_LIMIT = 50

internal const val ACTIVE_ENTRY_WHERE = "COALESCE(e.mergedIntoId, '') = ''"

internal const val CONSUMED_LOG_EXISTS_EXPR =
    "EXISTS (SELECT 1 FROM consumption_log cl " +
        "WHERE cl.entryId = e.id AND cl.status = 'consumed')"

private const val UNABANDONED_STARTED_CL_E_EXPR =
    "(cl_e.status = 'started' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_ab " +
        "WHERE cl_ab.entryId = cl_e.entryId AND cl_ab.status = 'abandoned' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_ab.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl_e.ts)))"

private const val ACTIVE_STARTED_PREDICATE_ON_CL_E =
    "(cl_e.status = 'consumed' OR $UNABANDONED_STARTED_CL_E_EXPR)"

internal const val ALBUM_ENGAGED_TRACK_EXISTS_EXPR =
    "(e.kind = 'album' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_aab " +
        "WHERE cl_aab.entryId = e.id AND cl_aab.status = 'abandoned'" +
        ") AND EXISTS (" +
        "SELECT 1 FROM collection_entries ce_tr " +
        "INNER JOIN entries e_tr ON e_tr.id = ce_tr.entryId " +
        "INNER JOIN consumption_log cl_e ON cl_e.entryId = e_tr.id " +
        "WHERE ce_tr.collectionId = e.id " +
        "AND e_tr.kind = 'song' " +
        "AND COALESCE(e_tr.mergedIntoId, '') = '' " +
        "AND $ACTIVE_STARTED_PREDICATE_ON_CL_E" +
        "))"

internal const val ENGAGED_ENTRY_EXISTS_EXPR =
    "(EXISTS (SELECT 1 FROM consumption_log cl_e " +
        "WHERE cl_e.entryId = e.id AND $ACTIVE_STARTED_PREDICATE_ON_CL_E) " +
        "OR $ALBUM_ENGAGED_TRACK_EXISTS_EXPR)"

internal const val STARTED_ONLY_ENTRY_EXISTS_EXPR =
    "(NOT $CONSUMED_LOG_EXISTS_EXPR AND (" +
        "EXISTS (SELECT 1 FROM consumption_log cl_e " +
        "WHERE cl_e.entryId = e.id AND $UNABANDONED_STARTED_CL_E_EXPR) " +
        "OR $ALBUM_ENGAGED_TRACK_EXISTS_EXPR))"

private const val ENGAGED_CORE_IDS_UNION =
    "SELECT DISTINCT entryId FROM consumption_log WHERE status = 'consumed' " +
        "UNION " +
        "SELECT cl_e.entryId FROM consumption_log cl_e " +
        "WHERE $UNABANDONED_STARTED_CL_E_EXPR " +
        "UNION " +
        "SELECT e.id FROM entries e " +
        "WHERE e.kind = 'album' AND $ACTIVE_ENTRY_WHERE AND $ALBUM_ENGAGED_TRACK_EXISTS_EXPR "

internal const val ENGAGED_NO_COMPARED_IDS_CTE =
    "WITH engaged_ids(id) AS ($ENGAGED_CORE_IDS_UNION) "

internal const val ENGAGED_ENTRY_IDS_CTE =
    "WITH engaged_ids(id) AS (" +
        "$ENGAGED_CORE_IDS_UNION" +
        "UNION " +
        "SELECT value FROM json_each(COALESCE(:comparedJson, '[]'))" +
        ") "

internal const val ENGAGED_OR_COMPARED_EXPR =
    "($ENGAGED_ENTRY_EXISTS_EXPR OR " +
        "(:comparedJson IS NOT NULL AND e.id IN (SELECT value FROM json_each(:comparedJson))))"

internal const val UNENGAGED_ENTRY_PREDICATE =
    "(NOT $ENGAGED_ENTRY_EXISTS_EXPR AND " +
        "(:comparedJson IS NULL OR e.id NOT IN (SELECT value FROM json_each(:comparedJson))))"

internal const val LIST_STATUS_FILTER_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'engaged' AND $ENGAGED_OR_COMPARED_EXPR) " +
        "OR (:statusMode = 'consumed' AND $CONSUMED_LOG_EXISTS_EXPR) " +
        "OR (:statusMode = 'started' AND $STARTED_ONLY_ENTRY_EXISTS_EXPR) " +
        "OR (:statusMode = 'unengaged' AND $UNENGAGED_ENTRY_PREDICATE) " +
        "OR (:statusMode = 'not_finished' " +
        "AND ($UNENGAGED_ENTRY_PREDICATE OR $STARTED_ONLY_ENTRY_EXISTS_EXPR)) " +
        "OR (:statusMode = 'new_or_finished' " +
        "AND ($UNENGAGED_ENTRY_PREDICATE OR $CONSUMED_LOG_EXISTS_EXPR)))"

internal const val CATALOG_SEARCH_KINDS_IN =
    "('album', 'artist', 'movie', 'tv', 'book', 'game', 'song')"

internal const val NOT_SUBSCRIBED_FEED_WHERE =
    "NOT EXISTS (SELECT 1 FROM feed_sources fs_ex WHERE fs_ex.collectionId = e.id)"

internal const val ENTRY_SORT_TITLE_EXPR =
    "CASE " +
        "WHEN SUBSTR(LOWER(TRIM(e.title)), 1, 4) = 'the ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(e.title), 5))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(e.title), 5))) " +
        "WHEN SUBSTR(LOWER(TRIM(e.title)), 1, 3) = 'an ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(e.title), 4))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(e.title), 4))) " +
        "WHEN SUBSTR(LOWER(TRIM(e.title)), 1, 2) = 'a ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(e.title), 3))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(e.title), 3))) " +
        "ELSE LOWER(TRIM(e.title)) END"

private const val PARAM_SORT_TITLE_EXPR =
    "CASE " +
        "WHEN SUBSTR(LOWER(TRIM(:title)), 1, 4) = 'the ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(:title), 5))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(:title), 5))) " +
        "WHEN SUBSTR(LOWER(TRIM(:title)), 1, 3) = 'an ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(:title), 4))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(:title), 4))) " +
        "WHEN SUBSTR(LOWER(TRIM(:title)), 1, 2) = 'a ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(:title), 3))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(:title), 3))) " +
        "ELSE LOWER(TRIM(:title)) END"

internal const val BOARD_SORT_TITLE_EXPR =
    "CASE " +
        "WHEN SUBSTR(LOWER(TRIM(title)), 1, 4) = 'the ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(title), 5))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(title), 5))) " +
        "WHEN SUBSTR(LOWER(TRIM(title)), 1, 3) = 'an ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(title), 4))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(title), 4))) " +
        "WHEN SUBSTR(LOWER(TRIM(title)), 1, 2) = 'a ' " +
        "AND LENGTH(LTRIM(SUBSTR(TRIM(title), 3))) > 0 " +
        "THEN LOWER(LTRIM(SUBSTR(TRIM(title), 3))) " +
        "ELSE LOWER(TRIM(title)) END"

internal const val ENTRY_ORDER_BY_TITLE_ASC = "$ENTRY_SORT_TITLE_EXPR ASC, LOWER(e.title) ASC"

internal const val ENTRY_ORDER_BY_TITLE_DESC = "$ENTRY_SORT_TITLE_EXPR DESC, LOWER(e.title) DESC"

internal const val BOARD_ORDER_BY_TITLE_ASC = "$BOARD_SORT_TITLE_EXPR ASC, LOWER(title) ASC"

internal const val TITLE_ID_BEFORE_PREDICATE =
    "($ENTRY_SORT_TITLE_EXPR < $PARAM_SORT_TITLE_EXPR " +
        "OR ($ENTRY_SORT_TITLE_EXPR = $PARAM_SORT_TITLE_EXPR " +
        "AND (LOWER(e.title) < LOWER(:title) " +
        "OR (LOWER(e.title) = LOWER(:title) AND e.id < :id))))"

internal const val TITLE_ID_AFTER_PREDICATE =
    "($ENTRY_SORT_TITLE_EXPR > $PARAM_SORT_TITLE_EXPR " +
        "OR ($ENTRY_SORT_TITLE_EXPR = $PARAM_SORT_TITLE_EXPR " +
        "AND (LOWER(e.title) > LOWER(:title) " +
        "OR (LOWER(e.title) = LOWER(:title) AND e.id > :id))))"

internal const val EXCLUDED_ENTRY_IDS_PREDICATE =
    "(:excludedJson IS NULL OR e.id NOT IN (SELECT value FROM json_each(:excludedJson)))"

internal const val COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE =
    "(:excludedJson IS NULL OR ce.entryId NOT IN (SELECT value FROM json_each(:excludedJson)))"

internal const val SYSTEM_COLLECTION_IDS_SQL =
    "'$STARRED_COLLECTION_ID', '$UP_NEXT_COLLECTION_ID', '$WANT_TO_READ_COLLECTION_ID'"

private const val PRIMARY_FEED_ORDER_LIMIT =
    "WHERE ce_f.entryId = e.id ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1"

private const val PRIMARY_FEED_SOURCE_FROM =
    "FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId "

private const val PRIMARY_FEED_ENTRY_FROM =
    "${PRIMARY_FEED_SOURCE_FROM}INNER JOIN entries fe ON fe.id = fs_f.collectionId "

internal const val FEED_ID_SUBQUERY =
    "(SELECT ce_f.collectionId FROM collection_entries ce_f " +
        "LEFT JOIN collection_specs cs_f ON cs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "AND ce_f.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND (EXISTS (SELECT 1 FROM feed_sources fs_x WHERE fs_x.collectionId = ce_f.collectionId) " +
        "OR cs_f.role = 'feed' " +
        "OR (cs_f.collectionId IS NULL AND NOT EXISTS (" +
        "SELECT 1 FROM entries e_f WHERE e_f.id = ce_f.collectionId " +
        "AND e_f.kind NOT IN ('publication', 'podcast', 'channel', 'collection')" +
        "))) " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1)"

internal const val FEED_URL_SUBQUERY =
    "(SELECT fs_f.feedUrl $PRIMARY_FEED_SOURCE_FROM$PRIMARY_FEED_ORDER_LIMIT)"

internal const val FEED_TITLE_EXPR =
    "COALESCE((" +
        "SELECT COALESCE(NULLIF(fs_f.feedTitle, ''), NULLIF(fe.title, ''), fs_f.feedUrl) " +
        "$PRIMARY_FEED_ENTRY_FROM$PRIMARY_FEED_ORDER_LIMIT" +
        "), NULLIF(ec.fallbackFeedTitle, ''), 'Saved Link')"

internal const val FEED_THUMBNAIL_SUBQUERY =
    "(SELECT NULLIF(fe.thumbnailUrl, '') $PRIMARY_FEED_ENTRY_FROM$PRIMARY_FEED_ORDER_LIMIT)"

internal const val FEED_SITE_URL_SUBQUERY =
    "(SELECT NULLIF(fs_f.siteUrl, '') $PRIMARY_FEED_SOURCE_FROM$PRIMARY_FEED_ORDER_LIMIT)"

internal const val FEED_SHOWS_IN_INBOX_EXPR =
    "EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1)"

internal const val AUTHOR_SUBQUERY =
    "(SELECT GROUP_CONCAT(value, ', ') FROM json_each(" +
        "CASE WHEN json_valid(e.creatorsJson) THEN e.creatorsJson ELSE '[]' END))"

internal const val IS_FAVORITE_EXPR =
    "EXISTS (SELECT 1 FROM collection_entries ce_fav " +
        "WHERE ce_fav.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND ce_fav.entryId = e.id)"

internal const val SIMULCAST_RANK_WHEN_CLAUSES =
    "WHEN 'podcast_episode' THEN 0 " +
        "WHEN 'article' THEN 1 " +
        "WHEN 'paper' THEN 2 " +
        "WHEN 'video' THEN 3 " +
        "ELSE 4 END"

private const val ENTRY_E_SIMULCAST_RANK_SQL = "CASE e.kind $SIMULCAST_RANK_WHEN_CLAUSES"

internal const val ENTRY_SIB_SIMULCAST_RANK_SQL = "CASE e_sib.kind $SIMULCAST_RANK_WHEN_CLAUSES"

internal const val ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL =
    "(COALESCE(es_sib.inboxState, 'none') IN ('unread', 'dismissed') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "CROSS JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "CROSS JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_sib.id AND +fe_sfi.mergedIntoId IS NULL))"

private const val LINKED_LIVE_SIBLING_A_JOIN =
    "SELECT 1 FROM entry_links el_sa " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id "

private const val LINKED_LIVE_SIBLING_B_JOIN =
    "SELECT 1 FROM entry_links el_sb " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id "

private const val LINKED_LIVE_SIBLING_A_WHERE =
    "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND COALESCE(es_sib.inboxState, 'none') != 'deleted' "

private const val LINKED_LIVE_SIBLING_B_WHERE =
    "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND COALESCE(es_sib.inboxState, 'none') != 'deleted' "

private const val SIB_OUTRANKS_E_SQL =
    "($ENTRY_SIB_SIMULCAST_RANK_SQL < $ENTRY_E_SIMULCAST_RANK_SQL " +
        "OR ($ENTRY_SIB_SIMULCAST_RANK_SQL = $ENTRY_E_SIMULCAST_RANK_SQL AND e_sib.id < e.id))"

private const val SIB_CONTENT_TYPE_EXPR =
    "COALESCE(ec_sib.contentType, CASE e_sib.kind " +
        "WHEN 'video' THEN 'video' " +
        "WHEN 'paper' THEN 'paper' " +
        "WHEN 'podcast_episode' THEN 'audio' " +
        "ELSE 'article' END)"

internal const val ENTRY_SIB_HAS_AUDIO_EXPR =
    "(LOWER($SIB_CONTENT_TYPE_EXPR) IN ('audio', 'podcast') " +
        "OR (ec_sib.audioUrl IS NOT NULL AND TRIM(ec_sib.audioUrl) != '') " +
        "OR (LOWER(e_sib.kind) = 'podcast_episode' " +
        "AND ec_sib.videoUrl IS NOT NULL AND TRIM(ec_sib.videoUrl) != ''))"

internal const val ENTRY_SIB_HAS_VIDEO_EXPR =
    "(LOWER($SIB_CONTENT_TYPE_EXPR) = 'video' " +
        "OR LOWER(e_sib.kind) = 'video' " +
        "OR (ec_sib.videoUrl IS NOT NULL AND TRIM(ec_sib.videoUrl) != ''))"

internal const val ENTRY_SIB_HAS_PODCAST_EXPR = "(LOWER(e_sib.kind) = 'podcast_episode')"

internal const val ENTRY_SIB_HAS_ARTICLE_EXPR =
    "(LOWER($SIB_CONTENT_TYPE_EXPR) NOT IN ('pdf', 'paper', 'video', 'audio', 'podcast'))"

internal const val ENTRY_SIB_HAS_PAPER_EXPR = "(LOWER($SIB_CONTENT_TYPE_EXPR) IN ('pdf', 'paper'))"

internal const val IS_SHADOWED_IN_GLOBAL_INBOX_EXPR =
    "(EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL AND $SIB_OUTRANKS_E_SQL) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL AND $SIB_OUTRANKS_E_SQL))"

private const val E_PROGRESS_TS_SQL =
    "COALESCE(es.interactionUpdatedAt, es.readAt, e.publishedAt, e.createdAt)"

private const val SIB_PROGRESS_TS_SQL =
    "COALESCE(es_sib.interactionUpdatedAt, es_sib.readAt, e_sib.publishedAt, e_sib.createdAt)"

private const val SIB_OUTRANKS_E_IN_PROGRESS_SQL =
    "(es_sib.progress >= 0.02 AND es_sib.progress < 0.98 " +
        "AND ($SIB_PROGRESS_TS_SQL > $E_PROGRESS_TS_SQL " +
        "OR ($SIB_PROGRESS_TS_SQL = $E_PROGRESS_TS_SQL AND $SIB_OUTRANKS_E_SQL)))"

internal const val IS_SHADOWED_IN_PROGRESS_EXPR =
    "(EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $SIB_OUTRANKS_E_IN_PROGRESS_SQL) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $SIB_OUTRANKS_E_IN_PROGRESS_SQL))"

internal const val HAS_LINKED_AUDIO_EXPR =
    "(EXISTS (${LINKED_LIVE_SIBLING_A_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_A_WHERE AND $ENTRY_SIB_HAS_AUDIO_EXPR) " +
        "OR EXISTS (${LINKED_LIVE_SIBLING_B_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_B_WHERE AND $ENTRY_SIB_HAS_AUDIO_EXPR))"

internal const val HAS_LINKED_VIDEO_EXPR =
    "(EXISTS (${LINKED_LIVE_SIBLING_A_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_A_WHERE AND $ENTRY_SIB_HAS_VIDEO_EXPR) " +
        "OR EXISTS (${LINKED_LIVE_SIBLING_B_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_B_WHERE AND $ENTRY_SIB_HAS_VIDEO_EXPR))"

internal const val HAS_LINKED_PODCAST_EXPR =
    "(EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $ENTRY_SIB_HAS_PODCAST_EXPR) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $ENTRY_SIB_HAS_PODCAST_EXPR))"

internal const val HAS_LINKED_ARTICLE_EXPR =
    "(EXISTS (${LINKED_LIVE_SIBLING_A_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_A_WHERE AND $ENTRY_SIB_HAS_ARTICLE_EXPR) " +
        "OR EXISTS (${LINKED_LIVE_SIBLING_B_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_B_WHERE AND $ENTRY_SIB_HAS_ARTICLE_EXPR))"

internal const val HAS_LINKED_PAPER_EXPR =
    "(EXISTS (${LINKED_LIVE_SIBLING_A_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_A_WHERE AND $ENTRY_SIB_HAS_PAPER_EXPR) " +
        "OR EXISTS (${LINKED_LIVE_SIBLING_B_JOIN}LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "$LINKED_LIVE_SIBLING_B_WHERE AND $ENTRY_SIB_HAS_PAPER_EXPR))"

internal const val LINKED_COUNT_EXPR =
    "((SELECT COUNT(*) FROM entry_links el_ca " +
        "CROSS JOIN entries e_ca ON e_ca.id = el_ca.entry_b_id " +
        "LEFT JOIN entry_state es_ca ON es_ca.entryId = e_ca.id " +
        "WHERE el_ca.entry_a_id = e.id AND el_ca.status = 'linked' " +
        "AND +e_ca.mergedIntoId IS NULL AND COALESCE(es_ca.inboxState, 'none') != 'deleted') " +
        "+ (SELECT COUNT(*) FROM entry_links el_cb " +
        "CROSS JOIN entries e_cb ON e_cb.id = el_cb.entry_a_id " +
        "LEFT JOIN entry_state es_cb ON es_cb.entryId = e_cb.id " +
        "WHERE el_cb.entry_b_id = e.id AND el_cb.status = 'linked' " +
        "AND +e_cb.mergedIntoId IS NULL AND COALESCE(es_cb.inboxState, 'none') != 'deleted'))"

internal const val IS_SHADOWED_BY_NEWER_REBROADCAST_EXPR =
    "EXISTS (SELECT 1 FROM rebroadcast_links rl_sh " +
        "CROSS JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id " +
        "CROSS JOIN entry_state es_rl_sh ON es_rl_sh.entryId = e_rl_sh.id " +
        "WHERE rl_sh.original_entry_id = e.id AND rl_sh.status = 'linked' " +
        "AND +e_rl_sh.mergedIntoId IS NULL " +
        "AND es_rl_sh.inboxState IN ('unread', 'dismissed'))"

internal const val IS_REBROADCAST_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_ir " +
        "CROSS JOIN entries e_rl_ir ON e_rl_ir.id = rl_ir.original_entry_id " +
        "LEFT JOIN entry_state es_rl_ir ON es_rl_ir.entryId = e_rl_ir.id " +
        "WHERE rl_ir.rebroadcast_entry_id = e.id AND rl_ir.status = 'linked' " +
        "AND +e_rl_ir.mergedIntoId IS NULL AND COALESCE(es_rl_ir.inboxState, 'none') != 'deleted') " +
        "OR (EXISTS (SELECT 1 FROM rebroadcast_cues rc_ir " +
        "WHERE rc_ir.entry_id = e.id AND rc_ir.status = 'detected') " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_irg1 " +
        "CROSS JOIN entries e_rl_irg1 ON e_rl_irg1.id = rl_irg1.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_irg1 ON es_rl_irg1.entryId = e_rl_irg1.id " +
        "WHERE rl_irg1.original_entry_id = e.id AND rl_irg1.status = 'linked' " +
        "AND +e_rl_irg1.mergedIntoId IS NULL AND COALESCE(es_rl_irg1.inboxState, 'none') != 'deleted') " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_irg2 " +
        "CROSS JOIN entries e_rl_irg2 ON e_rl_irg2.id = rl_irg2.original_entry_id " +
        "LEFT JOIN entry_state es_rl_irg2 ON es_rl_irg2.entryId = e_rl_irg2.id " +
        "WHERE rl_irg2.rebroadcast_entry_id = e.id AND rl_irg2.status = 'linked' " +
        "AND +e_rl_irg2.mergedIntoId IS NULL AND COALESCE(es_rl_irg2.inboxState, 'none') != 'deleted')))"

internal const val IS_UPDATED_REBROADCAST_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_iu " +
        "CROSS JOIN entries e_rl_iu ON e_rl_iu.id = rl_iu.original_entry_id " +
        "LEFT JOIN entry_state es_rl_iu ON es_rl_iu.entryId = e_rl_iu.id " +
        "WHERE rl_iu.rebroadcast_entry_id = e.id AND rl_iu.status = 'linked' " +
        "AND rl_iu.has_updates != 0 AND +e_rl_iu.mergedIntoId IS NULL " +
        "AND COALESCE(es_rl_iu.inboxState, 'none') != 'deleted') " +
        "OR (EXISTS (SELECT 1 FROM rebroadcast_cues rc_iu " +
        "WHERE rc_iu.entry_id = e.id AND rc_iu.status = 'detected' AND rc_iu.has_updates != 0) " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_iug1 " +
        "CROSS JOIN entries e_rl_iug1 ON e_rl_iug1.id = rl_iug1.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_iug1 ON es_rl_iug1.entryId = e_rl_iug1.id " +
        "WHERE rl_iug1.original_entry_id = e.id AND rl_iug1.status = 'linked' " +
        "AND +e_rl_iug1.mergedIntoId IS NULL AND COALESCE(es_rl_iug1.inboxState, 'none') != 'deleted') " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_iug2 " +
        "CROSS JOIN entries e_rl_iug2 ON e_rl_iug2.id = rl_iug2.original_entry_id " +
        "LEFT JOIN entry_state es_rl_iug2 ON es_rl_iug2.entryId = e_rl_iug2.id " +
        "WHERE rl_iug2.rebroadcast_entry_id = e.id AND rl_iug2.status = 'linked' " +
        "AND +e_rl_iug2.mergedIntoId IS NULL AND COALESCE(es_rl_iug2.inboxState, 'none') != 'deleted')))"

internal const val EFFECTIVE_READ_PROGRESS_EXPR =
    "(CASE WHEN COALESCE(es.progress, 0.0) >= 1.0 THEN COALESCE(es.progress, 0.0) " +
        "ELSE COALESCE((SELECT rp.progress FROM (" +
        "SELECT COALESCE(es_rp1.progress, 0.0) AS progress, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es_rp1.interactionUpdatedAt), '')) AS ts, " +
        "e_rp1.id AS id FROM rebroadcast_links rl_rp1 " +
        "CROSS JOIN entries e_rp1 ON e_rp1.id = rl_rp1.rebroadcast_entry_id " +
        "CROSS JOIN entry_state es_rp1 ON es_rp1.entryId = e_rp1.id " +
        "WHERE rl_rp1.original_entry_id = e.id AND rl_rp1.status = 'linked' " +
        "AND rl_rp1.has_updates = 0 AND +e_rp1.mergedIntoId IS NULL " +
        "AND COALESCE(es_rp1.inboxState, 'none') != 'deleted' " +
        "AND COALESCE(es_rp1.progress, 0.0) > 0.0 AND COALESCE(es_rp1.progress, 0.0) < 1.0 " +
        "UNION ALL " +
        "SELECT COALESCE(es_rp2.progress, 0.0) AS progress, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es_rp2.interactionUpdatedAt), '')) AS ts, " +
        "e_rp2.id AS id FROM rebroadcast_links rl_rp2 " +
        "CROSS JOIN entries e_rp2 ON e_rp2.id = rl_rp2.original_entry_id " +
        "CROSS JOIN entry_state es_rp2 ON es_rp2.entryId = e_rp2.id " +
        "WHERE rl_rp2.rebroadcast_entry_id = e.id AND rl_rp2.status = 'linked' " +
        "AND rl_rp2.has_updates = 0 AND +e_rp2.mergedIntoId IS NULL " +
        "AND COALESCE(es_rp2.inboxState, 'none') != 'deleted' " +
        "AND COALESCE(es_rp2.progress, 0.0) > 0.0 AND COALESCE(es_rp2.progress, 0.0) < 1.0" +
        ") rp WHERE COALESCE(es.progress, 0.0) <= 0.0 OR (" +
        "(es.interactionUpdatedAt IS NULL OR TRIM(es.interactionUpdatedAt) = '') " +
        "AND (rp.ts IS NOT NULL OR rp.progress > COALESCE(es.progress, 0.0))" +
        ") OR (" +
        "es.interactionUpdatedAt IS NOT NULL AND TRIM(es.interactionUpdatedAt) != '' " +
        "AND rp.ts IS NOT NULL AND (" +
        "rp.ts > strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt) " +
        "OR (rp.ts = strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt) " +
        "AND rp.progress > COALESCE(es.progress, 0.0)))) " +
        "ORDER BY rp.ts DESC NULLS LAST, rp.progress DESC, rp.id ASC LIMIT 1), " +
        "COALESCE(es.progress, 0.0)) END)"

internal const val REBROADCAST_EDITION_COUNT_EXPR =
    "COALESCE(NULLIF((" +
        "(SELECT COUNT(*) FROM rebroadcast_links rl_c1 " +
        "CROSS JOIN entries e_rc1 ON e_rc1.id = rl_c1.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rc1 ON es_rc1.entryId = e_rc1.id " +
        "WHERE rl_c1.original_entry_id = e.id AND rl_c1.status = 'linked' " +
        "AND +e_rc1.mergedIntoId IS NULL AND COALESCE(es_rc1.inboxState, 'none') != 'deleted') " +
        "+ (SELECT COUNT(*) FROM rebroadcast_links rl_c2 " +
        "CROSS JOIN entries e_rc2 ON e_rc2.id = rl_c2.original_entry_id " +
        "LEFT JOIN entry_state es_rc2 ON es_rc2.entryId = e_rc2.id " +
        "WHERE rl_c2.rebroadcast_entry_id = e.id AND rl_c2.status = 'linked' " +
        "AND +e_rc2.mergedIntoId IS NULL AND COALESCE(es_rc2.inboxState, 'none') != 'deleted')" +
        "), 0) + 1, 0)"

private const val REBROADCAST_DISMISSED_FOR_E =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_nd " +
        "CROSS JOIN entries e_rl_nd ON e_rl_nd.id = rl_nd.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_nd ON es_rl_nd.entryId = e_rl_nd.id " +
        "WHERE rl_nd.original_entry_id = e.id AND rl_nd.status = 'linked' " +
        "AND +e_rl_nd.mergedIntoId IS NULL AND COALESCE(es_rl_nd.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rl_nd.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM entry_links el_nda " +
        "CROSS JOIN entries e_nds ON e_nds.id = el_nda.entry_b_id " +
        "LEFT JOIN entry_state es_nds ON es_nds.entryId = e_nds.id " +
        "WHERE el_nda.entry_a_id = e_rl_nd.id AND el_nda.status = 'linked' " +
        "AND +e_nds.mergedIntoId IS NULL AND es_nds.inboxState = 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_ndb " +
        "CROSS JOIN entries e_nds ON e_nds.id = el_ndb.entry_a_id " +
        "LEFT JOIN entry_state es_nds ON es_nds.entryId = e_nds.id " +
        "WHERE el_ndb.entry_b_id = e_rl_nd.id AND el_ndb.status = 'linked' " +
        "AND +e_nds.mergedIntoId IS NULL AND es_nds.inboxState = 'dismissed'))) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_od " +
        "CROSS JOIN entries e_rl_od ON e_rl_od.id = rl_od.original_entry_id " +
        "LEFT JOIN entry_state es_rl_od ON es_rl_od.entryId = e_rl_od.id " +
        "WHERE rl_od.rebroadcast_entry_id = e.id AND rl_od.status = 'linked' " +
        "AND rl_od.has_updates = 0 AND +e_rl_od.mergedIntoId IS NULL " +
        "AND COALESCE(es_rl_od.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rl_od.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM entry_links el_oda " +
        "CROSS JOIN entries e_ods ON e_ods.id = el_oda.entry_b_id " +
        "LEFT JOIN entry_state es_ods ON es_ods.entryId = e_ods.id " +
        "WHERE el_oda.entry_a_id = e_rl_od.id AND el_oda.status = 'linked' " +
        "AND +e_ods.mergedIntoId IS NULL AND es_ods.inboxState = 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_odb " +
        "CROSS JOIN entries e_ods ON e_ods.id = el_odb.entry_a_id " +
        "LEFT JOIN entry_state es_ods ON es_ods.entryId = e_ods.id " +
        "WHERE el_odb.entry_b_id = e_rl_od.id AND el_odb.status = 'linked' " +
        "AND +e_ods.mergedIntoId IS NULL AND es_ods.inboxState = 'dismissed'))))"

private const val REBROADCAST_DISMISSED_FOR_SIB =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_nd " +
        "CROSS JOIN entries e_rl_nd ON e_rl_nd.id = rl_nd.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_nd ON es_rl_nd.entryId = e_rl_nd.id " +
        "WHERE rl_nd.original_entry_id = e_sib.id AND rl_nd.status = 'linked' " +
        "AND +e_rl_nd.mergedIntoId IS NULL AND COALESCE(es_rl_nd.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rl_nd.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM entry_links el_nda " +
        "CROSS JOIN entries e_nds ON e_nds.id = el_nda.entry_b_id " +
        "LEFT JOIN entry_state es_nds ON es_nds.entryId = e_nds.id " +
        "WHERE el_nda.entry_a_id = e_rl_nd.id AND el_nda.status = 'linked' " +
        "AND +e_nds.mergedIntoId IS NULL AND es_nds.inboxState = 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_ndb " +
        "CROSS JOIN entries e_nds ON e_nds.id = el_ndb.entry_a_id " +
        "LEFT JOIN entry_state es_nds ON es_nds.entryId = e_nds.id " +
        "WHERE el_ndb.entry_b_id = e_rl_nd.id AND el_ndb.status = 'linked' " +
        "AND +e_nds.mergedIntoId IS NULL AND es_nds.inboxState = 'dismissed'))) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_od " +
        "CROSS JOIN entries e_rl_od ON e_rl_od.id = rl_od.original_entry_id " +
        "LEFT JOIN entry_state es_rl_od ON es_rl_od.entryId = e_rl_od.id " +
        "WHERE rl_od.rebroadcast_entry_id = e_sib.id AND rl_od.status = 'linked' " +
        "AND rl_od.has_updates = 0 AND +e_rl_od.mergedIntoId IS NULL " +
        "AND COALESCE(es_rl_od.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rl_od.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM entry_links el_oda " +
        "CROSS JOIN entries e_ods ON e_ods.id = el_oda.entry_b_id " +
        "LEFT JOIN entry_state es_ods ON es_ods.entryId = e_ods.id " +
        "WHERE el_oda.entry_a_id = e_rl_od.id AND el_oda.status = 'linked' " +
        "AND +e_ods.mergedIntoId IS NULL AND es_ods.inboxState = 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_odb " +
        "CROSS JOIN entries e_ods ON e_ods.id = el_odb.entry_a_id " +
        "LEFT JOIN entry_state es_ods ON es_ods.entryId = e_ods.id " +
        "WHERE el_odb.entry_b_id = e_rl_od.id AND el_odb.status = 'linked' " +
        "AND +e_ods.mergedIntoId IS NULL AND es_ods.inboxState = 'dismissed'))))"

internal const val IS_GROUP_DISMISSED_ES_EXPR =
    "(COALESCE(es.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND (es_sib.inboxState = 'dismissed' OR $REBROADCAST_DISMISSED_FOR_SIB)) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND (es_sib.inboxState = 'dismissed' OR $REBROADCAST_DISMISSED_FOR_SIB)) " +
        "OR $REBROADCAST_DISMISSED_FOR_E)"

private const val REBROADCAST_CONSUMED_FOR_E =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_nc " +
        "CROSS JOIN entries e_rl_nc ON e_rl_nc.id = rl_nc.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_nc ON es_rl_nc.entryId = e_rl_nc.id " +
        "WHERE rl_nc.original_entry_id = e.id AND rl_nc.status = 'linked' " +
        "AND +e_rl_nc.mergedIntoId IS NULL AND COALESCE(es_rl_nc.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_rnc " +
        "WHERE cl_rnc.entryId = e_rl_nc.id AND cl_rnc.status = 'consumed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rnca " +
        "CROSS JOIN entries e_rncs ON e_rncs.id = el_rnca.entry_b_id " +
        "LEFT JOIN entry_state es_rncs ON es_rncs.entryId = e_rncs.id " +
        "WHERE el_rnca.entry_a_id = e_rl_nc.id AND el_rnca.status = 'linked' " +
        "AND +e_rncs.mergedIntoId IS NULL AND COALESCE(es_rncs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rncs " +
        "WHERE cl_rncs.entryId = e_rncs.id AND cl_rncs.status = 'consumed')) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rncb " +
        "CROSS JOIN entries e_rncs ON e_rncs.id = el_rncb.entry_a_id " +
        "LEFT JOIN entry_state es_rncs ON es_rncs.entryId = e_rncs.id " +
        "WHERE el_rncb.entry_b_id = e_rl_nc.id AND el_rncb.status = 'linked' " +
        "AND +e_rncs.mergedIntoId IS NULL AND COALESCE(es_rncs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rncs " +
        "WHERE cl_rncs.entryId = e_rncs.id AND cl_rncs.status = 'consumed')))) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_oc " +
        "CROSS JOIN entries e_rl_oc ON e_rl_oc.id = rl_oc.original_entry_id " +
        "LEFT JOIN entry_state es_rl_oc ON es_rl_oc.entryId = e_rl_oc.id " +
        "WHERE rl_oc.rebroadcast_entry_id = e.id AND rl_oc.status = 'linked' " +
        "AND rl_oc.has_updates = 0 AND +e_rl_oc.mergedIntoId IS NULL " +
        "AND COALESCE(es_rl_oc.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_roc " +
        "WHERE cl_roc.entryId = e_rl_oc.id AND cl_roc.status = 'consumed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_roca " +
        "CROSS JOIN entries e_rocs ON e_rocs.id = el_roca.entry_b_id " +
        "LEFT JOIN entry_state es_rocs ON es_rocs.entryId = e_rocs.id " +
        "WHERE el_roca.entry_a_id = e_rl_oc.id AND el_roca.status = 'linked' " +
        "AND +e_rocs.mergedIntoId IS NULL AND COALESCE(es_rocs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rocs " +
        "WHERE cl_rocs.entryId = e_rocs.id AND cl_rocs.status = 'consumed')) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rocb " +
        "CROSS JOIN entries e_rocs ON e_rocs.id = el_rocb.entry_a_id " +
        "LEFT JOIN entry_state es_rocs ON es_rocs.entryId = e_rocs.id " +
        "WHERE el_rocb.entry_b_id = e_rl_oc.id AND el_rocb.status = 'linked' " +
        "AND +e_rocs.mergedIntoId IS NULL AND COALESCE(es_rocs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rocs " +
        "WHERE cl_rocs.entryId = e_rocs.id AND cl_rocs.status = 'consumed')))))"

private const val REBROADCAST_CONSUMED_FOR_SIB =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_nc " +
        "CROSS JOIN entries e_rl_nc ON e_rl_nc.id = rl_nc.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rl_nc ON es_rl_nc.entryId = e_rl_nc.id " +
        "WHERE rl_nc.original_entry_id = e_sib.id AND rl_nc.status = 'linked' " +
        "AND +e_rl_nc.mergedIntoId IS NULL AND COALESCE(es_rl_nc.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_rnc " +
        "WHERE cl_rnc.entryId = e_rl_nc.id AND cl_rnc.status = 'consumed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rnca " +
        "CROSS JOIN entries e_rncs ON e_rncs.id = el_rnca.entry_b_id " +
        "LEFT JOIN entry_state es_rncs ON es_rncs.entryId = e_rncs.id " +
        "WHERE el_rnca.entry_a_id = e_rl_nc.id AND el_rnca.status = 'linked' " +
        "AND +e_rncs.mergedIntoId IS NULL AND COALESCE(es_rncs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rncs " +
        "WHERE cl_rncs.entryId = e_rncs.id AND cl_rncs.status = 'consumed')) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rncb " +
        "CROSS JOIN entries e_rncs ON e_rncs.id = el_rncb.entry_a_id " +
        "LEFT JOIN entry_state es_rncs ON es_rncs.entryId = e_rncs.id " +
        "WHERE el_rncb.entry_b_id = e_rl_nc.id AND el_rncb.status = 'linked' " +
        "AND +e_rncs.mergedIntoId IS NULL AND COALESCE(es_rncs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rncs " +
        "WHERE cl_rncs.entryId = e_rncs.id AND cl_rncs.status = 'consumed')))) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_oc " +
        "CROSS JOIN entries e_rl_oc ON e_rl_oc.id = rl_oc.original_entry_id " +
        "LEFT JOIN entry_state es_rl_oc ON es_rl_oc.entryId = e_rl_oc.id " +
        "WHERE rl_oc.rebroadcast_entry_id = e_sib.id AND rl_oc.status = 'linked' " +
        "AND rl_oc.has_updates = 0 AND +e_rl_oc.mergedIntoId IS NULL " +
        "AND COALESCE(es_rl_oc.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_roc " +
        "WHERE cl_roc.entryId = e_rl_oc.id AND cl_roc.status = 'consumed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_roca " +
        "CROSS JOIN entries e_rocs ON e_rocs.id = el_roca.entry_b_id " +
        "LEFT JOIN entry_state es_rocs ON es_rocs.entryId = e_rocs.id " +
        "WHERE el_roca.entry_a_id = e_rl_oc.id AND el_roca.status = 'linked' " +
        "AND +e_rocs.mergedIntoId IS NULL AND COALESCE(es_rocs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rocs " +
        "WHERE cl_rocs.entryId = e_rocs.id AND cl_rocs.status = 'consumed')) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_rocb " +
        "CROSS JOIN entries e_rocs ON e_rocs.id = el_rocb.entry_a_id " +
        "LEFT JOIN entry_state es_rocs ON es_rocs.entryId = e_rocs.id " +
        "WHERE el_rocb.entry_b_id = e_rl_oc.id AND el_rocb.status = 'linked' " +
        "AND +e_rocs.mergedIntoId IS NULL AND COALESCE(es_rocs.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_rocs " +
        "WHERE cl_rocs.entryId = e_rocs.id AND cl_rocs.status = 'consumed')))))"

internal const val IS_FINISHED_EXPR =
    "(EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = e.id AND cl_fin.status = 'consumed') " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_fins " +
        "WHERE cl_fins.entryId = e_sib.id AND cl_fins.status = 'consumed') " +
        "OR $REBROADCAST_CONSUMED_FOR_SIB)) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND (EXISTS (SELECT 1 FROM consumption_log cl_fins " +
        "WHERE cl_fins.entryId = e_sib.id AND cl_fins.status = 'consumed') " +
        "OR $REBROADCAST_CONSUMED_FOR_SIB)) " +
        "OR $REBROADCAST_CONSUMED_FOR_E)"

private const val ACTIVE_STARTED_LOG_FOR_E_EXPR =
    "EXISTS (SELECT 1 FROM consumption_log cl_st " +
        "WHERE cl_st.entryId = e.id AND cl_st.status = 'started' " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_term " +
        "WHERE cl_term.entryId = cl_st.entryId " +
        "AND cl_term.status IN ('consumed', 'abandoned') " +
        "AND COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_term.ts), cl_term.ts) >= " +
        "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_st.ts), cl_st.ts)))"

private const val ACTIVE_STARTED_LOG_FOR_SIB_EXPR =
    "EXISTS (SELECT 1 FROM consumption_log cl_st " +
        "WHERE cl_st.entryId = e_sib.id AND cl_st.status = 'started' " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_term " +
        "WHERE cl_term.entryId = cl_st.entryId " +
        "AND cl_term.status IN ('consumed', 'abandoned') " +
        "AND COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_term.ts), cl_term.ts) >= " +
        "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_st.ts), cl_st.ts)))"

private const val IS_SELF_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR =
    "((COALESCE(es.progress, 0.0) >= $IN_PROGRESS_MIN_PROGRESS " +
        "AND COALESCE(es.progress, 0.0) < $IN_PROGRESS_MAX_PROGRESS) " +
        "OR $ACTIVE_STARTED_LOG_FOR_E_EXPR " +
        "OR EXISTS (SELECT 1 FROM collection_entries ce_up " +
        "WHERE ce_up.collectionId = '$UP_NEXT_COLLECTION_ID' AND ce_up.entryId = e.id))"

private const val IS_SIB_PROTECTED_FROM_BATCH_DISMISS_EXPR =
    "((COALESCE(es_sib.progress, 0.0) >= $IN_PROGRESS_MIN_PROGRESS " +
        "AND COALESCE(es_sib.progress, 0.0) < $IN_PROGRESS_MAX_PROGRESS) " +
        "OR $ACTIVE_STARTED_LOG_FOR_SIB_EXPR " +
        "OR EXISTS (SELECT 1 FROM collection_entries ce_up " +
        "WHERE ce_up.collectionId = '$UP_NEXT_COLLECTION_ID' AND ce_up.entryId = e_sib.id))"

private const val IS_REBROADCAST_PEER_PROTECTED_ES_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_pr1 " +
        "CROSS JOIN entries e_pr1 ON e_pr1.id = rl_pr1.original_entry_id " +
        "LEFT JOIN entry_state es_pr1 ON es_pr1.entryId = e_pr1.id " +
        "WHERE rl_pr1.rebroadcast_entry_id = e.id AND rl_pr1.status = 'linked' " +
        "AND +e_pr1.mergedIntoId IS NULL AND COALESCE(es_pr1.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM collection_entries ce_up1 " +
        "WHERE ce_up1.collectionId = '$UP_NEXT_COLLECTION_ID' AND ce_up1.entryId = e_pr1.id) " +
        "OR (COALESCE(es_pr1.inboxState, 'none') != 'dismissed' AND (" +
        "(COALESCE(es_pr1.progress, 0.0) >= $IN_PROGRESS_MIN_PROGRESS " +
        "AND COALESCE(es_pr1.progress, 0.0) < $IN_PROGRESS_MAX_PROGRESS) " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_st1 " +
        "WHERE cl_st1.entryId = e_pr1.id AND cl_st1.status = 'started' " +
        "AND NOT EXISTS (SELECT 1 FROM consumption_log cl_t1 " +
        "WHERE cl_t1.entryId = cl_st1.entryId AND cl_t1.status IN ('consumed', 'abandoned') " +
        "AND COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_t1.ts), cl_t1.ts) >= " +
        "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_st1.ts), cl_st1.ts))))))) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_pr2 " +
        "CROSS JOIN entries e_pr2 ON e_pr2.id = rl_pr2.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_pr2 ON es_pr2.entryId = e_pr2.id " +
        "WHERE rl_pr2.original_entry_id = e.id AND rl_pr2.status = 'linked' " +
        "AND rl_pr2.has_updates = 0 AND +e_pr2.mergedIntoId IS NULL " +
        "AND COALESCE(es_pr2.inboxState, 'none') != 'deleted' " +
        "AND (EXISTS (SELECT 1 FROM collection_entries ce_up2 " +
        "WHERE ce_up2.collectionId = '$UP_NEXT_COLLECTION_ID' AND ce_up2.entryId = e_pr2.id) " +
        "OR (COALESCE(es_pr2.progress, 0.0) >= $IN_PROGRESS_MIN_PROGRESS " +
        "AND COALESCE(es_pr2.progress, 0.0) < $IN_PROGRESS_MAX_PROGRESS) " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_st2 " +
        "WHERE cl_st2.entryId = e_pr2.id AND cl_st2.status = 'started' " +
        "AND NOT EXISTS (SELECT 1 FROM consumption_log cl_t2 " +
        "WHERE cl_t2.entryId = cl_st2.entryId AND cl_t2.status IN ('consumed', 'abandoned') " +
        "AND COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_t2.ts), cl_t2.ts) >= " +
        "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_st2.ts), cl_st2.ts))))))"

internal const val IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR =
    "($IS_SELF_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $IS_SIB_PROTECTED_FROM_BATCH_DISMISS_EXPR) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $IS_SIB_PROTECTED_FROM_BATCH_DISMISS_EXPR) " +
        "OR $IS_REBROADCAST_PEER_PROTECTED_ES_EXPR)"

internal const val ENTRY_EFFECTIVE_TS_NORM_EXPR =
    "COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.publishedAt), '')), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.createdAt), '')))"

internal const val OLDER_THAN_CUTOFF_PREDICATE =
    "(:cutoffIso IS NULL " +
        "OR $ENTRY_EFFECTIVE_TS_NORM_EXPR < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoffIso))"

internal const val HACKER_NEWS_ID_SUBQUERY =
    "(SELECT ei_hn.value FROM entry_identifiers ei_hn " +
        "WHERE ei_hn.entryId = e.id AND ei_hn.scheme = 'hacker_news' " +
        "ORDER BY ei_hn.value ASC LIMIT 1)"

private const val DISMISSED_OR_READ_NON_WANT_ES_EXPR =
    "(es.inboxState = 'dismissed' " +
        "OR (COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_wtr " +
        "LEFT JOIN collection_specs cs_wtr ON cs_wtr.collectionId = ce_wtr.collectionId " +
        "WHERE ce_wtr.entryId = es.entryId " +
        "AND (ce_wtr.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_wtr.role, '')) = 'want'))))"

internal const val READ_NON_WANT_ARCHIVED_E_EXPR =
    "(COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_wtr " +
        "LEFT JOIN collection_specs cs_wtr ON cs_wtr.collectionId = ce_wtr.collectionId " +
        "WHERE ce_wtr.entryId = e.id " +
        "AND (ce_wtr.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_wtr.role, '')) = 'want')))"

internal const val IS_ARCHIVED_ES_EXPR =
    "($IS_GROUP_DISMISSED_ES_EXPR OR $READ_NON_WANT_ARCHIVED_E_EXPR)"

internal const val VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS =
    "EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "CROSS JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "CROSS JOIN entries fe_fi ON fe_fi.id = fs_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1 AND +fe_fi.mergedIntoId IS NULL)"

internal const val VISIBLE_IN_FEED_INBOX_WHERE =
    "COALESCE(es.inboxState, 'none') IN ('unread', 'dismissed') " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS"

internal const val STATUS_EXPR = "CASE WHEN $IS_ARCHIVED_ES_EXPR THEN 'archived' ELSE 'unread' END"

internal const val CONTENT_TYPE_EXPR =
    "COALESCE(ec.contentType, CASE e.kind " +
        "WHEN 'video' THEN 'video' " +
        "WHEN 'paper' THEN 'paper' " +
        "WHEN 'podcast_episode' THEN 'audio' " +
        "ELSE 'article' END)"

internal const val INBOX_FORMAT_FILTER_PREDICATE =
    "(:formatMode = 'all' " +
        "OR (:formatMode = 'articles' AND (" +
        "LOWER($CONTENT_TYPE_EXPR) NOT IN ('pdf', 'paper', 'video', 'audio', 'podcast') " +
        "OR $HAS_LINKED_ARTICLE_EXPR)) " +
        "OR (:formatMode = 'papers' AND (" +
        "LOWER($CONTENT_TYPE_EXPR) IN ('pdf', 'paper') OR $HAS_LINKED_PAPER_EXPR)) " +
        "OR (:formatMode = 'videos' AND (" +
        "LOWER($CONTENT_TYPE_EXPR) = 'video' OR $HAS_LINKED_VIDEO_EXPR)) " +
        "OR (:formatMode = 'podcasts' AND (" +
        "LOWER(e.kind) = 'podcast_episode' OR $HAS_LINKED_PODCAST_EXPR)) " +
        "OR (:formatMode = 'audio' AND (" +
        "LOWER($CONTENT_TYPE_EXPR) IN ('audio', 'podcast') " +
        "OR (ec.audioUrl IS NOT NULL AND TRIM(ec.audioUrl) != '') " +
        "OR (LOWER(e.kind) = 'podcast_episode' " +
        "AND ec.videoUrl IS NOT NULL AND TRIM(ec.videoUrl) != '') " +
        "OR $HAS_LINKED_AUDIO_EXPR)))"

internal const val INBOX_ORDER_BY_DESC =
    "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.id DESC"

internal const val IS_LIVE_ITEM_WHERE =
    "+e.mergedIntoId IS NULL " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (es.inboxState IN ('unread', 'dismissed') " +
        "OR ec.entryId IS NOT NULL " +
        "OR (e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e.id AND cs_li.role IN ('want', 'list'))))"

internal const val IS_LIVE_ITEM_EXISTS_EC_WHERE =
    "+e.mergedIntoId IS NULL " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (es.inboxState IN ('unread', 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_content ec_li WHERE ec_li.entryId = e.id) " +
        "OR (e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e.id AND cs_li.role IN ('want', 'list'))))"

internal const val INBOX_FROM_WHERE =
    "FROM entries e " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE $IS_LIVE_ITEM_WHERE"

internal const val LIVE_INBOX_IDS_CTE_BODY =
    "live_inbox_ids(id) AS (" +
        "SELECT entryId FROM entry_state WHERE inboxState IN ('unread', 'dismissed') " +
        "UNION " +
        "SELECT entryId FROM entry_content " +
        "UNION " +
        "SELECT e_r.id FROM collection_specs cs_li " +
        "CROSS JOIN collection_entries ce_li ON ce_li.collectionId = cs_li.collectionId " +
        "CROSS JOIN entries e_r ON e_r.id = ce_li.entryId " +
        "WHERE cs_li.role IN ('want', 'list') " +
        "AND +e_r.mergedIntoId IS NULL " +
        "AND e_r.kind IN ('article', 'paper', 'video', 'podcast_episode')" +
        ")"

internal const val LIVE_INBOX_IDS_CTE = "WITH $LIVE_INBOX_IDS_CTE_BODY "

internal const val INBOX_CTE_FROM_WHERE =
    "FROM live_inbox_ids l " +
        "CROSS JOIN entries e ON e.id = l.id " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE +e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"

private const val INBOX_COMMON_LEAD_COLUMNS =
    "SELECT e.id AS id, " +
        "$FEED_ID_SUBQUERY AS feedId, " +
        "$FEED_TITLE_EXPR AS feedTitle, " +
        "e.title AS title, " +
        "COALESCE(e.url, '') AS url, " +
        "$AUTHOR_SUBQUERY AS author, "

private const val INBOX_COMMON_TAIL_COLUMNS =
    "$CONTENT_TYPE_EXPR AS contentType, " +
        "$STATUS_EXPR AS status, " +
        "$IS_FAVORITE_EXPR AS isFavorite, " +
        "COALESCE(es.isCachedOffline, 0) AS isCachedOffline, " +
        "e.publishedAt AS publishedAt, " +
        "e.createdAt AS createdAt, " +
        "$EFFECTIVE_READ_PROGRESS_EXPR AS readProgress, " +
        "ec.thumbnailMediaId AS thumbnailMediaId, " +
        "ec.duration AS duration, " +
        "es.readAt AS readAt, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "$FEED_URL_SUBQUERY AS feedUrl, " +
        "es.interactionUpdatedAt AS interactionUpdatedAt, " +
        "ec.audioUrl AS audioUrl, " +
        "ec.videoUrl AS videoUrl, " +
        "COALESCE(es.inboxState, 'none') AS inboxState, " +
        "e.kind AS entryKind, " +
        "$IS_FINISHED_EXPR AS isFinished, " +
        "e.metadataJson AS metadataJson, " +
        "$HACKER_NEWS_ID_SUBQUERY AS hackerNewsId, " +
        "e.releaseYear AS releaseYear, " +
        "$FEED_THUMBNAIL_SUBQUERY AS feedThumbnailUrl, " +
        "$FEED_SITE_URL_SUBQUERY AS feedSiteUrl, " +
        "$FEED_SHOWS_IN_INBOX_EXPR AS feedShowsInInbox, " +
        "$LINKED_COUNT_EXPR AS linkedCount, " +
        "$HAS_LINKED_AUDIO_EXPR AS hasLinkedAudio, " +
        "$HAS_LINKED_VIDEO_EXPR AS hasLinkedVideo, " +
        "$HAS_LINKED_PODCAST_EXPR AS hasLinkedPodcast, " +
        "$HAS_LINKED_ARTICLE_EXPR AS hasLinkedArticle, " +
        "$HAS_LINKED_PAPER_EXPR AS hasLinkedPaper, " +
        "$IS_SHADOWED_IN_GLOBAL_INBOX_EXPR AS isShadowedInGlobalInbox, " +
        "$IS_SHADOWED_BY_NEWER_REBROADCAST_EXPR AS isShadowedByNewerRebroadcast, " +
        "$IS_REBROADCAST_EXPR AS isRebroadcast, " +
        "$IS_UPDATED_REBROADCAST_EXPR AS isUpdatedRebroadcast, " +
        "$REBROADCAST_EDITION_COUNT_EXPR AS rebroadcastEditionCount "

internal const val INBOX_LIST_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 1024) AS summary, " +
        "SUBSTR(ec.contentText, 1, 2048) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 2048) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_FULL_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 16384) AS summary, " +
        "SUBSTR(ec.contentText, 1, 262144) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 512000) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_SEARCH_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 16384) AS summary, " +
        "SUBSTR(ec.contentText, 1, 65536) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 65536) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_SELECT_LIST_PREFIX = "$INBOX_LIST_COLUMNS$INBOX_FROM_WHERE"

internal const val INBOX_SELECT_FULL_PREFIX = "$INBOX_FULL_COLUMNS$INBOX_FROM_WHERE"

internal const val LINK_CANDIDATE_SELECT_COLUMNS =
    "e.id AS entryId, " +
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
        "fs_p.feedUrl AS feedUrl"

private const val ACTIVE_PREVIEW_PREDICATE =
    "(es.inboxState = 'unread' OR (COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NULL))"

private const val LIVE_INBOX_RAW_PREVIEW_COLUMNS =
    "SELECT e.id AS id, " +
        "e.title AS title, " +
        "COALESCE(e.url, '') AS url, " +
        "e.creatorsJson AS creatorsJson, " +
        "CASE WHEN $ACTIVE_PREVIEW_PREDICATE THEN SUBSTR(e.summary, 1, 320) " +
        "ELSE SUBSTR(e.summary, 1, 160) END AS summary, " +
        "CASE WHEN $ACTIVE_PREVIEW_PREDICATE AND e.kind = 'article' " +
        "AND COALESCE(ec.duration, '') = '' " +
        "THEN SUBSTR(ec.contentText, 1, 2048) ELSE NULL END AS contentText, " +
        "CASE WHEN $ACTIVE_PREVIEW_PREDICATE AND e.kind = 'article' " +
        "AND ((COALESCE(e.thumbnailUrl, '') = '' " +
        "AND SUBSTR(ec.contentHtml, 1, 2048) LIKE '%<img%') " +
        "OR (COALESCE(ec.duration, '') = '' " +
        "AND (ec.contentText IS NULL OR SUBSTR(ec.contentText, 1, 1) = ''))) " +
        "THEN SUBSTR(ec.contentHtml, 1, 2048) ELSE NULL END AS contentHtml, " +
        "$CONTENT_TYPE_EXPR AS contentType, " +
        "COALESCE(es.isCachedOffline, 0) AS isCachedOffline, " +
        "e.publishedAt AS publishedAt, " +
        "e.createdAt AS createdAt, " +
        "COALESCE(es.progress, 0.0) AS readProgress, " +
        "ec.thumbnailMediaId AS thumbnailMediaId, " +
        "ec.duration AS duration, " +
        "es.readAt AS readAt, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "es.interactionUpdatedAt AS interactionUpdatedAt, " +
        "ec.audioUrl AS audioUrl, " +
        "ec.videoUrl AS videoUrl, " +
        "COALESCE(es.inboxState, 'none') AS inboxState, " +
        "e.kind AS entryKind, " +
        "CASE WHEN e.hasDiscussions != 0 " +
        "AND json_valid(e.metadataJson) " +
        "AND json_type(e.metadataJson, '$.discussions') = 'array' " +
        "AND json_array_length(e.metadataJson, '$.discussions') > 0 " +
        "THEN json_object('discussions', json(json_extract(e.metadataJson, '$.discussions'))) " +
        "ELSE '{}' END AS metadataJson, " +
        "e.releaseYear AS releaseYear, " +
        "ec.fallbackFeedTitle AS fallbackFeedTitle "

internal const val LIVE_RAW_PREVIEW_BY_IDS_SQL =
    "$LIVE_INBOX_RAW_PREVIEW_COLUMNS$INBOX_FROM_WHERE AND e.id IN (:ids)"

private const val COUNT_VISIBLE_UNREAD_INBOX_BODY =
    "FROM entry_state es " +
        "WHERE es.inboxState = 'unread' " +
        "AND es.entryId NOT IN (SELECT id FROM _excl) " +
        "AND NOT EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = es.entryId AND cl_fin.status = 'consumed') " +
        "AND $IN_SHOWN_FEEDS_ES_EXISTS_EXPR"

internal const val COUNT_VISIBLE_UNREAD_INBOX_SQL =
    "${GROUP_INBOX_GLOBAL_SHOWN_CTES}SELECT COUNT(*) $COUNT_VISIBLE_UNREAD_INBOX_BODY"

internal const val VISIBLE_UNREAD_INBOX_IDS_IN_SQL =
    "${GROUP_INBOX_GLOBAL_UNREAD_CTES}SELECT e.id FROM entries e " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "WHERE e.id IN (:ids) " +
        "AND es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _excl) " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS"

internal const val VISIBLE_UNREAD_INBOX_IDS_SQL =
    "${GROUP_INBOX_GLOBAL_UNREAD_CTES}SELECT e.id FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _excl) " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_RECENT_UNREAD_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND (:statusMode != 'archived' OR es.entryId IN (SELECT id FROM _prop_d)) " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _sim_sh_global) " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_STATUS_FILTER_CTE_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_RECENT_DISMISSED_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'dismissed' " +
        "AND :statusMode != 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _sim_sh_global) " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_STATUS_FILTER_CTE_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val VISIBLE_RECENT_INBOX_IDS_SQL =
    "${GROUP_INBOX_GLOBAL_CTES}SELECT r.id FROM (" +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_UNREAD_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_DISMISSED_BRANCH_SQL)" +
        ") r ORDER BY r.sortTs DESC, r.id DESC LIMIT :limit"

internal const val VISIBLE_STARRED_INBOX_IDS_SQL =
    "${GROUP_INBOX_STARRED_SHADOW_CTES}SELECT e.id FROM collection_entries ce_st " +
        "CROSS JOIN entries e ON e.id = ce_st.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND NOT $IS_SHADOWED_IN_STARRED_INBOX_CTE_EXPR " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val VISIBLE_FINISHED_INBOX_IDS_SQL =
    "${GROUP_INBOX_FINISHED_CTES}SELECT e.id FROM _all_consumed_ids c " +
        "CROSS JOIN entry_state es ON es.entryId = c.id " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE +e.mergedIntoId IS NULL " +
        "AND es.inboxState IN ('unread', 'dismissed') " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_CTE_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val FEED_SCOPED_INBOX_IDS_SQL =
    "${GROUP_FEED_CTES}SELECT e.id FROM collection_entries ce_sc " +
        "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $FEED_ID_SUBQUERY = :feedId " +
        "AND $INBOX_STATUS_FILTER_CTE_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_INBOX_IDS_SQL =
    "${GROUP_TAG_CTES}SELECT DISTINCT e.id FROM collection_specs cs_tg " +
        "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $TAG_SCOPED_STATUS_FILTER_CTE_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val BATCH_DISMISS_SUMMARY_OUTER_PREFIX =
    "SELECT " +
        "COALESCE(SUM(CASE WHEN sub.isProtected = 0 THEN 1 ELSE 0 END), 0) AS dismissibleCount, " +
        "COALESCE(SUM(CASE WHEN sub.isProtected = 0 " +
        "AND sub.effTs < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoff7dIso) " +
        "THEN 1 ELSE 0 END), 0) AS olderThan7DaysCount, " +
        "COALESCE(SUM(CASE WHEN sub.isProtected = 0 " +
        "AND sub.effTs < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoff30dIso) " +
        "THEN 1 ELSE 0 END), 0) AS olderThan30DaysCount, " +
        "COALESCE(SUM(CASE WHEN sub.isProtected != 0 THEN 1 ELSE 0 END), 0) AS protectedCount, " +
        "COALESCE(SUM(CASE WHEN sub.isProtected != 0 " +
        "AND sub.effTs < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoff7dIso) " +
        "THEN 1 ELSE 0 END), 0) AS protectedOlderThan7DaysCount, " +
        "COALESCE(SUM(CASE WHEN sub.isProtected != 0 " +
        "AND sub.effTs < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoff30dIso) " +
        "THEN 1 ELSE 0 END), 0) AS protectedOlderThan30DaysCount " +
        "FROM ("

internal const val BATCH_DISMISS_SUMMARY_COLUMNS =
    "e.id AS id, " +
        "CASE WHEN $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR THEN 1 ELSE 0 END AS isProtected, " +
        "$ENTRY_EFFECTIVE_TS_NORM_EXPR AS effTs "

private const val VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE =
    "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _excl) " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_st " +
        "CROSS JOIN entries e ON e.id = ce_st.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_IN_STARRED_INBOX_CTE_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val FEED_SCOPED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_sc " +
        "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND $FEED_ID_SUBQUERY = :feedId " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_CTE_EXPR " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val TAG_SCOPED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_specs cs_tg " +
        "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_TAG_REBROADCAST_CS_TG_CTE_EXPR " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

internal const val VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_INBOX_GLOBAL_BATCH_EXCL_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $BATCH_DISMISS_SUMMARY_COLUMNS$VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE) sub"

internal const val VISIBLE_STARRED_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_INBOX_STARRED_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $BATCH_DISMISS_SUMMARY_COLUMNS$VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE) sub"

internal const val FEED_SCOPED_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_FEED_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $BATCH_DISMISS_SUMMARY_COLUMNS$FEED_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val TAG_SCOPED_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_TAG_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT DISTINCT $BATCH_DISMISS_SUMMARY_COLUMNS$TAG_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val BATCH_DISMISSIBLE_UNREAD_INBOX_IDS_SQL =
    "${GROUP_INBOX_GLOBAL_BATCH_EXCL_CTES}SELECT e.id $VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val BATCH_DISMISSIBLE_STARRED_INBOX_IDS_SQL =
    "${GROUP_INBOX_STARRED_BATCH_CTES}SELECT e.id $VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val FEED_SCOPED_BATCH_DISMISSIBLE_IDS_SQL =
    "${GROUP_FEED_BATCH_CTES}SELECT e.id $FEED_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_BATCH_DISMISSIBLE_IDS_SQL =
    "${GROUP_TAG_BATCH_CTES}SELECT DISTINCT e.id $TAG_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

private const val IN_PROGRESS_CANDIDATES_LOCAL_CTES =
    "WITH _ip_base(id) AS (" +
        "SELECT entryId FROM entry_state WHERE progress > 0.0 AND progress < 1.0), " +
        "_in_progress_candidates(id) AS (" +
        "SELECT id FROM _ip_base " +
        "UNION " +
        "SELECT rl.original_entry_id FROM _ip_base b " +
        "CROSS JOIN rebroadcast_links rl ON rl.rebroadcast_entry_id = b.id " +
        "CROSS JOIN entries e_p ON e_p.id = b.id " +
        "CROSS JOIN entry_state es_p ON es_p.entryId = b.id " +
        "WHERE rl.status = 'linked' AND rl.has_updates = 0 " +
        "AND +e_p.mergedIntoId IS NULL AND COALESCE(es_p.inboxState, 'none') != 'deleted' " +
        "UNION " +
        "SELECT rl.rebroadcast_entry_id FROM _ip_base b " +
        "CROSS JOIN rebroadcast_links rl ON rl.original_entry_id = b.id " +
        "CROSS JOIN entries e_p ON e_p.id = b.id " +
        "CROSS JOIN entry_state es_p ON es_p.entryId = b.id " +
        "WHERE rl.status = 'linked' AND rl.has_updates = 0 " +
        "AND +e_p.mergedIntoId IS NULL AND COALESCE(es_p.inboxState, 'none') != 'deleted') "

internal const val IN_PROGRESS_READER_ENTRY_IDS_SQL =
    "${IN_PROGRESS_CANDIDATES_LOCAL_CTES}SELECT e.id FROM _in_progress_candidates ipc " +
        "CROSS JOIN entries e ON e.id = ipc.id " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE $IS_LIVE_ITEM_WHERE " +
        "AND $EFFECTIVE_READ_PROGRESS_EXPR >= 0.02 AND $EFFECTIVE_READ_PROGRESS_EXPR < 0.98 " +
        "AND COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND NOT $READ_NON_WANT_ARCHIVED_E_EXPR " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND NOT $CORR_REB_HANDLED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_HANDLED_FOR_E_EXPR " +
        "AND NOT $IS_SHADOWED_IN_PROGRESS_EXPR " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_sh " +
        "CROSS JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id " +
        "CROSS JOIN entry_state es_rl_sh ON es_rl_sh.entryId = e_rl_sh.id " +
        "WHERE rl_sh.original_entry_id = e.id AND rl_sh.status = 'linked' " +
        "AND +e_rl_sh.mergedIntoId IS NULL " +
        "AND es_rl_sh.inboxState IN ('unread', 'dismissed') " +
        "AND ((COALESCE(es_rl_sh.progress, 0.0) >= 0.02 AND COALESCE(es_rl_sh.progress, 0.0) < 0.98) " +
        "OR (rl_sh.has_updates = 0 AND COALESCE(es_rl_sh.progress, 0.0) < 1.0 " +
        "AND COALESCE(es.progress, 0.0) >= 0.02 AND COALESCE(es.progress, 0.0) < 0.98 " +
        "AND (COALESCE(es_rl_sh.progress, 0.0) <= 0.0 " +
        "OR (es_rl_sh.interactionUpdatedAt IS NULL OR TRIM(es_rl_sh.interactionUpdatedAt) = '') " +
        "OR (es.interactionUpdatedAt IS NOT NULL AND TRIM(es.interactionUpdatedAt) != '' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt) > " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es_rl_sh.interactionUpdatedAt)))))) " +
        "ORDER BY COALESCE(es.interactionUpdatedAt, es.readAt, e.publishedAt, e.createdAt) DESC, " +
        "e.id DESC LIMIT :limit"

internal const val OFFLINE_CACHED_ENTRY_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.isCachedOffline = 1 AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        INBOX_ORDER_BY_DESC

internal const val COUNT_OFFLINE_CACHED_ENTRIES_SQL =
    "SELECT COUNT(*) FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.isCachedOffline = 1 AND $IS_LIVE_ITEM_EXISTS_EC_WHERE"

internal const val STARRED_LIVE_ENTRY_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_st " +
        "CROSS JOIN entries e ON e.id = ce_st.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        INBOX_ORDER_BY_DESC

// Direct streaming GROUP BY fs.collectionId driving from feed_sources PK order avoids any
// `USE TEMP B-TREE FOR GROUP BY`, drops the per-row `entries` join via `_merged`/`_dead_e` and
// canonical UTC millisecond `es.sortTs` `GLOB` fast-path (skipping 61k+ `strftime()` parses), and
// avoids duplicate `consumption_log` probes (and 57k-row `_all_consumed_ids` sorts) by bit-packing
// mutually exclusive `unreadCount` (high 32 bits) and `consumedCount` (low 32 bits) into a single
// `SUM(CASE ... END)` expression.
internal const val IS_CANONICAL_MILLIS_UTC_SORT_TS_EXPR =
    "es.sortTs GLOB '[0-9][0-9][0-9][0-9]-[01][0-9]-[0-3][0-9]T" +
        "[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]Z'"

private const val READ_NON_WANT_ARCHIVED_CE_EXPR =
    "(COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_wtr " +
        "LEFT JOIN collection_specs cs_wtr ON cs_wtr.collectionId = ce_wtr.collectionId " +
        "WHERE ce_wtr.entryId = ce.entryId " +
        "AND (ce_wtr.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_wtr.role, '')) = 'want')))"

private const val FEED_STATS_IS_LIVE_CE_WHERE =
    "ce.entryId NOT IN (SELECT id FROM _dead_e) " +
        "AND (es.inboxState IN ('unread', 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_content ec_li WHERE ec_li.entryId = ce.entryId) " +
        "OR (EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "CROSS JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = ce.entryId AND cs_li.role IN ('want', 'list')) " +
        "AND EXISTS (SELECT 1 FROM entries e_w " +
        "WHERE e_w.id = ce.entryId " +
        "AND e_w.kind IN ('article', 'paper', 'video', 'podcast_episode'))))"

private const val FEED_STATS_CONSUMED_EXPR =
    "(ce.entryId IN (SELECT id FROM _prop_c) " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_fc " +
        "WHERE cl_fc.entryId = ce.entryId AND cl_fc.status = 'consumed'))"

private const val FEED_STATS_PACKED_UNREAD_EXPR =
    "COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND ce.entryId NOT IN (SELECT id FROM _feed_excl) " +
        "AND NOT $READ_NON_WANT_ARCHIVED_CE_EXPR"

private const val FEED_STATS_EFF_TS_EXPR =
    "CASE WHEN $IS_CANONICAL_MILLIS_UTC_SORT_TS_EXPR THEN es.sortTs " +
        "ELSE COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es.sortTs), '')), " +
        "(SELECT $ENTRY_EFFECTIVE_TS_NORM_EXPR FROM entries e WHERE e.id = ce.entryId)) END"

internal const val FEED_STATS_SQL =
    "${GROUP_FEED_STATS_CTES}SELECT id, " +
        "(packedCounts / 4294967296) AS unreadCount, " +
        "(packedCounts % 4294967296) AS consumedCount, " +
        "entryCount, latestEntryAt FROM (" +
        "SELECT fs.collectionId AS id, " +
        "COALESCE(SUM(CASE " +
        "WHEN $FEED_STATS_CONSUMED_EXPR THEN 1 " +
        "WHEN $FEED_STATS_PACKED_UNREAD_EXPR THEN 4294967296 " +
        "ELSE 0 END), 0) AS packedCounts, " +
        "COUNT(*) AS entryCount, " +
        "MAX($FEED_STATS_EFF_TS_EXPR) AS latestEntryAt " +
        "FROM feed_sources fs " +
        "CROSS JOIN collection_entries ce ON ce.collectionId = fs.collectionId " +
        "LEFT JOIN entry_state es ON es.entryId = ce.entryId " +
        "WHERE fs.collectionId NOT IN (SELECT id FROM _merged) " +
        "AND $FEED_STATS_IS_LIVE_CE_WHERE " +
        "AND $IS_PRIMARY_FEED_CE_PREDICATE " +
        "GROUP BY fs.collectionId)"

private const val FEED_STATS_BY_IDS_EFF_TS_EXPR =
    "CASE WHEN $IS_CANONICAL_MILLIS_UTC_SORT_TS_EXPR THEN es.sortTs " +
        "ELSE COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es.sortTs), '')), " +
        "$ENTRY_EFFECTIVE_TS_NORM_EXPR) END"

// Small-scope per-feed stats: zero global CTE materialization via correlated group-state probes.
internal const val FEED_STATS_BY_IDS_SQL =
    "SELECT id, " +
        "(packedCounts / 4294967296) AS unreadCount, " +
        "(packedCounts % 4294967296) AS consumedCount, " +
        "entryCount, latestEntryAt FROM (" +
        "SELECT fs.collectionId AS id, " +
        "COALESCE(SUM(CASE " +
        "WHEN $IS_FINISHED_EXPR THEN 1 " +
        "WHEN COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND NOT $READ_NON_WANT_ARCHIVED_E_EXPR " +
        "AND NOT $CORR_REB_HANDLED_OR_SHADOWED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_HANDLED_FOR_E_EXPR " +
        "THEN 4294967296 " +
        "ELSE 0 END), 0) AS packedCounts, " +
        "COUNT(*) AS entryCount, " +
        "MAX($FEED_STATS_BY_IDS_EFF_TS_EXPR) AS latestEntryAt " +
        "FROM feed_sources fs " +
        "CROSS JOIN entries fe ON fe.id = fs.collectionId " +
        "CROSS JOIN collection_entries ce ON ce.collectionId = fs.collectionId " +
        "CROSS JOIN entries e ON e.id = ce.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "WHERE fs.collectionId IN (:feedIds) " +
        "AND +fe.mergedIntoId IS NULL " +
        "AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        "AND $IS_PRIMARY_FEED_CE_PREDICATE " +
        "GROUP BY fs.collectionId)"

internal const val TAG_UNREAD_COUNTS_SQL =
    "SELECT cs.collectionId AS id, COUNT(*) AS unreadCount " +
        "FROM collection_specs cs " +
        "CROSS JOIN entries te ON te.id = cs.collectionId " +
        "CROSS JOIN collection_entries ce ON ce.collectionId = cs.collectionId " +
        "CROSS JOIN entries e ON e.id = ce.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "WHERE cs.role = 'tag' AND +te.mergedIntoId IS NULL " +
        "AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        "AND COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND NOT $READ_NON_WANT_ARCHIVED_E_EXPR " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND NOT $CORR_TAG_REB_SHADOW_CS_EXPR " +
        "AND NOT $CORR_REB_HANDLED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_HANDLED_FOR_E_EXPR " +
        "GROUP BY cs.collectionId"

internal const val LEGACY_FEED_LINKS_FOR_ENTRIES_SQL =
    "SELECT ce.entryId AS entryId, ce.collectionId AS collectionId, ce.addedAt AS addedAt " +
        "FROM collection_entries ce " +
        "LEFT JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
        "LEFT JOIN entries e_f ON e_f.id = ce.collectionId " +
        "WHERE ce.entryId IN (:entryIds) " +
        "AND ce.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collectionId = ce.collectionId) " +
        "AND (cs.role = 'feed' " +
        "OR (cs.collectionId IS NULL " +
        "AND e_f.kind IN ('publication', 'podcast', 'channel', 'collection')))"

internal const val CATALOG_STAMP_SELECT =
    "SELECT " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entries'), 0) AS entriesStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_identifiers'), 0) AS identsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_specs'), 0) AS specsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_entries'), 0) AS membersStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_generators'), 0) AS generatorsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'consumption_log'), 0) AS logsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'comparisons'), 0) AS comparisonsStamp"

internal const val REPOSITORY_STAMP_SELECT =
    "$CATALOG_STAMP_SELECT, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_state'), 0) AS statesStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_content'), 0) AS contentsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'feed_sources'), 0) AS feedsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'boards'), 0) AS boardsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'board_items'), 0) AS boardItemsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'board_item_states'), 0) AS boardItemStatesStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'feed_links'), 0) AS feedLinksStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_links'), 0) AS entryLinksStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'rebroadcast_links'), 0) AS rebroadcastLinksStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'rebroadcast_cues'), 0) AS rebroadcastCuesStamp"

internal const val EXISTS_OTHER_LIVE_ENTRY_WITH_URL_MATCH_KEY_SQL =
    "SELECT EXISTS(" +
        "SELECT 1 FROM entries " +
        "WHERE urlMatchKey = :urlMatchKey AND +mergedIntoId IS NULL AND id != :excludeId " +
        "AND (url = :rawUrl OR url = :canonUrl)" +
        ")"

internal const val EXISTS_OTHER_LIVE_NULL_MATCH_KEY_PODCAST_WITH_URL_SQL =
    "SELECT EXISTS(" +
        "SELECT 1 FROM entries " +
        "WHERE kind = 'podcast_episode' AND mergedIntoId IS NULL " +
        "AND urlMatchKey IS NULL AND id != :excludeId " +
        "AND (url = :rawUrl OR url = :canonUrl)" +
        ")"

internal const val DIARY_ACTIVE_ENTRY_WHERE = "COALESCE(e.mergedIntoId, '') = ''"

internal const val DIARY_NON_SONG_KIND_IN =
    "('article', 'paper', 'video', 'podcast_episode', " +
        "'movie', 'book', 'game', 'album', 'tv', 'collection')"

internal const val DIARY_VISIBLE_ENTRY_WHERE =
    "$DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')"

internal const val DIARY_LOG_ROW_COLUMNS =
    "cl.id AS id, " +
        "cl.entryId AS entryId, " +
        "e.kind AS kind, " +
        "e.title AS title, " +
        "e.creatorsJson AS creatorsJson, " +
        "e.releaseYear AS releaseYear, " +
        "e.url AS url, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "cl.ts AS ts, " +
        "cl.status AS status, " +
        "cl.notes AS notes"

internal const val DIARY_LOG_ROW_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId " +
        "WHERE $DIARY_VISIBLE_ENTRY_WHERE"

internal const val DIARY_LOG_ROW_CROSS_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId " +
        "WHERE $DIARY_VISIBLE_ENTRY_WHERE"

internal const val DIARY_LOG_ROW_ENTRIES_CROSS_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM entries e " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE"

private const val DIARY_DISTINCT_JOIN_TAIL =
    ") d CROSS JOIN entries e ON e.id = d.entryId " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id "

internal const val DIARY_DISTINCT_LOGGED_ALL_FROM =
    "FROM (SELECT DISTINCT entryId FROM consumption_log " +
        "WHERE ts >= :minTs AND ts < :maxTs$DIARY_DISTINCT_JOIN_TAIL"

internal const val DIARY_DISTINCT_LOGGED_BY_STATUS_FROM =
    "FROM (SELECT DISTINCT entryId FROM consumption_log " +
        "WHERE status = :status AND ts >= :minTs AND ts < :maxTs$DIARY_DISTINCT_JOIN_TAIL"

private const val DIARY_MONTH_SELECT = "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count "
private const val DIARY_MONTH_GROUP_ORDER = "GROUP BY monthKey ORDER BY monthKey DESC"
private const val DIARY_KIND_COUNTS_SELECT = "SELECT e.kind AS kind, COUNT(*) AS count "
private const val DIARY_KIND_COUNTS_GROUP_ORDER = "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"
private const val DIARY_LOG_PAGE_SELECT = "SELECT $DIARY_LOG_ROW_COLUMNS "
private const val DIARY_LOG_PAGE_ORDER_LIMIT =
    "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
private const val DIARY_TS_WINDOW_WHERE = "AND cl.ts >= :minTs AND cl.ts < :maxTs "
private const val DIARY_STATUS_TS_WINDOW_WHERE = "AND +cl.status = :status $DIARY_TS_WINDOW_WHERE"
private const val DIARY_NON_SONG_WHERE =
    "WHERE $DIARY_ACTIVE_ENTRY_WHERE AND e.kind IN $DIARY_NON_SONG_KIND_IN "
private const val DIARY_LOGGED_KIND_WHERE = "WHERE $DIARY_ACTIVE_ENTRY_WHERE AND e.kind = :kind "

internal const val DIARY_MONTH_NON_SONG_ALL_SQL =
    "$DIARY_MONTH_SELECT$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_TS_WINDOW_WHERE$DIARY_MONTH_GROUP_ORDER"

internal const val DIARY_MONTH_NON_SONG_BY_STATUS_SQL =
    "$DIARY_MONTH_SELECT$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_STATUS_TS_WINDOW_WHERE$DIARY_MONTH_GROUP_ORDER"

internal const val DIARY_MONTH_LOGGED_KIND_ALL_SQL =
    "$DIARY_MONTH_SELECT$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "$DIARY_LOGGED_KIND_WHERE$DIARY_TS_WINDOW_WHERE$DIARY_MONTH_GROUP_ORDER"

internal const val DIARY_MONTH_LOGGED_KIND_BY_STATUS_SQL =
    "$DIARY_MONTH_SELECT$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "$DIARY_LOGGED_KIND_WHERE$DIARY_STATUS_TS_WINDOW_WHERE$DIARY_MONTH_GROUP_ORDER"

internal const val DIARY_NON_SONG_KIND_COUNTS_ALL_SQL =
    "$DIARY_KIND_COUNTS_SELECT$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_TS_WINDOW_WHERE$DIARY_KIND_COUNTS_GROUP_ORDER"

internal const val DIARY_NON_SONG_KIND_COUNTS_BY_STATUS_SQL =
    "$DIARY_KIND_COUNTS_SELECT$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_STATUS_TS_WINDOW_WHERE$DIARY_KIND_COUNTS_GROUP_ORDER"

internal const val DIARY_LOG_PAGE_NON_SONG_ALL_SQL =
    "$DIARY_LOG_PAGE_SELECT$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_TS_WINDOW_WHERE$DIARY_LOG_PAGE_ORDER_LIMIT"

internal const val DIARY_LOG_PAGE_NON_SONG_BY_STATUS_SQL =
    "$DIARY_LOG_PAGE_SELECT$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "$DIARY_NON_SONG_WHERE$DIARY_STATUS_TS_WINDOW_WHERE$DIARY_LOG_PAGE_ORDER_LIMIT"

internal const val DIARY_LOG_PAGE_LOGGED_KIND_ALL_SQL =
    "$DIARY_LOG_PAGE_SELECT$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "$DIARY_LOGGED_KIND_WHERE$DIARY_TS_WINDOW_WHERE$DIARY_LOG_PAGE_ORDER_LIMIT"

internal const val DIARY_LOG_PAGE_LOGGED_KIND_BY_STATUS_SQL =
    "$DIARY_LOG_PAGE_SELECT$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "$DIARY_LOGGED_KIND_WHERE$DIARY_STATUS_TS_WINDOW_WHERE$DIARY_LOG_PAGE_ORDER_LIMIT"

internal const val DIARY_ACTIVE_STARTED_ENTRIES_SQL =
    "WITH started_candidates AS (" +
        "SELECT cl.id, cl.entryId, cl.ts, cl.status, cl.notes, cl.createdAt, " +
        "ROW_NUMBER() OVER (" +
        "PARTITION BY cl.entryId " +
        "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl.createdAt) DESC, " +
        "cl.id DESC" +
        ") AS rn " +
        "FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId " +
        "WHERE cl.status = 'started' " +
        "AND $DIARY_VISIBLE_ENTRY_WHERE " +
        ") " +
        "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM started_candidates cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId " +
        "WHERE cl.rn = 1 " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_later " +
        "WHERE cl_later.entryId = cl.entryId " +
        "AND cl_later.status IN ('consumed', 'abandoned') " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_later.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)" +
        ") " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM entry_state es " +
        "WHERE es.entryId = cl.entryId " +
        "AND (" +
        "es.inboxState = 'deleted' " +
        "OR (" +
        "$DISMISSED_OR_READ_NON_WANT_ES_EXPR " +
        "AND COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.readAt), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.updatedAt)" +
        ") >= strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)" +
        ")" +
        ")" +
        ") " +
        "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, cl.id DESC " +
        "LIMIT :limit"

internal const val RECENT_CONSUMED_IDS_BY_KIND_SQL =
    "SELECT e.id FROM entries e " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE AND cl.status = 'consumed' " +
        "GROUP BY e.id " +
        "ORDER BY MAX(COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts), cl.ts)) DESC " +
        "LIMIT :limit"

internal const val RECENT_CONSUMED_IDS_BY_KINDS_SQL =
    "SELECT e.id FROM entries e " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE e.kind IN (:kinds) AND $ACTIVE_ENTRY_WHERE AND cl.status = 'consumed' " +
        "GROUP BY e.id " +
        "ORDER BY MAX(COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts), cl.ts)) DESC " +
        "LIMIT :limit"

internal const val RECENT_CONSUMED_IDS_IN_COLLECTION_SQL =
    "SELECT e.id FROM collection_entries ce " +
        "CROSS JOIN entries e ON e.id = ce.entryId AND $ACTIVE_ENTRY_WHERE " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id AND cl.status = 'consumed' " +
        "WHERE ce.collectionId = :collectionId " +
        "GROUP BY e.id " +
        "ORDER BY MAX(COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts), cl.ts)) DESC " +
        "LIMIT :limit"

internal const val RECENT_CONSUMED_IDS_BOUNDED_SQL =
    "SELECT cl.entryId FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId AND $ACTIVE_ENTRY_WHERE " +
        "WHERE cl.status = 'consumed' " +
        "ORDER BY cl.ts DESC, cl.id DESC " +
        "LIMIT :scanWindow"

internal const val RECENT_CONSUMED_IDS_BOUNDED_BY_KIND_SQL =
    "SELECT cl.entryId FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId AND $ACTIVE_ENTRY_WHERE " +
        "WHERE cl.status = 'consumed' AND e.kind = :kind " +
        "ORDER BY cl.ts DESC, cl.id DESC " +
        "LIMIT :scanWindow"

internal const val FEED_ROW_SELECT =
    "SELECT fs.collectionId AS id, " +
        "COALESCE(NULLIF(fs.feedTitle, ''), NULLIF(e.title, ''), fs.feedUrl) AS title, " +
        "fs.feedUrl AS url, " +
        "fs.siteUrl AS siteUrl, " +
        "fs.sourceType AS feedType, " +
        "e.summary AS description, " +
        "fs.language AS language, " +
        "fs.pollInterval AS pollInterval, " +
        "fs.lastPolledAt AS lastPolled, " +
        "fs.lastPolledBy AS lastPolledBy, " +
        "fs.lastError AS lastError, " +
        "fs.lastErrorBy AS lastErrorBy, " +
        "fs.consecutiveFailures AS consecutiveFailures, " +
        "fs.isActive AS isActive, " +
        "fs.autoDownloadEpisodes AS autoDownloadEpisodes, " +
        "fs.customPlaybackSpeed AS customPlaybackSpeed, " +
        "fs.skipIntroSecs AS skipIntroSecs, " +
        "fs.skipEndingSecs AS skipEndingSecs, " +
        "fs.skipSilence AS skipSilence, " +
        "fs.newEpisodesAction AS newEpisodesAction, " +
        "fs.includeFilter AS includeFilter, " +
        "fs.excludeFilter AS excludeFilter, " +
        "fs.minDurationSecs AS minDurationSecs, " +
        "fs.hlc AS hlc, " +
        "(fs.isLocalDirty OR e.isLocalDirty) AS isLocalDirty, " +
        "fs.includeShorts AS includeShorts, " +
        "fs.fetchFullContent AS fetchFullContent, " +
        "fs.showInInbox AS showInInbox, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "fs.volumeBoost AS volumeBoost, " +
        "e.createdAt AS createdAt " +
        "FROM feed_sources fs " +
        "CROSS JOIN entries e ON e.id = fs.collectionId " +
        "WHERE +e.mergedIntoId IS NULL"
