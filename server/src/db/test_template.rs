//! Fast pre-migrated SQLite template cache for `Db::connect("sqlite::memory:")` in tests.
//!
//! Running all embedded SQL migrations, `PRAGMA foreign_key_check`, and startup maintenance on
//! every `Db::connect("sqlite::memory:")` call repeats identical DDL work hundreds of times per
//! test process. This module lazily builds a single template database once per process through
//! the unmodified production `Db::connect_direct` path, checkpoints its WAL and switches back
//! to `DELETE` journal mode, caches the resulting single-file SQLite image in RAM, and clones
//! those bytes into an isolated per-database `TempDir` for each anonymous in-memory test database.
//!
//! Cloned test databases run with `journal_mode = "wal"`, `auto_vacuum = 2` (`INCREMENTAL`,
//! inherited from the template), `foreign_keys = 1`, `synchronous = 0` (`OFF`), and
//! `temp_store = 2` (`MEMORY`), matching production WAL and `auto_vacuum` semantics closer than
//! raw `:memory:` while avoiding fsync overhead.

use std::{
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use anyhow::{Context, Result};
use sqlx::sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions, SqliteSynchronous};
use tokio::sync::OnceCell;

use super::Db;

const TEMPLATE_DIR_PREFIX: &str = "roche-test-template-";
const INSTANCE_DIR_PREFIX: &str = "roche-test-db-";
const DB_FILENAME: &str = "test.db";
const SQLITE_HEADER_MAGIC: &[u8; 16] = b"SQLite format 3\0";

static TEMPLATE_BYTES: OnceCell<Box<[u8]>> = OnceCell::const_new();

/// RAII guard owning the per-test temporary SQLite directory.
///
/// Captured inside `SqlitePoolOptions::after_connect` (stored inside `PoolInner.options`) and
/// referenced from [`Db`] via `Arc<TestDirGuard>` so the directory cannot be deleted while any
/// [`Db`] clone, `SqlitePool` clone, active connection, transaction, or spawned `sqlx`
/// `return_to_pool()` task still references the database.
#[derive(Debug)]
pub(super) struct TestDirGuard {
    dir: Option<tempfile::TempDir>,
    path: PathBuf,
}

impl TestDirGuard {
    fn new(dir: tempfile::TempDir) -> Self {
        let path = dir.path().to_path_buf();
        Self { dir: Some(dir), path }
    }

