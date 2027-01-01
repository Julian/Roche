mod auth;
mod boards;
mod catalog;
mod dearrow;
mod documents;
pub mod enrich;
mod error;
mod feeds;
mod items;
mod link_preview;
mod media;
mod rebroadcast;
pub mod rebroadcast_scan;
mod refresh;
mod simulcast;
pub mod simulcast_scan;
pub mod smarttube;
mod sync;

use std::{
    collections::HashMap,
    future::Future,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::Duration,
};

use moka::sync::Cache;
use roche_core::UtcDateTime;
use roche_core::html::{ExtractedSnapshot, HtmlSanitizer};
use serde::{Deserialize, Serialize};
use tokio::sync::Semaphore;
use tokio_util::task::TaskTracker;

pub use self::{
    auth::{MIN_TOKEN_BYTES, WEB_SESSION_MAX_AGE_SECS, create_pairing_code},
    boards::{
        BoardDismissOutcome, BoardItemsPage, BoardPromoteResult, BoardReaderCache, BoardReaderView,
        BoardService, CreateBoardInput, ListBoardItemsParams,
    },
    catalog::{
        CatalogService, ClusterSelectFilter, EntryListAppearance, EntryQueueToggleOutcome,
        EpScoreCache, QuickLogInput, QuickLogOutcome, RankSessionRequest, RankSessionSelection,
        RankedCollectionFilter, RankedCollectionView, RankedEntryRow, ResolveAddListEntryOutcome,
        SongDedupGroupOutcome, SongDedupMemberSummary, SongDedupProgress, SongDeduplicationOptions,
        SongDeduplicationReport, SongMatchReason, UpdateEntryPatch, WantQueueSort,
    },
    dearrow::{DeArrowBrandingResponse, DeArrowCache, DeArrowService},
    documents::{
        DocumentService, EpubPackageResponse, EpubSearchResponse, MAX_UPLOAD_EPUB_BYTES,
        UploadDocumentOptions, UploadedDocKind,
    },
    error::AppError,
    feeds::{
        CreateFeedInput, FeedAvatarRefreshOutcome, FeedAvatarRefreshReport, FeedBackfillOptions,
        FeedBackfillResult, FeedService, UpdateFeedInput,
    },
    items::{ItemDetail, SaveItemOutcome},
    link_preview::{BoardPreviewsResponse, LinkPreviewCache, LinkPreviewService},
    media::unlink_and_delete_media_rows,
    rebroadcast_scan::{
        ProposedRebroadcastAction, RebroadcastScanOptions, RebroadcastScanReport,
        RebroadcastScanSummary, auto_detect_rebroadcasts_after_feed_poll, scan_rebroadcasts,
    },
    simulcast_scan::{
        FeedLinkSuggestionView, SimulcastScanOptions, SimulcastScanReport,
        auto_link_after_feed_poll, scan_simulcasts,
    },
    smarttube::{
        DynLoungeTransport, SmartTubeService, TvControlAction, TvControlResult, TvDeviceStatus,
        TvPlayResult, TvQueueResult,
    },
    sync::SyncStatus,
};

#[cfg(test)]
pub use self::auth::create_device_token;
#[cfg(test)]
pub use self::boards::BoardReaderFallbackReason;
#[cfg(test)]
pub use self::enrich::enrich_document_detail_with_fetcher;
#[cfg(test)]
pub use self::link_preview::MAX_BOARD_PREVIEW_BATCH_URLS;
#[cfg(test)]
pub use self::simulcast_scan::DiscoveredEntryLinkView;
use self::{
    auth::{
        AuthService, MAX_CACHED_TAILSCALE_WEB_SESSIONS, MAX_TRACKED_WEB_SESSION_TOUCHES,
        PairingRateLimiter, WEB_SESSION_TOUCH_INTERVAL,
    },
    enrich::{ArtistEnricher, EnrichService},
    items::ItemService,
    media::MediaService,
    rebroadcast::RebroadcastService,
    simulcast::SimulcastService,
    sync::SyncService,
};
use crate::{
    config::Config,
    content::HttpFetchError,
    db::{
        ActiveStartedEntry, CatalogEntry, CatalogSearchOptions, CollectionSummary,
        ConsumptionLogView, Db, Feed, Item, ItemFilter, ItemStatusFilter, MAX_SEARCH_QUERY_CHARS,
        SearchTerm, WantSearchMatch,
    },
    ingest::{
        DynFeedFetcher, FaviconDiscoveryCooldown, FeedFetcher as _, FeedPollLocks,
        MAX_CONCURRENT_POLLS, MediaIngestContext,
    },
    media::{MediaStore, ytdlp::DynVideoDownloader},
};

