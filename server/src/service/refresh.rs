use std::{future::Future, sync::Arc};

use super::{ActiveRefreshGuard, AppError, RocheService};
use crate::{
    config::FeedsConfig,
    ingest::PollError,
    util::url_guard::{SsrfBlockedError, sanitize_upstream_error},
};

/// Validates a user-configured source poll interval against `config.min_poll_interval..=max_poll_interval`.
pub(super) fn validate_poll_interval(config: &FeedsConfig, interval: i64) -> Result<(), AppError> {
    let min = config.min_poll_interval;
    let max = config.max_poll_interval;
    if !(min..=max).contains(&interval) {
        return Err(AppError::bad_request(format!(
            "poll_interval must be between {min} and {max} minutes"
        )));
    }
    Ok(())
}

/// Maps source URL parsing/validation errors into `AppError::SsrfBlocked` vs `AppError::BadRequest`.
pub(super) fn map_source_url_error(
    err: &anyhow::Error,
    ssrf_prefix: &str,
    bad_request_prefix: &str,
) -> AppError {
    if err.downcast_ref::<SsrfBlockedError>().is_some() {
        AppError::ssrf_blocked(format!("{ssrf_prefix}: {err}"))
    } else {
        AppError::bad_request(format!("{bad_request_prefix}: {err}"))
    }
}

/// Maps an ingestion [`PollError`] into a safe client-facing [`AppError`].
pub(super) fn map_poll_error(err: PollError, source_label: &str) -> AppError {
    match err {
        PollError::Upstream(upstream) => {
            let safe_msg = sanitize_upstream_error(&upstream);
            AppError::bad_gateway(format!("Failed to refresh {source_label}: {safe_msg}"))
        }
        PollError::Database(db_err) => AppError::from(db_err),
    }
}

/// Shared coordinator for feed and board refreshes, enforcing consistent per-source locking,
/// `ActiveRefreshGuard` lifetime tracking, `poll_semaphore` concurrency capping, and dropping the
/// source lock before any post-poll follow-up (such as concurrent media ingestion).
pub(super) struct SourceRefreshRunner<'a> {
    service: &'a RocheService,
}

impl<'a> SourceRefreshRunner<'a> {
    #[must_use]
    pub const fn new(service: &'a RocheService) -> Self {
        Self { service }
    }

