use std::collections::HashSet;

use roche_core::{UtcDateTime, time::duration_days};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::ItemRepo;
use crate::{
    db::{
        DbError, DbResult as Result,
        entries_core::{
            IS_GROUP_CONSUMED_SQL_E, IS_GROUP_DISMISSED_SQL_E,
            IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E, IS_UNREAD_INBOX_ENTRY_SQL,
            is_canonical_plus_utc_ts_sql,
        },
        group_state_cte::{
            CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL, CTE_IS_PROTECTED_ES_SQL,
            CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL, CTE_NOT_PROTECTED_ES_SQL,
            GLOBAL_INBOX_UNREAD_CTES, GroupStateCteSet,
        },
        query_util::{
            exec_chunked_by_ids, fetch_chunked_scalar_with_builder, fetch_chunked_with_builder,
            push_bound_id_list,
        },
    },
    domain::{
        ArchiveBatchOptions, ArchiveBatchScope, MAX_BATCH_DISMISS_IDS,
        MAX_BATCH_DISMISS_OLDER_THAN_DAYS,
    },
};

const EFFECTIVE_ITEM_TIMESTAMP_SQL_E: &str = "COALESCE(
    strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.published_at), '')),
    strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(e.created_at), ''))
)";

/// Outcome returned by [`ItemRepo::archive_batch`].
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ArchiveBatchOutcome {
    /// Deterministic IDs dismissed (or exact candidate IDs up to [`MAX_BATCH_DISMISS_IDS`] when
    /// `dry_run` is `true`).
    pub archived_ids: Vec<String>,
    /// Count of dismissed items (or eligible items up to [`MAX_BATCH_DISMISS_IDS`] on `dry_run`).
    pub archived_count: u64,
    /// Count of otherwise-eligible unread items in scope skipped due to batch-dismiss protection.
    pub protected_count: u64,
    /// Count of additional eligible unread items beyond the per-request [`MAX_BATCH_DISMISS_IDS`] cap.
    pub remaining_count: u64,
}

#[derive(Debug, Default)]
struct ResolvedBatchCandidates {
    candidate_ids: Vec<String>,
    total_eligible_count: u64,
    protected_count: u64,
}

#[derive(Clone, Copy)]
enum UnboundedBatchScope<'a> {
    Feed(&'a str),
    AllUnread,
}

fn normalize_batch_item_ids(item_ids: &[String]) -> Result<Vec<String>> {
    let mut unique_ids = Vec::new();
    let mut seen = HashSet::new();
    for raw_id in item_ids {
        let trimmed = raw_id.trim();
        if !trimmed.is_empty() && seen.insert(trimmed) {
            if unique_ids.len() >= MAX_BATCH_DISMISS_IDS {
                return Err(DbError::InvalidInput(format!(
                    "Too many item_ids (maximum {MAX_BATCH_DISMISS_IDS})"
                )));
            }
            unique_ids.push(trimmed.to_owned());
        }
    }
    Ok(unique_ids)
}

fn validate_older_than_days(older_than_days: Option<u32>) -> Result<Option<u32>> {
    match older_than_days {
        None => Ok(None),
        Some(days) if !(1..=MAX_BATCH_DISMISS_OLDER_THAN_DAYS).contains(&days) => {
            Err(DbError::InvalidInput(format!(
                "older_than_days must be between 1 and {MAX_BATCH_DISMISS_OLDER_THAN_DAYS}"
            )))
        }
        Some(days) => Ok(Some(days)),
    }
}

fn push_batch_base_from_where(
    qb: &mut QueryBuilder<Sqlite>,
    older_than_cutoff: Option<UtcDateTime>,
) {
    qb.push(
        " FROM entry_state es
         JOIN entries e ON e.id = es.entry_id
         WHERE e.merged_into_id IS NULL AND ",
    )
    .push(IS_UNREAD_INBOX_ENTRY_SQL);
    if let Some(cutoff_ts) = older_than_cutoff {
        qb.push(" AND ")
            .push(EFFECTIVE_ITEM_TIMESTAMP_SQL_E)
            .push(" < strftime('%Y-%m-%dT%H:%M:%fZ', ")
            .push_bind(cutoff_ts)
            .push(")");
    }
}

