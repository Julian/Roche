use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    crdt::{
        FEED_SETTING_FEED_TITLE, FEED_SETTING_FEED_TYPE, extract_user_edited_feed_settings,
        is_entry_user_edited,
    },
    domain::{ContentType, EntryKind, FeedType, InboxState, PodcastFeedSettings},
    feeds::{
        AntennaPodImportReport, MAX_ANTENNAPOD_QUEUE_ITEMS, MappedAntennaPodEpisode,
        MappedAntennaPodFeed, antennapod_has_conflicting_feed_guid,
        backfill_podcast_metadata_json_with_progress, count_antennapod_queue_changes,
        extract_podcast_metadata_from_json_str, is_placeholder_feed_title,
        merge_antennapod_feed_settings_with_protected, merge_antennapod_queue_order,
    },
    hlc::HlcTimestamp,
    identity::{
        SCHEME_FEED_GUID, STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, canonicalize_sync_url,
        collection_entry_natural_key, deterministic_auto_consumption_log_id,
        deterministic_enclosure_media_id, deterministic_feed_guid_item_id, deterministic_feed_id,
        deterministic_item_id, deterministic_video_enclosure_media_id, feed_guid_identifier_value,
        feed_natural_key, item_natural_key,
    },
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    ActivityEntityType, CatalogRepo, Db, DbResult, FeedRepo, MediaRepo, NewFeedRow, SimulcastRepo,
    SyncRepo, WriteTx,
    audio_queue::push_audio_queue_eligibility_where_sql,
    entries_core::{self, EntryInsertParams, EntryStateUpsert, IS_GROUP_CONSUMED_SQL_I},
    feeds::PodcastFeedSettingsColumns,
    load_audio_queue_entry_ids_in_conn,
    media::{EnclosureKind, EnclosureSpec},
    replace_audio_queue_order_in_tx, set_favorite_membership_in_tx,
};
use crate::util::media_urls::extract_arxiv_id;

/// Single pre-parsed `AntennaPod` episode enriched with deterministic fallback GUID and shared
/// media URL detection for atomic import.
pub struct PreparedAntennaPodEpisode {
    pub ap_item_id: i64,
    pub ap_feed_id: i64,
    pub mapped: MappedAntennaPodEpisode,
    pub fallback_guid: Option<String>,
    pub has_shared_media_url: bool,
}

/// Pre-parsed and URL-validated `AntennaPod` backup payload ready to be applied atomically to
/// Roche's SQLite tables inside a single write transaction.
pub struct PreparedAntennaPodImport {
    pub feeds: Vec<(i64, MappedAntennaPodFeed)>,
    pub episodes: Vec<PreparedAntennaPodEpisode>,
    pub favorite_item_ids: Vec<i64>,
    pub queue_item_ids: Vec<i64>,
    pub feeds_skipped: usize,
    pub episodes_skipped: usize,
    pub warnings: Vec<String>,
}

#[derive(sqlx::FromRow)]
struct ExistingFeedRow {
    collection_id: String,
    feed_url: String,
    source_type: FeedType,
    is_active: bool,
    entry_kind: EntryKind,
    entry_title: String,
    entry_metadata_json: String,
    feed_title: Option<String>,
    site_url: Option<String>,
    language: Option<String>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    #[sqlx(flatten)]
    settings: PodcastFeedSettingsColumns,
}

#[derive(sqlx::FromRow)]
#[expect(clippy::struct_excessive_bools)]
struct ExistingEpisodeSnapshot {
    kind: EntryKind,
    url: Option<String>,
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
    has_audio_media: bool,
    has_played_duration: bool,
}

#[derive(Default, Clone, Copy)]
struct UnfinishSuppression {
    suppress_until_ms: Option<i64>,
    has_live_non_consumed_auto_log: bool,
}

#[expect(clippy::struct_excessive_bools)]
struct FeedUpdatePlan {
    promote_rss: bool,
    align_podcast_kind: bool,
    effective_feed_type: FeedType,
    heal_title: bool,
    backfill_summary: bool,
    backfill_thumb: bool,
    settings_changed: bool,
    merged_settings: PodcastFeedSettings,
}

impl FeedUpdatePlan {
    fn compute(existing: &ExistingFeedRow, mapped: &MappedAntennaPodFeed) -> Self {
        let protected_fields = extract_user_edited_feed_settings(&existing.entry_metadata_json);
        let entry_user_edited = is_entry_user_edited(&existing.entry_metadata_json);
        let is_protected = |field: &str| protected_fields.iter().any(|f| f == field);

        let feed_type_protected = is_protected(FEED_SETTING_FEED_TYPE);
        let promote_rss = existing.source_type == FeedType::Rss && !feed_type_protected;
        let effective_feed_type =
            if promote_rss { FeedType::Podcast } else { existing.source_type };
        let align_podcast_kind = promote_rss
            || (existing.source_type == FeedType::Podcast
                && existing.entry_kind != EntryKind::Podcast);

        let existing_settings = existing.settings.to_sanitized();
        let (merged_settings, settings_changed) = if effective_feed_type == FeedType::Podcast {
            merge_antennapod_feed_settings_with_protected(
                &existing_settings,
                &mapped.podcast_settings,
                &protected_fields,
                existing.is_active,
            )
        } else {
            (existing_settings, false)
        };

        let heal_title = !entry_user_edited
            && !is_protected(FEED_SETTING_FEED_TITLE)
            && is_placeholder_feed_title(existing.feed_title.as_deref(), &existing.feed_url)
            && is_placeholder_feed_title(Some(&existing.entry_title), &existing.feed_url)
            && !is_placeholder_feed_title(Some(&mapped.title), &existing.feed_url);
        let backfill_summary = !entry_user_edited
            && needs_backfill(existing.summary.as_ref(), mapped.description.as_ref());
        let backfill_thumb = !entry_user_edited
            && needs_backfill(existing.thumbnail_url.as_ref(), mapped.thumbnail_url.as_ref());

        Self {
            promote_rss,
            align_podcast_kind,
            effective_feed_type,
            heal_title,
            backfill_summary,
            backfill_thumb,
            settings_changed,
            merged_settings,
        }
    }

    const fn feed_source_changed(
        &self,
        existing: &ExistingFeedRow,
        mapped: &MappedAntennaPodFeed,
    ) -> bool {
        self.promote_rss
            || self.settings_changed
            || self.heal_title
            || needs_backfill(existing.site_url.as_ref(), mapped.site_url.as_ref())
            || needs_backfill(existing.language.as_ref(), mapped.language.as_ref())
    }

