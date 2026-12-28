use sqlx::{Sqlite, SqliteConnection};

use super::{
    super::models::{SyncEntityCounts, SyncResetReason},
    OutgoingSyncOptions, SyncClockRow, SyncPageDelta, SyncPageWindow, SyncRepo,
};
use crate::db::DbResult as Result;

#[derive(sqlx::FromRow)]
pub(super) struct SyncCandidateRow {
    pub(super) sync_seq: i64,
    pub(super) est_bytes: i64,
}

#[derive(sqlx::FromRow)]
struct RawRemainingCountsRow {
    total_entries: i64,
    feeds: i64,
    collections: i64,
    excluded_entries: i64,
    total_collection_entries: i64,
    excluded_collection_entries: i64,
    collection_generators: i64,
    consumption_log: i64,
    comparisons: i64,
    tombstones: i64,
    boards: i64,
    board_item_states: i64,
    feed_links: i64,
    entry_links: i64,
    rebroadcast_links: i64,
    rebroadcast_cues: i64,
}

const REMAINING_SYNC_COUNTS_BIND_COUNT: usize = 16;

/// Counts remaining syncable rows above `cutoff_seq` across all 10 sync tables using pure covering
/// `idx_*_sync_seq` index range scans on every large table.
///
/// The tiny `feed_sources` and `collection_specs` metadata tables drive `CROSS JOIN` PK lookups
/// against `entries` and `collection_entries` (preventing SQLite from reordering the join into an
/// `O(N)` heap scan of `entries`), yielding mutually exclusive `feeds`, `collections`,
/// `excluded_entries`, and derived `items = total_entries - feeds - collections - excluded_entries`
/// as well as `collection_entries` excluding dynamic collections.
const REMAINING_SYNC_COUNTS_SQL: &str = "
    SELECT
        (SELECT COUNT(*) FROM entries WHERE sync_seq > ?) AS total_entries,
        (SELECT COUNT(*)
         FROM feed_sources fs
         CROSS JOIN entries e ON e.id = fs.collection_id
         WHERE e.sync_seq > ?
           AND NOT EXISTS (
               SELECT 1 FROM collection_specs cs
               WHERE cs.collection_id = fs.collection_id
                 AND ((cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
                      OR cs.collection_role = 'system')
           )) AS feeds,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN entries e ON e.id = cs.collection_id
         WHERE e.sync_seq > ?
           AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collection_id = cs.collection_id)
           AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
           AND cs.collection_role != 'system') AS collections,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN entries e ON e.id = cs.collection_id
         WHERE e.sync_seq > ?
           AND ((cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
                OR cs.collection_role = 'system')) AS excluded_entries,
        (SELECT COUNT(*) FROM collection_entries WHERE sync_seq > ?) AS total_collection_entries,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN collection_entries ce ON ce.collection_id = cs.collection_id
         WHERE (cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
           AND ce.sync_seq > ?) AS excluded_collection_entries,
        (SELECT COUNT(*) FROM collection_generators WHERE sync_seq > ?) AS collection_generators,
        (SELECT COUNT(*) FROM consumption_log WHERE sync_seq > ?) AS consumption_log,
        (SELECT COUNT(*) FROM comparisons WHERE sync_seq > ?) AS comparisons,
        (SELECT COUNT(*) FROM sync_tombstones WHERE sync_seq > ?) AS tombstones,
        (SELECT COUNT(*) FROM boards WHERE sync_seq > ?) AS boards,
        (SELECT COUNT(*) FROM board_item_states WHERE sync_seq > ?) AS board_item_states,
        (SELECT COUNT(*) FROM feed_links WHERE sync_seq > ?) AS feed_links,
        (SELECT COUNT(*) FROM entry_links WHERE sync_seq > ?) AS entry_links,
        (SELECT COUNT(*) FROM rebroadcast_links WHERE sync_seq > ?) AS rebroadcast_links,
        (SELECT COUNT(*) FROM rebroadcast_cues WHERE sync_seq > ?) AS rebroadcast_cues
";

