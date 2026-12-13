use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use roche_core::{
    boards::{BoardOrderMode, BoardType},
    hrw::{PeerNode, SERVER_PEER_ID, normalize_consecutive_failures},
    identity::UP_NEXT_COLLECTION_ID,
};
use sha2::{Digest, Sha256};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    SyncRepo,
    activity::SyncTombstone,
    models::{
        MAX_PEER_SYNC_PAGE_BYTES, MAX_SYNC_INLINE_HTML_BYTES, PeerSyncResponse,
        SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
        SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
        SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
        SyncConsumptionLogRecord, SyncEntryContent, SyncEntryRecord, SyncEntryState,
        SyncFeedSource,
    },
};
use crate::{
    db::{
        CollectionRole, ContentType, DbResult as Result, EntryIdentifier, EntryKind, FeedType,
        InboxState,
        query_util::{
            SQLITE_BIND_CHUNK, fetch_chunked_by_ids, fetch_chunked_with_builder, push_bound_id_list,
        },
    },
    domain::NewEpisodesAction,
};

macro_rules! sync_entry_columns {
    () => {
        "id, kind, title, creators_json, url, published_at, release_year, \
         summary, thumbnail_url, metadata_json, merged_into_id, \
         created_at, updated_at, hlc"
    };
}

macro_rules! exclude_dynamic_or_system_collection_sql {
    () => {
        "NOT EXISTS ( \
            SELECT 1 FROM collection_specs cs \
            WHERE cs.collection_id = entries.id \
              AND (cs.rule_json IS NOT NULL OR cs.collection_role = 'system') \
        )"
    };
}

#[derive(sqlx::FromRow)]
struct SyncClockRow {
    current_seq: i64,
    min_retained_seq: i64,
}

#[derive(sqlx::FromRow)]
struct SyncCandidateRow {
    sync_seq: i64,
    est_bytes: i64,
}

#[derive(sqlx::FromRow)]
struct RawSyncEntryRow {
    id: String,
    kind: EntryKind,
    title: String,
    creators_json: String,
    url: Option<String>,
    published_at: Option<DateTime<Utc>>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
    merged_into_id: Option<String>,
    created_at: DateTime<Utc>,
    updated_at: DateTime<Utc>,
    hlc: String,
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
    content_html: Option<String>,
    content_type: ContentType,
    audio_url: Option<String>,
    video_url: Option<String>,
    duration: Option<i64>,
}

#[derive(sqlx::FromRow)]
struct RawSyncStateRow {
    entry_id: String,
    inbox_state: InboxState,
    read_at: Option<DateTime<Utc>>,
    progress: f64,
    interaction_updated_at: Option<DateTime<Utc>>,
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
#[allow(clippy::struct_excessive_bools)]
struct RawSyncFeedSourceRow {
    collection_id: String,
    feed_url: String,
    source_type: FeedType,
    feed_title: Option<String>,
    language: Option<String>,
    poll_interval: i64,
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
    last_polled_at: Option<DateTime<Utc>>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct RawSyncComparisonRow {
    id: String,
    ts: DateTime<Utc>,
    scope_collection_id: Option<String>,
    ordering_json: String,
    created_at: DateTime<Utc>,
    hlc: String,
}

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
    last_polled_at: Option<DateTime<Utc>>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    snapshot_fetched_at: Option<DateTime<Utc>>,
    snapshot_hlc: String,
    created_at: DateTime<Utc>,
    updated_at: DateTime<Utc>,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct RawSyncBoardItemRow {
    board_id: String,
    external_id: String,
    rank: i64,
    title: String,
    url: String,
    discussion_url: Option<String>,
    author: Option<String>,
    domain: Option<String>,
    published_at: Option<DateTime<Utc>>,
    score: Option<i64>,
    comment_count: Option<i64>,
    summary: Option<String>,
    self_text_html: Option<String>,
    metadata_json: String,
    fetched_at: DateTime<Utc>,
}

struct SyncPageDelta {
    entries: Vec<SyncEntryRecord>,
    collection_entries: Vec<SyncCollectionEntryRecord>,
    collection_generators: Vec<SyncCollectionGeneratorRecord>,
    consumption_log: Vec<SyncConsumptionLogRecord>,
    comparisons: Vec<SyncComparisonRecord>,
    tombstones: Vec<SyncTombstone>,
    boards: Vec<SyncBoardRecord>,
    board_item_states: Vec<SyncBoardItemStateRecord>,
}

impl SyncRepo<'_> {
    pub(super) async fn collect_peer_sync_response_with_reset(
        &self,
        requested_since_seq: i64,
        max_page_changes: usize,
        server_hlc: String,
        now: DateTime<Utc>,
        force_reset_required: bool,
    ) -> Result<PeerSyncResponse> {
        self.collect_peer_sync_response_inner(
            requested_since_seq,
            max_page_changes,
            MAX_PEER_SYNC_PAGE_BYTES,
            server_hlc,
            now,
            force_reset_required,
        )
        .await
    }

