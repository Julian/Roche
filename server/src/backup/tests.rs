#![expect(clippy::unwrap_used)]

use jiff::SignedDuration;
use roche_core::{
    UtcDateTime,
    time::{days_between_dates, duration_days},
};
use url::Url;

use super::{
    media_mirror::mirror_media_dir,
    retention::format_backup_filename_millis,
    snapshot::{create_backup_from_db, run_periodic_backup_if_due},
    *,
};
use crate::{
    config::BackupConfig,
    db::{Db, NewItem},
    domain::ContentType,
    util::{clock::now_utc, fs_perms::append_path_suffix},
};

fn fake_entry(year: i32, month: u32, day: u32, hour: u32) -> BackupEntry {
    let ts = UtcDateTime::from_ymd_hms(year, month, day, hour, 0, 0).unwrap();
    let file_name = format_backup_filename(ts, true);
    BackupEntry { path: PathBuf::from(&file_name), file_name, timestamp: ts, size_bytes: 1024 }
}

fn simulate_daily_backups(
    start: UtcDateTime,
    days: i64,
    policy: RetentionPolicy,
) -> Vec<(i64, Vec<i64>)> {
    let mut on_disk: Vec<BackupEntry> = Vec::new();
    let mut snapshots = Vec::new();
    for day in 0..days {
        let ts = start + duration_days(day);
        let file_name = format_backup_filename(ts, true);
        let entry = BackupEntry {
            path: PathBuf::from(&file_name),
            file_name: file_name.clone(),
            timestamp: ts,
            size_bytes: 1024,
        };
        on_disk.push(entry);
        let plan = plan_retention(&on_disk, policy);
        // Newly created backup must NEVER be immediately pruned (even when keep_daily == 0).
        assert!(
            plan.keep.iter().any(|r| r.entry.file_name == file_name),
            "day {day}: freshly created backup {file_name} was pruned under {policy:?}"
        );
        on_disk = plan.keep.iter().map(|r| r.entry.clone()).collect();
        let anchor_date = ts.date_utc();
        let ages: Vec<i64> = on_disk
            .iter()
            .map(|e| days_between_dates(anchor_date, e.timestamp.date_utc()))
            .collect();
        snapshots.push((day, ages));
    }
    snapshots
}

#[test]
fn test_filename_roundtrip_seconds_and_millis() {
    let ts = UtcDateTime::from_ymd_hms(2026, 11, 24, 10, 48, 19).unwrap();
    let zst = format_backup_filename(ts, true);
    assert_eq!(zst, "roche-2026-11-24T10-48-19Z.db.zst");
    assert_eq!(parse_backup_filename(&zst), Some((ts, true)));

    let raw = format_backup_filename(ts, false);
    assert_eq!(raw, "roche-2026-11-24T10-48-19Z.db");
    assert_eq!(parse_backup_filename(&raw), Some((ts, false)));

    let millis = format_backup_filename_millis(ts + SignedDuration::from_millis(42), true);
    assert_eq!(millis, "roche-2026-11-24T10-48-19-042Z.db.zst");
    let parsed = parse_backup_filename(&millis).unwrap();
    assert_eq!(parsed.0, ts + SignedDuration::from_millis(42));
    assert!(parsed.1);

    assert_eq!(parse_backup_filename("notes.txt"), None);
    assert_eq!(parse_backup_filename(".tmp-roche-backup-123.db"), None);
    assert_eq!(parse_backup_filename("roche-invalid.db.zst"), None);
}

