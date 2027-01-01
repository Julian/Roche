use std::{path::Path, str::FromStr, time::Duration};

use anyhow::Result;
use sqlx::sqlite::{
    SqliteConnectOptions, SqliteJournalMode, SqlitePool, SqlitePoolOptions, SqliteSynchronous,
};

mod antennapod;
mod audio_queue;
mod auth;
mod boards;
mod catalog;
pub mod content_codec;
pub mod entries_core;
mod error;
mod feeds;
mod group_state_cte;
mod items;
mod maintenance;
mod media;
pub mod query_util;
mod read_cache;
mod rebroadcast;
pub mod search_sql;
mod simulcast;
mod sync;
mod tags;
#[cfg(test)]
mod test_template;
#[cfg(test)]
mod tests;
mod tv_devices;
pub mod tx;

pub use crate::domain::{
    ActivityEntityType, CollectionRole, ConsumptionStatus, ContentType, EntryKind,
    EntryTriageState, FeedType, HexColor, IN_PROGRESS_MIN_PROGRESS, InboxState, ItemSortField,
    ItemStatus, ItemStatusFilter, MediaType, READER_AUTO_READ_THRESHOLD, ReadAtPatch, SortOrder,
};
#[cfg(test)]
pub use crate::domain::{ArchiveBatchOptions, ArchiveBatchScope};
pub use antennapod::{
    PreparedAntennaPodEpisode, PreparedAntennaPodImport, apply_antennapod_import,
};
pub use audio_queue::AudioQueueRepo;
#[cfg(test)]
pub use audio_queue::MAX_AUDIO_QUEUE_REORDER_IDS;
pub use audio_queue::{
    MAX_AUTO_QUEUE_PER_POLL, enqueue_audio_entries_in_tx, load_audio_queue_entry_ids_in_conn,
    prune_entry_from_audio_queue_if_older_in_tx, remove_entry_from_audio_queue_in_tx,
    replace_audio_queue_order_in_tx,
};
pub use auth::{AuthRepo, DeviceToken};
pub use boards::{
    Board, BoardItem, BoardItemState, BoardItemView, BoardPollBatch, BoardPollCandidate,
    BoardPromoteAction, BoardPromoteContent, BoardRepo, LiveBoardDiscussion,
};
pub use catalog::CollectionSearchFilter;
pub use catalog::{
    ActiveStartedEntry, BatchCollectionInput, CatalogBatchInput, CatalogBatchResult, CatalogEntry,
    CatalogRepo, CatalogSearchOptions, CollectionGeneratorState, CollectionPageMeta,
    CollectionSummary, ComparedMemberStub, ComparisonRecord, ConsumptionLogView, DiaryKindFilter,
    DiaryQuery, EntryDetailView, EntryIdentifier, LocalDocDbBatch, LocalDocDbBatchResult,
    LocalDocDbInput, SongDedupApplyPlan, SongDedupIdentifierOp, SongDedupMergeOp,
    SongDedupMetadataOp, SongDedupSnapshot, UnifiedQueueOverviewBatch, UpdateEntryInput,
    UpsertEntryInput, WantQueueSort, WantSearchMatch, normalize_identifier_scheme,
    normalize_identifier_value, strip_album_edition_suffix,
};
#[cfg(test)]
pub use catalog::{
    BatchCollectionMemberInput, BatchComparisonInput, BatchEntryInput, BatchGeneratorInput,
    BatchLogInput, ConsumptionLogRow, PREFERRED_IDENTIFIER_SCHEMES, choose_deterministic_entry_id,
    derive_manual_collection_slug_and_id, matches_dynamic_collection_rule,
    parse_dynamic_collection_rule,
};
pub use catalog::{
    CollectionBandQuery, DistinctEntryKinds, SyncedConsumptionLog, UpsertEntryTxOptions,
};
pub use error::{DbError, DbResult};
pub use feeds::{
    BackfillVideoCandidate, CreateFeedParams, Feed, FeedRepo, NewFeedRow, PollBatch,
    PollItemCandidate, UpdateFeedParams,
};
#[cfg(test)]
pub use items::NewItem;
pub use items::SearchTerm;
pub use items::{
    ArchiveBatchOutcome, FoundInTargetResolution, Item, ItemFilter, ItemPage, ItemRepo,
    ItemUrlLookupMatch, MAX_SEARCH_QUERY_CHARS, ManualItemInput, ResolvedFoundInTarget,
    SaveManualItemOutcome, UndoInlineQueueOutcome, set_favorite_membership_in_tx,
};
pub use maintenance::{
    DbCompactReport, PeriodicMaintenanceReport, PodcastCollisionRepairReport,
    collect_storage_stats_read_only, dry_run_podcast_collisions_read_only,
    verify_foreign_key_integrity,
};
#[cfg(test)]
pub use maintenance::{DbStorageStats, flush_fts_pending, verify_and_heal_fts_index};
pub use media::{Media, MediaRepo, NewMediaSpec};
pub use rebroadcast::{
    AutoRebroadcastCueInput, AutoRebroadcastEdgeInput, RebroadcastChainView, RebroadcastLink,
    RebroadcastRepo, RebroadcastScanEntryRow,
};
pub use simulcast::{
    FeedLinkView, LinkCandidateRow, LinkEntriesOutcome, LinkedEntrySummary, ScanEntryRow,
    SimulcastRepo, SplitEntryOutcome, compute_group_progress,
};
#[cfg(test)]
pub use sync::{
    MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS, SyncCollectionEntryRecord,
    SyncCollectionGeneratorRecord, SyncCollectionSpec, SyncComparisonRecord,
    SyncConsumptionLogRecord, SyncEntryContent, SyncEntryLinkRecord, SyncFeedLinkRecord,
    SyncMembershipRepairPair, SyncRebroadcastCueRecord, SyncRebroadcastLinkRecord, SyncTombstone,
};
pub use sync::{
    PeerSyncRequest, PeerSyncResponse, PreparedSyncBoard, PreparedSyncBoardItem, PreparedSyncEntry,
    SERVER_PEER_DEVICE_NAME, SanitizedSyncEntryFields, SyncBoardItemRecord, SyncBoardRecord,
    SyncCollectionMembershipsSnapshot, SyncEntryRecord, SyncFeedSource,
    SyncMembershipRepairRequest, SyncMembershipRepairResponse, SyncRepo,
};
pub use tags::{Tag, TagRepo};
pub use tv_devices::{TvDeviceRepo, TvDeviceRow, TvDeviceSummary};
pub use tx::{ReadTx, WriteLock, WriteTx};

