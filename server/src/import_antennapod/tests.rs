use roche_core::{
    domain::{
        AudioQueuePlacement, ConsumptionStatus, ContentType, EntryKind, FeedType, InboxState,
        NewEpisodesAction, PodcastFeedSettingsPatch, ProgressSource, VolumeBoost,
    },
    feeds::{ANTENNAPOD_SQLITE_MAGIC, AntennaPodImportReport},
};
use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
use tempfile::NamedTempFile;
use url::Url;

use super::{ImportAntennaPodError, import_antennapod_db};
use crate::db::{Db, ReadAtPatch};

async fn create_full_antennapod_fixture() -> NamedTempFile {
    let tmp = NamedTempFile::new().unwrap();
    let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();

    sqlx::query(
        "CREATE TABLE Feeds (
            id INTEGER PRIMARY KEY,
            title TEXT,
            custom_title TEXT,
            file_url TEXT,
            download_url TEXT,
            downloaded INTEGER,
            link TEXT,
            description TEXT,
            payment_link TEXT,
            last_update TEXT,
            language TEXT,
            author TEXT,
            image_url TEXT,
            type TEXT,
            feed_identifier TEXT,
            auto_download INTEGER DEFAULT 1,
            username TEXT,
            password TEXT,
            include_filter TEXT,
            exclude_filter TEXT,
            minimal_duration_filter INTEGER DEFAULT -1,
            keep_updated INTEGER DEFAULT 1,
            is_paged INTEGER DEFAULT 0,
            next_page_link TEXT,
            hide TEXT,
            sort_order INTEGER,
            last_update_failed INTEGER DEFAULT 0,
            auto_delete_action INTEGER DEFAULT 0,
            feed_playback_speed REAL DEFAULT -1.0,
            feed_volume_adaption INTEGER DEFAULT 0,
            tags TEXT,
            feed_skip_intro INTEGER DEFAULT 0,
            feed_skip_ending INTEGER DEFAULT 0,
            episode_notification INTEGER DEFAULT 0,
            new_episodes_action INTEGER DEFAULT 0,
            feed_skip_silence INTEGER,
            state INTEGER DEFAULT 0
        )",
    )
    .execute(&pool)
    .await
    .unwrap();

    sqlx::query(
        "CREATE TABLE FeedItems (
            id INTEGER PRIMARY KEY,
            title TEXT,
            pubDate INTEGER,
            read INTEGER,
            link TEXT,
            description TEXT,
            payment_link TEXT,
            media INTEGER,
            feed INTEGER,
            has_simple_chapters INTEGER DEFAULT 0,
            item_identifier TEXT,
            image_url TEXT,
            auto_download INTEGER DEFAULT 1,
            podcastindex_chapter_url TEXT,
            podcastindex_transcript_url TEXT,
            podcastindex_transcript_type TEXT,
            social_interact_url TEXT
        )",
    )
    .execute(&pool)
    .await
    .unwrap();

    sqlx::query(
        "CREATE TABLE FeedMedia (
            id INTEGER PRIMARY KEY,
            duration INTEGER,
            file_url TEXT,
            download_url TEXT,
            downloaded INTEGER,
            position INTEGER,
            filesize INTEGER,
            mime_type TEXT,
            playback_completion_date INTEGER,
            feeditem INTEGER,
            played_duration INTEGER,
            has_embedded_picture INTEGER,
            last_played_time INTEGER
        )",
    )
    .execute(&pool)
    .await
    .unwrap();

    sqlx::query(
        "CREATE TABLE SimpleChapters (
            id INTEGER PRIMARY KEY,
            title TEXT,
            start INTEGER,
            feeditem INTEGER,
            link TEXT,
            image_url TEXT
        )",
    )
    .execute(&pool)
    .await
    .unwrap();

    sqlx::query("CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
        .execute(&pool)
        .await
        .unwrap();

    sqlx::query("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
        .execute(&pool)
        .await
        .unwrap();

    // Feed 1: Active subscribed feed with rich settings
    sqlx::query(
        "INSERT INTO Feeds (id, title, custom_title, download_url, link, description, language,
            author, image_url, auto_download, include_filter, exclude_filter, minimal_duration_filter,
            keep_updated, feed_playback_speed, feed_volume_adaption, feed_skip_intro,
            feed_skip_ending, new_episodes_action, feed_skip_silence, tags, state)
         VALUES (1, 'Systems Show', 'Systems Custom', 'https://pod.example.com/systems.xml',
            'https://pod.example.com/', '<p>Systems podcast</p>', 'en', 'Alice',
            'https://cdn.example.com/systems.jpg', 1, 'kernel', 'trailer', 600,
            1, 1.5, 4, 25, 40, 3, 2, '@root\u{001e}Tech', 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 2: Active subscribed feed with new_episodes_action = 2 (NOTHING -> show_in_inbox = false)
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, keep_updated, new_episodes_action,
            feed_skip_silence, feed_volume_adaption, state)
         VALUES (2, 'Muted Feed', 'https://pod.example.com/muted.xml', 1, 2, 0, 0, 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 3: STATE_ARCHIVED (2) -> paused, show_in_inbox = false, auto_download = false
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, auto_download, keep_updated, state)
         VALUES (3, 'Archived Show', 'https://pod.example.com/archived.xml', 1, 1, 2)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 4: STATE_NOT_SUBSCRIBED (1) with NO user-touched episodes -> skipped
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, state)
         VALUES (4, 'Browsed Preview', 'https://pod.example.com/preview.xml', 1)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 5: STATE_NOT_SUBSCRIBED (1) WITH a played episode -> imported paused
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, state)
         VALUES (5, 'Touched Preview', 'https://pod.example.com/touched.xml', 1)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 6: Password-protected -> skipped (credentials must never leak!)
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, username, password, state)
         VALUES (6, 'Secret Pod', 'https://pod.example.com/secret.xml', 'bob', 'hunter2', 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 7: Local folder -> skipped
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, state)
         VALUES (7, 'Local Folder', 'antennapod_local:content://local/dir', 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Feed 8: SSRF private IP -> skipped
    sqlx::query(
        "INSERT INTO Feeds (id, title, download_url, state)
         VALUES (8, 'Internal Pod', 'http://127.0.0.1:9000/feed.xml', 0)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Episodes for Feed 1:
    // Item 101: read = -1 (NEW -> Unread inbox)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, description, feed, item_identifier,
            podcastindex_chapter_url, podcastindex_transcript_url, podcastindex_transcript_type)
         VALUES (101, 'New Ep 101', 1700000000000, -1, 'https://pod.example.com/ep101',
            '<p>Show notes</p><script>evil()</script>', 1, 'guid-101',
            'https://cdn.example.com/101.json', 'https://cdn.example.com/101.vtt', 'text/vtt')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, position, filesize, mime_type, feeditem)
         VALUES (1001, 1800000, 'https://cdn.example.com/ep101.mp3', 0, 25000000, 'audio/mpeg', 101)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 102: read = 0 (UNPLAYED, in-progress 99% -> capped at 0.97, InboxState::None, chapters, queued #1, favorited)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, description, feed, item_identifier, has_simple_chapters)
         VALUES (102, 'In Progress Ep 102', 1700010000000, 0, 'https://pod.example.com/ep102',
            '<p>Episode 102 notes</p>', 1, 'guid-102', 1)",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, position, filesize, mime_type, feeditem, last_played_time)
         VALUES (1002, 1000000, 'https://cdn.example.com/ep102.mp3', 990000, 15000000, 'audio/mpeg', 102, 1700050000000)",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO SimpleChapters (id, title, start, feeditem, link, image_url)
         VALUES (1, 'Intro', 0, 102, 'https://pod.example.com/intro', NULL),
                (2, 'Deep Dive', 300000, 102, 'http://127.0.0.1/bad', 'https://cdn.example.com/ch2.png')",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 103: read = 1 (PLAYED -> finished, progress = 1.0, diary consumed log, even though still in Queue -> excluded from queue!)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, feed, item_identifier)
         VALUES (103, 'Finished Ep 103', 1700020000000, 1, 'https://pod.example.com/ep103', 1, 'guid-103')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, position, filesize, mime_type, playback_completion_date, feeditem, played_duration)
         VALUES (1003, 1200000, 'https://cdn.example.com/ep103.mp3', 1200000, 18000000, 'audio/mpeg', 1700090000000, 103, 1200000)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 104: Video podcast episode (video/mp4, read = 0, queued #2 -> Unread so eligible for Up Next)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, feed, item_identifier)
         VALUES (104, 'Video Ep 104', 1700030000000, 0, NULL, 1, 'guid-104')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, position, filesize, mime_type, feeditem)
         VALUES (1004, 2400000, 'https://cdn.example.com/ep104.mp4', 0, 120000000, 'video/mp4', 104)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 105: Cleared from AntennaPod Inbox (read = 0, position = 0, NOT queued -> Dismissed, !is_finished)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, feed, item_identifier)
         VALUES (105, 'Cleared Back Catalog Ep 105', 1699900000000, 0, 'https://pod.example.com/ep105', 1, 'guid-105')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, position, filesize, mime_type, feeditem)
         VALUES (1005, 900000, 'https://cdn.example.com/ep105.mp3', 0, 12000000, 'audio/mpeg', 105)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 501: Played episode on Feed 5 (STATE_NOT_SUBSCRIBED -> triggers keeping Feed 5 paused)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, feed, item_identifier)
         VALUES (501, 'Played On Preview', 1700040000000, 1, 'https://pod.example.com/touched/1', 5, 'guid-501')",
    )
    .execute(&pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO FeedMedia (id, duration, download_url, mime_type, feeditem)
         VALUES (5001, 600000, 'https://cdn.example.com/touched1.mp3', 'audio/mpeg', 501)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Item 401: Untouched episode on Feed 4 (skipped along with Feed 4)
    sqlx::query(
        "INSERT INTO FeedItems (id, title, pubDate, read, link, feed)
         VALUES (401, 'Preview Untouched', 1700040000000, -1, 'https://pod.example.com/preview/1', 4)",
    )
    .execute(&pool)
    .await
    .unwrap();

    // Favorites & Queue
    sqlx::query("INSERT INTO Favorites (id, feeditem, feed) VALUES (1, 102, 1), (2, 103, 1)")
        .execute(&pool)
        .await
        .unwrap();
    // Queue order: 102, 103 (finished -> skipped), 104, 102 (duplicate -> deduped)
    sqlx::query(
        "INSERT INTO Queue (id, feeditem, feed) VALUES (1, 102, 1), (2, 103, 1), (3, 104, 1), (4, 102, 1)",
    )
    .execute(&pool)
    .await
    .unwrap();

    pool.close().await;
    tmp
}

