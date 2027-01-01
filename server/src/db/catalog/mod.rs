use sqlx::SqlitePool;

use super::WriteLock;

mod batch;
mod collections;
mod consumption;
mod entries;
mod familiarity;
mod generators;
mod merge;
mod models;
mod rankings;
mod song_dedup;
#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests;

#[cfg(test)]
pub use collections::derive_manual_collection_slug_and_id;
pub use consumption::{
    SyncedConsumptionLog, prune_entry_from_want_queues_if_older_in_tx,
    remove_from_want_queues_in_tx,
};
pub use entries::{CatalogSearchOptions, UpsertEntryTxOptions};
pub use models::{
    ActiveStartedEntry, BatchCollectionInput, CatalogBatchInput, CatalogBatchResult, CatalogEntry,
    CollectionGeneratorState, CollectionPageMeta, CollectionSummary, ComparedMemberStub,
    ComparisonRecord, ConsumptionLogView, DiaryKindFilter, DiaryQuery, EntryDetailView,
    EntryIdentifier, LocalDocDbBatch, LocalDocDbBatchResult, LocalDocDbInput,
    UnifiedQueueOverviewBatch, UpdateEntryInput, UpsertEntryInput, WantQueueSort, WantSearchMatch,
};
#[cfg(test)]
pub use models::{
    BatchCollectionMemberInput, BatchComparisonInput, BatchEntryInput, BatchGeneratorInput,
    BatchLogInput, ConsumptionLogRow,
};
pub use rankings::{CollectionBandQuery, CollectionSearchFilter, DistinctEntryKinds};
pub use roche_core::identity_norm::{
    normalize_identifier_scheme, normalize_identifier_value, strip_album_edition_suffix,
};
#[cfg(test)]
pub use roche_core::{
    domain::{matches_dynamic_collection_rule, parse_dynamic_collection_rule},
    identity_norm::{PREFERRED_IDENTIFIER_SCHEMES, choose_deterministic_entry_id},
};
pub use song_dedup::{
    SongDedupApplyPlan, SongDedupIdentifierOp, SongDedupMergeOp, SongDedupMetadataOp,
    SongDedupSnapshot,
};

#[derive(Clone, Copy)]
pub struct CatalogRepo<'a> {
    pool: &'a SqlitePool,
    write_lock: &'a WriteLock,
}

impl<'a> CatalogRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }
}
