use std::time::Instant;
#[cfg(test)]
use std::{
    sync::{Arc, Mutex, PoisonError},
    time::Duration,
};

use roche_core::UtcDateTime;

/// Returns the current UTC timestamp truncated to milliseconds (`YYYY-MM-DDTHH:MM:SS.sss+00:00`).
#[must_use]
pub fn now_utc() -> UtcDateTime {
    UtcDateTime::now().trunc_millis()
}

/// Monotonic [`Instant`] clock supporting deterministic forward time-shifting in unit tests.
///
/// Zero-sized in non-test builds (direct [`Instant::now`] with no heap allocation or atomic read);
/// in test builds, clones share the same underlying duration offset so cloned cache handles
/// observe consistent time with full sub-second precision.
#[derive(Debug, Clone, Default)]
pub struct MonotonicTestClock {
    #[cfg(test)]
    offset: Arc<Mutex<Duration>>,
}

impl MonotonicTestClock {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    #[cfg(not(test))]
    #[must_use]
    #[expect(clippy::unused_self)]
    pub fn now(&self) -> Instant {
        Instant::now()
    }

    #[cfg(test)]
    #[must_use]
    pub fn now(&self) -> Instant {
        let offset = *self.offset.lock().unwrap_or_else(PoisonError::into_inner);
        if offset.is_zero() { Instant::now() } else { Instant::now() + offset }
    }

    #[cfg(test)]
    pub fn advance(&self, delta: Duration) {
        let mut guard = self.offset.lock().unwrap_or_else(PoisonError::into_inner);
        *guard = guard.saturating_add(delta);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn monotonic_test_clock_advances_shared_clones_and_preserves_subsecond_precision() {
        let clock = MonotonicTestClock::new();
        let cloned = clock.clone();

        let t0 = clock.now();
        clock.advance(Duration::from_millis(500));
        cloned.advance(Duration::from_millis(500));
        let t1 = cloned.now();
        assert!(t1.saturating_duration_since(t0) >= Duration::from_secs(1));

        clock.advance(Duration::from_secs(120));
        let t2 = cloned.now();
        assert!(t2.saturating_duration_since(t1) >= Duration::from_secs(120));
    }
}
