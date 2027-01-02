#![expect(clippy::unwrap_used)]

use roche_core::UtcDateTime;
use roche_core::{
    hlc::HlcTimestamp,
    identity::{deterministic_comparison_id, deterministic_feed_id, item_natural_key},
};
use serde_json::json;

use super::super::{
    super::{
        SyncRepo,
        models::{PreparedSyncEntry, SyncCollectionEntryRecord, SyncEntryRecord, SyncEntryState},
    },
    MergeContext,
};
use crate::db::{
    ActivityEntityType, ConsumptionStatus, ContentType, Db, EntryIdentifier, EntryKind, InboxState,
    sync::{
        SyncCollectionGeneratorRecord, SyncComparisonRecord, SyncConsumptionLogRecord,
        SyncEntryContent,
    },
};

fn hlc(wall_ms: i64, counter: u16, node: &str) -> String {
    HlcTimestamp::new(wall_ms, counter, node).encode()
}

fn base_entry(id: &str, kind: EntryKind, title: &str, entry_hlc: &str) -> SyncEntryRecord {
    SyncEntryRecord {
        id: id.to_owned(),
        kind,
        title: title.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: None,
        updated_at: None,
        hlc: entry_hlc.to_owned(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    }
}

async fn seed_feed(
    conn: &mut sqlx::SqliteConnection,
    feed_id: &str,
    feed_url: &str,
    now: UtcDateTime,
    feed_hlc: &str,
) {
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'publication', 'Test Feed', ?, ?, ?)",
    )
    .bind(feed_id)
    .bind(now)
    .bind(now)
    .bind(feed_hlc)
    .execute(&mut *conn)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, ?, 'feed')",
    )
    .bind(feed_id)
    .bind(format!("feed:{feed_id}"))
    .execute(&mut *conn)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources (collection_id, feed_url, source_type, feed_title, hlc)
         VALUES (?, ?, 'rss', 'Test Feed', ?)",
    )
    .bind(feed_id)
    .bind(feed_url)
    .bind(feed_hlc)
    .execute(&mut *conn)
    .await
    .unwrap();
}

fn unread_article(
    id: &str,
    title: &str,
    url: &str,
    html: Option<&str>,
    inbox_state: InboxState,
    now: UtcDateTime,
    entry_hlc: &str,
) -> SyncEntryRecord {
    let mut rec = base_entry(id, EntryKind::Article, title, entry_hlc);
    rec.url = Some(url.to_owned());
    rec.published_at = Some(now);
    rec.content = html.map(|body| SyncEntryContent {
        content_type: ContentType::Article,
        content_html: Some(body.to_owned()),
        audio_url: None,
        video_url: None,
        duration: None,
    });
    rec.state = Some(SyncEntryState {
        inbox_state,
        read_at: (inbox_state == InboxState::Dismissed).then_some(now),
        progress: if inbox_state == InboxState::Dismissed { 1.0 } else { 0.1 },
        interaction_updated_at: Some(now),
        hlc: entry_hlc.to_owned(),
    });
    rec
}

fn feed_membership(
    feed_id: &str,
    entry_id: &str,
    now: UtcDateTime,
    edge_hlc: &str,
) -> SyncCollectionEntryRecord {
    SyncCollectionEntryRecord {
        collection_id: feed_id.to_owned(),
        entry_id: entry_id.to_owned(),
        position: None,
        added_at: now,
        hlc: edge_hlc.to_owned(),
    }
}

