use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use roche_core::{
    crdt::{
        CollectionEntryMergeSnapshot, EntryBibliographicSnapshot, GeneratorMergeSnapshot,
        canonicalize_comparison_ordering, lww_incoming_wins, resolve_incoming_consumption_log_id,
        resolve_merged_collection_entry, resolve_merged_entry_fields,
        resolve_winning_generator_state,
    },
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_upper_timestamp, compare_hlc,
        resolve_or_synthesize_hlc,
    },
    identity::{
        STARRED_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID, WANT_TO_READ_SLUG,
        canonical_ordering_json, collection_entry_natural_key, deterministic_comparison_id,
        deterministic_system_collection_id, is_protected_system_collection_id,
    },
};
use sqlx::SqliteConnection;

use super::super::{
    SyncRepo,
    models::{
        PreparedSyncEntry, SyncCollectionEntryRecord, SyncCollectionGeneratorRecord,
        SyncCollectionSpec, SyncComparisonRecord, SyncConsumptionLogRecord,
    },
};
use super::MergeContext;
use crate::{
    db::{
        ActivityEntityType, CatalogRepo, CollectionRole, ConsumptionStatus, DbResult as Result,
        EntryKind, HexColor, WriteTx,
        entries_core::{self, EntryInsertParams},
        query_util::fetch_chunked_by_ids,
    },
    ranking::validate_ordering,
};

