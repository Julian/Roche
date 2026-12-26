use std::{
    borrow::Borrow,
    fmt,
    future::Future,
    hash::Hash,
    sync::{Arc, Mutex, PoisonError},
    time::{Duration, Instant},
};

use moka::{Expiry, sync::Cache};

/// Cooldown durations and consecutive-failure threshold for [`HostCooldownCircuit`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CooldownPolicy {
    pub rate_limit: Duration,
    pub transient_failure: Duration,
    pub failure_threshold: u32,
}

#[derive(Debug, Default)]
struct HostCooldownState {
    cooldown_until: Option<Instant>,
    consecutive_failures: u32,
}

/// Thread-safe circuit-breaker cooldown tracker for an upstream host.
///
/// Trips immediately on rate-limit / bot-challenge responses ([`CooldownPolicy::rate_limit`]), or
/// after [`CooldownPolicy::failure_threshold`] consecutive transient failures
/// ([`CooldownPolicy::transient_failure`]). Clones share the same underlying state and recover
/// cleanly from mutex poisoning.
#[derive(Debug, Clone)]
pub struct HostCooldownCircuit {
    state: Arc<Mutex<HostCooldownState>>,
    policy: &'static CooldownPolicy,
}

impl HostCooldownCircuit {
    #[must_use]
    pub fn new(policy: &'static CooldownPolicy) -> Self {
        Self { state: Arc::new(Mutex::new(HostCooldownState::default())), policy }
    }

    #[must_use]
    pub fn is_in_cooldown(&self, now: Instant) -> bool {
        let guard = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        guard.cooldown_until.is_some_and(|until| now < until)
    }

    /// Resets the failure counter and cooldown once a request started at or after the active
    /// cooldown deadline succeeds.
    ///
    /// Ignoring successes whose `fetch_started_at` predates `cooldown_until` prevents an already
    /// in-flight request from clearing a newer cooldown tripped by a concurrent peer.
    pub fn record_success(&self, fetch_started_at: Instant) {
        let mut guard = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        if guard.cooldown_until.is_some_and(|until| fetch_started_at < until) {
            return;
        }
        guard.consecutive_failures = 0;
        guard.cooldown_until = None;
    }

    /// Records a rate-limit or bot-challenge response, incrementing consecutive failures and
    /// extending the active cooldown to at least `now + policy.rate_limit`.
    pub fn record_rate_limited(&self, now: Instant) {
        let mut guard = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        let until = now + self.policy.rate_limit;
        guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
    }

    /// Records a transient upstream failure, tripping `policy.transient_failure` once consecutive
    /// failures reach `policy.failure_threshold`.
    pub fn record_transient_failure(&self, now: Instant) {
        let mut guard = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        guard.consecutive_failures = guard.consecutive_failures.saturating_add(1);
        if guard.consecutive_failures >= self.policy.failure_threshold {
            let until = now + self.policy.transient_failure;
            guard.cooldown_until = Some(guard.cooldown_until.map_or(until, |cur| cur.max(until)));
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn consecutive_failures(&self) -> u32 {
        self.state.lock().unwrap_or_else(PoisonError::into_inner).consecutive_failures
    }
}

/// Fresh, stale-while-error, authoritative-empty, and transient-error TTL policy for
/// [`StaleWhileErrorCache`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StaleTtlPolicy {
    /// Duration a positive entry is served directly as fresh.
    pub positive_fresh: Duration,
    /// Hard eviction / stale-while-error window for a positive entry (measured from initial fetch).
    pub positive_stale: Duration,
    /// TTL for authoritative empty / not-found responses (never served stale).
    pub authoritative_empty: Duration,
    /// TTL for transient-error negative entries and stale-refresh retry backoff (`retry_after`).
    pub transient_error: Duration,
}

impl<K, T> Expiry<K, StaleWhileErrorEntry<T>> for StaleTtlPolicy {
    fn expire_after_create(
        &self,
        _key: &K,
        value: &StaleWhileErrorEntry<T>,
        created_at: Instant,
    ) -> Option<Duration> {
        Some(value.remaining_hard_ttl(created_at, self))
    }

