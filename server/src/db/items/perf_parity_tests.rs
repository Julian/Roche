use std::collections::BTreeSet;

use roche_core::{
    UtcDateTime,
    identity::{UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID},
};
use sqlx::sqlite::SqlitePoolOptions;
use url::Url;

use super::*;
use crate::db::{
    ArchiveBatchOptions, ArchiveBatchScope, CollectionRole, ConsumptionStatus, ContentType,
    CreateFeedParams, Db, EntryKind, FeedType, ItemSortField, ItemStatusFilter, ReadAtPatch,
    SortOrder, UpsertEntryInput,
    entries_core::{
        FEED_INBOX_UNREAD_CORR_PROBES_SQL, GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL,
        GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL, IS_GROUP_CONSUMED_SQL_E, IS_GROUP_DISMISSED_SQL_E,
        IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E, IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_E,
        IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E,
    },
    group_state_cte::{
        CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL, CTE_IS_GROUP_CONSUMED_I_SQL,
        CTE_IS_GROUP_DISMISSED_I_SQL, CTE_IS_PROTECTED_ES_SQL, CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL,
        CTE_NOT_GLOBAL_INBOX_SHADOWED_I_SQL, CTE_NOT_REBROADCAST_SHADOWED_I_SQL, GroupStateCteSet,
    },
    verify_foreign_key_integrity,
};

fn ts(s: &str) -> UtcDateTime {
    s.parse().expect("valid ISO-8601 timestamp")
}

async fn seed_feed_item(
    db: &Db,
    feed_id: &str,
    title: &str,
    url_str: &str,
    published_at: Option<&str>,
    content_type: ContentType,
) -> Item {
    let url = Url::parse(url_str).unwrap();
    db.items()
        .create(&NewItem {
            feed_id: Some(feed_id),
            title,
            url: &url,
            author: None,
            published_at: published_at.map(ts),
            summary: None,
            content_type,
        })
        .await
        .unwrap()
}

async fn insert_sim_link(db: &Db, a: &str, b: &str, status: &str) {
    let (lo, hi) = if a < b { (a, b) } else { (b, a) };
    sqlx::query(
        "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin)
         VALUES (?, ?, ?, 'manual')",
    )
    .bind(lo)
    .bind(hi)
    .bind(status)
    .execute(db.pool())
    .await
    .unwrap();
}

async fn insert_reb_link(db: &Db, orig: &str, reb: &str, has_updates: bool, status: &str) {
    sqlx::query(
        "INSERT INTO rebroadcast_links (original_entry_id, rebroadcast_entry_id, status, origin, has_updates)
         VALUES (?, ?, ?, 'manual', ?)",
    )
    .bind(orig)
    .bind(reb)
    .bind(status)
    .bind(i64::from(has_updates))
    .execute(db.pool())
    .await
    .unwrap();
}

async fn fetch_id_set(pool: &sqlx::SqlitePool, sql: &str) -> BTreeSet<String> {
    let ids: Vec<String> =
        sqlx::query_scalar(sqlx::AssertSqlSafe(sql.to_owned())).fetch_all(pool).await.unwrap();
    ids.into_iter().collect()
}

async fn explain_plan_lines(pool: &sqlx::SqlitePool, sql: &str) -> Vec<String> {
    let rows: Vec<(i64, i64, i64, String)> =
        sqlx::query_as(sqlx::AssertSqlSafe(format!("EXPLAIN QUERY PLAN {sql}")))
            .fetch_all(pool)
            .await
            .unwrap();
    rows.into_iter().map(|(_, _, _, detail)| detail).collect()
}

