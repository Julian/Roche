use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    boards::{BOARD_STATE_GRACE_HOURS, BoardOrderMode, BoardType},
    crdt::{PollTelemetrySnapshot, truncate_utf8_bytes},
    feeds::is_url_placeholder_feed_title,
    hlc::HlcTimestamp,
    hrw::{PeerNode, SERVER_PEER_ID},
    identity::{
        CollectionMembershipsDigestHasher, UP_NEXT_COLLECTION_ID, collection_entry_natural_key,
    },
    simulcast::{EntryLinkOrigin, FeedLinkOrigin, LinkStatus},
    url_guard::{is_syncable_item_url, is_syncable_public_url, is_syncable_tombstone},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    CachedMembershipDigest, MembershipDigestCache, MembershipDigestCacheKey, SyncRepo,
    merge_in::EchoSkipFilter,
    models::{
        MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS, MAX_SYNC_INLINE_HTML_BYTES, PeerSyncResponse,
        SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
        SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
        SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
        SyncConsumptionLogRecord, SyncEntityCounts, SyncEntryContent, SyncEntryLinkRecord,
        SyncEntryRecord, SyncEntryState, SyncFeedLinkRecord, SyncFeedSource,
        SyncMembershipRepairRequest, SyncMembershipRepairResponse, SyncResetReason,
        format_sync_volume_boost,
    },
    tombstones::SyncTombstone,
};
use crate::{
    db::{
        ActivityEntityType, CollectionRole, ContentType, DbError, DbResult as Result,
        EntryIdentifier, EntryKind, FeedType, InboxState,
        query_util::{
            SQLITE_BIND_CHUNK, fetch_chunked_by_ids, fetch_chunked_scalar_by_ids,
            fetch_chunked_with_builder, push_bound_id_list,
        },
    },
    domain::{NewEpisodesAction, PodcastFeedSettings, VolumeBoost},
};

