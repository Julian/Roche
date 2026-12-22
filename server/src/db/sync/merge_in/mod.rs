mod boards;
mod entries;
mod graph;
mod simulcast;
mod tombstones;

use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    crdt::tombstone_beats_record,
    hlc::{HlcTimestamp, MAX_CLOCK_DRIFT_MS, MAX_HLC_WALL_MS, compare_hlc},
    hrw::{
        MAX_CELLULAR_PEER_WEIGHT, MAX_PEER_WEIGHT, NetworkTier, SERVER_PEER_ID, bound_peer_weight,
    },
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    SERVER_PEER_DEVICE_NAME, SyncRepo,
    merge_out::{OutgoingSyncOptions, resolve_content_since},
    models::{
        InsertedItemCandidate, MAX_PEER_SYNC_PAGE_BYTES, MAX_PEER_SYNC_PAGE_CHANGES,
        PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncEntry, SyncResetReason,
    },
};
use crate::db::{
    ActivityEntityType, CatalogRepo, DbResult as Result, WriteTx,
    query_util::{
        SQLITE_BIND_CHUNK, fetch_chunked_by_ids, fetch_chunked_with_builder, push_bound_id_list,
    },
};

const PURE_PULL_PEER_FRESHNESS_SECS: i64 = 30;

/// Conservative allowlist of primary keys cleanly written by the requesting peer during the
/// current `WriteTx` with zero ID remapping, sanitization alterations, server LWW overrides,
/// conflict merges, or side-effect mutations.
///
/// Any entity touched twice in the same batch or mutated by a side effect / conflict is moved to
/// its corresponding `tainted_*` set so it can never be suppressed.
#[derive(Debug, Default)]
pub(in crate::db::sync) struct CleanEchoSkipSet {
    entries: HashSet<String>,
    tainted_entries: HashSet<String>,
    collection_entries: HashSet<(String, String)>,
    tainted_collection_entries: HashSet<(String, String)>,
    collection_generators: HashSet<String>,
    tainted_collection_generators: HashSet<String>,
    consumption_log: HashSet<String>,
    tainted_consumption_log: HashSet<String>,
    comparisons: HashSet<String>,
    tainted_comparisons: HashSet<String>,
    tombstones: HashSet<(ActivityEntityType, String)>,
    tainted_tombstones: HashSet<(ActivityEntityType, String)>,
    boards: HashSet<String>,
    tainted_boards: HashSet<String>,
    board_item_states: HashSet<(String, String)>,
    tainted_board_item_states: HashSet<(String, String)>,
    feed_links: HashSet<(String, String)>,
    tainted_feed_links: HashSet<(String, String)>,
    entry_links: HashSet<(String, String)>,
    tainted_entry_links: HashSet<(String, String)>,
}

impl CleanEchoSkipSet {
    fn record_key<K: Eq + std::hash::Hash>(
        clean: &mut HashSet<K>,
        tainted: &mut HashSet<K>,
        key: K,
        is_clean: bool,
    ) {
        if !is_clean || tainted.contains(&key) {
            clean.remove(&key);
            tainted.insert(key);
            return;
        }
        if clean.contains(&key) {
            clean.remove(&key);
            tainted.insert(key);
        } else {
            clean.insert(key);
        }
    }

    fn taint_key<K: Eq + std::hash::Hash>(
        clean: &mut HashSet<K>,
        tainted: &mut HashSet<K>,
        key: K,
    ) {
        clean.remove(&key);
        tainted.insert(key);
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
            && self.collection_entries.is_empty()
            && self.collection_generators.is_empty()
            && self.consumption_log.is_empty()
            && self.comparisons.is_empty()
            && self.tombstones.is_empty()
            && self.boards.is_empty()
            && self.board_item_states.is_empty()
            && self.feed_links.is_empty()
            && self.entry_links.is_empty()
    }

    #[cfg(test)]
    pub fn insert_clean_entry(&mut self, id: String) {
        self.entries.insert(id);
    }
}

/// Outgoing filter restricting opt-in echo suppression strictly to rows whose `sync_seq` falls
/// inside the requesting peer's own `(pre_merge_seq, post_merge_seq]` write window AND whose PK is
/// present in `clean`.
#[derive(Debug)]
pub(in crate::db::sync) struct EchoSkipFilter {
    pub pre_merge_seq: i64,
    pub post_merge_seq: i64,
    pub clean: CleanEchoSkipSet,
}

impl EchoSkipFilter {
    const fn in_merge_window(&self, row_sync_seq: i64) -> bool {
        row_sync_seq > self.pre_merge_seq && row_sync_seq <= self.post_merge_seq
    }

    pub fn skip_entry(&self, id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq) && self.clean.entries.contains(id)
    }

    pub fn skip_collection_entry(&self, col_id: &str, entry_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq)
            && !self.clean.collection_entries.is_empty()
            && self.clean.collection_entries.contains(&(col_id.to_owned(), entry_id.to_owned()))
    }

    pub fn skip_generator(&self, col_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq) && self.clean.collection_generators.contains(col_id)
    }

    pub fn skip_consumption_log(&self, log_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq) && self.clean.consumption_log.contains(log_id)
    }

    pub fn skip_comparison(&self, comp_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq) && self.clean.comparisons.contains(comp_id)
    }

    pub fn skip_tombstone(
        &self,
        entity_type: ActivityEntityType,
        natural_key: &str,
        sync_seq: i64,
    ) -> bool {
        self.in_merge_window(sync_seq)
            && !self.clean.tombstones.is_empty()
            && self.clean.tombstones.contains(&(entity_type, natural_key.to_owned()))
    }

    pub fn skip_board(&self, board_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq) && self.clean.boards.contains(board_id)
    }

    pub fn skip_board_item_state(&self, board_id: &str, external_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq)
            && !self.clean.board_item_states.is_empty()
            && self.clean.board_item_states.contains(&(board_id.to_owned(), external_id.to_owned()))
    }

    pub fn skip_feed_link(&self, first_feed_id: &str, second_feed_id: &str, sync_seq: i64) -> bool {
        self.in_merge_window(sync_seq)
            && !self.clean.feed_links.is_empty()
            && self
                .clean
                .feed_links
                .contains(&(first_feed_id.to_owned(), second_feed_id.to_owned()))
    }

    pub fn skip_entry_link(
        &self,
        first_entry_id: &str,
        second_entry_id: &str,
        sync_seq: i64,
    ) -> bool {
        self.in_merge_window(sync_seq)
            && !self.clean.entry_links.is_empty()
            && self
                .clean
                .entry_links
                .contains(&(first_entry_id.to_owned(), second_entry_id.to_owned()))
    }
}

pub(super) struct MergeContext<'a> {
    pub peer_id: &'a str,
    pub now: UtcDateTime,
    pub since_seq: i64,
    pub id_resolver: IdResolver,
    pub tag_index: TagIndex,
    pub item_tombstones: ItemTombstoneIndex,
    pub deferred_entry_deletes: Vec<(String, UtcDateTime, String)>,
    pub echo_skip: Option<CleanEchoSkipSet>,
}

impl<'a> MergeContext<'a> {
    #[cfg(test)]
    pub fn new(peer_id: &'a str, now: UtcDateTime) -> Self {
        Self::new_with_echo(peer_id, now, 0, false)
    }

    pub fn new_with_echo(
        peer_id: &'a str,
        now: UtcDateTime,
        since_seq: i64,
        track_clean_echo: bool,
    ) -> Self {
        Self {
            peer_id,
            now,
            since_seq,
            id_resolver: IdResolver::default(),
            tag_index: TagIndex::default(),
            item_tombstones: ItemTombstoneIndex::default(),
            deferred_entry_deletes: Vec::new(),
            echo_skip: track_clean_echo.then(CleanEchoSkipSet::default),
        }
    }

    pub fn into_echo_skip_filter(
        self,
        pre_merge_seq: i64,
        post_merge_seq: i64,
    ) -> Option<EchoSkipFilter> {
        let clean = self.echo_skip?;
        if post_merge_seq <= pre_merge_seq || clean.is_empty() {
            return None;
        }
        Some(EchoSkipFilter { pre_merge_seq, post_merge_seq, clean })
    }

    pub fn record_entry_echo(&mut self, id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.entries,
                &mut skip.tainted_entries,
                id.to_owned(),
                is_clean,
            );
        }
    }

    pub fn taint_entry_echo(&mut self, id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.entries,
                &mut skip.tainted_entries,
                id.to_owned(),
            );
        }
    }

    pub fn record_collection_entry_echo(&mut self, col_id: &str, entry_id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.collection_entries,
                &mut skip.tainted_collection_entries,
                (col_id.to_owned(), entry_id.to_owned()),
                is_clean,
            );
        }
    }

    pub fn taint_collection_entry_echo(&mut self, col_id: &str, entry_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.collection_entries,
                &mut skip.tainted_collection_entries,
                (col_id.to_owned(), entry_id.to_owned()),
            );
        }
    }

    pub fn taint_all_collection_entries_for_entry_echo(&mut self, entry_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            let matching: Vec<(String, String)> = skip
                .collection_entries
                .iter()
                .filter(|(_, eid)| eid == entry_id)
                .cloned()
                .collect();
            for key in matching {
                skip.collection_entries.remove(&key);
                skip.tainted_collection_entries.insert(key);
            }
            for sys_col_id in [
                roche_core::identity::WANT_TO_READ_COLLECTION_ID,
                roche_core::identity::UP_NEXT_COLLECTION_ID,
            ] {
                CleanEchoSkipSet::taint_key(
                    &mut skip.collection_entries,
                    &mut skip.tainted_collection_entries,
                    (sys_col_id.to_owned(), entry_id.to_owned()),
                );
            }
        }
    }

    pub fn record_generator_echo(&mut self, col_id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.collection_generators,
                &mut skip.tainted_collection_generators,
                col_id.to_owned(),
                is_clean,
            );
        }
    }

    pub fn taint_generator_echo(&mut self, col_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.collection_generators,
                &mut skip.tainted_collection_generators,
                col_id.to_owned(),
            );
        }
    }

    pub fn record_consumption_log_echo(&mut self, log_id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.consumption_log,
                &mut skip.tainted_consumption_log,
                log_id.to_owned(),
                is_clean,
            );
        }
    }

    pub fn taint_consumption_log_echo(&mut self, log_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.consumption_log,
                &mut skip.tainted_consumption_log,
                log_id.to_owned(),
            );
        }
    }

    pub fn record_comparison_echo(&mut self, comp_id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.comparisons,
                &mut skip.tainted_comparisons,
                comp_id.to_owned(),
                is_clean,
            );
        }
    }

    pub fn taint_comparison_echo(&mut self, comp_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.comparisons,
                &mut skip.tainted_comparisons,
                comp_id.to_owned(),
            );
        }
    }

    pub fn record_tombstone_echo(
        &mut self,
        entity_type: ActivityEntityType,
        natural_key: &str,
        is_clean: bool,
    ) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.tombstones,
                &mut skip.tainted_tombstones,
                (entity_type, natural_key.to_owned()),
                is_clean,
            );
        }
    }

    pub fn taint_tombstone_echo(&mut self, entity_type: ActivityEntityType, natural_key: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.tombstones,
                &mut skip.tainted_tombstones,
                (entity_type, natural_key.to_owned()),
            );
        }
    }

    pub fn record_board_echo(&mut self, board_id: &str, is_clean: bool) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.boards,
                &mut skip.tainted_boards,
                board_id.to_owned(),
                is_clean,
            );
        }
    }

    pub fn taint_board_echo(&mut self, board_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.boards,
                &mut skip.tainted_boards,
                board_id.to_owned(),
            );
        }
    }

    pub fn record_board_item_state_echo(
        &mut self,
        board_id: &str,
        external_id: &str,
        is_clean: bool,
    ) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.board_item_states,
                &mut skip.tainted_board_item_states,
                (board_id.to_owned(), external_id.to_owned()),
                is_clean,
            );
        }
    }

    pub fn record_feed_link_echo(
        &mut self,
        first_feed_id: &str,
        second_feed_id: &str,
        is_clean: bool,
    ) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.feed_links,
                &mut skip.tainted_feed_links,
                (first_feed_id.to_owned(), second_feed_id.to_owned()),
                is_clean,
            );
        }
    }

    pub fn taint_feed_link_echo(&mut self, first_feed_id: &str, second_feed_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.feed_links,
                &mut skip.tainted_feed_links,
                (first_feed_id.to_owned(), second_feed_id.to_owned()),
            );
        }
    }

    pub fn record_entry_link_echo(
        &mut self,
        first_entry_id: &str,
        second_entry_id: &str,
        is_clean: bool,
    ) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::record_key(
                &mut skip.entry_links,
                &mut skip.tainted_entry_links,
                (first_entry_id.to_owned(), second_entry_id.to_owned()),
                is_clean,
            );
        }
    }

    pub fn taint_entry_link_echo(&mut self, first_entry_id: &str, second_entry_id: &str) {
        if let Some(ref mut skip) = self.echo_skip {
            CleanEchoSkipSet::taint_key(
                &mut skip.entry_links,
                &mut skip.tainted_entry_links,
                (first_entry_id.to_owned(), second_entry_id.to_owned()),
            );
        }
    }
}

