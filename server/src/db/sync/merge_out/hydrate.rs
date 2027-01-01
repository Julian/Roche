use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    boards::{BOARD_STATE_GRACE_HOURS, BoardOrderMode, BoardType},
    crdt::{PollTelemetrySnapshot, truncate_utf8_bytes},
    feeds::is_url_placeholder_feed_title,
    url_guard::{is_syncable_item_url, is_syncable_public_url},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    super::{
        merge_in::EchoSkipFilter,
        models::{
            MAX_SYNC_INLINE_HTML_BYTES, SyncBoardItemRecord, SyncBoardItemStateRecord,
            SyncBoardRecord, SyncCollectionSpec, SyncEntryContent, SyncEntryRecord, SyncEntryState,
            SyncFeedSource, format_sync_volume_boost, is_enclosure_media_id,
        },
    },
    RawSyncEntryRow, SyncRepo,
};
use crate::{
    db::{
        CollectionRole, ContentType, DbResult as Result, EntryIdentifier, FeedType, InboxState,
        query_util::{fetch_chunked_by_ids, fetch_chunked_with_builder, push_bound_id_list},
    },
    domain::{NewEpisodesAction, PodcastFeedSettings, VolumeBoost},
};

#[derive(sqlx::FromRow)]
struct RawSyncBoardRow {
    id: String,
    adapter_type: BoardType,
    source_key: String,
    source_url: String,
    source_config_json: String,
    title: String,
    order_mode: BoardOrderMode,
    poll_interval: i64,
    is_active: bool,
    last_polled_at: Option<UtcDateTime>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    snapshot_fetched_at: Option<UtcDateTime>,
    snapshot_hlc: String,
    created_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
    snapshot_sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawSyncBoardItemStateRow {
    #[sqlx(flatten)]
    record: SyncBoardItemStateRecord,
    sync_seq: i64,
    board_source_url: String,
    in_snapshot: bool,
}

#[derive(sqlx::FromRow)]
struct RawSyncIdentifierRow {
    entry_id: String,
    scheme: String,
    value: String,
}

#[derive(sqlx::FromRow)]
struct RawSyncContentRow {
    entry_id: String,
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    content_type: ContentType,
}

#[derive(sqlx::FromRow)]
struct RawSyncEntryMediaRow {
    entry_id: String,
    id: String,
    media_type: String,
    remote_url: Option<String>,
    duration: Option<i64>,
}

#[derive(Default)]
struct AggregatedEntryMedia {
    audio_url: Option<String>,
    video_url: Option<String>,
    duration: Option<i64>,
}

#[derive(sqlx::FromRow)]
struct RawSyncStateRow {
    entry_id: String,
    inbox_state: InboxState,
    read_at: Option<UtcDateTime>,
    progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct RawSyncSpecRow {
    collection_id: String,
    slug: Option<String>,
    collection_role: CollectionRole,
    rule_json: Option<String>,
    color: Option<String>,
}

#[derive(sqlx::FromRow)]
#[expect(clippy::struct_excessive_bools)]
struct RawSyncFeedSourceRow {
    collection_id: String,
    feed_url: String,
    source_type: FeedType,
    feed_title: Option<String>,
    site_url: Option<String>,
    language: Option<String>,
    poll_interval: i64,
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
    last_polled_at: Option<UtcDateTime>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct RawSyncBoardItemRow {
    board_id: String,
    #[sqlx(flatten)]
    record: SyncBoardItemRecord,
}

impl SyncRepo<'_> {
    pub(super) async fn hydrate_outgoing_entries(
        conn: &mut SqliteConnection,
        raw_entries: Vec<RawSyncEntryRow>,
        future_ref_ids: &HashSet<String>,
        content_since: i64,
        force_content_ids: &HashSet<String>,
        max_total_html_bytes: Option<usize>,
    ) -> Result<(Vec<SyncEntryRecord>, HashSet<String>)> {
        if raw_entries.is_empty() {
            return Ok((Vec::new(), HashSet::new()));
        }
        // Order merge targets before merged duplicates up front so bounded HTML loading allocates
        // budget in exact wire order and output rows require no second sort pass.
        let ordered_raw = order_by_merge_targets_first(
            raw_entries,
            |r| r.id.as_str(),
            |r| r.merged_into_id.as_deref(),
        );
        let ids: Vec<String> = ordered_raw.iter().map(|r| r.id.clone()).collect();
        let content_ids: Vec<String> = ordered_raw
            .iter()
            .filter(|row| {
                !future_ref_ids.contains(&row.id)
                    && (content_since == 0
                        || row.content_sync_seq > content_since
                        || force_content_ids.contains(&row.id))
            })
            .map(|row| row.id.clone())
            .collect();

        let mut idents_map = load_entry_identifiers_map(conn, &ids).await?;
        let mut content_map = if content_ids.is_empty() {
            HashMap::new()
        } else {
            load_entry_content_map(conn, &content_ids, max_total_html_bytes).await?
        };
        let mut state_map = load_entry_state_map(conn, &ids).await?;
        let mut spec_map = load_collection_spec_map(conn, &ids).await?;
        let (mut feed_map, skipped_feed_ids) = load_feed_source_map(conn, &ids).await?;

        let mut out = Vec::with_capacity(ordered_raw.len());
        for row in ordered_raw {
            if skipped_feed_ids.contains(&row.id) {
                continue;
            }
            let creators: Vec<String> = serde_json::from_str::<Vec<String>>(&row.creators_json)
                .unwrap_or_default()
                .into_iter()
                .filter_map(|c| {
                    let trimmed = c.trim();
                    (!trimmed.is_empty()).then(|| trimmed.to_owned())
                })
                .collect();
            let metadata: Option<serde_json::Value> = match serde_json::from_str(&row.metadata_json)
            {
                Ok(serde_json::Value::Object(map)) if !map.is_empty() => {
                    Some(serde_json::Value::Object(map))
                }
                _ => None,
            };
            let url = row
                .url
                .as_deref()
                .map(str::trim)
                .filter(|u| is_syncable_item_url(u))
                .map(str::to_owned);
            let thumbnail_url = row
                .thumbnail_url
                .as_deref()
                .map(str::trim)
                .filter(|u| is_syncable_public_url(u))
                .map(str::to_owned);
            let identifiers = idents_map.remove(&row.id).unwrap_or_default();
            let content = content_map.remove(&row.id);
            let state = state_map.remove(&row.id);
            let collection_spec = spec_map.remove(&row.id);
            let feed_source = feed_map.remove(&row.id);

            out.push(SyncEntryRecord {
                id: row.id,
                kind: row.kind,
                title: row.title,
                creators,
                url,
                published_at: row.published_at,
                release_year: row.release_year,
                summary: row.summary,
                thumbnail_url,
                metadata,
                identifiers,
                merged_into_id: row.merged_into_id,
                created_at: Some(row.created_at),
                updated_at: Some(row.updated_at),
                hlc: row.hlc,
                content,
                state,
                collection_spec,
                feed_source,
            });
        }
        Ok((out, skipped_feed_ids))
    }

