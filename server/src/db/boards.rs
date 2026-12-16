use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Datelike, Utc};
use roche_core::{
    boards::{
        BoardOrderMode, BoardSourceSpec, BoardType, DiscussionLink, extract_hn_item_id,
        merge_discussions_into_metadata_json,
    },
    classify::classify_url,
    hrw::{MAX_CONSECUTIVE_FAILURES, SERVER_PEER_ID, normalize_consecutive_failures},
    identity::{
        STARRED_COLLECTION_ID, board_natural_key, canonicalize_sync_url,
        canonicalize_url_match_key, deterministic_board_id, deterministic_item_id,
        item_natural_key,
    },
    media_urls::{canonical_arxiv_abstract_url, extract_arxiv_id, strip_arxiv_version},
};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};
use url::Url;

use super::{
    ActivityEntityType, CatalogRepo, ConsumptionStatus, ContentType, DbError, DbResult as Result,
    EntryKind, InboxState, Item, SyncRepo, TagRepo, WriteLock, WriteTx,
    entries_core::{
        self, EntryInsertParams, EntryStateUpsert, IS_IN_ANY_WANT_QUEUE_SQL_E,
        resolve_dedup_entry_id,
    },
    items::{
        ItemContentProjection, item_select_query_builder, set_collection_flag_membership_in_tx,
        set_favorite_membership_in_tx,
    },
    query_util::{exec_chunked_by_ids, fetch_chunked_with_builder, push_bound_id_list},
    serialize_creators_json,
};
use crate::util::clock::now_utc;

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct Board {
    pub id: String,
    pub adapter_type: BoardType,
    pub source_key: String,
    pub source_url: String,
    pub source_config_json: String,
    pub title: String,
    pub order_mode: BoardOrderMode,
    pub poll_interval: i64,
    pub is_active: bool,
    pub last_polled_at: Option<DateTime<Utc>>,
    #[serde(default)]
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    #[serde(default)]
    pub last_error_by: Option<String>,
    #[serde(default)]
    pub consecutive_failures: i64,
    pub snapshot_fetched_at: Option<DateTime<Utc>>,
    #[serde(default)]
    pub snapshot_hlc: String,
    pub created_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    #[serde(default)]
    pub item_count: i64,
    #[serde(default)]
    pub visible_count: i64,
}

impl Board {
    fn normalize(mut self) -> Self {
        self.consecutive_failures =
            normalize_consecutive_failures(self.last_error.as_deref(), self.consecutive_failures);
        self
    }
}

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

