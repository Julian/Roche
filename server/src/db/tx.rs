use std::{sync::Arc, time::Duration};

use roche_core::{
    hlc::{HlcClock, HlcTimestamp},
    hrw::SERVER_PEER_ID,
};
use sqlx::{Sqlite, SqliteConnection, SqlitePool, Transaction};
use tokio::sync::Semaphore;

/// RAII permit returned by [`WriteLock::acquire`]; releases its semaphore slot on drop.
///
/// Uses `OwnedSemaphorePermit::forget()` + `add_permits(1)` rather than storing
/// `OwnedSemaphorePermit` directly because `OwnedSemaphorePermit` carries
/// `#[clippy::has_significant_drop]`, which triggers false-positive
/// `clippy::significant_drop_tightening` errors on callers of by-value `WriteTx::commit(self)`.
pub struct WritePermit {
    sem: Arc<Semaphore>,
}

impl Drop for WritePermit {
    fn drop(&mut self) {
        self.sem.add_permits(1);
    }
}

/// Fair FIFO in-process writer gate backed by a 1-permit Tokio [`Semaphore`].
///
/// Writers acquire this gate *before* borrowing a connection from SQLite's pool so queued writers
/// never pin multiple pool connections inside `busy_timeout` sleeps and starve concurrent reads.
#[derive(Debug, Clone)]
pub struct WriteLock(Arc<Semaphore>);

impl WriteLock {
    #[must_use]
    pub(crate) fn new() -> Self {
        Self(Arc::new(Semaphore::new(1)))
    }

    pub(crate) async fn acquire(&self) -> std::result::Result<WritePermit, sqlx::Error> {
        Arc::clone(&self.0).acquire_owned().await.map_err(|_| sqlx::Error::PoolClosed)?.forget();
        Ok(WritePermit { sem: Arc::clone(&self.0) })
    }
}

/// Serialized SQLite write transaction (`BEGIN IMMEDIATE`) that owns a lazy causal [`HlcClock`]
/// synchronized with `sync_clock.last_hlc` once per commit.
///
/// Acquires [`WriteLock`] *before* checking out a connection from the pool so concurrent writers
/// never pin multiple pool connections inside SQLite's `busy_timeout` sleep loop and starve
/// concurrent read requests.
///
/// All local writes and peer-sync merges run through `WriteTx` so every HLC-tracked row uses one
/// causally monotonic clock across threads, connections, and restarts.
pub struct WriteTx<'a> {
    // Field declaration order matters: Rust drops fields top-to-bottom, so on an uncommitted drop
    // `tx` initiates rollback on its SQLite worker thread before `write_permit` wakes the next
    // writer (any brief overlap while the async rollback completes is absorbed by `busy_timeout`).
    tx: Transaction<'a, Sqlite>,
    write_permit: WritePermit,
    clock: Option<HlcClock>,
    clock_dirty: bool,
}

impl<'a> WriteTx<'a> {
    /// Serializes on `write_lock` and then begins a `BEGIN IMMEDIATE` write transaction on `pool`.
    pub(crate) async fn begin(
        pool: &'a SqlitePool,
        write_lock: &WriteLock,
    ) -> std::result::Result<Self, sqlx::Error> {
        let write_permit = write_lock.acquire().await?;
        let tx = pool.begin_with("BEGIN IMMEDIATE").await?;
        Ok(Self { tx, write_permit, clock: None, clock_dirty: false })
    }

    /// Attempts to serialize on `write_lock` within `lock_timeout` and then begins a
    /// `BEGIN IMMEDIATE` write transaction on `pool`, returning `Ok(None)` if the lock remains
    /// busy past `lock_timeout`.
    pub(crate) async fn try_begin_with_timeout(
        pool: &'a SqlitePool,
        write_lock: &WriteLock,
        lock_timeout: Duration,
    ) -> std::result::Result<Option<Self>, sqlx::Error> {
        let Ok(permit_res) = tokio::time::timeout(lock_timeout, write_lock.acquire()).await else {
            return Ok(None);
        };
        let write_permit = permit_res?;
        let tx = pool.begin_with("BEGIN IMMEDIATE").await?;
        Ok(Some(Self { tx, write_permit, clock: None, clock_dirty: false }))
    }

