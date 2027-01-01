use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::Result;
use serde::Deserialize;
use url::Url;

use crate::{
    config::MediaConfig,
    content::{BoundedCommandError, run_bounded_command_output},
    db::{Media, MediaRepo},
    domain::MediaType,
    media::{MEDIA_TEMP_PREFIX, MediaStore},
    util::{
        fs_perms::{
            create_private_tempdir_async, ensure_private_dir, tighten_private_file_if_exists,
        },
        media_urls::canonical_youtube_watch_url,
    },
};

const YTDLP_TIMEOUT: Duration = Duration::from_secs(600);
const YTDLP_VERSION_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_YTDLP_VERSION_STDOUT_BYTES: usize = 4 * 1024;
const MAX_YTDLP_STDERR_BYTES: usize = 64 * 1024;
#[cfg(test)]
pub const DEFAULT_MAX_VIDEO_SIZE_MB: u64 = 500;

#[derive(Debug, Default, Deserialize)]
struct YtDlpInfoJson {
    duration: Option<f64>,
    title: Option<String>,
    description: Option<String>,
    uploader: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct VideoMetadata {
    pub title: Option<String>,
    pub description: Option<String>,
    pub uploader: Option<String>,
}

struct ValidatedDownload {
    video_path: PathBuf,
    video_size: i64,
    thumbnail_file: Option<(PathBuf, i64)>,
    duration: Option<i64>,
    metadata: VideoMetadata,
}

#[cfg(test)]
type BoxFuture<'a, T> = std::pin::Pin<Box<dyn std::future::Future<Output = T> + Send + 'a>>;

/// Test-only abstraction for injecting a mock [`DynVideoDownloader`].
#[cfg(test)]
pub trait VideoDownloader: Send + Sync {
    fn download_for_item<'a>(
        &'a self,
        media_repo: &'a MediaRepo<'_>,
        item_id: &'a str,
        url: &'a Url,
    ) -> BoxFuture<'a, Result<(Vec<Media>, VideoMetadata)>>;

    fn check_version(&self) -> BoxFuture<'_, Result<Option<String>>>;
}

/// Cheaply cloneable video-downloader handle dispatching directly between live `yt-dlp` and
/// fail-closed offline mode without heap-allocating futures in production.
#[derive(Clone)]
pub enum DynVideoDownloader {
    Online(std::sync::Arc<YtDlpWorker>),
    Offline,
    #[cfg(test)]
    Custom(std::sync::Arc<dyn VideoDownloader>),
}

impl std::fmt::Debug for DynVideoDownloader {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Online(worker) => {
                f.debug_tuple("DynVideoDownloader::Online").field(worker).finish()
            }
            Self::Offline => f.write_str("DynVideoDownloader::Offline"),
            #[cfg(test)]
            Self::Custom(_) => f.write_str("DynVideoDownloader::Custom(<dyn VideoDownloader>)"),
        }
    }
}

impl DynVideoDownloader {
    #[must_use]
    pub fn online(config: MediaConfig, media_store: MediaStore) -> Self {
        Self::Online(std::sync::Arc::new(YtDlpWorker::new(config, media_store)))
    }

    #[must_use]
    pub const fn offline() -> Self {
        Self::Offline
    }

    #[cfg(test)]
    #[must_use]
    pub fn new(downloader: impl VideoDownloader + 'static) -> Self {
        Self::Custom(std::sync::Arc::new(downloader))
    }

    pub async fn download_for_item(
        &self,
        media_repo: &MediaRepo<'_>,
        item_id: &str,
        url: &Url,
    ) -> Result<(Vec<Media>, VideoMetadata)> {
        match self {
            Self::Online(worker) => worker.download_for_item(media_repo, item_id, url).await,
            Self::Offline => {
                tracing::error!(
                    item_id = %item_id,
                    url = %url,
                    "Blocked outbound yt-dlp download in offline mode"
                );
                anyhow::bail!("Outbound yt-dlp download for {url} blocked in offline mode")
            }
            #[cfg(test)]
            Self::Custom(downloader) => {
                downloader.download_for_item(media_repo, item_id, url).await
            }
        }
    }

