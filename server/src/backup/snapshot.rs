use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::Result;
use roche_core::UtcDateTime;
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
use tokio_util::sync::CancellationToken;

use super::{
    BACKUP_TMP_PREFIX, BackupOptions, BackupOutcome, RetentionPolicy, SQLITE_SIDECAR_SUFFIXES,
    STALE_TMP_MAX_AGE,
    io::{
        compress_file_zstd, path_exists_no_symlink, reject_if_symlink, sync_dir_async,
        sync_file_async,
    },
    media_mirror::mirror_media_dir_with_cancel,
    retention::{
        format_backup_filename, format_backup_filename_millis, is_backup_due, prune_backups,
    },
    validate_backup_dir,
    verify::verify_sqlite_snapshot,
};
use crate::{
    config::BackupConfig,
    db::Db,
    util::{
        clock::now_utc,
        fs_perms::{
            append_path_suffix, cleanup_stale_temp_entries, create_private_tempdir_async,
            ensure_private_dir, normalize_lexical, tighten_private_file_if_exists,
        },
    },
};

/// Test convenience wrapper around [`create_backup_from_db_with_cancel`] with cancellation disabled.
#[cfg(test)]
pub(super) async fn create_backup_from_db(db: &Db, opts: &BackupOptions) -> Result<BackupOutcome> {
    create_backup_from_db_with_cancel(db, opts, CancellationToken::new()).await
}

/// Creates a live, verified backup from an active [`Db`] handle with cooperative cancellation.
pub async fn create_backup_from_db_with_cancel(
    db: &Db,
    opts: &BackupOptions,
    cancel: CancellationToken,
) -> Result<BackupOutcome> {
    create_backup_with_snapshotter(opts, None, cancel, |staging_db| async move {
        db.vacuum_into(&staging_db).await
    })
    .await
}

/// Creates a live, verified backup by connecting directly to an existing SQLite file at
/// `database_path` without creating an empty DB or running startup migrations (used by CLI).
pub async fn create_backup_from_path(
    database_path: &Path,
    opts: &BackupOptions,
) -> Result<BackupOutcome> {
    if !path_exists_no_symlink(database_path).await? {
        anyhow::bail!("Database file not found: {}", database_path.display());
    }
    if opts.explicit_output.is_none() {
        validate_backup_dir(&opts.backup_dir, database_path, &opts.media_dir)?;
    }
    let connect_opts = SqliteConnectOptions::new()
        .filename(database_path)
        .create_if_missing(false)
        .busy_timeout(Duration::from_secs(30));
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(connect_opts).await?;
    let res = create_backup_with_snapshotter(
        opts,
        Some(database_path),
        CancellationToken::new(),
        |staging_db| {
            let pool_ref = &pool;
            async move { crate::db::vacuum_into_pool(pool_ref, &staging_db).await }
        },
    )
    .await;
    pool.close().await;
    res
}

/// Test convenience wrapper around [`run_periodic_backup_if_due_with_cancel`] with cancellation disabled.
#[cfg(test)]
pub(super) async fn run_periodic_backup_if_due(
    db: &Db,
    cfg: &BackupConfig,
    media_dir: &Path,
) -> Result<Option<BackupOutcome>> {
    run_periodic_backup_if_due_with_cancel(db, cfg, media_dir, CancellationToken::new()).await
}

/// Runs an automatic periodic backup if enabled and due, honoring `cancel` during compression and
/// optional media mirroring so server shutdown stays responsive.
pub async fn run_periodic_backup_if_due_with_cancel(
    db: &Db,
    cfg: &BackupConfig,
    media_dir: &Path,
    cancel: CancellationToken,
) -> Result<Option<BackupOutcome>> {
    if !cfg.enabled || cancel.is_cancelled() {
        return Ok(None);
    }
    let now = now_utc();
    if !is_backup_due(&cfg.dir, cfg.interval_hours, now).await? {
        return Ok(None);
    }
    let opts = BackupOptions {
        backup_dir: cfg.dir.clone(),
        explicit_output: None,
        compress: cfg.compress,
        compression_level: cfg.compression_level,
        prune: true,
        retention: RetentionPolicy::from_config(cfg),
        include_media: cfg.include_media,
        media_dir: media_dir.to_path_buf(),
    };
    let outcome = create_backup_from_db_with_cancel(db, &opts, cancel).await?;
    Ok(Some(outcome))
}

