use std::{
    collections::HashSet,
    sync::{Arc, LazyLock},
    time::Duration,
};

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        FEED_SETTING_FEED_TITLE, FEED_SETTING_FEED_TYPE, stamp_user_edited_feed_settings_changed,
    },
    hrw::normalize_consecutive_failures,
    identity::{deterministic_feed_id, feed_natural_key},
    url_guard::is_syncable_public_url,
};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};
use url::Url;

use super::{
    ActivityEntityType, ContentType, DbError, DbResult as Result, EntryKind, FeedType, ItemRepo,
    SyncRepo, WriteLock, WriteTx,
    entries_core::{self, is_canonical_plus_utc_ts_sql},
    group_state_cte::GroupStateCteSet,
    query_util::{exec_chunked_with_size, fetch_chunked_by_ids, fetch_chunked_scalar_by_ids},
    read_cache::ClockedReadCache,
};
use crate::{
    domain::{
        NewEpisodesAction, OpmlOutline, PodcastFeedSettings, PodcastFeedSettingsPatch, VolumeBoost,
    },
    feeds::{PodcastEpisodeMeta, is_placeholder_feed_title, is_url_placeholder_feed_title},
    util::{clock::now_utc, media_urls::extract_youtube_channel_id},
};

mod poll;
mod search;
#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests;

/// Read-only feed subscription projection over the unified `entries` + `collection_specs`
/// (`mode = 'feed'`, `collection_role = 'feed'`) + `feed_sources` tables.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_field_names, clippy::struct_excessive_bools)]
pub struct Feed {
    pub id: String,
    pub feed_type: FeedType,
    pub url: Url,
    #[serde(default)]
    pub site_url: Option<String>,
    pub title: Option<String>,
    pub description: Option<String>,
    #[serde(default)]
    pub thumbnail_url: Option<String>,
    pub language: Option<String>,
    pub poll_interval: i64,
    pub last_polled: Option<UtcDateTime>,
    #[serde(default)]
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    #[serde(default)]
    pub last_error_by: Option<String>,
    #[serde(default)]
    pub consecutive_failures: i64,
    pub is_active: bool,
    #[serde(default)]
    pub include_shorts: bool,
    #[serde(default)]
    pub fetch_full_content: bool,
    #[serde(default = "crate::util::default_true")]
    pub show_in_inbox: bool,
    #[serde(flatten)]
    pub podcast_settings: PodcastFeedSettings,
    pub created_at: UtcDateTime,
    pub unread_count: i64,
    #[serde(default)]
    pub consumed_count: i64,
    #[serde(default)]
    pub entry_count: i64,
    #[serde(default)]
    pub latest_entry_at: Option<UtcDateTime>,
}

macro_rules! feed_select_sql {
    ($stats_cols:literal, $tail:literal) => {
        concat!(
            "SELECT fs.collection_id AS id,
       fs.source_type AS feed_type,
       fs.feed_url AS url,
       fs.site_url,
       fs.feed_title AS title,
       e.summary AS description,
       e.thumbnail_url,
       fs.language,
       fs.poll_interval,
       fs.last_polled_at AS last_polled,
       fs.last_polled_by,
       fs.last_error,
       fs.last_error_by,
       fs.consecutive_failures,
       fs.is_active,
       fs.include_shorts,
       fs.fetch_full_content,
       fs.show_in_inbox,
       fs.auto_download_episodes,
       fs.custom_playback_speed,
       fs.skip_intro_secs,
       fs.skip_ending_secs,
       fs.skip_silence,
       fs.volume_boost,
       fs.new_episodes_action,
       fs.include_filter,
       fs.exclude_filter,
       fs.min_duration_secs,
       e.created_at,
       ",
            $stats_cols,
            "
FROM feed_sources fs
JOIN entries e ON e.id = fs.collection_id
",
            $tail
        )
    };
}

const FEED_SELECT_STATS_PREFIX: &str = feed_select_sql!(
    "COALESCE(stats.packed_counts >> 32, 0) AS unread_count,
       COALESCE(stats.packed_counts & 4294967295, 0) AS consumed_count,
       COALESCE(stats.entry_count, 0) AS entry_count,
       stats.latest_entry_at",
    ""
);

pub(super) fn build_feed_select_with_stats_sql(
    leading_ctes: Option<&str>,
    stats_group_col: &str,
    stats_from: &str,
    stats_extra_where: &str,
    outer_tail: &str,
) -> String {
    let live_item_sql = entries_core::IS_LIVE_ENTRY_ID_CE_SQL;
    let canonical_sort_ts_sql = is_canonical_plus_utc_ts_sql!("es.sort_ts");
    let group_ctes = GroupStateCteSet::empty()
        .with_dismissed()
        .with_consumed()
        .with_rebroadcast_shadow()
        .render_ctes();
    let with_prefix = leading_ctes.map_or_else(
        || format!("WITH {group_ctes}\n"),
        |extra| format!("WITH {extra},\n{group_ctes}\n"),
    );
    // Stream `GROUP BY {stats_group_col}` directly in `collection_id` index order with:
    // 1. ZERO `TEMP B-TREE FOR GROUP BY`.
    // 2. ZERO unconditional `JOIN entries` across all 60k+ feed rows (`_merged` excludes merged
    //    rows, `IS_LIVE_ENTRY_ID_CE_SQL` short-circuits on `es.inbox_state`, and `es.sort_ts`
    //    supplies `latest_entry_at` directly whenever canonical `+00:00`, falling back to a scalar
    //    `entries` lookup only for missing `entry_state` or non-canonical/malformed timestamps).
    // 3. Single `EXISTS (consumption_log)` probe per row (bit-packing `unread_count` in the upper
    //    32 bits and `consumed_count` in the lower 32 bits of one `SUM(CASE ... END)` so SQLite
    //    cannot duplicate the subquery via flattening).
    format!(
        "{with_prefix}{FEED_SELECT_STATS_PREFIX}LEFT JOIN (
    SELECT {stats_group_col} AS collection_id,
           SUM(CASE
               WHEN ce.entry_id IN (SELECT id FROM _prop_c)
                 OR EXISTS (
                     SELECT 1 FROM consumption_log cl_gc
                     WHERE cl_gc.entry_id = ce.entry_id AND cl_gc.status = 'consumed'
                 )
               THEN 1
               WHEN es.inbox_state = 'unread'
                AND ce.entry_id NOT IN (SELECT id FROM _unread_excl)
               THEN 4294967296
               ELSE 0
           END) AS packed_counts,
           COUNT(*) AS entry_count,
           MAX(CASE
               WHEN {canonical_sort_ts_sql} THEN es.sort_ts
               ELSE (
                   SELECT COALESCE(
                       strftime('%Y-%m-%dT%H:%M:%f+00:00', NULLIF(TRIM(i_ts.published_at), '')),
                       strftime('%Y-%m-%dT%H:%M:%f+00:00', NULLIF(TRIM(i_ts.created_at), ''))
                   )
                   FROM entries i_ts
                   WHERE i_ts.id = ce.entry_id
               )
           END) AS latest_entry_at
    {stats_from}
    LEFT JOIN entry_state es ON es.entry_id = ce.entry_id
    WHERE ce.entry_id NOT IN (SELECT id FROM _merged)
      AND {live_item_sql}{stats_extra_where}
    GROUP BY {stats_group_col}
) stats ON stats.collection_id = fs.collection_id
{outer_tail}"
    )
}

static FEED_SELECT_BY_ID_SQL: LazyLock<String> = LazyLock::new(|| {
    build_feed_select_with_stats_sql(
        None,
        "ce.collection_id",
        "FROM collection_entries ce",
        "\n      AND ce.collection_id = ?1",
        "WHERE fs.collection_id = ?1",
    )
});

static FEED_SELECT_ALL_SQL: LazyLock<String> = LazyLock::new(|| {
    build_feed_select_with_stats_sql(
        None,
        "fs_s.collection_id",
        "FROM feed_sources fs_s
    CROSS JOIN collection_entries ce ON ce.collection_id = fs_s.collection_id",
        "",
        concat!(
            "ORDER BY COALESCE(stats.packed_counts & 4294967295, 0) DESC,\n",
            "         COALESCE(stats.entry_count, 0) DESC,\n",
            "         ",
            crate::db::sql_order_by_title!(
                "COALESCE(NULLIF(TRIM(fs.feed_title), ''), NULLIF(TRIM(e.title), ''), fs.feed_url)",
                "ASC"
            ),
            ",\n         fs.collection_id ASC",
        ),
    )
});

pub(super) const FEED_SELECT_ACTIVE_POLL_SQL: &str = feed_select_sql!(
    "0 AS unread_count,
       0 AS consumed_count,
       0 AS entry_count,
       NULL AS latest_entry_at",
    "WHERE fs.is_active = 1"
);

#[derive(sqlx::FromRow)]
#[expect(clippy::struct_excessive_bools)]
pub(super) struct RawFeedRow {
    id: String,
    feed_type: FeedType,
    url: String,
    site_url: Option<String>,
    title: Option<String>,
    description: Option<String>,
    thumbnail_url: Option<String>,
    language: Option<String>,
    poll_interval: i64,
    last_polled: Option<UtcDateTime>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    is_active: bool,
    include_shorts: bool,
    fetch_full_content: bool,
    show_in_inbox: bool,
    auto_download_episodes: bool,
    custom_playback_speed: Option<f64>,
    skip_intro_secs: i64,
    skip_ending_secs: i64,
    skip_silence: Option<bool>,
    volume_boost: Option<VolumeBoost>,
    new_episodes_action: NewEpisodesAction,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
    created_at: UtcDateTime,
    unread_count: i64,
    consumed_count: i64,
    entry_count: i64,
    latest_entry_at: Option<UtcDateTime>,
}

impl TryFrom<RawFeedRow> for Feed {
    type Error = sqlx::Error;

    fn try_from(raw: RawFeedRow) -> std::result::Result<Self, Self::Error> {
        let url = Url::parse(&raw.url).map_err(|e| sqlx::Error::ColumnDecode {
            index: "url".to_owned(),
            source: Box::new(e),
        })?;
        let consecutive_failures =
            normalize_consecutive_failures(raw.last_error.as_deref(), raw.consecutive_failures);
        Ok(Self {
            id: raw.id,
            feed_type: raw.feed_type,
            url,
            site_url: raw.site_url,
            title: raw.title,
            description: raw.description,
            thumbnail_url: raw.thumbnail_url,
            language: raw.language,
            poll_interval: raw.poll_interval,
            last_polled: raw.last_polled,
            last_polled_by: raw.last_polled_by,
            last_error: raw.last_error,
            last_error_by: raw.last_error_by,
            consecutive_failures,
            is_active: raw.is_active,
            include_shorts: raw.include_shorts,
            fetch_full_content: raw.fetch_full_content,
            show_in_inbox: raw.show_in_inbox,
            podcast_settings: PodcastFeedSettings {
                auto_download_episodes: raw.auto_download_episodes,
                custom_playback_speed: raw.custom_playback_speed,
                skip_intro_secs: raw.skip_intro_secs,
                skip_ending_secs: raw.skip_ending_secs,
                skip_silence: raw.skip_silence,
                volume_boost: raw.volume_boost,
                new_episodes_action: raw.new_episodes_action,
                include_filter: raw.include_filter,
                exclude_filter: raw.exclude_filter,
                min_duration_secs: raw.min_duration_secs,
            },
            created_at: raw.created_at,
            unread_count: raw.unread_count,
            consumed_count: raw.consumed_count,
            entry_count: raw.entry_count,
            latest_entry_at: raw.latest_entry_at,
        })
    }
}

