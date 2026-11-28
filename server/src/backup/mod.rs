mod io;
mod media_mirror;
mod restore;
mod retention;
mod snapshot;
#[cfg(test)]
mod tests;
mod verify;

use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::Result;
use chrono::{DateTime, Utc};

pub use self::{
    restore::restore_backup_file,
    retention::{
        format_backup_filename, is_backup_due, list_backups, parse_backup_filename, plan_retention,
        prune_backups,
    },
    snapshot::{
        create_backup_from_db_with_cancel, create_backup_from_path,
        run_periodic_backup_if_due_with_cancel,
    },
    verify::verify_backup_file,
};
use crate::{config::BackupConfig, util::fs_perms::normalize_lexical};

const BACKUP_TMP_PREFIX: &str = ".tmp-roche-backup-";
const MIRROR_TMP_PREFIX: &str = ".tmp-mirror-";
const SQLITE_SIDECAR_SUFFIXES: [&str; 3] = ["-wal", "-shm", "-journal"];
const STALE_TMP_MAX_AGE: Duration = Duration::from_secs(3600);

/// Grandfather-Father-Son retention counts for managed backups.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RetentionPolicy {
    pub keep_daily: usize,
    pub keep_weekly: usize,
    pub keep_monthly: usize,
}

impl RetentionPolicy {
    #[must_use]
    pub const fn from_config(cfg: &BackupConfig) -> Self {
        Self {
            keep_daily: cfg.keep_daily,
            keep_weekly: cfg.keep_weekly,
            keep_monthly: cfg.keep_monthly,
        }
    }
}

/// Retention bucket(s) that caused a managed backup to be preserved.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum RetentionTier {
    Latest,
    Daily,
    Weekly,
    Monthly,
}

impl RetentionTier {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Latest => "latest",
            Self::Daily => "daily",
            Self::Weekly => "weekly",
            Self::Monthly => "monthly",
        }
    }
}

/// Metadata for a managed backup file discovered in a backup directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackupEntry {
    pub path: PathBuf,
    pub file_name: String,
    pub timestamp: DateTime<Utc>,
    pub size_bytes: u64,
    pub compressed: bool,
}

/// A managed backup paired with the retention tier(s) preserving it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RetainedBackup {
    pub entry: BackupEntry,
    pub tiers: Vec<RetentionTier>,
}

/// Planned retention split for a backup directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RetentionPlan {
    pub keep: Vec<RetainedBackup>,
    pub prune: Vec<BackupEntry>,
}

/// Summary of an optional incremental `media/` mirror run.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MediaMirrorStats {
    pub dest_dir: PathBuf,
    pub copied_files: usize,
    pub skipped_files: usize,
    pub removed_files: usize,
    pub total_bytes: u64,
}

/// Result of creating a database backup (and optional pruning / media mirror).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackupOutcome {
    pub path: PathBuf,
    pub timestamp: DateTime<Utc>,
    pub uncompressed_bytes: u64,
    pub final_bytes: u64,
    pub compressed: bool,
    pub pruned: Vec<PathBuf>,
    pub media: Option<MediaMirrorStats>,
}

/// Result of verifying a backup archive.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VerifyOutcome {
    pub path: PathBuf,
    pub compressed: bool,
    pub archive_bytes: u64,
    pub database_bytes: u64,
    pub entry_count: i64,
}

/// Result of restoring a backup archive into a target database path.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RestoreOutcome {
    pub source_path: PathBuf,
    pub target_path: PathBuf,
    pub database_bytes: u64,
    pub entry_count: i64,
    pub removed_sidecars: Vec<PathBuf>,
}

/// Options for running a backup via the CLI or background worker.
#[derive(Debug, Clone)]
pub struct BackupOptions {
    pub backup_dir: PathBuf,
    pub explicit_output: Option<PathBuf>,
    pub compress: bool,
    pub compression_level: i32,
    pub prune: bool,
    pub retention: RetentionPolicy,
    pub include_media: bool,
    pub media_dir: PathBuf,
}

impl BackupOptions {
    #[must_use]
    pub fn from_config(cfg: &crate::config::Config) -> Self {
        Self {
            backup_dir: cfg.backup.dir.clone(),
            explicit_output: None,
            compress: cfg.backup.compress,
            compression_level: cfg.backup.compression_level,
            prune: true,
            retention: RetentionPolicy::from_config(&cfg.backup),
            include_media: cfg.backup.include_media,
            media_dir: cfg.storage.media_dir.clone(),
        }
    }
}

/// Validates that a managed `backup_dir` is non-empty and does not overlap `database_path` or `media_dir`.
///
/// Checks containment in both directions so neither `backup.dir == storage.data_dir` nor nesting
/// `backup.dir` inside `storage.media_dir` is allowed.
pub fn validate_backup_dir(
    backup_dir: &Path,
    database_path: &Path,
    media_dir: &Path,
) -> Result<()> {
    if backup_dir.as_os_str().is_empty() || backup_dir.to_str().is_some_and(|s| s.trim().is_empty())
    {
        anyhow::bail!("backup.dir must not be empty");
    }
    let norm_backup = normalize_lexical(backup_dir);
    let norm_media = normalize_lexical(media_dir);
    let norm_db = normalize_lexical(database_path);
    if norm_backup == norm_media
        || norm_backup.starts_with(&norm_media)
        || norm_media.starts_with(&norm_backup)
    {
        anyhow::bail!("backup.dir must not overlap storage.media_dir");
    }
    if norm_backup == norm_db
        || norm_backup.starts_with(&norm_db)
        || norm_db.starts_with(&norm_backup)
    {
        anyhow::bail!("backup.dir must not overlap storage.database_path");
    }
    Ok(())
}
