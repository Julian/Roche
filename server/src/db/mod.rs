use std::{path::Path, str::FromStr, time::Duration};

use anyhow::Result;
use sqlx::sqlite::{
    SqliteConnectOptions, SqliteJournalMode, SqlitePool, SqlitePoolOptions, SqliteSynchronous,
};

mod audio_queue;
mod auth;
mod boards;
mod catalog;
pub(crate) mod entries_core;
mod error;
mod feeds;
mod items;
mod maintenance;
mod media;
pub(crate) mod query_util;
mod sync;
mod tags;
#[cfg(test)]
mod tests;
mod tv_devices;
pub(crate) mod tx;
mod types;

pub use audio_queue::{
    AudioQueueError, AudioQueueRepo, AudioQueueResponse, AudioQueueResult,
    MAX_AUDIO_QUEUE_REORDER_IDS,
};
pub(crate) use audio_queue::{
    MAX_AUTO_QUEUE_PER_POLL, enqueue_audio_entries_in_tx,
    prune_entry_from_audio_queue_if_older_in_tx, remove_entry_from_audio_queue_in_tx,
};
pub use auth::{AuthRepo, DeviceToken};
pub use boards::{
    Board, BoardItem, BoardItemState, BoardItemView, BoardItemsSlice, BoardPollBatch,
    BoardPollCandidate, BoardPromoteAction, BoardPromoteContent, BoardPromoteOutcome, BoardRepo,
    LiveBoardDiscussion,
};
pub use catalog::{
    ActiveStartedEntry, BatchCollectionInput, BatchCollectionMemberInput, BatchComparisonInput,
    BatchEntryInput, BatchGeneratorInput, BatchLogInput, CatalogBatchInput, CatalogBatchResult,
    CatalogBatchStreamResult, CatalogEntry, CatalogError, CatalogExportSnapshot, CatalogRepo,
    CatalogResult, CollectionGeneratorState, CollectionPageMeta, CollectionRankableIds,
    CollectionRankingInputs, CollectionSummary, ComparedMemberStub, ComparisonRecord,
    ConsumptionLogRow, ConsumptionLogView, DiaryKindFilter, DynamicCollectionRule, EntryDetailView,
    EntryIdentifier, ExportCatalogEntry, ExportCollectionEntry, ExportCollectionGenerator,
    ExportComparison, ExportConsumptionLog, LocalDocDbAppliedItem, LocalDocDbBatch,
    LocalDocDbBatchResult, LocalDocDbInput, ManualWantQueueBatch, PREFERRED_IDENTIFIER_SCHEMES,
    SongDedupApplyCounts, SongDedupApplyPlan, SongDedupIdentifierOp, SongDedupMergeOp,
    SongDedupMetadataOp, SongDedupSnapshot, UpdateEntryInput, UpsertEntryInput, WantQueueSort,
    WantSearchMatch, choose_deterministic_entry_id, derive_manual_collection_slug_and_id,
    external_identifier_label, external_identifier_url, external_identifier_url_for_kind,
    matches_dynamic_collection_rule, normalize_identifier_scheme, normalize_identifier_value,
    parse_dynamic_collection_rule, strip_album_edition_suffix,
};
pub use error::{DbError, DbResult};
pub use feeds::{
    BackfillBatchCounts, BackfillVideoCandidate, Feed, FeedRepo, PollBatch, PollItemCandidate,
};
#[cfg(test)]
pub use items::NewItem;
pub use items::{Item, ItemFilter, ItemPage, ItemRepo, ManualItemInput};
#[cfg(test)]
pub use maintenance::verify_and_heal_fts_index;
pub(crate) use maintenance::{prepare_pre_v010_schema_if_needed, verify_foreign_key_integrity};
pub use media::{Media, MediaRepo, NewMediaSpec};
pub use sync::{
    ABSOLUTE_MAX_BACKOFF_SECS, ActivityEntry, DEFAULT_MAX_BACKOFF_SECS, DEFAULT_ONLINE_PEER_WEIGHT,
    HlcClock, HlcTimestamp, MAX_CONSECUTIVE_FAILURES, MAX_PEER_WEIGHT, MIN_PEER_WEIGHT,
    NetworkTier, PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem,
    PreparedSyncEntry, SERVER_PEER_ID, STARRED_COLLECTION_ID, SyncBoardItemRecord,
    SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
    SyncCollectionMembershipsSnapshot, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryRecord, SyncEntryState, SyncFeedSource,
    SyncRepo, SyncTombstone, THROUGHPUT_EWMA_ALPHA, UP_NEXT_COLLECTION_ID,
    WANT_TO_READ_COLLECTION_ID, WANT_TO_READ_SLUG, WANT_TO_READ_TITLE, board_natural_key,
    canonical_ordering_json, canonicalize_sync_url, collection_entry_natural_key,
    compute_collection_memberships_digest, compute_throughput_weight, deterministic_board_id,
    deterministic_comparison_id, deterministic_consumption_log_id, deterministic_feed_id,
    deterministic_system_collection_id, deterministic_title_entry_id, feed_phase_offset_secs,
    is_protected_system_collection_id, next_phase_slot_at_or_after, next_scheduled_poll_epoch_secs,
    should_peer_poll_feed, target_poll_interval_secs, update_throughput_ewma,
};
pub use tags::{ItemTag, Tag, TagRepo};
pub use tv_devices::{TvDeviceRepo, TvDeviceRow, TvDeviceSummary};
pub(crate) use tx::{DbExportSnapshot, ReadTx, WriteLock, WriteTx};
pub use types::{
    ActivityAction, ActivityEntityType, ArchiveBatchScope, CollectionRole, ConsumptionStatus,
    ContentType, EntryKind, EntryTriageState, FeedType, HexColor, IN_PROGRESS_MIN_PROGRESS,
    InboxState, ItemSortField, ItemStatus, ItemStatusFilter, MediaType, READER_AUTO_READ_THRESHOLD,
    ReadAtPatch, SortOrder,
};

