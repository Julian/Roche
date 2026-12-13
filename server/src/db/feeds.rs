use chrono::{DateTime, Datelike, Utc};
use serde::{Deserialize, Serialize};
use sqlx::{SqliteConnection, SqlitePool};
use url::Url;

use super::{
    ActivityAction, ActivityEntityType, CatalogRepo, ContentType, DbError, DbResult as Result,
    EntryKind, FeedType, InboxState, ItemRepo, MediaRepo, SyncRepo, WriteLock, WriteTx,
    entries_core::{self, EntryInsertParams, EntryMetadataBackfill, resolve_dedup_entry_id},
    sync::{
        MAX_CONSECUTIVE_FAILURES, SCHEME_FEED_GUID, SERVER_PEER_ID, canonicalize_sync_url,
        deterministic_feed_id, deterministic_item_id, feed_guid_identifier_value, feed_natural_key,
        item_natural_key, normalize_consecutive_failures,
    },
};
use crate::{
    domain::{NewEpisodesAction, OpmlOutline, PodcastFeedSettings, PodcastFeedSettingsPatch},
    feeds::{
        PodcastEpisodeMeta, backfill_podcast_metadata_json, is_placeholder_feed_title,
        is_url_placeholder_feed_title, merge_podcast_metadata_json,
    },
    util::{
        clock::now_utc,
        media_urls::{extract_arxiv_id, extract_youtube_channel_id},
    },
};

/// Read-only feed subscription projection over the unified `entries` + `collection_specs`
/// (`mode = 'feed'`, `collection_role = 'feed'`) + `feed_sources` tables.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[allow(clippy::struct_field_names)]
pub struct Feed {
    pub id: String,
    pub feed_type: FeedType,
    pub url: Url,
    pub title: Option<String>,
    pub description: Option<String>,
    #[serde(default)]
    pub thumbnail_url: Option<String>,
    pub language: Option<String>,
    pub poll_interval: i64,
    pub last_polled: Option<DateTime<Utc>>,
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
    #[serde(flatten)]
    pub podcast_settings: PodcastFeedSettings,
    pub created_at: DateTime<Utc>,
    pub unread_count: i64,
}

macro_rules! feed_select_sql {
    ($suffix:literal) => {
        concat!(
            "SELECT fs.collection_id AS id,
       fs.source_type AS feed_type,
       fs.feed_url AS url,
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
       fs.auto_download_episodes,
       fs.custom_playback_speed,
       fs.skip_intro_secs,
       fs.skip_ending_secs,
       fs.skip_silence,
       fs.new_episodes_action,
       fs.include_filter,
       fs.exclude_filter,
       fs.min_duration_secs,
       e.created_at,
       (SELECT COUNT(*)
        FROM collection_entries ce
        JOIN entry_state es ON es.entry_id = ce.entry_id
        JOIN entries ie ON ie.id = ce.entry_id
        WHERE ce.collection_id = fs.collection_id
          AND ie.merged_into_id IS NULL
          AND es.inbox_state = 'unread'
          AND NOT EXISTS (
              SELECT 1 FROM consumption_log cl_f
              WHERE cl_f.entry_id = ie.id AND cl_f.status = 'consumed'
          )) AS unread_count
FROM feed_sources fs
JOIN entries e ON e.id = fs.collection_id ",
            $suffix
        )
    };
}

const FEED_SELECT_BY_ID_SQL: &str = feed_select_sql!("WHERE fs.collection_id = ?");
const FEED_SELECT_ALL_SQL: &str = "SELECT fs.collection_id AS id,
       fs.source_type AS feed_type,
       fs.feed_url AS url,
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
       fs.auto_download_episodes,
       fs.custom_playback_speed,
       fs.skip_intro_secs,
       fs.skip_ending_secs,
       fs.skip_silence,
       fs.new_episodes_action,
       fs.include_filter,
       fs.exclude_filter,
       fs.min_duration_secs,
       e.created_at,
       COALESCE(uc.unread_count, 0) AS unread_count
FROM feed_sources fs
JOIN entries e ON e.id = fs.collection_id
LEFT JOIN (
    SELECT ce.collection_id, COUNT(*) AS unread_count
    FROM entry_state es
    JOIN entries ie ON ie.id = es.entry_id
    JOIN collection_entries ce ON ce.entry_id = es.entry_id
    JOIN feed_sources fs_u ON fs_u.collection_id = ce.collection_id
    WHERE es.inbox_state = 'unread'
      AND ie.merged_into_id IS NULL
      AND NOT EXISTS (
          SELECT 1 FROM consumption_log cl_f
          WHERE cl_f.entry_id = ie.id AND cl_f.status = 'consumed'
      )
    GROUP BY ce.collection_id
) uc ON uc.collection_id = fs.collection_id
ORDER BY e.created_at DESC";
const FEED_SELECT_ACTIVE_POLL_SQL: &str = "SELECT fs.collection_id AS id,
       fs.source_type AS feed_type,
       fs.feed_url AS url,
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
       fs.auto_download_episodes,
       fs.custom_playback_speed,
       fs.skip_intro_secs,
       fs.skip_ending_secs,
       fs.skip_silence,
       fs.new_episodes_action,
       fs.include_filter,
       fs.exclude_filter,
       fs.min_duration_secs,
       e.created_at,
       0 AS unread_count
FROM feed_sources fs
JOIN entries e ON e.id = fs.collection_id
WHERE fs.is_active = 1";

#[derive(sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct RawFeedRow {
    id: String,
    feed_type: FeedType,
    url: String,
    title: Option<String>,
    description: Option<String>,
    thumbnail_url: Option<String>,
    language: Option<String>,
    poll_interval: i64,
    last_polled: Option<DateTime<Utc>>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    is_active: bool,
    include_shorts: bool,
    fetch_full_content: bool,
    auto_download_episodes: bool,
    custom_playback_speed: Option<f64>,
    skip_intro_secs: i64,
    skip_ending_secs: i64,
    skip_silence: Option<bool>,
    new_episodes_action: NewEpisodesAction,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
    created_at: DateTime<Utc>,
    unread_count: i64,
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
            podcast_settings: PodcastFeedSettings {
                auto_download_episodes: raw.auto_download_episodes,
                custom_playback_speed: raw.custom_playback_speed,
                skip_intro_secs: raw.skip_intro_secs,
                skip_ending_secs: raw.skip_ending_secs,
                skip_silence: raw.skip_silence,
                new_episodes_action: raw.new_episodes_action,
                include_filter: raw.include_filter,
                exclude_filter: raw.exclude_filter,
                min_duration_secs: raw.min_duration_secs,
            },
            created_at: raw.created_at,
            unread_count: raw.unread_count,
        })
    }
}

#[derive(Debug, Clone)]
pub struct PollItemCandidate {
    pub title: String,
    pub url: Url,
    pub guid: Option<String>,
    pub creators: Vec<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub summary: String,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub duration: Option<i64>,
    pub podcast_meta: Option<PodcastEpisodeMeta>,
    pub content_type: ContentType,
}

#[derive(Debug, Clone)]
pub struct PollBatch {
    pub title: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub items: Vec<PollItemCandidate>,
}

#[derive(Debug, Clone)]
pub struct BackfillVideoCandidate {
    pub title: String,
    pub watch_url: Url,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub published_at: Option<DateTime<Utc>>,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackfillBatchCounts {
    pub inserted: usize,
    #[serde(default)]
    pub linked: usize,
    pub existing: usize,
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
pub(super) async fn reclassify_rss_audio_rows_in_tx(
    tx: &mut WriteTx<'_>,
    rows: Vec<(String, EntryKind, ContentType, Option<String>)>,
    now: DateTime<Utc>,
) -> std::result::Result<(), sqlx::Error> {
    for (entry_id, existing_kind, existing_ct, entry_url) in rows {
        let target_ct = entry_url
            .as_deref()
            .and_then(|raw| Url::parse(raw.trim()).ok())
            .map_or(ContentType::Article, |parsed| roche_core::classify::classify_url(&parsed));
        let target_kind = EntryKind::for_feed_item(Some(FeedType::Rss), target_ct);
        if existing_ct != target_ct {
            sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                .bind(target_ct)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
        }
        if existing_kind != target_kind || existing_ct != target_ct {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(target_kind)
                .bind(now)
                .bind(&entry_hlc)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
        }
    }
    Ok(())
}

pub(super) struct NewFeedRow<'a> {
    pub id: &'a str,
    pub feed_url: &'a str,
    pub feed_type: FeedType,
    pub title: Option<&'a str>,
    pub description: Option<&'a str>,
    pub thumbnail_url: Option<&'a str>,
    pub language: Option<&'a str>,
    pub poll_interval: i64,
    pub is_active: bool,
    pub include_shorts: bool,
    pub fetch_full_content: bool,
    pub podcast_settings: PodcastFeedSettings,
    pub last_polled: Option<DateTime<Utc>>,
    pub last_polled_by: Option<&'a str>,
    pub last_error: Option<&'a str>,
    pub last_error_by: Option<&'a str>,
    pub consecutive_failures: i64,
    pub created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    pub entry_hlc: Option<&'a str>,
    pub feed_hlc: Option<&'a str>,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedPollMeta {
    feed_url: String,
    source_type: FeedType,
    feed_title: Option<String>,
    entry_title: String,
    summary: Option<String>,
    language: Option<String>,
    last_polled_at: Option<DateTime<Utc>>,
    new_episodes_action: NewEpisodesAction,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
}

#[derive(sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct ExistingPollItemSnapshot {
    inbox_state: Option<InboxState>,
    is_consumed: bool,
    already_linked: bool,
    has_thumb: bool,
    has_creators: bool,
    kind: EntryKind,
    content_type: Option<ContentType>,
    content_trimmed_bytes: Option<i64>,
}

pub struct FeedRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

