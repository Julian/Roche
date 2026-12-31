use std::collections::HashMap;
use std::path::Path;
use std::time::Duration;

use anyhow::Result;
use roche_core::{
    UtcDateTime,
    crdt::tombstone_beats_record,
    html::HtmlSanitizer,
    identity::{
        SCHEME_FEED_GUID, WANT_TO_READ_COLLECTION_ID, canonical_ordering_json,
        canonicalize_sync_url, canonicalize_url_match_key, collection_entry_natural_key,
        deterministic_comparison_id, deterministic_feed_guid_item_id, is_canonical_queue_id,
        is_legacy_want_collection_id,
    },
};
use sqlx::{
    QueryBuilder, Sqlite, SqliteConnection, SqlitePool,
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
};

use super::{
    ActivityEntityType, SyncRepo, WriteLock, begin_write,
    content_codec::{CONTENT_HTML_ZSTD_MIN_BYTES, DecodedContentHtml, encode_content_html},
    query_util::{fetch_chunked_with_builder, push_bound_id_list},
};
use crate::util::clock::now_utc;

const FTS_BATCH_SIZE: i64 = 500;
const CONTENT_COMPRESS_BATCH_SIZE: i64 = 500;
const PERIODIC_INCREMENTAL_VACUUM_PAGES: i64 = 512;
const PERIODIC_FTS_MERGE_PAGES: i64 = 200;
const CURRENT_STORAGE_UPGRADE_VERSION: i64 = 1;

/// Storage statistics for a SQLite database file and its largest tables/indexes.
#[derive(Debug, Clone)]
pub struct DbStorageStats {
    pub page_size: i64,
    pub page_count: i64,
    pub freelist_count: i64,
    pub auto_vacuum: i64,
    pub journal_mode: String,
    pub top_objects: Vec<DbObjectStat>,
}

/// Per-object size breakdown returned by SQLite's `dbstat` virtual table.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct DbObjectStat {
    pub name: String,
    pub bytes: i64,
    pub pages: i64,
    pub unused_bytes: i64,
}

/// Summary of an explicit `compact_database` run (`roche db compact`).
#[derive(Debug, Clone, Copy)]
pub struct DbCompactReport {
    pub before_bytes: i64,
    pub after_bytes: i64,
    pub before_freelist_pages: i64,
    pub after_freelist_pages: i64,
    pub fts_rebuilt: bool,
}

/// Summary of a periodic background DB maintenance tick (`WorkerManager`).
#[derive(Debug, Clone, Copy, Default)]
pub struct PeriodicMaintenanceReport {
    pub freed_pages: i64,
    pub fts_merged: bool,
}

/// Summary of `repair_podcast_collisions` (`roche db repair-podcast-collisions`).
#[derive(Debug, Clone, Copy, Default)]
pub struct PodcastCollisionRepairReport {
    pub affected_entries: usize,
    pub removed_feed_guids: usize,
    pub removed_url_identifiers: usize,
    pub detached_cross_feed_links: usize,
    pub dry_run: bool,
}

/// Verifies `PRAGMA foreign_key_check` reports zero orphaned foreign-key references after migrations.
pub async fn verify_foreign_key_integrity(pool: &SqlitePool) -> Result<()> {
    let violations: Vec<(String, Option<i64>, String, i64)> =
        sqlx::query_as("PRAGMA foreign_key_check").fetch_all(pool).await?;
    if !violations.is_empty() {
        anyhow::bail!(
            "SQLite foreign_key_check failed with {} violation(s): {:?}",
            violations.len(),
            violations.first()
        );
    }
    Ok(())
}

/// Opens an existing SQLite database strictly read-only (`create_if_missing(false)`,
/// `read_only(true)`) without running migrations or contending for write locks.
async fn open_read_only_pool(db_path: &Path) -> Result<SqlitePool> {
    if !db_path.exists() {
        anyhow::bail!("Database file does not exist: {}", db_path.display());
    }
    let opts = SqliteConnectOptions::new()
        .filename(db_path)
        .create_if_missing(false)
        .read_only(true)
        .busy_timeout(Duration::from_secs(10));
    Ok(SqlitePoolOptions::new().max_connections(1).connect_with(opts).await?)
}

/// Collects storage statistics from an existing SQLite file strictly read-only (no migrations,
/// no writes, no lock contention with a live server).
pub async fn collect_storage_stats_read_only(
    db_path: &Path,
    top_limit: usize,
) -> Result<DbStorageStats> {
    let pool = open_read_only_pool(db_path).await?;
    let res = collect_storage_stats(&pool, top_limit).await;
    pool.close().await;
    res
}

/// Runs a read-only dry-run scan for historical podcast homepage URL collisions without mutating
/// or migrating the target SQLite file.
pub async fn dry_run_podcast_collisions_read_only(
    db_path: &Path,
) -> Result<PodcastCollisionRepairReport> {
    let pool = open_read_only_pool(db_path).await?;
    let res = async {
        let mut conn = pool.acquire().await?;
        let (_, report) = plan_podcast_collision_repairs_in_conn(&mut conn, true).await?;
        Ok(report)
    }
    .await;
    pool.close().await;
    res
}

