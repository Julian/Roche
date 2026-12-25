use std::{
    fmt,
    sync::{Arc, Mutex, PoisonError},
    time::{Duration, Instant},
};

use moka::Expiry;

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

/// `moka::Expiry` adapter that enforces each value's remaining hard TTL on both create and update.
pub struct HardTtlExpiry<V> {
    remaining_ttl: fn(&V, Instant) -> Duration,
}

impl<V> HardTtlExpiry<V> {
    #[must_use]
    pub const fn new(remaining_ttl: fn(&V, Instant) -> Duration) -> Self {
        Self { remaining_ttl }
    }
}

impl<V> Clone for HardTtlExpiry<V> {
    fn clone(&self) -> Self {
        *self
    }
}

impl<V> Copy for HardTtlExpiry<V> {}

impl<V> fmt::Debug for HardTtlExpiry<V> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("HardTtlExpiry").finish_non_exhaustive()
    }
}

impl<K, V> Expiry<K, V> for HardTtlExpiry<V> {
    fn expire_after_create(&self, _key: &K, value: &V, created_at: Instant) -> Option<Duration> {
        Some((self.remaining_ttl)(value, created_at))
    }

    fn expire_after_update(
        &self,
        _key: &K,
        value: &V,
        updated_at: Instant,
        _duration_until_expiry: Option<Duration>,
    ) -> Option<Duration> {
        Some((self.remaining_ttl)(value, updated_at))
    }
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
    fn hard_ttl_expiry_uses_remaining_ttl_on_create_and_update() {
        struct Entry {
            fetched_at: Instant,
            ttl: Duration,
        }
        impl Entry {
            fn remaining(&self, now: Instant) -> Duration {
                self.ttl.saturating_sub(now.saturating_duration_since(self.fetched_at))
            }
        }

        let expiry = HardTtlExpiry::new(Entry::remaining);
        let t0 = Instant::now();
        let entry = Entry { fetched_at: t0, ttl: Duration::from_secs(100) };

        assert_eq!(
            expiry.expire_after_create(&"k", &entry, t0 + Duration::from_secs(10)),
            Some(Duration::from_secs(90))
        );
        assert_eq!(
            expiry.expire_after_update(
                &"k",
                &entry,
                t0 + Duration::from_secs(40),
                Some(Duration::from_secs(60)),
            ),
            Some(Duration::from_secs(60))
        );
        assert_eq!(
            expiry.expire_after_update(&"k", &entry, t0 + Duration::from_secs(150), None),
            Some(Duration::ZERO)
        );
    }
}
