use std::collections::{HashMap, HashSet};

use roche_core::{
    boards::{BoardOrderMode, BoardType, extract_hn_item_id},
    identity::{STARRED_COLLECTION_ID, canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{extract_arxiv_id, strip_arxiv_version},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    BoardRepo,
    models::{
        Board, BoardItem, BoardItemState, BoardItemView, BoardItemsSlice, EntryBoardMatchKeys,
        EntryStatusFlags, ItemLookupKeys, LiveBoardDiscussion, RawLiveDiscussionRow,
        aggregate_live_discussions,
    },
};
use crate::db::{
    CatalogRepo, DbResult as Result, InboxState,
    entries_core::{self, IS_IN_ANY_WANT_QUEUE_SQL_E},
    query_util::{fetch_chunked_with_builder, push_bound_id_list},
};

/// Correlated SQL predicate matching `board_items bi` whose URL maps to a subscribed feed entry
/// that is explicitly **Dismissed** (`inbox_state = 'dismissed'` and NOT `'consumed'`), while
/// ensuring any already-finished entry (feed or standalone) or still-unread subscribed feed entry
/// sharing the same `url_match_key` never hides the board story.
macro_rules! board_item_feed_dismissed_sql {
    () => {
        "(bi.url_match_key IS NOT NULL
          AND EXISTS (
              SELECT 1
              FROM entries e_fd
              JOIN entry_state es_fd ON es_fd.entry_id = e_fd.id
              WHERE e_fd.url_match_key = bi.url_match_key
                AND e_fd.merged_into_id IS NULL
                AND e_fd.kind NOT IN ('publication', 'podcast', 'channel', 'collection', 'artist')
                AND es_fd.inbox_state = 'dismissed'
                AND NOT EXISTS (
                    SELECT 1 FROM consumption_log cl_fd
                    WHERE cl_fd.entry_id = e_fd.id AND cl_fd.status = 'consumed'
                )
                AND EXISTS (
                    SELECT 1 FROM collection_entries ce_fd
                    JOIN feed_sources fs_fd ON fs_fd.collection_id = ce_fd.collection_id
                    WHERE ce_fd.entry_id = e_fd.id
                )
          )
          AND NOT EXISTS (
              SELECT 1
              FROM entries e_fa
              LEFT JOIN entry_state es_fa ON es_fa.entry_id = e_fa.id
              WHERE e_fa.url_match_key = bi.url_match_key
                AND e_fa.merged_into_id IS NULL
                AND e_fa.kind NOT IN ('publication', 'podcast', 'channel', 'collection', 'artist')
                AND (
                    EXISTS (
                        SELECT 1 FROM consumption_log cl_fa
                        WHERE cl_fa.entry_id = e_fa.id AND cl_fa.status = 'consumed'
                    )
                    OR (
                        es_fa.inbox_state = 'unread'
                        AND EXISTS (
                            SELECT 1 FROM collection_entries ce_fa
                            JOIN feed_sources fs_fa ON fs_fa.collection_id = ce_fa.collection_id
                            WHERE ce_fa.entry_id = e_fa.id
                        )
                    )
                )
          ))"
    };
}

const BOARD_ITEM_FEED_DISMISSED_SQL: &str = board_item_feed_dismissed_sql!();

