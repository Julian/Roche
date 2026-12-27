use std::collections::HashSet;

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    hrw::{MAX_CONSECUTIVE_FAILURES, SERVER_PEER_ID},
    identity::canonicalize_url_match_key,
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    BoardRepo,
    models::{BoardItemState, BoardPollBatch},
};
use crate::{
    db::{
        DbResult as Result,
        query_util::{exec_chunked_by_ids, push_bound_id_list},
    },
    util::clock::now_utc,
};

pub struct BoardItemInsertRow<'a> {
    pub board_id: &'a str,
    pub external_id: &'a str,
    pub rank: i64,
    pub title: &'a str,
    pub url: &'a str,
    pub discussion_url: Option<&'a str>,
    pub author: Option<&'a str>,
    pub domain: Option<&'a str>,
    pub published_at: Option<UtcDateTime>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<&'a str>,
    pub self_text_html: Option<&'a str>,
    pub metadata_json: &'a str,
    pub fetched_at: UtcDateTime,
}

impl BoardRepo<'_> {
    pub async fn record_poll_batch(&self, board_id: &str, batch: &BoardPollBatch) -> Result<usize> {
        self.record_poll_batch_by_peer(board_id, batch, SERVER_PEER_ID).await
    }

    pub async fn record_poll_batch_by_peer(
        &self,
        board_id: &str,
        batch: &BoardPollBatch,
        polled_by: &str,
    ) -> Result<usize> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM boards WHERE id = ? LIMIT 1")
            .bind(board_id)
            .fetch_optional(tx.conn())
            .await?;
        if exists.is_none() {
            return Ok(0);
        }

        sqlx::query("DELETE FROM board_items WHERE board_id = ?")
            .bind(board_id)
            .execute(tx.conn())
            .await?;

        let mut inserted_ids: Vec<String> = Vec::with_capacity(batch.items.len());
        let mut seen_ids: HashSet<&str> = HashSet::with_capacity(batch.items.len());
        let mut rank_counter: i64 = 0;

        for item in &batch.items {
            let ext_id = item.external_id.trim();
            if ext_id.is_empty() || !seen_ids.insert(ext_id) {
                continue;
            }
            rank_counter = rank_counter.saturating_add(1);
            let rank = if item.rank >= 1 { item.rank } else { rank_counter };
            let meta = if item.metadata_json.trim().is_empty() {
                "{}"
            } else {
                item.metadata_json.as_str()
            };
            Self::insert_board_item_in_tx(
                tx.conn(),
                &BoardItemInsertRow {
                    board_id,
                    external_id: ext_id,
                    rank,
                    title: &item.title,
                    url: &item.url,
                    discussion_url: item.discussion_url.as_deref(),
                    author: item.author.as_deref(),
                    domain: item.domain.as_deref(),
                    published_at: item.published_at,
                    score: item.score,
                    comment_count: item.comment_count,
                    summary: item.summary.as_deref(),
                    self_text_html: item.self_text_html.as_deref(),
                    metadata_json: meta,
                    fetched_at: now,
                },
            )
            .await?;
            inserted_ids.push(ext_id.to_owned());
        }

        Self::touch_snapshot_seen_states_in_tx(tx.conn(), board_id, &inserted_ids, now).await?;

        let snapshot_hlc = tx.next_hlc().await?;
        let clean_poller = polled_by.trim();
        let peer_str = if clean_poller.is_empty() { SERVER_PEER_ID } else { clean_poller };
        sqlx::query(
            "UPDATE boards
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = NULL,
                 last_error_by = NULL,
                 consecutive_failures = 0,
                 snapshot_fetched_at = ?,
                 snapshot_hlc = ?,
                 updated_at = ?
             WHERE id = ?",
        )
        .bind(now)
        .bind(peer_str)
        .bind(now)
        .bind(&snapshot_hlc)
        .bind(now)
        .bind(board_id)
        .execute(tx.conn())
        .await?;

        tx.commit().await?;
        Ok(inserted_ids.len())
    }

    pub(crate) async fn insert_board_item_in_tx(
        conn: &mut SqliteConnection,
        row: &BoardItemInsertRow<'_>,
    ) -> std::result::Result<(), sqlx::Error> {
        let url_match_key = canonicalize_url_match_key(row.url);
        sqlx::query(
            "INSERT INTO board_items
             (board_id, external_id, rank, title, url, url_match_key, discussion_url, author,
              domain, published_at, score, comment_count, summary, self_text_html, metadata_json,
              fetched_at)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(row.board_id)
        .bind(row.external_id)
        .bind(row.rank)
        .bind(row.title)
        .bind(row.url)
        .bind(url_match_key.as_deref())
        .bind(row.discussion_url)
        .bind(row.author)
        .bind(row.domain)
        .bind(row.published_at)
        .bind(row.score)
        .bind(row.comment_count)
        .bind(row.summary)
        .bind(row.self_text_html)
        .bind(row.metadata_json)
        .bind(row.fetched_at)
        .execute(&mut *conn)
        .await?;
        Ok(())
    }

    pub(crate) async fn touch_snapshot_seen_states_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_ids: &[String],
        snapshot_ts: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let board_id_owned = board_id.to_owned();
        let _ = exec_chunked_by_ids(conn, external_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "UPDATE board_item_states
                 SET last_seen_in_snapshot_at = ",
            );
            qb.push_bind(snapshot_ts)
                .push(" WHERE board_id = ")
                .push_bind(board_id_owned.clone())
                .push(" AND external_id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(
                ") AND strftime('%Y-%m-%dT%H:%M:%fZ', last_seen_in_snapshot_at) \
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ",
            )
            .push_bind(snapshot_ts)
            .push(")");
            qb
        })
        .await?;
        Ok(())
    }

    pub async fn mark_error(&self, board_id: &str, error_msg: &str) -> Result<()> {
        self.mark_error_by_peer(board_id, error_msg, SERVER_PEER_ID).await
    }

    pub async fn mark_error_by_peer(
        &self,
        board_id: &str,
        error_msg: &str,
        peer_id: &str,
    ) -> Result<()> {
        let now = now_utc();
        let clean_peer = peer_id.trim();
        let peer_str = if clean_peer.is_empty() { SERVER_PEER_ID } else { clean_peer };
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        sqlx::query(
            "UPDATE boards
             SET last_polled_at = ?,
                 last_polled_by = ?,
                 last_error = ?,
                 last_error_by = ?,
                 consecutive_failures = MIN(consecutive_failures + 1, ?),
                 updated_at = ?
             WHERE id = ?",
        )
        .bind(now)
        .bind(peer_str)
        .bind(error_msg)
        .bind(peer_str)
        .bind(MAX_CONSECUTIVE_FAILURES)
        .bind(now)
        .bind(board_id)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(())
    }

    pub(super) async fn resolve_snapshot_ts_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_id: &str,
        fallback: UtcDateTime,
    ) -> std::result::Result<UtcDateTime, sqlx::Error> {
        let item_ts: Option<UtcDateTime> = sqlx::query_scalar(
            "SELECT fetched_at FROM board_items WHERE board_id = ? AND external_id = ? LIMIT 1",
        )
        .bind(board_id)
        .bind(external_id)
        .fetch_optional(&mut *conn)
        .await?;
        if let Some(ts) = item_ts {
            return Ok(ts);
        }
        let board_ts: Option<Option<UtcDateTime>> =
            sqlx::query_scalar("SELECT snapshot_fetched_at FROM boards WHERE id = ? LIMIT 1")
                .bind(board_id)
                .fetch_optional(&mut *conn)
                .await?;
        Ok(board_ts.flatten().unwrap_or(fallback))
    }

    pub(super) async fn load_single_state_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_id: &str,
    ) -> std::result::Result<BoardItemState, sqlx::Error> {
        sqlx::query_as(
            "SELECT board_id, external_id, seen_at, dismissed_at,
                    last_seen_in_snapshot_at, updated_at, hlc
             FROM board_item_states
             WHERE board_id = ? AND external_id = ?",
        )
        .bind(board_id)
        .bind(external_id)
        .fetch_one(&mut *conn)
        .await
    }

    /// Deletes expired `board_item_states` rows that have fallen out of `board_items` and have not
    /// been seen in a snapshot or updated within `grace_hours` (default 48h). No tombstones are
    /// recorded.
    pub async fn prune_expired_item_states(&self, grace_hours: i64) -> Result<u64> {
        let cutoff = now_utc()
            .saturating_sub(SignedDuration::from_secs(grace_hours.max(1).saturating_mul(3_600)));
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let res = sqlx::query(
            "DELETE FROM board_item_states
             WHERE NOT EXISTS (
                 SELECT 1 FROM board_items bi
                 WHERE bi.board_id = board_item_states.board_id
                   AND bi.external_id = board_item_states.external_id
             )
             AND strftime('%Y-%m-%dT%H:%M:%fZ', last_seen_in_snapshot_at)
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ?)
             AND strftime('%Y-%m-%dT%H:%M:%fZ', updated_at)
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ?)",
        )
        .bind(cutoff)
        .bind(cutoff)
        .execute(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(res.rows_affected())
    }
}
