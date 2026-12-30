use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    domain::{
        ContentType, EntryKind, FeedType, InboxState, NewEpisodesAction, PodcastFeedSettings,
        VolumeBoost,
    },
    feeds::{
        AntennaPodImportReport, MAX_ANTENNAPOD_QUEUE_ITEMS, MappedAntennaPodEpisode,
        MappedAntennaPodFeed, backfill_podcast_metadata_json_with_progress,
        count_antennapod_queue_changes, is_placeholder_feed_title, merge_antennapod_feed_settings,
        merge_antennapod_queue_order,
    },
    identity::{
        SCHEME_FEED_GUID, STARRED_COLLECTION_ID, canonicalize_sync_url,
        collection_entry_natural_key, deterministic_enclosure_media_id,
        deterministic_feed_guid_item_id, deterministic_feed_id, deterministic_item_id,
        deterministic_video_enclosure_media_id, feed_guid_identifier_value, feed_natural_key,
        item_natural_key,
    },
};
use sqlx::SqliteConnection;

use super::{
    ActivityEntityType, CatalogRepo, Db, DbResult, FeedRepo, MediaRepo, NewFeedRow, SyncRepo,
    WriteTx,
    entries_core::{self, EntryInsertParams, EntryStateUpsert},
    load_audio_queue_entry_ids_in_conn,
    media::{EnclosureKind, EnclosureSpec},
    replace_audio_queue_order_in_tx, set_favorite_membership_in_tx,
};
use crate::util::media_urls::extract_arxiv_id;

/// Pre-parsed and URL-validated `AntennaPod` backup payload ready to be applied atomically to
/// Roche's SQLite tables inside a single write transaction.
pub struct PreparedAntennaPodImport {
    pub feeds: Vec<(i64, MappedAntennaPodFeed)>,
    pub episodes: Vec<(i64, i64, MappedAntennaPodEpisode)>, // (ap_item_id, ap_feed_id, mapped)
    pub favorite_item_ids: Vec<i64>,
    pub queue_item_ids: Vec<i64>,
    pub feeds_skipped: usize,
    pub episodes_skipped: usize,
    pub warnings: Vec<String>,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedRow {
    collection_id: String,
    source_type: FeedType,
    entry_kind: EntryKind,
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
    volume_boost: Option<VolumeBoost>,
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
            volume_boost: self.volume_boost,
            new_episodes_action: self.new_episodes_action,
            include_filter: self.include_filter.clone(),
            exclude_filter: self.exclude_filter.clone(),
            min_duration_secs: self.min_duration_secs,
        }
    }
}

#[derive(sqlx::FromRow)]
struct ExistingEpisodeSnapshot {
    kind: EntryKind,
    content_type: Option<ContentType>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    published_at: Option<UtcDateTime>,
    metadata_json: String,
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    inbox_state: Option<InboxState>,
    read_at: Option<UtcDateTime>,
    progress: Option<f64>,
    interaction_updated_at: Option<UtcDateTime>,
    is_consumed: bool,
    linked_to_feed: bool,
    has_chapters: bool,
}

struct MappedEpisodeImportState {
    entry_id: String,
    finished_after: bool,
    inbox_after: InboxState,
    playable: bool,
}

