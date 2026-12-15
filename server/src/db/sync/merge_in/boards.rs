use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use roche_core::{
    boards::{BOARD_STATE_GRACE_HOURS, BoardOrderMode},
    crdt::{
        BoardItemStateSnapshot, PollTelemetrySnapshot, lww_incoming_wins,
        resolve_merged_board_item_state, resolve_merged_poll_telemetry,
    },
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_opt, compare_hlc,
        resolve_or_synthesize_hlc,
    },
    identity::{board_natural_key, deterministic_board_id},
};
use sqlx::SqliteConnection;

use super::{
    super::{
        SyncRepo,
        models::{PreparedSyncBoard, PreparedSyncBoardItem, SyncBoardItemStateRecord},
    },
    MergeContext,
};
use crate::db::{ActivityEntityType, BoardRepo, DbResult as Result};

#[derive(sqlx::FromRow)]
struct ExistingBoardRow {
    id: String,
    title: String,
    source_url: String,
    source_config_json: String,
    order_mode: BoardOrderMode,
    poll_interval: i64,
    is_active: bool,
    last_polled_at: Option<DateTime<Utc>>,
    last_polled_by: Option<String>,
    last_error: Option<String>,
    last_error_by: Option<String>,
    consecutive_failures: i64,
    snapshot_hlc: String,
    hlc: String,
}

#[derive(sqlx::FromRow)]
struct ExistingBoardItemStateRow {
    seen_at: Option<DateTime<Utc>>,
    dismissed_at: Option<DateTime<Utc>>,
    last_seen_in_snapshot_at: DateTime<Utc>,
    updated_at: DateTime<Utc>,
    hlc: String,
}

