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

private const val SYSTEM_COLLECTION_IDS_SQL =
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

private const val ENTRY_E_SIMULCAST_RANK_SQL =
    "CASE e.kind " +
        "WHEN 'podcast_episode' THEN 0 " +
        "WHEN 'article' THEN 1 " +
        "WHEN 'paper' THEN 2 " +
        "WHEN 'video' THEN 3 " +
        "ELSE 4 END"

internal const val ENTRY_SIB_SIMULCAST_RANK_SQL =
    "CASE e_sib.kind " +
        "WHEN 'podcast_episode' THEN 0 " +
        "WHEN 'article' THEN 1 " +
        "WHEN 'paper' THEN 2 " +
        "WHEN 'video' THEN 3 " +
        "ELSE 4 END"

internal const val ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL =
    "(COALESCE(es_sib.inboxState, 'none') IN ('unread', 'dismissed') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "INNER JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "INNER JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_sib.id AND fe_sfi.mergedIntoId IS NULL))"

private const val ENTRY_SIB_IS_VISIBLE_STARRED_EMISSION_SQL =
    "(COALESCE(es_sib.inboxState, 'none') IN ('unread', 'dismissed') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "INNER JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "INNER JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_sib.id AND fs_sfi.showInInbox = 1 " +
        "AND fe_sfi.mergedIntoId IS NULL) " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sst " +
        "WHERE ce_sst.collectionId = '$STARRED_COLLECTION_ID' AND ce_sst.entryId = e_sib.id))"

private const val LINKED_LIVE_SIBLING_A_JOIN =
    "SELECT 1 FROM entry_links el_sa " +
        "INNER JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id "

private const val LINKED_LIVE_SIBLING_B_JOIN =
    "SELECT 1 FROM entry_links el_sb " +
        "INNER JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id "

private const val LINKED_LIVE_SIBLING_A_WHERE =
    "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND e_sib.mergedIntoId IS NULL " +
        "AND COALESCE(es_sib.inboxState, 'none') != 'deleted' "

private const val LINKED_LIVE_SIBLING_B_WHERE =
    "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND e_sib.mergedIntoId IS NULL " +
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

internal const val IS_SHADOWED_IN_STARRED_INBOX_EXPR =
    "(EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $ENTRY_SIB_IS_VISIBLE_STARRED_EMISSION_SQL AND $SIB_OUTRANKS_E_SQL) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $ENTRY_SIB_IS_VISIBLE_STARRED_EMISSION_SQL AND $SIB_OUTRANKS_E_SQL))"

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
        "INNER JOIN entries e_ca ON e_ca.id = el_ca.entry_b_id " +
        "LEFT JOIN entry_state es_ca ON es_ca.entryId = e_ca.id " +
        "WHERE el_ca.entry_a_id = e.id AND el_ca.status = 'linked' " +
        "AND e_ca.mergedIntoId IS NULL AND COALESCE(es_ca.inboxState, 'none') != 'deleted') " +
        "+ (SELECT COUNT(*) FROM entry_links el_cb " +
        "INNER JOIN entries e_cb ON e_cb.id = el_cb.entry_a_id " +
        "LEFT JOIN entry_state es_cb ON es_cb.entryId = e_cb.id " +
        "WHERE el_cb.entry_b_id = e.id AND el_cb.status = 'linked' " +
        "AND e_cb.mergedIntoId IS NULL AND COALESCE(es_cb.inboxState, 'none') != 'deleted'))"

internal const val IS_GROUP_DISMISSED_ES_EXPR =
    "(COALESCE(es.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND es_sib.inboxState = 'dismissed') " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND es_sib.inboxState = 'dismissed'))"

internal const val IS_FINISHED_EXPR =
    "(EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = e.id AND cl_fin.status = 'consumed') " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_fins " +
        "WHERE cl_fins.entryId = e_sib.id AND cl_fins.status = 'consumed')) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_fins " +
        "WHERE cl_fins.entryId = e_sib.id AND cl_fins.status = 'consumed')))"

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

internal const val IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR =
    "($IS_SELF_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_A_JOIN$LINKED_LIVE_SIBLING_A_WHERE" +
        "AND $IS_SIB_PROTECTED_FROM_BATCH_DISMISS_EXPR) " +
        "OR EXISTS ($LINKED_LIVE_SIBLING_B_JOIN$LINKED_LIVE_SIBLING_B_WHERE" +
        "AND $IS_SIB_PROTECTED_FROM_BATCH_DISMISS_EXPR))"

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

