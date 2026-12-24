use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use futures_util::stream::{self, StreamExt as _};
use moka::{Expiry, sync::Cache};
use reqwest::StatusCode;
use roche_core::dearrow::{
    DeArrowBranding, MAX_DEARROW_BATCH_VIDEO_IDS, dearrow_branding_prefix_url, dearrow_hash_prefix,
    is_valid_dearrow_video_id, parse_dearrow_branding_prefix_response,
};
use serde::Serialize;
use tokio::sync::Semaphore;

use super::{AppError, RocheService};
use crate::{
    content::HttpFetchError,
    ingest::{FeedFetcher as _, is_offline_blocked},
    util::keyed_locks::KeyedAsyncLocks,
};

const MAX_DEARROW_CACHE_WEIGHT_BYTES: u64 = 16 * 1024 * 1024; // 16 MiB estimated memory cap
const MAX_DEARROW_RESPONSE_BYTES: usize = 2 * 1024 * 1024; // 2 MiB
const DEARROW_FETCH_TIMEOUT: Duration = Duration::from_secs(5);
const DEARROW_BATCH_DEADLINE: Duration = Duration::from_secs(12);
const DEARROW_BATCH_CONCURRENCY: usize = 4;
const MAX_GLOBAL_DEARROW_CONCURRENCY: usize = 6;

const POSITIVE_BUCKET_TTL: Duration = Duration::from_hours(1);
const STALE_EVICTION_TTL: Duration = Duration::from_hours(24);
const NOT_FOUND_BUCKET_TTL: Duration = Duration::from_mins(15);
const TRANSIENT_ERROR_BUCKET_TTL: Duration = Duration::from_mins(2);

const HOST_RATE_LIMIT_COOLDOWN: Duration = Duration::from_secs(90);
const HOST_TRANSIENT_FAILURE_COOLDOWN: Duration = Duration::from_secs(30);
const CONSECUTIVE_FAILURES_FOR_COOLDOWN: u32 = 3;

#[derive(Debug, Clone)]
enum CachedPrefixKind {
    Found(Arc<HashMap<String, DeArrowBranding>>),
    NotFound,
    TransientError,
}

#[derive(Debug, Clone)]
struct CachedPrefixBucket {
    kind: CachedPrefixKind,
    fetched_at: Instant,
    retry_after: Option<Instant>,
}

impl CachedPrefixBucket {
    const fn found(entries: Arc<HashMap<String, DeArrowBranding>>, now: Instant) -> Self {
        Self { kind: CachedPrefixKind::Found(entries), fetched_at: now, retry_after: None }
    }

    const fn not_found(now: Instant) -> Self {
        Self { kind: CachedPrefixKind::NotFound, fetched_at: now, retry_after: None }
    }

    const fn transient_error(now: Instant) -> Self {
        Self { kind: CachedPrefixKind::TransientError, fetched_at: now, retry_after: None }
    }

    const fn hard_ttl(&self) -> Duration {
        match self.kind {
            CachedPrefixKind::Found(_) => STALE_EVICTION_TTL,
            CachedPrefixKind::NotFound => NOT_FOUND_BUCKET_TTL,
            CachedPrefixKind::TransientError => TRANSIENT_ERROR_BUCKET_TTL,
        }
    }

    fn remaining_hard_ttl(&self, now: Instant) -> Duration {
        self.hard_ttl().saturating_sub(now.saturating_duration_since(self.fetched_at))
    }

    fn is_within_stale_window(&self, now: Instant) -> bool {
        now.saturating_duration_since(self.fetched_at) < STALE_EVICTION_TTL
    }

    fn is_fresh(&self, now: Instant) -> bool {
        match self.kind {
            CachedPrefixKind::Found(_) => {
                now.saturating_duration_since(self.fetched_at) < POSITIVE_BUCKET_TTL
            }
            CachedPrefixKind::NotFound => {
                now.saturating_duration_since(self.fetched_at) < NOT_FOUND_BUCKET_TTL
            }
            CachedPrefixKind::TransientError => {
                now.saturating_duration_since(self.fetched_at) < TRANSIENT_ERROR_BUCKET_TTL
            }
        }
    }

    fn is_in_stale_backoff(&self, now: Instant) -> bool {
        matches!(self.kind, CachedPrefixKind::Found(_))
            && self.is_within_stale_window(now)
            && self.retry_after.is_some_and(|until| now < until)
    }

    fn estimated_bytes(&self) -> u32 {
        let payload_bytes: usize = match &self.kind {
            CachedPrefixKind::Found(map) => map
                .values()
                .map(|b| {
                    160usize
                        .saturating_add(b.video_id.len())
                        .saturating_add(b.title.as_ref().map_or(0, String::len))
                        .saturating_add(b.thumbnail_url.as_ref().map_or(0, String::len))
                })
                .sum(),
            CachedPrefixKind::NotFound | CachedPrefixKind::TransientError => 64,
        };
        let total = payload_bytes.saturating_add(128);
        u32::try_from(total).unwrap_or(u32::MAX)
    }
}

struct PrefixBucketExpiry;

impl Expiry<String, CachedPrefixBucket> for PrefixBucketExpiry {
    fn expire_after_create(
        &self,
        _key: &String,
        value: &CachedPrefixBucket,
        created_at: Instant,
    ) -> Option<Duration> {
        Some(value.remaining_hard_ttl(created_at))
    }

