use std::{
    collections::{HashMap, HashSet, VecDeque, hash_map::Entry},
    sync::{Arc, Mutex, Weak},
    time::{Duration, Instant},
};

use futures_util::stream::{self, StreamExt as _};
use moka::{Expiry, sync::Cache};
use reqwest::StatusCode;
use roche_core::{
    classify::classify_url,
    domain::ContentType,
    html::extract_preview_thumbnail_from_html,
    identity::canonicalize_sync_url,
    media_urls::{resolve_and_validate_thumbnail_url, youtube_thumbnail_url},
    url_guard::{MAX_SYNC_URL_LEN, SsrfBlockedError, parse_public_url},
};
use serde::Serialize;
use tokio::sync::Semaphore;
use url::Url;

use super::{AppError, RocheService};
use crate::{
    content::{HtmlHeadPrefix, HttpFetchError},
    ingest::{FeedFetcher as _, is_offline_blocked},
    util::keyed_locks::KeyedAsyncLocks,
};

/// Maximum number of URLs accepted per `POST /api/v1/boards/previews` batch request.
pub const MAX_BOARD_PREVIEW_BATCH_URLS: usize = 30;

const MAX_LINK_PREVIEW_CACHE_WEIGHT_BYTES: u64 = 8 * 1024 * 1024; // 8 MiB estimated memory cap
const MAX_LINK_PREVIEW_HEAD_BYTES: usize = 128 * 1024; // 128 KiB wire/decoded `<head>` cap
const LINK_PREVIEW_FETCH_TIMEOUT: Duration = Duration::from_secs(4);
const LINK_PREVIEW_BATCH_DEADLINE: Duration = Duration::from_secs(10);
const LINK_PREVIEW_BATCH_CONCURRENCY: usize = 4;
const MAX_GLOBAL_PREVIEW_CONCURRENCY: usize = 6;
const MAX_PER_HOST_PREVIEW_CONCURRENCY: usize = 2;

const POSITIVE_PREVIEW_FRESH_TTL: Duration = Duration::from_hours(6);
const POSITIVE_PREVIEW_STALE_TTL: Duration = Duration::from_hours(24);
const AUTHORITATIVE_EMPTY_TTL: Duration = Duration::from_hours(2);
const TRANSIENT_ERROR_TTL: Duration = Duration::from_mins(5);

const HOST_RATE_LIMIT_COOLDOWN: Duration = Duration::from_mins(10);
const HOST_TRANSIENT_FAILURE_COOLDOWN: Duration = Duration::from_mins(2);
const CONSECUTIVE_FAILURES_FOR_COOLDOWN: u32 = 3;
const MAX_TRACKED_COOLDOWN_HOSTS: u64 = 2_048;
const HOST_COOLDOWN_IDLE_TTL: Duration = Duration::from_mins(30);

#[derive(Debug, Clone)]
enum CachedPreviewKind {
    Found(Option<String>),
    TransientError,
}

#[derive(Debug, Clone)]
struct CachedPreview {
    kind: CachedPreviewKind,
    fetched_at: Instant,
    retry_after: Option<Instant>,
}

impl CachedPreview {
    const fn found(thumbnail_url: Option<String>, now: Instant) -> Self {
        Self { kind: CachedPreviewKind::Found(thumbnail_url), fetched_at: now, retry_after: None }
    }

    const fn transient_error(now: Instant) -> Self {
        Self { kind: CachedPreviewKind::TransientError, fetched_at: now, retry_after: None }
    }

    const fn hard_ttl(&self) -> Duration {
        match &self.kind {
            CachedPreviewKind::Found(Some(_)) => POSITIVE_PREVIEW_STALE_TTL,
            CachedPreviewKind::Found(None) => AUTHORITATIVE_EMPTY_TTL,
            CachedPreviewKind::TransientError => TRANSIENT_ERROR_TTL,
        }
    }

    fn remaining_hard_ttl(&self, now: Instant) -> Duration {
        self.hard_ttl().saturating_sub(now.saturating_duration_since(self.fetched_at))
    }

    fn is_within_stale_window(&self, now: Instant) -> bool {
        matches!(self.kind, CachedPreviewKind::Found(Some(_)))
            && now.saturating_duration_since(self.fetched_at) < POSITIVE_PREVIEW_STALE_TTL
    }

    fn is_fresh(&self, now: Instant) -> bool {
        let elapsed = now.saturating_duration_since(self.fetched_at);
        match &self.kind {
            CachedPreviewKind::Found(Some(_)) => elapsed < POSITIVE_PREVIEW_FRESH_TTL,
            CachedPreviewKind::Found(None) => elapsed < AUTHORITATIVE_EMPTY_TTL,
            CachedPreviewKind::TransientError => elapsed < TRANSIENT_ERROR_TTL,
        }
    }

    fn is_in_stale_backoff(&self, now: Instant) -> bool {
        self.is_within_stale_window(now) && self.retry_after.is_some_and(|until| now < until)
    }

    fn estimated_bytes(&self) -> u32 {
        let payload_bytes = match &self.kind {
            CachedPreviewKind::Found(Some(url)) => url.len(),
            CachedPreviewKind::Found(None) | CachedPreviewKind::TransientError => 0,
        };
        let total = payload_bytes.saturating_add(128);
        u32::try_from(total).unwrap_or(u32::MAX)
    }
}

struct PreviewEntryExpiry;

impl Expiry<String, CachedPreview> for PreviewEntryExpiry {
    fn expire_after_create(
        &self,
        _key: &String,
        value: &CachedPreview,
        created_at: Instant,
    ) -> Option<Duration> {
        Some(value.remaining_hard_ttl(created_at))
    }

    fn expire_after_update(
        &self,
        _key: &String,
        value: &CachedPreview,
        updated_at: Instant,
        _duration_until_expiry: Option<Duration>,
    ) -> Option<Duration> {
        Some(value.remaining_hard_ttl(updated_at))
    }
}

#[derive(Debug, Default)]
struct HostCooldownState {
    cooldown_until: Option<Instant>,
    consecutive_failures: u32,
}

#[derive(Debug, Default)]
struct HostSemaphores {
    inner: Mutex<HashMap<String, Weak<Semaphore>>>,
}

impl HostSemaphores {
    fn get_or_create(&self, host: &str) -> Arc<Semaphore> {
        let mut guard = self.inner.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = guard.get(host).and_then(Weak::upgrade) {
            return existing;
        }
        if guard.len() >= 256 {
            guard.retain(|_, weak| weak.strong_count() > 0);
        }
        let sem = Arc::new(Semaphore::new(MAX_PER_HOST_PREVIEW_CONCURRENCY));
        guard.insert(host.to_owned(), Arc::downgrade(&sem));
        sem
    }
}

