use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result};
use sqlx::sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions};

use super::{
    BACKUP_TMP_PREFIX, RestoreOutcome, SQLITE_SIDECAR_SUFFIXES,
    io::{
        copy_private_file_synced, decompress_file_zstd, path_exists_no_symlink, reject_if_symlink,
        sync_dir_async, sync_file_async,
    },
    verify::{BackupFormat, detect_backup_format, verify_sqlite_snapshot},
};
use crate::util::fs_perms::{
    append_path_suffix, create_exclusive_private_dir, ensure_private_dir, normalize_lexical,
    tighten_private_file_if_exists,
};

/// Verifies and atomically restores a `.db.zst` or `.db` backup into `target_db_path`.
///
/// Advances `sync_clock.restore_epoch` so peers automatically re-sync cleanly, refuses to overwrite
/// a live locked database, and stashes existing `-wal`/`-shm`/`-journal` sidecars with rollback
/// protection if the final rename fails. Always stop `roche serve` before restoring a live DB.
pub async fn restore_backup_file(
    backup_path: &Path,
    target_db_path: &Path,
    force: bool,
) -> Result<RestoreOutcome> {
    if !path_exists_no_symlink(backup_path).await? {
        anyhow::bail!("Backup file not found: {}", backup_path.display());
    }
    let (target_exists, parent, initial_sidecars) =
        inspect_restore_target_and_sidecars(backup_path, target_db_path, force).await?;

    let staging_dir = parent.join(format!("{BACKUP_TMP_PREFIX}restore-{}", uuid::Uuid::new_v4()));
    create_exclusive_private_dir(&staging_dir).await?;
    let staging_db = staging_dir.join("restored.db");
    let kind = detect_backup_format(backup_path).await?;

    let prep_res: Result<(u64, i64)> = async {
        match kind {
            BackupFormat::Zstd => {
                let _ = decompress_file_zstd(backup_path.to_path_buf(), staging_db.clone()).await?;
            }
            BackupFormat::Sqlite => {
                let _ =
                    copy_private_file_synced(backup_path.to_path_buf(), staging_db.clone()).await?;
            }
        }
        let entry_count = verify_sqlite_snapshot(&staging_db, true).await?;
        bump_restore_epoch_in_staged_db(&staging_db).await?;
        sync_file_async(staging_db.clone()).await?;
        let db_bytes = tokio::fs::metadata(&staging_db).await?.len();
        Ok((db_bytes, entry_count))
    }
    .await;

    let (database_bytes, entry_count) = match prep_res {
        Ok(res) => res,
        Err(err) => {
            let _ = tokio::fs::remove_dir_all(&staging_dir).await;
            return Err(err);
        }
    };

    // Guard against restoring over a database held open by `roche serve` (even an idle WAL pool)
    // AFTER backup verification passes so corrupt backups never touch the target database.
    if target_exists && let Err(err) = probe_target_db_not_locked(target_db_path).await {
        let _ = tokio::fs::remove_dir_all(&staging_dir).await;
        return Err(err);
    }

    // Re-scan remaining SQLite sidecars AFTER the lock probe closes (since `journal_mode=DELETE`
    // checkpoints & unlinks WAL/SHM on a closed real WAL DB), then stash any remaining sidecars
    // into `staging_dir` so they can be restored cleanly if the final rename fails.
    let remaining_sidecars = match collect_existing_sidecars(target_db_path).await {
        Ok(list) => list,
        Err(err) => {
            let _ = tokio::fs::remove_dir_all(&staging_dir).await;
            return Err(err);
        }
    };
    let mut stashed_sidecars: Vec<(PathBuf, PathBuf)> = Vec::new();
    for (suffix, orig_path) in remaining_sidecars {
        let stash_path = staging_dir.join(format!("old-sidecar{suffix}"));
        match tokio::fs::rename(&orig_path, &stash_path).await {
            Ok(()) => stashed_sidecars.push((orig_path, stash_path)),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
            Err(err) => {
                rollback_stashed_sidecars(&stashed_sidecars).await;
                let _ = tokio::fs::remove_dir_all(&staging_dir).await;
                return Err(err).with_context(|| {
                    format!("Failed to move stale SQLite sidecar {}", orig_path.display())
                });
            }
        }
    }

    if let Err(err) = tokio::fs::rename(&staging_db, target_db_path).await {
        rollback_stashed_sidecars(&stashed_sidecars).await;
        let _ = tokio::fs::remove_dir_all(&staging_dir).await;
        return Err(err).with_context(|| {
            format!("Failed to replace target database {}", target_db_path.display())
        });
    }

    let mut removed_sidecars: Vec<PathBuf> = Vec::new();
    for (_, path) in initial_sidecars {
        if !tokio::fs::try_exists(&path).await.unwrap_or(false) {
            removed_sidecars.push(path);
        }
    }
    for (orig, _) in stashed_sidecars {
        if !removed_sidecars.contains(&orig) {
            removed_sidecars.push(orig);
        }
    }
    let _ = tokio::fs::remove_dir_all(&staging_dir).await;
    tighten_private_file_if_exists(target_db_path).await;
    sync_dir_async(parent).await;

    Ok(RestoreOutcome {
        source_path: backup_path.to_path_buf(),
        target_path: target_db_path.to_path_buf(),
        database_bytes,
        entry_count,
        removed_sidecars,
    })
}