/// Indexes a single unmerged entry row into the contentless `entries_fts` virtual table, stripping
/// HTML markup via `HtmlSanitizer::plain_text` and avoiding double-indexing when plain body text
/// duplicates `summary` verbatim.
async fn index_fts_row_in_tx(
    conn: &mut SqliteConnection,
    rowid: i64,
    title: &str,
    creators: &str,
    summary: &str,
    body_html: Option<&str>,
) -> std::result::Result<(), sqlx::Error> {
    let body_plain = body_html
        .filter(|h| !h.is_empty())
        .map(HtmlSanitizer::plain_text)
        .filter(|plain| !plain.is_empty() && plain.as_str() != summary.trim())
        .unwrap_or_default();
    sqlx::query(
        "INSERT OR REPLACE INTO entries_fts (rowid, title, creators, summary, content_html)
         VALUES (?, ?, ?, ?, ?)",
    )
    .bind(rowid)
    .bind(title)
    .bind(creators)
    .bind(summary)
    .bind(&body_plain)
    .execute(&mut *conn)
    .await?;
    Ok(())
}

/// Flushes any entry IDs queued in `fts_pending` into the contentless `entries_fts` index within
/// the caller's open write transaction, stripping HTML tags via `HtmlSanitizer::plain_text`.
pub async fn flush_fts_pending_in_tx(
    conn: &mut SqliteConnection,
) -> std::result::Result<usize, sqlx::Error> {
    let mut total_flushed = 0usize;
    loop {
        let pending_ids: Vec<String> =
            sqlx::query_scalar("SELECT entry_id FROM fts_pending LIMIT ?")
                .bind(FTS_BATCH_SIZE)
                .fetch_all(&mut *conn)
                .await?;
        if pending_ids.is_empty() {
            break;
        }

        let mut select_qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.rowid, e.id, e.title, e.creators_json, COALESCE(e.summary, ''),
                    COALESCE(ec.content_html_zstd, ec.content_html)
             FROM entries e
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.merged_into_id IS NULL AND e.id IN (",
        );
        push_bound_id_list(&mut select_qb, &pending_ids);
        select_qb.push(")");

        let rows: Vec<(i64, String, String, String, String, DecodedContentHtml)> =
            select_qb.build_query_as().fetch_all(&mut *conn).await?;

        for (rowid, _entry_id, title, creators, summary, body_html) in rows {
            index_fts_row_in_tx(
                &mut *conn,
                rowid,
                &title,
                &creators,
                &summary,
                body_html.0.as_deref(),
            )
            .await?;
            total_flushed += 1;
        }

        let mut delete_qb =
            QueryBuilder::<Sqlite>::new("DELETE FROM fts_pending WHERE entry_id IN (");
        push_bound_id_list(&mut delete_qb, &pending_ids);
        delete_qb.push(")");
        delete_qb.build().execute(&mut *conn).await?;

        if i64::try_from(pending_ids.len()).unwrap_or(i64::MAX) < FTS_BATCH_SIZE {
            break;
        }
    }
    Ok(total_flushed)
}

/// Flushes any pending FTS queue rows on `pool` (used by tests executing raw SQL directly on
/// `db.pool()` outside `WriteTx`).
#[cfg(test)]
pub async fn flush_fts_pending(pool: &SqlitePool) -> Result<usize> {
    let lock = WriteLock::new();
    let mut tx = begin_write(pool, &lock).await?;
    let flushed = flush_fts_pending_in_tx(tx.conn()).await?;
    tx.commit().await?;
    Ok(flushed)
}

/// Verifies `entries_fts` integrity against `entries` + `entry_content` and rebuilds the FTS5 index when needed.
///
/// Rebuilds automatically if implicit `rowid` compaction (e.g. from an external SQLite `VACUUM`
/// or dump/restore) or b-tree corruption desynchronized it.
#[cfg(test)]
pub async fn verify_and_heal_fts_index(pool: &SqlitePool) -> Result<bool> {
    let lock = WriteLock::new();
    verify_and_heal_fts_index_with_lock(pool, &lock).await
}

pub(super) async fn verify_and_heal_fts_index_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<bool> {
    // Check b-tree integrity before touching `entries_fts` (if corrupted, rebuild directly).
    let btree_ok = sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('integrity-check')")
        .execute(pool)
        .await
        .is_ok();

    if btree_ok {
        let has_pending: bool =
            sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM fts_pending)").fetch_one(pool).await?;
        if has_pending {
            let pending_count: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM fts_pending").fetch_one(pool).await?;
            let fts_count: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts").fetch_one(pool).await?;
            // On a fresh upgrade from v038 -> v039, `entries_fts` is empty and `fts_pending`
            // holds all live rows: run the fast batched full rebuild + `'optimize'` path.
            if fts_count == 0 && pending_count > 0 {
                rebuild_contentless_fts_with_lock(pool, write_lock).await?;
                return Ok(true);
            }
            let mut tx = begin_write(pool, write_lock).await?;
            let _ = flush_fts_pending_in_tx(tx.conn()).await?;
            tx.commit_without_fts_flush().await?;
        }
    }

    let desynced = if btree_ok {
        sqlx::query_scalar(
            "SELECT (EXISTS (
                 SELECT 1 FROM entries e
                 LEFT JOIN entries_fts f ON f.rowid = e.rowid
                 WHERE e.merged_into_id IS NULL AND f.rowid IS NULL
             ) OR (
                 (SELECT COUNT(*) FROM entries_fts) !=
                 (SELECT COUNT(*) FROM entries WHERE merged_into_id IS NULL)
             ))",
        )
        .fetch_one(pool)
        .await?
    } else {
        true
    };

    if !desynced {
        return Ok(false);
    }

    tracing::warn!(
        "entries_fts integrity/rowid check failed (likely after external VACUUM or schema upgrade); rebuilding FTS5 index"
    );
    rebuild_contentless_fts_with_lock(pool, write_lock).await?;
    Ok(true)
}

