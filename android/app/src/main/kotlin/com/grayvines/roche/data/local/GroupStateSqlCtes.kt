@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.model.IN_PROGRESS_MAX_PROGRESS
import com.grayvines.roche.model.IN_PROGRESS_MIN_PROGRESS

/*
 * Composable, link-driven CTE builders for Android simulcast + rebroadcast group state.
 *
 * Why `AS MATERIALIZED` is omitted:
 * Room3's compile-time ANTLR SQLite grammar does not yet accept SQLite 3.35's `AS MATERIALIZED (`
 * hint inside `@Query` annotations. Single-evaluation materialization is still guaranteed by
 * SQLite 3.35+ here because:
 * 1. Multi-reference CTEs (`_dead_e`, `_sim_live`, `_sim`, `_reb_raw`, `_reb`, `_sim_d`, `_reb_d`,
 *    `_sim_c`, `_reb_c`, `_prot_up_next`, `_prot_active`, `_prot_self`) are automatically
 *    materialized once by SQLite's planner.
 * 2. Single-reference lookup CTEs (`_prop_d`, `_prop_c`, `_reb_sh`, `_reb_sh_tag`,
 *    `_sim_sh_global`, `_sim_sh_starred`, `_prot_ids`) are consumed strictly via non-correlated
 *    `IN (SELECT ...)` `LIST SUBQUERY` predicates, which SQLite evaluates once into an ephemeral
 *    B-tree + Bloom filter.
 * 3. Driving candidate CTEs (`_in_progress_candidates`, `_all_consumed_ids`) are compound `UNION`
 *    queries joined via `CROSS JOIN`, which SQLite's flattener cannot flatten into the outer join.
 *
 * Planner rule: every join from a small link/candidate CTE into a large indexed table (`entries`,
 * `entry_state`, `collection_entries`) uses `CROSS JOIN` (or `EXISTS`) so Android's bundled SQLite
 * drives from the small CTE rather than scanning the large table.
 */

private const val ENTRY_A_SIMULCAST_RANK_SQL = "CASE e_a.kind $SIMULCAST_RANK_WHEN_CLAUSES"

private const val ENTRY_B_SIMULCAST_RANK_SQL = "CASE e_b.kind $SIMULCAST_RANK_WHEN_CLAUSES"

private const val B_OUTRANKS_A_SQL =
    "($ENTRY_B_SIMULCAST_RANK_SQL < $ENTRY_A_SIMULCAST_RANK_SQL " +
        "OR ($ENTRY_B_SIMULCAST_RANK_SQL = $ENTRY_A_SIMULCAST_RANK_SQL AND e_b.id < e_a.id))"

// Android liveness excludes both merged entries and soft-deleted inbox entries.
// Use `SELECT +id` with `mergedIntoId > ''` so SQLite always seeks the non-partial
// `index_entries_mergedIntoId` B-tree instead of full-scanning `entries` via PK order.
internal const val CTE_MERGED_ENTRIES =
    "_merged(id) AS (SELECT +id FROM entries WHERE mergedIntoId > '')"

internal const val CTE_DEAD_E =
    "_dead_e(id) AS (" +
        "SELECT +id FROM entries WHERE mergedIntoId > '' " +
        "UNION " +
        "SELECT entryId FROM entry_state WHERE inboxState = 'deleted')"

private const val CTE_DEAD_E_FROM_MERGED =
    "$CTE_MERGED_ENTRIES, " +
        "_dead_e(id) AS (" +
        "SELECT id FROM _merged " +
        "UNION " +
        "SELECT entryId FROM entry_state WHERE inboxState = 'deleted')"