/// Lazily / batch-scoped in-memory index of `sync_tombstones` rows with `entity_type = 'item'`
/// keyed by both exact `natural_key` and canonical item URL suffix (after the first `\0`, matching
/// `apply_item_tombstone_in_tx`).
///
/// Small/moderate batches load only the exact keys or URL suffixes referenced by the incoming
/// entries instead of materializing every historical item tombstone in SQLite; large suffix-lookup
/// batches fall back to loading all item tombstones once.
#[derive(Debug, Default)]
pub(super) struct ItemTombstoneIndex {
    loaded_all: bool,
    loaded_exact: HashSet<String>,
    loaded_suffixes: HashSet<String>,
    by_exact: HashMap<String, String>,
    by_suffix: HashMap<String, Vec<String>>,
}

impl ItemTombstoneIndex {
    fn insert_row(&mut self, natural_key: String, hlc: String) {
        if !self.by_exact.contains_key(&natural_key)
            && let Some((_, suffix)) = natural_key.split_once('\0')
        {
            self.by_suffix.entry(suffix.to_owned()).or_default().push(natural_key.clone());
        }
        self.by_exact.insert(natural_key, hlc);
    }

    pub async fn ensure_loaded(
        &mut self,
        tx: &mut SqliteConnection,
    ) -> std::result::Result<(), sqlx::Error> {
        if self.loaded_all {
            return Ok(());
        }
        let rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT natural_key, hlc FROM sync_tombstones WHERE entity_type = 'item'",
        )
        .fetch_all(&mut *tx)
        .await?;
        for (natural_key, hlc) in rows {
            self.insert_row(natural_key, hlc);
        }
        self.loaded_all = true;
        Ok(())
    }

    pub async fn preload_for_batch(
        &mut self,
        tx: &mut SqliteConnection,
        exact_keys: &[String],
        suffix_urls: &[String],
    ) -> std::result::Result<(), sqlx::Error> {
        if self.loaded_all || (exact_keys.is_empty() && suffix_urls.is_empty()) {
            return Ok(());
        }

        let mut unloaded_suffixes: Vec<&str> = Vec::new();
        let mut seen_suffixes: HashSet<&str> = HashSet::new();
        for suf in suffix_urls {
            let s = suf.as_str();
            if !s.is_empty() && !self.loaded_suffixes.contains(s) && seen_suffixes.insert(s) {
                unloaded_suffixes.push(s);
            }
        }
        if unloaded_suffixes.len() > SQLITE_BIND_CHUNK {
            return self.ensure_loaded(tx).await;
        }
        if !unloaded_suffixes.is_empty() {
            // SQLite's `TEXT` `substr()`/`length()` stop at embedded NUL bytes (`\0`), whereas
            // `item_natural_key` uses `\0` as the `<feed_url|manual>\0<item_url>` delimiter.
            // Cast to `BLOB` so `instr`/`substr` operate on exact byte offsets (including UTF-8).
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT natural_key, hlc
                 FROM sync_tombstones
                 WHERE entity_type = 'item'
                   AND instr(CAST(natural_key AS BLOB), X'00') > 0
                   AND CAST(
                       substr(
                           CAST(natural_key AS BLOB),
                           instr(CAST(natural_key AS BLOB), X'00') + 1
                       ) AS TEXT
                   ) IN (",
            );
            push_bound_id_list(&mut qb, &unloaded_suffixes);
            qb.push(")");
            let rows: Vec<(String, String)> = qb.build_query_as().fetch_all(&mut *tx).await?;
            for (natural_key, hlc) in rows {
                self.insert_row(natural_key, hlc);
            }
            for suf in unloaded_suffixes {
                self.loaded_suffixes.insert(suf.to_owned());
            }
        }

        let mut unloaded_exact: Vec<&str> = Vec::new();
        let mut seen_exact: HashSet<&str> = HashSet::new();
        for key in exact_keys {
            let k = key.as_str();
            let covered_by_suffix =
                k.split_once('\0').is_some_and(|(_, suf)| self.loaded_suffixes.contains(suf));
            if !k.is_empty()
                && !covered_by_suffix
                && !self.loaded_exact.contains(k)
                && seen_exact.insert(k)
            {
                unloaded_exact.push(k);
            }
        }
        if !unloaded_exact.is_empty() {
            let rows: Vec<(String, String)> =
                fetch_chunked_with_builder(tx, &unloaded_exact, |chunk| {
                    let mut qb = QueryBuilder::<Sqlite>::new(
                        "SELECT natural_key, hlc
                         FROM sync_tombstones
                         WHERE entity_type = 'item' AND natural_key IN (",
                    );
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    qb
                })
                .await?;
            for (natural_key, hlc) in rows {
                self.insert_row(natural_key, hlc);
            }
            for key in unloaded_exact {
                self.loaded_exact.insert(key.to_owned());
            }
        }
        Ok(())
    }

    pub async fn ensure_loaded_for_item(
        &mut self,
        tx: &mut SqliteConnection,
        resolved_feed_url: Option<&str>,
        nat_feed: &str,
        nat_manual: &str,
        item_url: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        if self.loaded_all {
            return Ok(());
        }
        if resolved_feed_url.is_some() {
            let mut missing = Vec::with_capacity(2);
            for k in [nat_feed, nat_manual] {
                let covered = self.loaded_exact.contains(k)
                    || k.split_once('\0')
                        .is_some_and(|(_, suf)| self.loaded_suffixes.contains(suf));
                if !covered && !missing.iter().any(|existing| existing == k) {
                    missing.push(k.to_owned());
                }
            }
            if !missing.is_empty() {
                self.preload_for_batch(tx, &missing, &[]).await?;
            }
        } else if !self.loaded_suffixes.contains(item_url) {
            self.preload_for_batch(tx, &[], &[item_url.to_owned()]).await?;
        }
        Ok(())
    }

    pub fn matching_for_item(
        &self,
        resolved_feed_url: Option<&str>,
        nat_feed: &str,
        nat_manual: &str,
        item_url: &str,
    ) -> Vec<(&str, &str)> {
        if resolved_feed_url.is_some() {
            let mut out = Vec::with_capacity(2);
            if let Some((k, hlc)) = self.by_exact.get_key_value(nat_feed) {
                out.push((k.as_str(), hlc.as_str()));
            }
            if nat_manual != nat_feed
                && let Some((k, hlc)) = self.by_exact.get_key_value(nat_manual)
            {
                out.push((k.as_str(), hlc.as_str()));
            }
            return out;
        }

        let mut out = Vec::new();
        let seen_manual = if let Some((k, hlc)) = self.by_exact.get_key_value(nat_manual) {
            out.push((k.as_str(), hlc.as_str()));
            true
        } else {
            false
        };
        if let Some(keys) = self.by_suffix.get(item_url) {
            for key in keys {
                if seen_manual && key.as_str() == nat_manual {
                    continue;
                }
                if let Some((k, hlc)) = self.by_exact.get_key_value(key) {
                    out.push((k.as_str(), hlc.as_str()));
                }
            }
        }
        out
    }

    pub fn remove(&mut self, natural_key: &str) {
        if self.by_exact.remove(natural_key).is_none() {
            return;
        }
        if let Some((_, suffix)) = natural_key.split_once('\0')
            && let Some(keys) = self.by_suffix.get_mut(suffix)
        {
            keys.retain(|existing| existing != natural_key);
            if keys.is_empty() {
                self.by_suffix.remove(suffix);
            }
        }
    }

    #[cfg(test)]
    pub const fn is_fully_loaded(&self) -> bool {
        self.loaded_all
    }
}

fn resolve_id_from_fetched(
    start: &str,
    fetched: &HashMap<String, Option<String>>,
    live_cache: &HashMap<String, Option<String>>,
) -> Option<String> {
    let mut cur = start;
    let mut visited: HashSet<&str> = HashSet::with_capacity(4);
    for _ in 0..32 {
        if !visited.insert(cur) {
            return None;
        }
        if let Some(merged_into_id) = fetched.get(cur) {
            match merged_into_id {
                None => return Some(cur.to_owned()),
                Some(next_id) => cur = next_id.as_str(),
            }
        } else {
            return live_cache.get(cur)?.clone();
        }
    }
    None
}

#[derive(Debug, Default)]
pub(super) struct IdResolver {
    remap: HashMap<String, String>,
    live_cache: HashMap<String, Option<String>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum CachedIdLookup<'a> {
    Hit(Option<&'a str>),
    Miss,
}

impl IdResolver {
    pub fn record(&mut self, raw_id: &str, canonical_id: &str) {
        let trimmed = raw_id.trim();
        if !trimmed.is_empty() {
            self.remap.insert(trimmed.to_owned(), canonical_id.to_owned());
        }
        self.remap.insert(canonical_id.to_owned(), canonical_id.to_owned());
        self.live_cache.insert(canonical_id.to_owned(), Some(canonical_id.to_owned()));
    }

