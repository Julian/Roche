mod reader;
#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests;

use std::{
    collections::{HashMap, HashSet},
    path::Path,
};

use chrono::{DateTime, Datelike, TimeZone, Utc};
use roche_core::{
    domain::{EntryKind, FeedType, InboxState, NewEpisodesAction, PodcastFeedSettings},
    feeds::{
        AntennaPodImportReport, MAX_ANTENNAPOD_QUEUE_ITEMS, MappedAntennaPodEpisode,
        MappedAntennaPodEpisodeOutcome, MappedAntennaPodFeed, MappedAntennaPodFeedOutcome,
        backfill_podcast_metadata_json_with_progress, count_antennapod_queue_changes,
        is_placeholder_feed_title, map_antennapod_episode, map_antennapod_feed,
        merge_antennapod_feed_settings, merge_antennapod_queue_order,
    },
    identity::{
        SCHEME_FEED_GUID, STARRED_COLLECTION_ID, canonicalize_sync_url,
        collection_entry_natural_key, deterministic_enclosure_media_id,
        deterministic_feed_guid_item_id, deterministic_feed_id, deterministic_item_id,
        deterministic_video_enclosure_media_id, feed_guid_identifier_value, feed_natural_key,
        item_natural_key,
    },
    url_guard::parse_public_url,
};
use sqlx::SqliteConnection;
use thiserror::Error;

use crate::{
    db::{
        ActivityEntityType, CatalogRepo, Db, FeedRepo, MediaRepo, NewFeedRow, SyncRepo, WriteTx,
        entries_core::{self, EntryInsertParams, EntryStateUpsert},
        load_audio_queue_entry_ids_in_conn, replace_audio_queue_order_in_tx,
        set_favorite_membership_in_tx,
    },
    util::{clock::now_utc, media_urls::extract_arxiv_id},
};