// Scan entry_links once into `_sim_live` (`DISTINCT` acts as a SQLite materialization barrier so
// multi-branch references never inline or rebuild `_dead_e` Bloom filters), then mirror into
// `_sim`.
private const val CTE_SIM =
    "_sim_live(a, b) AS (" +
        "SELECT DISTINCT entry_a_id, entry_b_id FROM entry_links " +
        "WHERE status = 'linked' " +
        "AND entry_a_id NOT IN (SELECT id FROM _dead_e) " +
        "AND entry_b_id NOT IN (SELECT id FROM _dead_e)), " +
        "_sim(a, b) AS (" +
        "SELECT a, b FROM _sim_live " +
        "UNION ALL " +
        "SELECT b, a FROM _sim_live)"

// Scan rebroadcast_links once into `_reb_raw` (`DISTINCT` acts as a SQLite materialization
// barrier), reused by `_reb`, `_reb_sh`, `_reb_sh_tag`, `_prot_ids`, and `_in_progress_candidates`.
private const val CTE_REB_RAW =
    "_reb_raw(orig, reb, has_updates) AS (" +
        "SELECT DISTINCT original_entry_id, rebroadcast_entry_id, has_updates " +
        "FROM rebroadcast_links " +
        "WHERE status = 'linked' " +
        "AND original_entry_id NOT IN (SELECT id FROM _dead_e) " +
        "AND rebroadcast_entry_id NOT IN (SELECT id FROM _dead_e))"

private const val CTE_REB =
    "_reb(a, b) AS (" +
        "SELECT orig, reb FROM _reb_raw " +
        "UNION " +
        "SELECT reb, orig FROM _reb_raw WHERE has_updates = 0)"

private const val CTE_PROP_DISMISSED =
    "_sim_d(id) AS (" +
        "SELECT DISTINCT s.a FROM _sim s " +
        "CROSS JOIN entry_state es_sd ON es_sd.entryId = s.b " +
        "WHERE es_sd.inboxState = 'dismissed'), " +
        "_reb_d(id) AS (" +
        "SELECT r.a FROM _reb r " +
        "CROSS JOIN entry_state es_rd ON es_rd.entryId = r.b " +
        "WHERE es_rd.inboxState = 'dismissed' " +
        "UNION " +
        "SELECT r.a FROM _reb r WHERE r.b IN (SELECT id FROM _sim_d)), " +
        "_prop_d(id) AS (" +
        "SELECT id FROM _sim_d " +
        "UNION SELECT id FROM _reb_d " +
        "UNION SELECT s.a FROM _sim s WHERE s.b IN (SELECT id FROM _reb_d))"

private const val CTE_PROP_CONSUMED =
    "_sim_c(id) AS (" +
        "SELECT DISTINCT s.a FROM _sim s " +
        "WHERE EXISTS (SELECT 1 FROM consumption_log cl_sc " +
        "WHERE cl_sc.entryId = s.b AND cl_sc.status = 'consumed')), " +
        "_reb_c(id) AS (" +
        "SELECT r.a FROM _reb r " +
        "WHERE EXISTS (SELECT 1 FROM consumption_log cl_rc " +
        "WHERE cl_rc.entryId = r.b AND cl_rc.status = 'consumed') " +
        "UNION " +
        "SELECT r.a FROM _reb r WHERE r.b IN (SELECT id FROM _sim_c)), " +
        "_prop_c(id) AS (" +
        "SELECT id FROM _sim_c " +
        "UNION SELECT id FROM _reb_c " +
        "UNION SELECT s.a FROM _sim s WHERE s.b IN (SELECT id FROM _reb_c))"

private const val CTE_REB_SH =
    "_reb_sh(id) AS (" +
        "SELECT DISTINCT r.orig FROM _reb_raw r " +
        "CROSS JOIN entry_state es_r ON es_r.entryId = r.reb " +
        "WHERE es_r.inboxState IN ('unread', 'dismissed'))"

private const val CTE_REB_SH_TAG =
    "_reb_sh_tag(key) AS (" +
        "SELECT DISTINCT r.orig || char(31) || ce_rb.collectionId FROM _reb_raw r " +
        "CROSS JOIN entry_state es_r ON es_r.entryId = r.reb " +
        "CROSS JOIN collection_entries ce_rb ON ce_rb.entryId = r.reb " +
        "CROSS JOIN collection_specs cs_rb " +
        "ON cs_rb.collectionId = ce_rb.collectionId AND cs_rb.role = 'tag' " +
        "WHERE es_r.inboxState IN ('unread', 'dismissed'))"

