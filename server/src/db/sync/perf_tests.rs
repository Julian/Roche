#![expect(clippy::unwrap_used, clippy::too_many_lines)]

use roche_core::{UtcDateTime, time::duration_days};
use roche_core::{
    hlc::HlcTimestamp,
    identity::{WANT_TO_READ_COLLECTION_ID, canonicalize_and_digest_memberships},
    url_guard::is_syncable_public_url,
};
use sqlx::{
    SqlitePool,
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
};
use tempfile::tempdir;
use url::Url;

use super::{
    CachedMembershipDigest, MembershipDigestCache, MembershipDigestCacheKey,
    merge_out::{
        LIVE_COLLECTION_MEMBERS_AFTER_SQL, LIVE_COLLECTION_MEMBERS_FIRST_SQL,
        LIVE_MANUAL_COLLECTION_IDS_SQL, OutgoingSyncOptions, PROBE_OUTGOING_CANDIDATES_SQL,
        bind_probe_outgoing_candidates,
    },
};
use crate::db::{
    ActivityEntityType, CollectionRole, Db, EntryKind, FeedType, ItemRepo, UpsertEntryInput,
    query_util::SQLITE_BIND_CHUNK, verify_and_heal_fts_index, verify_foreign_key_integrity,
};

async fn explain_plan(pool: &SqlitePool, sql: &str, binds: &[&str]) -> Vec<String> {
    let explain_sql = format!("EXPLAIN QUERY PLAN {sql}");
    let mut query = sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(explain_sql));
    for b in binds {
        query = query.bind(*b);
    }
    query
        .fetch_all(pool)
        .await
        .expect("explain query plan")
        .into_iter()
        .map(|(_, _, _, detail)| detail)
        .collect()
}

async fn compute_naive_memberships_digest(pool: &SqlitePool) -> String {
    let rows: Vec<(String, String, Option<String>)> = sqlx::query_as(
        "SELECT ce.collection_id, ce.entry_id, fs.feed_url
         FROM collection_entries ce
         JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         JOIN entries c ON c.id = ce.collection_id
         JOIN entries e ON e.id = ce.entry_id
         LEFT JOIN feed_sources fs ON fs.collection_id = ce.entry_id
         WHERE cs.collection_role IN ('list', 'want')
           AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
           AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
           AND (e.merged_into_id IS NULL OR e.merged_into_id = '')",
    )
    .fetch_all(pool)
    .await
    .expect("naive memberships query");

    let pairs: Vec<(String, String)> = rows
        .into_iter()
        .filter(|(_, _, feed_url)| feed_url.as_deref().is_none_or(is_syncable_public_url))
        .map(|(c, e, _)| (c, e))
        .collect();
    canonicalize_and_digest_memberships(&pairs)
}