/// Builds the deterministic SQLite expression computing the article-ignoring ASCII-lowercased
/// primary sort key for a title column, matching [`roche_core::sort::sort_title_key_sqlite`].
macro_rules! sql_sort_title_expr {
    ($col:literal) => {
        concat!(
            "CASE ",
            "WHEN SUBSTR(LOWER(TRIM(",
            $col,
            ")), 1, 4) = 'the ' AND LENGTH(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 5))) > 0 ",
            "THEN LOWER(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 5))) ",
            "WHEN SUBSTR(LOWER(TRIM(",
            $col,
            ")), 1, 3) = 'an ' AND LENGTH(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 4))) > 0 ",
            "THEN LOWER(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 4))) ",
            "WHEN SUBSTR(LOWER(TRIM(",
            $col,
            ")), 1, 2) = 'a ' AND LENGTH(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 3))) > 0 ",
            "THEN LOWER(LTRIM(SUBSTR(TRIM(",
            $col,
            "), 3))) ",
            "ELSE LOWER(TRIM(",
            $col,
            ")) END"
        )
    };
}
pub(crate) use sql_sort_title_expr;

/// Builds the deterministic SQLite `ORDER BY` terms for article-ignoring title sorting with
/// full lowercased title tie-breaking (`<sort_key> <dir>, LOWER(<col>) <dir>`).
macro_rules! sql_order_by_title {
    ($col:literal, $dir:literal) => {
        concat!(crate::db::sql_sort_title_expr!($col), " ", $dir, ", LOWER(", $col, ") ", $dir)
    };
}
pub(crate) use sql_order_by_title;

