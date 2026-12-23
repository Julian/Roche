use std::collections::{HashMap, HashSet};

use jiff::SignedDuration;
use roche_core::UtcDateTime;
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
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    super::{
        SyncRepo,
        models::{PreparedSyncBoard, PreparedSyncBoardItem, SyncBoardItemStateRecord},
    },
    MergeContext,
};
use crate::db::{
    ActivityEntityType, BoardRepo, DbResult as Result, query_util::fetch_chunked_scalar_by_ids,
};

#[derive(sqlx::FromRow)]
struct ExistingBoardRow {
    id: String,
    title: String,
    source_url: String,
    source_config_json: String,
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
    hlc: String,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct PrefetchedBoardItemStateRow {
    board_id: String,
    external_id: String,
    seen_at: Option<UtcDateTime>,
    dismissed_at: Option<UtcDateTime>,
    last_seen_in_snapshot_at: UtcDateTime,
    updated_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

struct PreparedBoardItemState<'a> {
    target_board_id: &'a str,
    external_id: &'a str,
    state: &'a SyncBoardItemStateRecord,
    inc_last_seen: UtcDateTime,
    inc_updated: UtcDateTime,
    is_expired: bool,
}

impl SyncRepo<'_> {
    pub(super) async fn merge_incoming_boards_in_tx(
        conn: &mut SqliteConnection,
        boards: &[PreparedSyncBoard],
        ctx: &mut MergeContext<'_>,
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
        ctx: &mut MergeContext<'_>,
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
            if !raw_id.is_empty() {
                ctx.echo(|s| s.boards.taint(raw_id.to_owned()));
            }
            ctx.echo(|s| s.boards.taint(det_id.clone()));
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

        let input_exact = !prepared.server_modified
            && !raw_id.is_empty()
            && raw_id == board.id
            && !board.hlc.trim().is_empty()
            && config_hlc == board.hlc.trim()
            && safe_created == board.created_at
            && safe_updated == board.updated_at
            && safe_title == board.title
            && safe_interval == board.poll_interval
            && inc_telemetry.last_polled_at == board.last_polled_at
            && inc_telemetry.last_polled_by == board.last_polled_by
            && inc_telemetry.last_error == board.last_error
            && inc_telemetry.last_error_by == board.last_error_by
            && inc_telemetry.consecutive_failures == board.consecutive_failures;

        let existing: Option<ExistingBoardRow> = sqlx::query_as(
            "SELECT id, title, source_url, source_config_json, order_mode, poll_interval,
                    is_active, last_polled_at, last_polled_by, last_error, last_error_by,
                    consecutive_failures, snapshot_fetched_at, snapshot_hlc, hlc, sync_seq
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

        let existing_was_present = existing.is_some();
        let (target_board_id, current_snap_hlc, existing_snap_fetched_at, row_clean) = if let Some(
            ex,
        ) =
            existing
        {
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

            let clean = input_exact
                && ex.id == raw_id
                && ex.sync_seq <= ctx.since_seq
                && config_wins
                && merged_telemetry == inc_telemetry;
            (ex.id, ex.snapshot_hlc, ex.snapshot_fetched_at, clean)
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

            let clean = input_exact && target_id == raw_id;
            (target_id, String::new(), None, clean)
        };

        // 3. Board Snapshot replacement
        let snap_clean = match prepared.snapshot_items {
            Some(ref items) if !board.snapshot_hlc.trim().is_empty() => {
                Self::merge_board_snapshot_in_tx(
                    conn,
                    &target_board_id,
                    (&current_snap_hlc, existing_snap_fetched_at),
                    board.snapshot_fetched_at,
                    &board.snapshot_hlc,
                    items,
                    ctx,
                )
                .await?
            }
            Some(_) => false,
            None => {
                if existing_was_present {
                    board.snapshot_hlc == current_snap_hlc
                        && board.snapshot_fetched_at == existing_snap_fetched_at
                } else {
                    board.snapshot_hlc.is_empty() && board.snapshot_fetched_at.is_none()
                }
            }
        };

        ctx.echo(|s| s.boards.record(target_board_id.clone(), row_clean && snap_clean));
        Ok(())
    }

    #[allow(clippy::too_many_lines)]
    async fn merge_board_snapshot_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        existing_snap: (&str, Option<UtcDateTime>),
        raw_snapshot_fetched_at: Option<UtcDateTime>,
        raw_snapshot_hlc: &str,
        items: &[PreparedSyncBoardItem],
        ctx: &MergeContext<'_>,
    ) -> Result<bool> {
        let (existing_snap_hlc, existing_snap_fetched_at) = existing_snap;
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
            return Ok(false);
        }

