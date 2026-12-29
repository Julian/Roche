@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import com.grayvines.roche.core.STARRED_COLLECTION_ID

/*
 * Fused correlated index-probe SQL builders and no-`entry_content` variants for bounded `LIMIT`
 * and tiny-set Inbox queries.
 *
 * Why correlated probes beat 8-CTE materialization on bounded `LIMIT` and tiny-set queries:
 * Materializing `_dead_e`, `_sim`, `_reb_raw`, `_reb`, `_prop_d`, `_prop_c`, `_reb_sh`, and
 * `_sim_sh_global` scans the entire historical `rebroadcast_links` (~3.2k rows) + merged `entries`
 * (~4.3k rows) graph and probes `entry_state` + `consumption_log` thousands of times up front
 * (~33 ms on desktop, >150 ms on mobile flash) even when the caller only needs `LIMIT 151` or
 * counts ~77 tag members across 7 tags.
 *
 * Fusing the link checks into one `NOT EXISTS` per edge table direction (`rebroadcast_links`
 * original/rebroadcast, `entry_links` a/b) means unlinked entries (>95% of inbox items) perform at
 * most 4 empty B-tree index probes and skip all nested 2-hop checks completely while preserving
 * 100% exact 2-hop (`sim <-> reb <-> sim`) dismissal, consumption, and shadowing semantics.
 *
 * Planner rule: every join into `entries` uses `CROSS JOIN` with `+mergedIntoId IS NULL` so
 * unanalyzed Android SQLite (without `sqlite_stat1`) never mistakes `index_entries_mergedIntoId`
 * for a selective equality driver over 100k+ live entries.
 */

private const val CORR_E_SIMULCAST_RANK_SQL = "CASE e.kind $SIMULCAST_RANK_WHEN_CLAUSES"

private const val CORR_SIB_OUTRANKS_E_SQL =
    "($ENTRY_SIB_SIMULCAST_RANK_SQL < $CORR_E_SIMULCAST_RANK_SQL " +
        "OR ($ENTRY_SIB_SIMULCAST_RANK_SQL = $CORR_E_SIMULCAST_RANK_SQL AND e_sib.id < e.id))"

private const val CORR_RN_SIM_PEER_HANDLED_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_pa " +
        "CROSS JOIN entries e_ps ON e_ps.id = el_pa.entry_b_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pa.entry_a_id = e_rn.id AND el_pa.status = 'linked' " +
        "AND +e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ps.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed'))) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_pb " +
        "CROSS JOIN entries e_ps ON e_ps.id = el_pb.entry_a_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pb.entry_b_id = e_rn.id AND el_pb.status = 'linked' " +
        "AND +e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ps.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed'))))"

private const val CORR_RO_SIM_PEER_HANDLED_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_pa " +
        "CROSS JOIN entries e_ps ON e_ps.id = el_pa.entry_b_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pa.entry_a_id = e_ro.id AND el_pa.status = 'linked' " +
        "AND +e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ps.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed'))) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_pb " +
        "CROSS JOIN entries e_ps ON e_ps.id = el_pb.entry_a_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pb.entry_b_id = e_ro.id AND el_pb.status = 'linked' " +
        "AND +e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ps.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed'))))"

internal const val CORR_REB_HANDLED_FOR_E_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_rn " +
        "CROSS JOIN entries e_rn ON e_rn.id = rl_rn.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rn ON es_rn.entryId = e_rn.id " +
        "WHERE rl_rn.original_entry_id = e.id AND rl_rn.status = 'linked' " +
        "AND +e_rn.mergedIntoId IS NULL AND COALESCE(es_rn.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rn.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_rn " +
        "WHERE cl_rn.entryId = e_rn.id AND cl_rn.status = 'consumed') " +
        "OR $CORR_RN_SIM_PEER_HANDLED_EXPR)) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_ro " +
        "CROSS JOIN entries e_ro ON e_ro.id = rl_ro.original_entry_id " +
        "LEFT JOIN entry_state es_ro ON es_ro.entryId = e_ro.id " +
        "WHERE rl_ro.rebroadcast_entry_id = e.id AND rl_ro.status = 'linked' " +
        "AND rl_ro.has_updates = 0 AND +e_ro.mergedIntoId IS NULL " +
        "AND COALESCE(es_ro.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ro.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ro " +
        "WHERE cl_ro.entryId = e_ro.id AND cl_ro.status = 'consumed') " +
        "OR $CORR_RO_SIM_PEER_HANDLED_EXPR)))"