macro_rules! board_select_sql {
    ($suffix:literal) => {
        concat!(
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
       b.updated_at,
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

const BOARD_SELECT_BY_ID_SQL: &str = board_select_sql!("WHERE b.id = ?");
const BOARD_SELECT_ALL_SQL: &str =
    board_select_sql!("ORDER BY b.is_active DESC, b.created_at ASC, b.id ASC");

const BOARD_SELECT_ACTIVE_POLL_SQL: &str = "SELECT b.id,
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
       b.updated_at,
       0 AS item_count,
       0 AS visible_count
FROM boards b
WHERE b.is_active = 1";

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
pub struct BoardItem {
    pub board_id: String,
    pub external_id: String,
    pub rank: i64,
    pub title: String,
    pub url: String,
    pub discussion_url: Option<String>,
    pub author: Option<String>,
    pub domain: Option<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub metadata_json: String,
    pub fetched_at: DateTime<Utc>,
}

impl BoardItem {
    #[must_use]
    pub fn is_self_post(&self) -> bool {
        self.discussion_url.as_deref() == Some(self.url.as_str())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardItemState {
    pub board_id: String,
    pub external_id: String,
    pub seen_at: Option<DateTime<Utc>>,
    pub dismissed_at: Option<DateTime<Utc>>,
    pub last_seen_in_snapshot_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    pub hlc: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[allow(clippy::struct_excessive_bools)]
pub struct BoardItemView {
    pub board_id: String,
    pub external_id: String,
    pub rank: i64,
    pub title: String,
    #[serde(default)]
    pub title_html: String,
    pub url: String,
    pub discussion_url: Option<String>,
    pub author: Option<String>,
    pub domain: Option<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub fetched_at: DateTime<Utc>,
    pub is_seen: bool,
    pub seen_at: Option<DateTime<Utc>>,
    pub is_dismissed: bool,
    pub dismissed_at: Option<DateTime<Utc>>,
    pub linked_entry_id: Option<String>,
    pub in_want_to_read: bool,
    pub is_favorite: bool,
    pub is_finished: bool,
    #[serde(default)]
    pub linked_feed_id: Option<String>,
    #[serde(default)]
    pub linked_feed_title: Option<String>,
    #[serde(default)]
    pub linked_feed_url: Option<String>,
    #[serde(default)]
    pub linked_feed_site_url: Option<String>,
    #[serde(default)]
    pub linked_feed_thumbnail_url: Option<String>,
    #[serde(default)]
    pub linked_inbox_state: Option<InboxState>,
    #[serde(default)]
    pub linked_read_progress: f64,
    #[serde(default)]
    pub dismissed_in_feed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LiveBoardDiscussion {
    pub board_id: String,
    pub board_title: String,
    pub adapter_type: BoardType,
    pub external_id: String,
    pub discussion_url: String,
    pub comment_count: Option<i64>,
    pub score: Option<i64>,
    pub rank: i64,
}

#[derive(Debug, Clone)]
pub struct BoardItemsSlice {
    pub items: Vec<BoardItemView>,
    pub total_buffered: usize,
    pub has_more_buffered: bool,
}

#[derive(Debug, Clone)]
pub struct BoardPollCandidate {
    pub external_id: String,
    pub rank: i64,
    pub title: String,
    pub url: String,
    pub discussion_url: Option<String>,
    pub author: Option<String>,
    pub domain: Option<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub metadata_json: String,
}

impl BoardPollCandidate {
    #[must_use]
    pub fn into_board_item(self, board_id: &str, fetched_at: DateTime<Utc>) -> BoardItem {
        BoardItem {
            board_id: board_id.to_owned(),
            external_id: self.external_id,
            rank: self.rank,
            title: self.title,
            url: self.url,
            discussion_url: self.discussion_url,
            author: self.author,
            domain: self.domain,
            published_at: self.published_at,
            score: self.score,
            comment_count: self.comment_count,
            summary: self.summary,
            self_text_html: self.self_text_html,
            metadata_json: self.metadata_json,
            fetched_at,
        }
    }
}

#[derive(Debug, Clone)]
pub struct BoardPollBatch {
    pub items: Vec<BoardPollCandidate>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum BoardPromoteAction {
    Queue,
    Star,
    Finish {
        #[serde(default)]
        #[cfg_attr(test, ts(optional = nullable))]
        notes: Option<String>,
    },
    Tag {
        #[serde(default)]
        #[cfg_attr(test, ts(optional = nullable))]
        tag_id: Option<String>,
        #[serde(default, alias = "name")]
        #[cfg_attr(test, ts(optional = nullable))]
        tag_name: Option<String>,
    },
    List {
        #[serde(alias = "collection_id", alias = "slug_or_id", alias = "list_id")]
        list_slug_or_id: String,
    },
}

#[derive(Debug, Default, Clone)]
pub struct BoardPromoteContent {
    pub title: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub release_year: Option<i32>,
    pub content_html: Option<String>,
    pub summary: Option<String>,
    pub thumbnail_url: Option<String>,
}

#[derive(Debug, Clone)]
pub struct BoardPromoteOutcome {
    pub entry_id: String,
    pub created_new: bool,
    pub content_type: ContentType,
    pub needs_html_enrichment: bool,
    pub item: Item,
}

struct ItemLookupKeys {
    match_key: Option<String>,
    canon_url: String,
    arxiv_exact: Option<String>,
    arxiv_base: Option<String>,
}

#[derive(sqlx::FromRow)]
struct EntryStatusFlags {
    id: String,
    created_at: DateTime<Utc>,
    in_want_to_read: bool,
    is_favorite: bool,
    is_finished: bool,
    inbox_state: Option<InboxState>,
    read_progress: f64,
    feed_id: Option<String>,
    feed_title: Option<String>,
    feed_url: Option<String>,
    feed_site_url: Option<String>,
    feed_thumbnail_url: Option<String>,
}

#[derive(sqlx::FromRow)]
struct LinkedFeedEntryState {
    id: String,
    inbox_state: InboxState,
    progress: f64,
    is_finished: bool,
}

#[derive(sqlx::FromRow)]
struct RawLiveDiscussionRow {
    board_id: String,
    board_title: String,
    adapter_type: BoardType,
    external_id: String,
    discussion_url: Option<String>,
    comment_count: Option<i64>,
    score: Option<i64>,
    rank: i64,
}

#[derive(sqlx::FromRow)]
struct ExistingPromoteEntry {
    creators_json: String,
    metadata_json: String,
    existing_html: Option<String>,
}

struct EntryBoardMatchKeys {
    match_key: Option<String>,
    hn_ids: Vec<String>,
}

struct PreparedPromoteItem<'a> {
    det_item_id: String,
    entry_kind: EntryKind,
    content_type: ContentType,
    canonical_url: Url,
    canon_url: String,
    arxiv_id: Option<String>,
    hn_id: Option<String>,
    is_self_post: bool,
    extracted_title: Option<&'a str>,
    effective_title: &'a str,
    effective_html: Option<&'a str>,
    effective_summary: Option<&'a str>,
    effective_thumb: Option<&'a str>,
    creators: Vec<String>,
    creators_json: String,
    board_submitter: Option<&'a str>,
    effective_published_at: Option<DateTime<Utc>>,
    effective_release_year: Option<i32>,
    discussion_links: Vec<DiscussionLink>,
}

impl<'a> PreparedPromoteItem<'a> {
    fn from_board_item(
        board: &Board,
        item: &'a BoardItem,
        content: &'a BoardPromoteContent,
    ) -> Result<Self> {
        let parsed_raw = Url::parse(item.url.trim())
            .map_err(|e| DbError::InvalidInput(format!("Invalid board item URL: {e}")))?;
        let canonical_url = canonical_arxiv_abstract_url(&parsed_raw).unwrap_or(parsed_raw);
        let url_str = canonical_url.as_str();
        let canon_url = canonicalize_sync_url(url_str);
        let arxiv_id = extract_arxiv_id(url_str);
        let hn_id = (board.adapter_type == BoardType::HackerNews)
            .then(|| extract_hn_item_id(&item.external_id))
            .flatten();
        let content_type =
            if arxiv_id.is_some() { ContentType::Paper } else { classify_url(&canonical_url) };
        let entry_kind = EntryKind::from_content_type(content_type);
        let det_item_id = deterministic_item_id(None, url_str);

        let is_self_post = item.is_self_post();
        let discussion_links = build_board_discussion_links(board, item);
        let extracted_title = content.title.as_deref().map(str::trim).filter(|t| {
            !t.is_empty()
                && !roche_core::document_meta::is_placeholder_entry_title(t, Some(url_str))
        });
        let effective_title = extracted_title.unwrap_or(item.title.as_str());
        let effective_html = content
            .content_html
            .as_deref()
            .filter(|h| !h.trim().is_empty())
            .or_else(|| item.self_text_html.as_deref().filter(|h| !h.trim().is_empty()));
        let effective_summary = content
            .summary
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| item.summary.as_deref().filter(|s| !s.trim().is_empty()));
        let effective_thumb = content.thumbnail_url.as_deref().filter(|s| !s.trim().is_empty());

        // Never fall back to `item.author` (the board submitter username, e.g. HN poster):
        // populate `creators_json` strictly from extracted article/paper authors so background
        // enrichment can fill real authors when no cached extract was available.
        let mut seen_creators: HashSet<String> = HashSet::new();
        let creators: Vec<String> = content
            .authors
            .iter()
            .map(String::as_str)
            .map(str::trim)
            .filter(|a| !a.is_empty() && seen_creators.insert(a.to_ascii_lowercase()))
            .map(ToOwned::to_owned)
            .collect();
        let creators_json = serialize_creators_json(&creators).unwrap_or_else(|| "[]".to_owned());

        // For external links, never treat the board submission timestamp (`item.published_at`) as
        // the article's publication date/year; leave NULL until extracted from the article itself.
        let effective_published_at = if is_self_post {
            content.published_at.or(item.published_at)
        } else {
            content.published_at
        };
        let effective_release_year =
            content.release_year.or_else(|| effective_published_at.map(|dt| dt.year()));
        let board_submitter = (!is_self_post)
            .then_some(item.author.as_deref())
            .flatten()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        Ok(Self {
            det_item_id,
            entry_kind,
            content_type,
            canonical_url,
            canon_url,
            arxiv_id,
            hn_id,
            is_self_post,
            extracted_title,
            effective_title,
            effective_html,
            effective_summary,
            effective_thumb,
            creators,
            creators_json,
            board_submitter,
            effective_published_at,
            effective_release_year,
            discussion_links,
        })
    }
}

/// Returns `true` when `creators_json` is a single-element JSON string array matching `submitter`
/// (case-insensitively), indicating legacy board-submitter attribution.
fn creators_json_matches_submitter(creators_json: &str, submitter: &str) -> bool {
    let target = submitter.trim();
    if target.is_empty() {
        return false;
    }
    let Ok(parsed) = serde_json::from_str::<Vec<String>>(creators_json) else {
        return false;
    };
    parsed.len() == 1 && parsed[0].trim().eq_ignore_ascii_case(target)
}

pub struct BoardRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

impl<'a> BoardRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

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

    pub async fn get(&self, id: &str) -> Result<Option<Board>> {
        let mut conn = self.pool.acquire().await?;
        Self::get_in_conn(&mut conn, id).await
    }

    async fn get_in_conn(conn: &mut SqliteConnection, id: &str) -> Result<Option<Board>> {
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

    pub async fn count(&self) -> Result<usize> {
        let count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM boards").fetch_one(self.pool).await?;
        Ok(usize::try_from(count).unwrap_or(0))
    }

    pub async fn get_active_for_cooperative_polling(&self) -> Result<Vec<Board>> {
        let rows =
            sqlx::query_as::<_, Board>(BOARD_SELECT_ACTIVE_POLL_SQL).fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(Board::normalize).collect())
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
            let url_match_key = canonicalize_url_match_key(&item.url);
            sqlx::query(
                "INSERT INTO board_items
                 (board_id, external_id, rank, title, url, url_match_key, discussion_url, author,
                  domain, published_at, score, comment_count, summary, self_text_html,
                  metadata_json, fetched_at)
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
            .bind(item.published_at)
            .bind(item.score)
            .bind(item.comment_count)
            .bind(item.summary.as_deref())
            .bind(item.self_text_html.as_deref())
            .bind(meta)
            .bind(now)
            .execute(tx.conn())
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

    pub(crate) async fn touch_snapshot_seen_states_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_ids: &[String],
        snapshot_ts: DateTime<Utc>,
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

    async fn fetch_items_view_in_conn(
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

            let title_html = roche_core::math::render_inline_math_html(&item.title);
            out.push(BoardItemView {
                board_id: item.board_id,
                external_id: item.external_id,
                rank: item.rank,
                title: item.title,
                title_html,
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

    async fn resolve_snapshot_ts_in_tx(
        conn: &mut SqliteConnection,
        board_id: &str,
        external_id: &str,
        fallback: DateTime<Utc>,
    ) -> std::result::Result<DateTime<Utc>, sqlx::Error> {
        let item_ts: Option<DateTime<Utc>> = sqlx::query_scalar(
            "SELECT fetched_at FROM board_items WHERE board_id = ? AND external_id = ? LIMIT 1",
        )
        .bind(board_id)
        .bind(external_id)
        .fetch_optional(&mut *conn)
        .await?;
        if let Some(ts) = item_ts {
            return Ok(ts);
        }
        let board_ts: Option<Option<DateTime<Utc>>> =
            sqlx::query_scalar("SELECT snapshot_fetched_at FROM boards WHERE id = ? LIMIT 1")
                .bind(board_id)
                .fetch_optional(&mut *conn)
                .await?;
        Ok(board_ts.flatten().unwrap_or(fallback))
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

    async fn load_entry_board_match_keys_in_tx(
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

    async fn load_single_state_in_tx(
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
        let cutoff = now_utc() - chrono::Duration::hours(grace_hours.max(1));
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

fn append_board_item_match_predicate(qb: &mut QueryBuilder<Sqlite>, keys: &EntryBoardMatchKeys) {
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

fn resolve_board_discussion_link(
    adapter_type: BoardType,
    external_id: &str,
    discussion_url: Option<&str>,
) -> Option<DiscussionLink> {
    if let Some(disc_url) = discussion_url.map(str::trim).filter(|s| !s.is_empty()) {
        return Some(DiscussionLink {
            source: adapter_type.as_str().to_owned(),
            url: disc_url.to_owned(),
            external_id: Some(external_id.to_owned()),
            label: Some(adapter_type.display_label().to_owned()),
        });
    }
    if adapter_type == BoardType::HackerNews {
        return DiscussionLink::hacker_news(external_id);
    }
    None
}

fn build_board_discussion_links(board: &Board, item: &BoardItem) -> Vec<DiscussionLink> {
    resolve_board_discussion_link(
        board.adapter_type,
        &item.external_id,
        item.discussion_url.as_deref(),
    )
    .into_iter()
    .collect()
}

fn aggregate_live_discussions(rows: Vec<RawLiveDiscussionRow>) -> Vec<LiveBoardDiscussion> {
    let mut out = Vec::with_capacity(rows.len());
    let mut seen_urls = HashSet::new();
    for row in rows {
        let Some(disc_url) = resolve_board_discussion_link(
            row.adapter_type,
            &row.external_id,
            row.discussion_url.as_deref(),
        )
        .map(|link| link.url) else {
            continue;
        };
        if !seen_urls.insert(canonicalize_sync_url(&disc_url)) {
            continue;
        }
        out.push(LiveBoardDiscussion {
            board_id: row.board_id,
            board_title: row.board_title,
            adapter_type: row.adapter_type,
            external_id: row.external_id,
            discussion_url: disc_url,
            comment_count: row.comment_count,
            score: row.score,
            rank: row.rank,
        });
    }
    out
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use chrono::TimeZone;
    use roche_core::boards::{BOARD_STATE_GRACE_HOURS, HackerNewsSection};

    use super::*;
    use crate::db::{CollectionRole, Db, NewItem};

    fn sample_candidate(
        external_id: &str,
        rank: i64,
        title: &str,
        url: &str,
        published_ts: i64,
    ) -> BoardPollCandidate {
        BoardPollCandidate {
            external_id: external_id.to_owned(),
            rank,
            title: title.to_owned(),
            url: url.to_owned(),
            discussion_url: Some(format!("https://news.ycombinator.com/item?id={external_id}")),
            author: Some("pg".to_owned()),
            domain: Some("example.com".to_owned()),
            published_at: Some(Utc.timestamp_opt(published_ts, 0).unwrap()),
            score: Some(120),
            comment_count: Some(45),
            summary: None,
            self_text_html: None,
            metadata_json: "{}".to_owned(),
        }
    }

    #[tokio::test]
    async fn test_board_crud_archive_reactivate_and_delete_tombstone() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);

        let board = db.boards().create(&spec, None, None, 30).await.unwrap();
        assert_eq!(board.id, deterministic_board_id("hacker_news", "top"));
        assert_eq!(board.title, "Hacker News");
        assert!(board.is_active);
        assert_eq!(db.boards().count().await.unwrap(), 1);

        // Duplicate active creation conflicts
        let dup_err = db.boards().create(&spec, None, None, 30).await.unwrap_err();
        assert!(matches!(dup_err, crate::db::DbError::Conflict(_)));

        // Update + archive + reactivate via create
        assert!(
            db.boards()
                .update(
                    &board.id,
                    Some("HN Front"),
                    Some(BoardOrderMode::Chronological),
                    Some(15),
                    None
                )
                .await
                .unwrap()
        );
        let updated = db.boards().get(&board.id).await.unwrap().unwrap();
        assert_eq!(updated.title, "HN Front");
        assert_eq!(updated.order_mode, BoardOrderMode::Chronological);
        assert_eq!(updated.poll_interval, 15);

        assert!(db.boards().archive(&board.id).await.unwrap());
        assert!(!db.boards().get(&board.id).await.unwrap().unwrap().is_active);

        let reactivated = db.boards().create(&spec, Some("HN Restored"), None, 20).await.unwrap();
        assert_eq!(reactivated.id, board.id);
        assert!(reactivated.is_active);
        assert_eq!(reactivated.title, "HN Restored");

        // Delete records `'board'` tombstone with natural_key
        assert!(db.boards().delete(&board.id).await.unwrap());
        assert!(db.boards().get(&board.id).await.unwrap().is_none());
        let tomb_exists: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM sync_tombstones WHERE entity_type = 'board' AND natural_key = ?",
        )
        .bind(board_natural_key("hacker_news", "top"))
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(tomb_exists.is_some());
    }

    #[tokio::test]
    async fn test_snapshot_replace_isolation_dismiss_backfill_and_48h_pruning() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();

        let batch1 = BoardPollBatch {
            items: vec![
                sample_candidate("101", 1, "Story One", "https://example.com/1", 1_700_000_100),
                sample_candidate("102", 2, "Story Two", "https://example.com/2", 1_700_000_300),
                sample_candidate("103", 3, "Story Three", "https://example.com/3", 1_700_000_200),
            ],
        };
        let inserted = db.boards().record_poll_batch(&board.id, &batch1).await.unwrap();
        assert_eq!(inserted, 3);

        // Strict isolation: board items NEVER pollute entries, entries_fts, or unread_items_count
        let entry_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entries WHERE url LIKE 'https://example.com/%'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        let fts_hits: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Story'")
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(entry_count, 0);
        assert_eq!(fts_hits, 0);
        assert_eq!(db.items().count_unread().await.unwrap(), 0);

        // Ranked vs Chronological ordering
        let ranked = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(
            ranked.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
            vec!["101", "102", "103"]
        );
        let chrono = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Chronological, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(
            chrono.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
            vec!["102", "103", "101"]
        );

        // Mark seen + dismiss + undismiss
        let seen = db.boards().mark_seen(&board.id, "101").await.unwrap();
        assert!(seen.seen_at.is_some());
        let dismissed = db.boards().dismiss_item(&board.id, "102").await.unwrap();
        assert!(dismissed.dismissed_at.is_some());
        let visible = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(
            visible.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
            vec!["101", "103"]
        );
        let undismissed = db.boards().undismiss_item(&board.id, "102").await.unwrap();
        assert!(undismissed.dismissed_at.is_none());

        // Atomic snapshot replace removes "103", keeps "101" and adds "104"
        let _ = db.boards().dismiss_item(&board.id, "103").await.unwrap();
        let batch2 = BoardPollBatch {
            items: vec![
                sample_candidate("101", 1, "Story One", "https://example.com/1", 1_700_000_100),
                sample_candidate("104", 2, "Story Four", "https://example.com/4", 1_700_000_400),
            ],
        };
        db.boards().record_poll_batch(&board.id, &batch2).await.unwrap();
        let after_replace = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, true, 0, 10)
            .await
            .unwrap();
        assert_eq!(
            after_replace.items.iter().map(|i| i.external_id.as_str()).collect::<Vec<_>>(),
            vec!["101", "104"]
        );

        // Age "103" (absent from snapshot) and "101" (still in snapshot) beyond 48h
        let old_ts = Utc::now() - chrono::Duration::hours(BOARD_STATE_GRACE_HOURS + 5);
        sqlx::query(
            "UPDATE board_item_states SET last_seen_in_snapshot_at = ?, updated_at = ?
             WHERE board_id = ? AND external_id IN ('101', '103')",
        )
        .bind(old_ts)
        .bind(old_ts)
        .bind(&board.id)
        .execute(db.pool())
        .await
        .unwrap();

        let pruned = db.boards().prune_expired_item_states(BOARD_STATE_GRACE_HOURS).await.unwrap();
        assert_eq!(pruned, 1, "only absent >48h state '103' should be pruned");

        let remaining_ids: Vec<String> = sqlx::query_scalar(
            "SELECT external_id FROM board_item_states WHERE board_id = ? ORDER BY external_id ASC",
        )
        .bind(&board.id)
        .fetch_all(db.pool())
        .await
        .unwrap();
        assert_eq!(remaining_ids, vec!["101", "102"]);
        let state_tombs: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM sync_tombstones WHERE natural_key LIKE '%103%'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(state_tombs, 0, "pruning board_item_states must never record tombstones");
    }

    #[tokio::test]
    async fn test_dedup_and_promotion_all_actions_and_discussions_projection() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();

        // Pre-seed an existing arXiv paper entry so canonical arXiv dedup triggers
        let existing_paper_url = Url::parse("https://arxiv.org/abs/2301.07041").unwrap();
        let existing_paper = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Existing Paper",
                url: &existing_paper_url,
                author: Some("Researcher"),
                published_at: None,
                summary: Some("Paper abstract"),
                content_type: ContentType::Paper,
            })
            .await
            .unwrap();
        sqlx::query("INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id) VALUES ('arxiv', '2301.07041', ?)")
            .bind(&existing_paper.id)
            .execute(db.pool())
            .await
            .unwrap();

        let batch = BoardPollBatch {
            items: vec![
                sample_candidate(
                    "201",
                    1,
                    "HN Paper Link",
                    "https://arxiv.org/abs/2301.07041",
                    1_700_000_100,
                ),
                sample_candidate(
                    "202",
                    2,
                    "Fresh Article",
                    "https://example.com/fresh",
                    1_700_000_200,
                ),
                sample_candidate(
                    "203",
                    3,
                    "Star Article",
                    "https://example.com/star",
                    1_700_000_300,
                ),
                sample_candidate("204", 4, "Tag Article", "https://example.com/tag", 1_700_000_400),
                sample_candidate(
                    "205",
                    5,
                    "List Article",
                    "https://example.com/list",
                    1_700_000_500,
                ),
            ],
        };
        db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

        // Board list view shows canonical dedup link to existing paper immediately
        let views = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(views.items[0].linked_entry_id.as_deref(), Some(existing_paper.id.as_str()));

        // 1. Promote existing paper via Queue -> reuses existing canonical entry, attaches HN identifier & discussions!
        let item_201 = db.boards().get_item(&board.id, "201").await.unwrap().unwrap();
        let promo_paper = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_201,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Queue,
            )
            .await
            .unwrap();
        assert!(!promo_paper.created_new);
        assert_eq!(promo_paper.entry_id, existing_paper.id);
        assert!(promo_paper.item.in_want_to_read);
        assert_eq!(promo_paper.item.discussions.len(), 1);
        assert_eq!(promo_paper.item.discussions[0].source, "hacker_news");
        assert_eq!(promo_paper.item.discussions[0].url, "https://news.ycombinator.com/item?id=201");

        // 2. Promote fresh item via Queue -> inbox_state stays 'none' (NEVER Feed Inbox!)
        let item_202 = db.boards().get_item(&board.id, "202").await.unwrap().unwrap();
        let promo_queue = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_202,
                &BoardPromoteContent {
                    title: None,
                    authors: vec!["Author A".to_owned()],
                    published_at: None,
                    release_year: None,
                    content_html: Some("<p>Cached reader HTML</p>".to_owned()),
                    summary: Some("Cached summary".to_owned()),
                    thumbnail_url: None,
                },
                &BoardPromoteAction::Queue,
            )
            .await
            .unwrap();
        assert!(promo_queue.created_new);
        assert!(!promo_queue.needs_html_enrichment);
        assert_eq!(promo_queue.item.inbox_state, InboxState::None);
        assert!(promo_queue.item.in_want_to_read);
        assert_eq!(promo_queue.item.content_html.as_deref(), Some("<p>Cached reader HTML</p>"));
        assert_eq!(promo_queue.item.discussions.len(), 1);

        // 3. Promote same item via Finish -> logs 'consumed', progress=1.0, removes from Queue, idempotent on repeat
        let promo_finish = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_202,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        assert!(!promo_finish.created_new);
        assert!(promo_finish.item.is_finished);
        assert!(!promo_finish.item.in_want_to_read);
        assert!((promo_finish.item.read_progress - 1.0).abs() < f64::EPSILON);

        let _ = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_202,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        let consumed_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
        )
        .bind(&promo_finish.entry_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(consumed_count, 1, "repeated auto-finish without notes must be idempotent");

        // 4. Promote via Star
        let item_203 = db.boards().get_item(&board.id, "203").await.unwrap().unwrap();
        let promo_star = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_203,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Star,
            )
            .await
            .unwrap();
        assert!(promo_star.item.is_favorite);
        assert_eq!(promo_star.item.inbox_state, InboxState::None);

        // 5. Promote via Tag
        let item_204 = db.boards().get_item(&board.id, "204").await.unwrap().unwrap();
        let promo_tag = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_204,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Tag { tag_id: None, tag_name: Some("systems".to_owned()) },
            )
            .await
            .unwrap();
        assert_eq!(promo_tag.item.tag_names.0, vec!["systems"]);

        // 6. Promote via List
        let custom_list = db
            .catalog()
            .create_manual_collection("Weekend Reads", None, CollectionRole::List, None, None)
            .await
            .unwrap();
        let item_205 = db.boards().get_item(&board.id, "205").await.unwrap().unwrap();
        let promo_list = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_205,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::List { list_slug_or_id: custom_list.id.clone() },
            )
            .await
            .unwrap();
        let in_list: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&custom_list.id)
        .bind(&promo_list.entry_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(in_list.is_some());

        // Board list now reflects inline status badges for all promoted items!
        let views_after = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert!(views_after.items[0].in_want_to_read);
        assert!(views_after.items[1].is_finished);
        assert!(views_after.items[2].is_favorite);
    }

    #[tokio::test]
    async fn test_board_feed_matching_coupled_dismiss_finish_and_live_discussions() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed = db
            .feeds()
            .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
            .await
            .unwrap();

        // Feed entry uses http + www + trailing slash + utm tracking param.
        let feed_item_url =
            Url::parse("http://www.blog.example.com/posts/deep-dive/?utm_source=rss").unwrap();
        let feed_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Deep Dive Post",
                url: &feed_item_url,
                author: Some("Alice"),
                published_at: None,
                summary: Some("Feed summary"),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        // Set partial reading progress on the feed entry.
        db.items()
            .update(&feed_item.id, None, None, Some(0.42), crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap();

        let finished_feed_url = Url::parse("https://blog.example.com/posts/already-read").unwrap();
        let finished_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Already Read Post",
                url: &finished_feed_url,
                author: Some("Alice"),
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let _ = db.items().finish_reader_item(&finished_item.id, None).await.unwrap().unwrap();

        // HN board has clean https/non-www/no-tracking URLs for both stories.
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();
        let mut c1 = sample_candidate(
            "9001",
            1,
            "Deep Dive Post (HN)",
            "https://blog.example.com/posts/deep-dive",
            1_700_000_500,
        );
        c1.comment_count = Some(142);
        let mut c2 = sample_candidate(
            "9002",
            2,
            "Already Read Post (HN)",
            "https://www.blog.example.com/posts/already-read/",
            1_700_000_400,
        );
        c2.comment_count = Some(12);
        db.boards()
            .record_poll_batch(&board.id, &BoardPollBatch { items: vec![c1, c2] })
            .await
            .unwrap();

        // 1. Loose URL matching populates feed badge, read progress, and finished status (WITHOUT hiding finished item!).
        let slice = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(slice.items.len(), 2);
        assert_eq!(slice.total_buffered, 2);
        let b_meta = db.boards().get(&board.id).await.unwrap().unwrap();
        assert_eq!(b_meta.visible_count, 2);

        let v1 = &slice.items[0];
        assert_eq!(v1.linked_entry_id.as_deref(), Some(feed_item.id.as_str()));
        assert_eq!(v1.linked_feed_id.as_deref(), Some(feed.id.as_str()));
        assert_eq!(v1.linked_feed_title.as_deref(), Some("Example Blog"));
        assert_eq!(v1.linked_inbox_state, Some(InboxState::Unread));
        assert!((v1.linked_read_progress - 0.42).abs() < 1e-6);
        assert!(!v1.is_finished);
        assert!(!v1.is_dismissed);
        assert!(!v1.dismissed_in_feed);

        let v2 = &slice.items[1];
        assert_eq!(v2.linked_entry_id.as_deref(), Some(finished_item.id.as_str()));
        assert_eq!(v2.linked_feed_id.as_deref(), Some(feed.id.as_str()));
        assert!(v2.is_finished);
        assert!(!v2.is_dismissed, "finishing a feed item must NOT dismiss it on the board");
        assert!(!v2.dismissed_in_feed);

        // 2. Dismissing feed_item in Feed Inbox hides it from Board active list & shows in dismissed_only.
        assert!(db.items().dismiss(&feed_item.id).await.unwrap());
        let active_after_feed_dismiss = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(active_after_feed_dismiss.items.len(), 1);
        assert_eq!(active_after_feed_dismiss.items[0].external_id, "9002");
        assert_eq!(db.boards().get(&board.id).await.unwrap().unwrap().visible_count, 1);

        let dismissed_slice = db
            .boards()
            .list_items_view_filtered(&board.id, BoardOrderMode::Ranked, false, true, 0, 10)
            .await
            .unwrap();
        assert_eq!(dismissed_slice.items.len(), 1);
        assert_eq!(dismissed_slice.items[0].external_id, "9001");
        assert!(dismissed_slice.items[0].dismissed_in_feed);
        assert!(dismissed_slice.items[0].is_dismissed);

        // 3. Undismissing from Board restores the feed entry back to Unread in Feed Inbox!
        let _ = db.boards().undismiss_item(&board.id, "9001").await.unwrap();
        let restored_feed_item = db.items().get(&feed_item.id).await.unwrap().unwrap();
        assert_eq!(restored_feed_item.inbox_state, InboxState::Unread);
        assert!((restored_feed_item.read_progress - 0.42).abs() < 1e-6);

        // 4. Dismissing from Board also dismisses the linked Unread feed entry, and unarchiving
        //    in Feed Inbox clears board_item_states.dismissed_at so it reappears on the Board!
        let _ = db.boards().dismiss_item(&board.id, "9001").await.unwrap();
        let after_board_dismiss = db.items().get(&feed_item.id).await.unwrap().unwrap();
        assert_eq!(after_board_dismiss.inbox_state, InboxState::Dismissed);
        assert!(!after_board_dismiss.is_finished);

        assert!(db.items().unarchive(&feed_item.id).await.unwrap());
        let reappeared = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(reappeared.items.len(), 2);
        assert!(!reappeared.items[0].is_dismissed);
        assert!(reappeared.items[0].dismissed_at.is_none());

        // 5. Dismissing an ALREADY-FINISHED feed story on Board hides it on Board WITHOUT
        //    deleting its consumption_log!
        let _ = db.boards().dismiss_item(&board.id, "9002").await.unwrap();
        let still_finished = db.items().get(&finished_item.id).await.unwrap().unwrap();
        assert!(
            still_finished.is_finished,
            "dismissing an already-finished board story must never delete consumption_log"
        );

        // 6. Live board discussions are discovered for pure RSS feed entries without promotion!
        let live_discs = db
            .boards()
            .find_live_discussions_for_entry(&feed_item.id, Some(feed_item.url.as_str()))
            .await
            .unwrap();
        assert_eq!(live_discs.len(), 1);
        assert_eq!(live_discs[0].external_id, "9001");
        assert_eq!(live_discs[0].comment_count, Some(142));
        assert_eq!(live_discs[0].discussion_url, "https://news.ycombinator.com/item?id=9001");
    }

    #[tokio::test]
    async fn test_live_paged_board_dismissal_couples_via_fallback_url() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed = db
            .feeds()
            .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
            .await
            .unwrap();

        let live_url = Url::parse("https://blog.example.com/live-page-post").unwrap();
        let live_feed_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Live Page Post",
                url: &live_url,
                author: Some("Alice"),
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        assert_eq!(live_feed_item.inbox_state, InboxState::Unread);

        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();

        let _ = db
            .boards()
            .dismiss_item_with_backfill(
                &board.id,
                "99901",
                29,
                Some("https://www.blog.example.com/live-page-post/?utm_source=hn"),
            )
            .await
            .unwrap()
            .unwrap();
        let after_dismiss = db.items().get(&live_feed_item.id).await.unwrap().unwrap();
        assert_eq!(after_dismiss.inbox_state, InboxState::Dismissed);

        let _ = db
            .boards()
            .undismiss_item_with_url(
                &board.id,
                "99901",
                Some("https://www.blog.example.com/live-page-post/?utm_source=hn"),
            )
            .await
            .unwrap();
        let after_undismiss = db.items().get(&live_feed_item.id).await.unwrap().unwrap();
        assert_eq!(after_undismiss.inbox_state, InboxState::Unread);
    }

    #[tokio::test]
    async fn test_mixed_duplicate_finished_standalone_beats_dismissed_feed() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed = db
            .feeds()
            .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
            .await
            .unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();

        let mixed_url = "https://blog.example.com/mixed-dup";
        let standalone_id = "standalone-finished-dup";
        let feed_dup_id = "feed-dismissed-dup";
        let now = Utc::now();
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
             VALUES (?, 'article', 'Standalone Finished', ?, ?, ?, ?, '1-0001-t'),
                    (?, 'article', 'Feed Dismissed', ?, ?, ?, ?, '1-0002-t')",
        )
        .bind(standalone_id)
        .bind(mixed_url)
        .bind(mixed_url)
        .bind(now)
        .bind(now)
        .bind(feed_dup_id)
        .bind("https://www.blog.example.com/mixed-dup/?utm_source=rss")
        .bind(mixed_url)
        .bind(now)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, '1-0003-t')",
        )
        .bind(&feed.id)
        .bind(feed_dup_id)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
             VALUES (?, 'none', 1.0, ?, '1-0004-t'),
                    (?, 'dismissed', 0.0, ?, '1-0005-t')",
        )
        .bind(standalone_id)
        .bind(now)
        .bind(feed_dup_id)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, status, ts, created_at, hlc)
             VALUES ('cl-mixed-1', ?, 'consumed', ?, ?, '1-0006-t')",
        )
        .bind(standalone_id)
        .bind(now)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();

        let _ = db
            .boards()
            .record_poll_batch(
                &board.id,
                &BoardPollBatch {
                    items: vec![BoardPollCandidate {
                        external_id: "99902".to_owned(),
                        rank: 1,
                        title: "Mixed Dup Story".to_owned(),
                        url: mixed_url.to_owned(),
                        discussion_url: Some(
                            "https://news.ycombinator.com/item?id=99902".to_owned(),
                        ),
                        author: Some("alice".to_owned()),
                        domain: Some("blog.example.com".to_owned()),
                        published_at: None,
                        score: Some(90),
                        comment_count: Some(12),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    }],
                },
            )
            .await
            .unwrap();

        let visible = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(visible.items.len(), 1);
        assert_eq!(visible.items[0].linked_entry_id.as_deref(), Some(standalone_id));
        assert!(visible.items[0].is_finished);
        assert!(!visible.items[0].dismissed_in_feed);
        assert!(!visible.items[0].is_dismissed);
        assert_eq!(db.boards().get(&board.id).await.unwrap().unwrap().visible_count, 1);
    }

    #[tokio::test]
    async fn test_dedup_ranking_prefers_subscribed_feed_over_standalone() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed = db
            .feeds()
            .create(crate::db::FeedType::Rss, &feed_url, Some("Example Blog"), None)
            .await
            .unwrap();
        let now = Utc::now();
        let dual_url = "https://blog.example.com/dual-rank";
        let standalone_unread_id = deterministic_item_id(None, dual_url);
        let feed_unread_id = "feed-unread-winner";
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
             VALUES (?, 'article', 'Standalone Copy', ?, ?, ?, ?, '1-0007-t'),
                    (?, 'article', 'Feed Copy', ?, ?, ?, ?, '1-0008-t')",
        )
        .bind(&standalone_unread_id)
        .bind(dual_url)
        .bind(dual_url)
        .bind(now)
        .bind(now)
        .bind(feed_unread_id)
        .bind("https://www.blog.example.com/dual-rank/")
        .bind(dual_url)
        .bind(now)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, '1-0009-t')",
        )
        .bind(&feed.id)
        .bind(feed_unread_id)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
             VALUES (?, 'none', 0.0, ?, '1-0010-t'),
                    (?, 'unread', 0.0, ?, '1-0011-t')",
        )
        .bind(&standalone_unread_id)
        .bind(now)
        .bind(feed_unread_id)
        .bind(now)
        .execute(db.pool())
        .await
        .unwrap();

        let mut conn = db.pool().acquire().await.unwrap();
        let resolved =
            resolve_dedup_entry_id(&mut conn, &standalone_unread_id, dual_url, None).await.unwrap();
        assert_eq!(resolved.as_deref(), Some(feed_unread_id));
    }

    #[tokio::test]
    async fn test_promote_never_stores_board_submitter_as_creator_and_preserves_multi_authors() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();

        let mut self_post = sample_candidate(
            "303",
            3,
            "Ask HN: Favorite systems papers?",
            "https://news.ycombinator.com/item?id=303",
            1_700_000_300,
        );
        self_post.discussion_url = Some("https://news.ycombinator.com/item?id=303".to_owned());
        self_post.self_text_html = Some("<p>Share recommendations</p>".to_owned());

        let batch = BoardPollBatch {
            items: vec![
                sample_candidate(
                    "301",
                    1,
                    "Uncached External Essay",
                    "https://blog.example.org/uncached-essay",
                    1_700_000_100,
                ),
                sample_candidate(
                    "302",
                    2,
                    "HN Title For Cached Paper",
                    "https://blog.example.org/cached-paper",
                    1_700_000_200,
                ),
                self_post,
            ],
        };
        db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

        // 1. External HN item with `author = Some("pg")` and no cached extract stores `creators = []`
        //    and `published_at = None`, allowing document enrichment to fill real article metadata.
        let item_301 = db.boards().get_item(&board.id, "301").await.unwrap().unwrap();
        assert_eq!(item_301.author.as_deref(), Some("pg"));
        let promo_301 = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_301,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        assert!(promo_301.created_new);
        assert!(promo_301.needs_html_enrichment);
        assert!(promo_301.item.is_finished);

        let entry_301 = db.catalog().get_entry_detail(&promo_301.entry_id).await.unwrap().unwrap();
        assert!(
            entry_301.entry.creators.is_empty(),
            "board submitter username must never be stored in entries.creators_json"
        );
        assert!(
            entry_301.entry.published_at.is_none() && entry_301.entry.release_year.is_none(),
            "HN submission timestamp must not be stored as external article publication date"
        );

        let enriched_pub = Utc.with_ymd_and_hms(2023, 8, 14, 0, 0, 0).unwrap();
        let doc_meta = roche_core::document_meta::ExtractedDocumentMetadata {
            title: Some("Real Essay Title".to_owned()),
            authors: vec!["Jane Doe".to_owned(), "John Smith".to_owned()],
            published_at: Some(enriched_pub),
            release_year: Some(2023),
            summary: Some("Enriched essay summary".to_owned()),
            ..Default::default()
        };
        assert!(
            db.items()
                .apply_document_enrichment(
                    &promo_301.entry_id,
                    &doc_meta,
                    None,
                    Some("<p>Full body</p>"),
                    false,
                )
                .await
                .unwrap()
        );
        let after_enrich =
            db.catalog().get_entry_detail(&promo_301.entry_id).await.unwrap().unwrap();
        assert_eq!(after_enrich.entry.creators, vec!["Jane Doe", "John Smith"]);
        assert_eq!(after_enrich.entry.published_at, Some(enriched_pub));
        assert_eq!(after_enrich.entry.release_year, Some(2023));
        assert!(after_enrich.has_consumed_log, "enrichment must preserve consumption_log");

        // 2. Cached multi-author extract stores distinct deduped authors, real title, and real year,
        //    ignoring `item.author` ("pg").
        let item_302 = db.boards().get_item(&board.id, "302").await.unwrap().unwrap();
        let cached_pub = Utc.with_ymd_and_hms(2021, 5, 10, 0, 0, 0).unwrap();
        let promo_302 = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_302,
                &BoardPromoteContent {
                    title: Some("Real Cached Paper Title".to_owned()),
                    authors: vec![
                        " Ada Lovelace ".to_owned(),
                        "Alan Turing".to_owned(),
                        "ada lovelace".to_owned(),
                        "   ".to_owned(),
                    ],
                    published_at: Some(cached_pub),
                    release_year: None,
                    content_html: Some("<p>Cached body</p>".to_owned()),
                    summary: Some("Cached summary".to_owned()),
                    thumbnail_url: None,
                },
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        let entry_302 = db.catalog().get_entry_detail(&promo_302.entry_id).await.unwrap().unwrap();
        assert_eq!(entry_302.entry.title, "Real Cached Paper Title");
        assert_eq!(entry_302.entry.creators, vec!["Ada Lovelace", "Alan Turing"]);
        assert_eq!(entry_302.entry.published_at, Some(cached_pub));
        assert_eq!(entry_302.entry.release_year, Some(2021));

        // 3. Self-post retains its own submission timestamp while still not storing `item.author`.
        let item_303 = db.boards().get_item(&board.id, "303").await.unwrap().unwrap();
        let promo_303 = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item_303,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        let entry_303 = db.catalog().get_entry_detail(&promo_303.entry_id).await.unwrap().unwrap();
        assert_eq!(entry_303.entry.creators, Vec::<String>::new());
        assert_eq!(entry_303.entry.published_at, item_303.published_at);
    }

    #[tokio::test]
    async fn test_board_promote_video_queues_into_want_videos_and_finish_clears_it() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();

        let batch = BoardPollBatch {
            items: vec![sample_candidate(
                "yt901",
                1,
                "Great Systems Talk",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                1_700_000_901,
            )],
        };
        db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

        let item = db.boards().get_item(&board.id, "yt901").await.unwrap().unwrap();
        let queued = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Queue,
            )
            .await
            .unwrap();
        assert!(queued.item.in_want_to_read);
        assert_eq!(
            db.catalog().get_collection_summary("want:videos").await.unwrap().member_count,
            1
        );
        assert_eq!(
            db.catalog()
                .get_collection_summary(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
                .await
                .unwrap()
                .member_count,
            0
        );

        let views_queued = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::default(), false, 0, 10)
            .await
            .unwrap();
        assert!(views_queued.items[0].in_want_to_read);

        let finished = db
            .boards()
            .promote_item_to_entry(
                &board,
                &item,
                &BoardPromoteContent::default(),
                &BoardPromoteAction::Finish { notes: None },
            )
            .await
            .unwrap();
        assert!(!finished.item.in_want_to_read);
        assert_eq!(
            db.catalog().get_collection_summary("want:videos").await.unwrap().member_count,
            0
        );
        let views_finished = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::default(), false, 0, 10)
            .await
            .unwrap();
        assert!(!views_finished.items[0].in_want_to_read);
    }

    #[tokio::test]
    async fn test_hydrate_item_views_tiebreaks_by_created_at_asc_then_id_asc() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();

        let t_older = chrono::DateTime::from_timestamp(1_700_000_000, 0).unwrap();
        let t_newer = chrono::DateTime::from_timestamp(1_700_000_600, 0).unwrap();

        // Case 1: Same priority tier (standalone unfinished), different created_at.
        // Newer entry matches via url_match_key (pushed first in raw_candidates),
        // older entry matches via hacker_news identifier (pushed later).
        // Older created_at must win, matching DEDUP_CANDIDATE_ORDER_SQL.
        let url_case1 = "https://blog.example.com/tie-created-at";
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
             VALUES ('aaa-newer', 'article', 'Newer Copy', ?, ?, ?, ?, '1-0001-t'),
                    ('zzz-older', 'article', 'Older Copy', NULL, NULL, ?, ?, '1-0002-t')",
        )
        .bind(url_case1)
        .bind(url_case1)
        .bind(t_newer)
        .bind(t_newer)
        .bind(t_older)
        .bind(t_older)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('hacker_news', '88001', 'zzz-older')",
        )
        .execute(db.pool())
        .await
        .unwrap();

        // Case 2: Same priority tier AND identical created_at, different id.
        // Lexicographically larger id matches url_match_key first, smaller id matches hacker_news later.
        // Smaller id ('aaa-first') must win.
        let url_case2 = "https://blog.example.com/tie-id";
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
             VALUES ('zzz-second', 'article', 'Second ID', ?, ?, ?, ?, '1-0004-t'),
                    ('aaa-first', 'article', 'First ID', NULL, NULL, ?, ?, '1-0005-t')",
        )
        .bind(url_case2)
        .bind(url_case2)
        .bind(t_older)
        .bind(t_older)
        .bind(t_older)
        .bind(t_older)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('hacker_news', '88002', 'aaa-first')",
        )
        .execute(db.pool())
        .await
        .unwrap();

        let _ = db
            .boards()
            .record_poll_batch(
                &board.id,
                &BoardPollBatch {
                    items: vec![
                        sample_candidate("88001", 1, "Tie Created At", url_case1, 1_700_000_100),
                        sample_candidate("88002", 2, "Tie ID", url_case2, 1_700_000_200),
                    ],
                },
            )
            .await
            .unwrap();

        let page = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[0].linked_entry_id.as_deref(), Some("zzz-older"));
        assert_eq!(page.items[1].linked_entry_id.as_deref(), Some("aaa-first"));
    }

    #[tokio::test]
    async fn test_board_item_view_populates_sanitized_title_html() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("HN Top"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();
        let _ = db
            .boards()
            .record_poll_batch(
                &board.id,
                &BoardPollBatch {
                    items: vec![sample_candidate(
                        "99001",
                        1,
                        r#"Review in <i class="j">Nature</i> of $x^2$ and Vec<T>"#,
                        "https://nature.example.com/99001",
                        1_700_000_300,
                    )],
                },
            )
            .await
            .unwrap();

        let page = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(
            page.items[0].title_html,
            "Review in <i>Nature</i> of <math><msup><mi>x</mi><mn>2</mn></msup></math> and Vec&lt;T&gt;"
        );
    }

    #[tokio::test]
    async fn test_board_item_view_hydrates_linked_feed_site_url_and_thumbnail_url() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://feeds.feedburner.com/systemsblog").unwrap();
        let feed = db
            .feeds()
            .create_with_params(
                crate::domain::FeedType::Rss,
                &feed_url,
                crate::db::CreateFeedParams {
                    site_url: Some("https://systemsblog.example.com/"),
                    title: Some("Systems Blog"),
                    description: None,
                    poll_interval: 30,
                    include_shorts: false,
                    fetch_full_content: false,
                    show_in_inbox: None,
                    thumbnail_url: Some("https://systemsblog.example.com/favicon.ico"),
                    podcast_settings: None,
                },
            )
            .await
            .unwrap();

        let post_url = Url::parse("https://systemsblog.example.com/posts/wal").unwrap();
        let _ = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&feed.id),
                title: "SQLite WAL Internals",
                url: &post_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("HN Top"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();
        let _ = db
            .boards()
            .record_poll_batch(
                &board.id,
                &BoardPollBatch {
                    items: vec![sample_candidate(
                        "99501",
                        1,
                        "SQLite WAL Internals",
                        post_url.as_str(),
                        1_700_000_400,
                    )],
                },
            )
            .await
            .unwrap();

        let page = db
            .boards()
            .list_items_view(&board.id, BoardOrderMode::Ranked, false, 0, 10)
            .await
            .unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].linked_feed_id.as_deref(), Some(feed.id.as_str()));
        assert_eq!(
            page.items[0].linked_feed_site_url.as_deref(),
            Some("https://systemsblog.example.com/")
        );
        assert_eq!(
            page.items[0].linked_feed_thumbnail_url.as_deref(),
            Some("https://systemsblog.example.com/favicon.ico")
        );
    }
}
