use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Duration, Utc};
use roche_core::{
    boards::{BOARD_STATE_GRACE_HOURS, BoardOrderMode, BoardType},
    crdt::{PollTelemetrySnapshot, truncate_utf8_bytes},
    feeds::is_url_placeholder_feed_title,
    hrw::{PeerNode, SERVER_PEER_ID},
    identity::{CollectionMembershipsDigestHasher, UP_NEXT_COLLECTION_ID},
    url_guard::{is_syncable_item_url, is_syncable_public_url, is_syncable_tombstone},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    CachedMembershipDigest, MembershipDigestCache, MembershipDigestCacheKey, SyncRepo,
    models::{
        MAX_PEER_SYNC_PAGE_BYTES, MAX_SYNC_INLINE_HTML_BYTES, PeerSyncResponse,
        SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
        SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
        SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
        SyncConsumptionLogRecord, SyncEntityCounts, SyncEntryContent, SyncEntryRecord,
        SyncEntryState, SyncFeedSource, SyncResetReason,
    },
    tombstones::SyncTombstone,
};
use crate::{
    db::{
        CollectionRole, ContentType, DbResult as Result, EntryIdentifier, EntryKind, FeedType,
        InboxState,
        query_util::{
            SQLITE_BIND_CHUNK, fetch_chunked_by_ids, fetch_chunked_scalar_by_ids,
            fetch_chunked_with_builder, push_bound_id_list,
        },
    },
    domain::{NewEpisodesAction, PodcastFeedSettings},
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
              AND ((cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '') \
                   OR cs.collection_role = 'system') \
        )"
    };
}

