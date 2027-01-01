use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        CollectionEntryMergeSnapshot, EntryBibliographicSnapshot, GeneratorMergeSnapshot,
        canonicalize_comparison_ordering, lww_incoming_wins, opt_f64_bits_eq,
        resolve_incoming_consumption_log_id, resolve_merged_collection_entry,
        resolve_merged_entry_fields, resolve_winning_generator_state,
    },
    domain::is_want_collection_identity,
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_upper_timestamp, compare_hlc,
        resolve_or_synthesize_hlc,
    },
    identity::{
        STARRED_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID, WANT_TO_READ_SLUG, WANT_TO_READ_TITLE,
        canonical_ordering_json, canonicalize_legacy_want_collection_id,
        collection_entry_natural_key, deterministic_auto_consumption_log_id,
        deterministic_comparison_id, deterministic_system_collection_id,
        is_legacy_want_collection_id, is_protected_system_collection_id,
    },
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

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
    sync_seq: i64,
    spec_slug: Option<String>,
    spec_color: Option<String>,
}

#[derive(sqlx::FromRow)]
struct ExistingMembershipRow {
    position: Option<f64>,
    added_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct PrefetchedMembershipRow {
    collection_id: String,
    entry_id: String,
    position: Option<f64>,
    added_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

struct PreparedComparison<'a> {
    comp: &'a SyncComparisonRecord,
    scope_id: Option<String>,
    ord_json: String,
    comp_id: String,
    comp_hlc: String,
    was_rewritten: bool,
}

struct ResolvedMembershipBatch<'a> {
    edges: Vec<(&'a SyncCollectionEntryRecord, String, String)>,
    parent_col_ids: HashSet<String>,
    child_entry_ids: HashSet<String>,
}

struct ConsumptionLogBatchCache {
    /// `Some((hlc, status, sync_seq))` = known present; `None` = known absent; missing key = uncached.
    existing_logs: HashMap<String, Option<(String, ConsumptionStatus, i64)>>,
    /// Log IDs in this batch that `engage_consumed_parents_in_tx -> ensure_once_consumed_in_tx`
    /// may insert (and clear tombstones for) mid-batch.
    auto_log_ids: HashSet<String>,
    tombstones: HashMap<String, String>,
    tombstones_may_have_cleared: bool,
}

impl ConsumptionLogBatchCache {
    async fn check_tombstone_in_tx(
        &mut self,
        conn: &mut SqliteConnection,
        tomb_keys: &[&str],
        log_hlc: &str,
    ) -> Result<bool> {
        if !self.tombstones_may_have_cleared {
            return Ok(SyncRepo::check_and_clear_prefetched_tombstones_in_tx(
                conn,
                ActivityEntityType::ConsumptionLog,
                &mut self.tombstones,
                tomb_keys,
                log_hlc,
            )
            .await?);
        }
        if self.tombstones.is_empty()
            || !tomb_keys.iter().any(|k| {
                let t = k.trim();
                !t.is_empty() && self.tombstones.contains_key(t)
            })
        {
            return Ok(false);
        }
        let suppressed = SyncRepo::check_and_clear_any_tombstone_in_tx(
            conn,
            ActivityEntityType::ConsumptionLog,
            tomb_keys,
            log_hlc,
        )
        .await?;
        if !suppressed {
            for raw in tomb_keys {
                let t = raw.trim();
                if !t.is_empty() {
                    self.tombstones.remove(t);
                }
            }
        }
        Ok(suppressed)
    }

    async fn get_existing_in_tx(
        &mut self,
        conn: &mut SqliteConnection,
        log_id: &str,
    ) -> Result<Option<(String, ConsumptionStatus, i64)>> {
        if let Some(cached) = self.existing_logs.get(log_id) {
            return Ok(cached.clone());
        }
        let fetched: Option<(String, ConsumptionStatus, i64)> =
            sqlx::query_as("SELECT hlc, status, sync_seq FROM consumption_log WHERE id = ?")
                .bind(log_id)
                .fetch_optional(&mut *conn)
                .await?;
        self.existing_logs.insert(log_id.to_owned(), fetched.clone());
        Ok(fetched)
    }

    fn on_consumed_parent_engagement(
        &mut self,
        ctx: &mut MergeContext<'_>,
        entry_id: &str,
        current_log_id: &str,
    ) {
        ctx.id_resolver.invalidate_negative_cache();
        ctx.echo(|s| {
            s.entries.taint(entry_id.to_owned());
            s.taint_collection_entries_for_entry(entry_id);
        });
        self.tombstones_may_have_cleared = true;
        for auto_id in &self.auto_log_ids {
            if auto_id != current_log_id {
                ctx.echo(|s| s.consumption_log.taint(auto_id.to_owned()));
            }
            if self.existing_logs.get(auto_id).is_some_and(Option::is_none) {
                self.existing_logs.remove(auto_id);
            }
        }
    }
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
    drawn_at: Option<UtcDateTime>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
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
    drawn_at: Option<UtcDateTime>,
    updated_at: UtcDateTime,
    hlc: String,
    local_won_conflict: bool,
}

fn is_clean_generator_echo(
    inc: &SyncCollectionGeneratorRecord,
    col_id: &str,
    inc_snap: &GeneratorMergeSnapshot,
    target: &GeneratorTargetState,
    reconcile_mutated: bool,
    local_gen: Option<&ExistingGeneratorRow>,
    since_seq: i64,
) -> bool {
    inc.collection_id == col_id
        && inc.current_entry_id == inc_snap.current_entry_id
        && !inc.hlc.trim().is_empty()
        && inc_snap.hlc == inc.hlc.trim()
        && !target.local_won_conflict
        && !reconcile_mutated
        && target.enabled == inc.enabled
        && target.current_entry_id == inc.current_entry_id
        && target.drawn_at == inc.drawn_at
        && target.updated_at == inc.updated_at
        && target.hlc == inc_snap.hlc
        && local_gen.is_none_or(|local| {
            local.sync_seq <= since_seq && compare_hlc(&inc_snap.hlc, &local.hlc).is_gt()
        })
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
    #[expect(clippy::too_many_lines)]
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
            cs.role,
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
            "SELECT e.kind, e.title, e.summary, e.merged_into_id, e.hlc, e.sync_seq,
                    cs.slug AS spec_slug, cs.color AS spec_color
             FROM entries e
             LEFT JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE e.id = ?",
        )
        .bind(&target_id)
        .fetch_optional(&mut *tx)
        .await?;
        if let Some(ex) = &existing_entry
            && (ex.kind != EntryKind::Collection || ex.merged_into_id.is_some())
        {
            ctx.echo(|s| s.entries.taint(target_id.clone()));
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
            ctx.echo(|s| s.entries.taint(target_id.clone()));
            return Ok(());
        }