    fn expire_after_update(
        &self,
        _key: &String,
        value: &CachedPrefixBucket,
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

/// Memory-bounded in-memory cache of `DeArrow` 4-hex SHA-256 prefix buckets with single-flight
/// per-prefix locking, global outbound concurrency limiting, stale-while-error serving, and
/// host-level rate-limit circuit breaking.
#[derive(Debug, Clone)]
pub struct DeArrowCache {
    buckets: Cache<String, CachedPrefixBucket>,
    prefix_locks: KeyedAsyncLocks<String, ()>,
    fetch_semaphore: Arc<Semaphore>,
    host_cooldown: Arc<Mutex<HostCooldownState>>,
    #[cfg(test)]
    test_time_offset_secs: Arc<std::sync::atomic::AtomicU64>,
}

impl Default for DeArrowCache {
    fn default() -> Self {
        Self::new()
    }
}

impl DeArrowCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            buckets: Cache::builder()
                .max_capacity(MAX_DEARROW_CACHE_WEIGHT_BYTES)
                .weigher(|key: &String, value: &CachedPrefixBucket| {
                    let key_bytes = u32::try_from(key.len()).unwrap_or(u32::MAX);
                    value.estimated_bytes().saturating_add(key_bytes)
                })
                .expire_after(PrefixBucketExpiry)
                .build(),
            prefix_locks: KeyedAsyncLocks::new(),
            fetch_semaphore: Arc::new(Semaphore::new(MAX_GLOBAL_DEARROW_CONCURRENCY)),
            host_cooldown: Arc::new(Mutex::new(HostCooldownState::default())),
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
    fn advance_clock_for_test(&self, delta: Duration) {
        self.test_time_offset_secs.fetch_add(delta.as_secs(), std::sync::atomic::Ordering::AcqRel);
    }

    fn is_in_host_cooldown(&self, now: Instant) -> bool {
        let guard = self.host_cooldown.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.cooldown_until.is_some_and(|until| now < until)
    }

    fn record_upstream_success(&self, fetch_started_at: Instant) {
        let mut guard =
            self.host_cooldown.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if guard.cooldown_until.is_some_and(|until| fetch_started_at < until) {
            return;
        }
        guard.consecutive_failures = 0;
        guard.cooldown_until = None;
    }

    fn record_upstream_rate_limited(&self, now: Instant) {
        let mut guard =
            self.host_cooldown.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        let until = now + HOST_RATE_LIMIT_COOLDOWN;
        guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
    }

    fn record_upstream_transient_failure(&self, now: Instant) {
        let mut guard =
            self.host_cooldown.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        if guard.consecutive_failures >= CONSECUTIVE_FAILURES_FOR_COOLDOWN {
            let until = now + HOST_TRANSIENT_FAILURE_COOLDOWN;
            guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
        }
    }

    #[cfg(test)]
    fn insert_found_now_for_test(&self, prefix: &str, entries: HashMap<String, DeArrowBranding>) {
        let fetched_at = self.now();
        self.buckets
            .insert(prefix.to_owned(), CachedPrefixBucket::found(Arc::new(entries), fetched_at));
    }
}

/// Result returned by [`DeArrowService::lookup_branding`].
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct DeArrowBrandingResponse {
    pub entries: HashMap<String, DeArrowBranding>,
    pub failed_ids: Vec<String>,
}

pub struct DeArrowService<'a> {
    pub(super) service: &'a RocheService,
}

enum PrefixFetchOutcome {
    Found(Arc<HashMap<String, DeArrowBranding>>),
    NotFound,
    Failed,
}