async fn rebuild_contentless_fts_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<()> {
    let mut tx = begin_write(pool, write_lock).await?;
    sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('delete-all')")
        .execute(tx.conn())
        .await?;
    sqlx::query("DELETE FROM fts_pending").execute(tx.conn()).await?;

    let mut last_rowid = 0_i64;
    let mut indexed = 0_usize;
    loop {
        let rows: Vec<(i64, String, String, String, DecodedContentHtml)> = sqlx::query_as(
            "SELECT e.rowid, e.title, e.creators_json, COALESCE(e.summary, ''),
                    COALESCE(ec.content_html_zstd, ec.content_html)
             FROM entries e
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.rowid > ? AND e.merged_into_id IS NULL
             ORDER BY e.rowid ASC
             LIMIT ?",
        )
        .bind(last_rowid)
        .bind(FTS_BATCH_SIZE)
        .fetch_all(tx.conn())
        .await?;

        if rows.is_empty() {
            break;
        }

        let batch_len = rows.len();
        for (rowid, title, creators, summary, body_html) in rows {
            last_rowid = rowid;
            index_fts_row_in_tx(
                tx.conn(),
                rowid,
                &title,
                &creators,
                &summary,
                body_html.0.as_deref(),
            )
            .await?;
            indexed += 1;
        }

        if i64::try_from(batch_len).unwrap_or(i64::MAX) < FTS_BATCH_SIZE {
            break;
        }
    }

    if indexed > 0 {
        sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('optimize')")
            .execute(tx.conn())
            .await?;
    }
    tx.commit_without_fts_flush().await?;
    tracing::info!(indexed_entries = indexed, "Rebuilt contentless HTML-stripped entries_fts");
    Ok(())
}

/// Runs idempotent one-shot storage upgrades on startup after SQL migrations complete:
/// 1. When `sync_clock.storage_upgrade_version < 1`, backfills missing `entries.url_match_key` on
///    pre-026 HTTP(S) rows and compresses legacy `entry_content.content_html` bodies into
///    `content_html_zstd` without bumping `sync_seq` or draining `fts_pending` prematurely.
/// 2. Verifies/heals `entries_fts` (taking the fast batched full rebuild + `'optimize'` path on
///    initial v038 -> v039 upgrades).
/// 3. On file-backed DBs still in `auto_vacuum = NONE (0)` (unless `run_auto_vacuum_upgrade` is
///    `false`, e.g. `roche db compact`), switches to `INCREMENTAL (2)` and runs one-shot `VACUUM`.
/// 4. Runs bounded `PRAGMA optimize(0x10002)` serialized under `write_lock`.
pub(super) async fn run_startup_maintenance(
    pool: &SqlitePool,
    write_lock: &WriteLock,
    is_in_memory: bool,
    run_auto_vacuum_upgrade: bool,
) -> Result<()> {
    let upgrade_ver: i64 =
        sqlx::query_scalar("SELECT storage_upgrade_version FROM sync_clock WHERE id = 1")
            .fetch_one(pool)
            .await?;

    if upgrade_ver < CURRENT_STORAGE_UPGRADE_VERSION {
        let backfilled = backfill_missing_url_match_keys_with_lock(pool, write_lock).await?;
        if backfilled > 0 {
            tracing::info!(rows = backfilled, "Backfilled missing entries.url_match_key values");
        }

        let compressed = compress_legacy_entry_content_with_lock(pool, write_lock).await?;
        if compressed > 0 {
            tracing::info!(
                rows = compressed,
                "Compressed legacy entry_content.content_html with zstd"
            );
        }

        let mut tx = begin_write(pool, write_lock).await?;
        sqlx::query("UPDATE sync_clock SET storage_upgrade_version = ? WHERE id = 1")
            .bind(CURRENT_STORAGE_UPGRADE_VERSION)
            .execute(tx.conn())
            .await?;
        tx.commit_without_fts_flush().await?;
    }

    reconcile_unified_queue_state_with_lock(pool, write_lock).await?;

    let _ = verify_and_heal_fts_index_with_lock(pool, write_lock).await?;

    if !is_in_memory && run_auto_vacuum_upgrade {
        let auto_vacuum: i64 = sqlx::query_scalar("PRAGMA auto_vacuum").fetch_one(pool).await?;
        if auto_vacuum != 2 {
            tracing::info!(
                previous_auto_vacuum = auto_vacuum,
                "Enabling SQLite incremental auto_vacuum and compacting database via one-shot VACUUM"
            );
            enable_incremental_vacuum_and_compact(pool, write_lock).await?;

            let _ = verify_and_heal_fts_index_with_lock(pool, write_lock).await?;
        }
    }

    run_pragma_optimize_with_lock(pool, write_lock).await?;
    Ok(())
}

#[derive(Default)]
struct QueueTombstoneCleanup {
    stale_or_legacy_keys: Vec<String>,
    dominating_live_conflicts: Vec<(String, String, String)>,
}

impl QueueTombstoneCleanup {
    const fn is_empty(&self) -> bool {
        self.stale_or_legacy_keys.is_empty() && self.dominating_live_conflicts.is_empty()
    }
}