#[tokio::test]
async fn test_query_plans_for_sync_perf_indexes_streaming_and_tombstone_pruning() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();

    // 1. `comparison_entries` PK lookup by `entry_id` and secondary index lookup by `comparison_id`.
    let comp_entry_plan =
        explain_plan(pool, "SELECT 1 FROM comparison_entries WHERE entry_id = ?", &["entry-1"])
            .await
            .join("\n");
    assert!(
        comp_entry_plan.contains("SEARCH comparison_entries USING PRIMARY KEY (entry_id=?)"),
        "expected PK search on comparison_entries(entry_id):\n{comp_entry_plan}"
    );

    let comp_del_plan =
        explain_plan(pool, "DELETE FROM comparison_entries WHERE comparison_id = ?", &["comp-1"])
            .await
            .join("\n");
    assert!(
        comp_del_plan.contains("idx_comparison_entries_comparison_id"),
        "expected comparison_id index on comparison_entries DELETE:\n{comp_del_plan}"
    );

    // 1b. `catalog/merge.rs` comparison rewrite lookup via `comparison_entries` + `idx_comparisons_scope_ts`.
    let merge_comp_plan = explain_plan(
        pool,
        "SELECT id, ts, scope_collection_id, ordering_json
         FROM comparisons
         WHERE id IN (
             SELECT comparison_id FROM comparison_entries WHERE entry_id = ?
             UNION
             SELECT id FROM comparisons WHERE scope_collection_id = ?
         )",
        &["dup-1", "dup-1"],
    )
    .await
    .join("\n");
    assert!(
        merge_comp_plan.contains("SEARCH comparison_entries USING PRIMARY KEY (entry_id=?)"),
        "expected merge comparisons lookup to use comparison_entries PK:\n{merge_comp_plan}"
    );
    assert!(
        merge_comp_plan.contains(
            "SEARCH comparisons USING INDEX idx_comparisons_scope_ts (scope_collection_id=?)"
        ),
        "expected merge comparisons lookup to use idx_comparisons_scope_ts:\n{merge_comp_plan}"
    );
    assert!(
        !merge_comp_plan.contains("SCAN comparisons"),
        "expected no full table SCAN on comparisons during merge:\n{merge_comp_plan}"
    );

    // 2. `collection_generators(current_entry_id)` partial index (point and batched IN).
    let gen_point_plan = explain_plan(
        pool,
        "SELECT 1 FROM collection_generators WHERE current_entry_id = ? AND current_entry_id IS NOT NULL",
        &["entry-1"],
    )
    .await
    .join("\n");
    assert!(
        gen_point_plan.contains("USING COVERING INDEX idx_collection_generators_current_entry"),
        "expected covering partial index on collection_generators point lookup:\n{gen_point_plan}"
    );

    let gen_batch_plan = explain_plan(
        pool,
        "SELECT DISTINCT current_entry_id FROM collection_generators WHERE current_entry_id IS NOT NULL AND current_entry_id IN (?, ?)",
        &["entry-1", "entry-2"],
    )
    .await
    .join("\n");
    assert!(
        gen_batch_plan.contains("USING COVERING INDEX idx_collection_generators_current_entry"),
        "expected covering partial index on collection_generators batch IN lookup:\n{gen_batch_plan}"
    );

    // 3. `entry_identifiers` covering index (replaces old single-column index) with zero temp B-tree sort.
    let ident_plan = explain_plan(
        pool,
        "SELECT entry_id, scheme, value FROM entry_identifiers WHERE entry_id IN (?, ?) ORDER BY entry_id ASC, scheme ASC, value ASC",
        &["entry-1", "entry-2"],
    )
    .await
    .join("\n");
    assert!(
        ident_plan.contains("USING COVERING INDEX idx_entry_identifiers_entry_covering"),
        "expected covering index on entry_identifiers hydration:\n{ident_plan}"
    );
    assert!(
        !ident_plan.contains("USE TEMP B-TREE"),
        "expected no temp B-tree sort on entry_identifiers hydration:\n{ident_plan}"
    );

    // 4. `entry_media` partial covering index for sync hydration with zero temp B-tree sort.
    let media_plan = explain_plan(
        pool,
        "SELECT entry_id, id, media_type, remote_url, duration
         FROM entry_media
         WHERE entry_id IN (?, ?)
           AND (remote_url IS NOT NULL OR duration IS NOT NULL)
         ORDER BY entry_id ASC, created_at DESC",
        &["entry-1", "entry-2"],
    )
    .await
    .join("\n");
    assert!(
        media_plan.contains("USING COVERING INDEX idx_entry_media_sync_covering"),
        "expected partial covering index on entry_media hydration:\n{media_plan}"
    );
    assert!(
        !media_plan.contains("USE TEMP B-TREE"),
        "expected no temp B-tree sort on entry_media hydration:\n{media_plan}"
    );

    // 5. Two-stage O(M) live manual collection memberships streaming: zero temp B-tree sorts.
    let col_ids_plan = explain_plan(pool, LIVE_MANUAL_COLLECTION_IDS_SQL, &[]).await.join("\n");
    assert!(
        !col_ids_plan.contains("USE TEMP B-TREE"),
        "expected no temp B-tree on LIVE_MANUAL_COLLECTION_IDS_SQL:\n{col_ids_plan}"
    );

    let first_chunk_plan = sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(
        format!("EXPLAIN QUERY PLAN {LIVE_COLLECTION_MEMBERS_FIRST_SQL}"),
    ))
    .bind("col-1")
    .bind(4096_i64)
    .fetch_all(pool)
    .await
    .expect("explain first chunk")
    .into_iter()
    .map(|(_, _, _, d)| d)
    .collect::<Vec<_>>()
    .join("\n");
    assert!(
        first_chunk_plan.contains("USING PRIMARY KEY"),
        "expected WITHOUT ROWID PK seek on LIVE_COLLECTION_MEMBERS_FIRST_SQL:\n{first_chunk_plan}"
    );
    assert!(
        !first_chunk_plan.contains("USE TEMP B-TREE"),
        "expected no temp B-tree on LIVE_COLLECTION_MEMBERS_FIRST_SQL:\n{first_chunk_plan}"
    );

    let after_chunk_plan = sqlx::query_as::<_, (i64, i64, i64, String)>(sqlx::AssertSqlSafe(
        format!("EXPLAIN QUERY PLAN {LIVE_COLLECTION_MEMBERS_AFTER_SQL}"),
    ))
    .bind("col-1")
    .bind("entry-1")
    .bind(4096_i64)
    .fetch_all(pool)
    .await
    .expect("explain after chunk")
    .into_iter()
    .map(|(_, _, _, d)| d)
    .collect::<Vec<_>>()
    .join("\n");
    assert!(
        after_chunk_plan.contains("USING PRIMARY KEY"),
        "expected WITHOUT ROWID PK seek on LIVE_COLLECTION_MEMBERS_AFTER_SQL:\n{after_chunk_plan}"
    );
    assert!(
        !after_chunk_plan.contains("USE TEMP B-TREE"),
        "expected no temp B-tree on LIVE_COLLECTION_MEMBERS_AFTER_SQL:\n{after_chunk_plan}"
    );

    // 6. Tombstone pruning pre-check & single-pass DELETE ... RETURNING avoid `idx_sync_tombstones_sync_seq` scan.
    let cutoff = UtcDateTime::now().to_rfc3339();
    let prune_check_plan = explain_plan(
        pool,
        "SELECT 1 FROM sync_tombstones
         WHERE strftime('%Y-%m-%dT%H:%M:%fZ', COALESCE(recorded_at, deleted_at))
             < strftime('%Y-%m-%dT%H:%M:%fZ', ?)
         LIMIT 1",
        &[&cutoff],
    )
    .await
    .join("\n");
    assert!(
        prune_check_plan.contains("idx_sync_tombstones_recorded_at_iso"),
        "expected tombstone pre-check to use idx_sync_tombstones_recorded_at_iso:\n{prune_check_plan}"
    );
    assert!(
        !prune_check_plan.contains("idx_sync_tombstones_sync_seq"),
        "expected tombstone pre-check not to scan idx_sync_tombstones_sync_seq:\n{prune_check_plan}"
    );

    let prune_delete_plan = explain_plan(
        pool,
        "DELETE FROM sync_tombstones
         WHERE strftime('%Y-%m-%dT%H:%M:%fZ', COALESCE(recorded_at, deleted_at))
             < strftime('%Y-%m-%dT%H:%M:%fZ', ?)
         RETURNING sync_seq",
        &[&cutoff],
    )
    .await
    .join("\n");
    assert!(
        prune_delete_plan.contains("idx_sync_tombstones_recorded_at_iso"),
        "expected tombstone DELETE RETURNING to use idx_sync_tombstones_recorded_at_iso:\n{prune_delete_plan}"
    );
    assert!(
        !prune_delete_plan.contains("idx_sync_tombstones_sync_seq"),
        "expected tombstone DELETE RETURNING not to scan idx_sync_tombstones_sync_seq:\n{prune_delete_plan}"
    );

    // 7. Verify all dropped obsolete/superseded indexes are gone from sqlite_master.
    for dropped in [
        "idx_entry_identifiers_entry_id",
        "idx_collection_entries_sync_seq",
        "idx_entries_updated_at",
        "idx_entries_updated_at_iso",
        "idx_collection_entries_added_at_iso",
        "idx_consumption_log_ts",
        "idx_consumption_log_created_at",
        "idx_consumption_log_created_at_iso",
        "idx_comparisons_created_at",
        "idx_comparisons_created_at_iso",
        "idx_sync_tombstones_deleted_at",
        "idx_sync_tombstones_deleted_at_iso",
        "idx_board_items_url",
        "idx_board_item_states_prune",
        "idx_collection_entries_pos",
        "idx_entries_kind",
        "idx_entries_url",
        "idx_entry_media_entry_id",
        "idx_consumption_log_entry_status",
    ] {
        let present: Option<String> =
            sqlx::query_scalar("SELECT name FROM sqlite_master WHERE type = 'index' AND name = ?")
                .bind(dropped)
                .fetch_optional(pool)
                .await
                .expect("check dropped index");
        assert!(present.is_none(), "expected obsolete index {dropped} to be dropped");
    }
}

#[tokio::test]
async fn test_probe_outgoing_candidates_uses_octet_length_utf8_bytes() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();

    // Multi-byte UTF-8 title/summary/content: 4-byte emoji (10 chars = 40 UTF-8 bytes) and 3-byte CJK.
    let emoji_title = "🚀".repeat(10); // 10 chars, 40 bytes
    let cjk_summary = "日本語".repeat(5); // 15 chars, 45 bytes
    let utf8_html = format!("<p>{}</p>", "é".repeat(50)); // 57 chars, 107 bytes
    let expected_bytes =
        256_i64 + i64::try_from(emoji_title.len() + cjk_summary.len() + utf8_html.len()).unwrap();

    sqlx::query(
        "INSERT INTO entries (id, kind, title, summary) VALUES ('utf8-e1', 'article', ?, ?)",
    )
    .bind(&emoji_title)
    .bind(&cjk_summary)
    .execute(pool)
    .await
    .expect("insert entry");
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('utf8-e1', ?, 'article')",
    )
    .bind(&utf8_html)
    .execute(pool)
    .await
    .expect("insert content");

    let query = bind_probe_outgoing_candidates(
        sqlx::query_as::<_, (i64, i64)>(PROBE_OUTGOING_CANDIDATES_SQL),
        0,
        0,
        100,
    );
    let rows = query.fetch_all(pool).await.expect("probe candidates");
    assert_eq!(rows.len(), 1);
    assert_eq!(
        rows[0].1, expected_bytes,
        "PROBE_OUTGOING_CANDIDATES_SQL must estimate UTF-8 byte length via OCTET_LENGTH"
    );
}

