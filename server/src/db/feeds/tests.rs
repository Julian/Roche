use roche_core::UtcDateTime;
use url::Url;

use crate::{
    db::{
        ConsumptionStatus, ContentType, CreateFeedParams, Db, EntryKind, FeedType, NewItem,
        PollBatch, PollItemCandidate, UpdateFeedParams,
    },
    domain::OpmlOutline,
};

#[tokio::test]
async fn test_polling_backoff_and_cascade_delete() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_repo = db.feeds();

    let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
    let feed = feed_repo.create(FeedType::Rss, &feed_url, Some("Example"), None).await.unwrap();
    assert_eq!(feed.consecutive_failures, 0);

    let active = feed_repo.get_active_for_cooperative_polling().await.unwrap();
    assert_eq!(active.len(), 1);
    assert_eq!(active[0].unread_count, 0);

    // `get_active_for_cooperative_polling` returns all active feeds so `should_peer_poll_feed`
    // is the single source of truth; `mark_error` increments `consecutive_failures` up to cap.
    feed_repo.mark_error(&feed.id, "timeout").await.unwrap();
    let after_err1 = feed_repo.get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_err1.consecutive_failures, 1);
    assert_eq!(after_err1.last_error.as_deref(), Some("timeout"));
    assert_eq!(after_err1.last_error_by.as_deref(), Some("server"));

    let active_after_err = feed_repo.get_active_for_cooperative_polling().await.unwrap();
    assert_eq!(active_after_err.len(), 1);
    assert_eq!(active_after_err[0].consecutive_failures, 1);

    // Increment past cap -> capped at MAX_CONSECUTIVE_FAILURES (20).
    for _ in 0..25 {
        feed_repo.mark_error(&feed.id, "still failing").await.unwrap();
    }
    let capped = feed_repo.get(&feed.id).await.unwrap().unwrap();
    assert_eq!(capped.consecutive_failures, roche_core::hrw::MAX_CONSECUTIVE_FAILURES);

    // Poll success resets consecutive_failures, last_error, last_error_by.
    feed_repo
        .record_poll_batch(
            &feed.id,
            &crate::db::PollBatch {
                title: Some("Example".to_owned()),
                ..crate::db::PollBatch::default()
            },
        )
        .await
        .unwrap();
    let recovered = feed_repo.get(&feed.id).await.unwrap().unwrap();
    assert_eq!(recovered.consecutive_failures, 0);
    assert!(recovered.last_error.is_none());
    assert!(recovered.last_error_by.is_none());

    let item_url = Url::parse("https://example.com/1").unwrap();
    let item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Cascaded Item",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    assert!(feed_repo.delete(&feed.id).await.unwrap());
    assert!(db.items().get(&item.id).await.unwrap().is_none());
}

#[tokio::test]
async fn test_archive_feed_stops_polling_and_preserves_items() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_repo = db.feeds();

    let feed_url = Url::parse("https://example.com/archive-feed.xml").unwrap();
    let feed =
        feed_repo.create(FeedType::Rss, &feed_url, Some("Archivable Feed"), None).await.unwrap();

    let item_url = Url::parse("https://example.com/archive-item-1").unwrap();
    let item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Preserved Item",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Accumulate failures before archiving so we can verify unarchive & re-subscribe reset them.
    feed_repo.mark_error(&feed.id, "500").await.unwrap();
    feed_repo.mark_error(&feed.id, "500").await.unwrap();
    assert_eq!(feed_repo.get(&feed.id).await.unwrap().unwrap().consecutive_failures, 2);

    assert!(feed_repo.archive(&feed.id).await.unwrap());
    let archived_feed = feed_repo.get(&feed.id).await.unwrap().unwrap();
    assert!(!archived_feed.is_active);
    assert_eq!(archived_feed.unread_count, 1);

    let active = feed_repo.get_active_for_cooperative_polling().await.unwrap();
    assert!(active.is_empty());

    let preserved = db.items().get(&item.id).await.unwrap().unwrap();
    assert_eq!(preserved.title, "Preserved Item");

    assert!(feed_repo.unarchive(&feed.id).await.unwrap());
    let unarchived_feed = feed_repo.get(&feed.id).await.unwrap().unwrap();
    assert!(unarchived_feed.is_active);
    assert_eq!(unarchived_feed.consecutive_failures, 0);
    assert!(unarchived_feed.last_error.is_none());
    assert!(unarchived_feed.last_error_by.is_none());
    let active_after = feed_repo.get_active_for_cooperative_polling().await.unwrap();
    assert_eq!(active_after.len(), 1);

    feed_repo.mark_error(&feed.id, "503").await.unwrap();
    feed_repo.mark_error(&feed.id, "503").await.unwrap();
    feed_repo.mark_error(&feed.id, "503").await.unwrap();
    assert!(feed_repo.archive(&feed.id).await.unwrap());
    let resubscribed =
        feed_repo.create(FeedType::Rss, &feed_url, Some("Resubscribed Title"), None).await.unwrap();
    assert_eq!(resubscribed.id, feed.id);
    assert!(resubscribed.is_active);
    assert_eq!(resubscribed.title.as_deref(), Some("Resubscribed Title"));
    assert_eq!(resubscribed.unread_count, 1);
    assert_eq!(resubscribed.consecutive_failures, 0);
    assert!(resubscribed.last_error.is_none());
    assert!(resubscribed.last_error_by.is_none());
}

#[tokio::test]
async fn test_import_outlines_unarchives_archived_feed_and_records_activity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_repo = db.feeds();

    let renamed_url = Url::parse("https://example.com/custom-title.xml").unwrap();
    let renamed_feed =
        feed_repo.create(FeedType::Rss, &renamed_url, Some("My Custom Title"), None).await.unwrap();

    let item_url = Url::parse("https://example.com/item-1").unwrap();
    db.items()
        .create(&NewItem {
            feed_id: Some(&renamed_feed.id),
            title: "Existing Item",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let untitled_url = Url::parse("https://example.com/untitled.xml").unwrap();
    let untitled_feed = feed_repo.create(FeedType::Rss, &untitled_url, None, None).await.unwrap();

    feed_repo.mark_error(&renamed_feed.id, "upstream 502").await.unwrap();
    feed_repo.mark_error(&renamed_feed.id, "upstream 502").await.unwrap();
    assert!(feed_repo.archive(&renamed_feed.id).await.unwrap());
    assert!(feed_repo.archive(&untitled_feed.id).await.unwrap());

    let before_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let canon_variant_url = Url::parse("HTTPS://EXAMPLE.COM:443/custom-title.xml").unwrap();

    let imported = feed_repo
        .import_outlines(
            vec![
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: canon_variant_url,
                    html_url: None,
                    title: Some("OPML Title".to_string()),
                    show_in_inbox: true,
                    explicit_feed_type: false,
                },
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: untitled_url,
                    html_url: None,
                    title: Some("Backfilled Title".to_string()),
                    show_in_inbox: true,
                    explicit_feed_type: false,
                },
            ],
            30,
        )
        .await
        .unwrap();

    assert_eq!(imported.len(), 2);
    assert_eq!(imported[0].id, renamed_feed.id);
    assert!(imported[0].is_active);
    assert_eq!(imported[0].title.as_deref(), Some("My Custom Title"));
    assert_eq!(imported[0].unread_count, 1);
    assert_eq!(imported[0].consecutive_failures, 0);
    assert!(imported[0].last_error.is_none());
    assert!(imported[0].last_error_by.is_none());

    assert_eq!(imported[1].id, untitled_feed.id);
    assert!(imported[1].is_active);
    assert_eq!(imported[1].title.as_deref(), Some("Backfilled Title"));

    let updated_feeds: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries WHERE id IN (?, ?) AND sync_seq > ?")
            .bind(&renamed_feed.id)
            .bind(&untitled_feed.id)
            .bind(before_seq)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(updated_feeds, 2);
}