internal const val CORR_REB_HANDLED_OR_SHADOWED_FOR_E_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_rn " +
        "CROSS JOIN entries e_rn ON e_rn.id = rl_rn.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rn ON es_rn.entryId = e_rn.id " +
        "WHERE rl_rn.original_entry_id = e.id AND rl_rn.status = 'linked' " +
        "AND +e_rn.mergedIntoId IS NULL AND COALESCE(es_rn.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rn.inboxState, 'none') IN ('unread', 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_rn " +
        "WHERE cl_rn.entryId = e_rn.id AND cl_rn.status = 'consumed') " +
        "OR $CORR_RN_SIM_PEER_HANDLED_EXPR)) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_ro " +
        "CROSS JOIN entries e_ro ON e_ro.id = rl_ro.original_entry_id " +
        "LEFT JOIN entry_state es_ro ON es_ro.entryId = e_ro.id " +
        "WHERE rl_ro.rebroadcast_entry_id = e.id AND rl_ro.status = 'linked' " +
        "AND rl_ro.has_updates = 0 AND +e_ro.mergedIntoId IS NULL " +
        "AND COALESCE(es_ro.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ro.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ro " +
        "WHERE cl_ro.entryId = e_ro.id AND cl_ro.status = 'consumed') " +
        "OR $CORR_RO_SIM_PEER_HANDLED_EXPR)))"

private const val CORR_REB_HANDLED_FOR_SIB_EXPR =
    "(EXISTS (SELECT 1 FROM rebroadcast_links rl_rn " +
        "CROSS JOIN entries e_rn ON e_rn.id = rl_rn.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_rn ON es_rn.entryId = e_rn.id " +
        "WHERE rl_rn.original_entry_id = e_sib.id AND rl_rn.status = 'linked' " +
        "AND +e_rn.mergedIntoId IS NULL AND COALESCE(es_rn.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_rn.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_rn " +
        "WHERE cl_rn.entryId = e_rn.id AND cl_rn.status = 'consumed') " +
        "OR $CORR_RN_SIM_PEER_HANDLED_EXPR)) " +
        "OR EXISTS (SELECT 1 FROM rebroadcast_links rl_ro " +
        "CROSS JOIN entries e_ro ON e_ro.id = rl_ro.original_entry_id " +
        "LEFT JOIN entry_state es_ro ON es_ro.entryId = e_ro.id " +
        "WHERE rl_ro.rebroadcast_entry_id = e_sib.id AND rl_ro.status = 'linked' " +
        "AND rl_ro.has_updates = 0 AND +e_ro.mergedIntoId IS NULL " +
        "AND COALESCE(es_ro.inboxState, 'none') != 'deleted' " +
        "AND (COALESCE(es_ro.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_ro " +
        "WHERE cl_ro.entryId = e_ro.id AND cl_ro.status = 'consumed') " +
        "OR $CORR_RO_SIM_PEER_HANDLED_EXPR)))"

private const val CORR_SIB_HANDLED_EXPR =
    "(COALESCE(es_sib.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_sib " +
        "WHERE cl_sib.entryId = e_sib.id AND cl_sib.status = 'consumed') " +
        "OR $CORR_REB_HANDLED_FOR_SIB_EXPR)"

internal const val CORR_SIM_HANDLED_FOR_E_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_sa " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL AND COALESCE(es_sib.inboxState, 'none') != 'deleted' " +
        "AND $CORR_SIB_HANDLED_EXPR) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_sb " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL AND COALESCE(es_sib.inboxState, 'none') != 'deleted' " +
        "AND $CORR_SIB_HANDLED_EXPR))"

private const val CORR_SIB_EXCLUDES_GLOBAL_UNREAD_EXPR =
    "($CORR_SIB_HANDLED_EXPR " +
        "OR ($ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL AND $CORR_SIB_OUTRANKS_E_SQL))"

internal const val CORR_SIM_EXCLUDES_GLOBAL_UNREAD_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_sa " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL AND COALESCE(es_sib.inboxState, 'none') != 'deleted' " +
        "AND $CORR_SIB_EXCLUDES_GLOBAL_UNREAD_EXPR) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_sb " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL AND COALESCE(es_sib.inboxState, 'none') != 'deleted' " +
        "AND $CORR_SIB_EXCLUDES_GLOBAL_UNREAD_EXPR))"