    pub async fn check_version(&self) -> Result<Option<String>> {
        match self {
            Self::Online(worker) => worker.check_version().await.map(Some),
            Self::Offline => Ok(None),
            #[cfg(test)]
            Self::Custom(downloader) => downloader.check_version().await,
        }
    }
}

#[derive(Debug, Clone)]
pub struct YtDlpWorker {
    config: MediaConfig,
    media_store: MediaStore,
}

impl YtDlpWorker {
    #[must_use]
    pub const fn new(config: MediaConfig, media_store: MediaStore) -> Self {
        Self { config, media_store }
    }

    /// Builds the argument vector passed to `yt-dlp` without shell interpolation.
    #[cfg(test)]
    pub fn build_args(item_id: &str, url: &Url, output_dir: &Path) -> Result<Vec<String>> {
        Self::build_args_with_limit(item_id, url, output_dir, DEFAULT_MAX_VIDEO_SIZE_MB)
    }

    /// Builds the argument vector passed to `yt-dlp` with an explicit `--max-filesize` cap in MiB.
    pub fn build_args_with_limit(
        item_id: &str,
        url: &Url,
        output_dir: &Path,
        max_video_size_mb: u64,
    ) -> Result<Vec<String>> {
        Self::validate_item_id(item_id)?;
        let canonical_url = canonical_youtube_watch_url(url)
            .ok_or_else(|| anyhow::anyhow!("URL is not a valid YouTube watch URL: {url}"))?;
        let output_dir_str = output_dir
            .to_str()
            .ok_or_else(|| anyhow::anyhow!("Output directory path is not valid UTF-8"))?;
        let max_mb = max_video_size_mb.max(1);

        Ok(vec![
            "--ignore-config".to_string(),
            "--no-progress".to_string(),
            "--no-playlist".to_string(),
            "--no-exec".to_string(),
            "--socket-timeout".to_string(),
            "30".to_string(),
            "--max-filesize".to_string(),
            format!("{max_mb}M"),
            "--format".to_string(),
            "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best".to_string(),
            "--merge-output-format".to_string(),
            "mp4".to_string(),
            "--write-thumbnail".to_string(),
            "--write-info-json".to_string(),
            "--paths".to_string(),
            output_dir_str.to_string(),
            "--output".to_string(),
            "video.%(ext)s".to_string(),
            "--".to_string(),
            canonical_url.into(),
        ])
    }

    /// Checks `yt-dlp --version` asynchronously without blocking Tokio runtime threads.
    pub async fn check_version(&self) -> Result<String> {
        let output = run_bounded_command_output(
            &self.config.ytdlp_path,
            ["--version"],
            MAX_YTDLP_VERSION_STDOUT_BYTES,
            MAX_YTDLP_STDERR_BYTES,
            YTDLP_VERSION_TIMEOUT,
        )
        .await
        .map_err(|err| match err {
            BoundedCommandError::TimedOut => anyhow::anyhow!("yt-dlp --version timed out"),
            BoundedCommandError::Spawn(e) => anyhow::anyhow!(
                "Failed to spawn yt-dlp at '{}': {e}",
                self.config.ytdlp_path.display()
            ),
            BoundedCommandError::Io(e) => anyhow::anyhow!("Failed reading yt-dlp --version: {e}"),
        })?;
        if !output.status.success() {
            anyhow::bail!("yt-dlp --version exited with {}", output.status);
        }
        Ok(String::from_utf8_lossy(&output.stdout).trim().to_owned())
    }

