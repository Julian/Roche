pub mod ytdlp;

use std::path::{Component, Path, PathBuf};

use anyhow::Result;

use crate::{
    domain::MediaType,
    util::fs_perms::{create_private_tempfile_in, ensure_private_dir, normalize_lexical},
};

/// Prefix used for atomic temp files and staging directories inside `media_dir`.
pub const MEDIA_TEMP_PREFIX: &str = ".tmp-";

/// Manages media files on disk while strictly enforcing path containment within `media_dir`
/// to prevent path traversal (`../`), symlink escapes, or arbitrary host file deletion.
#[derive(Debug, Clone)]
pub struct MediaStore {
    base_dir: PathBuf,
}

impl MediaStore {
    #[must_use]
    pub fn new(base_dir: impl Into<PathBuf>) -> Self {
        let raw = base_dir.into();
        Self { base_dir: normalize_lexical(&raw) }
    }

    #[must_use]
    pub fn base_dir(&self) -> &Path {
        &self.base_dir
    }

    /// Resolves `download_dir` inside a dedicated subdirectory of `base_dir`, falling back to
    /// `<base_dir>/downloads` if the configured path escapes `base_dir` or aliases `base_dir`,
    /// `pdfs/`, or `thumbnails/`.
    #[must_use]
    pub fn resolve_download_dir(&self, download_dir: &Path) -> PathBuf {
        let normalized = normalize_lexical(download_dir);
        if normalized.starts_with(&self.base_dir)
            && normalized != self.base_dir
            && normalized != self.base_dir.join("pdfs")
            && normalized != self.base_dir.join("thumbnails")
        {
            normalized
        } else {
            self.base_dir.join("downloads")
        }
    }

    /// Converts a path inside `base_dir` to a normalized forward-slash relative path for database storage.
    pub fn relative_path(&self, candidate: &Path) -> Result<String> {
        let safe_path = self.validate_path(candidate)?;
        let rel = safe_path
            .strip_prefix(&self.base_dir)
            .map_err(|_| anyhow::anyhow!("Media path is outside configured media_dir"))?;
        Ok(rel.to_string_lossy().replace('\\', "/"))
    }

    /// Async wrapper for [`Self::relative_path`] that offloads blocking filesystem metadata checks.
    pub async fn relative_path_async(&self, candidate: &Path) -> Result<String> {
        let store = self.clone();
        let cand = candidate.to_path_buf();
        tokio::task::spawn_blocking(move || store.relative_path(&cand))
            .await
            .map_err(|e| anyhow::anyhow!("Media relative path task failed: {e}"))?
    }

    /// Validates that `candidate` resolves inside `self.base_dir` with no parent-directory (`..`)
    /// traversal components or symlinks escaping `base_dir`.
    pub fn validate_path(&self, candidate: &Path) -> Result<PathBuf> {
        for comp in candidate.components() {
            if matches!(comp, Component::ParentDir | Component::Prefix(_)) {
                anyhow::bail!("Path traversal components are not allowed in media paths");
            }
        }

        let norm_cand = if candidate.is_absolute() {
            let normalized = normalize_lexical(candidate);
            if !normalized.starts_with(&self.base_dir) {
                anyhow::bail!("Media path is outside configured media_dir");
            }
            normalized
        } else {
            normalize_lexical(&self.base_dir.join(candidate))
        };

        let rel = norm_cand
            .strip_prefix(&self.base_dir)
            .map_err(|_| anyhow::anyhow!("Media path is outside configured media_dir"))?;
        let mut current = self.base_dir.clone();
        for comp in rel.components() {
            current.push(comp.as_os_str());
            if let Ok(meta) = std::fs::symlink_metadata(&current)
                && meta.file_type().is_symlink()
            {
                anyhow::bail!("Symlinks are not permitted inside media_dir");
            }
        }

        if let Some(base_ancestor) = self.base_dir.ancestors().find(|a| a.exists()) {
            let canon_base_anc = std::fs::canonicalize(base_ancestor)
                .map_err(|e| anyhow::anyhow!("Failed to canonicalize media_dir ancestor: {e}"))?;
            let Some(cand_ancestor) = norm_cand.ancestors().find(|a| a.exists()) else {
                anyhow::bail!("Candidate media path has no resolvable ancestor");
            };
            let canon_cand_anc = std::fs::canonicalize(cand_ancestor).map_err(|e| {
                anyhow::anyhow!("Failed to canonicalize candidate media path ancestor: {e}")
            })?;
            if !canon_cand_anc.starts_with(&canon_base_anc) {
                anyhow::bail!("Canonical media path escapes configured media_dir");
            }
        }

        Ok(norm_cand)
    }