const fn unbounded_scope_cte_set(scope: UnboundedBatchScope<'_>) -> GroupStateCteSet {
    match scope {
        UnboundedBatchScope::Feed(_) => GroupStateCteSet::empty()
            .with_dismissed()
            .with_consumed()
            .with_rebroadcast_shadow()
            .with_batch_protection(),
        UnboundedBatchScope::AllUnread => GLOBAL_INBOX_UNREAD_CTES.with_batch_protection(),
    }
}

fn push_unbounded_scope_cte_from_where(
    qb: &mut QueryBuilder<Sqlite>,
    scope: UnboundedBatchScope<'_>,
    older_than_cutoff: Option<UtcDateTime>,
    needs_entries_join: bool,
) {
    match scope {
        UnboundedBatchScope::Feed(feed_id) => {
            qb.push(
                " FROM collection_entries ce
                  CROSS JOIN entry_state es ON es.entry_id = ce.entry_id",
            );
            if needs_entries_join {
                qb.push(" CROSS JOIN entries e ON e.id = es.entry_id");
            }
            qb.push(" WHERE ce.collection_id = ")
                .push_bind(feed_id.to_owned())
                .push(" AND ")
                .push(CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL);
        }
        UnboundedBatchScope::AllUnread => {
            qb.push(" FROM entry_state es");
            if needs_entries_join {
                qb.push(" CROSS JOIN entries e ON e.id = es.entry_id");
            }
            qb.push(" WHERE ").push(CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL);
        }
    }
    if let Some(cutoff_ts) = older_than_cutoff {
        qb.push(" AND ")
            .push(EFFECTIVE_ITEM_TIMESTAMP_SQL_E)
            .push(" < strftime('%Y-%m-%dT%H:%M:%fZ', ")
            .push_bind(cutoff_ts)
            .push(")");
    }
}

/// Single-query unbounded batch resolver when `older_than_cutoff` is `None`:
/// - Evaluates the link-graph + protection CTEs ONCE (instead of twice).
/// - Avoids joining `entries` completely by reading `es.sort_ts` from `entry_state`.
/// - For `AllUnread`, reverse-scans covering index `idx_entry_state_inbox_sort` in exact
///   `(es.sort_ts ASC, es.entry_id ASC)` order with ZERO `TEMP B-TREE FOR ORDER BY`.
/// - Emits a single summary row (`entry_id IS NULL`) carrying `(total_count, protected_count,
///   non_canonical_count)` followed by up to `max_batch` oldest-first unprotected `entry_id`s.
///   If any row has a non-canonical `sort_ts` (e.g. non-UTC offset, blank, or malformed string),
///   the caller falls back to [`build_unbounded_ids_fallback_qb`] for exact `strftime` ordering.
fn build_unbounded_single_no_cutoff_qb(
    prefix: &str,
    scope: UnboundedBatchScope<'_>,
    max_batch: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::new(prefix);
    qb.push("WITH ");
    unbounded_scope_cte_set(scope).push_ctes(&mut qb);
    qb.push(
        ",\n_eligible(entry_id, sort_ts, is_protected) AS MATERIALIZED (\n    SELECT es.entry_id, es.sort_ts, CASE WHEN ",
    )
    .push(CTE_IS_PROTECTED_ES_SQL)
    .push(" THEN 1 ELSE 0 END");
    push_unbounded_scope_cte_from_where(&mut qb, scope, None, false);
    qb.push(
        " ORDER BY es.sort_ts ASC, es.entry_id ASC\n)\n\
         SELECT NULL AS entry_id,\n\
                COUNT(*) AS total_count,\n\
                COALESCE(SUM(is_protected), 0) AS protected_count,\n\
                COALESCE(SUM(CASE WHEN ",
    )
    .push(is_canonical_plus_utc_ts_sql!("sort_ts"))
    .push(
        " THEN 0 ELSE 1 END), 0) AS non_canonical_count\n\
         FROM _eligible\n\
         UNION ALL\n\
         SELECT entry_id, 0, 0, 0\n\
         FROM (\n\
             SELECT entry_id\n\
             FROM _eligible\n\
             WHERE is_protected = 0\n\
             LIMIT ",
    )
    .push_bind(max_batch)
    .push("\n)");
    qb
}