internal const val IS_ARCHIVED_ES_EXPR =
    "($IS_GROUP_DISMISSED_ES_EXPR " +
        "OR (COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_wtr " +
        "LEFT JOIN collection_specs cs_wtr ON cs_wtr.collectionId = ce_wtr.collectionId " +
        "WHERE ce_wtr.entryId = e.id " +
        "AND (ce_wtr.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_wtr.role, '')) = 'want'))))"

internal const val VISIBLE_IN_FEED_INBOX_WHERE =
    "COALESCE(es.inboxState, 'none') IN ('unread', 'dismissed') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "INNER JOIN entries fe_fi ON fe_fi.id = fs_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1 AND fe_fi.mergedIntoId IS NULL)"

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

internal const val INBOX_STATUS_FILTER_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'unread' AND NOT $IS_ARCHIVED_ES_EXPR AND NOT $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'archived' AND $IS_ARCHIVED_ES_EXPR AND NOT $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'finished' AND $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'starred' AND $IS_FAVORITE_EXPR))"

internal const val INBOX_ORDER_BY_DESC =
    "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.id DESC"

internal const val IS_LIVE_ITEM_WHERE =
    "e.mergedIntoId IS NULL " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (es.inboxState IN ('unread', 'dismissed') " +
        "OR ec.entryId IS NOT NULL " +
        "OR (e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e.id AND cs_li.role IN ('want', 'list'))))"

internal const val INBOX_FROM_WHERE =
    "FROM entries e " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE $IS_LIVE_ITEM_WHERE"

internal const val LIVE_INBOX_IDS_CTE =
    "WITH live_inbox_ids(id) AS (" +
        "SELECT entryId FROM entry_state WHERE inboxState IN ('unread', 'dismissed') " +
        "UNION " +
        "SELECT entryId FROM entry_content " +
        "UNION " +
        "SELECT e_r.id FROM entries e_r " +
        "WHERE e_r.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND e_r.mergedIntoId IS NULL " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e_r.id AND cs_li.role IN ('want', 'list'))" +
        ") "

internal const val INBOX_CTE_FROM_WHERE =
    "FROM live_inbox_ids l " +
        "CROSS JOIN entries e ON e.id = l.id " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"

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
        "COALESCE(es.progress, 0.0) AS readProgress, " +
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
        "$IS_SHADOWED_IN_GLOBAL_INBOX_EXPR AS isShadowedInGlobalInbox "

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
        "OR (COALESCE(ec.duration, '') = '' AND COALESCE(ec.contentText, '') = '')) " +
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
        "INNER JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'unread' " +
        "AND e.mergedIntoId IS NULL " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "INNER JOIN entries fe_fi ON fe_fi.id = fs_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1 AND fe_fi.mergedIntoId IS NULL)"

internal const val COUNT_VISIBLE_UNREAD_INBOX_SQL =
    "SELECT COUNT(*) $COUNT_VISIBLE_UNREAD_INBOX_BODY"

internal const val VISIBLE_UNREAD_INBOX_IDS_IN_SQL =
    "SELECT e.id $COUNT_VISIBLE_UNREAD_INBOX_BODY AND e.id IN (:ids)"

