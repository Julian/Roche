use std::{
    borrow::Borrow,
    collections::HashMap,
    hash::Hash,
    sync::{Arc, Mutex, PoisonError},
    time::{Duration, Instant},
};

#[derive(Debug, Clone)]
struct LruSlot<V> {
    value: V,
    inserted_at: Instant,
    last_accessed: u64,
}

/// Bounded in-memory LRU cache with an optional per-entry TTL.
///
/// Capacity is clamped to at least 1. Eviction uses a monotonic logical access counter rather than
/// `Instant` comparison so LRU ordering remains deterministic even when multiple accesses occur
/// within the same clock tick.
#[derive(Debug)]
pub struct BoundedLruCache<K, V> {
    capacity: usize,
    ttl: Option<Duration>,
    clock: u64,
    entries: HashMap<K, LruSlot<V>>,
}

impl<K, V> BoundedLruCache<K, V>
where
    K: Eq + Hash,
{
    #[must_use]
    pub fn new(capacity: usize) -> Self {
        Self { capacity: capacity.max(1), ttl: None, clock: 0, entries: HashMap::new() }
    }

    #[must_use]
    pub fn with_ttl(capacity: usize, ttl: Duration) -> Self {
        Self { capacity: capacity.max(1), ttl: Some(ttl), clock: 0, entries: HashMap::new() }
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    #[cfg(test)]
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    fn is_expired(&self, slot: &LruSlot<V>, now: Instant) -> bool {
        self.ttl.is_some_and(|ttl| now.saturating_duration_since(slot.inserted_at) >= ttl)
    }

    /// Read-only lookup at `now` that checks any configured TTL without mutating LRU recency.
    #[must_use]
    pub fn peek_at<Q>(&self, key: &Q, now: Instant) -> Option<&V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.entries.get(key).filter(|slot| !self.is_expired(slot, now)).map(|slot| &slot.value)
    }

    /// Looks up `key` at `now`, removing it if expired and updating its LRU recency on hit.
    pub fn get_at<Q>(&mut self, key: &Q, now: Instant) -> Option<&V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.get_if_at(key, now, |_| true)
    }

    /// Looks up `key` at `Instant::now()`, updating LRU recency on hit.
    pub fn get<Q>(&mut self, key: &Q) -> Option<&V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.get_at(key, Instant::now())
    }

    /// Looks up `key` at `now`, only updating LRU recency and returning `Some` when `predicate`
    /// accepts the stored value.
    pub fn get_if_at<Q>(
        &mut self,
        key: &Q,
        now: Instant,
        predicate: impl FnOnce(&V) -> bool,
    ) -> Option<&V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        if self.entries.get(key).is_some_and(|slot| self.is_expired(slot, now)) {
            self.entries.remove(key);
            return None;
        }
        let next_tick = self.clock.saturating_add(1);
        let entry = self.entries.get_mut(key)?;
        if !predicate(&entry.value) {
            return None;
        }
        self.clock = next_tick;
        entry.last_accessed = next_tick;
        Some(&entry.value)
    }

    /// Inserts or replaces `key` at `now`, pruning expired entries (if TTL-backed) and evicting
    /// the least-recently-used entry when at capacity.
    pub fn insert_at(&mut self, key: K, value: V, now: Instant)
    where
        K: Clone,
    {
        self.insert_if_at(key, value, now, |_| true);
    }

    /// Inserts `key` at `now`, or replaces an existing entry only when `should_replace` returns
    /// `true` for the current stored value.
    pub fn insert_if_at(
        &mut self,
        key: K,
        value: V,
        now: Instant,
        should_replace: impl FnOnce(&V) -> bool,
    ) where
        K: Clone,
    {
        if let Some(existing) = self.entries.get(&key)
            && !self.is_expired(existing, now)
            && !should_replace(&existing.value)
        {
            return;
        }
        if let Some(ttl) = self.ttl {
            self.entries.retain(|_, slot| now.saturating_duration_since(slot.inserted_at) < ttl);
        }
        if !self.entries.contains_key(&key) && self.entries.len() >= self.capacity {
            self.evict_one_lru();
        }
        self.clock = self.clock.saturating_add(1);
        let tick = self.clock;
        self.entries.insert(key, LruSlot { value, inserted_at: now, last_accessed: tick });
    }

    pub fn insert(&mut self, key: K, value: V)
    where
        K: Clone,
    {
        self.insert_at(key, value, Instant::now());
    }

    pub fn remove<Q>(&mut self, key: &Q) -> Option<V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.entries.remove(key).map(|slot| slot.value)
    }

    pub fn retain(&mut self, mut predicate: impl FnMut(&K, &V) -> bool) {
        self.entries.retain(|k, slot| predicate(k, &slot.value));
    }

    fn evict_one_lru(&mut self)
    where
        K: Clone,
    {
        if let Some(lru_key) =
            self.entries.iter().min_by_key(|(_, slot)| slot.last_accessed).map(|(k, _)| k.clone())
        {
            self.entries.remove(&lru_key);
        }
    }
}

/// Thread-safe handle to a [`BoundedLruCache`] backed by `Arc<Mutex<...>>` with poison recovery.
#[derive(Debug)]
pub struct SyncBoundedLruCache<K, V> {
    inner: Arc<Mutex<BoundedLruCache<K, V>>>,
}

impl<K, V> Clone for SyncBoundedLruCache<K, V> {
    fn clone(&self) -> Self {
        Self { inner: Arc::clone(&self.inner) }
    }
}