#[derive(sqlx::FromRow)]
struct ExistingCollectionEntryRow {
    kind: EntryKind,
    title: String,
    summary: Option<String>,
    merged_into_id: Option<String>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct ExistingMembershipRow {
    position: Option<f64>,
    added_at: DateTime<Utc>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct ExistingCollectionSpecRow {
    collection_id: String,
    collection_role: CollectionRole,
    rule_json: Option<String>,
}

#[derive(sqlx::FromRow)]
struct CollectionSpecRoleRule {
    collection_role: CollectionRole,
    rule_json: Option<String>,
}

#[derive(sqlx::FromRow)]
struct ExistingGeneratorRow {
    enabled: bool,
    current_entry_id: Option<String>,
    drawn_at: Option<DateTime<Utc>>,
    updated_at: DateTime<Utc>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct ActiveGeneratorRow {
    collection_id: String,
    enabled: bool,
    current_entry_id: String,
}

struct GeneratorTargetState {
    enabled: bool,
    current_entry_id: Option<String>,
    drawn_at: Option<DateTime<Utc>>,
    updated_at: DateTime<Utc>,
    hlc: String,
    local_won_conflict: bool,
}

struct MembershipCycleGuards {
    dynamic_collections: HashSet<String>,
    potential_parent_ids: HashSet<String>,
    known_child_ids: HashSet<String>,
    verified_shallow_parents: HashSet<String>,
}

impl MembershipCycleGuards {
    fn is_dynamic(&self, col_id: &str) -> bool {
        self.dynamic_collections.contains(col_id)
    }

    fn can_skip_cycle_check(&self, col_id: &str, entry_id: &str) -> bool {
        !self.potential_parent_ids.contains(entry_id)
            && (!self.known_child_ids.contains(col_id)
                || self.verified_shallow_parents.contains(col_id))
    }

    fn mark_verified_shallow(&mut self, col_id: &str) {
        self.verified_shallow_parents.insert(col_id.to_owned());
    }

    fn record_inserted_edge(&mut self, col_id: String, entry_id: String) {
        // Attaching a node with outgoing edges (or a previously verified parent) underneath
        // another node can increase descendant depths; clear cached shallow proofs conservatively.
        if self.potential_parent_ids.contains(&entry_id)
            || self.verified_shallow_parents.contains(&entry_id)
        {
            self.verified_shallow_parents.clear();
        }
        self.potential_parent_ids.insert(col_id);
        self.known_child_ids.insert(entry_id);
    }
}

impl SyncRepo<'_> {
    #[allow(clippy::too_many_lines)]
    pub(super) async fn merge_single_collection_entry_in_tx(
        tx: &mut SqliteConnection,
        prep: &PreparedSyncEntry,
        cs: &SyncCollectionSpec,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let rec = &prep.record;
        let title = rec.title.trim();
        if title.is_empty() {
            return Ok(());
        }
        let slug_opt =
            cs.slug.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_lowercase);
        let Some(target_id) = Self::resolve_manual_collection_target_id_in_tx(
            tx,
            rec.id.trim(),
            slug_opt.as_deref(),
            ctx,
        )
        .await?
        else {
            return Ok(());
        };

        let created = clamp_incoming_timestamp(rec.created_at.unwrap_or(ctx.now), ctx.now);
        let entry_hlc = resolve_or_synthesize_hlc(
            &rec.hlc,
            rec.updated_at.or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        );

        let existing_entry: Option<ExistingCollectionEntryRow> = sqlx::query_as(
            "SELECT kind, title, summary, merged_into_id, hlc FROM entries WHERE id = ?",
        )
        .bind(&target_id)
        .fetch_optional(&mut *tx)
        .await?;
        if let Some(ex) = &existing_entry
            && (ex.kind != EntryKind::Collection || ex.merged_into_id.is_some())
        {
            return Ok(());
        }
        let is_protected = is_protected_system_collection_id(&target_id);
        let incoming_wins =
            existing_entry.as_ref().is_none_or(|ex| lww_incoming_wins(&entry_hlc, &ex.hlc));

        // Check `'entry'` tombstone before upserting manual collection
        if !is_protected
            && Self::check_and_clear_tombstone_in_tx(
                tx,
                ActivityEntityType::Entry,
                &target_id,
                &entry_hlc,
            )
            .await?
        {
            return Ok(());
        }

        let validated_color = HexColor::from_stored_tolerant(cs.color.as_deref());
        let clean_color = validated_color.as_ref().map(HexColor::as_str);

        if let Some(ex) = &existing_entry {
            // Protected collections (`Starred`, `Want to Read`, `Up Next`) keep immutable
            // title/slug/role/visibility.
            if !is_protected {
                let ex_snap = EntryBibliographicSnapshot {
                    kind: EntryKind::Collection,
                    title: ex.title.clone(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: ex.summary.clone(),
                    thumbnail_url: None,
                    edited_hlc: None,
                    hlc: ex.hlc.clone(),
                };
                let inc_snap = EntryBibliographicSnapshot {
                    kind: EntryKind::Collection,
                    title: title.to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: prep.clean_summary.clone(),
                    thumbnail_url: None,
                    edited_hlc: None,
                    hlc: entry_hlc.clone(),
                };
                let merged = resolve_merged_entry_fields(&ex_snap, &inc_snap, ctx.now, true);
                if merged.title != ex.title || merged.summary != ex.summary || merged.hlc != ex.hlc
                {
                    sqlx::query(
                        "UPDATE entries
                         SET title = ?,
                             summary = ?,
                             updated_at = CASE WHEN ? THEN ? ELSE updated_at END,
                             hlc = ?
                         WHERE id = ?",
                    )
                    .bind(&merged.title)
                    .bind(merged.summary.as_deref())
                    .bind(incoming_wins)
                    .bind(ctx.now)
                    .bind(&merged.hlc)
                    .bind(&target_id)
                    .execute(&mut *tx)
                    .await?;
                }
            }
        } else {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, summary, created_at, updated_at, hlc)
                 VALUES (?, 'collection', ?, ?, ?, ?, ?)",
            )
            .bind(&target_id)
            .bind(title)
            .bind(prep.clean_summary.as_deref())
            .bind(created)
            .bind(ctx.now)
            .bind(&entry_hlc)
            .execute(&mut *tx)
            .await?;
        }

        let (effective_slug, effective_role) = if target_id == STARRED_COLLECTION_ID {
            (Some("starred".to_owned()), CollectionRole::List)
        } else if target_id == WANT_TO_READ_COLLECTION_ID {
            (Some(WANT_TO_READ_SLUG.to_owned()), CollectionRole::Want)
        } else {
            (slug_opt, cs.role)
        };

        if existing_entry.is_none() || (!is_protected && incoming_wins) {
            sqlx::query(
                "INSERT INTO collection_specs
                 (collection_id, slug, collection_role, rule_json, color)
                 VALUES (?, ?, ?, NULL, ?)
                 ON CONFLICT(collection_id) DO UPDATE SET
                     collection_role = excluded.collection_role,
                     color = COALESCE(excluded.color, collection_specs.color)",
            )
            .bind(&target_id)
            .bind(&effective_slug)
            .bind(effective_role)
            .bind(clean_color)
            .execute(&mut *tx)
            .await?;

            if let Some(slug) = effective_slug {
                entries_core::upsert_entry_identifier_in_tx(tx, &target_id, "slug", &slug).await?;
            }
        }
        Ok(())
    }