internal const val CORR_SHADOW_GLOBAL_INBOX_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_sa " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "CROSS JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND $ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL AND $CORR_SIB_OUTRANKS_E_SQL) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_sb " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "CROSS JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND $ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL AND $CORR_SIB_OUTRANKS_E_SQL))"

private const val CORR_SIB_IS_STARRED_SHOWN_INBOX_SQL =
    "(es_sib.inboxState IN ('unread', 'dismissed') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "CROSS JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "CROSS JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_sib.id AND fs_sfi.showInInbox = 1 " +
        "AND +fe_sfi.mergedIntoId IS NULL) " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sst " +
        "WHERE ce_sst.collectionId = '$STARRED_COLLECTION_ID' AND ce_sst.entryId = e_sib.id))"

internal const val CORR_SHADOW_STARRED_INBOX_EXPR =
    "(EXISTS (SELECT 1 FROM entry_links el_sa " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id " +
        "CROSS JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sa.entry_a_id = e.id AND el_sa.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND $CORR_SIB_IS_STARRED_SHOWN_INBOX_SQL AND $CORR_SIB_OUTRANKS_E_SQL) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_sb " +
        "CROSS JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id " +
        "CROSS JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE el_sb.entry_b_id = e.id AND el_sb.status = 'linked' " +
        "AND +e_sib.mergedIntoId IS NULL " +
        "AND $CORR_SIB_IS_STARRED_SHOWN_INBOX_SQL AND $CORR_SIB_OUTRANKS_E_SQL))"

internal const val CORR_TAG_REB_SHADOW_CS_EXPR =
    "EXISTS (SELECT 1 FROM rebroadcast_links rl_sh " +
        "CROSS JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id " +
        "CROSS JOIN entry_state es_rl_sh ON es_rl_sh.entryId = e_rl_sh.id " +
        "CROSS JOIN collection_entries ce_rb " +
        "ON ce_rb.collectionId = cs.collectionId AND ce_rb.entryId = e_rl_sh.id " +
        "WHERE rl_sh.original_entry_id = e.id AND rl_sh.status = 'linked' " +
        "AND +e_rl_sh.mergedIntoId IS NULL " +
        "AND es_rl_sh.inboxState IN ('unread', 'dismissed'))"

internal const val CORR_TAG_REB_SHADOW_CS_TG_EXPR =
    "EXISTS (SELECT 1 FROM rebroadcast_links rl_sh " +
        "CROSS JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id " +
        "CROSS JOIN entry_state es_rl_sh ON es_rl_sh.entryId = e_rl_sh.id " +
        "CROSS JOIN collection_entries ce_rb " +
        "ON ce_rb.collectionId = cs_tg.collectionId AND ce_rb.entryId = e_rl_sh.id " +
        "WHERE rl_sh.original_entry_id = e.id AND rl_sh.status = 'linked' " +
        "AND +e_rl_sh.mergedIntoId IS NULL " +
        "AND es_rl_sh.inboxState IN ('unread', 'dismissed'))"

internal const val CORR_FEED_SCOPED_STATUS_FILTER_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'unread' " +
        "AND COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND NOT $READ_NON_WANT_ARCHIVED_E_EXPR " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND NOT $CORR_REB_HANDLED_OR_SHADOWED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_HANDLED_FOR_E_EXPR) " +
        "OR (:statusMode = 'archived' AND $IS_ARCHIVED_ES_EXPR AND NOT $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'finished' AND $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'starred' AND $IS_FAVORITE_EXPR))"

internal const val CORR_TAG_SCOPED_STATUS_FILTER_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'unread' " +
        "AND COALESCE(es.inboxState, 'none') != 'dismissed' " +
        "AND NOT $READ_NON_WANT_ARCHIVED_E_EXPR " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND NOT $CORR_TAG_REB_SHADOW_CS_TG_EXPR " +
        "AND NOT $CORR_REB_HANDLED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_HANDLED_FOR_E_EXPR) " +
        "OR (:statusMode = 'archived' AND $IS_ARCHIVED_ES_EXPR AND NOT $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'finished' AND $IS_FINISHED_EXPR) " +
        "OR (:statusMode = 'starred' AND $IS_FAVORITE_EXPR))"

// --- Fast no-entry_content / correlated Inbox ID queries ---