#[derive(Debug, Clone)]
pub struct PollItemCandidate {
    pub title: String,
    pub url: Url,
    pub guid: Option<String>,
    pub creators: Vec<String>,
    pub published_at: Option<UtcDateTime>,
    pub summary: String,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub duration: Option<i64>,
    pub podcast_meta: Option<PodcastEpisodeMeta>,
    pub content_type: ContentType,
    pub has_shared_url: bool,
}

#[derive(Debug, Default, Clone)]
pub struct PollBatch {
    pub title: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub site_url: Option<String>,
    pub feed_thumbnail_url: Option<String>,
    pub items: Vec<PollItemCandidate>,
}

#[derive(Debug, Default, Clone, Copy)]
pub struct CreateFeedParams<'a> {
    pub title: Option<&'a str>,
    pub description: Option<&'a str>,
    pub site_url: Option<&'a str>,
    pub poll_interval: i64,
    pub include_shorts: Option<bool>,
    pub fetch_full_content: Option<bool>,
    pub show_in_inbox: Option<bool>,
    pub thumbnail_url: Option<&'a str>,
    pub podcast_settings: Option<&'a PodcastFeedSettingsPatch>,
    pub explicit_feed_type: Option<FeedType>,
    pub prefer_existing_title_on_reactivate: bool,
}

#[derive(Debug, Default, Clone, Copy)]
pub struct UpdateFeedParams<'a> {
    pub title: Option<&'a str>,
    pub poll_interval: Option<i64>,
    pub is_active: Option<bool>,
    pub feed_type: Option<FeedType>,
    pub url: Option<&'a Url>,
    pub include_shorts: Option<bool>,
    pub fetch_full_content: Option<bool>,
    pub show_in_inbox: Option<bool>,
    pub thumbnail_url: Option<&'a str>,
    pub podcast_settings: Option<&'a PodcastFeedSettingsPatch>,
    /// When `true`, omits stamping `"feed_title"` in `user_edited_feed_settings` (used when a
    /// title was auto-discovered during a URL update rather than typed by the user).
    pub skip_user_title_edit_tracking: bool,
}

impl UpdateFeedParams<'_> {
    fn has_changes(&self, clean_thumb: Option<&str>) -> bool {
        self.title.is_some()
            || self.poll_interval.is_some()
            || self.is_active.is_some()
            || self.feed_type.is_some()
            || self.url.is_some()
            || self.include_shorts.is_some()
            || self.fetch_full_content.is_some()
            || self.show_in_inbox.is_some()
            || clean_thumb.is_some()
            || self.podcast_settings.is_some_and(|p| !p.is_empty())
    }
}

#[derive(Debug, Clone)]
pub struct BackfillVideoCandidate {
    pub title: String,
    pub watch_url: Url,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub published_at: Option<UtcDateTime>,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackfillBatchCounts {
    pub inserted: usize,
    #[serde(default)]
    pub linked: usize,
    pub existing: usize,
    #[serde(default)]
    pub oldest_published_at: Option<UtcDateTime>,
}

pub(super) const fn entry_kind_for_feed_type(feed_type: FeedType) -> EntryKind {
    match feed_type {
        FeedType::Rss => EntryKind::Publication,
        FeedType::Podcast => EntryKind::Podcast,
        FeedType::Youtube => EntryKind::Channel,
        FeedType::Arxiv => EntryKind::Collection,
    }
}

/// Reclassifies RSS feed entries previously stamped as `podcast_episode` / `audio` back to
/// URL-derived `ContentType` and `EntryKind::for_feed_item(Some(FeedType::Rss), target_ct)`.
/// Returns the IDs of entries whose `kind` or `content_type` changed.
async fn reclassify_rss_audio_rows_in_tx(
    tx: &mut WriteTx<'_>,
    rows: Vec<(String, EntryKind, Option<ContentType>, Option<String>)>,
    now: UtcDateTime,
) -> std::result::Result<Vec<String>, sqlx::Error> {
    let mut mutated_ids = Vec::new();
    for (entry_id, existing_kind, existing_ct, entry_url) in rows {
        let target_ct = entry_url
            .as_deref()
            .and_then(|raw| Url::parse(raw.trim()).ok())
            .map_or(ContentType::Article, |parsed| roche_core::classify::classify_url(&parsed));
        let target_kind = EntryKind::for_feed_item(Some(FeedType::Rss), target_ct);
        let content_type_changed = existing_ct.is_some_and(|ct| ct != target_ct);
        if content_type_changed {
            sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                .bind(target_ct)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
        }
        if existing_kind != target_kind || content_type_changed {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(target_kind)
                .bind(now)
                .bind(&entry_hlc)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
            mutated_ids.push(entry_id);
        }
    }
    Ok(mutated_ids)
}

#[expect(clippy::struct_excessive_bools)]
pub struct NewFeedRow<'a> {
    pub id: &'a str,
    pub feed_url: &'a str,
    pub site_url: Option<&'a str>,
    pub feed_type: FeedType,
    pub title: Option<&'a str>,
    pub description: Option<&'a str>,
    pub thumbnail_url: Option<&'a str>,
    pub language: Option<&'a str>,
    pub poll_interval: i64,
    pub is_active: bool,
    pub include_shorts: bool,
    pub fetch_full_content: bool,
    pub show_in_inbox: bool,
    pub podcast_settings: PodcastFeedSettings,
    pub last_polled: Option<UtcDateTime>,
    pub last_polled_by: Option<&'a str>,
    pub last_error: Option<&'a str>,
    pub last_error_by: Option<&'a str>,
    pub consecutive_failures: i64,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub entry_hlc: Option<&'a str>,
    pub feed_hlc: Option<&'a str>,
}

#[derive(sqlx::FromRow)]
pub struct PodcastFeedSettingsColumns {
    pub auto_download_episodes: bool,
    pub custom_playback_speed: Option<f64>,
    pub skip_intro_secs: i64,
    pub skip_ending_secs: i64,
    pub skip_silence: Option<bool>,
    pub volume_boost: Option<VolumeBoost>,
    pub new_episodes_action: NewEpisodesAction,
    pub include_filter: String,
    pub exclude_filter: String,
    pub min_duration_secs: Option<i64>,
}

impl PodcastFeedSettingsColumns {
    pub fn to_sanitized(&self) -> PodcastFeedSettings {
        PodcastFeedSettings {
            auto_download_episodes: self.auto_download_episodes,
            custom_playback_speed: self.custom_playback_speed,
            skip_intro_secs: self.skip_intro_secs,
            skip_ending_secs: self.skip_ending_secs,
            skip_silence: self.skip_silence,
            volume_boost: self.volume_boost,
            new_episodes_action: self.new_episodes_action,
            include_filter: self.include_filter.clone(),
            exclude_filter: self.exclude_filter.clone(),
            min_duration_secs: self.min_duration_secs,
        }
        .sanitize_for_sync()
    }
}

#[derive(sqlx::FromRow)]
struct ExistingFeedUpdateMeta {
    feed_url: String,
    source_type: FeedType,
    feed_title: Option<String>,
    entry_title: String,
    entry_metadata_json: String,
    #[sqlx(flatten)]
    settings: PodcastFeedSettingsColumns,
}

struct FeedUpdateRequest<'a> {
    raw_title: Option<&'a str>,
    effective_incoming_title: Option<&'a str>,
    poll_interval: Option<i64>,
    is_active: Option<bool>,
    feed_type: Option<FeedType>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    show_in_inbox: Option<bool>,
    clean_thumb: Option<&'a str>,
    podcast_settings: Option<&'a PodcastFeedSettingsPatch>,
}

#[derive(Default)]
struct ReactivateFeedParams<'a> {
    url: &'a str,
    requested_feed_type: Option<FeedType>,
    title: Option<&'a str>,
    description: Option<&'a str>,
    site_url: Option<&'a str>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    show_in_inbox: Option<bool>,
    thumbnail_url: Option<&'a str>,
    podcast_settings: Option<&'a PodcastFeedSettingsPatch>,
    prefer_incoming_title: bool,
}

impl ReactivateFeedParams<'_> {
    fn resolve_title<'a>(&'a self, existing_feed_title: Option<&'a str>) -> Option<&'a str> {
        let clean_incoming = self
            .title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, self.url));
        let clean_existing = existing_feed_title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, self.url));
        let incoming_is_host_placeholder =
            clean_incoming.is_some_and(|t| is_placeholder_feed_title(Some(t), self.url));
        let existing_is_placeholder = is_placeholder_feed_title(clean_existing, self.url);
        if existing_is_placeholder {
            if incoming_is_host_placeholder {
                clean_existing.or(clean_incoming)
            } else {
                clean_incoming.or(clean_existing)
            }
        } else if self.prefer_incoming_title && !incoming_is_host_placeholder {
            clean_incoming.or(clean_existing)
        } else {
            clean_existing.or(clean_incoming)
        }
    }
}

struct FeedUrlUpdateState<'a> {
    current_feed_url: &'a str,
    url_changed: bool,
}

const MAX_CONFLICT_TITLE_CHARS: usize = 120;

#[derive(Debug, Clone, sqlx::FromRow)]
struct ConflictingFeedOwner {
    feed_url: String,
    feed_title: Option<String>,
    entry_title: Option<String>,
    is_active: bool,
}

impl ConflictingFeedOwner {
    fn normalize_candidate_title(raw: &str) -> String {
        let stripped = roche_core::math::strip_inline_math_delimiters(raw);
        stripped
            .chars()
            .map(|c| if c.is_control() { ' ' } else { c })
            .collect::<String>()
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    }

    fn truncate_display_title(title: String) -> String {
        if title.chars().count() > MAX_CONFLICT_TITLE_CHARS {
            let prefix: String = title.chars().take(MAX_CONFLICT_TITLE_CHARS).collect();
            format!("{}…", prefix.trim_end())
        } else {
            title
        }
    }

    fn clean_display_title(&self, new_url_str: &str) -> Option<String> {
        let candidates: Vec<String> = [self.feed_title.as_deref(), self.entry_title.as_deref()]
            .into_iter()
            .flatten()
            .map(Self::normalize_candidate_title)
            .filter(|t| {
                !t.is_empty()
                    && !is_url_placeholder_feed_title(t, &self.feed_url)
                    && !is_url_placeholder_feed_title(t, new_url_str)
            })
            .collect();
        // Prefer a real non-placeholder title over generic/hostname placeholders (e.g. if
        // `feed_title` is `"Share link"` while `entries.title` holds the real title), then
        // truncate only the winning title so >120-char URLs are filtered before truncation.
        candidates
            .iter()
            .find(|t| {
                !is_placeholder_feed_title(Some(t), &self.feed_url)
                    && !is_placeholder_feed_title(Some(t), new_url_str)
            })
            .cloned()
            .or_else(|| candidates.into_iter().next())
            .map(Self::truncate_display_title)
    }