    const fn would_change(
        &self,
        existing: &ExistingFeedRow,
        mapped: &MappedAntennaPodFeed,
    ) -> bool {
        self.feed_source_changed(existing, mapped)
            || self.align_podcast_kind
            || self.backfill_summary
            || self.backfill_thumb
    }
}

struct FeedMediaUrlIndex {
    by_feed: HashMap<String, HashMap<String, Vec<String>>>,
}

impl FeedMediaUrlIndex {
    fn new() -> Self {
        Self { by_feed: HashMap::new() }
    }

    async fn ensure_feed_loaded(
        &mut self,
        conn: &mut SqliteConnection,
        roche_feed_id: &str,
    ) -> Result<(), sqlx::Error> {
        if self.by_feed.contains_key(roche_feed_id) {
            return Ok(());
        }
        let rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT em.entry_id, em.remote_url
             FROM entry_media em
             JOIN entries e ON e.id = em.entry_id
             JOIN collection_entries ce ON ce.entry_id = em.entry_id
             WHERE ce.collection_id = ?
               AND em.remote_url IS NOT NULL
               AND TRIM(em.remote_url) != ''
               AND e.merged_into_id IS NULL
             ORDER BY em.created_at ASC, em.entry_id ASC",
        )
        .bind(roche_feed_id)
        .fetch_all(&mut *conn)
        .await?;
        let mut map: HashMap<String, Vec<String>> = HashMap::new();
        for (entry_id, remote_url) in rows {
            Self::index_url(&mut map, &remote_url, &entry_id);
        }
        self.by_feed.insert(roche_feed_id.to_owned(), map);
        Ok(())
    }

    fn index_url(map: &mut HashMap<String, Vec<String>>, raw_url: &str, entry_id: &str) {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            return;
        }
        let canon = canonicalize_sync_url(trimmed);
        if !canon.is_empty() {
            let bucket = map.entry(canon).or_default();
            if !bucket.iter().any(|existing| existing == entry_id) {
                bucket.push(entry_id.to_owned());
            }
        }
    }

    async fn find_candidates(
        &mut self,
        conn: &mut SqliteConnection,
        roche_feed_id: &str,
        media_url: &str,
    ) -> Result<Vec<String>, sqlx::Error> {
        self.ensure_feed_loaded(conn, roche_feed_id).await?;
        let canon = canonicalize_sync_url(media_url);
        Ok(self.by_feed.get(roche_feed_id).and_then(|m| m.get(&canon)).cloned().unwrap_or_default())
    }

    fn record_media(&mut self, roche_feed_id: &str, entry_id: &str, media_url: &str) {
        let Some(map) = self.by_feed.get_mut(roche_feed_id) else {
            return;
        };
        Self::index_url(map, media_url, entry_id);
    }
}

fn epoch_ms_to_utc(ms: i64) -> Option<UtcDateTime> {
    UtcDateTime::from_unix_millis(ms)
}

async fn has_collection_entry_tombstone_in_conn(
    conn: &mut SqliteConnection,
    collection_id: &str,
    entry_id: &str,
) -> Result<bool, sqlx::Error> {
    let nat_key = collection_entry_natural_key(collection_id, entry_id);
    let found: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones
         WHERE entity_type = 'collection_entry' AND natural_key = ?
         LIMIT 1",
    )
    .bind(&nat_key)
    .fetch_optional(&mut *conn)
    .await?;
    Ok(found.is_some())
}

fn bump_max_ms(slot: &mut Option<i64>, b: i64) {
    *slot = Some(slot.map_or(b, |cur| cur.max(b)));
}

async fn find_unfinish_suppression_in_conn(
    conn: &mut SqliteConnection,
    entry_id: &str,
) -> Result<UnfinishSuppression, sqlx::Error> {
    let mut group_ids = vec![entry_id.to_owned()];
    group_ids.extend(SimulcastRepo::list_linked_entry_ids_in_tx(&mut *conn, entry_id).await?);

    let mut out = UnfinishSuppression::default();
    for gid in &group_ids {
        let auto_log_id = deterministic_auto_consumption_log_id(gid);
        let tomb_row: Option<(UtcDateTime, String)> = sqlx::query_as(
            "SELECT deleted_at, hlc FROM sync_tombstones
             WHERE entity_type = 'consumption_log' AND natural_key = ?
             LIMIT 1",
        )
        .bind(&auto_log_id)
        .fetch_optional(&mut *conn)
        .await?;
        if let Some((deleted_at, hlc)) = tomb_row {
            let deleted_ms = deleted_at.timestamp_millis();
            let tomb_ms = HlcTimestamp::parse(&hlc)
                .map_or(deleted_ms, |parsed| deleted_ms.max(parsed.wall_ms));
            bump_max_ms(&mut out.suppress_until_ms, tomb_ms);
        }

        let live_auto_row: Option<(UtcDateTime, UtcDateTime, String)> = sqlx::query_as(
            "SELECT ts, created_at, hlc FROM consumption_log
             WHERE id = ? AND status != 'consumed'
             LIMIT 1",
        )
        .bind(&auto_log_id)
        .fetch_optional(&mut *conn)
        .await?;
        if let Some((ts, created_at, hlc)) = live_auto_row {
            if gid == entry_id {
                out.has_live_non_consumed_auto_log = true;
            }
            let base_ms = ts.timestamp_millis().max(created_at.timestamp_millis());
            let row_ms =
                HlcTimestamp::parse(&hlc).map_or(base_ms, |parsed| base_ms.max(parsed.wall_ms));
            bump_max_ms(&mut out.suppress_until_ms, row_ms);
        }

        let abandoned_rows: Vec<(UtcDateTime, UtcDateTime, String)> = sqlx::query_as(
            "SELECT ts, created_at, hlc FROM consumption_log
             WHERE entry_id = ? AND status = 'abandoned'",
        )
        .bind(gid)
        .fetch_all(&mut *conn)
        .await?;
        for (ts, created_at, hlc) in abandoned_rows {
            let base_ms = ts.timestamp_millis().max(created_at.timestamp_millis());
            let row_ms =
                HlcTimestamp::parse(&hlc).map_or(base_ms, |parsed| base_ms.max(parsed.wall_ms));
            bump_max_ms(&mut out.suppress_until_ms, row_ms);
        }
    }
    Ok(out)
}

