#![allow(clippy::unwrap_used, clippy::too_many_lines)]

use std::collections::HashSet;

use jiff::SignedDuration;
use roche_core::{UtcDateTime, time::duration_days};
use roche_core::{hlc::*, hrw::*, identity::*};
use serde::Deserialize;
use url::Url;

use super::*;
use crate::db::{
    ActivityEntityType, CollectionRole, ConsumptionStatus, ContentType, Db, EntryKind, Feed,
    FeedType, InboxState, ItemStatus, ManualItemInput, NewItem, PollBatch, PollItemCandidate,
    UpdateFeedParams,
};

#[allow(clippy::too_many_arguments)]
fn make_feed_sync_entry(
    id: &str,
    url: &str,
    feed_type: FeedType,
    feed_title: Option<&str>,
    description: Option<&str>,
    is_active: bool,
    last_polled_at: Option<UtcDateTime>,
    last_polled_by: Option<&str>,
    hlc: &str,
) -> SyncEntryRecord {
    let entry_title = feed_title.unwrap_or(url);
    let kind = match feed_type {
        FeedType::Youtube => EntryKind::Channel,
        FeedType::Arxiv => EntryKind::Collection,
        FeedType::Podcast => EntryKind::Podcast,
        FeedType::Rss => EntryKind::Publication,
    };
    SyncEntryRecord {
        id: id.to_owned(),
        kind,
        title: entry_title.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: description.map(str::to_owned),
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: None,
        updated_at: None,
        hlc: hlc.to_owned(),
        content: None,
        state: None,
        collection_spec: Some(SyncCollectionSpec {
            slug: None,
            role: CollectionRole::Feed,
            rule_json: None,
            color: None,
        }),
        feed_source: Some(SyncFeedSource {
            feed_url: url.to_owned(),
            source_type: feed_type,
            feed_title: feed_title.map(str::to_owned),
            language: Some("en".to_owned()),
            poll_interval: 30,
            is_active,
            include_shorts: false,
            fetch_full_content: false,
            last_polled_at,
            last_polled_by: last_polled_by.map(str::to_owned),
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            hlc: hlc.to_owned(),
            ..SyncFeedSource::default()
        }),
    }
}

fn make_tag_sync_entry(id: &str, name: &str, color: Option<&str>, hlc: &str) -> SyncEntryRecord {
    SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::Collection,
        title: name.to_owned(),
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
        hlc: hlc.to_owned(),
        content: None,
        state: None,
        collection_spec: Some(SyncCollectionSpec {
            slug: Some(format!("tag:{}", name.trim().to_lowercase())),
            role: CollectionRole::Tag,
            rule_json: None,
            color: color.map(str::to_owned),
        }),
        feed_source: None,
    }
}

#[test]
fn test_deterministic_uuid_and_hrw_work_splitting() {
    let f_id1 = deterministic_feed_id("https://example.com/feed.xml");
    let f_id2 = deterministic_feed_id("https://example.com/feed.xml");
    assert_eq!(f_id1, f_id2);
    assert_eq!(f_id1.len(), 36);

    let i_id1 =
        deterministic_item_id(Some("https://example.com/feed.xml"), "https://example.com/1");
    let i_id2 =
        deterministic_item_id(Some("https://example.com/feed.xml"), "https://example.com/1");
    assert_eq!(i_id1, i_id2);
    assert_ne!(f_id1, i_id1);

    assert_eq!(STARRED_COLLECTION_ID, deterministic_system_collection_id("starred"));
    assert_eq!(UP_NEXT_COLLECTION_ID, deterministic_system_collection_id("up_next"));

    let now = UtcDateTime::parse_rfc3339("2026-06-01T12:00:00Z").unwrap();
    let mut peers = vec![
        PeerNode {
            peer_id: "server".to_string(),
            device_name: "Headless".to_string(),
            network_tier: NetworkTier::Wifi,
            weight: compute_throughput_weight(0, 0, 0.0),
            last_seen_at: now,
        },
        PeerNode {
            peer_id: "android-1".to_string(),
            device_name: "Pixel".to_string(),
            network_tier: NetworkTier::Wifi,
            weight: compute_throughput_weight(0, 0, 0.0),
            last_seen_at: now,
        },
    ];

    let mut server_wins = 0;
    let mut android_wins = 0;
    for idx in 0..100 {
        let feed_url = Url::parse(&format!("https://example.com/feed-{idx}.xml")).unwrap();
        let feed = Feed {
            id: deterministic_feed_id(feed_url.as_str()),
            feed_type: FeedType::Rss,
            url: feed_url,
            site_url: None,
            title: Some(format!("Feed {idx}")),
            description: None,
            thumbnail_url: None,
            language: None,
            poll_interval: 30,
            last_polled: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            is_active: true,
            include_shorts: false,
            fetch_full_content: false,
            show_in_inbox: true,
            podcast_settings: crate::domain::PodcastFeedSettings::default(),
            created_at: now,
            unread_count: 0,
            consumed_count: 0,
            entry_count: 0,
            latest_entry_at: None,
        };
        let s_polls = should_peer_poll_feed("server", &peers, &feed, now);
        let a_polls = should_peer_poll_feed("android-1", &peers, &feed, now);
        assert_ne!(s_polls, a_polls, "Exactly one peer must claim each healthy due feed");
        if s_polls {
            server_wins += 1;
        } else {
            android_wins += 1;
        }
    }
    assert!(server_wins > 35 && server_wins < 65, "server_wins={server_wins}");
    assert_eq!(server_wins + android_wins, 100);

    peers[0].weight = compute_throughput_weight(8, 200, 2.0);
    peers[1].weight = compute_throughput_weight(2, 25, 3.0);
    assert!(peers[0].weight > peers[1].weight * 4.0);
    let mut fast_wins = 0;
    for idx in 0..100 {
        let feed_url = Url::parse(&format!("https://example.com/feed-{idx}.xml")).unwrap();
        let feed = Feed {
            id: deterministic_feed_id(feed_url.as_str()),
            feed_type: FeedType::Rss,
            url: feed_url,
            site_url: None,
            title: Some(format!("Feed {idx}")),
            description: None,
            thumbnail_url: None,
            language: None,
            poll_interval: 30,
            last_polled: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            is_active: true,
            include_shorts: false,
            fetch_full_content: false,
            show_in_inbox: true,
            podcast_settings: crate::domain::PodcastFeedSettings::default(),
            created_at: now,
            unread_count: 0,
            consumed_count: 0,
            entry_count: 0,
            latest_entry_at: None,
        };
        if should_peer_poll_feed("server", &peers, &feed, now) {
            fast_wins += 1;
        }
    }
    assert!(
        fast_wins > server_wins && fast_wins >= 75,
        "Faster peer must dynamically receive a larger portion: fast_wins={fast_wins}, initial={server_wins}"
    );

    let blocked_url = Url::parse("https://blocked.example.com/rss.xml").unwrap();
    let blocked_feed = Feed {
        id: deterministic_feed_id(blocked_url.as_str()),
        feed_type: FeedType::Rss,
        url: blocked_url,
        site_url: None,
        title: Some("Blocked".to_string()),
        description: None,
        thumbnail_url: None,
        language: None,
        poll_interval: 30,
        last_polled: Some(now - SignedDuration::from_mins(1)),
        last_polled_by: Some("server".to_string()),
        last_error: Some("Upstream server returned HTTP 403 Forbidden".to_string()),
        last_error_by: Some("server".to_string()),
        consecutive_failures: 1,
        is_active: true,
        include_shorts: false,
        fetch_full_content: false,
        show_in_inbox: true,
        podcast_settings: crate::domain::PodcastFeedSettings::default(),
        created_at: now,
        unread_count: 0,
        consumed_count: 0,
        entry_count: 0,
        latest_entry_at: None,
    };
    assert!(!should_peer_poll_feed("server", &peers, &blocked_feed, now));
    assert!(should_peer_poll_feed("android-1", &peers, &blocked_feed, now));
}

#[tokio::test]
async fn test_peer_sync_merges_without_duplication_and_respects_tombstones() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Example"), None).await.unwrap();

    let item1_url = Url::parse("https://example.com/post-1").unwrap();
    let item2_url = Url::parse("https://example.com/post-2").unwrap();
    db.feeds()
        .record_poll_batch(
            &feed.id,
            &PollBatch {
                title: Some("Example".to_string()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![
                    PollItemCandidate {
                        title: "Post 1".to_string(),
                        url: item1_url.clone(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: "Short".to_string(),
                        content_html: Some("<p>Short</p>".to_string()),
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: ContentType::Article,
                        has_shared_url: false,
                    },
                    PollItemCandidate {
                        title: "Post 2".to_string(),
                        url: item2_url.clone(),
                        guid: None,
                        creators: Vec::new(),
                        published_at: None,
                        summary: "To be deleted".to_string(),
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
            },
        )
        .await
        .unwrap();

    let post2_id = deterministic_item_id(Some(feed_url.as_str()), item2_url.as_str());
    assert!(db.items().delete(&post2_id).await.unwrap());

    let now = crate::util::clock::now_utc();
    let mut peer_clock = HlcClock::new("android-peer-1", None);
    let stale_hlc =
        HlcTimestamp::from_datetime(now - SignedDuration::from_mins(10), "android-peer-1").encode();
    let fresh_hlc =
        peer_clock.tick((now + SignedDuration::from_secs(5)).timestamp_millis()).encode();

    let item3_url = Url::parse("https://example.com/post-3").unwrap();
    let req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel 10 Pro".to_string()),
        network_tier: NetworkTier::Wifi,
        weight: Some(4.2),
        since_seq: 0,
        client_hlc: Some(fresh_hlc.clone()),
        entries: vec![
            make_feed_sync_entry(
                "android-local-feed-id",
                feed_url.as_str(),
                FeedType::Rss,
                Some("Example"),
                Some("Enriched description"),
                true,
                Some(now),
                Some("android-peer-1"),
                &fresh_hlc,
            ),
            make_tag_sync_entry("android-tag-dist", "distributed", None, &fresh_hlc),
            make_tag_sync_entry("android-tag-sys", "systems", None, &fresh_hlc),
            make_tag_sync_entry("android-tag-mob", "mobile", None, &fresh_hlc),
            SyncEntryRecord {
                id: "android-local-item-1".to_string(),
                kind: EntryKind::Article,
                title: "Post 1".to_string(),
                creators: vec!["Alice".to_string()],
                url: Some(item1_url.to_string()),
                published_at: Some(now),
                release_year: None,
                summary: Some("Much longer and richer summary from peer".to_string()),
                thumbnail_url: Some("https://example.com/hero.jpg".to_string()),
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: fresh_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some(
                        "<p>Much longer full article body from peer</p>".to_string(),
                    ),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Dismissed,
                    read_at: Some(now),
                    progress: 0.9,
                    interaction_updated_at: Some(now),
                    hlc: fresh_hlc.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            },
            SyncEntryRecord {
                id: post2_id.clone(),
                kind: EntryKind::Article,
                title: "Post 2".to_string(),
                creators: Vec::new(),
                url: Some(item2_url.to_string()),
                published_at: None,
                release_year: None,
                summary: Some("Old".to_string()),
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now - SignedDuration::from_mins(10)),
                updated_at: Some(now - SignedDuration::from_mins(10)),
                hlc: stale_hlc.clone(),
                content: None,
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: None,
                    hlc: stale_hlc.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            },
            SyncEntryRecord {
                id: "android-local-item-3".to_string(),
                kind: EntryKind::Article,
                title: "Post 3 Fetched On Android".to_string(),
                creators: vec!["Bob".to_string()],
                url: Some(item3_url.to_string()),
                published_at: Some(now),
                release_year: None,
                summary: Some("Fetched by phone".to_string()),
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: fresh_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>Fetched by phone</p>".to_string()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: None,
                    hlc: fresh_hlc.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            },
        ],
        collection_entries: vec![
            SyncCollectionEntryRecord {
                collection_id: "android-local-feed-id".to_string(),
                entry_id: "android-local-item-1".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc.clone(),
            },
            SyncCollectionEntryRecord {
                collection_id: STARRED_COLLECTION_ID.to_string(),
                entry_id: "android-local-item-1".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc.clone(),
            },
            SyncCollectionEntryRecord {
                collection_id: "android-tag-dist".to_string(),
                entry_id: "android-local-item-1".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc.clone(),
            },
            SyncCollectionEntryRecord {
                collection_id: "android-tag-sys".to_string(),
                entry_id: "android-local-item-1".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc.clone(),
            },
            SyncCollectionEntryRecord {
                collection_id: feed.id.clone(),
                entry_id: post2_id.clone(),
                position: None,
                added_at: now - SignedDuration::from_mins(10),
                hlc: stale_hlc,
            },
            SyncCollectionEntryRecord {
                collection_id: "android-local-feed-id".to_string(),
                entry_id: "android-local-item-3".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc.clone(),
            },
            SyncCollectionEntryRecord {
                collection_id: "android-tag-mob".to_string(),
                entry_id: "android-local-item-3".to_string(),
                position: None,
                added_at: now,
                hlc: fresh_hlc,
            },
        ],
        ..PeerSyncRequest::default()
    };

    let (resp, inserted) = db.sync().merge_peer_state(&req).await.unwrap();
    assert_eq!(inserted.len(), 1);
    assert!(!resp.has_more);
    assert!(resp.sync_seq > 0);
    assert_eq!(resp.active_peers.len(), 2);

    let inbox_count = resp
        .entries
        .iter()
        .filter(|e| {
            e.state.as_ref().is_some_and(|s| {
                matches!(s.inbox_state, InboxState::Unread | InboxState::Dismissed)
            })
        })
        .count();
    assert_eq!(inbox_count, 2, "Only Post 1 and Post 3 should exist in Inbox");

    let post1_id = deterministic_item_id(Some(feed_url.as_str()), item1_url.as_str());
    let merged_post1 = db.items().get(&post1_id).await.unwrap().unwrap();
    assert_eq!(merged_post1.author.as_deref(), Some("Alice"));
    assert_eq!(
        merged_post1.content_html.as_deref(),
        Some("<p>Much longer full article body from peer</p>")
    );
    assert_eq!(merged_post1.thumbnail_url.as_deref(), Some("https://example.com/hero.jpg"));
    assert_eq!(merged_post1.status, ItemStatus::Archived);
    assert!(merged_post1.is_favorite);
    assert!(merged_post1.read_at.is_some());
    assert!((merged_post1.read_progress - 0.9).abs() < 1e-6);
    assert_eq!(merged_post1.tag_names.0, vec!["distributed".to_string(), "systems".to_string()]);

    // Idle delta sync at `resp.sync_seq` transfers zero rows while preserving measured peer weight
    let idle_req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel 10 Pro".to_string()),
        network_tier: NetworkTier::Wifi,
        weight: None,
        since_seq: resp.sync_seq,
        ..PeerSyncRequest::default()
    };
    let (idle_resp, _) = db.sync().merge_peer_state(&idle_req).await.unwrap();
    assert!(idle_resp.entries.is_empty());
    assert!(idle_resp.collection_entries.is_empty());
    let android_peer =
        idle_resp.active_peers.iter().find(|p| p.peer_id == "android-peer-1").unwrap();
    assert!((android_peer.weight - 4.2).abs() < 1e-6);

    // Routine server poll error updates telemetry WITHOUT bumping feed config HLC, so peer archive wins
    db.feeds().mark_error(&feed.id, "transient error").await.unwrap();
    let archive_hlc =
        peer_clock.tick((now + SignedDuration::from_secs(10)).timestamp_millis()).encode();
    let archive_req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel 10 Pro".to_string()),
        network_tier: NetworkTier::Wifi,
        since_seq: idle_resp.sync_seq,
        client_hlc: Some(archive_hlc.clone()),
        entries: vec![make_feed_sync_entry(
            &feed.id,
            feed_url.as_str(),
            FeedType::Rss,
            Some("Example Blog"),
            None,
            false,
            Some(now),
            Some("android-peer-1"),
            &archive_hlc,
        )],
        ..PeerSyncRequest::default()
    };
    let (archive_resp, _) = db.sync().merge_peer_state(&archive_req).await.unwrap();
    let synced_feed = archive_resp
        .entries
        .iter()
        .find(|e| e.id == feed.id)
        .unwrap()
        .feed_source
        .as_ref()
        .unwrap();
    assert!(!synced_feed.is_active);

    // Second peer sending an older HLC with `is_active: true` must NOT unarchive the feed
    let older_peer2_hlc =
        HlcTimestamp::from_datetime(now - SignedDuration::from_mins(1), "android-peer-2").encode();
    let peer2_req = PeerSyncRequest {
        peer_id: "android-peer-2".to_string(),
        device_name: Some("Tablet".to_string()),
        network_tier: NetworkTier::Wifi,
        since_seq: 0,
        entries: vec![make_feed_sync_entry(
            &feed.id,
            feed_url.as_str(),
            FeedType::Rss,
            Some("Example Blog"),
            None,
            true,
            None,
            None,
            &older_peer2_hlc,
        )],
        ..PeerSyncRequest::default()
    };
    let (peer2_resp, _) = db.sync().merge_peer_state(&peer2_req).await.unwrap();
    let peer2_feed =
        peer2_resp.entries.iter().find(|e| e.id == feed.id).unwrap().feed_source.as_ref().unwrap();
    assert!(!peer2_feed.is_active);
}

#[test]
fn test_canonical_sync_urls_and_deterministic_ids() {
    assert_eq!(canonicalize_sync_url("  HTTPS://Example.COM:443  "), "https://example.com/");
    assert_eq!(
        canonicalize_sync_url("http://Example.COM:80/Feed.xml"),
        "http://example.com/Feed.xml"
    );
    assert_eq!(
        canonicalize_sync_url("https://Example.COM:8443/demo"),
        "https://example.com:8443/demo"
    );
    assert_eq!(canonicalize_sync_url("  NOT A VALID URL  "), "not a valid url");

    assert_eq!(
        feed_natural_key("HTTPS://Example.COM:443"),
        feed_natural_key("https://example.com/")
    );
    assert_eq!(
        deterministic_feed_id("HTTPS://Example.COM:443"),
        deterministic_feed_id("https://example.com/")
    );
    assert_eq!(
        deterministic_item_id(
            Some("HTTP://Example.COM:80/rss.xml"),
            "HTTPS://Example.COM:443/post-1"
        ),
        deterministic_item_id(Some("http://example.com/rss.xml"), "https://example.com/post-1")
    );
}

#[tokio::test]
async fn test_sync_seq_delta_and_multipage_content_html() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/subsec-rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Subsec"), None).await.unwrap();

    let batch_items: Vec<PollItemCandidate> = (0..205)
        .map(|idx| PollItemCandidate {
            title: format!("Article {idx}"),
            url: Url::parse(&format!("https://example.com/article-{idx}")).unwrap(),
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: format!("Summary {idx}"),
            content_html: Some(format!("<p>Body content {idx}</p>")),
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        })
        .collect();

    db.feeds()
        .record_poll_batch(
            &feed.id,
            &PollBatch {
                title: Some("Subsec".to_string()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: batch_items,
            },
        )
        .await
        .unwrap();

    let mut since_seq = 0;
    let mut synced_articles = Vec::new();
    loop {
        let (page, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "android-peer-1".to_string(),
                    device_name: Some("Pixel".to_string()),
                    network_tier: NetworkTier::Wifi,
                    since_seq,
                    ..PeerSyncRequest::default()
                },
                120,
            )
            .await
            .unwrap();
        for entry in page.entries {
            if entry.kind == EntryKind::Article {
                assert!(
                    entry.content.as_ref().and_then(|c| c.content_html.as_ref()).is_some(),
                    "Every synced article across all pages must retain inline content_html"
                );
                synced_articles.push(entry.id);
            }
        }
        since_seq = page.sync_seq;
        if !page.has_more {
            break;
        }
    }
    assert_eq!(synced_articles.len(), 205);

    // Monotonic `sync_seq` single-item delta check
    let id1 = deterministic_item_id(Some(feed_url.as_str()), "https://example.com/article-1");
    assert!(db.items().archive(&id1).await.unwrap());

    let (delta_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer-1".to_string(),
            device_name: Some("Pixel".to_string()),
            network_tier: NetworkTier::Wifi,
            since_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(delta_resp.entries.len(), 1);
    assert_eq!(delta_resp.entries[0].id, id1);
    assert_eq!(delta_resp.entries[0].state.as_ref().unwrap().inbox_state, InboxState::Dismissed);
}

#[tokio::test]
async fn test_tombstone_resurrection_requires_newer_hlc_and_preserves_custom_feed_title() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/tombstone-feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Original"), None).await.unwrap();
    let tag = db.tags().create("ephemeral", None).await.unwrap();

    assert!(db.feeds().delete(&feed.id).await.unwrap());
    assert!(db.tags().delete(&tag.id).await.unwrap());
    let del_after = crate::util::clock::now_utc();
    let stale_hlc =
        HlcTimestamp::from_datetime(del_after - SignedDuration::from_mins(5), "android-peer-1")
            .encode();

    // Stale offline poll (`last_polled_at > del_after`, but config `hlc < tomb.hlc`) must NOT resurrect
    let stale_req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel".to_string()),
        network_tier: NetworkTier::Wifi,
        entries: vec![
            make_feed_sync_entry(
                &feed.id,
                feed_url.as_str(),
                FeedType::Rss,
                Some("Stale Offline Copy"),
                None,
                true,
                Some(del_after + SignedDuration::from_mins(5)),
                Some("android-peer-1"),
                &stale_hlc,
            ),
            make_tag_sync_entry(&tag.id, "ephemeral", None, &stale_hlc),
        ],
        ..PeerSyncRequest::default()
    };
    let (stale_resp, _) = db.sync().merge_peer_state(&stale_req).await.unwrap();
    assert!(stale_resp.entries.is_empty(), "Stale HLC must not resurrect deleted feed or tag");

    // Explicit re-creation with newer HLC clears tombstones and recreates feed + tag
    let recreate_ts = del_after + SignedDuration::from_secs(10);
    let recreate_hlc = HlcTimestamp::from_datetime(recreate_ts, "android-peer-1").encode();
    let recreate_req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel".to_string()),
        network_tier: NetworkTier::Wifi,
        since_seq: stale_resp.sync_seq,
        entries: vec![
            make_feed_sync_entry(
                &feed.id,
                feed_url.as_str(),
                FeedType::Rss,
                Some("Recreated Feed"),
                None,
                true,
                Some(recreate_ts),
                Some("android-peer-1"),
                &recreate_hlc,
            ),
            make_tag_sync_entry(&tag.id, "ephemeral", None, &recreate_hlc),
        ],
        ..PeerSyncRequest::default()
    };
    let (recreate_resp, _) = db.sync().merge_peer_state(&recreate_req).await.unwrap();
    assert_eq!(recreate_resp.entries.len(), 2);

    // User renames feed on server; subsequent peer poll with older config HLC must NOT clobber custom title
    tokio::time::sleep(std::time::Duration::from_millis(2)).await;
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams {
                    title: Some("My Custom Feed Name"),
                    ..UpdateFeedParams::default()
                },
            )
            .await
            .unwrap()
    );
    let poll_bump_req = PeerSyncRequest {
        peer_id: "android-peer-1".to_string(),
        device_name: Some("Pixel".to_string()),
        network_tier: NetworkTier::Wifi,
        entries: vec![make_feed_sync_entry(
            &feed.id,
            feed_url.as_str(),
            FeedType::Rss,
            Some("Raw Upstream RSS Title"),
            Some("Updated desc"),
            true,
            Some(recreate_ts + SignedDuration::from_mins(30)),
            Some("android-peer-1"),
            &recreate_hlc,
        )],
        ..PeerSyncRequest::default()
    };
    let _ = db.sync().merge_peer_state(&poll_bump_req).await.unwrap();
    let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(updated_feed.title.as_deref(), Some("My Custom Feed Name"));
    assert_eq!(
        updated_feed.last_polled,
        Some(recreate_ts + SignedDuration::from_mins(30)),
        "Poll telemetry advances even when config HLC preserves custom feed title"
    );
}

#[tokio::test]
async fn test_sync_seq_pagination_and_pruned_cursor_reset() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/delta-cap-rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Delta Cap"), None).await.unwrap();

    let (baseline, _) = db.sync().merge_peer_state(&PeerSyncRequest::default()).await.unwrap();
    let start_seq = baseline.sync_seq;

    let batch_items: Vec<PollItemCandidate> = (0..5)
        .map(|idx| PollItemCandidate {
            title: format!("Cap Item {idx}"),
            url: Url::parse(&format!("https://example.com/cap-item-{idx}")).unwrap(),
            guid: None,
            creators: Vec::new(),
            published_at: None,
            summary: format!("Summary {idx}"),
            content_html: Some(format!("<p>Body {idx}</p>")),
            thumbnail_url: None,
            audio_url: None,
            video_url: None,
            duration: None,
            podcast_meta: None,
            content_type: ContentType::Article,
            has_shared_url: false,
        })
        .collect();
    db.feeds()
        .record_poll_batch(
            &feed.id,
            &PollBatch {
                title: Some("Delta Cap".to_string()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: batch_items,
            },
        )
        .await
        .unwrap();

    let mut expected_ids = HashSet::new();
    for idx in 0..5 {
        expected_ids.insert(deterministic_item_id(
            Some(feed_url.as_str()),
            &format!("https://example.com/cap-item-{idx}"),
        ));
    }

    let mut cursor = start_seq;
    let mut received_articles = HashSet::new();
    let mut pages = 0;
    loop {
        pages += 1;
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "android-peer-1".to_string(),
                    since_seq: cursor,
                    ..PeerSyncRequest::default()
                },
                3,
            )
            .await
            .unwrap();
        assert!(resp.sync_seq > cursor);
        for e in resp.entries {
            if e.kind == EntryKind::Article {
                assert!(
                    received_articles.insert(e.id),
                    "No duplicate article across sync_seq pages"
                );
            }
        }
        cursor = resp.sync_seq;
        if !resp.has_more {
            break;
        }
        assert!(pages < 10);
    }
    assert!(pages >= 3);
    assert_eq!(received_articles, expected_ids);

    // Tombstone pruning advances `min_retained_seq`; stale `since_seq < min_retained_seq` signals `reset_required`
    let del_id = expected_ids.iter().next().unwrap().clone();
    assert!(db.items().delete(&del_id).await.unwrap());
    let old_del = UtcDateTime::now() - duration_days(40);
    sqlx::query("UPDATE sync_tombstones SET deleted_at = ?, recorded_at = ?")
        .bind(old_del)
        .bind(old_del)
        .execute(db.pool())
        .await
        .unwrap();
    db.sync().prune_tombstones_older_than_days(30).await.unwrap();

    let (reset_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale-offline-peer".to_string(),
            since_seq: 1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        reset_resp.reset_required,
        "Stale cursor below min_retained_seq must flag reset_required"
    );
    assert_eq!(reset_resp.reset_reason, Some(SyncResetReason::TombstonesPruned));
    assert!(!reset_resp.entries.is_empty());

    // Restored-backup scenario: peer's `since_seq` is ahead of server's `current_seq`
    let current_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let (ahead_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "ahead-after-restore-peer".to_string(),
            since_seq: current_seq + 50,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        ahead_resp.reset_required,
        "Peer cursor ahead of server current_seq (e.g. after backup restore) must flag reset_required"
    );
    assert_eq!(ahead_resp.reset_reason, Some(SyncResetReason::RestoreRollback));
    assert!(!ahead_resp.entries.is_empty());

    // Even when the peer's incoming writes advance `current_seq` past `since_seq` during the same
    // request, pre-merge cursor detection must still signal `reset_required`.
    let pre_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let incoming_now = UtcDateTime::now();
    let incoming_hlc =
        HlcClock::new("ahead-writer-peer", None).tick(incoming_now.timestamp_millis());
    let (ahead_with_writes_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "ahead-writer-peer".to_string(),
            since_seq: pre_seq + 1,
            entries: vec![
                SyncEntryRecord {
                    id: deterministic_item_id(None, "https://example.com/rewind-write-1"),
                    kind: EntryKind::Article,
                    title: "Rewind Write 1".to_string(),
                    creators: Vec::new(),
                    url: Some("https://example.com/rewind-write-1".to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: Some(serde_json::json!({})),
                    merged_into_id: None,
                    identifiers: Vec::new(),
                    content: Some(SyncEntryContent {
                        content_html: Some("<p>One</p>".to_string()),
                        content_type: ContentType::Article,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                    created_at: Some(incoming_now),
                    updated_at: Some(incoming_now),
                    hlc: incoming_hlc.to_string(),
                },
                SyncEntryRecord {
                    id: deterministic_item_id(None, "https://example.com/rewind-write-2"),
                    kind: EntryKind::Article,
                    title: "Rewind Write 2".to_string(),
                    creators: Vec::new(),
                    url: Some("https://example.com/rewind-write-2".to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: Some(serde_json::json!({})),
                    merged_into_id: None,
                    identifiers: Vec::new(),
                    content: Some(SyncEntryContent {
                        content_html: Some("<p>Two</p>".to_string()),
                        content_type: ContentType::Article,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                    created_at: Some(incoming_now),
                    updated_at: Some(incoming_now),
                    hlc: incoming_hlc.to_string(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        ahead_with_writes_resp.reset_required,
        "Pre-merge cursor ahead of server must still flag reset_required even if incoming writes advance current_seq"
    );

    // Restored-backup scenario where post-restore server writes (e.g. PollScheduler) overtake an
    // offline peer's cursor BEFORE the peer reconnects: `sync_clock.restore_epoch` must still force
    // `reset_required = true` until the peer completes a `since_seq == 0` reset sync.
    let (seeded_peer_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "restored-offline-peer".to_string(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!seeded_peer_resp.reset_required);
    let peer_cursor_before_restore = seeded_peer_resp.sync_seq;

    // Simulate backup restore bumping `restore_epoch`, followed by post-restore server writes
    // advancing `current_seq` well past `peer_cursor_before_restore`.
    sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
        .execute(db.pool())
        .await
        .unwrap();
    let post_restore_url = Url::parse("https://example.com/post-restore-poll").unwrap();
    db.items()
        .create(&NewItem {
            feed_id: None,
            title: "Post Restore Poll Item",
            url: &post_restore_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Round 1: peer reconnects with `since_seq <= current_seq` -> MUST still get `reset_required`.
    let (epoch_reset_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "restored-offline-peer".to_string(),
            since_seq: peer_cursor_before_restore,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        epoch_reset_resp.reset_required,
        "Peer lagging behind sync_clock.restore_epoch must get reset_required even when since_seq <= current_seq"
    );
    assert_eq!(epoch_reset_resp.reset_reason, Some(SyncResetReason::RestoreRollback));

    // Round 2: peer resets to `since_seq = 0` -> converges and advances its `synced_epoch`.
    let (after_reset_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "restored-offline-peer".to_string(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!after_reset_resp.reset_required);
    assert_eq!(after_reset_resp.reset_reason, None);

    // Round 3: subsequent incremental sync from the new cursor succeeds normally without looping.
    let (steady_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "restored-offline-peer".to_string(),
            since_seq: after_reset_resp.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!steady_resp.reset_required);

    // Brand-new empty DB (`pre_merge_seq == 0`) with a peer sending `since_seq > 0` must also reset.
    let empty_db = Db::connect("sqlite::memory:").await.unwrap();
    let (empty_reset_resp, _) = empty_db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-on-wiped-server".to_string(),
            since_seq: 42,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        empty_reset_resp.reset_required,
        "Empty/wiped server (current_seq == 0) must flag reset_required for peer with since_seq > 0"
    );
}

#[test]
fn test_cross_stack_golden_vectors() {
    #[derive(Deserialize)]
    struct CanonicalUrlVector {
        input: String,
        expected: String,
    }

    #[derive(Deserialize)]
    struct EntityIdVector {
        feed_url: String,
        item_url: String,
        tag_name: String,
        expected_feed_id: String,
        expected_item_id: String,
        expected_tag_id: String,
    }

    #[derive(Deserialize)]
    struct HrwPeerInput {
        peer_id: String,
        weight: f64,
    }

    #[derive(Deserialize)]
    struct HrwElectionVector {
        feed_url: String,
        peers: Vec<HrwPeerInput>,
        expected_winner: String,
    }

    #[derive(Deserialize)]
    struct IdentifierNormVector {
        kind: crate::db::EntryKind,
        scheme: String,
        raw_value: String,
        expected_scheme: String,
        expected_value: String,
    }

    #[derive(Deserialize)]
    struct EditionStripVector {
        input: String,
        expected: String,
    }

    #[derive(Deserialize)]
    struct CatalogEntryIdVector {
        kind: crate::db::EntryKind,
        title: String,
        creators: Vec<String>,
        identifiers: Vec<crate::db::EntryIdentifier>,
        expected_id: String,
    }

    #[derive(Deserialize)]
    struct AutoLogIdVector {
        entry_id: String,
        expected_log_id: String,
    }

    #[derive(Deserialize)]
    struct DynamicRuleEntryInput {
        kind: crate::db::EntryKind,
        creators: Vec<String>,
        release_year: Option<i32>,
        statuses: Vec<crate::db::ConsumptionStatus>,
    }

    #[derive(Deserialize)]
    struct DynamicRuleVector {
        rule_json: String,
        entry: DynamicRuleEntryInput,
        expected_match: bool,
    }

    #[derive(Deserialize)]
    struct RankedEntryInput {
        id: String,
        title: String,
    }

    #[derive(Deserialize)]
    struct RankedParityVector {
        name: String,
        is_priority_scope: bool,
        entries: Vec<RankedEntryInput>,
        orderings: Vec<Vec<Vec<String>>>,
        expected_ids: Vec<String>,
        expected_tiers: Vec<Option<char>>,
    }

    #[derive(Deserialize)]
    struct HlcStepVector {
        node_id: String,
        initial_hlc: Option<String>,
        op: String,
        remote_hlc: Option<String>,
        now_ms: i64,
        expected: String,
    }

    #[derive(Deserialize)]
    struct HlcTotalOrderVector {
        unsorted: Vec<String>,
        expected_sorted: Vec<String>,
    }

    #[derive(Deserialize)]
    struct HlcVectors {
        sequence_steps: Vec<HlcStepVector>,
        total_order: HlcTotalOrderVector,
        invalid_parses: Vec<String>,
    }

    #[derive(Deserialize)]
    struct FeedPhaseOffsetVector {
        feed_url: String,
        poll_interval_mins: i64,
        expected_phase_secs: i64,
    }

    #[derive(Deserialize)]
    struct BackoffScheduleVector {
        poll_interval_mins: i64,
        consecutive_failures: i64,
        expected_target_delay_secs: i64,
    }

    #[derive(Deserialize)]
    struct StaggeredPollScheduleVector {
        feed_url: String,
        poll_interval_mins: i64,
        last_polled_epoch_secs: i64,
        consecutive_failures: i64,
        expected_next_due_epoch_secs: i64,
    }

    #[derive(Deserialize)]
    #[allow(clippy::struct_field_names)]
    struct ThroughputEwmaStepVector {
        current_weight: f64,
        sample_weight: f64,
        expected_weight: f64,
    }

    #[derive(Deserialize)]
    struct GoldenVectors {
        canonical_urls: Vec<CanonicalUrlVector>,
        entity_ids: Vec<EntityIdVector>,
        hrw_elections: Vec<HrwElectionVector>,
        preferred_identifier_schemes: Vec<String>,
        identifier_normalizations: Vec<IdentifierNormVector>,
        album_edition_stripping: Vec<EditionStripVector>,
        catalog_entry_ids: Vec<CatalogEntryIdVector>,
        auto_consumption_log_ids: Vec<AutoLogIdVector>,
        dynamic_collection_rules: Vec<DynamicRuleVector>,
        ranked_collection_parity: Vec<RankedParityVector>,
        hlc_vectors: HlcVectors,
        feed_phase_offsets: Vec<FeedPhaseOffsetVector>,
        backoff_schedules: Vec<BackoffScheduleVector>,
        staggered_poll_schedules: Vec<StaggeredPollScheduleVector>,
        throughput_ewma_steps: Vec<ThroughputEwmaStepVector>,
    }

    let vectors_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../testdata/cross_stack_vectors.json");
    let raw = std::fs::read_to_string(&vectors_path).unwrap();
    let vectors: GoldenVectors = serde_json::from_str(&raw).unwrap();

    assert!(vectors.canonical_urls.len() >= 15);
    for case in &vectors.canonical_urls {
        assert_eq!(canonicalize_sync_url(&case.input), case.expected);
    }

    assert!(vectors.entity_ids.len() >= 3);
    for case in &vectors.entity_ids {
        assert_eq!(deterministic_feed_id(&case.feed_url), case.expected_feed_id);
        assert_eq!(
            deterministic_item_id(Some(&case.feed_url), &case.item_url),
            case.expected_item_id
        );
        assert_eq!(deterministic_tag_id(&case.tag_name), case.expected_tag_id);
    }

    let epoch_zero = UtcDateTime::UNIX_EPOCH;
    for case in &vectors.hrw_elections {
        let peer_nodes: Vec<PeerNode> = case
            .peers
            .iter()
            .map(|p| PeerNode {
                peer_id: p.peer_id.clone(),
                device_name: p.peer_id.clone(),
                network_tier: NetworkTier::Wifi,
                weight: p.weight,
                last_seen_at: epoch_zero,
            })
            .collect();
        let winner =
            select_feed_poller(&peer_nodes, &case.feed_url, 30, epoch_zero, None, None, None, None);
        assert_eq!(winner, Some(case.expected_winner.as_str()));
    }

    assert_eq!(
        vectors.preferred_identifier_schemes,
        crate::db::PREFERRED_IDENTIFIER_SCHEMES.iter().map(|s| (*s).to_owned()).collect::<Vec<_>>()
    );

    for case in &vectors.identifier_normalizations {
        assert_eq!(crate::db::normalize_identifier_scheme(&case.scheme), case.expected_scheme);
        assert_eq!(
            crate::db::normalize_identifier_value(case.kind, &case.scheme, &case.raw_value),
            case.expected_value
        );
    }

    for case in &vectors.album_edition_stripping {
        assert_eq!(crate::db::strip_album_edition_suffix(&case.input), case.expected);
    }

    for case in &vectors.catalog_entry_ids {
        assert_eq!(
            crate::db::choose_deterministic_entry_id(
                None,
                case.kind,
                &case.title,
                &case.creators,
                &case.identifiers,
            ),
            case.expected_id
        );
    }

    for case in &vectors.auto_consumption_log_ids {
        assert_eq!(deterministic_auto_consumption_log_id(&case.entry_id), case.expected_log_id);
    }

    for case in &vectors.dynamic_collection_rules {
        let rule = crate::db::parse_dynamic_collection_rule(Some(&case.rule_json)).unwrap();
        assert_eq!(
            crate::db::matches_dynamic_collection_rule(
                &rule,
                case.entry.kind,
                &case.entry.creators,
                case.entry.release_year,
                &case.entry.statuses,
            ),
            case.expected_match
        );
    }

    for case in &vectors.ranked_collection_parity {
        let ids: Vec<String> = case.entries.iter().map(|e| e.id.clone()).collect();
        let scores = crate::ranking::infer_scores(&ids, &case.orderings);
        let tiers = if !case.is_priority_scope && !case.orderings.is_empty() {
            crate::ranking::rescale_to_quantiles(&scores, crate::ranking::N_QUANTILES)
                .into_iter()
                .map(|(id, q)| (id, crate::ranking::tier_label(q)))
                .collect::<std::collections::HashMap<_, _>>()
        } else {
            std::collections::HashMap::new()
        };
        let mut sorted: Vec<&RankedEntryInput> = case.entries.iter().collect();
        crate::ranking::sort_by_score_with_ties(
            &mut sorted,
            &scores,
            |entry| entry.id.as_str(),
            |a, b| {
                a.title.to_lowercase().cmp(&b.title.to_lowercase()).then_with(|| a.id.cmp(&b.id))
            },
        );
        assert_eq!(
            sorted.iter().map(|e| e.id.clone()).collect::<Vec<_>>(),
            case.expected_ids,
            "ranked_collection_parity IDs mismatch for '{}'",
            case.name
        );
        assert_eq!(
            sorted.iter().map(|e| tiers.get(&e.id).copied()).collect::<Vec<_>>(),
            case.expected_tiers,
            "ranked_collection_parity tiers mismatch for '{}'",
            case.name
        );
    }

    for step in &vectors.hlc_vectors.sequence_steps {
        let mut clock = HlcClock::new(&step.node_id, step.initial_hlc.as_deref());
        let out = match step.op.as_str() {
            "tick" => clock.tick(step.now_ms).encode(),
            "witness" => {
                clock.witness_str(step.remote_hlc.as_deref().unwrap(), step.now_ms).encode()
            }
            other => panic!("unknown HLC op: {other}"),
        };
        assert_eq!(out, step.expected);
    }

    let mut raw_strings = vectors.hlc_vectors.total_order.unsorted.clone();
    raw_strings.sort();
    assert_eq!(raw_strings, vectors.hlc_vectors.total_order.expected_sorted);

    let mut parsed_hlcs: Vec<HlcTimestamp> = vectors
        .hlc_vectors
        .total_order
        .unsorted
        .iter()
        .map(|s| HlcTimestamp::parse(s).unwrap())
        .collect();
    parsed_hlcs.sort();
    let encoded_sorted: Vec<String> = parsed_hlcs.iter().map(HlcTimestamp::encode).collect();
    assert_eq!(encoded_sorted, vectors.hlc_vectors.total_order.expected_sorted);

    assert!(vectors.hlc_vectors.invalid_parses.len() >= 5);
    for invalid in &vectors.hlc_vectors.invalid_parses {
        assert!(
            HlcTimestamp::parse(invalid).is_none(),
            "expected HlcTimestamp::parse to reject '{invalid}'"
        );
    }

    assert!(vectors.feed_phase_offsets.len() >= 5);
    for case in &vectors.feed_phase_offsets {
        assert_eq!(
            feed_phase_offset_secs(&case.feed_url, case.poll_interval_mins),
            case.expected_phase_secs,
            "feed_phase_offset_secs mismatch for {} ({}m)",
            case.feed_url,
            case.poll_interval_mins
        );
    }

    assert!(vectors.backoff_schedules.len() >= 10);
    for case in &vectors.backoff_schedules {
        assert_eq!(
            target_poll_interval_secs(case.poll_interval_mins, case.consecutive_failures),
            case.expected_target_delay_secs,
            "target_poll_interval_secs mismatch for {}m, k={}",
            case.poll_interval_mins,
            case.consecutive_failures
        );
    }

    assert!(vectors.staggered_poll_schedules.len() >= 7);
    for case in &vectors.staggered_poll_schedules {
        assert_eq!(
            next_scheduled_poll_epoch_secs(
                &case.feed_url,
                case.poll_interval_mins,
                case.last_polled_epoch_secs,
                case.consecutive_failures,
            ),
            case.expected_next_due_epoch_secs,
            "next_scheduled_poll_epoch_secs mismatch for {} ({}m, lp={}, k={})",
            case.feed_url,
            case.poll_interval_mins,
            case.last_polled_epoch_secs,
            case.consecutive_failures
        );
    }

    assert!(vectors.throughput_ewma_steps.len() >= 5);
    for case in &vectors.throughput_ewma_steps {
        let actual = update_throughput_ewma(case.current_weight, case.sample_weight);
        assert!(
            (actual - case.expected_weight).abs() < 1e-9,
            "update_throughput_ewma({}, {}): got {}, expected {}",
            case.current_weight,
            case.sample_weight,
            actual,
            case.expected_weight
        );
    }
}

#[tokio::test]
async fn test_offline_peer_write_propagates_across_sync_seq_regardless_of_wall_clock() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let sync = db.sync();

    // Peer A wrote offline 2 years ago on a badly skewed wall clock (`t1`)
    let t1 = UtcDateTime::parse_rfc3339("2024-01-01T10:00:00Z").unwrap();
    let hlc_a = HlcTimestamp::from_datetime(t1, "peer-a").encode();

    // Peer B performs an initial sync FIRST, capturing monotonic `seq_b`
    let (init_b, _) = sync
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            device_name: Some("Phone B".to_owned()),
            network_tier: NetworkTier::Wifi,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let seq_b = init_b.sync_seq;

    let col_id = "11111111-2222-3333-4444-555555555555".to_owned();
    let movie_id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee".to_owned();
    sync.merge_peer_state(&PeerSyncRequest {
        peer_id: "peer-a".to_owned(),
        device_name: Some("Tablet A".to_owned()),
        network_tier: NetworkTier::Wifi,
        entries: vec![
            SyncEntryRecord {
                id: col_id.clone(),
                kind: EntryKind::Collection,
                title: "Sci-Fi Classics".to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(t1),
                updated_at: Some(t1),
                hlc: hlc_a.clone(),
                content: None,
                state: None,
                collection_spec: Some(SyncCollectionSpec {
                    slug: Some("sci-fi-classics".to_owned()),
                    role: CollectionRole::List,
                    rule_json: None,
                    color: None,
                }),
                feed_source: None,
            },
            SyncEntryRecord {
                id: movie_id.clone(),
                kind: EntryKind::Movie,
                title: "Solaris".to_owned(),
                creators: vec!["Andrei Tarkovsky".to_owned()],
                url: None,
                published_at: None,
                release_year: Some(1972),
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(t1),
                updated_at: Some(t1),
                hlc: hlc_a.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            },
        ],
        collection_entries: vec![SyncCollectionEntryRecord {
            collection_id: col_id.clone(),
            entry_id: movie_id.clone(),
            position: Some(1.0),
            added_at: t1,
            hlc: hlc_a,
        }],
        ..PeerSyncRequest::default()
    })
    .await
    .unwrap();

    // Peer B delta-syncs using `since_seq = seq_b` and receives Peer A's writes despite 2-year wall-clock skew!
    let (delta_b, _) = sync
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            device_name: Some("Phone B".to_owned()),
            network_tier: NetworkTier::Wifi,
            since_seq: seq_b,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(delta_b.entries.iter().any(|e| e.id == col_id && e.collection_spec.is_some()));
    assert!(delta_b.entries.iter().any(|e| e.id == movie_id && e.kind == EntryKind::Movie));
    assert!(
        delta_b
            .collection_entries
            .iter()
            .any(|ce| ce.collection_id == col_id && ce.entry_id == movie_id)
    );
}

#[tokio::test]
async fn test_deleting_inbox_item_or_feed_preserves_diary_and_rankings() {
    use crate::db::UpsertEntryInput;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/podcast.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Great Podcast"), None).await.unwrap();

    let ep_consumed_url = Url::parse("https://example.com/ep1").unwrap();
    let ep_consumed = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Episode 1 (Consumed)",
            url: &ep_consumed_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();

    let ep_unread_url = Url::parse("https://example.com/ep2").unwrap();
    let ep_unread = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Episode 2 (Unread)",
            url: &ep_unread_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();

    assert!(db.items().finish_reader_item(&ep_consumed.id, None).await.unwrap().is_some());

    let other_ep = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::PodcastEpisode),
            title: "Other Episode".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog()
        .append_comparison(None, &[vec![ep_consumed.id.clone()], vec![other_ep.id.clone()]], None)
        .await
        .unwrap();

    assert!(db.items().delete(&ep_consumed.id).await.unwrap());
    assert!(db.items().get(&ep_consumed.id).await.unwrap().is_none());
    let detail_after_item_del = db.catalog().get_entry_detail(&ep_consumed.id).await.unwrap();
    assert!(
        detail_after_item_del
            .unwrap()
            .log_history
            .iter()
            .any(|l| l.status == ConsumptionStatus::Consumed)
    );

    assert!(db.feeds().delete(&feed.id).await.unwrap());
    assert!(db.feeds().get(&feed.id).await.unwrap().is_none());
    assert!(db.items().get(&ep_unread.id).await.unwrap().is_none());
    assert!(db.catalog().get_entry_detail(&ep_unread.id).await.unwrap().is_none());

    let ep_detail = db.catalog().get_entry_detail(&ep_consumed.id).await.unwrap().unwrap();
    assert!(ep_detail.log_history.iter().any(|l| l.status == ConsumptionStatus::Consumed));
    assert!(db.catalog().get_entry_detail(&feed.id).await.unwrap().is_some());

    let resub = db
        .feeds()
        .create(FeedType::Rss, &feed_url, Some("Great Podcast Returns"), None)
        .await
        .unwrap();
    assert_eq!(resub.id, feed.id);
    assert!(resub.is_active);
}

#[tokio::test]
async fn test_peer_sync_preserves_single_consumption_log_and_never_auto_logs_bulk_archive() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/feed.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Blog"), None).await.unwrap();

    let ep_url = Url::parse("https://example.com/podcast-ep1").unwrap();
    let ep = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Podcast Ep 1",
            url: &ep_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();

    let bulk_url = Url::parse("https://example.com/bulk-article").unwrap();
    let bulk_art = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Bulk Archived Article",
            url: &bulk_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let t_android = UtcDateTime::parse_rfc3339("2026-11-20T09:12:34.567Z").unwrap();
    let hlc_android = HlcTimestamp::from_datetime(t_android, "phone-1").encode();
    let log_id = deterministic_consumption_log_id(&ep.id, t_android.timestamp_millis(), "consumed");

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            device_name: Some("Android".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                SyncEntryRecord {
                    id: ep.id.clone(),
                    kind: EntryKind::PodcastEpisode,
                    title: ep.title.clone(),
                    creators: Vec::new(),
                    url: Some(ep_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(t_android),
                    updated_at: Some(t_android),
                    hlc: hlc_android.clone(),
                    content: Some(SyncEntryContent {
                        content_type: ContentType::Audio,
                        content_html: None,
                        audio_url: Some("https://example.com/ep1.mp3".to_owned()),
                        video_url: None,
                        duration: Some(1800),
                    }),
                    state: Some(SyncEntryState {
                        inbox_state: InboxState::Unread,
                        read_at: None,
                        progress: 1.0,
                        interaction_updated_at: Some(t_android),
                        hlc: hlc_android.clone(),
                    }),
                    collection_spec: None,
                    feed_source: None,
                },
                SyncEntryRecord {
                    id: bulk_art.id.clone(),
                    kind: EntryKind::Article,
                    title: bulk_art.title.clone(),
                    creators: Vec::new(),
                    url: Some(bulk_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(t_android),
                    updated_at: Some(t_android),
                    hlc: hlc_android.clone(),
                    content: None,
                    state: Some(SyncEntryState {
                        inbox_state: InboxState::Dismissed,
                        read_at: Some(t_android),
                        progress: 0.95,
                        interaction_updated_at: Some(t_android),
                        hlc: hlc_android.clone(),
                    }),
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            consumption_log: vec![SyncConsumptionLogRecord {
                id: log_id.clone(),
                entry_id: ep.id.clone(),
                ts: t_android,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(t_android),
                hlc: hlc_android,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let ep_logs: Vec<_> = resp.consumption_log.iter().filter(|l| l.entry_id == ep.id).collect();
    assert_eq!(ep_logs.len(), 1);
    assert_eq!(ep_logs[0].id, log_id);
    assert!(!resp.consumption_log.iter().any(|l| l.entry_id == bulk_art.id));
}

#[tokio::test]
async fn test_peer_sync_referenced_entries_slug_collision_and_idempotent_stability() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/paged-feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Paged Podcast"), None).await.unwrap();

    let base_ts = UtcDateTime::parse_rfc3339("2026-07-01T12:00:00.000Z").unwrap();
    let mut created_ids = Vec::new();
    for idx in 0..3 {
        let ep_url = Url::parse(&format!("https://example.com/ep-{idx}")).unwrap();
        let ep = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: &format!("Episode {idx}"),
                url: &ep_url,
                author: Some("Host"),
                published_at: Some(base_ts),
                summary: Some("Episode summary"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        created_ids.push(ep.id);
    }

    // Log consumption on `created_ids[2]`, then update `created_ids[2]` AFTER the consumption_log row
    // so `entries.sync_seq` for `created_ids[2]` moves ahead of `consumption_log.sync_seq`!
    db.catalog()
        .log_consumption(&created_ids[2], ConsumptionStatus::Consumed, None, Some(base_ts))
        .await
        .unwrap();
    for idx in 0..4 {
        let _ = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Spacer Book {idx}"),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
    }
    assert!(db.items().archive(&created_ids[2]).await.unwrap());

    // Paginate from `since_seq = 0` in small pages; every page containing `consumption_log` for
    // `created_ids[2]` must already have `created_ids[2]` in `entries` (FK self-contained)!
    let mut seen_entries = HashSet::new();
    let mut cursor = 0;
    loop {
        let (page, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "peer-init".to_owned(),
                    since_seq: cursor,
                    ..PeerSyncRequest::default()
                },
                4,
            )
            .await
            .unwrap();
        for e in &page.entries {
            seen_entries.insert(e.id.clone());
        }
        for log in &page.consumption_log {
            assert!(
                seen_entries.contains(&log.entry_id),
                "Every sync page must materialize referenced entries before or alongside child consumption_log rows"
            );
        }
        cursor = page.sync_seq;
        if !page.has_more {
            break;
        }
    }

    // Manual collection slug collision: Peer A and Peer B create `"weekend-movies"` offline with distinct UUIDs
    let movie_a = "11111111-aaaa-4444-8888-111111111111".to_owned();
    let movie_b = "22222222-bbbb-4444-8888-222222222222".to_owned();
    let col_a = "aaaaaaaa-0000-4000-8000-aaaaaaaaaaaa".to_owned();
    let col_b = "bbbbbbbb-0000-4000-8000-bbbbbbbbbbbb".to_owned();
    let hlc_a = HlcTimestamp::from_datetime(base_ts, "peer-a").encode();
    let hlc_b =
        HlcTimestamp::from_datetime(base_ts + SignedDuration::from_secs(5), "peer-b").encode();

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![
                SyncEntryRecord {
                    id: col_a.clone(),
                    kind: EntryKind::Collection,
                    title: "Weekend Movies".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(base_ts),
                    updated_at: Some(base_ts),
                    hlc: hlc_a.clone(),
                    content: None,
                    state: None,
                    collection_spec: Some(SyncCollectionSpec {
                        slug: Some("weekend-movies".to_owned()),
                        role: CollectionRole::List,
                        rule_json: None,
                        color: None,
                    }),
                    feed_source: None,
                },
                SyncEntryRecord {
                    id: movie_a.clone(),
                    kind: EntryKind::Movie,
                    title: "Heat".to_owned(),
                    creators: vec!["Michael Mann".to_owned()],
                    url: None,
                    published_at: None,
                    release_year: Some(1995),
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(base_ts),
                    updated_at: Some(base_ts),
                    hlc: hlc_a.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: col_a.clone(),
                entry_id: movie_a.clone(),
                position: Some(1.0),
                added_at: base_ts,
                hlc: hlc_a,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let (slug_merged_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            entries: vec![
                SyncEntryRecord {
                    id: col_b.clone(),
                    kind: EntryKind::Collection,
                    title: "Weekend Movies".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: Some("From Peer B".to_owned()),
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(base_ts),
                    updated_at: Some(base_ts + SignedDuration::from_secs(5)),
                    hlc: hlc_b.clone(),
                    content: None,
                    state: None,
                    collection_spec: Some(SyncCollectionSpec {
                        slug: Some("  WEEKEND-MOVIES  ".to_owned()),
                        role: CollectionRole::List,
                        rule_json: None,
                        color: None,
                    }),
                    feed_source: None,
                },
                SyncEntryRecord {
                    id: movie_b.clone(),
                    kind: EntryKind::Movie,
                    title: "Collateral".to_owned(),
                    creators: vec!["Michael Mann".to_owned()],
                    url: None,
                    published_at: None,
                    release_year: Some(2004),
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(base_ts),
                    updated_at: Some(base_ts),
                    hlc: hlc_b.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: col_b,
                entry_id: movie_b.clone(),
                position: Some(2.0),
                added_at: base_ts,
                hlc: hlc_b,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        slug_merged_resp
            .collection_entries
            .iter()
            .any(|ce| ce.collection_id == col_a && ce.entry_id == movie_b),
        "Colliding manual collection slug must remap collection_entries onto existing collection_id"
    );
}

#[tokio::test]
async fn test_deleted_feed_with_history_hides_from_lists_and_inbox_sync_materializes_catalog_only_entry()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://podcast.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create(FeedType::Podcast, &feed_url, None, Some("Deep Tech Podcast"))
        .await
        .unwrap();
    let ep_url = Url::parse("https://podcast.example.com/ep-1").unwrap();
    let ep = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Episode 1",
            url: &ep_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&ep.id, ConsumptionStatus::Consumed, Some("Great episode"), None)
        .await
        .unwrap();

    assert!(db.feeds().delete(&feed.id).await.unwrap());
    let visible_lists = db.catalog().list_collections(false, false).await.unwrap();
    assert!(visible_lists.iter().all(|c| c.id != feed.id));

    let (sync_resp, _) = db.sync().merge_peer_state(&PeerSyncRequest::default()).await.unwrap();
    let synced_podcast =
        sync_resp.entries.iter().find(|e| e.id == feed.id).expect("podcast entry synced");
    assert_eq!(synced_podcast.kind, EntryKind::Podcast);
    assert!(synced_podcast.collection_spec.is_none());
    assert!(synced_podcast.feed_source.is_none());

    // Pre-existing catalog-only article entry materialized into Inbox on incoming `SyncEntryState`
    let pre_url = Url::parse("https://blog.example.com/preexisting-essay").unwrap();
    let pre_entry = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Article),
            title: "Preexisting Essay".to_owned(),
            url: Some(pre_url.to_string()),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&pre_entry.id).await.unwrap().is_none());

    let mobile_hlc = HlcTimestamp::from_datetime(UtcDateTime::now(), "peer-mobile").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-mobile".to_owned(),
            entries: vec![SyncEntryRecord {
                id: String::new(),
                kind: EntryKind::Article,
                title: "Preexisting Essay".to_owned(),
                creators: Vec::new(),
                url: Some(pre_url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: mobile_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>Essay body</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: None,
                    hlc: mobile_hlc,
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let materialized = db
        .items()
        .get(&pre_entry.id)
        .await
        .unwrap()
        .expect("Catalog-only entry must be materialized as an Inbox item on peer sync");
    assert_eq!(materialized.status, ItemStatus::Unread);
}

#[tokio::test]
async fn test_unicode_tags_membership_tombstones_and_mid_pagination_writes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let tag = db.tags().create("apfel", None).await.unwrap();
    assert!(db.tags().update(&tag.id, Some("Äpfel"), None).await.unwrap());

    let item_url = Url::parse("https://example.com/unicode-tag").unwrap();
    let initial_tags = vec!["Äpfel".to_owned()];
    let (item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &item_url,
            title: "Unicode Tag Test",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &initial_tags,
            found_in: None,
        })
        .await
        .unwrap();

    // Syncing `"äpfel"` from a peer maps to existing `"Äpfel"` tag without duplicating
    let mut peer_clock = HlcClock::new("peer-u", None);
    let t1_hlc = peer_clock
        .tick((UtcDateTime::now() + SignedDuration::from_secs(2)).timestamp_millis())
        .encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-u".to_owned(),
            entries: vec![make_tag_sync_entry("peer-local-apfel", "äpfel", None, &t1_hlc)],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: "peer-local-apfel".to_owned(),
                entry_id: item.id.clone(),
                position: None,
                added_at: UtcDateTime::now(),
                hlc: t1_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.tags().list().await.unwrap().len(), 1);

    // Repeat identical sync must NOT advance `sync_seq` on the server!
    let (before_repeat, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let seq_before = before_repeat.sync_seq;

    let (repeat_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-u".to_owned(),
            since_seq: seq_before,
            entries: vec![make_tag_sync_entry("peer-local-apfel", "äpfel", None, &t1_hlc)],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: "peer-local-apfel".to_owned(),
                entry_id: item.id.clone(),
                position: None,
                added_at: UtcDateTime::now(),
                hlc: t1_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(repeat_resp.sync_seq, seq_before, "No-op repeat sync must not bump sync_seq");
    assert!(repeat_resp.entries.is_empty());

    // Unstarring and untagging on server emit `collection_entry` tombstones via delta sync!
    assert!(
        db.items()
            .update(&item.id, None, Some(true), None, crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap()
    );
    let (after_star, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: seq_before,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        after_star
            .collection_entries
            .iter()
            .any(|ce| { ce.collection_id == STARRED_COLLECTION_ID && ce.entry_id == item.id })
    );

    assert!(
        db.items()
            .update(&item.id, None, Some(false), None, crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap()
    );
    assert!(db.tags().remove_from_item(&item.id, &tag.id).await.unwrap());
    let (after_unstar_untag, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: after_star.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(after_unstar_untag.tombstones.len(), 2);

    // Incoming tombstone for `"ÄPFEL"` with newer HLC deletes `"Äpfel"` tag
    let del_hlc = peer_clock
        .tick((UtcDateTime::now() + SignedDuration::from_secs(10)).timestamp_millis())
        .encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-u".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Tag,
                natural_key: "ÄPFEL".to_owned(),
                deleted_at: UtcDateTime::now() + SignedDuration::from_secs(10),
                hlc: del_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.tags().list().await.unwrap().len(), 0);

    // Mid-pagination write: catalog entry committed between page 1 and page 2 is delivered cleanly via `sync_seq`
    for idx in 0..3 {
        let mp_url = Url::parse(&format!("https://example.com/mp-{idx}")).unwrap();
        let mp_title = format!("MP {idx}");
        db.items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &mp_url,
                title: &mp_title,
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();
    }
    let (p1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-mp".to_owned(),
                since_seq: 0,
                ..PeerSyncRequest::default()
            },
            2,
        )
        .await
        .unwrap();
    assert!(p1.has_more);

    let mid_entry = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Concurrent Mid-Pagination Book".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let (p2, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-mp".to_owned(),
                since_seq: p1.sync_seq,
                ..PeerSyncRequest::default()
            },
            50,
        )
        .await
        .unwrap();
    assert!(!p2.has_more);
    assert!(p2.entries.iter().any(|e| e.id == mid_entry.id));
}

#[test]
fn test_sync_entry_state_defaults_missing_inbox_state_to_none() {
    let parsed: SyncEntryState =
        serde_json::from_str(r#"{"hlc":"001780000001000-0000-peer-android"}"#).unwrap();
    assert_eq!(parsed.inbox_state, InboxState::None);
    assert!((parsed.progress - 0.0).abs() < f64::EPSILON);
    assert_eq!(parsed.hlc, "001780000001000-0000-peer-android");
}

#[tokio::test]
async fn test_manual_item_tombstone_deletes_want_to_read_item() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url = Url::parse("https://example.com/saved-article").unwrap();
    let (saved, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url,
            title: "Saved WTR Article",
            summary: None,
            content_html: Some("<p>body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    assert_eq!(saved.inbox_state, InboxState::None);
    assert!(db.items().get(&saved.id).await.unwrap().is_some());

    let future_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let tomb_hlc = HlcTimestamp::from_datetime(future_ts, "peer-android").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-android".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, url.as_str()),
                deleted_at: future_ts,
                hlc: tomb_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(db.items().get(&saved.id).await.unwrap().is_none());
}

#[test]
fn test_hlc_drift_cap_and_saturation_without_wrap() {
    use roche_core::hlc::{MAX_CLOCK_DRIFT_MS, MAX_HLC_WALL_MS, resolve_or_synthesize_hlc};

    let now_ms: i64 = 1_794_920_000_000;
    let far_future = HlcTimestamp::new(now_ms + 365 * 86_400_000, 42, "skewed-peer");
    let mut clock = HlcClock::new("server", None);
    let witnessed = clock.witness(&far_future, now_ms);
    assert!(witnessed.wall_ms <= now_ms + MAX_CLOCK_DRIFT_MS);

    let now_dt = UtcDateTime::from_unix_millis(now_ms).unwrap();
    let resolved = resolve_or_synthesize_hlc(&far_future.encode(), None, now_dt, "skewed-peer");
    let parsed = HlcTimestamp::parse(&resolved).unwrap();
    assert_eq!(parsed.wall_ms, now_ms + MAX_CLOCK_DRIFT_MS);
    assert_eq!(parsed.counter, 0);

    // Saturation at MAX_HLC_WALL_MS with counter == u16::MAX must not wrap to 0
    let max_ts = HlcTimestamp::new(MAX_HLC_WALL_MS, u16::MAX, "server");
    let mut sat_clock = HlcClock::new("server", Some(&max_ts.encode()));
    let next = sat_clock.tick(MAX_HLC_WALL_MS);
    assert_eq!(next.wall_ms, MAX_HLC_WALL_MS);
    assert_eq!(next.counter, u16::MAX);

    let remote_max = HlcTimestamp::new(MAX_HLC_WALL_MS, u16::MAX, "peer-a");
    let next_w = sat_clock.witness(&remote_max, MAX_HLC_WALL_MS);
    assert_eq!(next_w.wall_ms, MAX_HLC_WALL_MS);
    assert_eq!(next_w.counter, u16::MAX);
}

#[tokio::test]
async fn test_collection_generator_tombstone_prevents_resurrection_and_syncs_deletion() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let col = db
        .catalog()
        .create_manual_collection(
            "Weekend Picks",
            Some("weekend-picks"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();

    db.catalog().set_collection_generator_enabled(&col.id, true).await.unwrap();
    assert_eq!(db.catalog().list_collection_generators(false).await.unwrap().len(), 1);

    let (before_del, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(db.catalog().remove_collection_generator(&col.id).await.unwrap());
    assert_eq!(db.catalog().list_collection_generators(false).await.unwrap().len(), 0);

    let (after_del, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: before_del.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(after_del.tombstones.iter().any(|t| {
        t.entity_type == ActivityEntityType::CollectionGenerator && t.natural_key == col.id
    }));

    // Stale incoming generator with older HLC must NOT resurrect deleted generator
    let stale_ts = UtcDateTime::now() - SignedDuration::from_mins(5);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "stale-peer").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale-peer".to_owned(),
            collection_generators: vec![crate::db::SyncCollectionGeneratorRecord {
                collection_id: col.id.clone(),
                enabled: true,
                current_entry_id: None,
                drawn_at: None,
                updated_at: stale_ts,
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.catalog().list_collection_generators(false).await.unwrap().len(), 0);

    // Newer incoming generator clears tombstone and restores generator
    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "peer-a").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            collection_generators: vec![crate::db::SyncCollectionGeneratorRecord {
                collection_id: col.id.clone(),
                enabled: true,
                current_entry_id: None,
                drawn_at: None,
                updated_at: newer_ts,
                hlc: newer_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.catalog().list_collection_generators(false).await.unwrap().len(), 1);

    // Incoming CollectionGenerator tombstone with even newer HLC deletes local generator
    let del_ts = UtcDateTime::now() + SignedDuration::from_secs(60);
    let del_hlc = HlcTimestamp::from_datetime(del_ts, "peer-b").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::CollectionGenerator,
                natural_key: col.id.clone(),
                deleted_at: del_ts,
                hlc: del_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.catalog().list_collection_generators(false).await.unwrap().len(), 0);
}

#[tokio::test]
async fn test_tag_unread_count_unified_and_entry_merge_bumps_log_sync_seq() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url = Url::parse("https://example.com/tagged-wtr").unwrap();
    let (item, tags) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url,
            title: "Tagged WTR",
            summary: None,
            content_html: Some("<p>hi</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &["essays".to_owned()],
            found_in: None,
        })
        .await
        .unwrap();
    assert_eq!(tags.len(), 1);
    let tag_id = &tags[0].id;
    assert_eq!(tags[0].unread_count, 1);
    assert_eq!(db.tags().get(tag_id).await.unwrap().unwrap().unread_count, 1);
    assert_eq!(db.tags().list().await.unwrap()[0].unread_count, 1);
    assert_eq!(db.tags().list_for_item(&item.id).await.unwrap()[0].unread_count, 1);

    // Entry merge must bump consumption_log.sync_seq via consumption_log_sync_seq_au
    let canon = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Canonical Film".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dup = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Duplicate Film".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let log = db
        .catalog()
        .log_consumption(&dup.id, ConsumptionStatus::Consumed, Some("Great"), None)
        .await
        .unwrap();

    let (before_merge, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    db.catalog().merge_entries(&dup.id, &canon.id).await.unwrap();

    let (after_merge, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "probe".to_owned(),
            since_seq: before_merge.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let expected_entry_id = canon.id.as_str();
    assert!(
        after_merge
            .consumption_log
            .iter()
            .any(|l| l.id == log.id && l.entry_id == expected_entry_id),
        "re-pointed consumption_log row must appear in incremental sync after entry merge"
    );
}

#[tokio::test]
async fn test_starred_batch_generator_rejected_and_collection_tombstone_enforced() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // #10: Reject attaching a generator to Starred in apply_batch
    let err = db
        .catalog()
        .apply_batch(&crate::db::CatalogBatchInput {
            generators: vec![crate::db::BatchGeneratorInput {
                collection_ref: "starred".to_owned(),
                enabled: Some(true),
                current_entry_ref: None,
                drawn_at: None,
            }],
            ..crate::db::CatalogBatchInput::default()
        })
        .await
        .unwrap_err();
    assert!(matches!(err, crate::db::DbError::InvalidInput(_)));

    // #11: Entry tombstone blocks stale manual collection resurrection
    let tomb_id = deterministic_system_collection_id("custom:deleted-list");
    let tomb_ts = UtcDateTime::now() + SignedDuration::from_secs(60);
    let tomb_hlc = HlcTimestamp::from_datetime(tomb_ts, "peer-a").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Entry,
                natural_key: tomb_id.clone(),
                deleted_at: tomb_ts,
                hlc: tomb_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let stale_ts = UtcDateTime::now() - SignedDuration::from_mins(5);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "peer-b").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            entries: vec![crate::db::SyncEntryRecord {
                id: tomb_id.clone(),
                kind: EntryKind::Collection,
                title: "Deleted List".to_owned(),
                creators: vec![],
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                merged_into_id: None,
                identifiers: vec![],
                content: None,
                state: None,
                collection_spec: Some(crate::db::SyncCollectionSpec {
                    slug: Some("deleted-list".to_owned()),
                    role: CollectionRole::List,
                    rule_json: None,
                    color: None,
                }),
                feed_source: None,
                created_at: Some(stale_ts),
                updated_at: Some(stale_ts),
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.catalog().get_collection_summary(&tomb_id).await.is_err());

    // #5: ItemRepo::delete preserves readable content when in a manual list
    let list_col = db
        .catalog()
        .create_manual_collection(
            "Reading List",
            Some("reading-list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let url = Url::parse("https://example.com/list-preserved").unwrap();
    let (saved, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url,
            title: "Preserved In List",
            summary: None,
            content_html: Some("<p>keep me</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&list_col.id, &saved.id, None).await.unwrap();
    assert!(db.items().delete(&saved.id).await.unwrap());
    let preserved_html: Option<Option<String>> =
        sqlx::query_scalar("SELECT content_html FROM entry_content WHERE entry_id = ?")
            .bind(&saved.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert_eq!(preserved_html, Some(Some("<p>keep me</p>".to_owned())));

    // #12: count_rankable_members matches actual member count
    assert_eq!(db.catalog().count_rankable_members(&list_col.id, false).await.unwrap(), 1);
}

#[tokio::test]
async fn test_peer_finish_draw_preserves_peer_next_draw_and_returns_conflict_winner() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let col = db
        .catalog()
        .create_manual_collection(
            "1001 Albums",
            Some("1001-albums"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();

    let mut album_ids = Vec::new();
    for title in ["Album A", "Album B", "Album C", "Album D"] {
        let entry = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: title.to_owned(),
                creators: vec!["Artist".to_owned()],
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().add_collection_entry(&col.id, &entry.id, None).await.unwrap();
        album_ids.push(entry.id);
    }

    // Initialize generator explicitly on Album A with an older timestamp so the peer's offline
    // finish (also earlier than server `now`) is strictly newer than the initial draw.
    let initial_ts = UtcDateTime::now() - SignedDuration::from_mins(10);
    db.catalog()
        .update_collection_generator(&col.id, Some(true), Some(&album_ids[0]), Some(initial_ts))
        .await
        .unwrap();
    let initial_hlc = HlcTimestamp::from_datetime(initial_ts, "server").encode();
    sqlx::query("UPDATE collection_generators SET updated_at = ?, hlc = ? WHERE collection_id = ?")
        .bind(initial_ts)
        .bind(&initial_hlc)
        .bind(&col.id)
        .execute(db.pool())
        .await
        .unwrap();

    // Peer finished Album A 2 minutes ago (earlier than server `now`!) and drew Album B.
    let peer_finish_ts = UtcDateTime::now() - SignedDuration::from_mins(2);
    let peer_log_hlc = HlcTimestamp::from_datetime(peer_finish_ts, "android").encode();
    let peer_gen_hlc =
        HlcTimestamp::from_datetime(peer_finish_ts + SignedDuration::from_millis(1), "android")
            .encode();

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer".to_owned(),
            consumption_log: vec![crate::db::SyncConsumptionLogRecord {
                id: "log-finish-a".to_owned(),
                entry_id: album_ids[0].clone(),
                ts: peer_finish_ts,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(peer_finish_ts),
                hlc: peer_log_hlc,
            }],
            collection_generators: vec![crate::db::SyncCollectionGeneratorRecord {
                collection_id: col.id.clone(),
                enabled: true,
                current_entry_id: Some(album_ids[1].clone()),
                drawn_at: Some(peer_finish_ts),
                updated_at: peer_finish_ts,
                hlc: peer_gen_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Server must NOT have prematurely drawn a different album during consumption_log merge;
    // it must adopt the peer's Album B draw.
    let gen_after = db.catalog().get_collection_generator(&col.id).await.unwrap();
    assert_eq!(
        gen_after.current_entry.as_ref().map(|e| e.id.as_str()),
        Some(album_ids[1].as_str()),
        "server must preserve the peer's drawn entry instead of advancing with server `now`"
    );

    // Now a second peer with an already up-to-date `since_seq` sends a stale generator pointing
    // at Album C with an older HLC. Server must keep Album B AND echo it back in the response so
    // the stale peer converges.
    let stale_ts = peer_finish_ts - SignedDuration::from_secs(30);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "stale-peer").encode();
    let (conflict_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale-peer".to_owned(),
            since_seq: resp.sync_seq,
            collection_generators: vec![crate::db::SyncCollectionGeneratorRecord {
                collection_id: col.id.clone(),
                enabled: true,
                current_entry_id: Some(album_ids[2].clone()),
                drawn_at: Some(stale_ts),
                updated_at: stale_ts,
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let returned = conflict_resp
        .collection_generators
        .iter()
        .find(|g| g.collection_id == col.id)
        .expect("server must return winning generator when rejecting a stale differing draw");
    assert_eq!(returned.current_entry_id.as_deref(), Some(album_ids[1].as_str()));
    assert_eq!(returned.hlc, peer_gen_hlc);
}

#[test]
fn test_staggered_phase_distribution_and_zero_post_refresh_all_pileup() {
    let refresh_all_ts = 1_700_000_000_i64;
    let interval_mins = 30_i64;
    let interval_secs = interval_mins * 60;
    let min_gap = 120_i64;

    let mut phase_buckets = [0usize; 6]; // 5-minute buckets across 30m
    let mut due_buckets = [0usize; 6];

    for idx in 0..120 {
        let url = format!("https://feeds.example.org/blog-{idx}/rss.xml");
        let phase = feed_phase_offset_secs(&url, interval_mins);
        assert!((0..interval_secs).contains(&phase));
        let p_bucket = usize::try_from(phase / 300).unwrap();
        phase_buckets[p_bucket] += 1;

        // Post-Refresh-All at `refresh_all_ts`: every feed must land in [T + 2m, T + 32m)
        // on its exact permanent phase slot, eliminating synchronized pileups at T + 30m.
        let next_due = next_scheduled_poll_epoch_secs(&url, interval_mins, refresh_all_ts, 0);
        assert!(
            next_due >= refresh_all_ts + min_gap
                && next_due < refresh_all_ts + min_gap + interval_secs,
            "next_due={next_due} outside [T+2m, T+32m) for {url}"
        );
        assert_eq!(next_due.rem_euclid(interval_secs), phase);
        let offset_from_earliest = next_due - (refresh_all_ts + min_gap);
        let d_bucket = usize::try_from(offset_from_earliest / 300).unwrap();
        due_buckets[d_bucket] += 1;

        // Steady-state on-phase poll (5s after phase slot) advances by exactly 1 interval.
        let steady_next = next_scheduled_poll_epoch_secs(&url, interval_mins, next_due + 5, 0);
        assert_eq!(steady_next, next_due + interval_secs);
    }

    for (b, count) in phase_buckets.iter().enumerate() {
        assert!(*count >= 8, "Phase bucket {b} under-populated ({count}/120)");
    }
    for (b, count) in due_buckets.iter().enumerate() {
        assert!(*count >= 8, "Post-Refresh-All bucket {b} under-populated ({count}/120)");
    }

    // Phase-aligned HRW epoch keeps the same winner across the entire [slot_start, slot_start + interval)
    // window even when crossing a wall-clock `:00` / `:30` boundary!
    let url = "https://blog.rust-lang.org/feed.xml";
    let phase = feed_phase_offset_secs(url, 30);
    assert!(phase > 0 && phase < 1800);
    let slot_start = next_phase_slot_at_or_after(1_700_000_000, phase, 1800);
    let base_dt = UtcDateTime::from_unix_secs(slot_start).unwrap();
    let peers = vec![
        PeerNode {
            peer_id: "server".to_owned(),
            device_name: "Server".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: base_dt,
        },
        PeerNode {
            peer_id: "android-pixel".to_owned(),
            device_name: "Pixel".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: base_dt,
        },
        PeerNode {
            peer_id: "android-tablet".to_owned(),
            device_name: "Tablet".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: base_dt,
        },
    ];
    let expected_winner =
        select_feed_poller(&peers, url, 30, base_dt, None, None, None, None).unwrap();
    for delta in [1_i64, 60, 600, 1200, 1799] {
        let t = UtcDateTime::from_unix_secs(slot_start + delta).unwrap();
        let fresh_peers: Vec<PeerNode> = peers
            .iter()
            .cloned()
            .map(|mut p| {
                p.last_seen_at = t;
                p
            })
            .collect();
        let winner = select_feed_poller(&fresh_peers, url, 30, t, None, None, None, None);
        assert_eq!(
            winner,
            Some(expected_winner),
            "HRW winner flipped mid-slot at +{delta}s from slot_start"
        );
    }
}

#[test]
fn test_exponential_backoff_cap_and_cross_peer_rescue_prevents_ping_pong() {
    // 30m feed progression: 1h, 2h, 4h, 8h, 16h, 24h cap
    let expected_30m = [1800, 3600, 7200, 14400, 28800, 57600, 86400, 86400];
    for (k, &exp) in expected_30m.iter().enumerate() {
        assert_eq!(target_poll_interval_secs(30, i64::try_from(k).unwrap()), exp);
    }
    // 24h (1440m) feed: 48h, 96h (4x cap), 96h
    assert_eq!(target_poll_interval_secs(1440, 0), 86_400);
    assert_eq!(target_poll_interval_secs(1440, 1), 172_800);
    assert_eq!(target_poll_interval_secs(1440, 2), 345_600);
    assert_eq!(target_poll_interval_secs(1440, 5), 345_600);
    // 48h (2880m) feed hits 7-day absolute cap
    assert_eq!(target_poll_interval_secs(2880, 1), 345_600);
    assert_eq!(target_poll_interval_secs(2880, 2), ABSOLUTE_MAX_BACKOFF_SECS);

    let url = Url::parse("https://broken.example.org/rss.xml").unwrap();
    let phase = feed_phase_offset_secs(url.as_str(), 30);
    let slot_start = next_phase_slot_at_or_after(1_700_000_000, phase, 1800);
    let last_polled = UtcDateTime::from_unix_secs(slot_start).unwrap();
    let now = UtcDateTime::from_unix_secs(slot_start + 60).unwrap();
    let peers = vec![
        PeerNode {
            peer_id: "server".to_owned(),
            device_name: "Server".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: now,
        },
        PeerNode {
            peer_id: "android-1".to_owned(),
            device_name: "Phone".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: now,
        },
    ];

    // Failure #1 by `server`: `android-1` gets immediate cross-peer rescue; `server` backs off.
    let fail1 = Feed {
        id: deterministic_feed_id(url.as_str()),
        feed_type: FeedType::Rss,
        url: url.clone(),
        site_url: None,
        title: Some("Broken".to_owned()),
        description: None,
        thumbnail_url: None,
        language: None,
        poll_interval: 30,
        last_polled: Some(last_polled),
        last_polled_by: Some("server".to_owned()),
        last_error: Some("HTTP 500".to_owned()),
        last_error_by: Some("server".to_owned()),
        consecutive_failures: 1,
        is_active: true,
        include_shorts: false,
        fetch_full_content: false,
        show_in_inbox: true,
        podcast_settings: crate::domain::PodcastFeedSettings::default(),
        created_at: last_polled,
        unread_count: 0,
        consumed_count: 0,
        entry_count: 0,
        latest_entry_at: None,
    };
    assert!(!should_peer_poll_feed("server", &peers, &fail1, now));
    assert!(should_peer_poll_feed("android-1", &peers, &fail1, now));

    // Failure #2 after `android-1` ALSO failed: immediate cross-peer rescue MUST STOP for BOTH peers!
    let fail2 = Feed {
        last_polled: Some(now),
        last_error_by: Some("android-1".to_owned()),
        consecutive_failures: 2,
        ..fail1
    };
    let check_1m_later = UtcDateTime::from_unix_secs(now.timestamp_secs() + 60).unwrap();
    let fresh_peers_1m: Vec<PeerNode> = peers
        .iter()
        .cloned()
        .map(|mut p| {
            p.last_seen_at = check_1m_later;
            p
        })
        .collect();
    assert!(!should_peer_poll_feed("server", &fresh_peers_1m, &fail2, check_1m_later));
    assert!(!should_peer_poll_feed("android-1", &fresh_peers_1m, &fail2, check_1m_later));

    // Still backed off at +70m (2x interval < 2h target delay; must NOT prematurely overdue-rescue!).
    let due_at_k2 = next_scheduled_poll_epoch_secs(url.as_str(), 30, now.timestamp_secs(), 2);
    let before_due = UtcDateTime::from_unix_secs(due_at_k2 - 60).unwrap();
    assert!(before_due.timestamp_secs() - now.timestamp_secs() > 3600);
    let fresh_peers_before: Vec<PeerNode> = peers
        .iter()
        .cloned()
        .map(|mut p| {
            p.last_seen_at = before_due;
            p
        })
        .collect();
    assert!(!should_peer_poll_feed("server", &fresh_peers_before, &fail2, before_due));
    assert!(!should_peer_poll_feed("android-1", &fresh_peers_before, &fail2, before_due));

    // At `due_at_k2`, exactly one peer claims the retry; at `due_at_k2 + 30m`, either peer can rescue.
    let at_due = UtcDateTime::from_unix_secs(due_at_k2).unwrap();
    let fresh_peers_due: Vec<PeerNode> = peers
        .iter()
        .cloned()
        .map(|mut p| {
            p.last_seen_at = at_due;
            p
        })
        .collect();
    let server_polls_due = should_peer_poll_feed("server", &fresh_peers_due, &fail2, at_due);
    let android_polls_due = should_peer_poll_feed("android-1", &fresh_peers_due, &fail2, at_due);
    assert_ne!(
        server_polls_due, android_polls_due,
        "Exactly one peer should own the backed-off retry at due_at"
    );

    let overdue_rescue_time = UtcDateTime::from_unix_secs(due_at_k2 + 1800).unwrap();
    let fresh_peers_overdue: Vec<PeerNode> = peers
        .iter()
        .cloned()
        .map(|mut p| {
            p.last_seen_at = overdue_rescue_time;
            p
        })
        .collect();
    assert!(should_peer_poll_feed("server", &fresh_peers_overdue, &fail2, overdue_rescue_time));
    assert!(should_peer_poll_feed("android-1", &fresh_peers_overdue, &fail2, overdue_rescue_time));
}

#[tokio::test]
async fn test_peer_sync_consecutive_failures_normalization_and_remote_unarchive_reset() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://sync-backoff.example.org/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Backoff Feed"), None).await.unwrap();
    let base_ts = crate::util::clock::now_utc();
    let hlc1 =
        HlcTimestamp::from_datetime(base_ts + SignedDuration::from_secs(5), "phone-1").encode();

    // 1. Wire backwards-compat: deserialize raw JSON `SyncFeedSource` OMITTING `"consecutive_failures"`
    //    from a pre-upgrade peer with non-blank `last_error` -> serde defaults to 0, server normalizes
    //    to 1 on merge and echoes 1 back.
    let t1 = base_ts + SignedDuration::from_secs(5);
    let legacy_fs_json = serde_json::json!({
        "feed_url": feed_url.as_str(),
        "source_type": "rss",
        "feed_title": "Backoff Feed",
        "language": "en",
        "poll_interval": 30,
        "is_active": true,
        "last_polled_at": t1.to_rfc3339(),
        "last_polled_by": "phone-1",
        "last_error": "HTTP 503",
        "last_error_by": "phone-1",
        "hlc": hlc1
    })
    .to_string();
    let legacy_fs: SyncFeedSource = serde_json::from_str(&legacy_fs_json).unwrap();
    assert_eq!(legacy_fs.consecutive_failures, 0, "Omitted JSON field must deserialize to 0");
    let mut legacy_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Rss,
        Some("Backoff Feed"),
        None,
        true,
        Some(t1),
        Some("phone-1"),
        &hlc1,
    );
    legacy_entry.feed_source = Some(legacy_fs);
    let (resp1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            entries: vec![legacy_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let fs1 = resp1.entries.iter().find(|e| e.id == feed.id).unwrap().feed_source.as_ref().unwrap();
    assert_eq!(fs1.consecutive_failures, 1);

    // 2. Peer sends over-cap `consecutive_failures = 99` -> clamped to MAX_CONSECUTIVE_FAILURES (20).
    let t2 = base_ts + SignedDuration::from_secs(10);
    let mut cap_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Rss,
        Some("Backoff Feed"),
        None,
        true,
        Some(t2),
        Some("phone-1"),
        &hlc1,
    );
    if let Some(ref mut fs) = cap_entry.feed_source {
        fs.last_error = Some("HTTP 503".to_owned());
        fs.last_error_by = Some("phone-1".to_owned());
        fs.consecutive_failures = 99;
    }
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            since_seq: resp1.sync_seq,
            entries: vec![cap_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().consecutive_failures,
        MAX_CONSECUTIVE_FAILURES
    );

    // 3. Archive locally, then remote peer unarchives with newer config HLC and cleared error
    //    (without a newer `last_polled_at`) -> server clears stale failure state!
    assert!(db.feeds().archive(&feed.id).await.unwrap());
    let unarchive_hlc =
        HlcTimestamp::from_datetime(base_ts + SignedDuration::from_mins(2), "phone-1").encode();
    let unarchive_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Rss,
        Some("Backoff Feed"),
        None,
        true,
        Some(t2),
        Some("phone-1"),
        &unarchive_hlc,
    );
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            entries: vec![unarchive_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let unarchived = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert!(unarchived.is_active);
    assert_eq!(unarchived.consecutive_failures, 0);
    assert!(unarchived.last_error.is_none());
    assert!(unarchived.last_error_by.is_none());
}

#[tokio::test]
async fn test_migration_017_backfill_and_trigger_hlc_separation() {
    use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};

    let temp_dir =
        std::env::temp_dir().join(format!("roche-v017-mig-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // Apply migrations ONLY up to version 16
    let opts =
        SqliteConnectOptions::new().filename(&db_path).create_if_missing(true).foreign_keys(true);
    let pre_pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.unwrap();
    let mut migrator = sqlx::migrate!("./migrations");
    migrator.migrations.to_mut().retain(|m| m.version <= 16);
    migrator.run(&pre_pool).await.unwrap();

    let healthy_id = deterministic_feed_id("https://healthy.example.org/rss.xml");
    let failing_id = deterministic_feed_id("https://failing.example.org/rss.xml");
    for (id, url, err, err_by) in [
        (&healthy_id, "https://healthy.example.org/rss.xml", None, None),
        (&failing_id, "https://failing.example.org/rss.xml", Some("HTTP 503"), Some("server")),
    ] {
        sqlx::query("INSERT INTO entries (id, kind, title) VALUES (?, 'publication', ?)")
            .bind(id)
            .bind(url)
            .execute(&pre_pool)
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, mode, collection_role, show_in_lists)
             VALUES (?, 'feed', 'feed', 0)",
        )
        .bind(id)
        .execute(&pre_pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO feed_sources
             (collection_id, feed_url, source_type, poll_interval, is_active, last_error, last_error_by)
             VALUES (?, ?, 'rss', 30, 1, ?, ?)",
        )
        .bind(id)
        .bind(url)
        .bind(err)
        .bind(err_by)
        .execute(&pre_pool)
        .await
        .unwrap();
    }

    let failing_hlc_before: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&failing_id)
            .fetch_one(&pre_pool)
            .await
            .unwrap();
    pre_pool.close().await;

    // Connect with `Db::connect` to apply migration 017
    let db = Db::connect(&db_path).await.unwrap();
    let healthy = db.feeds().get(&healthy_id).await.unwrap().unwrap();
    let failing = db.feeds().get(&failing_id).await.unwrap().unwrap();
    assert_eq!(healthy.consecutive_failures, 0);
    assert_eq!(failing.consecutive_failures, 1);

    let (hlc_after_mig, seq_before): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&failing_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(hlc_after_mig, failing_hlc_before, "Migration 017 must not bump config HLC");

    // Updating ONLY `consecutive_failures` bumps `entries.sync_seq` WITHOUT bumping `feed_sources.hlc`
    sqlx::query("UPDATE feed_sources SET consecutive_failures = 2 WHERE collection_id = ?")
        .bind(&failing_id)
        .execute(db.pool())
        .await
        .unwrap();
    let (hlc_after_bump, seq_after): (String, i64) = sqlx::query_as(
        "SELECT fs.hlc, e.sync_seq
         FROM feed_sources fs
         JOIN entries e ON e.id = fs.collection_id
         WHERE fs.collection_id = ?",
    )
    .bind(&failing_id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(hlc_after_bump, failing_hlc_before, "Backoff telemetry must not bump config HLC");
    assert!(seq_after > seq_before, "Updating consecutive_failures must bump entries.sync_seq");

    // CHECK constraint rejects negative consecutive_failures
    let neg_res =
        sqlx::query("UPDATE feed_sources SET consecutive_failures = -1 WHERE collection_id = ?")
            .bind(&failing_id)
            .execute(db.pool())
            .await;
    assert!(neg_res.is_err(), "CHECK (consecutive_failures >= 0) must reject negative values");

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
async fn test_manual_wtr_and_feed_items_cannot_resurrect_past_item_tombstones() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url = Url::parse("https://example.com/manual-wtr-item").unwrap();
    let (saved, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &url,
            title: "Manual WTR Item",
            summary: None,
            content_html: Some("<p>saved body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    assert_eq!(saved.inbox_state, InboxState::None);
    assert!(db.items().delete(&saved.id).await.unwrap());
    assert!(db.items().get(&saved.id).await.unwrap().is_none());

    let stale_ts = UtcDateTime::now() - SignedDuration::from_mins(10);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "peer-stale").encode();

    // 1. Stale manual/WTR item carrying `InboxState::None` + content must NOT resurrect
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: saved.id.clone(),
                kind: EntryKind::Article,
                title: "Manual WTR Item".to_owned(),
                creators: Vec::new(),
                url: Some(url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(stale_ts),
                updated_at: Some(stale_ts),
                hlc: stale_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>stale body</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::None,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(stale_ts),
                    hlc: stale_hlc.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&saved.id).await.unwrap().is_none());
    let entry_exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ?")
        .bind(&saved.id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(entry_exists.is_none());

    // 2. Stale content-only record (state = None, content = Some) must also be suppressed
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: saved.id.clone(),
                kind: EntryKind::Article,
                title: "Manual WTR Item".to_owned(),
                creators: Vec::new(),
                url: Some(url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(stale_ts),
                updated_at: Some(stale_ts),
                hlc: stale_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>stale content-only</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&saved.id).await.unwrap().is_none());

    // 3. Stale feed-scoped item sent WITHOUT `collection_entries` (`resolved_feed_url == None`)
    // must still match its feed-scoped tombstone via deterministic item ID.
    let feed_url = Url::parse("https://example.com/feed-for-tomb.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Tomb Feed"), None).await.unwrap();
    let post_url = Url::parse("https://example.com/feed-post-1").unwrap();
    let feed_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Post 1",
            url: &post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert!(db.items().delete(&feed_item.id).await.unwrap());
    assert!(db.items().get(&feed_item.id).await.unwrap().is_none());

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: feed_item.id.clone(),
                kind: EntryKind::Article,
                title: "Feed Post 1".to_owned(),
                creators: Vec::new(),
                url: Some(post_url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(stale_ts),
                updated_at: Some(stale_ts),
                hlc: stale_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>stale feed body</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::None,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(stale_ts),
                    hlc: stale_hlc.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&feed_item.id).await.unwrap().is_none());

    // 4. Stale manual item WITH catalog metadata preserves metadata without resurrecting
    // `entry_state` or `entry_content` as a live reader item.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: saved.id.clone(),
                kind: EntryKind::Article,
                title: "Manual WTR Item".to_owned(),
                creators: Vec::new(),
                url: Some(url.to_string()),
                published_at: None,
                release_year: Some(2025),
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(stale_ts),
                updated_at: Some(stale_ts),
                hlc: stale_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>should stay suppressed</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::None,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(stale_ts),
                    hlc: stale_hlc,
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&saved.id).await.unwrap().is_none());

    // 5. Newer manual item clears the `manual\0` tombstone and resurrects cleanly
    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "peer-fresh").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-fresh".to_owned(),
            entries: vec![SyncEntryRecord {
                id: saved.id.clone(),
                kind: EntryKind::Article,
                title: "Manual WTR Item Resurrected".to_owned(),
                creators: Vec::new(),
                url: Some(url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(newer_ts),
                updated_at: Some(newer_ts),
                hlc: newer_hlc.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>fresh body</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::None,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(newer_ts),
                    hlc: newer_hlc,
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.items().get(&saved.id).await.unwrap().is_some());
    let tomb_left: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ?",
    )
    .bind(item_natural_key(None, url.as_str()))
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(tomb_left.is_none());
}

#[tokio::test]
async fn test_renamed_tag_sync_updates_in_place_without_duplication() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let old_color = crate::db::HexColor::parse("#112233").unwrap();
    let tag = db.tags().create("OldTopic", Some(&old_color)).await.unwrap();
    let item_url = Url::parse("https://example.com/tagged-article").unwrap();
    let (item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &item_url,
            title: "Tagged Article",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    db.tags().add_to_item(&item.id, &tag.id).await.unwrap();

    // Stale rename must be ignored
    let stale_ts = UtcDateTime::now() - SignedDuration::from_mins(10);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "peer-stale").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![make_tag_sync_entry(&tag.id, "IgnoredName", Some("#999999"), &stale_hlc)],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let tags_after_stale = db.tags().list().await.unwrap();
    assert_eq!(tags_after_stale.len(), 1);
    assert_eq!(tags_after_stale[0].name, "OldTopic");

    // Newer rename with the original tag ID updates title, slug, color, and entry_identifiers in-place
    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "peer-rename").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-rename".to_owned(),
            entries: vec![make_tag_sync_entry(&tag.id, "NewTopic", Some("#445566"), &newer_hlc)],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let tags_after_rename = db.tags().list().await.unwrap();
    assert_eq!(tags_after_rename.len(), 1, "renaming a tag over sync must not create a duplicate");
    assert_eq!(tags_after_rename[0].id, tag.id);
    assert_eq!(tags_after_rename[0].name, "NewTopic");
    assert_eq!(tags_after_rename[0].color, Some(crate::db::HexColor::parse("#445566").unwrap()));

    let slug: Option<String> =
        sqlx::query_scalar("SELECT slug FROM collection_specs WHERE collection_id = ?")
            .bind(&tag.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(slug.as_deref(), Some("tag:newtopic"));

    let ident_vals: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE scheme = 'tag' AND entry_id = ?",
    )
    .bind(&tag.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(ident_vals, vec!["newtopic".to_owned()]);

    let item_tags = db.tags().list_for_item(&item.id).await.unwrap();
    assert_eq!(item_tags.len(), 1);
    assert_eq!(item_tags[0].name, "NewTopic");
}

#[tokio::test]
async fn test_collection_entry_tombstone_clears_or_redraws_dangling_generator() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let col = db
        .catalog()
        .create_manual_collection(
            "Sync Gen Pool",
            Some("sync-gen-pool"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let book_a = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book A".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let book_b = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book B".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&col.id, &book_a.id, None).await.unwrap();
    db.catalog().add_collection_entry(&col.id, &book_b.id, None).await.unwrap();
    db.catalog()
        .update_collection_generator(&col.id, Some(true), Some(&book_a.id), None)
        .await
        .unwrap();

    // Incoming CollectionEntry tombstone removes Book A -> generator must redraw Book B
    let first_delete_ts = UtcDateTime::now() + SignedDuration::from_secs(20);
    let first_delete_hlc = HlcTimestamp::from_datetime(first_delete_ts, "peer-a").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::CollectionEntry,
                natural_key: collection_entry_natural_key(&col.id, &book_a.id),
                deleted_at: first_delete_ts,
                hlc: first_delete_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_a = db.catalog().get_collection_generator(&col.id).await.unwrap();
    assert_eq!(after_a.current_entry.as_ref().map(|e| e.id.as_str()), Some(book_b.id.as_str()));

    // Incoming CollectionEntry tombstone removes Book B (last entry) -> generator must clear to None
    let second_delete_ts = UtcDateTime::now() + SignedDuration::from_secs(40);
    let second_delete_hlc = HlcTimestamp::from_datetime(second_delete_ts, "peer-a").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::CollectionEntry,
                natural_key: collection_entry_natural_key(&col.id, &book_b.id),
                deleted_at: second_delete_ts,
                hlc: second_delete_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_b = db.catalog().get_collection_generator(&col.id).await.unwrap();
    assert!(after_b.current_entry.is_none());
}

#[tokio::test]
async fn test_generator_noop_sync_does_not_bump_sync_seq_or_overwrite_hlc() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let col = db
        .catalog()
        .create_manual_collection("Noop Gen", Some("noop-gen"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let book_a = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book A".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&col.id, &book_a.id, None).await.unwrap();
    db.catalog()
        .update_collection_generator(&col.id, Some(true), Some(&book_a.id), None)
        .await
        .unwrap();

    // Store a Z-formatted timestamp & explicit peer HLC so naive re-binding (+00:00) would trip the AU trigger
    let local_ts = UtcDateTime::now() - SignedDuration::from_mins(1);
    let local_hlc = HlcTimestamp::from_datetime(local_ts, "peer-winner").encode();
    let z_formatted = local_ts.to_rfc3339_secs();
    sqlx::query("UPDATE collection_generators SET updated_at = ?, hlc = ? WHERE collection_id = ?")
        .bind(&z_formatted)
        .bind(&local_hlc)
        .bind(&col.id)
        .execute(db.pool())
        .await
        .unwrap();

    let (seq_before, hlc_before): (i64, String) =
        sqlx::query_as("SELECT sync_seq, hlc FROM collection_generators WHERE collection_id = ?")
            .bind(&col.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(hlc_before, local_hlc);

    // Stale incoming generator with older HLC and identical (enabled, current_entry_id)
    let stale_ts = local_ts - SignedDuration::from_mins(5);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "peer-stale").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            collection_generators: vec![crate::db::SyncCollectionGeneratorRecord {
                collection_id: col.id.clone(),
                enabled: true,
                current_entry_id: Some(book_a.id.clone()),
                drawn_at: Some(stale_ts),
                updated_at: stale_ts,
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let (seq_after, hlc_after): (i64, String) =
        sqlx::query_as("SELECT sync_seq, hlc FROM collection_generators WHERE collection_id = ?")
            .bind(&col.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(seq_after, seq_before, "stale no-op generator sync must not bump sync_seq");
    assert_eq!(hlc_after, hlc_before, "stale no-op generator sync must not overwrite hlc");
}

#[tokio::test]
async fn test_consumption_log_tombstone_cleared_on_newer_sync_resurrection() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let book = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Resurrected Log Book".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let log_id = "custom-log-id-123";
    let tomb_ts = UtcDateTime::now();
    let tomb_hlc = HlcTimestamp::from_datetime(tomb_ts, "peer-del").encode();

    // Apply incoming ConsumptionLog tombstone
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-del".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::ConsumptionLog,
                natural_key: log_id.to_owned(),
                deleted_at: tomb_ts,
                hlc: tomb_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Stale log must remain suppressed and tombstone must remain present
    let stale_ts = tomb_ts - SignedDuration::from_secs(30);
    let stale_hlc = HlcTimestamp::from_datetime(stale_ts, "peer-stale").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            consumption_log: vec![crate::db::SyncConsumptionLogRecord {
                id: log_id.to_owned(),
                entry_id: book.id.clone(),
                ts: stale_ts,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(stale_ts),
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let log_exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM consumption_log WHERE id = ?")
        .bind(log_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(log_exists.is_none());

    // Newer log resurrects row AND clears the ConsumptionLog tombstone
    let newer_ts = tomb_ts + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "peer-new").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-new".to_owned(),
            consumption_log: vec![crate::db::SyncConsumptionLogRecord {
                id: log_id.to_owned(),
                entry_id: book.id.clone(),
                ts: newer_ts,
                status: ConsumptionStatus::Consumed,
                notes: Some("Logged again".to_owned()),
                created_at: Some(newer_ts),
                hlc: newer_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let resurrected: Option<i64> = sqlx::query_scalar("SELECT 1 FROM consumption_log WHERE id = ?")
        .bind(log_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(resurrected.is_some());

    let tomb_remaining: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'consumption_log' AND natural_key = ?",
    )
    .bind(log_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(
        tomb_remaining.is_none(),
        "ConsumptionLog tombstone must be cleared on newer resurrection"
    );
}

#[tokio::test]
async fn test_graph_tombstones_resolve_remapped_ids_in_same_sync_batch() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    // Verify retired 1001_albums placeholder UUID is no longer protected
    assert!(
        !is_protected_system_collection_id("9eb44de7-bdfb-5bea-85d1-be913c542d8b"),
        "retired 1001_albums placeholder must not be protected after migration 013"
    );

    let list = catalog
        .create_manual_collection(
            "Weekend Watch",
            Some("weekend_watch"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let canon = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            release_year: Some(1979),
            identifiers: vec![crate::db::EntryIdentifier {
                scheme: "imdb".to_owned(),
                value: "tt0079944".to_owned(),
            }],
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let dup = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker (Dup)".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.add_collection_entry(&list.id, &canon.id, None).await.unwrap();
    catalog.update_collection_generator(&list.id, Some(true), Some(&canon.id), None).await.unwrap();

    // A peer sends in ONE batch:
    //  1. `dup` merged into `canon` (populating `id_resolver` during `merge_incoming_entries_in_tx`)
    //  2. `CollectionEntry` tombstone referencing `(list_alias -> list.id, dup.id)`
    //  3. `CollectionGenerator` tombstone referencing a remapped manual collection alias
    let future_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let merge_hlc = HlcTimestamp::from_datetime(future_ts, "peer-merge").encode();
    let tomb_hlc =
        HlcTimestamp::from_datetime(future_ts + SignedDuration::from_secs(5), "peer-merge")
            .encode();
    let list_alias_id = "peer-local-weekend-watch-alias";

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-merge".to_owned(),
            entries: vec![
                SyncEntryRecord {
                    id: list_alias_id.to_owned(),
                    kind: EntryKind::Collection,
                    title: "Weekend Watch".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(future_ts),
                    updated_at: Some(future_ts),
                    hlc: merge_hlc.clone(),
                    content: None,
                    state: None,
                    collection_spec: Some(SyncCollectionSpec {
                        slug: Some("weekend_watch".to_owned()),
                        role: CollectionRole::List,
                        rule_json: None,
                        color: None,
                    }),
                    feed_source: None,
                },
                SyncEntryRecord {
                    id: dup.id.clone(),
                    kind: EntryKind::Movie,
                    title: "Stalker (Dup)".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: Some(canon.id.clone()),
                    created_at: Some(future_ts),
                    updated_at: Some(future_ts),
                    hlc: merge_hlc,
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            tombstones: vec![
                SyncTombstone {
                    entity_type: ActivityEntityType::CollectionEntry,
                    natural_key: collection_entry_natural_key(list_alias_id, &dup.id),
                    deleted_at: future_ts + SignedDuration::from_secs(5),
                    hlc: tomb_hlc.clone(),
                },
                SyncTombstone {
                    entity_type: ActivityEntityType::CollectionGenerator,
                    natural_key: list_alias_id.to_owned(),
                    deleted_at: future_ts + SignedDuration::from_secs(5),
                    hlc: tomb_hlc,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let member_still_present: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(&list.id)
    .bind(&canon.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(
        member_still_present.is_none(),
        "CollectionEntry tombstone using remapped list & merged entry IDs must remove canonical membership"
    );

    let gen_still_present: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_generators WHERE collection_id = ?")
            .bind(&list.id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(
        gen_still_present.is_none(),
        "CollectionGenerator tombstone using remapped list ID must delete canonical generator"
    );
}

#[tokio::test]
async fn test_hlc_sanitization_timestamp_clamping_and_recorded_at_pruning() {
    // 1. HlcTimestamp::parse rejects invalid node_id characters and >64-char node IDs
    let valid = HlcTimestamp::new(1_700_000_000_000, 3, "peer-alpha_01").encode();
    assert!(HlcTimestamp::parse(&valid).is_some());
    for bad_node in ["", "bad space", "bad/slash", "bad\nline", &"x".repeat(65)] {
        let raw = format!("001700000000000-0001-{bad_node}");
        assert!(HlcTimestamp::parse(&raw).is_none(), "must reject node_id '{bad_node}'");
    }

    // 2. HlcClock::witness clamps u16::MAX rollover at the drift ceiling
    let mut clock = HlcClock::new("server", None);
    let now_ms = 1_700_000_000_000i64;
    let drift_ceiling = now_ms + MAX_CLOCK_DRIFT_MS;
    let overflow_remote = HlcTimestamp::new(drift_ceiling, u16::MAX, "rogue");
    let witnessed = clock.witness(&overflow_remote, now_ms);
    assert_eq!(witnessed.wall_ms, drift_ceiling, "rollover must not exceed max_allowed_wall");
    assert_eq!(witnessed.counter, u16::MAX);

    // 3. PeerSync clamps future timestamps and keeps tombstones with ancient deleted_at alive via recorded_at
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let far_future = now + duration_days(3650);
    let ancient = UtcDateTime::parse_rfc3339("1970-01-02T00:00:00Z").unwrap();
    let hlc = HlcTimestamp::new(now.timestamp_millis(), 1, "peer-a").encode();

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: Some(f64::NAN),
            entries: vec![SyncEntryRecord {
                id: "future-work-1".to_owned(),
                kind: EntryKind::Movie,
                title: "Future Timestamp Movie".to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: Some(far_future),
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(far_future),
                updated_at: Some(far_future),
                hlc: hlc.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Entry,
                natural_key: "phantom-deleted-entry".to_owned(),
                deleted_at: ancient,
                hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let (created_at, updated_at, published_at): (UtcDateTime, UtcDateTime, Option<UtcDateTime>) =
        sqlx::query_as(
            "SELECT created_at, updated_at, published_at FROM entries WHERE id = 'future-work-1'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
    let max_allowed = UtcDateTime::now() + SignedDuration::from_millis(MAX_CLOCK_DRIFT_MS + 5_000);
    assert!(created_at <= max_allowed);
    assert!(updated_at <= max_allowed);
    assert!(published_at.unwrap() <= max_allowed);

    // Pruning 30-day-old tombstones MUST NOT delete the freshly recorded tombstone whose deleted_at was 1970
    db.sync().prune_tombstones_older_than_days(30).await.unwrap();
    let tomb_exists: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'entry' AND natural_key = 'phantom-deleted-entry'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(
        tomb_exists.is_some(),
        "Freshly recorded tombstone must not be prematurely pruned by backdated deleted_at"
    );
}

#[tokio::test]
async fn test_protected_collections_history_tombstone_and_peer_pruning() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let movie = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Stalker".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&movie.id, ConsumptionStatus::Consumed, Some("Great"), None)
        .await
        .unwrap();

    let movies_col_id = deterministic_system_collection_id("movies");
    let tomb_hlc =
        HlcTimestamp::new((now + SignedDuration::from_secs(30)).timestamp_millis(), 1, "peer-b")
            .encode();

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            network_tier: NetworkTier::Cellular,
            weight: Some(999.0),
            entries: vec![SyncEntryRecord {
                id: STARRED_COLLECTION_ID.to_owned(),
                kind: EntryKind::Article,
                title: "Hijacked Starred".to_owned(),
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
                hlc: tomb_hlc.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            tombstones: vec![
                SyncTombstone {
                    entity_type: ActivityEntityType::Entry,
                    natural_key: movies_col_id.clone(),
                    deleted_at: now,
                    hlc: tomb_hlc.clone(),
                },
                SyncTombstone {
                    entity_type: ActivityEntityType::Entry,
                    natural_key: movie.id.clone(),
                    deleted_at: now,
                    hlc: tomb_hlc,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Protected Starred & dynamic Movies collection remain intact
    let starred_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(STARRED_COLLECTION_ID)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_ne!(starred_title, "Hijacked Starred");
    let movies_still_exists: Option<i64> =
        sqlx::query_scalar("SELECT 1 FROM collection_specs WHERE collection_id = ?")
            .bind(&movies_col_id)
            .fetch_optional(db.pool())
            .await
            .unwrap();
    assert!(movies_still_exists.is_some());

    // Movie with consumption history was preserved AND no Entry tombstone was persisted for it
    assert!(db.catalog().get_entry(&movie.id).await.unwrap().is_some());
    let movie_tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = 'entry' AND natural_key = ?",
    )
    .bind(&movie.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(movie_tomb.is_none());

    // Cellular weight was bounded to <= 2.0 and stale peers prune cleanly while preserving SERVER_PEER_ID
    let peer_b_weight = db.sync().get_peer_weight("peer-b").await.unwrap().unwrap();
    assert!((0.2..=2.0).contains(&peer_b_weight));

    let stale_ts = now - duration_days(45);
    sqlx::query("UPDATE peer_nodes SET last_seen_at = ? WHERE peer_id IN ('peer-b', ?)")
        .bind(stale_ts)
        .bind(SERVER_PEER_ID)
        .execute(db.pool())
        .await
        .unwrap();
    let pruned = db.sync().prune_stale_peer_nodes(30).await.unwrap();
    assert_eq!(pruned, 1);
    assert!(db.sync().get_peer_weight("peer-b").await.unwrap().is_none());
    assert!(db.sync().get_peer_weight(SERVER_PEER_ID).await.unwrap().is_some());
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_sync_hlc_monotonicity_reserved_schemes_and_page_budget() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();

    // 1. Incoming new work carrying reserved schemes (`slug`, `tag`, `feed_url`) must not abort sync,
    //    and headless `kind = 'collection'` entries without `collection_spec` must be skipped.
    let newer_hlc = HlcTimestamp::from_datetime(now, "peer-c").encode();
    let resp = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-c".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                crate::db::SyncEntryRecord {
                    id: "work-with-reserved-scheme".to_owned(),
                    kind: EntryKind::Book,
                    title: "Clean Book".to_owned(),
                    creators: vec!["Author".to_owned()],
                    url: None,
                    published_at: None,
                    release_year: Some(2020),
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    identifiers: vec![
                        crate::db::EntryIdentifier {
                            scheme: "slug".to_owned(),
                            value: "movies".to_owned(),
                        },
                        crate::db::EntryIdentifier {
                            scheme: "isbn".to_owned(),
                            value: "9780143127550".to_owned(),
                        },
                    ],
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: newer_hlc.clone(),
                },
                crate::db::SyncEntryRecord {
                    id: "headless-col-entry".to_owned(),
                    kind: EntryKind::Collection,
                    title: "Headless Collection".to_owned(),
                    creators: vec![],
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    identifiers: vec![],
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: newer_hlc.clone(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(resp.0.sync_seq > 0);
    let saved_book = db.catalog().get_entry("work-with-reserved-scheme").await.unwrap().unwrap();
    assert!(saved_book.identifiers.iter().any(|i| i.scheme == "isbn"));
    assert!(!saved_book.identifiers.iter().any(|i| i.scheme == "slug"));
    assert!(db.catalog().get_entry("headless-col-entry").await.unwrap().is_none());

    // 2. Album edition-variant dedup with older HLC must NOT regress `entries.hlc` or `created_at`
    let album = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "OK Computer".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let high_hlc = HlcTimestamp::from_datetime(now + SignedDuration::from_secs(30), "srv").encode();
    sqlx::query("UPDATE entries SET hlc = ? WHERE id = ?")
        .bind(&high_hlc)
        .bind(&album.id)
        .execute(db.pool())
        .await
        .unwrap();
    let orig_created: UtcDateTime =
        sqlx::query_scalar("SELECT created_at FROM entries WHERE id = ?")
            .bind(&album.id)
            .fetch_one(db.pool())
            .await
            .unwrap();

    let older_ts = now - SignedDuration::from_hours(5);
    let older_hlc = HlcTimestamp::from_datetime(older_ts, "peer-old").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-old".to_owned(),
            entries: vec![crate::db::SyncEntryRecord {
                id: "dup-ok-computer-deluxe".to_owned(),
                kind: EntryKind::Album,
                title: "OK Computer (Deluxe Edition)".to_owned(),
                creators: vec!["Radiohead".to_owned()],
                url: None,
                published_at: None,
                release_year: Some(1997),
                summary: None,
                thumbnail_url: None,
                metadata: None,
                merged_into_id: None,
                identifiers: vec![],
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
                created_at: Some(older_ts),
                updated_at: Some(older_ts),
                hlc: older_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (after_hlc, after_created): (String, UtcDateTime) =
        sqlx::query_as("SELECT hlc, created_at FROM entries WHERE id = ?")
            .bind(&album.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        after_hlc >= high_hlc && after_hlc > older_hlc,
        "deduplicated insert must never regress entries.hlc (got {after_hlc}, expected >= {high_hlc})"
    );
    assert_eq!(after_created, orig_created, "deduplicated insert must never overwrite created_at");

    // 3. Auto-log dedup onto an existing manual consumed log must NOT regress `consumption_log.hlc`
    let manual_log = db
        .catalog()
        .log_consumption(&album.id, ConsumptionStatus::Consumed, Some("Great album"), Some(now))
        .await
        .unwrap();
    sqlx::query("UPDATE consumption_log SET hlc = ? WHERE id = ?")
        .bind(&high_hlc)
        .bind(&manual_log.id)
        .execute(db.pool())
        .await
        .unwrap();
    let auto_id = deterministic_auto_consumption_log_id(&album.id);
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-old".to_owned(),
            consumption_log: vec![crate::db::SyncConsumptionLogRecord {
                id: auto_id,
                entry_id: album.id.clone(),
                ts: older_ts,
                status: ConsumptionStatus::Consumed,
                notes: None,
                created_at: Some(older_ts),
                hlc: older_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let manual_hlc_after: String =
        sqlx::query_scalar("SELECT hlc FROM consumption_log WHERE id = ?")
            .bind(&manual_log.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(manual_hlc_after, high_hlc, "auto-log dedup must never regress manual log HLC");

    // 4. HRW `NaN` weight guard + Cellular cap on existing Wifi peer without explicit weight
    let nan_peer = PeerNode {
        peer_id: "nan-peer".to_owned(),
        device_name: "Bad".to_owned(),
        network_tier: NetworkTier::Wifi,
        weight: f64::NAN,
        last_seen_at: now,
    };
    let good_peer = PeerNode {
        peer_id: "good-peer".to_owned(),
        device_name: "Good".to_owned(),
        network_tier: NetworkTier::Wifi,
        weight: 1.0,
        last_seen_at: now,
    };
    assert_eq!(effective_peer_weight(&nan_peer, None, None, None), 0.0);
    assert_eq!(
        select_feed_poller(
            &[nan_peer, good_peer],
            "https://example.com/rss",
            60,
            now,
            None,
            None,
            None,
            None
        ),
        Some("good-peer")
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "mobile-1".to_owned(),
            device_name: Some("Phone".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(8.0),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "mobile-1".to_owned(),
            device_name: Some("Phone".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: None,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let capped_w = db.sync().get_peer_weight("mobile-1").await.unwrap().unwrap();
    assert!(
        capped_w <= roche_core::hrw::MAX_CELLULAR_PEER_WEIGHT,
        "Cellular switch must cap prior Wifi weight"
    );

    // 5. Referential integrity under tight `page_budget`: child rows referencing future entries
    //    must trigger cutoff shrinking rather than omitting referenced entries!
    let list = db
        .catalog()
        .create_manual_collection(
            "Budget List",
            Some("budget-list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let mut member_ids = Vec::new();
    for i in 0..4 {
        let e = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Budget Book {i} {}", "x".repeat(400)),
                summary: Some("s".repeat(400)),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().add_collection_entry(&list.id, &e.id, None).await.unwrap();
        member_ids.push(e.id);
    }
    // Bump the entries' sync_seq past their collection_entries so they become future-referenced!
    for id in &member_ids {
        sqlx::query("UPDATE entries SET title = title || '!' WHERE id = ?")
            .bind(id)
            .execute(db.pool())
            .await
            .unwrap();
    }
    let tight_page = db
        .sync()
        .collect_peer_sync_response_with_budget(
            0,
            200,
            2_048,
            HlcTimestamp::from_datetime(now, SERVER_PEER_ID).encode(),
            now,
        )
        .await
        .unwrap();
    let returned_entry_ids: std::collections::HashSet<&str> =
        tight_page.entries.iter().map(|e| e.id.as_str()).collect();
    for ce in &tight_page.collection_entries {
        if member_ids.contains(&ce.entry_id) {
            assert!(
                returned_entry_ids.contains(ce.entry_id.as_str()),
                "every emitted collection_entry must have its future-referenced entry included"
            );
        }
    }
    assert!(tight_page.has_more, "tight budget must paginate via cutoff shrinking");
}

#[tokio::test]
async fn test_incremental_generator_delta_bundles_drawn_entry_and_membership() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();

    let list = db
        .catalog()
        .create_manual_collection(
            "1001 Albums",
            Some("1001_albums"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let album1 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Devotional Songs".to_owned(),
            creators: vec!["Nusrat Fateh Ali Khan".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    let album2 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Remain in Light".to_owned(),
            creators: vec!["Talking Heads".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&list.id, &album1.id, None).await.unwrap();
    db.catalog().add_collection_entry(&list.id, &album2.id, None).await.unwrap();
    db.catalog()
        .update_collection_generator(&list.id, Some(true), Some(&album1.id), Some(now))
        .await
        .unwrap();

    // Record cursor AFTER both albums and memberships were synced.
    let cursor_before_finish: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();

    // Finishing album1 advances the generator to album2 without modifying album2 or its membership.
    let (_, next_gen) =
        db.catalog().finish_active_generator_entry(&list.id, Some("Loved it")).await.unwrap();
    assert_eq!(next_gen.current_entry.as_ref().map(|e| e.id.as_str()), Some(album2.id.as_str()));

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer".to_owned(),
            since_seq: cursor_before_finish,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(
        resp.collection_generators.iter().any(|g| {
            g.collection_id == list.id && g.current_entry_id.as_deref() == Some(album2.id.as_str())
        }),
        "incremental sync must emit the updated generator draw"
    );
    assert!(
        resp.entries.iter().any(|e| e.id == album2.id),
        "incremental sync must bundle the drawn entry even when its sync_seq <= since_seq"
    );
    assert!(
        resp.collection_entries
            .iter()
            .any(|ce| ce.collection_id == list.id && ce.entry_id == album2.id),
        "incremental sync must bundle the drawn entry's collection membership"
    );
}

#[tokio::test]
async fn test_comparison_tombstone_sync_deletes_and_blocks_stale_resurrection() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();

    let a = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Comparison Alpha".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let b = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Movie),
            title: "Comparison Beta".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();

    let comp = db
        .catalog()
        .append_comparison(None, &[vec![a.id.clone()], vec![b.id.clone()]], None)
        .await
        .unwrap();
    let deleted = db.catalog().delete_comparison(&comp.id).await.unwrap();
    assert!(deleted);

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        resp.tombstones
            .iter()
            .any(|t| t.entity_type == ActivityEntityType::Comparison && t.natural_key == comp.id),
        "deleted comparison must emit a comparison sync tombstone"
    );

    // A stale incoming comparison from another peer must not resurrect the deleted row.
    let stale_hlc =
        HlcTimestamp { wall_ms: 1_000_000_000_000, counter: 0, node_id: "peer".into() }.to_string();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale-peer".to_owned(),
            since_seq: 0,
            comparisons: vec![crate::db::SyncComparisonRecord {
                id: comp.id.clone(),
                ts: now,
                scope_collection_id: None,
                ordering: vec![vec![a.id.clone()], vec![b.id.clone()]],
                created_at: Some(now),
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let remaining: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM comparisons WHERE id = ?")
        .bind(&comp.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(remaining, 0, "tombstone must suppress stale comparison resurrection");
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_rust_hlc_causal_monotonicity_under_peer_clock_skew() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    // Simulate a peer whose local wall clock is 5 minutes ahead of the server (within MAX_CLOCK_DRIFT_MS).
    let skewed_future = now + SignedDuration::from_mins(5);
    let skewed_hlc = HlcTimestamp::from_datetime(skewed_future, "android-skewed").encode();

    let feed_url = "https://skewed.example.com/rss.xml";
    let feed_id = deterministic_feed_id(feed_url);
    let item_url = "https://skewed.example.com/post-1";
    let item_id = deterministic_item_id(Some(feed_url), item_url);

    // 1. Skewed peer pushes a feed + unread item with +5m HLCs.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-skewed".to_owned(),
            client_hlc: Some(skewed_hlc.clone()),
            since_seq: 0,
            entries: vec![
                SyncEntryRecord {
                    id: feed_id.clone(),
                    kind: EntryKind::Publication,
                    title: "Skewed Feed".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(skewed_future),
                    hlc: skewed_hlc.clone(),
                    identifiers: Vec::new(),
                    content: None,
                    state: None,
                    collection_spec: Some(SyncCollectionSpec {
                        slug: None,
                        role: CollectionRole::Feed,
                        rule_json: None,
                        color: None,
                    }),
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_owned(),
                        source_type: FeedType::Rss,
                        feed_title: Some("Skewed Feed".to_owned()),
                        language: None,
                        poll_interval: 30,
                        is_active: true,
                        include_shorts: false,
                        fetch_full_content: false,
                        last_polled_at: None,
                        last_polled_by: None,
                        last_error: None,
                        last_error_by: None,
                        consecutive_failures: 0,
                        hlc: skewed_hlc.clone(),
                        ..SyncFeedSource::default()
                    }),
                },
                SyncEntryRecord {
                    id: item_id.clone(),
                    kind: EntryKind::Article,
                    title: "Skewed Post".to_owned(),
                    creators: Vec::new(),
                    url: Some(item_url.to_owned()),
                    published_at: Some(now),
                    release_year: None,
                    summary: Some("Initial summary".to_owned()),
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(skewed_future),
                    hlc: skewed_hlc.clone(),
                    identifiers: Vec::new(),
                    content: Some(SyncEntryContent {
                        content_html: Some("<p>Body</p>".to_owned()),
                        content_type: ContentType::Article,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: Some(SyncEntryState {
                        inbox_state: InboxState::Unread,
                        read_at: None,
                        progress: 0.0,
                        interaction_updated_at: Some(skewed_future),
                        hlc: skewed_hlc.clone(),
                    }),
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: feed_id.clone(),
                entry_id: item_id.clone(),
                position: None,
                added_at: now,
                hlc: skewed_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // 2. Server locally updates feed title and deletes the item using normal wall clock (`now`).
    assert!(
        db.feeds()
            .update_with_options(
                &feed_id,
                UpdateFeedParams {
                    title: Some("Server Renamed Feed"),
                    ..UpdateFeedParams::default()
                },
            )
            .await
            .unwrap()
    );
    assert!(db.items().delete(&item_id).await.unwrap());

    let local_feed_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&feed_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        local_feed_hlc > skewed_hlc,
        "local feed config HLC ({local_feed_hlc}) must strictly dominate +5m peer HLC ({skewed_hlc})"
    );

    let item_tomb_key = item_natural_key(Some(feed_url), item_url);
    let local_tomb_hlc: String = sqlx::query_scalar(
        "SELECT hlc FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ?",
    )
    .bind(&item_tomb_key)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(
        local_tomb_hlc > skewed_hlc,
        "local item tombstone HLC ({local_tomb_hlc}) must strictly dominate +5m peer HLC ({skewed_hlc})"
    );

    // 3. Replaying the skewed peer's stale feed title + deleted item must NOT resurrect or overwrite.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-skewed".to_owned(),
            since_seq: 0,
            entries: vec![
                SyncEntryRecord {
                    id: feed_id.clone(),
                    kind: EntryKind::Publication,
                    title: "Skewed Feed".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(skewed_future),
                    hlc: skewed_hlc.clone(),
                    identifiers: Vec::new(),
                    content: None,
                    state: None,
                    collection_spec: Some(SyncCollectionSpec {
                        slug: None,
                        role: CollectionRole::Feed,
                        rule_json: None,
                        color: None,
                    }),
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_owned(),
                        source_type: FeedType::Rss,
                        feed_title: Some("Skewed Feed".to_owned()),
                        language: None,
                        poll_interval: 30,
                        is_active: true,
                        include_shorts: false,
                        fetch_full_content: false,
                        last_polled_at: None,
                        last_polled_by: None,
                        last_error: None,
                        last_error_by: None,
                        consecutive_failures: 0,
                        hlc: skewed_hlc.clone(),
                        ..SyncFeedSource::default()
                    }),
                },
                SyncEntryRecord {
                    id: item_id.clone(),
                    kind: EntryKind::Article,
                    title: "Skewed Post".to_owned(),
                    creators: Vec::new(),
                    url: Some(item_url.to_owned()),
                    published_at: Some(now),
                    release_year: None,
                    summary: Some("Initial summary".to_owned()),
                    thumbnail_url: None,
                    metadata: None,
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(skewed_future),
                    hlc: skewed_hlc.clone(),
                    identifiers: Vec::new(),
                    content: Some(SyncEntryContent {
                        content_html: Some("<p>Body</p>".to_owned()),
                        content_type: ContentType::Article,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: Some(SyncEntryState {
                        inbox_state: InboxState::Unread,
                        read_at: None,
                        progress: 0.0,
                        interaction_updated_at: Some(skewed_future),
                        hlc: skewed_hlc.clone(),
                    }),
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(
        db.feeds().get(&feed_id).await.unwrap().unwrap().title.as_deref(),
        Some("Server Renamed Feed"),
        "stale skewed feed config must not overwrite server's causally newer rename"
    );
    assert!(
        db.items().get(&item_id).await.unwrap().is_none(),
        "stale skewed item must not resurrect after server local delete"
    );
}

#[tokio::test]
async fn test_migration_019_to_020_backfills_last_hlc_and_removes_julianday_triggers() {
    let temp_dir = std::env::temp_dir().join(format!("roche-mig020-test-{}", uuid::Uuid::new_v4()));
    tokio::fs::create_dir_all(&temp_dir).await.unwrap();
    let db_path = temp_dir.join("roche.db");

    // 1. Apply migrations 001..=019 only and seed a row with a high HLC while `sync_clock.last_hlc` is empty.
    let pre_opts = sqlx::sqlite::SqliteConnectOptions::new()
        .filename(&db_path)
        .create_if_missing(true)
        .foreign_keys(true);
    let pre_pool = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(pre_opts)
        .await
        .unwrap();
    let mut migrator_v19 = sqlx::migrate!("./migrations");
    migrator_v19.migrations.to_mut().retain(|m| m.version <= 19);
    migrator_v19.run(&pre_pool).await.unwrap();

    let high_hlc = "001999999999999-000a-legacy-peer";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES ('pre-020-entry', 'book', 'Legacy Book', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', ?)",
    )
    .bind(high_hlc)
    .execute(&pre_pool)
    .await
    .unwrap();

    let last_hlc_before: String =
        sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(&pre_pool)
            .await
            .unwrap();
    assert!(last_hlc_before.is_empty(), "pre-020 local insert left sync_clock.last_hlc empty");
    pre_pool.close().await;

    // 2. Connect via `Db::connect` (applying migration 020).
    let db = Db::connect(&db_path).await.unwrap();

    let last_hlc_after: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(
        last_hlc_after, high_hlc,
        "migration 020 must backfill sync_clock.last_hlc to the highest HLC across all HLC tables"
    );

    let julianday_triggers: Vec<String> = sqlx::query_scalar(
        "SELECT name FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%julianday%'",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert!(
        julianday_triggers.is_empty(),
        "migration 020 must remove all julianday HLC triggers, found: {julianday_triggers:?}"
    );

    let has_comp_au: Option<String> = sqlx::query_scalar(
        "SELECT name FROM sqlite_master WHERE type = 'trigger' AND name = 'comparisons_sync_seq_au'",
    )
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(has_comp_au.is_some(), "migration 020 must install comparisons_sync_seq_au");

    db.pool().close().await;
    drop(db);
    let _ = tokio::fs::remove_dir_all(&temp_dir).await;
}

#[tokio::test]
async fn test_merge_entries_orders_generator_hlc_above_tombstone_without_wall_clock_bump() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let canon_col = catalog
        .create_manual_collection(
            "Canonical List",
            Some("canon_list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let dup_col = catalog
        .create_manual_collection(
            "Duplicate List",
            Some("dup_list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let album = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kind of Blue".to_owned(),
            creators: vec!["Miles Davis".to_owned()],
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    catalog.add_collection_entry(&canon_col.id, &album.id, None).await.unwrap();
    catalog.add_collection_entry(&dup_col.id, &album.id, None).await.unwrap();
    catalog.set_collection_generator_enabled(&canon_col.id, true).await.unwrap();
    catalog.set_collection_generator_enabled(&dup_col.id, true).await.unwrap();

    catalog.merge_entries(&dup_col.id, &canon_col.id).await.unwrap();

    let (tomb_deleted_at, tomb_hlc): (UtcDateTime, String) = sqlx::query_as(
        "SELECT deleted_at, hlc FROM sync_tombstones
         WHERE entity_type = 'collection_generator' AND natural_key = ?",
    )
    .bind(&dup_col.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    let (canon_updated_at, canon_hlc): (UtcDateTime, String) =
        sqlx::query_as("SELECT updated_at, hlc FROM collection_generators WHERE collection_id = ?")
            .bind(&canon_col.id)
            .fetch_one(db.pool())
            .await
            .unwrap();

    assert!(
        canon_hlc > tomb_hlc,
        "canonical generator HLC ({canon_hlc}) must strictly exceed duplicate generator tombstone HLC ({tomb_hlc})"
    );
    assert_eq!(
        canon_updated_at, tomb_deleted_at,
        "causal HLC counter increment must preserve exact updated_at without +1ms wall-clock hack"
    );
}

#[tokio::test]
async fn test_all_local_repo_writes_stamp_valid_causal_hlcs_and_single_insert_merge_in() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Exercise local writes across all 8 HLC tables.
    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://hlc.example.com/feed.xml").unwrap(),
            Some("HLC Feed"),
            None,
        )
        .await
        .unwrap();
    let (item, tags) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &Url::parse("https://hlc.example.com/post").unwrap(),
            title: "HLC Post",
            summary: Some("Summary"),
            content_html: Some("<p>Body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &["hlc-tag".to_owned()],
            found_in: None,
        })
        .await
        .unwrap();
    assert_eq!(tags.len(), 1);
    db.items().toggle_star(&item.id).await.unwrap();

    let col = db
        .catalog()
        .create_manual_collection("HLC Queue", Some("hlc_queue"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let a = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book A".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book B".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&col.id, &a.id, None).await.unwrap();
    db.catalog().add_collection_entry(&col.id, &b.id, None).await.unwrap();
    db.catalog().set_collection_generator_enabled(&col.id, true).await.unwrap();
    let log = db
        .catalog()
        .log_consumption(&a.id, ConsumptionStatus::Consumed, Some("Great"), None)
        .await
        .unwrap();
    db.catalog()
        .update_consumption_log(&log.id, None, crate::util::Patch::Set("Updated"), None)
        .await
        .unwrap();
    let comp = db
        .catalog()
        .append_comparison(None, &[vec![a.id.clone()], vec![b.id.clone()]], None)
        .await
        .unwrap();
    assert!(db.catalog().delete_comparison(&comp.id).await.unwrap());
    let _ = db
        .catalog()
        .append_comparison(None, &[vec![b.id.clone()], vec![a.id.clone()]], None)
        .await
        .unwrap();
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams {
                    title: Some("HLC Feed 2"),
                    poll_interval: Some(45),
                    ..UpdateFeedParams::default()
                },
            )
            .await
            .unwrap()
    );

    let last_hlc: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(HlcTimestamp::parse(&last_hlc).is_some(), "sync_clock.last_hlc must be valid HLC");

    for (table, query) in [
        ("entries", "SELECT hlc FROM entries"),
        ("entry_state", "SELECT hlc FROM entry_state"),
        ("feed_sources", "SELECT hlc FROM feed_sources"),
        ("collection_entries", "SELECT hlc FROM collection_entries"),
        ("collection_generators", "SELECT hlc FROM collection_generators"),
        ("consumption_log", "SELECT hlc FROM consumption_log"),
        ("comparisons", "SELECT hlc FROM comparisons"),
        ("sync_tombstones", "SELECT hlc FROM sync_tombstones"),
    ] {
        let hlcs: Vec<String> = sqlx::query_scalar(query).fetch_all(db.pool()).await.unwrap();
        assert!(!hlcs.is_empty(), "expected at least one row in {table}");
        for h in hlcs {
            assert!(
                HlcTimestamp::parse(&h).is_some(),
                "table {table} contains invalid/empty HLC: '{h}'"
            );
            assert!(
                h <= last_hlc,
                "table {table} row HLC ({h}) must not exceed sync_clock.last_hlc ({last_hlc})"
            );
        }
    }

    // Verify `merge_in` inserts incoming work + consumption log with exact incoming HLC in one write
    // without post-insert double-writes.
    let now = UtcDateTime::now();
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let inc_hlc =
        HlcTimestamp::from_datetime(now - SignedDuration::from_secs(5), "peer-one").encode();
    let work_id = "single-insert-work-1";
    let log_id = "single-insert-log-1";
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-one".to_owned(),
            since_seq: seq_before,
            entries: vec![SyncEntryRecord {
                id: work_id.to_owned(),
                kind: EntryKind::Movie,
                title: "Stalker".to_owned(),
                creators: vec!["Andrei Tarkovsky".to_owned()],
                url: None,
                published_at: None,
                release_year: Some(1979),
                summary: None,
                thumbnail_url: None,
                metadata: None,
                merged_into_id: None,
                created_at: Some(now - SignedDuration::from_secs(10)),
                updated_at: Some(now - SignedDuration::from_secs(5)),
                hlc: inc_hlc.clone(),
                identifiers: Vec::new(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            consumption_log: vec![SyncConsumptionLogRecord {
                id: log_id.to_owned(),
                entry_id: work_id.to_owned(),
                ts: now - SignedDuration::from_secs(5),
                status: ConsumptionStatus::Consumed,
                notes: Some("Masterpiece".to_owned()),
                created_at: Some(now - SignedDuration::from_secs(5)),
                hlc: inc_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let (stored_work_hlc, stored_work_seq): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM entries WHERE id = ?")
            .bind(work_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    let (stored_log_hlc, stored_log_seq): (String, i64) =
        sqlx::query_as("SELECT hlc, sync_seq FROM consumption_log WHERE id = ?")
            .bind(log_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(stored_work_hlc, inc_hlc);
    assert_eq!(stored_log_hlc, inc_hlc);
    assert_eq!(stored_work_seq, seq_before + 1, "entry insert must bump sync_seq exactly once");
    assert_eq!(
        stored_log_seq,
        seq_before + 2,
        "consumption_log insert must bump sync_seq exactly once"
    );
}

#[tokio::test]
async fn test_sync_never_auto_upgrades_rss_to_podcast_and_reverts_via_newer_hlc() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://newsletter.example.com/feed").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Newsletter"), None).await.unwrap();

    let ep_url = Url::parse("https://newsletter.example.com/p/audio-post").unwrap();
    let ep_id = deterministic_item_id(Some(feed_url.as_str()), ep_url.as_str());
    let now = crate::util::clock::now_utc();
    let hlc_t1 =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(10), "phone-1").encode();
    let hlc_t2 =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(20), "phone-1").encode();
    let hlc_t3 =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(30), "phone-1").encode();

    // 1. Syncing an audio entry into an RSS feed must NOT auto-upgrade the feed to Podcast.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            device_name: Some("Android".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: ep_id.clone(),
                kind: EntryKind::PodcastEpisode,
                title: "Audio Post".to_owned(),
                creators: Vec::new(),
                url: Some(ep_url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t1.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Audio,
                    content_html: Some("<p>Show notes</p>".to_owned()),
                    audio_url: Some("https://cdn.example.com/audio.mp3".to_owned()),
                    video_url: None,
                    duration: Some(600),
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(now),
                    hlc: hlc_t1.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: feed.id.clone(),
                entry_id: ep_id.clone(),
                position: None,
                added_at: now,
                hlc: hlc_t1.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
    assert_eq!(
        db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind,
        EntryKind::Publication
    );

    // 2. Newer HLC can explicitly switch feed Podcast -> RSS and item PodcastEpisode -> Article,
    //    clearing remote-only audio enclosure, while an older HLC cannot revert it back.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            device_name: Some("Android".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Podcast,
                title: "Newsletter".to_owned(),
                creators: Vec::new(),
                url: Some(feed_url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t2.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Podcast,
                    feed_title: Some("Newsletter".to_owned()),
                    language: None,
                    poll_interval: 30,
                    is_active: true,
                    include_shorts: false,
                    fetch_full_content: false,
                    last_polled_at: None,
                    last_polled_by: None,
                    last_error: None,
                    last_error_by: None,
                    consecutive_failures: 0,
                    hlc: hlc_t2.clone(),
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Podcast);

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            device_name: Some("Android".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                SyncEntryRecord {
                    id: feed.id.clone(),
                    kind: EntryKind::Publication,
                    title: "Newsletter".to_owned(),
                    creators: Vec::new(),
                    url: Some(feed_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: hlc_t3.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_string(),
                        source_type: FeedType::Rss,
                        feed_title: Some("Newsletter".to_owned()),
                        language: None,
                        poll_interval: 30,
                        is_active: true,
                        include_shorts: false,
                        fetch_full_content: false,
                        last_polled_at: None,
                        last_polled_by: None,
                        last_error: None,
                        last_error_by: None,
                        consecutive_failures: 0,
                        hlc: hlc_t3.clone(),
                        ..SyncFeedSource::default()
                    }),
                },
                SyncEntryRecord {
                    id: ep_id.clone(),
                    kind: EntryKind::Article,
                    title: "Audio Post".to_owned(),
                    creators: Vec::new(),
                    url: Some(ep_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: hlc_t3.clone(),
                    content: Some(SyncEntryContent {
                        content_type: ContentType::Article,
                        content_html: Some("<p>Show notes</p>".to_owned()),
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
    assert_eq!(
        db.catalog().get_entry(&feed.id).await.unwrap().unwrap().kind,
        EntryKind::Publication
    );
    let reverted_item = db.items().get(&ep_id).await.unwrap().unwrap();
    assert_eq!(reverted_item.content_type, ContentType::Article);
    assert!(reverted_item.audio_url.is_none());
    assert_eq!(db.catalog().get_entry(&ep_id).await.unwrap().unwrap().kind, EntryKind::Article);

    // 3. Replaying the stale t1/t2 Podcast & Audio payload must NOT re-corrupt the repaired rows.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-old".to_owned(),
            device_name: Some("Old Phone".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                SyncEntryRecord {
                    id: feed.id.clone(),
                    kind: EntryKind::Podcast,
                    title: "Newsletter".to_owned(),
                    creators: Vec::new(),
                    url: Some(feed_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: hlc_t2.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_string(),
                        source_type: FeedType::Podcast,
                        feed_title: Some("Newsletter".to_owned()),
                        language: None,
                        poll_interval: 30,
                        is_active: true,
                        include_shorts: false,
                        fetch_full_content: false,
                        last_polled_at: None,
                        last_polled_by: None,
                        last_error: None,
                        last_error_by: None,
                        consecutive_failures: 0,
                        hlc: hlc_t2,
                        ..SyncFeedSource::default()
                    }),
                },
                SyncEntryRecord {
                    id: ep_id.clone(),
                    kind: EntryKind::PodcastEpisode,
                    title: "Audio Post".to_owned(),
                    creators: Vec::new(),
                    url: Some(ep_url.to_string()),
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(now),
                    updated_at: Some(now),
                    hlc: hlc_t1,
                    content: Some(SyncEntryContent {
                        content_type: ContentType::Audio,
                        content_html: Some("<p>Show notes</p>".to_owned()),
                        audio_url: Some(ep_url.to_string()),
                        video_url: None,
                        duration: None,
                    }),
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
    let still_article = db.items().get(&ep_id).await.unwrap().unwrap();
    assert_eq!(still_article.content_type, ContentType::Article);
    assert!(still_article.audio_url.is_none());
    assert_eq!(db.catalog().get_entry(&ep_id).await.unwrap().unwrap().kind, EntryKind::Article);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_sync_audio_reclassification_duration_paper_video_and_feed_split_brain() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();

    let feed_url = Url::parse("https://notes.example.com/feed").unwrap();
    let feed = db.feeds().create(FeedType::Podcast, &feed_url, Some("Notes"), None).await.unwrap();

    // Seed feed with newer entry HLC (e.g. from a title rename) than feed_sources HLC
    let hlc_t1 = "001794000000000-0001-server".to_owned();
    let hlc_t2 = "001795000000000-0001-server".to_owned();
    let hlc_t3 = "001796000000000-0001-phone".to_owned();
    let hlc_t4 = "001797000000000-0001-phone".to_owned();
    let hlc_t5 = "001798000000000-0001-phone".to_owned();

    sqlx::query("UPDATE feed_sources SET hlc = ? WHERE collection_id = ?")
        .bind(&hlc_t1)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET hlc = ? WHERE id = ?")
        .bind(&hlc_t4)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // 1. Incoming feed_source HLC (t3 > t1) wins while incoming entry HLC (t2 < t4) loses:
    //    source_type reverts Podcast -> RSS AND entries.kind MUST align to Publication (no split-brain),
    //    keeping entries.hlc >= max(t4, t3) = t4.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            device_name: Some("Android".to_owned()),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Publication,
                title: "Stale Title".to_owned(),
                creators: Vec::new(),
                url: Some(feed_url.to_string()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t2.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Rss,
                    feed_title: Some("Notes".to_owned()),
                    language: None,
                    poll_interval: 30,
                    is_active: true,
                    include_shorts: false,
                    fetch_full_content: false,
                    last_polled_at: None,
                    last_polled_by: None,
                    last_error: None,
                    last_error_by: None,
                    consecutive_failures: 0,
                    hlc: hlc_t3.clone(),
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().feed_type, FeedType::Rss);
    let aligned_feed_entry = db.catalog().get_entry(&feed.id).await.unwrap().unwrap();
    assert_eq!(aligned_feed_entry.kind, EntryKind::Publication);
    let stored_feed_entry_hlc: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(stored_feed_entry_hlc >= hlc_t3);

    // 2. Syncing a repaired Article (even with stray leftover duration) onto a bogus Audio item
    //    deletes bogus entry_media and does NOT insert a duration-only audio row;
    //    syncing PodcastEpisode -> Paper and PodcastEpisode -> Video updates entries.kind;
    //    syncing a Video with duration does NOT insert a duration-only audio media row;
    //    legitimately upgrading Article -> PodcastEpisode with real .mp3 via newer HLC still works.
    let art_id = deterministic_item_id(Some(feed_url.as_str()), "https://notes.example.com/post-1");
    let paper_id =
        deterministic_item_id(Some(feed_url.as_str()), "https://arxiv.org/pdf/2501.00001.pdf");
    let video_id = deterministic_item_id(
        Some(feed_url.as_str()),
        "https://www.youtube.com/watch?v=abc123def45",
    );

    let make_item = |id: &str,
                     kind: EntryKind,
                     url: &str,
                     hlc: &str,
                     ct: ContentType,
                     audio_url: Option<&str>,
                     duration: Option<i64>| SyncEntryRecord {
        id: id.to_owned(),
        kind,
        title: id.to_owned(),
        creators: Vec::new(),
        url: Some(url.to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.to_owned(),
        content: Some(SyncEntryContent {
            content_type: ct,
            content_html: Some("<p>Body</p>".to_owned()),
            audio_url: audio_url.map(str::to_owned),
            video_url: None,
            duration,
        }),
        state: None,
        collection_spec: None,
        feed_source: None,
    };

    // Initial misclassified state at t1
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                make_item(
                    &art_id,
                    EntryKind::PodcastEpisode,
                    "https://notes.example.com/post-1",
                    &hlc_t1,
                    ContentType::Audio,
                    Some("https://notes.example.com/post-1"),
                    Some(600),
                ),
                make_item(
                    &paper_id,
                    EntryKind::PodcastEpisode,
                    "https://arxiv.org/pdf/2501.00001.pdf",
                    &hlc_t1,
                    ContentType::Audio,
                    Some("https://arxiv.org/pdf/2501.00001.pdf"),
                    None,
                ),
                make_item(
                    &video_id,
                    EntryKind::PodcastEpisode,
                    "https://www.youtube.com/watch?v=abc123def45",
                    &hlc_t1,
                    ContentType::Audio,
                    Some("https://www.youtube.com/watch?v=abc123def45"),
                    None,
                ),
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Repaired state at t3 (Article carries stray leftover duration=600; Video carries duration=300)
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                make_item(
                    &art_id,
                    EntryKind::Article,
                    "https://notes.example.com/post-1",
                    &hlc_t3,
                    ContentType::Article,
                    None,
                    Some(600),
                ),
                make_item(
                    &paper_id,
                    EntryKind::Paper,
                    "https://arxiv.org/pdf/2501.00001.pdf",
                    &hlc_t3,
                    ContentType::Paper,
                    None,
                    None,
                ),
                make_item(
                    &video_id,
                    EntryKind::Video,
                    "https://www.youtube.com/watch?v=abc123def45",
                    &hlc_t3,
                    ContentType::Video,
                    None,
                    Some(300),
                ),
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    for (id, expected_kind, expected_ct) in [
        (&art_id, EntryKind::Article, ContentType::Article),
        (&paper_id, EntryKind::Paper, ContentType::Paper),
        (&video_id, EntryKind::Video, ContentType::Video),
    ] {
        let entry = db.catalog().get_entry(id).await.unwrap().unwrap();
        assert_eq!(entry.kind, expected_kind, "kind mismatch for {id}");
        let item = db.items().get(id).await.unwrap().unwrap();
        assert_eq!(item.content_type, expected_ct, "content_type mismatch for {id}");
        assert!(item.audio_url.is_none(), "audio_url should be cleared for {id}");
        let audio_media_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entry_media WHERE entry_id = ? AND media_type = 'audio'",
        )
        .bind(id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(audio_media_count, 0, "must not retain/create audio entry_media for {id}");
    }

    // Legitimately upgrading Article -> PodcastEpisode with real .mp3 enclosure at t5 still works
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![make_item(
                &art_id,
                EntryKind::PodcastEpisode,
                "https://notes.example.com/post-1",
                &hlc_t5,
                ContentType::Audio,
                Some("https://cdn.example.com/post-1.mp3"),
                Some(900),
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let upgraded = db.items().get(&art_id).await.unwrap().unwrap();
    assert_eq!(upgraded.content_type, ContentType::Audio);
    assert_eq!(upgraded.audio_url.as_deref(), Some("https://cdn.example.com/post-1.mp3"));
    assert_eq!(upgraded.duration, Some(900));
    assert_eq!(
        db.catalog().get_entry(&art_id).await.unwrap().unwrap().kind,
        EntryKind::PodcastEpisode
    );
}

#[tokio::test]
async fn test_sync_narrated_article_preserves_article_kind_and_audio_enclosure() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let feed_url = Url::parse("https://substack.example.com/feed").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Essayist"), None).await.unwrap();
    let item_url = "https://substack.example.com/p/read-aloud";
    let item_id = deterministic_item_id(Some(feed_url.as_str()), item_url);

    let hlc_t1 = "001794000000000-0001-phone".to_owned();
    let hlc_t2 = "001795000000000-0001-phone".to_owned();

    // 1. Syncing a narrated Article (kind=Article, content_type=Article, audio_url=Some(.mp3))
    //    MUST NOT upgrade it to PodcastEpisode/Audio and MUST preserve audio_url + duration.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: item_id.clone(),
                kind: EntryKind::Article,
                title: "Read Aloud Essay".to_owned(),
                creators: Vec::new(),
                url: Some(item_url.to_owned()),
                published_at: Some(now),
                release_year: None,
                summary: Some("Summary".to_owned()),
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t1.clone(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>Essay prose</p>".to_owned()),
                    audio_url: Some("https://cdn.substack.example.com/essay.mp3".to_owned()),
                    video_url: None,
                    duration: Some(1080),
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(now),
                    hlc: hlc_t1.clone(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: feed.id.clone(),
                entry_id: item_id.clone(),
                position: None,
                added_at: now,
                hlc: hlc_t1.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let synced = db.items().get(&item_id).await.unwrap().unwrap();
    assert_eq!(synced.entry_kind, EntryKind::Article);
    assert_eq!(synced.content_type, ContentType::Article);
    assert_eq!(synced.audio_url.as_deref(), Some("https://cdn.substack.example.com/essay.mp3"));
    assert_eq!(synced.duration, Some(1080));

    // Verify outbound sync delta preserves all decoupled fields
    let out = db
        .sync()
        .collect_peer_sync_response_with_budget(0, 100, usize::MAX, String::new(), now)
        .await
        .unwrap();
    let wire = out.entries.iter().find(|e| e.id == item_id).unwrap();
    assert_eq!(wire.kind, EntryKind::Article);
    assert_eq!(wire.content.as_ref().unwrap().content_type, ContentType::Article);
    assert_eq!(
        wire.content.as_ref().unwrap().audio_url.as_deref(),
        Some("https://cdn.substack.example.com/essay.mp3")
    );
    assert_eq!(wire.content.as_ref().unwrap().duration, Some(1080));

    // 2. Newer HLC removing audio_url clears remote-only entry_media; replaying stale t1 cannot re-attach.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: item_id.clone(),
                kind: EntryKind::Article,
                title: "Read Aloud Essay".to_owned(),
                creators: Vec::new(),
                url: Some(item_url.to_owned()),
                published_at: Some(now),
                release_year: None,
                summary: Some("Summary".to_owned()),
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t2,
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>Essay prose</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let cleared = db.items().get(&item_id).await.unwrap().unwrap();
    assert!(cleared.audio_url.is_none());
    assert!(cleared.duration.is_none());

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "phone-old".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![SyncEntryRecord {
                id: item_id.clone(),
                kind: EntryKind::Article,
                title: "Read Aloud Essay".to_owned(),
                creators: Vec::new(),
                url: Some(item_url.to_owned()),
                published_at: Some(now),
                release_year: None,
                summary: Some("Summary".to_owned()),
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc_t1,
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>Essay prose</p>".to_owned()),
                    audio_url: Some("https://cdn.substack.example.com/essay.mp3".to_owned()),
                    video_url: None,
                    duration: Some(1080),
                }),
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let still_cleared = db.items().get(&item_id).await.unwrap().unwrap();
    assert!(still_cleared.audio_url.is_none());
}

#[tokio::test]
async fn test_peer_sync_feed_url_edit_lww_conflict_and_moved_delete_tombstone() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let old_url = Url::parse("https://old-sync.example.com/rss.xml").unwrap();
    let new_url = Url::parse("https://new-sync.example.com/feed.xml").unwrap();
    let other_url = Url::parse("https://other-sync.example.com/rss.xml").unwrap();

    let feed = db.feeds().create(FeedType::Rss, &old_url, Some("Sync Blog"), None).await.unwrap();
    let other =
        db.feeds().create(FeedType::Rss, &other_url, Some("Other Blog"), None).await.unwrap();
    db.feeds().mark_error(&feed.id, "410 Gone").await.unwrap();

    let now = UtcDateTime::now();
    let hlc_stale = "000000000000001-0000-android-stale".to_owned();
    let hlc_newer = HlcTimestamp::new(now.timestamp_millis() + 60_000, 1, "android-1").encode();
    let hlc_newer2 = HlcTimestamp::new(now.timestamp_millis() + 120_000, 1, "android-1").encode();

    // 1. Incoming newer HLC updates feed_url in place, keeps collection_id, and clears stale error.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![make_feed_sync_entry(
                &feed.id,
                new_url.as_str(),
                FeedType::Rss,
                Some("Sync Blog"),
                None,
                true,
                None,
                None,
                &hlc_newer,
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_move = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_move.url, new_url);
    assert!(after_move.last_error.is_none());
    assert_eq!(after_move.consecutive_failures, 0);

    // 2. Stale peer sending old URL cannot revert feed_url.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-stale".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![make_feed_sync_entry(
                &feed.id,
                old_url.as_str(),
                FeedType::Rss,
                Some("Sync Blog"),
                None,
                true,
                None,
                None,
                &hlc_stale,
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().url, new_url);

    // 3. Incoming URL change that collides with another subscribed feed does NOT abort sync or corrupt either feed.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![make_feed_sync_entry(
                &feed.id,
                other_url.as_str(),
                FeedType::Rss,
                Some("Sync Blog"),
                None,
                true,
                None,
                None,
                &hlc_newer2,
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().url, new_url);
    assert_eq!(db.feeds().get(&other.id).await.unwrap().unwrap().url, other_url);

    // 4. Deleting a moved feed emits BOTH URL and collection_id tombstones so peers at old_url also delete it.
    assert!(db.feeds().delete(&feed.id).await.unwrap());
    let feed_tomb_keys: Vec<String> =
        sqlx::query_scalar("SELECT natural_key FROM sync_tombstones WHERE entity_type = 'feed'")
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert!(feed_tomb_keys.contains(&feed_natural_key(new_url.as_str())));
    assert!(feed_tomb_keys.contains(&feed.id));

    // Peer B still has `(id = det(old_url), feed_url = old_url)`: receiving tombstone for `feed.id` deletes it.
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b_feed =
        peer_b.feeds().create(FeedType::Rss, &old_url, Some("Sync Blog"), None).await.unwrap();
    assert_eq!(peer_b_feed.id, feed.id);
    let delete_hlc = HlcTimestamp::new(now.timestamp_millis() + 180_000, 1, "android-1").encode();
    peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            tombstones: vec![
                SyncTombstone {
                    entity_type: ActivityEntityType::Feed,
                    natural_key: feed_natural_key(new_url.as_str()),
                    deleted_at: now,
                    hlc: delete_hlc.clone(),
                },
                SyncTombstone {
                    entity_type: ActivityEntityType::Feed,
                    natural_key: feed.id.clone(),
                    deleted_at: now,
                    hlc: delete_hlc,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(peer_b.feeds().get(&feed.id).await.unwrap().is_none());
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_feed_url_edge_cases_resubscribe_swap_tombstones_and_stale_poll() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let u1 = Url::parse("https://edge-one.example.com/rss.xml").unwrap();
    let u2 = Url::parse("https://edge-two.example.com/rss.xml").unwrap();
    let u3 = Url::parse("https://edge-three.example.com/rss.xml").unwrap();

    let f1 = db.feeds().create(FeedType::Rss, &u1, Some("Feed One"), None).await.unwrap();
    let fb = db.feeds().create(FeedType::Rss, &u2, Some("Feed B"), None).await.unwrap();
    let item_url = Url::parse("https://edge-one.example.com/posts/to-delete").unwrap();
    let local_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&f1.id),
            title: "Will Delete Same Batch",
            url: &item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let now = UtcDateTime::now();
    let hlc_move = HlcTimestamp::new(now.timestamp_millis() + 60_000, 1, "android-1").encode();
    let hlc_del = HlcTimestamp::new(now.timestamp_millis() + 120_000, 1, "android-1").encode();
    let hlc_stale = "000000000000001-0000-android-old".to_owned();
    let f2_id = uuid::Uuid::new_v4().to_string();

    // 1. Single sync batch with F2(random id, u1) arriving BEFORE F1(u1->u2) and FB(u2->u3),
    //    plus an item tombstone keyed under u2 for F1's existing local item.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![
                make_feed_sync_entry(
                    &f2_id,
                    u1.as_str(),
                    FeedType::Rss,
                    Some("Resubscribed U1"),
                    None,
                    true,
                    None,
                    None,
                    &hlc_move,
                ),
                make_feed_sync_entry(
                    &f1.id,
                    u2.as_str(),
                    FeedType::Rss,
                    Some("Feed One"),
                    None,
                    true,
                    None,
                    None,
                    &hlc_move,
                ),
                make_feed_sync_entry(
                    &fb.id,
                    u3.as_str(),
                    FeedType::Rss,
                    Some("Feed B"),
                    None,
                    true,
                    None,
                    None,
                    &hlc_move,
                ),
            ],
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(Some(u2.as_str()), item_url.as_str()),
                deleted_at: now,
                hlc: hlc_move.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert_eq!(db.feeds().get(&f1.id).await.unwrap().unwrap().url, u2);
    assert_eq!(db.feeds().get(&fb.id).await.unwrap().unwrap().url, u3);
    assert_eq!(db.feeds().get(&f2_id).await.unwrap().unwrap().url, u1);
    assert!(
        db.items().get(&local_item.id).await.unwrap().is_none(),
        "same-batch item tombstone under new URL must delete already-local item after feed move"
    );

    // 2. Stale-URL poll telemetry on u1 must NOT overwrite moved F1(u2) health.
    let mut stale_rec = make_feed_sync_entry(
        &f1.id,
        u1.as_str(),
        FeedType::Rss,
        Some("Feed One"),
        None,
        true,
        Some(now + SignedDuration::from_secs(90)),
        Some("HTTP 404"),
        &hlc_stale,
    );
    if let Some(ref mut fs) = stale_rec.feed_source {
        fs.consecutive_failures = 3;
    }
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-old".to_owned(),
            network_tier: NetworkTier::Wifi,
            entries: vec![stale_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let f1_after_stale = db.feeds().get(&f1.id).await.unwrap().unwrap();
    assert_eq!(f1_after_stale.url, u2);
    assert!(f1_after_stale.last_polled.is_none());
    assert!(f1_after_stale.last_error.is_none());
    assert_eq!(f1_after_stale.consecutive_failures, 0);

    // 3. Deleting F2(f2_id, u1) emits tombstones for u1 + f2_id and must NOT delete moved F1(det(u1), u2).
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-1".to_owned(),
            network_tier: NetworkTier::Wifi,
            tombstones: vec![
                SyncTombstone {
                    entity_type: ActivityEntityType::Feed,
                    natural_key: feed_natural_key(u1.as_str()),
                    deleted_at: now,
                    hlc: hlc_del.clone(),
                },
                SyncTombstone {
                    entity_type: ActivityEntityType::Feed,
                    natural_key: f2_id.clone(),
                    deleted_at: now,
                    hlc: hlc_del.clone(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(db.feeds().get(&f2_id).await.unwrap().is_none());
    assert_eq!(db.feeds().get(&f1.id).await.unwrap().unwrap().url, u2);

    // 4. Late item tombstone under old u1 copies to u2 for moved F1(det(u1), u2).
    let late_item_url = "https://edge-one.example.com/posts/late-delete";
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-old".to_owned(),
            network_tier: NetworkTier::Wifi,
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(Some(u1.as_str()), late_item_url),
                deleted_at: now,
                hlc: hlc_del,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let item_tomb_keys: Vec<String> =
        sqlx::query_scalar("SELECT natural_key FROM sync_tombstones WHERE entity_type = 'item'")
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert!(item_tomb_keys.contains(&item_natural_key(Some(u1.as_str()), late_item_url)));
    assert!(item_tomb_keys.contains(&item_natural_key(Some(u2.as_str()), late_item_url)));
}

#[tokio::test]
async fn test_migration_022_simplifies_collection_specs_and_accepts_legacy_wire_json() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Verify `collection_specs` columns omit `mode` and `show_in_lists`.
    let cols: Vec<String> =
        sqlx::query_scalar("SELECT name FROM pragma_table_info('collection_specs')")
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert_eq!(cols, vec!["collection_id", "slug", "collection_role", "rule_json", "color"]);

    // Verify CHECK rejects blank whitespace rule_json.
    sqlx::query(
        "INSERT INTO entries (id, kind, title) VALUES ('e-blank-rule', 'collection', 'Blank')",
    )
    .execute(db.pool())
    .await
    .unwrap();
    let blank_err = sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES ('e-blank-rule', 'blank_rule', 'list', '   ')",
    )
    .execute(db.pool())
    .await;
    assert!(blank_err.is_err(), "whitespace-only rule_json must be rejected");

    // Verify `collection_specs_sync_seq_au` trigger still bumps `entries.sync_seq`.
    let custom = db
        .catalog()
        .create_manual_collection("Trigger Check", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let seq_before: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&custom.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE collection_specs SET color = '#123456' WHERE collection_id = ?")
        .bind(&custom.id)
        .execute(db.pool())
        .await
        .unwrap();
    let seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&custom.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(seq_after > seq_before, "updating collection_specs must bump parent entries.sync_seq");

    // Verify legacy peer-sync JSON carrying `mode` and `show_in_lists` still deserializes cleanly.
    let legacy_json = r##"{"slug":"legacy_list","mode":"manual","role":"list","show_in_lists":true,"color":"#abcdef"}"##;
    let parsed: SyncCollectionSpec = serde_json::from_str(legacy_json).unwrap();
    assert_eq!(parsed.slug.as_deref(), Some("legacy_list"));
    assert_eq!(parsed.role, CollectionRole::List);
    assert!(!parsed.is_dynamic());
    assert_eq!(parsed.color.as_deref(), Some("#abcdef"));
}

#[tokio::test]
async fn test_peer_sync_edited_hlc_lww_clears_fields_reconciles_identifiers_and_protects_edits() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let paper = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "subnlogn.pdf".to_owned(),
            creators: vec!["Placeholder Author".to_owned()],
            url: Some("https://example.org/subnlogn.pdf".to_owned()),
            summary: Some("Initial long auto-extracted summary text".to_owned()),
            release_year: Some(2020),
            identifiers: vec![crate::db::EntryIdentifier {
                scheme: "doi".to_owned(),
                value: "10.1000/old-doi".to_owned(),
            }],
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // 1. Incoming edited peer record clears creators, summary, year, and replaces DOI
    let edit_ts = UtcDateTime::now() + SignedDuration::from_secs(10);
    let edit_hlc = HlcTimestamp::from_datetime(edit_ts, "peer-android").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-android".to_owned(),
            entries: vec![SyncEntryRecord {
                id: paper.id.clone(),
                kind: EntryKind::Article,
                title: "Integer multiplication in time O(n log n)".to_owned(),
                creators: Vec::new(),
                url: Some("https://example.org/subnlogn.pdf".to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(serde_json::json!({ "edited_hlc": edit_hlc })),
                identifiers: vec![crate::db::EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/new-doi".to_owned(),
                }],
                merged_into_id: None,
                created_at: Some(paper.created_at),
                updated_at: Some(edit_ts),
                hlc: edit_hlc.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let after_edit = db.catalog().get_entry_detail(&paper.id).await.unwrap().unwrap().entry;
    assert_eq!(after_edit.kind, EntryKind::Article);
    assert_eq!(after_edit.title, "Integer multiplication in time O(n log n)");
    assert_eq!(after_edit.creators, Vec::<String>::new());
    assert_eq!(after_edit.summary, None);
    assert_eq!(after_edit.release_year, None);
    assert_eq!(after_edit.identifier("doi"), Some("10.1000/new-doi"));

    // 2. Unedited peer with higher entries.hlc (e.g. feed poll) MUST NOT overwrite user edit
    let poll_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let poll_hlc = HlcTimestamp::from_datetime(poll_ts, "peer-stale").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: paper.id.clone(),
                kind: EntryKind::Paper,
                title: "subnlogn.pdf".to_owned(),
                creators: vec!["Resurrected Author".to_owned()],
                url: Some("https://example.org/subnlogn.pdf".to_owned()),
                published_at: None,
                release_year: Some(2020),
                summary: Some("Resurrected summary".to_owned()),
                thumbnail_url: None,
                metadata: Some(serde_json::json!({})),
                identifiers: vec![crate::db::EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/old-doi".to_owned(),
                }],
                merged_into_id: None,
                created_at: Some(paper.created_at),
                updated_at: Some(poll_ts),
                hlc: poll_hlc,
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let protected = db.catalog().get_entry_detail(&paper.id).await.unwrap().unwrap().entry;
    assert_eq!(protected.kind, EntryKind::Article);
    assert_eq!(protected.title, "Integer multiplication in time O(n log n)");
    assert_eq!(protected.creators, Vec::<String>::new());
    assert_eq!(protected.summary, None);
    assert_eq!(protected.identifier("doi"), Some("10.1000/new-doi"));

    // 3. Unedited placeholder title is upgraded even when incoming entries.hlc is older
    let placeholder_paper = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "draft.pdf".to_owned(),
            url: Some("https://example.org/draft.pdf".to_owned()),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let older_ts = UtcDateTime::now() - SignedDuration::from_secs(60);
    let older_hlc = HlcTimestamp::from_datetime(older_ts, "peer-enricher").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-enricher".to_owned(),
            entries: vec![SyncEntryRecord {
                id: placeholder_paper.id.clone(),
                kind: EntryKind::Paper,
                title: "A Real Paper Title".to_owned(),
                creators: vec!["Jane Doe".to_owned()],
                url: Some("https://example.org/draft.pdf".to_owned()),
                published_at: None,
                release_year: Some(2025),
                summary: None,
                thumbnail_url: None,
                metadata: Some(serde_json::json!({})),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(older_ts),
                updated_at: Some(older_ts),
                hlc: older_hlc,
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let upgraded =
        db.catalog().get_entry_detail(&placeholder_paper.id).await.unwrap().unwrap().entry;
    assert_eq!(upgraded.title, "A Real Paper Title");
    assert_eq!(upgraded.creators, vec!["Jane Doe"]);
}

#[tokio::test]
async fn test_peer_sync_equal_edited_hlc_thumbnail_preservation_and_date_harmonization() {
    use crate::db::{DbError, UpdateEntryInput};

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let arxiv_url = "https://arxiv.org/abs/2301.07041";
    let paper = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Paper),
            title: "Original Paper".to_owned(),
            creators: vec!["Author One".to_owned()],
            url: Some(arxiv_url.to_owned()),
            published_at: Some(UtcDateTime::parse_rfc3339("2023-01-17T12:00:00Z").unwrap()),
            release_year: Some(2023),
            thumbnail_url: Some("https://cdn.example.org/cover.jpg".to_owned()),
            identifiers: vec![crate::db::EntryIdentifier {
                scheme: "arxiv".to_owned(),
                value: "2301.07041".to_owned(),
            }],
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // 1. IncomingEdit with thumbnail_url: None preserves existing thumbnail, and with empty
    //    identifiers does NOT resurrect deleted `arxiv` identifier from URL.
    let edit_ts = UtcDateTime::now() + SignedDuration::from_secs(15);
    let edit_hlc = HlcTimestamp::from_datetime(edit_ts, "peer-a").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![SyncEntryRecord {
                id: paper.id.clone(),
                kind: EntryKind::Paper,
                title: "Edited Title".to_owned(),
                creators: vec!["Curated Author".to_owned()],
                url: Some(arxiv_url.to_owned()),
                published_at: None,
                release_year: Some(2024),
                summary: None,
                thumbnail_url: None,
                metadata: Some(serde_json::json!({ "edited_hlc": edit_hlc })),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(paper.created_at),
                updated_at: Some(edit_ts),
                hlc: edit_hlc.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let after_edit = db.catalog().get_entry_detail(&paper.id).await.unwrap().unwrap().entry;
    assert_eq!(after_edit.title, "Edited Title");
    assert_eq!(after_edit.thumbnail_url.as_deref(), Some("https://cdn.example.org/cover.jpg"));
    assert_eq!(
        after_edit.identifier("arxiv"),
        None,
        "deleted arxiv identifier must not be resurrected from URL on IncomingEdit"
    );

    // 2. Equal edited_hlc re-sync must preserve curated edits (never revert to unedited heuristics)
    let newer_generic_hlc =
        HlcTimestamp::from_datetime(edit_ts + SignedDuration::from_secs(5), "peer-b").encode();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            entries: vec![SyncEntryRecord {
                id: paper.id.clone(),
                kind: EntryKind::Paper,
                title: "Different Title Same Edit HLC".to_owned(),
                creators: vec!["Other Author".to_owned()],
                url: Some(arxiv_url.to_owned()),
                published_at: None,
                release_year: Some(2019),
                summary: Some("Unexpected summary".to_owned()),
                thumbnail_url: None,
                metadata: Some(serde_json::json!({ "edited_hlc": edit_hlc })),
                identifiers: vec![crate::db::EntryIdentifier {
                    scheme: "doi".to_owned(),
                    value: "10.1000/sneaky".to_owned(),
                }],
                merged_into_id: None,
                created_at: Some(paper.created_at),
                updated_at: Some(edit_ts),
                hlc: newer_generic_hlc,
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let after_equal = db.catalog().get_entry_detail(&paper.id).await.unwrap().unwrap().entry;
    assert_eq!(after_equal.title, "Edited Title");
    assert_eq!(after_equal.summary, None);
    assert_eq!(after_equal.identifier("doi"), None);

    // 3. update_entry date/year harmonization & strict identifier validation
    let d1 = UtcDateTime::parse_rfc3339("2025-05-10T12:00:00Z").unwrap();
    let updated_date = db
        .catalog()
        .update_entry(
            &paper.id,
            &UpdateEntryInput {
                published_at: crate::util::Patch::Set(d1),
                release_year: crate::util::Patch::Set(2024), // stale pre-filled year while date changed
                ..UpdateEntryInput::default()
            },
        )
        .await
        .unwrap()
        .entry;
    assert_eq!(updated_date.release_year, Some(2025));
    assert_eq!(
        updated_date.published_at.map(UtcDateTime::to_ymd_string).as_deref(),
        Some("2025-05-10")
    );

    // Changing only pre-filled Year while Date stays identical clears mismatched Date
    let updated_year = db
        .catalog()
        .update_entry(
            &paper.id,
            &UpdateEntryInput {
                published_at: crate::util::Patch::Set(d1),
                release_year: crate::util::Patch::Set(2021),
                ..UpdateEntryInput::default()
            },
        )
        .await
        .unwrap()
        .entry;
    assert_eq!(updated_year.release_year, Some(2021));
    assert_eq!(updated_year.published_at, None);

    // Invalid DOI fails with InvalidInput instead of silently clearing
    let bad_doi = db
        .catalog()
        .update_entry(
            &paper.id,
            &UpdateEntryInput {
                identifier_updates: vec![("doi".to_owned(), Some("not-a-doi".to_owned()))],
                ..UpdateEntryInput::default()
            },
        )
        .await;
    assert!(matches!(bad_doi, Err(DbError::InvalidInput(_))));
}

#[tokio::test]
async fn test_peer_sync_feed_include_shorts_hlc_lww_and_legacy_wire_compat() {
    // 1. Wire backwards-compat: JSON omitting `include_shorts` defaults to `false`
    let legacy_json = r#"{"feed_url":"https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw","source_type":"youtube","poll_interval":30,"is_active":true,"hlc":"0000000000001-0000-p1"}"#;
    let parsed_legacy: SyncFeedSource = serde_json::from_str(legacy_json).unwrap();
    assert!(!parsed_legacy.include_shorts);

    // 2. Server-to-peer sync_seq bump + peer-to-server HLC LWW merge for `include_shorts`
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw")
            .unwrap();
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &feed_url,
            crate::db::CreateFeedParams {
                title: Some("3Blue1Brown"),
                poll_interval: 30,
                thumbnail_url: Some("https://yt3.googleusercontent.com/ytc/3b1b=s900"),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(!feed.include_shorts);

    let (sync1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-shorts".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let synced_feed_1 = sync1.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert!(!synced_feed_1.feed_source.as_ref().unwrap().include_shorts);
    let seq_after_create = sync1.sync_seq;

    // Toggle include_shorts = true locally -> trigger bumps sync_seq -> incremental sync delivers it
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { include_shorts: Some(true), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let (sync2, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-shorts".to_owned(),
            since_seq: seq_after_create,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(sync2.sync_seq > seq_after_create);
    let synced_feed_2 = sync2.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert!(synced_feed_2.feed_source.as_ref().unwrap().include_shorts);

    // Incoming newer HLC toggling include_shorts = false wins via LWW
    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "android-shorts").encode();
    let mut rec = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Youtube,
        Some("3Blue1Brown"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    rec.feed_source.as_mut().unwrap().include_shorts = false;
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-shorts".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().include_shorts);

    // Incoming older HLC trying to flip include_shorts back to true loses via LWW
    let older_ts = UtcDateTime::now() - SignedDuration::from_secs(60);
    let older_hlc = HlcTimestamp::from_datetime(older_ts, "android-old").encode();
    let mut stale_rec = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Youtube,
        Some("3Blue1Brown"),
        None,
        true,
        None,
        None,
        &older_hlc,
    );
    stale_rec.feed_source.as_mut().unwrap().include_shorts = true;
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-old".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![stale_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().include_shorts);
}

#[tokio::test]
async fn test_peer_sync_feed_fetch_full_content_hlc_lww_and_legacy_wire_compat() {
    // 1. Wire backwards-compat: JSON omitting `fetch_full_content` defaults to `false`
    let legacy_json = r#"{"feed_url":"https://example.com/rss.xml","source_type":"rss","poll_interval":30,"is_active":true,"hlc":"0000000000001-0000-p1"}"#;
    let parsed_legacy: SyncFeedSource = serde_json::from_str(legacy_json).unwrap();
    assert!(!parsed_legacy.fetch_full_content);

    // 2. Server-to-peer sync_seq bump + peer-to-server HLC LWW merge for `fetch_full_content`
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Summary Feed"), None).await.unwrap();
    assert!(!feed.fetch_full_content);

    let (sync1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-full".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let synced_feed_1 = sync1.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert!(!synced_feed_1.feed_source.as_ref().unwrap().fetch_full_content);
    let seq_after_create = sync1.sync_seq;

    // Toggle fetch_full_content = true locally -> trigger bumps sync_seq -> incremental sync delivers it
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { fetch_full_content: Some(true), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let (sync2, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-full".to_owned(),
            since_seq: seq_after_create,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(sync2.sync_seq > seq_after_create);
    let synced_feed_2 = sync2.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert!(synced_feed_2.feed_source.as_ref().unwrap().fetch_full_content);

    // Incoming newer HLC toggling fetch_full_content = false wins via LWW
    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "android-full").encode();
    let mut rec = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Rss,
        Some("Summary Feed"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    rec.feed_source.as_mut().unwrap().fetch_full_content = false;
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-full".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().fetch_full_content);

    // Incoming older HLC trying to flip fetch_full_content back to true loses via LWW
    let older_ts = UtcDateTime::now() - SignedDuration::from_secs(60);
    let older_hlc = HlcTimestamp::from_datetime(older_ts, "android-old").encode();
    let mut stale_rec = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Rss,
        Some("Summary Feed"),
        None,
        true,
        None,
        None,
        &older_hlc,
    );
    stale_rec.feed_source.as_mut().unwrap().fetch_full_content = true;
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-old".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![stale_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!db.feeds().get(&feed.id).await.unwrap().unwrap().fetch_full_content);
}

#[tokio::test]
async fn test_sync_youtube_feed_url_change_clears_stale_thumbnail_and_playlist_channel_metadata() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let chan_a_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCAAAAAAAAAAAAAAAAAAAAAA")
            .unwrap();
    let playlist_url = "https://www.youtube.com/feeds/videos.xml?playlist_id=PL9876543210fedcba";
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &chan_a_url,
            crate::db::CreateFeedParams {
                title: Some("Channel A"),
                poll_interval: 30,
                thumbnail_url: Some("https://yt3.googleusercontent.com/ytc/stale-avatar=s900"),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(feed.thumbnail_url.is_some());

    let newer_ts = UtcDateTime::now() + SignedDuration::from_secs(30);
    let newer_hlc = HlcTimestamp::from_datetime(newer_ts, "android-yt").encode();
    let rec = make_feed_sync_entry(
        &feed.id,
        playlist_url,
        FeedType::Youtube,
        Some("Playlist Feed"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-yt".to_owned(),
            since_seq: 0,
            entries: vec![rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let after = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after.url.as_str(), playlist_url);
    assert_eq!(after.thumbnail_url, None);
    let detail = db.catalog().get_entry_detail(&feed.id).await.unwrap().unwrap();
    assert_eq!(detail.entry.thumbnail_url, None);
    assert_eq!(detail.entry.url, None);
    assert_eq!(detail.entry.identifier("youtube"), None);
    let match_key: Option<String> =
        sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
            .bind(&feed.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(match_key, None);
}

#[tokio::test]
async fn test_sync_strips_url_placeholder_feed_titles_and_heals_poisoned_server_title() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let yt_url = "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw";
    let second_channel_url =
        "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw";

    // 1. New feed synced from an older Android peer with feed_title = feed_url must store NULL, not the URL
    let hlc_1 = HlcTimestamp::from_datetime(UtcDateTime::now(), "android-legacy").encode();
    let poisoned_new = make_feed_sync_entry(
        &deterministic_feed_id(yt_url),
        yt_url,
        FeedType::Youtube,
        Some(yt_url),
        None,
        true,
        None,
        None,
        &hlc_1,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-legacy".to_owned(),
            since_seq: 0,
            entries: vec![poisoned_new],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let inserted = db.feeds().get(&deterministic_feed_id(yt_url)).await.unwrap().unwrap();
    assert_eq!(inserted.title, None, "incoming URL placeholder feed_title must be stripped");

    // 2. Once server has a real title, a newer HLC carrying a URL/generic placeholder MUST NOT overwrite it
    //    AND must advance server's HLC above the incoming HLC so legacy peers converge.
    assert_eq!(
        db.feeds().set_title_if_placeholder(&inserted.id, "3Blue1Brown").await.unwrap().as_deref(),
        Some("3Blue1Brown")
    );
    let hlc_2 = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(30),
        "android-legacy",
    )
    .encode();
    let poisoned_update = make_feed_sync_entry(
        &inserted.id,
        yt_url,
        FeedType::Youtube,
        Some(yt_url),
        None,
        true,
        None,
        None,
        &hlc_2,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-legacy".to_owned(),
            since_seq: 0,
            entries: vec![poisoned_update],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        db.feeds().get(&inserted.id).await.unwrap().unwrap().title.as_deref(),
        Some("3Blue1Brown")
    );
    let guarded_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&inserted.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        guarded_hlc > hlc_2,
        "server must mint HLC > incoming poisoned HLC so legacy peer converges ({guarded_hlc} > {hlc_2})"
    );

    // 3. If server already had a poisoned URL in feed_title with a newer HLC, a real title from an
    //    older peer heals it, advances HLC above future_hlc, and does NOT clobber newer language/summary/thumbnail.
    let feed2 = db
        .feeds()
        .create(FeedType::Youtube, &Url::parse(second_channel_url).unwrap(), None, None)
        .await
        .unwrap();
    let future_hlc =
        HlcTimestamp::from_datetime(UtcDateTime::now() + SignedDuration::from_secs(60), "server")
            .encode();
    sqlx::query(
        "UPDATE feed_sources SET feed_title = ?, language = 'en', hlc = ? WHERE collection_id = ?",
    )
    .bind(second_channel_url)
    .bind(&future_hlc)
    .bind(&feed2.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "UPDATE entries SET summary = 'Server Desc', thumbnail_url = 'https://yt3.googleusercontent.com/server.jpg' WHERE id = ?",
    )
    .bind(&feed2.id)
    .execute(db.pool())
    .await
    .unwrap();

    let older_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() - SignedDuration::from_secs(60),
        "android-new",
    )
    .encode();
    let mut healing_update = make_feed_sync_entry(
        &feed2.id,
        second_channel_url,
        FeedType::Youtube,
        Some("Rick Astley"),
        None,
        true,
        None,
        None,
        &older_hlc,
    );
    healing_update.summary = Some("Stale Peer Desc".to_owned());
    healing_update.thumbnail_url = Some("https://yt3.googleusercontent.com/stale.jpg".to_owned());
    if let Some(fs) = healing_update.feed_source.as_mut() {
        fs.language = Some("fr".to_owned());
    }
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-new".to_owned(),
            since_seq: 0,
            entries: vec![healing_update],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after2 = db.feeds().get(&feed2.id).await.unwrap().unwrap();
    assert_eq!(after2.title.as_deref(), Some("Rick Astley"));
    assert_eq!(
        after2.language.as_deref(),
        Some("en"),
        "older peer must not clobber newer language"
    );
    assert_eq!(
        after2.description.as_deref(),
        Some("Server Desc"),
        "older peer must not clobber newer summary"
    );
    assert_eq!(
        after2.thumbnail_url.as_deref(),
        Some("https://yt3.googleusercontent.com/server.jpg"),
        "older peer must not clobber newer thumbnail_url"
    );
    let healed_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&feed2.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        healed_hlc > future_hlc,
        "healing older peer must advance HLC past poisoned server HLC ({healed_hlc} > {future_hlc})"
    );
    let entry2_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&feed2.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(entry2_title, "Rick Astley");

    // 4. Explicit LWW rename of a non-YouTube feed to its domain name (e.g. "lobste.rs") MUST converge
    let lobsters_url = "https://lobste.rs/rss";
    let lobsters = db
        .feeds()
        .create(FeedType::Rss, &Url::parse(lobsters_url).unwrap(), Some("Lobsters"), None)
        .await
        .unwrap();
    let rename_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(90),
        "android-rename",
    )
    .encode();
    let rename_rec = make_feed_sync_entry(
        &lobsters.id,
        lobsters_url,
        FeedType::Rss,
        Some("lobste.rs"),
        None,
        true,
        None,
        None,
        &rename_hlc,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-rename".to_owned(),
            since_seq: 0,
            entries: vec![rename_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        db.feeds().get(&lobsters.id).await.unwrap().unwrap().title.as_deref(),
        Some("lobste.rs")
    );

    // 5. Diverged entries.title heals on sync even on older HLC (!config_newer) when feed_title already matches
    let diverged_url =
        "https://www.youtube.com/feeds/videos.xml?channel_id=UC2C_jShtL725hvbm1arSV9w";
    let diverged = db
        .feeds()
        .create(FeedType::Youtube, &Url::parse(diverged_url).unwrap(), Some("CGP Grey"), None)
        .await
        .unwrap();
    let server_future_hlc =
        HlcTimestamp::from_datetime(UtcDateTime::now() + SignedDuration::from_secs(180), "server")
            .encode();
    sqlx::query("UPDATE feed_sources SET hlc = ? WHERE collection_id = ?")
        .bind(&server_future_hlc)
        .bind(&diverged.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET title = ? WHERE id = ?")
        .bind(diverged_url)
        .bind(&diverged.id)
        .execute(db.pool())
        .await
        .unwrap();
    let older_sync_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() - SignedDuration::from_secs(30),
        "android-sync",
    )
    .encode();
    let diverged_rec = make_feed_sync_entry(
        &diverged.id,
        diverged_url,
        FeedType::Youtube,
        Some("CGP Grey"),
        None,
        true,
        None,
        None,
        &older_sync_hlc,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-sync".to_owned(),
            since_seq: 0,
            entries: vec![diverged_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let diverged_entry_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&diverged.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(diverged_entry_title, "CGP Grey");

    // 6. Syncing a URL change off a host-fallback title clears old host fallback without minting HLC
    let old_blog_url = "https://old.example.com/rss";
    let new_blog_url = "https://new.other.org/rss";
    let blog = db
        .feeds()
        .create(FeedType::Rss, &Url::parse(old_blog_url).unwrap(), Some("old.example.com"), None)
        .await
        .unwrap();
    let url_change_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(240),
        "android-edit",
    )
    .encode();
    let url_change_rec = make_feed_sync_entry(
        &blog.id,
        new_blog_url,
        FeedType::Rss,
        None,
        None,
        true,
        None,
        None,
        &url_change_hlc,
    );
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-edit".to_owned(),
            since_seq: 0,
            entries: vec![url_change_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let moved_blog = db.feeds().get(&blog.id).await.unwrap().unwrap();
    assert_eq!(moved_blog.url.as_str(), new_blog_url);
    assert_eq!(moved_blog.title, None, "old host fallback must clear on synced URL change");
    let moved_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&blog.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(moved_hlc, url_change_hlc, "must not mint spurious HLC defending old host fallback");
}

#[tokio::test]
async fn test_collection_memberships_digest_and_snapshot_anti_entropy() {
    // Cross-stack golden vectors shared with Android PeerSyncAntiEntropyTest
    assert_eq!(
        canonicalize_and_digest_memberships(&[]),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        canonicalize_and_digest_memberships(&[
            ("col-a".to_owned(), "entry-1".to_owned()),
            ("col-a".to_owned(), "entry-2".to_owned()),
            ("col-b".to_owned(), "entry-3".to_owned()),
        ]),
        "ef8a21591a30d190f2fe54f0fb20ced13da3b0a9bf8eb4fbfd8a2a6e08e50b4a"
    );

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();

    let list = catalog
        .create_manual_collection("1001 Albums", None, CollectionRole::List, None, None)
        .await
        .unwrap();
    let album_1 = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kind of Blue".to_owned(),
            creators: vec!["Miles Davis".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    let album_2 = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In Rainbows".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();
    let album_dup = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "In Rainbows Alternate".to_owned(),
            creators: vec!["Radiohead".to_owned()],
            ..Default::default()
        })
        .await
        .unwrap();

    catalog.add_collection_entry(&list.id, &album_1.id, None).await.unwrap();
    catalog.add_collection_entry(&list.id, &album_2.id, None).await.unwrap();
    catalog.add_collection_entry(&list.id, &album_dup.id, None).await.unwrap();
    catalog.add_collection_entry(STARRED_COLLECTION_ID, &album_1.id, None).await.unwrap();

    // Feed and tag memberships must NOT appear in manual/want/system anti-entropy digest/snapshot
    let feed = db
        .feeds()
        .create(FeedType::Rss, &Url::parse("https://example.com/feed.xml").unwrap(), None, None)
        .await
        .unwrap();
    let post_url = Url::parse("https://example.com/post-1").unwrap();
    let item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Post",
            url: &post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.tags().add_to_item(&item.id, "jazz").await.unwrap();

    // Merge duplicate album so only live non-merged members remain
    catalog.merge_entries(&album_dup.id, &album_2.id).await.unwrap();

    // 1. Paginated response (has_more = true) omits digest until caught up
    let (partial, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "peer-ae".to_owned(),
                since_seq: 0,
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(partial.has_more);
    assert!(partial.collection_memberships_digest.is_none());

    // 2. Caught-up response includes digest matching the snapshot
    let (caught_up, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-ae".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!caught_up.has_more);
    assert!(!caught_up.reset_required);
    let digest = caught_up.collection_memberships_digest.clone().expect("digest on caught-up sync");

    let snapshot = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(snapshot.digest, digest);
    assert_eq!(snapshot.sync_seq, caught_up.sync_seq);
    assert_eq!(snapshot.collections.len(), 2, "only manual list and Starred (no feed/tag/dynamic)");
    let list_group = snapshot.collections.iter().find(|g| g.collection_id == list.id).unwrap();
    let mut expected_list_ids = vec![album_1.id.clone(), album_2.id.clone()];
    expected_list_ids.sort();
    assert_eq!(list_group.entry_ids, expected_list_ids);
    let starred_group =
        snapshot.collections.iter().find(|g| g.collection_id == STARRED_COLLECTION_ID).unwrap();
    assert_eq!(starred_group.entry_ids, vec![album_1.id.clone()]);

    // 3. Idle delta sync (since_seq == current_seq, empty delta) STILL carries the digest
    let (idle, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-ae".to_owned(),
            since_seq: caught_up.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(idle.entries.is_empty());
    assert!(idle.collection_entries.is_empty());
    assert_eq!(idle.collection_memberships_digest.as_deref(), Some(digest.as_str()));

    // 4. Cursor-out-of-range reset_required response omits digest
    let (reset_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-ae".to_owned(),
            since_seq: caught_up.sync_seq + 500,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(reset_resp.reset_required);
    assert!(reset_resp.collection_memberships_digest.is_none());

    // 5. Removing an album from the list changes the digest and updates the snapshot
    catalog.remove_collection_entry(&list.id, &album_1.id).await.unwrap();
    let after_remove = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_ne!(after_remove.digest, digest);
    let updated_list =
        after_remove.collections.iter().find(|g| g.collection_id == list.id).unwrap();
    assert_eq!(updated_list.entry_ids, vec![album_2.id]);
}

#[tokio::test]
async fn test_collection_memberships_snapshot_filters_and_binary_ordering() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let catalog = db.catalog();
    let now = UtcDateTime::now().to_rfc3339();
    let hlc = HlcTimestamp::from_datetime(UtcDateTime::now(), "test").encode();

    // Empty DB returns current sync_clock.current_seq, empty collections, and empty SHA-256 digest
    let initial_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let empty_snap = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(empty_snap.sync_seq, initial_seq);
    assert_eq!(empty_snap.collections.len(), 0);
    assert_eq!(
        empty_snap.digest,
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );

    // Create two manual lists with mixed-case IDs to exercise COLLATE BINARY ("col-B" < "col-a")
    for (col_id, title) in [("col-B", "Upper List"), ("col-a", "Lower List")] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'collection', ?, ?, ?, ?)",
        )
        .bind(col_id)
        .bind(title)
        .bind(&now)
        .bind(&now)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES (?, ?, 'list')",
        )
        .bind(col_id)
        .bind(col_id)
        .execute(db.pool())
        .await
        .unwrap();
    }

    // Empty manual list must be omitted from snapshot
    let _empty_list = catalog
        .create_manual_collection("Empty List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    let album = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Kind of Blue".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let song = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Song),
            title: "So What".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let merged_entry = catalog
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Album),
            title: "Merged Album".to_owned(),
            ..Default::default()
        })
        .await
        .unwrap();
    let merged_col = catalog
        .create_manual_collection("Merged List", None, CollectionRole::List, None, None)
        .await
        .unwrap();

    // Live memberships: col-B, col-a, and Want to Read (all included)
    catalog.add_collection_entry("col-B", &album.id, None).await.unwrap();
    catalog.add_collection_entry("col-a", &album.id, None).await.unwrap();
    catalog.add_collection_entry(WANT_TO_READ_COLLECTION_ID, &album.id, None).await.unwrap();

    // Excluded memberships:
    // 1. UP_NEXT_COLLECTION_ID (role = 'system')
    catalog.add_collection_entry(UP_NEXT_COLLECTION_ID, &album.id, None).await.unwrap();
    // 2. Album -> Song container (no collection_specs row)
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&album.id)
    .bind(&song.id)
    .bind(&now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    // 3. Dynamic list (rule_json IS NOT NULL) with stray collection_entries row
    let dynamic_col_id: String = sqlx::query_scalar(
        "SELECT collection_id FROM collection_specs WHERE rule_json IS NOT NULL LIMIT 1",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES (?, ?, ?, ?)",
    )
    .bind(&dynamic_col_id)
    .bind(&album.id)
    .bind(&now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    // 4. Raw collection_entries rows whose entry or collection has merged_into_id IS NOT NULL
    sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
        .bind(&album.id)
        .bind(&merged_entry.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = 'col-B' WHERE id = ?")
        .bind(&merged_col.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
         VALUES ('col-B', ?, ?, ?), (?, ?, ?, ?)",
    )
    .bind(&merged_entry.id)
    .bind(&now)
    .bind(&hlc)
    .bind(&merged_col.id)
    .bind(&album.id)
    .bind(&now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let snap = db.sync().list_collection_memberships_snapshot().await.unwrap();
    let expected_pairs = vec![
        ("col-B".to_owned(), album.id.clone()),
        ("col-a".to_owned(), album.id.clone()),
        (WANT_TO_READ_COLLECTION_ID.to_owned(), album.id.clone()),
    ];
    assert_eq!(snap.digest, canonicalize_and_digest_memberships(&expected_pairs));
    let returned_col_ids: Vec<&str> =
        snap.collections.iter().map(|g| g.collection_id.as_str()).collect();
    // ASCII binary order: WANT_TO_READ UUID ('2'...) < "col-B" ('c','o','l','-','B') < "col-a"
    assert_eq!(returned_col_ids, vec![WANT_TO_READ_COLLECTION_ID, "col-B", "col-a"]);

    // Post-write digest consistency: ingesting a new membership in merge_peer_state reflects it immediately
    let incoming_hlc =
        HlcTimestamp::from_datetime(UtcDateTime::now() + SignedDuration::from_secs(10), "android")
            .encode();
    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-digest".to_owned(),
            since_seq: snap.sync_seq,
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: "col-B".to_owned(),
                entry_id: song.id.clone(),
                position: None,
                added_at: UtcDateTime::now(),
                hlc: incoming_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!resp.has_more);
    assert!(!resp.reset_required);
    let post_snap = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(resp.collection_memberships_digest.as_deref(), Some(post_snap.digest.as_str()));
    assert_ne!(post_snap.digest, snap.digest);

    // candidates.is_empty() branch: bump sync_clock without syncable rows -> digest still returned
    let bumped_seq = post_snap.sync_seq + 5;
    sqlx::query("UPDATE sync_clock SET current_seq = ? WHERE id = 1")
        .bind(bumped_seq)
        .execute(db.pool())
        .await
        .unwrap();
    let (empty_candidates_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-digest".to_owned(),
            since_seq: post_snap.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        empty_candidates_resp.collection_memberships_digest.as_deref(),
        Some(post_snap.digest.as_str())
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_podcast_feed_settings_hlc_lww_and_legacy_wire_compat() {
    use crate::domain::{NewEpisodesAction, PodcastFeedSettingsPatch, VolumeBoost};

    // 1. Legacy wire compatibility: JSON omitting all podcast settings deserializes as None
    //    with `has_podcast_settings() == false` and `has_volume_boost() == false`.
    let legacy_json = r#"{"feed_url":"https://pod.example.com/rss.xml","source_type":"podcast","poll_interval":30,"is_active":true,"hlc":"0000000000001-0000-p1"}"#;
    let legacy: SyncFeedSource = serde_json::from_str(legacy_json).unwrap();
    assert!(!legacy.has_podcast_settings());
    assert!(!legacy.has_volume_boost());
    assert_eq!(legacy.auto_download_episodes, None);
    assert_eq!(legacy.custom_playback_speed, None);
    assert_eq!(legacy.skip_intro_secs, None);
    assert_eq!(legacy.skip_ending_secs, None);
    assert_eq!(legacy.skip_silence, None);
    assert_eq!(legacy.volume_boost, None);
    assert_eq!(legacy.new_episodes_action, None);
    assert_eq!(legacy.include_filter, None);
    assert_eq!(legacy.exclude_filter, None);
    assert_eq!(legacy.min_duration_secs, None);

    // 2. Local update triggers sync_seq bump via migration 032/040 trigger + outbound emission
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://pod.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Sync Pod"), None).await.unwrap();
    assert_eq!(feed.podcast_settings.volume_boost, None);
    let (sync1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-pod".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let seq1 = sync1.sync_seq;
    let initial_emitted =
        sync1.entries.iter().find(|e| e.id == feed.id).unwrap().feed_source.as_ref().unwrap();
    assert_eq!(initial_emitted.volume_boost.as_deref(), Some("default"));

    let patch = PodcastFeedSettingsPatch {
        auto_download_episodes: Some(true),
        custom_playback_speed: Some(Some(1.75)),
        skip_intro_secs: Some(45),
        skip_ending_secs: Some(60),
        skip_silence: Some(Some(true)),
        volume_boost: Some(Some(VolumeBoost::LightBoost)),
        new_episodes_action: Some(NewEpisodesAction::QueueTop),
        include_filter: Some("interview".to_owned()),
        exclude_filter: Some("bonus".to_owned()),
        min_duration_secs: Some(Some(900)),
    };
    assert!(
        db.feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { podcast_settings: Some(&patch), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );

    let (sync2, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-pod".to_owned(),
            since_seq: seq1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(sync2.sync_seq > seq1, "migration 032/040 trigger must bump sync_seq");
    let emitted =
        sync2.entries.iter().find(|e| e.id == feed.id).unwrap().feed_source.as_ref().unwrap();
    assert!(emitted.has_podcast_settings());
    assert!(emitted.has_volume_boost());
    assert_eq!(emitted.auto_download_episodes, Some(true));
    assert_eq!(emitted.custom_playback_speed, Some(1.75));
    assert_eq!(emitted.skip_intro_secs, Some(45));
    assert_eq!(emitted.skip_ending_secs, Some(60));
    assert_eq!(emitted.skip_silence, Some(true));
    assert_eq!(emitted.volume_boost.as_deref(), Some("light_boost"));
    assert_eq!(emitted.new_episodes_action, Some(NewEpisodesAction::QueueTop));
    assert_eq!(emitted.include_filter.as_deref(), Some("interview"));
    assert_eq!(emitted.exclude_filter.as_deref(), Some("bonus"));
    assert_eq!(emitted.min_duration_secs, Some(900));

    // 2b. Legacy pre-M1 peer sending a newer HLC with omitted podcast settings updates poll_interval
    //     WITHOUT clobbering any existing podcast settings or volume_boost!
    let legacy_newer_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(15),
        "legacy-peer",
    )
    .encode();
    let mut legacy_newer = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &legacy_newer_hlc,
    );
    legacy_newer.feed_source.as_mut().unwrap().poll_interval = 90;
    assert!(!legacy_newer.feed_source.as_ref().unwrap().has_podcast_settings());
    assert!(!legacy_newer.feed_source.as_ref().unwrap().has_volume_boost());
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![legacy_newer],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_legacy = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_legacy.poll_interval, 90);
    assert!(after_legacy.podcast_settings.auto_download_episodes);
    assert_eq!(after_legacy.podcast_settings.custom_playback_speed, Some(1.75));
    assert_eq!(after_legacy.podcast_settings.skip_intro_secs, 45);
    assert_eq!(after_legacy.podcast_settings.skip_ending_secs, 60);
    assert_eq!(after_legacy.podcast_settings.skip_silence, Some(true));
    assert_eq!(after_legacy.podcast_settings.volume_boost, Some(VolumeBoost::LightBoost));
    assert_eq!(after_legacy.podcast_settings.new_episodes_action, NewEpisodesAction::QueueTop);
    assert_eq!(after_legacy.podcast_settings.include_filter, "interview");
    assert_eq!(after_legacy.podcast_settings.exclude_filter, "bonus");
    assert_eq!(after_legacy.podcast_settings.min_duration_secs, Some(900));

    // 2c. Pre-volume_boost peer that sends the 9 older podcast fields but omits `volume_boost`
    //     updates those 9 fields WITHOUT clobbering existing `volume_boost`!
    let pre_vb_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(20),
        "pre-vb-peer",
    )
    .encode();
    let mut pre_vb_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &pre_vb_hlc,
    );
    let pre_vb_fs = pre_vb_entry.feed_source.as_mut().unwrap();
    pre_vb_fs.auto_download_episodes = Some(true);
    pre_vb_fs.skip_intro_secs = Some(22);
    pre_vb_fs.skip_ending_secs = Some(60);
    pre_vb_fs.skip_silence = Some(true);
    pre_vb_fs.volume_boost = None; // omitted by pre-volume_boost peer
    pre_vb_fs.new_episodes_action = Some(NewEpisodesAction::QueueTop);
    pre_vb_fs.include_filter = Some("interview".to_owned());
    pre_vb_fs.exclude_filter = Some("bonus".to_owned());
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "pre-vb-peer".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![pre_vb_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_pre_vb = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_pre_vb.podcast_settings.skip_intro_secs, 22);
    assert_eq!(
        after_pre_vb.podcast_settings.volume_boost,
        Some(VolumeBoost::LightBoost),
        "pre-volume_boost peer omitting volume_boost must preserve existing value"
    );

    // 3. Incoming newer HLC from modern peer wins via LWW (including explicit volume_boost preset)
    let newer_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(30),
        "android-pod",
    )
    .encode();
    let mut incoming = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    let fs = incoming.feed_source.as_mut().unwrap();
    fs.auto_download_episodes = Some(false);
    fs.custom_playback_speed = Some(9.9); // sanitized to 3.5
    fs.skip_intro_secs = Some(12);
    fs.skip_ending_secs = Some(0);
    fs.skip_silence = Some(false);
    fs.volume_boost = Some("off".to_owned());
    fs.new_episodes_action = Some(NewEpisodesAction::QueueBottom);
    fs.include_filter = Some(" deep ".to_owned());
    fs.exclude_filter = Some(String::new());
    fs.min_duration_secs = None;
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-pod".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![incoming],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let after_newer = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert!(!after_newer.podcast_settings.auto_download_episodes);
    assert_eq!(after_newer.podcast_settings.custom_playback_speed, Some(3.5));
    assert_eq!(after_newer.podcast_settings.skip_intro_secs, 12);
    assert_eq!(after_newer.podcast_settings.skip_silence, Some(false));
    assert_eq!(after_newer.podcast_settings.volume_boost, Some(VolumeBoost::Off));
    assert_eq!(after_newer.podcast_settings.new_episodes_action, NewEpisodesAction::QueueBottom);
    assert_eq!(after_newer.podcast_settings.include_filter, "deep");
    assert_eq!(after_newer.podcast_settings.min_duration_secs, None);

    // 3b. Modern peer explicitly sending volume_boost = "default" clears it back to None,
    //     and unknown future strings sanitize safely to None without failing SQLite CHECK.
    let reset_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(40),
        "android-pod",
    )
    .encode();
    let mut reset_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &reset_hlc,
    );
    let rfs = reset_entry.feed_source.as_mut().unwrap();
    rfs.auto_download_episodes = Some(false);
    rfs.skip_intro_secs = Some(12);
    rfs.skip_ending_secs = Some(0);
    rfs.skip_silence = Some(false);
    rfs.volume_boost = Some("default".to_owned());
    rfs.new_episodes_action = Some(NewEpisodesAction::QueueBottom);
    rfs.include_filter = Some("deep".to_owned());
    rfs.exclude_filter = Some(String::new());
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-pod".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![reset_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_reset = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_reset.podcast_settings.volume_boost, None);

    let unknown_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(50),
        "future-peer",
    )
    .encode();
    let mut unknown_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &unknown_hlc,
    );
    let ufs = unknown_entry.feed_source.as_mut().unwrap();
    ufs.volume_boost = Some("ultra_future_boost".to_owned());
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "future-peer".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![unknown_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        db.feeds().get(&feed.id).await.unwrap().unwrap().podcast_settings.volume_boost,
        None
    );

    // 4. Older HLC trying to overwrite podcast settings loses via LWW
    let older_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() - SignedDuration::from_secs(60),
        "android-old",
    )
    .encode();
    let mut stale = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &older_hlc,
    );
    stale.feed_source.as_mut().unwrap().auto_download_episodes = Some(true);
    stale.feed_source.as_mut().unwrap().skip_intro_secs = Some(99);
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-old".to_owned(),
            since_seq: sync2.sync_seq,
            entries: vec![stale],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_older = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert!(!after_older.podcast_settings.auto_download_episodes);
    assert_eq!(after_older.podcast_settings.skip_intro_secs, 12);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_video_podcast_episode_guid_and_chapters_roundtrip() {
    let peer_a = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();

    let feed_url = Url::parse("https://vidpod-sync.example.com/feed.xml").unwrap();
    let feed =
        peer_a.feeds().create(FeedType::Podcast, &feed_url, Some("Video Pod"), None).await.unwrap();
    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"
         xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
         xmlns:psc="http://podlove.org/simple-chapters"
         xmlns:podcast="https://podcastindex.org/namespace/1.0">
    <channel>
        <title>Video Pod</title>
        <item>
            <title>Synced Video Episode</title>
            <guid>sync-vid-guid-01</guid>
            <link>https://vidpod-sync.example.com/ep/1</link>
            <enclosure url="https://cdn.vidpod-sync.example.com/ep1.mp4" length="204800000" type="video/mp4"/>
            <itunes:duration>42:00</itunes:duration>
            <psc:chapters version="1.2">
                <psc:chapter start="00:00:00" title="Intro"/>
                <psc:chapter start="00:20:00" title="Demo"/>
            </psc:chapters>
            <podcast:transcript url="https://cdn.vidpod-sync.example.com/ep1.vtt" type="text/vtt"/>
        </item>
    </channel>
    </rss>"#;
    let batch = crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
    let inserted = peer_a.feeds().record_poll_batch(&feed.id, &batch).await.unwrap();
    let ep_id = &inserted[0].0;

    // Peer A emits delta -> Peer B merges
    let (delta_a, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let ep_rec = delta_a.entries.iter().find(|e| e.id == *ep_id).unwrap();
    assert_eq!(ep_rec.kind, EntryKind::PodcastEpisode);
    assert_eq!(ep_rec.content.as_ref().unwrap().content_type, ContentType::Video);
    assert_eq!(
        ep_rec.content.as_ref().unwrap().video_url.as_deref(),
        Some("https://cdn.vidpod-sync.example.com/ep1.mp4")
    );
    assert!(ep_rec.identifiers.iter().any(|i| {
        i.scheme == roche_core::identity::SCHEME_FEED_GUID
            && i.value == format!("{}:sync-vid-guid-01", feed.id)
    }));

    peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta_a.entries,
            collection_entries: delta_a.collection_entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Verify Peer B stored PodcastEpisode + Video + video_url + chapters + feed_guid
    let b_item = peer_b.items().get(ep_id).await.unwrap().unwrap();
    assert_eq!(b_item.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(b_item.content_type, ContentType::Video);
    assert_eq!(b_item.video_url.as_deref(), Some("https://cdn.vidpod-sync.example.com/ep1.mp4"));
    assert_eq!(b_item.duration, Some(42 * 60));
    let b_meta = peer_b.items().get_metadata(ep_id).await.unwrap().unwrap();
    assert_eq!(b_meta["chapters"].as_array().unwrap().len(), 2);
    assert_eq!(b_meta["enclosure_file_size"], 204_800_000);

    // Peer B emits back out -> video_url round-trips cleanly
    let (delta_b, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-c".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_emitted = delta_b.entries.iter().find(|e| e.id == *ep_id).unwrap();
    assert_eq!(
        b_emitted.content.as_ref().unwrap().video_url.as_deref(),
        Some("https://cdn.vidpod-sync.example.com/ep1.mp4")
    );

    // SSRF video_url in PreparedSyncEntry is stripped cleanly
    let mut ssrf_rec = b_emitted.clone();
    ssrf_rec.content.as_mut().unwrap().video_url = Some("http://127.0.0.1/internal.mp4".to_owned());
    let prepared_ssrf = crate::db::PreparedSyncEntry::from_pre_cleaned_record(ssrf_rec);
    assert!(prepared_ssrf.clean_video_url.is_none());
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_metadata_ssrf_tombstone_suppression_feed_guid_remap_and_hybrid_video() {
    use roche_core::identity::SCHEME_FEED_GUID;

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://remap.example.com/feed.xml").unwrap();
    let local_feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Remap Show"), None).await.unwrap();

    // Seed one local episode with GUID under `local_feed.id` AND attach a direct video enclosure
    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel>
        <title>Remap Show</title>
        <item>
            <title>Local Ep 1</title>
            <guid>shared-guid-1</guid>
            <link>https://remap.example.com/ep/1</link>
            <enclosure url="https://cdn.remap.example.com/ep1.mp3" length="123456" type="audio/mpeg"/>
            <itunes:duration>10:00</itunes:duration>
        </item>
    </channel>
    </rss>"#;
    let batch = crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
    let inserted = db.feeds().record_poll_batch(&local_feed.id, &batch).await.unwrap();
    let local_ep_id = inserted[0].0.clone();

    {
        let mut tx = crate::db::begin_write(db.pool(), &db.write_lock).await.unwrap();
        crate::db::MediaRepo::upsert_enclosure_media_in_tx(
            tx.conn(),
            &crate::db::media::EnclosureSpec {
                entry_id: &local_ep_id,
                kind: crate::db::media::EnclosureKind::Video,
                remote_url: Some("https://cdn.remap.example.com/ep1.mp4"),
                file_size: Some(50_000_000),
                duration: Some(600),
                created_at: UtcDateTime::now(),
            },
            false,
        )
        .await
        .unwrap();
        tx.commit().await.unwrap();
    }

    // 1. [B5] Remote peer sends the same feed under a DIFFERENT UUID + same episode with
    //    `feed_guid = "{remote_feed_id}:shared-guid-1"`, rotated URL, [B1] SSRF metadata, AND
    //    [B2] legacy ContentType::Audio with video_url = None (must preserve hybrid video!)
    let remote_feed_id = "remote-feed-uuid-999";
    let newer_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() + SignedDuration::from_secs(30),
        "peer-remote",
    )
    .encode();
    let remote_feed_rec = make_feed_sync_entry(
        remote_feed_id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Remap Show"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    let remote_ep = SyncEntryRecord {
        id: "remote-ep-uuid-999".to_owned(),
        kind: EntryKind::PodcastEpisode,
        title: "Local Ep 1".to_owned(),
        creators: vec!["Host".to_owned()],
        url: Some("https://cdn.remap.example.com/dai-v2/ep1.mp3".to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: Some(serde_json::json!({
            "video_url": "http://127.0.0.1/ssrf.mp4",
            "podcastindex_chapter_url": "javascript:alert(1)",
            "podcastindex_transcript_url": "https://cdn.remap.example.com/ep1.vtt",
            "podcastindex_transcript_type": "text/vtt\r\nEvil: 1",
            "enclosure_mime_type": "audio/mpeg\nEvil: 1",
            "enclosure_file_size": -10,
            "chapters": [
                {"title": "Intro", "start_ms": 0, "link": "http://169.254.169.254/meta", "image_url": "https://cdn.remap.example.com/ch.jpg"}
            ]
        })),
        identifiers: vec![crate::db::EntryIdentifier {
            scheme: SCHEME_FEED_GUID.to_owned(),
            value: format!("{remote_feed_id}:shared-guid-1"),
        }],
        merged_into_id: None,
        created_at: Some(UtcDateTime::now()),
        updated_at: Some(UtcDateTime::now()),
        hlc: newer_hlc.clone(),
        content: Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: None,
            audio_url: Some("https://cdn.remap.example.com/dai-v2/ep1.mp3".to_owned()),
            video_url: None,
            duration: Some(600),
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            progress: 0.25,
            read_at: None,
            interaction_updated_at: Some(UtcDateTime::now()),
            hlc: newer_hlc.clone(),
        }),
        collection_spec: None,
        feed_source: None,
    };

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-remote".to_owned(),
            since_seq: 0,
            entries: vec![remote_feed_rec, remote_ep],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: remote_feed_id.to_owned(),
                entry_id: "remote-ep-uuid-999".to_owned(),
                position: None,
                added_at: UtcDateTime::now(),
                hlc: newer_hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let items = db.items().list(None, Some(&local_feed.id), None).await.unwrap();
    assert_eq!(items.len(), 1, "feed_guid remap must deduplicate against local episode");
    assert_eq!(items[0].id, local_ep_id);
    assert_eq!(items[0].video_url.as_deref(), Some("https://cdn.remap.example.com/ep1.mp4"));
    let persisted_meta = db.items().get_metadata(&local_ep_id).await.unwrap().unwrap();
    assert!(persisted_meta.get("video_url").is_none());
    assert!(persisted_meta.get("podcastindex_chapter_url").is_none());
    assert_eq!(
        persisted_meta["podcastindex_transcript_url"],
        "https://cdn.remap.example.com/ep1.vtt"
    );
    assert!(persisted_meta.get("podcastindex_transcript_type").is_none());
    // Existing valid local enclosure_mime_type is preserved rather than poisoned by invalid incoming value
    assert_eq!(persisted_meta["enclosure_mime_type"], "audio/mpeg");
    assert_eq!(persisted_meta["chapters"][0]["title"], "Intro");
    assert!(persisted_meta["chapters"][0].get("link").is_none());
    assert_eq!(persisted_meta["chapters"][0]["image_url"], "https://cdn.remap.example.com/ch.jpg");
    let stored_guids: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&local_ep_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(stored_guids, vec![format!("{}:shared-guid-1", local_feed.id)]);

    // 2. [B3] Tombstoned podcast episode carrying non-empty podcast metadata is NOT resurrected
    let tomb_url = "https://remap.example.com/ep/deleted";
    let tomb_key = roche_core::identity::item_natural_key(Some(feed_url.as_str()), tomb_url);
    let tomb_hlc =
        HlcTimestamp::from_datetime(UtcDateTime::now() + SignedDuration::from_secs(120), "server")
            .encode();
    sqlx::query(
        "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc)
         VALUES ('item', ?, ?, ?)",
    )
    .bind(&tomb_key)
    .bind(UtcDateTime::now())
    .bind(&tomb_hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let stale_deleted_ep = SyncEntryRecord {
        id: "stale-deleted-ep".to_owned(),
        kind: EntryKind::PodcastEpisode,
        title: "Deleted Ep With Chapters".to_owned(),
        creators: vec!["Host".to_owned()],
        url: Some(tomb_url.to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: Some(serde_json::json!({
            "chapters": [{"title": "Ch 1", "start_ms": 0}],
            "enclosure_mime_type": "audio/mpeg",
            "enclosure_file_size": 99_000,
            "played_duration_ms": 5000
        })),
        identifiers: vec![crate::db::EntryIdentifier {
            scheme: SCHEME_FEED_GUID.to_owned(),
            value: format!("{}:deleted-guid", local_feed.id),
        }],
        merged_into_id: None,
        created_at: Some(UtcDateTime::now()),
        updated_at: Some(UtcDateTime::now()),
        hlc: newer_hlc.clone(),
        content: Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: None,
            audio_url: Some("https://cdn.remap.example.com/deleted.mp3".to_owned()),
            video_url: None,
            duration: Some(300),
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            progress: 0.0,
            read_at: None,
            interaction_updated_at: Some(UtcDateTime::now()),
            hlc: newer_hlc.clone(),
        }),
        collection_spec: None,
        feed_source: None,
    };

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-remote".to_owned(),
            since_seq: 0,
            entries: vec![stale_deleted_ep],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: local_feed.id.clone(),
                entry_id: "stale-deleted-ep".to_owned(),
                position: None,
                added_at: UtcDateTime::now(),
                hlc: newer_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let resurrected: Option<String> = sqlx::query_scalar("SELECT id FROM entries WHERE url = ?")
        .bind(tomb_url)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(
        resurrected.is_none(),
        "tombstoned podcast episode with inbox-only metadata must NOT resurrect"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines, clippy::similar_names)]
async fn test_peer_sync_audio_queue_add_reorder_remove_resurrect_and_stale_rejection() {
    use roche_core::domain::AudioQueuePlacement;

    let peer_a = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();

    // Seed 3 podcast episodes on Peer A
    let feed_url = Url::parse("https://syncq.example.com/feed.xml").unwrap();
    let feed = peer_a
        .feeds()
        .create(FeedType::Podcast, &feed_url, Some("Sync Queue Pod"), None)
        .await
        .unwrap();
    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel>
        <title>Sync Queue Pod</title>
        <item>
            <title>Sync Ep 1</title>
            <guid>sq-1</guid>
            <link>https://syncq.example.com/ep/1</link>
            <enclosure url="https://cdn.syncq.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
            <itunes:duration>05:00</itunes:duration>
        </item>
        <item>
            <title>Sync Ep 2</title>
            <guid>sq-2</guid>
            <link>https://syncq.example.com/ep/2</link>
            <enclosure url="https://cdn.syncq.example.com/ep2.mp3" length="2000" type="audio/mpeg"/>
            <itunes:duration>10:00</itunes:duration>
        </item>
        <item>
            <title>Sync Ep 3</title>
            <guid>sq-3</guid>
            <link>https://syncq.example.com/ep/3</link>
            <enclosure url="https://cdn.syncq.example.com/ep3.mp3" length="3000" type="audio/mpeg"/>
            <itunes:duration>15:00</itunes:duration>
        </item>
    </channel>
    </rss>"#;
    let batch = crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
    let eps: Vec<String> = peer_a
        .feeds()
        .record_poll_batch(&feed.id, &batch)
        .await
        .unwrap()
        .into_iter()
        .map(|(id, _)| id)
        .collect();
    let (ep1, ep2, ep3) = (&eps[0], &eps[1], &eps[2]);

    // 1. Peer A queues [ep1, ep2, ep3] and syncs to Peer B
    for ep in [ep1, ep2, ep3] {
        peer_a.audio_queue().add_to_audio_queue(ep, AudioQueuePlacement::End, None).await.unwrap();
    }
    let (delta_a1, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    // UP_NEXT_COLLECTION_ID stays excluded from manual collection_memberships_digest
    let snap_a = peer_a.sync().list_collection_memberships_snapshot().await.unwrap();
    assert_eq!(snap_a.collections.len(), 0);

    let (delta_b1, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta_a1.entries,
            collection_entries: delta_a1.collection_entries,
            tombstones: delta_a1.tombstones,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_q1: Vec<String> =
        peer_b.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(b_q1, vec![ep1.clone(), ep2.clone(), ep3.clone()]);

    // 2. Peer B reorders to [ep3, ep1, ep2] and syncs back to Peer A
    tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    peer_b
        .audio_queue()
        .reorder_audio_queue(&[ep3.clone(), ep1.clone(), ep2.clone()])
        .await
        .unwrap();
    let (delta_b2, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: delta_b1.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (delta_a2, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: delta_a1.sync_seq,
            entries: delta_b2.entries,
            collection_entries: delta_b2.collection_entries,
            tombstones: delta_b2.tombstones,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let a_q2: Vec<String> =
        peer_a.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(a_q2, vec![ep3.clone(), ep1.clone(), ep2.clone()]);

    // 3. Peer A removes ep1 + finishes ep2 (auto-prune tombstone), syncs to Peer B -> only [ep3] remains
    tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    peer_a.audio_queue().remove_from_audio_queue(ep1).await.unwrap();
    peer_a.items().finish_reader_item(ep2, None).await.unwrap();
    let (delta_a3, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: delta_a2.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (delta_b3, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: delta_b2.sync_seq,
            entries: delta_a3.entries,
            collection_entries: delta_a3.collection_entries,
            consumption_log: delta_a3.consumption_log,
            tombstones: delta_a3.tombstones,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_q3: Vec<String> =
        peer_b.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(b_q3, vec![ep3.clone()]);

    // 4. Stale incoming add for ep1 (HLC older than tombstone) must NOT resurrect ep1
    let stale_hlc = HlcTimestamp::from_datetime(
        UtcDateTime::now() - SignedDuration::from_secs(60),
        "stale-peer",
    )
    .encode();
    peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "stale-peer".to_owned(),
            since_seq: delta_b3.sync_seq,
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: UP_NEXT_COLLECTION_ID.to_owned(),
                entry_id: ep1.clone(),
                position: Some(0.5),
                added_at: UtcDateTime::now() - SignedDuration::from_secs(60),
                hlc: stale_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_q4: Vec<String> =
        peer_b.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(b_q4, vec![ep3.clone()], "stale membership must not resurrect tombstoned removal");

    // 5. Newer incoming add for ep1 (HLC newer than tombstone) clears tombstone and resurrects ep1 at top
    let newer_hlc =
        HlcTimestamp::from_datetime(UtcDateTime::now() + SignedDuration::from_secs(30), "peer-c")
            .encode();
    peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-c".to_owned(),
            since_seq: delta_b3.sync_seq,
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: UP_NEXT_COLLECTION_ID.to_owned(),
                entry_id: ep1.clone(),
                position: Some(0.5),
                added_at: UtcDateTime::now(),
                hlc: newer_hlc,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_q5: Vec<String> =
        peer_b.audio_queue().list_audio_queue().await.unwrap().into_iter().map(|i| i.id).collect();
    assert_eq!(b_q5, vec![ep1.clone(), ep3.clone()]);
}

#[tokio::test]
async fn test_peer_sync_reset_reason_wire_serialization_and_precedence() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let url = Url::parse("https://example.com/reset-reason-item").unwrap();
    let item = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "Reset Reason Item",
            url: &url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Normal sync: reset_required = false, reset_reason = None (omitted from wire JSON).
    let (normal, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "reason-peer".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!normal.reset_required);
    assert_eq!(normal.reset_reason, None);
    let normal_json = serde_json::to_value(&normal).unwrap();
    assert!(normal_json.get("reset_reason").is_none());

    // Pruned tombstones: reset_reason = Some(TombstonesPruned) -> "tombstones_pruned".
    assert!(db.items().delete(&item.id).await.unwrap());
    let old_del = UtcDateTime::now() - duration_days(40);
    sqlx::query("UPDATE sync_tombstones SET deleted_at = ?, recorded_at = ?")
        .bind(old_del)
        .bind(old_del)
        .execute(db.pool())
        .await
        .unwrap();
    db.sync().prune_tombstones_older_than_days(30).await.unwrap();

    let (pruned, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "reason-peer".to_owned(),
            since_seq: 1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(pruned.reset_required);
    assert_eq!(pruned.reset_reason, Some(SyncResetReason::TombstonesPruned));
    let pruned_json = serde_json::to_value(&pruned).unwrap();
    assert_eq!(pruned_json["reset_reason"], "tombstones_pruned");

    // Cursor ahead of server: reset_reason = Some(RestoreRollback) -> "restore_rollback".
    let (ahead, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "reason-peer".to_owned(),
            since_seq: pruned.sync_seq + 99,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(ahead.reset_required);
    assert_eq!(ahead.reset_reason, Some(SyncResetReason::RestoreRollback));
    let ahead_json = serde_json::to_value(&ahead).unwrap();
    assert_eq!(ahead_json["reset_reason"], "restore_rollback");

    // Restore epoch bump takes precedence and reports RestoreRollback even on empty/in-range delta.
    sqlx::query("UPDATE sync_clock SET restore_epoch = restore_epoch + 1 WHERE id = 1")
        .execute(db.pool())
        .await
        .unwrap();
    let (epoch_lag, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "reason-peer".to_owned(),
            since_seq: pruned.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(epoch_lag.reset_required);
    assert_eq!(epoch_lag.reset_reason, Some(SyncResetReason::RestoreRollback));
}

#[tokio::test]
async fn test_outbound_sync_bundles_future_seq_merged_into_target_chain() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, SERVER_PEER_ID).encode();

    // Seed an entry A -> B -> C chain where A has the lowest sync_seq and B, C have higher seqs.
    for (id, title) in [
        ("merge-canon-c", "Canonical C"),
        ("merge-mid-b", "Intermediate B"),
        ("merge-dup-a", "Duplicate A"),
    ] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'book', ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(title)
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = 'merge-mid-b' WHERE id = 'merge-dup-a'")
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET merged_into_id = 'merge-canon-c' WHERE id = 'merge-mid-b'")
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET title = 'Canonical C (updated)' WHERE id = 'merge-canon-c'")
        .execute(db.pool())
        .await
        .unwrap();

    // Request a 1-change page starting at `seq_before`: Page 1 cuts off at A's sync_seq, yet must
    // bundle future-seq merge targets B and C on the same page.
    let (page1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "merge-chain-peer".to_owned(),
                since_seq: seq_before,
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(page1.has_more);
    let page1_ids: Vec<&str> = page1.entries.iter().map(|e| e.id.as_str()).collect();
    let pos_c = page1_ids
        .iter()
        .position(|&id| id == "merge-canon-c")
        .expect("Page 1 must bundle transitive target C");
    let pos_b = page1_ids
        .iter()
        .position(|&id| id == "merge-mid-b")
        .expect("Page 1 must bundle future-seq target B");
    let pos_a = page1_ids
        .iter()
        .position(|&id| id == "merge-dup-a")
        .expect("Page 1 must contain source duplicate A");
    assert!(
        pos_c < pos_b && pos_b < pos_a,
        "outbound entries must be topologically ordered target-before-source: {page1_ids:?}"
    );

    // Feeding Page 1 alone into a fresh peer DB must materialize all three rows resolving to C.
    let peer_db = Db::connect("sqlite::memory:").await.unwrap();
    peer_db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "server".to_owned(),
            entries: page1.entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let canon_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'merge-canon-c'")
            .fetch_one(peer_db.pool())
            .await
            .unwrap();
    let mid_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'merge-mid-b'")
            .fetch_one(peer_db.pool())
            .await
            .unwrap();
    let dup_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'merge-dup-a'")
            .fetch_one(peer_db.pool())
            .await
            .unwrap();
    assert_eq!(canon_merged, None);
    assert_eq!(mid_merged.as_deref(), Some("merge-canon-c"));
    assert_eq!(dup_merged.as_deref(), Some("merge-canon-c"));
}

#[tokio::test]
async fn test_inbound_sync_resolves_reversed_multi_hop_merged_into_chain() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, "remote-peer").encode();
    let make_book = |id: &str, title: &str, merged_into: Option<&str>| SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::Book,
        title: title.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: merged_into.map(str::to_owned),
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.clone(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    };

    // Send source-before-target order [A -> B, B -> C, C (live)] directly to merge_peer_state.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "remote-peer".to_owned(),
            entries: vec![
                make_book("rev-dup-a", "Dup A", Some("rev-mid-b")),
                make_book("rev-mid-b", "Mid B", Some("rev-canon-c")),
                make_book("rev-canon-c", "Canon C", None),
            ],
            collection_entries: vec![SyncCollectionEntryRecord {
                collection_id: STARRED_COLLECTION_ID.to_owned(),
                entry_id: "rev-dup-a".to_owned(),
                position: Some(1.0),
                added_at: now,
                hlc: hlc.clone(),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let canon_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'rev-canon-c'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let mid_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'rev-mid-b'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let dup_merged: Option<String> =
        sqlx::query_scalar("SELECT merged_into_id FROM entries WHERE id = 'rev-dup-a'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(canon_merged, None);
    assert_eq!(mid_merged.as_deref(), Some("rev-canon-c"));
    assert_eq!(dup_merged.as_deref(), Some("rev-canon-c"));

    // Membership referencing rev-dup-a must resolve onto canonical rev-canon-c.
    let starred_targets: Vec<String> =
        sqlx::query_scalar("SELECT entry_id FROM collection_entries WHERE collection_id = ?")
            .bind(STARRED_COLLECTION_ID)
            .fetch_all(db.pool())
            .await
            .unwrap();
    assert_eq!(starred_targets, vec!["rev-canon-c".to_owned()]);
}

#[tokio::test]
async fn test_outbound_sync_filters_tombstones_normalizes_payloads_and_excludes_dynamic_probe() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, SERVER_PEER_ID).encode();
    let seq_start: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 1. Tombstones: mix of syncable and non-syncable keys persisted directly in DB.
    for (et, key) in [
        (ActivityEntityType::Item, "manual\0https://example.com/good-item"),
        (ActivityEntityType::Item, "manual\0localpdf://private-doc.pdf"),
        (ActivityEntityType::Item, "manual\0https://user:pass@example.com/secret"),
        (ActivityEntityType::Feed, "https://example.com/public-feed.xml"),
        (ActivityEntityType::Feed, "http://192.168.1.40/lan-feed.xml"),
        (ActivityEntityType::Feed, "https://node.tail1234.ts.net/tail-feed.xml"),
        (ActivityEntityType::Feed, "550e8400-e29b-41d4-a716-446655440000"),
        (ActivityEntityType::Entry, "localpdf://entry-doc"),
        (ActivityEntityType::CollectionEntry, "col-1\0localpdf://doc-1"),
        (ActivityEntityType::CollectionEntry, "col-1\0entry-1"),
    ] {
        sqlx::query(
            "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(et)
        .bind(key)
        .bind(now)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }

    // 2. Entry with messy creators, whitespace empty JSON object metadata, localpdf URL, private
    //    thumbnail/audio/video URLs, and mixed identifiers.
    let messy_id = "messy-entry-1";
    sqlx::query(
        "INSERT INTO entries
         (id, kind, title, creators_json, url, thumbnail_url, metadata_json, created_at, updated_at, hlc)
         VALUES (?, 'book', 'Curated Book', ?, 'localpdf://local-book.pdf',
                 'http://127.0.0.1/thumb.jpg', '  { }  ', ?, ?, ?)",
    )
    .bind(messy_id)
    .bind(r#"["  ", "  Ada Lovelace  ", ""]"#)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_content (entry_id, content_html, content_type)
         VALUES (?, '<p>Notes</p>', 'article')",
    )
    .bind(messy_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_media (id, entry_id, media_type, remote_url, created_at)
         VALUES ('enclosure:messy-audio', ?, 'audio', 'http://127.0.0.1/private.mp3', ?),
                ('enclosure:messy-video', ?, 'video', 'http://192.168.1.5/private.mp4', ?)",
    )
    .bind(messy_id)
    .bind(now)
    .bind(messy_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_identifiers (entry_id, scheme, value)
         VALUES (?, 'url', 'localpdf://local-book.pdf'),
                (?, 'url', 'https://example.com/curated-book'),
                (?, 'feed_url', 'http://127.0.0.1/private.xml'),
                (?, 'isbn', '9780262033848')",
    )
    .bind(messy_id)
    .bind(messy_id)
    .bind(messy_id)
    .bind(messy_id)
    .execute(db.pool())
    .await
    .unwrap();

    // 3. Public feed with placeholder title + stale last_error_by when last_error is blank,
    //    plus a non-public feed that must be omitted from outbound feeds.
    let good_feed_url = "https://norm-feed.example.com/rss.xml";
    let good_feed_id = deterministic_feed_id(good_feed_url);
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'publication', ?, ?, ?, ?)",
    )
    .bind(&good_feed_id)
    .bind(good_feed_url)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, NULL, 'feed')",
    )
    .bind(&good_feed_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources
         (collection_id, feed_url, source_type, feed_title, poll_interval, is_active,
          include_filter, exclude_filter, last_polled_at, last_polled_by,
          last_error, last_error_by, consecutive_failures, hlc)
         VALUES (?, ?, 'podcast', ?, 30, 1, '  rust  ', '  ads  ', ?, '  server  ',
                 '   ', 'stale-peer', 4, ?)",
    )
    .bind(&good_feed_id)
    .bind(good_feed_url)
    .bind(good_feed_url)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let bad_feed_id = "non-public-feed-1";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'publication', 'LAN Feed', ?, ?, ?)",
    )
    .bind(bad_feed_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, NULL, 'feed')",
    )
    .bind(bad_feed_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources
         (collection_id, feed_url, source_type, feed_title, poll_interval, is_active, hlc)
         VALUES (?, 'http://192.168.1.99/lan.xml', 'rss', 'LAN Feed', 30, 1, ?)",
    )
    .bind(bad_feed_id)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    // 4. Boards: one public board with stale telemetry + bad board item + expired absent state,
    //    and one non-public board whose board & state must be omitted.
    let pub_board_id = deterministic_board_id("hacker_news", "top");
    sqlx::query(
        "INSERT INTO boards
         (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
          poll_interval, is_active, last_polled_at, last_polled_by, last_error, last_error_by,
          consecutive_failures, snapshot_fetched_at, snapshot_hlc, created_at, updated_at, hlc)
         VALUES (?, 'hacker_news', 'top', '  https://news.ycombinator.com/  ', '{}', 'HN', 'ranked',
                 30, 1, ?, '  server  ', NULL, 'ghost-peer', 3, ?, ?, ?, ?, ?)",
    )
    .bind(&pub_board_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO board_items
         (board_id, external_id, rank, title, url, discussion_url, fetched_at)
         VALUES (?, 'good-1', 1, 'Good', 'https://example.com/story', 'http://127.0.0.1/disc', ?),
                (?, 'bad-2', 2, 'Bad', 'http://127.0.0.1/private', NULL, ?)",
    )
    .bind(&pub_board_id)
    .bind(now)
    .bind(&pub_board_id)
    .bind(now)
    .execute(db.pool())
    .await
    .unwrap();
    let expired_ts =
        now - SignedDuration::from_hours(roche_core::boards::BOARD_STATE_GRACE_HOURS + 6);
    sqlx::query(
        "INSERT INTO board_item_states
         (board_id, external_id, seen_at, dismissed_at, last_seen_in_snapshot_at, updated_at, hlc)
         VALUES (?, 'good-1', ?, NULL, ?, ?, ?),
                (?, 'expired-absent', ?, NULL, ?, ?, ?)",
    )
    .bind(&pub_board_id)
    .bind(now)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .bind(&pub_board_id)
    .bind(expired_ts)
    .bind(expired_ts)
    .bind(expired_ts)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let priv_board_id = "private-board-1";
    sqlx::query(
        "INSERT INTO boards
         (id, adapter_type, source_key, source_url, source_config_json, title, order_mode,
          poll_interval, is_active, created_at, updated_at, hlc)
         VALUES (?, 'hacker_news', 'private', 'http://127.0.0.1/hn', '{}', 'Private HN', 'ranked',
                 30, 1, ?, ?, ?)",
    )
    .bind(priv_board_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO board_item_states
         (board_id, external_id, seen_at, dismissed_at, last_seen_in_snapshot_at, updated_at, hlc)
         VALUES (?, 'priv-item', ?, NULL, ?, ?, ?)",
    )
    .bind(priv_board_id)
    .bind(now)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "outbound-audit-peer".to_owned(),
            since_seq: seq_start,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Tombstone filtering
    let tomb_keys: HashSet<&str> = resp.tombstones.iter().map(|t| t.natural_key.as_str()).collect();
    assert_eq!(
        tomb_keys,
        HashSet::from([
            "manual\0https://example.com/good-item",
            "https://example.com/public-feed.xml",
            "550e8400-e29b-41d4-a716-446655440000",
            "col-1\0entry-1",
        ])
    );

    // Messy entry normalization (entry preserved, bad URLs stripped, creators trimmed, metadata None)
    let messy = resp.entries.iter().find(|e| e.id == messy_id).expect("messy entry kept");
    assert_eq!(messy.creators, vec!["Ada Lovelace"]);
    assert_eq!(messy.metadata, None);
    assert_eq!(messy.url, None);
    assert_eq!(messy.thumbnail_url, None);
    let ct = messy.content.as_ref().unwrap();
    assert_eq!(ct.audio_url, None);
    assert_eq!(ct.video_url, None);
    let kept_idents: Vec<(&str, &str)> =
        messy.identifiers.iter().map(|i| (i.scheme.as_str(), i.value.as_str())).collect();
    assert_eq!(
        kept_idents,
        vec![("isbn", "9780262033848"), ("url", "https://example.com/curated-book")]
    );

    // Non-public feed omitted; public feed normalized
    assert!(resp.entries.iter().all(|e| e.id != bad_feed_id));
    let good_feed = resp
        .entries
        .iter()
        .find(|e| e.id == good_feed_id)
        .and_then(|e| e.feed_source.as_ref())
        .expect("public feed emitted");
    assert_eq!(good_feed.feed_title, None, "URL placeholder feed_title must be stripped");
    assert_eq!(good_feed.include_filter.as_deref(), Some("rust"));
    assert_eq!(good_feed.exclude_filter.as_deref(), Some("ads"));
    assert_eq!(good_feed.last_polled_by.as_deref(), Some("server"));
    assert_eq!(good_feed.last_error, None);
    assert_eq!(good_feed.last_error_by, None);
    assert_eq!(good_feed.consecutive_failures, 0);

    // Non-public board & expired absent board state omitted; public board normalized
    assert_eq!(resp.boards.len(), 1);
    let b = &resp.boards[0];
    assert_eq!(b.id, pub_board_id);
    assert_eq!(b.source_url, "https://news.ycombinator.com/");
    assert_eq!(b.poll_interval, 30);
    assert_eq!(b.last_polled_by.as_deref(), Some("server"));
    assert_eq!(b.last_error, None);
    assert_eq!(b.last_error_by, None);
    assert_eq!(b.consecutive_failures, 0);
    let snap_items = b.snapshot_items.as_ref().unwrap();
    assert_eq!(snap_items.len(), 1);
    assert_eq!(snap_items[0].external_id, "good-1");
    assert_eq!(snap_items[0].discussion_url, None);
    assert_eq!(resp.board_item_states.len(), 1);
    assert_eq!(resp.board_item_states[0].external_id, "good-1");

    // 5. Dynamic collection memberships must be excluded from `probe_outgoing_candidates_in_tx`
    //    so they neither emit nor consume `max_page_changes` budget.
    let dyn_col_id = "dyn-books-col";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'collection', 'Dynamic Books', ?, ?, ?)",
    )
    .bind(dyn_col_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES (?, 'dyn-books', 'list', '{\"kind\":\"book\"}')",
    )
    .bind(dyn_col_id)
    .execute(db.pool())
    .await
    .unwrap();

    let seq_before_dyn_edge: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
         VALUES (?, ?, 1.0, ?, ?)",
    )
    .bind(dyn_col_id)
    .bind(messy_id)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES ('real-after-dyn', 'book', 'Real Book After Dynamic Edge', ?, ?, ?)",
    )
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let (dyn_page, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "dyn-probe-peer".to_owned(),
                since_seq: seq_before_dyn_edge,
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(!dyn_page.has_more, "dynamic collection membership must not consume page budget");
    assert!(dyn_page.collection_entries.is_empty());
    assert!(dyn_page.entries.iter().any(|e| e.id == "real-after-dyn"));
}

#[tokio::test]
async fn test_outbound_sync_and_anti_entropy_exclude_private_feeds_and_pure_items() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, SERVER_PEER_ID).encode();

    // Seed a non-public feed BEFORE the incremental sync cursor so it is not in raw_entries.
    let bad_feed_id = "private-lan-feed-id";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'publication', 'LAN Feed', ?, ?, ?)",
    )
    .bind(bad_feed_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, NULL, 'feed')",
    )
    .bind(bad_feed_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources
         (collection_id, feed_url, source_type, feed_title, poll_interval, is_active, hlc)
         VALUES (?, 'http://192.168.1.99/lan.xml', 'rss', 'LAN Feed', 30, 1, ?)",
    )
    .bind(bad_feed_id)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    // (a) Advance cursor strictly past bad_feed's sync_seq, then ingest two items in bad_feed:
    //     - priv_item: pure private-feed item (no other collection / no catalog history) -> omitted
    //     - starred_priv_item: also starred -> item + starred edge kept; bad_feed edge omitted
    let since_after_feed: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();

    for (item_id, title, url) in [
        ("priv-only-item", "Private Only", "https://example.com/private-only"),
        ("priv-starred-item", "Private Starred", "https://example.com/private-starred"),
    ] {
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'article', ?, ?, ?, ?, ?)",
        )
        .bind(item_id)
        .bind(title)
        .bind(url)
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Body</p>', 'article')",
        )
        .bind(item_id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, progress, hlc)
             VALUES (?, 'unread', 0.0, ?)",
        )
        .bind(item_id)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
             VALUES (?, ?, 1.0, ?, ?)",
        )
        .bind(bad_feed_id)
        .bind(item_id)
        .bind(now)
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
         VALUES (?, 'priv-starred-item', 1.0, ?, ?)",
    )
    .bind(STARRED_COLLECTION_ID)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let (inc_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "private-feed-inc-peer".to_owned(),
            since_seq: since_after_feed,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(inc_resp.entries.iter().all(|e| e.id != bad_feed_id));
    assert!(
        inc_resp.entries.iter().all(|e| e.id != "priv-only-item"),
        "pure private-feed item must not leak as an orphaned manual item"
    );
    assert!(
        inc_resp.entries.iter().any(|e| e.id == "priv-starred-item"),
        "starred private-feed item must still sync for anti-entropy consistency"
    );
    assert!(
        inc_resp.collection_entries.iter().all(|ce| ce.collection_id != bad_feed_id),
        "private feed memberships must be excluded even when feed sync_seq <= since_seq"
    );
    assert!(inc_resp.collection_entries.iter().any(|ce| {
        ce.collection_id == STARRED_COLLECTION_ID && ce.entry_id == "priv-starred-item"
    }));

    // (b) Add bad_feed_id as a member of a manual list alongside a normal book:
    //     (list_id, bad_feed_id) must be omitted from delta, digest, AND snapshot.
    let seq_before_list: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let list_id = "manual-list-with-private-feed";
    let book_id = "valid-book-member";
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'collection', 'Curated Feeds', ?, ?, ?),
                (?, 'book', 'Valid Book', ?, ?, ?)",
    )
    .bind(list_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .bind(book_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, 'curated-feeds', 'list')",
    )
    .bind(list_id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
         VALUES (?, ?, 1.0, ?, ?),
                (?, ?, 2.0, ?, ?)",
    )
    .bind(list_id)
    .bind(bad_feed_id)
    .bind(now)
    .bind(&hlc)
    .bind(list_id)
    .bind(book_id)
    .bind(now)
    .bind(&hlc)
    .execute(db.pool())
    .await
    .unwrap();

    let (list_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "private-feed-list-peer".to_owned(),
            since_seq: seq_before_list,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    assert!(list_resp.entries.iter().all(|e| e.id != bad_feed_id));
    assert!(
        list_resp.collection_entries.iter().all(|ce| ce.entry_id != bad_feed_id),
        "manual list membership referencing a non-public feed must be excluded"
    );
    assert!(
        list_resp
            .collection_entries
            .iter()
            .any(|ce| ce.collection_id == list_id && ce.entry_id == book_id)
    );

    let snapshot = db.sync().list_collection_memberships_snapshot().await.unwrap();
    assert!(
        snapshot.collections.iter().all(|g| g.entry_ids.iter().all(|id| id != bad_feed_id)),
        "snapshot must omit non-public feed members"
    );
    let list_group =
        snapshot.collections.iter().find(|g| g.collection_id == list_id).expect("manual list");
    assert_eq!(list_group.entry_ids, vec![book_id.to_owned()]);
    let starred_group = snapshot
        .collections
        .iter()
        .find(|g| g.collection_id == STARRED_COLLECTION_ID)
        .expect("starred list");
    assert_eq!(starred_group.entry_ids, vec!["priv-starred-item".to_owned()]);

    let expected_pairs = vec![
        (STARRED_COLLECTION_ID.to_owned(), "priv-starred-item".to_owned()),
        (list_id.to_owned(), book_id.to_owned()),
    ];
    let expected_digest = canonicalize_and_digest_memberships(&expected_pairs);
    assert_eq!(snapshot.digest, expected_digest);
    assert_eq!(list_resp.collection_memberships_digest.as_deref(), Some(expected_digest.as_str()));
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_feed_site_url_and_favicon_roundtrip_legacy_preservation_and_ssrf_stripping()
{
    let peer_a = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Peer A creates a feed with site_url + .ico favicon and syncs to Peer B
    let feed_url = Url::parse("https://feeds.feedburner.com/syncblog").unwrap();
    let feed = peer_a
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                site_url: Some("https://syncblog.example.com/"),
                title: Some("Sync Blog"),
                description: None,
                poll_interval: 30,
                include_shorts: Some(false),
                fetch_full_content: Some(false),
                show_in_inbox: None,
                thumbnail_url: Some("https://syncblog.example.com/favicon.ico"),
                podcast_settings: None,
                ..Default::default()
            },
        )
        .await
        .unwrap();

    let (delta1, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let feed_rec = delta1.entries.iter().find(|e| e.id == feed.id).expect("synced feed");
    assert_eq!(
        feed_rec.feed_source.as_ref().and_then(|fs| fs.site_url.as_deref()),
        Some("https://syncblog.example.com/")
    );
    assert_eq!(feed_rec.thumbnail_url.as_deref(), Some("https://syncblog.example.com/favicon.ico"));

    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta1.entries.clone(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_feed = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(b_feed.site_url.as_deref(), Some("https://syncblog.example.com/"));
    assert_eq!(b_feed.thumbnail_url.as_deref(), Some("https://syncblog.example.com/favicon.ico"));

    // 2. Updating thumbnail_url via set_thumbnail_url (advances entries.hlc without advancing
    //    feed_sources.hlc) must propagate the new .svg icon to Peer B!
    assert!(
        peer_a
            .feeds()
            .set_thumbnail_url(&feed.id, "https://syncblog.example.com/logo.svg", true)
            .await
            .unwrap()
    );
    let (delta2, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: delta1.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta2.entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_after_thumb = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(
        b_after_thumb.thumbnail_url.as_deref(),
        Some("https://syncblog.example.com/logo.svg")
    );

    // 3. Legacy peer with a newer feed_sources.hlc that omits `site_url: None` preserves local site_url
    let mut legacy_entry = feed_rec.clone();
    legacy_entry.hlc = "999999999999999-0001-legacy-peer".to_owned();
    if let Some(ref mut fs) = legacy_entry.feed_source {
        fs.site_url = None;
        fs.poll_interval = 45;
        fs.hlc = "999999999999999-0001-legacy-peer".to_owned();
    }
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            since_seq: 0,
            entries: vec![legacy_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_after_legacy = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(b_after_legacy.poll_interval, 45);
    assert_eq!(
        b_after_legacy.site_url.as_deref(),
        Some("https://syncblog.example.com/"),
        "legacy peer omitting site_url must not erase local site_url"
    );

    // 4. Changing feed_url via sync clears stale site_url when incoming omits it
    let mut moved_entry = feed_rec.clone();
    moved_entry.hlc = "999999999999999-0002-peer-a".to_owned();
    moved_entry.thumbnail_url = None;
    if let Some(ref mut fs) = moved_entry.feed_source {
        fs.feed_url = "https://newblog.example.org/rss.xml".to_owned();
        fs.site_url = None;
        fs.hlc = "999999999999999-0002-peer-a".to_owned();
    }
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: vec![moved_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let b_moved = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(b_moved.url.as_str(), "https://newblog.example.org/rss.xml");
    assert_eq!(b_moved.site_url, None, "stale site_url must clear on feed_url change");
    assert_eq!(b_moved.thumbnail_url, None, "stale thumbnail_url must clear on feed_url change");

    // 5. Ingress sync sanitization strips private site_url and emoji/tracker feed thumbnail_url
    let svc = crate::service::RocheService::new(
        peer_b.clone(),
        crate::ingest::OfflineFeedFetcher,
        crate::config::Config::default(),
    );
    let mut hostile_entry = feed_rec.clone();
    hostile_entry.id = "hostile-feed-1".to_owned();
    hostile_entry.thumbnail_url =
        Some("https://s.w.org/images/core/emoji/14.0.0/72x72/1f600.png".to_owned());
    hostile_entry.hlc = "001795463000001-0001-hostile".to_owned();
    if let Some(ref mut fs) = hostile_entry.feed_source {
        fs.feed_url = "https://cleanhost.example.com/feed.xml".to_owned();
        fs.site_url = Some("http://127.0.0.1:8080/internal".to_owned());
        fs.hlc = "001795463000001-0001-hostile".to_owned();
    }
    let _ = svc
        .sync()
        .peer_sync(PeerSyncRequest {
            peer_id: "hostile-peer".to_owned(),
            since_seq: 0,
            entries: vec![hostile_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let sanitized = peer_b
        .feeds()
        .list()
        .await
        .unwrap()
        .into_iter()
        .find(|f| f.url.as_str() == "https://cleanhost.example.com/feed.xml")
        .expect("public feed imported");
    assert_eq!(sanitized.site_url, None, "private site_url must be stripped on sync ingress");
    assert_eq!(
        sanitized.thumbnail_url, None,
        "emoji/tracking thumbnail_url must be stripped on sync ingress"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_feed_thumbnail_crdt_convergence_and_edited_hlc_clear_protection() {
    let peer_a = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();

    let feed_url = Url::parse("https://crdtblog.example.com/rss.xml").unwrap();
    let base_feed = peer_a
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                site_url: Some("https://crdtblog.example.com/"),
                title: Some("CRDT Blog"),
                description: None,
                poll_interval: 30,
                include_shorts: Some(false),
                fetch_full_content: Some(false),
                show_in_inbox: None,
                thumbnail_url: Some("https://crdtblog.example.com/old.ico"),
                podcast_settings: None,
                ..Default::default()
            },
        )
        .await
        .unwrap();

    // Stamp deterministic baseline T1..T3 within valid non-future HLC bounds
    let base_ms = UtcDateTime::now().timestamp_millis() - 10_000;
    let hlc_t1 = format!("{:015}-0001-peer-a", base_ms + 100);
    let hlc_t2 = format!("{:015}-0001-peer-a", base_ms + 200);
    let hlc_t3 = format!("{:015}-0001-peer-b", base_ms + 300);
    sqlx::query("UPDATE entries SET hlc = ? WHERE id = ?")
        .bind(&hlc_t1)
        .bind(&base_feed.id)
        .execute(peer_a.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET hlc = ? WHERE collection_id = ?")
        .bind(&hlc_t1)
        .bind(&base_feed.id)
        .execute(peer_a.pool())
        .await
        .unwrap();

    let (init_delta, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: init_delta.entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // 1. Concurrent updates:
    //    - Peer A updates thumbnail_url at T2 (entries.hlc = T2, feed_sources.hlc = T1)
    //    - Peer B updates poll_interval = 60 at T3 (feed_sources.hlc = T3, entries.hlc = T1, old.ico)
    sqlx::query("UPDATE entries SET thumbnail_url = ?, hlc = ? WHERE id = ?")
        .bind("https://crdtblog.example.com/new.png")
        .bind(&hlc_t2)
        .bind(&base_feed.id)
        .execute(peer_a.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET poll_interval = 60, hlc = ? WHERE collection_id = ?")
        .bind(&hlc_t3)
        .bind(&base_feed.id)
        .execute(peer_b.pool())
        .await
        .unwrap();

    let (delta_a, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (delta_b, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Cross-merge in BOTH orders: B -> A and A -> B
    let _ = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            entries: delta_b.entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta_a.entries,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let final_a = peer_a.feeds().get(&base_feed.id).await.unwrap().unwrap();
    let final_b = peer_b.feeds().get(&base_feed.id).await.unwrap().unwrap();
    assert_eq!(final_a.poll_interval, 60);
    assert_eq!(final_b.poll_interval, 60);
    assert_eq!(
        final_a.thumbnail_url.as_deref(),
        Some("https://crdtblog.example.com/new.png"),
        "newer feed config HLC must not clobber newer entry thumbnail_url"
    );
    assert_eq!(final_b.thumbnail_url, final_a.thumbnail_url);

    let entry_hlc_a: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&base_feed.id)
        .fetch_one(peer_a.pool())
        .await
        .unwrap();
    let entry_hlc_b: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&base_feed.id)
        .fetch_one(peer_b.pool())
        .await
        .unwrap();
    assert_eq!(entry_hlc_a, hlc_t2);
    assert_eq!(entry_hlc_b, hlc_t2);

    // 2. Explicit user clear (thumbnail_url = NULL, edited_hlc = T5) propagates and is protected
    //    from unedited or older-edited incoming records carrying a stale icon!
    let hlc_t4 = format!("{:015}-0001-peer-b", base_ms + 400);
    let hlc_t5 = format!("{:015}-0001-peer-a", base_ms + 500);
    let hlc_t6 = format!("{:015}-0001-peer-c", base_ms + 600);
    sqlx::query("UPDATE entries SET thumbnail_url = NULL, metadata_json = ?, hlc = ? WHERE id = ?")
        .bind(format!(r#"{{"edited_hlc":"{hlc_t5}"}}"#))
        .bind(&hlc_t5)
        .bind(&base_feed.id)
        .execute(peer_a.pool())
        .await
        .unwrap();

    let (clear_delta, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: clear_delta.entries.clone(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(peer_b.feeds().get(&base_feed.id).await.unwrap().unwrap().thumbnail_url, None);

    // Unedited incoming record with even newer HLC T6 must NOT restore cleared thumbnail
    let mut unedited_resurrect =
        clear_delta.entries.iter().find(|e| e.id == base_feed.id).cloned().unwrap();
    unedited_resurrect.thumbnail_url =
        Some("https://crdtblog.example.com/resurrected.png".to_owned());
    unedited_resurrect.metadata = None;
    unedited_resurrect.hlc.clone_from(&hlc_t6);
    if let Some(ref mut fs) = unedited_resurrect.feed_source {
        fs.hlc.clone_from(&hlc_t6);
    }
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-c".to_owned(),
            since_seq: 0,
            entries: vec![unedited_resurrect.clone()],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        peer_b.feeds().get(&base_feed.id).await.unwrap().unwrap().thumbnail_url,
        None,
        "unedited sync record must not restore user-cleared feed thumbnail"
    );

    // Older explicit edit (edited_hlc = T4 < T5) must ALSO NOT restore cleared thumbnail
    let mut older_edit = unedited_resurrect;
    older_edit.metadata = Some(serde_json::json!({ "edited_hlc": hlc_t4 }));
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b-old".to_owned(),
            since_seq: 0,
            entries: vec![older_edit],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(
        peer_b.feeds().get(&base_feed.id).await.unwrap().unwrap().thumbnail_url,
        None,
        "older edited_hlc must not overwrite newer user clear"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_feed_show_in_inbox_lww_and_legacy_peer_compat() {
    let peer_a = Db::connect("sqlite::memory:").await.unwrap();
    let peer_b = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Peer A creates a default (visible) feed and syncs to Peer B
    let feed_url = Url::parse("https://inbox-sync.example.com/rss.xml").unwrap();
    let feed = peer_a
        .feeds()
        .create(FeedType::Rss, &feed_url, Some("Sync Inbox Feed"), None)
        .await
        .unwrap();
    assert!(feed.show_in_inbox);

    let (delta1, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let outgoing1 = delta1.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert_eq!(outgoing1.feed_source.as_ref().unwrap().show_in_inbox, Some(true));

    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta1.entries.clone(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(peer_b.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    // 2. Peer A hides the feed -> delta carries show_in_inbox: Some(false) -> Peer B updates to false
    assert!(
        peer_a
            .feeds()
            .update_with_options(
                &feed.id,
                UpdateFeedParams { show_in_inbox: Some(false), ..UpdateFeedParams::default() },
            )
            .await
            .unwrap()
    );
    let (delta2, _) = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: delta1.sync_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let outgoing2 = delta2.entries.iter().find(|e| e.id == feed.id).unwrap();
    assert_eq!(outgoing2.feed_source.as_ref().unwrap().show_in_inbox, Some(false));

    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            entries: delta2.entries.clone(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!peer_b.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    // 3. Brand-new hidden feed created on Peer B propagates show_in_inbox = false on insert to Peer A
    let new_hidden_url = Url::parse("https://brand-new-hidden.example.com/feed.xml").unwrap();
    let new_hidden = peer_b
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &new_hidden_url,
            crate::db::CreateFeedParams {
                title: Some("New Hidden"),
                poll_interval: 30,
                show_in_inbox: Some(false),
                ..crate::db::CreateFeedParams::default()
            },
        )
        .await
        .unwrap();
    let (delta_b, _) = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let _ = peer_a
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            entries: delta_b.entries.clone(),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!peer_a.feeds().get(&new_hidden.id).await.unwrap().unwrap().show_in_inbox);

    // 4. Legacy peer omits `show_in_inbox` (JSON without field -> None) with a NEWER HLC:
    //    must update other config fields (poll_interval) while PRESERVING local show_in_inbox = false!
    let existing_hlc: String =
        sqlx::query_scalar("SELECT hlc FROM feed_sources WHERE collection_id = ?")
            .bind(&feed.id)
            .fetch_one(peer_b.pool())
            .await
            .unwrap();
    let base_ms: i64 = existing_hlc.split('-').next().unwrap().parse().unwrap();
    let newer_legacy_hlc = format!("{:015}-0001-legacy-peer", base_ms + 500);
    let legacy_json = serde_json::json!({
        "id": feed.id,
        "kind": "publication",
        "title": "Sync Inbox Feed",
        "hlc": newer_legacy_hlc,
        "feed_source": {
            "feed_url": feed_url.as_str(),
            "source_type": "rss",
            "feed_title": "Sync Inbox Feed",
            "poll_interval": 90,
            "is_active": true,
            "hlc": newer_legacy_hlc
        }
    });
    let legacy_entry: SyncEntryRecord = serde_json::from_value(legacy_json).unwrap();
    assert_eq!(legacy_entry.feed_source.as_ref().unwrap().show_in_inbox, None);

    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            since_seq: 0,
            entries: vec![legacy_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_legacy = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(
        after_legacy.poll_interval, 90,
        "legacy peer newer HLC must still apply poll_interval"
    );
    assert!(
        !after_legacy.show_in_inbox,
        "legacy peer omitting show_in_inbox must NOT clobber local show_in_inbox = false"
    );

    // 5. Legacy peer inserting a brand-new feed without `show_in_inbox` defaults to true
    let legacy_new_url = "https://legacy-new.example.com/rss.xml";
    let legacy_new_entry: SyncEntryRecord = serde_json::from_value(serde_json::json!({
        "id": deterministic_feed_id(legacy_new_url),
        "kind": "publication",
        "title": "Legacy New Feed",
        "hlc": newer_legacy_hlc,
        "feed_source": {
            "feed_url": legacy_new_url,
            "source_type": "rss",
            "feed_title": "Legacy New Feed",
            "poll_interval": 30,
            "is_active": true,
            "hlc": newer_legacy_hlc
        }
    }))
    .unwrap();
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "legacy-peer".to_owned(),
            since_seq: 0,
            entries: vec![legacy_new_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        peer_b
            .feeds()
            .get(&deterministic_feed_id(legacy_new_url))
            .await
            .unwrap()
            .unwrap()
            .show_in_inbox
    );

    // 6. Modern peer with OLDER HLC sending show_in_inbox: Some(true) loses LWW;
    //    modern peer with NEWER HLC sending show_in_inbox: Some(true) wins LWW!
    let older_hlc = format!("{:015}-0001-old-modern", base_ms + 100);
    let mut older_modern = outgoing2.clone();
    older_modern.hlc.clone_from(&older_hlc);
    older_modern.feed_source.as_mut().unwrap().hlc.clone_from(&older_hlc);
    older_modern.feed_source.as_mut().unwrap().show_in_inbox = Some(true);
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "old-modern".to_owned(),
            since_seq: 0,
            entries: vec![older_modern],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!peer_b.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    let newest_hlc = format!("{:015}-0001-new-modern", base_ms + 900);
    let mut newer_modern = outgoing2.clone();
    newer_modern.hlc.clone_from(&newest_hlc);
    newer_modern.feed_source.as_mut().unwrap().hlc.clone_from(&newest_hlc);
    newer_modern.feed_source.as_mut().unwrap().show_in_inbox = Some(true);
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "new-modern".to_owned(),
            since_seq: 0,
            entries: vec![newer_modern],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(peer_b.feeds().get(&feed.id).await.unwrap().unwrap().show_in_inbox);

    // 7. Synced feed URL migration (apply_url_change = true):
    //    a) Modern peer migrates URL and sets show_in_inbox: Some(false) -> both URL & flag update
    let moved_url_1 = "https://inbox-sync-moved.example.com/atom.xml";
    let move_hlc_1 = format!("{:015}-0001-modern-move", base_ms + 1_200);
    let mut modern_move = outgoing2.clone();
    modern_move.hlc.clone_from(&move_hlc_1);
    modern_move.feed_source.as_mut().unwrap().feed_url = moved_url_1.to_owned();
    modern_move.feed_source.as_mut().unwrap().show_in_inbox = Some(false);
    modern_move.feed_source.as_mut().unwrap().hlc.clone_from(&move_hlc_1);
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "modern-move".to_owned(),
            since_seq: 0,
            entries: vec![modern_move],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_modern_move = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_modern_move.url.as_str(), moved_url_1);
    assert!(!after_modern_move.show_in_inbox);

    //    b) Legacy peer migrates URL with newer HLC omitting show_in_inbox (None):
    //       URL migrates AND local show_in_inbox = false is preserved!
    let moved_url_2 = "https://inbox-sync-moved-v2.example.com/atom.xml";
    let move_hlc_2 = format!("{:015}-0001-legacy-move", base_ms + 1_500);
    let legacy_move_entry: SyncEntryRecord = serde_json::from_value(serde_json::json!({
        "id": feed.id,
        "kind": "publication",
        "title": "Sync Inbox Feed",
        "hlc": move_hlc_2,
        "feed_source": {
            "feed_url": moved_url_2,
            "source_type": "rss",
            "feed_title": "Sync Inbox Feed",
            "poll_interval": 30,
            "is_active": true,
            "hlc": move_hlc_2
        }
    }))
    .unwrap();
    assert_eq!(legacy_move_entry.feed_source.as_ref().unwrap().show_in_inbox, None);
    let _ = peer_b
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "legacy-move".to_owned(),
            since_seq: 0,
            entries: vec![legacy_move_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_legacy_move = peer_b.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after_legacy_move.url.as_str(), moved_url_2);
    assert!(
        !after_legacy_move.show_in_inbox,
        "legacy peer URL migration omitting show_in_inbox must preserve local show_in_inbox = false"
    );
}

#[tokio::test]
async fn test_multi_page_podcast_catchup_drains_all_entries_and_uses_sync_seq_indexes() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, SERVER_PEER_ID).encode();
    let feed_id = "pod-scale-feed";
    let episode_count = 3_200usize;

    let mut tx = db.begin_write().await.unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
         VALUES (?, 'podcast', 'Scale Podcast', ?, ?, ?)",
    )
    .bind(feed_id)
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role)
         VALUES (?, NULL, 'feed')",
    )
    .bind(feed_id)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO feed_sources
         (collection_id, feed_url, source_type, feed_title, poll_interval, is_active, hlc)
         VALUES (?, 'https://scale-pod.example.com/rss.xml', 'podcast', 'Scale Podcast', 30, 1, ?)",
    )
    .bind(feed_id)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();

    for i in 0..episode_count {
        let ep_id = format!("pod-ep-{i:05}");
        let ep_title = format!("Episode {i}");
        let ep_url = format!("https://scale-pod.example.com/ep/{i}");
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
             VALUES (?, 'podcast_episode', ?, ?, ?, ?, ?)",
        )
        .bind(&ep_id)
        .bind(&ep_title)
        .bind(&ep_url)
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Show notes</p>', 'audio')",
        )
        .bind(&ep_id)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
             VALUES (?, 'dismissed', 0.0, ?, ?)",
        )
        .bind(&ep_id)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
             VALUES (?, ?, ?, ?)",
        )
        .bind(feed_id)
        .bind(&ep_id)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await
        .unwrap();
    }
    tx.commit().await.unwrap();

    // Paginate from 0 using the production page-change cap (2,000) and verify complete catch-up.
    let mut cursor = 0i64;
    let mut pages = 0usize;
    let mut seen_episode_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut seen_memberships: std::collections::HashSet<(String, String)> =
        std::collections::HashSet::new();
    loop {
        let (resp, _) = db
            .sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "android-scale-peer".to_owned(),
                since_seq: cursor,
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        pages += 1;
        assert!(resp.sync_seq > cursor, "page {pages} must strictly advance sync_seq");
        for entry in resp.entries {
            if entry.kind == EntryKind::PodcastEpisode {
                seen_episode_ids.insert(entry.id);
            }
        }
        for ce in resp.collection_entries {
            seen_memberships.insert((ce.collection_id, ce.entry_id));
        }
        cursor = resp.sync_seq;
        if !resp.has_more {
            break;
        }
        assert!(pages < 20, "unexpectedly many pages ({pages}) for {episode_count} episodes");
    }

    assert!(pages >= 3, "expected multiple pages for {episode_count} episodes + memberships");
    assert_eq!(seen_episode_ids.len(), episode_count);
    assert_eq!(seen_memberships.len(), episode_count);
}

#[tokio::test]
async fn test_peer_sync_preserves_distinct_shared_url_podcast_episodes_by_feed_guid() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, "android-peer").encode();
    let feed_url = "https://shared-sync.example.com/feed.xml";
    let feed_id = roche_core::identity::deterministic_feed_id(feed_url);
    let shared_url = "https://shared-sync.example.com/";

    let ep1_id = roche_core::identity::deterministic_feed_guid_item_id(feed_url, "guid-1");
    let ep2_id = roche_core::identity::deterministic_feed_guid_item_id(feed_url, "guid-2");

    let feed_entry = SyncEntryRecord {
        id: feed_id.clone(),
        kind: EntryKind::Podcast,
        title: "Shared Link Podcast".to_owned(),
        creators: Vec::new(),
        url: Some(shared_url.to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.clone(),
        content: None,
        state: None,
        collection_spec: Some(SyncCollectionSpec {
            slug: None,
            role: CollectionRole::Feed,
            rule_json: None,
            color: None,
        }),
        feed_source: Some(SyncFeedSource {
            feed_url: feed_url.to_owned(),
            source_type: FeedType::Podcast,
            feed_title: Some("Shared Link Podcast".to_owned()),
            site_url: Some(shared_url.to_owned()),
            language: None,
            poll_interval: 30,
            is_active: true,
            include_shorts: false,
            fetch_full_content: false,
            show_in_inbox: Some(true),
            auto_download_episodes: None,
            custom_playback_speed: None,
            skip_intro_secs: None,
            skip_ending_secs: None,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: None,
            include_filter: None,
            exclude_filter: None,
            min_duration_secs: None,
            last_polled_at: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
            hlc: hlc.clone(),
        }),
    };

    let make_ep = |id: &str, guid: &str, title: &str, audio: &str| SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::PodcastEpisode,
        title: title.to_owned(),
        creators: Vec::new(),
        url: Some(shared_url.to_owned()),
        published_at: Some(now),
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: vec![crate::db::EntryIdentifier {
            scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
            value: roche_core::identity::feed_guid_identifier_value(&feed_id, guid).unwrap(),
        }],
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.clone(),
        content: Some(SyncEntryContent {
            content_type: ContentType::Audio,
            content_html: Some(format!("<p>{title}</p>")),
            audio_url: Some(audio.to_owned()),
            video_url: None,
            duration: Some(1800),
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.0,
            interaction_updated_at: None,
            hlc: hlc.clone(),
        }),
        collection_spec: None,
        feed_source: None,
    };

    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer".to_owned(),
            since_seq: 0,
            entries: vec![
                feed_entry,
                make_ep(&ep1_id, "guid-1", "Ep 1", "https://cdn.example.com/1.mp3"),
                make_ep(&ep2_id, "guid-2", "Ep 2", "https://cdn.example.com/2.mp3"),
            ],
            collection_entries: vec![
                SyncCollectionEntryRecord {
                    collection_id: feed_id.clone(),
                    entry_id: ep1_id.clone(),
                    position: None,
                    added_at: now,
                    hlc: hlc.clone(),
                },
                SyncCollectionEntryRecord {
                    collection_id: feed_id.clone(),
                    entry_id: ep2_id.clone(),
                    position: None,
                    added_at: now,
                    hlc: hlc.clone(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries WHERE kind = 'podcast_episode'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(count, 2, "distinct feed_guid podcast episodes sharing a URL must not collapse");
    let e1_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&ep1_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    let e2_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&ep2_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(e1_title, "Ep 1");
    assert_eq!(e2_title, "Ep 2");

    // Verify strong non-URL `feed_guid` matching beats an older GUID-less shared-URL entry,
    // and that a multi-`feed_guid` canonical entry `{guid-2, guid-2-alias}` still matches `{guid-2}`
    // via URL fallback without falsely flagging a conflict.
    let mut tx = db.begin_write().await.unwrap();
    sqlx::query(
        "INSERT INTO entries (id, kind, title, url, created_at, updated_at, hlc)
         VALUES ('legacy-guidless-ep', 'podcast_episode', 'Legacy Ep', 'https://legacy-show.example.com/', ?, ?, ?)",
    )
    .bind(now)
    .bind(now)
    .bind(&hlc)
    .execute(tx.conn())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO entry_identifiers (scheme, value, entry_id)
         VALUES ('url', 'https://legacy-show.example.com', 'legacy-guidless-ep')",
    )
    .execute(tx.conn())
    .await
    .unwrap();
    let guid_alias =
        roche_core::identity::feed_guid_identifier_value(&feed_id, "guid-2-alias").unwrap();
    sqlx::query("INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES (?, ?, ?)")
        .bind(roche_core::identity::SCHEME_FEED_GUID)
        .bind(&guid_alias)
        .bind(&ep2_id)
        .execute(tx.conn())
        .await
        .unwrap();
    tx.commit().await.unwrap();

    // Upsert an existing feed_guid entry whose URL now matches the GUID-less legacy entry:
    // `feed_guid` pass-1 must match `ep2_id` rather than collapsing into `legacy-guidless-ep`.
    let mut tx = db.begin_write().await.unwrap();
    let guid2_val = roche_core::identity::feed_guid_identifier_value(&feed_id, "guid-2").unwrap();
    let (resolved_id, created) = crate::db::CatalogRepo::upsert_entry_in_tx(
        &mut tx,
        &crate::db::UpsertEntryInput {
            id: None,
            kind: Some(EntryKind::PodcastEpisode),
            title: "Ep 2 Updated".to_owned(),
            creators: Vec::new(),
            url: Some("https://legacy-show.example.com/".to_owned()),
            published_at: Some(now),
            release_year: None,
            summary: None,
            thumbnail_url: None,
            metadata: None,
            identifiers: vec![crate::db::EntryIdentifier {
                scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
                value: guid2_val.clone(),
            }],
            parent_collection_id: None,
            parent_position: None,
        },
        EntryKind::PodcastEpisode,
        "Ep 2 Updated",
        now,
        crate::db::UpsertEntryTxOptions {
            explicit_created_at: Some(now),
            explicit_hlc: Some(&hlc),
            ..crate::db::UpsertEntryTxOptions::default()
        },
    )
    .await
    .unwrap();
    tx.commit().await.unwrap();
    assert!(!created);
    assert_eq!(resolved_id, ep2_id, "feed_guid must win over GUID-less shared URL owner");

    // Multi-`feed_guid` canonical entry `{guid-2, guid-2-alias}` receiving `{guid-2}` via merge_peer_state
    // with an unrecognized raw id must still resolve to `ep2_id` (not treat as conflicting).
    let mut alias_rec =
        make_ep("unseen-remote-id", "guid-2", "Ep 2 Alias Sync", "https://cdn.example.com/2.mp3");
    alias_rec.hlc =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(5), "android-peer").encode();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-peer".to_owned(),
            since_seq: 0,
            entries: vec![alias_rec],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let ep_count_after: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries WHERE kind = 'podcast_episode'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(ep_count_after, 3, "ep1 + ep2 + legacy-guidless-ep must remain 3 distinct episodes");
}

#[tokio::test]
async fn test_multi_page_full_resync_crosses_min_retained_seq_without_tombstone_reset_loop() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://resync-pod.example.com/feed.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Resync Pod"), None).await.unwrap();

    // Seed 24 items, then delete the 18th and prune its tombstone so `min_retained_seq` sits
    // well past page 1's cutoff when paginating with `max_page_changes = 4`.
    let batch_items: Vec<PollItemCandidate> = (1..=24)
        .map(|idx| PollItemCandidate {
            title: format!("Episode {idx}"),
            url: Url::parse(&format!("https://resync-pod.example.com/ep/{idx}")).unwrap(),
            guid: Some(format!("guid-{idx}")),
            creators: Vec::new(),
            published_at: None,
            summary: format!("Summary {idx}"),
            content_html: None,
            thumbnail_url: None,
            audio_url: Some(format!("https://resync-pod.example.com/ep/{idx}.mp3")),
            video_url: None,
            duration: Some(1200),
            podcast_meta: None,
            content_type: ContentType::Audio,
            has_shared_url: false,
        })
        .collect();
    db.feeds()
        .record_poll_batch(
            &feed.id,
            &PollBatch {
                title: Some("Resync Pod".to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: batch_items,
            },
        )
        .await
        .unwrap();

    let mut item_ids: Vec<String> = sqlx::query_scalar(
        "SELECT id FROM entries WHERE kind = 'podcast_episode' ORDER BY sync_seq ASC",
    )
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(item_ids.len(), 24);

    let doomed_id = item_ids.remove(17);
    assert!(db.items().delete(&doomed_id).await.unwrap());
    let old_del = UtcDateTime::now() - duration_days(40);
    sqlx::query("UPDATE sync_tombstones SET deleted_at = ?, recorded_at = ?")
        .bind(old_del)
        .bind(old_del)
        .execute(db.pool())
        .await
        .unwrap();
    let pruned = db.sync().prune_tombstones_older_than_days(30).await.unwrap();
    assert_eq!(pruned, 1);

    let min_retained_seq: i64 =
        sqlx::query_scalar("SELECT min_retained_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(min_retained_seq > 10, "expected min_retained_seq > 10, got {min_retained_seq}");

    // 1. A genuinely stale peer with cursor < min_retained_seq MUST still get TombstonesPruned.
    let (stale_resp, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "android-resync-peer".to_owned(),
                since_seq: 1,
                ..PeerSyncRequest::default()
            },
            4,
        )
        .await
        .unwrap();
    assert!(stale_resp.reset_required);
    assert_eq!(stale_resp.reset_reason, Some(SyncResetReason::TombstonesPruned));

    // 2. Peer resets to since_seq = 0 and paginates with max_page_changes = 4.
    // Intermediate pages with `0 < cursor < min_retained_seq` MUST NOT trigger TombstonesPruned!
    let mut cursor = 0i64;
    let mut pages = 0usize;
    let mut saw_intermediate_below_min_retained = false;
    let mut received_ids: HashSet<String> = HashSet::new();
    loop {
        if cursor > 0 && cursor < min_retained_seq {
            saw_intermediate_below_min_retained = true;
        }
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "android-resync-peer".to_owned(),
                    since_seq: cursor,
                    ..PeerSyncRequest::default()
                },
                4,
            )
            .await
            .unwrap();
        assert!(
            !resp.reset_required,
            "page {pages} (since_seq={cursor}, min_retained={min_retained_seq}) must not loop on reset_required"
        );
        for entry in &resp.entries {
            received_ids.insert(entry.id.clone());
        }
        pages += 1;
        assert!(pages <= 100, "pagination did not terminate");
        if !resp.has_more {
            cursor = resp.sync_seq;
            break;
        }
        assert!(resp.sync_seq > cursor, "page {pages} must strictly advance cursor");
        cursor = resp.sync_seq;
    }

    assert!(
        saw_intermediate_below_min_retained,
        "test must exercise intermediate pages below min_retained_seq"
    );
    for id in &item_ids {
        assert!(received_ids.contains(id), "missing synced episode {id}");
    }
    assert!(!received_ids.contains(&doomed_id), "deleted episode must not be emitted");

    // 3. Once the peer crossed min_retained_seq (and synced at cursor >= min_retained_seq),
    // resync_min_retained_seq is cleared so an old cursor later still triggers TombstonesPruned.
    let (post_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-resync-peer".to_owned(),
            since_seq: cursor,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!post_resp.reset_required);
    let stored_resync_seq: i64 = sqlx::query_scalar(
        "SELECT resync_min_retained_seq FROM peer_nodes WHERE peer_id = 'android-resync-peer'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(stored_resync_seq, 0, "resync_min_retained_seq must clear after crossing");

    let (ancient_again, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-resync-peer".to_owned(),
            since_seq: 1,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(ancient_again.reset_required);
    assert_eq!(ancient_again.reset_reason, Some(SyncResetReason::TombstonesPruned));
}

#[tokio::test]
async fn test_pure_pull_read_only_fast_path_and_all_write_fallbacks() {
    let temp_dir = tempfile::tempdir().unwrap();
    let db_path = temp_dir.path().join("pure-pull-fast-path.db");
    let db = Db::connect(&db_path).await.unwrap();

    // Seed enough items to span multiple sync pages at max_page_changes = 2.
    let feed_url = Url::parse("https://fastpull.example.com/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Fast Pull"), None).await.unwrap();
    for idx in 1..=5 {
        let item_url = Url::parse(&format!("https://fastpull.example.com/post-{idx}")).unwrap();
        db.feeds()
            .record_poll_batch(
                &feed.id,
                &PollBatch {
                    items: vec![PollItemCandidate {
                        title: format!("Fast Pull Post {idx}"),
                        url: item_url,
                        guid: Some(format!("fp-{idx}")),
                        creators: Vec::new(),
                        published_at: Some(UtcDateTime::now()),
                        summary: format!("Summary {idx}"),
                        content_html: Some(format!("<p>Body {idx}</p>")),
                        thumbnail_url: None,
                        audio_url: None,
                        video_url: None,
                        duration: None,
                        podcast_meta: None,
                        content_type: ContentType::Article,
                        has_shared_url: false,
                    }],
                    ..PollBatch::default()
                },
            )
            .await
            .unwrap();
    }

    let head_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 1. Page 1 registers `'server'` and `'android-fast'` on the write path.
    let (page1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "android-fast".to_owned(),
                device_name: Some("Pixel 9".to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: Some(3.5),
                since_seq: 0,
                ..PeerSyncRequest::default()
            },
            2,
        )
        .await
        .unwrap();
    assert!(page1.has_more);
    assert_eq!(page1.server_head_seq, Some(head_seq));
    assert_eq!(page1.accepts_gzip_requests, Some(true));
    assert!(page1.remaining_counts.is_some());

    let stored_hlc: String = sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 2. Hold an active WriteTx (`write_lock`) and issue Page 2 as a pure pull with matching
    // peer metadata and `client_hlc <= sync_clock.last_hlc`. Advance wall-clock time slightly so
    // `now_ms > stored_hlc` to verify pure pulls echo persisted `clock.last_hlc` rather than an
    // unpersisted `now_hlc`. Must succeed lock-free!
    tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    let active_write = db.begin_write().await.unwrap();
    let (page2, page2_cands) = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        db.sync().merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "android-fast".to_owned(),
                device_name: Some("Pixel 9".to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: Some(3.5),
                since_seq: page1.sync_seq,
                client_hlc: Some(stored_hlc.clone()),
                ..PeerSyncRequest::default()
            },
            2,
        ),
    )
    .await
    .expect("pure-pull continuation page must bypass write_lock on fast path")
    .unwrap();
    assert!(page2_cands.is_empty());
    assert!(page2.sync_seq > page1.sync_seq);
    assert_eq!(page2.server_head_seq, Some(head_seq));
    assert_eq!(page2.accepts_gzip_requests, Some(true));
    assert_eq!(page2.server_hlc, stored_hlc);
    assert!(HlcTimestamp::parse(&page2.server_hlc).is_some());

    // Passing `weight: None` on the same Wifi tier and echoing `page2.server_hlc` as `client_hlc`
    // after wall-clock time advances must stay on the lock-free read-only fast path.
    tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    let (page3, _) = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        db.sync().merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "android-fast".to_owned(),
                device_name: Some("Pixel 9".to_owned()),
                network_tier: NetworkTier::Wifi,
                weight: None,
                since_seq: page2.sync_seq,
                client_hlc: Some(page2.server_hlc.clone()),
                ..PeerSyncRequest::default()
            },
            2,
        ),
    )
    .await
    .expect("pure pull echoing page2.server_hlc with unchanged weight must remain lock-free")
    .unwrap();
    assert!(page3.sync_seq > page2.sync_seq);
    assert_eq!(page3.server_hlc, stored_hlc);

    active_write.commit().await.unwrap();

    // 3a. Fallback when `device_name` changes.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: None,
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let updated_name: String =
        sqlx::query_scalar("SELECT device_name FROM peer_nodes WHERE peer_id = 'android-fast'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(updated_name, "Pixel 9 Pro");

    // 3b. Fallback when `network_tier` transitions Wifi -> Cellular with `weight: None`
    // (must cap stored weight to MAX_CELLULAR_PEER_WEIGHT).
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: None,
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (tier_after, weight_after): (NetworkTier, f64) = sqlx::query_as(
        "SELECT network_tier, weight FROM peer_nodes WHERE peer_id = 'android-fast'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(tier_after, NetworkTier::Cellular);
    assert!(
        (weight_after - MAX_CELLULAR_PEER_WEIGHT).abs() < 1e-9,
        "Wifi->Cellular with None weight must cap weight to MAX_CELLULAR_PEER_WEIGHT, got {weight_after}"
    );

    // 3c. Fallback when explicit `weight` changes.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let explicit_weight: f64 =
        sqlx::query_scalar("SELECT weight FROM peer_nodes WHERE peer_id = 'android-fast'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!((explicit_weight - 0.25).abs() < 1e-9);

    // 3d. Fallback when peer `last_seen_at` is > 30s stale.
    let stale_ts = UtcDateTime::now() - SignedDuration::from_secs(45);
    sqlx::query("UPDATE peer_nodes SET last_seen_at = ? WHERE peer_id = 'android-fast'")
        .bind(stale_ts)
        .execute(db.pool())
        .await
        .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let refreshed_seen: UtcDateTime =
        sqlx::query_scalar("SELECT last_seen_at FROM peer_nodes WHERE peer_id = 'android-fast'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(refreshed_seen > stale_ts, "stale last_seen_at (>30s) must refresh via write path");

    // 3e. Fallback when skewed `client_hlc` exceeds `sync_clock.last_hlc`.
    let skewed_future = UtcDateTime::now() + SignedDuration::from_mins(5);
    let skewed_hlc = HlcTimestamp::from_datetime(skewed_future, "android-fast").encode();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: head_seq,
            client_hlc: Some(skewed_hlc.clone()),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let witnessed_last_hlc: String =
        sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        compare_hlc(&witnessed_last_hlc, &skewed_hlc).is_gt(),
        "skewed client_hlc must fall back to write path and advance sync_clock.last_hlc"
    );

    // 3f. Fallback on restore rollback epoch update (`since_seq = 0` updates `synced_epoch`)
    // and `resync_min_retained_seq` clearing.
    sqlx::query("UPDATE sync_clock SET restore_epoch = 2, min_retained_seq = 1 WHERE id = 1")
        .execute(db.pool())
        .await
        .unwrap();
    let (rollback_resp, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "android-fast".to_owned(),
                device_name: Some("Pixel 9 Pro".to_owned()),
                network_tier: NetworkTier::Cellular,
                weight: Some(0.25),
                since_seq: head_seq,
                ..PeerSyncRequest::default()
            },
            2,
        )
        .await
        .unwrap();
    assert!(rollback_resp.reset_required);
    assert_eq!(rollback_resp.reset_reason, Some(SyncResetReason::RestoreRollback));
    assert_eq!(
        rollback_resp.remaining_counts, None,
        "reset_required pages must omit remaining_counts"
    );

    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (synced_epoch, resync_marker): (i64, i64) = sqlx::query_as(
        "SELECT synced_epoch, resync_min_retained_seq FROM peer_nodes WHERE peer_id = 'android-fast'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(synced_epoch, 2, "since_seq=0 must fall back to write path and update synced_epoch");
    assert_eq!(resync_marker, 1, "since_seq=0 must record resync_min_retained_seq");

    // Crossing `min_retained_seq` clears `resync_min_retained_seq` back to 0 via write path.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let cleared_marker: i64 = sqlx::query_scalar(
        "SELECT resync_min_retained_seq FROM peer_nodes WHERE peer_id = 'android-fast'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(cleared_marker, 0);

    // 3g. Fallback when a local collection generator becomes stale (drawn entry consumed).
    let list = db
        .catalog()
        .create_manual_collection("Gen List", Some("gen-list"), CollectionRole::List, None, None)
        .await
        .unwrap();
    let b1 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book 1".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b2 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Book 2".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&list.id, &b1.id, None).await.unwrap();
    db.catalog().add_collection_entry(&list.id, &b2.id, None).await.unwrap();
    db.catalog()
        .update_collection_generator(&list.id, Some(true), Some(&b1.id), None)
        .await
        .unwrap();
    // Insert a terminal consumption_log row directly so the generator's current_entry_id is stale.
    sqlx::query(
        "INSERT INTO consumption_log (id, entry_id, ts, status, hlc)
         VALUES ('log-terminal-b1', ?, ?, 'consumed', ?)",
    )
    .bind(&b1.id)
    .bind(UtcDateTime::now())
    .bind(HlcTimestamp::from_datetime(UtcDateTime::now(), "server").encode())
    .execute(db.pool())
    .await
    .unwrap();

    let latest_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fast".to_owned(),
            device_name: Some("Pixel 9 Pro".to_owned()),
            network_tier: NetworkTier::Cellular,
            weight: Some(0.25),
            since_seq: latest_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let drawn_after: Option<String> = sqlx::query_scalar(
        "SELECT current_entry_id FROM collection_generators WHERE collection_id = ?",
    )
    .bind(&list.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(
        drawn_after.as_deref(),
        Some(b2.id.as_str()),
        "stale local generator must force write-path fallback and draw remaining entry"
    );

    db.pool().close().await;
}

#[tokio::test]
async fn test_remaining_counts_and_server_head_seq_across_multipage_sync() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Seed every syncable entity bucket plus a dynamic collection (which must be excluded!).
    let feed_url = Url::parse("https://counts.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Counts Feed"), None).await.unwrap();

    let manual_list = db
        .catalog()
        .create_manual_collection(
            "Counts List",
            Some("counts-list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();

    // Dynamic collection — must NOT be counted in `remaining_counts.collections`.
    sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('dyn-col-1', 'collection', 'Dyn')")
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES ('dyn-col-1', 'dyn-col-1', 'list', '{\"kind\":\"book\"}')",
    )
    .execute(db.pool())
    .await
    .unwrap();

    let mut book_ids = Vec::new();
    for idx in 1..=3 {
        let book = db
            .catalog()
            .upsert_entry(&crate::db::UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: format!("Counts Book {idx}"),
                ..crate::db::UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().add_collection_entry(&manual_list.id, &book.id, None).await.unwrap();
        book_ids.push(book.id);
    }

    db.catalog()
        .update_collection_generator(&manual_list.id, Some(true), Some(&book_ids[0]), None)
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&book_ids[1], ConsumptionStatus::Consumed, Some("Finished"), None)
        .await
        .unwrap();
    db.catalog()
        .append_comparison(
            Some(&manual_list.id),
            &[vec![book_ids[0].clone()], vec![book_ids[1].clone()]],
            None,
        )
        .await
        .unwrap();

    let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(
        roche_core::boards::HackerNewsSection::Top,
    );
    let board = db.boards().create(&spec, None, None, 30).await.unwrap();
    db.boards().mark_seen(&board.id, "hn-counts-1").await.unwrap();

    let mut conn = db.pool().acquire().await.unwrap();
    SyncRepo::record_tombstone_with_hlc(
        &mut conn,
        ActivityEntityType::Entry,
        "deleted-entry-1",
        UtcDateTime::now(),
        &HlcTimestamp::from_datetime(UtcDateTime::now(), "server").encode(),
    )
    .await
    .unwrap();
    drop(conn);

    // Ensure the feed row is live so feeds bucket is exercised.
    assert_ne!(feed.id, "");

    let head_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    let mut cursor = 0_i64;
    let mut saw_has_more = false;
    let mut prev_total_remaining = u64::MAX;

    loop {
        let (resp, _) = db
            .sync()
            .merge_peer_state_with_limit(
                &PeerSyncRequest {
                    peer_id: "counts-peer".to_owned(),
                    since_seq: cursor,
                    ..PeerSyncRequest::default()
                },
                2,
            )
            .await
            .unwrap();

        assert_eq!(resp.server_head_seq, Some(head_seq));
        assert_eq!(resp.accepts_gzip_requests, Some(true));

        if resp.has_more {
            saw_has_more = true;
            let counts = resp
                .remaining_counts
                .as_ref()
                .expect("intermediate page with has_more must include remaining_counts");

            // Ground-truth verification against SQLite for `sync_seq > resp.sync_seq`.
            let exp_feeds: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM entries e
                 JOIN feed_sources fs ON fs.collection_id = e.id
                 WHERE e.sync_seq > ?",
            )
            .bind(resp.sync_seq)
            .fetch_one(db.pool())
            .await
            .unwrap();
            let exp_collections: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM entries e
                 JOIN collection_specs cs ON cs.collection_id = e.id
                 LEFT JOIN feed_sources fs ON fs.collection_id = e.id
                 WHERE e.sync_seq > ?
                   AND fs.collection_id IS NULL
                   AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
                   AND cs.collection_role != 'system'",
            )
            .bind(resp.sync_seq)
            .fetch_one(db.pool())
            .await
            .unwrap();
            let exp_items: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM entries e
                 LEFT JOIN feed_sources fs ON fs.collection_id = e.id
                 LEFT JOIN collection_specs cs ON cs.collection_id = e.id
                 WHERE e.sync_seq > ?
                   AND fs.collection_id IS NULL
                   AND cs.collection_id IS NULL",
            )
            .bind(resp.sync_seq)
            .fetch_one(db.pool())
            .await
            .unwrap();
            let expected_memberships: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM collection_entries WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let expected_generators: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM collection_generators WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let expected_diary_rows: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM consumption_log WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let exp_comp: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM comparisons WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let exp_tomb: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM sync_tombstones WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let exp_boards: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM boards WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();
            let exp_bis: i64 =
                sqlx::query_scalar("SELECT COUNT(*) FROM board_item_states WHERE sync_seq > ?")
                    .bind(resp.sync_seq)
                    .fetch_one(db.pool())
                    .await
                    .unwrap();

            assert_eq!(counts.feeds, u64::try_from(exp_feeds).unwrap());
            assert_eq!(counts.collections, u64::try_from(exp_collections).unwrap());
            assert_eq!(counts.items, u64::try_from(exp_items).unwrap());
            assert_eq!(counts.collection_entries, u64::try_from(expected_memberships).unwrap());
            assert_eq!(counts.collection_generators, u64::try_from(expected_generators).unwrap());
            assert_eq!(counts.consumption_log, u64::try_from(expected_diary_rows).unwrap());
            assert_eq!(counts.comparisons, u64::try_from(exp_comp).unwrap());
            assert_eq!(counts.tombstones, u64::try_from(exp_tomb).unwrap());
            assert_eq!(counts.boards, u64::try_from(exp_boards).unwrap());
            assert_eq!(counts.board_item_states, u64::try_from(exp_bis).unwrap());

            let total_remaining = counts.feeds
                + counts.collections
                + counts.items
                + counts.collection_entries
                + counts.collection_generators
                + counts.consumption_log
                + counts.comparisons
                + counts.tombstones
                + counts.boards
                + counts.board_item_states;
            assert!(
                total_remaining <= prev_total_remaining,
                "remaining counts must decrease monotonically across pages"
            );
            prev_total_remaining = total_remaining;
            cursor = resp.sync_seq;
        } else {
            assert_eq!(resp.remaining_counts, None, "final page must omit remaining_counts");
            assert_eq!(resp.sync_seq, head_seq);
            break;
        }
    }
    assert!(saw_has_more, "expected multi-page sync");

    // Idle catch-up pull also sets server_head_seq + accepts_gzip_requests and omits remaining_counts.
    let (idle_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "counts-peer".to_owned(),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(!idle_resp.has_more);
    assert_eq!(idle_resp.server_head_seq, Some(head_seq));
    assert_eq!(idle_resp.accepts_gzip_requests, Some(true));
    assert_eq!(idle_resp.remaining_counts, None);
}

#[tokio::test]
async fn test_item_tombstone_index_and_collection_cycle_guard_in_same_batch() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let old_hlc =
        HlcTimestamp::from_datetime(now - SignedDuration::from_mins(10), "peer-a").encode();
    let mid_hlc =
        HlcTimestamp::from_datetime(now - SignedDuration::from_mins(5), "server").encode();
    let new_hlc = HlcTimestamp::from_datetime(now, "peer-a").encode();

    // Seed two item tombstones at `mid_hlc`:
    // 1. Feed-scoped tombstone for suppressed-url (incoming entry is older -> suppressed).
    // 2. Manual tombstone for revived-url (incoming entry is newer -> clears tombstone & inserts).
    let feed_url = "https://tombindex.example.com/rss.xml";
    let suppressed_url = "https://tombindex.example.com/suppressed";
    let revived_url = "https://tombindex.example.com/revived";
    {
        let mut conn = db.pool().acquire().await.unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Item,
            &item_natural_key(Some(feed_url), suppressed_url),
            now - SignedDuration::from_mins(5),
            &mid_hlc,
        )
        .await
        .unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Item,
            &item_natural_key(None, revived_url),
            now - SignedDuration::from_mins(5),
            &mid_hlc,
        )
        .await
        .unwrap();
    }

    let make_inbox_article = |id: &str, url: &str, hlc: &str| SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::Article,
        title: id.to_owned(),
        creators: Vec::new(),
        url: Some(url.to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.to_owned(),
        content: Some(SyncEntryContent {
            content_type: ContentType::Article,
            content_html: Some("<p>body</p>".to_owned()),
            audio_url: None,
            video_url: None,
            duration: None,
        }),
        state: Some(SyncEntryState {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.0,
            interaction_updated_at: Some(now),
            hlc: hlc.to_owned(),
        }),
        collection_spec: None,
        feed_source: None,
    };

    let make_manual_list = |id: &str, title: &str| SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::Collection,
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
        created_at: Some(now),
        updated_at: Some(now),
        hlc: new_hlc.clone(),
        content: None,
        state: None,
        collection_spec: Some(SyncCollectionSpec {
            slug: Some(id.to_owned()),
            role: CollectionRole::List,
            rule_json: None,
            color: None,
        }),
        feed_source: None,
    };

    let suppressed_id = deterministic_item_id(Some(feed_url), suppressed_url);
    let revived_id = deterministic_item_id(None, revived_url);

    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![
                make_inbox_article(&suppressed_id, suppressed_url, &old_hlc),
                make_inbox_article(&revived_id, revived_url, &new_hlc),
                make_manual_list("col-cyc-a", "Cycle A"),
                make_manual_list("col-cyc-b", "Cycle B"),
            ],
            collection_entries: vec![
                // Valid leaf membership (entry is not a collection -> CTE skipped)
                SyncCollectionEntryRecord {
                    collection_id: "col-cyc-a".to_owned(),
                    entry_id: revived_id.clone(),
                    position: None,
                    added_at: now,
                    hlc: new_hlc.clone(),
                },
                // Collection nesting A -> B (allowed) followed by B -> A (cycle -> blocked!)
                SyncCollectionEntryRecord {
                    collection_id: "col-cyc-a".to_owned(),
                    entry_id: "col-cyc-b".to_owned(),
                    position: None,
                    added_at: now,
                    hlc: new_hlc.clone(),
                },
                SyncCollectionEntryRecord {
                    collection_id: "col-cyc-b".to_owned(),
                    entry_id: "col-cyc-a".to_owned(),
                    position: None,
                    added_at: now,
                    hlc: new_hlc.clone(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Suppressed item (matched via suffix in ItemTombstoneIndex without resolved feed) was skipped.
    let suppressed_exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ?")
        .bind(&suppressed_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(suppressed_exists.is_none(), "stale item must be suppressed by ItemTombstoneIndex");

    // Revived item inserted AND its stale manual tombstone was cleared.
    let revived_exists: Option<i64> = sqlx::query_scalar("SELECT 1 FROM entries WHERE id = ?")
        .bind(&revived_id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
    assert!(revived_exists.is_some(), "newer item must beat stale tombstone");
    let remaining_manual_tomb: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ?",
    )
    .bind(item_natural_key(None, revived_url))
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(remaining_manual_tomb, 0, "stale manual tombstone must be cleared");

    // Leaf membership & colA -> colB exist, while cyclic colB -> colA was rejected!
    let has_edge = |c: &str, e: &str| {
        let pool = db.pool().clone();
        let c = c.to_owned();
        let e = e.to_owned();
        async move {
            sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(c)
            .bind(e)
            .fetch_optional(&pool)
            .await
            .unwrap()
            .is_some()
        }
    };
    assert!(has_edge("col-cyc-a", &revived_id).await);
    assert!(has_edge("col-cyc-a", "col-cyc-b").await);
    assert!(
        !has_edge("col-cyc-b", "col-cyc-a").await,
        "same-batch collection cycle must be blocked"
    );
}

#[tokio::test]
async fn test_non_spec_same_batch_cycle_and_max_ancestor_depth_enforcement() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let hlc = HlcTimestamp::from_datetime(now, "peer-depth").encode();

    let make_book = |id: &str| SyncEntryRecord {
        id: id.to_owned(),
        kind: EntryKind::Book,
        title: id.to_owned(),
        creators: Vec::new(),
        url: None,
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: Vec::new(),
        merged_into_id: None,
        created_at: Some(now),
        updated_at: Some(now),
        hlc: hlc.clone(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    };
    let make_edge = |c: &str, e: &str| SyncCollectionEntryRecord {
        collection_id: c.to_owned(),
        entry_id: e.to_owned(),
        position: None,
        added_at: now,
        hlc: hlc.clone(),
    };
    let has_edge = |c: &str, e: &str| {
        let pool = db.pool().clone();
        let c = c.to_owned();
        let e = e.to_owned();
        async move {
            sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(c)
            .bind(e)
            .fetch_optional(&pool)
            .await
            .unwrap()
            .is_some()
        }
    };

    // 1. Non-spec same-batch cycle (`book-a -> book-b`, `book-b -> book-a`).
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-depth".to_owned(),
            entries: vec![make_book("book-a"), make_book("book-b")],
            collection_entries: vec![make_edge("book-a", "book-b"), make_edge("book-b", "book-a")],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(has_edge("book-a", "book-b").await);
    assert!(!has_edge("book-b", "book-a").await, "non-spec same-batch cycle must be rejected");

    // 2. MAX_ANCESTOR_DEPTH (128) enforcement on a same-batch chain of non-spec entries.
    let chain_entries: Vec<SyncEntryRecord> =
        (0..=129).map(|i| make_book(&format!("chain-{i}"))).collect();
    let chain_edges: Vec<SyncCollectionEntryRecord> =
        (0..=128).map(|i| make_edge(&format!("chain-{i}"), &format!("chain-{}", i + 1))).collect();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-depth".to_owned(),
            entries: chain_entries,
            collection_entries: chain_edges,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(has_edge("chain-0", "chain-1").await);
    assert!(has_edge("chain-127", "chain-128").await);
    assert!(
        !has_edge("chain-128", "chain-129").await,
        "129th edge on non-spec chain must be blocked by MAX_ANCESTOR_DEPTH (128)"
    );
    let chain_edge_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM collection_entries WHERE collection_id LIKE 'chain-%'",
    )
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(chain_edge_count, 128);

    // 3. Attaching a leaf to a depth-128 nested collection (testing both mid-batch invalidation
    // of `verified_shallow_parents` and fresh-batch enforcement against pre-existing depth-128).
    for i in 0..=128 {
        let col_id = format!("deep-col-{i}");
        sqlx::query("INSERT INTO entries (id, kind, title, hlc) VALUES (?, 'collection', ?, ?)")
            .bind(&col_id)
            .bind(&col_id)
            .bind(&hlc)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role)
             VALUES (?, NULL, 'list')",
        )
        .bind(&col_id)
        .execute(db.pool())
        .await
        .unwrap();
    }
    for i in 1..128 {
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, hlc) VALUES (?, ?, ?)",
        )
        .bind(format!("deep-col-{i}"))
        .bind(format!("deep-col-{}", i + 1))
        .bind(&hlc)
        .execute(db.pool())
        .await
        .unwrap();
    }
    for leaf_id in ["deep-leaf-ok", "deep-leaf-blocked-same-batch", "deep-leaf-blocked-next-batch"]
    {
        sqlx::query("INSERT INTO entries (id, kind, title, hlc) VALUES (?, 'book', ?, ?)")
            .bind(leaf_id)
            .bind(leaf_id)
            .bind(&hlc)
            .execute(db.pool())
            .await
            .unwrap();
    }

    // Batch A: deep-col-128 starts at depth 127 (leaf allowed & cached shallow), then
    // deep-col-0 -> deep-col-1 raises deep-col-128 to depth 128 (must invalidate cache), so the
    // second leaf in the same batch is blocked!
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-depth".to_owned(),
            collection_entries: vec![
                make_edge("deep-col-128", "deep-leaf-ok"),
                make_edge("deep-col-0", "deep-col-1"),
                make_edge("deep-col-128", "deep-leaf-blocked-same-batch"),
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(has_edge("deep-col-128", "deep-leaf-ok").await);
    assert!(has_edge("deep-col-0", "deep-col-1").await);
    assert!(
        !has_edge("deep-col-128", "deep-leaf-blocked-same-batch").await,
        "attaching a leaf after raising parent to depth 128 in the same batch must be blocked"
    );

    // Batch B: attaching a fresh leaf to the now pre-existing depth-128 collection must also block.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-depth".to_owned(),
            collection_entries: vec![make_edge("deep-col-128", "deep-leaf-blocked-next-batch")],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        !has_edge("deep-col-128", "deep-leaf-blocked-next-batch").await,
        "attaching a leaf to a pre-existing depth-128 collection must be blocked"
    );
}

#[tokio::test]
async fn test_item_tombstone_index_in_batch_multi_feed_and_mid_batch_clear() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let now = UtcDateTime::now();
    let t_old = now - SignedDuration::from_mins(15);
    let t_mid = now - SignedDuration::from_mins(10);
    let t_new = now - SignedDuration::from_mins(5);
    let hlc_old = HlcTimestamp::from_datetime(t_old, "peer-a").encode();
    let hlc_mid = HlcTimestamp::from_datetime(t_mid, "peer-a").encode();
    let hlc_new = HlcTimestamp::from_datetime(t_new, "peer-b").encode();

    let make_inbox_article =
        |id: &str, url: &str, hlc: &str, identifiers: Vec<crate::db::EntryIdentifier>| {
            SyncEntryRecord {
                id: id.to_owned(),
                kind: EntryKind::Article,
                title: id.to_owned(),
                creators: Vec::new(),
                url: Some(url.to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers,
                merged_into_id: None,
                created_at: Some(now),
                updated_at: Some(now),
                hlc: hlc.to_owned(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: Some("<p>body</p>".to_owned()),
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: Some(now),
                    hlc: hlc.to_owned(),
                }),
                collection_spec: None,
                feed_source: None,
            }
        };
    let entry_exists = |id: &str| {
        let pool = db.pool().clone();
        let id = id.to_owned();
        async move {
            sqlx::query_scalar::<_, i64>("SELECT 1 FROM entries WHERE id = ?")
                .bind(id)
                .fetch_optional(&pool)
                .await
                .unwrap()
                .is_some()
        }
    };
    let item_tomb_exists = |nat_key: &str| {
        let pool = db.pool().clone();
        let nat_key = nat_key.to_owned();
        async move {
            sqlx::query_scalar::<_, i64>(
                "SELECT 1 FROM sync_tombstones WHERE entity_type = 'item' AND natural_key = ?",
            )
            .bind(nat_key)
            .fetch_optional(&pool)
            .await
            .unwrap()
            .is_some()
        }
    };

    // 1. Item tombstone in the SAME PeerSyncRequest.tombstones suppresses entry in entries.
    let same_batch_url = "https://inbatch.example.com/suppressed-same-req";
    let same_batch_id = deterministic_item_id(None, same_batch_url);
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            tombstones: vec![SyncTombstone {
                entity_type: ActivityEntityType::Item,
                natural_key: item_natural_key(None, same_batch_url),
                deleted_at: t_new,
                hlc: hlc_new.clone(),
            }],
            entries: vec![make_inbox_article(&same_batch_id, same_batch_url, &hlc_old, Vec::new())],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        !entry_exists(&same_batch_id).await,
        "in-batch item tombstone must suppress older entry in same PeerSyncRequest"
    );

    // 2. Multiple tombstones for the same item_url across two feeds (older vs newer).
    let alpha_feed_url = "https://feed-a.example.com/rss.xml";
    let beta_feed_url = "https://feed-b.example.com/rss.xml";
    let alpha_feed = db
        .feeds()
        .create(FeedType::Rss, &Url::parse(alpha_feed_url).unwrap(), Some("Feed A"), None)
        .await
        .unwrap();
    let beta_feed = db
        .feeds()
        .create(FeedType::Rss, &Url::parse(beta_feed_url).unwrap(), Some("Feed B"), None)
        .await
        .unwrap();
    let shared_url = "https://multi.example.com/shared-post";
    let alpha_tomb = item_natural_key(Some(alpha_feed_url), shared_url);
    let beta_tomb = item_natural_key(Some(beta_feed_url), shared_url);
    {
        let mut conn = db.pool().acquire().await.unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Item,
            &alpha_tomb,
            t_old,
            &hlc_old,
        )
        .await
        .unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Item,
            &beta_tomb,
            t_new,
            &hlc_new,
        )
        .await
        .unwrap();
    }

    // 2a. Unscoped/detached item at hlc_mid matches both via suffix: newer beta_tomb suppresses
    // without prematurely clearing older alpha_tomb.
    let alpha_item_id = deterministic_item_id(Some(alpha_feed_url), shared_url);
    let beta_item_id = deterministic_item_id(Some(beta_feed_url), shared_url);
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![make_inbox_article(&alpha_item_id, shared_url, &hlc_mid, Vec::new())],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        !entry_exists(&alpha_item_id).await,
        "newer sibling feed tombstone must suppress via suffix"
    );
    assert!(
        item_tomb_exists(&alpha_tomb).await,
        "older feed tombstone must stay intact when suppressed"
    );
    assert!(item_tomb_exists(&beta_tomb).await, "newer feed tombstone must remain intact");

    // 2b. Feed-scoped entries at hlc_mid in the same batch: alpha_feed beats alpha_tomb (clears
    // alpha_tomb and inserts), while beta_feed loses to beta_tomb (suppressed and keeps beta_tomb).
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![
                make_inbox_article(&alpha_item_id, shared_url, &hlc_mid, Vec::new()),
                make_inbox_article(&beta_item_id, shared_url, &hlc_mid, Vec::new()),
            ],
            collection_entries: vec![
                SyncCollectionEntryRecord {
                    collection_id: alpha_feed.id.clone(),
                    entry_id: alpha_item_id.clone(),
                    position: None,
                    added_at: t_mid,
                    hlc: hlc_mid.clone(),
                },
                SyncCollectionEntryRecord {
                    collection_id: beta_feed.id.clone(),
                    entry_id: beta_item_id.clone(),
                    position: None,
                    added_at: t_mid,
                    hlc: hlc_mid.clone(),
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(entry_exists(&alpha_item_id).await, "feed A entry must beat older feed A tombstone");
    assert!(!entry_exists(&beta_item_id).await, "feed B entry must lose to newer feed B tombstone");
    assert!(!item_tomb_exists(&alpha_tomb).await, "stale feed A tombstone must be cleared");
    assert!(item_tomb_exists(&beta_tomb).await, "newer feed B tombstone must remain");

    // 3. Stale tombstone cleared mid-batch removes it from ItemTombstoneIndex so a second item
    // with the same URL (even with an older HLC) is allowed in the same batch.
    let mid_clear_url = "https://midclear.example.com/revived-twice";
    let mid_clear_tomb = item_natural_key(None, mid_clear_url);
    {
        let mut conn = db.pool().acquire().await.unwrap();
        SyncRepo::record_tombstone_with_hlc(
            &mut conn,
            ActivityEntityType::Item,
            &mid_clear_tomb,
            t_mid,
            &hlc_mid,
        )
        .await
        .unwrap();
    }
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            entries: vec![
                make_inbox_article(
                    "mid-clear-first",
                    mid_clear_url,
                    &hlc_new,
                    vec![crate::db::EntryIdentifier {
                        scheme: SCHEME_FEED_GUID.to_owned(),
                        value: "f1:g1".to_owned(),
                    }],
                ),
                make_inbox_article(
                    "mid-clear-second",
                    mid_clear_url,
                    &hlc_old,
                    vec![crate::db::EntryIdentifier {
                        scheme: SCHEME_FEED_GUID.to_owned(),
                        value: "f2:g2".to_owned(),
                    }],
                ),
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(entry_exists("mid-clear-first").await);
    assert!(
        entry_exists("mid-clear-second").await,
        "clearing a stale tombstone mid-batch must update ItemTombstoneIndex for subsequent items"
    );
    assert!(!item_tomb_exists(&mid_clear_tomb).await);
}

#[tokio::test]
async fn test_pure_pull_read_only_clock_skew_offline_stale_server_and_malformed_hlc_fallbacks() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Register client peer and server peer on the write path.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let head_seq = init_resp.sync_seq;

    // 1a. Negative clock skew on client peer (`last_seen_at > now`) forces write-path refresh.
    let future_ts = UtcDateTime::now() + SignedDuration::from_secs(120);
    sqlx::query("UPDATE peer_nodes SET last_seen_at = ? WHERE peer_id = 'android-fb'")
        .bind(future_ts)
        .execute(db.pool())
        .await
        .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let client_seen_after: UtcDateTime =
        sqlx::query_scalar("SELECT last_seen_at FROM peer_nodes WHERE peer_id = 'android-fb'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        client_seen_after < future_ts,
        "future client last_seen_at (negative clock skew) must fall back to write path"
    );

    // 1b. Negative clock skew on `'server'` peer (`last_seen_at > now`) while client is fresh.
    sqlx::query("UPDATE peer_nodes SET last_seen_at = ? WHERE peer_id = ?")
        .bind(future_ts)
        .bind(SERVER_PEER_ID)
        .execute(db.pool())
        .await
        .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let server_seen_after_skew: UtcDateTime =
        sqlx::query_scalar("SELECT last_seen_at FROM peer_nodes WHERE peer_id = ?")
            .bind(SERVER_PEER_ID)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        server_seen_after_skew < future_ts,
        "future server last_seen_at (negative clock skew) must fall back to write path"
    );

    // 2. `Offline` tier transition must fall back to write path and drop weight to 0.0.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Offline,
            weight: None,
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let (offline_tier, offline_weight): (NetworkTier, f64) =
        sqlx::query_as("SELECT network_tier, weight FROM peer_nodes WHERE peer_id = 'android-fb'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(offline_tier, NetworkTier::Offline);
    assert!(offline_weight.abs() < 1e-9, "Offline tier must force weight to 0.0");

    // Restore Wifi weight before testing stale server row and malformed client_hlc.
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // 3. Stale `'server'` peer row (>30s) while client peer is fresh must fall back to write path.
    let stale_server_ts = UtcDateTime::now() - SignedDuration::from_secs(45);
    sqlx::query("UPDATE peer_nodes SET last_seen_at = ? WHERE peer_id = ?")
        .bind(stale_server_ts)
        .bind(SERVER_PEER_ID)
        .execute(db.pool())
        .await
        .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let server_seen_refreshed: UtcDateTime =
        sqlx::query_scalar("SELECT last_seen_at FROM peer_nodes WHERE peer_id = ?")
            .bind(SERVER_PEER_ID)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        server_seen_refreshed > stale_server_ts,
        "stale 'server' peer row (>30s) must force write-path refresh even when client is fresh"
    );

    // 4. Malformed `client_hlc` must fall back to write path (ticking `sync_clock.last_hlc`),
    // whereas a valid `client_hlc <= sync_clock.last_hlc` stays on the read-only fast path.
    let clock_hlc_before: String =
        sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            client_hlc: Some(clock_hlc_before.clone()),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let clock_hlc_after_fast: String =
        sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(
        clock_hlc_after_fast, clock_hlc_before,
        "valid pure pull must stay read-only without mutating sync_clock.last_hlc"
    );

    let _ = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "android-fb".to_owned(),
            device_name: Some("Pixel 9".to_owned()),
            network_tier: NetworkTier::Wifi,
            weight: Some(0.8),
            since_seq: head_seq,
            client_hlc: Some("not-a-valid-hlc".to_owned()),
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let clock_hlc_after_malformed: String =
        sqlx::query_scalar("SELECT last_hlc FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(
        compare_hlc(&clock_hlc_after_malformed, &clock_hlc_before).is_gt(),
        "malformed client_hlc must fall back to write path and tick sync_clock.last_hlc"
    );
}

#[tokio::test]
async fn test_remaining_counts_excludes_system_entries_and_dynamic_collections_and_memberships() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    // Register peer at baseline so subsequent pulls do not trigger RestoreRollback resets.
    let (init_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "excl-peer".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let baseline_seq = init_resp.sync_seq;

    // Anchor row returned alone on page 1 (`max_page_changes = 1`).
    sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('anchor-book', 'book', 'Anchor')")
        .execute(db.pool())
        .await
        .unwrap();
    let anchor_seq: i64 =
        sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = 'anchor-book'")
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(anchor_seq > baseline_seq);

    // Seed: 1 feed, 1 manual list, 1 dynamic collection, 1 system collection, 2 books,
    // 1 manual membership (counted) and 1 dynamic collection membership (excluded!).
    let feed_url = Url::parse("https://excl.example.com/rss.xml").unwrap();
    let _feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Excl Feed"), None).await.unwrap();
    let manual_list = db
        .catalog()
        .create_manual_collection(
            "Excl Manual List",
            Some("excl-manual-list"),
            CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();

    sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('dyn-excl-1', 'collection', 'Dyn')")
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES ('dyn-excl-1', 'dyn-excl-1', 'list', '{\"kind\":\"book\"}')",
    )
    .execute(db.pool())
    .await
    .unwrap();

    sqlx::query("INSERT INTO entries (id, kind, title) VALUES ('sys-excl-1', 'collection', 'Sys')")
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json)
         VALUES ('sys-excl-1', 'sys-excl-1', 'system', NULL)",
    )
    .execute(db.pool())
    .await
    .unwrap();

    let b1 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Excl Book 1".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let b2 = db
        .catalog()
        .upsert_entry(&crate::db::UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Excl Book 2".to_owned(),
            ..crate::db::UpsertEntryInput::default()
        })
        .await
        .unwrap();
    db.catalog().add_collection_entry(&manual_list.id, &b1.id, None).await.unwrap();
    sqlx::query(
        "INSERT INTO collection_entries (collection_id, entry_id) VALUES ('dyn-excl-1', ?)",
    )
    .bind(&b2.id)
    .execute(db.pool())
    .await
    .unwrap();

    // Confirm all excluded rows actually lie strictly above `anchor_seq`.
    for excluded_id in ["dyn-excl-1", "sys-excl-1"] {
        let seq: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
            .bind(excluded_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert!(seq > anchor_seq, "{excluded_id} must sit above anchor_seq");
    }
    let dyn_ce_seq: i64 = sqlx::query_scalar(
        "SELECT sync_seq FROM collection_entries WHERE collection_id = 'dyn-excl-1' AND entry_id = ?",
    )
    .bind(&b2.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert!(dyn_ce_seq > anchor_seq, "dynamic membership must sit above anchor_seq");

    let (page1, _) = db
        .sync()
        .merge_peer_state_with_limit(
            &PeerSyncRequest {
                peer_id: "excl-peer".to_owned(),
                since_seq: baseline_seq,
                ..PeerSyncRequest::default()
            },
            1,
        )
        .await
        .unwrap();
    assert!(!page1.reset_required);
    assert!(page1.has_more);
    assert_eq!(page1.sync_seq, anchor_seq);

    let counts = page1.remaining_counts.expect("page1 must include remaining_counts");
    assert_eq!(counts.feeds, 1, "feed counted exclusively in feeds");
    assert_eq!(counts.collections, 1, "only manual list counted; dynamic/system/feed excluded");
    assert_eq!(counts.items, 2, "only plain books counted; dynamic/system entries excluded");
    assert_eq!(
        counts.collection_entries, 1,
        "only manual membership counted; dynamic collection membership excluded"
    );
    assert_eq!(counts.collection_generators, 0);
    assert_eq!(counts.consumption_log, 0);
    assert_eq!(counts.comparisons, 0);
    assert_eq!(counts.tombstones, 0);
    assert_eq!(counts.boards, 0);
    assert_eq!(counts.board_item_states, 0);
}

#[tokio::test]
async fn test_fetch_error_sync_lww_clearing_html_protection_and_tombstone_skip() {
    use roche_core::fetch_error::{
        ArticleFetchError, ArticleFetchErrorKind, extract_fetch_error_from_value,
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. Metadata-only sync batch (`content: None`) carrying `fetch_error` must NOT persist
    //    `fetch_error` onto an entry that already has `entry_content.content_html`.
    let html_url = Url::parse("https://example.com/has-html").unwrap();
    let (with_html, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &html_url,
            title: "Already Extracted",
            summary: None,
            content_html: Some("<p>Readable article body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();

    let cf_meta = serde_json::json!({
        "fetch_error": {
            "kind": "bot_challenge",
            "message": "Blocked by Cloudflare anti-bot challenge.",
            "status": 403,
            "provider": "Cloudflare"
        }
    });
    let high_hlc = "009999999999999-0000-peer-remote";
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-remote".to_owned(),
            entries: vec![SyncEntryRecord {
                id: with_html.id.clone(),
                kind: EntryKind::Article,
                title: "Already Extracted".to_owned(),
                creators: Vec::new(),
                url: Some(html_url.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(cf_meta.clone()),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: high_hlc.to_owned(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_meta_only = db.catalog().get_entry(&with_html.id).await.unwrap().unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&after_meta_only.metadata)).is_none(),
        "metadata-only batch must not persist fetch_error when entry already has HTML"
    );

    // 2. Entry without HTML: newer peer omitting `fetch_error` clears it; older peer must not revive it.
    let err_url = Url::parse("https://example.com/blocked-then-cleared").unwrap();
    let (blocked_item, _) =
        db.items().save_manual_with_tags(&err_url, "Blocked Post", &[]).await.unwrap();
    let recorded = ArticleFetchError {
        kind: ArticleFetchErrorKind::BotChallenge,
        message: "Blocked by Cloudflare anti-bot challenge.".to_owned(),
        status: Some(403),
        provider: Some("Cloudflare".to_owned()),
        at: None,
    };
    assert!(db.items().record_fetch_error(&blocked_item.id, &recorded).await.unwrap());
    let before_clear = db.catalog().get_entry(&blocked_item.id).await.unwrap().unwrap();
    assert!(extract_fetch_error_from_value(Some(&before_clear.metadata)).is_some());

    let clear_hlc = "009999999999998-0000-peer-clear";
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-clear".to_owned(),
            entries: vec![SyncEntryRecord {
                id: blocked_item.id.clone(),
                kind: EntryKind::Article,
                title: "Blocked Post".to_owned(),
                creators: Vec::new(),
                url: Some(err_url.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: clear_hlc.to_owned(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_clear = db.catalog().get_entry(&blocked_item.id).await.unwrap().unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&after_clear.metadata)).is_none(),
        "newer peer omitting fetch_error must clear it"
    );

    // Older peer re-sending the stale `fetch_error` must NOT revive it.
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale".to_owned(),
            entries: vec![SyncEntryRecord {
                id: blocked_item.id.clone(),
                kind: EntryKind::Article,
                title: "Blocked Post".to_owned(),
                creators: Vec::new(),
                url: Some(err_url.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(cf_meta.clone()),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: "000000000000001-0000-peer-stale".to_owned(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let after_stale = db.catalog().get_entry(&blocked_item.id).await.unwrap().unwrap();
    assert!(
        extract_fetch_error_from_value(Some(&after_stale.metadata)).is_none(),
        "older peer must not revive cleared fetch_error"
    );

    // 3. Tombstoned pure-inbox article carrying `fetch_error` must stay skipped (no catalog zombie).
    let dead_url = Url::parse("https://example.com/deleted-blocked-post").unwrap();
    let (dead_item, _) =
        db.items().save_manual_with_tags(&dead_url, "Deleted Blocked Post", &[]).await.unwrap();
    assert!(db.items().record_fetch_error(&dead_item.id, &recorded).await.unwrap());
    assert!(db.items().delete(&dead_item.id).await.unwrap());
    assert!(db.catalog().get_entry(&dead_item.id).await.unwrap().is_none());

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale-delete".to_owned(),
            entries: vec![SyncEntryRecord {
                id: dead_item.id.clone(),
                kind: EntryKind::Article,
                title: "Deleted Blocked Post".to_owned(),
                creators: Vec::new(),
                url: Some(dead_url.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(cf_meta),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: "000000000000001-0000-peer-stale-delete".to_owned(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::Unread,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: None,
                    hlc: "000000000000001-0000-peer-stale-delete".to_owned(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        db.catalog().get_entry(&dead_item.id).await.unwrap().is_none(),
        "tombstoned pure-inbox article with fetch_error must not resurrect as a catalog entry"
    );
}

#[tokio::test]
async fn test_found_in_peer_sync_incremental_export_crdt_convergence_tombstone_and_merge() {
    use roche_core::found_in::{FoundInSource, extract_found_in_from_value};

    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. `attach_found_in(..., add_to_queue = false)` advances `entries.sync_seq` and exports
    //    updated `found_in` via incremental `merge_peer_state(since_seq)`.
    let url1 = Url::parse("https://example.com/found-in-inc-export").unwrap();
    let (item1, _) =
        db.items().save_manual_with_tags(&url1, "Incremental Target", &[]).await.unwrap();
    let (baseline_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-inc".to_owned(),
            since_seq: 0,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let baseline_seq = baseline_resp.sync_seq;

    let src_b = FoundInSource {
        entry_id: Some("origin-b".to_owned()),
        title: "Origin B".to_owned(),
        url: Some("https://origin.example.com/b".to_owned()),
        source_name: Some("Blog B".to_owned()),
        saved_at: Some("2026-12-28T12:00:00Z".to_owned()),
    };
    let attached = db.items().attach_found_in(&item1.id, &src_b, false).await.unwrap().unwrap();
    assert_eq!(attached.found_in.len(), 1);

    let seq_after_attach: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&item1.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(
        seq_after_attach > baseline_seq,
        "attach_found_in(add_to_queue=false) must advance entries.sync_seq"
    );

    let (inc_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-inc".to_owned(),
            since_seq: baseline_seq,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let exported = inc_resp
        .entries
        .iter()
        .find(|e| e.id == item1.id)
        .expect("incremental sync must export entry after attach_found_in");
    let exported_fi = extract_found_in_from_value(exported.metadata.as_ref());
    assert_eq!(exported_fi.len(), 1);
    assert_eq!(exported_fi[0].entry_id.as_deref(), Some("origin-b"));

    // 2. Concurrent bidirectional CRDT convergence:
    //    Server has `found_in = [B]` at HLC T2; incoming peer pushes `found_in = [A]` at T1 < T2.
    //    Server must union -> `[A, B]` (preserving HLC T2), return `[A, B]` to peer, and then
    //    converge cleanly on the next sync with zero echo!
    let t2_hlc = "009999999999990-0000-server-t2";
    sqlx::query("UPDATE entries SET hlc = ? WHERE id = ?")
        .bind(t2_hlc)
        .bind(&item1.id)
        .execute(db.pool())
        .await
        .unwrap();
    let seq_before_concurrent: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();

    let src_a_json = serde_json::json!({
        "found_in": [{
            "entry_id": "origin-a",
            "title": "Origin A",
            "url": "https://origin.example.com/a",
            "source_name": "Blog A",
            "saved_at": "2026-12-28T11:00:00Z"
        }]
    });
    let t1_hlc = "001000000000000-0000-peer-a";
    let (conv_resp1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: seq_before_concurrent,
            entries: vec![SyncEntryRecord {
                id: item1.id.clone(),
                kind: EntryKind::Article,
                title: "Incremental Target".to_owned(),
                creators: Vec::new(),
                url: Some(url1.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(src_a_json),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: t1_hlc.to_owned(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Server persisted [A, B] while retaining newer HLC T2, and returned [A, B] to peer-a.
    let persisted = db.catalog().get_entry(&item1.id).await.unwrap().unwrap();
    let persisted_fi = extract_found_in_from_value(Some(&persisted.metadata));
    assert_eq!(persisted_fi.len(), 2, "concurrent CRDT merge must union [A, B]");
    assert_eq!(persisted_fi[0].entry_id.as_deref(), Some("origin-a"));
    assert_eq!(persisted_fi[1].entry_id.as_deref(), Some("origin-b"));
    let persisted_hlc: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&item1.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(persisted_hlc, t2_hlc);

    let echoed_union = conv_resp1
        .entries
        .iter()
        .find(|e| e.id == item1.id)
        .expect("server must return unioned [A, B] so peer-a learns about B");
    let echoed_fi = extract_found_in_from_value(echoed_union.metadata.as_ref());
    assert_eq!(echoed_fi.len(), 2);
    assert_eq!(echoed_union.hlc, t2_hlc);

    // Next sync: peer-a now holds the converged [A, B] at T2 and pushes it back with
    // `since_seq = conv_resp1.sync_seq` -> zero update, zero infinite echo!
    let seq_at_convergence: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&item1.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    let (conv_resp2, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-a".to_owned(),
            since_seq: conv_resp1.sync_seq,
            entries: vec![SyncEntryRecord {
                id: item1.id.clone(),
                kind: EntryKind::Article,
                title: "Incremental Target".to_owned(),
                creators: Vec::new(),
                url: Some(url1.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: echoed_union.metadata.clone(),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: t2_hlc.to_owned(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        conv_resp2.entries.iter().all(|e| e.id != item1.id),
        "converged [A, B] re-sync must not echo back infinitely"
    );
    let seq_after_noop: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&item1.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(seq_after_noop, seq_at_convergence, "converged sync must not advance sync_seq");

    // 3. Tombstone suppression for a pure reader item whose only metadata is `{"found_in": [...]}`.
    let dead_url = Url::parse("https://example.com/deleted-found-in-only").unwrap();
    let (dead_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &dead_url,
            title: "Deleted Found-In Article",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&src_b),
        })
        .await
        .unwrap();
    assert!(db.items().delete(&dead_item.id).await.unwrap());
    assert!(db.catalog().get_entry(&dead_item.id).await.unwrap().is_none());

    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-stale-fi".to_owned(),
            entries: vec![SyncEntryRecord {
                id: dead_item.id.clone(),
                kind: EntryKind::Article,
                title: "Deleted Found-In Article".to_owned(),
                creators: Vec::new(),
                url: Some(dead_url.as_str().to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(serde_json::json!({
                    "found_in": [{
                        "entry_id": "origin-b",
                        "title": "Origin B",
                        "url": "https://origin.example.com/b",
                        "saved_at": "2026-12-28T12:00:00Z"
                    }]
                })),
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: None,
                updated_at: None,
                hlc: "000000000000001-0000-peer-stale-fi".to_owned(),
                content: Some(SyncEntryContent {
                    content_type: ContentType::Article,
                    content_html: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                }),
                state: Some(SyncEntryState {
                    inbox_state: InboxState::None,
                    read_at: None,
                    progress: 0.0,
                    interaction_updated_at: None,
                    hlc: "000000000000001-0000-peer-stale-fi".to_owned(),
                }),
                collection_spec: None,
                feed_source: None,
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        db.catalog().get_entry(&dead_item.id).await.unwrap().is_none(),
        "tombstoned pure reader item whose only metadata is found_in must stay suppressed"
    );

    // 4. `merge_entries` preserves unioned `found_in` from `dup` into `canon`.
    let canon_url = Url::parse("https://example.com/merge-fi-canon").unwrap();
    let dup_url = Url::parse("https://example.com/merge-fi-dup").unwrap();
    let (canon_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &canon_url,
            title: "Canon Entry",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&FoundInSource {
                entry_id: Some("src-canon".to_owned()),
                title: "Canon Referrer".to_owned(),
                url: Some("https://ref.example.com/canon".to_owned()),
                source_name: None,
                saved_at: Some("2026-12-28T14:00:00Z".to_owned()),
            }),
        })
        .await
        .unwrap();
    let (dup_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &dup_url,
            title: "Dup Entry",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&FoundInSource {
                entry_id: Some("src-dup".to_owned()),
                title: "Dup Referrer".to_owned(),
                url: Some("https://ref.example.com/dup".to_owned()),
                source_name: Some("Dup Blog".to_owned()),
                saved_at: Some("2026-12-28T13:00:00Z".to_owned()),
            }),
        })
        .await
        .unwrap();

    db.catalog().merge_entries(&dup_item.id, &canon_item.id).await.unwrap();
    let merged_canon = db.catalog().get_entry(&canon_item.id).await.unwrap().unwrap();
    let merged_fi = extract_found_in_from_value(Some(&merged_canon.metadata));
    assert_eq!(merged_fi.len(), 2, "merge_entries must union found_in from dup into canon");
    assert_eq!(merged_fi[0].entry_id.as_deref(), Some("src-dup"));
    assert_eq!(merged_fi[0].source_name.as_deref(), Some("Dup Blog"));
    assert_eq!(merged_fi[1].entry_id.as_deref(), Some("src-canon"));
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_feed_type_reclassification_and_created_at_convergence() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://converge.example.com/feed.xml").unwrap();
    let feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &feed_url,
            crate::db::CreateFeedParams {
                title: Some("Converge Show"),
                poll_interval: 30,
                fetch_full_content: Some(true),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(feed.fetch_full_content);

    // Seed an audio-enclosure RSS article in the feed
    let ep_url = Url::parse("https://converge.example.com/ep1").unwrap();
    let inserted = db
        .feeds()
        .record_poll_batch(
            &feed.id,
            &PollBatch {
                title: Some("Converge Show".to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![crate::db::PollItemCandidate {
                    title: "Episode 1".to_owned(),
                    url: ep_url,
                    guid: Some("conv-ep-1".to_owned()),
                    creators: vec![],
                    published_at: None,
                    summary: "Summary".to_owned(),
                    content_html: Some("<p>Notes</p>".to_owned()),
                    thumbnail_url: None,
                    audio_url: Some("https://cdn.converge.example.com/ep1.mp3".to_owned()),
                    video_url: None,
                    duration: Some(1200),
                    podcast_meta: None,
                    content_type: ContentType::Article,
                    has_shared_url: false,
                }],
            },
        )
        .await
        .unwrap();
    let ep_id = inserted[0].0.clone();
    assert_eq!(db.items().get(&ep_id).await.unwrap().unwrap().entry_kind, EntryKind::Article);
    assert_eq!(db.items().get(&ep_id).await.unwrap().unwrap().content_type, ContentType::Article);

    let t_jan_01 = UtcDateTime::from_ymd_hms(2026, 1, 1, 10, 0, 0).unwrap();
    let t_jan_05 = UtcDateTime::from_ymd_hms(2026, 1, 5, 10, 0, 0).unwrap();
    let t_jan_10 = UtcDateTime::from_ymd_hms(2026, 1, 10, 10, 0, 0).unwrap();
    let hlc_t1 = "001794000000000-0001-server".to_owned();
    let hlc_t2 = "001795000000000-0001-phone".to_owned();
    let hlc_t3 = "001796000000000-0001-tablet".to_owned();

    sqlx::query("UPDATE entries SET created_at = ?, hlc = ? WHERE id = ?")
        .bind(t_jan_05)
        .bind(&hlc_t2)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET hlc = ? WHERE collection_id = ?")
        .bind(&hlc_t2)
        .bind(&feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    // 1. Incoming feed sync with EARLIER `created_at` (Jan 1 < Jan 5) and OLDER HLC (t1 < t2)
    //    must STILL converge `entries.created_at` backward to Jan 1 and advance sync_seq for peers!
    let cursor_before_converge: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-older".to_owned(),
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Publication,
                title: "Converge Show".to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(t_jan_01),
                updated_at: Some(t_jan_05),
                hlc: hlc_t1.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Rss,
                    feed_title: Some("Converge Show".to_owned()),
                    fetch_full_content: true,
                    hlc: hlc_t1,
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().created_at, t_jan_01);
    let (delta_after, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-observer".to_owned(),
            since_seq: cursor_before_converge,
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        delta_after.entries.iter().any(|e| e.id == feed.id && e.created_at == Some(t_jan_01)),
        "other peers must pull converged earlier created_at in delta sync"
    );

    // 2. Incoming newer HLC toggling RSS -> Podcast (even with `fetch_full_content: true` and
    //    LATER `created_at: Jan 10`) must:
    //    - clear `fetch_full_content = false`
    //    - immediately reclassify existing audio item to `PodcastEpisode` / `ContentType::Audio`
    //    - NEVER move `created_at` forward from Jan 1 to Jan 10!
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-tablet".to_owned(),
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Podcast,
                title: "Converge Show".to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                merged_into_id: None,
                created_at: Some(t_jan_10),
                updated_at: Some(t_jan_10),
                hlc: hlc_t3.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Podcast,
                    feed_title: Some("Converge Show".to_owned()),
                    fetch_full_content: true,
                    hlc: hlc_t3,
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let updated_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(updated_feed.feed_type, FeedType::Podcast);
    assert!(!updated_feed.fetch_full_content, "non-RSS feed must clear fetch_full_content");
    assert_eq!(updated_feed.created_at, t_jan_01, "created_at must never move forward");
    let promoted_ep = db.items().get(&ep_id).await.unwrap().unwrap();
    assert_eq!(promoted_ep.entry_kind, EntryKind::PodcastEpisode);
    assert_eq!(promoted_ep.content_type, ContentType::Audio);

    // 3. Toggling Podcast -> RSS via peer sync immediately demotes the episode back to Article!
    let hlc_t4 = "001797000000000-0001-tablet".to_owned();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-tablet".to_owned(),
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Publication,
                title: "Converge Show".to_owned(),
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
                updated_at: Some(t_jan_10),
                hlc: hlc_t4.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Rss,
                    feed_title: Some("Converge Show".to_owned()),
                    fetch_full_content: false,
                    hlc: hlc_t4,
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let demoted_ep = db.items().get(&ep_id).await.unwrap().unwrap();
    assert_eq!(demoted_ep.entry_kind, EntryKind::Article);
    assert_eq!(demoted_ep.content_type, ContentType::Article);
    assert_eq!(db.feeds().get(&feed.id).await.unwrap().unwrap().created_at, t_jan_01);

    // 4. Legacy SQLite `YYYY-MM-DD HH:MM:SS[.fff]` and offset/subsecond `created_at` timestamps
    //    must NEVER be overwritten forward by newer incoming timestamps!
    for legacy_raw in
        ["2025-01-01 00:00:00", "2025-01-01 00:00:00.500", "2025-01-01T02:00:00.123+02:00"]
    {
        let expected_legacy = UtcDateTime::parse_sqlite_or_rfc3339(legacy_raw).unwrap();
        sqlx::query("UPDATE entries SET created_at = ? WHERE id = ?")
            .bind(legacy_raw)
            .bind(&feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        let hlc_legacy = format!("00179800000000{}-0001-tablet", legacy_raw.len() % 10);
        db.sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-tablet".to_owned(),
                entries: vec![SyncEntryRecord {
                    id: feed.id.clone(),
                    kind: EntryKind::Publication,
                    title: "Converge Show".to_owned(),
                    creators: Vec::new(),
                    url: None,
                    published_at: None,
                    release_year: None,
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: Some(t_jan_10),
                    updated_at: Some(t_jan_10),
                    hlc: hlc_legacy.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_string(),
                        source_type: FeedType::Rss,
                        feed_title: Some("Converge Show".to_owned()),
                        fetch_full_content: false,
                        hlc: hlc_legacy,
                        ..SyncFeedSource::default()
                    }),
                }],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();
        assert_eq!(
            db.feeds().get(&feed.id).await.unwrap().unwrap().created_at,
            expected_legacy,
            "legacy timestamp {legacy_raw:?} must not be overwritten forward to {t_jan_10}"
        );
    }

    // 5. `omit_unchanged_echo: true` MUST still emit reclassified items back to the requesting peer!
    let cursor_before_echo: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let hlc_t5 = "001799000000000-0001-phone".to_owned();
    let (echo_resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-phone".to_owned(),
            since_seq: cursor_before_echo,
            omit_unchanged_echo: true,
            entries: vec![SyncEntryRecord {
                id: feed.id.clone(),
                kind: EntryKind::Podcast,
                title: "Converge Show".to_owned(),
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
                updated_at: Some(t_jan_10),
                hlc: hlc_t5.clone(),
                content: None,
                state: None,
                collection_spec: None,
                feed_source: Some(SyncFeedSource {
                    feed_url: feed_url.to_string(),
                    source_type: FeedType::Podcast,
                    feed_title: Some("Converge Show".to_owned()),
                    fetch_full_content: false,
                    hlc: hlc_t5,
                    ..SyncFeedSource::default()
                }),
            }],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        echo_resp.entries.iter().any(|e| e.id == ep_id && e.kind == EntryKind::PodcastEpisode),
        "omit_unchanged_echo must still return server-reclassified member item: {:?}",
        echo_resp.entries.iter().map(|e| (&e.id, e.kind)).collect::<Vec<_>>()
    );

    // 6. Same-batch `{feed_type Podcast -> Rss + explicit item update}` preserves the explicit
    //    item payload (including audio_url clearing) at the same HLC without HLC collision!
    let hlc_t6 = "001800000000000-0001-phone".to_owned();
    db.sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-phone".to_owned(),
            entries: vec![
                SyncEntryRecord {
                    id: feed.id.clone(),
                    kind: EntryKind::Publication,
                    title: "Converge Show".to_owned(),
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
                    updated_at: Some(t_jan_10),
                    hlc: hlc_t6.clone(),
                    content: None,
                    state: None,
                    collection_spec: None,
                    feed_source: Some(SyncFeedSource {
                        feed_url: feed_url.to_string(),
                        source_type: FeedType::Rss,
                        feed_title: Some("Converge Show".to_owned()),
                        fetch_full_content: false,
                        hlc: hlc_t6.clone(),
                        ..SyncFeedSource::default()
                    }),
                },
                SyncEntryRecord {
                    id: ep_id.clone(),
                    kind: EntryKind::Article,
                    title: "Episode 1".to_owned(),
                    creators: Vec::new(),
                    url: Some("https://converge.example.com/ep1".to_owned()),
                    published_at: None,
                    release_year: None,
                    summary: Some("Updated notes".to_owned()),
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    merged_into_id: None,
                    created_at: None,
                    updated_at: Some(t_jan_10),
                    hlc: hlc_t6,
                    content: Some(SyncEntryContent {
                        content_type: ContentType::Article,
                        content_html: Some("<p>Updated notes</p>".to_owned()),
                        audio_url: None,
                        video_url: None,
                        duration: None,
                    }),
                    state: None,
                    collection_spec: None,
                    feed_source: None,
                },
            ],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let explicit_ep = db.items().get(&ep_id).await.unwrap().unwrap();
    assert_eq!(explicit_ep.entry_kind, EntryKind::Article);
    assert_eq!(explicit_ep.content_type, ContentType::Article);
    assert!(
        explicit_ep.audio_url.is_none(),
        "same-batch explicit item update clearing audio_url must not be clobbered by deferred reclassification"
    );
}

#[tokio::test]
async fn test_peer_sync_user_edited_feed_settings_converges_without_echo_and_protects_antennapod_reimport()
 {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://sync-protected.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Podcast, &feed_url, Some("Sync Pod"), None).await.unwrap();

    // Server edits custom_playback_speed -> stamps user_edited_feed_settings: ["custom_playback_speed"]
    let speed_patch = roche_core::domain::PodcastFeedSettingsPatch {
        custom_playback_speed: Some(Some(1.75)),
        ..Default::default()
    };
    db.feeds()
        .update_with_options(
            &feed.id,
            UpdateFeedParams { podcast_settings: Some(&speed_patch), ..Default::default() },
        )
        .await
        .unwrap();

    let now = crate::util::clock::now_utc();
    let newer_hlc =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(10), "peer-b").encode();

    // Peer B concurrently edited skip_intro_secs (higher HLC, only knows ["skip_intro_secs"])
    let mut incoming_entry = make_feed_sync_entry(
        &feed.id,
        feed_url.as_str(),
        FeedType::Podcast,
        Some("Sync Pod"),
        None,
        true,
        None,
        None,
        &newer_hlc,
    );
    incoming_entry.metadata = Some(serde_json::json!({
        "user_edited_feed_settings": ["skip_intro_secs", "unknown_ignored_field", "skip_intro_secs"]
    }));
    if let Some(ref mut fs) = incoming_entry.feed_source {
        fs.skip_intro_secs = Some(0);
        fs.custom_playback_speed = Some(1.75);
    }

    let (resp1, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: 0,
            client_hlc: Some(newer_hlc.clone()),
            entries: vec![incoming_entry],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    // Server's entry metadata must now hold the sorted, sanitized union of BOTH peers' edits,
    // AND resp1 must echo that converged union back to Peer B.
    let raw_meta: String = sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
        .bind(&feed.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    let protected = roche_core::crdt::extract_user_edited_feed_settings(&raw_meta);
    assert_eq!(protected, vec!["custom_playback_speed", "skip_intro_secs"]);
    let resp1_feed = resp1
        .entries
        .iter()
        .find(|e| e.id == feed.id)
        .expect("resp1 must carry converged union back to Peer B");
    let resp1_meta =
        serde_json::to_string(resp1_feed.metadata.as_ref().expect("feed metadata")).unwrap();
    assert_eq!(
        roche_core::crdt::extract_user_edited_feed_settings(&resp1_meta),
        vec!["custom_playback_speed", "skip_intro_secs"]
    );

    // 1. Same-HLC echo must NOT advance sync_clock and must NOT re-emit entries.
    let seq_before_echo: i64 =
        sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
            .fetch_one(db.pool())
            .await
            .unwrap();
    let make_full_converged = |hlc: &str, protected_fields: &[&str]| {
        let mut entry = make_feed_sync_entry(
            &feed.id,
            feed_url.as_str(),
            FeedType::Podcast,
            Some("Sync Pod"),
            None,
            true,
            None,
            None,
            hlc,
        );
        entry.metadata = Some(serde_json::json!({
            "user_edited_feed_settings": protected_fields
        }));
        if let Some(ref mut fs) = entry.feed_source {
            fs.show_in_inbox = Some(true);
            fs.auto_download_episodes = Some(false);
            fs.custom_playback_speed = Some(1.75);
            fs.skip_intro_secs = Some(0);
            fs.skip_ending_secs = Some(0);
            fs.volume_boost = Some("default".to_owned());
            fs.new_episodes_action = Some(roche_core::domain::NewEpisodesAction::Inbox);
            fs.include_filter = Some(String::new());
            fs.exclude_filter = Some(String::new());
        }
        entry
    };

    let (resp_same, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: resp1.sync_seq,
            client_hlc: Some(newer_hlc.clone()),
            entries: vec![make_full_converged(
                &newer_hlc,
                &["custom_playback_speed", "skip_intro_secs"],
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let seq_after_same: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(seq_after_same, seq_before_echo, "same-HLC echo must not advance sync_clock");
    assert!(resp_same.entries.is_empty());

    // 2. Strictly newer clean HLC with converged union exercises is_clean_echo /
    //    feed_echo_fields_match -> accepted for other peers, NOT echoed back to sender!
    let even_newer_hlc =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(20), "peer-b").encode();
    let (resp_newer_clean, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: resp_same.sync_seq,
            omit_unchanged_echo: true,
            client_hlc: Some(even_newer_hlc.clone()),
            entries: vec![make_full_converged(
                &even_newer_hlc,
                &["custom_playback_speed", "skip_intro_secs"],
            )],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    assert!(
        resp_newer_clean.entries.is_empty(),
        "strictly newer clean converged echo must be suppressed"
    );

    // 3. Strictly newer HLC missing a protected field from the server union must NOT be treated
    //    as a clean echo — server must echo the converged union back even with omit_unchanged_echo!
    let stale_subset_hlc =
        HlcTimestamp::from_datetime(now + SignedDuration::from_secs(30), "peer-b").encode();
    let (resp_subset, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: resp_newer_clean.sync_seq,
            omit_unchanged_echo: true,
            client_hlc: Some(stale_subset_hlc.clone()),
            entries: vec![make_full_converged(&stale_subset_hlc, &["skip_intro_secs"])],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let echoed_feed = resp_subset
        .entries
        .iter()
        .find(|e| e.id == feed.id)
        .expect("subset metadata push must echo converged union back");
    let echoed_meta =
        serde_json::to_string(echoed_feed.metadata.as_ref().expect("echoed metadata")).unwrap();
    assert_eq!(
        roche_core::crdt::extract_user_edited_feed_settings(&echoed_meta),
        vec!["custom_playback_speed", "skip_intro_secs"]
    );

    // Now import an AntennaPod backup containing non-default speed=1.25 and skip_intro=45 ->
    // NEITHER protected field may be overwritten (while non-protected skip_ending=30 CAN be backfilled)!
    let tmp = tempfile::NamedTempFile::new().unwrap();
    {
        let opts =
            sqlx::sqlite::SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::query(
            "CREATE TABLE Feeds (
                id INTEGER PRIMARY KEY, title TEXT, download_url TEXT,
                feed_playback_speed REAL, feed_skip_intro INTEGER, feed_skip_ending INTEGER,
                keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0
            )",
        )
        .execute(&pool)
        .await
        .unwrap();
        sqlx::query("CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, feed INTEGER, title TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("INSERT INTO Feeds VALUES (1, 'Sync Pod', ?, 1.25, 45, 30, 1, 0)")
            .bind(feed_url.as_str())
            .execute(&pool)
            .await
            .unwrap();
        pool.close().await;
    }

    let report =
        crate::import_antennapod::import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    assert_eq!(report.feeds_matched, 1);
    assert_eq!(report.feeds_updated, 1);
    let after = db.feeds().get(&feed.id).await.unwrap().unwrap();
    assert_eq!(after.podcast_settings.custom_playback_speed, Some(1.75));
    assert_eq!(after.podcast_settings.skip_intro_secs, 0);
    assert_eq!(after.podcast_settings.skip_ending_secs, 30);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_peer_sync_antennapod_fallback_guid_upgrade_and_no_resurrection() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed_url = Url::parse("https://fb-sync.example.com/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Podcast, &feed_url, Some("FB Pod"), None).await.unwrap();

    // Seed E1 with a real RSS <guid> and E2 via AntennaPod without a GUID (ap-fallback:).
    let rss = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"><channel><title>FB Pod</title><link>https://fb-sync.example.com/</link>
      <item>
        <title>Ep Real</title>
        <guid isPermaLink="false">real-guid-1</guid>
        <link>https://fb-sync.example.com/ep1</link>
        <enclosure url="https://cdn.fb-sync.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
      </item>
    </channel></rss>"#;
    let batch = crate::ingest::FeedIngester::parse_feed_content_for_url(
        FeedType::Podcast,
        rss,
        Some(&feed.url),
        false,
    )
    .unwrap();
    let ep1_id = db.feeds().record_poll_batch(&feed.id, &batch).await.unwrap()[0].0.clone();

    let tmp = tempfile::NamedTempFile::new().unwrap();
    {
        let opts =
            sqlx::sqlite::SqliteConnectOptions::new().filename(tmp.path()).create_if_missing(true);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::query("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, link TEXT, description TEXT, media INTEGER, feed INTEGER, item_identifier TEXT)")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("INSERT INTO Feeds VALUES (1, 'FB Pod', ?, 1, 0)")
            .bind(feed_url.as_str())
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("INSERT INTO FeedItems VALUES (1, 'Ep Fallback', 1700000000000, -1, 'https://fb-sync.example.com/ep2', '<p>2</p>', NULL, 1, NULL)")
            .execute(&pool)
            .await
            .unwrap();
        pool.close().await;
    }
    crate::import_antennapod::import_antennapod_db(&db, tmp.path(), false).await.unwrap();
    let items = db.items().list(None, Some(&feed.id), None).await.unwrap();
    let ep2 = items.iter().find(|i| i.title == "Ep Fallback").unwrap().clone();

    let now = crate::util::clock::now_utc();
    let hlc1 = HlcTimestamp::from_datetime(now + SignedDuration::from_secs(10), "peer-b").encode();
    let seq_before: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();

    // Direction 1: Peer pushes stale ap-fallback: onto E1 (which already owns real-guid-1) with
    // omit_unchanged_echo=true -> ap-fallback: MUST be rejected AND server must echo E1 back!
    let stale_ep1 = SyncEntryRecord {
        id: ep1_id.clone(),
        kind: EntryKind::PodcastEpisode,
        title: "Ep Real".to_owned(),
        creators: Vec::new(),
        url: Some("https://fb-sync.example.com/ep1".to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: vec![crate::db::EntryIdentifier {
            scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
            value: format!("{}:ap-fallback:0000111122223333", feed.id),
        }],
        merged_into_id: None,
        created_at: None,
        updated_at: Some(now + SignedDuration::from_secs(10)),
        hlc: hlc1.clone(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    };

    // Direction 2: Peer pushes real-guid-2 onto E2 (which currently owns ap-fallback:) ->
    // real-guid-2 MUST replace & prune ap-fallback: in DB and Pass1bCache!
    let upgraded_ep2 = SyncEntryRecord {
        id: ep2.id.clone(),
        kind: EntryKind::PodcastEpisode,
        title: "Ep Fallback".to_owned(),
        creators: Vec::new(),
        url: Some("https://fb-sync.example.com/ep2".to_owned()),
        published_at: None,
        release_year: None,
        summary: None,
        thumbnail_url: None,
        metadata: None,
        identifiers: vec![crate::db::EntryIdentifier {
            scheme: roche_core::identity::SCHEME_FEED_GUID.to_owned(),
            value: format!("{}:real-guid-2", feed.id),
        }],
        merged_into_id: None,
        created_at: None,
        updated_at: Some(now + SignedDuration::from_secs(10)),
        hlc: hlc1.clone(),
        content: None,
        state: None,
        collection_spec: None,
        feed_source: None,
    };

    let (resp, _) = db
        .sync()
        .merge_peer_state(&PeerSyncRequest {
            peer_id: "peer-b".to_owned(),
            since_seq: seq_before,
            omit_unchanged_echo: true,
            client_hlc: Some(hlc1),
            entries: vec![stale_ep1, upgraded_ep2],
            ..PeerSyncRequest::default()
        })
        .await
        .unwrap();

    let ep1_guids: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&ep1_id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(ep1_guids, vec![format!("{}:real-guid-1", feed.id)]);
    assert!(
        resp.entries.iter().any(|e| e.id == ep1_id),
        "rejected stale ap-fallback: push must echo clean real GUID back"
    );

    let ep2_guids: Vec<String> = sqlx::query_scalar(
        "SELECT value FROM entry_identifiers WHERE entry_id = ? AND scheme = 'feed_guid'",
    )
    .bind(&ep2.id)
    .fetch_all(db.pool())
    .await
    .unwrap();
    assert_eq!(ep2_guids, vec![format!("{}:real-guid-2", feed.id)]);
}