/// Typed failure outcome from [`RocheService::fetch_and_extract_article_snapshot`] shared across
/// reader full-content fetching (`service::items`) and ephemeral board reading (`service::boards`).
pub enum ArticleSnapshotError {
    Pdf,
    Binary,
    Unextractable,
    Timeout,
    BotChallenge { status: u16, provider: Option<String> },
    FetchFailed(anyhow::Error),
}

/// A currently active, unfinished entry surfaced in "Continue Reading & Listening" and Queue:
/// either a live reader/audio `Item` with `IN_PROGRESS_MIN_PROGRESS <= progress < READER_AUTO_READ_THRESHOLD`,
/// or a diary-visible catalog entry whose latest `consumption_log` status is `started`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(tag = "source", rename_all = "snake_case")]
#[expect(clippy::large_enum_variant)]
pub enum InProgressRow {
    Item {
        item: Item,
        activity_at: UtcDateTime,
    },
    Catalog {
        log_id: String,
        entry: CatalogEntry,
        ts: UtcDateTime,
        notes: Option<String>,
        activity_at: UtcDateTime,
    },
}

impl InProgressRow {
    #[must_use]
    pub fn entry_id(&self) -> &str {
        match self {
            Self::Item { item, .. } => &item.id,
            Self::Catalog { entry, .. } => &entry.id,
        }
    }

    #[must_use]
    pub fn title(&self) -> &str {
        match self {
            Self::Item { item, .. } => &item.title,
            Self::Catalog { entry, .. } => &entry.title,
        }
    }

    #[must_use]
    pub const fn activity_at(&self) -> UtcDateTime {
        match self {
            Self::Item { activity_at, .. } | Self::Catalog { activity_at, .. } => *activity_at,
        }
    }

    #[must_use]
    pub fn creators(&self) -> &[String] {
        match self {
            Self::Item { .. } => &[],
            Self::Catalog { entry, .. } => &entry.creators,
        }
    }
}

/// Grouped workspace-wide search results across Feeds, Catalog, Lists, Want Queues, Inbox, and Diary.
#[derive(Debug, Clone, Default, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_excessive_bools)]
pub struct WorkspaceSearchResults {
    pub query: String,
    pub feeds: Vec<Feed>,
    pub catalog_entries: Vec<CatalogEntry>,
    pub collections: Vec<CollectionSummary>,
    pub want_entries: Vec<WantSearchMatch>,
    pub inbox_items: Vec<Item>,
    pub diary_logs: Vec<ConsumptionLogView>,
    #[serde(default)]
    pub feeds_has_more: bool,
    #[serde(default)]
    pub catalog_entries_has_more: bool,
    #[serde(default)]
    pub collections_has_more: bool,
    #[serde(default)]
    pub want_entries_has_more: bool,
    #[serde(default)]
    pub inbox_items_has_more: bool,
    #[serde(default)]
    pub diary_logs_has_more: bool,
}

struct ActiveRefreshGuard {
    counter: Arc<AtomicUsize>,
}

impl ActiveRefreshGuard {
    fn acquire(counter: &Arc<AtomicUsize>) -> Self {
        counter.fetch_add(1, Ordering::AcqRel);
        Self { counter: Arc::clone(counter) }
    }
}