async fn load_eligible_audio_queue_ids_in_conn(
    conn: &mut SqliteConnection,
    candidate_ids: &[String],
) -> Result<HashSet<String>, sqlx::Error> {
    if candidate_ids.is_empty() {
        return Ok(HashSet::new());
    }
    let mut eligible = HashSet::new();
    for chunk in candidate_ids.chunks(500) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.id
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             WHERE i.id IN (",
        );
        let mut sep = qb.separated(", ");
        for id in chunk {
            sep.push_bind(id);
        }
        qb.push(")");
        push_audio_queue_eligibility_where_sql(&mut qb);
        let rows: Vec<String> = qb.build_query_scalar().fetch_all(&mut *conn).await?;
        eligible.extend(rows);
    }
    Ok(eligible)
}

fn is_roche_rewound_unfinished(
    snap: &ExistingEpisodeSnapshot,
    mapped: &MappedAntennaPodEpisode,
) -> bool {
    let cur_progress = snap.progress.unwrap_or(0.0);
    let has_prior_playback =
        cur_progress > 0.0 || snap.read_at.is_some() || snap.has_played_duration;
    let mapped_inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);
    has_prior_playback
        && snap
            .interaction_updated_at
            .is_some_and(|ex_ts| mapped_inter_ts.is_none_or(|inc_ts| inc_ts <= ex_ts))
}

fn compute_monotonic_episode_state(
    snap: &ExistingEpisodeSnapshot,
    mapped: &MappedAntennaPodEpisode,
    allow_finish: bool,
    suppress_progress: bool,
    roche_rewound: bool,
    now: UtcDateTime,
) -> (InboxState, Option<UtcDateTime>, f64, Option<UtcDateTime>, bool) {
    let cur_inbox = snap.inbox_state.unwrap_or(InboxState::None);
    let cur_progress = snap.progress.unwrap_or(0.0);
    if suppress_progress || (snap.is_consumed && !mapped.is_finished && snap.inbox_state.is_some())
    {
        return (cur_inbox, snap.read_at, cur_progress, snap.interaction_updated_at, false);
    }

    let mapped_read_at = mapped.read_at_ms.and_then(epoch_ms_to_utc);
    let mapped_inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);

    let (next_inbox, next_read_at, next_progress) = if snap.is_consumed {
        // Never un-finish an already-consumed episode in Roche; keep feed episodes visible via Dismissed.
        let keep_inbox = match snap.inbox_state {
            None | Some(InboxState::Unread) => InboxState::Dismissed,
            Some(other) => other,
        };
        (keep_inbox, snap.read_at.or(mapped_read_at).or(Some(now)), cur_progress.max(1.0))
    } else if allow_finish {
        // Promote unplayed/unread or stateless catalog episode to finished while keeping it visible in feed views.
        let keep_inbox = match snap.inbox_state {
            None | Some(InboxState::Unread) => InboxState::Dismissed,
            Some(other) => other,
        };
        (keep_inbox, snap.read_at.or(mapped_read_at).or(Some(now)), 1.0)
    } else {
        // Monotonic progress; never re-open Dismissed/None entries back to Unread, and respect
        // newer Roche rewinds/restarts on episodes with prior playback history.
        let keep_inbox = snap.inbox_state.unwrap_or(mapped.inbox_state);
        let next_prog =
            if roche_rewound { cur_progress } else { cur_progress.max(mapped.progress) };
        (keep_inbox, snap.read_at, next_prog)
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

async fn load_feed_row_by_id_in_conn(
    conn: &mut SqliteConnection,
    collection_id: &str,
) -> Result<Option<ExistingFeedRow>, sqlx::Error> {
    sqlx::query_as(
        "SELECT fs.collection_id, fs.feed_url, fs.source_type, fs.is_active,
                e.kind AS entry_kind, e.title AS entry_title,
                e.metadata_json AS entry_metadata_json,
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
    .bind(collection_id)
    .fetch_optional(&mut *conn)
    .await
}

async fn find_existing_feed_in_conn(
    conn: &mut SqliteConnection,
    feed_url: &str,
) -> Result<Option<ExistingFeedRow>, sqlx::Error> {
    let nat_key = feed_natural_key(feed_url);
    if let Some(raw_id) =
        entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, "feed_url", &nat_key).await?
        && let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
        && let Some(row) = load_feed_row_by_id_in_conn(&mut *conn, &canon_id).await?
    {
        return Ok(Some(row));
    }
    let fallback_id: Option<String> = sqlx::query_scalar(
        "SELECT fs.collection_id
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.feed_url = ? AND e.merged_into_id IS NULL
         LIMIT 1",
    )
    .bind(feed_url)
    .fetch_optional(&mut *conn)
    .await?;
    let Some(raw_id) = fallback_id else {
        return Ok(None);
    };
    let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await? else {
        return Ok(None);
    };
    load_feed_row_by_id_in_conn(&mut *conn, &canon_id).await
}

async fn antennapod_entry_has_conflicting_feed_guid_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    roche_feed_id: &str,
    real_feed_guid: Option<&str>,
    fallback_feed_guid: Option<&str>,
) -> Result<bool, sqlx::Error> {
    let existing_guids: Vec<String> =
        sqlx::query_scalar("SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = ?")
            .bind(entry_id)
            .bind(SCHEME_FEED_GUID)
            .fetch_all(&mut *conn)
            .await?;
    Ok(antennapod_has_conflicting_feed_guid(
        &existing_guids,
        roche_feed_id,
        real_feed_guid,
        fallback_feed_guid,
    ))
}

async fn find_non_conflicting_by_url_in_conn(
    conn: &mut SqliteConnection,
    roche_feed_id: &str,
    feed_url: &str,
    url: &str,
    real_feed_guid: Option<&str>,
    fallback_feed_guid: Option<&str>,
) -> Result<Option<String>, sqlx::Error> {
    let det_id = deterministic_item_id(Some(feed_url), url);
    if let Some(live_det_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &det_id).await?
        && entries_core::is_live_non_container_entry_in_tx(&mut *conn, &live_det_id).await?
        && !antennapod_entry_has_conflicting_feed_guid_in_tx(
            &mut *conn,
            &live_det_id,
            roche_feed_id,
            real_feed_guid,
            fallback_feed_guid,
        )
        .await?
    {
        return Ok(Some(live_det_id));
    }

    let canon_url = canonicalize_sync_url(url);
    let arxiv_id = extract_arxiv_id(url);
    entries_core::resolve_non_conflicting_dedup_entry_id_in_tx(
        &mut *conn,
        "",
        &canon_url,
        arxiv_id.as_deref(),
        roche_feed_id,
        real_feed_guid,
        fallback_feed_guid,
    )
    .await
}

