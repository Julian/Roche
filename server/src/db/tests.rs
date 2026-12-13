#![allow(clippy::unwrap_used)]

use url::Url;

use super::*;

#[tokio::test]
async fn test_startup_maintenance_marks_completion_and_skips_on_reconnect() {
    let temp_dir = std::env::temp_dir().join(format!("roche-maint-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // 1. Initial connect creates maintenance_runs records for DB startup tasks
    let db1 = Db::connect(&db_path).await.unwrap();
    let recorded_count =
        sqlx::query_scalar!("SELECT COUNT(*) AS \"count!: i64\" FROM maintenance_runs")
            .fetch_one(db1.pool())
            .await
            .unwrap();
    assert_eq!(recorded_count, 5);

    // Simulate a legacy database needing one-shot task execution
    let url1 = Url::parse("https://example.com/legacy-post").unwrap();
    let item1 = db1
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Legacy Post",
            url: &url1,
            author: None,
            published_at: None,
            summary: Some(
                "<p>Legacy &amp; HTML summary <img src=\"https://example.com/hero.jpg\"/></p>",
            ),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    sqlx::query!("DELETE FROM maintenance_runs").execute(db1.pool()).await.unwrap();
    db1.pool().close().await;
    drop(db1);

    // 2. Reconnecting runs DB maintenance once and custom one-shot maintenance tasks record completion
    let db2 = Db::connect(&db_path).await.unwrap();
    db2.run_maintenance_task_once("normalize_legacy_html_summaries", async {
        db2.items()
            .normalize_legacy_html_summaries(|_, _| {
                (
                    "Legacy & HTML summary".to_owned(),
                    Some("https://example.com/hero.jpg".to_owned()),
                )
            })
            .await
            .map(|_| ())
    })
    .await;
    let normalized_item = db2.items().get(&item1.id).await.unwrap().unwrap();
    assert_eq!(normalized_item.summary.as_deref(), Some("Legacy & HTML summary"));
    assert_eq!(normalized_item.thumbnail_url.as_deref(), Some("https://example.com/hero.jpg"));

    let first_runs = list_maintenance_runs(&db2).await;
    assert_eq!(first_runs.len(), 6);

    // Inject raw unnormalized state while maintenance_runs already marks tasks completed
    let url2 = Url::parse("https://example.com/post-after-maint").unwrap();
    let item2 = db2
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Post After Maint",
            url: &url2,
            author: None,
            published_at: None,
            summary: Some("<p>Should NOT be rescanned on reconnect</p>"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db2.pool().close().await;
    drop(db2);

    // 3. Subsequent Db::connect + run_maintenance_task_once skips completed tasks and preserves completed_at
    let db3 = Db::connect(&db_path).await.unwrap();
    db3.run_maintenance_task_once("normalize_legacy_html_summaries", async {
        db3.items()
            .normalize_legacy_html_summaries(|_, _| ("OVERWRITTEN".to_owned(), None))
            .await
            .map(|_| ())
    })
    .await;
    let untouched = db3.items().get(&item2.id).await.unwrap().unwrap();
    assert_eq!(untouched.summary.as_deref(), Some("<p>Should NOT be rescanned on reconnect</p>"));
    assert!(untouched.thumbnail_url.is_none());
    assert_eq!(list_maintenance_runs(&db3).await, first_runs);

    db3.pool().close().await;
    drop(db3);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

async fn list_maintenance_runs(db: &Db) -> Vec<(String, String)> {
    sqlx::query!("SELECT task_name, completed_at FROM maintenance_runs ORDER BY task_name ASC")
        .fetch_all(db.pool())
        .await
        .unwrap()
        .into_iter()
        .map(|r| (r.task_name, r.completed_at))
        .collect()
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_verify_and_heal_fts_index_recovers_after_external_vacuum() {
    let temp_dir =
        std::env::temp_dir().join(format!("roche-fts-vacuum-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    let db = Db::connect(&db_path).await.unwrap();
    let items = db.items();

    let url1 = Url::parse("https://example.com/vacuum-1").unwrap();
    let item1 = items
        .create(&NewItem {
            feed_id: None,
            title: "Alpha Ephemeral First Entry",
            url: &url1,
            author: Some("Author One"),
            published_at: None,
            summary: Some("First item to be deleted before vacuum"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let url2 = Url::parse("https://example.com/vacuum-2").unwrap();
    let item2 = items
        .create(&NewItem {
            feed_id: None,
            title: "Bravo Distributed Consensus",
            url: &url2,
            author: Some("Author Two"),
            published_at: None,
            summary: Some("Second item surviving rowid compaction"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let url3 = Url::parse("https://example.com/vacuum-3").unwrap();
    let item3 = items
        .create(&NewItem {
            feed_id: None,
            title: "Charlie Quantum Cryptography",
            url: &url3,
            author: Some("Author Three"),
            published_at: None,
            summary: Some("Third item surviving rowid compaction"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    assert!(items.delete(&item1.id).await.unwrap());
    assert!(!verify_and_heal_fts_index(db.pool()).await.unwrap());

    // Legacy external SQLite (< 3.32) `VACUUM` or dump/restore compacts implicit `rowid`s on
    // `items` (`TEXT PRIMARY KEY`) from (2, 3) -> (1, 2) without firing `items_fts_au`
    // (`AFTER UPDATE OF title, author, summary, content_html ON items`). Bundled modern SQLite
    // preserves `rowid` during in-process `VACUUM`, so if `min(rowid)` is still > 1 after
    // `VACUUM`, compact `rowid` directly to reproduce the exact trigger-bypassing desync.
    sqlx::query("VACUUM").execute(db.pool()).await.unwrap();
    let fts_rowid_2 = sqlx::query_scalar!(
        "SELECT rowid AS \"rowid!: i64\" FROM entries_fts WHERE entry_id = ?",
        item2.id,
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    let entry_rowid_2 =
        sqlx::query_scalar!("SELECT rowid AS \"rowid!: i64\" FROM entries WHERE id = ?", item2.id,)
            .fetch_one(db.pool())
            .await
            .unwrap();
    if entry_rowid_2 == fts_rowid_2 {
        sqlx::query!(
            "UPDATE entries SET rowid = rowid - 1 WHERE id IN (?, ?)",
            item2.id,
            item3.id,
        )
        .execute(db.pool())
        .await
        .unwrap();
    }

    // Before self-healing, `items_fts` rowid=3 (`item3`) no longer matches any `items.rowid`.
    let broken_charlie = items
        .list_filtered_page(&ItemFilter {
            search: Some("charlie quantum".to_string()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert!(broken_charlie.items.is_empty());

    assert!(
        verify_and_heal_fts_index(db.pool()).await.unwrap(),
        "verify_and_heal_fts_index must detect rowid desync after VACUUM and rebuild items_fts"
    );
    assert!(
        !verify_and_heal_fts_index(db.pool()).await.unwrap(),
        "Rebuilt items_fts must pass integrity-check cleanly"
    );

    let bravo_page = items
        .list_filtered_page(&ItemFilter {
            search: Some("bravo consensus".to_string()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(bravo_page.items.len(), 1);
    assert_eq!(bravo_page.items[0].id, item2.id);

    let charlie_page = items
        .list_filtered_page(&ItemFilter {
            search: Some("charlie quantum".to_string()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(charlie_page.items.len(), 1);
    assert_eq!(charlie_page.items[0].id, item3.id);

    let deleted_page = items
        .list_filtered_page(&ItemFilter {
            search: Some("ephemeral".to_string()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert!(deleted_page.items.is_empty());

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_v009_to_v010_populated_schema_migration_is_lossless() {
    let temp_dir =
        std::env::temp_dir().join(format!("roche-v010-mig-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // Connect manually and apply SQLx migrations ONLY up to version 9
    let opts =
        SqliteConnectOptions::new().filename(&db_path).create_if_missing(true).foreign_keys(true);
    let pre_pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
    let mut migrator = sqlx::migrate!("./migrations");
    migrator.migrations.to_mut().retain(|m| m.version <= 9);
    migrator.run(&pre_pool).await.unwrap();

    let rss_feed_id = crate::db::sync::deterministic_feed_id("https://blog.example.com/rss");
    let pod_feed_id =
        crate::db::sync::deterministic_feed_id("https://pod.example.com/FeedCase.xml");
    let art_item_id = crate::db::sync::deterministic_item_id(
        Some("https://blog.example.com/rss"),
        "https://YouTube.com/watch?v=dQw4w9WgXcQ",
    );
    let pod_item_id = crate::db::sync::deterministic_item_id(
        Some("https://pod.example.com/FeedCase.xml"),
        "https://pod.example.com/ep-1",
    );
    let tag_id = crate::db::sync::deterministic_tag_id("systems");
    let dup_case_tag_id = "legacy-dup-tag-systems-upper";

    sqlx::query(
        "INSERT INTO feeds (id, url, title, feed_type, is_active)
             VALUES (?, 'https://blog.example.com/rss', 'Systems Blog', 'rss', 1),
                    (?, 'https://pod.example.com/FeedCase.xml', 'Systems Pod', 'rss', 1)",
    )
    .bind(&rss_feed_id)
    .bind(&pod_feed_id)
    .execute(&pre_pool)
    .await
    .unwrap();

    sqlx::query(
        "INSERT INTO items
                (id, feed_id, title, url, author, summary, content_html, content_type,
                 status, is_favorite, read_progress, audio_url, duration)
             VALUES
                (?, ?, 'Zero-Copy Parsing', 'https://YouTube.com/watch?v=dQw4w9WgXcQ', 'Alice',
                 'Fast parser design', '<p>Zero-copy body</p>', 'article',
                 'unread', 1, 0.75, NULL, NULL),
                (?, ?, 'Episode 1: Consensus', 'https://pod.example.com/ep-1', 'Bob',
                 'Raft vs Paxos', '<p>Show notes</p>', 'audio',
                 'archived', 0, 1.0, 'https://cdn.example.com/ep-1.mp3', 1845)",
    )
    .bind(&art_item_id)
    .bind(&rss_feed_id)
    .bind(&pod_item_id)
    .bind(&pod_feed_id)
    .execute(&pre_pool)
    .await
    .unwrap();

    sqlx::query(
        "INSERT INTO tags (id, name, color) VALUES
                (?, 'systems', '#336699'),
                (?, 'Systems', '#663399')",
    )
    .bind(&tag_id)
    .bind(dup_case_tag_id)
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO item_tags (item_id, tag_id) VALUES (?, ?), (?, ?)")
        .bind(&art_item_id)
        .bind(&tag_id)
        .bind(&pod_item_id)
        .bind(dup_case_tag_id)
        .execute(&pre_pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO media (id, item_id, media_type, path, file_size, duration)
             VALUES ('media-1', ?, 'audio', 'audio/ep-1.mp3', 123456, 1845)",
    )
    .bind(&pod_item_id)
    .execute(&pre_pool)
    .await
    .unwrap();

    // Mark legacy HTML/thumbnail maintenance done while allowing URL canonicalization to run
    sqlx::query!(
        "INSERT INTO maintenance_runs (task_name, completed_at) VALUES
                ('normalize_legacy_html_summaries', '2026-01-01T00:00:00Z'),
                ('backfill_missing_thumbnails', '2026-01-01T00:00:00Z')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    pre_pool.close().await;
    drop(pre_pool);

    // Now run full Db::connect which deduplicates case-variant tags, applies 010 + 011,
    // and canonicalizes entry_identifiers URLs without lowercasing case-sensitive paths/queries!
    let db = Db::connect(&db_path).await.unwrap();

    let feeds = db.feeds().list().await.unwrap();
    assert_eq!(feeds.len(), 2);

    // Verify podcast feed upgraded its entry kind to `podcast` and preserved feed_url case in identifiers
    let pod_entry = db.catalog().get_entry(&pod_feed_id).await.unwrap().unwrap();
    assert_eq!(pod_entry.kind, EntryKind::Podcast);
    assert!(pod_entry.identifiers.iter().any(|id| {
        id.scheme == "feed_url" && id.value == "https://pod.example.com/FeedCase.xml"
    }));

    // Verify article item preserved favorite (Starred collection), progress, tag, FTS, and case-sensitive URL identifier
    let art = db.items().get(&art_item_id).await.unwrap().unwrap();
    assert!(art.is_favorite);
    assert_eq!(art.status, ItemStatus::Unread);
    assert!((art.read_progress - 0.75).abs() < 1e-6);
    let art_entry = db.catalog().get_entry(&art_item_id).await.unwrap().unwrap();
    assert!(
        art_entry.identifiers.iter().any(|id| {
            id.scheme == "url" && id.value == "https://youtube.com/watch?v=dQw4w9WgXcQ"
        })
    );
    assert!(
        !art_entry.identifiers.iter().any(|id| {
            id.scheme == "url" && id.value == "https://youtube.com/watch?v=dqw4w9wgxcq"
        })
    );

    let item_tags = db.tags().list_for_item(&art_item_id).await.unwrap();
    assert_eq!(item_tags.len(), 1);
    assert_eq!(item_tags[0].name, "systems");

    // Verify the item tagged with case-variant "Systems" was remapped to surviving "systems" tag
    let pod_tags = db.tags().list_for_item(&pod_item_id).await.unwrap();
    assert_eq!(pod_tags.len(), 1);
    assert_eq!(pod_tags[0].id, tag_id);

    // Verify podcast episode preserved enclosure audio_url + duration + local cached media
    let ep = db.items().get(&pod_item_id).await.unwrap().unwrap();
    assert_eq!(ep.status, ItemStatus::Archived);
    assert_eq!(ep.audio_url.as_deref(), Some("https://cdn.example.com/ep-1.mp3"));
    assert_eq!(ep.duration, Some(1845));
    let media_rows = db.media().list_for_item(&pod_item_id).await.unwrap();
    assert_eq!(media_rows.len(), 1);
    assert_eq!(media_rows[0].path, "audio/ep-1.mp3");

    // Verify FTS search works on migrated content
    let search_res = db
        .items()
        .list_filtered_page(&ItemFilter {
            search: Some("zero-copy".to_owned()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(search_res.items.len(), 1);
    assert_eq!(search_res.items[0].id, art_item_id);

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[cfg(unix)]
#[tokio::test]
async fn test_db_connect_enforces_private_unix_permissions() {
    use std::os::unix::fs::PermissionsExt;

    let temp_dir =
        std::env::temp_dir().join(format!("roche-db-perms-test-{}", uuid::Uuid::new_v4()));
    let data_dir = temp_dir.join("data");
    tokio::fs::create_dir_all(&data_dir).await.unwrap();
    tokio::fs::set_permissions(&data_dir, std::fs::Permissions::from_mode(0o755)).await.unwrap();
    let db_path = data_dir.join("roche.db");
    tokio::fs::write(&db_path, b"").await.unwrap();
    tokio::fs::set_permissions(&db_path, std::fs::Permissions::from_mode(0o644)).await.unwrap();

    let db = Db::connect(&db_path).await.unwrap();
    let dir_mode = tokio::fs::metadata(&data_dir).await.unwrap().permissions().mode() & 0o777;
    let db_mode = tokio::fs::metadata(&db_path).await.unwrap().permissions().mode() & 0o777;
    assert_eq!(dir_mode, 0o700);
    assert_eq!(db_mode, 0o600);
    let wal_path = data_dir.join("roche.db-wal");
    if tokio::fs::try_exists(&wal_path).await.unwrap_or(false) {
        let wal_mode = tokio::fs::metadata(&wal_path).await.unwrap().permissions().mode() & 0o777;
        assert_eq!(wal_mode, 0o600);
    }

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[cfg(unix)]
#[tokio::test]
async fn test_db_connect_preserves_wal_shm_posix_locks_across_processes() {
    use std::os::unix::fs::MetadataExt;

    let temp_dir =
        std::env::temp_dir().join(format!("roche-wal-lock-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // Process 1 opens `Db::connect` (which must NOT drop SQLite's POSIX fcntl WAL-index DMS lock
    // via a temporary open()+close() on `roche.db` or `roche.db-shm`).
    let db = Db::connect(&db_path).await.unwrap();
    let shm_path = temp_dir.join("roche.db-shm");
    assert!(shm_path.exists(), "expected live -shm file after WAL connect");
    let shm_ino_before = std::fs::metadata(&shm_path).unwrap().ino();

    // Process 2 opens the same SQLite DB, executes a read, and closes cleanly.
    // If Process 1 lost its POSIX DMS lock on `roche.db-shm`, Process 2 acquires the EXCLUSIVE
    // lock on close and UNLINKS `roche.db-shm` right out from under Process 1 (causing SIGBUS).
    let status = std::process::Command::new("python3")
        .arg("-c")
        .arg("import sqlite3, sys; c = sqlite3.connect(sys.argv[1]); c.execute('SELECT count(*) FROM entries').fetchall(); c.close()")
        .arg(&db_path)
        .status();
    if let Ok(exit) = status {
        assert!(exit.success(), "child sqlite3 reader failed: {exit}");
        assert!(
            shm_path.exists(),
            "roche.db-shm was unlinked by another process — Db::connect dropped POSIX WAL locks!"
        );
        let shm_ino_after = std::fs::metadata(&shm_path).unwrap().ino();
        assert_eq!(
            shm_ino_after, shm_ino_before,
            "roche.db-shm inode changed while Db remained open — POSIX WAL lock was lost!"
        );
    }

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
async fn test_scrub_board_submitter_creators_on_promote_and_startup_maintenance() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(
        roche_core::boards::HackerNewsSection::Top,
    );
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    let url = "https://www.anthropic.com/news/joint-statement-cryptography";
    let item = crate::db::BoardPollCandidate {
        external_id: "50775641".to_owned(),
        rank: 1,
        title: "Joint statement from Anthropic and OpenAI".to_owned(),
        url: url.to_owned(),
        discussion_url: Some("https://news.ycombinator.com/item?id=50775641".to_owned()),
        author: Some("aghuang".to_owned()),
        domain: Some("anthropic.com".to_owned()),
        published_at: Some(chrono::Utc::now()),
        score: Some(100),
        comment_count: Some(50),
        summary: None,
        self_text_html: None,
        metadata_json: "{}".to_owned(),
    };
    db.boards()
        .record_poll_batch(&board.id, &crate::db::BoardPollBatch { items: vec![item] })
        .await
        .unwrap();
    let stored_item = db.boards().get_item(&board.id, "50775641").await.unwrap().unwrap();

    let promoted = db
        .boards()
        .promote_item_to_entry(
            &board,
            &stored_item,
            &crate::db::BoardPromoteContent::default(),
            &crate::db::BoardPromoteAction::Queue,
        )
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET creators_json = '[\"aghuang\"]' WHERE id = ?")
        .bind(&promoted.entry_id)
        .execute(db.pool())
        .await
        .unwrap();

    // 1. Finishing/re-promoting scrubs legacy submitter username cleanly.
    db.boards()
        .promote_item_to_entry(
            &board,
            &stored_item,
            &crate::db::BoardPromoteContent::default(),
            &crate::db::BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    let after_finish = db.catalog().get_entry(&promoted.entry_id).await.unwrap().unwrap();
    assert!(after_finish.creators.is_empty(), "finish must scrub legacy submitter username");

    // 2. Startup maintenance scrubs legacy polluted entries automatically (and skips user-edited).
    sqlx::query("UPDATE entries SET creators_json = '[\"aghuang\"]' WHERE id = ?")
        .bind(&promoted.entry_id)
        .execute(db.pool())
        .await
        .unwrap();
    db.scrub_board_submitter_creators().await.unwrap();
    let after_maint = db.catalog().get_entry(&promoted.entry_id).await.unwrap().unwrap();
    assert!(after_maint.creators.is_empty(), "maintenance must scrub legacy submitter username");

    // User-edited entry with matching creator name must NOT be overwritten.
    sqlx::query(
        "UPDATE entries SET creators_json = '[\"aghuang\"]', metadata_json = '{\"edited_hlc\":\"2026-12-05T00:00:00Z-0001-srv\"}' WHERE id = ?",
    )
    .bind(&promoted.entry_id)
    .execute(db.pool())
    .await
    .unwrap();
    db.scrub_board_submitter_creators().await.unwrap();
    let after_user_edit = db.catalog().get_entry(&promoted.entry_id).await.unwrap().unwrap();
    assert_eq!(after_user_edit.creators, vec!["aghuang".to_owned()]);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_v012_strict_tables_enforced_and_migration_preserves_fks_and_fts() {
    let temp_dir =
        std::env::temp_dir().join(format!("roche-v012-strict-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // 1. Connect manually and apply migrations up to 011, then populate rows with rowid gaps,
    //    foreign keys, FTS content, and pruned high-watermark activity_log sqlite_sequence.
    let pre_opts =
        SqliteConnectOptions::new().filename(&db_path).create_if_missing(true).foreign_keys(true);
    let pre_pool =
        SqlitePoolOptions::new().max_connections(1).connect_with(pre_opts).await.unwrap();
    let mut migrator_v11 = sqlx::migrate!("./migrations");
    migrator_v11.migrations.to_mut().retain(|m| m.version <= 11);
    migrator_v11.run(&pre_pool).await.unwrap();

    sqlx::query!(
        "INSERT INTO entries (id, kind, title, summary)
             VALUES ('ephemeral-gap-row', 'article', 'Gap Row', 'Deleted before 012')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!(
        "INSERT INTO entries (id, kind, title, url, release_year, summary)
             VALUES ('strict-entry-1', 'article', 'Strict Migration Essay',
                     'https://example.com/strict-1', 2026, 'Verifying rowid FTS alignment')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!("DELETE FROM entries WHERE id = 'ephemeral-gap-row'")
        .execute(&pre_pool)
        .await
        .unwrap();

    sqlx::query!(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES ('strict-entry-1', '<p>Uniquestrictftstoken body paragraph</p>', 'article')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!(
        "INSERT INTO entry_state (entry_id, inbox_state, progress)
             VALUES ('strict-entry-1', 'unread', 0.4)",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('url', 'https://example.com/strict-1', 'strict-entry-1')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!(
        "INSERT INTO consumption_log (id, entry_id, ts, status)
             VALUES ('log-strict-1', 'strict-entry-1', '2026-06-01T12:00:00+00:00', 'started')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();

    // Advance activity_log sqlite_sequence to 77 and delete the high row so MAX(id) < seq.
    sqlx::query!(
        "INSERT INTO activity_log (id, entity_type, entity_id, action)
             VALUES (1, 'item', 'strict-entry-1', 'create'),
                    (77, 'item', 'ephemeral-gap-row', 'delete')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query!("DELETE FROM activity_log WHERE id = 77").execute(&pre_pool).await.unwrap();

    // Apply 012_strict_tables.sql directly before Db::connect so we verify 012 itself
    // preserved FTS rowid alignment without needing verify_and_heal_fts_index to rebuild.
    sqlx::migrate!("./migrations").run(&pre_pool).await.unwrap();

    assert!(
        !verify_and_heal_fts_index(&pre_pool).await.unwrap(),
        "012_strict_tables.sql must preserve entries.rowid <-> entries_fts alignment without rebuild"
    );

    let seq_after_v12 = sqlx::query_scalar!(
        "SELECT CAST(seq AS INTEGER) AS \"seq!: i64\"
             FROM sqlite_sequence
             WHERE name = 'activity_log'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(
        seq_after_v12, 77,
        "012_strict_tables.sql must preserve sqlite_sequence high-water mark for activity_log"
    );

    pre_pool.close().await;
    drop(pre_pool);

    // 2. Connect via Db::connect and verify (a) all 24 regular tables end with STRICT,
    //    (b) wrong storage class is rejected, and (c) FK check + FTS + sequence work end-to-end.
    let db = Db::connect(&db_path).await.unwrap();

    let regular_tables = sqlx::query!(
        "SELECT name AS \"name!: String\", sql AS \"sql!: String\"
             FROM sqlite_master
             WHERE type = 'table'
               AND name NOT IN ('sqlite_sequence', '_sqlx_migrations')
               AND name NOT LIKE 'entries_fts%'
             ORDER BY name ASC",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(regular_tables.len(), 24, "Expected all 24 regular tables in schema");
    for tbl in &regular_tables {
        let trimmed_ddl = tbl.sql.trim().trim_end_matches(';').trim_end();
        assert!(
            trimmed_ddl.ends_with("STRICT"),
            "Table '{}' DDL must end with STRICT, got: {}",
            tbl.name,
            tbl.sql
        );
    }

    let bad_storage_class = sqlx::query(
        "INSERT INTO entries (id, kind, title, release_year)
             VALUES ('invalid-strict-entry', 'movie', 'Wrong Storage Class', 'not-an-int')",
    )
    .execute(db.pool())
    .await;
    assert!(
        bad_storage_class.is_err(),
        "SQLite STRICT must reject inserting TEXT 'not-an-int' into INTEGER column entries.release_year"
    );

    let fk_violations = sqlx::query("PRAGMA foreign_key_check").fetch_all(db.pool()).await.unwrap();
    assert!(
        fk_violations.is_empty(),
        "PRAGMA foreign_key_check must return 0 rows after 012 migration"
    );

    let fts_hits = db
        .items()
        .list_filtered_page(&ItemFilter {
            search: Some("uniquestrictftstoken".to_owned()),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(fts_hits.items.len(), 1);
    assert_eq!(fts_hits.items[0].id, "strict-entry-1");

    sqlx::query!(
        "INSERT INTO activity_log (entity_type, entity_id, action)
             VALUES ('item', 'strict-entry-1', 'update')",
    )
    .execute(db.pool())
    .await
    .unwrap();
    let next_activity_id = db.sync().latest_activity_id().await.unwrap();
    assert_eq!(next_activity_id, 78);

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_repair_implicit_podcast_misclassifications_cleans_bogus_audio_and_majority_non_audio_feeds()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Substack-style blog accidentally marked podcast: 1 real .mp3, 1 bogus webpage audio URL, 1 orphan audio item
    let blog_url = Url::parse("https://blog.example.com/feed").unwrap();
    let blog =
        db.feeds().create(FeedType::Podcast, &blog_url, Some("Substack Blog"), None).await.unwrap();

    let real_ep_url = Url::parse("https://blog.example.com/p/interview").unwrap();
    let bogus_post_url = Url::parse("https://blog.example.com/p/text-post-1").unwrap();
    let orphan_post_url = Url::parse("https://blog.example.com/p/text-post-2").unwrap();
    let batch = PollBatch {
        title: Some("Substack Blog".to_owned()),
        description: None,
        language: None,
        items: vec![
            PollItemCandidate {
                title: "Real Audio Interview".to_owned(),
                url: real_ep_url.clone(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: String::new(),
                content_html: Some("<p>Interview</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some("https://api.substack.com/feed/podcast/1/ep.mp3".to_owned()),
                video_url: None,
                duration: Some(1200),
                podcast_meta: None,
                content_type: ContentType::Audio,
            },
            PollItemCandidate {
                title: "Bogus Webpage Audio".to_owned(),
                url: bogus_post_url.clone(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: String::new(),
                content_html: Some("<p>Essay 1</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some(bogus_post_url.to_string()),
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Audio,
            },
            PollItemCandidate {
                title: "Orphan Audio Without Media".to_owned(),
                url: orphan_post_url.clone(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: String::new(),
                content_html: Some("<p>Essay 2</p>".to_owned()),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Audio,
            },
        ],
    };
    let inserted = db.feeds().record_poll_batch(&blog.id, &batch).await.unwrap();
    let id_by_title: std::collections::HashMap<_, _> =
        inserted.iter().map(|(id, cand)| (cand.title.as_str(), id.clone())).collect();

    // 2. Genuine majority-audio podcast feed + empty explicit podcast feed must remain untouched
    let real_pod_url = Url::parse("https://shows.example.com/rss.xml").unwrap();
    let real_pod = db
        .feeds()
        .create(FeedType::Podcast, &real_pod_url, Some("True Podcast"), None)
        .await
        .unwrap();
    db.feeds()
        .record_poll_batch(
            &real_pod.id,
            &PollBatch {
                title: Some("True Podcast".to_owned()),
                description: None,
                language: None,
                items: vec![PollItemCandidate {
                    title: "Ep 1".to_owned(),
                    url: Url::parse("https://shows.example.com/ep-1").unwrap(),
                    guid: None,
                    creators: Vec::new(),
                    published_at: None,
                    summary: String::new(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: Some("https://cdn.example.com/ep-1.mp3".to_owned()),
                    video_url: None,
                    duration: Some(900),
                    podcast_meta: None,
                    content_type: ContentType::Audio,
                }],
            },
        )
        .await
        .unwrap();

    let empty_pod_url = Url::parse("https://empty.example.com/podcast.xml").unwrap();
    let empty_pod = db
        .feeds()
        .create(FeedType::Podcast, &empty_pod_url, Some("Empty Podcast"), None)
        .await
        .unwrap();

    // 3. Manually logged catalog podcast_episode (no entry_content) must stay podcast_episode
    let manual_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Logged Episode".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    db.repair_implicit_podcast_misclassifications().await.unwrap();

    // Substack blog reverted to RSS / publication
    let repaired_blog = db.feeds().get(&blog.id).await.unwrap().unwrap();
    assert_eq!(repaired_blog.feed_type, FeedType::Rss);
    let repaired_blog_entry = db.catalog().get_entry(&blog.id).await.unwrap().unwrap();
    assert_eq!(repaired_blog_entry.kind, EntryKind::Publication);

    // Real .mp3 post stayed playable audio
    let real_ep = db.items().get(&id_by_title["Real Audio Interview"]).await.unwrap().unwrap();
    assert_eq!(real_ep.content_type, ContentType::Audio);
    assert_eq!(
        real_ep.audio_url.as_deref(),
        Some("https://api.substack.com/feed/podcast/1/ep.mp3")
    );

    // Both text-only posts reverted to article and bogus audio_url cleared
    for title in ["Bogus Webpage Audio", "Orphan Audio Without Media"] {
        let item = db.items().get(&id_by_title[title]).await.unwrap().unwrap();
        assert_eq!(item.content_type, ContentType::Article, "{title}");
        assert!(item.audio_url.is_none(), "{title}");
        let entry = db.catalog().get_entry(&item.id).await.unwrap().unwrap();
        assert_eq!(entry.kind, EntryKind::Article, "{title}");
    }

    // Genuine podcast, empty podcast, and manual catalog episode stayed intact
    assert_eq!(db.feeds().get(&real_pod.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);
    assert_eq!(db.feeds().get(&empty_pod.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);
    assert_eq!(
        db.catalog().get_entry(&manual_ep.id).await.unwrap().unwrap().kind,
        EntryKind::PodcastEpisode
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_repair_implicit_podcast_edge_cases_and_sync_propagation() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Genuine podcast with 1 linkless extensionless episode (duration > 0)
    //    + 3 deleted-with-history episodes (entry_content deleted) must stay Podcast.
    let pod_url = Url::parse("https://pod-hist.example.com/rss").unwrap();
    let pod =
        db.feeds().create(FeedType::Podcast, &pod_url, Some("History Pod"), None).await.unwrap();
    let linkless_url = Url::parse("https://stream.example.com/episodes/42").unwrap();
    let inserted_pod = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Pod".to_owned()),
                description: None,
                language: None,
                items: vec![
                    PollItemCandidate {
                        title: "Linkless Episode".to_owned(),
                        url: linkless_url.clone(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: String::new(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: Some(linkless_url.to_string()),
                        video_url: None,
                        duration: Some(1110),
                        podcast_meta: None,
                        content_type: ContentType::Audio,
                    },
                    PollItemCandidate {
                        title: "Deleted Ep 1".to_owned(),
                        url: Url::parse("https://pod-hist.example.com/ep-1").unwrap(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: String::new(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: Some("https://cdn.example.com/ep-1.mp3".to_owned()),
                        video_url: None,
                        duration: Some(600),
                        podcast_meta: None,
                        content_type: ContentType::Audio,
                    },
                    PollItemCandidate {
                        title: "Deleted Ep 2".to_owned(),
                        url: Url::parse("https://pod-hist.example.com/ep-2").unwrap(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: String::new(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: Some("https://cdn.example.com/ep-2.mp3".to_owned()),
                        video_url: None,
                        duration: Some(600),
                        podcast_meta: None,
                        content_type: ContentType::Audio,
                    },
                    PollItemCandidate {
                        title: "Deleted Ep 3".to_owned(),
                        url: Url::parse("https://pod-hist.example.com/ep-3").unwrap(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: String::new(),
                        content_html: None,
                        thumbnail_url: None,
                        audio_url: Some("https://cdn.example.com/ep-3.mp3".to_owned()),
                        video_url: None,
                        duration: Some(600),
                        podcast_meta: None,
                        content_type: ContentType::Audio,
                    },
                ],
            },
        )
        .await
        .unwrap();
    let pod_ids: std::collections::HashMap<_, _> =
        inserted_pod.iter().map(|(id, c)| (c.title.as_str(), id.clone())).collect();
    for title in ["Deleted Ep 1", "Deleted Ep 2", "Deleted Ep 3"] {
        sqlx::query("DELETE FROM entry_content WHERE entry_id = ?")
            .bind(&pod_ids[title])
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query("DELETE FROM entry_media WHERE entry_id = ?")
            .bind(&pod_ids[title])
            .execute(db.pool())
            .await
            .unwrap();
    }

    // 2. Split-brain RSS feed (source_type='rss', entries.kind='podcast') must heal to Publication.
    let split_url = Url::parse("https://split.example.com/rss").unwrap();
    let split_feed =
        db.feeds().create(FeedType::Rss, &split_url, Some("Split RSS"), None).await.unwrap();
    sqlx::query("UPDATE entries SET kind = 'podcast' WHERE id = ?")
        .bind(&split_feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // 3. Already-article item with a stray bogus webpage audio entry_media row:
    //    repair must delete the bogus media row AND bump entries.sync_seq so peers receive it!
    let art_url = Url::parse("https://split.example.com/p/bogus-media-only").unwrap();
    let art_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&split_feed.id),
            title: "Article With Bogus Audio Media",
            url: &art_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('bogus-media-row', ?, 'audio', ?, NULL)",
    )
    .bind(&art_item.id)
    .bind(art_url.as_str())
    .execute(db.pool())
    .await
    .unwrap();

    // 4. Orphan audio item with a duration-only entry_media row (no remote_url, no local_path):
    //    repair must revert it to Article AND delete the duration-only entry_media row.
    let orphan_url = Url::parse("https://split.example.com/p/orphan-dur").unwrap();
    let orphan_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&split_feed.id),
            title: "Orphan With Duration Only",
            url: &orphan_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, local_path, duration)
             VALUES ('dur-only-media-row', ?, 'audio', NULL, NULL, 720)",
    )
    .bind(&orphan_item.id)
    .execute(db.pool())
    .await
    .unwrap();

    let seq_before: i64 = sqlx::query_scalar("SELECT COALESCE(MAX(sync_seq), 0) FROM entries")
        .fetch_one(db.pool())
        .await
        .unwrap();

    db.repair_implicit_podcast_misclassifications().await.unwrap();

    // Linkless extensionless episode & deleted-history podcast preserved
    let linkless = db.items().get(&pod_ids["Linkless Episode"]).await.unwrap().unwrap();
    assert_eq!(linkless.content_type, ContentType::Audio);
    assert_eq!(linkless.audio_url.as_deref(), Some(linkless_url.as_str()));
    assert_eq!(linkless.duration, Some(1110));
    assert_eq!(db.feeds().get(&pod.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);
    assert_eq!(db.catalog().get_entry(&pod.id).await.unwrap().unwrap().kind, EntryKind::Podcast);

    // Split-brain RSS feed healed
    assert_eq!(
        db.catalog().get_entry(&split_feed.id).await.unwrap().unwrap().kind,
        EntryKind::Publication
    );

    // Bogus media deleted on already-article item, and duration-only media deleted on orphan audio
    let art_after = db.items().get(&art_item.id).await.unwrap().unwrap();
    assert_eq!(art_after.content_type, ContentType::Article);
    assert!(art_after.audio_url.is_none());
    let orphan_after = db.items().get(&orphan_item.id).await.unwrap().unwrap();
    assert_eq!(orphan_after.content_type, ContentType::Article);
    assert!(orphan_after.audio_url.is_none());
    assert!(orphan_after.duration.is_none());
    assert_eq!(
        db.catalog().get_entry(&orphan_item.id).await.unwrap().unwrap().kind,
        EntryKind::Article
    );

    // Incremental peer sync since seq_before MUST emit split_feed, art_item, AND orphan_item!
    let sync_resp = db
        .sync()
        .collect_peer_sync_response_with_budget(
            seq_before,
            100,
            usize::MAX,
            String::new(),
            crate::util::clock::now_utc(),
        )
        .await
        .unwrap();
    let emitted_ids: std::collections::HashSet<&str> =
        sync_resp.entries.iter().map(|e| e.id.as_str()).collect();
    assert!(emitted_ids.contains(split_feed.id.as_str()), "split_feed must propagate via sync");
    assert!(
        emitted_ids.contains(art_item.id.as_str()),
        "article with deleted bogus entry_media must propagate via sync"
    );
    assert!(
        emitted_ids.contains(orphan_item.id.as_str()),
        "reverted orphan audio item must propagate via sync"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_decouple_rss_audio_entries_reclassifies_rss_narrated_posts_only() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let rss_url = Url::parse("https://substack.example.com/feed").unwrap();
    let rss_feed =
        db.feeds().create(FeedType::Rss, &rss_url, Some("Substack"), None).await.unwrap();
    let pod_url = Url::parse("https://realpod.example.com/rss").unwrap();
    let pod_feed =
        db.feeds().create(FeedType::Podcast, &pod_url, Some("Real Pod"), None).await.unwrap();

    let rss_post_url = Url::parse("https://substack.example.com/p/narrated").unwrap();
    let rss_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&rss_feed.id),
            title: "Narrated Substack Post",
            url: &rss_post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    // Simulate pre-decoupling state: RSS narrated post stored as podcast_episode + audio
    sqlx::query("UPDATE entries SET kind = 'podcast_episode' WHERE id = ?")
        .bind(&rss_item.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('rss-mp3', ?, 'audio', 'https://cdn.substack.example.com/p.mp3', 1800)",
    )
    .bind(&rss_item.id)
    .execute(db.pool())
    .await
    .unwrap();

    let pod_ep_url = Url::parse("https://realpod.example.com/ep1").unwrap();
    let pod_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Real Podcast Episode",
            url: &pod_ep_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('pod-mp3', ?, 'audio', 'https://cdn.realpod.example.com/ep1.mp3', 2400)",
    )
    .bind(&pod_item.id)
    .execute(db.pool())
    .await
    .unwrap();

    let manual_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Manual Logged Episode".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let seq_before: i64 = sqlx::query_scalar("SELECT COALESCE(MAX(sync_seq), 0) FROM entries")
        .fetch_one(db.pool())
        .await
        .unwrap();

    db.decouple_rss_audio_entries().await.unwrap();

    // RSS narrated post becomes Article/Article while preserving audio_url + duration
    let rss_after = db.items().get(&rss_item.id).await.unwrap().unwrap();
    assert_eq!(rss_after.entry_kind, EntryKind::Article);
    assert_eq!(rss_after.content_type, ContentType::Article);
    assert_eq!(rss_after.audio_url.as_deref(), Some("https://cdn.substack.example.com/p.mp3"));
    assert_eq!(rss_after.duration, Some(1800));

    // Real podcast episode & manual logged episode untouched
    let pod_after = db.items().get(&pod_item.id).await.unwrap().unwrap();
    assert_eq!(pod_after.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(pod_after.content_type, ContentType::Audio);
    assert_eq!(
        db.catalog().get_entry(&manual_ep.id).await.unwrap().unwrap().kind,
        EntryKind::PodcastEpisode
    );

    // Reclassified RSS narrated post propagates via incremental sync
    let sync_resp = db
        .sync()
        .collect_peer_sync_response_with_budget(
            seq_before,
            100,
            usize::MAX,
            String::new(),
            crate::util::clock::now_utc(),
        )
        .await
        .unwrap();
    let emitted = sync_resp.entries.iter().find(|e| e.id == rss_item.id).unwrap();
    assert_eq!(emitted.kind, EntryKind::Article);
    assert_eq!(emitted.content.as_ref().unwrap().content_type, ContentType::Article);
    assert_eq!(
        emitted.content.as_ref().unwrap().audio_url.as_deref(),
        Some("https://cdn.substack.example.com/p.mp3")
    );
    assert_eq!(emitted.content.as_ref().unwrap().duration, Some(1800));
}

#[tokio::test]
async fn test_write_lock_prevents_concurrent_writers_from_starving_readers() {
    let temp_dir =
        std::env::temp_dir().join(format!("roche-write-gate-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    let db = Db::connect(&db_path).await.unwrap();
    let feed_url = Url::parse("https://gate.example.com/rss.xml").unwrap();
    let _feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Gate"), None).await.unwrap();

    // Hold an active write transaction and queue 8 more concurrent writers behind it
    // (more than the old 5-connection pool). Because `WriteTx::begin` serializes on
    // `write_lock` before checking out a pool connection, concurrent readers still succeed
    // immediately without blocking behind the writer queue.
    let active_tx = db.begin_write().await.unwrap();
    let mut writer_tasks = Vec::new();
    for _ in 0..8 {
        let db_clone = db.clone();
        writer_tasks.push(tokio::spawn(async move {
            let tx = db_clone.begin_write().await.unwrap();
            tx.commit().await.unwrap();
        }));
    }
    tokio::task::yield_now().await;

    let read_res = tokio::time::timeout(Duration::from_secs(2), db.feeds().list())
        .await
        .expect("concurrent read must not starve while writers are queued")
        .unwrap();
    assert_eq!(read_res.len(), 1);

    active_tx.commit().await.unwrap();
    for task in writer_tasks {
        task.await.unwrap();
    }

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}
