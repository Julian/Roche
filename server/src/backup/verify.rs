use std::{fs::File, io::Read, path::Path};

use anyhow::{Context, Result};
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};

use super::{
    BACKUP_TMP_PREFIX, VerifyOutcome,
    io::{decompress_file_zstd, path_exists_no_symlink},
};
use crate::util::fs_perms::create_exclusive_private_dir;

const ZSTD_MAGIC: [u8; 4] = [0x28, 0xB5, 0x2F, 0xFD];
const SQLITE_MAGIC_PREFIX: [u8; 16] = *b"SQLite format 3\0";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum BackupFormat {
    Zstd,
    Sqlite,
}

/// Thoroughly verifies a backup file (`.db.zst` or `.db`): checks Zstandard frame checksum (if
/// compressed), SQLite `PRAGMA integrity_check`, `PRAGMA foreign_key_check`, and Roche schema.
pub async fn verify_backup_file(backup_path: &Path) -> Result<VerifyOutcome> {
    if !path_exists_no_symlink(backup_path).await? {
        anyhow::bail!("Backup file not found: {}", backup_path.display());
    }
    let archive_bytes = tokio::fs::metadata(backup_path).await?.len();
    let kind = detect_backup_format(backup_path).await?;

    match kind {
        BackupFormat::Zstd => {
            let staging_dir = std::env::temp_dir()
                .join(format!("{BACKUP_TMP_PREFIX}verify-{}", uuid::Uuid::new_v4()));
            create_exclusive_private_dir(&staging_dir).await?;
            let temp_db = staging_dir.join("verify.db");
            let res = async {
                let db_bytes =
                    decompress_file_zstd(backup_path.to_path_buf(), temp_db.clone()).await?;
                let entry_count = verify_sqlite_snapshot(&temp_db, true).await?;
                Ok(VerifyOutcome {
                    path: backup_path.to_path_buf(),
                    compressed: true,
                    archive_bytes,
                    database_bytes: db_bytes,
                    entry_count,
                })
            }
            .await;
            let _ = tokio::fs::remove_dir_all(&staging_dir).await;
            res
        }
        BackupFormat::Sqlite => {
            let entry_count = verify_sqlite_snapshot(backup_path, true).await?;
            Ok(VerifyOutcome {
                path: backup_path.to_path_buf(),
                compressed: false,
                archive_bytes,
                database_bytes: archive_bytes,
                entry_count,
            })
        }
    }
}

pub(super) async fn detect_backup_format(path: &Path) -> Result<BackupFormat> {
    let p = path.to_path_buf();
    tokio::task::spawn_blocking(move || -> Result<BackupFormat> {
        let mut f = File::open(&p)
            .with_context(|| format!("Failed to open backup file {}", p.display()))?;
        let mut header = [0u8; 16];
        let mut filled = 0usize;
        while filled < header.len() {
            match f.read(&mut header[filled..]) {
                Ok(0) => break,
                Ok(n) => filled += n,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
                Err(e) => return Err(e.into()),
            }
        }
        if filled >= ZSTD_MAGIC.len() && header[..4] == ZSTD_MAGIC {
            Ok(BackupFormat::Zstd)
        } else if filled == SQLITE_MAGIC_PREFIX.len() && header == SQLITE_MAGIC_PREFIX {
            Ok(BackupFormat::Sqlite)
        } else {
            anyhow::bail!(
                "Backup file '{}' is neither a Zstandard archive nor a SQLite 3 database",
                p.display()
            )
        }
    })
    .await
    .map_err(|e| anyhow::anyhow!("Backup format probe task failed: {e}"))?
}

pub(super) async fn verify_sqlite_snapshot(db_path: &Path, full_check: bool) -> Result<i64> {
    // Open with `immutable(true)` so cleanly-closed WAL-mode snapshots (e.g. from `sqlite3 .backup`)
    // verify cleanly without requiring `-shm` and never incorporate a stray adjacent `-wal` file.
    let opts = SqliteConnectOptions::new()
        .filename(db_path)
        .create_if_missing(false)
        .read_only(true)
        .immutable(true);
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await?;
    let res: Result<i64> = async {
        let pragma = if full_check { "PRAGMA integrity_check" } else { "PRAGMA quick_check" };
        let checks: Vec<String> = sqlx::query_scalar(pragma).fetch_all(&pool).await?;
        if checks.len() != 1 || checks[0] != "ok" {
            anyhow::bail!("SQLite {pragma} failed on {}: {}", db_path.display(), checks.join("; "));
        }

        let core_tables: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM sqlite_master
             WHERE type = 'table' AND name IN ('entries', 'sync_clock')",
        )
        .fetch_one(&pool)
        .await?;
        if core_tables < 2 {
            anyhow::bail!(
                "Database {} does not appear to be a Roche database (missing `entries` or `sync_clock` table)",
                db_path.display()
            );
        }

        if full_check {
            let violations: Vec<(String, Option<i64>, String, i64)> =
                sqlx::query_as("PRAGMA foreign_key_check").fetch_all(&pool).await?;
            if !violations.is_empty() {
                anyhow::bail!(
                    "SQLite foreign_key_check failed on {} with {} violation(s): {:?}",
                    db_path.display(),
                    violations.len(),
                    violations.first()
                );
            }
        }

        let entry_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM entries").fetch_one(&pool).await?;
        Ok(entry_count)
    }
    .await;
    pool.close().await;
    res
}