        let validated_color = HexColor::from_stored_tolerant(cs.color.as_deref());
        let clean_color = validated_color.as_ref().map(HexColor::as_str);

        let mut is_clean = !prep.server_modified
            && !is_protected
            && rec.id == target_id
            && rec.kind == EntryKind::Collection
            && rec.creators.is_empty()
            && rec.url.is_none()
            && rec.published_at.is_none()
            && rec.release_year.is_none()
            && rec.thumbnail_url.is_none()
            && rec.metadata.is_none()
            && rec.content.is_none()
            && rec.state.is_none()
            && !rec.hlc.trim().is_empty()
            && entry_hlc == rec.hlc.trim()
            && title == rec.title
            && clean_color == cs.color.as_deref();

        if let Some(ex) = &existing_entry {
            // Protected collections (`Starred`, `Queue`, `Up Next`) keep immutable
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
                is_clean = is_clean
                    && ex.sync_seq <= ctx.since_seq
                    && compare_hlc(&entry_hlc, &ex.hlc).is_gt()
                    && merged.title == title
                    && merged.summary == prep.clean_summary
                    && merged.hlc == entry_hlc
                    && (cs.color.is_some() || ex.spec_color.is_none());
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
            let insert_title =
                if target_id == WANT_TO_READ_COLLECTION_ID { WANT_TO_READ_TITLE } else { title };
            is_clean = is_clean && rec.created_at == Some(created);
            sqlx::query(
                "INSERT INTO entries (id, kind, title, summary, created_at, updated_at, hlc)
                 VALUES (?, 'collection', ?, ?, ?, ?, ?)",
            )
            .bind(&target_id)
            .bind(insert_title)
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
        is_clean = is_clean
            && effective_slug == cs.slug
            && effective_role == cs.role
            && existing_entry.as_ref().is_none_or(|ex| ex.spec_slug == effective_slug);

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
        ctx.echo(|s| s.entries.record(target_id.clone(), is_clean));
        ctx.id_resolver.record(rec.id.trim(), &target_id);
        Ok(())
    }