#[tokio::test]
async fn test_comparison_entries_backfill_triggers_and_edge_cases() {
    let tmp = tempdir().expect("tempdir");
    let db_path = tmp.path().join("mig037_comp_entries.db");
    let opts =
        SqliteConnectOptions::new().filename(&db_path).create_if_missing(true).foreign_keys(true);
    let pre_pool = SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(opts)
        .await
        .expect("connect pre-037 db");

    // 1. Apply migrations 001..=036 only, then seed diverse/malformed comparisons prior to 037.
    let mut migrator_pre37 = sqlx::migrate!("./migrations");
    migrator_pre37.migrations.to_mut().retain(|m| m.version <= 36);
    migrator_pre37.run(&pre_pool).await.expect("run migrations <= 36");

    let ts = UtcDateTime::now().to_rfc3339();
    for (id, ordering_json) in [
        ("c-normal", r#"[["e1","e2"],["e3"]]"#),
        ("c-dups", r#"[["e1","e1"],["e2","e1"]]"#),
        ("c-empty", "[]"),
        ("c-empty-inner", "[[]]"),
        ("c-malformed", "{not valid json"),
        ("c-blank", ""),
        ("c-obj", r#"{"a":["e9"]}"#),
        ("c-scalar", "123"),
        ("c-flat-array", r#"["e8"]"#),
        ("c-mixed-types", r#"[["e4",42,null,true,{"k":"v"}]]"#),
        ("c-like-chars", r#"[["e%_\\1","e\"2"]]"#),
    ] {
        sqlx::query(
            "INSERT INTO comparisons (id, ts, ordering_json, created_at)
             VALUES (?, ?, ?, ?)",
        )
        .bind(id)
        .bind(&ts)
        .bind(ordering_json)
        .bind(&ts)
        .execute(&pre_pool)
        .await
        .expect("seed pre-037 comparison");
    }

    // 2. Apply migration 037 and verify exact backfill + FK integrity.
    sqlx::migrate!("./migrations").run(&pre_pool).await.expect("run migration 037");
    verify_foreign_key_integrity(&pre_pool).await.expect("fk check after 037");

    let backfilled: Vec<(String, String)> = sqlx::query_as(
        "SELECT entry_id, comparison_id FROM comparison_entries ORDER BY comparison_id ASC, entry_id ASC",
    )
    .fetch_all(&pre_pool)
    .await
    .expect("read backfilled comparison_entries");
    assert_eq!(
        backfilled,
        vec![
            ("e1".to_owned(), "c-dups".to_owned()),
            ("e2".to_owned(), "c-dups".to_owned()),
            ("e\"2".to_owned(), "c-like-chars".to_owned()),
            ("e%_\\1".to_owned(), "c-like-chars".to_owned()),
            ("e4".to_owned(), "c-mixed-types".to_owned()),
            ("e1".to_owned(), "c-normal".to_owned()),
            ("e2".to_owned(), "c-normal".to_owned()),
            ("e3".to_owned(), "c-normal".to_owned()),
        ]
    );

    // 3. Test `entry_has_catalog_history_in_tx` exact matching (no LIKE wildcard false positives).
    {
        let mut conn = pre_pool.acquire().await.expect("acquire conn");
        assert!(ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "e%_\\1").await.unwrap());
        assert!(ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "e\"2").await.unwrap());
        assert!(!ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "eXX\\1").await.unwrap());
        assert!(!ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "e8").await.unwrap());
        assert!(!ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "e9").await.unwrap());
    }

    // 4. Test AFTER INSERT trigger on valid, duplicate, empty, malformed, and flat-array rows.
    for (id, ordering_json) in [
        ("c-live-valid", r#"[["live-a","live-b"],["live-a"]]"#),
        ("c-live-bad", "not-json"),
        ("c-live-flat", r#"["flat-only"]"#),
    ] {
        sqlx::query(
            "INSERT INTO comparisons (id, ts, ordering_json, created_at) VALUES (?, ?, ?, ?)",
        )
        .bind(id)
        .bind(&ts)
        .bind(ordering_json)
        .bind(&ts)
        .execute(&pre_pool)
        .await
        .expect("insert post-037 comparison");
    }
    let live_rows: Vec<String> = sqlx::query_scalar(
        "SELECT entry_id FROM comparison_entries WHERE comparison_id = 'c-live-valid' ORDER BY entry_id ASC",
    )
    .fetch_all(&pre_pool)
    .await
    .unwrap();
    assert_eq!(live_rows, vec!["live-a", "live-b"]);

    let bad_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id IN ('c-live-bad', 'c-live-flat')",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(bad_count, 0);

    // 5. Test AFTER UPDATE OF ordering_json: valid -> new valid -> malformed -> valid again.
    sqlx::query("UPDATE comparisons SET ordering_json = ? WHERE id = 'c-live-valid'")
        .bind(r#"[["live-c"],["live-d","live-c"]]"#)
        .execute(&pre_pool)
        .await
        .expect("update valid -> valid");
    let updated_rows: Vec<String> = sqlx::query_scalar(
        "SELECT entry_id FROM comparison_entries WHERE comparison_id = 'c-live-valid' ORDER BY entry_id ASC",
    )
    .fetch_all(&pre_pool)
    .await
    .unwrap();
    assert_eq!(updated_rows, vec!["live-c", "live-d"]);

    sqlx::query("UPDATE comparisons SET ordering_json = 'broken-json' WHERE id = 'c-live-valid'")
        .execute(&pre_pool)
        .await
        .expect("update valid -> malformed");
    let cleared_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id = 'c-live-valid'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(cleared_count, 0);

    sqlx::query("UPDATE comparisons SET ordering_json = ? WHERE id = 'c-live-valid'")
        .bind(r#"[["live-restored"]]"#)
        .execute(&pre_pool)
        .await
        .expect("update malformed -> valid");
    let restored: Vec<String> = sqlx::query_scalar(
        "SELECT entry_id FROM comparison_entries WHERE comparison_id = 'c-live-valid'",
    )
    .fetch_all(&pre_pool)
    .await
    .unwrap();
    assert_eq!(restored, vec!["live-restored"]);

    // 6. Test DELETE with FK ON (cascade) and with FK OFF (AFTER DELETE trigger).
    sqlx::query("DELETE FROM comparisons WHERE id = 'c-live-valid'")
        .execute(&pre_pool)
        .await
        .expect("delete with fk on");
    let post_cascade: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id = 'c-live-valid'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(post_cascade, 0);

    sqlx::query("PRAGMA foreign_keys = OFF").execute(&pre_pool).await.unwrap();
    sqlx::query("DELETE FROM comparisons WHERE id = 'c-normal'")
        .execute(&pre_pool)
        .await
        .expect("delete with fk off");
    sqlx::query("PRAGMA foreign_keys = ON").execute(&pre_pool).await.unwrap();
    let post_trigger_del: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id = 'c-normal'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(post_trigger_del, 0);

    // 7. Multi-level ON DELETE CASCADE: `entries` (scope_collection_id) -> `comparisons` -> `comparison_entries`.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at)
         VALUES ('scope-col-cascade', 'collection', 'Cascade Scope', ?, ?)",
    )
    .bind(&ts)
    .bind(&ts)
    .execute(&pre_pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at)
         VALUES ('c-scoped-cascade', ?, 'scope-col-cascade', '[[\"casc-e1\",\"casc-e2\"]]', ?)",
    )
    .bind(&ts)
    .bind(&ts)
    .execute(&pre_pool)
    .await
    .unwrap();
    let pre_multilevel: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id = 'c-scoped-cascade'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(pre_multilevel, 2);

    sqlx::query("DELETE FROM entries WHERE id = 'scope-col-cascade'")
        .execute(&pre_pool)
        .await
        .unwrap();
    let comps_remaining: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM comparisons WHERE id = 'c-scoped-cascade'")
            .fetch_one(&pre_pool)
            .await
            .unwrap();
    let ce_remaining: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM comparison_entries WHERE comparison_id = 'c-scoped-cascade'",
    )
    .fetch_one(&pre_pool)
    .await
    .unwrap();
    assert_eq!(comps_remaining, 0, "deleting scope collection must cascade-delete comparisons");
    assert_eq!(
        ce_remaining, 0,
        "cascade-deleting comparisons must cascade-delete comparison_entries"
    );

    verify_foreign_key_integrity(&pre_pool).await.expect("fk check after deletes");
    pre_pool.close().await;
}

#[tokio::test]
async fn test_filter_pure_private_feed_entries_batched_parity() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();
    let now = UtcDateTime::now();
    let now_str = now.to_rfc3339();
    let hlc = HlcTimestamp::from_datetime(now, "test").encode();

    // Seed a non-public (private/loopback) feed and a public feed.
    let priv_feed = "feed-private";
    let pub_feed = "feed-public";
    for (fid, url, title) in [
        (priv_feed, "http://127.0.0.1:9000/rss.xml", "Local Feed"),
        (pub_feed, "https://public.example.com/rss.xml", "Public Feed"),
    ] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'publication', ?, ?, ?, ?)",
        )
        .bind(fid)
        .bind(title)
        .bind(&now_str)
        .bind(&now_str)
        .bind(&hlc)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, collection_role) VALUES (?, 'feed')",
        )
        .bind(fid)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO feed_sources (collection_id, feed_url, source_type, hlc)
             VALUES (?, ?, 'rss', ?)",
        )
        .bind(fid)
        .bind(url)
        .bind(&hlc)
        .execute(pool)
        .await
        .unwrap();
    }

    let list = db
        .catalog()
        .create_manual_collection("Saved List", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let gen_col = db
        .catalog()
        .create_manual_collection("Gen List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // Create 8 named entries belonging to the private feed with distinct preservation reasons.
    let entry_ids = [
        "priv-drop",
        "priv-log",
        "priv-list",
        "priv-want",
        "priv-dyn-list",
        "priv-gen",
        "priv-comp",
        "priv-pub-feed",
    ];
    for id in entry_ids {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'article', ?, ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(id)
        .bind(format!("https://example.com/{id}"))
        .bind(&now_str)
        .bind(&now_str)
        .bind(&hlc)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(priv_feed)
        .bind(id)
        .bind(&now_str)
        .bind(&hlc)
        .execute(pool)
        .await
        .unwrap();
    }

    // 1. Consumption log preserves `priv-log`.
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, created_at, hlc)
         VALUES ('log-priv-1', 'priv-log', ?, 'consumed', ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();

    // 2. Manual list preserves `priv-list`; Want queue preserves `priv-want`.
    db.catalog().add_collection_entry(&list.id, "priv-list", None).await.unwrap();
    db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, "priv-want", None).await.unwrap();

    // 2b. Stray membership in a dynamic `'list'` collection (`rule_json IS NOT NULL`) is excluded
    //     from the initial `in_syncable_collection` query and exercises Step 2 (`list_want_matches`).
    let dyn_list_id: String = sqlx::query_scalar(
        "SELECT collection_id FROM collection_specs
         WHERE collection_role = 'list' AND rule_json IS NOT NULL
         LIMIT 1",
    )
    .fetch_one(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, 'priv-dyn-list', ?, ?)",
    )
    .bind(&dyn_list_id)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();

    // 3. Collection generator preserves `priv-gen`.
    sqlx::query(
        "INSERT INTO collection_generators (collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc)
         VALUES (?, 1, 'priv-gen', ?, ?, ?)",
    )
    .bind(&gen_col.id)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();

    // 4. Comparison preserves `priv-comp` via `comparison_entries`.
    sqlx::query(
        "INSERT INTO comparisons (id, ts, ordering_json, created_at, hlc)
         VALUES ('comp-priv-1', ?, ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(r#"[["priv-comp"]]"#)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();

    // 5. Public feed membership preserves `priv-pub-feed`.
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, 'priv-pub-feed', ?, ?)",
    )
    .bind(pub_feed)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();

    // 6. Bulk > SQLITE_BIND_CHUNK (450) private-feed entries to exercise multi-chunk batching
    //    across all 4 scalar `IN (...)` lookups, preserving two chunk-2 entries via comparison and log.
    let bulk_count = i64::try_from(SQLITE_BIND_CHUNK + 15).unwrap();
    let mut bulk_tx = db.begin_write().await.unwrap();
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 0
             UNION ALL
             SELECT n + 1 FROM seq WHERE n + 1 < ?
         )
         INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
         SELECT printf('priv-bulk-%04d', n),
                'article',
                printf('Bulk %d', n),
                printf('https://example.com/priv-bulk-%04d', n),
                ?, ?, ?
         FROM seq",
    )
    .bind(bulk_count)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(bulk_tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 0
             UNION ALL
             SELECT n + 1 FROM seq WHERE n + 1 < ?
         )
         INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         SELECT ?, printf('priv-bulk-%04d', n), ?, ?
         FROM seq",
    )
    .bind(bulk_count)
    .bind(priv_feed)
    .bind(&now_str)
    .bind(&hlc)
    .execute(bulk_tx.conn())
    .await
    .unwrap();
    let kept_bulk_comp = format!("priv-bulk-{:04}", SQLITE_BIND_CHUNK + 5);
    let kept_bulk_log = format!("priv-bulk-{:04}", SQLITE_BIND_CHUNK + 10);
    sqlx::query(
        "INSERT INTO comparisons (id, ts, ordering_json, created_at, hlc)
         VALUES ('comp-priv-bulk', ?, ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(format!(r#"[["{kept_bulk_comp}"]]"#))
    .bind(&now_str)
    .bind(&hlc)
    .execute(bulk_tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, created_at, hlc)
         VALUES ('log-priv-bulk', ?, ?, 'consumed', ?, ?)",
    )
    .bind(&kept_bulk_log)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(bulk_tx.conn())
    .await
    .unwrap();
    bulk_tx.commit().await.unwrap();

    let resp = db
        .sync()
        .collect_peer_sync_response_with_budget(0, 2_000, usize::MAX, String::new(), now)
        .await
        .expect("collect outgoing sync response");
    assert!(!resp.has_more, "all test changes must fit on one page");
    let emitted: std::collections::HashSet<&str> =
        resp.entries.iter().map(|e| e.id.as_str()).collect();

    assert!(!emitted.contains("priv-drop"), "pure private feed entry must be filtered out");
    for kept in [
        "priv-log",
        "priv-list",
        "priv-want",
        "priv-dyn-list",
        "priv-gen",
        "priv-comp",
        "priv-pub-feed",
        kept_bulk_comp.as_str(),
        kept_bulk_log.as_str(),
    ] {
        assert!(emitted.contains(kept), "expected preserved private-feed entry {kept} in response");
    }
    for idx in 0..usize::try_from(bulk_count).unwrap() {
        let id = format!("priv-bulk-{idx:04}");
        if id != kept_bulk_comp && id != kept_bulk_log {
            assert!(
                !emitted.contains(id.as_str()),
                "pure private bulk entry {id} must be filtered out"
            );
        }
    }
}

async fn pull_head_memberships_digest(db: &Db, now: UtcDateTime) -> String {
    let head_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let resp = db
        .sync()
        .collect_peer_sync_response_with_budget(head_seq, 100, usize::MAX, String::new(), now)
        .await
        .unwrap();
    resp.collection_memberships_digest.expect("digest present")
}

async fn assert_digest_invalidated_and_matches_naive(
    db: &Db,
    now: UtcDateTime,
    label: &str,
    prev_misses: u64,
) -> (String, u64) {
    let got = pull_head_memberships_digest(db, now).await;
    let naive = compute_naive_memberships_digest(db.pool()).await;
    assert_eq!(got, naive, "{label}: cached digest must equal naive SHA-256");
    let (_, misses_now) = db.sync().memberships_digest_cache.stats();
    assert!(
        misses_now > prev_misses,
        "{label}: expected cache miss after mutation (prev_misses={prev_misses}, now={misses_now})"
    );
    (got, misses_now)
}

#[tokio::test]
async fn test_membership_digest_cache_hits_invalidations_and_naive_parity() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();
    let now = UtcDateTime::now();
    let now_str = now.to_rfc3339();
    let hlc = HlcTimestamp::from_datetime(now, "test").encode();

    // 1. Initial empty DB: miss -> computes -> hit on repeat.
    let d0 = pull_head_memberships_digest(&db, now).await;
    assert_eq!(d0, compute_naive_memberships_digest(pool).await);
    assert_eq!(db.sync().memberships_digest_cache.stats(), (0, 1));

    let d0_hit = pull_head_memberships_digest(&db, now).await;
    assert_eq!(d0_hit, d0);
    assert_eq!(db.sync().memberships_digest_cache.stats(), (1, 1));

    // Also verify `collect_peer_sync_response_in_tx_with_options` hits the cache directly.
    {
        let head_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(pool)
            .await
            .unwrap();
        let tx = crate::db::begin_read(pool).await.unwrap();
        let cached_resp = db
            .sync()
            .collect_peer_sync_response_in_tx_with_options(
                tx,
                OutgoingSyncOptions {
                    requested_since_seq: head_seq,
                    max_page_changes: 100,
                    page_budget: usize::MAX,
                    server_hlc: String::new(),
                    now,
                    forced_reset_reason: None,
                    peer_resync_min_retained_seq: 0,
                    peer_paging_floor_seq: 0,
                    peer_paging_target_seq: 0,
                    echo_filter: None,
                },
            )
            .await
            .unwrap();
        assert_eq!(cached_resp.collection_memberships_digest.as_deref(), Some(d0.as_str()));
        assert_eq!(db.sync().memberships_digest_cache.stats(), (2, 1));
    }

    // 2. Unrelated writes MUST NOT invalidate cache (feed poll, entry title edit, consumption_log, tombstone).
    let pub_url = Url::parse("https://public.example.com/feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &pub_url, Some("News"), None).await.unwrap();
    // Creating a feed inserts into `feed_sources` (bumps memberships_version once), prime cache now:
    let _ = pull_head_memberships_digest(&db, now).await;
    let (hits_before_unrelated, misses_before_unrelated) =
        db.sync().memberships_digest_cache.stats();

    let item_e = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Feed Story".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&feed.id)
    .bind(&item_e.id)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query("UPDATE entries SET title = 'Updated Feed Story' WHERE id = ?")
        .bind(&item_e.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET last_polled_at = ? WHERE collection_id = ?")
        .bind(&now_str)
        .bind(&feed.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, created_at, hlc)
         VALUES ('log-unrel', ?, ?, 'started', ?, ?)",
    )
    .bind(&item_e.id)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc, recorded_at)
         VALUES ('item', 'unrelated-tomb', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&hlc)
    .bind(&now_str)
    .execute(pool)
    .await
    .unwrap();

    let d_after_unrelated = pull_head_memberships_digest(&db, now).await;
    assert_eq!(d_after_unrelated, compute_naive_memberships_digest(pool).await);
    assert_eq!(
        db.sync().memberships_digest_cache.stats(),
        (hits_before_unrelated + 1, misses_before_unrelated),
        "unrelated feed/entry/log/tombstone writes must keep membership digest cache hot"
    );

    // 3a. Create manual lists with UTF-8 binary edge-case IDs (`\u{E000}` < `\u{10000}` in UTF-8!).
    for col_id in ["col-\u{10000}", "col-\u{E000}", "col-B", "col-a"] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'collection', ?, ?, ?, ?)",
        )
        .bind(col_id)
        .bind(col_id)
        .bind(&now_str)
        .bind(&now_str)
        .bind(&hlc)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, collection_role) VALUES (?, 'list')",
        )
        .bind(col_id)
        .execute(pool)
        .await
        .unwrap();
    }

    let (_, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "insert collection_specs",
        db.sync().memberships_digest_cache.stats().1,
    )
    .await;

    // 3b. INSERT into `collection_entries` (manual list + want queue).
    db.catalog().add_collection_entry("col-\u{10000}", &item_e.id, None).await.unwrap();
    db.catalog().add_collection_entry("col-\u{E000}", &item_e.id, None).await.unwrap();
    db.catalog().add_collection_entry("col-B", &item_e.id, None).await.unwrap();
    db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, &item_e.id, None).await.unwrap();
    let (d_added, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "insert collection_entries", misses)
            .await;
    assert_ne!(d_added, d0);

    // 3c. Direct SQL DELETE FROM `collection_entries` (without tombstone — catches cascade/incoming deletes).
    sqlx::query("DELETE FROM collection_entries WHERE collection_id = 'col-B' AND entry_id = ?")
        .bind(&item_e.id)
        .execute(pool)
        .await
        .unwrap();
    let (d_deleted_ce, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "direct DELETE collection_entries",
        misses,
    )
    .await;
    assert_ne!(d_deleted_ce, d_added);

    // 3d. Entry merge (`entries.merged_into_id`) and unmerge.
    let target_e = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Merge Target".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&target_e.id)
        .bind(&item_e.id)
        .execute(pool)
        .await
        .unwrap();
    let (d_merged, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "entry merge", misses).await;
    assert_eq!(d_merged, d0, "merging sole member empties live digest");

    sqlx::query("UPDATE entries SET merged_into_id = NULL WHERE id = ?")
        .bind(&item_e.id)
        .execute(pool)
        .await
        .unwrap();
    let (d_unmerged, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "entry unmerge", misses).await;
    assert_eq!(d_unmerged, d_deleted_ce);

    // 3e. `collection_specs` role change (`list` -> `tag` -> `list`) and `rule_json` toggle.
    sqlx::query(
        "UPDATE collection_specs SET collection_role = 'tag' WHERE collection_id = 'col-\u{E000}'",
    )
    .execute(pool)
    .await
    .unwrap();
    let (d_role_tag, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "collection_role list -> tag",
        misses,
    )
    .await;
    assert_ne!(d_role_tag, d_unmerged);

    sqlx::query(
        "UPDATE collection_specs SET collection_role = 'list' WHERE collection_id = 'col-\u{E000}'",
    )
    .execute(pool)
    .await
    .unwrap();
    let (d_role_list, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "collection_role tag -> list",
        misses,
    )
    .await;
    assert_eq!(d_role_list, d_unmerged);

    sqlx::query(
        "UPDATE collection_specs SET rule_json = '{\"kind\":\"article\"}' WHERE collection_id = 'col-\u{E000}'",
    )
    .execute(pool)
    .await
    .unwrap();
    let (d_dyn, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "rule_json set dynamic", misses)
            .await;
    assert_eq!(d_dyn, d_role_tag);

    sqlx::query(
        "UPDATE collection_specs SET rule_json = NULL WHERE collection_id = 'col-\u{E000}'",
    )
    .execute(pool)
    .await
    .unwrap();
    let (_, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "rule_json cleared", misses).await;

    // 3f. `feed_sources.feed_url` public <-> private invalidation when a feed entry is in a list.
    db.catalog().add_collection_entry("col-a", &feed.id, None).await.unwrap();
    let (d_with_pub_feed, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "add public feed to list", misses)
            .await;

    sqlx::query(
        "UPDATE feed_sources SET feed_url = 'http://127.0.0.1/private.xml' WHERE collection_id = ?",
    )
    .bind(&feed.id)
    .execute(pool)
    .await
    .unwrap();
    let (d_with_priv_feed, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "feed_url public -> private", misses)
            .await;
    assert_ne!(d_with_priv_feed, d_with_pub_feed);

    sqlx::query(
        "UPDATE feed_sources SET feed_url = 'https://public.example.com/feed2.xml' WHERE collection_id = ?",
    )
    .bind(&feed.id)
    .execute(pool)
    .await
    .unwrap();
    let (d_restored_pub_feed, misses) =
        assert_digest_invalidated_and_matches_naive(&db, now, "feed_url private -> public", misses)
            .await;
    assert_eq!(d_restored_pub_feed, d_with_pub_feed);

    // 3g. Direct `DELETE FROM entries` (ON DELETE CASCADE with default recursive_triggers=OFF!).
    sqlx::query("DELETE FROM entries WHERE id = 'col-\u{10000}'").execute(pool).await.unwrap();
    let (d_after_entry_del, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "DELETE FROM entries cascade",
        misses,
    )
    .await;
    assert_ne!(d_after_entry_del, d_restored_pub_feed);

    // 3h. `DELETE FROM entries` on a merge target (`ON DELETE SET NULL` unmerging a list member)
    //     must invalidate the cache so the newly-unmerged member immediately enters the digest.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES ('unmerge-target', 'article', 'Unmerge Target', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
         VALUES ('unmerge-member', 'article', 'Unmerge Member', 'unmerge-target', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES ('col-a', 'unmerge-member', ?, ?)",
    )
    .bind(&now_str)
    .bind(&hlc)
    .execute(pool)
    .await
    .unwrap();
    let (d_before_target_del, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "attach merged member to col-a",
        misses,
    )
    .await;
    assert_eq!(d_before_target_del, d_after_entry_del);

    sqlx::query("DELETE FROM entries WHERE id = 'unmerge-target'").execute(pool).await.unwrap();
    let (d_after_set_null, misses) = assert_digest_invalidated_and_matches_naive(
        &db,
        now,
        "DELETE merge target triggers ON DELETE SET NULL unmerge",
        misses,
    )
    .await;
    assert_ne!(
        d_after_set_null, d_before_target_del,
        "deleting merge target unmerges member via ON DELETE SET NULL and changes digest"
    );

    // 3i. `restore_epoch` bump invalidates cache even without `memberships_version` change.
    sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
        .execute(pool)
        .await
        .unwrap();
    let (d_after_epoch, _) =
        assert_digest_invalidated_and_matches_naive(&db, now, "restore_epoch bump", misses).await;
    assert_eq!(d_after_epoch, d_after_set_null);

    // 4. `list_collection_memberships_snapshot` populates the cache for subsequent pulls.
    sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
        .execute(pool)
        .await
        .unwrap();
    let (hits_pre_snap, misses_pre_snap) = db.sync().memberships_digest_cache.stats();
    let snap = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(snap.digest, compute_naive_memberships_digest(pool).await);
    let d_post_snap = pull_head_memberships_digest(&db, now).await;
    assert_eq!(d_post_snap, snap.digest);
    assert_eq!(
        db.sync().memberships_digest_cache.stats(),
        (hits_pre_snap + 1, misses_pre_snap),
        "snapshot must warm the digest cache for subsequent sync pulls"
    );
}