/// Pushes `ORDER BY sync_seq ASC LIMIT ?` into each `UNION ALL` arm so SQLite uses each table's
/// `idx_*_sync_seq` index instead of scanning and sorting every row above `effective_since`.
/// Uses `OCTET_LENGTH(...)` for O(1) UTF-8 byte-size estimation without reading overflow pages.
pub(in crate::db::sync) const PROBE_OUTGOING_CANDIDATES_SQL: &str = concat!(
    "SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                256 + OCTET_LENGTH(title) + COALESCE(OCTET_LENGTH(summary), 0)
                    + CASE WHEN ? = 0 OR content_sync_seq > ? THEN
                          COALESCE((
                              SELECT MIN(
                                  COALESCE(NULLIF(ec.content_html_bytes, 0), OCTET_LENGTH(ec.content_html), 0),
                                  512000
                              )
                              FROM entry_content ec WHERE ec.entry_id = entries.id
                          ), 0)
                      ELSE 0 END AS est_bytes
         FROM entries
         WHERE sync_seq > ? AND ",
    exclude_dynamic_or_system_collection_sql!(),
    " ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT ce.sync_seq, 128 AS est_bytes
         FROM collection_entries ce
         LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE ce.sync_seq > ?
           AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
         ORDER BY ce.sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 AS est_bytes
         FROM collection_generators
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 + COALESCE(OCTET_LENGTH(notes), 0) AS est_bytes
         FROM consumption_log
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 + OCTET_LENGTH(ordering_json) AS est_bytes
         FROM comparisons
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 + OCTET_LENGTH(natural_key) AS est_bytes
         FROM sync_tombstones
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                512 + CASE WHEN ? = 0 OR snapshot_sync_seq > ? THEN
                          COALESCE((
                              SELECT SUM(
                                  256 + OCTET_LENGTH(bi.title) + OCTET_LENGTH(bi.url)
                                      + COALESCE(OCTET_LENGTH(bi.summary), 0)
                                      + COALESCE(OCTET_LENGTH(bi.self_text_html), 0)
                              )
                              FROM board_items bi WHERE bi.board_id = boards.id
                          ), 0)
                      ELSE 0 END AS est_bytes
         FROM boards
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 AS est_bytes
         FROM board_item_states
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 AS est_bytes
         FROM feed_links
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 AS est_bytes
         FROM entry_links
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                256 + OCTET_LENGTH(reasons_json) + OCTET_LENGTH(update_reasons_json) AS est_bytes
         FROM rebroadcast_links
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                192 + OCTET_LENGTH(cues_json) + OCTET_LENGTH(update_reasons_json) AS est_bytes
         FROM rebroadcast_cues
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     ORDER BY sync_seq ASC
     LIMIT ?"
);

pub(in crate::db::sync) fn bind_probe_outgoing_candidates<O>(
    query: sqlx::query::QueryAs<'_, Sqlite, O, sqlx::sqlite::SqliteArguments>,
    effective_since: i64,
    content_since: i64,
    probe_limit: i64,
) -> sqlx::query::QueryAs<'_, Sqlite, O, sqlx::sqlite::SqliteArguments> {
    query
        // entries
        .bind(content_since)
        .bind(content_since)
        .bind(effective_since)
        .bind(probe_limit)
        // collection_entries
        .bind(effective_since)
        .bind(probe_limit)
        // collection_generators
        .bind(effective_since)
        .bind(probe_limit)
        // consumption_log
        .bind(effective_since)
        .bind(probe_limit)
        // comparisons
        .bind(effective_since)
        .bind(probe_limit)
        // sync_tombstones
        .bind(effective_since)
        .bind(probe_limit)
        // boards
        .bind(content_since)
        .bind(content_since)
        .bind(effective_since)
        .bind(probe_limit)
        // board_item_states
        .bind(effective_since)
        .bind(probe_limit)
        // feed_links
        .bind(effective_since)
        .bind(probe_limit)
        // entry_links
        .bind(effective_since)
        .bind(probe_limit)
        // rebroadcast_links
        .bind(effective_since)
        .bind(probe_limit)
        // rebroadcast_cues
        .bind(effective_since)
        .bind(probe_limit)
        // outer limit
        .bind(probe_limit)
}