    /// Exposes the underlying SQLite connection for direct queries inside this transaction.
    #[inline]
    pub(crate) fn conn(&mut self) -> &mut SqliteConnection {
        &mut self.tx
    }

    async fn ensure_clock(&mut self) -> std::result::Result<&mut HlcClock, sqlx::Error> {
        if let Some(ref mut clock) = self.clock {
            return Ok(clock);
        }
        let stored_hlc: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(&mut *self.tx)
            .await?;
        let initial = (!stored_hlc.is_empty()).then_some(stored_hlc.as_str());
        Ok(self.clock.insert(HlcClock::new(SERVER_PEER_ID, initial)))
    }

    /// Advances the server HLC clock for a local write at the current wall-clock time.
    pub(crate) async fn next_hlc(&mut self) -> std::result::Result<String, sqlx::Error> {
        let now_ms = crate::util::clock::now_utc().timestamp_millis();
        self.next_hlc_at(now_ms).await
    }

    /// Advances the server HLC clock for a local write at explicit `now_ms`.
    pub(crate) async fn next_hlc_at(
        &mut self,
        now_ms: i64,
    ) -> std::result::Result<String, sqlx::Error> {
        let clock = self.ensure_clock().await?;
        let encoded = clock.tick(now_ms).encode();
        self.clock_dirty = true;
        Ok(encoded)
    }

    /// Witnesses an incoming peer HLC string into this transaction's clock, ensuring subsequent
    /// ticks in this transaction (and after commit) causally dominate `raw`.
    pub(crate) async fn witness_hlc(
        &mut self,
        raw: &str,
        now_ms: i64,
    ) -> std::result::Result<(), sqlx::Error> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Ok(());
        }
        let clock = self.ensure_clock().await?;
        let _ = clock.witness_str(trimmed, now_ms);
        self.clock_dirty = true;
        Ok(())
    }

    /// Persists `sync_clock.last_hlc` (if advanced during this transaction), flushes any queued
    /// `fts_pending` rows into `entries_fts`, and commits atomically.
    pub(crate) async fn commit(mut self) -> std::result::Result<(), sqlx::Error> {
        crate::db::maintenance::flush_fts_pending_in_tx(&mut self.tx).await?;
        self.commit_without_fts_flush().await
    }

    /// Persists `sync_clock.last_hlc` and commits without flushing `fts_pending`.
    ///
    /// Used internally by [`Self::commit`] after an explicit flush and by startup-maintenance
    /// transactions that either already flushed/rebuilt `entries_fts` or must avoid draining
    /// `fts_pending` before `verify_and_heal_fts_index_with_lock` runs.
    pub(crate) async fn commit_without_fts_flush(mut self) -> std::result::Result<(), sqlx::Error> {
        if self.clock_dirty
            && let Some(last_hlc) =
                self.clock.as_ref().and_then(HlcClock::current).map(HlcTimestamp::encode)
        {
            sqlx::query("UPDATE sync_clock SET last_hlc = ? WHERE id = 1")
                .bind(&last_hlc)
                .execute(&mut *self.tx)
                .await?;
        }
        let res = self.tx.commit().await;
        drop(self.write_permit);
        res
    }

    /// Rolls back the write transaction without persisting any HLC clock advance.
    pub(crate) async fn rollback(self) -> std::result::Result<(), sqlx::Error> {
        let res = self.tx.rollback().await;
        drop(self.write_permit);
        res
    }
}

/// Consistent WAL read-snapshot transaction (`BEGIN DEFERRED`) for multi-SELECT reads such as
/// full data exports, entry detail hydration, and catalog list views.
pub struct ReadTx<'a> {
    tx: Transaction<'a, Sqlite>,
}

impl<'a> ReadTx<'a> {
    /// Begins a `BEGIN DEFERRED` read transaction on `pool`.
    pub(crate) async fn begin(pool: &'a SqlitePool) -> std::result::Result<Self, sqlx::Error> {
        let tx = pool.begin().await?;
        Ok(Self { tx })
    }

    /// Exposes the underlying SQLite connection for read queries inside this snapshot.
    #[inline]
    pub(crate) fn conn(&mut self) -> &mut SqliteConnection {
        &mut self.tx
    }

    /// Commits/closes the read snapshot cleanly.
    pub(crate) async fn commit(self) -> std::result::Result<(), sqlx::Error> {
        self.tx.commit().await
    }
}