/// Single-query unbounded batch resolver when `older_than_cutoff` is `Some(_)`:
/// evaluates the link-graph + protection CTEs ONCE, normalizes timestamps via
/// `EFFECTIVE_ITEM_TIMESTAMP_SQL_E` (honoring non-UTC offsets and blank/null `published_at`),
/// and returns both summary counts and up to `max_batch` oldest-first candidate IDs.
fn build_unbounded_single_with_cutoff_qb(
    prefix: &str,
    scope: UnboundedBatchScope<'_>,
    older_than_cutoff: UtcDateTime,
    max_batch: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::new(prefix);
    qb.push("WITH ");
    unbounded_scope_cte_set(scope).push_ctes(&mut qb);
    qb.push(
        ",\n_eligible(entry_id, eff_ts, is_protected) AS MATERIALIZED (\n    SELECT es.entry_id, ",
    )
    .push(EFFECTIVE_ITEM_TIMESTAMP_SQL_E)
    .push(", CASE WHEN ")
    .push(CTE_IS_PROTECTED_ES_SQL)
    .push(" THEN 1 ELSE 0 END");
    push_unbounded_scope_cte_from_where(&mut qb, scope, Some(older_than_cutoff), true);
    qb.push(
        "\n)\n\
         SELECT NULL AS entry_id,\n\
                COUNT(*) AS total_count,\n\
                COALESCE(SUM(is_protected), 0) AS protected_count\n\
         FROM _eligible\n\
         UNION ALL\n\
         SELECT entry_id, 0, 0\n\
         FROM (\n\
             SELECT entry_id\n\
             FROM _eligible\n\
             WHERE is_protected = 0\n\
             ORDER BY eff_ts ASC, entry_id ASC\n\
             LIMIT ",
    )
    .push_bind(max_batch)
    .push("\n)");
    qb
}

/// Fallback candidate-ID query used ONLY when `older_than_cutoff` is `None` AND at least one
/// eligible row carries a non-canonical `entry_state.sort_ts` (e.g. non-UTC offset, `'Z'`, blank,
/// or malformed `published_at`), preserving 100% parity with `EFFECTIVE_ITEM_TIMESTAMP_SQL_E`.
fn build_unbounded_ids_fallback_qb(
    prefix: &str,
    scope: UnboundedBatchScope<'_>,
    max_batch: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::new(prefix);
    unbounded_scope_cte_set(scope).push_with_clause(&mut qb);
    qb.push("SELECT es.entry_id");
    push_unbounded_scope_cte_from_where(&mut qb, scope, None, true);
    qb.push(" AND ")
        .push(CTE_NOT_PROTECTED_ES_SQL)
        .push(" ORDER BY ")
        .push(EFFECTIVE_ITEM_TIMESTAMP_SQL_E)
        .push(" ASC, e.id ASC LIMIT ")
        .push_bind(max_batch);
    qb
}

async fn resolve_unbounded_scope_in_conn(
    conn: &mut SqliteConnection,
    scope: UnboundedBatchScope<'_>,
    older_than_cutoff: Option<UtcDateTime>,
) -> Result<ResolvedBatchCandidates> {
    let max_batch = i64::try_from(MAX_BATCH_DISMISS_IDS).unwrap_or(5_000);

    if let Some(cutoff) = older_than_cutoff {
        let mut qb = build_unbounded_single_with_cutoff_qb("", scope, cutoff, max_batch);
        let rows: Vec<(Option<String>, i64, i64)> =
            qb.build_query_as().fetch_all(&mut *conn).await?;
        let mut total_count = 0u64;
        let mut protected_count = 0u64;
        let mut candidate_ids = Vec::with_capacity(rows.len().saturating_sub(1));
        for (entry_id, total_i64, protected_i64) in rows {
            if let Some(id) = entry_id {
                candidate_ids.push(id);
            } else {
                total_count = u64::try_from(total_i64).unwrap_or(0);
                protected_count = u64::try_from(protected_i64).unwrap_or(0);
            }
        }
        let total_eligible_count = total_count.saturating_sub(protected_count);
        return Ok(ResolvedBatchCandidates {
            candidate_ids,
            total_eligible_count,
            protected_count,
        });
    }

    let mut qb = build_unbounded_single_no_cutoff_qb("", scope, max_batch);
    let rows: Vec<(Option<String>, i64, i64, i64)> =
        qb.build_query_as().fetch_all(&mut *conn).await?;
    let mut total_count = 0u64;
    let mut protected_count = 0u64;
    let mut non_canonical_count = 0i64;
    let mut candidate_ids = Vec::with_capacity(rows.len().saturating_sub(1));
    for (entry_id, total_i64, protected_i64, non_canon_i64) in rows {
        if let Some(id) = entry_id {
            candidate_ids.push(id);
        } else {
            total_count = u64::try_from(total_i64).unwrap_or(0);
            protected_count = u64::try_from(protected_i64).unwrap_or(0);
            non_canonical_count = non_canon_i64;
        }
    }
    let total_eligible_count = total_count.saturating_sub(protected_count);

    if total_eligible_count == 0 {
        return Ok(ResolvedBatchCandidates {
            candidate_ids: Vec::new(),
            total_eligible_count: 0,
            protected_count,
        });
    }

    if non_canonical_count > 0 {
        let mut fallback_qb = build_unbounded_ids_fallback_qb("", scope, max_batch);
        candidate_ids = fallback_qb.build_query_scalar().fetch_all(&mut *conn).await?;
    }

    Ok(ResolvedBatchCandidates { candidate_ids, total_eligible_count, protected_count })
}