internal const val VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $CORR_REB_HANDLED_OR_SHADOWED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_EXCLUDES_GLOBAL_UNREAD_EXPR " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL =
    "SELECT e.id FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "AND NOT $CONSUMED_LOG_EXISTS_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $CORR_REB_HANDLED_OR_SHADOWED_FOR_E_EXPR " +
        "AND NOT $CORR_SIM_EXCLUDES_GLOBAL_UNREAD_EXPR " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_RECENT_ALL_STATUS_UNREAD_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $CORR_SHADOW_GLOBAL_INBOX_EXPR " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_RECENT_ALL_STATUS_DISMISSED_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'dismissed' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $CORR_SHADOW_GLOBAL_INBOX_EXPR " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val VISIBLE_RECENT_ALL_STATUS_ALL_FORMAT_IDS_SQL =
    "SELECT r.id FROM (" +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_ALL_STATUS_UNREAD_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_ALL_STATUS_DISMISSED_BRANCH_SQL)" +
        ") r ORDER BY r.sortTs DESC, r.id DESC LIMIT :limit"

private const val VISIBLE_RECENT_ALL_FORMAT_UNREAD_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'unread' " +
        "AND (:statusMode != 'archived' OR es.entryId IN (SELECT id FROM _prop_d)) " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _sim_sh_global) " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_STATUS_FILTER_CTE_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_RECENT_ALL_FORMAT_DISMISSED_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'dismissed' " +
        "AND :statusMode != 'unread' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.entryId NOT IN (SELECT id FROM _sim_sh_global) " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND $INBOX_STATUS_FILTER_CTE_PREDICATE " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val VISIBLE_RECENT_ALL_FORMAT_INBOX_IDS_SQL =
    "${GROUP_INBOX_GLOBAL_CTES}SELECT r.id FROM (" +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_ALL_FORMAT_UNREAD_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($VISIBLE_RECENT_ALL_FORMAT_DISMISSED_BRANCH_SQL)" +
        ") r ORDER BY r.sortTs DESC, r.id DESC LIMIT :limit"

private const val VISIBLE_ARCHIVED_ALL_FORMAT_DISMISSED_BRANCH_SQL =
    "SELECT e.id AS id, es.sortTs AS sortTs " +
        "FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'dismissed' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $CORR_SHADOW_GLOBAL_INBOX_EXPR " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val VISIBLE_ARCHIVED_ALL_FORMAT_PROP_UNREAD_BRANCH_SQL =
    "SELECT e.id AS id, pu.sortTs AS sortTs " +
        "FROM (" +
        "SELECT es.entryId AS id, es.sortTs AS sortTs " +
        "FROM _prop_d p " +
        "CROSS JOIN entry_state es ON es.entryId = p.id " +
        "WHERE es.inboxState = 'unread' " +
        "ORDER BY es.sortTs DESC, es.entryId DESC LIMIT 2147483647" +
        ") pu " +
        "CROSS JOIN entries e ON e.id = pu.id " +
        "WHERE +e.mergedIntoId IS NULL " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "AND NOT $IS_FINISHED_EXPR " +
        "AND NOT $CORR_SHADOW_GLOBAL_INBOX_EXPR " +
        "LIMIT :limit"

internal const val VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL =
    "${GROUP_PROP_DISMISSED_ONLY_CTES}SELECT r.id FROM (" +
        "SELECT id, sortTs FROM ($VISIBLE_ARCHIVED_ALL_FORMAT_DISMISSED_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($VISIBLE_ARCHIVED_ALL_FORMAT_PROP_UNREAD_BRANCH_SQL)" +
        ") r ORDER BY r.sortTs DESC, r.id DESC LIMIT :limit"

