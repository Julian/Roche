use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use roche_core::{
    domain::{
        ListStatusFilter, default_list_status_filter, is_want_to_read_base_slug,
        parse_dynamic_collection_rule,
    },
    identity::{collection_entry_natural_key, deterministic_system_collection_id},
};

use super::{
    CatalogRepo,
    models::{
        CatalogEntry, CatalogError, CatalogResult, CollectionSummary, DynamicCollectionRule,
        RawCollectionRow, RawEntryRow, UpsertEntryInput, WantSearchMatch, raw_collection_columns,
        raw_entry_columns,
    },
};
use crate::{
    db::{
        WriteTx,
        entries_core::{self, EntryInsertParams},
        sync::SyncRepo,
    },
    domain::{ActivityAction, ActivityEntityType, CollectionRole, EntryKind, HexColor},
};

impl CatalogRepo<'_> {
    #[allow(clippy::too_many_lines)]
    pub async fn list_collections(
        &self,
        include_want: bool,
        include_system: bool,
    ) -> CatalogResult<Vec<CollectionSummary>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let mut qb = QueryBuilder::<Sqlite>::new(concat!(
            "SELECT ",
            raw_collection_columns!(),
            " FROM collection_specs cs
             CROSS JOIN entries e ON e.id = cs.collection_id
             WHERE e.merged_into_id IS NULL AND cs.collection_role != 'tag' AND cs.collection_role != 'feed'"
        ));
        if !include_want {
            qb.push(" AND cs.collection_role != 'want'");
        }
        if !include_system {
            qb.push(" AND cs.collection_role IN ('list', 'want')");
        }
        qb.push(" ORDER BY cs.collection_role ASC, LOWER(e.title) ASC");
        let rows: Vec<RawCollectionRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        if rows.is_empty() {
            tx.commit().await?;
            return Ok(Vec::new());
        }

        // Load global quality orderings ONCE across all collections instead of N times.
        let global_orderings = Self::load_orderings_for_scope_in_tx(tx.conn(), None).await?;
        let mut global_comp_indices_by_entry: HashMap<String, Vec<usize>> = HashMap::new();
        for (comp_idx, ord) in global_orderings.iter().enumerate() {
            let mut seen_in_comp = HashSet::new();
            for id in ord.iter().flat_map(|g| g.iter()) {
                if seen_in_comp.insert(id.as_str()) {
                    global_comp_indices_by_entry.entry(id.clone()).or_default().push(comp_idx);
                }
            }
        }

        // Load member counts via SQL `GROUP BY` aggregates instead of materializing tens of
        // thousands of entry IDs (e.g. 30k songs + 5k starred items) into Rust RAM.
        let global_compared_ids: Vec<String> =
            global_comp_indices_by_entry.keys().cloned().collect();
        let has_simple_consumed_rule = rows
            .iter()
            .any(|r| extract_simple_consumed_kind_rule(r.rule_json.as_deref()).is_some());
        let has_simple_all_kind_rule = rows.iter().any(|r| {
            default_list_status_filter(r.collection_role, r.rule_json.as_deref(), r.has_generator)
                == ListStatusFilter::Engaged
                && extract_simple_all_kind_rule(r.rule_json.as_deref()).is_some()
        });
        let consumed_counts_by_kind = if has_simple_consumed_rule {
            Self::count_consumed_entries_by_kind_in_tx(tx.conn()).await?
        } else {
            HashMap::new()
        };
        let engaged_counts_by_kind = if has_simple_all_kind_rule {
            Self::count_engaged_entries_by_kind_in_tx(tx.conn(), &global_compared_ids).await?
        } else {
            HashMap::new()
        };
        let mut manual_all_ids: Vec<&str> = Vec::new();
        let mut manual_engaged_ids: Vec<&str> = Vec::new();
        for r in &rows {
            if r.is_dynamic() {
                continue;
            }
            if default_list_status_filter(
                r.collection_role,
                r.rule_json.as_deref(),
                r.has_generator,
            ) == ListStatusFilter::Engaged
            {
                manual_engaged_ids.push(r.id.as_str());
            } else {
                manual_all_ids.push(r.id.as_str());
            }
        }
        let mut manual_counts = Self::count_manual_members_by_col_in_tx(
            tx.conn(),
            &manual_all_ids,
            ListStatusFilter::All,
            &[],
        )
        .await?;
        manual_counts.extend(
            Self::count_manual_members_by_col_in_tx(
                tx.conn(),
                &manual_engaged_ids,
                ListStatusFilter::Engaged,
                &global_compared_ids,
            )
            .await?,
        );

        // Load metadata + memberships ONLY for entries that actually appear in global comparisons
        // (typically dozens/hundreds, never 30k uncompared songs) so `comparison_count` is exact.
        let (compared_entry_meta, compared_statuses, compared_manual_cols) =
            Self::load_compared_entry_memberships_in_tx(tx.conn(), &global_compared_ids).await?;

        // Batch-load scoped comparisons for all Want collections in a single query.
        let want_ids: Vec<&str> = rows
            .iter()
            .filter(|r| r.collection_role == CollectionRole::Want)
            .map(|r| r.id.as_str())
            .collect();
        let mut want_orderings_by_col: HashMap<String, Vec<Vec<Vec<String>>>> = HashMap::new();
        let mut want_compared_ids: HashSet<String> = HashSet::new();
        let comp_rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            tx.conn(),
            &want_ids,
            "SELECT scope_collection_id, ordering_json
             FROM comparisons
             WHERE scope_collection_id IN (",
            ")",
        )
        .await?;
        for (cid, json_str) in comp_rows {
            if let Ok(ord) = serde_json::from_str::<Vec<Vec<String>>>(&json_str) {
                for id in ord.iter().flat_map(|g| g.iter()) {
                    want_compared_ids.insert(id.clone());
                }
                want_orderings_by_col.entry(cid).or_default().push(ord);
            }
        }
        let want_compared_vec: Vec<String> = want_compared_ids.into_iter().collect();
        let want_member_pairs =
            Self::load_active_membership_pairs_for_entries_in_tx(tx.conn(), &want_compared_vec)
                .await?;

        let mut out = Vec::with_capacity(rows.len());
        for raw in rows {
            let default_status = default_list_status_filter(
                raw.collection_role,
                raw.rule_json.as_deref(),
                raw.has_generator,
            );
            let member_count = if raw.is_dynamic() {
                if default_status == ListStatusFilter::Engaged
                    && let Some(simple_kind) =
                        extract_simple_all_kind_rule(raw.rule_json.as_deref())
                {
                    engaged_counts_by_kind.get(&simple_kind).copied().unwrap_or(0)
                } else if let Some(simple_kind) =
                    extract_simple_consumed_kind_rule(raw.rule_json.as_deref())
                {
                    consumed_counts_by_kind.get(&simple_kind).copied().unwrap_or(0)
                } else {
                    Self::count_dynamic_members_in_tx(
                        tx.conn(),
                        &raw,
                        default_status,
                        &global_compared_ids,
                    )
                    .await?
                }
            } else {
                manual_counts.get(&raw.id).copied().unwrap_or(0)
            };

            let comp_count = if member_count == 0 {
                0
            } else if raw.collection_role == CollectionRole::Want {
                want_orderings_by_col.get(&raw.id).map_or(0, |scoped| {
                    scoped
                        .iter()
                        .filter(|ord| {
                            ord.iter()
                                .flat_map(|g| g.iter())
                                .any(|id| want_member_pairs.contains(&(raw.id.clone(), id.clone())))
                        })
                        .count()
                })
            } else if raw.is_dynamic() {
                let mut matched_comps: HashSet<usize> = HashSet::new();
                if let Some(rule) = parse_dynamic_collection_rule(raw.rule_json.as_deref()) {
                    for (eid, (kind, creators, release_year)) in &compared_entry_meta {
                        let statuses = compared_statuses.get(eid).map_or(&[][..], Vec::as_slice);
                        if roche_core::domain::matches_dynamic_collection_rule(
                            &rule,
                            *kind,
                            creators,
                            *release_year,
                            statuses,
                        ) && let Some(indices) = global_comp_indices_by_entry.get(eid)
                        {
                            matched_comps.extend(indices.iter().copied());
                        }
                    }
                }
                matched_comps.len()
            } else {
                let mut matched_comps: HashSet<usize> = HashSet::new();
                if let Some(eids) = compared_manual_cols.get(&raw.id) {
                    for eid in eids {
                        if let Some(indices) = global_comp_indices_by_entry.get(eid) {
                            matched_comps.extend(indices.iter().copied());
                        }
                    }
                }
                matched_comps.len()
            };

            out.push(raw.into_summary(member_count, comp_count));
        }
        tx.commit().await?;
        Ok(out)
    }

    pub async fn create_manual_collection(
        &self,
        title: &str,
        slug: Option<&str>,
        role: CollectionRole,
        summary: Option<&str>,
        color: Option<&str>,
    ) -> CatalogResult<CollectionSummary> {
        let (clean_title, derived_slug, id) =
            derive_manual_collection_slug_and_id(title, slug, role)?;
        let clean_title = clean_title.as_str();
        let now = crate::util::clock::now_utc();
        let clean_summary = summary.map(str::trim).filter(|s| !s.is_empty());
        let validated_color = HexColor::parse_optional(color)
            .map_err(|e| CatalogError::InvalidInput(e.to_string()))?;
        let clean_color = validated_color.as_ref().map(HexColor::as_str);

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing = sqlx::query_scalar!(
            r#"SELECT collection_id as "collection_id!" FROM collection_specs WHERE slug = ?"#,
            &derived_slug,
        )
        .fetch_optional(tx.conn())
        .await?;
        if existing.is_some() {
            return Err(CatalogError::Conflict(format!(
                "Collection with slug '{derived_slug}' already exists"
            )));
        }
        entries_core::insert_entry_row_in_tx(
            &mut tx,
            &EntryInsertParams {
                summary: clean_summary,
                ..EntryInsertParams::minimal(&id, EntryKind::Collection, clean_title, now, now)
            },
        )
        .await?;

        sqlx::query!(
            "INSERT INTO collection_specs
             (collection_id, slug, collection_role, rule_json, color)
             VALUES (?, ?, ?, NULL, ?)",
            &id,
            &derived_slug,
            role as _,
            clean_color,
        )
        .execute(tx.conn())
        .await?;

        entries_core::upsert_entry_identifier_in_tx(tx.conn(), &id, "slug", &derived_slug).await?;

        SyncRepo::record_activity(
            tx.conn(),
            ActivityEntityType::Entry,
            &id,
            ActivityAction::Create,
            now,
        )
        .await?;

        tx.commit().await?;
        self.get_collection_summary(&id).await
    }

    pub async fn get_collection_summary(
        &self,
        slug_or_id: &str,
    ) -> CatalogResult<CollectionSummary> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let raw = Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, false).await?;
        let summary = Self::summarize_collection_row_in_tx(tx.conn(), raw).await?;
        tx.commit().await?;
        Ok(summary)
    }

    /// Resolves or deterministically creates the `Want` queue collection for `target`
    /// (e.g. `"movie"` / `"movies"` -> `"want:movies"`, or an existing `want` collection).
    pub async fn get_or_create_want_collection(
        &self,
        target: &str,
    ) -> CatalogResult<CollectionSummary> {
        let raw = self.ensure_want_collection_row(target).await?;
        let mut tx = crate::db::begin_read(self.pool).await?;
        let summary = Self::summarize_collection_row_in_tx(tx.conn(), raw).await?;
        tx.commit().await?;
        Ok(summary)
    }

    /// Read-only lookup of an existing `Want` queue collection for `target` without creating rows.
    pub(super) async fn lookup_want_collection_row_in_tx(
        conn: &mut SqliteConnection,
        target: &str,
    ) -> CatalogResult<Option<RawCollectionRow>> {
        let trimmed = target.trim();
        if let Ok(existing) = Self::lookup_collection_row_in_tx(&mut *conn, trimmed, true).await
            && existing.collection_role == CollectionRole::Want
        {
            return Ok(Some(existing));
        }

        let (want_slug, _) = derive_want_collection_slug_and_label(trimmed)?;
        match Self::lookup_collection_row_in_tx(&mut *conn, &want_slug, false).await {
            Ok(existing) => Ok(Some(existing)),
            Err(CatalogError::NotFound(_)) => Ok(None),
            Err(other) => Err(other),
        }
    }

    pub(super) async fn ensure_want_collection_row(
        &self,
        target: &str,
    ) -> CatalogResult<RawCollectionRow> {
        let trimmed = target.trim();
        if let Ok(existing) = self.lookup_collection_row(trimmed, true).await
            && existing.collection_role == CollectionRole::Want
        {
            return Ok(existing);
        }

        let (want_slug, _) = derive_want_collection_slug_and_label(trimmed)?;
        if let Ok(existing) = self.lookup_collection_row(&want_slug, false).await {
            return Ok(existing);
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let raw = Self::ensure_want_collection_in_tx(&mut tx, trimmed, now).await?;
        tx.commit().await?;
        Ok(raw)
    }

    pub(super) async fn ensure_want_collection_in_tx(
        tx: &mut WriteTx<'_>,
        target: &str,
        now: DateTime<Utc>,
    ) -> CatalogResult<RawCollectionRow> {
        let trimmed = target.trim();
        if let Ok(existing) = Self::lookup_collection_row_in_tx(tx.conn(), trimmed, true).await
            && existing.collection_role == CollectionRole::Want
        {
            return Ok(existing);
        }

        let (want_slug, pretty_label) = derive_want_collection_slug_and_label(trimmed)?;
        if let Ok(existing) = Self::lookup_collection_row_in_tx(tx.conn(), &want_slug, false).await
        {
            return Ok(existing);
        }

        let id = deterministic_system_collection_id(&want_slug);
        let inserted = entries_core::insert_entry_row_or_ignore_in_tx(
            tx,
            &EntryInsertParams::minimal(&id, EntryKind::Collection, &pretty_label, now, now),
        )
        .await?;
        sqlx::query!(
            "INSERT OR IGNORE INTO collection_specs
             (collection_id, slug, collection_role, rule_json)
             VALUES (?, ?, 'want', NULL)",
            &id,
            &want_slug,
        )
        .execute(tx.conn())
        .await?;
        entries_core::upsert_entry_identifier_in_tx(tx.conn(), &id, "slug", &want_slug).await?;
        if inserted {
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::Entry,
                &id,
                ActivityAction::Create,
                now,
            )
            .await?;
        }

        Self::lookup_collection_row_in_tx(tx.conn(), &id, false).await
    }

    pub async fn ensure_want_collection_id_in_tx(
        tx: &mut WriteTx<'_>,
        target: &str,
        now: DateTime<Utc>,
    ) -> CatalogResult<String> {
        Ok(Self::ensure_want_collection_in_tx(tx, target, now).await?.id)
    }

    pub(super) async fn attach_collection_member_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        member_id: &str,
        position: Option<f64>,
        now: DateTime<Utc>,
        touch_parent_entry: bool,
    ) -> CatalogResult<()> {
        let _ = Self::attach_collection_member_with_added_at_in_tx(
            tx,
            col_id,
            member_id,
            position,
            None,
            now,
            touch_parent_entry,
        )
        .await?;
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) async fn attach_collection_member_with_added_at_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        member_id: &str,
        position: Option<f64>,
        explicit_added_at: Option<DateTime<Utc>>,
        now: DateTime<Utc>,
        touch_parent_entry: bool,
    ) -> CatalogResult<bool> {
        if col_id == member_id {
            return Err(CatalogError::InvalidInput(
                "A collection cannot contain itself".to_owned(),
            ));
        }
        let position = match position {
            Some(p) if !p.is_finite() => {
                return Err(CatalogError::InvalidInput(
                    "Collection member position must be a finite number".to_owned(),
                ));
            }
            Some(0.0) => Some(0.0),
            other => other,
        };

        let existing: Option<(Option<f64>, DateTime<Utc>)> = sqlx::query_as(
            "SELECT position, added_at
             FROM collection_entries
             WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(col_id)
        .bind(member_id)
        .fetch_optional(tx.conn())
        .await?;

        let nat_key = collection_entry_natural_key(col_id, member_id);

        if let Some((existing_pos, existing_added_at)) = existing {
            let next_pos = position.or(existing_pos);
            let next_added_at = explicit_added_at.unwrap_or(existing_added_at);
            let pos_changed = match (existing_pos, next_pos) {
                (Some(a), Some(b)) => a.to_bits() != b.to_bits(),
                (None, None) => false,
                _ => true,
            };
            let added_changed = next_added_at != existing_added_at;
            if !pos_changed && !added_changed {
                return Ok(false);
            }
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key)
                .await?;
            let ce_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE collection_entries
                 SET position = ?, added_at = ?, hlc = ?
                 WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(next_pos)
            .bind(next_added_at)
            .bind(&ce_hlc)
            .bind(col_id)
            .bind(member_id)
            .execute(tx.conn())
            .await?;
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::CollectionEntry,
                &nat_key,
                ActivityAction::Update,
                now,
            )
            .await?;
        } else {
            if Self::would_introduce_collection_cycle_in_tx(tx.conn(), col_id, member_id).await? {
                return Err(CatalogError::InvalidInput(
                    "Adding entry to collection would create a cycle".to_owned(),
                ));
            }
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key)
                .await?;
            let ce_hlc = tx.next_hlc().await?;
            let insert_added_at = explicit_added_at.unwrap_or(now);
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
                 VALUES (?, ?, ?, ?, ?)",
            )
            .bind(col_id)
            .bind(member_id)
            .bind(position)
            .bind(insert_added_at)
            .bind(&ce_hlc)
            .execute(tx.conn())
            .await?;
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::CollectionEntry,
                &nat_key,
                ActivityAction::Create,
                now,
            )
            .await?;
        }

        if touch_parent_entry {
            Self::touch_collection_parent_in_tx(tx.conn(), col_id, now).await?;
        }
        Ok(true)
    }

    async fn touch_collection_parent_in_tx(
        conn: &mut SqliteConnection,
        col_id: &str,
        now: DateTime<Utc>,
    ) -> CatalogResult<()> {
        sqlx::query("UPDATE entries SET updated_at = ? WHERE id = ?")
            .bind(now)
            .bind(col_id)
            .execute(&mut *conn)
            .await?;
        SyncRepo::record_activity(
            &mut *conn,
            ActivityEntityType::Entry,
            col_id,
            ActivityAction::Update,
            now,
        )
        .await?;
        Ok(())
    }

    pub(super) async fn remove_collection_member_by_id_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        target_entry_id: &str,
        now: DateTime<Utc>,
        touch_parent_entry: bool,
    ) -> CatalogResult<bool> {
        Self::remove_collection_member_inner_in_tx(
            tx,
            col_id,
            target_entry_id,
            now,
            touch_parent_entry,
            true,
        )
        .await
    }

    pub(super) async fn remove_collection_member_defer_generator_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        target_entry_id: &str,
        now: DateTime<Utc>,
    ) -> CatalogResult<bool> {
        Self::remove_collection_member_inner_in_tx(tx, col_id, target_entry_id, now, false, false)
            .await
    }

    async fn remove_collection_member_inner_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        target_entry_id: &str,
        now: DateTime<Utc>,
        touch_parent_entry: bool,
        advance_generator: bool,
    ) -> CatalogResult<bool> {
        let res =
            sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
                .bind(col_id)
                .bind(target_entry_id)
                .execute(tx.conn())
                .await?;
        let removed = res.rows_affected() > 0;
        if removed {
            if advance_generator {
                Self::advance_generator_if_drawing_in_tx(tx, col_id, target_entry_id, now).await?;
            }
            let nat_key = collection_entry_natural_key(col_id, target_entry_id);
            SyncRepo::record_tombstone(tx, ActivityEntityType::CollectionEntry, &nat_key, now)
                .await?;
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::CollectionEntry,
                &nat_key,
                ActivityAction::Delete,
                now,
            )
            .await?;
            if touch_parent_entry {
                sqlx::query("UPDATE entries SET updated_at = ? WHERE id = ?")
                    .bind(now)
                    .bind(col_id)
                    .execute(tx.conn())
                    .await?;
                SyncRepo::record_activity(
                    tx.conn(),
                    ActivityEntityType::Entry,
                    col_id,
                    ActivityAction::Update,
                    now,
                )
                .await?;
            }
        }
        Ok(removed)
    }

    /// Resolves a collection by slug or ID, verifies it is manually mutable, and attaches
    /// `entry_id` inside an existing write transaction.
    pub(crate) async fn add_entry_to_manual_collection_in_tx(
        tx: &mut WriteTx<'_>,
        slug_or_id: &str,
        entry_id: &str,
        position: Option<f64>,
        now: DateTime<Utc>,
    ) -> CatalogResult<()> {
        let trimmed = slug_or_id.trim();
        let col = if trimmed.len() > 5 && trimmed.as_bytes()[..5].eq_ignore_ascii_case(b"want:") {
            Self::ensure_want_collection_in_tx(tx, trimmed, now).await?
        } else {
            Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, false).await?
        };
        if let Some(reason) = col.immutable_reason() {
            return Err(CatalogError::ImmutableCollection { title: col.title, reason });
        }
        Self::attach_collection_member_in_tx(tx, &col.id, entry_id, position, now, true).await
    }

    /// Manually adds an entry to a collection, strictly rejecting `feed` and `dynamic` collections
    /// as well as self-containment and ancestor cycles.
    pub async fn add_collection_entry(
        &self,
        slug_or_id: &str,
        entry_id: &str,
        position: Option<f64>,
    ) -> CatalogResult<()> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let target_entry_id = Self::follow_merged_id_in_tx(tx.conn(), entry_id)
            .await?
            .ok_or_else(|| CatalogError::NotFound(format!("Entry '{entry_id}'")))?;
        Self::add_entry_to_manual_collection_in_tx(
            &mut tx,
            slug_or_id,
            &target_entry_id,
            position,
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(())
    }

    /// Manually removes an entry from a collection, strictly rejecting `feed` and `dynamic` collections.
    pub async fn remove_collection_entry(
        &self,
        slug_or_id: &str,
        entry_id: &str,
    ) -> CatalogResult<bool> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let col = Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, false).await?;
        if let Some(reason) = col.immutable_reason() {
            return Err(CatalogError::ImmutableCollection { title: col.title, reason });
        }
        let target_entry_id = Self::follow_merged_id_in_tx(tx.conn(), entry_id)
            .await?
            .unwrap_or_else(|| entry_id.trim().to_owned());
        let removed = Self::remove_collection_member_by_id_in_tx(
            &mut tx,
            &col.id,
            &target_entry_id,
            now,
            true,
        )
        .await?;
        tx.commit().await?;
        Ok(removed)
    }

    #[cfg(test)]
    pub async fn want_entry(
        &self,
        input: &UpsertEntryInput,
        target_queue: Option<&str>,
    ) -> CatalogResult<(CollectionSummary, CatalogEntry)> {
        self.want_resolved_or_upsert(input, None, target_queue, false).await
    }

    /// Atomically resolves (when `try_resolve_existing` is `true`) or upserts an entry,
    /// ensures the target `Want` queue exists, and attaches the entry to that queue in a
    /// single SQLite write transaction.
    pub async fn want_resolved_or_upsert(
        &self,
        input: &UpsertEntryInput,
        notes: Option<&str>,
        target_queue: Option<&str>,
        try_resolve_existing: bool,
    ) -> CatalogResult<(CollectionSummary, CatalogEntry)> {
        let clean_notes = notes.map(str::trim).filter(|s| !s.is_empty());
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let resolved_existing = if try_resolve_existing {
            Self::resolve_entry_raw_in_tx(tx.conn(), &input.title, input.kind, None).await.ok()
        } else {
            None
        };

        let (upsert_input, kind, title) = if let Some(existing) = resolved_existing {
            let metadata =
                clean_notes.map(|note_text| with_want_notes(input.metadata.clone(), note_text));
            let resolved_kind = existing.kind;
            let resolved_title = existing.title;
            let resolved_in = UpsertEntryInput {
                id: Some(existing.id),
                kind: Some(resolved_kind),
                title: resolved_title.clone(),
                metadata,
                ..UpsertEntryInput::default()
            };
            (resolved_in, resolved_kind, resolved_title)
        } else {
            let kind = input
                .kind
                .ok_or_else(|| CatalogError::InvalidInput("Entry kind is required".to_owned()))?;
            let title = input.title.trim();
            if title.is_empty() {
                return Err(CatalogError::InvalidInput("Entry title cannot be empty".to_owned()));
            }
            let mut enriched = input.clone();
            if let Some(note_text) = clean_notes {
                enriched.metadata = Some(with_want_notes(enriched.metadata.take(), note_text));
            }
            (enriched, kind, title.to_owned())
        };

        let entry_id = Self::upsert_entry_in_tx(&mut tx, &upsert_input, kind, &title, now).await?;
        let persisted_kind: EntryKind = sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
            .bind(&entry_id)
            .fetch_one(tx.conn())
            .await?;
        let queue_key = match target_queue.map(str::trim).filter(|s| !s.is_empty()) {
            Some(explicit) => explicit.to_owned(),
            None => persisted_kind
                .default_want_slug()
                .ok_or_else(|| {
                    CatalogError::InvalidInput(format!(
                        "Specify a target want queue for kind '{}'",
                        persisted_kind.as_str()
                    ))
                })?
                .to_owned(),
        };
        let queue = Self::ensure_want_collection_in_tx(&mut tx, &queue_key, now).await?;
        Self::attach_collection_member_in_tx(&mut tx, &queue.id, &entry_id, None, now, true)
            .await?;
        tx.commit().await?;

        let refreshed_queue = self.get_collection_summary(&queue.id).await?;
        let entry = self
            .get_entry(&entry_id)
            .await?
            .ok_or_else(|| CatalogError::NotFound(format!("Entry '{entry_id}'")))?;
        Ok((refreshed_queue, entry))
    }

    pub async fn unwant_entry(
        &self,
        target_queue: &str,
        query_or_id: &str,
    ) -> CatalogResult<CatalogEntry> {
        let queue = self.ensure_want_collection_row(target_queue).await?;
        let entry = self.resolve_entry(query_or_id, None, Some(&queue.id)).await?;
        self.remove_collection_entry(&queue.id, &entry.id).await?;
        Ok(entry)
    }

    pub(crate) async fn would_introduce_collection_cycle_in_tx(
        conn: &mut SqliteConnection,
        parent_col_id: &str,
        child_entry_id: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        const MAX_ANCESTOR_DEPTH: i64 = 128;
        if parent_col_id == child_entry_id {
            return Ok(true);
        }
        let blocked: i64 = sqlx::query_scalar(
            "WITH RECURSIVE ancestors(id, depth) AS (
                 SELECT ?, 0
                 UNION
                 SELECT ce.collection_id, a.depth + 1
                 FROM collection_entries ce
                 JOIN ancestors a ON ce.entry_id = a.id
                 WHERE a.depth < ?
             )
             SELECT EXISTS(
                 SELECT 1 FROM ancestors WHERE id = ? OR depth >= ?
             )",
        )
        .bind(parent_col_id)
        .bind(MAX_ANCESTOR_DEPTH)
        .bind(child_entry_id)
        .bind(MAX_ANCESTOR_DEPTH)
        .fetch_one(&mut *conn)
        .await?;
        Ok(blocked != 0)
    }

    pub(super) async fn lookup_collection_row(
        &self,
        slug_or_id: &str,
        allow_kind_alias: bool,
    ) -> CatalogResult<RawCollectionRow> {
        let mut conn = self.pool.acquire().await?;
        Self::lookup_collection_row_in_tx(&mut conn, slug_or_id, allow_kind_alias).await
    }

    pub(super) async fn lookup_collection_row_in_tx(
        conn: &mut SqliteConnection,
        slug_or_id: &str,
        allow_kind_alias: bool,
    ) -> CatalogResult<RawCollectionRow> {
        let q = slug_or_id.trim();
        let norm_slug = q.to_ascii_lowercase().replace('-', "_");
        // Fast exact probe on indexed `collection_id` PK and unique `slug` index before falling
        // back to case-insensitive title/slug scans across all `collection_specs` (feeds & tags).
        if let Some(row) = sqlx::query_as::<_, RawCollectionRow>(concat!(
            "SELECT ",
            raw_collection_columns!(),
            " FROM collection_specs cs
             CROSS JOIN entries e ON e.id = cs.collection_id
             WHERE e.merged_into_id IS NULL
               AND (cs.collection_id = ? OR cs.slug = ? OR cs.slug = ?)
             LIMIT 1"
        ))
        .bind(q)
        .bind(q)
        .bind(&norm_slug)
        .fetch_optional(&mut *conn)
        .await?
        {
            return Ok(row);
        }

        if let Some(row) = sqlx::query_as::<_, RawCollectionRow>(concat!(
            "SELECT ",
            raw_collection_columns!(),
            " FROM collection_specs cs
             CROSS JOIN entries e ON e.id = cs.collection_id
             WHERE e.merged_into_id IS NULL
               AND (LOWER(cs.slug) = LOWER(?) OR LOWER(cs.slug) = ? OR LOWER(e.title) = LOWER(?))
             LIMIT 1"
        ))
        .bind(q)
        .bind(&norm_slug)
        .bind(q)
        .fetch_optional(&mut *conn)
        .await?
        {
            return Ok(row);
        }

        if allow_kind_alias
            && let Ok(kind) = EntryKind::parse_flexible(q)
            && let Some(default_slug) = kind.default_list_slug()
            && let Some(row) = sqlx::query_as::<_, RawCollectionRow>(concat!(
                "SELECT ",
                raw_collection_columns!(),
                " FROM collection_specs cs
                 CROSS JOIN entries e ON e.id = cs.collection_id
                 WHERE e.merged_into_id IS NULL AND cs.slug = ?
                 LIMIT 1"
            ))
            .bind(default_slug)
            .fetch_optional(&mut *conn)
            .await?
        {
            return Ok(row);
        }

        Err(CatalogError::NotFound(format!("Collection '{q}'")))
    }

    pub(super) async fn summarize_collection_row_in_tx(
        conn: &mut SqliteConnection,
        raw: RawCollectionRow,
    ) -> CatalogResult<CollectionSummary> {
        let member_ids = Self::resolve_rankable_member_ids_in_tx(&mut *conn, &raw).await?;
        let member_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();
        let is_priority = raw.collection_role == CollectionRole::Want;
        let comp_count = if member_set.is_empty() {
            0
        } else {
            let orderings = Self::load_orderings_for_scope_in_tx(
                &mut *conn,
                if is_priority { Some(raw.id.as_str()) } else { None },
            )
            .await?;
            orderings
                .iter()
                .filter(|ord| {
                    ord.iter().flat_map(|g| g.iter()).any(|id| member_set.contains(id.as_str()))
                })
                .count()
        };

        Ok(raw.into_summary(member_ids.len(), comp_count))
    }

    pub(super) async fn load_global_compared_entry_ids_in_tx(
        conn: &mut SqliteConnection,
    ) -> CatalogResult<Vec<String>> {
        let rows: Vec<String> = sqlx::query_scalar(
            "SELECT ordering_json FROM comparisons WHERE scope_collection_id IS NULL",
        )
        .fetch_all(&mut *conn)
        .await?;
        let mut seen: HashSet<String> = HashSet::new();
        let mut out = Vec::new();
        for json in rows {
            if let Ok(ord) = serde_json::from_str::<Vec<Vec<String>>>(&json) {
                for id in ord.into_iter().flat_map(IntoIterator::into_iter) {
                    if seen.insert(id.clone()) {
                        out.push(id);
                    }
                }
            }
        }
        Ok(out)
    }

    pub(super) async fn resolve_rankable_member_ids_in_tx(
        conn: &mut SqliteConnection,
        col: &RawCollectionRow,
    ) -> CatalogResult<Vec<String>> {
        let default_status = default_list_status_filter(
            col.collection_role,
            col.rule_json.as_deref(),
            col.has_generator,
        );
        let compared_ids = if default_status == ListStatusFilter::Engaged {
            Self::load_global_compared_entry_ids_in_tx(&mut *conn).await?
        } else {
            Vec::new()
        };
        if col.is_dynamic() {
            let Some(rule) = parse_dynamic_collection_rule(col.rule_json.as_deref()) else {
                return Ok(Vec::new());
            };
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT e.id
                 FROM entries e
                 WHERE e.merged_into_id IS NULL",
            );
            append_dynamic_rule_sql_filters(&mut qb, &rule);
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            qb.push(" ORDER BY LOWER(e.title) ASC, e.id ASC");
            Ok(qb.build_query_scalar().fetch_all(&mut *conn).await?)
        } else {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT e.id
                 FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE ce.collection_id = ",
            );
            qb.push_bind(&col.id).push(" AND e.merged_into_id IS NULL");
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            qb.push(" ORDER BY ce.position ASC NULLS LAST, ce.added_at DESC, e.id ASC");
            Ok(qb.build_query_scalar().fetch_all(&mut *conn).await?)
        }
    }

    pub(super) async fn resolve_rankable_members_in_tx(
        conn: &mut SqliteConnection,
        col: &RawCollectionRow,
    ) -> CatalogResult<Vec<CatalogEntry>> {
        let default_status = default_list_status_filter(
            col.collection_role,
            col.rule_json.as_deref(),
            col.has_generator,
        );
        let compared_ids = if default_status == ListStatusFilter::Engaged {
            Self::load_global_compared_entry_ids_in_tx(&mut *conn).await?
        } else {
            Vec::new()
        };
        let raw_rows: Vec<RawEntryRow> = if col.is_dynamic() {
            let Some(rule) = parse_dynamic_collection_rule(col.rule_json.as_deref()) else {
                return Ok(Vec::new());
            };
            let mut qb = QueryBuilder::<Sqlite>::new(concat!(
                "SELECT ",
                raw_entry_columns!(e),
                " FROM entries e WHERE e.merged_into_id IS NULL"
            ));
            append_dynamic_rule_sql_filters(&mut qb, &rule);
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            qb.push(" ORDER BY LOWER(e.title) ASC, e.id ASC");
            qb.build_query_as().fetch_all(&mut *conn).await?
        } else {
            let mut qb = QueryBuilder::<Sqlite>::new(concat!(
                "SELECT ",
                raw_entry_columns!(e),
                " FROM collection_entries ce
                  JOIN entries e ON e.id = ce.entry_id
                  WHERE ce.collection_id = "
            ));
            qb.push_bind(&col.id).push(" AND e.merged_into_id IS NULL");
            append_list_status_filter_sql(&mut qb, default_status, &compared_ids);
            qb.push(" ORDER BY ce.position ASC NULLS LAST, ce.added_at DESC, e.id ASC");
            qb.build_query_as().fetch_all(&mut *conn).await?
        };

        Self::hydrate_entries_in_tx(&mut *conn, raw_rows).await
    }

    /// Loads up to `per_collection_limit` `(title, thumbnail_url)` previews for each
    /// non-empty collection in `collections`, honoring generator consumption filters and
    /// dynamic collection rules.
    pub async fn load_collection_preview_thumbnails(
        &self,
        collections: &[CollectionSummary],
        per_collection_limit: usize,
    ) -> CatalogResult<HashMap<String, Vec<(String, String)>>> {
        let mut out: HashMap<String, Vec<(String, String)>> = HashMap::new();
        if per_collection_limit == 0 {
            return Ok(out);
        }
        let mut tx = crate::db::begin_read(self.pool).await?;
        let limit_i64 = i64::try_from(per_collection_limit).unwrap_or(5);
        for col in collections {
            if col.member_count == 0 {
                continue;
            }
            let rows: Vec<(String, String)> = if col.is_dynamic() {
                let Some(rule) = parse_dynamic_collection_rule(col.rule_json.as_deref()) else {
                    continue;
                };
                Self::load_dynamic_preview_thumbnails_in_tx(tx.conn(), &rule, limit_i64).await?
            } else {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT e.title, e.thumbnail_url
                     FROM collection_entries ce
                     JOIN entries e ON e.id = ce.entry_id
                     WHERE ce.collection_id = ",
                );
                qb.push_bind(&col.id).push(
                    " AND e.merged_into_id IS NULL
                      AND e.thumbnail_url IS NOT NULL
                      AND TRIM(e.thumbnail_url) != ''",
                );
                if col.has_generator {
                    qb.push(" AND ").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL).push(
                        " ORDER BY COALESCE((
                                SELECT MAX(cl.ts) FROM consumption_log cl
                                WHERE cl.entry_id = e.id AND cl.status IN ('consumed', 'started')
                              ), e.updated_at) DESC, e.title ASC LIMIT ",
                    );
                } else {
                    qb.push(
                        " ORDER BY ce.position ASC NULLS LAST, ce.added_at DESC, e.id ASC LIMIT ",
                    );
                }
                qb.push_bind(limit_i64);
                qb.build_query_as().fetch_all(tx.conn()).await?
            };
            if !rows.is_empty() {
                out.insert(col.id.clone(), rows);
            }
        }
        tx.commit().await?;
        Ok(out)
    }

    async fn load_dynamic_preview_thumbnails_in_tx(
        conn: &mut SqliteConnection,
        rule: &DynamicCollectionRule,
        limit_i64: i64,
    ) -> CatalogResult<Vec<(String, String)>> {
        // Fast indexed path for standard dynamic kind collections using
        // `idx_entries_kind_thumb_updated` so 30k songs stop after 5 rows instead of scanning
        // all `consumption_log` timestamps.
        if rule.kind.is_some()
            && rule.kinds.is_empty()
            && rule.release_year.is_none()
            && rule.status.is_none()
            && rule.creator.as_deref().map(str::trim).is_none_or(str::is_empty)
        {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT e.title, e.thumbnail_url
                 FROM entries e
                 WHERE e.merged_into_id IS NULL
                   AND e.kind != 'collection'
                   AND e.thumbnail_url IS NOT NULL
                   AND TRIM(e.thumbnail_url) != ''",
            );
            append_dynamic_rule_sql_filters(&mut qb, rule);
            if rule.consumed.is_none() && rule.status.is_none() {
                qb.push(" AND ").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL);
            }
            qb.push(" ORDER BY e.updated_at DESC, e.id ASC LIMIT ").push_bind(limit_i64);
            return Ok(qb.build_query_as().fetch_all(&mut *conn).await?);
        }

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.title, e.thumbnail_url
             FROM entries e
             WHERE e.merged_into_id IS NULL
               AND e.kind != 'collection'
               AND e.thumbnail_url IS NOT NULL
               AND TRIM(e.thumbnail_url) != ''",
        );
        append_dynamic_rule_sql_filters(&mut qb, rule);
        qb.push(
            " ORDER BY COALESCE(
                (SELECT MAX(cl.ts) FROM consumption_log cl WHERE cl.entry_id = e.id),
                e.updated_at
              ) DESC, e.title ASC LIMIT ",
        )
        .push_bind(limit_i64);
        Ok(qb.build_query_as().fetch_all(&mut *conn).await?)
    }

    /// Returns the most common non-collection [`EntryKind`] in `slug_or_id` via SQL `GROUP BY`
    /// without hydrating the collection.
    pub async fn infer_dominant_kind_in_collection(
        &self,
        slug_or_id: &str,
    ) -> CatalogResult<Option<EntryKind>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let Ok(raw_col) = Self::lookup_collection_row_in_tx(tx.conn(), slug_or_id, true).await
        else {
            return Ok(None);
        };
        if raw_col.is_dynamic()
            && let Some(rule) = parse_dynamic_collection_rule(raw_col.rule_json.as_deref())
            && let Some(k) = rule.kind.or_else(|| rule.kinds.first().copied())
        {
            tx.commit().await?;
            return Ok(Some(k));
        }
        let kind: Option<EntryKind> = sqlx::query_scalar(
            "SELECT e.kind
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             WHERE ce.collection_id = ?
               AND e.merged_into_id IS NULL
               AND e.kind != 'collection'
             GROUP BY e.kind
             ORDER BY COUNT(*) DESC, e.kind ASC
             LIMIT 1",
        )
        .bind(&raw_col.id)
        .fetch_optional(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(kind)
    }

    pub(super) async fn count_consumed_entries_by_kind_in_tx(
        conn: &mut SqliteConnection,
    ) -> CatalogResult<HashMap<EntryKind, usize>> {
        let rows: Vec<(EntryKind, i64)> = sqlx::query_as(
            "SELECT e.kind, COUNT(*)
             FROM entries e
             WHERE e.merged_into_id IS NULL
               AND EXISTS (
                   SELECT 1 FROM consumption_log cl
                   WHERE cl.entry_id = e.id AND cl.status = 'consumed'
               )
             GROUP BY e.kind",
        )
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows.into_iter().map(|(k, c)| (k, usize::try_from(c).unwrap_or(0))).collect())
    }

    pub(super) async fn count_engaged_entries_by_kind_in_tx(
        conn: &mut SqliteConnection,
        compared_ids: &[String],
    ) -> CatalogResult<HashMap<EntryKind, usize>> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.kind, COUNT(*)
             FROM entries e
             WHERE e.merged_into_id IS NULL",
        );
        append_list_status_filter_sql(&mut qb, ListStatusFilter::Engaged, compared_ids);
        qb.push(" GROUP BY e.kind");
        let rows: Vec<(EntryKind, i64)> = qb.build_query_as().fetch_all(&mut *conn).await?;
        Ok(rows.into_iter().map(|(k, c)| (k, usize::try_from(c).unwrap_or(0))).collect())
    }

    pub(super) async fn count_manual_members_by_col_in_tx(
        conn: &mut SqliteConnection,
        col_ids: &[&str],
        status: ListStatusFilter,
        compared_ids: &[String],
    ) -> CatalogResult<HashMap<String, usize>> {
        if col_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut out: HashMap<String, usize> = HashMap::new();
        for chunk in col_ids.chunks(crate::db::query_util::SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT ce.collection_id, COUNT(*)
                 FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE e.merged_into_id IS NULL AND ce.collection_id IN (",
            );
            let mut sep = qb.separated(", ");
            for &cid in chunk {
                sep.push_bind(cid);
            }
            sep.push_unseparated(")");
            append_list_status_filter_sql(&mut qb, status, compared_ids);
            qb.push(" GROUP BY ce.collection_id");
            let rows: Vec<(String, i64)> = qb.build_query_as().fetch_all(&mut *conn).await?;
            for (cid, cnt) in rows {
                out.insert(cid, usize::try_from(cnt).unwrap_or(0));
            }
        }
        Ok(out)
    }

    pub(super) async fn count_dynamic_members_in_tx(
        conn: &mut SqliteConnection,
        raw: &RawCollectionRow,
        status: ListStatusFilter,
        compared_ids: &[String],
    ) -> CatalogResult<usize> {
        let Some(rule) = parse_dynamic_collection_rule(raw.rule_json.as_deref()) else {
            return Ok(0);
        };
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT COUNT(*) FROM entries e WHERE e.merged_into_id IS NULL",
        );
        append_dynamic_rule_sql_filters(&mut qb, &rule);
        append_list_status_filter_sql(&mut qb, status, compared_ids);
        let cnt: i64 = qb.build_query_scalar().fetch_one(&mut *conn).await?;
        Ok(usize::try_from(cnt).unwrap_or(0))
    }

    #[allow(clippy::type_complexity)]
    async fn load_compared_entry_memberships_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> CatalogResult<(
        HashMap<String, (EntryKind, Vec<String>, Option<i32>)>,
        HashMap<String, Vec<crate::domain::ConsumptionStatus>>,
        HashMap<String, Vec<String>>,
    )> {
        let mut meta = HashMap::new();
        let mut statuses: HashMap<String, Vec<crate::domain::ConsumptionStatus>> = HashMap::new();
        let mut by_col: HashMap<String, Vec<String>> = HashMap::new();
        if entry_ids.is_empty() {
            return Ok((meta, statuses, by_col));
        }
        let rows: Vec<(String, EntryKind, String, Option<i32>)> =
            crate::db::query_util::fetch_chunked_by_ids(
                &mut *conn,
                entry_ids,
                "SELECT id, kind, creators_json, release_year
                 FROM entries
                 WHERE merged_into_id IS NULL AND id IN (",
                ")",
            )
            .await?;
        let mut active_ids = Vec::with_capacity(rows.len());
        for (id, kind, creators_json, release_year) in rows {
            let creators: Vec<String> = serde_json::from_str(&creators_json).unwrap_or_default();
            active_ids.push(id.clone());
            meta.insert(id, (kind, creators, release_year));
        }
        if active_ids.is_empty() {
            return Ok((meta, statuses, by_col));
        }

        let st_rows: Vec<(String, crate::domain::ConsumptionStatus)> =
            crate::db::query_util::fetch_chunked_by_ids(
                &mut *conn,
                &active_ids,
                "SELECT DISTINCT entry_id, status FROM consumption_log WHERE entry_id IN (",
                ")",
            )
            .await?;
        for (eid, st) in st_rows {
            statuses.entry(eid).or_default().push(st);
        }

        let mem_rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            &mut *conn,
            &active_ids,
            "SELECT collection_id, entry_id FROM collection_entries WHERE entry_id IN (",
            ")",
        )
        .await?;
        for (cid, eid) in mem_rows {
            by_col.entry(cid).or_default().push(eid);
        }
        Ok((meta, statuses, by_col))
    }

    async fn load_active_membership_pairs_for_entries_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> CatalogResult<HashSet<(String, String)>> {
        let rows: Vec<(String, String)> = crate::db::query_util::fetch_chunked_by_ids(
            &mut *conn,
            entry_ids,
            "SELECT ce.collection_id, ce.entry_id
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             WHERE e.merged_into_id IS NULL AND ce.entry_id IN (",
            ")",
        )
        .await?;
        Ok(rows.into_iter().collect())
    }
}