internal const val VISIBLE_UNREAD_INBOX_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND e.mergedIntoId IS NULL " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "INNER JOIN entries fe_fi ON fe_fi.id = fs_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1 AND fe_fi.mergedIntoId IS NULL) " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val VISIBLE_RECENT_INBOX_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState IN ('unread', 'dismissed') " +
        "AND e.mergedIntoId IS NULL " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "INNER JOIN entries fe_fi ON fe_fi.id = fs_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1 AND fe_fi.mergedIntoId IS NULL) " +
        "AND $INBOX_STATUS_FILTER_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val VISIBLE_STARRED_INBOX_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_st " +
        "INNER JOIN entries e ON e.id = ce_st.entryId " +
        "INNER JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND e.mergedIntoId IS NULL " +
        "AND NOT $IS_SHADOWED_IN_STARRED_INBOX_EXPR " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val VISIBLE_FINISHED_INBOX_IDS_SQL =
    "WITH group_consumed_ids(entryId) AS (" +
        "SELECT DISTINCT cl.entryId FROM consumption_log cl " +
        "INNER JOIN entries e_src ON e_src.id = cl.entryId " +
        "LEFT JOIN entry_state es_src ON es_src.entryId = e_src.id " +
        "WHERE cl.status = 'consumed' AND e_src.mergedIntoId IS NULL " +
        "AND COALESCE(es_src.inboxState, 'none') != 'deleted' " +
        "UNION " +
        "SELECT el.entry_b_id FROM consumption_log cl " +
        "INNER JOIN entries e_src ON e_src.id = cl.entryId " +
        "LEFT JOIN entry_state es_src ON es_src.entryId = e_src.id " +
        "INNER JOIN entry_links el ON el.entry_a_id = cl.entryId AND el.status = 'linked' " +
        "WHERE cl.status = 'consumed' AND e_src.mergedIntoId IS NULL " +
        "AND COALESCE(es_src.inboxState, 'none') != 'deleted' " +
        "UNION " +
        "SELECT el.entry_a_id FROM consumption_log cl " +
        "INNER JOIN entries e_src ON e_src.id = cl.entryId " +
        "LEFT JOIN entry_state es_src ON es_src.entryId = e_src.id " +
        "INNER JOIN entry_links el ON el.entry_b_id = cl.entryId AND el.status = 'linked' " +
        "WHERE cl.status = 'consumed' AND e_src.mergedIntoId IS NULL " +
        "AND COALESCE(es_src.inboxState, 'none') != 'deleted'" +
        ") " +
        "SELECT e.id FROM group_consumed_ids c " +
        "INNER JOIN entries e ON e.id = c.entryId " +
        "INNER JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE e.mergedIntoId IS NULL " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val FEED_SCOPED_INBOX_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_sc " +
        "INNER JOIN entries e ON e.id = ce_sc.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $FEED_ID_SUBQUERY = :feedId " +
        "AND $INBOX_STATUS_FILTER_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_INBOX_IDS_SQL =
    "SELECT DISTINCT e.id FROM collection_specs cs_tg " +
        "INNER JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "INNER JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "INNER JOIN entries e ON e.id = ce_tg.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $INBOX_STATUS_FILTER_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

private const val BATCH_DISMISS_SUMMARY_OUTER_PREFIX =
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

private const val BATCH_DISMISS_SUMMARY_COLUMNS =
    "e.id AS id, " +
        "CASE WHEN $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR THEN 1 ELSE 0 END AS isProtected, " +
        "$ENTRY_EFFECTIVE_TS_NORM_EXPR AS effTs "

private const val VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE =
    "FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND e.mergedIntoId IS NULL " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_st " +
        "INNER JOIN entries e ON e.id = ce_st.entryId " +
        "INNER JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $IS_SHADOWED_IN_STARRED_INBOX_EXPR " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val FEED_SCOPED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_sc " +
        "INNER JOIN entries e ON e.id = ce_sc.entryId " +
        "INNER JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND $FEED_ID_SUBQUERY = :feedId " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

private const val TAG_SCOPED_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_specs cs_tg " +
        "INNER JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "INNER JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "INNER JOIN entries e ON e.id = ce_tg.entryId " +
        "INNER JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE "

internal const val VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL =
    "${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}SELECT $BATCH_DISMISS_SUMMARY_COLUMNS" +
        "$VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE) sub"

internal const val VISIBLE_STARRED_BATCH_DISMISS_SUMMARY_SQL =
    "${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}SELECT $BATCH_DISMISS_SUMMARY_COLUMNS" +
        "$VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE) sub"

internal const val FEED_SCOPED_BATCH_DISMISS_SUMMARY_SQL =
    "${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}SELECT $BATCH_DISMISS_SUMMARY_COLUMNS" +
        "$FEED_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val TAG_SCOPED_BATCH_DISMISS_SUMMARY_SQL =
    "${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}SELECT DISTINCT $BATCH_DISMISS_SUMMARY_COLUMNS" +
        "$TAG_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val BATCH_DISMISSIBLE_UNREAD_INBOX_IDS_SQL =
    "SELECT e.id $VISIBLE_UNREAD_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val BATCH_DISMISSIBLE_STARRED_INBOX_IDS_SQL =
    "SELECT e.id $VISIBLE_STARRED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val FEED_SCOPED_BATCH_DISMISSIBLE_IDS_SQL =
    "SELECT e.id $FEED_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_BATCH_DISMISSIBLE_IDS_SQL =
    "SELECT DISTINCT e.id $TAG_SCOPED_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val IN_PROGRESS_READER_ENTRY_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE $IS_LIVE_ITEM_WHERE " +
        "AND es.progress >= 0.02 AND es.progress < 0.98 " +
        "AND NOT $IS_ARCHIVED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $IS_SHADOWED_IN_PROGRESS_EXPR " +
        "ORDER BY COALESCE(es.interactionUpdatedAt, es.readAt, e.publishedAt, e.createdAt) DESC, " +
        "e.id DESC LIMIT :limit"

internal const val OFFLINE_CACHED_ENTRY_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.isCachedOffline = 1 AND $IS_LIVE_ITEM_WHERE " +
        INBOX_ORDER_BY_DESC