    fn expire_after_update(
        &self,
        _key: &K,
        value: &StaleWhileErrorEntry<T>,
        updated_at: Instant,
        _duration_until_expiry: Option<Duration>,
    ) -> Option<Duration> {
        Some(value.remaining_hard_ttl(updated_at, self))
    }
}

/// Outcome of resolving a key through a [`StaleWhileErrorCache`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StaleCacheOutcome<T> {
    /// Positive hit (fresh, in stale backoff, freshly fetched, or stale-while-error fallback).
    Found(T),
    /// Authoritative empty / not-found response.
    Empty,
    /// Transient failure, cooldown, offline miss, or deadline expiry with no usable stale entry.
    Failed,
}

/// Result of looking up a key in a [`StaleWhileErrorCache`].
#[derive(Debug)]
pub enum StaleLookup<T> {
    /// Entry is fresh or currently within its stale-refresh backoff window.
    Hit(StaleCacheOutcome<T>),
    /// Cache miss or expired entry; carries any prior entry for stale-while-error fallback.
    Miss(Option<StaleWhileErrorEntry<T>>),
}

#[derive(Debug, Clone)]
enum StaleEntryKind<T> {
    Positive(T),
    AuthoritativeEmpty,
    TransientError,
}

/// Opaque cache entry owned by [`StaleWhileErrorCache`] supporting fresh positive hits,
/// stale-while-error serving with retry backoff, authoritative empty negative caching, and short
/// transient-error negative caching.
#[derive(Debug, Clone)]
pub struct StaleWhileErrorEntry<T> {
    kind: StaleEntryKind<T>,
    fetched_at: Instant,
    retry_after: Option<Instant>,
}

impl<T> StaleWhileErrorEntry<T> {
    const fn positive(value: T, now: Instant) -> Self {
        Self { kind: StaleEntryKind::Positive(value), fetched_at: now, retry_after: None }
    }

    const fn authoritative_empty(now: Instant) -> Self {
        Self { kind: StaleEntryKind::AuthoritativeEmpty, fetched_at: now, retry_after: None }
    }

    const fn transient_error(now: Instant) -> Self {
        Self { kind: StaleEntryKind::TransientError, fetched_at: now, retry_after: None }
    }

    fn from_option(value: Option<T>, now: Instant) -> Self {
        value.map_or_else(|| Self::authoritative_empty(now), |val| Self::positive(val, now))
    }

    const fn positive_ref(&self) -> Option<&T> {
        match &self.kind {
            StaleEntryKind::Positive(val) => Some(val),
            StaleEntryKind::AuthoritativeEmpty | StaleEntryKind::TransientError => None,
        }
    }

    const fn hard_ttl(&self, policy: &StaleTtlPolicy) -> Duration {
        match self.kind {
            StaleEntryKind::Positive(_) => policy.positive_stale,
            StaleEntryKind::AuthoritativeEmpty => policy.authoritative_empty,
            StaleEntryKind::TransientError => policy.transient_error,
        }
    }

    fn remaining_hard_ttl(&self, now: Instant, policy: &StaleTtlPolicy) -> Duration {
        self.hard_ttl(policy).saturating_sub(now.saturating_duration_since(self.fetched_at))
    }

    fn is_within_stale_window(&self, now: Instant, policy: &StaleTtlPolicy) -> bool {
        matches!(self.kind, StaleEntryKind::Positive(_))
            && now.saturating_duration_since(self.fetched_at) < policy.positive_stale
    }

    fn is_fresh(&self, now: Instant, policy: &StaleTtlPolicy) -> bool {
        let elapsed = now.saturating_duration_since(self.fetched_at);
        match self.kind {
            StaleEntryKind::Positive(_) => elapsed < policy.positive_fresh,
            StaleEntryKind::AuthoritativeEmpty => elapsed < policy.authoritative_empty,
            StaleEntryKind::TransientError => elapsed < policy.transient_error,
        }
    }

    fn is_in_stale_backoff(&self, now: Instant, policy: &StaleTtlPolicy) -> bool {
        self.is_within_stale_window(now, policy)
            && self.retry_after.is_some_and(|until| now < until)
    }