impl Drop for ActiveRefreshGuard {
    fn drop(&mut self) {
        self.counter.fetch_sub(1, Ordering::AcqRel);
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RefreshAllSourcesOutcome {
    #[cfg(test)]
    pub feeds: usize,
    #[cfg(test)]
    pub boards: usize,
    pub total: usize,
}

/// Composed runtime dependencies injected into [`RocheService`] at server startup.
pub struct ServiceRuntimeParts {
    pub media_store: MediaStore,
    pub fetcher: DynFeedFetcher,
    pub video_downloader: DynVideoDownloader,
    pub artist_enricher: ArtistEnricher,
    pub lounge_transport: DynLoungeTransport,
}

/// Application service layer coordinating repositories, domain validation, and external fetchers.
#[derive(Debug, Clone)]
pub struct RocheService {
    db: Db,
    fetcher: DynFeedFetcher,
    config: Config,
    media_store: MediaStore,
    video_downloader: DynVideoDownloader,
    download_semaphore: Arc<Semaphore>,
    poll_semaphore: Arc<Semaphore>,
    post_poll_semaphore: Arc<Semaphore>,
    simulcast_scan_semaphore: Arc<Semaphore>,
    rebroadcast_scan_semaphore: Arc<Semaphore>,
    antennapod_import_semaphore: Arc<Semaphore>,
    document_upload_semaphore: Arc<Semaphore>,
    active_refreshes: Arc<AtomicUsize>,
    feed_poll_locks: FeedPollLocks,
    favicon_cooldown: FaviconDiscoveryCooldown,
    dearrow_cache: DeArrowCache,
    board_reader_cache: BoardReaderCache,
    link_preview_cache: LinkPreviewCache,
    task_tracker: TaskTracker,
    ep_cache: EpScoreCache,
    pairing_limiter: Arc<PairingRateLimiter>,
    tailscale_web_sessions: Cache<String, String>,
    web_session_last_touch: Cache<String, ()>,
    artist_enricher: Arc<ArtistEnricher>,
    lounge_transport: DynLoungeTransport,
    lounge_sessions: smarttube::LoungeSessionStore,
    youtube_oembed_cache: smarttube::YouTubeOembedCache,
    node_identity: Option<crate::tailscale::NodeIdentity>,
}

impl RocheService {
    #[must_use]
    pub fn with_parts(db: Db, config: Config, parts: ServiceRuntimeParts) -> Self {
        let download_semaphore =
            Arc::new(Semaphore::new(config.media.max_concurrent_downloads.max(1)));
        Self {
            db,
            fetcher: parts.fetcher,
            config,
            media_store: parts.media_store,
            video_downloader: parts.video_downloader,
            download_semaphore,
            poll_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_POLLS)),
            post_poll_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_POLLS)),
            simulcast_scan_semaphore: Arc::new(Semaphore::new(1)),
            rebroadcast_scan_semaphore: Arc::new(Semaphore::new(1)),
            antennapod_import_semaphore: Arc::new(Semaphore::new(1)),
            document_upload_semaphore: Arc::new(Semaphore::new(2)),
            active_refreshes: Arc::new(AtomicUsize::new(0)),
            feed_poll_locks: FeedPollLocks::new(),
            favicon_cooldown: FaviconDiscoveryCooldown::new(),
            dearrow_cache: DeArrowCache::new(),
            board_reader_cache: BoardReaderCache::new(),
            link_preview_cache: LinkPreviewCache::new(),
            task_tracker: TaskTracker::new(),
            ep_cache: EpScoreCache::new(),
            pairing_limiter: Arc::new(PairingRateLimiter::default()),
            tailscale_web_sessions: Cache::builder()
                .max_capacity(MAX_CACHED_TAILSCALE_WEB_SESSIONS as u64)
                .support_invalidation_closures()
                .build(),
            web_session_last_touch: Cache::builder()
                .max_capacity(MAX_TRACKED_WEB_SESSION_TOUCHES as u64)
                .time_to_live(WEB_SESSION_TOUCH_INTERVAL)
                .build(),
            artist_enricher: Arc::new(parts.artist_enricher),
            lounge_transport: parts.lounge_transport,
            lounge_sessions: smarttube::LoungeSessionStore::new(),
            youtube_oembed_cache: smarttube::YouTubeOembedCache::new(),
            node_identity: None,
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn new(db: Db, fetcher: impl crate::ingest::FeedFetcher, config: Config) -> Self {
        let media_store = MediaStore::new(&config.storage.media_dir);
        let video_downloader =
            DynVideoDownloader::online(config.media.clone(), media_store.clone());
        let parts = ServiceRuntimeParts {
            media_store,
            fetcher: DynFeedFetcher::new(fetcher),
            video_downloader,
            artist_enricher: ArtistEnricher::disabled(),
            lounge_transport: DynLoungeTransport::offline(),
        };
        Self::with_parts(db, config, parts)
    }

