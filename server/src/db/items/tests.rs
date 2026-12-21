use jiff::SignedDuration;
use roche_core::UtcDateTime;
use url::Url;

use super::*;
use crate::db::{
    ArchiveBatchScope, ConsumptionStatus, ContentType, Db, FeedType, ItemStatus, MediaType,
    ReadAtPatch,
};
use roche_core::identity::WANT_TO_READ_COLLECTION_ID;

#[tokio::test]
async fn test_unique_constraints_for_feed_and_manual_items() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let saved_url = Url::parse("https://example.com/saved").unwrap();
    let manual = NewItem {
        feed_id: None,
        title: "Saved Article",
        url: &saved_url,
        author: None,
        published_at: None,
        summary: None,
        content_type: ContentType::Article,
    };
    items.create(&manual).await.unwrap();
    assert!(items.create(&manual).await.is_err());

    let feed_url = Url::parse("https://example.com/feed").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, None, None).await.unwrap();
    let feed_item = NewItem {
        feed_id: Some(&feed.id),
        title: "Feed Article",
        url: &saved_url,
        author: None,
        published_at: None,
        summary: None,
        content_type: ContentType::Article,
    };
    items.create(&feed_item).await.unwrap();
    assert!(items.create(&feed_item).await.is_err());
}

#[tokio::test]
async fn test_manual_save_idempotency_and_media_orphan_retention_on_history_delete() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let url = Url::parse("https://example.com/essay").unwrap();
    let (saved1, _) =
        items.save_manual_with_tags(&url, "Initial Title", &["rust".to_owned()]).await.unwrap();
    assert_eq!(saved1.status, ItemStatus::Unread);

    // Re-saving while still `Unread` updates title/tags idempotently instead of failing UNIQUE constraint
    let (saved2, _) =
        items.save_manual_with_tags(&url, "Refined Title", &["systems".to_owned()]).await.unwrap();
    assert_eq!(saved2.id, saved1.id);
    assert_eq!(saved2.title, "Refined Title");
    assert_eq!(saved2.tag_names.0, vec!["rust".to_owned(), "systems".to_owned()]);

    // Dismissing then re-saving unarchives back to `Unread` cleanly
    items.dismiss(&saved1.id).await.unwrap();
    let (saved3, _) = items.save_manual_with_tags(&url, "Refined Title", &[]).await.unwrap();
    assert_eq!(saved3.id, saved1.id);
    assert_eq!(saved3.status, ItemStatus::Unread);

    // Attach local media + consumption history, then delete from Inbox:
    // `entry_media` row must survive until `MediaRepo::find_orphaned()` unlinks the disk file!
    db.media()
        .create(&saved1.id, MediaType::Thumbnail, "thumbnails/essay.jpg", Some(1024), None)
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&saved1.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    assert!(items.delete(&saved1.id).await.unwrap());
    assert!(items.get(&saved1.id).await.unwrap().is_none());
    let orphans = db.media().find_orphaned().await.unwrap();
    assert_eq!(orphans.len(), 1);
    assert_eq!(orphans[0].path, "thumbnails/essay.jpg");
}