async fn find_existing_episode_id_in_conn(
    conn: &mut SqliteConnection,
    roche_feed_id: &str,
    feed_url: &str,
    prep: &PreparedAntennaPodEpisode,
    media_index: &mut FeedMediaUrlIndex,
) -> Result<Option<String>, sqlx::Error> {
    let ep = &prep.mapped;
    let real_fg_val = ep.guid.as_deref().and_then(|g| feed_guid_identifier_value(roche_feed_id, g));
    let fallback_fg_val =
        prep.fallback_guid.as_deref().and_then(|g| feed_guid_identifier_value(roche_feed_id, g));

    if let Some(ref fg_val) = real_fg_val
        && let Some(raw_id) =
            entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, SCHEME_FEED_GUID, fg_val)
                .await?
        && let Some(live_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
    {
        return Ok(Some(live_id));
    }

    if real_fg_val.is_none()
        && let Some(ref ffg_val) = fallback_fg_val
    {
        if let Some(raw_id) =
            entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, SCHEME_FEED_GUID, ffg_val)
                .await?
            && let Some(live_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
        {
            return Ok(Some(live_id));
        }
        if let Some(fb_raw) = prep.fallback_guid.as_deref() {
            let fb_det_id = deterministic_feed_guid_item_id(feed_url, fb_raw);
            if let Some(live_id) =
                CatalogRepo::follow_merged_id_in_tx(&mut *conn, &fb_det_id).await?
                && entries_core::is_live_non_container_entry_in_tx(&mut *conn, &live_id).await?
                && !antennapod_entry_has_conflicting_feed_guid_in_tx(
                    &mut *conn,
                    &live_id,
                    roche_feed_id,
                    None,
                    Some(ffg_val),
                )
                .await?
            {
                return Ok(Some(live_id));
            }
        }
    }

    if !ep.has_shared_url
        && let Some(found) = find_non_conflicting_by_url_in_conn(
            &mut *conn,
            roche_feed_id,
            feed_url,
            &ep.url,
            real_fg_val.as_deref(),
            fallback_fg_val.as_deref(),
        )
        .await?
    {
        return Ok(Some(found));
    }

    if !prep.has_shared_media_url
        && let Some(media_url) = ep.audio_url.as_deref().or(ep.video_url.as_deref())
    {
        let media_candidates =
            media_index.find_candidates(&mut *conn, roche_feed_id, media_url).await?;
        for raw_id in media_candidates {
            if let Some(live_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
                && !antennapod_entry_has_conflicting_feed_guid_in_tx(
                    &mut *conn,
                    &live_id,
                    roche_feed_id,
                    real_fg_val.as_deref(),
                    fallback_fg_val.as_deref(),
                )
                .await?
            {
                return Ok(Some(live_id));
            }
        }

        if !ep.has_shared_url
            && media_url != ep.url
            && let Some(found) = find_non_conflicting_by_url_in_conn(
                &mut *conn,
                roche_feed_id,
                feed_url,
                media_url,
                real_fg_val.as_deref(),
                fallback_fg_val.as_deref(),
            )
            .await?
        {
            return Ok(Some(found));
        }
    }

    Ok(None)
}

async fn choose_new_episode_id_in_conn(
    conn: &mut SqliteConnection,
    feed_url: &str,
    prep: &PreparedAntennaPodEpisode,
) -> Result<(String, bool), sqlx::Error> {
    let mapped = &prep.mapped;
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
    if let Some(fallback_guid) = prep.fallback_guid.as_deref() {
        let cand = deterministic_feed_guid_item_id(feed_url, fallback_guid);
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

async fn clear_item_url_tombstones_in_tx(
    conn: &mut SqliteConnection,
    feed_url: &str,
    mapped_url: &str,
    existing_url: Option<&str>,
    clear_mapped_url: bool,
) -> Result<(), sqlx::Error> {
    let mapped_canon = canonicalize_sync_url(mapped_url);
    if clear_mapped_url && !mapped_url.trim().is_empty() {
        let scoped_key = item_natural_key(Some(feed_url), mapped_url);
        let unscoped_key = item_natural_key(None, mapped_url);
        SyncRepo::clear_tombstone(&mut *conn, ActivityEntityType::Item, &scoped_key).await?;
        SyncRepo::clear_tombstone(&mut *conn, ActivityEntityType::Item, &unscoped_key).await?;
    }
    if let Some(ex_url) = existing_url.map(str::trim).filter(|s| !s.is_empty())
        && canonicalize_sync_url(ex_url) != mapped_canon
    {
        let scoped_key = item_natural_key(Some(feed_url), ex_url);
        let unscoped_key = item_natural_key(None, ex_url);
        SyncRepo::clear_tombstone(&mut *conn, ActivityEntityType::Item, &scoped_key).await?;
        SyncRepo::clear_tombstone(&mut *conn, ActivityEntityType::Item, &unscoped_key).await?;
    }
    Ok(())
}

async fn load_existing_episode_snapshot_in_conn(
    conn: &mut SqliteConnection,
    entry_id: &str,
    roche_feed_id: &str,
) -> Result<Option<ExistingEpisodeSnapshot>, sqlx::Error> {
    let mut qb = QueryBuilder::<Sqlite>::new(
        "SELECT i.kind, i.url, ec.content_type, i.summary, i.thumbnail_url, i.published_at, i.metadata_json,
                COALESCE(ec.content_html_zstd, ec.content_html) AS content_html,
                es.inbox_state, es.read_at, es.progress, es.interaction_updated_at, ",
    );
    qb.push(IS_GROUP_CONSUMED_SQL_I)
        .push(
            " AS is_consumed,
                EXISTS (
                    SELECT 1 FROM collection_entries ce
                    WHERE ce.collection_id = ",
        )
        .push_bind(roche_feed_id)
        .push(
            " AND ce.entry_id = i.id
                ) AS linked_to_feed,
                CASE
                    WHEN json_type(i.metadata_json, '$.chapters') = 'array'
                    THEN json_array_length(i.metadata_json, '$.chapters') > 0
                    ELSE 0
                END AS has_chapters,
                EXISTS (
                    SELECT 1 FROM entry_media em_a
                    WHERE em_a.entry_id = i.id
                      AND em_a.media_type = 'audio'
                      AND (em_a.remote_url IS NOT NULL OR em_a.local_path IS NOT NULL)
                ) AS has_audio_media,
                COALESCE(CAST(json_extract(i.metadata_json, '$.played_duration_ms') AS INTEGER), 0) > 0
                    AS has_played_duration
         FROM entries i
         LEFT JOIN entry_content ec ON ec.entry_id = i.id
         LEFT JOIN entry_state es ON es.entry_id = i.id
         WHERE i.id = ",
        )
        .push_bind(entry_id);
    qb.build_query_as().fetch_optional(&mut *conn).await
}

async fn update_existing_feed_in_tx(
    tx: &mut WriteTx<'_>,
    existing: &ExistingFeedRow,
    mapped: &MappedAntennaPodFeed,
    plan: &FeedUpdatePlan,
    now: UtcDateTime,
) -> Result<(), sqlx::Error> {
    let next_title = plan.heal_title.then_some(mapped.title.as_str());
    if plan.feed_source_changed(existing, mapped) {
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
        .bind(plan.effective_feed_type)
        .bind(plan.promote_rss)
        .bind(next_title)
        .bind(mapped.site_url.as_deref())
        .bind(mapped.language.as_deref())
        .bind(plan.merged_settings.auto_download_episodes)
        .bind(plan.merged_settings.custom_playback_speed)
        .bind(plan.merged_settings.skip_intro_secs)
        .bind(plan.merged_settings.skip_ending_secs)
        .bind(plan.merged_settings.skip_silence)
        .bind(plan.merged_settings.volume_boost)
        .bind(plan.merged_settings.new_episodes_action)
        .bind(&plan.merged_settings.include_filter)
        .bind(&plan.merged_settings.exclude_filter)
        .bind(plan.merged_settings.min_duration_secs)
        .bind(&feed_hlc)
        .bind(&existing.collection_id)
        .execute(tx.conn())
        .await?;
    }

    if plan.align_podcast_kind || plan.heal_title || plan.backfill_summary || plan.backfill_thumb {
        let entry_hlc = tx.next_hlc().await?;
        let next_summary = plan.backfill_summary.then_some(mapped.description.as_deref()).flatten();
        let next_thumb = plan.backfill_thumb.then_some(mapped.thumbnail_url.as_deref()).flatten();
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
        .bind(plan.align_podcast_kind)
        .bind(EntryKind::Podcast)
        .bind(next_title)
        .bind(next_summary)
        .bind(next_thumb)
        .bind(now)
        .bind(&entry_hlc)
        .bind(&existing.collection_id)
        .execute(tx.conn())
        .await?;
    }
    if plan.promote_rss {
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

struct EpisodeUpsertEnv<'a> {
    roche_feed_id: &'a str,
    feed_url: &'a str,
    effective_feed_type: FeedType,
    now: UtcDateTime,
}

async fn upsert_episode_in_tx(
    tx: &mut WriteTx<'_>,
    env: &EpisodeUpsertEnv<'_>,
    prep: &PreparedAntennaPodEpisode,
    media_index: &mut FeedMediaUrlIndex,
    was_created_new: &mut HashSet<String>,
    report: &mut AntennaPodImportReport,
) -> DbResult<String> {
    if let Some(existing_id) = find_existing_episode_id_in_conn(
        tx.conn(),
        env.roche_feed_id,
        env.feed_url,
        prep,
        media_index,
    )
    .await?
    {
        if let Some(snap) =
            load_existing_episode_snapshot_in_conn(tx.conn(), &existing_id, env.roche_feed_id)
                .await?
        {
            update_existing_episode_in_tx(
                tx,
                env,
                &existing_id,
                &snap,
                &prep.mapped,
                media_index,
                was_created_new,
                report,
            )
            .await?;
        }
        return Ok(existing_id);
    }

    insert_new_episode_in_tx(tx, env, prep, media_index, was_created_new, report).await
}

#[expect(clippy::too_many_lines, clippy::too_many_arguments)]
async fn update_existing_episode_in_tx(
    tx: &mut WriteTx<'_>,
    env: &EpisodeUpsertEnv<'_>,
    existing_id: &str,
    snap: &ExistingEpisodeSnapshot,
    mapped: &MappedAntennaPodEpisode,
    media_index: &mut FeedMediaUrlIndex,
    was_created_new: &HashSet<String>,
    report: &mut AntennaPodImportReport,
) -> DbResult<()> {
    let feed_guid_val =
        mapped.guid.as_deref().and_then(|g| feed_guid_identifier_value(env.roche_feed_id, g));
    let published_at = mapped.published_at_ms.and_then(epoch_ms_to_utc);
    let is_preexisting = !was_created_new.contains(existing_id);
    let suppression = if is_preexisting && !snap.is_consumed {
        find_unfinish_suppression_in_conn(tx.conn(), existing_id).await?
    } else {
        UnfinishSuppression::default()
    };
    // Suppress re-finishing if the user edited the auto-consumed row to a non-consumed status
    // (e.g. Abandoned/InProgress), or if a matching unfinish tombstone / abandoned log is newer.
    let suppress_finish = mapped.is_finished
        && !snap.is_consumed
        && (suppression.has_live_non_consumed_auto_log
            || suppression
                .suppress_until_ms
                .is_some_and(|tomb_ms| mapped.read_at_ms.is_none_or(|fin_ms| fin_ms <= tomb_ms)));
    // Stale playback progress is gated only by `suppress_until_ms` (which already includes live
    // non-consumed auto-log timestamps), so genuinely newer playback in Backup #2 still imports.
    let suppress_stale_progress = !mapped.is_finished
        && !snap.is_consumed
        && suppression.suppress_until_ms.is_some_and(|tomb_ms| {
            mapped.interaction_updated_at_ms.is_none_or(|inter_ms| inter_ms <= tomb_ms)
        });
    let allow_finish = mapped.is_finished && !suppress_finish;
    let suppress_state = suppress_finish || suppress_stale_progress;
    let roche_rewound =
        !snap.is_consumed && !allow_finish && is_roche_rewound_unfinished(snap, mapped);

    let mut changed = false;
    let mut entry_hlc_touched = false;
    let mut owned_subtable_changed = false;

    if let Some(ref fg) = feed_guid_val {
        let fg_changed = entries_core::upsert_entry_identifier_changed_in_tx(
            tx.conn(),
            existing_id,
            SCHEME_FEED_GUID,
            fg,
        )
        .await?;
        changed |= fg_changed;
        owned_subtable_changed |= fg_changed;
    }
    if !snap.linked_to_feed {
        clear_item_url_tombstones_in_tx(
            tx.conn(),
            env.feed_url,
            &mapped.url,
            snap.url.as_deref(),
            !mapped.has_shared_url,
        )
        .await?;
        let ce_key = collection_entry_natural_key(env.roche_feed_id, existing_id);
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &ce_key).await?;
        let ce_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(env.roche_feed_id)
        .bind(existing_id)
        .bind(env.now)
        .bind(&ce_hlc)
        .execute(tx.conn())
        .await?;
        let existing_media_urls: Vec<String> = sqlx::query_scalar(
            "SELECT remote_url FROM entry_media
             WHERE entry_id = ? AND remote_url IS NOT NULL AND TRIM(remote_url) != ''",
        )
        .bind(existing_id)
        .fetch_all(tx.conn())
        .await?;
        for remote_url in &existing_media_urls {
            media_index.record_media(env.roche_feed_id, existing_id, remote_url);
        }
        changed = true;
    }

    let entry_user_edited = is_entry_user_edited(&snap.metadata_json);
    let has_media = mapped.audio_url.is_some() || mapped.video_url.is_some();
    let promote_episode_kind = env.effective_feed_type == FeedType::Podcast
        && !entry_user_edited
        && has_media
        && matches!(snap.kind, EntryKind::Article | EntryKind::Video);
    let target_episode_ct = if env.effective_feed_type != FeedType::Podcast
        || entry_user_edited
        || matches!(snap.content_type, Some(ContentType::Pdf | ContentType::Epub))
    {
        None
    } else if snap.has_audio_media || mapped.audio_url.is_some() {
        Some(ContentType::Audio)
    } else if mapped.video_url.is_some() {
        Some(ContentType::Video)
    } else {
        None
    };

    let effective_played_ms =
        (!suppress_state && !roche_rewound).then_some(mapped.played_duration_ms).flatten();
    let next_meta = backfill_podcast_metadata_json_with_progress(
        &snap.metadata_json,
        &mapped.podcast_meta,
        effective_played_ms,
        None,
    );
    let backfill_summary = !entry_user_edited && snap.summary.is_none() && mapped.summary.is_some();
    let backfill_thumb =
        !entry_user_edited && snap.thumbnail_url.is_none() && mapped.thumbnail_url.is_some();
    let backfill_pub = !entry_user_edited && snap.published_at.is_none() && published_at.is_some();

    if promote_episode_kind
        || next_meta.is_some()
        || backfill_summary
        || backfill_thumb
        || backfill_pub
    {
        let entry_hlc = tx.next_hlc().await?;
        let next_summary = backfill_summary.then_some(mapped.summary.as_deref()).flatten();
        let next_thumb = backfill_thumb.then_some(mapped.thumbnail_url.as_deref()).flatten();
        let next_pub = backfill_pub.then_some(published_at).flatten();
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
        .bind(next_summary)
        .bind(next_thumb)
        .bind(next_pub)
        .bind(next_pub.map(UtcDateTime::year))
        .bind(next_meta.as_deref())
        .bind(env.now)
        .bind(&entry_hlc)
        .bind(existing_id)
        .execute(tx.conn())
        .await?;
        changed = true;
        entry_hlc_touched = true;
    }
    if !snap.has_chapters
        && let Some(ref updated_meta) = next_meta
    {
        let added_chapters = extract_podcast_metadata_from_json_str(updated_meta).chapters.len();
        report.chapters_imported += added_chapters;
    }

    let mut current_ct = snap.content_type;
    let existing_html_empty = snap.content_html.as_deref().is_none_or(|s| s.trim().is_empty());
    if existing_html_empty && mapped.content_html.is_some() {
        let insert_ct = if env.effective_feed_type == FeedType::Podcast {
            mapped.content_type
        } else {
            ContentType::Article
        };
        if current_ct.is_none() {
            clear_item_url_tombstones_in_tx(
                tx.conn(),
                env.feed_url,
                &mapped.url,
                snap.url.as_deref(),
                !mapped.has_shared_url,
            )
            .await?;
        }
        crate::db::content_codec::upsert_encoded_entry_content_if_empty_in_tx(
            tx.conn(),
            existing_id,
            mapped.content_html.as_deref(),
            insert_ct,
            false,
        )
        .await?;
        if current_ct.is_none() {
            current_ct = Some(insert_ct);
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
                .bind(existing_id)
                .execute(tx.conn())
                .await?;
        } else {
            clear_item_url_tombstones_in_tx(
                tx.conn(),
                env.feed_url,
                &mapped.url,
                snap.url.as_deref(),
                !mapped.has_shared_url,
            )
            .await?;
            entries_core::insert_entry_content_in_tx(tx.conn(), existing_id, None, target_ct)
                .await?;
        }
        changed = true;
        owned_subtable_changed = true;
    }

    if let Some(persisted_url) =
        upsert_episode_media_in_tx(tx.conn(), existing_id, mapped, env.now).await?
    {
        if let Some(url) = persisted_url {
            media_index.record_media(env.roche_feed_id, existing_id, url);
        }
        changed = true;
        owned_subtable_changed = true;
    }

    let (next_inbox, next_read_at, next_progress, next_inter_ts, state_changed) =
        compute_monotonic_episode_state(
            snap,
            mapped,
            allow_finish,
            suppress_state,
            roche_rewound,
            env.now,
        );
    if state_changed {
        entries_core::upsert_entry_state_in_tx(
            tx,
            &EntryStateUpsert {
                entry_id: existing_id,
                inbox_state: next_inbox,
                read_at: next_read_at,
                progress: next_progress,
                interaction_updated_at: next_inter_ts,
                updated_at: env.now,
            },
        )
        .await?;
        changed = true;
    }

    if owned_subtable_changed && !entry_hlc_touched {
        entries_core::touch_entry_with_hlc_in_tx(tx, existing_id, env.now).await?;
    }

    if allow_finish && !snap.is_consumed {
        let fin_ts = mapped.read_at_ms.and_then(epoch_ms_to_utc).unwrap_or(env.now);
        let inserted_new = CatalogRepo::ensure_auto_consumed_with_parents_checked_in_tx(
            tx,
            existing_id,
            None,
            fin_ts,
            env.now,
        )
        .await?
        .is_some_and(|(_, inserted)| inserted);
        if inserted_new {
            report.finished_logged += 1;
            changed = true;
        }
    }

    if changed {
        report.episodes_updated += 1;
    }
    Ok(())
}

#[expect(clippy::too_many_lines)]
async fn insert_new_episode_in_tx(
    tx: &mut WriteTx<'_>,
    env: &EpisodeUpsertEnv<'_>,
    prep: &PreparedAntennaPodEpisode,
    media_index: &mut FeedMediaUrlIndex,
    was_created_new: &mut HashSet<String>,
    report: &mut AntennaPodImportReport,
) -> DbResult<String> {
    let mapped = &prep.mapped;
    let feed_guid_val =
        mapped.guid.as_deref().and_then(|g| feed_guid_identifier_value(env.roche_feed_id, g));
    let published_at = mapped.published_at_ms.and_then(epoch_ms_to_utc);
    let canon_url = canonicalize_sync_url(&mapped.url);
    let arxiv_id = extract_arxiv_id(&mapped.url);

    let (det_id, omit_url_identity) =
        choose_new_episode_id_in_conn(tx.conn(), env.feed_url, prep).await?;
    SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Entry, &det_id).await?;
    clear_item_url_tombstones_in_tx(tx.conn(), env.feed_url, &mapped.url, None, !omit_url_identity)
        .await?;
    let ce_key = collection_entry_natural_key(env.roche_feed_id, &det_id);
    SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &ce_key).await?;

    let new_content_type = if env.effective_feed_type == FeedType::Podcast {
        mapped.content_type
    } else {
        ContentType::Article
    };
    let new_entry_kind = if env.effective_feed_type == FeedType::Podcast {
        EntryKind::PodcastEpisode
    } else {
        EntryKind::for_feed_item(Some(env.effective_feed_type), new_content_type)
    };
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
            ..EntryInsertParams::minimal(&det_id, new_entry_kind, &mapped.title, env.now, env.now)
        },
    )
    .await?;

    if inserted {
        was_created_new.insert(det_id.clone());
        entries_core::insert_entry_content_in_tx(
            tx.conn(),
            &det_id,
            mapped.content_html.as_deref(),
            new_content_type,
        )
        .await?;

        let read_at = mapped
            .read_at_ms
            .and_then(epoch_ms_to_utc)
            .or_else(|| mapped.is_finished.then_some(env.now));
        let inter_ts = mapped.interaction_updated_at_ms.and_then(epoch_ms_to_utc);
        entries_core::upsert_entry_state_in_tx(
            tx,
            &EntryStateUpsert {
                entry_id: &det_id,
                inbox_state: mapped.inbox_state,
                read_at,
                progress: mapped.progress,
                interaction_updated_at: inter_ts,
                updated_at: env.now,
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
        } else if let Some(fb_guid) = prep.fallback_guid.as_deref()
            && let Some(fg) = feed_guid_identifier_value(env.roche_feed_id, fb_guid)
        {
            entries_core::upsert_entry_identifier_in_tx(tx.conn(), &det_id, SCHEME_FEED_GUID, &fg)
                .await?;
        }

        if let Some(Some(url)) =
            upsert_episode_media_in_tx(tx.conn(), &det_id, mapped, env.now).await?
        {
            media_index.record_media(env.roche_feed_id, &det_id, url);
        }

        let ce_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(env.roche_feed_id)
        .bind(&det_id)
        .bind(env.now)
        .bind(&ce_hlc)
        .execute(tx.conn())
        .await?;

        if mapped.is_finished {
            let fin_ts = read_at.unwrap_or(env.now);
            let _ = CatalogRepo::ensure_auto_consumed_with_parents_in_tx(
                tx, &det_id, None, fin_ts, env.now,
            )
            .await?;
            report.finished_logged += 1;
        }

        report.episodes_created += 1;
        report.chapters_imported += mapped.podcast_meta.chapters.len();
    }

    Ok(det_id)
}

