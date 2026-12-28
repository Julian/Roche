#[cfg(test)]
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

#[cfg(test)]
mod cross_stack_tests;
mod hrw;
mod merge_in;
mod merge_out;
mod models;
#[cfg(test)]
mod perf_tests;
#[cfg(test)]
mod tests;
mod tombstones;
#[cfg(test)]
mod wire_opt_tests;

#[cfg(test)]
pub use models::{
    MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS, SyncBoardItemStateRecord, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryLinkRecord, SyncEntryState,
    SyncFeedLinkRecord, SyncMembershipRepairPair, SyncRebroadcastCueRecord,
    SyncRebroadcastLinkRecord, SyncResetReason,
};
pub use models::{
    PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem, PreparedSyncEntry,
    SanitizedSyncEntryFields, SyncBoardItemRecord, SyncBoardRecord,
    SyncCollectionMembershipsSnapshot, SyncEntryRecord, SyncFeedSource,
    SyncMembershipRepairRequest, SyncMembershipRepairResponse,
};
use sqlx::SqlitePool;
pub use tombstones::SyncTombstone;

use super::WriteLock;

pub const SERVER_PEER_DEVICE_NAME: &str = "Roche Headless Peer";

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct MembershipDigestCacheKey {
    pub restore_epoch: i64,
    pub memberships_version: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CachedMembershipDigest {
    Hit(Option<String>),
    Miss,
}

type DigestCacheSlot = Option<(MembershipDigestCacheKey, Option<String>)>;

#[derive(Debug, Default, Clone)]
pub struct MembershipDigestCache {
    inner: Arc<Mutex<DigestCacheSlot>>,
    #[cfg(test)]
    hits: Arc<AtomicU64>,
    #[cfg(test)]
    misses: Arc<AtomicU64>,
}

impl MembershipDigestCache {
    pub fn get(&self, key: MembershipDigestCacheKey) -> CachedMembershipDigest {
        let cached = {
            let guard = self.inner.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            match guard.as_ref() {
                Some((cached_key, digest)) if *cached_key == key => {
                    CachedMembershipDigest::Hit(digest.clone())
                }
                _ => CachedMembershipDigest::Miss,
            }
        };
        #[cfg(test)]
        if matches!(cached, CachedMembershipDigest::Hit(_)) {
            self.hits.fetch_add(1, Ordering::Relaxed);
        } else {
            self.misses.fetch_add(1, Ordering::Relaxed);
        }
        cached
    }

    pub(crate) fn put(&self, key: MembershipDigestCacheKey, digest: Option<String>) {
        let mut guard = self.inner.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let should_store = match guard.as_ref() {
            Some((existing_key, _)) => key >= *existing_key,
            None => true,
        };
        if should_store {
            *guard = Some((key, digest));
        }
        drop(guard);
    }

    #[cfg(test)]
    pub(crate) fn stats(&self) -> (u64, u64) {
        (self.hits.load(Ordering::Relaxed), self.misses.load(Ordering::Relaxed))
    }
}

pub struct SyncRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
    pub(crate) memberships_digest_cache: &'a MembershipDigestCache,
}

impl<'a> SyncRepo<'a> {
    #[must_use]
    pub(crate) const fn new(
        pool: &'a SqlitePool,
        write_lock: &'a WriteLock,
        memberships_digest_cache: &'a MembershipDigestCache,
    ) -> Self {
        Self { pool, write_lock, memberships_digest_cache }
    }
}
