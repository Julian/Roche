use roche_core::UtcDateTime;
use roche_core::{
    boards::{BoardOrderMode, BoardSourceSpec, BoardType},
    hrw::{NetworkTier, PeerNode},
    identity::canonicalize_sync_url,
    rebroadcast::{RebroadcastCueStatus, RebroadcastLinkOrigin},
    rebroadcast_match::RebroadcastTier,
    simulcast::{EntryLinkOrigin, FeedLinkOrigin, LinkStatus},
};
use serde::{Deserialize, Serialize};
use url::Url;

use super::tombstones::SyncTombstone;
#[cfg(test)]
use crate::util::url_guard::parse_public_url;
use crate::{
    db::{
        CollectionRole, ConsumptionStatus, ContentType, EntryIdentifier, EntryKind, FeedType,
        InboxState, PollItemCandidate,
    },
    domain::{NewEpisodesAction, PodcastFeedSettings, VolumeBoost},
    util::{
        default_true,
        media_urls::{extract_arxiv_id, is_direct_audio_url, is_direct_video_url},
    },
};

pub use roche_core::crdt::MAX_SYNC_INLINE_HTML_BYTES;

pub const MAX_PEER_SYNC_PAGE_CHANGES: usize = 2_000;
pub const MAX_PEER_SYNC_PAGE_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_REPAIR_PAIRS: usize = 500;
pub const MAX_REPAIR_GENERATORS: usize = 200;
/// Explicit wire sentinel on [`SyncFeedSource::volume_boost`] distinguishing a modern peer that
/// explicitly reset a podcast back to Default (`NULL` in DB) from a legacy peer that omits the field.
pub const SYNC_VOLUME_BOOST_DEFAULT: &str = "default";

/// Tolerantly parses a peer-sync `volume_boost` wire string into an optional [`VolumeBoost`].
///
/// Both `"default"` and any unknown string normalize safely to `None` (inheriting the podcast default)
/// so unknown/future values can never violate SQLite `CHECK` constraints.
#[must_use]
pub fn parse_sync_volume_boost(raw: Option<&str>) -> Option<VolumeBoost> {
    let trimmed = raw?.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case(SYNC_VOLUME_BOOST_DEFAULT) {
        return None;
    }
    trimmed.parse::<VolumeBoost>().ok()
}

/// Formats a DB `Option<VolumeBoost>` into the explicit peer-sync wire string (`"default"` for `None`).
#[must_use]
pub const fn format_sync_volume_boost(value: Option<VolumeBoost>) -> &'static str {
    match value {
        Some(boost) => boost.as_str(),
        None => SYNC_VOLUME_BOOST_DEFAULT,
    }
}

/// Returns `true` if `id` carries the case-insensitive `"enclosure:"` media prefix.
#[must_use]
pub(super) fn is_enclosure_media_id(id: &str) -> bool {
    const PREFIX: &[u8] = b"enclosure:";
    id.as_bytes().get(..PREFIX.len()).is_some_and(|head| head.eq_ignore_ascii_case(PREFIX))
}

pub type InsertedItemCandidate = (String, PollItemCandidate);

const fn default_poll_interval() -> i64 {
    30
}

fn default_empty_json_object() -> String {
    "{}".to_owned()
}

