use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        EditMergeAuthority, EntryBibliographicSnapshot, EntryStateSnapshot, FeedTitleMergeInput,
        FeedTitleMergeOutcome, PollTelemetrySnapshot, extract_entry_edited_hlc,
        extract_entry_edited_hlc_from_value, is_editable_ident_scheme, is_pure_inbox_record,
        is_reserved_sync_ident_scheme, lww_incoming_wins, merge_entry_metadata_json,
        normalize_incoming_entry_state, opt_f64_bits_eq, pick_richer_text,
        resolve_edit_merge_authority, resolve_merged_entry_fields, resolve_merged_entry_state,
        resolve_merged_feed_source_title, resolve_merged_poll_telemetry, tombstone_beats_record,
    },
    feeds::is_url_placeholder_feed_title,
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_opt, clamp_incoming_upper_timestamp,
        compare_hlc, max_hlc, resolve_or_synthesize_hlc,
    },
    hrw::normalize_consecutive_failures,
    identity::{
        STARRED_COLLECTION_ID, canonicalize_sync_url, deterministic_entity_uuid,
        deterministic_feed_id, deterministic_item_id, deterministic_tag_id, feed_natural_key,
        is_protected_system_collection_id, item_natural_key, tag_natural_key,
    },
    identity_norm::choose_deterministic_entry_id,
    url_guard::is_syncable_public_url,
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::super::{
    SyncRepo,
    models::{
        InsertedItemCandidate, PreparedSyncEntry, SyncCollectionEntryRecord, SyncCollectionSpec,
        SyncEntryRecord, SyncEntryState, SyncFeedSource, format_sync_volume_boost,
    },
};
use super::{IndexedTag, MergeContext};
use crate::db::{
    ActivityEntityType, CatalogRepo, CollectionRole, ContentType, DbResult as Result,
    EntryIdentifier, EntryKind, FeedRepo, FeedType, HexColor, InboxState, MediaRepo,
    PollItemCandidate, UpsertEntryInput, WriteTx,
    entries_core::{self, EntryInsertParams},
    feeds::{NewFeedRow, entry_kind_for_feed_type},
    query_util::{
        fetch_chunked_by_ids, fetch_chunked_scalar_by_ids, fetch_chunked_with_builder,
        push_bound_id_list,
    },
};

#[derive(sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct ExistingFeedRow {
    collection_id: String,
    feed_url: String,
    source_type: FeedType,
    entry_kind: EntryKind,
    feed_title: Option<String>,
    site_url: Option<String>,
    feed_language: Option<String>,
    entry_title: String,
    entry_summary: Option<String>,
    entry_thumbnail_url: Option<String>,
    entry_metadata_json: String,
    last_polled_at: Option<UtcDateTime>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    is_active: bool,
    include_shorts: bool,
    fetch_full_content: bool,
    show_in_inbox: bool,
    hlc: String,
    entry_hlc: String,
    entry_sync_seq: i64,
}

