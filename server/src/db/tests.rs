#![allow(clippy::unwrap_used)]

use url::Url;

use super::*;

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

    let rss_feed_id = roche_core::identity::deterministic_feed_id("https://blog.example.com/rss");
    let pod_feed_id =
        roche_core::identity::deterministic_feed_id("https://pod.example.com/FeedCase.xml");
    let art_item_id = roche_core::identity::deterministic_item_id(
        Some("https://blog.example.com/rss"),
        "https://YouTube.com/watch?v=dQw4w9WgXcQ",
    );
    let pod_item_id = roche_core::identity::deterministic_item_id(
        Some("https://pod.example.com/FeedCase.xml"),
        "https://pod.example.com/ep-1",
    );
    let tag_id = roche_core::identity::deterministic_tag_id("systems");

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

    sqlx::query("INSERT INTO tags (id, name, color) VALUES (?, 'systems', '#336699')")
        .bind(&tag_id)
        .execute(&pre_pool)
        .await
        .unwrap();
    sqlx::query("INSERT INTO item_tags (item_id, tag_id) VALUES (?, ?), (?, ?)")
        .bind(&art_item_id)
        .bind(&tag_id)
        .bind(&pod_item_id)
        .bind(&tag_id)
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

    pre_pool.close().await;
    drop(pre_pool);

    let db = Db::connect(&db_path).await.unwrap();

    let feeds = db.feeds().list().await.unwrap();
    assert_eq!(feeds.len(), 2);

    // Verify podcast feed upgraded its entry kind to `podcast`
    let pod_entry = db.catalog().get_entry(&pod_feed_id).await.unwrap().unwrap();
    assert_eq!(pod_entry.kind, EntryKind::Podcast);

    // Verify article item preserved favorite (Starred collection), progress, tag, and FTS
    let art = db.items().get(&art_item_id).await.unwrap().unwrap();
    assert!(art.is_favorite);
    assert_eq!(art.status, ItemStatus::Unread);
    assert!((art.read_progress - 0.75).abs() < 1e-6);

    let item_tags = db.tags().list_for_item(&art_item_id).await.unwrap();
    assert_eq!(item_tags.len(), 1);
    assert_eq!(item_tags[0].name, "systems");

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
async fn test_scrub_board_submitter_creators_on_promote() {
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
        published_at: Some(roche_core::UtcDateTime::now()),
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

    // Finishing/re-promoting scrubs legacy submitter username cleanly.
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
    sqlx::query(
        "INSERT INTO activity_log (id, entity_type, entity_id, action)
             VALUES (1, 'item', 'strict-entry-1', 'create'),
                    (77, 'item', 'ephemeral-gap-row', 'delete')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query("DELETE FROM activity_log WHERE id = 77").execute(&pre_pool).await.unwrap();
    sqlx::query(
        "INSERT INTO maintenance_runs (task_name, completed_at)
             VALUES ('legacy-task', '2026-06-01T12:00:00+00:00')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();

    // Apply 012_strict_tables.sql before later migrations (including 033, which drops
    // activity_log and maintenance_runs) so we verify 012 itself preserved FTS rowid alignment
    // and activity_log's sqlite_sequence high-water mark.
    let mut migrator_v12 = sqlx::migrate!("./migrations");
    migrator_v12.migrations.to_mut().retain(|m| m.version <= 12);
    migrator_v12.run(&pre_pool).await.unwrap();

    assert!(
        !verify_and_heal_fts_index(&pre_pool).await.unwrap(),
        "012_strict_tables.sql must preserve entries.rowid <-> entries_fts alignment without rebuild"
    );

    let seq_after_v12: i64 = sqlx::query_scalar(
        "SELECT CAST(seq AS INTEGER)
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

    sqlx::query(
        "INSERT INTO activity_log (entity_type, entity_id, action)
             VALUES ('item', 'strict-entry-1', 'update')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    let next_activity_id: i64 =
        sqlx::query_scalar("SELECT MAX(id) FROM activity_log").fetch_one(&pre_pool).await.unwrap();
    assert_eq!(next_activity_id, 78);

    // Apply all remaining migrations (including 033 dropping activity_log & maintenance_runs)
    // and verify FTS rowid alignment remains intact without needing a rebuild.
    sqlx::migrate!("./migrations").run(&pre_pool).await.unwrap();
    assert!(
        !verify_and_heal_fts_index(&pre_pool).await.unwrap(),
        "migrations through latest must preserve entries.rowid <-> entries_fts alignment without rebuild"
    );

    pre_pool.close().await;
    drop(pre_pool);

    // 2. Connect via Db::connect and verify (a) all 23 remaining regular tables end with STRICT
    //    and activity_log / maintenance_runs were dropped by 033, (b) wrong storage class is
    //    rejected, and (c) FK check + FTS work end-to-end.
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
    assert_eq!(regular_tables.len(), 23, "Expected all 23 regular tables in schema");
    assert!(
        !regular_tables
            .iter()
            .any(|tbl| matches!(tbl.name.as_str(), "activity_log" | "maintenance_runs")),
        "033 migration must drop activity_log and maintenance_runs"
    );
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

    let integrity: String =
        sqlx::query_scalar("PRAGMA integrity_check").fetch_one(db.pool()).await.unwrap();
    assert_eq!(integrity, "ok", "PRAGMA integrity_check must report ok after migrations");

    let leftover_objects: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master
         WHERE tbl_name IN ('activity_log', 'maintenance_runs')
            OR (sql IS NOT NULL AND (sql LIKE '%activity_log%' OR sql LIKE '%maintenance_runs%'))",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(
        leftover_objects, 0,
        "no indexes, triggers, or views should reference dropped activity_log or maintenance_runs"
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

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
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

#[tokio::test]
async fn test_utc_datetime_sqlite_encode_decode_legacy_formats_and_ordering() {
    use roche_core::UtcDateTime;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let whole = UtcDateTime::from_ymd_hms(2026, 1, 1, 0, 0, 0).unwrap();
    let half = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.500Z").unwrap();
    let later = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.501Z").unwrap();

    // 1. Encoded wire format preserves `+00:00` AutoSi and monotonic SQLite TEXT ordering.
    let encoded_whole: String =
        sqlx::query_scalar("SELECT ?").bind(whole).fetch_one(pool).await.unwrap();
    let encoded_half: String =
        sqlx::query_scalar("SELECT ?").bind(half).fetch_one(pool).await.unwrap();
    assert_eq!(encoded_whole, "2026-01-01T00:00:00+00:00");
    assert_eq!(encoded_half, "2026-01-01T00:00:00.500+00:00");

    let ordered: Vec<UtcDateTime> = sqlx::query_scalar(
        "SELECT ts FROM (SELECT ? AS ts UNION ALL SELECT ? UNION ALL SELECT ?) ORDER BY ts ASC",
    )
    .bind(later)
    .bind(whole)
    .bind(half)
    .fetch_all(pool)
    .await
    .unwrap();
    assert_eq!(ordered, vec![whole, half, later]);

    // 2. Decodes all legacy SQLite text formats (Z, +00:00, space-separated with/without TZ).
    for raw in [
        "2026-01-01T00:00:00Z",
        "2026-01-01T00:00:00+00:00",
        "2026-01-01 00:00:00",
        "2026-01-01 00:00:00+00:00",
        "2026-01-01 00:00:00Z",
    ] {
        let decoded: UtcDateTime =
            sqlx::query_scalar("SELECT ?").bind(raw).fetch_one(pool).await.unwrap();
        assert_eq!(decoded, whole, "failed decoding SQLite text '{raw}'");
    }

    let decoded_space_ms: UtcDateTime =
        sqlx::query_scalar("SELECT '2026-01-01 00:00:00.500'").fetch_one(pool).await.unwrap();
    assert_eq!(decoded_space_ms, half);

    // 3. Decodes SQLite INTEGER (Unix epoch seconds) and REAL (pre- and post-epoch Julian days).
    let decoded_int: UtcDateTime =
        sqlx::query_scalar("SELECT 1700000000").fetch_one(pool).await.unwrap();
    assert_eq!(decoded_int, UtcDateTime::from_unix_secs(1_700_000_000).unwrap());

    let post_julian: UtcDateTime =
        sqlx::query_scalar("SELECT julianday('1970-01-01T00:00:01.500Z')")
            .fetch_one(pool)
            .await
            .unwrap();
    let expected_post = UtcDateTime::from_unix_secs_nanos(1, 500_000_000).unwrap();
    assert!((post_julian - expected_post).as_millis().abs() <= 1);

    let pre_julian: UtcDateTime =
        sqlx::query_scalar("SELECT julianday('1969-12-31T23:59:59.500Z')")
            .fetch_one(pool)
            .await
            .unwrap();
    let expected_pre = UtcDateTime::from_unix_secs_nanos(-1, 500_000_000).unwrap();
    assert!((pre_julian - expected_pre).as_millis().abs() <= 1);

    // 4. Rejects out-of-range INTEGER, non-finite/huge REAL, BLOB, NULL, invalid text, and
    //    overflowing offsets (never silently stripping offsets).
    for bad_int in [i64::MIN, i64::MAX] {
        assert!(
            sqlx::query_scalar::<_, UtcDateTime>("SELECT ?")
                .bind(bad_int)
                .fetch_one(pool)
                .await
                .is_err(),
            "INTEGER {bad_int} must fail decode"
        );
    }
    for bad_real in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, 1e20] {
        assert!(
            sqlx::query_scalar::<_, UtcDateTime>("SELECT ?")
                .bind(bad_real)
                .fetch_one(pool)
                .await
                .is_err(),
            "REAL {bad_real} must fail decode"
        );
    }
    assert!(sqlx::query_scalar::<_, UtcDateTime>("SELECT 9e999").fetch_one(pool).await.is_err());
    assert!(
        sqlx::query_scalar::<_, UtcDateTime>("SELECT X'deadbeef'").fetch_one(pool).await.is_err()
    );
    assert!(sqlx::query_scalar::<_, UtcDateTime>("SELECT NULL").fetch_one(pool).await.is_err());
    for bad_text in [
        "not-a-timestamp",
        "2026-01-01",
        "2026-01-01T00:00:00Z[America/New_York]",
        "2026-01-01T00:00:00+24:00",
        "2026-01-01T00:00:00+02:00:30",
        "9999-12-31T23:59:59-01:00",
    ] {
        assert!(
            sqlx::query_scalar::<_, UtcDateTime>("SELECT ?")
                .bind(bad_text)
                .fetch_one(pool)
                .await
                .is_err(),
            "TEXT '{bad_text}' must fail decode"
        );
    }
}