/// Verifies 100% SQL set parity between the link-driven `GroupStateCteSet` CTEs and the legacy
/// correlated SQL predicates across 2-hop `simulcast -> rebroadcast -> simulcast` chains,
/// `has_updates = 0/1` directionality, merged intermediates/endpoints, and hidden-podcast
/// Global Inbox shadowing.
#[tokio::test]
async fn cte_predicates_match_legacy_correlated_sql_across_complex_link_graphs() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let pod_vis = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://pod-vis.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Visible Pod"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let pod_hidden = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://pod-hidden.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Hidden Pod"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let yt_vis = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC1111111111111111111111",
            )
            .unwrap(),
            CreateFeedParams {
                title: Some("Visible YT"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let rss_vis = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse("https://blog.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Blog RSS"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // 1. 2-hop `sim -> reb -> sim` dismissed chain:
    //    `d_a` (YT) --sim--> `d_b` (Pod orig) --reb(has_updates=1)--> `d_c` (Pod reb) --sim--> `d_d` (YT reb, dismissed)
    let d_a = seed_feed_item(
        &db,
        &yt_vis.id,
        "2-hop dismissed A",
        "https://yt.example.com/da",
        Some("2026-01-01T10:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    let d_b = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-hop dismissed B",
        "https://pod.example.com/db",
        Some("2026-01-01T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let d_c = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-hop dismissed C",
        "https://pod.example.com/dc",
        Some("2026-01-05T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let d_d = seed_feed_item(
        &db,
        &yt_vis.id,
        "2-hop dismissed D",
        "https://yt.example.com/dd",
        Some("2026-01-05T12:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &d_a.id, &d_b.id, "linked").await;
    insert_reb_link(&db, &d_b.id, &d_c.id, true, "linked").await;
    insert_sim_link(&db, &d_c.id, &d_d.id, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&d_d.id)
        .execute(pool)
        .await
        .unwrap();

    // 2. 2-hop `sim -> reb -> sim` consumed chain:
    //    `c_a` --sim--> `c_b` (reb) <--reb(has_updates=0)-- `c_c` (orig) --sim--> `c_d` (consumed)
    let c_a = seed_feed_item(
        &db,
        &yt_vis.id,
        "2-hop consumed A",
        "https://yt.example.com/ca",
        Some("2026-01-02T10:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    let c_b = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-hop consumed B",
        "https://pod.example.com/cb",
        Some("2026-01-06T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let c_c = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-hop consumed C",
        "https://pod.example.com/cc",
        Some("2026-01-02T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let c_d = seed_feed_item(
        &db,
        &yt_vis.id,
        "2-hop consumed D",
        "https://yt.example.com/cd",
        Some("2026-01-02T12:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &c_a.id, &c_b.id, "linked").await;
    insert_reb_link(&db, &c_c.id, &c_b.id, false, "linked").await;
    insert_sim_link(&db, &c_c.id, &c_d.id, "linked").await;
    db.catalog().log_consumption(&c_d.id, ConsumptionStatus::Consumed, None, None).await.unwrap();

    // 3. Directional rebroadcast `has_updates = 1` vs `has_updates = 0`:
    //    Dismissing `u1_orig` must NOT dismiss `u1_reb`, while dismissing `u0_orig` MUST dismiss `u0_reb`.
    let u1_orig = seed_feed_item(
        &db,
        &pod_vis.id,
        "Updated Orig",
        "https://pod.example.com/u1-orig",
        Some("2026-01-03T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let u1_reb = seed_feed_item(
        &db,
        &pod_vis.id,
        "Updated Reb",
        "https://pod.example.com/u1-reb",
        Some("2026-01-10T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &u1_orig.id, &u1_reb.id, true, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&u1_orig.id)
        .execute(pool)
        .await
        .unwrap();

    let u0_orig = seed_feed_item(
        &db,
        &pod_vis.id,
        "Unchanged Orig",
        "https://pod.example.com/u0-orig",
        Some("2026-01-03T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let u0_reb = seed_feed_item(
        &db,
        &pod_vis.id,
        "Unchanged Reb",
        "https://pod.example.com/u0-reb",
        Some("2026-01-10T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &u0_orig.id, &u0_reb.id, false, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&u0_orig.id)
        .execute(pool)
        .await
        .unwrap();

    // 4. Merged intermediate and endpoint entries must NEVER propagate state or shadow!
    let canon_target = seed_feed_item(
        &db,
        &rss_vis.id,
        "Canon Target",
        "https://blog.example.com/canon",
        Some("2026-01-04T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let m_live = seed_feed_item(
        &db,
        &rss_vis.id,
        "Live Near Merged",
        "https://blog.example.com/m-live",
        Some("2026-01-04T11:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let m_mid = seed_feed_item(
        &db,
        &rss_vis.id,
        "Merged Mid",
        "https://blog.example.com/m-mid",
        Some("2026-01-04T12:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let m_leaf = seed_feed_item(
        &db,
        &rss_vis.id,
        "Dismissed Leaf",
        "https://blog.example.com/m-leaf",
        Some("2026-01-04T13:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    insert_sim_link(&db, &m_live.id, &m_mid.id, "linked").await;
    insert_reb_link(&db, &m_mid.id, &m_leaf.id, false, "linked").await;
    // Also link `m_live` as original to a merged rebroadcast so we test `_reb_sh` ignores merged.
    insert_reb_link(&db, &m_live.id, &m_mid.id, false, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&m_leaf.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&canon_target.id)
        .bind(&m_mid.id)
        .execute(pool)
        .await
        .unwrap();

    // 5. Global Inbox simulcast shadowing:
    //    Hidden Podcast (`show_in_inbox = 0`) shadows visible YouTube (`show_in_inbox = 1`).
    let hidden_pod_ep = seed_feed_item(
        &db,
        &pod_hidden.id,
        "Hidden Pod Ep",
        "https://pod-hidden.example.com/ep1",
        Some("2026-01-07T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let vis_yt_sib = seed_feed_item(
        &db,
        &yt_vis.id,
        "Visible YT Sibling",
        "https://yt.example.com/vis-sib",
        Some("2026-01-07T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &hidden_pod_ep.id, &vis_yt_sib.id, "linked").await;

    // Manually saved Want item (`inbox_state = 'none'`) must NOT shadow a Feed Inbox sibling.
    let saved_article = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Manual Article",
            url: &Url::parse("https://manual.example.com/a1").unwrap(),
            author: None,
            published_at: Some(ts("2026-01-08T10:00:00+00:00")),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let vis_yt_manual_sib = seed_feed_item(
        &db,
        &yt_vis.id,
        "YT Linked To Manual Article",
        "https://yt.example.com/manual-sib",
        Some("2026-01-08T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &saved_article.id, &vis_yt_manual_sib.id, "linked").await;

    // Tag a mix of items so `TagRepo::list` exercises group dismissal and consumption too.
    let tag = db.tags().add_named_to_item(&d_a.id, "perf-tag").await.unwrap();
    db.tags().add_to_item(&c_a.id, &tag.id).await.unwrap();
    db.tags().add_to_item(&u1_reb.id, &tag.id).await.unwrap();
    db.tags().add_to_item(&m_live.id, &tag.id).await.unwrap();

    // --- Direct SQL Parity Assertions Across All Live Entries ---
    let all_ctes = GroupStateCteSet::empty()
        .with_dismissed()
        .with_consumed()
        .with_rebroadcast_shadow()
        .with_global_inbox_shadow()
        .with_batch_protection()
        .render_ctes();

    // A. Group Dismissed parity
    let legacy_dismissed = fetch_id_set(
        pool,
        &format!(
            "SELECT e.id FROM entries e LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.merged_into_id IS NULL AND {IS_GROUP_DISMISSED_SQL_E}"
        ),
    )
    .await;
    let cte_dismissed = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT i.id FROM entries i LEFT JOIN entry_state es ON es.entry_id = i.id
             WHERE i.merged_into_id IS NULL AND {CTE_IS_GROUP_DISMISSED_I_SQL}"
        ),
    )
    .await;
    assert_eq!(cte_dismissed, legacy_dismissed, "group dismissed CTE parity mismatch");
    // Verify 2-hop propagation hit `d_a`, `d_b`, `d_c`, `d_d`, hit `u0_reb`, missed `u1_reb`, missed `m_live`.
    for id in [&d_a.id, &d_b.id, &d_c.id, &d_d.id, &u0_orig.id, &u0_reb.id, &u1_orig.id, &m_leaf.id]
    {
        assert!(cte_dismissed.contains(id), "expected {id} in dismissed set");
    }
    assert!(
        !cte_dismissed.contains(&u1_reb.id),
        "has_updates=1 rebroadcast must not inherit orig dismiss"
    );
    assert!(!cte_dismissed.contains(&m_live.id), "merged intermediate must not propagate dismiss");

    // B. Group Consumed parity
    let legacy_consumed = fetch_id_set(
        pool,
        &format!(
            "SELECT e.id FROM entries e WHERE e.merged_into_id IS NULL AND {IS_GROUP_CONSUMED_SQL_E}"
        ),
    )
    .await;
    let cte_consumed = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT i.id FROM entries i WHERE i.merged_into_id IS NULL AND {CTE_IS_GROUP_CONSUMED_I_SQL}"
        ),
    )
    .await;
    assert_eq!(cte_consumed, legacy_consumed, "group consumed CTE parity mismatch");
    for id in [&c_a.id, &c_b.id, &c_c.id, &c_d.id] {
        assert!(cte_consumed.contains(id), "expected {id} in consumed set");
    }

    // C. Rebroadcast Shadow parity
    let legacy_reb_sh = fetch_id_set(
        pool,
        &format!(
            "SELECT e.id FROM entries e WHERE e.merged_into_id IS NULL AND {IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_E}"
        ),
    )
    .await;
    let cte_reb_sh = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT i.id FROM entries i WHERE i.merged_into_id IS NULL AND NOT ({CTE_NOT_REBROADCAST_SHADOWED_I_SQL})"
        ),
    )
    .await;
    assert_eq!(cte_reb_sh, legacy_reb_sh, "rebroadcast shadow CTE parity mismatch");
    assert!(!cte_reb_sh.contains(&m_live.id), "merged rebroadcast must not shadow original");

    // D. Global Inbox Simulcast Shadow parity
    let legacy_sim_sh = fetch_id_set(
        pool,
        &format!(
            "SELECT e.id FROM entries e WHERE e.merged_into_id IS NULL AND {IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E}"
        ),
    )
    .await;
    let cte_sim_sh = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT i.id FROM entries i WHERE i.merged_into_id IS NULL AND NOT ({CTE_NOT_GLOBAL_INBOX_SHADOWED_I_SQL})"
        ),
    )
    .await;
    assert_eq!(cte_sim_sh, legacy_sim_sh, "global inbox simulcast shadow CTE parity mismatch");
    assert!(
        cte_sim_sh.contains(&vis_yt_sib.id),
        "hidden podcast primary must shadow visible YT sibling in Global Inbox"
    );
    assert!(
        !cte_sim_sh.contains(&vis_yt_manual_sib.id),
        "manual want article (inbox_state='none') must not shadow Feed Inbox YT sibling"
    );

    // D2. Fused correlated SQL parity on the SAME rich multi-hop link graph:
    //     - `GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL` == `CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL`
    //     - `FEED_INBOX_UNREAD_CORR_PROBES_SQL` == `CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL`
    //     - `GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL` == `NOT IS_GROUP_CONSUMED AND NOT IS_SHADOWED_IN_GLOBAL_INBOX`
    let corr_global_unread = fetch_id_set(
        pool,
        &format!(
            "SELECT i.id FROM entry_state es CROSS JOIN entries i ON i.id = es.entry_id
             WHERE {GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL}"
        ),
    )
    .await;
    let cte_global_unread = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT es.entry_id FROM entry_state es
             WHERE {CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL}"
        ),
    )
    .await;
    assert_eq!(
        corr_global_unread, cte_global_unread,
        "GLOBAL_INBOX_UNREAD_CORR_WHERE_SQL must match CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL across multi-hop graph"
    );

    let corr_feed_unread = fetch_id_set(
        pool,
        &format!(
            "SELECT i.id FROM entry_state es CROSS JOIN entries i ON i.id = es.entry_id
             WHERE es.inbox_state = 'unread'
               AND i.merged_into_id IS NULL
               AND {FEED_INBOX_UNREAD_CORR_PROBES_SQL}"
        ),
    )
    .await;
    let cte_feed_unread = fetch_id_set(
        pool,
        &format!(
            "WITH {all_ctes}
             SELECT es.entry_id FROM entry_state es
             WHERE {CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL}"
        ),
    )
    .await;
    assert_eq!(
        corr_feed_unread, cte_feed_unread,
        "FEED_INBOX_UNREAD_CORR_PROBES_SQL must match CTE_IS_UNREAD_INBOX_ENTRY_STATE_SQL across multi-hop graph"
    );

    let corr_not_consumed_or_shadowed = fetch_id_set(
        pool,
        &format!(
            "SELECT i.id FROM entries i
             WHERE i.merged_into_id IS NULL
               AND {GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL}"
        ),
    )
    .await;
    let ref_not_consumed_or_shadowed = fetch_id_set(
        pool,
        &format!(
            "SELECT i.id FROM entries i
             WHERE i.merged_into_id IS NULL
               AND NOT {IS_GROUP_CONSUMED_SQL_I}
               AND NOT {IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I}"
        ),
    )
    .await;
    assert_eq!(
        corr_not_consumed_or_shadowed, ref_not_consumed_or_shadowed,
        "GLOBAL_INBOX_NOT_CONSUMED_OR_SHADOWED_CORR_SQL must match unfused reference SQL"
    );

    // E. End-to-end API parity: `count_unread` == `list_filtered_page(Global Inbox Unread).len()`
    let global_unread = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            per_page: Some(200),
            ..Default::default()
        })
        .await
        .unwrap();
    let unread_count = db.items().count_unread().await.unwrap();
    assert_eq!(usize::try_from(unread_count).unwrap(), global_unread.items.len());
    let unread_ids: BTreeSet<String> = global_unread.items.iter().map(|i| i.id.clone()).collect();
    assert!(!unread_ids.contains(&vis_yt_sib.id));
    assert!(!unread_ids.contains(&hidden_pod_ep.id));
    assert!(unread_ids.contains(&vis_yt_manual_sib.id));
    assert!(unread_ids.contains(&u1_reb.id));
    assert!(unread_ids.contains(&m_live.id));

    // F. Dismissed / Archived inbox queries MUST include `inbox_state='unread'` items that are
    //    group-dismissed (`d_b`, `d_c`, `u0_reb` — note `d_a` and `d_d` are shadowed by podcast).
    let dismissed_inbox = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Dismissed),
            per_page: Some(200),
            ..Default::default()
        })
        .await
        .unwrap();
    let dismissed_inbox_ids: BTreeSet<String> =
        dismissed_inbox.items.iter().map(|i| i.id.clone()).collect();
    assert!(dismissed_inbox_ids.contains(&d_b.id));
    assert!(dismissed_inbox_ids.contains(&d_c.id));
    assert!(dismissed_inbox_ids.contains(&u0_reb.id));

    // G. `FeedRepo::list` vs `FeedRepo::get` parity
    let all_feeds = db.feeds().list().await.unwrap();
    for f in &all_feeds {
        let single = db.feeds().get(&f.id).await.unwrap().unwrap();
        assert_eq!(f.unread_count, single.unread_count, "feed {} unread mismatch", f.id);
        assert_eq!(f.consumed_count, single.consumed_count, "feed {} consumed mismatch", f.id);
        assert_eq!(f.entry_count, single.entry_count, "feed {} entry_count mismatch", f.id);
    }

    // H. `TagRepo::list` vs `TagRepo::get` parity (both correlated), including tag-scoped
    //    rebroadcast & simulcast shadowing.
    let shadow_tag = db.tags().add_named_to_item(&hidden_pod_ep.id, "shadow-tag").await.unwrap();
    db.tags().add_to_item(&vis_yt_sib.id, &shadow_tag.id).await.unwrap();
    db.tags().add_to_item(&u1_orig.id, &shadow_tag.id).await.unwrap();
    db.tags().add_to_item(&u1_reb.id, &shadow_tag.id).await.unwrap();

    let tags = db.tags().list().await.unwrap();
    let perf_tag = tags.iter().find(|t| t.id == tag.id).unwrap();
    assert_eq!(perf_tag.unread_count, 2);
    for listed in &tags {
        let fetched = db.tags().get(&listed.id).await.unwrap().unwrap();
        assert_eq!(
            listed.unread_count, fetched.unread_count,
            "TagRepo::list vs TagRepo::get mismatch for tag {}",
            listed.name
        );
    }
    let shadow_listed = tags.iter().find(|t| t.id == shadow_tag.id).unwrap();
    // `vis_yt_sib` is shadowed by `hidden_pod_ep` inside `shadow-tag`, and `u1_orig` is dismissed
    // (plus shadowed by `u1_reb`), leaving `hidden_pod_ep` + `u1_reb` = 2 unread.
    assert_eq!(shadow_listed.unread_count, 2);

    // I. Verify production `count_unread` SQL does not join/scan `entries` in the outer query.
    let count_plan = db.items().explain_count_unread().await.unwrap();
    assert!(
        !count_plan.iter().any(|l| l.contains("SCAN entries")),
        "count_unread must not full-scan entries: {count_plan:?}"
    );
}

#[tokio::test]
async fn in_progress_candidates_handles_own_inherited_and_recency_override() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://inprog-pod.example.com/rss").unwrap(),
            Some("InProg Pod"),
            None,
        )
        .await
        .unwrap();

    // 1. Own partial progress (0.45) -> included.
    let own = seed_feed_item(
        &db,
        &feed.id,
        "Own Progress",
        "https://inprog.example.com/own",
        Some("2026-02-01T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    sqlx::query(
        "UPDATE entry_state SET progress = 0.45, interaction_updated_at = '2026-02-05T10:00:00+00:00' WHERE entry_id = ?",
    )
    .bind(&own.id)
    .execute(pool)
    .await
    .unwrap();

    // 2. Below threshold (0.02) and at auto-read threshold (0.98) -> excluded.
    let low = seed_feed_item(
        &db,
        &feed.id,
        "Too Low",
        "https://inprog.example.com/low",
        Some("2026-02-01T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    sqlx::query("UPDATE entry_state SET progress = 0.02 WHERE entry_id = ?")
        .bind(&low.id)
        .execute(pool)
        .await
        .unwrap();
    let high = seed_feed_item(
        &db,
        &feed.id,
        "Too High",
        "https://inprog.example.com/high",
        Some("2026-02-01T12:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    sqlx::query("UPDATE entry_state SET progress = 0.98 WHERE entry_id = ?")
        .bind(&high.id)
        .execute(pool)
        .await
        .unwrap();

    // 3. Inherited progress across `has_updates = 0` rebroadcast:
    //    `orig_inh` has 0.55; `reb_inh` has 0.0 -> `reb_inh` inherits 0.55 and shadows `orig_inh`!
    let orig_inh = seed_feed_item(
        &db,
        &feed.id,
        "Inherited Orig",
        "https://inprog.example.com/inh-orig",
        Some("2026-02-01T13:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_inh = seed_feed_item(
        &db,
        &feed.id,
        "Inherited Reb",
        "https://inprog.example.com/inh-reb",
        Some("2026-02-04T13:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_inh.id, &reb_inh.id, false, "linked").await;
    sqlx::query(
        "UPDATE entry_state SET progress = 0.55, interaction_updated_at = '2026-02-04T14:00:00+00:00' WHERE entry_id = ?",
    )
    .bind(&orig_inh.id)
    .execute(pool)
    .await
    .unwrap();

    // 4. Recency override: `reb_ovr` has newer interaction at 0.01 (below 0.03) -> overrides older `orig_ovr` (0.60)!
    let orig_ovr = seed_feed_item(
        &db,
        &feed.id,
        "Override Orig",
        "https://inprog.example.com/ovr-orig",
        Some("2026-02-01T14:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_ovr = seed_feed_item(
        &db,
        &feed.id,
        "Override Reb",
        "https://inprog.example.com/ovr-reb",
        Some("2026-02-04T15:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_ovr.id, &reb_ovr.id, false, "linked").await;
    sqlx::query(
        "UPDATE entry_state SET progress = 0.60, interaction_updated_at = '2026-02-03T10:00:00+00:00' WHERE entry_id = ?",
    )
    .bind(&orig_ovr.id)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "UPDATE entry_state SET progress = 0.01, interaction_updated_at = '2026-02-06T10:00:00+00:00' WHERE entry_id = ?",
    )
    .bind(&reb_ovr.id)
    .execute(pool)
    .await
    .unwrap();

    // 5. `has_updates = 1` rebroadcast does NOT inherit original's 0.40 progress.
    let orig_upd = seed_feed_item(
        &db,
        &feed.id,
        "Updated Orig",
        "https://inprog.example.com/upd-orig",
        Some("2026-02-01T15:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_upd = seed_feed_item(
        &db,
        &feed.id,
        "Updated Reb",
        "https://inprog.example.com/upd-reb",
        Some("2026-02-04T16:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_upd.id, &reb_upd.id, true, "linked").await;
    sqlx::query(
        "UPDATE entry_state SET progress = 0.40, interaction_updated_at = '2026-02-04T17:00:00+00:00' WHERE entry_id = ?",
    )
    .bind(&orig_upd.id)
    .execute(pool)
    .await
    .unwrap();

    let page = db
        .items()
        .list_filtered_page(&ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            in_progress_only: Some(true),
            per_page: Some(50),
            ..Default::default()
        })
        .await
        .unwrap();
    let ids: BTreeSet<String> = page.items.iter().map(|i| i.id.clone()).collect();
    assert!(ids.contains(&own.id), "own partial progress must appear");
    assert!(ids.contains(&reb_inh.id), "un-updated rebroadcast inheriting 0.55 must appear");
    assert!(!ids.contains(&orig_inh.id), "original shadowed by inheriting rebroadcast");
    assert!(!ids.contains(&low.id));
    assert!(!ids.contains(&high.id));
    assert!(!ids.contains(&reb_ovr.id), "recency override to 0.01 must exclude rebroadcast");
    assert!(
        !ids.contains(&orig_ovr.id),
        "orig_ovr inherits reb_ovr's newer 0.01 interaction across has_updates=0 link"
    );
    assert!(ids.contains(&orig_upd.id), "orig_upd is 0.40 and reb_upd has_updates=1");
    assert!(!ids.contains(&reb_upd.id), "has_updates=1 rebroadcast must not inherit 0.40");

    // Verify actual production `list_filtered_page` SQL for `in_progress_only = Some(true)` uses
    // `idx_entry_state_partial_progress` and never full-scans `entries`.
    let plan = db
        .items()
        .explain_list_filtered_page(&ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            in_progress_only: Some(true),
            per_page: Some(50),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(
        plan.iter().any(|l| l.contains("idx_entry_state_partial_progress")),
        "expected idx_entry_state_partial_progress in production plan: {plan:?}"
    );
    assert!(
        !plan.iter().any(|l| l.contains("SCAN entries")),
        "must not full-scan entries in production plan: {plan:?}"
    );
}

#[tokio::test]
async fn sort_ts_backfill_triggers_sync_seq_and_inbox_zero() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://sort-ts.example.com/rss").unwrap(),
            Some("Sort TS Feed"),
            None,
        )
        .await
        .unwrap();

    let a = seed_feed_item(
        &db,
        &feed.id,
        "Item A",
        "https://sort-ts.example.com/a",
        Some("2026-03-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let b = seed_feed_item(
        &db,
        &feed.id,
        "Item B",
        "https://sort-ts.example.com/b",
        Some("2026-03-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let c = seed_feed_item(
        &db,
        &feed.id,
        "Item C (no published_at)",
        "https://sort-ts.example.com/c",
        None,
        ContentType::Article,
    )
    .await;

    // 1. Verify `entry_state.sort_ts` matches `COALESCE(published_at, created_at)` after insert.
    let mismatch_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*)
         FROM entry_state es
         JOIN entries e ON e.id = es.entry_id
         WHERE es.sort_ts != COALESCE(e.published_at, e.created_at)",
    )
    .fetch_one(pool)
    .await
    .unwrap();
    assert_eq!(mismatch_count, 0);

    // 1b. Verify raw `INSERT INTO entry_state` fires `entry_state_sort_ts_ai` to populate `sort_ts`
    //     while bumping `sync_clock.current_seq` exactly ONCE (never firing `entry_state_sync_seq_au`).
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES ('raw-es-trigger', 'article', 'Raw Trigger Test', '2026-03-05T08:00:00+00:00', '2026-03-06T00:00:00+00:00', '2026-03-06T00:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();
    let seq_before_ins: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress) VALUES ('raw-es-trigger', 'none', 0.0)",
    )
    .execute(pool)
    .await
    .unwrap();
    let seq_after_ins: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(pool)
        .await
        .unwrap();
    assert_eq!(
        seq_after_ins,
        seq_before_ins + 1,
        "entry_state_sort_ts_ai updating sort_ts must not cause a second sync_seq bump"
    );
    let raw_sort_ts: String =
        sqlx::query_scalar("SELECT sort_ts FROM entry_state WHERE entry_id = 'raw-es-trigger'")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(raw_sort_ts, "2026-03-05T08:00:00+00:00");

    // 2. Verify updating `entries.published_at` updates `entry_state.sort_ts` via trigger and
    //    only bumps `sync_seq` once (for `entries`), never spuriously firing `entry_state_sync_seq_au`.
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET published_at = '2026-03-10T00:00:00+00:00' WHERE id = ?")
        .bind(&c.id)
        .execute(pool)
        .await
        .unwrap();
    let seq_after: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(pool)
        .await
        .unwrap();
    assert_eq!(
        seq_after,
        seq_before + 1,
        "entries_sort_ts_au updating sort_ts must not spuriously bump sync_seq"
    );
    let c_sort_ts: String =
        sqlx::query_scalar("SELECT sort_ts FROM entry_state WHERE entry_id = ?")
            .bind(&c.id)
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(c_sort_ts, "2026-03-10T00:00:00+00:00");

    // 3. Clearing `published_at` back to NULL falls back to `entries.created_at`.
    sqlx::query(
        "UPDATE entries SET published_at = NULL, created_at = '2026-02-15T00:00:00+00:00' WHERE id = ?",
    )
    .bind(&c.id)
    .execute(pool)
    .await
    .unwrap();
    let c_fallback_ts: String =
        sqlx::query_scalar("SELECT sort_ts FROM entry_state WHERE entry_id = ?")
            .bind(&c.id)
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(c_fallback_ts, "2026-02-15T00:00:00+00:00");

    // 4. Verify Global Inbox Unread DESC order (with identical timestamp tie-break `id DESC`).
    let (hi_ab, lo_ab) =
        if a.id > b.id { (a.id.clone(), b.id.clone()) } else { (b.id.clone(), a.id.clone()) };
    let desc_page = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::PublishedAt),
            order: Some(SortOrder::Desc),
            ..Default::default()
        })
        .await
        .unwrap();
    let desc_ids: Vec<String> = desc_page.items.into_iter().map(|i| i.id).collect();
    assert_eq!(desc_ids, vec![hi_ab.clone(), lo_ab.clone(), c.id.clone()]);

    // 5. Verify ASC still preserves `i.id DESC` tie-breaker on tied timestamps!
    let asc_page = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::PublishedAt),
            order: Some(SortOrder::Asc),
            ..Default::default()
        })
        .await
        .unwrap();
    let asc_ids: Vec<String> = asc_page.items.into_iter().map(|i| i.id).collect();
    assert_eq!(asc_ids, vec![c.id.clone(), hi_ab, lo_ab]);

    // 6. Verify actual production `list_filtered_page` SQL for Global Inbox Unread (including
    //    `show_in_inbox = 1` and self-consumed predicates) streams from `idx_entry_state_inbox_sort`
    //    with zero `TEMP B-TREE FOR ORDER BY` inside `page_ids`!
    let plan = db
        .items()
        .explain_list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::PublishedAt),
            order: Some(SortOrder::Desc),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(
        plan.iter().any(|l| l.contains("idx_entry_state_inbox_sort")),
        "expected idx_entry_state_inbox_sort in production plan: {plan:?}"
    );
    let page_ids_start = plan
        .iter()
        .position(|l| l.contains("MATERIALIZE page_ids"))
        .expect("expected MATERIALIZE page_ids in plan");
    // Only the outer hydration (`ORDER BY p.ord ASC`) or CTE `MERGE (UNION)` arms may sort;
    // the `page_ids` scan itself must stream straight from `idx_entry_state_inbox_sort`.
    let page_ids_slice = &plan[page_ids_start..];
    let outer_start =
        page_ids_slice.iter().position(|l| l.contains("SCAN p")).unwrap_or(page_ids_slice.len());
    let page_ids_body = &page_ids_slice[..outer_start];
    assert!(
        !page_ids_body.iter().any(|l| l.contains("SCAN entries")),
        "GlobalInboxUnreadIndexOnly must not scan entries in page_ids: {page_ids_body:?}"
    );
    // Count `USE TEMP B-TREE FOR ORDER BY` strictly outside `MERGE (UNION)` CTE arms: `page_ids`
    // itself must not emit a top-level sort after `idx_entry_state_inbox_sort`.
    let sort_idx = page_ids_body.iter().position(|l| l.contains("idx_entry_state_inbox_sort"));
    assert!(
        sort_idx.is_some(),
        "idx_entry_state_inbox_sort must be inside page_ids: {page_ids_body:?}"
    );
    assert!(
        !page_ids_body.iter().last().is_some_and(|l| l.contains("USE TEMP B-TREE FOR ORDER BY")),
        "page_ids must not end with TEMP B-TREE sort: {page_ids_body:?}"
    );

    // 7. Inbox Zero (dismiss all items -> 0 unread returned cleanly).
    let outcome = db
        .items()
        .archive_batch(&ArchiveBatchScope::AllUnread, ArchiveBatchOptions::default())
        .await
        .unwrap();
    assert_eq!(outcome.archived_count, 3);
    assert_eq!(db.items().count_unread().await.unwrap(), 0);
    let zero_page = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(zero_page.items.is_empty());
    assert!(!zero_page.has_more);
}

#[tokio::test]
async fn global_inbox_unread_with_entries_filters_and_sorts() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let rss = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://gi-filters.example.com/rss").unwrap(),
            Some("GI RSS"),
            None,
        )
        .await
        .unwrap();
    let pod = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://gi-filters-pod.example.com/rss").unwrap(),
            Some("GI Pod"),
            None,
        )
        .await
        .unwrap();
    let yt = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC3333333333333333333333",
            )
            .unwrap(),
            Some("GI YT"),
            None,
        )
        .await
        .unwrap();

    let art = seed_feed_item(
        &db,
        &rss.id,
        "The Alpha Essay",
        "https://gi-filters.example.com/art",
        Some("2026-03-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let ep = seed_feed_item(
        &db,
        &pod.id,
        "Zeta Podcast",
        "https://gi-filters-pod.example.com/ep",
        Some("2026-03-02T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let vid = seed_feed_item(
        &db,
        &yt.id,
        "Beta Video",
        "https://gi-filters.example.com/vid",
        Some("2026-03-03T10:00:00+00:00"),
        ContentType::Video,
    )
    .await;

    // Distinct `created_at` order (art newest, vid middle, ep oldest) to verify `CreatedAt` sort.
    sqlx::query("UPDATE entries SET created_at = '2026-03-20T00:00:00+00:00' WHERE id = ?")
        .bind(&art.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET created_at = '2026-03-15T00:00:00+00:00' WHERE id = ?")
        .bind(&vid.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET created_at = '2026-03-10T00:00:00+00:00' WHERE id = ?")
        .bind(&ep.id)
        .execute(pool)
        .await
        .unwrap();

    // 1. `content_type` filter on `GlobalInboxUnreadWithEntries`
    let articles = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            content_type: Some(ContentType::Article),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        articles.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![art.id.as_str()]
    );

    // 2. `podcast_only` (`true` and `false`)
    let pods_only = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            podcast_only: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        pods_only.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![ep.id.as_str()]
    );

    let no_pods = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            podcast_only: Some(false),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        no_pods.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![vid.id.as_str(), art.id.as_str()]
    );

    // 3. `has_audio` (`true` and `false`)
    let with_audio = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            has_audio: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        with_audio.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![ep.id.as_str()]
    );

    let without_audio = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            has_audio: Some(false),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        without_audio.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![vid.id.as_str(), art.id.as_str()]
    );

    // 4. `sort = Title` (`Asc` ignores leading "The " -> Alpha, Beta, Zeta; `Desc` reverses)
    let title_asc = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::Title),
            order: Some(SortOrder::Asc),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        title_asc.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![art.id.as_str(), vid.id.as_str(), ep.id.as_str()]
    );

    let title_desc = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::Title),
            order: Some(SortOrder::Desc),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        title_desc.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![ep.id.as_str(), vid.id.as_str(), art.id.as_str()]
    );

    // 5. `sort = CreatedAt` (`Desc` -> art, vid, ep)
    let created_desc = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            sort: Some(ItemSortField::CreatedAt),
            order: Some(SortOrder::Desc),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        created_desc.items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![art.id.as_str(), vid.id.as_str(), ep.id.as_str()]
    );
}

#[tokio::test]
async fn archive_batch_protection_and_dry_run_parity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://batch-prot.example.com/rss").unwrap(),
            Some("Batch Prot Pod"),
            None,
        )
        .await
        .unwrap();
    let yt = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC2222222222222222222222",
            )
            .unwrap(),
            Some("Batch Prot YT"),
            None,
        )
        .await
        .unwrap();

    // 1. Eligible plain unread item
    let eligible = seed_feed_item(
        &db,
        &feed.id,
        "Eligible",
        "https://bp.example.com/eligible",
        Some("2026-01-01T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;

    // 2. Self in-progress (0.30)
    let self_prog = seed_feed_item(
        &db,
        &feed.id,
        "Self InProg",
        "https://bp.example.com/self-prog",
        Some("2026-01-02T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    sqlx::query("UPDATE entry_state SET progress = 0.30 WHERE entry_id = ?")
        .bind(&self_prog.id)
        .execute(pool)
        .await
        .unwrap();

    // 3. Self active started log vs superseded started log
    let self_started = seed_feed_item(
        &db,
        &feed.id,
        "Self Started",
        "https://bp.example.com/self-started",
        Some("2026-01-03T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    db.catalog()
        .log_consumption(
            &self_started.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-01-04T10:00:00+00:00")),
        )
        .await
        .unwrap();

    let superseded_started = seed_feed_item(
        &db,
        &feed.id,
        "Superseded Started",
        "https://bp.example.com/sup-started",
        Some("2026-01-03T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    db.catalog()
        .log_consumption(
            &superseded_started.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-01-04T10:00:00+00:00")),
        )
        .await
        .unwrap();
    db.catalog()
        .log_consumption(
            &superseded_started.id,
            ConsumptionStatus::Abandoned,
            None,
            Some(ts("2026-01-05T10:00:00+00:00")),
        )
        .await
        .unwrap();

    // 4. Simulcast sibling in Up Next protects podcast primary
    let pod_sim = seed_feed_item(
        &db,
        &feed.id,
        "Pod Sim",
        "https://bp.example.com/pod-sim",
        Some("2026-01-04T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let yt_sim = seed_feed_item(
        &db,
        &yt.id,
        "YT Sim In Up Next",
        "https://bp.example.com/yt-sim",
        Some("2026-01-04T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &pod_sim.id, &yt_sim.id, "linked").await;
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, position) VALUES (?, ?, 1.0)",
    )
    .bind(UP_NEXT_COLLECTION_ID)
    .bind(&yt_sim.id)
    .execute(pool)
    .await
    .unwrap();

    // 5a. Older rebroadcast (`has_updates = 1`), non-dismissed + in-progress -> PROTECTS newer rebroadcast!
    let orig_nd = seed_feed_item(
        &db,
        &feed.id,
        "Orig NonDismissed Prog",
        "https://bp.example.com/orig-nd",
        Some("2026-01-05T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_nd = seed_feed_item(
        &db,
        &feed.id,
        "Reb Protected By Orig",
        "https://bp.example.com/reb-nd",
        Some("2026-01-15T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_nd.id, &reb_nd.id, true, "linked").await;
    sqlx::query("UPDATE entry_state SET progress = 0.50 WHERE entry_id = ?")
        .bind(&orig_nd.id)
        .execute(pool)
        .await
        .unwrap();

    // 5b. Older rebroadcast (`has_updates = 1`), DISMISSED + in-progress -> does NOT protect newer rebroadcast!
    let orig_dis = seed_feed_item(
        &db,
        &feed.id,
        "Orig Dismissed Prog",
        "https://bp.example.com/orig-dis",
        Some("2026-01-05T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_dis = seed_feed_item(
        &db,
        &feed.id,
        "Reb Not Protected By Dismissed Orig",
        "https://bp.example.com/reb-dis",
        Some("2026-01-15T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_dis.id, &reb_dis.id, true, "linked").await;
    sqlx::query(
        "UPDATE entry_state SET inbox_state = 'dismissed', progress = 0.50 WHERE entry_id = ?",
    )
    .bind(&orig_dis.id)
    .execute(pool)
    .await
    .unwrap();

    // 5c. Older rebroadcast (`has_updates = 1`), DISMISSED + in Audio Up Next -> DOES protect newer rebroadcast!
    let orig_dis_up = seed_feed_item(
        &db,
        &feed.id,
        "Orig Dismissed UpNext",
        "https://bp.example.com/orig-dis-up",
        Some("2026-01-05T12:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_dis_up = seed_feed_item(
        &db,
        &feed.id,
        "Reb Protected By Dismissed Orig In UpNext",
        "https://bp.example.com/reb-dis-up",
        Some("2026-01-15T12:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_dis_up.id, &reb_dis_up.id, true, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&orig_dis_up.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, position) VALUES (?, ?, 2.0)",
    )
    .bind(UP_NEXT_COLLECTION_ID)
    .bind(&orig_dis_up.id)
    .execute(pool)
    .await
    .unwrap();

    // 5d. Older rebroadcast with NO `entry_state` row + active `'started'` log -> DOES protect newer rebroadcast!
    let orig_nostate = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Orig No EntryState Started".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let reb_nostate = seed_feed_item(
        &db,
        &feed.id,
        "Reb Protected By NoState Orig",
        "https://bp.example.com/reb-nostate",
        Some("2026-01-15T13:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_nostate.id, &reb_nostate.id, true, "linked").await;
    db.catalog()
        .log_consumption(
            &orig_nostate.id,
            ConsumptionStatus::Started,
            None,
            Some(ts("2026-01-06T10:00:00+00:00")),
        )
        .await
        .unwrap();

    // 6. Newer rebroadcast (`has_updates = 0` vs `has_updates = 1`) with progress -> protects orig ONLY when has_updates = 0.
    let orig_from_u0 = seed_feed_item(
        &db,
        &feed.id,
        "Orig From U0",
        "https://bp.example.com/orig-u0",
        Some("2026-01-06T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_u0_prog = seed_feed_item(
        &db,
        &feed.id,
        "Reb U0 Prog",
        "https://bp.example.com/reb-u0-prog",
        Some("2026-01-16T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_from_u0.id, &reb_u0_prog.id, false, "linked").await;
    sqlx::query("UPDATE entry_state SET progress = 0.40 WHERE entry_id = ?")
        .bind(&reb_u0_prog.id)
        .execute(pool)
        .await
        .unwrap();

    let orig_from_u1 = seed_feed_item(
        &db,
        &feed.id,
        "Orig From U1",
        "https://bp.example.com/orig-u1",
        Some("2026-01-06T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_u1_prog = seed_feed_item(
        &db,
        &feed.id,
        "Reb U1 Prog",
        "https://bp.example.com/reb-u1-prog",
        Some("2026-01-16T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &orig_from_u1.id, &reb_u1_prog.id, true, "linked").await;
    sqlx::query("UPDATE entry_state SET progress = 0.40 WHERE entry_id = ?")
        .bind(&reb_u1_prog.id)
        .execute(pool)
        .await
        .unwrap();

    // Direct SQL parity across EVERY live `entry_state` row: `_prot_ids` == `IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E`!
    let ctes = GroupStateCteSet::empty().with_batch_protection().render_ctes();
    let legacy_prot = fetch_id_set(
        pool,
        &format!(
            "SELECT e.id FROM entries e LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.merged_into_id IS NULL AND {IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E}"
        ),
    )
    .await;
    let cte_prot = fetch_id_set(
        pool,
        &format!(
            "WITH {ctes}
             SELECT e.id FROM entries e LEFT JOIN entry_state es ON es.entry_id = e.id
             WHERE e.merged_into_id IS NULL AND e.id IN (SELECT id FROM _prot_ids)"
        ),
    )
    .await;
    assert_eq!(
        cte_prot, legacy_prot,
        "_prot_ids must match IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E 100%"
    );
    assert!(cte_prot.contains(&self_prog.id));
    assert!(cte_prot.contains(&self_started.id));
    assert!(!cte_prot.contains(&superseded_started.id));
    assert!(cte_prot.contains(&pod_sim.id));
    assert!(cte_prot.contains(&reb_nd.id));
    assert!(!cte_prot.contains(&reb_dis.id));
    assert!(cte_prot.contains(&reb_dis_up.id));
    assert!(cte_prot.contains(&reb_nostate.id));
    assert!(cte_prot.contains(&orig_from_u0.id));
    assert!(!cte_prot.contains(&orig_from_u1.id));

    // Also verify `CTE_IS_PROTECTED_ES_SQL` matches for all rows in `entry_state`.
    let cte_prot_es = fetch_id_set(
        pool,
        &format!(
            "WITH {ctes}
             SELECT es.entry_id FROM entry_state es
             JOIN entries e ON e.id = es.entry_id
             WHERE e.merged_into_id IS NULL AND {CTE_IS_PROTECTED_ES_SQL}"
        ),
    )
    .await;
    let legacy_prot_es = fetch_id_set(
        pool,
        &format!(
            "SELECT es.entry_id FROM entry_state es
             JOIN entries e ON e.id = es.entry_id
             WHERE e.merged_into_id IS NULL AND {IS_PROTECTED_FROM_BATCH_DISMISS_SQL_E}"
        ),
    )
    .await;
    assert_eq!(cte_prot_es, legacy_prot_es);

    // Dry-run vs live execution parity on `Feed` scope and `AllUnread` scope!
    let dry_feed = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::Feed { feed_id: feed.id.clone() },
            ArchiveBatchOptions { dry_run: true, older_than_days: None },
        )
        .await
        .unwrap();
    let dry_all = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::AllUnread,
            ArchiveBatchOptions { dry_run: true, older_than_days: None },
        )
        .await
        .unwrap();
    // All unread unshadowed items are in `feed` (yt_sim is shadowed by pod_sim in Global Inbox).
    assert_eq!(dry_feed.archived_ids, dry_all.archived_ids);
    assert_eq!(dry_feed.protected_count, dry_all.protected_count);
    let expected_eligible: BTreeSet<String> =
        [eligible.id.clone(), superseded_started.id.clone(), reb_dis.id.clone()]
            .into_iter()
            .collect();
    let actual_eligible: BTreeSet<String> = dry_all.archived_ids.iter().cloned().collect();
    assert_eq!(actual_eligible, expected_eligible);
    assert_eq!(dry_all.protected_count, 8); // self_prog, self_started, pod_sim, reb_nd, reb_dis_up, reb_nostate, reb_u0_prog, reb_u1_prog

    // Verify actual single-query production SQL built by `resolve_unbounded_scope_in_conn` uses
    // BOTH partial indexes (`idx_entry_state_partial_progress` and
    // `idx_consumption_log_status_ts_iso`), streams `idx_entry_state_inbox_sort` in reverse with
    // ZERO `TEMP B-TREE FOR ORDER BY` inside `_eligible`, and omits `entries` completely!
    let prot_plan = db.items().explain_archive_batch_unbounded(None, None).await.unwrap();
    assert!(
        prot_plan.iter().any(|l| l.contains("idx_entry_state_partial_progress")),
        "expected idx_entry_state_partial_progress in production plan: {prot_plan:?}"
    );
    assert!(
        prot_plan.iter().any(|l| l.contains("idx_consumption_log_status_ts_iso")),
        "expected idx_consumption_log_status_ts_iso in production plan: {prot_plan:?}"
    );
    assert!(
        prot_plan.iter().any(|l| l.contains("idx_entry_state_inbox_sort")),
        "expected idx_entry_state_inbox_sort in AllUnread no-cutoff plan: {prot_plan:?}"
    );
    assert!(
        !prot_plan.iter().any(|l| l.contains("SCAN entries") || l.contains("SEARCH e ")),
        "AllUnread no-cutoff batch plan must not join entries: {prot_plan:?}"
    );
    let eligible_idx = prot_plan
        .iter()
        .position(|l| l.contains("MATERIALIZE _eligible"))
        .expect("expected MATERIALIZE _eligible in single-query batch plan");
    let after_eligible = prot_plan[eligible_idx + 1..]
        .iter()
        .position(|l| l.contains("COMPOUND QUERY"))
        .map_or(prot_plan.len(), |rel| eligible_idx + 1 + rel);
    let eligible_slice = &prot_plan[eligible_idx..after_eligible];
    assert!(
        !eligible_slice.iter().any(|l| l.contains("USE TEMP B-TREE FOR ORDER BY")),
        "_eligible must walk idx_entry_state_inbox_sort in reverse with zero TEMP B-TREE sort: {eligible_slice:?}"
    );

    // Live execution matches dry-run exactly!
    let live_all = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::AllUnread,
            ArchiveBatchOptions { dry_run: false, older_than_days: None },
        )
        .await
        .unwrap();
    assert_eq!(live_all, dry_all);
}

#[tokio::test]
async fn archive_batch_older_than_days_and_feed_vs_all_unread_divergence() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let vis_pod = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://div-pod.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Div Pod"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let vis_yt = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC4444444444444444444444",
            )
            .unwrap(),
            CreateFeedParams {
                title: Some("Div YT"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let hidden_rss = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse("https://div-hidden.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Div Hidden RSS"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // Old item (well over 30 days ago) vs brand-new item (now) in `vis_pod`.
    let old_pod = seed_feed_item(
        &db,
        &vis_pod.id,
        "Old Pod",
        "https://div.example.com/old-pod",
        Some("2020-01-01T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let fresh_pod = seed_feed_item(
        &db,
        &vis_pod.id,
        "Fresh Pod",
        "https://div.example.com/fresh-pod",
        None,
        ContentType::Audio,
    )
    .await;
    // Set `fresh_pod` to a far-future timestamp so `older_than_days: Some(7)` never matches it.
    sqlx::query("UPDATE entries SET published_at = '2099-01-01T00:00:00Z' WHERE id = ?")
        .bind(&fresh_pod.id)
        .execute(pool)
        .await
        .unwrap();

    // Unprotected YouTube sibling shadowed by `old_pod` in Global Inbox (`AllUnread`), but
    // directly visible and eligible inside `Feed { feed_id: vis_yt.id }`!
    let shadowed_yt = seed_feed_item(
        &db,
        &vis_yt.id,
        "Shadowed YT",
        "https://div.example.com/shadowed-yt",
        Some("2020-01-01T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &old_pod.id, &shadowed_yt.id, "linked").await;

    // Hidden feed item: eligible in `Feed { feed_id: hidden_rss.id }`, excluded from `AllUnread`.
    let hidden_item = seed_feed_item(
        &db,
        &hidden_rss.id,
        "Hidden Feed Old Article",
        "https://div.example.com/hidden-old",
        Some("2020-01-02T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;

    // 1. `AllUnread` with `older_than_days: Some(7)`: ONLY `old_pod` (excludes `fresh_pod` by
    //    cutoff, `shadowed_yt` by Global Inbox simulcast shadowing, and `hidden_item` by `show_in_inbox = 0`).
    let all_older = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::AllUnread,
            ArchiveBatchOptions { dry_run: true, older_than_days: Some(7) },
        )
        .await
        .unwrap();
    assert_eq!(all_older.archived_ids, vec![old_pod.id.clone()]);
    assert_eq!(all_older.protected_count, 0);

    // 2. `Feed { feed_id: vis_yt.id }` includes the un-protected shadowed sibling!
    let yt_feed_dry = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::Feed { feed_id: vis_yt.id.clone() },
            ArchiveBatchOptions { dry_run: true, older_than_days: Some(7) },
        )
        .await
        .unwrap();
    assert_eq!(yt_feed_dry.archived_ids, vec![shadowed_yt.id.clone()]);

    // 3. `Feed { feed_id: hidden_rss.id }` includes the hidden feed's item!
    let hidden_feed_dry = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::Feed { feed_id: hidden_rss.id.clone() },
            ArchiveBatchOptions { dry_run: true, older_than_days: Some(7) },
        )
        .await
        .unwrap();
    assert_eq!(hidden_feed_dry.archived_ids, vec![hidden_item.id.clone()]);

    // 4. Verify `EXPLAIN QUERY PLAN` for `Feed` scope drives from `collection_entries` PK!
    let feed_plan = db
        .items()
        .explain_archive_batch_unbounded(Some(&vis_pod.id), Some(ts("2025-01-01T00:00:00+00:00")))
        .await
        .unwrap();
    assert!(
        feed_plan.iter().any(|l| l.contains("SEARCH ce USING")),
        "Feed scope must drive from collection_entries PK: {feed_plan:?}"
    );
}

#[tokio::test]
async fn unified_queue_recent_entries_and_count_match_list_collections() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    // All legacy want aliases collapse to the single canonical Queue collection.
    let wtr = db.catalog().get_or_create_want_collection("read").await.unwrap();
    assert_eq!(wtr.id, WANT_TO_READ_COLLECTION_ID);
    let want_movies = db.catalog().get_or_create_want_collection("movies").await.unwrap();
    let want_books = db.catalog().get_or_create_want_collection("books").await.unwrap();
    assert_eq!(want_movies.id, WANT_TO_READ_COLLECTION_ID);
    assert_eq!(want_books.id, WANT_TO_READ_COLLECTION_ID);
    let normal_list = db
        .catalog()
        .create_manual_collection("Favorites 2026", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let _feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://want-test.example.com/rss").unwrap(),
            None,
            None,
        )
        .await
        .unwrap();

    let a1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Essay 1".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let a2 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Essay 2 (will merge)".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let m1 = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Movie 1".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();

    db.catalog().add_collection_entry(&wtr.id, &a1.id, None).await.unwrap();
    db.catalog().add_collection_entry(&wtr.id, &a2.id, None).await.unwrap();
    db.catalog().add_collection_entry(&want_movies.id, &m1.id, None).await.unwrap();
    db.catalog().add_collection_entry(&normal_list.id, &m1.id, None).await.unwrap();

    // Mark `a2` as merged into `a1` so we verify merged members are excluded!
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&a1.id)
        .bind(&a2.id)
        .execute(pool)
        .await
        .unwrap();

    let want_cols: Vec<_> = db
        .catalog()
        .list_collections(true, false)
        .await
        .unwrap()
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want)
        .collect();
    assert_eq!(want_cols.len(), 1);
    assert_eq!(want_cols[0].id, WANT_TO_READ_COLLECTION_ID);
    assert_eq!(want_cols[0].member_count, 2);

    let (recent, total) = db.catalog().list_recent_queue_entries(10).await.unwrap();
    assert_eq!(total, want_cols[0].member_count);
    let ids: Vec<&str> = recent.iter().map(|(e, _)| e.id.as_str()).collect();
    assert_eq!(ids.len(), 2);
    assert!(ids.contains(&a1.id.as_str()));
    assert!(ids.contains(&m1.id.as_str()));
    assert!(!ids.contains(&a2.id.as_str()));
}

#[tokio::test]
async fn collection_generators_stats_parity_enabled_and_all() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let gen_enabled = db
        .catalog()
        .create_manual_collection("Enabled Gen", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let gen_disabled = db
        .catalog()
        .create_manual_collection("Disabled Gen", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let gen_empty = db
        .catalog()
        .create_manual_collection("Empty Gen", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let noise_list = db
        .catalog()
        .create_manual_collection("Non-Generator Noise", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    let mut entries = Vec::new();
    for idx in 0..6 {
        let e = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Movie),
                title: format!("Film {idx}"),
                ..Default::default()
            })
            .await
            .unwrap();
        entries.push(e);
    }

    // Enabled Gen: 4 members (1 unconsumed, 1 consumed, 1 abandoned, 1 merged -> total_pool=3, consumed=1, abandoned=1, remaining=1)
    for e in &entries[0..4] {
        db.catalog().add_collection_entry(&gen_enabled.id, &e.id, None).await.unwrap();
    }
    db.catalog()
        .log_consumption(&entries[1].id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&entries[2].id, ConsumptionStatus::Abandoned, None, None)
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&entries[0].id)
        .bind(&entries[3].id)
        .execute(pool)
        .await
        .unwrap();

    // Disabled Gen: 2 members (1 consumed, 1 remaining)
    db.catalog().add_collection_entry(&gen_disabled.id, &entries[4].id, None).await.unwrap();
    db.catalog().add_collection_entry(&gen_disabled.id, &entries[5].id, None).await.unwrap();
    db.catalog()
        .log_consumption(&entries[4].id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    // Noise list has entries too (must not affect generator counts)
    db.catalog().add_collection_entry(&noise_list.id, &entries[0].id, None).await.unwrap();

    db.catalog().set_collection_generator_enabled(&gen_enabled.id, true).await.unwrap();
    db.catalog().set_collection_generator_enabled(&gen_disabled.id, false).await.unwrap();
    db.catalog().set_collection_generator_enabled(&gen_empty.id, true).await.unwrap();

    // Regression test:
    // Point `gen_enabled.current_entry_id` at the dead merged tombstone `entries[3]` (merged
    // into `entries[0]`) and verify `list_collection_generators` resolves to canonical `entries[0]`.
    sqlx::query("UPDATE collection_generators SET current_entry_id = ? WHERE collection_id = ?")
        .bind(&entries[3].id)
        .bind(&gen_enabled.id)
        .execute(pool)
        .await
        .unwrap();

    let enabled_only = db.catalog().list_collection_generators(true).await.unwrap();
    assert_eq!(enabled_only.len(), 2);
    for g in &enabled_only {
        let single = db.catalog().get_collection_generator(&g.collection_id).await.unwrap();
        assert_eq!(g.total_pool, single.total_pool);
        assert_eq!(g.consumed_count, single.consumed_count);
        assert_eq!(g.abandoned_count, single.abandoned_count);
        assert_eq!(g.remaining_count, single.remaining_count);
        assert_eq!(
            g.current_entry.as_ref().map(|e| e.id.as_str()),
            single.current_entry.as_ref().map(|e| e.id.as_str())
        );
    }
    let e_gen = enabled_only.iter().find(|g| g.collection_id == gen_enabled.id).unwrap();
    assert_eq!(
        e_gen.current_entry.as_ref().map(|e| e.id.as_str()),
        Some(entries[0].id.as_str()),
        "merged current_entry_id must redirect to canonical entry, not return dead tombstone"
    );
    assert_eq!(
        (e_gen.total_pool, e_gen.consumed_count, e_gen.abandoned_count, e_gen.remaining_count),
        (3, 1, 1, 1)
    );
    let empty_gen = enabled_only.iter().find(|g| g.collection_id == gen_empty.id).unwrap();
    assert_eq!(
        (
            empty_gen.total_pool,
            empty_gen.consumed_count,
            empty_gen.abandoned_count,
            empty_gen.remaining_count
        ),
        (0, 0, 0, 0)
    );

    let all_gens = db.catalog().list_collection_generators(false).await.unwrap();
    assert_eq!(all_gens.len(), 3);
    let d_gen = all_gens.iter().find(|g| g.collection_id == gen_disabled.id).unwrap();
    assert_eq!(
        (d_gen.total_pool, d_gen.consumed_count, d_gen.abandoned_count, d_gen.remaining_count),
        (2, 1, 0, 1)
    );
}

#[tokio::test]
async fn migration_043_upgraded_db_backfill_and_fk_integrity() {
    // Apply migrations 001..=042 to a fresh SQLite DB, seed pre-existing rows, then apply 043
    // and confirm exact `sort_ts` backfill, zero spurious `sync_seq` bumps, index presence,
    // covering `_merged` plan, and `PRAGMA foreign_key_check`.
    let pool =
        SqlitePoolOptions::new().max_connections(1).connect("sqlite::memory:").await.unwrap();
    sqlx::query("PRAGMA foreign_keys = ON").execute(&pool).await.unwrap();

    let mut migrator = sqlx::migrate!("./migrations");
    let mig_043 = migrator
        .migrations
        .iter()
        .find(|m| m.version == 43)
        .expect("migration 043 must exist")
        .clone();
    let pre_043: Vec<_> = migrator.migrations.iter().filter(|m| m.version < 43).cloned().collect();
    migrator.migrations = std::borrow::Cow::Owned(pre_043);
    migrator.run(&pool).await.unwrap();

    // Seed pre-043 entries + entry_state (with published_at, without published_at, and merged).
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES
           ('e-pub', 'article', 'With Published', '2026-04-01T12:00:00+00:00', '2026-04-02T00:00:00+00:00', '2026-04-02T00:00:00+00:00'),
           ('e-nopub', 'article', 'No Published', NULL, '2026-04-03T00:00:00+00:00', '2026-04-03T00:00:00+00:00'),
           ('e-merged', 'article', 'Merged Entry', NULL, '2026-04-04T00:00:00+00:00', '2026-04-04T00:00:00+00:00')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = 'e-pub' WHERE id = 'e-merged'")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO entry_state (entry_id, inbox_state, progress)
         VALUES ('e-pub', 'unread', 0.25), ('e-nopub', 'unread', 0.0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    let seq_before_043: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(&pool)
        .await
        .unwrap();

    // Apply migration 043 now.
    assert_eq!(mig_043.version, 43);
    sqlx::migrate!("./migrations").run(&pool).await.unwrap();

    verify_foreign_key_integrity(&pool).await.unwrap();

    let seq_after_043: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(
        seq_after_043, seq_before_043,
        "migration 043 sort_ts backfill must NOT bump sync_clock.current_seq"
    );

    let pub_sort_ts: String =
        sqlx::query_scalar("SELECT sort_ts FROM entry_state WHERE entry_id = 'e-pub'")
            .fetch_one(&pool)
            .await
            .unwrap();
    let nopub_sort_ts: String =
        sqlx::query_scalar("SELECT sort_ts FROM entry_state WHERE entry_id = 'e-nopub'")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(pub_sort_ts, "2026-04-01T12:00:00+00:00");
    assert_eq!(nopub_sort_ts, "2026-04-03T00:00:00+00:00");

    // Verify old `idx_entries_merged_into` is dropped and all 3 new indexes exist.
    let old_idx: Option<String> = sqlx::query_scalar(
        "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'idx_entries_merged_into'",
    )
    .fetch_optional(&pool)
    .await
    .unwrap();
    assert!(old_idx.is_none());
    for idx_name in [
        "idx_entry_state_partial_progress",
        "idx_entries_merged_into_id",
        "idx_entry_state_inbox_sort",
    ] {
        let exists: Option<String> =
            sqlx::query_scalar("SELECT name FROM sqlite_master WHERE type = 'index' AND name = ?")
                .bind(idx_name)
                .fetch_optional(&pool)
                .await
                .unwrap();
        assert!(exists.is_some(), "missing index {idx_name}");
    }

    // Confirm `_merged` uses COVERING INDEX `idx_entries_merged_into_id` (zero heap lookups!).
    let merged_plan =
        explain_plan_lines(&pool, "SELECT id FROM entries WHERE merged_into_id IS NOT NULL").await;
    assert!(
        merged_plan.iter().any(|l| l.contains("COVERING INDEX idx_entries_merged_into_id")),
        "expected covering index idx_entries_merged_into_id in plan: {merged_plan:?}"
    );
}

#[tokio::test]
async fn feed_select_all_streams_group_by_without_temp_btree_and_preserves_ec_only_live_parity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse("https://stream-group.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Streaming Group Blog"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let empty_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://empty-stream.example.com/rss").unwrap(),
            Some("Empty Stream Blog"),
            None,
        )
        .await
        .unwrap();

    // 1. Standard unread feed item (with `entry_state`).
    let unread = seed_feed_item(
        &db,
        &feed.id,
        "Unread Story",
        "https://stream-group.example.com/1",
        Some("2026-05-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    assert_eq!(unread.title, "Unread Story");

    // 2. `entry_content`-only live feed item (NO `entry_state` row!) — must be counted in
    //    `entry_count` and `latest_entry_at` (and `consumed_count` when logged), NOT `unread_count`.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES ('ec-only-feed-item', 'article', 'Content Only Feed Item', '2026-05-05T12:00:00+00:00', '2026-05-05T12:00:00+00:00', '2026-05-05T12:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'ec-only-feed-item')",
    )
    .bind(&feed.id)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('ec-only-feed-item', '<p>Saved body without entry_state</p>', 'article')",
    )
    .execute(pool)
    .await
    .unwrap();

    // 3. `want:read`-only live feed item (NO `entry_state`, NO `entry_content`, reader kind in want).
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES ('want-only-feed-item', 'paper', 'Want Only Paper', '2026-05-02T10:00:00+00:00', '2026-05-02T10:00:00+00:00', '2026-05-02T10:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'want-only-feed-item')")
        .bind(&feed.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'want-only-feed-item')",
    )
    .bind(WANT_TO_READ_COLLECTION_ID)
    .execute(pool)
    .await
    .unwrap();

    // 4. Non-live catalog movie attached to feed (no `entry_state`, no `entry_content`, non-reader kind)
    //    must be excluded from `entry_count`.
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES ('dead-movie-item', 'movie', 'Non-Live Movie', '2026-05-09T10:00:00+00:00', '2026-05-09T10:00:00+00:00', '2026-05-09T10:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'dead-movie-item')",
    )
    .bind(&feed.id)
    .execute(pool)
    .await
    .unwrap();

    // Log consumption on the `entry_content`-only item and verify parity across `list`, `get`, `search`.
    db.catalog()
        .log_consumption("ec-only-feed-item", ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    let all_feeds = db.feeds().list().await.unwrap();
    assert_eq!(all_feeds.len(), 2);
    let listed_main = all_feeds.iter().find(|f| f.id == feed.id).unwrap();
    let single_main = db.feeds().get(&feed.id).await.unwrap().unwrap();
    let searched = db.feeds().search("Streaming Group", 5).await.unwrap();
    assert_eq!(searched.len(), 1);

    for candidate in [listed_main, &single_main, &searched[0]] {
        assert_eq!(candidate.entry_count, 3, "expected unread + ec-only + want-only = 3");
        assert_eq!(candidate.unread_count, 1);
        assert_eq!(candidate.consumed_count, 1);
        assert_eq!(candidate.latest_entry_at, Some(ts("2026-05-05T12:00:00+00:00")));
    }
    let listed_empty = all_feeds.iter().find(|f| f.id == empty_feed.id).unwrap();
    assert_eq!(
        (
            listed_empty.entry_count,
            listed_empty.unread_count,
            listed_empty.consumed_count,
            listed_empty.latest_entry_at,
        ),
        (0, 0, 0, None)
    );

    // Verify EXPLAIN QUERY PLAN for production `FEED_SELECT_ALL_SQL` both before and after ANALYZE:
    // - ZERO `USE TEMP B-TREE FOR GROUP BY`
    // - Streaming `GROUP BY` via `feed_sources` covering index + `collection_entries` PK
    // - NO `LEFT-JOIN` against `entry_content` (short-circuited correlated EXISTS only)
    for stage in ["pre-analyze", "post-analyze"] {
        if stage == "post-analyze" {
            sqlx::query("ANALYZE").execute(pool).await.unwrap();
        }
        let plan = db.feeds().explain_list().await.unwrap();
        assert!(
            !plan.iter().any(|l| l.contains("USE TEMP B-TREE FOR GROUP BY")),
            "FEED_SELECT_ALL_SQL ({stage}) must stream GROUP BY with zero temp B-tree: {plan:?}"
        );
        assert!(
            plan.iter().any(|l| l.contains("SCAN fs_s USING COVERING INDEX")),
            "FEED_SELECT_ALL_SQL ({stage}) should drive from fs_s PK covering index: {plan:?}"
        );
        assert!(
            plan.iter().any(|l| l.contains("SEARCH ce USING PRIMARY KEY (collection_id=?)")),
            "FEED_SELECT_ALL_SQL ({stage}) should probe ce by PK collection_id: {plan:?}"
        );
        assert!(
            !plan.iter().any(|l| l.contains("entry_content") && l.contains("LEFT-JOIN")),
            "FEED_SELECT_ALL_SQL ({stage}) must not LEFT JOIN entry_content: {plan:?}"
        );
        assert!(
            !plan.iter().any(|l| l.contains("SEARCH i USING PRIMARY KEY")),
            "FEED_SELECT_ALL_SQL ({stage}) must not unconditionally join entries inside stats: {plan:?}"
        );
        let stats_cl_probes = plan.iter().filter(|l| l.contains("cl_gc")).count();
        assert_eq!(
            stats_cl_probes, 1,
            "FEED_SELECT_ALL_SQL ({stage}) must probe consumption_log (cl_gc) exactly once per row: {plan:?}"
        );
    }
}

#[tokio::test]
async fn migration_044_preserves_sync_clock_counters_and_installs_read_cache_triggers() {
    let pool =
        SqlitePoolOptions::new().max_connections(1).connect("sqlite::memory:").await.unwrap();
    sqlx::query("PRAGMA foreign_keys = ON").execute(&pool).await.unwrap();

    let mut migrator = sqlx::migrate!("./migrations");
    let pre_044: Vec<_> = migrator.migrations.iter().filter(|m| m.version < 44).cloned().collect();
    migrator.migrations = std::borrow::Cow::Owned(pre_044);
    migrator.run(&pool).await.unwrap();

    sqlx::query(
        "INSERT INTO entries (id, kind, title) VALUES ('e-pre-44', 'article', 'Before 44')",
    )
    .execute(&pool)
    .await
    .unwrap();
    let before: (i64, i64, i64, String) = sqlx::query_as(
        "SELECT restore_epoch, current_seq, memberships_version, last_hlc FROM sync_clock WHERE id = 1",
    )
    .fetch_one(&pool)
    .await
    .unwrap();

    sqlx::migrate!("./migrations").run(&pool).await.unwrap();
    verify_foreign_key_integrity(&pool).await.unwrap();

    let after: (i64, i64, i64, String, i64) = sqlx::query_as(
        "SELECT restore_epoch, current_seq, memberships_version, last_hlc, read_cache_version
         FROM sync_clock
         WHERE id = 1",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!((after.0, after.1, after.2, after.3), before);
    assert_eq!(after.4, 0);

    for trigger_name in [
        "entry_state_read_cache_ad",
        "entry_state_pk_read_cache_au",
        "entry_content_pk_read_cache_au",
        "collection_entries_read_cache_ad",
        "consumption_log_read_cache_ad",
        "entry_links_read_cache_ad",
        "entry_links_pk_read_cache_au",
        "rebroadcast_links_read_cache_ad",
        "rebroadcast_links_pk_read_cache_au",
        "collection_specs_read_cache_ai",
        "collection_specs_read_cache_ad",
        "entries_created_at_read_cache_au",
    ] {
        let found: Option<String> = sqlx::query_scalar(
            "SELECT name FROM sqlite_master WHERE type = 'trigger' AND name = ?",
        )
        .bind(trigger_name)
        .fetch_optional(&pool)
        .await
        .unwrap();
        assert!(found.is_some(), "missing migration 044 trigger {trigger_name}");
    }
}

#[tokio::test]
async fn global_inbox_unread_correlated_early_page_matches_deep_cte_and_skips_cte_materialization()
{
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Early page (page 1, per_page 50) uses fused correlated predicates without materializing
    // `_prop_d` / `_prop_c` / `_reb_sh` / `_sim_sh`.
    let early_plan = db
        .items()
        .explain_list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            page: Some(1),
            per_page: Some(50),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(
        early_plan.iter().any(|l| l.contains("idx_entry_state_inbox_sort")),
        "early page must stream from idx_entry_state_inbox_sort: {early_plan:?}"
    );
    assert!(
        !early_plan.iter().any(|l| l.contains("MATERIALIZE _prop_d")
            || l.contains("MATERIALIZE _prop_c")
            || l.contains("MATERIALIZE _reb_sh")
            || l.contains("MATERIALIZE _sim_sh")),
        "early page must not materialize link-graph CTEs: {early_plan:?}"
    );

    // Deep page (page 15, per_page 50 -> offset 700 > 500) falls back to materialized CTEs.
    let deep_plan = db
        .items()
        .explain_list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            page: Some(15),
            per_page: Some(50),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(
        deep_plan.iter().any(|l| l.contains("MATERIALIZE _prop_d")),
        "deep page should fall back to GLOBAL_INBOX_UNREAD_CTES: {deep_plan:?}"
    );

    // Format filters (`content_type`, `has_audio`, `podcast_only`) also stay on the correlated
    // early-page driver when `window_end <= 500`, skipping all link-graph CTE materializations!
    for fmt_filter in [
        ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            content_type: Some(ContentType::Article),
            per_page: Some(50),
            ..Default::default()
        },
        ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            has_audio: Some(true),
            per_page: Some(50),
            ..Default::default()
        },
        ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            podcast_only: Some(true),
            per_page: Some(50),
            ..Default::default()
        },
    ] {
        let plan = db.items().explain_list_filtered_page(&fmt_filter).await.unwrap();
        assert!(
            plan.iter().any(|l| l.contains("idx_entry_state_inbox_sort")),
            "format-filtered early page must stream idx_entry_state_inbox_sort ({fmt_filter:?}): {plan:?}"
        );
        assert!(
            !plan.iter().any(|l| l.contains("MATERIALIZE _prop_d")
                || l.contains("MATERIALIZE _prop_c")
                || l.contains("MATERIALIZE _reb_sh")
                || l.contains("MATERIALIZE _sim_sh")),
            "format-filtered early page must not materialize link-graph CTEs ({fmt_filter:?}): {plan:?}"
        );
    }
}

#[tokio::test]
async fn migration_045_link_covering_indexes_eliminate_automatic_indexes() {
    let pool =
        SqlitePoolOptions::new().max_connections(1).connect("sqlite::memory:").await.unwrap();
    sqlx::query("PRAGMA foreign_keys = ON").execute(&pool).await.unwrap();

    let mut migrator = sqlx::migrate!("./migrations");
    let pre_045: Vec<_> = migrator.migrations.iter().filter(|m| m.version < 45).cloned().collect();
    migrator.migrations = std::borrow::Cow::Owned(pre_045);
    migrator.run(&pool).await.unwrap();

    // Seed entries + active & rejected links before migration 045.
    sqlx::query(
        "INSERT INTO entries (id, kind, title)
         VALUES ('l-a', 'podcast_episode', 'A'),
                ('l-b', 'video', 'B'),
                ('l-c', 'podcast_episode', 'C')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin)
         VALUES ('l-a', 'l-b', 'linked', 'manual')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO rebroadcast_links (original_entry_id, rebroadcast_entry_id, status, origin, has_updates)
         VALUES ('l-a', 'l-c', 'linked', 'manual', 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    sqlx::migrate!("./migrations").run(&pool).await.unwrap();
    verify_foreign_key_integrity(&pool).await.unwrap();
    sqlx::query("ANALYZE").execute(&pool).await.unwrap();

    for expected_idx in [
        "idx_entry_links_linked_cover",
        "idx_entry_links_b_linked_cover",
        "idx_rebroadcast_links_linked_cover",
        "idx_rebroadcast_links_reb_linked_cover",
        "idx_entry_state_entry_inbox_sort",
        "idx_feed_sources_inbox_cover",
    ] {
        let found: Option<String> =
            sqlx::query_scalar("SELECT name FROM sqlite_master WHERE type = 'index' AND name = ?")
                .bind(expected_idx)
                .fetch_optional(&pool)
                .await
                .unwrap();
        assert!(found.is_some(), "missing covering index {expected_idx}");
    }
    for dropped_idx in [
        "idx_entry_links_a_linked",
        "idx_entry_links_b_linked",
        "idx_rebroadcast_links_orig_linked",
        "idx_rebroadcast_links_reb_linked",
        "idx_rebroadcast_links_reb_no_updates",
    ] {
        let found: Option<String> =
            sqlx::query_scalar("SELECT name FROM sqlite_master WHERE type = 'index' AND name = ?")
                .bind(dropped_idx)
                .fetch_optional(&pool)
                .await
                .unwrap();
        assert!(found.is_none(), "expected subsumed narrow index {dropped_idx} to be dropped");
    }

    // Confirm `_sim_live` and `_reb_raw` scans are index-only with ZERO automatic covering index,
    // and that all 4 directional correlated probes hit their respective covering partial indexes.
    let sim_plan = explain_plan_lines(
        &pool,
        "SELECT el.entry_a_id, el.entry_b_id FROM entry_links el WHERE el.status = 'linked'",
    )
    .await;
    assert!(
        sim_plan.iter().any(|l| l.contains("COVERING INDEX idx_entry_links_linked_cover")
            || l.contains("COVERING INDEX idx_entry_links_b_linked_cover")),
        "expected covering partial index for _sim_live: {sim_plan:?}"
    );
    assert!(
        !sim_plan.iter().any(|l| l.contains("AUTOMATIC")),
        "_sim_live must not build an AUTOMATIC index: {sim_plan:?}"
    );

    let sim_forward_plan = explain_plan_lines(
        &pool,
        "SELECT el.entry_b_id FROM entry_links el WHERE el.entry_a_id = 'l-a' AND el.status = 'linked'",
    )
    .await;
    assert!(
        sim_forward_plan.iter().any(|l| l.contains("COVERING INDEX idx_entry_links_linked_cover")),
        "expected idx_entry_links_linked_cover for entry_a_id lookup: {sim_forward_plan:?}"
    );

    let sim_reverse_plan = explain_plan_lines(
        &pool,
        "SELECT el.entry_a_id FROM entry_links el WHERE el.entry_b_id = 'l-b' AND el.status = 'linked'",
    )
    .await;
    assert!(
        sim_reverse_plan
            .iter()
            .any(|l| l.contains("COVERING INDEX idx_entry_links_b_linked_cover")),
        "expected idx_entry_links_b_linked_cover for entry_b_id lookup: {sim_reverse_plan:?}"
    );

    let reb_plan = explain_plan_lines(
        &pool,
        "SELECT rl.original_entry_id, rl.rebroadcast_entry_id, rl.has_updates
         FROM rebroadcast_links rl WHERE rl.status = 'linked'",
    )
    .await;
    assert!(
        reb_plan.iter().any(|l| l.contains("COVERING INDEX idx_rebroadcast_links_linked_cover")
            || l.contains("COVERING INDEX idx_rebroadcast_links_reb_linked_cover")),
        "expected covering partial index for _reb_raw: {reb_plan:?}"
    );
    assert!(
        !reb_plan.iter().any(|l| l.contains("AUTOMATIC")),
        "_reb_raw must not build an AUTOMATIC index: {reb_plan:?}"
    );

    let reb_orig_plan = explain_plan_lines(
        &pool,
        "SELECT rl.rebroadcast_entry_id, rl.has_updates
         FROM rebroadcast_links rl WHERE rl.original_entry_id = 'l-a' AND rl.status = 'linked'",
    )
    .await;
    assert!(
        reb_orig_plan
            .iter()
            .any(|l| l.contains("COVERING INDEX idx_rebroadcast_links_linked_cover")),
        "expected idx_rebroadcast_links_linked_cover for original_entry_id lookup: {reb_orig_plan:?}"
    );

    let reb_rev_plan = explain_plan_lines(
        &pool,
        "SELECT rl.original_entry_id
         FROM rebroadcast_links rl
         WHERE rl.rebroadcast_entry_id = 'l-c' AND rl.status = 'linked' AND rl.has_updates = 0",
    )
    .await;
    assert!(
        reb_rev_plan
            .iter()
            .any(|l| l.contains("COVERING INDEX idx_rebroadcast_links_reb_linked_cover")),
        "expected idx_rebroadcast_links_reb_linked_cover for rebroadcast_entry_id lookup: {reb_rev_plan:?}"
    );
}

#[tokio::test]
async fn specialized_page_drivers_match_entries_scan_reference_and_explain_plans() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let pod_vis = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://drv-pod-vis.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Driver Visible Pod"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let pod_hidden = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://drv-pod-hid.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Driver Hidden Pod"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let yt_vis = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC5555555555555555555555",
            )
            .unwrap(),
            CreateFeedParams {
                title: Some("Driver Visible YT"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let rss_vis = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse("https://drv-rss.example.com/rss").unwrap(),
            CreateFeedParams {
                title: Some("Driver Visible RSS"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // 1. Plain unread articles & episodes with distinct + tied timestamps
    let art_new = seed_feed_item(
        &db,
        &rss_vis.id,
        "The Alpha Essay",
        "https://drv-rss.example.com/1",
        Some("2026-06-10T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let art_tie_a = seed_feed_item(
        &db,
        &rss_vis.id,
        "Beta Tied A",
        "https://drv-rss.example.com/2",
        Some("2026-06-08T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let art_tie_b = seed_feed_item(
        &db,
        &rss_vis.id,
        "Gamma Tied B",
        "https://drv-rss.example.com/3",
        Some("2026-06-08T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    // Directly dismissed + consumed dismissed items on tied timestamp to test Archived vs Dismissed!
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&art_tie_a.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&art_tie_b.id)
        .execute(pool)
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&art_tie_b.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    // 2. Propagated-dismissed UNREAD item on the EXACT same tied timestamp as `art_tie_a` (tests
    //    Arm 1 + Arm 2 merge-sort tie-breaking in `GlobalInboxArchived` & `Dismissed`!).
    let prop_dis_unread_pod = seed_feed_item(
        &db,
        &pod_vis.id,
        "Propagated Dismissed Unread Pod",
        "https://drv-pod-vis.example.com/prop-dis",
        Some("2026-06-08T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let prop_dis_leaf_yt = seed_feed_item(
        &db,
        &yt_vis.id,
        "Propagated Dismissed Leaf YT",
        "https://drv-yt.example.com/prop-dis-leaf",
        Some("2026-06-07T10:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &prop_dis_unread_pod.id, &prop_dis_leaf_yt.id, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&prop_dis_leaf_yt.id)
        .execute(pool)
        .await
        .unwrap();

    // 3. 2-hop `sim -> reb -> sim` dismissed chain where outer pod stays raw `unread`!
    let chain_pod_orig = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-Hop Chain Pod Orig",
        "https://drv-pod-vis.example.com/chain-orig",
        Some("2026-06-06T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let chain_pod_reb = seed_feed_item(
        &db,
        &pod_vis.id,
        "2-Hop Chain Pod Reb",
        "https://drv-pod-vis.example.com/chain-reb",
        Some("2026-06-09T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let chain_yt_reb = seed_feed_item(
        &db,
        &yt_vis.id,
        "2-Hop Chain YT Reb Dismissed",
        "https://drv-yt.example.com/chain-yt-reb",
        Some("2026-06-09T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_reb_link(&db, &chain_pod_orig.id, &chain_pod_reb.id, true, "linked").await;
    insert_sim_link(&db, &chain_pod_reb.id, &chain_yt_reb.id, "linked").await;
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&chain_yt_reb.id)
        .execute(pool)
        .await
        .unwrap();

    // 4. Same-feed rebroadcast shadowing (`unread` newer shadows `unread` older) vs cross-feed
    //    simulcast shadowing (hidden pod shadows visible YT in Global Inbox, NOT in YT FeedScoped!).
    let reb_orig = seed_feed_item(
        &db,
        &pod_vis.id,
        "Reb Orig Unread",
        "https://drv-pod-vis.example.com/reb-orig",
        Some("2026-06-01T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let reb_newer = seed_feed_item(
        &db,
        &pod_vis.id,
        "Reb Newer Unread",
        "https://drv-pod-vis.example.com/reb-newer",
        Some("2026-06-11T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_reb_link(&db, &reb_orig.id, &reb_newer.id, true, "linked").await;

    let hid_pod_ep = seed_feed_item(
        &db,
        &pod_hidden.id,
        "Hidden Pod Primary",
        "https://drv-pod-hid.example.com/ep1",
        Some("2026-06-12T10:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    let vis_yt_shadowed = seed_feed_item(
        &db,
        &yt_vis.id,
        "Visible YT Shadowed By Hidden Pod",
        "https://drv-yt.example.com/shadowed",
        Some("2026-06-12T11:00:00+00:00"),
        ContentType::Video,
    )
    .await;
    insert_sim_link(&db, &hid_pod_ep.id, &vis_yt_shadowed.id, "linked").await;

    // 5. Simulcast link giving an article linked audio (tests `GlobalInboxUnreadCorrelated`
    //    with `has_audio = true`, `podcast_only = true`, and `content_type = Article`!).
    let art_with_pod = seed_feed_item(
        &db,
        &rss_vis.id,
        "Article With Linked Pod",
        "https://drv-rss.example.com/with-pod",
        Some("2026-06-13T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let pod_with_art = seed_feed_item(
        &db,
        &pod_vis.id,
        "Pod With Linked Article",
        "https://drv-pod-vis.example.com/with-art",
        Some("2026-06-13T11:00:00+00:00"),
        ContentType::Audio,
    )
    .await;
    insert_sim_link(&db, &art_with_pod.id, &pod_with_art.id, "linked").await;

    // 6. Merged intermediate + manual read-non-want archived item + WTR re-read item + `ec`-only
    //    feed item (no `entry_state` row!) for `TagScoped` & non-inbox `FeedScoped`.
    let merged_src = seed_feed_item(
        &db,
        &rss_vis.id,
        "Merged Source",
        "https://drv-rss.example.com/merged-src",
        Some("2026-06-14T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&art_new.id)
        .bind(&merged_src.id)
        .execute(pool)
        .await
        .unwrap();

    let (read_non_want, _) = db
        .items()
        .save_manual_with_tags(
            &Url::parse("https://manual.example.com/read-non-want").unwrap(),
            "Read Non-Want Archived",
            &[],
        )
        .await
        .unwrap();
    db.items()
        .update_with_source(
            &read_non_want.id,
            Some(ItemStatus::Archived),
            None,
            Some(1.0),
            ReadAtPatch::MarkRead(ts("2026-06-05T10:00:00+00:00")),
            None,
        )
        .await
        .unwrap();

    let (wtr_reread, _) = db
        .items()
        .save_manual_with_tags(
            &Url::parse("https://manual.example.com/wtr-reread").unwrap(),
            "WTR Re-read Unread",
            &[],
        )
        .await
        .unwrap();
    db.items()
        .update_with_source(
            &wtr_reread.id,
            Some(ItemStatus::Archived),
            None,
            Some(1.0),
            ReadAtPatch::MarkRead(ts("2026-06-05T12:00:00+00:00")),
            None,
        )
        .await
        .unwrap();
    db.catalog()
        .add_collection_entry(WANT_TO_READ_COLLECTION_ID, &wtr_reread.id, None)
        .await
        .unwrap();

    // `ec`-only feed item (no `entry_state` row) attached to `rss_vis`
    sqlx::query(
        "INSERT INTO entries (id, kind, title, published_at, created_at, updated_at)
         VALUES ('drv-ec-only', 'article', 'EC Only In Feed', '2026-06-04T10:00:00+00:00', '2026-06-04T10:00:00+00:00', '2026-06-04T10:00:00+00:00')",
    )
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id) VALUES (?, 'drv-ec-only')",
    )
    .bind(&rss_vis.id)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES ('drv-ec-only', '<p>EC only</p>', 'article')",
    )
    .execute(pool)
    .await
    .unwrap();

    // Attach a broad mix of items to a test tag
    let tag = db.tags().add_named_to_item(&art_new.id, "driver-parity-tag").await.unwrap();
    for id in [
        art_tie_a.id.as_str(),
        art_tie_b.id.as_str(),
        prop_dis_unread_pod.id.as_str(),
        chain_pod_orig.id.as_str(),
        chain_pod_reb.id.as_str(),
        reb_orig.id.as_str(),
        reb_newer.id.as_str(),
        hid_pod_ep.id.as_str(),
        vis_yt_shadowed.id.as_str(),
        art_with_pod.id.as_str(),
        pod_with_art.id.as_str(),
        merged_src.id.as_str(),
        read_non_want.id.as_str(),
        wtr_reread.id.as_str(),
        "drv-ec-only",
    ] {
        db.tags().add_to_item(id, &tag.id).await.unwrap();
    }

    // Build exhaustive parity matrix across all 4 specialized drivers!
    let mut filters: Vec<(&str, ItemFilter)> = Vec::new();
    let all_statuses = [
        None,
        Some(ItemStatusFilter::All),
        Some(ItemStatusFilter::Unread),
        Some(ItemStatusFilter::Finished),
        Some(ItemStatusFilter::Dismissed),
        Some(ItemStatusFilter::Archived),
    ];

    // A. TagScoped matrix
    for status in all_statuses {
        for inbox_only in [None, Some(true), Some(false)] {
            filters.push((
                "tag_scoped_status_inbox",
                ItemFilter {
                    tag_id: Some(tag.id.clone()),
                    status,
                    inbox_only,
                    per_page: Some(50),
                    ..Default::default()
                },
            ));
        }
    }
    filters.push((
        "tag_scoped_format_sort_page",
        ItemFilter {
            tag_id: Some(tag.id.clone()),
            status: Some(ItemStatusFilter::Unread),
            content_type: Some(ContentType::Article),
            sort: Some(ItemSortField::Title),
            order: Some(SortOrder::Asc),
            page: Some(1),
            per_page: Some(2),
            ..Default::default()
        },
    ));
    filters.push((
        "tag_scoped_with_feed",
        ItemFilter {
            tag_id: Some(tag.id.clone()),
            feed_id: Some(rss_vis.id.clone()),
            status: Some(ItemStatusFilter::All),
            inbox_only: Some(true),
            per_page: Some(50),
            ..Default::default()
        },
    ));
    filters.push((
        "tag_scoped_page2",
        ItemFilter {
            tag_id: Some(tag.id.clone()),
            status: Some(ItemStatusFilter::All),
            page: Some(2),
            per_page: Some(3),
            ..Default::default()
        },
    ));

    // B. FeedScoped matrix (visible pod, visible rss, visible yt, hidden pod, plus fake feed_id!)
    for fid in [&pod_vis.id, &rss_vis.id, &yt_vis.id, &pod_hidden.id, &tag.id] {
        for status in all_statuses {
            for inbox_only in [Some(true), None] {
                filters.push((
                    "feed_scoped_status_inbox",
                    ItemFilter {
                        feed_id: Some(fid.clone()),
                        status,
                        inbox_only,
                        per_page: Some(50),
                        ..Default::default()
                    },
                ));
            }
        }
    }
    for (sort, order, page, per_page) in [
        (ItemSortField::PublishedAt, SortOrder::Desc, 1, 2),
        (ItemSortField::PublishedAt, SortOrder::Desc, 2, 2),
        (ItemSortField::PublishedAt, SortOrder::Asc, 1, 50),
        (ItemSortField::Title, SortOrder::Asc, 1, 50),
        (ItemSortField::CreatedAt, SortOrder::Desc, 1, 50),
    ] {
        filters.push((
            "feed_scoped_sort_page",
            ItemFilter {
                feed_id: Some(rss_vis.id.clone()),
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::All),
                sort: Some(sort),
                order: Some(order),
                page: Some(page),
                per_page: Some(per_page),
                ..Default::default()
            },
        ));
    }
    filters.push((
        "feed_scoped_format_podcast_audio",
        ItemFilter {
            feed_id: Some(rss_vis.id.clone()),
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            has_audio: Some(true),
            per_page: Some(50),
            ..Default::default()
        },
    ));

    // C. GlobalInboxArchived & GlobalInboxDismissed matrix
    for status in [ItemStatusFilter::Archived, ItemStatusFilter::Dismissed] {
        for (content_type, has_audio, podcast_only) in [
            (None, None, None),
            (Some(ContentType::Article), None, None),
            (Some(ContentType::Audio), None, None),
            (None, Some(true), None),
            (None, Some(false), None),
            (None, None, Some(true)),
            (None, None, Some(false)),
        ] {
            for (page, per_page) in [(1, 50), (1, 2), (2, 2)] {
                filters.push((
                    "global_inbox_archived_or_dismissed",
                    ItemFilter {
                        inbox_only: Some(true),
                        status: Some(status),
                        content_type,
                        has_audio,
                        podcast_only,
                        page: Some(page),
                        per_page: Some(per_page),
                        ..Default::default()
                    },
                ));
            }
        }
    }

    // D. GlobalInboxUnreadCorrelated with format filters (`content_type`, `has_audio`, `podcast_only`)
    for (content_type, has_audio, podcast_only) in [
        (None, None, None),
        (Some(ContentType::Article), None, None),
        (Some(ContentType::Audio), None, None),
        (Some(ContentType::Video), None, None),
        (None, Some(true), None),
        (None, Some(false), None),
        (None, None, Some(true)),
        (None, None, Some(false)),
        (Some(ContentType::Article), Some(true), Some(true)),
    ] {
        for (page, per_page) in [(1, 50), (1, 2), (2, 2)] {
            filters.push((
                "global_inbox_unread_corr_formats",
                ItemFilter {
                    inbox_only: Some(true),
                    status: Some(ItemStatusFilter::Unread),
                    content_type,
                    has_audio,
                    podcast_only,
                    page: Some(page),
                    per_page: Some(per_page),
                    ..Default::default()
                },
            ));
        }
    }

    for (label, filter) in &filters {
        let actual = db.items().list_filtered_page(filter).await.unwrap();
        let expected = db.items().list_filtered_page_force_entries_scan(filter).await.unwrap();
        let actual_ids: Vec<&str> = actual.items.iter().map(|i| i.id.as_str()).collect();
        let expected_ids: Vec<&str> = expected.items.iter().map(|i| i.id.as_str()).collect();
        assert_eq!(
            (actual_ids, actual.has_more),
            (expected_ids, expected.has_more),
            "driver vs EntriesScan mismatch for {label} ({filter:?})"
        );
    }

    // Explicit sanity checks on key behaviors:
    // 1. `vis_yt_shadowed` MUST appear in YT FeedScoped, NOT in Global Inbox Unread.
    let yt_feed_unread = db
        .items()
        .list_filtered_page(&ItemFilter {
            feed_id: Some(yt_vis.id.clone()),
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(yt_feed_unread.items.iter().any(|i| i.id == vis_yt_shadowed.id));

    // 2. `GlobalInboxArchived` includes both `art_tie_b` (consumed+dismissed) and
    //    `prop_dis_unread_pod` (raw unread in `_prop_d`), while `Dismissed` excludes `art_tie_b`!
    let gi_archived = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Archived),
            ..Default::default()
        })
        .await
        .unwrap();
    let gi_archived_ids: BTreeSet<&str> = gi_archived.items.iter().map(|i| i.id.as_str()).collect();
    assert!(gi_archived_ids.contains(art_tie_a.id.as_str()));
    assert!(gi_archived_ids.contains(art_tie_b.id.as_str()));
    assert!(gi_archived_ids.contains(prop_dis_unread_pod.id.as_str()));
    assert!(gi_archived_ids.contains(chain_pod_orig.id.as_str()));
    assert!(gi_archived_ids.contains(chain_pod_reb.id.as_str()));

    let gi_dismissed = db
        .items()
        .list_filtered_page(&ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Dismissed),
            ..Default::default()
        })
        .await
        .unwrap();
    let gi_dismissed_ids: BTreeSet<&str> =
        gi_dismissed.items.iter().map(|i| i.id.as_str()).collect();
    assert!(gi_dismissed_ids.contains(art_tie_a.id.as_str()));
    assert!(!gi_dismissed_ids.contains(art_tie_b.id.as_str()));
    assert!(gi_dismissed_ids.contains(prop_dis_unread_pod.id.as_str()));

    // Verify EXPLAIN QUERY PLAN (both pre-ANALYZE and post-ANALYZE!) for every specialized driver.
    for stage in ["pre-analyze", "post-analyze"] {
        if stage == "post-analyze" {
            sqlx::query("ANALYZE").execute(pool).await.unwrap();
        }

        let tag_plan = db
            .items()
            .explain_list_filtered_page(&ItemFilter {
                tag_id: Some(tag.id.clone()),
                status: Some(ItemStatusFilter::Unread),
                per_page: Some(50),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            tag_plan.iter().any(|l| l.contains("SEARCH ce_tf USING")),
            "TagScoped ({stage}) must drive from ce_tf PK: {tag_plan:?}"
        );
        assert!(
            !tag_plan.iter().any(|l| l.contains("SCAN entries")
                || l.contains("MATERIALIZE _prop_d")
                || l.contains("MATERIALIZE _prop_c")),
            "TagScoped ({stage}) must not full-scan entries or materialize CTEs: {tag_plan:?}"
        );

        let feed_plan = db
            .items()
            .explain_list_filtered_page(&ItemFilter {
                feed_id: Some(pod_vis.id.clone()),
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::Unread),
                per_page: Some(50),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            feed_plan.iter().any(|l| l.contains("MATERIALIZE _feed_candidates")),
            "FeedScoped ({stage}) must materialize _feed_candidates: {feed_plan:?}"
        );
        assert!(
            feed_plan.iter().any(|l| l.contains("SEARCH ce_ff USING")),
            "FeedScoped ({stage}) must drive from ce_ff PK: {feed_plan:?}"
        );
        assert!(
            !feed_plan.iter().any(|l| l.contains("SCAN entries")
                || l.contains("MATERIALIZE _prop_d")
                || l.contains("MATERIALIZE _sim_sh")),
            "FeedScoped ({stage}) must not full-scan entries or materialize full-DB CTEs: {feed_plan:?}"
        );

        for archived_status in [ItemStatusFilter::Archived, ItemStatusFilter::Dismissed] {
            let arch_plan = db
                .items()
                .explain_list_filtered_page(&ItemFilter {
                    inbox_only: Some(true),
                    status: Some(archived_status),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await
                .unwrap();
            assert!(
                arch_plan.iter().any(|l| l.contains("idx_entry_state_inbox_sort")),
                "GlobalInboxArchived ({archived_status:?}, {stage}) must stream idx_entry_state_inbox_sort: {arch_plan:?}"
            );
            assert!(
                !arch_plan.iter().any(|l| l.contains("SCAN entries")
                    || l.contains("MATERIALIZE _sim_sh")
                    || l.contains("MATERIALIZE _prop_c")
                    || l.contains("MATERIALIZE _reb_sh")),
                "GlobalInboxArchived ({archived_status:?}, {stage}) must not scan entries or materialize _sim_sh/_prop_c/_reb_sh: {arch_plan:?}"
            );
        }
    }
}

#[tokio::test]
async fn archive_batch_unbounded_canonical_fast_path_and_non_canonical_fallback_parity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://batch-ts-parity.example.com/rss").unwrap(),
            Some("Batch TS Parity"),
            None,
        )
        .await
        .unwrap();

    // 1. Pure canonical `+00:00` timestamps (whole second, millisecond, microsecond, tie-break).
    let t_whole = seed_feed_item(
        &db,
        &feed.id,
        "Whole Sec",
        "https://batch-ts-parity.example.com/whole",
        Some("2026-04-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    let t_tie_a = seed_feed_item(
        &db,
        &feed.id,
        "Tie A",
        "https://batch-ts-parity.example.com/tie-a",
        Some("2026-04-01T10:00:00.250+00:00"),
        ContentType::Article,
    )
    .await;
    let t_tie_b = seed_feed_item(
        &db,
        &feed.id,
        "Tie B",
        "https://batch-ts-parity.example.com/tie-b",
        Some("2026-04-01T10:00:00.250+00:00"),
        ContentType::Article,
    )
    .await;
    let t_micro = seed_feed_item(
        &db,
        &feed.id,
        "Micro Sec",
        "https://batch-ts-parity.example.com/micro",
        Some("2026-04-01T10:00:00.250500+00:00"),
        ContentType::Article,
    )
    .await;

    let (tie_lo, tie_hi) = if t_tie_a.id < t_tie_b.id {
        (t_tie_a.id.clone(), t_tie_b.id.clone())
    } else {
        (t_tie_b.id.clone(), t_tie_a.id.clone())
    };
    let canon_dry = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::AllUnread,
            ArchiveBatchOptions { dry_run: true, older_than_days: None },
        )
        .await
        .unwrap();
    assert_eq!(
        canon_dry.archived_ids,
        vec![t_whole.id.clone(), tie_lo.clone(), tie_hi.clone(), t_micro.id.clone()]
    );

    // 2. Introduce non-canonical timestamps (`+05:00` earlier UTC instant whose raw ASCII string
    //    looks LATER, `'Z'` suffix, and empty `''` published_at falling back to old `created_at`).
    let offset_earlier = seed_feed_item(
        &db,
        &feed.id,
        "Offset +05:00 Earlier UTC",
        "https://batch-ts-parity.example.com/offset-earlier",
        None,
        ContentType::Article,
    )
    .await;
    // 2026-04-01T12:00:00+05:00 == 2026-04-01T07:00:00Z (strictly earlier than 10:00:00Z,
    // even though '12:00:00+05:00' > '10:00:00+00:00' in ASCII!).
    sqlx::query("UPDATE entries SET published_at = '2026-04-01T12:00:00+05:00' WHERE id = ?")
        .bind(&offset_earlier.id)
        .execute(pool)
        .await
        .unwrap();

    let empty_pub_oldest = seed_feed_item(
        &db,
        &feed.id,
        "Empty Pub Oldest Created",
        "https://batch-ts-parity.example.com/empty-pub",
        None,
        ContentType::Article,
    )
    .await;
    sqlx::query(
        "UPDATE entries SET published_at = '', created_at = '2026-03-01T00:00:00+00:00' WHERE id = ?",
    )
    .bind(&empty_pub_oldest.id)
    .execute(pool)
    .await
    .unwrap();

    let z_suffix_newest = seed_feed_item(
        &db,
        &feed.id,
        "Z Suffix Newest",
        "https://batch-ts-parity.example.com/z-newest",
        None,
        ContentType::Article,
    )
    .await;
    sqlx::query("UPDATE entries SET published_at = '2026-04-02T00:00:00Z' WHERE id = ?")
        .bind(&z_suffix_newest.id)
        .execute(pool)
        .await
        .unwrap();

    let fallback_dry = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::AllUnread,
            ArchiveBatchOptions { dry_run: true, older_than_days: None },
        )
        .await
        .unwrap();
    assert_eq!(
        fallback_dry.archived_ids,
        vec![
            empty_pub_oldest.id.clone(),
            offset_earlier.id.clone(),
            t_whole.id.clone(),
            tie_lo,
            tie_hi,
            t_micro.id.clone(),
            z_suffix_newest.id.clone(),
        ],
        "non-canonical fallback must preserve exact strftime-normalized UTC oldest-first order"
    );

    // Feed-scoped non-canonical fallback matches AllUnread identically!
    let feed_fallback_dry = db
        .items()
        .archive_batch(
            &ArchiveBatchScope::Feed { feed_id: feed.id.clone() },
            ArchiveBatchOptions { dry_run: true, older_than_days: None },
        )
        .await
        .unwrap();
    assert_eq!(feed_fallback_dry.archived_ids, fallback_dry.archived_ids);
}

#[tokio::test]
async fn feed_list_packed_counts_and_sort_ts_parity_across_offsets_and_multi_logs() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pool = db.pool();

    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://packed-feed.example.com/rss").unwrap(),
            Some("Packed Feed"),
            None,
        )
        .await
        .unwrap();

    // Item 1: unread canonical `+00:00`
    let unread_item = seed_feed_item(
        &db,
        &feed.id,
        "Unread Canonical",
        "https://packed-feed.example.com/1",
        Some("2026-07-01T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    // Item 2: unread + consumed TWICE -> must count as consumed=1, unread=0 (no double-counting!)
    let consumed_twice = seed_feed_item(
        &db,
        &feed.id,
        "Consumed Twice",
        "https://packed-feed.example.com/2",
        Some("2026-07-02T10:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    db.catalog()
        .log_consumption(&consumed_twice.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&consumed_twice.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    // Item 3: dismissed + non-UTC +05:00 timestamp representing 2026-07-03T07:00:00Z (latest!)
    let offset_latest = seed_feed_item(
        &db,
        &feed.id,
        "Dismissed Offset Latest",
        "https://packed-feed.example.com/3",
        None,
        ContentType::Article,
    )
    .await;
    sqlx::query("UPDATE entries SET published_at = '2026-07-03T12:00:00+05:00' WHERE id = ?")
        .bind(&offset_latest.id)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE entry_state SET inbox_state = 'dismissed' WHERE entry_id = ?")
        .bind(&offset_latest.id)
        .execute(pool)
        .await
        .unwrap();
    // Item 4: merged entry -> must be excluded from entry_count, unread_count, and latest_entry_at!
    let merged_future = seed_feed_item(
        &db,
        &feed.id,
        "Merged Future",
        "https://packed-feed.example.com/4",
        Some("2099-01-01T00:00:00+00:00"),
        ContentType::Article,
    )
    .await;
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&unread_item.id)
        .bind(&merged_future.id)
        .execute(pool)
        .await
        .unwrap();

    let listed = db.feeds().list().await.unwrap();
    let by_list = listed.iter().find(|f| f.id == feed.id).unwrap();
    let by_get = db.feeds().get(&feed.id).await.unwrap().unwrap();
    for candidate in [by_list, &by_get] {
        assert_eq!(candidate.entry_count, 3);
        assert_eq!(candidate.unread_count, 1);
        assert_eq!(candidate.consumed_count, 1);
        assert_eq!(candidate.latest_entry_at, Some(ts("2026-07-03T07:00:00+00:00")));
    }
}
