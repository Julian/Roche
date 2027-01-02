use std::collections::{HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    crdt::{
        BoardItemStateSnapshot, CollectionEntryMergeSnapshot, EditMergeAuthority,
        EntryBibliographicSnapshot, EntryStateSnapshot, EpubReadingPosition, FeedTitleMergeInput,
        FeedTitleMergeOutcome, GeneratorMergeSnapshot, MAX_SYNC_BOARD_SNAPSHOT_ITEMS,
        MAX_SYNC_BOARDS, MAX_SYNC_GENERATORS, MAX_SYNC_INLINE_HTML_BYTES, PollTelemetrySnapshot,
        ResolvedConsumptionLogId, canonicalize_comparison_ordering,
        clamp_entry_metadata_epub_position_hlc_str, extract_entry_edited_hlc,
        extract_epub_position, extract_user_edited_feed_settings, is_editable_ident_scheme,
        is_entry_user_edited, is_pure_inbox_record, is_reserved_sync_ident_scheme,
        merge_entry_metadata_json_str, merge_entry_state_for_duplicate_fold,
        normalize_incoming_board_item_state, normalize_incoming_entry_state, pick_richer_text,
        resolve_edit_merge_authority, resolve_incoming_consumption_log_id,
        resolve_merged_board_item_state, resolve_merged_collection_entry,
        resolve_merged_entry_fields, resolve_merged_entry_state, resolve_merged_feed_source_title,
        resolve_merged_poll_telemetry, resolve_winning_generator_state,
        rewrite_ordering_after_merge, should_incoming_win_hlc, stamp_entry_edited_hlc,
        stamp_user_edited_feed_settings, tombstone_beats_record,
        write_epub_position_into_metadata_json,
    },
    domain::{EntryKind, InboxState},
    fetch_error::{
        ArticleFetchError, clear_fetch_error_in_metadata_json,
        extract_fetch_error_from_metadata_json, set_fetch_error_in_metadata_json,
    },
    hlc::{
        HlcClock, HlcTimestamp, clamp_incoming_timestamp, clamp_incoming_upper_timestamp,
        compare_hlc, max_hlc, resolve_or_synthesize_hlc_ms,
    },
    hrw::{
        DEFAULT_ONLINE_PEER_WEIGHT, FeedPollState, NetworkTier, PeerNode,
        compute_throughput_weight, normalize_consecutive_failures,
        should_peer_poll_feed_with_policy, update_throughput_ewma,
    },
    identity::{
        canonicalize_and_digest_memberships as core_canonicalize_and_digest_memberships,
        parse_item_tombstone_natural_key,
    },
    url_guard::MAX_SYNC_URL_LEN,
};