private const val CTE_SIM_SH_GLOBAL =
    "_sim_sh_global(id) AS (" +
        "SELECT DISTINCT s.a FROM _sim s " +
        "CROSS JOIN entries e_a ON e_a.id = s.a " +
        "CROSS JOIN entries e_b ON e_b.id = s.b " +
        "CROSS JOIN entry_state es_b ON es_b.entryId = s.b " +
        "WHERE es_b.inboxState IN ('unread', 'dismissed') " +
        "AND $B_OUTRANKS_A_SQL " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "CROSS JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "CROSS JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_b.id AND +fe_sfi.mergedIntoId IS NULL))"

private const val CTE_SIM_SH_STARRED =
    "_sim_sh_starred(id) AS (" +
        "SELECT DISTINCT s.a FROM _sim s " +
        "CROSS JOIN entries e_a ON e_a.id = s.a " +
        "CROSS JOIN entries e_b ON e_b.id = s.b " +
        "CROSS JOIN entry_state es_b ON es_b.entryId = s.b " +
        "WHERE es_b.inboxState IN ('unread', 'dismissed') " +
        "AND $B_OUTRANKS_A_SQL " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sfi " +
        "CROSS JOIN feed_sources fs_sfi ON fs_sfi.collectionId = ce_sfi.collectionId " +
        "CROSS JOIN entries fe_sfi ON fe_sfi.id = fs_sfi.collectionId " +
        "WHERE ce_sfi.entryId = e_b.id AND fs_sfi.showInInbox = 1 " +
        "AND +fe_sfi.mergedIntoId IS NULL) " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_sst " +
        "WHERE ce_sst.collectionId = '$STARRED_COLLECTION_ID' AND ce_sst.entryId = e_b.id))"

private const val CTE_PROT =
    "_prot_up_next(id) AS (" +
        "SELECT entryId FROM collection_entries " +
        "WHERE collectionId = '$UP_NEXT_COLLECTION_ID'), " +
        "_prot_active(id) AS (" +
        "SELECT entryId FROM entry_state " +
        "WHERE progress >= $IN_PROGRESS_MIN_PROGRESS AND progress < $IN_PROGRESS_MAX_PROGRESS " +
        "UNION " +
        "SELECT cl_st.entryId FROM consumption_log cl_st " +
        "WHERE cl_st.status = 'started' " +
        "AND NOT EXISTS (SELECT 1 FROM consumption_log cl_term " +
        "WHERE cl_term.entryId = cl_st.entryId " +
        "AND cl_term.status IN ('consumed', 'abandoned') " +
        "AND COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_term.ts), cl_term.ts) >= " +
        "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl_st.ts), cl_st.ts))), " +
        "_prot_self(id) AS (" +
        "SELECT id FROM _prot_up_next UNION SELECT id FROM _prot_active), " +
        "_prot_ids(id) AS (" +
        "SELECT id FROM _prot_self " +
        "UNION " +
        "SELECT s.a FROM _sim s WHERE s.b IN (SELECT id FROM _prot_self) " +
        "UNION " +
        "SELECT r.reb FROM _reb_raw r WHERE r.orig IN (SELECT id FROM _prot_up_next) " +
        "UNION " +
        "SELECT r.reb FROM _reb_raw r " +
        "WHERE r.orig IN (SELECT p.id FROM _prot_active p " +
        "LEFT JOIN entry_state es_p ON es_p.entryId = p.id " +
        "WHERE COALESCE(es_p.inboxState, 'none') != 'dismissed') " +
        "UNION " +
        "SELECT r.orig FROM _reb_raw r " +
        "WHERE r.has_updates = 0 AND r.reb IN (SELECT id FROM _prot_self))"