    async fn resolve_manual_collection_target_id_in_tx(
        tx: &mut SqliteConnection,
        rec_id: &str,
        slug_opt: Option<&str>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<String>> {
        let requested_id = if !rec_id.is_empty() {
            rec_id.to_owned()
        } else if let Some(s) = slug_opt {
            if s == "starred" || s == "up_next" || s.starts_with("want:") {
                deterministic_system_collection_id(s)
            } else {
                deterministic_system_collection_id(&format!("custom:{s}"))
            }
        } else {
            return Ok(None);
        };

        let existing_spec: Option<ExistingCollectionSpecRow> = sqlx::query_as(
            "SELECT collection_id, collection_role, rule_json
             FROM collection_specs
             WHERE collection_id = ? OR (slug IS NOT NULL AND LOWER(slug) = LOWER(?))
             ORDER BY CASE WHEN collection_id = ? THEN 0 ELSE 1 END ASC
             LIMIT 1",
        )
        .bind(&requested_id)
        .bind(slug_opt)
        .bind(&requested_id)
        .fetch_optional(&mut *tx)
        .await?;

        let target_id = if let Some(ex) = existing_spec {
            if ex.rule_json.as_deref().is_some_and(|s| !s.trim().is_empty())
                || matches!(
                    ex.collection_role,
                    CollectionRole::Feed | CollectionRole::Tag | CollectionRole::System
                )
            {
                return Ok(None);
            }
            if ex.collection_id != requested_id {
                ctx.id_resolver.record_alias(&requested_id, &ex.collection_id);
            }
            ex.collection_id
        } else {
            requested_id
        };
        ctx.id_resolver.record_alias(rec_id, &target_id);
        Ok(Some(target_id))
    }

    pub(super) async fn apply_pending_merges_in_tx(
        tx: &mut WriteTx<'_>,
        pending_merges: &[(&PreparedSyncEntry, String)],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let mut remaining: Vec<(&PreparedSyncEntry, &str)> =
            pending_merges.iter().map(|(prep, target)| (*prep, target.as_str())).collect();
        while !remaining.is_empty() {
            let prev_len = remaining.len();
            let mut deferred = Vec::new();
            for (merged_prep, raw_target) in remaining {
                if !Self::try_apply_single_pending_merge_in_tx(tx, merged_prep, raw_target, ctx)
                    .await?
                {
                    deferred.push((merged_prep, raw_target));
                }
            }
            if deferred.len() >= prev_len {
                break;
            }
            remaining = deferred;
        }
        Ok(())
    }

    async fn try_apply_single_pending_merge_in_tx(
        tx: &mut WriteTx<'_>,
        merged_prep: &PreparedSyncEntry,
        raw_target: &str,
        ctx: &mut MergeContext<'_>,
    ) -> Result<bool> {
        let rec = &merged_prep.record;
        let raw_dup = rec.id.trim();
        if raw_dup.is_empty() {
            return Ok(true);
        }
        let Some(canon_resolved) =
            ctx.id_resolver.resolve_live_in_tx(tx.conn(), raw_target).await?
        else {
            return Ok(false);
        };
        if raw_dup == canon_resolved || is_protected_system_collection_id(raw_dup) {
            return Ok(true);
        }
        let entry_hlc = resolve_or_synthesize_hlc(&rec.hlc, rec.updated_at, ctx.now, ctx.peer_id);
        let existing_dup: Option<(Option<String>, EntryKind, String)> =
            sqlx::query_as("SELECT merged_into_id, kind, hlc FROM entries WHERE id = ?")
                .bind(raw_dup)
                .fetch_optional(tx.conn())
                .await?;
        let canon_kind: Option<EntryKind> =
            sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
                .bind(&canon_resolved)
                .fetch_optional(tx.conn())
                .await?;
        let Some(canon_kind) = canon_kind else {
            return Ok(false);
        };
        match existing_dup {
            None => {
                if (rec.kind == EntryKind::Collection) != (canon_kind == EntryKind::Collection) {
                    return Ok(true);
                }
                let clean_title = rec.title.trim();
                let title = if clean_title.is_empty() { raw_dup } else { clean_title };
                let created = clamp_incoming_timestamp(rec.created_at.unwrap_or(ctx.now), ctx.now);
                entries_core::insert_entry_row_in_tx(
                    tx,
                    &EntryInsertParams {
                        merged_into_id: Some(&canon_resolved),
                        hlc: Some(&entry_hlc),
                        ..EntryInsertParams::minimal(raw_dup, rec.kind, title, created, ctx.now)
                    },
                )
                .await?;
            }
            Some((None, dup_kind, dup_hlc)) => {
                if (dup_kind == EntryKind::Collection) != (canon_kind == EntryKind::Collection)
                    || compare_hlc(&entry_hlc, &dup_hlc).is_lt()
                {
                    return Ok(true);
                }
                if CatalogRepo::validate_mergeable_specs_in_tx(tx.conn(), raw_dup, &canon_resolved)
                    .await
                    .is_ok()
                {
                    CatalogRepo::fold_live_duplicate_in_tx(tx, raw_dup, &canon_resolved, ctx.now)
                        .await?;
                }
            }
            Some((Some(_), _, _)) => {}
        }
        ctx.id_resolver.record_alias(raw_dup, &canon_resolved);
        Ok(true)
    }

    async fn resolve_cached_live_id_in_tx<'a>(
        conn: &mut SqliteConnection,
        id_resolver: &super::IdResolver,
        cache: &mut HashMap<&'a str, Option<String>>,
        raw_id: &'a str,
    ) -> Result<Option<String>> {
        if let Some(cached) = cache.get(raw_id) {
            return Ok(cached.clone());
        }
        let resolved = id_resolver.resolve_live_in_tx(conn, raw_id).await?;
        cache.insert(raw_id, resolved.clone());
        Ok(resolved)
    }

