use std::{num::NonZeroU32, time::Duration};

use governor::{
    DefaultDirectRateLimiter, Quota, RateLimiter,
    clock::{Clock as _, DefaultClock},
};

/// Builds a direct GCRA rate limiter that enforces at least `min_interval` between requests
/// (burst of 1), returning `None` when `min_interval` is zero (unpaced).
#[must_use]
pub fn interval_limiter(min_interval: Duration) -> Option<DefaultDirectRateLimiter> {
    Quota::with_period(min_interval).map(RateLimiter::direct)
}

/// Builds a per-minute quota allowing `max_per_minute` bursts and replenishing at `max_per_minute`
/// per minute.
#[must_use]
pub fn per_minute_quota(max_per_minute: u32) -> Quota {
    let nz = NonZeroU32::new(max_per_minute.max(1)).expect("max(1) is always non-zero");
    Quota::per_minute(nz)
}

/// Checks `limiter` and returns `Err(retry_after_secs)` (rounded up, clamped to `1..=max_secs`)
/// when throttled.
pub fn check_retry_after_secs(
    limiter: &DefaultDirectRateLimiter,
    max_secs: u64,
) -> Result<(), u64> {
    match limiter.check() {
        Ok(()) => Ok(()),
        Err(not_until) => {
            let wait = not_until.wait_time_from(DefaultClock::default().now());
            let ceil_secs = if wait.subsec_nanos() > 0 {
                wait.as_secs().saturating_add(1)
            } else {
                wait.as_secs()
            };
            Err(ceil_secs.clamp(1, max_secs.max(1)))
        }
    }
}

/// Performs one non-blocking admission check against `limiter`.
///
/// Returns `true` when a request is admitted immediately. Otherwise sleeps until the limiter's
/// next ready instant (yielding to the runtime if the computed wait is zero) and returns `false`
/// so callers can re-check external state such as shared host backoffs before retrying.
pub async fn try_acquire_or_wait_once(limiter: &DefaultDirectRateLimiter) -> bool {
    match limiter.check() {
        Ok(()) => true,
        Err(not_until) => {
            let wait = not_until.wait_time_from(DefaultClock::default().now());
            if wait.is_zero() {
                tokio::task::yield_now().await;
            } else {
                tokio::time::sleep(wait).await;
            }
            false
        }
    }
}

/// Waits asynchronously on Tokio's timer until `limiter` admits one request.
pub async fn wait_for_limiter(limiter: &DefaultDirectRateLimiter) {
    while !try_acquire_or_wait_once(limiter).await {}
}
