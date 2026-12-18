use chrono::{DateTime, Utc};
use roche_core::{
    boards::{
        BoardOrderMode, BoardSourceSpec, BoardType, extract_hn_item_id,
        merge_discussions_into_metadata_json,
    },
    identity::{
        board_natural_key, canonicalize_sync_url, canonicalize_url_match_key,
        deterministic_board_id, deterministic_item_id, item_natural_key,
    },
    media_urls::extract_arxiv_id,
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    BoardRepo,
    models::{
        Board, BoardItem, BoardItemState, BoardItemView, BoardPromoteAction, BoardPromoteContent,
        BoardPromoteOutcome, ExistingPromoteEntry, LinkedFeedEntryState, PreparedPromoteItem,
        creators_json_matches_submitter,
    },
    queries::append_board_item_match_predicate,
};
use crate::{
    db::{
        ActivityEntityType, CatalogRepo, ConsumptionStatus, ContentType, DbError,
        DbResult as Result, EntryKind, InboxState, Item, SyncRepo, TagRepo, WriteTx,
        entries_core::{self, EntryInsertParams, EntryStateUpsert, resolve_dedup_entry_id},
        items::{
            ItemContentProjection, item_select_query_builder, set_collection_flag_membership_in_tx,
            set_favorite_membership_in_tx,
        },
        query_util::push_bound_id_list,
        serialize_creators_json,
    },
    util::clock::now_utc,
};

