// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::cmp::Ordering;

use roche_core::{
    crdt::{
        BoardItemStateIsoSnapshot, EntryStateIsoSnapshot, clamp_progress, join_inbox_state,
        merge_entry_state_for_duplicate_fold_iso, pick_richer_text,
        resolve_merged_board_item_state_iso, resolve_merged_entry_state_iso,
        rewrite_ordering_after_merge, should_incoming_win_hlc, tombstone_beats_record,
    },
    domain::InboxState,
    hlc::{
        HlcClock, HlcTimestamp, clamp_incoming_timestamp_iso, compare_hlc,
        compute_max_allowed_wall, max_hlc, resolve_or_synthesize_hlc_ms, sanitize_hlc_node_id,
    },
    hrw::{
        DEFAULT_ONLINE_PEER_WEIGHT, FeedPollStateEpoch, NetworkTier, PeerNodeEpoch,
        compute_throughput_weight, effective_peer_weight_epoch, feed_phase_offset_secs,
        is_feed_due_or_rescue_epoch, next_phase_slot_at_or_after, next_scheduled_poll_epoch_secs,
        normalize_consecutive_failures, rendezvous_uniform_unit, select_feed_poller_epoch,
        should_peer_poll_feed_epoch, target_poll_interval_secs, update_throughput_ewma,
    },
};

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