#[tokio::test]
async fn test_antennapod_dry_run_commit_idempotency_and_monotonic_reimport() {
    let fixture = create_full_antennapod_fixture().await;
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Pre-seed an existing Roche episode in Up Next to verify imported queue merges ahead of it
    let existing_pod_url = Url::parse("https://existing.example.com/rss.xml").unwrap();
    let existing_pod = db
        .feeds()
        .create(FeedType::Podcast, &existing_pod_url, Some("Existing Roche Pod"), None)
        .await
        .unwrap();
    let existing_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel><title>Existing Roche Pod</title>
    <item>
        <title>Existing Queued Ep</title>
        <guid>existing-q-1</guid>
        <link>https://existing.example.com/ep/1</link>
        <enclosure url="https://cdn.existing.example.com/ep1.mp3" length="5000" type="audio/mpeg"/>
        <itunes:duration>05:00</itunes:duration>
    </item></channel></rss>"#;
    let ex_batch =
        crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, existing_xml).unwrap();
    let ex_ep_id =
        db.feeds().record_poll_batch(&existing_pod.id, &ex_batch).await.unwrap()[0].0.clone();
    db.audio_queue().add_to_audio_queue(&ex_ep_id, AudioQueuePlacement::End, None).await.unwrap();

    // 1. Dry-run performs ZERO writes and produces exact preview counts
    let dry = import_antennapod_db(&db, fixture.path(), true).await.unwrap();
    assert!(dry.dry_run);
    assert_eq!(dry.feeds_created, 4); // feeds 1, 2, 3, 5
    assert_eq!(dry.feeds_skipped, 4); // feeds 4, 6, 7, 8
    assert_eq!(dry.episodes_created, 6); // 101, 102, 103, 104, 105, 501
    assert_eq!(dry.episodes_skipped, 1); // 401
    assert_eq!(dry.finished_logged, 2); // 103, 501
    assert_eq!(dry.favorites_added, 2); // 102, 103
    assert_eq!(dry.chapters_imported, 2); // 2 chapters on 102
    assert_eq!(dry.queue_items_restored, 2); // 102, 104 (103 finished excluded)
    assert!(dry.warnings.iter().all(|w| !w.contains("hunter2")));
    // Verify ZERO writes happened during dry-run
    assert_eq!(db.feeds().list().await.unwrap().len(), 1);
    assert_eq!(db.audio_queue().list_audio_queue().await.unwrap().len(), 1);

    // 2. Commit matches dry-run counts and persists all state losslessly
    let report = import_antennapod_db(&db, fixture.path(), false).await.unwrap();
    assert!(!report.dry_run);
    assert_eq!(report.feeds_created, dry.feeds_created);
    assert_eq!(report.feeds_skipped, dry.feeds_skipped);
    assert_eq!(report.episodes_created, dry.episodes_created);
    assert_eq!(report.episodes_skipped, dry.episodes_skipped);
    assert_eq!(report.finished_logged, dry.finished_logged);
    assert_eq!(report.favorites_added, dry.favorites_added);
    assert_eq!(report.chapters_imported, dry.chapters_imported);
    assert_eq!(report.queue_items_restored, dry.queue_items_restored);

    let feeds = db.feeds().list().await.unwrap();
    let f1 =
        feeds.iter().find(|f| f.url.as_str() == "https://pod.example.com/systems.xml").unwrap();
    assert_eq!(f1.title.as_deref(), Some("Systems Custom"));
    assert!(f1.is_active);
    assert!(f1.show_in_inbox);
    assert!(f1.podcast_settings.auto_download_episodes);
    assert_eq!(f1.podcast_settings.custom_playback_speed, Some(1.5));
    assert_eq!(f1.podcast_settings.skip_intro_secs, 25);
    assert_eq!(f1.podcast_settings.skip_ending_secs, 40);
    assert_eq!(f1.podcast_settings.skip_silence, Some(true));
    assert_eq!(f1.podcast_settings.volume_boost, Some(VolumeBoost::MediumBoost));
    assert_eq!(f1.podcast_settings.new_episodes_action, NewEpisodesAction::QueueBottom);
    assert_eq!(f1.podcast_settings.include_filter, "kernel");
    assert_eq!(f1.podcast_settings.exclude_filter, "trailer");
    assert_eq!(f1.podcast_settings.min_duration_secs, Some(600));
    assert_eq!(
        f1.unread_count, 3,
        "ep101 (NEW), ep102 (in-progress+queued), ep104 (queued) are unread; ep103 (played) and ep105 (cleared back catalog) must not inflate unread_count"
    );

    let f2 = feeds.iter().find(|f| f.url.as_str() == "https://pod.example.com/muted.xml").unwrap();
    assert!(f2.is_active);
    assert!(!f2.show_in_inbox);
    assert_eq!(f2.podcast_settings.skip_silence, Some(false));
    assert_eq!(f2.podcast_settings.volume_boost, None);

    let f3 =
        feeds.iter().find(|f| f.url.as_str() == "https://pod.example.com/archived.xml").unwrap();
    assert!(!f3.is_active);
    assert!(!f3.show_in_inbox);
    assert!(!f3.podcast_settings.auto_download_episodes);

    let f5 =
        feeds.iter().find(|f| f.url.as_str() == "https://pod.example.com/touched.xml").unwrap();
    assert!(!f5.is_active);
    assert!(!f5.show_in_inbox);

    // Check episodes for Feed 1 (all 5 must be visible in feed view!)
    let f1_items = db.items().list(None, Some(&f1.id), None).await.unwrap();
    assert_eq!(f1_items.len(), 5);
    let ep101 = f1_items.iter().find(|i| i.title == "New Ep 101").unwrap();
    assert_eq!(ep101.inbox_state, InboxState::Unread);
    assert_eq!(
        ep101.published_at.map(roche_core::UtcDateTime::timestamp_secs),
        Some(1_700_000_000)
    );
    let ep101_full = db.items().get(&ep101.id).await.unwrap().unwrap();
    let ep101_html = ep101_full.content_html.as_deref().unwrap_or("");
    assert!(ep101_html.contains("Show notes"));
    assert!(!ep101_html.contains("<script"));

    let ep102 = f1_items.iter().find(|i| i.title == "In Progress Ep 102").unwrap();
    assert_eq!(ep102.inbox_state, InboxState::Unread);
    assert!(!ep102.is_finished);
    assert!((ep102.read_progress - 0.97).abs() < 1e-6);
    assert!(ep102.is_favorite);
    let meta102 = db.items().get_metadata(&ep102.id).await.unwrap().unwrap();
    assert_eq!(meta102["chapters"].as_array().unwrap().len(), 2);
    assert!(meta102["chapters"][1].get("link").is_none(), "SSRF chapter link stripped");
    assert_eq!(meta102["played_duration_ms"], 990_000);

    let ep103 = f1_items.iter().find(|i| i.title == "Finished Ep 103").unwrap();
    assert_eq!(ep103.inbox_state, InboxState::Dismissed);
    assert!(ep103.is_finished);
    assert!(ep103.is_favorite);
    assert!((ep103.read_progress - 1.0).abs() < 1e-6);
    let detail103 = db.catalog().get_entry_detail(&ep103.id).await.unwrap().unwrap();
    assert_eq!(
        detail103.log_history.iter().filter(|l| l.status == ConsumptionStatus::Consumed).count(),
        1
    );

    let ep104 = f1_items.iter().find(|i| i.title == "Video Ep 104").unwrap();
    assert_eq!(ep104.inbox_state, InboxState::Unread);
    assert_eq!(ep104.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(ep104.content_type, ContentType::Video);
    assert_eq!(ep104.video_url.as_deref(), Some("https://cdn.example.com/ep104.mp4"));

    let ep105 = f1_items.iter().find(|i| i.title == "Cleared Back Catalog Ep 105").unwrap();
    assert_eq!(ep105.inbox_state, InboxState::Dismissed);
    assert!(!ep105.is_finished);
    assert!(ep105.read_at.is_none());
    assert!((ep105.read_progress - 0.0).abs() < 1e-6);

    // Queue order: pre-existing [ex_ep_id] preserved, newly imported [ep102, ep104] appended
    let queue_ids: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(queue_ids, vec![ex_ep_id.clone(), ep102.id.clone(), ep104.id.clone()]);

    // 3. Re-import is 100% idempotent
    let rerun = import_antennapod_db(&db, fixture.path(), false).await.unwrap();
    assert_eq!(rerun.feeds_created, 0);
    assert_eq!(rerun.feeds_matched, 4);
    assert_eq!(rerun.feeds_updated, 0);
    assert_eq!(rerun.episodes_created, 0);
    assert_eq!(rerun.episodes_updated, 0);
    assert_eq!(rerun.finished_logged, 0);
    assert_eq!(rerun.favorites_added, 0);
    assert_eq!(rerun.chapters_imported, 0);
    assert_eq!(rerun.queue_items_restored, 0);
    let queue_after_rerun: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(queue_after_rerun, queue_ids);

    // 4. Monotonic protection: Roche user customizations & forward progress are never clobbered
    let custom_patch = PodcastFeedSettingsPatch {
        custom_playback_speed: Some(Some(2.25)),
        volume_boost: Some(Some(VolumeBoost::Off)),
        ..Default::default()
    };
    db.feeds()
        .update_with_options(
            &f1.id,
            crate::db::UpdateFeedParams {
                podcast_settings: Some(&custom_patch),
                ..crate::db::UpdateFeedParams::default()
            },
        )
        .await
        .unwrap();
    db.items()
        .update_with_source(
            &ep101.id,
            None,
            None,
            Some(0.65),
            ReadAtPatch::Unchanged,
            Some(ProgressSource::Audio),
        )
        .await
        .unwrap();
    db.items().finish_reader_item(&ep102.id, None).await.unwrap();

    let after_custom = import_antennapod_db(&db, fixture.path(), false).await.unwrap();
    assert_eq!(after_custom.feeds_updated, 0);
    assert_eq!(
        db.feeds().get(&f1.id).await.unwrap().unwrap().podcast_settings.custom_playback_speed,
        Some(2.25)
    );
    assert_eq!(
        db.feeds().get(&f1.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        Some(VolumeBoost::Off)
    );
    let ep101_after = db.items().get(&ep101.id).await.unwrap().unwrap();
    assert!((ep101_after.read_progress - 0.65).abs() < 1e-6);
    let ep102_after = db.items().get(&ep102.id).await.unwrap().unwrap();
    assert!(ep102_after.is_finished, "finished episode must never be un-finished on re-import");
    assert!(
        !db.audio_queue().list_audio_queue().await.unwrap().into_iter().any(|i| i.id == ep102.id),
        "finished episode must never be re-added to Up Next on re-import"
    );
}

#[tokio::test]
async fn test_antennapod_legacy_schema_and_invalid_files() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Minimal legacy AntennaPod schema (no state, feed_skip_silence, podcastindex_*, Favorites, Queue, SimpleChapters)
    let legacy = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(legacy.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO Feeds (id, title, download_url) VALUES (1, 'Legacy Pod', 'https://legacy.example.com/rss.xml')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedItems (id, title, pubDate, read, link, feed)
             VALUES (10, 'Legacy Ep', 1700000000000, 1, 'https://legacy.example.com/ep10', 1)",
        )
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
    }

    let report = import_antennapod_db(&db, legacy.path(), false).await.unwrap();
    assert_eq!(report.feeds_created, 1);
    assert_eq!(report.episodes_created, 1);
    assert_eq!(report.finished_logged, 1);

    // 2. Non-SQLite file rejected
    let bad_magic = NamedTempFile::new().unwrap();
    std::fs::write(bad_magic.path(), b"hello world not sqlite").unwrap();
    assert!(matches!(
        import_antennapod_db(&db, bad_magic.path(), false).await,
        Err(ImportAntennaPodError::InvalidBackup(_))
    ));

    // 3. Valid SQLite DB missing Feeds/FeedItems tables rejected
    let wrong_schema = NamedTempFile::new().unwrap();
    {
        let opts =
            SqliteConnectOptions::new().filename(wrong_schema.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE unrelated (id INTEGER PRIMARY KEY)")
            .execute(&pool)
            .await
            .unwrap();
        pool.close().await;
    }
    let header = std::fs::read(wrong_schema.path()).unwrap();
    assert_eq!(&header[..16], ANTENNAPOD_SQLITE_MAGIC);
    assert!(matches!(
        import_antennapod_db(&db, wrong_schema.path(), false).await,
        Err(ImportAntennaPodError::InvalidBackup(_))
    ));
}

#[tokio::test]
async fn test_antennapod_tombstone_clearing_sync_seq_backfill_dismissed_queue_and_enclosure_match()
{
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // --- Part A: Tombstone clearing on deleted feed & deleted episode ---
    let del_feed_url = Url::parse("https://reimport.example.com/rss.xml").unwrap();
    let del_feed = db
        .feeds()
        .create(FeedType::Podcast, &del_feed_url, Some("Deleted Pod"), None)
        .await
        .unwrap();
    let del_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel><title>Deleted Pod</title>
    <item>
        <title>Deleted Ep</title>
        <link>https://reimport.example.com/ep1</link>
        <enclosure url="https://cdn.reimport.example.com/ep1.mp3" length="5000" type="audio/mpeg"/>
    </item></channel></rss>"#;
    let del_batch =
        crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, del_xml).unwrap();
    let del_ep_id =
        db.feeds().record_poll_batch(&del_feed.id, &del_batch).await.unwrap()[0].0.clone();
    assert!(db.items().delete(&del_ep_id).await.unwrap());
    assert!(db.feeds().delete(&del_feed.id).await.unwrap());

    let tomb_before: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type IN ('feed', 'item')",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(tomb_before >= 2, "deleting feed + episode should leave tombstones");

    // --- Part B: Existing feed with 3 episodes for backfill, dismissed-queue, and enclosure-fallback ---
    let live_feed_url = Url::parse("https://live.example.com/rss.xml").unwrap();
    let live_feed =
        db.feeds().create(FeedType::Podcast, &live_feed_url, Some("Live Pod"), None).await.unwrap();
    let live_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel><title>Live Pod</title>
    <item>
        <title>Backfill Target</title>
        <pubDate>Tue, 14 Nov 2023 22:13:20 +0000</pubDate>
        <description>Initial summary</description>
        <link>https://live.example.com/ep-backfill</link>
        <enclosure url="https://cdn.live.example.com/ep-backfill.mp3" length="12345" type="audio/mpeg"/>
    </item>
    <item>
        <title>Dismissed Target</title>
        <guid>dismissed-guid</guid>
        <pubDate>Tue, 14 Nov 2023 22:13:20 +0000</pubDate>
        <link>https://live.example.com/ep-dismissed</link>
        <enclosure url="https://cdn.live.example.com/ep-dismissed.mp3" length="9000" type="audio/mpeg"/>
        <itunes:duration>10:00</itunes:duration>
    </item>
    <item>
        <title>Enclosure Match Target</title>
        <link>https://live.example.com/old-permalink</link>
        <enclosure url="https://cdn.live.example.com/shared-audio.mp3" length="8000" type="audio/mpeg"/>
    </item>
    </channel></rss>"#;
    let live_batch =
        crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, live_xml).unwrap();
    let inserted_live = db.feeds().record_poll_batch(&live_feed.id, &live_batch).await.unwrap();
    let backfill_id = inserted_live
        .iter()
        .find(|(_, cand)| cand.title == "Backfill Target")
        .map(|(id, _)| id.clone())
        .unwrap();
    let dismissed_id = inserted_live
        .iter()
        .find(|(_, cand)| cand.title == "Dismissed Target")
        .map(|(id, _)| id.clone())
        .unwrap();
    let enc_match_id = inserted_live
        .iter()
        .find(|(_, cand)| cand.title == "Enclosure Match Target")
        .map(|(id, _)| id.clone())
        .unwrap();

    // Strip content_html and entry_media on backfill_id so AntennaPod import backfills them + feed_guid
    sqlx::query(
        "UPDATE entry_content SET content_html = NULL, content_html_zstd = NULL, content_html_bytes = 0 WHERE entry_id = ?",
    )
        .bind(&backfill_id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("DELETE FROM entry_media WHERE entry_id = ?")
        .bind(&backfill_id)
        .execute(db.pool())
        .await
        .unwrap();
    let sync_seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&backfill_id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    // Dismiss dismissed_id in Roche so it must stay out of Up Next even though it's in backup Queue
    db.items().dismiss(&dismissed_id).await.unwrap();

    // Build synthetic AntennaPod DB testing all 5 scenarios (plus duplicate download_url)
    let tmp = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, keep_updated INTEGER, state INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, link TEXT, description TEXT, feed INTEGER, item_identifier TEXT)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, duration INTEGER, download_url TEXT, position INTEGER, filesize INTEGER, mime_type TEXT, feeditem INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
            .execute(&pool)
            .await
            .unwrap();

        // Feed 1 & Feed 2: duplicate download_url of previously-deleted feed
        sqlx::query(
            "INSERT INTO Feeds VALUES
             (1, 'Deleted Pod', 'https://reimport.example.com/rss.xml', 1, 0),
             (2, 'Deleted Pod Dup', 'https://reimport.example.com/rss.xml', 1, 0),
             (3, 'Live Pod', 'https://live.example.com/rss.xml', 1, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Item 10: re-imported previously-deleted episode
        // Item 20: backfills content_html + feed_guid + entry_media on backfill_id
        // Item 21: dismissed_id in Queue -> must NOT enter UP_NEXT
        // Item 22: GUID-less, different link, matching enclosure URL -> must match enc_match_id (not create duplicate)
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (10, 'Deleted Ep', 1700000000000, -1, 'https://reimport.example.com/ep1', '<p>Back</p>', 1, 'del-guid'),
             (20, 'Backfill Target', 1700001000000, -1, 'https://live.example.com/ep-backfill', '<p>Backfilled notes</p>', 3, 'backfill-guid'),
             (21, 'Dismissed Target', 1700002000000, 0, 'https://live.example.com/ep-dismissed', NULL, 3, 'dismissed-guid'),
             (22, 'Enclosure Match Target', 1700003000000, 1, 'https://live.example.com/new-permalink', NULL, 3, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES
             (100, 600000, 'https://cdn.reimport.example.com/ep1.mp3', 0, 5000, 'audio/mpeg', 10),
             (200, 720000, 'https://cdn.live.example.com/ep-backfill.mp3', 0, 12345, 'audio/mpeg', 20),
             (201, 600000, 'https://cdn.live.example.com/ep-dismissed.mp3', 0, 9000, 'audio/mpeg', 21),
             (202, 600000, 'https://cdn.live.example.com/shared-audio.mp3', 600000, 8000, 'audio/mpeg', 22)",
        )
        .execute(&pool)
        .await
        .unwrap();
        // Queue only contains the pre-existing Dismissed episode (item 21)
        sqlx::query("INSERT INTO Queue VALUES (1, 21, 3)").execute(&pool).await.unwrap();
        pool.close().await;
    }

    // Dry-run matches commit on duplicate feed URLs, backfill, dismissed-queue exclusion, and enclosure match
    let dry = import_antennapod_db(&db, tmp.path(), true).await.unwrap();
    assert_eq!(dry.feeds_created, 1, "duplicate download_url in backup must count once");
    assert_eq!(dry.feeds_matched, 2, "live feed + second duplicate row");
    assert_eq!(
        dry.episodes_created, 1,
        "only deleted ep 10 is created; ep 22 matches via enclosure URL"
    );
    assert_eq!(
        dry.episodes_updated, 2,
        "backfill_id (content/guid/media) + enc_match_id (promoted to finished)"
    );
    assert_eq!(dry.queue_items_restored, 0, "dismissed episode must not be queued");

    let commit = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(commit.feeds_created, dry.feeds_created);
    assert_eq!(commit.feeds_matched, dry.feeds_matched);
    assert_eq!(commit.episodes_created, dry.episodes_created);
    assert_eq!(commit.episodes_updated, dry.episodes_updated);
    assert_eq!(commit.queue_items_restored, 0);

    // 1. Tombstones for re-imported feed & episode were cleared
    let remaining_tombs: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type IN ('feed', 'item')",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(remaining_tombs, 0, "re-imported feed & episode tombstones must be cleared");

    // 2. Backfilled content_html / feed_guid / entry_media advanced entries.sync_seq
    let sync_seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&backfill_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        sync_seq_after > sync_seq_before,
        "backfilling content/guid/media must advance entries.sync_seq ({sync_seq_after} > {sync_seq_before})"
    );
    let backfilled = db.items().get(&backfill_id).await.unwrap().unwrap();
    assert!(backfilled.content_html.as_deref().unwrap_or("").contains("Backfilled notes"));
    assert_eq!(
        backfilled.audio_url.as_deref(),
        Some("https://cdn.live.example.com/ep-backfill.mp3")
    );

    // 3. Pre-existing Dismissed episode was NOT inserted into UP_NEXT_COLLECTION_ID (no zombie row!)
    let up_next_rows: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(roche_core::identity::UP_NEXT_COLLECTION_ID)
    .bind(&dismissed_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(up_next_rows, 0, "dismissed episode must not leave a zombie UP_NEXT row");

    // 4. GUID-less episode matched existing entry via enclosure URL (no duplicate created, promoted to finished)
    let live_items = db.items().list(None, Some(&live_feed.id), None).await.unwrap();
    assert_eq!(live_items.len(), 3, "enclosure URL match must not create a 4th duplicate episode");
    let matched_ep = db.items().get(&enc_match_id).await.unwrap().unwrap();
    assert!(matched_ep.is_finished, "enclosure-matched episode should be promoted to finished");
}