internal const val VISIBLE_STARRED_ALL_FORMAT_INBOX_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_st " +
        "CROSS JOIN entries e ON e.id = ce_st.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND $VISIBLE_IN_FEED_INBOX_WHERE " +
        "AND NOT $CORR_SHADOW_STARRED_INBOX_EXPR " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val VISIBLE_FINISHED_ALL_FORMAT_INBOX_IDS_SQL =
    "${GROUP_INBOX_FINISHED_CTES}SELECT e.id FROM _all_consumed_ids c " +
        "CROSS JOIN entry_state es ON es.entryId = c.id " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE +e.mergedIntoId IS NULL " +
        "AND es.inboxState IN ('unread', 'dismissed') " +
        "AND NOT $IS_SHADOWED_IN_GLOBAL_INBOX_CTE_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_sc " +
        "LEFT JOIN entry_state es ON es.entryId = ce_sc.entryId " +
        "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (:statusMode != 'unread' OR COALESCE(es.inboxState, 'none') != 'dismissed') " +
        "AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        "AND $IS_PRIMARY_FEED_CE_SC_PREDICATE " +
        "AND $CORR_FEED_SCOPED_STATUS_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val FEED_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL =
    "SELECT e.id FROM collection_entries ce_sc " +
        "LEFT JOIN entry_state es ON es.entryId = ce_sc.entryId " +
        "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (:statusMode != 'unread' OR COALESCE(es.inboxState, 'none') != 'dismissed') " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $IS_PRIMARY_FEED_CE_SC_PREDICATE " +
        "AND $CORR_FEED_SCOPED_STATUS_FILTER_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL =
    "SELECT DISTINCT e.id FROM collection_specs cs_tg " +
        "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "LEFT JOIN entry_state es ON es.entryId = ce_tg.entryId " +
        "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
        "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (:statusMode != 'unread' OR COALESCE(es.inboxState, 'none') != 'dismissed') " +
        "AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
        "AND $CORR_TAG_SCOPED_STATUS_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL =
    "SELECT DISTINCT e.id FROM collection_specs cs_tg " +
        "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "LEFT JOIN entry_state es ON es.entryId = ce_tg.entryId " +
        "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (:statusMode != 'unread' OR COALESCE(es.inboxState, 'none') != 'dismissed') " +
        "AND $IS_LIVE_ITEM_WHERE " +
        "AND $CORR_TAG_SCOPED_STATUS_FILTER_PREDICATE " +
        "AND $INBOX_FORMAT_FILTER_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

private const val RECENT_LIVE_UNREAD_BRANCH_SQL =
    "SELECT es.entryId AS id, es.sortTs AS sortTs FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'unread' AND +e.mergedIntoId IS NULL " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val RECENT_LIVE_DISMISSED_BRANCH_SQL =
    "SELECT es.entryId AS id, es.sortTs AS sortTs FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'dismissed' AND +e.mergedIntoId IS NULL " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val RECENT_LIVE_NONE_BRANCH_SQL =
    "SELECT es.entryId AS id, es.sortTs AS sortTs FROM entry_state es " +
        "CROSS JOIN entries e ON e.id = es.entryId " +
        "WHERE es.inboxState = 'none' AND +e.mergedIntoId IS NULL " +
        "AND (EXISTS (SELECT 1 FROM entry_content ec_li WHERE ec_li.entryId = es.entryId) " +
        "OR (e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "CROSS JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = es.entryId AND cs_li.role IN ('want', 'list')))) " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

private const val RECENT_LIVE_STATELESS_WANT_BRANCH_SQL =
    "SELECT e.id AS id, COALESCE(e.publishedAt, e.createdAt) AS sortTs " +
        "FROM collection_specs cs_li " +
        "CROSS JOIN collection_entries ce_li ON ce_li.collectionId = cs_li.collectionId " +
        "CROSS JOIN entries e ON e.id = ce_li.entryId " +
        "WHERE cs_li.role IN ('want', 'list') AND +e.mergedIntoId IS NULL " +
        "AND e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND NOT EXISTS (SELECT 1 FROM entry_state es_x WHERE es_x.entryId = e.id)"

private const val RECENT_LIVE_STATELESS_EC_BRANCH_SQL =
    "SELECT e.id AS id, COALESCE(e.publishedAt, e.createdAt) AS sortTs " +
        "FROM entry_content ec_only " +
        "LEFT JOIN entry_state es_x ON es_x.entryId = ec_only.entryId " +
        "CROSS JOIN entries e ON e.id = ec_only.entryId " +
        "WHERE es_x.entryId IS NULL AND +e.mergedIntoId IS NULL"

internal const val RECENT_LIVE_INBOX_ENTRY_IDS_SQL =
    "SELECT r.id FROM (" +
        "SELECT id, sortTs FROM ($RECENT_LIVE_UNREAD_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($RECENT_LIVE_DISMISSED_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM ($RECENT_LIVE_NONE_BRANCH_SQL) " +
        "UNION ALL " +
        "SELECT id, sortTs FROM (" +
        "$RECENT_LIVE_STATELESS_WANT_BRANCH_SQL " +
        "UNION " +
        "$RECENT_LIVE_STATELESS_EC_BRANCH_SQL" +
        ")" +
        ") r ORDER BY r.sortTs DESC, r.id DESC LIMIT :limit"

// --- No-entry_content Batch Dismiss Summary & IDs queries (formatMode == 'all') ---

