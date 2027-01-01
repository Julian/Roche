mod boards;
mod favicon;

#[cfg(test)]
use std::{collections::HashMap, sync::Mutex};
use std::{future::Future, sync::Arc, time::Duration};

#[cfg(test)]
pub use boards::HackerNewsAdapter;
pub use boards::{BoardIngester, board_poll_lock_key};
use favicon::discover_feed_icon_for_poll;
pub use favicon::{
    FaviconDiscoveryCooldown, discover_feed_icon_detailed, discover_feed_icon_with_timeout,
    is_offline_blocked, probe_favicon_candidates_with_timeout,
};

use anyhow::Result;
use futures_util::stream::{self, StreamExt as _};
use roche_core::{
    feeds::{
        format_plain_text_description_html, format_strict_plain_text_description_html,
        parse_youtube_watch_metadata,
    },
    html::{HtmlSanitizer, MAX_SUMMARY_CHARS},
};
use sha2::{Digest, Sha256};
use thiserror::Error;
use tokio::sync::Semaphore;
use url::Url;

use crate::{
    content::{
        ConditionalTextResponse, HtmlHeadPrefix, HttpFetchError, SafeHttpClient, TextFetchError,
        TextFetcher, classify_url,
        document::{
            discover_pdf_metadata_from_bytes, fetch_arxiv_html5, inspect_epub_shared_bytes,
            resolve_paper_reader_html, store_cover_thumbnail_if_missing,
        },
        is_valid_pdf_bytes, resolve_pdf_url, retry_with_delays,
    },
    db::{Db, DbError, Feed, FeedRepo, PollBatch, PollItemCandidate},
    domain::{ContentType, FeedType},
    feeds::{ParsedFeedBatch, is_placeholder_feed_title, parse_feed_xml},
    media::{MediaStore, ytdlp::DynVideoDownloader},
    util::{
        keyed_locks::{KeyedAsyncLocks, KeyedLockGuard},
        media_urls::{
            canonical_youtube_watch_url, extract_arxiv_id, extract_youtube_video_id,
            is_valid_arxiv_id, youtube_thumbnail_url,
        },
        url_guard::validate_public_url,
    },
};

const MAX_FEED_BYTES: usize = 50 * 1024 * 1024; // 50 MiB
const MAX_HTML_BYTES: usize = 5 * 1024 * 1024; // 5 MiB
const MAX_PDF_BYTES: usize = 50 * 1024 * 1024; // 50 MiB
const MAX_EPUB_BYTES: usize = roche_core::epub::MAX_EPUB_ARCHIVE_BYTES; // 100 MiB
const DEFAULT_TEXT_FETCH_TIMEOUT: Duration = Duration::from_secs(12);
const YOUTUBE_METADATA_FETCH_TIMEOUT: Duration = Duration::from_secs(6);
const MAX_YOUTUBE_METADATA_FETCHES_PER_POLL: usize = 20;
const FULL_ARTICLE_FETCH_TIMEOUT: Duration = Duration::from_secs(10);
pub const MAX_FULL_ARTICLE_FETCHES_PER_POLL: usize = 20;
const MAX_PAPER_HTML5_FETCHES_PER_POLL: usize = 20;
const MAX_PODCAST_CHAPTER_BYTES: usize = 2 * 1024 * 1024;
const PODCAST_CHAPTER_FETCH_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_PODCAST_CHAPTER_FETCHES_PER_POLL: usize = 20;
const ITUNES_MIGRATION_VERIFY_TIMEOUT: Duration = Duration::from_secs(10);
pub const MAX_CONCURRENT_POLLS: usize = 8;
const MEDIA_INGEST_CONCURRENCY: usize = 4;
const MAX_ITEMS_PER_POLL: usize = 500;

fn classify_fetcher_error(err: &anyhow::Error) -> TextFetchError {
    err.chain()
        .find_map(|cause| cause.downcast_ref::<HttpFetchError>())
        .map_or(TextFetchError::Failed, HttpFetchError::to_text_fetch_error)
}

async fn fetch_text_classified_via_fetcher<F: FeedFetcher>(
    fetcher: &F,
    timeout: Duration,
    url: &Url,
    max_bytes: usize,
) -> std::result::Result<String, TextFetchError> {
    let text = tokio::time::timeout(timeout, fetcher.fetch_text_bounded(url, max_bytes))
        .await
        .map_err(|_| TextFetchError::Retryable)?
        .map_err(|err| classify_fetcher_error(&err))?;
    if text.len() <= max_bytes { Ok(text) } else { Err(TextFetchError::Failed) }
}

/// Internal bridge allowing generic `F: FeedFetcher` inside [`FeedIngester`] to satisfy
/// [`TextFetcher`] with bounded timeout and response size.
struct FetcherAsText<'a, F: FeedFetcher> {
    fetcher: &'a F,
    timeout: Duration,
}

impl<F: FeedFetcher> TextFetcher for FetcherAsText<'_, F> {
    fn fetch_text_classified(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> impl Future<Output = std::result::Result<String, TextFetchError>> + Send {
        fetch_text_classified_via_fetcher(self.fetcher, self.timeout, url, max_bytes)
    }
}

#[derive(Debug, Error)]
pub enum PollError {
    #[error("Upstream feed error: {0}")]
    Upstream(anyhow::Error),

    #[error("{0}")]
    Database(#[from] DbError),
}

/// Optional HTTP conditional-GET validators for scheduled feed polling.
#[derive(Debug, Default, Clone, Copy)]
pub struct FeedFetchValidators<'a> {
    pub etag: Option<&'a str>,
    pub last_modified: Option<&'a str>,
}

pub trait FeedFetcher: Send + Sync + 'static {
    fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> + Send;

    fn fetch_text_bounded(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> impl Future<Output = Result<String>> + Send {
        let fut = self.fetch_feed(url);
        async move {
            let body = fut.await?;
            if body.len() <= max_bytes {
                Ok(body)
            } else {
                Err(HttpFetchError::BodyLimitExceeded { max_bytes }.into())
            }
        }
    }

    fn fetch_json_no_retry(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> impl Future<Output = Result<String>> + Send {
        self.fetch_text_bounded(url, max_bytes)
    }

    fn fetch_feed_conditional(
        &self,
        url: &Url,
        _validators: FeedFetchValidators<'_>,
    ) -> impl Future<Output = Result<ConditionalTextResponse>> + Send {
        let fut = self.fetch_feed(url);
        async move {
            let text = fut.await?;
            Ok(ConditionalTextResponse::Modified {
                text,
                etag: None,
                last_modified: None,
                permanent_redirect_url: None,
            })
        }
    }

    fn fetch_html(&self, _url: &Url) -> impl Future<Output = Result<Option<String>>> + Send {
        std::future::ready(Ok(None))
    }

    fn fetch_html_head_prefix(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> impl Future<Output = Result<Option<HtmlHeadPrefix>>> + Send {
        let fut = self.fetch_html(url);
        let final_url = url.clone();
        async move {
            let Some(html) = fut.await? else {
                return Ok(None);
            };
            if html.len() <= max_bytes {
                return Ok(Some(HtmlHeadPrefix { html, final_url }));
            }
            let cut = html.floor_char_boundary(max_bytes);
            Ok(Some(HtmlHeadPrefix { html: html[..cut].to_owned(), final_url }))
        }
    }

    fn fetch_pdf(&self, _url: &Url) -> impl Future<Output = Result<Option<Vec<u8>>>> + Send {
        std::future::ready(Ok(None))
    }

    fn fetch_epub(&self, _url: &Url) -> impl Future<Output = Result<Option<Vec<u8>>>> + Send {
        std::future::ready(Ok(None))
    }

    fn post_json(
        &self,
        _url: &Url,
        _json_body: &str,
    ) -> impl Future<Output = Result<Option<String>>> + Send {
        std::future::ready(Ok(None))
    }

    fn probe_favicon(&self, _url: &Url) -> impl Future<Output = Result<bool>> + Send {
        std::future::ready(Ok(false))
    }
}

/// Upper bound for fallback text fetches of `YouTube` channel/handle/watch HTML pages.
pub const MAX_YOUTUBE_DISCOVERY_HTML_BYTES: usize = 5 * 1024 * 1024;

/// Failure mode returned by [`fetch_youtube_html`].
pub enum YoutubeHtmlFetchError {
    Upstream(anyhow::Error),
    Timeout,
}

async fn run_opt_timeout<T>(
    timeout: Option<Duration>,
    fut: impl Future<Output = Result<T>>,
) -> std::result::Result<Result<T>, ()> {
    match timeout {
        Some(dur) => tokio::time::timeout(dur, fut).await.map_err(|_| ()),
        None => Ok(fut.await),
    }
}

/// Fetches a `YouTube` HTML page via [`FeedFetcher::fetch_html`], falling back to
/// [`FeedFetcher::fetch_text_bounded`] capped at [`MAX_YOUTUBE_DISCOVERY_HTML_BYTES`] when
/// `allow_text_fallback` is `true` and `fetch_html` returns `Ok(None)`.
///
/// Returns `Ok(Some(html))` on success, `Ok(None)` when `allow_text_fallback` is `false` and
/// `fetch_html` returned `Ok(None)`, or `Err((error, retryable))` on failure/timeout.
pub async fn fetch_youtube_html<F: FeedFetcher>(
    fetcher: &F,
    url: &Url,
    timeout: Option<Duration>,
    allow_text_fallback: bool,
) -> std::result::Result<Option<String>, (YoutubeHtmlFetchError, bool)> {
    match run_opt_timeout(timeout, fetcher.fetch_html(url)).await {
        Ok(Ok(Some(html))) => Ok(Some(html)),
        Ok(Ok(None)) if allow_text_fallback => match run_opt_timeout(
            timeout,
            fetcher.fetch_text_bounded(url, MAX_YOUTUBE_DISCOVERY_HTML_BYTES),
        )
        .await
        {
            Ok(Ok(html)) => Ok(Some(html)),
            Ok(Err(err)) => Err((YoutubeHtmlFetchError::Upstream(err), false)),
            Err(()) => Err((YoutubeHtmlFetchError::Timeout, false)),
        },
        Ok(Ok(None)) => Ok(None),
        Ok(Err(err)) => {
            let retryable = err.chain().any(|c| {
                c.downcast_ref::<HttpFetchError>().is_some_and(HttpFetchError::is_retryable)
            });
            Err((YoutubeHtmlFetchError::Upstream(err), retryable))
        }
        Err(()) => Err((YoutubeHtmlFetchError::Timeout, true)),
    }
}

#[cfg(test)]
mod boxed_fetcher {
    use std::{future::Future, pin::Pin};

    use anyhow::Result;
    use url::Url;

    use super::{ConditionalTextResponse, FeedFetchValidators, FeedFetcher, HtmlHeadPrefix};

    type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

    macro_rules! define_boxed_feed_fetcher {
        ($(fn $name:ident<$lt:lifetime>(&self $(, $arg:ident : $ty:ty)*) -> $ret:ty;)*) => {
            pub(super) trait BoxedFeedFetcher: Send + Sync + 'static {
                $(fn $name<$lt>(&$lt self $(, $arg: $ty)*) -> BoxFuture<$lt, $ret>;)*
            }

            impl<T: FeedFetcher> BoxedFeedFetcher for T {
                $(fn $name<$lt>(&$lt self $(, $arg: $ty)*) -> BoxFuture<$lt, $ret> {
                    Box::pin(FeedFetcher::$name(self $(, $arg)*))
                })*
            }
        };
    }

    define_boxed_feed_fetcher! {
        fn fetch_feed<'a>(&self, url: &'a Url) -> Result<String>;
        fn fetch_text_bounded<'a>(&self, url: &'a Url, max_bytes: usize) -> Result<String>;
        fn fetch_json_no_retry<'a>(&self, url: &'a Url, max_bytes: usize) -> Result<String>;
        fn fetch_feed_conditional<'a>(
            &self,
            url: &'a Url,
            validators: FeedFetchValidators<'a>
        ) -> Result<ConditionalTextResponse>;
        fn fetch_html<'a>(&self, url: &'a Url) -> Result<Option<String>>;
        fn fetch_html_head_prefix<'a>(
            &self,
            url: &'a Url,
            max_bytes: usize
        ) -> Result<Option<HtmlHeadPrefix>>;
        fn fetch_pdf<'a>(&self, url: &'a Url) -> Result<Option<Vec<u8>>>;
        fn fetch_epub<'a>(&self, url: &'a Url) -> Result<Option<Vec<u8>>>;
        fn post_json<'a>(&self, url: &'a Url, json_body: &'a str) -> Result<Option<String>>;
        fn probe_favicon<'a>(&self, url: &'a Url) -> Result<bool>;
    }
}

#[derive(Clone)]
enum DynFeedFetcherInner {
    Http(HttpFeedFetcher),
    Offline,
    #[cfg(test)]
    Custom(Arc<dyn boxed_fetcher::BoxedFeedFetcher>),
}

macro_rules! dispatch_dyn_fetcher {
    ($self:expr, $method:ident ($($arg:expr),*)) => {
        match &$self.0 {
            DynFeedFetcherInner::Http(inner) => FeedFetcher::$method(inner $(, $arg)*).await,
            DynFeedFetcherInner::Offline => {
                FeedFetcher::$method(&OfflineFeedFetcher $(, $arg)*).await
            }
            #[cfg(test)]
            DynFeedFetcherInner::Custom(inner) => {
                boxed_fetcher::BoxedFeedFetcher::$method(inner.as_ref() $(, $arg)*).await
            }
        }
    };
}

/// Cheaply cloneable [`FeedFetcher`] handle used by `RocheService` and `PollScheduler`,
/// dispatching directly between live HTTP and fail-closed offline mode without boxing futures
/// in production.
#[derive(Clone)]
pub struct DynFeedFetcher(DynFeedFetcherInner);

impl std::fmt::Debug for DynFeedFetcher {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match &self.0 {
            DynFeedFetcherInner::Http(inner) => {
                f.debug_tuple("DynFeedFetcher::Http").field(inner).finish()
            }
            DynFeedFetcherInner::Offline => f.write_str("DynFeedFetcher::Offline"),
            #[cfg(test)]
            DynFeedFetcherInner::Custom(_) => {
                f.write_str("DynFeedFetcher::Custom(<dyn FeedFetcher>)")
            }
        }
    }
}

impl DynFeedFetcher {
    #[must_use]
    pub const fn http(fetcher: HttpFeedFetcher) -> Self {
        Self(DynFeedFetcherInner::Http(fetcher))
    }

    #[must_use]
    pub const fn offline() -> Self {
        Self(DynFeedFetcherInner::Offline)
    }

    #[must_use]
    pub const fn is_offline(&self) -> bool {
        matches!(self.0, DynFeedFetcherInner::Offline)
    }

    #[cfg(test)]
    #[must_use]
    pub fn new(fetcher: impl FeedFetcher) -> Self {
        Self(DynFeedFetcherInner::Custom(Arc::new(fetcher)))
    }
}

impl FeedFetcher for DynFeedFetcher {
    async fn fetch_feed(&self, url: &Url) -> Result<String> {
        dispatch_dyn_fetcher!(self, fetch_feed(url))
    }

    async fn fetch_text_bounded(&self, url: &Url, max_bytes: usize) -> Result<String> {
        dispatch_dyn_fetcher!(self, fetch_text_bounded(url, max_bytes))
    }

    async fn fetch_json_no_retry(&self, url: &Url, max_bytes: usize) -> Result<String> {
        dispatch_dyn_fetcher!(self, fetch_json_no_retry(url, max_bytes))
    }

    async fn fetch_feed_conditional(
        &self,
        url: &Url,
        validators: FeedFetchValidators<'_>,
    ) -> Result<ConditionalTextResponse> {
        dispatch_dyn_fetcher!(self, fetch_feed_conditional(url, validators))
    }

    async fn fetch_html(&self, url: &Url) -> Result<Option<String>> {
        dispatch_dyn_fetcher!(self, fetch_html(url))
    }

    async fn fetch_html_head_prefix(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Option<HtmlHeadPrefix>> {
        dispatch_dyn_fetcher!(self, fetch_html_head_prefix(url, max_bytes))
    }

    async fn fetch_pdf(&self, url: &Url) -> Result<Option<Vec<u8>>> {
        dispatch_dyn_fetcher!(self, fetch_pdf(url))
    }

    async fn fetch_epub(&self, url: &Url) -> Result<Option<Vec<u8>>> {
        dispatch_dyn_fetcher!(self, fetch_epub(url))
    }

    async fn post_json(&self, url: &Url, json_body: &str) -> Result<Option<String>> {
        dispatch_dyn_fetcher!(self, post_json(url, json_body))
    }

    async fn probe_favicon(&self, url: &Url) -> Result<bool> {
        dispatch_dyn_fetcher!(self, probe_favicon(url))
    }
}

impl TextFetcher for DynFeedFetcher {
    fn fetch_text_classified(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> impl Future<Output = std::result::Result<String, TextFetchError>> + Send {
        fetch_text_classified_via_fetcher(self, DEFAULT_TEXT_FETCH_TIMEOUT, url, max_bytes)
    }
}

#[derive(Debug, Clone)]
pub struct HttpFeedFetcher {
    client: SafeHttpClient,
}

impl HttpFeedFetcher {
    #[must_use]
    pub const fn with_client(client: SafeHttpClient) -> Self {
        Self { client }
    }
}

/// Fail-closed null-object [`FeedFetcher`] used in offline mode; refuses every outbound HTTP
/// request before touching DNS or sockets.
#[derive(Debug, Default, Clone, Copy)]
pub struct OfflineFeedFetcher;

impl OfflineFeedFetcher {
    fn reject(url: &Url) -> anyhow::Error {
        tracing::error!(url = %url, "Blocked outbound HTTP request in offline mode");
        HttpFetchError::OfflineModeBlocked { url: url.to_string() }.into()
    }
}

impl FeedFetcher for OfflineFeedFetcher {
    fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_text_bounded(
        &self,
        url: &Url,
        _max_bytes: usize,
    ) -> impl Future<Output = Result<String>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_json_no_retry(
        &self,
        url: &Url,
        _max_bytes: usize,
    ) -> impl Future<Output = Result<String>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_feed_conditional(
        &self,
        url: &Url,
        _validators: FeedFetchValidators<'_>,
    ) -> impl Future<Output = Result<ConditionalTextResponse>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_html(&self, url: &Url) -> impl Future<Output = Result<Option<String>>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_html_head_prefix(
        &self,
        url: &Url,
        _max_bytes: usize,
    ) -> impl Future<Output = Result<Option<HtmlHeadPrefix>>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_pdf(&self, url: &Url) -> impl Future<Output = Result<Option<Vec<u8>>>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn fetch_epub(&self, url: &Url) -> impl Future<Output = Result<Option<Vec<u8>>>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn post_json(
        &self,
        url: &Url,
        _json_body: &str,
    ) -> impl Future<Output = Result<Option<String>>> {
        std::future::ready(Err(Self::reject(url)))
    }