fn extract_simple_all_kind_rule(rule_json: Option<&str>) -> Option<EntryKind> {
    let rule = parse_dynamic_collection_rule(rule_json)?;
    if rule.consumed.is_none()
        && rule.kinds.is_empty()
        && rule.status.is_none()
        && rule.release_year.is_none()
        && rule.creator.as_deref().map(str::trim).is_none_or(str::is_empty)
    {
        rule.kind
    } else {
        None
    }
}

fn extract_simple_consumed_kind_rule(rule_json: Option<&str>) -> Option<EntryKind> {
    let rule = parse_dynamic_collection_rule(rule_json)?;
    if rule.consumed == Some(true)
        && rule.kinds.is_empty()
        && rule.status.is_none()
        && rule.release_year.is_none()
        && rule.creator.as_deref().map(str::trim).is_none_or(str::is_empty)
    {
        rule.kind
    } else {
        None
    }
}

pub(super) fn push_entry_id_in_list(qb: &mut QueryBuilder<Sqlite>, ids: &[String]) {
    if ids.len() <= 450 {
        qb.push("e.id IN (");
        let mut sep = qb.separated(", ");
        for id in ids {
            sep.push_bind(id.clone());
        }
        sep.push_unseparated(")");
    } else {
        let refs: Vec<&str> = ids.iter().map(String::as_str).collect();
        let json_array = serde_json::to_string(&refs).unwrap_or_else(|_| "[]".to_owned());
        qb.push("e.id IN (SELECT value FROM json_each(").push_bind(json_array).push("))");
    }
}