async fn resolve_batch_candidates_and_counts_in_conn(
    conn: &mut SqliteConnection,
    scope: &ArchiveBatchScope,
    normalized_items: Option<&[String]>,
    older_than_cutoff: Option<UtcDateTime>,
) -> Result<ResolvedBatchCandidates> {
    match scope {
        ArchiveBatchScope::Items { feed_id, .. } => {
            let unique_ids = normalized_items.unwrap_or(&[]);
            if unique_ids.is_empty() {
                return Ok(ResolvedBatchCandidates::default());
            }
            let rows: Vec<(String, i64)> =
                fetch_chunked_with_builder(conn, unique_ids, |chunk| {
                    let mut qb = QueryBuilder::new("SELECT es.entry_id, CASE WHEN ");
                    qb.push(IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E).push(" THEN 1 ELSE 0 END");
                    push_batch_base_from_where(&mut qb, older_than_cutoff);
                    qb.push(" AND es.entry_id IN (");
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    if let Some(fid) = feed_id {
                        qb.push(
                            " AND EXISTS (SELECT 1 FROM collection_entries ce WHERE ce.entry_id = es.entry_id AND ce.collection_id = ",
                        )
                        .push_bind(fid.clone())
                        .push(")");
                    }
                    qb
                })
                .await?;
            let mut candidate_ids = Vec::new();
            let mut protected_count = 0u64;
            for (entry_id, is_protected) in rows {
                if is_protected != 0 {
                    protected_count = protected_count.saturating_add(1);
                } else {
                    candidate_ids.push(entry_id);
                }
            }
            let total_eligible_count = u64::try_from(candidate_ids.len()).unwrap_or(u64::MAX);
            Ok(ResolvedBatchCandidates { candidate_ids, total_eligible_count, protected_count })
        }
        ArchiveBatchScope::Feed { feed_id } => {
            resolve_unbounded_scope_in_conn(
                conn,
                UnboundedBatchScope::Feed(feed_id),
                older_than_cutoff,
            )
            .await
        }
        ArchiveBatchScope::AllUnread => {
            resolve_unbounded_scope_in_conn(conn, UnboundedBatchScope::AllUnread, older_than_cutoff)
                .await
        }
    }
}