    #[cfg(test)]
    #[must_use]
    pub fn with_lounge_transport(mut self, transport: impl smarttube::LoungeTransport) -> Self {
        self.lounge_transport = DynLoungeTransport::new(transport);
        self
    }

    /// Spawns a tracked background task tied to this service's shutdown lifecycle.
    /// Returns `false` and skips spawning once [`Self::shutdown_background_tasks`] has closed the tracker.
    pub fn spawn_background<F>(&self, fut: F) -> bool
    where
        F: Future<Output = ()> + Send + 'static,
    {
        if self.task_tracker.is_closed() {
            return false;
        }
        let token = self.task_tracker.token();
        if self.task_tracker.is_closed() {
            drop(token);
            return false;
        }
        tokio::spawn(async move {
            let _token = token;
            fut.await;
        });
        true
    }

    #[must_use]
    pub fn background_task_count(&self) -> usize {
        self.task_tracker.len()
    }

    /// Stops accepting new background tasks and waits up to `timeout` for in-flight tasks to finish.
    pub async fn shutdown_background_tasks(&self, timeout: Duration) -> bool {
        self.task_tracker.close();
        tokio::time::timeout(timeout, self.task_tracker.wait()).await.is_ok()
    }

    #[must_use]
    pub fn active_refresh_count(&self) -> usize {
        self.active_refreshes.load(Ordering::Acquire)
    }

    #[must_use]
    pub fn is_refreshing(&self) -> bool {
        self.active_refresh_count() > 0
    }

    #[must_use]
    pub const fn db(&self) -> &Db {
        &self.db
    }

    #[must_use]
    pub const fn config(&self) -> &Config {
        &self.config
    }

    #[must_use]
    pub fn with_node_identity(
        mut self,
        node_identity: Option<crate::tailscale::NodeIdentity>,
    ) -> Self {
        self.node_identity = node_identity;
        self
    }

    #[must_use]
    pub fn health_payload(&self) -> serde_json::Value {
        let canonical_url =
            self.node_identity.as_ref().and_then(crate::tailscale::NodeIdentity::canonical_url);
        let urls = self
            .node_identity
            .as_ref()
            .map_or_else(Vec::new, crate::tailscale::NodeIdentity::candidate_urls);

        serde_json::json!({
            "status": "ok",
            "service": "roche",
            "version": env!("CARGO_PKG_VERSION"),
            "canonical_url": canonical_url,
            "urls": urls,
        })
    }

