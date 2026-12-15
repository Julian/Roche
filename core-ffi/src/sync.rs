// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::{cmp::Ordering, collections::HashMap};

use chrono::{DateTime, Utc};
use roche_core::{
    crdt::{
        BoardItemStateSnapshot, CollectionEntryMergeSnapshot, EditMergeAuthority,
        EntryBibliographicSnapshot, EntryStateSnapshot, FeedTitleMergeInput,
        GeneratorMergeSnapshot, MAX_SYNC_BOARD_SNAPSHOT_ITEMS, MAX_SYNC_BOARDS,
        MAX_SYNC_GENERATORS, MAX_SYNC_INLINE_HTML_BYTES, PollTelemetrySnapshot,
        canonicalize_comparison_ordering, compute_merged_entry_title, extract_entry_edited_hlc,
        is_editable_ident_scheme, is_entry_user_edited, is_pure_inbox_record,
        is_reserved_sync_ident_scheme, merge_entry_metadata_json,
        merge_entry_state_for_duplicate_fold, normalize_incoming_entry_state, pick_richer_text,
        resolve_edit_merge_authority, resolve_incoming_consumption_log_id,
        resolve_merged_board_item_state, resolve_merged_collection_entry,
        resolve_merged_entry_fields, resolve_merged_entry_state, resolve_merged_feed_source_title,
        resolve_merged_poll_telemetry, resolve_winning_generator_state,
        rewrite_ordering_after_merge, should_incoming_win_hlc, stamp_entry_edited_hlc,
        tombstone_beats_record,
    },
    domain::{EntryKind, InboxState},
    hlc::{
        HlcClock, HlcTimestamp, clamp_incoming_timestamp, clamp_incoming_upper_timestamp,
        compare_hlc, max_hlc, resolve_or_synthesize_hlc_ms, sanitize_hlc_node_id,
    },
    hrw::{
        DEFAULT_ONLINE_PEER_WEIGHT, FeedPollState, NetworkTier, PeerNode,
        compute_throughput_weight, effective_peer_weight, feed_phase_offset_secs,
        is_feed_due_or_rescue_for_peer, next_scheduled_poll_epoch_secs,
        normalize_consecutive_failures, select_feed_poller, should_peer_poll_feed,
        target_poll_interval_secs, update_throughput_ewma,
    },
    identity::canonicalize_and_digest_memberships as core_canonicalize_and_digest_memberships,
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url},
};

use crate::identity::FfiMembershipPair;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiHlcTimestamp {
    pub wall_ms: i64,
    pub counter: u16,
    pub node_id: String,
}

impl From<HlcTimestamp> for FfiHlcTimestamp {
    fn from(ts: HlcTimestamp) -> Self {
        Self { wall_ms: ts.wall_ms, counter: ts.counter, node_id: ts.node_id }
    }
}

