use std::{
    collections::{BTreeMap, HashSet},
    path::Path,
};

use anyhow::{Context, Result};
use jiff::{civil::Date, fmt::strtime};
use roche_core::{UtcDateTime, time::days_between_dates};

use super::{
    BACKUP_TMP_PREFIX, BackupEntry, RetainedBackup, RetentionPlan, RetentionPolicy, RetentionTier,
    STALE_TMP_MAX_AGE,
    io::{path_exists_no_symlink, reject_if_symlink, sync_dir_async},
};
use crate::util::fs_perms::cleanup_stale_temp_entries;

const BACKUP_FILE_PREFIX: &str = "roche-";
const EXT_DB: &str = ".db";
const EXT_DB_ZST: &str = ".db.zst";

/// Formats a managed backup filename for `timestamp` (UTC).
#[must_use]
pub fn format_backup_filename(timestamp: UtcDateTime, compressed: bool) -> String {
    let ext = if compressed { EXT_DB_ZST } else { EXT_DB };
    format!("{BACKUP_FILE_PREFIX}{}{ext}", timestamp.format_utc("%Y-%m-%dT%H-%M-%SZ"))
}

/// Formats a managed backup filename with millisecond precision when a same-second filename exists.
#[must_use]
pub(super) fn format_backup_filename_millis(timestamp: UtcDateTime, compressed: bool) -> String {
    let ext = if compressed { EXT_DB_ZST } else { EXT_DB };
    format!("{BACKUP_FILE_PREFIX}{}{ext}", timestamp.format_utc("%Y-%m-%dT%H-%M-%S-%3fZ"))
}

/// Parses a managed Roche backup filename (`roche-YYYY-MM-DDTHH-MM-SSZ.db[.zst]` or millisecond variant).
#[must_use]
pub fn parse_backup_filename(file_name: &str) -> Option<(UtcDateTime, bool)> {
    let rest = file_name.strip_prefix(BACKUP_FILE_PREFIX)?;
    let (ts_part, compressed) = if let Some(s) = rest.strip_suffix(EXT_DB_ZST) {
        (s, true)
    } else {
        (rest.strip_suffix(EXT_DB)?, false)
    };

    let civil_dt = if ts_part.len() == 20 {
        strtime::parse("%Y-%m-%dT%H-%M-%SZ", ts_part).ok()?.to_datetime().ok()?
    } else if ts_part.len() == 24
        && ts_part.as_bytes()[19] == b'-'
        && ts_part.as_bytes()[23] == b'Z'
        && ts_part.as_bytes()[20..23].iter().all(u8::is_ascii_digit)
    {
        strtime::parse("%Y-%m-%dT%H-%M-%S-%3fZ", ts_part).ok()?.to_datetime().ok()?
    } else {
        return None;
    };
    Some((UtcDateTime::from_utc_datetime(civil_dt)?, compressed))
}

/// Plans which managed backups to retain and prune under a non-overlapping calendar GFS policy:
/// - **Latest**: the newest backup is always preserved even if `keep_daily == 0`.
/// - **Daily (`keep_daily`)**: newest backup on each of the `keep_daily` most recent distinct UTC days.
/// - **Weekly (`keep_weekly`)**: newest backup from each of the `keep_weekly` most recent distinct
///   ISO weeks whose newest backup is not already preserved by a finer tier.
/// - **Monthly (`keep_monthly`)**: newest backup from each of the `keep_monthly` most recent
///   distinct calendar months whose newest backup is not already preserved by a finer tier and is
///   at least `keep_weekly * 7` days old relative to the newest backup.
///
/// Anchoring retention relative to the newest backup rather than wall-clock time ensures an offline
/// host never deletes its remaining history upon waking up, while multi-slot weekly/monthly counts
/// advance across ISO-week and calendar-month boundaries without history cliffs.
#[must_use]
pub fn plan_retention(entries: &[BackupEntry], policy: RetentionPolicy) -> RetentionPlan {
    if entries.is_empty() {
        return RetentionPlan { keep: Vec::new(), prune: Vec::new() };
    }

    let mut ordered_indices: Vec<usize> = (0..entries.len()).collect();
    ordered_indices.sort_by(|&a, &b| {
        entries[b]
            .timestamp
            .cmp(&entries[a].timestamp)
            .then_with(|| entries[b].file_name.cmp(&entries[a].file_name))
    });

    let newest_idx = ordered_indices[0];
    let anchor_date = entries[newest_idx].timestamp.date_utc();
    let mut tiers_by_idx: BTreeMap<usize, Vec<RetentionTier>> = BTreeMap::new();

    // 1. Daily tier (and unconditional protection of newest_idx when keep_daily == 0).
    if policy.keep_daily > 0 {
        let mut seen_days: HashSet<Date> = HashSet::with_capacity(policy.keep_daily);
        for &idx in &ordered_indices {
            let day = entries[idx].timestamp.date_utc();
            if seen_days.insert(day) {
                add_tier(&mut tiers_by_idx, idx, RetentionTier::Daily);
                if seen_days.len() >= policy.keep_daily {
                    break;
                }
            }
        }
    } else {
        add_tier(&mut tiers_by_idx, newest_idx, RetentionTier::Latest);
    }

    // 2. Weekly tier: newest backup from each distinct ISO week not already covered by Daily/Latest.
    if policy.keep_weekly > 0 {
        let mut seen_weeks: HashSet<(i32, u32)> = HashSet::new();
        let mut kept_weeks = 0usize;
        for &idx in &ordered_indices {
            if !seen_weeks.insert(entries[idx].timestamp.iso_week_year_and_week()) {
                continue;
            }
            if tiers_by_idx.contains_key(&idx) {
                continue;
            }
            add_tier(&mut tiers_by_idx, idx, RetentionTier::Weekly);
            kept_weeks += 1;
            if kept_weeks >= policy.keep_weekly {
                break;
            }
        }
    }

    // 3. Monthly tier: newest backup from each distinct calendar month not already covered by
    //    Daily/Weekly, spaced past the weekly span (`keep_weekly * 7` days) to avoid age inversion.
    if policy.keep_monthly > 0 {
        let min_monthly_age =
            i64::try_from(policy.keep_weekly).unwrap_or(i64::MAX / 7).saturating_mul(7);
        let mut seen_months: HashSet<(i16, i8)> = HashSet::new();
        let mut kept_months = 0usize;
        for &idx in &ordered_indices {
            let date = entries[idx].timestamp.date_utc();
            let month_key = (date.year(), date.month());
            if seen_months.contains(&month_key) {
                continue;
            }
            if tiers_by_idx.contains_key(&idx) {
                // Month is already represented by a finer tier (Daily/Weekly); skip this month.
                seen_months.insert(month_key);
                continue;
            }
            let age_days = days_between_dates(anchor_date, date);
            if age_days < min_monthly_age {
                continue;
            }
            seen_months.insert(month_key);
            add_tier(&mut tiers_by_idx, idx, RetentionTier::Monthly);
            kept_months += 1;
            if kept_months >= policy.keep_monthly {
                break;
            }
        }
    }

    let mut keep = Vec::with_capacity(tiers_by_idx.len());
    let mut prune = Vec::new();
    for &idx in &ordered_indices {
        if let Some(tiers) = tiers_by_idx.remove(&idx) {
            keep.push(RetainedBackup { entry: entries[idx].clone(), tiers });
        } else {
            prune.push(entries[idx].clone());
        }
    }
    prune.reverse(); // oldest-first for deterministic removal order

    RetentionPlan { keep, prune }
}

