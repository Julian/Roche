mod activity;
#[cfg(test)]
mod cross_stack_tests;
mod hrw;
mod merge_in;
mod merge_out;
mod models;
#[cfg(test)]
mod tests;

pub use activity::SyncTombstone;
use chrono::{DateTime, Utc};
pub use models::{
    PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem, PreparedSyncEntry,
    SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
    SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryRecord, SyncEntryState, SyncFeedSource,
};
use sqlx::SqlitePool;

use super::WriteLock;

pub struct SyncRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

impl<'a> SyncRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    /// Returns the current UTC timestamp truncated to milliseconds (`YYYY-MM-DDTHH:MM:SS.sss+00:00`).
    #[must_use]
    pub fn now_utc() -> DateTime<Utc> {
        crate::util::clock::now_utc()
    }
}