private const val ES_EFFECTIVE_TS_NORM_EXPR =
    "CASE WHEN $IS_CANONICAL_MILLIS_UTC_SORT_TS_EXPR THEN es.sortTs " +
        "ELSE COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es.sortTs), '')), " +
        "(SELECT $ENTRY_EFFECTIVE_TS_NORM_EXPR FROM entries e WHERE e.id = es.entryId)) END"

private const val ES_BATCH_DISMISS_SUMMARY_COLUMNS =
    "es.entryId AS id, " +
        "CASE WHEN es.entryId IN (SELECT id FROM _prot_ids) THEN 1 ELSE 0 END AS isProtected, " +
        "$ES_EFFECTIVE_TS_NORM_EXPR AS effTs "

private const val VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE =
    "FROM entry_state es " +
        "WHERE es.inboxState = 'unread' " +
        "AND es.entryId NOT IN (SELECT id FROM _excl) " +
        "AND NOT EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = es.entryId AND cl_fin.status = 'consumed') " +
        "AND $IN_SHOWN_FEEDS_ES_EXISTS_EXPR "

private const val VISIBLE_STARRED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_st " +
        "CROSS JOIN entries e ON e.id = ce_st.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "WHERE ce_st.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_IN_STARRED_INBOX_CTE_EXPR " +
        "AND $VISIBLE_IN_SHOW_IN_INBOX_FEED_EXISTS "

private const val FEED_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_entries ce_sc " +
        "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "WHERE ce_sc.collectionId = :feedId " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND $FEED_ID_SUBQUERY = :feedId " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_CTE_EXPR "

private const val TAG_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE =
    "FROM collection_specs cs_tg " +
        "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
        "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
        "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
        "CROSS JOIN entry_state es ON es.entryId = e.id " +
        "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
        "AND LOWER(te_tg.title) = LOWER(:tagName) " +
        "AND +e.mergedIntoId IS NULL " +
        "AND es.inboxState = 'unread' " +
        "AND NOT $IS_PROPAGATED_DISMISSED_CTE_EXPR " +
        "AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_TAG_REBROADCAST_CS_TG_CTE_EXPR "

internal const val VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_INBOX_GLOBAL_BATCH_SHOWN_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $ES_BATCH_DISMISS_SUMMARY_COLUMNS" +
        "$VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE) sub"

internal const val VISIBLE_STARRED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_INBOX_STARRED_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $BATCH_DISMISS_SUMMARY_COLUMNS$VISIBLE_STARRED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE) sub"

internal const val FEED_SCOPED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_FEED_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT $BATCH_DISMISS_SUMMARY_COLUMNS$FEED_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val TAG_SCOPED_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL =
    "$GROUP_TAG_BATCH_CTES${BATCH_DISMISS_SUMMARY_OUTER_PREFIX}" +
        "SELECT DISTINCT $BATCH_DISMISS_SUMMARY_COLUMNS$TAG_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND (:starredOnly = 0 OR $IS_FAVORITE_EXPR)) sub"

internal const val BATCH_DISMISSIBLE_UNREAD_ALL_FORMAT_IDS_SQL =
    "${GROUP_INBOX_GLOBAL_BATCH_SHOWN_CTES}SELECT es.entryId " +
        "$VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND es.entryId NOT IN (SELECT id FROM _prot_ids) " +
        "AND (:cutoffIso IS NULL " +
        "OR $ES_EFFECTIVE_TS_NORM_EXPR < strftime('%Y-%m-%dT%H:%M:%fZ', :cutoffIso)) " +
        "$ENTRY_STATE_ORDER_BY_SORT_TS_DESC LIMIT :limit"

internal const val BATCH_DISMISSIBLE_STARRED_ALL_FORMAT_IDS_SQL =
    "${GROUP_INBOX_STARRED_BATCH_CTES}SELECT e.id " +
        "$VISIBLE_STARRED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val FEED_SCOPED_BATCH_DISMISSIBLE_ALL_FORMAT_IDS_SQL =
    "${GROUP_FEED_BATCH_CTES}SELECT e.id " +
        "$FEED_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"

internal const val TAG_SCOPED_BATCH_DISMISSIBLE_ALL_FORMAT_IDS_SQL =
    "${GROUP_TAG_BATCH_CTES}SELECT DISTINCT e.id " +
        "$TAG_SCOPED_ALL_FORMAT_BATCH_DISMISS_FROM_WHERE" +
        "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR " +
        "AND $OLDER_THAN_CUTOFF_PREDICATE " +
        "$INBOX_ORDER_BY_DESC LIMIT :limit"