#[derive(Clone, sqlx::FromRow)]
struct ExistingEntryRow {
    kind: EntryKind,
    title: String,
    creators_json: String,
    url: Option<String>,
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct PrefetchedEntryRow {
    id: String,
    kind: EntryKind,
    title: String,
    creators_json: String,
    url: Option<String>,
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
    hlc: String,
    sync_seq: i64,
}

impl From<PrefetchedEntryRow> for ExistingEntryRow {
    fn from(row: PrefetchedEntryRow) -> Self {
        Self {
            kind: row.kind,
            title: row.title,
            creators_json: row.creators_json,
            url: row.url,
            published_at: row.published_at,
            release_year: row.release_year,
            summary: row.summary,
            thumbnail_url: row.thumbnail_url,
            metadata_json: row.metadata_json,
            hlc: row.hlc,
            sync_seq: row.sync_seq,
        }
    }
}

#[derive(Clone, sqlx::FromRow)]
struct ExistingContentRow {
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    content_type: ContentType,
}

#[derive(sqlx::FromRow)]
struct PrefetchedContentRow {
    entry_id: String,
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    content_type: ContentType,
}

#[derive(Debug, Clone, sqlx::FromRow)]
struct EntryStateRow {
    inbox_state: InboxState,
    read_at: Option<UtcDateTime>,
    progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct PrefetchedEntryStateRow {
    entry_id: String,
    inbox_state: InboxState,
    read_at: Option<UtcDateTime>,
    progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    hlc: String,
}

const fn is_dedup_container_kind(kind: EntryKind) -> bool {
    matches!(
        kind,
        EntryKind::Publication
            | EntryKind::Podcast
            | EntryKind::Channel
            | EntryKind::Collection
            | EntryKind::Artist
    )
}

const fn has_content_payload(prep: &PreparedSyncEntry) -> bool {
    prep.record.content.is_some()
        || prep.clean_html.is_some()
        || prep.clean_audio_url.is_some()
        || prep.clean_video_url.is_some()
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SharedUrlPolicy {
    Normal,
    OmittedUrlIdentity,
    KnownSharedPodcastUrl,
}

struct Pass1bItem<'a> {
    prep: &'a PreparedSyncEntry,
    final_title: &'a str,
    entry_hlc: String,
    state_hlc_opt: Option<String>,
    resolved_feed_url: Option<String>,
    det_inbox_id: Option<String>,
    url_match_key: Option<String>,
    is_active_inbox: bool,
    shared_url_policy: SharedUrlPolicy,
    work_idents: Vec<EntryIdentifier>,
    feed_guid_remapped: bool,
}

#[derive(Default)]
struct Pass1bCache {
    track_echo: bool,
    non_public_feed_ids: HashSet<String>,
    private_feed_member_ids: HashSet<String>,
    prefetched_private_member_ids: HashSet<String>,
    entry_tombstones: HashMap<String, String>,
    prefetched_entry_tombstone_keys: HashSet<String>,
    ident_owners: HashMap<String, HashMap<String, String>>,
    prefetched_ident_lookups: HashMap<String, HashSet<String>>,
    existing_entries: HashMap<String, ExistingEntryRow>,
    prefetched_entry_ids: HashSet<String>,
    spec_ids: HashSet<String>,
    prefetched_spec_ids: HashSet<String>,
    owned_idents: HashMap<String, HashMap<String, HashSet<String>>>,
    prefetched_owned_ident_ids: HashSet<String>,
    existing_contents: HashMap<String, ExistingContentRow>,
    prefetched_content_ids: HashSet<String>,
    existing_states: HashMap<String, EntryStateRow>,
    prefetched_state_ids: HashSet<String>,
    present_url_match_keys: HashSet<String>,
    prefetched_url_match_keys: HashSet<String>,
}

impl Pass1bCache {
    async fn prefetch_in_tx(
        tx: &mut SqliteConnection,
        items: &[Pass1bItem<'_>],
        feed_url_by_id: &HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Self> {
        let mut cache = Self {
            track_echo: ctx.echo_skip.is_some(),
            non_public_feed_ids: if ctx.echo_skip.is_some() {
                feed_url_by_id
                    .iter()
                    .filter(|(_, url)| !is_syncable_public_url(url))
                    .map(|(id, _)| id.clone())
                    .collect()
            } else {
                HashSet::new()
            },
            ..Self::default()
        };
        if items.is_empty() {
            return Ok(cache);
        }
        cache.prefetch_tombstones_in_tx(tx, items, ctx).await?;
        cache.prefetch_identifiers_in_tx(tx, items, ctx).await?;
        cache.prefetch_candidate_rows_in_tx(tx, items, ctx).await?;
        cache.prefetch_url_match_keys_in_tx(tx, items, ctx).await?;
        Ok(cache)
    }

    async fn prefetch_tombstones_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        items: &[Pass1bItem<'_>],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let mut rec_ids: Vec<String> = Vec::new();
        let mut exact_item_keys: Vec<String> = Vec::new();
        let mut suffix_item_urls: Vec<String> = Vec::new();
        for item in items {
            let rec = &item.prep.record;
            let rec_id = rec.id.trim();
            if !rec_id.is_empty() && self.prefetched_entry_tombstone_keys.insert(rec_id.to_owned())
            {
                rec_ids.push(rec_id.to_owned());
            }
            if item.shared_url_policy != SharedUrlPolicy::KnownSharedPodcastUrl
                && (rec.state.is_some() || rec.content.is_some())
                && let Some(ref item_url) = item.prep.canon_url
            {
                if item.resolved_feed_url.is_some() {
                    exact_item_keys
                        .push(item_natural_key(item.resolved_feed_url.as_deref(), item_url));
                    exact_item_keys.push(item_natural_key(None, item_url));
                } else {
                    suffix_item_urls.push(item_url.clone());
                }
            }
        }
        if !rec_ids.is_empty() {
            self.entry_tombstones =
                SyncRepo::prefetch_tombstones_in_tx(tx, ActivityEntityType::Entry, &rec_ids)
                    .await?;
        }
        if !exact_item_keys.is_empty() || !suffix_item_urls.is_empty() {
            ctx.item_tombstones.preload_for_batch(tx, &exact_item_keys, &suffix_item_urls).await?;
        }
        Ok(())
    }

    async fn prefetch_identifiers_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        items: &[Pass1bItem<'_>],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let mut by_scheme: HashMap<String, Vec<String>> = HashMap::new();
        for item in items {
            let rec = &item.prep.record;
            let clean_url = rec.url.as_deref().map(str::trim).filter(|s| !s.is_empty());
            let mut push_lookup = |scheme: String, val: String| {
                if !scheme.is_empty() && !val.is_empty() {
                    let set = self.prefetched_ident_lookups.entry(scheme.clone()).or_default();
                    if set.insert(val.clone()) {
                        by_scheme.entry(scheme).or_default().push(val);
                    }
                }
            };
            for ident in
                normalize_new_entry_identifiers(rec.kind, clean_url, item.prep, &item.work_idents)
            {
                push_lookup(ident.scheme, ident.value);
            }
            if let Some(ref aid) = item.prep.arxiv_id {
                push_lookup("arxiv".to_owned(), aid.clone());
            }
            if let Some(ref c_url) = item.prep.canon_url {
                push_lookup("url".to_owned(), c_url.clone());
            }
        }
        let mut discovered_owners: Vec<String> = Vec::new();
        for (scheme, values) in by_scheme {
            let rows: Vec<(String, String)> = fetch_chunked_with_builder(tx, &values, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT value, entry_id FROM entry_identifiers WHERE scheme = ",
                );
                qb.push_bind(scheme.clone()).push(" AND value IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
            let scheme_map = self.ident_owners.entry(scheme).or_default();
            for (val, entry_id) in rows {
                discovered_owners.push(entry_id.clone());
                scheme_map.insert(val, entry_id);
            }
        }
        if !discovered_owners.is_empty() {
            ctx.id_resolver.prefetch_db_ids_in_tx(tx, &discovered_owners).await?;
        }
        Ok(())
    }

    async fn prefetch_candidate_rows_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        items: &[Pass1bItem<'_>],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let mut all_check_ids: Vec<String> = Vec::new();
        let mut push_id = |id: &str| {
            let trimmed = id.trim();
            if !trimmed.is_empty() && self.prefetched_entry_ids.insert(trimmed.to_owned()) {
                all_check_ids.push(trimmed.to_owned());
            }
        };
        for item in items {
            let rec_id = item.prep.record.id.trim();
            if !rec_id.is_empty() {
                push_id(rec_id);
                if let super::CachedIdLookup::Hit(Some(live)) =
                    ctx.id_resolver.follow_db_id_cached(rec_id)
                {
                    push_id(live);
                }
            }
            if let Some(ref det_id) = item.det_inbox_id {
                push_id(det_id);
                if let super::CachedIdLookup::Hit(Some(live)) =
                    ctx.id_resolver.follow_db_id_cached(det_id)
                {
                    push_id(live);
                }
            }
        }
        for owners in self.ident_owners.values() {
            for owner_id in owners.values() {
                if let super::CachedIdLookup::Hit(Some(live)) =
                    ctx.id_resolver.follow_db_id_cached(owner_id)
                {
                    push_id(live);
                }
            }
        }
        if all_check_ids.is_empty() {
            return Ok(());
        }

        let entry_rows: Vec<PrefetchedEntryRow> = fetch_chunked_by_ids(
            tx,
            &all_check_ids,
            "SELECT id, kind, title, creators_json, url, published_at, release_year,
                    summary, thumbnail_url, metadata_json, hlc, sync_seq
             FROM entries WHERE id IN (",
            ")",
        )
        .await?;
        for row in entry_rows {
            let id = row.id.clone();
            self.existing_entries.insert(id, ExistingEntryRow::from(row));
        }

        let spec_rows: Vec<String> = fetch_chunked_scalar_by_ids(
            tx,
            &all_check_ids,
            "SELECT collection_id FROM collection_specs WHERE collection_id IN (",
            ")",
        )
        .await?;
        self.prefetched_spec_ids.extend(all_check_ids.iter().cloned());
        self.spec_ids.extend(spec_rows);

        let existing_ids: Vec<String> = self.existing_entries.keys().cloned().collect();
        if existing_ids.is_empty() {
            return Ok(());
        }
        self.prefetch_existing_satellites_in_tx(tx, &existing_ids, items).await
    }

    async fn prefetch_existing_satellites_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        existing_ids: &[String],
        items: &[Pass1bItem<'_>],
    ) -> Result<()> {
        let owned_rows: Vec<(String, String, String)> = fetch_chunked_by_ids(
            tx,
            existing_ids,
            "SELECT entry_id, scheme, value FROM entry_identifiers WHERE entry_id IN (",
            ")",
        )
        .await?;
        self.prefetched_owned_ident_ids.extend(existing_ids.iter().cloned());
        for (entry_id, scheme, value) in owned_rows {
            self.owned_idents.entry(entry_id).or_default().entry(scheme).or_default().insert(value);
        }

        if items.iter().any(|it| has_content_payload(it.prep)) {
            let content_rows: Vec<PrefetchedContentRow> = fetch_chunked_by_ids(
                tx,
                existing_ids,
                "SELECT entry_id, COALESCE(content_html_zstd, content_html) AS content_html, content_type
                 FROM entry_content WHERE entry_id IN (",
                ")",
            )
            .await?;
            self.prefetched_content_ids.extend(existing_ids.iter().cloned());
            for row in content_rows {
                self.existing_contents.insert(
                    row.entry_id,
                    ExistingContentRow {
                        content_html: row.content_html,
                        content_type: row.content_type,
                    },
                );
            }
        }

        if items.iter().any(|it| it.prep.record.state.is_some()) {
            let state_rows: Vec<PrefetchedEntryStateRow> = fetch_chunked_by_ids(
                tx,
                existing_ids,
                "SELECT entry_id, inbox_state, read_at, progress, interaction_updated_at, hlc
                 FROM entry_state WHERE entry_id IN (",
                ")",
            )
            .await?;
            self.prefetched_state_ids.extend(existing_ids.iter().cloned());
            for row in state_rows {
                self.existing_states.insert(
                    row.entry_id,
                    EntryStateRow {
                        inbox_state: row.inbox_state,
                        read_at: row.read_at,
                        progress: row.progress,
                        interaction_updated_at: row.interaction_updated_at,
                        hlc: row.hlc,
                    },
                );
            }
        }
        if self.track_echo && !self.non_public_feed_ids.is_empty() {
            let member_rows: Vec<(String, String)> = fetch_chunked_by_ids(
                tx,
                existing_ids,
                "SELECT entry_id, collection_id
                 FROM collection_entries
                 WHERE entry_id IN (",
                ")",
            )
            .await?;
            self.prefetched_private_member_ids.extend(existing_ids.iter().cloned());
            for (eid, cid) in member_rows {
                if self.non_public_feed_ids.contains(&cid) {
                    self.private_feed_member_ids.insert(eid);
                }
            }
        }
        Ok(())
    }

    async fn is_in_non_public_feed_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        entry_id: &str,
    ) -> Result<bool> {
        if self.non_public_feed_ids.is_empty() {
            return Ok(false);
        }
        if self.prefetched_private_member_ids.contains(entry_id) {
            return Ok(self.private_feed_member_ids.contains(entry_id));
        }
        let col_ids: Vec<String> =
            sqlx::query_scalar("SELECT collection_id FROM collection_entries WHERE entry_id = ?")
                .bind(entry_id)
                .fetch_all(&mut *tx)
                .await?;
        let in_priv = col_ids.iter().any(|cid| self.non_public_feed_ids.contains(cid));
        self.prefetched_private_member_ids.insert(entry_id.to_owned());
        if in_priv {
            self.private_feed_member_ids.insert(entry_id.to_owned());
        }
        Ok(in_priv)
    }

    async fn prefetch_url_match_keys_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        items: &[Pass1bItem<'_>],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let mut keys: Vec<String> = Vec::new();
        for item in items {
            if item.det_inbox_id.is_none() {
                continue;
            }
            let rec_id = item.prep.record.id.trim();
            if !rec_id.is_empty()
                && matches!(
                    ctx.id_resolver.follow_db_id_cached(rec_id),
                    super::CachedIdLookup::Hit(Some(_))
                )
            {
                continue;
            }
            if let Some(ref mk) = item.url_match_key
                && !mk.is_empty()
                && self.prefetched_url_match_keys.insert(mk.clone())
            {
                keys.push(mk.clone());
            }
        }
        if keys.is_empty() {
            return Ok(());
        }
        let present: Vec<String> = fetch_chunked_scalar_by_ids(
            tx,
            &keys,
            "SELECT DISTINCT url_match_key
             FROM entries
             WHERE merged_into_id IS NULL
               AND url_match_key IS NOT NULL
               AND url_match_key IN (",
            ")",
        )
        .await?;
        self.present_url_match_keys.extend(present);
        Ok(())
    }

    async fn find_identifier_owner_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        scheme: &str,
        val: &str,
    ) -> Result<Option<String>> {
        if scheme.is_empty() || val.is_empty() {
            return Ok(None);
        }
        if self.prefetched_ident_lookups.get(scheme).is_some_and(|vals| vals.contains(val)) {
            return Ok(self.ident_owners.get(scheme).and_then(|m| m.get(val)).cloned());
        }
        let found = entries_core::find_entry_id_by_identifier_in_tx(tx, scheme, val).await?;
        self.prefetched_ident_lookups.entry(scheme.to_owned()).or_default().insert(val.to_owned());
        if let Some(ref owner) = found {
            self.ident_owners
                .entry(scheme.to_owned())
                .or_default()
                .insert(val.to_owned(), owner.clone());
        }
        Ok(found)
    }

    fn is_identifier_known_absent(&self, scheme: &str, val: &str) -> bool {
        self.prefetched_ident_lookups.get(scheme).is_some_and(|vals| vals.contains(val))
            && !self.ident_owners.get(scheme).is_some_and(|m| m.contains_key(val))
    }

    fn is_identifier_known_present(&self, entry_id: &str, scheme: &str, val: &str) -> bool {
        self.owned_idents
            .get(entry_id)
            .and_then(|m| m.get(scheme))
            .is_some_and(|vals| vals.contains(val))
            || self
                .ident_owners
                .get(scheme)
                .and_then(|m| m.get(val))
                .is_some_and(|owner| owner == entry_id)
    }

    fn record_inserted_identifier(&mut self, entry_id: &str, scheme: String, val: String) {
        self.prefetched_ident_lookups.entry(scheme.clone()).or_default().insert(val.clone());
        self.ident_owners
            .entry(scheme.clone())
            .or_default()
            .insert(val.clone(), entry_id.to_owned());
        if self.prefetched_owned_ident_ids.contains(entry_id) {
            self.owned_idents
                .entry(entry_id.to_owned())
                .or_default()
                .entry(scheme)
                .or_default()
                .insert(val);
        }
    }

    fn invalidate_identifier_lookup(&mut self, scheme: &str, val: &str) {
        if let Some(vals) = self.prefetched_ident_lookups.get_mut(scheme) {
            vals.remove(val);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme) {
            owners.remove(val);
        }
    }

    fn record_deleted_editable_idents(&mut self, entry_id: &str) {
        if let Some(by_scheme) = self.owned_idents.get_mut(entry_id) {
            for scheme in ["doi", "isbn", "arxiv"] {
                by_scheme.remove(scheme);
            }
        }
        for scheme in ["doi", "isbn", "arxiv"] {
            if let Some(owners) = self.ident_owners.get_mut(scheme) {
                owners.retain(|_, owner| owner != entry_id);
            }
        }
    }

    fn record_deleted_identifier(&mut self, entry_id: &str, scheme: &str, val: &str) {
        if let Some(vals) = self.owned_idents.get_mut(entry_id).and_then(|m| m.get_mut(scheme)) {
            vals.remove(val);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme)
            && owners.get(val).is_some_and(|owner| owner == entry_id)
        {
            owners.remove(val);
        }
    }

    fn record_deleted_scheme(&mut self, entry_id: &str, scheme: &str) {
        if let Some(by_scheme) = self.owned_idents.get_mut(entry_id) {
            by_scheme.remove(scheme);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme) {
            owners.retain(|_, owner| owner != entry_id);
        }
    }

    async fn ensure_owned_idents_loaded_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        entry_id: &str,
    ) -> Result<()> {
        if self.prefetched_owned_ident_ids.contains(entry_id) {
            return Ok(());
        }
        let rows: Vec<(String, String)> =
            sqlx::query_as("SELECT scheme, value FROM entry_identifiers WHERE entry_id = ?")
                .bind(entry_id)
                .fetch_all(&mut *tx)
                .await?;
        let owned = self.owned_idents.entry(entry_id.to_owned()).or_default();
        for (scheme, val) in rows {
            owned.entry(scheme).or_default().insert(val);
        }
        self.prefetched_owned_ident_ids.insert(entry_id.to_owned());
        Ok(())
    }

    fn entry_has_scheme(&self, entry_id: &str, scheme: &str) -> bool {
        self.owned_idents
            .get(entry_id)
            .and_then(|by_scheme| by_scheme.get(scheme))
            .is_some_and(|vals| !vals.is_empty())
    }

    fn entry_omits_url_identity(&self, kind: EntryKind, entry_id: &str) -> bool {
        kind == EntryKind::PodcastEpisode
            && self.entry_has_scheme(entry_id, roche_core::identity::SCHEME_FEED_GUID)
            && !self.entry_has_scheme(entry_id, "url")
    }

    fn record_new_entry(
        &mut self,
        entry_id: &str,
        row: ExistingEntryRow,
        idents: &[EntryIdentifier],
        url_match_key: Option<&str>,
    ) {
        self.prefetched_entry_ids.insert(entry_id.to_owned());
        self.existing_entries.insert(entry_id.to_owned(), row);
        self.prefetched_spec_ids.insert(entry_id.to_owned());
        self.prefetched_owned_ident_ids.insert(entry_id.to_owned());
        self.prefetched_content_ids.insert(entry_id.to_owned());
        self.prefetched_state_ids.insert(entry_id.to_owned());
        let owned = self.owned_idents.entry(entry_id.to_owned()).or_default();
        for ident in idents {
            self.prefetched_ident_lookups
                .entry(ident.scheme.clone())
                .or_default()
                .insert(ident.value.clone());
            self.ident_owners
                .entry(ident.scheme.clone())
                .or_default()
                .insert(ident.value.clone(), entry_id.to_owned());
            owned.entry(ident.scheme.clone()).or_default().insert(ident.value.clone());
        }
        if let Some(mk) = url_match_key.filter(|s| !s.is_empty()) {
            self.present_url_match_keys.insert(mk.to_owned());
        }
    }

    fn invalidate_entry_after_fallback(
        &mut self,
        entry_id: &str,
        db_created: bool,
        idents: &[EntryIdentifier],
        url_match_key: Option<&str>,
    ) {
        self.prefetched_entry_ids.remove(entry_id);
        self.existing_entries.remove(entry_id);
        self.prefetched_owned_ident_ids.remove(entry_id);
        self.owned_idents.remove(entry_id);
        if db_created {
            self.prefetched_spec_ids.insert(entry_id.to_owned());
            self.prefetched_content_ids.insert(entry_id.to_owned());
            self.prefetched_state_ids.insert(entry_id.to_owned());
        } else {
            self.prefetched_content_ids.remove(entry_id);
            self.prefetched_state_ids.remove(entry_id);
        }
        self.existing_contents.remove(entry_id);
        self.existing_states.remove(entry_id);
        for ident in idents {
            self.invalidate_identifier_lookup(&ident.scheme, &ident.value);
        }
        if let Some(mk) = url_match_key.filter(|s| !s.is_empty()) {
            self.present_url_match_keys.insert(mk.to_owned());
        }
    }

    async fn get_existing_entry_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        entry_id: &str,
    ) -> Result<Option<ExistingEntryRow>> {
        if self.prefetched_entry_ids.contains(entry_id) {
            return Ok(self.existing_entries.get(entry_id).cloned());
        }
        let fetched: Option<ExistingEntryRow> = sqlx::query_as(
            "SELECT kind, title, creators_json, url, published_at, release_year,
                    summary, thumbnail_url, metadata_json, hlc, sync_seq
             FROM entries WHERE id = ?",
        )
        .bind(entry_id)
        .fetch_optional(&mut *tx)
        .await?;
        self.prefetched_entry_ids.insert(entry_id.to_owned());
        if let Some(ref row) = fetched {
            self.existing_entries.insert(entry_id.to_owned(), row.clone());
        }
        Ok(fetched)
    }

    async fn get_existing_content_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        entry_id: &str,
    ) -> Result<Option<ExistingContentRow>> {
        if self.prefetched_content_ids.contains(entry_id) {
            return Ok(self.existing_contents.get(entry_id).cloned());
        }
        let fetched: Option<ExistingContentRow> = sqlx::query_as(
            "SELECT COALESCE(content_html_zstd, content_html) AS content_html, content_type
             FROM entry_content WHERE entry_id = ?",
        )
        .bind(entry_id)
        .fetch_optional(&mut *tx)
        .await?;
        self.prefetched_content_ids.insert(entry_id.to_owned());
        if let Some(ref row) = fetched {
            self.existing_contents.insert(entry_id.to_owned(), row.clone());
        }
        Ok(fetched)
    }

    async fn get_existing_state_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        entry_id: &str,
    ) -> Result<Option<EntryStateRow>> {
        if self.prefetched_state_ids.contains(entry_id) {
            return Ok(self.existing_states.get(entry_id).cloned());
        }
        let fetched: Option<EntryStateRow> = sqlx::query_as(
            "SELECT inbox_state, read_at, progress, interaction_updated_at, hlc
             FROM entry_state WHERE entry_id = ?",
        )
        .bind(entry_id)
        .fetch_optional(&mut *tx)
        .await?;
        self.prefetched_state_ids.insert(entry_id.to_owned());
        if let Some(ref row) = fetched {
            self.existing_states.insert(entry_id.to_owned(), row.clone());
        }
        Ok(fetched)
    }
}

struct NormalizedFeedFields<'a> {
    feed_url: &'a str,
    raw_entry_title: &'a str,
    det_id: String,
    entry_hlc: String,
    fs_hlc: String,
    clean_feed_title: Option<&'a str>,
    clean_site_url: Option<&'a str>,
    clean_desc: Option<&'a str>,
    clean_thumb: Option<&'a str>,
    metadata: Option<&'a serde_json::Value>,
    clean_lang: Option<&'a str>,
    clean_err: Option<&'a str>,
    clean_polled_by: Option<&'a str>,
    clean_err_by: Option<&'a str>,
    clean_consecutive_failures: i64,
    interval: i64,
}

impl<'a> NormalizedFeedFields<'a> {
    fn from_sync(
        prep: &'a PreparedSyncEntry,
        fs: &'a SyncFeedSource,
        feed_url: &'a str,
        det_id: String,
        entry_hlc: String,
        fs_hlc: String,
    ) -> Self {
        let rec = &prep.record;
        let clean_feed_title = fs
            .feed_title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !is_url_placeholder_feed_title(s, feed_url))
            .or_else(|| {
                let t = rec.title.trim();
                (!t.is_empty() && !is_url_placeholder_feed_title(t, feed_url)).then_some(t)
            });
        let clean_site_url = fs
            .site_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && is_syncable_public_url(s));
        let clean_err = fs.last_error.as_deref().map(str::trim).filter(|s| !s.is_empty());
        Self {
            feed_url,
            raw_entry_title: rec.title.trim(),
            det_id,
            entry_hlc,
            fs_hlc,
            clean_feed_title,
            clean_site_url,
            clean_desc: prep.clean_summary.as_deref(),
            clean_thumb: prep.clean_thumb.as_deref(),
            metadata: rec.metadata.as_ref(),
            clean_lang: fs.language.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            clean_err,
            clean_polled_by: fs.last_polled_by.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            clean_err_by: clean_err
                .and_then(|_| fs.last_error_by.as_deref().map(str::trim).filter(|s| !s.is_empty())),
            clean_consecutive_failures: normalize_consecutive_failures(
                clean_err,
                fs.consecutive_failures,
            ),
            interval: fs.poll_interval.clamp(5, 1440),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum FeedUrlChangeDisposition {
    Unchanged,
    Apply,
    DeferredCollision,
}

struct ResolvedExistingFeedMerge<'a> {
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    merged_type: FeedType,
    target_feed_url: &'a str,
    title_outcome: FeedTitleMergeOutcome,
    inc_telemetry: PollTelemetrySnapshot,
    merged_telemetry: PollTelemetrySnapshot,
    telemetry_changed_for_effective_url: bool,
    target_site_url: Option<&'a str>,
    target_thumb: Option<&'a str>,
    merged_metadata_json: String,
    yt_channel_id: Option<String>,
}

impl ResolvedExistingFeedMerge<'_> {
    const fn apply_url_change(&self) -> bool {
        matches!(self.url_change, FeedUrlChangeDisposition::Apply)
    }

    const fn deferred_url_collision(&self) -> bool {
        matches!(self.url_change, FeedUrlChangeDisposition::DeferredCollision)
    }

    const fn target_kind(&self) -> EntryKind {
        entry_kind_for_feed_type(self.merged_type)
    }

    fn kind_mismatch(&self, existing: &ExistingFeedRow) -> bool {
        existing.entry_kind != self.target_kind()
    }

    fn entry_title_diverged(&self, existing: &ExistingFeedRow) -> bool {
        existing.entry_title != self.title_outcome.title
    }

    const fn clear_yt_channel_fields(&self) -> bool {
        self.apply_url_change()
            && matches!(self.merged_type, FeedType::Youtube)
            && self.yt_channel_id.is_none()
    }

    fn has_non_telemetry_changes(&self, existing: &ExistingFeedRow) -> bool {
        self.config_newer
            || self.kind_mismatch(existing)
            || self.apply_url_change()
            || self.title_outcome.feed_title.as_deref() != existing.feed_title.as_deref()
            || self.entry_title_diverged(existing)
            || self.merged_type != existing.source_type
            || self.target_site_url != existing.site_url.as_deref()
            || self.target_thumb != existing.entry_thumbnail_url.as_deref()
            || self.merged_metadata_json != existing.entry_metadata_json
    }