impl From<FfiHlcTimestamp> for HlcTimestamp {
    fn from(ts: FfiHlcTimestamp) -> Self {
        Self::new(ts.wall_ms, ts.counter, ts.node_id)
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiPeerNode {
    pub peer_id: String,
    pub device_name: String,
    pub network_tier: String,
    pub weight: f64,
    pub last_seen_epoch_secs: Option<i64>,
}

impl FfiPeerNode {
    fn into_peer_node(self, now: DateTime<Utc>) -> PeerNode {
        PeerNode {
            peer_id: self.peer_id,
            device_name: self.device_name,
            network_tier: NetworkTier::parse_flexible(&self.network_tier),
            weight: self.weight,
            last_seen_at: self.last_seen_epoch_secs.map_or(now, epoch_secs_to_utc),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiPollableSource {
    pub url: String,
    pub poll_interval_mins: i32,
    pub is_active: bool,
    pub last_polled_epoch_secs: Option<i64>,
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    pub last_error_by: Option<String>,
    pub consecutive_failures: i32,
}

impl FfiPollableSource {
    fn into_feed_poll_state(self) -> FeedPollState {
        FeedPollState {
            url: self.url,
            poll_interval: i64::from(self.poll_interval_mins),
            is_active: self.is_active,
            last_polled: self.last_polled_epoch_secs.map(epoch_secs_to_utc),
            last_polled_by: self.last_polled_by,
            last_error: self.last_error,
            last_error_by: self.last_error_by,
            consecutive_failures: i64::from(self.consecutive_failures),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiBoardItemStateSnapshot {
    pub seen_at: Option<String>,
    pub dismissed_at: Option<String>,
    pub last_seen_in_snapshot_at: String,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiEntryStateSnapshot {
    pub inbox_state: String,
    pub read_at: Option<String>,
    pub progress: f64,
    pub interaction_updated_at: Option<String>,
    pub hlc: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiEditMergeAuthority {
    IncomingEdit,
    ExistingEdit,
    Unedited,
}

impl From<EditMergeAuthority> for FfiEditMergeAuthority {
    fn from(authority: EditMergeAuthority) -> Self {
        match authority {
            EditMergeAuthority::IncomingEdit => Self::IncomingEdit,
            EditMergeAuthority::ExistingEdit => Self::ExistingEdit,
            EditMergeAuthority::Unedited => Self::Unedited,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiEntryBibliographicSnapshot {
    pub kind: String,
    pub title: String,
    pub creators: Vec<String>,
    pub url: Option<String>,
    pub published_at: Option<String>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    pub edited_hlc: Option<String>,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiMergedEntryFields {
    pub authority: FfiEditMergeAuthority,
    pub kind: String,
    pub title: String,
    pub creators: Vec<String>,
    pub url: Option<String>,
    pub published_at: Option<String>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
    pub edited_hlc: Option<String>,
    pub hlc: String,
    pub metadata_incoming_wins: bool,
    pub content_incoming_wins: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiPollTelemetrySnapshot {
    pub last_polled_at: Option<String>,
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    pub last_error_by: Option<String>,
    pub consecutive_failures: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFeedTitleMergeInput {
    pub existing_feed_title: Option<String>,
    pub existing_entry_title: Option<String>,
    pub existing_feed_url: String,
    pub incoming_feed_title: Option<String>,
    pub incoming_entry_title: Option<String>,
    pub incoming_feed_url: String,
    pub target_feed_url: String,
    pub config_wins: bool,
    pub url_changed: bool,
    pub deferred_url_collision: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFeedTitleMergeOutcome {
    pub feed_title: Option<String>,
    pub title: String,
    pub needs_heal_hlc_bump: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiResolvedConsumptionLogId {
    pub log_id: String,
    pub auto_log_id: String,
    pub is_auto_log: bool,
    pub tombstone_keys: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiGeneratorMergeSnapshot {
    pub enabled: bool,
    pub current_entry_id: Option<String>,
    pub drawn_at: Option<String>,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiGeneratorMergeOutcome {
    pub state: FfiGeneratorMergeSnapshot,
    pub incoming_won: bool,
    pub local_won_conflict: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiCollectionEntryMergeSnapshot {
    pub position: Option<f64>,
    pub added_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiCollectionEntryMergeOutcome {
    pub state: FfiCollectionEntryMergeSnapshot,
    pub changed: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiSyncProtocolLimits {
    pub max_generators: u32,
    pub max_boards: u32,
    pub max_board_snapshot_items: u32,
    pub max_inline_html_bytes: u32,
    pub max_url_len: u32,
}

fn epoch_secs_to_utc(secs: i64) -> DateTime<Utc> {
    let fallback = if secs < 0 { DateTime::<Utc>::MIN_UTC } else { DateTime::<Utc>::MAX_UTC };
    DateTime::from_timestamp(secs, 0).unwrap_or(fallback)
}

fn epoch_millis_to_utc(ms: i64) -> DateTime<Utc> {
    let fallback = if ms < 0 { DateTime::<Utc>::MIN_UTC } else { DateTime::<Utc>::MAX_UTC };
    DateTime::from_timestamp_millis(ms).unwrap_or(fallback)
}

fn parse_rfc3339_utc(raw: &str) -> Option<DateTime<Utc>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    DateTime::parse_from_rfc3339(trimmed).ok().map(|dt| dt.with_timezone(&Utc))
}

fn parse_rfc3339_utc_opt(raw: Option<&str>) -> Option<DateTime<Utc>> {
    raw.and_then(parse_rfc3339_utc)
}

fn clamp_timestamp_iso(raw_iso: &str, now_ms: i64) -> Option<String> {
    let clean = raw_iso.trim();
    if clean.is_empty() {
        return None;
    }
    let Ok(parsed) = DateTime::parse_from_rfc3339(clean) else {
        return Some(clean.to_owned());
    };
    let parsed_utc = parsed.with_timezone(&Utc);
    let now = epoch_millis_to_utc(now_ms);
    let clamped = clamp_incoming_timestamp(parsed_utc, now);
    if clamped == parsed_utc {
        Some(clean.to_owned())
    } else {
        Some(clamped.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
    }
}

fn format_preserving_iso(
    chosen: DateTime<Utc>,
    candidates: &[(Option<DateTime<Utc>>, Option<&str>)],
) -> String {
    for &(parsed, raw) in candidates {
        if parsed == Some(chosen)
            && let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty())
        {
            return trimmed.to_owned();
        }
    }
    chosen.to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}

fn merge_max_iso_opt(
    ex_parsed: Option<DateTime<Utc>>,
    ex_raw: Option<&str>,
    inc_parsed: Option<DateTime<Utc>>,
    inc_raw: Option<&str>,
    merged_core: Option<DateTime<Utc>>,
    now_ms: i64,
) -> Option<String> {
    let ex_clean = ex_raw.map(str::trim).filter(|s| !s.is_empty());
    let inc_clamped = inc_raw.and_then(|s| clamp_timestamp_iso(s, now_ms));
    match (ex_parsed, inc_parsed) {
        (Some(_), Some(_)) => merged_core
            .map(|dt| format_preserving_iso(dt, &[(ex_parsed, ex_raw), (inc_parsed, inc_raw)])),
        (Some(_), None) => ex_clean.map(str::to_owned),
        (None, Some(_)) => inc_clamped,
        (None, None) => match (ex_clean, inc_clamped) {
            (Some(a), Some(b)) => Some(if a >= b.as_str() { a.to_owned() } else { b }),
            (Some(a), None) => Some(a.to_owned()),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        },
    }
}

const fn ordering_to_i32(ord: Ordering) -> i32 {
    match ord {
        Ordering::Less => -1,
        Ordering::Equal => 0,
        Ordering::Greater => 1,
    }
}

// --- HLC Clock & Timestamps ---

#[uniffi::export]
#[must_use]
pub fn hlc_sanitize_node_id(raw: String) -> String {
    sanitize_hlc_node_id(&raw)
}

#[uniffi::export]
#[must_use]
pub fn hlc_create(wall_ms: i64, counter: i32, raw_node_id: String) -> FfiHlcTimestamp {
    let clamped_counter = u16::try_from(counter.clamp(0, i32::from(u16::MAX))).unwrap_or(0);
    HlcTimestamp::new(wall_ms, clamped_counter, raw_node_id).into()
}

#[uniffi::export]
#[must_use]
pub fn hlc_parse(raw: Option<String>) -> Option<FfiHlcTimestamp> {
    raw.as_deref().and_then(HlcTimestamp::parse).map(FfiHlcTimestamp::from)
}

#[uniffi::export]
#[must_use]
pub fn hlc_encode(ts: FfiHlcTimestamp) -> String {
    HlcTimestamp { wall_ms: ts.wall_ms, counter: ts.counter, node_id: ts.node_id }.encode()
}

#[uniffi::export]
#[must_use]
pub fn hlc_compare_timestamps(a: FfiHlcTimestamp, b: FfiHlcTimestamp) -> i32 {
    let ca = HlcTimestamp { wall_ms: a.wall_ms, counter: a.counter, node_id: a.node_id };
    let cb = HlcTimestamp { wall_ms: b.wall_ms, counter: b.counter, node_id: b.node_id };
    ordering_to_i32(ca.cmp(&cb))
}

#[uniffi::export]
#[must_use]
pub fn hlc_compare(a: Option<String>, b: Option<String>) -> i32 {
    ordering_to_i32(compare_hlc(a.as_deref().unwrap_or(""), b.as_deref().unwrap_or("")))
}

#[uniffi::export]
#[must_use]
pub fn hlc_max(a: Option<String>, b: Option<String>) -> String {
    let sa = a.as_deref().unwrap_or("");
    let sb = b.as_deref().unwrap_or("");
    max_hlc(sa, sb).to_owned()
}

#[uniffi::export]
#[must_use]
pub fn hlc_tick(last: Option<FfiHlcTimestamp>, node_id: String, now_ms: i64) -> FfiHlcTimestamp {
    let mut clock = HlcClock::from_parts(node_id, last.map(HlcTimestamp::from));
    clock.tick(now_ms).into()
}

#[uniffi::export]
#[must_use]
pub fn hlc_witness(
    last: Option<FfiHlcTimestamp>,
    node_id: String,
    remote: FfiHlcTimestamp,
    now_ms: i64,
) -> FfiHlcTimestamp {
    let mut clock = HlcClock::from_parts(node_id, last.map(HlcTimestamp::from));
    let remote_ts = HlcTimestamp::from(remote);
    clock.witness(&remote_ts, now_ms).into()
}

#[uniffi::export]
#[must_use]
pub fn hlc_witness_str(
    last: Option<FfiHlcTimestamp>,
    node_id: String,
    remote_raw: Option<String>,
    now_ms: i64,
) -> FfiHlcTimestamp {
    let mut clock = HlcClock::from_parts(node_id, last.map(HlcTimestamp::from));
    clock.witness_str(remote_raw.as_deref().unwrap_or(""), now_ms).into()
}

#[uniffi::export]
#[must_use]
pub fn hlc_resolve_or_synthesize(
    raw_hlc: Option<String>,
    fallback_ms: Option<i64>,
    now_ms: i64,
    peer_id: String,
) -> String {
    resolve_or_synthesize_hlc_ms(raw_hlc.as_deref().unwrap_or(""), fallback_ms, now_ms, &peer_id)
}

#[uniffi::export]
#[must_use]
pub fn hlc_clamp_incoming_timestamp_iso(raw_iso: Option<String>, now_ms: i64) -> Option<String> {
    raw_iso.and_then(|iso| clamp_timestamp_iso(&iso, now_ms))
}

fn clamp_upper_timestamp_iso(raw_iso: &str, now_ms: i64) -> Option<String> {
    let clean = raw_iso.trim();
    if clean.is_empty() {
        return None;
    }
    let Ok(parsed) = DateTime::parse_from_rfc3339(clean) else {
        return Some(clean.to_owned());
    };
    let parsed_utc = parsed.with_timezone(&Utc);
    let now = epoch_millis_to_utc(now_ms);
    let clamped = clamp_incoming_upper_timestamp(parsed_utc, now);
    if clamped == parsed_utc {
        Some(clean.to_owned())
    } else {
        Some(clamped.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
    }
}

#[uniffi::export]
#[must_use]
pub fn hlc_clamp_incoming_upper_timestamp_iso(
    raw_iso: Option<String>,
    now_ms: i64,
) -> Option<String> {
    raw_iso.and_then(|iso| clamp_upper_timestamp_iso(&iso, now_ms))
}

// --- HRW Peer Consensus & Cooperative Polling ---

#[uniffi::export]
#[must_use]
pub fn hrw_normalize_consecutive_failures(
    last_error: Option<String>,
    consecutive_failures: i32,
) -> i32 {
    let norm =
        normalize_consecutive_failures(last_error.as_deref(), i64::from(consecutive_failures));
    i32::try_from(norm).unwrap_or(0)
}

#[uniffi::export]
#[must_use]
pub fn hrw_feed_phase_offset_secs(feed_url: String, poll_interval_mins: i32) -> i64 {
    feed_phase_offset_secs(&feed_url, i64::from(poll_interval_mins))
}

#[uniffi::export]
#[must_use]
pub fn hrw_target_poll_interval_secs(poll_interval_mins: i32, consecutive_failures: i32) -> i64 {
    target_poll_interval_secs(i64::from(poll_interval_mins), i64::from(consecutive_failures))
}

#[uniffi::export]
#[must_use]
pub fn hrw_next_scheduled_poll_epoch_secs(
    feed_url: String,
    poll_interval_mins: i32,
    last_polled_epoch_secs: i64,
    consecutive_failures: i32,
) -> i64 {
    next_scheduled_poll_epoch_secs(
        &feed_url,
        i64::from(poll_interval_mins),
        last_polled_epoch_secs,
        i64::from(consecutive_failures),
    )
}

#[uniffi::export]
#[must_use]
pub fn hrw_compute_throughput_weight(
    feeds_completed: i32,
    items_processed: i32,
    elapsed_secs: f64,
) -> f64 {
    if feeds_completed <= 0 {
        return DEFAULT_ONLINE_PEER_WEIGHT;
    }
    let feeds = usize::try_from(feeds_completed).unwrap_or(0);
    let items = usize::try_from(items_processed.max(0)).unwrap_or(0);
    compute_throughput_weight(feeds, items, elapsed_secs)
}

#[uniffi::export]
#[must_use]
pub fn hrw_update_throughput_ewma(current_weight: f64, sample_weight: f64) -> f64 {
    update_throughput_ewma(current_weight, sample_weight)
}

#[uniffi::export]
#[must_use]
pub fn hrw_effective_peer_weight(
    peer: FfiPeerNode,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
) -> f64 {
    let node = peer.into_peer_node(DateTime::<Utc>::UNIX_EPOCH);
    effective_peer_weight(
        &node,
        last_polled_by.as_deref(),
        last_error.as_deref(),
        last_error_by.as_deref(),
    )
}

#[uniffi::export]
#[must_use]
#[allow(clippy::too_many_arguments)]
pub fn hrw_select_feed_poller(
    active_peers: Vec<FfiPeerNode>,
    feed_url: String,
    poll_interval_mins: i32,
    now_epoch_secs: i64,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    local_boost_peer_id: Option<String>,
    local_boost_factor: f64,
) -> Option<String> {
    let now = epoch_secs_to_utc(now_epoch_secs);
    let nodes: Vec<PeerNode> = active_peers.into_iter().map(|p| p.into_peer_node(now)).collect();
    let boost = local_boost_peer_id.as_deref().map(|id| (id, local_boost_factor));
    select_feed_poller(
        &nodes,
        &feed_url,
        i64::from(poll_interval_mins),
        now,
        last_polled_by.as_deref(),
        last_error.as_deref(),
        last_error_by.as_deref(),
        boost,
    )
    .map(str::to_owned)
}

#[uniffi::export]
#[must_use]
pub fn hrw_should_peer_poll(
    local_peer_id: String,
    active_peers: Vec<FfiPeerNode>,
    source: FfiPollableSource,
    now_epoch_secs: i64,
    force_local_for_non_public: bool,
) -> bool {
    let now = epoch_secs_to_utc(now_epoch_secs);
    let state = source.into_feed_poll_state();
    if force_local_for_non_public && parse_public_url(&state.url).is_err() {
        return is_feed_due_or_rescue_for_peer(&local_peer_id, &state, now);
    }
    let nodes: Vec<PeerNode> = active_peers.into_iter().map(|p| p.into_peer_node(now)).collect();
    should_peer_poll_feed(&local_peer_id, &nodes, &state, now)
}

// --- Pure CRDT Merge Helpers ---

#[uniffi::export]
#[must_use]
pub fn crdt_tombstone_beats_record(tombstone_hlc: String, record_hlc: String) -> bool {
    tombstone_beats_record(&tombstone_hlc, &record_hlc)
}

#[uniffi::export]
#[must_use]
pub fn crdt_should_incoming_win_hlc(
    incoming_hlc: String,
    local_hlc: Option<String>,
    local_dirty: bool,
) -> bool {
    should_incoming_win_hlc(&incoming_hlc, local_hlc.as_deref(), local_dirty)
}

#[uniffi::export]
#[must_use]
pub fn crdt_normalize_inbox_state(raw: Option<String>, fallback: String) -> String {
    let fb = InboxState::parse_or(Some(&fallback), InboxState::None);
    let clean = raw.as_deref().map(str::trim).map(str::to_ascii_lowercase);
    match clean.as_deref() {
        Some("dismissed") => InboxState::Dismissed.as_str().to_owned(),
        Some("unread") => InboxState::Unread.as_str().to_owned(),
        Some("none") => InboxState::None.as_str().to_owned(),
        _ => {
            if matches!(fallback.as_str(), "dismissed" | "unread" | "none") {
                fb.as_str().to_owned()
            } else {
                fallback
            }
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_pick_richer_text(existing: Option<String>, incoming: Option<String>) -> Option<String> {
    pick_richer_text(existing.as_deref(), incoming.as_deref()).map(|s| s.trim().to_owned())
}

#[uniffi::export]
#[must_use]
pub fn crdt_rewrite_ordering_after_merge(
    ordering: Vec<Vec<String>>,
    duplicate_id: String,
    canonical_id: String,
) -> Vec<Vec<String>> {
    rewrite_ordering_after_merge(&ordering, &duplicate_id, &canonical_id)
}

struct ParsedBoardItemTimestamps {
    seen: Option<DateTime<Utc>>,
    dismissed: Option<DateTime<Utc>>,
    last_seen_in_snapshot: Option<DateTime<Utc>>,
    updated: Option<DateTime<Utc>>,
}

impl ParsedBoardItemTimestamps {
    fn parse(snap: &FfiBoardItemStateSnapshot) -> Self {
        Self {
            seen: parse_rfc3339_utc_opt(snap.seen_at.as_deref()),
            dismissed: parse_rfc3339_utc_opt(snap.dismissed_at.as_deref()),
            last_seen_in_snapshot: parse_rfc3339_utc(&snap.last_seen_in_snapshot_at),
            updated: parse_rfc3339_utc(&snap.updated_at),
        }
    }

    fn to_core_snapshot(&self, hlc: &str) -> BoardItemStateSnapshot {
        BoardItemStateSnapshot {
            seen_at: self.seen,
            dismissed_at: self.dismissed,
            last_seen_in_snapshot_at: self
                .last_seen_in_snapshot
                .unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
            updated_at: self.updated.unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
            hlc: hlc.to_owned(),
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_board_item_state(
    existing: Option<FfiBoardItemStateSnapshot>,
    incoming: FfiBoardItemStateSnapshot,
    now_ms: i64,
) -> FfiBoardItemStateSnapshot {
    let inc_seen_clamped = incoming.seen_at.as_deref().and_then(|s| clamp_timestamp_iso(s, now_ms));
    let inc_dismissed_clamped =
        incoming.dismissed_at.as_deref().and_then(|s| clamp_timestamp_iso(s, now_ms));
    let inc_last_seen_clamped = clamp_timestamp_iso(&incoming.last_seen_in_snapshot_at, now_ms)
        .unwrap_or_else(|| incoming.last_seen_in_snapshot_at.clone());
    let inc_updated_clamped = clamp_timestamp_iso(&incoming.updated_at, now_ms)
        .unwrap_or_else(|| incoming.updated_at.clone());

    let Some(ex) = existing else {
        return FfiBoardItemStateSnapshot {
            seen_at: inc_seen_clamped,
            dismissed_at: inc_dismissed_clamped,
            last_seen_in_snapshot_at: inc_last_seen_clamped,
            updated_at: inc_updated_clamped,
            hlc: incoming.hlc,
        };
    };

    let now = epoch_millis_to_utc(now_ms);
    let ex_ts = ParsedBoardItemTimestamps::parse(&ex);
    let inc_ts = ParsedBoardItemTimestamps::parse(&incoming);
    let merged = resolve_merged_board_item_state(
        &ex_ts.to_core_snapshot(&ex.hlc),
        &inc_ts.to_core_snapshot(&incoming.hlc),
        now,
    );

    let last_seen_in_snapshot_at = merge_max_iso_opt(
        ex_ts.last_seen_in_snapshot,
        Some(ex.last_seen_in_snapshot_at.as_str()),
        inc_ts.last_seen_in_snapshot,
        Some(incoming.last_seen_in_snapshot_at.as_str()),
        Some(merged.last_seen_in_snapshot_at),
        now_ms,
    )
    .unwrap_or(inc_last_seen_clamped);

    match compare_hlc(incoming.hlc.as_str(), ex.hlc.as_str()) {
        Ordering::Greater => FfiBoardItemStateSnapshot {
            seen_at: inc_seen_clamped,
            dismissed_at: inc_dismissed_clamped,
            last_seen_in_snapshot_at,
            updated_at: inc_updated_clamped,
            hlc: merged.hlc,
        },
        Ordering::Equal => FfiBoardItemStateSnapshot {
            seen_at: merge_max_iso_opt(
                ex_ts.seen,
                ex.seen_at.as_deref(),
                inc_ts.seen,
                incoming.seen_at.as_deref(),
                merged.seen_at,
                now_ms,
            ),
            dismissed_at: merge_max_iso_opt(
                ex_ts.dismissed,
                ex.dismissed_at.as_deref(),
                inc_ts.dismissed,
                incoming.dismissed_at.as_deref(),
                merged.dismissed_at,
                now_ms,
            ),
            last_seen_in_snapshot_at,
            updated_at: merge_max_iso_opt(
                ex_ts.updated,
                Some(ex.updated_at.as_str()),
                inc_ts.updated,
                Some(incoming.updated_at.as_str()),
                Some(merged.updated_at),
                now_ms,
            )
            .unwrap_or(inc_updated_clamped),
            hlc: merged.hlc,
        },
        Ordering::Less => FfiBoardItemStateSnapshot {
            seen_at: ex.seen_at,
            dismissed_at: ex.dismissed_at,
            last_seen_in_snapshot_at,
            updated_at: ex.updated_at,
            hlc: merged.hlc,
        },
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_entry_state(
    existing: Option<FfiEntryStateSnapshot>,
    incoming: FfiEntryStateSnapshot,
    now_ms: i64,
) -> FfiEntryStateSnapshot {
    let now = epoch_millis_to_utc(now_ms);
    let inc_read = parse_rfc3339_utc_opt(incoming.read_at.as_deref());
    let inc_inter = parse_rfc3339_utc_opt(incoming.interaction_updated_at.as_deref());
    let inc_snap = EntryStateSnapshot {
        inbox_state: InboxState::parse_or(Some(&incoming.inbox_state), InboxState::Unread),
        read_at: inc_read,
        progress: incoming.progress,
        interaction_updated_at: inc_inter,
        hlc: incoming.hlc,
    };

    let Some(ex) = existing else {
        let normalized = normalize_incoming_entry_state(&inc_snap, now);
        return FfiEntryStateSnapshot {
            inbox_state: normalized.inbox_state.as_str().to_owned(),
            read_at: normalized.read_at.map(|dt| {
                format_preserving_iso(
                    dt,
                    &[
                        (inc_read, incoming.read_at.as_deref()),
                        (inc_inter, incoming.interaction_updated_at.as_deref()),
                    ],
                )
            }),
            progress: normalized.progress,
            interaction_updated_at: normalized.interaction_updated_at.map(|dt| {
                format_preserving_iso(
                    dt,
                    &[(inc_inter, incoming.interaction_updated_at.as_deref())],
                )
            }),
            hlc: normalized.hlc,
        };
    };

    let ex_read = parse_rfc3339_utc_opt(ex.read_at.as_deref());
    let ex_inter = parse_rfc3339_utc_opt(ex.interaction_updated_at.as_deref());
    let ex_snap = EntryStateSnapshot {
        inbox_state: InboxState::parse_or(Some(&ex.inbox_state), InboxState::None),
        read_at: ex_read,
        progress: ex.progress,
        interaction_updated_at: ex_inter,
        hlc: ex.hlc,
    };
    let merged = resolve_merged_entry_state(&ex_snap, &inc_snap, now);

    FfiEntryStateSnapshot {
        inbox_state: merged.inbox_state.as_str().to_owned(),
        read_at: merged.read_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (ex_read, ex.read_at.as_deref()),
                    (inc_read, incoming.read_at.as_deref()),
                    (ex_inter, ex.interaction_updated_at.as_deref()),
                    (inc_inter, incoming.interaction_updated_at.as_deref()),
                ],
            )
        }),
        progress: merged.progress,
        interaction_updated_at: merged.interaction_updated_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (ex_inter, ex.interaction_updated_at.as_deref()),
                    (inc_inter, incoming.interaction_updated_at.as_deref()),
                ],
            )
        }),
        hlc: merged.hlc,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_merge_entry_state_for_duplicate_fold(
    canonical: Option<FfiEntryStateSnapshot>,
    duplicate: FfiEntryStateSnapshot,
) -> FfiEntryStateSnapshot {
    let dup_read = parse_rfc3339_utc_opt(duplicate.read_at.as_deref());
    let dup_inter = parse_rfc3339_utc_opt(duplicate.interaction_updated_at.as_deref());
    let dup_snap = EntryStateSnapshot {
        inbox_state: InboxState::parse_or(Some(&duplicate.inbox_state), InboxState::None),
        read_at: dup_read,
        progress: duplicate.progress,
        interaction_updated_at: dup_inter,
        hlc: duplicate.hlc.clone(),
    };
    let canon_parsed = canonical.as_ref().map(|c| {
        (
            c,
            parse_rfc3339_utc_opt(c.read_at.as_deref()),
            parse_rfc3339_utc_opt(c.interaction_updated_at.as_deref()),
        )
    });
    let canon_snap = canon_parsed.as_ref().map(|(c, r, i)| EntryStateSnapshot {
        inbox_state: InboxState::parse_or(Some(&c.inbox_state), InboxState::None),
        read_at: *r,
        progress: c.progress,
        interaction_updated_at: *i,
        hlc: c.hlc.clone(),
    });
    let (inbox_state, read_at, progress, inter) =
        merge_entry_state_for_duplicate_fold(canon_snap.as_ref(), &dup_snap);

    let (canon_read_opt, canon_read_raw, canon_inter_opt, canon_inter_raw, merged_hlc) =
        canon_parsed.map_or_else(
            || (None, None, None, None, duplicate.hlc.clone()),
            |(c, r, i)| {
                (
                    r,
                    c.read_at.as_deref(),
                    i,
                    c.interaction_updated_at.as_deref(),
                    max_hlc(&c.hlc, &duplicate.hlc).to_owned(),
                )
            },
        );

    FfiEntryStateSnapshot {
        inbox_state: inbox_state.as_str().to_owned(),
        read_at: read_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[(canon_read_opt, canon_read_raw), (dup_read, duplicate.read_at.as_deref())],
            )
        }),
        progress,
        interaction_updated_at: inter.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (canon_inter_opt, canon_inter_raw),
                    (dup_inter, duplicate.interaction_updated_at.as_deref()),
                ],
            )
        }),
        hlc: merged_hlc,
    }
}

// --- Entry Metadata CRDT Helpers ---

#[uniffi::export]
#[must_use]
pub fn metadata_extract_edited_hlc(metadata_json: String) -> Option<String> {
    extract_entry_edited_hlc(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_is_user_edited(metadata_json: String) -> bool {
    is_entry_user_edited(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_stamp_edited_hlc(metadata_json: Option<String>, hlc: String) -> String {
    let base = metadata_json.as_deref().unwrap_or("{}");
    stamp_entry_edited_hlc(base, &hlc)
}

#[uniffi::export]
#[must_use]
pub fn metadata_merge_entry_json(
    existing_json: String,
    incoming_json: Option<String>,
    incoming_wins: bool,
) -> String {
    let fallback = match existing_json.trim() {
        "" => "{}",
        trimmed => trimmed,
    };
    let incoming_val = incoming_json
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok());
    merge_entry_metadata_json(fallback, incoming_val.as_ref(), incoming_wins)
}

#[uniffi::export]
#[must_use]
pub fn crdt_compute_merged_entry_title(
    existing_title: String,
    existing_url: Option<String>,
    incoming_url: Option<String>,
    target_kind: String,
    incoming_title: String,
    incoming_newer: bool,
) -> String {
    let kind = EntryKind::parse_flexible(&target_kind).unwrap_or(EntryKind::Article);
    compute_merged_entry_title(
        &existing_title,
        existing_url.as_deref(),
        incoming_url.as_deref(),
        kind,
        &incoming_title,
        incoming_newer,
    )
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_edit_merge_authority(
    existing_edited_hlc: Option<String>,
    incoming_edited_hlc: Option<String>,
) -> FfiEditMergeAuthority {
    resolve_edit_merge_authority(existing_edited_hlc.as_deref(), incoming_edited_hlc.as_deref())
        .into()
}

fn extract_year_prefix(raw: Option<&str>) -> Option<i32> {
    raw.and_then(|s| {
        let bytes = s.as_bytes();
        if bytes.len() < 4 || !bytes[..4].iter().all(u8::is_ascii_digit) {
            return None;
        }
        if bytes.get(4).is_some_and(|&b| b != b'-') {
            return None;
        }
        s[..4].parse::<i32>().ok().filter(|&y| (1..=9999).contains(&y))
    })
}

fn parse_published_at_utc(raw: Option<&str>) -> Option<DateTime<Utc>> {
    let clean = raw.map(str::trim).filter(|s| !s.is_empty())?;
    if let Some(dt) = parse_rfc3339_utc(clean) {
        return Some(dt);
    }
    if clean.len() == 10
        && let Ok(date) = chrono::NaiveDate::parse_from_str(clean, "%Y-%m-%d")
    {
        return date.and_hms_opt(0, 0, 0).map(|naive| naive.and_utc());
    }
    None
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_entry_fields(
    existing: FfiEntryBibliographicSnapshot,
    incoming: FfiEntryBibliographicSnapshot,
    now_ms: i64,
    local_dirty: bool,
) -> FfiMergedEntryFields {
    let now = epoch_millis_to_utc(now_ms);
    let ex_pub_raw = existing.published_at.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let inc_pub_raw = incoming.published_at.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let ex_pub_parsed = parse_published_at_utc(ex_pub_raw);
    let inc_pub_parsed = parse_published_at_utc(inc_pub_raw);

    let ex_core = EntryBibliographicSnapshot {
        kind: EntryKind::parse_flexible(&existing.kind).unwrap_or(EntryKind::Article),
        title: existing.title,
        creators: existing.creators,
        url: existing.url,
        published_at: ex_pub_parsed,
        release_year: existing.release_year,
        summary: existing.summary,
        thumbnail_url: existing.thumbnail_url,
        edited_hlc: existing.edited_hlc,
        hlc: existing.hlc,
    };
    let inc_core = EntryBibliographicSnapshot {
        kind: EntryKind::parse_flexible(&incoming.kind).unwrap_or(EntryKind::Article),
        title: incoming.title,
        creators: incoming.creators,
        url: incoming.url,
        published_at: inc_pub_parsed,
        release_year: incoming.release_year,
        summary: incoming.summary,
        thumbnail_url: incoming.thumbnail_url,
        edited_hlc: incoming.edited_hlc,
        hlc: incoming.hlc,
    };
    let merged = resolve_merged_entry_fields(&ex_core, &inc_core, now, local_dirty);

    let published_at = match merged.authority {
        EditMergeAuthority::IncomingEdit => merged.published_at.map_or_else(
            || inc_pub_raw.map(str::to_owned),
            |dt| Some(format_preserving_iso(dt, &[(inc_pub_parsed, inc_pub_raw)])),
        ),
        EditMergeAuthority::ExistingEdit => merged.published_at.map_or_else(
            || ex_pub_raw.map(str::to_owned),
            |dt| Some(format_preserving_iso(dt, &[(ex_pub_parsed, ex_pub_raw)])),
        ),
        EditMergeAuthority::Unedited => {
            if ex_pub_raw.is_some() {
                ex_pub_parsed.map_or_else(
                    || ex_pub_raw.map(str::to_owned),
                    |dt| Some(format_preserving_iso(dt, &[(ex_pub_parsed, ex_pub_raw)])),
                )
            } else {
                merged.published_at.map_or_else(
                    || inc_pub_raw.map(str::to_owned),
                    |dt| Some(format_preserving_iso(dt, &[(inc_pub_parsed, inc_pub_raw)])),
                )
            }
        }
    };
    let release_year = if merged.authority == EditMergeAuthority::IncomingEdit {
        merged.release_year.or_else(|| extract_year_prefix(inc_pub_raw))
    } else {
        merged.release_year
    };

    FfiMergedEntryFields {
        authority: merged.authority.into(),
        kind: merged.kind.as_str().to_owned(),
        title: merged.title,
        creators: merged.creators,
        url: merged.url,
        published_at,
        release_year,
        summary: merged.summary,
        thumbnail_url: merged.thumbnail_url,
        edited_hlc: merged.edited_hlc,
        hlc: merged.hlc,
        metadata_incoming_wins: merged.metadata_incoming_wins,
        content_incoming_wins: merged.content_incoming_wins,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_normalize_poll_telemetry(
    snapshot: FfiPollTelemetrySnapshot,
) -> FfiPollTelemetrySnapshot {
    let lp_parsed = parse_rfc3339_utc_opt(snapshot.last_polled_at.as_deref());
    let normalized = PollTelemetrySnapshot {
        last_polled_at: lp_parsed,
        last_polled_by: snapshot.last_polled_by,
        last_error: snapshot.last_error,
        last_error_by: snapshot.last_error_by,
        consecutive_failures: i64::from(snapshot.consecutive_failures),
    }
    .normalized();
    let last_polled_at = normalized
        .last_polled_at
        .map(|dt| format_preserving_iso(dt, &[(lp_parsed, snapshot.last_polled_at.as_deref())]));
    let consecutive_failures =
        i32::try_from(normalized.consecutive_failures.clamp(0, i64::from(i32::MAX))).unwrap_or(0);
    FfiPollTelemetrySnapshot {
        last_polled_at,
        last_polled_by: normalized.last_polled_by,
        last_error: normalized.last_error,
        last_error_by: normalized.last_error_by,
        consecutive_failures,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_poll_telemetry(
    existing: FfiPollTelemetrySnapshot,
    incoming: FfiPollTelemetrySnapshot,
    now_ms: i64,
    config_wins: bool,
    url_changed: bool,
    unarchived: bool,
) -> FfiPollTelemetrySnapshot {
    let now = epoch_millis_to_utc(now_ms);
    let ex_lp = parse_rfc3339_utc_opt(existing.last_polled_at.as_deref());
    let inc_lp = parse_rfc3339_utc_opt(incoming.last_polled_at.as_deref());
    let ex_core = PollTelemetrySnapshot {
        last_polled_at: ex_lp,
        last_polled_by: existing.last_polled_by,
        last_error: existing.last_error,
        last_error_by: existing.last_error_by,
        consecutive_failures: i64::from(existing.consecutive_failures),
    };
    let inc_core = PollTelemetrySnapshot {
        last_polled_at: inc_lp,
        last_polled_by: incoming.last_polled_by,
        last_error: incoming.last_error,
        last_error_by: incoming.last_error_by,
        consecutive_failures: i64::from(incoming.consecutive_failures),
    };
    let merged = resolve_merged_poll_telemetry(
        &ex_core,
        &inc_core,
        now,
        config_wins,
        url_changed,
        unarchived,
    );
    let last_polled_at = merged.last_polled_at.map(|dt| {
        format_preserving_iso(
            dt,
            &[
                (ex_lp, existing.last_polled_at.as_deref()),
                (inc_lp, incoming.last_polled_at.as_deref()),
            ],
        )
    });
    let consecutive_failures =
        i32::try_from(merged.consecutive_failures.clamp(0, i64::from(i32::MAX))).unwrap_or(0);
    FfiPollTelemetrySnapshot {
        last_polled_at,
        last_polled_by: merged.last_polled_by,
        last_error: merged.last_error,
        last_error_by: merged.last_error_by,
        consecutive_failures,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_feed_source_title(
    input: FfiFeedTitleMergeInput,
) -> FfiFeedTitleMergeOutcome {
    let out = resolve_merged_feed_source_title(&FeedTitleMergeInput {
        existing_feed_title: input.existing_feed_title,
        existing_entry_title: input.existing_entry_title,
        existing_feed_url: input.existing_feed_url,
        incoming_feed_title: input.incoming_feed_title,
        incoming_entry_title: input.incoming_entry_title,
        incoming_feed_url: input.incoming_feed_url,
        target_feed_url: input.target_feed_url,
        config_wins: input.config_wins,
        url_changed: input.url_changed,
        deferred_url_collision: input.deferred_url_collision,
    });
    FfiFeedTitleMergeOutcome {
        feed_title: out.feed_title,
        title: out.title,
        needs_heal_hlc_bump: out.needs_heal_hlc_bump,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_incoming_consumption_log_id(
    raw_log_id: String,
    raw_entry_id: String,
    resolved_entry_id: String,
    ts_ms: i64,
    status: String,
) -> FfiResolvedConsumptionLogId {
    let resolved = resolve_incoming_consumption_log_id(
        &raw_log_id,
        &raw_entry_id,
        &resolved_entry_id,
        ts_ms,
        &status,
    );
    FfiResolvedConsumptionLogId {
        log_id: resolved.log_id,
        auto_log_id: resolved.auto_log_id,
        is_auto_log: resolved.is_auto_log,
        tombstone_keys: resolved.tombstone_keys,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_winning_generator_state(
    existing: Option<FfiGeneratorMergeSnapshot>,
    incoming: FfiGeneratorMergeSnapshot,
    now_ms: i64,
) -> FfiGeneratorMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let inc_drawn = parse_rfc3339_utc_opt(incoming.drawn_at.as_deref());
    let inc_updated = parse_rfc3339_utc(&incoming.updated_at);
    let inc_core = GeneratorMergeSnapshot {
        enabled: incoming.enabled,
        current_entry_id: incoming.current_entry_id,
        drawn_at: inc_drawn,
        updated_at: inc_updated.unwrap_or(now),
        hlc: incoming.hlc,
    };

    let ex_parsed = existing.as_ref().map(|ex| {
        (ex, parse_rfc3339_utc_opt(ex.drawn_at.as_deref()), parse_rfc3339_utc(&ex.updated_at))
    });
    let ex_core = ex_parsed.as_ref().map(|(ex, drawn, updated)| GeneratorMergeSnapshot {
        enabled: ex.enabled,
        current_entry_id: ex.current_entry_id.clone(),
        drawn_at: *drawn,
        updated_at: updated.unwrap_or(now),
        hlc: ex.hlc.clone(),
    });
    let outcome = resolve_winning_generator_state(ex_core.as_ref(), &inc_core, now);

    let (ex_drawn_opt, ex_drawn_raw, ex_upd_opt, ex_upd_raw) = ex_parsed
        .map_or((None, None, None, None), |(ex, d, u)| {
            (d, ex.drawn_at.as_deref(), u, Some(ex.updated_at.as_str()))
        });
    let drawn_at = outcome.state.drawn_at.map(|dt| {
        format_preserving_iso(
            dt,
            &[(ex_drawn_opt, ex_drawn_raw), (inc_drawn, incoming.drawn_at.as_deref())],
        )
    });
    let updated_at = format_preserving_iso(
        outcome.state.updated_at,
        &[(ex_upd_opt, ex_upd_raw), (inc_updated, Some(incoming.updated_at.as_str()))],
    );
    FfiGeneratorMergeOutcome {
        state: FfiGeneratorMergeSnapshot {
            enabled: outcome.state.enabled,
            current_entry_id: outcome.state.current_entry_id,
            drawn_at,
            updated_at,
            hlc: outcome.state.hlc,
        },
        incoming_won: outcome.incoming_won,
        local_won_conflict: outcome.local_won_conflict,
    }
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_collection_entry(
    existing: Option<FfiCollectionEntryMergeSnapshot>,
    incoming: FfiCollectionEntryMergeSnapshot,
    now_ms: i64,
) -> FfiCollectionEntryMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let inc_added = parse_rfc3339_utc(&incoming.added_at);
    let inc_core = CollectionEntryMergeSnapshot {
        position: incoming.position,
        added_at: inc_added.unwrap_or(now),
        hlc: incoming.hlc,
    };
    let ex_parsed = existing.as_ref().map(|ex| (ex, parse_rfc3339_utc(&ex.added_at)));
    let ex_core = ex_parsed.as_ref().map(|(ex, added)| CollectionEntryMergeSnapshot {
        position: ex.position,
        added_at: added.unwrap_or(now),
        hlc: ex.hlc.clone(),
    });
    let outcome = resolve_merged_collection_entry(ex_core.as_ref(), &inc_core, now);
    let (ex_added_opt, ex_added_raw) =
        ex_parsed.map_or((None, None), |(ex, a)| (a, Some(ex.added_at.as_str())));
    let added_at = format_preserving_iso(
        outcome.state.added_at,
        &[(ex_added_opt, ex_added_raw), (inc_added, Some(incoming.added_at.as_str()))],
    );
    FfiCollectionEntryMergeOutcome {
        state: FfiCollectionEntryMergeSnapshot {
            position: outcome.state.position,
            added_at,
            hlc: outcome.state.hlc,
        },
        changed: outcome.changed,
    }
}

#[uniffi::export]
#[must_use]
#[allow(clippy::implicit_hasher)]
pub fn crdt_canonicalize_comparison_ordering(
    ordering: Vec<Vec<String>>,
    redirects: HashMap<String, String>,
) -> Vec<Vec<String>> {
    canonicalize_comparison_ordering(&ordering, &redirects)
}

#[uniffi::export]
#[must_use]
pub fn crdt_is_reserved_sync_ident_scheme(scheme: String) -> bool {
    is_reserved_sync_ident_scheme(&scheme)
}

#[uniffi::export]
#[must_use]
pub fn crdt_is_editable_ident_scheme(scheme: String) -> bool {
    is_editable_ident_scheme(&scheme)
}

#[uniffi::export]
#[must_use]
pub fn crdt_is_pure_inbox_record(
    kind: String,
    release_year: Option<i32>,
    metadata_keys: Vec<String>,
    ident_schemes: Vec<String>,
) -> bool {
    let Ok(parsed_kind) = EntryKind::parse_flexible(&kind) else {
        return false;
    };
    is_pure_inbox_record(parsed_kind, release_year, &metadata_keys, &ident_schemes)
}

#[uniffi::export]
#[must_use]
pub fn canonicalize_and_digest_memberships(pairs: Vec<FfiMembershipPair>) -> String {
    let raw_pairs: Vec<(String, String)> =
        pairs.into_iter().map(|p| (p.collection_id, p.entry_id)).collect();
    core_canonicalize_and_digest_memberships(&raw_pairs)
}

#[uniffi::export]
#[must_use]
pub fn sync_protocol_limits() -> FfiSyncProtocolLimits {
    FfiSyncProtocolLimits {
        max_generators: u32::try_from(MAX_SYNC_GENERATORS).unwrap_or(u32::MAX),
        max_boards: u32::try_from(MAX_SYNC_BOARDS).unwrap_or(u32::MAX),
        max_board_snapshot_items: u32::try_from(MAX_SYNC_BOARD_SNAPSHOT_ITEMS).unwrap_or(u32::MAX),
        max_inline_html_bytes: u32::try_from(MAX_SYNC_INLINE_HTML_BYTES).unwrap_or(u32::MAX),
        max_url_len: u32::try_from(MAX_SYNC_URL_LEN).unwrap_or(u32::MAX),
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_hlc_hrw_and_crdt_roundtrip() {
        let now_ms = 1_750_000_000_000_i64;
        let t1 = hlc_tick(None, s("android 1!"), now_ms);
        assert_eq!(t1.node_id, "android1");
        assert_eq!(t1.wall_ms, now_ms);
        assert_eq!(t1.counter, 0);

        let t2 = hlc_tick(Some(t1.clone()), s("android 1!"), now_ms);
        assert_eq!(t2.counter, 1);
        let enc1 = hlc_encode(t1);
        let enc2 = hlc_encode(t2.clone());
        assert_eq!(hlc_parse(Some(enc2.clone())), Some(t2.clone()));
        assert_eq!(hlc_compare(Some(enc1.clone()), Some(enc2.clone())), -1);
        assert_eq!(hlc_max(Some(enc1.clone()), Some(enc2.clone())), enc2);

        let remote_future = hlc_create(now_ms + 99_999_999, 7, s("server"));
        let witnessed = hlc_witness(Some(t2), s("android1"), remote_future, now_ms);
        assert_eq!(witnessed.wall_ms, now_ms + roche_core::hlc::MAX_CLOCK_DRIFT_MS);

        assert_eq!(hrw_normalize_consecutive_failures(None, 5), 0);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 0), 1);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 50), 20);
        assert!((hrw_compute_throughput_weight(-1, 10, 1.0) - 1.0).abs() <= 1e-12);

        let peers = vec![
            FfiPeerNode {
                peer_id: s("server"),
                device_name: s("Server"),
                network_tier: s("wired"),
                weight: 10.0,
                last_seen_epoch_secs: Some(1_700_000_000),
            },
            FfiPeerNode {
                peer_id: s("android-1"),
                device_name: s("Pixel"),
                network_tier: s("wifi"),
                weight: 0.2,
                last_seen_epoch_secs: None,
            },
        ];
        assert!(
            (hrw_effective_peer_weight(peers[0].clone(), None, None, None) - 10.0).abs() <= 1e-12
        );
        let winner = hrw_select_feed_poller(
            peers.clone(),
            s("https://example.com/rss.xml"),
            30,
            1_700_000_000,
            None,
            None,
            None,
            None,
            1.0,
        );
        assert!(winner.is_some());

        let lan_source = FfiPollableSource {
            url: s("http://192.168.1.50/rss.xml"),
            poll_interval_mins: 30,
            is_active: true,
            last_polled_epoch_secs: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
        assert!(hrw_should_peer_poll(s("android-1"), peers, lan_source, 1_700_000_000, true));

        assert!(crdt_tombstone_beats_record(enc1.clone(), enc1.clone()));
        assert!(!crdt_should_incoming_win_hlc(enc1.clone(), Some(enc1.clone()), true));
        assert!(crdt_should_incoming_win_hlc(enc2, Some(enc1.clone()), true));
        assert!(crdt_should_incoming_win_hlc(enc1.clone(), Some(enc1), false));
        assert_eq!(
            crdt_pick_richer_text(Some(s("  short ")), Some(s("  much longer text  "))).as_deref(),
            Some("much longer text")
        );
        assert_eq!(
            crdt_rewrite_ordering_after_merge(
                vec![vec![s("dup"), s("a")], vec![s("canon")]],
                s("dup"),
                s("canon"),
            ),
            vec![vec![s("canon"), s("a")]]
        );
    }

    #[test]
    fn ffi_metadata_edited_hlc_and_merge() {
        let stamped = metadata_stamp_edited_hlc(None, s("001780315200000-0001-peer-a"));
        assert!(metadata_is_user_edited(stamped.clone()));
        assert_eq!(
            metadata_extract_edited_hlc(stamped).as_deref(),
            Some("001780315200000-0001-peer-a")
        );
        let merged_meta = metadata_merge_entry_json(
            s("   "),
            Some(s(r#"{"want_notes":"read next","edited_hlc":"001780316000000-0000-peer-b"}"#)),
            false,
        );
        assert_eq!(
            metadata_extract_edited_hlc(merged_meta.clone()).as_deref(),
            Some("001780316000000-0000-peer-b")
        );
        let merged_val: serde_json::Value = serde_json::from_str(&merged_meta).unwrap();
        assert_eq!(merged_val["want_notes"], "read next");
        assert_eq!(metadata_merge_entry_json(s("  "), None, true), "{}");
    }

    #[test]
    fn ffi_hlc_clamp_incoming_timestamp_iso_bounds_and_extremes() {
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("2026-06-01T10:00:00Z")), 1_780_315_200_000)
                .as_deref(),
            Some("2026-06-01T10:00:00Z")
        );
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("1960-01-01T00:00:00Z")), 1_780_315_200_000)
                .as_deref(),
            Some("1970-01-01T00:00:00.000Z")
        );
        assert_eq!(hlc_clamp_incoming_timestamp_iso(Some(s("   ")), 1_780_315_200_000), None);
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("not-a-date")), 1_780_315_200_000).as_deref(),
            Some("not-a-date")
        );

        let valid_iso = "2026-06-01T10:00:00Z";
        let near_max_ms = 8_210_298_412_799_000_i64;
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s(valid_iso)), near_max_ms).as_deref(),
            Some(valid_iso)
        );
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s(valid_iso)), i64::MAX).as_deref(),
            Some(valid_iso)
        );
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s(valid_iso)), i64::MIN).as_deref(),
            Some("1970-01-01T00:00:00.000Z")
        );
    }

    #[test]
    fn ffi_iso_crdt_wrappers_preserve_original_formatting_and_fold() {
        let now_ms = 1_781_524_800_000_i64; // 2026-06-15T12:00:00Z
        let shared = s("001780000001000-0000-server");
        let ex_board = FfiBoardItemStateSnapshot {
            seen_at: Some(s("2026-06-15T11:05:00Z")),
            dismissed_at: None,
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:05:00Z"),
            hlc: shared.clone(),
        };
        let inc_board = FfiBoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(s("2026-06-15T11:08:00Z")),
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:08:00Z"),
            hlc: shared.clone(),
        };
        let merged_board = crdt_resolve_merged_board_item_state(Some(ex_board), inc_board, now_ms);
        assert_eq!(merged_board.seen_at.as_deref(), Some("2026-06-15T11:05:00Z"));
        assert_eq!(merged_board.dismissed_at.as_deref(), Some("2026-06-15T11:08:00Z"));

        let ex_entry = FfiEntryStateSnapshot {
            inbox_state: s("dismissed"),
            read_at: Some(s("2026-06-15T11:50:00.000Z")),
            progress: 0.8,
            interaction_updated_at: Some(s("2026-06-15T11:50:00.000Z")),
            hlc: shared.clone(),
        };
        let inc_entry = FfiEntryStateSnapshot {
            inbox_state: s("unread"),
            read_at: Some(s("2026-06-15T11:55:00.000Z")),
            progress: 0.2,
            interaction_updated_at: Some(s("2026-06-15T11:55:00.000Z")),
            hlc: shared.clone(),
        };
        let merged_entry =
            crdt_resolve_merged_entry_state(Some(ex_entry.clone()), inc_entry.clone(), now_ms);
        assert_eq!(merged_entry.inbox_state, "dismissed");
        assert!((merged_entry.progress - 0.8).abs() <= f64::EPSILON);
        assert_eq!(merged_entry.read_at.as_deref(), Some("2026-06-15T11:55:00.000Z"));

        let folded = crdt_merge_entry_state_for_duplicate_fold(Some(ex_entry), inc_entry);
        assert_eq!(folded.inbox_state, "dismissed");
        assert_eq!(folded.read_at.as_deref(), Some("2026-06-15T11:50:00.000Z"));
        assert_eq!(folded.interaction_updated_at.as_deref(), Some("2026-06-15T11:55:00.000Z"));

        let iso_a = FfiEntryStateSnapshot {
            inbox_state: s("unread"),
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some(s("2026-06-15T11:50:00.123456Z")),
            hlc: shared,
        };
        let iso_fresh = crdt_resolve_merged_entry_state(None, iso_a.clone(), now_ms);
        let iso_echo = crdt_resolve_merged_entry_state(Some(iso_a.clone()), iso_a, now_ms);
        assert_eq!(iso_echo.interaction_updated_at.as_deref(), Some("2026-06-15T11:50:00.123Z"));
        assert_eq!(iso_echo, iso_fresh);
    }

    #[test]
    fn ffi_resolve_merged_board_item_state_malformed_and_blank_timestamps() {
        let now_ms = 1_781_524_800_000_i64; // 2026-06-15T12:00:00Z
        let newer_hlc = s("001780000002000-0000-peer-a");
        let stale_hlc = s("001780000001000-0000-peer-b");

        let existing = FfiBoardItemStateSnapshot {
            seen_at: Some(s("2026-06-15T11:05:00Z")),
            dismissed_at: None,
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:05:00Z"),
            hlc: newer_hlc.clone(),
        };

        let stale_malformed = FfiBoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(s("not-a-date")),
            last_seen_in_snapshot_at: s("not-a-date"),
            updated_at: s("not-a-date"),
            hlc: stale_hlc.clone(),
        };
        let merged_stale_bad =
            crdt_resolve_merged_board_item_state(Some(existing.clone()), stale_malformed, now_ms);
        assert_eq!(merged_stale_bad, existing);

        let stale_blank = FfiBoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: None,
            last_seen_in_snapshot_at: String::new(),
            updated_at: String::new(),
            hlc: stale_hlc,
        };
        let merged_stale_blank =
            crdt_resolve_merged_board_item_state(Some(existing.clone()), stale_blank, now_ms);
        assert_eq!(merged_stale_blank, existing);

        let equal_malformed_updated = FfiBoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: None,
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("not-a-date"),
            hlc: newer_hlc.clone(),
        };
        let ab = crdt_resolve_merged_board_item_state(
            Some(existing.clone()),
            equal_malformed_updated.clone(),
            now_ms,
        );
        let ba = crdt_resolve_merged_board_item_state(
            Some(equal_malformed_updated),
            existing.clone(),
            now_ms,
        );
        assert_eq!(ab.updated_at, "2026-06-15T11:05:00Z");
        assert_eq!(ab, ba);

        let bad_optional = FfiBoardItemStateSnapshot {
            seen_at: Some(s("not-a-date")),
            dismissed_at: Some(s("also-bad")),
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:05:00Z"),
            hlc: newer_hlc,
        };
        let fresh_bad = crdt_resolve_merged_board_item_state(None, bad_optional.clone(), now_ms);
        assert_eq!(fresh_bad.seen_at.as_deref(), Some("not-a-date"));
        assert_eq!(fresh_bad.dismissed_at.as_deref(), Some("also-bad"));
        let echo_bad =
            crdt_resolve_merged_board_item_state(Some(fresh_bad.clone()), bad_optional, now_ms);
        assert_eq!(echo_bad, fresh_bad);

        for extreme_ms in [8_210_298_412_799_000_i64, i64::MAX, i64::MIN] {
            let res = crdt_resolve_merged_board_item_state(
                Some(existing.clone()),
                existing.clone(),
                extreme_ms,
            );
            assert_eq!(res.hlc, existing.hlc);
        }
    }

    #[test]
    fn ffi_new_crdt_and_upper_timestamp_exports_roundtrip() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
        assert_eq!(
            hlc_clamp_incoming_upper_timestamp_iso(Some(s("1920-05-01T00:00:00Z")), now_ms)
                .as_deref(),
            Some("1920-05-01T00:00:00Z")
        );
        assert_eq!(
            hlc_clamp_incoming_upper_timestamp_iso(Some(s("2099-01-01T00:00:00Z")), now_ms)
                .as_deref(),
            Some("2026-06-01T13:00:00.000Z")
        );
        assert_eq!(hlc_clamp_incoming_upper_timestamp_iso(Some(s("  ")), now_ms), None);
        assert_eq!(hlc_clamp_incoming_upper_timestamp_iso(None, now_ms), None);

        assert_eq!(
            crdt_compute_merged_entry_title(
                s("subnlogn.pdf"),
                Some(s("https://example.org/subnlogn.pdf")),
                None,
                s("paper"),
                s("Fast Multiplication"),
                false,
            ),
            "Fast Multiplication"
        );
        assert_eq!(
            crdt_resolve_edit_merge_authority(
                Some(s("001780315200000-0001-a")),
                Some(s("001780316000000-0000-b")),
            ),
            FfiEditMergeAuthority::IncomingEdit
        );

        let merged_entry = crdt_resolve_merged_entry_fields(
            FfiEntryBibliographicSnapshot {
                kind: s("paper"),
                title: s("draft.pdf"),
                creators: vec![s("Alice")],
                url: Some(s("https://example.org/draft.pdf")),
                published_at: Some(s("2025-05-01")),
                release_year: Some(2025),
                summary: Some(s("Longer existing summary text")),
                thumbnail_url: None,
                edited_hlc: None,
                hlc: s("001780316000000-0000-a"),
            },
            FfiEntryBibliographicSnapshot {
                kind: s("paper"),
                title: s("Real Paper Title"),
                creators: vec![s("   ")],
                url: Some(s("https://example.org/draft.pdf")),
                published_at: Some(s("2026-01-01T00:00:00Z")),
                release_year: Some(2026),
                summary: Some(s("Short")),
                thumbnail_url: Some(s("https://cdn.example.org/thumb.jpg")),
                edited_hlc: None,
                hlc: s("001780315000000-0000-b"),
            },
            now_ms,
            true,
        );
        assert_eq!(merged_entry.title, "Real Paper Title");
        assert_eq!(merged_entry.creators, vec![s("Alice")]);
        assert_eq!(merged_entry.published_at.as_deref(), Some("2025-05-01"));
        assert_eq!(
            merged_entry.thumbnail_url.as_deref(),
            Some("https://cdn.example.org/thumb.jpg")
        );
    }

    #[test]
    fn ffi_poll_telemetry_export_roundtrip() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
        let tel = crdt_resolve_merged_poll_telemetry(
            FfiPollTelemetrySnapshot {
                last_polled_at: Some(s("2026-06-01T10:00:00Z")),
                last_polled_by: Some(s("server")),
                last_error: Some(s("HTTP 500")),
                last_error_by: Some(s("server")),
                consecutive_failures: 2,
            },
            FfiPollTelemetrySnapshot {
                last_polled_at: Some(s("2026-06-01T09:00:00Z")),
                last_polled_by: Some(s("android")),
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
            },
            now_ms,
            true,
            false,
            true,
        );
        assert_eq!(tel.last_polled_at.as_deref(), Some("2026-06-01T10:00:00Z"));
        assert_eq!(tel.last_error, None);
        assert_eq!(tel.consecutive_failures, 0);
    }

    #[test]
    fn ffi_feed_title_log_id_generator_membership_and_scheme_exports_roundtrip() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
        let title_out = crdt_resolve_merged_feed_source_title(FfiFeedTitleMergeInput {
            existing_feed_title: Some(s("youtube.com")),
            existing_entry_title: Some(s("youtube.com")),
            existing_feed_url: s(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
            ),
            incoming_feed_title: Some(s("3Blue1Brown")),
            incoming_entry_title: Some(s("3Blue1Brown")),
            incoming_feed_url: s(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
            ),
            target_feed_url: s(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
            ),
            config_wins: false,
            url_changed: false,
            deferred_url_collision: false,
        });
        assert_eq!(title_out.title, "3Blue1Brown");
        assert!(title_out.needs_heal_hlc_bump);

        let log_res = crdt_resolve_incoming_consumption_log_id(
            roche_core::identity::deterministic_auto_consumption_log_id("dup"),
            s("dup"),
            s("canon"),
            1_748_772_300_000,
            s("consumed"),
        );
        assert!(log_res.is_auto_log);
        assert_eq!(
            log_res.log_id,
            roche_core::identity::deterministic_auto_consumption_log_id("canon")
        );
        assert_eq!(log_res.tombstone_keys.len(), 2);

        let gen_out = crdt_resolve_winning_generator_state(
            None,
            FfiGeneratorMergeSnapshot {
                enabled: true,
                current_entry_id: Some(s("book-1")),
                drawn_at: Some(s("2026-06-01T11:00:00Z")),
                updated_at: s("2026-06-01T11:00:00Z"),
                hlc: s("001780315200000-0001-a"),
            },
            now_ms,
        );
        assert!(gen_out.incoming_won);
        assert_eq!(gen_out.state.drawn_at.as_deref(), Some("2026-06-01T11:00:00Z"));

        let ce_out = crdt_resolve_merged_collection_entry(
            Some(FfiCollectionEntryMergeSnapshot {
                position: None,
                added_at: s("2026-06-01T10:00:00Z"),
                hlc: s("001780315200000-0001-a"),
            }),
            FfiCollectionEntryMergeSnapshot {
                position: Some(3.5),
                added_at: s("2026-06-01T11:00:00Z"),
                hlc: s("001780315200000-0001-a"),
            },
            now_ms,
        );
        assert!(ce_out.changed);
        assert!(ce_out.state.position.is_some_and(|p| (p - 3.5).abs() <= f64::EPSILON));

        assert_eq!(
            crdt_canonicalize_comparison_ordering(
                vec![vec![s(" dup "), s("b")], vec![s("canon")]],
                HashMap::from([(s("dup"), s("canon"))]),
            ),
            vec![vec![s("canon"), s("b")]]
        );
        assert!(crdt_is_reserved_sync_ident_scheme(s("feed-url")));
        assert!(crdt_is_editable_ident_scheme(s("DOI")));
        assert!(crdt_is_pure_inbox_record(
            s("article"),
            None,
            vec![s("discussions")],
            vec![s("URL")]
        ));
        assert!(!crdt_is_pure_inbox_record(
            s("article"),
            Some(2024),
            vec![s("discussions")],
            vec![s("URL")]
        ));
        assert!(!crdt_is_pure_inbox_record(s("book"), None, vec![], vec![s("url")]));
    }

    #[test]
    fn ffi_date_only_published_at_clamping_and_year_prefix() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
        assert_eq!(extract_year_prefix(Some("2025")), Some(2025));
        assert_eq!(extract_year_prefix(Some("2025-05-01")), Some(2025));
        assert_eq!(extract_year_prefix(Some("20250501")), None);
        assert_eq!(extract_year_prefix(Some("2025x")), None);

        let base = FfiEntryBibliographicSnapshot {
            kind: s("book"),
            title: s("Book"),
            creators: vec![],
            url: None,
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            edited_hlc: None,
            hlc: s("001780315000000-0000-a"),
        };
        let valid_date_edit = FfiEntryBibliographicSnapshot {
            published_at: Some(s("2025-05-01")),
            edited_hlc: Some(s("001780316000000-0000-b")),
            hlc: s("001780316000000-0000-b"),
            ..base.clone()
        };
        let res_valid =
            crdt_resolve_merged_entry_fields(base.clone(), valid_date_edit, now_ms, true);
        assert_eq!(res_valid.published_at.as_deref(), Some("2025-05-01"));
        assert_eq!(res_valid.release_year, Some(2025));

        let future_date_edit = FfiEntryBibliographicSnapshot {
            published_at: Some(s("2099-05-01")),
            edited_hlc: Some(s("001780316000000-0000-b")),
            hlc: s("001780316000000-0000-b"),
            ..base.clone()
        };
        let res_clamped =
            crdt_resolve_merged_entry_fields(base.clone(), future_date_edit, now_ms, true);
        assert_eq!(res_clamped.published_at.as_deref(), Some("2026-06-01T13:00:00.000Z"));
        assert_eq!(res_clamped.release_year, Some(2026));

        let non_hyphen_edit = FfiEntryBibliographicSnapshot {
            published_at: Some(s("20250501")),
            edited_hlc: Some(s("001780316000000-0000-b")),
            hlc: s("001780316000000-0000-b"),
            ..base.clone()
        };
        let res_bad_prefix = crdt_resolve_merged_entry_fields(base, non_hyphen_edit, now_ms, true);
        assert_eq!(res_bad_prefix.published_at.as_deref(), Some("20250501"));
        assert_eq!(res_bad_prefix.release_year, None);
    }

    #[test]
    fn ffi_sync_limits_poll_telemetry_normalization_and_canonical_memberships_digest() {
        let limits = sync_protocol_limits();
        assert_eq!(limits.max_generators, 64);
        assert_eq!(limits.max_boards, 256);
        assert_eq!(limits.max_board_snapshot_items, 500);
        assert_eq!(limits.max_inline_html_bytes, 512_000);
        assert_eq!(limits.max_url_len, 2_048);

        let cleaned_no_err = crdt_normalize_poll_telemetry(FfiPollTelemetrySnapshot {
            last_polled_at: Some(s("  2026-06-15T11:00:00Z  ")),
            last_polled_by: Some(s("  peer-a  ")),
            last_error: Some(s("   ")),
            last_error_by: Some(s("peer-a")),
            consecutive_failures: 5,
        });
        assert_eq!(cleaned_no_err.last_polled_at.as_deref(), Some("2026-06-15T11:00:00Z"));
        assert_eq!(cleaned_no_err.last_polled_by.as_deref(), Some("peer-a"));
        assert_eq!(cleaned_no_err.last_error, None);
        assert_eq!(cleaned_no_err.last_error_by, None);
        assert_eq!(cleaned_no_err.consecutive_failures, 0);

        let cleaned_with_err = crdt_normalize_poll_telemetry(FfiPollTelemetrySnapshot {
            last_polled_at: None,
            last_polled_by: None,
            last_error: Some(s(" timeout ")),
            last_error_by: Some(s(" server ")),
            consecutive_failures: 0,
        });
        assert_eq!(cleaned_with_err.last_error.as_deref(), Some("timeout"));
        assert_eq!(cleaned_with_err.last_error_by.as_deref(), Some("server"));
        assert_eq!(cleaned_with_err.consecutive_failures, 1);

        assert_eq!(
            canonicalize_and_digest_memberships(vec![
                FfiMembershipPair { collection_id: s(" col-b "), entry_id: s(" entry-3 ") },
                FfiMembershipPair { collection_id: s("col-a"), entry_id: s("entry-2") },
                FfiMembershipPair { collection_id: s("col-a"), entry_id: s("entry-1") },
                FfiMembershipPair { collection_id: s("col-a"), entry_id: s("entry-2") },
                FfiMembershipPair { collection_id: s("  "), entry_id: s("ignored") },
            ]),
            "ef8a21591a30d190f2fe54f0fb20ced13da3b0a9bf8eb4fbfd8a2a6e08e50b4a"
        );
        assert_eq!(
            canonicalize_and_digest_memberships(vec![
                FfiMembershipPair {
                    collection_id: s("col-\u{10000}"),
                    entry_id: s("entry-astral"),
                },
                FfiMembershipPair { collection_id: s("col-\u{E000}"), entry_id: s("entry-pua") },
            ]),
            "a49bef7f35736ac3183a2a0374359cda2ff10d593900d08137a050d78b1e6121"
        );
    }
}
