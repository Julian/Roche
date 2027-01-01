mod models;
mod mutations;
mod queries;
mod snapshot;
#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests;

use sqlx::SqlitePool;

pub use models::{
    Board, BoardItem, BoardItemState, BoardItemView, BoardPollBatch, BoardPollCandidate,
    BoardPromoteAction, BoardPromoteContent, LiveBoardDiscussion,
};
pub use snapshot::BoardItemInsertRow;

use super::WriteLock;

pub struct BoardRepo<'a> {
    pub(crate) pool: &'a SqlitePool,
    pub(crate) write_lock: &'a WriteLock,
}

impl<'a> BoardRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }
}