/// Memory-bounded ephemeral cache for on-demand board link preview thumbnails.
///
/// Enforces single-flight canonical-URL locking, global and per-host concurrency caps,
/// stale-while-error serving, and per-host rate-limit / failure circuit breaking.
#[derive(Debug, Clone)]
pub struct LinkPreviewCache {
    entries: Cache<String, CachedPreview>,
    url_locks: KeyedAsyncLocks<String, ()>,
    fetch_semaphore: Arc<Semaphore>,
    host_semaphores: Arc<HostSemaphores>,
    host_cooldowns: Cache<String, Arc<Mutex<HostCooldownState>>>,
    #[cfg(test)]
    test_time_offset_secs: Arc<std::sync::atomic::AtomicU64>,
}

impl Default for LinkPreviewCache {
    fn default() -> Self {
        Self::new()
    }
}

impl LinkPreviewCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            entries: Cache::builder()
                .max_capacity(MAX_LINK_PREVIEW_CACHE_WEIGHT_BYTES)
                .weigher(|key: &String, value: &CachedPreview| {
                    let key_bytes = u32::try_from(key.len()).unwrap_or(u32::MAX);
                    value.estimated_bytes().saturating_add(key_bytes)
                })
                .expire_after(PreviewEntryExpiry)
                .build(),
            url_locks: KeyedAsyncLocks::new(),
            fetch_semaphore: Arc::new(Semaphore::new(MAX_GLOBAL_PREVIEW_CONCURRENCY)),
            host_semaphores: Arc::new(HostSemaphores::default()),
            host_cooldowns: Cache::builder()
                .max_capacity(MAX_TRACKED_COOLDOWN_HOSTS)
                .time_to_idle(HOST_COOLDOWN_IDLE_TTL)
                .build(),
            #[cfg(test)]
            test_time_offset_secs: Arc::new(std::sync::atomic::AtomicU64::new(0)),
        }
    }

    #[cfg(not(test))]
    #[allow(clippy::unused_self)]
    fn now(&self) -> Instant {
        Instant::now()
    }

    #[cfg(test)]
    fn now(&self) -> Instant {
        Instant::now()
            + Duration::from_secs(
                self.test_time_offset_secs.load(std::sync::atomic::Ordering::Acquire),
            )
    }

    #[cfg(test)]
    pub(crate) fn advance_clock_for_test(&self, delta: Duration) {
        self.test_time_offset_secs.fetch_add(delta.as_secs(), std::sync::atomic::Ordering::AcqRel);
    }

    /// Read-only peek returning a cached positive thumbnail URL when present within the stale
    /// window (24h). Performs zero network requests and never mutates cache state.
    #[must_use]
    pub fn peek(&self, canonical_url: &str) -> Option<String> {
        let now = self.now();
        let entry = self.entries.get(canonical_url)?;
        match &entry.kind {
            CachedPreviewKind::Found(Some(url)) if entry.is_within_stale_window(now) => {
                Some(url.clone())
            }
            _ => None,
        }
    }

    /// Warms the cache with an already-validated thumbnail URL (for example after full board
    /// reader extraction succeeds).
    pub fn seed_found(&self, canonical_url: &str, thumbnail_url: Option<String>) {
        if canonical_url.is_empty() {
            return;
        }
        let now = self.now();
        self.entries.insert(canonical_url.to_owned(), CachedPreview::found(thumbnail_url, now));
    }

    fn is_host_in_cooldown(&self, host: &str, now: Instant) -> bool {
        let Some(state) = self.host_cooldowns.get(host) else {
            return false;
        };
        let guard = state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.cooldown_until.is_some_and(|until| now < until)
    }

    fn record_host_success(&self, host: &str, fetch_started_at: Instant) {
        let Some(state) = self.host_cooldowns.get(host) else {
            return;
        };
        let mut guard = state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if guard.cooldown_until.is_some_and(|until| fetch_started_at < until) {
            return;
        }
        guard.consecutive_failures = 0;
        guard.cooldown_until = None;
    }

    fn record_host_rate_limited(&self, host: &str, now: Instant) {
        let state = self
            .host_cooldowns
            .get_with(host.to_owned(), || Arc::new(Mutex::new(HostCooldownState::default())));
        let mut guard = state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        let until = now + HOST_RATE_LIMIT_COOLDOWN;
        guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
    }

    fn record_host_transient_failure(&self, host: &str, now: Instant) {
        let state = self
            .host_cooldowns
            .get_with(host.to_owned(), || Arc::new(Mutex::new(HostCooldownState::default())));
        let mut guard = state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        if guard.consecutive_failures >= CONSECUTIVE_FAILURES_FOR_COOLDOWN {
            let until = now + HOST_TRANSIENT_FAILURE_COOLDOWN;
            guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
        }
    }
}

/// Response returned by `POST /api/v1/boards/previews`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct BoardPreviewsResponse {
    /// Map of requested URL -> resolved thumbnail URL (present with `None` when authoritatively
    /// checked and no usable preview image was found, so clients don't keep retrying).
    pub previews: HashMap<String, Option<String>>,
    /// Requested URLs that encountered transient errors / timeouts / cooldowns / offline mode.
    pub failed_urls: Vec<String>,
}

pub struct LinkPreviewService<'a> {
    pub(super) service: &'a RocheService,
}

enum PreviewFetchOutcome {
    Resolved(Option<String>),
    Failed,
}

fn parse_and_canonicalize_preview_url(raw: &str) -> Option<(Url, String)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let mut parsed = parse_public_url(trimmed).ok()?;
    parsed.set_fragment(None);
    if parsed.as_str().len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let canon = canonicalize_sync_url(parsed.as_str());
    (!canon.is_empty()).then_some((parsed, canon))
}

/// Canonicalizes a public HTTP(S) URL for ephemeral link-preview caching, warming, and
/// single-flight coalescing, stripping any `#fragment` and enforcing [`MAX_SYNC_URL_LEN`].
#[must_use]
pub(super) fn canonicalize_preview_url(raw: &str) -> Option<String> {
    parse_and_canonicalize_preview_url(raw).map(|(_, canon)| canon)
}

fn is_hn_discussion_url(url: &Url) -> bool {
    url.host_str()
        .is_some_and(|h| h.trim_end_matches('.').eq_ignore_ascii_case("news.ycombinator.com"))
        && url.path().trim_end_matches('/').eq_ignore_ascii_case("/item")
}