impl SyncRepo<'_> {
    pub(super) async fn load_shrinking_sync_page_in_tx(
        conn: &mut SqliteConnection,
        candidates: &[SyncCandidateRow],
        effective_since: i64,
        content_since: i64,
        current_seq: i64,
        opts: &OutgoingSyncOptions<'_>,
    ) -> Result<(i64, bool, SyncPageDelta)> {
        let (mut cutoff_seq, mut has_more, mut used_bytes) = compute_sync_page_cutoff(
            candidates,
            effective_since,
            current_seq,
            opts.max_page_changes,
            opts.page_budget,
        );
        let mut distinct_seqs = distinct_candidate_seqs_up_to(candidates, cutoff_seq);
        let non_public_feed_ids = Self::load_non_public_feed_ids_in_tx(conn).await?;

        let delta = loop {
            let can_shrink = distinct_seqs.len() > 1;
            let stub_budget =
                if can_shrink { Some(opts.page_budget.saturating_sub(used_bytes)) } else { None };
            let window = SyncPageWindow {
                effective_since,
                content_since,
                cutoff_seq,
                stub_budget,
                now: opts.now,
                non_public_feed_ids: &non_public_feed_ids,
                echo_filter: opts.echo_filter,
            };
            if let Some(page) = Self::load_sync_page_delta_in_tx(conn, &window).await? {
                break page;
            }
            let next_len = (distinct_seqs.len() / 2).max(1);
            distinct_seqs.truncate(next_len);
            cutoff_seq = *distinct_seqs.last().unwrap_or(&cutoff_seq);
            has_more = cutoff_seq < current_seq;
            used_bytes = sum_candidate_bytes_up_to(candidates, cutoff_seq);
        };
        Ok((cutoff_seq, has_more, delta))
    }

    pub(super) async fn load_remaining_counts_in_tx(
        conn: &mut SqliteConnection,
        cutoff_seq: i64,
    ) -> Result<SyncEntityCounts> {
        let mut query = sqlx::query_as::<_, RawRemainingCountsRow>(REMAINING_SYNC_COUNTS_SQL);
        for _ in 0..REMAINING_SYNC_COUNTS_BIND_COUNT {
            query = query.bind(cutoff_seq);
        }
        let row = query.fetch_one(&mut *conn).await?;
        let to_u64 = |v: i64| u64::try_from(v.max(0)).unwrap_or(0);
        let total_entries = to_u64(row.total_entries);
        let feeds = to_u64(row.feeds);
        let collections = to_u64(row.collections);
        let excluded_entries = to_u64(row.excluded_entries);
        let items = total_entries
            .saturating_sub(feeds)
            .saturating_sub(collections)
            .saturating_sub(excluded_entries);
        let collection_entries = to_u64(row.total_collection_entries)
            .saturating_sub(to_u64(row.excluded_collection_entries));
        Ok(SyncEntityCounts {
            feeds,
            collections,
            items,
            collection_entries,
            collection_generators: to_u64(row.collection_generators),
            consumption_log: to_u64(row.consumption_log),
            comparisons: to_u64(row.comparisons),
            tombstones: to_u64(row.tombstones),
            boards: to_u64(row.boards),
            board_item_states: to_u64(row.board_item_states),
            feed_links: to_u64(row.feed_links),
            entry_links: to_u64(row.entry_links),
            rebroadcast_links: to_u64(row.rebroadcast_links),
            rebroadcast_cues: to_u64(row.rebroadcast_cues),
        })
    }

    pub(super) async fn probe_outgoing_candidates_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        content_since: i64,
        max_page_changes: usize,
    ) -> Result<Vec<SyncCandidateRow>> {
        let probe_limit = i64::try_from(max_page_changes.saturating_add(1)).unwrap_or(i64::MAX);
        let query = bind_probe_outgoing_candidates(
            sqlx::query_as::<_, SyncCandidateRow>(PROBE_OUTGOING_CANDIDATES_SQL),
            effective_since,
            content_since,
            probe_limit,
        );
        let rows = query.fetch_all(&mut *conn).await?;
        Ok(rows)
    }
}