    fn probe_favicon(&self, url: &Url) -> impl Future<Output = Result<bool>> {
        std::future::ready(Err(Self::reject(url)))
    }
}

const FEED_FETCH_RETRY_DELAYS: [Duration; 2] =
    [Duration::from_millis(250), Duration::from_millis(750)];

impl HttpFeedFetcher {
    async fn fetch_with_retry<T, Fut, F>(op: F) -> std::result::Result<T, HttpFetchError>
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = std::result::Result<T, HttpFetchError>>,
    {
        retry_with_delays(&FEED_FETCH_RETRY_DELAYS, op, HttpFetchError::is_retryable).await
    }
}

impl FeedFetcher for HttpFeedFetcher {
    async fn fetch_feed(&self, url: &Url) -> Result<String> {
        Ok(Self::fetch_with_retry(|| self.client.fetch_text(url, MAX_FEED_BYTES)).await?)
    }

    async fn fetch_text_bounded(&self, url: &Url, max_bytes: usize) -> Result<String> {
        Ok(Self::fetch_with_retry(|| self.client.fetch_text(url, max_bytes)).await?)
    }

    async fn fetch_json_no_retry(&self, url: &Url, max_bytes: usize) -> Result<String> {
        Ok(self.client.fetch_json_text(url, max_bytes).await?)
    }

    async fn fetch_feed_conditional(
        &self,
        url: &Url,
        validators: FeedFetchValidators<'_>,
    ) -> Result<ConditionalTextResponse> {
        Ok(Self::fetch_with_retry(|| {
            self.client.fetch_text_conditional(
                url,
                MAX_FEED_BYTES,
                validators.etag,
                validators.last_modified,
            )
        })
        .await?)
    }

    async fn fetch_html(&self, url: &Url) -> Result<Option<String>> {
        Ok(Some(self.client.fetch_html_text(url, MAX_HTML_BYTES).await?))
    }

    async fn fetch_html_head_prefix(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Option<HtmlHeadPrefix>> {
        Ok(self.client.fetch_html_head_prefix(url, max_bytes).await?)
    }

    async fn fetch_pdf(&self, url: &Url) -> Result<Option<Vec<u8>>> {
        Ok(Some(self.client.fetch_pdf_bytes(url, MAX_PDF_BYTES).await?))
    }

    async fn fetch_epub(&self, url: &Url) -> Result<Option<Vec<u8>>> {
        Ok(Some(self.client.fetch_epub_bytes(url, MAX_EPUB_BYTES).await?))
    }

    async fn post_json(&self, url: &Url, json_body: &str) -> Result<Option<String>> {
        Ok(Some(
            Self::fetch_with_retry(|| self.client.post_json_text(url, json_body, MAX_HTML_BYTES))
                .await?,
        ))
    }

    async fn probe_favicon(&self, url: &Url) -> Result<bool> {
        Ok(self.client.probe_favicon_image(url).await?)
    }
}

const MAX_CONDITIONAL_CACHE_ENTRIES: usize = 2_048;

#[derive(Debug, Clone)]
struct CachedFeedPoll {
    feed_url: String,
    feed_type: FeedType,
    include_shorts: bool,
    include_filter: String,
    exclude_filter: String,
    min_duration_secs: Option<i64>,
    feed_created_at: roche_core::UtcDateTime,
    etag: Option<String>,
    last_modified: Option<String>,
    body_sha256: [u8; 32],
    parsed_entries: usize,
    feed_title: Option<String>,
}

/// Bounded in-memory cache of per-feed `ETag`, `Last-Modified`, and last persisted body SHA-256
/// used by scheduled background polling to skip redundant XML/HTML sanitization and SQLite write
/// loops when upstream feeds have not changed.
#[derive(Debug, Clone)]
pub struct FeedConditionalCache {
    entries: moka::sync::Cache<String, CachedFeedPoll>,
    favicon_cooldown: FaviconDiscoveryCooldown,
}

impl Default for FeedConditionalCache {
    fn default() -> Self {
        Self::new()
    }
}

impl FeedConditionalCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            entries: moka::sync::Cache::new(MAX_CONDITIONAL_CACHE_ENTRIES as u64),
            favicon_cooldown: FaviconDiscoveryCooldown::new(),
        }
    }

    #[must_use]
    pub const fn favicon_cooldown(&self) -> &FaviconDiscoveryCooldown {
        &self.favicon_cooldown
    }

    fn get_matching(&self, feed: &Feed) -> Option<CachedFeedPoll> {
        // Never short-circuit unpolled feeds (new, re-subscribed after delete, or URL-edited)
        // or feeds recovering from an error.
        if feed.last_polled.is_none()
            || feed.consecutive_failures > 0
            || feed.last_error.as_deref().is_some_and(|e| !e.trim().is_empty())
        {
            return None;
        }
        let needs_title_heal = is_placeholder_feed_title(feed.title.as_deref(), feed.url.as_str());
        self.entries.get(&feed.id).filter(|c| {
            c.feed_url == feed.url.as_str()
                && c.feed_type == feed.feed_type
                && c.include_shorts == feed.include_shorts
                && c.include_filter == feed.podcast_settings.include_filter
                && c.exclude_filter == feed.podcast_settings.exclude_filter
                && c.min_duration_secs == feed.podcast_settings.min_duration_secs
                && c.feed_created_at == feed.created_at
                && (!needs_title_heal
                    || c.feed_title
                        .as_deref()
                        .is_none_or(|t| is_placeholder_feed_title(Some(t), feed.url.as_str())))
        })
    }

    fn record(&self, feed_id: &str, entry: CachedFeedPoll) {
        self.entries.insert(feed_id.to_owned(), entry);
    }

    pub fn invalidate(&self, feed_id: &str) {
        self.entries.invalidate(feed_id);
    }
}

/// Per-feed exclusive poll guard that evicts its lock entry when dropped with no remaining waiters.
pub type FeedPollGuard = KeyedLockGuard<String, ()>;

/// Auto-evicting per-feed poll lock registry shared across `PollScheduler` and `RocheService`
/// so scheduled background polls, Refresh All batches, and single-feed manual refreshes
/// never fetch the same feed concurrently.
pub type FeedPollLocks = KeyedAsyncLocks<String, ()>;

pub struct MediaIngestContext<'a, F> {
    pub db: &'a Db,
    pub media_store: &'a MediaStore,
    pub video_downloader: Option<&'a DynVideoDownloader>,
    pub download_semaphore: Option<&'a Arc<Semaphore>>,
    pub fetcher: &'a F,
    pub auto_download_videos: bool,
}

pub struct PollOutcome {
    pub feed_id: String,
    pub inserted: Vec<(String, PollItemCandidate)>,
    pub feed_title: Option<String>,
    pub parsed_entries: usize,
    pub unchanged: bool,
    pub fetch_full_content: bool,
}

#[derive(Debug, Clone, Copy, Default)]
pub enum PollXmlCacheOptions<'a> {
    #[default]
    None,
    FaviconCooldown(&'a FaviconDiscoveryCooldown),
    ConditionalCache(&'a FeedConditionalCache),
}

struct ParsedPollOutcome {
    batch: PollBatch,
    auto_upgrade_to_podcast: bool,
    new_feed_url: Option<String>,
}

/// Fetches a Podcasting 2.0 JSON chapters document (`<podcast:chapters url="...">`) using the
/// SSRF-hardened fetcher (bounded to 2 MiB and a 5-second timeout), parses valid chapters via
/// [`roche_core::feeds::parse_podcast_json_chapters`], and caches them into `entries.metadata_json`
/// so subsequent reader opens and synced peers receive them offline.
///
/// Uses a bounded per-database negative-cache cooldown keyed on `(item_id, chapter_url)` so
/// failing, timed-out, malformed, or empty chapter endpoints never stall repeated Reader opens
/// while URL changes or recovery from offline mode retry immediately.
pub async fn fetch_and_cache_podcast_chapters<F: FeedFetcher>(
    db: &Db,
    fetcher: &F,
    item_id: &str,
    raw_chapter_url: &str,
) -> Vec<roche_core::feeds::PodcastChapter> {
    let trimmed = raw_chapter_url.trim();
    if trimmed.is_empty() || trimmed.len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
        return Vec::new();
    }
    let Ok(chapter_url) = roche_core::url_guard::parse_public_url(trimmed) else {
        return Vec::new();
    };
    if chapter_url.as_str().len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
        return Vec::new();
    }
    let cooldown = db.chapter_fetch_cooldown();
    if cooldown.is_cooling_down(item_id, chapter_url.as_str()) {
        return Vec::new();
    }
    let raw_json = match tokio::time::timeout(
        PODCAST_CHAPTER_FETCH_TIMEOUT,
        fetcher.fetch_json_no_retry(&chapter_url, MAX_PODCAST_CHAPTER_BYTES),
    )
    .await
    {
        Ok(Ok(body)) => body,
        Ok(Err(err)) => {
            if !is_offline_blocked(&err) {
                cooldown.record_miss(item_id, chapter_url.as_str());
            }
            tracing::debug!(
                item_id = %item_id,
                chapter_url = %chapter_url,
                error = %err,
                "Failed to fetch Podcasting 2.0 JSON chapters; falling back"
            );
            return Vec::new();
        }
        Err(_) => {
            cooldown.record_miss(item_id, chapter_url.as_str());
            tracing::debug!(
                item_id = %item_id,
                chapter_url = %chapter_url,
                "Timed out fetching Podcasting 2.0 JSON chapters; falling back"
            );
            return Vec::new();
        }
    };
    let chapters = tokio::task::spawn_blocking(move || {
        roche_core::feeds::parse_podcast_json_chapters(&raw_json)
    })
    .await
    .unwrap_or_default();
    if chapters.is_empty() {
        cooldown.record_miss(item_id, chapter_url.as_str());
    } else if let Err(err) = db.items().save_podcast_chapters_if_empty(item_id, &chapters).await {
        tracing::debug!(
            item_id = %item_id,
            error = %err,
            "Failed to cache fetched Podcasting 2.0 chapters"
        );
    }
    chapters
}

pub struct FeedIngester;

impl FeedIngester {
    #[cfg(test)]
    pub async fn poll<F: FeedFetcher>(
        repo: &FeedRepo<'_>,
        feed: &Feed,
        fetcher: &F,
    ) -> std::result::Result<(), PollError> {
        let _ = Self::poll_returning_inserted(repo, feed, fetcher).await?;
        Ok(())
    }

    pub async fn poll_xml_and_record_outcome<F: FeedFetcher>(
        db: &Db,
        fetcher: &F,
        feed: &Feed,
        context_label: &str,
        record_db_errors: bool,
        cache: PollXmlCacheOptions<'_>,
    ) -> std::result::Result<PollOutcome, PollError> {
        Self::poll_xml_and_record_outcome_with_podcast_auto_detect(
            db,
            fetcher,
            feed,
            context_label,
            record_db_errors,
            cache,
            false,
        )
        .await
    }

    pub async fn poll_xml_and_record_outcome_with_podcast_auto_detect<F: FeedFetcher>(
        db: &Db,
        fetcher: &F,
        feed: &Feed,
        context_label: &str,
        record_db_errors: bool,
        cache: PollXmlCacheOptions<'_>,
        allow_podcast_auto_detect: bool,
    ) -> std::result::Result<PollOutcome, PollError> {
        let (conditional_cache, favicon_cooldown) = match cache {
            PollXmlCacheOptions::None => (None, None),
            PollXmlCacheOptions::FaviconCooldown(cooldown) => (None, Some(cooldown)),
            PollXmlCacheOptions::ConditionalCache(cond) => {
                (Some(cond), Some(cond.favicon_cooldown()))
            }
        };
        let feed_repo = db.feeds();
        match Self::poll_returning_inserted_with_cache(
            &feed_repo,
            feed,
            fetcher,
            conditional_cache,
            favicon_cooldown,
            allow_podcast_auto_detect,
        )
        .await
        {
            Ok(outcome) => {
                let feed_title =
                    outcome.feed_title.as_deref().or(feed.title.as_deref()).unwrap_or("<untitled>");
                tracing::info!(
                    feed_title = %feed_title,
                    feed_url = %feed.url,
                    feed_id = %feed.id,
                    context = context_label,
                    new_items = outcome.inserted.len(),
                    feed_entries = outcome.parsed_entries,
                    "Feed polled successfully"
                );
                Ok(outcome)
            }
            Err(err) => {
                let feed_title = feed.title.as_deref().unwrap_or("<untitled>");
                tracing::error!(
                    feed_title = %feed_title,
                    feed_url = %feed.url,
                    feed_id = %feed.id,
                    context = context_label,
                    error = %err,
                    "Feed poll failed"
                );
                if record_db_errors || matches!(err, PollError::Upstream(_)) {
                    let stored_err = match &err {
                        PollError::Upstream(upstream) => {
                            crate::util::url_guard::sanitize_upstream_error(upstream)
                        }
                        PollError::Database(_) => {
                            "An unexpected database error occurred".to_owned()
                        }
                    };
                    let _ = feed_repo
                        .mark_error_for_url(&feed.id, feed.url.as_str(), &stored_err)
                        .await;
                }
                Err(err)
            }
        }
    }