fn normalized_host(url: &Url) -> Option<String> {
    url.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase()).filter(|h| !h.is_empty())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PreviewErrorClass {
    Offline,
    RateLimitedOrBotChallenge,
    AuthoritativeEmpty { counts_as_host_success: bool },
    Transient,
}

fn classify_preview_error(err: &anyhow::Error) -> PreviewErrorClass {
    if is_offline_blocked(err) {
        return PreviewErrorClass::Offline;
    }
    for cause in err.chain() {
        if let Some(http_err) = cause.downcast_ref::<HttpFetchError>() {
            return match http_err {
                HttpFetchError::OfflineModeBlocked { .. } => PreviewErrorClass::Offline,
                HttpFetchError::BotChallenge { .. } => PreviewErrorClass::RateLimitedOrBotChallenge,
                HttpFetchError::HttpStatus { status }
                    if *status == StatusCode::TOO_MANY_REQUESTS =>
                {
                    PreviewErrorClass::RateLimitedOrBotChallenge
                }
                HttpFetchError::HttpStatus { status }
                    if status.is_client_error() && *status != StatusCode::REQUEST_TIMEOUT =>
                {
                    PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: true }
                }
                HttpFetchError::DisallowedContentType { .. }
                | HttpFetchError::BinaryHtmlResponse { .. }
                | HttpFetchError::InvalidPdfMagic { .. } => {
                    PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: true }
                }
                HttpFetchError::BlockedUrl(_)
                | HttpFetchError::InvalidHeader { .. }
                | HttpFetchError::UnsupportedContentEncoding { .. }
                | HttpFetchError::DecompressionFailed { .. } => {
                    PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: false }
                }
                HttpFetchError::Transport(_) if !http_err.is_retryable() => {
                    PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: false }
                }
                HttpFetchError::HttpStatus { .. }
                | HttpFetchError::Transport(_)
                | HttpFetchError::ContentLengthExceeded { .. }
                | HttpFetchError::BodyLimitExceeded { .. } => PreviewErrorClass::Transient,
            };
        }
        if cause.is::<SsrfBlockedError>() {
            return PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: false };
        }
    }
    PreviewErrorClass::Transient
}

fn interleave_groups_by_host(
    groups: Vec<(String, Url, Vec<String>)>,
) -> Vec<(String, Url, Vec<String>)> {
    let total = groups.len();
    let mut host_slots: HashMap<String, usize> = HashMap::new();
    let mut queues: Vec<VecDeque<(String, Url, Vec<String>)>> = Vec::new();
    for group in groups {
        let host_key = normalized_host(&group.1).unwrap_or_default();
        let idx = *host_slots.entry(host_key).or_insert_with(|| {
            let next_idx = queues.len();
            queues.push(VecDeque::new());
            next_idx
        });
        queues[idx].push_back(group);
    }

    let mut interleaved = Vec::with_capacity(total);
    while interleaved.len() < total {
        for queue in &mut queues {
            if let Some(group) = queue.pop_front() {
                interleaved.push(group);
            }
        }
    }
    interleaved
}

async fn await_within_deadline<F: std::future::Future>(
    deadline: Instant,
    fut: F,
) -> Option<F::Output> {
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return None;
    }
    tokio::time::timeout(remaining, fut).await.ok()
}

