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

mod candidates;
mod delta;
mod hydrate;
mod memberships;

use std::collections::HashSet;

use roche_core::UtcDateTime;
use roche_core::hrw::{PeerNode, SERVER_PEER_ID};

use self::candidates::resolve_sync_reset_reason;
#[cfg(test)]
pub(super) use self::candidates::{PROBE_OUTGOING_CANDIDATES_SQL, bind_probe_outgoing_candidates};
#[cfg(test)]
pub(super) use self::memberships::{
    LIVE_COLLECTION_MEMBERS_AFTER_SQL, LIVE_COLLECTION_MEMBERS_FIRST_SQL,
    LIVE_MANUAL_COLLECTION_IDS_SQL,
};
use super::{
    MembershipDigestCacheKey, SyncRepo,
    merge_in::EchoSkipFilter,
    models::{
        PeerSyncResponse, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
        SyncCollectionGeneratorRecord, SyncComparisonRecord, SyncConsumptionLogRecord,
        SyncEntryLinkRecord, SyncEntryRecord, SyncFeedLinkRecord, SyncRebroadcastCueRecord,
        SyncRebroadcastLinkRecord, SyncResetReason,
    },
    tombstones::SyncTombstone,
};
use crate::db::{DbResult as Result, EntryKind};

#[derive(sqlx::FromRow)]
struct SyncClockRow {
    current_seq: i64,
    min_retained_seq: i64,
    restore_epoch: i64,
    memberships_version: i64,
}

impl SyncClockRow {
    const fn digest_cache_key(&self) -> MembershipDigestCacheKey {
        MembershipDigestCacheKey {
            restore_epoch: self.restore_epoch,
            memberships_version: self.memberships_version,
        }
    }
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

#[derive(Clone, Copy)]
struct SyncPageWindow<'a> {
    effective_since: i64,
    content_since: i64,
    cutoff_seq: i64,
    stub_budget: Option<usize>,
    now: UtcDateTime,
    non_public_feed_ids: &'a HashSet<String>,
    echo_filter: Option<&'a EchoSkipFilter>,
}

#[derive(Default)]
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
    rebroadcast_links: Vec<SyncRebroadcastLinkRecord>,
    rebroadcast_cues: Vec<SyncRebroadcastCueRecord>,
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
            && self.rebroadcast_links.is_empty()
            && self.rebroadcast_cues.is_empty()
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

    pub(super) async fn collect_peer_sync_response_in_tx_with_options(
        &self,
        mut tx: crate::db::ReadTx<'_>,
        mut opts: OutgoingSyncOptions<'_>,
    ) -> Result<PeerSyncResponse> {
        let clock: SyncClockRow = sqlx::query_as(
            "SELECT current_seq, min_retained_seq, restore_epoch, memberships_version
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(tx.conn())
        .await?;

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
        if reset_required {
            opts.echo_filter = None;
        }

        let active_peers = Self::list_active_peers_in_tx(tx.conn(), opts.now).await?;
        let page = if effective_since >= clock.current_seq {
            None
        } else {
            let mut scan_since = effective_since;
            loop {
                let candidates = Self::probe_outgoing_candidates_in_tx(
                    tx.conn(),
                    scan_since,
                    content_since,
                    opts.max_page_changes,
                )
                .await?;
                if candidates.is_empty() {
                    break None;
                }

                let (cutoff_seq, has_more, delta) = Self::load_shrinking_sync_page_in_tx(
                    tx.conn(),
                    &candidates,
                    scan_since,
                    content_since,
                    clock.current_seq,
                    &opts,
                )
                .await?;
                if delta.is_empty()
                    && has_more
                    && cutoff_seq > scan_since
                    && opts.echo_filter.is_some_and(|filter| cutoff_seq <= filter.post_merge_seq)
                {
                    scan_since = cutoff_seq;
                    continue;
                }
                break Some((cutoff_seq, has_more, delta));
            }
        };

        self.finish_peer_sync_response(tx, &clock, opts, reset_reason, active_peers, page).await
    }

    async fn finish_peer_sync_response(
        &self,
        mut tx: crate::db::ReadTx<'_>,
        clock: &SyncClockRow,
        opts: OutgoingSyncOptions<'_>,
        reset_reason: Option<SyncResetReason>,
        active_peers: Vec<PeerNode>,
        page: Option<(i64, bool, SyncPageDelta)>,
    ) -> Result<PeerSyncResponse> {
        let reset_required = reset_reason.is_some();
        let (sync_seq, has_more, delta) =
            page.unwrap_or_else(|| (clock.current_seq, false, SyncPageDelta::default()));
        let collection_memberships_digest = if !has_more && !reset_required {
            Self::load_collection_memberships_digest_in_tx(
                tx.conn(),
                clock.digest_cache_key(),
                self.memberships_digest_cache,
            )
            .await?
        } else {
            None
        };
        let remaining_counts = if has_more && !reset_required {
            Some(Self::load_remaining_counts_in_tx(tx.conn(), sync_seq).await?)
        } else {
            None
        };
        tx.commit().await?;

        Ok(PeerSyncResponse {
            server_peer_id: SERVER_PEER_ID.to_owned(),
            sync_seq,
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
            rebroadcast_links: delta.rebroadcast_links,
            rebroadcast_cues: delta.rebroadcast_cues,
            collection_memberships_digest,
            server_head_seq: Some(clock.current_seq),
            remaining_counts,
            accepts_gzip_requests: Some(true),
        })
    }
}
