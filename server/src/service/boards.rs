use std::time::Duration;

use moka::{policy::EvictionPolicy, sync::Cache};
use roche_core::UtcDateTime;
use roche_core::{
    boards::{BOARD_DEFAULT_PAGE_SIZE, BoardOrderMode, BoardSourceSpec, BoardType},
    classify::classify_url,
    html::{
        extract_paragraphs_plain_text, has_full_paper_reader_html, is_abstract_only_paper_html,
    },
    identity::canonicalize_sync_url,
    media_urls::{
        extract_arxiv_id, extract_youtube_video_id, is_valid_arxiv_id,
        resolve_and_validate_thumbnail_url, youtube_thumbnail_url,
    },
    url_guard::parse_public_url,
};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    ActiveRefreshGuard, AppError, ArticleSnapshotError, RocheService,
    enrich::{HtmlEnrichPolicy, SavedItemBackgroundEnrichSpec, enrich_saved_item_in_background},
    link_preview::canonicalize_preview_url,
    refresh::{SourceRefreshRunner, map_poll_error, map_source_url_error, validate_poll_interval},
};
use crate::{
    content::document::{fetch_arxiv_atom_record, fetch_arxiv_html5_snapshot},
    db::{
        Board, BoardItem, BoardItemState, BoardItemView, BoardPromoteAction, BoardPromoteContent,
        Item, LiveBoardDiscussion,
    },
    domain::{ContentType, EntryKind},
    ingest::{BoardIngester, board_poll_lock_key},
    util::clock::now_utc,
};

enum BoardReaderFetchOutcome {
    Extracted(BoardPromoteContent),
    Fallback { reason: BoardReaderFallbackReason, extracted_summary: Option<String> },
}

pub const BOARD_READER_CACHE_CAPACITY: usize = 64;
pub const BOARD_READER_CACHE_TTL: Duration = Duration::from_mins(30);

/// Bounded in-memory LRU + TTL cache (64 entries / 30 min) for lazily extracted board reader HTML
/// so opening or promoting a board article reuses extracted HTML without writing ephemeral items
/// into `entries`.
#[derive(Debug, Clone)]
pub struct BoardReaderCache {
    inner: Cache<String, BoardPromoteContent>,
}

impl Default for BoardReaderCache {
    fn default() -> Self {
        Self::new()
    }
}

impl BoardReaderCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            inner: Cache::builder()
                .max_capacity(BOARD_READER_CACHE_CAPACITY as u64)
                .time_to_live(BOARD_READER_CACHE_TTL)
                .eviction_policy(EvictionPolicy::lru())
                .build(),
        }
    }

    #[must_use]
    pub fn get(&self, canonical_url: &str) -> Option<BoardPromoteContent> {
        self.inner.get(canonical_url)
    }

    pub fn insert(&self, canonical_url: String, snapshot: BoardPromoteContent) {
        self.inner.insert(canonical_url, snapshot);
    }

    #[cfg(test)]
    #[must_use]
    pub(crate) fn len(&self) -> usize {
        self.inner.run_pending_tasks();
        usize::try_from(self.inner.entry_count()).unwrap_or(usize::MAX)
    }
}

#[derive(Debug, Default, Clone, Copy)]
pub struct ListBoardItemsParams {
    pub page: Option<usize>,
    pub per_page: Option<usize>,
    pub include_dismissed: bool,
    pub dismissed_only: bool,
    pub live_more: bool,
    pub live_offset: Option<usize>,
}