use crate::{epoch_millis_to_utc, ordering_to_i32};

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiPeerNode {
    pub peer_id: String,
    pub device_name: String,
    pub network_tier: NetworkTier,
    pub weight: f64,
    pub last_seen_epoch_secs: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiPollableSource {
    pub url: String,
    pub poll_interval: i32,
    pub is_active: bool,
    pub last_polled_epoch_secs: Option<i64>,
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    pub last_error_by: Option<String>,
    pub consecutive_failures: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiMembershipPair {
    pub collection_id: String,
    pub entry_id: String,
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
    pub authority: EditMergeAuthority,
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiItemTombstoneIndex {
    pub det_id_to_natural_key: HashMap<String, String>,
    pub tombstoned_urls: Vec<String>,
}

fn epoch_secs_to_utc(secs: i64) -> UtcDateTime {
    let fallback = if secs < 0 { UtcDateTime::MIN } else { UtcDateTime::MAX };
    UtcDateTime::from_unix_secs(secs).unwrap_or(fallback)
}

fn to_core_board_item_snapshot(snap: FfiBoardItemStateSnapshot) -> BoardItemStateSnapshot {
    BoardItemStateSnapshot {
        seen_at: UtcDateTime::parse_rfc3339_opt(snap.seen_at.as_deref()),
        dismissed_at: UtcDateTime::parse_rfc3339_opt(snap.dismissed_at.as_deref()),
        last_seen_in_snapshot_at: UtcDateTime::parse_rfc3339_trimmed(
            &snap.last_seen_in_snapshot_at,
        )
        .unwrap_or(UtcDateTime::UNIX_EPOCH),
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at)
            .unwrap_or(UtcDateTime::UNIX_EPOCH),
        hlc: snap.hlc,
    }
}

fn from_core_board_item_snapshot(snap: BoardItemStateSnapshot) -> FfiBoardItemStateSnapshot {
    FfiBoardItemStateSnapshot {
        seen_at: snap.seen_at.map(UtcDateTime::to_rfc3339_z),
        dismissed_at: snap.dismissed_at.map(UtcDateTime::to_rfc3339_z),
        last_seen_in_snapshot_at: snap.last_seen_in_snapshot_at.to_rfc3339_z(),
        updated_at: snap.updated_at.to_rfc3339_z(),
        hlc: snap.hlc,
    }
}

fn to_core_entry_state(snap: FfiEntryStateSnapshot, fallback: InboxState) -> EntryStateSnapshot {
    EntryStateSnapshot {
        inbox_state: InboxState::parse_or(Some(&snap.inbox_state), fallback),
        read_at: UtcDateTime::parse_rfc3339_opt(snap.read_at.as_deref()),
        progress: snap.progress,
        interaction_updated_at: UtcDateTime::parse_rfc3339_opt(
            snap.interaction_updated_at.as_deref(),
        ),
        hlc: snap.hlc,
    }
}

fn from_core_entry_state(snap: EntryStateSnapshot) -> FfiEntryStateSnapshot {
    FfiEntryStateSnapshot {
        inbox_state: snap.inbox_state.as_str().to_owned(),
        read_at: snap.read_at.map(UtcDateTime::to_rfc3339_z),
        progress: snap.progress,
        interaction_updated_at: snap.interaction_updated_at.map(UtcDateTime::to_rfc3339_z),
        hlc: snap.hlc,
    }
}

fn to_core_entry_bibliographic(snap: FfiEntryBibliographicSnapshot) -> EntryBibliographicSnapshot {
    EntryBibliographicSnapshot {
        kind: EntryKind::parse_flexible(&snap.kind).unwrap_or(EntryKind::Article),
        title: snap.title,
        creators: snap.creators,
        url: snap.url,
        published_at: snap.published_at.as_deref().and_then(UtcDateTime::parse_rfc3339_or_ymd),
        release_year: snap.release_year,
        summary: snap.summary,
        thumbnail_url: snap.thumbnail_url,
        edited_hlc: snap.edited_hlc,
        hlc: snap.hlc,
    }
}

fn to_core_poll_telemetry(snap: FfiPollTelemetrySnapshot) -> PollTelemetrySnapshot {
    PollTelemetrySnapshot {
        last_polled_at: UtcDateTime::parse_rfc3339_opt(snap.last_polled_at.as_deref()),
        last_polled_by: snap.last_polled_by,
        last_error: snap.last_error,
        last_error_by: snap.last_error_by,
        consecutive_failures: i64::from(snap.consecutive_failures),
    }
}

fn from_core_poll_telemetry(snap: PollTelemetrySnapshot) -> FfiPollTelemetrySnapshot {
    FfiPollTelemetrySnapshot {
        last_polled_at: snap.last_polled_at.map(UtcDateTime::to_rfc3339_z),
        last_polled_by: snap.last_polled_by,
        last_error: snap.last_error,
        last_error_by: snap.last_error_by,
        consecutive_failures: i32::try_from(
            snap.consecutive_failures.clamp(0, i64::from(i32::MAX)),
        )
        .unwrap_or(0),
    }
}

fn to_core_generator(
    snap: FfiGeneratorMergeSnapshot,
    fallback_now: UtcDateTime,
) -> GeneratorMergeSnapshot {
    GeneratorMergeSnapshot {
        enabled: snap.enabled,
        current_entry_id: snap.current_entry_id,
        drawn_at: UtcDateTime::parse_rfc3339_opt(snap.drawn_at.as_deref()),
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

fn to_core_collection_entry(
    snap: FfiCollectionEntryMergeSnapshot,
    fallback_now: UtcDateTime,
) -> CollectionEntryMergeSnapshot {
    CollectionEntryMergeSnapshot {
        position: snap.position,
        added_at: UtcDateTime::parse_rfc3339_trimmed(&snap.added_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

// --- HLC Clock & Timestamps ---

#[uniffi::export]
#[must_use]
pub fn hlc_create(wall_ms: i64, counter: i32, raw_node_id: String) -> HlcTimestamp {
    let clamped_counter = u16::try_from(counter.clamp(0, i32::from(u16::MAX))).unwrap_or(0);
    HlcTimestamp::new(wall_ms, clamped_counter, raw_node_id)
}

#[uniffi::export]
#[must_use]
pub fn hlc_parse(raw: Option<String>) -> Option<HlcTimestamp> {
    raw.as_deref().and_then(HlcTimestamp::parse)
}

#[uniffi::export]
#[must_use]
pub fn hlc_encode(ts: HlcTimestamp) -> String {
    ts.encode()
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
pub fn hlc_witness_batch(
    last: Option<String>,
    node_id: String,
    remote_hlcs: Vec<String>,
    now_ms: i64,
) -> String {
    HlcClock::new(node_id, last.as_deref())
        .witness_batch(remote_hlcs.iter().map(String::as_str), now_ms)
        .encode()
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

fn clamp_incoming_iso(
    raw_iso: Option<&str>,
    now_ms: i64,
    clamp_fn: fn(UtcDateTime, UtcDateTime) -> UtcDateTime,
) -> Option<String> {
    let clean = raw_iso.map(str::trim).filter(|s| !s.is_empty())?;
    let Some(parsed_utc) = UtcDateTime::parse_sqlite_or_rfc3339(clean) else {
        return Some(clean.to_owned());
    };
    Some(clamp_fn(parsed_utc, epoch_millis_to_utc(now_ms)).to_rfc3339_z())
}

#[uniffi::export]
#[must_use]
pub fn hlc_clamp_incoming_timestamp_iso(raw_iso: Option<String>, now_ms: i64) -> Option<String> {
    clamp_incoming_iso(raw_iso.as_deref(), now_ms, clamp_incoming_timestamp)
}

#[uniffi::export]
#[must_use]
pub fn hlc_clamp_incoming_upper_timestamp_iso(
    raw_iso: Option<String>,
    now_ms: i64,
) -> Option<String> {
    clamp_incoming_iso(raw_iso.as_deref(), now_ms, clamp_incoming_upper_timestamp)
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
pub fn hrw_should_peer_poll(
    local_peer_id: String,
    active_peers: Vec<FfiPeerNode>,
    source: FfiPollableSource,
    now_epoch_secs: i64,
    force_local_for_non_public: bool,
) -> bool {
    let now = epoch_secs_to_utc(now_epoch_secs);
    let peers: Vec<PeerNode> = active_peers
        .into_iter()
        .map(|p| PeerNode {
            peer_id: p.peer_id,
            device_name: p.device_name,
            network_tier: p.network_tier,
            weight: p.weight,
            last_seen_at: epoch_secs_to_utc(p.last_seen_epoch_secs),
        })
        .collect();
    let core_source = FeedPollState {
        url: source.url,
        poll_interval: i64::from(source.poll_interval),
        is_active: source.is_active,
        last_polled: source.last_polled_epoch_secs.map(epoch_secs_to_utc),
        last_polled_by: source.last_polled_by,
        last_error: source.last_error,
        last_error_by: source.last_error_by,
        consecutive_failures: i64::from(source.consecutive_failures),
    };
    should_peer_poll_feed_with_policy(
        &local_peer_id,
        &peers,
        &core_source,
        now,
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
pub fn crdt_normalize_inbox_state(raw: Option<String>, fallback: String) -> String {
    let fb = InboxState::parse_or(Some(&fallback), InboxState::None);
    InboxState::parse_or(raw.as_deref(), fb).as_str().to_owned()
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
    let now = epoch_millis_to_utc(now_ms);
    let inc_core = to_core_board_item_snapshot(incoming);
    let merged = existing.map_or_else(
        || normalize_incoming_board_item_state(&inc_core, now),
        |ex| resolve_merged_board_item_state(&to_core_board_item_snapshot(ex), &inc_core, now),
    );
    from_core_board_item_snapshot(merged)
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_entry_state(
    existing: Option<FfiEntryStateSnapshot>,
    incoming: FfiEntryStateSnapshot,
    now_ms: i64,
) -> FfiEntryStateSnapshot {
    let now = epoch_millis_to_utc(now_ms);
    let inc_snap = to_core_entry_state(incoming, InboxState::Unread);
    let merged = existing.map_or_else(
        || normalize_incoming_entry_state(&inc_snap, now),
        |ex| resolve_merged_entry_state(&to_core_entry_state(ex, InboxState::None), &inc_snap, now),
    );
    from_core_entry_state(merged)
}

#[uniffi::export]
#[must_use]
pub fn crdt_merge_entry_state_for_duplicate_fold(
    canonical: Option<FfiEntryStateSnapshot>,
    duplicate: FfiEntryStateSnapshot,
) -> FfiEntryStateSnapshot {
    let merged_hlc = canonical
        .as_ref()
        .map_or_else(|| duplicate.hlc.clone(), |c| max_hlc(&c.hlc, &duplicate.hlc).to_owned());
    let canon_snap = canonical.map(|c| to_core_entry_state(c, InboxState::None));
    let dup_snap = to_core_entry_state(duplicate, InboxState::None);
    let (inbox_state, read_at, progress, interaction_updated_at) =
        merge_entry_state_for_duplicate_fold(canon_snap.as_ref(), &dup_snap);
    from_core_entry_state(EntryStateSnapshot {
        inbox_state,
        read_at,
        progress,
        interaction_updated_at,
        hlc: merged_hlc,
    })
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
pub fn metadata_extract_user_edited_feed_settings(metadata_json: String) -> Vec<String> {
    extract_user_edited_feed_settings(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_stamp_user_edited_feed_settings(
    metadata_json: Option<String>,
    fields: Vec<String>,
) -> String {
    let base = metadata_json.as_deref().unwrap_or("{}");
    let refs: Vec<&str> = fields.iter().map(String::as_str).collect();
    stamp_user_edited_feed_settings(base, &refs)
}

#[uniffi::export]
#[must_use]
pub fn metadata_extract_fetch_error(metadata_json: String) -> Option<ArticleFetchError> {
    extract_fetch_error_from_metadata_json(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_set_fetch_error(metadata_json: Option<String>, error: ArticleFetchError) -> String {
    let base = metadata_json.as_deref().unwrap_or("{}");
    set_fetch_error_in_metadata_json(base, &error)
}

#[uniffi::export]
#[must_use]
pub fn metadata_clear_fetch_error(metadata_json: Option<String>) -> String {
    let base = metadata_json.as_deref().unwrap_or("{}");
    clear_fetch_error_in_metadata_json(base).0
}

#[uniffi::export]
#[must_use]
pub fn metadata_merge_entry_json(
    existing_json: String,
    incoming_json: Option<String>,
    incoming_wins: bool,
) -> String {
    merge_entry_metadata_json_str(&existing_json, incoming_json.as_deref(), incoming_wins)
}

#[uniffi::export]
#[must_use]
pub fn metadata_extract_epub_position(metadata_json: String) -> Option<EpubReadingPosition> {
    extract_epub_position(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_write_epub_position(
    metadata_json: Option<String>,
    pos: EpubReadingPosition,
    hlc: String,
) -> Option<String> {
    let base = metadata_json.as_deref().unwrap_or("{}");
    write_epub_position_into_metadata_json(base, &pos, &hlc)
}

#[uniffi::export]
#[must_use]
pub fn metadata_clamp_epub_position_hlc(
    metadata_json: Option<String>,
    fallback_hlc: String,
    now_ms: i64,
    peer_id: String,
) -> Option<String> {
    let raw = metadata_json?;
    clamp_entry_metadata_epub_position_hlc_str(
        &raw,
        &fallback_hlc,
        epoch_millis_to_utc(now_ms),
        &peer_id,
    )
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_edit_merge_authority(
    existing_edited_hlc: Option<String>,
    incoming_edited_hlc: Option<String>,
) -> EditMergeAuthority {
    resolve_edit_merge_authority(existing_edited_hlc.as_deref(), incoming_edited_hlc.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_entry_fields(
    existing: FfiEntryBibliographicSnapshot,
    incoming: FfiEntryBibliographicSnapshot,
    now_ms: i64,
    local_dirty: bool,
) -> FfiMergedEntryFields {
    let merged = resolve_merged_entry_fields(
        &to_core_entry_bibliographic(existing),
        &to_core_entry_bibliographic(incoming),
        epoch_millis_to_utc(now_ms),
        local_dirty,
    );
    FfiMergedEntryFields {
        authority: merged.authority,
        kind: merged.kind.as_str().to_owned(),
        title: merged.title,
        creators: merged.creators,
        url: merged.url,
        published_at: merged.published_at.map(UtcDateTime::to_rfc3339_z),
        release_year: merged.release_year,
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
    from_core_poll_telemetry(to_core_poll_telemetry(snapshot).normalized())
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
    from_core_poll_telemetry(resolve_merged_poll_telemetry(
        &to_core_poll_telemetry(existing),
        &to_core_poll_telemetry(incoming),
        epoch_millis_to_utc(now_ms),
        config_wins,
        url_changed,
        unarchived,
    ))
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_merged_feed_source_title(input: FeedTitleMergeInput) -> FeedTitleMergeOutcome {
    resolve_merged_feed_source_title(&input)
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_incoming_consumption_log_id(
    raw_log_id: String,
    raw_entry_id: String,
    resolved_entry_id: String,
    ts_ms: i64,
    status: String,
) -> ResolvedConsumptionLogId {
    resolve_incoming_consumption_log_id(
        &raw_log_id,
        &raw_entry_id,
        &resolved_entry_id,
        ts_ms,
        &status,
    )
}

#[uniffi::export]
#[must_use]
pub fn crdt_resolve_winning_generator_state(
    existing: Option<FfiGeneratorMergeSnapshot>,
    incoming: FfiGeneratorMergeSnapshot,
    now_ms: i64,
) -> FfiGeneratorMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let ex_core = existing.map(|ex| to_core_generator(ex, now));
    let inc_core = to_core_generator(incoming, now);
    let outcome = resolve_winning_generator_state(ex_core.as_ref(), &inc_core, now);
    FfiGeneratorMergeOutcome {
        state: FfiGeneratorMergeSnapshot {
            enabled: outcome.state.enabled,
            current_entry_id: outcome.state.current_entry_id,
            drawn_at: outcome.state.drawn_at.map(UtcDateTime::to_rfc3339_z),
            updated_at: outcome.state.updated_at.to_rfc3339_z(),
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
    let ex_core = existing.map(|ex| to_core_collection_entry(ex, now));
    let inc_core = to_core_collection_entry(incoming, now);
    let outcome = resolve_merged_collection_entry(ex_core.as_ref(), &inc_core, now);
    FfiCollectionEntryMergeOutcome {
        state: FfiCollectionEntryMergeSnapshot {
            position: outcome.state.position,
            added_at: outcome.state.added_at.to_rfc3339_z(),
            hlc: outcome.state.hlc,
        },
        changed: outcome.changed,
    }
}

#[uniffi::export]
#[must_use]
#[expect(clippy::implicit_hasher)]
pub fn crdt_canonicalize_comparison_orderings_batch(
    orderings: Vec<Vec<Vec<String>>>,
    redirects: HashMap<String, String>,
) -> Vec<Vec<Vec<String>>> {
    orderings
        .iter()
        .map(|ordering| canonicalize_comparison_ordering(ordering, &redirects))
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn crdt_build_item_tombstone_index(item_keys: Vec<String>) -> FfiItemTombstoneIndex {
    let mut det_id_to_natural_key = HashMap::with_capacity(item_keys.len());
    let mut seen_urls = HashSet::with_capacity(item_keys.len());
    let mut tombstoned_urls = Vec::with_capacity(item_keys.len());

    for nat_key in item_keys {
        let Some(parsed) = parse_item_tombstone_natural_key(&nat_key) else {
            continue;
        };
        if parsed.has_non_empty_item && seen_urls.insert(parsed.item_url.clone()) {
            tombstoned_urls.push(parsed.item_url);
        }
        if let Some(det_id) = parsed.deterministic_id {
            det_id_to_natural_key.insert(det_id, nat_key);
        }
    }

    FfiItemTombstoneIndex { det_id_to_natural_key, tombstoned_urls }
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
#[expect(clippy::unwrap_used)]
mod tests {
    use roche_core::identity::{canonicalize_sync_url, deterministic_item_id};

    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_hlc_hrw_and_crdt_roundtrip() {
        let now_ms = 1_750_000_000_000_i64;
        let enc1 = hlc_witness_batch(None, s("android 1!"), vec![], now_ms);
        let t1 = hlc_parse(Some(enc1.clone())).unwrap();
        assert_eq!(t1.node_id, "android1");
        assert_eq!(t1.wall_ms, now_ms);
        assert_eq!(t1.counter, 0);
        assert_eq!(hlc_encode(t1), enc1);

        let enc2 = hlc_witness_batch(Some(enc1.clone()), s("android 1!"), vec![], now_ms);
        let t2 = hlc_parse(Some(enc2.clone())).unwrap();
        assert_eq!(t2.counter, 1);
        assert_eq!(hlc_compare(Some(enc1.clone()), Some(enc2.clone())), -1);
        assert_eq!(hlc_max(Some(enc1.clone()), Some(enc2.clone())), enc2);

        let remote_future = hlc_encode(hlc_create(now_ms + 99_999_999, 7, s("server")));
        let witnessed_enc =
            hlc_witness_batch(Some(enc2.clone()), s("android1"), vec![remote_future], now_ms);
        let witnessed = hlc_parse(Some(witnessed_enc)).unwrap();
        assert_eq!(witnessed.wall_ms, now_ms + roche_core::hlc::MAX_CLOCK_DRIFT_MS);

        assert_eq!(hrw_normalize_consecutive_failures(None, 5), 0);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 0), 1);
        assert_eq!(hrw_normalize_consecutive_failures(Some(s("timeout")), 50), 20);
        assert!((hrw_compute_throughput_weight(-1, 10, 1.0) - 1.0).abs() <= 1e-12);

        let now_secs = 1_700_000_000_i64;
        let peers = vec![
            FfiPeerNode {
                peer_id: s("server"),
                device_name: s("Server"),
                network_tier: NetworkTier::Wired,
                weight: 10.0,
                last_seen_epoch_secs: now_secs,
            },
            FfiPeerNode {
                peer_id: s("android-1"),
                device_name: s("Pixel"),
                network_tier: NetworkTier::Wifi,
                weight: 0.2,
                last_seen_epoch_secs: now_secs,
            },
        ];
        let lan_source = FfiPollableSource {
            url: s("http://192.168.1.50/rss.xml"),
            poll_interval: 30,
            is_active: true,
            last_polled_epoch_secs: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
        assert!(hrw_should_peer_poll(s("android-1"), peers, lan_source, now_secs, true));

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
    fn ffi_hrw_should_peer_poll_handles_extreme_epoch_secs() {
        // Extreme / out-of-range epoch seconds (`i64::MIN`, `i64::MAX`, 5-digit year 10000+,
        // negative pre-1970 timestamps) must remain infallible across non-throwing FFI.
        let extreme_peers = vec![
            FfiPeerNode {
                peer_id: s("server"),
                device_name: s("Server"),
                network_tier: NetworkTier::Wired,
                weight: 1.0,
                last_seen_epoch_secs: i64::MAX,
            },
            FfiPeerNode {
                peer_id: s("android-1"),
                device_name: s("Pixel"),
                network_tier: NetworkTier::Wifi,
                weight: 1.0,
                last_seen_epoch_secs: 253_402_300_800, // +10000-01-01T00:00:00Z
            },
        ];
        let extreme_source = FfiPollableSource {
            url: s("https://example.com/rss.xml"),
            poll_interval: 30,
            is_active: true,
            last_polled_epoch_secs: Some(i64::MIN),
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
        let _ = hrw_should_peer_poll(
            s("android-1"),
            extreme_peers.clone(),
            extreme_source.clone(),
            253_402_300_800,
            true,
        );
        let _ = hrw_should_peer_poll(s("android-1"), extreme_peers, extreme_source, i64::MIN, true);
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
        assert!(
            merged_meta.contains(r#""want_notes":"read next""#),
            "unexpected merged metadata: {merged_meta}"
        );
        assert_eq!(metadata_merge_entry_json(s("  "), None, true), "{}");

        let stamped_settings = metadata_stamp_user_edited_feed_settings(
            None,
            vec![s("volume_boost"), s("auto_download_episodes"), s("invalid_key")],
        );
        assert_eq!(
            metadata_extract_user_edited_feed_settings(stamped_settings.clone()),
            vec![s("auto_download_episodes"), s("volume_boost")]
        );
        let merged_settings = metadata_merge_entry_json(
            stamped_settings,
            Some(s(r#"{"user_edited_feed_settings":["skip_intro_secs"]}"#)),
            false,
        );
        assert_eq!(
            metadata_extract_user_edited_feed_settings(merged_settings),
            vec![s("auto_download_episodes"), s("skip_intro_secs"), s("volume_boost")]
        );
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
            Some("1970-01-01T00:00:00Z")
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
            Some("1970-01-01T00:00:00Z")
        );
    }

    #[test]
    fn ffi_iso_crdt_wrappers_emit_canonical_utc_and_fold() {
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
        assert_eq!(merged_entry.read_at.as_deref(), Some("2026-06-15T11:55:00Z"));

        let folded = crdt_merge_entry_state_for_duplicate_fold(Some(ex_entry), inc_entry);
        assert_eq!(folded.inbox_state, "dismissed");
        assert_eq!(folded.read_at.as_deref(), Some("2026-06-15T11:50:00Z"));
        assert_eq!(folded.interaction_updated_at.as_deref(), Some("2026-06-15T11:55:00Z"));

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
        assert_eq!(fresh_bad.seen_at, None);
        assert_eq!(fresh_bad.dismissed_at, None);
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
    fn ffi_crdt_and_upper_timestamp_exports_roundtrip() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
        assert_eq!(
            hlc_clamp_incoming_upper_timestamp_iso(Some(s("1920-05-01T00:00:00Z")), now_ms)
                .as_deref(),
            Some("1920-05-01T00:00:00Z")
        );
        assert_eq!(
            hlc_clamp_incoming_upper_timestamp_iso(Some(s("2099-01-01T00:00:00Z")), now_ms)
                .as_deref(),
            Some("2026-06-01T13:00:00Z")
        );
        assert_eq!(hlc_clamp_incoming_upper_timestamp_iso(Some(s("  ")), now_ms), None);
        assert_eq!(hlc_clamp_incoming_upper_timestamp_iso(None, now_ms), None);

        assert_eq!(
            crdt_resolve_edit_merge_authority(
                Some(s("001780315200000-0001-a")),
                Some(s("001780316000000-0000-b")),
            ),
            EditMergeAuthority::IncomingEdit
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
        assert_eq!(merged_entry.published_at.as_deref(), Some("2025-05-01T00:00:00Z"));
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
        let title_out = crdt_resolve_merged_feed_source_title(FeedTitleMergeInput {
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
            crdt_canonicalize_comparison_orderings_batch(
                vec![vec![vec![s(" dup "), s("b")], vec![s("canon")]]],
                HashMap::from([(s("dup"), s("canon"))]),
            ),
            vec![vec![vec![s("canon"), s("b")]]]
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
    fn ffi_date_only_published_at_clamping_and_release_year_derivation() {
        let now_ms = 1_780_315_200_000_i64; // 2026-06-01T12:00:00Z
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
        assert_eq!(res_valid.published_at.as_deref(), Some("2025-05-01T00:00:00Z"));
        assert_eq!(res_valid.release_year, Some(2025));

        let future_date_edit = FfiEntryBibliographicSnapshot {
            published_at: Some(s("2099-05-01")),
            edited_hlc: Some(s("001780316000000-0000-b")),
            hlc: s("001780316000000-0000-b"),
            ..base.clone()
        };
        let res_clamped =
            crdt_resolve_merged_entry_fields(base.clone(), future_date_edit, now_ms, true);
        assert_eq!(res_clamped.published_at.as_deref(), Some("2026-06-01T13:00:00Z"));
        assert_eq!(res_clamped.release_year, Some(2026));

        let invalid_date_edit = FfiEntryBibliographicSnapshot {
            published_at: Some(s("20250501")),
            edited_hlc: Some(s("001780316000000-0000-b")),
            hlc: s("001780316000000-0000-b"),
            ..base.clone()
        };
        let res_invalid = crdt_resolve_merged_entry_fields(base, invalid_date_edit, now_ms, true);
        assert_eq!(res_invalid.published_at, None);
        assert_eq!(res_invalid.release_year, None);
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

    fn hlc_str(wall_ms: i64, counter: i32, node_id: &str) -> String {
        hlc_encode(hlc_create(wall_ms, counter, s(node_id)))
    }

    fn max_clamped_single_witness_in_tx(
        last: Option<&str>,
        node_id: &str,
        remote_hlcs: &[String],
        now_ms: i64,
    ) -> String {
        let max_allowed = now_ms
            .clamp(0, roche_core::hlc::MAX_HLC_WALL_MS)
            .saturating_add(roche_core::hlc::MAX_CLOCK_DRIFT_MS)
            .min(roche_core::hlc::MAX_HLC_WALL_MS);
        let mut max_remote: Option<HlcTimestamp> = None;
        for raw in remote_hlcs {
            if let Some(parsed) = hlc_parse(Some(raw.clone())) {
                let clamped = if parsed.wall_ms > max_allowed {
                    HlcTimestamp::new(max_allowed, 0, String::new())
                } else {
                    HlcTimestamp::new(parsed.wall_ms, parsed.counter, String::new())
                };
                if max_remote.as_ref().is_none_or(|cur| {
                    (clamped.wall_ms, clamped.counter) > (cur.wall_ms, cur.counter)
                }) {
                    max_remote = Some(clamped);
                }
            }
        }
        let mut clock = HlcClock::new(node_id, last);
        let next = if let Some(remote) = max_remote {
            clock.witness(&remote, now_ms)
        } else {
            clock.tick(now_ms)
        };
        hlc_encode(next)
    }

    #[test]
    fn ffi_hlc_witness_batch_matches_single_item_and_edge_cases() {
        let now_ms = 1_750_000_000_000_i64;
        let max_drift = roche_core::hlc::MAX_CLOCK_DRIFT_MS;
        let existing_at_now = hlc_str(now_ms, 0, "android1");
        let ahead_ms = now_ms + 5_000;
        let far_future = hlc_str(now_ms + max_drift + 60_000, 9, "server");
        let max_counter_remote = hlc_str(ahead_ms, i32::from(u16::MAX), "overflow");
        let existing_ahead = hlc_str(now_ms + 10_000, 3, "android1");

        let cases = [
            (None, "android 1!", vec![], "empty remotes with None last"),
            (Some(""), "android 1!", vec![], "empty string last"),
            (Some("not-an-hlc"), "android 1!", vec![], "malformed last"),
            (Some(existing_at_now.as_str()), "android1", vec![], "empty remotes ticks existing"),
            (
                Some(existing_at_now.as_str()),
                "android1",
                vec![String::new(), s("   "), s("bad"), s("001750000000000-zzzz-peer")],
                "all-invalid remotes fall back to tick",
            ),
            (
                None,
                "android1",
                vec![hlc_str(now_ms - 10_000, 4, "server")],
                "past remote advances to now_ms",
            ),
            (None, "android1", vec![far_future.clone()], "far-future remote clamped to max drift"),
            (
                Some(existing_at_now.as_str()),
                "android 1!",
                vec![
                    hlc_str(ahead_ms, 0, "peer-a"),
                    String::new(),
                    hlc_str(ahead_ms, 0, "peer-b"),
                    s("garbage"),
                    hlc_str(ahead_ms, 5, "peer-c"),
                    hlc_str(ahead_ms - 1_000, 99, "peer-d"),
                ],
                "multiple remotes at identical max physical time advance counter in order",
            ),
            (
                Some(existing_ahead.as_str()),
                "android1",
                vec![hlc_str(now_ms, 0, "srv"), hlc_str(now_ms + 10_000, 2, "srv2")],
                "last ahead of all remotes keeps advancing counter",
            ),
            (
                Some(far_future.as_str()),
                "android1",
                vec![hlc_str(now_ms, 0, "srv")],
                "last beyond drift clamped during witness",
            ),
            (
                None,
                "android1",
                vec![max_counter_remote, hlc_str(ahead_ms, 0, "peer-e")],
                "u16::MAX counter overflow advances wall_ms",
            ),
        ];

        for (last, node_id, remotes, label) in cases {
            let expected = max_clamped_single_witness_in_tx(last, node_id, &remotes, now_ms);
            let actual = hlc_witness_batch(last.map(str::to_owned), s(node_id), remotes, now_ms);
            assert_eq!(actual, expected, "case={label}");
        }
    }

    #[test]
    fn ffi_hlc_witness_batch_encoded_invariants() {
        let now_ms = 1_750_000_000_000_i64;
        let max_drift = roche_core::hlc::MAX_CLOCK_DRIFT_MS;
        let existing_at_now = hlc_str(now_ms, 0, "android1");
        let ahead_ms = now_ms + 5_000;
        let max_allowed = now_ms + max_drift;

        assert_eq!(
            hlc_witness_batch(None, s("android 1!"), vec![], now_ms),
            format!("{now_ms:015}-0000-android1")
        );
        assert_eq!(
            hlc_witness_batch(Some(existing_at_now.clone()), s("android1"), vec![s("bad")], now_ms),
            format!("{now_ms:015}-0001-android1")
        );
        assert_eq!(
            hlc_witness_batch(
                None,
                s("android1"),
                vec![hlc_str(now_ms + max_drift + 60_000, 9, "server")],
                now_ms,
            ),
            format!("{max_allowed:015}-0001-android1")
        );
        assert_eq!(
            hlc_witness_batch(
                Some(existing_at_now.clone()),
                s("android 1!"),
                vec![
                    hlc_str(ahead_ms, 0, "peer-a"),
                    hlc_str(ahead_ms, 0, "peer-b"),
                    hlc_str(ahead_ms, 5, "peer-c"),
                    hlc_str(ahead_ms - 1_000, 99, "peer-d"),
                ],
                now_ms,
            ),
            format!("{ahead_ms:015}-0006-android1")
        );
        let mut huge_batch = vec![hlc_str(ahead_ms, 5, "server")];
        for offset in 1..=5_000_i64 {
            huge_batch.push(hlc_str(ahead_ms - offset, 99, "hist"));
        }
        assert_eq!(
            hlc_witness_batch(Some(existing_at_now), s("android1"), huge_batch, now_ms),
            format!("{ahead_ms:015}-0006-android1")
        );
    }

    fn reference_item_tombstone_index(keys: &[String]) -> FfiItemTombstoneIndex {
        let mut det_id_to_natural_key = HashMap::new();
        let mut tombstoned_urls = Vec::new();
        let mut seen_urls = HashSet::new();
        for nat_key in keys {
            let parts: Vec<&str> = nat_key.split('\0').collect();
            if parts.len() == 2 {
                let canon_feed = (parts[0] != "manual").then(|| canonicalize_sync_url(parts[0]));
                let canon_item = canonicalize_sync_url(parts[1]);
                det_id_to_natural_key.insert(
                    deterministic_item_id(canon_feed.as_deref(), &canon_item),
                    nat_key.clone(),
                );
            }
            if let Some(sep) = nat_key.find('\0')
                && sep + 1 < nat_key.len()
            {
                let url = canonicalize_sync_url(&nat_key[sep + 1..]);
                if seen_urls.insert(url.clone()) {
                    tombstoned_urls.push(url);
                }
            }
        }
        FfiItemTombstoneIndex { det_id_to_natural_key, tombstoned_urls }
    }

    #[test]
    fn ffi_crdt_build_item_tombstone_index_matches_kotlin_semantics() {
        assert_eq!(
            crdt_build_item_tombstone_index(vec![]),
            FfiItemTombstoneIndex {
                det_id_to_natural_key: HashMap::new(),
                tombstoned_urls: vec![]
            }
        );

        let trailing_nul = crdt_build_item_tombstone_index(vec![s("manual\0")]);
        assert_eq!(
            trailing_nul.det_id_to_natural_key.get(&deterministic_item_id(None, "")),
            Some(&s("manual\0"))
        );
        assert_eq!(trailing_nul.tombstoned_urls, Vec::<String>::new());

        let keys = vec![
            s("manual\0HTTPS://Example.COM:443/post"),
            s("HTTPS://Feed.Example.COM/rss.xml\0https://example.com/post"),
            s("https://feed2.example.com/atom.xml\0https://example.com/second"),
            s("\0https://example.com/empty-feed"),
            s("manual\0"),
            s("https://feed.example.com/rss.xml\0"),
            s("manual\0   "),
            s("550e8400-e29b-41d4-a716-446655440000"),
            String::new(),
            s("https://feed.example.com/rss\0https://example.com/extra\0tail"),
            s("manual\0HTTPS://EXAMPLE.COM/dup"),
            s("manual\0https://example.com/dup"),
        ];

        let expected = reference_item_tombstone_index(&keys);
        let index = crdt_build_item_tombstone_index(keys);
        assert_eq!(index, expected);

        assert_eq!(
            index
                .det_id_to_natural_key
                .get(&deterministic_item_id(None, "https://example.com/post")),
            Some(&s("manual\0HTTPS://Example.COM:443/post"))
        );
        assert_eq!(
            index.det_id_to_natural_key.get(&deterministic_item_id(
                Some("https://feed.example.com/rss.xml"),
                "https://example.com/post",
            )),
            Some(&s("HTTPS://Feed.Example.COM/rss.xml\0https://example.com/post"))
        );
        assert_eq!(
            index
                .det_id_to_natural_key
                .get(&deterministic_item_id(None, "https://example.com/dup")),
            Some(&s("manual\0https://example.com/dup"))
        );
        assert_eq!(
            index
                .det_id_to_natural_key
                .get(&deterministic_item_id(None, "https://example.com/empty-feed")),
            Some(&s("\0https://example.com/empty-feed"))
        );
        assert_eq!(
            index.tombstoned_urls,
            vec![
                s("https://example.com/post"),
                s("https://example.com/second"),
                s("https://example.com/empty-feed"),
                String::new(),
                s("https://example.com/extra%00tail"),
                s("https://example.com/dup"),
            ]
        );
    }

    #[test]
    fn ffi_crdt_canonicalize_comparison_orderings_batch_matches_single_item() {
        let redirects =
            HashMap::from([(s("a"), s("b")), (s("b"), s("c")), (s("x"), s("y")), (s("y"), s("x"))]);

        assert_eq!(
            crdt_canonicalize_comparison_orderings_batch(vec![], redirects.clone()),
            Vec::<Vec<Vec<String>>>::new()
        );

        let orderings = vec![
            vec![],
            vec![vec![s("  "), s(" a ")], vec![s("")]],
            vec![vec![s("a"), s("d")], vec![s("b"), s("c")]],
            vec![vec![s("x"), s("y"), s("z")]],
            vec![vec![s(" keep "), s("keep")], vec![s("other")]],
        ];

        let expected: Vec<Vec<Vec<String>>> =
            orderings.iter().map(|ord| canonicalize_comparison_ordering(ord, &redirects)).collect();
        let actual = crdt_canonicalize_comparison_orderings_batch(orderings.clone(), redirects);
        assert_eq!(actual, expected);
        assert_eq!(actual[0], Vec::<Vec<String>>::new());
        assert_eq!(actual[1], vec![vec![s("c")]]);
        assert_eq!(actual[2], vec![vec![s("c"), s("d")]]);
        assert_eq!(actual[4], vec![vec![s("keep")], vec![s("other")]]);

        let expected_no_redirects: Vec<Vec<Vec<String>>> = orderings
            .iter()
            .map(|ord| canonicalize_comparison_ordering(ord, &HashMap::new()))
            .collect();
        let actual_no_redirects =
            crdt_canonicalize_comparison_orderings_batch(orderings, HashMap::new());
        assert_eq!(actual_no_redirects, expected_no_redirects);
        assert_eq!(actual_no_redirects[1], vec![vec![s("a")]]);
        assert_eq!(actual_no_redirects[4], vec![vec![s("keep")], vec![s("other")]]);
    }

    #[test]
    fn ffi_clamp_incoming_iso_clamps_and_canonicalizes_sqlite_and_rfc3339_timestamps() {
        // 2026-06-01T00:00:00Z
        let now_ms = 1_780_272_000_000_i64;

        // Space-separated SQLite UTC is canonicalized to RFC 3339 Z
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("2026-05-01 09:00:00")), now_ms).as_deref(),
            Some("2026-05-01T09:00:00Z")
        );
        // Fractional seconds & explicit offsets canonicalize cleanly
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("2026-05-01 09:00:00.500")), now_ms).as_deref(),
            Some("2026-05-01T09:00:00.500Z")
        );
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("2026-05-01T11:00:00+02:00")), now_ms)
                .as_deref(),
            Some("2026-05-01T09:00:00Z")
        );
        // Pre-1970 SQLite timestamp clamps to Unix epoch
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("1960-01-01 09:00:00")), now_ms).as_deref(),
            Some("1970-01-01T00:00:00Z")
        );
        // Far-future SQLite timestamp clamps to now + drift cap (not 2099!)
        let clamped_future =
            hlc_clamp_incoming_timestamp_iso(Some(s("2099-01-01 09:00:00")), now_ms).unwrap();
        assert!(clamped_future.starts_with("2026-06-01T") && clamped_future.ends_with('Z'));
        // Malformed timestamp passes through unchanged
        assert_eq!(
            hlc_clamp_incoming_timestamp_iso(Some(s("not-a-timestamp")), now_ms).as_deref(),
            Some("not-a-timestamp")
        );
    }

    #[test]
    fn ffi_metadata_epub_position_roundtrip_idempotency_and_hlc_clamp() {
        let now_ms = 1_780_272_000_000_i64;
        let hlc1 = s("001780272000000-0001-peer-a");
        let hlc2 = s("001780272001000-0001-peer-b");
        let pos1 = EpubReadingPosition {
            spine_index: 3,
            chapter_progress: 0.42,
            fragment: Some(s("#prose-ch3")),
            updated_hlc: None,
        };
        let written = metadata_write_epub_position(None, pos1.clone(), hlc1.clone())
            .expect("first write succeeds");
        let extracted = metadata_extract_epub_position(written.clone()).expect("extracts position");
        assert_eq!(extracted.spine_index, 3);
        assert!((extracted.chapter_progress - 0.42).abs() < 1e-9);
        assert_eq!(extracted.fragment.as_deref(), Some("prose-ch3"));
        assert_eq!(extracted.updated_hlc.as_deref(), Some(hlc1.as_str()));

        // Identical position at newer HLC is a no-op (`None`) so sync_seq does not churn.
        assert_eq!(metadata_write_epub_position(Some(written.clone()), pos1, hlc2), None);

        // Older HLC regression is rejected.
        let older_pos = EpubReadingPosition {
            spine_index: 1,
            chapter_progress: 0.1,
            fragment: None,
            updated_hlc: None,
        };
        assert_eq!(
            metadata_write_epub_position(
                Some(written),
                older_pos,
                s("001780271999000-0001-peer-a"),
            ),
            None
        );

        // Far-future rogue peer updated_hlc is drift-clamped near `now_ms`.
        let rogue_meta = s(
            r#"{"epub_position":{"spine_index":2,"chapter_progress":0.5,"updated_hlc":"009999999999999-0001-rogue"}}"#,
        );
        let clamped =
            metadata_clamp_epub_position_hlc(Some(rogue_meta), hlc1, now_ms, s("local-peer"))
                .expect("clamped json");
        let clamped_pos = metadata_extract_epub_position(clamped).expect("clamped position");
        assert_eq!(clamped_pos.spine_index, 2);
        let clamped_hlc = clamped_pos.updated_hlc.expect("clamped updated_hlc");
        assert!(
            hlc_compare(Some(clamped_hlc), Some(s("009999999999999-0001-rogue"))) < 0,
            "future-skewed updated_hlc must be clamped"
        );
        assert_eq!(metadata_extract_epub_position(s("{}")), None);
    }
}
