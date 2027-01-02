use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        EditMergeAuthority, extract_entry_edited_hlc_from_value, is_pure_inbox_record,
        is_reserved_sync_ident_scheme, merge_entry_metadata_json, tombstone_beats_record,
    },
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_opt, clamp_incoming_upper_timestamp,
        max_hlc, resolve_or_synthesize_hlc,
    },
    identity::{
        canonicalize_sync_url, deterministic_entity_uuid, deterministic_item_id,
        is_protected_system_collection_id, item_natural_key,
    },
    identity_norm::choose_deterministic_entry_id,
};
use sqlx::SqliteConnection;

use super::{
    super::{
        super::{
            SyncRepo,
            models::{
                InsertedItemCandidate, PreparedSyncEntry, SyncCollectionEntryRecord,
                SyncEntryRecord,
            },
        },
        CachedIdLookup, IdResolver, MergeContext,
    },
    ExistingEntryRow, Pass1bItem, SharedUrlPolicy, WorkMergeTarget, is_dedup_container_kind,
    metadata_json_matches_incoming, normalize_new_entry_identifiers,
    pass1b_cache::Pass1bCache,
    work_reconcile::ContentMergePolicy,
};
use crate::db::{
    ActivityEntityType, CatalogRepo, DbResult as Result, EntryIdentifier, EntryKind, InboxState,
    PollItemCandidate, UpsertEntryInput, WriteTx,
    entries_core::{self, EntryInsertParams},
};

#[expect(clippy::struct_excessive_bools)]
struct WorkUpsertOutcome {
    target_id: String,
    was_created_new: bool,
    db_created_new: bool,
    incoming_won_entry_hlc: bool,
    authority: EditMergeAuthority,
    entry_row_clean: bool,
}