async fn collect_dismissed_linked_siblings_in_conn(
    conn: &mut SqliteConnection,
    entry_ids: &[String],
) -> std::result::Result<Vec<String>, sqlx::Error> {
    let mut siblings = fetch_chunked_scalar_with_builder(conn, entry_ids, |chunk| {
        let mut qb = QueryBuilder::new(
            "SELECT DISTINCT e.id
             FROM entry_links el
             JOIN entries e ON e.id = el.entry_b_id
             JOIN entry_state es ON es.entry_id = e.id
             WHERE el.status = 'linked'
               AND el.entry_a_id IN (",
        );
        push_bound_id_list(&mut qb, chunk);
        qb.push(
            ") AND e.merged_into_id IS NULL
               AND es.inbox_state = 'dismissed'
               AND NOT ",
        )
        .push(IS_GROUP_CONSUMED_SQL_E);
        qb
    })
    .await?;

    let reverse = fetch_chunked_scalar_with_builder(conn, entry_ids, |chunk| {
        let mut qb = QueryBuilder::new(
            "SELECT DISTINCT e.id
             FROM entry_links el
             JOIN entries e ON e.id = el.entry_a_id
             JOIN entry_state es ON es.entry_id = e.id
             WHERE el.status = 'linked'
               AND el.entry_b_id IN (",
        );
        push_bound_id_list(&mut qb, chunk);
        qb.push(
            ") AND e.merged_into_id IS NULL
               AND es.inbox_state = 'dismissed'
               AND NOT ",
        )
        .push(IS_GROUP_CONSUMED_SQL_E);
        qb
    })
    .await?;

    siblings.extend(reverse);
    Ok(siblings)
}

impl ItemRepo<'_> {
    /// Batch-dismisses unread inbox items within `scope`, automatically protecting in-progress,
    /// actively started, and Audio Up Next items (including via live 1-hop `'linked'` simulcast
    /// siblings).
    ///
    /// For `Feed` and `AllUnread` scopes, eligible candidates are selected deterministically
    /// oldest-first up to [`MAX_BATCH_DISMISS_IDS`], with any excess reported in `remaining_count`.
    /// When `options.dry_run` is `true`, computes exact counts and deterministic candidate
    /// `archived_ids` inside a read-only WAL snapshot without acquiring the write lock or mutating
    /// any rows.
    pub async fn archive_batch(
        &self,
        scope: &ArchiveBatchScope,
        options: ArchiveBatchOptions,
    ) -> Result<ArchiveBatchOutcome> {
        let valid_days = validate_older_than_days(options.older_than_days)?;
        let normalized_items = match scope {
            ArchiveBatchScope::Items { item_ids, .. } => Some(normalize_batch_item_ids(item_ids)?),
            ArchiveBatchScope::Feed { .. } | ArchiveBatchScope::AllUnread => None,
        };
        if normalized_items.as_ref().is_some_and(Vec::is_empty) {
            return Ok(ArchiveBatchOutcome::default());
        }

        if options.dry_run {
            let cutoff = valid_days
                .map(|d| crate::util::clock::now_utc().saturating_sub(duration_days(i64::from(d))));
            let mut rtx = crate::db::begin_read(self.pool).await?;
            let resolved = resolve_batch_candidates_and_counts_in_conn(
                rtx.conn(),
                scope,
                normalized_items.as_deref(),
                cutoff,
            )
            .await?;
            rtx.commit().await?;
            let archived_count = u64::try_from(resolved.candidate_ids.len()).unwrap_or(u64::MAX);
            return Ok(ArchiveBatchOutcome {
                archived_ids: resolved.candidate_ids,
                archived_count,
                protected_count: resolved.protected_count,
                remaining_count: resolved.total_eligible_count.saturating_sub(archived_count),
            });
        }

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let now = crate::util::clock::now_utc();
        let cutoff = valid_days.map(|d| now.saturating_sub(duration_days(i64::from(d))));
        let resolved = resolve_batch_candidates_and_counts_in_conn(
            tx.conn(),
            scope,
            normalized_items.as_deref(),
            cutoff,
        )
        .await?;

        if resolved.candidate_ids.is_empty() {
            tx.rollback().await?;
            return Ok(ArchiveBatchOutcome {
                archived_ids: Vec::new(),
                archived_count: 0,
                protected_count: resolved.protected_count,
                remaining_count: 0,
            });
        }

        let state_hlc = tx.next_hlc().await?;

        // Batch Dismiss strictly moves New feed items to Dismissed; it never logs `'consumed'`.
        // Candidates and counts were resolved inside this same `WriteTx`, so protection,
        // consumption, group dismissal, and scope membership are atomic with zero TOCTOU.
        let updated_ids: HashSet<String> =
            fetch_chunked_scalar_with_builder(tx.conn(), &resolved.candidate_ids, |chunk| {
                let mut qb = QueryBuilder::new(
                    "UPDATE entry_state SET inbox_state = 'dismissed', read_at = NULL, interaction_updated_at = ",
                );
                qb.push_bind(now)
                    .push(", updated_at = ")
                    .push_bind(now)
                    .push(", hlc = ")
                    .push_bind(state_hlc.clone())
                    .push(" WHERE inbox_state = 'unread' AND entry_id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(") RETURNING entry_id");
                qb
            })
            .await?
            .into_iter()
            .collect();

        tx.commit().await?;
        let archived_ids: Vec<String> =
            resolved.candidate_ids.into_iter().filter(|id| updated_ids.contains(id)).collect();
        let archived_count = u64::try_from(archived_ids.len()).unwrap_or(u64::MAX);
        Ok(ArchiveBatchOutcome {
            archived_ids,
            archived_count,
            protected_count: resolved.protected_count,
            remaining_count: resolved.total_eligible_count.saturating_sub(archived_count),
        })
    }

    /// Restores previously dismissed live, unconsumed inbox items (including dismissed live 1-hop
    /// `'linked'` simulcast siblings) back to `unread` with a fresh HLC timestamp, preserving
    /// `progress` and never deleting `'consumed'` logs.
    ///
    /// Intentionally does not clear explicit `board_item_states.dismissed_at` because
    /// [`Self::archive_batch`] never writes board dismissals.
    pub async fn restore_batch(&self, item_ids: &[String]) -> Result<u64> {
        let unique_ids = normalize_batch_item_ids(item_ids)?;
        if unique_ids.is_empty() {
            return Ok(0);
        }

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let matched_requested: Vec<String> =
            fetch_chunked_scalar_with_builder(tx.conn(), &unique_ids, |chunk| {
                let mut qb = QueryBuilder::new(
                    "SELECT es.entry_id
                     FROM entry_state es
                     JOIN entries e ON e.id = es.entry_id
                     WHERE e.merged_into_id IS NULL
                       AND es.inbox_state IN ('unread', 'dismissed')
                       AND NOT ",
                );
                qb.push(IS_GROUP_CONSUMED_SQL_E)
                    .push(" AND ")
                    .push(IS_GROUP_DISMISSED_SQL_E)
                    .push(" AND es.entry_id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;

        if matched_requested.is_empty() {
            tx.rollback().await?;
            return Ok(0);
        }

        let dismissed_siblings =
            collect_dismissed_linked_siblings_in_conn(tx.conn(), &matched_requested).await?;
        let reb_satisfying =
            crate::db::RebroadcastRepo::list_satisfying_rebroadcast_ids_batch_in_tx(
                tx.conn(),
                &matched_requested,
            )
            .await?;
        let mut target_set: HashSet<String> = matched_requested.iter().cloned().collect();
        target_set.extend(dismissed_siblings);
        target_set.extend(reb_satisfying);
        let target_ids: Vec<String> = target_set.into_iter().collect();

        let now = crate::util::clock::now_utc();
        let state_hlc = tx.next_hlc().await?;
        let updated = exec_chunked_by_ids(tx.conn(), &target_ids, |chunk| {
            let mut qb = QueryBuilder::new(
                "UPDATE entry_state SET inbox_state = 'unread', read_at = NULL, interaction_updated_at = ",
            );
            qb.push_bind(now)
                .push(", updated_at = ")
                .push_bind(now)
                .push(", hlc = ")
                .push_bind(state_hlc.clone())
                .push(" WHERE inbox_state = 'dismissed' AND entry_id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;

        if updated == 0 {
            tx.rollback().await?;
            return Ok(0);
        }

        tx.commit().await?;
        Ok(u64::try_from(matched_requested.len()).unwrap_or(u64::MAX))
    }

    /// Executes `EXPLAIN QUERY PLAN` against the exact single-query production SQL built by
    /// `resolve_unbounded_scope_in_conn`.
    #[cfg(test)]
    pub(crate) async fn explain_archive_batch_unbounded(
        &self,
        feed_id: Option<&str>,
        older_than_cutoff: Option<UtcDateTime>,
    ) -> Result<Vec<String>> {
        let scope = feed_id.map_or(UnboundedBatchScope::AllUnread, UnboundedBatchScope::Feed);
        let max_batch = i64::try_from(MAX_BATCH_DISMISS_IDS).unwrap_or(5_000);
        let mut qb = older_than_cutoff.map_or_else(
            || build_unbounded_single_no_cutoff_qb("EXPLAIN QUERY PLAN ", scope, max_batch),
            |cutoff| {
                build_unbounded_single_with_cutoff_qb(
                    "EXPLAIN QUERY PLAN ",
                    scope,
                    cutoff,
                    max_batch,
                )
            },
        );
        let rows: Vec<(i64, i64, i64, String)> = qb.build_query_as().fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(|(_, _, _, detail)| detail).collect())
    }
}