#[tokio::test]
async fn test_fts_trigger_when_guards_and_verify_and_heal_fts_index() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let mut conn = db.pool().acquire().await.expect("acquire single conn");

    // 1. Insert entry + empty/NULL entry_content -> `entry_content_fts_ai` skips redundant FTS work.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, creators_json, summary)
         VALUES ('fts-guard-1', 'article', 'Quantum Guard Title', '[\"Alice\"]', 'Initial summary')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();

    let changes_before_null_ec: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-guard-1', NULL, 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    let changes_after_null_ec: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    // Expect 3 changes: INSERT entry_content + UPDATE sync_clock + UPDATE entries.sync_seq (0 FTS writes).
    assert_eq!(
        changes_after_null_ec - changes_before_null_ec,
        3,
        "NULL content_html insert must not trigger redundant entries_fts delete+reinsert"
    );

    // 2. Real content_html update queues `fts_pending` and strips HTML markup on flush.
    sqlx::query(
        "UPDATE entry_content
         SET content_html = '<p><a href=\"https://example.test\" rel=\"noopener noreferrer\">Supercalifragilistic body token</a></p>'
         WHERE entry_id = 'fts-guard-1'",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let body_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Supercalifragilistic'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(body_hits, 1);
    let markup_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'href OR noopener OR noreferrer'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(markup_hits, 0, "HTML tags/attributes must be stripped before indexing in FTS5");

    // 3. No-op UPDATE on `entry_content` MUST NOT fire `entry_content_fts_au` (total_changes delta = 1).
    let before_noop_ec: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query(
        "UPDATE entry_content
         SET content_html = '<p><a href=\"https://example.test\" rel=\"noopener noreferrer\">Supercalifragilistic body token</a></p>'
         WHERE entry_id = 'fts-guard-1'",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    let after_noop_ec: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    assert_eq!(
        after_noop_ec - before_noop_ec,
        1,
        "no-op entry_content update must skip entry_content_fts_au and sync_seq triggers"
    );

    // 4. No-op UPDATE on `entries` FTS columns MUST NOT fire `entries_fts_au` (total_changes delta = 1).
    let before_noop_e: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query(
        "UPDATE entries
         SET title = 'Quantum Guard Title',
             creators_json = '[\"Alice\"]',
             summary = 'Initial summary',
             merged_into_id = NULL
         WHERE id = 'fts-guard-1'",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    let after_noop_e: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    assert_eq!(
        after_noop_e - before_noop_e,
        1,
        "no-op entries update must skip entries_fts_au and sync_seq triggers"
    );

    // 5. Real title update and merge/unmerge DO update FTS cleanly.
    sqlx::query("UPDATE entries SET title = 'Renamed Guard Title' WHERE id = 'fts-guard-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let renamed_hits: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Renamed'")
            .fetch_one(&mut *conn)
            .await
            .unwrap();
    assert_eq!(renamed_hits, 1);

    sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('fts-target', 'article', 'Target')")
        .execute(&mut *conn)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = 'fts-target' WHERE id = 'fts-guard-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    let merged_hits: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Renamed'")
            .fetch_one(&mut *conn)
            .await
            .unwrap();
    assert_eq!(merged_hits, 0, "merging entry must remove it from entries_fts immediately");

    sqlx::query("UPDATE entries SET merged_into_id = NULL WHERE id = 'fts-guard-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let unmerged_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Supercalifragilistic'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(unmerged_hits, 1, "unmerging entry must restore its FTS row including content_html");

    assert!(
        !verify_and_heal_fts_index(db.pool()).await.unwrap(),
        "entries_fts must remain 100% healthy without needing rebuild"
    );
}

#[tokio::test]
async fn test_prune_tombstones_older_than_days_advances_min_retained_seq_and_noops() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();
    let now = UtcDateTime::now();

    // 1. Empty table -> returns 0, min_retained_seq stays 0.
    assert_eq!(db.sync().prune_tombstones_older_than_days(30).await.unwrap(), 0);
    let initial_min: i64 =
        sqlx::query_scalar("SELECT min_retained_seq FROM sync_clock WHERE id = 1")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(initial_min, 0);

    // 2. Insert fresh tombstones (including one with skewed deleted_at = 1970 but fresh recorded_at).
    let fresh_iso = now.to_rfc3339();
    let hlc = HlcTimestamp::from_datetime(now, "test").encode();
    sqlx::query(
        "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc, recorded_at)
         VALUES ('item', 'fresh-normal', ?, ?, ?),
                ('item', 'fresh-skewed-del', '1970-01-01T00:00:00Z', ?, ?)",
    )
    .bind(&fresh_iso)
    .bind(&hlc)
    .bind(&fresh_iso)
    .bind(&hlc)
    .bind(&fresh_iso)
    .execute(pool)
    .await
    .unwrap();

    // When 0 rows expire, prune does nothing and leaves min_retained_seq at 0.
    assert_eq!(db.sync().prune_tombstones_older_than_days(30).await.unwrap(), 0);
    let min_after_noop: i64 =
        sqlx::query_scalar("SELECT min_retained_seq FROM sync_clock WHERE id = 1")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(min_after_noop, 0);

    // 3. Insert 3 expired tombstones with mixed timestamp formats + NULL recorded_at fallback.
    let expired_z = (now - duration_days(45)).to_rfc3339_secs();
    let expired_space = (now - duration_days(60)).format_utc("%Y-%m-%d %H:%M:%S");
    let expired_offset = (now - duration_days(90)).to_rfc3339();
    for (key, del_at, rec_at) in [
        ("exp-z", expired_z.as_str(), Some(expired_z.as_str())),
        ("exp-space", expired_space.as_str(), Some(expired_space.as_str())),
        ("exp-null-rec", expired_offset.as_str(), None),
    ] {
        sqlx::query(
            "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc, recorded_at)
             VALUES (?, ?, ?, ?, ?)",
        )
        .bind(ActivityEntityType::Item)
        .bind(key)
        .bind(del_at)
        .bind(&hlc)
        .bind(rec_at)
        .execute(pool)
        .await
        .unwrap();
    }

    let expected_max_expired_seq: i64 = sqlx::query_scalar(
        "SELECT MAX(sync_seq) FROM sync_tombstones WHERE natural_key LIKE 'exp-%'",
    )
    .fetch_one(pool)
    .await
    .unwrap();
    assert!(expected_max_expired_seq > 0);

    let pruned = db.sync().prune_tombstones_older_than_days(30).await.unwrap();
    assert_eq!(pruned, 3, "must prune all 3 expired mixed-format tombstones");

    let min_after_prune: i64 =
        sqlx::query_scalar("SELECT min_retained_seq FROM sync_clock WHERE id = 1")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(
        min_after_prune, expected_max_expired_seq,
        "min_retained_seq must advance to max sync_seq of pruned rows"
    );

    let remaining_keys: Vec<String> =
        sqlx::query_scalar("SELECT natural_key FROM sync_tombstones ORDER BY natural_key ASC")
            .fetch_all(pool)
            .await
            .unwrap();
    assert_eq!(remaining_keys, vec!["fresh-normal", "fresh-skewed-del"]);

    // 4. Subsequent prune with 0 expired rows returns 0 and never regresses min_retained_seq.
    assert_eq!(db.sync().prune_tombstones_older_than_days(30).await.unwrap(), 0);
    let min_final: i64 = sqlx::query_scalar("SELECT min_retained_seq FROM sync_clock WHERE id = 1")
        .fetch_one(pool)
        .await
        .unwrap();
    assert_eq!(min_final, expected_max_expired_seq);
}