fn incoming_insert_authority(metadata: Option<&serde_json::Value>) -> EditMergeAuthority {
    if extract_entry_edited_hlc_from_value(metadata).is_some() {
        EditMergeAuthority::IncomingEdit
    } else {
        EditMergeAuthority::Unedited
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ItemTombstoneAction {
    Allow,
    SuppressPayload,
    SkipEntry,
}

struct DirectInsertWorkParams<'a> {
    det_id: &'a str,
    prep: &'a PreparedSyncEntry,
    target: &'a WorkMergeTarget<'a>,
    clean_creators: &'a [String],
    clean_url: Option<&'a str>,
    normalized_idents: &'a [EntryIdentifier],
    url_match_key: Option<&'a str>,
    clamped_updated: UtcDateTime,
    clamped_created: Option<UtcDateTime>,
    clamped_published: Option<UtcDateTime>,
    cached_sync_seq: i64,
}

impl SyncRepo<'_> {
    pub(super) async fn merge_pass_1b_entries_in_tx(
        tx: &mut WriteTx<'_>,
        entries: &[PreparedSyncEntry],
        incoming_parent_feed: &HashMap<&str, &str>,
        feed_url_by_id: &HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<InsertedItemCandidate>> {
        let work_items = Self::prepare_pass_1b_items_in_tx(
            tx.conn(),
            entries,
            incoming_parent_feed,
            feed_url_by_id,
            ctx,
        )
        .await?;
        if work_items.is_empty() {
            return Ok(Vec::new());
        }
        let mut cache =
            Pass1bCache::prefetch_in_tx(tx.conn(), &work_items, feed_url_by_id, ctx).await?;
        let mut inserted_candidates = Vec::new();
        for item in &work_items {
            if let Some(cand) =
                Self::merge_single_work_or_item_in_tx(tx, item, &mut cache, ctx).await?
            {
                inserted_candidates.push(cand);
            }
        }
        Ok(inserted_candidates)
    }

    async fn prepare_pass_1b_items_in_tx<'a>(
        conn: &mut SqliteConnection,
        entries: &'a [PreparedSyncEntry],
        incoming_parent_feed: &HashMap<&str, &str>,
        feed_url_by_id: &HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<Pass1bItem<'a>>> {
        let mut drafts: Vec<(&'a PreparedSyncEntry, &'a str)> = Vec::new();
        for prep in entries {
            let rec = &prep.record;
            if rec.merged_into_id.as_deref().is_some_and(|s| !s.trim().is_empty())
                || rec.feed_source.is_some()
                || rec.collection_spec.is_some()
                || rec.kind == EntryKind::Collection
            {
                continue;
            }
            let clean_title = rec.title.trim();
            let final_title = if clean_title.is_empty() {
                rec.url.as_deref().map_or("", str::trim)
            } else {
                clean_title
            };
            if final_title.is_empty() {
                continue;
            }
            drafts.push((prep, final_title));
        }
        if drafts.is_empty() {
            return Ok(Vec::new());
        }

        let feed_guid_feed_ids: Vec<String> = drafts
            .iter()
            .flat_map(|(prep, _)| prep.record.identifiers.iter())
            .filter(|ident| {
                crate::db::normalize_identifier_scheme(&ident.scheme)
                    == roche_core::identity::SCHEME_FEED_GUID
            })
            .filter_map(|ident| {
                ident.value.split_once(':').map(|(raw_feed_id, _)| raw_feed_id.to_owned())
            })
            .collect();
        if !feed_guid_feed_ids.is_empty() {
            ctx.id_resolver.prefetch_live_ids_in_tx(conn, &feed_guid_feed_ids).await?;
        }

        let mut work_items: Vec<Pass1bItem<'a>> = Vec::with_capacity(drafts.len());
        let mut initial_db_ids: Vec<String> = Vec::with_capacity(drafts.len() * 2);
        for (prep, final_title) in drafts {
            let rec = &prep.record;
            let (entry_hlc, state_hlc_opt) = resolve_work_hlcs(rec, ctx);
            let resolved_feed_url =
                resolve_parent_feed_url(rec.id.trim(), incoming_parent_feed, feed_url_by_id, ctx);
            let is_active_inbox = rec.state.as_ref().is_some_and(|s| {
                matches!(s.inbox_state, InboxState::Unread | InboxState::Dismissed)
            });
            let (work_idents, feed_guid_remapped) =
                build_work_identifiers_in_tx(conn, prep, &mut ctx.id_resolver).await?;
            let omit_shared_url =
                entries_core::should_preserve_omitted_url_identity(rec.kind, &work_idents);
            let det_inbox_id = (!omit_shared_url)
                .then(|| {
                    prep.canon_url
                        .as_deref()
                        .map(|u| deterministic_item_id(resolved_feed_url.as_deref(), u))
                })
                .flatten();
            let url_match_key = (!omit_shared_url)
                .then(|| {
                    prep.canon_url
                        .as_deref()
                        .and_then(roche_core::identity::canonicalize_url_match_key)
                })
                .flatten();
            let rec_id = rec.id.trim();
            if !rec_id.is_empty() {
                initial_db_ids.push(rec_id.to_owned());
            }
            if let Some(ref det_id) = det_inbox_id {
                initial_db_ids.push(det_id.clone());
            }
            work_items.push(Pass1bItem {
                prep,
                final_title,
                entry_hlc,
                state_hlc_opt,
                resolved_feed_url,
                det_inbox_id,
                url_match_key,
                is_active_inbox,
                shared_url_policy: if omit_shared_url {
                    SharedUrlPolicy::OmittedUrlIdentity
                } else {
                    SharedUrlPolicy::Normal
                },
                work_idents,
                feed_guid_remapped,
            });
        }

        mark_shared_podcast_url_tombstone_skips_in_tx(conn, &mut work_items).await?;
        ctx.id_resolver.prefetch_db_ids_in_tx(conn, &initial_db_ids).await?;
        Ok(work_items)
    }

    async fn merge_single_work_or_item_in_tx(
        tx: &mut WriteTx<'_>,
        item: &Pass1bItem<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<InsertedItemCandidate>> {
        let prep = item.prep;
        let rec = &prep.record;
        let rec_id = rec.id.trim();
        if !rec_id.is_empty() {
            let suppressed = if cache.prefetched_entry_tombstone_keys.contains(rec_id) {
                Self::check_and_clear_prefetched_tombstones_in_tx(
                    tx.conn(),
                    ActivityEntityType::Entry,
                    &mut cache.entry_tombstones,
                    &[rec_id],
                    &item.entry_hlc,
                )
                .await?
            } else {
                Self::check_and_clear_tombstone_in_tx(
                    tx.conn(),
                    ActivityEntityType::Entry,
                    rec_id,
                    &item.entry_hlc,
                )
                .await?
            };
            if suppressed {
                ctx.echo(|s| s.entries.taint(rec_id.to_owned()));
                return Ok(None);
            }
        }

        let tombstone_action =
            Self::check_item_tombstone_suppression_in_tx(tx.conn(), item, ctx).await?;
        if tombstone_action == ItemTombstoneAction::SkipEntry {
            if !rec_id.is_empty() {
                ctx.echo(|s| s.entries.taint(rec_id.to_owned()));
            }
            return Ok(None);
        }
        let suppress_payload = tombstone_action == ItemTombstoneAction::SuppressPayload;
        let target = WorkMergeTarget {
            target_kind: rec.kind,
            final_title: item.final_title,
            entry_hlc: &item.entry_hlc,
            peer_id: ctx.peer_id,
            now: ctx.now,
        };
        let Some(outcome) =
            Self::upsert_or_merge_work_entry_in_tx(tx, item, &target, cache, ctx).await?
        else {
            if !rec_id.is_empty() {
                ctx.echo(|s| s.entries.taint(rec_id.to_owned()));
            }
            return Ok(None);
        };
        ctx.id_resolver.record(&rec.id, &outcome.target_id);

        let content_clean = if suppress_payload {
            false
        } else {
            Self::merge_entry_content_in_tx(
                tx.conn(),
                &outcome.target_id,
                prep,
                ContentMergePolicy {
                    incoming_won_entry_hlc: outcome.incoming_won_entry_hlc,
                    authority: outcome.authority,
                    db_created_new: outcome.db_created_new,
                },
                ctx.now,
                cache,
            )
            .await?
        };
        let (was_new_inbox_item, state_clean) = if let Some(st) =
            (!suppress_payload).then_some(rec.state.as_ref()).flatten()
        {
            let st_hlc = item.state_hlc_opt.as_deref().unwrap_or(item.entry_hlc.as_str());
            Self::merge_entry_state_in_tx(tx.conn(), &outcome.target_id, st, st_hlc, ctx.now, cache)
                .await?
        } else {
            (false, !suppress_payload)
        };

        let is_clean = !suppress_payload && outcome.entry_row_clean && content_clean && state_clean;
        ctx.echo(|s| s.entries.record(outcome.target_id.clone(), is_clean));

        Ok(build_inserted_item_candidate(
            prep,
            outcome.target_id,
            item.final_title,
            was_new_inbox_item,
            outcome.was_created_new,
        ))
    }

    async fn upsert_or_merge_work_entry_in_tx(
        tx: &mut WriteTx<'_>,
        item: &Pass1bItem<'_>,
        target: &WorkMergeTarget<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<WorkUpsertOutcome>> {
        let rec = &item.prep.record;
        let rec_id = rec.id.trim();
        let clean_url = rec.url.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let creators_unmodified = rec.creators.iter().all(|c| {
            let t = c.trim();
            !t.is_empty() && t == c
        });
        let metadata_is_clean_obj = rec.metadata.as_ref().is_none_or(serde_json::Value::is_object);
        let idents_unmodified = rec.identifiers.iter().all(|i| {
            let scheme = crate::db::normalize_identifier_scheme(&i.scheme);
            let val = crate::db::normalize_identifier_value(rec.kind, &scheme, &i.value);
            !scheme.is_empty()
                && !val.is_empty()
                && !is_reserved_sync_ident_scheme(&scheme)
                && scheme == i.scheme
                && val == i.value
        }) && !item.feed_guid_remapped;
        let base_input_clean = !item.prep.server_modified
            && !rec_id.is_empty()
            && !rec.hlc.trim().is_empty()
            && item.entry_hlc == rec.hlc.trim()
            && item.final_title == rec.title
            && rec.url.as_deref() == clean_url
            && creators_unmodified
            && metadata_is_clean_obj
            && idents_unmodified;

        let pre_matched_id =
            Self::resolve_existing_work_or_item_id_in_tx(tx.conn(), item, cache, ctx).await?;
        if let Some(existing_id) = pre_matched_id {
            if Self::is_immutable_or_collection_target_in_tx(tx.conn(), &existing_id, cache).await?
            {
                ctx.echo(|s| s.entries.taint(existing_id.clone()));
                return Ok(None);
            }
            let (incoming_won_entry_hlc, authority, merge_row_clean) =
                Self::merge_into_existing_entry_row_in_tx(
                    tx.conn(),
                    &existing_id,
                    item,
                    target,
                    cache,
                    ctx.since_seq,
                )
                .await?;
            let in_non_public_feed = ctx.echo_skip.is_some()
                && cache.is_in_non_public_feed_in_tx(tx.conn(), &existing_id).await?;
            let entry_row_clean =
                base_input_clean && rec.id == existing_id && merge_row_clean && !in_non_public_feed;
            Ok(Some(WorkUpsertOutcome {
                target_id: existing_id,
                was_created_new: false,
                db_created_new: false,
                incoming_won_entry_hlc,
                authority,
                entry_row_clean,
            }))
        } else {
            let has_incoming_feed_guid = item.work_idents.iter().any(|i| {
                crate::db::normalize_identifier_scheme(&i.scheme)
                    == roche_core::identity::SCHEME_FEED_GUID
            });
            let preferred_id = if rec_id.is_empty()
                || (item.is_active_inbox && item.det_inbox_id.is_some() && !has_incoming_feed_guid)
            {
                item.det_inbox_id.clone()
            } else {
                Some(rec_id.to_owned())
            };
            if let Some(ref pid) = preferred_id
                && Self::is_immutable_or_collection_target_in_tx(tx.conn(), pid, cache).await?
            {
                ctx.echo(|s| s.entries.taint(pid.to_owned()));
                return Ok(None);
            }
            let (created_id, db_created_new, direct_insert_clean) =
                Self::insert_new_work_or_item_in_tx(tx, item, preferred_id, target, cache, ctx)
                    .await?;
            let entry_row_clean =
                base_input_clean && db_created_new && rec.id == created_id && direct_insert_clean;
            Ok(Some(WorkUpsertOutcome {
                target_id: created_id,
                was_created_new: true,
                db_created_new,
                incoming_won_entry_hlc: true,
                authority: incoming_insert_authority(rec.metadata.as_ref()),
                entry_row_clean,
            }))
        }
    }

    async fn is_immutable_or_collection_target_in_tx(
        tx: &mut SqliteConnection,
        entry_id: &str,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        if is_protected_system_collection_id(entry_id) {
            return Ok(true);
        }
        let existing_kind = if cache.prefetched_entry_ids.contains(entry_id) {
            cache.existing_entries.get(entry_id).map(|row| row.kind)
        } else {
            sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
                .bind(entry_id)
                .fetch_optional(&mut *tx)
                .await?
        };
        if existing_kind == Some(EntryKind::Collection) {
            return Ok(true);
        }
        if cache.prefetched_spec_ids.contains(entry_id) {
            return Ok(cache.spec_ids.contains(entry_id));
        }
        let has_spec: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM collection_specs WHERE collection_id = ? LIMIT 1")
                .bind(entry_id)
                .fetch_optional(&mut *tx)
                .await?;
        cache.prefetched_spec_ids.insert(entry_id.to_owned());
        if has_spec.is_some() {
            cache.spec_ids.insert(entry_id.to_owned());
        }
        Ok(has_spec.is_some())
    }

    async fn check_item_tombstone_suppression_in_tx(
        tx: &mut SqliteConnection,
        item: &Pass1bItem<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<ItemTombstoneAction> {
        let prep = item.prep;
        let rec = &prep.record;
        if item.shared_url_policy == SharedUrlPolicy::KnownSharedPodcastUrl {
            return Ok(ItemTombstoneAction::Allow);
        }
        let carries_item_payload = rec.state.is_some() || rec.content.is_some();
        let Some(ref item_url) = prep.canon_url else {
            return Ok(ItemTombstoneAction::Allow);
        };
        if !carries_item_payload {
            return Ok(ItemTombstoneAction::Allow);
        }

        let resolved_feed_url = item.resolved_feed_url.as_deref();
        let nat_feed = item_natural_key(resolved_feed_url, item_url);
        let nat_manual = item_natural_key(None, item_url);
        ctx.item_tombstones
            .ensure_loaded_for_item(&mut *tx, resolved_feed_url, &nat_feed, &nat_manual, item_url)
            .await?;
        let item_tombs = ctx.item_tombstones.matching_for_item(
            resolved_feed_url,
            &nat_feed,
            &nat_manual,
            item_url,
        );

        let entry_hlc = item.entry_hlc.as_str();
        let max_inc_hlc =
            item.state_hlc_opt.as_deref().map_or(entry_hlc, |sh| max_hlc(sh, entry_hlc));
        let rec_id = rec.id.trim();
        let det_manual_id = deterministic_entity_uuid("item", &nat_manual);
        let exact_suffix = format!("\0{item_url}");

        let mut suppressed = false;
        let mut stale_exact_keys: Vec<String> = Vec::new();
        for (tk, tomb_hlc) in item_tombs {
            if tk != nat_feed && tk != nat_manual && !tk.ends_with(&exact_suffix) {
                continue;
            }
            let exact_scope = tk == nat_feed
                || (resolved_feed_url.is_none() && tk == nat_manual)
                || (!rec_id.is_empty() && deterministic_entity_uuid("item", tk) == rec_id);
            let legacy_feed_fallback =
                resolved_feed_url.is_none() && item.is_active_inbox && rec_id != det_manual_id;
            if !exact_scope && !legacy_feed_fallback {
                continue;
            }
            if tombstone_beats_record(tomb_hlc, max_inc_hlc) {
                suppressed = true;
            } else if exact_scope {
                stale_exact_keys.push(tk.to_owned());
            }
        }
        if !suppressed {
            for stale in stale_exact_keys {
                Self::clear_tombstone(tx, ActivityEntityType::Item, &stale).await?;
                ctx.item_tombstones.remove(&stale);
            }
            return Ok(ItemTombstoneAction::Allow);
        }
        if item.shared_url_policy == SharedUrlPolicy::OmittedUrlIdentity
            && let Some(raw_url) = rec.url.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            let other_live: Option<i64> = sqlx::query_scalar(
                "SELECT 1 FROM entries
                 WHERE merged_into_id IS NULL
                   AND id != ?
                   AND (url = ? OR url = ?)
                 LIMIT 1",
            )
            .bind(rec_id)
            .bind(raw_url)
            .bind(item_url)
            .fetch_optional(&mut *tx)
            .await?;
            if other_live.is_some() {
                return Ok(ItemTombstoneAction::Allow);
            }
        }
        // Suppress item resurrection; if pure reader item with no catalog metadata, skip entirely
        let metadata_keys: Option<Vec<&str>> = match rec.metadata.as_ref() {
            None => Some(Vec::new()),
            Some(serde_json::Value::Object(obj)) => Some(obj.keys().map(String::as_str).collect()),
            Some(_) => None,
        };
        let ident_schemes: Vec<&str> =
            rec.identifiers.iter().map(|id| id.scheme.as_str()).collect();
        if metadata_keys.is_some_and(|keys| {
            is_pure_inbox_record(rec.kind, rec.release_year, &keys, &ident_schemes)
        }) {
            Ok(ItemTombstoneAction::SkipEntry)
        } else {
            Ok(ItemTombstoneAction::SuppressPayload)
        }
    }

    async fn resolve_existing_work_or_item_id_in_tx(
        tx: &mut SqliteConnection,
        item: &Pass1bItem<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<String>> {
        let target_kind = item.prep.record.kind;
        let rec_id = item.prep.record.id.trim();
        if !rec_id.is_empty()
            && let Some(by_id) = ctx.id_resolver.follow_db_id_in_tx(tx, rec_id).await?
        {
            return Ok(Some(by_id));
        }
        if let Some(by_ident) = Self::find_existing_entry_by_identifiers_in_tx(
            tx,
            target_kind,
            &item.work_idents,
            cache,
            ctx,
        )
        .await?
        {
            return Ok(Some(by_ident));
        }
        if item.det_inbox_id.is_some()
            && item.prep.canon_url.is_some()
            && let Some(found) =
                Self::resolve_dedup_entry_id_cached_in_tx(tx, item, cache, ctx).await?
            && !existing_entry_has_conflicting_feed_guid_in_tx(
                tx,
                &found,
                target_kind,
                &item.work_idents,
                cache,
            )
            .await?
        {
            return Ok(Some(found));
        }
        Ok(None)
    }

    async fn resolve_dedup_entry_id_cached_in_tx(
        tx: &mut SqliteConnection,
        item: &Pass1bItem<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<String>> {
        let Some(det_id) = item.det_inbox_id.as_deref() else {
            return Ok(None);
        };
        let Some(canon_url) = item.prep.canon_url.as_deref() else {
            return Ok(None);
        };
        let mut candidates: Vec<String> = Vec::with_capacity(4);
        let mut push_unique = |id: String| {
            if !candidates.iter().any(|existing| existing == &id) {
                candidates.push(id);
            }
        };

        if !det_id.is_empty()
            && let Some(found) = ctx.id_resolver.follow_db_id_in_tx(tx, det_id).await?
        {
            push_unique(found);
        }
        if let Some(aid) = item.prep.arxiv_id.as_deref()
            && let Some(raw_id) = cache.find_identifier_owner_in_tx(tx, "arxiv", aid).await?
            && let Some(canon) = ctx.id_resolver.follow_db_id_in_tx(tx, &raw_id).await?
        {
            push_unique(canon);
        }
        if !canon_url.is_empty()
            && let Some(raw_id) = cache.find_identifier_owner_in_tx(tx, "url", canon_url).await?
            && let Some(canon) = ctx.id_resolver.follow_db_id_in_tx(tx, &raw_id).await?
        {
            push_unique(canon);
        }
        if let Some(match_key) = item.url_match_key.as_deref().filter(|s| !s.is_empty()) {
            let may_exist = !cache.prefetched_url_match_keys.contains(match_key)
                || cache.present_url_match_keys.contains(match_key);
            if may_exist
                && let Some(found) =
                    entries_core::find_best_entry_id_by_url_match_key_in_tx(tx, match_key).await?
            {
                push_unique(found);
            }
        }

        if candidates.is_empty() {
            return Ok(None);
        }
        if candidates.len() == 1
            && let Some(row) = cache.existing_entries.get(&candidates[0])
        {
            return Ok((!is_dedup_container_kind(row.kind)).then(|| candidates.remove(0)));
        }
        Ok(entries_core::pick_best_dedup_entry_id_in_tx(tx, &candidates).await?)
    }

    async fn find_existing_entry_by_identifiers_in_tx(
        tx: &mut SqliteConnection,
        kind: EntryKind,
        idents: &[EntryIdentifier],
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<String>> {
        for ident in idents {
            let scheme = crate::db::normalize_identifier_scheme(&ident.scheme);
            if scheme.is_empty() || scheme == "url" || is_reserved_sync_ident_scheme(&scheme) {
                continue;
            }
            let val = crate::db::normalize_identifier_value(kind, &scheme, &ident.value);
            if val.is_empty() {
                continue;
            }
            let found = cache.find_identifier_owner_in_tx(tx, &scheme, &val).await?;
            if let Some(raw_eid) = found
                && let Some(canon) = ctx.id_resolver.follow_db_id_in_tx(tx, &raw_eid).await?
            {
                return Ok(Some(canon));
            }
        }
        Ok(None)
    }

    async fn insert_new_work_or_item_in_tx(
        tx: &mut WriteTx<'_>,
        item: &Pass1bItem<'_>,
        preferred_id: Option<String>,
        target: &WorkMergeTarget<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<(String, bool, bool)> {
        let prep = item.prep;
        let rec = &prep.record;
        let clamped_updated =
            clamp_incoming_timestamp(rec.updated_at.unwrap_or(target.now), target.now);
        let clamped_created = clamp_incoming_timestamp_opt(rec.created_at, target.now);
        let clamped_published =
            rec.published_at.map(|ts| clamp_incoming_upper_timestamp(ts, target.now));

        let clean_creators: Vec<String> = rec
            .creators
            .iter()
            .map(|c| c.trim())
            .filter(|c| !c.is_empty())
            .map(ToOwned::to_owned)
            .collect();
        let clean_url = rec.url.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let normalized_idents =
            normalize_new_entry_identifiers(target.target_kind, clean_url, prep, &item.work_idents);
        let det_id = choose_deterministic_entry_id(
            preferred_id.as_deref(),
            target.target_kind,
            target.final_title,
            &clean_creators,
            &normalized_idents,
        );
        let direct_params = DirectInsertWorkParams {
            det_id: &det_id,
            prep,
            target,
            clean_creators: &clean_creators,
            clean_url,
            normalized_idents: &normalized_idents,
            url_match_key: item.url_match_key.as_deref(),
            clamped_updated,
            clamped_created,
            clamped_published,
            cached_sync_seq: ctx.since_seq.saturating_add(1),
        };
        if can_direct_insert_new_work(
            target.target_kind,
            preferred_id.as_deref(),
            &det_id,
            &normalized_idents,
            cache,
            ctx,
        ) {
            let (id, persisted_meta_json) =
                Self::direct_insert_new_work_in_tx(tx, &direct_params, cache).await?;
            let effective_release_year =
                rec.release_year.or_else(|| clamped_published.map(UtcDateTime::year));
            let no_auto_derived_arxiv = !normalized_idents.iter().any(|ni| {
                ni.scheme == "arxiv"
                    && !rec
                        .identifiers
                        .iter()
                        .any(|ri| crate::db::normalize_identifier_scheme(&ri.scheme) == "arxiv")
            });
            let direct_clean = rec.created_at.is_none_or(|c| clamped_created == Some(c))
                && rec.updated_at.is_none_or(|u| clamped_updated == u)
                && clamped_published == rec.published_at
                && effective_release_year == rec.release_year
                && no_auto_derived_arxiv
                && metadata_json_matches_incoming(&persisted_meta_json, rec.metadata.as_ref());
            return Ok((id, true, direct_clean));
        }
        let (id, db_created) = Self::fallback_upsert_new_work_in_tx(
            tx,
            preferred_id,
            &item.work_idents,
            &direct_params,
            cache,
            ctx,
        )
        .await?;
        Ok((id, db_created, false))
    }

    async fn fallback_upsert_new_work_in_tx(
        tx: &mut WriteTx<'_>,
        preferred_id: Option<String>,
        work_idents: &[EntryIdentifier],
        params: &DirectInsertWorkParams<'_>,
        cache: &mut Pass1bCache,
        ctx: &mut MergeContext<'_>,
    ) -> Result<(String, bool)> {
        let rec = &params.prep.record;
        let normalized_meta = normalize_new_work_metadata_json(
            rec.metadata.as_ref(),
            params.prep.clean_html.as_deref().is_some_and(|h| !h.trim().is_empty()),
            params.target.entry_hlc,
            params.target.now,
            params.target.peer_id,
        );
        let sanitized_metadata = (normalized_meta != "{}")
            .then(|| serde_json::from_str::<serde_json::Value>(&normalized_meta).ok())
            .flatten();
        let upsert_input = UpsertEntryInput {
            id: preferred_id,
            kind: Some(params.target.target_kind),
            title: params.target.final_title.to_owned(),
            creators: rec.creators.clone(),
            url: rec.url.clone(),
            published_at: params.clamped_published,
            release_year: rec.release_year,
            summary: params.prep.clean_summary.clone(),
            thumbnail_url: params.prep.clean_thumb.clone(),
            metadata: sanitized_metadata,
            identifiers: work_idents.to_vec(),
            parent_collection_id: None,
            parent_position: None,
        };
        let (created_id, db_created) = CatalogRepo::upsert_entry_in_tx(
            tx,
            &upsert_input,
            params.target.target_kind,
            params.target.final_title,
            params.clamped_updated,
            crate::db::UpsertEntryTxOptions {
                explicit_created_at: params.clamped_created,
                explicit_hlc: Some(params.target.entry_hlc),
                ..crate::db::UpsertEntryTxOptions::default()
            },
        )
        .await?;
        let omit_shared_url_ident = entries_core::should_preserve_omitted_url_identity(
            params.target.target_kind,
            work_idents,
        );
        let match_key = (!omit_shared_url_ident)
            .then(|| {
                params.clean_url.and_then(|u| {
                    params
                        .url_match_key
                        .map(str::to_owned)
                        .or_else(|| roche_core::identity::canonicalize_url_match_key(u))
                })
            })
            .flatten();
        cache.invalidate_entry_after_fallback(
            &created_id,
            db_created,
            params.normalized_idents,
            match_key.as_deref(),
        );
        if matches!(params.target.target_kind, EntryKind::Album | EntryKind::Song)
            && !params.clean_creators.is_empty()
        {
            ctx.id_resolver.invalidate_negative_cache();
            cache.prefetched_entry_ids.retain(|id| cache.existing_entries.contains_key(id));
        }
        Ok((created_id, db_created))
    }

    async fn direct_insert_new_work_in_tx(
        tx: &mut WriteTx<'_>,
        params: &DirectInsertWorkParams<'_>,
        cache: &mut Pass1bCache,
    ) -> Result<(String, String)> {
        let creators_json =
            serde_json::to_string(params.clean_creators).unwrap_or_else(|_| "[]".to_owned());
        let metadata_json = normalize_new_work_metadata_json(
            params.prep.record.metadata.as_ref(),
            params.prep.clean_html.as_deref().is_some_and(|h| !h.trim().is_empty()),
            params.target.entry_hlc,
            params.target.now,
            params.target.peer_id,
        );
        let clean_summary =
            params.prep.clean_summary.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let clean_thumb =
            params.prep.clean_thumb.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let effective_release_year = params
            .prep
            .record
            .release_year
            .or_else(|| params.clamped_published.map(UtcDateTime::year));
        let omit_shared_url_ident = entries_core::should_preserve_omitted_url_identity(
            params.target.target_kind,
            params.normalized_idents,
        );
        entries_core::insert_entry_row_in_tx(
            tx,
            &EntryInsertParams {
                creators_json: &creators_json,
                url: params.clean_url,
                skip_url_match_key: omit_shared_url_ident,
                published_at: params.clamped_published,
                release_year: effective_release_year,
                summary: clean_summary,
                thumbnail_url: clean_thumb,
                metadata_json: &metadata_json,
                hlc: Some(params.target.entry_hlc),
                ..EntryInsertParams::minimal(
                    params.det_id,
                    params.target.target_kind,
                    params.target.final_title,
                    params.clamped_created.unwrap_or(params.clamped_updated),
                    params.clamped_updated,
                )
            },
        )
        .await?;
        for ident in params.normalized_idents {
            entries_core::upsert_entry_identifier_in_tx(
                tx.conn(),
                params.det_id,
                &ident.scheme,
                &ident.value,
            )
            .await?;
        }
        let inserted_match_key = if omit_shared_url_ident {
            None
        } else {
            params.url_match_key.map(str::to_owned).or_else(|| {
                params.clean_url.and_then(roche_core::identity::canonicalize_url_match_key)
            })
        };
        cache.record_new_entry(
            params.det_id,
            ExistingEntryRow {
                kind: params.target.target_kind,
                title: params.target.final_title.to_owned(),
                creators_json,
                url: params.clean_url.map(str::to_owned),
                published_at: params.clamped_published,
                release_year: effective_release_year,
                summary: clean_summary.map(str::to_owned),
                thumbnail_url: clean_thumb.map(str::to_owned),
                metadata_json: metadata_json.clone(),
                hlc: params.target.entry_hlc.to_owned(),
                sync_seq: params.cached_sync_seq,
            },
            params.normalized_idents,
            inserted_match_key.as_deref(),
        );
        Ok((params.det_id.to_owned(), metadata_json))
    }
}

fn can_direct_insert_new_work(
    kind: EntryKind,
    preferred_id: Option<&str>,
    det_id: &str,
    normalized_idents: &[EntryIdentifier],
    cache: &Pass1bCache,
    ctx: &MergeContext<'_>,
) -> bool {
    !matches!(kind, EntryKind::Collection | EntryKind::Album | EntryKind::Song | EntryKind::Artist)
        && !is_protected_system_collection_id(det_id)
        && preferred_id.is_none_or(|pid| {
            !is_protected_system_collection_id(pid)
                && ctx.id_resolver.follow_db_id_cached(pid) == CachedIdLookup::Hit(None)
        })
        && ctx.id_resolver.follow_db_id_cached(det_id) == CachedIdLookup::Hit(None)
        && !cache.existing_entries.contains_key(det_id)
        && normalized_idents
            .iter()
            .all(|ident| cache.is_identifier_known_absent(&ident.scheme, &ident.value))
}

async fn mark_shared_podcast_url_tombstone_skips_in_tx(
    conn: &mut SqliteConnection,
    work_items: &mut [Pass1bItem<'_>],
) -> Result<()> {
    if !work_items.iter().any(|w| w.shared_url_policy == SharedUrlPolicy::OmittedUrlIdentity) {
        return Ok(());
    }
    let mut shared_urls: HashSet<String> = HashSet::new();
    let feed_rows: Vec<(String, Option<String>)> =
        sqlx::query_as("SELECT feed_url, site_url FROM feed_sources WHERE source_type = 'podcast'")
            .fetch_all(&mut *conn)
            .await?;
    for (feed_url, site_url) in feed_rows {
        let canon_feed = canonicalize_sync_url(&feed_url);
        if !canon_feed.is_empty() {
            shared_urls.insert(canon_feed);
        }
        if let Some(su) = site_url.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            let canon_site = canonicalize_sync_url(su);
            if !canon_site.is_empty() {
                shared_urls.insert(canon_site);
            }
        }
    }
    let mut batch_url_counts: HashMap<&str, usize> = HashMap::new();
    for item in
        work_items.iter().filter(|w| w.shared_url_policy == SharedUrlPolicy::OmittedUrlIdentity)
    {
        if let Some(cu) = item.prep.canon_url.as_deref() {
            *batch_url_counts.entry(cu).or_insert(0) += 1;
        }
    }
    for (url, count) in batch_url_counts {
        if count > 1 {
            shared_urls.insert(url.to_owned());
        }
    }
    for item in work_items.iter_mut() {
        if item.shared_url_policy == SharedUrlPolicy::OmittedUrlIdentity
            && item.prep.canon_url.as_deref().is_some_and(|u| shared_urls.contains(u))
        {
            item.shared_url_policy = SharedUrlPolicy::KnownSharedPodcastUrl;
        }
    }
    Ok(())
}

fn resolve_parent_feed_url(
    trimmed_entry_id: &str,
    incoming_parent_feed: &HashMap<&str, &str>,
    feed_url_by_id: &HashMap<String, String>,
    ctx: &MergeContext<'_>,
) -> Option<String> {
    let raw_fid = incoming_parent_feed.get(trimmed_entry_id)?;
    let mapped_fid = ctx.id_resolver.mapped(raw_fid);
    feed_url_by_id.get(mapped_fid).or_else(|| feed_url_by_id.get(*raw_fid)).cloned()
}

fn build_inserted_item_candidate(
    prep: &PreparedSyncEntry,
    target_id: String,
    final_title: &str,
    was_new_inbox_item: bool,
    was_created_new: bool,
) -> Option<InsertedItemCandidate> {
    let rec = &prep.record;
    if !(was_new_inbox_item || (was_created_new && rec.content.is_some())) {
        return None;
    }
    let parsed_u = prep.parsed_url.as_ref()?;
    Some((
        target_id,
        PollItemCandidate {
            title: final_title.to_owned(),
            url: parsed_u.clone(),
            guid: None,
            creators: rec.creators.clone(),
            published_at: rec.published_at,
            summary: prep.clean_summary.clone().unwrap_or_default(),
            content_html: prep.clean_html.clone(),
            thumbnail_url: prep.clean_thumb.clone(),
            audio_url: prep.clean_audio_url.clone(),
            video_url: prep.clean_video_url.clone(),
            duration: prep.clean_duration,
            podcast_meta: None,
            content_type: prep.resolved_content_type,
            has_shared_url: false,
        },
    ))
}

fn normalize_new_work_metadata_json(
    meta: Option<&serde_json::Value>,
    has_html: bool,
    entry_hlc: &str,
    now: UtcDateTime,
    peer_id: &str,
) -> String {
    let clamped =
        roche_core::crdt::clamp_entry_metadata_epub_position_hlc(meta, entry_hlc, now, peer_id);
    let mut json = merge_entry_metadata_json("{}", clamped.as_deref(), true);
    if has_html {
        json = roche_core::fetch_error::clear_fetch_error_in_metadata_json(&json).0;
    }
    json
}

pub(super) fn build_incoming_parent_feed_map<'a>(
    incoming_memberships: &'a [SyncCollectionEntryRecord],
    feed_url_by_id: &HashMap<String, String>,
) -> HashMap<&'a str, &'a str> {
    let mut incoming_parent_feed: HashMap<&'a str, &'a str> = HashMap::new();
    for ce in incoming_memberships {
        let cid = ce.collection_id.trim();
        let eid = ce.entry_id.trim();
        if cid.is_empty() || eid.is_empty() || is_protected_system_collection_id(cid) {
            continue;
        }
        if feed_url_by_id.contains_key(cid) {
            incoming_parent_feed.insert(eid, cid);
        } else {
            incoming_parent_feed.entry(eid).or_insert(cid);
        }
    }
    incoming_parent_feed
}

fn resolve_work_hlcs(rec: &SyncEntryRecord, ctx: &MergeContext<'_>) -> (String, Option<String>) {
    let entry_hlc = resolve_or_synthesize_hlc(
        &rec.hlc,
        rec.updated_at.or(rec.created_at),
        ctx.now,
        ctx.peer_id,
    );
    let state_hlc_opt = rec.state.as_ref().map(|st| {
        resolve_or_synthesize_hlc(
            &st.hlc,
            st.interaction_updated_at.or(rec.updated_at).or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        )
    });
    (entry_hlc, state_hlc_opt)
}

async fn build_work_identifiers_in_tx(
    tx: &mut SqliteConnection,
    prep: &PreparedSyncEntry,
    id_resolver: &mut IdResolver,
) -> Result<(Vec<EntryIdentifier>, bool)> {
    let mut feed_guid_remapped = false;
    let mut idents: Vec<EntryIdentifier> = prep
        .record
        .identifiers
        .iter()
        .filter(|i| !is_reserved_sync_ident_scheme(&i.scheme))
        .cloned()
        .collect();
    for ident in &mut idents {
        if crate::db::normalize_identifier_scheme(&ident.scheme)
            == roche_core::identity::SCHEME_FEED_GUID
            && let Some((raw_feed_id, raw_guid)) = ident.value.split_once(':')
        {
            let mapped = id_resolver.mapped(raw_feed_id).to_owned();
            let live_feed_id =
                id_resolver.follow_db_id_in_tx(&mut *tx, &mapped).await?.unwrap_or(mapped);
            if live_feed_id != raw_feed_id {
                feed_guid_remapped = true;
                ident.value = format!("{live_feed_id}:{raw_guid}");
            }
        }
    }
    if !entries_core::should_preserve_omitted_url_identity(prep.record.kind, &idents)
        && let Some(ref c_url) = prep.canon_url
        && !idents.iter().any(|i| crate::db::normalize_identifier_scheme(&i.scheme) == "url")
    {
        idents.push(EntryIdentifier { scheme: "url".to_owned(), value: c_url.clone() });
    }
    // Only auto-derive `arxiv` from URL for unedited records; explicit user edits carry the
    // authoritative `identifiers` list so deleting an `arxiv` ID never resurrects on sync.
    let is_incoming_edited =
        extract_entry_edited_hlc_from_value(prep.record.metadata.as_ref()).is_some();
    if !is_incoming_edited
        && let Some(ref aid) = prep.arxiv_id
        && !idents.iter().any(|i| crate::db::normalize_identifier_scheme(&i.scheme) == "arxiv")
    {
        idents.push(EntryIdentifier { scheme: "arxiv".to_owned(), value: aid.clone() });
    }
    Ok((idents, feed_guid_remapped))
}

async fn existing_entry_has_conflicting_feed_guid_in_tx(
    tx: &mut SqliteConnection,
    existing_entry_id: &str,
    target_kind: EntryKind,
    incoming_idents: &[EntryIdentifier],
    cache: &Pass1bCache,
) -> Result<bool> {
    let incoming_guids: Vec<String> = incoming_idents
        .iter()
        .filter(|i| {
            crate::db::normalize_identifier_scheme(&i.scheme)
                == roche_core::identity::SCHEME_FEED_GUID
        })
        .map(|i| {
            crate::db::normalize_identifier_value(
                target_kind,
                roche_core::identity::SCHEME_FEED_GUID,
                &i.value,
            )
        })
        .filter(|v| !v.is_empty())
        .collect();
    if incoming_guids.is_empty() {
        return Ok(false);
    }
    if cache.prefetched_owned_ident_ids.contains(existing_entry_id) {
        let Some(existing_guids) = cache
            .owned_idents
            .get(existing_entry_id)
            .and_then(|by_scheme| by_scheme.get(roche_core::identity::SCHEME_FEED_GUID))
        else {
            return Ok(false);
        };
        let existing_vec: Vec<String> = existing_guids.iter().cloned().collect();
        return Ok(roche_core::feeds::antennapod_feed_guid_sets_conflict(
            &existing_vec,
            &incoming_guids,
        ));
    }
    let existing_guids: Vec<String> =
        sqlx::query_scalar("SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?")
            .bind(existing_entry_id)
            .bind(roche_core::identity::SCHEME_FEED_GUID)
            .fetch_all(&mut *tx)
            .await?;
    Ok(roche_core::feeds::antennapod_feed_guid_sets_conflict(&existing_guids, &incoming_guids))
}