        sqlx::query("DELETE FROM board_items WHERE board_id = ?")
            .bind(board_id)
            .execute(&mut *conn)
            .await?;

        let mut inserted_ids = Vec::with_capacity(items.len());
        let mut seen = HashSet::with_capacity(items.len());
        let mut fallback_rank: i64 = 0;
        let mut all_items_exact = true;

        for item in items {
            if let Some((ext_id, item_exact)) = Self::insert_synced_board_item_in_tx(
                conn,
                board_id,
                item,
                &mut seen,
                &mut fallback_rank,
                ctx.now,
            )
            .await?
            {
                all_items_exact &= item_exact;
                inserted_ids.push(ext_id);
            } else {
                all_items_exact = false;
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

        if snap_ord.is_eq()
            && local_item_count == 0
            && !inserted_ids.is_empty()
            && inc_snap_hlc == existing_snap_hlc
            && existing_snap_fetched_at == Some(safe_snap_fetched)
        {
            // Equal-HLC hydration of a previously empty snapshot leaves `snapshot_hlc` and
            // `snapshot_fetched_at` unchanged, so `boards_sync_seq_au` does not fire; advance
            // `sync_seq` and `snapshot_sync_seq` explicitly so peers receive the hydrated items.
            sqlx::query("UPDATE sync_clock SET current_seq = current_seq + 1 WHERE id = 1")
                .execute(&mut *conn)
                .await?;
            sqlx::query(
                "UPDATE boards
                 SET sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1),
                     snapshot_sync_seq = (SELECT current_seq FROM sync_clock WHERE id = 1)
                 WHERE id = ?",
            )
            .bind(board_id)
            .execute(&mut *conn)
            .await?;
        }

        Ok(all_items_exact
            && raw_snapshot_fetched_at == Some(safe_snap_fetched)
            && inc_snap_hlc == raw_snapshot_hlc.trim()
            && snap_ord.is_gt())
    }