#[derive(Debug, Error)]
pub enum ImportAntennaPodError {
    #[error("{0}")]
    InvalidBackup(String),
    #[error("Database error during AntennaPod import: {0}")]
    Database(#[from] sqlx::Error),
    #[error("Catalog error during AntennaPod import: {0}")]
    Catalog(#[from] crate::db::DbError),
    #[error("AntennaPod preparation task failed: {0}")]
    Join(String),
}

struct PreparedAntennaPodImport {
    feeds: Vec<(i64, MappedAntennaPodFeed)>,
    episodes: Vec<(i64, i64, MappedAntennaPodEpisode)>, // (ap_item_id, ap_feed_id, mapped)
    favorite_item_ids: Vec<i64>,
    queue_item_ids: Vec<i64>,
    feeds_skipped: usize,
    episodes_skipped: usize,
    warnings: Vec<String>,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedRow {
    collection_id: String,
    feed_title: Option<String>,
    site_url: Option<String>,
    language: Option<String>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    auto_download_episodes: bool,
    custom_playback_speed: Option<f64>,
    skip_intro_secs: i64,
    skip_ending_secs: i64,
    skip_silence: Option<bool>,
    new_episodes_action: NewEpisodesAction,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
}

impl ExistingFeedRow {
    fn podcast_settings(&self) -> PodcastFeedSettings {
        PodcastFeedSettings {
            auto_download_episodes: self.auto_download_episodes,
            custom_playback_speed: self.custom_playback_speed,
            skip_intro_secs: self.skip_intro_secs,
            skip_ending_secs: self.skip_ending_secs,
            skip_silence: self.skip_silence,
            new_episodes_action: self.new_episodes_action,
            include_filter: self.include_filter.clone(),
            exclude_filter: self.exclude_filter.clone(),
            min_duration_secs: self.min_duration_secs,
        }
    }
}

#[derive(sqlx::FromRow)]
struct ExistingEpisodeSnapshot {
    summary: Option<String>,
    thumbnail_url: Option<String>,
    published_at: Option<DateTime<Utc>>,
    metadata_json: String,
    content_html: Option<String>,
    inbox_state: Option<InboxState>,
    read_at: Option<DateTime<Utc>>,
    progress: Option<f64>,
    interaction_updated_at: Option<DateTime<Utc>>,
    is_consumed: bool,
    linked_to_feed: bool,
    has_chapters: bool,
}

fn epoch_ms_to_utc(ms: i64) -> Option<DateTime<Utc>> {
    Utc.timestamp_millis_opt(ms).single()
}

fn prepare_backup_sync(backup: reader::ParsedAntennaPodBackup) -> PreparedAntennaPodImport {
    let mut warnings = backup.warnings;
    let mut feeds = Vec::new();
    let mut feeds_by_id: HashMap<i64, MappedAntennaPodFeed> = HashMap::new();
    let mut feed_home_urls: HashMap<i64, HashSet<String>> = HashMap::new();
    let mut feeds_skipped = 0usize;

    for row in backup.feeds {
        match map_antennapod_feed(&row.raw) {
            MappedAntennaPodFeedOutcome::Import(boxed) => {
                let mapped = *boxed;
                let mut homes = HashSet::new();
                homes.insert(canonicalize_sync_url(&mapped.feed_url));
                if let Some(ref su) = mapped.site_url {
                    homes.insert(canonicalize_sync_url(su));
                }
                feed_home_urls.insert(row.id, homes);
                feeds_by_id.insert(row.id, mapped.clone());
                feeds.push((row.id, mapped));
            }
            MappedAntennaPodFeedOutcome::Skip { reason } => {
                feeds_skipped += 1;
                warnings.push(reason);
            }
        }
    }

    // Count canonicalized <link> occurrences across all non-skipped-feed items so shared
    // homepage links (same-feed or cross-feed) never collapse distinct episodes.
    let mut link_counts: HashMap<String, usize> = HashMap::new();
    for item_row in &backup.items {
        if !feeds_by_id.contains_key(&item_row.feed_id) {
            continue;
        }
        if let Some(raw_link) =
            item_row.raw.link.as_deref().map(str::trim).filter(|s| !s.is_empty())
            && let Ok(parsed) = parse_public_url(raw_link)
        {
            *link_counts.entry(canonicalize_sync_url(parsed.as_str())).or_insert(0) += 1;
        }
    }

    let mut episodes = Vec::new();
    let mut episodes_skipped = 0usize;
    for mut item_row in backup.items {
        let Some(parent_feed) = feeds_by_id.get(&item_row.feed_id) else {
            // Episode belongs to a skipped feed (password/local/unsubscribed preview)
            episodes_skipped += 1;
            continue;
        };
        if let Some(raw_link) =
            item_row.raw.link.as_deref().map(str::trim).filter(|s| !s.is_empty())
            && let Ok(parsed) = parse_public_url(raw_link)
        {
            let canon_link = canonicalize_sync_url(parsed.as_str());
            let repeats = link_counts.get(&canon_link).copied().unwrap_or(0) > 1;
            let matches_home =
                feed_home_urls.get(&item_row.feed_id).is_some_and(|h| h.contains(&canon_link));
            if repeats || matches_home {
                item_row.raw.is_shared_link = true;
            }
        }
        item_row.raw.fallback_author.clone_from(&parent_feed.author);
        item_row.raw.fallback_thumbnail_url.clone_from(&parent_feed.thumbnail_url);
        match map_antennapod_episode(&item_row.raw) {
            MappedAntennaPodEpisodeOutcome::Import(boxed) => {
                episodes.push((item_row.id, item_row.feed_id, *boxed));
            }
            MappedAntennaPodEpisodeOutcome::Skip { reason } => {
                episodes_skipped += 1;
                warnings.push(reason);
            }
        }
    }

    // Mark any episode whose final canonicalized URL still repeats across >1 mapped episode.
    let mut mapped_url_counts: HashMap<String, usize> = HashMap::new();
    for (_, _, mapped) in &episodes {
        *mapped_url_counts.entry(canonicalize_sync_url(&mapped.url)).or_insert(0) += 1;
    }
    for (_, _, mapped) in &mut episodes {
        if mapped_url_counts.get(&canonicalize_sync_url(&mapped.url)).copied().unwrap_or(0) > 1 {
            mapped.has_shared_url = true;
        }
    }

    PreparedAntennaPodImport {
        feeds,
        episodes,
        favorite_item_ids: backup.favorite_item_ids,
        queue_item_ids: backup.queue_item_ids,
        feeds_skipped,
        episodes_skipped,
        warnings,
    }
}

async fn find_existing_feed_in_conn(
    conn: &mut SqliteConnection,
    feed_url: &str,
) -> Result<Option<ExistingFeedRow>, sqlx::Error> {
    let nat_key = feed_natural_key(feed_url);
    let mut candidate_id: Option<String> =
        entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, "feed_url", &nat_key).await?;
    if candidate_id.is_none() {
        candidate_id = sqlx::query_scalar(
            "SELECT fs.collection_id
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.feed_url = ? AND e.merged_into_id IS NULL
             LIMIT 1",
        )
        .bind(feed_url)
        .fetch_optional(&mut *conn)
        .await?;
    }
    let Some(raw_id) = candidate_id else {
        return Ok(None);
    };
    let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await? else {
        return Ok(None);
    };
    sqlx::query_as(
        "SELECT fs.collection_id, fs.feed_title, fs.site_url, fs.language,
                e.summary, e.thumbnail_url,
                fs.auto_download_episodes, fs.custom_playback_speed,
                fs.skip_intro_secs, fs.skip_ending_secs, fs.skip_silence,
                fs.new_episodes_action, fs.include_filter, fs.exclude_filter,
                fs.min_duration_secs
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&canon_id)
    .fetch_optional(&mut *conn)
    .await
}

struct MappedEpisodeImportState {
    entry_id: String,
    finished_after: bool,
    inbox_after: InboxState,
    playable: bool,
}

fn collect_eligible_queue_ids(
    queue_item_ids: &[i64],
    ep_id_map: &HashMap<i64, MappedEpisodeImportState>,
) -> Vec<String> {
    let mut imported_queue_ids = Vec::new();
    let mut q_seen: HashSet<&str> = HashSet::new();
    for ap_item_id in queue_item_ids {
        if imported_queue_ids.len() >= MAX_ANTENNAPOD_QUEUE_ITEMS {
            break;
        }
        let Some(st) = ep_id_map.get(ap_item_id) else {
            continue;
        };
        if !st.finished_after
            && st.inbox_after != InboxState::Dismissed
            && st.playable
            && q_seen.insert(st.entry_id.as_str())
        {
            imported_queue_ids.push(st.entry_id.clone());
        }
    }
    imported_queue_ids
}

async fn find_existing_episode_id_in_conn(
    conn: &mut SqliteConnection,
    roche_feed_id: &str,
    feed_url: &str,
    ep: &MappedAntennaPodEpisode,
) -> Result<Option<String>, sqlx::Error> {
    let feed_guid_val =
        ep.guid.as_deref().and_then(|g| feed_guid_identifier_value(roche_feed_id, g));

    if let Some(ref fg_val) = feed_guid_val
        && let Some(raw_id) =
            entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, SCHEME_FEED_GUID, fg_val)
                .await?
        && let Some(live_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
    {
        return Ok(Some(live_id));
    }

    if !ep.has_shared_url {
        let det_id = deterministic_item_id(Some(feed_url), &ep.url);
        let canon_url = canonicalize_sync_url(&ep.url);
        let arxiv_id = extract_arxiv_id(&ep.url);
        if let Some(found) = entries_core::resolve_dedup_entry_id(
            &mut *conn,
            &det_id,
            &canon_url,
            arxiv_id.as_deref(),
        )
        .await?
            && !entries_core::entry_has_conflicting_feed_guid_in_tx(
                &mut *conn,
                &found,
                roche_feed_id,
                feed_guid_val.as_deref(),
            )
            .await?
        {
            return Ok(Some(found));
        }
    }

    if let Some(media_url) = ep.audio_url.as_deref().or(ep.video_url.as_deref()) {
        if let Some(raw_id) = sqlx::query_scalar::<_, String>(
            "SELECT em.entry_id
             FROM entry_media em
             JOIN entries e ON e.id = em.entry_id
             JOIN collection_entries ce ON ce.entry_id = em.entry_id
             WHERE ce.collection_id = ?
               AND em.remote_url = ?
               AND e.merged_into_id IS NULL
             LIMIT 1",
        )
        .bind(roche_feed_id)
        .bind(media_url)
        .fetch_optional(&mut *conn)
        .await?
            && let Some(live_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
            && !entries_core::entry_has_conflicting_feed_guid_in_tx(
                &mut *conn,
                &live_id,
                roche_feed_id,
                feed_guid_val.as_deref(),
            )
            .await?
        {
            return Ok(Some(live_id));
        }

        if !ep.has_shared_url && media_url != ep.url {
            let media_det_id = deterministic_item_id(Some(feed_url), media_url);
            let media_canon_url = canonicalize_sync_url(media_url);
            let media_arxiv_id = extract_arxiv_id(media_url);
            if let Some(found) = entries_core::resolve_dedup_entry_id(
                &mut *conn,
                &media_det_id,
                &media_canon_url,
                media_arxiv_id.as_deref(),
            )
            .await?
                && !entries_core::entry_has_conflicting_feed_guid_in_tx(
                    &mut *conn,
                    &found,
                    roche_feed_id,
                    feed_guid_val.as_deref(),
                )
                .await?
            {
                return Ok(Some(found));
            }
        }
    }

    Ok(None)
}

async fn choose_new_episode_id_in_conn(
    conn: &mut SqliteConnection,
    feed_url: &str,
    mapped: &MappedAntennaPodEpisode,
    reserved_ids: Option<&HashSet<String>>,
) -> Result<String, sqlx::Error> {
    let mut candidates = Vec::with_capacity(2);
    if !mapped.has_shared_url {
        candidates.push(deterministic_item_id(Some(feed_url), &mapped.url));
    }
    if let Some(guid) = mapped.guid.as_deref() {
        candidates.push(deterministic_feed_guid_item_id(feed_url, guid));
    }
    for cand in candidates {
        if reserved_ids.is_some_and(|set| set.contains(&cand)) {
            continue;
        }
        let exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
            .bind(&cand)
            .fetch_optional(&mut *conn)
            .await?;
        if exists.is_none() {
            return Ok(cand);
        }
    }
    Ok(uuid::Uuid::new_v4().to_string())
}

async fn load_existing_episode_snapshot_in_conn(
    conn: &mut SqliteConnection,
    entry_id: &str,
    roche_feed_id: &str,
) -> Result<Option<ExistingEpisodeSnapshot>, sqlx::Error> {
    sqlx::query_as(
        "SELECT e.summary, e.thumbnail_url, e.published_at, e.metadata_json,
                ec.content_html,
                es.inbox_state, es.read_at, es.progress, es.interaction_updated_at,
                EXISTS (
                    SELECT 1 FROM consumption_log cl
                    WHERE cl.entry_id = e.id AND cl.status = 'consumed'
                ) AS is_consumed,
                EXISTS (
                    SELECT 1 FROM collection_entries ce
                    WHERE ce.collection_id = ? AND ce.entry_id = e.id
                ) AS linked_to_feed,
                CASE
                    WHEN json_type(e.metadata_json, '$.chapters') = 'array'
                    THEN json_array_length(e.metadata_json, '$.chapters') > 0
                    ELSE 0
                END AS has_chapters
         FROM entries e
         LEFT JOIN entry_content ec ON ec.entry_id = e.id
         LEFT JOIN entry_state es ON es.entry_id = e.id
         WHERE e.id = ?",
    )
    .bind(roche_feed_id)
    .bind(entry_id)
    .fetch_optional(&mut *conn)
    .await
}

fn is_playable_mapped_episode(ep: &MappedAntennaPodEpisode) -> bool {
    ep.audio_url.as_deref().is_some_and(|u| !u.trim().is_empty())
        || ep.video_url.as_deref().is_some_and(|u| !u.trim().is_empty())
}

fn compute_monotonic_episode_state(
    snap: &ExistingEpisodeSnapshot,
    mapped: &MappedAntennaPodEpisode,
    now: DateTime<Utc>,
) -> (InboxState, Option<DateTime<Utc>>, f64, Option<DateTime<Utc>>, bool) {
    let cur_inbox = snap.inbox_state.unwrap_or(InboxState::None);
    let cur_progress = snap.progress.unwrap_or(0.0);
    let mapped_read_at = mapped.read_at_ms.and_then(epoch_ms_to_utc);
    let mapped_inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);

    let (next_inbox, next_read_at, next_progress) = if snap.is_consumed {
        // Never un-finish an already-consumed episode in Roche; keep feed episodes visible via Dismissed.
        let keep_inbox =
            if cur_inbox == InboxState::Unread { InboxState::Dismissed } else { cur_inbox };
        (keep_inbox, snap.read_at.or(mapped_read_at).or(Some(now)), cur_progress.max(1.0))
    } else if mapped.is_finished {
        // Promote unplayed/unread episode to finished while keeping it visible in feed views.
        let keep_inbox =
            if cur_inbox == InboxState::Unread { InboxState::Dismissed } else { cur_inbox };
        (keep_inbox, snap.read_at.or(mapped_read_at).or(Some(now)), 1.0)
    } else {
        // Monotonic progress; never re-open Dismissed/None entries back to Unread.
        let keep_inbox = snap.inbox_state.unwrap_or(mapped.inbox_state);
        (keep_inbox, snap.read_at, cur_progress.max(mapped.progress))
    };

    let next_inter_ts = match (snap.interaction_updated_at, mapped_inter_ts) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (Some(a), None) => Some(a),
        (None, Some(b)) => Some(b),
        (None, None) => None,
    };

    let state_changed = snap.inbox_state != Some(next_inbox)
        || snap.read_at != next_read_at
        || (next_progress - cur_progress).abs() > 1e-6
        || snap.interaction_updated_at != next_inter_ts;

    (next_inbox, next_read_at, next_progress, next_inter_ts, state_changed)
}

const fn needs_backfill<T>(existing: Option<&T>, incoming: Option<&T>) -> bool {
    existing.is_none() && incoming.is_some()
}

fn feed_backfill_would_change(
    existing: &ExistingFeedRow,
    mapped: &MappedAntennaPodFeed,
    settings_changed: bool,
) -> bool {
    let title_heal = is_placeholder_feed_title(existing.feed_title.as_deref(), &mapped.feed_url)
        && !is_placeholder_feed_title(Some(&mapped.title), &mapped.feed_url);
    settings_changed
        || title_heal
        || needs_backfill(existing.site_url.as_ref(), mapped.site_url.as_ref())
        || needs_backfill(existing.language.as_ref(), mapped.language.as_ref())
        || needs_backfill(existing.summary.as_ref(), mapped.description.as_ref())
        || needs_backfill(existing.thumbnail_url.as_ref(), mapped.thumbnail_url.as_ref())
}

/// Imports an `AntennaPod` SQLite `.db` backup into Roche.
///
/// When `dry_run` is `true`, performs ZERO writes to Roche's database and returns an exact preview
/// report against the current database state.
pub async fn import_antennapod_db(
    db: &Db,
    path: &Path,
    dry_run: bool,
) -> Result<AntennaPodImportReport, ImportAntennaPodError> {
    let now = now_utc();
    let backup = reader::read_antennapod_backup(path, now.timestamp_millis()).await?;
    let prepared = tokio::task::spawn_blocking(move || prepare_backup_sync(backup))
        .await
        .map_err(|e| ImportAntennaPodError::Join(e.to_string()))?;

    if dry_run {
        preview_antennapod_import(db, &prepared, now).await
    } else {
        commit_antennapod_import(db, &prepared, now).await
    }
}

struct PreviewVirtualEntry {
    snap: ExistingEpisodeSnapshot,
    guids: HashSet<String>,
    media_url: Option<String>,
    media_size: Option<i64>,
    media_dur: Option<i64>,
}

impl PreviewVirtualEntry {
    fn conflicts_with(&self, feed_id: &str, incoming_guid: Option<&str>) -> bool {
        if self.guids.is_empty() {
            return false;
        }
        incoming_guid.map_or_else(
            || {
                let prefix = format!("{feed_id}:");
                self.guids.iter().any(|g| !g.starts_with(&prefix))
            },
            |fg| self.guids.iter().any(|g| g != fg),
        )
    }