    #[must_use]
    pub(super) fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TestDirGuard {
    fn drop(&mut self) {
        let Some(dir) = self.dir.take() else {
            return;
        };
        // Fast path: zero overhead when SQLite's worker thread has already finished closing.
        if dir.close().err().is_none_or(|err| err.kind() == std::io::ErrorKind::NotFound) {
            return;
        }
        // Slow path: `sqlx-sqlite` drops `ConnectionWorker` without joining the OS thread
        // running `sqlite3_close()` / `sqlite3WalClose()`. Retry briefly if cleanup raced with
        // sidecar removal (`ENOTEMPTY`) or handle release on Windows (`ERROR_SHARING_VIOLATION`).
        for delay_ms in [1_u64, 2, 5, 10, 20, 50, 100, 200] {
            std::thread::sleep(Duration::from_millis(delay_ms));
            if std::fs::remove_dir_all(&self.path)
                .err()
                .is_none_or(|err| err.kind() == std::io::ErrorKind::NotFound)
            {
                return;
            }
        }
    }
}

/// Returns `true` for exact anonymous in-memory connection strings (`"sqlite::memory:"` or
/// `":memory:"`) eligible for the pre-migrated template shortcut.
///
/// File paths and custom `sqlite:file:...` URIs return `false` so migration, compaction,
/// `auto_vacuum`, permission, and WAL-lock tests always exercise the full production path.
pub(super) fn is_in_memory_shortcut(path: &Path) -> bool {
    matches!(path.to_str(), Some("sqlite::memory:" | ":memory:"))
}

/// Clones the process-wide pre-migrated SQLite template into a fresh isolated `TempDir` and opens
/// a WAL-mode `SqlitePool` (`journal_mode = "wal"`, `auto_vacuum = 2`, `foreign_keys = 1`,
/// `synchronous = 0`, `temp_store = 2`) without re-running migrations or startup maintenance.
pub(super) async fn connect_from_template() -> Result<Db> {
    let template_bytes: &'static [u8] =
        TEMPLATE_BYTES.get_or_try_init(build_template_bytes).await?;

    let (test_dir, db_path) =
        tokio::task::spawn_blocking(move || materialize_template_dir(template_bytes))
            .await
            .context("Test SQLite template materialization task failed")??;

    let dir_guard = Arc::new(TestDirGuard::new(test_dir));
    let pool_dir_guard = Arc::clone(&dir_guard);

    let connect_options = SqliteConnectOptions::new()
        .filename(&db_path)
        .create_if_missing(false)
        .foreign_keys(true)
        .journal_mode(SqliteJournalMode::Wal)
        .synchronous(SqliteSynchronous::Off)
        .busy_timeout(Duration::from_secs(30))
        .statement_cache_capacity(512)
        .pragma("temp_store", "MEMORY");

    let pool = SqlitePoolOptions::new()
        .max_connections(5)
        .idle_timeout(None)
        .max_lifetime(None)
        .after_connect(move |_conn, _meta| {
            // Move `pool_dir_guard` into `PoolInner.options` so the temp directory outlives every
            // `SqlitePool` clone, active connection, transaction, and spawned `return_to_pool()`
            // task even if `Db` is dropped first.
            let _ = Arc::as_ptr(&pool_dir_guard);
            Box::pin(std::future::ready(Ok(())))
        })
        .connect_with(connect_options)
        .await
        .with_context(|| {
            format!("Failed to open cloned test SQLite database at {}", db_path.display())
        })?;

    Ok(Db::from_test_template(pool, dir_guard))
}

/// Builds the single-file pre-migrated SQLite template image once per test process.
///
/// Builds in `std::env::temp_dir()` through the exact unmodified production `Db::connect_direct`
/// path (all embedded SQL migrations, `PRAGMA foreign_key_check`, and startup maintenance),
/// checkpoints the WAL and switches back to `DELETE` journal mode, closes all pools cleanly,
/// reads the resulting single-file SQLite bytes into RAM, and immediately drops the build
/// `TempDir` so zero template files remain on disk.
async fn build_template_bytes() -> Result<Box<[u8]>> {
    let build_dir = TestDirGuard::new(
        tokio::task::spawn_blocking(|| {
            tempfile::Builder::new()
                .prefix(TEMPLATE_DIR_PREFIX)
                .tempdir()
                .context("Failed to create temporary directory for template SQLite build")
        })
        .await
        .context("Template directory creation task failed")??,
    );
    let template_path = build_dir.path().join("template.db");

    let db = Db::connect_direct(&template_path, true).await?;
    db.pool.close().await;
    drop(db);

    // Reopen with a single connection to guarantee a clean TRUNCATE checkpoint and switch the
    // database header back to `DELETE` journal mode so the template is self-contained in one file.
    let finalize_options = SqliteConnectOptions::new()
        .filename(&template_path)
        .create_if_missing(false)
        .journal_mode(SqliteJournalMode::Wal)
        .busy_timeout(Duration::from_secs(30));
    let finalize_pool = SqlitePoolOptions::new()
        .max_connections(1)
        .idle_timeout(None)
        .max_lifetime(None)
        .connect_with(finalize_options)
        .await
        .context("Failed to reopen template SQLite database for WAL finalization")?;

    let finalize_res: Result<()> = async {
        let (busy, _log, _checkpointed): (i64, i64, i64) =
            sqlx::query_as("PRAGMA wal_checkpoint(TRUNCATE)")
                .fetch_one(&finalize_pool)
                .await
                .context("Failed to checkpoint template SQLite WAL")?;
        anyhow::ensure!(busy == 0, "Template SQLite WAL checkpoint was blocked (busy={busy})");

        let journal_mode: String = sqlx::query_scalar("PRAGMA journal_mode = DELETE")
            .fetch_one(&finalize_pool)
            .await
            .context("Failed to switch template SQLite journal_mode to DELETE")?;
        anyhow::ensure!(
            journal_mode.eq_ignore_ascii_case("delete"),
            "Expected template SQLite journal_mode=delete, got {journal_mode}"
        );
        Ok(())
    }
    .await;
    finalize_pool.close().await;
    finalize_res?;

    let bytes = tokio::fs::read(&template_path).await.with_context(|| {
        format!("Failed to read template SQLite DB {}", template_path.display())
    })?;
    anyhow::ensure!(
        bytes.starts_with(SQLITE_HEADER_MAGIC),
        "Template SQLite file does not start with a valid SQLite 3 header"
    );

    drop(build_dir);
    Ok(bytes.into_boxed_slice())
}

fn materialize_template_dir(bytes: &[u8]) -> Result<(tempfile::TempDir, PathBuf)> {
    #[cfg(target_os = "linux")]
    {
        // Honor an explicit `TMPDIR` so callers in small `--shm-size` containers can opt out of
        // `/dev/shm` cleanly while default Linux/CI environments keep tmpfs speed.
        let shm = Path::new("/dev/shm");
        if std::env::var_os("TMPDIR").is_none_or(|v| v.is_empty())
            && shm.is_dir()
            && let Ok(dir) = tempfile::Builder::new().prefix(INSTANCE_DIR_PREFIX).tempdir_in(shm)
        {
            let db_path = dir.path().join(DB_FILENAME);
            if std::fs::write(&db_path, bytes).is_ok() {
                return Ok((dir, db_path));
            }
            // Fall back to `std::env::temp_dir()` if `/dev/shm` ran out of space or denied write.
            drop(dir);
        }
    }

    let dir = tempfile::Builder::new()
        .prefix(INSTANCE_DIR_PREFIX)
        .tempdir()
        .context("Failed to create temporary directory for cloned test SQLite database")?;
    let db_path = dir.path().join(DB_FILENAME);
    std::fs::write(&db_path, bytes).with_context(|| {
        format!("Failed to write cloned test SQLite database to {}", db_path.display())
    })?;
    Ok((dir, db_path))
}

mod tests {
    use std::path::Path;