    async fn resolve_manual_collection_target_id_in_tx(
        tx: &mut SqliteConnection,
        rec_id: &str,
        slug_opt: Option<&str>,
        role: CollectionRole,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<String>> {
        if is_want_collection_identity(Some(rec_id), slug_opt, role) {
            ctx.id_resolver.record_alias(rec_id, WANT_TO_READ_COLLECTION_ID);
            if let Some(s) = slug_opt
                && s.starts_with("want:")
            {
                let det = deterministic_system_collection_id(s);
                if det != WANT_TO_READ_COLLECTION_ID {
                    ctx.id_resolver.record_alias(&det, WANT_TO_READ_COLLECTION_ID);
                }
            }
            return Ok(Some(WANT_TO_READ_COLLECTION_ID.to_owned()));
        }

        let requested_id = if !rec_id.is_empty() {
            rec_id.to_owned()
        } else if let Some(s) = slug_opt {
            if s == "starred" || s == "up_next" {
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
        let mapped_target =
            canonicalize_legacy_want_collection_id(ctx.id_resolver.mapped(raw_target)).to_owned();
        let Some(canon_resolved) =
            ctx.id_resolver.resolve_live_in_tx(tx.conn(), &mapped_target).await?
        else {
            return Ok(false);
        };
        if raw_dup == canon_resolved
            || is_protected_system_collection_id(raw_dup)
            || is_legacy_want_collection_id(raw_dup)
        {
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
        let mut mutated_merge = false;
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
                mutated_merge = true;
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
                    mutated_merge = true;
                }
            }
            Some((Some(_), _, _)) => {}
        }
        ctx.echo(|s| {
            s.entries.taint(raw_dup.to_owned());
            s.entries.taint(canon_resolved.clone());
        });
        ctx.id_resolver.record_alias(raw_dup, &canon_resolved);
        if mutated_merge {
            ctx.id_resolver.invalidate_live_cache();
        }
        Ok(true)
    }

    async fn prefetch_existing_memberships_in_tx(
        conn: &mut SqliteConnection,
        edges: &[(&SyncCollectionEntryRecord, String, String)],
    ) -> Result<HashMap<(String, String), ExistingMembershipRow>> {
        let mut unique_pairs: Vec<(&str, &str)> = Vec::with_capacity(edges.len());
        let mut seen: HashSet<(&str, &str)> = HashSet::with_capacity(edges.len());
        for (_, col_id, entry_id) in edges {
            let pair = (col_id.as_str(), entry_id.as_str());
            if seen.insert(pair) {
                unique_pairs.push(pair);
            }
        }
        let mut out = HashMap::new();
        for chunk in unique_pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(cid, eid) AS (");
            qb.push_values(chunk, |mut b, (cid, eid)| {
                b.push_bind(*cid).push_bind(*eid);
            });
            qb.push(
                ") SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc, ce.sync_seq
                   FROM k
                   JOIN collection_entries ce
                     ON ce.collection_id = k.cid AND ce.entry_id = k.eid",
            );
            let rows: Vec<PrefetchedMembershipRow> =
                qb.build_query_as().fetch_all(&mut *conn).await?;
            for row in rows {
                out.insert(
                    (row.collection_id, row.entry_id),
                    ExistingMembershipRow {
                        position: row.position,
                        added_at: row.added_at,
                        hlc: row.hlc,
                        sync_seq: row.sync_seq,
                    },
                );
            }
        }
        Ok(out)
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

    async fn resolve_incoming_membership_edges_in_tx<'a>(
        conn: &mut SqliteConnection,
        memberships: &'a [SyncCollectionEntryRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<ResolvedMembershipBatch<'a>> {
        let raw_member_ids: Vec<String> = memberships
            .iter()
            .flat_map(|ce| {
                let canon_col = canonicalize_legacy_want_collection_id(
                    ctx.id_resolver.mapped(&ce.collection_id),
                )
                .to_owned();
                [canon_col, ce.entry_id.clone()]
            })
            .collect();
        ctx.id_resolver.prefetch_live_ids_in_tx(conn, &raw_member_ids).await?;

        let mut edges = Vec::with_capacity(memberships.len());
        let mut parent_col_ids = HashSet::new();
        let mut child_entry_ids = HashSet::new();
        for ce in memberships {
            let mapped_col =
                canonicalize_legacy_want_collection_id(ctx.id_resolver.mapped(&ce.collection_id))
                    .to_owned();
            let Some(col_id) = ctx.id_resolver.resolve_live_in_tx(conn, &mapped_col).await? else {
                continue;
            };
            let Some(entry_id) = ctx.id_resolver.resolve_live_in_tx(conn, &ce.entry_id).await?
            else {
                continue;
            };
            if col_id == entry_id {
                continue;
            }
            parent_col_ids.insert(col_id.clone());
            child_entry_ids.insert(entry_id.clone());
            edges.push((ce, col_id, entry_id));
        }
        Ok(ResolvedMembershipBatch { edges, parent_col_ids, child_entry_ids })
    }

    pub(super) async fn merge_incoming_collection_entries_in_tx(
        tx: &mut WriteTx<'_>,
        memberships: &[SyncCollectionEntryRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let resolved =
            Self::resolve_incoming_membership_edges_in_tx(tx.conn(), memberships, ctx).await?;
        if resolved.edges.is_empty() {
            return Ok(());
        }

        let mut guards = Self::load_membership_cycle_guards_in_tx(
            tx.conn(),
            &resolved.parent_col_ids,
            &resolved.child_entry_ids,
        )
        .await?;
        let nat_keys: Vec<String> = resolved
            .edges
            .iter()
            .map(|(_, col_id, entry_id)| collection_entry_natural_key(col_id, entry_id))
            .collect();
        let mut ce_tombstones = Self::prefetch_tombstones_in_tx(
            tx.conn(),
            ActivityEntityType::CollectionEntry,
            &nat_keys,
        )
        .await?;
        let mut existing_memberships =
            Self::prefetch_existing_memberships_in_tx(tx.conn(), &resolved.edges).await?;

        for ((ce, col_id, entry_id), nat_key) in resolved.edges.into_iter().zip(nat_keys) {
            if guards.is_dynamic(&col_id) {
                ctx.echo(|s| s.collection_entries.taint((col_id.clone(), entry_id.clone())));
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
                    ctx.echo(|s| s.collection_entries.taint((col_id.clone(), entry_id.clone())));
                    continue;
                }
                guards.mark_verified_shallow(&col_id);
            }

            let safe_added_at = clamp_incoming_timestamp(ce.added_at, ctx.now);
            let ce_hlc =
                resolve_or_synthesize_hlc(&ce.hlc, Some(safe_added_at), ctx.now, ctx.peer_id);
            if Self::check_and_clear_prefetched_tombstones_in_tx(
                tx.conn(),
                ActivityEntityType::CollectionEntry,
                &mut ce_tombstones,
                &[nat_key.as_str()],
                &ce_hlc,
            )
            .await?
            {
                ctx.echo(|s| s.collection_entries.taint((col_id.clone(), entry_id.clone())));
                continue;
            }

            let inc_snap = CollectionEntryMergeSnapshot {
                position: ce.position,
                added_at: safe_added_at,
                hlc: ce_hlc,
            };
            let upsert_clean = Self::upsert_merged_collection_entry_in_tx(
                tx.conn(),
                &col_id,
                &entry_id,
                &inc_snap,
                &mut existing_memberships,
                ctx.now,
                ctx.since_seq,
            )
            .await?;
            let is_clean = upsert_clean
                && ce.collection_id == col_id
                && ce.entry_id == entry_id
                && !ce.hlc.trim().is_empty()
                && inc_snap.hlc == ce.hlc.trim()
                && safe_added_at == ce.added_at;
            ctx.echo(|s| {
                s.collection_entries.record((col_id.clone(), entry_id.clone()), is_clean);
            });
            guards.record_inserted_edge(col_id, entry_id);
        }
        Ok(())
    }

    async fn upsert_merged_collection_entry_in_tx(
        conn: &mut SqliteConnection,
        col_id: &str,
        entry_id: &str,
        inc_snap: &CollectionEntryMergeSnapshot,
        existing_memberships: &mut HashMap<(String, String), ExistingMembershipRow>,
        now: UtcDateTime,
        since_seq: i64,
    ) -> Result<bool> {
        let key = (col_id.to_owned(), entry_id.to_owned());
        let existing = existing_memberships.get(&key);
        let ex_snap = existing.map(|ex| CollectionEntryMergeSnapshot {
            position: ex.position,
            added_at: ex.added_at,
            hlc: ex.hlc.clone(),
        });
        let outcome = resolve_merged_collection_entry(ex_snap.as_ref(), inc_snap, now);
        let matches_incoming = opt_f64_bits_eq(outcome.state.position, inc_snap.position)
            && outcome.state.added_at == inc_snap.added_at
            && outcome.state.hlc == inc_snap.hlc;
        let is_clean = matches_incoming
            && existing.is_none_or(|ex| {
                ex.sync_seq <= since_seq && compare_hlc(&inc_snap.hlc, &ex.hlc).is_gt()
            });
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
            existing_memberships.insert(
                key,
                ExistingMembershipRow {
                    position: outcome.state.position,
                    added_at: outcome.state.added_at,
                    hlc: outcome.state.hlc,
                    sync_seq: since_seq.saturating_add(1),
                },
            );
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
            existing_memberships.insert(
                key,
                ExistingMembershipRow {
                    position: outcome.state.position,
                    added_at: outcome.state.added_at,
                    hlc: outcome.state.hlc,
                    sync_seq: since_seq.saturating_add(1),
                },
            );
        }
        Ok(is_clean)
    }

    pub(super) async fn merge_incoming_consumption_log_in_tx(
        tx: &mut WriteTx<'_>,
        logs: &[SyncConsumptionLogRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let log_entry_ids: Vec<String> =
            logs.iter().map(|log| log.entry_id.trim().to_owned()).collect();
        ctx.id_resolver.prefetch_live_ids_in_tx(tx.conn(), &log_entry_ids).await?;

        let mut prepared = Vec::with_capacity(logs.len());
        for log in logs {
            let raw_ent = log.entry_id.trim();
            let Some(entry_id) = ctx.id_resolver.resolve_live_in_tx(tx.conn(), raw_ent).await?
            else {
                continue;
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
            prepared.push((log, entry_id, log_hlc, resolved_id));
        }
        if prepared.is_empty() {
            return Ok(());
        }

        let log_tomb_keys: Vec<String> =
            prepared.iter().flat_map(|(_, _, _, rid)| rid.tombstone_keys.iter().cloned()).collect();
        let tombstones = Self::prefetch_tombstones_in_tx(
            tx.conn(),
            ActivityEntityType::ConsumptionLog,
            &log_tomb_keys,
        )
        .await?;

        let mut auto_log_ids: HashSet<String> = HashSet::new();
        let mut unique_log_ids: Vec<&str> = Vec::with_capacity(prepared.len());
        let mut existing_logs: HashMap<String, Option<(String, ConsumptionStatus, i64)>> =
            HashMap::with_capacity(prepared.len());
        for (_, entry_id, _, rid) in &prepared {
            if rid.is_auto_log || rid.log_id == deterministic_auto_consumption_log_id(entry_id) {
                auto_log_ids.insert(rid.log_id.clone());
            }
            if existing_logs.insert(rid.log_id.clone(), None).is_none() {
                unique_log_ids.push(rid.log_id.as_str());
            }
        }
        let existing_rows: Vec<(String, String, ConsumptionStatus, i64)> = fetch_chunked_by_ids(
            tx.conn(),
            &unique_log_ids,
            "SELECT id, hlc, status, sync_seq FROM consumption_log WHERE id IN (",
            ")",
        )
        .await?;
        for (id, hlc, status, sync_seq) in existing_rows {
            existing_logs.insert(id, Some((hlc, status, sync_seq)));
        }
        let mut cache = ConsumptionLogBatchCache {
            existing_logs,
            auto_log_ids,
            tombstones,
            tombstones_may_have_cleared: false,
        };

        for (log, entry_id, log_hlc, resolved_id) in prepared {
            let tomb_keys: Vec<&str> =
                resolved_id.tombstone_keys.iter().map(String::as_str).collect();
            if cache.check_tombstone_in_tx(tx.conn(), &tomb_keys, &log_hlc).await? {
                ctx.echo(|s| s.consumption_log.taint(resolved_id.log_id.clone()));
                continue;
            }
            Self::upsert_synced_consumption_log_in_tx(
                tx,
                &resolved_id.log_id,
                &entry_id,
                log,
                &log_hlc,
                &mut cache,
                ctx,
            )
            .await?;
        }
        Ok(())
    }

    async fn upsert_synced_consumption_log_in_tx(
        tx: &mut WriteTx<'_>,
        resolved_log_id: &str,
        entry_id: &str,
        log: &SyncConsumptionLogRecord,
        log_hlc: &str,
        cache: &mut ConsumptionLogBatchCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let safe_log_ts = clamp_incoming_upper_timestamp(log.ts, ctx.now);
        let clean_notes = log.notes.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let input_clean = log.entry_id == entry_id
            && log.id == resolved_log_id
            && !log.id.trim().is_empty()
            && !log.hlc.trim().is_empty()
            && log_hlc == log.hlc.trim()
            && safe_log_ts == log.ts
            && clean_notes == log.notes.as_deref();
        if let Some((ex_hlc, ex_status, ex_sync_seq)) =
            cache.get_existing_in_tx(tx.conn(), resolved_log_id).await?
        {
            if lww_incoming_wins(log_hlc, &ex_hlc) {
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
                cache.existing_logs.insert(
                    resolved_log_id.to_owned(),
                    Some((log_hlc.to_owned(), log.status, ctx.since_seq.saturating_add(1))),
                );
                if ex_status != ConsumptionStatus::Consumed
                    && log.status == ConsumptionStatus::Consumed
                {
                    CatalogRepo::promote_entry_consumed_side_effects_in_tx(
                        tx,
                        entry_id,
                        safe_log_ts,
                        ctx.now,
                        log_hlc,
                    )
                    .await?;
                    cache.on_consumed_parent_engagement(ctx, entry_id, resolved_log_id);
                }
                let is_clean = input_clean
                    && ex_sync_seq <= ctx.since_seq
                    && compare_hlc(log_hlc, &ex_hlc).is_gt();
                ctx.echo(|s| s.consumption_log.record(resolved_log_id.to_owned(), is_clean));
            } else {
                ctx.echo(|s| s.consumption_log.taint(resolved_log_id.to_owned()));
            }
            return Ok(());
        }

        let (saved_log_id, canon_id, inserted_new) = CatalogRepo::log_consumption_with_id_in_tx(
            tx,
            &crate::db::SyncedConsumptionLog {
                incoming_log_id: resolved_log_id,
                raw_entry_id: entry_id,
                status: log.status,
                notes: log.notes.as_deref(),
                event_ts: safe_log_ts,
                now: ctx.now,
                explicit_hlc: Some(log_hlc),
            },
        )
        .await?;
        let is_clean =
            input_clean && inserted_new && saved_log_id == resolved_log_id && canon_id == entry_id;
        if saved_log_id != resolved_log_id {
            ctx.echo(|s| s.consumption_log.taint(resolved_log_id.to_owned()));
        }
        ctx.echo(|s| s.consumption_log.record(saved_log_id.clone(), is_clean));
        if inserted_new {
            cache.existing_logs.insert(
                saved_log_id,
                Some((log_hlc.to_owned(), log.status, ctx.since_seq.saturating_add(1))),
            );
        } else {
            // Auto-log dedup or `ON CONFLICT` preserves `max_hlc(existing_hlc, sync_hlc)` in
            // SQLite; evict from cache so any later same-batch log targeting this ID reads the
            // true persisted `(hlc, status)`.
            cache.existing_logs.remove(&saved_log_id);
            cache.existing_logs.remove(resolved_log_id);
        }
        if log.status == ConsumptionStatus::Consumed {
            cache.on_consumed_parent_engagement(ctx, entry_id, resolved_log_id);
        }
        Ok(())
    }

    async fn prepare_incoming_comparisons_in_tx<'a>(
        tx: &mut SqliteConnection,
        comparisons: &'a [SyncComparisonRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<PreparedComparison<'a>>> {
        let comp_raw_ids: Vec<String> = comparisons
            .iter()
            .flat_map(|comp| {
                comp.scope_collection_id
                    .iter()
                    .map(|raw_s| {
                        canonicalize_legacy_want_collection_id(ctx.id_resolver.mapped(raw_s))
                            .to_owned()
                    })
                    .chain(comp.ordering.iter().flatten().cloned())
            })
            .collect();
        ctx.id_resolver.prefetch_live_ids_in_tx(tx, &comp_raw_ids).await?;

        let mut prepared = Vec::with_capacity(comparisons.len());
        for comp in comparisons {
            let raw_scope_opt =
                comp.scope_collection_id.as_deref().map(str::trim).filter(|s| !s.is_empty());
            let scope_id = match raw_scope_opt {
                Some(raw_s) => {
                    let mapped_s =
                        canonicalize_legacy_want_collection_id(ctx.id_resolver.mapped(raw_s))
                            .to_owned();
                    let Some(resolved) = ctx.id_resolver.resolve_live_in_tx(tx, &mapped_s).await?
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
            prepared.push(PreparedComparison {
                comp,
                scope_id,
                ord_json,
                comp_id,
                comp_hlc,
                was_rewritten,
            });
        }
        Ok(prepared)
    }

    pub(super) async fn merge_incoming_comparisons_in_tx(
        tx: &mut SqliteConnection,
        comparisons: &[SyncComparisonRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let prepared = Self::prepare_incoming_comparisons_in_tx(tx, comparisons, ctx).await?;
        if prepared.is_empty() {
            return Ok(());
        }

        let comp_tomb_keys: Vec<String> = prepared
            .iter()
            .flat_map(|p| {
                let raw_key =
                    if p.was_rewritten { p.comp.id.trim().to_owned() } else { String::new() };
                [p.comp_id.clone(), raw_key]
            })
            .collect();
        let mut comp_tombstones =
            Self::prefetch_tombstones_in_tx(tx, ActivityEntityType::Comparison, &comp_tomb_keys)
                .await?;

        for p in prepared {
            let comp_keys = if p.was_rewritten {
                [p.comp_id.as_str(), p.comp.id.trim()]
            } else {
                [p.comp_id.as_str(), ""]
            };
            if Self::check_and_clear_prefetched_tombstones_in_tx(
                tx,
                ActivityEntityType::Comparison,
                &mut comp_tombstones,
                &comp_keys,
                &p.comp_hlc,
            )
            .await?
            {
                ctx.echo(|s| s.comparisons.taint(p.comp_id.clone()));
                continue;
            }

            let safe_comp_ts = clamp_incoming_upper_timestamp(p.comp.ts, ctx.now);
            let safe_comp_created =
                clamp_incoming_timestamp(p.comp.created_at.unwrap_or(ctx.now), ctx.now);
            let res = sqlx::query(
                "INSERT OR IGNORE INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(&p.comp_id)
            .bind(safe_comp_ts)
            .bind(p.scope_id.as_deref())
            .bind(&p.ord_json)
            .bind(safe_comp_created)
            .bind(&p.comp_hlc)
            .execute(&mut *tx)
            .await?;
            let is_clean = !p.was_rewritten
                && p.scope_id == p.comp.scope_collection_id
                && p.comp.id == p.comp_id
                && !p.comp.id.trim().is_empty()
                && !p.comp.hlc.trim().is_empty()
                && p.comp_hlc == p.comp.hlc.trim()
                && safe_comp_ts == p.comp.ts
                && p.comp.created_at == Some(safe_comp_created)
                && res.rows_affected() == 1;
            ctx.echo(|s| s.comparisons.record(p.comp_id.clone(), is_clean));
        }
        Ok(())
    }

    async fn resolve_comparison_redirects_in_tx(
        tx: &mut SqliteConnection,
        ordering: &[Vec<String>],
        ctx: &mut MergeContext<'_>,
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
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if !generators.is_empty() {
            let gen_raw_ids: Vec<String> = generators
                .iter()
                .flat_map(|g| {
                    std::iter::once(g.collection_id.clone()).chain(g.current_entry_id.clone())
                })
                .collect();
            ctx.id_resolver.prefetch_live_ids_in_tx(tx.conn(), &gen_raw_ids).await?;
        }
        for inc in generators {
            Self::merge_single_generator_in_tx(tx, inc, ctx).await?;
        }
        Self::advance_stale_local_generators_in_tx(tx, ctx).await
    }

    async fn merge_single_generator_in_tx(
        tx: &mut WriteTx<'_>,
        inc: &SyncCollectionGeneratorRecord,
        ctx: &mut MergeContext<'_>,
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
            ctx.echo(|s| s.collection_generators.taint(col_id.clone()));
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
            ctx.echo(|s| s.collection_generators.taint(col_id.clone()));
            return Ok(());
        }

        let local_gen: Option<ExistingGeneratorRow> = sqlx::query_as(
            "SELECT enabled, current_entry_id, drawn_at, updated_at, hlc, sync_seq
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
        let reconcile_mutated = Self::reconcile_generator_target_in_tx(
            tx,
            &col_id,
            &mut target,
            &mut ctx.id_resolver,
            ctx.now,
        )
        .await?;
        let is_clean = is_clean_generator_echo(
            inc,
            &col_id,
            &inc_snap,
            &target,
            reconcile_mutated,
            local_gen.as_ref(),
            ctx.since_seq,
        );
        Self::persist_generator_target_in_tx(tx, &col_id, local_gen.as_ref(), &target, ctx.now)
            .await?;
        ctx.echo(|s| s.collection_generators.record(col_id.clone(), is_clean));
        Ok(())
    }

    async fn persist_generator_target_in_tx(
        tx: &mut WriteTx<'_>,
        col_id: &str,
        local_gen: Option<&ExistingGeneratorRow>,
        target: &GeneratorTargetState,
        now: UtcDateTime,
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
                    local.updated_at.saturating_add(SignedDuration::from_millis(1))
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
        id_resolver: &mut super::IdResolver,
        now: UtcDateTime,
    ) -> Result<bool> {
        let now_ms = now.timestamp_millis();
        let mut mutated = false;
        if let Some(ref cur_id) = target.current_entry_id {
            if let Some(canon_entry_id) = id_resolver.follow_db_id_in_tx(tx.conn(), cur_id).await? {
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
                    mutated = true;
                } else if canon_entry_id.as_str() != cur_id.as_str() {
                    target.current_entry_id = Some(canon_entry_id);
                    target.updated_at = now;
                    target.hlc = tx.next_hlc_at(now_ms).await?;
                    mutated = true;
                }
            } else {
                target.current_entry_id = None;
                target.drawn_at = None;
                target.updated_at = now;
                target.hlc = tx.next_hlc_at(now_ms).await?;
                mutated = true;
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
                mutated = true;
            } else if target.drawn_at.is_some() {
                target.drawn_at = None;
                target.updated_at = now;
                target.hlc = tx.next_hlc_at(now_ms).await?;
                mutated = true;
            }
        }
        Ok(mutated)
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
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let now = ctx.now;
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
                ctx.echo(|s| s.collection_generators.taint(row.collection_id.clone()));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use roche_core::UtcDateTime;
    use roche_core::{
        hlc::HlcTimestamp,
        identity::{
            deterministic_auto_consumption_log_id, deterministic_comparison_id,
            deterministic_title_entry_id,
        },
    };

    use super::{MergeContext, SyncComparisonRecord, SyncConsumptionLogRecord, SyncRepo};
    use crate::db::{ActivityEntityType, ConsumptionStatus, Db};

    fn hlc(wall_ms: i64, counter: u16, node: &str) -> String {
        HlcTimestamp::new(wall_ms, counter, node).encode()
    }

    #[tokio::test]
    async fn auto_log_dedup_does_not_downgrade_cached_hlc_in_same_batch() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        let hlc_low = hlc(now_ms - 30_000, 1, "peer-a");
        let hlc_mid = hlc(now_ms - 15_000, 1, "peer-a");
        let hlc_high = hlc(now_ms - 5_000, 1, "server");

        {
            let mut tx = db.begin_write().await.unwrap();
            sqlx::query(
                "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
                 VALUES ('e-dedup', 'book', 'Test Book', ?, ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&hlc_low)
            .execute(tx.conn())
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
                 VALUES ('manual-log-1', 'e-dedup', ?, 'consumed', 'original notes', ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&hlc_high)
            .execute(tx.conn())
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        let logs = vec![
            // L1: auto-log with older HLC dedups onto existing `manual-log-1` (`inserted_new=false`).
            SyncConsumptionLogRecord {
                id: deterministic_auto_consumption_log_id("e-dedup"),
                entry_id: "e-dedup".to_owned(),
                ts: now,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(now),
                hlc: hlc_low,
            },
            // L2: mid HLC (< hlc_high) targeting `manual-log-1` must NOT downgrade it!
            SyncConsumptionLogRecord {
                id: "manual-log-1".to_owned(),
                entry_id: "e-dedup".to_owned(),
                ts: now,
                status: ConsumptionStatus::Started,
                notes: Some("downgraded".to_owned()),
                created_at: Some(now),
                hlc: hlc_mid,
            },
        ];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_consumption_log_in_tx(&mut tx, &logs, &mut ctx).await.unwrap();
        tx.commit().await.unwrap();

        let (status, notes, stored_hlc): (ConsumptionStatus, Option<String>, String) =
            sqlx::query_as(
                "SELECT status, notes, hlc FROM consumption_log WHERE id = 'manual-log-1'",
            )
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(status, ConsumptionStatus::Consumed);
        assert_eq!(notes.as_deref(), Some("original notes"));
        assert_eq!(stored_hlc, hlc_high);
    }

    #[tokio::test]
    async fn parent_auto_log_and_cleared_tombstone_stay_coherent_in_same_batch() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        let hlc_seed = hlc(now_ms - 60_000, 1, "server");
        let hlc_ep = hlc(now_ms - 10_000, 1, "peer-a");
        // Tombstone HLC > hlc_parent_edit so a stale prefetched tombstone would wrongly suppress L2
        // if we didn't notice L1's `ensure_once_consumed_in_tx` cleared it in SQLite.
        let hlc_parent_edit = hlc(now_ms + 2_000, 1, "peer-a");
        let hlc_tomb = hlc(now_ms + 5_000, 1, "peer-other");
        let parent_auto_id = deterministic_auto_consumption_log_id("pod-parent");

        {
            let mut tx = db.begin_write().await.unwrap();
            sqlx::query(
                "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
                 VALUES ('pod-parent', 'podcast', 'Great Podcast', ?, ?, ?),
                        ('ep-child', 'podcast_episode', 'Episode 1', ?, ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&hlc_seed)
            .bind(now)
            .bind(now)
            .bind(&hlc_seed)
            .execute(tx.conn())
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES ('pod-parent', 'ep-child', ?, ?)",
            )
            .bind(now)
            .bind(&hlc_seed)
            .execute(tx.conn())
            .await
            .unwrap();
            SyncRepo::record_tombstone_with_hlc(
                tx.conn(),
                ActivityEntityType::ConsumptionLog,
                &parent_auto_id,
                now,
                &hlc_tomb,
            )
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        let logs = vec![
            // L1 consumes child episode -> engages `pod-parent`, inserts `parent_auto_id`, and
            // clears its tombstone in SQLite.
            SyncConsumptionLogRecord {
                id: "ep-consumed-1".to_owned(),
                entry_id: "ep-child".to_owned(),
                ts: now,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(now),
                hlc: hlc_ep,
            },
            // L2 updates `parent_auto_id` with newer HLC (`hlc_parent_edit` > L1's minted HLC)
            // changing status & notes; must neither be suppressed by the cleared tombstone nor hit
            // a stale negative cache entry in `existing_logs`.
            SyncConsumptionLogRecord {
                id: parent_auto_id.clone(),
                entry_id: "pod-parent".to_owned(),
                ts: now,
                status: ConsumptionStatus::Abandoned,
                notes: Some("edited parent".to_owned()),
                created_at: Some(now),
                hlc: hlc_parent_edit.clone(),
            },
        ];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_consumption_log_in_tx(&mut tx, &logs, &mut ctx).await.unwrap();
        tx.commit().await.unwrap();

        let (status, notes, stored_hlc): (ConsumptionStatus, Option<String>, String) =
            sqlx::query_as("SELECT status, notes, hlc FROM consumption_log WHERE id = ?")
                .bind(&parent_auto_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(status, ConsumptionStatus::Abandoned);
        assert_eq!(notes.as_deref(), Some("edited parent"));
        assert_eq!(stored_hlc, hlc_parent_edit);
    }

    #[tokio::test]
    async fn consumed_album_artist_synthesis_invalidates_negative_id_cache_for_comparisons() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let hlc_val = hlc(now.timestamp_millis(), 1, "peer-a");
        let artist_id = deterministic_title_entry_id("artist", "bill evans");

        {
            let mut tx = db.begin_write().await.unwrap();
            sqlx::query(
                "INSERT INTO entries (id, kind, title, creators_json, created_at, updated_at, hlc)
                 VALUES ('alb-evans', 'album', 'Sunday at the Village Vanguard', '[\"Bill Evans\"]', ?, ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&hlc_val)
            .execute(tx.conn())
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        let logs = vec![SyncConsumptionLogRecord {
            id: "log-alb-evans".to_owned(),
            entry_id: "alb-evans".to_owned(),
            ts: now,
            status: ConsumptionStatus::Consumed,
            notes: None,
            created_at: Some(now),
            hlc: hlc_val.clone(),
        }];
        let ordering = vec![vec![artist_id.clone()], vec!["alb-evans".to_owned()]];
        let comp_id = deterministic_comparison_id(None, now.timestamp_millis(), &ordering);
        let comparisons = vec![SyncComparisonRecord {
            id: comp_id.clone(),
            ts: now,
            scope_collection_id: None,
            ordering: ordering.clone(),
            created_at: Some(now),
            hlc: hlc_val,
        }];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        // Populate negative cache entry for `artist_id -> None` before consumption synthesis.
        assert_eq!(ctx.id_resolver.resolve_live_in_tx(tx.conn(), &artist_id).await.unwrap(), None);
        SyncRepo::merge_incoming_consumption_log_in_tx(&mut tx, &logs, &mut ctx).await.unwrap();
        SyncRepo::merge_incoming_comparisons_in_tx(tx.conn(), &comparisons, &mut ctx)
            .await
            .unwrap();
        tx.commit().await.unwrap();

        let stored_ord: String =
            sqlx::query_scalar("SELECT ordering_json FROM comparisons WHERE id = ?")
                .bind(&comp_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        let parsed: Vec<Vec<String>> = serde_json::from_str(&stored_ord).unwrap();
        assert_eq!(parsed, ordering);
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn legacy_want_specs_delta_memberships_comparisons_and_tombstones_canonicalize_to_queue()
    {
        use roche_core::identity::{
            WANT_TO_READ_COLLECTION_ID, WANT_TO_READ_TITLE, collection_entry_natural_key,
            deterministic_system_collection_id,
        };

        use crate::db::{
            CollectionRole, EntryKind, PeerSyncRequest, SyncCollectionEntryRecord,
            SyncCollectionSpec, SyncEntryRecord, SyncTombstone,
        };

        let make_entry =
            |id: String,
             kind: EntryKind,
             title: &str,
             now: UtcDateTime,
             hlc_val: &str,
             collection_spec: Option<SyncCollectionSpec>| SyncEntryRecord {
                id,
                kind,
                title: title.to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_val.to_owned(),
                content: None,
                state: None,
                collection_spec,
                feed_source: None,
            };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        let hlc_1 = hlc(now_ms - 20_000, 1, "legacy-peer");
        let hlc_2 = hlc(now_ms - 10_000, 1, "legacy-peer");
        let hlc_3 = hlc(now_ms - 5_000, 1, "legacy-peer");

        let want_videos_id = deterministic_system_collection_id("want:videos");
        let want_movies_id = deterministic_system_collection_id("want:movies");
        let want_custom_id = deterministic_system_collection_id("want:weekend_watch");

        // 1. Legacy peer sends split want collection specs (`want:videos`, `want:weekend_watch`)
        //    AND an outdated `"Want to Read"` title for canonical Queue.
        let batch1 = PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            entries: vec![
                make_entry(
                    WANT_TO_READ_COLLECTION_ID.to_owned(),
                    EntryKind::Collection,
                    "Want to Read",
                    now,
                    &hlc_2,
                    Some(SyncCollectionSpec {
                        slug: Some("want:read".to_owned()),
                        role: CollectionRole::Want,
                        rule_json: None,
                        color: None,
                    }),
                ),
                make_entry(
                    want_videos_id.clone(),
                    EntryKind::Collection,
                    "Want: Videos",
                    now,
                    &hlc_2,
                    Some(SyncCollectionSpec {
                        slug: Some("want:videos".to_owned()),
                        role: CollectionRole::Want,
                        rule_json: None,
                        color: None,
                    }),
                ),
                make_entry(
                    want_custom_id.clone(),
                    EntryKind::Collection,
                    "Weekend Watch",
                    now,
                    &hlc_2,
                    Some(SyncCollectionSpec {
                        slug: Some("want:weekend_watch".to_owned()),
                        role: CollectionRole::Want,
                        rule_json: None,
                        color: None,
                    }),
                ),
                make_entry(
                    "sync-vid-1".to_owned(),
                    EntryKind::Video,
                    "Talk One",
                    now,
                    &hlc_1,
                    None,
                ),
                make_entry("sync-mov-1".to_owned(), EntryKind::Movie, "Solaris", now, &hlc_1, None),
                make_entry("sync-mov-2".to_owned(), EntryKind::Movie, "Stalker", now, &hlc_1, None),
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: want_custom_id.clone(),
                entry_id: "sync-vid-1".to_owned(),
                position: None,
                added_at: now,
                hlc: hlc_2.clone(),
            }],
            ..Default::default()
        };
        db.sync().merge_peer_state(&batch1).await.unwrap();

        // No split want rows created, title stays `"Queue"`, and custom want membership folded in.
        let want_specs: Vec<(String, String)> = sqlx::query_as(
            "SELECT cs.collection_id, e.title
             FROM collection_specs cs
             JOIN entries e ON e.id = cs.collection_id
             WHERE cs.collection_role = 'want'",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(
            want_specs,
            vec![(WANT_TO_READ_COLLECTION_ID.to_owned(), WANT_TO_READ_TITLE.to_owned())]
        );

        // 2. Delta-only batch (NO specs!) with memberships & comparison targeting legacy `want:movies`.
        let ordering = vec![vec!["sync-mov-1".to_owned()], vec!["sync-mov-2".to_owned()]];
        let legacy_comp_id = deterministic_comparison_id(Some(&want_movies_id), now_ms, &ordering);
        let expected_comp_id =
            deterministic_comparison_id(Some(WANT_TO_READ_COLLECTION_ID), now_ms, &ordering);
        let delta_batch = PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            collection_entries: vec![
                SyncCollectionEntryRecord {
                    collection_id: want_movies_id.clone(),
                    entry_id: "sync-mov-1".to_owned(),
                    position: Some(1.0),
                    added_at: now,
                    hlc: hlc_2.clone(),
                },
                SyncCollectionEntryRecord {
                    collection_id: want_movies_id.clone(),
                    entry_id: "sync-mov-2".to_owned(),
                    position: Some(2.0),
                    added_at: now,
                    hlc: hlc_2.clone(),
                },
            ],
            comparisons: vec![SyncComparisonRecord {
                id: legacy_comp_id,
                ts: now,
                scope_collection_id: Some(want_movies_id.clone()),
                ordering: ordering.clone(),
                created_at: Some(now),
                hlc: hlc_2.clone(),
            }],
            ..Default::default()
        };
        db.sync().merge_peer_state(&delta_batch).await.unwrap();

        let queue_members: Vec<String> = sqlx::query_scalar(
            "SELECT entry_id FROM collection_entries WHERE collection_id = ? ORDER BY entry_id ASC",
        )
        .bind(WANT_TO_READ_COLLECTION_ID)
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(queue_members, vec!["sync-mov-1", "sync-mov-2", "sync-vid-1"]);

        let stored_comp: (String, Option<String>) =
            sqlx::query_as("SELECT id, scope_collection_id FROM comparisons LIMIT 1")
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(stored_comp, (expected_comp_id, Some(WANT_TO_READ_COLLECTION_ID.to_owned())));

        // 3. Incoming legacy `want:videos` tombstone with OLDER HLC is ignored; NEWER HLC deletes
        //    the canonical Queue membership and records the canonical tombstone key.
        let older_tomb_batch = PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::CollectionEntry,
                natural_key: collection_entry_natural_key(&want_videos_id, "sync-vid-1"),
                deleted_at: now,
                hlc: hlc_1,
            }],
            ..Default::default()
        };
        db.sync().merge_peer_state(&older_tomb_batch).await.unwrap();
        let still_there: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = 'sync-vid-1'",
        )
        .bind(WANT_TO_READ_COLLECTION_ID)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(still_there.is_some(), "older legacy tombstone must not delete newer Queue member");

        let newer_tomb_batch = PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            tombstones: vec![
                SyncTombstone {
                    entity_type: ActivityEntityType::CollectionEntry,
                    natural_key: collection_entry_natural_key(&want_videos_id, "sync-vid-1"),
                    deleted_at: now,
                    hlc: hlc_3.clone(),
                },
                SyncTombstone {
                    entity_type: ActivityEntityType::Entry,
                    natural_key: want_videos_id.clone(),
                    deleted_at: now,
                    hlc: hlc_3,
                },
            ],
            ..Default::default()
        };
        db.sync().merge_peer_state(&newer_tomb_batch).await.unwrap();
        let deleted: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = 'sync-vid-1'",
        )
        .bind(WANT_TO_READ_COLLECTION_ID)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(deleted.is_none(), "newer legacy tombstone must remove canonical Queue member");
        let canon_tomb_key = collection_entry_natural_key(WANT_TO_READ_COLLECTION_ID, "sync-vid-1");
        let has_canon_tomb: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&canon_tomb_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(has_canon_tomb.is_some(), "tombstone must persist under canonical Queue key");
        let queue_still_exists: Option<String> =
            sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
                .bind(WANT_TO_READ_COLLECTION_ID)
                .fetch_optional(db.pool())
                .await
                .unwrap();
        assert_eq!(queue_still_exists.as_deref(), Some(WANT_TO_READ_TITLE));
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn legacy_want_rewrites_are_not_echo_skipped_and_pending_merge_canonicalizes_target() {
        use roche_core::identity::{
            WANT_TO_READ_COLLECTION_ID, collection_entry_natural_key,
            deterministic_system_collection_id,
        };

        use crate::db::{
            EntryKind, PeerSyncRequest, SyncCollectionEntryRecord, SyncEntryRecord, SyncTombstone,
        };

        let make_entry = |id: &str,
                          kind: EntryKind,
                          title: &str,
                          merged_into_id: Option<String>,
                          now: UtcDateTime,
                          hlc_val: &str| SyncEntryRecord {
            id: id.to_owned(),
            kind,
            title: title.to_owned(),
            creators: Vec::new(),
            url: None,
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: Vec::new(),
            merged_into_id,
            created_at: Some(now),
            updated_at: Some(now),
            hlc: hlc_val.to_owned(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        let hlc_1 = hlc(now_ms - 30_000, 1, "legacy-echo-peer");
        let hlc_2 = hlc(now_ms - 20_000, 1, "legacy-echo-peer");
        let hlc_3 = hlc(now_ms - 10_000, 1, "legacy-echo-peer");
        let want_videos_id = deterministic_system_collection_id("want:videos");
        let want_movies_id = deterministic_system_collection_id("want:movies");

        // Initial seed sync so peer establishes `since_seq > 0` (enabling `omit_unchanged_echo`).
        let seed_req = PeerSyncRequest {
            peer_id: "legacy-echo-peer".to_owned(),
            entries: vec![
                make_entry("echo-m1", EntryKind::Movie, "Movie A", None, now, &hlc_1),
                make_entry("echo-m2", EntryKind::Movie, "Movie B", None, now, &hlc_1),
                make_entry("echo-v1", EntryKind::Video, "Video A", None, now, &hlc_1),
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: WANT_TO_READ_COLLECTION_ID.to_owned(),
                entry_id: "echo-v1".to_owned(),
                position: None,
                added_at: now,
                hlc: hlc_1.clone(),
            }],
            ..Default::default()
        };
        let (seed_resp, _) = db.sync().merge_peer_state(&seed_req).await.unwrap();
        assert!(seed_resp.sync_seq > 0);

        // Delta sync with `omit_unchanged_echo = true` and `since_seq = seed_resp.sync_seq`:
        // 1. Legacy membership (`want:videos` -> Queue)
        // 2. Legacy comparison (`want:movies` -> Queue, recomputed ID)
        // 3. Legacy tombstone (`want:videos\0echo-v1` -> `WANT_TO_READ_COLLECTION_ID\0echo-v1`)
        // 4. Delta-only pending merge redirect (`dup-want-col` -> `want:videos` -> Queue)
        let ordering = vec![vec!["echo-m1".to_owned()], vec!["echo-m2".to_owned()]];
        let legacy_comp_id = deterministic_comparison_id(Some(&want_movies_id), now_ms, &ordering);
        let expected_comp_id =
            deterministic_comparison_id(Some(WANT_TO_READ_COLLECTION_ID), now_ms, &ordering);
        let delta_req = PeerSyncRequest {
            peer_id: "legacy-echo-peer".to_owned(),
            since_seq: seed_resp.sync_seq,
            omit_unchanged_echo: true,
            entries: vec![make_entry(
                "dup-want-col",
                EntryKind::Collection,
                "Old Custom Want",
                Some(want_videos_id.clone()),
                now,
                &hlc_2,
            )],
            collection_entries: vec![
                SyncCollectionEntryRecord {
                    collection_id: want_videos_id.clone(),
                    entry_id: "echo-m1".to_owned(),
                    position: None,
                    added_at: now,
                    hlc: hlc_2.clone(),
                },
                SyncCollectionEntryRecord {
                    collection_id: want_movies_id.clone(),
                    entry_id: "echo-m2".to_owned(),
                    position: None,
                    added_at: now,
                    hlc: hlc_2.clone(),
                },
            ],
            comparisons: vec![SyncComparisonRecord {
                id: legacy_comp_id,
                ts: now,
                scope_collection_id: Some(want_movies_id.clone()),
                ordering: ordering.clone(),
                created_at: Some(now),
                hlc: hlc_2.clone(),
            }],
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::CollectionEntry,
                natural_key: collection_entry_natural_key(&want_videos_id, "echo-v1"),
                deleted_at: now,
                hlc: hlc_3,
            }],
            ..Default::default()
        };

        let (resp, _) = db.sync().merge_peer_state(&delta_req).await.unwrap();

        // Rewritten memberships MUST be echoed back under `WANT_TO_READ_COLLECTION_ID`.
        assert!(
            resp.collection_entries.iter().any(|ce| {
                ce.collection_id == WANT_TO_READ_COLLECTION_ID && ce.entry_id == "echo-m1"
            }),
            "rewritten legacy want membership must NOT be echo-skipped"
        );
        assert!(
            resp.collection_entries.iter().any(|ce| {
                ce.collection_id == WANT_TO_READ_COLLECTION_ID && ce.entry_id == "echo-m2"
            }),
            "rewritten legacy want:movies membership must NOT be echo-skipped"
        );
        // Rewritten comparison MUST be echoed back under canonical ID & Queue scope.
        assert!(
            resp.comparisons.iter().any(|c| {
                c.id == expected_comp_id
                    && c.scope_collection_id.as_deref() == Some(WANT_TO_READ_COLLECTION_ID)
            }),
            "rewritten legacy want comparison must NOT be echo-skipped"
        );
        // Rewritten tombstone MUST be echoed back under canonical Queue key.
        let expected_tomb_key = collection_entry_natural_key(WANT_TO_READ_COLLECTION_ID, "echo-v1");
        assert!(
            resp.tombstones.iter().any(|t| {
                t.entity_type == ActivityEntityType::CollectionEntry
                    && t.natural_key == expected_tomb_key
            }),
            "rewritten legacy want tombstone must NOT be echo-skipped"
        );
        // Pending merge targeting legacy `want:videos` resolved to canonical Queue.
        let merged_target: Option<String> =
            sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'dup-want-col'")
                .fetch_optional(db.pool())
                .await
                .unwrap()
                .flatten();
        assert_eq!(merged_target.as_deref(), Some(WANT_TO_READ_COLLECTION_ID));
    }
}