    async fn load_membership_cycle_guards_in_tx(
        conn: &mut SqliteConnection,
        parent_col_ids: &HashSet<String>,
        child_entry_ids: &HashSet<String>,
    ) -> Result<MembershipCycleGuards> {
        let spec_ids: Vec<&str> = parent_col_ids
            .iter()
            .chain(child_entry_ids.iter().filter(|id| !parent_col_ids.contains(id.as_str())))
            .map(String::as_str)
            .collect();
        let spec_rows: Vec<(String, Option<String>)> = fetch_chunked_by_ids(
            conn,
            &spec_ids,
            "SELECT collection_id, rule_json FROM collection_specs WHERE collection_id IN (",
            ")",
        )
        .await?;
        let mut dynamic_collections: HashSet<String> = HashSet::new();
        let mut potential_parent_ids: HashSet<String> = HashSet::with_capacity(spec_rows.len());
        for (spec_col_id, rule_json) in spec_rows {
            if rule_json.as_deref().is_some_and(|s| !s.trim().is_empty()) {
                dynamic_collections.insert(spec_col_id.clone());
            }
            potential_parent_ids.insert(spec_col_id);
        }

        // Also treat non-spec entries (e.g., artists or albums) that already own edges in
        // `collection_entries` as potential cycle participants; plain leaf items skip the CTE.
        let non_spec_children: Vec<&str> = child_entry_ids
            .iter()
            .filter(|id| !potential_parent_ids.contains(id.as_str()))
            .map(String::as_str)
            .collect();
        if !non_spec_children.is_empty() {
            let existing_parents: Vec<(String,)> = fetch_chunked_by_ids(
                conn,
                &non_spec_children,
                "SELECT DISTINCT collection_id FROM collection_entries WHERE collection_id IN (",
                ")",
            )
            .await?;
            potential_parent_ids.extend(existing_parents.into_iter().map(|(id,)| id));
        }

        // Track parent nodes that already appear as children in `collection_entries` so we never
        // skip `MAX_ANCESTOR_DEPTH` (128) enforcement when attaching leaves to deep collections.
        let parent_ids: Vec<&str> = parent_col_ids.iter().map(String::as_str).collect();
        let existing_children: Vec<(String,)> = fetch_chunked_by_ids(
            conn,
            &parent_ids,
            "SELECT DISTINCT entry_id FROM collection_entries WHERE entry_id IN (",
            ")",
        )
        .await?;
        let known_child_ids: HashSet<String> =
            existing_children.into_iter().map(|(id,)| id).collect();

        Ok(MembershipCycleGuards {
            dynamic_collections,
            potential_parent_ids,
            known_child_ids,
            verified_shallow_parents: HashSet::new(),
        })
    }

    pub(super) async fn merge_incoming_collection_entries_in_tx(
        tx: &mut WriteTx<'_>,
        memberships: &[SyncCollectionEntryRecord],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let mut live_id_cache: HashMap<&str, Option<String>> = HashMap::new();
        let mut resolved_edges: Vec<(&SyncCollectionEntryRecord, String, String)> =
            Vec::with_capacity(memberships.len());
        let mut parent_col_ids: HashSet<String> = HashSet::new();
        let mut child_entry_ids: HashSet<String> = HashSet::new();

        for ce in memberships {
            let Some(col_id) = Self::resolve_cached_live_id_in_tx(
                tx.conn(),
                &ctx.id_resolver,
                &mut live_id_cache,
                &ce.collection_id,
            )
            .await?
            else {
                continue;
            };
            let Some(entry_id) = Self::resolve_cached_live_id_in_tx(
                tx.conn(),
                &ctx.id_resolver,
                &mut live_id_cache,
                &ce.entry_id,
            )
            .await?
            else {
                continue;
            };
            if col_id == entry_id {
                continue;
            }
            parent_col_ids.insert(col_id.clone());
            child_entry_ids.insert(entry_id.clone());
            resolved_edges.push((ce, col_id, entry_id));
        }

        if resolved_edges.is_empty() {
            return Ok(());
        }

        let mut guards =
            Self::load_membership_cycle_guards_in_tx(tx.conn(), &parent_col_ids, &child_entry_ids)
                .await?;

        for (ce, col_id, entry_id) in resolved_edges {
            if guards.is_dynamic(&col_id) {
                continue;
            }
            if !guards.can_skip_cycle_check(&col_id, &entry_id) {
                if CatalogRepo::would_introduce_collection_cycle_in_tx(
                    tx.conn(),
                    &col_id,
                    &entry_id,
                )
                .await?
                {
                    continue;
                }
                guards.mark_verified_shallow(&col_id);
            }

            let safe_added_at = clamp_incoming_timestamp(ce.added_at, ctx.now);
            let ce_hlc =
                resolve_or_synthesize_hlc(&ce.hlc, Some(safe_added_at), ctx.now, ctx.peer_id);
            let nat_key = collection_entry_natural_key(&col_id, &entry_id);
            if Self::check_and_clear_tombstone_in_tx(
                tx.conn(),
                ActivityEntityType::CollectionEntry,
                &nat_key,
                &ce_hlc,
            )
            .await?
            {
                continue;
            }

            let inc_snap = CollectionEntryMergeSnapshot {
                position: ce.position,
                added_at: safe_added_at,
                hlc: ce_hlc,
            };
            Self::upsert_merged_collection_entry_in_tx(
                tx.conn(),
                &col_id,
                &entry_id,
                &inc_snap,
                ctx.now,
            )
            .await?;
            guards.record_inserted_edge(col_id, entry_id);
        }
        Ok(())
    }