#[tokio::test]
async fn test_membership_streaming_exact_boundary_and_multi_chunk_parity() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let pool = db.pool();
    let now = UtcDateTime::now();
    let now_str = now.to_rfc3339();
    let hlc = HlcTimestamp::from_datetime(now, "test").encode();

    // Phase A: Exact chunk boundary (`4_096` live rows in `collection_entries`) with interleaved
    // merged entries and two private-feed entries right at the boundary (`e-04095`, `e-04096`) so
    // `LIVE_COLLECTION_MEMBERS_FIRST_SQL` returns `raw_len == 4_096`, triggering `LIVE_COLLECTION_MEMBERS_AFTER_SQL`.
    let mut tx = db.begin_write().await.unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES ('col-chunk-test', 'collection', 'Chunk List', ?, ?, ?),
                ('chunk-merge-target', 'article', 'Merge Target', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, collection_role)
         VALUES ('col-chunk-test', 'list')",
    )
    .execute(tx.conn())
    .await
    .unwrap();

    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 1
             UNION ALL
             SELECT n + 1 FROM seq WHERE n < 4096
         )
         INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         SELECT printf('e-%05d', n), 'article', printf('Title %d', n), ?, ?, ?
         FROM seq",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 1
             UNION ALL
             SELECT n + 1 FROM seq WHERE n < 4096
         )
         INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         SELECT 'col-chunk-test', printf('e-%05d', n), ?, ?
         FROM seq",
    )
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();

    // Interleaved merged entries (including one right between `e-04095` and `e-04096`).
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 100
             UNION ALL
             SELECT n + 100 FROM seq WHERE n < 4000
         )
         INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
         SELECT printf('e-%05d-merged', n), 'article', printf('Merged %d', n), 'chunk-merge-target', ?, ?, ?
         FROM seq",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
         VALUES ('e-04095-merged', 'article', 'Boundary Merged', 'chunk-merge-target', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         SELECT 'col-chunk-test', id, ?, ?
         FROM entries
         WHERE merged_into_id = 'chunk-merge-target'",
    )
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();

    // Two non-public feed entries at the very end of chunk 1 (`e-04095`, `e-04096`).
    sqlx::query(
        "INSERT INTO feed_sources (collection_id, feed_url, source_type, hlc)
         VALUES ('e-04095', 'http://127.0.0.1/boundary-a.xml', 'rss', ?),
                ('e-04096', 'http://10.0.0.1/boundary-b.xml', 'rss', ?)",
    )
    .bind(&hlc)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    tx.commit().await.unwrap();

    let snap_a = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(snap_a.collections.len(), 1);
    assert_eq!(snap_a.collections[0].collection_id, "col-chunk-test");
    assert_eq!(snap_a.collections[0].entry_ids.len(), 4_094);
    assert!(
        snap_a.collections[0].entry_ids.windows(2).all(|w| w[0].as_bytes() < w[1].as_bytes()),
        "exact-boundary snapshot entry_ids must be strictly sorted in UTF-8 binary order"
    );
    let naive_a = compute_naive_memberships_digest(pool).await;
    assert_eq!(snap_a.digest, naive_a);
    assert_eq!(pull_head_memberships_digest(&db, now).await, naive_a);

    // Phase B: Extend to `4_200` live rows (104 rows in chunk 2) with interleaved merged entries
    // and non-public feed entries immediately across the 4,096 cursor boundary (`e-04097`, `e-04100`).
    let mut tx2 = db.begin_write().await.unwrap();
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 4097
             UNION ALL
             SELECT n + 1 FROM seq WHERE n < 4200
         )
         INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         SELECT printf('e-%05d', n), 'article', printf('Title %d', n), ?, ?, ?
         FROM seq",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx2.conn())
    .await
    .unwrap();
    sqlx::query(
        "WITH RECURSIVE seq(n) AS (
             SELECT 4097
             UNION ALL
             SELECT n + 1 FROM seq WHERE n < 4200
         )
         INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         SELECT 'col-chunk-test', printf('e-%05d', n), ?, ?
         FROM seq",
    )
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx2.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
         VALUES ('e-04096-z-merged', 'article', 'Post-Boundary Merged 1', 'chunk-merge-target', ?, ?, ?),
                ('e-04150-merged', 'article', 'Post-Boundary Merged 2', 'chunk-merge-target', ?, ?, ?)",
    )
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .bind(&now_str)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx2.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES ('col-chunk-test', 'e-04096-z-merged', ?, ?),
                ('col-chunk-test', 'e-04150-merged', ?, ?)",
    )
    .bind(&now_str)
    .bind(&hlc)
    .bind(&now_str)
    .bind(&hlc)
    .execute(tx2.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources (collection_id, feed_url, source_type, hlc)
         VALUES ('e-04097', 'http://127.0.0.1/post-boundary-a.xml', 'rss', ?),
                ('e-04100', 'http://192.168.1.5/post-boundary-b.xml', 'rss', ?)",
    )
    .bind(&hlc)
    .bind(&hlc)
    .execute(tx2.conn())
    .await
    .unwrap();
    tx2.commit().await.unwrap();

    let misses_before_b = db.sync().memberships_digest_cache.stats().1;
    let digest_b = pull_head_memberships_digest(&db, now).await;
    let naive_b = compute_naive_memberships_digest(pool).await;
    assert_eq!(digest_b, naive_b);
    assert_ne!(digest_b, naive_a);
    assert!(db.sync().memberships_digest_cache.stats().1 > misses_before_b);

    let snap_b = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(snap_b.collections.len(), 1);
    assert_eq!(snap_b.collections[0].entry_ids.len(), 4_196);
    assert!(
        snap_b.collections[0].entry_ids.windows(2).all(|w| w[0].as_bytes() < w[1].as_bytes()),
        "multi-chunk snapshot entry_ids must remain strictly sorted without duplicates across boundary"
    );
    assert_eq!(snap_b.digest, naive_b);
    assert_eq!(snap_b.digest, digest_b);
}

