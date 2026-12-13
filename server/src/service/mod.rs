mod audio_queue;
mod auth;
mod boards;
mod catalog;
pub mod enrich;
mod error;
mod feeds;
mod items;
mod media;
mod refresh;
pub mod smarttube;
mod sync;
mod tags;

use std::{
    collections::HashMap,
    future::Future,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::Duration,
};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use tokio::sync::Semaphore;

pub use self::{
    auth::WEB_SESSION_MAX_AGE_SECS,
    boards::{
        BoardDismissOutcome, BoardItemsPage, BoardPromoteResult, BoardReaderCache, BoardReaderView,
        BoardService, CreateBoardInput,
    },
    catalog::{
        CatalogService, ClusterSelectFilter, EntryListAppearance, EntryQueueToggleOutcome,
        EpScoreCache, QuickLogInput, QuickLogOutcome, RankedCollectionFilter, RankedCollectionView,
        RankedEntryRow, ResolveAddListEntryOutcome, SongDedupGroupOutcome, SongDedupMemberSummary,
        SongDedupProgress, SongDeduplicationOptions, SongDeduplicationReport, SongMatchReason,
        WantQueueSort,
    },
    error::AppError,
    feeds::{
        FeedAvatarRefreshOutcome, FeedAvatarRefreshReport, FeedBackfillOptions, FeedBackfillResult,
        FeedService,
    },
    items::ItemDetail,
    media::unlink_and_delete_media_rows,
    smarttube::{
        DynLoungeTransport, SmartTubeService, TvControlAction, TvControlResult, TvDeviceStatus,
        TvPlayResult, TvQueueResult,
    },
    sync::{SyncChanges, SyncStatus},
};
// Re-exported for Web UI board reader fallback card rendering and rank session types.
#[allow(unused_imports)]
pub use self::boards::BoardReaderFallbackReason;
#[allow(unused_imports)]
pub use self::catalog::RankSessionSelection;

use self::{
    audio_queue::AudioQueueService,
    auth::{
        AuthService, MAX_CACHED_TAILSCALE_WEB_SESSIONS, MAX_TRACKED_WEB_SESSION_TOUCHES,
        PairingRateLimiter, WEB_SESSION_TOUCH_INTERVAL,
    },
    enrich::{ArtistEnricher, EnrichService},
    items::ItemService,
    media::MediaService,
    sync::SyncService,
    tags::TagService,
};
use crate::{
    config::Config,
    content::{HtmlSanitizer, MAX_SUMMARY_CHARS},
    db::{
        ActiveStartedEntry, ActivityEntry, CatalogEntry, CollectionSummary, ComparisonRecord,
        ConsumptionLogRow, ConsumptionLogView, Db, ExportCollectionEntry,
        ExportCollectionGenerator, Feed, Item, ItemFilter, ItemStatusFilter, ItemTag, Tag,
        WantSearchMatch,
    },
    domain::EntryKind,
    ingest::{DynFeedFetcher, FeedPollLocks, MAX_CONCURRENT_POLLS, MediaIngestContext},
    media::{MediaStore, ytdlp::DynVideoDownloader},
    util::{
        cache::SyncBoundedLruCache, clock::now_utc, media_urls::youtube_thumbnail_url,
        task_tracker::TaskTracker,
    },
};