impl From<FfiPeerNode> for PeerNodeEpoch {
    fn from(peer: FfiPeerNode) -> Self {
        Self {
            peer_id: peer.peer_id,
            device_name: peer.device_name,
            network_tier: NetworkTier::parse_flexible(&peer.network_tier),
            weight: peer.weight,
            last_seen_epoch_secs: peer.last_seen_epoch_secs,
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

impl From<FfiPollableSource> for FeedPollStateEpoch {
    fn from(source: FfiPollableSource) -> Self {
        Self {
            url: source.url,
            poll_interval_mins: i64::from(source.poll_interval_mins),
            is_active: source.is_active,
            last_polled_epoch_secs: source.last_polled_epoch_secs,
            last_polled_by: source.last_polled_by,
            last_error: source.last_error,
            last_error_by: source.last_error_by,
            consecutive_failures: i64::from(source.consecutive_failures),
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

impl From<FfiBoardItemStateSnapshot> for BoardItemStateIsoSnapshot {
    fn from(snap: FfiBoardItemStateSnapshot) -> Self {
        Self {
            seen_at: snap.seen_at,
            dismissed_at: snap.dismissed_at,
            last_seen_in_snapshot_at: snap.last_seen_in_snapshot_at,
            updated_at: snap.updated_at,
            hlc: snap.hlc,
        }
    }
}

impl From<BoardItemStateIsoSnapshot> for FfiBoardItemStateSnapshot {
    fn from(snap: BoardItemStateIsoSnapshot) -> Self {
        Self {
            seen_at: snap.seen_at,
            dismissed_at: snap.dismissed_at,
            last_seen_in_snapshot_at: snap.last_seen_in_snapshot_at,
            updated_at: snap.updated_at,
            hlc: snap.hlc,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiEntryStateSnapshot {
    pub inbox_state: String,
    pub read_at: Option<String>,
    pub progress: f64,
    pub interaction_updated_at: Option<String>,
    pub hlc: String,
}

impl FfiEntryStateSnapshot {
    fn into_core(self, fallback_inbox: InboxState) -> EntryStateIsoSnapshot {
        EntryStateIsoSnapshot {
            inbox_state: InboxState::parse_or(Some(&self.inbox_state), fallback_inbox),
            read_at: self.read_at,
            progress: self.progress,
            interaction_updated_at: self.interaction_updated_at,
            hlc: self.hlc,
        }
    }
}

impl From<EntryStateIsoSnapshot> for FfiEntryStateSnapshot {
    fn from(snap: EntryStateIsoSnapshot) -> Self {
        Self {
            inbox_state: snap.inbox_state.as_str().to_owned(),
            read_at: snap.read_at,
            progress: snap.progress,
            interaction_updated_at: snap.interaction_updated_at,
            hlc: snap.hlc,
        }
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
pub const fn hlc_compute_max_allowed_wall(phys_ms: i64) -> i64 {
    compute_max_allowed_wall(phys_ms)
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
pub fn hlc_clamp_for_drift(ts: FfiHlcTimestamp, now_ms: i64) -> FfiHlcTimestamp {
    let core_ts = HlcTimestamp { wall_ms: ts.wall_ms, counter: ts.counter, node_id: ts.node_id };
    core_ts.clamp_for_drift(now_ms).into()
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
    raw_iso.and_then(|iso| clamp_incoming_timestamp_iso(&iso, now_ms))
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
pub fn hrw_rendezvous_uniform_unit(peer_id: String, feed_url: String, epoch: i64) -> f64 {
    rendezvous_uniform_unit(&peer_id, &feed_url, epoch)
}

#[uniffi::export]
#[must_use]
pub fn hrw_feed_phase_offset_secs(feed_url: String, poll_interval_mins: i32) -> i64 {
    feed_phase_offset_secs(&feed_url, i64::from(poll_interval_mins))
}

#[uniffi::export]
#[must_use]
pub const fn hrw_next_phase_slot_at_or_after(
    earliest_epoch_secs: i64,
    phase_offset_secs: i64,
    interval_secs: i64,
) -> i64 {
    next_phase_slot_at_or_after(earliest_epoch_secs, phase_offset_secs, interval_secs)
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
    let core_peer = PeerNodeEpoch::from(peer);
    effective_peer_weight_epoch(
        &core_peer,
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
    let core_peers: Vec<PeerNodeEpoch> =
        active_peers.into_iter().map(PeerNodeEpoch::from).collect();
    let boost = local_boost_peer_id.as_deref().map(|id| (id, local_boost_factor));
    select_feed_poller_epoch(
        &core_peers,
        &feed_url,
        i64::from(poll_interval_mins),
        now_epoch_secs,
        last_polled_by.as_deref(),
        last_error.as_deref(),
        last_error_by.as_deref(),
        boost,
    )
}

#[uniffi::export]
#[must_use]
pub fn hrw_is_feed_due_or_rescue(
    local_peer_id: String,
    source: FfiPollableSource,
    now_epoch_secs: i64,
) -> bool {
    let core_source = FeedPollStateEpoch::from(source);
    is_feed_due_or_rescue_epoch(&local_peer_id, &core_source, now_epoch_secs)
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
    let core_peers: Vec<PeerNodeEpoch> =
        active_peers.into_iter().map(PeerNodeEpoch::from).collect();
    let core_source = FeedPollStateEpoch::from(source);
    should_peer_poll_feed_epoch(
        &local_peer_id,
        &core_peers,
        &core_source,
        now_epoch_secs,
        force_local_for_non_public,
    )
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
pub const fn crdt_clamp_progress(raw: f64) -> f64 {
    clamp_progress(raw)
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
pub fn crdt_join_inbox_state(a: String, b: String) -> String {
    let sa = InboxState::parse_or(Some(&a), InboxState::None);
    let sb = InboxState::parse_or(Some(&b), InboxState::None);
    join_inbox_state(sa, sb).as_str().to_owned()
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

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_board_item_state(
    existing: Option<FfiBoardItemStateSnapshot>,
    incoming: FfiBoardItemStateSnapshot,
    now_ms: i64,
) -> FfiBoardItemStateSnapshot {
    let ex_core = existing.map(BoardItemStateIsoSnapshot::from);
    let inc_core = BoardItemStateIsoSnapshot::from(incoming);
    resolve_merged_board_item_state_iso(ex_core.as_ref(), &inc_core, now_ms).into()
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_entry_state(
    existing: Option<FfiEntryStateSnapshot>,
    incoming: FfiEntryStateSnapshot,
    now_ms: i64,
) -> FfiEntryStateSnapshot {
    let ex_core = existing.map(|snap| snap.into_core(InboxState::None));
    let inc_core = incoming.into_core(InboxState::Unread);
    resolve_merged_entry_state_iso(ex_core.as_ref(), &inc_core, now_ms).into()
}

#[uniffi::export]
#[must_use]
pub fn crdt_merge_entry_state_for_duplicate_fold(
    canonical: Option<FfiEntryStateSnapshot>,
    duplicate: FfiEntryStateSnapshot,
) -> FfiEntryStateSnapshot {
    let canon_core = canonical.map(|snap| snap.into_core(InboxState::None));
    let dup_core = duplicate.into_core(InboxState::None);
    merge_entry_state_for_duplicate_fold_iso(canon_core.as_ref(), &dup_core).into()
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
        assert_eq!(witnessed.wall_ms, hlc_compute_max_allowed_wall(now_ms));

        assert_eq!(hrw_normalize_consecutive_failures(None, 5), 0);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 0), 1);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 50), 20);
        assert!((hrw_compute_throughput_weight(-1, 10, 1.0) - 1.0).abs() <= 1e-12);

        let peers = vec![
            FfiPeerNode {
                peer_id: s("server"),
                device_name: s("Server"),
                network_tier: s("wifi"),
                weight: 1.0,
                last_seen_epoch_secs: Some(1_700_000_000),
            },
            FfiPeerNode {
                peer_id: s("android-1"),
                device_name: s("Pixel"),
                network_tier: s("wifi"),
                weight: 1.0,
                last_seen_epoch_secs: Some(1_700_000_000),
            },
        ];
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
        assert!(crdt_should_incoming_win_hlc(enc1.clone(), Some(enc1.clone()), false));
        assert!((crdt_clamp_progress(f64::NAN) - 0.0).abs() <= f64::EPSILON);
        assert!((crdt_clamp_progress(1.5) - 1.0).abs() <= f64::EPSILON);
        assert_eq!(crdt_join_inbox_state(s("unread"), s("dismissed")), "dismissed");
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

        let board_a = FfiBoardItemStateSnapshot {
            seen_at: Some(s("2026-06-15T11:05:00Z")),
            dismissed_at: None,
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:05:00Z"),
            hlc: enc1.clone(),
        };
        let board_b = FfiBoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(s("2026-06-15T11:08:00Z")),
            last_seen_in_snapshot_at: s("2026-06-15T11:00:00Z"),
            updated_at: s("2026-06-15T11:08:00Z"),
            hlc: enc1,
        };
        let merged =
            crdt_resolve_merged_board_item_state(Some(board_a), board_b, 1_781_524_800_000);
        assert_eq!(merged.seen_at.as_deref(), Some("2026-06-15T11:05:00Z"));
        assert_eq!(merged.dismissed_at.as_deref(), Some("2026-06-15T11:08:00Z"));
    }
}