/// Escapes SQLite `LIKE` wildcard characters (`\`, `%`, `_`) for use with `ESCAPE '\'`.
pub fn escape_like_literal(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for ch in value.chars() {
        if matches!(ch, '\\' | '%' | '_') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

/// Trims, removes empty names, and JSON-encodes a slice of creator names for `entries.creators_json`.
/// Returns `None` if no non-empty creator names remain.
pub fn serialize_creators_json(creators: &[String]) -> Option<String> {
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
pub async fn begin_write<'a>(
    pool: &'a SqlitePool,
    write_lock: &WriteLock,
) -> std::result::Result<WriteTx<'a>, sqlx::Error> {
    WriteTx::begin(pool, write_lock).await
}

/// Begins a SQLite read-snapshot transaction (`BEGIN DEFERRED`) wrapped in [`ReadTx`] so multiple
/// SELECT queries observe a single consistent WAL point-in-time snapshot.
pub async fn begin_read(pool: &SqlitePool) -> std::result::Result<ReadTx<'_>, sqlx::Error> {
    ReadTx::begin(pool).await
}

const MAX_CHAPTER_FETCH_COOLDOWN_ENTRIES: u64 = 4_096;
const CHAPTER_FETCH_COOLDOWN_TTL: Duration = Duration::from_mins(20);

/// Bounded in-memory negative-cache cooldown for failed, timed-out, malformed, or empty
/// Podcasting 2.0 `<podcast:chapters url="...">` fetches, keyed by `(entry_id, chapter_url)`
/// so dead endpoints never stall repeated Reader opens while URL updates retry immediately.
#[derive(Debug, Clone)]
pub struct ChapterFetchCooldown {
    misses: moka::sync::Cache<(String, String), ()>,
}

impl ChapterFetchCooldown {
    #[must_use]
    pub(crate) fn new() -> Self {
        Self {
            misses: moka::sync::Cache::builder()
                .max_capacity(MAX_CHAPTER_FETCH_COOLDOWN_ENTRIES)
                .time_to_live(CHAPTER_FETCH_COOLDOWN_TTL)
                .build(),
        }
    }

    #[must_use]
    pub fn is_cooling_down(&self, entry_id: &str, chapter_url: &str) -> bool {
        self.misses.contains_key(&(entry_id.to_owned(), chapter_url.to_owned()))
    }

    pub fn record_miss(&self, entry_id: &str, chapter_url: &str) {
        self.misses.insert((entry_id.to_owned(), chapter_url.to_owned()), ());
    }
}

#[derive(Debug, Clone)]
pub struct Db {
    pool: SqlitePool,
    write_lock: WriteLock,
    memberships_digest_cache: sync::MembershipDigestCache,
    read_caches: read_cache::DbReadCaches,
    feed_migration_guard: feeds::FeedMigrationGuard,
    chapter_fetch_cooldown: ChapterFetchCooldown,
    // Declared last so `pool` drops before this guard reference; `PoolInner` also holds a clone
    // via `after_connect` so the per-test directory outlives every `SqlitePool` clone, active
    // connection, transaction, and spawned `return_to_pool()` task even after `Db` drops.
    #[cfg(test)]
    test_dir: Option<std::sync::Arc<test_template::TestDirGuard>>,
}

