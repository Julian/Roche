use std::{
    borrow::Borrow,
    collections::HashMap,
    hash::Hash,
    sync::{Arc, Mutex},
};

use tokio::sync::{Mutex as AsyncMutex, OwnedMutexGuard};

/// Generic per-key async mutex registry supporting both:
/// - Auto-evicting scoped locks (`acquire` / `try_acquire` returning [`KeyedLockGuard`]), used by
///   feed poll deduplication (`FeedPollLocks`), and
/// - Persistent per-key locked state (`lock_for` / `remove` / `release_and_remove_if_unshared`),
///   used by `SmartTube` Lounge sessions (`LoungeSessionStore`).
#[derive(Debug)]
pub struct KeyedAsyncLocks<K, V = ()> {
    locks: Arc<Mutex<HashMap<K, Arc<AsyncMutex<V>>>>>,
}

impl<K, V> Default for KeyedAsyncLocks<K, V> {
    fn default() -> Self {
        Self { locks: Arc::new(Mutex::new(HashMap::new())) }
    }
}

impl<K, V> Clone for KeyedAsyncLocks<K, V> {
    fn clone(&self) -> Self {
        Self { locks: Arc::clone(&self.locks) }
    }
}

impl<K, V> KeyedAsyncLocks<K, V>
where
    K: Eq + Hash,
    V: Default,
{
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns the shared async mutex for `key`, creating a default entry if absent.
    #[must_use]
    pub fn lock_for<Q>(&self, key: &Q) -> Arc<AsyncMutex<V>>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ToOwned<Owned = K> + ?Sized,
    {
        let mut map = self.locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = map.get(key) {
            return Arc::clone(existing);
        }
        let mutex = Arc::new(AsyncMutex::new(V::default()));
        map.insert(key.to_owned(), Arc::clone(&mutex));
        mutex
    }

    /// Non-blocking attempt to acquire exclusive ownership of `key`.
    /// Returns `None` if another holder currently owns `key` without leaking a map entry.
    #[must_use]
    pub fn try_acquire<Q>(&self, key: &Q) -> Option<KeyedLockGuard<K, V>>
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ToOwned<Owned = K> + ?Sized,
    {
        let mut map = self.locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = map.get(key) {
            let guard = Arc::clone(existing).try_lock_owned().ok()?;
            return Some(KeyedLockGuard {
                guard: Some(guard),
                locks: Arc::clone(&self.locks),
                key: key.to_owned(),
            });
        }
        let mutex = Arc::new(AsyncMutex::new(V::default()));
        let guard = Arc::clone(&mutex).try_lock_owned().ok()?;
        map.insert(key.to_owned(), mutex);
        Some(KeyedLockGuard {
            guard: Some(guard),
            locks: Arc::clone(&self.locks),
            key: key.to_owned(),
        })
    }

    /// Waits for any in-flight holder of `key` to finish, then acquires exclusive ownership.
    /// When the returned guard drops with no other waiters, the map entry is evicted cleanly.
    pub async fn acquire<Q>(&self, key: &Q) -> KeyedLockGuard<K, V>
    where
        K: Borrow<Q> + Send + Sync,
        V: Send,
        Q: Hash + Eq + Sync + ToOwned<Owned = K> + ?Sized,
    {
        let owned_key = key.to_owned();
        let mutex = self.lock_for(key);
        let guard = mutex.lock_owned().await;
        KeyedLockGuard { guard: Some(guard), locks: Arc::clone(&self.locks), key: owned_key }
    }

    /// Unconditionally removes `key` from the map.
    pub fn remove<Q>(&self, key: &Q)
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        let mut map = self.locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        map.remove(key);
    }

    /// Releases `guard` and evicts `key` from the map if and only if no other caller currently
    /// holds a reference to the same underlying mutex.
    pub fn release_and_remove_if_unshared<Q>(&self, key: &Q, guard: OwnedMutexGuard<V>)
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        release_and_evict_if_unshared(&self.locks, key, guard);
    }

    #[cfg(test)]
    #[must_use]
    pub(crate) fn tracked_len(&self) -> usize {
        self.locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner).len()
    }

    #[cfg(test)]
    #[must_use]
    pub(crate) fn contains_key<Q>(&self, key: &Q) -> bool
    where
        K: Borrow<Q>,
        Q: Hash + Eq + ?Sized,
    {
        self.locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner).contains_key(key)
    }
}

fn release_and_evict_if_unshared<K, Q, V>(
    locks: &Mutex<HashMap<K, Arc<AsyncMutex<V>>>>,
    key: &Q,
    guard: OwnedMutexGuard<V>,
) where
    K: Eq + Hash + Borrow<Q>,
    Q: Eq + Hash + ?Sized,
{
    let mut map = locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
    // `guard` is still alive while `map` is locked, so `Arc::ptr_eq` is ABA-free and
    // `strong_count == 2` means only `map` and `guard` hold references to this mutex.
    let should_remove = map.get(key).is_some_and(|entry| {
        Arc::ptr_eq(entry, OwnedMutexGuard::mutex(&guard)) && Arc::strong_count(entry) == 2
    });
    if should_remove {
        map.remove(key);
    }
    drop(guard);
    drop(map);
}

/// RAII guard returned by [`KeyedAsyncLocks::acquire`] / [`KeyedAsyncLocks::try_acquire`] that
/// automatically evicts the key's map entry when dropped with no remaining waiters.
#[derive(Debug)]
pub struct KeyedLockGuard<K: Eq + Hash, V = ()> {
    guard: Option<OwnedMutexGuard<V>>,
    locks: Arc<Mutex<HashMap<K, Arc<AsyncMutex<V>>>>>,
    key: K,
}

impl<K: Eq + Hash, V> Drop for KeyedLockGuard<K, V> {
    fn drop(&mut self) {
        if let Some(guard) = self.guard.take() {
            release_and_evict_if_unshared(&self.locks, &self.key, guard);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::KeyedAsyncLocks;

    #[tokio::test]
    async fn keyed_async_locks_evicts_on_drop_and_serializes_waiters() {
        let locks = KeyedAsyncLocks::<String, ()>::new();
        let g1 = locks.try_acquire("feed-1").expect("first try_acquire succeeds");
        assert!(locks.try_acquire("feed-1").is_none(), "second try_acquire while held fails");
        assert_eq!(locks.tracked_len(), 1);

        let locks_clone = locks.clone();
        let waiter = tokio::spawn(async move {
            let _g2 = locks_clone.acquire("feed-1").await;
        });
        tokio::task::yield_now().await;
        drop(g1);
        waiter.await.expect("waiter completed");
        assert_eq!(locks.tracked_len(), 0, "map entry must be evicted once all holders drop");
    }
}