    pub async fn validate_path_async(&self, candidate: &Path) -> Result<PathBuf> {
        let store = self.clone();
        let cand = candidate.to_path_buf();
        tokio::task::spawn_blocking(move || store.validate_path(&cand))
            .await
            .map_err(|e| anyhow::anyhow!("Media path validation task failed: {e}"))?
    }

    /// Creates a private (`0600`) `.tmp-<tag>-*` staging file inside `base_dir` (`0700`),
    /// refusing symlinks and keeping large uploads off OS `/tmp` so startup cleanup reaps any
    /// leftover files after an unclean exit.
    pub async fn create_private_staging_file(&self, tag: &str) -> Result<tempfile::NamedTempFile> {
        if tag.is_empty()
            || !tag.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
        {
            anyhow::bail!("Invalid staging file tag");
        }
        if let Ok(meta) = tokio::fs::symlink_metadata(&self.base_dir).await
            && meta.file_type().is_symlink()
        {
            anyhow::bail!("Symlinks are not permitted for media_dir");
        }
        ensure_private_dir(&self.base_dir).await?;
        let verified_dir = self.validate_path_async(&self.base_dir).await?;
        if tokio::fs::symlink_metadata(&verified_dir).await?.file_type().is_symlink() {
            anyhow::bail!("Symlinks are not permitted for media_dir");
        }
        let prefix = format!("{MEDIA_TEMP_PREFIX}{tag}-");
        tokio::task::spawn_blocking(move || create_private_tempfile_in(&verified_dir, &prefix))
            .await
            .map_err(|e| anyhow::anyhow!("Media staging file task failed: {e}"))?
    }

    pub async fn open_file(&self, stored_path: &str) -> Result<tokio::fs::File> {
        let safe_path = self.validate_path_async(Path::new(stored_path)).await?;
        Ok(tokio::fs::File::open(&safe_path).await?)
    }

    pub async fn write_bytes(&self, stored_path: &str, bytes: &[u8]) -> Result<i64> {
        let safe_path = self.validate_path_async(Path::new(stored_path)).await?;
        ensure_private_dir(&self.base_dir).await?;
        if let Some(parent) = safe_path.parent() {
            ensure_private_dir(parent).await?;
        }
        // Re-validate after creating parent directories to guard against TOCTOU symlink swaps
        let verified_path = self.validate_path_async(&safe_path).await?;
        let len = i64::try_from(bytes.len()).unwrap_or(i64::MAX);
        let data = bytes.to_vec();
        tokio::task::spawn_blocking(move || -> Result<()> {
            use std::io::Write as _;

            let parent = verified_path.parent().ok_or_else(|| {
                anyhow::anyhow!("Media path has no parent: {}", verified_path.display())
            })?;
            let mut tmp = create_private_tempfile_in(parent, MEDIA_TEMP_PREFIX)?;
            tmp.as_file_mut().write_all(&data)?;
            tmp.as_file_mut().flush()?;
            tmp.persist(&verified_path).map_err(|e| e.error)?;
            Ok(())
        })
        .await
        .map_err(|e| anyhow::anyhow!("Media write task failed: {e}"))??;
        Ok(len)
    }

    /// Writes `pdf_bytes` to `pdfs/{entry_id}.pdf` and registers its `entry_media` row in `db`,
    /// rolling back the written file if DB registration fails (unless `preserve_existing_on_rollback`
    /// is `true` because an older file already existed at that path).
    ///
    /// Returns `(relative_path, validated_absolute_path)` on success.
    pub async fn store_pdf_with_db(
        &self,
        db: &crate::db::Db,
        entry_id: &str,
        pdf_bytes: &[u8],
        preserve_existing_on_rollback: bool,
    ) -> Result<(String, PathBuf)> {
        let rel_path = format!("pdfs/{entry_id}.pdf");
        let file_size = self.write_bytes(&rel_path, pdf_bytes).await?;
        if let Err(err) =
            db.media().create(entry_id, MediaType::Pdf, &rel_path, Some(file_size), None).await
        {
            if !preserve_existing_on_rollback {
                let _ = self.remove(&rel_path).await;
            }
            return Err(err.into());
        }
        let saved_path = self.validate_path_async(Path::new(&rel_path)).await?;
        Ok((rel_path, saved_path))
    }