    fn media_would_backfill(&self, mapped: &MappedAntennaPodEpisode) -> bool {
        let raw_url = mapped.audio_url.as_deref().or(mapped.video_url.as_deref());
        let Some(url) = raw_url else {
            return false;
        };
        let clean_url = (!url.trim().is_empty()).then_some(url.trim());
        let clean_size = mapped.file_size.filter(|&n| n > 0);
        let clean_dur = mapped.duration_secs.filter(|&d| d > 0);
        if clean_url.is_none() && clean_size.is_none() && clean_dur.is_none() {
            return false;
        }
        (self.media_url.is_none() && clean_url.is_some())
            || (self.media_size.is_none() && clean_size.is_some())
            || (self.media_dur.is_none() && clean_dur.is_some())
    }
}

#[derive(Default)]
struct PreviewBatchOverlay {
    by_guid: HashMap<String, String>,
    by_canon_url: HashMap<String, String>,
    by_feed_media: HashMap<(String, String), String>,
    virtual_entries: HashMap<String, PreviewVirtualEntry>,
    reserved_new_ids: HashSet<String>,
}

impl PreviewBatchOverlay {
    fn find_in_batch(
        &self,
        roche_feed_id: &str,
        mapped: &MappedAntennaPodEpisode,
        feed_guid_val: Option<&str>,
    ) -> Option<String> {
        if let Some(fg) = feed_guid_val
            && let Some(id) = self.by_guid.get(fg)
        {
            return Some(id.clone());
        }
        if !mapped.has_shared_url {
            let canon_url = canonicalize_sync_url(&mapped.url);
            if let Some(id) = self.by_canon_url.get(&canon_url)
                && self
                    .virtual_entries
                    .get(id)
                    .is_none_or(|v| !v.conflicts_with(roche_feed_id, feed_guid_val))
            {
                return Some(id.clone());
            }
        }
        if let Some(media_url) = mapped.audio_url.as_deref().or(mapped.video_url.as_deref()) {
            if let Some(id) =
                self.by_feed_media.get(&(roche_feed_id.to_owned(), media_url.to_owned()))
                && self
                    .virtual_entries
                    .get(id)
                    .is_none_or(|v| !v.conflicts_with(roche_feed_id, feed_guid_val))
            {
                return Some(id.clone());
            }
            if !mapped.has_shared_url && media_url != mapped.url {
                let media_canon = canonicalize_sync_url(media_url);
                if let Some(id) = self.by_canon_url.get(&media_canon)
                    && self
                        .virtual_entries
                        .get(id)
                        .is_none_or(|v| !v.conflicts_with(roche_feed_id, feed_guid_val))
                {
                    return Some(id.clone());
                }
            }
        }
        None
    }