    async fn insert_synced_board_item_in_tx<'a>(
        conn: &mut SqliteConnection,
        board_id: &str,
        item: &'a PreparedSyncBoardItem,
        seen: &mut HashSet<&'a str>,
        fallback_rank: &mut i64,
        now: UtcDateTime,
    ) -> Result<Option<(String, bool)>> {
        let ext_id = item.external_id.as_str();
        if !seen.insert(ext_id) {
            return Ok(None);
        }
        *fallback_rank = fallback_rank.saturating_add(1);
        let rank = if item.rank >= 1 { item.rank } else { *fallback_rank };
        let fetched_at = clamp_incoming_timestamp(item.fetched_at, now);
        let published_at = clamp_incoming_timestamp_opt(item.published_at, now);
        let item_exact = !item.server_modified
            && rank == item.rank
            && fetched_at == item.fetched_at
            && published_at == item.published_at;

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

        Ok(Some((ext_id.to_owned(), item_exact)))
    }

    pub(super) async fn merge_incoming_board_item_states_in_tx(
        conn: &mut SqliteConnection,
        states: &[SyncBoardItemStateRecord],
        board_id_remap: &HashMap<String, String>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if states.is_empty() {
            return Ok(());
        }
        let grace_cutoff = ctx.now - SignedDuration::from_hours(BOARD_STATE_GRACE_HOURS);

        let mut candidate_items: Vec<PreparedBoardItemState<'_>> = Vec::with_capacity(states.len());
        let mut unique_board_ids: Vec<&str> = Vec::new();
        let mut seen_boards: HashSet<&str> = HashSet::new();
        for st in states {
            let raw_board_id = st.board_id.trim();
            let external_id = st.external_id.trim();
            if raw_board_id.is_empty() || external_id.is_empty() {
                continue;
            }
            let target_board_id =
                board_id_remap.get(raw_board_id).map_or(raw_board_id, String::as_str);
            if seen_boards.insert(target_board_id) {
                unique_board_ids.push(target_board_id);
            }
            let inc_last_seen = clamp_incoming_timestamp(st.last_seen_in_snapshot_at, ctx.now);
            let inc_updated = clamp_incoming_timestamp(st.updated_at, ctx.now);
            candidate_items.push(PreparedBoardItemState {
                target_board_id,
                external_id,
                state: st,
                inc_last_seen,
                inc_updated,
                is_expired: inc_last_seen.max(inc_updated) < grace_cutoff,
            });
        }
        if candidate_items.is_empty() {
            return Ok(());
        }

        let existing_boards: HashSet<String> = fetch_chunked_scalar_by_ids(
            conn,
            &unique_board_ids,
            "SELECT id FROM boards WHERE id IN (",
            ")",
        )
        .await?
        .into_iter()
        .collect();
        if existing_boards.is_empty() {
            return Ok(());
        }

        // Ignore incoming expired states if older than the 48h grace window AND not in the current
        // snapshot. Checking the grace cutoff first avoids querying `board_items` for all fresh
        // within-grace states.
        let mut expired_pairs: Vec<(&str, &str)> = Vec::new();
        let mut seen_expired: HashSet<(&str, &str)> = HashSet::new();
        for item in &candidate_items {
            if item.is_expired && existing_boards.contains(item.target_board_id) {
                let pair = (item.target_board_id, item.external_id);
                if seen_expired.insert(pair) {
                    expired_pairs.push(pair);
                }
            }
        }
        let in_snapshot = if expired_pairs.is_empty() {
            HashMap::new()
        } else {
            Self::prefetch_in_snapshot_board_items_in_tx(conn, &expired_pairs).await?
        };

        let mut eligible_items: Vec<PreparedBoardItemState<'_>> =
            Vec::with_capacity(candidate_items.len());
        let mut eligible_pairs: Vec<(&str, &str)> = Vec::new();
        let mut seen_eligible: HashSet<(&str, &str)> = HashSet::new();
        for item in candidate_items {
            if !existing_boards.contains(item.target_board_id) {
                continue;
            }
            if item.is_expired
                && !in_snapshot
                    .get(item.target_board_id)
                    .is_some_and(|exts| exts.contains(item.external_id))
            {
                continue;
            }
            let pair = (item.target_board_id, item.external_id);
            if seen_eligible.insert(pair) {
                eligible_pairs.push(pair);
            }
            eligible_items.push(item);
        }
        if eligible_items.is_empty() {
            return Ok(());
        }

        let mut existing_states =
            Self::prefetch_existing_board_item_states_in_tx(conn, &eligible_pairs).await?;
        for item in &eligible_items {
            Self::apply_single_board_item_state_in_tx(conn, item, &mut existing_states, ctx)
                .await?;
        }
        Ok(())
    }

    async fn prefetch_in_snapshot_board_items_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(&str, &str)],
    ) -> Result<HashMap<String, HashSet<String>>> {
        let mut out: HashMap<String, HashSet<String>> = HashMap::new();
        for chunk in pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(bid, eid) AS (");
            qb.push_values(chunk, |mut b, (bid, eid)| {
                b.push_bind((*bid).to_owned()).push_bind((*eid).to_owned());
            });
            qb.push(
                ") SELECT bi.board_id, bi.external_id
                   FROM k
                   JOIN board_items bi
                     ON bi.board_id = k.bid AND bi.external_id = k.eid",
            );
            let rows: Vec<(String, String)> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            for (board_id, external_id) in rows {
                out.entry(board_id).or_default().insert(external_id);
            }
        }
        Ok(out)
    }

    async fn prefetch_existing_board_item_states_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(&str, &str)],
    ) -> Result<HashMap<(String, String), (BoardItemStateSnapshot, i64)>> {
        let mut out = HashMap::new();
        for chunk in pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(bid, eid) AS (");
            qb.push_values(chunk, |mut b, (bid, eid)| {
                b.push_bind((*bid).to_owned()).push_bind((*eid).to_owned());
            });
            qb.push(
                ") SELECT bis.board_id, bis.external_id, bis.seen_at, bis.dismissed_at,
                          bis.last_seen_in_snapshot_at, bis.updated_at, bis.hlc, bis.sync_seq
                   FROM k
                   JOIN board_item_states bis
                     ON bis.board_id = k.bid AND bis.external_id = k.eid",
            );
            let rows: Vec<PrefetchedBoardItemStateRow> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            for row in rows {
                out.insert(
                    (row.board_id, row.external_id),
                    (
                        BoardItemStateSnapshot {
                            seen_at: row.seen_at,
                            dismissed_at: row.dismissed_at,
                            last_seen_in_snapshot_at: row.last_seen_in_snapshot_at,
                            updated_at: row.updated_at,
                            hlc: row.hlc,
                        },
                        row.sync_seq,
                    ),
                );
            }
        }
        Ok(out)
    }

    async fn apply_single_board_item_state_in_tx(
        conn: &mut SqliteConnection,
        item: &PreparedBoardItemState<'_>,
        existing_states: &mut HashMap<(String, String), (BoardItemStateSnapshot, i64)>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let inc_seen = clamp_incoming_timestamp_opt(item.state.seen_at, ctx.now);
        let inc_dismissed = clamp_incoming_timestamp_opt(item.state.dismissed_at, ctx.now);
        let inc_hlc = resolve_or_synthesize_hlc(
            &item.state.hlc,
            Some(item.inc_updated),
            ctx.now,
            ctx.peer_id,
        );
        let inc_snap = BoardItemStateSnapshot {
            seen_at: inc_seen,
            dismissed_at: inc_dismissed,
            last_seen_in_snapshot_at: item.inc_last_seen,
            updated_at: item.inc_updated,
            hlc: inc_hlc,
        };
        let input_exact = item.state.board_id == item.target_board_id
            && item.state.external_id == item.external_id
            && !item.state.hlc.trim().is_empty()
            && inc_snap.hlc == item.state.hlc.trim()
            && inc_snap.seen_at == item.state.seen_at
            && inc_snap.dismissed_at == item.state.dismissed_at
            && inc_snap.last_seen_in_snapshot_at == item.state.last_seen_in_snapshot_at
            && inc_snap.updated_at == item.state.updated_at;
        let key = (item.target_board_id.to_owned(), item.external_id.to_owned());

        if let Some((ex_snap, ex_sync_seq)) = existing_states.get(&key) {
            let ex_sync_seq = *ex_sync_seq;
            let merged = resolve_merged_board_item_state(ex_snap, &inc_snap, ctx.now);
            let is_clean = input_exact
                && ex_sync_seq <= ctx.since_seq
                && compare_hlc(&inc_snap.hlc, &ex_snap.hlc).is_gt()
                && merged == inc_snap;
            if &merged != ex_snap {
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
                .bind(item.target_board_id)
                .bind(item.external_id)
                .execute(&mut *conn)
                .await?;
                existing_states.insert(key, (merged, ctx.since_seq.saturating_add(1)));
            }
            ctx.echo(|s| {
                s.board_item_states.record(
                    (item.target_board_id.to_owned(), item.external_id.to_owned()),
                    is_clean,
                );
            });
        } else {
            sqlx::query(
                "INSERT INTO board_item_states
                 (board_id, external_id, seen_at, dismissed_at,
                  last_seen_in_snapshot_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?, ?)",
            )
            .bind(item.target_board_id)
            .bind(item.external_id)
            .bind(inc_snap.seen_at)
            .bind(inc_snap.dismissed_at)
            .bind(inc_snap.last_seen_in_snapshot_at)
            .bind(inc_snap.updated_at)
            .bind(&inc_snap.hlc)
            .execute(&mut *conn)
            .await?;
            existing_states.insert(key, (inc_snap, ctx.since_seq.saturating_add(1)));
            ctx.echo(|s| {
                s.board_item_states.record(
                    (item.target_board_id.to_owned(), item.external_id.to_owned()),
                    input_exact,
                );
            });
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
        let now = UtcDateTime::now();
        let t_old = now - SignedDuration::from_mins(30);
        let t_new = now - SignedDuration::from_mins(5);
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
                    seen_at: Some(now - SignedDuration::from_hours(60)),
                    dismissed_at: Some(now - SignedDuration::from_hours(60)),
                    last_seen_in_snapshot_at: now - SignedDuration::from_hours(60),
                    updated_at: now - SignedDuration::from_hours(60),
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
        let now = UtcDateTime::now();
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
        let links = roche_core::boards::extract_discussions_with_hn_ids(&meta_str, &[]);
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
            UtcDateTime::now()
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
        let now = UtcDateTime::now();
        let t_old = now - SignedDuration::from_mins(20);
        let t_new = now - SignedDuration::from_mins(2);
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

    #[tokio::test]
    async fn test_board_item_state_grace_cutoff_keeps_fresh_and_in_snapshot_expired_drops_absent_expired()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let fresh_ts = now - SignedDuration::from_hours(2);
        let expired_ts = now - SignedDuration::from_hours(BOARD_STATE_GRACE_HOURS + 12);
        let board_id = deterministic_board_id("hacker_news", "best");

        let req = PeerSyncRequest {
            peer_id: "peer-grace".to_owned(),
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "best".to_owned(),
                source_url: "https://news.ycombinator.com/best".to_owned(),
                source_config_json: r#"{"section":"best"}"#.to_owned(),
                title: "HN Best".to_owned(),
                order_mode: BoardOrderMode::Ranked,
                poll_interval: 30,
                is_active: true,
                last_polled_at: Some(fresh_ts),
                last_polled_by: Some("peer-grace".to_owned()),
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: Some(fresh_ts),
                snapshot_hlc: "001795460400000-0001-peer-grace".to_owned(),
                created_at: expired_ts,
                updated_at: fresh_ts,
                hlc: "001795460400000-0000-peer-grace".to_owned(),
                snapshot_items: Some(vec![SyncBoardItemRecord {
                    external_id: "still-pinned".to_owned(),
                    rank: 1,
                    title: "Long-lived Story".to_owned(),
                    url: "https://example.com/pinned".to_owned(),
                    discussion_url: None,
                    author: None,
                    domain: Some("example.com".to_owned()),
                    published_at: Some(expired_ts),
                    score: Some(500),
                    comment_count: Some(100),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                    fetched_at: fresh_ts,
                }]),
            }],
            board_item_states: vec![
                // 1. Within 48h grace window and NOT in snapshot -> kept.
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "fresh-absent".to_owned(),
                    seen_at: Some(fresh_ts),
                    dismissed_at: Some(fresh_ts),
                    last_seen_in_snapshot_at: fresh_ts,
                    updated_at: fresh_ts,
                    hlc: "001795460400000-0002-peer-grace".to_owned(),
                },
                // 2. Older than 48h grace window BUT still in snapshot -> kept.
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "still-pinned".to_owned(),
                    seen_at: Some(expired_ts),
                    dismissed_at: Some(expired_ts),
                    last_seen_in_snapshot_at: expired_ts,
                    updated_at: expired_ts,
                    hlc: "001795400000000-0001-peer-grace".to_owned(),
                },
                // 3. Older than 48h grace window AND absent from snapshot -> ignored.
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "expired-absent".to_owned(),
                    seen_at: Some(expired_ts),
                    dismissed_at: Some(expired_ts),
                    last_seen_in_snapshot_at: expired_ts,
                    updated_at: expired_ts,
                    hlc: "001795400000000-0002-peer-grace".to_owned(),
                },
            ],
            ..PeerSyncRequest::default()
        };

        let (resp, _) = db.sync().merge_peer_state(&req).await.unwrap();
        let kept_ids: HashSet<&str> =
            resp.board_item_states.iter().map(|s| s.external_id.as_str()).collect();
        assert!(kept_ids.contains("fresh-absent"));
        assert!(kept_ids.contains("still-pinned"));
        assert!(!kept_ids.contains("expired-absent"));
    }

    #[tokio::test]
    async fn test_board_item_states_batch_prefetch_handles_same_batch_duplicates() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let now = UtcDateTime::now();
        let t_old = now - SignedDuration::from_mins(30);
        let t_mid = now - SignedDuration::from_mins(20);
        let t_new = now - SignedDuration::from_mins(5);
        let expired_ts = now - SignedDuration::from_hours(BOARD_STATE_GRACE_HOURS + 12);
        let board_id = deterministic_board_id("hacker_news", "new");

        let hlc_old = "001795460400000-0001-peer-dup";
        let hlc_mid = "001795460500000-0001-peer-dup";
        let hlc_mid2 = "001795460600000-0001-peer-dup";
        let hlc_new = "001795460900000-0001-peer-dup";

        // Seed the board and one pre-existing state row.
        let seed_req = PeerSyncRequest {
            peer_id: "peer-seed".to_owned(),
            since_seq: 0,
            boards: vec![SyncBoardRecord {
                id: board_id.clone(),
                adapter_type: BoardType::HackerNews,
                source_key: "new".to_owned(),
                source_url: "https://news.ycombinator.com/newest".to_owned(),
                source_config_json: r#"{"section":"new"}"#.to_owned(),
                title: "HN New".to_owned(),
                order_mode: BoardOrderMode::Chronological,
                poll_interval: 30,
                is_active: true,
                last_polled_at: Some(t_mid),
                last_polled_by: Some("peer-seed".to_owned()),
                last_error: None,
                last_error_by: None,
                consecutive_failures: 0,
                snapshot_fetched_at: Some(t_mid),
                snapshot_hlc: "001795460500000-0000-peer-seed".to_owned(),
                created_at: t_old,
                updated_at: t_mid,
                hlc: "001795460500000-0000-peer-seed".to_owned(),
                snapshot_items: Some(Vec::new()),
            }],
            board_item_states: vec![SyncBoardItemStateRecord {
                board_id: board_id.clone(),
                external_id: "pre-existing".to_owned(),
                seen_at: Some(t_mid),
                dismissed_at: None,
                last_seen_in_snapshot_at: t_mid,
                updated_at: t_mid,
                hlc: hlc_mid.to_owned(),
            }],
            ..PeerSyncRequest::default()
        };
        db.sync().merge_peer_state(&seed_req).await.unwrap();

        // Single batch with duplicate (board_id, external_id) entries across brand-new,
        // pre-existing, and expired-then-fresh cases.
        let dup_req = PeerSyncRequest {
            peer_id: "peer-dup".to_owned(),
            since_seq: 0,
            board_item_states: vec![
                // 1. Brand-new duplicate: older first, newer second -> insert then LWW update.
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "dup-new".to_owned(),
                    seen_at: Some(t_old),
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_old,
                    updated_at: t_old,
                    hlc: hlc_old.to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "dup-new".to_owned(),
                    seen_at: Some(t_old),
                    dismissed_at: Some(t_new),
                    last_seen_in_snapshot_at: t_new,
                    updated_at: t_new,
                    hlc: hlc_new.to_owned(),
                },
                // 2. Brand-new duplicate: newer first, older second -> newer HLC preserved,
                //    `last_seen_in_snapshot_at` advances monotonically.
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "dup-new-older-second".to_owned(),
                    seen_at: Some(t_new),
                    dismissed_at: Some(t_new),
                    last_seen_in_snapshot_at: t_mid,
                    updated_at: t_new,
                    hlc: hlc_new.to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "dup-new-older-second".to_owned(),
                    seen_at: None,
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_new,
                    updated_at: t_old,
                    hlc: hlc_old.to_owned(),
                },
                // 3. Pre-existing duplicate: older (loses) -> newer (wins) -> middle (must NOT
                //    downgrade the cached in-batch winner).
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "pre-existing".to_owned(),
                    seen_at: None,
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_old,
                    updated_at: t_old,
                    hlc: hlc_old.to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "pre-existing".to_owned(),
                    seen_at: Some(t_mid),
                    dismissed_at: Some(t_new),
                    last_seen_in_snapshot_at: t_new,
                    updated_at: t_new,
                    hlc: hlc_new.to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "pre-existing".to_owned(),
                    seen_at: None,
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_mid,
                    updated_at: t_mid,
                    hlc: hlc_mid2.to_owned(),
                },
                // 4. Expired absent first (dropped) followed by fresh state (inserted).
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "expired-then-fresh".to_owned(),
                    seen_at: Some(expired_ts),
                    dismissed_at: Some(expired_ts),
                    last_seen_in_snapshot_at: expired_ts,
                    updated_at: expired_ts,
                    hlc: hlc_new.to_owned(),
                },
                SyncBoardItemStateRecord {
                    board_id: board_id.clone(),
                    external_id: "expired-then-fresh".to_owned(),
                    seen_at: Some(t_mid),
                    dismissed_at: None,
                    last_seen_in_snapshot_at: t_mid,
                    updated_at: t_mid,
                    hlc: hlc_mid.to_owned(),
                },
            ],
            ..PeerSyncRequest::default()
        };

        let (resp, _) = db.sync().merge_peer_state(&dup_req).await.unwrap();
        let by_ext: HashMap<&str, &SyncBoardItemStateRecord> =
            resp.board_item_states.iter().map(|s| (s.external_id.as_str(), s)).collect();

        let dup_new = by_ext["dup-new"];
        assert_eq!(dup_new.hlc, hlc_new);
        assert_eq!(dup_new.seen_at, Some(t_old));
        assert_eq!(dup_new.dismissed_at, Some(t_new));
        assert_eq!(dup_new.last_seen_in_snapshot_at, t_new);

        let dup_older = by_ext["dup-new-older-second"];
        assert_eq!(dup_older.hlc, hlc_new);
        assert_eq!(dup_older.seen_at, Some(t_new));
        assert_eq!(dup_older.dismissed_at, Some(t_new));
        assert_eq!(dup_older.last_seen_in_snapshot_at, t_new);

        let pre = by_ext["pre-existing"];
        assert_eq!(pre.hlc, hlc_new);
        assert_eq!(pre.seen_at, Some(t_mid));
        assert_eq!(pre.dismissed_at, Some(t_new));
        assert_eq!(pre.last_seen_in_snapshot_at, t_new);

        let exp_fresh = by_ext["expired-then-fresh"];
        assert_eq!(exp_fresh.hlc, hlc_mid);
        assert_eq!(exp_fresh.seen_at, Some(t_mid));
        assert_eq!(exp_fresh.dismissed_at, None);
    }
}