#[derive(sqlx::FromRow)]
struct SyncClockRow {
    current_seq: i64,
    min_retained_seq: i64,
    restore_epoch: i64,
    memberships_version: i64,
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
struct RawRemainingCountsRow {
    total_entries: i64,
    feeds: i64,
    collections: i64,
    excluded_entries: i64,
    total_collection_entries: i64,
    excluded_collection_entries: i64,
    collection_generators: i64,
    consumption_log: i64,
    comparisons: i64,
    tombstones: i64,
    boards: i64,
    board_item_states: i64,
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

#[derive(sqlx::FromRow)]
struct RawSyncBoardItemStateRow {
    board_id: String,
    external_id: String,
    seen_at: Option<DateTime<Utc>>,
    dismissed_at: Option<DateTime<Utc>>,
    last_seen_in_snapshot_at: DateTime<Utc>,
    updated_at: DateTime<Utc>,
    hlc: String,
    board_source_url: String,
    in_snapshot: bool,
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
        forced_reset_reason: Option<SyncResetReason>,
        peer_resync_min_retained_seq: i64,
    ) -> Result<PeerSyncResponse> {
        self.collect_peer_sync_response_inner(
            requested_since_seq,
            max_page_changes,
            MAX_PEER_SYNC_PAGE_BYTES,
            server_hlc,
            now,
            forced_reset_reason,
            peer_resync_min_retained_seq,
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
            None,
            0,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    async fn collect_peer_sync_response_inner(
        &self,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: DateTime<Utc>,
        forced_reset_reason: Option<SyncResetReason>,
        peer_resync_min_retained_seq: i64,
    ) -> Result<PeerSyncResponse> {
        let tx = crate::db::begin_read(self.pool).await?;
        self.collect_peer_sync_response_in_tx_cached(
            tx,
            requested_since_seq,
            max_page_changes,
            page_budget,
            server_hlc,
            now,
            forced_reset_reason,
            peer_resync_min_retained_seq,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) async fn collect_peer_sync_response_in_tx_cached(
        &self,
        mut tx: crate::db::ReadTx<'_>,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: DateTime<Utc>,
        forced_reset_reason: Option<SyncResetReason>,
        peer_resync_min_retained_seq: i64,
    ) -> Result<PeerSyncResponse> {
        let clock: SyncClockRow = sqlx::query_as(
            "SELECT current_seq, min_retained_seq, restore_epoch, memberships_version
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(tx.conn())
        .await?;
        let digest_cache_key = MembershipDigestCacheKey {
            restore_epoch: clock.restore_epoch,
            memberships_version: clock.memberships_version,
        };

        let clamped_since = requested_since_seq.max(0);
        let reset_reason = resolve_sync_reset_reason(
            clamped_since,
            &clock,
            forced_reset_reason,
            peer_resync_min_retained_seq,
        );
        let reset_required = reset_reason.is_some();
        let effective_since = if reset_required { 0 } else { clamped_since };

        let active_peers = Self::list_active_peers_in_tx(tx.conn(), now).await?;
        if effective_since >= clock.current_seq {
            return Self::finish_empty_peer_sync_response(
                tx,
                clock.current_seq,
                server_hlc,
                now,
                reset_reason,
                active_peers,
                digest_cache_key,
                self.memberships_digest_cache,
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
                reset_reason,
                active_peers,
                digest_cache_key,
                self.memberships_digest_cache,
            )
            .await;
        }

        let (cutoff_seq, has_more, delta) = Self::load_shrinking_sync_page_in_tx(
            tx.conn(),
            &candidates,
            effective_since,
            clock.current_seq,
            max_page_changes,
            page_budget,
            now,
        )
        .await?;
        let collection_memberships_digest = if !has_more && !reset_required {
            Self::load_collection_memberships_digest_in_tx(
                tx.conn(),
                digest_cache_key,
                self.memberships_digest_cache,
            )
            .await?
        } else {
            None
        };
        let remaining_counts = if has_more && !reset_required {
            Some(Self::load_remaining_counts_in_tx(tx.conn(), cutoff_seq).await?)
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
            reset_reason,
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
            server_head_seq: Some(clock.current_seq),
            remaining_counts,
            accepts_gzip_requests: Some(true),
        })
    }

    async fn load_shrinking_sync_page_in_tx(
        conn: &mut SqliteConnection,
        candidates: &[SyncCandidateRow],
        effective_since: i64,
        current_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        now: DateTime<Utc>,
    ) -> Result<(i64, bool, SyncPageDelta)> {
        let (mut cutoff_seq, mut has_more, mut used_bytes) = compute_sync_page_cutoff(
            candidates,
            effective_since,
            current_seq,
            max_page_changes,
            page_budget,
        );
        let mut distinct_seqs = distinct_candidate_seqs_up_to(candidates, cutoff_seq);
        let non_public_feed_ids = Self::load_non_public_feed_ids_in_tx(conn).await?;

        let delta = loop {
            let can_shrink = distinct_seqs.len() > 1;
            let stub_budget =
                if can_shrink { Some(page_budget.saturating_sub(used_bytes)) } else { None };
            if let Some(page) = Self::load_sync_page_delta_in_tx(
                conn,
                effective_since,
                cutoff_seq,
                stub_budget,
                now,
                &non_public_feed_ids,
            )
            .await?
            {
                break page;
            }
            let next_len = (distinct_seqs.len() / 2).max(1);
            distinct_seqs.truncate(next_len);
            cutoff_seq = *distinct_seqs.last().unwrap_or(&cutoff_seq);
            has_more = cutoff_seq < current_seq;
            used_bytes = sum_candidate_bytes_up_to(candidates, cutoff_seq);
        };
        Ok((cutoff_seq, has_more, delta))
    }

    async fn load_remaining_counts_in_tx(
        conn: &mut SqliteConnection,
        cutoff_seq: i64,
    ) -> Result<SyncEntityCounts> {
        let mut query = sqlx::query_as::<_, RawRemainingCountsRow>(REMAINING_SYNC_COUNTS_SQL);
        for _ in 0..REMAINING_SYNC_COUNTS_BIND_COUNT {
            query = query.bind(cutoff_seq);
        }
        let row = query.fetch_one(&mut *conn).await?;
        let to_u64 = |v: i64| u64::try_from(v.max(0)).unwrap_or(0);
        let total_entries = to_u64(row.total_entries);
        let feeds = to_u64(row.feeds);
        let collections = to_u64(row.collections);
        let excluded_entries = to_u64(row.excluded_entries);
        let items = total_entries
            .saturating_sub(feeds)
            .saturating_sub(collections)
            .saturating_sub(excluded_entries);
        let collection_entries = to_u64(row.total_collection_entries)
            .saturating_sub(to_u64(row.excluded_collection_entries));
        Ok(SyncEntityCounts {
            feeds,
            collections,
            items,
            collection_entries,
            collection_generators: to_u64(row.collection_generators),
            consumption_log: to_u64(row.consumption_log),
            comparisons: to_u64(row.comparisons),
            tombstones: to_u64(row.tombstones),
            boards: to_u64(row.boards),
            board_item_states: to_u64(row.board_item_states),
        })
    }

    /// Returns the authoritative snapshot of all live syncable manual/want collection
    /// memberships along with the current `sync_seq` and canonical SHA-256 digest.
    pub async fn list_collection_memberships_snapshot(
        &self,
    ) -> Result<SyncCollectionMembershipsSnapshot> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let (sync_seq, restore_epoch, memberships_version): (i64, i64, i64) = sqlx::query_as(
            "SELECT current_seq, restore_epoch, memberships_version
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(tx.conn())
        .await?;
        let cache_key = MembershipDigestCacheKey { restore_epoch, memberships_version };
        let collection_ids = Self::load_live_manual_collection_ids_in_tx(tx.conn()).await?;
        let mut hasher = CollectionMembershipsDigestHasher::new();
        let mut collections: Vec<SyncCollectionMembershipGroup> = Vec::new();
        let mut total_rows = 0usize;

        for collection_id in collection_ids {
            let mut entry_ids: Vec<String> = Vec::new();
            let mut last_entry_id: Option<String> = None;
            loop {
                let raw_chunk = Self::fetch_live_collection_members_chunk_in_tx(
                    tx.conn(),
                    &collection_id,
                    last_entry_id.as_deref(),
                )
                .await?;
                if raw_chunk.is_empty() {
                    break;
                }
                let raw_len = raw_chunk.len();
                last_entry_id = raw_chunk.last().map(|(e, _)| e.clone());
                for (entry_id, entry_feed_url) in raw_chunk {
                    if entry_feed_url.as_deref().is_some_and(|u| !is_syncable_public_url(u)) {
                        continue;
                    }
                    total_rows = total_rows.saturating_add(1);
                    if total_rows > MAX_SNAPSHOT_MEMBERSHIPS {
                        self.memberships_digest_cache.put(cache_key, None);
                        return Err(crate::db::DbError::InvalidInput(format!(
                            "Collection memberships snapshot exceeds limit ({MAX_SNAPSHOT_MEMBERSHIPS})"
                        )));
                    }
                    hasher.update(&collection_id, &entry_id);
                    entry_ids.push(entry_id);
                }
                if raw_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                    break;
                }
            }
            if !entry_ids.is_empty() {
                collections.push(SyncCollectionMembershipGroup { collection_id, entry_ids });
            }
        }
        tx.commit().await?;

        let digest = hasher.finalize();
        self.memberships_digest_cache.put(cache_key, Some(digest.clone()));
        Ok(SyncCollectionMembershipsSnapshot { sync_seq, digest, collections })
    }

    #[allow(clippy::too_many_arguments)]
    async fn finish_empty_peer_sync_response(
        mut tx: crate::db::ReadTx<'_>,
        sync_seq: i64,
        server_hlc: String,
        now: DateTime<Utc>,
        reset_reason: Option<SyncResetReason>,
        active_peers: Vec<PeerNode>,
        digest_cache_key: MembershipDigestCacheKey,
        digest_cache: &MembershipDigestCache,
    ) -> Result<PeerSyncResponse> {
        let collection_memberships_digest = if reset_reason.is_some() {
            None
        } else {
            Self::load_collection_memberships_digest_in_tx(
                tx.conn(),
                digest_cache_key,
                digest_cache,
            )
            .await?
        };
        tx.commit().await?;
        Ok(empty_peer_sync_response(
            sync_seq,
            server_hlc,
            now,
            reset_reason,
            active_peers,
            collection_memberships_digest,
        ))
    }

    async fn load_collection_memberships_digest_in_tx(
        conn: &mut SqliteConnection,
        cache_key: MembershipDigestCacheKey,
        cache: &MembershipDigestCache,
    ) -> Result<Option<String>> {
        if let CachedMembershipDigest::Hit(hit) = cache.get(cache_key) {
            return Ok(hit);
        }
        let digest = Self::compute_collection_memberships_digest_in_tx(conn).await?;
        cache.put(cache_key, digest.clone());
        Ok(digest)
    }

    async fn compute_collection_memberships_digest_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<Option<String>> {
        let collection_ids = Self::load_live_manual_collection_ids_in_tx(conn).await?;
        let mut hasher = CollectionMembershipsDigestHasher::new();
        let mut total_rows = 0usize;
        for collection_id in &collection_ids {
            let mut last_entry_id: Option<String> = None;
            loop {
                let raw_chunk = Self::fetch_live_collection_members_chunk_in_tx(
                    conn,
                    collection_id,
                    last_entry_id.as_deref(),
                )
                .await?;
                if raw_chunk.is_empty() {
                    break;
                }
                let raw_len = raw_chunk.len();
                last_entry_id = raw_chunk.last().map(|(e, _)| e.clone());
                for (entry_id, entry_feed_url) in &raw_chunk {
                    if entry_feed_url.as_deref().is_some_and(|u| !is_syncable_public_url(u)) {
                        continue;
                    }
                    total_rows = total_rows.saturating_add(1);
                    if total_rows > MAX_SNAPSHOT_MEMBERSHIPS {
                        return Ok(None);
                    }
                    hasher.update(collection_id, entry_id);
                }
                if raw_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                    break;
                }
            }
        }
        Ok(Some(hasher.finalize()))
    }

    async fn load_live_manual_collection_ids_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<Vec<String>> {
        let mut collection_ids: Vec<String> =
            sqlx::query_scalar(LIVE_MANUAL_COLLECTION_IDS_SQL).fetch_all(&mut *conn).await?;
        collection_ids.sort_unstable_by(|a, b| a.as_bytes().cmp(b.as_bytes()));
        Ok(collection_ids)
    }

    async fn fetch_live_collection_members_chunk_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        after_entry_id: Option<&str>,
    ) -> Result<Vec<(String, Option<String>)>> {
        let limit = i64::try_from(MEMBERSHIP_SCAN_CHUNK_SIZE).unwrap_or(4096);
        let rows: Vec<(String, Option<String>)> = if let Some(entry_id) = after_entry_id {
            sqlx::query_as(LIVE_COLLECTION_MEMBERS_AFTER_SQL)
                .bind(collection_id)
                .bind(entry_id)
                .bind(limit)
                .fetch_all(&mut *conn)
                .await?
        } else {
            sqlx::query_as(LIVE_COLLECTION_MEMBERS_FIRST_SQL)
                .bind(collection_id)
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
        let mut query = sqlx::query_as::<_, SyncCandidateRow>(PROBE_OUTGOING_CANDIDATES_SQL);
        for _ in 0..8 {
            query = query.bind(effective_since).bind(probe_limit);
        }
        let rows = query.bind(probe_limit).fetch_all(&mut *conn).await?;
        Ok(rows)
    }

    async fn load_sync_page_delta_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        stub_budget: Option<usize>,
        now: DateTime<Utc>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<Option<SyncPageDelta>> {
        let mut collection_entries =
            Self::load_outgoing_collection_entries_in_tx(conn, effective_since, cutoff_seq).await?;
        let mut collection_generators =
            Self::load_outgoing_generators_in_tx(conn, effective_since, cutoff_seq).await?;
        filter_non_public_feed_generators(non_public_feed_ids, &mut collection_generators);
        Self::append_missing_generator_memberships_in_tx(
            conn,
            &mut collection_entries,
            &collection_generators,
        )
        .await?;

        let mut consumption_log =
            Self::load_outgoing_consumption_log_in_tx(conn, effective_since, cutoff_seq).await?;
        let mut comparisons =
            Self::load_comparisons_in_tx(conn, effective_since, cutoff_seq).await?;
        let tombstones =
            Self::load_outgoing_tombstones_in_tx(conn, effective_since, cutoff_seq).await?;
        let mut raw_entries =
            Self::load_outgoing_raw_entries_in_tx(conn, effective_since, cutoff_seq).await?;

        filter_non_public_feed_refs(
            non_public_feed_ids,
            &mut collection_entries,
            &mut consumption_log,
            &mut comparisons,
            &mut raw_entries,
        );
        Self::filter_pure_private_feed_entries_in_tx(conn, &mut raw_entries, non_public_feed_ids)
            .await?;

        let Some(future_ref_ids) = Self::append_referenced_entries_in_tx(
            conn,
            &mut raw_entries,
            non_public_feed_ids,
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

        let (entries, skipped_feed_ids) =
            Self::hydrate_outgoing_entries(conn, raw_entries, &future_ref_ids).await?;
        if !skipped_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !skipped_feed_ids.contains(&ce.collection_id)
                    && !skipped_feed_ids.contains(&ce.entry_id)
            });
        }
        let (boards, board_item_states) =
            Self::load_outgoing_boards_and_states_in_tx(conn, effective_since, cutoff_seq, now)
                .await?;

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