    #[must_use]
    pub const fn auth(&self) -> AuthService<'_> {
        AuthService { service: self }
    }

    #[must_use]
    pub const fn feeds(&self) -> FeedService<'_> {
        FeedService { service: self }
    }

    pub fn try_acquire_antennapod_import_permit(
        &self,
    ) -> Result<tokio::sync::OwnedSemaphorePermit, AppError> {
        Arc::clone(&self.antennapod_import_semaphore).try_acquire_owned().map_err(|_| {
            AppError::Conflict("An AntennaPod import is already in progress".to_owned())
        })
    }

    pub fn try_acquire_document_upload_permit(
        &self,
    ) -> Result<tokio::sync::OwnedSemaphorePermit, AppError> {
        Arc::clone(&self.document_upload_semaphore).try_acquire_owned().map_err(|_| {
            AppError::Conflict(
                "Too many document uploads in progress; try again shortly".to_owned(),
            )
        })
    }

    #[must_use]
    pub const fn documents(&self) -> DocumentService<'_> {
        DocumentService { service: self }
    }

    #[must_use]
    pub const fn boards(&self) -> BoardService<'_> {
        BoardService { service: self }
    }

    /// Triggers background refreshes for all active feeds AND all active boards (used by global
    /// masthead Refresh).
    pub async fn refresh_all_sources_in_background(
        &self,
    ) -> Result<RefreshAllSourcesOutcome, AppError> {
        let feeds = self.feeds().refresh_all_in_background().await?;
        let boards = self.boards().refresh_all_in_background().await?;
        Ok(RefreshAllSourcesOutcome {
            #[cfg(test)]
            feeds,
            #[cfg(test)]
            boards,
            total: feeds.saturating_add(boards),
        })
    }

    #[must_use]
    pub const fn items(&self) -> ItemService<'_> {
        ItemService { service: self }
    }

    #[must_use]
    pub const fn media(&self) -> MediaService<'_> {
        MediaService { service: self }
    }

    #[must_use]
    pub const fn sync(&self) -> SyncService<'_> {
        SyncService { service: self }
    }

    #[must_use]
    pub const fn simulcast(&self) -> SimulcastService<'_> {
        SimulcastService { service: self }
    }

    #[must_use]
    pub const fn rebroadcast(&self) -> RebroadcastService<'_> {
        RebroadcastService { service: self }
    }

    #[must_use]
    pub const fn smarttube(&self) -> SmartTubeService<'_> {
        SmartTubeService { service: self }
    }

    #[must_use]
    pub const fn dearrow(&self) -> DeArrowService<'_> {
        DeArrowService { service: self }
    }

    #[must_use]
    pub const fn link_previews(&self) -> LinkPreviewService<'_> {
        LinkPreviewService { service: self }
    }

    #[must_use]
    pub const fn catalog(&self) -> CatalogService<'_> {
        CatalogService::from_service(self)
    }

    /// Schedules a single-flight, debounced background task to warm global EP component scores
    /// into both the in-memory LRU and SQLite cache so subsequent page loads (e.g. Starred) hit
    /// cache without flooding the EP worker pool during rapid mutations.
    pub(super) fn spawn_ep_cache_warm(&self) {
        self.spawn_ep_cache_warm_with_delay(std::time::Duration::from_millis(150));
    }

    /// Immediately schedules a single-flight background EP cache warm (used on server startup).
    pub fn spawn_ep_cache_warm_immediate(&self) {
        self.spawn_ep_cache_warm_with_delay(std::time::Duration::ZERO);
    }

    fn spawn_ep_cache_warm_with_delay(&self, initial_delay: std::time::Duration) {
        let Some(mut warm_guard) = self.ep_cache.try_claim_warm() else {
            return;
        };
        let db = self.db.clone();
        let ep_cache = self.ep_cache.clone();
        let _ = self.spawn_background(async move {
            let mut delay = initial_delay;
            loop {
                if !delay.is_zero() {
                    tokio::time::sleep(delay).await;
                }
                let svc = CatalogService::with_cache(&db, &ep_cache);
                if let Err(err) = svc.warm_global_ep_cache().await {
                    tracing::debug!(error = %err, "Background EP cache warm skipped");
                }
                if !warm_guard.finish_pass() {
                    break;
                }
                // Coalesce burst mutations arriving while the previous pass ran.
                delay = std::time::Duration::from_millis(150);
            }
        });
    }

    /// Logs a consumption status for `entry_id` — atomically finishing & archiving the reader item
    /// when `status == Consumed` and a reader item exists — and optionally resolves the next
    /// ranking list target.
    pub async fn log_entry_and_resolve_rank_target(
        &self,
        entry_id: &str,
        status: crate::domain::ConsumptionStatus,
        notes: Option<&str>,
        rank_after: bool,
    ) -> Result<(ConsumptionLogView, Option<String>), AppError> {
        let logged = if status == crate::domain::ConsumptionStatus::Consumed
            && self.db.items().existing_ids(&[entry_id.to_owned()]).await?.contains(entry_id)
        {
            self.items().finish_reader_item(entry_id, notes).await?
        } else {
            self.db.catalog().log_consumption(entry_id, status, notes, None).await?
        };
        let rank_slug = if status == crate::domain::ConsumptionStatus::Consumed && rank_after {
            self.catalog().rank_target_after_consumption(&logged.entry).await.ok().flatten()
        } else {
            None
        };
        Ok((logged, rank_slug))
    }

    /// Unified "In Progress" feed combining tracked reader/audio items (`0.03 <= progress < 0.98`,
    /// unread & unconsumed) and diary-visible catalog entries whose latest log status is `started`.
    /// Deduplicated by entry ID (preferring reader metadata when both exist) and ordered by most
    /// recent activity descending.
    pub async fn list_in_progress(
        &self,
        limit: Option<usize>,
    ) -> Result<Vec<InProgressRow>, AppError> {
        let cap = limit.unwrap_or(50).clamp(1, 200);
        // Fetch a full merge window before deduplicating so overlapping reader items with
        // newer `started` logs aren't pre-truncated out of `item_page` and misclassified as
        // bare catalog rows (losing their progress bar and playback controls).
        let fetch_cap = cap.max(200);
        let readable_filter = ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            in_progress_only: Some(true),
            include_content: Some(false),
            per_page: Some(fetch_cap),
            ..ItemFilter::default()
        };
        let items_svc = self.items();
        let catalog_repo = self.db.catalog();
        let (item_page, started_entries) =
            tokio::try_join!(items_svc.list_page(&readable_filter), async {
                catalog_repo
                    .list_active_started_entries(Some(fetch_cap))
                    .await
                    .map_err(AppError::from)
            },)?;

        let mut started_by_id: HashMap<String, ActiveStartedEntry> =
            started_entries.into_iter().map(|s| (s.entry.id.clone(), s)).collect();
        let mut rows: Vec<InProgressRow> =
            Vec::with_capacity(item_page.items.len() + started_by_id.len());

        for item in item_page.items {
            let base_ts = item
                .interaction_updated_at
                .or(item.read_at)
                .or(item.published_at)
                .unwrap_or(item.created_at);
            let activity_at =
                started_by_id.remove(&item.id).map_or(base_ts, |started| base_ts.max(started.ts));
            rows.push(InProgressRow::Item { item, activity_at });
        }
        for started in started_by_id.into_values() {
            rows.push(InProgressRow::Catalog {
                log_id: started.log_id,
                entry: started.entry,
                ts: started.ts,
                notes: started.notes,
                activity_at: started.ts,
            });
        }
        rows.sort_by(|a, b| {
            b.activity_at().cmp(&a.activity_at()).then_with(|| b.entry_id().cmp(a.entry_id()))
        });
        rows.truncate(cap);
        Ok(rows)
    }

    /// Unified workspace-wide search across subscribed Feeds, Catalog entries (`entries_fts`),
    /// Lists, Want queues, Inbox/Reader items (`entries_fts`), and Diary logs (`entries_fts` + notes).
    pub async fn search_workspace(
        &self,
        raw_query: &str,
        limit_per_group: usize,
    ) -> Result<WorkspaceSearchResults, AppError> {
        let trimmed_raw = raw_query.trim();
        let cap = limit_per_group.clamp(1, 100);
        if trimmed_raw.is_empty() {
            return Ok(WorkspaceSearchResults::default());
        }
        let trimmed: String = trimmed_raw.chars().take(MAX_SEARCH_QUERY_CHARS).collect();
        let trimmed = trimmed.trim();
        if trimmed.is_empty() {
            return Ok(WorkspaceSearchResults::default());
        }
        let search_terms = ItemFilter::tokenize_search_terms(trimmed);
        if search_terms.is_empty() {
            return Ok(WorkspaceSearchResults {
                query: trimmed.to_owned(),
                ..WorkspaceSearchResults::default()
            });
        }
        let fetch_cap = cap.saturating_add(1);
        let item_filter = ItemFilter {
            status: Some(ItemStatusFilter::All),
            search: Some(trimmed.to_owned()),
            include_content: Some(false),
            per_page: Some(cap),
            ..ItemFilter::default()
        };
        let feed_repo = self.db.feeds();
        let catalog_repo = self.db.catalog();
        let items_svc = self.items();
        let (
            mut feeds,
            mut catalog_entries,
            all_collections,
            mut want_entries,
            item_page,
            mut diary_logs,
        ) = tokio::try_join!(
            async { feed_repo.search(trimmed, fetch_cap).await.map_err(AppError::from) },
            async {
                catalog_repo
                    .search_entries_with_options(
                        Some(trimmed),
                        None,
                        fetch_cap,
                        CatalogSearchOptions {
                            exclude_collections: true,
                            exclude_subscribed_feeds: true,
                        },
                    )
                    .await
                    .map_err(AppError::from)
            },
            async { catalog_repo.list_collections(false, false).await.map_err(AppError::from) },
            async {
                catalog_repo.search_want_entries(trimmed, fetch_cap).await.map_err(AppError::from)
            },
            items_svc.list_page(&item_filter),
            async {
                catalog_repo.search_diary_logs(trimmed, fetch_cap).await.map_err(AppError::from)
            },
        )?;

        let feeds_has_more = truncate_with_has_more(&mut feeds, cap);
        let catalog_entries_has_more = truncate_with_has_more(&mut catalog_entries, cap);
        let mut collections: Vec<CollectionSummary> = all_collections
            .into_iter()
            .filter(|c| collection_matches_search_terms(c, &search_terms))
            .take(fetch_cap)
            .collect();
        let collections_has_more = truncate_with_has_more(&mut collections, cap);
        let want_entries_has_more = truncate_with_has_more(&mut want_entries, cap);
        let inbox_items_has_more = item_page.has_more;
        let diary_logs_has_more = truncate_with_has_more(&mut diary_logs, cap);

        Ok(WorkspaceSearchResults {
            query: trimmed.to_owned(),
            feeds,
            catalog_entries,
            collections,
            want_entries,
            inbox_items: item_page.items,
            diary_logs,
            feeds_has_more,
            catalog_entries_has_more,
            collections_has_more,
            want_entries_has_more,
            inbox_items_has_more,
            diary_logs_has_more,
        })
    }

    #[must_use]
    pub const fn enrich(&self) -> EnrichService<'_> {
        EnrichService { service: self }
    }

    #[must_use]
    pub fn fetcher(&self) -> DynFeedFetcher {
        self.fetcher.clone()
    }

    #[must_use]
    pub fn feed_poll_locks(&self) -> FeedPollLocks {
        self.feed_poll_locks.clone()
    }

    #[must_use]
    pub fn poll_semaphore(&self) -> Arc<Semaphore> {
        Arc::clone(&self.poll_semaphore)
    }

    pub async fn load_entry_durations(
        &self,
        entry_ids: &[String],
    ) -> Result<std::collections::HashMap<String, i64>, AppError> {
        Ok(self.db.media().durations_for_entries(entry_ids).await?)
    }

    #[must_use]
    pub fn media_store(&self) -> MediaStore {
        self.media_store.clone()
    }

    #[must_use]
    pub fn video_downloader(&self) -> DynVideoDownloader {
        self.video_downloader.clone()
    }

    #[must_use]
    pub fn download_semaphore(&self) -> Arc<Semaphore> {
        Arc::clone(&self.download_semaphore)
    }

    /// Fetches a web article's HTML (12s timeout), classifies PDF / binary / timeout responses,
    /// and extracts a sanitized reader snapshot off the async runtime.
    pub(super) async fn fetch_and_extract_article_snapshot(
        &self,
        parsed: &url::Url,
    ) -> Result<ExtractedSnapshot, ArticleSnapshotError> {
        let raw_html =
            match tokio::time::timeout(Duration::from_secs(12), self.fetcher.fetch_html(parsed))
                .await
            {
                Ok(Ok(Some(html))) => html,
                Ok(Ok(None)) => return Err(ArticleSnapshotError::Unextractable),
                Ok(Err(err)) => {
                    if let Some((status, provider)) =
                        err.chain().find_map(|cause| match cause.downcast_ref::<HttpFetchError>() {
                            Some(HttpFetchError::BotChallenge { status, provider }) => {
                                Some((status.as_u16(), provider.clone()))
                            }
                            _ => None,
                        })
                    {
                        return Err(ArticleSnapshotError::BotChallenge { status, provider });
                    }
                    if err.chain().any(|cause| {
                        cause
                            .downcast_ref::<HttpFetchError>()
                            .is_some_and(HttpFetchError::is_pdf_content_type)
                    }) || err.to_string().contains("application/pdf")
                    {
                        return Err(ArticleSnapshotError::Pdf);
                    }
                    if err.chain().any(|cause| {
                        cause
                            .downcast_ref::<HttpFetchError>()
                            .is_some_and(HttpFetchError::is_epub_content_type)
                    }) || err.to_string().contains("application/epub+zip")
                    {
                        return Err(ArticleSnapshotError::Binary);
                    }
                    if err.chain().any(|cause| {
                        matches!(
                            cause.downcast_ref::<HttpFetchError>(),
                            Some(HttpFetchError::BinaryHtmlResponse { .. })
                        )
                    }) {
                        return Err(ArticleSnapshotError::Binary);
                    }
                    return Err(ArticleSnapshotError::FetchFailed(err));
                }
                Err(_) => return Err(ArticleSnapshotError::Timeout),
            };

        if raw_html.trim().is_empty() {
            return Err(ArticleSnapshotError::Unextractable);
        }
        let base_url = parsed.clone();
        let snap = tokio::task::spawn_blocking(move || {
            HtmlSanitizer::extract_snapshot_with_base(&raw_html, Some(&base_url))
        })
        .await
        .map_err(|_| ArticleSnapshotError::Unextractable)?;

        if snap.content_html.trim().is_empty() {
            return Err(ArticleSnapshotError::Unextractable);
        }
        Ok(snap)
    }

    const fn media_ingest_context(&self) -> MediaIngestContext<'_, DynFeedFetcher> {
        MediaIngestContext {
            db: &self.db,
            media_store: &self.media_store,
            video_downloader: Some(&self.video_downloader),
            download_semaphore: Some(&self.download_semaphore),
            fetcher: &self.fetcher,
            auto_download_videos: self.config.media.auto_download_videos,
        }
    }
}