    fn register_new(
        &mut self,
        entry_id: &str,
        roche_feed_id: &str,
        mapped: &MappedAntennaPodEpisode,
        feed_guid_val: Option<&str>,
        now: DateTime<Utc>,
    ) {
        self.reserved_new_ids.insert(entry_id.to_owned());
        let mut guids = HashSet::new();
        if let Some(fg) = feed_guid_val {
            self.by_guid.insert(fg.to_owned(), entry_id.to_owned());
            guids.insert(fg.to_owned());
        }
        if !mapped.has_shared_url {
            self.by_canon_url
                .entry(canonicalize_sync_url(&mapped.url))
                .or_insert_with(|| entry_id.to_owned());
        }
        let media_url = mapped
            .audio_url
            .clone()
            .or_else(|| mapped.video_url.clone())
            .filter(|u| !u.trim().is_empty());
        if let Some(ref mu) = media_url {
            self.by_feed_media
                .entry((roche_feed_id.to_owned(), mu.clone()))
                .or_insert_with(|| entry_id.to_owned());
        }
        let read_at = mapped
            .read_at_ms
            .and_then(epoch_ms_to_utc)
            .or_else(|| mapped.is_finished.then_some(now));
        let inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);
        self.virtual_entries.insert(
            entry_id.to_owned(),
            PreviewVirtualEntry {
                snap: ExistingEpisodeSnapshot {
                    summary: mapped.summary.clone(),
                    thumbnail_url: mapped.thumbnail_url.clone(),
                    published_at: mapped.published_at_ms.and_then(epoch_ms_to_utc),
                    metadata_json: mapped.metadata_json.clone(),
                    content_html: mapped.content_html.clone(),
                    inbox_state: Some(mapped.inbox_state),
                    read_at,
                    progress: Some(mapped.progress),
                    interaction_updated_at: inter_ts,
                    is_consumed: mapped.is_finished,
                    linked_to_feed: true,
                    has_chapters: !mapped.podcast_meta.chapters.is_empty(),
                },
                guids,
                media_url,
                media_size: mapped.file_size.filter(|&n| n > 0),
                media_dur: mapped.duration_secs.filter(|&d| d > 0),
            },
        );
    }
}