impl Db {
    pub(crate) async fn begin_write(&self) -> std::result::Result<WriteTx<'_>, sqlx::Error> {
        begin_write(&self.pool, &self.write_lock).await
    }

    /// Connects to the SQLite database at `database_path` and runs all embedded migrations.
    pub async fn connect(database_path: impl AsRef<Path>) -> Result<Self> {
        Self::connect_with_options(database_path.as_ref(), true).await
    }

    /// Connects and runs migrations + data upgrades without running the automatic startup `VACUUM`,
    /// intended for `roche db compact` so compaction runs one single `VACUUM` with accurate before
    /// and after metrics.
    pub async fn connect_without_auto_vacuum(database_path: impl AsRef<Path>) -> Result<Self> {
        Self::connect_with_options(database_path.as_ref(), false).await
    }

    async fn connect_with_options(path: &Path, run_auto_vacuum_upgrade: bool) -> Result<Self> {
        #[cfg(test)]
        if run_auto_vacuum_upgrade && test_template::is_in_memory_shortcut(path) {
            return test_template::connect_from_template().await;
        }
        Self::connect_direct(path, run_auto_vacuum_upgrade).await
    }

    async fn connect_direct(path: &Path, run_auto_vacuum_upgrade: bool) -> Result<Self> {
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
            .busy_timeout(Duration::from_secs(30))
            .statement_cache_capacity(512);

        if !is_in_memory {
            // 1 GiB on 64-bit; cap at 32 MiB on 32-bit targets where virtual address space is
            // limited across up to 16 pooled connections.
            #[cfg(target_pointer_width = "64")]
            const MMAP_SIZE: &str = "1073741824";
            #[cfg(not(target_pointer_width = "64"))]
            const MMAP_SIZE: &str = "33554432";

            // Note: `cache_size = -16000` allocates a private heap page cache per SQLite
            // connection (up to 16 connections = 256 MiB worst-case private RSS), whereas
            // `mmap_size` establishes a per-connection virtual address mapping backed by a single
            // shared copy of physical pages in the OS page cache.
            connect_options = connect_options
                .pragma("cache_size", "-16000")
                .pragma("temp_store", "MEMORY")
                .pragma("mmap_size", MMAP_SIZE)
                .pragma("wal_autocheckpoint", "4000");
        }

        let max_conns = if is_in_memory { 5 } else { 16 };
        let pool = SqlitePoolOptions::new()
            .max_connections(max_conns)
            .connect_with(connect_options)
            .await?;

        sqlx::migrate!("./migrations").run(&pool).await?;
        verify_foreign_key_integrity(&pool).await?;
        if let Some(file_path) = file_path_for_perms {
            tighten_sqlite_sidecar_permissions(file_path).await;
        }

        let db = Self {
            pool,
            write_lock: WriteLock::new(),
            memberships_digest_cache: sync::MembershipDigestCache::default(),
            read_caches: read_cache::DbReadCaches::default(),
            feed_migration_guard: feeds::FeedMigrationGuard::new(),
            chapter_fetch_cooldown: ChapterFetchCooldown::new(),
            #[cfg(test)]
            test_dir: None,
        };
        maintenance::run_startup_maintenance(
            &db.pool,
            &db.write_lock,
            is_in_memory,
            run_auto_vacuum_upgrade,
        )
        .await?;

        Ok(db)
    }

    #[cfg(test)]
    fn from_test_template(
        pool: SqlitePool,
        test_dir: std::sync::Arc<test_template::TestDirGuard>,
    ) -> Self {
        Self {
            pool,
            write_lock: WriteLock::new(),
            memberships_digest_cache: sync::MembershipDigestCache::default(),
            read_caches: read_cache::DbReadCaches::default(),
            feed_migration_guard: feeds::FeedMigrationGuard::new(),
            chapter_fetch_cooldown: ChapterFetchCooldown::new(),
            test_dir: Some(test_dir),
        }
    }

    #[cfg(test)]
    #[must_use]
    fn test_dir_path(&self) -> Option<&Path> {
        self.test_dir.as_deref().map(test_template::TestDirGuard::path)
    }

    #[cfg(test)]
    #[must_use]
    pub const fn pool(&self) -> &SqlitePool {
        &self.pool
    }

    #[cfg(test)]
    #[must_use]
    pub(crate) const fn read_caches(&self) -> &read_cache::DbReadCaches {
        &self.read_caches
    }

    /// Snapshots this SQLite database cleanly into `dest` using SQLite's online `VACUUM INTO`.
    ///
    /// `dest` must not already exist; on Unix its permissions are tightened to `0600`.
    pub async fn vacuum_into(&self, dest: &Path) -> Result<()> {
        vacuum_into_pool(&self.pool, dest).await
    }

    /// Runs bounded hourly background SQLite maintenance (`incremental_vacuum`, FTS5 `'merge'`,
    /// and `PRAGMA optimize`).
    pub async fn run_periodic_maintenance(&self) -> Result<PeriodicMaintenanceReport> {
        maintenance::run_periodic_maintenance_with_lock(&self.pool, &self.write_lock).await
    }

    /// Gracefully closes all pooled SQLite connections before file finalization or teardown.
    pub async fn close(self) {
        self.pool.close().await;
    }

    /// Runs bounded `PRAGMA optimize(0x10002)` under `write_lock` to refresh planner statistics
    /// before shutdown.
    pub async fn run_pragma_optimize(&self) -> Result<()> {
        maintenance::run_pragma_optimize_with_lock(&self.pool, &self.write_lock).await
    }

    /// Collects live SQLite storage and per-object `dbstat` size metrics.
    #[cfg(test)]
    pub async fn storage_stats(&self, top_limit: usize) -> Result<DbStorageStats> {
        maintenance::collect_storage_stats(&self.pool, top_limit).await
    }

    /// Performs a full explicit database compaction (`FTS5 'optimize'`, incremental `auto_vacuum`,
    /// full `VACUUM`, WAL checkpoint truncation, FTS verification, and `PRAGMA optimize`).
    pub async fn compact(&self) -> Result<DbCompactReport> {
        maintenance::compact_database_with_lock(&self.pool, &self.write_lock).await
    }

    /// Repairs historical `podcast_episode` rows that accumulated multiple `feed_guid`
    /// identifiers via shared homepage URL collisions.
    pub async fn repair_podcast_collisions(&self) -> Result<PodcastCollisionRepairReport> {
        maintenance::repair_podcast_collisions_with_lock(&self.pool, &self.write_lock).await
    }

    #[must_use]
    pub const fn chapter_fetch_cooldown(&self) -> &ChapterFetchCooldown {
        &self.chapter_fetch_cooldown
    }

    #[must_use]
    pub const fn feeds(&self) -> FeedRepo<'_> {
        FeedRepo::new(
            &self.pool,
            &self.write_lock,
            &self.read_caches.feeds_all,
            &self.feed_migration_guard,
        )
    }

    #[must_use]
    pub const fn boards(&self) -> BoardRepo<'_> {
        BoardRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn items(&self) -> ItemRepo<'_> {
        ItemRepo::new(&self.pool, &self.write_lock, &self.read_caches.unread_count)
    }

    #[must_use]
    pub const fn tags(&self) -> TagRepo<'_> {
        TagRepo::new(&self.pool, &self.write_lock, &self.read_caches.tags_all)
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
        SyncRepo::new(&self.pool, &self.write_lock, &self.memberships_digest_cache)
    }

    #[must_use]
    pub const fn tv_devices(&self) -> TvDeviceRepo<'_> {
        TvDeviceRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn simulcast(&self) -> SimulcastRepo<'_> {
        SimulcastRepo::new(&self.pool, &self.write_lock)
    }

    #[must_use]
    pub const fn rebroadcast(&self) -> RebroadcastRepo<'_> {
        RebroadcastRepo::new(&self.pool, &self.write_lock)
    }
}

pub async fn vacuum_into_pool(pool: &SqlitePool, dest: &Path) -> Result<()> {
    let dest_str = dest
        .to_str()
        .ok_or_else(|| anyhow::anyhow!("Backup destination path is not valid UTF-8"))?;
    sqlx::query("VACUUM INTO ?").bind(dest_str).execute(pool).await?;
    crate::util::fs_perms::tighten_private_file_if_exists(dest).await;
    Ok(())
}

pub async fn tighten_sqlite_sidecar_permissions(db_path: &Path) {
    crate::util::fs_perms::tighten_private_file_if_exists(db_path).await;
    for suffix in ["-wal", "-shm"] {
        let sidecar = crate::util::fs_perms::append_path_suffix(db_path, suffix);
        crate::util::fs_perms::tighten_private_file_if_exists(&sidecar).await;
    }
}