    async fn upsert_merged_collection_entry_in_tx(
        conn: &mut SqliteConnection,
        col_id: &str,
        entry_id: &str,
        inc_snap: &CollectionEntryMergeSnapshot,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let existing: Option<ExistingMembershipRow> = sqlx::query_as(
            "SELECT position, added_at, hlc
             FROM collection_entries
             WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(col_id)
        .bind(entry_id)
        .fetch_optional(&mut *conn)
        .await?;
        let ex_snap = existing.as_ref().map(|ex| CollectionEntryMergeSnapshot {
            position: ex.position,
            added_at: ex.added_at,
            hlc: ex.hlc.clone(),
        });
        let outcome = resolve_merged_collection_entry(ex_snap.as_ref(), inc_snap, now);
        if existing.is_none() {
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
                 VALUES (?, ?, ?, ?, ?)",
            )
            .bind(col_id)
            .bind(entry_id)
            .bind(outcome.state.position)
            .bind(outcome.state.added_at)
            .bind(&outcome.state.hlc)
            .execute(&mut *conn)
            .await?;
        } else if outcome.changed {
            sqlx::query(
                "UPDATE collection_entries
                 SET position = ?, added_at = ?, hlc = ?
                 WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(outcome.state.position)
            .bind(outcome.state.added_at)
            .bind(&outcome.state.hlc)
            .bind(col_id)
            .bind(entry_id)
            .execute(&mut *conn)
            .await?;
        }
        Ok(())
    }

    pub(super) async fn merge_incoming_consumption_log_in_tx(
        tx: &mut WriteTx<'_>,
        logs: &[SyncConsumptionLogRecord],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        for log in logs {
            Self::merge_single_consumption_log_in_tx(tx, log, ctx).await?;
        }
        Ok(())
    }

    async fn merge_single_consumption_log_in_tx(
        tx: &mut WriteTx<'_>,
        log: &SyncConsumptionLogRecord,
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let raw_ent = log.entry_id.trim();
        let Some(entry_id) = ctx.id_resolver.resolve_live_in_tx(tx.conn(), raw_ent).await? else {
            return Ok(());
        };
        let log_hlc = resolve_or_synthesize_hlc(
            &log.hlc,
            log.created_at.or(Some(log.ts)),
            ctx.now,
            ctx.peer_id,
        );

        let resolved_id = resolve_incoming_consumption_log_id(
            &log.id,
            raw_ent,
            &entry_id,
            log.ts.timestamp_millis(),
            log.status.as_str(),
        );
        let tomb_keys: Vec<&str> = resolved_id.tombstone_keys.iter().map(String::as_str).collect();
        if Self::check_and_clear_any_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::ConsumptionLog,
            &tomb_keys,
            &log_hlc,
        )
        .await?
        {
            return Ok(());
        }

        let safe_log_ts = clamp_incoming_upper_timestamp(log.ts, ctx.now);
        Self::upsert_synced_consumption_log_in_tx(
            tx,
            &resolved_id.log_id,
            &entry_id,
            log,
            safe_log_ts,
            &log_hlc,
            ctx.now,
        )
        .await
    }