#[test]
fn test_membership_digest_cache_monotonic_put_guard_and_none_hit() {
    let cache = MembershipDigestCache::default();
    let k0_5 = MembershipDigestCacheKey { restore_epoch: 0, memberships_version: 5 };
    let k0_6 = MembershipDigestCacheKey { restore_epoch: 0, memberships_version: 6 };
    let k0_100 = MembershipDigestCacheKey { restore_epoch: 0, memberships_version: 100 };
    let k1_0 = MembershipDigestCacheKey { restore_epoch: 1, memberships_version: 0 };
    let k1_1 = MembershipDigestCacheKey { restore_epoch: 1, memberships_version: 1 };

    // Out-of-order stale write (0, 5) must not overwrite newer (0, 6).
    cache.put(k0_6, Some("digest-6".to_owned()));
    cache.put(k0_5, Some("digest-5".to_owned()));
    assert_eq!(cache.get(k0_6), CachedMembershipDigest::Hit(Some("digest-6".to_owned())));
    assert_eq!(cache.get(k0_5), CachedMembershipDigest::Miss);
    assert_eq!(cache.stats(), (1, 1));

    // Higher restore_epoch (1, 0) supersedes (0, 100) even with lower memberships_version.
    cache.put(k0_100, Some("digest-100".to_owned()));
    cache.put(k1_0, Some("digest-r1".to_owned()));
    assert_eq!(cache.get(k1_0), CachedMembershipDigest::Hit(Some("digest-r1".to_owned())));
    assert_eq!(cache.get(k0_100), CachedMembershipDigest::Miss);
    assert_eq!(cache.stats(), (2, 2));

    // Caching `None` (snapshot exceeds limit) returns `Hit(None)` and counts as a cache hit.
    cache.put(k1_1, None);
    assert_eq!(cache.get(k1_1), CachedMembershipDigest::Hit(None));
    assert_eq!(cache.stats(), (3, 2));
}