macro_rules! sync_entry_columns {
    () => {
        "id, kind, title, creators_json, url, published_at, release_year, \
         summary, thumbnail_url, metadata_json, merged_into_id, \
         created_at, updated_at, hlc, sync_seq, content_sync_seq"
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
    published_at: Option<UtcDateTime>,
    release_year: Option<i32>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    metadata_json: String,
    merged_into_id: Option<String>,
    created_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
    content_sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingCollectionEntryRow {
    collection_id: String,
    entry_id: String,
    position: Option<f64>,
    added_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingGeneratorRow {
    collection_id: String,
    enabled: bool,
    current_entry_id: Option<String>,
    drawn_at: Option<UtcDateTime>,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingConsumptionLogRow {
    id: String,
    entry_id: String,
    ts: UtcDateTime,
    status: crate::db::ConsumptionStatus,
    notes: Option<String>,
    created_at: Option<UtcDateTime>,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingTombstoneRow {
    entity_type: ActivityEntityType,
    natural_key: String,
    deleted_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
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
    feed_links: i64,
    entry_links: i64,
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
struct RawSyncComparisonRow {
    id: String,
    ts: UtcDateTime,
    scope_collection_id: Option<String>,
    ordering_json: String,
    created_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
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
struct RawSyncBoardItemRow {
    board_id: String,
    external_id: String,
    rank: i64,
    title: String,
    url: String,
    discussion_url: Option<String>,
    author: Option<String>,
    domain: Option<String>,
    published_at: Option<UtcDateTime>,
    score: Option<i64>,
    comment_count: Option<i64>,
    summary: Option<String>,
    self_text_html: Option<String>,
    metadata_json: String,
    fetched_at: UtcDateTime,
}

#[derive(sqlx::FromRow)]
struct RawSyncBoardItemStateRow {
    board_id: String,
    external_id: String,
    seen_at: Option<UtcDateTime>,
    dismissed_at: Option<UtcDateTime>,
    last_seen_in_snapshot_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
    board_source_url: String,
    in_snapshot: bool,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingFeedLinkRow {
    feed_a_id: String,
    feed_b_id: String,
    status: LinkStatus,
    origin: FeedLinkOrigin,
    static_video_feed_id: Option<String>,
    created_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawOutgoingEntryLinkRow {
    entry_a_id: String,
    entry_b_id: String,
    status: LinkStatus,
    origin: EntryLinkOrigin,
    confidence: Option<f64>,
    created_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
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
    feed_links: Vec<SyncFeedLinkRecord>,
    entry_links: Vec<SyncEntryLinkRecord>,
}

impl SyncPageDelta {
    const fn is_empty(&self) -> bool {
        self.entries.is_empty()
            && self.collection_entries.is_empty()
            && self.collection_generators.is_empty()
            && self.consumption_log.is_empty()
            && self.comparisons.is_empty()
            && self.tombstones.is_empty()
            && self.boards.is_empty()
            && self.board_item_states.is_empty()
            && self.feed_links.is_empty()
            && self.entry_links.is_empty()
    }
}

pub(super) struct OutgoingSyncOptions<'a> {
    pub requested_since_seq: i64,
    pub max_page_changes: usize,
    pub page_budget: usize,
    pub server_hlc: String,
    pub now: UtcDateTime,
    pub forced_reset_reason: Option<SyncResetReason>,
    pub peer_resync_min_retained_seq: i64,
    pub peer_paging_floor_seq: i64,
    pub peer_paging_target_seq: i64,
    pub echo_filter: Option<&'a EchoSkipFilter>,
}

/// Resolves the sequence watermark used to decide whether inline `entry_content` / `board_items`
/// payloads can be omitted on incremental pulls without losing content across multi-page syncs.
pub(super) const fn resolve_content_since(
    effective_since: i64,
    peer_paging_floor_seq: i64,
    peer_paging_target_seq: i64,
) -> i64 {
    if effective_since <= 0 {
        0
    } else if effective_since < peer_paging_target_seq {
        let floor = if peer_paging_floor_seq < 0 { 0 } else { peer_paging_floor_seq };
        if floor < effective_since { floor } else { effective_since }
    } else {
        effective_since
    }
}

pub(super) fn bind_probe_outgoing_candidates<O>(
    query: sqlx::query::QueryAs<'_, Sqlite, O, sqlx::sqlite::SqliteArguments>,
    effective_since: i64,
    content_since: i64,
    probe_limit: i64,
) -> sqlx::query::QueryAs<'_, Sqlite, O, sqlx::sqlite::SqliteArguments> {
    query
        // entries
        .bind(content_since)
        .bind(content_since)
        .bind(effective_since)
        .bind(probe_limit)
        // collection_entries
        .bind(effective_since)
        .bind(probe_limit)
        // collection_generators
        .bind(effective_since)
        .bind(probe_limit)
        // consumption_log
        .bind(effective_since)
        .bind(probe_limit)
        // comparisons
        .bind(effective_since)
        .bind(probe_limit)
        // sync_tombstones
        .bind(effective_since)
        .bind(probe_limit)
        // boards
        .bind(content_since)
        .bind(content_since)
        .bind(effective_since)
        .bind(probe_limit)
        // board_item_states
        .bind(effective_since)
        .bind(probe_limit)
        // feed_links
        .bind(effective_since)
        .bind(probe_limit)
        // entry_links
        .bind(effective_since)
        .bind(probe_limit)
        // outer limit
        .bind(probe_limit)
}

impl SyncRepo<'_> {
    pub(super) async fn collect_peer_sync_response_with_options(
        &self,
        opts: OutgoingSyncOptions<'_>,
    ) -> Result<PeerSyncResponse> {
        let tx = crate::db::begin_read(self.pool).await?;
        self.collect_peer_sync_response_in_tx_with_options(tx, opts).await
    }

    #[cfg(test)]
    pub(crate) async fn collect_peer_sync_response_with_budget(
        &self,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: UtcDateTime,
    ) -> Result<PeerSyncResponse> {
        self.collect_peer_sync_response_with_options(OutgoingSyncOptions {
            requested_since_seq,
            max_page_changes,
            page_budget,
            server_hlc,
            now,
            forced_reset_reason: None,
            peer_resync_min_retained_seq: 0,
            peer_paging_floor_seq: 0,
            peer_paging_target_seq: 0,
            echo_filter: None,
        })
        .await
    }

    #[cfg(test)]
    #[allow(clippy::too_many_arguments)]
    pub(super) async fn collect_peer_sync_response_in_tx_cached(
        &self,
        tx: crate::db::ReadTx<'_>,
        requested_since_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        server_hlc: String,
        now: UtcDateTime,
        forced_reset_reason: Option<SyncResetReason>,
        peer_resync_min_retained_seq: i64,
    ) -> Result<PeerSyncResponse> {
        self.collect_peer_sync_response_in_tx_with_options(
            tx,
            OutgoingSyncOptions {
                requested_since_seq,
                max_page_changes,
                page_budget,
                server_hlc,
                now,
                forced_reset_reason,
                peer_resync_min_retained_seq,
                peer_paging_floor_seq: 0,
                peer_paging_target_seq: 0,
                echo_filter: None,
            },
        )
        .await
    }

    #[allow(clippy::too_many_lines)]
    pub(super) async fn collect_peer_sync_response_in_tx_with_options(
        &self,
        mut tx: crate::db::ReadTx<'_>,
        opts: OutgoingSyncOptions<'_>,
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

        let clamped_since = opts.requested_since_seq.max(0);
        let reset_reason = resolve_sync_reset_reason(
            clamped_since,
            &clock,
            opts.forced_reset_reason,
            opts.peer_resync_min_retained_seq,
        );
        let reset_required = reset_reason.is_some();
        let effective_since = if reset_required { 0 } else { clamped_since };
        let content_since = resolve_content_since(
            effective_since,
            opts.peer_paging_floor_seq,
            opts.peer_paging_target_seq,
        );
        let active_echo_filter = if reset_required { None } else { opts.echo_filter };

        let active_peers = Self::list_active_peers_in_tx(tx.conn(), opts.now).await?;
        if effective_since >= clock.current_seq {
            return Self::finish_empty_peer_sync_response(
                tx,
                clock.current_seq,
                opts.server_hlc,
                opts.now,
                reset_reason,
                active_peers,
                digest_cache_key,
                self.memberships_digest_cache,
            )
            .await;
        }

        let mut scan_since = effective_since;
        let (cutoff_seq, has_more, delta) = loop {
            let candidates = Self::probe_outgoing_candidates_in_tx(
                tx.conn(),
                scan_since,
                content_since,
                opts.max_page_changes,
            )
            .await?;
            if candidates.is_empty() {
                return Self::finish_empty_peer_sync_response(
                    tx,
                    clock.current_seq,
                    opts.server_hlc,
                    opts.now,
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
                scan_since,
                content_since,
                clock.current_seq,
                opts.max_page_changes,
                opts.page_budget,
                opts.now,
                active_echo_filter,
            )
            .await?;
            if delta.is_empty()
                && has_more
                && cutoff_seq > scan_since
                && active_echo_filter.is_some_and(|filter| cutoff_seq <= filter.post_merge_seq)
            {
                scan_since = cutoff_seq;
                continue;
            }
            break (cutoff_seq, has_more, delta);
        };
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
            server_hlc: opts.server_hlc,
            sync_timestamp: opts.now,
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
            feed_links: delta.feed_links,
            entry_links: delta.entry_links,
            collection_memberships_digest,
            server_head_seq: Some(clock.current_seq),
            remaining_counts,
            accepts_gzip_requests: Some(true),
        })
    }

    #[allow(clippy::too_many_arguments)]
    async fn load_shrinking_sync_page_in_tx(
        conn: &mut SqliteConnection,
        candidates: &[SyncCandidateRow],
        effective_since: i64,
        content_since: i64,
        current_seq: i64,
        max_page_changes: usize,
        page_budget: usize,
        now: UtcDateTime,
        echo_filter: Option<&EchoSkipFilter>,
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
                content_since,
                cutoff_seq,
                stub_budget,
                now,
                &non_public_feed_ids,
                echo_filter,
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
            feed_links: to_u64(row.feed_links),
            entry_links: to_u64(row.entry_links),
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
        now: UtcDateTime,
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
        content_since: i64,
        max_page_changes: usize,
    ) -> Result<Vec<SyncCandidateRow>> {
        let probe_limit = i64::try_from(max_page_changes.saturating_add(1)).unwrap_or(i64::MAX);
        let query = bind_probe_outgoing_candidates(
            sqlx::query_as::<_, SyncCandidateRow>(PROBE_OUTGOING_CANDIDATES_SQL),
            effective_since,
            content_since,
            probe_limit,
        );
        let rows = query.fetch_all(&mut *conn).await?;
        Ok(rows)
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)]
    async fn load_sync_page_delta_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        content_since: i64,
        cutoff_seq: i64,
        stub_budget: Option<usize>,
        now: UtcDateTime,
        non_public_feed_ids: &HashSet<String>,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Option<SyncPageDelta>> {
        let mut collection_entries = Self::load_outgoing_collection_entries_in_tx(
            conn,
            effective_since,
            cutoff_seq,
            echo_filter,
        )
        .await?;
        let mut collection_generators =
            Self::load_outgoing_generators_in_tx(conn, effective_since, cutoff_seq, echo_filter)
                .await?;
        filter_non_public_feed_generators(non_public_feed_ids, &mut collection_generators);
        Self::append_missing_generator_memberships_in_tx(
            conn,
            &mut collection_entries,
            &collection_generators,
        )
        .await?;

        let mut consumption_log = Self::load_outgoing_consumption_log_in_tx(
            conn,
            effective_since,
            cutoff_seq,
            echo_filter,
        )
        .await?;
        let mut comparisons =
            Self::load_comparisons_in_tx(conn, effective_since, cutoff_seq, echo_filter).await?;
        let tombstones =
            Self::load_outgoing_tombstones_in_tx(conn, effective_since, cutoff_seq, echo_filter)
                .await?;
        let mut feed_links =
            Self::load_outgoing_feed_links_in_tx(conn, effective_since, cutoff_seq, echo_filter)
                .await?;
        let mut entry_links =
            Self::load_outgoing_entry_links_in_tx(conn, effective_since, cutoff_seq, echo_filter)
                .await?;
        let mut raw_entries =
            Self::load_outgoing_raw_entries_in_tx(conn, effective_since, cutoff_seq, echo_filter)
                .await?;

        filter_non_public_feed_refs(
            non_public_feed_ids,
            &mut collection_entries,
            &mut consumption_log,
            &mut comparisons,
            &mut feed_links,
            &mut entry_links,
            &mut raw_entries,
        );
        let (pure_private_drop_ids, mut force_content_ids) =
            Self::filter_pure_private_feed_entries_and_links_in_tx(
                conn,
                &mut raw_entries,
                &mut entry_links,
                non_public_feed_ids,
            )
            .await?;
        let mut excluded_for_refs: HashSet<String> = non_public_feed_ids.clone();
        excluded_for_refs.extend(pure_private_drop_ids);

        let Some((future_ref_ids, gen_ref_ids)) = Self::append_referenced_entries_in_tx(
            conn,
            &mut raw_entries,
            &excluded_for_refs,
            &collection_entries,
            &collection_generators,
            &consumption_log,
            &comparisons,
            &feed_links,
            &entry_links,
            cutoff_seq,
            stub_budget,
        )
        .await?
        else {
            return Ok(None);
        };
        force_content_ids.extend(gen_ref_ids);

        let (entries, skipped_feed_ids) = Self::hydrate_outgoing_entries(
            conn,
            raw_entries,
            &future_ref_ids,
            content_since,
            &force_content_ids,
            None,
        )
        .await?;
        if !skipped_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !skipped_feed_ids.contains(&ce.collection_id)
                    && !skipped_feed_ids.contains(&ce.entry_id)
            });
            feed_links.retain(|fl| {
                !skipped_feed_ids.contains(&fl.feed_a_id)
                    && !skipped_feed_ids.contains(&fl.feed_b_id)
            });
            entry_links.retain(|el| {
                !skipped_feed_ids.contains(&el.entry_a_id)
                    && !skipped_feed_ids.contains(&el.entry_b_id)
            });
        }
        let (boards, board_item_states) = Self::load_outgoing_boards_and_states_in_tx(
            conn,
            effective_since,
            content_since,
            cutoff_seq,
            now,
            echo_filter,
        )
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
            feed_links,
            entry_links,
        }))
    }

    async fn load_outgoing_feed_links_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncFeedLinkRecord>> {
        let rows: Vec<RawOutgoingFeedLinkRow> = sqlx::query_as(
            "SELECT feed_a_id, feed_b_id, status, origin, static_video_feed_id,
                    created_at, updated_at, hlc, sync_seq
             FROM feed_links
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows
            .into_iter()
            .filter(|row| {
                !echo_filter
                    .is_some_and(|f| f.skip_feed_link(&row.feed_a_id, &row.feed_b_id, row.sync_seq))
            })
            .map(|row| SyncFeedLinkRecord {
                feed_a_id: row.feed_a_id,
                feed_b_id: row.feed_b_id,
                status: row.status,
                origin: row.origin,
                static_video_feed_id: row.static_video_feed_id,
                created_at: row.created_at,
                updated_at: row.updated_at,
                hlc: row.hlc,
            })
            .collect())
    }

    async fn load_outgoing_entry_links_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncEntryLinkRecord>> {
        let rows: Vec<RawOutgoingEntryLinkRow> = sqlx::query_as(
            "SELECT entry_a_id, entry_b_id, status, origin, confidence,
                    created_at, updated_at, hlc, sync_seq
             FROM entry_links
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows
            .into_iter()
            .filter(|row| {
                !echo_filter.is_some_and(|f| {
                    f.skip_entry_link(&row.entry_a_id, &row.entry_b_id, row.sync_seq)
                })
            })
            .map(|row| SyncEntryLinkRecord {
                entry_a_id: row.entry_a_id,
                entry_b_id: row.entry_b_id,
                status: row.status,
                origin: row.origin,
                confidence: row.confidence,
                created_at: row.created_at,
                updated_at: row.updated_at,
                hlc: row.hlc,
            })
            .collect())
    }

    async fn load_outgoing_collection_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncCollectionEntryRecord>> {
        let rows: Vec<RawOutgoingCollectionEntryRow> = sqlx::query_as(
            "SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc, ce.sync_seq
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
        Ok(rows
            .into_iter()
            .filter(|row| {
                !echo_filter.is_some_and(|f| {
                    f.skip_collection_entry(&row.collection_id, &row.entry_id, row.sync_seq)
                })
            })
            .map(|row| SyncCollectionEntryRecord {
                collection_id: row.collection_id,
                entry_id: row.entry_id,
                position: row.position,
                added_at: row.added_at,
                hlc: row.hlc,
            })
            .collect())
    }

    async fn load_outgoing_generators_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncCollectionGeneratorRecord>> {
        let rows: Vec<RawOutgoingGeneratorRow> = sqlx::query_as(
            "SELECT collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc, sync_seq
             FROM collection_generators
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows
            .into_iter()
            .filter(|row| {
                !echo_filter.is_some_and(|f| f.skip_generator(&row.collection_id, row.sync_seq))
            })
            .map(|row| SyncCollectionGeneratorRecord {
                collection_id: row.collection_id,
                enabled: row.enabled,
                current_entry_id: row.current_entry_id,
                drawn_at: row.drawn_at,
                updated_at: row.updated_at,
                hlc: row.hlc,
            })
            .collect())
    }

    async fn load_outgoing_consumption_log_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncConsumptionLogRecord>> {
        let rows: Vec<RawOutgoingConsumptionLogRow> = sqlx::query_as(
            "SELECT id, entry_id, ts, status, notes, created_at, hlc, sync_seq
             FROM consumption_log
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows
            .into_iter()
            .filter(|row| {
                !echo_filter.is_some_and(|f| f.skip_consumption_log(&row.id, row.sync_seq))
            })
            .map(|row| SyncConsumptionLogRecord {
                id: row.id,
                entry_id: row.entry_id,
                ts: row.ts,
                status: row.status,
                notes: row.notes,
                created_at: row.created_at,
                hlc: row.hlc,
            })
            .collect())
    }

    async fn load_outgoing_raw_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<RawSyncEntryRow>> {
        let mut rows: Vec<RawSyncEntryRow> = sqlx::query_as(concat!(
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
        if let Some(filter) = echo_filter {
            rows.retain(|row| !filter.skip_entry(&row.id, row.sync_seq));
        }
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

    #[allow(clippy::too_many_lines)]
    async fn classify_private_feed_entries_in_tx(
        conn: &mut SqliteConnection,
        candidate_ids: &[String],
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<(HashSet<String>, HashSet<String>)> {
        if non_public_feed_ids.is_empty() || candidate_ids.is_empty() {
            return Ok((HashSet::new(), HashSet::new()));
        }
        let memberships: Vec<(String, String)> = fetch_chunked_by_ids(
            conn,
            candidate_ids,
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
            return Ok((HashSet::new(), HashSet::new()));
        }

        let mut surviving_private_members = in_private_feed.clone();
        let mut remaining: Vec<String> =
            in_private_feed.into_iter().filter(|id| !in_syncable_collection.contains(id)).collect();
        if remaining.is_empty() {
            return Ok((HashSet::new(), surviving_private_members));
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
            return Ok((HashSet::new(), surviving_private_members));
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
            return Ok((HashSet::new(), surviving_private_members));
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
            return Ok((HashSet::new(), surviving_private_members));
        }

        let comparison_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT entry_id FROM comparison_entries WHERE entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, comparison_matches);

        let drop_ids: HashSet<String> = remaining.into_iter().collect();
        if !drop_ids.is_empty() {
            surviving_private_members.retain(|id| !drop_ids.contains(id));
        }
        Ok((drop_ids, surviving_private_members))
    }

    async fn filter_pure_private_feed_entries_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<HashSet<String>> {
        if non_public_feed_ids.is_empty() || raw_entries.is_empty() {
            return Ok(HashSet::new());
        }
        let entry_ids: Vec<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let (drop_ids, surviving_private_members) =
            Self::classify_private_feed_entries_in_tx(conn, &entry_ids, non_public_feed_ids)
                .await?;
        if !drop_ids.is_empty() {
            raw_entries.retain(|row| !drop_ids.contains(&row.id));
        }
        Ok(surviving_private_members)
    }

    /// Drops pure private-feed entries from `raw_entries` AND drops any `entry_links` referencing
    /// pure private-feed entries BEFORE `append_referenced_entries_in_tx`, ensuring private-feed
    /// entries are never pulled back as stubs or emitted as dangling links.
    async fn filter_pure_private_feed_entries_and_links_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        entry_links: &mut Vec<SyncEntryLinkRecord>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<(HashSet<String>, HashSet<String>)> {
        if non_public_feed_ids.is_empty() || (raw_entries.is_empty() && entry_links.is_empty()) {
            return Ok((HashSet::new(), HashSet::new()));
        }
        let mut seen: HashSet<String> =
            HashSet::with_capacity(raw_entries.len() + entry_links.len() * 2);
        let mut candidate_ids: Vec<String> =
            Vec::with_capacity(raw_entries.len() + entry_links.len() * 2);
        for row in raw_entries.iter() {
            if seen.insert(row.id.clone()) {
                candidate_ids.push(row.id.clone());
            }
        }
        for link in entry_links.iter() {
            if seen.insert(link.entry_a_id.clone()) {
                candidate_ids.push(link.entry_a_id.clone());
            }
            if seen.insert(link.entry_b_id.clone()) {
                candidate_ids.push(link.entry_b_id.clone());
            }
        }
        let (drop_ids, surviving_private_members) =
            Self::classify_private_feed_entries_in_tx(conn, &candidate_ids, non_public_feed_ids)
                .await?;
        if !drop_ids.is_empty() {
            raw_entries.retain(|row| !drop_ids.contains(&row.id));
            entry_links.retain(|el| {
                !drop_ids.contains(&el.entry_a_id) && !drop_ids.contains(&el.entry_b_id)
            });
        }
        Ok((drop_ids, surviving_private_members))
    }

    async fn load_outgoing_boards_and_states_in_tx(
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
                    f.skip_board_item_state(&row.board_id, &row.external_id, row.sync_seq)
                }) && is_syncable_public_url(&row.board_source_url)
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
            raw_boards.retain(|b| !filter.skip_board(&b.id, b.sync_seq));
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
        feed_links: &[SyncFeedLinkRecord],
        entry_links: &[SyncEntryLinkRecord],
        cutoff_seq: i64,
        stub_budget: Option<usize>,
    ) -> Result<Option<(HashSet<String>, HashSet<String>)>> {
        let mut state = RefEntryBundleState {
            present_ids: raw_entries.iter().map(|r| r.id.clone()).collect(),
            future_ref_ids: HashSet::new(),
            excluded_ids,
            cutoff_seq,
            remaining_stub_budget: stub_budget,
        };
        let mut gen_ref_ids: HashSet<String> = HashSet::new();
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
            gen_ref_ids.extend(extra_gen.iter().map(|r| r.id.clone()));
            raw_entries.extend(extra_gen);
        }

        let missing_refs = collect_missing_referenced_entry_ids(
            &state,
            raw_entries,
            collection_entries,
            collection_generators,
            consumption_log,
            comparisons,
            feed_links,
            entry_links,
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
        Ok(Some((state.future_ref_ids, gen_ref_ids)))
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
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncTombstone>> {
        let rows: Vec<RawOutgoingTombstoneRow> = sqlx::query_as(
            "SELECT entity_type, natural_key, deleted_at, hlc, sync_seq
             FROM sync_tombstones
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        Ok(rows
            .into_iter()
            .filter(|t| {
                !echo_filter
                    .is_some_and(|f| f.skip_tombstone(t.entity_type, &t.natural_key, t.sync_seq))
                    && is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key)
            })
            .map(|t| SyncTombstone {
                entity_type: t.entity_type,
                natural_key: t.natural_key,
                deleted_at: t.deleted_at,
                hlc: t.hlc,
            })
            .collect())
    }

    async fn load_comparisons_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncComparisonRecord>> {
        let raw_comparisons: Vec<RawSyncComparisonRow> = sqlx::query_as(
            "SELECT id, ts, scope_collection_id, ordering_json, created_at, hlc, sync_seq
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
            .filter(|row| !echo_filter.is_some_and(|f| f.skip_comparison(&row.id, row.sync_seq)))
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
        let mut missing_pairs: Vec<(String, String)> = Vec::new();
        for generator in collection_generators {
            let Some(cur_id) =
                generator.current_entry_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
            else {
                continue;
            };
            let key = (generator.collection_id.clone(), cur_id.to_owned());
            if seen.insert(key.clone()) {
                missing_pairs.push(key);
            }
        }
        for chunk in missing_pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(cid, eid) AS (");
            qb.push_values(chunk, |mut b, (cid, eid)| {
                b.push_bind(cid).push_bind(eid);
            });
            qb.push(
                ") SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
                   FROM k
                   JOIN collection_entries ce
                     ON ce.collection_id = k.cid AND ce.entry_id = k.eid
                   LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                   WHERE cs.rule_json IS NULL OR TRIM(cs.rule_json) = ''
                   ORDER BY ce.collection_id ASC, ce.entry_id ASC",
            );
            let rows: Vec<SyncCollectionEntryRecord> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            collection_entries.extend(rows);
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

    /// Targeted anti-entropy repair returning exact live memberships, generators, tombstones, and
    /// full-content entries (including merge-redirect targets) for a bounded set of drifted
    /// `(collection_id, entry_id)` pairs and generator collection IDs inside a single lock-free
    /// `ReadTx`.
    pub async fn repair_collection_memberships(
        &self,
        req: &SyncMembershipRepairRequest,
    ) -> Result<SyncMembershipRepairResponse> {
        self.repair_collection_memberships_with_html_cap(req, MAX_REPAIR_CONTENT_HTML_BYTES).await
    }

    pub(super) async fn repair_collection_memberships_with_html_cap(
        &self,
        req: &SyncMembershipRepairRequest,
        max_total_html_bytes: usize,
    ) -> Result<SyncMembershipRepairResponse> {
        if req.pairs.len() > MAX_REPAIR_PAIRS {
            return Err(DbError::InvalidInput(format!(
                "Repair request exceeds maximum pairs limit ({MAX_REPAIR_PAIRS})"
            )));
        }
        if req.generator_collection_ids.len() > MAX_REPAIR_GENERATORS {
            return Err(DbError::InvalidInput(format!(
                "Repair request exceeds maximum generators limit ({MAX_REPAIR_GENERATORS})"
            )));
        }

        let mut tx = crate::db::begin_read(self.pool).await?;
        let (sync_seq, last_hlc): (i64, String) =
            sqlx::query_as("SELECT current_seq, last_hlc FROM sync_clock WHERE id = 1")
                .fetch_one(tx.conn())
                .await?;
        let now = crate::util::clock::now_utc();
        let server_hlc = if last_hlc.is_empty() {
            HlcTimestamp::new(now.timestamp_millis(), 0, SERVER_PEER_ID).encode()
        } else {
            last_hlc
        };

        let non_public_feed_ids = Self::load_non_public_feed_ids_in_tx(tx.conn()).await?;
        let pairs = deduplicate_repair_pairs(&req.pairs, &non_public_feed_ids);
        let gen_ids =
            deduplicate_repair_gen_ids(&req.generator_collection_ids, &non_public_feed_ids);

        if pairs.is_empty() && gen_ids.is_empty() {
            tx.commit().await?;
            return Ok(SyncMembershipRepairResponse {
                server_peer_id: SERVER_PEER_ID.to_owned(),
                sync_seq,
                server_hlc,
                sync_timestamp: now,
                entries: Vec::new(),
                collection_entries: Vec::new(),
                collection_generators: Vec::new(),
                tombstones: Vec::new(),
            });
        }

        let mut collection_entries =
            Self::load_repair_collection_entries_in_tx(tx.conn(), &pairs).await?;
        let mut collection_generators =
            Self::load_repair_generators_in_tx(tx.conn(), &gen_ids).await?;
        filter_non_public_feed_generators(&non_public_feed_ids, &mut collection_generators);
        Self::append_missing_generator_memberships_in_tx(
            tx.conn(),
            &mut collection_entries,
            &collection_generators,
        )
        .await?;
        if !non_public_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !non_public_feed_ids.contains(&ce.collection_id)
                    && !non_public_feed_ids.contains(&ce.entry_id)
            });
        }

        let tombstones = Self::load_repair_tombstones_in_tx(tx.conn(), &pairs, &gen_ids).await?;
        let (entries, skipped_feed_ids) = Self::load_repair_entries_in_tx(
            tx.conn(),
            &pairs,
            &gen_ids,
            &collection_entries,
            &collection_generators,
            &non_public_feed_ids,
            max_total_html_bytes,
        )
        .await?;
        if !skipped_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !skipped_feed_ids.contains(&ce.collection_id)
                    && !skipped_feed_ids.contains(&ce.entry_id)
            });
            filter_non_public_feed_generators(&skipped_feed_ids, &mut collection_generators);
        }
        tx.commit().await?;

        Ok(SyncMembershipRepairResponse {
            server_peer_id: SERVER_PEER_ID.to_owned(),
            sync_seq,
            server_hlc,
            sync_timestamp: now,
            entries,
            collection_entries,
            collection_generators,
            tombstones,
        })
    }

    async fn load_repair_collection_entries_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
    ) -> Result<Vec<SyncCollectionEntryRecord>> {
        let mut out = Vec::new();
        for chunk in pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(cid, eid) AS (");
            qb.push_values(chunk, |mut b, (cid, eid)| {
                b.push_bind(cid).push_bind(eid);
            });
            qb.push(
                ") SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
                   FROM k
                   JOIN collection_entries ce
                     ON ce.collection_id = k.cid AND ce.entry_id = k.eid
                   JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                   JOIN entries c ON c.id = ce.collection_id
                   JOIN entries e ON e.id = ce.entry_id
                   WHERE cs.collection_role IN ('list', 'want')
                     AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
                     AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
                     AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
                   ORDER BY ce.collection_id ASC, ce.entry_id ASC",
            );
            let rows: Vec<SyncCollectionEntryRecord> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            out.extend(rows);
        }
        Ok(out)
    }

    async fn load_repair_generators_in_tx(
        conn: &mut SqliteConnection,
        gen_ids: &[String],
    ) -> Result<Vec<SyncCollectionGeneratorRecord>> {
        if gen_ids.is_empty() {
            return Ok(Vec::new());
        }
        let rows: Vec<SyncCollectionGeneratorRecord> = fetch_chunked_by_ids(
            conn,
            gen_ids,
            "SELECT cg.collection_id, cg.enabled, cg.current_entry_id, cg.drawn_at,
                    cg.updated_at, cg.hlc
             FROM collection_generators cg
             JOIN collection_specs cs ON cs.collection_id = cg.collection_id
             JOIN entries c ON c.id = cg.collection_id
             WHERE cs.collection_role IN ('list', 'want')
               AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
               AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
               AND cg.collection_id IN (",
            ") ORDER BY cg.collection_id ASC",
        )
        .await?;
        Ok(rows)
    }

    async fn load_repair_tombstones_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
        gen_ids: &[String],
    ) -> Result<Vec<SyncTombstone>> {
        let mut tombstones = Vec::new();
        if !pairs.is_empty() {
            let ce_keys: Vec<String> =
                pairs.iter().map(|(cid, eid)| collection_entry_natural_key(cid, eid)).collect();
            let ce_rows: Vec<SyncTombstone> = fetch_chunked_with_builder(conn, &ce_keys, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entity_type, natural_key, deleted_at, hlc
                     FROM sync_tombstones
                     WHERE entity_type = ",
                );
                qb.push_bind(ActivityEntityType::CollectionEntry).push(" AND natural_key IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
            tombstones.extend(ce_rows);
        }

        let mut entry_keys: Vec<String> = Vec::new();
        let mut seen_entry_keys: HashSet<&str> = HashSet::new();
        for (cid, eid) in pairs {
            if seen_entry_keys.insert(cid.as_str()) {
                entry_keys.push(cid.clone());
            }
            if seen_entry_keys.insert(eid.as_str()) {
                entry_keys.push(eid.clone());
            }
        }
        for gid in gen_ids {
            if seen_entry_keys.insert(gid.as_str()) {
                entry_keys.push(gid.clone());
            }
        }
        if !entry_keys.is_empty() {
            let entry_rows: Vec<SyncTombstone> =
                fetch_chunked_with_builder(conn, &entry_keys, |chunk| {
                    let mut qb = QueryBuilder::<Sqlite>::new(
                        "SELECT entity_type, natural_key, deleted_at, hlc
                         FROM sync_tombstones
                         WHERE entity_type = ",
                    );
                    qb.push_bind(ActivityEntityType::Entry).push(" AND natural_key IN (");
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    qb
                })
                .await?;
            tombstones.extend(entry_rows);
        }

        if !gen_ids.is_empty() {
            let gen_rows: Vec<SyncTombstone> = fetch_chunked_with_builder(conn, gen_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entity_type, natural_key, deleted_at, hlc
                         FROM sync_tombstones
                         WHERE entity_type = ",
                );
                qb.push_bind(ActivityEntityType::CollectionGenerator).push(" AND natural_key IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
            tombstones.extend(gen_rows);
        }

        tombstones.retain(|t| is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key));
        Ok(tombstones)
    }

    async fn load_repair_entries_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
        gen_ids: &[String],
        collection_entries: &[SyncCollectionEntryRecord],
        collection_generators: &[SyncCollectionGeneratorRecord],
        non_public_feed_ids: &HashSet<String>,
        max_total_html_bytes: usize,
    ) -> Result<(Vec<SyncEntryRecord>, HashSet<String>)> {
        let mut candidate_ids: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        let mut push_id = |id: &str| {
            let trimmed = id.trim();
            if !trimmed.is_empty()
                && trimmed != UP_NEXT_COLLECTION_ID
                && !non_public_feed_ids.contains(trimmed)
                && seen.insert(trimmed.to_owned())
            {
                candidate_ids.push(trimmed.to_owned());
            }
        };
        for (cid, eid) in pairs {
            push_id(cid);
            push_id(eid);
        }
        for gid in gen_ids {
            push_id(gid);
        }
        for ce in collection_entries {
            push_id(&ce.collection_id);
            push_id(&ce.entry_id);
        }
        for g in collection_generators {
            push_id(&g.collection_id);
            if let Some(ref cur) = g.current_entry_id {
                push_id(cur);
            }
        }
        if candidate_ids.is_empty() {
            return Ok((Vec::new(), HashSet::new()));
        }

        let mut raw_entries =
            Self::fetch_referenced_entries_in_tx(conn, &candidate_ids, None, None)
                .await?
                .map_or_else(Vec::new, |(rows, _)| rows);

        // Follow `merged_into_id` chains so repairing peers always receive canonical merge targets
        // alongside any merged duplicate entries.
        let mut present_ids: HashSet<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let mut next_targets =
            collect_repair_merge_targets(&raw_entries, &present_ids, non_public_feed_ids);
        for _ in 0..16 {
            if next_targets.is_empty() {
                break;
            }
            let hop_rows = Self::fetch_referenced_entries_in_tx(conn, &next_targets, None, None)
                .await?
                .map_or_else(Vec::new, |(rows, _)| rows);
            if hop_rows.is_empty() {
                break;
            }
            for row in &hop_rows {
                present_ids.insert(row.id.clone());
            }
            next_targets =
                collect_repair_merge_targets(&hop_rows, &present_ids, non_public_feed_ids);
            raw_entries.extend(hop_rows);
        }

        if !non_public_feed_ids.is_empty() {
            raw_entries.retain(|r| !non_public_feed_ids.contains(&r.id));
        }
        let private_feed_member_ids = Self::filter_pure_private_feed_entries_in_tx(
            conn,
            &mut raw_entries,
            non_public_feed_ids,
        )
        .await?;
        let empty_future = HashSet::new();
        Self::hydrate_outgoing_entries(
            conn,
            raw_entries,
            &empty_future,
            0,
            &private_feed_member_ids,
            Some(max_total_html_bytes),
        )
        .await
    }
}

