use std::str::FromStr;

use crate::UtcDateTime;
use anyhow::Result;
use serde::{Deserialize, Deserializer, Serialize};
use url::Url;

use crate::{
    external_links::{external_identifier_label, external_identifier_url},
    identity::{
        STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID,
        WANT_TO_READ_SLUG, deterministic_system_collection_id, is_canonical_queue_id,
        is_legacy_want_collection_id, legacy_want_slug_for_collection_id,
    },
};

/// Minimum reader scroll / playback progress (`>= 0.03`) for an item to count as "In Progress"
/// (Continue Reading & Listening / Queue) across Web and Android.
pub const IN_PROGRESS_MIN_PROGRESS: f64 = 0.03;

/// Reader scroll / playback progress threshold (`>= 0.98`) at which an item is automatically
/// marked Finished (logging `'consumed'` and clearing it from New / Want queues).
pub const READER_AUTO_READ_THRESHOLD: f64 = 0.98;

/// Origin of a reading or playback progress update so audio/video playback completion can be
/// distinguished from article/show-notes scrolling on items that have both text and playable media.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
pub enum ProgressSource {
    Reader,
    Audio,
    Video,
}

/// Target insertion placement when adding an entry to the synced ordered audio queue.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum AudioQueuePlacement {
    Top,
    Next,
    #[default]
    End,
}

/// Computes remaining playback duration in seconds for a positive duration and progress fraction.
///
/// Returns `0` when duration is missing/non-positive or when progress has reached
/// [`READER_AUTO_READ_THRESHOLD`] (`0.98`).
#[must_use]
pub fn compute_remaining_duration_secs(duration_secs: Option<i64>, progress: f64) -> i64 {
    let Some(dur) = duration_secs.filter(|&d| d > 0) else {
        return 0;
    };
    let clamped = if progress.is_finite() { progress.clamp(0.0, 1.0) } else { 0.0 };
    if clamped >= READER_AUTO_READ_THRESHOLD {
        return 0;
    }
    #[expect(clippy::cast_possible_truncation, clippy::cast_precision_loss)]
    let rem = ((dur as f64) * (1.0 - clamped)).round() as i64;
    rem.clamp(0, dur)
}

/// Additional round budget granted when extending a settled focused-placement session.
pub const FOCUSED_REFINE_EXTENSION_ROUNDS: usize = 5;

/// Minimum extra rounds before adaptive auto-settlement can re-engage after extending a session.
pub const FOCUSED_REFINE_MIN_EXTRA_ROUNDS: usize = 2;

/// Hard upper bound for user-extended custom focused-placement round caps.
pub const MAX_FOCUSED_CUSTOM_ROUNDS: usize = 50;

/// Canonical adaptive focused-placement safety round cap for a given comparison cluster width.
#[must_use]
pub const fn focused_safety_round_cap(max_k: usize) -> usize {
    match max_k {
        ..=2 => 14,
        3 => 12,
        _ => 10,
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum FeedType {
    #[default]
    Rss,
    Podcast,
    Youtube,
    Arxiv,
}

impl FeedType {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Rss => "rss",
            Self::Podcast => "podcast",
            Self::Youtube => "youtube",
            Self::Arxiv => "arxiv",
        }
    }
}

/// Minimum allowed per-podcast playback speed multiplier.
pub(crate) const PODCAST_PLAYBACK_SPEED_MIN: f64 = 0.5;
/// Maximum allowed per-podcast playback speed multiplier.
pub(crate) const PODCAST_PLAYBACK_SPEED_MAX: f64 = 3.5;
/// Maximum allowed per-podcast intro/ending skip duration in seconds (1 hour).
pub(crate) const PODCAST_SKIP_SECS_MAX: i64 = 3_600;
/// Maximum allowed character length for per-podcast include/exclude episode filters.
pub(crate) const PODCAST_FILTER_MAX_CHARS: usize = 1_024;
/// Maximum allowed per-podcast minimum episode duration filter in seconds (24 hours).
pub(crate) const PODCAST_MIN_DURATION_SECS_MAX: i64 = 86_400;

/// Action taken when a new podcast episode arrives on a subscribed podcast feed.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum NewEpisodesAction {
    #[default]
    Inbox,
    QueueTop,
    QueueBottom,
}

impl NewEpisodesAction {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Inbox => "inbox",
            Self::QueueTop => "queue_top",
            Self::QueueBottom => "queue_bottom",
        }
    }
}

impl FromStr for NewEpisodesAction {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().replace('-', "_").as_str() {
            "inbox" => Ok(Self::Inbox),
            "queue_top" => Ok(Self::QueueTop),
            "queue_bottom" => Ok(Self::QueueBottom),
            other => anyhow::bail!(
                "Invalid new_episodes_action '{other}': expected 'inbox', 'queue_top', or 'queue_bottom'"
            ),
        }
    }
}

/// AntennaPod-compatible per-podcast volume boost / reduction preset.
///
/// When stored as `None` (SQL `NULL`) on a podcast feed, Roche defaults to [`Self::HeavyBoost`].
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum VolumeBoost {
    Off,
    LightReduction,
    HeavyReduction,
    LightBoost,
    MediumBoost,
    #[default]
    HeavyBoost,
}

impl VolumeBoost {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::LightReduction => "light_reduction",
            Self::HeavyReduction => "heavy_reduction",
            Self::LightBoost => "light_boost",
            Self::MediumBoost => "medium_boost",
            Self::HeavyBoost => "heavy_boost",
        }
    }
}

impl FromStr for VolumeBoost {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().replace('-', "_").as_str() {
            "off" => Ok(Self::Off),
            "light_reduction" => Ok(Self::LightReduction),
            "heavy_reduction" => Ok(Self::HeavyReduction),
            "light_boost" => Ok(Self::LightBoost),
            "medium_boost" => Ok(Self::MediumBoost),
            "heavy_boost" => Ok(Self::HeavyBoost),
            other => anyhow::bail!(
                "Invalid volume_boost '{other}': expected 'off', 'light_reduction', 'heavy_reduction', 'light_boost', 'medium_boost', or 'heavy_boost'"
            ),
        }
    }
}

/// Deserializes a JSON field into `Option<Option<T>>` so callers can distinguish:
/// - field omitted (`None`)
/// - field explicitly set to `null` (`Some(None)`)
/// - field explicitly set to a value (`Some(Some(val))`)
#[expect(clippy::option_option)]
fn deserialize_double_option<'de, T, D>(
    deserializer: D,
) -> std::result::Result<Option<Option<T>>, D::Error>
where
    T: Deserialize<'de>,
    D: Deserializer<'de>,
{
    Deserialize::deserialize(deserializer).map(Some)
}

pub(crate) fn round_playback_speed(speed: f64) -> f64 {
    (speed * 100.0).round() / 100.0
}

fn validate_podcast_playback_speed(speed: f64) -> Result<f64> {
    if !speed.is_finite()
        || !(PODCAST_PLAYBACK_SPEED_MIN..=PODCAST_PLAYBACK_SPEED_MAX).contains(&speed)
    {
        anyhow::bail!(
            "custom_playback_speed must be a finite number between {PODCAST_PLAYBACK_SPEED_MIN} and {PODCAST_PLAYBACK_SPEED_MAX}"
        );
    }
    Ok(round_playback_speed(speed))
}

fn validate_podcast_skip_secs(secs: i64, field: &str) -> Result<i64> {
    if !(0..=PODCAST_SKIP_SECS_MAX).contains(&secs) {
        anyhow::bail!("{field} must be between 0 and {PODCAST_SKIP_SECS_MAX} seconds");
    }
    Ok(secs)
}

fn validate_podcast_filter(raw: &str, field: &str) -> Result<String> {
    let trimmed = raw.trim();
    if trimmed.chars().count() > PODCAST_FILTER_MAX_CHARS {
        anyhow::bail!("{field} must be at most {PODCAST_FILTER_MAX_CHARS} characters");
    }
    Ok(trimmed.to_owned())
}