async fn episode_media_backfill_plan_in_conn<'a>(
    conn: &mut SqliteConnection,
    entry_id: &str,
    mapped: &'a MappedAntennaPodEpisode,
) -> Result<Option<(EnclosureKind, &'a str, Option<&'a str>)>, sqlx::Error> {
    let (kind, enc_id, raw_url) = if let Some(url) = mapped.audio_url.as_deref() {
        (EnclosureKind::Audio, deterministic_enclosure_media_id(entry_id), url)
    } else if let Some(url) = mapped.video_url.as_deref() {
        (EnclosureKind::Video, deterministic_video_enclosure_media_id(entry_id), url)
    } else {
        return Ok(None);
    };
    let clean_url = (!raw_url.trim().is_empty()).then_some(raw_url.trim());
    let clean_size = mapped.file_size.filter(|&n| n > 0);
    let clean_dur = mapped.duration_secs.filter(|&d| d > 0);
    if clean_url.is_none() && clean_size.is_none() && clean_dur.is_none() {
        return Ok(None);
    }
    let existing: Option<(Option<String>, Option<i64>, Option<i64>)> =
        sqlx::query_as("SELECT remote_url, file_size, duration FROM entry_media WHERE id = ?")
            .bind(&enc_id)
            .fetch_optional(&mut *conn)
            .await?;
    let (writes_url, would_backfill) = match existing {
        None => (clean_url.is_some(), true),
        Some((old_url, old_size, old_dur)) => {
            let writes_url = old_url.is_none() && clean_url.is_some();
            let fills_meta = (old_size.is_none() && clean_size.is_some())
                || (old_dur.is_none() && clean_dur.is_some());
            (writes_url, writes_url || fills_meta)
        }
    };
    if !would_backfill {
        return Ok(None);
    }
    Ok(Some((kind, raw_url, writes_url.then_some(clean_url).flatten())))
}