pub(super) const fn resolve_sync_reset_reason(
    clamped_since: i64,
    clock: &SyncClockRow,
    forced_reset_reason: Option<SyncResetReason>,
    peer_resync_min_retained_seq: i64,
) -> Option<SyncResetReason> {
    if let Some(reason) = forced_reset_reason {
        return Some(reason);
    }
    if clamped_since > 0 && clamped_since > clock.current_seq {
        return Some(SyncResetReason::RestoreRollback);
    }
    if clamped_since > 0
        && clamped_since < clock.min_retained_seq
        && peer_resync_min_retained_seq < clock.min_retained_seq
    {
        return Some(SyncResetReason::TombstonesPruned);
    }
    None
}

fn compute_sync_page_cutoff(
    candidates: &[SyncCandidateRow],
    effective_since: i64,
    current_seq: i64,
    max_page_changes: usize,
    page_budget: usize,
) -> (i64, bool, usize) {
    let mut used_bytes: usize = 0;
    let mut last_seq = effective_since;
    let mut byte_truncated = false;
    for (accepted_count, cand) in candidates.iter().enumerate() {
        if accepted_count >= max_page_changes {
            break;
        }
        let row_bytes = usize::try_from(cand.est_bytes.max(0)).unwrap_or(0);
        if accepted_count > 0 && used_bytes.saturating_add(row_bytes) > page_budget {
            byte_truncated = true;
            break;
        }
        used_bytes = used_bytes.saturating_add(row_bytes);
        last_seq = cand.sync_seq;
    }
    let has_more =
        (byte_truncated || candidates.len() > max_page_changes) && last_seq < current_seq;
    let cutoff_seq = if has_more { last_seq } else { current_seq };
    (cutoff_seq, has_more, used_bytes)
}

fn distinct_candidate_seqs_up_to(candidates: &[SyncCandidateRow], cutoff_seq: i64) -> Vec<i64> {
    let mut seqs = Vec::new();
    for cand in candidates {
        if cand.sync_seq > cutoff_seq {
            break;
        }
        if seqs.last().copied() != Some(cand.sync_seq) {
            seqs.push(cand.sync_seq);
        }
    }
    seqs
}

fn sum_candidate_bytes_up_to(candidates: &[SyncCandidateRow], cutoff_seq: i64) -> usize {
    let mut total = 0usize;
    for cand in candidates {
        if cand.sync_seq > cutoff_seq {
            break;
        }
        total = total.saturating_add(usize::try_from(cand.est_bytes.max(0)).unwrap_or(0));
    }
    total
}

#[cfg(test)]
mod tests {
    use super::{
        PROBE_OUTGOING_CANDIDATES_SQL, REMAINING_SYNC_COUNTS_BIND_COUNT, REMAINING_SYNC_COUNTS_SQL,
        SyncCandidateRow, bind_probe_outgoing_candidates, compute_sync_page_cutoff,
    };

    #[test]
    fn compute_sync_page_cutoff_never_sets_has_more_at_current_seq() {
        // Duplicate sync_seq == current_seq rows exceeding byte budget must NOT set has_more.
        let byte_overflow_at_head = vec![
            SyncCandidateRow { sync_seq: 20, est_bytes: 1_000 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 1_000 },
        ];
        let (cutoff, has_more, _) =
            compute_sync_page_cutoff(&byte_overflow_at_head, 10, 20, 100, 1_500);
        assert_eq!(cutoff, 20);
        assert!(!has_more);

        // Duplicate sync_seq == current_seq rows exceeding max_page_changes must NOT set has_more.
        let count_overflow_at_head = vec![
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
        ];
        let (cutoff2, has_more2, _) =
            compute_sync_page_cutoff(&count_overflow_at_head, 10, 20, 2, 1_000_000);
        assert_eq!(cutoff2, 20);
        assert!(!has_more2);

        // Truncating strictly below current_seq still sets has_more = true.
        let multi_seq = vec![
            SyncCandidateRow { sync_seq: 11, est_bytes: 1_000 },
            SyncCandidateRow { sync_seq: 12, est_bytes: 1_000 },
        ];
        let (cutoff3, has_more3, _) = compute_sync_page_cutoff(&multi_seq, 10, 12, 100, 1_500);
        assert_eq!(cutoff3, 11);
        assert!(has_more3);
    }