    fn format_conflict_message(&self, new_url_str: &str) -> String {
        match (self.clean_display_title(new_url_str), self.is_active) {
            (Some(title), true) => format!("Another feed ('{title}') already uses '{new_url_str}'"),
            (Some(title), false) => {
                format!("Another feed ('{title}', paused) already uses '{new_url_str}'")
            }
            (None, false) => format!("Another paused feed already uses '{new_url_str}'"),
            (None, true) => format!("Another feed already uses '{new_url_str}'"),
        }
    }
}

const MAX_MIGRATION_GUARD_ENTRIES: u64 = 2_048;
const MIGRATION_GUARD_TTL: Duration = Duration::from_hours(24);
const MAX_TRACKED_MIGRATED_URLS_PER_FEED: usize = 8;
const MAX_MIGRATIONS_PER_WINDOW: usize = 8;

#[derive(Debug, Clone, Default)]
struct FeedMigrationHistory {
    recent_sources: Vec<String>,
    migration_count: usize,
}

/// Bounded per-database memory of recently migrated-away feed natural keys and per-feed migration
/// counts so misconfigured circular `301`/`308` redirects or `<itunes:new-feed-url>` cycles
/// (`A <-> B` or longer loops) never ping-pong.
#[derive(Debug, Clone)]
pub struct FeedMigrationGuard {
    history: moka::sync::Cache<String, FeedMigrationHistory>,
}

impl FeedMigrationGuard {
    #[must_use]
    pub(crate) fn new() -> Self {
        Self {
            history: moka::sync::Cache::builder()
                .max_capacity(MAX_MIGRATION_GUARD_ENTRIES)
                .time_to_live(MIGRATION_GUARD_TTL)
                .build(),
        }
    }

    fn would_loop(&self, feed_id: &str, target_nat_key: &str) -> bool {
        self.history.get(feed_id).is_some_and(|prev| {
            prev.migration_count >= MAX_MIGRATIONS_PER_WINDOW
                || prev.recent_sources.iter().any(|k| k == target_nat_key)
        })
    }

    fn record_migrated_from(&self, feed_id: &str, old_nat_key: String) {
        let mut entry = self.history.get(feed_id).unwrap_or_default();
        entry.migration_count = entry.migration_count.saturating_add(1);
        if !entry.recent_sources.iter().any(|k| k == &old_nat_key) {
            if entry.recent_sources.len() >= MAX_TRACKED_MIGRATED_URLS_PER_FEED {
                entry.recent_sources.remove(0);
            }
            entry.recent_sources.push(old_nat_key);
        }
        self.history.insert(feed_id.to_owned(), entry);
    }

    fn clear(&self, feed_id: &str) {
        self.history.invalidate(feed_id);
    }
}

pub struct FeedRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
    pub(crate) feeds_all_cache: &'a ClockedReadCache<Vec<Feed>>,
    pub(crate) migration_guard: &'a FeedMigrationGuard,
}

impl<'a> FeedRepo<'a> {
    #[must_use]
    pub(crate) const fn new(
        pool: &'a SqlitePool,
        write_lock: &'a WriteLock,
        feeds_all_cache: &'a ClockedReadCache<Vec<Feed>>,
        migration_guard: &'a FeedMigrationGuard,
    ) -> Self {
        Self { pool, write_lock, feeds_all_cache, migration_guard }
    }

    #[cfg(test)]
    pub async fn create(
        &self,
        feed_type: FeedType,
        url: &Url,
        title: Option<&str>,
        description: Option<&str>,
    ) -> Result<Feed> {
        self.create_with_params(
            feed_type,
            url,
            CreateFeedParams { title, description, poll_interval: 30, ..Default::default() },
        )
        .await
    }

    async fn apply_podcast_settings_patch_in_tx(
        conn: &mut SqliteConnection,
        feed_id: &str,
        patch: &PodcastFeedSettingsPatch,
        feed_hlc: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let (speed_set, speed_val) =
            patch.custom_playback_speed.map_or((false, None), |v| (true, v));
        let (silence_set, silence_val) = patch.skip_silence.map_or((false, None), |v| (true, v));
        let (boost_set, boost_val) = patch.volume_boost.map_or((false, None), |v| (true, v));
        let (min_dur_set, min_dur_val) =
            patch.min_duration_secs.map_or((false, None), |v| (true, v));
        sqlx::query(
            "UPDATE feed_sources
             SET auto_download_episodes = COALESCE(?, auto_download_episodes),
                 custom_playback_speed = CASE WHEN ? THEN ? ELSE custom_playback_speed END,
                 skip_intro_secs = COALESCE(?, skip_intro_secs),
                 skip_ending_secs = COALESCE(?, skip_ending_secs),
                 skip_silence = CASE WHEN ? THEN ? ELSE skip_silence END,
                 volume_boost = CASE WHEN ? THEN ? ELSE volume_boost END,
                 new_episodes_action = COALESCE(?, new_episodes_action),
                 include_filter = COALESCE(?, include_filter),
                 exclude_filter = COALESCE(?, exclude_filter),
                 min_duration_secs = CASE WHEN ? THEN ? ELSE min_duration_secs END,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(patch.auto_download_episodes)
        .bind(speed_set)
        .bind(speed_val)
        .bind(patch.skip_intro_secs)
        .bind(patch.skip_ending_secs)
        .bind(silence_set)
        .bind(silence_val)
        .bind(boost_set)
        .bind(boost_val)
        .bind(patch.new_episodes_action)
        .bind(patch.include_filter.as_deref())
        .bind(patch.exclude_filter.as_deref())
        .bind(min_dur_set)
        .bind(min_dur_val)
        .bind(feed_hlc)
        .bind(feed_id)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    #[expect(clippy::too_many_lines)]
    async fn reactivate_archived_feed_in_tx(
        tx: &mut WriteTx<'_>,
        params: &ReactivateFeedParams<'_>,
        now: UtcDateTime,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        #[derive(sqlx::FromRow)]
        struct ArchivedFeedMeta {
            collection_id: String,
            source_type: FeedType,
            feed_title: Option<String>,
            entry_title: String,
            entry_metadata_json: String,
            #[sqlx(flatten)]
            settings: PodcastFeedSettingsColumns,
        }

        let existing_archived: Option<ArchivedFeedMeta> = sqlx::query_as(
            "SELECT fs.collection_id, fs.source_type, fs.feed_title, e.title AS entry_title,
                    e.metadata_json AS entry_metadata_json,
                    fs.auto_download_episodes, fs.custom_playback_speed,
                    fs.skip_intro_secs, fs.skip_ending_secs, fs.skip_silence, fs.volume_boost,
                    fs.new_episodes_action, fs.include_filter, fs.exclude_filter,
                    fs.min_duration_secs
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.feed_url = ? AND fs.is_active = 0
             LIMIT 1",
        )
        .bind(params.url)
        .fetch_optional(tx.conn())
        .await?;

        let Some(archived) = existing_archived else {
            return Ok(None);
        };
        let existing_id = archived.collection_id;
        let existing_type = archived.source_type;
        let existing_feed_title = archived.feed_title;
        let existing_entry_title = archived.entry_title;

        let target_type = match (existing_type, params.requested_feed_type) {
            (FeedType::Rss, Some(FeedType::Podcast)) => FeedType::Podcast,
            (FeedType::Podcast, Some(FeedType::Rss)) => FeedType::Rss,
            _ => existing_type,
        };
        let target_kind = entry_kind_for_feed_type(target_type);
        let yt_channel_id = (target_type == FeedType::Youtube)
            .then(|| extract_youtube_channel_id(params.url))
            .flatten();
        let yt_channel_url =
            yt_channel_id.as_deref().map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let yt_url_match_key =
            yt_channel_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);

        let resolved_title = params.resolve_title(existing_feed_title.as_deref());
        let effective_fetch_full_content =
            if target_type == FeedType::Rss { params.fetch_full_content } else { Some(false) };

        let mut edited_setting_fields: Vec<&'static str> = Vec::new();
        if target_type != existing_type
            || (target_type == FeedType::Rss && params.fetch_full_content == Some(true))
        {
            edited_setting_fields.push(FEED_SETTING_FEED_TYPE);
        }
        if params.prefer_incoming_title
            && let Some(new_title) = resolved_title
            && (existing_feed_title.as_deref() != Some(new_title)
                || existing_entry_title != new_title)
        {
            edited_setting_fields.push(FEED_SETTING_FEED_TITLE);
        }

        let feed_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE feed_sources
             SET is_active = 1,
                 source_type = ?,
                 feed_title = ?,
                 site_url = COALESCE(?, site_url),
                 include_shorts = COALESCE(?, include_shorts),
                 fetch_full_content = COALESCE(?, fetch_full_content),
                 show_in_inbox = COALESCE(?, show_in_inbox),
                 consecutive_failures = 0,
                 last_error = NULL,
                 last_error_by = NULL,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(target_type)
        .bind(resolved_title)
        .bind(params.site_url)
        .bind(params.include_shorts)
        .bind(effective_fetch_full_content)
        .bind(params.show_in_inbox)
        .bind(&feed_hlc)
        .bind(&existing_id)
        .execute(tx.conn())
        .await?;

        if let Some(patch) = params.podcast_settings
            && !patch.is_empty()
        {
            let existing_settings = archived.settings.to_sanitized();
            edited_setting_fields.extend(patch.changed_setting_keys(&existing_settings));
            Self::apply_podcast_settings_patch_in_tx(tx.conn(), &existing_id, patch, &feed_hlc)
                .await?;
        }

        let (stamped_meta, meta_changed) = if edited_setting_fields.is_empty() {
            (String::new(), false)
        } else {
            stamp_user_edited_feed_settings_changed(
                &archived.entry_metadata_json,
                &edited_setting_fields,
            )
        };
        let next_meta_opt = meta_changed.then_some(stamped_meta.as_str());

        let entry_title_override = resolved_title.or_else(|| {
            is_url_placeholder_feed_title(&existing_entry_title, params.url).then_some(params.url)
        });
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET kind = ?,
                 title = COALESCE(?, title),
                 summary = COALESCE(?, summary),
                 url = COALESCE(?, url),
                 url_match_key = COALESCE(?, url_match_key),
                 thumbnail_url = COALESCE(?, thumbnail_url),
                 metadata_json = COALESCE(?, metadata_json),
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(target_kind)
        .bind(entry_title_override)
        .bind(params.description)
        .bind(yt_channel_url.as_deref())
        .bind(yt_url_match_key.as_deref())
        .bind(params.thumbnail_url)
        .bind(next_meta_opt)
        .bind(now)
        .bind(&entry_hlc)
        .bind(&existing_id)
        .execute(tx.conn())
        .await?;

        if let Some(cid) = yt_channel_id {
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), &existing_id, "youtube", &cid)
                .await?;
        }
        if target_type != existing_type {
            Self::reclassify_feed_items_for_type_change_in_tx(tx, &existing_id, target_type, now)
                .await?;
        }

