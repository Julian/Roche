//! Trigger-validated, snapshot-atomic, cancellation-safe in-memory read cache for high-frequency
//! read-only database projections (`ItemRepo::count_unread`, `FeedRepo::list`, `TagRepo::list`).
//!
//! Mirrors and complements [`crate::db::sync::MembershipDigestCache`]:
//! - Every mutation to any table read by cached projections atomically advances at least one
//!   column of the single-row `sync_clock` (`restore_epoch`, `current_seq`,
//!   `memberships_version`, or `read_cache_version`).
//! - Fast-path hits perform a single 1-row PK lookup (`SELECT ... FROM sync_clock WHERE id = 1`,
//!   ~0.02 ms) once per call without opening a transaction, serving any cached snapshot with
//!   `cached_key.is_at_least(min_key)` (strictly linearizable and read-your-own-writes safe).
//! - Strict single-flight coalescing guarantees at most **one** active loader per cache at any
//!   time via a single `Option<Arc<Notify>>` waiter slot and a drop-safe RAII guard so leader
//!   cancellation, error, or panic always wakes waiting callers cleanly without livelock.
//! - Misses read the clock key and execute the loader inside the **same** `BEGIN DEFERRED`
//!   [`ReadTx`] WAL snapshot and store monotonically (`key_snap.is_strictly_newer_than(existing)`),
//!   eliminating TOCTOU races with concurrent [`crate::db::WriteTx`] commits.

#[cfg(test)]
use std::sync::atomic::{AtomicU64, Ordering};
use std::{
    fmt,
    future::Future,
    pin::Pin,
    sync::{Arc, Mutex},
};

use sqlx::{SqliteConnection, SqlitePool};
use tokio::sync::{Notify, futures::OwnedNotified};

use super::{Feed, ReadTx, Tag};

const READ_CLOCK_KEY_SQL: &str =
    "SELECT restore_epoch, current_seq, memberships_version, read_cache_version
     FROM sync_clock
     WHERE id = 1";

/// Boxed `Send` future returned by cache miss loaders operating inside a [`ReadTx`].
pub type CacheLoadFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// Monotonic 4-tuple cache validation key read from `sync_clock WHERE id = 1`.
///
/// Compared via explicit causal partial-order predicates ([`Self::is_at_least`] and
/// [`Self::is_strictly_newer_than`]): a higher `restore_epoch` strictly dominates every
/// pre-restore key, and within the same `restore_epoch` all counters are compared component-wise.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReadCacheClockKey {
    pub restore_epoch: i64,
    pub current_seq: i64,
    pub memberships_version: i64,
    pub read_cache_version: i64,
}

impl ReadCacheClockKey {
    /// Returns `true` iff `self` is causally at or ahead of `other`.
    #[must_use]
    pub const fn is_at_least(self, other: Self) -> bool {
        if self.restore_epoch != other.restore_epoch {
            return self.restore_epoch > other.restore_epoch;
        }
        self.current_seq >= other.current_seq
            && self.memberships_version >= other.memberships_version
            && self.read_cache_version >= other.read_cache_version
    }

    /// Returns `true` iff `self` is causally strictly newer than `other`.
    #[must_use]
    pub const fn is_strictly_newer_than(self, other: Self) -> bool {
        self.is_at_least(other)
            && (self.restore_epoch != other.restore_epoch
                || self.current_seq != other.current_seq
                || self.memberships_version != other.memberships_version
                || self.read_cache_version != other.read_cache_version)
    }
}

/// Reads the current [`ReadCacheClockKey`] from an existing SQLite connection or transaction.
pub async fn read_clock_key(
    conn: &mut SqliteConnection,
) -> std::result::Result<ReadCacheClockKey, sqlx::Error> {
    let (restore_epoch, current_seq, memberships_version, read_cache_version): (
        i64,
        i64,
        i64,
        i64,
    ) = sqlx::query_as(READ_CLOCK_KEY_SQL).fetch_one(&mut *conn).await?;
    Ok(ReadCacheClockKey { restore_epoch, current_seq, memberships_version, read_cache_version })
}

/// Reads the current [`ReadCacheClockKey`] directly from the pool (single PK lookup, no tx).
pub async fn read_clock_key_pool(
    pool: &SqlitePool,
) -> std::result::Result<ReadCacheClockKey, sqlx::Error> {
    let (restore_epoch, current_seq, memberships_version, read_cache_version): (
        i64,
        i64,
        i64,
        i64,
    ) = sqlx::query_as(READ_CLOCK_KEY_SQL).fetch_one(pool).await?;
    Ok(ReadCacheClockKey { restore_epoch, current_seq, memberships_version, read_cache_version })
}

struct CacheState<T> {
    cached: Option<(ReadCacheClockKey, Arc<T>)>,
    in_flight: Option<Arc<Notify>>,
}

impl<T> Default for CacheState<T> {
    fn default() -> Self {
        Self { cached: None, in_flight: None }
    }
}

impl<T> CacheState<T> {
    fn store_if_newer(&mut self, key: ReadCacheClockKey, value: Arc<T>) {
        let should_store = self
            .cached
            .as_ref()
            .is_none_or(|(existing_key, _)| key.is_strictly_newer_than(*existing_key));
        if should_store {
            self.cached = Some((key, value));
        }
    }
}

/// Drop-safe RAII guard held by the single-flight leader.
///
/// Clearing `in_flight` (only if `Arc::ptr_eq` still matches) and calling `notify_waiters()`
/// unconditionally in [`Drop`] guarantees zero deadlocks even if the leader future is dropped,
/// cancelled mid-request, panics, or returns `Err`.
struct InFlightGuard<T: Send + Sync + 'static> {
    state: Arc<Mutex<CacheState<T>>>,
    notify: Arc<Notify>,
    disarmed: bool,
}

impl<T: Send + Sync + 'static> InFlightGuard<T> {
    /// Atomically stores `(key, value)` when strictly newer, clears `in_flight` (if still owned by
    /// this leader), and notifies all coalesced waiters.
    fn store_and_finish(mut self, key: ReadCacheClockKey, value: Arc<T>) {
        {
            let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            guard.store_if_newer(key, value);
            if guard.in_flight.as_ref().is_some_and(|active| Arc::ptr_eq(active, &self.notify)) {
                guard.in_flight = None;
            }
            drop(guard);
        }
        self.disarmed = true;
        self.notify.notify_waiters();
    }
}