async fn collect_queue_tombstone_cleanup(pool: &SqlitePool) -> Result<QueueTombstoneCleanup> {
    let ce_tombstones: Vec<(String, String)> = sqlx::query_as(
        "SELECT natural_key, hlc
         FROM sync_tombstones
         WHERE entity_type = 'collection_entry'",
    )
    .fetch_all(pool)
    .await?;

    let mut cleanup = QueueTombstoneCleanup::default();
    let mut queue_tombstones: Vec<(String, String, String)> = Vec::new();
    for (natural_key, tomb_hlc) in ce_tombstones {
        let Some((raw_col, raw_entry)) = natural_key.split_once('\0') else {
            continue;
        };
        if is_legacy_want_collection_id(raw_col) {
            cleanup.stale_or_legacy_keys.push(natural_key);
        } else if is_canonical_queue_id(raw_col) && !raw_entry.is_empty() {
            let entry_id = raw_entry.to_owned();
            queue_tombstones.push((natural_key, entry_id, tomb_hlc));
        }
    }

    if !queue_tombstones.is_empty() {
        let entry_ids: Vec<&str> =
            queue_tombstones.iter().map(|(_, entry_id, _)| entry_id.as_str()).collect();
        let mut conn = pool.acquire().await?;
        let live_rows: Vec<(String, String)> =
            fetch_chunked_with_builder(&mut conn, &entry_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entry_id, hlc
                     FROM collection_entries
                     WHERE collection_id = ",
                );
                qb.push_bind(WANT_TO_READ_COLLECTION_ID).push(" AND entry_id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        let live_hlcs: HashMap<String, String> = live_rows.into_iter().collect();
        for (natural_key, entry_id, tomb_hlc) in queue_tombstones {
            if let Some(live_hlc) = live_hlcs.get(&entry_id) {
                if tombstone_beats_record(&tomb_hlc, live_hlc) {
                    cleanup.dominating_live_conflicts.push((natural_key, entry_id, tomb_hlc));
                } else {
                    cleanup.stale_or_legacy_keys.push(natural_key);
                }
            }
        }
    }
    Ok(cleanup)
}

async fn collect_queue_comparisons_to_rekey(
    pool: &SqlitePool,
) -> Result<Vec<(String, String, UtcDateTime, String, UtcDateTime)>> {
    let comp_rows: Vec<(String, UtcDateTime, String, UtcDateTime)> = sqlx::query_as(
        "SELECT id, ts, ordering_json, created_at
         FROM comparisons
         WHERE scope_collection_id = ?",
    )
    .bind(WANT_TO_READ_COLLECTION_ID)
    .fetch_all(pool)
    .await?;

    let mut comps_to_rekey = Vec::new();
    for (old_id, ts, ordering_json, created_at) in comp_rows {
        let Ok(ordering) = serde_json::from_str::<Vec<Vec<String>>>(&ordering_json) else {
            continue;
        };
        let canonical_id = deterministic_comparison_id(
            Some(WANT_TO_READ_COLLECTION_ID),
            ts.timestamp_millis(),
            &ordering,
        );
        if old_id != canonical_id {
            comps_to_rekey.push((
                old_id,
                canonical_id,
                ts,
                canonical_ordering_json(&ordering),
                created_at,
            ));
        }
    }
    Ok(comps_to_rekey)
}

/// Idempotent startup reconciliation following migration `046_unify_queue_collection.sql`:
/// 1. Re-keys any `comparisons` row scoped to `WANT_TO_READ_COLLECTION_ID` whose `id` does not
///    match `deterministic_comparison_id(Some(WANT_TO_READ_COLLECTION_ID), ts, &ordering)` using
///    `DELETE` + `INSERT OR IGNORE` with a fresh HLC (without recording a comparison tombstone).
/// 2. Removes legacy `<legacy_want_id>\0<entry_id>` `collection_entry` tombstones, clears stale
///    `WANT_TO_READ_COLLECTION_ID` tombstones older than a live membership, and bumps the HLC of
///    any live migrated Queue membership whose canonical tombstone would otherwise dominate it so
///    synced peers never silently diverge.
async fn reconcile_unified_queue_state_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<()> {
    let comps_to_rekey = collect_queue_comparisons_to_rekey(pool).await?;
    let cleanup = collect_queue_tombstone_cleanup(pool).await?;

    if comps_to_rekey.is_empty() && cleanup.is_empty() {
        return Ok(());
    }

    let rekeyed_count = comps_to_rekey.len();
    let bumped_live_count = cleanup.dominating_live_conflicts.len();
    let cleared_tombstones = cleanup.stale_or_legacy_keys.len().saturating_add(bumped_live_count);
    let now_ms = now_utc().timestamp_millis();
    let mut tx = begin_write(pool, write_lock).await?;
    for (old_id, canonical_id, ts, ord_json, created_at) in comps_to_rekey {
        sqlx::query("DELETE FROM comparisons WHERE id = ?")
            .bind(&old_id)
            .execute(tx.conn())
            .await?;
        let already_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM comparisons WHERE id = ?")
                .bind(&canonical_id)
                .fetch_optional(tx.conn())
                .await?;
        if already_exists.is_none() {
            let hlc = tx.next_hlc().await?;
            sqlx::query(
                "INSERT OR IGNORE INTO comparisons
                 (id, ts, scope_collection_id, ordering_json, created_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(&canonical_id)
            .bind(ts)
            .bind(WANT_TO_READ_COLLECTION_ID)
            .bind(&ord_json)
            .bind(created_at)
            .bind(&hlc)
            .execute(tx.conn())
            .await?;
        }
    }
    for (natural_key, entry_id, tomb_hlc) in cleanup.dominating_live_conflicts {
        tx.witness_hlc(&tomb_hlc, now_ms).await?;
        let bumped_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE collection_entries
             SET hlc = ?
             WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&bumped_hlc)
        .bind(WANT_TO_READ_COLLECTION_ID)
        .bind(&entry_id)
        .execute(tx.conn())
        .await?;
        sqlx::query(
            "DELETE FROM sync_tombstones
             WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&natural_key)
        .execute(tx.conn())
        .await?;
    }
    for natural_key in cleanup.stale_or_legacy_keys {
        sqlx::query(
            "DELETE FROM sync_tombstones
             WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&natural_key)
        .execute(tx.conn())
        .await?;
    }
    tx.commit_without_fts_flush().await?;
    tracing::info!(
        rekeyed_comparisons = rekeyed_count,
        bumped_live_memberships = bumped_live_count,
        cleared_tombstones,
        "Reconciled unified Queue comparisons and tombstones"
    );
    Ok(())
}

async fn backfill_missing_url_match_keys_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<usize> {
    // Exclude any persisted entry carrying `feed_guid` without a `scheme = 'url'` identifier
    // (intentionally shared-URL or GUID-fallback feed items across all kinds).
    let candidates: Vec<(String, String)> = sqlx::query_as(
        "SELECT e.id, e.url
         FROM entries e
         WHERE e.url IS NOT NULL
           AND e.url_match_key IS NULL
           AND (e.url LIKE 'http://%' OR e.url LIKE 'https://%')
           AND NOT (
               EXISTS (
                   SELECT 1 FROM entry_identifiers ei
                   WHERE ei.entry_id = e.id AND ei.scheme = 'feed_guid'
               )
               AND NOT EXISTS (
                   SELECT 1 FROM entry_identifiers ei
                   WHERE ei.entry_id = e.id AND ei.scheme = 'url'
               )
           )",
    )
    .fetch_all(pool)
    .await?;

    let updates: Vec<(String, String)> = candidates
        .into_iter()
        .filter_map(|(id, url)| canonicalize_url_match_key(&url).map(|mk| (id, mk)))
        .collect();
    if updates.is_empty() {
        return Ok(0);
    }

    let mut tx = begin_write(pool, write_lock).await?;
    let mut backfilled = 0usize;
    for (id, match_key) in updates {
        let res = sqlx::query(
            "UPDATE entries SET url_match_key = ? WHERE id = ? AND url_match_key IS NULL",
        )
        .bind(&match_key)
        .bind(&id)
        .execute(tx.conn())
        .await?;
        backfilled += usize::try_from(res.rows_affected()).unwrap_or(0);
    }
    // `url_match_key` is not indexed in `entries_fts`; avoid draining `fts_pending` prematurely.
    tx.commit_without_fts_flush().await?;
    Ok(backfilled)
}

async fn compress_legacy_entry_content_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<usize> {
    let min_bytes = i64::try_from(CONTENT_HTML_ZSTD_MIN_BYTES).unwrap_or(96);
    let has_legacy: bool = sqlx::query_scalar(
        "SELECT EXISTS (
             SELECT 1 FROM entry_content
             WHERE content_html IS NOT NULL
               AND content_html_zstd IS NULL
               AND OCTET_LENGTH(content_html) >= ?
         )",
    )
    .bind(min_bytes)
    .fetch_one(pool)
    .await?;
    if !has_legacy {
        return Ok(0);
    }

    let mut tx = begin_write(pool, write_lock).await?;
    // Capture current trigger DDL dynamically before suppressing `entry_content` UPDATE triggers
    // inside this exclusive startup transaction so lossless plain->zstd compaction never bumps
    // `sync_seq` and never overwrites future migration trigger definitions.
    let saved_triggers: Vec<String> = sqlx::query_scalar(
        "SELECT sql FROM sqlite_master
         WHERE type = 'trigger'
           AND name IN ('entry_content_sync_seq_au', 'entry_content_fts_au')
           AND sql IS NOT NULL",
    )
    .fetch_all(tx.conn())
    .await?;
    sqlx::query("DROP TRIGGER IF EXISTS entry_content_sync_seq_au").execute(tx.conn()).await?;
    sqlx::query("DROP TRIGGER IF EXISTS entry_content_fts_au").execute(tx.conn()).await?;

    let mut last_id = String::new();
    let mut total_compressed = 0usize;
    loop {
        let rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT entry_id, content_html
             FROM entry_content
             WHERE content_html IS NOT NULL
               AND content_html_zstd IS NULL
               AND OCTET_LENGTH(content_html) >= ?
               AND entry_id > ?
             ORDER BY entry_id ASC
             LIMIT ?",
        )
        .bind(min_bytes)
        .bind(&last_id)
        .bind(CONTENT_COMPRESS_BATCH_SIZE)
        .fetch_all(tx.conn())
        .await?;

        if rows.is_empty() {
            break;
        }
        let batch_len = rows.len();
        for (entry_id, html) in rows {
            last_id.clone_from(&entry_id);
            let enc = encode_content_html(Some(&html));
            if let Some(blob) = enc.zstd {
                sqlx::query(
                    "UPDATE entry_content
                     SET content_html = NULL,
                         content_html_zstd = ?,
                         content_html_bytes = ?
                     WHERE entry_id = ?",
                )
                .bind(blob)
                .bind(enc.byte_len)
                .bind(&entry_id)
                .execute(tx.conn())
                .await?;
                total_compressed += 1;
            }
        }
        if i64::try_from(batch_len).unwrap_or(i64::MAX) < CONTENT_COMPRESS_BATCH_SIZE {
            break;
        }
    }

    for trigger_sql in saved_triggers {
        sqlx::query(sqlx::AssertSqlSafe(trigger_sql)).execute(tx.conn()).await?;
    }

    // Do not flush `fts_pending` here so initial v038 -> v039 upgrades take the fast single-pass
    // rebuild + `'optimize'` path in `verify_and_heal_fts_index_with_lock`.
    tx.commit_without_fts_flush().await?;
    Ok(total_compressed)
}