    use url::Url;

    use super::{Db, is_in_memory_shortcut};
    use crate::db::{
        ContentType, FeedType, ItemFilter, NewItem, flush_fts_pending, verify_and_heal_fts_index,
        verify_foreign_key_integrity,
    };

    #[tokio::test]
    async fn test_template_cloned_dbs_are_isolated() {
        assert!(is_in_memory_shortcut(Path::new("sqlite::memory:")));
        assert!(is_in_memory_shortcut(Path::new(":memory:")));
        assert!(!is_in_memory_shortcut(Path::new("sqlite:file:memdb1?mode=memory&cache=shared")));
        assert!(!is_in_memory_shortcut(Path::new("/tmp/roche.db")));

        let first_db = Db::connect("sqlite::memory:").await.expect("connect first templated db");
        let second_db = Db::connect(":memory:").await.expect("connect second templated db");

        let first_dir = first_db.test_dir_path().expect("first db must use template dir");
        let second_dir = second_db.test_dir_path().expect("second db must use template dir");
        assert_ne!(first_dir, second_dir, "each cloned test db must own a distinct temp dir");

        let first_feed_url = Url::parse("https://alpha.example.test/rss.xml").expect("valid url");
        let first_feed = first_db
            .feeds()
            .create(FeedType::Rss, &first_feed_url, Some("Alpha Feed"), None)
            .await
            .expect("create feed in first db");
        let item_url = Url::parse("https://alpha.example.test/post-1").expect("valid url");
        let first_item = first_db
            .items()
            .create(&NewItem {
                feed_id: Some(&first_feed.id),
                title: "Isolated First Entry",
                url: &item_url,
                author: Some("Alice"),
                published_at: None,
                summary: Some("Only present in first_db"),
                content_type: ContentType::Article,
            })
            .await
            .expect("create item in first db");

        assert_eq!(first_db.feeds().list().await.expect("list first feeds").len(), 1);
        assert_eq!(first_db.items().count_unread().await.expect("count first unread"), 1);
        assert!(
            first_db.items().get(&first_item.id).await.expect("get item in first db").is_some()
        );

        assert!(
            second_db.feeds().list().await.expect("list second feeds").is_empty(),
            "writes in first_db must never appear in second_db"
        );
        assert_eq!(
            second_db.items().count_unread().await.expect("count second unread"),
            0,
            "unread items from first_db must never leak into second_db"
        );
        assert!(
            second_db.items().get(&first_item.id).await.expect("get item in second db").is_none(),
            "entries from first_db must never appear in second_db"
        );

        let second_feed_url = Url::parse("https://beta.example.test/rss.xml").expect("valid url");
        let second_feed = second_db
            .feeds()
            .create(FeedType::Rss, &second_feed_url, Some("Beta Feed"), None)
            .await
            .expect("create feed in second db");
        let listed_first = first_db.feeds().list().await.expect("re-list first feeds");
        let listed_second = second_db.feeds().list().await.expect("re-list second feeds");
        assert_eq!(listed_first.len(), 1);
        assert_eq!(listed_first[0].id, first_feed.id);
        assert_eq!(listed_second.len(), 1);
        assert_eq!(listed_second[0].id, second_feed.id);
    }