    pub fn record_alias(&mut self, from_id: &str, to_id: &str) {
        let trimmed = from_id.trim();
        if !trimmed.is_empty() {
            self.remap.insert(trimmed.to_owned(), to_id.to_owned());
            self.live_cache.remove(trimmed);
        }
    }

    pub fn invalidate_live_cache(&mut self) {
        self.live_cache.clear();
    }

    /// Drops only negative (`None`) entries from `live_cache`, e.g. after side-effect entry
    /// synthesis (`artist` rows created while consuming an album/song) without discarding valid
    /// positive live ID resolutions.
    pub fn invalidate_negative_cache(&mut self) {
        self.live_cache.retain(|_, resolved| resolved.is_some());
    }

    pub fn invalidate_deleted(&mut self, id: &str) {
        let trimmed = id.trim();
        if trimmed.is_empty() {
            return;
        }
        self.remap.retain(|k, v| k != trimmed && v != trimmed);
        self.live_cache.retain(|k, v| k != trimmed && v.as_deref() != Some(trimmed));
    }

    pub fn mapped<'a>(&'a self, raw_id: &'a str) -> &'a str {
        let trimmed = raw_id.trim();
        self.remap.get(trimmed).map_or(trimmed, String::as_str)
    }

    /// Returns the cached `CatalogRepo::follow_merged_id_in_tx` result for a local DB `entries.id`
    /// without applying peer-ID `remap` translation.
    pub fn follow_db_id_cached(&self, db_id: &str) -> CachedIdLookup<'_> {
        let trimmed = db_id.trim();
        if trimmed.is_empty() {
            return CachedIdLookup::Hit(None);
        }
        self.live_cache
            .get(trimmed)
            .map_or(CachedIdLookup::Miss, |resolved| CachedIdLookup::Hit(resolved.as_deref()))
    }

    /// Prefetches `CatalogRepo::follow_merged_id_in_tx` results for local DB `entries.id` values
    /// without applying peer-ID `remap` translation.
    pub async fn prefetch_db_ids_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        db_ids: &[String],
    ) -> std::result::Result<(), sqlx::Error> {
        let mut initial_targets: Vec<String> = Vec::new();
        let mut seen_initial: HashSet<String> = HashSet::new();
        for raw_id in db_ids {
            let trimmed = raw_id.trim();
            if !trimmed.is_empty()
                && !self.live_cache.contains_key(trimmed)
                && seen_initial.insert(trimmed.to_owned())
            {
                initial_targets.push(trimmed.to_owned());
            }
        }
        self.prefetch_db_ids_owned_in_tx(tx, initial_targets).await
    }

    async fn prefetch_db_ids_owned_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        initial_targets: Vec<String>,
    ) -> std::result::Result<(), sqlx::Error> {
        if initial_targets.is_empty() {
            return Ok(());
        }

        let mut fetched: HashMap<String, Option<String>> =
            HashMap::with_capacity(initial_targets.len());
        let mut frontier: Vec<String> = initial_targets.clone();
        for _ in 0..32 {
            if frontier.is_empty() {
                break;
            }
            let rows: Vec<(String, Option<String>)> = fetch_chunked_by_ids(
                tx,
                &frontier,
                "SELECT id, merged_into_id FROM entries WHERE id IN (",
                ")",
            )
            .await?;
            for (id, merged_into_id) in rows {
                fetched.insert(id, merged_into_id);
            }
            let mut next_frontier = Vec::new();
            let mut next_seen: HashSet<&str> = HashSet::new();
            for id in &frontier {
                if let Some(Some(next_id)) = fetched.get(id)
                    && !self.live_cache.contains_key(next_id)
                    && !fetched.contains_key(next_id)
                    && next_seen.insert(next_id.as_str())
                {
                    next_frontier.push(next_id.clone());
                }
            }
            frontier = next_frontier;
        }

        for (id, merged_into_id) in &fetched {
            if merged_into_id.is_none() {
                self.live_cache.insert(id.clone(), Some(id.clone()));
            }
        }
        for start in initial_targets {
            let resolved = resolve_id_from_fetched(&start, &fetched, &self.live_cache);
            self.live_cache.insert(start, resolved);
        }
        Ok(())
    }

    pub async fn prefetch_live_ids_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        raw_ids: &[String],
    ) -> std::result::Result<(), sqlx::Error> {
        let mut mapped_targets: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        for raw_id in raw_ids {
            let mapped = self.mapped(raw_id);
            if !mapped.is_empty()
                && !self.live_cache.contains_key(mapped)
                && seen.insert(mapped.to_owned())
            {
                mapped_targets.push(mapped.to_owned());
            }
        }
        self.prefetch_db_ids_owned_in_tx(tx, mapped_targets).await
    }

    /// Cached equivalent of `CatalogRepo::follow_merged_id_in_tx` for a local DB `entries.id`
    /// without applying peer-ID `remap` translation.
    pub async fn follow_db_id_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        db_id: &str,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let trimmed = db_id.trim();
        if trimmed.is_empty() {
            return Ok(None);
        }
        if let Some(cached) = self.live_cache.get(trimmed) {
            return Ok(cached.clone());
        }
        let key = trimmed.to_owned();
        let resolved = CatalogRepo::follow_merged_id_in_tx(tx, &key).await?;
        self.live_cache.insert(key, resolved.clone());
        Ok(resolved)
    }

    pub async fn resolve_live_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        raw_id: &str,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let mapped = self.mapped(raw_id);
        if mapped.is_empty() {
            return Ok(None);
        }
        if let Some(cached) = self.live_cache.get(mapped) {
            return Ok(cached.clone());
        }
        let key = mapped.to_owned();
        self.follow_db_id_in_tx(tx, &key).await
    }

    pub async fn resolve_or_fallback_in_tx(
        &mut self,
        tx: &mut SqliteConnection,
        raw_id: &str,
    ) -> std::result::Result<String, sqlx::Error> {
        let trimmed = raw_id.trim();
        Ok(self.resolve_live_in_tx(tx, trimmed).await?.unwrap_or_else(|| trimmed.to_owned()))
    }
}

#[derive(Debug, Clone, sqlx::FromRow)]
pub(super) struct IndexedTag {
    pub id: String,
    pub title: String,
    pub slug: Option<String>,
    pub color: Option<String>,
    pub hlc: String,
    pub merged_into_id: Option<String>,
    pub sync_seq: i64,
}

#[derive(Debug, Default)]
pub(super) struct TagIndex {
    loaded: bool,
    by_id: HashMap<String, IndexedTag>,
    by_slug: HashMap<String, Vec<String>>,
    by_name: HashMap<String, Vec<String>>,
}

impl TagIndex {
    pub const fn is_loaded(&self) -> bool {
        self.loaded
    }

    pub async fn ensure_loaded(
        &mut self,
        tx: &mut SqliteConnection,
    ) -> std::result::Result<(), sqlx::Error> {
        if self.loaded {
            return Ok(());
        }
        let rows: Vec<IndexedTag> = sqlx::query_as(
            "SELECT e.id, e.title, cs.slug, cs.color, e.hlc, e.merged_into_id, e.sync_seq
             FROM entries e
             JOIN collection_specs cs ON cs.collection_id = e.id
             WHERE cs.collection_role = 'tag'",
        )
        .fetch_all(&mut *tx)
        .await?;
        for row in rows {
            self.insert_or_replace(row);
        }
        self.loaded = true;
        Ok(())
    }

    pub fn insert_or_replace(&mut self, tag: IndexedTag) {
        self.remove(&tag.id);
        let id = tag.id.clone();
        if let Some(slug) = tag.slug.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            self.by_slug.entry(slug.to_lowercase()).or_default().push(id.clone());
        }
        let name_key = tag.title.trim().to_lowercase();
        if !name_key.is_empty() {
            self.by_name.entry(name_key).or_default().push(id.clone());
        }
        self.by_id.insert(id, tag);
    }

    pub fn remove(&mut self, id: &str) {
        let Some(old) = self.by_id.remove(id) else {
            return;
        };
        if let Some(slug) = old.slug.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            let key = slug.to_lowercase();
            if let Some(ids) = self.by_slug.get_mut(&key) {
                ids.retain(|existing| existing != id);
                if ids.is_empty() {
                    self.by_slug.remove(&key);
                }
            }
        }
        let name_key = old.title.trim().to_lowercase();
        if let Some(ids) = self.by_name.get_mut(&name_key) {
            ids.retain(|existing| existing != id);
            if ids.is_empty() {
                self.by_name.remove(&name_key);
            }
        }
    }

    pub fn find_all_for_tombstone(&self, canon_key: &str) -> Vec<IndexedTag> {
        let want_slug = format!("tag:{canon_key}");
        let mut seen = HashSet::new();
        let mut matched = Vec::new();
        for id in self
            .by_slug
            .get(&want_slug)
            .into_iter()
            .flatten()
            .chain(self.by_name.get(canon_key).into_iter().flatten())
        {
            if seen.insert(id.as_str())
                && let Some(tag) = self.by_id.get(id)
            {
                matched.push(tag.clone());
            }
        }
        matched
    }

    pub fn find_live_for_merge(
        &self,
        det_id: &str,
        tag_slug: &str,
        nat_key: &str,
        rec_id: &str,
    ) -> Option<IndexedTag> {
        if let Some(tag) = self.by_id.get(det_id)
            && tag.merged_into_id.is_none()
        {
            return Some(tag.clone());
        }
        if let Some(ids) = self.by_slug.get(tag_slug) {
            for id in ids {
                if let Some(tag) = self.by_id.get(id)
                    && tag.merged_into_id.is_none()
                {
                    return Some(tag.clone());
                }
            }
        }
        if let Some(ids) = self.by_name.get(nat_key) {
            for id in ids {
                if let Some(tag) = self.by_id.get(id)
                    && tag.merged_into_id.is_none()
                {
                    return Some(tag.clone());
                }
            }
        }
        if !rec_id.is_empty()
            && let Some(tag) = self.by_id.get(rec_id)
            && tag.merged_into_id.is_none()
        {
            return Some(tag.clone());
        }
        None
    }
}

struct PeerSyncResetState {
    pre_merge_seq: i64,
    forced_reset_reason: Option<SyncResetReason>,
    mark_synced_epoch: Option<i64>,
    mark_resync_min_retained_seq: Option<i64>,
    existing_resync_min_retained_seq: i64,
    existing_paging_floor_seq: i64,
    existing_paging_target_seq: i64,
}

#[derive(sqlx::FromRow)]
struct PurePullClockRow {
    current_seq: i64,
    min_retained_seq: i64,
    last_hlc: String,
    restore_epoch: i64,
}

#[derive(sqlx::FromRow)]
struct PurePullPeerRow {
    device_name: String,
    network_tier: NetworkTier,
    weight: f64,
    last_seen_at: UtcDateTime,
    synced_epoch: i64,
    resync_min_retained_seq: i64,
    paging_floor_seq: i64,
    paging_target_seq: i64,
}