internal const val COUNT_OFFLINE_CACHED_ENTRIES_SQL =
    "SELECT COUNT(*) FROM entry_state es " +
        "INNER JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.isCachedOffline = 1 AND $IS_LIVE_ITEM_WHERE"

internal const val STARRED_LIVE_ENTRY_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_st " +
        "INNER JOIN entries e ON e.id = ce_st.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND $IS_LIVE_ITEM_WHERE " +
        INBOX_ORDER_BY_DESC

private const val FEED_STATS_SELECT_FROM =
    "SELECT ce.collectionId AS id, " +
        "COALESCE(SUM(CASE WHEN NOT $IS_ARCHIVED_ES_EXPR AND NOT $IS_FINISHED_EXPR " +
        "THEN 1 ELSE 0 END), 0) AS unreadCount, " +
        "COALESCE(SUM(CASE WHEN $IS_FINISHED_EXPR THEN 1 ELSE 0 END), 0) AS consumedCount, " +
        "COUNT(*) AS entryCount, " +
        "MAX(COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.publishedAt), '')), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.createdAt), '')))) AS latestEntryAt " +
        "FROM feed_sources fs " +
        "INNER JOIN entries fe ON fe.id = fs.collectionId " +
        "INNER JOIN collection_entries ce ON ce.collectionId = fs.collectionId " +
        "INNER JOIN entries e ON e.id = ce.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE fe.mergedIntoId IS NULL "

private const val FEED_STATS_TAIL_WHERE_GROUP =
    "AND $IS_LIVE_ITEM_WHERE " +
        "AND ce.collectionId = $FEED_ID_SUBQUERY " +
        "GROUP BY ce.collectionId"

internal const val FEED_STATS_SQL = "$FEED_STATS_SELECT_FROM$FEED_STATS_TAIL_WHERE_GROUP"

internal const val FEED_STATS_BY_IDS_SQL =
    "${FEED_STATS_SELECT_FROM}AND fs.collectionId IN (:feedIds) $FEED_STATS_TAIL_WHERE_GROUP"

internal const val TAG_UNREAD_COUNTS_SQL =
    "SELECT ce.collectionId AS id, COUNT(DISTINCT ce.entryId) AS unreadCount " +
        "FROM collection_specs cs " +
        "INNER JOIN entries te ON te.id = cs.collectionId " +
        "INNER JOIN collection_entries ce ON ce.collectionId = cs.collectionId " +
        "INNER JOIN entries e ON e.id = ce.entryId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs.role = 'tag' AND te.mergedIntoId IS NULL " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND NOT $IS_ARCHIVED_ES_EXPR " +
        "AND NOT $IS_FINISHED_EXPR " +
        "GROUP BY ce.collectionId"

internal const val LEGACY_FEED_LINKS_FOR_ENTRIES_SQL =
    "SELECT ce.entryId AS entryId, ce.collectionId AS collectionId, ce.addedAt AS addedAt " +
        "FROM (" +
        "SELECT cs.collectionId AS collectionId " +
        "FROM collection_specs cs " +
        "WHERE cs.role = 'feed' " +
        "AND cs.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collectionId = cs.collectionId) " +
        "UNION " +
        "SELECT e_f.id AS collectionId " +
        "FROM entries e_f " +
        "LEFT JOIN collection_specs cs ON cs.collectionId = e_f.id " +
        "WHERE e_f.kind IN ('publication', 'podcast', 'channel', 'collection') " +
        "AND cs.collectionId IS NULL " +
        "AND e_f.id NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collectionId = e_f.id)" +
        ") legacy_feeds " +
        "INNER JOIN collection_entries ce ON ce.collectionId = legacy_feeds.collectionId " +
        "WHERE ce.entryId IN (:entryIds)"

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
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_links'), 0) AS entryLinksStamp"

internal const val DIARY_ACTIVE_ENTRY_WHERE = "(e.mergedIntoId IS NULL OR e.mergedIntoId = '')"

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
        "INNER JOIN entries e ON e.id = cl.entryId " +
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
        "INNER JOIN entries e ON e.id = cl.entryId " +
        "WHERE cl.status = 'started' " +
        "AND $DIARY_VISIBLE_ENTRY_WHERE " +
        ") " +
        "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM started_candidates cl " +
        "INNER JOIN entries e ON e.id = cl.entryId " +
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
        "fs.volumeBoost AS volumeBoost " +
        "FROM feed_sources fs " +
        "INNER JOIN entries e ON e.id = fs.collectionId " +
        "WHERE e.mergedIntoId IS NULL"