#[test]
fn test_gfs_retention_180_day_simulations_across_policies() {
    let start = UtcDateTime::from_ymd_hms(2026, 1, 1, 3, 0, 0).unwrap();

    // 1. Default policy: last 3 days + 1 weekly + 1 monthly (max 5 files, steady ages).
    let default_policy = RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 };
    for (day, ages) in simulate_daily_backups(start, 180, default_policy) {
        assert!(ages.len() <= 5, "day {day}: expected <= 5 files, got {ages:?}");
        if day >= 2 {
            assert!(ages.contains(&0) && ages.contains(&1) && ages.contains(&2));
        }
        if day >= 14 {
            assert!(
                ages.iter().any(|&a| (3..=13).contains(&a)),
                "day {day}: missing weekly backup (ages={ages:?})"
            );
        }
        if day >= 45 {
            assert!(
                ages.iter().any(|&a| (7..=45).contains(&a)),
                "day {day}: missing monthly backup (ages={ages:?})"
            );
        }
    }

    // 2. Multi-slot policy (7, 4, 2): must retain 2 distinct prior months with zero cliff.
    let multi = RetentionPolicy { keep_daily: 7, keep_weekly: 4, keep_monthly: 2 };
    for (day, ages) in simulate_daily_backups(start, 180, multi) {
        assert!(ages.len() <= 13, "day {day}: expected <= 13 files, got {ages:?}");
        if day >= 120 {
            assert!(
                ages.iter().any(|&a| a >= 60),
                "day {day}: (7,4,2) collapsed oldest history (ages={ages:?})"
            );
        }
    }

    // 3. Multi-monthly with 1 weekly (3, 1, 2): must keep 2 prior months (oldest >= 35d) after 90 days.
    let two_months = RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 2 };
    for (day, ages) in simulate_daily_backups(start, 180, two_months) {
        assert!(ages.len() <= 6, "day {day}: expected <= 6 files, got {ages:?}");
        if day >= 90 {
            assert_eq!(ages.len(), 6, "day {day}: expected 6 files (3+1+2), got {ages:?}");
            assert!(
                ages.iter().any(|&a| a >= 35),
                "day {day}: (3,1,2) collapsed oldest history (ages={ages:?})"
            );
        }
    }

    // 4. Zero-weekly multi-monthly (3, 0, 2) and zero-monthly multi-weekly (3, 2, 0).
    let no_weekly = RetentionPolicy { keep_daily: 3, keep_weekly: 0, keep_monthly: 2 };
    for (day, ages) in simulate_daily_backups(start, 120, no_weekly) {
        assert!(ages.len() <= 5);
        if day >= 75 {
            assert!(ages.iter().any(|&a| a >= 31), "day {day}: (3,0,2) ages={ages:?}");
        }
    }

    let no_monthly = RetentionPolicy { keep_daily: 3, keep_weekly: 2, keep_monthly: 0 };
    for (day, ages) in simulate_daily_backups(start, 60, no_monthly) {
        assert!(ages.len() <= 5);
        if day >= 21 {
            assert!(ages.iter().any(|&a| a >= 10), "day {day}: (3,2,0) ages={ages:?}");
        }
    }

    // 5. Zero-daily (0, 1, 1): newest backup is NEVER pruned; keeps latest + weekly + monthly.
    let zero_daily = RetentionPolicy { keep_daily: 0, keep_weekly: 1, keep_monthly: 1 };
    for (day, ages) in simulate_daily_backups(start, 90, zero_daily) {
        assert!(ages.len() <= 3, "day {day}: expected <= 3 files, got {ages:?}");
        assert!(ages.contains(&0));
    }
}

#[test]
fn test_gfs_retention_deduplicates_same_day_and_preserves_offline_history() {
    let policy = RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 };

    // Multiple backups on the same day keep only the newest one for that day
    let same_day = vec![
        fake_entry(2026, 11, 24, 8),
        fake_entry(2026, 11, 24, 14),
        fake_entry(2026, 11, 24, 20),
    ];
    let plan = plan_retention(&same_day, policy);
    assert_eq!(plan.keep.len(), 1);
    assert_eq!(plan.keep[0].entry.timestamp.format_utc("%H"), "20");
    assert_eq!(plan.prune.len(), 2);

    // Host wakes up after 60 days offline: daily tier still keeps the 3 most recent distinct days
    let sparse =
        vec![fake_entry(2026, 9, 1, 3), fake_entry(2026, 9, 20, 3), fake_entry(2026, 11, 24, 3)];
    let sparse_plan = plan_retention(&sparse, policy);
    assert_eq!(sparse_plan.keep.len(), 3);
    assert_eq!(sparse_plan.prune.len(), 0);
}