impl DeArrowService<'_> {
    /// Looks up `DeArrow` branding metadata for up to [`MAX_DEARROW_BATCH_VIDEO_IDS`]
    /// `YouTube` video IDs, batching by privacy-preserving 4-hex SHA-256 prefixes.
    pub async fn lookup_branding(
        &self,
        raw_video_ids: &[String],
    ) -> Result<DeArrowBrandingResponse, AppError> {
        if raw_video_ids.len() > MAX_DEARROW_BATCH_VIDEO_IDS {
            return Err(AppError::bad_request(format!(
                "At most {MAX_DEARROW_BATCH_VIDEO_IDS} video IDs may be requested per batch"
            )));
        }

        let mut by_prefix: BTreeMap<String, Vec<String>> = BTreeMap::new();
        let mut seen = HashSet::with_capacity(raw_video_ids.len());
        for raw in raw_video_ids {
            let trimmed = raw.trim();
            if !is_valid_dearrow_video_id(trimmed) || !seen.insert(trimmed.to_owned()) {
                continue;
            }
            if let Some(prefix) = dearrow_hash_prefix(trimmed) {
                by_prefix.entry(prefix).or_default().push(trimmed.to_owned());
            }
        }

        if by_prefix.is_empty() {
            return Ok(DeArrowBrandingResponse::default());
        }

        let deadline = Instant::now() + DEARROW_BATCH_DEADLINE;
        let prefix_batches: Vec<(String, Vec<String>)> = by_prefix.into_iter().collect();
        let resolved: Vec<(Vec<String>, PrefixFetchOutcome)> = stream::iter(prefix_batches)
            .map(|(prefix, ids)| async move {
                let outcome = self.resolve_prefix(&prefix, deadline).await;
                (ids, outcome)
            })
            .buffer_unordered(DEARROW_BATCH_CONCURRENCY)
            .collect()
            .await;

        let mut entries = HashMap::new();
        let mut failed_ids = Vec::new();
        for (ids, outcome) in resolved {
            match outcome {
                PrefixFetchOutcome::Found(bucket) => {
                    for vid in ids {
                        if let Some(branding) = bucket.get(&vid) {
                            entries.insert(vid, branding.clone());
                        }
                    }
                }
                PrefixFetchOutcome::NotFound => {}
                PrefixFetchOutcome::Failed => {
                    failed_ids.extend(ids);
                }
            }
        }
        failed_ids.sort();

        Ok(DeArrowBrandingResponse { entries, failed_ids })
    }

    fn resolve_from_cached_hit(
        hit: &CachedPrefixBucket,
        now: Instant,
    ) -> Option<PrefixFetchOutcome> {
        if hit.is_fresh(now) || hit.is_in_stale_backoff(now) {
            return Some(match &hit.kind {
                CachedPrefixKind::Found(map) => PrefixFetchOutcome::Found(Arc::clone(map)),
                CachedPrefixKind::NotFound => PrefixFetchOutcome::NotFound,
                CachedPrefixKind::TransientError => PrefixFetchOutcome::Failed,
            });
        }
        None
    }

    fn serve_stale_read_only(
        stale_found: Option<&CachedPrefixBucket>,
        now: Instant,
    ) -> PrefixFetchOutcome {
        if let Some(stale) = stale_found
            && stale.is_within_stale_window(now)
            && let CachedPrefixKind::Found(map) = &stale.kind
        {
            return PrefixFetchOutcome::Found(Arc::clone(map));
        }
        PrefixFetchOutcome::Failed
    }

    fn fallback_or_record_failure(
        cache: &DeArrowCache,
        prefix: &str,
        stale_found: Option<&CachedPrefixBucket>,
        now: Instant,
    ) -> PrefixFetchOutcome {
        if let Some(stale) = stale_found
            && stale.is_within_stale_window(now)
            && let CachedPrefixKind::Found(map) = &stale.kind
        {
            let refreshed_stale = CachedPrefixBucket {
                kind: CachedPrefixKind::Found(Arc::clone(map)),
                fetched_at: stale.fetched_at,
                retry_after: Some(now + TRANSIENT_ERROR_BUCKET_TTL),
            };
            cache.buckets.insert(prefix.to_owned(), refreshed_stale);
            return PrefixFetchOutcome::Found(Arc::clone(map));
        }
        cache.buckets.insert(prefix.to_owned(), CachedPrefixBucket::transient_error(now));
        PrefixFetchOutcome::Failed
    }

    async fn resolve_prefix(&self, prefix: &str, deadline: Instant) -> PrefixFetchOutcome {
        let cache = &self.service.dearrow_cache;
        let now = cache.now();
        let initial_hit = cache.buckets.get(prefix);
        if let Some(ref hit) = initial_hit
            && let Some(outcome) = Self::resolve_from_cached_hit(hit, now)
        {
            return outcome;
        }

        // Short-circuit offline mode read-only without acquiring locks or mutating cache state.
        if self.service.fetcher.is_offline() {
            return Self::serve_stale_read_only(initial_hit.as_ref(), now);
        }

        let remaining_before_lock = deadline.saturating_duration_since(Instant::now());
        if remaining_before_lock.is_zero() {
            return Self::serve_stale_read_only(initial_hit.as_ref(), now);
        }

        let Ok(_lock) =
            tokio::time::timeout(remaining_before_lock, cache.prefix_locks.acquire(prefix)).await
        else {
            let latest = cache.buckets.get(prefix);
            return Self::serve_stale_read_only(latest.as_ref(), cache.now());
        };

        let now = cache.now();
        let existing = cache.buckets.get(prefix);
        if let Some(ref hit) = existing
            && let Some(outcome) = Self::resolve_from_cached_hit(hit, now)
        {
            return outcome;
        }

        if cache.is_in_host_cooldown(now) {
            return Self::serve_stale_read_only(existing.as_ref(), now);
        }

        let remaining_budget = deadline.saturating_duration_since(Instant::now());
        if remaining_budget.is_zero() {
            return Self::serve_stale_read_only(existing.as_ref(), now);
        }

        let Some(url) = dearrow_branding_prefix_url(prefix) else {
            return PrefixFetchOutcome::NotFound;
        };

        let Ok(Ok(permit)) =
            tokio::time::timeout(remaining_budget, cache.fetch_semaphore.acquire()).await
        else {
            return Self::serve_stale_read_only(existing.as_ref(), cache.now());
        };

        let fetch_started_at = cache.now();
        if cache.is_in_host_cooldown(fetch_started_at) {
            return Self::serve_stale_read_only(existing.as_ref(), fetch_started_at);
        }

        let remaining_for_fetch = deadline.saturating_duration_since(Instant::now());
        if remaining_for_fetch.is_zero() {
            return Self::serve_stale_read_only(existing.as_ref(), fetch_started_at);
        }
        let truncated_by_batch_deadline = remaining_for_fetch < DEARROW_FETCH_TIMEOUT;
        let fetch_budget = remaining_for_fetch.min(DEARROW_FETCH_TIMEOUT);

        let fetch_res = tokio::time::timeout(
            fetch_budget,
            self.service.fetcher.fetch_json_no_retry(&url, MAX_DEARROW_RESPONSE_BYTES),
        )
        .await;
        drop(permit);

        Self::handle_fetch_outcome(
            cache,
            prefix,
            existing.as_ref(),
            fetch_res,
            fetch_started_at,
            truncated_by_batch_deadline,
        )
        .await
    }

    async fn handle_fetch_outcome(
        cache: &DeArrowCache,
        prefix: &str,
        existing: Option<&CachedPrefixBucket>,
        fetch_res: Result<anyhow::Result<String>, tokio::time::error::Elapsed>,
        fetch_started_at: Instant,
        truncated_by_batch_deadline: bool,
    ) -> PrefixFetchOutcome {
        let finished_at = cache.now();
        match fetch_res {
            Ok(Ok(json_body)) => {
                let expected_prefix = prefix.to_owned();
                let parsed = tokio::task::spawn_blocking(move || {
                    parse_dearrow_branding_prefix_response(&json_body, Some(&expected_prefix))
                })
                .await
                .ok()
                .flatten();

                parsed.map_or_else(
                    || {
                        tracing::debug!(
                            prefix = %prefix,
                            "DeArrow branding prefix lookup returned invalid JSON payload"
                        );
                        cache.record_upstream_transient_failure(finished_at);
                        Self::fallback_or_record_failure(cache, prefix, existing, finished_at)
                    },
                    |entries| {
                        cache.record_upstream_success(fetch_started_at);
                        let entries_arc = Arc::new(entries);
                        cache.buckets.insert(
                            prefix.to_owned(),
                            CachedPrefixBucket::found(Arc::clone(&entries_arc), finished_at),
                        );
                        PrefixFetchOutcome::Found(entries_arc)
                    },
                )
            }
            Ok(Err(err)) if is_http_status(&err, StatusCode::NOT_FOUND) => {
                cache.record_upstream_success(fetch_started_at);
                cache.buckets.insert(prefix.to_owned(), CachedPrefixBucket::not_found(finished_at));
                PrefixFetchOutcome::NotFound
            }
            Ok(Err(err)) if is_rate_limited_or_bot_challenge(&err) => {
                tracing::debug!(
                    prefix = %prefix,
                    error = %err,
                    "DeArrow branding API rate-limited or bot-challenged"
                );
                cache.record_upstream_rate_limited(finished_at);
                Self::fallback_or_record_failure(cache, prefix, existing, finished_at)
            }
            Ok(Err(err)) if is_offline_blocked(&err) => {
                Self::serve_stale_read_only(existing, finished_at)
            }
            Ok(Err(err)) => {
                tracing::debug!(
                    prefix = %prefix,
                    error = %err,
                    "DeArrow branding prefix lookup failed"
                );
                cache.record_upstream_transient_failure(finished_at);
                Self::fallback_or_record_failure(cache, prefix, existing, finished_at)
            }
            Err(_) => {
                tracing::debug!(
                    prefix = %prefix,
                    truncated_by_batch_deadline,
                    "DeArrow branding prefix lookup timed out"
                );
                if truncated_by_batch_deadline {
                    Self::serve_stale_read_only(existing, finished_at)
                } else {
                    cache.record_upstream_transient_failure(finished_at);
                    Self::fallback_or_record_failure(cache, prefix, existing, finished_at)
                }
            }
        }
    }
}

