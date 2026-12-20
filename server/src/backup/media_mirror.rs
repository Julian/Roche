use std::{
    collections::HashSet,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

use anyhow::Result;
use tokio_util::sync::CancellationToken;
use walkdir::WalkDir;

use super::{
    MIRROR_TMP_PREFIX, MediaMirrorStats, STALE_TMP_MAX_AGE,
    io::{copy_private_file_atomic_sync, path_exists_no_symlink, reject_if_symlink},
};
use crate::{
    media::MEDIA_TEMP_PREFIX,
    util::fs_perms::{ensure_private_dir, ensure_private_dir_sync, normalize_lexical},
};

/// Test convenience wrapper around [`mirror_media_dir_with_cancel`] with cancellation disabled.
#[cfg(test)]
pub(super) async fn mirror_media_dir(
    source_media_dir: &Path,
    dest_media_dir: &Path,
) -> Result<MediaMirrorStats> {
    mirror_media_dir_with_cancel(source_media_dir, dest_media_dir, CancellationToken::new()).await
}

pub(super) async fn mirror_media_dir_with_cancel(
    source_media_dir: &Path,
    dest_media_dir: &Path,
    cancel: CancellationToken,
) -> Result<MediaMirrorStats> {
    if !path_exists_no_symlink(source_media_dir).await? {
        return Ok(MediaMirrorStats {
            dest_dir: dest_media_dir.to_path_buf(),
            copied_files: 0,
            skipped_files: 0,
            removed_files: 0,
            total_bytes: 0,
        });
    }
    let norm_src = normalize_lexical(source_media_dir);
    let norm_dst = normalize_lexical(dest_media_dir);
    if paths_overlap(&norm_src, &norm_dst) {
        anyhow::bail!("Backup media mirror directory must not overlap storage.media_dir");
    }
    reject_if_symlink(dest_media_dir).await?;

    // Canonicalize `source_media_dir` and the nearest existing ancestor of `dest_media_dir`
    // BEFORE creating `dest_media_dir`, so symlink-alias rejection leaves no stray subdir behind.
    let canon_src = tokio::fs::canonicalize(source_media_dir).await?;
    check_canonical_overlap_before_create(&canon_src, &norm_dst).await?;
    ensure_private_dir(dest_media_dir).await?;

    let canon_dst = tokio::fs::canonicalize(dest_media_dir).await?;
    if paths_overlap(&canon_src, &canon_dst) {
        anyhow::bail!("Backup media mirror directory canonically overlaps storage.media_dir");
    }

    let src_owned = canon_src;
    let dst_owned = canon_dst;
    let reported_dst = dest_media_dir.to_path_buf();
    tokio::task::spawn_blocking(move || {
        let mut stats = mirror_media_dir_blocking(&src_owned, &dst_owned, &cancel)?;
        stats.dest_dir = reported_dst;
        Ok(stats)
    })
    .await
    .map_err(|e| anyhow::anyhow!("Media mirror task failed: {e}"))?
}

fn paths_overlap(a: &Path, b: &Path) -> bool {
    a == b || a.starts_with(b) || b.starts_with(a)
}

async fn check_canonical_overlap_before_create(canon_src: &Path, norm_dst: &Path) -> Result<()> {
    for anc in norm_dst.ancestors() {
        if let Ok(canon_anc) = tokio::fs::canonicalize(anc).await {
            let tail = norm_dst.strip_prefix(anc).unwrap_or_else(|_| Path::new(""));
            let resolved_dst =
                if tail.as_os_str().is_empty() { canon_anc } else { canon_anc.join(tail) };
            if paths_overlap(canon_src, &resolved_dst) {
                anyhow::bail!(
                    "Backup media mirror directory canonically overlaps storage.media_dir"
                );
            }
            break;
        }
    }
    Ok(())
}

fn mirror_media_dir_blocking(
    src_root: &Path,
    dst_root: &Path,
    cancel: &CancellationToken,
) -> Result<MediaMirrorStats> {
    let mut stats = MediaMirrorStats {
        dest_dir: dst_root.to_path_buf(),
        copied_files: 0,
        skipped_files: 0,
        removed_files: 0,
        total_bytes: 0,
    };
    let mut seen_rel: HashSet<PathBuf> = HashSet::new();

    let walker = WalkDir::new(src_root)
        .follow_links(false)
        .follow_root_links(false)
        .into_iter()
        .filter_entry(|entry| {
            if entry.depth() == 0 {
                return true;
            }
            !entry.path_is_symlink()
                && !entry.file_name().to_string_lossy().starts_with(MEDIA_TEMP_PREFIX)
        });

    for entry_res in walker {
        if cancel.is_cancelled() {
            anyhow::bail!("Media mirror cancelled during shutdown");
        }
        let entry = match entry_res {
            Ok(e) => e,
            Err(e) if is_walkdir_not_found(&e) => continue,
            Err(e) => return Err(e.into()),
        };
        let rel_path = entry
            .path()
            .strip_prefix(src_root)
            .map_err(|e| anyhow::anyhow!("Walked path escaped media_dir: {e}"))?
            .to_path_buf();
        let ft = entry.file_type();
        if ft.is_symlink() {
            continue;
        }
        if ft.is_dir() {
            let cur_dst = dst_root.join(&rel_path);
            if let Ok(dm) = std::fs::symlink_metadata(&cur_dst) {
                if dm.file_type().is_symlink() {
                    anyhow::bail!(
                        "Refusing to traverse symlink inside backup media mirror: {}",
                        cur_dst.display()
                    );
                }
                // If a previous mirror had a regular file where a directory now exists, replace it.
                if !dm.is_dir() {
                    std::fs::remove_file(&cur_dst)?;
                }
            }
            ensure_private_dir_sync(&cur_dst)?;
        } else if ft.is_file() {
            let src_file = entry.path();
            let dst_file = dst_root.join(&rel_path);
            let src_meta = match entry.metadata() {
                Ok(m) => m,
                Err(e) if is_walkdir_not_found(&e) => continue,
                Err(e) => return Err(e.into()),
            };
            let src_len = src_meta.len();
            let src_mtime = src_meta.modified().ok();

            let unchanged = std::fs::symlink_metadata(&dst_file).is_ok_and(|dm| {
                dm.is_file()
                    && !dm.file_type().is_symlink()
                    && dm.len() == src_len
                    && timestamps_match(src_mtime, dm.modified().ok())
            });
            if unchanged {
                seen_rel.insert(rel_path);
                stats.total_bytes = stats.total_bytes.saturating_add(src_len);
                stats.skipped_files += 1;
                continue;
            }

            match copy_private_file_atomic_sync(src_file, &dst_file, src_mtime, cancel) {
                Ok(copied_len) => {
                    seen_rel.insert(rel_path);
                    stats.total_bytes = stats.total_bytes.saturating_add(copied_len);
                    stats.copied_files += 1;
                }
                Err(e) if is_not_found_err(&e) => {
                    // Source file vanished concurrently (e.g., deleted by user); skip cleanly.
                }
                Err(e) => return Err(e),
            }
        }
    }

    stats.removed_files = prune_stale_mirror_files(dst_root, &seen_rel);
    Ok(stats)
}

fn is_walkdir_not_found(err: &walkdir::Error) -> bool {
    err.io_error().is_some_and(|io_err| io_err.kind() == std::io::ErrorKind::NotFound)
}

fn is_not_found_err(err: &anyhow::Error) -> bool {
    err.chain().any(|cause| {
        cause
            .downcast_ref::<std::io::Error>()
            .is_some_and(|io_err| io_err.kind() == std::io::ErrorKind::NotFound)
    })
}

fn timestamps_match(a: Option<SystemTime>, b: Option<SystemTime>) -> bool {
    let (Some(ta), Some(tb)) = (a, b) else {
        return false;
    };
    let diff = ta.duration_since(tb).or_else(|_| tb.duration_since(ta)).unwrap_or(Duration::MAX);
    diff < Duration::from_secs(1)
}

fn prune_stale_mirror_files(dst_root: &Path, expected_rel: &HashSet<PathBuf>) -> usize {
    let mut removed = 0usize;
    let walker = WalkDir::new(dst_root)
        .follow_links(false)
        .follow_root_links(false)
        .contents_first(true)
        .into_iter()
        .filter_entry(|entry| entry.depth() == 0 || !entry.path_is_symlink());

    for entry_res in walker {
        let Ok(entry) = entry_res else {
            continue;
        };
        if entry.depth() == 0 {
            continue;
        }
        let ft = entry.file_type();
        if ft.is_symlink() {
            continue;
        }
        let Ok(rel_path) = entry.path().strip_prefix(dst_root) else {
            continue;
        };
        if ft.is_dir() {
            // `contents_first(true)` visits subdirectories deepest-first; remove if now empty.
            let _ = std::fs::remove_dir(entry.path());
        } else if ft.is_file() && !expected_rel.contains(rel_path) {
            if entry.file_name().to_string_lossy().starts_with(MIRROR_TMP_PREFIX) {
                let is_stale = entry
                    .metadata()
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.elapsed().ok())
                    .is_some_and(|age| age >= STALE_TMP_MAX_AGE);
                if !is_stale {
                    continue;
                }
            }
            if std::fs::remove_file(entry.path()).is_ok() {
                removed += 1;
            }
        }
    }

    removed
}