async fn seed_roundtrip_items(db: &Db) -> (String, String, String) {
    let url1 = Url::parse("https://example.com/backup-keep-1").unwrap();
    let url2 = Url::parse("https://example.com/backup-delete-2").unwrap();
    let url3 = Url::parse("https://example.com/backup-keep-3").unwrap();
    let item1 = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Keep Me One",
            url: &url1,
            author: Some("Alice"),
            published_at: None,
            summary: Some("Important summary"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let item2 = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Delete Before Vacuum",
            url: &url2,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let item3 = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Keep Me Three",
            url: &url3,
            author: None,
            published_at: None,
            summary: Some("Searchable keyword zstdbackup"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    // Delete middle item so VACUUM INTO exercises rowid compaction + FTS healing on restore.
    db.items().delete(&item2.id).await.unwrap();
    (item1.id, item2.id, item3.id)
}

#[tokio::test]
async fn test_live_wal_backup_verify_and_restore_roundtrip() {
    let root = std::env::temp_dir().join(format!("roche-backup-test-{}", uuid::Uuid::new_v4()));
    let db_path = root.join("roche.db");
    let media_dir = root.join("media");
    let backup_dir = root.join("backups");
    tokio::fs::create_dir_all(media_dir.join("pdfs")).await.unwrap();
    tokio::fs::write(media_dir.join("pdfs/paper.pdf"), b"%PDF-1.7\nhello\n%%EOF").await.unwrap();

    let db = Db::connect(&db_path).await.unwrap();
    let (item1_id, item2_id, item3_id) = seed_roundtrip_items(&db).await;

    let opts = BackupOptions {
        backup_dir: backup_dir.clone(),
        explicit_output: None,
        compress: true,
        compression_level: 3,
        prune: true,
        retention: RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 },
        include_media: true,
        media_dir: media_dir.clone(),
    };
    let outcome = create_backup_from_db(&db, &opts).await.unwrap();
    assert!(outcome.compressed);
    assert!(outcome.path.exists());
    assert!(outcome.final_bytes > 0);
    assert!(outcome.final_bytes < outcome.uncompressed_bytes);
    assert_eq!(outcome.media.unwrap().copied_files, 1);
    assert!(backup_dir.join("media/pdfs/paper.pdf").exists());

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = tokio::fs::metadata(&outcome.path).await.unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
    }

    // Verify compressed backup thoroughly and confirm bit-flip corruption is caught
    let verified = verify_backup_file(&outcome.path).await.unwrap();
    assert!(verified.compressed);
    assert!(verified.entry_count >= 2);
    let corrupt_path = root.join("corrupt.db.zst");
    let mut bytes = tokio::fs::read(&outcome.path).await.unwrap();
    let mid = bytes.len() / 2;
    bytes[mid] ^= 0xFF;
    tokio::fs::write(&corrupt_path, &bytes).await.unwrap();
    assert!(verify_backup_file(&corrupt_path).await.is_err());

    // Restore into a target DB path that already has stale DB + WAL + SHM + journal sidecars
    let restored_path = root.join("restored/roche.db");
    tokio::fs::create_dir_all(restored_path.parent().unwrap()).await.unwrap();
    tokio::fs::write(&restored_path, b"stale").await.unwrap();
    tokio::fs::write(root.join("restored/roche.db-wal"), b"stale-wal").await.unwrap();
    tokio::fs::write(root.join("restored/roche.db-shm"), b"stale-shm").await.unwrap();
    tokio::fs::write(root.join("restored/roche.db-journal"), b"stale-jnl").await.unwrap();
    assert!(restore_backup_file(&outcome.path, &restored_path, false).await.is_err());

    let restored = restore_backup_file(&outcome.path, &restored_path, true).await.unwrap();
    assert_eq!(restored.removed_sidecars.len(), 3);
    assert!(!root.join("restored/roche.db-wal").exists());
    assert!(!root.join("restored/roche.db-shm").exists());
    assert!(!root.join("restored/roche.db-journal").exists());

    // Connect to restored DB with full Roche Db::connect (including FK check + FTS heal)
    db.pool().close().await;
    drop(db);
    let restored_db = Db::connect(&restored_path).await.unwrap();
    assert!(restored_db.items().get(&item1_id).await.unwrap().is_some());
    assert!(restored_db.items().get(&item2_id).await.unwrap().is_none());
    assert!(restored_db.items().get(&item3_id).await.unwrap().is_some());
    let restore_epoch: i64 =
        sqlx::query_scalar("SELECT restore_epoch FROM sync_clock WHERE id = 1")
            .fetch_one(restored_db.pool())
            .await
            .unwrap();
    assert_eq!(restore_epoch, 1, "restore_backup_file must bump sync_clock.restore_epoch");

    let found = restored_db
        .items()
        .list_filtered_page(&crate::db::ItemFilter {
            search: Some("zstdbackup".to_owned()),
            ..crate::db::ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(found.items.len(), 1);
    assert_eq!(found.items[0].id, item3_id);

    // CLI path-based backup must reject overwriting live DB; uncompressed explicit backup works
    let mut raw_opts = BackupOptions {
        backup_dir,
        explicit_output: Some(restored_path.clone()),
        compress: false,
        compression_level: 3,
        prune: false,
        retention: RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 },
        include_media: false,
        media_dir,
    };
    assert!(create_backup_from_path(&restored_path, &raw_opts).await.is_err());
    let raw_out = root.join("manual.db");
    raw_opts.explicit_output = Some(raw_out.clone());
    let raw_outcome = create_backup_from_path(&restored_path, &raw_opts).await.unwrap();
    assert!(!raw_outcome.compressed);
    assert!(verify_backup_file(&raw_out).await.is_ok());

    restored_db.pool().close().await;
    let _ = tokio::fs::remove_dir_all(&root).await;
}

#[tokio::test]
async fn test_restore_rejects_locked_db_and_verifies_wal_mode_snapshot() {
    let root = std::env::temp_dir().join(format!("roche-bk-guard-{}", uuid::Uuid::new_v4()));
    let db_path = root.join("roche.db");
    let backup_dir = root.join("backups");
    let media_dir = root.join("media");

    let db = Db::connect(&db_path).await.unwrap();
    let _ = seed_roundtrip_items(&db).await;

    let opts = BackupOptions {
        backup_dir: backup_dir.clone(),
        explicit_output: None,
        compress: true,
        compression_level: 3,
        prune: true,
        retention: RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 },
        include_media: false,
        media_dir,
    };
    let outcome = create_backup_from_db(&db, &opts).await.unwrap();

    // 1. Even an IDLE open WAL `Db` pool (no active WriteTx) must be detected and rejected!
    let idle_err = restore_backup_file(&outcome.path, &db_path, true).await.unwrap_err();
    assert!(
        idle_err.to_string().contains("locked") || idle_err.to_string().contains("in use"),
        "idle open WAL pool must be rejected: {idle_err}"
    );

    // 2. Capture a real crashed WAL DB snapshot (main DB + genuine -wal + -shm while open).
    let crashed_dir = root.join("crashed");
    tokio::fs::create_dir_all(&crashed_dir).await.unwrap();
    let crashed_db = crashed_dir.join("roche.db");
    tokio::fs::copy(&db_path, &crashed_db).await.unwrap();
    let src_wal = append_path_suffix(&db_path, "-wal");
    let src_shm = append_path_suffix(&db_path, "-shm");
    assert!(src_wal.exists(), "expected live -wal file");
    tokio::fs::copy(&src_wal, append_path_suffix(&crashed_db, "-wal")).await.unwrap();
    if src_shm.exists() {
        tokio::fs::copy(&src_shm, append_path_suffix(&crashed_db, "-shm")).await.unwrap();
    }

    // 3. While an active write transaction holds the DB lock, restore must also refuse.
    let mut active_tx = db.begin_write().await.unwrap();
    sqlx::query("UPDATE sync_clock SET current_seq = current_seq WHERE id = 1")
        .execute(active_tx.conn())
        .await
        .unwrap();
    let locked_err = restore_backup_file(&outcome.path, &db_path, true).await.unwrap_err();
    assert!(
        locked_err.to_string().contains("locked") || locked_err.to_string().contains("in use"),
        "unexpected error: {locked_err}"
    );
    // Explicitly roll back and close the SQLite pool so WAL checkpoint finishes deterministically
    // before copying the standalone DB file below.
    active_tx.rollback().await.unwrap();
    db.pool().close().await;
    drop(db);

    // 4. Restoring over a real crashed WAL DB with genuine -wal/-shm must succeed without ENOENT!
    let crashed_restore = restore_backup_file(&outcome.path, &crashed_db, true).await.unwrap();
    assert!(crashed_restore.entry_count >= 2);
    assert!(!append_path_suffix(&crashed_db, "-wal").exists());
    assert!(!append_path_suffix(&crashed_db, "-shm").exists());

    // 5. A cleanly closed WAL-mode DB copy (no -shm present) must verify cleanly via immutable=true.
    let wal_snap = root.join("wal-snapshot.db");
    tokio::fs::copy(&db_path, &wal_snap).await.unwrap();
    let verified = verify_backup_file(&wal_snap).await.unwrap();
    assert!(!verified.compressed);
    assert!(verified.entry_count >= 2);

    // 6. `prune_backups(..., dry_run = true)` must NOT delete stale temp files.
    let stale_tmp = backup_dir.join(format!("{BACKUP_TMP_PREFIX}dryrun-keep.db"));
    tokio::fs::write(&stale_tmp, b"temp").await.unwrap();
    let _ = prune_backups(
        &backup_dir,
        RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 },
        true,
    )
    .await
    .unwrap();
    assert!(stale_tmp.exists(), "dry-run prune must not delete any files");

    let _ = tokio::fs::remove_dir_all(&root).await;
}

