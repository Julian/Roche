use std::{
    fs::File,
    path::{Component, Path, PathBuf},
    time::Duration,
};

use anyhow::{Context, Result};

/// Lexically normalizes `path` against the current working directory, resolving `.` and `..`
/// components without touching the filesystem.
#[must_use]
pub fn normalize_lexical(path: &Path) -> PathBuf {
    let abs = std::path::absolute(path).unwrap_or_else(|_| path.to_path_buf());
    let mut normalized = PathBuf::new();
    for comp in abs.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                let _ = normalized.pop();
            }
            other => normalized.push(other.as_os_str()),
        }
    }
    normalized
}

/// Creates `dir` recursively with `0700` permissions on Unix and tightens existing dedicated
/// directories to `0700` (skipping shared system/home/temp/cwd roots and symlinks).
pub async fn ensure_private_dir(dir: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        let mut builder = tokio::fs::DirBuilder::new();
        builder.recursive(true).mode(0o700);
        builder.create(dir).await?;
        if is_safe_to_chmod_dir(dir)
            && tokio::fs::symlink_metadata(dir)
                .await
                .is_ok_and(|meta| meta.is_dir() && !meta.file_type().is_symlink())
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = tokio::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o700)).await;
        }
    }
    #[cfg(not(unix))]
    {
        tokio::fs::create_dir_all(dir).await?;
    }
    Ok(())
}

/// Creates `file` if missing with `0600` permissions on Unix and tightens existing file mode
/// to `0600` via path-based `chmod` (refusing symlinks).
///
/// Crucially, this NEVER calls `open()`/`close()` on an already-existing file: on POSIX systems,
/// closing *any* file descriptor for an inode cancels all `fcntl` advisory locks held by the
/// current process on that inode (including SQLite's WAL-index DMS lock), which causes concurrent
/// processes to unlink/truncate `-shm` and crash with `SIGBUS` (SQLite corruption guide §2.2.1).
pub async fn precreate_or_tighten_private_file(file: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        match tokio::fs::symlink_metadata(file).await {
            Ok(meta) => {
                if meta.file_type().is_symlink() {
                    anyhow::bail!(
                        "Refusing to open or chmod symlinked private file: {}",
                        file.display()
                    );
                }
                if meta.is_file() && (meta.permissions().mode() & 0o777) != 0o600 {
                    let _ =
                        tokio::fs::set_permissions(file, std::fs::Permissions::from_mode(0o600))
                            .await;
                }
                return Ok(());
            }
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
            Err(err) => return Err(err.into()),
        }

        let mut opts = tokio::fs::OpenOptions::new();
        opts.write(true).create_new(true).mode(0o600);
        match opts.open(file).await {
            Ok(_handle) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {
                let meta = tokio::fs::symlink_metadata(file).await?;
                if meta.file_type().is_symlink() {
                    anyhow::bail!(
                        "Refusing to open or chmod symlinked private file: {}",
                        file.display()
                    );
                }
                if meta.is_file() && (meta.permissions().mode() & 0o777) != 0o600 {
                    let _ =
                        tokio::fs::set_permissions(file, std::fs::Permissions::from_mode(0o600))
                            .await;
                }
                Ok(())
            }
            Err(err) => Err(err.into()),
        }
    }
    #[cfg(not(unix))]
    {
        if tokio::fs::try_exists(file).await.unwrap_or(false) {
            return Ok(());
        }
        let handle = tokio::fs::OpenOptions::new().write(true).create_new(true).open(file).await;
        match handle {
            Ok(_) => Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => Ok(()),
            Err(err) => Err(err.into()),
        }
    }
}

/// Tightens `file` permissions to `0600` on Unix if the file exists (refusing symlinks).
///
/// Uses path-based `chmod(2)` (`set_permissions`) rather than opening and closing a file
/// descriptor, so calling this on live SQLite database or `-wal`/`-shm` sidecar files never
/// cancels POSIX `fcntl` advisory locks held by the current process.
pub async fn tighten_private_file_if_exists(file: &Path) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let Ok(meta) = tokio::fs::symlink_metadata(file).await else {
            return;
        };
        if !meta.is_file() || meta.file_type().is_symlink() {
            return;
        }
        if (meta.permissions().mode() & 0o777) == 0o600 {
            return;
        }
        let _ = tokio::fs::set_permissions(file, std::fs::Permissions::from_mode(0o600)).await;
    }
    #[cfg(not(unix))]
    {
        let _ = file;
    }
}