    fn into_stale_value(self, now: Instant, policy: &StaleTtlPolicy) -> Option<T> {
        if !self.is_within_stale_window(now, policy) {
            return None;
        }
        match self.kind {
            StaleEntryKind::Positive(val) => Some(val),
            StaleEntryKind::AuthoritativeEmpty | StaleEntryKind::TransientError => None,
        }
    }

    #[cfg(test)]
    #[must_use]
    pub const fn retry_after(&self) -> Option<Instant> {
        self.retry_after
    }
}

/// Memory-bounded `moka` cache paired with a [`StaleTtlPolicy`] for stale-while-error serving,
/// retry backoff, and authoritative/transient negative caching.
pub struct StaleWhileErrorCache<K, T> {
    inner: Cache<K, StaleWhileErrorEntry<T>>,
    policy: StaleTtlPolicy,
}

impl<K, T> Clone for StaleWhileErrorCache<K, T> {
    fn clone(&self) -> Self {
        Self { inner: self.inner.clone(), policy: self.policy }
    }
}

impl<K, T> fmt::Debug for StaleWhileErrorCache<K, T> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("StaleWhileErrorCache").field("policy", &self.policy).finish_non_exhaustive()
    }
}

impl<K, T> StaleWhileErrorCache<K, T>
where
    K: Hash + Eq + Send + Sync + 'static,
    T: Clone + Send + Sync + 'static,
{
    #[must_use]
    pub fn with_weigher(
        max_capacity: u64,
        policy: StaleTtlPolicy,
        weigh: impl Fn(&K, Option<&T>) -> u32 + Send + Sync + 'static,
    ) -> Self {
        let inner = Cache::builder()
            .max_capacity(max_capacity)
            .weigher(move |key: &K, value: &StaleWhileErrorEntry<T>| {
                weigh(key, value.positive_ref())
            })
            .expire_after(policy)
            .build();
        Self { inner, policy }
    }

    /// Looks up `key` at `now`, returning [`StaleLookup::Hit`] when fresh or within stale retry
    /// backoff, or [`StaleLookup::Miss`] carrying any prior entry for stale-while-error fallback.
    #[must_use]
    pub fn lookup<Q>(&self, key: &Q, now: Instant) -> StaleLookup<T>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        let Some(entry) = self.inner.get(key) else {
            return StaleLookup::Miss(None);
        };
        if entry.is_fresh(now, &self.policy) || entry.is_in_stale_backoff(now, &self.policy) {
            let outcome = match entry.kind {
                StaleEntryKind::Positive(val) => StaleCacheOutcome::Found(val),
                StaleEntryKind::AuthoritativeEmpty => StaleCacheOutcome::Empty,
                StaleEntryKind::TransientError => StaleCacheOutcome::Failed,
            };
            StaleLookup::Hit(outcome)
        } else {
            StaleLookup::Miss(Some(entry))
        }
    }

    /// Read-only peek returning a cached positive value when present within `policy.positive_stale`.
    #[must_use]
    pub fn peek_stale<Q>(&self, key: &Q, now: Instant) -> Option<T>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.inner.get(key)?.into_stale_value(now, &self.policy)
    }

    /// Serves a stale positive entry read-only when still within `policy.positive_stale`,
    /// otherwise returns [`StaleCacheOutcome::Failed`] without mutating cache state.
    #[must_use]
    pub fn serve_stale_read_only(
        &self,
        existing: Option<StaleWhileErrorEntry<T>>,
        now: Instant,
    ) -> StaleCacheOutcome<T> {
        existing
            .and_then(|entry| entry.into_stale_value(now, &self.policy))
            .map_or(StaleCacheOutcome::Failed, StaleCacheOutcome::Found)
    }

    /// Looks up the latest cached entry for `key` and serves it read-only if still within
    /// `policy.positive_stale`, otherwise returns [`StaleCacheOutcome::Failed`].
    #[must_use]
    pub fn serve_stale_for_key<Q>(&self, key: &Q, now: Instant) -> StaleCacheOutcome<T>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.serve_stale_read_only(self.inner.get(key), now)
    }

    pub fn insert_positive(&self, key: K, value: T, now: Instant) {
        self.inner.insert(key, StaleWhileErrorEntry::positive(value, now));
    }

    pub fn insert_empty(&self, key: K, now: Instant) {
        self.inner.insert(key, StaleWhileErrorEntry::authoritative_empty(now));
    }

    pub fn insert_option(&self, key: K, value: Option<T>, now: Instant) {
        self.inner.insert(key, StaleWhileErrorEntry::from_option(value, now));
    }

    /// Handles a transient refresh failure: if `existing` holds a positive value within
    /// `policy.positive_stale`, stamps `retry_after = Some(now + policy.transient_error)` in place
    /// (preserving `fetched_at` so hard expiry is never extended) and serves the stale value;
    /// otherwise records a short-lived transient-error entry and returns [`StaleCacheOutcome::Failed`].
    pub fn fallback_or_record_failure(
        &self,
        key: K,
        existing: Option<StaleWhileErrorEntry<T>>,
        now: Instant,
    ) -> StaleCacheOutcome<T> {
        if let Some(mut stale) = existing
            && stale.is_within_stale_window(now, &self.policy)
            && let StaleEntryKind::Positive(ref val) = stale.kind
        {
            let served = val.clone();
            stale.retry_after = Some(now + self.policy.transient_error);
            self.inner.insert(key, stale);
            return StaleCacheOutcome::Found(served);
        }
        self.inner.insert(key, StaleWhileErrorEntry::transient_error(now));
        StaleCacheOutcome::Failed
    }

    #[cfg(test)]
    #[must_use]
    pub fn get_entry<Q>(&self, key: &Q) -> Option<StaleWhileErrorEntry<T>>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.inner.get(key)
    }
}