        Ok(Some(existing_id))
    }

    #[expect(clippy::too_many_lines)]
    pub async fn create_with_params(
        &self,
        feed_type: FeedType,
        url: &Url,
        params: CreateFeedParams<'_>,
    ) -> Result<Feed> {
        let CreateFeedParams {
            title,
            description,
            site_url,
            poll_interval,
            include_shorts,
            fetch_full_content,
            show_in_inbox,
            thumbnail_url,
            podcast_settings,
            explicit_feed_type,
            prefer_existing_title_on_reactivate,
        } = params;
        let url_str = url.as_str();
        let clean_title = title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, url_str));
        let clean_site_url = site_url
            .map(str::trim)
            .filter(|s| !s.is_empty() && roche_core::url_guard::is_syncable_public_url(s))
            .and_then(|s| roche_core::url_guard::parse_public_url(s).ok())
            .map(String::from);
        let clean_thumb = thumbnail_url.map(str::trim).filter(|s| !s.is_empty());
        let id = deterministic_feed_id(url_str);
        let nat_key = feed_natural_key(url_str);
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &id).await?;

        let reactivate_feed_type = explicit_feed_type;
        if let Some(existing_id) = Self::reactivate_archived_feed_in_tx(
            &mut tx,
            &ReactivateFeedParams {
                url: url_str,
                requested_feed_type: reactivate_feed_type,
                title: clean_title,
                description,
                site_url: clean_site_url.as_deref(),
                include_shorts,
                fetch_full_content,
                show_in_inbox,
                thumbnail_url: clean_thumb,
                podcast_settings,
                prefer_incoming_title: !prefer_existing_title_on_reactivate,
            },
            now,
        )
        .await?
        {
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &existing_id).await?;
            tx.commit().await?;
            return self
                .get(&existing_id)
                .await?
                .ok_or_else(|| DbError::Internal("Feed disappeared after unarchive".to_owned()));
        }

        let active_feed_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE feed_url = ? LIMIT 1")
                .bind(url_str)
                .fetch_optional(tx.conn())
                .await?;

        if active_feed_exists.is_some() {
            return Err(DbError::Conflict(format!("Feed '{url_str}' already exists")));
        }

        // If a prior feed originally created at `url_str` moved to a different URL, its
        // `collection_id` is still `deterministic_feed_id(url_str)`. Allocate a fresh UUID
        // so subscribing to `url_str` again doesn't collide with that moved feed.
        let det_id_taken: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE collection_id = ? LIMIT 1")
                .bind(&id)
                .fetch_optional(tx.conn())
                .await?;
        let id = if det_id_taken.is_some() { uuid::Uuid::new_v4().to_string() } else { id };

        let resolved_podcast_settings = podcast_settings
            .map_or_else(PodcastFeedSettings::default, |p| {
                p.apply_to(PodcastFeedSettings::default())
            });
        let show_in_inbox = show_in_inbox.unwrap_or(true);
        let effective_include_shorts = include_shorts.unwrap_or(false);
        let effective_fetch_full_content =
            feed_type == FeedType::Rss && fetch_full_content.unwrap_or(false);

        Self::insert_feed_in_tx(
            &mut tx,
            &NewFeedRow {
                id: &id,
                feed_url: url_str,
                site_url: clean_site_url.as_deref(),
                feed_type,
                title: clean_title,
                description,
                thumbnail_url: clean_thumb,
                language: None,
                poll_interval,
                is_active: true,
                include_shorts: effective_include_shorts,
                fetch_full_content: effective_fetch_full_content,
                show_in_inbox,
                podcast_settings: resolved_podcast_settings.clone(),
                last_polled: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                created_at: now,
                updated_at: now,
                entry_hlc: None,
                feed_hlc: None,
            },
        )
        .await?;

        if explicit_feed_type == Some(FeedType::Rss) {
            let cur_meta: String =
                sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                    .bind(&id)
                    .fetch_one(tx.conn())
                    .await?;
            let (next_meta, changed) =
                stamp_user_edited_feed_settings_changed(&cur_meta, &[FEED_SETTING_FEED_TYPE]);
            if changed {
                let meta_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?",
                )
                .bind(&next_meta)
                .bind(now)
                .bind(&meta_hlc)
                .bind(&id)
                .execute(tx.conn())
                .await?;
            }
        }

        tx.commit().await?;

        Ok(Feed {
            id,
            feed_type,
            url: url.clone(),
            site_url: clean_site_url,
            title: clean_title.map(String::from),
            description: description.map(String::from),
            thumbnail_url: clean_thumb.map(String::from),
            language: None,
            poll_interval,
            last_polled: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            is_active: true,
            include_shorts: effective_include_shorts,
            fetch_full_content: effective_fetch_full_content,
            show_in_inbox,
            podcast_settings: resolved_podcast_settings,
            created_at: now,
            unread_count: 0,
            consumed_count: 0,
            entry_count: 0,
            latest_entry_at: None,
        })
    }

    #[expect(clippy::too_many_lines)]
    pub(crate) async fn insert_feed_in_tx(
        tx: &mut WriteTx<'_>,
        row: &NewFeedRow<'_>,
    ) -> std::result::Result<(), sqlx::Error> {
        let entry_kind = entry_kind_for_feed_type(row.feed_type);
        let entry_title =
            row.title.map(str::trim).filter(|s| !s.is_empty()).unwrap_or(row.feed_url);
        let nat_key = feed_natural_key(row.feed_url);
        let norm_failures =
            normalize_consecutive_failures(row.last_error, row.consecutive_failures);
        let yt_channel_id = (row.feed_type == FeedType::Youtube)
            .then(|| extract_youtube_channel_id(row.feed_url))
            .flatten();
        let entry_url =
            yt_channel_id.as_deref().map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let url_match_key =
            entry_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);
        let clean_thumb = row.thumbnail_url.map(str::trim).filter(|s| !s.is_empty());
        let entry_hlc = match row.entry_hlc {
            Some(h) if !h.is_empty() => h.to_owned(),
            _ => tx.next_hlc().await?,
        };
        let feed_hlc = match row.feed_hlc {
            Some(h) if !h.is_empty() => h.to_owned(),
            _ => tx.next_hlc().await?,
        };

        sqlx::query(
            "INSERT INTO entries
             (id, kind, title, url, url_match_key, summary, thumbnail_url, created_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                 kind = excluded.kind,
                 title = excluded.title,
                 url = COALESCE(excluded.url, entries.url),
                 url_match_key = COALESCE(excluded.url_match_key, entries.url_match_key),
                 summary = COALESCE(excluded.summary, entries.summary),
                 thumbnail_url = COALESCE(excluded.thumbnail_url, entries.thumbnail_url),
                 created_at = excluded.created_at,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(row.id)
        .bind(entry_kind)
        .bind(entry_title)
        .bind(entry_url.as_deref())
        .bind(url_match_key.as_deref())
        .bind(row.description)
        .bind(clean_thumb)
        .bind(row.created_at)
        .bind(row.updated_at)
        .bind(&entry_hlc)
        .execute(tx.conn())
        .await?;

        sqlx::query!(
            "INSERT INTO collection_specs (collection_id, collection_role)
             VALUES (?, 'feed')
             ON CONFLICT(collection_id) DO UPDATE SET
                 collection_role = 'feed',
                 rule_json = NULL",
            row.id,
        )
        .execute(tx.conn())
        .await?;

        sqlx::query(
            "INSERT OR IGNORE INTO feed_sources
             (collection_id, feed_url, site_url, source_type, feed_title, language, poll_interval,
              is_active, include_shorts, fetch_full_content, show_in_inbox,
              auto_download_episodes, custom_playback_speed, skip_intro_secs, skip_ending_secs,
              skip_silence, volume_boost, new_episodes_action, include_filter, exclude_filter,
              min_duration_secs, last_polled_at, last_polled_by, last_error, last_error_by,
              consecutive_failures, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(row.id)
        .bind(row.feed_url)
        .bind(row.site_url)
        .bind(row.feed_type)
        .bind(row.title)
        .bind(row.language)
        .bind(row.poll_interval)
        .bind(row.is_active)
        .bind(row.include_shorts)
        .bind(row.fetch_full_content)
        .bind(row.show_in_inbox)
        .bind(row.podcast_settings.auto_download_episodes)
        .bind(row.podcast_settings.custom_playback_speed)
        .bind(row.podcast_settings.skip_intro_secs)
        .bind(row.podcast_settings.skip_ending_secs)
        .bind(row.podcast_settings.skip_silence)
        .bind(row.podcast_settings.volume_boost)
        .bind(row.podcast_settings.new_episodes_action)
        .bind(&row.podcast_settings.include_filter)
        .bind(&row.podcast_settings.exclude_filter)
        .bind(row.podcast_settings.min_duration_secs)
        .bind(row.last_polled)
        .bind(row.last_polled_by)
        .bind(row.last_error)
        .bind(row.last_error_by)
        .bind(norm_failures)
        .bind(&feed_hlc)
        .execute(tx.conn())
        .await?;

        entries_core::upsert_entry_identifier_in_tx(tx.conn(), row.id, "feed_url", &nat_key)
            .await?;
        if let Some(cid) = yt_channel_id {
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), row.id, "youtube", &cid).await?;
        }

        Ok(())
    }

    #[cfg(test)]
    pub async fn import_outlines(
        &self,
        outlines: Vec<OpmlOutline>,
        default_interval: i64,
    ) -> Result<Vec<Feed>> {
        self.import_outlines_with_auto_detect(outlines, default_interval)
            .await
            .map(|(feeds, _)| feeds)
    }

    pub async fn import_outlines_with_auto_detect(
        &self,
        outlines: Vec<OpmlOutline>,
        default_interval: i64,
    ) -> Result<(Vec<Feed>, HashSet<String>)> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut imported = Vec::new();
        let mut auto_detect_podcast_ids = HashSet::new();

        for outline in outlines {
            let allow_auto_detect = !outline.explicit_feed_type;
            if let Some(feed) =
                Self::import_single_outline_in_tx(&mut tx, outline, default_interval, now).await?
            {
                if allow_auto_detect
                    && feed.feed_type == FeedType::Rss
                    && feed.last_polled.is_none()
                {
                    auto_detect_podcast_ids.insert(feed.id.clone());
                }
                imported.push(feed);
            }
        }

        tx.commit().await?;
        Ok((imported, auto_detect_podcast_ids))
    }

    #[expect(clippy::too_many_lines)]
    async fn import_single_outline_in_tx(
        tx: &mut WriteTx<'_>,
        outline: OpmlOutline,
        default_interval: i64,
        now: UtcDateTime,
    ) -> Result<Option<Feed>> {
        let xml_url_str = outline.xml_url.as_str();
        let id = deterministic_feed_id(xml_url_str);
        let nat_key = feed_natural_key(xml_url_str);
        let clean_title = outline
            .title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, xml_url_str));
        let clean_site_url = outline
            .html_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && roche_core::url_guard::is_syncable_public_url(s))
            .and_then(|s| roche_core::url_guard::parse_public_url(s).ok())
            .map(String::from);
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &id).await?;

        if let Some(existing_id) = Self::reactivate_archived_feed_in_tx(
            tx,
            &ReactivateFeedParams {
                url: xml_url_str,
                requested_feed_type: outline.explicit_feed_type.then_some(outline.feed_type),
                title: clean_title,
                site_url: clean_site_url.as_deref(),
                show_in_inbox: (!outline.show_in_inbox).then_some(false),
                ..Default::default()
            },
            now,
        )
        .await?
        {
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &existing_id).await?;
            let raw = sqlx::query_as::<_, RawFeedRow>(sqlx::AssertSqlSafe(
                FEED_SELECT_BY_ID_SQL.as_str(),
            ))
            .bind(&existing_id)
            .fetch_optional(tx.conn())
            .await?;
            return Ok(raw.map(Feed::try_from).transpose()?);
        }

        let already_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE feed_url = ? LIMIT 1")
                .bind(xml_url_str)
                .fetch_optional(tx.conn())
                .await?;
        if already_exists.is_some() {
            return Ok(None);
        }

        let det_id_taken: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM feed_sources WHERE collection_id = ? LIMIT 1")
                .bind(&id)
                .fetch_optional(tx.conn())
                .await?;
        let id = if det_id_taken.is_some() { uuid::Uuid::new_v4().to_string() } else { id };

        Self::insert_feed_in_tx(
            tx,
            &NewFeedRow {
                id: &id,
                feed_url: xml_url_str,
                site_url: clean_site_url.as_deref(),
                feed_type: outline.feed_type,
                title: clean_title,
                description: None,
                thumbnail_url: None,
                language: None,
                poll_interval: default_interval,
                is_active: true,
                include_shorts: false,
                fetch_full_content: false,
                show_in_inbox: outline.show_in_inbox,
                podcast_settings: PodcastFeedSettings::default(),
                last_polled: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                created_at: now,
                updated_at: now,
                entry_hlc: None,
                feed_hlc: None,
            },
        )
        .await?;

        Ok(Some(Feed {
            id,
            feed_type: outline.feed_type,
            url: outline.xml_url,
            site_url: clean_site_url,
            title: clean_title.map(String::from),
            description: None,
            thumbnail_url: None,
            language: None,
            poll_interval: default_interval,
            last_polled: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            is_active: true,
            include_shorts: false,
            fetch_full_content: false,
            show_in_inbox: outline.show_in_inbox,
            podcast_settings: PodcastFeedSettings::default(),
            created_at: now,
            unread_count: 0,
            consumed_count: 0,
            entry_count: 0,
            latest_entry_at: None,
        }))
    }

    pub async fn get(&self, id: &str) -> Result<Option<Feed>> {
        let raw =
            sqlx::query_as::<_, RawFeedRow>(sqlx::AssertSqlSafe(FEED_SELECT_BY_ID_SQL.as_str()))
                .bind(id)
                .fetch_optional(self.pool)
                .await?;
        Ok(raw.map(Feed::try_from).transpose()?)
    }

    /// Returns the subset of `ids` that currently exist as non-merged rows in `feed_sources`.
    pub async fn subscribed_ids_in(&self, ids: &[String]) -> Result<HashSet<String>> {
        if ids.is_empty() {
            return Ok(HashSet::new());
        }
        let mut unique_ids: Vec<&str> = Vec::with_capacity(ids.len());
        let mut seen = HashSet::with_capacity(ids.len());
        for id in ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed) {
                unique_ids.push(trimmed);
            }
        }
        if unique_ids.is_empty() {
            return Ok(HashSet::new());
        }
        let mut conn = self.pool.acquire().await?;
        let found: Vec<String> = fetch_chunked_scalar_by_ids(
            &mut conn,
            &unique_ids,
            "SELECT fs.collection_id
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE e.merged_into_id IS NULL AND fs.collection_id IN (",
            ")",
        )
        .await?;
        Ok(found.into_iter().collect())
    }

    /// Returns true if `id` exists as a non-merged subscribed feed in `feed_sources`.
    pub async fn is_subscribed_feed(&self, id: &str) -> Result<bool> {
        let trimmed = id.trim();
        if trimmed.is_empty() {
            return Ok(false);
        }
        let found: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ? AND e.merged_into_id IS NULL
             LIMIT 1",
        )
        .bind(trimmed)
        .fetch_optional(self.pool)
        .await?;
        Ok(found.is_some())
    }

    /// Returns a shared `Arc<Vec<Feed>>` directly from the trigger-validated read cache without
    /// cloning all feed structs on hot read paths (e.g. `GET /api/v1/feeds`).
    pub async fn list_shared(&self) -> Result<Arc<Vec<Feed>>> {
        self.feeds_all_cache
            .get_or_load(self.pool, |conn| Box::pin(FeedRepo::<'static>::list_in_tx(conn)))
            .await
    }

    pub async fn list(&self) -> Result<Vec<Feed>> {
        Ok((*self.list_shared().await?).clone())
    }

    pub(crate) async fn list_in_tx(conn: &mut SqliteConnection) -> Result<Vec<Feed>> {
        let rows =
            sqlx::query_as::<_, RawFeedRow>(sqlx::AssertSqlSafe(FEED_SELECT_ALL_SQL.as_str()))
                .fetch_all(conn)
                .await?;
        Ok(rows.into_iter().map(Feed::try_from).collect::<std::result::Result<Vec<_>, _>>()?)
    }

    /// Executes `EXPLAIN QUERY PLAN` against the exact production SQL built by [`Self::list`].
    pub(crate) async fn explain_list(&self) -> Result<Vec<String>> {
        let sql = format!("EXPLAIN QUERY PLAN {}", FEED_SELECT_ALL_SQL.as_str());
        let rows: Vec<(i64, i64, i64, String)> =
            sqlx::query_as(sqlx::AssertSqlSafe(sql)).fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(|(_, _, _, detail)| detail).collect())
    }

    #[expect(clippy::too_many_lines)]
    pub async fn update_with_options(
        &self,
        id: &str,
        params: UpdateFeedParams<'_>,
    ) -> Result<bool> {
        let clean_thumb = params.thumbnail_url.map(str::trim).filter(|s| !s.is_empty());
        if !params.has_changes(clean_thumb) {
            return Ok(self.get(id).await?.is_some());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let existing: Option<ExistingFeedUpdateMeta> = sqlx::query_as(
            "SELECT fs.feed_url, fs.source_type, fs.feed_title, e.title AS entry_title,
                    e.metadata_json AS entry_metadata_json,
                    fs.auto_download_episodes, fs.custom_playback_speed,
                    fs.skip_intro_secs, fs.skip_ending_secs, fs.skip_silence, fs.volume_boost,
                    fs.new_episodes_action, fs.include_filter, fs.exclude_filter,
                    fs.min_duration_secs
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?;
        let Some(existing) = existing else {
            return Ok(false);
        };

        let feed_hlc = tx.next_hlc().await?;
        let target_url_for_title = params.url.map_or(existing.feed_url.as_str(), Url::as_str);
        let effective_incoming_title = params.title.map(str::trim).filter(|t| {
            !t.is_empty()
                && !is_url_placeholder_feed_title(t, &existing.feed_url)
                && !is_url_placeholder_feed_title(t, target_url_for_title)
        });
        let req = FeedUpdateRequest {
            raw_title: params.title,
            effective_incoming_title,
            poll_interval: params.poll_interval,
            is_active: params.is_active,
            feed_type: params.feed_type,
            include_shorts: params.include_shorts,
            fetch_full_content: params.fetch_full_content,
            show_in_inbox: params.show_in_inbox,
            clean_thumb,
            podcast_settings: params.podcast_settings,
        };

        let (current_feed_url, url_changed, mut mutated) = if let Some(new_url) = params.url
            && new_url.as_str() != existing.feed_url
        {
            let new_url_str = new_url.as_str();
            Self::migrate_feed_url_in_tx(&mut tx, id, &existing, new_url_str, &req, &feed_hlc, now)
                .await?;
            (new_url_str.to_owned(), true, true)
        } else {
            (existing.feed_url.clone(), false, false)
        };

        let url_state = FeedUrlUpdateState { current_feed_url: &current_feed_url, url_changed };
        mutated |= Self::apply_feed_scalar_updates_in_tx(
            &mut tx, id, &existing, &url_state, &req, &feed_hlc, now,
        )
        .await?;

        let mut edited_setting_fields: Vec<&'static str> = Vec::new();
        if !params.skip_user_title_edit_tracking
            && let Some(new_title) = req.effective_incoming_title
            && (existing.feed_title.as_deref() != Some(new_title)
                || existing.entry_title != new_title)
        {
            edited_setting_fields.push(FEED_SETTING_FEED_TITLE);
        }

        if let Some(new_type) = req.feed_type {
            let type_changed = Self::reclassify_feed_type_in_tx(
                &mut tx,
                id,
                existing.source_type,
                new_type,
                &feed_hlc,
                now,
            )
            .await?;
            if type_changed {
                edited_setting_fields.push(FEED_SETTING_FEED_TYPE);
            }
            mutated |= type_changed;
        }
        if req.fetch_full_content == Some(true)
            && req.feed_type.unwrap_or(existing.source_type) == FeedType::Rss
        {
            edited_setting_fields.push(FEED_SETTING_FEED_TYPE);
        }
        if let Some(patch) = req.podcast_settings
            && !patch.is_empty()
        {
            let existing_settings = existing.settings.to_sanitized();
            edited_setting_fields.extend(patch.changed_setting_keys(&existing_settings));
            Self::apply_podcast_settings_patch_in_tx(tx.conn(), id, patch, &feed_hlc).await?;
            mutated = true;
        }
        if !mutated {
            return Ok(true);
        }
        let (next_meta, meta_changed) = if edited_setting_fields.is_empty() {
            (String::new(), false)
        } else {
            stamp_user_edited_feed_settings_changed(
                &existing.entry_metadata_json,
                &edited_setting_fields,
            )
        };
        if meta_changed {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?",
            )
            .bind(&next_meta)
            .bind(now)
            .bind(&entry_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        } else {
            sqlx::query!("UPDATE entries SET updated_at = ? WHERE id = ?", now as _, id)
                .execute(tx.conn())
                .await?;
        }

        tx.commit().await?;
        if url_changed {
            self.migration_guard.clear(id);
        }
        Ok(true)
    }

    async fn find_conflicting_feed_id_in_tx(
        conn: &mut SqliteConnection,
        exclude_feed_id: &str,
        new_url_str: &str,
        new_nat_key: &str,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let indexed_conflict: Option<String> = sqlx::query_scalar(
            "SELECT fs.collection_id FROM feed_sources fs
             WHERE fs.collection_id != ?
               AND (fs.feed_url = ? OR EXISTS (
                   SELECT 1 FROM entry_identifiers ei
                   WHERE ei.entry_id = fs.collection_id
                     AND ei.scheme = 'feed_url'
                     AND ei.value = ?
               ))
             ORDER BY fs.is_active DESC, fs.collection_id ASC
             LIMIT 1",
        )
        .bind(exclude_feed_id)
        .bind(new_url_str)
        .bind(new_nat_key)
        .fetch_optional(&mut *conn)
        .await?;
        if indexed_conflict.is_some() {
            return Ok(indexed_conflict);
        }
        let others: Vec<(String, String)> = sqlx::query_as(
            "SELECT collection_id, feed_url
             FROM feed_sources
             WHERE collection_id != ?
             ORDER BY is_active DESC, collection_id ASC",
        )
        .bind(exclude_feed_id)
        .fetch_all(&mut *conn)
        .await?;
        Ok(others
            .into_iter()
            .find(|(_, other_url)| feed_natural_key(other_url) == new_nat_key)
            .map(|(id, _)| id))
    }

    async fn find_conflicting_feed_url_owner_in_tx(
        conn: &mut SqliteConnection,
        exclude_feed_id: &str,
        new_url_str: &str,
        new_nat_key: &str,
    ) -> std::result::Result<Option<ConflictingFeedOwner>, sqlx::Error> {
        let Some(conflict_id) = Self::find_conflicting_feed_id_in_tx(
            &mut *conn,
            exclude_feed_id,
            new_url_str,
            new_nat_key,
        )
        .await?
        else {
            return Ok(None);
        };
        sqlx::query_as(
            "SELECT fs.feed_url,
                    fs.feed_title,
                    e.title AS entry_title,
                    fs.is_active
             FROM feed_sources fs
             LEFT JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?",
        )
        .bind(conflict_id)
        .fetch_optional(&mut *conn)
        .await
    }

    pub(crate) async fn has_conflicting_feed_url_owner_in_tx(
        conn: &mut SqliteConnection,
        exclude_feed_id: &str,
        new_url_str: &str,
        new_nat_key: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        Ok(Self::find_conflicting_feed_id_in_tx(conn, exclude_feed_id, new_url_str, new_nat_key)
            .await?
            .is_some())
    }

    /// Persists an automatic poll-time permanent URL migration (from `<itunes:new-feed-url>` or
    /// an exclusive HTTP `301`/`308` redirect chain), preserving `last_polled_at`, title,
    /// artwork, and site metadata while protecting against natural-key collisions and redirect
    /// ping-pong loops.
    pub async fn migrate_feed_url(&self, id: &str, new_url: &Url) -> Result<bool> {
        self.migrate_feed_url_inner(id, None, new_url).await
    }

    /// Like [`Self::migrate_feed_url`], but aborts without modifying the feed if `feed_url` no
    /// longer matches `expected_current_url` (e.g. when a user edited the URL mid-poll).
    pub async fn migrate_feed_url_from_expected(
        &self,
        id: &str,
        expected_current_url: &str,
        new_url: &Url,
    ) -> Result<bool> {
        self.migrate_feed_url_inner(id, Some(expected_current_url), new_url).await
    }

    async fn migrate_feed_url_inner(
        &self,
        id: &str,
        expected_current_url: Option<&str>,
        new_url: &Url,
    ) -> Result<bool> {
        let new_url_str = new_url.as_str();
        let new_nat_key = feed_natural_key(new_url_str);
        if self.migration_guard.would_loop(id, &new_nat_key) {
            tracing::warn!(
                feed_id = %id,
                target_url = %new_url_str,
                "Skipping circular permanent feed URL migration to prevent redirect ping-pong"
            );
            return Ok(false);
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(String, String)> = sqlx::query_as(
            "SELECT fs.feed_url, e.title
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
               AND e.merged_into_id IS NULL",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((existing_feed_url, existing_entry_title)) = existing else {
            return Ok(false);
        };
        if expected_current_url.is_some_and(|expected| existing_feed_url != expected) {
            return Ok(false);
        }
        let old_nat_key = feed_natural_key(&existing_feed_url);
        if old_nat_key == new_nat_key {
            return Ok(false);
        }

        if let Some(conflict) =
            Self::find_conflicting_feed_url_owner_in_tx(tx.conn(), id, new_url_str, &new_nat_key)
                .await?
        {
            return Err(DbError::Conflict(conflict.format_conflict_message(new_url_str)));
        }

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &new_nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, id).await?;

        let feed_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE feed_sources SET feed_url = ?, hlc = ? WHERE collection_id = ?")
            .bind(new_url_str)
            .bind(&feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;

        entries_core::replace_entry_identifier_in_tx(tx.conn(), id, "feed_url", &new_nat_key)
            .await?;
        SyncRepo::copy_item_tombstones_for_feed_url_change(
            tx.conn(),
            &existing_feed_url,
            new_url_str,
        )
        .await?;

        if is_url_placeholder_feed_title(&existing_entry_title, &existing_feed_url) {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(new_url_str)
                .bind(now)
                .bind(&entry_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
        } else {
            sqlx::query("UPDATE entries SET updated_at = ? WHERE id = ?")
                .bind(now)
                .bind(id)
                .execute(tx.conn())
                .await?;
        }
        if !is_syncable_public_url(&existing_feed_url) && is_syncable_public_url(new_url_str) {
            Self::bump_feed_member_sync_and_content_seq_in_tx(tx.conn(), id).await?;
        }

        tx.commit().await?;
        self.migration_guard.record_migrated_from(id, old_nat_key);
        Ok(true)
    }

    async fn migrate_feed_url_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        existing: &ExistingFeedUpdateMeta,
        new_url_str: &str,
        req: &FeedUpdateRequest<'_>,
        feed_hlc: &str,
        now: UtcDateTime,
    ) -> Result<()> {
        let new_nat_key = feed_natural_key(new_url_str);
        if let Some(conflict) =
            Self::find_conflicting_feed_url_owner_in_tx(tx.conn(), id, new_url_str, &new_nat_key)
                .await?
        {
            return Err(DbError::Conflict(conflict.format_conflict_message(new_url_str)));
        }

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &new_nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, id).await?;

        let clear_old_placeholder_title = req.effective_incoming_title.is_none()
            && is_placeholder_feed_title(existing.feed_title.as_deref(), &existing.feed_url);
        sqlx::query(
            "UPDATE feed_sources
             SET feed_url = ?,
                 site_url = NULL,
                 feed_title = CASE WHEN ? THEN NULL ELSE feed_title END,
                 last_polled_at = NULL,
                 last_polled_by = NULL,
                 consecutive_failures = 0,
                 last_error = NULL,
                 last_error_by = NULL,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(new_url_str)
        .bind(clear_old_placeholder_title)
        .bind(feed_hlc)
        .bind(id)
        .execute(tx.conn())
        .await?;

        entries_core::replace_entry_identifier_in_tx(tx.conn(), id, "feed_url", &new_nat_key)
            .await?;
        SyncRepo::copy_item_tombstones_for_feed_url_change(
            tx.conn(),
            &existing.feed_url,
            new_url_str,
        )
        .await?;

        Self::update_feed_entry_on_url_change_in_tx(
            tx,
            id,
            existing,
            new_url_str,
            req,
            clear_old_placeholder_title,
            now,
        )
        .await?;
        if !is_syncable_public_url(&existing.feed_url) && is_syncable_public_url(new_url_str) {
            Self::bump_feed_member_sync_and_content_seq_in_tx(tx.conn(), id).await?;
        }
        Ok(())
    }

    async fn update_feed_entry_on_url_change_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        existing: &ExistingFeedUpdateMeta,
        new_url_str: &str,
        req: &FeedUpdateRequest<'_>,
        clear_old_placeholder_title: bool,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let effective_type = req.feed_type.unwrap_or(existing.source_type);
        let yt_channel_id = (effective_type == FeedType::Youtube)
            .then(|| extract_youtube_channel_id(new_url_str))
            .flatten();
        let yt_channel_url =
            yt_channel_id.as_deref().map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let yt_url_match_key =
            yt_channel_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);
        let clear_yt_channel_fields =
            effective_type == FeedType::Youtube && yt_channel_id.is_none();
        if let Some(cid) = yt_channel_id {
            entries_core::replace_entry_identifier_in_tx(tx.conn(), id, "youtube", &cid).await?;
        } else if clear_yt_channel_fields {
            sqlx::query("DELETE FROM entry_identifiers WHERE scheme = 'youtube' AND entry_id = ?")
                .bind(id)
                .execute(tx.conn())
                .await?;
        }

        let entry_hlc = tx.next_hlc().await?;
        let reset_entry_title = req.effective_incoming_title.is_none()
            && (clear_old_placeholder_title
                || is_placeholder_feed_title(Some(&existing.entry_title), &existing.feed_url));
        if reset_entry_title {
            let next_entry_title = if clear_old_placeholder_title {
                new_url_str
            } else {
                existing.feed_title.as_deref().unwrap_or(new_url_str)
            };
            sqlx::query(
                "UPDATE entries
                 SET title = ?,
                     url = CASE WHEN ? THEN NULL ELSE COALESCE(?, url) END,
                     url_match_key = CASE WHEN ? THEN NULL ELSE COALESCE(?, url_match_key) END,
                     thumbnail_url = ?,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(next_entry_title)
            .bind(clear_yt_channel_fields)
            .bind(yt_channel_url.as_deref())
            .bind(clear_yt_channel_fields)
            .bind(yt_url_match_key.as_deref())
            .bind(req.clean_thumb)
            .bind(now)
            .bind(&entry_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        } else {
            sqlx::query(
                "UPDATE entries
                 SET url = CASE WHEN ? THEN NULL ELSE COALESCE(?, url) END,
                     url_match_key = CASE WHEN ? THEN NULL ELSE COALESCE(?, url_match_key) END,
                     thumbnail_url = ?,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(clear_yt_channel_fields)
            .bind(yt_channel_url.as_deref())
            .bind(clear_yt_channel_fields)
            .bind(yt_url_match_key.as_deref())
            .bind(req.clean_thumb)
            .bind(now)
            .bind(&entry_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        }
        Ok(())
    }

    async fn apply_feed_scalar_updates_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        existing: &ExistingFeedUpdateMeta,
        url_state: &FeedUrlUpdateState<'_>,
        req: &FeedUpdateRequest<'_>,
        feed_hlc: &str,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let title_or_thumb_mutated = Self::apply_feed_title_and_thumb_updates_in_tx(
            tx, id, existing, url_state, req, feed_hlc, now,
        )
        .await?;

        if let Some(interval) = req.poll_interval {
            sqlx::query(
                "UPDATE feed_sources SET poll_interval = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(interval)
            .bind(feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        }
        if let Some(shorts) = req.include_shorts {
            sqlx::query(
                "UPDATE feed_sources SET include_shorts = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(shorts)
            .bind(feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        }
        if let Some(fetch_full) = req.fetch_full_content {
            let effective_fetch_full =
                fetch_full && req.feed_type.unwrap_or(existing.source_type) == FeedType::Rss;
            sqlx::query(
                "UPDATE feed_sources SET fetch_full_content = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(effective_fetch_full)
            .bind(feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        }
        if let Some(show_in_inbox) = req.show_in_inbox {
            sqlx::query(
                "UPDATE feed_sources SET show_in_inbox = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(show_in_inbox)
            .bind(feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        }
        if let Some(active) = req.is_active {
            Self::update_feed_active_state_in_tx(tx.conn(), id, active, feed_hlc).await?;
        }

        Ok(title_or_thumb_mutated
            || req.poll_interval.is_some()
            || req.include_shorts.is_some()
            || req.fetch_full_content.is_some()
            || req.show_in_inbox.is_some()
            || req.is_active.is_some())
    }

    async fn apply_feed_title_and_thumb_updates_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        existing: &ExistingFeedUpdateMeta,
        url_state: &FeedUrlUpdateState<'_>,
        req: &FeedUpdateRequest<'_>,
        feed_hlc: &str,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let mut mutated = if !url_state.url_changed
            && let Some(thumb) = req.clean_thumb
        {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries SET thumbnail_url = ?, updated_at = ?, hlc = ? WHERE id = ?",
            )
            .bind(thumb)
            .bind(now)
            .bind(&entry_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
            true
        } else {
            false
        };

        if let Some(t) = req.effective_incoming_title {
            sqlx::query("UPDATE feed_sources SET feed_title = ?, hlc = ? WHERE collection_id = ?")
                .bind(t)
                .bind(feed_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(t)
                .bind(now)
                .bind(&entry_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
            mutated = true;
        } else if req.raw_title.is_some() && !url_state.url_changed {
            let clear_feed_title = existing
                .feed_title
                .as_deref()
                .is_some_and(|cur| is_url_placeholder_feed_title(cur, url_state.current_feed_url));
            let clear_entry_title =
                is_url_placeholder_feed_title(&existing.entry_title, url_state.current_feed_url)
                    && existing.entry_title != url_state.current_feed_url;
            if clear_feed_title {
                sqlx::query(
                    "UPDATE feed_sources SET feed_title = NULL, hlc = ? WHERE collection_id = ?",
                )
                .bind(feed_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
                mutated = true;
            }
            if clear_feed_title || clear_entry_title {
                let next_entry_title = if clear_feed_title {
                    if is_url_placeholder_feed_title(
                        &existing.entry_title,
                        url_state.current_feed_url,
                    ) {
                        url_state.current_feed_url
                    } else {
                        existing.entry_title.as_str()
                    }
                } else {
                    existing
                        .feed_title
                        .as_deref()
                        .filter(|t| !is_url_placeholder_feed_title(t, url_state.current_feed_url))
                        .unwrap_or(url_state.current_feed_url)
                };
                if existing.entry_title != next_entry_title {
                    let entry_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?",
                    )
                    .bind(next_entry_title)
                    .bind(now)
                    .bind(&entry_hlc)
                    .bind(id)
                    .execute(tx.conn())
                    .await?;
                    mutated = true;
                }
            }
        }

        Ok(mutated)
    }

    async fn update_feed_active_state_in_tx(
        conn: &mut SqliteConnection,
        id: &str,
        active: bool,
        feed_hlc: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        if active {
            sqlx::query(
                "UPDATE feed_sources
                 SET is_active = 1,
                     consecutive_failures = 0,
                     last_error = NULL,
                     last_error_by = NULL,
                     hlc = ?
                 WHERE collection_id = ?",
            )
            .bind(feed_hlc)
            .bind(id)
            .execute(&mut *conn)
            .await?;
        } else {
            sqlx::query("UPDATE feed_sources SET is_active = 0, hlc = ? WHERE collection_id = ?")
                .bind(feed_hlc)
                .bind(id)
                .execute(&mut *conn)
                .await?;
        }
        Ok(())
    }

    pub(super) async fn reclassify_feed_type_in_tx(
        tx: &mut WriteTx<'_>,
        id: &str,
        existing_type: FeedType,
        new_type: FeedType,
        feed_hlc: &str,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        if !matches!(
            (existing_type, new_type),
            (FeedType::Rss, FeedType::Podcast) | (FeedType::Podcast, FeedType::Rss)
        ) {
            return Ok(false);
        }
        let target_kind = entry_kind_for_feed_type(new_type);
        let clear_full_content = new_type != FeedType::Rss;
        sqlx::query(
            "UPDATE feed_sources
             SET source_type = ?,
                 fetch_full_content = CASE WHEN ? THEN 0 ELSE fetch_full_content END,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(new_type)
        .bind(clear_full_content)
        .bind(feed_hlc)
        .bind(id)
        .execute(tx.conn())
        .await?;
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
            .bind(target_kind)
            .bind(now)
            .bind(&entry_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
        let _ = Self::reclassify_feed_items_for_type_change_in_tx(tx, id, new_type, now).await?;
        Ok(true)
    }

    /// Persists a validated public `thumbnail_url` (favicon/artwork/avatar) on a feed's `entries`
    /// row without churning `hlc` or `sync_seq` when the thumbnail is already set, user-edited
    /// (`edited_hlc IS NOT NULL`), or unchanged (unless `overwrite_existing` is `true`).
    pub async fn set_thumbnail_url(
        &self,
        feed_id: &str,
        thumbnail_url: &str,
        overwrite_existing: bool,
    ) -> Result<bool> {
        self.set_thumbnail_url_inner(feed_id, None, thumbnail_url, overwrite_existing).await
    }

    /// Like [`Self::set_thumbnail_url`], but no-ops if `feed_sources.feed_url` no longer matches
    /// `expected_feed_url` (preventing a slow poll's icon discovery from writing onto an updated URL).
    pub async fn set_thumbnail_url_for_url(
        &self,
        feed_id: &str,
        expected_feed_url: &str,
        thumbnail_url: &str,
        overwrite_existing: bool,
    ) -> Result<bool> {
        self.set_thumbnail_url_inner(
            feed_id,
            Some(expected_feed_url),
            thumbnail_url,
            overwrite_existing,
        )
        .await
    }

    async fn set_thumbnail_url_inner(
        &self,
        feed_id: &str,
        expected_feed_url: Option<&str>,
        thumbnail_url: &str,
        overwrite_existing: bool,
    ) -> Result<bool> {
        let clean_thumb = thumbnail_url.trim();
        if clean_thumb.is_empty() {
            return Err(DbError::InvalidInput("Thumbnail URL cannot be empty".to_owned()));
        }
        let validated_thumb =
            roche_core::feeds::resolve_and_validate_favicon_url(clean_thumb, None).ok_or_else(
                || DbError::InvalidInput("Invalid or disallowed thumbnail URL".to_owned()),
            )?;

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(String, Option<String>, Option<String>)> = sqlx::query_as(
            "SELECT fs.feed_url, e.thumbnail_url, json_extract(e.metadata_json, '$.edited_hlc')
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
               AND e.merged_into_id IS NULL",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((existing_feed_url, current_thumb, edited_hlc)) = existing else {
            return Ok(false);
        };
        if expected_feed_url.is_some_and(|expected| existing_feed_url != expected) {
            return Ok(false);
        }

        let current_clean = current_thumb.as_deref().map(str::trim).filter(|s| !s.is_empty());
        if (!overwrite_existing && (current_clean.is_some() || edited_hlc.is_some()))
            || current_clean == Some(validated_thumb.as_str())
        {
            return Ok(false);
        }

        let now = now_utc();
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE entries SET thumbnail_url = ?, updated_at = ?, hlc = ? WHERE id = ?")
            .bind(&validated_thumb)
            .bind(now)
            .bind(&entry_hlc)
            .bind(feed_id)
            .execute(tx.conn())
            .await?;
        tx.commit().await?;
        Ok(true)
    }

    /// Persists a validated public `site_url` on `feed_sources` when missing, bumping `hlc` and
    /// `sync_seq` only when a row actually changed.
    pub async fn set_site_url_if_missing(&self, feed_id: &str, site_url: &str) -> Result<bool> {
        let clean_site = site_url.trim();
        if clean_site.is_empty() || !roche_core::url_guard::is_syncable_public_url(clean_site) {
            return Ok(false);
        }
        let Ok(parsed_site) = roche_core::url_guard::parse_public_url(clean_site) else {
            return Ok(false);
        };
        let normalized_site = parsed_site.as_str();

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(Option<String>,)> = sqlx::query_as(
            "SELECT fs.site_url
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
               AND e.merged_into_id IS NULL",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((current_site,)) = existing else {
            return Ok(false);
        };
        if current_site.as_deref().map(str::trim).is_some_and(|s| !s.is_empty()) {
            return Ok(false);
        }

        let feed_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE feed_sources SET site_url = ?, hlc = ? WHERE collection_id = ?")
            .bind(normalized_site)
            .bind(&feed_hlc)
            .bind(feed_id)
            .execute(tx.conn())
            .await?;
        tx.commit().await?;
        Ok(true)
    }

    /// Persists a discovered feed title when the feed currently has no title or only a placeholder.
    ///
    /// Upgrades missing titles, raw feed URLs, and host fallbacks without overwriting a real or
    /// user-customized title or churning HLC/`sync_seq`. Returns `Ok(Some(resolved_title))` when
    /// a row was updated, or `Ok(None)` on a no-op.
    pub async fn set_title_if_placeholder(
        &self,
        feed_id: &str,
        title: &str,
    ) -> Result<Option<String>> {
        let clean_title = title.trim();
        if clean_title.is_empty() {
            return Ok(None);
        }

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(String, Option<String>, String)> = sqlx::query_as(
            "SELECT fs.feed_url, fs.feed_title, e.title
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
               AND e.merged_into_id IS NULL",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((feed_url, current_feed_title, current_entry_title)) = existing else {
            return Ok(None);
        };

        if is_placeholder_feed_title(Some(clean_title), &feed_url) {
            return Ok(None);
        }

        let feed_title_placeholder =
            is_placeholder_feed_title(current_feed_title.as_deref(), &feed_url);
        let entry_title_placeholder =
            is_placeholder_feed_title(Some(&current_entry_title), &feed_url);
        if !feed_title_placeholder && !entry_title_placeholder {
            return Ok(None);
        }

        let resolved_title = match (feed_title_placeholder, entry_title_placeholder) {
            (true, true) => clean_title,
            (true, false) => current_entry_title.trim(),
            (false, true) => current_feed_title.as_deref().map_or(clean_title, str::trim),
            (false, false) => return Ok(None),
        };
        if resolved_title.is_empty() {
            return Ok(None);
        }

        let now = now_utc();
        let mutated_source = if current_feed_title.as_deref() == Some(resolved_title) {
            false
        } else {
            let feed_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE feed_sources SET feed_title = ?, hlc = ? WHERE collection_id = ?")
                .bind(resolved_title)
                .bind(&feed_hlc)
                .bind(feed_id)
                .execute(tx.conn())
                .await?;
            true
        };
        let mutated_entry = if current_entry_title == resolved_title {
            false
        } else {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET title = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(resolved_title)
                .bind(now)
                .bind(&entry_hlc)
                .bind(feed_id)
                .execute(tx.conn())
                .await?;
            true
        };
        if !mutated_source && !mutated_entry {
            return Ok(None);
        }
        tx.commit().await?;
        Ok(Some(resolved_title.to_owned()))
    }

    pub(crate) async fn reclassify_feed_items_for_type_change_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        new_type: FeedType,
        now: UtcDateTime,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        match new_type {
            FeedType::Podcast => {
                Self::promote_feed_audio_items_to_podcast_in_tx(tx, feed_id, now).await
            }
            FeedType::Rss => Self::demote_feed_podcast_items_to_rss_in_tx(tx, feed_id, now).await,
            FeedType::Youtube | FeedType::Arxiv => Ok(Vec::new()),
        }
    }

    async fn promote_feed_audio_items_to_podcast_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        let rows: Vec<(String, EntryKind, Option<ContentType>, bool, bool)> = sqlx::query_as(
            "SELECT DISTINCT
                 e.id,
                 e.kind,
                 ec.content_type,
                 (ec.content_type = 'audio'
                     OR EXISTS (
                         SELECT 1 FROM entry_media em
                         WHERE em.entry_id = e.id
                           AND em.media_type = 'audio'
                           AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
                     )) AS has_audio,
                 EXISTS (
                     SELECT 1 FROM entry_media em
                     WHERE em.entry_id = e.id
                       AND em.media_type = 'video'
                       AND em.id LIKE 'enclosure:%'
                       AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
                 ) AS has_video_enclosure
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE ce.collection_id = ?
               AND e.merged_into_id IS NULL
               AND (
                   (e.kind IN ('article', 'podcast_episode')
                    AND (ec.content_type = 'audio'
                         OR EXISTS (
                             SELECT 1 FROM entry_media em
                             WHERE em.entry_id = e.id
                               AND em.media_type = 'audio'
                               AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
                         )))
                   OR (e.kind IN ('article', 'video', 'podcast_episode')
                       AND EXISTS (
                           SELECT 1 FROM entry_media em
                           WHERE em.entry_id = e.id
                             AND em.media_type = 'video'
                             AND em.id LIKE 'enclosure:%'
                             AND (em.remote_url IS NOT NULL OR em.local_path IS NOT NULL)
                       ))
               )",
        )
        .bind(feed_id)
        .fetch_all(tx.conn())
        .await?;
        let mut mutated_ids = Vec::new();
        for (entry_id, existing_kind, existing_ct, has_audio, has_video_enclosure) in rows {
            let target_ct = if has_audio && existing_kind != EntryKind::Video {
                ContentType::Audio
            } else if has_video_enclosure {
                ContentType::Video
            } else {
                continue;
            };
            let target_kind = if matches!(existing_kind, EntryKind::Article | EntryKind::Video) {
                EntryKind::PodcastEpisode
            } else {
                existing_kind
            };
            if existing_ct == Some(target_ct) && existing_kind == target_kind {
                continue;
            }
            if existing_ct != Some(target_ct) {
                if existing_ct.is_some() {
                    sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                        .bind(target_ct)
                        .bind(&entry_id)
                        .execute(tx.conn())
                        .await?;
                } else {
                    entries_core::insert_entry_content_in_tx(tx.conn(), &entry_id, None, target_ct)
                        .await?;
                }
            }
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(target_kind)
                .bind(now)
                .bind(&entry_hlc)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
            mutated_ids.push(entry_id);
        }
        Ok(mutated_ids)
    }

    async fn demote_feed_podcast_items_to_rss_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        let rows: Vec<(String, EntryKind, Option<ContentType>, Option<String>)> = sqlx::query_as(
            "SELECT DISTINCT e.id, e.kind, ec.content_type, e.url
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE ce.collection_id = ?
               AND e.merged_into_id IS NULL
               AND (e.kind = 'podcast_episode' OR ec.content_type = 'audio')
               AND NOT EXISTS (
                   SELECT 1 FROM collection_entries ce_other
                   JOIN feed_sources fs_other ON fs_other.collection_id = ce_other.collection_id
                   WHERE ce_other.entry_id = e.id
                     AND ce_other.collection_id != ?
                     AND fs_other.source_type = 'podcast'
               )",
        )
        .bind(feed_id)
        .bind(feed_id)
        .fetch_all(tx.conn())
        .await?;
        reclassify_rss_audio_rows_in_tx(tx, rows, now).await
    }

    pub async fn archive(&self, id: &str) -> Result<bool> {
        self.update_with_options(
            id,
            UpdateFeedParams { is_active: Some(false), ..UpdateFeedParams::default() },
        )
        .await
    }

    pub async fn unarchive(&self, id: &str) -> Result<bool> {
        self.update_with_options(
            id,
            UpdateFeedParams { is_active: Some(true), ..UpdateFeedParams::default() },
        )
        .await
    }

    pub(crate) async fn delete_feed_preserving_history_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        Self::delete_feed_preserving_history_at_hlc_in_tx(tx, feed_id, now, None).await
    }

    /// Reserves distinct `sync_seq` values on `sync_clock` and assigns each surviving entry in
    /// `entry_ids` its own `entries.sync_seq` (plus `entries.content_sync_seq` where
    /// `entry_content` or remote/duration `entry_media` exists). Distinct per-entry sequence
    /// numbers preserve `compute_sync_page_cutoff` page-shrinking when a large non-public feed
    /// becomes sync-visible (feed deletion, private->public feed URL transition, or promotion into
    /// a syncable collection).
    pub(crate) async fn bump_entries_sync_and_content_seq_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> std::result::Result<(), sqlx::Error> {
        const BUMP_VALUES_CHUNK_SIZE: usize = 200;
        if entry_ids.is_empty() {
            return Ok(());
        }
        let mut unique: Vec<&str> = Vec::with_capacity(entry_ids.len());
        let mut seen: HashSet<&str> = HashSet::with_capacity(entry_ids.len());
        for id in entry_ids {
            if seen.insert(id.as_str()) {
                unique.push(id.as_str());
            }
        }
        let live_ids: Vec<String> = fetch_chunked_scalar_by_ids(
            &mut *conn,
            &unique,
            "SELECT id FROM entries WHERE id IN (",
            ")",
        )
        .await?;
        if live_ids.is_empty() {
            return Ok(());
        }
        let count = i64::try_from(live_ids.len()).unwrap_or(i64::MAX);
        sqlx::query("UPDATE sync_clock SET current_seq = current_seq + ? WHERE id = 1")
            .bind(count)
            .execute(&mut *conn)
            .await?;
        let end_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(&mut *conn)
            .await?;
        let mut next_seq = end_seq - count + 1;

        let _ = exec_chunked_with_size(&mut *conn, &live_ids, BUMP_VALUES_CHUNK_SIZE, |chunk| {
            let chunk_start = next_seq;
            next_seq += i64::try_from(chunk.len()).unwrap_or(0);
            let mut update_qb = QueryBuilder::<Sqlite>::new("WITH b(id, seq) AS (");
            update_qb.push_values(chunk.iter().enumerate(), |mut b, (idx, id)| {
                let seq = chunk_start + i64::try_from(idx).unwrap_or(0);
                b.push_bind(id.as_str()).push_bind(seq);
            });
            update_qb.push(
                ") UPDATE entries
                   SET sync_seq = b.seq,
                       content_sync_seq = CASE
                           WHEN EXISTS (SELECT 1 FROM entry_content ec WHERE ec.entry_id = entries.id)
                             OR EXISTS (
                                 SELECT 1 FROM entry_media em
                                 WHERE em.entry_id = entries.id
                                   AND (em.remote_url IS NOT NULL OR em.duration IS NOT NULL)
                             )
                           THEN b.seq
                           ELSE content_sync_seq
                       END
                   FROM b
                   WHERE entries.id = b.id",
            );
            update_qb
        })
        .await?;
        Ok(())
    }

    pub(crate) async fn bump_feed_member_sync_and_content_seq_in_tx(
        conn: &mut SqliteConnection,
        feed_id: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let member_ids: Vec<String> =
            sqlx::query_scalar("SELECT entry_id FROM collection_entries WHERE collection_id = ?")
                .bind(feed_id)
                .fetch_all(&mut *conn)
                .await?;
        Self::bump_entries_sync_and_content_seq_in_tx(conn, &member_ids).await
    }

    pub(crate) async fn bump_private_feed_member_on_promotion_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let feed_urls: Vec<String> = sqlx::query_scalar(
            "SELECT fs.feed_url
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE ce.entry_id = ?",
        )
        .bind(entry_id)
        .fetch_all(&mut *conn)
        .await?;
        if feed_urls.iter().any(|u| !is_syncable_public_url(u)) {
            Self::bump_entries_sync_and_content_seq_in_tx(conn, &[entry_id.to_owned()]).await?;
        }
        Ok(())
    }

    pub(crate) async fn bump_private_feed_members_on_promotion_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> std::result::Result<(), sqlx::Error> {
        match entry_ids {
            [] => return Ok(()),
            [single] => {
                return Self::bump_private_feed_member_on_promotion_in_tx(conn, single).await;
            }
            _ => {}
        }
        let rows: Vec<(String, String)> = fetch_chunked_by_ids(
            &mut *conn,
            entry_ids,
            "SELECT ce.entry_id, fs.feed_url
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE ce.entry_id IN (",
            ")",
        )
        .await?;
        let mut to_bump: Vec<String> = Vec::new();
        let mut seen_bump: HashSet<String> = HashSet::new();
        for (entry_id, feed_url) in rows {
            if !is_syncable_public_url(&feed_url) && seen_bump.insert(entry_id.clone()) {
                to_bump.push(entry_id);
            }
        }
        if !to_bump.is_empty() {
            Self::bump_entries_sync_and_content_seq_in_tx(conn, &to_bump).await?;
        }
        Ok(())
    }

    pub(crate) async fn delete_feed_preserving_history_at_hlc_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: UtcDateTime,
        sync_tombstone: Option<(&str, UtcDateTime)>,
    ) -> std::result::Result<(), sqlx::Error> {
        let feed_url: Option<String> =
            sqlx::query_scalar("SELECT feed_url FROM feed_sources WHERE collection_id = ?")
                .bind(feed_id)
                .fetch_optional(tx.conn())
                .await?;
        let is_non_public_feed = feed_url.as_deref().is_some_and(|u| !is_syncable_public_url(u));

        let member_rows: Vec<(String, bool)> = sqlx::query_as(
            "SELECT ce.entry_id,
                    EXISTS (
                        SELECT 1 FROM collection_entries ce2
                        JOIN feed_sources fs2 ON fs2.collection_id = ce2.collection_id
                        WHERE ce2.entry_id = ce.entry_id
                          AND ce2.collection_id != ?
                    ) AS keep_in_inbox
             FROM collection_entries ce
             WHERE ce.collection_id = ?",
        )
        .bind(feed_id)
        .bind(feed_id)
        .fetch_all(tx.conn())
        .await?;

        let member_ids: Vec<String> = if is_non_public_feed {
            member_rows.iter().map(|(id, _)| id.clone()).collect()
        } else {
            Vec::new()
        };

        for (entry_id, keep_in_inbox) in member_rows {
            if keep_in_inbox {
                sqlx::query(
                    "DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
                )
                .bind(feed_id)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
            } else {
                let _ = ItemRepo::delete_inbox_item_preserving_history_at_hlc_in_tx(
                    tx,
                    &entry_id,
                    false,
                    now,
                    sync_tombstone,
                )
                .await?;
            }
        }

        sqlx::query!("DELETE FROM feed_sources WHERE collection_id = ?", feed_id)
            .execute(tx.conn())
            .await?;

        if is_non_public_feed && !member_ids.is_empty() {
            Self::bump_entries_sync_and_content_seq_in_tx(tx.conn(), &member_ids).await?;
        }

        let has_preserved_children: Option<i64> = sqlx::query_scalar!(
            "SELECT 1 AS \"found!: i64\" FROM collection_entries WHERE collection_id = ? LIMIT 1",
            feed_id,
        )
        .fetch_optional(tx.conn())
        .await?;

        if has_preserved_children.is_some()
            || ItemRepo::entry_has_catalog_history_in_tx(tx.conn(), feed_id).await?
        {
            sqlx::query!("DELETE FROM collection_specs WHERE collection_id = ?", feed_id)
                .execute(tx.conn())
                .await?;
            sqlx::query!("UPDATE entries SET updated_at = ? WHERE id = ?", now as _, feed_id)
                .execute(tx.conn())
                .await?;
        } else {
            sqlx::query!("DELETE FROM entries WHERE id = ?", feed_id).execute(tx.conn()).await?;
        }
        Ok(())
    }

    pub async fn delete(&self, id: &str) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let deleted_url: Option<String> =
            sqlx::query_scalar!("SELECT feed_url FROM feed_sources WHERE collection_id = ?", id,)
                .fetch_optional(tx.conn())
                .await?;
        let Some(feed_url) = deleted_url else {
            return Ok(false);
        };

        Self::delete_feed_preserving_history_in_tx(&mut tx, id, now).await?;

        let tomb_hlc = tx.next_hlc().await?;
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Feed,
            &feed_natural_key(&feed_url),
            now,
            &tomb_hlc,
        )
        .await?;
        SyncRepo::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Feed,
            id,
            now,
            &tomb_hlc,
        )
        .await?;
        tx.commit().await?;
        self.migration_guard.clear(id);
        Ok(true)
    }
}