#[allow(clippy::too_many_lines)]
async fn preview_antennapod_import(
    db: &Db,
    prepared: &PreparedAntennaPodImport,
    now: DateTime<Utc>,
) -> Result<AntennaPodImportReport, ImportAntennaPodError> {
    let mut report = AntennaPodImportReport {
        dry_run: true,
        feeds_skipped: prepared.feeds_skipped,
        episodes_skipped: prepared.episodes_skipped,
        ..AntennaPodImportReport::default()
    };
    for w in &prepared.warnings {
        report.push_warning(w.clone());
    }

    let mut tx = db.begin_read().await?;

    let mut feed_map: HashMap<i64, (String, String)> = HashMap::new(); // ap_feed_id -> (roche_feed_id, feed_url)
    let mut seen_new_feed_urls: HashMap<String, String> = HashMap::new(); // feed_natural_key -> det_id
    for (ap_feed_id, mapped) in &prepared.feeds {
        if let Some(existing) = find_existing_feed_in_conn(tx.conn(), &mapped.feed_url).await? {
            report.feeds_matched += 1;
            let (_, settings_changed) = merge_antennapod_feed_settings(
                &existing.podcast_settings(),
                &mapped.podcast_settings,
            );
            if feed_backfill_would_change(&existing, mapped, settings_changed) {
                report.feeds_updated += 1;
            }
            feed_map.insert(*ap_feed_id, (existing.collection_id, mapped.feed_url.clone()));
        } else {
            let nat_key = feed_natural_key(&mapped.feed_url);
            if let Some(existing_det_id) = seen_new_feed_urls.get(&nat_key) {
                report.feeds_matched += 1;
                feed_map.insert(*ap_feed_id, (existing_det_id.clone(), mapped.feed_url.clone()));
            } else {
                report.feeds_created += 1;
                let det_id = deterministic_feed_id(&mapped.feed_url);
                seen_new_feed_urls.insert(nat_key, det_id.clone());
                feed_map.insert(*ap_feed_id, (det_id, mapped.feed_url.clone()));
            }
        }
    }

    let mut ep_id_map: HashMap<i64, MappedEpisodeImportState> = HashMap::new();
    let mut overlay = PreviewBatchOverlay::default();
    let mut newly_finished_ids: HashSet<String> = HashSet::new();

    for (ap_item_id, ap_feed_id, mapped) in &prepared.episodes {
        let Some((roche_feed_id, feed_url)) = feed_map.get(ap_feed_id) else {
            continue;
        };
        let playable = is_playable_mapped_episode(mapped);
        let feed_guid_val =
            mapped.guid.as_deref().and_then(|g| feed_guid_identifier_value(roche_feed_id, g));

        let existing_id =
            find_existing_episode_id_in_conn(tx.conn(), roche_feed_id, feed_url, mapped)
                .await?
                .or_else(|| overlay.find_in_batch(roche_feed_id, mapped, feed_guid_val.as_deref()));

        if let Some(existing_id) = existing_id {
            if !overlay.virtual_entries.contains_key(&existing_id)
                && let Some(snap) =
                    load_existing_episode_snapshot_in_conn(tx.conn(), &existing_id, roche_feed_id)
                        .await?
            {
                let guids: HashSet<String> = sqlx::query_scalar(
                    "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?",
                )
                .bind(&existing_id)
                .bind(SCHEME_FEED_GUID)
                .fetch_all(tx.conn())
                .await?
                .into_iter()
                .collect();
                let enc_id = if mapped.audio_url.is_some() {
                    Some(deterministic_enclosure_media_id(&existing_id))
                } else if mapped.video_url.is_some() {
                    Some(deterministic_video_enclosure_media_id(&existing_id))
                } else {
                    None
                };
                let (media_url, media_size, media_dur) = if let Some(ref eid) = enc_id {
                    sqlx::query_as::<_, (Option<String>, Option<i64>, Option<i64>)>(
                        "SELECT remote_url, file_size, duration FROM entry_media WHERE id = ?",
                    )
                    .bind(eid)
                    .fetch_optional(tx.conn())
                    .await?
                    .unwrap_or((None, None, None))
                } else {
                    (None, None, None)
                };
                overlay.virtual_entries.insert(
                    existing_id.clone(),
                    PreviewVirtualEntry { snap, guids, media_url, media_size, media_dur },
                );
            }

            if let Some(virt) = overlay.virtual_entries.get_mut(&existing_id) {
                let (next_inbox, next_read_at, next_progress, next_inter_ts, state_changed) =
                    compute_monotonic_episode_state(&virt.snap, mapped, now);
                let next_meta = backfill_podcast_metadata_json_with_progress(
                    &virt.snap.metadata_json,
                    &mapped.podcast_meta,
                    mapped.played_duration_ms,
                    None,
                );
                let meta_changed = next_meta.is_some();
                let media_changed = virt.media_would_backfill(mapped);
                let guid_changed = if let Some(ref fg) = feed_guid_val {
                    if virt.guids.contains(fg) || overlay.by_guid.contains_key(fg) {
                        false
                    } else {
                        let existing_fg: Option<String> = sqlx::query_scalar(
                            "SELECT entry_id FROM entry_identifiers WHERE scheme = ? AND value = ? LIMIT 1",
                        )
                        .bind(SCHEME_FEED_GUID)
                        .bind(fg)
                        .fetch_optional(tx.conn())
                        .await?;
                        existing_fg.is_none()
                    }
                } else {
                    false
                };
                let finished_newly = mapped.is_finished && !virt.snap.is_consumed;
                let entry_changed = !virt.snap.linked_to_feed
                    || guid_changed
                    || media_changed
                    || finished_newly
                    || (virt.snap.summary.is_none() && mapped.summary.is_some())
                    || (virt.snap.thumbnail_url.is_none() && mapped.thumbnail_url.is_some())
                    || (virt.snap.published_at.is_none() && mapped.published_at_ms.is_some())
                    || (virt.snap.content_html.is_none() && mapped.content_html.is_some());
                if state_changed || meta_changed || entry_changed {
                    report.episodes_updated += 1;
                }
                if !virt.snap.has_chapters && !mapped.podcast_meta.chapters.is_empty() {
                    report.chapters_imported += mapped.podcast_meta.chapters.len();
                    virt.snap.has_chapters = true;
                }
                if finished_newly {
                    report.finished_logged += 1;
                    newly_finished_ids.insert(existing_id.clone());
                }

                // Advance virtual snapshot so any duplicate row later in the same backup sees post-update state
                virt.snap.linked_to_feed = true;
                if let Some(m) = next_meta {
                    virt.snap.metadata_json = m;
                }
                if virt.snap.summary.is_none() {
                    virt.snap.summary.clone_from(&mapped.summary);
                }
                if virt.snap.thumbnail_url.is_none() {
                    virt.snap.thumbnail_url.clone_from(&mapped.thumbnail_url);
                }
                if virt.snap.published_at.is_none() {
                    virt.snap.published_at = mapped.published_at_ms.and_then(epoch_ms_to_utc);
                }
                if virt.snap.content_html.is_none() {
                    virt.snap.content_html.clone_from(&mapped.content_html);
                }
                virt.snap.inbox_state = Some(next_inbox);
                virt.snap.read_at = next_read_at;
                virt.snap.progress = Some(next_progress);
                virt.snap.interaction_updated_at = next_inter_ts;
                let finished_after = virt.snap.is_consumed || mapped.is_finished;
                virt.snap.is_consumed = finished_after;
                if media_changed {
                    if virt.media_url.is_none() {
                        virt.media_url =
                            mapped.audio_url.clone().or_else(|| mapped.video_url.clone());
                    }
                    if virt.media_size.is_none() {
                        virt.media_size = mapped.file_size.filter(|&n| n > 0);
                    }
                    if virt.media_dur.is_none() {
                        virt.media_dur = mapped.duration_secs.filter(|&d| d > 0);
                    }
                }
                if guid_changed && let Some(ref fg) = feed_guid_val {
                    virt.guids.insert(fg.clone());
                    overlay.by_guid.insert(fg.clone(), existing_id.clone());
                }

                ep_id_map.insert(
                    *ap_item_id,
                    MappedEpisodeImportState {
                        entry_id: existing_id,
                        finished_after,
                        inbox_after: next_inbox,
                        playable,
                    },
                );
            }
        } else {
            let det_id = choose_new_episode_id_in_conn(
                tx.conn(),
                feed_url,
                mapped,
                Some(&overlay.reserved_new_ids),
            )
            .await?;
            report.episodes_created += 1;
            report.chapters_imported += mapped.podcast_meta.chapters.len();
            if mapped.is_finished {
                report.finished_logged += 1;
            }
            overlay.register_new(&det_id, roche_feed_id, mapped, feed_guid_val.as_deref(), now);
            ep_id_map.insert(
                *ap_item_id,
                MappedEpisodeImportState {
                    entry_id: det_id,
                    finished_after: mapped.is_finished,
                    inbox_after: mapped.inbox_state,
                    playable,
                },
            );
        }
    }

    let mut fav_seen: HashSet<String> = HashSet::new();
    for ap_item_id in &prepared.favorite_item_ids {
        let Some(st) = ep_id_map.get(ap_item_id) else {
            continue;
        };
        if !fav_seen.insert(st.entry_id.clone()) {
            continue;
        }
        let already_starred: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
        )
        .bind(STARRED_COLLECTION_ID)
        .bind(&st.entry_id)
        .fetch_optional(tx.conn())
        .await?;
        if already_starred.is_none() {
            report.favorites_added += 1;
        }
    }

    let imported_queue_ids = collect_eligible_queue_ids(&prepared.queue_item_ids, &ep_id_map);
    let existing_queue_ids: Vec<String> = load_audio_queue_entry_ids_in_conn(tx.conn())
        .await?
        .into_iter()
        .filter(|id| !newly_finished_ids.contains(id))
        .collect();
    report.queue_items_restored =
        count_antennapod_queue_changes(&imported_queue_ids, &existing_queue_ids);

    tx.commit().await?;
    Ok(report)
}