#[cfg(unix)]
#[tokio::test]
async fn test_media_mirror_rejects_parent_symlink_overlap_and_tolerates_deletes() {
    let root = std::env::temp_dir().join(format!("roche-mirror-test-{}", uuid::Uuid::new_v4()));
    let media_dir = root.join("media");
    let dst_dir = root.join("backup-media");
    tokio::fs::create_dir_all(media_dir.join("pdfs")).await.unwrap();
    tokio::fs::write(media_dir.join("pdfs/a.pdf"), b"%PDF-1.7\na").await.unwrap();

    let alias_link = root.join("media-link");
    std::os::unix::fs::symlink(&media_dir, &alias_link).unwrap();
    assert!(
        mirror_media_dir(&media_dir, &alias_link.join("nested")).await.is_err(),
        "parent symlink aliasing media_dir must be rejected"
    );
    assert!(
        !media_dir.join("nested").exists(),
        "rejected parent-symlink overlap must not leave a stray directory inside media_dir"
    );

    let s1 = mirror_media_dir(&media_dir, &dst_dir).await.unwrap();
    assert_eq!(s1.copied_files, 1);
    assert_eq!(s1.skipped_files, 0);

    // Unchanged second pass skips file; removing source deletes mirrored copy
    let s2 = mirror_media_dir(&media_dir, &dst_dir).await.unwrap();
    assert_eq!(s2.copied_files, 0);
    assert_eq!(s2.skipped_files, 1);

    tokio::fs::remove_file(media_dir.join("pdfs/a.pdf")).await.unwrap();
    let s3 = mirror_media_dir(&media_dir, &dst_dir).await.unwrap();
    assert_eq!(s3.removed_files, 1);
    assert!(!dst_dir.join("pdfs/a.pdf").exists());

    // Pre-existing symlink-to-directory inside the destination mirror must be rejected without
    // writing outside `dst_dir`.
    let outside_dir = root.join("outside");
    tokio::fs::create_dir_all(&outside_dir).await.unwrap();
    tokio::fs::write(media_dir.join("pdfs/b.pdf"), b"%PDF-1.7\nb").await.unwrap();
    std::os::unix::fs::symlink(&outside_dir, dst_dir.join("pdfs")).unwrap();
    assert!(
        mirror_media_dir(&media_dir, &dst_dir).await.is_err(),
        "symlink-to-directory inside destination mirror must be rejected"
    );
    assert!(
        !outside_dir.join("b.pdf").exists(),
        "mirror must never write through a destination symlink into an external directory"
    );

    let _ = tokio::fs::remove_dir_all(&root).await;
}

