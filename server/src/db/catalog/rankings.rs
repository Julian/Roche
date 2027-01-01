use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    domain::{ListStatusFilter, default_list_status_filter, parse_dynamic_collection_rule},
    identity::{WANT_TO_READ_COLLECTION_ID, canonical_ordering_json, deterministic_comparison_id},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    CatalogRepo,
    collections::{
        append_dynamic_rule_sql_filters_opts, append_list_status_filter_sql,
        append_unengaged_filter_sql, extract_simple_all_kind_rule,
    },
    models::{
        CatalogEntry, CollectionPageMeta, CollectionRankableIds, CollectionRankingInputs,
        ComparedMemberStub, ComparisonRecord, DynamicCollectionRule, RawCollectionRow,
        RawComparedStubRow, RawEntryRow, UnifiedQueueOverviewBatch, WantQueueSort,
        raw_collection_columns, raw_entry_columns,
    },
};
use crate::{
    db::{DbError, DbResult, WriteTx, sync::SyncRepo},
    domain::{ActivityEntityType, CollectionRole, EntryKind},
    ranking::validate_ordering,
    util::clock::now_utc,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DistinctEntryKinds {
    Empty,
    Single(EntryKind),
    Multiple,
}

impl CatalogRepo<'_> {
    pub async fn append_comparison(
        &self,
        scope_collection_id: Option<&str>,
        ordering: &[Vec<String>],
        ts: Option<UtcDateTime>,
    ) -> DbResult<ComparisonRecord> {
        let now = now_utc();
        let mut event_ts = ts.unwrap_or(now);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let mut resolved_ordering: Vec<Vec<String>> = Vec::with_capacity(ordering.len());
        for group in ordering {
            let mut resolved_group = Vec::with_capacity(group.len());
            for raw_id in group {
                let canon_id = Self::follow_merged_id_in_tx(tx.conn(), raw_id)
                    .await?
                    .ok_or_else(|| DbError::NotFound(format!("Entry '{raw_id}'")))?;
                resolved_group.push(canon_id);
            }
            resolved_ordering.push(resolved_group);
        }
        validate_ordering(&resolved_ordering).map_err(DbError::InvalidInput)?;

        let clean_scope = match scope_collection_id.map(str::trim).filter(|s| !s.is_empty()) {
            Some(sc) => {
                let col = Self::lookup_collection_row_in_tx(tx.conn(), sc, false).await?;
                Some(col.id)
            }
            None => None,
        };

        let (mut record, mut inserted) =
            Self::append_comparison_in_tx(&mut tx, clean_scope, resolved_ordering, event_ts, now)
                .await?;
        // Live calls (`ts == None`) record distinct new comparisons; if an identical ordering is
        // submitted within the same millisecond, bump `event_ts` by 1 ms so the deterministic ID
        // stays consistent with `record.ts` instead of silently collapsing via `INSERT OR IGNORE`.
        while !inserted && ts.is_none() {
            let Some(next_ts) = event_ts.checked_add(SignedDuration::from_millis(1)) else {
                break;
            };
            event_ts = next_ts;
            (record, inserted) = Self::append_comparison_in_tx(
                &mut tx,
                record.scope_collection_id,
                record.ordering,
                event_ts,
                now,
            )
            .await?;
        }
        tx.commit().await?;
        Ok(record)
    }

    /// Deletes a comparison by ID and records a sync tombstone so Rank Undo propagates cleanly.
    #[cfg(test)]
    pub async fn delete_comparison(&self, comparison_id: &str) -> DbResult<bool> {
        Ok(self.delete_comparison_returning_scope(comparison_id).await?.is_some())
    }

    /// Deletes a comparison by ID and returns `Some(scope_collection_id)` if a row was deleted
    /// (`Some(None)` for global scope, `Some(Some(col_id))` for a priority collection scope), or
    /// `None` if no matching comparison existed.
    pub async fn delete_comparison_returning_scope(
        &self,
        comparison_id: &str,
    ) -> DbResult<Option<Option<String>>> {
        let trimmed = comparison_id.trim();
        if trimmed.is_empty() {
            return Ok(None);
        }
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let scope: Option<(Option<String>,)> =
            sqlx::query_as("SELECT scope_collection_id FROM comparisons WHERE id = ?")
                .bind(trimmed)
                .fetch_optional(tx.conn())
                .await?;
        let Some((scope_collection_id,)) = scope else {
            tx.commit().await?;
            return Ok(None);
        };
        let res = sqlx::query("DELETE FROM comparisons WHERE id = ?")
            .bind(trimmed)
            .execute(tx.conn())
            .await?;
        let deleted = res.rows_affected() > 0;
        if deleted {
            SyncRepo::record_tombstone(&mut tx, ActivityEntityType::Comparison, trimmed, now)
                .await?;
        }
        tx.commit().await?;
        Ok(deleted.then_some(scope_collection_id))
    }

    pub(super) async fn append_comparison_in_tx(
        tx: &mut WriteTx<'_>,
        clean_scope: Option<String>,
        resolved_ordering: Vec<Vec<String>>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> DbResult<(ComparisonRecord, bool)> {
        let comp_id = deterministic_comparison_id(
            clean_scope.as_deref(),
            event_ts.timestamp_millis(),
            &resolved_ordering,
        );
        let ord_json = canonical_ordering_json(&resolved_ordering);

        let clean_scope_ref = clean_scope.as_deref();
        let comp_hlc = tx.next_hlc().await?;
        let res = sqlx::query(
            "INSERT OR IGNORE INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?)",
        )
        .bind(&comp_id)
        .bind(event_ts)
        .bind(clean_scope_ref)
        .bind(&ord_json)
        .bind(now)
        .bind(&comp_hlc)
        .execute(tx.conn())
        .await?;
        let inserted = res.rows_affected() > 0;

        let canonical_groups: Vec<Vec<String>> =
            serde_json::from_str(&ord_json).unwrap_or(resolved_ordering);
        Ok((
            ComparisonRecord {
                id: comp_id,
                ts: event_ts,
                scope_collection_id: clean_scope,
                ordering: canonical_groups,
                created_at: now,
            },
            inserted,
        ))
    }

    /// Loads a collection and its rankable members without running EP inference.
    ///
    /// Strictly read-only: when `want == true` and the queue does not yet exist, returns
    /// [`DbError::NotFound`] rather than creating rows on `GET`.
    pub async fn load_collection_ranking_inputs(
        &self,
        slug_or_id: &str,
        want: bool,
        kind_filter: Option<EntryKind>,
    ) -> DbResult<CollectionRankingInputs> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let is_priority_scope = raw_col.collection_role == CollectionRole::Want;
        let members =
            Self::resolve_rankable_members_in_tx(tx.conn(), &raw_col, kind_filter).await?;
        let added_at_by_id = if raw_col.is_dynamic() || members.is_empty() {
            HashMap::new()
        } else {
            let ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
            Self::load_collection_entry_added_at_in_tx(tx.conn(), &raw_col.id, &ids).await?
        };
        tx.commit().await?;
        let summary = raw_col.into_summary(members.len(), 0);
        Ok(CollectionRankingInputs {
            collection: summary,
            is_priority_scope,
            members,
            added_at_by_id,
        })
    }

    /// Loads a collection and ONLY its rankable member IDs without hydrating full entries,
    /// avoiding thousands of `entry_identifiers` queries and JSON parses during ranking sessions.
    ///
    /// Strictly read-only: when `want == true` and the queue does not yet exist, returns
    /// [`DbError::NotFound`] rather than creating rows on `GET`.
    pub async fn load_collection_rankable_ids(
        &self,
        slug_or_id: &str,
        want: bool,
        kind_filter: Option<EntryKind>,
    ) -> DbResult<CollectionRankableIds> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let is_priority_scope = raw_col.collection_role == CollectionRole::Want;
        let member_ids =
            Self::resolve_rankable_member_ids_in_tx(tx.conn(), &raw_col, kind_filter).await?;
        tx.commit().await?;
        let summary = raw_col.into_summary(member_ids.len(), 0);
        Ok(CollectionRankableIds { collection: summary, is_priority_scope, member_ids })
    }

    /// Summarizes whether the given live entry IDs contain zero, one, or multiple distinct kinds
    /// in a single chunked pass so callers can validate single-kind ranking and reuse the
    /// discovered kind without rescanning `entries`.
    pub async fn resolve_single_or_multiple_kinds(
        &self,
        entry_ids: &[String],
    ) -> DbResult<DistinctEntryKinds> {
        if entry_ids.is_empty() {
            return Ok(DistinctEntryKinds::Empty);
        }
        let mut conn = self.pool.acquire().await?;
        let mut first_kind: Option<EntryKind> = None;
        for chunk in entry_ids.chunks(crate::db::query_util::SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT kind FROM entries WHERE merged_into_id IS NULL AND id IN (",
            );
            crate::db::query_util::push_bound_id_list(&mut qb, chunk);
            qb.push(") LIMIT 2");
            let kinds: Vec<EntryKind> = qb
                .build_query_scalar()
                .persistent(chunk.len() == crate::db::query_util::SQLITE_BIND_CHUNK)
                .fetch_all(&mut *conn)
                .await?;
            for k in kinds {
                match first_kind {
                    None => first_kind = Some(k),
                    Some(existing) if existing != k => return Ok(DistinctEntryKinds::Multiple),
                    Some(_) => {}
                }
            }
        }
        Ok(first_kind.map_or(DistinctEntryKinds::Empty, DistinctEntryKinds::Single))
    }

    /// Returns `true` when the live entries identified by `entry_ids` span more than one distinct
    /// [`EntryKind`].
    pub async fn has_multiple_distinct_kinds(&self, entry_ids: &[String]) -> DbResult<bool> {
        if entry_ids.len() < 2 {
            return Ok(false);
        }
        Ok(matches!(
            self.resolve_single_or_multiple_kinds(entry_ids).await?,
            DistinctEntryKinds::Multiple
        ))
    }

    /// Hydrates ONLY the requested entry IDs in a single read snapshot, deduplicating input IDs
    /// so cross-chunk duplicates cannot drop hydrated identifiers.
    pub async fn load_entries_by_ids(
        &self,
        ids: &[String],
    ) -> DbResult<HashMap<String, CatalogEntry>> {
        if ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut seen: HashSet<&str> = HashSet::with_capacity(ids.len());
        let unique_ids: Vec<String> =
            ids.iter().filter(|id| seen.insert(id.as_str())).cloned().collect();
        let mut tx = crate::db::begin_read(self.pool).await?;
        let loaded = Self::load_entries_by_ids_in_tx(tx.conn(), &unique_ids).await?;
        tx.commit().await?;
        Ok(loaded)
    }

    /// Hydrates ONLY live (`merged_into_id IS NULL`) requested entry IDs (plus optional
    /// manual-collection `added_at` timestamps) in a single read snapshot. For manual collections,
    /// entries concurrently removed from `collection_entries` are excluded so stale tombstones or
    /// unmembered items are never rendered.
    pub async fn load_entries_with_added_at_by_ids(
        &self,
        manual_collection_id: Option<&str>,
        ids: &[String],
    ) -> DbResult<(HashMap<String, CatalogEntry>, HashMap<String, UtcDateTime>)> {
        if ids.is_empty() {
            return Ok((HashMap::new(), HashMap::new()));
        }
        let mut seen: HashSet<&str> = HashSet::with_capacity(ids.len());
        let unique_ids: Vec<String> =
            ids.iter().filter(|id| seen.insert(id.as_str())).cloned().collect();
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_rows: Vec<RawEntryRow> = crate::db::query_util::fetch_chunked_by_ids(
            tx.conn(),
            &unique_ids,
            concat!(
                "SELECT ",
                raw_entry_columns!(),
                " FROM entries WHERE merged_into_id IS NULL AND id IN ("
            ),
            ")",
        )
        .await?;
        let mut loaded: HashMap<String, CatalogEntry> =
            Self::hydrate_entries_in_tx(tx.conn(), raw_rows)
                .await?
                .into_iter()
                .map(|e| (e.id.clone(), e))
                .collect();
        let added_at_by_id = if let Some(col_id) = manual_collection_id {
            let added =
                Self::load_collection_entry_added_at_in_tx(tx.conn(), col_id, &unique_ids).await?;
            loaded.retain(|id, _| added.contains_key(id));
            added
        } else {
            HashMap::new()
        };
        tx.commit().await?;
        Ok((loaded, added_at_by_id))
    }

    /// Loads ONLY `(id, title)` pairs for the requested entry IDs without querying
    /// `entry_identifiers` or parsing JSON columns.
    pub async fn load_entry_titles_by_ids(
        &self,
        ids: &[String],
    ) -> DbResult<HashMap<String, String>> {
        if ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut seen: HashSet<&str> = HashSet::with_capacity(ids.len());
        let unique_ids: Vec<&str> =
            ids.iter().map(String::as_str).filter(|id| seen.insert(*id)).collect();
        let mut tx = crate::db::begin_read(self.pool).await?;
        let rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            tx.conn(),
            &unique_ids,
            "SELECT id, title FROM entries WHERE id IN (",
            ")",
        )
        .await?;
        tx.commit().await?;
        Ok(rows.into_iter().collect())
    }

    /// Lightweight count of rankable members in `slug_or_id` without hydrating entries,
    /// loading comparisons, or running EP inference. Strictly read-only.
    #[cfg(test)]
    pub async fn count_rankable_members(&self, slug_or_id: &str, want: bool) -> DbResult<usize> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col = if want {
            let Some(col) = Self::lookup_want_collection_row_in_tx(tx.conn(), slug_or_id).await?
            else {
                return Ok(0);
            };
            col
        } else {
            Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, true).await?
        };
        let default_status = default_list_status_filter(
            raw_col.collection_role,
            raw_col.rule_json.as_deref(),
            raw_col.has_generator,
        );
        let compared_ids = if default_status == ListStatusFilter::Engaged {
            Self::load_global_compared_entry_ids_in_tx(tx.conn()).await?
        } else {
            Vec::new()
        };
        let count = if raw_col.is_dynamic() {
            Self::count_dynamic_members_in_tx(tx.conn(), &raw_col, default_status, &compared_ids)
                .await?
        } else {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT COUNT(*)
                 FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE ce.collection_id = ",
            );
            qb.push_bind(&raw_col.id).push(" AND e.merged_into_id IS NULL");
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            let raw_count: i64 = qb.build_query_scalar().fetch_one(tx.conn()).await?;
            usize::try_from(raw_count).unwrap_or(0)
        };
        tx.commit().await?;
        Ok(count)
    }

    /// Lightweight rankability check without hydrating entries, loading comparisons, or running
    /// EP inference. Returns `false` for `Starred`, collections with fewer than 2 rankable
    /// members, and unfiltered mixed-kind non-want manual lists. Strictly read-only.
    pub async fn is_collection_rankable(&self, slug_or_id: &str, want: bool) -> DbResult<bool> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col = if want {
            let Some(col) = Self::lookup_want_collection_row_in_tx(tx.conn(), slug_or_id).await?
            else {
                return Ok(false);
            };
            col
        } else {
            Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, true).await?
        };
        if raw_col.id == roche_core::identity::STARRED_COLLECTION_ID {
            tx.commit().await?;
            return Ok(false);
        }
        let default_status = default_list_status_filter(
            raw_col.collection_role,
            raw_col.rule_json.as_deref(),
            raw_col.has_generator,
        );
        let compared_ids = if default_status == ListStatusFilter::Engaged {
            Self::load_global_compared_entry_ids_in_tx(tx.conn()).await?
        } else {
            Vec::new()
        };
        let rankable = if raw_col.is_dynamic() {
            Self::count_dynamic_members_in_tx(tx.conn(), &raw_col, default_status, &compared_ids)
                .await?
                >= 2
        } else {
            let implied_kind = roche_core::domain::resolve_want_target_alias(slug_or_id, want)
                .and_then(roche_core::domain::WantTargetAlias::implied_kind);
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT COUNT(*), COUNT(DISTINCT e.kind)
                 FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE ce.collection_id = ",
            );
            qb.push_bind(&raw_col.id).push(" AND e.merged_into_id IS NULL");
            if let Some(k) = implied_kind {
                qb.push(" AND e.kind = ").push_bind(k);
            }
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            let (raw_count, distinct_kinds): (i64, i64) =
                qb.build_query_as().fetch_one(tx.conn()).await?;
            let is_priority = raw_col.collection_role == CollectionRole::Want;
            raw_count >= 2 && (is_priority || distinct_kinds <= 1)
        };
        tx.commit().await?;
        Ok(rankable)
    }

    /// Checks whether `entry_id` belongs to the full (status-unfiltered) collection `slug_or_id`
    /// and matches `kind_filter` when specified.
    pub async fn is_entry_in_full_collection(
        &self,
        slug_or_id: &str,
        want: bool,
        entry_id: &str,
        kind_filter: Option<EntryKind>,
    ) -> DbResult<bool> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let checked = Self::check_collection_member_ids_in_tx(
            tx.conn(),
            &raw_col,
            &[entry_id.to_owned()],
            ListStatusFilter::All,
            &[],
            kind_filter,
        )
        .await?;
        tx.commit().await?;
        Ok(checked.contains(entry_id))
    }

    /// Filters `entry_ids` to those matching `status` (using `engaged_compared_ids` when
    /// `status == ListStatusFilter::Engaged`).
    pub async fn filter_entry_ids_by_status(
        &self,
        entry_ids: &[String],
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
    ) -> DbResult<HashSet<String>> {
        if entry_ids.is_empty() {
            return Ok(HashSet::new());
        }
        if status == ListStatusFilter::All {
            return Ok(entry_ids.iter().cloned().collect());
        }
        let mut tx = crate::db::begin_read(self.pool).await?;
        let matched: Vec<String> = crate::db::query_util::fetch_chunked_scalar_with_builder(
            tx.conn(),
            entry_ids,
            |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT e.id FROM entries e WHERE e.merged_into_id IS NULL AND e.id IN (",
                );
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                append_list_status_filter_sql(&mut qb, status, engaged_compared_ids);
                qb
            },
        )
        .await?;
        tx.commit().await?;
        Ok(matched.into_iter().collect())
    }

    /// Resolves `raw_parent_id` across merges and returns its member entry IDs.
    pub async fn load_child_entry_ids_for_parent(
        &self,
        raw_parent_id: &str,
    ) -> DbResult<HashSet<String>> {
        let resolved_parent =
            self.follow_merged_id(raw_parent_id).await?.unwrap_or_else(|| raw_parent_id.to_owned());
        let child_ids = sqlx::query_scalar!(
            r#"SELECT entry_id as "entry_id!" FROM collection_entries WHERE collection_id = ?"#,
            &resolved_parent,
        )
        .fetch_all(self.pool)
        .await?
        .into_iter()
        .collect();
        Ok(child_ids)
    }

    /// Resolves a list of entry IDs through any `merged_into_id` chains, dropping missing entries.
    pub async fn resolve_canonical_ids(&self, ids: &[String]) -> DbResult<Vec<String>> {
        let mut resolved = Vec::with_capacity(ids.len());
        for id in ids {
            if let Some(canon) = self.follow_merged_id(id).await? {
                resolved.push(canon);
            }
        }
        Ok(resolved)
    }

    /// Returns up to `limit` most recently consumed entry IDs scoped to a collection so high-volume
    /// song scrobbles cannot drown out recent books/movies/albums and never trigger a full table scan
    /// over `consumption_log`.
    pub async fn load_recent_consumed_entry_ids_for_collection(
        &self,
        collection_id: &str,
        rule_json: Option<&str>,
        limit: usize,
    ) -> DbResult<Vec<String>> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let limit_i64 = i64::try_from(limit).unwrap_or(64);
        let clean_rule = rule_json.map(str::trim).filter(|s| !s.is_empty());

        // 1. Manual collection: drive directly from `collection_entries` (`CROSS JOIN`) so only
        //    this list's members probe `idx_consumption_log_entry_ts_iso`.
        if clean_rule.is_none() {
            let mut qb = build_manual_recent_consumed_query("", collection_id, limit_i64);
            let rows: Vec<String> = qb.build_query_scalar().fetch_all(self.pool).await?;
            return Ok(rows);
        }

        let rule_kinds = parse_dynamic_collection_rule(clean_rule)
            .as_ref()
            .map_or_else(Vec::new, collect_rule_kinds);

        // 2. Dynamic non-song kind(s): drive from `entries` (`idx_entries_kind_lower_title_id`)
        //    CROSS JOIN `consumption_log` (`idx_consumption_log_entry_ts_iso`) so song scrobbles
        //    are ignored.
        if !rule_kinds.is_empty() && !rule_kinds.contains(&EntryKind::Song) {
            let mut qb = build_non_song_recent_consumed_query("", &rule_kinds, limit_i64);
            let rows: Vec<String> = qb.build_query_scalar().fetch_all(self.pool).await?;
            return Ok(rows);
        }

        // 3. Dynamic `song` / mixed-with-song / unfiltered fallback: scan a bounded window off
        //    `idx_consumption_log_ts_iso` and deduplicate in Rust up to `limit`, never
        //    full-scanning 200k+ rows.
        self.load_bounded_recent_consumed_ids(&rule_kinds, limit, BOUNDED_RECENT_SCAN_LIMIT).await
    }

    async fn load_bounded_recent_consumed_ids(
        &self,
        kinds: &[EntryKind],
        limit: usize,
        scan_limit: i64,
    ) -> DbResult<Vec<String>> {
        let mut qb = build_bounded_recent_consumed_query("", kinds, scan_limit);
        let raw_ids: Vec<String> = qb.build_query_scalar().fetch_all(self.pool).await?;

        let mut seen: HashSet<String> = HashSet::with_capacity(limit.min(raw_ids.len()));
        let mut deduped = Vec::with_capacity(limit.min(raw_ids.len()));
        for id in raw_ids {
            if seen.insert(id.clone()) {
                deduped.push(id);
                if deduped.len() >= limit {
                    break;
                }
            }
        }
        Ok(deduped)
    }

    #[cfg(test)]
    pub async fn explain_recent_consumed_plan_for_collection(
        &self,
        collection_id: &str,
        rule_json: Option<&str>,
        limit: usize,
    ) -> DbResult<Vec<String>> {
        let limit_i64 = i64::try_from(limit).unwrap_or(64);
        let clean_rule = rule_json.map(str::trim).filter(|s| !s.is_empty());
        let rows: Vec<(i64, i64, i64, String)> = if clean_rule.is_none() {
            let mut qb =
                build_manual_recent_consumed_query("EXPLAIN QUERY PLAN ", collection_id, limit_i64);
            qb.build_query_as().fetch_all(self.pool).await?
        } else {
            let rule_kinds = parse_dynamic_collection_rule(clean_rule)
                .as_ref()
                .map_or_else(Vec::new, collect_rule_kinds);
            let mut qb = if !rule_kinds.is_empty() && !rule_kinds.contains(&EntryKind::Song) {
                build_non_song_recent_consumed_query("EXPLAIN QUERY PLAN ", &rule_kinds, limit_i64)
            } else {
                build_bounded_recent_consumed_query(
                    "EXPLAIN QUERY PLAN ",
                    &rule_kinds,
                    BOUNDED_RECENT_SCAN_LIMIT,
                )
            };
            qb.build_query_as().fetch_all(self.pool).await?
        };
        Ok(rows.into_iter().map(|(_, _, _, detail)| detail).collect())
    }

    /// Lightweight revision tuple `(count, max_sync_seq, sum_sync_seq)` for comparisons in
    /// `scope_collection_id` (`None` = global scope) used to invalidate cached EP scores cleanly
    /// across inserts, deletes, and entry-merge rewrites.
    pub async fn comparison_scope_revision(
        &self,
        scope_collection_id: Option<&str>,
    ) -> DbResult<(i64, i64, i64)> {
        let mut conn = self.pool.acquire().await?;
        Self::comparison_scope_revision_in_tx(&mut conn, scope_collection_id).await
    }

    async fn comparison_scope_revision_in_tx(
        conn: &mut SqliteConnection,
        scope_collection_id: Option<&str>,
    ) -> DbResult<(i64, i64, i64)> {
        let rev: (i64, i64, i64) = if let Some(scope_id) = scope_collection_id {
            sqlx::query_as(
                "SELECT COUNT(*), COALESCE(MAX(sync_seq), 0), COALESCE(SUM(sync_seq), 0)
                 FROM comparisons
                 WHERE scope_collection_id = ?",
            )
            .bind(scope_id)
            .fetch_one(&mut *conn)
            .await?
        } else {
            sqlx::query_as(
                "SELECT COUNT(*), COALESCE(MAX(sync_seq), 0), COALESCE(SUM(sync_seq), 0)
                 FROM comparisons
                 WHERE scope_collection_id IS NULL",
            )
            .fetch_one(&mut *conn)
            .await?
        };
        Ok(rev)
    }

    /// Lightweight lookup resolving `(collection_id, is_priority_scope, scope_collection_id)` for
    /// `slug_or_id` without hydrating collection members or running EP inference.
    pub async fn resolve_ranking_target(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> DbResult<(String, bool, Option<String>)> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        tx.commit().await?;
        if raw_col.collection_role == CollectionRole::Want {
            let scope_id = raw_col.id.clone();
            Ok((raw_col.id, true, Some(scope_id)))
        } else {
            Ok((raw_col.id, false, None))
        }
    }

    /// Lightweight lookup resolving whether `slug_or_id` ranks in priority (want) scope or global
    /// scope without hydrating collection members or running EP inference.
    pub async fn resolve_ranking_scope(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> DbResult<(bool, Option<String>)> {
        let (_, is_priority, scope_id) = self.resolve_ranking_target(slug_or_id, want).await?;
        Ok((is_priority, scope_id))
    }

    /// Loads `(revision, orderings)` for `scope_collection_id` inside a single read snapshot so
    /// cached EP scores can never pair newer orderings with an older revision (or vice versa).
    pub async fn load_revision_and_orderings_for_scope(
        &self,
        scope_collection_id: Option<&str>,
    ) -> DbResult<((i64, i64, i64), Vec<Vec<Vec<String>>>)> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let rev = Self::comparison_scope_revision_in_tx(tx.conn(), scope_collection_id).await?;
        let orderings =
            Self::load_orderings_for_scope_in_tx(tx.conn(), scope_collection_id).await?;
        tx.commit().await?;
        Ok((rev, orderings))
    }

    pub(super) async fn load_orderings_for_scope_in_tx(
        conn: &mut SqliteConnection,
        scope_collection_id: Option<&str>,
    ) -> DbResult<Vec<Vec<Vec<String>>>> {
        let json_rows = if let Some(scope_id) = scope_collection_id {
            sqlx::query_scalar!(
                r#"SELECT ordering_json as "ordering_json!" FROM comparisons
                   WHERE scope_collection_id = ?
                   ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) ASC, id ASC"#,
                scope_id,
            )
            .fetch_all(&mut *conn)
            .await?
        } else {
            sqlx::query_scalar!(
                r#"SELECT ordering_json as "ordering_json!" FROM comparisons
                   WHERE scope_collection_id IS NULL
                   ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) ASC, id ASC"#,
            )
            .fetch_all(&mut *conn)
            .await?
        };
        Ok(json_rows
            .into_iter()
            .filter_map(|j| serde_json::from_str::<Vec<Vec<String>>>(&j).ok())
            .collect())
    }

    /// Loads collection metadata, exact total & per-kind counts for the collection's ranking pool,
    /// lightweight `ComparedMemberStub`s ONLY for `compared_ids` belonging to the collection, and
    /// membership status for `check_member_ids` in both the ranking pool and full collection
    /// (deferring full-entry hydration to page-slice rendering).
    pub async fn load_collection_page_meta(
        &self,
        slug_or_id: &str,
        want: bool,
        compared_ids: &[String],
        check_member_ids: &[String],
    ) -> DbResult<CollectionPageMeta> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let meta = Self::load_collection_page_meta_in_tx(
            tx.conn(),
            slug_or_id,
            want,
            compared_ids,
            check_member_ids,
        )
        .await?;
        tx.commit().await?;
        Ok(meta)
    }

    #[expect(clippy::too_many_lines)]
    async fn load_collection_page_meta_in_tx(
        conn: &mut SqliteConnection,
        slug_or_id: &str,
        want: bool,
        compared_ids: &[String],
        check_member_ids: &[String],
    ) -> DbResult<CollectionPageMeta> {
        let raw_col =
            Self::resolve_target_collection_row_in_tx(&mut *conn, slug_or_id, want).await?;
        let is_priority_scope = raw_col.collection_role == CollectionRole::Want;
        let default_status_filter = default_list_status_filter(
            raw_col.collection_role,
            raw_col.rule_json.as_deref(),
            raw_col.has_generator,
        );
        let engaged_ids =
            if default_status_filter == ListStatusFilter::Engaged { compared_ids } else { &[] };
        let kind_counts = Self::load_collection_kind_counts_in_tx(
            &mut *conn,
            &raw_col,
            default_status_filter,
            engaged_ids,
        )
        .await?;
        let total_count: usize = kind_counts.iter().map(|(_, c)| *c).sum();
        let (all_total_count, all_kind_counts) = if default_status_filter == ListStatusFilter::All {
            (total_count, kind_counts.clone())
        } else {
            let full_kind_counts = Self::load_collection_kind_counts_in_tx(
                &mut *conn,
                &raw_col,
                ListStatusFilter::All,
                &[],
            )
            .await?;
            let all_total = full_kind_counts.iter().map(|(_, c)| *c).sum();
            (all_total, full_kind_counts)
        };

        // Every candidate in `compared_ids` is already in `engaged_ids` when `default_status_filter`
        // is `Engaged`, so applying the `Engaged` SQL filter here would be tautologically true
        // while doubling bind parameters and running unnecessary correlated subqueries.
        let stub_status = if default_status_filter == ListStatusFilter::Engaged {
            ListStatusFilter::All
        } else {
            default_status_filter
        };
        let compared_members = Self::load_collection_member_stubs_in_id_set_in_tx(
            &mut *conn,
            &raw_col,
            compared_ids,
            stub_status,
            &[],
        )
        .await?;
        let mut present_member_ids: HashSet<String> = HashSet::new();
        let mut present_in_full_ids: HashSet<String> = HashSet::new();
        if !check_member_ids.is_empty() {
            let compared_id_set: HashSet<&str> =
                compared_members.iter().map(|e| e.id.as_str()).collect();
            let mut unresolved_checks: Vec<String> = Vec::new();
            let mut seen_checks: HashSet<&str> = HashSet::new();
            for id in check_member_ids {
                if !seen_checks.insert(id.as_str()) {
                    continue;
                }
                if compared_id_set.contains(id.as_str()) {
                    present_member_ids.insert(id.clone());
                    present_in_full_ids.insert(id.clone());
                } else {
                    unresolved_checks.push(id.clone());
                }
            }
            if !unresolved_checks.is_empty() {
                let checked_pool = Self::check_collection_member_ids_in_tx(
                    &mut *conn,
                    &raw_col,
                    &unresolved_checks,
                    default_status_filter,
                    engaged_ids,
                    None,
                )
                .await?;
                present_member_ids.extend(checked_pool.iter().cloned());
                present_in_full_ids.extend(checked_pool);

                if default_status_filter != ListStatusFilter::All {
                    let remaining_full: Vec<String> = unresolved_checks
                        .into_iter()
                        .filter(|id| !present_in_full_ids.contains(id))
                        .collect();
                    if !remaining_full.is_empty() {
                        let checked_full = Self::check_collection_member_ids_in_tx(
                            &mut *conn,
                            &raw_col,
                            &remaining_full,
                            ListStatusFilter::All,
                            &[],
                            None,
                        )
                        .await?;
                        present_in_full_ids.extend(checked_full);
                    }
                }
            }
        }

        let summary = raw_col.into_summary(total_count, 0);
        Ok(CollectionPageMeta {
            collection: summary,
            is_priority_scope,
            default_status_filter,
            total_count,
            all_total_count,
            kind_counts,
            all_kind_counts,
            compared_members,
            present_member_ids,
            present_in_full_ids,
        })
    }

    /// Batch-loads tier computation inputs (`total_count`, `compared_ids`, `present_member_ids`)
    /// across multiple default kind list slugs inside a **single** `ReadTx` (1 pool connection),
    /// eliminating per-slug pool fan-out, redundant `ListStatusFilter::All` scans,
    /// `present_in_full_ids` probes, and `creators_json` hydration.
    ///
    /// Slugs backed by standard engaged single-kind dynamic lists are resolved in 3 batched SQL
    /// queries; any non-standard, customized, or alias slug falls back sequentially on the same
    /// `ReadTx` via [`Self::load_collection_page_meta_in_tx`].
    #[expect(clippy::too_many_lines)]
    pub async fn load_default_kind_list_tier_inputs(
        &self,
        slug_targets: &[(&str, &[String])],
        compared_ids: &[String],
    ) -> DbResult<HashMap<String, DefaultKindListTierInput>> {
        if slug_targets.is_empty() {
            return Ok(HashMap::new());
        }

        let mut tx = crate::db::begin_read(self.pool).await?;
        let slugs: Vec<&str> = slug_targets.iter().map(|(s, _)| *s).collect();
        let raw_cols: Vec<RawCollectionRow> = crate::db::query_util::fetch_chunked_by_ids(
            tx.conn(),
            &slugs,
            concat!(
                "SELECT ",
                raw_collection_columns!(),
                " FROM collection_specs cs
                 CROSS JOIN entries e ON e.id = cs.collection_id
                 WHERE e.merged_into_id IS NULL AND cs.slug IN ("
            ),
            ")",
        )
        .await?;
        let mut by_slug: HashMap<String, RawCollectionRow> = HashMap::with_capacity(raw_cols.len());
        for row in raw_cols {
            if let Some(slug) = row.slug.clone() {
                by_slug.insert(slug, row);
            }
        }

        let mut standard_slugs: Vec<(&str, EntryKind, &[String])> = Vec::new();
        let mut standard_kinds: Vec<EntryKind> = Vec::new();
        let mut fallback_slugs: Vec<(&str, &[String])> = Vec::new();
        for &(slug, target_ids) in slug_targets {
            if let Some(raw_col) = by_slug.get(slug) {
                if raw_col.collection_role == CollectionRole::Want {
                    continue;
                }
                let default_status = default_list_status_filter(
                    raw_col.collection_role,
                    raw_col.rule_json.as_deref(),
                    raw_col.has_generator,
                );
                if default_status == ListStatusFilter::Engaged
                    && let Some(rule_kind) =
                        extract_simple_all_kind_rule(raw_col.rule_json.as_deref())
                {
                    standard_slugs.push((slug, rule_kind, target_ids));
                    if !standard_kinds.contains(&rule_kind) {
                        standard_kinds.push(rule_kind);
                    }
                    continue;
                }
            }
            fallback_slugs.push((slug, target_ids));
        }

        let mut out: HashMap<String, DefaultKindListTierInput> =
            HashMap::with_capacity(slug_targets.len());

        if !standard_kinds.is_empty() {
            let counts_by_kind =
                Self::load_engaged_counts_for_kinds_in_tx(tx.conn(), &standard_kinds, compared_ids)
                    .await?;
            let (compared_by_kind, compared_sets_by_kind) =
                Self::load_compared_ids_by_kind_in_tx(tx.conn(), &standard_kinds, compared_ids)
                    .await?;
            let present_by_kind = Self::load_engaged_target_ids_by_kind_in_tx(
                tx.conn(),
                &standard_kinds,
                &standard_slugs,
                &compared_sets_by_kind,
            )
            .await?;

            for &(slug, rule_kind, _) in &standard_slugs {
                let total_count = counts_by_kind.get(&rule_kind).copied().unwrap_or(0);
                if total_count == 0 {
                    continue;
                }
                out.insert(
                    slug.to_owned(),
                    DefaultKindListTierInput {
                        total_count,
                        compared_ids: compared_by_kind.get(&rule_kind).cloned().unwrap_or_default(),
                        present_member_ids: present_by_kind
                            .get(&rule_kind)
                            .cloned()
                            .unwrap_or_default(),
                    },
                );
            }
        }

        for (slug, target_ids) in fallback_slugs {
            match Self::load_collection_page_meta_in_tx(
                tx.conn(),
                slug,
                false,
                compared_ids,
                target_ids,
            )
            .await
            {
                Ok(meta) => {
                    if meta.is_priority_scope || meta.total_count == 0 {
                        continue;
                    }
                    out.insert(
                        slug.to_owned(),
                        DefaultKindListTierInput {
                            total_count: meta.total_count,
                            compared_ids: meta.compared_members.into_iter().map(|m| m.id).collect(),
                            present_member_ids: meta.present_member_ids,
                        },
                    );
                }
                Err(DbError::NotFound(_)) => {}
                Err(err) => return Err(err),
            }
        }

        tx.commit().await?;
        Ok(out)
    }

    async fn load_engaged_counts_for_kinds_in_tx(
        conn: &mut SqliteConnection,
        kinds: &[EntryKind],
        compared_ids: &[String],
    ) -> DbResult<HashMap<EntryKind, usize>> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.kind, COUNT(*) FROM entries e WHERE e.merged_into_id IS NULL AND e.kind IN (",
        );
        {
            let mut sep = qb.separated(", ");
            for &kind in kinds {
                sep.push_bind(kind);
            }
        }
        qb.push(")");
        append_list_status_filter_sql(&mut qb, ListStatusFilter::Engaged, compared_ids);
        qb.push(" GROUP BY e.kind");
        let rows: Vec<(EntryKind, i64)> = qb.build_query_as().fetch_all(&mut *conn).await?;
        Ok(rows
            .into_iter()
            .filter_map(|(k, c)| usize::try_from(c).ok().filter(|&n| n > 0).map(|n| (k, n)))
            .collect())
    }

    async fn load_compared_ids_by_kind_in_tx(
        conn: &mut SqliteConnection,
        kinds: &[EntryKind],
        compared_ids: &[String],
    ) -> DbResult<(HashMap<EntryKind, Vec<String>>, HashMap<EntryKind, HashSet<String>>)> {
        let mut by_kind: HashMap<EntryKind, Vec<String>> = HashMap::new();
        let mut sets_by_kind: HashMap<EntryKind, HashSet<String>> = HashMap::new();
        if compared_ids.is_empty() {
            return Ok((by_kind, sets_by_kind));
        }
        let rows: Vec<(EntryKind, String)> =
            crate::db::query_util::fetch_chunked_with_builder(&mut *conn, compared_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT e.kind, e.id FROM entries e
                     WHERE e.merged_into_id IS NULL AND +e.kind IN (",
                );
                {
                    let mut sep = qb.separated(", ");
                    for &kind in kinds {
                        sep.push_bind(kind);
                    }
                }
                qb.push(") AND e.id IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        for (kind, id) in rows {
            if sets_by_kind.entry(kind).or_default().insert(id.clone()) {
                by_kind.entry(kind).or_default().push(id);
            }
        }
        Ok((by_kind, sets_by_kind))
    }

    async fn load_engaged_target_ids_by_kind_in_tx(
        conn: &mut SqliteConnection,
        kinds: &[EntryKind],
        standard_slugs: &[(&str, EntryKind, &[String])],
        compared_sets_by_kind: &HashMap<EntryKind, HashSet<String>>,
    ) -> DbResult<HashMap<EntryKind, HashSet<String>>> {
        let mut present_by_kind: HashMap<EntryKind, HashSet<String>> = HashMap::new();
        let mut unresolved_targets: Vec<String> = Vec::new();
        let mut seen_unresolved: HashSet<&str> = HashSet::new();
        for &(_, rule_kind, target_ids) in standard_slugs {
            let cmp_set = compared_sets_by_kind.get(&rule_kind);
            for id in target_ids {
                if cmp_set.is_some_and(|set| set.contains(id.as_str())) {
                    present_by_kind.entry(rule_kind).or_default().insert(id.clone());
                } else if seen_unresolved.insert(id.as_str()) {
                    unresolved_targets.push(id.clone());
                }
            }
        }
        if !unresolved_targets.is_empty() {
            let rows: Vec<(EntryKind, String)> = crate::db::query_util::fetch_chunked_with_builder(
                &mut *conn,
                &unresolved_targets,
                |chunk| {
                    let mut qb = QueryBuilder::<Sqlite>::new(
                        "SELECT e.kind, e.id FROM entries e
                             WHERE e.merged_into_id IS NULL AND +e.kind IN (",
                    );
                    {
                        let mut sep = qb.separated(", ");
                        for &kind in kinds {
                            sep.push_bind(kind);
                        }
                    }
                    qb.push(") AND e.id IN (");
                    crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                    qb.push(") AND ").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL);
                    qb
                },
            )
            .await?;
            for (kind, id) in rows {
                present_by_kind.entry(kind).or_default().insert(id);
            }
        }
        Ok(present_by_kind)
    }

    /// Loads per-kind member counts for `slug_or_id` under an explicit status filter.
    pub async fn load_collection_kind_counts_for_status(
        &self,
        slug_or_id: &str,
        want: bool,
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
    ) -> DbResult<Vec<(EntryKind, usize)>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let counts = Self::load_collection_kind_counts_in_tx(
            tx.conn(),
            &raw_col,
            status,
            engaged_compared_ids,
        )
        .await?;
        tx.commit().await?;
        Ok(counts)
    }

    /// Loads `collection_entries.added_at` for a single `(collection_id, entry_id)` membership.
    pub async fn load_collection_entry_added_at(
        &self,
        collection_id: &str,
        entry_id: &str,
    ) -> DbResult<Option<UtcDateTime>> {
        let added_at: Option<UtcDateTime> = sqlx::query_scalar(
            "SELECT added_at FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
        )
        .bind(collection_id)
        .bind(entry_id)
        .fetch_optional(self.pool)
        .await?;
        Ok(added_at)
    }

    async fn load_collection_entry_added_at_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        entry_ids: &[String],
    ) -> DbResult<HashMap<String, UtcDateTime>> {
        if entry_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let col_id_owned = collection_id.to_owned();
        let rows: Vec<(String, UtcDateTime)> =
            crate::db::query_util::fetch_chunked_with_builder(&mut *conn, entry_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entry_id, added_at FROM collection_entries WHERE collection_id = ",
                );
                qb.push_bind(col_id_owned.clone()).push(" AND entry_id IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        Ok(rows.into_iter().collect())
    }

    /// Counts members in `slug_or_id` sorting strictly before `(target_title, target_id)` under
    /// article-ignoring alphabetical order `(<sort_key>, LOWER(e.title), e.id)` so entry rank
    /// appearances stay O(log N) without loading all rows.
    #[expect(clippy::too_many_arguments)]
    pub async fn count_collection_entries_alpha_before(
        &self,
        slug_or_id: &str,
        want: bool,
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
        kind_filter: Option<EntryKind>,
        target_title: &str,
        target_id: &str,
    ) -> DbResult<usize> {
        let target_sort_key = roche_core::sort::sort_title_key_sqlite(target_title);
        let target_ascii_lower_title = target_title.to_ascii_lowercase();
        self.count_collection_band_filtered(
            slug_or_id,
            want,
            &CollectionBandQuery::AlphaBefore {
                status,
                engaged_compared_ids,
                kind_filter,
                target_sort_key: &target_sort_key,
                target_ascii_lower_title: &target_ascii_lower_title,
                target_id,
            },
        )
        .await
    }

    pub(crate) async fn count_collection_band_filtered(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &CollectionBandQuery<'_>,
    ) -> DbResult<usize> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let Some(target) = resolve_collection_rule_target(&raw_col) else {
            tx.commit().await?;
            return Ok(0);
        };
        let mut qb = build_filtered_collection_qb(&raw_col, &target, SelectMode::Count, filter);
        let cnt: i64 = qb.build_query_scalar().fetch_one(tx.conn()).await?;
        tx.commit().await?;
        Ok(usize::try_from(cnt).unwrap_or(0))
    }

    pub(crate) async fn load_collection_band_slice_with_added_at(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &CollectionBandQuery<'_>,
        limit: usize,
        offset: usize,
    ) -> DbResult<Vec<(CatalogEntry, Option<UtcDateTime>)>> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col =
            Self::resolve_target_collection_row_in_tx(tx.conn(), slug_or_id, want).await?;
        let Some(target) = resolve_collection_rule_target(&raw_col) else {
            tx.commit().await?;
            return Ok(Vec::new());
        };

        let mut qb = build_filtered_collection_qb(&raw_col, &target, SelectMode::Entries, filter);
        qb.push(concat!(
            " ORDER BY ",
            crate::db::sql_order_by_title!("e.title", "ASC"),
            ", e.id ASC LIMIT "
        ))
        .push_bind(i64::try_from(limit).unwrap_or(200))
        .push(" OFFSET ")
        .push_bind(i64::try_from(offset).unwrap_or(0));
        let page_raw: Vec<RawEntryRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        let hydrated = Self::hydrate_entries_in_tx(tx.conn(), page_raw).await?;
        let added_at_by_id = if raw_col.is_dynamic() || hydrated.is_empty() {
            HashMap::new()
        } else {
            let ids: Vec<String> = hydrated.iter().map(|e| e.id.clone()).collect();
            Self::load_collection_entry_added_at_in_tx(tx.conn(), &raw_col.id, &ids).await?
        };
        tx.commit().await?;
        Ok(hydrated
            .into_iter()
            .map(|entry| {
                let added_at = added_at_by_id.get(&entry.id).copied();
                (entry, added_at)
            })
            .collect())
    }

    /// Loads collection metadata, total member count, scoped comparison revision/orderings, all
    /// compared entries, and the top `page_size` uncompared entries (ordered per `sort`) together
    /// with `collection_entries.added_at` for the canonical unified Queue
    /// (`WANT_TO_READ_COLLECTION_ID`) in a single consistent read transaction.
    #[expect(clippy::too_many_lines)]
    pub async fn load_unified_queue_overview_batch(
        &self,
        page_size: usize,
        sort: WantQueueSort,
    ) -> DbResult<UnifiedQueueOverviewBatch> {
        let col_id = WANT_TO_READ_COLLECTION_ID;
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw_col = Self::lookup_collection_row_in_tx(tx.conn(), col_id, false).await?;
        let total_raw: i64 = sqlx::query_scalar(
            "SELECT COUNT(*)
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             WHERE ce.collection_id = ? AND e.merged_into_id IS NULL",
        )
        .bind(col_id)
        .fetch_one(tx.conn())
        .await?;
        let total_count = usize::try_from(total_raw).unwrap_or(0);
        let collection = raw_col.into_summary(total_count, 0);

        if total_count == 0 || page_size == 0 {
            tx.commit().await?;
            return Ok(UnifiedQueueOverviewBatch {
                collection,
                total_count,
                revision: (0, 0, 0),
                orderings: Vec::new(),
                compared_members: Vec::new(),
                uncompared_slice: Vec::new(),
                added_at_by_id: HashMap::new(),
            });
        }

        let comp_rows: Vec<(String, i64)> = sqlx::query_as(
            "SELECT ordering_json, sync_seq
             FROM comparisons
             WHERE scope_collection_id = ?
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) ASC, id ASC",
        )
        .bind(col_id)
        .fetch_all(tx.conn())
        .await?;

        let mut revision: (i64, i64, i64) = (0, 0, 0);
        let mut orderings: Vec<Vec<Vec<String>>> = Vec::with_capacity(comp_rows.len());
        let mut seen_cmp_ids: HashSet<String> = HashSet::new();
        let mut compared_ids: Vec<String> = Vec::new();
        for (ordering_json, sync_seq) in comp_rows {
            if revision.0 == 0 {
                revision.1 = sync_seq;
            } else {
                revision.1 = revision.1.max(sync_seq);
            }
            revision.0 += 1;
            revision.2 = revision.2.saturating_add(sync_seq);
            if let Ok(ord) = serde_json::from_str::<Vec<Vec<String>>>(&ordering_json) {
                for eid in ord.iter().flat_map(|g| g.iter()) {
                    if seen_cmp_ids.insert(eid.clone()) {
                        compared_ids.push(eid.clone());
                    }
                }
                orderings.push(ord);
            }
        }

        let compared_raw: Vec<QueueMemberRawRow> = if compared_ids.is_empty() {
            Vec::new()
        } else {
            let id_refs: Vec<&str> = compared_ids.iter().map(String::as_str).collect();
            crate::db::query_util::fetch_chunked_with_builder(tx.conn(), &id_refs, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(concat!(
                    "SELECT ce.added_at AS q_added_at, ",
                    raw_entry_columns!(e),
                    " FROM collection_entries ce
                     JOIN entries e ON e.id = ce.entry_id
                     WHERE ce.collection_id = "
                ));
                qb.push_bind(col_id).push(" AND e.merged_into_id IS NULL AND ce.entry_id IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?
        };

        let uncompared_order_sql = match sort {
            WantQueueSort::AddedDesc => {
                "strftime('%Y-%m-%dT%H:%M:%fZ', ce.added_at) DESC, \
                 strftime('%Y-%m-%dT%H:%M:%fZ', e.created_at) DESC, e.id DESC"
            }
            WantQueueSort::Priority | WantQueueSort::TitleAsc => {
                concat!(crate::db::sql_order_by_title!("e.title", "ASC"), ", e.id ASC")
            }
            WantQueueSort::PublishedDesc => {
                "CASE WHEN e.published_at IS NOT NULL OR e.release_year IS NOT NULL THEN 0 ELSE 1 END ASC, \
                 COALESCE(e.release_year, CAST(strftime('%Y', e.published_at) AS INTEGER)) DESC, \
                 COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', e.published_at), '') DESC, \
                 strftime('%Y-%m-%dT%H:%M:%fZ', ce.added_at) DESC, e.id DESC"
            }
        };

        let limit_i64 = i64::try_from(page_size).unwrap_or(i64::MAX);
        let cmp_ids_json = (!compared_ids.is_empty())
            .then(|| serde_json::to_string(&compared_ids).unwrap_or_else(|_| "[]".to_owned()));
        let mut uncompared_qb = QueryBuilder::<Sqlite>::new("");
        if let Some(ref ids_json) = cmp_ids_json {
            uncompared_qb
                .push("WITH cmp_ids(eid) AS MATERIALIZED (SELECT value FROM json_each(")
                .push_bind(ids_json.as_str())
                .push(")) ");
        }
        uncompared_qb
            .push(concat!(
                "SELECT ce.added_at AS q_added_at, ",
                raw_entry_columns!(e),
                " FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE ce.collection_id = "
            ))
            .push_bind(col_id)
            .push(" AND e.merged_into_id IS NULL");
        if cmp_ids_json.is_some() {
            uncompared_qb
                .push(" AND NOT EXISTS (SELECT 1 FROM cmp_ids c WHERE c.eid = ce.entry_id)");
        }
        uncompared_qb
            .push(" ORDER BY ")
            .push(uncompared_order_sql)
            .push(" LIMIT ")
            .push_bind(limit_i64);
        let uncompared_raw: Vec<QueueMemberRawRow> =
            uncompared_qb.build_query_as().fetch_all(tx.conn()).await?;

        let mut seen_entry_ids: HashSet<String> = HashSet::new();
        let mut unique_raw_rows: Vec<RawEntryRow> =
            Vec::with_capacity(compared_raw.len() + uncompared_raw.len());
        for row in compared_raw.iter().chain(uncompared_raw.iter()) {
            if seen_entry_ids.insert(row.entry.id.clone()) {
                unique_raw_rows.push(row.entry.clone());
            }
        }
        let hydrated_vec = Self::hydrate_entries_in_tx(tx.conn(), unique_raw_rows).await?;
        let mut hydrated_by_id: HashMap<String, CatalogEntry> =
            hydrated_vec.into_iter().map(|e| (e.id.clone(), e)).collect();
        tx.commit().await?;

        let mut added_at_by_id: HashMap<String, UtcDateTime> =
            HashMap::with_capacity(compared_raw.len() + uncompared_raw.len());
        let mut compared_members = Vec::with_capacity(compared_raw.len());
        for row in compared_raw {
            if let Some(entry) = hydrated_by_id.remove(&row.entry.id) {
                added_at_by_id.insert(entry.id.clone(), row.q_added_at);
                compared_members.push(entry);
            }
        }
        let mut uncompared_slice = Vec::with_capacity(uncompared_raw.len());
        for row in uncompared_raw {
            if let Some(entry) = hydrated_by_id.remove(&row.entry.id) {
                added_at_by_id.insert(entry.id.clone(), row.q_added_at);
                uncompared_slice.push(entry);
            }
        }

        Ok(UnifiedQueueOverviewBatch {
            collection,
            total_count,
            revision,
            orderings,
            compared_members,
            uncompared_slice,
            added_at_by_id,
        })
    }

    async fn resolve_target_collection_row_in_tx(
        conn: &mut SqliteConnection,
        slug_or_id: &str,
        want: bool,
    ) -> DbResult<RawCollectionRow> {
        if want {
            Self::lookup_want_collection_row_in_tx(&mut *conn, slug_or_id).await?.ok_or_else(|| {
                DbError::NotFound(format!("Want collection '{slug_or_id}' not found"))
            })
        } else {
            Self::lookup_collection_row_in_tx(&mut *conn, slug_or_id, true).await
        }
    }

    async fn load_collection_kind_counts_in_tx(
        conn: &mut SqliteConnection,
        raw_col: &RawCollectionRow,
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
    ) -> DbResult<Vec<(EntryKind, usize)>> {
        let Some(target) = resolve_collection_rule_target(raw_col) else {
            return Ok(Vec::new());
        };
        let mut qb = build_collection_select_qb(
            raw_col,
            &target,
            SelectMode::KindCounts,
            false,
            status,
            engaged_compared_ids,
        );
        qb.push(" GROUP BY e.kind ORDER BY cnt DESC, e.kind ASC");
        let rows: Vec<(EntryKind, i64)> = qb.build_query_as().fetch_all(&mut *conn).await?;
        Ok(rows
            .into_iter()
            .filter_map(|(k, c)| usize::try_from(c).ok().filter(|&n| n > 0).map(|n| (k, n)))
            .collect())
    }

    async fn load_collection_member_stubs_in_id_set_in_tx(
        conn: &mut SqliteConnection,
        raw_col: &RawCollectionRow,
        candidate_ids: &[String],
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
    ) -> DbResult<Vec<ComparedMemberStub>> {
        if candidate_ids.is_empty() {
            return Ok(Vec::new());
        }
        let Some(target) = resolve_collection_rule_target(raw_col) else {
            return Ok(Vec::new());
        };

        let id_col = if raw_col.is_dynamic() { "e.id" } else { "ce.entry_id" };
        let matched: Vec<RawComparedStubRow> =
            crate::db::query_util::fetch_chunked_with_builder(&mut *conn, candidate_ids, |chunk| {
                let mut qb = build_collection_select_qb(
                    raw_col,
                    &target,
                    SelectMode::ComparedStubs,
                    true,
                    status,
                    engaged_compared_ids,
                );
                qb.push(" AND ").push(id_col).push(" IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        Ok(matched.into_iter().map(RawComparedStubRow::into_stub).collect())
    }

    async fn check_collection_member_ids_in_tx(
        conn: &mut SqliteConnection,
        raw_col: &RawCollectionRow,
        candidate_ids: &[String],
        status: ListStatusFilter,
        engaged_compared_ids: &[String],
        kind_filter: Option<EntryKind>,
    ) -> DbResult<HashSet<String>> {
        if candidate_ids.is_empty() {
            return Ok(HashSet::new());
        }
        let Some(target) = resolve_collection_rule_target(raw_col) else {
            return Ok(HashSet::new());
        };

        let id_col = if raw_col.is_dynamic() { "e.id" } else { "ce.entry_id" };
        let ids: Vec<String> = crate::db::query_util::fetch_chunked_scalar_with_builder(
            &mut *conn,
            candidate_ids,
            |chunk| {
                let mut qb = build_collection_select_qb(
                    raw_col,
                    &target,
                    SelectMode::IdOnly,
                    true,
                    status,
                    engaged_compared_ids,
                );
                if let Some(k) = kind_filter {
                    qb.push(" AND e.kind = ").push_bind(k);
                }
                qb.push(" AND ").push(id_col).push(" IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            },
        )
        .await?;
        Ok(ids.into_iter().collect())
    }

    /// Loads cached solved EP component score blobs and `updated_at` timestamps from local SQLite
    /// storage by 32-byte digest.
    pub async fn load_ep_component_cache_entries(
        &self,
        digests: &[[u8; 32]],
    ) -> DbResult<HashMap<[u8; 32], (usize, Vec<u8>, i64)>> {
        if digests.is_empty() {
            return Ok(HashMap::new());
        }
        let mut conn = self.pool.acquire().await?;
        let mut out = HashMap::with_capacity(digests.len());
        for chunk in digests.chunks(crate::db::query_util::SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT digest, item_count, scores_blob, updated_at \
                 FROM ep_component_cache WHERE digest IN (",
            );
            let mut sep = qb.separated(", ");
            for digest in chunk {
                sep.push_bind(digest.as_slice());
            }
            sep.push_unseparated(")");
            let rows: Vec<(Vec<u8>, i64, Vec<u8>, i64)> =
                qb.build_query_as().fetch_all(&mut *conn).await?;
            for (raw_digest, item_count, blob, updated_at) in rows {
                if let (Ok(arr), Ok(cnt)) =
                    (<[u8; 32]>::try_from(raw_digest.as_slice()), usize::try_from(item_count))
                {
                    out.insert(arr, (cnt, blob, updated_at));
                }
            }
        }
        Ok(out)
    }

    /// Lazily refreshes `updated_at` on stale persisted EP cache hits so LRU pruning keeps hot
    /// long-lived components ahead of one-off stale ones.
    pub async fn touch_ep_component_cache_entries(
        &self,
        digests: &[[u8; 32]],
        lock_timeout: std::time::Duration,
    ) -> DbResult<()> {
        if digests.is_empty() {
            return Ok(());
        }
        let Some(mut tx) =
            WriteTx::try_begin_with_timeout(self.pool, self.write_lock, lock_timeout).await?
        else {
            return Ok(());
        };
        let now_secs = now_utc().timestamp_secs();
        for chunk in digests.chunks(crate::db::query_util::SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new("UPDATE ep_component_cache SET updated_at = ");
            qb.push_bind(now_secs);
            qb.push(" WHERE digest IN (");
            let mut sep = qb.separated(", ");
            for digest in chunk {
                sep.push_bind(digest.as_slice());
            }
            sep.push_unseparated(")");
            qb.build().execute(tx.conn()).await?;
        }
        tx.commit().await?;
        Ok(())
    }

    /// Best-effort persistence of solved EP component blobs into local SQLite storage.
    ///
    /// Uses a bounded write-lock wait (`lock_timeout`) so foreground paths never stall behind long
    /// background writes; if the lock is busy, the in-memory LRU still retains the solved scores.
    pub async fn save_ep_component_cache_entries(
        &self,
        entries: &[([u8; 32], usize, Vec<u8>)],
        max_entries: usize,
        lock_timeout: std::time::Duration,
    ) -> DbResult<()> {
        if entries.is_empty() {
            return Ok(());
        }
        let Some(mut tx) =
            WriteTx::try_begin_with_timeout(self.pool, self.write_lock, lock_timeout).await?
        else {
            return Ok(());
        };
        let now_secs = now_utc().timestamp_secs();
        for (digest, item_count, blob) in entries {
            let cnt = i64::try_from(*item_count).unwrap_or(0);
            if cnt <= 0 {
                continue;
            }
            sqlx::query(
                "INSERT INTO ep_component_cache (digest, item_count, scores_blob, updated_at)
                 VALUES (?, ?, ?, ?)
                 ON CONFLICT(digest) DO UPDATE SET
                     item_count = excluded.item_count,
                     scores_blob = excluded.scores_blob,
                     updated_at = excluded.updated_at",
            )
            .bind(digest.as_slice())
            .bind(cnt)
            .bind(blob.as_slice())
            .bind(now_secs)
            .execute(tx.conn())
            .await?;
        }
        Self::prune_ep_component_cache_in_tx(tx.conn(), max_entries).await?;
        tx.commit().await?;
        Ok(())
    }

    async fn prune_ep_component_cache_in_tx(
        conn: &mut SqliteConnection,
        max_entries: usize,
    ) -> std::result::Result<(), sqlx::Error> {
        let cap = i64::try_from(max_entries.max(1)).unwrap_or(1024);
        let total: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM ep_component_cache")
            .fetch_one(&mut *conn)
            .await?;
        if total > cap {
            let excess = total - cap;
            sqlx::query(
                "DELETE FROM ep_component_cache
                 WHERE digest IN (
                     SELECT digest FROM ep_component_cache
                     ORDER BY updated_at ASC, digest DESC
                     LIMIT ?
                 )",
            )
            .bind(excess)
            .execute(&mut *conn)
            .await?;
        }
        Ok(())
    }
}

#[derive(sqlx::FromRow)]
struct QueueMemberRawRow {
    q_added_at: UtcDateTime,
    #[sqlx(flatten)]
    entry: RawEntryRow,
}

#[derive(Clone, Copy)]
enum SelectMode {
    Count,
    KindCounts,
    IdOnly,
    ComparedStubs,
    Entries,
}

enum CollectionRuleTarget {
    Manual,
    Dynamic(DynamicCollectionRule),
}

fn resolve_collection_rule_target(raw_col: &RawCollectionRow) -> Option<CollectionRuleTarget> {
    if raw_col.is_dynamic() {
        parse_dynamic_collection_rule(raw_col.rule_json.as_deref())
            .map(CollectionRuleTarget::Dynamic)
    } else {
        Some(CollectionRuleTarget::Manual)
    }
}

/// Batched tier computation inputs for a single default kind list slug.
#[derive(Debug, Clone, Default)]
pub struct DefaultKindListTierInput {
    pub total_count: usize,
    pub compared_ids: Vec<String>,
    pub present_member_ids: HashSet<String>,
}

/// Pre-tokenized search filter plus precomputed matching feed IDs shared between compared stubs
/// and SQL zero/unengaged bands in list-detail pagination.
#[derive(Debug, Clone, Copy)]
pub struct CollectionSearchFilter<'a> {
    pub terms: &'a [crate::db::items::SearchTerm],
    pub matched_feeds: &'a crate::db::search_sql::MatchedCollectionIds,
}

pub enum CollectionBandQuery<'a> {
    ZeroBand {
        status: ListStatusFilter,
        engaged_compared_ids: &'a [String],
        kind_filter: Option<EntryKind>,
        search: Option<CollectionSearchFilter<'a>>,
        exclude_ids: &'a HashSet<String>,
    },
    Unengaged {
        engaged_compared_ids: &'a [String],
        kind_filter: Option<EntryKind>,
        search: Option<CollectionSearchFilter<'a>>,
    },
    AlphaBefore {
        status: ListStatusFilter,
        engaged_compared_ids: &'a [String],
        kind_filter: Option<EntryKind>,
        target_sort_key: &'a str,
        target_ascii_lower_title: &'a str,
        target_id: &'a str,
    },
}

fn build_collection_select_qb(
    raw_col: &RawCollectionRow,
    target: &CollectionRuleTarget,
    mode: SelectMode,
    suppress_kind_index: bool,
    status: ListStatusFilter,
    engaged_compared_ids: &[String],
) -> QueryBuilder<Sqlite> {
    let prefix = match mode {
        SelectMode::Count => "SELECT COUNT(*)",
        SelectMode::KindCounts => "SELECT e.kind, COUNT(*) AS cnt",
        SelectMode::IdOnly => "SELECT e.id",
        SelectMode::ComparedStubs => {
            "SELECT e.id, e.kind, e.title, e.creators_json, e.release_year"
        }
        SelectMode::Entries => concat!("SELECT ", raw_entry_columns!(e)),
    };
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    match target {
        CollectionRuleTarget::Dynamic(rule) => {
            qb.push(" FROM entries e WHERE e.merged_into_id IS NULL");
            append_dynamic_rule_sql_filters_opts(&mut qb, rule, suppress_kind_index);
        }
        CollectionRuleTarget::Manual => {
            // Drive manual collections from `collection_entries` so filtering a small list by
            // `kind = 'song'` never flips SQLite into scanning 30k songs.
            qb.push(
                " FROM collection_entries ce
                  CROSS JOIN entries e ON e.id = ce.entry_id
                  WHERE ce.collection_id = ",
            )
            .push_bind(raw_col.id.clone())
            .push(" AND e.merged_into_id IS NULL");
        }
    }
    append_list_status_filter_sql(&mut qb, status, engaged_compared_ids);
    qb
}

fn build_filtered_collection_qb(
    raw_col: &RawCollectionRow,
    target: &CollectionRuleTarget,
    mode: SelectMode,
    filter: &CollectionBandQuery<'_>,
) -> QueryBuilder<Sqlite> {
    match filter {
        CollectionBandQuery::ZeroBand {
            status,
            engaged_compared_ids,
            kind_filter,
            search,
            exclude_ids,
        } => {
            let mut qb = build_collection_select_qb(
                raw_col,
                target,
                mode,
                false,
                *status,
                engaged_compared_ids,
            );
            append_optional_kind_and_query_filters(&mut qb, *kind_filter, *search);
            append_exclude_ids_filter(&mut qb, exclude_ids);
            qb
        }
        CollectionBandQuery::Unengaged { engaged_compared_ids, kind_filter, search } => {
            let mut qb = build_collection_select_qb(
                raw_col,
                target,
                mode,
                false,
                ListStatusFilter::All,
                &[],
            );
            append_unengaged_filter_sql(&mut qb, engaged_compared_ids);
            append_optional_kind_and_query_filters(&mut qb, *kind_filter, *search);
            qb
        }
        CollectionBandQuery::AlphaBefore {
            status,
            engaged_compared_ids,
            kind_filter,
            target_sort_key,
            target_ascii_lower_title,
            target_id,
        } => {
            let mut qb = build_collection_select_qb(
                raw_col,
                target,
                mode,
                false,
                *status,
                engaged_compared_ids,
            );
            append_optional_kind_and_query_filters(&mut qb, *kind_filter, None);
            let sort_expr = crate::db::sql_sort_title_expr!("e.title");
            qb.push(" AND (")
                .push(sort_expr)
                .push(" < ")
                .push_bind(*target_sort_key)
                .push(" OR (")
                .push(sort_expr)
                .push(" = ")
                .push_bind(*target_sort_key)
                .push(" AND (LOWER(e.title) < ")
                .push_bind(*target_ascii_lower_title)
                .push(" OR (LOWER(e.title) = ")
                .push_bind(*target_ascii_lower_title)
                .push(" AND e.id < ")
                .push_bind(*target_id)
                .push("))))");
            qb
        }
    }
}

fn append_exclude_ids_filter(qb: &mut QueryBuilder<Sqlite>, exclude_ids: &HashSet<String>) {
    if exclude_ids.is_empty() {
        return;
    }
    if exclude_ids.len() <= 450 {
        qb.push(" AND e.id NOT IN (");
        let mut sep = qb.separated(", ");
        for ex in exclude_ids {
            sep.push_bind(ex.clone());
        }
        sep.push_unseparated(")");
    } else {
        let ids: Vec<&str> = exclude_ids.iter().map(String::as_str).collect();
        let json_array = serde_json::to_string(&ids).unwrap_or_else(|_| "[]".to_owned());
        qb.push(" AND e.id NOT IN (SELECT value FROM json_each(").push_bind(json_array).push("))");
    }
}

fn append_optional_kind_and_query_filters(
    qb: &mut QueryBuilder<Sqlite>,
    kind_filter: Option<EntryKind>,
    search: Option<CollectionSearchFilter<'_>>,
) {
    if let Some(k) = kind_filter {
        qb.push(" AND e.kind = ").push_bind(k);
    }
    let Some(s) = search else {
        return;
    };
    if s.terms.is_empty() {
        qb.push(" AND 1 = 0");
        return;
    }

    qb.push(" AND (");
    for (idx, term) in s.terms.iter().enumerate() {
        if idx > 0 {
            qb.push(" AND ");
        }
        qb.push("(");
        crate::db::search_sql::append_text_matches_substring(
            qb,
            "e.title",
            &term.raw_token,
            &term.like_pattern,
        );
        qb.push(" OR EXISTS (SELECT 1 FROM json_each(e.creators_json) jc WHERE ");
        crate::db::search_sql::append_text_matches_substring(
            qb,
            "jc.value",
            &term.raw_token,
            &term.like_pattern,
        );
        qb.push(") OR CAST(COALESCE(e.release_year, '') AS TEXT) LIKE ")
            .push_bind(term.like_pattern.clone())
            .push(" ESCAPE '\\'");
        let term_fts = format!("{{title creators}}: {}", term.fts_clause);
        qb.push(" OR e.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ")
            .push_bind(term_fts)
            .push(")");
        if let Some(per_term_json) = s.matched_feeds.per_term_json(idx) {
            qb.push(" OR ");
            crate::db::search_sql::append_entry_in_json_collection_ids(qb, "e.id", &per_term_json);
        }
        qb.push(")");
    }
    qb.push(")");
}

const BOUNDED_RECENT_SCAN_LIMIT: i64 = 512;

fn collect_rule_kinds(rule: &DynamicCollectionRule) -> Vec<EntryKind> {
    let mut kinds = Vec::new();
    if let Some(kind) = rule.kind {
        kinds.push(kind);
    }
    for &kind in &rule.kinds {
        if !kinds.contains(&kind) {
            kinds.push(kind);
        }
    }
    kinds
}

fn build_manual_recent_consumed_query(
    prefix: &str,
    collection_id: &str,
    limit_i64: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    qb.push(
        "SELECT e.id
         FROM collection_entries ce
         CROSS JOIN entries e ON e.id = ce.entry_id AND e.merged_into_id IS NULL
         CROSS JOIN consumption_log cl ON cl.entry_id = e.id AND cl.status = 'consumed'
         WHERE ce.collection_id = ",
    )
    .push_bind(collection_id.to_owned())
    .push(
        " GROUP BY e.id
          ORDER BY MAX(COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts), cl.ts)) DESC
          LIMIT ",
    )
    .push_bind(limit_i64);
    qb
}

fn build_non_song_recent_consumed_query(
    prefix: &str,
    kinds: &[EntryKind],
    limit_i64: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    // SQLite without STAT4 lacks per-kind histograms, and startup `PRAGMA optimize` on an empty
    // catalog seeds `sqlite_stat1` with 100% `collection` rows (12 12 1 1). On multi-kind
    // `e.kind IN (...)` queries, SQLite can therefore prefer `SCAN e` or
    // `SCAN e USING INDEX sqlite_autoindex_entries_1` (scanning all 30k+ songs). Pinning
    // `INDEXED BY idx_entries_kind_lower_title_id` alongside unary `GROUP BY +e.id` guarantees
    // `SEARCH e USING ... idx_entries_kind_lower_title_id (kind=?)` both before and after ANALYZE.
    qb.push(
        "SELECT e.id
         FROM entries e INDEXED BY idx_entries_kind_lower_title_id
         CROSS JOIN consumption_log cl ON cl.entry_id = e.id
         WHERE e.kind IN (",
    );
    {
        let mut sep = qb.separated(", ");
        for &kind in kinds {
            sep.push_bind(kind);
        }
    }
    qb.push(
        ") AND e.merged_into_id IS NULL AND cl.status = 'consumed'
         GROUP BY +e.id
         ORDER BY MAX(COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts), cl.ts)) DESC
         LIMIT ",
    )
    .push_bind(limit_i64);
    qb
}

fn build_bounded_recent_consumed_query(
    prefix: &str,
    kinds: &[EntryKind],
    scan_limit: i64,
) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    qb.push(
        "SELECT cl.entry_id
         FROM consumption_log cl
         CROSS JOIN entries e ON e.id = cl.entry_id AND e.merged_into_id IS NULL
         WHERE cl.status = 'consumed'",
    );
    if !kinds.is_empty() {
        qb.push(" AND e.kind IN (");
        let mut sep = qb.separated(", ");
        for &kind in kinds {
            sep.push_bind(kind);
        }
        qb.push(")");
    }
    qb.push(
        " ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, cl.id DESC
          LIMIT ",
    )
    .push_bind(scan_limit);
    qb
}