    #[tokio::test]
    async fn test_template_db_configures_pragmas_foreign_keys_and_storage_upgrade() {
        let db = Db::connect("sqlite::memory:").await.expect("connect templated db");

        let journal_mode: String = sqlx::query_scalar("PRAGMA journal_mode")
            .fetch_one(db.pool())
            .await
            .expect("read PRAGMA journal_mode");
        assert!(
            journal_mode.eq_ignore_ascii_case("wal"),
            "templated test db must use WAL journal mode, got {journal_mode}"
        );

        let auto_vacuum: i64 = sqlx::query_scalar("PRAGMA auto_vacuum")
            .fetch_one(db.pool())
            .await
            .expect("read PRAGMA auto_vacuum");
        assert_eq!(auto_vacuum, 2, "templated test db must inherit auto_vacuum = INCREMENTAL (2)");

        let fk_enabled: i64 = sqlx::query_scalar("PRAGMA foreign_keys")
            .fetch_one(db.pool())
            .await
            .expect("read PRAGMA foreign_keys");
        assert_eq!(fk_enabled, 1, "PRAGMA foreign_keys must be enabled on cloned test db");

        let synchronous: i64 = sqlx::query_scalar("PRAGMA synchronous")
            .fetch_one(db.pool())
            .await
            .expect("read PRAGMA synchronous");
        assert_eq!(synchronous, 0, "PRAGMA synchronous must be OFF (0) on cloned test db");

        let temp_store: i64 = sqlx::query_scalar("PRAGMA temp_store")
            .fetch_one(db.pool())
            .await
            .expect("read PRAGMA temp_store");
        assert_eq!(temp_store, 2, "PRAGMA temp_store must be MEMORY (2) on cloned test db");

        let bad_fk = sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state) VALUES ('missing-entry', 'unread')",
        )
        .execute(db.pool())
        .await;
        assert!(bad_fk.is_err(), "foreign key constraint must reject orphaned entry_state row");

        let upgrade_ver: i64 =
            sqlx::query_scalar("SELECT storage_upgrade_version FROM sync_clock WHERE id = 1")
                .fetch_one(db.pool())
                .await
                .expect("read sync_clock.storage_upgrade_version");
        assert_eq!(upgrade_ver, 1, "template db must have startup storage_upgrade_version == 1");