#[allow(clippy::too_many_arguments)]
const fn compute_peer_sync_reset_state(
    pre_merge_seq: i64,
    restore_epoch: i64,
    pre_merge_min_retained_seq: i64,
    existing_peer_epoch: i64,
    existing_resync_min_retained_seq: i64,
    existing_paging_floor_seq: i64,
    existing_paging_target_seq: i64,
    since_seq: i64,
) -> PeerSyncResetState {
    let cursor_ahead_of_server = since_seq > 0 && since_seq > pre_merge_seq;
    let peer_needs_restore_reset = since_seq > 0 && existing_peer_epoch < restore_epoch;
    let forced_reset_reason = if cursor_ahead_of_server || peer_needs_restore_reset {
        Some(SyncResetReason::RestoreRollback)
    } else {
        None
    };
    let mark_synced_epoch = if since_seq <= 0 { Some(restore_epoch) } else { None };
    let mark_resync_min_retained_seq = if since_seq <= 0 {
        Some(pre_merge_min_retained_seq)
    } else if since_seq >= pre_merge_min_retained_seq {
        Some(0)
    } else {
        None
    };
    PeerSyncResetState {
        pre_merge_seq,
        forced_reset_reason,
        mark_synced_epoch,
        mark_resync_min_retained_seq,
        existing_resync_min_retained_seq,
        existing_paging_floor_seq,
        existing_paging_target_seq,
    }
}

fn expected_existing_peer_weight(
    network_tier: NetworkTier,
    measured_weight: Option<f64>,
    stored_weight: f64,
) -> f64 {
    if network_tier == NetworkTier::Offline {
        0.0
    } else if let Some(w) = measured_weight {
        bound_peer_weight(network_tier, Some(w))
    } else if stored_weight > 0.0 {
        let max_tier_weight = match network_tier {
            NetworkTier::Offline => 0.0,
            NetworkTier::Cellular => MAX_CELLULAR_PEER_WEIGHT,
            NetworkTier::Wifi | NetworkTier::Wired => MAX_PEER_WEIGHT,
        };
        stored_weight.min(max_tier_weight)
    } else {
        bound_peer_weight(network_tier, None)
    }
}

const fn is_pure_pull_request(
    req: &PeerSyncRequest,
    prepared_entries: &[PreparedSyncEntry],
    prepared_boards: &[PreparedSyncBoard],
) -> bool {
    prepared_entries.is_empty()
        && req.collection_entries.is_empty()
        && req.collection_generators.is_empty()
        && req.consumption_log.is_empty()
        && req.comparisons.is_empty()
        && req.tombstones.is_empty()
        && prepared_boards.is_empty()
        && req.board_item_states.is_empty()
        && req.feed_links.is_empty()
        && req.entry_links.is_empty()
}

fn client_hlc_within_clock(client_hlc: Option<&str>, last_hlc: &str) -> bool {
    let Some(raw_client_hlc) = client_hlc.map(str::trim).filter(|s| !s.is_empty()) else {
        return true;
    };
    HlcTimestamp::parse(raw_client_hlc)
        .is_some_and(|parsed| compare_hlc(&parsed.encode(), last_hlc).is_le())
}

fn is_peer_fresh(
    now: UtcDateTime,
    last_seen: UtcDateTime,
    freshness_limit: SignedDuration,
) -> bool {
    let age = now.duration_since(last_seen);
    age >= SignedDuration::ZERO && age <= freshness_limit
}

fn peer_row_matches_pure_pull(
    peer: &PurePullPeerRow,
    device_name: &str,
    network_tier: NetworkTier,
    measured_weight: Option<f64>,
    now: UtcDateTime,
    freshness_limit: SignedDuration,
    peer_reset: &PeerSyncResetState,
) -> bool {
    let expected_weight = expected_existing_peer_weight(network_tier, measured_weight, peer.weight);
    peer.device_name == device_name
        && peer.network_tier == network_tier
        && (peer.weight - expected_weight).abs() <= f64::EPSILON
        && is_peer_fresh(now, peer.last_seen_at, freshness_limit)
        && peer_reset.mark_synced_epoch.is_none_or(|e| peer.synced_epoch >= e)
        && peer_reset.mark_resync_min_retained_seq.is_none_or(|v| peer.resync_min_retained_seq == v)
}

fn next_peer_paging_bounds_update(
    peer_id: &str,
    req_since_seq: i64,
    tracked_floor: i64,
    tracked_target: i64,
    response: &PeerSyncResponse,
) -> Option<(i64, i64)> {
    if peer_id.is_empty() || peer_id == SERVER_PEER_ID {
        return None;
    }
    let head_seq = response.server_head_seq.unwrap_or(response.sync_seq);
    if response.reset_required {
        return (tracked_floor != 0 || tracked_target != head_seq).then_some((0, head_seq));
    }
    if !response.has_more {
        return None;
    }
    let desired_floor = if req_since_seq <= 0 {
        0
    } else {
        resolve_content_since(req_since_seq.max(0), tracked_floor, tracked_target)
    };
    let needs_update = head_seq > tracked_target || desired_floor < tracked_floor;
    needs_update.then_some((desired_floor, head_seq))
}