async fn inspect_restore_target_and_sidecars(
    backup_path: &Path,
    target_db_path: &Path,
    force: bool,
) -> Result<(bool, PathBuf, Vec<(&'static str, PathBuf)>)> {
    let target_exists = match tokio::fs::symlink_metadata(target_db_path).await {
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                anyhow::bail!(
                    "Refusing to overwrite symlinked target database: {}",
                    target_db_path.display()
                );
            }
            if meta.is_dir() {
                anyhow::bail!("Target database path is a directory: {}", target_db_path.display());
            }
            true
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
        Err(e) => {
            return Err(e).with_context(|| {
                format!("Failed to inspect target database path {}", target_db_path.display())
            });
        }
    };

    if target_exists && !force {
        anyhow::bail!(
            "Target database already exists at {}. Stop `roche serve` and pass `--force` to overwrite it.",
            target_db_path.display()
        );
    }

    let canon_same = target_exists
        && matches!(
            (
                tokio::fs::canonicalize(backup_path).await,
                tokio::fs::canonicalize(target_db_path).await,
            ),
            (Ok(a), Ok(b)) if a == b
        );
    if normalize_lexical(backup_path) == normalize_lexical(target_db_path) || canon_same {
        anyhow::bail!(
            "Backup file '{}' and target database path refer to the same file",
            backup_path.display()
        );
    }

    let parent = target_db_path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .map_or_else(|| PathBuf::from("."), Path::to_path_buf);
    reject_if_symlink(&parent).await?;
    ensure_private_dir(&parent).await?;

    // Inspect all SQLite sidecars upfront (rejecting even dangling symlinks or directories).
    let existing_sidecars = collect_existing_sidecars(target_db_path).await?;
    Ok((target_exists, parent, existing_sidecars))
}