const MAX_REPAIR_CONTENT_HTML_BYTES: usize = 16 * 1024 * 1024;

fn deduplicate_repair_pairs(
    pairs: &[super::models::SyncMembershipRepairPair],
    non_public_feed_ids: &HashSet<String>,
) -> Vec<(String, String)> {
    let mut out = Vec::with_capacity(pairs.len());
    let mut seen: HashSet<(String, String)> = HashSet::with_capacity(pairs.len());
    for pair in pairs {
        let cid = pair.collection_id.trim();
        let eid = pair.entry_id.trim();
        if cid.is_empty()
            || eid.is_empty()
            || cid == UP_NEXT_COLLECTION_ID
            || non_public_feed_ids.contains(cid)
            || non_public_feed_ids.contains(eid)
        {
            continue;
        }
        let key = (cid.to_owned(), eid.to_owned());
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    out
}

fn deduplicate_repair_gen_ids(
    gen_ids: &[String],
    non_public_feed_ids: &HashSet<String>,
) -> Vec<String> {
    let mut out = Vec::with_capacity(gen_ids.len());
    let mut seen: HashSet<String> = HashSet::with_capacity(gen_ids.len());
    for raw in gen_ids {
        let gid = raw.trim();
        if gid.is_empty() || gid == UP_NEXT_COLLECTION_ID || non_public_feed_ids.contains(gid) {
            continue;
        }
        if seen.insert(gid.to_owned()) {
            out.push(gid.to_owned());
        }
    }
    out
}

fn collect_repair_merge_targets(
    rows: &[RawSyncEntryRow],
    present_ids: &HashSet<String>,
    non_public_feed_ids: &HashSet<String>,
) -> Vec<String> {
    let mut missing = HashSet::new();
    for row in rows {
        if let Some(target) = row.merged_into_id.as_deref().map(str::trim).filter(|t| {
            !t.is_empty()
                && *t != UP_NEXT_COLLECTION_ID
                && !present_ids.contains(*t)
                && !non_public_feed_ids.contains(*t)
        }) {
            missing.insert(target.to_owned());
        }
    }
    missing.into_iter().collect()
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

const MEMBERSHIP_SCAN_CHUNK_SIZE: usize = 4_096;
const MAX_SNAPSHOT_MEMBERSHIPS: usize = 250_000;

const REMAINING_SYNC_COUNTS_BIND_COUNT: usize = 14;

/// Counts remaining syncable rows above `cutoff_seq` across all 10 sync tables using pure covering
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
        (SELECT COUNT(*) FROM board_item_states WHERE sync_seq > ?) AS board_item_states,
        (SELECT COUNT(*) FROM feed_links WHERE sync_seq > ?) AS feed_links,
        (SELECT COUNT(*) FROM entry_links WHERE sync_seq > ?) AS entry_links
";

/// Pushes `ORDER BY sync_seq ASC LIMIT ?` into each `UNION ALL` arm so SQLite uses each table's
/// `idx_*_sync_seq` index instead of scanning and sorting every row above `effective_since`.
/// Uses `OCTET_LENGTH(...)` for O(1) UTF-8 byte-size estimation without reading overflow pages.
pub(super) const PROBE_OUTGOING_CANDIDATES_SQL: &str = concat!(
    "SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq,
                256 + OCTET_LENGTH(title) + COALESCE(OCTET_LENGTH(summary), 0)
                    + CASE WHEN ? = 0 OR content_sync_seq > ? THEN
                          COALESCE((
                              SELECT MIN(
                                  COALESCE(NULLIF(ec.content_html_bytes, 0), OCTET_LENGTH(ec.content_html), 0),
                                  512000
                              )
                              FROM entry_content ec WHERE ec.entry_id = entries.id
                          ), 0)
                      ELSE 0 END AS est_bytes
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
                512 + CASE WHEN ? = 0 OR snapshot_sync_seq > ? THEN
                          COALESCE((
                              SELECT SUM(
                                  256 + OCTET_LENGTH(bi.title) + OCTET_LENGTH(bi.url)
                                      + COALESCE(OCTET_LENGTH(bi.summary), 0)
                                      + COALESCE(OCTET_LENGTH(bi.self_text_html), 0)
                              )
                              FROM board_items bi WHERE bi.board_id = boards.id
                          ), 0)
                      ELSE 0 END AS est_bytes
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
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 AS est_bytes
         FROM feed_links
         WHERE sync_seq > ?
         ORDER BY sync_seq ASC
         LIMIT ?
     )
     UNION ALL
     SELECT sync_seq, est_bytes FROM (
         SELECT sync_seq, 192 AS est_bytes
         FROM entry_links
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
    sync_timestamp: UtcDateTime,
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
        feed_links: Vec::new(),
        entry_links: Vec::new(),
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
    feed_links: &mut Vec<SyncFeedLinkRecord>,
    entry_links: &mut Vec<SyncEntryLinkRecord>,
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
    feed_links.retain(|fl| {
        !non_public_feed_ids.contains(&fl.feed_a_id) && !non_public_feed_ids.contains(&fl.feed_b_id)
    });
    entry_links.retain(|el| {
        !non_public_feed_ids.contains(&el.entry_a_id)
            && !non_public_feed_ids.contains(&el.entry_b_id)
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

#[allow(clippy::too_many_arguments)]
fn collect_missing_referenced_entry_ids(
    state: &RefEntryBundleState<'_>,
    raw_entries: &[RawSyncEntryRow],
    collection_entries: &[SyncCollectionEntryRecord],
    collection_generators: &[SyncCollectionGeneratorRecord],
    consumption_log: &[SyncConsumptionLogRecord],
    comparisons: &[SyncComparisonRecord],
    feed_links: &[SyncFeedLinkRecord],
    entry_links: &[SyncEntryLinkRecord],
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
    for fl in feed_links {
        push_ref(&fl.feed_a_id);
        push_ref(&fl.feed_b_id);
    }
    for el in entry_links {
        push_ref(&el.entry_a_id);
        push_ref(&el.entry_b_id);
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
        let query = super::bind_probe_outgoing_candidates(
            sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql)),
            0,
            0,
            2_001,
        );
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
            "idx_feed_links_sync_seq",
            "idx_entry_links_sync_seq",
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
            "idx_feed_links_sync_seq",
            "idx_entry_links_sync_seq",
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
        let hydrated = super::load_entry_content_map(&mut conn, &ids, None)
            .await
            .expect("hydrate content map");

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