async fn enable_incremental_vacuum_and_compact(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<()> {
    let permit = write_lock.acquire().await?;
    let mut conn = pool.acquire().await?;
    sqlx::query("PRAGMA auto_vacuum = INCREMENTAL").execute(&mut *conn).await?;
    sqlx::query("VACUUM").execute(&mut *conn).await?;
    let _ = sqlx::query("PRAGMA wal_checkpoint(TRUNCATE)").execute(&mut *conn).await;
    drop(conn);
    drop(permit);
    Ok(())
}

/// Runs bounded `PRAGMA optimize(0x10002)` under `write_lock` so `sqlite_stat1` writes never
/// contend with concurrent `WriteTx` transactions.
pub async fn run_pragma_optimize_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<()> {
    let permit = write_lock.acquire().await?;
    let mut conn = pool.acquire().await?;
    sqlx::query("PRAGMA analysis_limit = 1000").execute(&mut *conn).await?;
    sqlx::query("PRAGMA optimize(0x10002)").execute(&mut *conn).await?;
    drop(conn);
    drop(permit);
    Ok(())
}

/// Runs bounded, low-latency periodic SQLite maintenance suitable for hourly background execution:
/// 1. Bounded FTS5 incremental merge (`'merge', -200` — negative count initiates/advances merges
///    even under default `automerge = 4` and purges `contentless_delete=1` tombstones).
/// 2. Bounded `PRAGMA incremental_vacuum(512)` (when `auto_vacuum = INCREMENTAL` and freelist > 0),
///    followed by non-blocking `PRAGMA wal_checkpoint(PASSIVE)`.
/// 3. Bounded `PRAGMA optimize(0x10002)` under `write_lock`.
pub(super) async fn run_periodic_maintenance_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<PeriodicMaintenanceReport> {
    let mut report = PeriodicMaintenanceReport::default();

    // 1. Bounded incremental FTS5 merge inside a short serialized write transaction.
    {
        let mut tx = begin_write(pool, write_lock).await?;
        let fts_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts").fetch_one(tx.conn()).await?;
        if fts_count > 0 {
            sqlx::query("INSERT INTO entries_fts(entries_fts, rank) VALUES('merge', ?)")
                .bind(-PERIODIC_FTS_MERGE_PAGES)
                .execute(tx.conn())
                .await?;
            report.fts_merged = true;
        }
        tx.commit().await?;
    }

    // 2. Bounded incremental vacuum (must run outside any transaction, serialized by WriteLock).
    {
        let permit = write_lock.acquire().await?;
        let mut conn = pool.acquire().await?;
        let auto_vacuum: i64 =
            sqlx::query_scalar("PRAGMA auto_vacuum").fetch_one(&mut *conn).await?;
        if auto_vacuum == 2 {
            let freelist_before: i64 =
                sqlx::query_scalar("PRAGMA freelist_count").fetch_one(&mut *conn).await?;
            if freelist_before > 0 {
                let sql = format!("PRAGMA incremental_vacuum({PERIODIC_INCREMENTAL_VACUUM_PAGES})");
                sqlx::query(sqlx::AssertSqlSafe(sql)).execute(&mut *conn).await?;
                let freelist_after: i64 =
                    sqlx::query_scalar("PRAGMA freelist_count").fetch_one(&mut *conn).await?;
                report.freed_pages = (freelist_before - freelist_after).max(0);
                let _ = sqlx::query("PRAGMA wal_checkpoint(PASSIVE)").execute(&mut *conn).await;
            }
        }
        drop(conn);
        drop(permit);
    }

    // 3. Refresh query-planner statistics under `write_lock`.
    run_pragma_optimize_with_lock(pool, write_lock).await?;

    Ok(report)
}

/// Collects live SQLite file/page metrics and top `dbstat` objects (tables & indexes).
pub async fn collect_storage_stats(pool: &SqlitePool, top_limit: usize) -> Result<DbStorageStats> {
    let page_size: i64 = sqlx::query_scalar("PRAGMA page_size").fetch_one(pool).await?;
    let page_count: i64 = sqlx::query_scalar("PRAGMA page_count").fetch_one(pool).await?;
    let freelist_count: i64 = sqlx::query_scalar("PRAGMA freelist_count").fetch_one(pool).await?;
    let auto_vacuum: i64 = sqlx::query_scalar("PRAGMA auto_vacuum").fetch_one(pool).await?;
    let journal_mode: String = sqlx::query_scalar("PRAGMA journal_mode").fetch_one(pool).await?;

    let limit = i64::try_from(top_limit.max(1)).unwrap_or(30);
    let top_objects: Vec<DbObjectStat> = sqlx::query_as(
        "SELECT name,
                CAST(SUM(pgsize) AS INTEGER) AS bytes,
                CAST(COUNT(*) AS INTEGER) AS pages,
                CAST(SUM(unused) AS INTEGER) AS unused_bytes
         FROM dbstat
         GROUP BY name
         ORDER BY bytes DESC
         LIMIT ?",
    )
    .bind(limit)
    .fetch_all(pool)
    .await
    .unwrap_or_default();

    Ok(DbStorageStats {
        page_size,
        page_count,
        freelist_count,
        auto_vacuum,
        journal_mode,
        top_objects,
    })
}

/// Performs a full explicit compaction (`roche db compact`): flushes any pending FTS updates,
/// optimizes FTS5 segments, enables incremental `auto_vacuum`, runs full `VACUUM` + WAL
/// checkpoint truncation, verifies FTS integrity, and refreshes `PRAGMA optimize`.
pub(super) async fn compact_database_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<DbCompactReport> {
    let page_size: i64 = sqlx::query_scalar("PRAGMA page_size").fetch_one(pool).await?;
    let before_pages: i64 = sqlx::query_scalar("PRAGMA page_count").fetch_one(pool).await?;
    let before_freelist: i64 = sqlx::query_scalar("PRAGMA freelist_count").fetch_one(pool).await?;

    {
        let mut tx = begin_write(pool, write_lock).await?;
        let _ = flush_fts_pending_in_tx(tx.conn()).await?;
        let fts_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts").fetch_one(tx.conn()).await?;
        if fts_count > 0 {
            sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('optimize')")
                .execute(tx.conn())
                .await?;
        }
        tx.commit().await?;
    }

    enable_incremental_vacuum_and_compact(pool, write_lock).await?;
    let fts_rebuilt = verify_and_heal_fts_index_with_lock(pool, write_lock).await?;
    run_pragma_optimize_with_lock(pool, write_lock).await?;

    let after_pages: i64 = sqlx::query_scalar("PRAGMA page_count").fetch_one(pool).await?;
    let after_freelist: i64 = sqlx::query_scalar("PRAGMA freelist_count").fetch_one(pool).await?;

    Ok(DbCompactReport {
        before_bytes: before_pages.saturating_mul(page_size),
        after_bytes: after_pages.saturating_mul(page_size),
        before_freelist_pages: before_freelist,
        after_freelist_pages: after_freelist,
        fts_rebuilt,
    })
}

struct CollisionRepairPlan {
    entry_id: String,
    keep_guid: String,
    detach_feeds: Vec<String>,
}

async fn plan_podcast_collision_repairs_in_conn(
    conn: &mut SqliteConnection,
    dry_run: bool,
) -> Result<(Vec<CollisionRepairPlan>, PodcastCollisionRepairReport)> {
    let mut report = PodcastCollisionRepairReport { dry_run, ..Default::default() };
    let affected_rows: Vec<(String, Option<String>)> = sqlx::query_as(
        "SELECT e.id, e.url
         FROM entries e
         JOIN entry_identifiers ei ON ei.entry_id = e.id AND ei.scheme = ?
         WHERE e.kind = 'podcast_episode'
           AND e.merged_into_id IS NULL
         GROUP BY e.id
         HAVING COUNT(*) > 1
         ORDER BY COUNT(*) DESC, e.id ASC",
    )
    .bind(SCHEME_FEED_GUID)
    .fetch_all(&mut *conn)
    .await?;

    if affected_rows.is_empty() {
        return Ok((Vec::new(), report));
    }

    let feed_urls_by_id: HashMap<String, String> =
        sqlx::query_as("SELECT collection_id, feed_url FROM feed_sources")
            .fetch_all(&mut *conn)
            .await?
            .into_iter()
            .collect();

    let mut plans: Vec<CollisionRepairPlan> = Vec::with_capacity(affected_rows.len());
    for (entry_id, entry_url) in affected_rows {
        let guids: Vec<String> = sqlx::query_scalar(
            "SELECT value FROM entry_identifiers
             WHERE entry_id = ? AND scheme = ?
             ORDER BY value ASC",
        )
        .bind(&entry_id)
        .bind(SCHEME_FEED_GUID)
        .fetch_all(&mut *conn)
        .await?;
        if guids.len() <= 1 {
            continue;
        }
        let linked_feeds: Vec<String> = sqlx::query_scalar(
            "SELECT ce.collection_id
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE ce.entry_id = ?
             ORDER BY ce.added_at ASC, ce.collection_id ASC",
        )
        .bind(&entry_id)
        .fetch_all(&mut *conn)
        .await?;
        let media_urls: Vec<String> = sqlx::query_scalar(
            "SELECT remote_url FROM entry_media
             WHERE entry_id = ? AND remote_url IS NOT NULL",
        )
        .bind(&entry_id)
        .fetch_all(&mut *conn)
        .await?;
        let url_ident_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
        )
        .bind(&entry_id)
        .fetch_one(&mut *conn)
        .await?;

        let (keep_guid, confident_owner) = select_primary_feed_guid(
            &entry_id,
            entry_url.as_deref(),
            &media_urls,
            &guids,
            &linked_feeds,
            &feed_urls_by_id,
        );
        let kept_feed_id = keep_guid.split_once(':').map(|(fid, _)| fid);
        let detach_feeds: Vec<String> = match kept_feed_id {
            Some(keep_fid)
                if confident_owner
                    && feed_urls_by_id.contains_key(keep_fid)
                    && linked_feeds.iter().any(|fid| fid == keep_fid) =>
            {
                linked_feeds.into_iter().filter(|fid| fid != keep_fid).collect()
            }
            _ => Vec::new(),
        };

        report.affected_entries += 1;
        report.removed_feed_guids += guids.len().saturating_sub(1);
        report.removed_url_identifiers += usize::try_from(url_ident_count).unwrap_or(0);
        report.detached_cross_feed_links += detach_feeds.len();
        plans.push(CollisionRepairPlan { entry_id, keep_guid, detach_feeds });
    }

    Ok((plans, report))
}