#[tokio::test]
async fn test_periodic_backup_skips_when_recent_and_runs_when_due() {
    let root = std::env::temp_dir().join(format!("roche-periodic-bk-{}", uuid::Uuid::new_v4()));
    let db_path = root.join("roche.db");
    let backup_dir = root.join("backups");
    let media_dir = root.join("media");
    let db = Db::connect(&db_path).await.unwrap();

    let cfg = BackupConfig {
        enabled: true,
        dir: backup_dir.clone(),
        interval_hours: 24,
        compress: true,
        compression_level: 3,
        include_media: false,
        keep_daily: 3,
        keep_weekly: 1,
        keep_monthly: 1,
    };

    // First run creates a backup
    let first = run_periodic_backup_if_due(&db, &cfg, &media_dir).await.unwrap();
    assert!(first.is_some());

    // Immediate second run skips because < 24h elapsed
    let second = run_periodic_backup_if_due(&db, &cfg, &media_dir).await.unwrap();
    assert!(second.is_none());

    // Replace with an older timestamped backup (48h ago) -> next pass runs and retains both!
    let first_path = first.unwrap().path;
    let old_ts = now_utc() - SignedDuration::from_hours(48);
    let old_path = backup_dir.join(format_backup_filename(old_ts, true));
    tokio::fs::rename(&first_path, &old_path).await.unwrap();

    let third = run_periodic_backup_if_due(&db, &cfg, &media_dir).await.unwrap();
    assert!(third.is_some());
    let listed = list_backups(&backup_dir).await.unwrap();
    assert_eq!(listed.len(), 2);

    db.pool().close().await;
    let _ = tokio::fs::remove_dir_all(&root).await;
}