    pub async fn download_for_item(
        &self,
        media_repo: &MediaRepo<'_>,
        item_id: &str,
        url: &Url,
    ) -> Result<(Vec<Media>, VideoMetadata)> {
        Self::validate_item_id(item_id)?;
        let base_downloads = self.media_store.resolve_download_dir(&self.config.download_dir);
        let _ = self.media_store.validate_path_async(&base_downloads).await?;
        let item_dir = self.item_download_dir(item_id).await?;

        ensure_private_dir(self.media_store.base_dir()).await?;
        ensure_private_dir(&base_downloads).await?;
        let staging_dir = create_private_tempdir_async(
            Some(base_downloads),
            format!("{MEDIA_TEMP_PREFIX}{item_id}-"),
        )
        .await?;
        let verified_staging_dir = self.media_store.validate_path_async(staging_dir.path()).await?;
        let args = Self::build_args_with_limit(
            item_id,
            url,
            &verified_staging_dir,
            self.config.max_video_size_mb,
        )?;

        let result = self
            .download_stage_and_register(
                media_repo,
                item_id,
                &verified_staging_dir,
                &item_dir,
                &args,
            )
            .await;
        // Always clean up our unique staging directory off the async runtime thread; never delete
        // `downloads/<item_id>` on download/validation failure.
        let _ = tokio::task::spawn_blocking(move || staging_dir.close()).await;
        result
    }