/// Appends `suffix` directly to `path`'s OS-string representation (e.g. `roche.db` + `"-wal"`).
#[must_use]
pub fn append_path_suffix(path: &Path, suffix: &str) -> PathBuf {
    let mut os = path.as_os_str().to_os_string();
    os.push(suffix);
    PathBuf::from(os)
}

/// Exclusively creates a new regular file at `path` with `0600` permissions on Unix.
pub fn create_private_file_sync(path: &Path) -> Result<File> {
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    opts.open(path).with_context(|| format!("Failed to create private file {}", path.display()))
}

/// Synchronously creates `dir` recursively with `0700` permissions on Unix and tightens existing
/// dedicated directories to `0700` (skipping shared system/home/temp/cwd roots and symlinks).
pub fn ensure_private_dir_sync(dir: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
        let mut builder = std::fs::DirBuilder::new();
        builder.recursive(true).mode(0o700);
        builder.create(dir)?;
        if is_safe_to_chmod_dir(dir)
            && std::fs::symlink_metadata(dir)
                .is_ok_and(|meta| meta.is_dir() && !meta.file_type().is_symlink())
        {
            let _ = std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o700));
        }
    }
    #[cfg(not(unix))]
    {
        std::fs::create_dir_all(dir)?;
    }
    Ok(())
}

/// Creates a private (`0700` on Unix) temporary directory inside `parent` (or the system temp dir
/// when `parent` is `None`) with `prefix`, automatically cleaned up when dropped.
pub fn create_private_tempdir(parent: Option<&Path>, prefix: &str) -> Result<tempfile::TempDir> {
    let mut builder = tempfile::Builder::new();
    builder.prefix(prefix);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        builder.permissions(std::fs::Permissions::from_mode(0o700));
    }
    let dir = parent.map_or_else(|| builder.tempdir(), |p| builder.tempdir_in(p));
    dir.with_context(|| {
        parent.map_or_else(
            || "Failed to create private temporary directory".to_owned(),
            |p| format!("Failed to create private temporary directory in {}", p.display()),
        )
    })
}

/// Async wrapper around [`create_private_tempdir`] that offloads blocking directory creation.
pub async fn create_private_tempdir_async(
    parent: Option<PathBuf>,
    prefix: String,
) -> Result<tempfile::TempDir> {
    tokio::task::spawn_blocking(move || create_private_tempdir(parent.as_deref(), &prefix))
        .await
        .map_err(|e| anyhow::anyhow!("Private tempdir task failed: {e}"))?
}

/// Creates a private (`0600` on Unix) named temporary file in `parent` with `prefix`,
/// automatically removed if dropped before [`tempfile::NamedTempFile::persist`].
pub fn create_private_tempfile_in(parent: &Path, prefix: &str) -> Result<tempfile::NamedTempFile> {
    let mut builder = tempfile::Builder::new();
    builder.prefix(prefix);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        builder.permissions(std::fs::Permissions::from_mode(0o600));
    }
    builder
        .tempfile_in(parent)
        .with_context(|| format!("Failed to create private temporary file in {}", parent.display()))
}

/// Removes non-symlink entries in `dir` whose filename starts with `prefix` and whose mtime age is
/// at least `max_age`. Refuses to traverse a symlinked root `dir`. When `remove_dirs` is `true`,
/// stale subdirectories matching `prefix` are also removed recursively.
pub async fn cleanup_stale_temp_entries(
    dir: &Path,
    prefix: &str,
    max_age: Duration,
    remove_dirs: bool,
) -> usize {
    let is_real_dir = tokio::fs::symlink_metadata(dir)
        .await
        .is_ok_and(|meta| meta.is_dir() && !meta.file_type().is_symlink());
    if !is_real_dir {
        return 0;
    }
    let Ok(mut rd) = tokio::fs::read_dir(dir).await else {
        return 0;
    };
    let mut removed = 0usize;
    while let Ok(Some(entry)) = rd.next_entry().await {
        if !entry.file_name().to_string_lossy().starts_with(prefix) {
            continue;
        }
        let Ok(ft) = entry.file_type().await else {
            continue;
        };
        if ft.is_symlink() || !(ft.is_file() || (remove_dirs && ft.is_dir())) {
            continue;
        }
        let is_stale = entry
            .metadata()
            .await
            .ok()
            .and_then(|m| m.modified().ok())
            .and_then(|t| t.elapsed().ok())
            .is_some_and(|age| age >= max_age);
        if !is_stale {
            continue;
        }
        let ok = if remove_dirs && ft.is_dir() {
            tokio::fs::remove_dir_all(entry.path()).await.is_ok()
        } else {
            tokio::fs::remove_file(entry.path()).await.is_ok()
        };
        if ok {
            removed += 1;
        }
    }
    removed
}