    pub(super) async fn load_outgoing_boards_and_states_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        content_since: i64,
        cutoff_seq: i64,
        now: UtcDateTime,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<(Vec<SyncBoardRecord>, Vec<SyncBoardItemStateRecord>)> {
        let raw_states: Vec<RawSyncBoardItemStateRow> = sqlx::query_as(
            "SELECT bis.board_id, bis.external_id, bis.seen_at, bis.dismissed_at,
                    bis.last_seen_in_snapshot_at, bis.updated_at, bis.hlc, bis.sync_seq,
                    b.source_url AS board_source_url,
                    EXISTS (
                        SELECT 1 FROM board_items bi
                        WHERE bi.board_id = bis.board_id AND bi.external_id = bis.external_id
                    ) AS in_snapshot
             FROM board_item_states bis
             JOIN boards b ON b.id = bis.board_id
             WHERE bis.sync_seq > ? AND bis.sync_seq <= ?
             ORDER BY bis.sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let grace_cutoff = now - SignedDuration::from_hours(BOARD_STATE_GRACE_HOURS);
        let board_item_states: Vec<SyncBoardItemStateRecord> = raw_states
            .into_iter()
            .filter(|row| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        row.sync_seq,
                        |c| &c.board_item_states,
                        || (row.record.board_id.clone(), row.record.external_id.clone()),
                    )
                }) && is_syncable_public_url(&row.board_source_url)
                    && (row.in_snapshot
                        || row.record.last_seen_in_snapshot_at.max(row.record.updated_at)
                            >= grace_cutoff)
            })
            .map(|row| row.record)
            .collect();