impl SyncRepo<'_> {
    pub async fn merge_peer_state_prepared(
        &self,
        req: &PeerSyncRequest,
        prepared_entries: &[PreparedSyncEntry],
        prepared_boards: &[PreparedSyncBoard],
    ) -> Result<(PeerSyncResponse, Vec<InsertedItemCandidate>)> {
        self.merge_peer_state_prepared_with_limit(
            req,
            prepared_entries,
            prepared_boards,
            MAX_PEER_SYNC_PAGE_CHANGES,
        )
        .await
    }

    #[allow(clippy::too_many_lines)]
    pub(super) async fn merge_peer_state_prepared_with_limit(
        &self,
        req: &PeerSyncRequest,
        prepared_entries: &[PreparedSyncEntry],
        prepared_boards: &[PreparedSyncBoard],
        max_page_changes: usize,
    ) -> Result<(PeerSyncResponse, Vec<InsertedItemCandidate>)> {
        let now = crate::util::clock::now_utc();
        let now_ms = now.timestamp_millis();
        let peer_id = req.peer_id.trim();
        let safe_peer = if peer_id.is_empty() { "peer" } else { peer_id };
        let device_name = req
            .device_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(safe_peer);
        let measured_weight = if req.network_tier == NetworkTier::Offline {
            Some(0.0)
        } else {
            req.weight.map(|w| bound_peer_weight(req.network_tier, Some(w)))
        };

        if is_pure_pull_request(req, prepared_entries, prepared_boards)
            && let Some(response) = self
                .try_read_only_pure_pull(
                    req,
                    peer_id,
                    device_name,
                    measured_weight,
                    now,
                    now_ms,
                    max_page_changes,
                )
                .await?
        {
            return Ok((response, Vec::new()));
        }

        // Scan all incoming HLCs off the write lock to find the single maximum drift-clamped
        // valid HLC, avoiding up to 155k `tx.witness_hlc` calls (and counter runaway on repeated
        // identical timestamps) inside `WriteTx`.
        let max_request_hlc =
            find_max_request_hlc(req, prepared_entries, prepared_boards, now_ms).map(str::to_owned);

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let peer_reset =
            Self::prepare_peer_sync_reset_state_in_tx(tx.conn(), peer_id, req.since_seq).await?;

        Self::ensure_server_peer_in_tx(tx.conn(), now).await?;
        if !peer_id.is_empty() && peer_id != SERVER_PEER_ID {
            Self::upsert_peer_in_tx(
                tx.conn(),
                peer_id,
                device_name,
                req.network_tier,
                measured_weight,
                now,
                peer_reset.mark_synced_epoch,
                peer_reset.mark_resync_min_retained_seq,
            )
            .await?;
        }

        if let Some(ref max_hlc) = max_request_hlc {
            tx.witness_hlc(max_hlc, now_ms).await?;
        }

        let track_clean_echo = req.omit_unchanged_echo
            && peer_reset.forced_reset_reason.is_none()
            && req.since_seq > 0;
        let mut ctx =
            MergeContext::new_with_echo(safe_peer, now, req.since_seq.max(0), track_clean_echo);
        let inserted_candidates = Self::apply_incoming_sync_payload_in_tx(
            &mut tx,
            req,
            prepared_entries,
            prepared_boards,
            &mut ctx,
        )
        .await?;

        let post_merge_seq: i64 =
            sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
                .fetch_one(tx.conn())
                .await?;

        let (tracked_paging_floor, tracked_paging_target) = if !peer_id.is_empty()
            && peer_id != SERVER_PEER_ID
            && (req.since_seq <= 0 || peer_reset.forced_reset_reason.is_some())
        {
            Self::update_peer_paging_bounds_in_tx(tx.conn(), peer_id, 0, post_merge_seq).await?;
            (0, post_merge_seq)
        } else {
            (peer_reset.existing_paging_floor_seq, peer_reset.existing_paging_target_seq)
        };

        let server_hlc = tx.next_hlc_at(now_ms).await?;
        tx.commit().await?;

        let echo_filter = ctx.into_echo_skip_filter(peer_reset.pre_merge_seq, post_merge_seq);
        let response = self
            .collect_peer_sync_response_with_options(OutgoingSyncOptions {
                requested_since_seq: req.since_seq,
                max_page_changes: max_page_changes.max(1),
                page_budget: MAX_PEER_SYNC_PAGE_BYTES,
                server_hlc,
                now,
                forced_reset_reason: peer_reset.forced_reset_reason,
                peer_resync_min_retained_seq: peer_reset.existing_resync_min_retained_seq,
                peer_paging_floor_seq: tracked_paging_floor,
                peer_paging_target_seq: tracked_paging_target,
                echo_filter: echo_filter.as_ref(),
            })
            .await?;

        if let Some((desired_floor, head_seq)) = next_peer_paging_bounds_update(
            peer_id,
            req.since_seq,
            tracked_paging_floor,
            tracked_paging_target,
            &response,
        ) {
            self.update_peer_paging_bounds(peer_id, desired_floor, head_seq).await?;
        }

        Ok((response, inserted_candidates))
    }

    async fn apply_incoming_sync_payload_in_tx(
        tx: &mut WriteTx<'_>,
        req: &PeerSyncRequest,
        prepared_entries: &[PreparedSyncEntry],
        prepared_boards: &[PreparedSyncBoard],
        ctx: &mut MergeContext<'_>,
    ) -> Result<Vec<InsertedItemCandidate>> {
        Self::apply_incoming_entry_tombstones(tx, &req.tombstones, ctx).await?;

        let inserted_candidates = if prepared_entries.is_empty() {
            Vec::new()
        } else {
            Self::merge_incoming_entries_in_tx(tx, prepared_entries, &req.collection_entries, ctx)
                .await?
        };

        Self::apply_incoming_graph_tombstones(tx.conn(), &req.tombstones, ctx).await?;

        if !req.collection_entries.is_empty() {
            Self::merge_incoming_collection_entries_in_tx(tx, &req.collection_entries, ctx).await?;
        }
        // Merge simulcast links BEFORE `consumption_log` so same-batch `{entry_links, consumption_log}`
        // requests cleanly prune older sibling Want and Audio Up Next memberships!
        if !req.feed_links.is_empty() {
            Self::merge_incoming_feed_links_in_tx(tx.conn(), &req.feed_links, ctx).await?;
        }
        if !req.entry_links.is_empty() {
            Self::merge_incoming_entry_links_in_tx(tx.conn(), &req.entry_links, ctx).await?;
        }
        if !req.consumption_log.is_empty() {
            Self::merge_incoming_consumption_log_in_tx(tx, &req.consumption_log, ctx).await?;
        }
        if !req.comparisons.is_empty() {
            Self::merge_incoming_comparisons_in_tx(tx.conn(), &req.comparisons, ctx).await?;
        }
        Self::merge_incoming_generators_in_tx(tx, &req.collection_generators, ctx).await?;

        let board_id_remap = if prepared_boards.is_empty() {
            HashMap::new()
        } else {
            Self::merge_incoming_boards_in_tx(tx.conn(), prepared_boards, ctx).await?
        };
        if !req.board_item_states.is_empty() {
            Self::merge_incoming_board_item_states_in_tx(
                tx.conn(),
                &req.board_item_states,
                &board_id_remap,
                ctx,
            )
            .await?;
        }

        Ok(inserted_candidates)
    }

    async fn is_server_peer_fresh_in_tx(
        conn: &mut SqliteConnection,
        now: UtcDateTime,
        freshness_limit: SignedDuration,
    ) -> Result<bool> {
        let server_row: Option<(String, UtcDateTime)> =
            sqlx::query_as("SELECT device_name, last_seen_at FROM peer_nodes WHERE peer_id = ?")
                .bind(SERVER_PEER_ID)
                .fetch_optional(conn)
                .await?;
        Ok(server_row.is_some_and(|(name, last_seen)| {
            name == SERVER_PEER_DEVICE_NAME && is_peer_fresh(now, last_seen, freshness_limit)
        }))
    }

    /// Lock-free read-snapshot fast path for pure-pull sync pages (when all 10 incoming arrays are
    /// empty). Falls back to `Ok(None)` — releasing the `ReadTx` before any write lock acquisition
    /// — whenever peer metadata, freshness, reset markers, HLC causality, or stale local
    /// generators require a write transaction.
    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    async fn try_read_only_pure_pull(
        &self,
        req: &PeerSyncRequest,
        peer_id: &str,
        device_name: &str,
        measured_weight: Option<f64>,
        now: UtcDateTime,
        now_ms: i64,
        max_page_changes: usize,
    ) -> Result<Option<PeerSyncResponse>> {
        let mut tx = crate::db::begin_read(self.pool).await?;

        let clock: PurePullClockRow = sqlx::query_as(
            "SELECT current_seq, min_retained_seq, last_hlc, restore_epoch
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(tx.conn())
        .await?;

        if !client_hlc_within_clock(req.client_hlc.as_deref(), &clock.last_hlc) {
            return Ok(None);
        }

        let freshness_limit = SignedDuration::from_secs(PURE_PULL_PEER_FRESHNESS_SECS);
        if !Self::is_server_peer_fresh_in_tx(tx.conn(), now, freshness_limit).await? {
            return Ok(None);
        }

        let (
            existing_peer_epoch,
            existing_resync_min_retained_seq,
            existing_paging_floor_seq,
            existing_paging_target_seq,
            peer_row,
        ) = if !peer_id.is_empty() && peer_id != SERVER_PEER_ID {
            let Some(peer) = sqlx::query_as::<_, PurePullPeerRow>(
                "SELECT device_name, network_tier, weight, last_seen_at,
                        synced_epoch, resync_min_retained_seq,
                        paging_floor_seq, paging_target_seq
                 FROM peer_nodes
                 WHERE peer_id = ?",
            )
            .bind(peer_id)
            .fetch_optional(tx.conn())
            .await?
            else {
                return Ok(None);
            };
            (
                peer.synced_epoch,
                peer.resync_min_retained_seq,
                peer.paging_floor_seq,
                peer.paging_target_seq,
                Some(peer),
            )
        } else {
            (0, 0, 0, 0, None)
        };

        let peer_reset = compute_peer_sync_reset_state(
            clock.current_seq,
            clock.restore_epoch,
            clock.min_retained_seq,
            existing_peer_epoch,
            existing_resync_min_retained_seq,
            existing_paging_floor_seq,
            existing_paging_target_seq,
            req.since_seq,
        );

        if let Some(ref peer) = peer_row
            && !peer_row_matches_pure_pull(
                peer,
                device_name,
                req.network_tier,
                measured_weight,
                now,
                freshness_limit,
                &peer_reset,
            )
        {
            return Ok(None);
        }

        if Self::has_stale_local_generators_in_tx(tx.conn()).await? {
            return Ok(None);
        }

        // Pure pulls write no rows, so every returned record has `hlc <= clock.last_hlc`.
        // Echoing `clock.last_hlc` (instead of an unpersisted `now_hlc`) keeps subsequent
        // continuation pages on the lock-free read-only path when the client echoes `server_hlc`.
        let server_hlc = if clock.last_hlc.is_empty() {
            HlcTimestamp::new(now_ms, 0, SERVER_PEER_ID).encode()
        } else {
            clock.last_hlc
        };
        let response = self
            .collect_peer_sync_response_in_tx_with_options(
                tx,
                OutgoingSyncOptions {
                    requested_since_seq: req.since_seq,
                    max_page_changes: max_page_changes.max(1),
                    page_budget: MAX_PEER_SYNC_PAGE_BYTES,
                    server_hlc,
                    now,
                    forced_reset_reason: peer_reset.forced_reset_reason,
                    peer_resync_min_retained_seq: peer_reset.existing_resync_min_retained_seq,
                    peer_paging_floor_seq: existing_paging_floor_seq,
                    peer_paging_target_seq: existing_paging_target_seq,
                    echo_filter: None,
                },
            )
            .await?;
        if let Some((desired_floor, head_seq)) = next_peer_paging_bounds_update(
            peer_id,
            req.since_seq,
            existing_paging_floor_seq,
            existing_paging_target_seq,
            &response,
        ) {
            self.update_peer_paging_bounds(peer_id, desired_floor, head_seq).await?;
        }
        Ok(Some(response))
    }

    async fn prepare_peer_sync_reset_state_in_tx(
        conn: &mut SqliteConnection,
        peer_id: &str,
        since_seq: i64,
    ) -> Result<PeerSyncResetState> {
        let (pre_merge_seq, restore_epoch, pre_merge_min_retained_seq): (i64, i64, i64) =
            sqlx::query_as(
                "SELECT current_seq, restore_epoch, min_retained_seq FROM sync_clock WHERE id = 1",
            )
            .fetch_one(&mut *conn)
            .await?;
        let (
            existing_peer_epoch,
            existing_resync_min_retained_seq,
            existing_paging_floor_seq,
            existing_paging_target_seq,
        ): (i64, i64, i64, i64) = if !peer_id.is_empty() && peer_id != SERVER_PEER_ID {
            sqlx::query_as(
                "SELECT synced_epoch, resync_min_retained_seq, paging_floor_seq, paging_target_seq
                 FROM peer_nodes
                 WHERE peer_id = ?",
            )
            .bind(peer_id)
            .fetch_optional(&mut *conn)
            .await?
            .unwrap_or((0, 0, 0, 0))
        } else {
            (0, 0, 0, 0)
        };
        Ok(compute_peer_sync_reset_state(
            pre_merge_seq,
            restore_epoch,
            pre_merge_min_retained_seq,
            existing_peer_epoch,
            existing_resync_min_retained_seq,
            existing_paging_floor_seq,
            existing_paging_target_seq,
            since_seq,
        ))
    }

    #[cfg(test)]
    pub(crate) async fn merge_peer_state(
        &self,
        req: &PeerSyncRequest,
    ) -> Result<(PeerSyncResponse, Vec<InsertedItemCandidate>)> {
        self.merge_peer_state_with_limit(req, MAX_PEER_SYNC_PAGE_CHANGES).await
    }

    #[cfg(test)]
    pub(super) async fn merge_peer_state_with_limit(
        &self,
        req: &PeerSyncRequest,
        max_page_changes: usize,
    ) -> Result<(PeerSyncResponse, Vec<InsertedItemCandidate>)> {
        let prepared_entries: Vec<PreparedSyncEntry> =
            req.entries.iter().cloned().map(PreparedSyncEntry::from_pre_cleaned_record).collect();
        let prepared_boards: Vec<PreparedSyncBoard> = req
            .boards
            .iter()
            .cloned()
            .filter_map(PreparedSyncBoard::from_pre_cleaned_record)
            .collect();
        self.merge_peer_state_prepared_with_limit(
            req,
            &prepared_entries,
            &prepared_boards,
            max_page_changes,
        )
        .await
    }

    /// Checks whether an incoming record with `incoming_hlc` is suppressed by an existing
    /// tombstone for `(entity_type, natural_key)`.
    ///
    /// Returns `Ok(true)` when the tombstone wins (`incoming_hlc <= tomb_hlc`) and the incoming
    /// record must be skipped; otherwise clears any stale tombstone and returns `Ok(false)`.
    pub(super) async fn check_and_clear_tombstone_in_tx(
        tx: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        natural_key: &str,
        incoming_hlc: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        Self::check_and_clear_any_tombstone_in_tx(tx, entity_type, &[natural_key], incoming_hlc)
            .await
    }

    /// Checks whether an incoming record with `incoming_hlc` is suppressed by any existing
    /// tombstone matching any non-empty key in `natural_keys`.
    ///
    /// Evaluates all candidate keys before clearing anything: if any matching tombstone beats
    /// `incoming_hlc` (`tombstone_beats_record`), returns `Ok(true)` without mutating stale
    /// sibling tombstones; otherwise clears all stale matches and returns `Ok(false)`.
    pub(super) async fn check_and_clear_any_tombstone_in_tx(
        tx: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        natural_keys: &[&str],
        incoming_hlc: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let mut unique_keys: Vec<&str> = Vec::with_capacity(natural_keys.len());
        for raw in natural_keys {
            let trimmed = raw.trim();
            if !trimmed.is_empty() && !unique_keys.contains(&trimmed) {
                unique_keys.push(trimmed);
            }
        }
        if unique_keys.is_empty() {
            return Ok(false);
        }

        let rows: Vec<(String, String)> = fetch_chunked_with_builder(tx, &unique_keys, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT natural_key, hlc FROM sync_tombstones WHERE entity_type = ",
            );
            qb.push_bind(entity_type).push(" AND natural_key IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;

        if rows.iter().any(|(_, tomb_hlc)| tombstone_beats_record(tomb_hlc, incoming_hlc)) {
            return Ok(true);
        }
        for (stale_key, _) in rows {
            Self::clear_tombstone(tx, entity_type, &stale_key).await?;
        }
        Ok(false)
    }

    pub(super) async fn prefetch_tombstones_in_tx(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        keys: &[String],
    ) -> std::result::Result<HashMap<String, String>, sqlx::Error> {
        let mut unique: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        for raw in keys {
            let trimmed = raw.trim();
            if !trimmed.is_empty() && seen.insert(trimmed.to_owned()) {
                unique.push(trimmed.to_owned());
            }
        }
        Self::prefetch_tombstones_owned_in_tx(conn, entity_type, unique).await
    }

    async fn prefetch_tombstones_owned_in_tx(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        unique: Vec<String>,
    ) -> std::result::Result<HashMap<String, String>, sqlx::Error> {
        if unique.is_empty() {
            return Ok(HashMap::new());
        }
        let rows: Vec<(String, String)> = fetch_chunked_with_builder(conn, &unique, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT natural_key, hlc FROM sync_tombstones WHERE entity_type = ",
            );
            qb.push_bind(entity_type).push(" AND natural_key IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        Ok(rows.into_iter().collect())
    }

    pub(super) async fn check_and_clear_prefetched_tombstones_in_tx(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        prefetched: &mut HashMap<String, String>,
        natural_keys: &[&str],
        incoming_hlc: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        if prefetched.is_empty() {
            return Ok(false);
        }
        let mut stale: Vec<String> = Vec::new();
        for raw in natural_keys {
            let trimmed = raw.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Some(tomb_hlc) = prefetched.get(trimmed) {
                if tombstone_beats_record(tomb_hlc, incoming_hlc) {
                    return Ok(true);
                }
                if !stale.iter().any(|existing| existing == trimmed) {
                    stale.push(trimmed.to_owned());
                }
            }
        }
        for stale_key in stale {
            Self::clear_tombstone(conn, entity_type, &stale_key).await?;
            prefetched.remove(&stale_key);
        }
        Ok(false)
    }
}

/// Zero-allocation HLC validation matching [`HlcTimestamp::parse`] so scanning up to ~155k
/// incoming HLC strings off the write lock allocates no `String` per timestamp.
fn parse_valid_hlc_wall_counter(raw: &str) -> Option<(i64, u16)> {
    const WALL_WIDTH: usize = 15;
    const COUNTER_WIDTH: usize = 4;
    let trimmed = raw.trim();
    if trimmed.len() < WALL_WIDTH + 1 + COUNTER_WIDTH + 2 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    if bytes.get(WALL_WIDTH) != Some(&b'-')
        || bytes.get(WALL_WIDTH + 1 + COUNTER_WIDTH) != Some(&b'-')
    {
        return None;
    }
    let wall_str = trimmed.get(..WALL_WIDTH)?;
    if !wall_str.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let wall_ms = wall_str.parse::<i64>().ok()?;
    let counter_str = trimmed.get(WALL_WIDTH + 1..WALL_WIDTH + 1 + COUNTER_WIDTH)?;
    if !counter_str.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return None;
    }
    let counter = u16::from_str_radix(counter_str, 16).ok()?;
    let node_id = trimmed.get(WALL_WIDTH + 1 + COUNTER_WIDTH + 1..)?.trim();
    if node_id.is_empty()
        || node_id.len() > 64
        || !node_id.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | ':'))
    {
        return None;
    }
    Some((wall_ms, counter))
}

