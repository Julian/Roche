use std::collections::{HashMap, HashSet};

use roche_core::{identity::item_natural_key, url_guard::is_syncable_public_url};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    super::{super::SyncRepo, CachedIdLookup, MergeContext},
    EntryStateRow, ExistingContentRow, ExistingEntryRow, Pass1bItem, SharedUrlPolicy,
    has_content_payload, normalize_new_entry_identifiers,
};
use crate::db::{
    ActivityEntityType, DbResult as Result, EntryIdentifier, EntryKind, entries_core,
    query_util::{
        fetch_chunked_by_ids, fetch_chunked_scalar_by_ids, fetch_chunked_with_builder,
        push_bound_id_list,
    },
};

#[derive(sqlx::FromRow)]
struct PrefetchedEntryRow {
    id: String,
    #[sqlx(flatten)]
    row: ExistingEntryRow,
}

#[derive(sqlx::FromRow)]
struct PrefetchedByEntryIdRow<T> {
    entry_id: String,
    #[sqlx(flatten)]
    row: T,
}

#[derive(Default)]
pub(super) struct Pass1bCache {
    pub(super) track_echo: bool,
    non_public_feed_ids: HashSet<String>,
    private_feed_member_ids: HashSet<String>,
    prefetched_private_member_ids: HashSet<String>,
    pub(super) entry_tombstones: HashMap<String, String>,
    pub(super) prefetched_entry_tombstone_keys: HashSet<String>,
    ident_owners: HashMap<String, HashMap<String, String>>,
    prefetched_ident_lookups: HashMap<String, HashSet<String>>,
    pub(super) existing_entries: HashMap<String, ExistingEntryRow>,
    pub(super) prefetched_entry_ids: HashSet<String>,
    pub(super) spec_ids: HashSet<String>,
    pub(super) prefetched_spec_ids: HashSet<String>,
    pub(super) owned_idents: HashMap<String, HashMap<String, HashSet<String>>>,
    pub(super) prefetched_owned_ident_ids: HashSet<String>,
    pub(super) existing_contents: HashMap<String, ExistingContentRow>,
    pub(super) prefetched_content_ids: HashSet<String>,
    pub(super) existing_states: HashMap<String, EntryStateRow>,
    pub(super) prefetched_state_ids: HashSet<String>,
    pub(super) present_url_match_keys: HashSet<String>,
    pub(super) prefetched_url_match_keys: HashSet<String>,
}