const COUNT_DISMISSED_BOARD_ITEMS_SQL: &str = concat!(
    "SELECT COUNT(*)
     FROM board_items bi
     LEFT JOIN board_item_states bis
       ON bis.board_id = bi.board_id AND bis.external_id = bi.external_id
     WHERE bi.board_id = ? AND (bis.dismissed_at IS NOT NULL OR ",
    board_item_feed_dismissed_sql!(),
    ")"
);

const COUNT_VISIBLE_BOARD_ITEMS_SQL: &str = concat!(
    "SELECT COUNT(*)
     FROM board_items bi
     LEFT JOIN board_item_states bis
       ON bis.board_id = bi.board_id AND bis.external_id = bi.external_id
     WHERE bi.board_id = ? AND bis.dismissed_at IS NULL AND NOT ",
    board_item_feed_dismissed_sql!()
);

macro_rules! board_select_columns_sql {
    () => {
        "SELECT b.id,
       b.adapter_type,
       b.source_key,
       b.source_url,
       b.source_config_json,
       b.title,
       b.order_mode,
       b.poll_interval,
       b.is_active,
       b.last_polled_at,
       b.last_polled_by,
       b.last_error,
       b.last_error_by,
       b.consecutive_failures,
       b.snapshot_fetched_at,
       b.snapshot_hlc,
       b.created_at,
       b.updated_at,"
    };
}

macro_rules! board_select_with_counts_sql {
    ($suffix:literal) => {
        concat!(
            board_select_columns_sql!(),
            "
       (SELECT COUNT(*) FROM board_items bi WHERE bi.board_id = b.id) AS item_count,
       (SELECT COUNT(*)
        FROM board_items bi
        LEFT JOIN board_item_states bis
          ON bis.board_id = bi.board_id AND bis.external_id = bi.external_id
        WHERE bi.board_id = b.id AND bis.dismissed_at IS NULL AND NOT ",
            board_item_feed_dismissed_sql!(),
            ") AS visible_count
FROM boards b ",
            $suffix
        )
    };
}

const BOARD_SELECT_BY_ID_SQL: &str = board_select_with_counts_sql!("WHERE b.id = ?");
const BOARD_SELECT_ALL_SQL: &str =
    board_select_with_counts_sql!("ORDER BY b.is_active DESC, b.created_at ASC, b.id ASC");
const BOARD_SELECT_ACTIVE_POLL_SQL: &str = concat!(
    board_select_columns_sql!(),
    "
       0 AS item_count,
       0 AS visible_count
FROM boards b
WHERE b.is_active = 1"
);

impl BoardRepo<'_> {
    pub async fn get(&self, id: &str) -> Result<Option<Board>> {
        let mut conn = self.pool.acquire().await?;
        Self::get_in_conn(&mut conn, id).await
    }

    pub(super) async fn get_in_conn(
        conn: &mut SqliteConnection,
        id: &str,
    ) -> Result<Option<Board>> {
        let row = sqlx::query_as::<_, Board>(BOARD_SELECT_BY_ID_SQL)
            .bind(id)
            .fetch_optional(&mut *conn)
            .await?;
        Ok(row.map(Board::normalize))
    }

    pub async fn list(&self) -> Result<Vec<Board>> {
        let rows = sqlx::query_as::<_, Board>(BOARD_SELECT_ALL_SQL).fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(Board::normalize).collect())
    }

    pub async fn get_active_for_cooperative_polling(&self) -> Result<Vec<Board>> {
        let rows =
            sqlx::query_as::<_, Board>(BOARD_SELECT_ACTIVE_POLL_SQL).fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(Board::normalize).collect())
    }

    pub async fn get_item(&self, board_id: &str, external_id: &str) -> Result<Option<BoardItem>> {
        let row: Option<BoardItem> = sqlx::query_as(
            "SELECT board_id, external_id, rank, title, url, discussion_url, author, domain,
                    published_at, score, comment_count, summary, self_text_html, metadata_json,
                    fetched_at
             FROM board_items
             WHERE board_id = ? AND external_id = ?
             LIMIT 1",
        )
        .bind(board_id)
        .bind(external_id)
        .fetch_optional(self.pool)
        .await?;
        Ok(row)
    }

    #[cfg(test)]
    pub async fn list_items_view(
        &self,
        board_id: &str,
        order_mode: BoardOrderMode,
        include_dismissed: bool,
        offset: usize,
        limit: usize,
    ) -> Result<BoardItemsSlice> {
        self.list_items_view_filtered(board_id, order_mode, include_dismissed, false, offset, limit)
            .await
    }

    pub async fn list_items_view_filtered(
        &self,
        board_id: &str,
        order_mode: BoardOrderMode,
        include_dismissed: bool,
        dismissed_only: bool,
        offset: usize,
        limit: usize,
    ) -> Result<BoardItemsSlice> {
        let mut tx = crate::db::begin_read(self.pool).await?;

        let count_sql = if dismissed_only {
            COUNT_DISMISSED_BOARD_ITEMS_SQL
        } else if include_dismissed {
            "SELECT COUNT(*) FROM board_items bi WHERE bi.board_id = ?"
        } else {
            COUNT_VISIBLE_BOARD_ITEMS_SQL
        };
        let total_i64: i64 =
            sqlx::query_scalar(count_sql).bind(board_id).fetch_one(tx.conn()).await?;
        let total_buffered = usize::try_from(total_i64).unwrap_or(0);

        let (views, has_more_buffered) = Self::fetch_items_view_in_conn(
            tx.conn(),
            board_id,
            order_mode,
            include_dismissed,
            dismissed_only,
            offset,
            limit,
        )
        .await?;
        tx.commit().await?;
        Ok(BoardItemsSlice { items: views, total_buffered, has_more_buffered })
    }

    pub(super) async fn fetch_items_view_in_conn(
        conn: &mut SqliteConnection,
        board_id: &str,
        order_mode: BoardOrderMode,
        include_dismissed: bool,
        dismissed_only: bool,
        offset: usize,
        limit: usize,
    ) -> Result<(Vec<BoardItemView>, bool)> {
        let safe_limit = limit.max(1);
        let order_clause = match order_mode {
            BoardOrderMode::Ranked => "ORDER BY bi.rank ASC, bi.external_id ASC",
            BoardOrderMode::Chronological => {
                "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', COALESCE(bi.published_at, bi.fetched_at)) DESC, bi.rank ASC"
            }
        };
        let fetch_limit = i64::try_from(safe_limit.saturating_add(1)).unwrap_or(i64::MAX);
        let fetch_offset = i64::try_from(offset).unwrap_or(i64::MAX);
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT bi.board_id, bi.external_id, bi.rank, bi.title, bi.url, bi.discussion_url,
                    bi.author, bi.domain, bi.published_at, bi.score, bi.comment_count,
                    bi.summary, bi.self_text_html, bi.metadata_json, bi.fetched_at
             FROM board_items bi
             LEFT JOIN board_item_states bis
               ON bis.board_id = bi.board_id AND bis.external_id = bi.external_id
             WHERE bi.board_id = ",
        );
        qb.push_bind(board_id);
        if dismissed_only {
            qb.push(" AND (bis.dismissed_at IS NOT NULL OR ")
                .push(BOARD_ITEM_FEED_DISMISSED_SQL)
                .push(")");
        } else if !include_dismissed {
            qb.push(" AND bis.dismissed_at IS NULL AND NOT ").push(BOARD_ITEM_FEED_DISMISSED_SQL);
        }
        qb.push(" ")
            .push(order_clause)
            .push(" LIMIT ")
            .push_bind(fetch_limit)
            .push(" OFFSET ")
            .push_bind(fetch_offset);
        let mut raw_items: Vec<BoardItem> = qb.build_query_as().fetch_all(&mut *conn).await?;

        let has_more_buffered = raw_items.len() > safe_limit;
        raw_items.truncate(safe_limit);

        let views = Self::hydrate_item_views_in_conn(conn, board_id, raw_items).await?;
        Ok((views, has_more_buffered))
    }

    /// Hydrates a list of [`BoardItem`]s (either from `board_items` or live-fetched pages) with
    /// `board_item_states` and permanent library dedup badges (`linked_entry_id`,
    /// `in_want_to_read`, `is_favorite`, `is_finished`).
    ///
    /// Leaves `title_html` empty; presentation HTML rendering is performed at the API layer.
    pub async fn hydrate_item_views(
        &self,
        board_id: &str,
        items: Vec<BoardItem>,
    ) -> Result<Vec<BoardItemView>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let views = Self::hydrate_item_views_in_conn(tx.conn(), board_id, items).await?;
        tx.commit().await?;
        Ok(views)
    }

    #[allow(clippy::too_many_lines)]
    async fn hydrate_item_views_in_conn(
        conn: &mut SqliteConnection,
        board_id: &str,
        items: Vec<BoardItem>,
    ) -> Result<Vec<BoardItemView>> {
        if items.is_empty() {
            return Ok(Vec::new());
        }

        let ext_ids: Vec<String> = items.iter().map(|i| i.external_id.clone()).collect();
        let states_map = Self::load_item_states_map_in_conn(conn, board_id, &ext_ids).await?;
        let board_adapter: Option<BoardType> =
            sqlx::query_scalar("SELECT adapter_type FROM boards WHERE id = ? LIMIT 1")
                .bind(board_id)
                .fetch_optional(&mut *conn)
                .await?;

        let mut match_keys: Vec<String> = Vec::with_capacity(items.len());
        let mut url_keys: Vec<String> = Vec::with_capacity(items.len());
        let mut arxiv_keys: Vec<String> = Vec::new();
        let mut item_lookup_keys: Vec<ItemLookupKeys> = Vec::with_capacity(items.len());

        for item in &items {
            let match_key = canonicalize_url_match_key(&item.url);
            if let Some(ref mk) = match_key {
                match_keys.push(mk.clone());
            }
            let canon_url = canonicalize_sync_url(&item.url);
            if !canon_url.is_empty() {
                url_keys.push(canon_url.clone());
            }
            let arxiv_exact = extract_arxiv_id(&item.url);
            let arxiv_base = arxiv_exact
                .as_deref()
                .map(strip_arxiv_version)
                .filter(|b| arxiv_exact.as_deref() != Some(*b))
                .map(str::to_owned);
            if let Some(ref aid) = arxiv_exact {
                arxiv_keys.push(aid.clone());
            }
            if let Some(ref base) = arxiv_base {
                arxiv_keys.push(base.clone());
            }
            item_lookup_keys.push(ItemLookupKeys { match_key, canon_url, arxiv_exact, arxiv_base });
        }

        let match_key_to_entry =
            Self::lookup_best_entry_ids_by_url_match_key_in_conn(conn, &match_keys).await?;
        let url_to_entry = Self::lookup_entry_ids_by_scheme_in_conn(conn, "url", &url_keys).await?;
        let arxiv_to_entry =
            Self::lookup_entry_ids_by_scheme_in_conn(conn, "arxiv", &arxiv_keys).await?;
        let hn_to_entry = if board_adapter == Some(BoardType::HackerNews) {
            let hn_ids: Vec<String> =
                ext_ids.iter().filter_map(|id| extract_hn_item_id(id)).collect();
            Self::lookup_entry_ids_by_scheme_in_conn(conn, "hacker_news", &hn_ids).await?
        } else {
            HashMap::new()
        };

        let mut merged_cache: HashMap<String, Option<String>> = HashMap::new();
        let mut per_item_candidates: Vec<Vec<String>> = Vec::with_capacity(items.len());
        let mut unique_entry_ids: HashSet<String> = HashSet::new();

        for (item, ItemLookupKeys { match_key, canon_url, arxiv_exact, arxiv_base }) in
            items.iter().zip(&item_lookup_keys)
        {
            let mut raw_candidates: Vec<&str> = Vec::with_capacity(5);
            if let Some(id) = match_key.as_deref().and_then(|mk| match_key_to_entry.get(mk)) {
                raw_candidates.push(id.as_str());
            }
            if let Some(id) = arxiv_exact.as_deref().and_then(|aid| arxiv_to_entry.get(aid)) {
                raw_candidates.push(id.as_str());
            }
            if let Some(id) = arxiv_base.as_deref().and_then(|aid| arxiv_to_entry.get(aid)) {
                raw_candidates.push(id.as_str());
            }
            if let Some(id) = url_to_entry.get(canon_url) {
                raw_candidates.push(id.as_str());
            }
            if let Some(hn_id) = extract_hn_item_id(&item.external_id)
                && let Some(id) = hn_to_entry.get(&hn_id)
            {
                raw_candidates.push(id.as_str());
            }

            let mut resolved_candidates: Vec<String> = Vec::new();
            for raw_id in raw_candidates {
                let canon_opt = if let Some(cached) = merged_cache.get(raw_id) {
                    cached.clone()
                } else {
                    let followed = CatalogRepo::follow_merged_id_in_tx(&mut *conn, raw_id).await?;
                    merged_cache.insert(raw_id.to_owned(), followed.clone());
                    followed
                };
                if let Some(cid) = canon_opt
                    && !resolved_candidates.iter().any(|existing| existing == &cid)
                {
                    unique_entry_ids.insert(cid.clone());
                    resolved_candidates.push(cid);
                }
            }
            per_item_candidates.push(resolved_candidates);
        }

        let entry_id_list: Vec<String> = unique_entry_ids.into_iter().collect();
        let flags_map = Self::load_entry_status_flags_in_conn(conn, &entry_id_list).await?;

        let mut out = Vec::with_capacity(items.len());
        for (item, candidates) in items.into_iter().zip(per_item_candidates) {
            let state = states_map.get(&item.external_id);
            let seen_at = state.and_then(|s| s.seen_at);
            let dismissed_at = state.and_then(|s| s.dismissed_at);

            let best_flags =
                candidates.iter().filter_map(|cid| flags_map.get(cid.as_str())).min_by(|a, b| {
                    let rank = |f: &EntryStatusFlags| match (
                        f.feed_id.is_some(),
                        f.is_finished,
                        f.inbox_state == Some(InboxState::Unread),
                    ) {
                        (true, true, _) => 0u8,
                        (false, true, _) => 1u8,
                        (true, false, true) => 2u8,
                        (true, false, false) => 3u8,
                        (false, false, _) => 4u8,
                    };
                    rank(a)
                        .cmp(&rank(b))
                        .then_with(|| a.created_at.cmp(&b.created_at))
                        .then_with(|| a.id.cmp(&b.id))
                });

            let linked_entry_id = best_flags.map(|f| f.id.clone());
            let in_want_to_read = best_flags.is_some_and(|f| f.in_want_to_read);
            let is_favorite = best_flags.is_some_and(|f| f.is_favorite);
            let is_finished = best_flags.is_some_and(|f| f.is_finished);
            let linked_feed_id = best_flags.and_then(|f| f.feed_id.clone());
            let linked_feed_title = best_flags.and_then(|f| f.feed_title.clone());
            let linked_feed_url = best_flags.and_then(|f| f.feed_url.clone());
            let linked_feed_site_url = best_flags.and_then(|f| f.feed_site_url.clone());
            let linked_feed_thumbnail_url = best_flags.and_then(|f| f.feed_thumbnail_url.clone());
            let linked_inbox_state = best_flags.and_then(|f| f.inbox_state);
            let linked_read_progress = best_flags.map_or(0.0, |f| f.read_progress);
            let dismissed_in_feed = linked_feed_id.is_some()
                && linked_inbox_state == Some(InboxState::Dismissed)
                && !is_finished;
            let is_dismissed = dismissed_at.is_some() || dismissed_in_feed;

            out.push(BoardItemView {
                board_id: item.board_id,
                external_id: item.external_id,
                rank: item.rank,
                title: item.title,
                title_html: String::new(),
                url: item.url,
                discussion_url: item.discussion_url,
                author: item.author,
                domain: item.domain,
                published_at: item.published_at,
                score: item.score,
                comment_count: item.comment_count,
                summary: item.summary,
                self_text_html: item.self_text_html,
                fetched_at: item.fetched_at,
                is_seen: seen_at.is_some(),
                seen_at,
                is_dismissed,
                dismissed_at,
                linked_entry_id,
                in_want_to_read,
                is_favorite,
                is_finished,
                linked_feed_id,
                linked_feed_title,
                linked_feed_url,
                linked_feed_site_url,
                linked_feed_thumbnail_url,
                linked_inbox_state,
                linked_read_progress,
                dismissed_in_feed,
            });
        }
        Ok(out)
    }

    async fn lookup_best_entry_ids_by_url_match_key_in_conn(
        conn: &mut SqliteConnection,
        match_keys: &[String],
    ) -> Result<HashMap<String, String>> {
        let mut unique: Vec<&str> = Vec::new();
        let mut seen: HashSet<&str> = HashSet::new();
        for key in match_keys {
            if !key.is_empty() && seen.insert(key.as_str()) {
                unique.push(key.as_str());
            }
        }
        let rows: Vec<(String, String)> = fetch_chunked_with_builder(conn, &unique, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT e.url_match_key, e.id
                 FROM entries e
                 LEFT JOIN entry_state es ON es.entry_id = e.id
                 WHERE e.merged_into_id IS NULL
                   AND e.kind NOT IN ",
            );
            qb.push(entries_core::DEDUP_CONTAINER_KINDS_SQL).push(" AND e.url_match_key IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(") ORDER BY ").push(entries_core::DEDUP_CANDIDATE_ORDER_SQL);
            qb
        })
        .await?;
        let mut out = HashMap::with_capacity(rows.len());
        for (match_key, entry_id) in rows {
            out.entry(match_key).or_insert(entry_id);
        }
        Ok(out)
    }

    async fn load_item_states_map_in_conn(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_ids: &[String],
    ) -> Result<HashMap<String, BoardItemState>> {
        let board_id_owned = board_id.to_owned();
        let rows: Vec<BoardItemState> = fetch_chunked_with_builder(conn, external_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT board_id, external_id, seen_at, dismissed_at,
                        last_seen_in_snapshot_at, updated_at, hlc
                 FROM board_item_states
                 WHERE board_id = ",
            );
            qb.push_bind(board_id_owned.clone()).push(" AND external_id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        Ok(rows.into_iter().map(|row| (row.external_id.clone(), row)).collect())
    }

    async fn lookup_entry_ids_by_scheme_in_conn(
        conn: &mut SqliteConnection,
        scheme: &str,
        values: &[String],
    ) -> Result<HashMap<String, String>> {
        let mut unique: Vec<&str> = Vec::new();
        let mut seen: HashSet<&str> = HashSet::new();
        for v in values {
            if !v.is_empty() && seen.insert(v.as_str()) {
                unique.push(v.as_str());
            }
        }
        let scheme_owned = scheme.to_owned();
        let rows: Vec<(String, String)> = fetch_chunked_with_builder(conn, &unique, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT value, entry_id FROM entry_identifiers WHERE scheme = ",
            );
            qb.push_bind(scheme_owned.clone()).push(" AND value IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        Ok(rows.into_iter().collect())
    }

    async fn load_entry_status_flags_in_conn(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> Result<HashMap<String, EntryStatusFlags>> {
        let rows: Vec<EntryStatusFlags> = fetch_chunked_with_builder(conn, entry_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new("SELECT e.id, e.created_at, ");
            qb.push(IS_IN_ANY_WANT_QUEUE_SQL_E)
                .push(
                    " AS in_want_to_read,
                        EXISTS (
                            SELECT 1 FROM collection_entries ce_fav
                            WHERE ce_fav.collection_id = ",
                )
                .push_bind(STARRED_COLLECTION_ID)
                .push(
                    " AND ce_fav.entry_id = e.id
                        ) AS is_favorite, ",
                )
                .push(entries_core::IS_CONSUMED_ENTRY_SQL)
                .push(
                    " AS is_finished,
                        es.inbox_state AS inbox_state,
                        COALESCE(es.progress, 0.0) AS read_progress,
                        fs_primary.collection_id AS feed_id,
                        COALESCE(
                            NULLIF(TRIM(fs_primary.feed_title), ''),
                            NULLIF(TRIM(fe_primary.title), ''),
                            fs_primary.feed_url
                        ) AS feed_title,
                        fs_primary.feed_url AS feed_url,
                        fs_primary.site_url AS feed_site_url,
                        fe_primary.thumbnail_url AS feed_thumbnail_url
                 FROM entries e
                 LEFT JOIN entry_state es ON es.entry_id = e.id
                 LEFT JOIN feed_sources fs_primary ON fs_primary.collection_id = (
                     SELECT ce_f.collection_id
                     FROM collection_entries ce_f
                     JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                     WHERE ce_f.entry_id = e.id
                     ORDER BY ce_f.added_at ASC, ce_f.collection_id ASC
                     LIMIT 1
                 )
                 LEFT JOIN entries fe_primary ON fe_primary.id = fs_primary.collection_id
                 WHERE e.merged_into_id IS NULL
                   AND e.kind NOT IN ",
                )
                .push(entries_core::DEDUP_CONTAINER_KINDS_SQL)
                .push(" AND e.id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        Ok(rows.into_iter().map(|row| (row.id.clone(), row)).collect())
    }

    pub(super) async fn load_entry_board_match_keys_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        fallback_url: Option<&str>,
    ) -> std::result::Result<Option<EntryBoardMatchKeys>, sqlx::Error> {
        let entry_row: Option<(Option<String>, Option<String>)> =
            sqlx::query_as("SELECT url, url_match_key FROM entries WHERE id = ? LIMIT 1")
                .bind(entry_id)
                .fetch_optional(&mut *conn)
                .await?;
        let match_key = entry_row
            .and_then(|(url, stored_mk)| {
                stored_mk.or_else(|| url.as_deref().and_then(canonicalize_url_match_key))
            })
            .or_else(|| fallback_url.and_then(canonicalize_url_match_key));
        let hn_ids: Vec<String> = sqlx::query_scalar(
            "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'hacker_news'",
        )
        .bind(entry_id)
        .fetch_all(&mut *conn)
        .await?;
        if match_key.is_none() && hn_ids.is_empty() {
            return Ok(None);
        }
        Ok(Some(EntryBoardMatchKeys { match_key, hn_ids }))
    }

    /// Finds live board discussion threads (e.g., Hacker News comments) for any entry whose URL
    /// or `hacker_news` identifier is currently present on an active board.
    pub async fn find_live_discussions_for_entry(
        &self,
        entry_id: &str,
        entry_url: Option<&str>,
    ) -> Result<Vec<LiveBoardDiscussion>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let Some(keys) =
            Self::load_entry_board_match_keys_in_tx(tx.conn(), entry_id, entry_url).await?
        else {
            tx.commit().await?;
            return Ok(Vec::new());
        };

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT bi.board_id,
                    b.title AS board_title,
                    b.adapter_type,
                    bi.external_id,
                    bi.discussion_url,
                    bi.comment_count,
                    bi.score,
                    bi.rank
             FROM board_items bi
             JOIN boards b ON b.id = bi.board_id
             WHERE b.is_active = 1 AND ",
        );
        append_board_item_match_predicate(&mut qb, &keys);
        qb.push(" ORDER BY COALESCE(bi.comment_count, -1) DESC, bi.rank ASC, bi.external_id ASC");

        let rows: Vec<RawLiveDiscussionRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        tx.commit().await?;
        Ok(aggregate_live_discussions(rows))
    }
}

pub(super) fn append_board_item_match_predicate(
    qb: &mut QueryBuilder<Sqlite>,
    keys: &EntryBoardMatchKeys,
) {
    qb.push("(");
    let pushed_clause = keys.match_key.as_deref().is_some_and(|mk| {
        qb.push("bi.url_match_key = ").push_bind(mk);
        true
    });
    if !keys.hn_ids.is_empty() {
        if pushed_clause {
            qb.push(" OR ");
        }
        qb.push("(b.adapter_type = 'hacker_news' AND bi.external_id IN (");
        push_bound_id_list(qb, &keys.hn_ids);
        qb.push("))");
    }
    qb.push(")");
}