fn validate_podcast_min_duration_secs(secs: i64) -> Result<Option<i64>> {
    if secs == 0 {
        return Ok(None);
    }
    if !(1..=PODCAST_MIN_DURATION_SECS_MAX).contains(&secs) {
        anyhow::bail!(
            "min_duration_secs must be between 0 and {PODCAST_MIN_DURATION_SECS_MAX} seconds"
        );
    }
    Ok(Some(secs))
}

fn sanitize_podcast_filter_for_sync(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= PODCAST_FILTER_MAX_CHARS {
        trimmed.to_owned()
    } else {
        trimmed.chars().take(PODCAST_FILTER_MAX_CHARS).collect()
    }
}

/// Synced per-podcast feed settings stored on `feed_sources` and exposed flat on `Feed` and
/// `SyncFeedSource`.
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PodcastFeedSettings {
    #[serde(default)]
    pub auto_download_episodes: bool,
    #[serde(default)]
    pub custom_playback_speed: Option<f64>,
    #[serde(default)]
    pub skip_intro_secs: i64,
    #[serde(default)]
    pub skip_ending_secs: i64,
    #[serde(default)]
    pub skip_silence: Option<bool>,
    #[serde(default)]
    pub volume_boost: Option<VolumeBoost>,
    #[serde(default)]
    pub new_episodes_action: NewEpisodesAction,
    #[serde(default)]
    pub include_filter: String,
    #[serde(default)]
    pub exclude_filter: String,
    #[serde(default)]
    pub min_duration_secs: Option<i64>,
}

impl PodcastFeedSettings {
    /// Tolerantly clamps and normalizes values received over peer sync so untrusted/older peers
    /// can never violate SQLite `CHECK` constraints.
    #[must_use]
    pub fn sanitize_for_sync(self) -> Self {
        Self {
            auto_download_episodes: self.auto_download_episodes,
            custom_playback_speed: self.custom_playback_speed.filter(|v| v.is_finite()).map(|v| {
                round_playback_speed(
                    v.clamp(PODCAST_PLAYBACK_SPEED_MIN, PODCAST_PLAYBACK_SPEED_MAX),
                )
            }),
            skip_intro_secs: self.skip_intro_secs.clamp(0, PODCAST_SKIP_SECS_MAX),
            skip_ending_secs: self.skip_ending_secs.clamp(0, PODCAST_SKIP_SECS_MAX),
            skip_silence: self.skip_silence,
            volume_boost: self.volume_boost,
            new_episodes_action: self.new_episodes_action,
            include_filter: sanitize_podcast_filter_for_sync(&self.include_filter),
            exclude_filter: sanitize_podcast_filter_for_sync(&self.exclude_filter),
            min_duration_secs: self
                .min_duration_secs
                .filter(|&v| v > 0)
                .map(|v| v.min(PODCAST_MIN_DURATION_SECS_MAX)),
        }
    }
}

/// Partial update patch for [`PodcastFeedSettings`] supporting explicit `null` clears on nullable
/// fields (`custom_playback_speed`, `skip_silence`, `volume_boost`, `min_duration_secs`).
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
pub struct PodcastFeedSettingsPatch {
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub auto_download_episodes: Option<bool>,
    #[serde(default, deserialize_with = "deserialize_double_option")]
    #[cfg_attr(feature = "ts", ts(optional = nullable, as = "Option<f64>"))]
    pub custom_playback_speed: Option<Option<f64>>,
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub skip_intro_secs: Option<i64>,
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub skip_ending_secs: Option<i64>,
    #[serde(default, deserialize_with = "deserialize_double_option")]
    #[cfg_attr(feature = "ts", ts(optional = nullable, as = "Option<bool>"))]
    pub skip_silence: Option<Option<bool>>,
    #[serde(default, deserialize_with = "deserialize_double_option")]
    #[cfg_attr(feature = "ts", ts(optional = nullable, as = "Option<VolumeBoost>"))]
    pub volume_boost: Option<Option<VolumeBoost>>,
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub new_episodes_action: Option<NewEpisodesAction>,
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub include_filter: Option<String>,
    #[serde(default)]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub exclude_filter: Option<String>,
    #[serde(default, deserialize_with = "deserialize_double_option")]
    #[cfg_attr(feature = "ts", ts(optional = nullable, as = "Option<i64>"))]
    pub min_duration_secs: Option<Option<i64>>,
}

impl PodcastFeedSettingsPatch {
    #[must_use]
    pub const fn is_empty(&self) -> bool {
        self.auto_download_episodes.is_none()
            && self.custom_playback_speed.is_none()
            && self.skip_intro_secs.is_none()
            && self.skip_ending_secs.is_none()
            && self.skip_silence.is_none()
            && self.volume_boost.is_none()
            && self.new_episodes_action.is_none()
            && self.include_filter.is_none()
            && self.exclude_filter.is_none()
            && self.min_duration_secs.is_none()
    }

    /// Validates any present fields and normalizes string filters, rejecting out-of-range values.
    pub fn validate_and_normalize(self) -> Result<Self> {
        let custom_playback_speed = match self.custom_playback_speed {
            None => None,
            Some(None) => Some(None),
            Some(Some(speed)) => Some(Some(validate_podcast_playback_speed(speed)?)),
        };
        let min_duration_secs = match self.min_duration_secs {
            None => None,
            Some(None) => Some(None),
            Some(Some(secs)) => Some(validate_podcast_min_duration_secs(secs)?),
        };
        Ok(Self {
            auto_download_episodes: self.auto_download_episodes,
            custom_playback_speed,
            skip_intro_secs: self
                .skip_intro_secs
                .map(|v| validate_podcast_skip_secs(v, "skip_intro_secs"))
                .transpose()?,
            skip_ending_secs: self
                .skip_ending_secs
                .map(|v| validate_podcast_skip_secs(v, "skip_ending_secs"))
                .transpose()?,
            skip_silence: self.skip_silence,
            volume_boost: self.volume_boost,
            new_episodes_action: self.new_episodes_action,
            include_filter: self
                .include_filter
                .as_deref()
                .map(|s| validate_podcast_filter(s, "include_filter"))
                .transpose()?,
            exclude_filter: self
                .exclude_filter
                .as_deref()
                .map(|s| validate_podcast_filter(s, "exclude_filter"))
                .transpose()?,
            min_duration_secs,
        })
    }

    /// Applies present patch fields onto `base` (assuming this patch has already been validated).
    #[must_use]
    pub fn apply_to(&self, mut base: PodcastFeedSettings) -> PodcastFeedSettings {
        if let Some(v) = self.auto_download_episodes {
            base.auto_download_episodes = v;
        }
        if let Some(v) = self.custom_playback_speed {
            base.custom_playback_speed = v;
        }
        if let Some(v) = self.skip_intro_secs {
            base.skip_intro_secs = v;
        }
        if let Some(v) = self.skip_ending_secs {
            base.skip_ending_secs = v;
        }
        if let Some(v) = self.skip_silence {
            base.skip_silence = v;
        }
        if let Some(v) = self.volume_boost {
            base.volume_boost = v;
        }
        if let Some(v) = self.new_episodes_action {
            base.new_episodes_action = v;
        }
        if let Some(ref v) = self.include_filter {
            base.include_filter.clone_from(v);
        }
        if let Some(ref v) = self.exclude_filter {
            base.exclude_filter.clone_from(v);
        }
        if let Some(v) = self.min_duration_secs {
            base.min_duration_secs = v;
        }
        base
    }

    /// Returns the canonical `user_edited_feed_settings` keys for every field this patch changes
    /// relative to `existing` (sanitizing both sides before comparing).
    #[must_use]
    pub fn changed_setting_keys(&self, existing: &PodcastFeedSettings) -> Vec<&'static str> {
        use crate::crdt::{
            FEED_SETTING_AUTO_DOWNLOAD_EPISODES, FEED_SETTING_CUSTOM_PLAYBACK_SPEED,
            FEED_SETTING_EXCLUDE_FILTER, FEED_SETTING_INCLUDE_FILTER,
            FEED_SETTING_MIN_DURATION_SECS, FEED_SETTING_NEW_EPISODES_ACTION,
            FEED_SETTING_SKIP_ENDING_SECS, FEED_SETTING_SKIP_INTRO_SECS, FEED_SETTING_SKIP_SILENCE,
            FEED_SETTING_VOLUME_BOOST,
        };