#[tokio::test]
async fn pass_1b_batch_prefetch_handles_direct_insert_in_batch_dups_and_edits() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let old_hlc = hlc(1_700_000_000_000, 1, "server");
    let new_hlc = hlc(1_700_000_050_000, 1, "peer-a");
    let newer_hlc = hlc(1_700_000_090_000, 1, "peer-a");
    let feed_url = "https://blog.example.com/rss.xml";
    let feed_id = deterministic_feed_id(feed_url);

    {
        let mut tx = db.begin_write().await.unwrap();
        seed_feed(tx.conn(), &feed_id, feed_url, now, &old_hlc).await;
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES ('e-existing', 'paper', 'Old Title', 'https://papers.example.com/old', ?, ?, ?)",
        )
        .bind(now)
        .bind(now)
        .bind(&old_hlc)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('doi', '10.1000/old', 'e-existing')",
        )
        .execute(tx.conn())
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    let new_article = unread_article(
        "e-new-1",
        "First Post",
        "https://blog.example.com/posts/hello",
        Some("<p>Short</p>"),
        InboxState::Unread,
        now,
        &new_hlc,
    );
    let dup_article = unread_article(
        "e-new-1-dup",
        "First Post",
        "https://blog.example.com/posts/hello?utm_source=rss",
        Some("<p>Much richer full article body content</p>"),
        InboxState::Dismissed,
        now,
        &newer_hlc,
    );
    let mut edited_existing =
        base_entry("e-existing", EntryKind::Paper, "Edited Paper", &newer_hlc);
    edited_existing.url = Some("https://papers.example.com/old".to_owned());
    edited_existing.metadata = Some(json!({ "edited_hlc": newer_hlc }));
    edited_existing.identifiers =
        vec![EntryIdentifier { scheme: "doi".to_owned(), value: "10.1000/new".to_owned() }];

    let prepared = vec![
        PreparedSyncEntry::from_pre_cleaned_record(new_article),
        PreparedSyncEntry::from_pre_cleaned_record(dup_article),
        PreparedSyncEntry::from_pre_cleaned_record(edited_existing),
    ];
    let memberships = vec![feed_membership(&feed_id, "e-new-1", now, &new_hlc)];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
        .await
        .unwrap();
    tx.commit().await.unwrap();

    let article_rows: Vec<(String, Option<String>, InboxState)> = sqlx::query_as(
        "SELECT e.id, ec.content_html, es.inbox_state
         FROM entries e
         LEFT JOIN entry_content ec ON ec.entry_id = e.id
         LEFT JOIN entry_state es ON es.entry_id = e.id
         WHERE e.title = 'First Post'",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(article_rows.len(), 1);
    assert_eq!(article_rows[0].1.as_deref(), Some("<p>Much richer full article body content</p>"));
    assert_eq!(article_rows[0].2, InboxState::Dismissed);

    let dois: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = 'e-existing' AND scheme = 'doi'",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(dois, vec!["10.1000/new".to_owned()]);
}