pub(super) fn append_list_status_filter_sql(
    qb: &mut QueryBuilder<Sqlite>,
    status: ListStatusFilter,
    engaged_compared_ids: &[String],
) {
    match status {
        ListStatusFilter::All => {}
        ListStatusFilter::Consumed => {
            qb.push(" AND ").push(crate::db::entries_core::IS_CONSUMED_ENTRY_SQL);
        }
        ListStatusFilter::Started => {
            qb.push(" AND ").push(crate::db::entries_core::IS_STARTED_ONLY_ENTRY_SQL);
        }
        ListStatusFilter::Engaged => {
            if engaged_compared_ids.is_empty() {
                qb.push(" AND ").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL);
            } else {
                qb.push(" AND (").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL).push(" OR ");
                push_entry_id_in_list(qb, engaged_compared_ids);
                qb.push(")");
            }
        }
    }
}

pub(super) fn append_unengaged_filter_sql(
    qb: &mut QueryBuilder<Sqlite>,
    engaged_compared_ids: &[String],
) {
    qb.push(" AND NOT ").push(crate::db::entries_core::IS_ENGAGED_ENTRY_SQL);
    if !engaged_compared_ids.is_empty() {
        qb.push(" AND NOT ");
        push_entry_id_in_list(qb, engaged_compared_ids);
    }
}