        let cur = existing.clone().sanitize_for_sync();
        let next = self.apply_to(cur.clone()).sanitize_for_sync();
        let speed_changed = match (cur.custom_playback_speed, next.custom_playback_speed) {
            (Some(a), Some(b)) => a.to_bits() != b.to_bits(),
            (None, None) => false,
            _ => true,
        };
        let mut out = Vec::new();
        if self.auto_download_episodes.is_some()
            && next.auto_download_episodes != cur.auto_download_episodes
        {
            out.push(FEED_SETTING_AUTO_DOWNLOAD_EPISODES);
        }
        if self.custom_playback_speed.is_some() && speed_changed {
            out.push(FEED_SETTING_CUSTOM_PLAYBACK_SPEED);
        }
        if self.skip_intro_secs.is_some() && next.skip_intro_secs != cur.skip_intro_secs {
            out.push(FEED_SETTING_SKIP_INTRO_SECS);
        }
        if self.skip_ending_secs.is_some() && next.skip_ending_secs != cur.skip_ending_secs {
            out.push(FEED_SETTING_SKIP_ENDING_SECS);
        }
        if self.skip_silence.is_some() && next.skip_silence != cur.skip_silence {
            out.push(FEED_SETTING_SKIP_SILENCE);
        }
        if self.volume_boost.is_some() && next.volume_boost != cur.volume_boost {
            out.push(FEED_SETTING_VOLUME_BOOST);
        }
        if self.new_episodes_action.is_some() && next.new_episodes_action != cur.new_episodes_action
        {
            out.push(FEED_SETTING_NEW_EPISODES_ACTION);
        }
        if self.include_filter.is_some() && next.include_filter != cur.include_filter {
            out.push(FEED_SETTING_INCLUDE_FILTER);
        }
        if self.exclude_filter.is_some() && next.exclude_filter != cur.exclude_filter {
            out.push(FEED_SETTING_EXCLUDE_FILTER);
        }
        if self.min_duration_secs.is_some() && next.min_duration_secs != cur.min_duration_secs {
            out.push(FEED_SETTING_MIN_DURATION_SECS);
        }
        out
    }
}

/// Parsed OPML `<outline>` feed subscription target.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OpmlOutline {
    pub feed_type: FeedType,
    pub xml_url: Url,
    pub title: Option<String>,
    pub html_url: Option<String>,
    pub show_in_inbox: bool,
    /// `true` when the outline explicitly declared a feed type (`rocheFeedType`, `feedType`,
    /// `type="podcast"`, a podcast subscription wrapper, or a `YouTube`/arXiv source), and
    /// `false` for generic OPML `type="rss"` (or omitted `type`).
    pub explicit_feed_type: bool,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum ItemStatus {
    #[default]
    Unread,
    Archived,
}

/// Domain enum replacing `Option<Option<UtcDateTime>>` for updating an item's read timestamp.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub enum ReadAtPatch {
    /// Leave the existing `read_at` timestamp untouched (unless archiving/unarchiving requires a default transition).
    #[default]
    Unchanged,
    /// Explicitly mark the item as read at the given timestamp.
    MarkRead(UtcDateTime),
    /// Explicitly clear `read_at` (`NULL`) to mark the item as unread.
    MarkUnread,
}

/// Maximum number of item IDs processed in a single batch dismiss or batch restore request.
pub const MAX_BATCH_DISMISS_IDS: usize = 5_000;

/// Maximum allowed `older_than_days` cutoff for batch dismiss (~100 years).
pub const MAX_BATCH_DISMISS_OLDER_THAN_DAYS: u32 = 36_500;

/// Options controlling batch dismiss age filtering and dry-run preview mode.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct ArchiveBatchOptions {
    /// When set, restrict batch dismiss to entries whose effective date
    /// (`published_at`, falling back to `created_at`) is strictly older than this many days.
    pub older_than_days: Option<u32>,
    /// When `true`, compute counts read-only without mutating any rows.
    pub dry_run: bool,
}

/// Domain sum type replacing `(item_ids, feed_id, all_unread: bool)` for batch-archiving items.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ArchiveBatchScope {
    /// Archive specific non-archived item IDs, optionally restricted to a specific feed.
    Items { item_ids: Vec<String>, feed_id: Option<String> },
    /// Archive all non-archived items (`inbox_state = 'unread'`) in a specific feed.
    Feed { feed_id: String },
    /// Archive all unread items (`status = 'unread' AND read_at IS NULL`) across all feeds.
    AllUnread,
}

impl ArchiveBatchScope {
    #[must_use]
    pub fn from_request(
        item_ids: &[String],
        feed_id: Option<&str>,
        all_unread: bool,
    ) -> Option<Self> {
        let clean_feed_id = feed_id.map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
        let valid_ids: Vec<String> = item_ids
            .iter()
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect();

        if !valid_ids.is_empty() {
            Some(Self::Items { item_ids: valid_ids, feed_id: clean_feed_id })
        } else if let Some(fid) = clean_feed_id {
            Some(Self::Feed { feed_id: fid })
        } else if all_unread {
            Some(Self::AllUnread)
        } else {
            None
        }
    }

    #[must_use]
    pub fn feed_id(&self) -> Option<&str> {
        match self {
            Self::Items { feed_id, .. } => feed_id.as_deref(),
            Self::Feed { feed_id, .. } => Some(feed_id.as_str()),
            Self::AllUnread => None,
        }
    }
}

/// Mutually exclusive 3-state triage lifecycle for reader/feed entries.
///
/// Derived without schema changes from `entry_state` + `consumption_log`:
/// - `Finished`: has a `'consumed'` row in `consumption_log`.
/// - `Dismissed`: cleared from New / Want queue without being `'consumed'`.
/// - `New`: unseen / active in Feed Inbox or Want queue.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
pub enum EntryTriageState {
    #[default]
    New,
    Finished,
    Dismissed,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
pub enum ItemStatusFilter {
    #[serde(alias = "new")]
    Unread,
    Finished,
    Dismissed,
    Archived,
    #[default]
    All,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum ContentType {
    #[default]
    Article,
    Video,
    Paper,
    #[serde(alias = "podcast")]
    Audio,
    Pdf,
    Epub,
}

impl ContentType {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Article => "article",
            Self::Video => "video",
            Self::Paper => "paper",
            Self::Audio => "audio",
            Self::Pdf => "pdf",
            Self::Epub => "epub",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum MediaType {
    Video,
    Audio,
    Pdf,
    Epub,
    Thumbnail,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum ItemSortField {
    CreatedAt,
    #[default]
    PublishedAt,
    AddedAt,
    Title,
    Relevance,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
pub enum SortOrder {
    Asc,
    #[default]
    Desc,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum EntryKind {
    Article,
    Paper,
    Video,
    PodcastEpisode,
    Song,
    Movie,
    Book,
    Game,
    Album,
    Tv,
    Artist,
    Podcast,
    Publication,
    Channel,
    Collection,
}

impl EntryKind {
    #[cfg(test)]
    const ALL: [Self; 15] = [
        Self::Article,
        Self::Paper,
        Self::Video,
        Self::PodcastEpisode,
        Self::Song,
        Self::Movie,
        Self::Book,
        Self::Game,
        Self::Album,
        Self::Tv,
        Self::Artist,
        Self::Podcast,
        Self::Publication,
        Self::Channel,
        Self::Collection,
    ];

    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Article => "article",
            Self::Paper => "paper",
            Self::Video => "video",
            Self::PodcastEpisode => "podcast_episode",
            Self::Song => "song",
            Self::Movie => "movie",
            Self::Book => "book",
            Self::Game => "game",
            Self::Album => "album",
            Self::Tv => "tv",
            Self::Artist => "artist",
            Self::Podcast => "podcast",
            Self::Publication => "publication",
            Self::Channel => "channel",
            Self::Collection => "collection",
        }
    }

    #[must_use]
    pub const fn display_label(self) -> &'static str {
        match self {
            Self::Article => "Article",
            Self::Paper => "Paper",
            Self::Video => "Video",
            Self::PodcastEpisode => "Podcast Episode",
            Self::Song => "Song",
            Self::Movie => "Movie",
            Self::Book => "Book",
            Self::Game => "Game",
            Self::Album => "Album",
            Self::Tv => "TV",
            Self::Artist => "Artist",
            Self::Podcast => "Podcast",
            Self::Publication => "Publication",
            Self::Channel => "Channel",
            Self::Collection => "Collection",
        }
    }

    #[must_use]
    pub const fn default_list_slug(self) -> Option<&'static str> {
        match self {
            Self::Movie => Some("movies"),
            Self::Tv => Some("tv"),
            Self::Artist => Some("artists"),
            Self::Album => Some("albums"),
            Self::Song => Some("songs"),
            Self::Book => Some("books"),
            Self::Podcast => Some("podcasts"),
            Self::PodcastEpisode => Some("podcast_episodes"),
            Self::Game => Some("games"),
            Self::Article => Some("articles"),
            Self::Paper => Some("papers"),
            Self::Video => Some("videos"),
            Self::Channel => Some("channels"),
            Self::Publication => Some("publications"),
            Self::Collection => None,
        }
    }