#[tokio::test]
async fn test_fts_trigger_edge_cases_delete_empty_and_merged_unmerge() {
    let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
    let mut conn = db.pool().acquire().await.expect("acquire single conn");

    // 1. Direct INSERT of non-empty HTML indexes body immediately; DELETE (`entry_content_fts_ad`)
    //    strips body tokens while preserving title tokens.
    sqlx::query(
        "INSERT INTO entries (id, kind, title) VALUES ('fts-edge-1', 'article', 'PreservedTitleAlpha')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-edge-1', '<p>DirectBodyBeta</p>', 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let direct_body_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'DirectBodyBeta'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(direct_body_hits, 1);

    sqlx::query("DELETE FROM entry_content WHERE entry_id = 'fts-edge-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let stripped_body_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'DirectBodyBeta'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    let kept_title_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'PreservedTitleAlpha'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(stripped_body_hits, 0, "deleting non-empty entry_content must strip body tokens");
    assert_eq!(kept_title_hits, 1, "deleting entry_content must preserve entry title in FTS");

    // 2. Direct INSERT and DELETE of empty-string `''` and `NULL` HTML skip FTS writes (+3 changes each).
    let before_empty_ins: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-edge-1', '', 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    let after_empty_ins: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    assert_eq!(
        after_empty_ins - before_empty_ins,
        3,
        "empty-string entry_content INSERT must skip FTS delete+reinsert"
    );

    let before_empty_del: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query("DELETE FROM entry_content WHERE entry_id = 'fts-edge-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    let after_empty_del: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    assert_eq!(
        after_empty_del - before_empty_del,
        3,
        "empty-string entry_content DELETE must skip FTS delete+reinsert"
    );

    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-edge-1', NULL, 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    let before_null_del: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    sqlx::query("DELETE FROM entry_content WHERE entry_id = 'fts-edge-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    let after_null_del: i64 =
        sqlx::query_scalar("SELECT total_changes()").fetch_one(&mut *conn).await.unwrap();
    assert_eq!(
        after_null_del - before_null_del,
        3,
        "NULL entry_content DELETE must skip FTS delete+reinsert"
    );

    // 3. `UPDATE entry_content SET content_html = ''` and `SET content_html = NULL` strip body tokens.
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-edge-1', '<p>TransientGamma</p>', 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    sqlx::query("UPDATE entry_content SET content_html = '' WHERE entry_id = 'fts-edge-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let gamma_after_empty: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'TransientGamma'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(gamma_after_empty, 0);

    sqlx::query(
        "UPDATE entry_content SET content_html = '<p>TransientDelta</p>' WHERE entry_id = 'fts-edge-1'",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    sqlx::query("UPDATE entry_content SET content_html = NULL WHERE entry_id = 'fts-edge-1'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let delta_after_null: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'TransientDelta'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(delta_after_null, 0);

    // 4. Inserting an already-merged entry + non-empty `entry_content`, then unmerging restores
    //    both title and content_html into `entries_fts`.
    sqlx::query(
        "INSERT INTO entries (id, kind, title) VALUES ('fts-edge-target', 'article', 'EdgeTarget')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, merged_into_id)
         VALUES ('fts-edge-merged', 'article', 'InitiallyMergedTitleOmega', 'fts-edge-target')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('fts-edge-merged', '<p>InitiallyMergedBodySigma</p>', 'article')",
    )
    .execute(&mut *conn)
    .await
    .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let mut conn = db.pool().acquire().await.expect("reacquire single conn");
    let while_merged_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts
         WHERE entries_fts MATCH 'InitiallyMergedTitleOmega OR InitiallyMergedBodySigma'",
    )
    .fetch_one(&mut *conn)
    .await
    .unwrap();
    assert_eq!(while_merged_hits, 0, "merged entry + content must stay excluded from FTS");

    sqlx::query("UPDATE entries SET merged_into_id = NULL WHERE id = 'fts-edge-merged'")
        .execute(&mut *conn)
        .await
        .unwrap();
    drop(conn);
    crate::db::flush_fts_pending(db.pool()).await.unwrap();
    let unmerged_title_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'InitiallyMergedTitleOmega'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    let unmerged_body_hits: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'InitiallyMergedBodySigma'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(unmerged_title_hits, 1);
    assert_eq!(unmerged_body_hits, 1);

    assert!(
        !verify_and_heal_fts_index(db.pool()).await.unwrap(),
        "entries_fts must remain 100% healthy after all delete/empty/merge-unmerge edge cases"
    );
}