impl LinkPreviewService<'_> {
    /// Resolves ephemeral preview thumbnails for up to [`MAX_BOARD_PREVIEW_BATCH_URLS`] URLs
    /// using bounded HTML `<head>` prefix fetches, zero-network short-circuits, single-flight
    /// coalescing, and per-host/global concurrency and circuit-breaker limits.
    pub async fn resolve_batch(
        &self,
        raw_urls: &[String],
    ) -> Result<BoardPreviewsResponse, AppError> {
        if raw_urls.len() > MAX_BOARD_PREVIEW_BATCH_URLS {
            return Err(AppError::bad_request(format!(
                "At most {MAX_BOARD_PREVIEW_BATCH_URLS} URLs may be requested per batch"
            )));
        }

        let mut previews: HashMap<String, Option<String>> = HashMap::new();
        let mut seen_raw: HashSet<String> = HashSet::with_capacity(raw_urls.len());
        let mut group_slots: HashMap<String, usize> = HashMap::new();
        let mut ordered_groups: Vec<(String, Url, Vec<String>)> = Vec::new();

        for raw in raw_urls {
            let trimmed = raw.trim();
            if trimmed.is_empty() || !seen_raw.insert(raw.clone()) {
                continue;
            }

            // 1. SSRF / public URL / length validation + fragment stripping (zero network)
            let Some((parsed, canon_url)) = parse_and_canonicalize_preview_url(trimmed) else {
                previews.insert(raw.clone(), None);
                continue;
            };

            // 2. HN discussion self-post short-circuit
            if is_hn_discussion_url(&parsed) {
                previews.insert(raw.clone(), None);
                continue;
            }

            // 3. Deterministic YouTube thumbnail short-circuit
            if let Some(yt_thumb) = youtube_thumbnail_url(&parsed) {
                previews.insert(raw.clone(), Some(yt_thumb));
                continue;
            }

            // 4. Direct binary media (PDF / Audio / non-YouTube Video) short-circuit
            if matches!(
                classify_url(&parsed),
                ContentType::Pdf | ContentType::Audio | ContentType::Video
            ) {
                previews.insert(raw.clone(), None);
                continue;
            }

            // 5. Reuse already-extracted board reader cache thumbnail with zero network
            if let Some(reader_cached) = self.service.board_reader_cache.get(&canon_url)
                && let Some(raw_thumb) = reader_cached.thumbnail_url.as_deref()
                && let Some(valid) = resolve_and_validate_thumbnail_url(raw_thumb, Some(&parsed))
            {
                previews.insert(raw.clone(), Some(valid));
                continue;
            }

            match group_slots.entry(canon_url.clone()) {
                Entry::Occupied(entry) => {
                    ordered_groups[*entry.get()].2.push(raw.clone());
                }
                Entry::Vacant(entry) => {
                    let slot = ordered_groups.len();
                    entry.insert(slot);
                    ordered_groups.push((canon_url, parsed, vec![raw.clone()]));
                }
            }
        }

        if ordered_groups.is_empty() {
            return Ok(BoardPreviewsResponse { previews, failed_urls: Vec::new() });
        }

        let deadline = Instant::now() + LINK_PREVIEW_BATCH_DEADLINE;
        let groups = interleave_groups_by_host(ordered_groups);

        let resolved: Vec<(Vec<String>, PreviewFetchOutcome)> = stream::iter(groups)
            .map(|(canon_url, parsed_url, raws)| async move {
                let outcome = self.resolve_single(&canon_url, &parsed_url, deadline).await;
                (raws, outcome)
            })
            .buffer_unordered(LINK_PREVIEW_BATCH_CONCURRENCY)
            .collect()
            .await;

        let mut failed_urls = Vec::new();
        for (raws, outcome) in resolved {
            match outcome {
                PreviewFetchOutcome::Resolved(thumb) => {
                    for raw in raws {
                        previews.insert(raw, thumb.clone());
                    }
                }
                PreviewFetchOutcome::Failed => {
                    failed_urls.extend(raws);
                }
            }
        }
        failed_urls.sort();

        Ok(BoardPreviewsResponse { previews, failed_urls })
    }

    fn resolve_from_cached_hit(hit: &CachedPreview, now: Instant) -> Option<PreviewFetchOutcome> {
        if hit.is_fresh(now) || hit.is_in_stale_backoff(now) {
            return Some(match &hit.kind {
                CachedPreviewKind::Found(opt) => PreviewFetchOutcome::Resolved(opt.clone()),
                CachedPreviewKind::TransientError => PreviewFetchOutcome::Failed,
            });
        }
        None
    }

    fn serve_stale_read_only(
        stale_entry: Option<&CachedPreview>,
        now: Instant,
    ) -> PreviewFetchOutcome {
        if let Some(stale) = stale_entry
            && stale.is_within_stale_window(now)
            && let CachedPreviewKind::Found(Some(url)) = &stale.kind
        {
            return PreviewFetchOutcome::Resolved(Some(url.clone()));
        }
        PreviewFetchOutcome::Failed
    }

    fn fallback_or_record_failure(
        cache: &LinkPreviewCache,
        canon_url: &str,
        stale_entry: Option<&CachedPreview>,
        now: Instant,
    ) -> PreviewFetchOutcome {
        if let Some(stale) = stale_entry
            && stale.is_within_stale_window(now)
            && let CachedPreviewKind::Found(Some(url)) = &stale.kind
        {
            let refreshed_stale = CachedPreview {
                kind: CachedPreviewKind::Found(Some(url.clone())),
                fetched_at: stale.fetched_at,
                retry_after: Some(now + TRANSIENT_ERROR_TTL),
            };
            cache.entries.insert(canon_url.to_owned(), refreshed_stale);
            return PreviewFetchOutcome::Resolved(Some(url.clone()));
        }
        cache.entries.insert(canon_url.to_owned(), CachedPreview::transient_error(now));
        PreviewFetchOutcome::Failed
    }

    async fn resolve_single(
        &self,
        canon_url: &str,
        parsed_url: &Url,
        deadline: Instant,
    ) -> PreviewFetchOutcome {
        let cache = &self.service.link_preview_cache;
        let now = cache.now();
        let initial_hit = cache.entries.get(canon_url);
        if let Some(ref hit) = initial_hit
            && let Some(outcome) = Self::resolve_from_cached_hit(hit, now)
        {
            return outcome;
        }
        if self.service.fetcher.is_offline() {
            return Self::serve_stale_read_only(initial_hit.as_ref(), now);
        }
        let Some(host) = normalized_host(parsed_url) else {
            return PreviewFetchOutcome::Resolved(None);
        };

        // Fixed lock hierarchy: per-URL single-flight -> per-host semaphore -> global semaphore.
        let Some(_url_lock) =
            await_within_deadline(deadline, cache.url_locks.acquire(canon_url)).await
        else {
            let latest = cache.entries.get(canon_url);
            return Self::serve_stale_read_only(latest.as_ref(), cache.now());
        };

        let now = cache.now();
        let existing = cache.entries.get(canon_url);
        if let Some(ref hit) = existing
            && let Some(outcome) = Self::resolve_from_cached_hit(hit, now)
        {
            return outcome;
        }
        if cache.is_host_in_cooldown(&host, now) {
            return Self::serve_stale_read_only(existing.as_ref(), now);
        }

        let host_sem = cache.host_semaphores.get_or_create(&host);
        let Some(Ok(host_permit)) = await_within_deadline(deadline, host_sem.acquire_owned()).await
        else {
            return Self::serve_stale_read_only(existing.as_ref(), cache.now());
        };
        let Some(Ok(global_permit)) =
            await_within_deadline(deadline, cache.fetch_semaphore.acquire()).await
        else {
            return Self::serve_stale_read_only(existing.as_ref(), cache.now());
        };

        let fetch_started_at = cache.now();
        if cache.is_host_in_cooldown(&host, fetch_started_at) {
            return Self::serve_stale_read_only(existing.as_ref(), fetch_started_at);
        }
        let remaining_for_fetch = deadline.saturating_duration_since(Instant::now());
        if remaining_for_fetch.is_zero() {
            return Self::serve_stale_read_only(existing.as_ref(), fetch_started_at);
        }
        let truncated_by_batch_deadline = remaining_for_fetch < LINK_PREVIEW_FETCH_TIMEOUT;
        let fetch_budget = remaining_for_fetch.min(LINK_PREVIEW_FETCH_TIMEOUT);

        let fetch_res = tokio::time::timeout(
            fetch_budget,
            self.service.fetcher.fetch_html_head_prefix(parsed_url, MAX_LINK_PREVIEW_HEAD_BYTES),
        )
        .await;
        drop(global_permit);
        drop(host_permit);

        Self::handle_fetch_outcome(
            cache,
            canon_url,
            parsed_url,
            &host,
            existing.as_ref(),
            fetch_res,
            fetch_started_at,
            truncated_by_batch_deadline,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    async fn handle_fetch_outcome(
        cache: &LinkPreviewCache,
        canon_url: &str,
        parsed_url: &Url,
        host: &str,
        existing: Option<&CachedPreview>,
        fetch_res: Result<anyhow::Result<Option<HtmlHeadPrefix>>, tokio::time::error::Elapsed>,
        fetch_started_at: Instant,
        truncated_by_batch_deadline: bool,
    ) -> PreviewFetchOutcome {
        let finished_at = cache.now();
        match fetch_res {
            Ok(Ok(Some(prefix))) => {
                let final_url = prefix.final_url;
                let base_for_extract = final_url.clone();
                let html = prefix.html;
                let extracted = tokio::task::spawn_blocking(move || {
                    extract_preview_thumbnail_from_html(&html, Some(&base_for_extract))
                })
                .await
                .ok()
                .flatten()
                .and_then(|thumb| resolve_and_validate_thumbnail_url(&thumb, Some(&final_url)));

                cache.record_host_success(host, fetch_started_at);
                cache.entries.insert(
                    canon_url.to_owned(),
                    CachedPreview::found(extracted.clone(), finished_at),
                );
                PreviewFetchOutcome::Resolved(extracted)
            }
            Ok(Ok(None)) => {
                cache.record_host_success(host, fetch_started_at);
                cache.entries.insert(canon_url.to_owned(), CachedPreview::found(None, finished_at));
                PreviewFetchOutcome::Resolved(None)
            }
            Ok(Err(err)) => match classify_preview_error(&err) {
                PreviewErrorClass::Offline => Self::serve_stale_read_only(existing, finished_at),
                PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success } => {
                    if counts_as_host_success {
                        cache.record_host_success(host, fetch_started_at);
                    }
                    cache
                        .entries
                        .insert(canon_url.to_owned(), CachedPreview::found(None, finished_at));
                    PreviewFetchOutcome::Resolved(None)
                }
                PreviewErrorClass::RateLimitedOrBotChallenge => {
                    tracing::debug!(
                        url = %parsed_url,
                        host = %host,
                        error = %err,
                        "Board link preview fetch rate-limited or bot-challenged"
                    );
                    cache.record_host_rate_limited(host, finished_at);
                    Self::fallback_or_record_failure(cache, canon_url, existing, finished_at)
                }
                PreviewErrorClass::Transient => {
                    tracing::debug!(
                        url = %parsed_url,
                        host = %host,
                        error = %err,
                        "Board link preview fetch failed"
                    );
                    cache.record_host_transient_failure(host, finished_at);
                    Self::fallback_or_record_failure(cache, canon_url, existing, finished_at)
                }
            },
            Err(_) => {
                tracing::debug!(
                    url = %parsed_url,
                    host = %host,
                    truncated_by_batch_deadline,
                    "Board link preview fetch timed out"
                );
                if truncated_by_batch_deadline {
                    Self::serve_stale_read_only(existing, finished_at)
                } else {
                    cache.record_host_transient_failure(host, finished_at);
                    Self::fallback_or_record_failure(cache, canon_url, existing, finished_at)
                }
            }
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::sync::atomic::{AtomicUsize, Ordering};

    use tokio::sync::Notify;

    use super::*;
    use crate::{
        config::Config,
        db::Db,
        ingest::{DynFeedFetcher, FeedFetcher},
        media::{MediaStore, ytdlp::DynVideoDownloader},
        service::{ServiceRuntimeParts, enrich::ArtistEnricher, smarttube::DynLoungeTransport},
    };

    type MockHeadResponder =
        Arc<dyn Fn(&Url, usize) -> anyhow::Result<Option<HtmlHeadPrefix>> + Send + Sync>;

    struct MockPreviewFetcher {
        calls: Arc<AtomicUsize>,
        responder: MockHeadResponder,
    }

    impl FeedFetcher for MockPreviewFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
        }

        fn fetch_html_head_prefix(
            &self,
            url: &Url,
            max_bytes: usize,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<HtmlHeadPrefix>>> + Send
        {
            self.calls.fetch_add(1, Ordering::AcqRel);
            let res = (self.responder)(url, max_bytes);
            std::future::ready(res)
        }
    }

    struct BlockingPreviewFetcher {
        calls: Arc<AtomicUsize>,
        active: Arc<AtomicUsize>,
        peak_active: Arc<AtomicUsize>,
        gate: Arc<Notify>,
        html: String,
    }

    impl FeedFetcher for BlockingPreviewFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
        }

        fn fetch_html_head_prefix(
            &self,
            url: &Url,
            _max_bytes: usize,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<HtmlHeadPrefix>>> + Send
        {
            let calls = Arc::clone(&self.calls);
            let active = Arc::clone(&self.active);
            let peak = Arc::clone(&self.peak_active);
            let gate = Arc::clone(&self.gate);
            let html = self.html.clone();
            let final_url = url.clone();
            async move {
                calls.fetch_add(1, Ordering::AcqRel);
                let now_active = active.fetch_add(1, Ordering::AcqRel) + 1;
                peak.fetch_max(now_active, Ordering::AcqRel);
                gate.notified().await;
                active.fetch_sub(1, Ordering::AcqRel);
                Ok(Some(HtmlHeadPrefix { html, final_url }))
            }
        }
    }

    fn html_prefix(url: &Url, html: &str) -> HtmlHeadPrefix {
        HtmlHeadPrefix { html: html.to_owned(), final_url: url.clone() }
    }

    #[tokio::test]
    async fn resolve_batch_short_circuits_ssrf_hn_youtube_binary_and_caches_hits_and_empty() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockPreviewFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url, max_bytes| {
                assert_eq!(max_bytes, MAX_LINK_PREVIEW_HEAD_BYTES);
                match url.as_str() {
                    "https://blog.example.com/post-1" => Ok(Some(html_prefix(
                        url,
                        r#"<html><head><meta property="og:image" content="http://cdn.example.com/a.jpg"><meta property="og:image:secure_url" content="https://cdn.example.com/a.jpg"></head></html>"#,
                    ))),
                    "https://blog.example.com/no-meta" => Ok(Some(html_prefix(
                        url,
                        r#"<html><head><title>Plain</title></head><body><img src="https://cdn.example.com/nav.png"></body></html>"#,
                    ))),
                    "https://blog.example.com/404" => {
                        Err(HttpFetchError::HttpStatus { status: StatusCode::NOT_FOUND }.into())
                    }
                    "https://blog.example.com/non-html" => Ok(None),
                    other => panic!("unexpected network fetch for {other}"),
                }
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        let urls = vec![
            "http://127.0.0.1/secret".to_owned(),
            "https://user:pass@example.com/priv".to_owned(),
            "javascript:alert(1)".to_owned(),
            "https://news.ycombinator.com/item?id=123456".to_owned(),
            "https://youtu.be/dQw4w9WgXcQ".to_owned(),
            "https://example.com/paper.pdf".to_owned(),
            "https://example.com/ep.mp3".to_owned(),
            "https://example.com/clip.mp4".to_owned(),
            "https://blog.example.com/post-1".to_owned(),
            "https://BLOG.EXAMPLE.COM/post-1".to_owned(),
            "https://blog.example.com/no-meta".to_owned(),
            "https://blog.example.com/404".to_owned(),
            "https://blog.example.com/non-html".to_owned(),
        ];

        let first = svc.link_previews().resolve_batch(&urls).await.unwrap();
        // Only 4 real network fetches (post-1 deduplicated across case variants!)
        assert_eq!(calls.load(Ordering::Acquire), 4);
        assert_eq!(first.failed_urls, Vec::<String>::new());
        assert_eq!(first.previews["http://127.0.0.1/secret"], None);
        assert_eq!(first.previews["https://user:pass@example.com/priv"], None);
        assert_eq!(first.previews["javascript:alert(1)"], None);
        assert_eq!(first.previews["https://news.ycombinator.com/item?id=123456"], None);
        assert_eq!(
            first.previews["https://youtu.be/dQw4w9WgXcQ"].as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        );
        assert_eq!(first.previews["https://example.com/paper.pdf"], None);
        assert_eq!(first.previews["https://example.com/ep.mp3"], None);
        assert_eq!(first.previews["https://example.com/clip.mp4"], None);
        assert_eq!(
            first.previews["https://blog.example.com/post-1"].as_deref(),
            Some("https://cdn.example.com/a.jpg")
        );
        assert_eq!(
            first.previews["https://BLOG.EXAMPLE.COM/post-1"].as_deref(),
            Some("https://cdn.example.com/a.jpg")
        );
        assert_eq!(first.previews["https://blog.example.com/no-meta"], None);
        assert_eq!(first.previews["https://blog.example.com/404"], None);
        assert_eq!(first.previews["https://blog.example.com/non-html"], None);

        // Read-only cache peek finds positive hit and returns None for authoritative empty
        assert_eq!(
            svc.link_preview_cache.peek("https://blog.example.com/post-1").as_deref(),
            Some("https://cdn.example.com/a.jpg")
        );
        assert_eq!(svc.link_preview_cache.peek("https://blog.example.com/no-meta"), None);

        // Second call serves all hits & authoritative empties from cache (zero new fetches)
        let second = svc.link_previews().resolve_batch(&urls).await.unwrap();
        assert_eq!(calls.load(Ordering::Acquire), 4);
        assert_eq!(second, first);
    }

    #[tokio::test]
    async fn resolve_batch_coalesces_single_flight_and_caps_per_host_concurrency() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let active = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let gate = Arc::new(Notify::new());
        let fetcher = BlockingPreviewFetcher {
            calls: Arc::clone(&calls),
            active: Arc::clone(&active),
            peak_active: Arc::clone(&peak),
            gate: Arc::clone(&gate),
            html: r#"<html><head><meta property="og:image" content="https://cdn.example.com/shared.jpg"></head></html>"#
                .to_owned(),
        };
        let svc = Arc::new(RocheService::new(db, fetcher, Config::default()));

        // 1. Single-flight coalescing for identical URL across concurrent callers
        let s1 = Arc::clone(&svc);
        let s2 = Arc::clone(&svc);
        let t1 = tokio::spawn(async move {
            s1.link_previews()
                .resolve_batch(&["https://same.example.com/one".to_owned()])
                .await
                .unwrap()
        });
        let t2 = tokio::spawn(async move {
            s2.link_previews()
                .resolve_batch(&["https://same.example.com/one".to_owned()])
                .await
                .unwrap()
        });
        tokio::time::sleep(Duration::from_millis(25)).await;
        assert_eq!(calls.load(Ordering::Acquire), 1);
        gate.notify_waiters();
        let (r1, r2) = tokio::join!(t1, t2);
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(
            r1.unwrap().previews["https://same.example.com/one"].as_deref(),
            Some("https://cdn.example.com/shared.jpg")
        );
        assert_eq!(
            r2.unwrap().previews["https://same.example.com/one"].as_deref(),
            Some("https://cdn.example.com/shared.jpg")
        );

        // 2. Per-host concurrency cap (2) across 4 distinct URLs on the same host
        peak.store(0, Ordering::Release);
        let s3 = Arc::clone(&svc);
        let batch_task = tokio::spawn(async move {
            s3.link_previews()
                .resolve_batch(&[
                    "https://busy.example.com/1".to_owned(),
                    "https://busy.example.com/2".to_owned(),
                    "https://busy.example.com/3".to_owned(),
                    "https://busy.example.com/4".to_owned(),
                ])
                .await
                .unwrap()
        });
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert_eq!(
            peak.load(Ordering::Acquire),
            MAX_PER_HOST_PREVIEW_CONCURRENCY,
            "per-host concurrency must never exceed 2"
        );
        // Release first 2, wait briefly, then release remaining 2
        gate.notify_waiters();
        tokio::time::sleep(Duration::from_millis(25)).await;
        assert!(peak.load(Ordering::Acquire) <= MAX_PER_HOST_PREVIEW_CONCURRENCY);
        gate.notify_waiters();
        let batch_res = batch_task.await.unwrap();
        assert_eq!(batch_res.previews.len(), 4);
        assert_eq!(batch_res.failed_urls, Vec::<String>::new());
    }

    #[tokio::test]
    async fn host_cooldowns_isolate_hosts_and_serve_stale_while_error() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockPreviewFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url, _| match url.host_str() {
                Some("limited.example.com") => {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::TOO_MANY_REQUESTS }.into())
                }
                Some("flaky.example.com") => {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::SERVICE_UNAVAILABLE }
                        .into())
                }
                Some("healthy.example.com") => Ok(Some(html_prefix(
                    url,
                    r#"<html><head><meta name="twitter:image:src" content="https://cdn.healthy.example.com/ok.png"></head></html>"#,
                ))),
                other => panic!("unexpected host {other:?}"),
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        // 1. 429 on limited.example.com trips 10m cooldown ONLY for limited.example.com
        let res1 = svc
            .link_previews()
            .resolve_batch(&[
                "https://limited.example.com/a".to_owned(),
                "https://healthy.example.com/ok".to_owned(),
            ])
            .await
            .unwrap();
        assert_eq!(res1.failed_urls, vec!["https://limited.example.com/a".to_owned()]);
        assert_eq!(
            res1.previews["https://healthy.example.com/ok"].as_deref(),
            Some("https://cdn.healthy.example.com/ok.png")
        );
        assert_eq!(calls.load(Ordering::Acquire), 2);

        // Second distinct URL on limited.example.com short-circuits via host cooldown
        let res2 = svc
            .link_previews()
            .resolve_batch(&["https://limited.example.com/b".to_owned()])
            .await
            .unwrap();
        assert_eq!(res2.failed_urls, vec!["https://limited.example.com/b".to_owned()]);
        assert_eq!(calls.load(Ordering::Acquire), 2);

        // 2. 3 consecutive 503 failures on flaky.example.com trip 2m host cooldown
        for i in 1..=3 {
            let r = svc
                .link_previews()
                .resolve_batch(&[format!("https://flaky.example.com/{i}")])
                .await
                .unwrap();
            assert_eq!(r.failed_urls, vec![format!("https://flaky.example.com/{i}")]);
        }
        let calls_after_three = calls.load(Ordering::Acquire);
        assert_eq!(calls_after_three, 5);
        let r4 = svc
            .link_previews()
            .resolve_batch(&["https://flaky.example.com/4".to_owned()])
            .await
            .unwrap();
        assert_eq!(r4.failed_urls, vec!["https://flaky.example.com/4".to_owned()]);
        assert_eq!(calls.load(Ordering::Acquire), calls_after_three);

        // 3. Stale-while-error: seed flaky URL, advance past 6h fresh TTL (still within 24h stale),
        //    and confirm stale value is returned without failing when upstream 503s!
        svc.link_preview_cache.seed_found(
            "https://flaky.example.com/stale",
            Some("https://cdn.example.com/stale.jpg".to_owned()),
        );
        svc.link_preview_cache
            .advance_clock_for_test(POSITIVE_PREVIEW_FRESH_TTL + Duration::from_mins(5));
        let stale_res = svc
            .link_previews()
            .resolve_batch(&["https://flaky.example.com/stale".to_owned()])
            .await
            .unwrap();
        assert_eq!(stale_res.failed_urls, Vec::<String>::new());
        assert_eq!(
            stale_res.previews["https://flaky.example.com/stale"].as_deref(),
            Some("https://cdn.example.com/stale.jpg")
        );
    }

    #[tokio::test]
    async fn offline_mode_serves_cached_previews_read_only_without_mutating_cache() {
        let offline_db = Db::connect("sqlite::memory:").await.unwrap();
        let config = Config::default();
        let media_store = MediaStore::new(&config.storage.media_dir);
        let offline_svc = RocheService::with_parts(
            offline_db,
            config,
            ServiceRuntimeParts {
                media_store,
                fetcher: DynFeedFetcher::offline(),
                video_downloader: DynVideoDownloader::offline(),
                artist_enricher: ArtistEnricher::default_for_runtime(),
                lounge_transport: DynLoungeTransport::offline(),
            },
        );
        offline_svc.link_preview_cache.seed_found(
            "https://cached.example.com/post",
            Some("https://cdn.example.com/cached.jpg".to_owned()),
        );
        offline_svc
            .link_preview_cache
            .advance_clock_for_test(POSITIVE_PREVIEW_FRESH_TTL + Duration::from_mins(1));

        let offline_res = offline_svc
            .link_previews()
            .resolve_batch(&[
                "https://cached.example.com/post".to_owned(),
                "https://uncached.example.com/miss".to_owned(),
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ".to_owned(),
            ])
            .await
            .unwrap();
        assert_eq!(
            offline_res.previews["https://cached.example.com/post"].as_deref(),
            Some("https://cdn.example.com/cached.jpg")
        );
        assert_eq!(
            offline_res.previews["https://www.youtube.com/watch?v=dQw4w9WgXcQ"].as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        );
        assert_eq!(offline_res.failed_urls, vec!["https://uncached.example.com/miss".to_owned()]);
        // Confirm miss was NOT written into cache in offline mode
        assert!(
            offline_svc
                .link_preview_cache
                .entries
                .get("https://uncached.example.com/miss")
                .is_none()
        );
    }

    #[tokio::test]
    async fn resolve_batch_enforces_max_urls_limit() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db, crate::ingest::OfflineFeedFetcher, Config::default());
        let too_many: Vec<String> = (0..=MAX_BOARD_PREVIEW_BATCH_URLS)
            .map(|i| format!("https://example.com/{i}"))
            .collect();
        let err = svc.link_previews().resolve_batch(&too_many).await.unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)));
    }

    #[tokio::test]
    async fn resolve_batch_resolves_relative_og_image_against_redirect_final_url() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockPreviewFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url, _| {
                match url.as_str() {
                "https://short.example.com/rel" => Ok(Some(HtmlHeadPrefix {
                    html: r#"<html><head><meta property="og:image" content="../img/hero.webp"></head></html>"#
                        .to_owned(),
                    final_url: Url::parse("https://dest.example.com/posts/2026/article").unwrap(),
                })),
                "https://short.example.com/proto" => Ok(Some(HtmlHeadPrefix {
                    html: r#"<html><head><meta property="og:image" content="//cdn.dest.example.com/card.jpg"></head></html>"#
                        .to_owned(),
                    final_url: Url::parse("https://dest.example.com/posts/2026/other").unwrap(),
                })),
                other => panic!("unexpected URL {other}"),
            }
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());
        let res = svc
            .link_previews()
            .resolve_batch(&[
                "https://short.example.com/rel".to_owned(),
                "https://short.example.com/proto".to_owned(),
            ])
            .await
            .unwrap();
        assert_eq!(res.failed_urls, Vec::<String>::new());
        assert_eq!(
            res.previews["https://short.example.com/rel"].as_deref(),
            Some("https://dest.example.com/posts/img/hero.webp")
        );
        assert_eq!(
            res.previews["https://short.example.com/proto"].as_deref(),
            Some("https://cdn.dest.example.com/card.jpg")
        );
    }

    #[tokio::test]
    async fn classify_preview_error_treats_ssrf_redirect_transport_as_authoritative_empty() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        // Construct a real `HttpFetchError::Transport(reqwest::Error)` whose source chain carries
        // `SsrfBlockedError` (matching `SafeHttpClient`'s redirect policy).
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            if let Ok((mut stream, _)) = listener.accept().await {
                let mut buf = [0u8; 512];
                let _ = stream.read(&mut buf).await;
                let _ = stream
                    .write_all(
                        b"HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1/private\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    )
                    .await;
            }
        });
        let ssrf_redirect_client = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                attempt.error(SsrfBlockedError("Blocked redirect to loopback".to_owned()))
            }))
            .build()
            .unwrap();
        let real_redirect_err =
            ssrf_redirect_client.get(format!("http://{addr}/start")).send().await.unwrap_err();
        let ssrf_err_wrapped = anyhow::Error::from(HttpFetchError::Transport(real_redirect_err));
        assert_eq!(
            classify_preview_error(&ssrf_err_wrapped),
            PreviewErrorClass::AuthoritativeEmpty { counts_as_host_success: false }
        );
    }

    #[tokio::test]
    async fn resolve_batch_classifies_permanent_4xx_decode_and_ssrf_without_host_cooldown() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockPreviewFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url, _| match url.path() {
                "/403-a" | "/403-b" | "/403-c" => {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::FORBIDDEN }.into())
                }
                "/451" => Err(HttpFetchError::HttpStatus {
                    status: StatusCode::UNAVAILABLE_FOR_LEGAL_REASONS,
                }
                .into()),
                "/bad-enc" => {
                    Err(HttpFetchError::UnsupportedContentEncoding { encoding: "zstd".to_owned() }
                        .into())
                }
                "/bad-gz" => {
                    Err(HttpFetchError::DecompressionFailed { reason: "corrupt gzip".to_owned() }
                        .into())
                }
                "/ssrf" => {
                    Err(HttpFetchError::BlockedUrl(SsrfBlockedError("private IP".to_owned()))
                        .into())
                }
                "/ok" => Ok(Some(html_prefix(
                    url,
                    r#"<html><head><meta property="og:image" content="https://cdn.example.com/still-ok.jpg"></head></html>"#,
                ))),
                "/503-a" | "/503-b" | "/503-c" => {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::SERVICE_UNAVAILABLE }
                        .into())
                }
                other => panic!("unexpected path {other}"),
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        // 1. Multiple 403 / 451 / decode / SSRF errors on the same host resolve as authoritative
        //    empty (not failed_urls) and NEVER trip host cooldown so `/ok` still succeeds.
        let batch_urls: Vec<String> =
            ["/403-a", "/403-b", "/403-c", "/451", "/bad-enc", "/bad-gz", "/ssrf"]
                .into_iter()
                .map(|p| format!("https://mixed.example.com{p}"))
                .collect();
        let res = svc.link_previews().resolve_batch(&batch_urls).await.unwrap();
        assert_eq!(res.failed_urls, Vec::<String>::new());
        assert_eq!(res.previews.len(), 7);
        assert!(res.previews.values().all(Option::is_none));
        assert!(
            !svc.link_preview_cache
                .is_host_in_cooldown("mixed.example.com", svc.link_preview_cache.now())
        );

        let ok_res = svc
            .link_previews()
            .resolve_batch(&["https://mixed.example.com/ok".to_owned()])
            .await
            .unwrap();
        assert_eq!(
            ok_res.previews["https://mixed.example.com/ok"].as_deref(),
            Some("https://cdn.example.com/still-ok.jpg")
        );

        // 2. An SSRF error on a host with 2 consecutive 503 failures must NOT clear its failure
        //    streak, so the 3rd 503 still trips cooldown.
        for path in ["/503-a", "/503-b"] {
            let r = svc
                .link_previews()
                .resolve_batch(&[format!("https://streak.example.com{path}")])
                .await
                .unwrap();
            assert_eq!(r.failed_urls.len(), 1);
        }
        let ssrf_r = svc
            .link_previews()
            .resolve_batch(&["https://streak.example.com/ssrf".to_owned()])
            .await
            .unwrap();
        assert_eq!(ssrf_r.failed_urls, Vec::<String>::new());
        assert_eq!(ssrf_r.previews["https://streak.example.com/ssrf"], None);
        let third_503 = svc
            .link_previews()
            .resolve_batch(&["https://streak.example.com/503-c".to_owned()])
            .await
            .unwrap();
        assert_eq!(third_503.failed_urls.len(), 1);
        assert!(
            svc.link_preview_cache
                .is_host_in_cooldown("streak.example.com", svc.link_preview_cache.now())
        );
    }

    #[tokio::test]
    async fn resolve_batch_strips_fragments_rejects_oversized_urls_and_interleaves_hosts() {
        // 1. Round-robin host interleaving prevents one host from stalling others
        let raw_groups = vec![
            (
                "https://slow.example.com/1".to_owned(),
                Url::parse("https://slow.example.com/1").unwrap(),
                vec!["https://slow.example.com/1".to_owned()],
            ),
            (
                "https://slow.example.com/2".to_owned(),
                Url::parse("https://slow.example.com/2").unwrap(),
                vec!["https://slow.example.com/2".to_owned()],
            ),
            (
                "https://slow.example.com/3".to_owned(),
                Url::parse("https://slow.example.com/3").unwrap(),
                vec!["https://slow.example.com/3".to_owned()],
            ),
            (
                "https://fast.example.com/1".to_owned(),
                Url::parse("https://fast.example.com/1").unwrap(),
                vec!["https://fast.example.com/1".to_owned()],
            ),
            (
                "https://fast.example.com/2".to_owned(),
                Url::parse("https://fast.example.com/2").unwrap(),
                vec!["https://fast.example.com/2".to_owned()],
            ),
        ];
        let interleaved_keys: Vec<String> =
            interleave_groups_by_host(raw_groups).into_iter().map(|(k, _, _)| k).collect();
        assert_eq!(
            interleaved_keys,
            vec![
                "https://slow.example.com/1",
                "https://fast.example.com/1",
                "https://slow.example.com/2",
                "https://fast.example.com/2",
                "https://slow.example.com/3",
            ]
        );

        // 2. Fragment coalescing + oversized (> MAX_SYNC_URL_LEN) URL rejection
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockPreviewFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url, _| {
                assert!(url.fragment().is_none(), "fragment must be stripped before fetch");
                Ok(Some(html_prefix(
                    url,
                    r#"<html><head><meta property="og:image" content="https://cdn.example.com/frag.webp"></head></html>"#,
                )))
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());
        let oversized = format!("https://example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        let res = svc
            .link_previews()
            .resolve_batch(&[
                "https://frag.example.com/post#intro".to_owned(),
                "https://frag.example.com/post#conclusion".to_owned(),
                oversized.clone(),
            ])
            .await
            .unwrap();
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(res.failed_urls, Vec::<String>::new());
        assert_eq!(
            res.previews["https://frag.example.com/post#intro"].as_deref(),
            Some("https://cdn.example.com/frag.webp")
        );
        assert_eq!(
            res.previews["https://frag.example.com/post#conclusion"].as_deref(),
            Some("https://cdn.example.com/frag.webp")
        );
        assert_eq!(res.previews[&oversized], None);
        assert_eq!(
            svc.link_preview_cache
                .peek(&canonicalize_preview_url("https://frag.example.com/post#other").unwrap())
                .as_deref(),
            Some("https://cdn.example.com/frag.webp")
        );
    }
}