#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct SyncEntryContent {
    #[serde(default)]
    pub content_type: ContentType,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content_html: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncEntryState {
    #[serde(default)]
    pub inbox_state: InboxState,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub read_at: Option<UtcDateTime>,
    #[serde(default)]
    pub progress: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub interaction_updated_at: Option<UtcDateTime>,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncCollectionSpec {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub slug: Option<String>,
    #[serde(default)]
    pub role: CollectionRole,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rule_json: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color: Option<String>,
}

impl SyncCollectionSpec {
    #[must_use]
    pub fn is_dynamic(&self) -> bool {
        self.rule_json.as_deref().is_some_and(|s| !s.trim().is_empty())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncFeedSource {
    pub feed_url: String,
    #[serde(default)]
    pub source_type: FeedType,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub feed_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub site_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    #[serde(default = "default_poll_interval")]
    pub poll_interval: i64,
    #[serde(default = "default_true")]
    pub is_active: bool,
    #[serde(default)]
    pub include_shorts: bool,
    #[serde(default)]
    pub fetch_full_content: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub show_in_inbox: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_download_episodes: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub custom_playback_speed: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub skip_intro_secs: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub skip_ending_secs: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub skip_silence: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub volume_boost: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub new_episodes_action: Option<NewEpisodesAction>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub include_filter: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exclude_filter: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub min_duration_secs: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_polled_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_polled_by: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error_by: Option<String>,
    #[serde(default)]
    pub consecutive_failures: i64,
    #[serde(default)]
    pub hlc: String,
}

impl Default for SyncFeedSource {
    fn default() -> Self {
        Self {
            feed_url: String::new(),
            source_type: FeedType::default(),
            feed_title: None,
            site_url: None,
            language: None,
            poll_interval: default_poll_interval(),
            is_active: default_true(),
            include_shorts: false,
            fetch_full_content: false,
            show_in_inbox: None,
            auto_download_episodes: None,
            custom_playback_speed: None,
            skip_intro_secs: None,
            skip_ending_secs: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration_secs: None,
            last_polled_at: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            hlc: String::new(),
        }
    }
}

impl SyncFeedSource {
    /// Returns `true` if the peer included any podcast settings field (distinguishing M1+ peers,
    /// which always emit non-nullable defaults, from legacy pre-M1 peers that omit all 9 fields).
    #[must_use]
    pub const fn has_podcast_settings(&self) -> bool {
        self.auto_download_episodes.is_some()
            || self.custom_playback_speed.is_some()
            || self.skip_intro_secs.is_some()
            || self.skip_ending_secs.is_some()
            || self.skip_silence.is_some()
            || self.new_episodes_action.is_some()
            || self.include_filter.is_some()
            || self.exclude_filter.is_some()
            || self.min_duration_secs.is_some()
    }

    /// Returns `true` if the peer explicitly sent a `volume_boost` wire value (`"default"` or a preset),
    /// distinguishing modern peers from legacy peers that omit `volume_boost`.
    #[must_use]
    pub const fn has_volume_boost(&self) -> bool {
        self.volume_boost.is_some()
    }

    #[must_use]
    pub fn sanitized_volume_boost(&self) -> Option<VolumeBoost> {
        parse_sync_volume_boost(self.volume_boost.as_deref())
    }

    #[must_use]
    pub fn sanitized_podcast_settings(&self) -> PodcastFeedSettings {
        PodcastFeedSettings {
            auto_download_episodes: self.auto_download_episodes.unwrap_or(false),
            custom_playback_speed: self.custom_playback_speed,
            skip_intro_secs: self.skip_intro_secs.unwrap_or(0),
            skip_ending_secs: self.skip_ending_secs.unwrap_or(0),
            skip_silence: self.skip_silence,
            volume_boost: self.sanitized_volume_boost(),
            new_episodes_action: self.new_episodes_action.unwrap_or_default(),
            include_filter: self.include_filter.clone().unwrap_or_default(),
            exclude_filter: self.exclude_filter.clone().unwrap_or_default(),
            min_duration_secs: self.min_duration_secs,
        }
        .sanitize_for_sync()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncEntryRecord {
    #[serde(default)]
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    #[serde(default)]
    pub creators: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub published_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub release_year: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub summary: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thumbnail_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub metadata: Option<serde_json::Value>,
    #[serde(default)]
    pub identifiers: Vec<EntryIdentifier>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub merged_into_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub created_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub updated_at: Option<UtcDateTime>,
    #[serde(default)]
    pub hlc: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub content: Option<SyncEntryContent>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub state: Option<SyncEntryState>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub collection_spec: Option<SyncCollectionSpec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub feed_source: Option<SyncFeedSource>,
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncCollectionEntryRecord {
    pub collection_id: String,
    pub entry_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub position: Option<f64>,
    pub added_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncCollectionGeneratorRecord {
    pub collection_id: String,
    pub enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub current_entry_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub drawn_at: Option<UtcDateTime>,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncConsumptionLogRecord {
    #[serde(default)]
    pub id: String,
    pub entry_id: String,
    pub ts: UtcDateTime,
    pub status: ConsumptionStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notes: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub created_at: Option<UtcDateTime>,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncComparisonRecord {
    #[serde(default)]
    pub id: String,
    pub ts: UtcDateTime,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scope_collection_id: Option<String>,
    pub ordering: Vec<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub created_at: Option<UtcDateTime>,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncBoardItemRecord {
    pub external_id: String,
    pub rank: i64,
    pub title: String,
    pub url: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub discussion_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub domain: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub published_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub score: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub comment_count: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub summary: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub self_text_html: Option<String>,
    #[serde(default = "default_empty_json_object")]
    pub metadata_json: String,
    pub fetched_at: UtcDateTime,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncBoardRecord {
    #[serde(default)]
    pub id: String,
    pub adapter_type: BoardType,
    pub source_key: String,
    pub source_url: String,
    #[serde(default = "default_empty_json_object")]
    pub source_config_json: String,
    pub title: String,
    #[serde(default)]
    pub order_mode: BoardOrderMode,
    #[serde(default = "default_poll_interval")]
    pub poll_interval: i64,
    #[serde(default = "default_true")]
    pub is_active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_polled_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_polled_by: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error_by: Option<String>,
    #[serde(default)]
    pub consecutive_failures: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot_fetched_at: Option<UtcDateTime>,
    #[serde(default)]
    pub snapshot_hlc: String,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot_items: Option<Vec<SyncBoardItemRecord>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncBoardItemStateRecord {
    pub board_id: String,
    pub external_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub seen_at: Option<UtcDateTime>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dismissed_at: Option<UtcDateTime>,
    pub last_seen_in_snapshot_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncFeedLinkRecord {
    pub feed_a_id: String,
    pub feed_b_id: String,
    pub status: LinkStatus,
    pub origin: FeedLinkOrigin,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub static_video_feed_id: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncEntryLinkRecord {
    pub entry_a_id: String,
    pub entry_b_id: String,
    pub status: LinkStatus,
    pub origin: EntryLinkOrigin,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub confidence: Option<f64>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncRebroadcastLinkRecord {
    pub original_entry_id: String,
    pub rebroadcast_entry_id: String,
    pub status: LinkStatus,
    pub origin: RebroadcastLinkOrigin,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub confidence: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub match_tier: Option<RebroadcastTier>,
    #[serde(default = "default_empty_json_array")]
    pub reasons_json: String,
    #[serde(default)]
    pub has_updates: bool,
    #[serde(default = "default_empty_json_array")]
    pub update_reasons_json: String,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncRebroadcastCueRecord {
    pub entry_id: String,
    pub status: RebroadcastCueStatus,
    #[serde(default = "default_empty_json_array")]
    pub cues_json: String,
    #[serde(default)]
    pub has_updates: bool,
    #[serde(default = "default_empty_json_array")]
    pub update_reasons_json: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub original_air_hint: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

fn default_empty_json_array() -> String {
    "[]".to_owned()
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PeerSyncRequest {
    pub peer_id: String,
    #[serde(default)]
    pub device_name: Option<String>,
    #[serde(default)]
    pub network_tier: NetworkTier,
    #[serde(default)]
    pub weight: Option<f64>,
    #[serde(default)]
    pub since_seq: i64,
    #[serde(default)]
    pub client_hlc: Option<String>,
    #[serde(default)]
    pub omit_unchanged_echo: bool,
    #[serde(default)]
    pub entries: Vec<SyncEntryRecord>,
    #[serde(default)]
    pub collection_entries: Vec<SyncCollectionEntryRecord>,
    #[serde(default)]
    pub collection_generators: Vec<SyncCollectionGeneratorRecord>,
    #[serde(default)]
    pub consumption_log: Vec<SyncConsumptionLogRecord>,
    #[serde(default)]
    pub comparisons: Vec<SyncComparisonRecord>,
    #[serde(default)]
    pub tombstones: Vec<SyncTombstone>,
    #[serde(default)]
    pub boards: Vec<SyncBoardRecord>,
    #[serde(default)]
    pub board_item_states: Vec<SyncBoardItemStateRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub feed_links: Vec<SyncFeedLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub entry_links: Vec<SyncEntryLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub rebroadcast_links: Vec<SyncRebroadcastLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub rebroadcast_cues: Vec<SyncRebroadcastCueRecord>,
}

/// Machine-readable cause explaining why the server signaled `reset_required = true`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SyncResetReason {
    TombstonesPruned,
    RestoreRollback,
}

/// Per-entity counts of remaining syncable rows above the current page's `sync_seq` cutoff.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncEntityCounts {
    #[serde(default)]
    pub feeds: u64,
    #[serde(default)]
    pub collections: u64,
    #[serde(default)]
    pub items: u64,
    #[serde(default)]
    pub collection_entries: u64,
    #[serde(default)]
    pub collection_generators: u64,
    #[serde(default)]
    pub consumption_log: u64,
    #[serde(default)]
    pub comparisons: u64,
    #[serde(default)]
    pub tombstones: u64,
    #[serde(default)]
    pub boards: u64,
    #[serde(default)]
    pub board_item_states: u64,
    #[serde(default)]
    pub feed_links: u64,
    #[serde(default)]
    pub entry_links: u64,
    #[serde(default)]
    pub rebroadcast_links: u64,
    #[serde(default)]
    pub rebroadcast_cues: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PeerSyncResponse {
    pub server_peer_id: String,
    pub sync_seq: i64,
    pub server_hlc: String,
    pub sync_timestamp: UtcDateTime,
    #[serde(default)]
    pub has_more: bool,
    #[serde(default)]
    pub reset_required: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_reason: Option<SyncResetReason>,
    pub active_peers: Vec<PeerNode>,
    #[serde(default)]
    pub entries: Vec<SyncEntryRecord>,
    #[serde(default)]
    pub collection_entries: Vec<SyncCollectionEntryRecord>,
    #[serde(default)]
    pub collection_generators: Vec<SyncCollectionGeneratorRecord>,
    #[serde(default)]
    pub consumption_log: Vec<SyncConsumptionLogRecord>,
    #[serde(default)]
    pub comparisons: Vec<SyncComparisonRecord>,
    #[serde(default)]
    pub tombstones: Vec<SyncTombstone>,
    #[serde(default)]
    pub boards: Vec<SyncBoardRecord>,
    #[serde(default)]
    pub board_item_states: Vec<SyncBoardItemStateRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub feed_links: Vec<SyncFeedLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub entry_links: Vec<SyncEntryLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub rebroadcast_links: Vec<SyncRebroadcastLinkRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub rebroadcast_cues: Vec<SyncRebroadcastCueRecord>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub collection_memberships_digest: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub server_head_seq: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remaining_counts: Option<SyncEntityCounts>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub accepts_gzip_requests: Option<bool>,
}

/// Authoritative live memberships for a single manual/want collection returned by
/// `GET /api/v1/sync/collection-memberships` during anti-entropy reconciliation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncCollectionMembershipGroup {
    pub collection_id: String,
    pub entry_ids: Vec<String>,
}

/// Snapshot of all live syncable manual/want collection memberships at `sync_seq`,
/// used by peers to self-heal membership drift whenever `collection_memberships_digest` differs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncCollectionMembershipsSnapshot {
    pub sync_seq: i64,
    pub digest: String,
    pub collections: Vec<SyncCollectionMembershipGroup>,
}

/// Requested `(collection_id, entry_id)` membership pair for targeted anti-entropy repair.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncMembershipRepairPair {
    pub collection_id: String,
    pub entry_id: String,
}

/// Request body for `POST /api/v1/sync/collection-memberships/repair`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncMembershipRepairRequest {
    #[serde(default)]
    pub pairs: Vec<SyncMembershipRepairPair>,
    #[serde(default)]
    pub generator_collection_ids: Vec<String>,
}

/// Authoritative repair payload for specific drifted memberships, generators, entries, and
/// tombstones returned by `POST /api/v1/sync/collection-memberships/repair`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncMembershipRepairResponse {
    pub server_peer_id: String,
    pub sync_seq: i64,
    pub server_hlc: String,
    pub sync_timestamp: UtcDateTime,
    #[serde(default)]
    pub entries: Vec<SyncEntryRecord>,
    #[serde(default)]
    pub collection_entries: Vec<SyncCollectionEntryRecord>,
    #[serde(default)]
    pub collection_generators: Vec<SyncCollectionGeneratorRecord>,
    #[serde(default)]
    pub tombstones: Vec<SyncTombstone>,
}

/// Incoming peer sync entry whose HTML, summary excerpt, and thumbnail URL have already been
/// sanitized outside the database layer before entering the SQLite write transaction.
#[derive(Debug)]
pub struct PreparedSyncEntry {
    pub record: SyncEntryRecord,
    pub parsed_url: Option<Url>,
    pub canon_url: Option<String>,
    pub arxiv_id: Option<String>,
    pub clean_summary: Option<String>,
    pub clean_html: Option<String>,
    pub clean_thumb: Option<String>,
    pub clean_audio_url: Option<String>,
    pub clean_video_url: Option<String>,
    pub clean_duration: Option<i64>,
    pub resolved_content_type: ContentType,
    pub server_modified: bool,
    pub feed_url_rewritten: bool,
}

/// Pre-sanitized URL and content fields passed into [`PreparedSyncEntry::from_sanitized_fields`].
#[derive(Debug, Default)]
pub struct SanitizedSyncEntryFields {
    pub parsed_url: Option<Url>,
    pub raw_url_is_public: bool,
    pub clean_html: Option<String>,
    pub clean_summary: Option<String>,
    pub clean_thumb: Option<String>,
    pub clean_audio_url: Option<String>,
    pub clean_video_url: Option<String>,
    pub server_modified: bool,
    pub feed_url_rewritten: bool,
}

impl PreparedSyncEntry {
    /// Constructs a [`PreparedSyncEntry`] from pre-sanitized URLs, HTML, summary, and thumbnail
    /// fields, sanitizing podcast metadata fields and deriving canonical URL, arXiv ID, and
    /// direct media fallbacks in one shared path.
    #[must_use]
    pub fn from_sanitized_fields(
        mut rec: SyncEntryRecord,
        fields: SanitizedSyncEntryFields,
    ) -> Self {
        let mut server_modified = fields.server_modified;
        if let Some(ref mut meta) = rec.metadata {
            let orig_meta = meta.clone();
            roche_core::feeds::sanitize_entry_metadata_podcast_fields(meta);
            if *meta != orig_meta {
                server_modified = true;
            }
        }

        let parsed_url = fields.parsed_url;
        let canon_url = parsed_url.as_ref().map_or_else(
            || {
                rec.url
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(canonicalize_sync_url)
                    .filter(|s| !s.is_empty())
            },
            |u| {
                let s = u.as_str();
                (!s.is_empty()).then(|| s.to_owned())
            },
        );
        let arxiv_id = parsed_url.as_ref().map_or_else(
            || rec.url.as_deref().and_then(extract_arxiv_id),
            |u| {
                if matches!(u.scheme(), "http" | "https") {
                    roche_core::media_urls::is_arxiv_host(u.host_str())
                        .then(|| extract_arxiv_id(u.as_str()))
                        .flatten()
                } else {
                    rec.url.as_deref().and_then(extract_arxiv_id)
                }
            },
        );

        let resolved_content_type = rec
            .content
            .as_ref()
            .map_or_else(|| rec.kind.default_reader_content_type(), |c| c.content_type);

        let clean_audio_url = fields.clean_audio_url.or_else(|| {
            parsed_url
                .as_ref()
                .filter(|u| {
                    fields.raw_url_is_public
                        && resolved_content_type == ContentType::Audio
                        && is_direct_audio_url(u)
                })
                .map(|u| u.as_str().to_owned())
        });

        let clean_video_url = fields.clean_video_url.or_else(|| {
            parsed_url
                .as_ref()
                .filter(|u| {
                    fields.raw_url_is_public
                        && resolved_content_type == ContentType::Video
                        && is_direct_video_url(u)
                })
                .map(|u| u.as_str().to_owned())
        });

        let clean_html = fields.clean_html;
        let clean_summary = fields.clean_summary;
        let clean_thumb = fields.clean_thumb;
        let clean_duration = rec.content.as_ref().and_then(|c| c.duration).filter(|&d| d > 0);
        let raw_html = rec.content.as_ref().and_then(|c| c.content_html.as_deref());
        let raw_audio = rec.content.as_ref().and_then(|c| c.audio_url.as_deref());
        let raw_video = rec.content.as_ref().and_then(|c| c.video_url.as_deref());
        let raw_duration = rec.content.as_ref().and_then(|c| c.duration);
        if clean_html.as_deref() != raw_html
            || clean_summary != rec.summary
            || clean_thumb != rec.thumbnail_url
            || clean_audio_url.as_deref() != raw_audio
            || clean_video_url.as_deref() != raw_video
            || clean_duration != raw_duration
        {
            server_modified = true;
        }

        Self {
            record: rec,
            parsed_url,
            canon_url,
            arxiv_id,
            clean_summary,
            clean_html,
            clean_thumb,
            clean_audio_url,
            clean_video_url,
            clean_duration,
            resolved_content_type,
            server_modified,
            feed_url_rewritten: fields.feed_url_rewritten,
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn from_pre_cleaned_record(rec: SyncEntryRecord) -> Self {
        let (parsed_url, raw_url_is_public) = rec
            .url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(roche_core::url_guard::parse_syncable_item_url)
            .map_or((None, false), |(u, is_pub)| (Some(u), is_pub));
        let clean_html = rec
            .content
            .as_ref()
            .and_then(|c| c.content_html.as_deref())
            .filter(|h| !h.trim().is_empty())
            .map(str::to_owned);
        let clean_summary =
            rec.summary.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
        let clean_thumb = rec
            .thumbnail_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|u| parse_public_url(u).ok().map(String::from));
        let sanitize_media_url = |raw: Option<&str>| {
            let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
            if trimmed.len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
                return None;
            }
            let parsed = parse_public_url(trimmed).ok()?;
            (parsed.as_str().len() <= roche_core::url_guard::MAX_SYNC_URL_LEN)
                .then(|| String::from(parsed))
        };
        let clean_audio_url =
            rec.content.as_ref().and_then(|c| sanitize_media_url(c.audio_url.as_deref()));
        let clean_video_url =
            rec.content.as_ref().and_then(|c| sanitize_media_url(c.video_url.as_deref()));
        Self::from_sanitized_fields(
            rec,
            SanitizedSyncEntryFields {
                parsed_url,
                raw_url_is_public,
                clean_html,
                clean_summary,
                clean_thumb,
                clean_audio_url,
                clean_video_url,
                server_modified: false,
                feed_url_rewritten: false,
            },
        )
    }
}

/// Incoming board snapshot item whose URLs, summary excerpt, and `self_text_html` have already
/// been validated and sanitized outside the SQLite write transaction.
#[derive(Debug, Clone)]
pub struct PreparedSyncBoardItem {
    pub external_id: String,
    pub rank: i64,
    pub title: String,
    pub url: String,
    pub discussion_url: Option<String>,
    pub author: Option<String>,
    pub domain: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub metadata_json: String,
    pub fetched_at: UtcDateTime,
    pub server_modified: bool,
}

impl PreparedSyncBoardItem {
    /// Constructs a pre-sanitized board snapshot item from validated URLs and cleaned HTML/summary,
    /// returning `None` if `external_id` or `title` is blank.
    #[must_use]
    pub fn from_sanitized_fields(
        item: SyncBoardItemRecord,
        url: String,
        discussion_url: Option<String>,
        summary: Option<String>,
        self_text_html: Option<String>,
    ) -> Option<Self> {
        let external_id = item.external_id.trim().to_owned();
        let title = item.title.trim().to_owned();
        if external_id.is_empty() || title.is_empty() {
            return None;
        }
        let metadata_json_was_blank = item.metadata_json.trim().is_empty();
        let metadata_json =
            if metadata_json_was_blank { "{}".to_owned() } else { item.metadata_json };
        let server_modified = external_id != item.external_id
            || title != item.title
            || item.rank < 1
            || url != item.url
            || discussion_url != item.discussion_url
            || summary != item.summary
            || self_text_html != item.self_text_html
            || metadata_json_was_blank;
        Some(Self {
            external_id,
            rank: item.rank,
            title,
            url,
            discussion_url,
            author: item.author,
            domain: item.domain,
            published_at: item.published_at,
            score: item.score,
            comment_count: item.comment_count,
            summary,
            self_text_html,
            metadata_json,
            fetched_at: item.fetched_at,
            server_modified,
        })
    }

    #[cfg(test)]
    #[must_use]
    pub fn from_pre_cleaned_record(item: SyncBoardItemRecord) -> Option<Self> {
        let parsed_url = crate::util::url_guard::parse_public_url(&item.url).ok()?;
        let clean_disc = item
            .discussion_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|u| crate::util::url_guard::parse_public_url(u).ok().map(String::from));
        let clean_summary =
            item.summary.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
        let clean_self_text =
            item.self_text_html.as_deref().filter(|h| !h.trim().is_empty()).map(str::to_owned);
        Self::from_sanitized_fields(
            item,
            parsed_url.to_string(),
            clean_disc,
            clean_summary,
            clean_self_text,
        )
    }
}

/// Incoming peer sync board whose source config and snapshot items have already been validated and
/// sanitized off the SQLite write lock.
#[derive(Debug, Clone)]
pub struct PreparedSyncBoard {
    pub record: SyncBoardRecord,
    pub spec: BoardSourceSpec,
    pub canon_source_url: String,
    pub snapshot_items: Option<Vec<PreparedSyncBoardItem>>,
    pub server_modified: bool,
}

impl PreparedSyncBoard {
    #[must_use]
    pub fn from_sanitized_fields(
        mut record: SyncBoardRecord,
        spec: BoardSourceSpec,
        snapshot_items: Option<Vec<PreparedSyncBoardItem>>,
    ) -> Self {
        let canon_source_url = canonicalize_sync_url(&spec.source_url);
        let server_modified = record.adapter_type != spec.adapter_type
            || record.source_key != spec.source_key
            || record.source_url != spec.source_url
            || record.source_url != canon_source_url
            || record.source_config_json != spec.source_config_json
            || snapshot_items
                .as_ref()
                .is_some_and(|items| items.iter().any(|item| item.server_modified));
        record.adapter_type = spec.adapter_type;
        record.source_key.clone_from(&spec.source_key);
        record.source_url.clone_from(&spec.source_url);
        record.source_config_json.clone_from(&spec.source_config_json);
        record.snapshot_items = None;
        Self { record, spec, canon_source_url, snapshot_items, server_modified }
    }

    #[cfg(test)]
    #[must_use]
    pub fn from_pre_cleaned_record(mut record: SyncBoardRecord) -> Option<Self> {
        let spec = BoardSourceSpec::validate_config(
            record.adapter_type,
            &record.source_key,
            &record.source_url,
            &record.source_config_json,
        )
        .ok()?;
        let orig_item_count = record.snapshot_items.as_ref().map(Vec::len);
        let snapshot_items = record.snapshot_items.take().map(|items| {
            items.into_iter().filter_map(PreparedSyncBoardItem::from_pre_cleaned_record).collect()
        });
        let dropped_items =
            orig_item_count != snapshot_items.as_ref().map(Vec::<PreparedSyncBoardItem>::len);
        let mut prepared = Self::from_sanitized_fields(record, spec, snapshot_items);
        if dropped_items {
            prepared.server_modified = true;
        }
        Some(prepared)
    }
}

#[cfg(test)]
mod tests {

    use super::*;

    fn sample_record(kind: EntryKind, url: &str) -> SyncEntryRecord {
        let now = UtcDateTime::now();
        SyncEntryRecord {
            id: "entry-1".to_owned(),
            kind,
            title: "Sample".to_owned(),
            creators: Vec::new(),
            url: Some(url.to_owned()),
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            merged_into_id: None,
            created_at: Some(now),
            updated_at: Some(now),
            hlc: "000000000000001-0000-peer".to_owned(),
            identifiers: Vec::new(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        }
    }

    #[test]
    fn non_reader_audio_catalog_kinds_do_not_synthesize_audio_content() {
        for kind in [EntryKind::Song, EntryKind::Album, EntryKind::Podcast] {
            let prepared = PreparedSyncEntry::from_pre_cleaned_record(sample_record(
                kind,
                "https://cdn.example.org/track.mp3",
            ));
            assert_eq!(
                prepared.resolved_content_type,
                ContentType::Article,
                "{kind:?} without explicit content must not default to ContentType::Audio"
            );
            assert!(
                prepared.clean_audio_url.is_none(),
                "{kind:?} without explicit content must not synthesize clean_audio_url"
            );
        }

        let episode = PreparedSyncEntry::from_pre_cleaned_record(sample_record(
            EntryKind::PodcastEpisode,
            "https://cdn.example.org/episode.mp3",
        ));
        assert_eq!(episode.resolved_content_type, ContentType::Audio);
        assert_eq!(episode.clean_audio_url.as_deref(), Some("https://cdn.example.org/episode.mp3"));
    }

    #[test]
    fn prepared_sync_entry_rejects_non_public_audio_urls() {
        for bad_url in [
            "http://127.0.0.1/ep.mp3",
            "http://192.168.1.50/ep.mp3",
            "https://node.tail1234.ts.net/ep.mp3",
            "https://user:pass@cdn.example.org/ep.mp3",
            "https://example.com\\@127.0.0.1/ep.mp3",
            "localpdf://doc.mp3",
        ] {
            let mut explicit =
                sample_record(EntryKind::PodcastEpisode, "https://example.org/show-notes");
            explicit.content = Some(SyncEntryContent {
                content_type: ContentType::Audio,
                content_html: None,
                audio_url: Some(bad_url.to_owned()),
                video_url: None,
                duration: Some(180),
            });
            let prep_explicit = PreparedSyncEntry::from_pre_cleaned_record(explicit);
            assert!(
                prep_explicit.clean_audio_url.is_none(),
                "explicit non-public audio_url must be rejected: {bad_url}"
            );

            let fallback = sample_record(EntryKind::PodcastEpisode, bad_url);
            let prep_fallback = PreparedSyncEntry::from_pre_cleaned_record(fallback);
            assert!(
                prep_fallback.clean_audio_url.is_none(),
                "fallback non-public audio_url must be rejected: {bad_url}"
            );
        }

        let mut public = sample_record(EntryKind::PodcastEpisode, "https://example.org/show-notes");
        public.content = Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: None,
            audio_url: Some("  HTTPS://CDN.Example.ORG:443/ep1.mp3  ".to_owned()),
            video_url: None,
            duration: Some(180),
        });
        let prep_public = PreparedSyncEntry::from_pre_cleaned_record(public);
        assert_eq!(prep_public.clean_audio_url.as_deref(), Some("https://cdn.example.org/ep1.mp3"));
    }
}