    #[must_use]
    pub const fn default_want_slug(self) -> Option<&'static str> {
        match self {
            Self::Collection => None,
            _ => Some(WANT_TO_READ_SLUG),
        }
    }

    #[must_use]
    pub const fn is_reader_openable(self) -> bool {
        matches!(self, Self::Article | Self::Paper | Self::Video | Self::PodcastEpisode)
    }

    #[cfg(test)]
    #[must_use]
    const fn parent_kind(self) -> Option<Self> {
        match self {
            Self::Song => Some(Self::Album),
            Self::PodcastEpisode => Some(Self::Podcast),
            Self::Article => Some(Self::Publication),
            Self::Video => Some(Self::Channel),
            _ => None,
        }
    }

    #[must_use]
    pub const fn from_content_type(ct: ContentType) -> Self {
        match ct {
            ContentType::Article => Self::Article,
            ContentType::Video => Self::Video,
            ContentType::Paper | ContentType::Pdf => Self::Paper,
            ContentType::Audio => Self::PodcastEpisode,
            ContentType::Epub => Self::Book,
        }
    }

    #[must_use]
    pub const fn for_feed_item(feed_type: Option<FeedType>, ct: ContentType) -> Self {
        match ct {
            ContentType::Article => Self::Article,
            ContentType::Video => Self::Video,
            ContentType::Paper | ContentType::Pdf => Self::Paper,
            ContentType::Epub => Self::Book,
            ContentType::Audio => match feed_type {
                Some(FeedType::Podcast) => Self::PodcastEpisode,
                _ => Self::Article,
            },
        }
    }

    #[must_use]
    pub const fn default_content_type(self) -> ContentType {
        match self {
            Self::Video => ContentType::Video,
            Self::Paper => ContentType::Paper,
            Self::PodcastEpisode | Self::Song | Self::Podcast | Self::Album => ContentType::Audio,
            _ => ContentType::Article,
        }
    }

    /// Default reader `ContentType` for unified `entries` projected into Reader Items.
    ///
    /// Unlike [`Self::default_content_type`], non-reader music/podcast catalog kinds (`Song`,
    /// `Album`, `Podcast`) fall back to `Article` so sync/projection never fabricates audio reader
    /// content for catalog-only works.
    #[must_use]
    pub const fn default_reader_content_type(self) -> ContentType {
        match self {
            Self::Video => ContentType::Video,
            Self::Paper => ContentType::Paper,
            Self::PodcastEpisode => ContentType::Audio,
            _ => ContentType::Article,
        }
    }

    pub fn parse_flexible(raw: &str) -> Result<Self> {
        let norm = raw.trim().to_ascii_lowercase().replace('-', "_");
        match norm.as_str() {
            "article" | "articles" => Ok(Self::Article),
            "paper" | "papers" => Ok(Self::Paper),
            "video" | "videos" => Ok(Self::Video),
            "podcast_episode" | "podcast_episodes" | "episode" | "episodes" => {
                Ok(Self::PodcastEpisode)
            }
            "song" | "songs" | "track" | "tracks" => Ok(Self::Song),
            "movie" | "movies" | "film" | "films" => Ok(Self::Movie),
            "book" | "books" => Ok(Self::Book),
            "game" | "games" => Ok(Self::Game),
            "album" | "albums" => Ok(Self::Album),
            "tv" | "show" | "shows" | "series" => Ok(Self::Tv),
            "artist" | "artists" => Ok(Self::Artist),
            "podcast" | "podcasts" => Ok(Self::Podcast),
            "publication" | "publications" | "blog" | "blogs" => Ok(Self::Publication),
            "channel" | "channels" => Ok(Self::Channel),
            "collection" | "collections" | "list" | "lists" => Ok(Self::Collection),
            _ => anyhow::bail!("Unknown entry kind '{raw}'"),
        }
    }

    /// Parses a non-`Collection` media kind filter (accepting singular/plural aliases via
    /// [`Self::parse_flexible`], rejecting `'collection'`).
    fn parse_media_filter(raw: &str) -> Result<Self> {
        let parsed = Self::parse_flexible(raw)?;
        if parsed == Self::Collection {
            anyhow::bail!("Kind 'collection' cannot be used as a media filter");
        }
        Ok(parsed)
    }

    /// Parses an optional media kind filter, ignoring blank/whitespace-only inputs.
    pub fn parse_optional_media_filter(raw: Option<&str>) -> Result<Option<Self>> {
        raw.map(str::trim).filter(|s| !s.is_empty()).map(Self::parse_media_filter).transpose()
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum InboxState {
    #[default]
    None,
    Unread,
    Dismissed,
}

impl InboxState {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::None => "none",
            Self::Unread => "unread",
            Self::Dismissed => "dismissed",
        }
    }

    #[must_use]
    pub fn parse_or(raw: Option<&str>, fallback: Self) -> Self {
        match raw.map(str::trim).map(str::to_ascii_lowercase).as_deref() {
            Some("dismissed") => Self::Dismissed,
            Some("unread") => Self::Unread,
            Some("none") => Self::None,
            _ => fallback,
        }
    }
}

impl From<ItemStatus> for InboxState {
    fn from(status: ItemStatus) -> Self {
        match status {
            ItemStatus::Unread => Self::Unread,
            ItemStatus::Archived => Self::Dismissed,
        }
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum CollectionRole {
    #[default]
    List,
    Want,
    System,
    Tag,
    Feed,
}

impl CollectionRole {
    /// Parses a manual collection role wire string (`"list"` or `"want"`), ignoring leading/trailing
    /// whitespace and ASCII case.
    #[must_use]
    pub fn parse_manual(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.eq_ignore_ascii_case("list") {
            Some(Self::List)
        } else if trimmed.eq_ignore_ascii_case("want") {
            Some(Self::Want)
        } else {
            None
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum ConsumptionStatus {
    Started,
    Consumed,
    Abandoned,
}

impl ConsumptionStatus {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Started => "started",
            Self::Consumed => "consumed",
            Self::Abandoned => "abandoned",
        }
    }

    #[must_use]
    pub const fn display_label(self) -> &'static str {
        match self {
            Self::Consumed => "Finished",
            Self::Started => "Started",
            Self::Abandoned => "Skipped",
        }
    }
}

impl FromStr for ConsumptionStatus {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "started" => Ok(Self::Started),
            "consumed" | "finished" => Ok(Self::Consumed),
            "abandoned" | "skipped" => Ok(Self::Abandoned),
            other => anyhow::bail!("Unknown consumption status '{other}'"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum ActivityEntityType {
    Feed,
    Item,
    Tag,
    /// Legacy `activity_log` entity type (table dropped in migration 033; never stored in
    /// `sync_tombstones`). Retained solely for backwards-compatible JSON deserialization of
    /// older wire payloads.
    Media,
    Entry,
    /// Legacy `activity_log` entity type (table dropped in migration 033; never stored in
    /// `sync_tombstones`). Retained solely for backwards-compatible JSON deserialization of
    /// older wire payloads.
    Collection,
    CollectionEntry,
    CollectionGenerator,
    ConsumptionLog,
    Comparison,
    Board,
}

impl ActivityEntityType {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Feed => "feed",
            Self::Item => "item",
            Self::Tag => "tag",
            Self::Media => "media",
            Self::Entry => "entry",
            Self::Collection => "collection",
            Self::CollectionEntry => "collection_entry",
            Self::CollectionGenerator => "collection_generator",
            Self::ConsumptionLog => "consumption_log",
            Self::Comparison => "comparison",
            Self::Board => "board",
        }
    }
}

/// Validated CSS hex color (`#RRGGBB`).
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS), ts(as = "String"))]
#[serde(try_from = "String", into = "String")]
#[cfg_attr(feature = "sqlx", sqlx(transparent))]
pub struct HexColor(String);