    async fn upsert_synced_consumption_log_in_tx(
        tx: &mut WriteTx<'_>,
        resolved_log_id: &str,
        entry_id: &str,
        log: &SyncConsumptionLogRecord,
        safe_log_ts: DateTime<Utc>,
        log_hlc: &str,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let existing_row: Option<(String, ConsumptionStatus)> =
            sqlx::query_as("SELECT hlc, status FROM consumption_log WHERE id = ?")
                .bind(resolved_log_id)
                .fetch_optional(tx.conn())
                .await?;
        if let Some((ex_hlc, ex_status)) = existing_row {
            if lww_incoming_wins(log_hlc, &ex_hlc) {
                let clean_notes = log.notes.as_deref().map(str::trim).filter(|s| !s.is_empty());
                sqlx::query(
                    "UPDATE consumption_log
                     SET status = ?, notes = ?, ts = ?, hlc = ?
                     WHERE id = ?",
                )
                .bind(log.status)
                .bind(clean_notes)
                .bind(safe_log_ts)
                .bind(log_hlc)
                .bind(resolved_log_id)
                .execute(tx.conn())
                .await?;
                if ex_status != ConsumptionStatus::Consumed
                    && log.status == ConsumptionStatus::Consumed
                {
                    CatalogRepo::promote_entry_consumed_side_effects_in_tx(
                        tx,
                        entry_id,
                        safe_log_ts,
                        now,
                        log_hlc,
                    )
                    .await?;
                }
            }
            return Ok(());
        }

        let _ = CatalogRepo::log_consumption_with_id_in_tx(
            tx,
            resolved_log_id,
            entry_id,
            log.status,
            log.notes.as_deref(),
            safe_log_ts,
            now,
            Some(log_hlc),
        )
        .await?;
        Ok(())
    }

    pub(super) async fn merge_incoming_comparisons_in_tx(
        tx: &mut SqliteConnection,
        comparisons: &[SyncComparisonRecord],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        for comp in comparisons {
            let raw_scope_opt =
                comp.scope_collection_id.as_deref().map(str::trim).filter(|s| !s.is_empty());
            let scope_id = match raw_scope_opt {
                Some(raw_s) => {
                    let Some(resolved) = ctx.id_resolver.resolve_live_in_tx(tx, raw_s).await?
                    else {
                        continue;
                    };
                    Some(resolved)
                }
                None => None,
            };

            let Some(redirects) =
                Self::resolve_comparison_redirects_in_tx(tx, &comp.ordering, ctx).await?
            else {
                continue;
            };
            let resolved_groups = canonicalize_comparison_ordering(&comp.ordering, &redirects);
            if validate_ordering(&resolved_groups).is_err() {
                continue;
            }

            let ord_json = canonical_ordering_json(&resolved_groups);
            let was_rewritten =
                resolved_groups != comp.ordering || scope_id.as_deref() != raw_scope_opt;
            let comp_id = if comp.id.trim().is_empty() || was_rewritten {
                deterministic_comparison_id(
                    scope_id.as_deref(),
                    comp.ts.timestamp_millis(),
                    &resolved_groups,
                )
            } else {
                comp.id.trim().to_owned()
            };
            let comp_hlc = resolve_or_synthesize_hlc(
                &comp.hlc,
                comp.created_at.or(Some(comp.ts)),
                ctx.now,
                ctx.peer_id,
            );
            let comp_keys = if was_rewritten {
                [comp_id.as_str(), comp.id.trim()]
            } else {
                [comp_id.as_str(), ""]
            };
            if Self::check_and_clear_any_tombstone_in_tx(
                tx,
                ActivityEntityType::Comparison,
                &comp_keys,
                &comp_hlc,
            )
            .await?
            {
                continue;
            }

            let safe_comp_ts = clamp_incoming_upper_timestamp(comp.ts, ctx.now);
            let safe_comp_created =
                clamp_incoming_timestamp(comp.created_at.unwrap_or(ctx.now), ctx.now);
            sqlx::query(
                "INSERT OR IGNORE INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(&comp_id)
            .bind(safe_comp_ts)
            .bind(scope_id)
            .bind(&ord_json)
            .bind(safe_comp_created)
            .bind(&comp_hlc)
            .execute(&mut *tx)
            .await?;
        }
        Ok(())
    }

    async fn resolve_comparison_redirects_in_tx(
        tx: &mut SqliteConnection,
        ordering: &[Vec<String>],
        ctx: &MergeContext<'_>,
    ) -> Result<Option<HashMap<String, String>>> {
        let mut redirects = HashMap::new();
        for group in ordering {
            for raw_id in group {
                let trimmed = raw_id.trim();
                if trimmed.is_empty() {
                    return Ok(None);
                }
                if redirects.contains_key(trimmed) {
                    continue;
                }
                let Some(canon) = ctx.id_resolver.resolve_live_in_tx(tx, trimmed).await? else {
                    return Ok(None);
                };
                redirects.insert(trimmed.to_owned(), canon);
            }
        }
        Ok(Some(redirects))
    }

    pub(super) async fn merge_incoming_generators_in_tx(
        tx: &mut WriteTx<'_>,
        generators: &[SyncCollectionGeneratorRecord],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        for inc in generators {
            Self::merge_single_generator_in_tx(tx, inc, ctx).await?;
        }
        Self::advance_stale_local_generators_in_tx(tx, ctx.now).await
    }

    async fn merge_single_generator_in_tx(
        tx: &mut WriteTx<'_>,
        inc: &SyncCollectionGeneratorRecord,
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let Some(col_id) =
            ctx.id_resolver.resolve_live_in_tx(tx.conn(), &inc.collection_id).await?
        else {
            return Ok(());
        };
        let spec_ok: Option<CollectionSpecRoleRule> = sqlx::query_as(
            "SELECT collection_role, rule_json FROM collection_specs WHERE collection_id = ?",
        )
        .bind(&col_id)
        .fetch_optional(tx.conn())
        .await?;
        if !spec_ok.is_some_and(|s| {
            CatalogRepo::is_generator_eligible(
                &col_id,
                s.collection_role,
                s.rule_json.as_deref().is_some_and(|r| !r.trim().is_empty()),
            )
        }) {
            return Ok(());
        }

        let inc_hlc =
            resolve_or_synthesize_hlc(&inc.hlc, Some(inc.updated_at), ctx.now, ctx.peer_id);
        if Self::check_and_clear_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::CollectionGenerator,
            &col_id,
            &inc_hlc,
        )
        .await?
        {
            return Ok(());
        }

        let local_gen: Option<ExistingGeneratorRow> = sqlx::query_as(
            "SELECT enabled, current_entry_id, drawn_at, updated_at, hlc
             FROM collection_generators WHERE collection_id = ?",
        )
        .bind(&col_id)
        .fetch_optional(tx.conn())
        .await?;

        let mapped_inc_entry = inc
            .current_entry_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|eid| ctx.id_resolver.mapped(eid).to_owned());

