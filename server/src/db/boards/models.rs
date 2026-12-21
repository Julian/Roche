use std::collections::HashSet;

use roche_core::UtcDateTime;
use roche_core::{
    boards::{BoardOrderMode, BoardType, DiscussionLink, extract_hn_item_id},
    classify::classify_url,
    hrw::normalize_consecutive_failures,
    identity::{canonicalize_sync_url, deterministic_item_id},
    media_urls::{canonical_arxiv_abstract_url, extract_arxiv_id},
};
use serde::{Deserialize, Serialize};
use url::Url;

use crate::db::{
    ContentType, DbError, DbResult as Result, EntryKind, InboxState, Item, serialize_creators_json,
};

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
    pub last_polled_at: Option<UtcDateTime>,
    #[serde(default)]
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    #[serde(default)]
    pub last_error_by: Option<String>,
    #[serde(default)]
    pub consecutive_failures: i64,
    pub snapshot_fetched_at: Option<UtcDateTime>,
    #[serde(default)]
    pub snapshot_hlc: String,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    #[serde(default)]
    pub item_count: i64,
    #[serde(default)]
    pub visible_count: i64,
}

impl Board {
    pub(super) fn normalize(mut self) -> Self {
        self.consecutive_failures =
            normalize_consecutive_failures(self.last_error.as_deref(), self.consecutive_failures);
        self
    }
}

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
    pub published_at: Option<UtcDateTime>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub metadata_json: String,
    pub fetched_at: UtcDateTime,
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
    pub seen_at: Option<UtcDateTime>,
    pub dismissed_at: Option<UtcDateTime>,
    pub last_seen_in_snapshot_at: UtcDateTime,
    pub updated_at: UtcDateTime,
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
    pub published_at: Option<UtcDateTime>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub fetched_at: UtcDateTime,
    pub is_seen: bool,
    pub seen_at: Option<UtcDateTime>,
    pub is_dismissed: bool,
    pub dismissed_at: Option<UtcDateTime>,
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
    pub published_at: Option<UtcDateTime>,
    pub score: Option<i64>,
    pub comment_count: Option<i64>,
    pub summary: Option<String>,
    pub self_text_html: Option<String>,
    pub metadata_json: String,
}

impl BoardPollCandidate {
    #[must_use]
    pub fn into_board_item(self, board_id: &str, fetched_at: UtcDateTime) -> BoardItem {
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
    pub published_at: Option<UtcDateTime>,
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

pub(super) struct ItemLookupKeys {
    pub(super) match_key: Option<String>,
    pub(super) canon_url: String,
    pub(super) arxiv_exact: Option<String>,
    pub(super) arxiv_base: Option<String>,
}

#[derive(sqlx::FromRow)]
pub(super) struct EntryStatusFlags {
    pub(super) id: String,
    pub(super) created_at: UtcDateTime,
    pub(super) in_want_to_read: bool,
    pub(super) is_favorite: bool,
    pub(super) is_finished: bool,
    pub(super) inbox_state: Option<InboxState>,
    pub(super) read_progress: f64,
    pub(super) feed_id: Option<String>,
    pub(super) feed_title: Option<String>,
    pub(super) feed_url: Option<String>,
    pub(super) feed_site_url: Option<String>,
    pub(super) feed_thumbnail_url: Option<String>,
}

#[derive(sqlx::FromRow)]
pub(super) struct LinkedFeedEntryState {
    pub(super) id: String,
    pub(super) inbox_state: InboxState,
    pub(super) progress: f64,
    pub(super) is_finished: bool,
}

#[derive(sqlx::FromRow)]
pub(super) struct RawLiveDiscussionRow {
    pub(super) board_id: String,
    pub(super) board_title: String,
    pub(super) adapter_type: BoardType,
    pub(super) external_id: String,
    pub(super) discussion_url: Option<String>,
    pub(super) comment_count: Option<i64>,
    pub(super) score: Option<i64>,
    pub(super) rank: i64,
}

#[derive(sqlx::FromRow)]
pub(super) struct ExistingPromoteEntry {
    pub(super) creators_json: String,
    pub(super) metadata_json: String,
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    pub(super) existing_html: Option<String>,
}

pub(super) struct EntryBoardMatchKeys {
    pub(super) match_key: Option<String>,
    pub(super) hn_ids: Vec<String>,
}

pub(super) struct PreparedPromoteItem<'a> {
    pub(super) det_item_id: String,
    pub(super) entry_kind: EntryKind,
    pub(super) content_type: ContentType,
    pub(super) canonical_url: Url,
    pub(super) canon_url: String,
    pub(super) arxiv_id: Option<String>,
    pub(super) hn_id: Option<String>,
    pub(super) is_self_post: bool,
    pub(super) extracted_title: Option<&'a str>,
    pub(super) effective_title: &'a str,
    pub(super) effective_html: Option<&'a str>,
    pub(super) effective_summary: Option<&'a str>,
    pub(super) effective_thumb: Option<&'a str>,
    pub(super) creators: Vec<String>,
    pub(super) creators_json: String,
    pub(super) board_submitter: Option<&'a str>,
    pub(super) effective_published_at: Option<UtcDateTime>,
    pub(super) effective_release_year: Option<i32>,
    pub(super) discussion_links: Vec<DiscussionLink>,
}

impl<'a> PreparedPromoteItem<'a> {
    pub(super) fn from_board_item(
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
            content.release_year.or_else(|| effective_published_at.map(UtcDateTime::year));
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
pub(super) fn creators_json_matches_submitter(creators_json: &str, submitter: &str) -> bool {
    let target = submitter.trim();
    if target.is_empty() {
        return false;
    }
    let Ok(parsed) = serde_json::from_str::<Vec<String>>(creators_json) else {
        return false;
    };
    parsed.len() == 1 && parsed[0].trim().eq_ignore_ascii_case(target)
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

pub(super) fn aggregate_live_discussions(
    rows: Vec<RawLiveDiscussionRow>,
) -> Vec<LiveBoardDiscussion> {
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