impl<T: Send + Sync + 'static> Drop for InFlightGuard<T> {
    fn drop(&mut self) {
        if self.disarmed {
            return;
        }
        {
            let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            if guard.in_flight.as_ref().is_some_and(|active| Arc::ptr_eq(active, &self.notify)) {
                guard.in_flight = None;
            }
            drop(guard);
        }
        self.notify.notify_waiters();
    }
}

enum CacheStep<T: Send + Sync + 'static> {
    Hit(Arc<T>),
    Wait(Pin<Box<OwnedNotified>>),
    Lead(InFlightGuard<T>),
}

/// Clock-validated single-slot in-memory cache with strict, cancellation-safe single-flight
/// coalescing.
pub struct ClockedReadCache<T: Send + Sync + 'static> {
    state: Arc<Mutex<CacheState<T>>>,
    #[cfg(test)]
    hits: Arc<AtomicU64>,
    #[cfg(test)]
    misses: Arc<AtomicU64>,
}

impl<T: Send + Sync + 'static> Default for ClockedReadCache<T> {
    fn default() -> Self {
        Self {
            state: Arc::new(Mutex::new(CacheState::default())),
            #[cfg(test)]
            hits: Arc::new(AtomicU64::new(0)),
            #[cfg(test)]
            misses: Arc::new(AtomicU64::new(0)),
        }
    }
}

impl<T: Send + Sync + 'static> Clone for ClockedReadCache<T> {
    fn clone(&self) -> Self {
        Self {
            state: Arc::clone(&self.state),
            #[cfg(test)]
            hits: Arc::clone(&self.hits),
            #[cfg(test)]
            misses: Arc::clone(&self.misses),
        }
    }
}

impl<T: Send + Sync + 'static> fmt::Debug for ClockedReadCache<T> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ClockedReadCache").finish_non_exhaustive()
    }
}

impl<T: Send + Sync + 'static> ClockedReadCache<T> {
    /// Returns a cached snapshot causally at or ahead of `sync_clock` at invocation time
    /// (`min_key`), coalescing concurrent misses onto at most one active [`ReadTx`] snapshot
    /// loader per cache and populating the cache monotonically.
    pub(crate) async fn get_or_load<E, F>(
        &self,
        pool: &SqlitePool,
        loader: F,
    ) -> std::result::Result<Arc<T>, E>
    where
        E: From<sqlx::Error>,
        F: for<'c> FnOnce(
            &'c mut SqliteConnection,
        ) -> CacheLoadFuture<'c, std::result::Result<T, E>>,
    {
        // Capture `min_key` once per call: any cached snapshot with `cached_key.is_at_least(min_key)`
        // reflects a committed state at or after this call began, guaranteeing linearizability and
        // read-your-own-writes without waiter livelock or redundant DB clock lookups on wakeup.
        let min_key = read_clock_key_pool(pool).await?;
        loop {
            let step = {
                let mut guard =
                    self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
                if let Some((cached_key, val)) = guard.cached.as_ref()
                    && cached_key.is_at_least(min_key)
                {
                    let hit = Arc::clone(val);
                    drop(guard);
                    CacheStep::Hit(hit)
                } else if let Some(active) = guard.in_flight.as_ref() {
                    // Strict single-flight: at most 1 loader runs per cache at any time.
                    // Register on `Notify`'s wait list BEFORE releasing the mutex so a racing
                    // leader drop calling `notify_waiters()` can never be missed.
                    let mut notified = Box::pin(Arc::clone(active).notified_owned());
                    notified.as_mut().enable();
                    drop(guard);
                    CacheStep::Wait(notified)
                } else {
                    let notify = Arc::new(Notify::new());
                    guard.in_flight = Some(Arc::clone(&notify));
                    drop(guard);
                    CacheStep::Lead(InFlightGuard {
                        state: Arc::clone(&self.state),
                        notify,
                        disarmed: false,
                    })
                }
            };

            match step {
                CacheStep::Hit(val) => {
                    #[cfg(test)]
                    self.hits.fetch_add(1, Ordering::Relaxed);
                    return Ok(val);
                }
                CacheStep::Wait(notified) => {
                    notified.await;
                }
                CacheStep::Lead(in_flight_guard) => {
                    let mut tx = ReadTx::begin(pool).await?;
                    let key_snap = read_clock_key(tx.conn()).await?;
                    let snap_hit = {
                        let guard =
                            self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
                        guard
                            .cached
                            .as_ref()
                            .and_then(|(k, v)| k.is_at_least(key_snap).then(|| Arc::clone(v)))
                    };
                    if let Some(val) = snap_hit {
                        drop(in_flight_guard);
                        tx.commit().await?;
                        #[cfg(test)]
                        self.hits.fetch_add(1, Ordering::Relaxed);
                        return Ok(val);
                    }
                    #[cfg(test)]
                    self.misses.fetch_add(1, Ordering::Relaxed);
                    let val = loader(tx.conn()).await?;
                    tx.commit().await?;
                    let arc = Arc::new(val);
                    in_flight_guard.store_and_finish(key_snap, Arc::clone(&arc));
                    return Ok(arc);
                }
            }
        }
    }

    #[cfg(test)]
    pub(crate) fn stats(&self) -> (u64, u64) {
        (self.hits.load(Ordering::Relaxed), self.misses.load(Ordering::Relaxed))
    }

    #[cfg(test)]
    pub(crate) fn clear(&self) {
        let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.cached = None;
        drop(guard);
    }

    #[cfg(test)]
    fn put_for_test(&self, key: ReadCacheClockKey, value: T) {
        let mut guard = self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.store_if_newer(key, Arc::new(value));
        drop(guard);
    }
}

/// Shared trigger-validated read caches owned by [`crate::db::Db`].
#[derive(Debug, Default, Clone)]
pub struct DbReadCaches {
    pub unread_count: ClockedReadCache<i64>,
    pub feeds_all: ClockedReadCache<Vec<Feed>>,
    pub tags_all: ClockedReadCache<Vec<Tag>>,
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use std::{
        sync::atomic::{AtomicUsize, Ordering},
        time::Duration,
    };

    use roche_core::UtcDateTime;
    use tempfile::TempDir;
    use url::Url;

    use super::*;
    use crate::db::{
        ConsumptionStatus, ContentType, CreateFeedParams, Db, DbError, FeedType, HexColor,
        ItemRepo, ManualItemInput, NewItem, UpdateFeedParams,
    };

    fn ts(s: &str) -> UtcDateTime {
        s.parse().expect("valid ISO-8601 timestamp")
    }