    async fn load_outgoing_collection_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<SyncCollectionEntryRecord>> {
        let rows: Vec<SyncCollectionEntryRecord> = sqlx::query_as(
            "SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE ce.sync_seq > ? AND ce.sync_seq <= ?
               AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
             ORDER BY ce.sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows)
    }

    async fn load_outgoing_generators_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<SyncCollectionGeneratorRecord>> {
        let rows: Vec<SyncCollectionGeneratorRecord> = sqlx::query_as(
            "SELECT collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc
             FROM collection_generators
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows)
    }

    async fn load_outgoing_consumption_log_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<SyncConsumptionLogRecord>> {
        let rows: Vec<SyncConsumptionLogRecord> = sqlx::query_as(
            "SELECT id, entry_id, ts, status, notes, created_at, hlc
             FROM consumption_log
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows)
    }

    async fn load_outgoing_raw_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<RawSyncEntryRow>> {
        let rows: Vec<RawSyncEntryRow> = sqlx::query_as(concat!(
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
        Ok(rows)
    }

    async fn load_non_public_feed_ids_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<HashSet<String>> {
        let rows: Vec<(String, String)> =
            sqlx::query_as("SELECT collection_id, feed_url FROM feed_sources")
                .fetch_all(&mut *conn)
                .await?;
        Ok(rows
            .into_iter()
            .filter_map(|(id, url)| (!is_syncable_public_url(&url)).then_some(id))
            .collect())
    }

    async fn filter_pure_private_feed_entries_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<()> {
        if non_public_feed_ids.is_empty() || raw_entries.is_empty() {
            return Ok(());
        }
        let entry_ids: Vec<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let memberships: Vec<(String, String)> = fetch_chunked_by_ids(
            conn,
            &entry_ids,
            "SELECT ce.entry_id, ce.collection_id
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
               AND ce.entry_id IN (",
            ")",
        )
        .await?;

        let mut in_private_feed: HashSet<String> = HashSet::new();
        let mut in_syncable_collection: HashSet<String> = HashSet::new();
        for (entry_id, collection_id) in memberships {
            if non_public_feed_ids.contains(&collection_id) {
                in_private_feed.insert(entry_id);
            } else {
                in_syncable_collection.insert(entry_id);
            }
        }
        if in_private_feed.is_empty() {
            return Ok(());
        }

        let mut remaining: Vec<String> =
            in_private_feed.into_iter().filter(|id| !in_syncable_collection.contains(id)).collect();
        if remaining.is_empty() {
            return Ok(());
        }

        let retain_unmatched = |remaining: &mut Vec<String>, matched: Vec<String>| {
            if !matched.is_empty() {
                let preserved: HashSet<String> = matched.into_iter().collect();
                remaining.retain(|id| !preserved.contains(id));
            }
        };

        let log_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT entry_id FROM consumption_log WHERE entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, log_matches);
        if remaining.is_empty() {
            return Ok(());
        }

        let list_want_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT ce.entry_id
             FROM collection_entries ce
             JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE cs.collection_role IN ('list', 'want')
               AND ce.entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, list_want_matches);
        if remaining.is_empty() {
            return Ok(());
        }

        let generator_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT current_entry_id
             FROM collection_generators
             WHERE current_entry_id IS NOT NULL
               AND current_entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, generator_matches);
        if remaining.is_empty() {
            return Ok(());
        }

        let comparison_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT entry_id FROM comparison_entries WHERE entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, comparison_matches);