impl BoardRepo<'_> {
    pub async fn create(
        &self,
        spec: &BoardSourceSpec,
        title: Option<&str>,
        order_mode: Option<BoardOrderMode>,
        poll_interval: i64,
    ) -> Result<Board> {
        let adapter_str = spec.adapter_type.as_str();
        let det_id = deterministic_board_id(adapter_str, &spec.source_key);
        let nat_key = board_natural_key(adapter_str, &spec.source_key);
        let canon_source_url = canonicalize_sync_url(&spec.source_url);
        let final_title =
            title.map(str::trim).filter(|s| !s.is_empty()).unwrap_or(spec.default_title.as_str());
        let final_order = order_mode.unwrap_or(spec.default_order_mode);
        let safe_interval = poll_interval.max(1);
        let now = now_utc();

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Board, &nat_key).await?;
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Board, &det_id).await?;

        let existing: Option<(String, bool)> = sqlx::query_as(
            "SELECT id, is_active FROM boards WHERE adapter_type = ? AND source_key = ? LIMIT 1",
        )
        .bind(spec.adapter_type)
        .bind(&spec.source_key)
        .fetch_optional(tx.conn())
        .await?;

        if let Some((existing_id, is_active)) = existing {
            if is_active {
                return Err(DbError::Conflict(format!(
                    "Board '{}' ({}) already exists",
                    spec.default_title, spec.source_key
                )));
            }
            let board = Self::reactivate_archived_board_in_tx(
                &mut tx,
                &existing_id,
                spec,
                final_title,
                final_order,
                safe_interval,
                &canon_source_url,
                now,
            )
            .await?;
            tx.commit().await?;
            return Ok(board);
        }

        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT INTO boards
             (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
              poll_interval, is_active, created_at, updated_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
        )
        .bind(&det_id)
        .bind(spec.adapter_type)
        .bind(&spec.source_key)
        .bind(&canon_source_url)
        .bind(&spec.source_config_json)
        .bind(final_title)
        .bind(final_order)
        .bind(safe_interval)
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;

        let board = Self::get_in_conn(tx.conn(), &det_id)
            .await?
            .ok_or_else(|| DbError::Internal("Board disappeared after insert".to_owned()))?;
        tx.commit().await?;
        Ok(board)
    }

    #[allow(clippy::too_many_arguments)]
    async fn reactivate_archived_board_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        spec: &BoardSourceSpec,
        title: &str,
        order_mode: BoardOrderMode,
        poll_interval: i64,
        canon_source_url: &str,
        now: DateTime<Utc>,
    ) -> Result<Board> {
        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::Board, existing_id).await?;
        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE boards
             SET is_active = 1,
                 title = ?,
                 order_mode = ?,
                 poll_interval = ?,
                 source_url = ?,
                 source_config_json = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(title)
        .bind(order_mode)
        .bind(poll_interval)
        .bind(canon_source_url)
        .bind(&spec.source_config_json)
        .bind(now)
        .bind(&hlc)
        .bind(existing_id)
        .execute(tx.conn())
        .await?;

        Self::get_in_conn(tx.conn(), existing_id)
            .await?
            .ok_or_else(|| DbError::Internal("Board disappeared after reactivation".to_owned()))
    }

    pub async fn update(
        &self,
        id: &str,
        title: Option<&str>,
        order_mode: Option<BoardOrderMode>,
        poll_interval: Option<i64>,
        is_active: Option<bool>,
    ) -> Result<bool> {
        if title.is_none() && order_mode.is_none() && poll_interval.is_none() && is_active.is_none()
        {
            return Ok(self.get(id).await?.is_some());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(String, BoardOrderMode, i64, bool)> = sqlx::query_as(
            "SELECT title, order_mode, poll_interval, is_active FROM boards WHERE id = ?",
        )
        .bind(id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((cur_title, cur_order, cur_interval, cur_active)) = existing else {
            return Ok(false);
        };

        let next_title = title.map(str::trim).filter(|s| !s.is_empty()).unwrap_or(&cur_title);
        let next_order = order_mode.unwrap_or(cur_order);
        let next_interval = poll_interval.map_or(cur_interval, |v| v.max(1));
        let next_active = is_active.unwrap_or(cur_active);

        if next_title == cur_title
            && next_order == cur_order
            && next_interval == cur_interval
            && next_active == cur_active
        {
            return Ok(true);
        }

        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE boards
             SET title = ?,
                 order_mode = ?,
                 poll_interval = ?,
                 is_active = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(next_title)
        .bind(next_order)
        .bind(next_interval)
        .bind(next_active)
        .bind(now)
        .bind(&hlc)
        .bind(id)
        .execute(tx.conn())
        .await?;

        tx.commit().await?;
        Ok(true)
    }

    pub async fn archive(&self, id: &str) -> Result<bool> {
        self.update(id, None, None, None, Some(false)).await
    }

    pub async fn unarchive(&self, id: &str) -> Result<bool> {
        self.update(id, None, None, None, Some(true)).await
    }

    pub async fn delete(&self, id: &str) -> Result<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(BoardType, String)> =
            sqlx::query_as("SELECT adapter_type, source_key FROM boards WHERE id = ?")
                .bind(id)
                .fetch_optional(tx.conn())
                .await?;
        let Some((adapter_type, source_key)) = existing else {
            return Ok(false);
        };

        sqlx::query("DELETE FROM boards WHERE id = ?").bind(id).execute(tx.conn()).await?;

        let nat_key = board_natural_key(adapter_type.as_str(), &source_key);
        SyncRepo::record_tombstone(&mut tx, ActivityEntityType::Board, &nat_key, now).await?;
        tx.commit().await?;
        Ok(true)
    }

    pub async fn mark_seen(&self, board_id: &str, external_id: &str) -> Result<BoardItemState> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let snap_ts =
            Self::resolve_snapshot_ts_in_tx(tx.conn(), board_id, external_id, now).await?;
        let hlc = tx.next_hlc().await?;

        sqlx::query(
            "INSERT INTO board_item_states
             (board_id, external_id, seen_at, dismissed_at, last_seen_in_snapshot_at, updated_at, hlc)
             VALUES (?, ?, ?, NULL, ?, ?, ?)
             ON CONFLICT(board_id, external_id) DO UPDATE SET
                 seen_at = COALESCE(board_item_states.seen_at, excluded.seen_at),
                 last_seen_in_snapshot_at = CASE
                     WHEN strftime('%Y-%m-%dT%H:%M:%fZ', excluded.last_seen_in_snapshot_at)
                        > strftime('%Y-%m-%dT%H:%M:%fZ', board_item_states.last_seen_in_snapshot_at)
                     THEN excluded.last_seen_in_snapshot_at
                     ELSE board_item_states.last_seen_in_snapshot_at
                 END,
                 updated_at = CASE
                     WHEN board_item_states.seen_at IS NULL THEN excluded.updated_at
                     ELSE board_item_states.updated_at
                 END,
                 hlc = CASE
                     WHEN board_item_states.seen_at IS NULL THEN excluded.hlc
                     ELSE board_item_states.hlc
                 END",
        )
        .bind(board_id)
        .bind(external_id)
        .bind(now)
        .bind(snap_ts)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;

        let state = Self::load_single_state_in_tx(tx.conn(), board_id, external_id).await?;
        tx.commit().await?;
        Ok(state)
    }

    async fn collect_board_item_candidate_ids_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_id: &str,
        fallback_url: Option<&str>,
    ) -> Result<Vec<String>> {
        let board_item: Option<(String, Option<String>)> = sqlx::query_as(
            "SELECT url, url_match_key FROM board_items WHERE board_id = ? AND external_id = ? LIMIT 1",
        )
        .bind(board_id)
        .bind(external_id)
        .fetch_optional(&mut *conn)
        .await?;

        let (effective_url, stored_match_key) = match board_item {
            Some((url, mk)) => (Some(url), mk),
            None => {
                (fallback_url.map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned), None)
            }
        };

        let mut candidate_ids: Vec<String> = Vec::new();
        let mut push_unique = |id: String| {
            if !candidate_ids.iter().any(|existing| existing == &id) {
                candidate_ids.push(id);
            }
        };

        if let Some(ref url) = effective_url {
            let match_key = stored_match_key.or_else(|| canonicalize_url_match_key(url));
            if let Some(ref mk) = match_key {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT id FROM entries WHERE merged_into_id IS NULL AND url_match_key = ",
                );
                qb.push_bind(mk)
                    .push(" AND kind NOT IN ")
                    .push(entries_core::DEDUP_CONTAINER_KINDS_SQL);
                let matched_by_key: Vec<String> =
                    qb.build_query_scalar().fetch_all(&mut *conn).await?;
                for id in matched_by_key {
                    push_unique(id);
                }
            }
            let canon_url = canonicalize_sync_url(url);
            let arxiv_id = extract_arxiv_id(url);
            let det_id = deterministic_item_id(None, url);
            if let Some(found) =
                resolve_dedup_entry_id(&mut *conn, &det_id, &canon_url, arxiv_id.as_deref()).await?
            {
                push_unique(found);
            }
        }

        let board_adapter: Option<BoardType> =
            sqlx::query_scalar("SELECT adapter_type FROM boards WHERE id = ? LIMIT 1")
                .bind(board_id)
                .fetch_optional(&mut *conn)
                .await?;
        if board_adapter == Some(BoardType::HackerNews)
            && let Some(hn_id) = extract_hn_item_id(external_id)
            && let Some(canon) = Self::find_hn_canonical_entry_id_in_tx(&mut *conn, &hn_id).await?
        {
            push_unique(canon);
        }

        Ok(candidate_ids)
    }

    async fn find_hn_canonical_entry_id_in_tx(
        conn: &mut SqliteConnection,
        hn_id: &str,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let Some(raw_id) = sqlx::query_scalar::<_, String>(
            "SELECT entry_id FROM entry_identifiers WHERE scheme = 'hacker_news' AND value = ? LIMIT 1",
        )
        .bind(hn_id)
        .fetch_optional(&mut *conn)
        .await?
        else {
            return Ok(None);
        };
        CatalogRepo::follow_merged_id_in_tx(&mut *conn, &raw_id).await
    }

    async fn resolve_linked_feed_entries_state_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_id: &str,
        fallback_url: Option<&str>,
    ) -> Result<Vec<LinkedFeedEntryState>> {
        let candidate_ids =
            Self::collect_board_item_candidate_ids_in_tx(conn, board_id, external_id, fallback_url)
                .await?;
        if candidate_ids.is_empty() {
            return Ok(Vec::new());
        }

        // If any matching entry (feed or standalone) is already finished/consumed, never mutate
        // feed inbox state when dismissing or undismissing the board story.
        let mut consumed_qb = QueryBuilder::<Sqlite>::new(
            "SELECT 1
             FROM entries e
             WHERE e.merged_into_id IS NULL
               AND e.kind NOT IN ",
        );
        consumed_qb.push(entries_core::DEDUP_CONTAINER_KINDS_SQL).push(" AND e.id IN (");
        push_bound_id_list(&mut consumed_qb, &candidate_ids);
        consumed_qb.push(
            ") AND EXISTS (
                 SELECT 1 FROM consumption_log cl
                 WHERE cl.entry_id = e.id AND cl.status = 'consumed'
             ) LIMIT 1",
        );
        if consumed_qb.build_query_scalar::<i64>().fetch_optional(&mut *conn).await?.is_some() {
            return Ok(Vec::new());
        }

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.id,
                    COALESCE(es.inbox_state, 'none') AS inbox_state,
                    COALESCE(es.progress, 0.0) AS progress, ",
        );
        qb.push(entries_core::IS_CONSUMED_ENTRY_SQL).push(
            " AS is_finished
             FROM entries e
             LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.id IN (",
        );
        push_bound_id_list(&mut qb, &candidate_ids);
        qb.push(") AND e.merged_into_id IS NULL AND e.kind NOT IN ")
            .push(entries_core::DEDUP_CONTAINER_KINDS_SQL)
            .push(
                " AND EXISTS (
                      SELECT 1 FROM collection_entries ce_f
                      JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                      WHERE ce_f.entry_id = e.id
                  )
             ORDER BY e.created_at ASC, e.id ASC",
            );
        let rows: Vec<LinkedFeedEntryState> = qb.build_query_as().fetch_all(&mut *conn).await?;
        Ok(rows)
    }

    async fn set_item_dismissed_in_tx(
        tx: &mut WriteTx<'_>,
        board_id: &str,
        external_id: &str,
        fallback_url: Option<&str>,
        dismissed: bool,
        now: DateTime<Utc>,
    ) -> Result<BoardItemState> {
        let snap_ts =
            Self::resolve_snapshot_ts_in_tx(tx.conn(), board_id, external_id, now).await?;
        let hlc = tx.next_hlc().await?;
        let dismissed_at = dismissed.then_some(now);

        sqlx::query(
            "INSERT INTO board_item_states
             (board_id, external_id, seen_at, dismissed_at, last_seen_in_snapshot_at, updated_at, hlc)
             VALUES (?, ?, NULL, ?, ?, ?, ?)
             ON CONFLICT(board_id, external_id) DO UPDATE SET
                 dismissed_at = excluded.dismissed_at,
                 last_seen_in_snapshot_at = CASE
                     WHEN strftime('%Y-%m-%dT%H:%M:%fZ', excluded.last_seen_in_snapshot_at)
                        > strftime('%Y-%m-%dT%H:%M:%fZ', board_item_states.last_seen_in_snapshot_at)
                     THEN excluded.last_seen_in_snapshot_at
                     ELSE board_item_states.last_seen_in_snapshot_at
                 END,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(board_id)
        .bind(external_id)
        .bind(dismissed_at)
        .bind(snap_ts)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;

        // Couple Board dismissal/restoration with Feed Inbox state for non-finished feed entries.
        // Never touch `consumption_log` or `read_at` if any linked entry is already finished.
        let (from_state, to_state) = if dismissed {
            (InboxState::Unread, InboxState::Dismissed)
        } else {
            (InboxState::Dismissed, InboxState::Unread)
        };
        let linked_entries = Self::resolve_linked_feed_entries_state_in_tx(
            tx.conn(),
            board_id,
            external_id,
            fallback_url,
        )
        .await?;
        for linked in linked_entries {
            if linked.inbox_state == from_state && !linked.is_finished {
                entries_core::upsert_entry_state_in_tx(
                    tx,
                    &EntryStateUpsert {
                        entry_id: &linked.id,
                        inbox_state: to_state,
                        read_at: None,
                        progress: linked.progress,
                        interaction_updated_at: Some(now),
                        updated_at: now,
                    },
                )
                .await?;
                entries_core::touch_entry_sync_seq_in_tx(tx.conn(), &linked.id, now).await?;
            }
        }

        Ok(Self::load_single_state_in_tx(tx.conn(), board_id, external_id).await?)
    }

    #[cfg(test)]
    pub async fn dismiss_item(&self, board_id: &str, external_id: &str) -> Result<BoardItemState> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let state =
            Self::set_item_dismissed_in_tx(&mut tx, board_id, external_id, None, true, now).await?;
        tx.commit().await?;
        Ok(state)
    }

    /// Atomically marks `external_id` dismissed and fetches the single backfill replacement at
    /// `backfill_offset` inside the same serialized write transaction so concurrent dismisses
    /// targeting the same slot never observe each other's writes and skip a backfill story.
    pub async fn dismiss_item_with_backfill(
        &self,
        board_id: &str,
        external_id: &str,
        backfill_offset: usize,
        fallback_url: Option<&str>,
    ) -> Result<Option<(BoardItemState, Option<BoardItemView>)>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let Some(order_mode): Option<BoardOrderMode> =
            sqlx::query_scalar("SELECT order_mode FROM boards WHERE id = ?")
                .bind(board_id)
                .fetch_optional(tx.conn())
                .await?
        else {
            return Ok(None);
        };
        let state =
            Self::set_item_dismissed_in_tx(&mut tx, board_id, external_id, fallback_url, true, now)
                .await?;
        let (backfill_items, _) = Self::fetch_items_view_in_conn(
            tx.conn(),
            board_id,
            order_mode,
            false,
            false,
            backfill_offset,
            1,
        )
        .await?;
        tx.commit().await?;
        Ok(Some((state, backfill_items.into_iter().next())))
    }

    #[cfg(test)]
    pub async fn undismiss_item(
        &self,
        board_id: &str,
        external_id: &str,
    ) -> Result<BoardItemState> {
        self.undismiss_item_with_url(board_id, external_id, None).await
    }

    pub async fn undismiss_item_with_url(
        &self,
        board_id: &str,
        external_id: &str,
        fallback_url: Option<&str>,
    ) -> Result<BoardItemState> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let state = Self::set_item_dismissed_in_tx(
            &mut tx,
            board_id,
            external_id,
            fallback_url,
            false,
            now,
        )
        .await?;
        tx.commit().await?;
        Ok(state)
    }

    /// Clears `board_item_states.dismissed_at` (with a fresh causal HLC) on any board story
    /// (active or paused) matching `entry_id` when that feed entry is restored back to Unread.
    pub(crate) async fn clear_board_dismissals_for_entry_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let Some(keys) = Self::load_entry_board_match_keys_in_tx(tx.conn(), entry_id, None).await?
        else {
            return Ok(());
        };

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT DISTINCT bis.board_id, bis.external_id
             FROM board_item_states bis
             JOIN board_items bi
               ON bi.board_id = bis.board_id AND bi.external_id = bis.external_id
             JOIN boards b ON b.id = bi.board_id
             WHERE bis.dismissed_at IS NOT NULL AND ",
        );
        append_board_item_match_predicate(&mut qb, &keys);

        let matched: Vec<(String, String)> = qb.build_query_as().fetch_all(tx.conn()).await?;
        for (board_id, external_id) in matched {
            let hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE board_item_states
                 SET dismissed_at = NULL,
                     updated_at = ?,
                     hlc = ?
                 WHERE board_id = ? AND external_id = ?",
            )
            .bind(now)
            .bind(&hlc)
            .bind(&board_id)
            .bind(&external_id)
            .execute(tx.conn())
            .await?;
        }
        Ok(())
    }

    /// Atomically promotes a board item into the permanent `entries` graph (deduplicating via
    /// canonical URL / arXiv ID), attaching external identifiers and union-merging `discussions`
    /// metadata without ever putting new entries into Feed Inbox (`inbox_state = 'none'`), and
    /// applies the requested promotion action (`Queue`, `Star`, `Finish`, `Tag`, or `List`).
    pub async fn promote_item_to_entry(
        &self,
        board: &Board,
        item: &BoardItem,
        content: &BoardPromoteContent,
        action: &BoardPromoteAction,
    ) -> Result<BoardPromoteOutcome> {
        let prepared = PreparedPromoteItem::from_board_item(board, item, content)?;
        let now = now_utc();

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        SyncRepo::clear_tombstone(
            tx.conn(),
            ActivityEntityType::Item,
            &item_natural_key(None, prepared.canonical_url.as_str()),
        )
        .await?;

        let existing_dedup =
            Self::resolve_promote_target_entry_id_in_tx(tx.conn(), &prepared).await?;

        let (entry_id, created_new, has_html_after) = if let Some(existing_id) = existing_dedup {
            let has_html =
                Self::enrich_existing_promoted_entry_in_tx(&mut tx, &existing_id, &prepared, now)
                    .await?;
            (existing_id, false, has_html)
        } else {
            Self::insert_new_promoted_entry_in_tx(&mut tx, &prepared, now).await?;
            (prepared.det_item_id.clone(), true, prepared.effective_html.is_some())
        };

        Self::attach_promoted_entry_identifiers_in_tx(tx.conn(), &entry_id, &prepared).await?;
        Self::apply_promote_action_in_tx(&mut tx, &entry_id, action, now).await?;

        let mut qb = item_select_query_builder(ItemContentProjection::Full);
        qb.push(" WHERE i.id = ").push_bind(&entry_id);
        let projected_item: Item = qb.build_query_as().fetch_one(tx.conn()).await?;
        tx.commit().await?;

        let needs_html_enrichment = !has_html_after
            && !prepared.is_self_post
            && prepared.content_type == ContentType::Article;

        Ok(BoardPromoteOutcome {
            entry_id,
            created_new,
            content_type: prepared.content_type,
            needs_html_enrichment,
            item: projected_item,
        })
    }

    async fn resolve_promote_target_entry_id_in_tx(
        conn: &mut SqliteConnection,
        prepared: &PreparedPromoteItem<'_>,
    ) -> std::result::Result<Option<String>, sqlx::Error> {
        let mut promote_candidates: Vec<String> = Vec::with_capacity(2);
        if let Some(dedup_id) = resolve_dedup_entry_id(
            &mut *conn,
            &prepared.det_item_id,
            &prepared.canon_url,
            prepared.arxiv_id.as_deref(),
        )
        .await?
        {
            promote_candidates.push(dedup_id);
        }
        if let Some(ref hn_id) = prepared.hn_id
            && let Some(canon) = Self::find_hn_canonical_entry_id_in_tx(&mut *conn, hn_id).await?
            && !promote_candidates.iter().any(|existing| existing == &canon)
        {
            promote_candidates.push(canon);
        }
        entries_core::pick_best_dedup_entry_id_in_tx(&mut *conn, &promote_candidates).await
    }

    async fn attach_promoted_entry_identifiers_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        prepared: &PreparedPromoteItem<'_>,
    ) -> std::result::Result<(), sqlx::Error> {
        entries_core::upsert_url_and_arxiv_identifiers_in_tx(
            &mut *conn,
            entry_id,
            &prepared.canon_url,
            prepared.arxiv_id.as_deref(),
        )
        .await?;
        if let Some(ref hn_id) = prepared.hn_id {
            entries_core::upsert_entry_identifier_in_tx(&mut *conn, entry_id, "hacker_news", hn_id)
                .await?;
        }
        Ok(())
    }

    async fn insert_new_promoted_entry_in_tx(
        tx: &mut WriteTx<'_>,
        prepared: &PreparedPromoteItem<'_>,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let meta_json = merge_discussions_into_metadata_json("{}", &prepared.discussion_links);
        entries_core::insert_entry_row_in_tx(
            tx,
            &EntryInsertParams {
                creators_json: &prepared.creators_json,
                url: Some(prepared.canonical_url.as_str()),
                published_at: prepared.effective_published_at,
                release_year: prepared.effective_release_year,
                summary: prepared.effective_summary,
                thumbnail_url: prepared.effective_thumb,
                metadata_json: &meta_json,
                ..EntryInsertParams::minimal(
                    &prepared.det_item_id,
                    prepared.entry_kind,
                    prepared.effective_title,
                    now,
                    now,
                )
            },
        )
        .await?;
        entries_core::insert_entry_content_in_tx(
            tx.conn(),
            &prepared.det_item_id,
            prepared.effective_html,
            prepared.content_type,
        )
        .await?;
        entries_core::ensure_entry_state_in_tx(tx, &prepared.det_item_id, InboxState::None, now)
            .await
    }

    async fn enrich_existing_promoted_entry_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        prepared: &PreparedPromoteItem<'_>,
        now: DateTime<Utc>,
    ) -> std::result::Result<bool, sqlx::Error> {
        let cur: ExistingPromoteEntry = sqlx::query_as(
            "SELECT e.creators_json,
                    e.metadata_json,
                    (SELECT ec.content_html FROM entry_content ec WHERE ec.entry_id = e.id) AS existing_html
             FROM entries e
             WHERE e.id = ?",
        )
        .bind(existing_id)
        .fetch_one(tx.conn())
        .await?;

        Self::merge_promoted_entry_discussions_and_creators_in_tx(
            tx,
            existing_id,
            &cur,
            prepared,
            now,
        )
        .await?;

        let backfill = entries_core::EntryMetadataBackfill {
            title: prepared.extracted_title,
            heal_unnormalized_title: false,
            creators_json: serialize_creators_json(&prepared.creators),
            published_at: prepared.effective_published_at,
            release_year: prepared.effective_release_year,
            summary: prepared.effective_summary,
            thumbnail_url: prepared.effective_thumb,
            promote_article_to_kind: None,
            respect_user_edits: true,
        };
        let _ =
            entries_core::backfill_entry_metadata_in_tx(tx, existing_id, &backfill, now).await?;

        Self::upsert_promoted_entry_content_in_tx(
            tx.conn(),
            existing_id,
            prepared.effective_html,
            prepared.content_type,
        )
        .await?;

        entries_core::ensure_entry_state_in_tx(tx, existing_id, InboxState::None, now).await?;
        let existing_has_html = cur.existing_html.as_deref().is_some_and(|h| !h.trim().is_empty());
        Ok(existing_has_html || prepared.effective_html.is_some())
    }

    async fn merge_promoted_entry_discussions_and_creators_in_tx(
        tx: &mut WriteTx<'_>,
        existing_id: &str,
        cur: &ExistingPromoteEntry,
        prepared: &PreparedPromoteItem<'_>,
        now: DateTime<Utc>,
    ) -> std::result::Result<(), sqlx::Error> {
        let merged_meta =
            merge_discussions_into_metadata_json(&cur.metadata_json, &prepared.discussion_links);
        let scrub_submitter = prepared.board_submitter.is_some_and(|sub| {
            !roche_core::crdt::is_entry_user_edited(&cur.metadata_json)
                && creators_json_matches_submitter(&cur.creators_json, sub)
        });
        let replacement_creators = scrub_submitter.then_some(prepared.creators_json.as_str());
        if merged_meta != cur.metadata_json || replacement_creators.is_some() {
            let entry_hlc = tx.next_hlc().await?;
            let next_creators = replacement_creators.unwrap_or(&cur.creators_json);
            sqlx::query(
                "UPDATE entries
                 SET creators_json = ?,
                     metadata_json = ?,
                     updated_at = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(next_creators)
            .bind(&merged_meta)
            .bind(now)
            .bind(&entry_hlc)
            .bind(existing_id)
            .execute(tx.conn())
            .await?;
        }
        Ok(())
    }

    async fn upsert_promoted_entry_content_in_tx(
        conn: &mut SqliteConnection,
        existing_id: &str,
        content_html: Option<&str>,
        content_type: ContentType,
    ) -> std::result::Result<(), sqlx::Error> {
        if let Some(html) = content_html {
            sqlx::query(
                "INSERT INTO entry_content (entry_id, content_html, content_type)
                 VALUES (?, ?, ?)
                 ON CONFLICT(entry_id) DO UPDATE SET
                     content_html = COALESCE(NULLIF(TRIM(entry_content.content_html), ''), excluded.content_html)",
            )
            .bind(existing_id)
            .bind(html)
            .bind(content_type)
            .execute(&mut *conn)
            .await?;
        } else {
            sqlx::query(
                "INSERT OR IGNORE INTO entry_content (entry_id, content_html, content_type)
                 VALUES (?, NULL, ?)",
            )
            .bind(existing_id)
            .bind(content_type)
            .execute(&mut *conn)
            .await?;
        }
        Ok(())
    }

    async fn apply_promote_action_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        action: &BoardPromoteAction,
        now: DateTime<Utc>,
    ) -> Result<()> {
        match action {
            BoardPromoteAction::Queue => {
                let entry_kind: EntryKind =
                    sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
                        .bind(entry_id)
                        .fetch_optional(tx.conn())
                        .await?
                        .unwrap_or(EntryKind::Article);
                let want_col_id =
                    entries_core::resolve_default_want_collection_id_in_tx(tx, entry_kind, now)
                        .await?;
                set_collection_flag_membership_in_tx(tx, &want_col_id, entry_id, true, now).await?;
            }
            BoardPromoteAction::Star => {
                set_favorite_membership_in_tx(tx, entry_id, true, now).await?;
            }
            BoardPromoteAction::Finish { notes } => {
                Self::apply_promote_finish_in_tx(tx, entry_id, notes.as_deref(), now).await?;
            }
            BoardPromoteAction::Tag { tag_id, tag_name } => {
                Self::apply_promote_tag_in_tx(
                    tx,
                    entry_id,
                    tag_id.as_deref(),
                    tag_name.as_deref(),
                    now,
                )
                .await?;
            }
            BoardPromoteAction::List { list_slug_or_id } => {
                CatalogRepo::add_entry_to_manual_collection_in_tx(
                    tx,
                    list_slug_or_id,
                    entry_id,
                    None,
                    now,
                )
                .await?;
            }
        }
        Ok(())
    }

    async fn apply_promote_finish_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        notes: Option<&str>,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let cur_inbox: Option<InboxState> =
            sqlx::query_scalar("SELECT inbox_state FROM entry_state WHERE entry_id = ?")
                .bind(entry_id)
                .fetch_optional(tx.conn())
                .await?;
        let next_inbox = match cur_inbox.unwrap_or(InboxState::None) {
            InboxState::Unread => InboxState::Dismissed,
            other => other,
        };
        entries_core::upsert_entry_state_in_tx(
            tx,
            &EntryStateUpsert {
                entry_id,
                inbox_state: next_inbox,
                read_at: Some(now),
                progress: 1.0,
                interaction_updated_at: Some(now),
                updated_at: now,
            },
        )
        .await?;

        crate::db::catalog::remove_from_want_queues_in_tx(tx, entry_id, now).await?;

        let has_notes = notes.is_some_and(|n| !n.trim().is_empty());
        let already_consumed = if has_notes {
            false
        } else {
            sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM consumption_log WHERE entry_id = ? AND status = 'consumed' LIMIT 1",
            )
            .bind(entry_id)
            .fetch_optional(tx.conn())
            .await?
            .is_some()
        };

        if !already_consumed {
            let _ = CatalogRepo::log_consumption_in_tx(
                tx,
                entry_id,
                ConsumptionStatus::Consumed,
                notes,
                now,
                now,
            )
            .await?;
        }
        Ok(())
    }

    async fn apply_promote_tag_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        tag_id: Option<&str>,
        tag_name: Option<&str>,
        now: DateTime<Utc>,
    ) -> Result<()> {
        if let Some(tid) = tag_id.map(str::trim).filter(|s| !s.is_empty()) {
            let exists: Option<i64> = sqlx::query_scalar(
                "SELECT 1 FROM collection_specs WHERE collection_id = ? AND collection_role = 'tag' LIMIT 1",
            )
            .bind(tid)
            .fetch_optional(tx.conn())
            .await?;
            if exists.is_none() {
                return Err(DbError::NotFound(format!("Tag '{tid}'")));
            }
            TagRepo::attach_in_tx(tx, entry_id, tid, now).await?;
            Ok(())
        } else if let Some(name) = tag_name.map(str::trim).filter(|s| !s.is_empty()) {
            let _ = TagRepo::get_or_create_and_attach_in_tx(tx, entry_id, name, now).await?;
            Ok(())
        } else {
            Err(DbError::InvalidInput(
                "Either tag_id or tag_name must be provided when promoting with action 'tag'"
                    .to_owned(),
            ))
        }
    }
}