/// Escapes SQLite `LIKE` wildcard characters (`\`, `%`, `_`) for use with `ESCAPE '\'`.
pub(crate) fn escape_like_literal(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for ch in value.chars() {
        if matches!(ch, '\\' | '%' | '_') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

/// Builds a SQLite `LIKE` pattern (for use with `ESCAPE '\'`) matching a JSON-encoded string literal.
pub(crate) fn json_string_like_pattern(value: &str) -> String {
    let json_quoted = serde_json::to_string(value).unwrap_or_else(|_| format!("\"{value}\""));
    format!("%{}%", escape_like_literal(&json_quoted))
}

/// Trims, removes empty names, and JSON-encodes a slice of creator names for `entries.creators_json`.
/// Returns `None` if no non-empty creator names remain.
pub(crate) fn serialize_creators_json(creators: &[String]) -> Option<String> {
    let cleaned: Vec<&str> =
        creators.iter().map(String::as_str).map(str::trim).filter(|s| !s.is_empty()).collect();
    if cleaned.is_empty() {
        return None;
    }
    serde_json::to_string(&cleaned).ok()
}

/// Begins a SQLite write transaction using `BEGIN IMMEDIATE` wrapped in [`WriteTx`] so WAL-mode
/// writers serialize cleanly on `write_lock` before borrowing a pool connection and share a single
/// causal [`HlcClock`].
pub(crate) async fn begin_write<'a>(
    pool: &'a SqlitePool,
    write_lock: &WriteLock,
) -> std::result::Result<WriteTx<'a>, sqlx::Error> {
    WriteTx::begin(pool, write_lock).await
}

/// Begins a SQLite read-snapshot transaction (`BEGIN DEFERRED`) wrapped in [`ReadTx`] so multiple
/// SELECT queries observe a single consistent WAL point-in-time snapshot.
pub(crate) async fn begin_read(pool: &SqlitePool) -> std::result::Result<ReadTx<'_>, sqlx::Error> {
    ReadTx::begin(pool).await
}

#[derive(Debug, Clone)]
pub struct Db {
    pool: SqlitePool,
    write_lock: WriteLock,
}