fn is_http_status(err: &anyhow::Error, expected: StatusCode) -> bool {
    err.chain().any(|cause| {
        matches!(
            cause.downcast_ref::<HttpFetchError>(),
            Some(HttpFetchError::HttpStatus { status }) if *status == expected
        )
    })
}

fn is_rate_limited_or_bot_challenge(err: &anyhow::Error) -> bool {
    err.chain().any(|cause| match cause.downcast_ref::<HttpFetchError>() {
        Some(HttpFetchError::BotChallenge { .. }) => true,
        Some(HttpFetchError::HttpStatus { status }) => *status == StatusCode::TOO_MANY_REQUESTS,
        _ => false,
    })
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::sync::atomic::{AtomicUsize, Ordering};

    use roche_core::dearrow::dearrow_hash_prefix;
    use tokio::sync::Notify;
    use url::Url;

    use super::*;
    use crate::{config::Config, db::Db, ingest::FeedFetcher};

    type MockResponder = Arc<dyn Fn(&Url) -> anyhow::Result<String> + Send + Sync>;

    struct MockDeArrowFetcher {
        calls: Arc<AtomicUsize>,
        responder: MockResponder,
    }

    impl FeedFetcher for MockDeArrowFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            self.calls.fetch_add(1, Ordering::AcqRel);
            let res = (self.responder)(url);
            std::future::ready(res)
        }
    }

    struct BlockingSingleFlightFetcher {
        calls: Arc<AtomicUsize>,
        gate: Arc<Notify>,
        body: String,
    }

    impl FeedFetcher for BlockingSingleFlightFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let calls = Arc::clone(&self.calls);
            let gate = Arc::clone(&self.gate);
            let body = self.body.clone();
            async move {
                calls.fetch_add(1, Ordering::AcqRel);
                gate.notified().await;
                Ok(body)
            }
        }
    }

    #[tokio::test]
    async fn lookup_branding_batches_by_prefix_and_caches_hits_and_404s() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let vid_hit = "dQw4w9WgXcQ";
        let vid_404 = "9bZkp7q19f0";
        let prefix_hit = dearrow_hash_prefix(vid_hit).unwrap();
        let prefix_404 = dearrow_hash_prefix(vid_404).unwrap();
        assert_ne!(prefix_hit, prefix_404);

        let calls = Arc::new(AtomicUsize::new(0));
        let prefix_hit_clone = prefix_hit.clone();
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(move |url| {
                if url.path().ends_with(&format!("/{prefix_hit_clone}")) {
                    Ok(format!(
                        r#"{{"{vid_hit}": {{"titles": [{{"title": "Rick Astley Music Video", "original": false, "votes": 10, "locked": false}}], "thumbnails": [{{"timestamp": 31.5, "original": false, "votes": 8, "locked": false}}]}}}}"#
                    ))
                } else {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::NOT_FOUND }.into())
                }
            }),
        };

        let svc = RocheService::new(db, fetcher, Config::default());
        let first = svc
            .dearrow()
            .lookup_branding(&[
                vid_hit.to_owned(),
                vid_hit.to_owned(),
                vid_404.to_owned(),
                "invalid-id".to_owned(),
            ])
            .await
            .unwrap();

        assert_eq!(calls.load(Ordering::Acquire), 2);
        assert_eq!(first.failed_ids, Vec::<String>::new());
        let entry = first.entries.get(vid_hit).unwrap();
        assert_eq!(entry.title.as_deref(), Some("Rick Astley Music Video"));
        assert_eq!(
            entry.thumbnail_url.as_deref(),
            Some(
                "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=31.5"
            )
        );
        assert!(!first.entries.contains_key(vid_404));

        // Second lookup hits cache for both positive and 404 negative buckets.
        let second =
            svc.dearrow().lookup_branding(&[vid_hit.to_owned(), vid_404.to_owned()]).await.unwrap();
        assert_eq!(calls.load(Ordering::Acquire), 2);
        assert_eq!(second.entries.get(vid_hit), Some(entry));
        assert_eq!(second.failed_ids, Vec::<String>::new());
    }

    #[tokio::test]
    async fn lookup_branding_coalesces_concurrent_requests_for_same_prefix() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let vid = "dQw4w9WgXcQ";
        let calls = Arc::new(AtomicUsize::new(0));
        let gate = Arc::new(Notify::new());
        let fetcher = BlockingSingleFlightFetcher {
            calls: Arc::clone(&calls),
            gate: Arc::clone(&gate),
            body: format!(
                r#"{{"{vid}": {{"titles": [{{"title": "Coalesced Title", "original": false, "votes": 5, "locked": false}}], "thumbnails": []}}}}"#
            ),
        };
        let svc = Arc::new(RocheService::new(db, fetcher, Config::default()));
        let svc_a = Arc::clone(&svc);
        let svc_b = Arc::clone(&svc);
        let task_a = tokio::spawn(async move {
            svc_a.dearrow().lookup_branding(&[vid.to_owned()]).await.unwrap()
        });
        let task_b = tokio::spawn(async move {
            svc_b.dearrow().lookup_branding(&[vid.to_owned()]).await.unwrap()
        });

        tokio::task::yield_now().await;
        tokio::time::sleep(Duration::from_millis(20)).await;
        assert_eq!(calls.load(Ordering::Acquire), 1);
        gate.notify_waiters();

        let (res_a, res_b) = tokio::join!(task_a, task_b);
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(res_a.unwrap().entries[vid].title.as_deref(), Some("Coalesced Title"));
        assert_eq!(res_b.unwrap().entries[vid].title.as_deref(), Some("Coalesced Title"));
    }

    #[tokio::test]
    async fn corrupt_200_and_oversized_body_report_failed_ids_and_do_not_poison_positive_cache() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let vid_html = "dQw4w9WgXcQ";
        let vid_big = "9bZkp7q19f0";
        let prefix_html = dearrow_hash_prefix(vid_html).unwrap();

        let calls = Arc::new(AtomicUsize::new(0));
        let prefix_html_clone = prefix_html.clone();
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(move |url| {
                if url.path().ends_with(&format!("/{prefix_html_clone}")) {
                    Ok("<html><body>502 Bad Gateway</body></html>".to_owned())
                } else {
                    Ok("x".repeat(MAX_DEARROW_RESPONSE_BYTES + 1))
                }
            }),
        };

        let svc = RocheService::new(db, fetcher, Config::default());
        let res = svc
            .dearrow()
            .lookup_branding(&[vid_html.to_owned(), vid_big.to_owned()])
            .await
            .unwrap();
        assert!(res.entries.is_empty());
        assert_eq!(res.failed_ids, vec![vid_big.to_owned(), vid_html.to_owned()]);
        // Cached transiently so an immediate retry does not re-hit upstream.
        let calls_after_first = calls.load(Ordering::Acquire);
        let second = svc
            .dearrow()
            .lookup_branding(&[vid_html.to_owned(), vid_big.to_owned()])
            .await
            .unwrap();
        assert_eq!(calls.load(Ordering::Acquire), calls_after_first);
        assert_eq!(second.failed_ids, vec![vid_big.to_owned(), vid_html.to_owned()]);
    }

    #[tokio::test]
    async fn http_429_trips_host_cooldown_and_short_circuits_subsequent_fetches() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|_url| {
                Err(HttpFetchError::HttpStatus { status: StatusCode::TOO_MANY_REQUESTS }.into())
            }),
        };

        let svc = RocheService::new(db, fetcher, Config::default());
        let first = svc.dearrow().lookup_branding(&["dQw4w9WgXcQ".to_owned()]).await.unwrap();
        assert_eq!(first.failed_ids, vec!["dQw4w9WgXcQ".to_owned()]);
        assert_eq!(calls.load(Ordering::Acquire), 1);

        // A completely different prefix must short-circuit via host cooldown without calling upstream.
        let second = svc.dearrow().lookup_branding(&["9bZkp7q19f0".to_owned()]).await.unwrap();
        assert_eq!(second.failed_ids, vec!["9bZkp7q19f0".to_owned()]);
        assert_eq!(calls.load(Ordering::Acquire), 1);
    }

    #[tokio::test]
    async fn stale_found_bucket_is_served_while_upstream_fails_or_offline() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let vid = "dQw4w9WgXcQ";
        let prefix = dearrow_hash_prefix(vid).unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|_url| {
                Err(HttpFetchError::HttpStatus { status: StatusCode::SERVICE_UNAVAILABLE }.into())
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        let mut stale_entries = HashMap::new();
        stale_entries.insert(
            vid.to_owned(),
            DeArrowBranding {
                video_id: vid.to_owned(),
                title: Some("Stale Cached Title".to_owned()),
                title_is_original: false,
                thumbnail_timestamp: None,
                thumbnail_is_original: true,
                thumbnail_is_crowdsourced: false,
                thumbnail_url: None,
            },
        );
        svc.dearrow_cache.insert_found_now_for_test(&prefix, stale_entries);
        svc.dearrow_cache.advance_clock_for_test(POSITIVE_BUCKET_TTL + Duration::from_mins(1));

        let res = svc.dearrow().lookup_branding(&[vid.to_owned()]).await.unwrap();
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(res.failed_ids, Vec::<String>::new());
        assert_eq!(res.entries[vid].title.as_deref(), Some("Stale Cached Title"));

        // Immediate follow-up honors stale backoff without hitting upstream again.
        let res2 = svc.dearrow().lookup_branding(&[vid.to_owned()]).await.unwrap();
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(res2.entries[vid].title.as_deref(), Some("Stale Cached Title"));
    }

    #[tokio::test]
    async fn lookup_branding_reports_failed_ids_in_offline_mode_and_enforces_batch_limit() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|url| {
                Err(HttpFetchError::OfflineModeBlocked { url: url.to_string() }.into())
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        let offline = svc.dearrow().lookup_branding(&["dQw4w9WgXcQ".to_owned()]).await.unwrap();
        assert!(offline.entries.is_empty());
        assert_eq!(offline.failed_ids, vec!["dQw4w9WgXcQ".to_owned()]);

        let oversized: Vec<String> =
            (0..=MAX_DEARROW_BATCH_VIDEO_IDS).map(|i| format!("vid{i:08}")).collect();
        let err = svc.dearrow().lookup_branding(&oversized).await.unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)));
    }

    #[tokio::test]
    async fn real_offline_fetcher_serves_stale_read_only_and_rejects_expired_stale() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let config = Config::default();
        let media_store = crate::media::MediaStore::new(&config.storage.media_dir);
        let parts = crate::service::ServiceRuntimeParts {
            video_downloader: crate::service::DynVideoDownloader::online(
                config.media.clone(),
                media_store.clone(),
            ),
            media_store,
            fetcher: crate::ingest::DynFeedFetcher::offline(),
            artist_enricher: crate::service::ArtistEnricher::default_for_runtime(),
            lounge_transport: crate::service::smarttube::DynLoungeTransport::offline(),
        };
        let svc = RocheService::with_parts(db, config, parts);
        assert!(svc.fetcher.is_offline());

        let vid_expired = "9bZkp7q19f0";
        let prefix_expired = dearrow_hash_prefix(vid_expired).unwrap();
        let mut expired_entries = HashMap::new();
        expired_entries.insert(
            vid_expired.to_owned(),
            DeArrowBranding {
                video_id: vid_expired.to_owned(),
                title: Some("Too Old Title".to_owned()),
                title_is_original: false,
                thumbnail_timestamp: None,
                thumbnail_is_original: true,
                thumbnail_is_crowdsourced: false,
                thumbnail_url: None,
            },
        );
        // Insert vid_expired at t=0, advance 23h, insert vid_live at t=23h, then advance 2h
        // so vid_expired is 25h old (> 24h hard TTL) while vid_live is 2h old (stale but valid).
        svc.dearrow_cache.insert_found_now_for_test(&prefix_expired, expired_entries);
        svc.dearrow_cache.advance_clock_for_test(Duration::from_hours(23));

        let vid_live = "dQw4w9WgXcQ";
        let prefix_live = dearrow_hash_prefix(vid_live).unwrap();
        let mut stale_entries = HashMap::new();
        stale_entries.insert(
            vid_live.to_owned(),
            DeArrowBranding {
                video_id: vid_live.to_owned(),
                title: Some("Offline Stale Title".to_owned()),
                title_is_original: false,
                thumbnail_timestamp: None,
                thumbnail_is_original: true,
                thumbnail_is_crowdsourced: false,
                thumbnail_url: None,
            },
        );
        svc.dearrow_cache.insert_found_now_for_test(&prefix_live, stale_entries);
        svc.dearrow_cache.advance_clock_for_test(Duration::from_hours(2));

        let res = svc
            .dearrow()
            .lookup_branding(&[vid_live.to_owned(), vid_expired.to_owned()])
            .await
            .unwrap();
        assert_eq!(res.entries[vid_live].title.as_deref(), Some("Offline Stale Title"));
        assert!(!res.entries.contains_key(vid_expired));
        assert_eq!(res.failed_ids, vec![vid_expired.to_owned()]);
        // Offline read-only path must not stamp retry_after on the cached bucket.
        assert!(svc.dearrow_cache.buckets.get(&prefix_live).unwrap().retry_after.is_none());
    }

    #[test]
    fn stale_bucket_remaining_hard_ttl_decreases_and_expires_after_24h() {
        let fetched_at = Instant::now();
        let at_23h = fetched_at + Duration::from_hours(23);
        let stale_23h = CachedPrefixBucket {
            kind: CachedPrefixKind::Found(Arc::new(HashMap::new())),
            fetched_at,
            retry_after: Some(at_23h + TRANSIENT_ERROR_BUCKET_TTL),
        };
        let remaining = stale_23h.remaining_hard_ttl(at_23h);
        assert_eq!(remaining, Duration::from_hours(1));

        let at_25h = fetched_at + STALE_EVICTION_TTL + Duration::from_hours(1);
        assert_eq!(stale_23h.remaining_hard_ttl(at_25h), Duration::ZERO);
        assert!(!stale_23h.is_in_stale_backoff(at_25h));
    }

    #[tokio::test]
    async fn batch_deadline_cutoff_does_not_trip_cooldown_or_negative_cache() {
        struct SlowFetcher {
            calls: Arc<AtomicUsize>,
        }
        impl FeedFetcher for SlowFetcher {
            async fn fetch_feed(&self, _url: &Url) -> anyhow::Result<String> {
                self.calls.fetch_add(1, Ordering::AcqRel);
                tokio::time::sleep(Duration::from_secs(2)).await;
                Ok("{}".to_owned())
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let svc =
            RocheService::new(db, SlowFetcher { calls: Arc::clone(&calls) }, Config::default());
        let prefix = dearrow_hash_prefix("dQw4w9WgXcQ").unwrap();

        // Simulate 4 concurrent/sequential batch-deadline cutoffs (< DEARROW_FETCH_TIMEOUT).
        for _ in 0..4 {
            let short_deadline = Instant::now() + Duration::from_millis(40);
            let outcome = svc.dearrow().resolve_prefix(&prefix, short_deadline).await;
            assert!(matches!(outcome, PrefixFetchOutcome::Failed));
        }

        assert_eq!(calls.load(Ordering::Acquire), 4);
        assert!(!svc.dearrow_cache.is_in_host_cooldown(Instant::now()));
        assert!(svc.dearrow_cache.buckets.get(&prefix).is_none());
    }

    #[tokio::test]
    async fn prefix_lock_waiter_respects_deadline_and_serves_stale_read_only() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|_url| Ok("{}".to_owned())),
        };
        let svc = RocheService::new(db, fetcher, Config::default());

        let vid = "dQw4w9WgXcQ";
        let prefix = dearrow_hash_prefix(vid).unwrap();
        let mut stale_entries = HashMap::new();
        stale_entries.insert(
            vid.to_owned(),
            DeArrowBranding {
                video_id: vid.to_owned(),
                title: Some("Held Lock Stale".to_owned()),
                title_is_original: false,
                thumbnail_timestamp: None,
                thumbnail_is_original: true,
                thumbnail_is_crowdsourced: false,
                thumbnail_url: None,
            },
        );
        svc.dearrow_cache.insert_found_now_for_test(&prefix, stale_entries);
        svc.dearrow_cache.advance_clock_for_test(POSITIVE_BUCKET_TTL + Duration::from_mins(1));

        // Hold the prefix lock so the second caller times out waiting for the lock.
        let _held = svc.dearrow_cache.prefix_locks.acquire(&prefix).await;
        let deadline = Instant::now() + Duration::from_millis(40);
        let outcome = svc.dearrow().resolve_prefix(&prefix, deadline).await;
        match outcome {
            PrefixFetchOutcome::Found(map) => {
                assert_eq!(map[vid].title.as_deref(), Some("Held Lock Stale"));
            }
            _ => panic!("expected stale read-only Found on prefix lock timeout"),
        }
        assert!(svc.dearrow_cache.buckets.get(&prefix).unwrap().retry_after.is_none());
        assert_eq!(calls.load(Ordering::Acquire), 0);
    }

    #[tokio::test]
    async fn bot_challenge_triggers_immediate_cooldown_and_three_503s_trip_transient_cooldown() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let fetcher = MockDeArrowFetcher {
            calls: Arc::clone(&calls),
            responder: Arc::new(|_url| {
                Err(HttpFetchError::BotChallenge {
                    status: StatusCode::TOO_MANY_REQUESTS,
                    provider: Some("Cloudflare".to_owned()),
                }
                .into())
            }),
        };
        let svc = RocheService::new(db, fetcher, Config::default());
        let first = svc.dearrow().lookup_branding(&["dQw4w9WgXcQ".to_owned()]).await.unwrap();
        assert_eq!(first.failed_ids, vec!["dQw4w9WgXcQ".to_owned()]);
        assert!(svc.dearrow_cache.is_in_host_cooldown(Instant::now()));

        // Different prefix must short-circuit during bot-challenge cooldown.
        let second = svc.dearrow().lookup_branding(&["9bZkp7q19f0".to_owned()]).await.unwrap();
        assert_eq!(second.failed_ids, vec!["9bZkp7q19f0".to_owned()]);
        assert_eq!(calls.load(Ordering::Acquire), 1);

        // Separate cache: 3 consecutive 503s trip cooldown; a success clears consecutive count.
        let db2 = Db::connect("sqlite::memory:").await.unwrap();
        let calls2 = Arc::new(AtomicUsize::new(0));
        let calls2_clone = Arc::clone(&calls2);
        let fetcher2 = MockDeArrowFetcher {
            calls: calls2,
            responder: Arc::new(move |_url| {
                let n = calls2_clone.load(Ordering::Acquire);
                if n <= 3 {
                    Err(HttpFetchError::HttpStatus { status: StatusCode::SERVICE_UNAVAILABLE }
                        .into())
                } else {
                    Ok("{}".to_owned())
                }
            }),
        };
        let svc2 = RocheService::new(db2, fetcher2, Config::default());
        for vid in ["dQw4w9WgXcQ", "9bZkp7q19f0", "jNQXAC9IVRw"] {
            let _ = svc2.dearrow().lookup_branding(&[vid.to_owned()]).await.unwrap();
        }
        assert!(svc2.dearrow_cache.is_in_host_cooldown(Instant::now()));
        let blocked = svc2.dearrow().lookup_branding(&["M7lc1UVf-VE".to_owned()]).await.unwrap();
        assert_eq!(blocked.failed_ids, vec!["M7lc1UVf-VE".to_owned()]);
        assert_eq!(svc2.dearrow_cache.host_cooldown.lock().unwrap().consecutive_failures, 3);

        // Recording a post-cooldown success resets cooldown and consecutive failure counter.
        svc2.dearrow_cache
            .advance_clock_for_test(HOST_TRANSIENT_FAILURE_COOLDOWN + Duration::from_secs(1));
        svc2.dearrow_cache.record_upstream_success(svc2.dearrow_cache.now());
        assert!(!svc2.dearrow_cache.is_in_host_cooldown(svc2.dearrow_cache.now()));
        assert_eq!(svc2.dearrow_cache.host_cooldown.lock().unwrap().consecutive_failures, 0);
    }

    #[tokio::test]
    async fn pre_cooldown_concurrent_success_does_not_wipe_429_cooldown_and_semaphore_waiter_skips()
    {
        struct CoordinatedFetcher {
            calls: Arc<AtomicUsize>,
            p1_prefix: String,
            p1_failed: Arc<Notify>,
            release_p2: Arc<Notify>,
        }
        impl FeedFetcher for CoordinatedFetcher {
            async fn fetch_feed(&self, url: &Url) -> anyhow::Result<String> {
                self.calls.fetch_add(1, Ordering::AcqRel);
                if url.as_str().ends_with(&format!("/{}", self.p1_prefix)) {
                    self.p1_failed.notify_waiters();
                    return Err(HttpFetchError::HttpStatus {
                        status: StatusCode::TOO_MANY_REQUESTS,
                    }
                    .into());
                }
                // Wait until P1 has tripped cooldown, then succeed with 200 OK.
                self.release_p2.notified().await;
                Ok("{}".to_owned())
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let calls = Arc::new(AtomicUsize::new(0));
        let vid1 = "dQw4w9WgXcQ";
        let vid2 = "9bZkp7q19f0";
        let vid3 = "jNQXAC9IVRw";
        let p1 = dearrow_hash_prefix(vid1).unwrap();
        let p2 = dearrow_hash_prefix(vid2).unwrap();
        let p3 = dearrow_hash_prefix(vid3).unwrap();
        assert_ne!(p1, p2);
        assert_ne!(p2, p3);
        assert_ne!(p1, p3);

        let p1_failed = Arc::new(Notify::new());
        let release_p2 = Arc::new(Notify::new());
        let svc = Arc::new(RocheService::new(
            db,
            CoordinatedFetcher {
                calls: Arc::clone(&calls),
                p1_prefix: p1.clone(),
                p1_failed: Arc::clone(&p1_failed),
                release_p2: Arc::clone(&release_p2),
            },
            Config::default(),
        ));

        // Dispatch P2 first (pre-cooldown), then P1 hits 429 while P2 is still in flight.
        let deadline = Instant::now() + Duration::from_secs(5);
        let svc_p2 = Arc::clone(&svc);
        let p2_clone = p2.clone();
        let h_p2 =
            tokio::spawn(async move { svc_p2.dearrow().resolve_prefix(&p2_clone, deadline).await });
        tokio::task::yield_now().await;

        let p1_outcome = svc.dearrow().resolve_prefix(&p1, deadline).await;
        assert!(matches!(p1_outcome, PrefixFetchOutcome::Failed));
        assert!(svc.dearrow_cache.is_in_host_cooldown(svc.dearrow_cache.now()));

        // Now let P2 complete with 200 OK: cooldown MUST remain active!
        release_p2.notify_one();
        let p2_outcome = h_p2.await.unwrap();
        assert!(matches!(p2_outcome, PrefixFetchOutcome::Found(_)));
        assert!(svc.dearrow_cache.is_in_host_cooldown(svc.dearrow_cache.now()));

        // Verify a semaphore-queued waiter also observes cooldown tripped while waiting:
        let svc2 = Arc::new(RocheService::new(
            Db::connect("sqlite::memory:").await.unwrap(),
            MockDeArrowFetcher {
                calls: Arc::new(AtomicUsize::new(0)),
                responder: Arc::new(|_url| Ok("{}".to_owned())),
            },
            Config::default(),
        ));
        // Exhaust all 6 permits before starting the waiter for p3.
        let mut permits = Vec::new();
        for _ in 0..MAX_GLOBAL_DEARROW_CONCURRENCY {
            permits.push(svc2.dearrow_cache.fetch_semaphore.acquire().await.unwrap());
        }
        let svc2_waiter = Arc::clone(&svc2);
        let p3_clone = p3.clone();
        let h_waiter = tokio::spawn(async move {
            svc2_waiter
                .dearrow()
                .resolve_prefix(&p3_clone, Instant::now() + Duration::from_secs(5))
                .await
        });
        tokio::time::sleep(Duration::from_millis(20)).await;
        svc2.dearrow_cache.record_upstream_rate_limited(svc2.dearrow_cache.now());
        drop(permits);
        let waiter_outcome = h_waiter.await.unwrap();
        assert!(matches!(waiter_outcome, PrefixFetchOutcome::Failed));
    }

    #[tokio::test]
    async fn batch_deadline_cutoff_on_stale_bucket_serves_read_only_without_retry_after() {
        struct SlowFetcher;
        impl FeedFetcher for SlowFetcher {
            async fn fetch_feed(&self, _url: &Url) -> anyhow::Result<String> {
                tokio::time::sleep(Duration::from_secs(2)).await;
                Ok("{}".to_owned())
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let svc = RocheService::new(db, SlowFetcher, Config::default());
        let vid = "dQw4w9WgXcQ";
        let prefix = dearrow_hash_prefix(vid).unwrap();
        let mut entries = HashMap::new();
        entries.insert(
            vid.to_owned(),
            DeArrowBranding {
                video_id: vid.to_owned(),
                title: Some("Stale Read-Only Title".to_owned()),
                title_is_original: false,
                thumbnail_timestamp: None,
                thumbnail_is_original: true,
                thumbnail_is_crowdsourced: false,
                thumbnail_url: None,
            },
        );
        svc.dearrow_cache.insert_found_now_for_test(&prefix, entries);
        svc.dearrow_cache.advance_clock_for_test(POSITIVE_BUCKET_TTL + Duration::from_mins(1));

        let short_deadline = Instant::now() + Duration::from_millis(40);
        let outcome = svc.dearrow().resolve_prefix(&prefix, short_deadline).await;
        match outcome {
            PrefixFetchOutcome::Found(map) => {
                assert_eq!(map[vid].title.as_deref(), Some("Stale Read-Only Title"));
            }
            _ => panic!("expected stale read-only Found on batch-deadline cutoff"),
        }
        assert!(svc.dearrow_cache.buckets.get(&prefix).unwrap().retry_after.is_none());
        assert!(!svc.dearrow_cache.is_in_host_cooldown(svc.dearrow_cache.now()));
    }
}