#[tokio::test]
async fn test_backup_strips_familiarity_derived_cache_tables() {
    let root = std::env::temp_dir().join(format!("roche-fam-bk-{}", uuid::Uuid::new_v4()));
    let db_path = root.join("roche.db");
    let backup_dir = root.join("backups");
    let media_dir = root.join("media");
    let restored_path = root.join("restored.db");

    let db = Db::connect(&db_path).await.unwrap();
    let repo = db.catalog();
    let song = repo
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(crate::domain::EntryKind::Song),
            title: "Cached Familiarity Track".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    repo.log_consumption(
        &song.id,
        crate::domain::ConsumptionStatus::Consumed,
        None,
        Some(now_utc()),
    )
    .await
    .unwrap();
    let _ = repo
        .load_familiarity_signals_for_collection(
            std::slice::from_ref(&song.id),
            &[crate::domain::EntryKind::Song],
        )
        .await
        .unwrap();

    let live_cache_rows: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM entry_familiarity_cache")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(live_cache_rows, 1);

    let opts = BackupOptions {
        backup_dir: backup_dir.clone(),
        explicit_output: None,
        compress: false,
        compression_level: 3,
        prune: false,
        retention: RetentionPolicy { keep_daily: 3, keep_weekly: 1, keep_monthly: 1 },
        include_media: false,
        media_dir,
    };
    let outcome = create_backup_from_db(&db, &opts).await.unwrap();
    db.pool().close().await;

    let _ = restore_backup_file(&outcome.path, &restored_path, true).await.unwrap();
    let restored = Db::connect(&restored_path).await.unwrap();
    let restored_cache_rows: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entry_familiarity_cache")
            .fetch_one(restored.pool())
            .await
            .unwrap();
    let restored_meta_rows: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entry_familiarity_cache_meta")
            .fetch_one(restored.pool())
            .await
            .unwrap();
    assert_eq!(restored_cache_rows, 0, "backup must strip entry_familiarity_cache rows");
    assert_eq!(restored_meta_rows, 0, "backup must strip entry_familiarity_cache_meta rows");

    // Rebuilding after restore recovers exact familiarity from consumption_log.
    let rebuilt = restored
        .catalog()
        .load_familiarity_signals_for_collection(
            std::slice::from_ref(&song.id),
            &[crate::domain::EntryKind::Song],
        )
        .await
        .unwrap();
    assert_eq!(rebuilt[&song.id].play_count, 1);

    restored.pool().close().await;
    let _ = tokio::fs::remove_dir_all(&root).await;
}