#[tokio::test]
async fn test_poll_batch_with_audio_enclosure_keeps_rss_feed_type() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://blog.example.com/feed").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Newsletter Blog"), None).await.unwrap();

    let batch = PollBatch {
        title: Some("Newsletter Blog".to_owned()),
        description: Some("Mostly text".to_owned()),
        language: Some("en".to_owned()),
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            PollItemCandidate {
                title: "Written Essay".to_owned(),
                url: Url::parse("https://blog.example.com/p/essay").unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Text".to_owned(),
                content_html: Some("<p>Text</p>".to_owned()),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
            PollItemCandidate {
                title: "Audio Discussion".to_owned(),
                url: Url::parse("https://blog.example.com/p/audio").unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Audio".to_owned(),
                content_html: Some("<p>Audio</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some("https://cdn.example.com/discussion.mp3".to_owned()),
                video_url: None,
                duration: Some(900),
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
        ],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    assert_eq!(inserted.len(), 2);

    let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(updated_feed.feed_type, FeedType::Rss);
    let feed_entry = db.catalog().get_entry(&feed.id).await.unwrap().unwrap();
    assert_eq!(feed_entry.kind, EntryKind::Publication);

    let audio_item = db.items().get(&inserted[1].0).await.unwrap().unwrap();
    assert_eq!(audio_item.content_type, ContentType::Article);
    assert_eq!(audio_item.entry_kind, EntryKind::Article);
    assert_eq!(audio_item.audio_url.as_deref(), Some("https://cdn.example.com/discussion.mp3"));
    assert_eq!(audio_item.duration, Some(900));
}

#[tokio::test]
async fn test_toggle_feed_type_rss_podcast_reclassifies_audio_items_only() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://hybrid.example.com/feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Hybrid Feed"), None).await.unwrap();

    let mk_item =
        |title: &str, url: &str, audio: Option<(&str, i64)>, ct: ContentType| PollItemCandidate {
            title: title.to_owned(),
            url: Url::parse(url).unwrap(),
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: title.to_owned(),
            content_html: Some(format!("<p>{title}</p>")),
            thumbnail_url: None,
            audio_url: audio.map(|(u, _)| u.to_owned()),
            video_url: None,
            duration: audio.map(|(_, d)| d),
            podcast_meta: None,
            content_type: ct,
            has_shared_url: false,
        };
    let batch = PollBatch {
        title: Some("Hybrid Feed".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            mk_item("Plain Text", "https://hybrid.example.com/text", None, ContentType::Article),
            mk_item(
                "Narrated Essay",
                "https://hybrid.example.com/audio-post",
                Some(("https://cdn.hybrid.example.com/post.mp3", 1200)),
                ContentType::Article,
            ),
            mk_item(
                "Video With Audio Track",
                "https://youtube.com/watch?v=abc123def45",
                Some(("https://cdn.hybrid.example.com/video-audio.mp3", 600)),
                ContentType::Video,
            ),
        ],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    let text_id = &inserted[0].0;
    let narrated_id = &inserted[1].0;
    let video_id = &inserted[2].0;

    // Toggle RSS -> Podcast
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams {
                    feed_type: Some(FeedType::Podcast),
                    ..UpdateFeedParams::default()
                },
            )
            .await
            .unwrap()
    );
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);
    assert_eq!(db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind, EntryKind::Podcast);

    let ep = db.items().get(narrated_id).await.unwrap().unwrap();
    assert_eq!(ep.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(ep.content_type, ContentType::Audio);
    assert_eq!(ep.audio_url.as_deref(), Some("https://cdn.hybrid.example.com/post.mp3"));
    assert_eq!(ep.duration, Some(1200));

    let text = db.items().get(text_id).await.unwrap().unwrap();
    assert_eq!(text.entry_kind, EntryKind::Article);
    assert_eq!(text.content_type, ContentType::Article);

    // Non-article (Video) item must NOT be corrupted to content_type=audio on RSS -> Podcast
    let video = db.items().get(video_id).await.unwrap().unwrap();
    assert_eq!(video.entry_kind, EntryKind::Video);
    assert_eq!(video.content_type, ContentType::Video);

    // Toggle Podcast -> RSS: preserves audio_url + duration while reverting to Article
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { feed_type: Some(FeedType::Rss), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
    assert_eq!(
        db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind,
        EntryKind::Publication
    );

    let reverted = db.items().get(narrated_id).await.unwrap().unwrap();
    assert_eq!(reverted.entry_kind, EntryKind::Article);
    assert_eq!(reverted.content_type, ContentType::Article);
    assert_eq!(reverted.audio_url.as_deref(), Some("https://cdn.hybrid.example.com/post.mp3"));
    assert_eq!(reverted.duration, Some(1200));
}

#[tokio::test]
async fn test_backfill_rss_audio_enclosure_bumps_entry_hlc() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://backfill.example.com/feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Backfill Blog"), None).await.unwrap();
    let item_url = Url::parse("https://backfill.example.com/p/post-1").unwrap();

    let initial_batch = PollBatch {
        title: Some("Backfill Blog".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Essay".to_owned(),
            url: item_url.clone(),
            guid: None,
            creators: vec!["Author".to_owned()],
            published_at: None,
            summary: "Summary".to_owned(),
            content_html: Some("<p>Body</p>".to_owned()),
            thumbnail_url: Some("https://backfill.example.com/thumb.jpg".to_owned()),
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
    let item_id = inserted[0].0.clone();
    let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&item_id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    let backfill_batch = PollBatch {
        title: Some("Backfill Blog".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Essay".to_owned(),
            url: item_url,
            guid: None,
            creators: vec!["Author".to_owned()],
            published_at: None,
            summary: "Summary".to_owned(),
            content_html: Some("<p>Body</p>".to_owned()),
            thumbnail_url: Some("https://backfill.example.com/thumb.jpg".to_owned()),
            audio_url: Some("https://cdn.backfill.example.com/post-1.mp3".to_owned()),
            video_url: None,
            duration: Some(1500),
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };
    let reinserted = db.feeds().record_poll_batch(&feed.id, &backfill_batch).await.unwrap();
    assert!(reinserted.is_empty());

    let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&item_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        hlc_after > hlc_before,
        "backfilling RSS audio enclosure must advance entries.hlc ({hlc_after} > {hlc_before})"
    );
    let item = db.items().get(&item_id).await.unwrap().unwrap();
    assert_eq!(item.entry_kind, EntryKind::Article);
    assert_eq!(item.content_type, ContentType::Article);
    assert_eq!(item.audio_url.as_deref(), Some("https://cdn.backfill.example.com/post-1.mp3"));
    assert_eq!(item.duration, Some(1500));
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_update_feed_url_preserves_id_dedups_items_migrates_tombstones_and_blocks_conflicts() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let old_url = Url::parse("https://oldblog.example.com/rss.xml").unwrap();
    let new_url = Url::parse("https://newblog.example.com/atom.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &old_url, Some("Systems Blog"), None).await.unwrap();

    let post1_url = Url::parse("https://blog.example.com/posts/1").unwrap();
    let post2_url = Url::parse("https://blog.example.com/posts/2").unwrap();
    let initial_batch = PollBatch {
        title: Some("Systems Blog".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            PollItemCandidate {
                title: "Post 1".to_owned(),
                url: post1_url,
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Summary 1".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
            PollItemCandidate {
                title: "Post 2".to_owned(),
                url: post2_url,
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Summary 2".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
        ],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
    assert_eq!(inserted.len(), 2);
    let post1_id = inserted[0].0.clone();
    let post2_id = inserted[1].0.clone();

    // Hard-delete post 2 (creating a feed-scoped item tombstone) and record a poll error.
    assert!(db.items().delete(&post2_id).await.unwrap());
    db.feeds().mark_error(&feed.id, "404 Not Found").await.unwrap();
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().last_error.as_deref(),
        Some("404 Not Found")
    );

    // Update feed URL: preserves collection_id, clears poll state & error, updates identifier, migrates tombstone.
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { url: Some(&new_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let updated = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(updated.id, feed.id);
    assert_eq!(updated.url, new_url);
    assert!(updated.last_polled.is_none());
    assert!(updated.last_error.is_none());
    assert_eq!(updated.consecutive_failures, 0);

    let idents: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_url'",
    )
    .bind(&feed.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(idents, vec![super::feed_natural_key(new_url.as_str())]);

    // Re-polling the new URL with both old posts deduplicates post 1 and suppresses deleted post 2.
    let repoll = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
    assert!(repoll.is_empty());
    assert!(db.items().get(&post1_id).await.unwrap().is_some());
    assert!(db.items().get(&post2_id).await.unwrap().is_none());
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().unread_count, 1);

    // Re-subscribing to old_url creates a separate feed instead of colliding on det(old_url).
    let other_feed =
        db.feeds().create(FeedType::Rss, &old_url, Some("Resubscribed Old"), None).await.unwrap();
    assert_ne!(other_feed.id, feed.id);
    assert_eq!(other_feed.url, old_url);

    // Updating other_feed to new_url fails with DbError::Conflict.
    let conflict = db
        .feeds()
        .update_with_options(
            &other_feed.id,
            UpdateFeedParams { url: Some(&new_url), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap_err();
    assert!(matches!(conflict, crate::db::DbError::Conflict(_)));

    // Case-sensitive paths remain distinct feeds, and deleting an unmoved feed emits both URL & ID tombstones.
    let case_upper = Url::parse("https://case.example.com/FeedA").unwrap();
    let case_lower = Url::parse("https://case.example.com/feeda").unwrap();
    let upper_feed =
        db.feeds().create(FeedType::Rss, &case_upper, Some("Upper"), None).await.unwrap();
    let lower_feed =
        db.feeds().create(FeedType::Rss, &case_lower, Some("Lower"), None).await.unwrap();
    assert_ne!(upper_feed.id, lower_feed.id);
    assert!(db.feeds().delete(&upper_feed.id).await.unwrap());
    let tomb_keys: Vec<String> =
        sqlx::query_scalar("SELECT natural_key FROM sync_tombstones WHERE entity_type = 'feed'")
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert!(tomb_keys.contains(&super::feed_natural_key(case_upper.as_str())));
    assert!(tomb_keys.contains(&upper_feed.id));
}

#[tokio::test]
async fn test_poll_html_backfill_treats_unicode_whitespace_only_content_as_empty() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://nbsp.example.com/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("NBSP"), None).await.unwrap();
    let post_url = Url::parse("https://nbsp.example.com/p/1").unwrap();

    // 5 NBSP codepoints = 10 UTF-8 bytes, but `str::trim().len() == 0`.
    let ws_batch = PollBatch {
        title: Some("NBSP".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Post".to_owned(),
            url: post_url.clone(),
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: String::new(),
            content_html: Some("\u{00A0}\u{00A0}\u{00A0}\u{00A0}\u{00A0}".to_owned()),
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &ws_batch).await.unwrap();
    let item_id = inserted[0].0.clone();

    // 9-byte incoming HTML is shorter in raw bytes (9 < 10) yet richer than blank Unicode whitespace.
    let richer_batch = PollBatch {
        title: Some("NBSP".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Post".to_owned(),
            url: post_url,
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: String::new(),
            content_html: Some("<p>hi</p>".to_owned()),
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };
    let reinserted = db.feeds().record_poll_batch(&feed.id, &richer_batch).await.unwrap();
    assert!(reinserted.is_empty());
    let item = db.items().get(&item_id).await.unwrap().unwrap();
    assert_eq!(item.content_html.as_deref(), Some("<p>hi</p>"));
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_reverse_order_board_finish_and_dismiss_dedup_when_feed_polls_later() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(
        roche_core::boards::HackerNewsSection::Top,
    );
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();

    let finished_story_url = "https://blog.example.com/posts/finished-on-hn";
    let dismissed_story_url = "https://blog.example.com/posts/dismissed-on-hn";
    db.boards()
        .record_poll_batch(
            &board.id,
            &crate::db::BoardPollBatch {
                items: vec![
                    crate::db::BoardPollCandidate {
                        external_id: "501".to_owned(),
                        rank: 1,
                        title: "Finished On HN".to_owned(),
                        url: finished_story_url.to_owned(),
                        discussion_url: Some("https://news.ycombinator.com/item?id=501".to_owned()),
                        author: Some("alice".to_owned()),
                        domain: Some("blog.example.com".to_owned()),
                        published_at: None,
                        score: Some(100),
                        comment_count: Some(25),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    },
                    crate::db::BoardPollCandidate {
                        external_id: "502".to_owned(),
                        rank: 2,
                        title: "Dismissed On HN".to_owned(),
                        url: dismissed_story_url.to_owned(),
                        discussion_url: Some("https://news.ycombinator.com/item?id=502".to_owned()),
                        author: Some("bob".to_owned()),
                        domain: Some("blog.example.com".to_owned()),
                        published_at: None,
                        score: Some(80),
                        comment_count: Some(10),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    },
                ],
            },
        )
        .await
        .unwrap();

    // 1. User finishes story 501 directly on HN board (creates entry with inbox_state='none' + consumed log)
    //    and dismisses story 502 on HN board (creates board_item_states.dismissed_at, no entry yet).
    let item_501 = db.boards().get_item(&board.id, "501").await.unwrap().unwrap();
    let promoted = db
        .boards()
        .promote_item_to_entry(
            &board,
            &item_501,
            &crate::db::BoardPromoteContent::default(),
            &crate::db::BoardPromoteAction::Finish { notes: None },
        )
        .await
        .unwrap();
    assert_eq!(promoted.item.inbox_state, crate::db::InboxState::None);
    assert!(promoted.item.is_finished);

    let _ = db.boards().dismiss_item(&board.id, "502").await.unwrap();

    // 2. Later, user's RSS feed polls both URLs with tracking/www variants.
    let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("My Blog"), None).await.unwrap();
    let batch = PollBatch {
        title: Some("My Blog".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            PollItemCandidate {
                title: "Finished On HN".to_owned(),
                url: Url::parse(
                    "https://www.blog.example.com/posts/finished-on-hn/?utm_source=rss",
                )
                .unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Full RSS summary".to_owned(),
                content_html: Some("<p>RSS body</p>".to_owned()),
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
            PollItemCandidate {
                title: "Dismissed On HN".to_owned(),
                url: Url::parse("https://blog.example.com/posts/dismissed-on-hn?utm_medium=feed")
                    .unwrap(),
                guid: None,
                creators: Vec::new(),
                published_at: None,
                summary: "Dismissed summary".to_owned(),
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                duration: None,
                podcast_meta: None,
                content_type: ContentType::Article,
                has_shared_url: false,
            },
        ],
    };
    let inserted_items = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    assert!(
        inserted_items.is_empty(),
        "board-dismissed items must not be counted as newly unread or queued for enrichment"
    );

    // 3. Finished story was deduplicated into the exact promoted entry, linked to feed,
    //    transitioned to inbox_state='dismissed' with is_finished=true (NOT unread!).
    let finished_after = db.items().get(&promoted.entry_id).await.unwrap().unwrap();
    assert_eq!(finished_after.feed_id.as_deref(), Some(feed.id.as_str()));
    assert!(finished_after.is_finished);
    assert_eq!(finished_after.inbox_state, crate::db::InboxState::Dismissed);

    // No duplicate entries created for the finished story!
    let finished_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM entries WHERE url_match_key = 'https://blog.example.com/posts/finished-on-hn'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(finished_count, 1);

    // 4. Story dismissed on HN before feed poll arrived already Dismissed (not unread)!
    assert_eq!(db.items().count_unread().await.unwrap(), 0);
    let feed_items = db.items().list(None, Some(&feed.id), None).await.unwrap();
    assert_eq!(feed_items.len(), 2);
    let dismissed_item = feed_items.iter().find(|i| i.title == "Dismissed On HN").unwrap();
    assert_eq!(dismissed_item.inbox_state, crate::db::InboxState::Dismissed);
    assert!(!dismissed_item.is_finished);

    // 5. Existing inbox_state='none' entry with stale read_at transitions to unread with
    //    read_at cleared when polled in a subscribed feed!
    let manual_url = Url::parse("https://blog.example.com/posts/manual-saved").unwrap();
    let manual = db
        .items()
        .create(&crate::db::NewItem {
            feed_id: None,
            title: "Manually Saved",
            url: &manual_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let stale_read_at = roche_core::UtcDateTime::now();
    sqlx::query("UPDATE entry_state SET inbox_state = 'none', read_at = ? WHERE entry_id = ?")
        .bind(stale_read_at)
        .bind(&manual.id)
        .execute(db.pool())
        .await
        .unwrap();
    let manual_batch = PollBatch {
        title: Some("My Blog".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Manually Saved".to_owned(),
            url: Url::parse("https://www.blog.example.com/posts/manual-saved/?utm_source=rss")
                .unwrap(),
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: "Summary".to_owned(),
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };
    let _ = db.feeds().record_poll_batch(&feed.id, &manual_batch).await.unwrap();
    let manual_after = db.items().get(&manual.id).await.unwrap().unwrap();
    assert_eq!(manual_after.inbox_state, crate::db::InboxState::Unread);
    assert!(manual_after.read_at.is_none());
}

#[tokio::test]
async fn test_feed_thumbnail_url_returned_and_cleared_on_url_change_and_playlist_clears_channel_metadata()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let first_channel_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCAAAAAAAAAAAAAAAAAAAAAA")
            .unwrap();
    let second_channel_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCBBBBBBBBBBBBBBBBBBBBBB")
            .unwrap();
    let playlist_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?playlist_id=PL1234567890abcdef")
            .unwrap();
    let avatar_a = "https://yt3.googleusercontent.com/ytc/avatar-a=s900";

    let created = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &first_channel_url,
            CreateFeedParams {
                title: Some("Channel A"),
                poll_interval: 30,
                thumbnail_url: Some(avatar_a),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(created.thumbnail_url.as_deref(), Some(avatar_a));

    let fetched = db.feeds().get(&created.id).await.unwrap().unwrap();
    assert_eq!(fetched.thumbnail_url.as_deref(), Some(avatar_a));

    let listed = db.feeds().list().await.unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].thumbnail_url.as_deref(), Some(avatar_a));

    let active = db.feeds().get_active_for_cooperative_polling().await.unwrap();
    assert_eq!(active.len(), 1);
    assert_eq!(active[0].thumbnail_url.as_deref(), Some(avatar_a));

    // Switching to another channel without a new avatar must clear stale `thumbnail_url`
    let updated = db
        .feeds()
        .update_with_options(
            &created.id,
            UpdateFeedParams { url: Some(&second_channel_url), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap();
    assert!(updated);
    let after_chan_b = db.feeds().get(&created.id).await.unwrap().unwrap();
    assert_eq!(after_chan_b.thumbnail_url, None);
    let detail_b = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
    assert_eq!(detail_b.entry.thumbnail_url, None);
    assert_eq!(
        detail_b.entry.url.as_deref(),
        Some("https://www.youtube.com/channel/UCBBBBBBBBBBBBBBBBBBBBBB")
    );
    assert_eq!(detail_b.entry.identifier("youtube"), Some("UCBBBBBBBBBBBBBBBBBBBBBB"));

    // Switching to a YouTube playlist URL must clear stale channel `url`, `url_match_key`,
    // `youtube` identifier, and `thumbnail_url`
    let updated_pl = db
        .feeds()
        .update_with_options(
            &created.id,
            UpdateFeedParams { url: Some(&playlist_url), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap();
    assert!(updated_pl);
    let detail_pl = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
    assert_eq!(detail_pl.entry.url, None);
    assert_eq!(detail_pl.entry.thumbnail_url, None);
    assert_eq!(detail_pl.entry.identifier("youtube"), None);
    let match_key: Option<String> =
        sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
            .bind(&created.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(match_key, None);
}

#[tokio::test]
async fn test_set_thumbnail_url_bumps_hlc_and_sync_seq_and_respects_overwrite_flag() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let chan_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCSETTHUMBNAILTEST000001")
            .unwrap();
    let feed = db
        .feeds()
        .create(FeedType::Youtube, &chan_url, Some("Avatar Channel"), None)
        .await
        .unwrap();
    assert_eq!(feed.thumbnail_url, None);

    let (hlc_0, seq_0): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();

    // 1. Reject empty and private/non-HTTP URLs without modifying DB
    assert!(matches!(
        db.feeds().set_thumbnail_url(&feed.id, "   ", false).await,
        Err(crate::db::DbError::InvalidInput(_))
    ));
    assert!(matches!(
        db.feeds().set_thumbnail_url(&feed.id, "http://127.0.0.1/avatar.jpg", false).await,
        Err(crate::db::DbError::InvalidInput(_))
    ));

    // 2. Setting missing thumbnail persists it and bumps both hlc and sync_seq
    let avatar_1 = "https://yt3.googleusercontent.com/ytc/avatar-1=s900";
    assert!(
        db.feeds().set_thumbnail_url(&feed.id, &format!("  {avatar_1}  "), false).await.unwrap()
    );
    let fetched_1 = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(fetched_1.thumbnail_url.as_deref(), Some(avatar_1));
    let (hlc_1, seq_1): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(hlc_1 > hlc_0, "expected hlc to advance ({hlc_1} > {hlc_0})");
    assert!(seq_1 > seq_0, "expected sync_seq to advance ({seq_1} > {seq_0})");

    // 3. No-op when overwrite_existing == false and thumbnail is already set (no hlc/sync_seq churn)
    let avatar_2 = "https://yt3.googleusercontent.com/ytc/avatar-2=s900";
    assert!(!db.feeds().set_thumbnail_url(&feed.id, avatar_2, false).await.unwrap());
    let (hlc_2, seq_2): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(hlc_2, hlc_1);
    assert_eq!(seq_2, seq_1);
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_1)
    );

    // 4. No-op when overwrite_existing == true but URL is unchanged (no hlc/sync_seq churn)
    assert!(!db.feeds().set_thumbnail_url(&feed.id, avatar_1, true).await.unwrap());
    let (hlc_3, seq_3): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(hlc_3, hlc_1);
    assert_eq!(seq_3, seq_1);

    // 5. Overwrites when overwrite_existing == true and URL changed, bumping hlc and sync_seq
    assert!(db.feeds().set_thumbnail_url(&feed.id, avatar_2, true).await.unwrap());
    let (hlc_4, seq_4): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(hlc_4 > hlc_1, "expected hlc to advance on overwrite ({hlc_4} > {hlc_1})");
    assert!(seq_4 > seq_1, "expected sync_seq to advance on overwrite ({seq_4} > {seq_1})");
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_2)
    );

    // 6. Unknown feed returns Ok(false)
    assert!(!db.feeds().set_thumbnail_url("missing-feed-id", avatar_2, true).await.unwrap());
}

#[tokio::test]
async fn test_poll_batch_heals_url_placeholder_feed_titles_and_preserves_custom_titles() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let yt_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw")
            .unwrap();
    let feed = db.feeds().create(FeedType::Youtube, &yt_url, None, None).await.unwrap();

    // Simulate legacy poisoned DB state where feed_sources.feed_title was set to the raw URL
    sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
        .bind(yt_url.as_str())
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // 1. Poll batch with real channel title heals both feed_sources.feed_title and entries.title
    let batch = PollBatch { title: Some("3Blue1Brown".to_owned()), ..PollBatch::default() };
    let _ = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    let healed = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(healed.title.as_deref(), Some("3Blue1Brown"));
    let entry_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(entry_title, "3Blue1Brown");

    // 2. Subsequent poll with a different upstream title preserves the real/custom title
    let different_batch =
        PollBatch { title: Some("Renamed Upstream".to_owned()), ..PollBatch::default() };
    let _ = db.feeds().record_poll_batch(&feed.id, &different_batch).await.unwrap();
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("3Blue1Brown")
    );

    // 3. Host-named feed (e.g. lobste.rs) produces zero HLC churn once populated
    let host_url = Url::parse("https://lobste.rs/rss").unwrap();
    let host_feed = db.feeds().create(FeedType::Rss, &host_url, None, None).await.unwrap();
    let host_batch = PollBatch { title: Some("lobste.rs".to_owned()), ..PollBatch::default() };
    let _ = db.feeds().record_poll_batch(&host_feed.id, &host_batch).await.unwrap();
    let hlc_host_1: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&host_feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let _ = db.feeds().record_poll_batch(&host_feed.id, &host_batch).await.unwrap();
    let hlc_host_2: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&host_feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(hlc_host_2, hlc_host_1);
}

#[tokio::test]
async fn test_set_title_if_placeholder_and_opml_url_title_stripping() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let channel_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw")
            .unwrap();
    let feed = db.feeds().create(FeedType::Youtube, &channel_url, None, None).await.unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
        .bind("YouTube Channel")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    assert_eq!(
        db.feeds().set_title_if_placeholder(&feed.id, channel_url.as_str()).await.unwrap(),
        None
    );
    assert_eq!(
        db.feeds().set_title_if_placeholder(&feed.id, "Rick Astley").await.unwrap().as_deref(),
        Some("Rick Astley")
    );
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("Rick Astley")
    );
    let (hlc_before, seq_before): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(db.feeds().set_title_if_placeholder(&feed.id, "Other Name").await.unwrap(), None);
    let (hlc_after, seq_after): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(hlc_after, hlc_before);
    assert_eq!(seq_after, seq_before);

    // OPML import with URL-equal title keeps feed_title = NULL instead of locking the URL
    let opml_yt_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC9-y-6csu5WGm29I7JiwpnA")
            .unwrap();
    let imported = db
        .feeds()
        .import_outlines(
            vec![OpmlOutline {
                feed_type: FeedType::Youtube,
                xml_url: opml_yt_url.clone(),
                html_url: None,
                title: Some(opml_yt_url.to_string()),
                show_in_inbox: true,
                explicit_feed_type: true,
            }],
            30,
        )
        .await
        .unwrap();
    assert_eq!(imported.len(), 1);
    assert_eq!(imported[0].title, None);
}

#[tokio::test]
async fn test_update_url_change_and_placeholder_healing_edge_cases() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let old_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw")
            .unwrap();
    let new_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw")
            .unwrap();

    // 1. Changing URL on a feed whose feed_title was poisoned with the old URL clears
    // feed_title to NULL and resets entries.title to new_url so the next poll heals it
    let feed = db.feeds().create(FeedType::Youtube, &old_url, None, None).await.unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
        .bind(old_url.as_str())
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { url: Some(&new_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let after_url_change = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_url_change.url, new_url);
    assert_eq!(after_url_change.title, None);
    let entry_title_after_change: String =
        sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(entry_title_after_change, new_url.as_str());

    // 2. Updating a feed with a URL-placeholder title does not lock the URL into feed_title
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { title: Some(new_url.as_str()), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().title, None);

    // 3. set_title_if_placeholder preserves a real entries.title when feed_sources.feed_title is NULL
    let custom_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC9-y-6csu5WGm29I7JiwpnA")
            .unwrap();
    let custom_feed = db.feeds().create(FeedType::Youtube, &custom_url, None, None).await.unwrap();
    sqlx::query("UPDATE entries SET title = 'My Custom Channel' WHERE id = ?")
        .bind(&custom_feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    let healed_custom =
        db.feeds().set_title_if_placeholder(&custom_feed.id, "Upstream Channel").await.unwrap();
    assert_eq!(healed_custom.as_deref(), Some("My Custom Channel"));
    assert_eq!(
        db.feeds().get(&custom_feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("My Custom Channel")
    );

    // 4. Reactivating an archived feed whose feed_title was poisoned with its URL heals it
    let archived_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC2C_jShtL725hvbm1arSV9w")
            .unwrap();
    let archived = db.feeds().create(FeedType::Youtube, &archived_url, None, None).await.unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = ?, is_active = 0 WHERE collection_id = ?")
        .bind(archived_url.as_str())
        .bind(&archived.id)
        .execute(db.pool())
        .await
        .unwrap();
    let reactivated =
        db.feeds().create(FeedType::Youtube, &archived_url, Some("CGP Grey"), None).await.unwrap();
    assert_eq!(reactivated.id, archived.id);
    assert!(reactivated.is_active);
    assert_eq!(reactivated.title.as_deref(), Some("CGP Grey"));
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_podcast_feed_guid_dai_rotation_metadata_backfill_and_video_enclosure_preservation() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://dai.example.com/podcast.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("DAI Show"), None).await.unwrap();

    // 1. Initial poll with 2 episodes: one with webpage permalink, one linkless (entry.url == enclosure URL)
    let perm_url = Url::parse("https://dai.example.com/episodes/42").unwrap();
    let old_perm_audio = "https://cdn.dai.example.com/v1/tokenA/ep42.mp3";
    let old_linkless_audio = "https://cdn.dai.example.com/v1/tokenA/ep43.mp3";
    let batch1 = PollBatch {
        title: Some("DAI Show".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            PollItemCandidate {
                title: "Episode 42".to_owned(),
                url: perm_url.clone(),
                guid: Some("Ep-GUID-42".to_owned()),
                creators: vec!["Host".to_owned()],
                published_at: None,
                summary: "Summary 42".to_owned(),
                content_html: Some("<p>Notes 42</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some(old_perm_audio.to_owned()),
                video_url: None,
                duration: Some(1800),
                podcast_meta: None,
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
            PollItemCandidate {
                title: "Episode 43 Linkless".to_owned(),
                url: Url::parse(old_linkless_audio).unwrap(),
                guid: Some("Ep-GUID-43".to_owned()),
                creators: vec!["Host".to_owned()],
                published_at: None,
                summary: "Summary 43".to_owned(),
                content_html: Some("<p>Notes 43</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some(old_linkless_audio.to_owned()),
                video_url: None,
                duration: Some(900),
                podcast_meta: None,
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
        ],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &batch1).await.unwrap();
    assert_eq!(inserted.len(), 2);
    let ep42_id = inserted[0].0.clone();
    let ep43_id = inserted[1].0.clone();

    // Record user playback progress + stamp edited_hlc on ep42 to verify preservation on DAI rotation
    db.items()
        .update(&ep42_id, None, None, Some(0.45), crate::db::ReadAtPatch::Unchanged)
        .await
        .unwrap();
    let read_ts = roche_core::UtcDateTime::now();
    db.items()
        .update(
            &ep43_id,
            Some(roche_core::domain::ItemStatus::Archived),
            None,
            Some(1.0),
            crate::db::ReadAtPatch::MarkRead(read_ts),
        )
        .await
        .unwrap();
    sqlx::query(
        "UPDATE entries SET metadata_json = '{\"edited_hlc\":\"001700000000001-0001-peer\"}' WHERE id = ?",
    )
    .bind(&ep42_id)
    .execute(db.pool())
    .await
    .unwrap();

    let hlc_before_42: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&ep42_id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 2. Subsequent poll rotates both enclosure URLs (DAI) + backfills chapters & transcript
    let new_perm_audio = "https://cdn.dai.example.com/v2/tokenB/ep42.mp3";
    let new_linkless_audio = "https://cdn.dai.example.com/v2/tokenB/ep43.mp3";
    let batch2 = PollBatch {
        title: Some("DAI Show".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            PollItemCandidate {
                title: "Episode 42".to_owned(),
                url: perm_url.clone(),
                guid: Some("Ep-GUID-42".to_owned()),
                creators: vec!["Host".to_owned()],
                published_at: None,
                summary: "Summary 42".to_owned(),
                content_html: Some("<p>Notes 42</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some(new_perm_audio.to_owned()),
                video_url: None,
                duration: Some(1800),
                podcast_meta: Some(crate::feeds::PodcastEpisodeMeta {
                    chapters: vec![crate::feeds::PodcastChapter {
                        title: "Opening".to_owned(),
                        start_ms: 0,
                        link: None,
                        image_url: None,
                    }],
                    podcastindex_transcript_url: Some(
                        "https://cdn.dai.example.com/ep42.vtt".to_owned(),
                    ),
                    podcastindex_transcript_type: Some("text/vtt".to_owned()),
                    enclosure_mime_type: Some("audio/mpeg".to_owned()),
                    enclosure_file_size: Some(44_000_000),
                    ..Default::default()
                }),
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
            PollItemCandidate {
                title: "Episode 43 Linkless".to_owned(),
                url: Url::parse(new_linkless_audio).unwrap(),
                guid: Some("Ep-GUID-43".to_owned()),
                creators: vec!["Host".to_owned()],
                published_at: None,
                summary: "Summary 43".to_owned(),
                content_html: Some("<p>Notes 43</p>".to_owned()),
                thumbnail_url: None,
                audio_url: Some(new_linkless_audio.to_owned()),
                video_url: None,
                duration: Some(900),
                podcast_meta: None,
                content_type: ContentType::Audio,
                has_shared_url: false,
            },
        ],
    };
    let reinserted = db.feeds().record_poll_batch(&feed.id, &batch2).await.unwrap();
    assert!(reinserted.is_empty(), "DAI rotation must never duplicate episodes");
    assert_eq!(db.items().list(None, Some(&feed.id), None).await.unwrap().len(), 2);

    // Permalink episode: audio_url updated, entries.url kept as webpage permalink, progress & edited_hlc preserved
    let ep42 = db.items().get(&ep42_id).await.unwrap().unwrap();
    assert_eq!(ep42.audio_url.as_deref(), Some(new_perm_audio));
    assert_eq!(ep42.url, perm_url);
    assert!((ep42.read_progress - 0.45).abs() < 1e-6);
    let meta42 = db.items().get_metadata(&ep42_id).await.unwrap().unwrap();
    assert_eq!(meta42["edited_hlc"], "001700000000001-0001-peer");
    assert_eq!(meta42["chapters"][0]["title"], "Opening");
    assert_eq!(meta42["enclosure_file_size"], 44_000_000);
    let hlc_after_42: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&ep42_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(hlc_after_42 > hlc_before_42);

    // Linkless episode: BOTH audio_url and entries.url updated, read_at preserved
    let ep43 = db.items().get(&ep43_id).await.unwrap().unwrap();
    assert_eq!(ep43.audio_url.as_deref(), Some(new_linkless_audio));
    assert_eq!(ep43.url.as_str(), new_linkless_audio);
    assert!(ep43.read_at.is_some());

    // 3. Video podcast feed ingestion + startup maintenance must NOT revert video podcast feed to RSS
    let vid_feed_url = Url::parse("https://vidpod.example.com/rss.xml").unwrap();
    let vid_feed =
        db.feeds().create(FeedType::Podcast, &vid_feed_url, Some("Video Pod"), None).await.unwrap();
    let vid_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel>
        <title>Video Pod</title>
        <item>
            <title>Video Ep 1</title>
            <guid>vid-ep-1</guid>
            <link>https://vidpod.example.com/ep/1</link>
            <enclosure url="https://cdn.vidpod.example.com/ep1.mp4" length="300000000" type="video/mp4"/>
            <itunes:duration>01:05:00</itunes:duration>
        </item>
    </channel>
    </rss>"#;
    let vid_batch =
        crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, vid_xml).unwrap();
    let vid_inserted = db.feeds().record_poll_batch(&vid_feed.id, &vid_batch).await.unwrap();
    assert_eq!(vid_inserted.len(), 1);
    let vid_ep_id = &vid_inserted[0].0;

    let vid_item = db.items().get(vid_ep_id).await.unwrap().unwrap();
    assert_eq!(vid_item.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(vid_item.content_type, ContentType::Video);
    assert_eq!(vid_item.video_url.as_deref(), Some("https://cdn.vidpod.example.com/ep1.mp4"));
    assert_eq!(vid_item.duration, Some(3900));

    // 4. [B6] Podcast -> RSS demotes video podcast episode; RSS -> Podcast promotes it back
    assert!(
        db.feeds()
            .update_with_options(
                &vid_feed.id,
                UpdateFeedParams { feed_type: Some(FeedType::Rss), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let demoted = db.items().get(vid_ep_id).await.unwrap().unwrap();
    assert_eq!(demoted.entry_kind, EntryKind::Article);
    assert_eq!(demoted.content_type, ContentType::Article);

    assert!(
        db.feeds()
            .update_with_options(
                &vid_feed.id,
                UpdateFeedParams {
                    feed_type: Some(FeedType::Podcast),
                    ..UpdateFeedParams::default()
                },
            )
            .await
            .unwrap()
    );
    let repromoted = db.items().get(vid_ep_id).await.unwrap().unwrap();
    assert_eq!(repromoted.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(repromoted.content_type, ContentType::Video);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_podcast_poll_filters_new_episodes_action_first_poll_guard_and_cap() {
    use jiff::SignedDuration;
    use roche_core::UtcDateTime;
    use roche_core::domain::{AudioQueuePlacement, NewEpisodesAction, PodcastFeedSettingsPatch};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://filterpod.example.com/rss.xml").unwrap();

    let initial_patch = PodcastFeedSettingsPatch {
        include_filter: Some(r#"systems, "deep dive""#.to_owned()),
        exclude_filter: Some("trailer".to_owned()),
        min_duration_secs: Some(Some(600)),
        new_episodes_action: Some(NewEpisodesAction::QueueTop),
        ..Default::default()
    };
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &feed_url,
            CreateFeedParams {
                title: Some("Filter Pod"),
                poll_interval: 30,
                podcast_settings: Some(&initial_patch),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(feed.last_polled.is_none());

    let base_ts = UtcDateTime::now() - SignedDuration::from_hours(48);
    let mk_ep = |guid: &str, title: &str, dur: Option<i64>, offset_hrs: i64| PollItemCandidate {
        title: title.to_owned(),
        url: Url::parse(&format!("https://filterpod.example.com/ep/{guid}")).unwrap(),
        guid: Some(guid.to_owned()),
        creators: vec!["Host".to_owned()],
        published_at: Some(base_ts + SignedDuration::from_hours(offset_hrs)),
        summary: format!("Summary {guid}"),
        content_html: Some(format!("<p>{guid}</p>")),
        thumbnail_url: None,
        audio_url: Some(format!("https://cdn.filterpod.example.com/{guid}.mp3")),
        video_url: None,
        duration: dur,
        podcast_meta: None,
        content_type: ContentType::Audio,
        has_shared_url: false,
    };

    // 1. First poll: enforces include/exclude/min_duration AND obeys first-poll guard (no auto-queue)
    let batch1 = PollBatch {
        title: Some("Filter Pod".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            mk_ep("ep1", "Systems #1", Some(900), 1),
            mk_ep("ep2", "Systems Trailer", Some(900), 2),
            mk_ep("ep3", "Random Chat", Some(900), 3),
            mk_ep("ep4", "Deep Dive Quickie", Some(300), 4),
            mk_ep("ep5", "Deep Dive Unknown Duration", None, 5),
        ],
    };
    let inserted1 = db.feeds().record_poll_batch(&feed.id, &batch1).await.unwrap();
    let titles1: Vec<&str> = inserted1.iter().map(|(_, c)| c.title.as_str()).collect();
    assert_eq!(titles1, vec!["Systems #1", "Deep Dive Unknown Duration"]);
    let ep1_id = inserted1[0].0.clone();
    assert_eq!(
        db.audio_queue().list_audio_queue().await.unwrap().len(),
        0,
        "first poll must never auto-queue back catalog"
    );

    // 2. Tightening filters does NOT break or drop already-existing episodes & still allows backfill
    let tighten = PodcastFeedSettingsPatch {
        exclude_filter: Some("systems".to_owned()),
        ..Default::default()
    };
    db.feeds()
        .update_with_options(
            &feed.id,
            UpdateFeedParams { podcast_settings: Some(&tighten), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap();
    let mut ep1_enriched = mk_ep("ep1", "Systems #1", Some(900), 1);
    ep1_enriched.thumbnail_url = Some("https://cdn.filterpod.example.com/ep1.jpg".to_owned());
    let batch_tight = PollBatch {
        title: Some("Filter Pod".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![ep1_enriched, mk_ep("ep6", "Systems New Blocked", Some(900), 6)],
    };
    let inserted_tight = db.feeds().record_poll_batch(&feed.id, &batch_tight).await.unwrap();
    assert_eq!(inserted_tight.len(), 0, "new episode matching tightened exclude must be skipped");
    let ep1_after = db.items().get(&ep1_id).await.unwrap().unwrap();
    assert_eq!(
        ep1_after.thumbnail_url.as_deref(),
        Some("https://cdn.filterpod.example.com/ep1.jpg")
    );

    // 3. Subsequent poll with QueueTop: queues new playable episodes in chronological order
    //    ahead of existing queued items, skips filtered-out trailer, and syncs via UP_NEXT!
    let relax = PodcastFeedSettingsPatch {
        include_filter: Some(String::new()),
        exclude_filter: Some("trailer".to_owned()),
        min_duration_secs: Some(None),
        new_episodes_action: Some(NewEpisodesAction::QueueTop),
        ..Default::default()
    };
    db.feeds()
        .update_with_options(
            &feed.id,
            UpdateFeedParams { podcast_settings: Some(&relax), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap();
    db.audio_queue().add_to_audio_queue(&ep1_id, AudioQueuePlacement::End, None).await.unwrap();

    // Feed XML lists Ep 102 (newer) BEFORE Ep 101 (older), plus a filtered Trailer
    let batch_top = PollBatch {
        title: Some("Filter Pod".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            mk_ep("ep102", "Episode 102", Some(600), 12),
            mk_ep("ep101", "Episode 101", Some(600), 11),
            mk_ep("ep103", "Episode 103 Trailer", Some(600), 13),
        ],
    };
    let inserted_top = db.feeds().record_poll_batch(&feed.id, &batch_top).await.unwrap();
    assert_eq!(inserted_top.len(), 2);
    let ep102_id = inserted_top[0].0.clone();
    let ep101_id = inserted_top[1].0.clone();

    let queue_top: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(
        queue_top,
        vec![ep101_id.clone(), ep102_id.clone(), ep1_id.clone()],
        "QueueTop must place newly polled episodes chronologically ahead of existing queue"
    );

    // Verify peer sync propagates the auto-queued UP_NEXT_COLLECTION_ID order to peer_b
    let (delta, _) = db
        .sync()
        .merge_peer_state(&crate::db::PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..crate::db::PeerSyncRequest::default()
        })
        .await
        .unwrap();
    peer_b
        .sync()
        .merge_peer_state(&crate::db::PeerSyncRequest {
            peer_id: "server".to_owned(),
            since_seq: 0,
            entries: delta.entries,
            collection_entries: delta.collection_entries,
            tombstones: delta.tombstones,
            ..crate::db::PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let peer_b_q: Vec<String> =
        peer_b.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(peer_b_q, vec![ep101_id.clone(), ep102_id.clone(), ep1_id.clone()]);

    // 4. QueueBottom + MAX_AUTO_QUEUE_PER_POLL (25) cap: appends only the newest 25 in chronological order
    let bottom_patch = PodcastFeedSettingsPatch {
        new_episodes_action: Some(NewEpisodesAction::QueueBottom),
        ..Default::default()
    };
    db.feeds()
        .update_with_options(
            &feed.id,
            UpdateFeedParams {
                podcast_settings: Some(&bottom_patch),
                ..UpdateFeedParams::default()
            },
        )
        .await
        .unwrap();
    let burst_items: Vec<PollItemCandidate> = (1..=30_i64)
        .map(|n| mk_ep(&format!("burst-{n:02}"), &format!("Burst Ep {n}"), Some(600), 20 + n))
        .collect();
    let batch_burst = PollBatch {
        title: Some("Filter Pod".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: burst_items,
    };
    let inserted_burst = db.feeds().record_poll_batch(&feed.id, &batch_burst).await.unwrap();
    assert_eq!(inserted_burst.len(), 30);

    let queue_bottom: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(queue_bottom.len(), 3 + crate::db::MAX_AUTO_QUEUE_PER_POLL);
    assert_eq!(&queue_bottom[0..3], &[ep101_id, ep102_id, ep1_id]);
    // Newest 25 are burst-06 .. burst-30 in chronological order
    let expected_tail: Vec<String> =
        inserted_burst[5..30].iter().map(|(id, _)| id.clone()).collect();
    assert_eq!(&queue_bottom[3..], expected_tail.as_slice());
}

#[tokio::test]
async fn test_repoll_heals_unnormalized_titles_and_respects_user_edits() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://journal.example.com/rss.xml").unwrap();
    let feed = db
        .feeds()
        .create(FeedType::Rss, &feed_url, Some("&lt;i&gt;Nature&lt;/i&gt; Feed"), None)
        .await
        .unwrap();

    let mk_article = |title: &str, url: &str, body: &str| PollItemCandidate {
        title: title.to_owned(),
        url: Url::parse(url).unwrap(),
        guid: None,
        creators: Vec::new(),
        published_at: None,
        summary: body.to_owned(),
        content_html: Some(format!("<p>{body}</p>")),
        thumbnail_url: None,
        audio_url: None,
        video_url: None,
        duration: None,
        podcast_meta: None,
        content_type: ContentType::Article,
        has_shared_url: false,
    };

    let initial_batch = PollBatch {
        title: Some("<i>Nature</i> Feed".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            mk_article(
                r#"<span class="j"><i>Nature</i></span> &mdash; Study"#,
                "https://journal.example.com/1",
                "Body 1",
            ),
            mk_article(
                r#"<span class="j"><i>Nature</i></span> &mdash; Edited"#,
                "https://journal.example.com/2",
                "Body 2",
            ),
        ],
    };
    let inserted = db.feeds().record_poll_batch(&feed.id, &initial_batch).await.unwrap();
    assert_eq!(inserted.len(), 2);
    let (id_1, id_2) = (inserted[0].0.clone(), inserted[1].0.clone());

    // Stamp `edited_hlc` on item 2 while keeping its unnormalized title matching `repoll_batch`
    // so ONLY `edited_hlc` prevents healing.
    sqlx::query(
        r#"UPDATE entries SET metadata_json = '{"edited_hlc":"001795463000001-0000-peer-a"}' WHERE id = ?"#,
    )
    .bind(&id_2)
    .execute(db.pool())
    .await
    .unwrap();

    let repoll_batch = PollBatch {
        title: Some("Nature Feed".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![
            mk_article("<i>Nature</i> — Study", "https://journal.example.com/1", "Body 1"),
            mk_article("<i>Nature</i> — Edited", "https://journal.example.com/2", "Body 2"),
        ],
    };
    assert!(db.feeds().record_poll_batch(&feed.id, &repoll_batch).await.unwrap().is_empty());

    // Feed title and unedited item 1 title are healed; user-edited item 2 is untouched.
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("Nature Feed")
    );
    let title_1: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&id_1)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(title_1, "<i>Nature</i> — Study");
    let title_2: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&id_2)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(title_2, r#"<span class="j"><i>Nature</i></span> &mdash; Edited"#);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_feed_site_url_migration_trigger_opml_and_poll_icon_persistence() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. OPML import persists html_url into site_url
    let opml_feed_url = Url::parse("https://feeds.feedburner.com/realblog").unwrap();
    let imported = db
        .feeds()
        .import_outlines(
            vec![OpmlOutline {
                feed_type: FeedType::Rss,
                xml_url: opml_feed_url.clone(),
                html_url: Some("https://realblog.example.com/".to_owned()),
                title: Some("Real Blog".to_owned()),
                show_in_inbox: true,
                explicit_feed_type: false,
            }],
            30,
        )
        .await
        .unwrap();
    assert_eq!(imported.len(), 1);
    assert_eq!(imported[0].site_url.as_deref(), Some("https://realblog.example.com/"));

    // 2. feed_sources_sync_seq_au trigger bumps entries.sync_seq when site_url changes
    let feed_url = Url::parse("https://blog.example.org/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Org Blog"), None).await.unwrap();
    assert_eq!(feed.site_url, None);
    let seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        db.feeds().set_site_url_if_missing(&feed.id, "https://blog.example.org/").await.unwrap()
    );
    let seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(seq_after > seq_before, "site_url update must bump entries.sync_seq");
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().site_url.as_deref(),
        Some("https://blog.example.org/")
    );
    // Second set_site_url_if_missing is a no-op
    assert!(
        !db.feeds().set_site_url_if_missing(&feed.id, "https://other.example.org/").await.unwrap()
    );

    // 3. Poll batch persists site_url & .ico/.svg feed_thumbnail_url without overwriting existing or user-edited icons
    let poll_url = Url::parse("https://svgblog.example.net/feed.xml").unwrap();
    let poll_feed =
        db.feeds().create(FeedType::Rss, &poll_url, Some("SVG Blog"), None).await.unwrap();
    let batch1 = PollBatch {
        title: Some("SVG Blog".to_owned()),
        site_url: Some("https://svgblog.example.net/".to_owned()),
        feed_thumbnail_url: Some("https://svgblog.example.net/icon.svg".to_owned()),
        ..PollBatch::default()
    };
    let _ = db.feeds().record_poll_batch(&poll_feed.id, &batch1).await.unwrap();
    let after1 = db.feeds().get(&poll_feed.id).await.unwrap().unwrap();
    assert_eq!(after1.site_url.as_deref(), Some("https://svgblog.example.net/"));
    assert_eq!(after1.thumbnail_url.as_deref(), Some("https://svgblog.example.net/icon.svg"));

    // Subsequent poll with different icon must NOT overwrite existing thumbnail_url
    let batch2 = PollBatch {
        title: Some("SVG Blog".to_owned()),
        site_url: Some("https://svgblog.example.net/other".to_owned()),
        feed_thumbnail_url: Some("https://svgblog.example.net/other.ico".to_owned()),
        ..PollBatch::default()
    };
    let _ = db.feeds().record_poll_batch(&poll_feed.id, &batch2).await.unwrap();
    let after2 = db.feeds().get(&poll_feed.id).await.unwrap().unwrap();
    assert_eq!(after2.site_url.as_deref(), Some("https://svgblog.example.net/"));
    assert_eq!(after2.thumbnail_url.as_deref(), Some("https://svgblog.example.net/icon.svg"));

    // 4. User-edited feed entry (edited_hlc set) is protected from non-forced icon overwrite
    let edited_url = Url::parse("https://edited.example.net/rss.xml").unwrap();
    let edited_feed =
        db.feeds().create(FeedType::Rss, &edited_url, Some("Edited Feed"), None).await.unwrap();
    sqlx::query(
        r#"UPDATE entries SET metadata_json = '{"edited_hlc":"001795463000001-0000-peer"}' WHERE id = ?"#,
    )
    .bind(&edited_feed.id)
    .execute(db.pool())
    .await
    .unwrap();
    let edited_batch = PollBatch {
        title: Some("Edited Feed".to_owned()),
        site_url: Some("https://edited.example.net/".to_owned()),
        feed_thumbnail_url: Some("https://edited.example.net/favicon.ico".to_owned()),
        ..PollBatch::default()
    };
    let _ = db.feeds().record_poll_batch(&edited_feed.id, &edited_batch).await.unwrap();
    assert_eq!(db.feeds().get(&edited_feed.id).await.unwrap().unwrap().thumbnail_url, None);
    assert!(
        !db.feeds()
            .set_thumbnail_url(&edited_feed.id, "https://edited.example.net/favicon.ico", false)
            .await
            .unwrap()
    );
    // Explicit force=true still works
    assert!(
        db.feeds()
            .set_thumbnail_url(&edited_feed.id, "https://edited.example.net/favicon.ico", true)
            .await
            .unwrap()
    );
    assert_eq!(
        db.feeds().get(&edited_feed.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some("https://edited.example.net/favicon.ico")
    );
    // Emoji/tracker URL rejected by set_thumbnail_url
    assert!(matches!(
        db.feeds()
            .set_thumbnail_url(
                &edited_feed.id,
                "https://s.w.org/images/core/emoji/14.0.0/72x72/1f600.png",
                true
            )
            .await,
        Err(crate::db::DbError::InvalidInput(_))
    ));

    // 5. Updating feed URL clears stale site_url
    let moved_url = Url::parse("https://moved.example.net/atom.xml").unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &poll_feed.id,
                UpdateFeedParams { url: Some(&moved_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let moved = db.feeds().get(&poll_feed.id).await.unwrap().unwrap();
    assert_eq!(moved.site_url, None);
    assert_eq!(moved.thumbnail_url, None);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_feed_show_in_inbox_migration_trigger_opml_and_reactivation() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Default show_in_inbox is true, and CHECK constraint rejects non-(0, 1) values
    let feed_url = Url::parse("https://inbox-default.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Default Feed"), None).await.unwrap();
    assert!(feed.show_in_inbox);
    let check_err =
        sqlx::query("UPDATE feed_sources SET show_in_inbox = 2 WHERE collection_id = ?")
            .bind(&feed.id)
            .execute(db.pool())
            .await;
    assert!(check_err.is_err(), "CHECK constraint must reject show_in_inbox = 2");

    // 2. feed_sources_sync_seq_au trigger bumps entries.sync_seq when show_in_inbox changes
    //    AND still bumps entries.sync_seq when site_url changes (no regression from 034)
    let seq0: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET show_in_inbox = 0 WHERE collection_id = ?")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    let seq1: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(seq1 > seq0, "updating show_in_inbox directly must bump entries.sync_seq");
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    assert!(
        db.feeds()
            .set_site_url_if_missing(&feed.id, "https://inbox-default.example.com/")
            .await
            .unwrap()
    );
    let seq2: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(seq2 > seq1, "site_url update must still bump entries.sync_seq after migration 035");

    // Updating show_in_inbox via update_with_options updates HLC & sync_seq cleanly
    let hlc_before: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let seq_before_update: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { show_in_inbox: Some(true), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let hlc_after: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let seq_after_update: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(hlc_after > hlc_before);
    assert!(
        seq_after_update > seq_before_update,
        "update_with_options(show_in_inbox) must advance entries.sync_seq"
    );
    assert!(db.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    // 3. OPML import persists outline.show_in_inbox (both false and true)
    let hidden_url = Url::parse("https://muted-opml.example.com/feed.xml").unwrap();
    let visible_url = Url::parse("https://visible-opml.example.com/feed.xml").unwrap();
    let imported = db
        .feeds()
        .import_outlines(
            vec![
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: hidden_url.clone(),
                    html_url: None,
                    title: Some("Muted OPML".to_owned()),
                    show_in_inbox: false,
                    explicit_feed_type: false,
                },
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: visible_url.clone(),
                    html_url: None,
                    title: Some("Visible OPML".to_owned()),
                    show_in_inbox: true,
                    explicit_feed_type: false,
                },
            ],
            30,
        )
        .await
        .unwrap();
    assert_eq!(imported.len(), 2);
    assert!(!imported[0].show_in_inbox);
    assert!(imported[1].show_in_inbox);
    assert!(!db.feeds().get(&imported[0].id).await.unwrap().unwrap().show_in_inbox);
    assert!(db.feeds().get(&imported[1].id).await.unwrap().unwrap().show_in_inbox);

    // 4. Reactivating an archived hidden feed via standard OPML (omitted attr => show_in_inbox=true)
    //    preserves show_in_inbox=false; explicit show_in_inbox=false on archived visible feed hides it.
    assert!(db.feeds().archive(&imported[0].id).await.unwrap());
    assert!(db.feeds().archive(&imported[1].id).await.unwrap());
    let reactivated = db
        .feeds()
        .import_outlines(
            vec![
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: hidden_url,
                    html_url: None,
                    title: Some("Muted OPML".to_owned()),
                    show_in_inbox: true,
                    explicit_feed_type: false,
                },
                OpmlOutline {
                    feed_type: FeedType::Rss,
                    xml_url: visible_url,
                    html_url: None,
                    title: Some("Visible OPML".to_owned()),
                    show_in_inbox: false,
                    explicit_feed_type: false,
                },
            ],
            30,
        )
        .await
        .unwrap();
    assert_eq!(reactivated.len(), 2);
    assert!(reactivated[0].is_active);
    assert!(!reactivated[0].show_in_inbox);
    assert!(reactivated[1].is_active);
    assert!(!reactivated[1].show_in_inbox);

    // 5. Hidden feed's own Feed.unread_count MUST still count its unread items
    let item_url = Url::parse("https://muted-opml.example.com/posts/1").unwrap();
    let _ = db
        .items()
        .create(&crate::db::NewItem {
            feed_id: Some(&reactivated[0].id),
            title: "Hidden Unread Item",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert_eq!(db.feeds().get(&reactivated[0].id).await.unwrap().unwrap().unread_count, 1);
    let all_feeds = db.feeds().list().await.unwrap();
    let listed_hidden = all_feeds.iter().find(|f| f.id == reactivated[0].id).unwrap();
    assert!(!listed_hidden.show_in_inbox);
    assert_eq!(listed_hidden.unread_count, 1);

    // 6. Re-subscribing to an archived feed via create_with_params:
    //    - omitting show_in_inbox (None) preserves archived hidden feed's false
    //    - explicit show_in_inbox: Some(true) enables it
    //    - explicit show_in_inbox: Some(false) on an archived visible feed hides it
    let resub_url = Url::parse("https://resub-hidden.example.com/feed.xml").unwrap();
    let resub_feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &resub_url,
            CreateFeedParams {
                title: Some("Resub Hidden"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    assert!(!resub_feed.show_in_inbox);
    assert!(db.feeds().archive(&resub_feed.id).await.unwrap());

    let reactivated_none = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &resub_url,
            CreateFeedParams {
                title: Some("Resub Hidden"),
                poll_interval: 30,
                show_in_inbox: None,
                ..CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(reactivated_none.id, resub_feed.id);
    assert!(reactivated_none.is_active);
    assert!(
        !reactivated_none.show_in_inbox,
        "re-subscribing without explicit show_in_inbox must preserve archived feed's false"
    );

    assert!(db.feeds().archive(&resub_feed.id).await.unwrap());
    let reactivated_true = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &resub_url,
            CreateFeedParams {
                title: Some("Resub Hidden"),
                poll_interval: 30,
                show_in_inbox: Some(true),
                ..CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    assert!(reactivated_true.is_active);
    assert!(reactivated_true.show_in_inbox);

    assert!(db.feeds().archive(&resub_feed.id).await.unwrap());
    let reactivated_false = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &resub_url,
            CreateFeedParams {
                title: Some("Resub Hidden"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    assert!(reactivated_false.is_active);
    assert!(!reactivated_false.show_in_inbox);
}

#[tokio::test]
async fn test_podcast_poll_shared_homepage_links_and_text_only_guids_never_collide() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://shared-pod.example.com/feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Shared Pod"), None).await.unwrap();

    // Includes both audio episodes sharing homepage <link> AND two text-only items sharing the
    // exact same <link> with distinct <guid> values (exercising deterministic_feed_guid_item_id
    // fallback in insert_new_poll_item_in_tx + conflict guard in resolve_poll_item_entry_id_in_tx).
    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0">
      <channel>
        <title>Shared Pod</title>
        <link>https://shared-pod.example.com/</link>
        <item>
          <title>Audio Ep 1</title>
          <guid isPermaLink="false">guid-a1</guid>
          <link>https://shared-pod.example.com/</link>
          <enclosure url="https://cdn.shared-pod.example.com/a1.mp3" length="1000" type="audio/mpeg"/>
        </item>
        <item>
          <title>Audio Ep 2</title>
          <guid isPermaLink="false">guid-a2</guid>
          <link>https://shared-pod.example.com/</link>
          <enclosure url="https://cdn.shared-pod.example.com/a2.mp3" length="2000" type="audio/mpeg"/>
        </item>
        <item>
          <title>Text Note 1</title>
          <guid isPermaLink="false">guid-t1</guid>
          <link>https://shared-pod.example.com/</link>
        </item>
        <item>
          <title>Text Note 2</title>
          <guid isPermaLink="false">guid-t2</guid>
          <link>https://shared-pod.example.com/</link>
        </item>
      </channel>
    </rss>"#;

    let batch = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        xml,
        Some(&feed_url),
        false,
    )
    .unwrap();
    let inserted = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    assert_eq!(inserted.len(), 4, "all 4 distinct-GUID episodes must insert without collapsing");

    let items = db.items().list(None, Some(&feed.id), None).await.unwrap();
    assert_eq!(items.len(), 4);

    // Re-polling the identical feed must insert 0 duplicates
    let repolled = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    assert_eq!(repolled.len(), 0);
    assert_eq!(db.items().list(None, Some(&feed.id), None).await.unwrap().len(), 4);
}

async fn create_feed_test_item(
    db: &Db,
    feed_id: &str,
    title: &str,
    url_str: &str,
    published_at: Option<UtcDateTime>,
) -> crate::db::Item {
    let item_url = Url::parse(url_str).unwrap();
    db.items()
        .create(&NewItem {
            feed_id: Some(feed_id),
            title,
            url: &item_url,
            author: None,
            published_at,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap()
}

async fn seed_feed_with_consumed_items(
    db: &Db,
    feed_id: &str,
    total: usize,
    consumed: usize,
    slug: &str,
) {
    for idx in 0..total {
        let item = create_feed_test_item(
            db,
            feed_id,
            &format!("Item {idx}"),
            &format!("https://{slug}.example.com/p/{idx}"),
            None,
        )
        .await;
        if idx < consumed {
            db.catalog()
                .log_consumption(&item.id, ConsumptionStatus::Consumed, None, None)
                .await
                .unwrap();
        }
    }
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_feed_metrics_consumed_entry_count_and_latest_entry_at() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://metrics.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Metrics Feed"), None).await.unwrap();

    // Fresh empty feed reports zeros and NULL latest_entry_at across create, get, and list.
    assert_eq!(feed.unread_count, 0);
    assert_eq!(feed.consumed_count, 0);
    assert_eq!(feed.entry_count, 0);
    assert_eq!(feed.latest_entry_at, None);
    let empty_fetched = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(empty_fetched.consumed_count, 0);
    assert_eq!(empty_fetched.entry_count, 0);
    assert_eq!(empty_fetched.latest_entry_at, None);

    let t1 = UtcDateTime::parse_rfc3339("2026-03-01T10:00:00Z").unwrap();
    let t2 = UtcDateTime::parse_rfc3339("2026-03-05T12:30:00Z").unwrap();
    let t3 = UtcDateTime::parse_rfc3339("2026-03-10T08:15:00Z").unwrap();
    let t4 = UtcDateTime::parse_rfc3339("2026-03-20T00:00:00Z").unwrap();
    let t5 = UtcDateTime::parse_rfc3339("2026-03-25T00:00:00Z").unwrap();

    let consumed_twice = create_feed_test_item(
        &db,
        &feed.id,
        "Consumed Twice",
        "https://metrics.example.com/1",
        Some(t1),
    )
    .await;
    let dismissed_only = create_feed_test_item(
        &db,
        &feed.id,
        "Dismissed Only",
        "https://metrics.example.com/2",
        Some(t2),
    )
    .await;
    let started_only = create_feed_test_item(
        &db,
        &feed.id,
        "Started Only",
        "https://metrics.example.com/3",
        Some(t3),
    )
    .await;
    let deleted_consumed = create_feed_test_item(
        &db,
        &feed.id,
        "Deleted Consumed",
        "https://metrics.example.com/4",
        Some(t4),
    )
    .await;
    let hard_deleted = create_feed_test_item(
        &db,
        &feed.id,
        "Hard Deleted",
        "https://metrics.example.com/4b",
        Some(t4),
    )
    .await;
    let merged_dup = create_feed_test_item(
        &db,
        &feed.id,
        "Merged Duplicate",
        "https://metrics.example.com/5",
        Some(t5),
    )
    .await;

    // Log consumed twice on the same entry: must count only ONCE.
    db.catalog()
        .log_consumption(&consumed_twice.id, ConsumptionStatus::Consumed, None, Some(t1))
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&consumed_twice.id, ConsumptionStatus::Consumed, Some("re-read"), Some(t2))
        .await
        .unwrap();

    // Dismiss without consuming: must NOT count as consumed, DOES count in entry_count.
    assert!(db.items().archive(&dismissed_only.id).await.unwrap());

    // Log started (not consumed): remains unread, NOT counted as consumed.
    db.catalog()
        .log_consumption(&started_only.id, ConsumptionStatus::Started, None, Some(t3))
        .await
        .unwrap();

    // Consume and then delete from inbox (preserves catalog history shell with inbox_state='none'
    // and no entry_content), plus hard-delete an unconsumed item: both must be excluded.
    db.catalog()
        .log_consumption(&deleted_consumed.id, ConsumptionStatus::Consumed, None, Some(t4))
        .await
        .unwrap();
    assert!(db.items().delete(&deleted_consumed.id).await.unwrap());
    assert!(db.items().delete(&hard_deleted.id).await.unwrap());

    // Simulate a merged duplicate still linked in collection_entries: must be excluded.
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&consumed_twice.id)
        .bind(&merged_dup.id)
        .execute(db.pool())
        .await
        .unwrap();

    // Verify both `get` and `list` agree: 3 live entries (consumed_twice, dismissed_only, started_only),
    // 1 unread (started_only), 1 consumed (consumed_twice), latest_entry_at = t3.
    let by_get = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(by_get.unread_count, 1);
    assert_eq!(by_get.consumed_count, 1);
    assert_eq!(by_get.entry_count, 3);
    assert_eq!(by_get.latest_entry_at, Some(t3));

    let by_list = db.feeds().list().await.unwrap();
    let listed = by_list.iter().find(|f| f.id == feed.id).unwrap();
    assert_eq!(listed.unread_count, by_get.unread_count);
    assert_eq!(listed.consumed_count, by_get.consumed_count);
    assert_eq!(listed.entry_count, by_get.entry_count);
    assert_eq!(listed.latest_entry_at, by_get.latest_entry_at);

    // Feed whose only item has `published_at = None` falls back to `created_at`.
    let fallback_url = Url::parse("https://fallback.example.com/rss.xml").unwrap();
    let fallback_feed =
        db.feeds().create(FeedType::Rss, &fallback_url, Some("Fallback Feed"), None).await.unwrap();
    let no_pub_item = create_feed_test_item(
        &db,
        &fallback_feed.id,
        "No Published Date",
        "https://fallback.example.com/1",
        None,
    )
    .await;
    let fetched_fallback = db.feeds().get(&fallback_feed.id).await.unwrap().unwrap();
    assert_eq!(fetched_fallback.entry_count, 1);
    assert_eq!(fetched_fallback.consumed_count, 0);
    assert_eq!(fetched_fallback.latest_entry_at, Some(no_pub_item.created_at));
}

#[tokio::test]
async fn test_feeds_list_default_order_consumed_desc_entries_desc_title_asc() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let f_zero = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://zero.example.com/rss.xml").unwrap(),
            Some("alpha zero"),
            None,
        )
        .await
        .unwrap();
    let f_mid_few = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://few.example.com/rss.xml").unwrap(),
            Some("mid few"),
            None,
        )
        .await
        .unwrap();
    let f_tie_b = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://tie-b.example.com/rss.xml").unwrap(),
            Some("beta tie"),
            None,
        )
        .await
        .unwrap();
    let f_tie_a = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://tie-a.example.com/rss.xml").unwrap(),
            Some("Alpha Tie"),
            None,
        )
        .await
        .unwrap();
    let f_top = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://top.example.com/rss.xml").unwrap(),
            Some("Zebra Top"),
            None,
        )
        .await
        .unwrap();

    seed_feed_with_consumed_items(&db, &f_top.id, 2, 2, "top").await;
    seed_feed_with_consumed_items(&db, &f_tie_b.id, 3, 1, "tie-b").await;
    seed_feed_with_consumed_items(&db, &f_tie_a.id, 3, 1, "tie-a").await;
    seed_feed_with_consumed_items(&db, &f_mid_few.id, 1, 1, "few").await;

    let listed = db.feeds().list().await.unwrap();
    let ids: Vec<&str> = listed.iter().map(|f| f.id.as_str()).collect();
    assert_eq!(
        ids,
        vec![
            f_top.id.as_str(),
            f_tie_a.id.as_str(),
            f_tie_b.id.as_str(),
            f_mid_few.id.as_str(),
            f_zero.id.as_str(),
        ]
    );
}

#[tokio::test]
async fn test_feed_latest_entry_at_ignores_empty_blank_and_malformed_published_at() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://malformed-dates.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Malformed Dates"), None).await.unwrap();

    let valid_pub = UtcDateTime::parse_rfc3339("2026-03-10T08:00:00Z").unwrap();
    let fallback_created = UtcDateTime::parse_rfc3339("2026-03-12T09:30:00Z").unwrap();
    let older_created = UtcDateTime::parse_rfc3339("2026-03-01T00:00:00Z").unwrap();

    let valid_item = create_feed_test_item(
        &db,
        &feed.id,
        "Valid Published",
        "https://malformed-dates.example.com/1",
        Some(valid_pub),
    )
    .await;
    let empty_pub_item = create_feed_test_item(
        &db,
        &feed.id,
        "Empty Published",
        "https://malformed-dates.example.com/2",
        None,
    )
    .await;
    let malformed_pub_item = create_feed_test_item(
        &db,
        &feed.id,
        "Malformed Published",
        "https://malformed-dates.example.com/3",
        None,
    )
    .await;

    // Seed raw empty, blank, and malformed published_at values directly in SQLite (simulating
    // legacy/corrupt rows where `'not-a-date'` > `'2026-...'` in ASCII MAX).
    sqlx::query("UPDATE entries SET created_at = ? WHERE id = ?")
        .bind(older_created)
        .bind(&valid_item.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET published_at = '', created_at = ? WHERE id = ?")
        .bind(older_created)
        .bind(&empty_pub_item.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET published_at = 'not-a-date', created_at = ? WHERE id = ?")
        .bind(fallback_created)
        .bind(&malformed_pub_item.id)
        .execute(db.pool())
        .await
        .unwrap();

    // Both `get` and `list` must decode cleanly (no UtcDateTime decode error) and pick
    // `fallback_created` (2026-03-12) over `valid_pub` (2026-03-10) without being poisoned.
    let by_get = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(by_get.entry_count, 3);
    assert_eq!(by_get.latest_entry_at, Some(fallback_created));

    let listed = db.feeds().list().await.unwrap();
    let by_list = listed.iter().find(|f| f.id == feed.id).unwrap();
    assert_eq!(by_list.entry_count, 3);
    assert_eq!(by_list.latest_entry_at, Some(fallback_created));
}

#[tokio::test]
async fn test_podcast_volume_boost_crud_check_constraint_and_sync_seq_trigger() {
    use roche_core::domain::{PodcastFeedSettingsPatch, VolumeBoost};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://boost-pod.example.com/rss.xml").unwrap();
    let created = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &feed_url,
            CreateFeedParams {
                title: Some("Boost Pod"),
                poll_interval: 30,
                podcast_settings: Some(&PodcastFeedSettingsPatch {
                    volume_boost: Some(Some(VolumeBoost::LightReduction)),
                    ..Default::default()
                }),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(created.podcast_settings.volume_boost, Some(VolumeBoost::LightReduction));
    assert_eq!(
        db.feeds().get(&created.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        Some(VolumeBoost::LightReduction)
    );

    let read_seq = || {
        let pool = db.pool();
        let feed_id = created.id.as_str();
        async move {
            sqlx::query_scalar::<_, i64>("SELECT sync_seq FROM entries WHERE id = ?")
                .bind(feed_id)
                .fetch_one(pool)
                .await
                .unwrap()
        }
    };
    let apply_boost = |boost: Option<VolumeBoost>| {
        let db = &db;
        let feed_id = created.id.as_str();
        async move {
            let patch =
                PodcastFeedSettingsPatch { volume_boost: Some(boost), ..Default::default() };
            db.feeds()
                .update_with_options(
                    feed_id,
                    UpdateFeedParams {
                        podcast_settings: Some(&patch),
                        ..UpdateFeedParams::default()
                    },
                )
                .await
                .unwrap()
        }
    };

    // Updating only volume_boost fires migration 040 trigger and advances entries.sync_seq
    let seq_before = read_seq().await;
    assert!(apply_boost(Some(VolumeBoost::Off)).await);
    let seq_after_off = read_seq().await;
    assert!(seq_after_off > seq_before);
    assert_eq!(
        db.feeds().get(&created.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        Some(VolumeBoost::Off)
    );

    // Explicit null clears back to default (None) and advances sync_seq
    assert!(apply_boost(None).await);
    assert!(read_seq().await > seq_after_off);
    assert_eq!(
        db.feeds().get(&created.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        None
    );

    // SQLite CHECK constraint rejects invalid wire values
    let invalid_res =
        sqlx::query("UPDATE feed_sources SET volume_boost = 'bogus' WHERE collection_id = ?")
            .bind(&created.id)
            .execute(db.pool())
            .await;
    assert!(invalid_res.is_err(), "CHECK constraint must reject unknown volume_boost");
}

#[tokio::test]
async fn test_opml_reactivation_honors_explicit_roche_rss_while_preserving_generic_podcast() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let generic_url = Url::parse("https://custom-pod-1.example.com/feed.xml").unwrap();
    let explicit_url = Url::parse("https://custom-pod-2.example.com/feed.xml").unwrap();

    let pod_generic = db
        .feeds()
        .create(FeedType::Podcast, &generic_url, Some("Generic Pod"), None)
        .await
        .unwrap();
    let pod_explicit = db
        .feeds()
        .create(FeedType::Podcast, &explicit_url, Some("Explicit Pod"), None)
        .await
        .unwrap();
    assert!(db.feeds().archive(&pod_generic.id).await.unwrap());
    assert!(db.feeds().archive(&pod_explicit.id).await.unwrap());

    let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <opml version="2.0">
      <body>
        <outline type="rss" text="Generic Pod" xmlUrl="https://custom-pod-1.example.com/feed.xml" />
        <outline type="rss" rocheFeedType="rss" text="Explicit Pod" xmlUrl="https://custom-pod-2.example.com/feed.xml" />
      </body>
    </opml>"#;
    let outlines = roche_core::feeds::OpmlDocument::parse_strict(opml).unwrap();
    assert_eq!(outlines.len(), 2);
    assert!(!outlines[0].explicit_feed_type);
    assert!(outlines[1].explicit_feed_type);

    let reactivated = db.feeds().import_outlines(outlines, 30).await.unwrap();
    assert_eq!(reactivated.len(), 2);
    // Generic `type="rss"` preserves archived Podcast feed type
    assert_eq!(reactivated[0].id, pod_generic.id);
    assert_eq!(reactivated[0].feed_type, FeedType::Podcast);
    // Explicit `rocheFeedType="rss"` converts archived Podcast back to RSS
    assert_eq!(reactivated[1].id, pod_explicit.id);
    assert_eq!(reactivated[1].feed_type, FeedType::Rss);
}

#[tokio::test]
async fn test_migrate_feed_url_conflict_uses_natural_key_for_legacy_non_normalized_urls() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let source_url = Url::parse("https://source-a.example.com/rss.xml").unwrap();
    let target_url = Url::parse("https://target.example.com/feed.xml").unwrap();
    let source_feed =
        db.feeds().create(FeedType::Rss, &source_url, Some("Feed A"), None).await.unwrap();
    let target_feed =
        db.feeds().create(FeedType::Rss, &target_url, Some("Feed B"), None).await.unwrap();

    // Simulate a legacy DB row whose `feed_sources.feed_url` was stored non-normalized
    // (`HTTPS://TARGET.EXAMPLE.COM:443/feed.xml`) and even lacked an `entry_identifiers` row.
    sqlx::query("UPDATE feed_sources SET feed_url = ? WHERE collection_id = ?")
        .bind("HTTPS://TARGET.EXAMPLE.COM:443/feed.xml")
        .bind(&target_feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("DELETE FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_url'")
        .bind(&target_feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // 1. Manual URL edit via `update_with_options` -> `migrate_feed_url_in_tx` MUST return Conflict!
    let err = db
        .feeds()
        .update_with_options(
            &source_feed.id,
            UpdateFeedParams { url: Some(&target_url), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap_err();
    assert!(matches!(err, crate::db::DbError::Conflict(_)), "expected Conflict, got: {err:?}");
    assert_eq!(db.feeds().get(&source_feed.id).await.unwrap().unwrap().url, source_url);

    // 2. Poll-time `migrate_feed_url` ALSO returns Conflict cleanly without stealing Feed B!
    let poll_err = db.feeds().migrate_feed_url(&source_feed.id, &target_url).await.unwrap_err();
    assert!(
        matches!(poll_err, crate::db::DbError::Conflict(_)),
        "expected Conflict, got: {poll_err:?}"
    );
    assert_eq!(db.feeds().get(&source_feed.id).await.unwrap().unwrap().url, source_url);
}

#[tokio::test]
async fn test_patch_clearing_placeholder_feed_title_also_clears_entries_title() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://placeholder-patch.example.com/rss.xml").unwrap();
    let feed = db
        .feeds()
        .create(FeedType::Rss, &feed_url, Some("Initial Real Title"), None)
        .await
        .unwrap();

    // Poison both `feed_sources.feed_title` and `entries.title` with `"Share link"`.
    sqlx::query("UPDATE feed_sources SET feed_title = 'Share link' WHERE collection_id = ?")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET title = 'Share link' WHERE id = ?")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // Patching with a placeholder title clears `feed_sources.feed_title` to NULL AND resets
    // `entries.title` to `feed_url` so `"Share link"` never lingers in `entries.title`.
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { title: Some("Share link"), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let updated = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(updated.title, None);
    let entry_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(entry_title, feed_url.as_str());

    // If `feed_sources.feed_title` is `"Share link"` while `entries.title` is already a real title,
    // clearing `feed_title` preserves the real `entries.title`.
    sqlx::query("UPDATE feed_sources SET feed_title = 'Share link' WHERE collection_id = ?")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET title = 'Genuine Publication' WHERE id = ?")
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { title: Some("Share link"), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let entry_title_preserved: String =
        sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(entry_title_preserved, "Genuine Publication");
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_migrate_feed_url_success_bookkeeping_and_guard_lifecycle() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url_a = Url::parse("https://mig-a.example.com/feed.xml").unwrap();
    let url_b = Url::parse("https://mig-b.example.com/feed.xml").unwrap();
    let url_c = Url::parse("https://mig-c.example.com/feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Podcast, &url_a, Some("Show A"), None).await.unwrap();

    // Poison `entries.title` with placeholder `"Share link"` to verify placeholder replacement.
    let old_ts = crate::util::clock::now_utc() - jiff::SignedDuration::from_secs(600);
    sqlx::query("UPDATE entries SET title = 'Share link', updated_at = ? WHERE id = ?")
        .bind(old_ts)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    let (hlc_before, seq_before): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&feed.id)
    .fetch_one(db.pool())
    .await
    .unwrap();

    assert!(db.feeds().migrate_feed_url(&feed.id, &url_b).await.unwrap());

    let (hlc_after, seq_after): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&feed.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(
        roche_core::hlc::compare_hlc(&hlc_after, &hlc_before).is_gt(),
        "migrate_feed_url must advance feed_sources.hlc"
    );
    assert!(seq_after > seq_before, "migrate_feed_url must bump feed_sources.sync_seq");

    let ident_val: String = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_url'",
    )
    .bind(&feed.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(ident_val, roche_core::identity::feed_natural_key(url_b.as_str()));

    let (entry_title, entry_updated_at): (String, roche_core::UtcDateTime) =
        sqlx::query_as("SELECT title, updated_at FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(
        entry_title,
        url_b.as_str(),
        "placeholder 'Share link' entry title must update to new URL"
    );
    assert!(entry_updated_at > old_ts, "migrate_feed_url must bump entries.updated_at");

    // Non-placeholder title is preserved while `entries.updated_at` STILL bumps!
    sqlx::query("UPDATE entries SET title = 'Real Show Name', updated_at = ? WHERE id = ?")
        .bind(old_ts)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    assert!(db.feeds().migrate_feed_url(&feed.id, &url_c).await.unwrap());
    let (title_kept, updated_kept): (String, roche_core::UtcDateTime) =
        sqlx::query_as("SELECT title, updated_at FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(title_kept, "Real Show Name");
    assert!(updated_kept > old_ts, "entries.updated_at must still bump when title is kept");

    // Guard blocks circular migration back to url_a or url_b!
    assert!(!db.feeds().migrate_feed_url(&feed.id, &url_a).await.unwrap());
    assert!(!db.feeds().migrate_feed_url(&feed.id, &url_b).await.unwrap());

    // Manual URL edit via `update_with_options` clears guard so migrating back to url_b works!
    let url_d = Url::parse("https://mig-d.example.com/feed.xml").unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { url: Some(&url_d), ..UpdateFeedParams::default() }
            )
            .await
            .unwrap()
    );
    assert!(db.feeds().migrate_feed_url(&feed.id, &url_b).await.unwrap());

    // 24h migration-count budget (8 migrations max) stops arbitrary-length cycles!
    for hop in 1..=7 {
        let next = Url::parse(&format!("https://hop-{hop}.example.com/feed.xml")).unwrap();
        assert!(db.feeds().migrate_feed_url(&feed.id, &next).await.unwrap(), "hop {hop} allowed");
    }
    let hop_9 = Url::parse("https://hop-9.example.com/feed.xml").unwrap();
    assert!(
        !db.feeds().migrate_feed_url(&feed.id, &hop_9).await.unwrap(),
        "9th migration within 24h window must be blocked by per-feed budget"
    );

    // Deleting and re-creating a feed clears stale migration guard history for the deterministic ID.
    assert!(db.feeds().delete(&feed.id).await.unwrap());
    let recreated =
        db.feeds().create(FeedType::Podcast, &url_a, Some("Recreated"), None).await.unwrap();
    assert_eq!(recreated.id, feed.id);
    assert!(
        db.feeds().migrate_feed_url(&recreated.id, &url_b).await.unwrap(),
        "delete must clear FeedMigrationGuard for deterministic feed ID"
    );
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_poll_batch_podcast_auto_upgrade_bookkeeping_and_pre_poll_edit_guard() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url_ok = Url::parse("https://opaque-pod-1.example.com/feed").unwrap();
    let url_edited = Url::parse("https://opaque-pod-2.example.com/feed").unwrap();
    let feed_ok = db.feeds().create(FeedType::Rss, &url_ok, Some("Opaque 1"), None).await.unwrap();
    let feed_edited =
        db.feeds().create(FeedType::Rss, &url_edited, Some("Opaque 2"), None).await.unwrap();

    let (hlc_before, seq_before): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&feed_ok.id)
    .fetch_one(db.pool())
    .await
    .unwrap();

    let make_batch = |ep_url: &str, audio_url: &str| PollBatch {
        title: Some("Audio Show".to_owned()),
        description: None,
        language: None,
        site_url: None,
        feed_thumbnail_url: None,
        items: vec![PollItemCandidate {
            title: "Ep 1".to_owned(),
            url: Url::parse(ep_url).unwrap(),
            guid: Some("g-1".to_owned()),
            creators: vec![],
            published_at: None,
            summary: "Summary".to_owned(),
            content_html: Some("<p>Notes</p>".to_owned()),
            thumbnail_url: None,
            audio_url: Some(audio_url.to_owned()),
            video_url: None,
            duration: Some(600),
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        }],
    };

    // 1. Untouched unpolled RSS feed upgrades atomically to Podcast with HLC/sync_seq/kind updates
    let res_ok = db
        .feeds()
        .record_poll_batch_with_podcast_auto_upgrade(
            &feed_ok.id,
            &make_batch("https://opaque-pod-1.example.com/ep1", "https://cdn.example.com/ep1.mp3"),
            Some(url_ok.as_str()),
        )
        .await
        .unwrap();
    assert_eq!(res_ok.resolved_feed_type, Some(FeedType::Podcast));
    assert!(!res_ok.fetch_full_content);
    let (hlc_after, seq_after): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&feed_ok.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(roche_core::hlc::compare_hlc(&hlc_after, &hlc_before).is_gt());
    assert!(seq_after > seq_before);
    let entry_kind: crate::domain::EntryKind =
        sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
            .bind(&feed_ok.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(entry_kind, crate::domain::EntryKind::Podcast);
    let ep_ok = db.items().get(&res_ok.inserted[0].0).await.unwrap().unwrap();
    assert_eq!(ep_ok.entry_kind, crate::domain::EntryKind::PodcastEpisode);
    assert_eq!(ep_ok.content_type, ContentType::Audio);

    // 2. Manual edit before first poll (e.g., user enabled `fetch_full_content = true`) blocks
    //    auto-upgrade AND preserves RSS `Article` classification even if candidate had Audio!
    assert!(
        db.feeds()
            .update_with_options(
                &feed_edited.id,
                UpdateFeedParams { fetch_full_content: Some(true), ..UpdateFeedParams::default() }
            )
            .await
            .unwrap()
    );
    let mut audio_stamped_batch =
        make_batch("https://opaque-pod-2.example.com/ep1", "https://cdn.example.com/ep2.mp3");
    audio_stamped_batch.items[0].content_type = ContentType::Audio;
    let res_edited = db
        .feeds()
        .record_poll_batch_with_podcast_auto_upgrade(
            &feed_edited.id,
            &audio_stamped_batch,
            Some(url_edited.as_str()),
        )
        .await
        .unwrap();
    assert_eq!(res_edited.resolved_feed_type, Some(FeedType::Rss));
    assert!(res_edited.fetch_full_content);
    let ep_edited = db.items().get(&res_edited.inserted[0].0).await.unwrap().unwrap();
    assert_eq!(ep_edited.entry_kind, crate::domain::EntryKind::Article);
    assert_eq!(
        ep_edited.content_type,
        ContentType::Article,
        "non-upgraded RSS feed must clamp pre-stamped Audio back to URL-derived Article"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_finished_podcast_stats_lifecycle_and_feeds_cache_invalidation() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let pod_url = Url::parse("https://series.example.com/podcast.xml").unwrap();
    let yt_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCFIN123").unwrap();
    let pod = db
        .feeds()
        .create(FeedType::Podcast, &pod_url, Some("History Miniseries"), None)
        .await
        .unwrap();
    let yt = db
        .feeds()
        .create(FeedType::Youtube, &yt_url, Some("History Companion"), None)
        .await
        .unwrap();

    let is_finished = |f: &super::Feed| {
        f.feed_type == FeedType::Podcast
            && f.entry_count > 0
            && f.consumed_count >= f.entry_count
            && f.unread_count == 0
    };

    let fetch_pod =
        || async { db.feeds().list().await.unwrap().into_iter().find(|f| f.id == pod.id).unwrap() };

    let mk_ep = |title: &str, slug: &str, guid: &str| PollItemCandidate {
        title: title.to_owned(),
        url: Url::parse(&format!("https://series.example.com/ep/{slug}")).unwrap(),
        guid: Some(guid.to_owned()),
        creators: vec!["Host".to_owned()],
        published_at: None,
        summary: title.to_owned(),
        content_html: None,
        thumbnail_url: None,
        audio_url: Some(format!("https://cdn.series.example.com/{slug}.mp3")),
        video_url: None,
        duration: Some(1800),
        podcast_meta: None,
        content_type: ContentType::Audio,
        has_shared_url: false,
    };

    // 0. Fresh podcast with 0 entries is NOT finished.
    let initial = fetch_pod().await;
    assert_eq!((initial.entry_count, initial.consumed_count, initial.unread_count), (0, 0, 0));
    assert!(!is_finished(&initial));

    // 1. Poll 2 episodes -> unread=2, not finished.
    let inserted = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![
                    mk_ep("Episode 1", "ep1", "guid-1"),
                    mk_ep("Episode 2", "ep2", "guid-2"),
                ],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(inserted.len(), 2);
    let ep1_id = inserted[0].0.clone();
    let ep2_id = inserted[1].0.clone();

    let after_poll = fetch_pod().await;
    assert_eq!(
        (after_poll.entry_count, after_poll.consumed_count, after_poll.unread_count),
        (2, 0, 2)
    );
    assert!(!is_finished(&after_poll));

    // 2. Finish both episodes -> feeds_all_cache invalidates and podcast is finished,
    //    while STILL remaining active for cooperative polling!
    db.items().finish_reader_item(&ep1_id, None).await.unwrap();
    db.items().finish_reader_item(&ep2_id, None).await.unwrap();

    let finished = fetch_pod().await;
    assert_eq!((finished.entry_count, finished.consumed_count, finished.unread_count), (2, 2, 0));
    assert!(finished.is_active);
    assert!(is_finished(&finished));
    let active_for_poll = db.feeds().get_active_for_cooperative_polling().await.unwrap();
    assert!(
        active_for_poll.iter().any(|f| f.id == pod.id),
        "finished podcasts must remain active for cooperative polling"
    );

    // 3. New episode polled -> feeds_all_cache invalidates and podcast reappears!
    let ep3_ins = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![mk_ep("Episode 3", "ep3", "guid-3")],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    let ep3_id = ep3_ins[0].0.clone();

    let reappeared = fetch_pod().await;
    assert_eq!(
        (reappeared.entry_count, reappeared.consumed_count, reappeared.unread_count),
        (3, 2, 1)
    );
    assert!(!is_finished(&reappeared));

    // 4. Finish Episode 3 -> finished again; then unfinish -> reappears!
    db.items().finish_reader_item(&ep3_id, None).await.unwrap();
    let finished_again = fetch_pod().await;
    assert_eq!(
        (finished_again.entry_count, finished_again.consumed_count, finished_again.unread_count),
        (3, 3, 0)
    );
    assert!(is_finished(&finished_again));

    assert!(db.items().unfinish_reader_item(&ep3_id).await.unwrap());
    let unfinished = fetch_pod().await;
    assert_eq!(
        (unfinished.entry_count, unfinished.consumed_count, unfinished.unread_count),
        (3, 2, 1)
    );
    assert!(!is_finished(&unfinished));

    // Finish Episode 3 again so we can test rebroadcasts, simulcasts, and dismiss.
    db.items().finish_reader_item(&ep3_id, None).await.unwrap();
    assert!(is_finished(&fetch_pod().await));

    // 5. Un-updated rebroadcast (has_updates = false) of ep1 -> stays finished!
    let ep1_reb_ins = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![mk_ep("Episode 1 (Encore)", "ep1-encore", "guid-1-reb")],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    let ep1_reb_id = ep1_reb_ins[0].0.clone();
    db.rebroadcast().link_entries_manual(&ep1_id, &ep1_reb_id, false).await.unwrap();

    let after_plain_reb = fetch_pod().await;
    assert_eq!(
        (after_plain_reb.entry_count, after_plain_reb.consumed_count, after_plain_reb.unread_count),
        (4, 4, 0)
    );
    assert!(is_finished(&after_plain_reb));

    // 6. Updated rebroadcast (has_updates = true) of ep2 -> reappears!
    let ep2_upd_ins = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![mk_ep("Episode 2 (Updated Edition)", "ep2-updated", "guid-2-upd")],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    let ep2_upd_id = ep2_upd_ins[0].0.clone();
    db.rebroadcast().link_entries_manual(&ep2_id, &ep2_upd_id, true).await.unwrap();

    let after_upd_reb = fetch_pod().await;
    assert_eq!(
        (after_upd_reb.entry_count, after_upd_reb.consumed_count, after_upd_reb.unread_count),
        (5, 4, 1)
    );
    assert!(!is_finished(&after_upd_reb));

    // Consume updated rebroadcast -> finished again.
    db.items().finish_reader_item(&ep2_upd_id, None).await.unwrap();
    assert!(is_finished(&fetch_pod().await));

    // 7. Simulcast episode consumed on companion YouTube feed -> stays finished!
    let ep4_ins = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![mk_ep("Episode 4", "ep4", "guid-4")],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    let ep4_id = ep4_ins[0].0.clone();
    let yt4 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&yt.id),
            title: "Episode 4 (Video)",
            url: &Url::parse("https://www.youtube.com/watch?v=finpod00004").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();
    db.items().finish_reader_item(&yt4.id, None).await.unwrap();
    db.simulcast()
        .link_entries(&ep4_id, &yt4.id, roche_core::simulcast::EntryLinkOrigin::Manual, None)
        .await
        .unwrap();

    let after_simulcast = fetch_pod().await;
    assert_eq!(
        (after_simulcast.entry_count, after_simulcast.consumed_count, after_simulcast.unread_count),
        (6, 6, 0)
    );
    assert!(is_finished(&after_simulcast));

    // 8. Dismissed-only episode (not played) -> NOT finished!
    let ep5_ins = db
        .feeds()
        .record_poll_batch(
            &pod.id,
            &PollBatch {
                title: Some("History Miniseries".to_owned()),
                items: vec![mk_ep("Episode 5 (Trailer)", "ep5", "guid-5")],
                ..PollBatch::default()
            },
        )
        .await
        .unwrap();
    let ep5_id = ep5_ins[0].0.clone();
    assert!(db.items().dismiss(&ep5_id).await.unwrap());

    let after_dismiss = fetch_pod().await;
    assert_eq!(
        (after_dismiss.entry_count, after_dismiss.consumed_count, after_dismiss.unread_count),
        (7, 6, 0)
    );
    assert!(!is_finished(&after_dismiss));
}

#[tokio::test]
async fn test_conflict_messages_cover_all_owner_variants_and_sanitize_titles() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let src_url = Url::parse("https://source.example.com/feed.xml").unwrap();
    let src = db.feeds().create(FeedType::Podcast, &src_url, Some("Source"), None).await.unwrap();

    // 1. Active named feed (with control chars & inline math stripped)
    let active_url = Url::parse("https://active-named.example.com/feed.xml").unwrap();
    db.feeds()
        .create(FeedType::Podcast, &active_url, Some("Active\n\t $E=mc^2$  Show"), None)
        .await
        .unwrap();
    let err = db.feeds().migrate_feed_url(&src.id, &active_url).await.unwrap_err();
    assert_eq!(
        err.to_string(),
        format!("Conflict: Another feed ('Active E=mc^2 Show') already uses '{active_url}'")
    );

    // 2. Paused untitled (URL-placeholder) feed
    let paused_untitled_url = Url::parse("https://paused-untitled.example.com/feed.xml").unwrap();
    let paused_untitled =
        db.feeds().create(FeedType::Podcast, &paused_untitled_url, None, None).await.unwrap();
    assert!(db.feeds().archive(&paused_untitled.id).await.unwrap());
    let err = db.feeds().migrate_feed_url(&src.id, &paused_untitled_url).await.unwrap_err();
    assert_eq!(
        err.to_string(),
        format!("Conflict: Another paused feed already uses '{paused_untitled_url}'")
    );

    // 3. Active untitled feed
    let active_untitled_url = Url::parse("https://active-untitled.example.com/feed.xml").unwrap();
    db.feeds().create(FeedType::Podcast, &active_untitled_url, None, None).await.unwrap();
    let err = db.feeds().migrate_feed_url(&src.id, &active_untitled_url).await.unwrap_err();
    assert_eq!(
        err.to_string(),
        format!("Conflict: Another feed already uses '{active_untitled_url}'")
    );

    // 4. Placeholder `feed_title` ("Share link") falls back to real `entries.title` and truncates >120 chars
    let fallback_url = Url::parse("https://fallback-title.example.com/feed.xml").unwrap();
    let long_title = format!("Long Show {}", "x".repeat(130));
    let fallback_feed =
        db.feeds().create(FeedType::Podcast, &fallback_url, Some(&long_title), None).await.unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = 'Share link' WHERE collection_id = ?")
        .bind(&fallback_feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    let err = db.feeds().migrate_feed_url(&src.id, &fallback_url).await.unwrap_err();
    let expected_prefix: String = long_title.chars().take(120).collect();
    assert_eq!(
        err.to_string(),
        format!("Conflict: Another feed ('{expected_prefix}…') already uses '{fallback_url}'")
    );

    // 5. Untitled feed with >120-char URL must NOT quote the truncated URL as a title
    let long_untitled_url = Url::parse(&format!(
        "https://long-untitled.example.com/podcasts/{}/feed.xml",
        "segment-".repeat(18)
    ))
    .unwrap();
    assert!(long_untitled_url.as_str().len() > 120);
    db.feeds().create(FeedType::Podcast, &long_untitled_url, None, None).await.unwrap();
    let err = db.feeds().migrate_feed_url(&src.id, &long_untitled_url).await.unwrap_err();
    assert_eq!(
        err.to_string(),
        format!("Conflict: Another feed already uses '{long_untitled_url}'")
    );
}

#[tokio::test]
async fn test_stale_url_poll_writes_do_not_clobber_updated_feed_url() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let old_url = Url::parse("https://stale-old.example.com/feed.xml").unwrap();
    let new_url = Url::parse("https://fresh-new.example.com/feed.xml").unwrap();
    let redirect_url = Url::parse("https://redirect-old.example.com/feed.xml").unwrap();

    let feed =
        db.feeds().create(FeedType::Podcast, &old_url, Some("Stale Guard"), None).await.unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { url: Some(&new_url), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );

    // Stale error write for old_url must not clobber new_url
    assert!(!db.feeds().mark_error_for_url(&feed.id, old_url.as_str(), "HTTP 500").await.unwrap());
    // Stale unchanged-poll write for old_url must no-op
    assert!(!db.feeds().record_unchanged_poll_for_url(&feed.id, old_url.as_str()).await.unwrap());
    // Stale batch write for old_url must be discarded without inserting items
    let stale_batch = PollBatch {
        title: Some("Old Broken Title".to_owned()),
        items: vec![PollItemCandidate {
            title: "Stale Episode".to_owned(),
            url: Url::parse("https://stale-old.example.com/ep1").unwrap(),
            guid: Some("stale-ep-1".to_owned()),
            creators: Vec::new(),
            published_at: None,
            summary: String::new(),
            content_html: None,
            thumbnail_url: None,
            audio_url: Some("https://stale-old.example.com/ep1.mp3".to_owned()),
            video_url: None,
            duration: Some(600),
            podcast_meta: None,
            content_type: ContentType::Audio,
            has_shared_url: false,
        }],
        ..PollBatch::default()
    };
    let batch_res = db
        .feeds()
        .record_poll_batch_for_url(&feed.id, old_url.as_str(), &stale_batch, false)
        .await
        .unwrap();
    assert!(batch_res.skipped_stale);
    assert!(batch_res.inserted.is_empty());
    // Stale redirect migration and favicon write from old_url must not mutate new_url
    assert!(
        !db.feeds()
            .migrate_feed_url_from_expected(&feed.id, old_url.as_str(), &redirect_url)
            .await
            .unwrap()
    );
    assert!(
        !db.feeds()
            .set_thumbnail_url_for_url(
                &feed.id,
                old_url.as_str(),
                "https://stale-old.example.com/favicon.png",
                false,
            )
            .await
            .unwrap()
    );

    let persisted = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(persisted.url, new_url);
    assert!(persisted.thumbnail_url.is_none());
    assert!(persisted.last_error.is_none());
    assert_eq!(persisted.consecutive_failures, 0);
    assert!(persisted.last_polled.is_none());
    assert_eq!(persisted.entry_count, 0);
}