#[tokio::test]
async fn test_antennapod_shared_homepage_and_cross_feed_links_preserve_all_episodes_and_dry_run_parity()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let tmp = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT, keep_updated INTEGER, state INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, link TEXT, description TEXT, feed INTEGER, item_identifier TEXT)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, duration INTEGER, download_url TEXT, position INTEGER, filesize INTEGER, mime_type TEXT, playback_completion_date INTEGER, feeditem INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
            .execute(&pool)
            .await
            .unwrap();

        // Podcast A (homepage https://show-a.example.com/) & Podcast B (network https://network.example.com/)
        sqlx::query(
            "INSERT INTO Feeds VALUES
             (1, 'Show A', 'https://show-a.example.com/feed.xml', 'https://show-a.example.com/', 1, 0),
             (2, 'Show B', 'https://show-b.example.com/feed.xml', 'https://network.example.com/', 1, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Podcast A:
        //  101: shared homepage link, finished (read = 1)
        //  102: SAME shared homepage link, unplayed, favorited + queued #1 (must NOT collide with finished 101!)
        //  103: SAME shared homepage link, new (read = -1)
        //  104: cross-feed shared network link (shared with Podcast B's 201 & 202!), unplayed + queued #2
        // Podcast B:
        //  201: SAME cross-feed network link, unique audio, favorited
        //  202: SAME cross-feed network link, NO media URL (text-only with unique GUID!)
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (101, 'A Ep 1 Finished', 1700000000000, 1, 'https://show-a.example.com/', '<p>1</p>', 1, 'a-guid-1'),
             (102, 'A Ep 2 Fav Queued', 1700010000000, 0, 'https://show-a.example.com/', '<p>2</p>', 1, 'a-guid-2'),
             (103, 'A Ep 3 New', 1700020000000, -1, 'https://show-a.example.com/', '<p>3</p>', 1, 'a-guid-3'),
             (104, 'A Ep 4 Network Link', 1700030000000, 0, 'https://network.example.com/', '<p>4</p>', 1, 'a-guid-4'),
             (201, 'B Ep 1 Network Link', 1700040000000, -1, 'https://network.example.com/', '<p>B1</p>', 2, 'b-guid-1'),
             (202, 'B Ep 2 Text Only Shared', 1700050000000, -1, 'https://network.example.com/', '<p>B2</p>', 2, 'b-guid-2')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES
             (1001, 600000, 'https://cdn.show-a.example.com/ep1.mp3', 600000, 10000, 'audio/mpeg', 1700005000000, 101),
             (1002, 600000, 'https://cdn.show-a.example.com/ep2.mp3', 120000, 11000, 'audio/mpeg', 0, 102),
             (1003, 600000, 'https://cdn.show-a.example.com/ep3.mp3', 0, 12000, 'audio/mpeg', 0, 103),
             (1004, 600000, 'https://cdn.show-a.example.com/ep4.mp3', 0, 13000, 'audio/mpeg', 0, 104),
             (2001, 600000, 'https://cdn.show-b.example.com/ep1.mp3', 0, 14000, 'audio/mpeg', 0, 201)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("INSERT INTO Favorites VALUES (1, 102, 1), (2, 201, 2)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("INSERT INTO Queue VALUES (1, 102, 1), (2, 104, 1)")
            .execute(&pool)
            .await
            .unwrap();
        pool.close().await;
    }

    // 1. Dry-run and commit MUST agree 100% identically on every single count!
    let dry = import_antennapod_db(&db, tmp.path(), true).await.unwrap();
    let commit = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(dry.feeds_created, 2);
    assert_eq!(dry.episodes_created, 6);
    assert_eq!(dry.episodes_updated, 0);
    assert_eq!(dry.finished_logged, 1);
    assert_eq!(dry.favorites_added, 2);
    assert_eq!(dry.queue_items_restored, 2);

    assert_eq!(commit.feeds_created, dry.feeds_created);
    assert_eq!(commit.feeds_matched, dry.feeds_matched);
    assert_eq!(commit.feeds_updated, dry.feeds_updated);
    assert_eq!(commit.feeds_skipped, dry.feeds_skipped);
    assert_eq!(commit.episodes_created, dry.episodes_created);
    assert_eq!(commit.episodes_updated, dry.episodes_updated);
    assert_eq!(commit.episodes_skipped, dry.episodes_skipped);
    assert_eq!(commit.finished_logged, dry.finished_logged);
    assert_eq!(commit.favorites_added, dry.favorites_added);
    assert_eq!(commit.chapters_imported, dry.chapters_imported);
    assert_eq!(commit.queue_items_restored, dry.queue_items_restored);

    // 2. All 6 episodes exist as distinct rows with distinct IDs, favorites, and Up Next order preserved
    let feeds = db.feeds().list().await.unwrap();
    let feed_a =
        feeds.iter().find(|f| f.url.as_str() == "https://show-a.example.com/feed.xml").unwrap();
    let feed_b =
        feeds.iter().find(|f| f.url.as_str() == "https://show-b.example.com/feed.xml").unwrap();
    let items_a = db.items().list(None, Some(&feed_a.id), None).await.unwrap();
    let items_b = db.items().list(None, Some(&feed_b.id), None).await.unwrap();
    assert_eq!(items_a.len(), 4);
    assert_eq!(items_b.len(), 2);

    let all_ids: std::collections::HashSet<&str> =
        items_a.iter().chain(items_b.iter()).map(|i| i.id.as_str()).collect();
    assert_eq!(all_ids.len(), 6, "every episode must have a distinct entry ID");

    let ep_a1 = items_a.iter().find(|i| i.title == "A Ep 1 Finished").unwrap();
    let ep_a2 = items_a.iter().find(|i| i.title == "A Ep 2 Fav Queued").unwrap();
    let ep_a4 = items_a.iter().find(|i| i.title == "A Ep 4 Network Link").unwrap();
    let show_b_ep1 = items_b.iter().find(|i| i.title == "B Ep 1 Network Link").unwrap();
    assert!(ep_a1.is_finished);
    assert!(!ep_a2.is_finished);
    assert!(ep_a2.is_favorite);
    assert!(show_b_ep1.is_favorite);

    let queue_ids: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(queue_ids, vec![ep_a2.id.clone(), ep_a4.id.clone()]);

    // 3. Re-import is 100% idempotent (dry-run & commit both report zero changes)
    let rerun_dry = import_antennapod_db(&db, tmp.path(), true).await.unwrap();
    assert_eq!(rerun_dry.episodes_created, 0);
    assert_eq!(rerun_dry.episodes_updated, 0);
    assert_eq!(rerun_dry.finished_logged, 0);
    assert_eq!(rerun_dry.favorites_added, 0);
    assert_eq!(rerun_dry.queue_items_restored, 0);

    let rerun = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(rerun.episodes_created, 0);
    assert_eq!(rerun.episodes_updated, 0);
    assert_eq!(rerun.finished_logged, 0);
    assert_eq!(rerun.favorites_added, 0);
    assert_eq!(rerun.queue_items_restored, 0);

    // 4. Subsequent live RSS poll of Show A with the exact same shared homepage <link> does NOT
    //    duplicate existing episodes and adds a new episode cleanly!
    let live_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0">
      <channel>
        <title>Show A</title>
        <link>https://show-a.example.com/</link>
        <item>
          <title>A Ep 1 Finished</title>
          <guid isPermaLink="false">a-guid-1</guid>
          <link>https://show-a.example.com/</link>
          <enclosure url="https://cdn.show-a.example.com/ep1.mp3" length="10000" type="audio/mpeg"/>
        </item>
        <item>
          <title>A Ep 5 Brand New</title>
          <guid isPermaLink="false">a-guid-5</guid>
          <link>https://show-a.example.com/</link>
          <enclosure url="https://cdn.show-a.example.com/ep5.mp3" length="15000" type="audio/mpeg"/>
        </item>
      </channel>
    </rss>"#;
    let live_batch = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        live_rss,
        Some(&feed_a.url),
        false,
    )
    .unwrap();
    let polled = db.feeds().record_poll_batch(&feed_a.id, &live_batch).await.unwrap();
    assert_eq!(polled.len(), 1);
    assert_eq!(polled[0].1.title, "A Ep 5 Brand New");
    assert_eq!(db.items().list(None, Some(&feed_a.id), None).await.unwrap().len(), 5);
}