/// Awaits `fut` up to `deadline`, returning `None` immediately when `deadline` has already passed
/// or if `fut` does not complete before `deadline`.
pub async fn await_within_deadline<F: Future>(deadline: Instant, fut: F) -> Option<F::Output> {
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return None;
    }
    tokio::time::timeout(remaining, fut).await.ok()
}

/// Per-request fetch timeout bounded by an enclosing batch deadline.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FetchBudget {
    pub timeout: Duration,
    pub truncated_by_deadline: bool,
}

/// Computes the per-request fetch timeout bounded by a batch `deadline`, returning `None` if
/// `deadline` has already elapsed.
#[must_use]
pub fn remaining_fetch_budget(
    deadline: Instant,
    max_fetch_timeout: Duration,
) -> Option<FetchBudget> {
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return None;
    }
    Some(FetchBudget {
        timeout: remaining.min(max_fetch_timeout),
        truncated_by_deadline: remaining < max_fetch_timeout,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_cooldown_circuit_handles_transient_threshold_rate_limit_and_pre_cooldown_success() {
        const POLICY: CooldownPolicy = CooldownPolicy {
            rate_limit: Duration::from_secs(90),
            transient_failure: Duration::from_secs(30),
            failure_threshold: 3,
        };
        let circuit = HostCooldownCircuit::new(&POLICY);
        let shared = circuit.clone();
        let t0 = Instant::now();

        assert!(!circuit.is_in_cooldown(t0));

        // 2 transient failures do not yet trip cooldown.
        circuit.record_transient_failure(t0);
        circuit.record_transient_failure(t0);
        assert_eq!(shared.consecutive_failures(), 2);
        assert!(!shared.is_in_cooldown(t0));

        // 3rd transient failure trips 30s cooldown.
        circuit.record_transient_failure(t0);
        assert_eq!(shared.consecutive_failures(), 3);
        assert!(shared.is_in_cooldown(t0 + Duration::from_secs(29)));
        assert!(!shared.is_in_cooldown(t0 + Duration::from_secs(30)));

        // A request started before the cooldown deadline cannot clear it.
        shared.record_success(t0 + Duration::from_secs(10));
        assert!(circuit.is_in_cooldown(t0 + Duration::from_secs(15)));
        assert_eq!(circuit.consecutive_failures(), 3);

        // A request started at or after the cooldown deadline resets state.
        shared.record_success(t0 + Duration::from_secs(30));
        assert!(!circuit.is_in_cooldown(t0 + Duration::from_secs(30)));
        assert_eq!(circuit.consecutive_failures(), 0);

        // Rate limit immediately trips the longer cooldown and never shortens an existing one.
        let t1 = t0 + Duration::from_secs(40);
        circuit.record_rate_limited(t1);
        assert!(circuit.is_in_cooldown(t1 + Duration::from_secs(89)));
        assert!(!circuit.is_in_cooldown(t1 + Duration::from_secs(90)));
        circuit.record_transient_failure(t1 + Duration::from_secs(1));
        circuit.record_transient_failure(t1 + Duration::from_secs(2));
        assert!(circuit.is_in_cooldown(t1 + Duration::from_secs(89)));
    }

    #[test]
    fn host_cooldown_circuit_recovers_after_mutex_poison() {
        const POLICY: CooldownPolicy = CooldownPolicy {
            rate_limit: Duration::from_secs(60),
            transient_failure: Duration::from_secs(15),
            failure_threshold: 2,
        };
        let circuit = HostCooldownCircuit::new(&POLICY);
        let poisoned = circuit.clone();
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
            let _guard = poisoned.state.lock();
            panic!("simulated mutex poison");
        }));
        assert!(circuit.state.is_poisoned());

        let now = Instant::now();
        assert!(!circuit.is_in_cooldown(now));
        circuit.record_rate_limited(now);
        assert!(circuit.is_in_cooldown(now + Duration::from_secs(10)));
        assert_eq!(circuit.consecutive_failures(), 1);
    }

    #[test]
    fn stale_ttl_policy_expiry_uses_remaining_hard_ttl_on_create_and_update() {
        const POLICY: StaleTtlPolicy = StaleTtlPolicy {
            positive_fresh: Duration::from_hours(1),
            positive_stale: Duration::from_hours(24),
            authoritative_empty: Duration::from_mins(15),
            transient_error: Duration::from_mins(2),
        };
        let t0 = Instant::now();
        let pos = StaleWhileErrorEntry::positive("ok".to_owned(), t0);
        let empty = StaleWhileErrorEntry::<String>::authoritative_empty(t0);
        let err = StaleWhileErrorEntry::<String>::transient_error(t0);

        assert_eq!(
            POLICY.expire_after_create(&"k", &pos, t0 + Duration::from_hours(4)),
            Some(Duration::from_hours(20)),
        );
        assert_eq!(
            POLICY.expire_after_update(
                &"k",
                &pos,
                t0 + Duration::from_hours(23),
                Some(Duration::from_hours(1)),
            ),
            Some(Duration::from_hours(1)),
        );
        assert_eq!(
            POLICY.expire_after_update(&"k", &pos, t0 + Duration::from_hours(25), None),
            Some(Duration::ZERO),
        );
        assert_eq!(
            POLICY.expire_after_create(&"k", &empty, t0 + Duration::from_mins(5)),
            Some(Duration::from_mins(10)),
        );
        assert_eq!(
            POLICY.expire_after_create(&"k", &err, t0 + Duration::from_secs(30)),
            Some(Duration::from_secs(90)),
        );
    }

    #[test]
    fn stale_while_error_cache_tracks_freshness_backoff_peek_and_hard_expiry() {
        const POLICY: StaleTtlPolicy = StaleTtlPolicy {
            positive_fresh: Duration::from_hours(1),
            positive_stale: Duration::from_hours(24),
            authoritative_empty: Duration::from_mins(15),
            transient_error: Duration::from_mins(2),
        };
        let cache = StaleWhileErrorCache::<String, String>::with_weigher(1024, POLICY, |_, _| 1);
        let t0 = Instant::now();

        cache.insert_positive("k".to_owned(), "ok".to_owned(), t0);
        assert!(matches!(
            cache.lookup("k", t0 + Duration::from_mins(59)),
            StaleLookup::Hit(StaleCacheOutcome::Found(ref v)) if v == "ok"
        ));
        assert_eq!(cache.peek_stale("k", t0 + Duration::from_hours(23)).as_deref(), Some("ok"));
        assert_eq!(
            cache.serve_stale_for_key("k", t0 + Duration::from_hours(23)),
            StaleCacheOutcome::Found("ok".to_owned()),
        );
        assert!(cache.get_entry("k").expect("entry").retry_after().is_none());

        // Past fresh TTL: miss returns prior entry; refresh failure stamps backoff and preserves
        // original fetched_at so hard expiry is never extended.
        let t23 = t0 + Duration::from_hours(23);
        let StaleLookup::Miss(existing) = cache.lookup("k", t23) else {
            panic!("expected stale miss at 23h");
        };
        assert_eq!(
            cache.fallback_or_record_failure("k".to_owned(), existing, t23),
            StaleCacheOutcome::Found("ok".to_owned()),
        );
        let backed_off = cache.get_entry("k").expect("backed off entry");
        assert_eq!(
            POLICY.expire_after_update(&"k", &backed_off, t23, None),
            Some(Duration::from_hours(1))
        );
        assert!(matches!(
            cache.lookup("k", t23 + Duration::from_secs(60)),
            StaleLookup::Hit(StaleCacheOutcome::Found(ref v)) if v == "ok"
        ));
        assert!(matches!(cache.lookup("k", t23 + Duration::from_mins(2)), StaleLookup::Miss(_)));

        // Past the 24h hard stale window, peek, backoff, and read-only fallback expire.
        let t25 = t0 + Duration::from_hours(25);
        assert_eq!(POLICY.expire_after_update(&"k", &backed_off, t25, None), Some(Duration::ZERO));
        assert_eq!(cache.peek_stale("k", t25), None);
        assert_eq!(cache.serve_stale_for_key("k", t25), StaleCacheOutcome::Failed);
        assert!(matches!(cache.lookup("k", t25), StaleLookup::Miss(_)));

        // Authoritative empty is fresh until authoritative_empty TTL and never served stale.
        cache.insert_empty("empty".to_owned(), t0);
        assert_eq!(cache.peek_stale("empty", t0 + Duration::from_mins(1)), None);
        assert!(matches!(
            cache.lookup("empty", t0 + Duration::from_mins(14)),
            StaleLookup::Hit(StaleCacheOutcome::Empty)
        ));
        let StaleLookup::Miss(expired_empty) = cache.lookup("empty", t0 + Duration::from_mins(15))
        else {
            panic!("expected expired empty miss");
        };
        assert_eq!(
            cache.serve_stale_read_only(expired_empty.clone(), t0 + Duration::from_mins(15)),
            StaleCacheOutcome::Failed,
        );
        assert_eq!(
            cache.fallback_or_record_failure(
                "empty".to_owned(),
                expired_empty,
                t0 + Duration::from_mins(15),
            ),
            StaleCacheOutcome::Failed,
        );
        assert!(matches!(
            cache.lookup("empty", t0 + Duration::from_mins(16)),
            StaleLookup::Hit(StaleCacheOutcome::Failed)
        ));
        assert!(matches!(
            cache.lookup("empty", t0 + Duration::from_mins(17)),
            StaleLookup::Miss(_)
        ));
    }

    #[tokio::test]
    async fn await_within_deadline_and_remaining_fetch_budget_respect_expiry() {
        let past = Instant::now().checked_sub(Duration::from_secs(1)).unwrap_or_else(Instant::now);
        assert_eq!(await_within_deadline(past, async { 42 }).await, None);
        assert_eq!(remaining_fetch_budget(past, Duration::from_secs(5)), None);

        let soon = Instant::now() + Duration::from_secs(2);
        assert_eq!(await_within_deadline(soon, async { 42 }).await, Some(42));
        let budget = remaining_fetch_budget(soon, Duration::from_secs(5)).expect("budget");
        assert!(budget.truncated_by_deadline);
        assert!(budget.timeout <= Duration::from_secs(2));

        let far = Instant::now() + Duration::from_secs(30);
        let full = remaining_fetch_budget(far, Duration::from_secs(5)).expect("budget");
        assert!(!full.truncated_by_deadline);
        assert_eq!(full.timeout, Duration::from_secs(5));
    }
}
