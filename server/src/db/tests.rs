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
    let fts_rowid_2: i64 =
        sqlx::query_scalar("SELECT rowid FROM entries_fts WHERE entries_fts MATCH 'Bravo'")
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

    sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('integrity-check')")
        .execute(&pre_pool)
        .await
        .expect("012_strict_tables.sql must leave entries_fts b-tree intact");
    let v12_fts_desynced: bool = sqlx::query_scalar(
        "SELECT (EXISTS (
             SELECT 1 FROM entries e
             LEFT JOIN entries_fts f ON f.rowid = e.rowid AND f.entry_id = e.id
             WHERE e.merged_into_id IS NULL AND f.rowid IS NULL
         ) OR (
             (SELECT COUNT(*) FROM entries_fts) !=
             (SELECT COUNT(*) FROM entries WHERE merged_into_id IS NULL)
         ))",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert!(
        !v12_fts_desynced,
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

    // Apply all remaining migrations (including 033 dropping activity_log & maintenance_runs and
    // 039 recreating `entries_fts` as contentless + queueing live entries in `fts_pending`), then
    // verify `verify_and_heal_fts_index` populates the contentless index cleanly and becomes a no-op.
    sqlx::migrate!("./migrations").run(&pre_pool).await.unwrap();
    assert!(
        verify_and_heal_fts_index(&pre_pool).await.unwrap(),
        "upgrading from pre-039 to contentless entries_fts must rebuild cleanly once"
    );
    assert!(
        !verify_and_heal_fts_index(&pre_pool).await.unwrap(),
        "contentless entries_fts must remain healthy on subsequent checks without rebuild"
    );

    pre_pool.close().await;
    drop(pre_pool);

    // 2. Connect via Db::connect and verify (a) all 28 remaining regular tables end with STRICT
    //    (including `feed_links` and `entry_links` added in 041, and `rebroadcast_links` and
    //    `rebroadcast_cues` added in 042) and activity_log / maintenance_runs were dropped by 033,
    //    (b) wrong storage class is rejected, and (c) FK check + FTS work end-to-end.
    let db = Db::connect(&db_path).await.unwrap();

    let regular_tables: Vec<(String, String)> = sqlx::query_as(
        "SELECT name, sql
             FROM sqlite_master
             WHERE type = 'table'
               AND name NOT LIKE 'sqlite_%'
               AND name != '_sqlx_migrations'
               AND name NOT LIKE 'entries_fts%'
             ORDER BY name ASC",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(regular_tables.len(), 28, "Expected all 28 regular tables in schema");
    assert!(
        regular_tables.iter().any(|(name, _)| name == "feed_links")
            && regular_tables.iter().any(|(name, _)| name == "entry_links"),
        "041 migration must create STRICT feed_links and entry_links tables"
    );
    assert!(
        regular_tables.iter().any(|(name, _)| name == "rebroadcast_links")
            && regular_tables.iter().any(|(name, _)| name == "rebroadcast_cues"),
        "042 migration must create STRICT rebroadcast_links and rebroadcast_cues tables"
    );
    assert!(
        !regular_tables
            .iter()
            .any(|(name, _)| matches!(name.as_str(), "activity_log" | "maintenance_runs")),
        "033 migration must drop activity_log and maintenance_runs"
    );
    for (name, sql) in &regular_tables {
        let trimmed_ddl = sql.trim().trim_end_matches(';').trim_end();
        assert!(
            trimmed_ddl.ends_with("STRICT"),
            "Table '{name}' DDL must end with STRICT, got: {sql}"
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

#[tokio::test]
async fn test_zstd_content_compression_fts_html_stripping_and_compact() {
    let dir = tempfile::tempdir().unwrap();
    let db_path = dir.path().join("storage_compaction.db");

    // 1. Seed a legacy pre-039 database with uncompressed long HTML containing markup tokens.
    let pre_pool = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(
            sqlx::sqlite::SqliteConnectOptions::new().filename(&db_path).create_if_missing(true),
        )
        .await
        .unwrap();
    let mut migrator_v38 = sqlx::migrate!("./migrations");
    migrator_v38.migrations.to_mut().retain(|m| m.version <= 38);
    migrator_v38.run(&pre_pool).await.unwrap();

    let long_html = format!(
        "<article><a href=\"https://tracker.example/x\" rel=\"noopener noreferrer\">UniqueZstdToken</a>{}</article>",
        "<p>Repeated essay prose paragraph for compression testing.</p>".repeat(20)
    );
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, summary)
         VALUES ('zstd-e1', 'article', 'Zstd Essay', 'https://example.org/zstd-1', 'Summary')",
    )
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('zstd-e1', ?, 'article')",
    )
    .bind(&long_html)
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO entry_state (entry_id, inbox_state) VALUES ('zstd-e1', 'unread')")
        .execute(&pre_pool)
        .await
        .unwrap();
    let seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = 'zstd-e1'")
        .fetch_one(&pre_pool)
        .await
        .unwrap();
    pre_pool.close().await;

    // 2. Open with Db::connect (runs migration 039 + startup upgrades + auto_vacuum = INCREMENTAL).
    let db = Db::connect(&db_path).await.unwrap();
    let stats = db.storage_stats(10).await.unwrap();
    assert_eq!(stats.auto_vacuum, 2, "file DB must switch to auto_vacuum = INCREMENTAL (2)");

    // Legacy row was compressed in-place without bumping sync_seq, and url_match_key backfilled.
    let (plain_col, zstd_len, byte_len, seq_after, match_key): (
        Option<String>,
        Option<i64>,
        i64,
        i64,
        Option<String>,
    ) = sqlx::query_as(
        "SELECT ec.content_html, OCTET_LENGTH(ec.content_html_zstd), ec.content_html_bytes,
                e.sync_seq, e.url_match_key
         FROM entry_content ec
         JOIN entries e ON e.id = ec.entry_id
         WHERE ec.entry_id = 'zstd-e1'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(plain_col.is_none(), "long HTML must move out of plain content_html");
    assert!(
        zstd_len.is_some_and(|n| n > 0 && n < byte_len / 2),
        "zstd blob ({zstd_len:?}) must compress well below raw length ({byte_len})"
    );
    assert_eq!(byte_len, i64::try_from(long_html.len()).unwrap());
    assert_eq!(seq_after, seq_before, "legacy compression upgrade must not bump entries.sync_seq");
    assert!(match_key.is_some(), "missing url_match_key must be backfilled on startup");

    // Transparent Item decode round-trips the exact HTML.
    let item = db.items().get("zstd-e1").await.unwrap().expect("item must load");
    assert_eq!(item.content_html.as_deref(), Some(long_html.as_str()));

    // Contentless FTS5 indexes prose tokens and strips HTML markup (`href`/`noopener`/`noreferrer`).
    let prose_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'UniqueZstdToken'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(prose_hits, 1);
    let markup_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'noopener OR noreferrer OR href'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(markup_hits, 0);

    // Contentless FTS5 has no `entries_fts_content` shadow table.
    let fts_content_tbl: Option<String> = sqlx::query_scalar(
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'entries_fts_content'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(fts_content_tbl.is_none(), "contentless FTS5 must not create entries_fts_content");

    // Explicit compact & periodic maintenance succeed cleanly without desyncing FTS.
    let compact = db.compact().await.unwrap();
    assert!(!compact.fts_rebuilt);
    assert_eq!(compact.after_freelist_pages, 0);
    let _ = db.run_periodic_maintenance().await.unwrap();
    assert!(!verify_and_heal_fts_index(db.pool()).await.unwrap());
}

#[tokio::test]
#[allow(clippy::too_many_lines, clippy::similar_names)]
async fn test_podcast_shared_url_dai_rotation_and_collision_repair() {
    let temp_dir = tempfile::tempdir().unwrap();
    let db_path = temp_dir.path().join("podcast-repair.db");
    let db = Db::connect(&db_path).await.unwrap();
    let feed_a_url = Url::parse("https://feeds.example.org/show-a.xml").unwrap();
    let feed_b_url = Url::parse("https://feeds.example.org/show-b.xml").unwrap();
    let feed_a =
        db.feeds().create(FeedType::Podcast, &feed_a_url, Some("Show A"), None).await.unwrap();
    let feed_b =
        db.feeds().create(FeedType::Podcast, &feed_b_url, Some("Show B"), None).await.unwrap();

    // 1. Live poll of two distinct episodes sharing the show homepage <link> (enclosure-less
    //    or shared link) must keep both episodes separate with NULL url_match_key and no `url` ident.
    let shared_home = Url::parse("https://show-a.example.org/").unwrap();
    let batch = super::PollBatch {
        site_url: Some(shared_home.to_string()),
        items: vec![
            super::PollItemCandidate {
                title: "Episode One".to_owned(),
                url: shared_home.clone(),
                guid: Some("ep-guid-1".to_owned()),
                creators: vec![],
                published_at: None,
                summary: "First".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: Some("https://cdn.example.org/ep1.mp3?tok=old".to_owned()),
                video_url: None,
                duration: Some(600),
                podcast_meta: None,
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
            super::PollItemCandidate {
                title: "Episode Two".to_owned(),
                url: shared_home.clone(),
                guid: Some("ep-guid-2".to_owned()),
                creators: vec![],
                published_at: None,
                summary: "Second".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: Some("https://cdn.example.org/ep2.mp3".to_owned()),
                video_url: None,
                duration: Some(700),
                podcast_meta: None,
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
        ],
        ..Default::default()
    };
    let inserted = db.feeds().record_poll_batch(&feed_a.id, &batch).await.unwrap();
    assert_eq!(inserted.len(), 2, "shared-URL episodes must stay distinct");
    let url_ident_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entry_identifiers WHERE scheme = 'url' AND entry_id IN (?, ?)",
    )
    .bind(&inserted[0].0)
    .bind(&inserted[1].0)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(
        url_ident_count, 0,
        "shared-URL episodes must not write colliding scheme='url' rows"
    );

    // 2. DAI enclosure URL rotation on an enclosure-URL episode must REPLACE rather than accumulate
    //    `scheme = 'url'` rows.
    let dai_ep_url_1 = Url::parse("https://cdn.example.org/dai-ep.mp3?token=v1").unwrap();
    let dai_ep_url_2 = Url::parse("https://cdn.example.org/dai-ep.mp3?token=v2").unwrap();
    let dai_batch_1 = super::PollBatch {
        items: vec![super::PollItemCandidate {
            title: "DAI Episode".to_owned(),
            url: dai_ep_url_1.clone(),
            guid: Some("dai-guid-1".to_owned()),
            creators: vec![],
            published_at: None,
            summary: "DAI".to_owned(),
            content_html: None,
            thumbnail_url: None,
            audio_url: Some(dai_ep_url_1.to_string()),
            video_url: None,
            duration: Some(900),
            podcast_meta: None,
            content_type: ContentType::Audio,
            has_shared_url: false,
        }],
        ..Default::default()
    };
    let dai_ins = db.feeds().record_poll_batch(&feed_b.id, &dai_batch_1).await.unwrap();
    assert_eq!(dai_ins.len(), 1);
    let dai_id = &dai_ins[0].0;

    let dai_batch_2 = super::PollBatch {
        items: vec![super::PollItemCandidate {
            url: dai_ep_url_2.clone(),
            audio_url: Some(dai_ep_url_2.to_string()),
            ..dai_batch_1.items[0].clone()
        }],
        ..Default::default()
    };
    let _ = db.feeds().record_poll_batch(&feed_b.id, &dai_batch_2).await.unwrap();
    let dai_urls: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
    )
    .bind(dai_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(dai_urls.len(), 1, "DAI rotation must replace stale enclosure url identifier");
    assert!(dai_urls[0].contains("token=v2"));

    // 3. Simulate a historical mega-entry collision and verify `repair_podcast_collisions`.
    let mega_id = &inserted[0].0;
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
         VALUES ('feed_guid', ?, ?), ('url', 'https://show-a.example.org/', ?),
                ('url', 'https://cdn.example.org/trapped-b.mp3', ?)",
    )
    .bind(format!("{}:trapped-b-guid", feed_b.id))
    .bind(mega_id)
    .bind(mega_id)
    .bind(mega_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, hlc) VALUES (?, ?, '000000000000001-0000-srv')",
    )
    .bind(&feed_b.id)
    .bind(mega_id)
    .execute(db.pool())
    .await
    .unwrap();

    let dry = dry_run_podcast_collisions_read_only(&db_path).await.unwrap();
    assert!(dry.dry_run);
    assert_eq!(dry.affected_entries, 1);
    assert_eq!(dry.removed_feed_guids, 1);
    assert_eq!(dry.removed_url_identifiers, 2);
    assert_eq!(dry.detached_cross_feed_links, 1);

    let applied = db.repair_podcast_collisions().await.unwrap();
    assert!(!applied.dry_run);
    assert_eq!(applied.affected_entries, 1);
    assert_eq!(applied.removed_feed_guids, 1);

    let after_dry = dry_run_podcast_collisions_read_only(&db_path).await.unwrap();
    assert_eq!(after_dry.affected_entries, 0, "repair must be idempotent");
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_sync_preserves_omitted_url_identity_and_propagates_dai_and_repair() {
    use roche_core::identity::{
        SCHEME_FEED_GUID, deterministic_feed_guid_item_id, feed_guid_identifier_value,
    };

    use crate::db::sync::{PeerSyncRequest, SyncEntryContent, SyncEntryRecord, SyncEntryState};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://feeds.example.org/sync-pod.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Sync Pod"), None).await.unwrap();
    let ep_id = deterministic_feed_guid_item_id(feed_url.as_str(), "ep-1");
    let fg1 = feed_guid_identifier_value(&feed.id, "ep-1").unwrap();
    let fg_trapped = feed_guid_identifier_value(&feed.id, "ep-trapped").unwrap();
    let now = crate::util::clock::now_utc();
    let hlc1 = "001795100000001-0000-peer-a".to_owned();
    let hlc2 = "001795100000002-0000-peer-a".to_owned();
    let hlc3 = "001795100000003-0000-peer-b".to_owned();

    // 1. Insert shared-URL podcast episode via sync -> must keep url_match_key NULL & no `url` ident.
    let base_rec = SyncEntryRecord {
        id: ep_id.clone(),
        kind: EntryKind::PodcastEpisode,
        title: "Shared Link Ep 1".to_owned(),
        creators: vec![],
        url: Some("https://sync-pod.example.org/".to_owned()),
        published_at: Some(now),
        release_year: None,
        summary: Some("Initial summary".to_owned()),
        thumbnail_url: None,
        metadata: None,
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc1.clone(),
        identifiers: vec![EntryIdentifier {
            scheme: SCHEME_FEED_GUID.to_owned(),
            value: fg1.clone(),
        }],
        content: Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: None,
            audio_url: Some("https://cdn.example.org/ep1.mp3?tok=1".to_owned()),
            video_url: None,
            duration: Some(600),
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.0,
            interaction_updated_at: Some(now),
            hlc: hlc1.clone(),
        }),
        feed_source: None,
        collection_spec: None,
    };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![base_rec.clone()],
            ..Default::default()
        })
        .await
        .unwrap();

    // 2. Subsequent sync update to title/summary must STILL keep url_match_key NULL & no `url` ident.
    let updated_rec = SyncEntryRecord {
        title: "Shared Link Ep 1 Updated".to_owned(),
        hlc: hlc2.clone(),
        ..base_rec.clone()
    };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![updated_rec.clone()],
            ..Default::default()
        })
        .await
        .unwrap();

    let match_key: Option<String> =
        sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
            .bind(&ep_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(match_key.is_none(), "sync update must preserve NULL url_match_key");
    let url_idents: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
    )
    .bind(&ep_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(url_idents, 0);

    // 3. Stale lower-HLC peer carrying polluted `url` + extra `feed_guid` must NOT re-poison it.
    let stale_polluted = SyncEntryRecord {
        hlc: "001795000000001-0000-stale".to_owned(),
        identifiers: vec![
            EntryIdentifier { scheme: SCHEME_FEED_GUID.to_owned(), value: fg1.clone() },
            EntryIdentifier { scheme: SCHEME_FEED_GUID.to_owned(), value: fg_trapped.clone() },
            EntryIdentifier {
                scheme: "url".to_owned(),
                value: "https://sync-pod.example.org/".to_owned(),
            },
        ],
        ..base_rec.clone()
    };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale".to_owned(),
            entries: vec![stale_polluted],
            ..Default::default()
        })
        .await
        .unwrap();
    let guids_after_stale: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&ep_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(guids_after_stale, vec![fg1.clone()]);
    let url_idents_after_stale: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
    )
    .bind(&ep_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(url_idents_after_stale, 0);

    // 4. Higher-HLC repaired incoming record must prune local polluted `url` + same-feed `feed_guid`.
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
         VALUES ('url', 'https://sync-pod.example.org/', ?), ('feed_guid', ?, ?)",
    )
    .bind(&ep_id)
    .bind(&fg_trapped)
    .bind(&ep_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query("UPDATE entries SET url_match_key = 'sync-pod.example.org/' WHERE id = ?")
        .bind(&ep_id)
        .execute(db.pool())
        .await
        .unwrap();
    let repaired_incoming = SyncEntryRecord { hlc: hlc3.clone(), ..updated_rec };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            entries: vec![repaired_incoming],
            ..Default::default()
        })
        .await
        .unwrap();
    let guids_after_repair: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&ep_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(guids_after_repair, vec![fg1]);
    let url_idents_after_repair: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
    )
    .bind(&ep_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(url_idents_after_repair, 0);
    let mk_after_repair: Option<String> =
        sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
            .bind(&ep_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(mk_after_repair.is_none());

    // 5. DAI URL rotation via sync must replace superseded `scheme = 'url'` row.
    let dai_id = deterministic_feed_guid_item_id(feed_url.as_str(), "dai-sync-1");
    let dai_fg = feed_guid_identifier_value(&feed.id, "dai-sync-1").unwrap();
    let dai_v1 = SyncEntryRecord {
        id: dai_id.clone(),
        url: Some("https://cdn.example.org/dai.mp3?tok=v1".to_owned()),
        hlc: hlc1,
        identifiers: vec![
            EntryIdentifier { scheme: SCHEME_FEED_GUID.to_owned(), value: dai_fg.clone() },
            EntryIdentifier {
                scheme: "url".to_owned(),
                value: "https://cdn.example.org/dai.mp3?tok=v1".to_owned(),
            },
        ],
        ..base_rec.clone()
    };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![dai_v1.clone()],
            ..Default::default()
        })
        .await
        .unwrap();
    let dai_v2 = SyncEntryRecord {
        url: Some("https://cdn.example.org/dai.mp3?tok=v2".to_owned()),
        hlc: hlc2,
        identifiers: vec![
            EntryIdentifier { scheme: SCHEME_FEED_GUID.to_owned(), value: dai_fg },
            EntryIdentifier {
                scheme: "url".to_owned(),
                value: "https://cdn.example.org/dai.mp3?tok=v2".to_owned(),
            },
        ],
        ..dai_v1
    };
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![dai_v2],
            ..Default::default()
        })
        .await
        .unwrap();
    let dai_urls: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'url'",
    )
    .bind(&dai_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(dai_urls, vec!["https://cdn.example.org/dai.mp3?tok=v2".to_owned()]);
}