async fn collect_existing_sidecars(target_db_path: &Path) -> Result<Vec<(&'static str, PathBuf)>> {
    let mut existing_sidecars = Vec::new();
    for suffix in SQLITE_SIDECAR_SUFFIXES {
        let sidecar = append_path_suffix(target_db_path, suffix);
        match tokio::fs::symlink_metadata(&sidecar).await {
            Ok(meta) => {
                if meta.file_type().is_symlink() {
                    anyhow::bail!(
                        "Refusing to follow symlinked SQLite sidecar: {}",
                        sidecar.display()
                    );
                }
                if !meta.is_file() {
                    anyhow::bail!(
                        "SQLite sidecar path is not a regular file: {}",
                        sidecar.display()
                    );
                }
                existing_sidecars.push((suffix, sidecar));
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => {
                return Err(e).with_context(|| {
                    format!("Failed to inspect SQLite sidecar {}", sidecar.display())
                });
            }
        }
    }
    Ok(existing_sidecars)
}

async fn rollback_stashed_sidecars(stashed: &[(PathBuf, PathBuf)]) {
    for (orig_path, stash_path) in stashed.iter().rev() {
        let _ = tokio::fs::rename(stash_path, orig_path).await;
    }
}

async fn probe_target_db_not_locked(target_db_path: &Path) -> Result<()> {
    // Switching `journal_mode = DELETE` with `busy_timeout(0)` acquires an exclusive lock on
    // `WAL_DMS` (`sqlite3WalClose`), catching even an idle running `roche serve` WAL pool.
    let opts = SqliteConnectOptions::new()
        .filename(target_db_path)
        .create_if_missing(false)
        .journal_mode(SqliteJournalMode::Delete)
        .busy_timeout(Duration::ZERO);
    let pool = match SqlitePoolOptions::new().max_connections(1).connect_with(opts).await {
        Ok(pool) => pool,
        Err(e) if is_sqlite_busy_or_locked(&e) => {
            anyhow::bail!(
                "Target database {} is currently in use (locked); stop `roche serve` before restoring",
                target_db_path.display()
            );
        }
        Err(_) => {
            // Unopenable / corrupted DB file is fine to overwrite during restore.
            return Ok(());
        }
    };
    let probe_res: Result<()> = async {
        let mut conn = match pool.acquire().await {
            Ok(c) => c,
            Err(e) if is_sqlite_busy_or_locked(&e) => {
                anyhow::bail!(
                    "Target database {} is currently in use (locked); stop `roche serve` before restoring",
                    target_db_path.display()
                );
            }
            Err(_) => return Ok(()),
        };
        if let Err(e) = sqlx::query("PRAGMA locking_mode = EXCLUSIVE").execute(&mut *conn).await {
            if is_sqlite_busy_or_locked(&e) {
                anyhow::bail!(
                    "Target database {} is currently in use (locked); stop `roche serve` before restoring",
                    target_db_path.display()
                );
            }
            return Ok(());
        }
        match sqlx::query("BEGIN EXCLUSIVE").execute(&mut *conn).await {
            Ok(_) => {
                let _ = sqlx::query("ROLLBACK").execute(&mut *conn).await;
                Ok(())
            }
            Err(e) if is_sqlite_busy_or_locked(&e) => {
                anyhow::bail!(
                    "Target database {} is currently in use (locked); stop `roche serve` before restoring",
                    target_db_path.display()
                );
            }
            Err(_) => Ok(()),
        }
    }
    .await;
    pool.close().await;
    probe_res
}

fn is_sqlite_busy_or_locked(err: &sqlx::Error) -> bool {
    if let sqlx::Error::Database(db_err) = err
        && matches!(db_err.code().as_deref(), Some("5" | "6" | "261" | "517"))
    {
        return true;
    }
    let msg = err.to_string().to_ascii_lowercase();
    msg.contains("database is locked") || msg.contains("database is busy")
}

async fn bump_restore_epoch_in_staged_db(staging_db: &Path) -> Result<()> {
    let opts = SqliteConnectOptions::new()
        .filename(staging_db)
        .create_if_missing(false)
        .journal_mode(SqliteJournalMode::Delete)
        .busy_timeout(Duration::from_secs(10));
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await?;
    let res: Result<()> = async {
        let has_col: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM pragma_table_info('sync_clock') WHERE name = 'restore_epoch' LIMIT 1",
        )
        .fetch_optional(&pool)
        .await?;
        if has_col.is_none() {
            sqlx::migrate!("./migrations").run(&pool).await?;
        }
        sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
            .execute(&pool)
            .await?;
        Ok(())
    }
    .await;
    pool.close().await;
    res
}