#[tokio::test]
async fn test_fts5_search_stemming_phrases_ranking_and_trigger_sync() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let feed_url = Url::parse("https://example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(FeedType::Rss, &feed_url, Some("Systems Engineering Digest"), None)
        .await
        .unwrap();

    let url1 = Url::parse("https://example.com/1").unwrap();
    let (body_item, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url1,
            title: "Notes on Consensus",
            summary: Some("A brief overview of Raft and Paxos."),
            content_html: Some(
                "<p>Modern distributed systems rely on state machine replication and optimizing latency.</p>",
            ),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
        })
        .await
        .unwrap();

    let url2 = Url::parse("https://example.com/2").unwrap();
    let title_item = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Distributed Systems in Practice",
            url: &url2,
            author: Some("Leslie Lamport"),
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let results = items
        .list_filtered(&ItemFilter {
            search: Some("\"distributed systems\"".to_string()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(results.len(), 2);
    assert_eq!(results[0].id, title_item.id);
    assert_eq!(results[1].id, body_item.id);

    let stemmed = items
        .list_filtered(&ItemFilter { search: Some("optimize".to_string()), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(stemmed.len(), 1);
    assert_eq!(stemmed[0].id, body_item.id);

    let prefix = items
        .list_filtered(&ItemFilter { search: Some("lamp".to_string()), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(prefix.len(), 1);
    assert_eq!(prefix[0].id, title_item.id);

    let by_feed = items
        .list_filtered(&ItemFilter {
            search: Some("Engineering Digest".to_string()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(by_feed.len(), 1);
    assert_eq!(by_feed[0].id, title_item.id);

    items
        .backfill_metadata(&title_item.id, None, None, Some("Byzantine quorum verification"))
        .await
        .unwrap();
    let after_update = items
        .list_filtered(&ItemFilter { search: Some("byzantine".to_string()), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(after_update.len(), 1);
    assert_eq!(after_update[0].id, title_item.id);

    let special = items
        .list_filtered(&ItemFilter {
            search: Some("c++ \"unclosed AND OR NOT (foo:bar) -baz * ^".to_string()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert!(special.is_empty());

    db.feeds().delete(&feed.id).await.unwrap();
    let after_delete = items
        .list_filtered(&ItemFilter {
            search: Some("distributed".to_string()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(after_delete.len(), 1);
    assert_eq!(after_delete[0].id, body_item.id);
}

#[tokio::test]
async fn test_multi_token_search_across_tags_feed_title_and_backfill_activity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let feed_url = Url::parse("https://example.com/rust-weekly.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Rust Weekly"), None).await.unwrap();

    let url1 = Url::parse("https://example.com/async-closures").unwrap();
    let feed_item = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Stabilizing Async Closures",
            url: &url1,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.tags().add_named_to_item(&feed_item.id, "llm-inference").await.unwrap();

    for query in ["llm-inference", "#llm-inference"] {
        let by_tag = items
            .list_filtered(&ItemFilter { search: Some(query.to_string()), ..Default::default() })
            .await
            .unwrap();
        assert_eq!(by_tag.len(), 1);
        assert_eq!(by_tag[0].id, feed_item.id);
    }

    let cross_feed_item = items
        .list_filtered(&ItemFilter { search: Some("rust async".to_string()), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(cross_feed_item.len(), 1);
    assert_eq!(cross_feed_item[0].id, feed_item.id);

    let cross_tag_item = items
        .list_filtered(&ItemFilter {
            search: Some("#inference closures".to_string()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(cross_tag_item.len(), 1);
    assert_eq!(cross_tag_item[0].id, feed_item.id);

    let before_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let item_seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    items
        .backfill_metadata(&feed_item.id, Some("Updated Title"), Some("Niko"), Some("Deep dive"))
        .await
        .unwrap();
    let after_first_seq: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let item_seq_after_first: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(after_first_seq > before_seq);
    assert!(item_seq_after_first > item_seq_before);
    assert_eq!(item_seq_after_first, after_first_seq);

    items
        .backfill_metadata(&feed_item.id, Some("Updated Title"), Some("Niko"), Some("Deep dive"))
        .await
        .unwrap();
    let after_noop_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let item_seq_after_noop: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(after_noop_seq, after_first_seq);
    assert_eq!(item_seq_after_noop, item_seq_after_first);
}

#[tokio::test]
async fn test_default_published_sort_and_archive_batch() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let feed_url = Url::parse("https://example.com/archive.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Archive"), None).await.unwrap();

    let older_pub = UtcDateTime::parse_rfc3339("2013-04-21T08:00:00Z").unwrap();
    let newer_pub = UtcDateTime::parse_rfc3339("2026-11-06T22:00:00Z").unwrap();

    let url_new = Url::parse("https://example.com/2026-post").unwrap();
    let item_new = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Yesterday Post",
            url: &url_new,
            author: None,
            published_at: Some(newer_pub),
            summary: Some("Clean & fast summary"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let url_old = Url::parse("https://example.com/2013-post").unwrap();
    let item_old = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "2013 Post",
            url: &url_old,
            author: None,
            published_at: Some(older_pub),
            summary: Some("Old summary"),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let default_sorted = items.list_filtered(&ItemFilter::default()).await.unwrap();
    assert_eq!(default_sorted.len(), 2);
    assert_eq!(default_sorted[0].id, item_new.id);
    assert_eq!(default_sorted[1].id, item_old.id);

    let list_sorted = items.list(None, None, None).await.unwrap();
    assert_eq!(list_sorted[0].id, item_new.id);
    assert_eq!(list_sorted[1].id, item_old.id);

    let url_huge = Url::parse("https://example.com/huge-essay").unwrap();
    let huge_html = format!("<p>{}</p>", "a".repeat(70_000));
    let (huge_item, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url_huge,
            title: "Book-Length Essay",
            summary: Some("Short summary"),
            content_html: Some(&huge_html),
            thumbnail_url: Some("https://example.com/cover.jpg"),
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
        })
        .await
        .unwrap();
    let listed = items.list_filtered(&ItemFilter::default()).await.unwrap();
    let listed_huge = listed.iter().find(|i| i.id == huge_item.id).unwrap();
    assert!(listed_huge.content_html.is_none());
    assert_eq!(listed_huge.thumbnail_url.as_deref(), Some("https://example.com/cover.jpg"));
    let fetched_huge = items.get(&huge_item.id).await.unwrap().unwrap();
    assert_eq!(fetched_huge.content_html.as_deref(), Some(huge_html.as_str()));

    let metadata_only = items
        .list_filtered(&ItemFilter { include_content: Some(false), ..Default::default() })
        .await
        .unwrap();
    let meta_new = metadata_only.iter().find(|i| i.id == item_new.id).unwrap();
    assert!(meta_new.content_html.is_none());
    assert_eq!(meta_new.summary.as_deref(), Some("Clean & fast summary"));

    let custom_read_ts = UtcDateTime::parse_rfc3339("2026-03-31T09:30:00Z").unwrap();
    assert!(
        items
            .update(&item_new.id, None, None, None, ReadAtPatch::MarkRead(custom_read_ts))
            .await
            .unwrap()
    );
    let read_new = items.get(&item_new.id).await.unwrap().unwrap();
    assert_eq!(read_new.status, ItemStatus::Unread);
    assert_eq!(read_new.read_at, Some(custom_read_ts));
    // `count_unread` counts Feed Inbox unread items (`inbox_state = 'unread'`), excluding manual `want:read` items
    assert_eq!(items.count_unread().await.unwrap(), 2);

    let unread_only = items
        .list_filtered(&ItemFilter { is_read: Some(false), ..Default::default() })
        .await
        .unwrap();
    assert!(!unread_only.iter().any(|i| i.id == item_new.id));
    let read_only = items
        .list_filtered(&ItemFilter { is_read: Some(true), ..Default::default() })
        .await
        .unwrap();
    assert!(read_only.iter().any(|i| i.id == item_new.id));

    assert!(items.update(&item_new.id, None, None, None, ReadAtPatch::MarkUnread).await.unwrap());
    let unread_again = items.get(&item_new.id).await.unwrap().unwrap();
    assert!(unread_again.read_at.is_none());

    assert!(
        items
            .update(
                &item_new.id,
                Some(ItemStatus::Archived),
                None,
                None,
                ReadAtPatch::MarkRead(custom_read_ts),
            )
            .await
            .unwrap()
    );
    let archived_with_ts = items.get(&item_new.id).await.unwrap().unwrap();
    assert_eq!(archived_with_ts.status, ItemStatus::Archived);
    assert_eq!(archived_with_ts.read_at, Some(custom_read_ts));

    assert!(
        items
            .update(
                &item_new.id,
                Some(ItemStatus::Unread),
                None,
                None,
                ReadAtPatch::MarkRead(custom_read_ts),
            )
            .await
            .unwrap()
    );
    let restored_read = items.get(&item_new.id).await.unwrap().unwrap();
    assert_eq!(restored_read.status, ItemStatus::Unread);
    assert_eq!(restored_read.read_at, Some(custom_read_ts));

    // `AllUnread` / `Feed { unread_only: true }` archives items in Inbox even if `read_at` is set
    let before_archive_seq: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let scope =
        ArchiveBatchScope::from_request(&["   ".to_string()], Some(&feed.id), true).unwrap();
    let archived = items.archive_batch(&scope).await.unwrap();
    assert_eq!(archived, 2);
    assert_eq!(items.count_by_status(ItemStatus::Unread).await.unwrap(), 0);
    assert_eq!(items.count_by_status(ItemStatus::Archived).await.unwrap(), 2);
    let still_in_wtr = items.get(&huge_item.id).await.unwrap().unwrap();
    assert!(still_in_wtr.in_want_to_read);

    let updated_archived_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries WHERE id IN (?, ?) AND sync_seq > ?")
            .bind(&item_new.id)
            .bind(&item_old.id)
            .bind(before_archive_seq)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(updated_archived_count, 2);

    let huge_seq: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&huge_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(huge_seq <= before_archive_seq, "manual want-to-read item must not be mutated");
}

#[tokio::test]
async fn test_existing_ids_matches_live_reader_items() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    assert!(items.existing_ids(&[]).await.unwrap().is_empty());

    // Live feed inbox item
    let feed_url = Url::parse("https://example.com/existing-ids-feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Feed"), None).await.unwrap();
    let feed_item_url = Url::parse("https://example.com/feed-live").unwrap();
    let feed_item = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Live",
            url: &feed_item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Live manual Want-to-Read item
    let manual_url = Url::parse("https://example.com/manual-live").unwrap();
    let (manual_item, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &manual_url,
            title: "Manual Live",
            summary: None,
            content_html: Some("<p>body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
        })
        .await
        .unwrap();

    // Deleted item (must not be returned)
    let del_url = Url::parse("https://example.com/deleted-item").unwrap();
    let (deleted_item, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &del_url,
            title: "Deleted Item",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
        })
        .await
        .unwrap();
    assert!(items.delete(&deleted_item.id).await.unwrap());

    // Pure catalog work (non-reader Movie entry, must not be returned)
    let movie = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(crate::db::EntryKind::Movie),
            title: "Pure Movie".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Merged feed item (must not be returned)
    let dup_url = Url::parse("https://example.com/feed-dup").unwrap();
    let dup_item = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Dup Live",
            url: &dup_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.catalog().merge_entries(&dup_item.id, &feed_item.id).await.unwrap();

    let query_ids = vec![
        feed_item.id.clone(),
        feed_item.id.clone(), // duplicate
        manual_item.id.clone(),
        deleted_item.id.clone(),
        movie.id.clone(),
        dup_item.id.clone(),
        "nonexistent-id".to_owned(),
        "   ".to_owned(),
    ];
    let found = items.existing_ids(&query_ids).await.unwrap();
    assert_eq!(found.len(), 2);
    assert!(found.contains(&feed_item.id));
    assert!(found.contains(&manual_item.id));
    assert!(!found.contains(&deleted_item.id));
    assert!(!found.contains(&movie.id));
    assert!(!found.contains(&dup_item.id));
}

#[tokio::test]
async fn test_entry_has_catalog_history_escapes_like_wildcards() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    for (id, title) in
        [("item_1_a", "Item 1 A"), ("item_2_b", "Item 2 B"), ("item_1__", "Wildcard ID")]
    {
        catalog
            .upsert_entry(&crate::db::UpsertEntryInput {
                id: Some(id.to_owned()),
                kind: Some(crate::db::EntryKind::Article),
                title: title.to_owned(),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
    }
    catalog
        .append_comparison(None, &[vec!["item_1_a".to_owned()], vec!["item_2_b".to_owned()]], None)
        .await
        .unwrap();

    let mut conn = db.pool().acquire().await.unwrap();
    assert!(ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "item_1_a").await.unwrap());
    assert!(
        !ItemRepo::entry_has_catalog_history_in_tx(&mut conn, "item_1__").await.unwrap(),
        "SQLite LIKE wildcards in custom entry IDs must not falsely match other comparison entries"
    );
}

#[tokio::test]
async fn test_new_finished_dismissed_triage_semantics() {
    use crate::domain::{ConsumptionStatus, EntryTriageState, ItemStatusFilter, ProgressSource};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();
    let feed_url = Url::parse("https://example.com/triage-feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Triage Feed"), None).await.unwrap();

    let url_a = Url::parse("https://example.com/triage/a").unwrap();
    let item_a = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Article A",
            url: &url_a,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let url_b = Url::parse("https://example.com/triage/b").unwrap();
    let item_b = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Article B",
            url: &url_b,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let url_c = Url::parse("https://example.com/triage/c").unwrap();
    let item_c = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Episode C",
            url: &url_c,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();

    let url_d = Url::parse("https://example.com/triage/d").unwrap();
    let item_d = items
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Video D",
            url: &url_d,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();

    // All 4 start as New
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().unread_count, 4);
    assert_eq!(
        items
            .list_filtered(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap()
            .len(),
        4
    );

    // 1. Article A scrolled to 95% stays New; Dismiss never logs consumed
    assert!(
        items
            .update_with_source(
                &item_a.id,
                None,
                None,
                Some(0.95),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Reader),
            )
            .await
            .unwrap()
    );
    let a_mid = items.get(&item_a.id).await.unwrap().unwrap();
    assert_eq!(a_mid.triage_state(), EntryTriageState::New);
    assert!(!a_mid.is_finished);

    assert!(items.dismiss(&item_a.id).await.unwrap());
    let a_dismissed = items.get(&item_a.id).await.unwrap().unwrap();
    assert_eq!(a_dismissed.triage_state(), EntryTriageState::Dismissed);
    assert!(!a_dismissed.is_finished);
    assert!(a_dismissed.read_at.is_none());
    assert!(
        !db.catalog()
            .get_entry_detail(&item_a.id)
            .await
            .unwrap()
            .unwrap()
            .log_history
            .iter()
            .any(|l| l.status == ConsumptionStatus::Consumed)
    );

    // 2. Article B scrolled to 98% auto-Finishes
    assert!(
        items
            .update_with_source(
                &item_b.id,
                None,
                None,
                Some(0.98),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Reader),
            )
            .await
            .unwrap()
    );
    let b_finished = items.get(&item_b.id).await.unwrap().unwrap();
    assert_eq!(b_finished.triage_state(), EntryTriageState::Finished);
    assert!(b_finished.is_finished);

    // 3. Dismissing a Finished item deletes its consumed log (with tombstone) and moves to Dismissed
    assert!(items.dismiss(&item_b.id).await.unwrap());
    let b_after_dismiss = items.get(&item_b.id).await.unwrap().unwrap();
    assert_eq!(b_after_dismiss.triage_state(), EntryTriageState::Dismissed);
    assert!(!b_after_dismiss.is_finished);
    assert!(b_after_dismiss.read_progress < 0.01);
    assert!(
        !db.catalog()
            .get_entry_detail(&item_b.id)
            .await
            .unwrap()
            .unwrap()
            .log_history
            .iter()
            .any(|l| l.status == ConsumptionStatus::Consumed)
    );
    let log_tombstones: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'consumption_log'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(log_tombstones >= 1);

    // 4. Podcast Episode C: reader scroll never auto-Finishes; audio playback >= 98% auto-Finishes
    assert!(
        items
            .update_with_source(
                &item_c.id,
                None,
                None,
                Some(1.0),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Reader),
            )
            .await
            .unwrap()
    );
    assert_eq!(items.get(&item_c.id).await.unwrap().unwrap().triage_state(), EntryTriageState::New);

    assert!(
        items
            .update_with_source(
                &item_c.id,
                None,
                None,
                Some(0.98),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap()
    );
    assert_eq!(
        items.get(&item_c.id).await.unwrap().unwrap().triage_state(),
        EntryTriageState::Finished
    );

    // 5. Video D: progress 1.0 never auto-Finishes; explicit finish + unfinish transitions cleanly
    assert!(
        items
            .update_with_source(
                &item_d.id,
                None,
                None,
                Some(1.0),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Reader),
            )
            .await
            .unwrap()
    );
    assert_eq!(items.get(&item_d.id).await.unwrap().unwrap().triage_state(), EntryTriageState::New);

    assert!(items.finish_reader_item(&item_d.id, None).await.unwrap().is_some());
    assert_eq!(
        items.get(&item_d.id).await.unwrap().unwrap().triage_state(),
        EntryTriageState::Finished
    );
    assert!(items.unfinish_reader_item(&item_d.id).await.unwrap());
    let d_unfin = items.get(&item_d.id).await.unwrap().unwrap();
    assert_eq!(d_unfin.triage_state(), EntryTriageState::New);
    assert!(!d_unfin.is_finished);
    assert!(d_unfin.read_progress < 0.01);

    // 6. Filter partition: 1 New (D), 1 Finished (C), 2 Dismissed (A, B), 4 All
    assert_eq!(
        items
            .list_filtered(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap()
            .into_iter()
            .map(|i| i.id)
            .collect::<Vec<_>>(),
        vec![item_d.id.clone()]
    );
    assert_eq!(
        items
            .list_filtered(&ItemFilter {
                status: Some(ItemStatusFilter::Finished),
                ..Default::default()
            })
            .await
            .unwrap()
            .into_iter()
            .map(|i| i.id)
            .collect::<Vec<_>>(),
        vec![item_c.id.clone()]
    );
    let dismissed_ids: std::collections::HashSet<_> = items
        .list_filtered(&ItemFilter {
            status: Some(ItemStatusFilter::Dismissed),
            ..Default::default()
        })
        .await
        .unwrap()
        .into_iter()
        .map(|i| i.id)
        .collect();
    assert_eq!(dismissed_ids.len(), 2);
    assert!(dismissed_ids.contains(&item_a.id));
    assert!(dismissed_ids.contains(&item_b.id));
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().unread_count, 1);

    // 7. Batch Dismiss clears only remaining New items (D), never logs consumed, preserves Finished (C)
    let scope = ArchiveBatchScope::from_request(&[], Some(&feed.id), true).unwrap();
    assert_eq!(items.archive_batch(&scope).await.unwrap(), 1);
    assert_eq!(
        items.get(&item_d.id).await.unwrap().unwrap().triage_state(),
        EntryTriageState::Dismissed
    );
    assert_eq!(
        items.get(&item_c.id).await.unwrap().unwrap().triage_state(),
        EntryTriageState::Finished
    );
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().unread_count, 0);
}

#[tokio::test]
async fn test_list_filtered_sort_by_added_at() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let newer_pub = UtcDateTime::from_ymd_hms(2025, 5, 1, 0, 0, 0).unwrap();
    let older_pub = UtcDateTime::from_ymd_hms(2019, 1, 1, 0, 0, 0).unwrap();

    let item_a = items
        .create(&NewItem {
            feed_id: None,
            title: "Alpha Newer Pub Queued Earlier",
            url: &Url::parse("https://example.com/a-queued-earlier").unwrap(),
            author: None,
            published_at: Some(newer_pub),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let item_z = items
        .create(&NewItem {
            feed_id: None,
            title: "Zulu Older Pub Queued Later",
            url: &Url::parse("https://example.com/z-queued-later").unwrap(),
            author: None,
            published_at: Some(older_pub),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, &item_a.id, None).await.unwrap();
    db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, &item_z.id, None).await.unwrap();

    let added_earlier = UtcDateTime::from_ymd_hms(2026, 1, 1, 10, 0, 0).unwrap();
    let added_later = UtcDateTime::from_ymd_hms(2026, 1, 2, 10, 0, 0).unwrap();
    sqlx::query(
        "UPDATE collection_entries SET added_at = ? WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(added_earlier)
    .bind(WANT_TO_READ_COLLECTION_ID)
    .bind(&item_a.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "UPDATE collection_entries SET added_at = ? WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(added_later)
    .bind(WANT_TO_READ_COLLECTION_ID)
    .bind(&item_z.id)
    .execute(db.pool())
    .await
    .unwrap();

    let sorted = items
        .list_filtered(&ItemFilter {
            collection_id: Some(WANT_TO_READ_COLLECTION_ID.to_owned()),
            sort: Some(ItemSortField::AddedAt),
            ..Default::default()
        })
        .await
        .unwrap();
    let ids: Vec<&str> = sorted.iter().map(|i| i.id.as_str()).collect();
    assert_eq!(ids, vec![item_z.id.as_str(), item_a.id.as_str()]);

    // Without collection_id, ItemSortField::AddedAt falls back cleanly to created_at DESC.
    let fallback = items
        .list_filtered(&ItemFilter { sort: Some(ItemSortField::AddedAt), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(fallback.len(), 2);
}

#[tokio::test]
async fn test_unified_video_queueing_want_videos_lifecycle_and_fresh_db_add() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    // 1. Fresh DB: add_collection_entry("want:videos", ...) creates want:videos automatically
    let manual_vid_entry = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Video),
            title: "Catalog Video".to_owned(),
            url: Some("https://www.youtube.com/watch?v=catVid00001".to_owned()),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry("want:videos", &manual_vid_entry.id, None).await.unwrap();
    let wv = db.catalog().get_collection_summary("want:videos").await.unwrap();
    assert_eq!(wv.member_count, 1);

    // 2. save_manual_input_with_tags for ContentType::Video attaches to want:videos (NOT want:read)
    let vid_url = Url::parse("https://www.youtube.com/watch?v=savedVid002").unwrap();
    let (saved_vid, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &vid_url,
            title: "Saved Lecture",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Video,
            tags: &[],
        })
        .await
        .unwrap();
    assert!(saved_vid.in_want_to_read);
    assert_eq!(saved_vid.status, ItemStatus::Unread);
    assert_eq!(
        db.catalog().get_collection_summary(WANT_TO_READ_COLLECTION_ID).await.unwrap().member_count,
        0
    );
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 2);

    // 3. Video in want:videos stays Unread even with read_at set, and appears in ItemStatusFilter::Unread
    assert!(
        items
            .update(&saved_vid.id, None, None, None, ReadAtPatch::MarkRead(UtcDateTime::now()))
            .await
            .unwrap()
    );
    let read_vid = items.get(&saved_vid.id).await.unwrap().unwrap();
    assert!(read_vid.in_want_to_read);
    assert_eq!(read_vid.status, ItemStatus::Unread);
    let unread_list = items
        .list_filtered(&ItemFilter { status: Some(ItemStatusFilter::Unread), ..Default::default() })
        .await
        .unwrap();
    assert!(unread_list.iter().any(|i| i.id == saved_vid.id));

    // 4. Dismiss removes from want:videos; unarchive re-adds to want:videos; log_consumption removes from want:videos
    assert!(items.dismiss(&saved_vid.id).await.unwrap());
    let dismissed = items.get(&saved_vid.id).await.unwrap().unwrap();
    assert!(!dismissed.in_want_to_read);
    assert_eq!(dismissed.status, ItemStatus::Archived);
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 1);

    assert!(items.unarchive(&saved_vid.id).await.unwrap());
    let restored = items.get(&saved_vid.id).await.unwrap().unwrap();
    assert!(restored.in_want_to_read);
    assert_eq!(restored.status, ItemStatus::Unread);
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 2);

    let _ = db
        .catalog()
        .log_consumption(&saved_vid.id, crate::domain::ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    let consumed = items.get(&saved_vid.id).await.unwrap().unwrap();
    assert!(!consumed.in_want_to_read);
    assert_eq!(db.catalog().get_collection_summary("want:videos").await.unwrap().member_count, 1);
}

#[tokio::test]
async fn test_progress_source_video_auto_finish_rules() {
    use crate::domain::{EntryTriageState, FeedType, ProgressSource};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    // 1. Video PodcastEpisode: Reader scroll does NOT auto-finish; Video progress >= 0.98 DOES
    let pod_url = Url::parse("https://vidpod-db.example.com/feed.xml").unwrap();
    let pod_feed =
        db.feeds().create(FeedType::Podcast, &pod_url, Some("Video Pod"), None).await.unwrap();
    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel>
        <title>Video Pod</title>
        <item>
            <title>Video Ep</title>
            <guid>vid-db-1</guid>
            <link>https://vidpod-db.example.com/ep/1</link>
            <enclosure url="https://cdn.vidpod-db.example.com/ep1.mp4" length="1200000" type="video/mp4"/>
            <itunes:duration>15:00</itunes:duration>
        </item>
    </channel>
    </rss>"#;
    let batch = crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
    let ep_id = db.feeds().record_poll_batch(&pod_feed.id, &batch).await.unwrap()[0].0.clone();

    assert!(
        items
            .update_with_source(
                &ep_id,
                None,
                None,
                Some(1.0),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Reader),
            )
            .await
            .unwrap()
    );
    assert_eq!(items.get(&ep_id).await.unwrap().unwrap().triage_state(), EntryTriageState::New);

    assert!(
        items
            .update_with_source(
                &ep_id,
                None,
                None,
                Some(0.98),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Video),
            )
            .await
            .unwrap()
    );
    assert_eq!(
        items.get(&ep_id).await.unwrap().unwrap().triage_state(),
        EntryTriageState::Finished
    );

    // 2. Plain Video: Video progress 1.0 stays New (explicit Finish only)
    let vid_url = Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap();
    let plain_vid = items.save_manual_with_tags(&vid_url, "Plain Video", &[]).await.unwrap().0;
    assert!(
        items
            .update_with_source(
                &plain_vid.id,
                None,
                None,
                Some(1.0),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Video),
            )
            .await
            .unwrap()
    );
    let after = items.get(&plain_vid.id).await.unwrap().unwrap();
    assert!((after.read_progress - 1.0).abs() < 1e-6);
    assert!(!after.is_finished);
}

#[tokio::test]
async fn test_item_hydrates_feed_site_url_and_feed_thumbnail_url() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://feeds.feedburner.com/exampleblog").unwrap();
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                site_url: Some("https://exampleblog.org/"),
                title: Some("Example Blog"),
                description: None,
                poll_interval: 30,
                include_shorts: false,
                fetch_full_content: false,
                show_in_inbox: None,
                thumbnail_url: Some("https://exampleblog.org/apple-touch-icon.png"),
                podcast_settings: None,
            },
        )
        .await
        .unwrap();

    let item_url = Url::parse("https://exampleblog.org/posts/favicon-hydration").unwrap();
    let created = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Hydrated Post",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let fetched = db.items().get(&created.id).await.unwrap().unwrap();
    assert_eq!(fetched.feed_site_url.as_deref(), Some("https://exampleblog.org/"));
    assert_eq!(
        fetched.feed_thumbnail_url.as_deref(),
        Some("https://exampleblog.org/apple-touch-icon.png")
    );

    let listed = db.items().list(None, Some(&feed.id), None).await.unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].feed_site_url.as_deref(), Some("https://exampleblog.org/"));
    assert_eq!(
        listed[0].feed_thumbnail_url.as_deref(),
        Some("https://exampleblog.org/apple-touch-icon.png")
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_feed_show_in_inbox_filtering_counts_batch_dismiss_and_multi_feed() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = crate::service::RocheService::new(
        db.clone(),
        crate::ingest::OfflineFeedFetcher,
        crate::config::Config::default(),
    );

    let visible_url = Url::parse("https://visible.example.com/feed.xml").unwrap();
    let hidden_url = Url::parse("https://hidden.example.com/feed.xml").unwrap();

    let visible_feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &visible_url,
            crate::db::CreateFeedParams {
                title: Some("Visible Feed"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..crate::db::CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    let hidden_feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &hidden_url,
            crate::db::CreateFeedParams {
                title: Some("Hidden Feed"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..crate::db::CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    assert!(visible_feed.show_in_inbox);
    assert!(!hidden_feed.show_in_inbox);

    let a1 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&visible_feed.id),
            title: "Visible Only Post",
            url: &Url::parse("https://visible.example.com/p1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let b1 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&hidden_feed.id),
            title: "Hidden Only Quantum Post",
            url: &Url::parse("https://hidden.example.com/p1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    // Multi-feed item: attached to hidden feed FIRST (so fs_primary is hidden_feed),
    // then also linked to visible_feed.
    let shared = db
        .items()
        .create(&NewItem {
            feed_id: Some(&hidden_feed.id),
            title: "Shared Multi-Feed Post",
            url: &Url::parse("https://shared.example.com/p1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, '000000000000001-0001-local')",
    )
    .bind(&visible_feed.id)
    .bind(&shared.id)
    .bind(UtcDateTime::now() + SignedDuration::from_secs(10))
    .execute(db.pool())
    .await
    .unwrap();

    // 1. Item.feed_show_in_inbox hydration (including multi-feed item whose primary feed is hidden)
    let a1_loaded = db.items().get(&a1.id).await.unwrap().unwrap();
    let b1_loaded = db.items().get(&b1.id).await.unwrap().unwrap();
    let shared_loaded = db.items().get(&shared.id).await.unwrap().unwrap();
    assert!(a1_loaded.feed_show_in_inbox);
    assert!(!b1_loaded.feed_show_in_inbox);
    assert_eq!(shared_loaded.feed_id.as_deref(), Some(hidden_feed.id.as_str()));
    assert!(
        shared_loaded.feed_show_in_inbox,
        "multi-feed item must have feed_show_in_inbox = true when ANY linked feed shows in inbox"
    );

    // 2. Global inbox_only = true excludes hidden-only item, includes visible & multi-feed items
    let inbox_items = db
        .items()
        .list_filtered(&ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            inbox_only: Some(true),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    let inbox_ids: Vec<&str> = inbox_items.iter().map(|i| i.id.as_str()).collect();
    assert_eq!(inbox_ids.len(), 2);
    assert!(inbox_ids.contains(&a1.id.as_str()));
    assert!(inbox_ids.contains(&shared.id.as_str()));
    assert!(!inbox_ids.contains(&b1.id.as_str()));

    // 3. Global unread count excludes hidden-only item; per-feed unread_count still counts hidden feed
    assert_eq!(db.items().count_unread().await.unwrap(), 2);
    assert_eq!(db.feeds().get(&visible_feed.id).await.unwrap().unwrap().unread_count, 2);
    assert_eq!(db.feeds().get(&hidden_feed.id).await.unwrap().unwrap().unread_count, 2);

    // 4. Specific hidden feed view works BOTH with and without inbox_only = true!
    for inbox_only in [None, Some(true)] {
        let feed_view = db
            .items()
            .list_filtered(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                feed_id: Some(hidden_feed.id.clone()),
                inbox_only,
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        let ids: Vec<&str> = feed_view.iter().map(|i| i.id.as_str()).collect();
        assert_eq!(
            ids.len(),
            2,
            "hidden feed view must include its items for inbox_only={inbox_only:?}"
        );
        assert!(ids.contains(&b1.id.as_str()));
        assert!(ids.contains(&shared.id.as_str()));
    }

    // 5. Tag view, In Progress, and Workspace Search still include hidden-feed items
    let tag = db.tags().add_named_to_item(&b1.id, "deep-dive").await.unwrap();
    let tagged = db
        .items()
        .list_filtered(&ItemFilter { tag_id: Some(tag.id.clone()), ..ItemFilter::default() })
        .await
        .unwrap();
    assert_eq!(tagged.len(), 1);
    assert_eq!(tagged[0].id, b1.id);
    assert!(!tagged[0].feed_show_in_inbox);

    assert!(
        db.items()
            .update_with_source(&b1.id, None, None, Some(0.42), ReadAtPatch::Unchanged, None)
            .await
            .unwrap()
    );
    let in_progress = service.list_in_progress(Some(10)).await.unwrap();
    assert!(in_progress.iter().any(|row| row.entry_id() == b1.id));
    let search_res = service.search_workspace("Quantum", 10).await.unwrap();
    assert!(search_res.inbox_items.iter().any(|i| i.id == b1.id));

    // 6. ArchiveBatchScope::AllUnread dismisses visible + shared, NEVER hidden-only item B1
    let dismissed_all = db.items().archive_batch(&ArchiveBatchScope::AllUnread).await.unwrap();
    assert_eq!(dismissed_all, 2);
    assert_eq!(db.items().get(&a1.id).await.unwrap().unwrap().status, ItemStatus::Archived);
    assert_eq!(db.items().get(&shared.id).await.unwrap().unwrap().status, ItemStatus::Archived);
    assert_eq!(db.items().get(&b1.id).await.unwrap().unwrap().status, ItemStatus::Unread);
    assert_eq!(db.items().count_unread().await.unwrap(), 0);
    assert_eq!(db.feeds().get(&hidden_feed.id).await.unwrap().unwrap().unread_count, 1);

    // 7. ArchiveBatchScope::Feed { feed_id: hidden_feed.id } DOES dismiss hidden feed's unread items
    let dismissed_hidden = db
        .items()
        .archive_batch(&ArchiveBatchScope::Feed { feed_id: hidden_feed.id.clone() })
        .await
        .unwrap();
    assert_eq!(dismissed_hidden, 1);
    assert_eq!(db.items().get(&b1.id).await.unwrap().unwrap().status, ItemStatus::Archived);
    assert_eq!(db.feeds().get(&hidden_feed.id).await.unwrap().unwrap().unread_count, 0);
    assert_eq!(db.items().count_by_status(ItemStatus::Archived).await.unwrap(), 3);

    // 7b. Global inbox_only = true ALSO excludes hidden-only items for Dismissed and All,
    //     while specific feed_id = Some(hidden_feed.id) still returns them!
    for status in [ItemStatusFilter::Dismissed, ItemStatusFilter::All] {
        let global_filtered = db
            .items()
            .list_filtered(&ItemFilter {
                status: Some(status),
                inbox_only: Some(true),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        let global_ids: Vec<&str> = global_filtered.iter().map(|i| i.id.as_str()).collect();
        assert!(
            !global_ids.contains(&b1.id.as_str()),
            "global inbox_only must exclude hidden-only item for status={status:?}"
        );
        assert!(global_ids.contains(&a1.id.as_str()));
        assert!(global_ids.contains(&shared.id.as_str()));

        let specific_hidden = db
            .items()
            .list_filtered(&ItemFilter {
                status: Some(status),
                feed_id: Some(hidden_feed.id.clone()),
                inbox_only: Some(true),
                ..ItemFilter::default()
            })
            .await
            .unwrap();
        assert!(
            specific_hidden.iter().any(|i| i.id == b1.id),
            "specific hidden feed view must include b1 for status={status:?}"
        );
    }

    // 7c. Manual saved item (feed_id: None) hydrates feed_show_in_inbox == false
    let manual_url = Url::parse("https://manual-saved.example.com/essay").unwrap();
    let (manual_item, _) =
        db.items().save_manual_with_tags(&manual_url, "Manual Essay", &[]).await.unwrap();
    assert!(!manual_item.feed_show_in_inbox);
    assert!(!db.items().get(&manual_item.id).await.unwrap().unwrap().feed_show_in_inbox);

    // 8. Toggling hidden feed back to show_in_inbox = true immediately surfaces new unread items
    let b2 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&hidden_feed.id),
            title: "Hidden Then Shown Post",
            url: &Url::parse("https://hidden.example.com/p2").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert_eq!(db.items().count_unread().await.unwrap(), 0);
    assert!(!db.items().get(&b2.id).await.unwrap().unwrap().feed_show_in_inbox);

    // Pausing (is_active = 0) composes cleanly with show_in_inbox = false (still excluded)
    // and with show_in_inbox = true (still visible in global Inbox until dismissed).
    assert!(db.feeds().archive(&hidden_feed.id).await.unwrap());
    assert_eq!(db.items().count_unread().await.unwrap(), 0);
    assert!(
        db.items()
            .list_filtered(&ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                inbox_only: Some(true),
                ..ItemFilter::default()
            })
            .await
            .unwrap()
            .is_empty()
    );

    assert!(
        db.feeds()
            .update_with_options(
                &hidden_feed.id,
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                Some(true),
                None,
                None,
            )
            .await
            .unwrap()
    );
    let paused_visible = db.feeds().get(&hidden_feed.id).await.unwrap().unwrap();
    assert!(!paused_visible.is_active);
    assert!(paused_visible.show_in_inbox);
    assert_eq!(db.items().count_unread().await.unwrap(), 1);
    assert!(db.items().get(&b2.id).await.unwrap().unwrap().feed_show_in_inbox);
    let after_toggle = db
        .items()
        .list_filtered(&ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            inbox_only: Some(true),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(after_toggle.len(), 1);
    assert_eq!(after_toggle[0].id, b2.id);
}

#[tokio::test]
async fn test_manual_resave_with_content_html_clears_fetch_error() {
    use roche_core::fetch_error::{
        ArticleFetchError, ArticleFetchErrorKind, extract_fetch_error_from_value,
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url = Url::parse("https://example.com/resave-clears-error").unwrap();
    let (saved, _) = db.items().save_manual_with_tags(&url, "Initial Save", &[]).await.unwrap();
    let err = ArticleFetchError {
        kind: ArticleFetchErrorKind::BotChallenge,
        message: "Blocked by Cloudflare anti-bot challenge.".to_owned(),
        status: Some(403),
        provider: Some("Cloudflare".to_owned()),
        at: None,
    };
    assert!(db.items().record_fetch_error(&saved.id, &err).await.unwrap());
    let before = db.catalog().get_entry(&saved.id).await.unwrap().unwrap();
    assert!(extract_fetch_error_from_value(Some(&before.metadata)).is_some());

    let (resaved, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url,
            title: "Recovered Article",
            summary: Some("Now with body"),
            content_html: Some("<p>Full article HTML arrived.</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
        })
        .await
        .unwrap();
    assert_eq!(resaved.id, saved.id);

    let after = db.catalog().get_entry(&saved.id).await.unwrap().unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&after.metadata)).is_none(),
        "re-saving manual item with content_html must clear fetch_error"
    );
}