        let boards = Self::load_outgoing_boards_in_tx(
            conn,
            effective_since,
            content_since,
            cutoff_seq,
            &board_item_states,
            echo_filter,
        )
        .await?;
        Ok((boards, board_item_states))
    }

    async fn load_outgoing_boards_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        content_since: i64,
        cutoff_seq: i64,
        board_item_states: &[SyncBoardItemStateRecord],
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncBoardRecord>> {
        let mut raw_boards: Vec<RawSyncBoardRow> = sqlx::query_as(
            "SELECT id, adapter_type, source_key, source_url, source_config_json, title,
                    order_mode, poll_interval, is_active, last_polled_at, last_polled_by,
                    last_error, last_error_by, consecutive_failures, snapshot_fetched_at,
                    snapshot_hlc, created_at, updated_at, hlc, sync_seq, snapshot_sync_seq
             FROM boards
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        if let Some(filter) = echo_filter {
            raw_boards.retain(|b| !filter.skip_key(b.sync_seq, |c| &c.boards, b.id.as_str()));
        }

        let stub_board_ids = Self::append_future_referenced_boards_in_tx(
            conn,
            &mut raw_boards,
            board_item_states,
            cutoff_seq,
        )
        .await?;

        raw_boards.retain(|b| is_syncable_public_url(&b.source_url));
        if raw_boards.is_empty() {
            return Ok(Vec::new());
        }

        let include_snapshot = |b: &RawSyncBoardRow| -> bool {
            !stub_board_ids.contains(&b.id)
                && !b.snapshot_hlc.trim().is_empty()
                && (content_since == 0 || b.snapshot_sync_seq > content_since)
        };
        let snapshot_board_ids: Vec<String> =
            raw_boards.iter().filter(|b| include_snapshot(b)).map(|b| b.id.clone()).collect();

        let mut items_map = load_board_items_map(conn, &snapshot_board_ids).await?;

        Ok(raw_boards
            .into_iter()
            .map(|row| {
                let should_include_snapshot = include_snapshot(&row);
                let telemetry = PollTelemetrySnapshot {
                    last_polled_at: row.last_polled_at,
                    last_polled_by: row.last_polled_by,
                    last_error: row.last_error,
                    last_error_by: row.last_error_by,
                    consecutive_failures: row.consecutive_failures,
                }
                .normalized();
                let snapshot_items = if should_include_snapshot {
                    Some(items_map.remove(&row.id).unwrap_or_default())
                } else {
                    None
                };
                SyncBoardRecord {
                    id: row.id,
                    adapter_type: row.adapter_type,
                    source_key: row.source_key,
                    source_url: row.source_url.trim().to_owned(),
                    source_config_json: row.source_config_json,
                    title: row.title,
                    order_mode: row.order_mode,
                    poll_interval: row.poll_interval.max(1),
                    is_active: row.is_active,
                    last_polled_at: telemetry.last_polled_at,
                    last_polled_by: telemetry.last_polled_by,
                    last_error: telemetry.last_error,
                    last_error_by: telemetry.last_error_by,
                    consecutive_failures: telemetry.consecutive_failures,
                    snapshot_fetched_at: row.snapshot_fetched_at,
                    snapshot_hlc: row.snapshot_hlc,
                    created_at: row.created_at,
                    updated_at: row.updated_at,
                    hlc: row.hlc,
                    snapshot_items,
                }
            })
            .collect())
    }

    async fn append_future_referenced_boards_in_tx(
        conn: &mut SqliteConnection,
        raw_boards: &mut Vec<RawSyncBoardRow>,
        board_item_states: &[SyncBoardItemStateRecord],
        cutoff_seq: i64,
    ) -> Result<HashSet<String>> {
        let present_board_ids: HashSet<String> = raw_boards.iter().map(|b| b.id.clone()).collect();
        let mut future_board_ids: Vec<String> = Vec::new();
        let mut seen_future: HashSet<String> = HashSet::new();
        for st in board_item_states {
            if !present_board_ids.contains(&st.board_id) && seen_future.insert(st.board_id.clone())
            {
                future_board_ids.push(st.board_id.clone());
            }
        }
        let extra: Vec<RawSyncBoardRow> =
            fetch_chunked_with_builder(conn, &future_board_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT id, adapter_type, source_key, source_url, source_config_json, title,
                            order_mode, poll_interval, is_active, last_polled_at, last_polled_by,
                            last_error, last_error_by, consecutive_failures, snapshot_fetched_at,
                            snapshot_hlc, created_at, updated_at, hlc, sync_seq, snapshot_sync_seq
                     FROM boards
                     WHERE sync_seq > ",
                );
                qb.push_bind(cutoff_seq).push(" AND id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        let mut stub_board_ids = HashSet::with_capacity(extra.len());
        for row in extra {
            stub_board_ids.insert(row.id.clone());
            raw_boards.push(row);
        }
        Ok(stub_board_ids)
    }
}

async fn load_board_items_map(
    conn: &mut SqliteConnection,
    board_ids: &[String],
) -> Result<HashMap<String, Vec<SyncBoardItemRecord>>> {
    if board_ids.is_empty() {
        return Ok(HashMap::new());
    }
    let rows: Vec<RawSyncBoardItemRow> = fetch_chunked_by_ids(
        conn,
        board_ids,
        "SELECT board_id, external_id, rank, title, url, discussion_url, author, domain,
                published_at, score, comment_count, summary, self_text_html, metadata_json,
                fetched_at
         FROM board_items
         WHERE board_id IN (",
        ") ORDER BY board_id ASC, rank ASC",
    )
    .await?;
    let mut map: HashMap<String, Vec<SyncBoardItemRecord>> = HashMap::new();
    for mut row in rows {
        if !is_syncable_public_url(&row.record.url) {
            continue;
        }
        if row.record.url.trim().len() != row.record.url.len() {
            let trimmed = row.record.url.trim().to_owned();
            row.record.url = trimmed;
        }
        row.record.discussion_url = row
            .record
            .discussion_url
            .as_deref()
            .map(str::trim)
            .filter(|u| is_syncable_public_url(u))
            .map(str::to_owned);
        map.entry(row.board_id).or_default().push(row.record);
    }
    Ok(map)
}

async fn load_entry_identifiers_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<HashMap<String, Vec<EntryIdentifier>>> {
    let rows: Vec<RawSyncIdentifierRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT entry_id, scheme, value FROM entry_identifiers WHERE entry_id IN (",
        ") ORDER BY entry_id ASC, scheme ASC, value ASC",
    )
    .await?;
    let mut map: HashMap<String, Vec<EntryIdentifier>> = HashMap::new();
    for row in rows {
        let keep = match row.scheme.trim().to_ascii_lowercase().as_str() {
            "url" => is_syncable_item_url(&row.value),
            "feed_url" => is_syncable_public_url(&row.value),
            _ => true,
        };
        if keep {
            map.entry(row.entry_id)
                .or_default()
                .push(EntryIdentifier { scheme: row.scheme, value: row.value });
        }
    }
    Ok(map)
}

async fn load_budgeted_content_rows(
    conn: &mut SqliteConnection,
    ordered_ids: &[String],
    max_html_bytes: usize,
) -> Result<Vec<RawSyncContentRow>> {
    let meta_rows: Vec<(String, ContentType, i64)> = fetch_chunked_by_ids(
        conn,
        ordered_ids,
        "SELECT entry_id, content_type,
                CASE
                    WHEN content_html IS NULL AND content_html_zstd IS NULL THEN -1
                    ELSE COALESCE(NULLIF(content_html_bytes, 0), OCTET_LENGTH(content_html), 0)
                END
         FROM entry_content
         WHERE entry_id IN (",
        ")",
    )
    .await?;
    if meta_rows.is_empty() {
        return Ok(Vec::new());
    }
    let mut meta_by_id: HashMap<String, (ContentType, i64)> =
        meta_rows.into_iter().map(|(id, ct, len)| (id, (ct, len))).collect();

    let mut remaining = max_html_bytes;
    let mut html_fetch_ids: Vec<String> = Vec::new();
    let mut ordered_meta: Vec<(String, ContentType, i64)> = Vec::with_capacity(meta_by_id.len());
    for id in ordered_ids {
        let Some((content_type, blob_len)) = meta_by_id.remove(id) else {
            continue;
        };
        if blob_len > 0 {
            let wire_len =
                usize::try_from(blob_len).unwrap_or(usize::MAX).min(MAX_SYNC_INLINE_HTML_BYTES);
            if wire_len <= remaining {
                remaining -= wire_len;
                html_fetch_ids.push(id.clone());
            }
        }
        ordered_meta.push((id.clone(), content_type, blob_len));
    }

    let mut html_by_id: HashMap<String, Option<String>> = if html_fetch_ids.is_empty() {
        HashMap::new()
    } else {
        let fetched: Vec<(String, crate::db::content_codec::DecodedContentHtml)> =
            fetch_chunked_by_ids(
                conn,
                &html_fetch_ids,
                "SELECT entry_id, COALESCE(content_html_zstd, content_html)
                 FROM entry_content
                 WHERE entry_id IN (",
                ")",
            )
            .await?;
        fetched.into_iter().map(|(id, html)| (id, html.0)).collect()
    };

    Ok(ordered_meta
        .into_iter()
        .map(|(entry_id, content_type, blob_len)| {
            let content_html = if blob_len == 0 {
                Some(String::new())
            } else {
                html_by_id.remove(&entry_id).flatten()
            };
            RawSyncContentRow { entry_id, content_html, content_type }
        })
        .collect())
}

async fn load_entry_content_map(
    conn: &mut SqliteConnection,
    ids: &[String],
    max_total_html_bytes: Option<usize>,
) -> Result<HashMap<String, SyncEntryContent>> {
    let rows: Vec<RawSyncContentRow> = if let Some(max_html_bytes) = max_total_html_bytes {
        load_budgeted_content_rows(conn, ids, max_html_bytes).await?
    } else {
        fetch_chunked_by_ids(
            conn,
            ids,
            "SELECT entry_id, COALESCE(content_html_zstd, content_html) AS content_html, content_type
             FROM entry_content
             WHERE entry_id IN (",
            ")",
        )
        .await?
    };
    if rows.is_empty() {
        return Ok(HashMap::new());
    }
    let content_entry_ids: Vec<String> = rows.iter().map(|row| row.entry_id.clone()).collect();
    let media_rows: Vec<RawSyncEntryMediaRow> = fetch_chunked_by_ids(
        conn,
        &content_entry_ids,
        "SELECT entry_id, id, media_type, remote_url, duration
         FROM entry_media
         WHERE entry_id IN (",
        ") AND (remote_url IS NOT NULL OR duration IS NOT NULL)
         ORDER BY entry_id ASC, created_at DESC",
    )
    .await?;

    let mut media_by_entry: HashMap<String, AggregatedEntryMedia> =
        HashMap::with_capacity(content_entry_ids.len());
    for media in media_rows {
        let agg = media_by_entry.entry(media.entry_id).or_default();
        if agg.audio_url.is_none() && media.media_type == "audio" && media.remote_url.is_some() {
            agg.audio_url = media.remote_url;
        } else if agg.video_url.is_none()
            && media.media_type == "video"
            && is_enclosure_media_id(&media.id)
            && media.remote_url.is_some()
        {
            agg.video_url = media.remote_url;
        }
        if agg.duration.is_none() && media.duration.is_some() {
            agg.duration = media.duration;
        }
    }

    Ok(rows
        .into_iter()
        .map(|row| {
            let media = media_by_entry.remove(&row.entry_id).unwrap_or_default();
            let bounded_html = row.content_html.map(|h| {
                if h.len() <= MAX_SYNC_INLINE_HTML_BYTES {
                    h
                } else {
                    truncate_utf8_bytes(&h, MAX_SYNC_INLINE_HTML_BYTES).to_owned()
                }
            });
            let audio_url = media
                .audio_url
                .as_deref()
                .map(str::trim)
                .filter(|u| is_syncable_public_url(u))
                .map(str::to_owned);
            let video_url = media
                .video_url
                .as_deref()
                .map(str::trim)
                .filter(|u| is_syncable_public_url(u))
                .map(str::to_owned);
            (
                row.entry_id,
                SyncEntryContent {
                    content_type: row.content_type,
                    content_html: bounded_html,
                    audio_url,
                    video_url,
                    duration: media.duration,
                },
            )
        })
        .collect())
}

async fn load_entry_state_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<HashMap<String, SyncEntryState>> {
    let rows: Vec<RawSyncStateRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT entry_id, inbox_state, read_at, progress, interaction_updated_at, hlc
         FROM entry_state WHERE entry_id IN (",
        ")",
    )
    .await?;
    Ok(rows
        .into_iter()
        .map(|row| {
            (
                row.entry_id,
                SyncEntryState {
                    inbox_state: row.inbox_state,
                    read_at: row.read_at,
                    progress: row.progress,
                    interaction_updated_at: row.interaction_updated_at,
                    hlc: row.hlc,
                },
            )
        })
        .collect())
}

async fn load_collection_spec_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<HashMap<String, SyncCollectionSpec>> {
    let rows: Vec<RawSyncSpecRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT collection_id, slug, collection_role, rule_json, color
         FROM collection_specs WHERE collection_id IN (",
        ")",
    )
    .await?;
    Ok(rows
        .into_iter()
        .map(|row| {
            (
                row.collection_id,
                SyncCollectionSpec {
                    slug: row.slug,
                    role: row.collection_role,
                    rule_json: row.rule_json,
                    color: row.color,
                },
            )
        })
        .collect())
}

async fn load_feed_source_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<(HashMap<String, SyncFeedSource>, HashSet<String>)> {
    let rows: Vec<RawSyncFeedSourceRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT collection_id, feed_url, source_type, feed_title, site_url, language,
                poll_interval, is_active, include_shorts, fetch_full_content, show_in_inbox,
                auto_download_episodes, custom_playback_speed, skip_intro_secs, skip_ending_secs,
                skip_silence, volume_boost, new_episodes_action, include_filter, exclude_filter,
                min_duration_secs,
                last_polled_at, last_polled_by, last_error, last_error_by, consecutive_failures, hlc
         FROM feed_sources WHERE collection_id IN (",
        ")",
    )
    .await?;
    let mut map = HashMap::with_capacity(rows.len());
    let mut skipped_feed_ids = HashSet::new();
    for row in rows {
        if !is_syncable_public_url(&row.feed_url) {
            skipped_feed_ids.insert(row.collection_id);
            continue;
        }
        let feed_url = row.feed_url.trim().to_owned();
        let feed_title = row
            .feed_title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, &feed_url))
            .map(str::to_owned);
        let site_url = row
            .site_url
            .as_deref()
            .map(str::trim)
            .filter(|u| is_syncable_public_url(u))
            .map(str::to_owned);
        let language =
            row.language.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned);
        let podcast = PodcastFeedSettings {
            auto_download_episodes: row.auto_download_episodes,
            custom_playback_speed: row.custom_playback_speed,
            skip_intro_secs: row.skip_intro_secs,
            skip_ending_secs: row.skip_ending_secs,
            skip_silence: row.skip_silence,
            volume_boost: row.volume_boost,
            new_episodes_action: row.new_episodes_action,
            include_filter: row.include_filter,
            exclude_filter: row.exclude_filter,
            min_duration_secs: row.min_duration_secs,
        }
        .sanitize_for_sync();
        let telemetry = PollTelemetrySnapshot {
            last_polled_at: row.last_polled_at,
            last_polled_by: row.last_polled_by,
            last_error: row.last_error,
            last_error_by: row.last_error_by,
            consecutive_failures: row.consecutive_failures,
        }
        .normalized();
        map.insert(
            row.collection_id,
            SyncFeedSource {
                feed_url,
                source_type: row.source_type,
                feed_title,
                site_url,
                language,
                poll_interval: row.poll_interval.max(1),
                is_active: row.is_active,
                include_shorts: row.include_shorts,
                fetch_full_content: row.fetch_full_content,
                show_in_inbox: Some(row.show_in_inbox),
                auto_download_episodes: Some(podcast.auto_download_episodes),
                custom_playback_speed: podcast.custom_playback_speed,
                skip_intro_secs: Some(podcast.skip_intro_secs),
                skip_ending_secs: Some(podcast.skip_ending_secs),
                skip_silence: podcast.skip_silence,
                volume_boost: Some(format_sync_volume_boost(podcast.volume_boost).to_owned()),
                new_episodes_action: Some(podcast.new_episodes_action),
                include_filter: Some(podcast.include_filter),
                exclude_filter: Some(podcast.exclude_filter),
                min_duration_secs: podcast.min_duration_secs,
                last_polled_at: telemetry.last_polled_at,
                last_polled_by: telemetry.last_polled_by,
                last_error: telemetry.last_error,
                last_error_by: telemetry.last_error_by,
                consecutive_failures: telemetry.consecutive_failures,
                hlc: row.hlc,
            },
        );
    }
    Ok((map, skipped_feed_ids))
}

fn merge_chain_depth(start_id: &str, targets_by_id: &HashMap<&str, &str>) -> usize {
    let mut depth = 0usize;
    let mut cur = start_id;
    let mut seen: HashSet<&str> = HashSet::new();
    while let Some(&next) = targets_by_id.get(cur) {
        if !seen.insert(cur) {
            break;
        }
        depth += 1;
        cur = next;
    }
    depth
}

fn order_by_merge_targets_first<T>(
    items: Vec<T>,
    id_of: impl Fn(&T) -> &str,
    merged_of: impl Fn(&T) -> Option<&str>,
) -> Vec<T> {
    if !items.iter().any(|e| merged_of(e).is_some_and(|s| !s.trim().is_empty())) {
        return items;
    }
    let depths: Vec<usize> = {
        let targets_by_id: HashMap<&str, &str> = items
            .iter()
            .filter_map(|e| {
                let target = merged_of(e).map(str::trim).filter(|s| !s.is_empty())?;
                Some((id_of(e), target))
            })
            .collect();
        items.iter().map(|e| merge_chain_depth(id_of(e), &targets_by_id)).collect()
    };
    let mut indexed: Vec<(usize, usize, T)> = depths
        .into_iter()
        .zip(items)
        .enumerate()
        .map(|(idx, (depth, entry))| (depth, idx, entry))
        .collect();
    indexed.sort_by_key(|(depth, idx, _)| (*depth, *idx));
    indexed.into_iter().map(|(_, _, entry)| entry).collect()
}

#[cfg(test)]
fn order_entries_merge_targets_first(entries: Vec<SyncEntryRecord>) -> Vec<SyncEntryRecord> {
    order_by_merge_targets_first(entries, |e| e.id.as_str(), |e| e.merged_into_id.as_deref())
}

#[cfg(test)]
mod tests {
    use super::{SyncEntryRecord, load_entry_content_map, order_entries_merge_targets_first};
    use crate::db::EntryKind;

    fn stub_entry(id: &str, merged_into: Option<&str>) -> SyncEntryRecord {
        SyncEntryRecord {
            id: id.to_owned(),
            kind: EntryKind::Book,
            title: id.to_owned(),
            creators: Vec::new(),
            url: None,
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: Vec::new(),
            merged_into_id: merged_into.map(str::to_owned),
            created_at: None,
            updated_at: None,
            hlc: String::new(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        }
    }

    #[test]
    fn order_entries_merge_targets_first_orders_chains_and_handles_cycles() {
        let ordered = order_entries_merge_targets_first(vec![
            stub_entry("a", Some("b")),
            stub_entry("b", Some("c")),
            stub_entry("live-1", None),
            stub_entry("c", None),
            stub_entry("ext-child", Some("ext-mid")),
            stub_entry("ext-mid", Some("already-synced")),
            stub_entry("cyc-1", Some("cyc-2")),
            stub_entry("cyc-2", Some("cyc-1")),
        ]);
        let ids: Vec<&str> = ordered.iter().map(|e| e.id.as_str()).collect();
        let pos = |needle: &str| ids.iter().position(|&id| id == needle).expect("present");
        assert!(pos("live-1") < pos("c"));
        assert!(pos("c") < pos("b"));
        assert!(pos("b") < pos("a"));
        assert!(pos("ext-mid") < pos("ext-child"));
        assert_eq!(ids.len(), 8);
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn load_entry_content_map_batch_media_hydration_parity() {
        let db = crate::db::Db::connect("sqlite::memory:").await.expect("in-memory db");
        let mut conn = db.pool().acquire().await.expect("acquire conn");

        for (id, ct) in [
            ("e-audio-video", "audio"),
            ("e-fallback", "video"),
            ("e-private-newest", "audio"),
            ("e-thumb-only", "article"),
        ] {
            sqlx::query("INSERT INTO entries (id, kind, title) VALUES (?, 'article', ?)")
                .bind(id)
                .bind(id)
                .execute(&mut *conn)
                .await
                .expect("insert entry");
            sqlx::query(
                "INSERT INTO entry_content (entry_id, content_html, content_type)
                 VALUES (?, '<p>body</p>', ?)",
            )
            .bind(id)
            .bind(ct)
            .execute(&mut *conn)
            .await
            .expect("insert entry_content");
        }

        let media_seed = [
            // Entry 1: newer audio wins over older audio; enclosure video wins over non-enclosure
            // video; newest non-null duration (from non-enclosure video metadata) wins; thumbnail
            // is ignored for audio_url/video_url.
            (
                "a-old",
                "e-audio-video",
                "audio",
                Some("https://cdn.example.com/old.mp3"),
                Some(100_i64),
                "2026-01-01T00:00:01+00:00",
            ),
            (
                "a-new",
                "e-audio-video",
                "audio",
                Some("https://cdn.example.com/new.mp3"),
                Some(200_i64),
                "2026-01-01T00:00:02+00:00",
            ),
            (
                "enclosure:v-old",
                "e-audio-video",
                "video",
                Some("https://cdn.example.com/old.mp4"),
                Some(300_i64),
                "2026-01-01T00:00:03+00:00",
            ),
            (
                "ENCLOSURE:v-new",
                "e-audio-video",
                "video",
                Some("https://cdn.example.com/new.mp4"),
                None,
                "2026-01-01T00:00:04+00:00",
            ),
            (
                "yt-meta-newest",
                "e-audio-video",
                "video",
                Some("https://cdn.example.com/not-enclosure.mp4"),
                Some(999_i64),
                "2026-01-01T00:00:05+00:00",
            ),
            (
                "thumb-newest",
                "e-audio-video",
                "thumbnail",
                Some("https://cdn.example.com/thumb.jpg"),
                None,
                "2026-01-01T00:00:06+00:00",
            ),
            // Entry 2: newest audio row has NULL remote_url (local download with duration); falls
            // back to older audio row for remote_url while keeping newest duration. Non-enclosure
            // video row must NOT populate video_url.
            (
                "fb-audio-old",
                "e-fallback",
                "audio",
                Some("https://cdn.example.com/fallback.mp3"),
                Some(120_i64),
                "2026-01-01T00:00:01+00:00",
            ),
            (
                "fb-audio-local",
                "e-fallback",
                "audio",
                None,
                Some(450_i64),
                "2026-01-01T00:00:05+00:00",
            ),
            (
                "fb-video-non-enc",
                "e-fallback",
                "video",
                Some("https://cdn.example.com/non-enc.mp4"),
                None,
                "2026-01-01T00:00:06+00:00",
            ),
            // Entry 3: newest audio remote_url is non-public (loopback) -> filtered out to None
            // rather than silently resurrecting an older audio URL (matches original SQL LIMIT 1).
            (
                "priv-old",
                "e-private-newest",
                "audio",
                Some("https://cdn.example.com/public-old.mp3"),
                Some(80_i64),
                "2026-01-01T00:00:01+00:00",
            ),
            (
                "priv-new",
                "e-private-newest",
                "audio",
                Some("http://127.0.0.1/private.mp3"),
                None,
                "2026-01-01T00:00:02+00:00",
            ),
            // Entry 4: thumbnail only -> audio_url, video_url, duration all None.
            (
                "only-thumb",
                "e-thumb-only",
                "thumbnail",
                Some("https://cdn.example.com/cover.png"),
                None,
                "2026-01-01T00:00:01+00:00",
            ),
        ];

        for (id, entry_id, media_type, remote_url, duration, created_at) in media_seed {
            sqlx::query(
                "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration, created_at)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(entry_id)
            .bind(media_type)
            .bind(remote_url)
            .bind(duration)
            .bind(created_at)
            .execute(&mut *conn)
            .await
            .expect("insert entry_media");
        }

        let ids = vec![
            "e-audio-video".to_owned(),
            "e-fallback".to_owned(),
            "e-private-newest".to_owned(),
            "e-thumb-only".to_owned(),
        ];
        let hydrated =
            load_entry_content_map(&mut conn, &ids, None).await.expect("hydrate content map");

        let e1 = hydrated.get("e-audio-video").expect("e-audio-video");
        assert_eq!(e1.audio_url.as_deref(), Some("https://cdn.example.com/new.mp3"));
        assert_eq!(e1.video_url.as_deref(), Some("https://cdn.example.com/new.mp4"));
        assert_eq!(e1.duration, Some(999));

        let e2 = hydrated.get("e-fallback").expect("e-fallback");
        assert_eq!(e2.audio_url.as_deref(), Some("https://cdn.example.com/fallback.mp3"));
        assert_eq!(e2.video_url, None);
        assert_eq!(e2.duration, Some(450));

        let e3 = hydrated.get("e-private-newest").expect("e-private-newest");
        assert_eq!(e3.audio_url, None);
        assert_eq!(e3.video_url, None);
        assert_eq!(e3.duration, Some(80));

        let e4 = hydrated.get("e-thumb-only").expect("e-thumb-only");
        assert_eq!(e4.audio_url, None);
        assert_eq!(e4.video_url, None);
        assert_eq!(e4.duration, None);
    }
}