        let local_snap = local_gen.as_ref().map(|local| GeneratorMergeSnapshot {
            enabled: local.enabled,
            current_entry_id: local.current_entry_id.clone(),
            drawn_at: local.drawn_at,
            updated_at: local.updated_at,
            hlc: local.hlc.clone(),
        });
        let inc_snap = GeneratorMergeSnapshot {
            enabled: inc.enabled,
            current_entry_id: mapped_inc_entry,
            drawn_at: inc.drawn_at,
            updated_at: inc.updated_at,
            hlc: inc_hlc,
        };
        let outcome = resolve_winning_generator_state(local_snap.as_ref(), &inc_snap, ctx.now);
        let mut target = GeneratorTargetState {
            enabled: outcome.state.enabled,
            current_entry_id: outcome.state.current_entry_id,
            drawn_at: outcome.state.drawn_at,
            updated_at: outcome.state.updated_at,
            hlc: outcome.state.hlc,
            local_won_conflict: outcome.local_won_conflict,
        };
        Self::reconcile_generator_target_in_tx(tx, &col_id, &mut target, ctx.now).await?;
        Self::persist_generator_target_in_tx(tx, &col_id, local_gen.as_ref(), &target, ctx.now)
            .await
    }

    async fn persist_generator_target_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        local_gen: Option<&ExistingGeneratorRow>,
        target: &GeneratorTargetState,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let needs_upsert = local_gen.is_none_or(|local| {
            target.enabled != local.enabled
                || target.current_entry_id != local.current_entry_id
                || target.drawn_at != local.drawn_at
                || target.hlc != local.hlc
        });

        if needs_upsert {
            sqlx::query(
                "INSERT INTO collection_generators
                 (collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON CONFLICT(collection_id) DO UPDATE SET
                     enabled = excluded.enabled,
                     current_entry_id = excluded.current_entry_id,
                     drawn_at = excluded.drawn_at,
                     updated_at = excluded.updated_at,
                     hlc = excluded.hlc",
            )
            .bind(col_id)
            .bind(target.enabled)
            .bind(target.current_entry_id.as_deref())
            .bind(target.drawn_at)
            .bind(target.updated_at)
            .bind(&target.hlc)
            .execute(tx.conn())
            .await?;
        } else if target.local_won_conflict {
            // Bump `updated_at` to a guaranteed-distinct timestamp so the standard
            // `collection_generators_sync_seq_au` trigger advances `sync_seq` and echoes the
            // winning local draw back to the stale peer without mutating `sync_clock` directly or
            // altering `hlc`.
            let bumped_updated_at = local_gen.map_or(now, |local| {
                if now > local.updated_at {
                    now
                } else {
                    local.updated_at + chrono::Duration::milliseconds(1)
                }
            });
            sqlx::query("UPDATE collection_generators SET updated_at = ? WHERE collection_id = ?")
                .bind(bumped_updated_at)
                .bind(col_id)
                .execute(tx.conn())
                .await?;
        }
        Ok(())
    }

    async fn reconcile_generator_target_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        target: &mut GeneratorTargetState,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let now_ms = now.timestamp_millis();
        if let Some(ref cur_id) = target.current_entry_id {
            if let Some(canon_entry_id) =
                CatalogRepo::follow_merged_id_in_tx(tx.conn(), cur_id).await?
            {
                let in_pool: Option<i64> = sqlx::query_scalar(
                    "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
                )
                .bind(col_id)
                .bind(&canon_entry_id)
                .fetch_optional(tx.conn())
                .await?;
                if in_pool.is_none()
                    || CatalogRepo::is_entry_terminal_in_tx(tx.conn(), &canon_entry_id).await?
                {
                    target.current_entry_id = None;
                    target.drawn_at = None;
                    target.updated_at = now;
                    target.hlc = tx.next_hlc_at(now_ms).await?;
                } else if canon_entry_id.as_str() != cur_id.as_str() {
                    target.current_entry_id = Some(canon_entry_id);
                    target.updated_at = now;
                    target.hlc = tx.next_hlc_at(now_ms).await?;
                }
            } else {
                target.current_entry_id = None;
                target.drawn_at = None;
                target.updated_at = now;
                target.hlc = tx.next_hlc_at(now_ms).await?;
            }
        }

        if target.enabled && target.current_entry_id.is_none() {
            if let Some(drawn_id) =
                CatalogRepo::draw_random_remaining_in_tx(tx.conn(), col_id).await?
            {
                target.current_entry_id = Some(drawn_id);
                target.drawn_at = Some(now);
                target.updated_at = now;
                target.hlc = tx.next_hlc_at(now_ms).await?;
            } else if target.drawn_at.is_some() {
                target.drawn_at = None;
                target.updated_at = now;
                target.hlc = tx.next_hlc_at(now_ms).await?;
            }
        }
        Ok(())
    }

    /// Returns `true` if any active local generator's `current_entry_id` is missing from its
    /// collection pool (or merged) or has reached a terminal consumption status, matching the
    /// exact mutation predicate of [`Self::advance_stale_local_generators_in_tx`].
    pub(super) async fn has_stale_local_generators_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<bool> {
        let has_stale: i64 = sqlx::query_scalar(
            "SELECT EXISTS(
                 SELECT 1
                 FROM collection_generators cg
                 WHERE cg.current_entry_id IS NOT NULL
                   AND (
                       NOT EXISTS (
                           SELECT 1
                           FROM collection_entries ce
                           JOIN entries e ON e.id = ce.entry_id
                           WHERE ce.collection_id = cg.collection_id
                             AND ce.entry_id = cg.current_entry_id
                             AND e.merged_into_id IS NULL
                       )
                       OR EXISTS (
                           SELECT 1
                           FROM consumption_log cl
                           WHERE cl.entry_id = cg.current_entry_id
                             AND cl.status IN ('consumed', 'abandoned')
                       )
                   )
             )",
        )
        .fetch_one(&mut *conn)
        .await?;
        Ok(has_stale != 0)
    }

    async fn advance_stale_local_generators_in_tx(
        tx: &mut WriteTx<'_>,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let now_ms = now.timestamp_millis();
        // Advance any active local generator whose drawn entry became terminal or was removed from
        // its collection pool during this sync
        let active: Vec<ActiveGeneratorRow> = sqlx::query_as(
            "SELECT collection_id, enabled, current_entry_id
             FROM collection_generators WHERE current_entry_id IS NOT NULL",
        )
        .fetch_all(tx.conn())
        .await?;
        for row in active {
            let in_pool: Option<i64> = sqlx::query_scalar(
                "SELECT 1 FROM collection_entries ce
                 JOIN entries e ON e.id = ce.entry_id
                 WHERE ce.collection_id = ? AND ce.entry_id = ? AND e.merged_into_id IS NULL",
            )
            .bind(&row.collection_id)
            .bind(&row.current_entry_id)
            .fetch_optional(tx.conn())
            .await?;
            if in_pool.is_none()
                || CatalogRepo::is_entry_terminal_in_tx(tx.conn(), &row.current_entry_id).await?
            {
                let next_id = if row.enabled {
                    CatalogRepo::draw_random_remaining_in_tx(tx.conn(), &row.collection_id).await?
                } else {
                    None
                };
                let next_drawn = next_id.as_ref().map(|_| now);
                let next_hlc = tx.next_hlc_at(now_ms).await?;
                sqlx::query(
                    "UPDATE collection_generators
                     SET current_entry_id = ?, drawn_at = ?, updated_at = ?, hlc = ?
                     WHERE collection_id = ?",
                )
                .bind(next_id.as_deref())
                .bind(next_drawn)
                .bind(now)
                .bind(&next_hlc)
                .bind(&row.collection_id)
                .execute(tx.conn())
                .await?;
            }
        }
        Ok(())
    }
}
