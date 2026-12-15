#[cfg(test)]
mod cross_stack_tests;
mod hrw;
mod merge_in;
mod merge_out;
mod models;
#[cfg(test)]
mod tests;
mod tombstones;

pub use models::{
    PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem, PreparedSyncEntry,
    SyncBoardItemRecord, SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
    SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryRecord, SyncEntryState, SyncFeedSource,
    SyncResetReason,
};
use sqlx::SqlitePool;
pub use tombstones::SyncTombstone;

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
}