fn with_want_notes(base: Option<serde_json::Value>, note_text: &str) -> serde_json::Value {
    let mut meta = base.unwrap_or_else(|| serde_json::json!({}));
    if let Some(obj) = meta.as_object_mut() {
        obj.insert("want_notes".to_owned(), serde_json::Value::String(note_text.to_owned()));
    }
    meta
}

fn derive_want_collection_slug_and_label(trimmed: &str) -> CatalogResult<(String, String)> {
    if let Ok(kind) = EntryKind::parse_flexible(trimmed) {
        let slug = kind
            .default_want_slug()
            .ok_or_else(|| {
                CatalogError::InvalidInput(format!(
                    "Kind '{}' does not have a default want queue",
                    kind.as_str()
                ))
            })?
            .to_owned();
        let label = if slug == roche_core::identity::WANT_TO_READ_SLUG {
            roche_core::identity::WANT_TO_READ_TITLE.to_owned()
        } else {
            format!("Want: {}", kind.display_label())
        };
        Ok((slug, label))
    } else {
        let base_slug =
            trimmed.strip_prefix("want:").unwrap_or(trimmed).to_ascii_lowercase().replace('-', "_");
        if is_want_to_read_base_slug(&base_slug) {
            Ok((
                roche_core::identity::WANT_TO_READ_SLUG.to_owned(),
                roche_core::identity::WANT_TO_READ_TITLE.to_owned(),
            ))
        } else {
            let slug = format!("want:{base_slug}");
            let label = EntryKind::parse_flexible(&base_slug).map_or_else(
                |_| format!("Want: {base_slug}"),
                |k| format!("Want: {}", k.display_label()),
            );
            Ok((slug, label))
        }
    }
}