async fn upsert_episode_media_in_tx<'a>(
    conn: &mut SqliteConnection,
    entry_id: &str,
    mapped: &'a MappedAntennaPodEpisode,
    now: UtcDateTime,
) -> Result<Option<Option<&'a str>>, sqlx::Error> {
    let Some((kind, remote_url, newly_persisted_url)) =
        episode_media_backfill_plan_in_conn(&mut *conn, entry_id, mapped).await?
    else {
        return Ok(None);
    };
    MediaRepo::upsert_enclosure_media_in_tx(
        conn,
        &EnclosureSpec {
            entry_id,
            kind,
            remote_url: Some(remote_url),
            file_size: mapped.file_size,
            duration: mapped.duration_secs,
            created_at: now,
        },
        false,
    )
    .await?;
    Ok(Some(newly_persisted_url))
}

async fn resolve_new_feed_id_in_conn(
    conn: &mut SqliteConnection,
    raw_det_id: &str,
    nat_key: &str,
) -> Result<String, sqlx::Error> {
    if let Some(raw_id) =
        entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, "feed_url", nat_key).await?
        && let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await?
    {
        let reusable_deleted_feed: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entries e
             WHERE e.id = ?
               AND e.merged_into_id IS NULL
               AND e.kind IN ('podcast', 'publication', 'channel', 'collection')
               AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collection_id = e.id)
               AND NOT EXISTS (SELECT 1 FROM collection_specs cs WHERE cs.collection_id = e.id)
             LIMIT 1",
        )
        .bind(&canon_id)
        .fetch_optional(&mut *conn)
        .await?;
        if reusable_deleted_feed.is_some() {
            return Ok(canon_id);
        }
    }
    let det_id_taken: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM entries e
         WHERE e.id = ?
           AND (e.merged_into_id IS NOT NULL
                OR EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collection_id = e.id)
                OR EXISTS (SELECT 1 FROM collection_specs cs WHERE cs.collection_id = e.id))
         LIMIT 1",
    )
    .bind(raw_det_id)
    .fetch_optional(&mut *conn)
    .await?;
    Ok(if det_id_taken.is_some() {
        uuid::Uuid::new_v4().to_string()
    } else {
        raw_det_id.to_owned()
    })
}