fn add_tier(map: &mut BTreeMap<usize, Vec<RetentionTier>>, idx: usize, tier: RetentionTier) {
    let tiers = map.entry(idx).or_default();
    if !tiers.contains(&tier) {
        tiers.push(tier);
    }
}

/// Lists all valid managed Roche backup files in `backup_dir`, ordered newest-first.
pub async fn list_backups(backup_dir: &Path) -> Result<Vec<BackupEntry>> {
    match tokio::fs::symlink_metadata(backup_dir).await {
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                anyhow::bail!(
                    "Refusing to follow symlinked backup directory: {}",
                    backup_dir.display()
                );
            }
            if !meta.is_dir() {
                anyhow::bail!("Backup directory path is not a directory: {}", backup_dir.display());
            }
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => {
            return Err(e).with_context(|| {
                format!("Failed to inspect backup directory {}", backup_dir.display())
            });
        }
    }

    let mut rd = tokio::fs::read_dir(backup_dir)
        .await
        .with_context(|| format!("Failed to read backup directory {}", backup_dir.display()))?;
    let mut entries = Vec::new();
    while let Some(dir_entry) = rd.next_entry().await? {
        let Ok(ft) = dir_entry.file_type().await else {
            continue;
        };
        if ft.is_symlink() || !ft.is_file() {
            continue;
        }
        let file_name = dir_entry.file_name().to_string_lossy().into_owned();
        let Some((timestamp, _)) = parse_backup_filename(&file_name) else {
            continue;
        };
        let size_bytes = dir_entry.metadata().await.map_or(0, |m| m.len());
        entries.push(BackupEntry { path: dir_entry.path(), file_name, timestamp, size_bytes });
    }
    entries
        .sort_by(|a, b| b.timestamp.cmp(&a.timestamp).then_with(|| b.file_name.cmp(&a.file_name)));
    Ok(entries)
}

/// Returns `true` if no managed backup exists in `backup_dir` or the newest one is at least
/// `interval_hours` old relative to `now`.
pub async fn is_backup_due(
    backup_dir: &Path,
    interval_hours: u64,
    now: UtcDateTime,
) -> Result<bool> {
    let existing = list_backups(backup_dir).await?;
    let Some(newest) = existing.first() else {
        return Ok(true);
    };
    let elapsed_secs = now.duration_since(newest.timestamp).as_secs();
    let threshold_secs = i64::try_from(interval_hours.saturating_mul(3600)).unwrap_or(i64::MAX);
    Ok(elapsed_secs >= threshold_secs)
}

/// Runs GFS retention pruning on `backup_dir`, deleting pruned backup files unless `dry_run` is set.
pub async fn prune_backups(
    backup_dir: &Path,
    policy: RetentionPolicy,
    dry_run: bool,
) -> Result<RetentionPlan> {
    let entries = list_backups(backup_dir).await?;
    let plan = plan_retention(&entries, policy);
    if !dry_run {
        if path_exists_no_symlink(backup_dir).await? {
            let _ =
                cleanup_stale_temp_entries(backup_dir, BACKUP_TMP_PREFIX, STALE_TMP_MAX_AGE, true)
                    .await;
        }
        for item in &plan.prune {
            reject_if_symlink(&item.path).await?;
            match tokio::fs::remove_file(&item.path).await {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => {
                    return Err(e).with_context(|| {
                        format!("Failed to remove pruned backup {}", item.path.display())
                    });
                }
            }
        }
        if !plan.prune.is_empty() {
            sync_dir_async(backup_dir.to_path_buf()).await;
        }
    }
    Ok(plan)
}