    /// Removes any `.tmp-*` temporary files older than `max_age` inside `base_dir`, `pdfs/`, and `thumbnails/`.
    pub async fn cleanup_stale_temp_files(&self, max_age: std::time::Duration) -> Result<usize> {
        let mut removed = 0;
        let dirs =
            [self.base_dir.clone(), self.base_dir.join("pdfs"), self.base_dir.join("thumbnails")];
        for dir in dirs {
            let Ok(safe_dir) = self.validate_path_async(&dir).await else {
                continue;
            };
            removed += crate::util::fs_perms::cleanup_stale_temp_entries(
                &safe_dir,
                MEDIA_TEMP_PREFIX,
                max_age,
                false,
            )
            .await;
        }
        Ok(removed)
    }

    /// Removes leftover `downloads/<item_id>` subdirectories that have no registered `entry_media`
    /// row (e.g. partial `.part` / `.ytdl` directories left behind after an unclean process exit).
    pub async fn cleanup_unregistered_download_dirs(
        &self,
        download_dir: &Path,
        registered_item_ids: &std::collections::HashSet<String>,
        min_age: std::time::Duration,
    ) -> Result<usize> {
        let base_downloads = self.resolve_download_dir(download_dir);
        let Ok(safe_downloads) = self.validate_path_async(&base_downloads).await else {
            return Ok(0);
        };
        let Ok(mut entries) = tokio::fs::read_dir(&safe_downloads).await else {
            return Ok(0);
        };
        let mut removed = 0usize;
        while let Ok(Some(entry)) = entries.next_entry().await {
            let Ok(ft) = entry.file_type().await else {
                continue;
            };
            if !ft.is_dir() || ft.is_symlink() {
                continue;
            }
            let dir_name = entry.file_name().to_string_lossy().into_owned();
            if registered_item_ids.contains(&dir_name) {
                continue;
            }
            if !min_age.is_zero() {
                let is_old_enough = entry
                    .metadata()
                    .await
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.elapsed().ok())
                    .is_some_and(|age| age >= min_age);
                if !is_old_enough {
                    continue;
                }
            }
            let dir_path = entry.path();
            if let Ok(verified) = self.validate_path_async(&dir_path).await
                && tokio::fs::remove_dir_all(&verified).await.is_ok()
            {
                removed += 1;
            }
        }
        Ok(removed)
    }

    #[must_use]
    pub fn content_type_for(media_type: MediaType, stored_path: &str) -> &'static str {
        if let Some(raw) = mime_guess::from_path(stored_path).first_raw() {
            let normalized = match raw {
                "audio/m4a" => "audio/mp4",
                "video/x-m4v" => "video/mp4",
                other => other,
            };
            let allowed = match media_type {
                MediaType::Pdf => normalized == "application/pdf",
                MediaType::Video => normalized.starts_with("video/"),
                MediaType::Audio => normalized.starts_with("audio/"),
                MediaType::Thumbnail => {
                    normalized.starts_with("image/") && normalized != "image/svg+xml"
                }
            };
            if allowed {
                return normalized;
            }
        }
        match media_type {
            MediaType::Pdf => "application/pdf",
            MediaType::Video => "video/mp4",
            MediaType::Audio => "audio/mpeg",
            MediaType::Thumbnail => "image/jpeg",
        }
    }

    pub async fn remove(&self, stored_path: &str) -> Result<()> {
        let safe_path = self.validate_path_async(Path::new(stored_path)).await?;
        match tokio::fs::remove_file(&safe_path).await {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
        if let Some(parent) = safe_path.parent()
            && parent != self.base_dir
            && parent.starts_with(&self.base_dir)
        {
            let _ = tokio::fs::remove_dir(parent).await;
        }
        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_media_store_rejects_path_traversal() {
        let store = MediaStore::new("/var/lib/roche/media");
        assert!(store.validate_path(Path::new("video1.mp4")).is_ok());
        assert!(store.validate_path(Path::new("/var/lib/roche/media/sub/video1.mp4")).is_ok());
        assert!(store.validate_path(Path::new("../roche.db")).is_err());
        assert!(store.validate_path(Path::new("/var/lib/roche/media/../../etc/passwd")).is_err());
        assert!(store.validate_path(Path::new("/etc/passwd")).is_err());

        // Relative media_dir resolves against cwd so absolute paths under it work seamlessly
        let rel_store = MediaStore::new("./data/media");
        let expected_abs = std::env::current_dir().unwrap().join("data/media/clip.mp4");
        assert!(rel_store.validate_path(&expected_abs).is_ok());
    }

    #[tokio::test]
    async fn test_media_store_atomic_write_bytes_and_delete_file() {
        let temp_dir =
            std::env::temp_dir().join(format!("roche-media-atomic-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_dir);

        let payload = b"%PDF-1.7\natomic-write-test\n%%EOF";
        let size = store.write_bytes("pdfs/paper-1.pdf", payload).await.unwrap();
        assert_eq!(size, i64::try_from(payload.len()).unwrap());

        let written = tokio::fs::read(temp_dir.join("pdfs/paper-1.pdf")).await.unwrap();
        assert_eq!(written, payload);

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let base_mode =
                tokio::fs::metadata(&temp_dir).await.unwrap().permissions().mode() & 0o777;
            let sub_mode =
                tokio::fs::metadata(temp_dir.join("pdfs")).await.unwrap().permissions().mode()
                    & 0o777;
            let file_mode = tokio::fs::metadata(temp_dir.join("pdfs/paper-1.pdf"))
                .await
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(base_mode, 0o700);
            assert_eq!(sub_mode, 0o700);
            assert_eq!(file_mode, 0o600);
        }

        // Verify no temporary .tmp-* sibling files remain in pdfs/
        let mut entries = tokio::fs::read_dir(temp_dir.join("pdfs")).await.unwrap();
        while let Some(entry) = entries.next_entry().await.unwrap() {
            let name = entry.file_name();
            assert!(!name.to_string_lossy().starts_with(".tmp-"));
        }

        store.remove("pdfs/paper-1.pdf").await.unwrap();
        assert!(!temp_dir.join("pdfs/paper-1.pdf").exists());

        // Stale .tmp-* file in pdfs/ is cleaned up by cleanup_stale_temp_files
        tokio::fs::create_dir_all(temp_dir.join("pdfs")).await.unwrap();
        let stale_tmp = temp_dir.join("pdfs/.tmp-1234-aborted.pdf");
        tokio::fs::write(&stale_tmp, b"partial").await.unwrap();
        let removed = store.cleanup_stale_temp_files(std::time::Duration::ZERO).await.unwrap();
        assert_eq!(removed, 1);
        assert!(!stale_tmp.exists());

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
    }

    #[test]
    fn test_resolve_download_dir_enforces_containment() {
        let store = MediaStore::new("/var/lib/roche/media");
        assert_eq!(
            store.resolve_download_dir(Path::new("/var/lib/roche/media/custom-dl")),
            PathBuf::from("/var/lib/roche/media/custom-dl")
        );
        assert_eq!(
            store.resolve_download_dir(Path::new("/tmp/outside-downloads")),
            PathBuf::from("/var/lib/roche/media/downloads")
        );
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn test_cleanup_stale_temp_files_skips_symlinked_subdir() {
        let temp_dir =
            std::env::temp_dir().join(format!("roche-media-sym-{}", uuid::Uuid::new_v4()));
        let outside_dir =
            std::env::temp_dir().join(format!("roche-media-outside-{}", uuid::Uuid::new_v4()));
        tokio::fs::create_dir_all(&temp_dir).await.unwrap();
        tokio::fs::create_dir_all(&outside_dir).await.unwrap();
        let outside_tmp = outside_dir.join(".tmp-1234-secret.pdf");
        tokio::fs::write(&outside_tmp, b"keep").await.unwrap();
        std::os::unix::fs::symlink(&outside_dir, temp_dir.join("pdfs")).unwrap();

        let store = MediaStore::new(&temp_dir);
        let removed = store.cleanup_stale_temp_files(std::time::Duration::ZERO).await.unwrap();
        assert_eq!(removed, 0);
        assert!(outside_tmp.exists());

        // Staging file tag validation rejects empty or path-like tags
        assert!(store.create_private_staging_file("").await.is_err());
        assert!(store.create_private_staging_file("../escape").await.is_err());
        assert!(store.create_private_staging_file("antennapod_import").await.is_ok());

        let _ = tokio::fs::remove_dir_all(&temp_dir).await;
        let _ = tokio::fs::remove_dir_all(&outside_dir).await;
    }
}