pub(super) fn append_dynamic_rule_sql_filters(
    qb: &mut QueryBuilder<Sqlite>,
    rule: &DynamicCollectionRule,
) {
    append_dynamic_rule_sql_filters_opts(qb, rule, false);
}

pub(super) fn append_dynamic_rule_sql_filters_opts(
    qb: &mut QueryBuilder<Sqlite>,
    rule: &DynamicCollectionRule,
    suppress_kind_index: bool,
) {
    let mut target_kinds: Vec<EntryKind> = Vec::new();
    if let Some(k) = rule.kind {
        target_kinds.push(k);
    }
    for &k in &rule.kinds {
        if !target_kinds.contains(&k) {
            target_kinds.push(k);
        }
    }
    let kind_col = if suppress_kind_index { "+e.kind" } else { "e.kind" };
    if target_kinds.len() == 1 {
        qb.push(" AND ").push(kind_col).push(" = ").push_bind(target_kinds[0]);
    } else if !target_kinds.is_empty() {
        qb.push(" AND ").push(kind_col).push(" IN (");
        let mut sep = qb.separated(", ");
        for k in target_kinds {
            sep.push_bind(k);
        }
        sep.push_unseparated(")");
    }
    if let Some(consumed_flag) = rule.consumed {
        if consumed_flag {
            qb.push(" AND ").push(crate::db::entries_core::IS_CONSUMED_ENTRY_SQL);
        } else {
            qb.push(" AND NOT ").push(crate::db::entries_core::IS_CONSUMED_ENTRY_SQL);
        }
    }
    if let Some(st) = rule.status {
        qb.push(" AND EXISTS (SELECT 1 FROM consumption_log cl WHERE cl.entry_id = e.id AND cl.status = ")
            .push_bind(st)
            .push(")");
    }
    if let Some(yr) = rule.release_year {
        qb.push(" AND e.release_year = ").push_bind(yr);
    }
    if let Some(creator_needle) = rule.creator.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        qb.push(
            " AND EXISTS (SELECT 1 FROM json_each(\
             CASE WHEN json_valid(e.creators_json) THEN \
             CASE WHEN json_type(e.creators_json) = 'array' THEN e.creators_json ELSE '[]' END \
             ELSE '[]' END) jc WHERE jc.type = 'text' AND ",
        );
        if creator_needle.is_ascii() {
            let lower_pat = format!(
                "%{}%",
                crate::db::escape_like_literal(&creator_needle.to_ascii_lowercase())
            );
            qb.push("LOWER(jc.value) LIKE ").push_bind(lower_pat).push(" ESCAPE '\\')");
        } else {
            let glob_pat = build_unicode_case_insensitive_glob_pattern(creator_needle);
            qb.push("jc.value GLOB ").push_bind(glob_pat).push(")");
        }
    }
}