private const val CTE_IN_PROGRESS_CANDIDATES =
    "_in_progress_candidates(id) AS (" +
        "SELECT entryId FROM entry_state WHERE progress > 0.0 AND progress < 1.0 " +
        "UNION " +
        "SELECT r.orig FROM _reb_raw r " +
        "CROSS JOIN entry_state es_p ON es_p.entryId = r.reb " +
        "WHERE r.has_updates = 0 AND es_p.progress > 0.0 AND es_p.progress < 1.0 " +
        "UNION " +
        "SELECT r.reb FROM _reb_raw r " +
        "CROSS JOIN entry_state es_p ON es_p.entryId = r.orig " +
        "WHERE r.has_updates = 0 AND es_p.progress > 0.0 AND es_p.progress < 1.0)"

private const val CTE_ALL_CONSUMED_IDS =
    "_all_consumed_ids(id) AS (" +
        "SELECT DISTINCT cl.entryId FROM consumption_log cl " +
        "WHERE cl.status = 'consumed' " +
        "AND cl.entryId NOT IN (SELECT id FROM _dead_e) " +
        "UNION SELECT id FROM _prop_c)"

private const val CTE_EXCL_GLOBAL_UNREAD =
    "_excl(id) AS (" +
        "SELECT id FROM _dead_e " +
        "UNION SELECT id FROM _prop_d " +
        "UNION SELECT id FROM _prop_c " +
        "UNION SELECT id FROM _reb_sh " +
        "UNION SELECT id FROM _sim_sh_global)"

private const val CTE_FEED_EXCL =
    "_feed_excl(id) AS (SELECT id FROM _prop_d UNION SELECT id FROM _reb_sh)"

private const val CTE_SHOWN_FEEDS =
    "_shown_feeds(id) AS (" +
        "SELECT fs.collectionId FROM feed_sources fs " +
        "CROSS JOIN entries fe ON fe.id = fs.collectionId " +
        "WHERE fs.showInInbox = 1 AND +fe.mergedIntoId IS NULL)"

private const val CTE_BASE_PROP =
    "$CTE_DEAD_E, $CTE_SIM, $CTE_REB_RAW, $CTE_REB, $CTE_PROP_DISMISSED, $CTE_PROP_CONSUMED"

internal const val GROUP_PROP_DISMISSED_ONLY_CTES =
    "WITH $CTE_DEAD_E, $CTE_SIM, $CTE_REB_RAW, $CTE_REB, $CTE_PROP_DISMISSED "

internal const val GROUP_INBOX_GLOBAL_CTES = "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL "

internal const val GROUP_INBOX_GLOBAL_UNREAD_CTES =
    "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL, $CTE_EXCL_GLOBAL_UNREAD "

internal const val GROUP_INBOX_GLOBAL_SHOWN_CTES =
    "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL, $CTE_EXCL_GLOBAL_UNREAD, $CTE_SHOWN_FEEDS "

internal const val GROUP_INBOX_GLOBAL_BATCH_CTES =
    "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL, $CTE_PROT "

internal const val GROUP_INBOX_GLOBAL_BATCH_EXCL_CTES =
    "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL, $CTE_EXCL_GLOBAL_UNREAD, $CTE_PROT "

internal const val GROUP_INBOX_GLOBAL_BATCH_SHOWN_CTES =
    "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_SIM_SH_GLOBAL, $CTE_EXCL_GLOBAL_UNREAD, $CTE_PROT, " +
        "$CTE_SHOWN_FEEDS "

internal const val GROUP_FEED_STATS_CTES =
    "WITH $CTE_DEAD_E_FROM_MERGED, $CTE_SIM, $CTE_REB_RAW, $CTE_REB, " +
        "$CTE_PROP_DISMISSED, $CTE_PROP_CONSUMED, $CTE_REB_SH, $CTE_FEED_EXCL "

internal const val IN_SHOWN_FEEDS_ES_EXISTS_EXPR =
    "EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "WHERE ce_fi.entryId = es.entryId " +
        "AND +ce_fi.collectionId IN (SELECT id FROM _shown_feeds))"