    fn resolve_final_entry_hlc<'a>(
        &self,
        existing: &'a ExistingFeedRow,
        fields: &'a NormalizedFeedFields<'_>,
        target_hlc: &'a str,
        minted_hlc: bool,
    ) -> &'a str {
        let target_entry_hlc = if self.deferred_url_collision() {
            existing.hlc.as_str()
        } else if minted_hlc
            || self.kind_mismatch(existing)
            || self.apply_url_change()
            || self.entry_title_diverged(existing)
        {
            max_hlc(&fields.entry_hlc, target_hlc)
        } else {
            fields.entry_hlc.as_str()
        };
        max_hlc(&existing.entry_hlc, target_entry_hlc)
    }

    fn is_clean_echo(
        &self,
        existing: &ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        podcast_settings: &crate::domain::PodcastFeedSettings,
        now: UtcDateTime,
        since_seq: i64,
    ) -> bool {
        existing.entry_sync_seq <= since_seq
            && compare_hlc(&fields.fs_hlc, &existing.hlc).is_gt()
            && compare_hlc(&fields.entry_hlc, &existing.entry_hlc).is_gt()
            && self.url_change == FeedUrlChangeDisposition::Unchanged
            && !self.kind_mismatch(existing)
            && !self.title_outcome.needs_heal_hlc_bump
            && self.title_outcome.feed_title.as_deref() == fs.feed_title.as_deref()
            && self.title_outcome.title == fields.raw_entry_title
            && self.merged_telemetry == self.inc_telemetry
            && self.target_site_url == fs.site_url.as_deref()
            && self.target_thumb == fields.clean_thumb
            && (fields.clean_lang.is_some() || existing.feed_language.is_none())
            && (fields.clean_desc.is_some() || existing.entry_summary.is_none())
            && self.config_newer
            && fs.has_podcast_settings()
            && fs.has_volume_boost()
            && self.yt_channel_id.is_none()
            && !self.clear_yt_channel_fields()
            && feed_echo_fields_match(fs, fields, podcast_settings, &self.merged_metadata_json, now)
    }
}

fn resolve_existing_feed_telemetry(
    existing: &ExistingFeedRow,
    fs: &SyncFeedSource,
    fields: &NormalizedFeedFields<'_>,
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    target_feed_url: &str,
    now: UtcDateTime,
) -> (PollTelemetrySnapshot, PollTelemetrySnapshot, bool, bool) {
    let apply_url_change = url_change == FeedUrlChangeDisposition::Apply;
    let poll_matches_effective_url =
        canonicalize_sync_url(fields.feed_url) == canonicalize_sync_url(target_feed_url);
    let target_active = if config_newer { fs.is_active } else { existing.is_active };
    let unarchived = !existing.is_active && target_active;
    let ex_telemetry_norm = PollTelemetrySnapshot {
        last_polled_at: existing.last_polled_at,
        last_polled_by: existing.last_polled_by.clone(),
        last_error: existing.last_error.clone(),
        last_error_by: existing.last_error_by.clone(),
        consecutive_failures: existing.consecutive_failures,
    }
    .normalized();
    let inc_telemetry = PollTelemetrySnapshot {
        last_polled_at: fs.last_polled_at,
        last_polled_by: fields.clean_polled_by.map(str::to_owned),
        last_error: fields.clean_err.map(str::to_owned),
        last_error_by: fields.clean_err_by.map(str::to_owned),
        consecutive_failures: fields.clean_consecutive_failures,
    };
    let merged_telemetry = if poll_matches_effective_url {
        resolve_merged_poll_telemetry(
            &ex_telemetry_norm,
            &inc_telemetry,
            now,
            config_newer,
            apply_url_change,
            unarchived,
        )
    } else {
        ex_telemetry_norm.clone()
    };
    let changed = poll_matches_effective_url && merged_telemetry != ex_telemetry_norm;
    (inc_telemetry, merged_telemetry, poll_matches_effective_url, changed)
}

fn resolve_existing_feed_merge<'a>(
    existing: &'a ExistingFeedRow,
    fs: &SyncFeedSource,
    fields: &'a NormalizedFeedFields<'a>,
    config_newer: bool,
    url_change: FeedUrlChangeDisposition,
    now: UtcDateTime,
) -> ResolvedExistingFeedMerge<'a> {
    let entry_newer = lww_incoming_wins(&fields.entry_hlc, &existing.entry_hlc);
    let merged_type = if config_newer { fs.source_type } else { existing.source_type };
    let apply_url_change = url_change == FeedUrlChangeDisposition::Apply;
    let deferred_url_collision = url_change == FeedUrlChangeDisposition::DeferredCollision;
    let target_feed_url =
        if apply_url_change { fields.feed_url } else { existing.feed_url.as_str() };

    let title_outcome = resolve_merged_feed_source_title(&FeedTitleMergeInput {
        existing_feed_title: existing.feed_title.clone(),
        existing_entry_title: Some(existing.entry_title.clone()),
        existing_feed_url: existing.feed_url.clone(),
        incoming_feed_title: fs.feed_title.clone(),
        incoming_entry_title: (!fields.raw_entry_title.is_empty())
            .then(|| fields.raw_entry_title.to_owned()),
        incoming_feed_url: fields.feed_url.to_owned(),
        target_feed_url: target_feed_url.to_owned(),
        config_wins: config_newer,
        url_changed: apply_url_change,
        deferred_url_collision,
    });

    let (
        inc_telemetry,
        merged_telemetry,
        poll_matches_effective_url,
        telemetry_changed_for_effective_url,
    ) = resolve_existing_feed_telemetry(
        existing,
        fs,
        fields,
        config_newer,
        url_change,
        target_feed_url,
        now,
    );

    let existing_clean_site_url =
        existing.site_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let target_site_url = if apply_url_change {
        fields.clean_site_url
    } else if !poll_matches_effective_url {
        existing_clean_site_url
    } else if config_newer {
        fields.clean_site_url.or(existing_clean_site_url)
    } else {
        existing_clean_site_url.or(fields.clean_site_url)
    };

    let existing_edited_hlc = extract_entry_edited_hlc(&existing.entry_metadata_json);
    let incoming_edited_hlc = extract_entry_edited_hlc_from_value(fields.metadata);
    let edit_authority =
        resolve_edit_merge_authority(existing_edited_hlc.as_deref(), incoming_edited_hlc);

    let existing_clean_thumb =
        existing.entry_thumbnail_url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let target_thumb = if apply_url_change {
        fields.clean_thumb
    } else if !poll_matches_effective_url {
        existing_clean_thumb
    } else {
        match edit_authority {
            EditMergeAuthority::IncomingEdit => fields.clean_thumb,
            EditMergeAuthority::ExistingEdit => existing_clean_thumb,
            EditMergeAuthority::Unedited => {
                if entry_newer {
                    fields.clean_thumb.or(existing_clean_thumb)
                } else {
                    existing_clean_thumb.or(fields.clean_thumb)
                }
            }
        }
    };

    let merged_metadata_json = if apply_url_change || poll_matches_effective_url {
        let meta_incoming_wins = edit_authority == EditMergeAuthority::IncomingEdit
            || (edit_authority == EditMergeAuthority::Unedited && entry_newer);
        merge_entry_metadata_json(
            &existing.entry_metadata_json,
            fields.metadata,
            meta_incoming_wins,
        )
    } else {
        existing.entry_metadata_json.clone()
    };
    let yt_channel_id = (merged_type == FeedType::Youtube)
        .then(|| crate::util::media_urls::extract_youtube_channel_id(target_feed_url))
        .flatten();

    ResolvedExistingFeedMerge {
        config_newer,
        url_change,
        merged_type,
        target_feed_url,
        title_outcome,
        inc_telemetry,
        merged_telemetry,
        telemetry_changed_for_effective_url,
        target_site_url,
        target_thumb,
        merged_metadata_json,
        yt_channel_id,
    }
}

fn feed_echo_fields_match(
    fs: &SyncFeedSource,
    fields: &NormalizedFeedFields<'_>,
    podcast_settings: &crate::domain::PodcastFeedSettings,
    persisted_meta_json: &str,
    now: UtcDateTime,
) -> bool {
    clamp_incoming_timestamp_opt(fs.last_polled_at, now) == fs.last_polled_at
        && fields.clean_err == fs.last_error.as_deref()
        && fields.clean_polled_by == fs.last_polled_by.as_deref()
        && fields.clean_err_by == fs.last_error_by.as_deref()
        && fields.clean_consecutive_failures == fs.consecutive_failures
        && fields.clean_lang == fs.language.as_deref()
        && fields.interval == fs.poll_interval
        && fs.show_in_inbox.is_some()
        && podcast_settings_match_raw(fs, podcast_settings)
        && metadata_json_matches_incoming(persisted_meta_json, fields.metadata)
}

struct ReconcileIdentContext<'a> {
    existing_id: &'a str,
    existing: &'a ExistingEntryRow,
    merged: &'a ExistingEntryRow,
    authority: EditMergeAuthority,
    content_incoming_wins: bool,
    incoming_omits_url: bool,
    existing_omits_url: bool,
    work_idents: &'a [EntryIdentifier],
}

struct TagMergeInput<'a> {
    clean_name: &'a str,
    nat_key: &'a str,
    tag_slug: String,
    parsed_color: Option<String>,
    entry_hlc: String,
}

struct WorkMergeTarget<'a> {
    target_kind: EntryKind,
    final_title: &'a str,
    entry_hlc: &'a str,
    now: UtcDateTime,
}

#[allow(clippy::struct_excessive_bools)]
struct WorkUpsertOutcome {
    target_id: String,
    was_created_new: bool,
    db_created_new: bool,
    incoming_won_entry_hlc: bool,
    entry_row_clean: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ItemTombstoneAction {
    Allow,
    SuppressPayload,
    SkipEntry,
}

struct FeedMergeOutcome {
    local_id: String,
    effective_url: String,
    url_changed: bool,
    deferred_url_collision: bool,
    is_clean_echo: bool,
}

type Pass1aPartition<'a> = (
    Vec<(&'a PreparedSyncEntry, &'a SyncCollectionSpec)>,
    Vec<(&'a PreparedSyncEntry, &'a SyncFeedSource)>,
    Vec<(&'a PreparedSyncEntry, &'a SyncFeedSource)>,
);

fn partition_pass_1a_entries<'a>(
    entries: &'a [PreparedSyncEntry],
    feed_url_by_id: &HashMap<String, String>,
    pending_merges: &mut Vec<(&'a PreparedSyncEntry, String)>,
) -> Pass1aPartition<'a> {
    let mut existing_feeds = Vec::new();
    let mut new_feeds = Vec::new();
    let mut spec_entries = Vec::new();
    for prep in entries {
        let rec = &prep.record;
        if let Some(target_merge) =
            rec.merged_into_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            pending_merges.push((prep, target_merge.to_owned()));
            continue;
        }
        if let Some(ref fs) = rec.feed_source {
            if feed_url_by_id.contains_key(rec.id.trim()) {
                existing_feeds.push((prep, fs));
            } else {
                new_feeds.push((prep, fs));
            }
        } else if let Some(ref cs) = rec.collection_spec {
            spec_entries.push((prep, cs));
        }
    }
    (spec_entries, existing_feeds, new_feeds)
}

fn record_feed_url_mapping(
    feed_url_by_id: &mut HashMap<String, String>,
    raw_incoming_id: &str,
    outcome: FeedMergeOutcome,
) {
    feed_url_by_id.insert(outcome.local_id, outcome.effective_url.clone());
    let trimmed = raw_incoming_id.trim();
    if !trimmed.is_empty() {
        feed_url_by_id.insert(trimmed.to_owned(), outcome.effective_url);
    }
}