    #[cfg(test)]
    pub(crate) async fn collect_peer_sync_response_with_budget(
        &self,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: DateTime<Utc>,
    ) -> Result<PeerSyncResponse> {
        self.collect_peer_sync_response_inner(
            requested_since_seq,
            max_page_changes,
            page_budget,
            server_hlc,
            now,
            false,
        )
        .await
    }

    async fn collect_peer_sync_response_inner(
        &self,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: DateTime<Utc>,
        force_reset_required: bool,
    ) -> Result<PeerSyncResponse> {
        let mut tx = crate::db::begin_read(self.pool).await?;

        let clock: SyncClockRow =
            sqlx::query_as("SELECT current_seq, min_retained_seq FROM sync_clock WHERE id = 1")
                .fetch_one(tx.conn())
                .await?;

        let clamped_since = requested_since_seq.max(0);
        let cursor_out_of_range = force_reset_required
            || (clamped_since > 0
                && (clamped_since < clock.min_retained_seq || clamped_since > clock.current_seq));
        let (reset_required, effective_since) =
            if cursor_out_of_range { (true, 0) } else { (false, clamped_since) };

        let active_peers = Self::list_active_peers_in_tx(tx.conn(), now).await?;
        if effective_since >= clock.current_seq {
            return Self::finish_empty_peer_sync_response(
                tx,
                clock.current_seq,
                server_hlc,
                now,
                reset_required,
                active_peers,
            )
            .await;
        }

        let candidates =
            Self::probe_outgoing_candidates_in_tx(tx.conn(), effective_since, max_page_changes)
                .await?;
        if candidates.is_empty() {
            return Self::finish_empty_peer_sync_response(
                tx,
                clock.current_seq,
                server_hlc,
                now,
                reset_required,
                active_peers,
            )
            .await;
        }

        let (mut cutoff_seq, mut has_more, mut used_bytes) = compute_sync_page_cutoff(
            &candidates,
            effective_since,
            clock.current_seq,
            max_page_changes,
            page_budget,
        );
        let mut distinct_seqs = distinct_candidate_seqs_up_to(&candidates, cutoff_seq);

        let delta = loop {
            let can_shrink = distinct_seqs.len() > 1;
            let stub_budget =
                if can_shrink { Some(page_budget.saturating_sub(used_bytes)) } else { None };
            if let Some(page) = Self::load_sync_page_delta_in_tx(
                tx.conn(),
                effective_since,
                cutoff_seq,
                stub_budget,
            )
            .await?
            {
                break page;
            }
            let next_len = (distinct_seqs.len() / 2).max(1);
            distinct_seqs.truncate(next_len);
            cutoff_seq = *distinct_seqs.last().unwrap_or(&cutoff_seq);
            has_more = true;
            used_bytes = sum_candidate_bytes_up_to(&candidates, cutoff_seq);
        };
        let collection_memberships_digest = if !has_more && !reset_required {
            Self::load_collection_memberships_digest_in_tx(tx.conn()).await?
        } else {
            None
        };
        tx.commit().await?;

        Ok(PeerSyncResponse {
            server_peer_id: SERVER_PEER_ID.to_owned(),
            sync_seq: cutoff_seq,
            server_hlc,
            sync_timestamp: now,
            has_more,
            reset_required,
            active_peers,
            entries: delta.entries,
            collection_entries: delta.collection_entries,
            collection_generators: delta.collection_generators,
            consumption_log: delta.consumption_log,
            comparisons: delta.comparisons,
            tombstones: delta.tombstones,
            boards: delta.boards,
            board_item_states: delta.board_item_states,
            collection_memberships_digest,
        })
    }

    /// Returns the authoritative snapshot of all live syncable manual/want collection
    /// memberships along with the current `sync_seq` and canonical SHA-256 digest.
    pub async fn list_collection_memberships_snapshot(
        &self,
    ) -> Result<SyncCollectionMembershipsSnapshot> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let sync_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(tx.conn())
            .await?;
        let mut hasher = Sha256::new();
        let mut collections: Vec<SyncCollectionMembershipGroup> = Vec::new();
        let mut total_rows = 0usize;
        let mut last_key: Option<(String, String)> = None;
        loop {
            let chunk = Self::fetch_live_manual_memberships_chunk_in_tx(
                tx.conn(),
                last_key.as_ref().map(|(c, e)| (c.as_str(), e.as_str())),
            )
            .await?;
            if chunk.is_empty() {
                break;
            }
            let chunk_len = chunk.len();
            if total_rows.saturating_add(chunk_len) > MAX_SNAPSHOT_MEMBERSHIPS {
                return Err(crate::db::DbError::InvalidInput(format!(
                    "Collection memberships snapshot exceeds limit ({MAX_SNAPSHOT_MEMBERSHIPS})"
                )));
            }
            total_rows += chunk_len;
            last_key = chunk.last().cloned();
            for (collection_id, entry_id) in chunk {
                update_memberships_hasher(&mut hasher, &collection_id, &entry_id);
                if let Some(last) = collections.last_mut()
                    && last.collection_id == collection_id
                {
                    last.entry_ids.push(entry_id);
                } else {
                    collections.push(SyncCollectionMembershipGroup {
                        collection_id,
                        entry_ids: vec![entry_id],
                    });
                }
            }
            if chunk_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                break;
            }
        }
        tx.commit().await?;