#[tokio::test]
async fn pass_1b_and_graph_merge_resolve_redirects_and_album_fallback() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let old_hlc = hlc(1_700_000_000_000, 1, "server");
    let new_hlc = hlc(1_700_000_050_000, 1, "peer-a");
    let feed_url = "https://music.example.com/rss.xml";
    let feed_id = deterministic_feed_id(feed_url);

    {
        let mut tx = db.begin_write().await.unwrap();
        seed_feed(tx.conn(), &feed_id, feed_url, now, &old_hlc).await;
        for (id, title, merged_into) in
            [("e-live", "Canonical Live", None), ("e-old", "Old Alias", Some("e-live"))]
        {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
                 VALUES (?, 'article', ?, ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(title)
            .bind(merged_into)
            .bind(now)
            .bind(now)
            .bind(&old_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
        }
        tx.commit().await.unwrap();
    }

    let mut album = base_entry("e-album-1", EntryKind::Album, "Kind of Blue", &new_hlc);
    album.creators = vec!["Miles Davis".to_owned()];
    let prepared = vec![PreparedSyncEntry::from_pre_cleaned_record(album)];
    let memberships = vec![feed_membership(&feed_id, "e-old", now, &new_hlc)];
    let logs = vec![SyncConsumptionLogRecord {
        id: "log-redirected".to_owned(),
        entry_id: "e-old".to_owned(),
        ts: now,
        status: ConsumptionStatus::Consumed,
        notes: None,
        created_at: Some(now),
        hlc: new_hlc.clone(),
    }];
    let comparisons = vec![SyncComparisonRecord {
        id: "cmp-redirected".to_owned(),
        ts: now,
        scope_collection_id: None,
        ordering: vec![vec!["e-old".to_owned()], vec!["e-album-1".to_owned()]],
        created_at: Some(now),
        hlc: new_hlc,
    }];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
        .await
        .unwrap();
    SyncRepo::merge_incoming_collection_entries_in_tx(&mut tx, &memberships, &mut ctx)
        .await
        .unwrap();
    SyncRepo::merge_incoming_consumption_log_in_tx(&mut tx, &logs, &mut ctx).await.unwrap();
    SyncRepo::merge_incoming_comparisons_in_tx(tx.conn(), &comparisons, &mut ctx).await.unwrap();
    tx.commit().await.unwrap();

    let artist_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries WHERE kind = 'artist' AND title = 'Miles Davis'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(artist_count, 1);

    let member_live: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = 'e-live'",
    )
    .bind(&feed_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(member_live.is_some());

    let log_entry_id: String =
        sqlx::query_scalar("SELECT entry_id FROM consumption_log WHERE id = 'log-redirected'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(log_entry_id, "e-live");

    let expected_ordering = vec![vec!["e-live".to_owned()], vec!["e-album-1".to_owned()]];
    let rewritten_comp_id =
        deterministic_comparison_id(None, now.timestamp_millis(), &expected_ordering);
    let ordering_json: String =
        sqlx::query_scalar("SELECT ordering_json FROM comparisons WHERE id = ?")
            .bind(&rewritten_comp_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let ordering: Vec<Vec<String>> = serde_json::from_str(&ordering_json).unwrap();
    assert_eq!(ordering, expected_ordering);
}

#[tokio::test]
async fn pass_1b_scoped_item_tombstone_index_suppresses_without_full_table_load() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let feed_url = "https://scoped.example.com/feed.xml";
    let feed_id = deterministic_feed_id(feed_url);
    let tomb_hlc = hlc(1_700_000_050_000, 1, "server");
    let older_hlc = hlc(1_700_000_010_000, 1, "peer-a");

    {
        let mut tx = db.begin_write().await.unwrap();
        seed_feed(tx.conn(), &feed_id, feed_url, now, &older_hlc).await;
        let keys: Vec<String> = (0..5)
            .map(|idx| {
                item_natural_key(
                    Some("https://other.example.com/rss"),
                    &format!("https://other.example.com/p/{idx}"),
                )
            })
            .chain(std::iter::once(item_natural_key(
                Some(feed_url),
                "https://scoped.example.com/deleted-post",
            )))
            .collect();
        for key in keys {
            SyncRepo::record_tombstone_with_hlc(
                tx.conn(),
                ActivityEntityType::Item,
                &key,
                now,
                &tomb_hlc,
            )
            .await
            .unwrap();
        }
        tx.commit().await.unwrap();
    }

    let deleted_item = unread_article(
        "e-del",
        "Deleted Post",
        "https://scoped.example.com/deleted-post",
        None,
        InboxState::Unread,
        now,
        &older_hlc,
    );
    let allowed_item = unread_article(
        "e-allow",
        "Allowed Post",
        "https://scoped.example.com/allowed-post",
        None,
        InboxState::Unread,
        now,
        &older_hlc,
    );
    let prepared = vec![
        PreparedSyncEntry::from_pre_cleaned_record(deleted_item),
        PreparedSyncEntry::from_pre_cleaned_record(allowed_item),
    ];
    let memberships = vec![
        feed_membership(&feed_id, "e-del", now, &older_hlc),
        feed_membership(&feed_id, "e-allow", now, &older_hlc),
    ];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
        .await
        .unwrap();
    assert!(
        !ctx.item_tombstones.is_fully_loaded(),
        "known-feed Pass 1b batch should use scoped PK tombstone lookup instead of full table load"
    );
    tx.commit().await.unwrap();

    let deleted_exists: Option<String> = sqlx::query_scalar(
        "SELECT id FROM entries WHERE url = 'https://scoped.example.com/deleted-post'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(deleted_exists.is_none());

    let allowed_exists: Option<String> = sqlx::query_scalar(
        "SELECT id FROM entries WHERE url = 'https://scoped.example.com/allowed-post'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(allowed_exists.is_some());
}

#[tokio::test]
async fn incoming_edit_clears_doi_and_url_allowing_same_batch_entry_to_claim_them() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let old_hlc = hlc(1_700_000_000_000, 1, "server");
    let newer_hlc = hlc(1_700_000_090_000, 1, "peer-a");

    {
        let mut tx = db.begin_write().await.unwrap();
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, created_at, updated_at, hlc)
             VALUES ('e-donor', 'paper', 'Donor Paper', 'https://papers.example.com/shared',
                     'https://papers.example.com/shared', ?, ?, ?)",
        )
        .bind(now)
        .bind(now)
        .bind(&old_hlc)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('doi', '10.1000/claimable', 'e-donor'),
                    ('url', 'https://papers.example.com/shared', 'e-donor')",
        )
        .execute(tx.conn())
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    // Entry 1: explicit user edit on `e-donor` clears DOI and moves URL.
    let mut donor_edit = base_entry("e-donor", EntryKind::Paper, "Donor Moved", &newer_hlc);
    donor_edit.url = Some("https://papers.example.com/moved".to_owned());
    donor_edit.metadata = Some(json!({ "edited_hlc": newer_hlc }));

    // Entry 2: brand-new paper in the SAME batch claims the freed DOI and URL.
    let mut claimer = base_entry("e-claimer", EntryKind::Paper, "Claiming Paper", &newer_hlc);
    claimer.url = Some("https://papers.example.com/shared".to_owned());
    claimer.identifiers =
        vec![EntryIdentifier { scheme: "doi".to_owned(), value: "10.1000/claimable".to_owned() }];

    let prepared = vec![
        PreparedSyncEntry::from_pre_cleaned_record(donor_edit),
        PreparedSyncEntry::from_pre_cleaned_record(claimer),
    ];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &[], &mut ctx).await.unwrap();
    tx.commit().await.unwrap();

    let doi_owner: String = sqlx::query_scalar(
        "SELECT entry_id FROM entry_identifiers WHERE scheme = 'doi' AND value = '10.1000/claimable'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(doi_owner, "e-claimer");

    let url_owner: String = sqlx::query_scalar(
        "SELECT entry_id FROM entry_identifiers WHERE scheme = 'url' AND value = 'https://papers.example.com/shared'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(url_owner, "e-claimer");

    let donor_url: Option<String> =
        sqlx::query_scalar("SELECT url FROM entries WHERE id = 'e-donor'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(donor_url.as_deref(), Some("https://papers.example.com/moved"));
}

#[tokio::test]
async fn same_batch_podcast_episodes_with_shared_homepage_url_and_conflicting_guids_stay_distinct()
{
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let feed_url = "https://show.example.com/rss.xml";
    let feed_id = deterministic_feed_id(feed_url);
    let hlc_val = hlc(1_700_000_050_000, 1, "peer-a");

    {
        let mut tx = db.begin_write().await.unwrap();
        seed_feed(tx.conn(), &feed_id, feed_url, now, &hlc_val).await;
        tx.commit().await.unwrap();
    }

    let make_episode = |id: &str, title: &str, guid_suffix: &str| {
        let mut ep = base_entry(id, EntryKind::PodcastEpisode, title, &hlc_val);
        ep.url = Some("https://show.example.com/".to_owned());
        ep.identifiers = vec![EntryIdentifier {
            scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
            value: format!("{feed_id}:{guid_suffix}"),
        }];
        ep.state = Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.0,
            interaction_updated_at: Some(now),
            hlc: hlc_val.clone(),
        });
        PreparedSyncEntry::from_pre_cleaned_record(ep)
    };

    let prepared =
        vec![make_episode("ep-1", "Episode One", "g1"), make_episode("ep-2", "Episode Two", "g2")];
    let memberships = vec![
        feed_membership(&feed_id, "ep-1", now, &hlc_val),
        feed_membership(&feed_id, "ep-2", now, &hlc_val),
    ];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
        .await
        .unwrap();
    tx.commit().await.unwrap();

    let ep_ids: Vec<String> =
        sqlx::query_scalar("SELECT id FROM entries WHERE kind = 'podcast_episode' ORDER BY id ASC")
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert_eq!(ep_ids, vec!["ep-1".to_owned(), "ep-2".to_owned()]);
}

#[tokio::test]
async fn pass_2_merge_redirect_fold_invalidates_id_resolver_cache_for_subsequent_graph_merges() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let old_hlc = hlc(1_700_000_000_000, 1, "server");
    let new_hlc = hlc(1_700_000_080_000, 1, "peer-a");

    {
        let mut tx = db.begin_write().await.unwrap();
        for (id, kind, title) in [
            ("e-dup", "article", "Duplicate Entry"),
            ("e-canon", "article", "Canonical Entry"),
            ("e-other", "article", "Other Entry"),
            ("list-1", "collection", "My List"),
        ] {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
                 VALUES (?, ?, ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(kind)
            .bind(title)
            .bind(now)
            .bind(now)
            .bind(&old_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
        }
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES ('list-1', 'my-list', 'list')",
        )
        .execute(tx.conn())
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    let mut merge_rec = base_entry("e-dup", EntryKind::Article, "Duplicate Entry", &new_hlc);
    merge_rec.merged_into_id = Some("e-canon".to_owned());
    let prepared = vec![PreparedSyncEntry::from_pre_cleaned_record(merge_rec)];

    let memberships = vec![feed_membership("list-1", "e-dup", now, &new_hlc)];
    let comparisons = vec![SyncComparisonRecord {
        id: "cmp-pre-merge".to_owned(),
        ts: now,
        scope_collection_id: None,
        ordering: vec![vec!["e-dup".to_owned()], vec!["e-other".to_owned()]],
        created_at: Some(now),
        hlc: new_hlc.clone(),
    }];
    let generators = vec![SyncCollectionGeneratorRecord {
        collection_id: "list-1".to_owned(),
        enabled: true,
        current_entry_id: Some("e-dup".to_owned()),
        drawn_at: Some(now),
        updated_at: now,
        hlc: new_hlc,
    }];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-a", now);
    // Prime `live_cache` with `e-dup -> Some("e-dup")` BEFORE Pass 2 folds it into `e-canon`.
    assert_eq!(
        ctx.id_resolver.resolve_live_in_tx(tx.conn(), "e-dup").await.unwrap().as_deref(),
        Some("e-dup")
    );
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &memberships, &mut ctx)
        .await
        .unwrap();
    SyncRepo::merge_incoming_collection_entries_in_tx(&mut tx, &memberships, &mut ctx)
        .await
        .unwrap();
    SyncRepo::merge_incoming_comparisons_in_tx(tx.conn(), &comparisons, &mut ctx).await.unwrap();
    SyncRepo::merge_incoming_generators_in_tx(&mut tx, &generators, &mut ctx).await.unwrap();
    tx.commit().await.unwrap();

    let member_canon: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = 'list-1' AND entry_id = 'e-canon'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(member_canon.is_some());

    let expected_ord = vec![vec!["e-canon".to_owned()], vec!["e-other".to_owned()]];
    let rewritten_id = deterministic_comparison_id(None, now.timestamp_millis(), &expected_ord);
    let stored_ord: String =
        sqlx::query_scalar("SELECT ordering_json FROM comparisons WHERE id = ?")
            .bind(&rewritten_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(serde_json::from_str::<Vec<Vec<String>>>(&stored_ord).unwrap(), expected_ord);

    let gen_entry: Option<String> = sqlx::query_scalar(
        "SELECT current_entry_id FROM collection_generators WHERE collection_id = 'list-1'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(gen_entry.as_deref(), Some("e-canon"));
}

#[tokio::test]
async fn pass_1b_monotone_article_epub_upgrade_converges_both_directions() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let now_ms = now.timestamp_millis();
    let older_hlc = hlc(now_ms - 60_000, 1, "peer-a");
    let newer_hlc = hlc(now_ms, 1, "peer-b");
    let edited_hlc = hlc(now_ms + 5_000, 1, "peer-c");

    {
        let mut tx = db.begin_write().await.unwrap();
        for (id, kind, content_type, url, entry_hlc) in [
            ("e-art-to-epub", "article", "article", "https://books.example.com/dl/1", &newer_hlc),
            ("e-epub-stays-epub", "book", "epub", "https://books.example.com/dl/2", &older_hlc),
            ("e-epub-user-edited", "book", "epub", "https://books.example.com/dl/3", &older_hlc),
        ] {
            sqlx::query(
                "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
                 VALUES (?, ?, 'Extensionless Book', ?, ?, ?, ?)",
            )
            .bind(id)
            .bind(kind)
            .bind(url)
            .bind(now)
            .bind(now)
            .bind(entry_hlc)
            .execute(tx.conn())
            .await
            .unwrap();
            sqlx::query("INSERT INTO entry_content (entry_id, content_type) VALUES (?, ?)")
                .bind(id)
                .bind(content_type)
                .execute(tx.conn())
                .await
                .unwrap();
        }
        tx.commit().await.unwrap();
    }

    let mut older_incoming_epub =
        base_entry("e-art-to-epub", EntryKind::Book, "Extensionless Book", &older_hlc);
    older_incoming_epub.url = Some("https://books.example.com/dl/1".to_owned());
    older_incoming_epub.content = Some(SyncEntryContent {
        content_type: ContentType::Epub,
        content_html: None,
        audio_url: None,
        video_url: None,
        duration: None,
    });

    let mut newer_incoming_article =
        base_entry("e-epub-stays-epub", EntryKind::Article, "Extensionless Book", &newer_hlc);
    newer_incoming_article.url = Some("https://books.example.com/dl/2".to_owned());
    newer_incoming_article.content = Some(SyncEntryContent {
        content_type: ContentType::Article,
        content_html: None,
        audio_url: None,
        video_url: None,
        duration: None,
    });

    let mut user_edited_article =
        base_entry("e-epub-user-edited", EntryKind::Article, "Extensionless Book", &edited_hlc);
    user_edited_article.url = Some("https://books.example.com/dl/3".to_owned());
    user_edited_article.metadata = Some(json!({ "edited_hlc": edited_hlc }));
    user_edited_article.content = Some(SyncEntryContent {
        content_type: ContentType::Article,
        content_html: None,
        audio_url: None,
        video_url: None,
        duration: None,
    });

    let prepared = vec![
        PreparedSyncEntry::from_pre_cleaned_record(older_incoming_epub),
        PreparedSyncEntry::from_pre_cleaned_record(newer_incoming_article),
        PreparedSyncEntry::from_pre_cleaned_record(user_edited_article),
    ];

    let mut tx = db.begin_write().await.unwrap();
    let mut ctx = MergeContext::new("peer-sync", now);
    SyncRepo::merge_incoming_entries_in_tx(&mut tx, &prepared, &[], &mut ctx).await.unwrap();
    tx.commit().await.unwrap();

    for id in ["e-art-to-epub", "e-epub-stays-epub"] {
        let (kind, content_type): (EntryKind, ContentType) = sqlx::query_as(
            "SELECT e.kind, ec.content_type
             FROM entries e
             INNER JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.id = ?",
        )
        .bind(id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(kind, EntryKind::Book, "{id} kind must converge to Book");
        assert_eq!(content_type, ContentType::Epub, "{id} content_type must converge to Epub");
    }

    let (edited_kind, edited_ct): (EntryKind, ContentType) = sqlx::query_as(
        "SELECT e.kind, ec.content_type
         FROM entries e
         INNER JOIN entry_content ec ON ec.entry_id = e.id
         WHERE e.id = 'e-epub-user-edited'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(edited_kind, EntryKind::Article);
    assert_eq!(edited_ct, ContentType::Article);
}