/// A currently active, unfinished entry surfaced in "Continue Reading & Listening" and Queue:
/// either a live reader/audio `Item` with `IN_PROGRESS_MIN_PROGRESS <= progress < READER_AUTO_READ_THRESHOLD`,
/// or a diary-visible catalog entry whose latest `consumption_log` status is `started`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "source", rename_all = "snake_case")]
pub enum InProgressRow {
    Item {
        item: Item,
        activity_at: DateTime<Utc>,
    },
    Catalog {
        log_id: String,
        entry: CatalogEntry,
        ts: DateTime<Utc>,
        notes: Option<String>,
        activity_at: DateTime<Utc>,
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
    pub const fn activity_at(&self) -> DateTime<Utc> {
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

/// Grouped workspace-wide search results across Catalog, Lists, Want Queues, Inbox, and Diary.
#[derive(Debug, Clone, Default, Serialize)]
pub struct WorkspaceSearchResults {
    pub query: String,
    pub catalog_entries: Vec<CatalogEntry>,
    pub collections: Vec<CollectionSummary>,
    pub want_entries: Vec<WantSearchMatch>,
    pub inbox_items: Vec<Item>,
    pub diary_logs: Vec<ConsumptionLogView>,
}

/// Runs one-time content-layer database maintenance tasks (`normalize_legacy_html_summaries` and
/// `backfill_missing_thumbnails`) using `HtmlSanitizer` outside the `db` module.
pub async fn run_content_startup_maintenance(db: &Db) {
    const NORMALIZE_SUMMARIES_TASK: &str = "normalize_legacy_html_summaries";
    const BACKFILL_THUMBNAILS_TASK: &str = "backfill_missing_thumbnails";

    db.run_maintenance_task_once(NORMALIZE_SUMMARIES_TASK, async {
        db.items().normalize_legacy_html_summaries(normalize_legacy_summary).await.map(|_| ())
    })
    .await;
    db.run_maintenance_task_once(BACKFILL_THUMBNAILS_TASK, async {
        db.items().backfill_missing_thumbnails(extract_backfill_thumbnail).await.map(|_| ())
    })
    .await;
}

#[must_use]
pub fn normalize_legacy_summary(
    raw_summary: &str,
    base_url: Option<&url::Url>,
) -> (String, Option<String>) {
    let excerpt = HtmlSanitizer::plain_text_excerpt(raw_summary, MAX_SUMMARY_CHARS);
    let thumb = if excerpt == raw_summary {
        None
    } else {
        HtmlSanitizer::extract_first_image_url_with_base(raw_summary, base_url)
    };
    (excerpt, thumb)
}

#[must_use]
pub fn extract_backfill_thumbnail(
    content_html: Option<&str>,
    base_url: Option<&url::Url>,
) -> Option<String> {
    content_html
        .and_then(|html| HtmlSanitizer::extract_first_image_url_with_base(html, base_url))
        .or_else(|| base_url.and_then(youtube_thumbnail_url))
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExportBundle {
    pub version: String,
    pub exported_at: DateTime<Utc>,
    pub feeds: Vec<Feed>,
    pub items: Vec<Item>,
    pub tags: Vec<Tag>,
    pub item_tags: Vec<ItemTag>,
    pub activity: Vec<ActivityEntry>,
    #[serde(default)]
    pub entries: Vec<CatalogEntry>,
    #[serde(default)]
    pub collections: Vec<CollectionSummary>,
    #[serde(default)]
    pub collection_entries: Vec<ExportCollectionEntry>,
    #[serde(default)]
    pub consumption_log: Vec<ConsumptionLogRow>,
    #[serde(default)]
    pub comparisons: Vec<ComparisonRecord>,
    #[serde(default)]
    pub collection_generators: Vec<ExportCollectionGenerator>,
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct RefreshAllSourcesOutcome {
    pub feeds: usize,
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
    active_refreshes: Arc<AtomicUsize>,
    feed_poll_locks: FeedPollLocks,
    board_reader_cache: BoardReaderCache,
    task_tracker: TaskTracker,
    ep_cache: EpScoreCache,
    pairing_limiter: Arc<PairingRateLimiter>,
    tailscale_web_sessions: SyncBoundedLruCache<String, String>,
    web_session_last_touch: SyncBoundedLruCache<String, ()>,
    artist_enricher: Arc<ArtistEnricher>,
    lounge_transport: DynLoungeTransport,
    lounge_sessions: smarttube::LoungeSessionStore,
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
            active_refreshes: Arc::new(AtomicUsize::new(0)),
            feed_poll_locks: FeedPollLocks::new(),
            board_reader_cache: BoardReaderCache::new(),
            task_tracker: TaskTracker::new(),
            ep_cache: EpScoreCache::new(),
            pairing_limiter: Arc::new(PairingRateLimiter::default()),
            tailscale_web_sessions: SyncBoundedLruCache::new(MAX_CACHED_TAILSCALE_WEB_SESSIONS),
            web_session_last_touch: SyncBoundedLruCache::with_ttl(
                MAX_TRACKED_WEB_SESSION_TOUCHES,
                WEB_SESSION_TOUCH_INTERVAL,
            ),
            artist_enricher: Arc::new(parts.artist_enricher),
            lounge_transport: parts.lounge_transport,
            lounge_sessions: smarttube::LoungeSessionStore::new(),
            node_identity: None,
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn new(db: Db, fetcher: impl crate::ingest::FeedFetcher, config: Config) -> Self {
        let media_store = MediaStore::new(&config.storage.media_dir);
        let video_downloader = DynVideoDownloader::new(crate::media::ytdlp::YtDlpWorker::new(
            config.media.clone(),
            media_store.clone(),
        ));
        let parts = ServiceRuntimeParts {
            media_store,
            fetcher: DynFeedFetcher::new(fetcher),
            video_downloader,
            artist_enricher: ArtistEnricher::default_for_runtime(),
            lounge_transport: DynLoungeTransport::new(smarttube::OfflineLoungeTransport),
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
    pub fn spawn_background<F>(&self, fut: F) -> bool
    where
        F: Future<Output = ()> + Send + 'static,
    {
        self.task_tracker.spawn(fut)
    }

    #[must_use]
    pub fn background_task_count(&self) -> usize {
        self.task_tracker.active_count()
    }

    /// Stops accepting new background tasks and waits up to `timeout` for in-flight tasks to finish.
    pub async fn shutdown_background_tasks(&self, timeout: Duration) -> bool {
        self.task_tracker.close_and_wait(timeout).await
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
    pub const fn audio_queue(&self) -> AudioQueueService<'_> {
        AudioQueueService { service: self }
    }

    #[must_use]
    pub const fn auth(&self) -> AuthService<'_> {
        AuthService { service: self }
    }

    #[must_use]
    pub const fn feeds(&self) -> FeedService<'_> {
        FeedService { service: self }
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
        Ok(RefreshAllSourcesOutcome { feeds, boards, total: feeds.saturating_add(boards) })
    }

    #[must_use]
    pub const fn items(&self) -> ItemService<'_> {
        ItemService { service: self }
    }

    #[must_use]
    pub const fn tags(&self) -> TagService<'_> {
        TagService { service: self }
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
    pub const fn smarttube(&self) -> SmartTubeService<'_> {
        SmartTubeService { service: self }
    }

    #[must_use]
    pub const fn catalog(&self) -> CatalogService<'_> {
        CatalogService::with_cache(&self.db, &self.ep_cache)
    }

    /// Schedules a single-flight, debounced background task to warm global EP component scores
    /// into both the in-memory LRU and SQLite cache so subsequent page loads (e.g. Starred) hit
    /// cache without flooding the EP worker pool during rapid mutations.
    pub fn spawn_ep_cache_warm(&self) {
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
            && self.items().existing_ids(&[entry_id.to_owned()]).await?.contains(entry_id)
        {
            self.items().finish_reader_item(entry_id, notes).await?.logged
        } else {
            self.catalog().log_consumption(entry_id, status, notes, None).await?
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
        let catalog_svc = self.catalog();
        let (item_page, started_entries) = tokio::try_join!(
            items_svc.query().with_filter(readable_filter).list_page(),
            catalog_svc.list_active_started_entries(Some(fetch_cap)),
        )?;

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

    /// Unified workspace-wide search across Catalog entries (`entries_fts`), Lists, Want queues,
    /// Inbox/Reader items (`entries_fts`), and Diary logs (`entries_fts` + notes).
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
        let trimmed: String = trimmed_raw.chars().take(256).collect();
        let trimmed = trimmed.trim();
        if trimmed.is_empty() {
            return Ok(WorkspaceSearchResults::default());
        }
        let lower_q = trimmed.to_lowercase();
        let item_filter = ItemFilter {
            status: Some(ItemStatusFilter::All),
            search: Some(trimmed.to_owned()),
            include_content: Some(false),
            per_page: Some(cap),
            ..ItemFilter::default()
        };
        let catalog = self.catalog();
        let (raw_entries, all_collections, want_entries, item_page, diary_logs) = tokio::try_join!(
            catalog.search_entries(Some(trimmed), None, cap.saturating_mul(2).min(200)),
            catalog.list_collections(false, false),
            catalog.search_want_entries(trimmed, cap),
            self.items().query().with_filter(item_filter).list_page(),
            catalog.search_diary_logs(trimmed, cap),
        )?;

        let catalog_entries: Vec<CatalogEntry> =
            raw_entries.into_iter().filter(|e| e.kind != EntryKind::Collection).take(cap).collect();
        let collections: Vec<CollectionSummary> = all_collections
            .into_iter()
            .filter(|c| {
                c.title.to_lowercase().contains(&lower_q)
                    || c.slug.as_deref().is_some_and(|s| s.to_lowercase().contains(&lower_q))
                    || c.summary.as_deref().is_some_and(|s| s.to_lowercase().contains(&lower_q))
            })
            .take(cap)
            .collect();

        Ok(WorkspaceSearchResults {
            query: trimmed.to_owned(),
            catalog_entries,
            collections,
            want_entries,
            inbox_items: item_page.items,
            diary_logs,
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

    pub async fn export_data(&self) -> Result<ExportBundle, AppError> {
        const MAX_EXPORT_ROWS: usize = 5_000;
        let snap = self.db.load_export_snapshot(MAX_EXPORT_ROWS).await?;

        Ok(ExportBundle {
            version: "1.0".to_owned(),
            exported_at: now_utc(),
            feeds: snap.feeds,
            items: snap.items,
            tags: snap.tags,
            item_tags: snap.item_tags,
            activity: snap.activity,
            entries: snap.catalog.entries,
            collections: snap.catalog.collections,
            collection_entries: snap.catalog.collection_entries,
            consumption_log: snap.catalog.consumption_log,
            comparisons: snap.catalog.comparisons,
            collection_generators: snap.catalog.collection_generators,
        })
    }
}