#[cfg(unix)]
fn is_safe_to_chmod_dir(dir: &Path) -> bool {
    let abs = normalize_lexical(dir);
    if abs == Path::new("/")
        || abs == Path::new("/tmp")
        || abs == Path::new("/private/tmp")
        || abs == Path::new("/var/tmp")
    {
        return false;
    }
    if std::env::current_dir().is_ok_and(|cwd| normalize_lexical(&cwd) == abs) {
        return false;
    }
    let temp_norm = normalize_lexical(&std::env::temp_dir());
    if abs == temp_norm {
        return false;
    }
    if std::env::var_os("HOME")
        .map(PathBuf::from)
        .is_some_and(|home| normalize_lexical(&home) == abs)
    {
        return false;
    }
    true
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_append_path_suffix_and_sync_private_fs_helpers() {
        assert_eq!(
            append_path_suffix(Path::new("/tmp/roche.db"), "-wal"),
            PathBuf::from("/tmp/roche.db-wal")
        );

        let root = std::env::temp_dir().join(format!("roche-fs-perms-{}", uuid::Uuid::new_v4()));
        let existing_dir = root.join("existing");
        std::fs::create_dir_all(&existing_dir).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&existing_dir, std::fs::Permissions::from_mode(0o755))
                .unwrap();
        }
        ensure_private_dir_sync(&existing_dir).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&existing_dir).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o700);
        }

        let priv_file = existing_dir.join("secret.bin");
        let f = create_private_file_sync(&priv_file).unwrap();
        drop(f);
        assert!(create_private_file_sync(&priv_file).is_err(), "must refuse existing file");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&priv_file).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
            let sym = existing_dir.join("sym.bin");
            std::os::unix::fs::symlink(&priv_file, &sym).unwrap();
            assert!(create_private_file_sync(&sym).is_err(), "must refuse symlink");
        }

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn test_create_private_tempdir_and_cleanup_stale_temp_entries() {
        let root = create_private_tempdir(None, "roche-fs-clean-").unwrap();

        let excl_dir =
            create_private_tempdir_async(Some(root.path().to_path_buf()), "exclusive-".to_owned())
                .await
                .unwrap();
        let excl = excl_dir.path().to_path_buf();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = tokio::fs::metadata(&excl).await.unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o700);
        }

        // Seed matching file, matching subdir, non-matching file, and a matching symlink.
        let tmp_file = excl.join(".tmp-stale-file");
        let tmp_dir = excl.join(".tmp-stale-dir");
        let keep_file = excl.join("keep.dat");
        tokio::fs::write(&tmp_file, b"x").await.unwrap();
        tokio::fs::create_dir(&tmp_dir).await.unwrap();
        tokio::fs::write(tmp_dir.join("nested"), b"y").await.unwrap();
        tokio::fs::write(&keep_file, b"z").await.unwrap();
        #[cfg(unix)]
        let sym_entry = {
            let s = excl.join(".tmp-symlink");
            std::os::unix::fs::symlink(&keep_file, &s).unwrap();
            s
        };

        // Symlinked root dir must be refused without deleting anything inside.
        #[cfg(unix)]
        {
            let root_link = root.path().join("excl-link");
            std::os::unix::fs::symlink(&excl, &root_link).unwrap();
            assert_eq!(
                cleanup_stale_temp_entries(&root_link, ".tmp-", Duration::ZERO, true).await,
                0
            );
            assert!(tmp_file.exists() && tmp_dir.exists());
        }

        // Huge max_age keeps fresh entries untouched.
        assert_eq!(
            cleanup_stale_temp_entries(&excl, ".tmp-", Duration::from_secs(3600), true).await,
            0
        );
        assert!(tmp_file.exists() && tmp_dir.exists());

        // `remove_dirs = false` removes only the matching file and preserves matching dir + symlink.
        assert_eq!(cleanup_stale_temp_entries(&excl, ".tmp-", Duration::ZERO, false).await, 1);
        assert!(!tmp_file.exists());
        assert!(tmp_dir.exists());
        assert!(keep_file.exists());
        #[cfg(unix)]
        assert!(tokio::fs::symlink_metadata(&sym_entry).await.is_ok());

        // `remove_dirs = true` removes the matching subdir while preserving non-matching & symlinks.
        assert_eq!(cleanup_stale_temp_entries(&excl, ".tmp-", Duration::ZERO, true).await, 1);
        assert!(!tmp_dir.exists());
        assert!(keep_file.exists());
        #[cfg(unix)]
        assert!(tokio::fs::symlink_metadata(&sym_entry).await.is_ok());
    }
}
