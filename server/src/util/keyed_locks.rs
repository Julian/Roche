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
    /// When the returned guard drops (or if this future is cancelled while waiting) with no other
    /// holders or waiters remaining, the map entry is evicted cleanly.
    pub async fn acquire<Q>(&self, key: &Q) -> KeyedLockGuard<K, V>
    where
        K: Borrow<Q> + Send + Sync,
        V: Send,
        Q: Hash + Eq + Sync + ToOwned<Owned = K> + ?Sized,
    {
        let owned_key = key.to_owned();
        let mutex = self.lock_for(key);
        let mut pending = PendingAcquireGuard {
            locks: &self.locks,
            key: &owned_key,
            mutex: Some(Arc::clone(&mutex)),
        };
        let guard = {
            // Keep `OwnedLockFuture` scoped inside this block so it drops *before* `pending`
            // if `acquire()` is cancelled while awaiting, letting `pending`'s `Drop` observe
            // `strong_count == 2` and evict the key cleanly.
            let lock_fut = mutex.lock_owned();
            lock_fut.await
        };
        pending.disarm();
        drop(pending);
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

fn evict_handle_if_unshared<K, Q, V, H>(
    locks: &Mutex<HashMap<K, Arc<AsyncMutex<V>>>>,
    key: &Q,
    handle: H,
    mutex_ref: impl FnOnce(&H) -> &Arc<AsyncMutex<V>>,
) where
    K: Eq + Hash + Borrow<Q>,
    Q: Eq + Hash + ?Sized,
{
    let mut map = locks.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
    // `handle` is still alive while `map` is locked, so `Arc::ptr_eq` is ABA-free and
    // `strong_count == 2` means only `map` and `handle` hold references to this mutex.
    let should_remove = map.get(key).is_some_and(|entry| {
        Arc::ptr_eq(entry, mutex_ref(&handle)) && Arc::strong_count(entry) == 2
    });
    if should_remove {
        map.remove(key);
        drop(map);
        drop(handle);
    } else {
        // Drop `handle` while `map` is still locked so any concurrent dropper acquiring `map`
        // next is guaranteed to observe the decremented `strong_count`.
        drop(handle);
        drop(map);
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
    evict_handle_if_unshared(locks, key, guard, OwnedMutexGuard::mutex);
}

/// RAII cleanup guard armed inside [`KeyedAsyncLocks::acquire`] before awaiting `lock_owned()`.
/// If the future is cancelled while waiting, `Drop` evicts `key` if no other holder or waiter
/// still references the same underlying mutex.
struct PendingAcquireGuard<'a, K: Eq + Hash, V> {
    locks: &'a Mutex<HashMap<K, Arc<AsyncMutex<V>>>>,
    key: &'a K,
    mutex: Option<Arc<AsyncMutex<V>>>,
}

impl<K: Eq + Hash, V> PendingAcquireGuard<'_, K, V> {
    fn disarm(&mut self) {
        self.mutex = None;
    }
}

impl<K: Eq + Hash, V> Drop for PendingAcquireGuard<'_, K, V> {
    fn drop(&mut self) {
        if let Some(mutex) = self.mutex.take() {
            evict_handle_if_unshared(self.locks, self.key, mutex, |m| m);
        }
    }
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
    use std::{
        future::Future,
        task::{Context, Waker},
    };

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

    #[tokio::test]
    async fn cancelled_acquire_after_holder_drops_still_evicts_entry() {
        let locks = KeyedAsyncLocks::<String, ()>::new();
        let g1 = locks.try_acquire("feed-cancel-after").expect("initial holder");
        assert_eq!(locks.tracked_len(), 1);

        // Poll a queued `acquire` once so it registers on the same mutex and suspends at `.await`.
        let mut waiter = Box::pin(locks.acquire("feed-cancel-after"));
        let mut cx = Context::from_waker(Waker::noop());
        assert!(waiter.as_mut().poll(&mut cx).is_pending(), "waiter must block while g1 is held");

        // Dropping `g1` first leaves the map entry alive because `waiter` still holds refs.
        drop(g1);
        assert_eq!(locks.tracked_len(), 1);

        // Cancelling the queued waiter without polling it again must evict the map entry.
        drop(waiter);
        assert_eq!(
            locks.tracked_len(),
            0,
            "cancelled waiter after holder drop must not leak a map entry"
        );
    }

    #[tokio::test]
    async fn cancelled_acquire_while_holder_active_does_not_evict_prematurely() {
        let locks = KeyedAsyncLocks::<String, ()>::new();
        let g1 = locks.try_acquire("feed-cancel-before").expect("initial holder");
        let mut cx = Context::from_waker(Waker::noop());

        let mut waiter1 = Box::pin(locks.acquire("feed-cancel-before"));
        let mut waiter2 = Box::pin(locks.acquire("feed-cancel-before"));
        assert!(waiter1.as_mut().poll(&mut cx).is_pending());
        assert!(waiter2.as_mut().poll(&mut cx).is_pending());

        // Cancel `waiter1` while `g1` and `waiter2` are still live: entry must remain tracked.
        drop(waiter1);
        assert!(locks.contains_key("feed-cancel-before"));

        // Drop `g1`, then complete `waiter2` and drop its guard: entry must evict cleanly.
        drop(g1);
        let g2 = waiter2.await;
        assert_eq!(locks.tracked_len(), 1);
        drop(g2);
        assert_eq!(locks.tracked_len(), 0);
    }
}