#[tokio::test]
async fn test_whitespace_padded_html_backfill_and_read_only_cli_inspection() {
    let temp_dir =
        std::env::temp_dir().join(format!("roche-ro-inspect-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    {
        let db = Db::connect(&db_path).await.unwrap();
        let feed_url = Url::parse("https://pad.example.org/rss.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Pad"), None).await.unwrap();
        let post_url = Url::parse("https://pad.example.org/p/1").unwrap();

        // 150 bytes of leading whitespace + tiny body: raw > 96 bytes, trimmed == 11 bytes.
        let padded_html = format!("{}<p>tiny</p>", "   ".repeat(50));
        let batch1 = super::PollBatch {
            items: vec![super::PollItemCandidate {
                title: "Padded".to_owned(),
                url: post_url.clone(),
                guid: None,
                creators: vec![],
                published_at: None,
                summary: String::new(),
                content_html: Some(padded_html),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            }],
            ..Default::default()
        };
        let inserted = db.feeds().record_poll_batch(&feed.id, &batch1).await.unwrap();
        let item_id = &inserted[0].0;

        // Incoming 40-byte body is shorter than 161 raw bytes but richer than 11 trimmed bytes!
        let richer_html = "<p>Much richer real paragraph body!</p>";
        let batch2 = super::PollBatch {
            items: vec![super::PollItemCandidate {
                content_html: Some(richer_html.to_owned()),
                ..batch1.items[0].clone()
            }],
            ..Default::default()
        };
        let _ = db.feeds().record_poll_batch(&feed.id, &batch2).await.unwrap();
        let item = db.items().get(item_id).await.unwrap().unwrap();
        assert_eq!(item.content_html.as_deref(), Some(richer_html));
        // Explicitly close the pool so SQLite completes its WAL checkpoint before recording
        // `meta_before`; dropping `SqlitePool` without `.close().await` checkpoints asynchronously.
        db.pool.close().await;
    }

    let meta_before = std::fs::metadata(&db_path).unwrap();
    let stats = collect_storage_stats_read_only(&db_path, 5).await.unwrap();
    assert!(stats.page_count > 0);
    let dry = dry_run_podcast_collisions_read_only(&db_path).await.unwrap();
    assert_eq!(dry.affected_entries, 0);
    let meta_after = std::fs::metadata(&db_path).unwrap();
    assert_eq!(meta_before.len(), meta_after.len());
    assert_eq!(meta_before.modified().unwrap(), meta_after.modified().unwrap());

    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_shared_url_item_tombstone_does_not_suppress_peer_sync_episodes() {
    use roche_core::identity::{
        SCHEME_FEED_GUID, deterministic_feed_guid_item_id, feed_guid_identifier_value,
        item_natural_key,
    };

    use crate::db::sync::{
        PeerSyncRequest, SyncCollectionEntryRecord, SyncEntryContent, SyncEntryRecord,
        SyncEntryState,
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://feeds.example.org/tomb-shared.xml").unwrap();
    let show_home = "https://tomb-shared.example.org/";
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &feed_url,
            CreateFeedParams {
                title: Some("Tomb Shared Pod"),
                site_url: Some(show_home),
                poll_interval: 60,
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // Seed a pre-fix URL-keyed `item` tombstone for the shared show homepage with a higher HLC.
    let tomb_key = item_natural_key(Some(feed_url.as_str()), show_home);
    let higher_tomb_hlc = "001795900000001-0000-legacy";
    let now = crate::util::clock::now_utc();
    sqlx::query(
        "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc)
         VALUES ('item', ?, ?, ?)",
    )
    .bind(&tomb_key)
    .bind(now)
    .bind(higher_tomb_hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let ep_id = deterministic_feed_guid_item_id(feed_url.as_str(), "ep-survivor-1");
    let fg = feed_guid_identifier_value(&feed.id, "ep-survivor-1").unwrap();
    let ep_hlc = "001795100000001-0000-peer-a".to_owned();
    let rec = SyncEntryRecord {
        id: ep_id.clone(),
        kind: EntryKind::PodcastEpisode,
        title: "Surviving Shared Ep".to_owned(),
        creators: vec![],
        url: Some(show_home.to_owned()),
        published_at: Some(now),
        release_year: None,
        summary: Some("Should not be suppressed".to_owned()),
        thumbnail_url: None,
        metadata: None,
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: ep_hlc.clone(),
        identifiers: vec![EntryIdentifier { scheme: SCHEME_FEED_GUID.to_owned(), value: fg }],
        content: Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: None,
            audio_url: Some("https://cdn.example.org/survivor1.mp3".to_owned()),
            video_url: None,
            duration: Some(600),
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.0,
            interaction_updated_at: Some(now),
            hlc: ep_hlc.clone(),
        }),
        feed_source: None,
        collection_spec: None,
    };

    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![rec],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: feed.id.clone(),
                entry_id: ep_id.clone(),
                position: None,
                added_at: now,
                hlc: ep_hlc,
            }],
            ..Default::default()
        })
        .await
        .unwrap();

    let item = db.items().get(&ep_id).await.unwrap();
    assert!(
        item.is_some(),
        "pre-fix shared-URL item tombstone must not suppress feed_guid-only podcast episode"
    );

    // Deleting a shared-URL episode must record an `entry` tombstone, NOT a new shared-URL `item` tombstone.
    assert!(db.items().delete(&ep_id).await.unwrap());
    let entry_tomb: Option<String> = sqlx::query_scalar(
        "SELECT natural_key FROM sync_tombstones WHERE entity_type = 'entry' AND natural_key = ?",
    )
    .bind(&ep_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert_eq!(entry_tomb.as_deref(), Some(ep_id.as_str()));
    let tomb_hlc_after: String = sqlx::query_scalar(
        "SELECT hlc FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ?",
    )
    .bind(&tomb_key)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(
        tomb_hlc_after, higher_tomb_hlc,
        "delete must not emit/overwrite shared-URL item tombstone"
    );
}