internal const val GROUP_INBOX_FINISHED_CTES =
    "WITH $CTE_DEAD_E, $CTE_SIM, $CTE_REB_RAW, $CTE_REB, $CTE_PROP_CONSUMED, " +
        "$CTE_SIM_SH_GLOBAL, $CTE_ALL_CONSUMED_IDS "

internal const val GROUP_INBOX_STARRED_SHADOW_CTES =
    "WITH $CTE_DEAD_E, $CTE_SIM, $CTE_SIM_SH_STARRED "

internal const val GROUP_INBOX_STARRED_BATCH_CTES =
    "WITH $CTE_BASE_PROP, $CTE_SIM_SH_STARRED, $CTE_PROT "

internal const val GROUP_FEED_CTES = "WITH $CTE_BASE_PROP, $CTE_REB_SH "

internal const val GROUP_FEED_BATCH_CTES = "WITH $CTE_BASE_PROP, $CTE_REB_SH, $CTE_PROT "

internal const val GROUP_TAG_CTES = "WITH $CTE_BASE_PROP, $CTE_REB_SH_TAG "

internal const val GROUP_TAG_BATCH_CTES = "WITH $CTE_BASE_PROP, $CTE_REB_SH_TAG, $CTE_PROT "

internal const val GROUP_IN_PROGRESS_CTES = "WITH $CTE_BASE_PROP, $CTE_IN_PROGRESS_CANDIDATES "

internal const val IS_PROPAGATED_DISMISSED_CTE_EXPR = "(e.id IN (SELECT id FROM _prop_d))"

internal const val IS_GROUP_DISMISSED_CTE_EXPR =
    "(COALESCE(es.inboxState, 'none') = 'dismissed' OR $IS_PROPAGATED_DISMISSED_CTE_EXPR)"

internal const val IS_FINISHED_CTE_EXPR =
    "(e.id IN (SELECT id FROM _prop_c) " +
        "OR EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = e.id AND cl_fin.status = 'consumed'))"

internal const val IS_ARCHIVED_CTE_EXPR =
    "($IS_GROUP_DISMISSED_CTE_EXPR OR $READ_NON_WANT_ARCHIVED_E_EXPR)"

internal const val IS_SHADOWED_BY_NEWER_REBROADCAST_CTE_EXPR = "(e.id IN (SELECT id FROM _reb_sh))"

internal const val IS_SHADOWED_BY_TAG_REBROADCAST_CE_CTE_EXPR =
    "((e.id || char(31) || ce.collectionId) IN (SELECT key FROM _reb_sh_tag))"

internal const val IS_SHADOWED_BY_TAG_REBROADCAST_CS_TG_CTE_EXPR =
    "((e.id || char(31) || cs_tg.collectionId) IN (SELECT key FROM _reb_sh_tag))"

internal const val IS_SHADOWED_IN_GLOBAL_INBOX_CTE_EXPR =
    "(e.id IN (SELECT id FROM _sim_sh_global))"

internal const val IS_SHADOWED_IN_STARRED_INBOX_CTE_EXPR =
    "(e.id IN (SELECT id FROM _sim_sh_starred))"

internal const val IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR = "(e.id IN (SELECT id FROM _prot_ids))"

internal const val INBOX_STATUS_FILTER_CTE_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'unread' AND NOT $IS_ARCHIVED_CTE_EXPR AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_CTE_EXPR) " +
        "OR (:statusMode = 'archived' AND $IS_ARCHIVED_CTE_EXPR AND NOT $IS_FINISHED_CTE_EXPR) " +
        "OR (:statusMode = 'finished' AND $IS_FINISHED_CTE_EXPR) " +
        "OR (:statusMode = 'starred' AND $IS_FAVORITE_EXPR))"