impl<K, V> SyncBoundedLruCache<K, V>
where
    K: Eq + Hash,
{
    #[must_use]
    pub fn new(capacity: usize) -> Self {
        Self { inner: Arc::new(Mutex::new(BoundedLruCache::new(capacity))) }
    }

    #[must_use]
    pub fn with_ttl(capacity: usize, ttl: Duration) -> Self {
        Self { inner: Arc::new(Mutex::new(BoundedLruCache::with_ttl(capacity, ttl))) }
    }

    pub fn with_lock<R>(&self, f: impl FnOnce(&mut BoundedLruCache<K, V>) -> R) -> R {
        let mut guard = self.inner.lock().unwrap_or_else(PoisonError::into_inner);
        f(&mut guard)
    }

    #[must_use]
    pub fn get<Q>(&self, key: &Q) -> Option<V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
        V: Clone,
    {
        self.with_lock(|cache| cache.get(key).cloned())
    }

    #[must_use]
    pub fn get_if<Q>(&self, key: &Q, predicate: impl FnOnce(&V) -> bool) -> Option<V>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
        V: Clone,
    {
        self.with_lock(|cache| cache.get_if_at(key, Instant::now(), predicate).cloned())
    }

    pub fn insert(&self, key: K, value: V)
    where
        K: Clone,
    {
        self.with_lock(|cache| cache.insert(key, value));
    }

    pub fn insert_if(&self, key: K, value: V, should_replace: impl FnOnce(&V) -> bool)
    where
        K: Clone,
    {
        self.with_lock(|cache| cache.insert_if_at(key, value, Instant::now(), should_replace));
    }

    pub fn retain(&self, predicate: impl FnMut(&K, &V) -> bool) {
        self.with_lock(|cache| cache.retain(predicate));
    }

    #[cfg(test)]
    #[must_use]
    pub fn len(&self) -> usize {
        self.with_lock(|cache| cache.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lru_evicts_least_recently_used_and_preserves_touched_entries() {
        let now = Instant::now();
        let mut cache = BoundedLruCache::new(2);
        cache.insert_at("a".to_owned(), 1, now);
        cache.insert_at("b".to_owned(), 2, now);

        // Touch "a" so "b" becomes least-recently-used.
        assert_eq!(cache.get_at("a", now), Some(&1));

        cache.insert_at("c".to_owned(), 3, now);
        assert_eq!(cache.len(), 2);
        assert_eq!(cache.get_at("a", now), Some(&1));
        assert_eq!(cache.get_at("b", now), None);
        assert_eq!(cache.get_at("c", now), Some(&3));
    }

    #[test]
    fn ttl_expires_stale_entries_and_prunes_before_evicting_live_entries() {
        let t0 = Instant::now();
        let ttl = Duration::from_secs(30);
        let mut cache = BoundedLruCache::with_ttl(2, ttl);
        cache.insert_at("old".to_owned(), 10, t0);
        cache.insert_at("fresh".to_owned(), 20, t0 + Duration::from_secs(20));

        // At t0 + 35s, "old" is expired while "fresh" is still alive.
        let t1 = t0 + Duration::from_secs(35);
        assert_eq!(cache.peek_at("old", t1), None);
        assert_eq!(cache.peek_at("fresh", t1), Some(&20));

        // Inserting "new" prunes expired "old" instead of evicting "fresh".
        cache.insert_at("new".to_owned(), 30, t1);
        assert_eq!(cache.len(), 2);
        assert_eq!(cache.get_at("fresh", t1), Some(&20));
        assert_eq!(cache.get_at("new", t1), Some(&30));
    }

    #[test]
    fn insert_if_get_if_retain_and_zero_capacity_clamping() {
        let t0 = Instant::now();
        let mut cache = BoundedLruCache::new(0); // Clamps to capacity 1.
        cache.insert_at("k1".to_owned(), 5, t0);
        assert_eq!(cache.len(), 1);

        // Guard rejects lower value and accepts higher value.
        cache.insert_if_at("k1".to_owned(), 3, t0, |&cur| cur <= 3);
        assert_eq!(cache.get_at("k1", t0), Some(&5));
        cache.insert_if_at("k1".to_owned(), 9, t0, |&cur| cur <= 9);
        assert_eq!(cache.get_at("k1", t0), Some(&9));

        assert_eq!(cache.get_if_at("k1", t0, |&v| v == 10), None);
        assert_eq!(cache.get_if_at("k1", t0, |&v| v == 9), Some(&9));

        cache.retain(|_, &v| v > 10);
        assert!(cache.is_empty());

        // Rejected `get_if_at` must not bump recency, and replacing an existing key at capacity
        // must not evict its live sibling.
        let mut cap2 = BoundedLruCache::with_ttl(2, Duration::from_secs(30));
        cap2.insert_at("a".to_owned(), 1, t0);
        cap2.insert_at("b".to_owned(), 2, t0);
        assert_eq!(cap2.get_if_at("a", t0, |&v| v == 999), None);
        cap2.insert_at("b".to_owned(), 20, t0);
        assert_eq!(cap2.len(), 2);
        assert_eq!(cap2.peek_at("a", t0), Some(&1));
        assert_eq!(cap2.peek_at("b", t0), Some(&20));
        // Inserting "c" evicts "a" (still LRU because rejected `get_if_at` did not touch it).
        cap2.insert_at("c".to_owned(), 3, t0);
        assert_eq!(cap2.peek_at("a", t0), None);
        assert_eq!(cap2.peek_at("b", t0), Some(&20));

        // `insert_if_at` replaces expired entries even when the guard would reject live ones.
        let t_expired = t0 + Duration::from_secs(60);
        cap2.insert_if_at("b".to_owned(), 200, t_expired, |_| false);
        assert_eq!(cap2.peek_at("b", t_expired), Some(&200));
    }
}