impl SyncRepo<'_> {
    pub(super) async fn merge_incoming_entries_in_tx(
        tx: &mut WriteTx<'_>,
        entries: &[PreparedSyncEntry],
        incoming_memberships: &[SyncCollectionEntryRecord],
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<InsertedItemCandidate>> {
        let mut pending_merges: Vec<(&PreparedSyncEntry, String)> = Vec::new();
        let needs_feed_map = entries.iter().any(|e| e.record.feed_source.is_some())
            || !incoming_memberships.is_empty()
            || (ctx.echo_skip.is_some() && !entries.is_empty());
        let mut feed_url_by_id: HashMap<String, String> = if needs_feed_map {
            sqlx::query_as::<_, (String, String)>(
                "SELECT collection_id, feed_url FROM feed_sources",
            )
            .fetch_all(tx.conn())
            .await?
            .into_iter()
            .collect()
        } else {
            HashMap::new()
        };

        // Pass 1a: Feeds (existing local collection_ids first, retrying deferred URL swaps,
        // then new/URL-matched feeds), Tags, and Manual Lists/Want Collections so parent IDs map cleanly
        let (spec_entries, existing_feeds, new_feeds) =
            partition_pass_1a_entries(entries, &feed_url_by_id, &mut pending_merges);
        Self::merge_pass_1a_feeds_in_tx(tx, existing_feeds, new_feeds, &mut feed_url_by_id, ctx)
            .await?;
        for (prep, cs) in spec_entries {
            Self::merge_collection_spec_entry_in_tx(tx.conn(), prep, cs, ctx).await?;
        }

        // Map entry_id -> candidate parent feed_id from incoming `collection_entries`
        let incoming_parent_feed =
            build_incoming_parent_feed_map(incoming_memberships, &feed_url_by_id);

        // Pass 1b: Regular Catalog Works & Inbox Items
        let inserted_candidates = Self::merge_pass_1b_entries_in_tx(
            tx,
            entries,
            &incoming_parent_feed,
            &feed_url_by_id,
            ctx,
        )
        .await?;

        // Pass 2: Merge redirects (`merged_into_id`)
        Self::apply_pending_merges_in_tx(tx, &pending_merges, ctx).await?;

        Ok(inserted_candidates)
    }

    async fn merge_pass_1b_entries_in_tx(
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

    async fn merge_pass_1a_feeds_in_tx(
        tx: &mut WriteTx<'_>,
        existing_feeds: Vec<(&PreparedSyncEntry, &SyncFeedSource)>,
        new_feeds: Vec<(&PreparedSyncEntry, &SyncFeedSource)>,
        feed_url_by_id: &mut HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let mut moved_feeds: Vec<(String, String)> = Vec::new();
        let mut pending_existing = existing_feeds;
        loop {
            let mut next_deferred: Vec<(&PreparedSyncEntry, &SyncFeedSource)> = Vec::new();
            let prev_len = pending_existing.len();
            for (prep, fs) in pending_existing {
                if let Some(outcome) =
                    Self::merge_single_feed_entry_in_tx(tx, prep, fs, ctx).await?
                {
                    if outcome.url_changed {
                        moved_feeds.push((outcome.local_id.clone(), outcome.effective_url.clone()));
                    }
                    if outcome.deferred_url_collision {
                        next_deferred.push((prep, fs));
                    }
                    record_feed_url_mapping(feed_url_by_id, &prep.record.id, outcome);
                }
            }
            if next_deferred.is_empty() || next_deferred.len() >= prev_len {
                break;
            }
            pending_existing = next_deferred;
        }
        for (prep, fs) in new_feeds {
            if let Some(outcome) = Self::merge_single_feed_entry_in_tx(tx, prep, fs, ctx).await? {
                if outcome.url_changed {
                    moved_feeds.push((outcome.local_id.clone(), outcome.effective_url.clone()));
                }
                record_feed_url_mapping(feed_url_by_id, &prep.record.id, outcome);
            }
        }
        for (local_fid, new_url) in moved_feeds {
            Self::enforce_item_tombstones_for_feed_in_tx(tx, &local_fid, &new_url, ctx).await?;
        }
        Ok(())
    }

    async fn merge_collection_spec_entry_in_tx(
        tx: &mut SqliteConnection,
        prep: &PreparedSyncEntry,
        cs: &SyncCollectionSpec,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let rec = &prep.record;
        match cs.role {
            CollectionRole::Tag => {
                Self::merge_single_tag_entry_in_tx(tx, prep, cs, ctx).await?;
            }
            CollectionRole::List | CollectionRole::Want if !cs.is_dynamic() => {
                Self::merge_single_collection_entry_in_tx(tx, prep, cs, ctx).await?;
            }
            CollectionRole::System
                if !cs.is_dynamic()
                    && (rec.id.trim() == STARRED_COLLECTION_ID
                        || cs
                            .slug
                            .as_deref()
                            .is_some_and(|s| s.trim().eq_ignore_ascii_case("starred"))) =>
            {
                let mut upgraded = cs.clone();
                upgraded.role = CollectionRole::List;
                Self::merge_single_collection_entry_in_tx(tx, prep, &upgraded, ctx).await?;
            }
            CollectionRole::Feed
            | CollectionRole::System
            | CollectionRole::List
            | CollectionRole::Want => {}
        }
        Ok(())
    }

    #[allow(clippy::too_many_lines)]
    async fn merge_single_feed_entry_in_tx(
        tx: &mut WriteTx<'_>,
        prep: &PreparedSyncEntry,
        fs: &SyncFeedSource,
        ctx: &mut MergeContext<'_>,
    ) -> Result<Option<FeedMergeOutcome>> {
        let rec = &prep.record;
        let feed_url = fs.feed_url.trim();
        if feed_url.is_empty() {
            return Ok(None);
        }
        let nat_key = feed_natural_key(feed_url);
        let entry_hlc = resolve_or_synthesize_hlc(
            &rec.hlc,
            rec.updated_at.or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        );
        let fs_hlc = if fs.hlc.trim().is_empty() {
            entry_hlc.clone()
        } else {
            resolve_or_synthesize_hlc(
                &fs.hlc,
                rec.updated_at.or(rec.created_at),
                ctx.now,
                ctx.peer_id,
            )
        };
        let effective_hlc = max_hlc(&entry_hlc, &fs_hlc);

        let incoming_id = rec.id.trim();
        let det_id = deterministic_feed_id(feed_url);
        if Self::check_and_clear_any_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::Feed,
            &[&nat_key, incoming_id],
            effective_hlc,
        )
        .await?
        {
            if !incoming_id.is_empty() {
                ctx.echo(|s| s.entries.taint(incoming_id.to_owned()));
            }
            ctx.echo(|s| s.entries.taint(det_id.clone()));
            return Ok(None);
        }

        let existing: Option<ExistingFeedRow> = sqlx::query_as(
            "SELECT fs.collection_id, fs.feed_url, fs.source_type, e.kind AS entry_kind,
                    fs.feed_title, fs.site_url, fs.language AS feed_language,
                    e.title AS entry_title, e.summary AS entry_summary,
                    e.thumbnail_url AS entry_thumbnail_url, e.metadata_json AS entry_metadata_json,
                    fs.last_polled_at, fs.last_polled_by, fs.last_error, fs.last_error_by,
                    fs.consecutive_failures, fs.is_active, fs.include_shorts,
                    fs.fetch_full_content, fs.show_in_inbox, fs.hlc, e.hlc AS entry_hlc,
                    e.sync_seq AS entry_sync_seq
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
                OR fs.feed_url = ?
                OR (? = '' AND fs.collection_id = ?)
             ORDER BY CASE
                 WHEN fs.collection_id = ? THEN 0
                 WHEN fs.feed_url = ? THEN 1
                 ELSE 2
             END
             LIMIT 1",
        )
        .bind(incoming_id)
        .bind(feed_url)
        .bind(incoming_id)
        .bind(&det_id)
        .bind(incoming_id)
        .bind(feed_url)
        .fetch_optional(tx.conn())
        .await?;

        let fields = NormalizedFeedFields::from_sync(prep, fs, feed_url, det_id, entry_hlc, fs_hlc);

        let outcome = if let Some(existing_feed) = existing {
            Self::update_existing_feed_in_tx(tx, existing_feed, fs, &fields, ctx.now, ctx.since_seq)
                .await?
        } else {
            Self::insert_new_feed_in_tx(
                tx,
                incoming_id,
                rec.created_at,
                fs,
                &fields,
                ctx.now,
                ctx.echo_skip.is_some(),
            )
            .await?
        };
        let expected_kind = entry_kind_for_feed_type(fs.source_type);
        let is_clean = outcome.is_clean_echo
            && !prep.server_modified
            && !incoming_id.is_empty()
            && rec.id == outcome.local_id
            && rec.kind == expected_kind
            && rec.creators.is_empty()
            && rec.url.is_none()
            && rec.published_at.is_none()
            && rec.release_year.is_none()
            && rec.content.is_none()
            && rec.state.is_none()
            && !rec.hlc.trim().is_empty()
            && fields.entry_hlc == rec.hlc.trim()
            && !fs.hlc.trim().is_empty()
            && fields.fs_hlc == fs.hlc.trim()
            && fs.feed_url == fields.feed_url
            && rec.title == fields.raw_entry_title
            && !outcome.url_changed
            && !outcome.deferred_url_collision;
        ctx.echo(|s| s.entries.record(outcome.local_id.clone(), is_clean));
        ctx.id_resolver.record(&rec.id, &outcome.local_id);
        Ok(Some(outcome))
    }

    async fn update_feed_poll_telemetry_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        telemetry: &PollTelemetrySnapshot,
    ) -> Result<()> {
        sqlx::query(
            "UPDATE feed_sources
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = ?,
                 last_error_by = ?,
                 consecutive_failures = ?
             WHERE collection_id = ?",
        )
        .bind(telemetry.last_polled_at)
        .bind(telemetry.last_polled_by.as_deref())
        .bind(telemetry.last_error.as_deref())
        .bind(telemetry.last_error_by.as_deref())
        .bind(telemetry.consecutive_failures)
        .bind(collection_id)
        .execute(conn)
        .await?;
        Ok(())
    }

    async fn can_apply_synced_feed_url_change_in_tx(
        tx: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        incoming_url: &str,
    ) -> Result<bool> {
        let incoming_nat_key = feed_natural_key(incoming_url);
        let conflicting_owner: Option<String> = sqlx::query_scalar(
            "SELECT fs.collection_id FROM feed_sources fs
             WHERE fs.collection_id != ?
               AND (fs.feed_url = ? OR EXISTS (
                   SELECT 1 FROM entry_identifiers ei
                   WHERE ei.entry_id = fs.collection_id
                     AND ei.scheme = 'feed_url'
                     AND ei.value = ?
               ))
             LIMIT 1",
        )
        .bind(&existing.collection_id)
        .bind(incoming_url)
        .bind(&incoming_nat_key)
        .fetch_optional(&mut *tx)
        .await?;
        if conflicting_owner.is_some() {
            tracing::warn!(
                collection_id = %existing.collection_id,
                incoming_url = %incoming_url,
                "Skipping synced feed_url update due to conflict with another subscribed feed"
            );
            return Ok(false);
        }
        Ok(true)
    }

    async fn update_existing_feed_in_tx(
        tx: &mut WriteTx<'_>,
        existing: ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        now: UtcDateTime,
        since_seq: i64,
    ) -> Result<FeedMergeOutcome> {
        let config_newer = lww_incoming_wins(&fields.fs_hlc, &existing.hlc);
        let url_change = if config_newer && fields.feed_url != existing.feed_url {
            if Self::can_apply_synced_feed_url_change_in_tx(tx.conn(), &existing, fields.feed_url)
                .await?
            {
                FeedUrlChangeDisposition::Apply
            } else {
                FeedUrlChangeDisposition::DeferredCollision
            }
        } else {
            FeedUrlChangeDisposition::Unchanged
        };
        let plan =
            resolve_existing_feed_merge(&existing, fs, fields, config_newer, url_change, now);

        if !plan.has_non_telemetry_changes(&existing) {
            if plan.telemetry_changed_for_effective_url {
                Self::update_feed_poll_telemetry_in_tx(
                    tx.conn(),
                    &existing.collection_id,
                    &plan.merged_telemetry,
                )
                .await?;
            }
            return Ok(FeedMergeOutcome {
                local_id: existing.collection_id,
                effective_url: existing.feed_url,
                url_changed: false,
                deferred_url_collision: false,
                is_clean_echo: false,
            });
        }

        let incoming_podcast_settings = fs.sanitized_podcast_settings();
        // Advance HLC when healing/guarding a placeholder title out-of-LWW-order so every peer
        // (including legacy peers holding the poisoned URL at `existing.hlc` or `fields.fs_hlc`)
        // converges to the healed title. Do not advance on a deferred URL collision.
        let minted_hlc = if plan.title_outcome.needs_heal_hlc_bump {
            let now_ms = now.timestamp_millis();
            tx.witness_hlc(&existing.hlc, now_ms).await?;
            tx.witness_hlc(&fields.fs_hlc, now_ms).await?;
            tx.witness_hlc(&fields.entry_hlc, now_ms).await?;
            Some(tx.next_hlc_at(now_ms).await?)
        } else {
            None
        };
        let fallback_hlc = if config_newer && !plan.deferred_url_collision() {
            fields.fs_hlc.as_str()
        } else {
            existing.hlc.as_str()
        };
        let target_hlc = minted_hlc.as_deref().unwrap_or(fallback_hlc);
        Self::persist_existing_feed_source_in_tx(
            tx.conn(),
            &existing,
            fs,
            fields,
            &plan,
            &incoming_podcast_settings,
            target_hlc,
        )
        .await?;

        Self::sync_existing_feed_identifiers_in_tx(tx.conn(), &existing, &plan).await?;

        let final_entry_hlc =
            plan.resolve_final_entry_hlc(&existing, fields, target_hlc, minted_hlc.is_some());
        Self::persist_existing_feed_entry_in_tx(
            tx.conn(),
            &existing.collection_id,
            fields,
            &plan,
            now,
            final_entry_hlc,
        )
        .await?;

        let is_clean_echo = minted_hlc.is_none()
            && final_entry_hlc == fields.entry_hlc
            && target_hlc == fields.fs_hlc
            && plan.is_clean_echo(
                &existing,
                fs,
                fields,
                &incoming_podcast_settings,
                now,
                since_seq,
            );
        let effective_url = plan.target_feed_url.to_owned();
        let url_changed = plan.apply_url_change();
        let deferred_url_collision = plan.deferred_url_collision();
        Ok(FeedMergeOutcome {
            local_id: existing.collection_id,
            effective_url,
            url_changed,
            deferred_url_collision,
            is_clean_echo,
        })
    }

    async fn persist_existing_feed_source_in_tx(
        conn: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        plan: &ResolvedExistingFeedMerge<'_>,
        incoming_podcast_settings: &crate::domain::PodcastFeedSettings,
        target_hlc: &str,
    ) -> Result<()> {
        let config_newer = plan.config_newer;
        let target_active = if config_newer { fs.is_active } else { existing.is_active };
        let target_include_shorts =
            if config_newer { fs.include_shorts } else { existing.include_shorts };
        let target_fetch_full_content =
            if config_newer { fs.fetch_full_content } else { existing.fetch_full_content };
        let target_show_in_inbox = if config_newer {
            fs.show_in_inbox.unwrap_or(existing.show_in_inbox)
        } else {
            existing.show_in_inbox
        };
        let apply_podcast_settings = config_newer && fs.has_podcast_settings();
        let apply_volume_boost = config_newer && fs.has_volume_boost();
        sqlx::query(
            "UPDATE feed_sources
             SET feed_url = ?,
                 source_type = ?,
                 feed_title = ?,
                 site_url = ?,
                 language = CASE WHEN ? THEN COALESCE(?, language) ELSE COALESCE(language, ?) END,
                 poll_interval = CASE WHEN ? THEN ? ELSE poll_interval END,
                 is_active = ?,
                 include_shorts = ?,
                 fetch_full_content = ?,
                 show_in_inbox = ?,
                 auto_download_episodes = CASE WHEN ? THEN ? ELSE auto_download_episodes END,
                 custom_playback_speed = CASE WHEN ? THEN ? ELSE custom_playback_speed END,
                 skip_intro_secs = CASE WHEN ? THEN ? ELSE skip_intro_secs END,
                 skip_ending_secs = CASE WHEN ? THEN ? ELSE skip_ending_secs END,
                 skip_silence = CASE WHEN ? THEN ? ELSE skip_silence END,
                 volume_boost = CASE WHEN ? THEN ? ELSE volume_boost END,
                 new_episodes_action = CASE WHEN ? THEN ? ELSE new_episodes_action END,
                 include_filter = CASE WHEN ? THEN ? ELSE include_filter END,
                 exclude_filter = CASE WHEN ? THEN ? ELSE exclude_filter END,
                 min_duration_secs = CASE WHEN ? THEN ? ELSE min_duration_secs END,
                 last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = ?,
                 last_error_by = ?,
                 consecutive_failures = ?,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(plan.target_feed_url)
        .bind(plan.merged_type)
        .bind(plan.title_outcome.feed_title.as_deref())
        .bind(plan.target_site_url)
        .bind(config_newer)
        .bind(fields.clean_lang)
        .bind(fields.clean_lang)
        .bind(config_newer)
        .bind(fields.interval)
        .bind(target_active)
        .bind(target_include_shorts)
        .bind(target_fetch_full_content)
        .bind(target_show_in_inbox)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.auto_download_episodes)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.custom_playback_speed)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_intro_secs)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_ending_secs)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.skip_silence)
        .bind(apply_volume_boost)
        .bind(incoming_podcast_settings.volume_boost)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.new_episodes_action)
        .bind(apply_podcast_settings)
        .bind(&incoming_podcast_settings.include_filter)
        .bind(apply_podcast_settings)
        .bind(&incoming_podcast_settings.exclude_filter)
        .bind(apply_podcast_settings)
        .bind(incoming_podcast_settings.min_duration_secs)
        .bind(plan.merged_telemetry.last_polled_at)
        .bind(plan.merged_telemetry.last_polled_by.as_deref())
        .bind(plan.merged_telemetry.last_error.as_deref())
        .bind(plan.merged_telemetry.last_error_by.as_deref())
        .bind(plan.merged_telemetry.consecutive_failures)
        .bind(target_hlc)
        .bind(&existing.collection_id)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    async fn sync_existing_feed_identifiers_in_tx(
        conn: &mut SqliteConnection,
        existing: &ExistingFeedRow,
        plan: &ResolvedExistingFeedMerge<'_>,
    ) -> Result<()> {
        let yt_channel_id = plan.yt_channel_id.as_deref();
        if plan.apply_url_change() {
            let new_nat_key = feed_natural_key(plan.target_feed_url);
            entries_core::replace_entry_identifier_in_tx(
                conn,
                &existing.collection_id,
                "feed_url",
                &new_nat_key,
            )
            .await?;
            if let Some(cid) = yt_channel_id {
                entries_core::replace_entry_identifier_in_tx(
                    conn,
                    &existing.collection_id,
                    "youtube",
                    cid,
                )
                .await?;
            } else if plan.clear_yt_channel_fields() {
                sqlx::query(
                    "DELETE FROM entry_identifiers WHERE scheme = 'youtube' AND entry_id = ?",
                )
                .bind(&existing.collection_id)
                .execute(&mut *conn)
                .await?;
            }
            SyncRepo::copy_item_tombstones_for_feed_url_change(
                conn,
                &existing.feed_url,
                plan.target_feed_url,
            )
            .await?;
            if !is_syncable_public_url(&existing.feed_url)
                && is_syncable_public_url(plan.target_feed_url)
            {
                FeedRepo::bump_feed_member_sync_and_content_seq_in_tx(
                    conn,
                    &existing.collection_id,
                )
                .await?;
            }
        } else if let Some(cid) = yt_channel_id {
            entries_core::upsert_entry_identifier_in_tx(
                conn,
                &existing.collection_id,
                "youtube",
                cid,
            )
            .await?;
        }
        Ok(())
    }

    async fn persist_existing_feed_entry_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        fields: &NormalizedFeedFields<'_>,
        plan: &ResolvedExistingFeedMerge<'_>,
        now: UtcDateTime,
        final_entry_hlc: &str,
    ) -> Result<()> {
        let clear_yt_channel_fields = plan.clear_yt_channel_fields();
        let yt_channel_url = plan
            .yt_channel_id
            .as_deref()
            .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let yt_url_match_key =
            yt_channel_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);
        sqlx::query(
            "UPDATE entries
             SET kind = ?,
                 title = ?,
                 url = CASE WHEN ? THEN NULL ELSE COALESCE(?, url) END,
                 url_match_key = CASE WHEN ? THEN NULL ELSE COALESCE(?, url_match_key) END,
                 summary = CASE WHEN ? THEN COALESCE(?, summary) ELSE COALESCE(summary, ?) END,
                 thumbnail_url = ?,
                 metadata_json = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(plan.target_kind())
        .bind(plan.title_outcome.title.as_str())
        .bind(clear_yt_channel_fields)
        .bind(yt_channel_url.as_deref())
        .bind(clear_yt_channel_fields)
        .bind(yt_url_match_key.as_deref())
        .bind(plan.config_newer)
        .bind(fields.clean_desc)
        .bind(fields.clean_desc)
        .bind(plan.target_thumb)
        .bind(&plan.merged_metadata_json)
        .bind(now)
        .bind(final_entry_hlc)
        .bind(collection_id)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    async fn insert_new_feed_in_tx(
        tx: &mut WriteTx<'_>,
        incoming_id: &str,
        rec_created_at: Option<UtcDateTime>,
        fs: &SyncFeedSource,
        fields: &NormalizedFeedFields<'_>,
        now: UtcDateTime,
        track_echo: bool,
    ) -> Result<FeedMergeOutcome> {
        let candidate_id =
            if uuid::Uuid::parse_str(incoming_id).is_ok() { incoming_id } else { &fields.det_id };
        let taken: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE collection_id = ? LIMIT 1")
                .bind(candidate_id)
                .fetch_optional(tx.conn())
                .await?;
        let local_id = if taken.is_some() {
            uuid::Uuid::new_v4().to_string()
        } else {
            candidate_id.to_owned()
        };
        let existed_in_entries = if track_echo {
            sqlx::query_scalar::<_, i64>("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                .bind(&local_id)
                .fetch_optional(tx.conn())
                .await?
                .is_some()
        } else {
            false
        };
        let created_at = clamp_incoming_timestamp(rec_created_at.unwrap_or(now), now);
        let clamped_polled_at = clamp_incoming_timestamp_opt(fs.last_polled_at, now);
        let podcast_settings = fs.sanitized_podcast_settings();
        FeedRepo::insert_feed_in_tx(
            tx,
            &NewFeedRow {
                id: &local_id,
                feed_url: fields.feed_url,
                site_url: fields.clean_site_url,
                feed_type: fs.source_type,
                title: fields.clean_feed_title,
                description: fields.clean_desc,
                thumbnail_url: fields.clean_thumb,
                language: fields.clean_lang,
                poll_interval: fields.interval,
                is_active: fs.is_active,
                include_shorts: fs.include_shorts,
                fetch_full_content: fs.fetch_full_content,
                show_in_inbox: fs.show_in_inbox.unwrap_or(true),
                podcast_settings: podcast_settings.clone(),
                last_polled: clamped_polled_at,
                last_polled_by: fields.clean_polled_by,
                last_error: fields.clean_err,
                last_error_by: fields.clean_err_by,
                consecutive_failures: fields.clean_consecutive_failures,
                created_at,
                updated_at: now,
                entry_hlc: Some(&fields.entry_hlc),
                feed_hlc: Some(&fields.fs_hlc),
            },
        )
        .await?;
        let persisted_meta_json = if fields.metadata.is_some() {
            let merged_meta = merge_entry_metadata_json("{}", fields.metadata, true);
            if merged_meta != "{}" {
                sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
                    .bind(&merged_meta)
                    .bind(&local_id)
                    .execute(tx.conn())
                    .await?;
            }
            merged_meta
        } else {
            "{}".to_owned()
        };

        let persisted_entry_title = fields.clean_feed_title.unwrap_or(fields.feed_url);
        let is_clean_echo = !existed_in_entries
            && local_id == incoming_id
            && fields.raw_entry_title == persisted_entry_title
            && rec_created_at == Some(created_at)
            && fields.clean_feed_title == fs.feed_title.as_deref()
            && fields.clean_site_url == fs.site_url.as_deref()
            && fs.source_type != FeedType::Youtube
            && feed_echo_fields_match(fs, fields, &podcast_settings, &persisted_meta_json, now);
        Ok(FeedMergeOutcome {
            local_id,
            effective_url: fields.feed_url.to_owned(),
            url_changed: false,
            deferred_url_collision: false,
            is_clean_echo,
        })
    }

    async fn merge_single_tag_entry_in_tx(
        tx: &mut SqliteConnection,
        prep: &PreparedSyncEntry,
        cs: &SyncCollectionSpec,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let rec = &prep.record;
        let clean_name = rec.title.trim();
        if clean_name.is_empty() {
            return Ok(());
        }
        let nat_key = tag_natural_key(clean_name);
        let entry_hlc = resolve_or_synthesize_hlc(
            &rec.hlc,
            rec.updated_at.or(rec.created_at),
            ctx.now,
            ctx.peer_id,
        );

        if Self::check_and_clear_tombstone_in_tx(tx, ActivityEntityType::Tag, &nat_key, &entry_hlc)
            .await?
        {
            let trimmed_id = rec.id.trim();
            if !trimmed_id.is_empty() {
                ctx.echo(|s| s.entries.taint(trimmed_id.to_owned()));
            }
            return Ok(());
        }

        let det_id = deterministic_tag_id(clean_name);
        let tag_slug = format!("tag:{nat_key}");
        let rec_id = rec.id.trim();
        let parsed_color: Option<String> =
            HexColor::from_stored_tolerant(cs.color.as_deref()).map(String::from);

        ctx.tag_index.ensure_loaded(&mut *tx).await?;
        let found = ctx.tag_index.find_live_for_merge(&det_id, &tag_slug, &nat_key, rec_id);
        let base_clean = !prep.server_modified
            && !rec_id.is_empty()
            && rec.id == rec_id
            && rec.kind == EntryKind::Collection
            && rec.creators.is_empty()
            && rec.url.is_none()
            && rec.published_at.is_none()
            && rec.release_year.is_none()
            && rec.summary.is_none()
            && rec.thumbnail_url.is_none()
            && rec.metadata.is_none()
            && rec.content.is_none()
            && rec.state.is_none()
            && !rec.hlc.trim().is_empty()
            && entry_hlc == rec.hlc.trim()
            && clean_name == rec.title
            && parsed_color == cs.color
            && cs.slug.as_deref() == Some(tag_slug.as_str());
        let tag_input =
            TagMergeInput { clean_name, nat_key: &nat_key, tag_slug, parsed_color, entry_hlc };

        let (local_id, is_clean) = if let Some(existing_tag) = found {
            let local_id = existing_tag.id.clone();
            let ex_sync_seq = existing_tag.sync_seq;
            let ex_hlc = existing_tag.hlc.clone();
            let ex_has_color = existing_tag.color.is_some();
            let inc_has_color = tag_input.parsed_color.is_some();
            let incoming_hlc = tag_input.entry_hlc.clone();
            let no_slug_conflict = if lww_incoming_wins(&tag_input.entry_hlc, &existing_tag.hlc) {
                Self::update_existing_tag_in_tx(tx, existing_tag, tag_input, ctx).await?
            } else {
                false
            };
            let is_clean = base_clean
                && rec_id == local_id
                && ex_sync_seq <= ctx.since_seq
                && compare_hlc(&incoming_hlc, &ex_hlc).is_gt()
                && no_slug_conflict
                && (inc_has_color || !ex_has_color);
            (local_id, is_clean)
        } else {
            let existed_in_entries = if ctx.echo_skip.is_some() {
                sqlx::query_scalar::<_, i64>("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                    .bind(&det_id)
                    .fetch_optional(&mut *tx)
                    .await?
                    .is_some()
            } else {
                false
            };
            let created_input = rec.created_at.unwrap_or(ctx.now);
            let safe_created_at = clamp_incoming_timestamp(created_input, ctx.now);
            let local_id =
                Self::insert_new_tag_in_tx(tx, det_id, tag_input, created_input, ctx).await?;
            let is_clean = base_clean
                && rec_id == local_id
                && !existed_in_entries
                && rec.created_at == Some(safe_created_at);
            (local_id, is_clean)
        };
        ctx.echo(|s| s.entries.record(local_id.clone(), is_clean));
        ctx.id_resolver.record(rec_id, &local_id);
        Ok(())
    }

    async fn update_existing_tag_in_tx(
        tx: &mut SqliteConnection,
        mut existing: IndexedTag,
        input: TagMergeInput<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<bool> {
        let local_id = existing.id.clone();
        if input.parsed_color.is_some() && input.parsed_color != existing.color {
            sqlx::query("UPDATE collection_specs SET color = ? WHERE collection_id = ?")
                .bind(input.parsed_color.as_deref())
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
            existing.color = input.parsed_color;
        }
        let slug_conflict: Option<String> = sqlx::query_scalar(
            "SELECT collection_id FROM collection_specs WHERE slug = ? AND collection_id != ?",
        )
        .bind(&input.tag_slug)
        .bind(&local_id)
        .fetch_optional(&mut *tx)
        .await?;
        let no_slug_conflict = slug_conflict.is_none();
        if no_slug_conflict {
            if existing.slug.as_deref() != Some(input.tag_slug.as_str()) {
                sqlx::query("UPDATE collection_specs SET slug = ? WHERE collection_id = ?")
                    .bind(&input.tag_slug)
                    .bind(&local_id)
                    .execute(&mut *tx)
                    .await?;
                entries_core::replace_entry_identifier_in_tx(tx, &local_id, "tag", input.nat_key)
                    .await?;
                existing.slug = Some(input.tag_slug);
            }
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(input.clean_name)
                .bind(ctx.now)
                .bind(&input.entry_hlc)
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
            existing.title = input.clean_name.to_owned();
        } else {
            sqlx::query("UPDATE entries SET updated_at = ?, hlc = ? WHERE id = ?")
                .bind(ctx.now)
                .bind(&input.entry_hlc)
                .bind(&local_id)
                .execute(&mut *tx)
                .await?;
        }
        existing.hlc = input.entry_hlc;
        existing.sync_seq = ctx.since_seq.saturating_add(1);
        ctx.tag_index.insert_or_replace(existing);
        Ok(no_slug_conflict)
    }

    async fn insert_new_tag_in_tx(
        tx: &mut SqliteConnection,
        det_id: String,
        input: TagMergeInput<'_>,
        created_at: UtcDateTime,
        ctx: &mut MergeContext<'_>,
    ) -> Result<String> {
        let safe_created_at = clamp_incoming_timestamp(created_at, ctx.now);
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'collection', ?, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 title = excluded.title,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(&det_id)
        .bind(input.clean_name)
        .bind(safe_created_at)
        .bind(ctx.now)
        .bind(&input.entry_hlc)
        .execute(&mut *tx)
        .await?;

        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, color)
             VALUES (?, ?, 'tag', ?)
             ON CONFLICT(collection_id) DO UPDATE SET
                 slug = excluded.slug,
                 color = COALESCE(excluded.color, collection_specs.color)",
        )
        .bind(&det_id)
        .bind(&input.tag_slug)
        .bind(input.parsed_color.as_deref())
        .execute(&mut *tx)
        .await?;

        entries_core::upsert_entry_identifier_in_tx(tx, &det_id, "tag", input.nat_key).await?;

        ctx.tag_index.insert_or_replace(IndexedTag {
            id: det_id.clone(),
            title: input.clean_name.to_owned(),
            slug: Some(input.tag_slug),
            color: input.parsed_color,
            hlc: input.entry_hlc,
            merged_into_id: None,
            sync_seq: ctx.since_seq.saturating_add(1),
        });
        Ok(det_id)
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
                outcome.incoming_won_entry_hlc,
                outcome.db_created_new,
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
            let (incoming_won_entry_hlc, merge_row_clean) =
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

    #[allow(clippy::too_many_lines)]
    async fn merge_entry_content_in_tx(
        tx: &mut SqliteConnection,
        target_id: &str,
        prep: &PreparedSyncEntry,
        incoming_won_entry_hlc: bool,
        db_created_new: bool,
        now: UtcDateTime,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let rec = &prep.record;
        if !has_content_payload(prep) {
            return Ok(true);
        }

        let existing_content = cache.get_existing_content_in_tx(tx, target_id).await?;

        let merged_html = existing_content.as_ref().map_or_else(
            || prep.clean_html.clone(),
            |ex| {
                pick_richer_text(ex.content_html.as_deref(), prep.clean_html.as_deref())
                    .map(str::to_owned)
            },
        );
        let merged_ct = match &existing_content {
            None => prep.resolved_content_type,
            Some(_) if incoming_won_entry_hlc && rec.content.is_some() => {
                prep.resolved_content_type
            }
            Some(ex) => ex.content_type,
        };
        let html_and_ct_clean =
            merged_html == prep.clean_html && merged_ct == prep.resolved_content_type;

        if existing_content.as_ref().is_none_or(|ex| {
            ex.content_html.as_deref() != merged_html.as_deref() || ex.content_type != merged_ct
        }) {
            crate::db::content_codec::upsert_encoded_entry_content_overwrite_in_tx(
                &mut *tx,
                target_id,
                merged_html.as_deref(),
                merged_ct,
            )
            .await?;
            cache.prefetched_content_ids.insert(target_id.to_owned());
            cache.existing_contents.insert(
                target_id.to_owned(),
                ExistingContentRow { content_html: merged_html, content_type: merged_ct },
            );
        }

        let meta_file_size = rec
            .metadata
            .as_ref()
            .and_then(|m| m.get("enclosure_file_size"))
            .and_then(serde_json::Value::as_i64)
            .filter(|&s| s > 0);
        let safe_created = clamp_incoming_timestamp(rec.created_at.unwrap_or(now), now);
        let has_incoming_audio = prep.clean_audio_url.is_some()
            || (merged_ct == ContentType::Audio && prep.clean_duration.is_some());
        let should_write_audio = has_incoming_audio
            && (existing_content.is_none()
                || incoming_won_entry_hlc
                || merged_ct == ContentType::Audio);
        if should_write_audio {
            let audio_size = prep.clean_audio_url.is_some().then_some(meta_file_size).flatten();
            if incoming_won_entry_hlc && prep.clean_audio_url.is_some() {
                MediaRepo::upsert_audio_enclosure_overwrite_with_size_in_tx(
                    tx,
                    target_id,
                    prep.clean_audio_url.as_deref(),
                    audio_size,
                    prep.clean_duration,
                    safe_created,
                )
                .await?;
            } else {
                MediaRepo::upsert_audio_enclosure_with_size_in_tx(
                    tx,
                    target_id,
                    prep.clean_audio_url.as_deref(),
                    audio_size,
                    prep.clean_duration,
                    safe_created,
                )
                .await?;
            }
        } else if !db_created_new
            && incoming_won_entry_hlc
            && rec.content.is_some()
            && prep.clean_audio_url.is_none()
            && (merged_ct != ContentType::Audio || prep.clean_duration.is_none())
        {
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ? AND media_type = 'audio' AND local_path IS NULL",
            )
            .bind(target_id)
            .execute(&mut *tx)
            .await?;
        }

        if let Some(ref vid_url) = prep.clean_video_url {
            let video_size = prep.clean_audio_url.is_none().then_some(meta_file_size).flatten();
            if incoming_won_entry_hlc {
                MediaRepo::upsert_video_enclosure_overwrite_in_tx(
                    tx,
                    target_id,
                    Some(vid_url.as_str()),
                    video_size,
                    prep.clean_duration,
                    safe_created,
                )
                .await?;
            } else {
                MediaRepo::upsert_video_enclosure_in_tx(
                    tx,
                    target_id,
                    Some(vid_url.as_str()),
                    video_size,
                    prep.clean_duration,
                    safe_created,
                )
                .await?;
            }
        } else if !db_created_new
            && incoming_won_entry_hlc
            && rec.content.is_some()
            && !matches!(merged_ct, ContentType::Video | ContentType::Audio)
        {
            sqlx::query(
                "DELETE FROM entry_media
                 WHERE entry_id = ? AND media_type = 'video' AND local_path IS NULL AND id LIKE 'enclosure:%'",
            )
            .bind(target_id)
            .execute(&mut *tx)
            .await?;
        } else if merged_ct == ContentType::Video
            && let Some(dur) = prep.clean_duration
        {
            MediaRepo::upsert_video_metadata_in_tx(
                tx,
                target_id,
                prep.parsed_url.as_ref().map(url::Url::as_str),
                dur,
                safe_created,
            )
            .await?;
        }
        let media_clean = if db_created_new {
            prep.clean_duration.is_none()
                || has_incoming_audio
                || prep.clean_video_url.is_some()
                || merged_ct == ContentType::Video
        } else if html_and_ct_clean && incoming_won_entry_hlc && cache.track_echo {
            persisted_entry_media_matches_in_tx(
                tx,
                target_id,
                prep.clean_audio_url.as_deref(),
                prep.clean_video_url.as_deref(),
                prep.clean_duration,
            )
            .await?
        } else {
            false
        };
        Ok(html_and_ct_clean && media_clean)
    }

    async fn merge_entry_state_in_tx(
        tx: &mut SqliteConnection,
        target_id: &str,
        st: &SyncEntryState,
        st_hlc: &str,
        now: UtcDateTime,
        cache: &mut Pass1bCache,
    ) -> Result<(bool, bool)> {
        let inc_snap = EntryStateSnapshot {
            inbox_state: st.inbox_state,
            read_at: st.read_at,
            progress: st.progress,
            interaction_updated_at: st.interaction_updated_at,
            hlc: st_hlc.to_owned(),
        };
        let existing_state = cache.get_existing_state_in_tx(tx, target_id).await?;

        if let Some(existing) = existing_state {
            let ex_snap = EntryStateSnapshot {
                inbox_state: existing.inbox_state,
                read_at: existing.read_at,
                progress: existing.progress,
                interaction_updated_at: existing.interaction_updated_at,
                hlc: existing.hlc.clone(),
            };
            let next = resolve_merged_entry_state(&ex_snap, &inc_snap, now);
            let state_clean = !compare_hlc(st_hlc, &existing.hlc).is_lt()
                && entry_state_matches_incoming(&next, st, st_hlc, now);
            if next.inbox_state != existing.inbox_state
                || next.read_at != existing.read_at
                || (next.progress - existing.progress).abs() > f64::EPSILON
                || next.interaction_updated_at != existing.interaction_updated_at
                || next.hlc != existing.hlc
            {
                sqlx::query(
                    "UPDATE entry_state
                     SET inbox_state = ?,
                         read_at = ?,
                         progress = ?,
                         interaction_updated_at = ?,
                         updated_at = ?,
                         hlc = ?
                     WHERE entry_id = ?",
                )
                .bind(next.inbox_state)
                .bind(next.read_at)
                .bind(next.progress)
                .bind(next.interaction_updated_at)
                .bind(now)
                .bind(&next.hlc)
                .bind(target_id)
                .execute(&mut *tx)
                .await?;
                cache.prefetched_state_ids.insert(target_id.to_owned());
                cache.existing_states.insert(
                    target_id.to_owned(),
                    EntryStateRow {
                        inbox_state: next.inbox_state,
                        read_at: next.read_at,
                        progress: next.progress,
                        interaction_updated_at: next.interaction_updated_at,
                        hlc: next.hlc,
                    },
                );
            }
            return Ok((false, state_clean));
        }

        let normalized = normalize_incoming_entry_state(&inc_snap, now);
        let state_clean = entry_state_matches_incoming(&normalized, st, st_hlc, now);
        let was_new_inbox_item =
            matches!(normalized.inbox_state, InboxState::Unread | InboxState::Dismissed);
        sqlx::query(
            "INSERT INTO entry_state
             (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(target_id)
        .bind(normalized.inbox_state)
        .bind(normalized.read_at)
        .bind(normalized.progress)
        .bind(normalized.interaction_updated_at)
        .bind(now)
        .bind(&normalized.hlc)
        .execute(&mut *tx)
        .await?;
        cache.prefetched_state_ids.insert(target_id.to_owned());
        cache.existing_states.insert(
            target_id.to_owned(),
            EntryStateRow {
                inbox_state: normalized.inbox_state,
                read_at: normalized.read_at,
                progress: normalized.progress,
                interaction_updated_at: normalized.interaction_updated_at,
                hlc: normalized.hlc,
            },
        );
        Ok((was_new_inbox_item, state_clean))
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

    async fn existing_entry_has_html_for_fetch_error_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        existing_metadata_json: &str,
        incoming_metadata: Option<&serde_json::Value>,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let involves_fetch_error = existing_metadata_json
            .contains(roche_core::fetch_error::ENTRY_FETCH_ERROR_META_KEY)
            || incoming_metadata_has_fetch_error(incoming_metadata);
        if involves_fetch_error {
            Ok(cache
                .get_existing_content_in_tx(tx, existing_id)
                .await?
                .is_some_and(|c| c.content_html.as_deref().is_some_and(|h| !h.trim().is_empty())))
        } else {
            Ok(cache
                .existing_contents
                .get(existing_id)
                .and_then(|c| c.content_html.as_deref())
                .is_some_and(|h| !h.trim().is_empty()))
        }
    }

    async fn merge_into_existing_entry_row_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        item: &Pass1bItem<'_>,
        target: &WorkMergeTarget<'_>,
        cache: &mut Pass1bCache,
        since_seq: i64,
    ) -> Result<(bool, bool)> {
        let Some(existing) = cache.get_existing_entry_in_tx(tx, existing_id).await? else {
            return Ok((false, false));
        };
        cache.ensure_owned_idents_loaded_in_tx(tx, existing_id).await?;

        let existing_has_html = Self::existing_entry_has_html_for_fetch_error_in_tx(
            tx,
            existing_id,
            &existing.metadata_json,
            item.prep.record.metadata.as_ref(),
            cache,
        )
        .await?;
        let (mut merged, changed, authority, content_incoming_wins) =
            compute_merged_entry_row(&existing, item.prep, target, existing_has_html);
        let incoming_omits_url =
            entries_core::should_preserve_omitted_url_identity(merged.kind, &item.work_idents);
        let existing_omits_url = cache.entry_omits_url_identity(existing.kind, existing_id);
        let omit_merged_url_match_key =
            if content_incoming_wins { incoming_omits_url } else { existing_omits_url };
        if changed {
            let merged_url_match_key = (!omit_merged_url_match_key)
                .then(|| {
                    merged.url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key)
                })
                .flatten();
            sqlx::query(
                "UPDATE entries
                 SET kind = ?,
                     title = ?,
                     creators_json = ?,
                     url = ?,
                     url_match_key = ?,
                     published_at = ?,
                     release_year = ?,
                     summary = ?,
                     thumbnail_url = ?,
                     metadata_json = ?,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(merged.kind)
            .bind(&merged.title)
            .bind(&merged.creators_json)
            .bind(merged.url.as_deref())
            .bind(merged_url_match_key.as_deref())
            .bind(merged.published_at)
            .bind(merged.release_year)
            .bind(merged.summary.as_deref())
            .bind(merged.thumbnail_url.as_deref())
            .bind(&merged.metadata_json)
            .bind(target.now)
            .bind(&merged.hlc)
            .bind(existing_id)
            .execute(&mut *tx)
            .await?;
            if let Some(ref mk) = merged_url_match_key {
                cache.present_url_match_keys.insert(mk.clone());
            }
            merged.sync_seq = since_seq.saturating_add(1);
            cache.prefetched_entry_ids.insert(existing_id.to_owned());
            cache.existing_entries.insert(existing_id.to_owned(), merged.clone());
        }

        // Reconcile editable document identifiers, DAI URL rotations, and podcast repair pruning
        let idents_clean = Self::reconcile_existing_entry_identifiers_in_tx(
            tx,
            &ReconcileIdentContext {
                existing_id,
                existing: &existing,
                merged: &merged,
                authority,
                content_incoming_wins,
                incoming_omits_url,
                existing_omits_url,
                work_idents: &item.work_idents,
            },
            cache,
        )
        .await?;

        let rec = &item.prep.record;
        let inc_creators_json =
            serde_json::to_string(&rec.creators).unwrap_or_else(|_| "[]".to_owned());
        let row_matches_incoming = existing.sync_seq <= since_seq
            && authority != EditMergeAuthority::ExistingEdit
            && merged.kind == target.target_kind
            && merged.title == target.final_title
            && merged.creators_json == inc_creators_json
            && merged.url == rec.url
            && merged.published_at == rec.published_at
            && merged.release_year == rec.release_year
            && merged.summary == item.prep.clean_summary
            && merged.thumbnail_url == item.prep.clean_thumb
            && merged.hlc == target.entry_hlc
            && metadata_json_matches_incoming(&merged.metadata_json, rec.metadata.as_ref())
            && idents_clean;
        Ok((content_incoming_wins, row_matches_incoming))
    }

    async fn reconcile_existing_entry_identifiers_in_tx(
        tx: &mut SqliteConnection,
        ctx: &ReconcileIdentContext<'_>,
        cache: &mut Pass1bCache,
    ) -> Result<bool> {
        let mut all_clean = true;
        if ctx.authority == EditMergeAuthority::IncomingEdit {
            sqlx::query(
                "DELETE FROM entry_identifiers
                 WHERE entry_id = ? AND scheme IN ('doi', 'isbn', 'arxiv')",
            )
            .bind(ctx.existing_id)
            .execute(&mut *tx)
            .await?;
            cache.record_deleted_editable_idents(ctx.existing_id);
        }
        if (ctx.authority == EditMergeAuthority::IncomingEdit || ctx.content_incoming_wins)
            && ctx.merged.url != ctx.existing.url
            && let Some(ref old_url) = ctx.existing.url
        {
            let old_norm = crate::db::normalize_identifier_value(ctx.existing.kind, "url", old_url);
            if !old_norm.is_empty() {
                sqlx::query(
                    "DELETE FROM entry_identifiers
                     WHERE entry_id = ? AND scheme = 'url' AND value = ?",
                )
                .bind(ctx.existing_id)
                .bind(&old_norm)
                .execute(&mut *tx)
                .await?;
                cache.record_deleted_identifier(ctx.existing_id, "url", &old_norm);
            }
        }
        if ctx.content_incoming_wins && ctx.incoming_omits_url {
            Self::prune_repaired_podcast_identifiers_in_tx(
                tx,
                ctx.existing_id,
                ctx.merged.kind,
                ctx.work_idents,
                cache,
            )
            .await?;
        }

        for ident in ctx.work_idents {
            let scheme = crate::db::normalize_identifier_scheme(&ident.scheme);
            if is_reserved_sync_ident_scheme(&scheme) {
                continue;
            }
            if ctx.authority == EditMergeAuthority::ExistingEdit
                && is_editable_ident_scheme(&scheme)
            {
                all_clean = false;
                continue;
            }
            let val = crate::db::normalize_identifier_value(ctx.merged.kind, &scheme, &ident.value);
            if scheme.is_empty() || val.is_empty() {
                continue;
            }
            if !ctx.content_incoming_wins && ctx.existing_omits_url {
                if scheme == "url" {
                    all_clean = false;
                    continue;
                }
                if scheme == roche_core::identity::SCHEME_FEED_GUID
                    && !cache.is_identifier_known_present(ctx.existing_id, &scheme, &val)
                {
                    all_clean = false;
                    continue;
                }
            }
            if cache.is_identifier_known_present(ctx.existing_id, &scheme, &val) {
                continue;
            }
            let inserted = entries_core::upsert_entry_identifier_changed_in_tx(
                tx,
                ctx.existing_id,
                &scheme,
                &val,
            )
            .await?;
            if inserted {
                cache.record_inserted_identifier(ctx.existing_id, scheme, val);
            } else {
                all_clean = false;
                cache.invalidate_identifier_lookup(&scheme, &val);
            }
        }
        Ok(all_clean)
    }

    async fn prune_repaired_podcast_identifiers_in_tx(
        tx: &mut SqliteConnection,
        existing_id: &str,
        merged_kind: EntryKind,
        work_idents: &[EntryIdentifier],
        cache: &mut Pass1bCache,
    ) -> Result<()> {
        let existing_had_url = cache.entry_has_scheme(existing_id, "url");
        if existing_had_url {
            sqlx::query("DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'")
                .bind(existing_id)
                .execute(&mut *tx)
                .await?;
            cache.record_deleted_scheme(existing_id, "url");
            sqlx::query(
                "UPDATE entries SET url_match_key = NULL WHERE id = ? AND url_match_key IS NOT NULL",
            )
            .bind(existing_id)
            .execute(&mut *tx)
            .await?;
        }
        let incoming_guids: HashSet<String> = work_idents
            .iter()
            .filter(|i| {
                crate::db::normalize_identifier_scheme(&i.scheme)
                    == roche_core::identity::SCHEME_FEED_GUID
            })
            .map(|i| {
                crate::db::normalize_identifier_value(
                    merged_kind,
                    roche_core::identity::SCHEME_FEED_GUID,
                    &i.value,
                )
            })
            .filter(|v| !v.is_empty())
            .collect();
        let incoming_feed_prefixes: HashSet<String> = incoming_guids
            .iter()
            .filter_map(|g| g.split_once(':').map(|(fid, _)| format!("{fid}:")))
            .collect();
        let stale_guids: Vec<String> = cache
            .owned_idents
            .get(existing_id)
            .and_then(|m| m.get(roche_core::identity::SCHEME_FEED_GUID))
            .map_or_default(|existing_guids| {
                existing_guids
                    .iter()
                    .filter(|g| {
                        !incoming_guids.contains(g.as_str())
                            && (existing_had_url
                                || incoming_feed_prefixes.iter().any(|p| g.starts_with(p)))
                    })
                    .cloned()
                    .collect()
            });
        for stale in stale_guids {
            sqlx::query(
                "DELETE FROM entry_identifiers
                 WHERE entry_id = ? AND scheme = ? AND value = ?",
            )
            .bind(existing_id)
            .bind(roche_core::identity::SCHEME_FEED_GUID)
            .bind(&stale)
            .execute(&mut *tx)
            .await?;
            cache.record_deleted_identifier(
                existing_id,
                roche_core::identity::SCHEME_FEED_GUID,
                &stale,
            );
        }
        Ok(())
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
                && ctx.id_resolver.follow_db_id_cached(pid) == super::CachedIdLookup::Hit(None)
        })
        && ctx.id_resolver.follow_db_id_cached(det_id) == super::CachedIdLookup::Hit(None)
        && !cache.existing_entries.contains_key(det_id)
        && normalized_idents
            .iter()
            .all(|ident| cache.is_identifier_known_absent(&ident.scheme, &ident.value))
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

async fn persisted_entry_media_matches_in_tx(
    tx: &mut SqliteConnection,
    entry_id: &str,
    expected_audio_url: Option<&str>,
    expected_video_url: Option<&str>,
    expected_duration: Option<i64>,
) -> Result<bool> {
    let rows: Vec<(String, String, Option<String>, Option<i64>)> = sqlx::query_as(
        "SELECT id, media_type, remote_url, duration
         FROM entry_media
         WHERE entry_id = ? AND (remote_url IS NOT NULL OR duration IS NOT NULL)
         ORDER BY created_at DESC",
    )
    .bind(entry_id)
    .fetch_all(&mut *tx)
    .await?;

    let mut audio_url: Option<String> = None;
    let mut video_url: Option<String> = None;
    let mut duration: Option<i64> = None;
    for (id, media_type, remote_url, row_dur) in rows {
        if audio_url.is_none() && media_type == "audio" && remote_url.is_some() {
            audio_url = remote_url;
        } else if video_url.is_none()
            && media_type == "video"
            && crate::db::sync::models::is_enclosure_media_id(&id)
            && remote_url.is_some()
        {
            video_url = remote_url;
        }
        if duration.is_none() && row_dur.is_some() {
            duration = row_dur;
        }
    }
    let eff_audio = audio_url.as_deref().map(str::trim).filter(|u| is_syncable_public_url(u));
    let eff_video = video_url.as_deref().map(str::trim).filter(|u| is_syncable_public_url(u));
    Ok(eff_audio == expected_audio_url
        && eff_video == expected_video_url
        && duration == expected_duration)
}

fn podcast_settings_match_raw(
    fs: &SyncFeedSource,
    sanitized: &crate::domain::PodcastFeedSettings,
) -> bool {
    fs.auto_download_episodes.unwrap_or(false) == sanitized.auto_download_episodes
        && opt_f64_bits_eq(fs.custom_playback_speed, sanitized.custom_playback_speed)
        && fs.skip_intro_secs.unwrap_or(0) == sanitized.skip_intro_secs
        && fs.skip_ending_secs.unwrap_or(0) == sanitized.skip_ending_secs
        && fs.skip_silence == sanitized.skip_silence
        && fs.volume_boost.as_deref() == Some(format_sync_volume_boost(sanitized.volume_boost))
        && fs.new_episodes_action.unwrap_or_default() == sanitized.new_episodes_action
        && fs.include_filter.as_deref().unwrap_or("") == sanitized.include_filter
        && fs.exclude_filter.as_deref().unwrap_or("") == sanitized.exclude_filter
        && fs.min_duration_secs == sanitized.min_duration_secs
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

fn metadata_json_matches_incoming(
    persisted_json: &str,
    incoming: Option<&serde_json::Value>,
) -> bool {
    let Ok(persisted_val) = serde_json::from_str::<serde_json::Value>(persisted_json) else {
        return false;
    };
    incoming.map_or_else(
        || persisted_val.as_object().is_some_and(serde_json::Map::is_empty),
        |inc| inc.is_object() && persisted_val == *inc,
    )
}

fn entry_state_matches_incoming(
    persisted: &EntryStateSnapshot,
    st: &SyncEntryState,
    st_hlc: &str,
    now: UtcDateTime,
) -> bool {
    let clamped_interaction = clamp_incoming_timestamp_opt(st.interaction_updated_at, now);
    let expected_interaction = clamped_interaction.map(UtcDateTime::trunc_millis);
    !st.hlc.trim().is_empty()
        && st_hlc == st.hlc.trim()
        && clamped_interaction == st.interaction_updated_at
        && persisted.inbox_state == st.inbox_state
        && persisted.read_at == st.read_at
        && (persisted.progress - st.progress).abs() <= f64::EPSILON
        && persisted.interaction_updated_at == expected_interaction
        && persisted.hlc == st_hlc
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

fn normalize_new_entry_identifiers(
    kind: EntryKind,
    clean_url: Option<&str>,
    prep: &PreparedSyncEntry,
    idents: &[EntryIdentifier],
) -> Vec<EntryIdentifier> {
    let mut normalized_idents: Vec<EntryIdentifier> = Vec::with_capacity(idents.len() + 2);
    let mut seen_idents: HashSet<(String, String)> = HashSet::with_capacity(idents.len() + 2);
    let preserve_omitted_url = entries_core::should_preserve_omitted_url_identity(kind, idents);
    if let Some(u) = clean_url {
        if !preserve_omitted_url {
            let val = prep
                .canon_url
                .clone()
                .unwrap_or_else(|| crate::db::normalize_identifier_value(kind, "url", u));
            if !val.is_empty() && seen_idents.insert(("url".to_owned(), val.clone())) {
                normalized_idents.push(EntryIdentifier { scheme: "url".to_owned(), value: val });
            }
        }
        let derived_arxiv = prep.arxiv_id.clone().or_else(|| {
            if prep
                .parsed_url
                .as_ref()
                .is_some_and(|pu| !roche_core::media_urls::is_arxiv_host(pu.host_str()))
            {
                None
            } else {
                crate::util::media_urls::extract_arxiv_id(u)
            }
        });
        if let Some(arxiv_id) = derived_arxiv {
            let norm_arxiv = crate::db::normalize_identifier_value(kind, "arxiv", &arxiv_id);
            if !norm_arxiv.is_empty()
                && seen_idents.insert(("arxiv".to_owned(), norm_arxiv.clone()))
            {
                normalized_idents
                    .push(EntryIdentifier { scheme: "arxiv".to_owned(), value: norm_arxiv });
            }
        }
    }
    for ident in idents {
        let scheme = crate::db::normalize_identifier_scheme(&ident.scheme);
        if is_reserved_sync_ident_scheme(&scheme) {
            continue;
        }
        let val = crate::db::normalize_identifier_value(kind, &scheme, &ident.value);
        if !scheme.is_empty()
            && !val.is_empty()
            && seen_idents.insert((scheme.clone(), val.clone()))
        {
            normalized_idents.push(EntryIdentifier { scheme, value: val });
        }
    }
    normalized_idents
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

fn incoming_metadata_has_fetch_error(meta: Option<&serde_json::Value>) -> bool {
    meta.and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(roche_core::fetch_error::ENTRY_FETCH_ERROR_META_KEY))
        .is_some_and(|v| !v.is_null())
}

fn normalize_new_work_metadata_json(meta: Option<&serde_json::Value>, has_html: bool) -> String {
    let mut json = merge_entry_metadata_json("{}", meta, true);
    if has_html {
        json = roche_core::fetch_error::clear_fetch_error_in_metadata_json(&json).0;
    }
    json
}

fn compute_merged_entry_row(
    existing: &ExistingEntryRow,
    prep: &PreparedSyncEntry,
    target: &WorkMergeTarget<'_>,
    existing_has_html: bool,
) -> (ExistingEntryRow, bool, EditMergeAuthority, bool) {
    let rec = &prep.record;
    let ex_creators: Vec<String> =
        serde_json::from_str(&existing.creators_json).unwrap_or_default();
    let ex_snap = EntryBibliographicSnapshot {
        kind: existing.kind,
        title: existing.title.clone(),
        creators: ex_creators,
        url: existing.url.clone(),
        published_at: existing.published_at,
        release_year: existing.release_year,
        summary: existing.summary.clone(),
        thumbnail_url: existing.thumbnail_url.clone(),
        edited_hlc: extract_entry_edited_hlc(&existing.metadata_json),
        hlc: existing.hlc.clone(),
    };
    let inc_snap = EntryBibliographicSnapshot {
        kind: target.target_kind,
        title: target.final_title.to_owned(),
        creators: rec.creators.clone(),
        url: rec.url.clone(),
        published_at: rec.published_at,
        release_year: rec.release_year,
        summary: prep.clean_summary.clone(),
        thumbnail_url: prep.clean_thumb.clone(),
        edited_hlc: extract_entry_edited_hlc_from_value(rec.metadata.as_ref()).map(str::to_owned),
        hlc: target.entry_hlc.to_owned(),
    };
    let merged = resolve_merged_entry_fields(&ex_snap, &inc_snap, target.now, true);
    let creators_json = serde_json::to_string(&merged.creators).unwrap_or_else(|_| "[]".to_owned());
    let mut metadata_json = merge_entry_metadata_json(
        &existing.metadata_json,
        rec.metadata.as_ref(),
        merged.metadata_incoming_wins,
    );
    let incoming_omits_fetch_error = !incoming_metadata_has_fetch_error(rec.metadata.as_ref());
    if existing_has_html
        || prep.clean_html.as_deref().is_some_and(|h| !h.trim().is_empty())
        || (merged.metadata_incoming_wins && incoming_omits_fetch_error)
    {
        metadata_json =
            roche_core::fetch_error::clear_fetch_error_in_metadata_json(&metadata_json).0;
    }

    let changed = merged.kind != existing.kind
        || merged.title != existing.title
        || creators_json != existing.creators_json
        || merged.url != existing.url
        || merged.published_at != existing.published_at
        || merged.release_year != existing.release_year
        || merged.summary != existing.summary
        || merged.thumbnail_url != existing.thumbnail_url
        || metadata_json != existing.metadata_json
        || merged.hlc != existing.hlc;

    (
        ExistingEntryRow {
            kind: merged.kind,
            title: merged.title,
            creators_json,
            url: merged.url,
            published_at: merged.published_at,
            release_year: merged.release_year,
            summary: merged.summary,
            thumbnail_url: merged.thumbnail_url,
            metadata_json,
            hlc: merged.hlc,
            sync_seq: existing.sync_seq,
        },
        changed,
        merged.authority,
        merged.content_incoming_wins,
    )
}

fn build_incoming_parent_feed_map<'a>(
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
    id_resolver: &mut super::IdResolver,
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
    let incoming_guids: HashSet<String> = incoming_idents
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
        return Ok(!existing_guids.is_empty()
            && existing_guids.iter().all(|g| !incoming_guids.contains(g.as_str())));
    }
    let existing_guids: Vec<String> =
        sqlx::query_scalar("SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?")
            .bind(existing_entry_id)
            .bind(roche_core::identity::SCHEME_FEED_GUID)
            .fetch_all(&mut *tx)
            .await?;
    Ok(!existing_guids.is_empty()
        && existing_guids.iter().all(|g| !incoming_guids.contains(g.as_str())))
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::UtcDateTime;
    use roche_core::{
        hlc::HlcTimestamp,
        identity::{deterministic_comparison_id, deterministic_feed_id, item_natural_key},
    };
    use serde_json::json;

    use super::{
        MergeContext, PreparedSyncEntry, SyncCollectionEntryRecord, SyncEntryRecord,
        SyncEntryState, SyncRepo,
    };
    use crate::db::{
        ActivityEntityType, ConsumptionStatus, ContentType, Db, EntryIdentifier, EntryKind,
        InboxState,
        sync::{
            SyncCollectionGeneratorRecord, SyncComparisonRecord, SyncConsumptionLogRecord,
            SyncEntryContent,
        },
    };

    fn hlc(wall_ms: i64, counter: u16, node: &str) -> String {
        HlcTimestamp::new(wall_ms, counter, node).encode()
    }

    fn base_entry(id: &str, kind: EntryKind, title: &str, entry_hlc: &str) -> SyncEntryRecord {
        SyncEntryRecord {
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
            merged_into_id: None,
            created_at: None,
            updated_at: None,
            hlc: entry_hlc.to_owned(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        }
    }

    async fn seed_feed(
        conn: &mut sqlx::SqliteConnection,
        feed_id: &str,
        feed_url: &str,
        now: UtcDateTime,
        feed_hlc: &str,
    ) {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'publication', 'Test Feed', ?, ?, ?)",
        )
        .bind(feed_id)
        .bind(now)
        .bind(now)
        .bind(feed_hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES (?, ?, 'feed')",
        )
        .bind(feed_id)
        .bind(format!("feed:{feed_id}"))
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO feed_sources (collection_id, feed_url, source_type, feed_title, hlc)
             VALUES (?, ?, 'rss', 'Test Feed', ?)",
        )
        .bind(feed_id)
        .bind(feed_url)
        .bind(feed_hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
    }

    fn unread_article(
        id: &str,
        title: &str,
        url: &str,
        html: Option<&str>,
        inbox_state: InboxState,
        now: UtcDateTime,
        entry_hlc: &str,
    ) -> SyncEntryRecord {
        let mut rec = base_entry(id, EntryKind::Article, title, entry_hlc);
        rec.url = Some(url.to_owned());
        rec.published_at = Some(now);
        rec.content = html.map(|body| SyncEntryContent {
            content_type: ContentType::Article,
            content_html: Some(body.to_owned()),
            audio_url: None,
            video_url: None,
            duration: None,
        });
        rec.state = Some(SyncEntryState {
            inbox_state,
            read_at: (inbox_state == InboxState::Dismissed).then_some(now),
            progress: if inbox_state == InboxState::Dismissed { 1.0 } else { 0.1 },
            interaction_updated_at: Some(now),
            hlc: entry_hlc.to_owned(),
        });
        rec
    }

    fn feed_membership(
        feed_id: &str,
        entry_id: &str,
        now: UtcDateTime,
        edge_hlc: &str,
    ) -> SyncCollectionEntryRecord {
        SyncCollectionEntryRecord {
            collection_id: feed_id.to_owned(),
            entry_id: entry_id.to_owned(),
            position: None,
            added_at: now,
            hlc: edge_hlc.to_owned(),
        }
    }

    #[tokio::test]
    async fn pass_1b_batch_prefetch_handles_direct_insert_in_batch_dups_and_edits() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let old_hlc = hlc(1_700_000_000_000, 1, "server");
        let new_hlc = hlc(1_700_000_050_000, 1, "peer-a");
        let newer_hlc = hlc(1_700_000_090_000, 1, "peer-a");
        let feed_url = "https://blog.example.com/rss.xml";
        let feed_id = deterministic_feed_id(feed_url);

        {
            let mut tx = db.begin_write().await.unwrap();
            seed_feed(tx.conn(), &feed_id, feed_url, now, &old_hlc).await;
            sqlx::query(
                "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
                 VALUES ('e-existing', 'paper', 'Old Title', 'https://papers.example.com/old', ?, ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&old_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id)
                 VALUES ('doi', '10.1000/old', 'e-existing')",
            )
            .execute(tx.conn())
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        let new_article = unread_article(
            "e-new-1",
            "First Post",
            "https://blog.example.com/posts/hello",
            Some("<p>Short</p>"),
            InboxState::Unread,
            now,
            &new_hlc,
        );
        let dup_article = unread_article(
            "e-new-1-dup",
            "First Post",
            "https://blog.example.com/posts/hello?utm_source=rss",
            Some("<p>Much richer full article body content</p>"),
            InboxState::Dismissed,
            now,
            &newer_hlc,
        );
        let mut edited_existing =
            base_entry("e-existing", EntryKind::Paper, "Edited Paper", &newer_hlc);
        edited_existing.url = Some("https://papers.example.com/old".to_owned());
        edited_existing.metadata = Some(json!({ "edited_hlc": newer_hlc }));
        edited_existing.identifiers =
            vec![EntryIdentifier { scheme: "doi".to_owned(), value: "10.1000/new".to_owned() }];

        let prepared = vec![
            PreparedSyncEntry::from_pre_cleaned_record(new_article),
            PreparedSyncEntry::from_pre_cleaned_record(dup_article),
            PreparedSyncEntry::from_pre_cleaned_record(edited_existing),
        ];
        let memberships = vec![feed_membership(&feed_id, "e-new-1", now, &new_hlc)];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
            .await
            .unwrap();
        tx.commit().await.unwrap();

        let article_rows: Vec<(String, Option<String>, InboxState)> = sqlx::query_as(
            "SELECT e.id, ec.content_html, es.inbox_state
             FROM entries e
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.title = 'First Post'",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(article_rows.len(), 1);
        assert_eq!(
            article_rows[0].1.as_deref(),
            Some("<p>Much richer full article body content</p>")
        );
        assert_eq!(article_rows[0].2, InboxState::Dismissed);

        let dois: Vec<String> = sqlx::query_scalar(
            "SELECT value FROM entry_identifiers WHERE entry_id = 'e-existing' AND scheme = 'doi'",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(dois, vec!["10.1000/new".to_owned()]);
    }

    #[tokio::test]
    async fn pass_1b_and_graph_merge_resolve_redirects_and_album_fallback() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let old_hlc = hlc(1_700_000_000_000, 1, "server");
        let new_hlc = hlc(1_700_000_050_000, 1, "peer-a");
        let feed_url = "https://music.example.com/rss.xml";
        let feed_id = deterministic_feed_id(feed_url);

        {
            let mut tx = db.begin_write().await.unwrap();
            seed_feed(tx.conn(), &feed_id, feed_url, now, &old_hlc).await;
            for (id, title, merged_into) in
                [("e-live", "Canonical Live", None), ("e-old", "Old Alias", Some("e-live"))]
            {
                sqlx::query(
                    "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
                     VALUES (?, 'article', ?, ?, ?, ?, ?)",
                )
                .bind(id)
                .bind(title)
                .bind(merged_into)
                .bind(now)
                .bind(now)
                .bind(&old_hlc)
                .execute(tx.conn())
                .await
                .unwrap();
            }
            tx.commit().await.unwrap();
        }

        let mut album = base_entry("e-album-1", EntryKind::Album, "Kind of Blue", &new_hlc);
        album.creators = vec!["Miles Davis".to_owned()];
        let prepared = vec![PreparedSyncEntry::from_pre_cleaned_record(album)];
        let memberships = vec![feed_membership(&feed_id, "e-old", now, &new_hlc)];
        let logs = vec![SyncConsumptionLogRecord {
            id: "log-redirected".to_owned(),
            entry_id: "e-old".to_owned(),
            ts: now,
            status: ConsumptionStatus::Consumed,
            notes: None,
            created_at: Some(now),
            hlc: new_hlc.clone(),
        }];
        let comparisons = vec![SyncComparisonRecord {
            id: "cmp-redirected".to_owned(),
            ts: now,
            scope_collection_id: None,
            ordering: vec![vec!["e-old".to_owned()], vec!["e-album-1".to_owned()]],
            created_at: Some(now),
            hlc: new_hlc,
        }];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
            .await
            .unwrap();
        SyncRepo::merge_incoming_collection_entries_in_tx(&mut tx, &memberships, &mut ctx)
            .await
            .unwrap();
        SyncRepo::merge_incoming_consumption_log_in_tx(&mut tx, &logs, &mut ctx).await.unwrap();
        SyncRepo::merge_incoming_comparisons_in_tx(tx.conn(), &comparisons, &mut ctx)
            .await
            .unwrap();
        tx.commit().await.unwrap();

        let artist_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entries WHERE kind = 'artist' AND title = 'Miles Davis'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(artist_count, 1);

        let member_live: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = 'e-live'",
        )
        .bind(&feed_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(member_live.is_some());

        let log_entry_id: String =
            sqlx::query_scalar("SELECT entry_id FROM consumption_log WHERE id = 'log-redirected'")
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(log_entry_id, "e-live");

        let expected_ordering = vec![vec!["e-live".to_owned()], vec!["e-album-1".to_owned()]];
        let rewritten_comp_id =
            deterministic_comparison_id(None, now.timestamp_millis(), &expected_ordering);
        let ordering_json: String =
            sqlx::query_scalar("SELECT ordering_json FROM comparisons WHERE id = ?")
                .bind(&rewritten_comp_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        let ordering: Vec<Vec<String>> = serde_json::from_str(&ordering_json).unwrap();
        assert_eq!(ordering, expected_ordering);
    }

    #[tokio::test]
    async fn pass_1b_scoped_item_tombstone_index_suppresses_without_full_table_load() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let feed_url = "https://scoped.example.com/feed.xml";
        let feed_id = deterministic_feed_id(feed_url);
        let tomb_hlc = hlc(1_700_000_050_000, 1, "server");
        let older_hlc = hlc(1_700_000_010_000, 1, "peer-a");

        {
            let mut tx = db.begin_write().await.unwrap();
            seed_feed(tx.conn(), &feed_id, feed_url, now, &older_hlc).await;
            let keys: Vec<String> = (0..5)
                .map(|idx| {
                    item_natural_key(
                        Some("https://other.example.com/rss"),
                        &format!("https://other.example.com/p/{idx}"),
                    )
                })
                .chain(std::iter::once(item_natural_key(
                    Some(feed_url),
                    "https://scoped.example.com/deleted-post",
                )))
                .collect();
            for key in keys {
                SyncRepo::record_tombstone_with_hlc(
                    tx.conn(),
                    ActivityEntityType::Item,
                    &key,
                    now,
                    &tomb_hlc,
                )
                .await
                .unwrap();
            }
            tx.commit().await.unwrap();
        }

        let deleted_item = unread_article(
            "e-del",
            "Deleted Post",
            "https://scoped.example.com/deleted-post",
            None,
            InboxState::Unread,
            now,
            &older_hlc,
        );
        let allowed_item = unread_article(
            "e-allow",
            "Allowed Post",
            "https://scoped.example.com/allowed-post",
            None,
            InboxState::Unread,
            now,
            &older_hlc,
        );
        let prepared = vec![
            PreparedSyncEntry::from_pre_cleaned_record(deleted_item),
            PreparedSyncEntry::from_pre_cleaned_record(allowed_item),
        ];
        let memberships = vec![
            feed_membership(&feed_id, "e-del", now, &older_hlc),
            feed_membership(&feed_id, "e-allow", now, &older_hlc),
        ];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
            .await
            .unwrap();
        assert!(
            !ctx.item_tombstones.is_fully_loaded(),
            "known-feed Pass 1b batch should use scoped PK tombstone lookup instead of full table load"
        );
        tx.commit().await.unwrap();

        let deleted_exists: Option<String> = sqlx::query_scalar(
            "SELECT id FROM entries WHERE url = 'https://scoped.example.com/deleted-post'",
        )
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(deleted_exists.is_none());

        let allowed_exists: Option<String> = sqlx::query_scalar(
            "SELECT id FROM entries WHERE url = 'https://scoped.example.com/allowed-post'",
        )
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(allowed_exists.is_some());
    }

    #[tokio::test]
    async fn incoming_edit_clears_doi_and_url_allowing_same_batch_entry_to_claim_them() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let old_hlc = hlc(1_700_000_000_000, 1, "server");
        let newer_hlc = hlc(1_700_000_090_000, 1, "peer-a");

        {
            let mut tx = db.begin_write().await.unwrap();
            sqlx::query(
                "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
                 VALUES ('e-donor', 'paper', 'Donor Paper', 'https://papers.example.com/shared',
                         'https://papers.example.com/shared', ?, ?, ?)",
            )
            .bind(now)
            .bind(now)
            .bind(&old_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO entry_identifiers (scheme, value, entry_id)
                 VALUES ('doi', '10.1000/claimable', 'e-donor'),
                        ('url', 'https://papers.example.com/shared', 'e-donor')",
            )
            .execute(tx.conn())
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        // Entry 1: explicit user edit on `e-donor` clears DOI and moves URL.
        let mut donor_edit = base_entry("e-donor", EntryKind::Paper, "Donor Moved", &newer_hlc);
        donor_edit.url = Some("https://papers.example.com/moved".to_owned());
        donor_edit.metadata = Some(json!({ "edited_hlc": newer_hlc }));

        // Entry 2: brand-new paper in the SAME batch claims the freed DOI and URL.
        let mut claimer = base_entry("e-claimer", EntryKind::Paper, "Claiming Paper", &newer_hlc);
        claimer.url = Some("https://papers.example.com/shared".to_owned());
        claimer.identifiers = vec![EntryIdentifier {
            scheme: "doi".to_owned(),
            value: "10.1000/claimable".to_owned(),
        }];

        let prepared = vec![
            PreparedSyncEntry::from_pre_cleaned_record(donor_edit),
            PreparedSyncEntry::from_pre_cleaned_record(claimer),
        ];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &[], &mut ctx).await.unwrap();
        tx.commit().await.unwrap();

        let doi_owner: String = sqlx::query_scalar(
            "SELECT entry_id FROM entry_identifiers WHERE scheme = 'doi' AND value = '10.1000/claimable'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(doi_owner, "e-claimer");

        let url_owner: String = sqlx::query_scalar(
            "SELECT entry_id FROM entry_identifiers WHERE scheme = 'url' AND value = 'https://papers.example.com/shared'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(url_owner, "e-claimer");

        let donor_url: Option<String> =
            sqlx::query_scalar("SELECT url FROM entries WHERE id = 'e-donor'")
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(donor_url.as_deref(), Some("https://papers.example.com/moved"));
    }

    #[tokio::test]
    async fn same_batch_podcast_episodes_with_shared_homepage_url_and_conflicting_guids_stay_distinct()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let feed_url = "https://show.example.com/rss.xml";
        let feed_id = deterministic_feed_id(feed_url);
        let hlc_val = hlc(1_700_000_050_000, 1, "peer-a");

        {
            let mut tx = db.begin_write().await.unwrap();
            seed_feed(tx.conn(), &feed_id, feed_url, now, &hlc_val).await;
            tx.commit().await.unwrap();
        }

        let make_episode = |id: &str, title: &str, guid_suffix: &str| {
            let mut ep = base_entry(id, EntryKind::PodcastEpisode, title, &hlc_val);
            ep.url = Some("https://show.example.com/".to_owned());
            ep.identifiers = vec![EntryIdentifier {
                scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
                value: format!("{feed_id}:{guid_suffix}"),
            }];
            ep.state = Some(SyncEntryState {
                inbox_state: InboxState::Unread,
                read_at: None,
                progress: 0.0,
                interaction_updated_at: Some(now),
                hlc: hlc_val.clone(),
            });
            PreparedSyncEntry::from_pre_cleaned_record(ep)
        };

        let prepared = vec![
            make_episode("ep-1", "Episode One", "g1"),
            make_episode("ep-2", "Episode Two", "g2"),
        ];
        let memberships = vec![
            feed_membership(&feed_id, "ep-1", now, &hlc_val),
            feed_membership(&feed_id, "ep-2", now, &hlc_val),
        ];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
            .await
            .unwrap();
        tx.commit().await.unwrap();

        let ep_ids: Vec<String> = sqlx::query_scalar(
            "SELECT id FROM entries WHERE kind = 'podcast_episode' ORDER BY id ASC",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(ep_ids, vec!["ep-1".to_owned(), "ep-2".to_owned()]);
    }

    #[tokio::test]
    async fn pass_2_merge_redirect_fold_invalidates_id_resolver_cache_for_subsequent_graph_merges()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let old_hlc = hlc(1_700_000_000_000, 1, "server");
        let new_hlc = hlc(1_700_000_080_000, 1, "peer-a");

        {
            let mut tx = db.begin_write().await.unwrap();
            for (id, kind, title) in [
                ("e-dup", "article", "Duplicate Entry"),
                ("e-canon", "article", "Canonical Entry"),
                ("e-other", "article", "Other Entry"),
                ("list-1", "collection", "My List"),
            ] {
                sqlx::query(
                    "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
                     VALUES (?, ?, ?, ?, ?, ?)",
                )
                .bind(id)
                .bind(kind)
                .bind(title)
                .bind(now)
                .bind(now)
                .bind(&old_hlc)
                .execute(tx.conn())
                .await
                .unwrap();
            }
            sqlx::query(
                "INSERT INTO collection_specs (collection_id, slug, collection_role)
                 VALUES ('list-1', 'my-list', 'list')",
            )
            .execute(tx.conn())
            .await
            .unwrap();
            tx.commit().await.unwrap();
        }

        let mut merge_rec = base_entry("e-dup", EntryKind::Article, "Duplicate Entry", &new_hlc);
        merge_rec.merged_into_id = Some("e-canon".to_owned());
        let prepared = vec![PreparedSyncEntry::from_pre_cleaned_record(merge_rec)];

        let memberships = vec![feed_membership("list-1", "e-dup", now, &new_hlc)];
        let comparisons = vec![SyncComparisonRecord {
            id: "cmp-pre-merge".to_owned(),
            ts: now,
            scope_collection_id: None,
            ordering: vec![vec!["e-dup".to_owned()], vec!["e-other".to_owned()]],
            created_at: Some(now),
            hlc: new_hlc.clone(),
        }];
        let generators = vec![SyncCollectionGeneratorRecord {
            collection_id: "list-1".to_owned(),
            enabled: true,
            current_entry_id: Some("e-dup".to_owned()),
            drawn_at: Some(now),
            updated_at: now,
            hlc: new_hlc,
        }];

        let mut tx = db.begin_write().await.unwrap();
        let mut ctx = MergeContext::new("peer-a", now);
        // Prime `live_cache` with `e-dup -> Some("e-dup")` BEFORE Pass 2 folds it into `e-canon`.
        assert_eq!(
            ctx.id_resolver.resolve_live_in_tx(tx.conn(), "e-dup").await.unwrap().as_deref(),
            Some("e-dup")
        );
        SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
            .await
            .unwrap();
        SyncRepo::merge_incoming_collection_entries_in_tx(&mut tx, &memberships, &mut ctx)
            .await
            .unwrap();
        SyncRepo::merge_incoming_comparisons_in_tx(tx.conn(), &comparisons, &mut ctx)
            .await
            .unwrap();
        SyncRepo::merge_incoming_generators_in_tx(&mut tx, &generators, &mut ctx).await.unwrap();
        tx.commit().await.unwrap();

        let member_canon: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = 'list-1' AND entry_id = 'e-canon'",
        )
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(member_canon.is_some());

        let expected_ord = vec![vec!["e-canon".to_owned()], vec!["e-other".to_owned()]];
        let rewritten_id = deterministic_comparison_id(None, now.timestamp_millis(), &expected_ord);
        let stored_ord: String =
            sqlx::query_scalar("SELECT ordering_json FROM comparisons WHERE id = ?")
                .bind(&rewritten_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(serde_json::from_str::<Vec<Vec<String>>>(&stored_ord).unwrap(), expected_ord);

        let gen_entry: Option<String> = sqlx::query_scalar(
            "SELECT current_entry_id FROM collection_generators WHERE collection_id = 'list-1'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(gen_entry.as_deref(), Some("e-canon"));
    }
}