async fn create_backup_with_snapshotter<F, Fut>(
    opts: &BackupOptions,
    source_database_path: Option<&Path>,
    cancel: CancellationToken,
    snapshotter: F,
) -> Result<BackupOutcome>
where
    F: FnOnce(PathBuf) -> Fut,
    Fut: std::future::Future<Output = Result<()>>,
{
    if opts.explicit_output.is_some() && opts.include_media {
        anyhow::bail!(
            "`--include-media` cannot be combined with `--output`; use `--dir <DIR>` so database snapshots and `media/` stay together"
        );
    }

    let timestamp = now_utc();
    let (target_dir, target_path, is_managed) = resolve_output_target(opts, timestamp).await?;
    if let Some(src_db) = source_database_path {
        validate_output_against_database(&target_path, src_db).await?;
    }

    // Check symlinks BEFORE touching or creating directories.
    reject_if_symlink(&target_dir).await?;
    reject_if_symlink(&target_path).await?;
    if is_managed {
        ensure_private_dir(&target_dir).await?;
    } else if !path_exists_no_symlink(&target_dir).await? {
        tokio::fs::create_dir_all(&target_dir).await?;
    }
    let _ =
        cleanup_stale_temp_entries(&target_dir, BACKUP_TMP_PREFIX, STALE_TMP_MAX_AGE, true).await;

    // Always stage inside a dedicated `0700` temp subdirectory so `VACUUM INTO` never exposes a
    // world-readable `0644` database file even when `-o` points into `/tmp` or a shared mount.
    let staging_dir =
        create_private_tempdir_async(Some(target_dir.clone()), BACKUP_TMP_PREFIX.to_owned())
            .await?;
    let staging_db = staging_dir.path().join("snapshot.db");
    let staging_zst = staging_dir.path().join("snapshot.db.zst");

    let build_res: Result<(u64, u64)> = async {
        snapshotter(staging_db.clone()).await?;
        if cancel.is_cancelled() {
            anyhow::bail!("Backup cancelled during shutdown");
        }
        strip_derived_caches_from_snapshot(&staging_db).await?;
        tighten_private_file_if_exists(&staging_db).await;
        let uncompressed_bytes = tokio::fs::metadata(&staging_db).await?.len();
        verify_sqlite_snapshot(&staging_db, false).await?;

        if opts.compress {
            let final_bytes = compress_file_zstd(
                staging_db.clone(),
                staging_zst.clone(),
                opts.compression_level,
                cancel.clone(),
            )
            .await?;
            tokio::fs::rename(&staging_zst, &target_path).await?;
            tighten_private_file_if_exists(&target_path).await;
            sync_dir_async(target_dir.clone()).await;
            Ok((uncompressed_bytes, final_bytes))
        } else {
            sync_file_async(staging_db.clone()).await?;
            tokio::fs::rename(&staging_db, &target_path).await?;
            tighten_private_file_if_exists(&target_path).await;
            sync_dir_async(target_dir.clone()).await;
            Ok((uncompressed_bytes, uncompressed_bytes))
        }
    }
    .await;

    let _ = tokio::task::spawn_blocking(move || staging_dir.close()).await;
    let (uncompressed_bytes, final_bytes) = build_res?;

    let pruned = if is_managed && opts.prune {
        let plan = prune_backups(&opts.backup_dir, opts.retention, false).await?;
        plan.prune.into_iter().map(|e| e.path).collect()
    } else {
        Vec::new()
    };

    let media = if opts.include_media {
        let media_dest = opts.backup_dir.join("media");
        Some(mirror_media_dir_with_cancel(&opts.media_dir, &media_dest, cancel).await?)
    } else {
        None
    };

    Ok(BackupOutcome {
        path: target_path,
        uncompressed_bytes,
        final_bytes,
        compressed: opts.compress,
        pruned,
        media,
    })
}

