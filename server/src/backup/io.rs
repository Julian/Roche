use std::{
    fs::File,
    io::{BufReader, BufWriter, Read, Write},
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::SystemTime,
};

use anyhow::{Context, Result};

use super::MIRROR_TMP_PREFIX;
use crate::util::fs_perms::{create_private_file_sync, ensure_private_dir_sync};

const IO_BUF_BYTES: usize = 64 * 1024;

pub(super) async fn compress_file_zstd(
    src: PathBuf,
    dst: PathBuf,
    level: i32,
    cancel: Arc<AtomicBool>,
) -> Result<u64> {
    tokio::task::spawn_blocking(move || -> Result<u64> {
        let mut reader = BufReader::with_capacity(IO_BUF_BYTES, File::open(&src)?);
        let out_file = create_private_file_sync(&dst)?;
        let writer = BufWriter::with_capacity(IO_BUF_BYTES, out_file);
        let mut encoder = zstd::stream::Encoder::new(writer, level)?;
        encoder.include_checksum(true)?;
        let mut buf = vec![0u8; IO_BUF_BYTES];
        loop {
            if cancel.load(Ordering::Acquire) {
                anyhow::bail!("Backup compression cancelled during shutdown");
            }
            let n = reader.read(&mut buf)?;
            if n == 0 {
                break;
            }
            encoder.write_all(&buf[..n])?;
        }
        let mut writer = encoder.finish()?;
        writer.flush()?;
        let out_file = writer
            .into_inner()
            .map_err(|e| anyhow::anyhow!("Failed to flush compressed backup: {}", e.error()))?;
        out_file.sync_all()?;
        Ok(out_file.metadata()?.len())
    })
    .await
    .map_err(|e| anyhow::anyhow!("Zstandard compression task failed: {e}"))?
}

pub(super) async fn decompress_file_zstd(src: PathBuf, dst: PathBuf) -> Result<u64> {
    tokio::task::spawn_blocking(move || -> Result<u64> {
        let reader = BufReader::with_capacity(IO_BUF_BYTES, File::open(&src)?);
        let mut decoder = zstd::stream::Decoder::new(reader)?;
        let out_file = create_private_file_sync(&dst)?;
        let mut writer = BufWriter::with_capacity(IO_BUF_BYTES, out_file);
        let written = std::io::copy(&mut decoder, &mut writer)?;
        writer.flush()?;
        let out_file = writer
            .into_inner()
            .map_err(|e| anyhow::anyhow!("Failed to flush decompressed backup: {}", e.error()))?;
        out_file.sync_all()?;
        Ok(written)
    })
    .await
    .map_err(|e| anyhow::anyhow!("Zstandard decompression task failed: {e}"))?
}

pub(super) async fn copy_private_file_synced(src: PathBuf, dst: PathBuf) -> Result<u64> {
    tokio::task::spawn_blocking(move || -> Result<u64> {
        let mut reader = BufReader::with_capacity(IO_BUF_BYTES, File::open(&src)?);
        let out_file = create_private_file_sync(&dst)?;
        let mut writer = BufWriter::with_capacity(IO_BUF_BYTES, out_file);
        let written = std::io::copy(&mut reader, &mut writer)?;
        writer.flush()?;
        let out_file = writer
            .into_inner()
            .map_err(|e| anyhow::anyhow!("Failed to flush copied backup: {}", e.error()))?;
        out_file.sync_all()?;
        Ok(written)
    })
    .await
    .map_err(|e| anyhow::anyhow!("Backup copy task failed: {e}"))?
}

pub(super) async fn sync_file_async(path: PathBuf) -> Result<()> {
    tokio::task::spawn_blocking(move || -> Result<()> {
        let f = File::open(&path)?;
        f.sync_all()?;
        Ok(())
    })
    .await
    .map_err(|e| anyhow::anyhow!("Backup sync task failed: {e}"))?
}

pub(super) async fn sync_dir_async(dir: PathBuf) {
    let _ = tokio::task::spawn_blocking(move || sync_dir_sync(&dir)).await;
}

fn sync_dir_sync(dir: &Path) {
    #[cfg(unix)]
    {
        if let Ok(f) = File::open(dir) {
            let _ = f.sync_all();
        }
    }
    #[cfg(not(unix))]
    {
        let _ = dir;
    }
}

pub(super) fn copy_private_file_atomic_sync(
    src: &Path,
    dst: &Path,
    preserve_mtime: Option<SystemTime>,
    cancel: &AtomicBool,
) -> Result<u64> {
    let parent = dst
        .parent()
        .ok_or_else(|| anyhow::anyhow!("Destination path has no parent: {}", dst.display()))?;
    ensure_private_dir_sync(parent)?;
    let tmp = parent.join(format!("{MIRROR_TMP_PREFIX}{}", uuid::Uuid::new_v4()));

    let write_res: Result<u64> = (|| {
        let mut reader = BufReader::with_capacity(IO_BUF_BYTES, File::open(src)?);
        let out_file = create_private_file_sync(&tmp)?;
        let mut writer = BufWriter::with_capacity(IO_BUF_BYTES, out_file);
        let mut buf = vec![0u8; IO_BUF_BYTES];
        let mut total = 0u64;
        loop {
            if cancel.load(Ordering::Acquire) {
                anyhow::bail!("Media mirror cancelled during shutdown");
            }
            let n = reader.read(&mut buf)?;
            if n == 0 {
                break;
            }
            writer.write_all(&buf[..n])?;
            total = total.saturating_add(u64::try_from(n).unwrap_or(0));
        }
        writer.flush()?;
        let out_file = writer
            .into_inner()
            .map_err(|e| anyhow::anyhow!("Failed to flush mirrored file: {}", e.error()))?;
        if let Some(mtime) = preserve_mtime {
            let _ = out_file.set_modified(mtime);
        }
        out_file.sync_all()?;
        Ok(total)
    })();

    let copied_len = match write_res {
        Ok(len) => len,
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            return Err(e);
        }
    };

    // If destination previously existed as a directory (file <-> dir transition), remove it first.
    if let Ok(dm) = std::fs::symlink_metadata(dst)
        && dm.is_dir()
        && !dm.file_type().is_symlink()
    {
        let _ = std::fs::remove_dir_all(dst);
    }

    if let Err(e) = std::fs::rename(&tmp, dst) {
        let _ = std::fs::remove_file(&tmp);
        return Err(e.into());
    }
    sync_dir_sync(parent);
    Ok(copied_len)
}

pub(super) async fn path_exists_no_symlink(path: &Path) -> Result<bool> {
    match tokio::fs::symlink_metadata(path).await {
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                anyhow::bail!("Refusing to follow symlinked backup path: {}", path.display());
            }
            Ok(true)
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e).with_context(|| format!("Failed to inspect path {}", path.display())),
    }
}

pub(super) async fn reject_if_symlink(path: &Path) -> Result<()> {
    match tokio::fs::symlink_metadata(path).await {
        Ok(meta) if meta.file_type().is_symlink() => {
            anyhow::bail!("Refusing to follow symlinked backup path: {}", path.display());
        }
        Ok(_) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e).with_context(|| format!("Failed to inspect path {}", path.display())),
    }
}