fn truncate_with_has_more<T>(items: &mut Vec<T>, cap: usize) -> bool {
    let has_more = items.len() > cap;
    items.truncate(cap);
    has_more
}

fn collection_matches_search_terms(col: &CollectionSummary, terms: &[SearchTerm]) -> bool {
    let mut haystacks = Vec::with_capacity(5);
    crate::db::search_sql::push_plain_and_raw_variants(&mut haystacks, &col.title, true);
    if let Some(slug) = col.slug.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        crate::db::search_sql::push_unique_non_empty(
            &mut haystacks,
            roche_core::identity_norm::fold_latin_diacritics_lowercase(slug),
        );
    }
    if let Some(summary) = col.summary.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        crate::db::search_sql::push_plain_and_raw_variants(&mut haystacks, summary, true);
    }
    terms.iter().all(|term| haystacks.iter().any(|h| h.contains(term.folded_token.as_str())))
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod task_tracker_tests {
    use std::sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    };

    use super::*;

    #[tokio::test]
    async fn test_background_task_tracker_waits_for_completion_and_rejects_after_shutdown() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db, crate::ingest::OfflineFeedFetcher, Config::default());
        let done = Arc::new(AtomicBool::new(false));
        let done_clone = Arc::clone(&done);
        assert!(service.spawn_background(async move {
            tokio::time::sleep(Duration::from_millis(25)).await;
            done_clone.store(true, Ordering::Release);
        }));
        assert_eq!(service.background_task_count(), 1);
        assert!(service.shutdown_background_tasks(Duration::from_secs(2)).await);
        assert!(done.load(Ordering::Acquire));
        assert_eq!(service.background_task_count(), 0);
        assert!(!service.spawn_background(async {}));
    }
}