/// Builds a SQLite `GLOB` substring pattern (`*...*`) that matches `needle` case-insensitively
/// across Unicode code points (SQLite's built-in `LOWER()` / `LIKE` only folds ASCII `A-Z`).
///
/// Escapes `GLOB` metacharacters (`*`, `?`, `[`) as `[*]`, `[?]`, `[[]` and emits `[<upper><lower>]`
/// character classes for cased code points so SQLite's UTF-8-aware `GLOB` matches mixed-case
/// Cyrillic, Greek, and multi-diacritic Latin names with the same semantics as
/// [`roche_core::domain::matches_dynamic_collection_rule`].
fn build_unicode_case_insensitive_glob_pattern(needle: &str) -> String {
    let lower = needle.to_lowercase();
    let mut pat = String::with_capacity(lower.len().saturating_mul(4).saturating_add(2));
    pat.push('*');
    for ch in lower.chars() {
        match ch {
            '*' => pat.push_str("[*]"),
            '?' => pat.push_str("[?]"),
            '[' => pat.push_str("[[]"),
            'σ' | 'ς' => pat.push_str("[Σσς]"),
            'ß' => pat.push_str("[ẞß]"),
            _ => {
                let mut upper_iter = ch.to_uppercase();
                let first_upper = upper_iter.next();
                let is_single_distinct_upper =
                    first_upper.is_some_and(|u| u != ch) && upper_iter.next().is_none();
                if let Some(u) = first_upper
                    && is_single_distinct_upper
                {
                    pat.push('[');
                    pat.push(u);
                    pat.push(ch);
                    pat.push(']');
                } else {
                    pat.push(ch);
                }
            }
        }
    }
    pat.push('*');
    pat
}

