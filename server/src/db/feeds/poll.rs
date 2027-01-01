use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    hrw::{MAX_CONSECUTIVE_FAILURES, SERVER_PEER_ID},
    identity::{
        SCHEME_FEED_GUID, canonicalize_sync_url, deterministic_feed_guid_item_id,
        deterministic_item_id, feed_guid_identifier_value, item_natural_key,
    },
};
use sqlx::SqliteConnection;

use super::{
    BackfillBatchCounts, BackfillVideoCandidate, FEED_SELECT_ACTIVE_POLL_SQL, Feed, FeedRepo,
    PollBatch, PollItemCandidate, RawFeedRow,
};
use crate::{
    db::{
        CatalogRepo, ContentType, DbError, DbResult as Result, EntryKind, FeedType, InboxState,
        MediaRepo, WriteTx,
        entries_core::{self, EntryInsertParams, EntryMetadataBackfill, resolve_dedup_entry_id},
        media::{EnclosureKind, EnclosureSpec},
    },
    domain::{NewEpisodesAction, PodcastFeedSettings},
    feeds::{
        PodcastEpisodeMeta, backfill_podcast_metadata_json, is_placeholder_feed_title,
        is_url_placeholder_feed_title, merge_podcast_metadata_json,
    },
    util::{clock::now_utc, media_urls::extract_arxiv_id},
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum EnclosureBackfillOutcome {
    Unchanged,
    Backfilled,
    Rotated,
}

fn is_valid_channel_anchor_ts(ts: UtcDateTime, now: UtcDateTime) -> bool {
    let min_ts = UtcDateTime::from_ymd_hms(2005, 1, 1, 0, 0, 0);
    ts <= now && min_ts.is_none_or(|min| ts >= min)
}

#[derive(Debug)]
pub struct PollBatchRecordResult {
    pub inserted: Vec<(String, PollItemCandidate)>,
    pub resolved_feed_type: Option<FeedType>,
    pub fetch_full_content: bool,
    pub skipped_stale: bool,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedPollMeta {
    feed_url: String,
    site_url: Option<String>,
    source_type: FeedType,
    feed_title: Option<String>,
    entry_title: String,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    entry_edited_hlc: Option<String>,
    language: Option<String>,
    fetch_full_content: bool,
    entry_unmodified: bool,
    last_polled_at: Option<UtcDateTime>,
    new_episodes_action: NewEpisodesAction,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
}

#[derive(sqlx::FromRow)]
#[expect(clippy::struct_excessive_bools)]
struct ExistingPollItemSnapshot {
    title: String,
    inbox_state: Option<InboxState>,
    is_consumed: bool,
    already_linked: bool,
    has_thumb: bool,
    has_creators: bool,
    kind: EntryKind,
    content_type: Option<ContentType>,
    content_trimmed_bytes: Option<i64>,
    omits_url_identity: bool,
}

#[expect(clippy::struct_excessive_bools)]
struct FeedPollMetaDiff {
    should_update_feed_title: bool,
    should_update_site_url: bool,
    should_update_feed_thumb: bool,
    feed_config_changed: bool,
    entry_meta_changed: bool,
}

impl FeedPollMetaDiff {
    fn compute(
        existing_meta: Option<&ExistingFeedPollMeta>,
        new_title: Option<&str>,
        new_desc: Option<&str>,
        new_lang: Option<&str>,
        new_site_url: Option<&str>,
        new_feed_thumb: Option<&str>,
    ) -> Self {
        let should_update_feed_title = existing_meta.is_some_and(|meta| {
            let Some(cand) = new_title else {
                return false;
            };
            if is_url_placeholder_feed_title(cand, &meta.feed_url)
                || meta.feed_title.as_deref() == Some(cand)
            {
                return false;
            }
            let is_placeholder =
                is_placeholder_feed_title(meta.feed_title.as_deref(), &meta.feed_url);
            let is_unnormalized_legacy = meta.feed_title.as_deref().is_some_and(|existing| {
                let norm = roche_core::math::normalize_plain_text(existing);
                let unwrapped = roche_core::math::normalize_feed_plain_text(existing);
                (norm != existing && norm == cand) || (unwrapped != existing && unwrapped == cand)
            });
            is_placeholder || is_unnormalized_legacy
        });
        let entry_title_diverged_placeholder = existing_meta.is_some_and(|meta| {
            !should_update_feed_title
                && meta
                    .feed_title
                    .as_deref()
                    .is_some_and(|t| !is_placeholder_feed_title(Some(t), &meta.feed_url))
                && is_placeholder_feed_title(Some(&meta.entry_title), &meta.feed_url)
        });
        let should_update_site_url = existing_meta.is_some_and(|meta| {
            new_site_url.is_some()
                && meta.site_url.as_deref().map(str::trim).is_none_or(str::is_empty)
        });
        let should_update_feed_thumb = existing_meta.is_some_and(|meta| {
            new_feed_thumb.is_some()
                && meta.entry_edited_hlc.is_none()
                && meta.thumbnail_url.as_deref().map(str::trim).is_none_or(str::is_empty)
        });
        let feed_config_changed = existing_meta.is_some_and(|meta| {
            should_update_feed_title
                || should_update_site_url
                || (meta.language.is_none() && new_lang.is_some())
        });
        let entry_meta_changed = existing_meta.is_some_and(|meta| {
            should_update_feed_title
                || entry_title_diverged_placeholder
                || should_update_feed_thumb
                || (meta.summary.is_none() && new_desc.is_some())
        });
        Self {
            should_update_feed_title,
            should_update_site_url,
            should_update_feed_thumb,
            feed_config_changed,
            entry_meta_changed,
        }
    }
}

struct PollFeedContext<'a> {
    feed_id: &'a str,
    feed_url: Option<String>,
    site_url: Option<String>,
    parent_feed_type: Option<FeedType>,
    fetch_full_content: bool,
    is_first_poll: bool,
    new_episodes_action: NewEpisodesAction,
    podcast_filter_settings: Option<PodcastFeedSettings>,
}

struct PollItemKeys {
    det_id: String,
    canon_url: String,
    url_match_key: Option<String>,
    arxiv_id: Option<String>,
    feed_guid_val: Option<String>,
    clean_duration: Option<i64>,
    enclosure_file_size: Option<i64>,
    has_shared_url: bool,
}

impl PollItemKeys {
    fn from_candidate(
        feed_id: &str,
        feed_url: Option<&str>,
        item: &PollItemCandidate,
        shared_batch_urls: &HashSet<String>,
    ) -> Self {
        let item_url_str = item.url.as_str();
        let canon_url = canonicalize_sync_url(item_url_str);
        let has_shared_url = item.has_shared_url || shared_batch_urls.contains(&canon_url);
        let feed_guid_val =
            item.guid.as_deref().and_then(|g| feed_guid_identifier_value(feed_id, g));
        let det_id = if has_shared_url
            && let (Some(fu), Some(raw_guid)) = (feed_url, item.guid.as_deref())
        {
            deterministic_feed_guid_item_id(fu, raw_guid)
        } else {
            deterministic_item_id(feed_url, item_url_str)
        };
        Self {
            det_id,
            canon_url,
            url_match_key: (!has_shared_url)
                .then(|| roche_core::identity::canonicalize_url_match_key(item_url_str))
                .flatten(),
            arxiv_id: (!has_shared_url).then(|| extract_arxiv_id(item_url_str)).flatten(),
            feed_guid_val,
            clean_duration: item.duration.filter(|&d| d > 0),
            enclosure_file_size: item
                .podcast_meta
                .as_ref()
                .and_then(|m| m.enclosure_file_size)
                .filter(|&s| s > 0),
            has_shared_url,
        }
    }
}

fn collect_shared_poll_batch_urls(ctx: &PollFeedContext<'_>, batch: &PollBatch) -> HashSet<String> {
    let mut shared = HashSet::new();
    let is_podcast_or_media = ctx.parent_feed_type == Some(FeedType::Podcast)
        || batch.items.iter().any(|i| i.audio_url.is_some() || i.video_url.is_some());
    if is_podcast_or_media {
        if let Some(ref su) = ctx.site_url {
            shared.insert(canonicalize_sync_url(su));
        }
        if let Some(ref su) = batch.site_url {
            shared.insert(canonicalize_sync_url(su));
        }
        if let Some(ref fu) = ctx.feed_url {
            shared.insert(canonicalize_sync_url(fu));
        }
    }
    let mut counts: HashMap<String, usize> = HashMap::new();
    let mut guid_counts: HashMap<String, usize> = HashMap::new();
    let mut distinct_guids: HashMap<String, HashSet<&str>> = HashMap::new();
    for item in &batch.items {
        let key = canonicalize_sync_url(item.url.as_str());
        *counts.entry(key.clone()).or_insert(0) += 1;
        if let Some(guid) = item.guid.as_deref().map(str::trim).filter(|g| !g.is_empty()) {
            *guid_counts.entry(key.clone()).or_insert(0) += 1;
            distinct_guids.entry(key).or_default().insert(guid);
        }
    }
    for (url_key, count) in counts {
        let guid_entry_count = guid_counts.get(&url_key).copied().unwrap_or(0);
        let distinct_guid_len = distinct_guids.get(&url_key).map_or(0, HashSet::len);
        let has_distinct_guids = distinct_guid_len > 1;
        let all_same_guid = guid_entry_count == count && distinct_guid_len == 1;
        if has_distinct_guids || (is_podcast_or_media && count > 1 && !all_same_guid) {
            shared.insert(url_key);
        }
    }
    shared
}

impl FeedRepo<'_> {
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

    pub async fn record_unchanged_poll_for_url(
        &self,
        feed_id: &str,
        expected_feed_url: &str,
    ) -> Result<bool> {
        self.record_unchanged_poll_by_peer_for_url(feed_id, expected_feed_url, SERVER_PEER_ID).await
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

    async fn record_unchanged_poll_by_peer_for_url(
        &self,
        feed_id: &str,
        expected_feed_url: &str,
        peer_id: &str,
    ) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let res = sqlx::query(
            "UPDATE feed_sources
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0
             WHERE collection_id = ?
               AND feed_url = ?",
        )
        .bind(now)
        .bind(peer_id)
        .bind(feed_id)
        .bind(expected_feed_url)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn record_poll_batch(
        &self,
        feed_id: &str,
        batch: &PollBatch,
    ) -> Result<Vec<(String, PollItemCandidate)>> {
        Ok(self
            .record_poll_batch_by_peer_with_options(feed_id, batch, SERVER_PEER_ID, None, None)
            .await?
            .inserted)
    }

    pub async fn record_poll_batch_with_podcast_auto_upgrade(
        &self,
        feed_id: &str,
        batch: &PollBatch,
        auto_upgrade_expected_url: Option<&str>,
    ) -> Result<PollBatchRecordResult> {
        self.record_poll_batch_by_peer_with_options(
            feed_id,
            batch,
            SERVER_PEER_ID,
            None,
            auto_upgrade_expected_url,
        )
        .await
    }

    /// Records a poll batch only if `feed_sources.feed_url` still matches `expected_feed_url`.
    /// When the user edited the URL or deleted the feed mid-poll, returns `skipped_stale = true`
    /// without mutating the feed or inserting stale items.
    pub async fn record_poll_batch_for_url(
        &self,
        feed_id: &str,
        expected_feed_url: &str,
        batch: &PollBatch,
        auto_upgrade_to_podcast: bool,
    ) -> Result<PollBatchRecordResult> {
        self.record_poll_batch_by_peer_with_options(
            feed_id,
            batch,
            SERVER_PEER_ID,
            Some(expected_feed_url),
            auto_upgrade_to_podcast.then_some(expected_feed_url),
        )
        .await
    }

    pub async fn record_poll_batch_by_peer(
        &self,
        feed_id: &str,
        batch: &PollBatch,
        peer_id: &str,
    ) -> Result<Vec<(String, PollItemCandidate)>> {
        Ok(self
            .record_poll_batch_by_peer_with_options(feed_id, batch, peer_id, None, None)
            .await?
            .inserted)
    }

    async fn record_poll_batch_by_peer_with_options(
        &self,
        feed_id: &str,
        batch: &PollBatch,
        peer_id: &str,
        expected_feed_url: Option<&str>,
        auto_upgrade_expected_url: Option<&str>,
    ) -> Result<PollBatchRecordResult> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let Some(ctx) = Self::load_and_update_feed_poll_meta_in_tx(
            &mut tx,
            feed_id,
            batch,
            peer_id,
            now,
            expected_feed_url,
            auto_upgrade_expected_url,
        )
        .await?
        else {
            return Ok(PollBatchRecordResult {
                inserted: Vec::new(),
                resolved_feed_type: None,
                fetch_full_content: false,
                skipped_stale: true,
            });
        };

        let has_item_tombstones = if batch.items.is_empty() {
            false
        } else {
            Self::has_any_item_tombstones_in_tx(tx.conn()).await?
        };

        let shared_batch_urls = collect_shared_poll_batch_urls(&ctx, batch);
        let mut inserted = Vec::new();
        for item in &batch.items {
            let keys = PollItemKeys::from_candidate(
                feed_id,
                ctx.feed_url.as_deref(),
                item,
                &shared_batch_urls,
            );
            if keys.has_shared_url {
                let entry_tombstoned: Option<i64> = sqlx::query_scalar(
                    "SELECT 1 FROM sync_tombstones WHERE entity_type = 'entry' AND natural_key = ? LIMIT 1",
                )
                .bind(&keys.det_id)
                .fetch_optional(tx.conn())
                .await?;
                if entry_tombstoned.is_some() {
                    continue;
                }
            } else if has_item_tombstones
                && Self::is_poll_item_tombstoned_in_tx(
                    tx.conn(),
                    ctx.feed_url.as_deref(),
                    item.url.as_str(),
                )
                .await?
            {
                continue;
            }
            if let Some(existing_id) =
                Self::resolve_poll_item_entry_id_in_tx(tx.conn(), feed_id, &keys).await?
            {
                if Self::merge_existing_poll_item_in_tx(
                    &mut tx,
                    &ctx,
                    &existing_id,
                    item,
                    &keys,
                    now,
                )
                .await?
                {
                    inserted.push((existing_id, item.clone()));
                }
            } else if let Some(new_id) =
                Self::insert_new_poll_item_in_tx(&mut tx, &ctx, item, &keys, now).await?
            {
                inserted.push((new_id, item.clone()));
            }
        }

        Self::auto_queue_new_podcast_episodes_in_tx(&mut tx, &ctx, &inserted, now).await?;

        let resolved_feed_type = ctx.parent_feed_type;
        let fetch_full_content = ctx.fetch_full_content;
        tx.commit().await?;
        Ok(PollBatchRecordResult {
            inserted,
            resolved_feed_type,
            fetch_full_content,
            skipped_stale: false,
        })
    }

    #[expect(clippy::too_many_lines)]
    async fn load_and_update_feed_poll_meta_in_tx<'f>(
        tx: &mut WriteTx<'_>,
        feed_id: &'f str,
        batch: &PollBatch,
        peer_id: &str,
        now: UtcDateTime,
        expected_feed_url: Option<&str>,
        auto_upgrade_expected_url: Option<&str>,
    ) -> std::result::Result<Option<PollFeedContext<'f>>, sqlx::Error> {
        let new_title = batch.title.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let new_desc = batch.description.as_deref().filter(|s| !s.is_empty());
        let new_lang = batch.language.as_deref().filter(|s| !s.is_empty());
        let new_site_url = batch
            .site_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && roche_core::url_guard::is_syncable_public_url(s))
            .and_then(|s| roche_core::url_guard::parse_public_url(s).ok())
            .map(String::from);
        let new_feed_thumb = batch
            .feed_thumbnail_url
            .as_deref()
            .and_then(|raw| roche_core::feeds::resolve_and_validate_favicon_url(raw, None));

        let mut existing_meta: Option<ExistingFeedPollMeta> = sqlx::query_as(
            "SELECT fs.feed_url, fs.site_url, fs.source_type, fs.feed_title,
                    e.title AS entry_title, e.summary, e.thumbnail_url,
                    json_extract(e.metadata_json, '$.edited_hlc') AS entry_edited_hlc,
                    fs.language, fs.fetch_full_content,
                    (e.updated_at = e.created_at) AS entry_unmodified,
                    fs.last_polled_at, fs.new_episodes_action,
                    fs.include_filter, fs.exclude_filter, fs.min_duration_secs
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ?",
        )
        .bind(feed_id)
        .fetch_optional(tx.conn())
        .await?;

        if let Some(expected_url) = expected_feed_url
            && existing_meta.as_ref().is_none_or(|meta| meta.feed_url != expected_url)
        {
            return Ok(None);
        }

        if let Some(expected_url) = auto_upgrade_expected_url
            && let Some(ref mut meta) = existing_meta
            && meta.source_type == FeedType::Rss
            && meta.last_polled_at.is_none()
            && !meta.fetch_full_content
            && meta.entry_unmodified
            && meta.feed_url == expected_url
        {
            let upgrade_hlc = tx.next_hlc().await?;
            Self::reclassify_feed_type_in_tx(
                tx,
                feed_id,
                FeedType::Rss,
                FeedType::Podcast,
                &upgrade_hlc,
                now,
            )
            .await?;
            meta.source_type = FeedType::Podcast;
            meta.fetch_full_content = false;
        }

        let diff = FeedPollMetaDiff::compute(
            existing_meta.as_ref(),
            new_title,
            new_desc,
            new_lang,
            new_site_url.as_deref(),
            new_feed_thumb.as_deref(),
        );

        let feed_hlc_opt = if diff.feed_config_changed { Some(tx.next_hlc().await?) } else { None };
        sqlx::query(
            "UPDATE feed_sources
             SET feed_title = CASE WHEN ? THEN ? ELSE feed_title END,
                 site_url = CASE WHEN ? THEN ? ELSE site_url END,
                 language = COALESCE(language, ?),
                 last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0,
                 hlc = COALESCE(?, hlc)
             WHERE collection_id = ?",
        )
        .bind(diff.should_update_feed_title)
        .bind(new_title)
        .bind(diff.should_update_site_url)
        .bind(new_site_url.as_deref())
        .bind(new_lang)
        .bind(now)
        .bind(peer_id)
        .bind(feed_hlc_opt.as_deref())
        .bind(feed_id)
        .execute(tx.conn())
        .await?;

        // Only update the feed's `entries` row when title, summary, or thumbnail actually filled in,
        // avoiding firing `entries_fts_au` (FTS5 delete+reinsert) on every routine poll.
        if diff.entry_meta_changed {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET title = COALESCE((SELECT feed_title FROM feed_sources WHERE collection_id = ?), title),
                     summary = COALESCE(summary, ?),
                     thumbnail_url = CASE WHEN ? THEN ? ELSE thumbnail_url END,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(feed_id)
            .bind(new_desc)
            .bind(diff.should_update_feed_thumb)
            .bind(new_feed_thumb.as_deref())
            .bind(now)
            .bind(&entry_hlc)
            .bind(feed_id)
            .execute(tx.conn())
            .await?;
        }

        let feed_url = existing_meta.as_ref().map(|r| r.feed_url.clone());
        let site_url = existing_meta
            .as_ref()
            .and_then(|r| r.site_url.clone())
            .or_else(|| new_site_url.clone());
        let parent_feed_type = existing_meta.as_ref().map(|r| r.source_type);
        let fetch_full_content = existing_meta.as_ref().is_some_and(|r| r.fetch_full_content);
        let is_first_poll = existing_meta.as_ref().is_none_or(|m| m.last_polled_at.is_none());
        let new_episodes_action =
            existing_meta.as_ref().map_or(NewEpisodesAction::Inbox, |m| m.new_episodes_action);
        let podcast_filter_settings = existing_meta.map(|m| PodcastFeedSettings {
            include_filter: m.include_filter,
            exclude_filter: m.exclude_filter,
            min_duration_secs: m.min_duration_secs,
            ..PodcastFeedSettings::default()
        });

        Ok(Some(PollFeedContext {
            feed_id,
            feed_url,
            site_url,
            parent_feed_type,
            fetch_full_content,
            is_first_poll,
            new_episodes_action,
            podcast_filter_settings,
        }))
    }

    async fn has_any_item_tombstones_in_tx(
        conn: &mut SqliteConnection,
    ) -> std::result::Result<bool, sqlx::Error> {
        Ok(sqlx::query_scalar::<_, i64>(
            "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' LIMIT 1",
        )
        .fetch_optional(&mut *conn)
        .await?
        .is_some())
    }

    async fn is_poll_item_tombstoned_in_tx(
        conn: &mut SqliteConnection,
        feed_url: Option<&str>,
        item_url_str: &str,
    ) -> std::result::Result<bool, sqlx::Error> {
        let natural_key = item_natural_key(feed_url, item_url_str);
        let tombstoned: Option<i64> = sqlx::query_scalar!(
            "SELECT 1 AS \"found!: i64\" FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ? LIMIT 1",
            natural_key,
        )
        .fetch_optional(&mut *conn)
        .await?;
        Ok(tombstoned.is_some())
    }

    async fn resolve_poll_item_entry_id_in_tx(
        conn: &mut SqliteConnection,
        feed_id: &str,
        keys: &PollItemKeys,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        if let Some(ref fg) = keys.feed_guid_val
            && let Some(raw_id) =
                entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, SCHEME_FEED_GUID, fg)
                    .await?
            && let Some(canon) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
        {
            return Ok(Some(canon));
        }
        if keys.has_shared_url {
            // Never collapse shared-URL episodes via `scheme='url'` or `url_match_key`.
            if let Some(canon) =
                CatalogRepo::follow_merged_id_in_tx(&mut *conn, &keys.det_id).await?
                && !entries_core::entry_has_conflicting_feed_guid_in_tx(
                    &mut *conn,
                    &canon,
                    feed_id,
                    keys.feed_guid_val.as_deref(),
                )
                .await?
            {
                return Ok(Some(canon));
            }
            return Ok(None);
        }
        entries_core::resolve_non_conflicting_dedup_entry_id_in_tx(
            &mut *conn,
            &keys.det_id,
            &keys.canon_url,
            keys.arxiv_id.as_deref(),
            feed_id,
            keys.feed_guid_val.as_deref(),
            None,
        )
        .await
    }

    async fn link_entry_to_feed_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        entry_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let ce_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(feed_id)
        .bind(entry_id)
        .bind(now)
        .bind(&ce_hlc)
        .execute(tx.conn())
        .await?;
        Ok(())
    }

    async fn resolve_poll_initial_inbox_state_in_tx(
        conn: &mut SqliteConnection,
        already_dismissed: bool,
        url_match_key: Option<&str>,
    ) -> std::result::Result<InboxState, sqlx::Error> {
        if already_dismissed
            || Self::is_dismissed_on_any_board_in_tx(&mut *conn, url_match_key).await?
        {
            Ok(InboxState::Dismissed)
        } else {
            Ok(InboxState::Unread)
        }
    }

    async fn upsert_poll_item_identifiers_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        keys: &PollItemKeys,
        omit_url_identity: bool,
    ) -> std::result::Result<(), sqlx::Error> {
        if !omit_url_identity {
            entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                &mut *conn,
                entry_id,
                &keys.canon_url,
                keys.arxiv_id.as_deref(),
            )
            .await?;
        }
        if let Some(ref fg) = keys.feed_guid_val {
            entries_core::upsert_entry_identifier_in_tx(&mut *conn, entry_id, SCHEME_FEED_GUID, fg)
                .await?;
        }
        Ok(())
    }

    async fn upsert_poll_item_enclosures_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let audio_size = item.audio_url.is_some().then_some(keys.enclosure_file_size).flatten();
        let video_size = (item.audio_url.is_none() && item.video_url.is_some())
            .then_some(keys.enclosure_file_size)
            .flatten();
        MediaRepo::upsert_enclosure_media_in_tx(
            &mut *conn,
            &EnclosureSpec {
                entry_id,
                kind: EnclosureKind::Audio,
                remote_url: item.audio_url.as_deref(),
                file_size: audio_size,
                duration: keys.clean_duration,
                created_at: now,
            },
            false,
        )
        .await?;
        if item.video_url.is_some() {
            MediaRepo::upsert_enclosure_media_in_tx(
                &mut *conn,
                &EnclosureSpec {
                    entry_id,
                    kind: EnclosureKind::Video,
                    remote_url: item.video_url.as_deref(),
                    file_size: video_size,
                    duration: keys.clean_duration,
                    created_at: now,
                },
                false,
            )
            .await?;
        }
        Ok(())
    }

    async fn merge_existing_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        ctx: &PollFeedContext<'_>,
        existing_id: &str,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let snapshot: Option<ExistingPollItemSnapshot> = sqlx::query_as(
            "SELECT e.title AS title,
                    es.inbox_state AS inbox_state,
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
                    CASE
                        WHEN ec.content_html_zstd IS NOT NULL THEN ec.content_html_bytes
                        ELSE length(CAST(trim(ec.content_html, ' ' || char(9, 10, 11, 12, 13, 133, 160, 5760, 8192, 8193, 8194, 8195, 8196, 8197, 8198, 8199, 8200, 8201, 8202, 8232, 8233, 8239, 8287, 12288)) AS BLOB))
                    END AS content_trimmed_bytes,
                    (
                        e.url_match_key IS NULL
                        AND EXISTS (
                            SELECT 1 FROM entry_identifiers ei
                            WHERE ei.entry_id = e.id AND ei.scheme = 'feed_guid'
                        )
                        AND NOT EXISTS (
                            SELECT 1 FROM entry_identifiers ei
                            WHERE ei.entry_id = e.id AND ei.scheme = 'url'
                        )
                    ) AS omits_url_identity
             FROM entries e
             LEFT JOIN entry_state es ON es.entry_id = e.id
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.id = ?",
        )
        .bind(ctx.feed_id)
        .bind(existing_id)
        .fetch_optional(tx.conn())
        .await?;

        if !snapshot.as_ref().is_some_and(|s| s.already_linked) {
            Self::link_entry_to_feed_in_tx(tx, ctx.feed_id, existing_id, now).await?;
        }

        let existing_state = snapshot.as_ref().and_then(|s| s.inbox_state);
        let is_consumed = snapshot.as_ref().is_some_and(|s| s.is_consumed);
        let existing_omits_url = snapshot.as_ref().is_some_and(|s| s.omits_url_identity);
        match existing_state {
            None => {
                Self::adopt_stateless_existing_poll_item_in_tx(
                    tx,
                    ctx,
                    existing_id,
                    item,
                    keys,
                    is_consumed,
                    existing_omits_url,
                    now,
                )
                .await
            }
            Some(InboxState::None) => {
                Self::attach_non_inbox_poll_item_in_tx(
                    tx,
                    ctx,
                    existing_id,
                    item,
                    keys,
                    snapshot.as_ref(),
                    now,
                )
                .await?;
                Ok(false)
            }
            Some(InboxState::Unread | InboxState::Dismissed) => {
                Self::backfill_existing_poll_item_in_tx(
                    tx,
                    existing_id,
                    ctx.parent_feed_type,
                    item,
                    keys,
                    now,
                    snapshot.as_ref(),
                )
                .await?;
                Ok(false)
            }
        }
    }

    #[expect(clippy::too_many_arguments)]
    async fn adopt_stateless_existing_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        ctx: &PollFeedContext<'_>,
        existing_id: &str,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        is_consumed: bool,
        existing_omits_url: bool,
        now: UtcDateTime,
    ) -> std::result::Result<bool, sqlx::Error> {
        let omit_url_identity = keys.has_shared_url || existing_omits_url;
        let effective_match_key =
            (!omit_url_identity).then_some(keys.url_match_key.as_deref()).flatten();
        let item_url_str = item.url.as_str();
        let item_thumb = item.thumbnail_url.as_deref();
        let item_content_html = item.content_html.as_deref();
        let clean_summary = Some(item.summary.as_str()).filter(|s| !s.trim().is_empty());
        let item_release_year = item.published_at.map(UtcDateTime::year);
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
        .bind(effective_match_key)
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
        .bind(existing_id)
        .execute(tx.conn())
        .await?;

        let resolved_adopt_ct = if ctx.parent_feed_type == Some(FeedType::Rss)
            && item.content_type == ContentType::Audio
        {
            roche_core::classify::classify_url(&item.url)
        } else {
            item.content_type
        };
        crate::db::content_codec::upsert_encoded_entry_content_if_empty_in_tx(
            tx.conn(),
            existing_id,
            item_content_html,
            resolved_adopt_ct,
            true,
        )
        .await?;

        let initial_inbox = Self::resolve_poll_initial_inbox_state_in_tx(
            tx.conn(),
            is_consumed,
            effective_match_key,
        )
        .await?;
        entries_core::ensure_entry_state_in_tx(tx, existing_id, initial_inbox, now).await?;
        Self::upsert_poll_item_identifiers_in_tx(tx.conn(), existing_id, keys, omit_url_identity)
            .await?;
        Self::upsert_poll_item_enclosures_in_tx(tx.conn(), existing_id, item, keys, now).await?;
        Self::backfill_existing_poll_item_in_tx(
            tx,
            existing_id,
            ctx.parent_feed_type,
            item,
            keys,
            now,
            None,
        )
        .await?;

        Ok(initial_inbox != InboxState::Dismissed)
    }

    async fn attach_non_inbox_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        ctx: &PollFeedContext<'_>,
        existing_id: &str,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        snapshot: Option<&ExistingPollItemSnapshot>,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        // Existing non-inbox entry (e.g., previously promoted/finished from a Board or manually
        // saved) now arrived in a subscribed feed: link it into Feed Inbox while preserving
        // finished/dismissed status and progress.
        let is_consumed = snapshot.is_some_and(|s| s.is_consumed);
        let omit_url_identity =
            keys.has_shared_url || snapshot.is_some_and(|s| s.omits_url_identity);
        let next_inbox = Self::resolve_poll_initial_inbox_state_in_tx(
            tx.conn(),
            is_consumed,
            (!omit_url_identity).then_some(keys.url_match_key.as_deref()).flatten(),
        )
        .await?;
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
        .bind(existing_id)
        .execute(tx.conn())
        .await?;
        Self::upsert_poll_item_identifiers_in_tx(tx.conn(), existing_id, keys, omit_url_identity)
            .await?;
        Self::backfill_existing_poll_item_in_tx(
            tx,
            existing_id,
            ctx.parent_feed_type,
            item,
            keys,
            now,
            snapshot,
        )
        .await
    }

    #[expect(clippy::too_many_lines)]
    async fn insert_new_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        ctx: &PollFeedContext<'_>,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        now: UtcDateTime,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        if ctx.parent_feed_type == Some(FeedType::Podcast)
            && let Some(ref filter_settings) = ctx.podcast_filter_settings
            && !roche_core::feeds::matches_podcast_episode_filter(
                filter_settings,
                &item.title,
                keys.clean_duration,
            )
        {
            return Ok(None);
        }

        let has_podcast_audio =
            ctx.parent_feed_type == Some(FeedType::Podcast) && item.audio_url.is_some();
        let has_podcast_video = ctx.parent_feed_type == Some(FeedType::Podcast)
            && item.audio_url.is_none()
            && item.video_url.is_some();
        let resolved_ct = if has_podcast_audio {
            ContentType::Audio
        } else if has_podcast_video {
            ContentType::Video
        } else if ctx.parent_feed_type == Some(FeedType::Rss)
            && item.content_type == ContentType::Audio
        {
            roche_core::classify::classify_url(&item.url)
        } else {
            item.content_type
        };
        let entry_kind = if has_podcast_video {
            EntryKind::PodcastEpisode
        } else {
            EntryKind::for_feed_item(ctx.parent_feed_type, resolved_ct)
        };
        let creators_json =
            crate::db::serialize_creators_json(&item.creators).unwrap_or_else(|| "[]".to_owned());
        let initial_meta_json = Self::build_initial_poll_metadata_json(item);

        let mut target_id = keys.det_id.clone();
        let mut used_guid_fallback_id = keys.has_shared_url;
        let mut inserted_entry = entries_core::insert_entry_row_or_ignore_in_tx(
            tx,
            &EntryInsertParams {
                creators_json: &creators_json,
                url: Some(item.url.as_str()),
                skip_url_match_key: keys.has_shared_url,
                published_at: item.published_at,
                release_year: item.published_at.map(UtcDateTime::year),
                summary: Some(item.summary.as_str()),
                thumbnail_url: item.thumbnail_url.as_deref(),
                metadata_json: &initial_meta_json,
                ..EntryInsertParams::minimal(&target_id, entry_kind, &item.title, now, now)
            },
        )
        .await?;
        if !inserted_entry
            && let (Some(feed_url), Some(raw_guid)) =
                (ctx.feed_url.as_deref(), item.guid.as_deref())
            && entries_core::entry_has_conflicting_feed_guid_in_tx(
                tx.conn(),
                &target_id,
                ctx.feed_id,
                keys.feed_guid_val.as_deref(),
            )
            .await?
        {
            target_id = deterministic_feed_guid_item_id(feed_url, raw_guid);
            used_guid_fallback_id = true;
            inserted_entry = entries_core::insert_entry_row_or_ignore_in_tx(
                tx,
                &EntryInsertParams {
                    creators_json: &creators_json,
                    url: Some(item.url.as_str()),
                    skip_url_match_key: true,
                    published_at: item.published_at,
                    release_year: item.published_at.map(UtcDateTime::year),
                    summary: Some(item.summary.as_str()),
                    thumbnail_url: item.thumbnail_url.as_deref(),
                    metadata_json: &initial_meta_json,
                    ..EntryInsertParams::minimal(&target_id, entry_kind, &item.title, now, now)
                },
            )
            .await?;
        }
        if !inserted_entry {
            return Ok(None);
        }

        entries_core::insert_entry_content_in_tx(
            tx.conn(),
            &target_id,
            item.content_html.as_deref(),
            resolved_ct,
        )
        .await?;

        let initial_inbox = Self::resolve_poll_initial_inbox_state_in_tx(
            tx.conn(),
            false,
            (!used_guid_fallback_id).then_some(keys.url_match_key.as_deref()).flatten(),
        )
        .await?;
        entries_core::ensure_entry_state_in_tx(tx, &target_id, initial_inbox, now).await?;
        if used_guid_fallback_id {
            if let Some(ref fg) = keys.feed_guid_val {
                entries_core::upsert_entry_identifier_in_tx(
                    tx.conn(),
                    &target_id,
                    SCHEME_FEED_GUID,
                    fg,
                )
                .await?;
            }
        } else {
            Self::upsert_poll_item_identifiers_in_tx(tx.conn(), &target_id, keys, false).await?;
        }
        Self::link_entry_to_feed_in_tx(tx, ctx.feed_id, &target_id, now).await?;
        Self::upsert_poll_item_enclosures_in_tx(tx.conn(), &target_id, item, keys, now).await?;

        Ok((initial_inbox != InboxState::Dismissed).then_some(target_id))
    }

    async fn auto_queue_new_podcast_episodes_in_tx(
        tx: &mut WriteTx<'_>,
        ctx: &PollFeedContext<'_>,
        inserted: &[(String, PollItemCandidate)],
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        if ctx.is_first_poll
            || ctx.parent_feed_type != Some(FeedType::Podcast)
            || ctx.new_episodes_action == NewEpisodesAction::Inbox
            || inserted.is_empty()
        {
            return Ok(());
        }
        let mut playable: Vec<(&str, Option<UtcDateTime>)> = inserted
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
        let queue_ids: Vec<String> = playable.into_iter().map(|(id, _)| id.to_owned()).collect();
        let _ =
            crate::db::enqueue_audio_entries_in_tx(tx, &queue_ids, ctx.new_episodes_action, now)
                .await?;
        Ok(())
    }

    /// Persists a page of backfilled `YouTube` videos for `feed_id`.
    ///
    /// Existing entries keep their `inbox_state`, `read_at`, and exact `published_at` untouched
    /// while ensuring collection membership (`collection_entries`) and backfilling missing video
    /// duration in `entry_media`.
    #[expect(clippy::too_many_lines)]
    pub async fn record_youtube_backfill_batch(
        &self,
        feed_id: &str,
        items: &[BackfillVideoCandidate],
        archive_only: bool,
        is_channel: bool,
        initial_oldest_published_at: Option<UtcDateTime>,
    ) -> Result<BackfillBatchCounts> {
        let mut oldest_published_at = if is_channel { initial_oldest_published_at } else { None };
        if items.is_empty() {
            return Ok(BackfillBatchCounts { oldest_published_at, ..Default::default() });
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

        let has_item_tombstones = Self::has_any_item_tombstones_in_tx(tx.conn()).await?;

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
                    if is_channel
                        && let Some(ts) = item.published_at
                        && is_valid_channel_anchor_ts(ts, now)
                    {
                        oldest_published_at =
                            Some(oldest_published_at.map_or(ts, |prev| prev.min(ts)));
                    }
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
                if is_channel {
                    let stored_published_at: Option<UtcDateTime> =
                        sqlx::query_scalar("SELECT published_at FROM entries WHERE id = ?")
                            .bind(&existing_id)
                            .fetch_optional(tx.conn())
                            .await?
                            .flatten();
                    if let Some(anchor_ts) = stored_published_at
                        .filter(|&ts| is_valid_channel_anchor_ts(ts, now))
                        .or_else(|| {
                            item.published_at.filter(|&ts| is_valid_channel_anchor_ts(ts, now))
                        })
                    {
                        oldest_published_at =
                            Some(oldest_published_at.map_or(anchor_ts, |prev| prev.min(anchor_ts)));
                    }
                }
                let already_linked: Option<i64> = sqlx::query_scalar(
                    "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
                )
                .bind(feed_id)
                .bind(&existing_id)
                .fetch_optional(tx.conn())
                .await?;
                let newly_linked = already_linked.is_none();
                if newly_linked {
                    Self::link_entry_to_feed_in_tx(&mut tx, feed_id, &existing_id, now).await?;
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
                    }
                }

                if newly_linked {
                    counts.linked += 1;
                } else {
                    counts.existing += 1;
                }
            } else {
                let effective_published_at = if is_channel {
                    item.published_at.map(|ts| {
                        let adjusted =
                            crate::feeds::clamp_channel_backfill_timestamp(ts, oldest_published_at);
                        if is_valid_channel_anchor_ts(adjusted, now) {
                            oldest_published_at = Some(adjusted);
                        }
                        adjusted
                    })
                } else {
                    item.published_at
                };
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
                        published_at: effective_published_at,
                        release_year: effective_published_at.map(UtcDateTime::year),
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

                    let initial_inbox = Self::resolve_poll_initial_inbox_state_in_tx(
                        tx.conn(),
                        archive_only,
                        url_match_key.as_deref(),
                    )
                    .await?;
                    entries_core::ensure_entry_state_in_tx(&mut tx, &det_id, initial_inbox, now)
                        .await?;

                    entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                        tx.conn(),
                        &det_id,
                        &canon_url,
                        None,
                    )
                    .await?;
                    Self::link_entry_to_feed_in_tx(&mut tx, feed_id, &det_id, now).await?;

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

                    counts.inserted += 1;
                } else {
                    counts.existing += 1;
                }
            }
        }

        tx.commit().await?;
        counts.oldest_published_at = oldest_published_at;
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
        let current: Option<(Option<String>, Option<String>)> =
            sqlx::query_as("SELECT url, url_match_key FROM entries WHERE id = ?")
                .bind(entry_id)
                .fetch_optional(&mut *conn)
                .await?;
        let old_canon = canonicalize_sync_url(old_enclosure_url);
        if let Some((Some(ref cur), ref cur_match_key)) = current
            && canonicalize_sync_url(cur) == old_canon
        {
            let next_match_key = cur_match_key
                .as_ref()
                .and_then(|_| roche_core::identity::canonicalize_url_match_key(new_enclosure_url));
            sqlx::query("UPDATE entries SET url = ?, url_match_key = ? WHERE id = ?")
                .bind(new_enclosure_url)
                .bind(next_match_key.as_deref())
                .bind(entry_id)
                .execute(&mut *conn)
                .await?;
            // Replace rather than accumulate rotated CDN enclosure `url` identifiers so
            // DAI-rotating podcasts do not bloat `entry_identifiers` on every poll.
            let deleted_old = sqlx::query(
                "DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url' AND value = ?",
            )
            .bind(entry_id)
            .bind(&old_canon)
            .execute(&mut *conn)
            .await?;
            if deleted_old.rows_affected() > 0 || next_match_key.is_some() {
                let new_canon = canonicalize_sync_url(new_enclosure_url);
                entries_core::upsert_entry_identifier_in_tx(conn, entry_id, "url", &new_canon)
                    .await?;
            }
        }
        Ok(())
    }

    #[expect(clippy::too_many_lines)]
    async fn backfill_existing_poll_item_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        parent_feed_type: Option<FeedType>,
        item: &PollItemCandidate,
        keys: &PollItemKeys,
        now: UtcDateTime,
        snapshot: Option<&ExistingPollItemSnapshot>,
    ) -> std::result::Result<(), sqlx::Error> {
        let feed_guid_val = keys.feed_guid_val.as_deref();
        let clean_duration = keys.clean_duration;
        let enclosure_file_size = keys.enclosure_file_size;

        let podcast_meta = Self::effective_podcast_meta(item);
        let needs_title_heal = !item.title.trim().is_empty()
            && snapshot.is_none_or(|s| {
                entries_core::should_heal_unnormalized_title(&s.title, &item.title)
            });
        if !needs_title_heal
            && item.audio_url.is_none()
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
            needs_title_heal
                || (thumb_ref.is_some() && !s.has_thumb)
                || (new_creators_json.is_some() && !s.has_creators)
                || (promote_to_podcast && s.kind == EntryKind::Article)
        });
        let entry_hlc_bumped = needs_entry_meta_backfill
            && entries_core::backfill_entry_metadata_in_tx(
                tx,
                existing_id,
                &EntryMetadataBackfill {
                    title: needs_title_heal.then_some(item.title.as_str()),
                    heal_unnormalized_title: needs_title_heal,
                    creators_json: new_creators_json,
                    thumbnail_url: thumb_ref,
                    promote_article_to_kind: promote_to_podcast
                        .then_some(EntryKind::PodcastEpisode),
                    respect_user_edits: true,
                    ..EntryMetadataBackfill::default()
                },
                now,
            )
            .await?;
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
            let outcome = Self::backfill_poll_enclosure_in_tx(
                tx.conn(),
                &EnclosureSpec {
                    entry_id: existing_id,
                    kind: EnclosureKind::Audio,
                    remote_url: item.audio_url.as_deref(),
                    file_size: audio_size,
                    duration: clean_duration,
                    created_at: now,
                },
                is_podcast_feed,
            )
            .await?;
            changed |= outcome != EnclosureBackfillOutcome::Unchanged;
        }

        let mut rotated_video_url: Option<&str> = None;
        if item.video_url.is_some() {
            let outcome = Self::backfill_poll_enclosure_in_tx(
                tx.conn(),
                &EnclosureSpec {
                    entry_id: existing_id,
                    kind: EnclosureKind::Video,
                    remote_url: item.video_url.as_deref(),
                    file_size: video_size,
                    duration: clean_duration,
                    created_at: now,
                },
                is_podcast_feed,
            )
            .await?;
            if outcome == EnclosureBackfillOutcome::Rotated {
                rotated_video_url = item.video_url.as_deref();
            }
            changed |= outcome != EnclosureBackfillOutcome::Unchanged;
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
                if html_updated {
                    let _ =
                        entries_core::clear_entry_fetch_error_in_tx(tx.conn(), existing_id).await?;
                }
                changed |= html_updated;
            }
        }

        if changed && !entry_hlc_bumped {
            entries_core::touch_entry_with_hlc_in_tx(tx, existing_id, now).await?;
        }

        Ok(())
    }

    async fn backfill_poll_html_content_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        incoming_html: &str,
        resolved_ct: ContentType,
    ) -> std::result::Result<bool, sqlx::Error> {
        let existing_html =
            crate::db::content_codec::select_entry_content_html_in_tx(&mut *conn, existing_id)
                .await?;
        let merged_html =
            roche_core::crdt::pick_richer_text(existing_html.as_deref(), Some(incoming_html));
        if merged_html == existing_html.as_deref() {
            return Ok(false);
        }
        crate::db::content_codec::upsert_encoded_entry_content_html_only_in_tx(
            conn,
            existing_id,
            merged_html,
            resolved_ct,
        )
        .await?;
        Ok(true)
    }

    async fn backfill_poll_enclosure_in_tx(
        conn: &mut SqliteConnection,
        enclosure: &EnclosureSpec<'_>,
        allow_dai_rotation: bool,
    ) -> std::result::Result<EnclosureBackfillOutcome, sqlx::Error> {
        let select_sql = match enclosure.kind {
            EnclosureKind::Audio => {
                "SELECT remote_url, file_size, duration FROM entry_media
                 WHERE entry_id = ? AND local_path IS NULL AND media_type = 'audio'
                 LIMIT 1"
            }
            EnclosureKind::Video => {
                "SELECT remote_url, file_size, duration FROM entry_media
                 WHERE entry_id = ? AND local_path IS NULL AND media_type = 'video'
                   AND id LIKE 'enclosure:%'
                 LIMIT 1"
            }
        };
        let before_enclosure: Option<(Option<String>, Option<i64>, Option<i64>)> =
            sqlx::query_as(select_sql).bind(enclosure.entry_id).fetch_optional(&mut *conn).await?;

        if let Some((Some(old_url), _, _)) = &before_enclosure
            && allow_dai_rotation
            && let Some(new_url) = enclosure.remote_url.map(str::trim).filter(|s| !s.is_empty())
            && canonicalize_sync_url(old_url) != canonicalize_sync_url(new_url)
        {
            MediaRepo::upsert_enclosure_media_in_tx(
                &mut *conn,
                &EnclosureSpec { remote_url: Some(new_url), ..*enclosure },
                true,
            )
            .await?;
            Self::maybe_update_entry_url_on_dai_rotation_in_tx(
                &mut *conn,
                enclosure.entry_id,
                old_url,
                new_url,
            )
            .await?;
            return Ok(EnclosureBackfillOutcome::Rotated);
        }

        let needs_enclosure_update = match before_enclosure {
            None => true,
            Some((cur_url, cur_size, cur_dur)) => {
                (cur_url.is_none() && enclosure.remote_url.is_some())
                    || (cur_size.is_none() && enclosure.file_size.is_some())
                    || (cur_dur.is_none() && enclosure.duration.is_some())
            }
        };
        if !needs_enclosure_update {
            return Ok(EnclosureBackfillOutcome::Unchanged);
        }
        MediaRepo::upsert_enclosure_media_in_tx(&mut *conn, enclosure, false).await?;
        Ok(EnclosureBackfillOutcome::Backfilled)
    }

    pub async fn mark_error(&self, id: &str, error: &str) -> Result<()> {
        self.mark_error_by_peer(id, error, SERVER_PEER_ID).await
    }

    pub async fn mark_error_for_url(
        &self,
        id: &str,
        expected_feed_url: &str,
        error: &str,
    ) -> Result<bool> {
        self.mark_error_by_peer_for_url(id, expected_feed_url, error, SERVER_PEER_ID).await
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
        tx.commit().await?;
        Ok(())
    }

    async fn mark_error_by_peer_for_url(
        &self,
        id: &str,
        expected_feed_url: &str,
        error: &str,
        peer_id: &str,
    ) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let res = sqlx::query(
            "UPDATE feed_sources
             SET last_error = ?,
                 last_error_by = ?,
                 last_polled_at = ?,
                 consecutive_failures = MIN(consecutive_failures + 1, ?)
             WHERE collection_id = ?
               AND feed_url = ?",
        )
        .bind(error)
        .bind(peer_id)
        .bind(now)
        .bind(MAX_CONSECUTIVE_FAILURES)
        .bind(id)
        .bind(expected_feed_url)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(res.rows_affected() > 0)
    }
}