internal const val TAG_SCOPED_STATUS_FILTER_CTE_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'unread' AND NOT $IS_ARCHIVED_CTE_EXPR AND NOT $IS_FINISHED_CTE_EXPR " +
        "AND NOT $IS_SHADOWED_BY_TAG_REBROADCAST_CS_TG_CTE_EXPR) " +
        "OR (:statusMode = 'archived' AND $IS_ARCHIVED_CTE_EXPR AND NOT $IS_FINISHED_CTE_EXPR) " +
        "OR (:statusMode = 'finished' AND $IS_FINISHED_CTE_EXPR) " +
        "OR (:statusMode = 'starred' AND $IS_FAVORITE_EXPR))"

internal const val ENTRY_STATE_ORDER_BY_SORT_TS_DESC = "ORDER BY es.sortTs DESC, es.entryId DESC"

/**
 * Equivalent to `ce.collectionId = FEED_ID_SUBQUERY` when `ce.collectionId` is already joined to
 * `feed_sources`. Uses `index_collection_entries_entryId_addedAt_collectionId` and stops at row 1
 * for single-feed entries without running the full correlated `FEED_ID_SUBQUERY`.
 */
internal const val IS_PRIMARY_FEED_CE_PREDICATE =
    "ce.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND NOT EXISTS (SELECT 1 FROM collection_entries ce_f " +
        "LEFT JOIN collection_specs cs_f ON cs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = ce.entryId " +
        "AND ce_f.addedAt <= ce.addedAt " +
        "AND (ce_f.addedAt < ce.addedAt OR ce_f.collectionId < ce.collectionId) " +
        "AND ce_f.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND (EXISTS (SELECT 1 FROM feed_sources fs_x WHERE fs_x.collectionId = ce_f.collectionId) " +
        "OR cs_f.role = 'feed' " +
        "OR (cs_f.collectionId IS NULL AND NOT EXISTS (" +
        "SELECT 1 FROM entries e_f WHERE e_f.id = ce_f.collectionId " +
        "AND e_f.kind NOT IN ('publication', 'podcast', 'channel', 'collection')))))"

/**
 * Equivalent to `FEED_ID_SUBQUERY = :feedId` for `ce_sc` rows where `ce_sc.collectionId = :feedId`.
 * Validates once that `:feedId` is a feed collection and stops on row 1 of
 * `index_collection_entries_entryId_addedAt_collectionId` for single-feed entries.
 */
internal const val IS_PRIMARY_FEED_CE_SC_PREDICATE =
    ":feedId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND (EXISTS (SELECT 1 FROM feed_sources fs_self WHERE fs_self.collectionId = :feedId) " +
        "OR EXISTS (SELECT 1 FROM collection_specs cs_self " +
        "WHERE cs_self.collectionId = :feedId AND cs_self.role = 'feed') " +
        "OR (NOT EXISTS (SELECT 1 FROM collection_specs cs_self " +
        "WHERE cs_self.collectionId = :feedId) " +
        "AND NOT EXISTS (SELECT 1 FROM entries e_self WHERE e_self.id = :feedId " +
        "AND e_self.kind NOT IN ('publication', 'podcast', 'channel', 'collection')))) " +
        "AND NOT EXISTS (SELECT 1 FROM collection_entries ce_f " +
        "LEFT JOIN collection_specs cs_f ON cs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = ce_sc.entryId " +
        "AND ce_f.addedAt <= ce_sc.addedAt " +
        "AND (ce_f.addedAt < ce_sc.addedAt OR ce_f.collectionId < ce_sc.collectionId) " +
        "AND ce_f.collectionId NOT IN ($SYSTEM_COLLECTION_IDS_SQL) " +
        "AND (EXISTS (SELECT 1 FROM feed_sources fs_x WHERE fs_x.collectionId = ce_f.collectionId) " +
        "OR cs_f.role = 'feed' " +
        "OR (cs_f.collectionId IS NULL AND NOT EXISTS (" +
        "SELECT 1 FROM entries e_f WHERE e_f.id = ce_f.collectionId " +
        "AND e_f.kind NOT IN ('publication', 'podcast', 'channel', 'collection')))))"