    /// Runs a foreground refresh under `ActiveRefreshGuard` and `feed_poll_locks.acquire`,
    /// releasing the per-source lock before executing `post_poll`.
    pub async fn run_foreground<T, Poll, PollFut, Post, PostFut>(
        &self,
        lock_key: &str,
        poll: Poll,
        post_poll: Post,
    ) -> Result<(), AppError>
    where
        Poll: FnOnce() -> PollFut,
        PollFut: Future<Output = Result<T, AppError>>,
        Post: FnOnce(T) -> PostFut,
        PostFut: Future<Output = ()>,
    {
        let _refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);
        let poll_guard = self.service.feed_poll_locks.acquire(lock_key).await;
        let outcome = poll().await;
        drop(poll_guard);
        let val = outcome?;
        post_poll(val).await;
        Ok(())
    }

    /// Spawns a tracked, deduplicated background refresh for a single source.
    ///
    /// Acquires `feed_poll_locks.try_acquire` and `ActiveRefreshGuard` synchronously before
    /// returning so duplicate refreshes collapse and `is_refreshing()` is immediately `true`.
    pub fn spawn_background_single<S, T, Poll, PollFut, Post, PostFut>(
        &self,
        lock_key: &str,
        source: S,
        poll: Poll,
        post_poll: Post,
    ) where
        S: Send + 'static,
        T: Send + 'static,
        Poll: FnOnce(RocheService, S) -> PollFut + Send + 'static,
        PollFut: Future<Output = Option<T>> + Send,
        Post: FnOnce(RocheService, T) -> PostFut + Send + 'static,
        PostFut: Future<Output = ()> + Send,
    {
        let Some(poll_guard) = self.service.feed_poll_locks.try_acquire(lock_key) else {
            return;
        };
        let refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);
        let poll_sem = Arc::clone(&self.service.poll_semaphore);
        let post_poll_sem = Arc::clone(&self.service.post_poll_semaphore);
        let service_bg = self.service.clone();
        self.service.spawn_background(async move {
            let _refresh_guard = refresh_guard;
            let outcome = {
                let Ok(_permit) = poll_sem.acquire_owned().await else {
                    drop(poll_guard);
                    return;
                };
                poll(service_bg.clone(), source).await
            };
            drop(poll_guard);
            if let Some(val) = outcome {
                let Ok(_post_permit) = post_poll_sem.acquire_owned().await else {
                    return;
                };
                post_poll(service_bg, val).await;
            }
        });
    }

    /// Spawns a tracked background fan-out over `sources`, acquiring a bootstrap
    /// `ActiveRefreshGuard` synchronously before returning so `is_refreshing()` is immediately
    /// `true` whenever `sources` is non-empty.
    pub fn spawn_background_batch<S, T, KeyFn, Poll, PollFut, Post, PostFut>(
        &self,
        sources: Vec<S>,
        lock_key_for: KeyFn,
        poll: Poll,
        post_poll: Post,
    ) -> usize
    where
        S: Send + 'static,
        T: Send + 'static,
        KeyFn: Fn(&S) -> String + Send + 'static,
        Poll: Fn(RocheService, S) -> PollFut + Clone + Send + 'static,
        PollFut: Future<Output = Option<T>> + Send,
        Post: Fn(RocheService, T) -> PostFut + Clone + Send + 'static,
        PostFut: Future<Output = ()> + Send,
    {
        let count = sources.len();
        if !sources.is_empty() {
            let bootstrap_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);
            let service_bg = self.service.clone();
            self.service.spawn_background(async move {
                SourceRefreshRunner::new(&service_bg)
                    .run_concurrent_batch(
                        sources,
                        Some(bootstrap_guard),
                        lock_key_for,
                        poll,
                        post_poll,
                    )
                    .await;
            });
        }
        count
    }

    /// Runs a concurrent bounded fan-out over `sources` using a `JoinSet`, skipping sources
    /// already locked by another refresh and releasing each source lock + semaphore permit before
    /// `post_poll`.
    pub async fn run_concurrent_batch<S, T, KeyFn, Poll, PollFut, Post, PostFut>(
        &self,
        sources: Vec<S>,
        bootstrap_guard: Option<ActiveRefreshGuard>,
        lock_key_for: KeyFn,
        poll: Poll,
        post_poll: Post,
    ) where
        S: Send + 'static,
        T: Send + 'static,
        KeyFn: Fn(&S) -> String,
        Poll: Fn(RocheService, S) -> PollFut + Clone + Send + 'static,
        PollFut: Future<Output = Option<T>> + Send,
        Post: Fn(RocheService, T) -> PostFut + Clone + Send + 'static,
        PostFut: Future<Output = ()> + Send,
    {
        if sources.is_empty() {
            drop(bootstrap_guard);
            return;
        }
        let poll_sem = Arc::clone(&self.service.poll_semaphore);
        let post_poll_sem = Arc::clone(&self.service.post_poll_semaphore);
        let max_inflight = crate::ingest::MAX_CONCURRENT_POLLS.saturating_mul(2).max(1);
        let mut join_set = tokio::task::JoinSet::new();

        for source in sources {
            while join_set.len() >= max_inflight {
                let _ = join_set.join_next().await;
            }
            let lock_key = lock_key_for(&source);
            let Some(poll_guard) = self.service.feed_poll_locks.try_acquire(&lock_key) else {
                continue;
            };
            let service_clone = self.service.clone();
            let p_sem = Arc::clone(&poll_sem);
            let post_sem = Arc::clone(&post_poll_sem);
            let refresh_guard = ActiveRefreshGuard::acquire(&self.service.active_refreshes);
            let poll_fn = poll.clone();
            let post_fn = post_poll.clone();
            join_set.spawn(async move {
                let _task_guard = refresh_guard;
                let outcome = {
                    let Ok(_permit) = p_sem.acquire_owned().await else {
                        drop(poll_guard);
                        return;
                    };
                    poll_fn(service_clone.clone(), source).await
                };
                drop(poll_guard);
                if let Some(val) = outcome {
                    let Ok(_post_permit) = post_sem.acquire_owned().await else {
                        return;
                    };
                    post_fn(service_clone, val).await;
                }
            });
        }
        drop(bootstrap_guard);
        while join_set.join_next().await.is_some() {}
    }
}