    #[tokio::test]
    async fn probe_outgoing_candidates_uses_sync_seq_indexes_in_every_arm() {
        let db = crate::db::Db::connect("sqlite::memory:").await.expect("in-memory db");
        let explain_sql = format!("EXPLAIN QUERY PLAN {PROBE_OUTGOING_CANDIDATES_SQL}");
        let query = bind_probe_outgoing_candidates(
            sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql)),
            0,
            0,
            2_001,
        );
        let plan_rows = query.fetch_all(db.pool()).await.expect("explain plan");
        let details: Vec<&str> = plan_rows.iter().map(|(_, _, _, d)| d.as_str()).collect();
        let joined = details.join("\n");

        for expected_idx in [
            "idx_entries_sync_seq",
            "idx_collection_entries_sync_seq_collection",
            "idx_collection_generators_sync_seq",
            "idx_consumption_log_sync_seq",
            "idx_comparisons_sync_seq",
            "idx_sync_tombstones_sync_seq",
            "idx_boards_sync_seq",
            "idx_board_item_states_sync_seq",
            "idx_feed_links_sync_seq",
            "idx_entry_links_sync_seq",
            "idx_rebroadcast_links_sync_seq",
            "idx_rebroadcast_cues_sync_seq",
        ] {
            assert!(
                joined.contains(expected_idx),
                "expected query plan to use {expected_idx}:\n{joined}"
            );
        }
        assert!(
            joined.contains("USING COVERING INDEX idx_collection_entries_sync_seq_collection"),
            "expected collection_entries arm to use covering index:\n{joined}"
        );
        assert!(
            !details.iter().any(|d| d.starts_with("SCAN ") && !d.starts_with("SCAN (subquery-")),
            "expected no real-table SCAN in candidate probe plan:\n{joined}"
        );
    }

    #[tokio::test]
    async fn remaining_sync_counts_uses_sync_seq_indexes_for_all_tables() {
        let db = crate::db::Db::connect("sqlite::memory:").await.expect("in-memory db");
        let explain_sql = format!("EXPLAIN QUERY PLAN {REMAINING_SYNC_COUNTS_SQL}");
        let mut query =
            sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql));
        for _ in 0..REMAINING_SYNC_COUNTS_BIND_COUNT {
            query = query.bind(0_i64);
        }
        let plan_rows = query.fetch_all(db.pool()).await.expect("explain plan");
        let details: Vec<&str> = plan_rows.iter().map(|(_, _, _, d)| d.as_str()).collect();
        let joined = details.join("\n");

        for expected_idx in [
            "idx_entries_sync_seq",
            "idx_collection_entries_sync_seq_collection",
            "idx_collection_generators_sync_seq",
            "idx_consumption_log_sync_seq",
            "idx_comparisons_sync_seq",
            "idx_sync_tombstones_sync_seq",
            "idx_boards_sync_seq",
            "idx_board_item_states_sync_seq",
            "idx_feed_links_sync_seq",
            "idx_entry_links_sync_seq",
            "idx_rebroadcast_links_sync_seq",
            "idx_rebroadcast_cues_sync_seq",
        ] {
            let covering = format!("USING COVERING INDEX {expected_idx}");
            assert!(
                joined.contains(&covering),
                "expected remaining_counts query plan to use {covering}:\n{joined}"
            );
        }
        assert!(
            !joined.contains("USING INDEX idx_entries_sync_seq")
                && !joined.contains("USING INDEX idx_collection_entries_sync_seq_collection"),
            "expected no non-covering sync_seq heap scan in remaining_counts plan:\n{joined}"
        );
        assert!(
            !details.iter().any(|d| {
                d.starts_with("SCAN ")
                    && *d != "SCAN CONSTANT ROW"
                    && !d.starts_with("SCAN fs")
                    && !d.starts_with("SCAN feed_sources")
                    && !d.starts_with("SCAN cs")
                    && !d.starts_with("SCAN collection_specs")
            }),
            "expected no large-table SCAN in remaining_counts query plan:\n{joined}"
        );
    }
}