impl SyncRepo<'_> {
    pub(super) async fn merge_incoming_boards_in_tx(
        conn: &mut SqliteConnection,
        boards: &[PreparedSyncBoard],
        ctx: &MergeContext<'_>,
    ) -> Result<HashMap<String, String>> {
        let mut board_id_remap = HashMap::new();
        for board in boards {
            Self::merge_single_board_in_tx(conn, board, ctx, &mut board_id_remap).await?;
        }
        Ok(board_id_remap)
    }

    #[allow(clippy::too_many_lines)]
    async fn merge_single_board_in_tx(
        conn: &mut SqliteConnection,
        prepared: &PreparedSyncBoard,
        ctx: &MergeContext<'_>,
        board_id_remap: &mut HashMap<String, String>,
    ) -> Result<()> {
        let board = &prepared.record;
        let spec = &prepared.spec;
        let canon_source_url = prepared.canon_source_url.as_str();

        let nat_key = board_natural_key(spec.adapter_type.as_str(), &spec.source_key);
        let det_id = deterministic_board_id(spec.adapter_type.as_str(), &spec.source_key);
        let raw_id = board.id.trim();
        let safe_created = clamp_incoming_timestamp(board.created_at, ctx.now);
        let safe_updated = clamp_incoming_timestamp(board.updated_at, ctx.now);
        let config_hlc =
            resolve_or_synthesize_hlc(&board.hlc, Some(safe_updated), ctx.now, ctx.peer_id);

        if Self::check_and_clear_any_tombstone_in_tx(
            conn,
            ActivityEntityType::Board,
            &[&nat_key, &det_id, raw_id],
            &config_hlc,
        )
        .await?
        {
            return Ok(());
        }

        let safe_title = {
            let trimmed = board.title.trim();
            if trimmed.is_empty() { spec.default_title.as_str() } else { trimmed }
        };
        let safe_interval = board.poll_interval.max(1);
        let inc_telemetry = PollTelemetrySnapshot {
            last_polled_at: clamp_incoming_timestamp_opt(board.last_polled_at, ctx.now),
            last_polled_by: board.last_polled_by.clone(),
            last_error: board.last_error.clone(),
            last_error_by: board.last_error_by.clone(),
            consecutive_failures: board.consecutive_failures,
        }
        .normalized();

        let existing: Option<ExistingBoardRow> = sqlx::query_as(
            "SELECT id, title, source_url, source_config_json, order_mode, poll_interval,
                    is_active, last_polled_at, last_polled_by, last_error, last_error_by,
                    consecutive_failures, snapshot_hlc, hlc
             FROM boards
             WHERE (adapter_type = ? AND source_key = ?) OR id = ? OR id = ?
             ORDER BY CASE WHEN adapter_type = ? AND source_key = ? THEN 0 ELSE 1 END
             LIMIT 1",
        )
        .bind(spec.adapter_type)
        .bind(&spec.source_key)
        .bind(&det_id)
        .bind(raw_id)
        .bind(spec.adapter_type)
        .bind(&spec.source_key)
        .fetch_optional(&mut *conn)
        .await?;

        let (target_board_id, current_snap_hlc) = if let Some(ex) = existing {
            if !raw_id.is_empty() {
                board_id_remap.insert(raw_id.to_owned(), ex.id.clone());
            }
            board_id_remap.insert(det_id.clone(), ex.id.clone());

            // 1. Board Config: LWW by `hlc`
            let config_wins = lww_incoming_wins(&config_hlc, &ex.hlc);
            let unarchived = !ex.is_active && board.is_active;
            if config_wins {
                let changed = safe_title != ex.title
                    || spec.source_config_json != ex.source_config_json
                    || canon_source_url != ex.source_url
                    || board.order_mode != ex.order_mode
                    || safe_interval != ex.poll_interval
                    || board.is_active != ex.is_active
                    || config_hlc != ex.hlc;
                if changed {
                    sqlx::query(
                        "UPDATE boards
                         SET title = ?,
                             source_config_json = ?,
                             source_url = ?,
                             order_mode = ?,
                             poll_interval = ?,
                             is_active = ?,
                             updated_at = ?,
                             hlc = ?
                         WHERE id = ?",
                    )
                    .bind(safe_title)
                    .bind(&spec.source_config_json)
                    .bind(canon_source_url)
                    .bind(board.order_mode)
                    .bind(safe_interval)
                    .bind(board.is_active)
                    .bind(safe_updated)
                    .bind(&config_hlc)
                    .bind(&ex.id)
                    .execute(&mut *conn)
                    .await?;
                }
            }

            // 2. Board Poll Telemetry: shared CRDT merge (newer `last_polled_at` wins; remote
            //    unarchive clears stale errors).
            let ex_telemetry = PollTelemetrySnapshot {
                last_polled_at: ex.last_polled_at,
                last_polled_by: ex.last_polled_by,
                last_error: ex.last_error,
                last_error_by: ex.last_error_by,
                consecutive_failures: ex.consecutive_failures,
            };
            let merged_telemetry = resolve_merged_poll_telemetry(
                &ex_telemetry,
                &inc_telemetry,
                ctx.now,
                config_wins,
                false,
                unarchived,
            );
            if merged_telemetry != ex_telemetry {
                sqlx::query(
                    "UPDATE boards
                     SET last_polled_at = ?,
                         last_polled_by = ?,
                         last_error = ?,
                         last_error_by = ?,
                         consecutive_failures = ?
                     WHERE id = ?",
                )
                .bind(merged_telemetry.last_polled_at)
                .bind(merged_telemetry.last_polled_by.as_deref())
                .bind(merged_telemetry.last_error.as_deref())
                .bind(merged_telemetry.last_error_by.as_deref())
                .bind(merged_telemetry.consecutive_failures)
                .bind(&ex.id)
                .execute(&mut *conn)
                .await?;
            }

            (ex.id, ex.snapshot_hlc)
        } else {
            let target_id = det_id.clone();
            if !raw_id.is_empty() {
                board_id_remap.insert(raw_id.to_owned(), target_id.clone());
            }
            board_id_remap.insert(det_id, target_id.clone());

            sqlx::query(
                "INSERT INTO boards
                 (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
                  poll_interval, is_active, last_polled_at, last_polled_by, last_error, last_error_by,
                  consecutive_failures, snapshot_fetched_at, snapshot_hlc, created_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, '', ?, ?, ?)",
            )
            .bind(&target_id)
            .bind(spec.adapter_type)
            .bind(&spec.source_key)
            .bind(canon_source_url)
            .bind(&spec.source_config_json)
            .bind(safe_title)
            .bind(board.order_mode)
            .bind(safe_interval)
            .bind(board.is_active)
            .bind(inc_telemetry.last_polled_at)
            .bind(inc_telemetry.last_polled_by.as_deref())
            .bind(inc_telemetry.last_error.as_deref())
            .bind(inc_telemetry.last_error_by.as_deref())
            .bind(inc_telemetry.consecutive_failures)
            .bind(safe_created)
            .bind(safe_updated)
            .bind(&config_hlc)
            .execute(&mut *conn)
            .await?;

            (target_id, String::new())
        };

        // 3. Board Snapshot replacement
        if let Some(ref items) = prepared.snapshot_items
            && !board.snapshot_hlc.trim().is_empty()
        {
            Self::merge_board_snapshot_in_tx(
                conn,
                &target_board_id,
                &current_snap_hlc,
                board.snapshot_fetched_at,
                &board.snapshot_hlc,
                items,
                ctx,
            )
            .await?;
        }

        Ok(())
    }

    async fn merge_board_snapshot_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        existing_snap_hlc: &str,
        raw_snapshot_fetched_at: Option<DateTime<Utc>>,
        raw_snapshot_hlc: &str,
        items: &[PreparedSyncBoardItem],
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let safe_snap_fetched =
            clamp_incoming_timestamp_opt(raw_snapshot_fetched_at, ctx.now).unwrap_or(ctx.now);
        let inc_snap_hlc = resolve_or_synthesize_hlc(
            raw_snapshot_hlc,
            Some(safe_snap_fetched),
            ctx.now,
            ctx.peer_id,
        );

        let local_item_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM board_items WHERE board_id = ?")
                .bind(board_id)
                .fetch_one(&mut *conn)
                .await?;

        let snap_ord = compare_hlc(&inc_snap_hlc, existing_snap_hlc);
        let should_replace = snap_ord.is_gt() || (snap_ord.is_eq() && local_item_count == 0);
        if !should_replace {
            return Ok(());
        }

        sqlx::query("DELETE FROM board_items WHERE board_id = ?")
            .bind(board_id)
            .execute(&mut *conn)
            .await?;

        let mut inserted_ids = Vec::with_capacity(items.len());
        let mut seen = HashSet::with_capacity(items.len());
        let mut fallback_rank: i64 = 0;

        for item in items {
            if let Some(ext_id) = Self::insert_synced_board_item_in_tx(
                conn,
                board_id,
                item,
                &mut seen,
                &mut fallback_rank,
                ctx.now,
            )
            .await?
            {
                inserted_ids.push(ext_id);
            }
        }

        BoardRepo::touch_snapshot_seen_states_in_tx(
            conn,
            board_id,
            &inserted_ids,
            safe_snap_fetched,
        )
        .await?;

        sqlx::query(
            "UPDATE boards
             SET snapshot_fetched_at = ?,
                 snapshot_hlc = ?
             WHERE id = ?",
        )
        .bind(safe_snap_fetched)
        .bind(&inc_snap_hlc)
        .bind(board_id)
        .execute(&mut *conn)
        .await?;

        Ok(())
    }

    async fn insert_synced_board_item_in_tx<'a>(
        conn: &mut SqliteConnection,
        board_id: &str,
        item: &'a PreparedSyncBoardItem,
        seen: &mut HashSet<&'a str>,
        fallback_rank: &mut i64,
        now: DateTime<Utc>,
    ) -> Result<Option<String>> {
        let ext_id = item.external_id.as_str();
        if !seen.insert(ext_id) {
            return Ok(None);
        }
        *fallback_rank = fallback_rank.saturating_add(1);
        let rank = if item.rank >= 1 { item.rank } else { *fallback_rank };
        let fetched_at = clamp_incoming_timestamp(item.fetched_at, now);
        let published_at = clamp_incoming_timestamp_opt(item.published_at, now);

        let url_match_key = roche_core::identity::canonicalize_url_match_key(&item.url);
        sqlx::query(
            "INSERT INTO board_items
             (board_id, external_id, rank, title, url, url_match_key, discussion_url, author,
              domain, published_at, score, comment_count, summary, self_text_html, metadata_json,
              fetched_at)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(board_id)
        .bind(ext_id)
        .bind(rank)
        .bind(&item.title)
        .bind(&item.url)
        .bind(url_match_key.as_deref())
        .bind(item.discussion_url.as_deref())
        .bind(item.author.as_deref())
        .bind(item.domain.as_deref())
        .bind(published_at)
        .bind(item.score)
        .bind(item.comment_count)
        .bind(item.summary.as_deref())
        .bind(item.self_text_html.as_deref())
        .bind(&item.metadata_json)
        .bind(fetched_at)
        .execute(&mut *conn)
        .await?;

        Ok(Some(ext_id.to_owned()))
    }

    pub(super) async fn merge_incoming_board_item_states_in_tx(
        conn: &mut SqliteConnection,
        states: &[SyncBoardItemStateRecord],
        board_id_remap: &HashMap<String, String>,
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let grace_cutoff = ctx.now - chrono::Duration::hours(BOARD_STATE_GRACE_HOURS);
        let mut known_boards: HashMap<String, bool> = HashMap::new();

        for st in states {
            Self::merge_single_board_item_state_in_tx(
                conn,
                st,
                board_id_remap,
                &mut known_boards,
                grace_cutoff,
                ctx,
            )
            .await?;
        }
        Ok(())
    }

    #[allow(clippy::too_many_lines)]
    async fn merge_single_board_item_state_in_tx(
        conn: &mut SqliteConnection,
        st: &SyncBoardItemStateRecord,
        board_id_remap: &HashMap<String, String>,
        known_boards: &mut HashMap<String, bool>,
        grace_cutoff: DateTime<Utc>,
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let raw_board_id = st.board_id.trim();
        let ext_id = st.external_id.trim();
        if raw_board_id.is_empty() || ext_id.is_empty() {
            return Ok(());
        }
        let target_board_id = board_id_remap.get(raw_board_id).map_or(raw_board_id, String::as_str);

        let board_exists = if let Some(&exists) = known_boards.get(target_board_id) {
            exists
        } else {
            let exists = sqlx::query_scalar::<_, i64>("SELECT 1 FROM boards WHERE id = ? LIMIT 1")
                .bind(target_board_id)
                .fetch_optional(&mut *conn)
                .await?
                .is_some();
            known_boards.insert(target_board_id.to_owned(), exists);
            exists
        };
        if !board_exists {
            return Ok(());
        }

        let inc_seen = clamp_incoming_timestamp_opt(st.seen_at, ctx.now);
        let inc_dismissed = clamp_incoming_timestamp_opt(st.dismissed_at, ctx.now);
        let inc_last_seen = clamp_incoming_timestamp(st.last_seen_in_snapshot_at, ctx.now);
        let inc_updated = clamp_incoming_timestamp(st.updated_at, ctx.now);
        let inc_hlc = resolve_or_synthesize_hlc(&st.hlc, Some(inc_updated), ctx.now, ctx.peer_id);

        let in_snapshot = sqlx::query_scalar::<_, i64>(
            "SELECT 1 FROM board_items WHERE board_id = ? AND external_id = ? LIMIT 1",
        )
        .bind(target_board_id)
        .bind(ext_id)
        .fetch_optional(&mut *conn)
        .await?
        .is_some();

        // Ignore incoming expired states if NOT in current snapshot AND older than 48h grace window.
        if !in_snapshot && inc_last_seen.max(inc_updated) < grace_cutoff {
            return Ok(());
        }

        let existing: Option<ExistingBoardItemStateRow> = sqlx::query_as(
            "SELECT seen_at, dismissed_at, last_seen_in_snapshot_at, updated_at, hlc
             FROM board_item_states
             WHERE board_id = ? AND external_id = ?",
        )
        .bind(target_board_id)
        .bind(ext_id)
        .fetch_optional(&mut *conn)
        .await?;

        if let Some(ex) = existing {
            let ex_snap = BoardItemStateSnapshot {
                seen_at: ex.seen_at,
                dismissed_at: ex.dismissed_at,
                last_seen_in_snapshot_at: ex.last_seen_in_snapshot_at,
                updated_at: ex.updated_at,
                hlc: ex.hlc,
            };
            let inc_snap = BoardItemStateSnapshot {
                seen_at: inc_seen,
                dismissed_at: inc_dismissed,
                last_seen_in_snapshot_at: inc_last_seen,
                updated_at: inc_updated,
                hlc: inc_hlc,
            };
            let merged = resolve_merged_board_item_state(&ex_snap, &inc_snap, ctx.now);
            if merged != ex_snap {
                sqlx::query(
                    "UPDATE board_item_states
                     SET seen_at = ?,
                         dismissed_at = ?,
                         last_seen_in_snapshot_at = ?,
                         updated_at = ?,
                         hlc = ?
                     WHERE board_id = ? AND external_id = ?",
                )
                .bind(merged.seen_at)
                .bind(merged.dismissed_at)
                .bind(merged.last_seen_in_snapshot_at)
                .bind(merged.updated_at)
                .bind(&merged.hlc)
                .bind(target_board_id)
                .bind(ext_id)
                .execute(&mut *conn)
                .await?;
            }
        } else {
            sqlx::query(
                "INSERT INTO board_item_states
                 (board_id, external_id, seen_at, dismissed_at,
                  last_seen_in_snapshot_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?, ?)",
            )
            .bind(target_board_id)
            .bind(ext_id)
            .bind(inc_seen)
            .bind(inc_dismissed)
            .bind(inc_last_seen)
            .bind(inc_updated)
            .bind(&inc_hlc)
            .execute(&mut *conn)
            .await?;
        }
        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::boards::{BoardSourceSpec, BoardType, HackerNewsSection};

    use super::*;
    use crate::db::{
        BoardPollBatch, BoardPollCandidate, Db, EntryKind, PeerSyncRequest, PreparedSyncEntry,
        SyncBoardItemRecord, SyncBoardRecord, SyncEntryRecord, SyncTombstone,
    };

    #[tokio::test]
    async fn test_bidirectional_board_sync_config_telemetry_snapshots_states_and_tombstones() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = Utc::now();
        let t_old = now - chrono::Duration::minutes(30);
        let t_new = now - chrono::Duration::minutes(5);
        let board_id = deterministic_board_id("hacker_news", "top");

        // 1. Peer pushes a new board with snapshot + 2 states (one active, one >48h expired absent)
        let req1 = PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            since_seq: 0,
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "top".to_owned(),
                source_url: "https://news.ycombinator.com/".to_owned(),
                source_config_json: r#"{"section":"top"}"#.to_owned(),
                title: "Hacker News".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: true,
                last_polled_at: Some(t_old),
                last_polled_by: Some("android-1".to_owned()),
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: Some(t_old),
                snapshot_hlc: "001795460400000-0001-android-1".to_owned(),
                created_at: t_old,
                updated_at: t_old,
                hlc: "001795460400000-0000-android-1".to_owned(),
                snapshot_items: Some(vec![SyncBoardItemRecord {
                    external_id: "42001".to_owned(),
                    rank: 1,
                    title: "Synced HN Story".to_owned(),
                    url: "https://example.com/synced".to_owned(),
                    discussion_url: Some("https://news.ycombinator.com/item?id=42001".to_owned()),
                    author: Some("pg".to_owned()),
                    domain: Some("example.com".to_owned()),
                    published_at: Some(t_old),
                    score: Some(200),
                    comment_count: Some(80),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                    fetched_at: t_old,
                }]),
            }],
            board_item_states: vec![
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "42001".to_owned(),
                    seen_at: Some(t_old),
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_old,
                    updated_at: t_old,
                    hlc: "001795460400000-0002-android-1".to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "expired-999".to_owned(),
                    seen_at: Some(now - chrono::Duration::hours(60)),
                    dismissed_at: Some(now - chrono::Duration::hours(60)),
                    last_seen_in_snapshot_at: now - chrono::Duration::hours(60),
                    updated_at: now - chrono::Duration::hours(60),
                    hlc: "001795400000000-0000-android-1".to_owned(),
                },
            ],
            ..PeerSyncRequest::default()
        };

        let (resp1, _) = db.sync().merge_peer_state(&req1).await.unwrap();
        assert_eq!(resp1.boards.len(), 1);
        assert_eq!(resp1.boards[0].snapshot_items.as_ref().unwrap().len(), 1);
        assert_eq!(resp1.board_item_states.len(), 1, "expired >48h absent state must be ignored");
        assert_eq!(resp1.board_item_states[0].external_id, "42001");

        // 2. Peer 2 sends newer config HLC + newer telemetry + newer snapshot HLC + equal-HLC state join
        let req2 = PeerSyncRequest {
            peer_id: "android-2".to_owned(),
            since_seq: resp1.sync_seq,
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "top".to_owned(),
                source_url: "https://news.ycombinator.com/".to_owned(),
                source_config_json: r#"{"section":"top"}"#.to_owned(),
                title: "HN Renamed".to_owned(),
                order_mode: BoardOrderMode::Chronological,
                poll_interval: 15,
                is_active: true,
                last_polled_at: Some(t_new),
                last_polled_by: Some("android-2".to_owned()),
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: Some(t_new),
                snapshot_hlc: "001795460900000-0001-android-2".to_owned(),
                created_at: t_old,
                updated_at: t_new,
                hlc: "001795460900000-0000-android-2".to_owned(),
                snapshot_items: Some(vec![SyncBoardItemRecord {
                    external_id: "42002".to_owned(),
                    rank: 1,
                    title: "Newer Story".to_owned(),
                    url: "https://example.com/newer".to_owned(),
                    discussion_url: Some("https://news.ycombinator.com/item?id=42002".to_owned()),
                    author: None,
                    domain: Some("example.com".to_owned()),
                    published_at: Some(t_new),
                    score: Some(300),
                    comment_count: Some(90),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                    fetched_at: t_new,
                }]),
            }],
            board_item_states: vec![SyncBoardItemStateRecord {
                board_id: board_id.clone(),
                external_id: "42001".to_owned(),
                seen_at: None,
                dismissed_at: Some(t_new),
                last_seen_in_snapshot_at: t_new,
                updated_at: t_new,
                hlc: "001795460400000-0002-android-1".to_owned(),
            }],
            ..PeerSyncRequest::default()
        };

        let (resp2, _) = db.sync().merge_peer_state(&req2).await.unwrap();
        let b = db.boards().get(&board_id).await.unwrap().unwrap();
        assert_eq!(b.title, "HN Renamed");
        assert_eq!(b.order_mode, BoardOrderMode::Chronological);
        assert_eq!(b.last_polled_by.as_deref(), Some("android-2"));
        assert_eq!(b.item_count, 1);
        let cur_item = db.boards().get_item(&board_id, "42002").await.unwrap().unwrap();
        assert_eq!(cur_item.title, "Newer Story");

        // Equal-HLC state join preserved seen_at AND added dismissed_at
        let st_42001 = resp2.board_item_states.iter().find(|s| s.external_id == "42001").unwrap();
        assert!(st_42001.seen_at.is_some());
        assert!(st_42001.dismissed_at.is_some());

        // 3. Board tombstone with higher HLC deletes board and suppresses older incoming board
        let tomb_req = PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            since_seq: resp2.sync_seq,
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Board,
                natural_key: board_natural_key("hacker_news", "top"),
                deleted_at: now,
                hlc: "001795461500000-0000-android-1".to_owned(),
            }],
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "top".to_owned(),
                source_url: "https://news.ycombinator.com/".to_owned(),
                source_config_json: r#"{"section":"top"}"#.to_owned(),
                title: "Stale Resurrection".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: true,
                last_polled_at: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: None,
                snapshot_hlc: String::new(),
                created_at: t_old,
                updated_at: t_new,
                hlc: "001795461000000-0000-android-2".to_owned(),
                snapshot_items: None,
            }],
            ..PeerSyncRequest::default()
        };
        let (tomb_resp, _) = db.sync().merge_peer_state(&tomb_req).await.unwrap();
        assert!(db.boards().get(&board_id).await.unwrap().is_none());
        assert!(tomb_resp.tombstones.iter().any(|t| {
            t.entity_type == ActivityEntityType::Board
                && t.natural_key == board_natural_key("hacker_news", "top")
        }));

        // 4. Newer board config HLC clears tombstone and recreates board
        let recreate_req = PeerSyncRequest {
            peer_id: "android-2".to_owned(),
            since_seq: tomb_resp.sync_seq,
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "top".to_owned(),
                source_url: "https://news.ycombinator.com/".to_owned(),
                source_config_json: r#"{"section":"top"}"#.to_owned(),
                title: "HN Back Online".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: true,
                last_polled_at: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: None,
                snapshot_hlc: String::new(),
                created_at: now,
                updated_at: now,
                hlc: "001795462000000-0000-android-2".to_owned(),
                snapshot_items: None,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&recreate_req).await.unwrap();
        let recreated = db.boards().get(&board_id).await.unwrap().unwrap();
        assert_eq!(recreated.title, "HN Back Online");
    }

    #[tokio::test]
    async fn test_peer_sync_unions_discussions_metadata_across_peers() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = Utc::now();
        let entry_id =
            roche_core::identity::deterministic_item_id(None, "https://example.com/disc");

        // Peer A promotes with HN discussion #100
        let rec_a = SyncEntryRecord {
            id: entry_id.clone(),
            kind: EntryKind::Article,
            title: "Shared Article".to_owned(),
            creators: Vec::new(),
            url: Some("https://example.com/disc".to_owned()),
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: Some(serde_json::json!({
                "discussions": [{
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=100",
                    "external_id": "100",
                    "label": "Hacker News"
                }]
            })),
            identifiers: Vec::new(),
            merged_into_id: None,
            created_at: Some(now),
            updated_at: Some(now),
            hlc: "001795462000000-0000-peer-a".to_owned(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        };
        let sync_req_a = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![rec_a.clone()],
            ..PeerSyncRequest::default()
        };
        db.sync()
            .merge_peer_state_prepared(
                &sync_req_a,
                &[PreparedSyncEntry::from_pre_cleaned_record(rec_a)],
                &[],
            )
            .await
            .unwrap();

        // Peer B has an OLDER HLC but adds a second discussion link #200 -> union must keep BOTH!
        let rec_b = SyncEntryRecord {
            id: entry_id.clone(),
            kind: EntryKind::Article,
            title: "Shared Article".to_owned(),
            creators: Vec::new(),
            url: Some("https://example.com/disc".to_owned()),
            published_at: None,
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: Some(serde_json::json!({
                "discussions": [{
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=200",
                    "external_id": "200",
                    "label": "Hacker News"
                }]
            })),
            identifiers: Vec::new(),
            merged_into_id: None,
            created_at: Some(now),
            updated_at: Some(now),
            hlc: "001795461000000-0000-peer-b".to_owned(),
            content: None,
            state: None,
            collection_spec: None,
            feed_source: None,
        };
        let sync_req_b = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            entries: vec![rec_b.clone()],
            ..PeerSyncRequest::default()
        };
        db.sync()
            .merge_peer_state_prepared(
                &sync_req_b,
                &[PreparedSyncEntry::from_pre_cleaned_record(rec_b)],
                &[],
            )
            .await
            .unwrap();

        let meta_str: String = sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
            .bind(&entry_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        let links = roche_core::boards::extract_discussions_from_metadata_json(&meta_str);
        assert_eq!(links.len(), 2);
        assert_eq!(links[0].external_id.as_deref(), Some("100"));
        assert_eq!(links[1].external_id.as_deref(), Some("200"));
    }

    #[tokio::test]
    async fn test_pollable_feed_trait_on_board_and_outgoing_sync_after_local_poll() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Best);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();
        db.boards()
            .record_poll_batch(
                &board.id,
                &BoardPollBatch {
                    items: vec![BoardPollCandidate {
                        external_id: "777".to_owned(),
                        rank: 1,
                        title: "Best Story".to_owned(),
                        url: "https://example.com/best".to_owned(),
                        discussion_url: Some("https://news.ycombinator.com/item?id=777".to_owned()),
                        author: Some("bob".to_owned()),
                        domain: Some("example.com".to_owned()),
                        published_at: None,
                        score: Some(500),
                        comment_count: Some(123),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    }],
                },
            )
            .await
            .unwrap();

        let refreshed = db.boards().get(&board.id).await.unwrap().unwrap();
        assert!(!roche_core::hrw::should_peer_poll_feed(
            roche_core::hrw::SERVER_PEER_ID,
            &[],
            &refreshed,
            Utc::now()
        ));

        let (resp, _) = db
            .sync()
            .merge_peer_state_prepared(
                &PeerSyncRequest {
                    peer_id: "fresh-peer".to_owned(),
                    since_seq: 0,
                    ..PeerSyncRequest::default()
                },
                &[],
                &[],
            )
            .await
            .unwrap();
        assert_eq!(resp.boards.len(), 1);
        assert_eq!(resp.boards[0].id, board.id);
        assert_eq!(resp.boards[0].snapshot_items.as_ref().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn test_remote_board_unarchive_clears_stale_poll_errors() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = Utc::now();
        let t_old = now - chrono::Duration::minutes(20);
        let t_new = now - chrono::Duration::minutes(2);
        let board_id = deterministic_board_id("hacker_news", "ask");

        // 1. Peer A pushes an archived board carrying stale poll error telemetry.
        let req_archived = PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "ask".to_owned(),
                source_url: "https://news.ycombinator.com/ask".to_owned(),
                source_config_json: r#"{"section":"ask"}"#.to_owned(),
                title: "Ask HN".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: false,
                last_polled_at: Some(t_old),
                last_polled_by: Some("peer-a".to_owned()),
                last_error: Some("HTTP 503".to_owned()),
                last_error_by: Some("peer-a".to_owned()),
                consecutive_failures: 4,
                snapshot_fetched_at: None,
                snapshot_hlc: String::new(),
                created_at: t_old,
                updated_at: t_old,
                hlc: "001795460400000-0000-peer-a".to_owned(),
                snapshot_items: None,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req_archived).await.unwrap();
        let archived = db.boards().get(&board_id).await.unwrap().unwrap();
        assert!(!archived.is_active);
        assert_eq!(archived.last_error.as_deref(), Some("HTTP 503"));
        assert_eq!(archived.consecutive_failures, 4);

        // 2. Peer B unarchives the board with a newer config HLC and no newer poll timestamp:
        //    stale error columns must clear while preserving last_polled_at / last_polled_by.
        let req_unarchive = PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "ask".to_owned(),
                source_url: "https://news.ycombinator.com/ask".to_owned(),
                source_config_json: r#"{"section":"ask"}"#.to_owned(),
                title: "Ask HN".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: true,
                last_polled_at: None,
                last_polled_by: None,
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: None,
                snapshot_hlc: String::new(),
                created_at: t_old,
                updated_at: t_new,
                hlc: "001795460900000-0000-peer-b".to_owned(),
                snapshot_items: None,
            }],
            ..PeerSyncRequest::default()
        };
        let _ = db.sync().merge_peer_state(&req_unarchive).await.unwrap();

        let unarchived = db.boards().get(&board_id).await.unwrap().unwrap();
        assert!(unarchived.is_active);
        assert_eq!(unarchived.last_polled_at, Some(t_old));
        assert_eq!(unarchived.last_polled_by.as_deref(), Some("peer-a"));
        assert!(unarchived.last_error.is_none());
        assert!(unarchived.last_error_by.is_none());
        assert_eq!(unarchived.consecutive_failures, 0);
    }
}