impl Pass1bCache {
    pub(super) async fn prefetch_in_tx(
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
                if let CachedIdLookup::Hit(Some(live)) = ctx.id_resolver.follow_db_id_cached(rec_id)
                {
                    push_id(live);
                }
            }
            if let Some(ref det_id) = item.det_inbox_id {
                push_id(det_id);
                if let CachedIdLookup::Hit(Some(live)) = ctx.id_resolver.follow_db_id_cached(det_id)
                {
                    push_id(live);
                }
            }
        }
        for owners in self.ident_owners.values() {
            for owner_id in owners.values() {
                if let CachedIdLookup::Hit(Some(live)) =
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
        for prefetched in entry_rows {
            self.existing_entries.insert(prefetched.id, prefetched.row);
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
            let content_rows: Vec<PrefetchedByEntryIdRow<ExistingContentRow>> =
                fetch_chunked_by_ids(
                    tx,
                    existing_ids,
                    "SELECT entry_id, COALESCE(content_html_zstd, content_html) AS content_html, content_type
                     FROM entry_content WHERE entry_id IN (",
                    ")",
                )
                .await?;
            self.prefetched_content_ids.extend(existing_ids.iter().cloned());
            for prefetched in content_rows {
                self.existing_contents.insert(prefetched.entry_id, prefetched.row);
            }
        }

        if items.iter().any(|it| it.prep.record.state.is_some()) {
            let state_rows: Vec<PrefetchedByEntryIdRow<EntryStateRow>> = fetch_chunked_by_ids(
                tx,
                existing_ids,
                "SELECT entry_id, inbox_state, read_at, progress, interaction_updated_at, hlc
                 FROM entry_state WHERE entry_id IN (",
                ")",
            )
            .await?;
            self.prefetched_state_ids.extend(existing_ids.iter().cloned());
            for prefetched in state_rows {
                self.existing_states.insert(prefetched.entry_id, prefetched.row);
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

    pub(super) async fn is_in_non_public_feed_in_tx(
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
                    CachedIdLookup::Hit(Some(_))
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

    pub(super) async fn find_identifier_owner_in_tx(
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

    pub(super) fn is_identifier_known_absent(&self, scheme: &str, val: &str) -> bool {
        self.prefetched_ident_lookups.get(scheme).is_some_and(|vals| vals.contains(val))
            && !self.ident_owners.get(scheme).is_some_and(|m| m.contains_key(val))
    }

    pub(super) fn is_identifier_known_present(
        &self,
        entry_id: &str,
        scheme: &str,
        val: &str,
    ) -> bool {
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

    pub(super) fn record_inserted_identifier(
        &mut self,
        entry_id: &str,
        scheme: String,
        val: String,
    ) {
        if scheme == roche_core::identity::SCHEME_FEED_GUID
            && !roche_core::feeds::is_antennapod_fallback_feed_guid(&val)
            && let Some((feed_id, _)) = val.split_once(':')
            && !feed_id.is_empty()
        {
            self.evict_fallback_feed_guids(entry_id, feed_id);
        }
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

    fn evict_fallback_feed_guids(&mut self, entry_id: &str, feed_id: &str) {
        let scheme = roche_core::identity::SCHEME_FEED_GUID;
        let prefix = format!("{feed_id}:ap-fallback:");
        let mut evicted: Vec<String> = Vec::new();
        if let Some(vals) = self.owned_idents.get_mut(entry_id).and_then(|m| m.get_mut(scheme)) {
            vals.retain(|v| {
                let stale = v.starts_with(&prefix);
                if stale {
                    evicted.push(v.clone());
                }
                !stale
            });
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme) {
            owners.retain(|v, owner| {
                let stale = owner == entry_id && v.starts_with(&prefix);
                if stale {
                    evicted.push(v.clone());
                }
                !stale
            });
        }
        if let Some(lookups) = self.prefetched_ident_lookups.get_mut(scheme) {
            for v in evicted {
                lookups.remove(&v);
            }
        }
    }

    pub(super) fn invalidate_identifier_lookup(&mut self, scheme: &str, val: &str) {
        if let Some(vals) = self.prefetched_ident_lookups.get_mut(scheme) {
            vals.remove(val);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme) {
            owners.remove(val);
        }
    }

    pub(super) fn record_deleted_editable_idents(&mut self, entry_id: &str) {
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

    pub(super) fn record_deleted_identifier(&mut self, entry_id: &str, scheme: &str, val: &str) {
        if let Some(vals) = self.owned_idents.get_mut(entry_id).and_then(|m| m.get_mut(scheme)) {
            vals.remove(val);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme)
            && owners.get(val).is_some_and(|owner| owner == entry_id)
        {
            owners.remove(val);
        }
    }

    pub(super) fn record_deleted_scheme(&mut self, entry_id: &str, scheme: &str) {
        if let Some(by_scheme) = self.owned_idents.get_mut(entry_id) {
            by_scheme.remove(scheme);
        }
        if let Some(owners) = self.ident_owners.get_mut(scheme) {
            owners.retain(|_, owner| owner != entry_id);
        }
    }

    pub(super) async fn ensure_owned_idents_loaded_in_tx(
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

    pub(super) fn entry_has_scheme(&self, entry_id: &str, scheme: &str) -> bool {
        self.owned_idents
            .get(entry_id)
            .and_then(|by_scheme| by_scheme.get(scheme))
            .is_some_and(|vals| !vals.is_empty())
    }

    pub(super) fn entry_omits_url_identity(&self, kind: EntryKind, entry_id: &str) -> bool {
        kind == EntryKind::PodcastEpisode
            && self.entry_has_scheme(entry_id, roche_core::identity::SCHEME_FEED_GUID)
            && !self.entry_has_scheme(entry_id, "url")
    }

    pub(super) fn record_new_entry(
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

    pub(super) fn invalidate_entry_after_fallback(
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

    pub(super) async fn get_existing_entry_in_tx(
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

    pub(super) async fn get_existing_content_in_tx(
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

    pub(super) async fn get_existing_state_in_tx(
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