#[allow(clippy::too_many_lines)]
async fn commit_antennapod_import(
    db: &Db,
    prepared: &PreparedAntennaPodImport,
    now: DateTime<Utc>,
) -> Result<AntennaPodImportReport, ImportAntennaPodError> {
    let mut report = AntennaPodImportReport {
        dry_run: false,
        feeds_skipped: prepared.feeds_skipped,
        episodes_skipped: prepared.episodes_skipped,
        ..AntennaPodImportReport::default()
    };
    for w in &prepared.warnings {
        report.push_warning(w.clone());
    }

    let mut tx = db.begin_write().await?;

    // 1. Create or backfill feeds
    let mut feed_map: HashMap<i64, (String, String)> = HashMap::new();
    for (ap_feed_id, mapped) in &prepared.feeds {
        if let Some(existing) = find_existing_feed_in_conn(tx.conn(), &mapped.feed_url).await? {
            report.feeds_matched += 1;
            let (merged_settings, settings_changed) = merge_antennapod_feed_settings(
                &existing.podcast_settings(),
                &mapped.podcast_settings,
            );
            if feed_backfill_would_change(&existing, mapped, settings_changed) {
                update_existing_feed_in_tx(&mut tx, &existing, mapped, &merged_settings, now)
                    .await?;
                report.feeds_updated += 1;
            }
            feed_map.insert(*ap_feed_id, (existing.collection_id, mapped.feed_url.clone()));
        } else {
            let raw_det_id = deterministic_feed_id(&mapped.feed_url);
            let nat_key = feed_natural_key(&mapped.feed_url);
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &raw_det_id).await?;
            let det_id_taken: Option<i64> =
                sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
                    .bind(&raw_det_id)
                    .fetch_optional(tx.conn())
                    .await?;
            let feed_id =
                if det_id_taken.is_some() { uuid::Uuid::new_v4().to_string() } else { raw_det_id };
            FeedRepo::insert_feed_in_tx(
                &mut tx,
                &NewFeedRow {
                    id: &feed_id,
                    feed_url: &mapped.feed_url,
                    site_url: mapped.site_url.as_deref(),
                    feed_type: FeedType::Podcast,
                    title: Some(&mapped.title),
                    description: mapped.description.as_deref(),
                    thumbnail_url: mapped.thumbnail_url.as_deref(),
                    language: mapped.language.as_deref(),
                    poll_interval: 30,
                    is_active: mapped.is_active,
                    include_shorts: false,
                    fetch_full_content: false,
                    show_in_inbox: mapped.show_in_inbox,
                    podcast_settings: mapped.podcast_settings.clone(),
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
            report.feeds_created += 1;
            feed_map.insert(*ap_feed_id, (feed_id, mapped.feed_url.clone()));
        }
    }

    // 2. Create or monotonically update episodes
    let mut ep_id_map: HashMap<i64, MappedEpisodeImportState> = HashMap::new();
    for (ap_item_id, ap_feed_id, mapped) in &prepared.episodes {
        let Some((roche_feed_id, feed_url)) = feed_map.get(ap_feed_id) else {
            continue;
        };
        let playable = is_playable_mapped_episode(mapped);
        let (roche_id, finished_after, inbox_after) =
            upsert_episode_in_tx(&mut tx, roche_feed_id, feed_url, mapped, now, &mut report)
                .await?;
        ep_id_map.insert(
            *ap_item_id,
            MappedEpisodeImportState { entry_id: roche_id, finished_after, inbox_after, playable },
        );
    }

    // 3. Favorites (additive)
    let mut fav_seen: HashSet<String> = HashSet::new();
    for ap_item_id in &prepared.favorite_item_ids {
        let Some(st) = ep_id_map.get(ap_item_id) else {
            continue;
        };
        if !fav_seen.insert(st.entry_id.clone()) {
            continue;
        }
        let already_starred: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
        )
        .bind(STARRED_COLLECTION_ID)
        .bind(&st.entry_id)
        .fetch_optional(tx.conn())
        .await?;
        if already_starred.is_none() {
            set_favorite_membership_in_tx(&mut tx, &st.entry_id, true, now).await?;
            report.favorites_added += 1;
        }
    }

    // 4. Up Next queue restoration (ordered, filtered, merged with existing Roche Up Next)
    let imported_queue_ids = collect_eligible_queue_ids(&prepared.queue_item_ids, &ep_id_map);
    let existing_queue_ids = load_audio_queue_entry_ids_in_conn(tx.conn()).await?;
    let queue_changes = count_antennapod_queue_changes(&imported_queue_ids, &existing_queue_ids);
    report.queue_items_restored = queue_changes;
    if queue_changes > 0 {
        let merged_order = merge_antennapod_queue_order(&imported_queue_ids, &existing_queue_ids);
        replace_audio_queue_order_in_tx(&mut tx, &merged_order, now).await?;
    }

    tx.commit().await?;
    Ok(report)
}