    #[test]
    fn clock_key_causal_predicates_enforce_restore_epoch_and_componentwise_monotonicity() {
        let pre_restore = ReadCacheClockKey {
            restore_epoch: 0,
            current_seq: 999_999,
            memberships_version: 999_999,
            read_cache_version: 999_999,
        };
        let post_restore = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 0,
            memberships_version: 0,
            read_cache_version: 0,
        };
        assert!(post_restore.is_at_least(pre_restore));
        assert!(post_restore.is_strictly_newer_than(pre_restore));
        assert!(!pre_restore.is_at_least(post_restore));

        let k1 = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 5,
            memberships_version: 2,
            read_cache_version: 1,
        };
        let k2 = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 5,
            memberships_version: 2,
            read_cache_version: 2,
        };
        let k3 = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 5,
            memberships_version: 3,
            read_cache_version: 2,
        };
        let k4 = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 6,
            memberships_version: 3,
            read_cache_version: 2,
        };
        assert!(k1.is_at_least(k1));
        assert!(!k1.is_strictly_newer_than(k1));
        assert!(k2.is_strictly_newer_than(k1));
        assert!(k3.is_strictly_newer_than(k2));
        assert!(k4.is_strictly_newer_than(k3));
        assert!(!k1.is_at_least(k2));

        // Synthetic incomparable keys within the same epoch must NOT claim dominance.
        let inc_a = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 6,
            memberships_version: 1,
            read_cache_version: 0,
        };
        let inc_b = ReadCacheClockKey {
            restore_epoch: 1,
            current_seq: 5,
            memberships_version: 2,
            read_cache_version: 0,
        };
        assert!(!inc_a.is_at_least(inc_b));
        assert!(!inc_b.is_at_least(inc_a));
    }

    #[tokio::test]
    async fn monotonic_put_ignores_stale_equal_or_incomparable_keys_and_clear_forces_reload() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let cache = ClockedReadCache::<i64>::default();

        let key_now = read_clock_key_pool(db.pool()).await.unwrap();
        let future_key =
            ReadCacheClockKey { read_cache_version: key_now.read_cache_version + 10, ..key_now };
        cache.put_for_test(future_key, 999);
        // Stale, equal, and incomparable keys must NOT overwrite newer `future_key`.
        cache.put_for_test(key_now, 111);
        cache.put_for_test(future_key, 222);
        let incomparable = ReadCacheClockKey {
            current_seq: future_key.current_seq + 1,
            read_cache_version: key_now.read_cache_version,
            ..future_key
        };
        cache.put_for_test(incomparable, 333);

        let (stored_key, stored_val) = {
            let guard = cache.state.lock().unwrap();
            let (k, v) = guard.cached.as_ref().unwrap();
            let pair = (*k, **v);
            drop(guard);
            pair
        };
        assert_eq!(stored_key, future_key);
        assert_eq!(stored_val, 999);

        // Clearing resets cached slot so next `get_or_load` reloads from DB.
        cache.clear();
        let loaded = cache
            .get_or_load::<DbError, _>(db.pool(), |_conn| Box::pin(async { Ok(42) }))
            .await
            .unwrap();
        assert_eq!(*loaded, 42);
        assert_eq!(cache.stats(), (0, 1));
    }

    #[tokio::test]
    async fn read_caches_hit_warm_and_invalidate_on_every_table_mutation_and_raw_sql() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let pool = db.pool();

        // Warm all 3 caches on empty DB -> 0 hits, 1 miss each; second call -> 1 hit, 1 miss.
        assert_eq!(db.items().count_unread().await.unwrap(), 0);
        assert_eq!(db.feeds().list().await.unwrap().len(), 0);
        assert_eq!(db.tags().list().await.unwrap().len(), 0);
        assert_eq!(db.read_caches().unread_count.stats(), (0, 1));
        assert_eq!(db.read_caches().feeds_all.stats(), (0, 1));
        assert_eq!(db.read_caches().tags_all.stats(), (0, 1));

        assert_eq!(db.items().count_unread().await.unwrap(), 0);
        assert_eq!(db.feeds().list().await.unwrap().len(), 0);
        assert_eq!(db.tags().list().await.unwrap().len(), 0);
        assert_eq!(db.read_caches().unread_count.stats(), (1, 1));
        assert_eq!(db.read_caches().feeds_all.stats(), (1, 1));
        assert_eq!(db.read_caches().tags_all.stats(), (1, 1));

        let mut expected_unread_misses = 1u64;
        let mut expected_feeds_misses = 1u64;
        let mut expected_tags_misses = 1u64;

        let check_all_invalidated = |db: &Db, um: &mut u64, fm: &mut u64, tm: &mut u64| {
            let (uh, u_miss) = db.read_caches().unread_count.stats();
            let (fh, f_miss) = db.read_caches().feeds_all.stats();
            let (th, t_miss) = db.read_caches().tags_all.stats();
            assert_eq!(u_miss, *um + 1, "unread_count cache should have missed (hits={uh})");
            assert_eq!(f_miss, *fm + 1, "feeds_all cache should have missed (hits={fh})");
            assert_eq!(t_miss, *tm + 1, "tags_all cache should have missed (hits={th})");
            *um = u_miss;
            *fm = f_miss;
            *tm = t_miss;
        };

        let reload_all = async |db: &Db| -> (i64, Vec<Feed>, Vec<Tag>) {
            let u = db.items().count_unread().await.unwrap();
            let f = db.feeds().list().await.unwrap();
            let t = db.tags().list().await.unwrap();
            (u, f, t)
        };

        // 1. Feed creation (`entries` + `collection_specs` + `feed_sources` INSERT).
        let feed_a = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://cache-pod.example.com/rss").unwrap(),
                CreateFeedParams {
                    title: Some("Cache Pod"),
                    poll_interval: 30,
                    show_in_inbox: Some(true),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 0);
        assert_eq!(f.len(), 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 2. Entry + entry_state + collection_entries (feed) INSERT.
        let item_1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed_a.id),
                title: "Episode 1",
                url: &Url::parse("https://cache-pod.example.com/ep1").unwrap(),
                author: None,
                published_at: Some(ts("2026-03-01T10:00:00+00:00")),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let item_2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed_a.id),
                title: "Episode 2",
                url: &Url::parse("https://cache-pod.example.com/ep2").unwrap(),
                author: None,
                published_at: Some(ts("2026-03-02T10:00:00+00:00")),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        assert_eq!(f[0].unread_count, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 3. `entries` UPDATE (`title`) and `entries.created_at` UPDATE (raw SQL trigger).
        sqlx::query("UPDATE entries SET title = 'Episode 1 Edited' WHERE id = ?")
            .bind(&item_1.id)
            .execute(pool)
            .await
            .unwrap();
        let _ = reload_all(&db).await;
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        let before_ver = read_clock_key_pool(pool).await.unwrap();
        sqlx::query("UPDATE entries SET created_at = '2026-03-03T12:00:00+00:00' WHERE id = ?")
            .bind(&feed_a.id)
            .execute(pool)
            .await
            .unwrap();
        let after_ver = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(after_ver.read_cache_version, before_ver.read_cache_version + 1);
        assert_eq!(after_ver.current_seq, before_ver.current_seq);
        let (_, f, _) = reload_all(&db).await;
        assert_eq!(f[0].created_at, ts("2026-03-03T12:00:00+00:00"));
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 4. `feed_sources` UPDATE (`show_in_inbox`, `last_polled_at`, `last_error`).
        db.feeds()
            .update_with_options(
                &feed_a.id,
                UpdateFeedParams { show_in_inbox: Some(false), ..Default::default() },
            )
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 0);
        assert!(!f[0].show_in_inbox);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("UPDATE feed_sources SET show_in_inbox = 1 WHERE collection_id = ?")
            .bind(&feed_a.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 5. `entry_state` UPDATE (raw SQL bypass!) and DELETE (raw SQL trigger).
        sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
            .bind(&item_2.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        assert_eq!(f[0].unread_count, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM entry_state WHERE entry_id = ?")
            .bind(&item_1.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 0);
        assert_eq!(f[0].unread_count, 0);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // Re-insert `entry_state` for `item_1` (`entry_state` INSERT) and restore `item_2`.
        sqlx::query("INSERT INTO entry_state (entry_id, inbox_state) VALUES (?, 'unread')")
            .bind(&item_1.id)
            .execute(pool)
            .await
            .unwrap();
        sqlx::query("UPDATE entry_state SET inbox_state = 'unread' WHERE entry_id = ?")
            .bind(&item_2.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 6. `consumption_log` INSERT and DELETE (unfinish!).
        let log = db
            .catalog()
            .log_consumption(&item_1.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        assert_eq!(f[0].consumed_count, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM consumption_log WHERE id = ?")
            .bind(&log.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        assert_eq!(f[0].consumed_count, 0);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 7. `entry_links` INSERT / UPDATE / DELETE.
        let (lo, hi) =
            if item_1.id < item_2.id { (&item_1.id, &item_2.id) } else { (&item_2.id, &item_1.id) };
        sqlx::query(
            "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin) VALUES (?, ?, 'linked', 'manual')",
        )
        .bind(lo)
        .bind(hi)
        .execute(pool)
        .await
        .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 1, "simulcast link shadows lower-priority/higher-id sibling in Global Inbox");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "UPDATE entry_links SET status = 'rejected' WHERE entry_a_id = ? AND entry_b_id = ?",
        )
        .bind(lo)
        .bind(hi)
        .execute(pool)
        .await
        .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "UPDATE entry_links SET status = 'linked' WHERE entry_a_id = ? AND entry_b_id = ?",
        )
        .bind(lo)
        .bind(hi)
        .execute(pool)
        .await
        .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?")
            .bind(lo)
            .bind(hi)
            .execute(pool)
            .await
            .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 8. `rebroadcast_links` INSERT / UPDATE / DELETE.
        sqlx::query(
            "INSERT INTO rebroadcast_links (original_entry_id, rebroadcast_entry_id, status, origin, has_updates)
             VALUES (?, ?, 'linked', 'manual', 0)",
        )
        .bind(&item_1.id)
        .bind(&item_2.id)
        .execute(pool)
        .await
        .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        assert_eq!(f[0].unread_count, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "UPDATE rebroadcast_links SET status = 'rejected' WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&item_1.id)
        .bind(&item_2.id)
        .execute(pool)
        .await
        .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        assert_eq!(f[0].unread_count, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "UPDATE rebroadcast_links SET status = 'linked' WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&item_1.id)
        .bind(&item_2.id)
        .execute(pool)
        .await
        .unwrap();
        let (u, _, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "DELETE FROM rebroadcast_links WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&item_1.id)
        .bind(&item_2.id)
        .execute(pool)
        .await
        .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 2);
        assert_eq!(f[0].unread_count, 2);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 9. `entry_content` INSERT / UPDATE / DELETE (standalone live feed item without entry_state!).
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('ec-only-1', 'article', 'EC Only Item')",
        )
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'ec-only-1')",
        )
        .bind(&feed_a.id)
        .execute(pool)
        .await
        .unwrap();
        let (_, f, _) = reload_all(&db).await;
        assert_eq!(f[0].entry_count, 2, "entry without state/content/want is not live yet");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type) VALUES ('ec-only-1', '<p>hi</p>', 'article')",
        )
        .execute(pool)
        .await
        .unwrap();
        let (_, f, _) = reload_all(&db).await;
        assert_eq!(f[0].entry_count, 3, "entry_content INSERT makes item live in FeedRepo::list");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "UPDATE entry_content SET content_html = '<p>updated</p>' WHERE entry_id = 'ec-only-1'",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = reload_all(&db).await;
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM entry_content WHERE entry_id = 'ec-only-1'")
            .execute(pool)
            .await
            .unwrap();
        let (_, f, _) = reload_all(&db).await;
        assert_eq!(
            f[0].entry_count, 2,
            "entry_content DELETE removes ec-only item from FeedRepo::list"
        );
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 10. `collection_entries` INSERT & DELETE for feed, tag, AND want!
        sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
            .bind(&feed_a.id)
            .bind(&item_2.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 1);
        assert_eq!(f[0].entry_count, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        let manual_url = Url::parse("https://cache-tag.example.com/essay").unwrap();
        let (manual_item, created_tags) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &manual_url,
                title: "Tagged Essay",
                summary: None,
                content_html: Some("<p>body</p>"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &["systems".to_owned()],
                found_in: None,
            })
            .await
            .unwrap();
        let tag_id = created_tags[0].id.clone();
        let (_, _, t) = reload_all(&db).await;
        assert_eq!(t.len(), 1);
        assert_eq!(t[0].unread_count, 1);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
            .bind(&tag_id)
            .bind(&manual_item.id)
            .execute(pool)
            .await
            .unwrap();
        let (_, _, t) = reload_all(&db).await;
        assert_eq!(t[0].unread_count, 0);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        db.tags().add_to_item(&manual_item.id, &tag_id).await.unwrap();
        sqlx::query(
            "UPDATE entry_state SET read_at = '2026-03-05T00:00:00+00:00' WHERE entry_id = ?",
        )
        .bind(&manual_item.id)
        .execute(pool)
        .await
        .unwrap();
        let (_, _, t) = reload_all(&db).await;
        assert_eq!(t[0].unread_count, 1, "read manual item still in want:read counts as unread");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query(
            "DELETE FROM collection_entries
             WHERE entry_id = ?
               AND collection_id IN (SELECT collection_id FROM collection_specs WHERE collection_role = 'want')",
        )
        .bind(&manual_item.id)
        .execute(pool)
        .await
        .unwrap();
        let (_, _, t) = reload_all(&db).await;
        assert_eq!(t[0].unread_count, 0, "want DELETE immediately updates tag unread_count");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        let red = HexColor::parse("#ff0000").unwrap();
        sqlx::query("UPDATE collection_specs SET color = ? WHERE collection_id = ?")
            .bind(&red)
            .bind(&tag_id)
            .execute(pool)
            .await
            .unwrap();
        let (_, _, t) = reload_all(&db).await;
        assert_eq!(t[0].color.as_ref(), Some(&red));
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        sqlx::query("DELETE FROM collection_specs WHERE collection_id = ?")
            .bind(&tag_id)
            .execute(pool)
            .await
            .unwrap();
        let (_, _, t) = reload_all(&db).await;
        assert!(t.is_empty(), "collection_specs DELETE immediately removes tag from TagRepo::list");
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 11. `entries` DELETE (raw SQL).
        sqlx::query("DELETE FROM entries WHERE id = ?")
            .bind(&item_1.id)
            .execute(pool)
            .await
            .unwrap();
        let (u, f, _) = reload_all(&db).await;
        assert_eq!(u, 0);
        assert_eq!(f[0].entry_count, 0);
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 12. `feed_sources` DELETE (raw SQL).
        sqlx::query("DELETE FROM feed_sources WHERE collection_id = ?")
            .bind(&feed_a.id)
            .execute(pool)
            .await
            .unwrap();
        let (_, f, _) = reload_all(&db).await;
        assert!(f.is_empty());
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // 13. `sync_clock.restore_epoch` increment.
        sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
            .execute(pool)
            .await
            .unwrap();
        let _ = reload_all(&db).await;
        check_all_invalidated(
            &db,
            &mut expected_unread_misses,
            &mut expected_feeds_misses,
            &mut expected_tags_misses,
        );

        // Verify a non-mutating warm read hits all 3 caches with zero new misses.
        let _ = reload_all(&db).await;
        assert_eq!(db.read_caches().unread_count.stats().1, expected_unread_misses);
        assert_eq!(db.read_caches().feeds_all.stats().1, expected_feeds_misses);
        assert_eq!(db.read_caches().tags_all.stats().1, expected_tags_misses);
    }

    #[tokio::test]
    async fn isolated_trigger_invalidations_cover_telemetry_has_updates_collection_specs_and_pk_updates()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let pool = db.pool();

        let feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://iso-pod.example.com/rss").unwrap(),
                CreateFeedParams {
                    title: Some("Iso Pod"),
                    poll_interval: 30,
                    show_in_inbox: Some(true),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let ep1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Ep 1",
                url: &Url::parse("https://iso-pod.example.com/ep1").unwrap(),
                author: None,
                published_at: Some(ts("2026-06-01T10:00:00+00:00")),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let ep2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Ep 2",
                url: &Url::parse("https://iso-pod.example.com/ep2").unwrap(),
                author: None,
                published_at: Some(ts("2026-06-02T10:00:00+00:00")),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('iso-target-3', 'podcast_episode', 'Ep 3')",
        )
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('iso-target-4', 'article', 'Article 4')",
        )
        .execute(pool)
        .await
        .unwrap();

        // Warm caches.
        let _ = db.feeds().list().await.unwrap();
        let _ = db.items().count_unread().await.unwrap();
        let _ = db.tags().list().await.unwrap();

        // 1. Telemetry-only `feed_sources` updates (`last_polled_at` alone, then `last_error` alone).
        let feed_misses = db.read_caches().feeds_all.stats().1;
        sqlx::query(
            "UPDATE feed_sources SET last_polled_at = '2026-06-03T00:00:00+00:00' WHERE collection_id = ?",
        )
        .bind(&feed.id)
        .execute(pool)
        .await
        .unwrap();
        let feeds = db.feeds().list().await.unwrap();
        assert_eq!(feeds[0].last_polled, Some(ts("2026-06-03T00:00:00+00:00")));
        assert_eq!(db.read_caches().feeds_all.stats().1, feed_misses + 1);

        let feed_misses = db.read_caches().feeds_all.stats().1;
        sqlx::query(
            "UPDATE feed_sources SET last_error = 'isolated timeout' WHERE collection_id = ?",
        )
        .bind(&feed.id)
        .execute(pool)
        .await
        .unwrap();
        let feeds = db.feeds().list().await.unwrap();
        assert_eq!(feeds[0].last_error.as_deref(), Some("isolated timeout"));
        assert_eq!(db.read_caches().feeds_all.stats().1, feed_misses + 1);

        // 2. Isolated `UPDATE rebroadcast_links SET has_updates = 1`:
        //    Dismissing `ep1` (orig) propagates to `ep2` (reb) when `has_updates = 0`, then
        //    flipping `has_updates = 1` alone restores `ep2` to unread!
        sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
            .bind(&ep1.id)
            .execute(pool)
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO rebroadcast_links (original_entry_id, rebroadcast_entry_id, status, origin, has_updates)
             VALUES (?, ?, 'linked', 'manual', 0)",
        )
        .bind(&ep1.id)
        .bind(&ep2.id)
        .execute(pool)
        .await
        .unwrap();
        assert_eq!(db.items().count_unread().await.unwrap(), 0);
        let unread_misses = db.read_caches().unread_count.stats().1;

        sqlx::query(
            "UPDATE rebroadcast_links SET has_updates = 1 WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&ep1.id)
        .bind(&ep2.id)
        .execute(pool)
        .await
        .unwrap();
        assert_eq!(db.items().count_unread().await.unwrap(), 1);
        assert_eq!(db.read_caches().unread_count.stats().1, unread_misses + 1);

        // 3. Raw `INSERT INTO collection_specs`:
        //    (a) `tag` row (bumps `current_seq`)
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('raw-tag-1', 'collection', 'Raw Tag')",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = db.tags().list().await.unwrap();
        let tag_misses = db.read_caches().tags_all.stats().1;
        let k_before_tag_spec = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES ('raw-tag-1', 'tag:raw-tag', 'tag')",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_after_tag_spec = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after_tag_spec.current_seq, k_before_tag_spec.current_seq + 1);
        let tags = db.tags().list().await.unwrap();
        assert!(tags.iter().any(|t| t.id == "raw-tag-1"));
        assert_eq!(db.read_caches().tags_all.stats().1, tag_misses + 1);

        //    (b) `rule_json IS NOT NULL` row (bumps `read_cache_version` via `collection_specs_read_cache_ai`)
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('raw-dyn-1', 'collection', 'Raw Dyn')",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = db.tags().list().await.unwrap();
        let tag_misses = db.read_caches().tags_all.stats().1;
        let k_before_dyn = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
             VALUES ('raw-dyn-1', 'raw-dyn-1', 'list', '{\"kind\":\"article\"}')",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_after_dyn = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after_dyn.read_cache_version, k_before_dyn.read_cache_version + 1);
        assert_eq!(k_after_dyn.current_seq, k_before_dyn.current_seq);
        let _ = db.tags().list().await.unwrap();
        assert_eq!(db.read_caches().tags_all.stats().1, tag_misses + 1);

        //    (c) `collection_role = 'system'` row (bumps `read_cache_version` via `collection_specs_read_cache_ai`)
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('raw-sys-1', 'collection', 'Raw Sys')",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = db.tags().list().await.unwrap();
        let tag_misses = db.read_caches().tags_all.stats().1;
        let k_before_sys = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES ('raw-sys-1', 'system:raw-sys-1', 'system')",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_after_sys = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after_sys.read_cache_version, k_before_sys.read_cache_version + 1);
        assert_eq!(k_after_sys.current_seq, k_before_sys.current_seq);
        let _ = db.tags().list().await.unwrap();
        assert_eq!(db.read_caches().tags_all.stats().1, tag_misses + 1);

        // 4. All 4 PK-only UPDATE triggers (`entry_state`, `entry_content`, `entry_links`, `rebroadcast_links`):
        //    (a) `entry_state_pk_read_cache_au`
        let _ = db.items().count_unread().await.unwrap();
        let unread_misses = db.read_caches().unread_count.stats().1;
        let k_before = read_clock_key_pool(pool).await.unwrap();
        sqlx::query("UPDATE entry_state SET entry_id = 'iso-target-3' WHERE entry_id = ?")
            .bind(&ep2.id)
            .execute(pool)
            .await
            .unwrap();
        let k_after = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after.read_cache_version, k_before.read_cache_version + 1);
        assert_eq!(k_after.current_seq, k_before.current_seq);
        let _ = db.items().count_unread().await.unwrap();
        assert_eq!(db.read_caches().unread_count.stats().1, unread_misses + 1);

        //    (b) `entry_content_pk_read_cache_au`
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES ('iso-target-3', '<p>body</p>', 'audio')",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = db.feeds().list().await.unwrap();
        let feed_misses = db.read_caches().feeds_all.stats().1;
        let k_before = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "UPDATE entry_content SET entry_id = 'iso-target-4' WHERE entry_id = 'iso-target-3'",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_after = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after.read_cache_version, k_before.read_cache_version + 1);
        assert_eq!(k_after.current_seq, k_before.current_seq);
        let _ = db.feeds().list().await.unwrap();
        assert_eq!(db.read_caches().feeds_all.stats().1, feed_misses + 1);

        //    (c) `entry_links_pk_read_cache_au`
        sqlx::query(
            "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin)
             VALUES ('iso-target-3', 'iso-target-4', 'linked', 'manual')",
        )
        .execute(pool)
        .await
        .unwrap();
        let _ = db.items().count_unread().await.unwrap();
        let unread_misses = db.read_caches().unread_count.stats().1;
        let k_before = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "INSERT INTO entries (id, kind, title) VALUES ('iso-target-5', 'article', 'Article 5')",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_mid = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "UPDATE entry_links SET entry_b_id = 'iso-target-5'
             WHERE entry_a_id = 'iso-target-3' AND entry_b_id = 'iso-target-4'",
        )
        .execute(pool)
        .await
        .unwrap();
        let k_after = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after.read_cache_version, k_mid.read_cache_version + 1);
        assert!(k_after.is_strictly_newer_than(k_before));
        let _ = db.items().count_unread().await.unwrap();
        assert_eq!(db.read_caches().unread_count.stats().1, unread_misses + 1);

        //    (d) `rebroadcast_links_pk_read_cache_au`
        let _ = db.items().count_unread().await.unwrap();
        let unread_misses = db.read_caches().unread_count.stats().1;
        let k_before = read_clock_key_pool(pool).await.unwrap();
        sqlx::query(
            "UPDATE rebroadcast_links SET rebroadcast_entry_id = 'iso-target-3'
             WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
        )
        .bind(&ep1.id)
        .bind(&ep2.id)
        .execute(pool)
        .await
        .unwrap();
        let k_after = read_clock_key_pool(pool).await.unwrap();
        assert_eq!(k_after.read_cache_version, k_before.read_cache_version + 1);
        assert_eq!(k_after.current_seq, k_before.current_seq);
        let _ = db.items().count_unread().await.unwrap();
        assert_eq!(db.read_caches().unread_count.stats().1, unread_misses + 1);
    }

    async fn wait_for_in_flight_waiters<T: Send + Sync + 'static>(
        cache: &ClockedReadCache<T>,
        expected_waiters: usize,
    ) {
        // Leader holds 1 `Arc<Notify>` in `CacheState.in_flight` + 1 in `InFlightGuard` (= 2);
        // each queued waiter holds 1 `Arc<Notify>` inside its `OwnedNotified`.
        let target_strong = 2 + expected_waiters;
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let count = {
                    let guard = cache.state.lock().unwrap();
                    guard.in_flight.as_ref().map_or(0, Arc::strong_count)
                };
                if count >= target_strong {
                    return;
                }
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("timed out waiting for coalesced waiters to register on in_flight Notify");
    }

    #[tokio::test]
    async fn single_flight_coalesces_concurrent_misses_to_single_loader_call() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("single-flight.db")).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let loader_calls = Arc::new(AtomicUsize::new(0));
        let (started_tx, started_rx) = tokio::sync::watch::channel(false);
        let (release_tx, release_rx) = tokio::sync::watch::channel(false);

        let mut handles = Vec::new();
        for idx in 0..8usize {
            let pool = db.pool().clone();
            let cache = cache.clone();
            let loader_calls = Arc::clone(&loader_calls);
            let started_tx = started_tx.clone();
            let mut started_rx = started_rx.clone();
            let mut release_rx = release_rx.clone();
            handles.push(tokio::spawn(async move {
                // Let task 0 enter the loader first, then release tasks 1..8 concurrently.
                if idx > 0 {
                    let _ = started_rx.wait_for(|&v| v).await;
                }
                cache
                    .get_or_load::<DbError, _>(&pool, |_conn| {
                        let calls = Arc::clone(&loader_calls);
                        Box::pin(async move {
                            calls.fetch_add(1, Ordering::SeqCst);
                            started_tx.send_replace(true);
                            let _ = release_rx.wait_for(|&v| v).await;
                            Ok(777)
                        })
                    })
                    .await
                    .unwrap()
            }));
        }

        // Wait until the leader is inside `loader` AND all 7 waiters are queued on `Notify`.
        let mut started_wait = started_rx;
        let _ = started_wait.wait_for(|&v| v).await;
        wait_for_in_flight_waiters(&cache, 7).await;
        release_tx.send_replace(true);

        for handle in handles {
            let val = tokio::time::timeout(Duration::from_secs(5), handle)
                .await
                .expect("coalesced caller must not hang")
                .unwrap();
            assert_eq!(*val, 777);
        }
        assert_eq!(loader_calls.load(Ordering::SeqCst), 1, "loader must execute exactly once");
        assert_eq!(cache.stats(), (7, 1));
    }

    #[tokio::test]
    async fn concurrent_key_bump_never_serves_stale_snapshot_to_newer_caller() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("key-bump.db")).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let loader_calls = Arc::new(AtomicUsize::new(0));
        let (entered_tx, mut entered_rx) = tokio::sync::watch::channel(false);
        let (release_tx, mut release_rx) = tokio::sync::watch::channel(false);

        // Leader A opens its `ReadTx` at `K10` and pauses inside `loader`.
        let pool_a = db.pool().clone();
        let cache_a = cache.clone();
        let calls_a = Arc::clone(&loader_calls);
        let handle_a = tokio::spawn(async move {
            cache_a
                .get_or_load::<DbError, _>(&pool_a, |conn| {
                    let calls = Arc::clone(&calls_a);
                    Box::pin(async move {
                        calls.fetch_add(1, Ordering::SeqCst);
                        entered_tx.send_replace(true);
                        let _ = release_rx.wait_for(|&v| v).await;
                        let snap = read_clock_key(conn).await?;
                        Ok(snap.current_seq)
                    })
                })
                .await
                .unwrap()
        });

        let _ = entered_rx.wait_for(|&v| v).await;
        let key_before = read_clock_key_pool(db.pool()).await.unwrap();

        // Advance `sync_clock` to `K11` while Leader A is still in flight.
        sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('bump-1', 'article', 'Bump 1')")
            .execute(db.pool())
            .await
            .unwrap();
        let key_after = read_clock_key_pool(db.pool()).await.unwrap();
        assert!(key_after.is_strictly_newer_than(key_before));

        // Caller B arrives at `min_key = K11` and queues behind Leader A (strict single-flight).
        let pool_b = db.pool().clone();
        let cache_b = cache.clone();
        let calls_b = Arc::clone(&loader_calls);
        let handle_b = tokio::spawn(async move {
            cache_b
                .get_or_load::<DbError, _>(&pool_b, |conn| {
                    let calls = Arc::clone(&calls_b);
                    Box::pin(async move {
                        calls.fetch_add(1, Ordering::SeqCst);
                        let snap = read_clock_key(conn).await?;
                        Ok(snap.current_seq)
                    })
                })
                .await
                .unwrap()
        });

        wait_for_in_flight_waiters(&cache, 1).await;
        assert_eq!(
            loader_calls.load(Ordering::SeqCst),
            1,
            "strict single-flight must not run a concurrent second loader"
        );

        release_tx.send_replace(true);

        let val_a = tokio::time::timeout(Duration::from_secs(5), handle_a).await.unwrap().unwrap();
        let val_b = tokio::time::timeout(Duration::from_secs(5), handle_b).await.unwrap().unwrap();
        assert_eq!(*val_a, key_before.current_seq);
        assert_eq!(*val_b, key_after.current_seq, "Caller B at K11 must NEVER receive stale K10");
        assert_eq!(loader_calls.load(Ordering::SeqCst), 2);

        // Cache now holds `(K11, v11)` and rejects any stale write from `K10`.
        cache.put_for_test(key_before, -1);
        let (stored_key, stored_val) = {
            let guard = cache.state.lock().unwrap();
            let (k, v) = guard.cached.as_ref().unwrap();
            let pair = (*k, **v);
            drop(guard);
            pair
        };
        assert_eq!(stored_key, key_after);
        assert_eq!(stored_val, key_after.current_seq);
    }

    #[tokio::test]
    async fn wal_read_tx_snapshot_atomicity_stamps_pre_write_clock_and_next_read_sees_post_write() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("wal-snapshot-atomicity.db")).await.unwrap();
        let feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://wal-snap.example.com/rss").unwrap(),
                Some("WAL Snap"),
                None,
            )
            .await
            .unwrap();
        let _item_1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Item 1",
                url: &Url::parse("https://wal-snap.example.com/1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        let key_k10 = read_clock_key_pool(db.pool()).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let (entered_tx, mut entered_rx) = tokio::sync::watch::channel(false);
        let (resume_tx, mut resume_rx) = tokio::sync::watch::channel(false);

        // Leader enters `loader` AFTER `ReadTx` already executed `read_clock_key(tx.conn())`
        // (pinning the SQLite WAL read snapshot at `K10`), then pauses before running `count_unread`.
        let leader_pool = db.pool().clone();
        let leader_cache = cache.clone();
        let leader_handle = tokio::spawn(async move {
            leader_cache
                .get_or_load::<DbError, _>(&leader_pool, |conn| {
                    Box::pin(async move {
                        entered_tx.send_replace(true);
                        let _ = resume_rx.wait_for(|&v| v).await;
                        ItemRepo::<'static>::count_unread_in_tx(conn).await
                    })
                })
                .await
                .unwrap()
        });

        let _ = entered_rx.wait_for(|&v| v).await;

        // Commit a concurrent `WriteTx` adding a 2nd unread item at `K11` while Leader holds `K10`.
        let _item_2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Item 2",
                url: &Url::parse("https://wal-snap.example.com/2").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let key_k11 = read_clock_key_pool(db.pool()).await.unwrap();
        assert!(key_k11.is_strictly_newer_than(key_k10));

        // Resume Leader: its `ReadTx` snapshot MUST observe pre-write count `1` and stamp `K10`.
        resume_tx.send_replace(true);
        let leader_count =
            tokio::time::timeout(Duration::from_secs(5), leader_handle).await.unwrap().unwrap();
        assert_eq!(*leader_count, 1);

        let (stamped_key, stamped_val) = {
            let guard = cache.state.lock().unwrap();
            let (k, v) = guard.cached.as_ref().unwrap();
            let pair = (*k, **v);
            drop(guard);
            pair
        };
        assert_eq!(stamped_key, key_k10, "cache must stamp exact WAL snapshot clock K10, not K11");
        assert_eq!(stamped_val, 1);

        // Next call reads `min_key = K11`, sees `K10` is stale, reloads at `K11`, and returns `2`!
        let next_count = cache
            .get_or_load(db.pool(), |conn| Box::pin(ItemRepo::<'static>::count_unread_in_tx(conn)))
            .await
            .unwrap();
        assert_eq!(*next_count, 2);
        assert_eq!(cache.stats(), (0, 2));
    }

    #[tokio::test]
    async fn leader_cancellation_mid_flight_wakes_waiter_cleanly_without_deadlock() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("leader-cancel.db")).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let loader_calls = Arc::new(AtomicUsize::new(0));
        let (entered_tx, mut entered_rx) = tokio::sync::watch::channel(false);

        let leader_pool = db.pool().clone();
        let leader_cache = cache.clone();
        let first_task_calls = Arc::clone(&loader_calls);
        let leader_handle = tokio::spawn(async move {
            let _ = leader_cache
                .get_or_load::<DbError, _>(&leader_pool, |_conn| {
                    let calls = Arc::clone(&first_task_calls);
                    Box::pin(async move {
                        calls.fetch_add(1, Ordering::SeqCst);
                        entered_tx.send_replace(true);
                        // Park forever until aborted mid-flight!
                        std::future::pending::<()>().await;
                        Ok(1)
                    })
                })
                .await;
        });

        let _ = entered_rx.wait_for(|&v| v).await;

        let waiter_pool = db.pool().clone();
        let waiter_cache = cache.clone();
        let waiter_calls = Arc::clone(&loader_calls);
        let waiter_handle = tokio::spawn(async move {
            waiter_cache
                .get_or_load::<DbError, _>(&waiter_pool, |_conn| {
                    let calls = Arc::clone(&waiter_calls);
                    Box::pin(async move {
                        calls.fetch_add(1, Ordering::SeqCst);
                        Ok(999)
                    })
                })
                .await
                .unwrap()
        });

        wait_for_in_flight_waiters(&cache, 1).await;
        assert_eq!(loader_calls.load(Ordering::SeqCst), 1);

        // Cancel/abort the leader mid-flight! `InFlightGuard::drop` MUST clear `in_flight`
        // and call `notify_waiters()` so the waiter wakes up and completes cleanly.
        leader_handle.abort();
        let _ = leader_handle.await;

        let result = tokio::time::timeout(Duration::from_secs(5), waiter_handle)
            .await
            .expect("waiter must wake promptly after leader cancellation")
            .unwrap();
        assert_eq!(*result, 999);
        assert_eq!(loader_calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn leader_panic_unwind_wakes_waiter_and_leaves_cache_usable() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("leader-panic.db")).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let (entered_tx, mut entered_rx) = tokio::sync::watch::channel(false);
        let (panic_tx, mut panic_rx) = tokio::sync::watch::channel(false);

        let leader_pool = db.pool().clone();
        let leader_cache = cache.clone();
        let leader_handle = tokio::spawn(async move {
            let _ = leader_cache
                .get_or_load::<DbError, _>(&leader_pool, |_conn| {
                    Box::pin(async move {
                        entered_tx.send_replace(true);
                        let _ = panic_rx.wait_for(|&v| v).await;
                        panic!("synthetic loader panic during unwind test");
                    })
                })
                .await;
        });

        let _ = entered_rx.wait_for(|&v| v).await;

        let waiter_pool = db.pool().clone();
        let waiter_cache = cache.clone();
        let waiter_handle = tokio::spawn(async move {
            waiter_cache
                .get_or_load::<DbError, _>(&waiter_pool, |_conn| Box::pin(async { Ok(4321) }))
                .await
                .unwrap()
        });

        wait_for_in_flight_waiters(&cache, 1).await;
        panic_tx.send_replace(true);

        let join_err = leader_handle.await.expect_err("leader task must panic");
        assert!(join_err.is_panic());

        let waiter_val = tokio::time::timeout(Duration::from_secs(5), waiter_handle)
            .await
            .expect("waiter must wake promptly after leader panic")
            .unwrap();
        assert_eq!(*waiter_val, 4321);

        // Cache mutex must remain unpoisoned and serve warm hits cleanly.
        let warm_val = cache
            .get_or_load::<DbError, _>(db.pool(), |_conn| {
                Box::pin(async { panic!("warm hit must not invoke loader") })
            })
            .await
            .unwrap();
        assert_eq!(*warm_val, 4321);
        assert_eq!(cache.stats(), (1, 2));
    }

    #[tokio::test]
    async fn leader_error_wakes_waiter_to_retry_and_succeed() {
        let dir = TempDir::new().unwrap();
        let db = Db::connect(dir.path().join("leader-err.db")).await.unwrap();
        let cache = ClockedReadCache::<i64>::default();
        let (entered_tx, mut entered_rx) = tokio::sync::watch::channel(false);
        let (fail_tx, mut fail_rx) = tokio::sync::watch::channel(false);

        let leader_pool = db.pool().clone();
        let leader_cache = cache.clone();
        let leader_handle = tokio::spawn(async move {
            leader_cache
                .get_or_load::<DbError, _>(&leader_pool, |_conn| {
                    Box::pin(async move {
                        entered_tx.send_replace(true);
                        let _ = fail_rx.wait_for(|&v| v).await;
                        Err(DbError::Internal("synthetic leader error".to_owned()))
                    })
                })
                .await
        });

        let _ = entered_rx.wait_for(|&v| v).await;

        let waiter_pool = db.pool().clone();
        let waiter_cache = cache.clone();
        let waiter_handle = tokio::spawn(async move {
            waiter_cache
                .get_or_load::<DbError, _>(&waiter_pool, |_conn| Box::pin(async { Ok(1234) }))
                .await
                .unwrap()
        });

        wait_for_in_flight_waiters(&cache, 1).await;
        fail_tx.send_replace(true);

        assert!(leader_handle.await.unwrap().is_err());
        let waiter_val = tokio::time::timeout(Duration::from_secs(5), waiter_handle)
            .await
            .expect("waiter must wake after leader Err")
            .unwrap();
        assert_eq!(*waiter_val, 1234);
    }
}