        let digest = hex::encode(hasher.finalize());
        Ok(SyncCollectionMembershipsSnapshot { sync_seq, digest, collections })
    }

    async fn finish_empty_peer_sync_response(
        mut tx: crate::db::ReadTx<'_>,
        sync_seq: i64,
        server_hlc: String,
        now: DateTime<Utc>,
        reset_required: bool,
        active_peers: Vec<PeerNode>,
    ) -> Result<PeerSyncResponse> {
        let collection_memberships_digest = if reset_required {
            None
        } else {
            Self::load_collection_memberships_digest_in_tx(tx.conn()).await?
        };
        tx.commit().await?;
        Ok(empty_peer_sync_response(
            sync_seq,
            server_hlc,
            now,
            reset_required,
            active_peers,
            collection_memberships_digest,
        ))
    }

    async fn load_collection_memberships_digest_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<Option<String>> {
        let mut hasher = Sha256::new();
        let mut total_rows = 0usize;
        let mut last_key: Option<(String, String)> = None;
        loop {
            let chunk = Self::fetch_live_manual_memberships_chunk_in_tx(
                conn,
                last_key.as_ref().map(|(c, e)| (c.as_str(), e.as_str())),
            )
            .await?;
            if chunk.is_empty() {
                break;
            }
            let chunk_len = chunk.len();
            if total_rows.saturating_add(chunk_len) > MAX_SNAPSHOT_MEMBERSHIPS {
                return Ok(None);
            }
            total_rows += chunk_len;
            last_key = chunk.last().cloned();
            for (collection_id, entry_id) in &chunk {
                update_memberships_hasher(&mut hasher, collection_id, entry_id);
            }
            if chunk_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                break;
            }
        }
        Ok(Some(hex::encode(hasher.finalize())))
    }

    async fn fetch_live_manual_memberships_chunk_in_tx(
        conn: &mut SqliteConnection,
        after: Option<(&str, &str)>,
    ) -> Result<Vec<(String, String)>> {
        let limit = i64::try_from(MEMBERSHIP_SCAN_CHUNK_SIZE).unwrap_or(4096);
        let rows: Vec<(String, String)> = if let Some((col_id, entry_id)) = after {
            sqlx::query_as(LIVE_MANUAL_COLLECTION_MEMBERSHIPS_AFTER_SQL)
                .bind(col_id)
                .bind(col_id)
                .bind(entry_id)
                .bind(limit)
                .fetch_all(&mut *conn)
                .await?
        } else {
            sqlx::query_as(LIVE_MANUAL_COLLECTION_MEMBERSHIPS_FIRST_SQL)
                .bind(limit)
                .fetch_all(&mut *conn)
                .await?
        };
        Ok(rows)
    }

    async fn probe_outgoing_candidates_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        max_page_changes: usize,
    ) -> Result<Vec<SyncCandidateRow>> {
        let probe_limit = i64::try_from(max_page_changes.saturating_add(1)).unwrap_or(i64::MAX);
        let rows: Vec<SyncCandidateRow> = sqlx::query_as(concat!(
            "SELECT sync_seq,
                    256 + LENGTH(title) + COALESCE(LENGTH(summary), 0)
                        + COALESCE((
                            SELECT MIN(LENGTH(ec.content_html), 512000)
                            FROM entry_content ec WHERE ec.entry_id = entries.id
                        ), 0) AS est_bytes
             FROM entries
             WHERE sync_seq > ? AND ",
            exclude_dynamic_or_system_collection_sql!(),
            " UNION ALL
             SELECT sync_seq, 128 AS est_bytes FROM collection_entries WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq, 128 AS est_bytes FROM collection_generators WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq, 192 + COALESCE(LENGTH(notes), 0) AS est_bytes
             FROM consumption_log WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq, 192 + LENGTH(ordering_json) AS est_bytes
             FROM comparisons WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq, 128 + LENGTH(natural_key) AS est_bytes
             FROM sync_tombstones WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq,
                    512 + COALESCE((
                        SELECT SUM(
                            256 + LENGTH(bi.title) + LENGTH(bi.url)
                                + COALESCE(LENGTH(bi.summary), 0)
                                + COALESCE(LENGTH(bi.self_text_html), 0)
                        )
                        FROM board_items bi WHERE bi.board_id = boards.id
                    ), 0) AS est_bytes
             FROM boards WHERE sync_seq > ?
             UNION ALL
             SELECT sync_seq, 128 AS est_bytes
             FROM board_item_states WHERE sync_seq > ?
             ORDER BY sync_seq ASC
             LIMIT ?"
        ))
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(effective_since)
        .bind(probe_limit)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows)
    }

    async fn load_sync_page_delta_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        stub_budget: Option<usize>,
    ) -> Result<Option<SyncPageDelta>> {
        let mut collection_entries: Vec<SyncCollectionEntryRecord> = sqlx::query_as(
            "SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE ce.sync_seq > ? AND ce.sync_seq <= ?
               AND cs.rule_json IS NULL
             ORDER BY ce.sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let collection_generators: Vec<SyncCollectionGeneratorRecord> = sqlx::query_as(
            "SELECT collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc
             FROM collection_generators
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        Self::append_missing_generator_memberships_in_tx(
            conn,
            &mut collection_entries,
            &collection_generators,
        )
        .await?;

        let consumption_log: Vec<SyncConsumptionLogRecord> = sqlx::query_as(
            "SELECT id, entry_id, ts, status, notes, created_at, hlc
             FROM consumption_log
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let comparisons = Self::load_comparisons_in_tx(conn, effective_since, cutoff_seq).await?;

        let tombstones: Vec<SyncTombstone> = sqlx::query_as(
            "SELECT entity_type, natural_key, deleted_at, hlc
             FROM sync_tombstones
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let mut raw_entries: Vec<RawSyncEntryRow> = sqlx::query_as(concat!(
            "SELECT ",
            sync_entry_columns!(),
            " FROM entries
             WHERE sync_seq > ? AND sync_seq <= ? AND ",
            exclude_dynamic_or_system_collection_sql!(),
            " ORDER BY sync_seq ASC"
        ))
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let Some(future_ref_ids) = Self::append_referenced_entries_in_tx(
            conn,
            &mut raw_entries,
            &collection_entries,
            &collection_generators,
            &consumption_log,
            &comparisons,
            cutoff_seq,
            stub_budget,
        )
        .await?
        else {
            return Ok(None);
        };

        let entries = Self::hydrate_outgoing_entries(conn, raw_entries, &future_ref_ids).await?;
        let (boards, board_item_states) =
            Self::load_outgoing_boards_and_states_in_tx(conn, effective_since, cutoff_seq).await?;

        Ok(Some(SyncPageDelta {
            entries,
            collection_entries,
            collection_generators,
            consumption_log,
            comparisons,
            tombstones,
            boards,
            board_item_states,
        }))
    }

    async fn load_outgoing_boards_and_states_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<(Vec<SyncBoardRecord>, Vec<SyncBoardItemStateRecord>)> {
        let board_item_states: Vec<SyncBoardItemStateRecord> = sqlx::query_as(
            "SELECT board_id, external_id, seen_at, dismissed_at,
                    last_seen_in_snapshot_at, updated_at, hlc
             FROM board_item_states
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let boards =
            Self::load_outgoing_boards_in_tx(conn, effective_since, cutoff_seq, &board_item_states)
                .await?;
        Ok((boards, board_item_states))
    }

    async fn load_outgoing_boards_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        board_item_states: &[SyncBoardItemStateRecord],
    ) -> Result<Vec<SyncBoardRecord>> {
        let mut raw_boards: Vec<RawSyncBoardRow> = sqlx::query_as(
            "SELECT id, adapter_type, source_key, source_url, source_config_json, title,
                    order_mode, poll_interval, is_active, last_polled_at, last_polled_by,
                    last_error, last_error_by, consecutive_failures, snapshot_fetched_at,
                    snapshot_hlc, created_at, updated_at, hlc
             FROM boards
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        let stub_board_ids = Self::append_future_referenced_boards_in_tx(
            conn,
            &mut raw_boards,
            board_item_states,
            cutoff_seq,
        )
        .await?;

        if raw_boards.is_empty() {
            return Ok(Vec::new());
        }

        let snapshot_board_ids: Vec<String> = raw_boards
            .iter()
            .filter(|b| !stub_board_ids.contains(&b.id) && !b.snapshot_hlc.trim().is_empty())
            .map(|b| b.id.clone())
            .collect();

        let mut items_map = load_board_items_map(conn, &snapshot_board_ids).await?;

        Ok(raw_boards
            .into_iter()
            .map(|row| {
                let norm_failures = normalize_consecutive_failures(
                    row.last_error.as_deref(),
                    row.consecutive_failures,
                );
                let is_stub = stub_board_ids.contains(&row.id);
                let snapshot_items = if is_stub || row.snapshot_hlc.trim().is_empty() {
                    None
                } else {
                    Some(items_map.remove(&row.id).unwrap_or_default())
                };
                SyncBoardRecord {
                    id: row.id,
                    adapter_type: row.adapter_type,
                    source_key: row.source_key,
                    source_url: row.source_url,
                    source_config_json: row.source_config_json,
                    title: row.title,
                    order_mode: row.order_mode,
                    poll_interval: row.poll_interval,
                    is_active: row.is_active,
                    last_polled_at: row.last_polled_at,
                    last_polled_by: row.last_polled_by,
                    last_error: row.last_error,
                    last_error_by: row.last_error_by,
                    consecutive_failures: norm_failures,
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
                            snapshot_hlc, created_at, updated_at, hlc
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

    /// Ensures every outgoing child record on this page has its referenced `entries` present
    /// (bundling generator target entries regardless of `sync_seq` and fetching future-seq stubs
    /// for other child references). Returns `Ok(None)` if required stubs overflow `stub_budget`.
    #[allow(clippy::too_many_arguments)]
    async fn append_referenced_entries_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        collection_entries: &[SyncCollectionEntryRecord],
        collection_generators: &[SyncCollectionGeneratorRecord],
        consumption_log: &[SyncConsumptionLogRecord],
        comparisons: &[SyncComparisonRecord],
        cutoff_seq: i64,
        stub_budget: Option<usize>,
    ) -> Result<Option<HashSet<String>>> {
        let mut present_ids: HashSet<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let mut future_ref_ids = HashSet::new();
        let mut remaining_stub_budget = stub_budget;
        let generator_entry_refs =
            collect_missing_generator_entry_ids(&present_ids, collection_generators);
        if !generator_entry_refs.is_empty() {
            let Some((extra_gen, used_gen)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &generator_entry_refs,
                None,
                remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            remaining_stub_budget =
                remaining_stub_budget.map(|budget| budget.saturating_sub(used_gen));
            for row in &extra_gen {
                present_ids.insert(row.id.clone());
                future_ref_ids.insert(row.id.clone());
            }
            raw_entries.extend(extra_gen);
        }

        let missing_refs = collect_missing_referenced_entry_ids(
            &present_ids,
            collection_entries,
            collection_generators,
            consumption_log,
            comparisons,
        );
        if !missing_refs.is_empty() {
            let Some((extra, _)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &missing_refs,
                Some(cutoff_seq),
                remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            for row in &extra {
                future_ref_ids.insert(row.id.clone());
            }
            raw_entries.extend(extra);
        }
        Ok(Some(future_ref_ids))
    }

    async fn load_comparisons_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<SyncComparisonRecord>> {
        let raw_comparisons: Vec<RawSyncComparisonRow> = sqlx::query_as(
            "SELECT id, ts, scope_collection_id, ordering_json, created_at, hlc
             FROM comparisons
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        Ok(raw_comparisons
            .into_iter()
            .filter_map(|row| {
                let ordering: Vec<Vec<String>> = serde_json::from_str(&row.ordering_json).ok()?;
                Some(SyncComparisonRecord {
                    id: row.id,
                    ts: row.ts,
                    scope_collection_id: row.scope_collection_id,
                    ordering,
                    created_at: Some(row.created_at),
                    hlc: row.hlc,
                })
            })
            .collect())
    }

    /// Appends the `(collection_id, current_entry_id)` pool membership row for every outgoing
    /// collection generator when not already present on this page, so incremental peers always
    /// receive the drawn work's membership alongside the draw itself.
    async fn append_missing_generator_memberships_in_tx(
        conn: &mut SqliteConnection,
        collection_entries: &mut Vec<SyncCollectionEntryRecord>,
        collection_generators: &[SyncCollectionGeneratorRecord],
    ) -> Result<()> {
        if collection_generators.is_empty() {
            return Ok(());
        }
        let mut seen: HashSet<(String, String)> = collection_entries
            .iter()
            .map(|ce| (ce.collection_id.clone(), ce.entry_id.clone()))
            .collect();
        for generator in collection_generators {
            let Some(cur_id) =
                generator.current_entry_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
            else {
                continue;
            };
            let key = (generator.collection_id.clone(), cur_id.to_owned());
            if seen.contains(&key) {
                continue;
            }
            let row: Option<SyncCollectionEntryRecord> = sqlx::query_as(
                "SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
                 FROM collection_entries ce
                 LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                 WHERE ce.collection_id = ? AND ce.entry_id = ?
                   AND cs.rule_json IS NULL
                 LIMIT 1",
            )
            .bind(&generator.collection_id)
            .bind(cur_id)
            .fetch_optional(&mut *conn)
            .await?;
            if let Some(mem) = row {
                seen.insert(key);
                collection_entries.push(mem);
            }
        }
        Ok(())
    }

    /// Fetches referenced entries in `candidate_ids`, optionally restricted to `sync_seq > cutoff`
    /// when `min_sync_seq` is `Some(cutoff)`.
    ///
    /// When `stub_budget` is `Some(max_bytes)` and the required stubs exceed `max_bytes`, returns
    /// `Ok(None)` immediately so the caller can shrink `cutoff_seq` and retry without omitting
    /// referenced entries.
    async fn fetch_referenced_entries_in_tx(
        conn: &mut SqliteConnection,
        candidate_ids: &[String],
        min_sync_seq: Option<i64>,
        stub_budget: Option<usize>,
    ) -> Result<Option<(Vec<RawSyncEntryRow>, usize)>> {
        let mut out = Vec::new();
        let mut used = 0usize;
        for chunk in candidate_ids.chunks(SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new(concat!(
                "SELECT ",
                sync_entry_columns!(),
                " FROM entries WHERE "
            ));
            if let Some(cutoff_seq) = min_sync_seq {
                qb.push("sync_seq > ").push_bind(cutoff_seq).push(" AND ");
            }
            qb.push("id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(concat!(") AND ", exclude_dynamic_or_system_collection_sql!()));
            let rows: Vec<RawSyncEntryRow> = qb.build_query_as().fetch_all(&mut *conn).await?;
            for row in rows {
                let est = 256usize
                    .saturating_add(row.title.len())
                    .saturating_add(row.summary.as_deref().map_or(0, str::len))
                    .saturating_add(row.creators_json.len())
                    .saturating_add(row.metadata_json.len());
                used = used.saturating_add(est);
                if stub_budget.is_some_and(|budget| used > budget) {
                    return Ok(None);
                }
                out.push(row);
            }
        }
        Ok(Some((out, used)))
    }

    async fn hydrate_outgoing_entries(
        conn: &mut SqliteConnection,
        raw_entries: Vec<RawSyncEntryRow>,
        future_ref_ids: &HashSet<String>,
    ) -> Result<Vec<SyncEntryRecord>> {
        if raw_entries.is_empty() {
            return Ok(Vec::new());
        }
        let ids: Vec<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let content_ids: Vec<String> =
            ids.iter().filter(|id| !future_ref_ids.contains(*id)).cloned().collect();

        let mut idents_map = load_entry_identifiers_map(conn, &ids).await?;
        let mut content_map = if content_ids.is_empty() {
            HashMap::new()
        } else {
            load_entry_content_map(conn, &content_ids).await?
        };
        let mut state_map = load_entry_state_map(conn, &ids).await?;
        let mut spec_map = load_collection_spec_map(conn, &ids).await?;
        let mut feed_map = load_feed_source_map(conn, &ids).await?;

        let mut out = Vec::with_capacity(raw_entries.len());
        for row in raw_entries {
            let creators: Vec<String> =
                serde_json::from_str(&row.creators_json).unwrap_or_default();
            let metadata: Option<serde_json::Value> =
                if row.metadata_json.trim().is_empty() || row.metadata_json.trim() == "{}" {
                    None
                } else {
                    serde_json::from_str(&row.metadata_json).ok()
                };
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
                url: row.url,
                published_at: row.published_at,
                release_year: row.release_year,
                summary: row.summary,
                thumbnail_url: row.thumbnail_url,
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
        Ok(out)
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
    for row in rows {
        map.entry(row.board_id).or_default().push(SyncBoardItemRecord {
            external_id: row.external_id,
            rank: row.rank,
            title: row.title,
            url: row.url,
            discussion_url: row.discussion_url,
            author: row.author,
            domain: row.domain,
            published_at: row.published_at,
            score: row.score,
            comment_count: row.comment_count,
            summary: row.summary,
            self_text_html: row.self_text_html,
            metadata_json: row.metadata_json,
            fetched_at: row.fetched_at,
        });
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
        ") ORDER BY scheme ASC, value ASC",
    )
    .await?;
    let mut map: HashMap<String, Vec<EntryIdentifier>> = HashMap::new();
    for row in rows {
        map.entry(row.entry_id)
            .or_default()
            .push(EntryIdentifier { scheme: row.scheme, value: row.value });
    }
    Ok(map)
}

async fn load_entry_content_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<HashMap<String, SyncEntryContent>> {
    let rows: Vec<RawSyncContentRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT ec.entry_id,
                ec.content_html,
                ec.content_type,
                (SELECT m.remote_url FROM entry_media m
                 WHERE m.entry_id = ec.entry_id AND m.media_type = 'audio' AND m.remote_url IS NOT NULL
                 ORDER BY m.created_at DESC LIMIT 1) AS audio_url,
                (SELECT m.remote_url FROM entry_media m
                 WHERE m.entry_id = ec.entry_id
                   AND m.media_type = 'video'
                   AND m.remote_url IS NOT NULL
                   AND m.id LIKE 'enclosure:%'
                 ORDER BY m.created_at DESC LIMIT 1) AS video_url,
                (SELECT m.duration FROM entry_media m
                 WHERE m.entry_id = ec.entry_id AND m.duration IS NOT NULL
                 ORDER BY m.created_at DESC LIMIT 1) AS duration
         FROM entry_content ec
         WHERE ec.entry_id IN (",
        ")",
    )
    .await?;
    Ok(rows
        .into_iter()
        .map(|row| {
            let bounded_html = row.content_html.map(|h| {
                if h.len() <= MAX_SYNC_INLINE_HTML_BYTES {
                    h
                } else {
                    let boundary = h.floor_char_boundary(MAX_SYNC_INLINE_HTML_BYTES);
                    h[..boundary].to_owned()
                }
            });
            (
                row.entry_id,
                SyncEntryContent {
                    content_type: row.content_type,
                    content_html: bounded_html,
                    audio_url: row.audio_url,
                    video_url: row.video_url,
                    duration: row.duration,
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
) -> Result<HashMap<String, SyncFeedSource>> {
    let rows: Vec<RawSyncFeedSourceRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT collection_id, feed_url, source_type, feed_title, language,
                poll_interval, is_active, include_shorts, fetch_full_content,
                auto_download_episodes, custom_playback_speed, skip_intro_secs, skip_ending_secs,
                skip_silence, new_episodes_action, include_filter, exclude_filter, min_duration_secs,
                last_polled_at, last_polled_by, last_error, last_error_by, consecutive_failures, hlc
         FROM feed_sources WHERE collection_id IN (",
        ")",
    )
    .await?;
    Ok(rows
        .into_iter()
        .map(|row| {
            let norm_failures =
                normalize_consecutive_failures(row.last_error.as_deref(), row.consecutive_failures);
            (
                row.collection_id,
                SyncFeedSource {
                    feed_url: row.feed_url,
                    source_type: row.source_type,
                    feed_title: row.feed_title,
                    language: row.language,
                    poll_interval: row.poll_interval,
                    is_active: row.is_active,
                    include_shorts: row.include_shorts,
                    fetch_full_content: row.fetch_full_content,
                    auto_download_episodes: Some(row.auto_download_episodes),
                    custom_playback_speed: row.custom_playback_speed,
                    skip_intro_secs: Some(row.skip_intro_secs),
                    skip_ending_secs: Some(row.skip_ending_secs),
                    skip_silence: row.skip_silence,
                    new_episodes_action: Some(row.new_episodes_action),
                    include_filter: Some(row.include_filter),
                    exclude_filter: Some(row.exclude_filter),
                    min_duration_secs: row.min_duration_secs,
                    last_polled_at: row.last_polled_at,
                    last_polled_by: row.last_polled_by,
                    last_error: row.last_error,
                    last_error_by: row.last_error_by,
                    consecutive_failures: norm_failures,
                    hlc: row.hlc,
                },
            )
        })
        .collect())
}

const MEMBERSHIP_SCAN_CHUNK_SIZE: usize = 4_096;
const MAX_SNAPSHOT_MEMBERSHIPS: usize = 250_000;

const LIVE_MANUAL_COLLECTION_MEMBERSHIPS_FIRST_SQL: &str = "
    SELECT ce.collection_id, ce.entry_id
    FROM collection_entries ce
    JOIN collection_specs cs ON cs.collection_id = ce.collection_id
    JOIN entries c ON c.id = ce.collection_id
    JOIN entries e ON e.id = ce.entry_id
    WHERE cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
      AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
    ORDER BY ce.collection_id COLLATE BINARY ASC, ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

const LIVE_MANUAL_COLLECTION_MEMBERSHIPS_AFTER_SQL: &str = "
    SELECT ce.collection_id, ce.entry_id
    FROM collection_entries ce
    JOIN collection_specs cs ON cs.collection_id = ce.collection_id
    JOIN entries c ON c.id = ce.collection_id
    JOIN entries e ON e.id = ce.entry_id
    WHERE cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
      AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
      AND (
          ce.collection_id COLLATE BINARY > ?
          OR (ce.collection_id COLLATE BINARY = ? AND ce.entry_id COLLATE BINARY > ?)
      )
    ORDER BY ce.collection_id COLLATE BINARY ASC, ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

fn update_memberships_hasher(hasher: &mut Sha256, collection_id: &str, entry_id: &str) {
    hasher.update(collection_id.as_bytes());
    hasher.update([0x1F]);
    hasher.update(entry_id.as_bytes());
    hasher.update(*b"\n");
}

/// Computes the canonical SHA-256 hex digest over sorted `(collection_id, entry_id)` pairs.
///
/// Mirrors Android's `computeMembershipsDigest` byte-for-byte.
#[cfg(test)]
#[must_use]
pub(super) fn compute_collection_memberships_digest(pairs: &[(String, String)]) -> String {
    let mut hasher = Sha256::new();
    for (collection_id, entry_id) in pairs {
        update_memberships_hasher(&mut hasher, collection_id, entry_id);
    }
    hex::encode(hasher.finalize())
}

fn empty_peer_sync_response(
    sync_seq: i64,
    server_hlc: String,
    sync_timestamp: DateTime<Utc>,
    reset_required: bool,
    active_peers: Vec<PeerNode>,
    collection_memberships_digest: Option<String>,
) -> PeerSyncResponse {
    PeerSyncResponse {
        server_peer_id: SERVER_PEER_ID.to_owned(),
        sync_seq,
        server_hlc,
        sync_timestamp,
        has_more: false,
        reset_required,
        active_peers,
        entries: Vec::new(),
        collection_entries: Vec::new(),
        collection_generators: Vec::new(),
        consumption_log: Vec::new(),
        comparisons: Vec::new(),
        tombstones: Vec::new(),
        boards: Vec::new(),
        board_item_states: Vec::new(),
        collection_memberships_digest,
    }
}

fn compute_sync_page_cutoff(
    candidates: &[SyncCandidateRow],
    effective_since: i64,
    current_seq: i64,
    max_page_changes: usize,
    page_budget: usize,
) -> (i64, bool, usize) {
    let mut used_bytes: usize = 0;
    let mut last_seq = effective_since;
    let mut byte_truncated = false;
    for (accepted_count, cand) in candidates.iter().enumerate() {
        if accepted_count >= max_page_changes {
            break;
        }
        let row_bytes = usize::try_from(cand.est_bytes.max(0)).unwrap_or(0);
        if accepted_count > 0 && used_bytes.saturating_add(row_bytes) > page_budget {
            byte_truncated = true;
            break;
        }
        used_bytes = used_bytes.saturating_add(row_bytes);
        last_seq = cand.sync_seq;
    }
    let has_more = byte_truncated || candidates.len() > max_page_changes;
    let cutoff_seq = if has_more { last_seq } else { current_seq };
    (cutoff_seq, has_more, used_bytes)
}

fn distinct_candidate_seqs_up_to(candidates: &[SyncCandidateRow], cutoff_seq: i64) -> Vec<i64> {
    let mut seqs = Vec::new();
    for cand in candidates {
        if cand.sync_seq > cutoff_seq {
            break;
        }
        if seqs.last().copied() != Some(cand.sync_seq) {
            seqs.push(cand.sync_seq);
        }
    }
    seqs
}

fn sum_candidate_bytes_up_to(candidates: &[SyncCandidateRow], cutoff_seq: i64) -> usize {
    let mut total = 0usize;
    for cand in candidates {
        if cand.sync_seq > cutoff_seq {
            break;
        }
        total = total.saturating_add(usize::try_from(cand.est_bytes.max(0)).unwrap_or(0));
    }
    total
}

fn collect_missing_generator_entry_ids(
    present_ids: &HashSet<String>,
    collection_generators: &[SyncCollectionGeneratorRecord],
) -> Vec<String> {
    let mut missing = HashSet::new();
    let mut push_ref = |id: &str| {
        let trimmed = id.trim();
        if !trimmed.is_empty() && trimmed != UP_NEXT_COLLECTION_ID && !present_ids.contains(trimmed)
        {
            missing.insert(trimmed.to_owned());
        }
    };
    for g in collection_generators {
        push_ref(&g.collection_id);
        if let Some(ref cur) = g.current_entry_id {
            push_ref(cur);
        }
    }
    missing.into_iter().collect()
}

fn collect_missing_referenced_entry_ids(
    present_ids: &HashSet<String>,
    collection_entries: &[SyncCollectionEntryRecord],
    collection_generators: &[SyncCollectionGeneratorRecord],
    consumption_log: &[SyncConsumptionLogRecord],
    comparisons: &[SyncComparisonRecord],
) -> Vec<String> {
    let mut missing = HashSet::new();
    let mut push_ref = |id: &str| {
        let trimmed = id.trim();
        if !trimmed.is_empty() && trimmed != UP_NEXT_COLLECTION_ID && !present_ids.contains(trimmed)
        {
            missing.insert(trimmed.to_owned());
        }
    };

    for ce in collection_entries {
        push_ref(&ce.collection_id);
        push_ref(&ce.entry_id);
    }
    for g in collection_generators {
        push_ref(&g.collection_id);
        if let Some(ref cur) = g.current_entry_id {
            push_ref(cur);
        }
    }
    for log in consumption_log {
        push_ref(&log.entry_id);
    }
    for comp in comparisons {
        if let Some(ref sc) = comp.scope_collection_id {
            push_ref(sc);
        }
        for group in &comp.ordering {
            for eid in group {
                push_ref(eid);
            }
        }
    }
    missing.into_iter().collect()
}