impl<'a> FeedRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    #[cfg(test)]
    pub async fn create(
        &self,
        feed_type: FeedType,
        url: &Url,
        title: Option<&str>,
        description: Option<&str>,
    ) -> Result<Feed> {
        self.create_with_interval(feed_type, url, title, description, 30).await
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
        let (min_dur_set, min_dur_val) =
            patch.min_duration_secs.map_or((false, None), |v| (true, v));
        sqlx::query(
            "UPDATE feed_sources
             SET auto_download_episodes = COALESCE(?, auto_download_episodes),
                 custom_playback_speed = CASE WHEN ? THEN ? ELSE custom_playback_speed END,
                 skip_intro_secs = COALESCE(?, skip_intro_secs),
                 skip_ending_secs = COALESCE(?, skip_ending_secs),
                 skip_silence = CASE WHEN ? THEN ? ELSE skip_silence END,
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

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    async fn reactivate_archived_feed_in_tx(
        tx: &mut WriteTx<'_>,
        url_str: &str,
        _det_id: &str,
        requested_feed_type: Option<FeedType>,
        title: Option<&str>,
        description: Option<&str>,
        include_shorts: Option<bool>,
        fetch_full_content: Option<bool>,
        thumbnail_url: Option<&str>,
        podcast_settings: Option<&PodcastFeedSettingsPatch>,
        prefer_incoming_title: bool,
        now: DateTime<Utc>,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let existing_archived: Option<(String, FeedType, Option<String>)> = sqlx::query_as(
            "SELECT collection_id, source_type, feed_title FROM feed_sources
             WHERE feed_url = ? AND is_active = 0
             LIMIT 1",
        )
        .bind(url_str)
        .fetch_optional(tx.conn())
        .await?;

        let Some((existing_id, existing_type, existing_feed_title)) = existing_archived else {
            return Ok(None);
        };

        let target_type = match (existing_type, requested_feed_type) {
            (FeedType::Rss, Some(FeedType::Podcast)) => FeedType::Podcast,
            (FeedType::Podcast, Some(FeedType::Rss)) => FeedType::Rss,
            _ => existing_type,
        };
        let target_kind = entry_kind_for_feed_type(target_type);
        let yt_channel_id = (target_type == FeedType::Youtube)
            .then(|| extract_youtube_channel_id(url_str))
            .flatten();
        let yt_channel_url =
            yt_channel_id.as_deref().map(|cid| format!("https://www.youtube.com/channel/{cid}"));
        let yt_url_match_key =
            yt_channel_url.as_deref().and_then(roche_core::identity::canonicalize_url_match_key);

        let clean_incoming_title = title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, url_str));
        let clean_existing_title = existing_feed_title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, url_str));
        let resolved_title =
            if prefer_incoming_title || is_placeholder_feed_title(clean_existing_title, url_str) {
                clean_incoming_title.or(clean_existing_title)
            } else {
                clean_existing_title.or(clean_incoming_title)
            };

        let feed_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE feed_sources
             SET is_active = 1,
                 source_type = ?,
                 feed_title = ?,
                 include_shorts = COALESCE(?, include_shorts),
                 fetch_full_content = COALESCE(?, fetch_full_content),
                 consecutive_failures = 0,
                 last_error = NULL,
                 last_error_by = NULL,
                 hlc = ?
             WHERE collection_id = ?",
        )
        .bind(target_type)
        .bind(resolved_title)
        .bind(include_shorts)
        .bind(fetch_full_content)
        .bind(&feed_hlc)
        .bind(&existing_id)
        .execute(tx.conn())
        .await?;

        if let Some(patch) = podcast_settings
            && !patch.is_empty()
        {
            Self::apply_podcast_settings_patch_in_tx(tx.conn(), &existing_id, patch, &feed_hlc)
                .await?;
        }

        let entry_hlc = tx.next_hlc().await?;
        if prefer_incoming_title {
            sqlx::query(
                "UPDATE entries
                 SET kind = ?,
                     title = COALESCE(?, title),
                     summary = COALESCE(?, summary),
                     url = COALESCE(?, url),
                     url_match_key = COALESCE(?, url_match_key),
                     thumbnail_url = COALESCE(?, thumbnail_url),
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(target_kind)
            .bind(resolved_title)
            .bind(description)
            .bind(yt_channel_url.as_deref())
            .bind(yt_url_match_key.as_deref())
            .bind(thumbnail_url)
            .bind(now)
            .bind(&entry_hlc)
            .bind(&existing_id)
            .execute(tx.conn())
            .await?;
        } else {
            sqlx::query(
                "UPDATE entries
                 SET kind = ?,
                     title = COALESCE(?, title),
                     url = COALESCE(?, url),
                     url_match_key = COALESCE(?, url_match_key),
                     thumbnail_url = COALESCE(?, thumbnail_url),
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(target_kind)
            .bind(resolved_title)
            .bind(yt_channel_url.as_deref())
            .bind(yt_url_match_key.as_deref())
            .bind(thumbnail_url)
            .bind(now)
            .bind(&entry_hlc)
            .bind(&existing_id)
            .execute(tx.conn())
            .await?;
        }

        if let Some(cid) = yt_channel_id {
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), &existing_id, "youtube", &cid)
                .await?;
        }

        if target_type != existing_type {
            Self::reclassify_feed_items_for_type_change_in_tx(tx, &existing_id, target_type, now)
                .await?;
        }

        SyncRepo::record_activity(
            tx.conn(),
            ActivityEntityType::Feed,
            &existing_id,
            ActivityAction::Unarchive,
            now,
        )
        .await?;

        Ok(Some(existing_id))
    }

    pub async fn create_with_interval(
        &self,
        feed_type: FeedType,
        url: &Url,
        title: Option<&str>,
        description: Option<&str>,
        poll_interval: i64,
    ) -> Result<Feed> {
        self.create_with_options(
            feed_type,
            url,
            title,
            description,
            poll_interval,
            false,
            false,
            None,
            None,
        )
        .await
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    pub async fn create_with_options(
        &self,
        feed_type: FeedType,
        url: &Url,
        title: Option<&str>,
        description: Option<&str>,
        poll_interval: i64,
        include_shorts: bool,
        fetch_full_content: bool,
        thumbnail_url: Option<&str>,
        podcast_settings: Option<&PodcastFeedSettingsPatch>,
    ) -> Result<Feed> {
        let url_str = url.as_str();
        let clean_title = title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, url_str));
        let id = deterministic_feed_id(url_str);
        let nat_key = feed_natural_key(url_str);
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &id).await?;

        if let Some(existing_id) = Self::reactivate_archived_feed_in_tx(
            &mut tx,
            url_str,
            &id,
            Some(feed_type),
            clean_title,
            description,
            Some(include_shorts),
            Some(fetch_full_content),
            thumbnail_url,
            podcast_settings,
            true,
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

        Self::insert_feed_in_tx(
            &mut tx,
            &NewFeedRow {
                id: &id,
                feed_url: url_str,
                feed_type,
                title: clean_title,
                description,
                thumbnail_url,
                language: None,
                poll_interval,
                is_active: true,
                include_shorts,
                fetch_full_content,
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

        tx.commit().await?;

        let clean_thumb = thumbnail_url.map(str::trim).filter(|s| !s.is_empty());

        Ok(Feed {
            id,
            feed_type,
            url: url.clone(),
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
            include_shorts,
            fetch_full_content,
            podcast_settings: resolved_podcast_settings,
            created_at: now,
            unread_count: 0,
        })
    }

    #[allow(clippy::too_many_lines)]
    pub(super) async fn insert_feed_in_tx(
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
             (collection_id, feed_url, source_type, feed_title, language, poll_interval,
              is_active, include_shorts, fetch_full_content,
              auto_download_episodes, custom_playback_speed, skip_intro_secs, skip_ending_secs,
              skip_silence, new_episodes_action, include_filter, exclude_filter, min_duration_secs,
              last_polled_at, last_polled_by, last_error, last_error_by, consecutive_failures, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(row.id)
        .bind(row.feed_url)
        .bind(row.feed_type)
        .bind(row.title)
        .bind(row.language)
        .bind(row.poll_interval)
        .bind(row.is_active)
        .bind(row.include_shorts)
        .bind(row.fetch_full_content)
        .bind(row.podcast_settings.auto_download_episodes)
        .bind(row.podcast_settings.custom_playback_speed)
        .bind(row.podcast_settings.skip_intro_secs)
        .bind(row.podcast_settings.skip_ending_secs)
        .bind(row.podcast_settings.skip_silence)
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

        SyncRepo::record_activity(
            tx.conn(),
            ActivityEntityType::Feed,
            row.id,
            ActivityAction::Create,
            row.updated_at,
        )
        .await
    }

    pub async fn import_outlines(
        &self,
        outlines: Vec<OpmlOutline>,
        default_interval: i64,
    ) -> Result<Vec<Feed>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let mut imported = Vec::new();

        for outline in outlines {
            if let Some(feed) =
                Self::import_single_outline_in_tx(&mut tx, outline, default_interval, now).await?
            {
                imported.push(feed);
            }
        }

        tx.commit().await?;
        Ok(imported)
    }

    async fn import_single_outline_in_tx(
        tx: &mut WriteTx<'_>,
        outline: OpmlOutline,
        default_interval: i64,
        now: DateTime<Utc>,
    ) -> Result<Option<Feed>> {
        let xml_url_str = outline.xml_url.as_str();
        let id = deterministic_feed_id(xml_url_str);
        let nat_key = feed_natural_key(xml_url_str);
        let clean_title = outline
            .title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, xml_url_str));
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &id).await?;

        if let Some(existing_id) = Self::reactivate_archived_feed_in_tx(
            tx,
            xml_url_str,
            &id,
            (outline.feed_type == FeedType::Podcast).then_some(FeedType::Podcast),
            clean_title,
            None,
            None,
            None,
            None,
            None,
            false,
            now,
        )
        .await?
        {
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &existing_id).await?;
            let raw = sqlx::query_as::<_, RawFeedRow>(FEED_SELECT_BY_ID_SQL)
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
                feed_type: outline.feed_type,
                title: clean_title,
                description: None,
                thumbnail_url: None,
                language: None,
                poll_interval: default_interval,
                is_active: true,
                include_shorts: false,
                fetch_full_content: false,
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
            podcast_settings: PodcastFeedSettings::default(),
            created_at: now,
            unread_count: 0,
        }))
    }

    pub async fn get(&self, id: &str) -> Result<Option<Feed>> {
        let raw = sqlx::query_as::<_, RawFeedRow>(FEED_SELECT_BY_ID_SQL)
            .bind(id)
            .fetch_optional(self.pool)
            .await?;
        Ok(raw.map(Feed::try_from).transpose()?)
    }

    pub async fn count(&self) -> Result<usize> {
        let count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM feed_sources").fetch_one(self.pool).await?;
        Ok(usize::try_from(count).unwrap_or(0))
    }

    pub async fn list(&self) -> Result<Vec<Feed>> {
        let mut conn = self.pool.acquire().await?;
        Self::list_in_tx(&mut conn).await
    }

    pub(crate) async fn list_in_tx(conn: &mut SqliteConnection) -> Result<Vec<Feed>> {
        let rows = sqlx::query_as::<_, RawFeedRow>(FEED_SELECT_ALL_SQL).fetch_all(conn).await?;
        Ok(rows.into_iter().map(Feed::try_from).collect::<std::result::Result<Vec<_>, _>>()?)
    }

    pub async fn update(
        &self,
        id: &str,
        title: Option<&str>,
        poll_interval: Option<i64>,
        is_active: Option<bool>,
        feed_type: Option<FeedType>,
        url: Option<&Url>,
    ) -> Result<bool> {
        self.update_with_options(
            id,
            title,
            poll_interval,
            is_active,
            feed_type,
            url,
            None,
            None,
            None,
            None,
        )
        .await
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    pub async fn update_with_options(
        &self,
        id: &str,
        title: Option<&str>,
        poll_interval: Option<i64>,
        is_active: Option<bool>,
        feed_type: Option<FeedType>,
        url: Option<&Url>,
        include_shorts: Option<bool>,
        fetch_full_content: Option<bool>,
        thumbnail_url: Option<&str>,
        podcast_settings: Option<&PodcastFeedSettingsPatch>,
    ) -> Result<bool> {
        let clean_thumb = thumbnail_url.map(str::trim).filter(|s| !s.is_empty());
        let has_podcast_patch = podcast_settings.is_some_and(|p| !p.is_empty());
        if title.is_none()
            && poll_interval.is_none()
            && is_active.is_none()
            && feed_type.is_none()
            && url.is_none()
            && include_shorts.is_none()
            && fetch_full_content.is_none()
            && clean_thumb.is_none()
            && !has_podcast_patch
        {
            return Ok(self.get(id).await?.is_some());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let existing_feed: Option<(String, FeedType, Option<String>, String)> = sqlx::query_as(
            "SELECT fs.feed_url, fs.source_type, fs.feed_title, e.title
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((existing_feed_url, existing_type, existing_feed_title, existing_entry_title)) =
            existing_feed
        else {
            return Ok(false);
        };

        let mut current_feed_url = existing_feed_url.clone();
        let mut url_changed = false;
        let mut mutated = false;
        let feed_hlc = tx.next_hlc().await?;

        let target_url_for_title = url.map_or(existing_feed_url.as_str(), Url::as_str);
        let effective_incoming_title = title.map(str::trim).filter(|t| {
            !t.is_empty()
                && !is_url_placeholder_feed_title(t, &existing_feed_url)
                && !is_url_placeholder_feed_title(t, target_url_for_title)
        });

        if let Some(new_url) = url {
            let new_url_str = new_url.as_str();
            if new_url_str != existing_feed_url {
                let conflict: Option<String> = sqlx::query_scalar(
                    "SELECT collection_id FROM feed_sources
                     WHERE collection_id != ? AND feed_url = ?
                     LIMIT 1",
                )
                .bind(id)
                .bind(new_url_str)
                .fetch_optional(tx.conn())
                .await?;
                if conflict.is_some() {
                    return Err(DbError::Conflict(format!(
                        "Another feed already uses '{new_url_str}'"
                    )));
                }

                let new_nat_key = feed_natural_key(new_url_str);
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &new_nat_key)
                    .await?;
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, id).await?;

                let clear_old_placeholder_title = effective_incoming_title.is_none()
                    && is_placeholder_feed_title(
                        existing_feed_title.as_deref(),
                        &existing_feed_url,
                    );
                sqlx::query(
                    "UPDATE feed_sources
                     SET feed_url = ?,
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
                .bind(&feed_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;

                entries_core::replace_entry_identifier_in_tx(
                    tx.conn(),
                    id,
                    "feed_url",
                    &new_nat_key,
                )
                .await?;
                SyncRepo::copy_item_tombstones_for_feed_url_change(
                    tx.conn(),
                    &existing_feed_url,
                    new_url_str,
                )
                .await?;

                let effective_type = feed_type.unwrap_or(existing_type);
                let yt_channel_id = (effective_type == FeedType::Youtube)
                    .then(|| extract_youtube_channel_id(new_url_str))
                    .flatten();
                let yt_channel_url = yt_channel_id
                    .as_deref()
                    .map(|cid| format!("https://www.youtube.com/channel/{cid}"));
                let yt_url_match_key = yt_channel_url
                    .as_deref()
                    .and_then(roche_core::identity::canonicalize_url_match_key);
                let clear_yt_channel_fields =
                    effective_type == FeedType::Youtube && yt_channel_id.is_none();
                if let Some(cid) = yt_channel_id {
                    entries_core::replace_entry_identifier_in_tx(tx.conn(), id, "youtube", &cid)
                        .await?;
                } else if clear_yt_channel_fields {
                    sqlx::query(
                        "DELETE FROM entry_identifiers WHERE scheme = 'youtube' AND entry_id = ?",
                    )
                    .bind(id)
                    .execute(tx.conn())
                    .await?;
                }

                let entry_hlc = tx.next_hlc().await?;
                let reset_entry_title = effective_incoming_title.is_none()
                    && (clear_old_placeholder_title
                        || is_placeholder_feed_title(
                            Some(&existing_entry_title),
                            &existing_feed_url,
                        ));
                if reset_entry_title {
                    let next_entry_title = if clear_old_placeholder_title {
                        new_url_str
                    } else {
                        existing_feed_title.as_deref().unwrap_or(new_url_str)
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
                    .bind(clean_thumb)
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
                    .bind(clean_thumb)
                    .bind(now)
                    .bind(&entry_hlc)
                    .bind(id)
                    .execute(tx.conn())
                    .await?;
                }
                current_feed_url = new_url_str.to_owned();
                url_changed = true;
                mutated = true;
            }
        }

        if !url_changed && let Some(thumb) = clean_thumb {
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
            mutated = true;
        }

        if let Some(t) = effective_incoming_title {
            sqlx::query("UPDATE feed_sources SET feed_title = ?, hlc = ? WHERE collection_id = ?")
                .bind(t)
                .bind(&feed_hlc)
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
        } else if title.is_some()
            && !url_changed
            && existing_feed_title
                .as_deref()
                .is_some_and(|cur| is_url_placeholder_feed_title(cur, &current_feed_url))
        {
            sqlx::query(
                "UPDATE feed_sources SET feed_title = NULL, hlc = ? WHERE collection_id = ?",
            )
            .bind(&feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
            mutated = true;
        }
        if let Some(interval) = poll_interval {
            sqlx::query(
                "UPDATE feed_sources SET poll_interval = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(interval)
            .bind(&feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
            mutated = true;
        }
        if let Some(shorts) = include_shorts {
            sqlx::query(
                "UPDATE feed_sources SET include_shorts = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(shorts)
            .bind(&feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
            mutated = true;
        }
        if let Some(fetch_full) = fetch_full_content {
            let effective_fetch_full =
                fetch_full && feed_type.unwrap_or(existing_type) == FeedType::Rss;
            sqlx::query(
                "UPDATE feed_sources SET fetch_full_content = ?, hlc = ? WHERE collection_id = ?",
            )
            .bind(effective_fetch_full)
            .bind(&feed_hlc)
            .bind(id)
            .execute(tx.conn())
            .await?;
            mutated = true;
        }
        if let Some(active) = is_active {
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
                .bind(&feed_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
            } else {
                sqlx::query(
                    "UPDATE feed_sources SET is_active = 0, hlc = ? WHERE collection_id = ?",
                )
                .bind(&feed_hlc)
                .bind(id)
                .execute(tx.conn())
                .await?;
            }
            mutated = true;
        }
        if let Some(new_type) = feed_type
            && matches!(
                (existing_type, new_type),
                (FeedType::Rss, FeedType::Podcast) | (FeedType::Podcast, FeedType::Rss)
            )
        {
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
            .bind(&feed_hlc)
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
            Self::reclassify_feed_items_for_type_change_in_tx(&mut tx, id, new_type, now).await?;
            mutated = true;
        }
        if let Some(patch) = podcast_settings
            && !patch.is_empty()
        {
            Self::apply_podcast_settings_patch_in_tx(tx.conn(), id, patch, &feed_hlc).await?;
            mutated = true;
        }
        if !mutated {
            return Ok(true);
        }
        sqlx::query!("UPDATE entries SET updated_at = ? WHERE id = ?", now as _, id)
            .execute(tx.conn())
            .await?;

        let action = match is_active {
            Some(false) => ActivityAction::Archive,
            Some(true) => ActivityAction::Unarchive,
            None => ActivityAction::Update,
        };

        SyncRepo::record_activity(tx.conn(), ActivityEntityType::Feed, id, action, now).await?;

        tx.commit().await?;
        Ok(true)
    }

    /// Persists a validated public `thumbnail_url` on a feed's `entries` row without churning
    /// `hlc` or `sync_seq` when the thumbnail is already set (unless `overwrite_existing` is
    /// `true`) or unchanged.
    pub async fn set_thumbnail_url(
        &self,
        feed_id: &str,
        thumbnail_url: &str,
        overwrite_existing: bool,
    ) -> Result<bool> {
        let clean_thumb = thumbnail_url.trim();
        if clean_thumb.is_empty() {
            return Err(DbError::InvalidInput("Thumbnail URL cannot be empty".to_owned()));
        }
        let parsed_thumb = crate::util::url_guard::parse_public_url(clean_thumb)
            .map_err(|e| DbError::InvalidInput(format!("Invalid thumbnail URL: {e}")))?;
        if parsed_thumb.scheme() != "https" {
            return Err(DbError::InvalidInput("Thumbnail URL must use https".to_owned()));
        }

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(Option<String>,)> = sqlx::query_as(
            "SELECT e.thumbnail_url
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?
               AND e.merged_into_id IS NULL",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((current_thumb,)) = existing else {
            return Ok(false);
        };

        let current_clean = current_thumb.as_deref().map(str::trim).filter(|s| !s.is_empty());
        if (!overwrite_existing && current_clean.is_some()) || current_clean == Some(clean_thumb) {
            return Ok(false);
        }

        let now = now_utc();
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query("UPDATE entries SET thumbnail_url = ?, updated_at = ?, hlc = ? WHERE id = ?")
            .bind(clean_thumb)
            .bind(now)
            .bind(&entry_hlc)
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
        SyncRepo::record_activity(
            tx.conn(),
            ActivityEntityType::Feed,
            feed_id,
            ActivityAction::Update,
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(Some(resolved_title.to_owned()))
    }

    async fn reclassify_feed_items_for_type_change_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        new_type: FeedType,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        match new_type {
            FeedType::Podcast => {
                Self::promote_feed_audio_items_to_podcast_in_tx(tx, feed_id, now).await
            }
            FeedType::Rss => Self::demote_feed_podcast_items_to_rss_in_tx(tx, feed_id, now).await,
            FeedType::Youtube | FeedType::Arxiv => Ok(()),
        }
    }

    async fn promote_feed_audio_items_to_podcast_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let rows: Vec<(String, EntryKind, ContentType, bool, bool)> = sqlx::query_as(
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
             JOIN entry_content ec ON ec.entry_id = e.id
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
            if existing_ct == target_ct && existing_kind == target_kind {
                continue;
            }
            if existing_ct != target_ct {
                sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                    .bind(target_ct)
                    .bind(&entry_id)
                    .execute(tx.conn())
                    .await?;
            }
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET kind = ?, updated_at = ?, hlc = ? WHERE id = ?")
                .bind(target_kind)
                .bind(now)
                .bind(&entry_hlc)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
        }
        Ok(())
    }

    async fn demote_feed_podcast_items_to_rss_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let rows: Vec<(String, EntryKind, ContentType, Option<String>)> = sqlx::query_as(
            "SELECT DISTINCT e.id, e.kind, ec.content_type, e.url
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             JOIN entry_content ec ON ec.entry_id = e.id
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
        self.update(id, None, None, Some(false), None, None).await
    }

    pub async fn unarchive(&self, id: &str) -> Result<bool> {
        self.update(id, None, None, Some(true), None, None).await
    }

    pub(crate) async fn delete_feed_preserving_history_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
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
                let _ =
                    ItemRepo::delete_inbox_item_preserving_history_in_tx(tx, &entry_id, false, now)
                        .await?;
            }
        }

        sqlx::query!("DELETE FROM feed_sources WHERE collection_id = ?", feed_id)
            .execute(tx.conn())
            .await?;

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
        SyncRepo::record_activity(
            tx.conn(),
            ActivityEntityType::Feed,
            id,
            ActivityAction::Delete,
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(true)
    }

    pub async fn get_active_for_cooperative_polling(&self) -> Result<Vec<Feed>> {
        let rows = sqlx::query_as::<_, RawFeedRow>(FEED_SELECT_ACTIVE_POLL_SQL)
            .fetch_all(self.pool)
            .await?;
        Ok(rows.into_iter().map(Feed::try_from).collect::<std::result::Result<Vec<_>, _>>()?)
    }

    /// Fast-path poll timestamp & health update for unchanged feeds (`304 Not Modified` or
    /// identical body hash) without touching `entries_fts`, `sync_clock.last_hlc`, or item rows
    /// (`feed_sources_sync_seq_au` still bumps `sync_seq` so poll metadata propagates to peers).
    pub async fn record_unchanged_poll(&self, feed_id: &str) -> Result<()> {
        self.record_unchanged_poll_by_peer(feed_id, SERVER_PEER_ID).await
    }

    pub async fn record_unchanged_poll_by_peer(&self, feed_id: &str, peer_id: &str) -> Result<()> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        sqlx::query(
            "UPDATE feed_sources
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0
             WHERE collection_id = ?",
        )
        .bind(now)
        .bind(peer_id)
        .bind(feed_id)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(())
    }

    pub async fn record_poll_batch(
        &self,
        feed_id: &str,
        batch: &PollBatch,
    ) -> Result<Vec<(String, PollItemCandidate)>> {
        self.record_poll_batch_by_peer(feed_id, batch, SERVER_PEER_ID).await
    }

    #[allow(clippy::too_many_lines)]
    pub async fn record_poll_batch_by_peer(
        &self,
        feed_id: &str,
        batch: &PollBatch,
        peer_id: &str,
    ) -> Result<Vec<(String, PollItemCandidate)>> {
        let now = now_utc();

        let new_title = batch.title.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let new_desc = batch.description.as_deref().filter(|s| !s.is_empty());
        let new_lang = batch.language.as_deref().filter(|s| !s.is_empty());

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let existing_meta: Option<ExistingFeedPollMeta> = sqlx::query_as(
            "SELECT fs.feed_url, fs.source_type, fs.feed_title, e.title AS entry_title, e.summary,
                    fs.language, fs.last_polled_at, fs.new_episodes_action,
                    fs.include_filter, fs.exclude_filter, fs.min_duration_secs
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;

        let feed_url = existing_meta.as_ref().map(|r| r.feed_url.clone());
        let parent_feed_type = existing_meta.as_ref().map(|r| r.source_type);
        let is_first_poll = existing_meta.as_ref().is_none_or(|m| m.last_polled_at.is_none());
        let new_episodes_action =
            existing_meta.as_ref().map_or(NewEpisodesAction::Inbox, |m| m.new_episodes_action);
        let podcast_filter_settings = existing_meta.as_ref().map(|m| PodcastFeedSettings {
            include_filter: m.include_filter.clone(),
            exclude_filter: m.exclude_filter.clone(),
            min_duration_secs: m.min_duration_secs,
            ..PodcastFeedSettings::default()
        });
        let should_update_feed_title = existing_meta.as_ref().is_some_and(|meta| {
            let Some(cand) = new_title else {
                return false;
            };
            !is_url_placeholder_feed_title(cand, &meta.feed_url)
                && is_placeholder_feed_title(meta.feed_title.as_deref(), &meta.feed_url)
                && meta.feed_title.as_deref() != Some(cand)
        });
        let entry_title_diverged_placeholder = existing_meta.as_ref().is_some_and(|meta| {
            !should_update_feed_title
                && meta
                    .feed_title
                    .as_deref()
                    .is_some_and(|t| !is_placeholder_feed_title(Some(t), &meta.feed_url))
                && is_placeholder_feed_title(Some(&meta.entry_title), &meta.feed_url)
        });
        let feed_config_changed = existing_meta.as_ref().is_some_and(|meta| {
            should_update_feed_title || (meta.language.is_none() && new_lang.is_some())
        });
        let entry_meta_changed = existing_meta.as_ref().is_some_and(|meta| {
            should_update_feed_title
                || entry_title_diverged_placeholder
                || (meta.summary.is_none() && new_desc.is_some())
        });
        let metadata_updated = feed_config_changed || entry_meta_changed;

        let feed_hlc_opt = if feed_config_changed { Some(tx.next_hlc().await?) } else { None };
        sqlx::query(
            "UPDATE feed_sources
             SET feed_title = CASE WHEN ? THEN ? ELSE feed_title END,
                 language = COALESCE(language, ?),
                 last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0,
                 hlc = COALESCE(?, hlc)
             WHERE collection_id = ?",
        )
        .bind(should_update_feed_title)
        .bind(new_title)
        .bind(new_lang)
        .bind(now)
        .bind(peer_id)
        .bind(feed_hlc_opt.as_deref())
        .bind(feed_id)
        .execute(tx.conn())
        .await?;

        // Only update the feed's `entries` row when title or summary actually filled in,
        // avoiding firing `entries_fts_au` (FTS5 delete+reinsert) on every routine poll.
        if entry_meta_changed {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET title = COALESCE((SELECT feed_title FROM feed_sources WHERE collection_id = ?), title),
                     summary = COALESCE(summary, ?),
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(feed_id)
            .bind(new_desc)
            .bind(now)
            .bind(&entry_hlc)
            .bind(feed_id)
            .execute(tx.conn())
            .await?;
        }

        if metadata_updated {
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::Feed,
                feed_id,
                ActivityAction::Update,
                now,
            )
            .await?;
        }

        let has_item_tombstones = if batch.items.is_empty() {
            false
        } else {
            sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' LIMIT 1",
            )
            .fetch_optional(tx.conn())
            .await?
            .is_some()
        };

        let mut inserted = Vec::new();
        for item in &batch.items {
            let item_url_str = item.url.as_str();
            let item_thumb = item.thumbnail_url.as_deref();
            let item_content_html = item.content_html.as_deref();
            if has_item_tombstones {
                let natural_key = item_natural_key(feed_url.as_deref(), item_url_str);
                let tombstoned: Option<i64> = sqlx::query_scalar!(
                    "SELECT 1 AS \"found!: i64\" FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ? LIMIT 1",
                    natural_key,
                )
                .fetch_optional(tx.conn())
                .await?;
                if tombstoned.is_some() {
                    continue;
                }
            }

            let det_id = deterministic_item_id(feed_url.as_deref(), item_url_str);
            let canon_url = canonicalize_sync_url(item_url_str);
            let url_match_key = roche_core::identity::canonicalize_url_match_key(item_url_str);
            let arxiv_id = extract_arxiv_id(item_url_str);
            let feed_guid_val =
                item.guid.as_deref().and_then(|g| feed_guid_identifier_value(feed_id, g));
            let clean_duration = item.duration.filter(|&d| d > 0);
            let enclosure_file_size =
                item.podcast_meta.as_ref().and_then(|m| m.enclosure_file_size).filter(|&s| s > 0);

            let matched_by_guid_id = if let Some(ref fg) = feed_guid_val {
                if let Some(raw_id) =
                    entries_core::find_entry_id_by_identifier_in_tx(tx.conn(), SCHEME_FEED_GUID, fg)
                        .await?
                {
                    CatalogRepo::follow_merged_id_in_tx(tx.conn(), &raw_id).await?
                } else {
                    None
                }
            } else {
                None
            };
            let existing_id = match matched_by_guid_id {
                Some(id) => Some(id),
                None => {
                    resolve_dedup_entry_id(tx.conn(), &det_id, &canon_url, arxiv_id.as_deref())
                        .await?
                }
            };

            if let Some(existing_id) = existing_id {
                let snapshot: Option<ExistingPollItemSnapshot> = sqlx::query_as(
                    "SELECT es.inbox_state AS inbox_state,
                            EXISTS (
                                SELECT 1 FROM consumption_log cl
                                WHERE cl.entry_id = e.id AND cl.status = 'consumed'
                            ) AS is_consumed,
                            EXISTS (
                                SELECT 1 FROM collection_entries ce
                                WHERE ce.collection_id = ? AND ce.entry_id = e.id
                            ) AS already_linked,
                            (e.thumbnail_url IS NOT NULL) AS has_thumb,
                            (e.creators_json != '[]') AS has_creators,
                            e.kind AS kind,
                            ec.content_type AS content_type,
                            length(CAST(trim(ec.content_html, ' ' || char(9, 10, 11, 12, 13, 133, 160, 5760, 8192, 8193, 8194, 8195, 8196, 8197, 8198, 8199, 8200, 8201, 8202, 8232, 8233, 8239, 8287, 12288)) AS BLOB)) AS content_trimmed_bytes
                     FROM entries e
                     LEFT JOIN entry_state es ON es.entry_id = e.id
                     LEFT JOIN entry_content ec ON ec.entry_id = e.id
                     WHERE e.id = ?",
                )
                .bind(feed_id)
                .bind(&existing_id)
                .fetch_optional(tx.conn())
                .await?;

                let already_linked = snapshot.as_ref().is_some_and(|s| s.already_linked);
                if !already_linked {
                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                         VALUES (?, ?, ?, ?)",
                    )
                    .bind(feed_id)
                    .bind(&existing_id)
                    .bind(now)
                    .bind(&ce_hlc)
                    .execute(tx.conn())
                    .await?;
                }

                let existing_state = snapshot.as_ref().and_then(|s| s.inbox_state);
                let is_consumed = snapshot.as_ref().is_some_and(|s| s.is_consumed);
                if existing_state.is_none() {
                    let clean_summary =
                        Some(item.summary.as_str()).filter(|s| !s.trim().is_empty());
                    let item_release_year = item.published_at.map(|dt| dt.year());
                    let entry_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "UPDATE entries
                         SET url = COALESCE(url, ?),
                             url_match_key = CASE WHEN url IS NULL THEN ? ELSE url_match_key END,
                             published_at = COALESCE(published_at, ?),
                             release_year = COALESCE(release_year, ?),
                             summary = COALESCE(summary, ?),
                             thumbnail_url = COALESCE(thumbnail_url, ?),
                             updated_at = ?,
                             hlc = CASE
                                 WHEN url IS NULL
                                   OR (published_at IS NULL AND ? IS NOT NULL)
                                   OR (release_year IS NULL AND ? IS NOT NULL)
                                   OR (summary IS NULL AND ? IS NOT NULL)
                                   OR (thumbnail_url IS NULL AND ? IS NOT NULL)
                                 THEN ?
                                 ELSE hlc
                             END
                         WHERE id = ?
                           AND json_extract(metadata_json, '$.edited_hlc') IS NULL",
                    )
                    .bind(item_url_str)
                    .bind(url_match_key.as_deref())
                    .bind(item.published_at)
                    .bind(item_release_year)
                    .bind(clean_summary)
                    .bind(item_thumb)
                    .bind(now)
                    .bind(item.published_at)
                    .bind(item_release_year)
                    .bind(clean_summary)
                    .bind(item_thumb)
                    .bind(&entry_hlc)
                    .bind(&existing_id)
                    .execute(tx.conn())
                    .await?;

                    sqlx::query!(
                        "INSERT INTO entry_content (entry_id, content_html, content_type)
                         VALUES (?, ?, ?)
                         ON CONFLICT(entry_id) DO UPDATE SET
                             content_html = COALESCE(entry_content.content_html, excluded.content_html),
                             content_type = excluded.content_type",
                        existing_id,
                        item_content_html,
                        item.content_type as _,
                    )
                    .execute(tx.conn())
                    .await?;

                    let initial_inbox = if is_consumed
                        || Self::is_dismissed_on_any_board_in_tx(
                            tx.conn(),
                            url_match_key.as_deref(),
                        )
                        .await?
                    {
                        InboxState::Dismissed
                    } else {
                        InboxState::Unread
                    };
                    entries_core::ensure_entry_state_in_tx(
                        &mut tx,
                        &existing_id,
                        initial_inbox,
                        now,
                    )
                    .await?;

                    entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                        tx.conn(),
                        &existing_id,
                        &canon_url,
                        arxiv_id.as_deref(),
                    )
                    .await?;
                    if let Some(ref fg) = feed_guid_val {
                        entries_core::upsert_entry_identifier_in_tx(
                            tx.conn(),
                            &existing_id,
                            SCHEME_FEED_GUID,
                            fg,
                        )
                        .await?;
                    }

                    let audio_size =
                        item.audio_url.is_some().then_some(enclosure_file_size).flatten();
                    let video_size = (item.audio_url.is_none() && item.video_url.is_some())
                        .then_some(enclosure_file_size)
                        .flatten();
                    MediaRepo::upsert_audio_enclosure_with_size_in_tx(
                        tx.conn(),
                        &existing_id,
                        item.audio_url.as_deref(),
                        audio_size,
                        clean_duration,
                        now,
                    )
                    .await?;
                    if item.video_url.is_some() {
                        MediaRepo::upsert_video_enclosure_in_tx(
                            tx.conn(),
                            &existing_id,
                            item.video_url.as_deref(),
                            video_size,
                            clean_duration,
                            now,
                        )
                        .await?;
                    }

                    Self::backfill_existing_poll_item_in_tx(
                        &mut tx,
                        &existing_id,
                        parent_feed_type,
                        item,
                        feed_guid_val.as_deref(),
                        clean_duration,
                        enclosure_file_size,
                        now,
                        None,
                    )
                    .await?;

                    SyncRepo::record_activity(
                        tx.conn(),
                        ActivityEntityType::Item,
                        &existing_id,
                        ActivityAction::Create,
                        now,
                    )
                    .await?;
                    if initial_inbox != InboxState::Dismissed {
                        inserted.push((existing_id, item.clone()));
                    }
                } else if existing_state == Some(InboxState::None) {
                    // Existing non-inbox entry (e.g., previously promoted/finished from a Board
                    // or manually saved) now arrived in a subscribed feed: link it into Feed Inbox
                    // while preserving finished/dismissed status and progress.
                    let next_inbox = if is_consumed
                        || Self::is_dismissed_on_any_board_in_tx(
                            tx.conn(),
                            url_match_key.as_deref(),
                        )
                        .await?
                    {
                        InboxState::Dismissed
                    } else {
                        InboxState::Unread
                    };
                    let state_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "UPDATE entry_state
                         SET inbox_state = ?,
                             read_at = CASE WHEN ? = 'unread' THEN NULL ELSE read_at END,
                             updated_at = ?,
                             hlc = ?
                         WHERE entry_id = ? AND inbox_state = 'none'",
                    )
                    .bind(next_inbox)
                    .bind(next_inbox)
                    .bind(now)
                    .bind(&state_hlc)
                    .bind(&existing_id)
                    .execute(tx.conn())
                    .await?;
                    entries_core::touch_entry_sync_seq_in_tx(tx.conn(), &existing_id, now).await?;
                    entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                        tx.conn(),
                        &existing_id,
                        &canon_url,
                        arxiv_id.as_deref(),
                    )
                    .await?;
                    if let Some(ref fg) = feed_guid_val {
                        entries_core::upsert_entry_identifier_in_tx(
                            tx.conn(),
                            &existing_id,
                            SCHEME_FEED_GUID,
                            fg,
                        )
                        .await?;
                    }
                    Self::backfill_existing_poll_item_in_tx(
                        &mut tx,
                        &existing_id,
                        parent_feed_type,
                        item,
                        feed_guid_val.as_deref(),
                        clean_duration,
                        enclosure_file_size,
                        now,
                        snapshot.as_ref(),
                    )
                    .await?;
                    SyncRepo::record_activity(
                        tx.conn(),
                        ActivityEntityType::Item,
                        &existing_id,
                        ActivityAction::Update,
                        now,
                    )
                    .await?;
                } else {
                    Self::backfill_existing_poll_item_in_tx(
                        &mut tx,
                        &existing_id,
                        parent_feed_type,
                        item,
                        feed_guid_val.as_deref(),
                        clean_duration,
                        enclosure_file_size,
                        now,
                        snapshot.as_ref(),
                    )
                    .await?;
                }
            } else {
                if parent_feed_type == Some(FeedType::Podcast)
                    && let Some(ref filter_settings) = podcast_filter_settings
                    && !roche_core::feeds::matches_podcast_episode_filter(
                        filter_settings,
                        &item.title,
                        clean_duration,
                    )
                {
                    continue;
                }
                let has_podcast_audio =
                    parent_feed_type == Some(FeedType::Podcast) && item.audio_url.is_some();
                let has_podcast_video = parent_feed_type == Some(FeedType::Podcast)
                    && item.audio_url.is_none()
                    && item.video_url.is_some();
                let resolved_ct = if has_podcast_audio {
                    ContentType::Audio
                } else if has_podcast_video {
                    ContentType::Video
                } else {
                    item.content_type
                };
                let entry_kind = if has_podcast_video {
                    EntryKind::PodcastEpisode
                } else {
                    EntryKind::for_feed_item(parent_feed_type, resolved_ct)
                };
                let creators_json = crate::db::serialize_creators_json(&item.creators)
                    .unwrap_or_else(|| "[]".to_owned());
                let initial_meta_json = Self::build_initial_poll_metadata_json(item);

                let inserted_entry = entries_core::insert_entry_row_or_ignore_in_tx(
                    &mut tx,
                    &EntryInsertParams {
                        creators_json: &creators_json,
                        url: Some(item_url_str),
                        published_at: item.published_at,
                        release_year: item.published_at.map(|dt| dt.year()),
                        summary: Some(item.summary.as_str()),
                        thumbnail_url: item_thumb,
                        metadata_json: &initial_meta_json,
                        ..EntryInsertParams::minimal(&det_id, entry_kind, &item.title, now, now)
                    },
                )
                .await?;

                if inserted_entry {
                    entries_core::insert_entry_content_in_tx(
                        tx.conn(),
                        &det_id,
                        item_content_html,
                        resolved_ct,
                    )
                    .await?;

                    let initial_inbox = if Self::is_dismissed_on_any_board_in_tx(
                        tx.conn(),
                        url_match_key.as_deref(),
                    )
                    .await?
                    {
                        InboxState::Dismissed
                    } else {
                        InboxState::Unread
                    };
                    entries_core::ensure_entry_state_in_tx(&mut tx, &det_id, initial_inbox, now)
                        .await?;

                    entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                        tx.conn(),
                        &det_id,
                        &canon_url,
                        arxiv_id.as_deref(),
                    )
                    .await?;
                    if let Some(ref fg) = feed_guid_val {
                        entries_core::upsert_entry_identifier_in_tx(
                            tx.conn(),
                            &det_id,
                            SCHEME_FEED_GUID,
                            fg,
                        )
                        .await?;
                    }

                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                         VALUES (?, ?, ?, ?)",
                    )
                    .bind(feed_id)
                    .bind(&det_id)
                    .bind(now)
                    .bind(&ce_hlc)
                    .execute(tx.conn())
                    .await?;

                    let audio_size =
                        item.audio_url.is_some().then_some(enclosure_file_size).flatten();
                    let video_size = (item.audio_url.is_none() && item.video_url.is_some())
                        .then_some(enclosure_file_size)
                        .flatten();
                    MediaRepo::upsert_audio_enclosure_with_size_in_tx(
                        tx.conn(),
                        &det_id,
                        item.audio_url.as_deref(),
                        audio_size,
                        clean_duration,
                        now,
                    )
                    .await?;
                    if item.video_url.is_some() {
                        MediaRepo::upsert_video_enclosure_in_tx(
                            tx.conn(),
                            &det_id,
                            item.video_url.as_deref(),
                            video_size,
                            clean_duration,
                            now,
                        )
                        .await?;
                    }

                    SyncRepo::record_activity(
                        tx.conn(),
                        ActivityEntityType::Item,
                        &det_id,
                        ActivityAction::Create,
                        now,
                    )
                    .await?;
                    if initial_inbox != InboxState::Dismissed {
                        inserted.push((det_id, item.clone()));
                    }
                }
            }
        }

        if !is_first_poll
            && parent_feed_type == Some(FeedType::Podcast)
            && new_episodes_action != NewEpisodesAction::Inbox
            && !inserted.is_empty()
        {
            let mut playable: Vec<(&str, Option<DateTime<Utc>>)> = inserted
                .iter()
                .filter(|(_, cand)| {
                    cand.audio_url.as_deref().is_some_and(|u| !u.trim().is_empty())
                        || cand.video_url.as_deref().is_some_and(|u| !u.trim().is_empty())
                })
                .map(|(id, cand)| (id.as_str(), cand.published_at))
                .collect();
            playable.sort_by(|(id_a, pub_a), (id_b, pub_b)| {
                pub_a.unwrap_or(now).cmp(&pub_b.unwrap_or(now)).then_with(|| id_a.cmp(id_b))
            });
            if playable.len() > crate::db::MAX_AUTO_QUEUE_PER_POLL {
                let drop_count = playable.len() - crate::db::MAX_AUTO_QUEUE_PER_POLL;
                playable.drain(..drop_count);
            }
            let queue_ids: Vec<String> =
                playable.into_iter().map(|(id, _)| id.to_owned()).collect();
            let _ = crate::db::enqueue_audio_entries_in_tx(
                &mut tx,
                &queue_ids,
                new_episodes_action,
                now,
            )
            .await?;
        }

        tx.commit().await?;
        Ok(inserted)
    }

    /// Persists a page of backfilled `YouTube` videos for `feed_id`.
    ///
    /// Existing entries keep their `inbox_state`, `read_at`, and exact `published_at` untouched
    /// while ensuring collection membership (`collection_entries`) and backfilling missing video
    /// duration in `entry_media`.
    #[allow(clippy::too_many_lines)]
    pub async fn record_youtube_backfill_batch(
        &self,
        feed_id: &str,
        items: &[BackfillVideoCandidate],
        archive_only: bool,
    ) -> Result<BackfillBatchCounts> {
        if items.is_empty() {
            return Ok(BackfillBatchCounts::default());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let feed_url: Option<String> =
            sqlx::query_scalar("SELECT feed_url FROM feed_sources WHERE collection_id = ?")
                .bind(feed_id)
                .fetch_optional(tx.conn())
                .await?;
        let Some(feed_url) = feed_url else {
            return Err(DbError::NotFound("Feed not found".to_owned()));
        };

        let has_item_tombstones = sqlx::query_scalar::<_, i64>(
            "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' LIMIT 1",
        )
        .fetch_optional(tx.conn())
        .await?
        .is_some();

        let mut counts = BackfillBatchCounts::default();

        for item in items {
            let item_url_str = item.watch_url.as_str();
            if has_item_tombstones {
                let natural_key = item_natural_key(Some(&feed_url), item_url_str);
                let tombstoned: Option<i64> = sqlx::query_scalar(
                    "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ? LIMIT 1",
                )
                .bind(&natural_key)
                .fetch_optional(tx.conn())
                .await?;
                if tombstoned.is_some() {
                    counts.existing += 1;
                    continue;
                }
            }

            let det_id = deterministic_item_id(Some(&feed_url), item_url_str);
            let canon_url = canonicalize_sync_url(item_url_str);
            let url_match_key = roche_core::identity::canonicalize_url_match_key(item_url_str);
            let clean_duration = item.duration_secs.filter(|&d| d > 0);

            if let Some(existing_id) =
                resolve_dedup_entry_id(tx.conn(), &det_id, &canon_url, None).await?
            {
                let already_linked: Option<i64> = sqlx::query_scalar(
                    "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
                )
                .bind(feed_id)
                .bind(&existing_id)
                .fetch_optional(tx.conn())
                .await?;
                let newly_linked = already_linked.is_none();
                if newly_linked {
                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                         VALUES (?, ?, ?, ?)",
                    )
                    .bind(feed_id)
                    .bind(&existing_id)
                    .bind(now)
                    .bind(&ce_hlc)
                    .execute(tx.conn())
                    .await?;
                }

                if let Some(dur) = clean_duration {
                    let has_duration: Option<i64> = sqlx::query_scalar(
                        "SELECT 1 FROM entry_media WHERE entry_id = ? AND duration IS NOT NULL LIMIT 1",
                    )
                    .bind(&existing_id)
                    .fetch_optional(tx.conn())
                    .await?;
                    if has_duration.is_none() {
                        MediaRepo::upsert_video_metadata_in_tx(
                            tx.conn(),
                            &existing_id,
                            Some(item_url_str),
                            dur,
                            now,
                        )
                        .await?;
                        entries_core::touch_entry_sync_seq_in_tx(tx.conn(), &existing_id, now)
                            .await?;
                    }
                }

                if newly_linked {
                    counts.linked += 1;
                } else {
                    counts.existing += 1;
                }
            } else {
                let creators: Vec<String> = item
                    .author
                    .iter()
                    .map(|s| s.trim().to_owned())
                    .filter(|s| !s.is_empty())
                    .collect();
                let creators_json = crate::db::serialize_creators_json(&creators)
                    .unwrap_or_else(|| "[]".to_owned());
                let title =
                    if item.title.trim().is_empty() { item_url_str } else { item.title.trim() };

                let inserted_entry = entries_core::insert_entry_row_or_ignore_in_tx(
                    &mut tx,
                    &EntryInsertParams {
                        creators_json: &creators_json,
                        url: Some(item_url_str),
                        published_at: item.published_at,
                        release_year: item.published_at.map(|dt| dt.year()),
                        summary: Some(""),
                        thumbnail_url: item.thumbnail_url.as_deref(),
                        ..EntryInsertParams::minimal(&det_id, EntryKind::Video, title, now, now)
                    },
                )
                .await?;

                if inserted_entry {
                    entries_core::insert_entry_content_in_tx(
                        tx.conn(),
                        &det_id,
                        None,
                        ContentType::Video,
                    )
                    .await?;

                    let initial_inbox = if archive_only
                        || Self::is_dismissed_on_any_board_in_tx(
                            tx.conn(),
                            url_match_key.as_deref(),
                        )
                        .await?
                    {
                        InboxState::Dismissed
                    } else {
                        InboxState::Unread
                    };
                    entries_core::ensure_entry_state_in_tx(&mut tx, &det_id, initial_inbox, now)
                        .await?;

                    entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                        tx.conn(),
                        &det_id,
                        &canon_url,
                        None,
                    )
                    .await?;

                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                         VALUES (?, ?, ?, ?)",
                    )
                    .bind(feed_id)
                    .bind(&det_id)
                    .bind(now)
                    .bind(&ce_hlc)
                    .execute(tx.conn())
                    .await?;

                    if let Some(dur) = clean_duration {
                        MediaRepo::upsert_video_metadata_in_tx(
                            tx.conn(),
                            &det_id,
                            Some(item_url_str),
                            dur,
                            now,
                        )
                        .await?;
                    }

                    SyncRepo::record_activity(
                        tx.conn(),
                        ActivityEntityType::Item,
                        &det_id,
                        ActivityAction::Create,
                        now,
                    )
                    .await?;

                    counts.inserted += 1;
                } else {
                    counts.existing += 1;
                }
            }
        }

        tx.commit().await?;
        Ok(counts)
    }

    async fn is_dismissed_on_any_board_in_tx(
        conn: &mut SqliteConnection,
        match_key: Option<&str>,
    ) -> std::result::Result<bool, sqlx::Error> {
        let Some(mk) = match_key.filter(|s| !s.is_empty()) else {
            return Ok(false);
        };
        let found: Option<i64> = sqlx::query_scalar(
            "SELECT 1
             FROM board_items bi
             JOIN board_item_states bis
               ON bis.board_id = bi.board_id AND bis.external_id = bi.external_id
             JOIN boards b ON b.id = bi.board_id
             WHERE b.is_active = 1
               AND bi.url_match_key = ?
               AND bis.dismissed_at IS NOT NULL
             LIMIT 1",
        )
        .bind(mk)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(found.is_some())
    }

    fn effective_podcast_meta(item: &PollItemCandidate) -> Option<PodcastEpisodeMeta> {
        let mut meta = item.podcast_meta.clone().unwrap_or_default();
        if meta.video_url.is_none() {
            meta.video_url.clone_from(&item.video_url);
        }
        (!meta.is_empty()).then_some(meta)
    }

    fn build_initial_poll_metadata_json(item: &PollItemCandidate) -> String {
        Self::effective_podcast_meta(item)
            .and_then(|meta| merge_podcast_metadata_json(None, &meta))
            .map_or_else(|| "{}".to_owned(), |v| v.to_string())
    }

    async fn maybe_update_entry_url_on_dai_rotation_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        old_enclosure_url: &str,
        new_enclosure_url: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let current_url: Option<String> =
            sqlx::query_scalar("SELECT url FROM entries WHERE id = ?")
                .bind(entry_id)
                .fetch_optional(&mut *conn)
                .await?
                .flatten();
        if let Some(ref cur) = current_url
            && canonicalize_sync_url(cur) == canonicalize_sync_url(old_enclosure_url)
        {
            let next_match_key =
                roche_core::identity::canonicalize_url_match_key(new_enclosure_url);
            sqlx::query("UPDATE entries SET url = ?, url_match_key = ? WHERE id = ?")
                .bind(new_enclosure_url)
                .bind(next_match_key.as_deref())
                .bind(entry_id)
                .execute(&mut *conn)
                .await?;
            let new_canon = canonicalize_sync_url(new_enclosure_url);
            entries_core::upsert_entry_identifier_in_tx(conn, entry_id, "url", &new_canon).await?;
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    async fn backfill_existing_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        parent_feed_type: Option<FeedType>,
        item: &PollItemCandidate,
        feed_guid_val: Option<&str>,
        clean_duration: Option<i64>,
        enclosure_file_size: Option<i64>,
        now: DateTime<Utc>,
        snapshot: Option<&ExistingPollItemSnapshot>,
    ) -> std::result::Result<(), sqlx::Error> {
        let podcast_meta = Self::effective_podcast_meta(item);
        if item.audio_url.is_none()
            && item.video_url.is_none()
            && clean_duration.is_none()
            && item.thumbnail_url.is_none()
            && item.creators.is_empty()
            && feed_guid_val.is_none()
            && podcast_meta.is_none()
            && item.content_html.as_deref().is_none_or(|h| h.trim().is_empty())
        {
            return Ok(());
        }

        let new_creators_json = crate::db::serialize_creators_json(&item.creators);
        let thumb_ref = item.thumbnail_url.as_deref();
        let is_podcast_feed = parent_feed_type == Some(FeedType::Podcast);
        let podcast_audio_ref = is_podcast_feed.then_some(item.audio_url.as_deref()).flatten();
        let podcast_video_ref = (is_podcast_feed && item.audio_url.is_none())
            .then_some(item.video_url.as_deref())
            .flatten();
        let promote_to_podcast = podcast_audio_ref.is_some() || podcast_video_ref.is_some();

        let mut changed = false;
        if let Some(fg) = feed_guid_val {
            changed |= entries_core::upsert_entry_identifier_changed_in_tx(
                tx.conn(),
                existing_id,
                SCHEME_FEED_GUID,
                fg,
            )
            .await?;
        }

        let needs_entry_meta_backfill = snapshot.is_none_or(|s| {
            (thumb_ref.is_some() && !s.has_thumb)
                || (new_creators_json.is_some() && !s.has_creators)
                || (promote_to_podcast && s.kind == EntryKind::Article)
        });
        let entry_hlc_bumped = if needs_entry_meta_backfill {
            entries_core::backfill_entry_metadata_in_tx(
                tx,
                existing_id,
                &EntryMetadataBackfill {
                    creators_json: new_creators_json,
                    thumbnail_url: thumb_ref,
                    promote_article_to_kind: promote_to_podcast
                        .then_some(EntryKind::PodcastEpisode),
                    respect_user_edits: true,
                    ..EntryMetadataBackfill::default()
                },
                now,
            )
            .await?
        } else {
            false
        };
        changed |= entry_hlc_bumped;

        if podcast_audio_ref.is_some()
            && snapshot.is_none_or(|s| s.content_type != Some(ContentType::Audio))
        {
            let ct_res = sqlx::query!(
                "UPDATE entry_content
                 SET content_type = 'audio'
                 WHERE entry_id = ? AND content_type != 'audio'",
                existing_id,
            )
            .execute(tx.conn())
            .await?;
            if ct_res.rows_affected() > 0 {
                changed = true;
            }
        } else if podcast_video_ref.is_some()
            && snapshot.is_none_or(|s| s.content_type != Some(ContentType::Video))
        {
            let ct_res = sqlx::query(
                "UPDATE entry_content
                 SET content_type = 'video'
                 WHERE entry_id = ? AND content_type != 'video'",
            )
            .bind(existing_id)
            .execute(tx.conn())
            .await?;
            if ct_res.rows_affected() > 0 {
                changed = true;
            }
        }

        let audio_size = item.audio_url.is_some().then_some(enclosure_file_size).flatten();
        let video_size = (item.audio_url.is_none() && item.video_url.is_some())
            .then_some(enclosure_file_size)
            .flatten();

        if item.audio_url.is_some() || clean_duration.is_some() {
            let enclosure_updated = Self::backfill_poll_audio_enclosure_in_tx(
                tx.conn(),
                existing_id,
                is_podcast_feed,
                item.audio_url.as_deref(),
                audio_size,
                clean_duration,
                now,
            )
            .await?;
            changed |= enclosure_updated;
        }

        let mut rotated_video_url: Option<&str> = None;
        if item.video_url.is_some() {
            let (video_updated, rotated) = Self::backfill_poll_video_enclosure_in_tx(
                tx.conn(),
                existing_id,
                is_podcast_feed,
                item.video_url.as_deref(),
                video_size,
                clean_duration,
                now,
            )
            .await?;
            if rotated {
                rotated_video_url = item.video_url.as_deref();
            }
            changed |= video_updated;
        }

        if podcast_meta.is_some() || rotated_video_url.is_some() {
            let current_meta_json: Option<String> =
                sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
                    .bind(existing_id)
                    .fetch_optional(tx.conn())
                    .await?;
            if let Some(cur_json) = current_meta_json {
                let empty_meta = PodcastEpisodeMeta::default();
                let meta_ref = podcast_meta.as_ref().unwrap_or(&empty_meta);
                if let Some(updated_json) =
                    backfill_podcast_metadata_json(&cur_json, meta_ref, rotated_video_url)
                {
                    sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
                        .bind(&updated_json)
                        .bind(existing_id)
                        .execute(tx.conn())
                        .await?;
                    changed = true;
                }
            }
        }

        if let Some(incoming_html) = item.content_html.as_deref().filter(|h| !h.trim().is_empty()) {
            let incoming_trimmed_len =
                i64::try_from(incoming_html.trim().len()).unwrap_or(i64::MAX);
            let skip_html_fetch = snapshot.is_some_and(|s| {
                s.content_trimmed_bytes.is_some_and(|b| b > 0 && incoming_trimmed_len <= b)
            });
            if !skip_html_fetch {
                let resolved_ct = if podcast_audio_ref.is_some() {
                    ContentType::Audio
                } else if podcast_video_ref.is_some() {
                    ContentType::Video
                } else {
                    item.content_type
                };
                let html_updated = Self::backfill_poll_html_content_in_tx(
                    tx.conn(),
                    existing_id,
                    incoming_html,
                    resolved_ct,
                )
                .await?;
                changed |= html_updated;
            }
        }

        if changed && !entry_hlc_bumped {
            entries_core::touch_entry_with_hlc_in_tx(tx, existing_id, now).await?;
        }

        if changed {
            SyncRepo::record_activity(
                tx.conn(),
                ActivityEntityType::Item,
                existing_id,
                ActivityAction::Update,
                now,
            )
            .await?;
        }
        Ok(())
    }

    async fn backfill_poll_html_content_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        incoming_html: &str,
        resolved_ct: ContentType,
    ) -> std::result::Result<bool, sqlx::Error> {
        let existing_html: Option<String> =
            sqlx::query_scalar("SELECT content_html FROM entry_content WHERE entry_id = ?")
                .bind(existing_id)
                .fetch_optional(&mut *conn)
                .await?
                .flatten();
        let merged_html =
            roche_core::crdt::pick_richer_text(existing_html.as_deref(), Some(incoming_html));
        if merged_html == existing_html.as_deref() {
            return Ok(false);
        }
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, ?)
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(existing_id)
        .bind(merged_html)
        .bind(resolved_ct)
        .execute(conn)
        .await?;
        Ok(true)
    }

    async fn backfill_poll_audio_enclosure_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        allow_dai_rotation: bool,
        audio_url: Option<&str>,
        file_size: Option<i64>,
        clean_duration: Option<i64>,
        now: DateTime<Utc>,
    ) -> std::result::Result<bool, sqlx::Error> {
        let before_enclosure: Option<(Option<String>, Option<i64>, Option<i64>)> = sqlx::query_as(
            "SELECT remote_url, file_size, duration FROM entry_media
             WHERE entry_id = ? AND local_path IS NULL AND media_type = 'audio'
             LIMIT 1",
        )
        .bind(existing_id)
        .fetch_optional(&mut *conn)
        .await?;

        if let Some((Some(old_url), _, _)) = &before_enclosure
            && allow_dai_rotation
            && let Some(new_url) = audio_url.map(str::trim).filter(|s| !s.is_empty())
            && canonicalize_sync_url(old_url) != canonicalize_sync_url(new_url)
        {
            MediaRepo::upsert_audio_enclosure_overwrite_with_size_in_tx(
                &mut *conn,
                existing_id,
                Some(new_url),
                file_size,
                clean_duration,
                now,
            )
            .await?;
            Self::maybe_update_entry_url_on_dai_rotation_in_tx(
                &mut *conn,
                existing_id,
                old_url,
                new_url,
            )
            .await?;
            return Ok(true);
        }

        let needs_enclosure_update = match before_enclosure {
            None => true,
            Some((cur_url, cur_size, cur_dur)) => {
                (cur_url.is_none() && audio_url.is_some())
                    || (cur_size.is_none() && file_size.is_some())
                    || (cur_dur.is_none() && clean_duration.is_some())
            }
        };
        if !needs_enclosure_update {
            return Ok(false);
        }
        MediaRepo::upsert_audio_enclosure_with_size_in_tx(
            &mut *conn,
            existing_id,
            audio_url,
            file_size,
            clean_duration,
            now,
        )
        .await?;
        Ok(true)
    }

    async fn backfill_poll_video_enclosure_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        allow_dai_rotation: bool,
        video_url: Option<&str>,
        file_size: Option<i64>,
        clean_duration: Option<i64>,
        now: DateTime<Utc>,
    ) -> std::result::Result<(bool, bool), sqlx::Error> {
        let before_enclosure: Option<(Option<String>, Option<i64>, Option<i64>)> = sqlx::query_as(
            "SELECT remote_url, file_size, duration FROM entry_media
             WHERE entry_id = ? AND local_path IS NULL AND media_type = 'video'
               AND id LIKE 'enclosure:%'
             LIMIT 1",
        )
        .bind(existing_id)
        .fetch_optional(&mut *conn)
        .await?;

        if let Some((Some(old_url), _, _)) = &before_enclosure
            && allow_dai_rotation
            && let Some(new_url) = video_url.map(str::trim).filter(|s| !s.is_empty())
            && canonicalize_sync_url(old_url) != canonicalize_sync_url(new_url)
        {
            MediaRepo::upsert_video_enclosure_overwrite_in_tx(
                &mut *conn,
                existing_id,
                Some(new_url),
                file_size,
                clean_duration,
                now,
            )
            .await?;
            Self::maybe_update_entry_url_on_dai_rotation_in_tx(
                &mut *conn,
                existing_id,
                old_url,
                new_url,
            )
            .await?;
            return Ok((true, true));
        }

        let needs_enclosure_update = match before_enclosure {
            None => true,
            Some((cur_url, cur_size, cur_dur)) => {
                (cur_url.is_none() && video_url.is_some())
                    || (cur_size.is_none() && file_size.is_some())
                    || (cur_dur.is_none() && clean_duration.is_some())
            }
        };
        if !needs_enclosure_update {
            return Ok((false, false));
        }
        MediaRepo::upsert_video_enclosure_in_tx(
            &mut *conn,
            existing_id,
            video_url,
            file_size,
            clean_duration,
            now,
        )
        .await?;
        Ok((true, false))
    }

    pub async fn mark_error(&self, id: &str, error: &str) -> Result<()> {
        self.mark_error_by_peer(id, error, SERVER_PEER_ID).await
    }

    pub async fn mark_error_by_peer(&self, id: &str, error: &str, peer_id: &str) -> Result<()> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        sqlx::query(
            "UPDATE feed_sources
             SET last_error = ?,
                 last_error_by = ?,
                 last_polled_at = ?,
                 consecutive_failures = MIN(consecutive_failures + 1, ?)
             WHERE collection_id = ?",
        )
        .bind(error)
        .bind(peer_id)
        .bind(now)
        .bind(MAX_CONSECUTIVE_FAILURES)
        .bind(id)
        .execute(tx.conn())
        .await?;
        sqlx::query!("UPDATE entries SET updated_at = ? WHERE id = ?", now as _, id)
            .execute(tx.conn())
            .await?;
        tx.commit().await?;
        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use url::Url;

    use crate::{
        db::{
            ActivityAction, ActivityEntityType, ContentType, Db, EntryKind, FeedType, NewItem,
            PollBatch, PollItemCandidate,
        },
        domain::OpmlOutline,
    };

    #[tokio::test]
    async fn test_polling_backoff_and_cascade_delete() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_repo = db.feeds();

        let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
        let feed = feed_repo.create(FeedType::Rss, &feed_url, Some("Example"), None).await.unwrap();
        assert_eq!(feed.consecutive_failures, 0);

        let active = feed_repo.get_active_for_cooperative_polling().await.unwrap();
        assert_eq!(active.len(), 1);
        assert_eq!(active[0].unread_count, 0);

        // `get_active_for_cooperative_polling` returns all active feeds so `should_peer_poll_feed`
        // is the single source of truth; `mark_error` increments `consecutive_failures` up to cap.
        feed_repo.mark_error(&feed.id, "timeout").await.unwrap();
        let after_err1 = feed_repo.get(&feed.id).await.unwrap().unwrap();
        assert_eq!(after_err1.consecutive_failures, 1);
        assert_eq!(after_err1.last_error.as_deref(), Some("timeout"));
        assert_eq!(after_err1.last_error_by.as_deref(), Some("server"));

        let active_after_err = feed_repo.get_active_for_cooperative_polling().await.unwrap();
        assert_eq!(active_after_err.len(), 1);
        assert_eq!(active_after_err[0].consecutive_failures, 1);

        // Increment past cap -> capped at MAX_CONSECUTIVE_FAILURES (20).
        for _ in 0..25 {
            feed_repo.mark_error(&feed.id, "still failing").await.unwrap();
        }
        let capped = feed_repo.get(&feed.id).await.unwrap().unwrap();
        assert_eq!(capped.consecutive_failures, crate::db::MAX_CONSECUTIVE_FAILURES);

        // Poll success resets consecutive_failures, last_error, last_error_by.
        feed_repo
            .record_poll_batch(
                &feed.id,
                &crate::db::PollBatch {
                    title: Some("Example".to_owned()),
                    description: None,
                    language: None,
                    items: Vec::new(),
                },
            )
            .await
            .unwrap();
        let recovered = feed_repo.get(&feed.id).await.unwrap().unwrap();
        assert_eq!(recovered.consecutive_failures, 0);
        assert!(recovered.last_error.is_none());
        assert!(recovered.last_error_by.is_none());

        let item_url = Url::parse("https://example.com/1").unwrap();
        let item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Cascaded Item",
                url: &item_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        assert!(feed_repo.delete(&feed.id).await.unwrap());
        assert!(db.items().get(&item.id).await.unwrap().is_none());
    }

    #[tokio::test]
    async fn test_archive_feed_stops_polling_and_preserves_items() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_repo = db.feeds();

        let feed_url = Url::parse("https://example.com/archive-feed.xml").unwrap();
        let feed = feed_repo
            .create(FeedType::Rss, &feed_url, Some("Archivable Feed"), None)
            .await
            .unwrap();

        let item_url = Url::parse("https://example.com/archive-item-1").unwrap();
        let item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Preserved Item",
                url: &item_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        // Accumulate failures before archiving so we can verify unarchive & re-subscribe reset them.
        feed_repo.mark_error(&feed.id, "500").await.unwrap();
        feed_repo.mark_error(&feed.id, "500").await.unwrap();
        assert_eq!(feed_repo.get(&feed.id).await.unwrap().unwrap().consecutive_failures, 2);

        assert!(feed_repo.archive(&feed.id).await.unwrap());
        let archived_feed = feed_repo.get(&feed.id).await.unwrap().unwrap();
        assert!(!archived_feed.is_active);
        assert_eq!(archived_feed.unread_count, 1);

        let active = feed_repo.get_active_for_cooperative_polling().await.unwrap();
        assert!(active.is_empty());

        let preserved = db.items().get(&item.id).await.unwrap().unwrap();
        assert_eq!(preserved.title, "Preserved Item");

        assert!(feed_repo.unarchive(&feed.id).await.unwrap());
        let unarchived_feed = feed_repo.get(&feed.id).await.unwrap().unwrap();
        assert!(unarchived_feed.is_active);
        assert_eq!(unarchived_feed.consecutive_failures, 0);
        assert!(unarchived_feed.last_error.is_none());
        assert!(unarchived_feed.last_error_by.is_none());
        let active_after = feed_repo.get_active_for_cooperative_polling().await.unwrap();
        assert_eq!(active_after.len(), 1);

        feed_repo.mark_error(&feed.id, "503").await.unwrap();
        feed_repo.mark_error(&feed.id, "503").await.unwrap();
        feed_repo.mark_error(&feed.id, "503").await.unwrap();
        assert!(feed_repo.archive(&feed.id).await.unwrap());
        let resubscribed = feed_repo
            .create(FeedType::Rss, &feed_url, Some("Resubscribed Title"), None)
            .await
            .unwrap();
        assert_eq!(resubscribed.id, feed.id);
        assert!(resubscribed.is_active);
        assert_eq!(resubscribed.title.as_deref(), Some("Resubscribed Title"));
        assert_eq!(resubscribed.unread_count, 1);
        assert_eq!(resubscribed.consecutive_failures, 0);
        assert!(resubscribed.last_error.is_none());
        assert!(resubscribed.last_error_by.is_none());
    }

    #[tokio::test]
    async fn test_import_outlines_unarchives_archived_feed_and_records_activity() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_repo = db.feeds();

        let renamed_url = Url::parse("https://example.com/custom-title.xml").unwrap();
        let renamed_feed = feed_repo
            .create(FeedType::Rss, &renamed_url, Some("My Custom Title"), None)
            .await
            .unwrap();

        let item_url = Url::parse("https://example.com/item-1").unwrap();
        db.items()
            .create(&NewItem {
                feed_id: Some(&renamed_feed.id),
                title: "Existing Item",
                url: &item_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        let untitled_url = Url::parse("https://example.com/untitled.xml").unwrap();
        let untitled_feed =
            feed_repo.create(FeedType::Rss, &untitled_url, None, None).await.unwrap();

        feed_repo.mark_error(&renamed_feed.id, "upstream 502").await.unwrap();
        feed_repo.mark_error(&renamed_feed.id, "upstream 502").await.unwrap();
        assert!(feed_repo.archive(&renamed_feed.id).await.unwrap());
        assert!(feed_repo.archive(&untitled_feed.id).await.unwrap());

        let before_activity_id = db.sync().latest_activity_id().await.unwrap();
        let canon_variant_url = Url::parse("HTTPS://EXAMPLE.COM:443/custom-title.xml").unwrap();

        let imported = feed_repo
            .import_outlines(
                vec![
                    OpmlOutline {
                        feed_type: FeedType::Rss,
                        xml_url: canon_variant_url,
                        title: Some("OPML Title".to_string()),
                    },
                    OpmlOutline {
                        feed_type: FeedType::Rss,
                        xml_url: untitled_url,
                        title: Some("Backfilled Title".to_string()),
                    },
                ],
                30,
            )
            .await
            .unwrap();

        assert_eq!(imported.len(), 2);
        assert_eq!(imported[0].id, renamed_feed.id);
        assert!(imported[0].is_active);
        assert_eq!(imported[0].title.as_deref(), Some("My Custom Title"));
        assert_eq!(imported[0].unread_count, 1);
        assert_eq!(imported[0].consecutive_failures, 0);
        assert!(imported[0].last_error.is_none());
        assert!(imported[0].last_error_by.is_none());

        assert_eq!(imported[1].id, untitled_feed.id);
        assert!(imported[1].is_active);
        assert_eq!(imported[1].title.as_deref(), Some("Backfilled Title"));

        let changes = db.sync().list_changes_since(before_activity_id, 10).await.unwrap();
        assert_eq!(changes.len(), 2);
        assert!(changes.iter().all(|c| {
            c.entity_type == ActivityEntityType::Feed && c.action == ActivityAction::Unarchive
        }));
    }

    #[tokio::test]
    async fn test_poll_batch_with_audio_enclosure_keeps_rss_feed_type() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://blog.example.com/feed").unwrap();
        let feed = db
            .feeds()
            .create(FeedType::Rss, &feed_url, Some("Newsletter Blog"), None)
            .await
            .unwrap();

        let batch = PollBatch {
            title: Some("Newsletter Blog".to_owned()),
            description: Some("Mostly text".to_owned()),
            language: Some("en".to_owned()),
            items: vec![
                PollItemCandidate {
                    title: "Written Essay".to_owned(),
                    url: Url::parse("https://blog.example.com/p/essay").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Text".to_owned(),
                    content_html: Some("<p>Text</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
                PollItemCandidate {
                    title: "Audio Discussion".to_owned(),
                    url: Url::parse("https://blog.example.com/p/audio").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Audio".to_owned(),
                    content_html: Some("<p>Audio</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some("https://cdn.example.com/discussion.mp3".to_owned()),
                    video_url: None,
                    duration: Some(900),
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
            ],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        assert_eq!(inserted.len(), 2);

        let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(updated_feed.feed_type, FeedType::Rss);
        let feed_entry = db.catalog().get_entry(&feed.id).await.unwrap().unwrap();
        assert_eq!(feed_entry.kind, EntryKind::Publication);

        let audio_item = db.items().get(&inserted[1].0).await.unwrap().unwrap();
        assert_eq!(audio_item.content_type, ContentType::Article);
        assert_eq!(audio_item.entry_kind, EntryKind::Article);
        assert_eq!(audio_item.audio_url.as_deref(), Some("https://cdn.example.com/discussion.mp3"));
        assert_eq!(audio_item.duration, Some(900));
    }

    #[tokio::test]
    async fn test_toggle_feed_type_rss_podcast_reclassifies_audio_items_only() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://hybrid.example.com/feed.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Rss, &feed_url, Some("Hybrid Feed"), None).await.unwrap();

        let batch = PollBatch {
            title: Some("Hybrid Feed".to_owned()),
            description: None,
            language: None,
            items: vec![
                PollItemCandidate {
                    title: "Plain Text".to_owned(),
                    url: Url::parse("https://hybrid.example.com/text").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Text".to_owned(),
                    content_html: Some("<p>Text</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
                PollItemCandidate {
                    title: "Narrated Essay".to_owned(),
                    url: Url::parse("https://hybrid.example.com/audio-post").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Narrated".to_owned(),
                    content_html: Some("<p>Narrated</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some("https://cdn.hybrid.example.com/post.mp3".to_owned()),
                    video_url: None,
                    duration: Some(1200),
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
                PollItemCandidate {
                    title: "Video With Audio Track".to_owned(),
                    url: Url::parse("https://youtube.com/watch?v=abc123def45").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Video".to_owned(),
                    content_html: Some("<p>Video</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some("https://cdn.hybrid.example.com/video-audio.mp3".to_owned()),
                    video_url: None,
                    duration: Some(600),
                    podcast_meta: None,
                    content_type: ContentType::Video,
                },
            ],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        let text_id = &inserted[0].0;
        let narrated_id = &inserted[1].0;
        let video_id = &inserted[2].0;

        // Toggle RSS -> Podcast
        assert!(
            db.feeds()
                .update(&feed.id, None, None, None, Some(FeedType::Podcast), None)
                .await
                .unwrap()
        );
        assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);
        assert_eq!(
            db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind,
            EntryKind::Podcast
        );

        let ep = db.items().get(narrated_id).await.unwrap().unwrap();
        assert_eq!(ep.entry_kind, EntryKind::PodcastEpisode);
        assert_eq!(ep.content_type, ContentType::Audio);
        assert_eq!(ep.audio_url.as_deref(), Some("https://cdn.hybrid.example.com/post.mp3"));
        assert_eq!(ep.duration, Some(1200));

        let text = db.items().get(text_id).await.unwrap().unwrap();
        assert_eq!(text.entry_kind, EntryKind::Article);
        assert_eq!(text.content_type, ContentType::Article);

        // Non-article (Video) item must NOT be corrupted to content_type=audio on RSS -> Podcast
        let video = db.items().get(video_id).await.unwrap().unwrap();
        assert_eq!(video.entry_kind, EntryKind::Video);
        assert_eq!(video.content_type, ContentType::Video);

        // Toggle Podcast -> RSS: preserves audio_url + duration while reverting to Article
        assert!(
            db.feeds().update(&feed.id, None, None, None, Some(FeedType::Rss), None).await.unwrap()
        );
        assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
        assert_eq!(
            db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind,
            EntryKind::Publication
        );

        let reverted = db.items().get(narrated_id).await.unwrap().unwrap();
        assert_eq!(reverted.entry_kind, EntryKind::Article);
        assert_eq!(reverted.content_type, ContentType::Article);
        assert_eq!(reverted.audio_url.as_deref(), Some("https://cdn.hybrid.example.com/post.mp3"));
        assert_eq!(reverted.duration, Some(1200));
    }

    #[tokio::test]
    async fn test_backfill_rss_audio_enclosure_bumps_entry_hlc() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://backfill.example.com/feed.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Rss, &feed_url, Some("Backfill Blog"), None).await.unwrap();
        let item_url = Url::parse("https://backfill.example.com/p/post-1").unwrap();

        let initial_batch = PollBatch {
            title: Some("Backfill Blog".to_owned()),
            description: None,
            language: None,
            items: vec![PollItemCandidate {
                title: "Essay".to_owned(),
                url: item_url.clone(),
                guid: None,
                creators: vec!["Author".to_owned()],
                published_at: None,
                summary: "Summary".to_owned(),
                content_html: Some("<p>Body</p>".to_owned()),
                thumbnail_url: Some("https://backfill.example.com/thumb.jpg".to_owned()),
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
            }],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
        let item_id = inserted[0].0.clone();
        let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&item_id)
            .fetch_one(db.pool())
            .await
            .unwrap();

        let backfill_batch = PollBatch {
            title: Some("Backfill Blog".to_owned()),
            description: None,
            language: None,
            items: vec![PollItemCandidate {
                title: "Essay".to_owned(),
                url: item_url,
                guid: None,
                creators: vec!["Author".to_owned()],
                published_at: None,
                summary: "Summary".to_owned(),
                content_html: Some("<p>Body</p>".to_owned()),
                thumbnail_url: Some("https://backfill.example.com/thumb.jpg".to_owned()),
                audio_url: Some("https://cdn.backfill.example.com/post-1.mp3".to_owned()),
                video_url: None,
                duration: Some(1500),
                podcast_meta: None,
                content_type: ContentType::Article,
            }],
        };
        let reinserted = db.feeds().record_poll_batch(&feed.id, &backfill_batch).await.unwrap();
        assert!(reinserted.is_empty());

        let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&item_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert!(
            hlc_after > hlc_before,
            "backfilling RSS audio enclosure must advance entries.hlc ({hlc_after} > {hlc_before})"
        );
        let item = db.items().get(&item_id).await.unwrap().unwrap();
        assert_eq!(item.entry_kind, EntryKind::Article);
        assert_eq!(item.content_type, ContentType::Article);
        assert_eq!(item.audio_url.as_deref(), Some("https://cdn.backfill.example.com/post-1.mp3"));
        assert_eq!(item.duration, Some(1500));
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_update_feed_url_preserves_id_dedups_items_migrates_tombstones_and_blocks_conflicts()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let old_url = Url::parse("https://oldblog.example.com/rss.xml").unwrap();
        let new_url = Url::parse("https://newblog.example.com/atom.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Rss, &old_url, Some("Systems Blog"), None).await.unwrap();

        let post1_url = Url::parse("https://blog.example.com/posts/1").unwrap();
        let post2_url = Url::parse("https://blog.example.com/posts/2").unwrap();
        let initial_batch = PollBatch {
            title: Some("Systems Blog".to_owned()),
            description: None,
            language: None,
            items: vec![
                PollItemCandidate {
                    title: "Post 1".to_owned(),
                    url: post1_url,
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Summary 1".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
                PollItemCandidate {
                    title: "Post 2".to_owned(),
                    url: post2_url,
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Summary 2".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
            ],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
        assert_eq!(inserted.len(), 2);
        let post1_id = inserted[0].0.clone();
        let post2_id = inserted[1].0.clone();

        // Hard-delete post 2 (creating a feed-scoped item tombstone) and record a poll error.
        assert!(db.items().delete(&post2_id).await.unwrap());
        db.feeds().mark_error(&feed.id, "404 Not Found").await.unwrap();
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().last_error.as_deref(),
            Some("404 Not Found")
        );

        // Update feed URL: preserves collection_id, clears poll state & error, updates identifier, migrates tombstone.
        assert!(db.feeds().update(&feed.id, None, None, None, None, Some(&new_url)).await.unwrap());
        let updated = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(updated.id, feed.id);
        assert_eq!(updated.url, new_url);
        assert!(updated.last_polled.is_none());
        assert!(updated.last_error.is_none());
        assert_eq!(updated.consecutive_failures, 0);

        let idents: Vec<String> = sqlx::query_scalar(
            "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_url'",
        )
        .bind(&feed.id)
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(idents, vec![super::feed_natural_key(new_url.as_str())]);

        // Re-polling the new URL with both old posts deduplicates post 1 and suppresses deleted post 2.
        let repoll = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
        assert!(repoll.is_empty());
        assert!(db.items().get(&post1_id).await.unwrap().is_some());
        assert!(db.items().get(&post2_id).await.unwrap().is_none());
        assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().unread_count, 1);

        // Re-subscribing to old_url creates a separate feed instead of colliding on det(old_url).
        let other_feed = db
            .feeds()
            .create(FeedType::Rss, &old_url, Some("Resubscribed Old"), None)
            .await
            .unwrap();
        assert_ne!(other_feed.id, feed.id);
        assert_eq!(other_feed.url, old_url);

        // Updating other_feed to new_url fails with DbError::Conflict.
        let conflict = db
            .feeds()
            .update(&other_feed.id, None, None, None, None, Some(&new_url))
            .await
            .unwrap_err();
        assert!(matches!(conflict, crate::db::DbError::Conflict(_)));

        // Case-sensitive paths remain distinct feeds, and deleting an unmoved feed emits both URL & ID tombstones.
        let case_upper = Url::parse("https://case.example.com/FeedA").unwrap();
        let case_lower = Url::parse("https://case.example.com/feeda").unwrap();
        let upper_feed =
            db.feeds().create(FeedType::Rss, &case_upper, Some("Upper"), None).await.unwrap();
        let lower_feed =
            db.feeds().create(FeedType::Rss, &case_lower, Some("Lower"), None).await.unwrap();
        assert_ne!(upper_feed.id, lower_feed.id);
        assert!(db.feeds().delete(&upper_feed.id).await.unwrap());
        let tomb_keys: Vec<String> = sqlx::query_scalar(
            "SELECT natural_key FROM sync_tombstones WHERE entity_type = 'feed'",
        )
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert!(tomb_keys.contains(&super::feed_natural_key(case_upper.as_str())));
        assert!(tomb_keys.contains(&upper_feed.id));
    }

    #[tokio::test]
    async fn test_poll_html_backfill_treats_unicode_whitespace_only_content_as_empty() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://nbsp.example.com/rss.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("NBSP"), None).await.unwrap();
        let post_url = Url::parse("https://nbsp.example.com/p/1").unwrap();

        // 5 NBSP codepoints = 10 UTF-8 bytes, but `str::trim().len() == 0`.
        let ws_batch = PollBatch {
            title: Some("NBSP".to_owned()),
            description: None,
            language: None,
            items: vec![PollItemCandidate {
                title: "Post".to_owned(),
                url: post_url.clone(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: String::new(),
                content_html: Some("\u{00A0}\u{00A0}\u{00A0}\u{00A0}\u{00A0}".to_owned()),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
            }],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &ws_batch).await.unwrap();
        let item_id = inserted[0].0.clone();

        // 9-byte incoming HTML is shorter in raw bytes (9 < 10) yet richer than blank Unicode whitespace.
        let richer_batch = PollBatch {
            title: Some("NBSP".to_owned()),
            description: None,
            language: None,
            items: vec![PollItemCandidate {
                title: "Post".to_owned(),
                url: post_url,
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: String::new(),
                content_html: Some("<p>hi</p>".to_owned()),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
            }],
        };
        let reinserted = db.feeds().record_poll_batch(&feed.id, &richer_batch).await.unwrap();
        assert!(reinserted.is_empty());
        let item = db.items().get(&item_id).await.unwrap().unwrap();
        assert_eq!(item.content_html.as_deref(), Some("<p>hi</p>"));
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_reverse_order_board_finish_and_dismiss_dedup_when_feed_polls_later() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(
            roche_core::boards::HackerNewsSection::Top,
        );
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();

        let finished_story_url = "https://blog.example.com/posts/finished-on-hn";
        let dismissed_story_url = "https://blog.example.com/posts/dismissed-on-hn";
        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![
                        crate::db::BoardPollCandidate {
                            external_id: "501".to_owned(),
                            rank: 1,
                            title: "Finished On HN".to_owned(),
                            url: finished_story_url.to_owned(),
                            discussion_url: Some(
                                "https://news.ycombinator.com/item?id=501".to_owned(),
                            ),
                            author: Some("alice".to_owned()),
                            domain: Some("blog.example.com".to_owned()),
                            published_at: None,
                            score: Some(100),
                            comment_count: Some(25),
                            summary: None,
                            self_text_html: None,
                            metadata_json: "{}".to_owned(),
                        },
                        crate::db::BoardPollCandidate {
                            external_id: "502".to_owned(),
                            rank: 2,
                            title: "Dismissed On HN".to_owned(),
                            url: dismissed_story_url.to_owned(),
                            discussion_url: Some(
                                "https://news.ycombinator.com/item?id=502".to_owned(),
                            ),
                            author: Some("bob".to_owned()),
                            domain: Some("blog.example.com".to_owned()),
                            published_at: None,
                            score: Some(80),
                            comment_count: Some(10),
                            summary: None,
                            self_text_html: None,
                            metadata_json: "{}".to_owned(),
                        },
                    ],
                },
            )
            .await
            .unwrap();

        // 1. User finishes story 501 directly on HN board (creates entry with inbox_state='none' + consumed log)
        //    and dismisses story 502 on HN board (creates board_item_states.dismissed_at, no entry yet).
        let item_501 = db.boards().get_item(&board.id, "501").await.unwrap().unwrap();
        let promoted = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_501,
                &crate::db::BoardPromoteContent::default(),
                &crate::db::BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        assert_eq!(promoted.item.inbox_state, crate::db::InboxState::None);
        assert!(promoted.item.is_finished);

        let _ = db.boards().dismiss_item(&board.id, "502").await.unwrap();

        // 2. Later, user's RSS feed polls both URLs with tracking/www variants.
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Rss, &feed_url, Some("My Blog"), None).await.unwrap();
        let batch = PollBatch {
            title: Some("My Blog".to_owned()),
            description: None,
            language: None,
            items: vec![
                PollItemCandidate {
                    title: "Finished On HN".to_owned(),
                    url: Url::parse(
                        "https://www.blog.example.com/posts/finished-on-hn/?utm_source=rss",
                    )
                    .unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Full RSS summary".to_owned(),
                    content_html: Some("<p>RSS body</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
                PollItemCandidate {
                    title: "Dismissed On HN".to_owned(),
                    url: Url::parse(
                        "https://blog.example.com/posts/dismissed-on-hn?utm_medium=feed",
                    )
                    .unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: "Dismissed summary".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                },
            ],
        };
        let inserted_items = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        assert!(
            inserted_items.is_empty(),
            "board-dismissed items must not be counted as newly unread or queued for enrichment"
        );

        // 3. Finished story was deduplicated into the exact promoted entry, linked to feed,
        //    transitioned to inbox_state='dismissed' with is_finished=true (NOT unread!).
        let finished_after = db.items().get(&promoted.entry_id).await.unwrap().unwrap();
        assert_eq!(finished_after.feed_id.as_deref(), Some(feed.id.as_str()));
        assert!(finished_after.is_finished);
        assert_eq!(finished_after.inbox_state, crate::db::InboxState::Dismissed);

        // No duplicate entries created for the finished story!
        let finished_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entries WHERE url_match_key = 'https://blog.example.com/posts/finished-on-hn'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(finished_count, 1);

        // 4. Story dismissed on HN before feed poll arrived already Dismissed (not unread)!
        assert_eq!(db.items().count_unread().await.unwrap(), 0);
        let feed_items = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(feed_items.len(), 2);
        let dismissed_item = feed_items.iter().find(|i| i.title == "Dismissed On HN").unwrap();
        assert_eq!(dismissed_item.inbox_state, crate::db::InboxState::Dismissed);
        assert!(!dismissed_item.is_finished);

        // 5. Existing inbox_state='none' entry with stale read_at transitions to unread with
        //    read_at cleared when polled in a subscribed feed!
        let manual_url = Url::parse("https://blog.example.com/posts/manual-saved").unwrap();
        let manual = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Manually Saved",
                url: &manual_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let stale_read_at = chrono::Utc::now();
        sqlx::query("UPDATE entry_state SET inbox_state = 'none', read_at = ? WHERE entry_id = ?")
            .bind(stale_read_at)
            .bind(&manual.id)
            .execute(db.pool())
            .await
            .unwrap();
        let manual_batch = PollBatch {
            title: Some("My Blog".to_owned()),
            description: None,
            language: None,
            items: vec![PollItemCandidate {
                title: "Manually Saved".to_owned(),
                url: Url::parse("https://www.blog.example.com/posts/manual-saved/?utm_source=rss")
                    .unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Summary".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
            }],
        };
        let _ = db.feeds().record_poll_batch(&feed.id, &manual_batch).await.unwrap();
        let manual_after = db.items().get(&manual.id).await.unwrap().unwrap();
        assert_eq!(manual_after.inbox_state, crate::db::InboxState::Unread);
        assert!(manual_after.read_at.is_none());
    }

    #[tokio::test]
    async fn test_feed_thumbnail_url_returned_and_cleared_on_url_change_and_playlist_clears_channel_metadata()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let first_channel_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCAAAAAAAAAAAAAAAAAAAAAA",
        )
        .unwrap();
        let second_channel_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCBBBBBBBBBBBBBBBBBBBBBB",
        )
        .unwrap();
        let playlist_url =
            Url::parse("https://www.youtube.com/feeds/videos.xml?playlist_id=PL1234567890abcdef")
                .unwrap();
        let avatar_a = "https://yt3.googleusercontent.com/ytc/avatar-a=s900";

        let created = db
            .feeds()
            .create_with_options(
                FeedType::Youtube,
                &first_channel_url,
                Some("Channel A"),
                None,
                30,
                false,
                false,
                Some(avatar_a),
                None,
            )
            .await
            .unwrap();
        assert_eq!(created.thumbnail_url.as_deref(), Some(avatar_a));

        let fetched = db.feeds().get(&created.id).await.unwrap().unwrap();
        assert_eq!(fetched.thumbnail_url.as_deref(), Some(avatar_a));

        let listed = db.feeds().list().await.unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].thumbnail_url.as_deref(), Some(avatar_a));

        let active = db.feeds().get_active_for_cooperative_polling().await.unwrap();
        assert_eq!(active.len(), 1);
        assert_eq!(active[0].thumbnail_url.as_deref(), Some(avatar_a));

        // Switching to another channel without a new avatar must clear stale `thumbnail_url`
        let updated = db
            .feeds()
            .update_with_options(
                &created.id,
                None,
                None,
                None,
                None,
                Some(&second_channel_url),
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert!(updated);
        let after_chan_b = db.feeds().get(&created.id).await.unwrap().unwrap();
        assert_eq!(after_chan_b.thumbnail_url, None);
        let detail_b = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
        assert_eq!(detail_b.entry.thumbnail_url, None);
        assert_eq!(
            detail_b.entry.url.as_deref(),
            Some("https://www.youtube.com/channel/UCBBBBBBBBBBBBBBBBBBBBBB")
        );
        assert_eq!(detail_b.entry.identifier("youtube"), Some("UCBBBBBBBBBBBBBBBBBBBBBB"));

        // Switching to a YouTube playlist URL must clear stale channel `url`, `url_match_key`,
        // `youtube` identifier, and `thumbnail_url`
        let updated_pl = db
            .feeds()
            .update_with_options(
                &created.id,
                None,
                None,
                None,
                None,
                Some(&playlist_url),
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert!(updated_pl);
        let detail_pl = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
        assert_eq!(detail_pl.entry.url, None);
        assert_eq!(detail_pl.entry.thumbnail_url, None);
        assert_eq!(detail_pl.entry.identifier("youtube"), None);
        let match_key: Option<String> =
            sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
                .bind(&created.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(match_key, None);
    }

    #[tokio::test]
    async fn test_set_thumbnail_url_bumps_hlc_and_sync_seq_and_respects_overwrite_flag() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let chan_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCSETTHUMBNAILTEST000001",
        )
        .unwrap();
        let feed = db
            .feeds()
            .create(FeedType::Youtube, &chan_url, Some("Avatar Channel"), None)
            .await
            .unwrap();
        assert_eq!(feed.thumbnail_url, None);

        let (hlc_0, seq_0): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();

        // 1. Reject empty and private/non-HTTP URLs without modifying DB
        assert!(matches!(
            db.feeds().set_thumbnail_url(&feed.id, "   ", false).await,
            Err(crate::db::DbError::InvalidInput(_))
        ));
        assert!(matches!(
            db.feeds().set_thumbnail_url(&feed.id, "http://127.0.0.1/avatar.jpg", false).await,
            Err(crate::db::DbError::InvalidInput(_))
        ));

        // 2. Setting missing thumbnail persists it and bumps both hlc and sync_seq
        let avatar_1 = "https://yt3.googleusercontent.com/ytc/avatar-1=s900";
        assert!(
            db.feeds()
                .set_thumbnail_url(&feed.id, &format!("  {avatar_1}  "), false)
                .await
                .unwrap()
        );
        let fetched_1 = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(fetched_1.thumbnail_url.as_deref(), Some(avatar_1));
        let (hlc_1, seq_1): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(hlc_1 > hlc_0, "expected hlc to advance ({hlc_1} > {hlc_0})");
        assert!(seq_1 > seq_0, "expected sync_seq to advance ({seq_1} > {seq_0})");

        // 3. No-op when overwrite_existing == false and thumbnail is already set (no hlc/sync_seq churn)
        let avatar_2 = "https://yt3.googleusercontent.com/ytc/avatar-2=s900";
        assert!(!db.feeds().set_thumbnail_url(&feed.id, avatar_2, false).await.unwrap());
        let (hlc_2, seq_2): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(hlc_2, hlc_1);
        assert_eq!(seq_2, seq_1);
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some(avatar_1)
        );

        // 4. No-op when overwrite_existing == true but URL is unchanged (no hlc/sync_seq churn)
        assert!(!db.feeds().set_thumbnail_url(&feed.id, avatar_1, true).await.unwrap());
        let (hlc_3, seq_3): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(hlc_3, hlc_1);
        assert_eq!(seq_3, seq_1);

        // 5. Overwrites when overwrite_existing == true and URL changed, bumping hlc and sync_seq
        assert!(db.feeds().set_thumbnail_url(&feed.id, avatar_2, true).await.unwrap());
        let (hlc_4, seq_4): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(hlc_4 > hlc_1, "expected hlc to advance on overwrite ({hlc_4} > {hlc_1})");
        assert!(seq_4 > seq_1, "expected sync_seq to advance on overwrite ({seq_4} > {seq_1})");
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some(avatar_2)
        );

        // 6. Unknown feed returns Ok(false)
        assert!(!db.feeds().set_thumbnail_url("missing-feed-id", avatar_2, true).await.unwrap());
    }

    #[tokio::test]
    async fn test_poll_batch_heals_url_placeholder_feed_titles_and_preserves_custom_titles() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let yt_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
        )
        .unwrap();
        let feed = db.feeds().create(FeedType::Youtube, &yt_url, None, None).await.unwrap();

        // Simulate legacy poisoned DB state where feed_sources.feed_title was set to the raw URL
        sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
            .bind(yt_url.as_str())
            .bind(&feed.id)
            .execute(db.pool())
            .await
            .unwrap();

        // 1. Poll batch with real channel title heals both feed_sources.feed_title and entries.title
        let batch = PollBatch {
            title: Some("3Blue1Brown".to_owned()),
            description: None,
            language: None,
            items: Vec::new(),
        };
        let _ = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        let healed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(healed.title.as_deref(), Some("3Blue1Brown"));
        let entry_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(entry_title, "3Blue1Brown");

        // 2. Subsequent poll with a different upstream title preserves the real/custom title
        let different_batch = PollBatch {
            title: Some("Renamed Upstream".to_owned()),
            description: None,
            language: None,
            items: Vec::new(),
        };
        let _ = db.feeds().record_poll_batch(&feed.id, &different_batch).await.unwrap();
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("3Blue1Brown")
        );

        // 3. Host-named feed (e.g. lobste.rs) produces zero HLC churn once populated
        let host_url = Url::parse("https://lobste.rs/rss").unwrap();
        let host_feed = db.feeds().create(FeedType::Rss, &host_url, None, None).await.unwrap();
        let host_batch = PollBatch {
            title: Some("lobste.rs".to_owned()),
            description: None,
            language: None,
            items: Vec::new(),
        };
        let _ = db.feeds().record_poll_batch(&host_feed.id, &host_batch).await.unwrap();
        let hlc_host_1: String =
            sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
                .bind(&host_feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        let _ = db.feeds().record_poll_batch(&host_feed.id, &host_batch).await.unwrap();
        let hlc_host_2: String =
            sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
                .bind(&host_feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(hlc_host_2, hlc_host_1);
    }

    #[tokio::test]
    async fn test_set_title_if_placeholder_and_opml_url_title_stripping() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let channel_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw",
        )
        .unwrap();
        let feed = db.feeds().create(FeedType::Youtube, &channel_url, None, None).await.unwrap();
        sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
            .bind("YouTube Channel")
            .bind(&feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        assert_eq!(
            db.feeds().set_title_if_placeholder(&feed.id, channel_url.as_str()).await.unwrap(),
            None
        );
        assert_eq!(
            db.feeds().set_title_if_placeholder(&feed.id, "Rick Astley").await.unwrap().as_deref(),
            Some("Rick Astley")
        );
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("Rick Astley")
        );
        let (hlc_before, seq_before): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(
            db.feeds().set_title_if_placeholder(&feed.id, "Other Name").await.unwrap(),
            None
        );
        let (hlc_after, seq_after): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(hlc_after, hlc_before);
        assert_eq!(seq_after, seq_before);

        // OPML import with URL-equal title keeps feed_title = NULL instead of locking the URL
        let opml_yt_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC9-y-6csu5WGm29I7JiwpnA",
        )
        .unwrap();
        let imported = db
            .feeds()
            .import_outlines(
                vec![OpmlOutline {
                    feed_type: FeedType::Youtube,
                    xml_url: opml_yt_url.clone(),
                    title: Some(opml_yt_url.to_string()),
                }],
                30,
            )
            .await
            .unwrap();
        assert_eq!(imported.len(), 1);
        assert_eq!(imported[0].title, None);
    }

    #[tokio::test]
    async fn test_update_url_change_and_placeholder_healing_edge_cases() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let old_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
        )
        .unwrap();
        let new_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw",
        )
        .unwrap();

        // 1. Changing URL on a feed whose feed_title was poisoned with the old URL clears
        // feed_title to NULL and resets entries.title to new_url so the next poll heals it
        let feed = db.feeds().create(FeedType::Youtube, &old_url, None, None).await.unwrap();
        sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
            .bind(old_url.as_str())
            .bind(&feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        assert!(db.feeds().update(&feed.id, None, None, None, None, Some(&new_url)).await.unwrap());
        let after_url_change = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(after_url_change.url, new_url);
        assert_eq!(after_url_change.title, None);
        let entry_title_after_change: String =
            sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
                .bind(&feed.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(entry_title_after_change, new_url.as_str());

        // 2. Updating a feed with a URL-placeholder title does not lock the URL into feed_title
        assert!(
            db.feeds()
                .update(&feed.id, Some(new_url.as_str()), None, None, None, None)
                .await
                .unwrap()
        );
        assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().title, None);

        // 3. set_title_if_placeholder preserves a real entries.title when feed_sources.feed_title is NULL
        let custom_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC9-y-6csu5WGm29I7JiwpnA",
        )
        .unwrap();
        let custom_feed =
            db.feeds().create(FeedType::Youtube, &custom_url, None, None).await.unwrap();
        sqlx::query("UPDATE entries SET title = 'My Custom Channel' WHERE id = ?")
            .bind(&custom_feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        let healed_custom =
            db.feeds().set_title_if_placeholder(&custom_feed.id, "Upstream Channel").await.unwrap();
        assert_eq!(healed_custom.as_deref(), Some("My Custom Channel"));
        assert_eq!(
            db.feeds().get(&custom_feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("My Custom Channel")
        );

        // 4. Reactivating an archived feed whose feed_title was poisoned with its URL heals it
        let archived_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC2C_jShtL725hvbm1arSV9w",
        )
        .unwrap();
        let archived =
            db.feeds().create(FeedType::Youtube, &archived_url, None, None).await.unwrap();
        sqlx::query(
            "UPDATE feed_sources SET feed_title = ?, is_active = 0 WHERE collection_id = ?",
        )
        .bind(archived_url.as_str())
        .bind(&archived.id)
        .execute(db.pool())
        .await
        .unwrap();
        let reactivated = db
            .feeds()
            .create(FeedType::Youtube, &archived_url, Some("CGP Grey"), None)
            .await
            .unwrap();
        assert_eq!(reactivated.id, archived.id);
        assert!(reactivated.is_active);
        assert_eq!(reactivated.title.as_deref(), Some("CGP Grey"));
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_podcast_feed_guid_dai_rotation_metadata_backfill_and_video_enclosure_preservation()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://dai.example.com/podcast.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Podcast, &feed_url, Some("DAI Show"), None).await.unwrap();

        // 1. Initial poll with 2 episodes: one with webpage permalink, one linkless (entry.url == enclosure URL)
        let perm_url = Url::parse("https://dai.example.com/episodes/42").unwrap();
        let old_perm_audio = "https://cdn.dai.example.com/v1/tokenA/ep42.mp3";
        let old_linkless_audio = "https://cdn.dai.example.com/v1/tokenA/ep43.mp3";
        let batch1 = PollBatch {
            title: Some("DAI Show".to_owned()),
            description: None,
            language: None,
            items: vec![
                PollItemCandidate {
                    title: "Episode 42".to_owned(),
                    url: perm_url.clone(),
                    guid: Some("Ep-GUID-42".to_owned()),
                    creators: vec!["Host".to_owned()],
                    published_at: None,
                    summary: "Summary 42".to_owned(),
                    content_html: Some("<p>Notes 42</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some(old_perm_audio.to_owned()),
                    video_url: None,
                    duration: Some(1800),
                    podcast_meta: None,
                    content_type: ContentType::Audio,
                },
                PollItemCandidate {
                    title: "Episode 43 Linkless".to_owned(),
                    url: Url::parse(old_linkless_audio).unwrap(),
                    guid: Some("Ep-GUID-43".to_owned()),
                    creators: vec!["Host".to_owned()],
                    published_at: None,
                    summary: "Summary 43".to_owned(),
                    content_html: Some("<p>Notes 43</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some(old_linkless_audio.to_owned()),
                    video_url: None,
                    duration: Some(900),
                    podcast_meta: None,
                    content_type: ContentType::Audio,
                },
            ],
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch1).await.unwrap();
        assert_eq!(inserted.len(), 2);
        let ep42_id = inserted[0].0.clone();
        let ep43_id = inserted[1].0.clone();

        // Record user playback progress + stamp edited_hlc on ep42 to verify preservation on DAI rotation
        db.items()
            .update(&ep42_id, None, None, Some(0.45), crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap();
        let read_ts = chrono::Utc::now();
        db.items()
            .update(
                &ep43_id,
                Some(roche_core::domain::ItemStatus::Archived),
                None,
                Some(1.0),
                crate::db::ReadAtPatch::MarkRead(read_ts),
            )
            .await
            .unwrap();
        sqlx::query(
            "UPDATE entries SET metadata_json = '{\"edited_hlc\":\"001700000000001-0001-peer\"}' WHERE id = ?",
        )
        .bind(&ep42_id)
        .execute(db.pool())
        .await
        .unwrap();

        let hlc_before_42: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&ep42_id)
            .fetch_one(db.pool())
            .await
            .unwrap();

        // 2. Subsequent poll rotates both enclosure URLs (DAI) + backfills chapters & transcript
        let new_perm_audio = "https://cdn.dai.example.com/v2/tokenB/ep42.mp3";
        let new_linkless_audio = "https://cdn.dai.example.com/v2/tokenB/ep43.mp3";
        let batch2 = PollBatch {
            title: Some("DAI Show".to_owned()),
            description: None,
            language: None,
            items: vec![
                PollItemCandidate {
                    title: "Episode 42".to_owned(),
                    url: perm_url.clone(),
                    guid: Some("Ep-GUID-42".to_owned()),
                    creators: vec!["Host".to_owned()],
                    published_at: None,
                    summary: "Summary 42".to_owned(),
                    content_html: Some("<p>Notes 42</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some(new_perm_audio.to_owned()),
                    video_url: None,
                    duration: Some(1800),
                    podcast_meta: Some(crate::feeds::PodcastEpisodeMeta {
                        chapters: vec![crate::feeds::PodcastChapter {
                            title: "Opening".to_owned(),
                            start_ms: 0,
                            link: None,
                            image_url: None,
                        }],
                        podcastindex_transcript_url: Some(
                            "https://cdn.dai.example.com/ep42.vtt".to_owned(),
                        ),
                        podcastindex_transcript_type: Some("text/vtt".to_owned()),
                        enclosure_mime_type: Some("audio/mpeg".to_owned()),
                        enclosure_file_size: Some(44_000_000),
                        ..Default::default()
                    }),
                    content_type: ContentType::Audio,
                },
                PollItemCandidate {
                    title: "Episode 43 Linkless".to_owned(),
                    url: Url::parse(new_linkless_audio).unwrap(),
                    guid: Some("Ep-GUID-43".to_owned()),
                    creators: vec!["Host".to_owned()],
                    published_at: None,
                    summary: "Summary 43".to_owned(),
                    content_html: Some("<p>Notes 43</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some(new_linkless_audio.to_owned()),
                    video_url: None,
                    duration: Some(900),
                    podcast_meta: None,
                    content_type: ContentType::Audio,
                },
            ],
        };
        let reinserted = db.feeds().record_poll_batch(&feed.id, &batch2).await.unwrap();
        assert!(reinserted.is_empty(), "DAI rotation must never duplicate episodes");
        assert_eq!(db.items().list(None, Some(&feed.id), None).await.unwrap().len(), 2);

        // Permalink episode: audio_url updated, entries.url kept as webpage permalink, progress & edited_hlc preserved
        let ep42 = db.items().get(&ep42_id).await.unwrap().unwrap();
        assert_eq!(ep42.audio_url.as_deref(), Some(new_perm_audio));
        assert_eq!(ep42.url, perm_url);
        assert!((ep42.read_progress - 0.45).abs() < 1e-6);
        let meta42 = db.items().get_metadata(&ep42_id).await.unwrap().unwrap();
        assert_eq!(meta42["edited_hlc"], "001700000000001-0001-peer");
        assert_eq!(meta42["chapters"][0]["title"], "Opening");
        assert_eq!(meta42["enclosure_file_size"], 44_000_000);
        let hlc_after_42: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&ep42_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert!(hlc_after_42 > hlc_before_42);

        // Linkless episode: BOTH audio_url and entries.url updated, read_at preserved
        let ep43 = db.items().get(&ep43_id).await.unwrap().unwrap();
        assert_eq!(ep43.audio_url.as_deref(), Some(new_linkless_audio));
        assert_eq!(ep43.url.as_str(), new_linkless_audio);
        assert!(ep43.read_at.is_some());

        // 3. Video podcast feed ingestion + startup maintenance must NOT revert video podcast feed to RSS
        let vid_feed_url = Url::parse("https://vidpod.example.com/rss.xml").unwrap();
        let vid_feed = db
            .feeds()
            .create(FeedType::Podcast, &vid_feed_url, Some("Video Pod"), None)
            .await
            .unwrap();
        let vid_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Video Pod</title>
            <item>
                <title>Video Ep 1</title>
                <guid>vid-ep-1</guid>
                <link>https://vidpod.example.com/ep/1</link>
                <enclosure url="https://cdn.vidpod.example.com/ep1.mp4" length="300000000" type="video/mp4"/>
                <itunes:duration>01:05:00</itunes:duration>
            </item>
        </channel>
        </rss>"#;
        let vid_batch =
            crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, vid_xml).unwrap();
        let vid_inserted = db.feeds().record_poll_batch(&vid_feed.id, &vid_batch).await.unwrap();
        assert_eq!(vid_inserted.len(), 1);
        let vid_ep_id = &vid_inserted[0].0;

        let vid_item = db.items().get(vid_ep_id).await.unwrap().unwrap();
        assert_eq!(vid_item.entry_kind, EntryKind::PodcastEpisode);
        assert_eq!(vid_item.content_type, ContentType::Video);
        assert_eq!(vid_item.video_url.as_deref(), Some("https://cdn.vidpod.example.com/ep1.mp4"));
        assert_eq!(vid_item.duration, Some(3900));

        // Running podcast misclassification repair must keep video podcast feed + episode intact!
        db.repair_implicit_podcast_misclassifications().await.unwrap();
        assert_eq!(
            db.feeds().get(&vid_feed.id).await.unwrap().unwrap().feed_type,
            FeedType::Podcast
        );
        let vid_item_after = db.items().get(vid_ep_id).await.unwrap().unwrap();
        assert_eq!(vid_item_after.entry_kind, EntryKind::PodcastEpisode);
        assert_eq!(vid_item_after.content_type, ContentType::Video);

        // 4. [B6] Podcast -> RSS demotes video podcast episode; RSS -> Podcast promotes it back
        assert!(
            db.feeds()
                .update(&vid_feed.id, None, None, None, Some(FeedType::Rss), None)
                .await
                .unwrap()
        );
        let demoted = db.items().get(vid_ep_id).await.unwrap().unwrap();
        assert_eq!(demoted.entry_kind, EntryKind::Article);
        assert_eq!(demoted.content_type, ContentType::Article);

        assert!(
            db.feeds()
                .update(&vid_feed.id, None, None, None, Some(FeedType::Podcast), None)
                .await
                .unwrap()
        );
        let repromoted = db.items().get(vid_ep_id).await.unwrap().unwrap();
        assert_eq!(repromoted.entry_kind, EntryKind::PodcastEpisode);
        assert_eq!(repromoted.content_type, ContentType::Video);

        // 5. [B6] Orphan-audio repair preserves PodcastEpisode & reclassifies to Video when direct video enclosure exists
        sqlx::query("UPDATE entry_content SET content_type = 'audio' WHERE entry_id = ?")
            .bind(vid_ep_id)
            .execute(db.pool())
            .await
            .unwrap();
        db.repair_implicit_podcast_misclassifications().await.unwrap();
        let repaired = db.items().get(vid_ep_id).await.unwrap().unwrap();
        assert_eq!(repaired.entry_kind, EntryKind::PodcastEpisode);
        assert_eq!(repaired.content_type, ContentType::Video);
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_podcast_poll_filters_new_episodes_action_first_poll_guard_and_cap() {
        use chrono::Duration;
        use roche_core::domain::{
            AudioQueuePlacement, NewEpisodesAction, PodcastFeedSettingsPatch,
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let peer_b = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://filterpod.example.com/rss.xml").unwrap();

        let initial_patch = PodcastFeedSettingsPatch {
            include_filter: Some(r#"systems, "deep dive""#.to_owned()),
            exclude_filter: Some("trailer".to_owned()),
            min_duration_secs: Some(Some(600)),
            new_episodes_action: Some(NewEpisodesAction::QueueTop),
            ..Default::default()
        };
        let feed = db
            .feeds()
            .create_with_options(
                FeedType::Podcast,
                &feed_url,
                Some("Filter Pod"),
                None,
                30,
                false,
                false,
                None,
                Some(&initial_patch),
            )
            .await
            .unwrap();
        assert!(feed.last_polled.is_none());

        let base_ts = chrono::Utc::now() - Duration::hours(48);
        let mk_ep =
            |guid: &str, title: &str, dur: Option<i64>, offset_hrs: i64| PollItemCandidate {
                title: title.to_owned(),
                url: Url::parse(&format!("https://filterpod.example.com/ep/{guid}")).unwrap(),
                guid: Some(guid.to_owned()),
                creators: vec!["Host".to_owned()],
                published_at: Some(base_ts + Duration::hours(offset_hrs)),
                summary: format!("Summary {guid}"),
                content_html: Some(format!("<p>{guid}</p>")),
                thumbnail_url: None,
                audio_url: Some(format!("https://cdn.filterpod.example.com/{guid}.mp3")),
                video_url: None,
                duration: dur,
                podcast_meta: None,
                content_type: ContentType::Audio,
            };

        // 1. First poll: enforces include/exclude/min_duration AND obeys first-poll guard (no auto-queue)
        let batch1 = PollBatch {
            title: Some("Filter Pod".to_owned()),
            description: None,
            language: None,
            items: vec![
                mk_ep("ep1", "Systems #1", Some(900), 1),
                mk_ep("ep2", "Systems Trailer", Some(900), 2),
                mk_ep("ep3", "Random Chat", Some(900), 3),
                mk_ep("ep4", "Deep Dive Quickie", Some(300), 4),
                mk_ep("ep5", "Deep Dive Unknown Duration", None, 5),
            ],
        };
        let inserted1 = db.feeds().record_poll_batch(&feed.id, &batch1).await.unwrap();
        let titles1: Vec<&str> = inserted1.iter().map(|(_, c)| c.title.as_str()).collect();
        assert_eq!(titles1, vec!["Systems #1", "Deep Dive Unknown Duration"]);
        let ep1_id = inserted1[0].0.clone();
        assert_eq!(
            db.audio_queue().list_audio_queue().await.unwrap().len(),
            0,
            "first poll must never auto-queue back catalog"
        );

        // 2. Tightening filters does NOT break or drop already-existing episodes & still allows backfill
        let tighten = PodcastFeedSettingsPatch {
            exclude_filter: Some("systems".to_owned()),
            ..Default::default()
        };
        db.feeds()
            .update_with_options(
                &feed.id,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                Some(&tighten),
            )
            .await
            .unwrap();
        let mut ep1_enriched = mk_ep("ep1", "Systems #1", Some(900), 1);
        ep1_enriched.thumbnail_url = Some("https://cdn.filterpod.example.com/ep1.jpg".to_owned());
        let batch_tight = PollBatch {
            title: Some("Filter Pod".to_owned()),
            description: None,
            language: None,
            items: vec![ep1_enriched, mk_ep("ep6", "Systems New Blocked", Some(900), 6)],
        };
        let inserted_tight = db.feeds().record_poll_batch(&feed.id, &batch_tight).await.unwrap();
        assert_eq!(
            inserted_tight.len(),
            0,
            "new episode matching tightened exclude must be skipped"
        );
        let ep1_after = db.items().get(&ep1_id).await.unwrap().unwrap();
        assert_eq!(
            ep1_after.thumbnail_url.as_deref(),
            Some("https://cdn.filterpod.example.com/ep1.jpg")
        );

        // 3. Subsequent poll with QueueTop: queues new playable episodes in chronological order
        //    ahead of existing queued items, skips filtered-out trailer, and syncs via UP_NEXT!
        let relax = PodcastFeedSettingsPatch {
            include_filter: Some(String::new()),
            exclude_filter: Some("trailer".to_owned()),
            min_duration_secs: Some(None),
            new_episodes_action: Some(NewEpisodesAction::QueueTop),
            ..Default::default()
        };
        db.feeds()
            .update_with_options(
                &feed.id,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                Some(&relax),
            )
            .await
            .unwrap();
        db.audio_queue().add_to_audio_queue(&ep1_id, AudioQueuePlacement::End, None).await.unwrap();

        // Feed XML lists Ep 102 (newer) BEFORE Ep 101 (older), plus a filtered Trailer
        let batch_top = PollBatch {
            title: Some("Filter Pod".to_owned()),
            description: None,
            language: None,
            items: vec![
                mk_ep("ep102", "Episode 102", Some(600), 12),
                mk_ep("ep101", "Episode 101", Some(600), 11),
                mk_ep("ep103", "Episode 103 Trailer", Some(600), 13),
            ],
        };
        let inserted_top = db.feeds().record_poll_batch(&feed.id, &batch_top).await.unwrap();
        assert_eq!(inserted_top.len(), 2);
        let ep102_id = inserted_top[0].0.clone();
        let ep101_id = inserted_top[1].0.clone();

        let queue_top: Vec<String> =
            db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
        assert_eq!(
            queue_top,
            vec![ep101_id.clone(), ep102_id.clone(), ep1_id.clone()],
            "QueueTop must place newly polled episodes chronologically ahead of existing queue"
        );

        // Verify peer sync propagates the auto-queued UP_NEXT_COLLECTION_ID order to peer_b
        let (delta, _) = db
            .sync()
            .merge_peer_state(&crate::db::PeerSyncRequest {
                peer_id: "peer-b".to_owned(),
                since_seq: 0,
                ..crate::db::PeerSyncRequest::default()
            })
            .await
            .unwrap();
        peer_b
            .sync()
            .merge_peer_state(&crate::db::PeerSyncRequest {
                peer_id: "server".to_owned(),
                since_seq: 0,
                entries: delta.entries,
                collection_entries: delta.collection_entries,
                tombstones: delta.tombstones,
                ..crate::db::PeerSyncRequest::default()
            })
            .await
            .unwrap();
        let peer_b_q: Vec<String> = peer_b
            .audio_queue()
            .list_audio_queue()
            .await
            .unwrap()
            .into_iter()
            .map(|i| i.id)
            .collect();
        assert_eq!(peer_b_q, vec![ep101_id.clone(), ep102_id.clone(), ep1_id.clone()]);

        // 4. QueueBottom + MAX_AUTO_QUEUE_PER_POLL (25) cap: appends only the newest 25 in chrono order
        let bottom_patch = PodcastFeedSettingsPatch {
            new_episodes_action: Some(NewEpisodesAction::QueueBottom),
            ..Default::default()
        };
        db.feeds()
            .update_with_options(
                &feed.id,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                Some(&bottom_patch),
            )
            .await
            .unwrap();
        let burst_items: Vec<PollItemCandidate> = (1..=30_i64)
            .map(|n| mk_ep(&format!("burst-{n:02}"), &format!("Burst Ep {n}"), Some(600), 20 + n))
            .collect();
        let batch_burst = PollBatch {
            title: Some("Filter Pod".to_owned()),
            description: None,
            language: None,
            items: burst_items,
        };
        let inserted_burst = db.feeds().record_poll_batch(&feed.id, &batch_burst).await.unwrap();
        assert_eq!(inserted_burst.len(), 30);

        let queue_bottom: Vec<String> =
            db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
        assert_eq!(queue_bottom.len(), 3 + crate::db::MAX_AUTO_QUEUE_PER_POLL);
        assert_eq!(&queue_bottom[0..3], &[ep101_id, ep102_id, ep1_id]);
        // Newest 25 are burst-06 .. burst-30 in chronological order
        let expected_tail: Vec<String> =
            inserted_burst[5..30].iter().map(|(id, _)| id.clone()).collect();
        assert_eq!(&queue_bottom[3..], expected_tail.as_slice());
    }
}