/// Repairs historical `podcast_episode` entries that collapsed multiple distinct episodes onto one
/// row via a shared show homepage `<link>` URL (identifiable by owning `> 1` `scheme = 'feed_guid'`
/// identifier).
///
/// For each affected entry: keeps only one canonical `feed_guid` (preferring an exact
/// deterministic GUID match, a URL/enclosure GUID match, or the entry's earliest linked podcast
/// feed), removes all trapped extra `feed_guid`s and accumulated `scheme = 'url'` rows, clears
/// `entries.url_match_key`, detaches bogus cross-feed `collection_entries` (recording tombstones
/// for peer sync), and bumps `entries.hlc` so peers sync the cleaned state.
pub(super) async fn repair_podcast_collisions_with_lock(
    pool: &SqlitePool,
    write_lock: &WriteLock,
) -> Result<PodcastCollisionRepairReport> {
    // Scan and mutate inside one serialized `WriteTx` to avoid TOCTOU races with concurrent polls.
    let now = now_utc();
    let mut tx = begin_write(pool, write_lock).await?;
    let (plans, report) = plan_podcast_collision_repairs_in_conn(tx.conn(), false).await?;
    if plans.is_empty() {
        tx.commit().await?;
        return Ok(report);
    }

    for plan in plans {
        sqlx::query(
            "DELETE FROM entry_identifiers
             WHERE entry_id = ? AND scheme = ? AND value != ?",
        )
        .bind(&plan.entry_id)
        .bind(SCHEME_FEED_GUID)
        .bind(&plan.keep_guid)
        .execute(tx.conn())
        .await?;

        sqlx::query("DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'")
            .bind(&plan.entry_id)
            .execute(tx.conn())
            .await?;

        for feed_id in plan.detach_feeds {
            let del = sqlx::query(
                "DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(&feed_id)
            .bind(&plan.entry_id)
            .execute(tx.conn())
            .await?;
            if del.rows_affected() > 0 {
                let nat_key = collection_entry_natural_key(&feed_id, &plan.entry_id);
                SyncRepo::record_tombstone(
                    &mut tx,
                    ActivityEntityType::CollectionEntry,
                    &nat_key,
                    now,
                )
                .await?;
            }
        }

        let entry_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entries
             SET url_match_key = NULL,
                 updated_at = ?,
                 hlc = ?
             WHERE id = ?",
        )
        .bind(now)
        .bind(&entry_hlc)
        .bind(&plan.entry_id)
        .execute(tx.conn())
        .await?;
    }
    tx.commit().await?;
    Ok(report)
}