async fn update_existing_feed_in_tx(
    tx: &mut WriteTx<'_>,
    existing: &ExistingFeedRow,
    mapped: &MappedAntennaPodFeed,
    merged_settings: &PodcastFeedSettings,
    now: DateTime<Utc>,
) -> Result<(), sqlx::Error> {
    let heal_title = is_placeholder_feed_title(existing.feed_title.as_deref(), &mapped.feed_url)
        && !is_placeholder_feed_title(Some(&mapped.title), &mapped.feed_url);
    let next_title = heal_title.then_some(mapped.title.as_str());
    let feed_hlc = tx.next_hlc().await?;
    sqlx::query(
        "UPDATE feed_sources
         SET feed_title = COALESCE(?, feed_title),
             site_url = COALESCE(site_url, ?),
             language = COALESCE(language, ?),
             auto_download_episodes = ?,
             custom_playback_speed = ?,
             skip_intro_secs = ?,
             skip_ending_secs = ?,
             skip_silence = ?,
             new_episodes_action = ?,
             include_filter = ?,
             exclude_filter = ?,
             min_duration_secs = ?,
             hlc = ?
         WHERE collection_id = ?",
    )
    .bind(next_title)
    .bind(mapped.site_url.as_deref())
    .bind(mapped.language.as_deref())
    .bind(merged_settings.auto_download_episodes)
    .bind(merged_settings.custom_playback_speed)
    .bind(merged_settings.skip_intro_secs)
    .bind(merged_settings.skip_ending_secs)
    .bind(merged_settings.skip_silence)
    .bind(merged_settings.new_episodes_action)
    .bind(&merged_settings.include_filter)
    .bind(&merged_settings.exclude_filter)
    .bind(merged_settings.min_duration_secs)
    .bind(&feed_hlc)
    .bind(&existing.collection_id)
    .execute(tx.conn())
    .await?;

    if heal_title
        || (existing.summary.is_none() && mapped.description.is_some())
        || (existing.thumbnail_url.is_none() && mapped.thumbnail_url.is_some())
    {
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET title = COALESCE(?, title),
                 summary = COALESCE(summary, ?),
                 thumbnail_url = COALESCE(thumbnail_url, ?),
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(next_title)
        .bind(mapped.description.as_deref())
        .bind(mapped.thumbnail_url.as_deref())
        .bind(now)
        .bind(&entry_hlc)
        .bind(&existing.collection_id)
        .execute(tx.conn())
        .await?;
    }
    Ok(())
}