#[derive(Debug, Default, Clone, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "CreateBoardRequest"))]
pub struct CreateBoardInput {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub adapter_type: Option<BoardType>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub url: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub section: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable, type = "Record<string, unknown> | null"))]
    pub source_config: Option<serde_json::Value>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub title: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub order_mode: Option<BoardOrderMode>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    pub poll_interval: Option<i64>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardItemsPage {
    pub board: Board,
    pub items: Vec<BoardItemView>,
    pub page: usize,
    pub per_page: usize,
    pub has_more_buffered: bool,
    pub has_more_live: bool,
    pub is_live_page: bool,
    pub next_live_offset: Option<usize>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum BoardReaderFallbackReason {
    SelfPostEmpty,
    Pdf,
    Video,
    Paper,
    BotChallenge,
    FetchFailed,
    Unextractable,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardReaderView {
    pub board: Board,
    pub item: BoardItemView,
    #[serde(skip)]
    pub content_html: Option<String>,
    #[serde(skip)]
    pub extracted_summary: Option<String>,
    pub thumbnail_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub fallback_reason: Option<BoardReaderFallbackReason>,
    pub linked_entry: Option<Item>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardDismissOutcome {
    pub board_id: String,
    pub external_id: String,
    pub dismissed_at: UtcDateTime,
    pub replacement_item: Option<BoardItemView>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardPromoteResult {
    pub entry_id: String,
    pub item: Item,
    pub board_item: Option<BoardItemView>,
}

pub struct BoardService<'a> {
    pub(super) service: &'a RocheService,
}

impl BoardService<'_> {
    fn hydrate_cached_thumbnail(&self, item: &mut BoardItemView) {
        if item.thumbnail_url.is_some() {
            return;
        }
        let canon_url = canonicalize_sync_url(&item.url);
        let base_url = parse_public_url(&item.url).ok();
        if !canon_url.is_empty()
            && let Some(cached) = self.service.board_reader_cache.get(&canon_url)
            && let Some(raw_thumb) = cached.thumbnail_url.as_deref()
            && let Some(valid) = resolve_and_validate_thumbnail_url(raw_thumb, base_url.as_ref())
        {
            item.thumbnail_url = Some(valid);
            return;
        }
        if let Some(preview_key) = canonicalize_preview_url(&item.url)
            && let Some(thumb) = self.service.link_preview_cache.peek(&preview_key)
        {
            item.thumbnail_url = Some(thumb);
        }
    }

    pub async fn list(&self) -> Result<Vec<Board>, AppError> {
        Ok(self.service.db.boards().list().await?)
    }

    pub async fn get(&self, id: &str) -> Result<Board, AppError> {
        self.service
            .db
            .boards()
            .get(id)
            .await?
            .ok_or_else(|| AppError::not_found("Board not found"))
    }

    pub async fn create(&self, input: CreateBoardInput) -> Result<Board, AppError> {
        let spec = BoardSourceSpec::resolve(
            input.adapter_type,
            input.url.as_deref(),
            input.section.as_deref(),
            input.source_config.as_ref(),
        )
        .map_err(|err| {
            map_source_url_error(&err, "Invalid board URL", "Invalid board configuration")
        })?;

        let poll_interval = match input.poll_interval {
            Some(interval) => {
                validate_poll_interval(&self.service.config.feeds, interval)?;
                interval
            }
            None => self.service.config.feeds.default_poll_interval,
        };

        let board = self
            .service
            .db
            .boards()
            .create(&spec, input.title.as_deref(), input.order_mode, poll_interval)
            .await?;

        // Auto-poll newly created board immediately (bounded timeout; upstream errors are recorded
        // on the board rather than failing creation).
        let _refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);
        let lock_key = board_poll_lock_key(&board.id);
        let poll_guard = self.service.feed_poll_locks.acquire(&lock_key).await;
        if let Ok(_permit) = self.service.poll_semaphore.acquire().await {
            let _ = tokio::time::timeout(
                Duration::from_secs(10),
                BoardIngester::poll_and_record(
                    &self.service.db,
                    &self.service.fetcher,
                    &board,
                    "create_auto_poll",
                    true,
                ),
            )
            .await;
        }
        drop(poll_guard);

        self.get(&board.id).await
    }

    pub async fn update(
        &self,
        id: &str,
        title: Option<&str>,
        order_mode: Option<BoardOrderMode>,
        poll_interval: Option<i64>,
        is_active: Option<bool>,
    ) -> Result<Board, AppError> {
        let clean_title = match title {
            Some(raw) => {
                let trimmed = raw.trim();
                if trimmed.is_empty() {
                    return Err(AppError::bad_request("Board title cannot be empty"));
                }
                Some(trimmed)
            }
            None => None,
        };
        if let Some(interval) = poll_interval {
            validate_poll_interval(&self.service.config.feeds, interval)?;
        }

        if !self
            .service
            .db
            .boards()
            .update(id, clean_title, order_mode, poll_interval, is_active)
            .await?
        {
            return Err(AppError::not_found("Board not found"));
        }
        self.get(id).await
    }

    pub async fn archive(&self, id: &str) -> Result<Board, AppError> {
        if !self.service.db.boards().archive(id).await? {
            return Err(AppError::not_found("Board not found"));
        }
        self.get(id).await
    }

    pub async fn unarchive(&self, id: &str) -> Result<Board, AppError> {
        if !self.service.db.boards().unarchive(id).await? {
            return Err(AppError::not_found("Board not found"));
        }
        self.get(id).await
    }

    pub async fn delete(&self, id: &str) -> Result<(), AppError> {
        if !self.service.db.boards().delete(id).await? {
            return Err(AppError::not_found("Board not found"));
        }
        Ok(())
    }

    pub async fn refresh(&self, id: &str) -> Result<Board, AppError> {
        let lock_key = board_poll_lock_key(id);
        SourceRefreshRunner::new(self.service)
            .run_foreground(
                &lock_key,
                || async {
                    let board = self.get(id).await?;
                    BoardIngester::poll_and_record(
                        &self.service.db,
                        &self.service.fetcher,
                        &board,
                        "manual_refresh",
                        true,
                    )
                    .await
                    .map_err(|err| map_poll_error(err, "board"))?;
                    Ok(())
                },
                |()| std::future::ready(()),
            )
            .await?;
        self.get(id).await
    }

    async fn poll_board_background(svc: RocheService, board: Board) -> Option<()> {
        let _ = BoardIngester::poll_and_record(
            &svc.db,
            &svc.fetcher,
            &board,
            "background_refresh",
            true,
        )
        .await;
        None
    }

    /// Spawns a tracked, deduplicated background refresh for a single board.
    ///
    /// Acquires `feed_poll_locks.try_acquire` and `ActiveRefreshGuard` synchronously before
    /// returning so duplicate refreshes never pile up and `is_refreshing()` is immediately `true`.
    pub async fn refresh_in_background(&self, id: &str) -> Result<Board, AppError> {
        let board = self.get(id).await?;
        let lock_key = board_poll_lock_key(&board.id);
        SourceRefreshRunner::new(self.service).spawn_background_single(
            &lock_key,
            board.clone(),
            Self::poll_board_background,
            |_, ()| std::future::ready(()),
        );
        Ok(board)
    }

    pub async fn refresh_all_in_background(&self) -> Result<usize, AppError> {
        let active_boards: Vec<Board> =
            self.list().await?.into_iter().filter(|b| b.is_active).collect();
        Ok(SourceRefreshRunner::new(self.service).spawn_background_batch(
            active_boards,
            |b| board_poll_lock_key(&b.id),
            Self::poll_board_background,
            |_, ()| std::future::ready(()),
        ))
    }

    pub async fn list_items(
        &self,
        board_id: &str,
        params: ListBoardItemsParams,
    ) -> Result<BoardItemsPage, AppError> {
        let ListBoardItemsParams {
            page,
            per_page,
            include_dismissed,
            dismissed_only,
            live_more,
            live_offset,
        } = params;
        let board = self.get(board_id).await?;
        let safe_per_page = per_page.unwrap_or(BOARD_DEFAULT_PAGE_SIZE).clamp(1, 90);
        let safe_page = page.unwrap_or(1).max(1);
        let offset = safe_page.saturating_sub(1).saturating_mul(safe_per_page);

        if live_more && !dismissed_only {
            let buffered_count = usize::try_from(board.item_count.max(0)).unwrap_or(0);
            let upstream_offset = live_offset.unwrap_or_else(|| offset.max(buffered_count));
            let live_fetch = BoardIngester::fetch_live_page(
                &self.service.fetcher,
                &board,
                upstream_offset,
                safe_per_page,
            )
            .await
            .map_err(|e| {
                let safe_msg = crate::util::url_guard::sanitize_upstream_error(&e);
                AppError::bad_gateway(format!("Failed to load more board items: {safe_msg}"))
            })?;

            let fetched_at = now_utc();
            let raw_items: Vec<BoardItem> = live_fetch
                .items
                .into_iter()
                .map(|c| c.into_board_item(&board.id, fetched_at))
                .collect();
            let mut hydrated =
                self.service.db.boards().hydrate_item_views(&board.id, raw_items).await?;
            if !include_dismissed {
                hydrated.retain(|v| !v.is_dismissed);
            }
            for item in &mut hydrated {
                self.hydrate_cached_thumbnail(item);
            }
            let next_live_offset = live_fetch.next_offset;

            return Ok(BoardItemsPage {
                board,
                items: hydrated,
                page: safe_page,
                per_page: safe_per_page,
                has_more_buffered: false,
                has_more_live: live_fetch.has_more,
                is_live_page: true,
                next_live_offset,
            });
        }

        let mut slice = self
            .service
            .db
            .boards()
            .list_items_view_filtered(
                &board.id,
                board.order_mode,
                include_dismissed,
                dismissed_only,
                offset,
                safe_per_page,
            )
            .await?;
        for item in &mut slice.items {
            self.hydrate_cached_thumbnail(item);
        }

        let buffered_raw_count = usize::try_from(board.item_count.max(0)).unwrap_or(0);
        let has_more_live = !dismissed_only && !slice.has_more_buffered && buffered_raw_count > 0;
        let next_live_offset = has_more_live.then_some(buffered_raw_count);

        Ok(BoardItemsPage {
            board,
            items: slice.items,
            page: safe_page,
            per_page: safe_per_page,
            has_more_buffered: slice.has_more_buffered,
            has_more_live,
            is_live_page: false,
            next_live_offset,
        })
    }

    fn resolve_reader_thumbnail(
        raw: Option<&str>,
        base_url: Option<&Url>,
        item_view: &mut BoardItemView,
    ) -> Option<String> {
        if let Some(fresh) = raw.and_then(|u| resolve_and_validate_thumbnail_url(u, base_url)) {
            item_view.thumbnail_url = Some(fresh.clone());
            return Some(fresh);
        }
        item_view.thumbnail_url.clone()
    }

    pub async fn open_reader(
        &self,
        board_id: &str,
        external_id: &str,
    ) -> Result<BoardReaderView, AppError> {
        let board = self.get(board_id).await?;
        let raw_item = self.resolve_board_item(&board, external_id).await?;

        let _ = self.service.db.boards().mark_seen(&board.id, &raw_item.external_id).await?;

        let mut hydrated =
            self.service.db.boards().hydrate_item_views(&board.id, vec![raw_item.clone()]).await?;
        let mut item_view = hydrated
            .pop()
            .ok_or_else(|| AppError::not_found("Board item could not be hydrated"))?;
        self.hydrate_cached_thumbnail(&mut item_view);

        let linked_entry = match item_view.linked_entry_id.as_deref() {
            Some(eid) => self.service.db.items().get(eid).await?,
            None => None,
        };

        if raw_item.is_self_post() {
            let content_html = raw_item.self_text_html.filter(|h| !h.trim().is_empty());
            let fallback_reason =
                content_html.is_none().then_some(BoardReaderFallbackReason::SelfPostEmpty);
            let thumbnail_url = item_view.thumbnail_url.clone();
            return Ok(BoardReaderView {
                board,
                item: item_view,
                content_html,
                extracted_summary: raw_item.summary,
                thumbnail_url,
                fallback_reason,
                linked_entry,
            });
        }

        Ok(self.open_reader_external(board, raw_item, item_view, linked_entry).await)
    }

    async fn open_reader_external(
        &self,
        board: Board,
        raw_item: BoardItem,
        mut item_view: BoardItemView,
        mut linked_entry: Option<Item>,
    ) -> BoardReaderView {
        let item_base_url = parse_public_url(&raw_item.url).ok();
        let arxiv_id = extract_arxiv_id(&raw_item.url).filter(|id| is_valid_arxiv_id(id));
        let is_paper = arxiv_id.is_some()
            || linked_entry.as_ref().is_some_and(|e| {
                e.entry_kind == EntryKind::Paper || e.content_type == ContentType::Paper
            });

        let mut legacy_abstract_summary: Option<String> = None;
        if let Some(ref entry) = linked_entry
            && let Some(ref existing_html) = entry.content_html
            && !existing_html.trim().is_empty()
        {
            if is_paper && is_abstract_only_paper_html(existing_html, entry.summary.as_deref()) {
                let plain = extract_paragraphs_plain_text(existing_html);
                if !plain.is_empty() {
                    legacy_abstract_summary = Some(plain);
                }
            } else {
                let thumbnail_url = Self::resolve_reader_thumbnail(
                    entry.thumbnail_url.as_deref(),
                    item_base_url.as_ref(),
                    &mut item_view,
                );
                return BoardReaderView {
                    board,
                    item: item_view,
                    content_html: Some(existing_html.clone()),
                    extracted_summary: entry.summary.clone().or(raw_item.summary),
                    thumbnail_url,
                    fallback_reason: None,
                    linked_entry,
                };
            }
        }

        let canon_url = canonicalize_sync_url(&raw_item.url);
        if let Some(cached) = self.service.board_reader_cache.get(&canon_url)
            && let Some(ref cached_html) = cached.content_html
            && !cached_html.trim().is_empty()
            && !(is_paper && is_abstract_only_paper_html(cached_html, cached.summary.as_deref()))
        {
            if is_paper
                && let Some(ref mut entry) = linked_entry
                && self
                    .service
                    .db
                    .items()
                    .save_paper_reader_html(&entry.id, cached_html, true)
                    .await
                    .unwrap_or(false)
            {
                entry.content_html = Some(cached_html.clone());
            }
            let thumbnail_url = Self::resolve_reader_thumbnail(
                cached.thumbnail_url.as_deref(),
                item_base_url.as_ref(),
                &mut item_view,
            );
            return BoardReaderView {
                board,
                item: item_view,
                content_html: cached.content_html,
                extracted_summary: cached.summary.or(raw_item.summary),
                thumbnail_url,
                fallback_reason: None,
                linked_entry,
            };
        }

        self.resolve_fetched_external_reader_view(
            board,
            raw_item,
            item_view,
            linked_entry,
            item_base_url.as_ref(),
            canon_url,
            is_paper,
            legacy_abstract_summary,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    async fn resolve_fetched_external_reader_view(
        &self,
        board: Board,
        raw_item: BoardItem,
        mut item_view: BoardItemView,
        mut linked_entry: Option<Item>,
        item_base_url: Option<&Url>,
        canon_url: String,
        is_paper: bool,
        legacy_abstract_summary: Option<String>,
    ) -> BoardReaderView {
        match self.fetch_and_extract_reader_snapshot(&raw_item.url).await {
            BoardReaderFetchOutcome::Extracted(snap)
                if !(is_paper
                    && snap.content_html.as_deref().is_none_or(|html| {
                        is_abstract_only_paper_html(html, snap.summary.as_deref())
                    })) =>
            {
                if let Some(ref html) = snap.content_html
                    && !html.trim().is_empty()
                {
                    self.service.board_reader_cache.insert(canon_url, snap.clone());
                    if is_paper
                        && let Some(ref mut entry) = linked_entry
                        && self
                            .service
                            .db
                            .items()
                            .save_paper_reader_html(&entry.id, html, true)
                            .await
                            .unwrap_or(false)
                    {
                        entry.content_html = Some(html.clone());
                    }
                }
                let validated_snap_thumb = snap
                    .thumbnail_url
                    .as_deref()
                    .and_then(|u| resolve_and_validate_thumbnail_url(u, item_base_url));
                if let Some(ref thumb) = validated_snap_thumb
                    && let Some(preview_key) = canonicalize_preview_url(&raw_item.url)
                {
                    self.service.link_preview_cache.seed_found(&preview_key, Some(thumb.clone()));
                }
                let thumbnail_url = Self::resolve_reader_thumbnail(
                    validated_snap_thumb.as_deref(),
                    item_base_url,
                    &mut item_view,
                );
                BoardReaderView {
                    board,
                    item: item_view,
                    content_html: snap.content_html,
                    extracted_summary: snap.summary.or(raw_item.summary),
                    thumbnail_url,
                    fallback_reason: None,
                    linked_entry,
                }
            }
            BoardReaderFetchOutcome::Extracted(snap) => {
                let fallback_summary = snap
                    .summary
                    .or_else(|| {
                        snap.content_html
                            .as_deref()
                            .map(extract_paragraphs_plain_text)
                            .filter(|s| !s.is_empty())
                    })
                    .or(legacy_abstract_summary)
                    .or_else(|| linked_entry.as_ref().and_then(|e| e.summary.clone()))
                    .or(raw_item.summary);
                self.build_paper_fallback_or_pdf_reflow_view(
                    board,
                    item_view,
                    linked_entry,
                    item_base_url,
                    BoardReaderFallbackReason::Paper,
                    fallback_summary,
                )
                .await
            }
            BoardReaderFetchOutcome::Fallback { reason, extracted_summary } => {
                let fallback_summary = extracted_summary
                    .or(legacy_abstract_summary)
                    .or_else(|| linked_entry.as_ref().and_then(|e| e.summary.clone()))
                    .or(raw_item.summary);
                self.build_paper_fallback_or_pdf_reflow_view(
                    board,
                    item_view,
                    linked_entry,
                    item_base_url,
                    reason,
                    fallback_summary,
                )
                .await
            }
        }
    }

    async fn build_paper_fallback_or_pdf_reflow_view(
        &self,
        board: Board,
        mut item_view: BoardItemView,
        mut linked_entry: Option<Item>,
        item_base_url: Option<&Url>,
        reason: BoardReaderFallbackReason,
        fallback_summary: Option<String>,
    ) -> BoardReaderView {
        if matches!(reason, BoardReaderFallbackReason::Paper | BoardReaderFallbackReason::Pdf)
            && let Some(ref mut entry) = linked_entry
            && super::enrich::has_cached_pdf_for_item(self.service, &entry.id).await
            && let Some(reflowed) = self
                .service
                .enrich()
                .ensure_paper_reader_html(&entry.id, None, Some(&entry.title), true)
                .await
        {
            entry.content_html = Some(reflowed.clone());
            let thumbnail_url = Self::resolve_reader_thumbnail(
                entry.thumbnail_url.as_deref(),
                item_base_url,
                &mut item_view,
            );
            return BoardReaderView {
                board,
                item: item_view,
                content_html: Some(reflowed),
                extracted_summary: fallback_summary,
                thumbnail_url,
                fallback_reason: None,
                linked_entry,
            };
        }
        // Clear any stale legacy abstract stub on the returned `linked_entry` so fallback JSON
        // never leaks raw abstract HTML.
        if let Some(ref mut entry) = linked_entry
            && entry
                .content_html
                .as_deref()
                .is_some_and(|h| is_abstract_only_paper_html(h, entry.summary.as_deref()))
        {
            entry.content_html = None;
        }
        let thumbnail_url = item_view.thumbnail_url.clone();
        BoardReaderView {
            board,
            item: item_view,
            content_html: None,
            extracted_summary: fallback_summary,
            thumbnail_url,
            fallback_reason: Some(reason),
            linked_entry,
        }
    }

    pub async fn find_live_discussions_for_entry(
        &self,
        entry_id: &str,
        entry_url: Option<&str>,
    ) -> Result<Vec<LiveBoardDiscussion>, AppError> {
        Ok(self.service.db.boards().find_live_discussions_for_entry(entry_id, entry_url).await?)
    }

    pub async fn mark_seen(
        &self,
        board_id: &str,
        external_id: &str,
    ) -> Result<BoardItemState, AppError> {
        let _ = self.get(board_id).await?;
        let trimmed = external_id.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("external_id cannot be empty"));
        }
        Ok(self.service.db.boards().mark_seen(board_id, trimmed).await?)
    }

    pub async fn dismiss(
        &self,
        board_id: &str,
        external_id: &str,
        backfill_offset: Option<usize>,
        fallback_url: Option<&str>,
    ) -> Result<BoardDismissOutcome, AppError> {
        let trimmed = external_id.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("external_id cannot be empty"));
        }
        let offset = backfill_offset.unwrap_or(BOARD_DEFAULT_PAGE_SIZE.saturating_sub(1));
        let Some((state, mut replacement_item)) = self
            .service
            .db
            .boards()
            .dismiss_item_with_backfill(board_id, trimmed, offset, fallback_url)
            .await?
        else {
            return Err(AppError::not_found("Board not found"));
        };
        if let Some(ref mut replacement) = replacement_item {
            self.hydrate_cached_thumbnail(replacement);
        }

        Ok(BoardDismissOutcome {
            board_id: board_id.to_owned(),
            external_id: state.external_id,
            dismissed_at: state.dismissed_at.unwrap_or(state.updated_at),
            replacement_item,
        })
    }

    pub async fn undismiss(
        &self,
        board_id: &str,
        external_id: &str,
        fallback_url: Option<&str>,
    ) -> Result<BoardItemState, AppError> {
        let _ = self.get(board_id).await?;
        let trimmed = external_id.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("external_id cannot be empty"));
        }
        Ok(self
            .service
            .db
            .boards()
            .undismiss_item_with_url(board_id, trimmed, fallback_url)
            .await?)
    }

    pub async fn promote(
        &self,
        board_id: &str,
        external_id: &str,
        action: BoardPromoteAction,
    ) -> Result<BoardPromoteResult, AppError> {
        let board = self.get(board_id).await?;
        let raw_item = self.resolve_board_item(&board, external_id).await?;
        let canon_url = canonicalize_sync_url(&raw_item.url);

        let is_self_post = raw_item.is_self_post();
        let cached = self.service.board_reader_cache.get(&canon_url);
        let had_cached_snapshot = cached.is_some();
        let mut content = cached.unwrap_or_default();
        if content.thumbnail_url.as_deref().map(str::trim).is_none_or(str::is_empty) {
            content.thumbnail_url = canonicalize_preview_url(&raw_item.url)
                .and_then(|key| self.service.link_preview_cache.peek(&key))
                .or_else(|| {
                    parse_public_url(&raw_item.url).ok().as_ref().and_then(youtube_thumbnail_url)
                });
        }

        let is_finish = matches!(action, BoardPromoteAction::Finish { .. });
        let mut outcome = self
            .service
            .db
            .boards()
            .promote_item_to_entry(&board, &raw_item, &content, &action)
            .await?;

        let is_paper_or_pdf = matches!(outcome.content_type, ContentType::Paper | ContentType::Pdf);
        let mut lacks_paper_html =
            is_paper_or_pdf
                && outcome.item.content_html.as_deref().is_none_or(|h| {
                    !has_full_paper_reader_html(h, outcome.item.summary.as_deref())
                });
        // If Board Reader already cached full paper HTML, immediately heal any legacy abstract
        // stub on an existing entry (even for Finish) without touching `edited_hlc`.
        if lacks_paper_html
            && let Some(ref cached_html) = content.content_html
            && has_full_paper_reader_html(cached_html, content.summary.as_deref())
            && self
                .service
                .db
                .items()
                .save_paper_reader_html(&outcome.entry_id, cached_html, true)
                .await
                .unwrap_or(false)
        {
            outcome.item.content_html = Some(cached_html.clone());
            lacks_paper_html = false;
        }
        let has_arxiv_id = extract_arxiv_id(&raw_item.url).is_some();
        let is_uncached_non_article = outcome.created_new
            && !is_self_post
            && !had_cached_snapshot
            && matches!(
                outcome.content_type,
                ContentType::Paper | ContentType::Pdf | ContentType::Video
            );
        let should_heal_arxiv_on_finish =
            is_finish && !is_self_post && lacks_paper_html && has_arxiv_id;
        let should_run_media = !is_self_post
            && outcome.content_type != ContentType::Article
            && ((outcome.created_new && (!is_finish || outcome.content_type == ContentType::Pdf))
                || (!is_finish && lacks_paper_html));
        if (outcome.needs_html_enrichment
            || should_run_media
            || is_uncached_non_article
            || should_heal_arxiv_on_finish)
            && let Ok(parsed_url) = parse_public_url(&raw_item.url)
        {
            let service_clone = self.service.clone();
            let entry_id = outcome.entry_id.clone();
            let content_type = outcome.content_type;
            let needs_html = outcome.needs_html_enrichment;
            let skip_arxiv_atom = had_cached_snapshot && should_run_media;
            self.service.spawn_background(async move {
                Self::enrich_promoted_entry_in_background(
                    &service_clone,
                    &entry_id,
                    &parsed_url,
                    content_type,
                    needs_html,
                    should_run_media,
                    skip_arxiv_atom,
                )
                .await;
            });
        }

        let mut board_item = self
            .service
            .db
            .boards()
            .hydrate_item_views(&board.id, vec![raw_item])
            .await?
            .into_iter()
            .next();
        if let Some(ref mut item) = board_item {
            self.hydrate_cached_thumbnail(item);
        }

        Ok(BoardPromoteResult { entry_id: outcome.entry_id, item: outcome.item, board_item })
    }

    /// Undoes completion on a promoted board entry (deleting `'consumed'` logs and resetting
    /// `read_at = NULL`, `read_progress = 0.0`, preserving `inbox_state = 'none'`) WITHOUT
    /// forcibly adding the entry to `Want to Read`.
    #[cfg(test)]
    pub async fn unfinish_board_entry(&self, entry_id: &str) -> Result<(), AppError> {
        self.service.items().unfinish_reader_item_with_options(entry_id, false).await
    }

    async fn resolve_board_item(
        &self,
        board: &Board,
        external_id: &str,
    ) -> Result<BoardItem, AppError> {
        let trimmed = external_id.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("external_id cannot be empty"));
        }
        if let Some(item) = self.service.db.boards().get_item(&board.id, trimmed).await? {
            return Ok(item);
        }
        BoardIngester::fetch_single_item(&self.service.fetcher, board, trimmed)
            .await
            .map_err(|e| {
                let safe_msg = crate::util::url_guard::sanitize_upstream_error(&e);
                AppError::bad_gateway(format!(
                    "Failed to load board item from upstream: {safe_msg}"
                ))
            })?
            .ok_or_else(|| AppError::not_found("Board item not found"))
    }

    async fn fetch_and_extract_reader_snapshot(&self, raw_url: &str) -> BoardReaderFetchOutcome {
        let Ok(parsed) = parse_public_url(raw_url) else {
            return BoardReaderFetchOutcome::Fallback {
                reason: BoardReaderFallbackReason::FetchFailed,
                extracted_summary: None,
            };
        };

        if let Some(aid) = extract_arxiv_id(parsed.as_str())
            && is_valid_arxiv_id(&aid)
        {
            return self.fetch_arxiv_reader_snapshot(&aid).await;
        }

        match classify_url(&parsed) {
            ContentType::Article => {}
            ContentType::Pdf => {
                return BoardReaderFetchOutcome::Fallback {
                    reason: BoardReaderFallbackReason::Pdf,
                    extracted_summary: None,
                };
            }
            ContentType::Video => {
                return BoardReaderFetchOutcome::Fallback {
                    reason: BoardReaderFallbackReason::Video,
                    extracted_summary: None,
                };
            }
            ContentType::Paper => {
                return BoardReaderFetchOutcome::Fallback {
                    reason: BoardReaderFallbackReason::Paper,
                    extracted_summary: None,
                };
            }
            ContentType::Audio => {
                return BoardReaderFetchOutcome::Fallback {
                    reason: BoardReaderFallbackReason::Unextractable,
                    extracted_summary: None,
                };
            }
        }

        let snap = match self.service.fetch_and_extract_article_snapshot(&parsed).await {
            Ok(snap) => snap,
            Err(err) => {
                let reason = match err {
                    ArticleSnapshotError::Pdf => BoardReaderFallbackReason::Pdf,
                    ArticleSnapshotError::Binary | ArticleSnapshotError::Unextractable => {
                        BoardReaderFallbackReason::Unextractable
                    }
                    ArticleSnapshotError::BotChallenge { .. } => {
                        BoardReaderFallbackReason::BotChallenge
                    }
                    ArticleSnapshotError::Timeout | ArticleSnapshotError::FetchFailed(_) => {
                        BoardReaderFallbackReason::FetchFailed
                    }
                };
                return BoardReaderFetchOutcome::Fallback { reason, extracted_summary: None };
            }
        };
        let clean_title = snap.title.map(|t| t.trim().to_owned()).filter(|t| {
            !t.is_empty()
                && !roche_core::document_meta::is_placeholder_entry_title(t, Some(raw_url))
        });
        BoardReaderFetchOutcome::Extracted(BoardPromoteContent {
            title: clean_title,
            authors: snap.authors,
            published_at: snap.published_at,
            release_year: snap.release_year,
            summary: snap.summary,
            content_html: Some(snap.content_html),
            thumbnail_url: snap.thumbnail_url,
        })
    }

    async fn fetch_arxiv_reader_snapshot(&self, arxiv_id: &str) -> BoardReaderFetchOutcome {
        let (atom_record, html5_snap) = tokio::join!(
            async {
                tokio::time::timeout(
                    Duration::from_secs(10),
                    fetch_arxiv_atom_record(arxiv_id, &self.service.fetcher),
                )
                .await
                .ok()
                .flatten()
            },
            async {
                tokio::time::timeout(
                    Duration::from_secs(12),
                    fetch_arxiv_html5_snapshot(arxiv_id, &self.service.fetcher),
                )
                .await
                .ok()
                .flatten()
            },
        );

        if let Some(snap) = html5_snap {
            let meta = atom_record.as_ref().map(|r| &r.metadata);
            let clean_title = meta
                .and_then(|m| m.title.as_deref())
                .or(snap.title.as_deref())
                .map(str::trim)
                .filter(|t| {
                    !t.is_empty() && !roche_core::document_meta::is_placeholder_entry_title(t, None)
                })
                .map(ToOwned::to_owned);
            let authors = match meta {
                Some(m) if !m.authors.is_empty() => m.authors.clone(),
                _ => snap.authors,
            };
            return BoardReaderFetchOutcome::Extracted(BoardPromoteContent {
                title: clean_title,
                authors,
                published_at: meta.and_then(|m| m.published_at).or(snap.published_at),
                release_year: meta.and_then(|m| m.release_year).or(snap.release_year),
                summary: meta.and_then(|m| m.summary.clone()).or(snap.summary),
                content_html: Some(snap.content_html),
                thumbnail_url: None,
            });
        }

        let extracted_summary =
            atom_record.map(|r| r.raw_summary.trim().to_owned()).filter(|s| !s.is_empty());
        BoardReaderFetchOutcome::Fallback {
            reason: BoardReaderFallbackReason::Paper,
            extracted_summary,
        }
    }

    async fn enrich_promoted_entry_in_background(
        service: &RocheService,
        entry_id: &str,
        item_url: &Url,
        content_type: ContentType,
        needs_html: bool,
        run_media_ingest: bool,
        skip_arxiv_atom: bool,
    ) {
        let detected_arxiv_id = extract_arxiv_id(item_url.as_str());
        let arxiv_id = (!skip_arxiv_atom).then_some(detected_arxiv_id.as_deref()).flatten();
        let is_youtube_video =
            content_type == ContentType::Video && extract_youtube_video_id(item_url).is_some();
        let html_policy = if detected_arxiv_id.is_some() {
            HtmlEnrichPolicy::Skip
        } else if needs_html {
            HtmlEnrichPolicy::FullSnapshot
        } else if is_youtube_video {
            HtmlEnrichPolicy::VideoMetadata
        } else if !matches!(content_type, ContentType::Pdf | ContentType::Audio) {
            HtmlEnrichPolicy::MetadataOnly
        } else {
            HtmlEnrichPolicy::Skip
        };

        enrich_saved_item_in_background(
            service,
            SavedItemBackgroundEnrichSpec {
                item_id: entry_id,
                item_url,
                content_type,
                arxiv_id,
                html_policy,
                lookup_doi_via_enricher: false,
                run_media_ingest,
            },
        )
        .await;
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };

    use roche_core::boards::HackerNewsSection;

    use super::*;
    use crate::{
        config::Config,
        db::Db,
        domain::FeedType,
        ingest::{FeedFetcher, HackerNewsAdapter},
    };

    #[derive(Clone, Default)]
    struct MockHnServiceFetcher {
        html_calls: Arc<AtomicUsize>,
    }

    impl FeedFetcher for MockHnServiceFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let s = url.as_str().to_owned();
            async move {
                if s == HackerNewsSection::Top.api_stories_url() {
                    Ok("[101, 102, 103, 104, 105, 106, 107, 108]".to_owned())
                } else if s.ends_with("/item/101.json") {
                    Ok(r#"{"id":101,"type":"story","title":"Deep Dive Article","url":"https://example.com/deep-article","by":"alice","score":300,"descendants":80,"time":1732300000}"#.to_owned())
                } else if s.ends_with("/item/102.json") {
                    // Deleted item — must be skipped with contiguous rank assignment
                    Ok(r#"{"id":102,"type":"story","title":"Deleted","deleted":true}"#.to_owned())
                } else if s.ends_with("/item/103.json") {
                    // SSRF target URL — must be skipped
                    Ok(r#"{"id":103,"type":"story","title":"Internal Admin","url":"http://127.0.0.1/admin","by":"mallory"}"#.to_owned())
                } else if s.ends_with("/item/104.json") {
                    // Ask HN self-post with script tag that must be sanitized
                    Ok(r#"{"id":104,"type":"story","title":"Ask HN: Favorite Rust crates?","text":"<p>Share your <b>favorites</b></p><script>alert(1)</script>","by":"bob","score":150,"descendants":64,"time":1732300200}"#.to_owned())
                } else if s.ends_with("/item/105.json") {
                    // Unextractable / empty HTML URL
                    Ok(r#"{"id":105,"type":"story","title":"Opaque App","url":"https://example.com/empty-app","by":"carol","score":90,"descendants":12,"time":1732300300}"#.to_owned())
                } else if s.ends_with("/item/106.json") {
                    Ok(r#"{"id":106,"type":"story","title":"Story Four","url":"https://example.com/story-4","by":"dave","score":75,"descendants":9,"time":1732300400}"#.to_owned())
                } else if s.ends_with("/item/107.json") {
                    Ok(r#"{"id":107,"type":"story","title":"Story Five","url":"https://example.com/story-5","by":"eve","score":60,"descendants":5,"time":1732300500}"#.to_owned())
                } else if s.ends_with("/item/108.json") {
                    Ok(r#"{"id":108,"type":"story","title":"Lazy Page Story","url":"https://example.com/lazy-story","by":"frank","score":45,"descendants":3,"time":1732300600}"#.to_owned())
                } else if s == "https://example.com/rss.xml" {
                    Ok(r#"<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Feed</title><item><title>RSS Item</title><link>https://example.com/rss-1</link></item></channel></rss>"#.to_owned())
                } else {
                    Err(anyhow::anyhow!("unexpected fetch_feed url: {s}"))
                }
            }
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let calls = Arc::clone(&self.html_calls);
            let s = url.as_str().to_owned();
            async move {
                calls.fetch_add(1, Ordering::SeqCst);
                if s == "https://example.com/deep-article" {
                    Ok(Some(
                        r#"<html><head><title>Deep Dive</title><meta name="description" content="Concise summary"/></head><body><article><script>evil()</script><p>Extracted full body text.</p></article></body></html>"#
                            .to_owned(),
                    ))
                } else {
                    Ok(None)
                }
            }
        }
    }

    #[test]
    fn test_board_reader_cache_lru_eviction_at_capacity_64() {
        let cache = BoardReaderCache::new();
        let make_snap = |idx: usize| BoardPromoteContent {
            title: None,
            authors: Vec::new(),
            published_at: None,
            release_year: None,
            summary: Some(format!("sum-{idx}")),
            content_html: Some(format!("<p>{idx}</p>")),
            thumbnail_url: None,
        };

        for i in 0..BOARD_READER_CACHE_CAPACITY {
            cache.insert(format!("https://example.com/{i}"), make_snap(i));
        }
        assert_eq!(cache.len(), BOARD_READER_CACHE_CAPACITY);

        // Touch entry 0 so entry 1 becomes least-recently-used.
        assert!(cache.get("https://example.com/0").is_some());

        cache.insert("https://example.com/64".to_owned(), make_snap(64));
        assert_eq!(cache.len(), BOARD_READER_CACHE_CAPACITY);
        assert!(cache.get("https://example.com/0").is_some(), "MRU entry 0 must survive");
        assert!(cache.get("https://example.com/1").is_none(), "LRU entry 1 must be evicted");
        assert!(cache.get("https://example.com/64").is_some(), "new entry 64 must be present");
    }

    #[tokio::test]
    async fn test_hn_adapter_snapshot_lazy_page_single_item_ask_hn_and_ssrf_skip() {
        let fetcher = MockHnServiceFetcher::default();
        let adapter = HackerNewsAdapter::new(HackerNewsSection::Top);

        let snap = adapter.fetch_snapshot(&fetcher, 3).await.unwrap();
        assert_eq!(snap.items.len(), 3);
        let ids: Vec<&str> = snap.items.iter().map(|i| i.external_id.as_str()).collect();
        // 102 (deleted) and 103 (SSRF 127.0.0.1) are skipped; ranks stay contiguous 1..=3.
        assert_eq!(ids, vec!["101", "104", "105"]);
        let ranks: Vec<i64> = snap.items.iter().map(|i| i.rank).collect();
        assert_eq!(ranks, vec![1, 2, 3]);

        // Ask HN self-post sanitized (no <script>) and falls back to discussion_url.
        let ask = &snap.items[1];
        assert_eq!(ask.url, "https://news.ycombinator.com/item?id=104");
        assert_eq!(ask.discussion_url.as_deref(), Some("https://news.ycombinator.com/item?id=104"));
        let self_html = ask.self_text_html.as_deref().unwrap();
        assert!(self_html.contains("favorites"));
        assert!(!self_html.contains("<script>"));
        assert!(ask.summary.as_deref().unwrap().contains("Share your favorites"));

        // Lazy page beyond offset 5 fetches remaining live stories without DB persistence.
        let page = adapter.fetch_page(&fetcher, 5, 2).await.unwrap();
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[0].external_id, "106");
        assert_eq!(page.items[1].external_id, "107");
        assert!(page.has_more);
        assert_eq!(page.next_offset, Some(7));

        // Verify next_offset advances past skipped deleted/SSRF items (102, 103) so pages never overlap.
        let page_from_0 = adapter.fetch_page(&fetcher, 0, 2).await.unwrap();
        assert_eq!(page_from_0.items.len(), 2);
        assert_eq!(page_from_0.items[0].external_id, "101");
        assert_eq!(page_from_0.items[1].external_id, "104");
        assert!(page_from_0.has_more);
        assert_eq!(
            page_from_0.next_offset,
            Some(4),
            "next_offset must skip past deleted/SSRF items at indices 1 and 2"
        );
        let page_next = adapter.fetch_page(&fetcher, 4, 2).await.unwrap();
        assert_eq!(page_next.items[0].external_id, "105");
        assert_eq!(page_next.items[1].external_id, "106");

        // Single-item fallback fetches an arbitrary item ID cleanly.
        let single = adapter.fetch_single_item(&fetcher, "108").await.unwrap().unwrap();
        assert_eq!(single.title, "Lazy Page Story");
        assert_eq!(single.url, "https://example.com/lazy-story");
    }

    #[tokio::test]
    async fn test_board_service_reader_cache_dismiss_backfill_promote_and_refresh_all_sources() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let fetcher = MockHnServiceFetcher::default();
        let html_calls = Arc::clone(&fetcher.html_calls);
        let service = RocheService::new(db.clone(), fetcher, Config::default());

        // Create board via HN URL auto-detection -> auto-polls immediately.
        let board = service
            .boards()
            .create(CreateBoardInput {
                url: Some("https://news.ycombinator.com/".to_owned()),
                ..CreateBoardInput::default()
            })
            .await
            .unwrap();
        assert_eq!(board.item_count, 6);

        // Open reader on Ask HN self-post: uses self_text_html, marks seen, 0 HTML fetches, 0 entries.
        let ask_reader = service.boards().open_reader(&board.id, "104").await.unwrap();
        assert!(ask_reader.item.is_seen);
        assert!(ask_reader.fallback_reason.is_none());
        assert!(ask_reader.content_html.as_deref().unwrap().contains("favorites"));
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);
        assert!(db.items().list(None, None, None).await.unwrap().is_empty());

        // Open reader on external article: extracts HTML once, second call hits in-memory cache.
        let ext_reader_1 = service.boards().open_reader(&board.id, "101").await.unwrap();
        assert!(ext_reader_1.fallback_reason.is_none());
        let body = ext_reader_1.content_html.as_deref().unwrap();
        assert!(body.contains("Extracted full body text."));
        assert!(!body.contains("evil()"));
        assert_eq!(html_calls.load(Ordering::SeqCst), 1);

        let ext_reader_2 = service.boards().open_reader(&board.id, "101").await.unwrap();
        assert!(ext_reader_2.fallback_reason.is_none());
        assert_eq!(html_calls.load(Ordering::SeqCst), 1);
        assert!(db.items().list(None, None, None).await.unwrap().is_empty());

        // Unextractable URL returns graceful None content_html fallback AND is NOT cached.
        let empty_reader_1 = service.boards().open_reader(&board.id, "105").await.unwrap();
        assert!(empty_reader_1.content_html.is_none());
        assert_eq!(empty_reader_1.fallback_reason, Some(BoardReaderFallbackReason::Unextractable));
        assert!(empty_reader_1.item.is_seen);
        assert_eq!(html_calls.load(Ordering::SeqCst), 2);
        let empty_reader_2 = service.boards().open_reader(&board.id, "105").await.unwrap();
        assert!(empty_reader_2.content_html.is_none());
        assert_eq!(html_calls.load(Ordering::SeqCst), 3);

        // Dismiss item 101 with backfill_offset = 1 -> returns next visible item (rank #3 -> 105).
        let dismissed = service.boards().dismiss(&board.id, "101", Some(1), None).await.unwrap();
        assert_eq!(dismissed.external_id, "101");
        assert_eq!(
            dismissed.replacement_item.as_ref().map(|v| v.external_id.as_str()),
            Some("105")
        );

        // Undismiss restores 101 at rank #1.
        let undismissed = service.boards().undismiss(&board.id, "101", None).await.unwrap();
        assert!(undismissed.dismissed_at.is_none());

        // Promote cached item 101 to Queue: reuses cached HTML without refetching, inbox_state='none'.
        let calls_before_promote = html_calls.load(Ordering::SeqCst);
        let promoted =
            service.boards().promote(&board.id, "101", BoardPromoteAction::Queue).await.unwrap();
        assert!(
            promoted.item.content_html.as_deref().unwrap().contains("Extracted full body text.")
        );
        assert_eq!(promoted.item.discussions.len(), 1);
        assert_eq!(promoted.item.discussions[0].external_id.as_deref(), Some("101"));
        assert!(promoted.board_item.as_ref().unwrap().in_want_to_read);
        let inbox_state: String =
            sqlx::query_scalar("SELECT inbox_state FROM entry_state WHERE entry_id = ?")
                .bind(&promoted.entry_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(inbox_state, "none", "promoted board entry must keep inbox_state='none'");
        assert_eq!(html_calls.load(Ordering::SeqCst), calls_before_promote);

        // Unified masthead refresh covers both active feeds and active boards.
        let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
        db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();
        let outcome = service.refresh_all_sources_in_background().await.unwrap();
        assert_eq!(outcome.feeds, 1);
        assert_eq!(outcome.boards, 1);
        assert_eq!(outcome.total, 2);
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_board_reader_edge_cases_bodyless_ask_arxiv_fallbacks_and_unfinish_no_requeue() {
        #[derive(Clone, Default)]
        struct EdgeCaseFetcher {
            html_calls: Arc<AtomicUsize>,
            arxiv_calls: Arc<AtomicUsize>,
        }

        impl FeedFetcher for EdgeCaseFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                let arxiv_calls = Arc::clone(&self.arxiv_calls);
                async move {
                    if s == HackerNewsSection::Ask.api_stories_url() {
                        Ok("[501, 502, 503, 504, 505, 506, 507, 508]".to_owned())
                    } else if s.ends_with("/item/501.json") {
                        // Body-less Ask HN self-post (no url, no text)
                        Ok(r#"{"id":501,"type":"story","title":"Ask HN: Best books of 2026?","by":"alice","score":88,"descendants":40,"time":1732300000}"#.to_owned())
                    } else if s.ends_with("/item/502.json") {
                        // arXiv paper without official HTML5
                        Ok(r#"{"id":502,"type":"story","title":"Attention Paper","url":"https://arxiv.org/abs/2401.12345","by":"bob","score":210,"descendants":55,"time":1732300100}"#.to_owned())
                    } else if s.ends_with("/item/503.json") {
                        // Direct PDF
                        Ok(r#"{"id":503,"type":"story","title":"Spec PDF","url":"https://example.com/spec.pdf","by":"carol","score":50,"descendants":4,"time":1732300200}"#.to_owned())
                    } else if s.ends_with("/item/504.json") {
                        // YouTube video
                        Ok(r#"{"id":504,"type":"story","title":"Talk Video","url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ","by":"dave","score":70,"descendants":12,"time":1732300300}"#.to_owned())
                    } else if s.ends_with("/item/505.json") {
                        // Article whose upstream HTML fetch fails (500 / timeout)
                        Ok(r#"{"id":505,"type":"story","title":"Broken Site","url":"https://example.com/error-500","by":"eve","score":40,"descendants":3,"time":1732300400}"#.to_owned())
                    } else if s.ends_with("/item/506.json") {
                        // Article whose HTML extracts empty
                        Ok(r#"{"id":506,"type":"story","title":"Blank Page","url":"https://example.com/blank-page","by":"frank","score":30,"descendants":2,"time":1732300500}"#.to_owned())
                    } else if s.ends_with("/item/507.json") {
                        // Article blocked by a Cloudflare anti-bot challenge
                        Ok(r#"{"id":507,"type":"story","title":"Challenge Page","url":"https://example.com/cf-challenge","by":"grace","score":25,"descendants":1,"time":1732300600}"#.to_owned())
                    } else if s.ends_with("/item/508.json") {
                        // arXiv paper WITH official HTML5+MathML
                        Ok(r#"{"id":508,"type":"story","title":"Riemann-8K","url":"https://arxiv.org/abs/2612.32252","by":"heidi","score":320,"descendants":90,"time":1732300700}"#.to_owned())
                    } else if s == "https://export.arxiv.org/api/query?id_list=2401.12345" {
                        arxiv_calls.fetch_add(1, Ordering::SeqCst);
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>ArXiv Query</title>
                          <entry>
                            <id>http://arxiv.org/abs/2401.12345v1</id>
                            <title>Attention Paper</title>
                            <summary>We show x &lt; y &amp; z &gt; 0 in transformers.

Second paragraph of the abstract.</summary>
                            <author><name>Ada Lovelace</name></author>
                            <author><name>Alan Turing</name></author>
                            <link rel="alternate" href="https://arxiv.org/abs/2401.12345"/>
                          </entry>
                        </feed>"#
                            .to_owned())
                    } else if s == "https://arxiv.org/html/2401.12345" {
                        Ok("<html><head><title>No HTML for 2401.12345</title></head><body>HTML is not available for this paper.</body></html>".to_owned())
                    } else if s == "https://export.arxiv.org/api/query?id_list=2612.32252" {
                        arxiv_calls.fetch_add(1, Ordering::SeqCst);
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>ArXiv Query</title>
                          <entry>
                            <id>http://arxiv.org/abs/2612.32252v1</id>
                            <title>Riemann-8K: Mining a Formalization</title>
                            <summary>We construct Riemann-8K from a Lean library of formal proofs and evaluate open-weight theorem provers.</summary>
                            <author><name>Ada Lovelace</name></author>
                            <link rel="alternate" href="https://arxiv.org/abs/2612.32252"/>
                          </entry>
                        </feed>"#
                            .to_owned())
                    } else if s == "https://arxiv.org/html/2612.32252" {
                        Ok(concat!(
                            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"><title>Riemann-8K</title></head><body>"#,
                            r#"<article class="ltx_document"><h1>Riemann-8K: Mining a Formalization</h1>"#,
                            r#"<section><h2>1 Introduction</h2>"#,
                            r#"<p>We introduce Riemann-8K, a formal reasoning dataset of thousands of verified Lean proof steps extracted from an entire formalization library and evaluated across multiple public mathematical benchmarks.</p>"#,
                            r#"<p>Models trained on these verified demonstrations outperform multi-attempt baselines across every evaluation suite with clean <math><mi>α</mi><mo>&gt;</mo><mn>0</mn></math> scaling.</p>"#,
                            r#"</section></article></body></html>"#,
                        ).to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected feed url: {s}"))
                    }
                }
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let calls = Arc::clone(&self.html_calls);
                let s = url.as_str().to_owned();
                async move {
                    calls.fetch_add(1, Ordering::SeqCst);
                    if s == "https://example.com/error-500" {
                        Err(anyhow::anyhow!("Upstream server returned HTTP 500"))
                    } else if s == "https://example.com/cf-challenge" {
                        Err(crate::content::HttpFetchError::BotChallenge {
                            status: reqwest::StatusCode::FORBIDDEN,
                            provider: Some("Cloudflare".to_owned()),
                        }
                        .into())
                    } else if s == "https://example.com/blank-page" {
                        Ok(Some(
                            "<html><body><script>onlyScript()</script></body></html>".to_owned(),
                        ))
                    } else {
                        Err(anyhow::anyhow!("fetch_html should not be called for {s}"))
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let fetcher = EdgeCaseFetcher::default();
        let html_calls = Arc::clone(&fetcher.html_calls);
        let arxiv_calls = Arc::clone(&fetcher.arxiv_calls);
        let service = RocheService::new(db.clone(), fetcher, Config::default());

        let board = service
            .boards()
            .create(CreateBoardInput {
                section: Some("ask".to_owned()),
                ..CreateBoardInput::default()
            })
            .await
            .unwrap();
        assert_eq!(board.item_count, 8);

        // 1. Body-less Ask HN must return SelfPostEmpty with ZERO HTTP calls to news.ycombinator.com.
        let bodyless = service.boards().open_reader(&board.id, "501").await.unwrap();
        assert!(bodyless.content_html.is_none());
        assert_eq!(bodyless.fallback_reason, Some(BoardReaderFallbackReason::SelfPostEmpty));
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        // 2a. arXiv paper WITHOUT official HTML5 returns Paper fallback + full abstract summary
        //     (NEVER stuffing the abstract into content_html where auto-finish would fire).
        let paper = service.boards().open_reader(&board.id, "502").await.unwrap();
        assert_eq!(paper.fallback_reason, Some(BoardReaderFallbackReason::Paper));
        assert!(paper.content_html.is_none());
        let paper_abstract = paper.extracted_summary.as_deref().unwrap();
        assert!(paper_abstract.contains("x < y & z > 0"));
        assert!(paper_abstract.contains("Second paragraph of the abstract."));
        assert_eq!(arxiv_calls.load(Ordering::SeqCst), 1);
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        // 2b. arXiv paper WITH official HTML5+MathML returns full paper HTML & caches it.
        let html5_paper = service.boards().open_reader(&board.id, "508").await.unwrap();
        assert!(html5_paper.fallback_reason.is_none());
        let html5_body = html5_paper.content_html.as_deref().unwrap();
        assert!(html5_body.contains("1 Introduction"));
        assert!(html5_body.contains("<math>"));
        assert_eq!(arxiv_calls.load(Ordering::SeqCst), 2);
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        let html5_cached = service.boards().open_reader(&board.id, "508").await.unwrap();
        assert!(html5_cached.content_html.is_some());
        assert_eq!(arxiv_calls.load(Ordering::SeqCst), 2);

        // 3. PDF, Video, FetchFailed, and Unextractable return accurate fallback reasons & never cache.
        let pdf = service.boards().open_reader(&board.id, "503").await.unwrap();
        assert!(pdf.content_html.is_none());
        assert_eq!(pdf.fallback_reason, Some(BoardReaderFallbackReason::Pdf));
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        let video = service.boards().open_reader(&board.id, "504").await.unwrap();
        assert!(video.content_html.is_none());
        assert_eq!(video.fallback_reason, Some(BoardReaderFallbackReason::Video));
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        let failed = service.boards().open_reader(&board.id, "505").await.unwrap();
        assert!(failed.content_html.is_none());
        assert_eq!(failed.fallback_reason, Some(BoardReaderFallbackReason::FetchFailed));
        assert_eq!(html_calls.load(Ordering::SeqCst), 1);
        let failed_retry = service.boards().open_reader(&board.id, "505").await.unwrap();
        assert_eq!(failed_retry.fallback_reason, Some(BoardReaderFallbackReason::FetchFailed));
        assert_eq!(html_calls.load(Ordering::SeqCst), 2);

        let blank = service.boards().open_reader(&board.id, "506").await.unwrap();
        assert!(blank.content_html.is_none());
        assert_eq!(blank.fallback_reason, Some(BoardReaderFallbackReason::Unextractable));
        assert_eq!(html_calls.load(Ordering::SeqCst), 3);
        let blank_retry = service.boards().open_reader(&board.id, "506").await.unwrap();
        assert_eq!(blank_retry.fallback_reason, Some(BoardReaderFallbackReason::Unextractable));
        assert_eq!(html_calls.load(Ordering::SeqCst), 4);

        let challenged = service.boards().open_reader(&board.id, "507").await.unwrap();
        assert!(challenged.content_html.is_none());
        assert_eq!(challenged.fallback_reason, Some(BoardReaderFallbackReason::BotChallenge));
        assert_eq!(html_calls.load(Ordering::SeqCst), 5);

        // 4. Promote(Finish) followed by unfinish_board_entry clears consumed log & read_at
        //    WITHOUT adding the board entry to Want to Read Queue.
        let finished = service
            .boards()
            .promote(&board.id, "502", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();
        assert!(finished.board_item.as_ref().unwrap().is_finished);
        assert!(!finished.board_item.as_ref().unwrap().in_want_to_read);

        service.boards().unfinish_board_entry(&finished.entry_id).await.unwrap();

        let after_unfinish = db.items().get(&finished.entry_id).await.unwrap().unwrap();
        assert!(!after_unfinish.is_finished);
        assert!(after_unfinish.read_at.is_none());
        assert!((after_unfinish.read_progress - 0.0).abs() < f64::EPSILON);
        assert!(
            !after_unfinish.in_want_to_read,
            "unfinish_board_entry must NOT forcibly insert promoted board story into Want to Read"
        );
        assert_eq!(after_unfinish.inbox_state, crate::domain::InboxState::None);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn test_concurrent_board_dismisses_at_same_offset_return_distinct_backfills() {
        struct TempDirGuard(std::path::PathBuf);
        impl Drop for TempDirGuard {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }

        let temp_dir = std::env::temp_dir()
            .join(format!("roche-boards-dismiss-test-{}", uuid::Uuid::new_v4()));
        tokio::fs::create_dir_all(&temp_dir).await.unwrap();
        let _cleanup = TempDirGuard(temp_dir.clone());
        let db_path = temp_dir.join("boards_concurrent_dismiss.db");
        let db = Db::connect(&db_path).await.unwrap();
        let service =
            RocheService::new(db.clone(), MockHnServiceFetcher::default(), Config::default());

        assert!(matches!(
            service.boards().dismiss("missing-board", "40003", Some(29), None).await,
            Err(AppError::NotFound(_))
        ));

        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db
            .boards()
            .create(&spec, Some("Hacker News"), Some(BoardOrderMode::Ranked), 30)
            .await
            .unwrap();
        assert!(matches!(
            service.boards().dismiss(&board.id, "   ", Some(29), None).await,
            Err(AppError::BadRequest(_))
        ));

        let batch = crate::db::BoardPollBatch {
            items: (1..=32)
                .map(|rank| crate::db::BoardPollCandidate {
                    external_id: (40000 + rank).to_string(),
                    rank,
                    title: format!("Story #{rank}"),
                    url: format!("https://stories.example.org/post-{rank}"),
                    discussion_url: Some(format!(
                        "https://news.ycombinator.com/item?id={}",
                        40000 + rank
                    )),
                    author: Some("builder".to_owned()),
                    domain: Some("stories.example.org".to_owned()),
                    published_at: None,
                    score: Some(200 - rank),
                    comment_count: Some(rank),
                    summary: None,
                    self_text_html: None,
                    metadata_json: "{}".to_owned(),
                })
                .collect(),
        };
        db.boards().record_poll_batch(&board.id, &batch).await.unwrap();

        for _ in 0..10 {
            let barrier = Arc::new(tokio::sync::Barrier::new(2));
            let s1 = service.clone();
            let s2 = service.clone();
            let b1 = board.id.clone();
            let b2 = board.id.clone();
            let bar1 = Arc::clone(&barrier);
            let bar2 = Arc::clone(&barrier);
            let h1 = tokio::spawn(async move {
                bar1.wait().await;
                s1.boards().dismiss(&b1, "40003", Some(29), None).await
            });
            let h2 = tokio::spawn(async move {
                bar2.wait().await;
                s2.boards().dismiss(&b2, "40004", Some(29), None).await
            });
            let (r1, r2) = tokio::join!(h1, h2);
            let out1 = r1.unwrap().unwrap();
            let out2 = r2.unwrap().unwrap();

            let mut replacements = vec![
                out1.replacement_item.expect("first dismiss must backfill").external_id,
                out2.replacement_item.expect("second dismiss must backfill").external_id,
            ];
            replacements.sort();
            assert_eq!(replacements, vec!["40031", "40032"]);

            service.boards().undismiss(&board.id, "40003", None).await.unwrap();
            service.boards().undismiss(&board.id, "40004", None).await.unwrap();
        }

        db.pool().close().await;
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_finish_uncached_board_items_enriches_and_matches_diary_attribution() {
        #[derive(Clone, Default)]
        struct FinishEnrichFetcher {
            html_calls: Arc<AtomicUsize>,
            arxiv_calls: Arc<AtomicUsize>,
        }

        impl FeedFetcher for FinishEnrichFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                let arxiv_calls = Arc::clone(&self.arxiv_calls);
                async move {
                    if s == HackerNewsSection::Top.api_stories_url() {
                        Ok("[701, 702]".to_owned())
                    } else if s.ends_with("/item/701.json") {
                        Ok(r#"{"id":701,"type":"story","title":"HN Essay Submission","url":"https://blog.example.org/essay","by":"pg","score":250,"descendants":90,"time":1735689600}"#.to_owned())
                    } else if s.ends_with("/item/702.json") {
                        Ok(r#"{"id":702,"type":"story","title":"HN Paper Submission","url":"https://arxiv.org/abs/2402.54321","by":"bob","score":180,"descendants":30,"time":1735689600}"#.to_owned())
                    } else if s == "https://export.arxiv.org/api/query?id_list=2402.54321" {
                        arxiv_calls.fetch_add(1, Ordering::SeqCst);
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>ArXiv Query</title>
                          <entry>
                            <id>http://arxiv.org/abs/2402.54321v1</id>
                            <title>Deterministic Consensus Revisited</title>
                            <published>2024-02-10T00:00:00Z</published>
                            <summary>We revisit consensus under partial synchrony.</summary>
                            <author><name>Ada Lovelace</name></author>
                            <author><name>Alan Turing</name></author>
                            <link rel="alternate" href="https://arxiv.org/abs/2402.54321"/>
                          </entry>
                        </feed>"#
                            .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected feed url: {s}"))
                    }
                }
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let calls = Arc::clone(&self.html_calls);
                let s = url.as_str().to_owned();
                async move {
                    calls.fetch_add(1, Ordering::SeqCst);
                    if s == "https://blog.example.org/essay" {
                        Ok(Some(
                            r#"<html><head>
                                <title>Systems Thinking in Practice</title>
                                <meta name="author" content="Jane Doe"/>
                                <meta name="author" content="John Smith"/>
                                <meta property="article:published_time" content="2023-08-14T00:00:00Z"/>
                                <meta name="description" content="A deep essay on systems thinking."/>
                            </head><body><article><p>Real essay body text.</p></article></body></html>"#
                                .to_owned(),
                        ))
                    } else {
                        Ok(None)
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let fetcher = FinishEnrichFetcher::default();
        let html_calls = Arc::clone(&fetcher.html_calls);
        let arxiv_calls = Arc::clone(&fetcher.arxiv_calls);
        let service = RocheService::new(db.clone(), fetcher, Config::default());

        let board = service
            .boards()
            .create(CreateBoardInput {
                url: Some("https://news.ycombinator.com/".to_owned()),
                ..CreateBoardInput::default()
            })
            .await
            .unwrap();
        assert_eq!(board.item_count, 2);

        // Finish both uncached items directly from the board list (without opening reader first).
        let fin_article = service
            .boards()
            .promote(&board.id, "701", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();
        let fin_paper = service
            .boards()
            .promote(&board.id, "702", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();

        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);
        assert_eq!(
            html_calls.load(Ordering::SeqCst),
            1,
            "uncached article must enrich HTML on Finish"
        );
        assert_eq!(
            arxiv_calls.load(Ordering::SeqCst),
            1,
            "uncached arXiv paper must enrich via Atom API on Finish"
        );

        // Both entries remain finished and appear in Diary with real article/paper authors & years
        // (NEVER attributed to HN submitters "pg" or "bob").
        let diary = db
            .catalog()
            .list_diary(crate::db::DiaryQuery {
                status: Some(crate::domain::ConsumptionStatus::Consumed),
                limit: 10,
                ..crate::db::DiaryQuery::default()
            })
            .await
            .unwrap();
        let diary_article = diary.iter().find(|d| d.entry.id == fin_article.entry_id).unwrap();
        assert_eq!(diary_article.entry.creators, vec!["Jane Doe", "John Smith"]);
        assert_eq!(diary_article.entry.release_year, Some(2023));
        assert_eq!(
            diary_article.entry.summary.as_deref(),
            Some("A deep essay on systems thinking.")
        );
        let refreshed_article = db.items().get(&fin_article.entry_id).await.unwrap().unwrap();
        assert!(refreshed_article.is_finished);
        assert!(
            refreshed_article.content_html.as_deref().unwrap().contains("Real essay body text.")
        );

        let diary_paper = diary.iter().find(|d| d.entry.id == fin_paper.entry_id).unwrap();
        assert_eq!(diary_paper.entry.creators, vec!["Ada Lovelace", "Alan Turing"]);
        assert_eq!(diary_paper.entry.release_year, Some(2024));
        let refreshed_paper = db.items().get(&fin_paper.entry_id).await.unwrap().unwrap();
        assert!(refreshed_paper.is_finished);
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_finish_uncached_video_metadata_only_and_existing_entry_cached_backfill() {
        #[derive(Clone, Default)]
        struct VideoAndExistingFetcher {
            html_calls: Arc<AtomicUsize>,
            arxiv_calls: Arc<AtomicUsize>,
        }

        impl FeedFetcher for VideoAndExistingFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                let arxiv_calls = Arc::clone(&self.arxiv_calls);
                async move {
                    if s == HackerNewsSection::Top.api_stories_url() {
                        Ok("[801, 802, 803, 804, 805]".to_owned())
                    } else if s.ends_with("/item/801.json") {
                        Ok(r#"{"id":801,"type":"story","title":"HN Video Talk","url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ","by":"dave","score":120,"descendants":25,"time":1735689600}"#.to_owned())
                    } else if s.ends_with("/item/802.json") {
                        Ok(r#"{"id":802,"type":"story","title":"Backfill Story","url":"https://blog.example.org/backfill-story","by":"eve","score":95,"descendants":14,"time":1735689600}"#.to_owned())
                    } else if s.ends_with("/item/803.json") {
                        Ok(r#"{"id":803,"type":"story","title":"Preserve Authors Story","url":"https://blog.example.org/preserve-story","by":"frank","score":80,"descendants":11,"time":1735689600}"#.to_owned())
                    } else if s.ends_with("/item/804.json") {
                        Ok(r#"{"id":804,"type":"story","title":"Podcast Audio","url":"https://media.example.org/episode-1.mp3","by":"grace","score":60,"descendants":5,"time":1735689600}"#.to_owned())
                    } else if s.ends_with("/item/805.json") {
                        Ok(r#"{"id":805,"type":"story","title":"Cached ArXiv Paper","url":"https://arxiv.org/abs/2403.11111","by":"heidi","score":150,"descendants":20,"time":1735689600}"#.to_owned())
                    } else if s == "https://export.arxiv.org/api/query?id_list=2403.11111" {
                        arxiv_calls.fetch_add(1, Ordering::SeqCst);
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>ArXiv Query</title>
                          <entry>
                            <id>http://arxiv.org/abs/2403.11111v1</id>
                            <title>Cached ArXiv Paper</title>
                            <published>2024-03-01T00:00:00Z</published>
                            <summary>Abstract for cached arXiv paper.</summary>
                            <author><name>Barbara Liskov</name></author>
                            <link rel="alternate" href="https://arxiv.org/abs/2403.11111"/>
                          </entry>
                        </feed>"#
                            .to_owned())
                    } else if s == "https://arxiv.org/html/2403.11111" {
                        arxiv_calls.fetch_add(1, Ordering::SeqCst);
                        Ok(concat!(
                            r#"<!doctype html><html><head><base href="/html/2403.11111v1/"></head><body>"#,
                            r#"<article class="ltx_document"><h1>Cached ArXiv Paper</h1><section><h2>1 Introduction</h2>"#,
                            r#"<p>Full official HTML5 body for the cached arXiv paper covering distributed consensus, replication safety invariants, and viewstamp recovery protocols in detail across realistic cluster failures.</p>"#,
                            r#"<p>Additional sections evaluate throughput, tail latency, and state machine reconfiguration overhead under network partitions and asymmetric packet loss.</p>"#,
                            r#"</section></article></body></html>"#,
                        )
                        .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected feed url: {s}"))
                    }
                }
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let calls = Arc::clone(&self.html_calls);
                let s = url.as_str().to_owned();
                async move {
                    calls.fetch_add(1, Ordering::SeqCst);
                    if s == "https://www.youtube.com/watch?v=dQw4w9WgXcQ" {
                        Ok(Some(
                            r#"<html><head>
                                <title>Rust Async Internals Talk</title>
                                <meta name="author" content="Systems Conf"/>
                                <meta property="article:published_time" content="2024-05-20T00:00:00Z"/>
                                <meta name="description" content="A deep dive into Rust async runtimes."/>
                            </head><body><article><p>Transcript body that must not be stored for MetadataOnly.</p></article></body></html>"#
                                .to_owned(),
                        ))
                    } else if s == "https://blog.example.org/backfill-story" {
                        Ok(Some(
                            r#"<html><head>
                                <title>Backfill Story</title>
                                <meta name="author" content="Grace Hopper"/>
                                <meta property="article:published_time" content="2022-04-15T00:00:00Z"/>
                                <meta name="description" content="Backfilled summary."/>
                            </head><body><article><p>Cached backfill article body.</p></article></body></html>"#
                                .to_owned(),
                        ))
                    } else if s == "https://blog.example.org/preserve-story" {
                        Ok(Some(
                            r#"<html><head>
                                <title>Preserve Authors Story</title>
                                <meta name="author" content="Different Cached Author"/>
                                <meta property="article:published_time" content="2025-07-01T00:00:00Z"/>
                                <meta name="description" content="Cached summary."/>
                            </head><body><article><p>Cached preserved article body.</p></article></body></html>"#
                                .to_owned(),
                        ))
                    } else {
                        Err(anyhow::anyhow!("fetch_html should not be called for {s}"))
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let fetcher = VideoAndExistingFetcher::default();
        let html_calls = Arc::clone(&fetcher.html_calls);
        let arxiv_calls = Arc::clone(&fetcher.arxiv_calls);
        let service = RocheService::new(db.clone(), fetcher, Config::default());

        // Pre-seed two existing catalog entries (no content_html yet so open_reader caches snapshots):
        // 1) Empty creators & release_year -> should be backfilled on Finish.
        let existing_empty = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(crate::domain::EntryKind::Article),
                title: "Backfill Story".to_owned(),
                url: Some("https://blog.example.org/backfill-story".to_owned()),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
        // 2) Existing author & release_year -> must NOT be clobbered by cached Board Reader snapshot.
        let existing_authored = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(crate::domain::EntryKind::Article),
                title: "Preserve Authors Story".to_owned(),
                url: Some("https://blog.example.org/preserve-story".to_owned()),
                creators: vec!["Original Author".to_owned()],
                release_year: Some(2019),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let board = service
            .boards()
            .create(CreateBoardInput {
                url: Some("https://news.ycombinator.com/".to_owned()),
                ..CreateBoardInput::default()
            })
            .await
            .unwrap();
        assert_eq!(board.item_count, 5);

        // 1. Uncached Video Finish: triggers MetadataOnly enrichment without downloading video or
        //    clearing read_at / read_progress / consumption_log.
        let fin_video = service
            .boards()
            .promote(
                &board.id,
                "801",
                BoardPromoteAction::Finish { notes: Some("Great talk".to_owned()) },
            )
            .await
            .unwrap();
        let initial_video_read_at = fin_video.item.read_at.expect("Finish must set read_at");

        // 2. Uncached Audio Finish: must NOT trigger an empty background fetch task.
        let _fin_audio = service
            .boards()
            .promote(&board.id, "804", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();

        // 3. Cached arXiv paper promoted to Queue (`had_cached_snapshot && should_run_media`):
        //    must NOT perform a second redundant arXiv Atom API or HTML5 fetch.
        let arxiv_reader = service.boards().open_reader(&board.id, "805").await.unwrap();
        assert!(arxiv_reader.content_html.as_deref().unwrap().contains("1 Introduction"));
        assert_eq!(arxiv_calls.load(Ordering::SeqCst), 2);
        let _queued_arxiv =
            service.boards().promote(&board.id, "805", BoardPromoteAction::Queue).await.unwrap();

        // 4. Open Board Reader on existing entries 802 and 803 to populate board_reader_cache,
        //    then Finish both to exercise `enrich_existing_promoted_entry_in_tx`.
        let r802 = service.boards().open_reader(&board.id, "802").await.unwrap();
        assert!(r802.content_html.as_deref().unwrap().contains("Cached backfill article body."));
        let r803 = service.boards().open_reader(&board.id, "803").await.unwrap();
        assert!(r803.content_html.as_deref().unwrap().contains("Cached preserved article body."));

        let fin_backfill = service
            .boards()
            .promote(&board.id, "802", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();
        assert_eq!(fin_backfill.entry_id, existing_empty.id);

        let fin_preserve = service
            .boards()
            .promote(&board.id, "803", BoardPromoteAction::Finish { notes: None })
            .await
            .unwrap();
        assert_eq!(fin_preserve.entry_id, existing_authored.id);

        assert!(service.shutdown_background_tasks(Duration::from_secs(5)).await);

        // Exactly 3 HTML fetches total: video 801 (MetadataOnly), reader 802, reader 803.
        // Audio 804 and cached arXiv 805 must NOT trigger any HTML fetch or extra arXiv Atom fetch.
        assert_eq!(html_calls.load(Ordering::SeqCst), 3);
        assert_eq!(
            arxiv_calls.load(Ordering::SeqCst),
            2,
            "cached arXiv Queue promote must not trigger redundant Atom API or HTML5 fetch"
        );

        // Verify uncached Video Finish enriched metadata while preserving completion state & no download.
        let video_item = db.items().get(&fin_video.entry_id).await.unwrap().unwrap();
        assert!(video_item.is_finished);
        assert_eq!(video_item.read_at, Some(initial_video_read_at));
        assert!((video_item.read_progress - 1.0).abs() < f64::EPSILON);
        assert!(
            db.media().list_for_item(&fin_video.entry_id).await.unwrap().is_empty(),
            "Video Finish must not download video"
        );
        let video_html = video_item
            .content_html
            .as_deref()
            .expect("VideoMetadata enrichment must persist formatted YouTube description HTML");
        assert!(
            video_html.contains("A deep dive into Rust async runtimes."),
            "Expected formatted description HTML, got: {video_html}"
        );
        assert!(
            !video_html.contains("Transcript body"),
            "VideoMetadata enrichment must not store full HTML page body on Video"
        );
        let video_detail =
            db.catalog().get_entry_detail(&fin_video.entry_id).await.unwrap().unwrap();
        assert_eq!(video_detail.entry.creators, vec!["Systems Conf"]);
        assert_eq!(video_detail.entry.release_year, Some(2024));
        assert_eq!(
            video_detail.entry.summary.as_deref(),
            Some("A deep dive into Rust async runtimes.")
        );
        assert_eq!(video_detail.log_history.len(), 1);
        assert_eq!(video_detail.log_history[0].status, crate::domain::ConsumptionStatus::Consumed);
        assert_eq!(video_detail.log_history[0].notes.as_deref(), Some("Great talk"));

        // Verify existing entry with empty creators/year got backfilled from cached Board Reader snapshot.
        let backfilled_detail =
            db.catalog().get_entry_detail(&existing_empty.id).await.unwrap().unwrap();
        assert_eq!(backfilled_detail.entry.creators, vec!["Grace Hopper"]);
        assert_eq!(backfilled_detail.entry.release_year, Some(2022));
        assert_eq!(backfilled_detail.entry.summary.as_deref(), Some("Backfilled summary."));
        assert!(fin_backfill.item.is_finished);
        assert!(
            fin_backfill
                .item
                .content_html
                .as_deref()
                .unwrap()
                .contains("Cached backfill article body.")
        );

        // Verify existing entry with existing author/year was NOT clobbered.
        let preserved_detail =
            db.catalog().get_entry_detail(&existing_authored.id).await.unwrap().unwrap();
        assert_eq!(preserved_detail.entry.creators, vec!["Original Author"]);
        assert_eq!(preserved_detail.entry.release_year, Some(2019));
        assert!(fin_preserve.item.is_finished);
        assert!(
            fin_preserve
                .item
                .content_html
                .as_deref()
                .unwrap()
                .contains("Cached preserved article body.")
        );
    }

    #[tokio::test]
    async fn test_open_reader_updates_item_thumbnail_and_shares_fragment_stripped_preview_cache() {
        struct FreshThumbFetcher;

        impl FeedFetcher for FreshThumbFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
            }

            fn fetch_html(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                std::future::ready(Ok(Some(
                    concat!(
                        "<html><head><title>Fresh</title>",
                        r#"<meta property="og:image" content="https://cdn.example.com/fresh.webp">"#,
                        "</head><body><article><p>Body paragraph for reader extraction.</p></article></body></html>",
                    )
                    .to_owned(),
                )))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), FreshThumbFetcher, Config::default());
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, Some("Frag Board"), None, 30).await.unwrap();

        // Pre-seed an older cached preview under the fragment-stripped key.
        let preview_key = canonicalize_preview_url("https://blog.example.com/post#sec1").unwrap();
        service
            .link_preview_cache
            .seed_found(&preview_key, Some("https://cdn.example.com/old.jpg".to_owned()));

        let mk =
            |external_id: &str, rank: i64, title: &str, url: &str| crate::db::BoardPollCandidate {
                external_id: external_id.to_owned(),
                rank,
                title: title.to_owned(),
                url: url.to_owned(),
                discussion_url: None,
                author: Some("alice".to_owned()),
                domain: Some("blog.example.com".to_owned()),
                published_at: None,
                score: Some(10),
                comment_count: Some(2),
                summary: None,
                self_text_html: None,
                metadata_json: "{}".to_owned(),
            };
        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![
                        mk("9001", 1, "Fragment A", "https://blog.example.com/post#sec1"),
                        mk("9002", 2, "Fragment B", "https://blog.example.com/post#sec2"),
                    ],
                },
            )
            .await
            .unwrap();

        // Opening reader resolves the fresh thumbnail and synchronizes BOTH `view.thumbnail_url`
        // AND `view.item.thumbnail_url`, plus warms the fragment-stripped preview cache key.
        let reader_view = service.boards().open_reader(&board.id, "9001").await.unwrap();
        assert_eq!(
            reader_view.thumbnail_url.as_deref(),
            Some("https://cdn.example.com/fresh.webp")
        );
        assert_eq!(
            reader_view.item.thumbnail_url.as_deref(),
            Some("https://cdn.example.com/fresh.webp")
        );

        // Second item with a different `#fragment` picks up the fresh preview from cache.
        let page = service
            .boards()
            .list_items(
                &board.id,
                ListBoardItemsParams {
                    page: Some(1),
                    per_page: Some(10),
                    ..ListBoardItemsParams::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(
            page.items[1].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/fresh.webp")
        );
    }

    #[tokio::test]
    async fn test_board_reader_heals_legacy_abstract_only_linked_arxiv_entry() {
        #[derive(Clone)]
        struct LegacyArxivHealFetcher;

        impl FeedFetcher for LegacyArxivHealFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let s = url.as_str().to_owned();
                async move {
                    if s == "https://arxiv.org/html/2612.32252" {
                        Ok(concat!(
                            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
                            r#"<article class="ltx_document"><h1>Riemann-8K</h1><section><h2>1 Introduction</h2>"#,
                            r#"<p>We introduce Riemann-8K, a formal reasoning benchmark derived from a massive Lean formalization library with thousands of verified intermediate goals and proof states.</p>"#,
                            r#"<p>Evaluation across four public benchmarks demonstrates consistent gains over multi-attempt baselines.</p>"#,
                            r#"</section></article></body></html>"#,
                        )
                        .to_owned())
                    } else if s == "https://export.arxiv.org/api/query?id_list=2612.32252" {
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <feed xmlns="http://www.w3.org/2005/Atom">
                          <title>ArXiv Query</title>
                          <entry>
                            <id>http://arxiv.org/abs/2612.32252v1</id>
                            <title>Riemann-8K</title>
                            <summary>In November 2026, a formal proof library spanning more than 17 million lines of Lean was released and used to construct verified training demonstrations.</summary>
                            <author><name>Ada Lovelace</name></author>
                            <link rel="alternate" href="https://arxiv.org/abs/2612.32252"/>
                          </entry>
                        </feed>"#
                            .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected url: {s}"))
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), LegacyArxivHealFetcher, Config::default());
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, Some("HN"), None, 30).await.unwrap();

        let abstract_text = "In November 2026, a formal proof library spanning more than 17 million lines of Lean was released and used to construct verified training demonstrations.";
        let paper_url = Url::parse("https://arxiv.org/abs/2612.32252").unwrap();
        let linked = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Riemann-8K",
                url: &paper_url,
                author: Some("Ada Lovelace"),
                published_at: None,
                summary: Some(abstract_text),
                content_type: ContentType::Paper,
            })
            .await
            .unwrap();
        db.items()
            .save_extracted_content_html_if_empty(&linked.id, &format!("<p>{abstract_text}</p>"))
            .await
            .unwrap();

        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![crate::db::BoardPollCandidate {
                        external_id: "51080492".to_owned(),
                        rank: 1,
                        title: "Riemann-8K".to_owned(),
                        url: "https://arxiv.org/abs/2612.32252".to_owned(),
                        discussion_url: Some(
                            "https://news.ycombinator.com/item?id=51080492".to_owned(),
                        ),
                        author: Some("alice".to_owned()),
                        domain: Some("arxiv.org".to_owned()),
                        published_at: None,
                        score: Some(250),
                        comment_count: Some(80),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    }],
                },
            )
            .await
            .unwrap();

        let view = service.boards().open_reader(&board.id, "51080492").await.unwrap();
        assert!(view.fallback_reason.is_none());
        assert!(view.content_html.as_deref().unwrap().contains("1 Introduction"));
        let linked_html = view.linked_entry.as_ref().and_then(|e| e.content_html.as_deref());
        assert!(linked_html.unwrap_or("").contains("1 Introduction"));
        let healed = db.items().get(&linked.id).await.unwrap().unwrap();
        assert!(healed.content_html.as_deref().unwrap().contains("1 Introduction"));
    }
}