/// Returns `(chosen_feed_guid, confident_owner)` where `confident_owner` is `true` when the
/// chosen GUID came from an exact deterministic ID match, a URL/enclosure evidence match, or the
/// entry's earliest linked feed (so cross-feed detachment never evicts an earlier GUID-less owner).
fn select_primary_feed_guid(
    entry_id: &str,
    entry_url: Option<&str>,
    media_urls: &[String],
    guids: &[String],
    linked_feeds: &[String],
    feed_urls_by_id: &HashMap<String, String>,
) -> (String, bool) {
    // Always prefer real RSS GUIDs over synthetic AntennaPod `ap-fallback:` identifiers when any
    // non-fallback GUID is present.
    let real_guids: Vec<&String> =
        guids.iter().filter(|g| !roche_core::feeds::is_antennapod_fallback_feed_guid(g)).collect();
    let candidates: Vec<&String> =
        if real_guids.is_empty() { guids.iter().collect() } else { real_guids };

    if let Some(exact) = candidates.iter().find(|g| {
        g.split_once(':').is_some_and(|(fid, raw_guid)| {
            feed_urls_by_id
                .get(fid)
                .is_some_and(|fu| deterministic_feed_guid_item_id(fu, raw_guid) == entry_id)
        })
    }) {
        return ((*exact).clone(), true);
    }

    let canon_entry_url = entry_url.map(canonicalize_sync_url);
    if let Some(by_url_or_media) = candidates.iter().find(|g| {
        g.split_once(':').is_some_and(|(_, raw_guid)| {
            let raw = raw_guid.trim();
            if raw.len() < 8 {
                return false;
            }
            let matches_entry_url = canon_entry_url
                .as_deref()
                .is_some_and(|cu| !cu.is_empty() && canonicalize_sync_url(raw) == cu);
            let matches_media = media_urls.iter().any(|mu| {
                mu.contains(raw)
                    || (!mu.is_empty() && canonicalize_sync_url(raw) == canonicalize_sync_url(mu))
            });
            matches_entry_url || matches_media
        })
    }) {
        return ((*by_url_or_media).clone(), true);
    }

    if let Some(primary_feed) = linked_feeds.first() {
        let prefix = format!("{primary_feed}:");
        if let Some(by_feed) = candidates.iter().find(|g| g.starts_with(&prefix)) {
            return ((*by_feed).clone(), true);
        }
    }
    (candidates[0].clone(), false)
}