        if !remaining.is_empty() {
            let drop_ids: HashSet<String> = remaining.into_iter().collect();
            raw_entries.retain(|row| !drop_ids.contains(&row.id));
        }
        Ok(())
    }

    async fn load_outgoing_boards_and_states_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        now: DateTime<Utc>,
    ) -> Result<(Vec<SyncBoardRecord>, Vec<SyncBoardItemStateRecord>)> {
        let raw_states: Vec<RawSyncBoardItemStateRow> = sqlx::query_as(
            "SELECT bis.board_id, bis.external_id, bis.seen_at, bis.dismissed_at,
                    bis.last_seen_in_snapshot_at, bis.updated_at, bis.hlc,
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

        let grace_cutoff = now - Duration::hours(BOARD_STATE_GRACE_HOURS);
        let board_item_states: Vec<SyncBoardItemStateRecord> = raw_states
            .into_iter()
            .filter(|row| {
                is_syncable_public_url(&row.board_source_url)
                    && (row.in_snapshot
                        || row.last_seen_in_snapshot_at.max(row.updated_at) >= grace_cutoff)
            })
            .map(|row| SyncBoardItemStateRecord {
                board_id: row.board_id,
                external_id: row.external_id,
                seen_at: row.seen_at,
                dismissed_at: row.dismissed_at,
                last_seen_in_snapshot_at: row.last_seen_in_snapshot_at,
                updated_at: row.updated_at,
                hlc: row.hlc,
            })
            .collect();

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

        raw_boards.retain(|b| is_syncable_public_url(&b.source_url));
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
                let telemetry = PollTelemetrySnapshot {
                    last_polled_at: row.last_polled_at,
                    last_polled_by: row.last_polled_by,
                    last_error: row.last_error,
                    last_error_by: row.last_error_by,
                    consecutive_failures: row.consecutive_failures,
                }
                .normalized();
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
        excluded_ids: &HashSet<String>,
        collection_entries: &[SyncCollectionEntryRecord],
        collection_generators: &[SyncCollectionGeneratorRecord],
        consumption_log: &[SyncConsumptionLogRecord],
        comparisons: &[SyncComparisonRecord],
        cutoff_seq: i64,
        stub_budget: Option<usize>,
    ) -> Result<Option<HashSet<String>>> {
        let mut state = RefEntryBundleState {
            present_ids: raw_entries.iter().map(|r| r.id.clone()).collect(),
            future_ref_ids: HashSet::new(),
            excluded_ids,
            cutoff_seq,
            remaining_stub_budget: stub_budget,
        };
        let generator_entry_refs =
            collect_missing_generator_entry_ids(&state, collection_generators);
        if !generator_entry_refs.is_empty() {
            let Some((extra_gen, used_gen)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &generator_entry_refs,
                None,
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            state.consume_fetched(&extra_gen, used_gen);
            raw_entries.extend(extra_gen);
        }

        let missing_refs = collect_missing_referenced_entry_ids(
            &state,
            raw_entries,
            collection_entries,
            collection_generators,
            consumption_log,
            comparisons,
        );
        if !missing_refs.is_empty() {
            let Some((extra, used)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &missing_refs,
                Some(state.cutoff_seq),
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            state.consume_fetched(&extra, used);
            let next_merge_targets = collect_missing_merge_targets(&extra, &state);
            raw_entries.extend(extra);

            if !Self::follow_future_merge_targets_in_tx(
                conn,
                raw_entries,
                &mut state,
                next_merge_targets,
            )
            .await?
            {
                return Ok(None);
            }
        }
        Ok(Some(state.future_ref_ids))
    }

    async fn follow_future_merge_targets_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        state: &mut RefEntryBundleState<'_>,
        mut next_targets: Vec<String>,
    ) -> Result<bool> {
        for _ in 0..16 {
            if next_targets.is_empty() {
                break;
            }
            let Some((hop_rows, used_hop)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &next_targets,
                Some(state.cutoff_seq),
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(false);
            };
            if hop_rows.is_empty() {
                break;
            }
            state.consume_fetched(&hop_rows, used_hop);
            next_targets = collect_missing_merge_targets(&hop_rows, state);
            raw_entries.extend(hop_rows);
        }
        Ok(true)
    }

    async fn load_outgoing_tombstones_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
    ) -> Result<Vec<SyncTombstone>> {
        let mut tombstones: Vec<SyncTombstone> = sqlx::query_as(
            "SELECT entity_type, natural_key, deleted_at, hlc
             FROM sync_tombstones
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        tombstones.retain(|t| is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key));
        Ok(tombstones)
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
                   AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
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
    ) -> Result<(Vec<SyncEntryRecord>, HashSet<String>)> {
        if raw_entries.is_empty() {
            return Ok((Vec::new(), HashSet::new()));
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
        let (mut feed_map, skipped_feed_ids) = load_feed_source_map(conn, &ids).await?;

        let mut out = Vec::with_capacity(raw_entries.len());
        for row in raw_entries {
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
        Ok((order_entries_merge_targets_first(out), skipped_feed_ids))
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
        if !is_syncable_public_url(&row.url) {
            continue;
        }
        let discussion_url = row
            .discussion_url
            .as_deref()
            .map(str::trim)
            .filter(|u| is_syncable_public_url(u))
            .map(str::to_owned);
        map.entry(row.board_id).or_default().push(SyncBoardItemRecord {
            external_id: row.external_id,
            rank: row.rank,
            title: row.title,
            url: row.url.trim().to_owned(),
            discussion_url,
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

fn is_enclosure_media_id(id: &str) -> bool {
    const PREFIX: &[u8] = b"enclosure:";
    id.as_bytes().get(..PREFIX.len()).is_some_and(|head| head.eq_ignore_ascii_case(PREFIX))
}

async fn load_entry_content_map(
    conn: &mut SqliteConnection,
    ids: &[String],
) -> Result<HashMap<String, SyncEntryContent>> {
    let rows: Vec<RawSyncContentRow> = fetch_chunked_by_ids(
        conn,
        ids,
        "SELECT entry_id, content_html, content_type
         FROM entry_content
         WHERE entry_id IN (",
        ")",
    )
    .await?;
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
                skip_silence, new_episodes_action, include_filter, exclude_filter, min_duration_secs,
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

const MEMBERSHIP_SCAN_CHUNK_SIZE: usize = 4_096;
const MAX_SNAPSHOT_MEMBERSHIPS: usize = 250_000;

const REMAINING_SYNC_COUNTS_BIND_COUNT: usize = 12;

/// Counts remaining syncable rows above `cutoff_seq` across all 8 sync tables using pure covering
/// `idx_*_sync_seq` index range scans on every large table.
///
/// The tiny `feed_sources` and `collection_specs` metadata tables drive `CROSS JOIN` PK lookups
/// against `entries` and `collection_entries` (preventing SQLite from reordering the join into an
/// `O(N)` heap scan of `entries`), yielding mutually exclusive `feeds`, `collections`,
/// `excluded_entries`, and derived `items = total_entries - feeds - collections - excluded_entries`
/// as well as `collection_entries` excluding dynamic collections.
const REMAINING_SYNC_COUNTS_SQL: &str = "
    SELECT
        (SELECT COUNT(*) FROM entries WHERE sync_seq > ?) AS total_entries,
        (SELECT COUNT(*)
         FROM feed_sources fs
         CROSS JOIN entries e ON e.id = fs.collection_id
         WHERE e.sync_seq > ?
           AND NOT EXISTS (
               SELECT 1 FROM collection_specs cs
               WHERE cs.collection_id = fs.collection_id
                 AND ((cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
                      OR cs.collection_role = 'system')
           )) AS feeds,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN entries e ON e.id = cs.collection_id
         WHERE e.sync_seq > ?
           AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collection_id = cs.collection_id)
           AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
           AND cs.collection_role != 'system') AS collections,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN entries e ON e.id = cs.collection_id
         WHERE e.sync_seq > ?
           AND ((cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
                OR cs.collection_role = 'system')) AS excluded_entries,
        (SELECT COUNT(*) FROM collection_entries WHERE sync_seq > ?) AS total_collection_entries,
        (SELECT COUNT(*)
         FROM collection_specs cs
         CROSS JOIN collection_entries ce ON ce.collection_id = cs.collection_id
         WHERE (cs.rule_json IS NOT NULL AND TRIM(cs.rule_json) != '')
           AND ce.sync_seq > ?) AS excluded_collection_entries,
        (SELECT COUNT(*) FROM collection_generators WHERE sync_seq > ?) AS collection_generators,
        (SELECT COUNT(*) FROM consumption_log WHERE sync_seq > ?) AS consumption_log,
        (SELECT COUNT(*) FROM comparisons WHERE sync_seq > ?) AS comparisons,
        (SELECT COUNT(*) FROM sync_tombstones WHERE sync_seq > ?) AS tombstones,
        (SELECT COUNT(*) FROM boards WHERE sync_seq > ?) AS boards,
        (SELECT COUNT(*) FROM board_item_states WHERE sync_seq > ?) AS board_item_states
";

/// Pushes `ORDER BY sync_seq ASC LIMIT ?` into each `UNION ALL` arm so SQLite uses each table's
/// `idx_*_sync_seq` index instead of scanning and sorting every row above `effective_since`.
/// Uses `OCTET_LENGTH(...)` for O(1) UTF-8 byte-size estimation without reading overflow pages.
pub(super) const PROBE_OUTGOING_CANDIDATES_SQL: &str = concat!(
    "SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                256 + OCTET_LENGTH(title) + COALESCE(OCTET_LENGTH(summary), 0)
                    + COALESCE((
                        SELECT MIN(OCTET_LENGTH(ec.content_html), 512000)
                        FROM entry_content ec WHERE ec.entry_id = entries.id
                    ), 0) AS est_bytes
         FROM entries
         WHERE sync_seq > ? AND ",
    exclude_dynamic_or_system_collection_sql!(),
    " ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT ce.sync_seq, 128 AS est_bytes
         FROM collection_entries ce
         LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE ce.sync_seq > ?
           AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
         ORDER BY ce.sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 AS est_bytes
         FROM collection_generators
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 + COALESCE(OCTET_LENGTH(notes), 0) AS est_bytes
         FROM consumption_log
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 + OCTET_LENGTH(ordering_json) AS est_bytes
         FROM comparisons
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 + OCTET_LENGTH(natural_key) AS est_bytes
         FROM sync_tombstones
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                512 + COALESCE((
                    SELECT SUM(
                        256 + OCTET_LENGTH(bi.title) + OCTET_LENGTH(bi.url)
                            + COALESCE(OCTET_LENGTH(bi.summary), 0)
                            + COALESCE(OCTET_LENGTH(bi.self_text_html), 0)
                    )
                    FROM board_items bi WHERE bi.board_id = boards.id
                ), 0) AS est_bytes
         FROM boards
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 128 AS est_bytes
         FROM board_item_states
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     ORDER BY sync_seq ASC
     LIMIT ?"
);

pub(super) const LIVE_MANUAL_COLLECTION_IDS_SQL: &str = "
    SELECT cs.collection_id
    FROM collection_specs cs
    JOIN entries c ON c.id = cs.collection_id
    WHERE cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
      AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
";

pub(super) const LIVE_COLLECTION_MEMBERS_FIRST_SQL: &str = "
    SELECT ce.entry_id, fs.feed_url
    FROM collection_entries ce
    CROSS JOIN entries e ON e.id = ce.entry_id
    LEFT JOIN feed_sources fs ON fs.collection_id = ce.entry_id
    WHERE ce.collection_id = ?
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
    ORDER BY ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

pub(super) const LIVE_COLLECTION_MEMBERS_AFTER_SQL: &str = "
    SELECT ce.entry_id, fs.feed_url
    FROM collection_entries ce
    CROSS JOIN entries e ON e.id = ce.entry_id
    LEFT JOIN feed_sources fs ON fs.collection_id = ce.entry_id
    WHERE ce.collection_id = ?
      AND ce.entry_id COLLATE BINARY > ?
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
    ORDER BY ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

const fn resolve_sync_reset_reason(
    clamped_since: i64,
    clock: &SyncClockRow,
    forced_reset_reason: Option<SyncResetReason>,
    peer_resync_min_retained_seq: i64,
) -> Option<SyncResetReason> {
    if let Some(reason) = forced_reset_reason {
        return Some(reason);
    }
    if clamped_since > 0 && clamped_since > clock.current_seq {
        return Some(SyncResetReason::RestoreRollback);
    }
    if clamped_since > 0
        && clamped_since < clock.min_retained_seq
        && peer_resync_min_retained_seq < clock.min_retained_seq
    {
        return Some(SyncResetReason::TombstonesPruned);
    }
    None
}

/// Computes the canonical SHA-256 hex digest over sorted `(collection_id, entry_id)` pairs.
///
/// Delegates to [`roche_core::identity::compute_collection_memberships_digest`].
#[cfg(test)]
#[must_use]
pub(super) fn compute_collection_memberships_digest(pairs: &[(String, String)]) -> String {
    roche_core::identity::compute_collection_memberships_digest(pairs)
}

fn empty_peer_sync_response(
    sync_seq: i64,
    server_hlc: String,
    sync_timestamp: DateTime<Utc>,
    reset_reason: Option<SyncResetReason>,
    active_peers: Vec<PeerNode>,
    collection_memberships_digest: Option<String>,
) -> PeerSyncResponse {
    PeerSyncResponse {
        server_peer_id: SERVER_PEER_ID.to_owned(),
        sync_seq,
        server_hlc,
        sync_timestamp,
        has_more: false,
        reset_required: reset_reason.is_some(),
        reset_reason,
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
        server_head_seq: Some(sync_seq),
        remaining_counts: None,
        accepts_gzip_requests: Some(true),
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
    let has_more =
        (byte_truncated || candidates.len() > max_page_changes) && last_seq < current_seq;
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

struct RefEntryBundleState<'a> {
    present_ids: HashSet<String>,
    future_ref_ids: HashSet<String>,
    excluded_ids: &'a HashSet<String>,
    cutoff_seq: i64,
    remaining_stub_budget: Option<usize>,
}

impl RefEntryBundleState<'_> {
    fn is_missing_selectable(&self, id: &str) -> bool {
        let trimmed = id.trim();
        !trimmed.is_empty()
            && trimmed != UP_NEXT_COLLECTION_ID
            && !self.present_ids.contains(trimmed)
            && !self.excluded_ids.contains(trimmed)
    }

    fn consume_fetched(&mut self, rows: &[RawSyncEntryRow], used_bytes: usize) {
        self.remaining_stub_budget =
            self.remaining_stub_budget.map(|budget| budget.saturating_sub(used_bytes));
        for row in rows {
            self.present_ids.insert(row.id.clone());
            self.future_ref_ids.insert(row.id.clone());
        }
    }
}

fn filter_non_public_feed_generators(
    non_public_feed_ids: &HashSet<String>,
    collection_generators: &mut Vec<SyncCollectionGeneratorRecord>,
) {
    if non_public_feed_ids.is_empty() {
        return;
    }
    collection_generators.retain(|g| !non_public_feed_ids.contains(&g.collection_id));
    for g in collection_generators {
        if g.current_entry_id
            .as_deref()
            .map(str::trim)
            .is_some_and(|id| non_public_feed_ids.contains(id))
        {
            g.current_entry_id = None;
            g.drawn_at = None;
        }
    }
}

fn filter_non_public_feed_refs(
    non_public_feed_ids: &HashSet<String>,
    collection_entries: &mut Vec<SyncCollectionEntryRecord>,
    consumption_log: &mut Vec<SyncConsumptionLogRecord>,
    comparisons: &mut Vec<SyncComparisonRecord>,
    raw_entries: &mut Vec<RawSyncEntryRow>,
) {
    if non_public_feed_ids.is_empty() {
        return;
    }
    collection_entries.retain(|ce| {
        !non_public_feed_ids.contains(&ce.collection_id)
            && !non_public_feed_ids.contains(&ce.entry_id)
    });
    consumption_log.retain(|log| !non_public_feed_ids.contains(&log.entry_id));
    comparisons.retain(|comp| {
        !comp
            .scope_collection_id
            .as_deref()
            .map(str::trim)
            .is_some_and(|id| non_public_feed_ids.contains(id))
            && !comp.ordering.iter().flatten().any(|id| non_public_feed_ids.contains(id.trim()))
    });
    raw_entries.retain(|row| !non_public_feed_ids.contains(&row.id));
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

fn order_entries_merge_targets_first(entries: Vec<SyncEntryRecord>) -> Vec<SyncEntryRecord> {
    if !entries.iter().any(|e| e.merged_into_id.as_deref().is_some_and(|s| !s.trim().is_empty())) {
        return entries;
    }
    let depths: Vec<usize> = {
        let targets_by_id: HashMap<&str, &str> = entries
            .iter()
            .filter_map(|e| {
                let target =
                    e.merged_into_id.as_deref().map(str::trim).filter(|s| !s.is_empty())?;
                Some((e.id.as_str(), target))
            })
            .collect();
        entries.iter().map(|e| merge_chain_depth(&e.id, &targets_by_id)).collect()
    };
    let mut indexed: Vec<(usize, usize, SyncEntryRecord)> = depths
        .into_iter()
        .zip(entries)
        .enumerate()
        .map(|(idx, (depth, entry))| (depth, idx, entry))
        .collect();
    indexed.sort_by_key(|(depth, idx, _)| (*depth, *idx));
    indexed.into_iter().map(|(_, _, entry)| entry).collect()
}

fn collect_missing_generator_entry_ids(
    state: &RefEntryBundleState<'_>,
    collection_generators: &[SyncCollectionGeneratorRecord],
) -> Vec<String> {
    let mut missing = HashSet::new();
    let mut push_ref = |id: &str| {
        if state.is_missing_selectable(id) {
            missing.insert(id.trim().to_owned());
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

fn collect_missing_merge_targets(
    rows: &[RawSyncEntryRow],
    state: &RefEntryBundleState<'_>,
) -> Vec<String> {
    let mut missing = HashSet::new();
    for row in rows {
        if let Some(target) = row
            .merged_into_id
            .as_deref()
            .map(str::trim)
            .filter(|target| state.is_missing_selectable(target))
        {
            missing.insert(target.to_owned());
        }
    }
    missing.into_iter().collect()
}

fn collect_missing_referenced_entry_ids(
    state: &RefEntryBundleState<'_>,
    raw_entries: &[RawSyncEntryRow],
    collection_entries: &[SyncCollectionEntryRecord],
    collection_generators: &[SyncCollectionGeneratorRecord],
    consumption_log: &[SyncConsumptionLogRecord],
    comparisons: &[SyncComparisonRecord],
) -> Vec<String> {
    let mut missing = HashSet::new();
    let mut push_ref = |id: &str| {
        if state.is_missing_selectable(id) {
            missing.insert(id.trim().to_owned());
        }
    };

    for row in raw_entries {
        if let Some(ref target) = row.merged_into_id {
            push_ref(target);
        }
    }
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

#[cfg(test)]
mod tests {
    use super::{
        EntryKind, SyncCandidateRow, SyncEntryRecord, compute_sync_page_cutoff,
        order_entries_merge_targets_first,
    };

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

    #[test]
    fn compute_sync_page_cutoff_never_sets_has_more_at_current_seq() {
        // Duplicate sync_seq == current_seq rows exceeding byte budget must NOT set has_more.
        let byte_overflow_at_head = vec![
            SyncCandidateRow { sync_seq: 20, est_bytes: 1_000 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 1_000 },
        ];
        let (cutoff, has_more, _) =
            compute_sync_page_cutoff(&byte_overflow_at_head, 10, 20, 100, 1_500);
        assert_eq!(cutoff, 20);
        assert!(!has_more);

        // Duplicate sync_seq == current_seq rows exceeding max_page_changes must NOT set has_more.
        let count_overflow_at_head = vec![
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
            SyncCandidateRow { sync_seq: 20, est_bytes: 128 },
        ];
        let (cutoff2, has_more2, _) =
            compute_sync_page_cutoff(&count_overflow_at_head, 10, 20, 2, 1_000_000);
        assert_eq!(cutoff2, 20);
        assert!(!has_more2);

        // Truncating strictly below current_seq still sets has_more = true.
        let multi_seq = vec![
            SyncCandidateRow { sync_seq: 11, est_bytes: 1_000 },
            SyncCandidateRow { sync_seq: 12, est_bytes: 1_000 },
        ];
        let (cutoff3, has_more3, _) = compute_sync_page_cutoff(&multi_seq, 10, 12, 100, 1_500);
        assert_eq!(cutoff3, 11);
        assert!(has_more3);
    }

    #[tokio::test]
    async fn probe_outgoing_candidates_uses_sync_seq_indexes_in_every_arm() {
        let db = crate::db::Db::connect("sqlite::memory:").await.expect("in-memory db");
        let explain_sql = format!("EXPLAIN QUERY PLAN {}", super::PROBE_OUTGOING_CANDIDATES_SQL);
        let mut query =
            sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql));
        for _ in 0..8 {
            query = query.bind(0_i64).bind(2_001_i64);
        }
        let plan_rows = query.bind(2_001_i64).fetch_all(db.pool()).await.expect("explain plan");
        let details: Vec<&str> = plan_rows.iter().map(|(_, _, _, d)| d.as_str()).collect();
        let joined = details.join("\n");

        for expected_idx in [
            "idx_entries_sync_seq",
            "idx_collection_entries_sync_seq_collection",
            "idx_collection_generators_sync_seq",
            "idx_consumption_log_sync_seq",
            "idx_comparisons_sync_seq",
            "idx_sync_tombstones_sync_seq",
            "idx_boards_sync_seq",
            "idx_board_item_states_sync_seq",
        ] {
            assert!(
                joined.contains(expected_idx),
                "expected query plan to use {expected_idx}:\n{joined}"
            );
        }
        assert!(
            joined.contains("USING COVERING INDEX idx_collection_entries_sync_seq_collection"),
            "expected collection_entries arm to use covering index:\n{joined}"
        );
        assert!(
            !details.iter().any(|d| d.starts_with("SCAN ") && !d.starts_with("SCAN (subquery-")),
            "expected no real-table SCAN in candidate probe plan:\n{joined}"
        );
    }

    #[tokio::test]
    async fn remaining_sync_counts_uses_sync_seq_indexes_for_all_tables() {
        let db = crate::db::Db::connect("sqlite::memory:").await.expect("in-memory db");
        let explain_sql = format!("EXPLAIN QUERY PLAN {}", super::REMAINING_SYNC_COUNTS_SQL);
        let mut query =
            sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql));
        for _ in 0..super::REMAINING_SYNC_COUNTS_BIND_COUNT {
            query = query.bind(0_i64);
        }
        let plan_rows = query.fetch_all(db.pool()).await.expect("explain plan");
        let details: Vec<&str> = plan_rows.iter().map(|(_, _, _, d)| d.as_str()).collect();
        let joined = details.join("\n");

        for expected_idx in [
            "idx_entries_sync_seq",
            "idx_collection_entries_sync_seq_collection",
            "idx_collection_generators_sync_seq",
            "idx_consumption_log_sync_seq",
            "idx_comparisons_sync_seq",
            "idx_sync_tombstones_sync_seq",
            "idx_boards_sync_seq",
            "idx_board_item_states_sync_seq",
        ] {
            let covering = format!("USING COVERING INDEX {expected_idx}");
            assert!(
                joined.contains(&covering),
                "expected remaining_counts query plan to use {covering}:\n{joined}"
            );
        }
        assert!(
            !joined.contains("USING INDEX idx_entries_sync_seq")
                && !joined.contains("USING INDEX idx_collection_entries_sync_seq_collection"),
            "expected no non-covering sync_seq heap scan in remaining_counts plan:\n{joined}"
        );
        assert!(
            !details.iter().any(|d| {
                d.starts_with("SCAN ")
                    && *d != "SCAN CONSTANT ROW"
                    && !d.starts_with("SCAN fs")
                    && !d.starts_with("SCAN feed_sources")
                    && !d.starts_with("SCAN cs")
                    && !d.starts_with("SCAN collection_specs")
            }),
            "expected no large-table SCAN in remaining_counts query plan:\n{joined}"
        );
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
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
            super::load_entry_content_map(&mut conn, &ids).await.expect("hydrate content map");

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