    async fn download_stage_and_register(
        &self,
        media_repo: &MediaRepo<'_>,
        item_id: &str,
        verified_staging_dir: &Path,
        item_dir: &Path,
        args: &[String],
    ) -> Result<(Vec<Media>, VideoMetadata)> {
        let output = run_bounded_command_output(
            &self.config.ytdlp_path,
            args,
            0,
            MAX_YTDLP_STDERR_BYTES,
            YTDLP_TIMEOUT,
        )
        .await
        .map_err(|err| match err {
            BoundedCommandError::TimedOut => {
                anyhow::anyhow!("yt-dlp timed out after {}s", YTDLP_TIMEOUT.as_secs())
            }
            BoundedCommandError::Spawn(e) => anyhow::anyhow!(
                "Failed to spawn yt-dlp at '{}': {e}",
                self.config.ytdlp_path.display()
            ),
            BoundedCommandError::Io(e) => anyhow::anyhow!("Failed reading yt-dlp output: {e}"),
        })?;

        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr);
            anyhow::bail!("yt-dlp exited with {}: {}", output.status, stderr.trim());
        }

        let validated = self.inspect_and_validate_dir(verified_staging_dir).await?;
        let (installed, created_fresh_dir, verified_item_dir) =
            self.install_validated_into_item_dir(verified_staging_dir, item_dir, validated).await?;

        match self.record_validated_download(media_repo, item_id, installed).await {
            Ok(res) => Ok(res),
            Err(err) => {
                if created_fresh_dir
                    && media_repo.list_for_item(item_id).await.is_ok_and(|rows| rows.is_empty())
                {
                    let _ = tokio::fs::remove_dir_all(&verified_item_dir).await;
                }
                Err(err)
            }
        }
    }

    async fn install_validated_into_item_dir(
        &self,
        verified_staging_dir: &Path,
        item_dir: &Path,
        validated: ValidatedDownload,
    ) -> Result<(ValidatedDownload, bool, PathBuf)> {
        let verified_item_dir = self.media_store.validate_path_async(item_dir).await?;
        let video_name = validated
            .video_path
            .file_name()
            .ok_or_else(|| anyhow::anyhow!("Validated video path has no filename"))?
            .to_owned();
        let thumb_name = validated
            .thumbnail_file
            .as_ref()
            .map(|(path, _)| {
                path.file_name()
                    .ok_or_else(|| anyhow::anyhow!("Validated thumbnail path has no filename"))
                    .map(std::ffi::OsStr::to_owned)
            })
            .transpose()?;

        if let Err(rename_err) = tokio::fs::rename(verified_staging_dir, &verified_item_dir).await {
            let verified_item_dir = self.media_store.validate_path_async(item_dir).await?;
            let is_existing_dir = tokio::fs::symlink_metadata(&verified_item_dir)
                .await
                .is_ok_and(|meta| meta.is_dir() && !meta.file_type().is_symlink());
            if !is_existing_dir {
                return Err(rename_err.into());
            }

            let dest_video =
                self.media_store.validate_path_async(&verified_item_dir.join(&video_name)).await?;
            tokio::fs::rename(&validated.video_path, &dest_video).await?;
            let installed_thumb = match (validated.thumbnail_file, thumb_name) {
                (Some((src_thumb, size)), Some(name)) => {
                    let dest_thumb =
                        self.media_store.validate_path_async(&verified_item_dir.join(name)).await?;
                    tokio::fs::rename(&src_thumb, &dest_thumb).await?;
                    Some((dest_thumb, size))
                }
                _ => None,
            };
            return Ok((
                ValidatedDownload {
                    video_path: dest_video,
                    video_size: validated.video_size,
                    thumbnail_file: installed_thumb,
                    duration: validated.duration,
                    metadata: validated.metadata,
                },
                false,
                verified_item_dir,
            ));
        }

        let installed_video = verified_item_dir.join(video_name);
        let installed_thumb = validated
            .thumbnail_file
            .zip(thumb_name)
            .map(|((_, size), name)| (verified_item_dir.join(name), size));
        Ok((
            ValidatedDownload {
                video_path: installed_video,
                video_size: validated.video_size,
                thumbnail_file: installed_thumb,
                duration: validated.duration,
                metadata: validated.metadata,
            },
            true,
            verified_item_dir,
        ))
    }

    #[cfg(test)]
    pub async fn register_downloaded_files(
        &self,
        media_repo: &MediaRepo<'_>,
        item_id: &str,
        item_dir: &Path,
    ) -> Result<(Vec<Media>, VideoMetadata)> {
        Self::validate_item_id(item_id)?;
        let verified_dir = self.media_store.validate_path_async(item_dir).await?;
        let validated = self.inspect_and_validate_dir(&verified_dir).await?;
        self.record_validated_download(media_repo, item_id, validated).await
    }

    async fn inspect_and_validate_dir(&self, verified_dir: &Path) -> Result<ValidatedDownload> {
        let info_path = verified_dir.join("video.info.json");
        let info = tokio::fs::read(&info_path).await.map_or_else(
            |_| YtDlpInfoJson::default(),
            |info_bytes| serde_json::from_slice::<YtDlpInfoJson>(&info_bytes).unwrap_or_default(),
        );
        #[expect(clippy::cast_possible_truncation)]
        let duration =
            info.duration.filter(|d| d.is_finite() && *d >= 0.0).map(|d| d.round() as i64);
        let metadata = VideoMetadata {
            title: info.title.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
            description: info.description.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
            uploader: info.uploader.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
        };
        let _ = tokio::fs::remove_file(&info_path).await;

        let mut entries = tokio::fs::read_dir(verified_dir).await?;
        let mut video_file: Option<(PathBuf, i64)> = None;
        let mut thumbnail_file: Option<(PathBuf, i64)> = None;

        while let Some(entry) = entries.next_entry().await? {
            let path = entry.path();
            let ft = entry.file_type().await?;
            if ft.is_symlink() || !ft.is_file() {
                continue;
            }
            let meta = entry.metadata().await?;
            let size = i64::try_from(meta.len()).unwrap_or(i64::MAX);
            let ext =
                path.extension().and_then(|e| e.to_str()).map_or_default(str::to_ascii_lowercase);

            match ext.as_str() {
                "mp4" | "webm" | "mkv" | "m4v" if video_file.is_none() => {
                    video_file = Some((path, size));
                }
                "webp" | "jpg" | "jpeg" | "png" if thumbnail_file.is_none() => {
                    thumbnail_file = Some((path, size));
                }
                _ => {
                    let _ = tokio::fs::remove_file(&path).await;
                }
            }
        }

        let Some((video_path, video_size)) = video_file else {
            anyhow::bail!("yt-dlp completed without producing a video file");
        };

        let max_bytes =
            i64::try_from(self.config.max_video_size_mb.max(1).saturating_mul(1024 * 1024))
                .unwrap_or(i64::MAX);
        if video_size > max_bytes {
            anyhow::bail!(
                "Downloaded video exceeds max_video_size_mb limit ({video_size} bytes > {max_bytes} bytes)"
            );
        }

        tighten_private_file_if_exists(&video_path).await;
        if let Some((ref thumb_path, _)) = thumbnail_file {
            tighten_private_file_if_exists(thumb_path).await;
        }

        Ok(ValidatedDownload { video_path, video_size, thumbnail_file, duration, metadata })
    }

    async fn record_validated_download(
        &self,
        media_repo: &MediaRepo<'_>,
        item_id: &str,
        validated: ValidatedDownload,
    ) -> Result<(Vec<Media>, VideoMetadata)> {
        let video_rel = self.media_store.relative_path_async(&validated.video_path).await?;
        let thumb_rel_and_size = match validated.thumbnail_file {
            Some((thumb_path, size)) => {
                Some((self.media_store.relative_path_async(&thumb_path).await?, size))
            }
            None => None,
        };

        let mut specs = vec![crate::db::NewMediaSpec {
            media_type: MediaType::Video,
            path: &video_rel,
            file_size: Some(validated.video_size),
            duration: validated.duration,
        }];
        if let Some((ref thumb_rel, size)) = thumb_rel_and_size {
            specs.push(crate::db::NewMediaSpec {
                media_type: MediaType::Thumbnail,
                path: thumb_rel,
                file_size: Some(size),
                duration: None,
            });
        }
        let registered = media_repo.create_batch(item_id, &specs).await?;

        Ok((registered, validated.metadata))
    }

    async fn item_download_dir(&self, item_id: &str) -> Result<PathBuf> {
        let base_downloads = self.media_store.resolve_download_dir(&self.config.download_dir);
        let candidate = base_downloads.join(item_id);
        self.media_store.validate_path_async(&candidate).await
    }

    fn validate_item_id(item_id: &str) -> Result<()> {
        if item_id.is_empty()
            || item_id.len() > 64
            || !item_id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
        {
            anyhow::bail!("Invalid item_id for media storage: '{item_id}'");
        }
        Ok(())
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::{
        db::{Db, NewItem},
        domain::ContentType,
    };

    #[test]
    fn test_build_args_enforces_canonical_youtube_url_and_safe_item_id() {
        let url = Url::parse("https://youtu.be/dQw4w9WgXcQ?t=42").unwrap();
        let out_dir = Path::new("/tmp/roche-test/downloads/item-123");
        let args = YtDlpWorker::build_args("item-123", &url, out_dir).unwrap();

        assert!(args.contains(&"--no-playlist".to_string()));
        assert!(args.contains(&"--no-exec".to_string()));
        assert_eq!(args[args.len() - 2], "--");
        assert_eq!(args[args.len() - 1], "https://www.youtube.com/watch?v=dQw4w9WgXcQ");

        // Rejects non-YouTube URLs
        let other = Url::parse("https://example.com/watch?v=dQw4w9WgXcQ").unwrap();
        assert!(YtDlpWorker::build_args("item-123", &other, out_dir).is_err());

        // Rejects path traversal in item_id
        assert!(YtDlpWorker::build_args("../evil", &url, out_dir).is_err());
    }

    #[tokio::test]
    async fn test_register_downloaded_files_parses_info_json_and_creates_media_rows() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let watch_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Test Video",
                url: &watch_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        let temp_base =
            std::env::temp_dir().join(format!("roche-ytdlp-test-{}", uuid::Uuid::new_v4()));
        let store = MediaStore::new(&temp_base);
        let cfg = MediaConfig {
            ytdlp_path: PathBuf::from("/usr/local/bin/yt-dlp"),
            download_dir: temp_base.join("downloads"),
            max_concurrent_downloads: 2,
            max_video_size_mb: 500,
            auto_download_videos: false,
        };
        let worker = YtDlpWorker::new(cfg, store);

        let item_dir = temp_base.join("downloads").join(&item.id);
        tokio::fs::create_dir_all(&item_dir).await.unwrap();
        tokio::fs::write(
            item_dir.join("video.info.json"),
            br#"{"duration": 213.4, "title": "Info Title", "uploader": "Channel X"}"#,
        )
        .await
        .unwrap();
        tokio::fs::write(item_dir.join("video.mp4"), b"fake-mp4-video-bytes").await.unwrap();
        tokio::fs::write(item_dir.join("video.webp"), b"fake-webp-thumb").await.unwrap();

        let (media, meta) =
            worker.register_downloaded_files(&db.media(), &item.id, &item_dir).await.unwrap();
        assert_eq!(media.len(), 2);
        assert_eq!(meta.title.as_deref(), Some("Info Title"));
        assert_eq!(meta.uploader.as_deref(), Some("Channel X"));

        let loaded_item = db.items().get(&item.id).await.unwrap().unwrap();
        assert_eq!(loaded_item.duration, Some(213));
        assert!(loaded_item.thumbnail_media_id.is_some());

        // info.json was cleaned up after ingestion
        assert!(!item_dir.join("video.info.json").exists());

        let _ = tokio::fs::remove_dir_all(&temp_base).await;
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn test_download_for_item_does_not_delete_symlink_escape_target() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let watch_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();

        let temp_base =
            std::env::temp_dir().join(format!("roche-ytdlp-sym-{}", uuid::Uuid::new_v4()));
        let outside_dir =
            std::env::temp_dir().join(format!("roche-ytdlp-outside-{}", uuid::Uuid::new_v4()));
        let sentinel = outside_dir.join("item-123").join("keep-me.txt");
        tokio::fs::create_dir_all(sentinel.parent().unwrap()).await.unwrap();
        tokio::fs::write(&sentinel, b"do-not-delete").await.unwrap();

        tokio::fs::create_dir_all(&temp_base).await.unwrap();
        std::os::unix::fs::symlink(&outside_dir, temp_base.join("downloads")).unwrap();

        let store = MediaStore::new(&temp_base);
        let cfg = MediaConfig {
            ytdlp_path: PathBuf::from("/usr/local/bin/yt-dlp"),
            download_dir: temp_base.join("downloads"),
            max_concurrent_downloads: 2,
            max_video_size_mb: 500,
            auto_download_videos: false,
        };
        let worker = YtDlpWorker::new(cfg, store);

        let err = worker.download_for_item(&db.media(), "item-123", &watch_url).await;
        assert!(err.is_err());
        assert!(
            sentinel.exists(),
            "validate_path failure must never delete outside symlink target"
        );

        let _ = tokio::fs::remove_dir_all(&temp_base).await;
        let _ = tokio::fs::remove_dir_all(&outside_dir).await;
    }

    #[cfg(unix)]
    async fn write_fake_ytdlp_script(path: &Path, actions: &str) {
        use std::os::unix::fs::PermissionsExt;

        let script = format!(
            "#!/bin/sh\n\
             dir=\"\"\n\
             out=\"\"\n\
             while [ $# -gt 0 ]; do\n\
               if [ \"$1\" = \"--paths\" ]; then\n\
                 shift\n\
                 dir=\"$1\"\n\
               elif [ \"$1\" = \"--output\" ]; then\n\
                 shift\n\
                 out=\"$1\"\n\
               fi\n\
               shift\n\
             done\n\
             if [ -z \"$dir\" ]; then\n\
               dir=$(dirname \"$out\")\n\
             fi\n\
             {actions}\n"
        );
        tokio::fs::write(path, script).await.unwrap();
        tokio::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700)).await.unwrap();
    }

    #[cfg(unix)]
    async fn assert_no_leftover_staging_dirs(downloads_dir: &Path) {
        let mut entries = tokio::fs::read_dir(downloads_dir).await.unwrap();
        while let Some(entry) = entries.next_entry().await.unwrap() {
            assert!(
                !entry.file_name().to_string_lossy().starts_with(".tmp-"),
                "Found leftover staging directory: {:?}",
                entry.file_name()
            );
        }
    }

    #[cfg(unix)]
    async fn create_test_video_item(db: &Db, watch_url: &Url) -> String {
        db.items()
            .create(&NewItem {
                feed_id: None,
                title: "Staged Video",
                url: watch_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap()
            .id
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn test_download_for_item_stages_downloads_and_preserves_existing_files_on_failure() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let watch_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let item_id = create_test_video_item(&db, &watch_url).await;

        let temp_base =
            std::env::temp_dir().join(format!("roche-ytdlp-stage-{}", uuid::Uuid::new_v4()));
        let scripts_dir =
            std::env::temp_dir().join(format!("roche-ytdlp-bin-{}", uuid::Uuid::new_v4()));
        tokio::fs::create_dir_all(&scripts_dir).await.unwrap();

        let ok_script = scripts_dir.join("ytdlp-ok.sh");
        write_fake_ytdlp_script(
            &ok_script,
            "printf 'first-valid-video' > \"$dir/video.mp4\"\n\
             printf 'first-valid-thumb' > \"$dir/video.webp\"\n\
             printf '{\"duration\": 42.0, \"title\": \"Staged Title\"}' > \"$dir/video.info.json\"\n\
             exit 0",
        )
        .await;
        let fail_script = scripts_dir.join("ytdlp-fail.sh");
        write_fake_ytdlp_script(
            &fail_script,
            "printf 'partial-broken-bytes' > \"$dir/video.mp4.part\"\nexit 1",
        )
        .await;
        let oversized_script = scripts_dir.join("ytdlp-big.sh");
        write_fake_ytdlp_script(
            &oversized_script,
            "dd if=/dev/zero of=\"$dir/video.mp4\" bs=1048576 count=2 2>/dev/null\nexit 0",
        )
        .await;

        let store = MediaStore::new(&temp_base);
        let downloads_dir = temp_base.join("downloads");
        let make_worker = |script: PathBuf| {
            YtDlpWorker::new(
                MediaConfig {
                    ytdlp_path: script,
                    download_dir: downloads_dir.clone(),
                    max_concurrent_downloads: 2,
                    max_video_size_mb: 1,
                    auto_download_videos: false,
                },
                store.clone(),
            )
        };

        // 1. Initial staged download installs into downloads/<item_id>.
        let ok_worker = make_worker(ok_script);
        let (media, meta) =
            ok_worker.download_for_item(&db.media(), &item_id, &watch_url).await.unwrap();
        assert_eq!(media.len(), 2);
        assert_eq!(meta.title.as_deref(), Some("Staged Title"));
        let item_dir = downloads_dir.join(&item_id);
        assert_eq!(
            tokio::fs::read(item_dir.join("video.mp4")).await.unwrap(),
            b"first-valid-video"
        );
        assert_eq!(
            tokio::fs::read(item_dir.join("video.webp")).await.unwrap(),
            b"first-valid-thumb"
        );

        // 2. Failed or oversized downloads never wipe already-registered files in downloads/<item_id>.
        assert!(
            make_worker(fail_script)
                .download_for_item(&db.media(), &item_id, &watch_url)
                .await
                .is_err()
        );
        assert!(
            make_worker(oversized_script)
                .download_for_item(&db.media(), &item_id, &watch_url)
                .await
                .is_err()
        );
        assert_eq!(
            tokio::fs::read(item_dir.join("video.mp4")).await.unwrap(),
            b"first-valid-video"
        );
        assert_eq!(
            tokio::fs::read(item_dir.join("video.webp")).await.unwrap(),
            b"first-valid-thumb"
        );

        // 3. Re-download into an existing downloads/<item_id> preserves sibling files cleanly
        //    and updates existing media rows in-place instead of creating duplicates.
        let keep_sibling = item_dir.join("existing.jpg");
        tokio::fs::write(&keep_sibling, b"sibling-file").await.unwrap();
        assert!(ok_worker.download_for_item(&db.media(), &item_id, &watch_url).await.is_ok());
        assert!(keep_sibling.exists());
        assert_eq!(db.media().list_for_item(&item_id).await.unwrap().len(), 2);

        assert_no_leftover_staging_dirs(&downloads_dir).await;
        let _ = tokio::fs::remove_dir_all(&temp_base).await;
        let _ = tokio::fs::remove_dir_all(&scripts_dir).await;
    }

    #[tokio::test]
    async fn test_offline_video_downloader_blocks_downloads_without_spawning() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let downloader = DynVideoDownloader::offline();
        let watch_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();

        assert_eq!(downloader.check_version().await.unwrap(), None);
        let err = downloader
            .download_for_item(&db.media(), "item-offline", &watch_url)
            .await
            .unwrap_err();
        assert!(err.to_string().contains("offline mode"), "unexpected error: {err}");
    }
}