    #[cfg(test)]
    pub async fn poll_and_record<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        feed: &Feed,
        context_label: &str,
    ) -> std::result::Result<PollOutcome, PollError> {
        let outcome = Self::poll_xml_and_record_outcome(
            ctx.db,
            ctx.fetcher,
            feed,
            context_label,
            true,
            PollXmlCacheOptions::None,
        )
        .await?;
        Self::ingest_items_concurrently_for_feed(
            ctx,
            &outcome.inserted,
            outcome.fetch_full_content,
        )
        .await;
        Ok(outcome)
    }

    pub async fn ingest_items_concurrently<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        inserted: &[(String, PollItemCandidate)],
    ) {
        Self::ingest_items_concurrently_for_feed(ctx, inserted, false).await;
    }

    pub async fn ingest_items_concurrently_for_feed<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        inserted: &[(String, PollItemCandidate)],
        fetch_full_content: bool,
    ) {
        if inserted.is_empty() {
            return;
        }
        let yt_meta_remaining =
            std::sync::atomic::AtomicUsize::new(MAX_YOUTUBE_METADATA_FETCHES_PER_POLL);
        let full_article_remaining =
            std::sync::atomic::AtomicUsize::new(MAX_FULL_ARTICLE_FETCHES_PER_POLL);
        let paper_html5_remaining =
            std::sync::atomic::AtomicUsize::new(MAX_PAPER_HTML5_FETCHES_PER_POLL);
        let podcast_chapters_remaining =
            std::sync::atomic::AtomicUsize::new(MAX_PODCAST_CHAPTER_FETCHES_PER_POLL);
        stream::iter(0..inserted.len())
            .map(|idx| {
                let (item_id, candidate) = &inserted[idx];
                let yt_meta_remaining = &yt_meta_remaining;
                let full_article_remaining = &full_article_remaining;
                let paper_html5_remaining = &paper_html5_remaining;
                let podcast_chapters_remaining = &podcast_chapters_remaining;
                async move {
                    Self::ingest_item_media_inner(
                        ctx,
                        item_id,
                        candidate.content_type,
                        &candidate.url,
                        Some(yt_meta_remaining),
                        Some(paper_html5_remaining),
                        true,
                    )
                    .await;
                    if fetch_full_content && candidate.content_type == ContentType::Article {
                        Self::fetch_and_store_full_article_if_richer(
                            ctx,
                            item_id,
                            &candidate.url,
                            candidate.content_html.as_deref(),
                            Some(full_article_remaining),
                        )
                        .await;
                    }
                    if let Some(pod_meta) = candidate.podcast_meta.as_ref()
                        && pod_meta.chapters.is_empty()
                        && let Some(ch_url) = pod_meta.podcastindex_chapter_url.as_deref()
                    {
                        let reserved = podcast_chapters_remaining
                            .try_update(
                                std::sync::atomic::Ordering::AcqRel,
                                std::sync::atomic::Ordering::Acquire,
                                |cur| cur.checked_sub(1),
                            )
                            .is_ok();
                        if reserved {
                            let _ = fetch_and_cache_podcast_chapters(
                                ctx.db,
                                ctx.fetcher,
                                item_id,
                                ch_url,
                            )
                            .await;
                        }
                    }
                }
            })
            .buffer_unordered(MEDIA_INGEST_CONCURRENCY)
            .for_each(|()| std::future::ready(()))
            .await;
    }

    /// Concurrently fetches and persists full article HTML for a bounded list of existing items
    /// (e.g. recent unread items when a feed's `fetch_full_content` setting is newly enabled).
    pub async fn backfill_full_articles_concurrently<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        items: &[(String, Url, Option<String>)],
    ) {
        if items.is_empty() {
            return;
        }
        let remaining = std::sync::atomic::AtomicUsize::new(MAX_FULL_ARTICLE_FETCHES_PER_POLL);
        stream::iter(0..items.len())
            .map(|idx| {
                let (item_id, url, existing_html) = &items[idx];
                let remaining = &remaining;
                async move {
                    Self::fetch_and_store_full_article_if_richer(
                        ctx,
                        item_id,
                        url,
                        existing_html.as_deref(),
                        Some(remaining),
                    )
                    .await;
                }
            })
            .buffer_unordered(MEDIA_INGEST_CONCURRENCY)
            .for_each(|()| std::future::ready(()))
            .await;
    }

    #[must_use]
    pub(crate) fn is_extracted_article_richer(
        existing_html: Option<&str>,
        extracted_html: &str,
    ) -> bool {
        let extracted_clean = extracted_html.trim();
        if extracted_clean.is_empty() {
            return false;
        }
        let existing_clean = existing_html.map_or("", str::trim);
        if existing_clean.is_empty() {
            return true;
        }
        let existing_len =
            HtmlSanitizer::plain_text_excerpt_from_clean(existing_clean, 50_000).chars().count();
        let extracted_len =
            HtmlSanitizer::plain_text_excerpt_from_clean(extracted_clean, 50_000).chars().count();
        extracted_len > existing_len
    }

    async fn fetch_and_store_full_article_if_richer<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
        existing_html: Option<&str>,
        budget_remaining: Option<&std::sync::atomic::AtomicUsize>,
    ) {
        if validate_public_url(url).is_err() {
            return;
        }
        if let Some(budget) = budget_remaining {
            let reserved = budget
                .try_update(
                    std::sync::atomic::Ordering::AcqRel,
                    std::sync::atomic::Ordering::Acquire,
                    |cur| cur.checked_sub(1),
                )
                .is_ok();
            if !reserved {
                return;
            }
        }
        let Ok(Ok(Some(raw_html))) =
            tokio::time::timeout(FULL_ARTICLE_FETCH_TIMEOUT, ctx.fetcher.fetch_html(url)).await
        else {
            return;
        };
        if raw_html.trim().is_empty() {
            return;
        }
        let base_url = url.clone();
        let existing_owned = existing_html.map(ToOwned::to_owned);
        let Ok(Some(snap)) = tokio::task::spawn_blocking(move || {
            let snap = HtmlSanitizer::extract_snapshot_with_base(&raw_html, Some(&base_url));
            Self::is_extracted_article_richer(existing_owned.as_deref(), &snap.content_html)
                .then_some(snap)
        })
        .await
        else {
            return;
        };
        let doc_meta = roche_core::document_meta::ExtractedDocumentMetadata {
            title: snap.title,
            authors: snap.authors,
            published_at: snap.published_at,
            release_year: snap.release_year,
            summary: snap.summary,
            doi: snap.doi,
            arxiv_id: None,
            isbn: snap.isbn,
        };
        let _ = ctx
            .db
            .items()
            .save_fetched_article_content(
                item_id,
                &snap.content_html,
                &doc_meta,
                snap.thumbnail_url.as_deref(),
            )
            .await;
    }

    pub async fn ingest_item_media<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        content_type: ContentType,
        url: &Url,
    ) {
        Self::ingest_item_media_inner(ctx, item_id, content_type, url, None, None, true).await;
    }

    pub async fn ingest_item_media_without_youtube_meta<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        content_type: ContentType,
        url: &Url,
    ) {
        Self::ingest_item_media_inner(ctx, item_id, content_type, url, None, None, false).await;
    }

    async fn ingest_item_media_inner<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        content_type: ContentType,
        url: &Url,
        yt_meta_remaining: Option<&std::sync::atomic::AtomicUsize>,
        paper_html5_remaining: Option<&std::sync::atomic::AtomicUsize>,
        fetch_youtube_meta: bool,
    ) {
        match content_type {
            ContentType::Paper => {
                Self::ingest_paper_media(ctx, item_id, url, paper_html5_remaining).await;
            }
            ContentType::Pdf => {
                Self::ingest_pdf_media(ctx, item_id, url, false, None).await;
            }
            ContentType::Epub => {
                Self::ingest_epub_media(ctx, item_id, url).await;
            }
            ContentType::Video => {
                Self::ingest_video_media(ctx, item_id, url, yt_meta_remaining, fetch_youtube_meta)
                    .await;
            }
            ContentType::Article | ContentType::Audio => {}
        }
    }

    async fn ingest_paper_media<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
        paper_html5_remaining: Option<&std::sync::atomic::AtomicUsize>,
    ) {
        let existing_item = ctx.db.items().get(item_id).await.ok().flatten();
        let mut has_paper_html = existing_item.as_ref().is_some_and(|existing| {
            existing.content_html.as_deref().is_some_and(|h| {
                roche_core::html::has_full_paper_reader_html(h, existing.summary.as_deref())
            })
        });
        let mut attempted_arxiv_html5: Option<String> = None;
        if !has_paper_html
            && let Some(aid) = extract_arxiv_id(url.as_str())
            && is_valid_arxiv_id(&aid)
        {
            let within_budget = paper_html5_remaining.is_none_or(|budget| {
                budget
                    .try_update(
                        std::sync::atomic::Ordering::AcqRel,
                        std::sync::atomic::Ordering::Acquire,
                        |cur| cur.checked_sub(1),
                    )
                    .is_ok()
            });
            if within_budget {
                attempted_arxiv_html5 = Some(aid.clone());
                let fetched_html = {
                    let _permit = match ctx.download_semaphore {
                        Some(sem) => sem.acquire().await.ok(),
                        None => None,
                    };
                    let adapter =
                        FetcherAsText { fetcher: ctx.fetcher, timeout: Duration::from_secs(12) };
                    fetch_arxiv_html5(&aid, &adapter).await
                };
                if let Some(arxiv_html) = fetched_html {
                    let _ = ctx.db.items().save_paper_reader_html(item_id, &arxiv_html, true).await;
                    has_paper_html = true;
                }
            }
        }
        // Only download the PDF when within poll budget (or single-item ingest); lazy reader
        // hydration handles papers beyond a large arXiv feed's per-poll cap.
        let run_pdf = paper_html5_remaining.is_none() || attempted_arxiv_html5.is_some();
        if run_pdf {
            Self::ingest_pdf_media(
                ctx,
                item_id,
                url,
                has_paper_html,
                attempted_arxiv_html5.as_deref(),
            )
            .await;
        }
    }

    async fn ingest_pdf_media<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
        skip_html_reflow: bool,
        already_tried_arxiv_html5: Option<&str>,
    ) {
        let Some(pdf_url) = resolve_pdf_url(url) else {
            return;
        };
        if validate_public_url(&pdf_url).is_err() {
            return;
        }
        // Avoid repeatedly re-downloading an already-cached local PDF (e.g. scanned/unreflowable
        // PDFs on re-promotion).
        if ctx
            .db
            .media()
            .list_for_item(item_id)
            .await
            .is_ok_and(|list| list.iter().any(|m| m.media_type == crate::domain::MediaType::Pdf))
        {
            return;
        }
        let fetched = {
            let _permit = match ctx.download_semaphore {
                Some(sem) => sem.acquire().await.ok(),
                None => None,
            };
            ctx.fetcher.fetch_pdf(&pdf_url).await
        };
        match fetched {
            Ok(Some(bytes)) if is_valid_pdf_bytes(&bytes) => {
                match ctx.media_store.store_pdf_with_db(ctx.db, item_id, &bytes, false).await {
                    Ok((_rel_path, saved_path)) => {
                        let existing_has_meta =
                            ctx.db.items().get(item_id).await.ok().flatten().is_some_and(|e| {
                                e.author.as_deref().is_some_and(|a| !a.trim().is_empty())
                                    && e.summary.as_deref().is_some_and(|s| !s.trim().is_empty())
                            });
                        let adapter =
                            FetcherAsText { fetcher: ctx.fetcher, timeout: Duration::from_secs(8) };
                        let meta_fetcher = (!existing_has_meta).then_some(&adapter);
                        let meta = discover_pdf_metadata_from_bytes(
                            bytes.clone(),
                            Some(saved_path.clone()),
                            Some(url.as_str().to_owned()),
                            meta_fetcher,
                        )
                        .await;
                        if !meta.is_empty() {
                            let _ = ctx
                                .db
                                .items()
                                .apply_document_enrichment(item_id, &meta, None, None, false)
                                .await;
                        }
                        if !skip_html_reflow {
                            let reflow_arxiv_id = meta.arxiv_id.as_deref().filter(|aid| {
                                already_tried_arxiv_html5
                                    .is_none_or(|tried| !tried.eq_ignore_ascii_case(aid))
                            });
                            let reflow_html = resolve_paper_reader_html(
                                reflow_arxiv_id,
                                Some(saved_path.as_path()),
                                Some(bytes),
                                meta.title.as_deref(),
                                Some(&adapter),
                            )
                            .await;
                            if let Some(ref html) = reflow_html {
                                let _ = ctx
                                    .db
                                    .items()
                                    .save_paper_reader_html(item_id, html, true)
                                    .await;
                            }
                        }
                    }
                    Err(e) => {
                        tracing::warn!(
                            item_id = %item_id,
                            error = %e,
                            "Failed to store or record PDF media"
                        );
                    }
                }
            }
            Ok(_) => {}
            Err(e) => {
                tracing::warn!(
                    item_id = %item_id,
                    pdf_url = %pdf_url,
                    error = %e,
                    "Failed to download PDF for item"
                );
            }
        }
    }

    /// Downloads, validates, stores, and enriches a remote EPUB archive for `item_id`, rejecting
    /// DRM-encrypted or malformed archives cleanly (recording a sanitized `fetch_error` on failure)
    /// and storing any extracted raster cover image as a local `MediaType::Thumbnail`.
    pub async fn ingest_epub_media<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
    ) {
        if validate_public_url(url).is_err() {
            return;
        }
        let Ok(Some(canon_id)) = ctx.db.catalog().follow_merged_id(item_id).await else {
            return;
        };
        let existing_media = ctx.db.media().list_for_item(&canon_id).await.unwrap_or_default();
        if existing_media.iter().any(|m| m.media_type == crate::domain::MediaType::Epub) {
            return;
        }
        let has_existing_thumb =
            existing_media.iter().any(|m| m.media_type == crate::domain::MediaType::Thumbnail);

        let fetched = {
            let _permit = match ctx.download_semaphore {
                Some(sem) => sem.acquire().await.ok(),
                None => None,
            };
            ctx.fetcher.fetch_epub(url).await
        };
        let bytes: Arc<[u8]> = match fetched {
            Ok(Some(bytes)) => bytes.into(),
            Ok(None) => return,
            Err(e) => {
                tracing::warn!(
                    item_id = %canon_id,
                    epub_url = %url,
                    error = %e,
                    "Failed to download EPUB for item"
                );
                let fetch_err = roche_core::fetch_error::ArticleFetchError {
                    kind: roche_core::fetch_error::ArticleFetchErrorKind::Network,
                    message: crate::util::url_guard::sanitize_upstream_error(&e),
                    status: None,
                    provider: None,
                    at: Some(crate::util::clock::now_utc().to_rfc3339_secs()),
                };
                let _ = ctx.db.items().record_fetch_error(&canon_id, &fetch_err).await;
                return;
            }
        };

        let (doc_meta, cover) =
            match inspect_epub_shared_bytes(Arc::clone(&bytes), !has_existing_thumb).await {
                Ok(res) => res,
                Err(err) => {
                    tracing::warn!(
                        item_id = %canon_id,
                        epub_url = %url,
                        error = %err,
                        "Rejected remote EPUB during validation"
                    );
                    let fetch_err = roche_core::fetch_error::ArticleFetchError {
                        kind: roche_core::fetch_error::ArticleFetchErrorKind::Unextractable,
                        message: err.to_string(),
                        status: None,
                        provider: None,
                        at: Some(crate::util::clock::now_utc().to_rfc3339_secs()),
                    };
                    let _ = ctx.db.items().record_fetch_error(&canon_id, &fetch_err).await;
                    return;
                }
            };

        if let Err(err) = ctx.media_store.store_epub_with_db(ctx.db, &canon_id, &bytes, false).await
        {
            tracing::warn!(
                item_id = %canon_id,
                error = %err,
                "Failed to store or record EPUB media"
            );
            return;
        }

        let _ = store_cover_thumbnail_if_missing(
            ctx.media_store,
            ctx.db,
            &canon_id,
            cover.as_ref(),
            true,
        )
        .await;

        if let Err(err) = ctx.db.items().promote_entry_to_epub(&canon_id, &doc_meta).await {
            tracing::warn!(
                item_id = %canon_id,
                error = %err,
                "Failed promoting ingested entry metadata to EPUB"
            );
        }
    }

    async fn ingest_video_media<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
        yt_meta_remaining: Option<&std::sync::atomic::AtomicUsize>,
        fetch_youtube_meta: bool,
    ) {
        if validate_public_url(url).is_err() {
            return;
        }

        if fetch_youtube_meta && extract_youtube_video_id(url).is_some() {
            Self::fetch_and_store_youtube_duration(ctx, item_id, url, yt_meta_remaining).await;
        }

        if !ctx.auto_download_videos {
            return;
        }

        let Some(downloader) = ctx.video_downloader else {
            return;
        };
        let download_res = {
            let _permit = match ctx.download_semaphore {
                Some(sem) => sem.acquire().await.ok(),
                None => None,
            };
            let media_repo = ctx.db.media();
            downloader.download_for_item(&media_repo, item_id, url).await
        };
        match download_res {
            Ok((_, meta)) => {
                let clean_desc = meta
                    .description
                    .as_deref()
                    .map(|d| HtmlSanitizer::plain_text_truncate(d, MAX_SUMMARY_CHARS));
                let _ = ctx
                    .db
                    .items()
                    .backfill_metadata(
                        item_id,
                        meta.title.as_deref(),
                        meta.uploader.as_deref(),
                        clean_desc.as_deref(),
                    )
                    .await;
            }
            Err(e) => {
                tracing::debug!(
                    item_id = %item_id,
                    url = %url,
                    error = %e,
                    "Skipped or failed yt-dlp download for video item"
                );
            }
        }
    }

    async fn fetch_and_store_youtube_duration<F: FeedFetcher>(
        ctx: &MediaIngestContext<'_, F>,
        item_id: &str,
        url: &Url,
        yt_meta_remaining: Option<&std::sync::atomic::AtomicUsize>,
    ) {
        let Some(watch_url) = canonical_youtube_watch_url(url) else {
            return;
        };
        if ctx.db.media().has_duration(item_id).await.unwrap_or(false) {
            return;
        }
        if let Some(budget) = yt_meta_remaining {
            let reserved = budget
                .try_update(
                    std::sync::atomic::Ordering::AcqRel,
                    std::sync::atomic::Ordering::Acquire,
                    |cur| cur.checked_sub(1),
                )
                .is_ok();
            if !reserved {
                return;
            }
        }
        let Ok(Ok(Some(raw_html))) = tokio::time::timeout(
            YOUTUBE_METADATA_FETCH_TIMEOUT,
            ctx.fetcher.fetch_html(&watch_url),
        )
        .await
        else {
            return;
        };
        let base_clone = watch_url.clone();
        let Ok(meta) = tokio::task::spawn_blocking(move || {
            parse_youtube_watch_metadata(&raw_html, &base_clone)
        })
        .await
        else {
            return;
        };
        if let Some(duration) = meta.duration_secs
            && let Err(e) = ctx
                .db
                .media()
                .upsert_video_metadata(item_id, Some(watch_url.as_str()), duration)
                .await
        {
            tracing::debug!(
                item_id = %item_id,
                error = %e,
                "Failed to persist YouTube watch-page duration metadata"
            );
        }
    }

    #[cfg(test)]
    async fn poll_returning_inserted<F: FeedFetcher>(
        repo: &FeedRepo<'_>,
        feed: &Feed,
        fetcher: &F,
    ) -> std::result::Result<PollOutcome, PollError> {
        Self::poll_returning_inserted_with_cache(repo, feed, fetcher, None, None, false).await
    }

    async fn maybe_discover_and_store_feed_icon<F: FeedFetcher>(
        repo: &FeedRepo<'_>,
        feed: &Feed,
        effective_site_url: Option<&str>,
        fetcher: &F,
        cooldown: Option<&FaviconDiscoveryCooldown>,
    ) {
        if feed.thumbnail_url.as_deref().is_some_and(|u| !u.trim().is_empty()) {
            return;
        }
        let resolved_site = effective_site_url.or(feed.site_url.as_deref());
        if cooldown.is_some_and(|c| c.is_on_cooldown(&feed.id, feed.url.as_str(), resolved_site)) {
            return;
        }
        let discovered =
            discover_feed_icon_for_poll(fetcher, feed.feed_type, &feed.url, resolved_site).await;
        if let Some(icon_url) = discovered {
            match repo
                .set_thumbnail_url_for_url(&feed.id, feed.url.as_str(), &icon_url, false)
                .await
            {
                Ok(true) => {
                    if let Some(c) = cooldown {
                        c.clear(&feed.id, feed.url.as_str(), resolved_site);
                    }
                }
                Ok(false) => {
                    if let Some(c) = cooldown {
                        c.record_miss(&feed.id, feed.url.as_str(), resolved_site);
                    }
                }
                Err(err) => {
                    tracing::debug!(
                        feed_id = %feed.id,
                        error = %err,
                        "Failed to persist discovered feed favicon during poll"
                    );
                    if let Some(c) = cooldown {
                        c.record_miss(&feed.id, feed.url.as_str(), resolved_site);
                    }
                }
            }
        } else if let Some(c) = cooldown {
            c.record_miss(&feed.id, feed.url.as_str(), resolved_site);
        }
    }

    async fn fetch_feed_for_poll<F: FeedFetcher>(
        feed: &Feed,
        fetcher: &F,
        cached: Option<&CachedFeedPoll>,
    ) -> std::result::Result<ConditionalTextResponse, PollError> {
        if let Some(prev) = cached {
            fetcher
                .fetch_feed_conditional(
                    &feed.url,
                    FeedFetchValidators {
                        etag: prev.etag.as_deref(),
                        last_modified: prev.last_modified.as_deref(),
                    },
                )
                .await
                .map_err(PollError::Upstream)
        } else {
            let res = fetcher
                .fetch_feed_conditional(&feed.url, FeedFetchValidators::default())
                .await
                .map_err(PollError::Upstream)?;
            if matches!(res, ConditionalTextResponse::NotModified) {
                return Err(PollError::Upstream(anyhow::anyhow!(
                    "Upstream server returned HTTP 304 Not Modified to an unconditional request"
                )));
            }
            Ok(res)
        }
    }

    fn is_valid_arxiv_migration_path(url: &Url) -> bool {
        let path = url.path();
        path.starts_with("/rss/")
            || path.starts_with("/atom/")
            || path == "/api/query"
            || path == "/rss"
            || path == "/atom"
    }

    fn validate_migration_target_url(feed: &Feed, raw: &str) -> Option<Url> {
        let trimmed = raw.trim();
        if trimmed.is_empty() || trimmed.len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
            return None;
        }
        let mut parsed = roche_core::url_guard::parse_public_url(trimmed).ok()?;
        if parsed.as_str().len() > roche_core::url_guard::MAX_SYNC_URL_LEN {
            return None;
        }
        if roche_core::feeds::is_feed_subscription_wrapper_url(&parsed) {
            return None;
        }
        match feed.feed_type {
            // Never auto-migrate YouTube channel/playlist feeds during polling.
            FeedType::Youtube => return None,
            FeedType::Arxiv => {
                let (_, validated) =
                    crate::feeds::FeedSource::Url(parsed).into_feed_url(FeedType::Arxiv).ok()?;
                if !Self::is_valid_arxiv_migration_path(&validated) {
                    return None;
                }
                parsed = validated;
            }
            FeedType::Rss | FeedType::Podcast => {}
        }
        let old_canon = roche_core::identity::canonicalize_sync_url(feed.url.as_str());
        let new_canon = roche_core::identity::canonicalize_sync_url(parsed.as_str());
        if old_canon == new_canon
            || roche_core::identity::feed_natural_key(feed.url.as_str())
                == roche_core::identity::feed_natural_key(parsed.as_str())
        {
            return None;
        }
        Some(parsed)
    }

    async fn verify_itunes_new_feed_url<F: FeedFetcher>(
        feed: &Feed,
        target_url: &Url,
        fetcher: &F,
    ) -> bool {
        let target_body = match tokio::time::timeout(
            ITUNES_MIGRATION_VERIFY_TIMEOUT,
            fetcher.fetch_text_bounded(target_url, MAX_FEED_BYTES),
        )
        .await
        {
            Ok(Ok(body)) => body,
            Ok(Err(err)) => {
                if !is_offline_blocked(&err) {
                    tracing::warn!(
                        feed_id = %feed.id,
                        target_url = %target_url,
                        error = %err,
                        "Rejecting unverified <itunes:new-feed-url> migration target"
                    );
                }
                return false;
            }
            Err(_) => {
                tracing::warn!(
                    feed_id = %feed.id,
                    target_url = %target_url,
                    "Timed out verifying <itunes:new-feed-url> migration target"
                );
                return false;
            }
        };

        let target_clone = target_url.clone();
        let feed_type = feed.feed_type;
        let old_nat_key = roche_core::identity::feed_natural_key(feed.url.as_str());
        match tokio::task::spawn_blocking(move || {
            let parsed = parse_feed_xml(&target_body, Some(&target_clone), feed_type)?;
            if let Some(ref back_url) = parsed.new_feed_url
                && roche_core::identity::feed_natural_key(back_url) == old_nat_key
            {
                anyhow::bail!("target <itunes:new-feed-url> points back to original feed URL");
            }
            Ok::<(), anyhow::Error>(())
        })
        .await
        {
            Ok(Ok(())) => true,
            Ok(Err(err)) => {
                tracing::warn!(
                    feed_id = %feed.id,
                    target_url = %target_url,
                    error = %err,
                    "Rejecting invalid or circular <itunes:new-feed-url> target"
                );
                false
            }
            Err(_) => false,
        }
    }

    async fn maybe_persist_feed_migration<F: FeedFetcher>(
        repo: &FeedRepo<'_>,
        feed: &Feed,
        fetcher: &F,
        xml_new_feed_url: Option<&str>,
        permanent_redirect_url: Option<&Url>,
        conditional_cache: Option<&FeedConditionalCache>,
    ) -> Option<Url> {
        let verified_itunes_target = if let Some(candidate) =
            xml_new_feed_url.and_then(|u| Self::validate_migration_target_url(feed, u))
        {
            if Self::verify_itunes_new_feed_url(feed, &candidate, fetcher).await {
                Some(candidate)
            } else {
                None
            }
        } else {
            None
        };
        let target_url = verified_itunes_target.or_else(|| {
            permanent_redirect_url
                .and_then(|u| Self::validate_migration_target_url(feed, u.as_str()))
        })?;
        match repo.migrate_feed_url_from_expected(&feed.id, feed.url.as_str(), &target_url).await {
            Ok(true) => {
                if let Some(cache) = conditional_cache {
                    cache.invalidate(&feed.id);
                }
                tracing::info!(
                    feed_id = %feed.id,
                    old_url = %feed.url,
                    new_url = %target_url,
                    "Persisted permanent feed URL migration"
                );
                Some(target_url)
            }
            Ok(false) => None,
            Err(DbError::Conflict(_)) => {
                tracing::debug!(
                    feed_id = %feed.id,
                    target_url = %target_url,
                    "Skipping permanent feed URL migration because another subscription already owns the target URL"
                );
                None
            }
            Err(err) => {
                tracing::warn!(
                    feed_id = %feed.id,
                    target_url = %target_url,
                    error = %err,
                    "Failed to persist permanent feed URL migration"
                );
                None
            }
        }
    }

    #[expect(clippy::too_many_lines)]
    async fn poll_returning_inserted_with_cache<F: FeedFetcher>(
        repo: &FeedRepo<'_>,
        feed: &Feed,
        fetcher: &F,
        conditional_cache: Option<&FeedConditionalCache>,
        favicon_cooldown: Option<&FaviconDiscoveryCooldown>,
        allow_podcast_auto_detect: bool,
    ) -> std::result::Result<PollOutcome, PollError> {
        let cached = conditional_cache.and_then(|c| c.get_matching(feed));
        let (content, resp_etag, resp_last_modified, permanent_redirect_url) =
            match Self::fetch_feed_for_poll(feed, fetcher, cached.as_ref()).await? {
                ConditionalTextResponse::NotModified => {
                    let Some(prev) = cached else {
                        return Err(PollError::Upstream(anyhow::anyhow!(
                            "Upstream server returned HTTP 304 Not Modified to an unconditional request"
                        )));
                    };
                    if !repo.record_unchanged_poll_for_url(&feed.id, feed.url.as_str()).await? {
                        return Ok(PollOutcome {
                            feed_id: feed.id.clone(),
                            inserted: Vec::new(),
                            feed_title: prev.feed_title,
                            parsed_entries: 0,
                            unchanged: true,
                            fetch_full_content: false,
                        });
                    }
                    Self::maybe_discover_and_store_feed_icon(
                        repo,
                        feed,
                        None,
                        fetcher,
                        favicon_cooldown,
                    )
                    .await;
                    return Ok(PollOutcome {
                        feed_id: feed.id.clone(),
                        inserted: Vec::new(),
                        feed_title: prev.feed_title,
                        parsed_entries: prev.parsed_entries,
                        unchanged: true,
                        fetch_full_content: feed.feed_type == FeedType::Rss
                            && feed.fetch_full_content,
                    });
                }
                ConditionalTextResponse::Modified {
                    text,
                    etag,
                    last_modified,
                    permanent_redirect_url,
                } => (text, etag, last_modified, permanent_redirect_url),
            };

        let body_sha256: Option<[u8; 32]> = conditional_cache.map(|_| {
            let digest = Sha256::digest(content.as_bytes());
            let mut out = [0u8; 32];
            out.copy_from_slice(&digest);
            out
        });

        if let (Some(cache), Some(prev), Some(hash)) =
            (conditional_cache, cached.as_ref(), body_sha256)
            && hash == prev.body_sha256
        {
            if !repo.record_unchanged_poll_for_url(&feed.id, feed.url.as_str()).await? {
                return Ok(PollOutcome {
                    feed_id: feed.id.clone(),
                    inserted: Vec::new(),
                    feed_title: prev.feed_title.clone(),
                    parsed_entries: 0,
                    unchanged: true,
                    fetch_full_content: false,
                });
            }
            let migrated_url = Self::maybe_persist_feed_migration(
                repo,
                feed,
                fetcher,
                None,
                permanent_redirect_url.as_ref(),
                conditional_cache,
            )
            .await;
            if migrated_url.is_none() && (resp_etag.is_some() || resp_last_modified.is_some()) {
                cache.record(
                    &feed.id,
                    CachedFeedPoll {
                        etag: resp_etag.or_else(|| prev.etag.clone()),
                        last_modified: resp_last_modified.or_else(|| prev.last_modified.clone()),
                        ..prev.clone()
                    },
                );
            }
            let icon_feed = migrated_url.map_or(std::borrow::Cow::Borrowed(feed), |new_url| {
                let mut updated = feed.clone();
                updated.url = new_url;
                std::borrow::Cow::Owned(updated)
            });
            Self::maybe_discover_and_store_feed_icon(
                repo,
                icon_feed.as_ref(),
                None,
                fetcher,
                favicon_cooldown,
            )
            .await;
            return Ok(PollOutcome {
                feed_id: feed.id.clone(),
                inserted: Vec::new(),
                feed_title: prev.feed_title.clone(),
                parsed_entries: prev.parsed_entries,
                unchanged: true,
                fetch_full_content: feed.feed_type == FeedType::Rss && feed.fetch_full_content,
            });
        }

        let effective_allow_podcast_auto_detect = allow_podcast_auto_detect
            && feed.feed_type == FeedType::Rss
            && feed.last_polled.is_none();
        let feed_type = feed.feed_type;
        let feed_url = feed.url.clone();
        let include_shorts = feed.include_shorts;
        let parsed = tokio::task::spawn_blocking(move || {
            Self::parse_feed_content_for_url_detailed(
                feed_type,
                &content,
                Some(&feed_url),
                include_shorts,
                effective_allow_podcast_auto_detect,
            )
        })
        .await
        .map_err(|e| PollError::Upstream(anyhow::anyhow!("Feed parse task failed: {e}")))?
        .map_err(PollError::Upstream)?;

        let parsed_entries = parsed.batch.items.len();
        let feed_title = parsed.batch.title.clone().filter(|t| !t.trim().is_empty());
        let record_result = repo
            .record_poll_batch_for_url(
                &feed.id,
                feed.url.as_str(),
                &parsed.batch,
                parsed.auto_upgrade_to_podcast,
            )
            .await?;
        if record_result.skipped_stale {
            tracing::debug!(
                feed_id = %feed.id,
                stale_url = %feed.url,
                "Discarded stale feed poll result because feed URL changed or feed was removed mid-poll"
            );
            return Ok(PollOutcome {
                feed_id: feed.id.clone(),
                inserted: Vec::new(),
                feed_title,
                parsed_entries: 0,
                unchanged: true,
                fetch_full_content: false,
            });
        }
        let effective_feed_type = record_result.resolved_feed_type.unwrap_or(feed.feed_type);
        let effective_fetch_full_content =
            effective_feed_type == FeedType::Rss && record_result.fetch_full_content;

        let migrated_url = Self::maybe_persist_feed_migration(
            repo,
            feed,
            fetcher,
            parsed.new_feed_url.as_deref(),
            permanent_redirect_url.as_ref(),
            conditional_cache,
        )
        .await;

        let icon_feed = migrated_url.as_ref().map_or(std::borrow::Cow::Borrowed(feed), |new_url| {
            let mut updated = feed.clone();
            updated.url = new_url.clone();
            std::borrow::Cow::Owned(updated)
        });
        if parsed.batch.feed_thumbnail_url.as_deref().map(str::trim).is_none_or(str::is_empty) {
            Self::maybe_discover_and_store_feed_icon(
                repo,
                icon_feed.as_ref(),
                parsed.batch.site_url.as_deref(),
                fetcher,
                favicon_cooldown,
            )
            .await;
        } else if let Some(c) = favicon_cooldown {
            c.clear(
                &feed.id,
                icon_feed.url.as_str(),
                parsed.batch.site_url.as_deref().or(feed.site_url.as_deref()),
            );
        }

        if migrated_url.is_none()
            && let (Some(cache), Some(hash)) = (conditional_cache, body_sha256)
        {
            cache.record(
                &feed.id,
                CachedFeedPoll {
                    feed_url: feed.url.as_str().to_owned(),
                    feed_type: effective_feed_type,
                    include_shorts: feed.include_shorts,
                    include_filter: feed.podcast_settings.include_filter.clone(),
                    exclude_filter: feed.podcast_settings.exclude_filter.clone(),
                    min_duration_secs: feed.podcast_settings.min_duration_secs,
                    feed_created_at: feed.created_at,
                    etag: resp_etag,
                    last_modified: resp_last_modified,
                    body_sha256: hash,
                    parsed_entries,
                    feed_title: feed_title.clone(),
                },
            );
        }

        Ok(PollOutcome {
            feed_id: feed.id.clone(),
            inserted: record_result.inserted,
            feed_title,
            parsed_entries,
            unchanged: false,
            fetch_full_content: effective_fetch_full_content,
        })
    }

    #[cfg(test)]
    pub(crate) fn parse_feed_content(feed_type: FeedType, content: &str) -> Result<PollBatch> {
        Self::parse_feed_content_for_url(feed_type, content, None, false)
    }

    pub(crate) fn parse_feed_content_for_url(
        feed_type: FeedType,
        content: &str,
        feed_url: Option<&Url>,
        include_shorts: bool,
    ) -> Result<PollBatch> {
        Self::parse_feed_content_for_url_detailed(
            feed_type,
            content,
            feed_url,
            include_shorts,
            false,
        )
        .map(|parsed| parsed.batch)
    }

    fn parse_feed_content_for_url_detailed(
        feed_type: FeedType,
        content: &str,
        feed_url: Option<&Url>,
        include_shorts: bool,
        allow_podcast_auto_detect: bool,
    ) -> Result<ParsedPollOutcome> {
        let batch = parse_feed_xml(content, feed_url, feed_type)?;
        let new_feed_url = batch.new_feed_url.clone();
        let auto_upgrade_to_podcast = allow_podcast_auto_detect
            && feed_type == FeedType::Rss
            && batch.resolved_feed_type == FeedType::Podcast;
        let poll_batch = match batch.resolved_feed_type {
            FeedType::Rss | FeedType::Podcast => {
                // Respect the caller's feed_type when classifying items so an existing feed that
                // the user explicitly created or toggled to RSS keeps narrated posts as articles.
                // Do not pre-stamp `ContentType::Audio` for auto-upgrade candidates before the DB
                // transaction confirms the upgrade: `insert_new_poll_item_in_tx` promotes enclosures
                // whenever the DB-resolved `parent_feed_type == Some(FeedType::Podcast)`.
                let is_podcast_feed = feed_type == FeedType::Podcast;
                Self::map_rss_or_podcast_batch(batch, is_podcast_feed)
            }
            FeedType::Youtube => Self::map_youtube_batch(batch, feed_url, include_shorts),
            FeedType::Arxiv => Self::map_arxiv_batch(batch),
        };
        Ok(ParsedPollOutcome { batch: poll_batch, auto_upgrade_to_podcast, new_feed_url })
    }

    fn map_rss_or_podcast_batch(batch: ParsedFeedBatch, is_podcast_feed: bool) -> PollBatch {
        let episode_fallback_thumb = batch.episode_fallback_thumbnail_url;
        let parsed_items = batch
            .items
            .into_iter()
            .filter_map(|item| {
                let mut podcast_meta = item.podcast_episode_meta();
                let resolved_item_thumb =
                    item.effective_thumbnail_url(episode_fallback_thumb.as_deref());
                let raw_url = item.url?;
                let url = crate::util::media_urls::canonical_arxiv_abstract_url(&raw_url)
                    .unwrap_or(raw_url);
                let url_ct = classify_url(&url);
                let content_type = if is_podcast_feed && item.audio_url.is_some() {
                    ContentType::Audio
                } else if is_podcast_feed && item.video_url.is_some() {
                    ContentType::Video
                } else {
                    url_ct
                };
                let audio_url = item.audio_url.map(String::from).or_else(|| {
                    (content_type == ContentType::Audio).then(|| url.as_str().to_owned())
                });
                let video_url = item.video_url.map(String::from);
                if podcast_meta.video_url.is_none() {
                    podcast_meta.video_url.clone_from(&video_url);
                }
                let podcast_meta = (!podcast_meta.is_empty()).then_some(podcast_meta);
                let duration = (audio_url.is_some() || video_url.is_some())
                    .then_some(item.duration_secs)
                    .flatten();
                let clean_desc = if item.description.trim().is_empty() {
                    String::new()
                } else {
                    HtmlSanitizer::clean_with_base(&item.description, Some(&url))
                };
                let content_html = item
                    .content_html
                    .as_deref()
                    .map(|raw| {
                        if raw == item.description {
                            clean_desc.clone()
                        } else {
                            HtmlSanitizer::clean_with_base(raw, Some(&url))
                        }
                    })
                    .filter(|h| !h.trim().is_empty())
                    .or_else(|| Some(clean_desc.clone()));
                let thumbnail_url = resolved_item_thumb
                    .or_else(|| {
                        item.content_html.as_deref().or(Some(item.description.as_str())).and_then(
                            |raw| {
                                roche_core::media_urls::extract_first_image_url_with_base(
                                    raw,
                                    Some(&url),
                                )
                            },
                        )
                    })
                    .or_else(|| youtube_thumbnail_url(&url));
                let summary =
                    HtmlSanitizer::plain_text_excerpt_from_clean(&clean_desc, MAX_SUMMARY_CHARS);
                Some(PollItemCandidate {
                    title: item.title,
                    url,
                    guid: item.guid,
                    creators: item.authors,
                    published_at: item.published_at,
                    summary,
                    content_html,
                    thumbnail_url,
                    audio_url,
                    video_url,
                    duration,
                    podcast_meta,
                    content_type,
                    has_shared_url: item.has_shared_url,
                })
            })
            .take(MAX_ITEMS_PER_POLL)
            .collect();
        PollBatch {
            title: Some(batch.title.unwrap_or_default()),
            description: Some(HtmlSanitizer::plain_text_truncate(
                batch.description.as_deref().unwrap_or(""),
                MAX_SUMMARY_CHARS,
            )),
            language: Some(batch.language.unwrap_or_default()),
            site_url: batch.site_url.map(String::from),
            feed_thumbnail_url: batch.feed_thumbnail_url,
            items: parsed_items,
        }
    }

    fn map_youtube_batch(
        batch: ParsedFeedBatch,
        feed_url: Option<&Url>,
        include_shorts: bool,
    ) -> PollBatch {
        let site_url = batch.site_url.map(String::from).or_else(|| {
            feed_url
                .and_then(|u| crate::util::media_urls::extract_youtube_channel_id(u.as_str()))
                .map(|cid| format!("https://www.youtube.com/channel/{cid}"))
        });
        let channel_author_fallback =
            batch.title.as_deref().map(str::trim).filter(|s| !s.is_empty()).map(ToOwned::to_owned);
        let parsed_items = batch
            .items
            .into_iter()
            .filter(|video| include_shorts || !video.is_short)
            .filter_map(|video| {
                let watch_url = video.url?;
                let clean_desc = if video.is_youtube_plain_description {
                    format_strict_plain_text_description_html(&video.description)
                } else if let Some(ref raw_content) = video.content_html {
                    format_plain_text_description_html(raw_content)
                } else {
                    format_plain_text_description_html(&video.description)
                };
                let summary =
                    HtmlSanitizer::plain_text_excerpt_from_clean(&clean_desc, MAX_SUMMARY_CHARS);
                let thumbnail_url =
                    video.thumbnail_url.or_else(|| youtube_thumbnail_url(&watch_url));
                let creators = if video.authors.is_empty() {
                    channel_author_fallback.clone().into_iter().collect()
                } else {
                    video.authors
                };
                Some(PollItemCandidate {
                    title: video.title,
                    url: watch_url,
                    guid: None,
                    creators,
                    published_at: video.published_at,
                    content_html: (!clean_desc.is_empty()).then_some(clean_desc),
                    thumbnail_url,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    summary,
                    content_type: ContentType::Video,
                    has_shared_url: false,
                })
            })
            .take(MAX_ITEMS_PER_POLL)
            .collect();
        PollBatch {
            title: Some(batch.title.unwrap_or_default()),
            description: None,
            language: None,
            site_url,
            feed_thumbnail_url: None,
            items: parsed_items,
        }
    }

    fn map_arxiv_batch(batch: ParsedFeedBatch) -> PollBatch {
        let site_url =
            batch.site_url.map(String::from).or_else(|| Some("https://arxiv.org/".to_owned()));
        let parsed_items = batch
            .items
            .into_iter()
            .filter_map(|paper| {
                let url = paper.url?;
                let summary = HtmlSanitizer::plain_text_truncate(
                    &roche_core::math::normalize_plain_text(&paper.description),
                    MAX_SUMMARY_CHARS,
                );
                Some(PollItemCandidate {
                    title: paper.title,
                    url,
                    guid: None,
                    creators: paper.authors,
                    published_at: paper.published_at,
                    content_html: paper.content_html,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    summary,
                    content_type: ContentType::Paper,
                    has_shared_url: false,
                })
            })
            .take(MAX_ITEMS_PER_POLL)
            .collect();
        PollBatch {
            title: Some(batch.title.unwrap_or_default()),
            description: None,
            language: None,
            site_url,
            feed_thumbnail_url: None,
            items: parsed_items,
        }
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::pin::Pin;

    use super::*;

    struct StaticFetcher {
        xml: String,
    }

    impl FeedFetcher for StaticFetcher {
        fn fetch_feed(&self, _url: &Url) -> impl std::future::Future<Output = Result<String>> {
            std::future::ready(Ok(self.xml.clone()))
        }
    }

    #[tokio::test]
    async fn test_poll_feed_with_trait_fetcher_populates_metadata_and_items() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://example.com/feed.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();

        let fetcher = StaticFetcher {
            xml: r#"<?xml version="1.0" encoding="UTF-8" ?>
            <rss version="2.0">
            <channel>
                <title>Example Channel</title>
                <link>https://example.com</link>
                <description>Desc</description>
                <language>en</language>
                <item>
                    <title>Trait Tested Post</title>
                    <link>https://example.com/post-1</link>
                    <description><![CDATA[<script>evil()</script><p>Safe Body</p>]]></description>
                </item>
                <item>
                    <title>SSRF Item Dropped</title>
                    <link>http://127.0.0.1:8080/internal</link>
                    <description>Should be skipped</description>
                </item>
            </channel>
            </rss>"#
                .to_string(),
        };

        FeedIngester::poll(&db.feeds(), &feed, &fetcher).await.unwrap();

        let items = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Trait Tested Post");
        assert_eq!(items[0].url.as_str(), "https://example.com/post-1");
        assert_eq!(items[0].summary.as_deref(), Some("Safe Body"));
        assert_eq!(items[0].content_html.as_deref(), Some("<p>Safe Body</p>"));

        let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert!(updated_feed.last_polled.is_some());
        assert_eq!(updated_feed.title.as_deref(), Some("Example Channel"));
        assert_eq!(updated_feed.description.as_deref(), Some("Desc"));
        assert_eq!(updated_feed.language.as_deref(), Some("en"));
    }

    #[tokio::test]
    async fn test_rss_url_classification_and_orphan_file_cleanup_on_db_error() {
        struct PdfCapableFetcher;
        impl FeedFetcher for PdfCapableFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl std::future::Future<Output = Result<String>> {
                std::future::ready(Ok(r#"<?xml version="1.0" encoding="UTF-8" ?>
                <rss version="2.0">
                <channel>
                    <title>Mixed Feed</title>
                    <link>https://example.com</link>
                    <description>Mixed</description>
                    <item>
                        <title>Video Link</title>
                        <link>https://www.youtube.com/watch?v=dQw4w9WgXcQ</link>
                        <description>Vid</description>
                    </item>
                    <item>
                        <title>Arxiv Link</title>
                        <link>https://arxiv.org/abs/2301.07041</link>
                        <description>Paper</description>
                    </item>
                    <item>
                        <title>Direct PDF Link</title>
                        <link>https://example.com/doc.pdf</link>
                        <description>PDF</description>
                    </item>
                    <item>
                        <title>Podcast Episode</title>
                        <link>https://example.com/episodes/42</link>
                        <description>Audio show notes</description>
                        <enclosure url="https://cdn.example.com/ep42.mp3" length="50000000" type="audio/mpeg"/>
                    </item>
                </channel>
                </rss>"#
                    .to_string()))
            }

            fn fetch_pdf(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = Result<Option<Vec<u8>>>> {
                std::future::ready(Ok(Some(b"%PDF-1.5\n%test-pdf\n%%EOF".to_vec())))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://example.com/mixed.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();

        let temp_dir =
            std::env::temp_dir().join(format!("roche-sched-test-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let sem = Arc::new(Semaphore::new(4));
        let ctx = MediaIngestContext {
            db: &db,
            media_store: &store,
            video_downloader: None,
            download_semaphore: Some(&sem),
            fetcher: &PdfCapableFetcher,
            auto_download_videos: false,
        };

        FeedIngester::poll_and_record(&ctx, &feed, "test").await.unwrap();

        let items = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(items.len(), 4);
        let by_title: std::collections::HashMap<_, _> =
            items.iter().map(|i| (i.title.as_str(), i)).collect();
        assert_eq!(by_title["Video Link"].content_type, ContentType::Video);
        assert_eq!(by_title["Arxiv Link"].content_type, ContentType::Paper);
        assert_eq!(by_title["Direct PDF Link"].content_type, ContentType::Pdf);
        // Audio enclosures on an RSS feed remain narrated Articles (explicit opt-in for Podcasts)
        assert_eq!(by_title["Podcast Episode"].content_type, ContentType::Article);
        assert_eq!(by_title["Podcast Episode"].entry_kind, crate::domain::EntryKind::Article);
        assert_eq!(
            by_title["Podcast Episode"].audio_url.as_deref(),
            Some("https://cdn.example.com/ep42.mp3")
        );
        assert_eq!(by_title["Podcast Episode"].url.as_str(), "https://example.com/episodes/42");

        assert_eq!(db.media().list_for_item(&by_title["Arxiv Link"].id).await.unwrap().len(), 1);
        assert_eq!(
            db.media().list_for_item(&by_title["Direct PDF Link"].id).await.unwrap().len(),
            1
        );

        sqlx::query("DROP TABLE entry_media").execute(db.pool()).await.unwrap();
        let pdf_url = Url::parse("https://example.com/orphan.pdf").unwrap();
        FeedIngester::ingest_item_media(&ctx, "non-existent-item", ContentType::Pdf, &pdf_url)
            .await;
        assert!(!temp_dir.join("pdfs/non-existent-item.pdf").exists());

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_ingest_items_concurrently_bounds_active_workers_to_four() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct ConcurrencyProbeFetcher {
            active: Arc<AtomicUsize>,
            peak: Arc<AtomicUsize>,
        }

        impl FeedFetcher for ConcurrencyProbeFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl std::future::Future<Output = Result<String>> {
                std::future::ready(Ok(String::new()))
            }

            fn fetch_pdf(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = Result<Option<Vec<u8>>>> {
                let active = Arc::clone(&self.active);
                let peak = Arc::clone(&self.peak);
                async move {
                    let cur = active.fetch_add(1, Ordering::SeqCst) + 1;
                    peak.fetch_max(cur, Ordering::SeqCst);
                    tokio::time::sleep(Duration::from_millis(15)).await;
                    active.fetch_sub(1, Ordering::SeqCst);
                    Ok(Some(b"%PDF-1.5\n%bounded-test\n%%EOF".to_vec()))
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://example.com/papers.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();

        let batch_items: Vec<PollItemCandidate> = (0..12)
            .map(|idx| PollItemCandidate {
                title: format!("Paper {idx}"),
                url: Url::parse(&format!("https://example.com/paper-{idx}.pdf")).unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: format!("Summary {idx}"),
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Pdf,
                has_shared_url: false,
            })
            .collect();
        let inserted = db
            .feeds()
            .record_poll_batch(
                &feed.id,
                &PollBatch {
                    title: Some("Papers".to_string()),
                    items: batch_items,
                    ..PollBatch::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(inserted.len(), 12);

        let temp_dir =
            std::env::temp_dir().join(format!("roche-bounded-ingest-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let active = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let fetcher = ConcurrencyProbeFetcher { active, peak: Arc::clone(&peak) };
        let ctx = MediaIngestContext {
            db: &db,
            media_store: &store,
            video_downloader: None,
            download_semaphore: None,
            fetcher: &fetcher,
            auto_download_videos: false,
        };

        FeedIngester::ingest_items_concurrently(&ctx, &inserted).await;

        let observed_peak = peak.load(Ordering::SeqCst);
        assert!(
            (2..=4).contains(&observed_peak),
            "Expected bounded concurrency between 2 and 4, got {observed_peak}"
        );
        for (item_id, _) in &inserted {
            assert_eq!(db.media().list_for_item(item_id).await.unwrap().len(), 1);
        }

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_arxiv_poll_preserves_separate_authors_in_creators_json() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>arXiv cs.LG</title>
          <entry>
            <id>http://arxiv.org/abs/2401.12345v1</id>
            <title>Distributed Consensus Revisited</title>
            <summary>We study multi-author consensus.</summary>
            <author><name>Alice Smith</name></author>
            <author><name>Bob Jones</name></author>
            <link rel="alternate" type="text/html" href="https://arxiv.org/abs/2401.12345"/>
          </entry>
        </feed>"#;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url =
            Url::parse("https://export.arxiv.org/api/query?search_query=cat:cs.LG").unwrap();
        let feed = db.feeds().create(FeedType::Arxiv, &feed_url, None, None).await.unwrap();
        let batch = FeedIngester::parse_feed_content(FeedType::Arxiv, xml).unwrap();
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
        assert_eq!(inserted.len(), 1);
        let item_id = &inserted[0].0;

        let creators_json: String =
            sqlx::query_scalar("SELECT creators_json FROM entries WHERE id = ?")
                .bind(item_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(creators_json, r#"["Alice Smith","Bob Jones"]"#);

        let item = db.items().get(item_id).await.unwrap().unwrap();
        assert_eq!(item.author.as_deref(), Some("Alice Smith, Bob Jones"));
    }

    #[tokio::test]
    async fn test_podcast_vs_rss_feed_audio_enclosure_classification() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8" ?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Mixed Audio Show</title>
            <link>https://show.example.com</link>
            <description>Episodes and notes</description>
            <item>
                <title>Narrated Post</title>
                <link>https://show.example.com/p/narrated</link>
                <description>Post with audio</description>
                <itunes:duration>15:00</itunes:duration>
                <enclosure url="https://cdn.show.example.com/narrated.mp3" length="12345" type="audio/mpeg"/>
            </item>
            <item>
                <title>Text Only Announcement</title>
                <link>https://show.example.com/p/text-only</link>
                <description>No enclosure</description>
                <itunes:duration>05:00</itunes:duration>
            </item>
        </channel>
        </rss>"#;

        let db = Db::connect("sqlite::memory:").await.unwrap();

        // 1. RSS feed keeps narrated post as Article with preserved audio_url + duration
        let rss_url = Url::parse("https://show.example.com/rss.xml").unwrap();
        let rss_feed = db.feeds().create(FeedType::Rss, &rss_url, None, None).await.unwrap();
        let rss_batch = FeedIngester::parse_feed_content(FeedType::Rss, xml).unwrap();
        let rss_ids = db.feeds().record_poll_batch(&rss_feed.id, &rss_batch).await.unwrap();
        assert_eq!(rss_ids.len(), 2);
        let rss_narrated = db.items().get(&rss_ids[0].0).await.unwrap().unwrap();
        assert_eq!(rss_narrated.content_type, ContentType::Article);
        assert_eq!(rss_narrated.entry_kind, crate::domain::EntryKind::Article);
        assert_eq!(
            rss_narrated.audio_url.as_deref(),
            Some("https://cdn.show.example.com/narrated.mp3")
        );
        assert_eq!(rss_narrated.duration, Some(900));
        let rss_text = db.items().get(&rss_ids[1].0).await.unwrap().unwrap();
        assert_eq!(rss_text.content_type, ContentType::Article);
        assert!(rss_text.audio_url.is_none());
        assert!(rss_text.duration.is_none());

        // 2. Explicit Podcast feed classifies audio item as PodcastEpisode/Audio, text post stays Article
        let pod_db = Db::connect("sqlite::memory:").await.unwrap();
        let pod_url = Url::parse("https://show.example.com/podcast.xml").unwrap();
        let pod_feed =
            pod_db.feeds().create(FeedType::Podcast, &pod_url, None, None).await.unwrap();
        let pod_batch = FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
        let pod_ids = pod_db.feeds().record_poll_batch(&pod_feed.id, &pod_batch).await.unwrap();
        assert_eq!(pod_ids.len(), 2);
        let pod_ep = pod_db.items().get(&pod_ids[0].0).await.unwrap().unwrap();
        assert_eq!(pod_ep.content_type, ContentType::Audio);
        assert_eq!(pod_ep.entry_kind, crate::domain::EntryKind::PodcastEpisode);
        assert_eq!(pod_ep.audio_url.as_deref(), Some("https://cdn.show.example.com/narrated.mp3"));
        assert_eq!(pod_ep.duration, Some(900));
        let pod_text = pod_db.items().get(&pod_ids[1].0).await.unwrap().unwrap();
        assert_eq!(pod_text.content_type, ContentType::Article);
        assert_eq!(pod_text.entry_kind, crate::domain::EntryKind::Article);
        assert!(pod_text.audio_url.is_none());
        assert!(pod_text.duration.is_none());
    }

    #[tokio::test]
    async fn test_repoll_upgrades_existing_item_html_when_richer_without_clobbering_full_text() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://proofsandprompts.com/feed/").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();

        let legacy_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">
        <channel>
            <title>Proofs and Prompts</title>
            <link>https://proofsandprompts.com</link>
            <item>
                <title>A mathematical community?</title>
                <link>https://proofsandprompts.com/2026/11/22/a-mathematical-community/</link>
                <content:encoded><![CDATA[<p><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a>, Emeritus</p><p>Body text.</p>]]></content:encoded>
            </item>
        </channel>
        </rss>"#;
        let first_batch = FeedIngester::parse_feed_content(FeedType::Rss, legacy_xml).unwrap();
        let inserted = db.feeds().record_poll_batch(&feed.id, &first_batch).await.unwrap();
        assert_eq!(inserted.len(), 1);
        let item_id = &inserted[0].0;
        let initial = db.items().get(item_id).await.unwrap().unwrap();
        assert!(!initial.content_html.as_deref().unwrap().contains("<em>"));

        // Re-polling with semantic `author-line` class upgrades stored HTML via pick_richer_text.
        let semantic_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">
        <channel>
            <title>Proofs and Prompts</title>
            <link>https://proofsandprompts.com</link>
            <item>
                <title>A mathematical community?</title>
                <link>https://proofsandprompts.com/2026/11/22/a-mathematical-community/</link>
                <content:encoded><![CDATA[<p class="author-line wp-block-paragraph"><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a>, Emeritus</p><p>Body text.</p>]]></content:encoded>
            </item>
        </channel>
        </rss>"#;
        let second_batch = FeedIngester::parse_feed_content(FeedType::Rss, semantic_xml).unwrap();
        let reinserted = db.feeds().record_poll_batch(&feed.id, &second_batch).await.unwrap();
        assert!(reinserted.is_empty());
        let upgraded = db.items().get(item_id).await.unwrap().unwrap();
        assert!(
            upgraded
                .content_html
                .as_deref()
                .unwrap()
                .contains("<p><em><a href=\"https://www.jm-kantor.fr/\"")
        );

        // A shorter teaser on a later poll must NOT clobber the richer stored HTML.
        let teaser_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
        <channel>
            <title>Proofs and Prompts</title>
            <link>https://proofsandprompts.com</link>
            <item>
                <title>A mathematical community?</title>
                <link>https://proofsandprompts.com/2026/11/22/a-mathematical-community/</link>
                <description>Short teaser.</description>
            </item>
        </channel>
        </rss>"#;
        let third_batch = FeedIngester::parse_feed_content(FeedType::Rss, teaser_xml).unwrap();
        let _ = db.feeds().record_poll_batch(&feed.id, &third_batch).await.unwrap();
        let preserved = db.items().get(item_id).await.unwrap().unwrap();
        assert_eq!(preserved.content_html, upgraded.content_html);
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines, clippy::items_after_statements)]
    async fn test_conditional_cache_handles_304_not_modified_and_identical_body_short_circuit() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct ConditionalMockFetcher {
            xml: String,
            etag: String,
            calls: AtomicUsize,
            not_modified_hits: AtomicUsize,
            send_304: std::sync::atomic::AtomicBool,
        }

        impl FeedFetcher for ConditionalMockFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = Result<String>> + Send {
                std::future::ready(Ok(self.xml.clone()))
            }

            fn fetch_feed_conditional(
                &self,
                _url: &Url,
                validators: FeedFetchValidators<'_>,
            ) -> impl Future<Output = Result<ConditionalTextResponse>> + Send {
                self.calls.fetch_add(1, Ordering::SeqCst);
                if self.send_304.load(Ordering::SeqCst)
                    && validators.etag == Some(self.etag.as_str())
                {
                    self.not_modified_hits.fetch_add(1, Ordering::SeqCst);
                    return std::future::ready(Ok(ConditionalTextResponse::NotModified));
                }
                std::future::ready(Ok(ConditionalTextResponse::Modified {
                    text: self.xml.clone(),
                    etag: Some(self.etag.clone()),
                    last_modified: Some("Mon, 23 Nov 2026 12:00:00 GMT".to_owned()),
                    permanent_redirect_url: None,
                }))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://cond.example.com/feed.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Cond"), None).await.unwrap();
        let cache = FeedConditionalCache::new();
        let fetcher = ConditionalMockFetcher {
            xml: r#"<?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel><title>Cond</title>
                <item><title>Post 1</title><link>https://cond.example.com/1</link><description>Hello</description></item>
                </channel></rss>"#
                .to_owned(),
            etag: "\"v1\"".to_owned(),
            calls: AtomicUsize::new(0),
            not_modified_hits: AtomicUsize::new(0),
            send_304: std::sync::atomic::AtomicBool::new(false),
        };

        // 1. Initial poll ingests item and populates cache.
        let out1 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed,
            "scheduled",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(out1.inserted.len(), 1);
        assert_eq!(out1.parsed_entries, 1);
        assert!(!out1.unchanged);

        let polled_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert!(polled_feed.last_polled.is_some());

        // 2. Identical 200 OK body short-circuits via SHA-256 without re-inserting.
        let out2 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &polled_feed,
            "scheduled",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(out2.inserted.is_empty());
        assert_eq!(out2.parsed_entries, 1);
        assert!(out2.unchanged);

        // 3. Server honoring If-None-Match returns 304 Not Modified and still refreshes last_polled.
        fetcher.send_304.store(true, Ordering::SeqCst);
        let out3 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &polled_feed,
            "scheduled",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(out3.inserted.is_empty());
        assert_eq!(out3.parsed_entries, 1);
        assert!(out3.unchanged);
        assert_eq!(fetcher.not_modified_hits.load(Ordering::SeqCst), 1);

        // 4. Deleting and re-subscribing to the same URL produces the same deterministic feed ID
        //    with `last_polled = None`; stale cache entries must be bypassed so items re-ingest.
        assert!(db.feeds().delete(&feed.id).await.unwrap());
        let resubscribed =
            db.feeds().create(FeedType::Rss, &feed_url, Some("Cond"), None).await.unwrap();
        assert_eq!(resubscribed.id, feed.id);
        assert!(resubscribed.last_polled.is_none());
        let out4 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &resubscribed,
            "scheduled",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(out4.inserted.len(), 1);
        assert!(!out4.unchanged);

        // 5. An unexpected 304 Not Modified to an unconditional request (empty cache) fails as an
        //    upstream error instead of being treated as a healthy poll.
        struct Always304Fetcher;
        impl FeedFetcher for Always304Fetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
            }

            fn fetch_feed_conditional(
                &self,
                _url: &Url,
                _validators: FeedFetchValidators<'_>,
            ) -> impl Future<Output = Result<ConditionalTextResponse>> + Send {
                std::future::ready(Ok(ConditionalTextResponse::NotModified))
            }
        }
        let fresh_cache = FeedConditionalCache::new();
        let err = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &Always304Fetcher,
            &resubscribed,
            "scheduled",
            false,
            PollXmlCacheOptions::ConditionalCache(&fresh_cache),
        )
        .await
        .err()
        .expect("unexpected 304 on unconditional poll must fail");
        assert!(matches!(err, PollError::Upstream(_)));
    }

    #[tokio::test]
    async fn test_poll_db_errors_classified_and_scrubbed_in_last_error() {
        use roche_core::boards::{BoardSourceSpec, HackerNewsSection};

        struct SingleItemFetcher;
        impl FeedFetcher for SingleItemFetcher {
            fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> + Send {
                let s = url.as_str().to_owned();
                async move {
                    if s.contains("topstories.json") {
                        Ok("[101]".to_owned())
                    } else if s.contains("/item/101.json") {
                        Ok(r#"{"id":101,"type":"story","title":"Board Story","url":"https://example.org/story","by":"alice","score":10,"descendants":1,"time":1732300000}"#.to_owned())
                    } else {
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                            <rss version="2.0"><channel>
                              <title>DB Error Feed</title>
                              <link>https://example.org/</link>
                              <item>
                                <title>Item 1</title>
                                <link>https://example.org/item-1</link>
                              </item>
                            </channel></rss>"#
                            .to_owned())
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let spec = BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();
        let feed_url = Url::parse("https://example.org/feed.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Feed"), None).await.unwrap();

        // Force SQLite errors with sensitive internal detail during batch persistence while
        // allowing `boards.last_error` / `feed_sources.last_error` updates to succeed.
        sqlx::query(
            "CREATE TRIGGER fail_board_item_insert BEFORE INSERT ON board_items
             BEGIN SELECT RAISE(ABORT, 'internal path /var/lib/roche/secret.sqlite'); END",
        )
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "CREATE TRIGGER fail_feed_item_insert BEFORE INSERT ON collection_entries
             BEGIN SELECT RAISE(ABORT, 'internal path /var/lib/roche/secret.sqlite'); END",
        )
        .execute(db.pool())
        .await
        .unwrap();

        let board_err =
            BoardIngester::poll_and_record(&db, &SingleItemFetcher, &board, "manual_refresh", true)
                .await
                .unwrap_err();
        assert!(
            matches!(board_err, PollError::Database(_)),
            "DB write failure must be classified as PollError::Database, got: {board_err}"
        );
        let board_after = db.boards().get(&board.id).await.unwrap().unwrap();
        let board_last_err = board_after.last_error.as_deref().unwrap_or("");
        assert_eq!(board_last_err, "An unexpected database error occurred");
        assert!(!board_last_err.contains("secret.sqlite"));

        let feed_err = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &SingleItemFetcher,
            &feed,
            "manual_refresh",
            true,
            PollXmlCacheOptions::None,
        )
        .await
        .err()
        .expect("feed poll must fail on DB trigger error");
        assert!(
            matches!(feed_err, PollError::Database(_)),
            "DB write failure must be classified as PollError::Database, got: {feed_err}"
        );
        let feed_after = db.feeds().get(&feed.id).await.unwrap().unwrap();
        let feed_last_err = feed_after.last_error.as_deref().unwrap_or("");
        assert_eq!(feed_last_err, "An unexpected database error occurred");
        assert!(!feed_last_err.contains("secret.sqlite"));
    }

    #[tokio::test]
    async fn test_offline_feed_fetcher_blocks_all_fetch_methods() {
        let fetcher = OfflineFeedFetcher;
        let url =
            Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890").unwrap();

        let feed_err = FeedFetcher::fetch_feed(&fetcher, &url).await.unwrap_err();
        assert!(
            matches!(
                feed_err.downcast_ref::<HttpFetchError>(),
                Some(HttpFetchError::OfflineModeBlocked { .. })
            ),
            "expected OfflineModeBlocked, got: {feed_err}"
        );

        let cond_err =
            FeedFetcher::fetch_feed_conditional(&fetcher, &url, FeedFetchValidators::default())
                .await
                .unwrap_err();
        assert!(
            matches!(
                cond_err.downcast_ref::<HttpFetchError>(),
                Some(HttpFetchError::OfflineModeBlocked { .. })
            ),
            "expected OfflineModeBlocked, got: {cond_err}"
        );

        let html_err = FeedFetcher::fetch_html(&fetcher, &url).await.unwrap_err();
        assert!(
            matches!(
                html_err.downcast_ref::<HttpFetchError>(),
                Some(HttpFetchError::OfflineModeBlocked { .. })
            ),
            "expected OfflineModeBlocked, got: {html_err}"
        );

        let pdf_err = FeedFetcher::fetch_pdf(&fetcher, &url).await.unwrap_err();
        assert!(
            matches!(
                pdf_err.downcast_ref::<HttpFetchError>(),
                Some(HttpFetchError::OfflineModeBlocked { .. })
            ),
            "expected OfflineModeBlocked, got: {pdf_err}"
        );

        let probe_err = FeedFetcher::probe_favicon(&fetcher, &url).await.unwrap_err();
        assert!(
            matches!(
                probe_err.downcast_ref::<HttpFetchError>(),
                Some(HttpFetchError::OfflineModeBlocked { .. })
            ),
            "expected OfflineModeBlocked, got: {probe_err}"
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_youtube_poll_shorts_filtering_description_formatting_duration_and_no_auto_download()
     {
        use std::sync::atomic::{AtomicUsize, Ordering};

        use crate::media::ytdlp::{VideoDownloader, VideoMetadata};

        struct CountingDownloader(Arc<AtomicUsize>);
        impl VideoDownloader for CountingDownloader {
            fn check_version<'a>(
                &'a self,
            ) -> Pin<Box<dyn Future<Output = Result<Option<String>>> + Send + 'a>> {
                Box::pin(std::future::ready(Ok(Some("mock".to_owned()))))
            }

            fn download_for_item<'a>(
                &'a self,
                _media_repo: &'a crate::db::MediaRepo<'_>,
                _item_id: &'a str,
                _url: &'a Url,
            ) -> Pin<
                Box<
                    dyn Future<Output = Result<(Vec<crate::db::Media>, VideoMetadata)>> + Send + 'a,
                >,
            > {
                self.0.fetch_add(1, Ordering::SeqCst);
                Box::pin(std::future::ready(Err(anyhow::anyhow!(
                    "yt-dlp must not run when auto_download_videos is false"
                ))))
            }
        }

        struct YouTubeFeedAndWatchFetcher {
            xml: String,
            watch_html: HashMap<String, String>,
        }
        impl FeedFetcher for YouTubeFeedAndWatchFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = Result<String>> + Send {
                std::future::ready(Ok(self.xml.clone()))
            }

            fn fetch_html(&self, url: &Url) -> impl Future<Output = Result<Option<String>>> + Send {
                std::future::ready(Ok(self.watch_html.get(url.as_str()).cloned()))
            }
        }

        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <title>3Blue1Brown</title>
         <entry>
          <id>yt:video:longVid0001</id>
          <yt:videoId>longVid0001</yt:videoId>
          <title>Linear Transformations</title>
          <link rel="alternate" href="https://www.youtube.com/watch?v=longVid0001"/>
          <author><name>Grant Sanderson</name></author>
          <media:group>
           <media:description>Read notes at https://3blue1brown.com/lessons.
Line 2 &amp; &lt;math&gt;

Second paragraph.</media:description>
           <media:thumbnail url="https://i2.ytimg.com/vi/longVid0001/hqdefault.jpg"/>
          </media:group>
         </entry>
         <entry>
          <id>yt:video:shortVid002</id>
          <yt:videoId>shortVid002</yt:videoId>
          <title>60s Proof</title>
          <link rel="alternate" href="https://www.youtube.com/shorts/shortVid002"/>
          <media:group>
           <media:description>Quick short</media:description>
          </media:group>
         </entry>
        </feed>"#
            .to_owned();

        let watch_html = HashMap::from([
            (
                "https://www.youtube.com/watch?v=longVid0001".to_owned(),
                r#"<html><head><meta itemprop="duration" content="PT15M33S"></head></html>"#
                    .to_owned(),
            ),
            (
                "https://www.youtube.com/watch?v=shortVid002".to_owned(),
                r#"<html><body><script>var p={"videoDetails":{"lengthSeconds":"58"}};</script></body></html>"#
                    .to_owned(),
            ),
        ]);
        let fetcher = YouTubeFeedAndWatchFetcher { xml, watch_html };
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
        )
        .unwrap();
        let feed = db.feeds().create(FeedType::Youtube, &feed_url, None, None).await.unwrap();
        assert!(!feed.include_shorts);

        let temp_dir =
            std::env::temp_dir().join(format!("roche-yt-ingest-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let dl_calls = Arc::new(AtomicUsize::new(0));
        let downloader = DynVideoDownloader::new(CountingDownloader(Arc::clone(&dl_calls)));
        let cache = FeedConditionalCache::new();
        let ctx = MediaIngestContext {
            db: &db,
            media_store: &store,
            video_downloader: Some(&downloader),
            download_semaphore: None,
            fetcher: &fetcher,
            auto_download_videos: false,
        };

        // 1. Default poll (include_shorts=false) skips Short, formats description, fetches duration, never calls yt-dlp
        let out1 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed,
            "test",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(out1.inserted.len(), 1);
        FeedIngester::ingest_items_concurrently(&ctx, &out1.inserted).await;
        assert_eq!(dl_calls.load(Ordering::SeqCst), 0);

        let items1 = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(items1.len(), 1);
        let long_item = &items1[0];
        assert_eq!(long_item.title, "Linear Transformations");
        assert_eq!(long_item.author.as_deref(), Some("Grant Sanderson"));
        assert_eq!(long_item.duration, Some(933));
        assert!(
            db.media().list_for_item(&long_item.id).await.unwrap().is_empty(),
            "lightweight duration metadata must keep local_path = NULL"
        );
        let html = long_item.content_html.as_deref().unwrap();
        assert!(html.contains("<p>Read notes at <a href=\"https://3blue1brown.com/lessons\""));
        assert!(html.contains("<br>"));
        assert!(html.contains("</p><p>Second paragraph.</p>"));

        // 2. Enabling include_shorts invalidates conditional cache and ingests the Short with canonical watch?v= URL
        assert!(
            db.feeds()
                .update_with_options(
                    &feed.id,
                    crate::db::UpdateFeedParams {
                        include_shorts: Some(true),
                        ..crate::db::UpdateFeedParams::default()
                    },
                )
                .await
                .unwrap()
        );
        let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert!(updated_feed.include_shorts);
        let out2 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &updated_feed,
            "test",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(!out2.unchanged);
        assert_eq!(out2.inserted.len(), 1);
        FeedIngester::ingest_items_concurrently(&ctx, &out2.inserted).await;
        assert_eq!(dl_calls.load(Ordering::SeqCst), 0);

        let items2 = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(items2.len(), 2);
        let short_item = items2.iter().find(|i| i.title == "60s Proof").unwrap();
        assert_eq!(short_item.url.as_str(), "https://www.youtube.com/watch?v=shortVid002");
        assert_eq!(short_item.author.as_deref(), Some("3Blue1Brown"));
        assert_eq!(short_item.duration, Some(58));

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_conditional_cache_does_not_skip_healing_placeholder_feed_title() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
        )
        .unwrap();
        let feed = db.feeds().create(FeedType::Youtube, &feed_url, None, None).await.unwrap();
        let fetcher = StaticFetcher {
            xml: r#"<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
              <title>3Blue1Brown</title>
            </feed>"#
                .to_owned(),
        };
        let cache = FeedConditionalCache::new();

        // Warm conditional cache with a real feed title
        let out1 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed,
            "test",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(!out1.unchanged);
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("3Blue1Brown")
        );

        // Simulate feed_title reverting to a URL placeholder in DB
        sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
            .bind(feed_url.as_str())
            .bind(&feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        let poisoned = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(poisoned.title.as_deref(), Some(feed_url.as_str()));

        // Next poll with the same cache must NOT short-circuit and must heal the title
        let out2 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &poisoned,
            "test",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(!out2.unchanged);
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
            Some("3Blue1Brown")
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_feed_fetch_full_content_replaces_summary_and_preserves_longer_feed_body() {
        struct FullArticleMockFetcher {
            xml: String,
            pages: HashMap<String, String>,
            html_calls: Arc<std::sync::atomic::AtomicUsize>,
        }

        impl FeedFetcher for FullArticleMockFetcher {
            fn fetch_feed(&self, _url: &Url) -> impl Future<Output = Result<String>> + Send {
                std::future::ready(Ok(self.xml.clone()))
            }

            fn fetch_html(&self, url: &Url) -> impl Future<Output = Result<Option<String>>> + Send {
                if url.path() != "/" {
                    self.html_calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                }
                std::future::ready(Ok(self.pages.get(url.as_str()).cloned()))
            }
        }

        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel><title>Summary Blog</title>
          <item>
            <title>Deep Dive Essay</title>
            <link>https://example.com/posts/deep-dive</link>
            <description>Short teaser summary.</description>
          </item>
          <item>
            <title>Full RSS Essay</title>
            <link>https://example.com/posts/paywalled</link>
            <description><![CDATA[<p>This feed actually included the complete long-form essay with many detailed paragraphs explaining every nuance of the architecture, tradeoffs, benchmarks, and lessons learned over several years of production operation.</p>]]></description>
          </item>
        </channel></rss>"#
            .to_owned();

        let pages = HashMap::from([
            (
                "https://example.com/posts/deep-dive".to_owned(),
                r"<!doctype html><html><head><title>Deep Dive Essay</title></head><body>
                <article>
                  <h1>Deep Dive Essay</h1>
                  <p>This is the full original article retrieved directly from the publisher page, containing far more prose and technical detail than the short RSS teaser summary.</p>
                  <p>It includes a second paragraph with concrete implementation findings and benchmarks.</p>
                </article></body></html>"
                    .to_owned(),
            ),
            (
                "https://example.com/posts/paywalled".to_owned(),
                r"<!doctype html><html><body><article><p>Subscribe to continue reading.</p></article></body></html>"
                    .to_owned(),
            ),
        ]);

        // 1. Default feed (fetch_full_content=false) must NOT fetch article pages
        let db_off = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://example.com/feed.xml").unwrap();
        let feed_off = db_off.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();
        assert!(!feed_off.fetch_full_content);
        let temp_dir =
            std::env::temp_dir().join(format!("roche-full-content-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let calls_off = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let fetcher_off = FullArticleMockFetcher {
            xml: xml.clone(),
            pages: pages.clone(),
            html_calls: Arc::clone(&calls_off),
        };
        let ctx_off = MediaIngestContext {
            db: &db_off,
            media_store: &store,
            video_downloader: None,
            download_semaphore: None,
            fetcher: &fetcher_off,
            auto_download_videos: false,
        };
        FeedIngester::poll_and_record(&ctx_off, &feed_off, "test_off").await.unwrap();
        assert_eq!(calls_off.load(std::sync::atomic::Ordering::SeqCst), 0);

        // 2. Opt-in feed (fetch_full_content=true) fetches pages, upgrades teaser, protects full RSS body
        let db_on = Db::connect("sqlite::memory:").await.unwrap();
        let feed_on = db_on
            .feeds()
            .create_with_params(
                FeedType::Rss,
                &feed_url,
                crate::db::CreateFeedParams {
                    poll_interval: 30,
                    fetch_full_content: Some(true),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert!(feed_on.fetch_full_content);
        let calls_on = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let fetcher_on = FullArticleMockFetcher { xml, pages, html_calls: Arc::clone(&calls_on) };
        let ctx_on = MediaIngestContext {
            db: &db_on,
            media_store: &store,
            video_downloader: None,
            download_semaphore: None,
            fetcher: &fetcher_on,
            auto_download_videos: false,
        };
        FeedIngester::poll_and_record(&ctx_on, &feed_on, "test_on").await.unwrap();
        assert_eq!(calls_on.load(std::sync::atomic::Ordering::SeqCst), 2);

        let items = db_on.items().list(None, Some(&feed_on.id), None).await.unwrap();
        let deep = items.iter().find(|i| i.url.as_str().ends_with("/deep-dive")).unwrap();
        assert!(
            deep.content_html
                .as_deref()
                .unwrap_or("")
                .contains("full original article retrieved directly")
        );
        let paywalled = items.iter().find(|i| i.url.as_str().ends_with("/paywalled")).unwrap();
        assert!(
            paywalled.content_html.as_deref().unwrap_or("").contains("complete long-form essay"),
            "shorter paywall stub must not overwrite richer feed body"
        );
        let _ = std::fs::remove_dir_all(&temp_dir);
    }

    #[tokio::test]
    async fn test_conditional_cache_invalidates_on_podcast_filter_change_only() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://cachepod.example.com/rss.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Podcast, &feed_url, Some("Cache Pod"), None).await.unwrap();
        // Mark as already polled so get_matching is eligible
        db.feeds().record_unchanged_poll(&feed.id).await.unwrap();
        let mut polled_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();

        let cache = FeedConditionalCache::new();
        cache.record(
            &polled_feed.id,
            CachedFeedPoll {
                feed_url: polled_feed.url.as_str().to_owned(),
                feed_type: polled_feed.feed_type,
                include_shorts: polled_feed.include_shorts,
                include_filter: polled_feed.podcast_settings.include_filter.clone(),
                exclude_filter: polled_feed.podcast_settings.exclude_filter.clone(),
                min_duration_secs: polled_feed.podcast_settings.min_duration_secs,
                feed_created_at: polled_feed.created_at,
                etag: Some("\"v1\"".to_owned()),
                last_modified: None,
                body_sha256: [7_u8; 32],
                parsed_entries: 3,
                feed_title: Some("Cache Pod".to_owned()),
            },
        );
        assert!(cache.get_matching(&polled_feed).is_some());

        // Changing new_episodes_action must NOT invalidate the cache
        polled_feed.podcast_settings.new_episodes_action =
            roche_core::domain::NewEpisodesAction::QueueTop;
        assert!(cache.get_matching(&polled_feed).is_some());

        // Changing include_filter invalidates
        polled_feed.podcast_settings.include_filter = "systems".to_owned();
        assert!(cache.get_matching(&polled_feed).is_none());
        polled_feed.podcast_settings.include_filter.clear();
        assert!(cache.get_matching(&polled_feed).is_some());

        // Changing exclude_filter invalidates
        polled_feed.podcast_settings.exclude_filter = "trailer".to_owned();
        assert!(cache.get_matching(&polled_feed).is_none());
        polled_feed.podcast_settings.exclude_filter.clear();
        assert!(cache.get_matching(&polled_feed).is_some());

        // Changing min_duration_secs invalidates
        polled_feed.podcast_settings.min_duration_secs = Some(600);
        assert!(cache.get_matching(&polled_feed).is_none());
    }

    #[test]
    fn test_parse_feed_content_strips_rss_feed_desc_html_and_preserves_arxiv_latex_inequalities() {
        let rss_xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <rss version="2.0"><channel>
          <title>&lt;i&gt;Nature&lt;/i&gt; Feed</title>
          <description>&lt;p&gt;Stories in &lt;em&gt;Nature&lt;/em&gt; on Vec&lt;T&gt; &amp; $x &lt; y$ &amp;mdash; daily.&lt;/p&gt;</description>
          <item>
            <title>&lt;span class="j"&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt; Paper</title>
            <link>https://nature.example.com/1</link>
            <description>&lt;p&gt;Body&lt;/p&gt;</description>
          </item>
        </channel></rss>"#;
        let rss_batch = FeedIngester::parse_feed_content(FeedType::Rss, rss_xml).unwrap();
        assert_eq!(rss_batch.title.as_deref(), Some("Nature Feed"));
        assert_eq!(
            rss_batch.description.as_deref(),
            Some("Stories in Nature on Vec<T> & $x < y$ — daily.")
        );
        assert_eq!(rss_batch.items[0].title, "<i>Nature</i> Paper");

        let arxiv_xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>arXiv cs.DS</title>
          <entry>
            <id>http://arxiv.org/abs/2601.00001v1</id>
            <title>Bounds when $x &lt; y$ and $z &gt; w$</title>
            <link rel="alternate" href="http://arxiv.org/abs/2601.00001v1"/>
            <summary>We prove that $x &lt; y$ and $z &gt; w$ for every Vec&lt;T&gt;.

Second paragraph with a &lt; b.</summary>
          </entry>
        </feed>"#;
        let arxiv_batch = FeedIngester::parse_feed_content(FeedType::Arxiv, arxiv_xml).unwrap();
        assert_eq!(arxiv_batch.items.len(), 1);
        assert_eq!(arxiv_batch.items[0].title, "Bounds when $x < y$ and $z > w$");
        assert_eq!(
            arxiv_batch.items[0].summary,
            "We prove that $x < y$ and $z > w$ for every Vec<T>. Second paragraph with a < b."
        );
        assert!(
            arxiv_batch.items[0].content_html.is_none(),
            "arXiv feed parser must keep abstracts in summary only, not content_html"
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_feed_poll_discovers_xml_html_origin_favicons_handles_proxy_304_and_cooldown() {
        use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

        struct FaviconPollMockFetcher {
            feeds: HashMap<String, String>,
            html_pages: HashMap<String, String>,
            valid_icons: std::collections::HashSet<String>,
            probed_urls: Arc<Mutex<Vec<String>>>,
            html_calls: Arc<AtomicUsize>,
            send_304: Arc<AtomicBool>,
        }

        impl FeedFetcher for FaviconPollMockFetcher {
            fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> + Send {
                let res = self
                    .feeds
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("missing feed {url}"));
                std::future::ready(res)
            }

            fn fetch_feed_conditional(
                &self,
                url: &Url,
                validators: FeedFetchValidators<'_>,
            ) -> impl Future<Output = Result<ConditionalTextResponse>> + Send {
                if self.send_304.load(Ordering::SeqCst) && validators.etag.is_some() {
                    return std::future::ready(Ok(ConditionalTextResponse::NotModified));
                }
                let res = self
                    .feeds
                    .get(url.as_str())
                    .cloned()
                    .map(|text| ConditionalTextResponse::Modified {
                        text,
                        etag: Some("\"etag-1\"".to_owned()),
                        last_modified: None,
                        permanent_redirect_url: None,
                    })
                    .ok_or_else(|| anyhow::anyhow!("missing feed {url}"));
                std::future::ready(res)
            }

            fn fetch_html(&self, url: &Url) -> impl Future<Output = Result<Option<String>>> + Send {
                self.html_calls.fetch_add(1, Ordering::SeqCst);
                std::future::ready(Ok(self.html_pages.get(url.as_str()).cloned()))
            }

            fn probe_favicon(&self, url: &Url) -> impl Future<Output = Result<bool>> + Send {
                self.probed_urls.lock().unwrap().push(url.as_str().to_owned());
                std::future::ready(Ok(self.valid_icons.contains(url.as_str())))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let probed_urls = Arc::new(Mutex::new(Vec::new()));
        let html_calls = Arc::new(AtomicUsize::new(0));
        let send_304 = Arc::new(AtomicBool::new(false));

        let xml_relative_icon = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>Relative Icon Blog</title>
          <link>https://relico.example.com/</link>
          <image><url>/assets/icon.ico</url><title>Rel</title><link>https://relico.example.com/</link></image>
        </channel></rss>"#;

        let xml_no_icon_http_site = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>HTTP Upgrade Blog</title>
          <link>http://upgrade.example.com/</link>
        </channel></rss>"#;

        let xml_origin_fallback = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>Origin Fallback Blog</title>
          <link>https://origin.example.com/</link>
        </channel></rss>"#;

        let xml_proxy_no_site = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>Proxy Only Feed</title>
        </channel></rss>"#;

        let xml_no_favicon = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>No Icon Site</title>
          <link>https://none.example.com/</link>
        </channel></rss>"#;

        let fetcher = FaviconPollMockFetcher {
            feeds: HashMap::from([
                ("https://relico.example.com/rss.xml".to_owned(), xml_relative_icon.to_owned()),
                (
                    "https://upgrade.example.com/rss.xml".to_owned(),
                    xml_no_icon_http_site.to_owned(),
                ),
                ("https://origin.example.com/rss.xml".to_owned(), xml_origin_fallback.to_owned()),
                (
                    "https://feeds.feedburner.com/nosite".to_owned(),
                    xml_proxy_no_site.to_owned(),
                ),
                ("https://none.example.com/rss.xml".to_owned(), xml_no_favicon.to_owned()),
            ]),
            html_pages: HashMap::from([
                (
                    "http://upgrade.example.com/".to_owned(),
                    r#"<!doctype html><html><head><link rel="icon" sizes="128x128" href="http://upgrade.example.com/brand-128.png"></head></html>"#
                        .to_owned(),
                ),
                (
                    "https://origin.example.com/".to_owned(),
                    "<!doctype html><html><head><title>Plain</title></head></html>".to_owned(),
                ),
                (
                    "https://none.example.com/".to_owned(),
                    "<!doctype html><html><head><title>None</title></head></html>".to_owned(),
                ),
            ]),
            valid_icons: std::collections::HashSet::from([
                "https://upgrade.example.com/brand-128.png".to_owned(),
                "https://origin.example.com/favicon.ico".to_owned(),
            ]),
            probed_urls: Arc::clone(&probed_urls),
            html_calls: Arc::clone(&html_calls),
            send_304: Arc::clone(&send_304),
        };

        // 1. Relative XML <image><url> resolves against feed_url without homepage probing
        let rel_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://relico.example.com/rss.xml").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        FeedIngester::poll(&db.feeds(), &rel_feed, &fetcher).await.unwrap();
        let rel_after = db.feeds().get(&rel_feed.id).await.unwrap().unwrap();
        assert_eq!(rel_after.site_url.as_deref(), Some("https://relico.example.com/"));
        assert_eq!(
            rel_after.thumbnail_url.as_deref(),
            Some("https://relico.example.com/assets/icon.ico")
        );
        assert_eq!(html_calls.load(Ordering::SeqCst), 0);

        // 2. HTML <link rel="icon"> with http:// is upgraded to https:// when HTTPS probe succeeds
        let up_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://upgrade.example.com/rss.xml").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        FeedIngester::poll(&db.feeds(), &up_feed, &fetcher).await.unwrap();
        let up_after = db.feeds().get(&up_feed.id).await.unwrap().unwrap();
        assert_eq!(up_after.site_url.as_deref(), Some("http://upgrade.example.com/"));
        assert_eq!(
            up_after.thumbnail_url.as_deref(),
            Some("https://upgrade.example.com/brand-128.png")
        );

        // 3. Feed on proxy host without site_url must NOT probe feeds.feedburner.com
        probed_urls.lock().unwrap().clear();
        let proxy_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://feeds.feedburner.com/nosite").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        FeedIngester::poll(&db.feeds(), &proxy_feed, &fetcher).await.unwrap();
        assert!(
            probed_urls.lock().unwrap().is_empty(),
            "proxy host without site_url must not be probed"
        );

        // 4. Existing feed with thumbnail_url=None heals via /favicon.ico fallback even on HTTP 304
        let cache = FeedConditionalCache::new();
        let origin_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://origin.example.com/rss.xml").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        // Warm cache on first poll (gets favicon), then wipe thumbnail_url to simulate an
        // already-existing feed and send HTTP 304 on second poll.
        FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &origin_feed,
            "test",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = NULL WHERE id = ?")
            .bind(&origin_feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        let existing_no_icon = db.feeds().get(&origin_feed.id).await.unwrap().unwrap();
        assert_eq!(existing_no_icon.thumbnail_url, None);
        send_304.store(true, Ordering::SeqCst);
        let out_304 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &existing_no_icon,
            "test",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert!(out_304.unchanged);
        assert_eq!(
            db.feeds().get(&origin_feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some("https://origin.example.com/favicon.ico")
        );

        // 5. Negative-cache cooldown suppresses repeat homepage/favicon probes for sites with no icon
        send_304.store(false, Ordering::SeqCst);
        let none_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://none.example.com/rss.xml").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();
        let calls_before = html_calls.load(Ordering::SeqCst);
        FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &none_feed,
            "test",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        let calls_after_first = html_calls.load(Ordering::SeqCst);
        assert_eq!(calls_after_first, calls_before + 1);
        assert!(cache.favicon_cooldown().is_on_cooldown(
            &none_feed.id,
            none_feed.url.as_str(),
            Some("https://none.example.com/"),
        ));

        // Second poll hits cooldown -> zero extra homepage HTML fetches!
        let polled_none = db.feeds().get(&none_feed.id).await.unwrap().unwrap();
        FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &polled_none,
            "test",
            false,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(html_calls.load(Ordering::SeqCst), calls_after_first);
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_poll_cooldown_edited_hlc_site_url_key_and_reserved_favicon_ico_slot() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct CooldownAndSlotFetcher {
            feeds: HashMap<String, String>,
            html: HashMap<String, String>,
            valid_icons: std::collections::HashSet<String>,
            html_calls: Arc<AtomicUsize>,
        }

        impl FeedFetcher for CooldownAndSlotFetcher {
            fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> + Send {
                let res = self
                    .feeds
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("missing feed {url}"));
                std::future::ready(res)
            }

            fn fetch_html(&self, url: &Url) -> impl Future<Output = Result<Option<String>>> + Send {
                self.html_calls.fetch_add(1, Ordering::SeqCst);
                std::future::ready(Ok(self.html.get(url.as_str()).cloned()))
            }

            fn probe_favicon(&self, url: &Url) -> impl Future<Output = Result<bool>> + Send {
                std::future::ready(Ok(self.valid_icons.contains(url.as_str())))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let html_calls = Arc::new(AtomicUsize::new(0));

        // Page with 6 broken <link rel="icon"> tags — /favicon.ico MUST still get a reserved slot
        let six_broken_links_html = r#"<!doctype html><html><head>
            <link rel="icon" sizes="128x128" href="/broken1.png">
            <link rel="icon" sizes="96x96" href="/broken2.png">
            <link rel="icon" sizes="64x64" href="/broken3.png">
            <link rel="icon" sizes="48x48" href="/broken4.png">
            <link rel="icon" sizes="32x32" href="/broken5.png">
            <link rel="icon" sizes="192x192" href="/broken6.png">
        </head></html>"#;

        let fetcher = CooldownAndSlotFetcher {
            feeds: HashMap::from([
                (
                    "https://edited.example.com/rss.xml".to_owned(),
                    r#"<?xml version="1.0"?><rss version="2.0"><channel><title>Edited</title><link>https://edited.example.com/</link></channel></rss>"#.to_owned(),
                ),
                (
                    "https://feeds.feedburner.com/late-site".to_owned(),
                    r#"<?xml version="1.0"?><rss version="2.0"><channel><title>Late Site</title></channel></rss>"#.to_owned(),
                ),
                (
                    "https://manylinks.example.com/rss.xml".to_owned(),
                    r#"<?xml version="1.0"?><rss version="2.0"><channel><title>Many Links</title><link>https://manylinks.example.com/</link></channel></rss>"#.to_owned(),
                ),
            ]),
            html: HashMap::from([
                (
                    "https://edited.example.com/".to_owned(),
                    r#"<!doctype html><html><head><link rel="icon" href="/icon.png"></head></html>"#
                        .to_owned(),
                ),
                (
                    "https://realsite.example.com/".to_owned(),
                    r#"<!doctype html><html><head><link rel="icon" href="/real.png"></head></html>"#
                        .to_owned(),
                ),
                ("https://manylinks.example.com/".to_owned(), six_broken_links_html.to_owned()),
            ]),
            valid_icons: std::collections::HashSet::from([
                "https://edited.example.com/icon.png".to_owned(),
                "https://realsite.example.com/real.png".to_owned(),
                "https://manylinks.example.com/favicon.ico".to_owned(),
            ]),
            html_calls: Arc::clone(&html_calls),
        };

        let cooldown = FaviconDiscoveryCooldown::new();

        // 1. User-edited feed (edited_hlc set) with thumbnail_url = None must record cooldown miss
        //    on Ok(false) so subsequent polls do NOT loop forever fetching homepage HTML!
        let edited_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://edited.example.com/rss.xml").unwrap(),
                Some("Edited"),
                None,
            )
            .await
            .unwrap();
        sqlx::query(
            r#"UPDATE entries SET metadata_json = '{"edited_hlc":"001800000000500-0001-peer"}' WHERE id = ?"#,
        )
        .bind(&edited_feed.id)
        .execute(db.pool())
        .await
        .unwrap();

        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &edited_feed,
            "test",
            false,
            PollXmlCacheOptions::FaviconCooldown(&cooldown),
        )
        .await
        .unwrap();
        assert_eq!(db.feeds().get(&edited_feed.id).await.unwrap().unwrap().thumbnail_url, None);
        assert_eq!(html_calls.load(Ordering::SeqCst), 1);

        let edited_after_first = db.feeds().get(&edited_feed.id).await.unwrap().unwrap();
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &edited_after_first,
            "test",
            false,
            PollXmlCacheOptions::FaviconCooldown(&cooldown),
        )
        .await
        .unwrap();
        assert_eq!(
            html_calls.load(Ordering::SeqCst),
            1,
            "edited_hlc-blocked Ok(false) must engage cooldown and suppress repeat homepage fetches"
        );

        // 2. Cooldown is keyed on effective site_url: learning site_url later allows immediate discovery
        let proxy_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://feeds.feedburner.com/late-site").unwrap(),
                Some("Late Site"),
                None,
            )
            .await
            .unwrap();
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &proxy_feed,
            "test",
            false,
            PollXmlCacheOptions::FaviconCooldown(&cooldown),
        )
        .await
        .unwrap();
        assert!(cooldown.is_on_cooldown(&proxy_feed.id, proxy_feed.url.as_str(), None));
        assert!(
            db.feeds()
                .set_site_url_if_missing(&proxy_feed.id, "https://realsite.example.com/")
                .await
                .unwrap()
        );
        let proxy_with_site = db.feeds().get(&proxy_feed.id).await.unwrap().unwrap();
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &proxy_with_site,
            "test",
            false,
            PollXmlCacheOptions::FaviconCooldown(&cooldown),
        )
        .await
        .unwrap();
        assert_eq!(
            db.feeds().get(&proxy_feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some("https://realsite.example.com/real.png")
        );

        // 3. 6+ broken <link rel="icon"> tags must NOT crowd out /favicon.ico fallback
        let many_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://manylinks.example.com/rss.xml").unwrap(),
                Some("Many Links"),
                None,
            )
            .await
            .unwrap();
        FeedIngester::poll(&db.feeds(), &many_feed, &fetcher).await.unwrap();
        assert_eq!(
            db.feeds().get(&many_feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
            Some("https://manylinks.example.com/favicon.ico")
        );
    }

    #[test]
    fn test_max_feed_bytes_ceiling_matches_large_podcast_feeds() {
        assert_eq!(MAX_FEED_BYTES, 50 * 1024 * 1024);
    }

    #[test]
    fn test_parse_youtube_media_description_escapes_literal_html_tags() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
          <title>HTML Tutorial Channel</title>
          <entry>
            <yt:videoId>dQw4w9WgXcQ</yt:videoId>
            <title>HTML Basics</title>
            <link rel="alternate" href="https://www.youtube.com/watch?v=dQw4w9WgXcQ"/>
            <media:group>
              <media:description>Write &lt;p&gt;hello&lt;/p&gt; in Option&lt;P&gt;
See https://example.com/docs</media:description>
            </media:group>
          </entry>
        </feed>"#;
        let batch = FeedIngester::parse_feed_content(FeedType::Youtube, xml).unwrap();
        assert_eq!(batch.items.len(), 1);
        let item = &batch.items[0];
        assert_eq!(item.creators, vec!["HTML Tutorial Channel"]);
        assert_eq!(
            item.content_html.as_deref(),
            Some(
                "<p>Write &lt;p&gt;hello&lt;/p&gt; in Option&lt;P&gt;<br>See <a href=\"https://example.com/docs\" rel=\"noopener noreferrer\">https://example.com/docs</a></p>"
            )
        );
    }

    #[tokio::test]
    async fn test_fetcher_text_classification_preserves_http_status_and_retryability() {
        struct StatusErrorFetcher;

        impl FeedFetcher for StatusErrorFetcher {
            async fn fetch_feed(&self, url: &Url) -> Result<String> {
                match url.path() {
                    "/404" => Err(anyhow::Error::from(HttpFetchError::HttpStatus {
                        status: reqwest::StatusCode::NOT_FOUND,
                    })
                    .context("wrapped 404")),
                    "/503" => Err(HttpFetchError::HttpStatus {
                        status: reqwest::StatusCode::SERVICE_UNAVAILABLE,
                    }
                    .into()),
                    "/429" => Err(HttpFetchError::HttpStatus {
                        status: reqwest::StatusCode::TOO_MANY_REQUESTS,
                    }
                    .into()),
                    "/403" => {
                        Err(HttpFetchError::HttpStatus { status: reqwest::StatusCode::FORBIDDEN }
                            .into())
                    }
                    "/slow" => {
                        tokio::time::sleep(Duration::from_millis(80)).await;
                        Ok("late".to_owned())
                    }
                    _ => Ok("ok".to_owned()),
                }
            }
        }

        let bridge =
            FetcherAsText { fetcher: &StatusErrorFetcher, timeout: Duration::from_millis(20) };
        let dyn_fetcher = DynFeedFetcher::new(StatusErrorFetcher);

        let url_404 = Url::parse("https://example.com/404").unwrap();
        let url_503 = Url::parse("https://example.com/503").unwrap();
        let url_429 = Url::parse("https://example.com/429").unwrap();
        let url_403 = Url::parse("https://example.com/403").unwrap();
        let url_slow = Url::parse("https://example.com/slow").unwrap();
        let url_ok = Url::parse("https://example.com/ok").unwrap();

        for (url, expected) in [
            (&url_404, Err(TextFetchError::NotFound)),
            (&url_503, Err(TextFetchError::Retryable)),
            (&url_429, Err(TextFetchError::Retryable)),
            (&url_403, Err(TextFetchError::Failed)),
            (&url_ok, Ok("ok".to_owned())),
        ] {
            assert_eq!(bridge.fetch_text_classified(url, 1024).await, expected);
            assert_eq!(dyn_fetcher.fetch_text_classified(url, 1024).await, expected);
        }

        assert_eq!(
            bridge.fetch_text_classified(&url_slow, 1024).await,
            Err(TextFetchError::Retryable)
        );
        assert_eq!(
            DynFeedFetcher::offline().fetch_text_classified(&url_ok, 1024).await,
            Err(TextFetchError::Failed)
        );
    }

    #[tokio::test]
    async fn test_arxiv_ingest_fetches_html5_without_pdf_and_upgrades_short_rss_stub() {
        struct Html5OnlyArxivFetcher;

        impl FeedFetcher for Html5OnlyArxivFetcher {
            fn fetch_feed(&self, url: &Url) -> impl std::future::Future<Output = Result<String>> {
                let s = url.as_str().to_owned();
                async move {
                    if s == "https://example.com/papers.xml" {
                        Ok(r#"<?xml version="1.0" encoding="UTF-8"?>
                        <rss version="2.0"><channel>
                          <title>ML Digest</title>
                          <item>
                            <title>Riemann-8K</title>
                            <link>https://arxiv.org/abs/2612.32252</link>
                            <description>&lt;p&gt;Comments&lt;/p&gt;</description>
                          </item>
                        </channel></rss>"#
                            .to_owned())
                    } else if s == "https://arxiv.org/html/2612.32252" {
                        Ok(concat!(
                            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
                            r#"<article class="ltx_document"><h1>Riemann-8K</h1><section><h2>1 Introduction</h2>"#,
                            r#"<p>We introduce Riemann-8K, a formal reasoning benchmark derived from a large Lean library with thousands of verified intermediate goals and tactics for training theorem provers.</p>"#,
                            r#"<p>Models trained on these verified demonstrations outperform baselines across every evaluation benchmark.</p>"#,
                            r#"</section></article></body></html>"#,
                        )
                        .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected url: {s}"))
                    }
                }
            }

            fn fetch_pdf(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = Result<Option<Vec<u8>>>> {
                std::future::ready(Ok(None))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feed_url = Url::parse("https://example.com/papers.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();
        let temp_dir =
            std::env::temp_dir().join(format!("roche-arxiv-html5-test-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let ctx = MediaIngestContext {
            db: &db,
            media_store: &store,
            video_downloader: None,
            download_semaphore: None,
            fetcher: &Html5OnlyArxivFetcher,
            auto_download_videos: false,
        };

        FeedIngester::poll_and_record(&ctx, &feed, "test").await.unwrap();

        let items = db.items().list(None, Some(&feed.id), None).await.unwrap();
        assert_eq!(items.len(), 1);
        let full = db.items().get(&items[0].id).await.unwrap().unwrap();
        let body = full.content_html.as_deref().expect("arXiv HTML5 should upgrade short RSS stub");
        assert!(body.contains("1 Introduction"), "got: {body}");
        assert!(
            db.media().list_for_item(&full.id).await.unwrap().is_empty(),
            "HTML5 must persist even when PDF download is unavailable"
        );
        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    async fn test_arxiv_ingest_html5_miss_fetches_once_and_skips_pdf_redownload() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        struct CountingMissFetcher {
            html5_calls: Arc<AtomicUsize>,
            pdf_calls: Arc<AtomicUsize>,
        }

        impl FeedFetcher for CountingMissFetcher {
            fn fetch_feed(&self, url: &Url) -> impl std::future::Future<Output = Result<String>> {
                let s = url.as_str().to_owned();
                let html5_calls = Arc::clone(&self.html5_calls);
                async move {
                    if s == "https://arxiv.org/html/2401.55555" {
                        html5_calls.fetch_add(1, Ordering::SeqCst);
                        Ok("<html><body>HTML is not available for this paper.</body></html>"
                            .to_owned())
                    } else {
                        Err(anyhow::anyhow!("unexpected url: {s}"))
                    }
                }
            }

            fn fetch_pdf(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = Result<Option<Vec<u8>>>> {
                let pdf_calls = Arc::clone(&self.pdf_calls);
                async move {
                    pdf_calls.fetch_add(1, Ordering::SeqCst);
                    Ok(Some(b"%PDF-1.4\n1 0 obj<<>>endobj\n%%EOF\n".to_vec()))
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let url = Url::parse("https://arxiv.org/abs/2401.55555").unwrap();
        let item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Scanned Paper",
                url: &url,
                author: Some("Ada Lovelace"),
                published_at: None,
                summary: Some("An existing abstract."),
                content_type: ContentType::Paper,
            })
            .await
            .unwrap();
        let html5_calls = Arc::new(AtomicUsize::new(0));
        let pdf_calls = Arc::new(AtomicUsize::new(0));
        let fetcher = CountingMissFetcher {
            html5_calls: Arc::clone(&html5_calls),
            pdf_calls: Arc::clone(&pdf_calls),
        };
        let temp_dir =
            std::env::temp_dir().join(format!("roche-arxiv-once-test-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);
        let ctx = MediaIngestContext {
            db: &db,
            media_store: &store,
            video_downloader: None,
            download_semaphore: None,
            fetcher: &fetcher,
            auto_download_videos: false,
        };

        FeedIngester::ingest_item_media(&ctx, &item.id, ContentType::Paper, &url).await;
        assert_eq!(
            html5_calls.load(Ordering::SeqCst),
            1,
            "HTML5 miss must not be double-fetched inside ingest_pdf_media"
        );
        assert_eq!(pdf_calls.load(Ordering::SeqCst), 1);

        // Re-running media ingest when PDF is already cached must NOT re-download the PDF.
        FeedIngester::ingest_item_media(&ctx, &item.id, ContentType::Paper, &url).await;
        assert_eq!(pdf_calls.load(Ordering::SeqCst), 1, "cached PDF must not be re-downloaded");
        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_poll_persists_itunes_new_feed_url_and_permanent_redirects_safely() {
        struct MigrationMockFetcher {
            responses: Mutex<HashMap<String, ConditionalTextResponse>>,
            verify_bodies: Mutex<HashMap<String, String>>,
            probed_favicons: Mutex<Vec<String>>,
        }

        impl FeedFetcher for MigrationMockFetcher {
            fn fetch_feed(&self, url: &Url) -> impl Future<Output = Result<String>> + Send {
                let res = self
                    .verify_bodies
                    .lock()
                    .unwrap()
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("404 verify target: {url}"));
                std::future::ready(res)
            }

            fn fetch_feed_conditional(
                &self,
                url: &Url,
                _validators: FeedFetchValidators<'_>,
            ) -> impl Future<Output = Result<ConditionalTextResponse>> + Send {
                let res = self
                    .responses
                    .lock()
                    .unwrap()
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
                std::future::ready(res)
            }

            fn probe_favicon(&self, url: &Url) -> impl Future<Output = Result<bool>> + Send {
                self.probed_favicons.lock().unwrap().push(url.as_str().to_owned());
                std::future::ready(Ok(false))
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let cache = FeedConditionalCache::new();

        // 1. Verified `<itunes:new-feed-url>` takes precedence over HTTP 301 permanent redirect,
        //    migrates the feed URL, preserves last_polled, invalidates conditional cache, and
        //    passes the migrated URL into post-poll favicon discovery.
        let url_a = Url::parse("https://old.example.com/pod.xml").unwrap();
        let http_301_target = Url::parse("https://cdn-redirect.example.com/pod.xml").unwrap();
        let itunes_target = "https://canonical-new.example.com/pod.xml";
        let xml_with_itunes_move = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Moving Show</title>
                <itunes:new-feed-url>{itunes_target}</itunes:new-feed-url>
                <item>
                  <title>Ep 1</title>
                  <link>https://canonical-new.example.com/ep1</link>
                  <enclosure url="https://cdn.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
                </item>
              </channel>
            </rss>"#
        );
        let verified_target_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>Moving Show</title></channel></rss>"#;
        let feed1 =
            db.feeds().create(FeedType::Podcast, &url_a, Some("Moving Show"), None).await.unwrap();
        let fetcher = MigrationMockFetcher {
            responses: Mutex::new(HashMap::from([(
                url_a.as_str().to_owned(),
                ConditionalTextResponse::Modified {
                    text: xml_with_itunes_move,
                    etag: Some("\"etag-old\"".to_owned()),
                    last_modified: None,
                    permanent_redirect_url: Some(http_301_target.clone()),
                },
            )])),
            verify_bodies: Mutex::new(HashMap::from([(
                itunes_target.to_owned(),
                verified_target_xml.to_owned(),
            )])),
            probed_favicons: Mutex::new(Vec::new()),
        };

        let out1 = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed1,
            "scheduled",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(out1.inserted.len(), 1);
        let migrated1 = db.feeds().get(&feed1.id).await.unwrap().unwrap();
        assert_eq!(migrated1.url.as_str(), itunes_target);
        assert!(migrated1.last_polled.is_some());
        assert!(
            cache.get_matching(&migrated1).is_none(),
            "old conditional cache entry must be invalidated after URL migration"
        );
        assert!(
            fetcher
                .probed_favicons
                .lock()
                .unwrap()
                .iter()
                .any(|u| u.starts_with("https://canonical-new.example.com/")),
            "post-migration favicon discovery must probe the migrated URL origin: {:?}",
            fetcher.probed_favicons.lock().unwrap()
        );

        // 2. Ping-pong protection: polling `canonical-new.example.com` returning a permanent
        //    redirect back to `old.example.com` must NOT flip the feed back!
        fetcher.responses.lock().unwrap().insert(
            itunes_target.to_owned(),
            ConditionalTextResponse::Modified {
                text: verified_target_xml.to_owned(),
                etag: None,
                last_modified: None,
                permanent_redirect_url: Some(url_a.clone()),
            },
        );
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &migrated1,
            "scheduled",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        let after_ping_pong = db.feeds().get(&feed1.id).await.unwrap().unwrap();
        assert_eq!(
            after_ping_pong.url.as_str(),
            itunes_target,
            "circular migration back to old URL must be suppressed"
        );

        // 3. Exclusive HTTP 301/308 redirect migrates URL when no <itunes:new-feed-url> is present.
        let url_r1 = Url::parse("http://blog.example.com/feed.xml").unwrap();
        let url_r2 = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed2 = db.feeds().create(FeedType::Rss, &url_r1, Some("Blog"), None).await.unwrap();
        fetcher.responses.lock().unwrap().insert(
            url_r1.as_str().to_owned(),
            ConditionalTextResponse::Modified {
                text: r#"<?xml version="1.0"?><rss version="2.0"><channel><title>Blog</title></channel></rss>"#.to_owned(),
                etag: Some("\"b1\"".to_owned()),
                last_modified: None,
                permanent_redirect_url: Some(url_r2.clone()),
            },
        );
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed2,
            "scheduled",
            true,
            PollXmlCacheOptions::ConditionalCache(&cache),
        )
        .await
        .unwrap();
        assert_eq!(db.feeds().get(&feed2.id).await.unwrap().unwrap().url, url_r2);

        // 4. Conflict safety: if another subscription already owns the migration target,
        //    the poll still succeeds and silently skips migrating onto the conflicting URL.
        let conflict_src_url = Url::parse("https://dup-source.example.com/rss.xml").unwrap();
        let feed3 = db
            .feeds()
            .create(FeedType::Rss, &conflict_src_url, Some("Dup Source"), None)
            .await
            .unwrap();
        fetcher.responses.lock().unwrap().insert(
            conflict_src_url.as_str().to_owned(),
            ConditionalTextResponse::Modified {
                text: r#"<?xml version="1.0"?><rss version="2.0"><channel><title>Dup Source</title></channel></rss>"#.to_owned(),
                etag: None,
                last_modified: None,
                permanent_redirect_url: Some(url_r2.clone()),
            },
        );
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &feed3,
            "scheduled",
            true,
            PollXmlCacheOptions::None,
        )
        .await
        .unwrap();
        assert_eq!(
            db.feeds().get(&feed3.id).await.unwrap().unwrap().url,
            conflict_src_url,
            "conflicting migration target must be silently skipped"
        );

        // 5. Dead/404, HTML-body, SSRF, and self-looping `<itunes:new-feed-url>` targets MUST NOT
        //    overwrite a working feed URL (falling back to verified 301 only when present).
        let safe_src_url = Url::parse("https://working.example.com/pod.xml").unwrap();
        let safe_feed = db
            .feeds()
            .create(FeedType::Podcast, &safe_src_url, Some("Working Pod"), None)
            .await
            .unwrap();
        let html_target = "https://parked.example.com/pod.xml";
        let loop_target = "https://loop-back.example.com/pod.xml";
        fetcher.verify_bodies.lock().unwrap().insert(
            html_target.to_owned(),
            "<!doctype html><html><body>Parked</body></html>".to_owned(),
        );
        fetcher.verify_bodies.lock().unwrap().insert(
            loop_target.to_owned(),
            format!(
                r#"<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Loop</title><itunes:new-feed-url>{safe_src_url}</itunes:new-feed-url></channel></rss>"#
            ),
        );
        for bad_target in [
            "https://dead-404.example.com/pod.xml",
            html_target,
            loop_target,
            "http://127.0.0.1/internal.xml",
        ] {
            let xml = format!(
                r#"<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Working Pod</title><itunes:new-feed-url>{bad_target}</itunes:new-feed-url></channel></rss>"#
            );
            fetcher.responses.lock().unwrap().insert(
                safe_src_url.as_str().to_owned(),
                ConditionalTextResponse::Modified {
                    text: xml,
                    etag: None,
                    last_modified: None,
                    permanent_redirect_url: None,
                },
            );
            let _ = FeedIngester::poll_xml_and_record_outcome(
                &db,
                &fetcher,
                &safe_feed,
                "scheduled",
                true,
                PollXmlCacheOptions::None,
            )
            .await
            .unwrap();
            assert_eq!(
                db.feeds().get(&safe_feed.id).await.unwrap().unwrap().url,
                safe_src_url,
                "unverified/bad <itunes:new-feed-url> ({bad_target}) must not overwrite working URL"
            );
        }

        // Dead <itunes:new-feed-url> falls back cleanly to a verified HTTP 301 permanent redirect!
        let fallback_301 = Url::parse("https://working-v2.example.com/pod.xml").unwrap();
        fetcher.responses.lock().unwrap().insert(
            safe_src_url.as_str().to_owned(),
            ConditionalTextResponse::Modified {
                text: r#"<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Working Pod</title><itunes:new-feed-url>https://dead-404.example.com/pod.xml</itunes:new-feed-url></channel></rss>"#.to_owned(),
                etag: None,
                last_modified: None,
                permanent_redirect_url: Some(fallback_301.clone()),
            },
        );
        let _ = FeedIngester::poll_xml_and_record_outcome(
            &db,
            &fetcher,
            &safe_feed,
            "scheduled",
            true,
            PollXmlCacheOptions::None,
        )
        .await
        .unwrap();
        assert_eq!(
            db.feeds().get(&safe_feed.id).await.unwrap().unwrap().url,
            fallback_301,
            "failed <itunes:new-feed-url> verification should fall back to verified 301 target"
        );

        // 6. YouTube poll-time migrations and non-feed arXiv migrations (/abs/, /pdf/, /list/)
        //    are strictly rejected.
        let yt_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
        )
        .unwrap();
        let yt_feed =
            db.feeds().create(FeedType::Youtube, &yt_url, Some("YT"), None).await.unwrap();
        assert_eq!(
            FeedIngester::validate_migration_target_url(
                &yt_feed,
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC9999999999999999999999"
            ),
            None,
            "YouTube feeds must never auto-migrate during polling"
        );

        let arxiv_url = Url::parse("https://rss.arxiv.org/rss/cs.AI").unwrap();
        let arxiv_feed =
            db.feeds().create(FeedType::Arxiv, &arxiv_url, Some("arXiv"), None).await.unwrap();
        for bad_arxiv in [
            "https://arxiv.org/abs/2401.12345",
            "https://arxiv.org/pdf/2401.12345.pdf",
            "https://arxiv.org/list/cs.AI/recent",
            "https://evil.example.com/rss/cs.AI",
        ] {
            assert_eq!(
                FeedIngester::validate_migration_target_url(&arxiv_feed, bad_arxiv),
                None,
                "non-feed arXiv target ({bad_arxiv}) must be rejected"
            );
        }
        assert!(
            FeedIngester::validate_migration_target_url(
                &arxiv_feed,
                "https://rss.arxiv.org/rss/cs.LG"
            )
            .is_some(),
            "valid arXiv feed target should still be permitted"
        );
    }
}