impl HexColor {
    pub fn parse(raw: &str) -> Result<Self> {
        let trimmed = raw.trim();
        if let Some(hex_part) = trimmed.strip_prefix('#')
            && hex_part.len() == 6
            && hex_part.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Ok(Self(format!("#{}", hex_part.to_ascii_lowercase())));
        }
        anyhow::bail!("Invalid hex color '{trimmed}': expected #RRGGBB format")
    }

    /// Validates and normalizes an optional CSS hex color (`#RRGGBB`).
    ///
    /// Empty or whitespace-only inputs normalize to `Ok(None)`.
    pub fn parse_optional(raw: Option<&str>) -> Result<Option<Self>> {
        let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        Self::parse(trimmed).map(Some)
    }

    /// Tolerantly normalizes a persisted color value loaded from storage, returning `None`
    /// for empty or invalid legacy rows rather than failing decoding.
    #[must_use]
    pub fn from_stored_tolerant(raw: Option<&str>) -> Option<Self> {
        raw.map(str::trim).filter(|s| !s.is_empty()).and_then(|c| Self::parse(c).ok())
    }

    #[must_use]
    pub const fn as_str(&self) -> &str {
        self.0.as_str()
    }
}

impl TryFrom<String> for HexColor {
    type Error = anyhow::Error;

    fn try_from(value: String) -> Result<Self> {
        Self::parse(&value)
    }
}

impl From<HexColor> for String {
    fn from(color: HexColor) -> Self {
        color.0
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EntryIdentifier {
    pub scheme: String,
    pub value: String,
}

impl EntryIdentifier {
    #[must_use]
    pub fn label(&self) -> &str {
        external_identifier_label(&self.scheme)
    }

    #[must_use]
    pub fn external_url(&self) -> Option<String> {
        external_identifier_url(&self.scheme, &self.value)
    }
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DynamicCollectionRule {
    #[serde(default)]
    pub kind: Option<EntryKind>,
    #[serde(default)]
    pub kinds: Vec<EntryKind>,
    #[serde(default)]
    pub consumed: Option<bool>,
    #[serde(default)]
    pub status: Option<ConsumptionStatus>,
    #[serde(default, alias = "creator_contains")]
    pub creator: Option<String>,
    #[serde(default)]
    pub release_year: Option<i32>,
}

impl DynamicCollectionRule {
    /// Returns the deduplicated list of target [`EntryKind`]s specified by `self.kind` and
    /// `self.kinds`, preserving insertion order (`kind` first, followed by unique entries from
    /// `kinds`).
    #[must_use]
    pub fn resolved_kinds(&self) -> Vec<EntryKind> {
        let mut target_kinds =
            Vec::with_capacity(self.kinds.len() + usize::from(self.kind.is_some()));
        if let Some(k) = self.kind {
            target_kinds.push(k);
        }
        for &k in &self.kinds {
            if !target_kinds.contains(&k) {
                target_kinds.push(k);
            }
        }
        target_kinds
    }
}

#[must_use]
pub fn parse_dynamic_collection_rule(rule_json: Option<&str>) -> Option<DynamicCollectionRule> {
    let trimmed = rule_json.map(str::trim).filter(|s| !s.is_empty())?;
    serde_json::from_str::<DynamicCollectionRule>(trimmed).ok()
}

/// Evaluates whether an entry with `statuses` (its recorded `consumption_log` statuses) satisfies
/// `rule`, matching the SQL + creator semantics used across Rust and Kotlin.
#[must_use]
pub fn matches_dynamic_collection_rule(
    rule: &DynamicCollectionRule,
    kind: EntryKind,
    creators: &[String],
    release_year: Option<i32>,
    statuses: &[ConsumptionStatus],
) -> bool {
    let target_kinds = rule.resolved_kinds();
    if !target_kinds.is_empty() && !target_kinds.contains(&kind) {
        return false;
    }
    if let Some(consumed_flag) = rule.consumed {
        let has_consumed = statuses.contains(&ConsumptionStatus::Consumed);
        if consumed_flag != has_consumed {
            return false;
        }
    }
    if let Some(st) = rule.status
        && !statuses.contains(&st)
    {
        return false;
    }
    if let Some(yr) = rule.release_year
        && release_year != Some(yr)
    {
        return false;
    }
    if let Some(creator_needle) = rule.creator.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let lower_needle = creator_needle.to_lowercase();
        if !creators.iter().any(|c| c.to_lowercase().contains(&lower_needle)) {
            return false;
        }
    }
    true
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum ListStatusFilter {
    /// Started or finished (including implied-started albums with a started/finished track),
    /// plus entries that already have global comparisons in this list.
    Engaged,
    /// Explicitly finished (`consumed`).
    Consumed,
    /// Started (directly or via a started/finished track on an album), not yet finished.
    Started,
    /// All entries in the list regardless of consumption status.
    #[default]
    All,
}

impl ListStatusFilter {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Engaged => "engaged",
            Self::Consumed => "consumed",
            Self::Started => "started",
            Self::All => "all",
        }
    }

    #[must_use]
    pub fn parse_query(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "engaged" | "active" => Some(Self::Engaged),
            "consumed" | "finished" => Some(Self::Consumed),
            "started" => Some(Self::Started),
            "all" => Some(Self::All),
            _ => None,
        }
    }
}

/// Returns the default UI and ranking-pool status filter for a collection.
///
/// - Want queues always show all members.
/// - Generator lists and single-kind built-in dynamic lists with no extra predicates
///   (`{"kind":"<k>"}`, with no `kinds`, `consumed`, `status`, `release_year`, or `creator`)
///   default to [`ListStatusFilter::Engaged`].
/// - Custom manual lists (e.g. `Starred`) and custom dynamic lists with extra predicates
///   default to [`ListStatusFilter::All`].
#[must_use]
pub fn default_list_status_filter(
    role: CollectionRole,
    rule_json: Option<&str>,
    has_generator: bool,
) -> ListStatusFilter {
    if role == CollectionRole::Want {
        return ListStatusFilter::All;
    }
    if has_generator {
        return ListStatusFilter::Engaged;
    }
    if let Some(rule) = parse_dynamic_collection_rule(rule_json)
        && rule.kind.is_some()
        && rule.kinds.is_empty()
        && rule.consumed.is_none()
        && rule.status.is_none()
        && rule.release_year.is_none()
        && rule.creator.as_deref().map(str::trim).is_none_or(str::is_empty)
    {
        return ListStatusFilter::Engaged;
    }
    ListStatusFilter::All
}

/// Resolved target of a known Queue / legacy `want:*` collection alias.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WantTargetAlias {
    /// Canonical Queue across all entry kinds (e.g. `"queue"`, `"read"`, `"want:read"`).
    All,
    /// Legacy kind-specific want alias (e.g. `"want:movies"`, `"want:videos"`, or `"movies"` in
    /// want context) that resolves to the canonical Queue and implies an [`EntryKind`] filter.
    Kind(EntryKind),
}