fn epoch_ms_to_utc(ms: i64) -> Option<UtcDateTime> {
    UtcDateTime::from_unix_millis(ms)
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

fn is_playable_mapped_episode(ep: &MappedAntennaPodEpisode) -> bool {
    ep.audio_url.as_deref().is_some_and(|u| !u.trim().is_empty())
        || ep.video_url.as_deref().is_some_and(|u| !u.trim().is_empty())
}

fn compute_monotonic_episode_state(
    snap: &ExistingEpisodeSnapshot,
    mapped: &MappedAntennaPodEpisode,
    now: UtcDateTime,
) -> (InboxState, Option<UtcDateTime>, f64, Option<UtcDateTime>, bool) {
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
    let promote_rss = existing.source_type == FeedType::Rss;
    let align_podcast_kind =
        existing.source_type == FeedType::Podcast && existing.entry_kind != EntryKind::Podcast;
    let title_heal = is_placeholder_feed_title(existing.feed_title.as_deref(), &mapped.feed_url)
        && !is_placeholder_feed_title(Some(&mapped.title), &mapped.feed_url);
    promote_rss
        || align_podcast_kind
        || settings_changed
        || title_heal
        || needs_backfill(existing.site_url.as_ref(), mapped.site_url.as_ref())
        || needs_backfill(existing.language.as_ref(), mapped.language.as_ref())
        || needs_backfill(existing.summary.as_ref(), mapped.description.as_ref())
        || needs_backfill(existing.thumbnail_url.as_ref(), mapped.thumbnail_url.as_ref())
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
        "SELECT fs.collection_id, fs.source_type, e.kind AS entry_kind,
                fs.feed_title, fs.site_url, fs.language,
                e.summary, e.thumbnail_url,
                fs.auto_download_episodes, fs.custom_playback_speed,
                fs.skip_intro_secs, fs.skip_ending_secs, fs.skip_silence, fs.volume_boost,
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
) -> Result<(String, bool), sqlx::Error> {
    if !mapped.has_shared_url {
        let cand = deterministic_item_id(Some(feed_url), &mapped.url);
        let exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
            .bind(&cand)
            .fetch_optional(&mut *conn)
            .await?;
        if exists.is_none() {
            return Ok((cand, false));
        }
    }
    if let Some(guid) = mapped.guid.as_deref() {
        let cand = deterministic_feed_guid_item_id(feed_url, guid);
        let exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ? LIMIT 1")
            .bind(&cand)
            .fetch_optional(&mut *conn)
            .await?;
        if exists.is_none() {
            return Ok((cand, true));
        }
    }
    Ok((uuid::Uuid::new_v4().to_string(), true))
}

async fn load_existing_episode_snapshot_in_conn(
    conn: &mut SqliteConnection,
    entry_id: &str,
    roche_feed_id: &str,
) -> Result<Option<ExistingEpisodeSnapshot>, sqlx::Error> {
    sqlx::query_as(
        "SELECT e.kind, ec.content_type, e.summary, e.thumbnail_url, e.published_at, e.metadata_json,
                COALESCE(ec.content_html_zstd, ec.content_html) AS content_html,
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

async fn update_existing_feed_in_tx(
    tx: &mut WriteTx<'_>,
    existing: &ExistingFeedRow,
    mapped: &MappedAntennaPodFeed,
    merged_settings: &PodcastFeedSettings,
    now: UtcDateTime,
) -> Result<(), sqlx::Error> {
    let promote_rss = existing.source_type == FeedType::Rss;
    let align_podcast_kind = promote_rss
        || (existing.source_type == FeedType::Podcast && existing.entry_kind != EntryKind::Podcast);
    let target_source_type = if promote_rss { FeedType::Podcast } else { existing.source_type };
    let heal_title = is_placeholder_feed_title(existing.feed_title.as_deref(), &mapped.feed_url)
        && !is_placeholder_feed_title(Some(&mapped.title), &mapped.feed_url);
    let next_title = heal_title.then_some(mapped.title.as_str());
    let feed_hlc = tx.next_hlc().await?;
    sqlx::query(
        "UPDATE feed_sources
         SET source_type = ?,
             fetch_full_content = CASE WHEN ? THEN 0 ELSE fetch_full_content END,
             feed_title = COALESCE(?, feed_title),
             site_url = COALESCE(site_url, ?),
             language = COALESCE(language, ?),
             auto_download_episodes = ?,
             custom_playback_speed = ?,
             skip_intro_secs = ?,
             skip_ending_secs = ?,
             skip_silence = ?,
             volume_boost = ?,
             new_episodes_action = ?,
             include_filter = ?,
             exclude_filter = ?,
             min_duration_secs = ?,
             hlc = ?
         WHERE collection_id = ?",
    )
    .bind(target_source_type)
    .bind(promote_rss)
    .bind(next_title)
    .bind(mapped.site_url.as_deref())
    .bind(mapped.language.as_deref())
    .bind(merged_settings.auto_download_episodes)
    .bind(merged_settings.custom_playback_speed)
    .bind(merged_settings.skip_intro_secs)
    .bind(merged_settings.skip_ending_secs)
    .bind(merged_settings.skip_silence)
    .bind(merged_settings.volume_boost)
    .bind(merged_settings.new_episodes_action)
    .bind(&merged_settings.include_filter)
    .bind(&merged_settings.exclude_filter)
    .bind(merged_settings.min_duration_secs)
    .bind(&feed_hlc)
    .bind(&existing.collection_id)
    .execute(tx.conn())
    .await?;

    if align_podcast_kind
        || heal_title
        || (existing.summary.is_none() && mapped.description.is_some())
        || (existing.thumbnail_url.is_none() && mapped.thumbnail_url.is_some())
    {
        let entry_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET kind = CASE WHEN ? THEN ? ELSE kind END,
                 title = COALESCE(?, title),
                 summary = COALESCE(summary, ?),
                 thumbnail_url = COALESCE(thumbnail_url, ?),
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(align_podcast_kind)
        .bind(EntryKind::Podcast)
        .bind(next_title)
        .bind(mapped.description.as_deref())
        .bind(mapped.thumbnail_url.as_deref())
        .bind(now)
        .bind(&entry_hlc)
        .bind(&existing.collection_id)
        .execute(tx.conn())
        .await?;
    }
    if promote_rss {
        let _ = FeedRepo::reclassify_feed_items_for_type_change_in_tx(
            tx,
            &existing.collection_id,
            FeedType::Podcast,
            now,
        )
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
    now: UtcDateTime,
    report: &mut AntennaPodImportReport,
) -> DbResult<(String, bool, InboxState)> {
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

        let has_media = mapped.audio_url.is_some() || mapped.video_url.is_some();
        let promote_episode_kind =
            has_media && matches!(snap.kind, EntryKind::Article | EntryKind::Video);
        let target_episode_ct = if mapped.audio_url.is_some() {
            Some(ContentType::Audio)
        } else if mapped.video_url.is_some() {
            Some(ContentType::Video)
        } else {
            None
        };

        let next_meta = backfill_podcast_metadata_json_with_progress(
            &snap.metadata_json,
            &mapped.podcast_meta,
            mapped.played_duration_ms,
            None,
        );
        if promote_episode_kind
            || next_meta.is_some()
            || (snap.summary.is_none() && mapped.summary.is_some())
            || (snap.thumbnail_url.is_none() && mapped.thumbnail_url.is_some())
            || (snap.published_at.is_none() && published_at.is_some())
        {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET kind = CASE WHEN ? THEN ? ELSE kind END,
                     summary = COALESCE(summary, ?),
                     thumbnail_url = COALESCE(thumbnail_url, ?),
                     published_at = COALESCE(published_at, ?),
                     release_year = COALESCE(release_year, ?),
                     metadata_json = COALESCE(?, metadata_json),
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(promote_episode_kind)
            .bind(EntryKind::PodcastEpisode)
            .bind(mapped.summary.as_deref())
            .bind(mapped.thumbnail_url.as_deref())
            .bind(published_at)
            .bind(published_at.map(UtcDateTime::year))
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

        let mut current_ct = snap.content_type;
        if snap.content_html.is_none() && mapped.content_html.is_some() {
            crate::db::content_codec::upsert_encoded_entry_content_if_empty_in_tx(
                tx.conn(),
                &existing_id,
                mapped.content_html.as_deref(),
                mapped.content_type,
                false,
            )
            .await?;
            if current_ct.is_none() {
                current_ct = Some(mapped.content_type);
            }
            changed = true;
            owned_subtable_changed = true;
        }
        if let Some(target_ct) = target_episode_ct
            && current_ct != Some(target_ct)
        {
            if current_ct.is_some() {
                sqlx::query("UPDATE entry_content SET content_type = ? WHERE entry_id = ?")
                    .bind(target_ct)
                    .bind(&existing_id)
                    .execute(tx.conn())
                    .await?;
            } else {
                entries_core::insert_entry_content_in_tx(tx.conn(), &existing_id, None, target_ct)
                    .await?;
            }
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
    let (det_id, omit_url_identity) =
        choose_new_episode_id_in_conn(tx.conn(), feed_url, mapped).await?;
    if !omit_url_identity {
        let scoped_key = item_natural_key(Some(feed_url), &mapped.url);
        let unscoped_key = item_natural_key(None, &mapped.url);
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Item, &scoped_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Item, &unscoped_key).await?;
    }
    let ce_key = collection_entry_natural_key(roche_feed_id, &det_id);
    SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &ce_key).await?;

    let creators_json =
        super::serialize_creators_json(&mapped.creators).unwrap_or_else(|| "[]".to_owned());
    let inserted = entries_core::insert_entry_row_or_ignore_in_tx(
        tx,
        &EntryInsertParams {
            creators_json: &creators_json,
            url: Some(&mapped.url),
            skip_url_match_key: omit_url_identity,
            published_at,
            release_year: published_at.map(UtcDateTime::year),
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

        if !omit_url_identity {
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
    now: UtcDateTime,
) -> Result<bool, sqlx::Error> {
    if !episode_media_would_backfill_in_conn(&mut *conn, entry_id, mapped).await? {
        return Ok(false);
    }
    let (kind, remote_url) = if let Some(url) = mapped.audio_url.as_deref() {
        (EnclosureKind::Audio, Some(url))
    } else if let Some(url) = mapped.video_url.as_deref() {
        (EnclosureKind::Video, Some(url))
    } else {
        return Ok(false);
    };
    MediaRepo::upsert_enclosure_media_in_tx(
        conn,
        &EnclosureSpec {
            entry_id,
            kind,
            remote_url,
            file_size: mapped.file_size,
            duration: mapped.duration_secs,
            created_at: now,
        },
        false,
    )
    .await?;
    Ok(true)
}

/// Applies a prepared `AntennaPod` import batch inside a single write transaction.
///
/// When `dry_run` is `true`, executes the exact import SQL path and rolls the transaction back
/// cleanly without committing or advancing `sync_clock`.
#[allow(clippy::too_many_lines)]
pub async fn apply_antennapod_import(
    db: &Db,
    prepared: &PreparedAntennaPodImport,
    now: UtcDateTime,
    dry_run: bool,
) -> DbResult<AntennaPodImportReport> {
    let mut report = AntennaPodImportReport {
        dry_run,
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

    if dry_run {
        tx.rollback().await?;
    } else {
        tx.commit().await?;
    }
    Ok(report)
}