#[derive(Debug, PartialEq, Eq)]
struct ServerDbStateSnapshot {
    sync_clock: (i64, i64, String, i64),
    table_counts: Vec<(&'static str, i64)>,
    existing_rows_seq_hlc: Vec<(String, String, i64)>,
    queue_ids: Vec<String>,
    fts_matches: i64,
}

async fn snapshot_server_db_state(db: &Db, tracked_ids: &[&str]) -> ServerDbStateSnapshot {
    let sync_clock: (i64, i64, String, i64) = sqlx::query_as(
        "SELECT current_seq, min_retained_seq, last_hlc, restore_epoch FROM sync_clock WHERE id = 1",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();

    let tables: [(&'static str, &'static str); 11] = [
        ("feed_sources", "SELECT COUNT(*) FROM feed_sources"),
        ("entries", "SELECT COUNT(*) FROM entries"),
        ("entry_content", "SELECT COUNT(*) FROM entry_content"),
        ("entry_state", "SELECT COUNT(*) FROM entry_state"),
        ("entry_identifiers", "SELECT COUNT(*) FROM entry_identifiers"),
        ("entry_media", "SELECT COUNT(*) FROM entry_media"),
        ("collection_specs", "SELECT COUNT(*) FROM collection_specs"),
        ("collection_entries", "SELECT COUNT(*) FROM collection_entries"),
        ("collection_generators", "SELECT COUNT(*) FROM collection_generators"),
        ("consumption_log", "SELECT COUNT(*) FROM consumption_log"),
        ("sync_tombstones", "SELECT COUNT(*) FROM sync_tombstones"),
    ];
    let mut table_counts = Vec::with_capacity(tables.len());
    for (table, sql) in tables {
        let count: i64 = sqlx::query_scalar(sql).fetch_one(db.pool()).await.unwrap();
        table_counts.push((table, count));
    }

    let mut existing_rows_seq_hlc = Vec::with_capacity(tracked_ids.len());
    for id in tracked_ids {
        let (hlc, sync_seq): (String, i64) =
            sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
                .bind(id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        existing_rows_seq_hlc.push(((*id).to_owned(), hlc, sync_seq));
    }

    let queue_ids: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    let fts_matches: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Archived'")
            .fetch_one(db.pool())
            .await
            .unwrap();

    ServerDbStateSnapshot {
        sync_clock,
        table_counts,
        existing_rows_seq_hlc,
        queue_ids,
        fts_matches,
    }
}

#[tokio::test]
async fn test_antennapod_dry_run_rolls_back_all_tables_hlc_and_sync_seq_with_exact_commit_parity() {
    let fixture = create_full_antennapod_fixture().await;
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Seed existing feed matching Feed 1 (with placeholder URL title so dry-run updates it)
    //    and pre-existing Ep 103 in Up Next (backup marks it finished -> dry-run prunes it in-tx).
    let f1_url = Url::parse("https://pod.example.com/systems.xml").unwrap();
    let f1 = db
        .feeds()
        .create(FeedType::Podcast, &f1_url, Some("https://pod.example.com/systems.xml"), None)
        .await
        .unwrap();
    let seed_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel><title>https://pod.example.com/systems.xml</title>
    <item>
        <title>Finished Ep 103</title>
        <guid>guid-103</guid>
        <link>https://pod.example.com/ep103</link>
        <enclosure url="https://cdn.example.com/ep103.mp3" length="18000000" type="audio/mpeg"/>
        <itunes:duration>20:00</itunes:duration>
    </item></channel></rss>"#;
    let seed_batch =
        crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, seed_xml).unwrap();
    let ep103_id = db.feeds().record_poll_batch(&f1.id, &seed_batch).await.unwrap()[0].0.clone();
    db.audio_queue().add_to_audio_queue(&ep103_id, AudioQueuePlacement::End, None).await.unwrap();

    // 2. Also delete a feed whose URL appears in the backup (Feed 2) so dry-run exercises
    //    tombstone deletion inside the rolled-back write transaction.
    let f2_url = Url::parse("https://pod.example.com/muted.xml").unwrap();
    let f2 = db.feeds().create(FeedType::Podcast, &f2_url, Some("Old Muted"), None).await.unwrap();
    assert!(db.feeds().delete(&f2.id).await.unwrap());

    let tracked = [f1.id.as_str(), ep103_id.as_str()];
    let before = snapshot_server_db_state(&db, &tracked).await;
    assert_eq!(before.fts_matches, 0);
    assert_eq!(before.queue_ids, vec![ep103_id.clone()]);
    assert!(before.sync_clock.0 > 0, "pre-seeded writes should have initialized sync_seq");
    assert!(!before.sync_clock.2.is_empty(), "pre-seeded writes should have initialized last_hlc");

    // 3. Dry-run executes the full write SQL path and rolls back cleanly.
    let dry1 = import_antennapod_db(&db, fixture.path(), true).await.unwrap();
    assert!(dry1.dry_run);
    assert_eq!(dry1.feeds_created, 3);
    assert_eq!(dry1.feeds_matched, 1);
    assert_eq!(dry1.feeds_updated, 1);
    assert_eq!(dry1.episodes_created, 5);
    assert_eq!(dry1.episodes_updated, 1);
    assert_eq!(dry1.finished_logged, 2);
    assert_eq!(dry1.favorites_added, 2);
    assert_eq!(dry1.queue_items_restored, 2);

    let after_dry1 = snapshot_server_db_state(&db, &tracked).await;
    assert_eq!(
        after_dry1, before,
        "dry-run must leave every table, sync_clock (sync_seq + last_hlc), FTS index, and queue 100% unchanged"
    );

    // 4. A second dry-run returns the exact same report and still mutates nothing.
    let dry2 = import_antennapod_db(&db, fixture.path(), true).await.unwrap();
    assert_eq!(dry2, dry1);
    assert_eq!(snapshot_server_db_state(&db, &tracked).await, before);

    // 5. Subsequent commit matches the dry-run report field-for-field and advances sync_clock.
    let commit = import_antennapod_db(&db, fixture.path(), false).await.unwrap();
    assert_eq!(commit, AntennaPodImportReport { dry_run: false, ..dry1 });

    let after_commit = snapshot_server_db_state(&db, &tracked).await;
    assert!(after_commit.sync_clock.0 > before.sync_clock.0, "commit must advance sync_seq");
    assert!(after_commit.sync_clock.2 > before.sync_clock.2, "commit must advance last_hlc");
    assert!(after_commit.fts_matches > 0, "commit must populate entries_fts");
    assert!(
        !after_commit.queue_ids.contains(&ep103_id),
        "commit must prune newly-finished episode from Up Next"
    );
}

#[tokio::test]
async fn test_antennapod_rejects_views_virtual_tables_generated_cols_and_enforces_budgets() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Recursive-CTE VIEW disguised as `Feeds` must be rejected before evaluation
    let view_feeds = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(view_feeds.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE VIEW Feeds AS \
             WITH RECURSIVE bomb(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM bomb) \
             SELECT n AS id, 'Evil' AS title, 'https://evil.example/rss.xml' AS download_url \
             FROM bomb WHERE n = -1",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, view_feeds.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");

    // 2. Optional target (`Queue`) disguised as a VIEW must also be rejected
    let view_queue = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(view_queue.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE VIEW Queue AS SELECT 1 AS id, 1 AS feeditem, 1 AS feed")
            .execute(&pool)
            .await
            .unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, view_queue.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");

    // 3. VIRTUAL TABLE (both as target table and unrelated schema table) must be rejected
    let vtab_db = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(vtab_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE VIRTUAL TABLE Feeds USING fts5(title, download_url)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, vtab_db.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");

    let extra_vtab_db = NamedTempFile::new().unwrap();
    {
        let opts =
            SqliteConnectOptions::new().filename(extra_vtab_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE VIRTUAL TABLE ExtraFts USING fts5(body)").execute(&pool).await.unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, extra_vtab_db.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");

    // 4. Generated columns on target tables with live rows must be rejected BEFORE quick_check
    //    (so the overflowing virtual column expression is never evaluated)
    let gen_col_db = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(gen_col_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO Feeds (id, title, download_url) \
             VALUES (1, 'Safe Pod', 'https://safe.example.com/rss.xml')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedItems (id, title, link, feed) \
             VALUES (1, 'Ep 1', 'https://safe.example.com/ep1', 1)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("PRAGMA writable_schema = ON").execute(&pool).await.unwrap();
        sqlx::query(
            "UPDATE sqlite_master SET sql = \
             'CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER, \
              boom INTEGER GENERATED ALWAYS AS (abs(-9223372036854775808)) VIRTUAL)' \
             WHERE name = 'FeedItems'",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("PRAGMA writable_schema = RESET").execute(&pool).await.unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, gen_col_db.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");
    assert!(
        err.to_string().contains("generated or hidden columns"),
        "expected table_xinfo rejection before quick_check, got: {err}"
    );

    // 5. `sqlite_`-prefixed virtual tables must NOT bypass schema validation
    let sqlite_vtab_db = NamedTempFile::new().unwrap();
    {
        let opts =
            SqliteConnectOptions::new().filename(sqlite_vtab_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("PRAGMA writable_schema = ON").execute(&pool).await.unwrap();
        sqlx::query(
            "INSERT INTO sqlite_master (type, name, tbl_name, rootpage, sql) \
             VALUES ('table', 'sqlite_fts', 'sqlite_fts', 0, \
                     'CREATE VIRTUAL TABLE sqlite_fts USING fts5(x)')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("PRAGMA writable_schema = RESET").execute(&pool).await.unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, sqlite_vtab_db.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");
    assert!(err.to_string().contains("unsupported virtual table"), "got: {err}");

    // 6. Oversized sqlite_master.sql DDL (> 65,536 chars) must be rejected before loading into RAM
    let huge_ddl_db = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(huge_ddl_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        let huge_comment = "A".repeat(roche_core::feeds::MAX_ANTENNAPOD_SCHEMA_SQL_CHARS + 64);
        let ddl = format!(
            "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT /* {huge_comment} */)"
        );
        sqlx::query(sqlx::AssertSqlSafe(ddl)).execute(&pool).await.unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
    }
    let err = import_antennapod_db(&db, huge_ddl_db.path(), true).await.unwrap_err();
    assert!(matches!(err, ImportAntennaPodError::InvalidBackup(_)), "got: {err}");
    assert!(err.to_string().contains("schema DDL exceeds maximum allowed length"), "got: {err}");

    // 7. BLOB payloads, genuinely violated CHECK constraints, legitimate sqlite_sequence /
    //    sqlite_stat1 internal tables, and unrelated tables with overflowing virtual generated
    //    columns must all be handled safely without triggering evaluation or failure
    let blob_and_budget_db = NamedTempFile::new().unwrap();
    {
        let opts =
            SqliteConnectOptions::new().filename(blob_and_budget_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("PRAGMA ignore_check_constraints = ON").execute(&pool).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (\
                id INTEGER PRIMARY KEY AUTOINCREMENT, \
                title TEXT CHECK(length(title) > 0), \
                download_url TEXT\
             )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (\
                id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, \
                link TEXT, description TEXT, feed INTEGER\
             )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE EvilUnrelated (id INTEGER PRIMARY KEY)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("INSERT INTO EvilUnrelated (id) VALUES (1)").execute(&pool).await.unwrap();
        sqlx::query("PRAGMA writable_schema = ON").execute(&pool).await.unwrap();
        sqlx::query(
            "UPDATE sqlite_master SET sql = \
             'CREATE TABLE EvilUnrelated (id INTEGER PRIMARY KEY, \
              boom INTEGER GENERATED ALWAYS AS (abs(-9223372036854775808)) VIRTUAL)' \
             WHERE name = 'EvilUnrelated'",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("PRAGMA writable_schema = RESET").execute(&pool).await.unwrap();
        // Empty title genuinely violates CHECK(length(title) > 0)
        sqlx::query(
            "INSERT INTO Feeds (id, title, download_url) \
             VALUES (1, '', 'https://safe.example.com/rss.xml')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedItems (id, title, pubDate, read, link, description, feed) \
             VALUES (10, 'Blob Test', zeroblob(4096), 0, 'https://safe.example.com/ep10', zeroblob(65536), 1), \
                    (11, 'Budget Test', 1700000000000, 0, 'https://safe.example.com/ep11', ?, 1)",
        )
        .bind("A".repeat(4_000))
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("ANALYZE Feeds").execute(&pool).await.unwrap();
        pool.close().await;
    }
    let report = import_antennapod_db(&db, blob_and_budget_db.path(), true).await.unwrap();
    assert_eq!(report.feeds_created, 1);
    assert_eq!(report.episodes_created, 2);

    let budget_err = super::reader::read_antennapod_backup_with_limits(
        blob_and_budget_db.path(),
        1_700_000_000_000,
        1_024,
        std::time::Duration::from_secs(10),
    )
    .await
    .unwrap_err();
    assert!(matches!(budget_err, ImportAntennaPodError::InvalidBackup(_)), "got: {budget_err}");

    // 8. Corrupt page geometry (forged huge page_count in header) is rejected cleanly
    let mut forged_bytes = std::fs::read(blob_and_budget_db.path()).unwrap();
    // Bytes 28..32 are big-endian SQLite database size in pages (`page_count`).
    forged_bytes[28..32].copy_from_slice(&0x00ff_ffff_u32.to_be_bytes());
    let forged_db = NamedTempFile::new().unwrap();
    std::fs::write(forged_db.path(), &forged_bytes).unwrap();
    let forged_err = import_antennapod_db(&db, forged_db.path(), true).await.unwrap_err();
    assert!(matches!(forged_err, ImportAntennaPodError::InvalidBackup(_)), "got: {forged_err}");
}

#[tokio::test]
async fn test_antennapod_fanout_budget_out_of_order_chapters_and_streaming_plans() {
    // 1. FeedMedia fan-out (1 media row cloned across many items) must count against ReadBudget
    let fanout_db = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(fanout_db.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (\
                id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, link TEXT, media INTEGER\
             )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (\
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, mime_type TEXT\
             )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE SimpleChapters (\
                id INTEGER PRIMARY KEY, feeditem INTEGER, title TEXT, start INTEGER\
             )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE Queue (id INT, feeditem INTEGER, feed INTEGER)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO Feeds (id, title, download_url) \
             VALUES (1, 'Fanout Pod', 'https://fanout.example.com/rss.xml')",
        )
        .execute(&pool)
        .await
        .unwrap();
        let long_media_url = format!("https://cdn.example.com/{}.mp3", "a".repeat(600));
        sqlx::query(
            "INSERT INTO FeedMedia (id, feeditem, download_url, mime_type) \
             VALUES (1, NULL, ?, 'audio/mpeg')",
        )
        .bind(&long_media_url)
        .execute(&pool)
        .await
        .unwrap();
        for i in 1_i64..=20 {
            sqlx::query(
                "INSERT INTO FeedItems (id, feed, title, link, media) VALUES (?, 1, ?, ?, 1)",
            )
            .bind(i)
            .bind(format!("E{i}"))
            .bind(format!("https://f.example/{i}"))
            .execute(&pool)
            .await
            .unwrap();
        }
        // Out-of-order Queue without PRIMARY KEY must still sort by Queue.id in memory
        sqlx::query(
            "INSERT INTO Queue (id, feeditem, feed) VALUES (30, 3, 1), (10, 1, 1), (20, 2, 1)",
        )
        .execute(&pool)
        .await
        .unwrap();
        // Out-of-order SimpleChapters (> MAX_ANTENNAPOD_CHAPTERS_PER_ITEM) must keep earliest 500
        let total_chapters =
            i64::try_from(roche_core::feeds::MAX_ANTENNAPOD_CHAPTERS_PER_ITEM + 12).unwrap();
        for i in 1_i64..=total_chapters {
            let reverse_start = (total_chapters + 1 - i) * 1_000;
            sqlx::query(
                "INSERT INTO SimpleChapters (id, feeditem, title, start) VALUES (?, 1, ?, ?)",
            )
            .bind(i)
            .bind(format!("Ch-{reverse_start}"))
            .bind(reverse_start)
            .execute(&pool)
            .await
            .unwrap();
        }

        // Verify table-qualified ORDER BY on INTEGER PRIMARY KEY avoids TEMP B-TREE
        let plan_rows: Vec<String> = sqlx::query(
            "EXPLAIN QUERY PLAN \
             SELECT CASE WHEN typeof(id) = 'integer' THEN id ELSE 0 END AS id, title \
             FROM Feeds NOT INDEXED ORDER BY Feeds.id ASC LIMIT 5001",
        )
        .fetch_all(&pool)
        .await
        .unwrap()
        .into_iter()
        .map(|row| sqlx::Row::try_get::<String, _>(&row, "detail").unwrap())
        .collect();
        assert_ne!(plan_rows.len(), 0);
        assert!(
            plan_rows.iter().all(|detail| !detail.to_ascii_uppercase().contains("TEMP B-TREE")),
            "unexpected TEMP B-TREE in query plan: {plan_rows:?}"
        );
        pool.close().await;
    }

    // Raw FeedMedia text is ~610 B, but 20 fan-out clones exceed 4,096 B
    let fanout_err = super::reader::read_antennapod_backup_with_limits(
        fanout_db.path(),
        1_700_000_000_000,
        4_096,
        std::time::Duration::from_secs(10),
    )
    .await
    .unwrap_err();
    assert!(matches!(fanout_err, ImportAntennaPodError::InvalidBackup(_)), "got: {fanout_err}");
    assert!(fanout_err.to_string().contains("text payload size"), "got: {fanout_err}");

    // With sufficient budget, out-of-order chapters keep the earliest 500 sorted ascending,
    // and non-PK Queue rows are restored in ascending Queue.id order
    let parsed = super::reader::read_antennapod_backup_with_limits(
        fanout_db.path(),
        1_700_000_000_000,
        1024 * 1024,
        std::time::Duration::from_secs(10),
    )
    .await
    .unwrap();
    assert_eq!(parsed.queue_item_ids, vec![1, 2, 3]);
    let item1 = parsed.items.iter().find(|it| it.id == 1).unwrap();
    assert_eq!(item1.raw.chapters.len(), roche_core::feeds::MAX_ANTENNAPOD_CHAPTERS_PER_ITEM);
    assert_eq!(item1.raw.chapters[0].start_ms, 1_000);
    assert_eq!(item1.raw.chapters[0].title, "Ch-1000");
    assert_eq!(
        item1.raw.chapters.last().unwrap().start_ms,
        i64::try_from(roche_core::feeds::MAX_ANTENNAPOD_CHAPTERS_PER_ITEM).unwrap() * 1_000
    );
}

#[tokio::test]
async fn test_antennapod_import_promotes_existing_rss_feed_and_reclassifies_episodes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://rss-turned-pod.example.com/feed.xml").unwrap();

    // Seed an existing RSS-typed feed with `fetch_full_content = true`
    let existing_feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                title: Some("Show Originally RSS"),
                poll_interval: 30,
                fetch_full_content: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(existing_feed.feed_type, FeedType::Rss);
    assert!(existing_feed.fetch_full_content);

    // Seed three existing RSS articles in that feed:
    // - ep1: already has audio enclosure in entry_media (not in AP backup) -> reclassified via
    //   `reclassify_feed_items_for_type_change_in_tx`!
    // - ep2: article with no entry_media yet, matched by URL in AP backup WITH audio media ->
    //   promoted to `podcast_episode` + `audio`!
    // - ep3: media-less RSS article matched in AP backup WITHOUT media -> MUST stay `Article`!
    let ep1_url = Url::parse("https://rss-turned-pod.example.com/ep1").unwrap();
    let ep2_url = Url::parse("https://rss-turned-pod.example.com/ep2").unwrap();
    let ep3_url = Url::parse("https://rss-turned-pod.example.com/text-only-post").unwrap();
    let seeded = db
        .feeds()
        .record_poll_batch(
            &existing_feed.id,
            &crate::db::PollBatch {
                title: Some("Show Originally RSS".to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![
                    crate::db::PollItemCandidate {
                        title: "Existing Enclosure Article".to_owned(),
                        url: ep1_url.clone(),
                        guid: Some("ep-1-guid".to_owned()),
                        creators: vec![],
                        published_at: None,
                        summary: "Ep 1".to_owned(),
                        content_html: Some("<p>Ep 1</p>".to_owned()),
                        thumbnail_url: None,
                        audio_url: Some("https://cdn.example.com/ep1.mp3".to_owned()),
                        video_url: None,
                        duration: Some(900),
                        podcast_meta: None,
                        content_type: crate::domain::ContentType::Article,
                        has_shared_url: false,
                    },
                    crate::db::PollItemCandidate {
                        title: "Matched Article Without Media".to_owned(),
                        url: ep2_url.clone(),
                        guid: Some("ep-2-guid".to_owned()),
                        creators: vec![],
                        published_at: None,
                        summary: "Ep 2".to_owned(),
                        content_html: Some("<p>Ep 2</p>".to_owned()),
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: crate::domain::ContentType::Article,
                        has_shared_url: false,
                    },
                    crate::db::PollItemCandidate {
                        title: "Media-less Announcement".to_owned(),
                        url: ep3_url.clone(),
                        guid: Some("ep-3-guid".to_owned()),
                        creators: vec![],
                        published_at: None,
                        summary: "Text only".to_owned(),
                        content_html: Some("<p>Text only</p>".to_owned()),
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: crate::domain::ContentType::Article,
                        has_shared_url: false,
                    },
                ],
            },
        )
        .await
        .unwrap();
    let ep1_id = seeded[0].0.clone();
    let ep2_id = seeded[1].0.clone();
    let ep3_id = seeded[2].0.clone();
    assert_eq!(
        db.catalog().get_entry(&ep1_id).await.unwrap().unwrap().kind,
        crate::domain::EntryKind::Article
    );
    assert_eq!(
        db.catalog().get_entry(&ep2_id).await.unwrap().unwrap().kind,
        crate::domain::EntryKind::Article
    );

    // Build an AntennaPod backup matching that feed URL + ep2 (with audio media)
    let tmp = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT,
                keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (
                id INTEGER PRIMARY KEY, title TEXT, link TEXT, item_identifier TEXT,
                feed INTEGER, read INTEGER, pubDate INTEGER
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT,
                duration INTEGER, filesize INTEGER, mime_type TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO Feeds (id, title, download_url, link, keep_updated, state)
             VALUES (1, 'Show Originally RSS', ?, 'https://rss-turned-pod.example.com/', 1, 0)",
        )
        .bind(feed_url.as_str())
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedItems (id, title, link, item_identifier, feed, read, pubDate)
             VALUES (10, 'Matched Article Without Media', ?, 'ep-2-guid', 1, 0, 1700000000000)",
        )
        .bind(ep2_url.as_str())
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedItems (id, title, link, item_identifier, feed, read, pubDate)
             VALUES (11, 'Media-less Announcement', ?, 'ep-3-guid', 1, 0, 1700000001000)",
        )
        .bind(ep3_url.as_str())
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia (id, feeditem, download_url, duration, filesize, mime_type)
             VALUES (100, 10, 'https://cdn.example.com/ep2.mp3', 1200000, 12000000, 'audio/mpeg')",
        )
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
    }

    let report = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(report.feeds_matched, 1);
    assert_eq!(report.feeds_updated, 1);

    let promoted_feed = db.feeds().get(&existing_feed.id).await.unwrap().unwrap();
    assert_eq!(promoted_feed.feed_type, FeedType::Podcast);
    assert!(!promoted_feed.fetch_full_content);
    let feed_entry_kind: crate::domain::EntryKind =
        sqlx::query_scalar("SELECT kind FROM entries WHERE id = ?")
            .bind(&existing_feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(feed_entry_kind, crate::domain::EntryKind::Podcast);

    let after_ep1 = db.items().get(&ep1_id).await.unwrap().unwrap();
    assert_eq!(after_ep1.entry_kind, crate::domain::EntryKind::PodcastEpisode);
    assert_eq!(after_ep1.content_type, crate::domain::ContentType::Audio);

    let after_ep2 = db.items().get(&ep2_id).await.unwrap().unwrap();
    assert_eq!(after_ep2.entry_kind, crate::domain::EntryKind::PodcastEpisode);
    assert_eq!(after_ep2.content_type, crate::domain::ContentType::Audio);
    assert_eq!(after_ep2.audio_url.as_deref(), Some("https://cdn.example.com/ep2.mp3"));

    // Media-less matched RSS article MUST stay Article (not falsely converted to PodcastEpisode)
    let after_ep3 = db.items().get(&ep3_id).await.unwrap().unwrap();
    assert_eq!(after_ep3.entry_kind, crate::domain::EntryKind::Article);
    assert_eq!(after_ep3.content_type, crate::domain::ContentType::Article);

    // Second import of the same backup is 100% idempotent with zero sync_clock churn!
    let seq_after_first: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let second = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(second.feeds_updated, 0);
    assert_eq!(second.episodes_updated, 0);
    let seq_after_second: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(
        seq_after_second, seq_after_first,
        "re-importing the same AntennaPod backup must leave sync_clock unchanged"
    );
}

#[tokio::test]
async fn test_antennapod_reimport_preserves_all_roche_settings_and_activity_changes_while_importing_new_activity()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let build_backup = |include_v2_activity: bool, now_ms: i64| async move {
        let tmp = NamedTempFile::new().unwrap();
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, custom_title TEXT, download_url TEXT,
                link TEXT, description TEXT, language TEXT, author TEXT, image_url TEXT,
                auto_download INTEGER DEFAULT 0, include_filter TEXT, exclude_filter TEXT,
                minimal_duration_filter INTEGER DEFAULT -1, keep_updated INTEGER DEFAULT 1,
                feed_playback_speed REAL DEFAULT -1.0, feed_volume_adaption INTEGER DEFAULT 0,
                feed_skip_intro INTEGER DEFAULT 0, feed_skip_ending INTEGER DEFAULT 0,
                new_episodes_action INTEGER DEFAULT 0, feed_skip_silence INTEGER,
                state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (
                id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER,
                link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER,
                position INTEGER, filesize INTEGER, mime_type TEXT,
                playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
            .execute(&pool)
            .await
            .unwrap();

        // Feed 1: rich non-default podcast settings
        sqlx::query(
            "INSERT INTO Feeds VALUES (
                1, 'Pod One Raw', 'Pod One Custom', 'https://pod1.example.com/rss.xml',
                'https://pod1.example.com', 'Show 1', 'en', 'Host 1', NULL,
                1, 'deep', 'trailer', 600, 1, 1.35, 3, 30, 45, 3, 2, 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        // Feed 2: podcast we will switch to RSS inside Roche
        sqlx::query(
            "INSERT INTO Feeds VALUES (
                2, 'Pod Two', NULL, 'https://pod2.example.com/rss.xml',
                'https://pod2.example.com', 'Show 2', 'en', 'Host 2', NULL,
                0, '', '', -1, 1, -1.0, 0, 0, 0, 0, NULL, 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        // Feed 3: paused inside Roche later, backup has auto_download=1
        sqlx::query(
            "INSERT INTO Feeds VALUES (
                3, 'Pod Three', NULL, 'https://pod3.example.com/rss.xml',
                'https://pod3.example.com', 'Show 3', 'en', 'Host 3', NULL,
                1, '', '', -1, 1, -1.0, 0, 0, 0, 0, NULL, 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Ep 101: finished in backup #1 (old completion time); will be unfinished in Roche
        let old_fin_ms = 1_700_000_100_000_i64;
        sqlx::query(
            "INSERT INTO FeedItems VALUES (101, 'Ep 101 Auto Fin', 1700000000000, 1, 'https://pod1.example.com/ep101', '<p>101</p>', 1001, 1, 'g-101')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1001, 101, 'https://cdn.pod1.example.com/ep101.mp3', 600000, 600000, 5000000, 'audio/mpeg', ?, ?, 590000)",
        )
        .bind(old_fin_ms)
        .bind(old_fin_ms)
        .execute(&pool)
        .await
        .unwrap();

        // Ep 101b: finished in backup #1, unfinished in Roche, then RE-FINISHED in backup #2 with newer ts!
        let ep101b_fin_ms = if include_v2_activity { now_ms + 3_600_000 } else { old_fin_ms };
        sqlx::query(
            "INSERT INTO FeedItems VALUES (111, 'Ep 101b ReFin', 1700000005000, 1, 'https://pod1.example.com/ep101b', '<p>101b</p>', 1011, 1, 'g-101b')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1011, 111, 'https://cdn.pod1.example.com/ep101b.mp3', 600000, 600000, 5000000, 'audio/mpeg', ?, ?, 600000)",
        )
        .bind(ep101b_fin_ms)
        .bind(ep101b_fin_ms)
        .execute(&pool)
        .await
        .unwrap();

        // Ep 102: unplayed in backup #1 (will be manually finished via finish_reader_item then unfinished in Roche);
        // in backup #2 has an OLD finish timestamp before Roche's unfinish -> must stay unfinished!
        let ep102_read = if include_v2_activity { 1 } else { -1 };
        let ep102_fin = if include_v2_activity { old_fin_ms } else { 0 };
        sqlx::query(
            "INSERT INTO FeedItems VALUES (102, 'Ep 102 Manual Fin', 1700000010000, ?, 'https://pod1.example.com/ep102', '<p>102</p>', 1002, 1, 'g-102')",
        )
        .bind(ep102_read)
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1002, 102, 'https://cdn.pod1.example.com/ep102.mp3', 600000, ?, 5000000, 'audio/mpeg', ?, ?, ?)",
        )
        .bind(if include_v2_activity { 600_000 } else { 0 })
        .bind(ep102_fin)
        .bind(ep102_fin)
        .bind(if include_v2_activity { 580_000 } else { 0 })
        .execute(&pool)
        .await
        .unwrap();

        // Ep 103: starred + queued #1 in both backups; user un-stars & removes from Up Next in Roche
        sqlx::query(
            "INSERT INTO FeedItems VALUES (103, 'Ep 103 Star Queue', 1700000020000, -1, 'https://pod1.example.com/ep103', '<p>103</p>', 1003, 1, 'g-103')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1003, 103, 'https://cdn.pod1.example.com/ep103.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Ep 104: queued #2 in both backups
        sqlx::query(
            "INSERT INTO FeedItems VALUES (104, 'Ep 104 Queued', 1700000030000, -1, 'https://pod1.example.com/ep104', '<p>104</p>', 1004, 1, 'g-104')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1004, 104, 'https://cdn.pod1.example.com/ep104.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Ep 105: unplayed in backup #1, forward progress 50% in backup #2
        sqlx::query(
            "INSERT INTO FeedItems VALUES (105, 'Ep 105 Forward', 1700000040000, -1, 'https://pod1.example.com/ep105', '<p>105</p>', 1005, 1, 'g-105')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (1005, 105, 'https://cdn.pod1.example.com/ep105.mp3', 600000, ?, 5000000, 'audio/mpeg', 0, ?, ?)",
        )
        .bind(if include_v2_activity { 300_000 } else { 0 })
        .bind(if include_v2_activity { now_ms + 1_000_000 } else { 0 })
        .bind(if include_v2_activity { 300_000 } else { 0 })
        .execute(&pool)
        .await
        .unwrap();

        // Feed 2 item
        sqlx::query(
            "INSERT INTO FeedItems VALUES (201, 'Pod2 Ep1', 1700000050000, -1, 'https://pod2.example.com/ep1', '<p>p2</p>', 2001, 2, 'g-201')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (2001, 201, 'https://cdn.pod2.example.com/ep1.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        sqlx::query("INSERT INTO Favorites VALUES (1, 103, 1)").execute(&pool).await.unwrap();
        sqlx::query("INSERT INTO Queue VALUES (1, 103, 1), (2, 104, 1)")
            .execute(&pool)
            .await
            .unwrap();

        if include_v2_activity {
            // NEW Ep 106 (starred + queued), NEW Ep 107 (finished), NEW Ep 202 (on RSS-switched Feed 2), NEW Feed 4 + Ep 401
            sqlx::query(
                "INSERT INTO FeedItems VALUES (106, 'Ep 106 New Star Queue', 1700000060000, -1, 'https://pod1.example.com/ep106', '<p>106</p>', 1006, 1, 'g-106')",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedMedia VALUES (1006, 106, 'https://cdn.pod1.example.com/ep106.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
            )
            .execute(&pool)
            .await
            .unwrap();

            sqlx::query(
                "INSERT INTO FeedItems VALUES (107, 'Ep 107 New Fin', 1700000070000, 1, 'https://pod1.example.com/ep107', '<p>107</p>', 1007, 1, 'g-107')",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedMedia VALUES (1007, 107, 'https://cdn.pod1.example.com/ep107.mp3', 600000, 600000, 5000000, 'audio/mpeg', ?, ?, 600000)",
            )
            .bind(now_ms + 2_000_000)
            .bind(now_ms + 2_000_000)
            .execute(&pool)
            .await
            .unwrap();

            sqlx::query(
                "INSERT INTO FeedItems VALUES (202, 'Pod2 Ep2 After Rss', 1700000080000, -1, 'https://pod2.example.com/ep2', '<p>p2-2</p>', 2002, 2, 'g-202')",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedMedia VALUES (2002, 202, 'https://cdn.pod2.example.com/ep2.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
            )
            .execute(&pool)
            .await
            .unwrap();

            sqlx::query(
                "INSERT INTO Feeds VALUES (
                    4, 'Brand New Show', NULL, 'https://pod4.example.com/rss.xml',
                    'https://pod4.example.com', 'Show 4', 'en', 'Host 4', NULL,
                    0, '', '', -1, 1, 1.25, 0, 15, 0, 0, NULL, 0
                )",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedItems VALUES (401, 'New Show Ep1', 1700000090000, -1, 'https://pod4.example.com/ep1', '<p>401</p>', 4001, 4, 'g-401')",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedMedia VALUES (4001, 401, 'https://cdn.pod4.example.com/ep1.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)",
            )
            .execute(&pool)
            .await
            .unwrap();

            sqlx::query("INSERT INTO Favorites VALUES (2, 106, 1)").execute(&pool).await.unwrap();
            sqlx::query("INSERT INTO Queue VALUES (3, 106, 1)").execute(&pool).await.unwrap();
        }

        pool.close().await;
        tmp
    };

    let base_now_ms = crate::util::clock::now_utc().timestamp_millis();
    let backup1 = build_backup(false, base_now_ms).await;
    let first = import_antennapod_db(&db, backup1.path(), false).await.unwrap();
    assert_eq!(first.feeds_created, 3);
    assert_eq!(first.episodes_created, 7);

    let feeds = db.feeds().list().await.unwrap();
    let f1 = feeds.iter().find(|f| f.url.as_str() == "https://pod1.example.com/rss.xml").unwrap();
    let f2 = feeds.iter().find(|f| f.url.as_str() == "https://pod2.example.com/rss.xml").unwrap();
    let f3 = feeds.iter().find(|f| f.url.as_str() == "https://pod3.example.com/rss.xml").unwrap();

    let f1_items = db.items().list(None, Some(&f1.id), None).await.unwrap();
    let ep101 = f1_items.iter().find(|i| i.title == "Ep 101 Auto Fin").unwrap();
    let ep101b = f1_items.iter().find(|i| i.title == "Ep 101b ReFin").unwrap();
    let ep102 = f1_items.iter().find(|i| i.title == "Ep 102 Manual Fin").unwrap();
    let ep103 = f1_items.iter().find(|i| i.title == "Ep 103 Star Queue").unwrap();
    let ep104 = f1_items.iter().find(|i| i.title == "Ep 104 Queued").unwrap();
    let ep105 = f1_items.iter().find(|i| i.title == "Ep 105 Forward").unwrap();

    // User edits ALL 10 podcast settings on Feed 1 back to defaults + renames title
    let reset_all_patch = PodcastFeedSettingsPatch {
        auto_download_episodes: Some(false),
        custom_playback_speed: Some(None),
        skip_intro_secs: Some(0),
        skip_ending_secs: Some(0),
        skip_silence: Some(None),
        volume_boost: Some(None),
        new_episodes_action: Some(NewEpisodesAction::Inbox),
        include_filter: Some(String::new()),
        exclude_filter: Some(String::new()),
        min_duration_secs: Some(None),
    };
    db.feeds()
        .update_with_options(
            &f1.id,
            crate::db::UpdateFeedParams {
                title: Some("pod1.example.com"),
                podcast_settings: Some(&reset_all_patch),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // User switches Feed 2 from Podcast -> RSS
    db.feeds()
        .update_with_options(
            &f2.id,
            crate::db::UpdateFeedParams { feed_type: Some(FeedType::Rss), ..Default::default() },
        )
        .await
        .unwrap();

    // User pauses Feed 3 and turns off auto_download on Feed 3 by archiving without editing podcast_settings
    // (First reset auto_download=false via raw SQL to simulate a paused feed that never enabled auto_download)
    db.feeds().archive(&f3.id).await.unwrap();
    sqlx::query("UPDATE feed_sources SET auto_download_episodes = 0 WHERE collection_id = ?")
        .bind(&f3.id)
        .execute(db.pool())
        .await
        .unwrap();

    // User un-stars Ep 103, removes Ep 103 from Up Next, and reorders Up Next to [Ep 105, Ep 104]
    assert_eq!(db.items().toggle_star(&ep103.id).await.unwrap(), Some(false));
    db.audio_queue().remove_from_audio_queue(&ep103.id).await.unwrap();
    db.audio_queue().add_to_audio_queue(&ep105.id, AudioQueuePlacement::Next, None).await.unwrap();
    let roche_queue: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(roche_queue, vec![ep105.id.clone(), ep104.id.clone()]);

    // User unfinishes auto-logged Ep 101 & Ep 101b
    assert!(db.items().unfinish_reader_item(&ep101.id).await.unwrap());
    assert!(db.items().unfinish_reader_item(&ep101b.id).await.unwrap());

    // User manually finishes Ep 102 (timestamp-based log ID), then unfinishes Ep 102
    assert!(db.items().finish_reader_item(&ep102.id, None).await.unwrap().is_some());
    assert!(db.items().unfinish_reader_item(&ep102.id).await.unwrap());

    // Build Backup #2 with all old state PLUS new activity
    let after_roche_edits_ms = crate::util::clock::now_utc().timestamp_millis();
    let backup2 = build_backup(true, after_roche_edits_ms).await;

    let preview2 = import_antennapod_db(&db, backup2.path(), true).await.unwrap();
    let commit2 = import_antennapod_db(&db, backup2.path(), false).await.unwrap();
    assert_eq!(preview2.feeds_created, commit2.feeds_created);
    assert_eq!(preview2.feeds_updated, commit2.feeds_updated);
    assert_eq!(preview2.episodes_created, commit2.episodes_created);
    assert_eq!(preview2.episodes_updated, commit2.episodes_updated);
    assert_eq!(preview2.finished_logged, commit2.finished_logged);
    assert_eq!(preview2.favorites_added, commit2.favorites_added);
    assert_eq!(preview2.queue_items_restored, commit2.queue_items_restored);

    // 1. ALL Roche feed setting changes preserved (0 existing feeds updated!)
    assert_eq!(commit2.feeds_created, 1);
    assert_eq!(commit2.feeds_matched, 3);
    assert_eq!(commit2.feeds_updated, 0);

    let f1_after = db.feeds().get(&f1.id).await.unwrap().unwrap();
    assert_eq!(f1_after.title.as_deref(), Some("pod1.example.com"));
    assert!(!f1_after.podcast_settings.auto_download_episodes);
    assert_eq!(f1_after.podcast_settings.custom_playback_speed, None);
    assert_eq!(f1_after.podcast_settings.skip_intro_secs, 0);
    assert_eq!(f1_after.podcast_settings.skip_ending_secs, 0);
    assert_eq!(f1_after.podcast_settings.skip_silence, None);
    assert_eq!(f1_after.podcast_settings.volume_boost, None);
    assert_eq!(f1_after.podcast_settings.new_episodes_action, NewEpisodesAction::Inbox);
    assert_eq!(f1_after.podcast_settings.include_filter, "");
    assert_eq!(f1_after.podcast_settings.exclude_filter, "");
    assert_eq!(f1_after.podcast_settings.min_duration_secs, None);

    // 2. Feed 2 stayed RSS and its new item imported as Article, NOT PodcastEpisode
    let f2_after = db.feeds().get(&f2.id).await.unwrap().unwrap();
    assert_eq!(f2_after.feed_type, FeedType::Rss);
    let f2_items_after = db.items().list(None, Some(&f2.id), None).await.unwrap();
    let ep202 = f2_items_after.iter().find(|i| i.title == "Pod2 Ep2 After Rss").unwrap();
    assert_eq!(ep202.entry_kind, EntryKind::Article);
    assert_eq!(ep202.content_type, ContentType::Article);

    // 3. Paused Feed 3 kept auto_download_episodes = false
    let f3_after = db.feeds().get(&f3.id).await.unwrap().unwrap();
    assert!(!f3_after.is_active);
    assert!(!f3_after.podcast_settings.auto_download_episodes);

    // 4. Unfinished Ep 101 and Ep 102 stayed unfinished, while newer re-finish Ep 101b IS finished
    let ep101_after = db.items().get(&ep101.id).await.unwrap().unwrap();
    assert!(!ep101_after.is_finished);
    assert_eq!(ep101_after.inbox_state, InboxState::Unread);
    assert!((ep101_after.read_progress - 0.0).abs() < 1e-6);

    let ep102_after = db.items().get(&ep102.id).await.unwrap().unwrap();
    assert!(!ep102_after.is_finished);
    assert_eq!(ep102_after.inbox_state, InboxState::Unread);
    assert!((ep102_after.read_progress - 0.0).abs() < 1e-6);

    let refinished_after = db.items().get(&ep101b.id).await.unwrap().unwrap();
    assert!(refinished_after.is_finished);
    assert_eq!(refinished_after.inbox_state, InboxState::Dismissed);

    // 5. Ep 103 stayed un-starred and out of Up Next; Ep 105 got forward progress; Ep 106/107 + Feed 4 imported
    let ep103_after = db.items().get(&ep103.id).await.unwrap().unwrap();
    assert!(!ep103_after.is_favorite);
    let ep105_after = db.items().get(&ep105.id).await.unwrap().unwrap();
    assert!((ep105_after.read_progress - 0.5).abs() < 1e-6);

    let f1_items_after = db.items().list(None, Some(&f1.id), None).await.unwrap();
    let ep106 = f1_items_after.iter().find(|i| i.title == "Ep 106 New Star Queue").unwrap();
    let ep107 = f1_items_after.iter().find(|i| i.title == "Ep 107 New Fin").unwrap();
    assert!(ep106.is_favorite);
    assert!(ep107.is_finished);

    // Up Next preserves Roche's [Ep 105, Ep 104] order and appends NEW Ep 106 (excluding tombstoned Ep 103)
    let queue_after: Vec<String> =
        db.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(queue_after, vec![ep105.id.clone(), ep104.id.clone(), ep106.id.clone()]);

    // 6. Re-importing Backup #2 a second time is 100% idempotent with 0 sync_clock advance
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let rerun2 = import_antennapod_db(&db, backup2.path(), false).await.unwrap();
    assert_eq!(rerun2.feeds_created, 0);
    assert_eq!(rerun2.feeds_updated, 0);
    assert_eq!(rerun2.episodes_created, 0);
    assert_eq!(rerun2.episodes_updated, 0);
    assert_eq!(rerun2.finished_logged, 0);
    assert_eq!(rerun2.favorites_added, 0);
    assert_eq!(rerun2.chapters_imported, 0);
    assert_eq!(rerun2.queue_items_restored, 0);
    let seq_after: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(seq_after, seq_before);
}

#[tokio::test]
async fn test_antennapod_shared_url_guidless_duplicate_rows_chapters_and_consumed_parent_idempotency()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Seed Feed A owning a shared cross-feed URL with an explicit feed_guid
    let feed_a_url = Url::parse("https://feeda.example.com/rss.xml").unwrap();
    let feed_a =
        db.feeds().create(FeedType::Podcast, &feed_a_url, Some("Feed A"), None).await.unwrap();
    db.feeds()
        .record_poll_batch(
            &feed_a.id,
            &crate::db::PollBatch {
                title: Some("Feed A".to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![crate::db::PollItemCandidate {
                    title: "Cross-feed Colliding Ep".to_owned(),
                    url: Url::parse("https://shared.example.com/post").unwrap(),
                    guid: Some("feed-a-guid".to_owned()),
                    creators: vec![],
                    published_at: None,
                    summary: "Feed A item".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: ContentType::Article,
                    has_shared_url: false,
                }],
            },
        )
        .await
        .unwrap();

    let tmp = NamedTempFile::new().unwrap();
    {
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT,
                keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (
                id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER,
                link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER,
                position INTEGER, filesize INTEGER, mime_type TEXT,
                playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE SimpleChapters (
                id INTEGER PRIMARY KEY, feeditem INTEGER, title TEXT, start INTEGER,
                link TEXT, image_url TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
            .execute(&pool)
            .await
            .unwrap();

        sqlx::query(
            "INSERT INTO Feeds VALUES (1, 'Edge Pod', 'https://edge.example.com/rss.xml', 'https://edge.example.com/', 1, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // 1. Two GUID-less text-only episodes sharing the feed homepage URL
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (1, 'Text Ep One', 1700000000000, -1, 'https://edge.example.com/', '<p>1</p>', NULL, 1, NULL),
             (2, 'Text Ep Two', 1700000010000, -1, 'https://edge.example.com/', '<p>2</p>', NULL, 1, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // 2. Two GUID-less episodes sharing the same media_url
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (3, 'Shared Media One', 1700000020000, -1, NULL, '<p>m1</p>', 301, 1, NULL),
             (4, 'Shared Media Two', 1700000030000, -1, NULL, '<p>m2</p>', 302, 1, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES
             (301, 3, 'https://cdn.edge.example.com/shared.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0),
             (302, 4, 'https://cdn.edge.example.com/shared.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // 3. Cross-feed URL collision with conflicting feed_guid (GUID-less text-only item)
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (5, 'Cross Feed Guidless', 1700000040000, -1, 'https://shared.example.com/post', '<p>cf</p>', NULL, 1, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // 4. Duplicate backup rows resolving to the SAME Roche entry (same item_identifier):
        // row 6 is unplayed & in Queue, row 7 is finished -> must NOT leave zombie UP_NEXT row!
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (6, 'Dup Ep', 1700000050000, -1, 'https://edge.example.com/dup', '<p>d</p>', 306, 1, 'dup-guid'),
             (7, 'Dup Ep', 1700000050000, 1, 'https://edge.example.com/dup', '<p>d</p>', 307, 1, 'dup-guid')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES
             (306, 6, 'https://cdn.edge.example.com/dup.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0),
             (307, 7, 'https://cdn.edge.example.com/dup.mp3', 600000, 600000, 1000, 'audio/mpeg', 1700000060000, 1700000060000, 600000)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("INSERT INTO Queue VALUES (1, 6, 1)").execute(&pool).await.unwrap();

        // 5. Episode with ONLY malformed/blank/negative chapters -> chapters_imported MUST be 0
        sqlx::query(
            "INSERT INTO FeedItems VALUES
             (8, 'Bad Chapters Ep', 1700000070000, -1, 'https://edge.example.com/ch', '<p>ch</p>', 308, 1, 'ch-guid')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES
             (308, 8, 'https://cdn.edge.example.com/ch.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO SimpleChapters VALUES
             (1, 8, '   ', 1000, NULL, NULL),
             (2, 8, 'Negative Start', -500, NULL, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();

        pool.close().await;
    }

    let preview1 = import_antennapod_db(&db, tmp.path(), true).await.unwrap();
    let run1 = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(preview1.episodes_created, run1.episodes_created);
    assert_eq!(preview1.episodes_updated, run1.episodes_updated);
    assert_eq!(preview1.chapters_imported, run1.chapters_imported);
    assert_eq!(preview1.queue_items_restored, run1.queue_items_restored);

    assert_eq!(run1.episodes_created, 7);
    assert_eq!(run1.chapters_imported, 0, "malformed chapters must not inflate chapters_imported");
    assert_eq!(
        run1.queue_items_restored, 0,
        "duplicate finished row must suppress zombie UP_NEXT row"
    );
    let raw_up_next: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM collection_entries WHERE collection_id = ?")
            .bind(roche_core::identity::UP_NEXT_COLLECTION_ID)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(raw_up_next, 0);

    // Manually delete the parent podcast's auto-consumed log (from Dup Ep finishing)
    let edge_feed = db
        .feeds()
        .list()
        .await
        .unwrap()
        .into_iter()
        .find(|f| f.url.as_str() == "https://edge.example.com/rss.xml")
        .unwrap();
    let parent_logs =
        db.catalog().get_entry_detail(&edge_feed.id).await.unwrap().unwrap().log_history;
    for log in parent_logs {
        assert!(db.catalog().delete_consumption_log(&log.id).await.unwrap());
    }

    // Run 2 must create 0 duplicates, update 0 episodes, NOT re-create deleted parent podcast log,
    // and leave sync_clock completely unchanged!
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let run2 = import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(run2.feeds_created, 0);
    assert_eq!(run2.feeds_updated, 0);
    assert_eq!(run2.episodes_created, 0);
    assert_eq!(run2.episodes_updated, 0);
    assert_eq!(run2.finished_logged, 0);
    assert_eq!(run2.chapters_imported, 0);
    assert_eq!(run2.queue_items_restored, 0);
    let seq_after: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(seq_after, seq_before);
    let parent_logs_after =
        db.catalog().get_entry_detail(&edge_feed.id).await.unwrap().unwrap().log_history;
    assert!(
        parent_logs_after.is_empty(),
        "already-consumed episode re-import must not re-engage deleted parent podcast log"
    );
}

#[tokio::test]
async fn test_antennapod_review_regressions_abandoned_log_rewind_user_edit_reactivate_and_guidless_transition()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let build_v = |v2: bool, now_ms: i64| async move {
        let tmp = NamedTempFile::new().unwrap();
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT,
                feed_skip_intro INTEGER DEFAULT 0, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (
                id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER,
                link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER,
                position INTEGER, filesize INTEGER, mime_type TEXT,
                playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER
            )",
        )
        .execute(&pool)
        .await
        .unwrap();

        sqlx::query(
            "INSERT INTO Feeds VALUES
             (1, 'Rev Pod', 'https://rev.example.com/rss.xml', 'https://rev.example.com/', 25, 1, 0),
             (2, 'Arch Pod', 'https://archrev.example.com/rss.xml', 'https://archrev.example.com/', 40, 1, 2)",
        )
        .execute(&pool)
        .await
        .unwrap();

        let t1 = 1_700_000_100_000_i64;
        // Ep 1: finished in both backups -> user edits auto-consumed log to Abandoned
        sqlx::query(
            "INSERT INTO FeedItems VALUES (1, 'Ep Abandoned Auto', 1700000000000, 1, 'https://rev.example.com/ep1', '<p>1</p>', 101, 1, 'rg-1')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (101, 1, 'https://cdn.rev.example.com/ep1.mp3', 600000, 600000, 1000, 'audio/mpeg', ?, ?, 600000)",
        )
        .bind(t1)
        .bind(t1)
        .execute(&pool)
        .await
        .unwrap();

        // Ep 2: audio episode whose kind/content_type user edits to Video
        sqlx::query(
            "INSERT INTO FeedItems VALUES (2, 'Ep User Edited', 1700000010000, -1, 'https://rev.example.com/ep2', '<p>2</p>', 102, 1, 'rg-2')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (102, 2, 'https://cdn.rev.example.com/ep2.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0)",
        )
        .execute(&pool)
        .await
        .unwrap();

        // Ep 3: in progress (0.5 at t1) -> user rewinds to 0.1 at t2; in v2 advances to 0.7 at t3 > t2
        let (ep3_pos, ep3_last) = if v2 { (420_000, now_ms + 600_000) } else { (300_000, t1) };
        sqlx::query(
            "INSERT INTO FeedItems VALUES (3, 'Ep Rewind', 1700000020000, 0, 'https://rev.example.com/ep3', '<p>3</p>', 103, 1, 'rg-3')",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia VALUES (103, 3, 'https://cdn.rev.example.com/ep3.mp3', 600000, ?, 1000, 'audio/mpeg', 0, ?, ?)",
        )
        .bind(ep3_pos)
        .bind(ep3_last)
        .bind(ep3_pos)
        .execute(&pool)
        .await
        .unwrap();

        // Ep 4 (GUID-less single URL in v1, becomes shared URL in v2 when Ep 5 arrives with same link!)
        sqlx::query(
            "INSERT INTO FeedItems VALUES (4, 'Guidless Single', 1700000030000, -1, 'https://rev.example.com/episodes', '<p>4</p>', NULL, 1, NULL)",
        )
        .execute(&pool)
        .await
        .unwrap();
        if v2 {
            sqlx::query(
                "INSERT INTO FeedItems VALUES (5, 'Guidless Second', 1700000040000, -1, 'https://rev.example.com/episodes', '<p>5</p>', NULL, 1, NULL)",
            )
            .execute(&pool)
            .await
            .unwrap();
        }

        pool.close().await;
        tmp
    };

    let now_ms = crate::util::clock::now_utc().timestamp_millis();
    let v1 = build_v(false, now_ms).await;
    let r1 = import_antennapod_db(&db, v1.path(), false).await.unwrap();
    assert_eq!(r1.feeds_created, 2);
    assert_eq!(r1.episodes_created, 4);

    let feeds = db.feeds().list().await.unwrap();
    let f1 = feeds.iter().find(|f| f.url.as_str() == "https://rev.example.com/rss.xml").unwrap();
    let f2 =
        feeds.iter().find(|f| f.url.as_str() == "https://archrev.example.com/rss.xml").unwrap();
    let items = db.items().list(None, Some(&f1.id), None).await.unwrap();
    let ep1 = items.iter().find(|i| i.title == "Ep Abandoned Auto").unwrap();
    let ep2 = items.iter().find(|i| i.title == "Ep User Edited").unwrap();
    let ep3 = items.iter().find(|i| i.title == "Ep Rewind").unwrap();

    // 1. Edit Ep 1's auto-consumed log from Consumed -> Abandoned
    let auto_id = roche_core::identity::deterministic_auto_consumption_log_id(&ep1.id);
    db.catalog()
        .update_consumption_log(
            &auto_id,
            Some(ConsumptionStatus::Abandoned),
            crate::util::Patch::Unchanged,
            None,
        )
        .await
        .unwrap();
    let auto_tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'consumption_log' AND natural_key = ?",
    )
    .bind(&auto_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(auto_tomb.is_none(), "live abandoned auto-consumed row must NEVER be tombstoned");

    // 2. User-edit Ep 2 kind -> Video (stamps edited_hlc & content_type = video)
    db.catalog()
        .update_entry(
            &ep2.id,
            &crate::db::UpdateEntryInput { kind: Some(EntryKind::Video), ..Default::default() },
        )
        .await
        .unwrap();

    // 3. Rewind Ep 3 from 0.5 -> 0.1 inside Roche
    assert!(
        db.items()
            .update_with_source(
                &ep3.id,
                None,
                None,
                Some(0.1),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap()
    );

    // 4. Reactivate archived Feed 2 as RSS via create_with_params (must stamp feed_type!)
    let arch_url = Url::parse("https://archrev.example.com/rss.xml").unwrap();
    let _ = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &arch_url,
            crate::db::CreateFeedParams {
                explicit_feed_type: Some(FeedType::Rss),
                fetch_full_content: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // Re-import V1 -> MUST be 0 mutations and 0 sync_clock advance!
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let r1_again = import_antennapod_db(&db, v1.path(), false).await.unwrap();
    assert_eq!(r1_again.feeds_updated, 0);
    assert_eq!(r1_again.episodes_created, 0);
    assert_eq!(r1_again.episodes_updated, 0);
    assert_eq!(r1_again.finished_logged, 0);
    let seq_after: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(seq_after, seq_before, "re-import after edits must not advance sync_clock");

    assert!(!db.items().get(&ep1.id).await.unwrap().unwrap().is_finished);
    let ep2_after = db.items().get(&ep2.id).await.unwrap().unwrap();
    assert_eq!(ep2_after.entry_kind, EntryKind::Video);
    assert_eq!(ep2_after.content_type, ContentType::Video);
    assert!((db.items().get(&ep3.id).await.unwrap().unwrap().read_progress - 0.1).abs() < 1e-6);
    assert_eq!(db.feeds().get(&f2.id).await.unwrap().unwrap().feed_type, FeedType::Rss);

    // Import V2 -> Ep 3 advances to 0.7 (newer ts), Ep 5 is created WITHOUT duplicating Ep 4!
    let v2_now_ms = crate::util::clock::now_utc().timestamp_millis();
    let v2 = build_v(true, v2_now_ms).await;
    let r2 = import_antennapod_db(&db, v2.path(), false).await.unwrap();
    assert_eq!(r2.feeds_updated, 0);
    assert_eq!(r2.episodes_created, 1, "single-to-shared GUID-less Ep 4 must not duplicate");
    assert_eq!(r2.episodes_updated, 1, "only Ep 3 newer progress should update");
    assert_eq!(r2.finished_logged, 0);
    assert!((db.items().get(&ep3.id).await.unwrap().unwrap().read_progress - 0.7).abs() < 1e-6);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_antennapod_final_gate_regressions() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url_str = "https://gate.example.com/rss.xml";
    let feed_url = Url::parse(feed_url_str).unwrap();

    let build_backup = |ep1_progress_mode: bool, newer_ts_ms: i64| async move {
        let tmp = NamedTempFile::new().unwrap();
        let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT,
                keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedItems (
                id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER,
                link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "CREATE TABLE FeedMedia (
                id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER,
                position INTEGER, filesize INTEGER, mime_type TEXT,
                playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("INSERT INTO Feeds (id, title, download_url, link, keep_updated, state) VALUES (1, 'Gate Pod', ?, 'https://gate.example.com/', 1, 0)")
            .bind(feed_url_str)
            .execute(&pool)
            .await
            .unwrap();
        let t1: i64 = 1_700_000_100_000;
        let (ep1_read, ep1_pos, ep1_comp, ep1_last) = if ep1_progress_mode {
            (0_i64, 420_000_i64, 0_i64, newer_ts_ms)
        } else {
            (1_i64, 600_000_i64, t1, t1)
        };
        // Ep 1: Finished in V1 (edited to Abandoned in Roche), then newer partial progress in V2
        // Ep 2: GUID-less episode (gets ap-fallback:), then polled via live RSS with a real <guid>
        // Ep 3: RSS-native rewound episode with no played_duration_ms yet
        sqlx::query(
            "INSERT INTO FeedItems (id, title, pubDate, read, link, description, media, feed, item_identifier) VALUES
             (1, 'Gate Ep 1', 1700000000000, ?, 'https://gate.example.com/ep1', '<p>1</p>', 101, 1, 'gate-g1'),
             (2, 'Gate Ep 2 Guidless', 1700000010000, -1, 'https://gate.example.com/ep2', '<p>2</p>', 102, 1, NULL),
             (3, 'Gate Ep 3 Rewound', 1700000020000, 0, 'https://gate.example.com/ep3', '<p>3</p>', 103, 1, 'gate-g3')",
        )
        .bind(ep1_read)
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO FeedMedia (id, feeditem, download_url, duration, position, filesize, mime_type, playback_completion_date, last_played_time, played_duration) VALUES
             (101, 1, 'https://cdn.gate.example.com/ep1.mp3', 600000, ?, 1000, 'audio/mpeg', ?, ?, ?),
             (102, 2, 'https://cdn.gate.example.com/ep2.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0),
             (103, 3, 'https://cdn.gate.example.com/ep3.mp3', 600000, 300000, 1000, 'audio/mpeg', 0, ?, 300000)",
        )
        .bind(ep1_pos)
        .bind(ep1_comp)
        .bind(ep1_last)
        .bind(ep1_pos)
        .bind(t1)
        .execute(&pool)
        .await
        .unwrap();
        pool.close().await;
        tmp
    };

    // Pre-seed feed + Ep 3 as an RSS-native episode rewound in Roche (no played_duration_ms yet)
    let seeded_feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Gate Pod"), None).await.unwrap();
    let seed_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Gate Pod</title><link>https://gate.example.com/</link>
      <item>
        <title>Gate Ep 3 Rewound</title>
        <guid isPermaLink="false">gate-g3</guid>
        <link>https://gate.example.com/ep3</link>
        <description>&lt;p&gt;3&lt;/p&gt;</description>
        <pubDate>Tue, 14 Nov 2023 22:13:40 GMT</pubDate>
        <itunes:duration>600</itunes:duration>
        <enclosure url="https://cdn.gate.example.com/ep3.mp3" length="1000" type="audio/mpeg"/>
      </item>
    </channel></rss>"#;
    let seed_batch = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        seed_rss,
        Some(&seeded_feed.url),
        false,
    )
    .unwrap();
    let ep3_id =
        db.feeds().record_poll_batch(&seeded_feed.id, &seed_batch).await.unwrap()[0].0.clone();
    assert!(
        db.items()
            .update_with_source(
                &ep3_id,
                None,
                None,
                Some(0.2),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap()
    );

    // Import V1 -> Ep 3 rewound in Roche must NOT get stale played_duration_ms backfilled!
    let v1 = build_backup(false, 0).await;
    let r1 = import_antennapod_db(&db, v1.path(), false).await.unwrap();
    assert_eq!(r1.episodes_created, 2);
    assert_eq!(
        r1.episodes_updated, 0,
        "rewound RSS-native Ep 3 must not backfill stale played_duration_ms"
    );
    let ep3_meta: String = sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
        .bind(&ep3_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        !ep3_meta.contains("played_duration_ms"),
        "unexpected stale played_duration_ms: {ep3_meta}"
    );

    // 1. Live RSS poll brings a real <guid> for GUID-less Ep 2 -> deduplicates & prunes ap-fallback:
    let items_before = db.items().list(None, Some(&seeded_feed.id), None).await.unwrap();
    let ep2 = items_before.iter().find(|i| i.title == "Gate Ep 2 Guidless").unwrap().clone();
    let live_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"><channel><title>Gate Pod</title><link>https://gate.example.com/</link>
      <item>
        <title>Gate Ep 2 Guidless</title>
        <guid isPermaLink="false">real-rss-guid-2</guid>
        <link>https://gate.example.com/ep2</link>
        <enclosure url="https://cdn.gate.example.com/ep2.mp3" length="1000" type="audio/mpeg"/>
      </item>
    </channel></rss>"#;
    let live_batch = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        live_rss,
        Some(&seeded_feed.url),
        false,
    )
    .unwrap();
    let polled = db.feeds().record_poll_batch(&seeded_feed.id, &live_batch).await.unwrap();
    assert!(polled.is_empty(), "live RSS poll must deduplicate ap-fallback episode");
    assert_eq!(db.items().list(None, Some(&seeded_feed.id), None).await.unwrap().len(), 3);
    let ep2_guids: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&ep2.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(ep2_guids, vec![format!("{}:real-rss-guid-2", seeded_feed.id)]);

    // 2. Edit Ep 1 auto-consumed log to Abandoned and rewind progress to 0.1, then import V2 with
    //    newer partial progress -> newer progress MUST advance 0.1 -> 0.7 while staying un-finished!
    let ep1 = items_before.iter().find(|i| i.title == "Gate Ep 1").unwrap().clone();
    let auto_log_id = roche_core::identity::deterministic_auto_consumption_log_id(&ep1.id);
    db.catalog()
        .update_consumption_log(
            &auto_log_id,
            Some(ConsumptionStatus::Abandoned),
            crate::util::Patch::Unchanged,
            None,
        )
        .await
        .unwrap();
    assert!(
        db.items()
            .update_with_source(
                &ep1.id,
                None,
                None,
                Some(0.1),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap()
    );
    let newer_ms = crate::util::clock::now_utc().timestamp_millis() + 600_000;
    let v2 = build_backup(true, newer_ms).await;
    let r2 = import_antennapod_db(&db, v2.path(), false).await.unwrap();
    assert_eq!(r2.episodes_updated, 1, "newer playback after Abandoned edit must import");
    let ep1_after = db.items().get(&ep1.id).await.unwrap().unwrap();
    assert!(!ep1_after.is_finished);
    assert!((ep1_after.read_progress - 0.7).abs() < 1e-6);

    // 3. Delete feed preserving catalog history, re-import V2 twice -> Run 2 has 0 mutations & 0 clock advance!
    assert!(db.feeds().delete(&seeded_feed.id).await.unwrap());
    let re1 = import_antennapod_db(&db, v2.path(), false).await.unwrap();
    assert_eq!(re1.feeds_created, 1);
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let re2 = import_antennapod_db(&db, v2.path(), false).await.unwrap();
    let seq_after: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(re2.feeds_created, 0);
    assert_eq!(re2.feeds_updated, 0);
    assert_eq!(re2.episodes_created, 0);
    assert_eq!(re2.episodes_updated, 0);
    assert_eq!(seq_after, seq_before);
}

#[tokio::test]
#[expect(clippy::too_many_lines)]
async fn test_antennapod_precommit_audit_regressions() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Cross-feed shared URL: Feed A already owns the URL with a real GUID, Feed B imports a
    //    GUID-less AntennaPod episode with the same URL, then live RSS polls Feed B with a real
    //    <guid> -> must upgrade Feed B's episode cleanly (not drop it!) and prune ap-fallback:.
    let feed_a_url = Url::parse("https://audit-a.example.com/rss.xml").unwrap();
    let feed_a =
        db.feeds().create(FeedType::Podcast, &feed_a_url, Some("Audit A"), None).await.unwrap();
    let rss_a = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"><channel><title>Audit A</title><link>https://audit-a.example.com/</link>
      <item>
        <title>Shared Ep A</title>
        <guid isPermaLink="false">guid-a-1</guid>
        <link>https://shared-audit.example.com/post</link>
        <enclosure url="https://cdn.audit-a.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
      </item>
    </channel></rss>"#;
    let batch_a = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        rss_a,
        Some(&feed_a.url),
        false,
    )
    .unwrap();
    let first_ep_id =
        db.feeds().record_poll_batch(&feed_a.id, &batch_a).await.unwrap()[0].0.clone();

    let build_single_feed_backup = |feed_url: &str, title: &str, ep_url: &str, finished: bool| {
        let feed_url = feed_url.to_owned();
        let title = title.to_owned();
        let ep_url = ep_url.to_owned();
        async move {
            let tmp = NamedTempFile::new().unwrap();
            let opts = SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
            let pool =
                SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
            sqlx::query(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT)",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER, position INTEGER, filesize INTEGER, mime_type TEXT, playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER)",
            )
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query("INSERT INTO Feeds VALUES (1, ?, ?, 1, 0)")
                .bind(&title)
                .bind(&feed_url)
                .execute(&pool)
                .await
                .unwrap();
            let (read_val, pos, comp) = if finished {
                (1_i64, 600_000_i64, 1_700_000_100_000_i64)
            } else {
                (-1_i64, 0_i64, 0_i64)
            };
            sqlx::query(
                "INSERT INTO FeedItems VALUES (1, 'Shared Ep B', 1700000000000, ?, ?, '<p>B</p>', 101, 1, NULL)",
            )
            .bind(read_val)
            .bind(&ep_url)
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO FeedMedia VALUES (101, 1, 'https://cdn.audit-b.example.com/ep1.mp3', 600000, ?, 1000, 'audio/mpeg', ?, ?, ?)",
            )
            .bind(pos)
            .bind(comp)
            .bind(comp)
            .bind(pos)
            .execute(&pool)
            .await
            .unwrap();
            pool.close().await;
            tmp
        }
    };

    let backup_b = build_single_feed_backup(
        "https://audit-b.example.com/rss.xml",
        "Audit B",
        "https://shared-audit.example.com/post",
        false,
    )
    .await;
    let rb = import_antennapod_db(&db, backup_b.path(), false).await.unwrap();
    assert_eq!(rb.feeds_created, 1);
    assert_eq!(rb.episodes_created, 1);
    let feed_b = db
        .feeds()
        .list()
        .await
        .unwrap()
        .into_iter()
        .find(|f| f.url.as_str() == "https://audit-b.example.com/rss.xml")
        .unwrap();
    let second_ep_id = db.items().list(None, Some(&feed_b.id), None).await.unwrap()[0].id.clone();

    let rss_b_real = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"><channel><title>Audit B</title><link>https://audit-b.example.com/</link>
      <item>
        <title>Shared Ep B</title>
        <guid isPermaLink="false">real-guid-b-1</guid>
        <link>https://shared-audit.example.com/post</link>
        <enclosure url="https://cdn.audit-b.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
      </item>
    </channel></rss>"#;
    let batch_b = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        rss_b_real,
        Some(&feed_b.url),
        false,
    )
    .unwrap();
    let polled_b = db.feeds().record_poll_batch(&feed_b.id, &batch_b).await.unwrap();
    assert!(
        polled_b.is_empty(),
        "live RSS poll must match and upgrade Feed B's ap-fallback episode"
    );
    let ep_b_guids: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&second_ep_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(ep_b_guids, vec![format!("{}:real-guid-b-1", feed_b.id)]);

    // 2. Simulcast sibling consumed in Roche + unplayed AntennaPod re-import -> untouched sibling
    //    (second_ep_id) MUST stay Unread with progress 0.0 and zero mutations!
    db.simulcast()
        .link_entries(
            &first_ep_id,
            &second_ep_id,
            roche_core::simulcast::EntryLinkOrigin::Manual,
            None,
        )
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&first_ep_id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    let rb_again = import_antennapod_db(&db, backup_b.path(), false).await.unwrap();
    assert_eq!(rb_again.episodes_updated, 0);
    let ep_b_after = db.items().get(&second_ep_id).await.unwrap().unwrap();
    assert_eq!(ep_b_after.inbox_state, InboxState::Unread);
    assert!(ep_b_after.read_progress.abs() < 1e-6);

    // 3. Non-deterministic-ID feed (URL migrated) deleted preserving history, then re-imported
    //    twice -> must reuse the preserved feed ID with 0 duplicated episodes and 0 Run 2 mutations!
    let old_c_url = Url::parse("https://old-c.example.com/rss.xml").unwrap();
    let new_c_url = Url::parse("https://new-c.example.com/rss.xml").unwrap();
    let feed_c =
        db.feeds().create(FeedType::Podcast, &old_c_url, Some("Migrated C"), None).await.unwrap();
    db.feeds()
        .update_with_options(
            &feed_c.id,
            crate::db::UpdateFeedParams { url: Some(&new_c_url), ..Default::default() },
        )
        .await
        .unwrap();
    assert_ne!(feed_c.id, roche_core::identity::deterministic_feed_id(new_c_url.as_str()));

    let backup_c = build_single_feed_backup(
        new_c_url.as_str(),
        "Migrated C",
        "https://new-c.example.com/ep1",
        true,
    )
    .await;
    let rc1 = import_antennapod_db(&db, backup_c.path(), false).await.unwrap();
    assert_eq!(rc1.feeds_matched, 1);
    assert_eq!(rc1.episodes_created, 1);
    assert!(db.feeds().delete(&feed_c.id).await.unwrap());

    let rc_re1 = import_antennapod_db(&db, backup_c.path(), false).await.unwrap();
    assert_eq!(rc_re1.feeds_created, 1);
    assert_eq!(rc_re1.episodes_created, 0, "history-preserved episode must not duplicate");
    let reattached_c = db
        .feeds()
        .list()
        .await
        .unwrap()
        .into_iter()
        .find(|f| f.url.as_str() == new_c_url.as_str())
        .unwrap();
    assert_eq!(reattached_c.id, feed_c.id, "must reuse preserved non-deterministic feed ID");
    let seq_before_c: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let rc_re2 = import_antennapod_db(&db, backup_c.path(), false).await.unwrap();
    let seq_after_c: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(rc_re2.feeds_created, 0);
    assert_eq!(rc_re2.feeds_updated, 0);
    assert_eq!(rc_re2.episodes_created, 0);
    assert_eq!(rc_re2.episodes_updated, 0);
    assert_eq!(seq_after_c, seq_before_c);
}