impl WantTargetAlias {
    #[must_use]
    pub const fn implied_kind(self) -> Option<EntryKind> {
        match self {
            Self::All => None,
            Self::Kind(kind) => Some(kind),
        }
    }
}

/// Returns `true` when `(id, slug, role)` identifies a canonical or legacy `want` collection
/// that should fold into `WANT_TO_READ_COLLECTION_ID`.
///
/// Explicitly returns `false` for non-want protected system collections (`Starred`, `Up Next`)
/// so callers never silently fold a protected system list into Queue.
#[must_use]
pub fn is_want_collection_identity(
    id: Option<&str>,
    slug: Option<&str>,
    role: CollectionRole,
) -> bool {
    if id.map(str::trim).is_some_and(|raw| {
        raw.eq_ignore_ascii_case(STARRED_COLLECTION_ID)
            || raw.eq_ignore_ascii_case(UP_NEXT_COLLECTION_ID)
    }) {
        return false;
    }
    if slug
        .map(str::trim)
        .is_some_and(|s| s.eq_ignore_ascii_case("starred") || s.eq_ignore_ascii_case("up_next"))
    {
        return false;
    }
    role == CollectionRole::Want
        || slug
            .map(str::trim)
            .is_some_and(|s| s.len() >= 5 && s.as_bytes()[..5].eq_ignore_ascii_case(b"want:"))
        || id
            .map(str::trim)
            .is_some_and(|raw| is_canonical_queue_id(raw) || is_legacy_want_collection_id(raw))
}

/// Resolves a known Queue / legacy `want:*` collection target alias.
///
/// Returns `None` when `raw` is not a recognized Queue alias (unknown slugs return `404 NotFound`).
#[must_use]
pub fn resolve_want_target_alias(raw: &str, want_context: bool) -> Option<WantTargetAlias> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if is_canonical_queue_id(trimmed) {
        return Some(WantTargetAlias::All);
    }
    if let Some(legacy_slug) = legacy_want_slug_for_collection_id(trimmed) {
        return resolve_want_suffix(legacy_slug.strip_prefix("want:").unwrap_or(legacy_slug));
    }

    let norm = trimmed.to_ascii_lowercase().replace('-', "_");
    if let Some(suffix) = norm.strip_prefix("want:") {
        return resolve_want_suffix(suffix);
    }

    if matches!(norm.as_str(), "queue" | "read") {
        return Some(WantTargetAlias::All);
    }
    if want_context {
        return resolve_want_suffix(&norm);
    }
    None
}

fn resolve_want_suffix(suffix: &str) -> Option<WantTargetAlias> {
    if suffix.is_empty() {
        return None;
    }
    if matches!(suffix, "read" | "queue" | "watch" | "listen" | "play") {
        return Some(WantTargetAlias::All);
    }
    if suffix == "read_books" {
        return Some(WantTargetAlias::Kind(EntryKind::Book));
    }
    if let Ok(kind) = EntryKind::parse_flexible(suffix)
        && kind != EntryKind::Collection
    {
        return Some(WantTargetAlias::Kind(kind));
    }
    None
}

#[must_use]
fn slugify_title(title: &str) -> String {
    let mut out = String::with_capacity(title.len());
    let mut prev_sep = false;
    for ch in title.chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
            prev_sep = false;
        } else if !prev_sep && !out.is_empty() {
            out.push('_');
            prev_sep = true;
        }
    }
    while out.ends_with('_') {
        out.pop();
    }
    out
}