/// Finds the single maximum valid HLC string across the entire peer sync request after applying
/// the exact future-drift clamping rules of [`roche_core::hlc::HlcClock::witness`].
fn find_max_request_hlc<'a>(
    req: &'a PeerSyncRequest,
    prepared_entries: &'a [PreparedSyncEntry],
    prepared_boards: &'a [PreparedSyncBoard],
    now_ms: i64,
) -> Option<&'a str> {
    let phys = now_ms.clamp(0, MAX_HLC_WALL_MS);
    let max_allowed_wall = phys.saturating_add(MAX_CLOCK_DRIFT_MS).min(MAX_HLC_WALL_MS);
    let mut best: Option<((i64, u16), &'a str)> = None;

    let mut consider = |raw: &'a str| {
        if raw.is_empty() {
            return;
        }
        let Some((wall_ms, counter)) = parse_valid_hlc_wall_counter(raw) else {
            return;
        };
        let eff = if wall_ms > max_allowed_wall {
            (max_allowed_wall, 0)
        } else {
            (wall_ms.clamp(0, MAX_HLC_WALL_MS), counter)
        };
        if best.is_none_or(|(best_eff, _)| eff > best_eff) {
            best = Some((eff, raw));
        }
    };

    if let Some(ref client_hlc) = req.client_hlc {
        consider(client_hlc);
    }
    for prep in prepared_entries {
        let entry = &prep.record;
        consider(&entry.hlc);
        if let Some(ref st) = entry.state {
            consider(&st.hlc);
        }
        if let Some(ref fs) = entry.feed_source {
            consider(&fs.hlc);
        }
    }
    for ce in &req.collection_entries {
        consider(&ce.hlc);
    }
    for gen_rec in &req.collection_generators {
        consider(&gen_rec.hlc);
    }
    for log in &req.consumption_log {
        consider(&log.hlc);
    }
    for comp in &req.comparisons {
        consider(&comp.hlc);
    }
    for tomb in &req.tombstones {
        consider(&tomb.hlc);
    }
    for board in prepared_boards {
        consider(&board.record.hlc);
        consider(&board.record.snapshot_hlc);
    }
    for st in &req.board_item_states {
        consider(&st.hlc);
    }
    for fl in &req.feed_links {
        consider(&fl.hlc);
    }
    for el in &req.entry_links {
        consider(&el.hlc);
    }

    best.map(|(_, raw)| raw)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use jiff::SignedDuration;
    use roche_core::UtcDateTime;

    use roche_core::{
        hlc::HlcTimestamp,
        identity::{
            UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID, canonicalize_sync_url,
            deterministic_feed_id, deterministic_item_id, feed_natural_key, item_natural_key,
        },
    };

    use crate::db::{
        ActivityEntityType, CollectionRole, ConsumptionStatus, Db, EntryKind, InboxState,
        PeerSyncRequest, SyncCollectionGeneratorRecord, SyncConsumptionLogRecord, SyncRepo,
        SyncTombstone, UpsertEntryInput,
    };

    #[tokio::test]
    async fn check_and_clear_any_tombstone_is_atomic_two_phase() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let mut conn = db.pool().acquire().await.unwrap();

        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Board,
            "key-stale",
            now,
            "001795460100000-0000-peer-a",
        )
        .await
        .unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Board,
            "key-blocking",
            now,
            "001795460500000-0000-peer-b",
        )
        .await
        .unwrap();

        // Incoming HLC beats `key-stale` but loses to `key-blocking` -> suppressed, AND
        // `key-stale` must NOT be prematurely cleared.
        let suppressed = SyncRepo::check_and_clear_any_tombstone_in_tx(
            &mut conn,
            ActivityEntityType::Board,
            &["key-stale", "", "key-stale", "key-blocking"],
            "001795460300000-0000-peer-c",
        )
        .await
        .unwrap();
        assert!(suppressed);

        let remaining: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'board'")
                .fetch_one(&mut *conn)
                .await
                .unwrap();
        assert_eq!(remaining, 2, "stale sibling tombstone must remain intact when suppressed");

        // Strictly newer HLC beats both -> returns false and clears both tombstones.
        let suppressed_newer = SyncRepo::check_and_clear_any_tombstone_in_tx(
            &mut conn,
            ActivityEntityType::Board,
            &["key-stale", "key-blocking"],
            "001795460900000-0000-peer-c",
        )
        .await
        .unwrap();
        assert!(!suppressed_newer);

        let after_clear: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'board'")
                .fetch_one(&mut *conn)
                .await
                .unwrap();
        assert_eq!(after_clear, 0);
    }

    #[tokio::test]
    async fn generator_conflict_trigger_bump_is_monotonic_with_future_local_updated_at() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let catalog = db.catalog();
        let col = catalog
            .create_manual_collection(
                "Skew Queue",
                Some("skew-queue"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .unwrap();
        let book_a = catalog
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Book A".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let book_b = catalog
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Book B".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        catalog.add_collection_entry(&col.id, &book_a.id, None).await.unwrap();
        catalog.add_collection_entry(&col.id, &book_b.id, None).await.unwrap();
        catalog
            .update_collection_generator(&col.id, Some(true), Some(&book_a.id), None)
            .await
            .unwrap();

        // Simulate a winning peer whose clock was 5 minutes ahead of server `now` (legal within
        // MAX_CLOCK_DRIFT_MS), stored with Z-formatted timestamp.
        let future_ts = UtcDateTime::now() + SignedDuration::from_mins(5);
        let winning_hlc = HlcTimestamp::from_datetime(future_ts, "fast-peer").encode();
        let z_future = future_ts.to_rfc3339_secs();
        sqlx::query(
            "UPDATE collection_generators SET updated_at = ?, hlc = ? WHERE collection_id = ?",
        )
        .bind(&z_future)
        .bind(&winning_hlc)
        .bind(&col.id)
        .execute(db.pool())
        .await
        .unwrap();

        let (seq0, updated0, hlc0): (i64, UtcDateTime, String) = sqlx::query_as(
            "SELECT sync_seq, updated_at, hlc FROM collection_generators WHERE collection_id = ?",
        )
        .bind(&col.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(hlc0, winning_hlc);

        // Two consecutive stale conflicts pointing at Book B must advance sync_seq via the trigger
        // each time while keeping winning_hlc untouched and strictly increasing updated_at.
        let stale_ts = UtcDateTime::now() - SignedDuration::from_mins(2);
        let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "stale-peer").encode();
        let mut prev_seq = seq0;
        let mut prev_updated = updated0;
        for _ in 0..2 {
            let (resp, _) = db
                .sync()
                .merge_peer_state(&PeerSyncRequest {
                    peer_id: "stale-peer".to_owned(),
                    since_seq: prev_seq,
                    collection_generators: vec![SyncCollectionGeneratorRecord {
                        collection_id: col.id.clone(),
                        enabled: true,
                        current_entry_id: Some(book_b.id.clone()),
                        drawn_at: Some(stale_ts),
                        updated_at: stale_ts,
                        hlc: stale_hlc.clone(),
                    }],
                    ..PeerSyncRequest::default()
                })
                .await
                .unwrap();

            let returned = resp
                .collection_generators
                .iter()
                .find(|g| g.collection_id == col.id)
                .expect("winning generator must be echoed on every stale conflict");
            assert_eq!(returned.current_entry_id.as_deref(), Some(book_a.id.as_str()));
            assert_eq!(returned.hlc, winning_hlc);

            let (seq_now, updated_now, hlc_now): (i64, UtcDateTime, String) = sqlx::query_as(
                "SELECT sync_seq, updated_at, hlc FROM collection_generators WHERE collection_id = ?",
            )
            .bind(&col.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
            assert!(seq_now > prev_seq, "trigger must advance sync_seq");
            assert!(
                updated_now > prev_updated,
                "updated_at must strictly increase without regressing"
            );
            assert_eq!(hlc_now, winning_hlc, "winning hlc must stay unchanged");
            prev_seq = seq_now;
            prev_updated = updated_now;
        }
    }

    async fn has_membership(db: &Db, col_id: &str, entry_id: &str) -> bool {
        sqlx::query_scalar::<_, i64>(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(col_id)
        .bind(entry_id)
        .fetch_optional(db.pool())
        .await
        .unwrap()
        .is_some()
    }

    async fn count_collection_entry_tombstones(db: &Db) -> i64 {
        sqlx::query_scalar(
            "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'collection_entry'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn stale_synced_consumed_log_preserves_newer_want_membership_and_emits_no_tombstone() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t_old = now - SignedDuration::from_mins(30);
        let t_mid = now - SignedDuration::from_mins(15);
        let t_new = now - SignedDuration::from_mins(5);
        let hlc_old = HlcTimestamp::from_datetime(t_old, "peer-a").encode();
        let hlc_mid = HlcTimestamp::from_datetime(t_mid, "peer-a").encode();
        let hlc_want = HlcTimestamp::from_datetime(t_new, "local-peer").encode();
        let hlc_newer = HlcTimestamp::from_datetime(now, "peer-b").encode();

        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             VALUES (?, ?, 1.0, ?, ?)",
        )
        .bind(WANT_TO_READ_COLLECTION_ID)
        .bind(&book.id)
        .bind(t_new)
        .bind(&hlc_want)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
             VALUES ('log-promote', ?, ?, 'started', NULL, ?, ?)",
        )
        .bind(&book.id)
        .bind(t_old)
        .bind(t_old)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();

        // 1. Both a brand-new stale `consumed` log AND a stale `started -> consumed` LWW promotion
        //    must keep the newer Want to Read membership intact and emit zero tombstones.
        let req_stale = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            consumption_log: vec![
                SyncConsumptionLogRecord {
                    id: "log-stale-new".to_owned(),
                    entry_id: book.id.clone(),
                    ts: t_old,
                    status: ConsumptionStatus::Consumed,
                    notes: None,
                    created_at: Some(t_old),
                    hlc: hlc_old,
                },
                SyncConsumptionLogRecord {
                    id: "log-promote".to_owned(),
                    entry_id: book.id.clone(),
                    ts: t_mid,
                    status: ConsumptionStatus::Consumed,
                    notes: Some("finished earlier".to_owned()),
                    created_at: Some(t_old),
                    hlc: hlc_mid,
                },
            ],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req_stale).await.unwrap();
        assert!(has_membership(&db, WANT_TO_READ_COLLECTION_ID, &book.id).await);
        assert_eq!(count_collection_entry_tombstones(&db).await, 0);

        // 2. A strictly newer synced `consumed` log silently prunes the older Want membership.
        let req_newer = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            consumption_log: vec![SyncConsumptionLogRecord {
                id: "log-newer-consumed".to_owned(),
                entry_id: book.id.clone(),
                ts: now,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(now),
                hlc: hlc_newer,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req_newer).await.unwrap();
        assert!(!has_membership(&db, WANT_TO_READ_COLLECTION_ID, &book.id).await);
        assert_eq!(count_collection_entry_tombstones(&db).await, 0);
    }

    #[tokio::test]
    async fn sync_in_item_tombstone_preserves_newer_memberships_and_avoids_server_now_inflation() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(40);
        let t2 = now - SignedDuration::from_mins(20);
        let t3 = now - SignedDuration::from_mins(5);
        let hlc_old = HlcTimestamp::from_datetime(t1, "peer-a").encode();
        let hlc_tomb = HlcTimestamp::from_datetime(t2, "peer-b").encode();
        let hlc_newer = HlcTimestamp::from_datetime(t3, "peer-a").encode();
        let item_url = "https://example.com/item-tomb-hlc-check";
        let item_id = roche_core::identity::deterministic_item_id(None, item_url);

        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'article', 'Preserved History Article', ?, ?, ?, ?)",
        )
        .bind(&item_id)
        .bind(item_url)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state
             (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, 'unread', NULL, 0.0, ?, ?, ?)",
        )
        .bind(&item_id)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
             VALUES ('log-hist-guard', ?, ?, 'started', NULL, ?, ?)",
        )
        .bind(&item_id)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             VALUES (?, ?, 1.0, ?, ?), (?, ?, 1.0, ?, ?)",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(&item_id)
        .bind(t3)
        .bind(&hlc_newer)
        .bind(WANT_TO_READ_COLLECTION_ID)
        .bind(&item_id)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();

        let req = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, item_url),
                deleted_at: t2,
                hlc: hlc_tomb.clone(),
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req).await.unwrap();

        let (inbox_state, state_hlc): (InboxState, String) =
            sqlx::query_as("SELECT inbox_state, hlc FROM entry_state WHERE entry_id = ?")
                .bind(&item_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(inbox_state, InboxState::None);
        assert_eq!(state_hlc, hlc_tomb);
        assert!(has_membership(&db, UP_NEXT_COLLECTION_ID, &item_id).await);
        assert!(!has_membership(&db, WANT_TO_READ_COLLECTION_ID, &item_id).await);
        assert_eq!(count_collection_entry_tombstones(&db).await, 0);
    }

    #[tokio::test]
    async fn sync_in_item_tombstone_matches_non_canonical_url_via_entry_identifiers() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(20);
        let t2 = now - SignedDuration::from_mins(5);
        let hlc_old = HlcTimestamp::from_datetime(t1, "peer-a").encode();
        let hlc_tomb = HlcTimestamp::from_datetime(t2, "peer-b").encode();
        let raw_url = "HTTPS://Example.COM:443/non-canon-story?utm_source=rss";
        let canon_url = canonicalize_sync_url(raw_url);
        let custom_id = "custom-non-det-item-id";

        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'article', 'Non-Canonical URL Story', ?, ?, ?, ?)",
        )
        .bind(custom_id)
        .bind(raw_url)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state
             (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, 'unread', NULL, 0.0, ?, ?, ?)",
        )
        .bind(custom_id)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_old)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query("INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('url', ?, ?)")
            .bind(&canon_url)
            .bind(custom_id)
            .execute(db.pool())
            .await
            .unwrap();

        let req = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, &canon_url),
                deleted_at: t2,
                hlc: hlc_tomb,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req).await.unwrap();

        let remaining: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ?")
            .bind(custom_id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
        assert!(
            remaining.is_none(),
            "item tombstone must match non-canonical stored URL via entry_identifiers"
        );
    }

    async fn seed_inbox_item(
        db: &Db,
        id: &str,
        url: &str,
        entry_hlc: &str,
        state_hlc: &str,
        progress: f64,
        ts: UtcDateTime,
    ) {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'article', 'Seeded Item', ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(url)
        .bind(ts)
        .bind(ts)
        .bind(entry_hlc)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state
             (entry_id, inbox_state, read_at, progress, interaction_updated_at, updated_at, hlc)
             VALUES (?, 'unread', NULL, ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(progress)
        .bind(ts)
        .bind(ts)
        .bind(state_hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }

    async fn seed_test_feed(db: &Db, feed_id: &str, feed_url: &str, hlc: &str, ts: UtcDateTime) {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'publication', 'Tomb Feed', ?, ?, ?)",
        )
        .bind(feed_id)
        .bind(ts)
        .bind(ts)
        .bind(hlc)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES (?, NULL, 'feed')",
        )
        .bind(feed_id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO feed_sources
             (collection_id, feed_url, source_type, feed_title, poll_interval, is_active, hlc)
             VALUES (?, ?, 'rss', 'Tomb Feed', 30, 1, ?)",
        )
        .bind(feed_id)
        .bind(feed_url)
        .bind(hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn feed_tombstone_preserves_children_with_newer_entry_state_hlc() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(40);
        let t2 = now - SignedDuration::from_mins(20);
        let t3 = now - SignedDuration::from_mins(5);
        let hlc_t1 = HlcTimestamp::from_datetime(t1, "peer-a").encode();
        let hlc_t2 = HlcTimestamp::from_datetime(t2, "peer-b").encode();
        let hlc_t3 = HlcTimestamp::from_datetime(t3, "peer-a").encode();

        let feed_url = "https://example.com/tomb-feed.xml";
        let feed_id = deterministic_feed_id(feed_url);
        seed_test_feed(&db, &feed_id, feed_url, &hlc_t1, t1).await;

        let child_no_hist = deterministic_item_id(Some(feed_url), "https://example.com/no-hist");
        let child_with_hist = deterministic_item_id(Some(feed_url), "https://example.com/hist");
        seed_inbox_item(
            &db,
            &child_no_hist,
            "https://example.com/no-hist",
            &hlc_t1,
            &hlc_t3,
            0.2,
            t1,
        )
        .await;
        seed_inbox_item(
            &db,
            &child_with_hist,
            "https://example.com/hist",
            &hlc_t1,
            &hlc_t3,
            0.7,
            t1,
        )
        .await;
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             VALUES (?, ?, 1.0, ?, ?), (?, ?, 2.0, ?, ?)",
        )
        .bind(&feed_id)
        .bind(&child_no_hist)
        .bind(t1)
        .bind(&hlc_t1)
        .bind(&feed_id)
        .bind(&child_with_hist)
        .bind(t1)
        .bind(&hlc_t1)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
             VALUES ('log-feed-child-hist', ?, ?, 'started', NULL, ?, ?)",
        )
        .bind(&child_with_hist)
        .bind(t1)
        .bind(t1)
        .bind(&hlc_t1)
        .execute(db.pool())
        .await
        .unwrap();

        let req = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Feed,
                natural_key: feed_natural_key(feed_url),
                deleted_at: t2,
                hlc: hlc_t2,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req).await.unwrap();

        for child_id in [&child_no_hist, &child_with_hist] {
            let (st, shlc): (InboxState, String) =
                sqlx::query_as("SELECT inbox_state, hlc FROM entry_state WHERE entry_id = ?")
                    .bind(child_id)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            assert_eq!(st, InboxState::Unread, "newer child state must survive feed tombstone");
            assert_eq!(shlc, hlc_t3, "newer child state HLC must not regress to feed tombstone");
        }
    }

    #[tokio::test]
    async fn item_tombstone_preserves_non_history_item_with_newer_up_next_and_content() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(40);
        let t2 = now - SignedDuration::from_mins(20);
        let t3 = now - SignedDuration::from_mins(5);
        let hlc_t1 = HlcTimestamp::from_datetime(t1, "peer-a").encode();
        let hlc_t2 = HlcTimestamp::from_datetime(t2, "peer-b").encode();
        let hlc_t3 = HlcTimestamp::from_datetime(t3, "peer-a").encode();

        let ep_url = "https://example.com/podcast-ep-queued";
        let ep_id = deterministic_item_id(None, ep_url);
        seed_inbox_item(&db, &ep_id, ep_url, &hlc_t1, &hlc_t1, 0.4, t1).await;
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Show notes</p>', 'audio')",
        )
        .bind(&ep_id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             VALUES (?, ?, 1.0, ?, ?)",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(&ep_id)
        .bind(t3)
        .bind(&hlc_t3)
        .execute(db.pool())
        .await
        .unwrap();

        let req = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, ep_url),
                deleted_at: t2,
                hlc: hlc_t2.clone(),
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req).await.unwrap();

        let (inbox_state, progress, interaction_at, state_hlc): (
            InboxState,
            f64,
            Option<UtcDateTime>,
            String,
        ) = sqlx::query_as(
            "SELECT inbox_state, progress, interaction_updated_at, hlc
             FROM entry_state WHERE entry_id = ?",
        )
        .bind(&ep_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(inbox_state, InboxState::None);
        assert!((progress - 0.4).abs() < 1e-9);
        assert_eq!(
            interaction_at,
            Some(t2),
            "interaction_updated_at must use tombstone deleted_at"
        );
        assert_eq!(state_hlc, hlc_t2);
        assert!(has_membership(&db, UP_NEXT_COLLECTION_ID, &ep_id).await);
        let html: Option<String> =
            sqlx::query_scalar("SELECT content_html FROM entry_content WHERE entry_id = ?")
                .bind(&ep_id)
                .fetch_optional(db.pool())
                .await
                .unwrap()
                .flatten();
        assert_eq!(html.as_deref(), Some("<p>Show notes</p>"));
        assert_eq!(count_collection_entry_tombstones(&db).await, 0);
    }

    #[tokio::test]
    async fn item_tombstone_preserves_item_edited_after_tombstone_hlc() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(40);
        let t2 = now - SignedDuration::from_mins(20);
        let t3 = now - SignedDuration::from_mins(5);
        let hlc_t1 = HlcTimestamp::from_datetime(t1, "peer-a").encode();
        let hlc_t2 = HlcTimestamp::from_datetime(t2, "peer-b").encode();
        let hlc_t3 = HlcTimestamp::from_datetime(t3, "peer-a").encode();

        let item_url = "https://example.com/edited-after-tomb";
        let item_id = deterministic_item_id(None, item_url);
        seed_inbox_item(&db, &item_id, item_url, &hlc_t3, &hlc_t1, 0.3, t1).await;

        let req = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, item_url),
                deleted_at: t2,
                hlc: hlc_t2,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req).await.unwrap();

        let (inbox_state, state_hlc): (InboxState, String) =
            sqlx::query_as("SELECT inbox_state, hlc FROM entry_state WHERE entry_id = ?")
                .bind(&item_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(inbox_state, InboxState::Unread);
        assert_eq!(state_hlc, hlc_t1);
        let item_tombs: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'item'")
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(
            item_tombs, 0,
            "stale item tombstone must not be recorded over newer entries.hlc"
        );
    }

    #[test]
    fn single_max_hlc_witness_clamps_drift_and_skips_invalid() {
        use roche_core::hlc::{HlcClock, MAX_CLOCK_DRIFT_MS};

        use super::find_max_request_hlc;
        use crate::db::SyncCollectionEntryRecord;

        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        let max_allowed_wall = now_ms + MAX_CLOCK_DRIFT_MS;

        // 1. Drift-clamping parity: a far-future HLC (`counter=99`) clamps to
        //    `(max_allowed_wall, 0)`, so a boundary HLC at `(max_allowed_wall, 50)` MUST win.
        let boundary_hlc = HlcTimestamp::new(max_allowed_wall, 50, "peer-boundary").encode();
        let far_future_hlc =
            HlcTimestamp::new(max_allowed_wall + 600_000, 99, "peer-future").encode();
        let older_hlc = HlcTimestamp::new(now_ms + 10_000, 12, "peer-old").encode();

        let req_drift = PeerSyncRequest {
            peer_id: "peer-drift".to_owned(),
            client_hlc: Some("not-a-valid-hlc".to_owned()),
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: "c1".to_owned(),
                entry_id: "e1".to_owned(),
                position: None,
                added_at: now,
                hlc: far_future_hlc,
            }],
            consumption_log: vec![SyncConsumptionLogRecord {
                id: "l1".to_owned(),
                entry_id: "e1".to_owned(),
                ts: now,
                status: ConsumptionStatus::Started,
                notes: None,
                created_at: Some(now),
                hlc: boundary_hlc.clone(),
            }],
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Entry,
                natural_key: "e2".to_owned(),
                deleted_at: now,
                hlc: older_hlc,
            }],
            ..PeerSyncRequest::default()
        };
        let selected = find_max_request_hlc(&req_drift, &[], &[], now_ms);
        assert_eq!(selected, Some(boundary_hlc.as_str()));

        // Verify HlcClock advancement matches witnessing the drift-clamped maximum.
        let mut clock_single = HlcClock::new("server", None);
        let advanced = clock_single.witness_str(selected.unwrap(), now_ms);
        assert_eq!(advanced.wall_ms, max_allowed_wall);
        assert_eq!(advanced.counter, 51);

        // 2. Invalid-only HLCs are skipped cleanly (returns None).
        let req_invalid = PeerSyncRequest {
            peer_id: "peer-bad".to_owned(),
            client_hlc: Some("001750000000000-ZZZZ-badhex".to_owned()),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Entry,
                natural_key: "e3".to_owned(),
                deleted_at: now,
                hlc: "garbage".to_owned(),
            }],
            ..PeerSyncRequest::default()
        };
        assert_eq!(find_max_request_hlc(&req_invalid, &[], &[], now_ms), None);
    }

    #[tokio::test]
    async fn single_max_hlc_witness_prevents_counter_runaway_on_70k_identical_timestamps() {
        use super::{super::models::SyncBoardItemStateRecord, find_max_request_hlc};
        use crate::db::SyncCollectionEntryRecord;

        let now = UtcDateTime::now();
        let now_ms = now.timestamp_millis();
        // 70,000 identical future-within-drift timestamps must advance counter by 1 (not
        // overflow u16::MAX = 65,535 and push wall_ms forward).
        let repeated_wall = now_ms + 60_000;
        let repeated_hlc = HlcTimestamp::new(repeated_wall, 0, "peer-bulk").encode();
        let req_bulk = PeerSyncRequest {
            peer_id: "peer-bulk".to_owned(),
            client_hlc: Some(repeated_hlc.clone()),
            collection_entries: (0..25_000)
                .map(|i| SyncCollectionEntryRecord {
                    collection_id: "missing-col".to_owned(),
                    entry_id: format!("missing-{i}"),
                    position: None,
                    added_at: now,
                    hlc: repeated_hlc.clone(),
                })
                .collect(),
            consumption_log: (0..25_000)
                .map(|i| SyncConsumptionLogRecord {
                    id: format!("log-{i}"),
                    entry_id: format!("missing-{i}"),
                    ts: now,
                    status: ConsumptionStatus::Started,
                    notes: None,
                    created_at: Some(now),
                    hlc: repeated_hlc.clone(),
                })
                .collect(),
            board_item_states: (0..20_000)
                .map(|i| SyncBoardItemStateRecord {
                    board_id: "missing-board".to_owned(),
                    external_id: format!("ext-{i}"),
                    seen_at: None,
                    dismissed_at: None,
                    last_seen_in_snapshot_at: now,
                    updated_at: now,
                    hlc: repeated_hlc.clone(),
                })
                .collect(),
            ..PeerSyncRequest::default()
        };
        let bulk_selected = find_max_request_hlc(&req_bulk, &[], &[], now_ms).unwrap();
        assert_eq!(bulk_selected, repeated_hlc);

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let mut tx = db.begin_write().await.unwrap();
        tx.witness_hlc(bulk_selected, now_ms).await.unwrap();
        let server_hlc = tx.next_hlc_at(now_ms).await.unwrap();
        tx.commit().await.unwrap();
        let parsed_server = HlcTimestamp::parse(&server_hlc).unwrap();
        assert_eq!(
            parsed_server.wall_ms, repeated_wall,
            "wall_ms must not drift from u16 counter overflow"
        );
        assert_eq!(
            parsed_server.counter, 2,
            "single witness (counter=1) + next_hlc_at (counter=2), zero runaway"
        );
    }

    #[tokio::test]
    async fn item_tombstone_index_scoped_preload_matches_exact_and_nul_delimited_suffixes() {
        use super::ItemTombstoneIndex;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let tomb_hlc = HlcTimestamp::from_datetime(now, "peer-tomb").encode();
        let mut conn = db.pool().acquire().await.unwrap();
        let exact_url = roche_core::identity::canonicalize_sync_url("https://site.example/a");
        let suffix_url =
            roche_core::identity::canonicalize_sync_url("https://site.example/café-post");
        let exact_key = item_natural_key(Some("https://feed.example/rss"), &exact_url);
        let manual_suffix_key = item_natural_key(None, &suffix_url);
        let feed_suffix_key = item_natural_key(Some("https://feed2.example/rss"), &suffix_url);
        let raw_utf8_suffix = "https://site.example/raw-café";
        let raw_utf8_key = format!("https://feed3.example/rss\0{raw_utf8_suffix}");
        let unrelated_key =
            item_natural_key(Some("https://other.example/rss"), "https://other.example/ignored");
        for key in [&exact_key, &manual_suffix_key, &feed_suffix_key, &raw_utf8_key, &unrelated_key]
        {
            SyncRepo::record_tombstone_with_hlc(
                &mut conn,
                ActivityEntityType::Item,
                key,
                now,
                &tomb_hlc,
            )
            .await
            .unwrap();
        }
        let mut tomb_idx = ItemTombstoneIndex::default();
        tomb_idx
            .preload_for_batch(
                &mut conn,
                std::slice::from_ref(&exact_key),
                &[suffix_url.clone(), raw_utf8_suffix.to_owned()],
            )
            .await
            .unwrap();
        assert!(!tomb_idx.is_fully_loaded());
        assert_eq!(
            tomb_idx.matching_for_item(
                Some("https://feed.example/rss"),
                &exact_key,
                &item_natural_key(None, &exact_url),
                &exact_url,
            ),
            vec![(exact_key.as_str(), tomb_hlc.as_str())]
        );
        let suffix_matches =
            tomb_idx.matching_for_item(None, &manual_suffix_key, &manual_suffix_key, &suffix_url);
        assert_eq!(suffix_matches.len(), 2);
        assert!(suffix_matches.iter().any(|(k, _)| *k == manual_suffix_key));
        assert!(suffix_matches.iter().any(|(k, _)| *k == feed_suffix_key));
        let utf8_matches =
            tomb_idx.matching_for_item(None, &raw_utf8_key, &raw_utf8_key, raw_utf8_suffix);
        assert_eq!(utf8_matches, vec![(raw_utf8_key.as_str(), tomb_hlc.as_str())]);
    }
}