async fn resolve_output_target(
    opts: &BackupOptions,
    timestamp: UtcDateTime,
) -> Result<(PathBuf, PathBuf, bool)> {
    if let Some(ref explicit) = opts.explicit_output {
        if let Ok(meta) = tokio::fs::symlink_metadata(explicit).await {
            if meta.file_type().is_symlink() {
                anyhow::bail!(
                    "Refusing to overwrite symlinked output path: {}",
                    explicit.display()
                );
            }
            if meta.is_dir() {
                anyhow::bail!(
                    "Output path '{}' is a directory; pass a file path or use `--dir` instead",
                    explicit.display()
                );
            }
        }
        let parent = explicit
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .map_or_else(|| PathBuf::from("."), Path::to_path_buf);
        return Ok((parent, explicit.clone(), false));
    }

    let dir = opts.backup_dir.clone();
    let candidate = dir.join(format_backup_filename(timestamp, opts.compress));
    let final_path = if path_exists_no_symlink(&candidate).await? {
        dir.join(format_backup_filename_millis(timestamp, opts.compress))
    } else {
        candidate
    };
    Ok((dir, final_path, true))
}

async fn validate_output_against_database(target_path: &Path, database_path: &Path) -> Result<()> {
    let norm_target = normalize_lexical(target_path);
    let mut forbidden = vec![normalize_lexical(database_path)];
    for suffix in SQLITE_SIDECAR_SUFFIXES {
        forbidden.push(normalize_lexical(&append_path_suffix(database_path, suffix)));
    }
    if forbidden.iter().any(|p| p == &norm_target) {
        anyhow::bail!(
            "Refusing to write backup over live database or SQLite sidecar: {}",
            target_path.display()
        );
    }
    if let (Ok(canon_target), Ok(canon_db)) =
        (tokio::fs::canonicalize(target_path).await, tokio::fs::canonicalize(database_path).await)
        && canon_target == canon_db
    {
        anyhow::bail!("Refusing to write backup over live database: {}", target_path.display());
    }
    Ok(())
}

/// Clears local-only derived caches (`ep_component_cache`, `entry_familiarity_cache`, and
/// `entry_familiarity_cache_meta`) from the staged backup snapshot before compression so backups
/// stay lean and caches are transparently rebuilt on restore.
async fn strip_derived_caches_from_snapshot(staging_db: &Path) -> Result<()> {
    let connect_opts = SqliteConnectOptions::new()
        .filename(staging_db)
        .create_if_missing(false)
        .journal_mode(sqlx::sqlite::SqliteJournalMode::Delete)
        .busy_timeout(Duration::from_secs(10));
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(connect_opts).await?;
    let res: Result<()> = async {
        let mut deleted_any = false;
        for (cache_table, delete_sql) in [
            ("ep_component_cache", "DELETE FROM ep_component_cache"),
            ("entry_familiarity_cache", "DELETE FROM entry_familiarity_cache"),
            ("entry_familiarity_cache_meta", "DELETE FROM entry_familiarity_cache_meta"),
        ] {
            let exists: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
            )
            .bind(cache_table)
            .fetch_one(&pool)
            .await?;
            if exists > 0 {
                let deleted = sqlx::query(delete_sql).execute(&pool).await?;
                if deleted.rows_affected() > 0 {
                    deleted_any = true;
                }
            }
        }
        if deleted_any {
            // Under `auto_vacuum = INCREMENTAL (2)`, reclaim the few freed cache pages in
            // milliseconds instead of rewriting the entire snapshot with a second `VACUUM`.
            let auto_vacuum: i64 =
                sqlx::query_scalar("PRAGMA auto_vacuum").fetch_one(&pool).await?;
            if auto_vacuum == 2 {
                sqlx::query("PRAGMA incremental_vacuum").execute(&pool).await?;
            } else {
                sqlx::query("VACUUM").execute(&pool).await?;
            }
        }
        Ok(())
    }
    .await;
    pool.close().await;
    res
}