/// Derives `(clean_title, derived_slug, deterministic_collection_id)` for a manual `List` or `Want`
/// collection. Returns `Err(message)` when the title, role, or derived slug is invalid.
pub fn derive_manual_collection_slug_and_id(
    title: &str,
    slug: Option<&str>,
    role: CollectionRole,
) -> std::result::Result<(String, String, String), String> {
    let clean_title = title.trim();
    if clean_title.is_empty() {
        return Err("Collection title cannot be empty".to_owned());
    }
    if !matches!(role, CollectionRole::List | CollectionRole::Want) {
        return Err("Custom collections must have role 'list' or 'want'".to_owned());
    }

    let raw_source = slug.map(str::trim).filter(|s| !s.is_empty()).unwrap_or(clean_title);
    let slug_input = if role == CollectionRole::Want
        && raw_source.get(..5).is_some_and(|prefix| prefix.eq_ignore_ascii_case("want:"))
    {
        &raw_source[5..]
    } else {
        raw_source
    };
    let base_slug = slugify_title(slug_input);
    if base_slug.is_empty() {
        return Err("Collection slug cannot be empty".to_owned());
    }

    let (derived_slug, id) = if role == CollectionRole::Want {
        (WANT_TO_READ_SLUG.to_owned(), WANT_TO_READ_COLLECTION_ID.to_owned())
    } else {
        let det_id = deterministic_system_collection_id(&format!("custom:{base_slug}"));
        (base_slug, det_id)
    };

    Ok((clean_title.to_owned(), derived_slug, id))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_archive_batch_scope_from_request() {
        assert_eq!(ArchiveBatchScope::from_request(&[], None, false), None);
        assert_eq!(ArchiveBatchScope::from_request(&["  ".to_string()], Some(" "), false), None);

        let all_unread = ArchiveBatchScope::from_request(&[], None, true);
        assert_eq!(all_unread, Some(ArchiveBatchScope::AllUnread));
        assert_eq!(all_unread.as_ref().and_then(ArchiveBatchScope::feed_id), None);

        let feed_unread = ArchiveBatchScope::from_request(&[], Some(" feed-1 "), true);
        assert_eq!(feed_unread, Some(ArchiveBatchScope::Feed { feed_id: "feed-1".to_string() }));
        assert_eq!(feed_unread.as_ref().and_then(ArchiveBatchScope::feed_id), Some("feed-1"));

        let items = ArchiveBatchScope::from_request(
            &[" id-1 ".to_string(), String::new(), "id-2".to_string()],
            Some("feed-2"),
            true,
        );
        assert_eq!(
            items,
            Some(ArchiveBatchScope::Items {
                item_ids: vec!["id-1".to_string(), "id-2".to_string()],
                feed_id: Some("feed-2".to_string()),
            })
        );
        assert_eq!(items.as_ref().and_then(ArchiveBatchScope::feed_id), Some("feed-2"));
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_entry_kind_all_roundtrip_and_parent_mapping() {
        assert_eq!(EntryKind::ALL.len(), 15);
        for kind in EntryKind::ALL {
            assert_eq!(EntryKind::parse_flexible(kind.as_str()).unwrap(), kind);
            let _ = kind.default_content_type();
        }
        assert_eq!(EntryKind::Song.parent_kind(), Some(EntryKind::Album));
        assert_eq!(EntryKind::PodcastEpisode.parent_kind(), Some(EntryKind::Podcast));
        assert_eq!(EntryKind::Article.parent_kind(), Some(EntryKind::Publication));
        assert_eq!(EntryKind::Video.parent_kind(), Some(EntryKind::Channel));
        assert_eq!(EntryKind::Movie.parent_kind(), None);
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_consumption_status_from_str_and_display_label() {
        assert_eq!("consumed".parse::<ConsumptionStatus>().unwrap(), ConsumptionStatus::Consumed);
        assert_eq!("finished".parse::<ConsumptionStatus>().unwrap(), ConsumptionStatus::Consumed);
        assert_eq!("started".parse::<ConsumptionStatus>().unwrap(), ConsumptionStatus::Started);
        assert_eq!("abandoned".parse::<ConsumptionStatus>().unwrap(), ConsumptionStatus::Abandoned);
        assert_eq!("skipped".parse::<ConsumptionStatus>().unwrap(), ConsumptionStatus::Abandoned);
        assert!("bogus".parse::<ConsumptionStatus>().is_err());

        assert_eq!(ConsumptionStatus::Consumed.display_label(), "Finished");
        assert_eq!(ConsumptionStatus::Started.display_label(), "Started");
        assert_eq!(ConsumptionStatus::Abandoned.display_label(), "Skipped");
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_hex_color_parse_optional_and_tolerant_read() {
        assert_eq!(HexColor::parse("#3b82f6").unwrap().as_str(), "#3b82f6");
        assert_eq!(HexColor::parse("  #ABCDEF  ").unwrap().as_str(), "#abcdef");
        assert_eq!(HexColor::parse_optional(None).unwrap(), None);
        assert_eq!(HexColor::parse_optional(Some("")).unwrap(), None);
        assert_eq!(HexColor::parse_optional(Some("   \t ")).unwrap(), None);
        assert_eq!(
            HexColor::parse_optional(Some("#10B981")).unwrap().as_ref().map(HexColor::as_str),
            Some("#10b981")
        );

        for invalid in ["not-a-color", "javascript:alert(1)", "#12345", "#123", "#gggggg", "3b82f6"]
        {
            assert!(HexColor::parse(invalid).is_err(), "expected '{invalid}' to fail");
            assert!(HexColor::parse_optional(Some(invalid)).is_err());
            assert_eq!(HexColor::from_stored_tolerant(Some(invalid)), None);
        }

        assert_eq!(
            HexColor::from_stored_tolerant(Some(" #AA11BB ")).as_ref().map(HexColor::as_str),
            Some("#aa11bb")
        );
        assert_eq!(HexColor::from_stored_tolerant(Some("   ")), None);
        assert_eq!(HexColor::from_stored_tolerant(None), None);
    }

    #[test]
    fn test_list_status_filter_parse_and_defaults() {
        assert_eq!(ListStatusFilter::parse_query("engaged"), Some(ListStatusFilter::Engaged));
        assert_eq!(ListStatusFilter::parse_query(" ACTIVE "), Some(ListStatusFilter::Engaged));
        assert_eq!(ListStatusFilter::parse_query("consumed"), Some(ListStatusFilter::Consumed));
        assert_eq!(ListStatusFilter::parse_query("Finished"), Some(ListStatusFilter::Consumed));
        assert_eq!(ListStatusFilter::parse_query("started"), Some(ListStatusFilter::Started));
        assert_eq!(ListStatusFilter::parse_query("all"), Some(ListStatusFilter::All));
        assert_eq!(ListStatusFilter::parse_query("bogus"), None);

        // Want queues always default to All even if generator flag were set.
        assert_eq!(
            default_list_status_filter(CollectionRole::Want, None, false),
            ListStatusFilter::All
        );
        assert_eq!(
            default_list_status_filter(CollectionRole::Want, None, true),
            ListStatusFilter::All
        );
        // Generator lists default to Engaged.
        assert_eq!(
            default_list_status_filter(CollectionRole::List, None, true),
            ListStatusFilter::Engaged
        );
        // Plain custom manual lists default to All.
        assert_eq!(
            default_list_status_filter(CollectionRole::List, None, false),
            ListStatusFilter::All
        );
        // Built-in single-kind dynamic lists default to Engaged.
        assert_eq!(
            default_list_status_filter(CollectionRole::List, Some(r#"{"kind":"album"}"#), false),
            ListStatusFilter::Engaged
        );
        // Custom dynamic lists with any extra predicate default to All.
        for rule in [
            r#"{"kind":"album","consumed":true}"#,
            r#"{"kind":"album","status":"started"}"#,
            r#"{"kind":"movie","release_year":1999}"#,
            r#"{"kind":"movie","creator":"Christopher Nolan"}"#,
            r#"{"creator":"Christopher Nolan"}"#,
            r#"{"kinds":["movie","tv"]}"#,
        ] {
            assert_eq!(
                default_list_status_filter(CollectionRole::List, Some(rule), false),
                ListStatusFilter::All,
                "expected All default for rule {rule}"
            );
        }
    }

    #[test]
    #[expect(clippy::unwrap_used, clippy::too_many_lines)]
    fn test_podcast_feed_settings_validation_and_patch_deserialization() {
        assert_eq!(NewEpisodesAction::default(), NewEpisodesAction::Inbox);
        assert_eq!("queue_top".parse::<NewEpisodesAction>().unwrap(), NewEpisodesAction::QueueTop);
        assert_eq!(
            "queue-bottom".parse::<NewEpisodesAction>().unwrap(),
            NewEpisodesAction::QueueBottom
        );
        assert!("bogus".parse::<NewEpisodesAction>().is_err());

        assert_eq!(VolumeBoost::default(), VolumeBoost::HeavyBoost);
        for (raw, expected) in [
            ("off", VolumeBoost::Off),
            ("light_reduction", VolumeBoost::LightReduction),
            ("heavy-reduction", VolumeBoost::HeavyReduction),
            ("light_boost", VolumeBoost::LightBoost),
            ("medium-boost", VolumeBoost::MediumBoost),
            ("heavy_boost", VolumeBoost::HeavyBoost),
        ] {
            let parsed: VolumeBoost = raw.parse().unwrap();
            assert_eq!(parsed, expected);
            assert_eq!(parsed.as_str().parse::<VolumeBoost>().unwrap(), expected);
            let serialized = serde_json::to_string(&expected).unwrap();
            assert_eq!(serialized, format!("\"{}\"", expected.as_str()));
            assert_eq!(serde_json::from_str::<VolumeBoost>(&serialized).unwrap(), expected);
        }
        assert!("invalid_boost".parse::<VolumeBoost>().is_err());

        // Double-option deserialization distinguishes omitted vs null vs value
        let omitted: PodcastFeedSettingsPatch = serde_json::from_str("{}").unwrap();
        assert!(omitted.is_empty());
        assert_eq!(omitted.custom_playback_speed, None);
        assert_eq!(omitted.skip_silence, None);
        assert_eq!(omitted.volume_boost, None);
        assert_eq!(omitted.min_duration_secs, None);

        let cleared: PodcastFeedSettingsPatch = serde_json::from_str(
            r#"{"custom_playback_speed": null, "skip_silence": null, "volume_boost": null, "min_duration_secs": null}"#,
        )
        .unwrap();
        assert!(!cleared.is_empty());
        assert_eq!(cleared.custom_playback_speed, Some(None));
        assert_eq!(cleared.skip_silence, Some(None));
        assert_eq!(cleared.volume_boost, Some(None));
        assert_eq!(cleared.min_duration_secs, Some(None));

        let set = serde_json::from_str::<PodcastFeedSettingsPatch>(
            r#"{
                "auto_download_episodes": true,
                "custom_playback_speed": 1.75,
                "skip_intro_secs": 30,
                "skip_ending_secs": 45,
                "skip_silence": true,
                "volume_boost": "medium_boost",
                "new_episodes_action": "queue_top",
                "include_filter": "  interview  ",
                "exclude_filter": "  trailer  ",
                "min_duration_secs": 600
            }"#,
        )
        .unwrap()
        .validate_and_normalize()
        .unwrap();
        let applied = set.apply_to(PodcastFeedSettings::default());
        assert!(applied.auto_download_episodes);
        assert_eq!(applied.custom_playback_speed, Some(1.75));
        assert_eq!(applied.skip_intro_secs, 30);
        assert_eq!(applied.skip_ending_secs, 45);
        assert_eq!(applied.skip_silence, Some(true));
        assert_eq!(applied.volume_boost, Some(VolumeBoost::MediumBoost));
        assert_eq!(applied.new_episodes_action, NewEpisodesAction::QueueTop);
        assert_eq!(applied.include_filter, "interview");
        assert_eq!(applied.exclude_filter, "trailer");
        assert_eq!(applied.min_duration_secs, Some(600));

        // Applying explicit nulls clears nullable fields
        let after_clear = cleared.apply_to(applied);
        assert_eq!(after_clear.custom_playback_speed, None);
        assert_eq!(after_clear.skip_silence, None);
        assert_eq!(after_clear.volume_boost, None);
        assert_eq!(after_clear.min_duration_secs, None);

        // Out-of-range values rejected
        assert!(
            PodcastFeedSettingsPatch {
                custom_playback_speed: Some(Some(0.4)),
                ..Default::default()
            }
            .validate_and_normalize()
            .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch {
                custom_playback_speed: Some(Some(3.6)),
                ..Default::default()
            }
            .validate_and_normalize()
            .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch {
                custom_playback_speed: Some(Some(f64::NAN)),
                ..Default::default()
            }
            .validate_and_normalize()
            .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch { skip_intro_secs: Some(-1), ..Default::default() }
                .validate_and_normalize()
                .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch { skip_ending_secs: Some(3601), ..Default::default() }
                .validate_and_normalize()
                .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch { min_duration_secs: Some(Some(-5)), ..Default::default() }
                .validate_and_normalize()
                .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch {
                min_duration_secs: Some(Some(86_401)),
                ..Default::default()
            }
            .validate_and_normalize()
            .is_err()
        );
        assert!(
            PodcastFeedSettingsPatch {
                include_filter: Some("a".repeat(PODCAST_FILTER_MAX_CHARS + 1)),
                ..Default::default()
            }
            .validate_and_normalize()
            .is_err()
        );

        // 0 clears min_duration_secs to None, and float speeds round cleanly to 2 decimal places
        let zero_dur_and_f32_speed = PodcastFeedSettingsPatch {
            custom_playback_speed: Some(Some(f64::from(1.1_f32))),
            min_duration_secs: Some(Some(0)),
            ..Default::default()
        }
        .validate_and_normalize()
        .unwrap();
        assert_eq!(zero_dur_and_f32_speed.custom_playback_speed, Some(Some(1.1)));
        assert_eq!(zero_dur_and_f32_speed.min_duration_secs, Some(None));

        // Sync sanitization tolerantly clamps out-of-range values and treats <= 0 min_duration as None
        let sanitized = PodcastFeedSettings {
            auto_download_episodes: true,
            custom_playback_speed: Some(f64::from(1.1_f32)),
            skip_intro_secs: -10,
            skip_ending_secs: 9999,
            skip_silence: Some(false),
            volume_boost: Some(VolumeBoost::LightBoost),
            new_episodes_action: NewEpisodesAction::QueueBottom,
            include_filter: format!("  {}  ", "x".repeat(PODCAST_FILTER_MAX_CHARS + 50)),
            exclude_filter: " bonus ".to_owned(),
            min_duration_secs: Some(0),
        }
        .sanitize_for_sync();
        assert_eq!(sanitized.custom_playback_speed, Some(1.1));
        assert_eq!(sanitized.skip_intro_secs, 0);
        assert_eq!(sanitized.skip_ending_secs, PODCAST_SKIP_SECS_MAX);
        assert_eq!(sanitized.volume_boost, Some(VolumeBoost::LightBoost));
        assert_eq!(sanitized.include_filter.chars().count(), PODCAST_FILTER_MAX_CHARS);
        assert_eq!(sanitized.exclude_filter, "bonus");
        assert_eq!(sanitized.min_duration_secs, None);
    }

    #[test]
    fn test_collection_role_parse_manual_and_resolved_kinds() {
        assert_eq!(CollectionRole::parse_manual("list"), Some(CollectionRole::List));
        assert_eq!(CollectionRole::parse_manual(" WANT "), Some(CollectionRole::Want));
        assert_eq!(CollectionRole::parse_manual("system"), None);
        assert_eq!(CollectionRole::parse_manual("tag"), None);
        assert_eq!(CollectionRole::parse_manual("feed"), None);
        assert_eq!(CollectionRole::parse_manual(""), None);

        let rule = DynamicCollectionRule {
            kind: Some(EntryKind::Album),
            kinds: vec![EntryKind::Book, EntryKind::Album, EntryKind::Movie, EntryKind::Book],
            ..Default::default()
        };
        assert_eq!(
            rule.resolved_kinds(),
            vec![EntryKind::Album, EntryKind::Book, EntryKind::Movie]
        );
        assert_eq!(DynamicCollectionRule::default().resolved_kinds(), Vec::<EntryKind>::new());
    }

    #[test]
    #[expect(clippy::unwrap_used)]
    fn test_unified_queue_want_slugs_and_aliases() {
        for kind in EntryKind::ALL {
            if kind == EntryKind::Collection {
                assert_eq!(kind.default_want_slug(), None);
            } else {
                assert_eq!(kind.default_want_slug(), Some(WANT_TO_READ_SLUG));
            }
        }

        let (_, slug, id) = derive_manual_collection_slug_and_id(
            "Want: Movies",
            Some("want:movies"),
            CollectionRole::Want,
        )
        .unwrap();
        assert_eq!(slug, WANT_TO_READ_SLUG);
        assert_eq!(id, WANT_TO_READ_COLLECTION_ID);

        let (_, slug2, id2) =
            derive_manual_collection_slug_and_id("Weekend Watch", None, CollectionRole::Want)
                .unwrap();
        assert_eq!(slug2, WANT_TO_READ_SLUG);
        assert_eq!(id2, WANT_TO_READ_COLLECTION_ID);

        assert_eq!(resolve_want_target_alias("queue", false), Some(WantTargetAlias::All));
        assert_eq!(resolve_want_target_alias("queue", true), Some(WantTargetAlias::All));
        assert_eq!(resolve_want_target_alias("read", false), Some(WantTargetAlias::All));
        assert_eq!(resolve_want_target_alias("want:read", false), Some(WantTargetAlias::All));
        assert_eq!(
            resolve_want_target_alias(WANT_TO_READ_COLLECTION_ID, false),
            Some(WantTargetAlias::All)
        );
        assert_eq!(
            resolve_want_target_alias("want:videos", false),
            Some(WantTargetAlias::Kind(EntryKind::Video))
        );
        assert_eq!(
            resolve_want_target_alias("want:movies", false),
            Some(WantTargetAlias::Kind(EntryKind::Movie))
        );
        assert_eq!(
            resolve_want_target_alias("want:read_books", false),
            Some(WantTargetAlias::Kind(EntryKind::Book))
        );
        assert_eq!(resolve_want_target_alias("want:watch", false), Some(WantTargetAlias::All));
        assert_eq!(
            resolve_want_target_alias("movies", true),
            Some(WantTargetAlias::Kind(EntryKind::Movie))
        );
        assert_eq!(resolve_want_target_alias("movies", false), None);
        assert_eq!(resolve_want_target_alias("nonexistent-queue", true), None);
        assert_eq!(resolve_want_target_alias("want:nonexistent-queue", true), None);
        assert_eq!(resolve_want_target_alias("starred", true), None);
        let legacy_movies_id = deterministic_system_collection_id("want:movies");
        assert_eq!(
            resolve_want_target_alias(&legacy_movies_id, false),
            Some(WantTargetAlias::Kind(EntryKind::Movie))
        );
        assert_eq!(
            resolve_want_target_alias(&WANT_TO_READ_COLLECTION_ID.to_ascii_uppercase(), false),
            Some(WantTargetAlias::All)
        );
        for &legacy_slug in crate::identity::LEGACY_WANT_SLUGS {
            assert!(
                resolve_want_target_alias(legacy_slug, false).is_some(),
                "every LEGACY_WANT_SLUGS entry must resolve: {legacy_slug}"
            );
        }

        // `is_want_collection_identity` never folds Starred or Up Next into Queue.
        assert!(!is_want_collection_identity(
            Some(STARRED_COLLECTION_ID),
            None,
            CollectionRole::Want
        ));
        assert!(!is_want_collection_identity(
            Some(UP_NEXT_COLLECTION_ID),
            Some("up_next"),
            CollectionRole::Want
        ));
        assert!(is_want_collection_identity(
            Some(&WANT_TO_READ_COLLECTION_ID.to_ascii_uppercase()),
            None,
            CollectionRole::List
        ));
        assert!(is_want_collection_identity(None, Some("WANT:movies"), CollectionRole::System));
        assert_eq!(EntryKind::parse_media_filter("movies").unwrap(), EntryKind::Movie);
        assert!(EntryKind::parse_media_filter("collection").is_err());
        assert_eq!(EntryKind::parse_optional_media_filter(Some("  ")).unwrap(), None);
    }
}