pub fn derive_manual_collection_slug_and_id(
    title: &str,
    slug: Option<&str>,
    role: CollectionRole,
) -> CatalogResult<(String, String, String)> {
    roche_core::domain::derive_manual_collection_slug_and_id(title, slug, role)
        .map_err(CatalogError::InvalidInput)
}

impl CatalogRepo<'_> {
    /// Searches entries across all Want queues using `entries_fts` (`title`/`creators`/`summary`)
    /// or `want_notes` in `metadata_json`, returning queue metadata alongside each matched entry.
    pub async fn search_want_entries(
        &self,
        query: &str,
        limit: usize,
    ) -> CatalogResult<Vec<WantSearchMatch>> {
        let trimmed = query.trim();
        let terms = crate::db::ItemFilter::tokenize_search_terms(trimmed);
        if terms.is_empty() {
            return Ok(Vec::new());
        }
        let cap = i64::try_from(limit.clamp(1, 200)).unwrap_or(20);
        let fts_query = terms
            .iter()
            .map(|t| format!("{{title creators summary}}: {}", t.fts_clause))
            .collect::<Vec<_>>()
            .join(" AND ");
        let bounded_q: String = trimmed.chars().take(256).collect();
        let notes_pattern = format!("%{}%", crate::db::escape_like_literal(&bounded_q));

        let mut tx = crate::db::begin_read(self.pool).await?;
        let rows: Vec<(String, String, String, String)> = sqlx::query_as(
            "SELECT qc.id, COALESCE(cs.slug, qc.id), qc.title, e.id
             FROM collection_specs cs
             JOIN entries qc ON qc.id = cs.collection_id
             JOIN collection_entries ce ON ce.collection_id = cs.collection_id
             JOIN entries e ON e.id = ce.entry_id
             WHERE cs.collection_role = 'want'
               AND qc.merged_into_id IS NULL
               AND e.merged_into_id IS NULL
               AND (
                   e.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ?)
                   OR COALESCE(json_extract(e.metadata_json, '$.want_notes'), '') LIKE ? ESCAPE '\\'
               )
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ce.added_at) DESC, LOWER(e.title) ASC
             LIMIT ?",
        )
        .bind(&fts_query)
        .bind(&notes_pattern)
        .bind(cap)
        .fetch_all(tx.conn())
        .await?;

        let entry_ids: Vec<String> = rows.iter().map(|(_, _, _, eid)| eid.clone()).collect();
        let entry_map = Self::load_entries_by_ids_in_tx(tx.conn(), &entry_ids).await?;
        tx.commit().await?;
        let mut out = Vec::with_capacity(rows.len());
        for (queue_id, queue_slug, queue_title, entry_id) in rows {
            if let Some(entry) = entry_map.get(&entry_id) {
                out.push(WantSearchMatch {
                    queue_id,
                    queue_slug,
                    queue_title,
                    entry: entry.clone(),
                });
            }
        }
        Ok(out)
    }
}