impl Db {
    #[cfg(test)]
    pub(crate) async fn begin_write(&self) -> std::result::Result<WriteTx<'_>, sqlx::Error> {
        begin_write(&self.pool, &self.write_lock).await
    }

    /// Loads a consistent point-in-time export snapshot of all database tables in one read tx.
    pub(crate) async fn load_export_snapshot(
        &self,
        max_items: usize,
    ) -> DbResult<DbExportSnapshot> {
        let mut tx = begin_read(&self.pool).await?;
        let snap = tx.load_export_snapshot(max_items).await?;
        tx.commit().await?;
        Ok(snap)
    }

    /// Connects to the SQLite database at `database_path` and runs all embedded migrations.
    pub async fn connect(database_path: impl AsRef<Path>) -> Result<Self> {
        let path = database_path.as_ref();
        let is_in_memory =
            path.to_str().is_some_and(|s| s.contains(":memory:") || s.contains("mode=memory"));
        let file_path_for_perms = match path.to_str() {
            Some(":memory:") => None,
            Some(s) if s.starts_with("sqlite:") => None,
            _ => Some(path),
        };
        let base_options = match path.to_str() {
            Some(s) if s.starts_with("sqlite:") => SqliteConnectOptions::from_str(s)?,
            _ => {
                if let Some(file_path) = file_path_for_perms {
                    if let Some(parent) = file_path.parent()
                        && !parent.as_os_str().is_empty()
                    {
                        crate::util::fs_perms::ensure_private_dir(parent).await?;
                    }
                    crate::util::fs_perms::precreate_or_tighten_private_file(file_path).await?;
                }
                SqliteConnectOptions::new().filename(path)
            }
        };

        let mut connect_options = base_options
            .create_if_missing(true)
            .foreign_keys(true)
            .journal_mode(SqliteJournalMode::Wal)
            .synchronous(SqliteSynchronous::Normal)
            .busy_timeout(Duration::from_secs(30));

        if !is_in_memory {
            // Note: `cache_size = -16000` is per SQLite connection (up to 16 connections = 256 MiB
            // worst-case page cache), while `mmap_size` is shared across connections in OS page cache.
            connect_options = connect_options
                .pragma("cache_size", "-16000")
                .pragma("temp_store", "MEMORY")
                .pragma("mmap_size", "268435456")
                .pragma("wal_autocheckpoint", "4000");
        }

        let max_conns = if is_in_memory { 5 } else { 16 };
        let pool = SqlitePoolOptions::new()
            .max_connections(max_conns)
            .connect_with(connect_options)
            .await?;

        prepare_pre_v010_schema_if_needed(&pool).await?;
        sqlx::migrate!("./migrations").run(&pool).await?;
        verify_foreign_key_integrity(&pool).await?;
        if let Some(file_path) = file_path_for_perms {
            tighten_sqlite_sidecar_permissions(file_path).await;
        }

        let db = Self { pool, write_lock: WriteLock::new() };
        db.run_startup_maintenance().await;
        maintenance::verify_and_heal_fts_index_with_lock(&db.pool, &db.write_lock).await?;

        Ok(db)
    }

    #[cfg(test)]
    #[must_use]
    pub const fn pool(&self) -> &SqlitePool {
        &self.pool
    }

    /// Snapshots this SQLite database cleanly into `dest` using SQLite's online `VACUUM INTO`.
    ///
    /// `dest` must not already exist; on Unix its permissions are tightened to `0600`.
    pub async fn vacuum_into(&self, dest: &Path) -> Result<()> {
        vacuum_into_pool(&self.pool, dest).await
    }

    #[must_use]
    pub const fn feeds(&self) -> FeedRepo<'_> {
        FeedRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn boards(&self) -> BoardRepo<'_> {
        BoardRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn items(&self) -> ItemRepo<'_> {
        ItemRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn tags(&self) -> TagRepo<'_> {
        TagRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn catalog(&self) -> CatalogRepo<'_> {
        CatalogRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn media(&self) -> MediaRepo<'_> {
        MediaRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn audio_queue(&self) -> AudioQueueRepo<'_> {
        AudioQueueRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn auth(&self) -> AuthRepo<'_> {
        AuthRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn sync(&self) -> SyncRepo<'_> {
        SyncRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn tv_devices(&self) -> TvDeviceRepo<'_> {
        TvDeviceRepo::new(&self.pool, &self.write_lock)
    }
}

pub(crate) async fn vacuum_into_pool(pool: &SqlitePool, dest: &Path) -> Result<()> {
    let dest_str = dest
        .to_str()
        .ok_or_else(|| anyhow::anyhow!("Backup destination path is not valid UTF-8"))?;
    sqlx::query("VACUUM INTO ?").bind(dest_str).execute(pool).await?;
    crate::util::fs_perms::tighten_private_file_if_exists(dest).await;
    Ok(())
}

pub(crate) async fn tighten_sqlite_sidecar_permissions(db_path: &Path) {
    crate::util::fs_perms::tighten_private_file_if_exists(db_path).await;
    for suffix in ["-wal", "-shm"] {
        let sidecar = crate::util::fs_perms::append_path_suffix(db_path, suffix);
        crate::util::fs_perms::tighten_private_file_if_exists(&sidecar).await;
    }
}