/// Applies a prepared `AntennaPod` import batch inside a single write transaction.
///
/// When `dry_run` is `true`, executes the exact import SQL path and rolls the transaction back
/// cleanly without committing or advancing `sync_clock`.
#[expect(clippy::too_many_lines)]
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
    let mut feed_map: HashMap<i64, (String, String, FeedType)> = HashMap::new();
    for (ap_feed_id, mapped) in &prepared.feeds {
        if let Some(existing) = find_existing_feed_in_conn(tx.conn(), &mapped.feed_url).await? {
            report.feeds_matched += 1;
            let plan = FeedUpdatePlan::compute(&existing, mapped);
            if plan.would_change(&existing, mapped) {
                update_existing_feed_in_tx(&mut tx, &existing, mapped, &plan, now).await?;
                report.feeds_updated += 1;
            }
            feed_map.insert(
                *ap_feed_id,
                (existing.collection_id, existing.feed_url, plan.effective_feed_type),
            );
        } else {
            let raw_det_id = deterministic_feed_id(&mapped.feed_url);
            let nat_key = feed_natural_key(&mapped.feed_url);
            let feed_id = resolve_new_feed_id_in_conn(tx.conn(), &raw_det_id, &nat_key).await?;
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &nat_key).await?;
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &raw_det_id).await?;
            if feed_id != raw_det_id {
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Feed, &feed_id).await?;
            }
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
            entries_core::replace_entry_identifier_in_tx(tx.conn(), &feed_id, "feed_url", &nat_key)
                .await?;
            report.feeds_created += 1;
            feed_map.insert(*ap_feed_id, (feed_id, mapped.feed_url.clone(), FeedType::Podcast));
        }
    }

    // 2. Create or monotonically update episodes
    let mut media_index = FeedMediaUrlIndex::new();
    let mut was_created_new: HashSet<String> = HashSet::new();
    let mut ap_item_to_entry_id: HashMap<i64, String> = HashMap::new();
    for prep in &prepared.episodes {
        let Some((roche_feed_id, feed_url, effective_feed_type)) = feed_map.get(&prep.ap_feed_id)
        else {
            continue;
        };
        let roche_id = upsert_episode_in_tx(
            &mut tx,
            &EpisodeUpsertEnv {
                roche_feed_id,
                feed_url,
                effective_feed_type: *effective_feed_type,
                now,
            },
            prep,
            &mut media_index,
            &mut was_created_new,
            &mut report,
        )
        .await?;
        ap_item_to_entry_id.insert(prep.ap_item_id, roche_id);
    }

    // 3. Favorites (additive, respecting explicit user un-stars in Roche)
    let mut fav_seen: HashSet<String> = HashSet::new();
    for ap_item_id in &prepared.favorite_item_ids {
        let Some(entry_id) = ap_item_to_entry_id.get(ap_item_id) else {
            continue;
        };
        if !fav_seen.insert(entry_id.clone()) {
            continue;
        }
        let already_starred: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ? LIMIT 1",
        )
        .bind(STARRED_COLLECTION_ID)
        .bind(entry_id)
        .fetch_optional(tx.conn())
        .await?;
        if already_starred.is_some() {
            continue;
        }
        if !was_created_new.contains(entry_id)
            && has_collection_entry_tombstone_in_conn(tx.conn(), STARRED_COLLECTION_ID, entry_id)
                .await?
        {
            continue;
        }
        set_favorite_membership_in_tx(&mut tx, entry_id, true, now).await?;
        report.favorites_added += 1;
    }

    // 4. Up Next queue restoration (live DB eligibility, respecting user removals & queue order)
    let mut candidate_queue_ids: Vec<String> = Vec::new();
    let mut cand_seen: HashSet<&str> = HashSet::new();
    for ap_item_id in &prepared.queue_item_ids {
        let Some(entry_id) = ap_item_to_entry_id.get(ap_item_id) else {
            continue;
        };
        if cand_seen.insert(entry_id.as_str()) {
            candidate_queue_ids.push(entry_id.clone());
        }
    }
    let eligible_queue_set =
        load_eligible_audio_queue_ids_in_conn(tx.conn(), &candidate_queue_ids).await?;
    let existing_queue_ids = load_audio_queue_entry_ids_in_conn(tx.conn()).await?;
    let existing_queue_set: HashSet<&str> = existing_queue_ids.iter().map(String::as_str).collect();

    let mut imported_queue_ids: Vec<String> = Vec::new();
    for entry_id in candidate_queue_ids {
        if imported_queue_ids.len() >= MAX_ANTENNAPOD_QUEUE_ITEMS {
            break;
        }
        if !eligible_queue_set.contains(&entry_id) {
            continue;
        }
        if !existing_queue_set.contains(entry_id.as_str())
            && !was_created_new.contains(&entry_id)
            && has_collection_entry_tombstone_in_conn(tx.conn(), UP_NEXT_COLLECTION_ID, &entry_id)
                .await?
        {
            continue;
        }
        imported_queue_ids.push(entry_id);
    }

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