        verify_foreign_key_integrity(db.pool()).await.expect("foreign_key_check must pass");
    }

    #[tokio::test]
    async fn test_template_db_fts5_triggers_and_queries_work() {
        let db = Db::connect("sqlite::memory:").await.expect("connect templated db");

        let url = Url::parse("https://fts.example.test/article-1").expect("valid url");
        let item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "TemplateFtsQuantumEssay",
                url: &url,
                author: Some("Ada"),
                published_at: None,
                summary: Some("Testing FTS5 indexing on cloned template DB"),
                content_type: ContentType::Article,
            })
            .await
            .expect("create FTS test item");

        let title_hits = db
            .items()
            .list_filtered_page(&ItemFilter {
                search: Some("TemplateFtsQuantumEssay".to_owned()),
                ..ItemFilter::default()
            })
            .await
            .expect("query title via FTS5");
        assert_eq!(title_hits.items.len(), 1);
        assert_eq!(title_hits.items[0].id, item.id);

        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p><a href=\"https://example.test\" rel=\"noopener\">TemplateFtsBodyToken</a></p>', 'article')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&item.id)
        .execute(db.pool())
        .await
        .expect("upsert entry_content to fire FTS trigger");
        let flushed = flush_fts_pending(db.pool()).await.expect("flush fts_pending");
        assert!(flushed >= 1, "entry_content trigger must enqueue row in fts_pending");

        let body_hits: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'TemplateFtsBodyToken'",
        )
        .fetch_one(db.pool())
        .await
        .expect("query body token in entries_fts");
        assert_eq!(body_hits, 1);

        let markup_hits: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'noopener OR href'",
        )
        .fetch_one(db.pool())
        .await
        .expect("verify HTML attributes stripped from entries_fts");
        assert_eq!(markup_hits, 0);

        assert!(
            !verify_and_heal_fts_index(db.pool()).await.expect("verify FTS integrity"),
            "entries_fts must remain healthy without needing rebuild"
        );
    }

    #[tokio::test]
    async fn test_template_db_matches_freshly_migrated_schema_parity() {
        let templated = Db::connect("sqlite::memory:").await.expect("connect templated db");

        let fresh_dir = tempfile::tempdir().expect("create fresh db tempdir");
        let fresh_path = fresh_dir.path().join("fresh.db");
        let fresh = Db::connect(&fresh_path).await.expect("connect freshly migrated file db");
        assert!(
            fresh.test_dir_path().is_none(),
            "file-backed Db::connect must stay on the unmodified production path"
        );

        let master_sql = "SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name";
        let templated_objects: Vec<(String, String, String, Option<String>)> =
            sqlx::query_as(master_sql)
                .fetch_all(templated.pool())
                .await
                .expect("read templated sqlite_master");
        let fresh_objects: Vec<(String, String, String, Option<String>)> =
            sqlx::query_as(master_sql)
                .fetch_all(fresh.pool())
                .await
                .expect("read fresh sqlite_master");
        assert!(!templated_objects.is_empty(), "sqlite_master must be populated");
        assert_eq!(
            templated_objects, fresh_objects,
            "templated sqlite_master objects must match a freshly migrated DB identically"
        );

        let migrations_sql = "SELECT version, description, success, checksum
                              FROM _sqlx_migrations
                              ORDER BY version ASC";
        let templated_migrations: Vec<(i64, String, bool, Vec<u8>)> =
            sqlx::query_as(migrations_sql)
                .fetch_all(templated.pool())
                .await
                .expect("read templated _sqlx_migrations");
        let fresh_migrations: Vec<(i64, String, bool, Vec<u8>)> = sqlx::query_as(migrations_sql)
            .fetch_all(fresh.pool())
            .await
            .expect("read fresh _sqlx_migrations");
        assert!(!templated_migrations.is_empty(), "_sqlx_migrations must be populated");
        assert!(
            templated_migrations.iter().all(|(_, _, ok, _)| *ok),
            "every embedded migration must be marked successful"
        );
        assert_eq!(
            templated_migrations, fresh_migrations,
            "templated _sqlx_migrations must match a freshly migrated DB identically"
        );

        fresh.pool().close().await;
        drop(fresh);
    }

    #[tokio::test]
    async fn test_template_temp_dir_survives_db_clones_and_cloned_pool() {
        // 1. Shared ownership across `Db` clones with explicit pool close.
        let primary = Db::connect("sqlite::memory:").await.expect("connect primary templated db");
        let shared_dir = primary
            .test_dir_path()
            .expect("templated Db must own a temporary directory")
            .to_path_buf();
        assert!(shared_dir.is_dir(), "temp dir must exist while Db is alive");

        let cloned = primary.clone();
        drop(primary);
        assert!(shared_dir.is_dir(), "temp dir must stay alive while a Db clone remains");

        let ok: i64 = sqlx::query_scalar("SELECT 1")
            .fetch_one(cloned.pool())
            .await
            .expect("query via surviving Db clone");
        assert_eq!(ok, 1);

        cloned.pool().close().await;
        tokio::task::yield_now().await;
        drop(cloned);
        assert!(
            !shared_dir.exists(),
            "temp dir {} must be deleted once all Db clones drop",
            shared_dir.display()
        );

        // 2. Cloned `SqlitePool` outlives `Db` (guard is pinned in `PoolInner.options`).
        let pool_dir = tokio::task::spawn_blocking(|| {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("build current_thread test runtime");
            let dir_path = rt.block_on(async {
                let db = Db::connect("sqlite::memory:").await.expect("connect templated db");
                let dir_path = db
                    .test_dir_path()
                    .expect("templated Db must own a temporary directory")
                    .to_path_buf();
                let pool = db.pool().clone();

                drop(db);
                assert!(
                    dir_path.is_dir(),
                    "temp dir must remain alive after Db drops while cloned SqlitePool lives"
                );

                sqlx::query(
                    "INSERT INTO entries (id, kind, title)
                     VALUES ('pool-outlives-db', 'article', 'Surviving Pool Entry')",
                )
                .execute(&pool)
                .await
                .expect("write via surviving SqlitePool after Db drop");
                let title: String =
                    sqlx::query_scalar("SELECT title FROM entries WHERE id = 'pool-outlives-db'")
                        .fetch_one(&pool)
                        .await
                        .expect("read via surviving SqlitePool after Db drop");
                assert_eq!(title, "Surviving Pool Entry");

                drop(pool);
                dir_path
            });
            // Dropping the runtime drains any spawned `return_to_pool()` tasks holding
            // `Arc<PoolInner>`, deterministically releasing the final `Arc<TestDirGuard>`.
            drop(rt);
            dir_path
        })
        .await
        .expect("join cloned-pool lifetime test task");

        assert!(
            !pool_dir.exists(),
            "temp dir {} must be deleted once cloned SqlitePool and return_to_pool tasks drop",
            pool_dir.display()
        );
    }

    #[tokio::test]
    async fn test_template_temp_dir_cleaned_up_on_implicit_drop() {
        let implicit_dir = tokio::task::spawn_blocking(|| {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("build current_thread test runtime");
            let dir_path = rt.block_on(async {
                let db =
                    Db::connect("sqlite::memory:").await.expect("connect implicit templated db");
                let dir_path = db
                    .test_dir_path()
                    .expect("templated Db must own a temporary directory")
                    .to_path_buf();
                let feed_url =
                    Url::parse("https://cleanup.example.test/rss.xml").expect("valid url");
                let created = db
                    .feeds()
                    .create(FeedType::Rss, &feed_url, Some("Cleanup Feed"), None)
                    .await
                    .expect("write WAL transaction before implicit drop");
                assert_ne!(created.id, "");
                assert!(dir_path.is_dir());

                // Drop `Db` implicitly without calling `db.pool().close().await`.
                drop(db);
                dir_path
            });
            drop(rt);
            dir_path
        })
        .await
        .expect("join implicit-drop cleanup test task");

        assert!(
            !implicit_dir.exists(),
            "temp dir {} must be deleted on implicit Db drop without explicit pool.close()",
            implicit_dir.display()
        );
    }
}