#[allow(clippy::too_many_lines)]
async fn upsert_episode_in_tx(
    tx: &mut WriteTx<'_>,
    roche_feed_id: &str,
    feed_url: &str,
    mapped: &MappedAntennaPodEpisode,
    now: DateTime<Utc>,
    report: &mut AntennaPodImportReport,
) -> Result<(String, bool, InboxState), ImportAntennaPodError> {
    let feed_guid_val =
        mapped.guid.as_deref().and_then(|g| feed_guid_identifier_value(roche_feed_id, g));
    let published_at = mapped.published_at_ms.and_then(epoch_ms_to_utc);
    let canon_url = canonicalize_sync_url(&mapped.url);
    let arxiv_id = extract_arxiv_id(&mapped.url);

    if let Some(existing_id) =
        find_existing_episode_id_in_conn(tx.conn(), roche_feed_id, feed_url, mapped).await?
    {
        let Some(snap) =
            load_existing_episode_snapshot_in_conn(tx.conn(), &existing_id, roche_feed_id).await?
        else {
            return Ok((existing_id, mapped.is_finished, mapped.inbox_state));
        };

        let mut changed = false;
        let mut entry_hlc_touched = false;
        let mut owned_subtable_changed = false;

        if let Some(ref fg) = feed_guid_val {
            let fg_changed = entries_core::upsert_entry_identifier_changed_in_tx(
                tx.conn(),
                &existing_id,
                SCHEME_FEED_GUID,
                fg,
            )
            .await?;
            changed |= fg_changed;
            owned_subtable_changed |= fg_changed;
        }
        if !snap.linked_to_feed {
            let ce_key = collection_entry_natural_key(roche_feed_id, &existing_id);
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &ce_key)
                .await?;
            let ce_hlc = tx.next_hlc().await?;
            sqlx::query(
                "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES (?, ?, ?, ?)",
            )
            .bind(roche_feed_id)
            .bind(&existing_id)
            .bind(now)
            .bind(&ce_hlc)
            .execute(tx.conn())
            .await?;
            changed = true;
        }

        let next_meta = backfill_podcast_metadata_json_with_progress(
            &snap.metadata_json,
            &mapped.podcast_meta,
            mapped.played_duration_ms,
            None,
        );
        if next_meta.is_some()
            || (snap.summary.is_none() && mapped.summary.is_some())
            || (snap.thumbnail_url.is_none() && mapped.thumbnail_url.is_some())
            || (snap.published_at.is_none() && published_at.is_some())
        {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET summary = COALESCE(summary, ?),
                     thumbnail_url = COALESCE(thumbnail_url, ?),
                     published_at = COALESCE(published_at, ?),
                     release_year = COALESCE(release_year, ?),
                     metadata_json = COALESCE(?, metadata_json),
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(mapped.summary.as_deref())
            .bind(mapped.thumbnail_url.as_deref())
            .bind(published_at)
            .bind(published_at.map(|dt| dt.year()))
            .bind(next_meta.as_deref())
            .bind(now)
            .bind(&entry_hlc)
            .bind(&existing_id)
            .execute(tx.conn())
            .await?;
            changed = true;
            entry_hlc_touched = true;
        }
        if !snap.has_chapters && !mapped.podcast_meta.chapters.is_empty() {
            report.chapters_imported += mapped.podcast_meta.chapters.len();
        }

        if snap.content_html.is_none() && mapped.content_html.is_some() {
            sqlx::query(
                "INSERT INTO entry_content (entry_id, content_html, content_type)
                 VALUES (?, ?, ?)
                 ON CONFLICT(entry_id) DO UPDATE SET
                     content_html = COALESCE(entry_content.content_html, excluded.content_html)",
            )
            .bind(&existing_id)
            .bind(mapped.content_html.as_deref())
            .bind(mapped.content_type)
            .execute(tx.conn())
            .await?;
            changed = true;
            owned_subtable_changed = true;
        }

        if upsert_episode_media_in_tx(tx.conn(), &existing_id, mapped, now).await? {
            changed = true;
            owned_subtable_changed = true;
        }

        let (next_inbox, next_read_at, next_progress, next_inter_ts, state_changed) =
            compute_monotonic_episode_state(&snap, mapped, now);
        if state_changed {
            entries_core::upsert_entry_state_in_tx(
                tx,
                &EntryStateUpsert {
                    entry_id: &existing_id,
                    inbox_state: next_inbox,
                    read_at: next_read_at,
                    progress: next_progress,
                    interaction_updated_at: next_inter_ts,
                    updated_at: now,
                },
            )
            .await?;
            if !owned_subtable_changed && !entry_hlc_touched {
                entries_core::touch_entry_sync_seq_in_tx(tx.conn(), &existing_id, now).await?;
            }
            changed = true;
        }

        if owned_subtable_changed && !entry_hlc_touched {
            entries_core::touch_entry_with_hlc_in_tx(tx, &existing_id, now).await?;
        }

        if mapped.is_finished {
            let fin_ts = mapped.read_at_ms.and_then(epoch_ms_to_utc).unwrap_or(now);
            let _ = CatalogRepo::ensure_auto_consumed_with_parents_in_tx(
                tx,
                &existing_id,
                None,
                fin_ts,
                now,
            )
            .await?;
            if !snap.is_consumed {
                report.finished_logged += 1;
                changed = true;
            }
        }

        if changed {
            report.episodes_updated += 1;
        }
        return Ok((existing_id, snap.is_consumed || mapped.is_finished, next_inbox));
    }

    // Brand-new episode
    let det_id = choose_new_episode_id_in_conn(tx.conn(), feed_url, mapped, None).await?;
    if !mapped.has_shared_url {
        let scoped_key = item_natural_key(Some(feed_url), &mapped.url);
        let unscoped_key = item_natural_key(None, &mapped.url);
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Item, &scoped_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Item, &unscoped_key).await?;
    }
    let ce_key = collection_entry_natural_key(roche_feed_id, &det_id);
    SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &ce_key).await?;

    let creators_json =
        crate::db::serialize_creators_json(&mapped.creators).unwrap_or_else(|| "[]".to_owned());
    let inserted = entries_core::insert_entry_row_or_ignore_in_tx(
        tx,
        &EntryInsertParams {
            creators_json: &creators_json,
            url: Some(&mapped.url),
            published_at,
            release_year: published_at.map(|dt| dt.year()),
            summary: mapped.summary.as_deref(),
            thumbnail_url: mapped.thumbnail_url.as_deref(),
            metadata_json: &mapped.metadata_json,
            ..EntryInsertParams::minimal(
                &det_id,
                EntryKind::PodcastEpisode,
                &mapped.title,
                now,
                now,
            )
        },
    )
    .await?;

    if inserted {
        entries_core::insert_entry_content_in_tx(
            tx.conn(),
            &det_id,
            mapped.content_html.as_deref(),
            mapped.content_type,
        )
        .await?;

        let read_at = mapped
            .read_at_ms
            .and_then(epoch_ms_to_utc)
            .or_else(|| mapped.is_finished.then_some(now));
        let inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);
        entries_core::upsert_entry_state_in_tx(
            tx,
            &EntryStateUpsert {
                entry_id: &det_id,
                inbox_state: mapped.inbox_state,
                read_at,
                progress: mapped.progress,
                interaction_updated_at: inter_ts,
                updated_at: now,
            },
        )
        .await?;

        if !mapped.has_shared_url {
            entries_core::upsert_url_and_arxiv_identifiers_in_tx(
                tx.conn(),
                &det_id,
                &canon_url,
                arxiv_id.as_deref(),
            )
            .await?;
        }
        if let Some(ref fg) = feed_guid_val {
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), &det_id, SCHEME_FEED_GUID, fg)
                .await?;
        }

        let _ = upsert_episode_media_in_tx(tx.conn(), &det_id, mapped, now).await?;

        let ce_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(roche_feed_id)
        .bind(&det_id)
        .bind(now)
        .bind(&ce_hlc)
        .execute(tx.conn())
        .await?;

        if mapped.is_finished {
            let fin_ts = read_at.unwrap_or(now);
            let _ = CatalogRepo::ensure_auto_consumed_with_parents_in_tx(
                tx, &det_id, None, fin_ts, now,
            )
            .await?;
            report.finished_logged += 1;
        }

        report.episodes_created += 1;
        report.chapters_imported += mapped.podcast_meta.chapters.len();
    }

    Ok((det_id, mapped.is_finished, mapped.inbox_state))
}

async fn episode_media_would_backfill_in_conn(
    conn: &mut SqliteConnection,
    entry_id: &str,
    mapped: &MappedAntennaPodEpisode,
) -> Result<bool, sqlx::Error> {
    let (enc_id, raw_url) = if let Some(url) = mapped.audio_url.as_deref() {
        (deterministic_enclosure_media_id(entry_id), url)
    } else if let Some(url) = mapped.video_url.as_deref() {
        (deterministic_video_enclosure_media_id(entry_id), url)
    } else {
        return Ok(false);
    };
    let clean_url = (!raw_url.trim().is_empty()).then_some(raw_url.trim());
    let clean_size = mapped.file_size.filter(|&n| n > 0);
    let clean_dur = mapped.duration_secs.filter(|&d| d > 0);
    if clean_url.is_none() && clean_size.is_none() && clean_dur.is_none() {
        return Ok(false);
    }
    let existing: Option<(Option<String>, Option<i64>, Option<i64>)> =
        sqlx::query_as("SELECT remote_url, file_size, duration FROM entry_media WHERE id = ?")
            .bind(&enc_id)
            .fetch_optional(&mut *conn)
            .await?;
    Ok(existing.is_none_or(|(old_url, old_size, old_dur)| {
        (old_url.is_none() && clean_url.is_some())
            || (old_size.is_none() && clean_size.is_some())
            || (old_dur.is_none() && clean_dur.is_some())
    }))
}

async fn upsert_episode_media_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    mapped: &MappedAntennaPodEpisode,
    now: DateTime<Utc>,
) -> Result<bool, sqlx::Error> {
    if !episode_media_would_backfill_in_conn(&mut *conn, entry_id, mapped).await? {
        return Ok(false);
    }
    if mapped.audio_url.is_some() {
        MediaRepo::upsert_audio_enclosure_with_size_in_tx(
            conn,
            entry_id,
            mapped.audio_url.as_deref(),
            mapped.file_size,
            mapped.duration_secs,
            now,
        )
        .await?;
        Ok(true)
    } else if mapped.video_url.is_some() {
        MediaRepo::upsert_video_enclosure_in_tx(
            conn,
            entry_id,
            mapped.video_url.as_deref(),
            mapped.file_size,
            mapped.duration_secs,
            now,
        )
        .await?;
        Ok(true)
    } else {
        Ok(false)
    }
}
