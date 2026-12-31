use std::{collections::HashMap, sync::Arc, time::Duration};

use url::Url;

use super::{backfill::MAX_YOUTUBE_CONTINUATION_BYTES, *};
use crate::{config::Config, content::HttpFetchError, db::Db, ingest::FeedFetcher};

struct MapFeedFetcher(HashMap<String, String>);

impl FeedFetcher for MapFeedFetcher {
    fn fetch_feed(
        &self,
        url: &Url,
    ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
        let res = self
            .0
            .get(url.as_str())
            .cloned()
            .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
        std::future::ready(res)
    }
}

#[tokio::test]
async fn test_discover_feed_url_does_not_bypass_or_misclassify_spoofed_youtube_url() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let spoofed_page = "https://evil.example/page?q=youtube.com/feeds/videos.xml";
    let spoofed_cand = "https://evil.example/feed?q=youtube.com/feeds/videos.xml";
    let plain_html =
        "<!DOCTYPE html><html><head><title>Not a feed</title></head><body>Hi</body></html>";
    let html_with_spoofed_rss = format!(
        "<!DOCTYPE html><html><head><link rel=\"alternate\" type=\"application/rss+xml\" href=\"{spoofed_cand}\"></head><body>Hi</body></html>"
    );
    let valid_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel><title>Evil Blog</title><link>https://evil.example/</link>
        <item><title>Post</title><link>https://evil.example/post</link></item></channel></rss>"#;

    // Case 1: Initial URL containing "youtube.com/feeds/videos.xml" in query must NOT bypass discovery
    let fetcher_plain =
        MapFeedFetcher(HashMap::from([(spoofed_page.to_owned(), plain_html.to_owned())]));
    let svc_plain = RocheService::new(db.clone(), fetcher_plain, Config::default());
    let err = svc_plain
        .feeds()
        .discover_feed_url_if_needed(FeedType::Rss, Url::parse(spoofed_page).unwrap(), true)
        .await
        .unwrap_err();
    assert!(matches!(err, AppError::BadRequest(_)));

    // Case 2: Discovered candidate containing "youtube.com/feeds/videos.xml" in query must NOT
    // be misclassified as FeedType::Youtube; it is parsed as normal RSS instead.
    let fetcher_rss = MapFeedFetcher(HashMap::from([
        (spoofed_page.to_owned(), html_with_spoofed_rss),
        (spoofed_cand.to_owned(), valid_rss.to_owned()),
    ]));
    let svc_rss = RocheService::new(db, fetcher_rss, Config::default());
    let discovered = svc_rss
        .feeds()
        .discover_feed_url_if_needed(FeedType::Rss, Url::parse(spoofed_page).unwrap(), true)
        .await
        .unwrap();
    assert_eq!(discovered.feed_type, FeedType::Rss);
    assert_eq!(discovered.feed_url.as_str(), spoofed_cand);
}

#[tokio::test]
async fn test_youtube_channel_discovery_create_update_metadata_and_no_raw_html_fallback() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let handle_url = "https://www.youtube.com/@3Blue1Brown";
    let video_url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
    let broken_handle_url = "https://www.youtube.com/@nonexistent_chan";
    let handle_html = r#"<!DOCTYPE html><html><head>
        <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/3b1b=s900">
        <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
    </head><body></body></html>"#;
    let video_html = r#"<!DOCTYPE html><html><head>
        <script>var ytInitialPlayerResponse = {"videoDetails":{"channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
    </head><body></body></html>"#;

    let fetcher = MapFeedFetcher(HashMap::from([
        (handle_url.to_owned(), handle_html.to_owned()),
        (video_url.to_owned(), video_html.to_owned()),
    ]));
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Bare @handle discovery succeeds, stores canonical feed URL, channel URL, youtube identifier, avatar, and include_shorts
    let source = FeedService::parse_source("@3Blue1Brown").unwrap();
    let created = svc
        .feeds()
        .create(
            source,
            CreateFeedInput {
                title: Some("3Blue1Brown"),
                include_shorts: Some(true),
                ..CreateFeedInput::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(created.feed_type, FeedType::Youtube);
    assert_eq!(
        created.url.as_str(),
        "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
    );
    assert_eq!(
        created.thumbnail_url.as_deref(),
        Some("https://yt3.googleusercontent.com/ytc/3b1b=s900")
    );
    assert!(created.include_shorts);

    let entry_detail = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
    assert_eq!(
        entry_detail.entry.url.as_deref(),
        Some("https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw")
    );
    assert_eq!(
        entry_detail.entry.thumbnail_url.as_deref(),
        Some("https://yt3.googleusercontent.com/ytc/3b1b=s900")
    );
    assert_eq!(entry_detail.entry.identifier("youtube"), Some("UCYO_jab_esuFRV4b17AJtAw"));

    // 2. Updating a YouTube feed URL with a video link resolves to the video's channel feed
    //    and clears the previous channel's stale avatar when the new target has none.
    let updated = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput {
                url: Some("https://youtu.be/dQw4w9WgXcQ".to_owned()),
                include_shorts: Some(false),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap();
    assert_eq!(
        updated.url.as_str(),
        "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw"
    );
    assert_eq!(updated.thumbnail_url, None);
    assert!(!updated.include_shorts);
    let updated_detail = db.catalog().get_entry_detail(&created.id).await.unwrap().unwrap();
    assert_eq!(updated_detail.entry.thumbnail_url, None);
    assert_eq!(
        updated_detail.entry.url.as_deref(),
        Some("https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw")
    );
    assert_eq!(updated_detail.entry.identifier("youtube"), Some("UCuAXFkgsw1L7xaCfnd5JJOw"));

    // 3. Discovery failure on a YouTube handle page MUST return BadRequest, never store raw HTML page URL
    let broken_source = FeedService::parse_source(broken_handle_url).unwrap();
    let err = svc
        .feeds()
        .create(
            broken_source,
            CreateFeedInput { feed_type: Some(FeedType::Youtube), ..CreateFeedInput::default() },
        )
        .await
        .unwrap_err();
    assert!(matches!(err, AppError::BadRequest(_)));
    assert_eq!(db.feeds().list().await.unwrap().len(), 1);
}

#[tokio::test]
async fn test_youtube_fetch_html_err_skips_fetch_feed_and_canonicalizes_mobile_shorts_live() {
    use std::sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering},
    };

    struct RecordingHtmlFetcher {
        html_urls: Arc<Mutex<Vec<String>>>,
        feed_calls: Arc<AtomicUsize>,
        fail_html: bool,
    }

    impl FeedFetcher for RecordingHtmlFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            self.feed_calls.fetch_add(1, Ordering::SeqCst);
            std::future::ready(Ok(String::new()))
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            self.html_urls.lock().unwrap().push(url.as_str().to_owned());
            if self.fail_html {
                std::future::ready(Err(anyhow::anyhow!("upstream 404")))
            } else {
                std::future::ready(Ok(Some(
                    r#"<html><head><script>var p={"videoDetails":{"channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script></head></html>"#
                        .to_owned(),
                )))
            }
        }
    }

    let db = Db::connect("sqlite::memory:").await.unwrap();

    // 1. fetch_html returning Err must NOT fall back to fetch_feed
    let err_feed_calls = Arc::new(AtomicUsize::new(0));
    let err_html_urls = Arc::new(Mutex::new(Vec::new()));
    let svc_err = RocheService::new(
        db.clone(),
        RecordingHtmlFetcher {
            html_urls: Arc::clone(&err_html_urls),
            feed_calls: Arc::clone(&err_feed_calls),
            fail_html: true,
        },
        Config::default(),
    );
    let res = svc_err
        .feeds()
        .fetch_youtube_page_html(&Url::parse("https://www.youtube.com/@missing").unwrap())
        .await;
    assert!(res.is_none());
    assert_eq!(err_feed_calls.load(Ordering::SeqCst), 0);

    // 2. Mobile, Shorts, and Live watch URLs canonicalize to www.youtube.com/watch?v=... first
    for raw in [
        "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://www.youtube.com/shorts/dQw4w9WgXcQ",
        "https://www.youtube.com/live/dQw4w9WgXcQ",
    ] {
        let html_urls = Arc::new(Mutex::new(Vec::new()));
        let feed_calls = Arc::new(AtomicUsize::new(0));
        let svc = RocheService::new(
            db.clone(),
            RecordingHtmlFetcher {
                html_urls: Arc::clone(&html_urls),
                feed_calls: Arc::clone(&feed_calls),
                fail_html: false,
            },
            Config::default(),
        );
        let fetched = svc.feeds().fetch_youtube_page_html(&Url::parse(raw).unwrap()).await;
        assert!(fetched.is_some(), "expected fetch for {raw}");
        assert_eq!(
            html_urls.lock().unwrap().as_slice(),
            &["https://www.youtube.com/watch?v=dQw4w9WgXcQ".to_owned()],
            "expected canonical watch URL first for {raw}"
        );
        assert_eq!(feed_calls.load(Ordering::SeqCst), 0);
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_youtube_backfill_preserves_atom_state_skips_known_pages_and_handles_playlists() {
    use std::sync::{Arc, Mutex};

    use roche_core::UtcDateTime;

    use crate::db::{InboxState, ItemFilter, ItemStatusFilter, PollBatch, PollItemCandidate};

    struct BackfillMockFetcher {
        html_pages: HashMap<String, String>,
        post_responses: HashMap<String, String>,
        posted_bodies: Arc<Mutex<Vec<(String, String)>>>,
    }

    impl FeedFetcher for BackfillMockFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let res = self
                .html_pages
                .get(url.as_str())
                .cloned()
                .map(Some)
                .ok_or_else(|| anyhow::anyhow!("unexpected html url: {url}"));
            std::future::ready(res)
        }

        fn post_json(
            &self,
            url: &Url,
            json_body: &str,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            self.posted_bodies
                .lock()
                .unwrap()
                .push((url.as_str().to_owned(), json_body.to_owned()));
            let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
            let token = parsed["continuation"].as_str().unwrap_or_default();
            let res = self
                .post_responses
                .get(token)
                .cloned()
                .map(Some)
                .ok_or_else(|| anyhow::anyhow!("unexpected continuation token: {token}"));
            std::future::ready(res)
        }
    }

    let channel_id = "UCYO_jab_esuFRV4b17AJtAw";
    let playlist_id = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab";
    let channel_browse_url = format!("https://www.youtube.com/channel/{channel_id}/videos");
    let playlist_browse_url = format!("https://www.youtube.com/playlist?list={playlist_id}");

    let channel_page_1 = r#"<!DOCTYPE html><html><head><script>
        ytcfg.set({"INNERTUBE_API_KEY":"AIzaTestBackfillKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
    </script></head><body><script>
        var ytInitialData = {
          "metadata": { "channelMetadataRenderer": { "title": "3Blue1Brown" } },
          "contents": {
            "twoColumnBrowseResultsRenderer": {
              "tabs": [{
                "tabRenderer": {
                  "selected": true,
                  "content": {
                    "richGridRenderer": {
                      "contents": [
                        { "richItemRenderer": { "content": {
                          "lockupViewModel": {
                            "contentId": "existingVid1",
                            "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                            "metadata": { "lockupMetadataViewModel": {
                              "title": { "content": "Existing Video Title" },
                              "metadata": { "contentMetadataViewModel": {
                                "metadataRows": [{ "metadataParts": [
                                  { "text": { "content": "500K views" } },
                                  { "text": { "content": "2 weeks ago" } }
                                ] }]
                              } }
                            } },
                            "contentImage": { "thumbnailViewModel": {
                              "image": { "sources": [{ "url": "https://i.ytimg.com/vi/existingVid1/hqdefault.jpg" }] },
                              "overlays": [{ "thumbnailBottomOverlayViewModel": {
                                "badges": [{ "thumbnailBadgeViewModel": { "text": "12:34" } }]
                              } }]
                            } }
                          }
                        } } },
                        { "richItemRenderer": { "content": {
                          "lockupViewModel": {
                            "contentId": "shortClip001",
                            "contentType": "LOCKUP_CONTENT_TYPE_SHORT",
                            "metadata": { "lockupMetadataViewModel": {
                              "title": { "content": "A Filtered Short" }
                            } }
                          }
                        } } },
                        { "continuationItemRenderer": { "continuationEndpoint": {
                          "continuationCommand": { "token": "CONT_PAGE_2" }
                        } } }
                      ]
                    }
                  }
                }
              }]
            }
          }
        };
    </script></body></html>"#;

    let channel_page_2 = r#"{
      "onResponseReceivedActions": [{
        "appendContinuationItemsAction": {
          "continuationItems": [
            { "richItemRenderer": { "content": {
              "lockupViewModel": {
                "contentId": "olderVid0002",
                "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                "metadata": { "lockupMetadataViewModel": {
                  "title": { "content": "Older Lecture 2" },
                  "metadata": { "contentMetadataViewModel": {
                    "metadataRows": [{ "metadataParts": [
                      { "text": { "content": "1M views" } },
                      { "text": { "content": "3 months ago" } }
                    ] }]
                  } }
                } },
                "contentImage": { "thumbnailViewModel": {
                  "image": { "sources": [{ "url": "https://i.ytimg.com/vi/olderVid0002/maxresdefault.jpg" }] },
                  "overlays": [{ "thumbnailBottomOverlayViewModel": {
                    "badges": [{ "thumbnailBadgeViewModel": { "text": "25:10" } }]
                  } }]
                } }
              }
            } } },
            { "continuationItemRenderer": { "continuationEndpoint": {
              "continuationCommand": { "token": "CONT_PAGE_3" }
            } } }
          ]
        }
      }]
    }"#;

    let channel_page_3 = r#"{
      "onResponseReceivedActions": [{
        "appendContinuationItemsAction": {
          "continuationItems": [
            { "richItemRenderer": { "content": {
              "videoRenderer": {
                "videoId": "oldestVid003",
                "title": { "simpleText": "Oldest Lecture 3" },
                "lengthText": { "simpleText": "1:00:05" },
                "publishedTimeText": { "simpleText": "2 years ago" }
              }
            } } }
          ]
        }
      }]
    }"#;

    let playlist_page_1 = r#"<html><head><script>
        ytcfg.set({"INNERTUBE_API_KEY":"AIzaPlaylistKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
    </script></head><body><script>
        var ytInitialData = {
          "metadata": { "playlistMetadataRenderer": { "title": "Linear Algebra Series" } },
          "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
            "selected": true,
            "content": { "sectionListRenderer": { "contents": [{ "itemSectionRenderer": {
              "contents": [{ "playlistVideoListRenderer": { "contents": [
                { "playlistVideoRenderer": {
                  "videoId": "existingVid1",
                  "title": { "runs": [{ "text": "Existing Video Title" }] },
                  "shortBylineText": { "runs": [{ "text": "3Blue1Brown" }] },
                  "lengthSeconds": "754"
                } },
                { "playlistVideoRenderer": {
                  "videoId": "playlistOnly1",
                  "title": { "runs": [{ "text": "Playlist Exclusive Video" }] },
                  "shortBylineText": { "runs": [{ "text": "Guest Creator" }] },
                  "lengthSeconds": "320"
                } }
              ] } }]
            } }] } }
          } }] } }
        };
    </script></body></html>"#;

    let posted_bodies = Arc::new(Mutex::new(Vec::new()));
    let fetcher = BackfillMockFetcher {
        html_pages: HashMap::from([
            (channel_browse_url, channel_page_1.to_owned()),
            (playlist_browse_url, playlist_page_1.to_owned()),
        ]),
        post_responses: HashMap::from([
            ("CONT_PAGE_2".to_owned(), channel_page_2.to_owned()),
            ("CONT_PAGE_3".to_owned(), channel_page_3.to_owned()),
        ]),
        posted_bodies: Arc::clone(&posted_bodies),
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // Create channel feed + seed existing Atom video (no duration yet, exact timestamp, dismissed + read_at)
    let channel_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"
            ))
            .unwrap(),
            Some("3Blue1Brown"),
            None,
        )
        .await
        .unwrap();
    let exact_atom_ts = UtcDateTime::from_ymd_hms(2026, 3, 28, 15, 42, 11).unwrap();
    let inserted_atom = db
        .feeds()
        .record_poll_batch(
            &channel_feed.id,
            &PollBatch {
                title: Some("3Blue1Brown".to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![PollItemCandidate {
                    title: "Existing Video Title".to_owned(),
                    url: Url::parse("https://www.youtube.com/watch?v=existingVid1").unwrap(),
                    guid: None,
                    creators: vec!["3Blue1Brown".to_owned()],
                    published_at: Some(exact_atom_ts),
                    summary: "Original Atom description".to_owned(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: crate::domain::ContentType::Video,
                    has_shared_url: false,
                }],
            },
        )
        .await
        .unwrap();
    let existing_item_id = inserted_atom[0].0.clone();
    svc.items().finish_reader_item(&existing_item_id, None).await.unwrap();
    let before_item = db.items().get(&existing_item_id).await.unwrap().unwrap();
    assert_eq!(before_item.inbox_state, InboxState::Dismissed);
    assert!(before_item.read_at.is_some());
    assert_eq!(before_item.duration, None);

    // 1. Backfill with skip_known_pages = true, max_pages = 3:
    //    Page 1 has only existingVid1 (+ filtered short), so it auto-advances to Page 2,
    //    inserts olderVid0002, and STOPS before Page 3!
    let res1 = svc
        .feeds()
        .backfill_youtube(
            &channel_feed.id,
            FeedBackfillOptions {
                max_pages: 3,
                skip_known_pages: true,
                archive_only: false,
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(res1.pages_fetched, 2);
    assert_eq!(res1.videos_seen, 3);
    assert_eq!(res1.inserted, 1);
    assert_eq!(res1.existing, 1);
    assert_eq!(res1.skipped_shorts, 1);
    assert_eq!(res1.continuation.as_deref(), Some("CONT_PAGE_3"));
    assert_eq!(res1.api_key.as_deref(), Some("AIzaTestBackfillKey"));
    assert!(res1.has_more);

    // Existing Atom video preserved exact published_at, inbox_state=dismissed, read_at, AND got duration backfilled!
    let after_item = db.items().get(&existing_item_id).await.unwrap().unwrap();
    assert_eq!(after_item.published_at, Some(exact_atom_ts));
    assert_eq!(after_item.inbox_state, InboxState::Dismissed);
    assert_eq!(after_item.read_at, before_item.read_at);
    assert_eq!(after_item.duration, Some(12 * 60 + 34));

    // 2. Continue to Page 3 with archive_only = true -> inserts oldestVid003 as Dismissed and ends history.
    let res2 = svc
        .feeds()
        .backfill_youtube(
            &channel_feed.id,
            FeedBackfillOptions {
                continuation: res1.continuation.clone(),
                api_key: res1.api_key.clone(),
                client_version: res1.client_version.clone(),
                oldest_published_at: res1.oldest_published_at,
                max_pages: 3,
                skip_known_pages: true,
                archive_only: true,
            },
        )
        .await
        .unwrap();
    assert_eq!(res2.pages_fetched, 1);
    assert_eq!(res2.inserted, 1);
    assert!(!res2.has_more);
    assert_eq!(res2.continuation, None);

    let all_channel_items = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(channel_feed.id.clone()),
            status: Some(ItemStatusFilter::All),
            per_page: Some(20),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(all_channel_items.items.len(), 3);
    let older2 =
        all_channel_items.items.iter().find(|i| i.url.as_str().ends_with("olderVid0002")).unwrap();
    assert_eq!(older2.inbox_state, InboxState::Unread);
    assert_eq!(older2.duration, Some(25 * 60 + 10));
    assert_eq!(older2.author.as_deref(), Some("3Blue1Brown"));

    let oldest3 =
        all_channel_items.items.iter().find(|i| i.url.as_str().ends_with("oldestVid003")).unwrap();
    assert_eq!(oldest3.inbox_state, InboxState::Dismissed);
    assert_eq!(oldest3.duration, Some(3_605));

    // 3. Playlist backfill attaches existingVid1 to playlist without altering its state and inserts playlistOnly1
    let playlist_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"
            ))
            .unwrap(),
            Some("Linear Algebra Series"),
            None,
        )
        .await
        .unwrap();
    let pl_res = svc
        .feeds()
        .backfill_youtube(&playlist_feed.id, FeedBackfillOptions::default())
        .await
        .unwrap();
    assert_eq!(pl_res.inserted, 1);
    assert_eq!(pl_res.linked, 1);
    assert_eq!(pl_res.existing, 0);
    assert!(!pl_res.has_more);

    let pl_items = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(playlist_feed.id.clone()),
            status: Some(ItemStatusFilter::All),
            per_page: Some(20),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(pl_items.items.len(), 2);
    let pl_only =
        pl_items.items.iter().find(|i| i.url.as_str().ends_with("playlistOnly1")).unwrap();
    assert_eq!(pl_only.author.as_deref(), Some("Guest Creator"));
    assert_eq!(pl_only.duration, Some(320));

    // 4. Reject non-YouTube feed and reject continuation without api_key
    let rss_feed = db
        .feeds()
        .create(FeedType::Rss, &Url::parse("https://example.com/rss.xml").unwrap(), None, None)
        .await
        .unwrap();
    let non_yt_err = svc
        .feeds()
        .backfill_youtube(&rss_feed.id, FeedBackfillOptions::default())
        .await
        .unwrap_err();
    assert!(matches!(non_yt_err, AppError::BadRequest(_)));

    let missing_key_err = svc
        .feeds()
        .backfill_youtube(
            &channel_feed.id,
            FeedBackfillOptions {
                continuation: Some("CONT_PAGE_2".to_owned()),
                api_key: None,
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(missing_key_err, AppError::BadRequest(_)));

    let bad_key_err = svc
        .feeds()
        .backfill_youtube(
            &channel_feed.id,
            FeedBackfillOptions {
                continuation: Some("CONT_PAGE_2".to_owned()),
                api_key: Some("bad&key=1".to_owned()),
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(bad_key_err, AppError::BadRequest(_)));
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_youtube_backfill_linked_skip_known_pages_channel_title_retention_and_token_cap() {
    use crate::db::{ItemFilter, ItemStatusFilter, PollBatch, PollItemCandidate};

    struct MultiPageFetcher {
        html_pages: HashMap<String, String>,
        post_responses: HashMap<String, String>,
    }

    impl FeedFetcher for MultiPageFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let res = self
                .html_pages
                .get(url.as_str())
                .cloned()
                .map(Some)
                .ok_or_else(|| anyhow::anyhow!("unexpected html url: {url}"));
            std::future::ready(res)
        }

        fn post_json(
            &self,
            _url: &Url,
            json_body: &str,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let parsed: serde_json::Value = serde_json::from_str(json_body).unwrap();
            let token = parsed["continuation"].as_str().unwrap_or_default();
            let res = self
                .post_responses
                .get(token)
                .cloned()
                .map(Some)
                .ok_or_else(|| anyhow::anyhow!("unexpected continuation token: {token}"));
            std::future::ready(res)
        }
    }

    let channel_id = "UCUntitledChan0000000001";
    let playlist_id = "PLCrossFeedLinkTest00001";
    let channel_browse_url = format!("https://www.youtube.com/channel/{channel_id}/videos");
    let playlist_browse_url = format!("https://www.youtube.com/playlist?list={playlist_id}");

    // Channel page 1 has only an already-known video; page 2 has an older video with no explicit author.
    // Because feed.title is None, page 2 must inherit "Resolved Channel Name" from page 1!
    let channel_page_1 = r#"<html><head><script>
        ytcfg.set({"INNERTUBE_API_KEY":"AIzaRetainTitleKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
    </script></head><body><script>
        var ytInitialData = {
          "metadata": { "channelMetadataRenderer": { "title": "Resolved Channel Name" } },
          "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
            "selected": true,
            "content": { "richGridRenderer": { "contents": [
              { "richItemRenderer": { "content": { "videoRenderer": {
                "videoId": "sharedVid01",
                "title": { "simpleText": "Shared Video 1" }
              } } } },
              { "continuationItemRenderer": { "continuationEndpoint": {
                "continuationCommand": { "token": "CHAN_CONT_2" }
              } } }
            ] } }
          } }] } }
        };
    </script></body></html>"#;

    let channel_page_2 = r#"{
      "onResponseReceivedActions": [{
        "appendContinuationItemsAction": {
          "continuationItems": [
            { "richItemRenderer": { "content": { "videoRenderer": {
              "videoId": "chanOlder02",
              "title": { "simpleText": "Channel Older Video 2" }
            } } } }
          ]
        }
      }]
    }"#;

    // Playlist page 1 has ONLY `sharedVid01` (already in DB via channel feed, NOT yet in playlist) + continuation.
    let playlist_page_1 = r#"<html><head><script>
        ytcfg.set({"INNERTUBE_API_KEY":"AIzaPlaylistLinkKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
    </script></head><body><script>
        var ytInitialData = {
          "metadata": { "playlistMetadataRenderer": { "title": "Cross-Feed Playlist" } },
          "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
            "selected": true,
            "content": { "sectionListRenderer": { "contents": [{ "itemSectionRenderer": {
              "contents": [{ "playlistVideoListRenderer": { "contents": [
                { "playlistVideoRenderer": {
                  "videoId": "sharedVid01",
                  "title": { "simpleText": "Shared Video 1" }
                } },
                { "continuationItemRenderer": { "continuationEndpoint": {
                  "continuationCommand": { "token": "PL_CONT_2" }
                } } }
              ] } }]
            } }] } }
          } }] } }
        };
    </script></body></html>"#;

    let playlist_page_2 = r#"{
      "onResponseReceivedActions": [{
        "appendContinuationItemsAction": {
          "continuationItems": [
            { "playlistVideoRenderer": {
              "videoId": "plPage2Vid1",
              "title": { "simpleText": "Playlist Page 2 Video" }
            } }
          ]
        }
      }]
    }"#;

    let fetcher = MultiPageFetcher {
        html_pages: HashMap::from([
            (channel_browse_url, channel_page_1.to_owned()),
            (playlist_browse_url, playlist_page_1.to_owned()),
        ]),
        post_responses: HashMap::from([
            ("CHAN_CONT_2".to_owned(), channel_page_2.to_owned()),
            ("PL_CONT_2".to_owned(), playlist_page_2.to_owned()),
        ]),
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // Create untitled channel feed (`title: None`) and seed `sharedVid01`
    let untitled_channel = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"
            ))
            .unwrap(),
            None,
            None,
        )
        .await
        .unwrap();
    db.feeds()
        .record_poll_batch(
            &untitled_channel.id,
            &PollBatch {
                title: None,
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![PollItemCandidate {
                    title: "Shared Video 1".to_owned(),
                    url: Url::parse("https://www.youtube.com/watch?v=sharedVid01").unwrap(),
                    guid: None,
                    creators: vec!["Resolved Channel Name".to_owned()],
                    published_at: None,
                    summary: String::new(),
                    content_html: None,
                    thumbnail_url: None,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    content_type: crate::domain::ContentType::Video,
                    has_shared_url: false,
                }],
            },
        )
        .await
        .unwrap();

    // 1. Channel backfill skips known page 1 -> page 2 inherits `Resolved Channel Name` even though feed.title is None!
    let chan_res = svc
        .feeds()
        .backfill_youtube(
            &untitled_channel.id,
            FeedBackfillOptions {
                max_pages: 3,
                skip_known_pages: true,
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(chan_res.pages_fetched, 2);
    assert_eq!(chan_res.inserted, 1);
    assert_eq!(chan_res.linked, 0);
    assert_eq!(chan_res.existing, 1);

    let chan_items = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(untitled_channel.id.clone()),
            status: Some(ItemStatusFilter::All),
            per_page: Some(20),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    let older = chan_items.items.iter().find(|i| i.url.as_str().ends_with("chanOlder02")).unwrap();
    assert_eq!(older.author.as_deref(), Some("Resolved Channel Name"));

    // 2. Playlist backfill with skip_known_pages=true stops on page 1 when linking `sharedVid01`!
    let playlist_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"
            ))
            .unwrap(),
            Some("Cross-Feed Playlist"),
            None,
        )
        .await
        .unwrap();

    let pl_first = svc
        .feeds()
        .backfill_youtube(
            &playlist_feed.id,
            FeedBackfillOptions {
                max_pages: 3,
                skip_known_pages: true,
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(pl_first.pages_fetched, 1);
    assert_eq!(pl_first.inserted, 0);
    assert_eq!(pl_first.linked, 1);
    assert_eq!(pl_first.existing, 0);
    assert_eq!(pl_first.continuation.as_deref(), Some("PL_CONT_2"));
    assert!(pl_first.has_more);

    // Re-running from page 1 now sees `sharedVid01` as existing in playlist and auto-advances to page 2!
    let pl_second = svc
        .feeds()
        .backfill_youtube(
            &playlist_feed.id,
            FeedBackfillOptions {
                max_pages: 3,
                skip_known_pages: true,
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(pl_second.pages_fetched, 2);
    assert_eq!(pl_second.inserted, 1);
    assert_eq!(pl_second.linked, 0);
    assert_eq!(pl_second.existing, 1);
    assert!(!pl_second.has_more);

    // 3. Oversized continuation token (> MAX_YOUTUBE_CONTINUATION_BYTES) returns BadRequest
    let oversized_err = svc
        .feeds()
        .backfill_youtube(
            &untitled_channel.id,
            FeedBackfillOptions {
                continuation: Some("A".repeat(MAX_YOUTUBE_CONTINUATION_BYTES + 1)),
                api_key: Some("AIzaRetainTitleKey".to_owned()),
                ..FeedBackfillOptions::default()
            },
        )
        .await
        .unwrap_err();
    assert!(matches!(oversized_err, AppError::BadRequest(_)));
}

struct LargeTokenFetcher {
    browse_url: String,
    page1_html: String,
    long_tok_p2: String,
    long_tok_p3: String,
    page2_json: String,
    page3_json: String,
}

impl FeedFetcher for LargeTokenFetcher {
    fn fetch_feed(&self, url: &Url) -> impl std::future::Future<Output = anyhow::Result<String>> {
        std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed {url}")))
    }

    fn fetch_html(
        &self,
        url: &Url,
    ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> {
        let result = (url.as_str() == self.browse_url).then(|| self.page1_html.clone());
        std::future::ready(Ok(result))
    }

    fn post_json(
        &self,
        _url: &Url,
        json_body: &str,
    ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> {
        let result = if json_body.contains(&self.long_tok_p2) {
            Some(self.page2_json.clone())
        } else if json_body.contains(&self.long_tok_p3) {
            Some(self.page3_json.clone())
        } else {
            None
        };
        std::future::ready(Ok(result))
    }
}

fn build_large_token_backfill_fetcher(
    browse_url: String,
    long_tok_p2: &str,
    long_tok_p3: &str,
) -> LargeTokenFetcher {
    let page1_html = format!(
        r#"<!DOCTYPE html><html><head>
            <script>ytcfg.set({{"INNERTUBE_API_KEY":"AIzaLargeTokKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"}});</script>
        </head><body><script>
            var ytInitialData = {{
              "metadata": {{ "channelMetadataRenderer": {{ "title": "Long History" }} }},
              "contents": {{ "twoColumnBrowseResultsRenderer": {{ "tabs": [{{ "tabRenderer": {{
                "selected": true,
                "content": {{ "richGridRenderer": {{ "contents": [
                  {{ "richItemRenderer": {{ "content": {{ "videoRenderer": {{
                    "videoId": "yrVidPage01",
                    "title": {{ "simpleText": "Year Bucket Video 1" }},
                    "publishedTimeText": {{ "simpleText": "1 year ago" }}
                  }} }} }} }},
                  {{ "richItemRenderer": {{ "content": {{ "videoRenderer": {{
                    "videoId": "yrVidPage02",
                    "title": {{ "simpleText": "Year Bucket Video 2" }},
                    "publishedTimeText": {{ "simpleText": "1 year ago" }}
                  }} }} }} }},
                  {{ "continuationItemRenderer": {{ "continuationEndpoint": {{ "continuationCommand": {{
                    "token": "{long_tok_p2}"
                  }} }} }} }}
                ] }} }}
              }} }}] }} }}
            }};
        </script></body></html>"#
    );
    let page2_json = format!(
        r#"{{
          "onResponseReceivedActions": [{{ "appendContinuationItemsAction": {{ "continuationItems": [
            {{ "richItemRenderer": {{ "content": {{ "videoRenderer": {{
              "videoId": "yrVidPage03",
              "title": {{ "simpleText": "Year Bucket Video 3" }},
              "publishedTimeText": {{ "simpleText": "1 year ago" }}
            }} }} }} }},
            {{ "continuationItemRenderer": {{ "continuationEndpoint": {{ "continuationCommand": {{
              "token": "{long_tok_p3}"
            }} }} }} }}
          ] }} }}]
        }}"#
    );
    let page3_json = r#"{
      "onResponseReceivedActions": [{ "appendContinuationItemsAction": { "continuationItems": [
        { "richItemRenderer": { "content": { "videoRenderer": {
          "videoId": "yrVidPage04",
          "title": { "simpleText": "Two Years Ago Video" },
          "publishedTimeText": { "simpleText": "2 years ago" }
        } } } }
      ] } }]
    }"#;
    LargeTokenFetcher {
        browse_url,
        page1_html,
        long_tok_p2: long_tok_p2.to_owned(),
        long_tok_p3: long_tok_p3.to_owned(),
        page2_json,
        page3_json: page3_json.to_owned(),
    }
}

#[tokio::test]
async fn test_youtube_backfill_handles_large_continuation_tokens_and_monotonic_year_buckets() {
    use crate::db::{ItemFilter, ItemStatusFilter};

    let cid = "UCLargeTokenMonoTest0001";
    let browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
    let feed_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}")).unwrap();
    let long_tok_p2 = format!("4qmFsgPage2_{}", "x".repeat(4_800));
    let long_tok_p3 = format!("4qmFsgPage3_{}", "y".repeat(4_950));
    assert!(long_tok_p2.len() > 4_096 && long_tok_p3.len() > 4_096);

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed =
        db.feeds().create(FeedType::Youtube, &feed_url, Some("Long History"), None).await.unwrap();
    let fetcher = build_large_token_backfill_fetcher(browse_url, &long_tok_p2, &long_tok_p3);
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    let r1 = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions { max_pages: 1, skip_known_pages: true, ..Default::default() },
        )
        .await
        .unwrap();
    assert_eq!(r1.inserted, 2);
    assert!(r1.has_more);
    assert_eq!(r1.continuation.as_deref(), Some(long_tok_p2.as_str()));
    assert!(r1.oldest_published_at.is_some());

    let r2 = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions {
                continuation: r1.continuation,
                api_key: r1.api_key,
                client_version: r1.client_version,
                oldest_published_at: r1.oldest_published_at,
                max_pages: 1,
                skip_known_pages: true,
                archive_only: false,
            },
        )
        .await
        .unwrap();
    assert_eq!(r2.inserted, 1);
    assert!(r2.has_more);
    assert_eq!(r2.continuation.as_deref(), Some(long_tok_p3.as_str()));

    let r3 = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions {
                continuation: r2.continuation,
                api_key: r2.api_key,
                client_version: r2.client_version,
                oldest_published_at: r2.oldest_published_at,
                max_pages: 1,
                skip_known_pages: true,
                archive_only: false,
            },
        )
        .await
        .unwrap();
    assert_eq!(r3.inserted, 1);
    assert!(!r3.has_more);

    let ordered = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(feed.id.clone()),
            status: Some(ItemStatusFilter::All),
            per_page: Some(20),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    let urls: Vec<&str> = ordered.items.iter().map(|i| i.url.as_str()).collect();
    assert_eq!(
        urls,
        vec![
            "https://www.youtube.com/watch?v=yrVidPage01",
            "https://www.youtube.com/watch?v=yrVidPage02",
            "https://www.youtube.com/watch?v=yrVidPage03",
            "https://www.youtube.com/watch?v=yrVidPage04",
        ]
    );
    assert!(ordered.items[0].published_at > ordered.items[1].published_at);
    assert!(ordered.items[1].published_at > ordered.items[2].published_at);
    assert!(ordered.items[2].published_at > ordered.items[3].published_at);
}

fn build_db_anchor_cycle_fetcher(browse_url: String) -> LargeTokenFetcher {
    let page1_html = r#"<!DOCTYPE html><html><head>
        <script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaCycleKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});</script>
    </head><body><script>
        var ytInitialData = {
          "metadata": { "channelMetadataRenderer": { "title": "Anchor Chan" } },
          "contents": { "twoColumnBrowseResultsRenderer": { "tabs": [{ "tabRenderer": {
            "selected": true,
            "content": { "richGridRenderer": { "contents": [
              { "richItemRenderer": { "content": { "videoRenderer": {
                "videoId": "atomAncVid1",
                "title": { "simpleText": "Atom Exact Video" },
                "publishedTimeText": { "simpleText": "1 year ago" }
              } } } },
              { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": {
                "token": "TOK_CYCLE_A"
              } } } }
            ] } }
          } }] } }
        };
    </script></body></html>"#;
    let page_a = r#"{
      "onResponseReceivedActions": [{ "appendContinuationItemsAction": { "continuationItems": [
        { "richItemRenderer": { "content": { "videoRenderer": {
          "videoId": "backAncVid2",
          "title": { "simpleText": "Older Year Video" },
          "publishedTimeText": { "simpleText": "1 year ago" }
        } } } },
        { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": {
          "token": "TOK_CYCLE_B"
        } } } }
      ] } }]
    }"#;
    let page_b = r#"{
      "onResponseReceivedActions": [{ "appendContinuationItemsAction": { "continuationItems": [
        { "richItemRenderer": { "content": { "videoRenderer": {
          "videoId": "atomAncVid1",
          "title": { "simpleText": "Atom Exact Video" },
          "publishedTimeText": { "simpleText": "1 year ago" }
        } } } },
        { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": {
          "token": "TOK_CYCLE_A"
        } } } }
      ] } }]
    }"#;
    LargeTokenFetcher {
        browse_url,
        page1_html: page1_html.to_owned(),
        long_tok_p2: "TOK_CYCLE_A".to_owned(),
        long_tok_p3: "TOK_CYCLE_B".to_owned(),
        page2_json: page_a.to_owned(),
        page3_json: page_b.to_owned(),
    }
}

async fn seed_single_atom_video(
    db: &Db,
    feed_id: &str,
    channel_title: &str,
    video_id: &str,
    published_at: roche_core::UtcDateTime,
) {
    use crate::db::{PollBatch, PollItemCandidate};

    db.feeds()
        .record_poll_batch(
            feed_id,
            &PollBatch {
                title: Some(channel_title.to_owned()),
                description: None,
                language: None,
                site_url: None,
                feed_thumbnail_url: None,
                items: vec![PollItemCandidate {
                    title: "Atom Exact Video".to_owned(),
                    url: Url::parse(&format!("https://www.youtube.com/watch?v={video_id}"))
                        .unwrap(),
                    guid: None,
                    creators: vec![channel_title.to_owned()],
                    published_at: Some(published_at),
                    summary: String::new(),
                    content_html: None,
                    thumbnail_url: None,
                    content_type: crate::domain::ContentType::Video,
                    audio_url: None,
                    video_url: None,
                    duration: None,
                    podcast_meta: None,
                    has_shared_url: false,
                }],
            },
        )
        .await
        .unwrap();
}

#[tokio::test]
async fn test_youtube_backfill_anchors_against_db_timestamps_and_breaks_token_cycles() {
    use roche_core::UtcDateTime;

    use crate::db::{ItemFilter, ItemStatusFilter};

    let cid = "UCDbAnchorCycleTest00001";
    let browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
    let feed_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}")).unwrap();
    let atom_ts = UtcDateTime::now() - jiff::SignedDuration::from_hours(24 * 450);

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed =
        db.feeds().create(FeedType::Youtube, &feed_url, Some("Anchor Chan"), None).await.unwrap();
    seed_single_atom_video(&db, &feed.id, "Anchor Chan", "atomAncVid1", atom_ts).await;

    let svc =
        RocheService::new(db.clone(), build_db_anchor_cycle_fetcher(browse_url), Config::default());

    let res = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions { max_pages: 5, skip_known_pages: true, ..Default::default() },
        )
        .await
        .unwrap();
    assert_eq!(res.pages_fetched, 2);
    assert_eq!(res.inserted, 1);

    let items = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(feed.id.clone()),
            status: Some(ItemStatusFilter::All),
            per_page: Some(10),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(items.items[0].url.as_str(), "https://www.youtube.com/watch?v=atomAncVid1");
    assert_eq!(items.items[1].url.as_str(), "https://www.youtube.com/watch?v=backAncVid2");
    assert!(items.items[1].published_at < items.items[0].published_at);

    let cyc = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions {
                continuation: res.continuation,
                api_key: res.api_key,
                client_version: res.client_version,
                oldest_published_at: res.oldest_published_at,
                max_pages: 10,
                skip_known_pages: true,
                archive_only: false,
            },
        )
        .await
        .unwrap();
    assert_eq!(cyc.pages_fetched, 2);
    assert!(!cyc.has_more);
    assert_eq!(cyc.oldest_published_at, None);

    for bad_opts in [
        FeedBackfillOptions { oldest_published_at: Some(atom_ts), ..Default::default() },
        FeedBackfillOptions {
            continuation: Some("TOK_CYCLE_A".to_owned()),
            api_key: Some("AIzaCycleKey".to_owned()),
            oldest_published_at: UtcDateTime::from_ymd_hms(1999, 1, 1, 0, 0, 0),
            ..Default::default()
        },
        FeedBackfillOptions {
            continuation: Some("TOK_CYCLE_A".to_owned()),
            api_key: Some("AIzaCycleKey".to_owned()),
            oldest_published_at: UtcDateTime::from_ymd_hms(2099, 1, 1, 0, 0, 0),
            ..Default::default()
        },
    ] {
        let err = svc.feeds().backfill_youtube(&feed.id, bad_opts).await.unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)));
    }
}

struct MapBackfillFetcher {
    html_by_url: HashMap<String, String>,
    cont_by_token: HashMap<String, String>,
}

impl FeedFetcher for MapBackfillFetcher {
    fn fetch_feed(&self, url: &Url) -> impl Future<Output = anyhow::Result<String>> {
        std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed: {url}")))
    }

    fn fetch_html(&self, url: &Url) -> impl Future<Output = anyhow::Result<Option<String>>> {
        std::future::ready(Ok(self.html_by_url.get(url.as_str()).cloned()))
    }

    fn post_json(
        &self,
        _url: &Url,
        json_body: &str,
    ) -> impl Future<Output = anyhow::Result<Option<String>>> {
        let tok = serde_json::from_str::<serde_json::Value>(json_body)
            .ok()
            .and_then(|v| {
                v.get("continuation").and_then(serde_json::Value::as_str).map(ToOwned::to_owned)
            })
            .unwrap_or_default();
        std::future::ready(Ok(self.cont_by_token.get(&tok).cloned()))
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_youtube_backfill_ignores_out_of_range_db_anchors_and_leaves_playlists_unclamped() {
    use roche_core::UtcDateTime;

    use crate::db::{ItemFilter, ItemStatusFilter};

    let cid = "UCOutOfRangeAnchor000001";
    let browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
    let feed_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}")).unwrap();
    let future_ts = UtcDateTime::now() + jiff::SignedDuration::from_hours(2);
    let pre_2005_ts = UtcDateTime::from_ymd_hms(1998, 1, 1, 0, 0, 0).unwrap();

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let feed =
        db.feeds().create(FeedType::Youtube, &feed_url, Some("Premiere Chan"), None).await.unwrap();
    seed_single_atom_video(&db, &feed.id, "Premiere Chan", "futureVid01", future_ts).await;
    seed_single_atom_video(&db, &feed.id, "Premiere Chan", "old1998Vid2", pre_2005_ts).await;

    let chan_html = concat!(
        r#"<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaBoundKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});</script></head><body><script>"#,
        r#"var ytInitialData={"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":["#,
        r#"{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"futureVid01","title":{"simpleText":"Upcoming"}}}}},"#,
        r#"{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"old1998Vid2","title":{"simpleText":"Old Row"}}}}},"#,
        r#"{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"BOUND_TOK_2"}}}}"#,
        r#"]}}}}]}}};</script></body></html>"#
    );
    let chan_p2 = r#"{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"boundNewV03","title":{"simpleText":"Page 2 Video"},"publishedTimeText":{"simpleText":"2 days ago"}}}}}]}}]}"#;

    let pid = "PLUnclampedPlaylist00001";
    let pl_browse = format!("https://www.youtube.com/playlist?list={pid}");
    let pl_feed_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={pid}")).unwrap();
    let pl_feed = db
        .feeds()
        .create(FeedType::Youtube, &pl_feed_url, Some("Pl Unclamped"), None)
        .await
        .unwrap();
    let pl_html = concat!(
        r#"<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaPlKey01","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});</script></head><body><script>"#,
        r#"var ytInitialData={"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":["#,
        r#"{"lockupViewModel":{"contentId":"plSameYr001","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Pl 1"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"1 year ago"}}]}]}}}}}},"#,
        r#"{"lockupViewModel":{"contentId":"plSameYr002","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Pl 2"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"1 year ago"}}]}]}}}}}},"#,
        r#"{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"PL_NEXT_TOK"}}}}"#,
        r#"]}}]}}]}}}}]}}};</script></body></html>"#
    );

    let fetcher = MapBackfillFetcher {
        html_by_url: HashMap::from([
            (browse_url, chan_html.to_owned()),
            (pl_browse, pl_html.to_owned()),
        ]),
        cont_by_token: HashMap::from([("BOUND_TOK_2".to_owned(), chan_p2.to_owned())]),
    };
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // Page 1 sees only future + pre-2005 DB rows -> must emit oldest_published_at = None so page 2 succeeds
    let p1 = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions { max_pages: 1, skip_known_pages: false, ..Default::default() },
        )
        .await
        .unwrap();
    assert!(p1.has_more);
    assert_eq!(p1.oldest_published_at, None);

    let p2 = svc
        .feeds()
        .backfill_youtube(
            &feed.id,
            FeedBackfillOptions {
                continuation: p1.continuation,
                api_key: p1.api_key,
                client_version: p1.client_version,
                oldest_published_at: p1.oldest_published_at,
                max_pages: 1,
                skip_known_pages: false,
                archive_only: false,
            },
        )
        .await
        .unwrap();
    assert_eq!(p2.inserted, 1);

    // Playlist backfill keeps same-bucket timestamps unclamped and omits oldest_published_at even when has_more = true
    let pl_res = svc
        .feeds()
        .backfill_youtube(
            &pl_feed.id,
            FeedBackfillOptions { max_pages: 1, skip_known_pages: false, ..Default::default() },
        )
        .await
        .unwrap();
    assert!(pl_res.has_more);
    assert_eq!(pl_res.oldest_published_at, None);
    let pl_items = svc
        .items()
        .list_page(&ItemFilter {
            feed_id: Some(pl_feed.id),
            status: Some(ItemStatusFilter::All),
            per_page: Some(10),
            ..ItemFilter::default()
        })
        .await
        .unwrap();
    assert_eq!(pl_items.items.len(), 2);
    assert_eq!(pl_items.items[0].published_at, pl_items.items[1].published_at);
}

#[tokio::test]
async fn test_youtube_backfill_auto_fills_missing_channel_avatar_from_page_1() {
    let cid = "UCAutoFillAvatarTest0001";
    let pl_id = "PLAutoFillAvatarSkip0001";
    let channel_browse_url = format!("https://www.youtube.com/channel/{cid}/videos");
    let playlist_browse_url = format!("https://www.youtube.com/playlist?list={pl_id}");
    let avatar_url = "https://yt3.googleusercontent.com/ytc/backfill-avatar=s900";

    let channel_html = format!(
        r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="{avatar_url}">
            <script>ytcfg.set({{"INNERTUBE_API_KEY":"AIzaAvatarKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"}});</script>
        </head><body><script>
            var ytInitialData = {{
              "metadata": {{ "channelMetadataRenderer": {{ "title": "Avatar Chan" }} }},
              "contents": {{ "twoColumnBrowseResultsRenderer": {{ "tabs": [{{ "tabRenderer": {{
                "selected": true,
                "content": {{ "richGridRenderer": {{ "contents": [
                  {{ "richItemRenderer": {{ "content": {{ "videoRenderer": {{
                    "videoId": "avatarVid01",
                    "title": {{ "simpleText": "Avatar Video 1" }}
                  }} }} }} }}
                ] }} }}
              }} }}] }} }}
            }};
        </script></body></html>"#
    );
    let playlist_html = format!(
        r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="{avatar_url}">
            <script>ytcfg.set({{"INNERTUBE_API_KEY":"AIzaPlaylistKey","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"}});</script>
        </head><body><script>
            var ytInitialData = {{
              "metadata": {{ "playlistMetadataRenderer": {{ "title": "Playlist" }} }},
              "contents": {{ "twoColumnBrowseResultsRenderer": {{ "tabs": [{{ "tabRenderer": {{
                "selected": true,
                "content": {{ "sectionListRenderer": {{ "contents": [{{ "itemSectionRenderer": {{
                  "contents": [{{ "playlistVideoListRenderer": {{ "contents": [
                    {{ "playlistVideoRenderer": {{
                      "videoId": "avatarPlVid",
                      "title": {{ "simpleText": "Playlist Vid" }}
                    }} }}
                  ] }} }}]
                }} }}] }} }}
              }} }}] }} }}
            }};
        </script></body></html>"#
    );

    let fetcher = MapFeedFetcher(HashMap::from([
        (channel_browse_url, channel_html),
        (playlist_browse_url, playlist_html),
    ]));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    let channel_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}"))
                .unwrap(),
            Some("Avatar Chan"),
            None,
        )
        .await
        .unwrap();
    assert_eq!(channel_feed.thumbnail_url, None);

    let playlist_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={pl_id}"))
                .unwrap(),
            Some("Playlist"),
            None,
        )
        .await
        .unwrap();

    let _ = svc
        .feeds()
        .backfill_youtube(&channel_feed.id, FeedBackfillOptions::default())
        .await
        .unwrap();
    let updated_channel = db.feeds().get(&channel_feed.id).await.unwrap().unwrap();
    assert_eq!(updated_channel.thumbnail_url.as_deref(), Some(avatar_url));

    // Playlists must NOT steal og:image as a channel avatar
    let _ = svc
        .feeds()
        .backfill_youtube(&playlist_feed.id, FeedBackfillOptions::default())
        .await
        .unwrap();
    let updated_playlist = db.feeds().get(&playlist_feed.id).await.unwrap().unwrap();
    assert_eq!(updated_playlist.thumbnail_url, None);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_refresh_youtube_avatars_skips_existing_and_playlists_and_supports_force() {
    let cid_missing = "UCMissingAvatarChan00001";
    let cid_existing = "UCExistingAvatarChan0002";
    let cid_no_og = "UCTerminatedChan00000003";
    let pl_id = "PLAvatarSkipPlaylist0004";

    let avatar_new = "https://yt3.googleusercontent.com/ytc/new-avatar=s900";
    let avatar_old = "https://yt3.googleusercontent.com/ytc/old-avatar=s900";
    let avatar_forced = "https://yt3.googleusercontent.com/ytc/forced-avatar=s900";

    let rss_icon = "https://example.com/blog-icon.png";
    let rss_xml = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <title>Example RSS</title>
            <link>https://example.com/</link>
            <image><url>{rss_icon}</url><title>Example RSS</title><link>https://example.com/</link></image>
        </channel></rss>"#
    );

    let fetcher = MapFeedFetcher(HashMap::from([
        (
            format!("https://www.youtube.com/channel/{cid_missing}"),
            format!(
                r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_new}"></head><body></body></html>"#
            ),
        ),
        (
            format!("https://www.youtube.com/channel/{cid_existing}"),
            format!(
                r#"<!DOCTYPE html><html><head><meta property="og:image" content="{avatar_forced}"></head><body></body></html>"#
            ),
        ),
        (
            format!("https://www.youtube.com/channel/{cid_no_og}"),
            "<!DOCTYPE html><html><head><title>YouTube</title></head><body>Terminated</body></html>"
                .to_owned(),
        ),
        ("https://example.com/rss.xml".to_owned(), rss_xml),
    ]));

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    let feed_missing = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_missing}"
            ))
            .unwrap(),
            Some("Missing Avatar"),
            None,
        )
        .await
        .unwrap();
    let feed_existing = db
        .feeds()
        .create_with_params(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_existing}"
            ))
            .unwrap(),
            CreateFeedParams {
                title: Some("Existing Avatar"),
                poll_interval: 30,
                thumbnail_url: Some(avatar_old),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let feed_no_og = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!(
                "https://www.youtube.com/feeds/videos.xml?channel_id={cid_no_og}"
            ))
            .unwrap(),
            Some("No OG Channel"),
            None,
        )
        .await
        .unwrap();
    let _feed_playlist = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={pl_id}"))
                .unwrap(),
            Some("Some Playlist"),
            None,
        )
        .await
        .unwrap();
    let feed_rss = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://example.com/rss.xml").unwrap(),
            Some("RSS"),
            None,
        )
        .await
        .unwrap();

    // 1. Targeting an RSS feed succeeds and persists its XML icon + site_url
    let rss_report =
        svc.feeds().refresh_avatars(Some(&feed_rss.id), false, |_, _, _| {}).await.unwrap();
    assert_eq!(rss_report.updated, 1);
    assert_eq!(rss_report.failed, 0);
    let refreshed_rss = db.feeds().get(&feed_rss.id).await.unwrap().unwrap();
    assert_eq!(refreshed_rss.thumbnail_url.as_deref(), Some(rss_icon));
    assert_eq!(refreshed_rss.site_url.as_deref(), Some("https://example.com/"));

    // 2. Bulk refresh without --force updates missing YouTube channel, skips already-set (both YouTube & RSS) & playlist, marks missing og:image as not_found
    let report = svc.feeds().refresh_avatars(None, false, |_, _, _| {}).await.unwrap();
    assert_eq!(report.updated, 1);
    assert_eq!(report.already_set, 2);
    assert_eq!(report.skipped_non_channel, 1);
    assert_eq!(report.not_found, 1);
    assert_eq!(report.failed, 0);
    assert_eq!(report.results.len(), 5);

    assert_eq!(
        db.feeds().get(&feed_missing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_new)
    );
    assert_eq!(
        db.feeds().get(&feed_existing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_old)
    );
    assert_eq!(db.feeds().get(&feed_no_og.id).await.unwrap().unwrap().thumbnail_url, None);

    // 3. Targeted refresh with force=true overwrites existing avatar
    let forced =
        svc.feeds().refresh_avatars(Some(&feed_existing.id), true, |_, _, _| {}).await.unwrap();
    assert_eq!(forced.updated, 1);
    assert_eq!(forced.already_set, 0);
    assert_eq!(forced.failed, 0);
    assert_eq!(
        db.feeds().get(&feed_existing.id).await.unwrap().unwrap().thumbnail_url.as_deref(),
        Some(avatar_forced)
    );

    // 4. Re-running with force=true when avatar is unchanged reports already_set (no HLC churn)
    let unchanged =
        svc.feeds().refresh_avatars(Some(&feed_existing.id), true, |_, _, _| {}).await.unwrap();
    assert_eq!(unchanged.updated, 0);
    assert_eq!(unchanged.already_set, 1);
    assert_eq!(unchanged.failed, 0);
}

#[tokio::test]
async fn test_youtube_create_backfill_and_avatar_refresh_populate_and_heal_channel_titles() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let cid_handle = "UCYO_jab_esuFRV4b17AJtAw";
    let cid_backfill = "UCuAXFkgsw1L7xaCfnd5JJOw";
    let cid_avatar = "UC9-y-6csu5WGm29I7JiwpnA";

    let handle_html = format!(
        r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="3Blue1Brown">
            <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/3b1b=s900">
            <link rel="canonical" href="https://www.youtube.com/channel/{cid_handle}">
        </head><body></body></html>"#
    );
    let backfill_html = format!(
        r#"<!DOCTYPE html><html><head></head><body><script>
            var ytInitialData = {{
                "metadata": {{"channelMetadataRenderer": {{"title": "Rick Astley", "externalId": "{cid_backfill}"}}}},
                "contents": {{"twoColumnBrowseResultsRenderer": {{"tabs": [{{"tabRenderer": {{"selected": true, "content": {{"richGridRenderer": {{"contents": []}}}}}}}}]}}}}
            }};
        </script></body></html>"#
    );
    let avatar_html = format!(
        r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Computerphile - YouTube">
            <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/comp=s900">
            <link rel="canonical" href="https://www.youtube.com/channel/{cid_avatar}">
        </head><body></body></html>"#
    );

    let fetcher = MapFeedFetcher(HashMap::from([
        ("https://www.youtube.com/@3Blue1Brown".to_owned(), handle_html),
        (format!("https://www.youtube.com/channel/{cid_backfill}/videos"), backfill_html),
        (format!("https://www.youtube.com/channel/{cid_avatar}"), avatar_html),
    ]));
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Subscribing via @handle without an explicit title immediately sets the discovered channel title
    let source = FeedService::parse_source("@3Blue1Brown").unwrap();
    let created = svc.feeds().create(source, CreateFeedInput::default()).await.unwrap();
    assert_eq!(created.title.as_deref(), Some("3Blue1Brown"));

    // 2. Backfilling a YouTube feed whose feed_title was poisoned with its URL heals its title
    let bf_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid_backfill}"))
            .unwrap();
    let bf_feed = db.feeds().create(FeedType::Youtube, &bf_url, None, None).await.unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = ? WHERE collection_id = ?")
        .bind(bf_url.as_str())
        .bind(&bf_feed.id)
        .execute(db.pool())
        .await
        .unwrap();
    let _ =
        svc.feeds().backfill_youtube(&bf_feed.id, FeedBackfillOptions::default()).await.unwrap();
    assert_eq!(
        db.feeds().get(&bf_feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("Rick Astley")
    );

    // 3. Avatar refresh also heals a placeholder title when fetching the channel page
    let av_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid_avatar}"))
            .unwrap();
    let av_feed = db.feeds().create(FeedType::Youtube, &av_url, None, None).await.unwrap();
    let report = svc.feeds().refresh_avatars(Some(&av_feed.id), false, |_, _, _| {}).await.unwrap();
    assert_eq!(report.updated, 1);
    assert_eq!(report.results[0].title, "Computerphile");
    assert_eq!(
        db.feeds().get(&av_feed.id).await.unwrap().unwrap().title.as_deref(),
        Some("Computerphile")
    );
}

#[tokio::test]
async fn test_youtube_create_placeholder_title_and_consent_page_guard() {
    let cid_handle = "UCYO_jab_esuFRV4b17AJtAw";
    let cid_consent = "UC2C_jShtL725hvbm1arSV9w";
    let consent_html = r#"<!DOCTYPE html><html><head>
        <meta property="og:title" content="Before you continue to YouTube">
        <title>Before you continue to YouTube</title>
    </head><body></body></html>"#;
    let fetcher = MapFeedFetcher(HashMap::from([
        (
            "https://www.youtube.com/@3Blue1Brown".to_owned(),
            format!(
                r#"<!DOCTYPE html><html><head>
                    <meta property="og:title" content="3Blue1Brown">
                    <link rel="canonical" href="https://www.youtube.com/channel/{cid_handle}">
                </head><body></body></html>"#
            ),
        ),
        (format!("https://www.youtube.com/channel/{cid_consent}"), consent_html.to_owned()),
    ]));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    let url_title = format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid_handle}");
    let created_with_url_title = svc
        .feeds()
        .create(
            FeedService::parse_source("@3Blue1Brown").unwrap(),
            CreateFeedInput { title: Some(&url_title), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(created_with_url_title.title.as_deref(), Some("3Blue1Brown"));

    let consent_url =
        Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid_consent}"))
            .unwrap();
    let consent_feed =
        db.feeds().create(FeedType::Youtube, &consent_url, None, None).await.unwrap();
    let consent_report =
        svc.feeds().refresh_avatars(Some(&consent_feed.id), false, |_, _, _| {}).await.unwrap();
    assert_eq!(consent_report.not_found, 1);
    assert_eq!(db.feeds().get(&consent_feed.id).await.unwrap().unwrap().title, None);
}

#[tokio::test]
async fn test_youtube_html_fetch_retries_wrapped_retryable_http_errors_only() {
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct WrappedErrorFetcher {
        attempts: Arc<AtomicUsize>,
        status: reqwest::StatusCode,
        succeed_after: usize,
    }

    impl FeedFetcher for WrappedErrorFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected feed fallback")))
        }

        fn fetch_html(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let n = self.attempts.fetch_add(1, Ordering::SeqCst);
            let status = self.status;
            let succeed_after = self.succeed_after;
            std::future::ready(if n < succeed_after {
                Err(anyhow::Error::from(HttpFetchError::HttpStatus { status })
                    .context("wrapped upstream fetch failure"))
            } else {
                Ok(Some("<html><body>ok</body></html>".to_owned()))
            })
        }
    }

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let browse_url = Url::parse("https://www.youtube.com/channel/UC123/videos").unwrap();
    let avatar_url = Url::parse("https://www.youtube.com/channel/UC123").unwrap();

    // 1. Wrapped retryable HTTP 429 is retried by fetch_youtube_browse_html
    let browse_attempts = Arc::new(AtomicUsize::new(0));
    let browse_svc = RocheService::new(
        db.clone(),
        WrappedErrorFetcher {
            attempts: Arc::clone(&browse_attempts),
            status: reqwest::StatusCode::TOO_MANY_REQUESTS,
            succeed_after: 2,
        },
        Config::default(),
    );
    let html = browse_svc.feeds().fetch_youtube_browse_html(&browse_url).await.unwrap();
    assert_eq!(html, "<html><body>ok</body></html>");
    assert_eq!(browse_attempts.load(Ordering::SeqCst), 3);

    // 2. Wrapped retryable HTTP 503 is retried by fetch_youtube_channel_avatar_html
    let avatar_attempts = Arc::new(AtomicUsize::new(0));
    let avatar_svc = RocheService::new(
        db.clone(),
        WrappedErrorFetcher {
            attempts: Arc::clone(&avatar_attempts),
            status: reqwest::StatusCode::SERVICE_UNAVAILABLE,
            succeed_after: 1,
        },
        Config::default(),
    );
    let avatar_html =
        avatar_svc.feeds().fetch_youtube_channel_avatar_html(&avatar_url).await.unwrap();
    assert_eq!(avatar_html.as_deref(), Some("<html><body>ok</body></html>"));
    assert_eq!(avatar_attempts.load(Ordering::SeqCst), 2);

    // 3. Wrapped non-retryable HTTP 400 is not retried
    let bad_req_attempts = Arc::new(AtomicUsize::new(0));
    let bad_req_svc = RocheService::new(
        db,
        WrappedErrorFetcher {
            attempts: Arc::clone(&bad_req_attempts),
            status: reqwest::StatusCode::BAD_REQUEST,
            succeed_after: 1,
        },
        Config::default(),
    );
    let err = bad_req_svc.feeds().fetch_youtube_browse_html(&browse_url).await;
    assert!(matches!(err, Err(AppError::BadGateway(_))));
    assert_eq!(bad_req_attempts.load(Ordering::SeqCst), 1);
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_feed_create_opml_and_refresh_avatars_cover_all_feed_types() {
    struct RichFeedFetcher {
        feeds: HashMap<String, String>,
        html: HashMap<String, String>,
        valid_icons: std::collections::HashSet<String>,
    }

    impl FeedFetcher for RichFeedFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = self
                .feeds
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("missing feed {url}"));
            std::future::ready(res)
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            std::future::ready(Ok(self.html.get(url.as_str()).cloned()))
        }

        fn probe_favicon(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<bool>> + Send {
            std::future::ready(Ok(self.valid_icons.contains(url.as_str())))
        }
    }

    let blog_html = r#"<!doctype html><html><head>
        <title>Essays Blog</title>
        <link rel="alternate" type="application/rss+xml" href="/feed.xml">
        <link rel="apple-touch-icon" sizes="180x180" href="/apple-touch-icon.png">
    </head><body>Hello</body></html>"#;
    let blog_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <title>Essays Blog</title>
            <link>https://essays.example.com/</link>
        </channel></rss>"#;
    let pod_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
            <title>Deep Pod</title>
            <link>https://deeppod.example.com/</link>
            <itunes:image href="https://cdn.deeppod.example.com/cover.jpg"/>
        </channel></rss>"#;
    let arxiv_html = r#"<!doctype html><html><head>
        <link rel="icon" href="/static/browse/0.3.4/images/icons/favicon-32x32.png" sizes="32x32">
    </head></html>"#;

    let fetcher = RichFeedFetcher {
        feeds: HashMap::from([
            ("https://essays.example.com/".to_owned(), blog_html.to_owned()),
            ("https://essays.example.com/feed.xml".to_owned(), blog_xml.to_owned()),
            ("https://feeds.simplecast.com/deeppod".to_owned(), pod_xml.to_owned()),
        ]),
        html: HashMap::from([
            ("https://essays.example.com/".to_owned(), blog_html.to_owned()),
            ("https://arxiv.org/".to_owned(), arxiv_html.to_owned()),
        ]),
        valid_icons: std::collections::HashSet::from([
            "https://essays.example.com/apple-touch-icon.png".to_owned(),
            "https://arxiv.org/static/browse/0.3.4/images/icons/favicon-32x32.png".to_owned(),
        ]),
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Subscribing via blog HTML page discovers feed URL, site_url, title, and verified favicon
    let created_blog = svc
        .feeds()
        .create(
            FeedService::parse_source("https://essays.example.com/").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(created_blog.url.as_str(), "https://essays.example.com/feed.xml");
    assert_eq!(created_blog.site_url.as_deref(), Some("https://essays.example.com/"));
    assert_eq!(created_blog.title.as_deref(), Some("Essays Blog"));
    assert_eq!(
        created_blog.thumbnail_url.as_deref(),
        Some("https://essays.example.com/apple-touch-icon.png")
    );

    // 2. OPML export emits htmlUrl and import_opml round-trips it into site_url
    let opml_xml = svc.feeds().export_opml().await.unwrap();
    assert!(opml_xml.contains(r#"htmlUrl="https://essays.example.com/""#));
    let db2 = Db::connect("sqlite::memory:").await.unwrap();
    let svc2 = RocheService::new(db2.clone(), crate::ingest::OfflineFeedFetcher, Config::default());
    let imported = svc2.feeds().import_opml(opml_xml).await.unwrap();
    assert_eq!(imported.len(), 1);
    assert_eq!(imported[0].site_url.as_deref(), Some("https://essays.example.com/"));

    // 3. Existing Podcast & arXiv feeds with missing icons heal via refresh_avatars
    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://feeds.simplecast.com/deeppod").unwrap(),
            Some("Deep Pod"),
            None,
        )
        .await
        .unwrap();
    let arxiv_feed = db
        .feeds()
        .create(
            FeedType::Arxiv,
            &Url::parse("https://rss.arxiv.org/rss/cs.PL").unwrap(),
            Some("arXiv cs.PL"),
            None,
        )
        .await
        .unwrap();

    let report = svc.feeds().refresh_avatars(None, false, |_, _, _| {}).await.unwrap();
    assert_eq!(report.updated, 2);
    assert_eq!(report.already_set, 1);
    assert_eq!(report.failed, 0);

    let refreshed_pod = db.feeds().get(&pod_feed.id).await.unwrap().unwrap();
    assert_eq!(refreshed_pod.site_url.as_deref(), Some("https://deeppod.example.com/"));
    assert_eq!(
        refreshed_pod.thumbnail_url.as_deref(),
        Some("https://cdn.deeppod.example.com/cover.jpg")
    );
    let refreshed_arxiv = db.feeds().get(&arxiv_feed.id).await.unwrap().unwrap();
    assert_eq!(
        refreshed_arxiv.thumbnail_url.as_deref(),
        Some("https://arxiv.org/static/browse/0.3.4/images/icons/favicon-32x32.png")
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines, clippy::items_after_statements)]
async fn test_slow_favicon_never_aborts_rss_discovery_and_refresh_avatars_surfaces_errors() {
    struct SlowFaviconFetcher;

    impl FeedFetcher for SlowFaviconFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let s = url.as_str().to_owned();
            async move {
                if s == "https://slowicon.example.com/" {
                    Ok(r#"<!doctype html><html><head>
                        <link rel="alternate" type="application/rss+xml" href="/feed.xml">
                        <link rel="icon" href="/slow.png">
                    </head></html>"#
                        .to_owned())
                } else if s == "https://slowicon.example.com/feed.xml" {
                    Ok(r#"<?xml version="1.0"?><rss version="2.0"><channel>
                        <title>Slow Icon Blog</title>
                        <link>https://slowicon.example.com/</link>
                    </channel></rss>"#
                        .to_owned())
                } else {
                    Err(anyhow::anyhow!("upstream HTTP 500"))
                }
            }
        }

        async fn probe_favicon(&self, _url: &Url) -> anyhow::Result<bool> {
            tokio::time::sleep(Duration::from_secs(30)).await;
            Ok(true)
        }
    }

    // 1. A 30s stalled favicon probe is bounded to 3s and NEVER blows discover_feed_url_if_needed's
    //    15s timeout or discards the discovered RSS feed_url/site_url/title.
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), SlowFaviconFetcher, Config::default());
    let created = svc
        .feeds()
        .create(
            FeedService::parse_source("https://slowicon.example.com/").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(created.url.as_str(), "https://slowicon.example.com/feed.xml");
    assert_eq!(created.site_url.as_deref(), Some("https://slowicon.example.com/"));
    assert_eq!(created.title.as_deref(), Some("Slow Icon Blog"));
    assert_eq!(created.thumbnail_url, None);

    // 2. refresh_avatars surfaces OfflineModeBlocked immediately as failed (not not_found)
    let offline_svc =
        RocheService::new(db.clone(), crate::ingest::OfflineFeedFetcher, Config::default());
    let offline_report =
        offline_svc.feeds().refresh_avatars(Some(&created.id), false, |_, _, _| {}).await.unwrap();
    assert_eq!(offline_report.failed, 1);
    assert_eq!(offline_report.not_found, 0);
    assert_eq!(offline_report.results[0].status, "failed");

    // 3. refresh_avatars surfaces upstream fetch_feed error when homepage has no icon
    struct FailingFeedFetcher;
    impl FeedFetcher for FailingFeedFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("upstream HTTP 500")))
        }
    }
    let broken_svc = RocheService::new(db.clone(), FailingFeedFetcher, Config::default());
    let broken_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://broken-upstream.example.com/rss.xml").unwrap(),
            Some("Broken RSS"),
            None,
        )
        .await
        .unwrap();
    let broken_report = broken_svc
        .feeds()
        .refresh_avatars(Some(&broken_feed.id), false, |_, _, _| {})
        .await
        .unwrap();
    assert_eq!(broken_report.failed, 1);
    assert_eq!(broken_report.not_found, 0);

    // 4. YouTube refresh_avatars backfills missing site_url and preserves None on edited_hlc Ok(false)
    let cid = "UCEditedYtSiteBackfill01";
    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={cid}"))
                .unwrap(),
            Some("Edited YT"),
            None,
        )
        .await
        .unwrap();
    sqlx::query(
        r#"UPDATE entries SET metadata_json = '{"edited_hlc":"001800000000500-0001-peer"}' WHERE id = ?"#,
    )
    .bind(&yt_feed.id)
    .execute(db.pool())
    .await
    .unwrap();
    let yt_fetcher = MapFeedFetcher(HashMap::from([(
        format!("https://www.youtube.com/channel/{cid}"),
        r#"<!doctype html><html><head><meta property="og:image" content="https://yt3.googleusercontent.com/ytc/blocked=s900"></head></html>"#
            .to_owned(),
    )]));
    let yt_svc = RocheService::new(db.clone(), yt_fetcher, Config::default());
    let yt_report =
        yt_svc.feeds().refresh_avatars(Some(&yt_feed.id), false, |_, _, _| {}).await.unwrap();
    assert_eq!(yt_report.already_set, 1);
    assert_eq!(yt_report.results[0].thumbnail_url, None);
    assert_eq!(
        db.feeds().get(&yt_feed.id).await.unwrap().unwrap().site_url.as_deref(),
        Some(format!("https://www.youtube.com/channel/{cid}").as_str())
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_podcast_discovery_subscription_unwrapping_title_hygiene_and_manual_override() {
    let subscribe_page = "https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/";
    let podcast_feed_url = "https://oxfordacademic.blubrry.net/feed/podcast/";
    let blog_feed_url = "https://oxfordacademic.blubrry.net/feed/";
    let subscribe_html = r#"<!DOCTYPE html><html><head>
        <title>Subscribe to the VSI Podcast</title>
        <link rel="alternate" type="application/rss+xml"
              title="Very Short Introductions Podcast » Feed"
              href="https://oxfordacademic.blubrry.net/feed/">
    </head><body>
        <a href="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/">Subscribe on Android</a>
        <a href="https://oxfordacademic.blubrry.net/feed/podcast/">RSS</a>
    </body></html>"#;
    let podcast_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"
         xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
         xmlns:podcast="https://podcastindex.org/namespace/1.0">
      <channel>
        <title>Very Short Introductions Podcast</title>
        <link>https://oxfordacademic.blubrry.net/</link>
        <description>Oxford Academic VSI Podcast.</description>
        <itunes:author>Oxford University Press</itunes:author>
        <itunes:category text="Education"/>
        <itunes:explicit>false</itunes:explicit>
        <itunes:owner><itunes:name>Oxford Academic</itunes:name></itunes:owner>
        <itunes:image href="https://oxfordacademic.blubrry.net/vsi-cover.jpg"/>
        <podcast:guid>917393e3-1b1e-5cef-ace4-edaa54e1f810</podcast:guid>
        <item>
          <title>Episode 1: Logic</title>
          <link>https://oxfordacademic.blubrry.net/ep/1</link>
          <guid isPermaLink="false">vsi-ep-1</guid>
          <description>Intro to logic.</description>
          <enclosure url="https://media.blubrry.com/vsi/ep1.mp3" length="12000000" type="audio/mpeg"/>
          <itunes:duration>15:30</itunes:duration>
        </item>
      </channel>
    </rss>"#;
    let generic_blog_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0"><channel><title>Generic WP Feed</title><link>https://oxfordacademic.blubrry.net/</link></channel></rss>"#;
    let unmarked_podcast_url = "https://shows.example.com/main.xml";

    let fetcher = MapFeedFetcher(HashMap::from([
        (subscribe_page.to_owned(), subscribe_html.to_owned()),
        (podcast_feed_url.to_owned(), podcast_xml.to_owned()),
        (blog_feed_url.to_owned(), generic_blog_xml.to_owned()),
        (unmarked_podcast_url.to_owned(), podcast_xml.to_owned()),
    ]));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Subscribing to Blubrry subscribe page with generic "Share link" title discovers
    //    `/feed/podcast/`, auto-detects FeedType::Podcast, and ignores "Share link" title.
    let created = svc
        .feeds()
        .create(
            FeedService::parse_source(subscribe_page).unwrap(),
            CreateFeedInput { title: Some("Share link"), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(created.feed_type, FeedType::Podcast);
    assert_eq!(created.url.as_str(), podcast_feed_url);
    assert_eq!(created.title.as_deref(), Some("Very Short Introductions Podcast"));
    assert_eq!(
        created.thumbnail_url.as_deref(),
        Some("https://oxfordacademic.blubrry.net/vsi-cover.jpg")
    );

    // Polling the auto-detected podcast feed creates PodcastEpisode + Audio items.
    let _ = svc.feeds().refresh(&created.id).await.unwrap();
    let items = db.items().list(None, Some(&created.id), Some(10)).await.unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0].entry_kind, crate::domain::EntryKind::PodcastEpisode);
    assert_eq!(items[0].content_type, crate::domain::ContentType::Audio);
    assert_eq!(items[0].duration, Some(15 * 60 + 30));

    // 2. Manually toggling the feed to RSS and refreshing NEVER forcibly flips it back to Podcast.
    let toggled = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput { feed_type: Some(FeedType::Rss), ..UpdateFeedInput::default() },
            false,
        )
        .await
        .unwrap();
    assert_eq!(toggled.feed_type, FeedType::Rss);
    let refreshed = svc.feeds().refresh(&created.id).await.unwrap();
    assert_eq!(refreshed.feed_type, FeedType::Rss);

    // 3. Explicit `feed_type: Some(FeedType::Rss)` override on a podcast XML feed stays RSS.
    let explicit_rss = svc
        .feeds()
        .create(
            FeedService::parse_source(unmarked_podcast_url).unwrap(),
            CreateFeedInput {
                feed_type: Some(FeedType::Rss),
                title: Some("Untitled"),
                ..CreateFeedInput::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(explicit_rss.feed_type, FeedType::Rss);
    assert_eq!(explicit_rss.title.as_deref(), Some("Very Short Introductions Podcast"));

    // 4. Unwrapping `subscribeonandroid.com/...` and `pcast://...` on a fresh DB auto-detects Podcast.
    let db2 = Db::connect("sqlite::memory:").await.unwrap();
    let svc2 = RocheService::new(
        db2.clone(),
        MapFeedFetcher(HashMap::from([
            (podcast_feed_url.to_owned(), podcast_xml.to_owned()),
            (unmarked_podcast_url.to_owned(), podcast_xml.to_owned()),
        ])),
        Config::default(),
    );
    let via_soa = svc2
        .feeds()
        .create(
            FeedService::parse_source(
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
            )
            .unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(via_soa.feed_type, FeedType::Podcast);
    assert_eq!(via_soa.url.as_str(), podcast_feed_url);

    let via_pcast = svc2
        .feeds()
        .create(
            FeedService::parse_source("pcast://shows.example.com/main.xml").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(via_pcast.feed_type, FeedType::Podcast);
    assert_eq!(via_pcast.url.as_str(), unmarked_podcast_url);

    // 5. Poisoned "Share link" title on an existing DB feed heals cleanly on poll.
    sqlx::query("UPDATE feed_sources SET feed_title = 'Share link' WHERE collection_id = ?")
        .bind(&via_soa.id)
        .execute(db2.pool())
        .await
        .unwrap();
    let healed = svc2.feeds().refresh(&via_soa.id).await.unwrap();
    assert_eq!(healed.title.as_deref(), Some("Very Short Introductions Podcast"));

    // 6. SSRF targets inside subscription wrappers remain blocked.
    for blocked in [
        "https://subscribeonandroid.com/127.0.0.1/feed.xml",
        "pcast://127.0.0.1/feed.xml",
        "pcast://user:pass@example.com/feed.xml",
    ] {
        assert!(
            matches!(FeedService::parse_source(blocked), Err(AppError::SsrfBlocked(_))),
            "expected SsrfBlocked for {blocked}"
        );
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_podcast_resubscription_toggle_update_and_conflict_edge_cases() {
    use std::sync::Mutex;

    struct MutableMapFetcher(Arc<Mutex<HashMap<String, String>>>);
    impl FeedFetcher for MutableMapFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = self
                .0
                .lock()
                .unwrap()
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
            std::future::ready(res)
        }
    }

    let pod_url = "https://pod.example.com/feed/podcast/";
    let subscribe_page = "https://myshow.example.com/subscribe/";
    let ext_pod_url = "https://feeds.simplecast.com/abc123";
    let alt_pod_url = "https://moved.example.com/feed/podcast/";

    let pod_xml_v1 = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
      <channel>
        <title>Show Alpha</title>
        <link>https://pod.example.com/</link>
        <itunes:category text="Science"/>
        <itunes:explicit>false</itunes:explicit>
        <item>
          <title>Ep 1</title>
          <link>https://pod.example.com/ep/1</link>
          <guid isPermaLink="false">ep-1</guid>
          <enclosure url="https://cdn.pod.example.com/ep1.mp3" length="5000000" type="audio/mpeg"/>
          <itunes:duration>10:00</itunes:duration>
        </item>
      </channel>
    </rss>"#;
    let pod_xml_v2 = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
      <channel>
        <title>Show Alpha</title>
        <link>https://pod.example.com/</link>
        <itunes:category text="Science"/>
        <itunes:explicit>false</itunes:explicit>
        <item>
          <title>Ep 1</title>
          <link>https://pod.example.com/ep/1</link>
          <guid isPermaLink="false">ep-1</guid>
          <enclosure url="https://cdn.pod.example.com/ep1.mp3" length="5000000" type="audio/mpeg"/>
          <itunes:duration>10:00</itunes:duration>
        </item>
        <item>
          <title>Ep 2 New After Toggle</title>
          <link>https://pod.example.com/ep/2</link>
          <guid isPermaLink="false">ep-2</guid>
          <enclosure url="https://cdn.pod.example.com/ep2.mp3" length="6000000" type="audio/mpeg"/>
          <itunes:duration>12:00</itunes:duration>
        </item>
      </channel>
    </rss>"#;
    let ext_subscribe_html = r#"<!DOCTYPE html><html><head>
        <link rel="alternate" type="application/rss+xml" title="Site » Feed" href="/feed/">
    </head><body>
        <a href="https://subscribeonandroid.com/feeds.simplecast.com/abc123">Android</a>
    </body></html>"#;
    let ext_pod_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
      <channel>
        <title>Cross-Host Show</title>
        <link>https://myshow.example.com/</link>
        <itunes:category text="Technology"/>
        <itunes:explicit>false</itunes:explicit>
      </channel>
    </rss>"#;

    let responses = Arc::new(Mutex::new(HashMap::from([
        (pod_url.to_owned(), pod_xml_v1.to_owned()),
        (subscribe_page.to_owned(), ext_subscribe_html.to_owned()),
        (ext_pod_url.to_owned(), ext_pod_xml.to_owned()),
    ])));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc =
        RocheService::new(db.clone(), MutableMapFetcher(Arc::clone(&responses)), Config::default());

    // 1. Auto-detected podcast toggled to RSS: newly published audio episode on next poll stays Article
    let created = svc
        .feeds()
        .create(FeedService::parse_source(pod_url).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(created.feed_type, FeedType::Podcast);
    let _ = svc.feeds().refresh(&created.id).await.unwrap();
    let _ = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput { feed_type: Some(FeedType::Rss), ..UpdateFeedInput::default() },
            false,
        )
        .await
        .unwrap();
    responses.lock().unwrap().insert(pod_url.to_owned(), pod_xml_v2.to_owned());
    let refreshed = svc.feeds().refresh(&created.id).await.unwrap();
    assert_eq!(refreshed.feed_type, FeedType::Rss);
    let items = db.items().list(None, Some(&created.id), Some(10)).await.unwrap();
    let ep2 = items.iter().find(|i| i.title == "Ep 2 New After Toggle").unwrap();
    assert_eq!(ep2.entry_kind, crate::domain::EntryKind::Article);
    assert_eq!(ep2.content_type, crate::domain::ContentType::Article);

    // 2. Re-subscribing to an already-active feed via subscribeonandroid.com, pcast://, or subscribe page returns Conflict
    for dup_raw in [
        format!("https://subscribeonandroid.com/{}", pod_url.trim_start_matches("https://")),
        format!("pcast://{}", pod_url.trim_start_matches("https://")),
    ] {
        let err = svc
            .feeds()
            .create(FeedService::parse_source(&dup_raw).unwrap(), CreateFeedInput::default())
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::Conflict(_)), "expected Conflict for {dup_raw}: {err:?}");
    }

    // 3. Cross-host discovery: submitted site's bare hostname in `title` yields to discovered show title,
    //    and re-subscribing via the subscribe page returns Conflict.
    let cross_host = svc
        .feeds()
        .create(
            FeedService::parse_source(subscribe_page).unwrap(),
            CreateFeedInput { title: Some("myshow.example.com"), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(cross_host.feed_type, FeedType::Podcast);
    assert_eq!(cross_host.url.as_str(), ext_pod_url);
    assert_eq!(cross_host.title.as_deref(), Some("Cross-Host Show"));
    let dup_page_err = svc
        .feeds()
        .create(FeedService::parse_source(subscribe_page).unwrap(), CreateFeedInput::default())
        .await
        .unwrap_err();
    assert!(matches!(dup_page_err, AppError::Conflict(_)));

    // 4. Paused feed re-subscription:
    //    - Preserves custom user title when re-subscribing with `None` or `"Share link"`
    //    - Does NOT demote a paused Podcast when `feed_type: None` and upstream discovery fails
    //    - Upgrades a paused RSS feed to Podcast when podcast is auto-detected
    let _ = svc
        .feeds()
        .update(
            &cross_host.id,
            UpdateFeedInput {
                title: Some("My Custom Show".to_owned()),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap();
    let _ = svc.feeds().archive(&cross_host.id).await.unwrap();
    // Simulate unreachable feed during re-subscribe (discovery falls back to initial_type = Rss
    // for an unmarked URL, or here we also test an unmarked paused podcast).
    let reactivated_share = svc
        .feeds()
        .create(
            FeedService::parse_source(subscribe_page).unwrap(),
            CreateFeedInput { title: Some("Share link"), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(reactivated_share.id, cross_host.id);
    assert_eq!(reactivated_share.title.as_deref(), Some("My Custom Show"));
    assert_eq!(reactivated_share.feed_type, FeedType::Podcast);

    // Paused unmarked-URL Podcast re-subscribed with `feed_type: None` while unreachable stays Podcast!
    let offline_pod_url = "https://unreachable.example.com/main.xml";
    let offline_pod = db
        .feeds()
        .create(FeedType::Podcast, &Url::parse(offline_pod_url).unwrap(), Some("Saved Pod"), None)
        .await
        .unwrap();
    let _ = svc.feeds().archive(&offline_pod.id).await.unwrap();
    let reactivated_offline = svc
        .feeds()
        .create(FeedService::parse_source(offline_pod_url).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(reactivated_offline.id, offline_pod.id);
    assert_eq!(reactivated_offline.feed_type, FeedType::Podcast);
    assert_eq!(reactivated_offline.title.as_deref(), Some("Saved Pod"));

    // Paused manually-toggled RSS feed re-subscribed in Auto mode preserves persisted RSS type
    // and custom title; explicit `feed_type: Some(FeedType::Podcast)` upgrades it back to Podcast.
    let _ = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput {
                title: Some("Custom Alpha".to_owned()),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap();
    let _ = svc.feeds().archive(&created.id).await.unwrap();
    let reactivated_auto_rss = svc
        .feeds()
        .create(FeedService::parse_source(pod_url).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(reactivated_auto_rss.id, created.id);
    assert_eq!(reactivated_auto_rss.feed_type, FeedType::Rss);
    assert_eq!(reactivated_auto_rss.title.as_deref(), Some("Custom Alpha"));

    let _ = svc.feeds().archive(&created.id).await.unwrap();
    let upgraded_paused = svc
        .feeds()
        .create(
            FeedService::parse_source(pod_url).unwrap(),
            CreateFeedInput { feed_type: Some(FeedType::Podcast), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(upgraded_paused.id, created.id);
    assert_eq!(upgraded_paused.feed_type, FeedType::Podcast);
    assert_eq!(upgraded_paused.title.as_deref(), Some("Custom Alpha"));

    // 5. FeedService::update unwraps subscribeonandroid.com and pcast://, and blocks SSRF wrappers.
    let updated_soa = svc
        .feeds()
        .update(
            &upgraded_paused.id,
            UpdateFeedInput {
                url: Some(format!(
                    "https://subscribeonandroid.com/{}",
                    alt_pod_url.trim_start_matches("https://")
                )),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap();
    assert_eq!(updated_soa.url.as_str(), alt_pod_url);

    let updated_pcast = svc
        .feeds()
        .update(
            &upgraded_paused.id,
            UpdateFeedInput {
                url: Some(format!("pcast://{}", pod_url.trim_start_matches("https://"))),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap();
    assert_eq!(updated_pcast.url.as_str(), pod_url);

    for blocked in
        ["https://subscribeonandroid.com/127.0.0.1/feed.xml", "pcast://127.0.0.1/feed.xml"]
    {
        let err = svc
            .feeds()
            .update(
                &upgraded_paused.id,
                UpdateFeedInput { url: Some(blocked.to_owned()), ..UpdateFeedInput::default() },
                false,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::SsrfBlocked(_)), "expected SsrfBlocked for {blocked}");
    }
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_paused_feed_reactivation_preserves_include_shorts_and_fetch_full_content() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let rss_url = "https://longform.example.com/feed.xml";
    let yt_url = "https://www.youtube.com/feeds/videos.xml?channel_id=UCPausedShortsTest000001";
    let rss_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel><title>Longform</title><link>https://longform.example.com/</link></channel></rss>"#;
    let fetcher = MapFeedFetcher(HashMap::from([(rss_url.to_owned(), rss_xml.to_owned())]));
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Paused RSS feed with fetch_full_content = true preserves it when re-subscribed with None
    let created_rss = svc
        .feeds()
        .create(
            FeedService::parse_source(rss_url).unwrap(),
            CreateFeedInput { fetch_full_content: Some(true), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert!(created_rss.fetch_full_content);
    let _ = svc.feeds().archive(&created_rss.id).await.unwrap();
    let reactivated_rss = svc
        .feeds()
        .create(FeedService::parse_source(rss_url).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(reactivated_rss.id, created_rss.id);
    assert!(reactivated_rss.is_active);
    assert!(
        reactivated_rss.fetch_full_content,
        "re-subscribing paused RSS feed with omitted fetch_full_content must preserve true"
    );

    // Explicit feed_type: Some(FeedType::Podcast) on paused RSS clears fetch_full_content to false
    let _ = svc.feeds().archive(&created_rss.id).await.unwrap();
    let flipped_to_pod = svc
        .feeds()
        .create(
            FeedService::parse_source(rss_url).unwrap(),
            CreateFeedInput { feed_type: Some(FeedType::Podcast), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert_eq!(flipped_to_pod.feed_type, FeedType::Podcast);
    assert!(!flipped_to_pod.fetch_full_content);

    // 2. Paused YouTube feed with include_shorts = true preserves it when re-subscribed with None,
    //    while explicit Some(false) overrides it.
    let created_yt = svc
        .feeds()
        .create(
            FeedService::parse_source(yt_url).unwrap(),
            CreateFeedInput { include_shorts: Some(true), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert!(created_yt.include_shorts);
    let _ = svc.feeds().archive(&created_yt.id).await.unwrap();
    let reactivated_yt = svc
        .feeds()
        .create(FeedService::parse_source(yt_url).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(reactivated_yt.id, created_yt.id);
    assert!(
        reactivated_yt.include_shorts,
        "re-subscribing paused YouTube feed with omitted include_shorts must preserve true"
    );

    let _ = svc.feeds().archive(&created_yt.id).await.unwrap();
    let overridden_yt = svc
        .feeds()
        .create(
            FeedService::parse_source(yt_url).unwrap(),
            CreateFeedInput { include_shorts: Some(false), ..CreateFeedInput::default() },
        )
        .await
        .unwrap();
    assert!(!overridden_yt.include_shorts);

    // 3. Paused feed poisoned with placeholder title `"Share link"` resets BOTH
    //    `feed_sources.feed_title` (NULL) and `entries.title` (`feed_url`) on reactivation!
    let placeholder_url = "https://placeholder-paused.example.com/rss.xml";
    let paused_ph = db
        .feeds()
        .create(FeedType::Rss, &Url::parse(placeholder_url).unwrap(), Some("Share link"), None)
        .await
        .unwrap();
    sqlx::query("UPDATE feed_sources SET feed_title = 'Share link' WHERE collection_id = ?")
        .bind(&paused_ph.id)
        .execute(db.pool())
        .await
        .unwrap();
    sqlx::query("UPDATE entries SET title = 'Share link' WHERE id = ?")
        .bind(&paused_ph.id)
        .execute(db.pool())
        .await
        .unwrap();
    let _ = svc.feeds().archive(&paused_ph.id).await.unwrap();
    let reactivated_ph = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse(placeholder_url).unwrap(),
            crate::db::CreateFeedParams { poll_interval: 30, ..Default::default() },
        )
        .await
        .unwrap();
    assert_eq!(reactivated_ph.title, None);
    let ph_entry_title: String = sqlx::query_scalar("SELECT title FROM entries WHERE id = ?")
        .bind(&paused_ph.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(
        ph_entry_title, placeholder_url,
        "paused reactivation must not leave 'Share link' stuck in entries.title"
    );
}

#[tokio::test]
#[allow(clippy::too_many_lines)]
async fn test_podcast_directory_resolution_apple_overcast_pocketcasts_spotify_and_json_copy() {
    use std::sync::{Arc, Mutex};

    #[derive(Clone)]
    struct RecordingMapFetcher {
        responses: HashMap<String, String>,
        requested_urls: Arc<Mutex<Vec<String>>>,
    }

    impl FeedFetcher for RecordingMapFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            self.requested_urls.lock().unwrap().push(url.as_str().to_owned());
            let res = self
                .responses
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("404: {url}"));
            std::future::ready(res)
        }
    }

    let apple_feed_url = "https://feeds.example.com/apple-show.xml";
    let overcast_fallback_feed_url = "https://feeds.example.com/overcast-fallback.xml";
    let pocket_feed_url = "https://feeds.example.com/pocket-show.xml";
    let linkless_feed_url = "https://feeds.example.com/no-link-show.xml";

    let pod_xml = |title: &str, site: Option<&str>| {
        let link_tag = site.map_or_else(String::new, |s| format!("<link>{s}</link>"));
        let img_tag =
            site.map_or_else(String::new, |s| format!("<itunes:image href=\"{s}cover.jpg\"/>"));
        format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>{title}</title>
                {link_tag}
                <itunes:category text="Technology"/>
                <itunes:explicit>false</itunes:explicit>
                {img_tag}
              </channel>
            </rss>"#
        )
    };

    let itunes_ok_json = serde_json::json!({
        "resultCount": 1,
        "results": [{
            "wrapperType": "track",
            "kind": "podcast",
            "collectionId": 123_456_789_u64,
            "collectionName": "Apple Directory Show",
            "feedUrl": apple_feed_url,
            "artworkUrl600": "https://cdn.example.com/apple600.jpg"
        }]
    })
    .to_string();
    let itunes_ssrf_json = serde_json::json!({
        "resultCount": 1,
        "results": [{
            "wrapperType": "track",
            "kind": "podcast",
            "collectionId": 666_666_u64,
            "collectionName": "Evil Show",
            "feedUrl": "http://127.0.0.1:8080/internal-rss.xml"
        }]
    })
    .to_string();
    let itunes_non_podcast_json = serde_json::json!({
        "resultCount": 2,
        "results": [
            {
                "wrapperType": "artist",
                "kind": "song",
                "collectionId": 555_555_u64,
                "feedUrl": "https://wrong.example.com/artist.xml"
            },
            {
                "wrapperType": "track",
                "kind": "podcast",
                "collectionId": 777_777_u64,
                "feedUrl": "https://wrong.example.com/other-show.xml"
            }
        ]
    })
    .to_string();
    let itunes_empty_json = r#"{"resultCount":0,"results":[]}"#.to_owned();
    let itunes_malformed_json = "not valid json {{{".to_owned();

    let overcast_html = format!(
        r#"<!doctype html><html><head>
            <title>Overcast Show</title>
            <link rel="alternate" type="application/rss+xml" href="{overcast_fallback_feed_url}">
        </head><body></body></html>"#
    );
    let overcast_share_html = r#"<!doctype html><html><head>
        <title>Shared Ep</title>
        <script>if (a < b && c < d) { var fake = "<a href=/itunes999999>"; }</script>
        </head>
        <body><a href=/itunes123456789>View Podcast</a></body></html>"#
        .to_owned();
    let pocket_html = format!(
        r#"<!doctype html><html><head>
            <title>Pocket Show</title>
            <link rel="alternate" type="application/rss+xml" href="{pocket_feed_url}">
        </head><body></body></html>"#
    );
    let pocket_linkless_html = format!(
        r#"<!doctype html><html><head>
            <title>Linkless Pocket Show</title>
            <link rel="alternate" type="application/rss+xml" href="{linkless_feed_url}">
        </head><body></body></html>"#
    );
    let plain_html =
        "<!doctype html><html><head><title>Plain Page</title></head><body>Hi</body></html>"
            .to_owned();

    let requested_urls = Arc::new(Mutex::new(Vec::new()));
    let fetcher = RecordingMapFetcher {
        responses: HashMap::from([
            (
                "https://itunes.apple.com/lookup?id=123456789&entity=podcast".to_owned(),
                itunes_ok_json,
            ),
            (
                "https://itunes.apple.com/lookup?id=666666&entity=podcast".to_owned(),
                itunes_ssrf_json,
            ),
            (
                "https://itunes.apple.com/lookup?id=555555&entity=podcast".to_owned(),
                itunes_non_podcast_json,
            ),
            (
                "https://itunes.apple.com/lookup?id=444444&entity=podcast".to_owned(),
                itunes_malformed_json,
            ),
            (
                "https://itunes.apple.com/lookup?id=999999&entity=podcast".to_owned(),
                itunes_empty_json,
            ),
            (
                apple_feed_url.to_owned(),
                pod_xml("Apple Directory Show", Some("https://appleshow.example.com/")),
            ),
            ("https://overcast.fm/itunes999999".to_owned(), overcast_html),
            ("https://overcast.fm/+AAbbCCdd123".to_owned(), overcast_share_html),
            (
                overcast_fallback_feed_url.to_owned(),
                pod_xml("Overcast Fallback Show", Some("https://overcastshow.example.com/")),
            ),
            ("https://pca.st/abc123".to_owned(), pocket_html.clone()),
            ("https://pca.st/linkless".to_owned(), pocket_linkless_html),
            ("https://pocketcasts.com/podcast/show/uuid-1".to_owned(), pocket_html),
            (
                pocket_feed_url.to_owned(),
                pod_xml("Pocket Casts Show", Some("https://pocketshow.example.com/")),
            ),
            (linkless_feed_url.to_owned(), pod_xml("Linkless Show", None)),
            ("https://pca.st/no-rss".to_owned(), plain_html.clone()),
            // Plant a bogus blog feed on pca.st/feed.xml to prove directory fallback paths are NEVER probed!
            (
                "https://pca.st/feed.xml".to_owned(),
                pod_xml("Directory Blog Hijack", Some("https://pca.st/")),
            ),
            ("https://nofeed.example.com/".to_owned(), plain_html),
        ]),
        requested_urls: Arc::clone(&requested_urls),
    };

    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db.clone(), fetcher, Config::default());

    // 1. Apple Podcasts show URL (including episode `?i=...` query and slug containing `id...`)
    for apple_url in [
        "https://podcasts.apple.com/us/podcast/my-show/id123456789",
        "https://podcasts.apple.com/us/podcast/id999-episode/id123456789?i=1000654321",
    ] {
        let target = svc
            .feeds()
            .discover_feed_url_if_needed(FeedType::Rss, Url::parse(apple_url).unwrap(), true)
            .await
            .unwrap();
        assert_eq!(target.feed_type, FeedType::Podcast);
        assert_eq!(target.feed_url.as_str(), apple_feed_url);
        assert_eq!(target.discovered_title.as_deref(), Some("Apple Directory Show"));
    }

    // 2. Full FeedService::create on itunes.apple.com resolves via iTunes Lookup
    let created_apple = svc
        .feeds()
        .create(
            FeedService::parse_source(
                "https://itunes.apple.com/us/podcast/my-show/id123456789?mt=2",
            )
            .unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(created_apple.feed_type, FeedType::Podcast);
    assert_eq!(created_apple.url.as_str(), apple_feed_url);

    // 3. Apple Podcasts lookup returning private/SSRF feedUrl MUST be blocked
    let ssrf_err = svc
        .feeds()
        .create(
            FeedService::parse_source("https://podcasts.apple.com/us/podcast/evil/id666666")
                .unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap_err();
    assert!(
        matches!(ssrf_err, AppError::SsrfBlocked(_)),
        "expected SsrfBlocked, got: {ssrf_err:?}"
    );

    // 4. Empty, non-podcast/artist/wrong-collectionId, and malformed iTunes JSON fail cleanly
    for bad_apple_url in [
        "https://podcasts.apple.com/us/podcast/private/id999999",
        "https://podcasts.apple.com/us/podcast/wrong-kind/id555555",
        "https://podcasts.apple.com/us/podcast/malformed/id444444",
    ] {
        let err = svc
            .feeds()
            .create(FeedService::parse_source(bad_apple_url).unwrap(), CreateFeedInput::default())
            .await
            .unwrap_err();
        assert!(
            matches!(err, AppError::BadRequest(_)),
            "expected 400 for {bad_apple_url}: {err:?}"
        );
    }

    // 5. Overcast resolves via iTunes Lookup, HTML fallback, AND `overcast.fm/+...` share link!
    let oc_lookup = svc
        .feeds()
        .discover_feed_url_if_needed(
            FeedType::Rss,
            Url::parse("https://overcast.fm/itunes123456789").unwrap(),
            true,
        )
        .await
        .unwrap();
    assert_eq!(oc_lookup.feed_type, FeedType::Podcast);
    assert_eq!(oc_lookup.feed_url.as_str(), apple_feed_url);

    let oc_share = svc
        .feeds()
        .discover_feed_url_if_needed(
            FeedType::Rss,
            Url::parse("https://overcast.fm/+AAbbCCdd123").unwrap(),
            true,
        )
        .await
        .unwrap();
    assert_eq!(oc_share.feed_type, FeedType::Podcast);
    assert_eq!(oc_share.feed_url.as_str(), apple_feed_url);

    let oc_fallback = svc
        .feeds()
        .create(
            FeedService::parse_source("https://overcast.fm/itunes999999").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(oc_fallback.feed_type, FeedType::Podcast);
    assert_eq!(oc_fallback.url.as_str(), overcast_fallback_feed_url);
    assert_eq!(oc_fallback.site_url.as_deref(), Some("https://overcastshow.example.com/"));

    // 6. Pocket Casts resolves via HTML discovery, never leaks directory URL as `site_url` when
    //    the RSS feed omits `<link>`, and NEVER probes directory `/feed.xml` fallback paths!
    let pc_short = svc
        .feeds()
        .discover_feed_url_if_needed(
            FeedType::Rss,
            Url::parse("https://pca.st/abc123").unwrap(),
            true,
        )
        .await
        .unwrap();
    assert_eq!(pc_short.feed_type, FeedType::Podcast);
    assert_eq!(pc_short.feed_url.as_str(), pocket_feed_url);
    assert_eq!(pc_short.site_url.as_deref(), Some("https://pocketshow.example.com/"));

    let pc_linkless = svc
        .feeds()
        .discover_feed_url_if_needed(
            FeedType::Rss,
            Url::parse("https://pca.st/linkless").unwrap(),
            true,
        )
        .await
        .unwrap();
    assert_eq!(pc_linkless.feed_url.as_str(), linkless_feed_url);
    assert_eq!(
        pc_linkless.site_url, None,
        "directory discovery for feed without <link> must not leak pca.st as site_url"
    );

    let pc_web = svc
        .feeds()
        .create(
            FeedService::parse_source("https://pocketcasts.com/podcast/show/uuid-1").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap();
    assert_eq!(pc_web.feed_type, FeedType::Podcast);
    assert_eq!(pc_web.url.as_str(), pocket_feed_url);

    requested_urls.lock().unwrap().clear();
    let pc_missing_err = svc
        .feeds()
        .create(
            FeedService::parse_source("https://pca.st/no-rss").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap_err();
    assert!(matches!(pc_missing_err, AppError::BadRequest(_)));
    let probed = requested_urls.lock().unwrap().clone();
    assert!(
        !probed.iter().any(|u| u.contains("/feed.xml") || u.contains("/rss")),
        "unresolved directory page must NEVER probe directory fallback feed paths: {probed:?}"
    );

    // 7. Spotify show, episode, & localized `/intl-es/show/...` return actionable BadRequest
    for sp_url in [
        "https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk",
        "https://open.spotify.com/episode/512ojhOuo1ktJprKbVcKyQ",
        "https://open.spotify.com/intl-es/show/4rOoJ6Egrf8K2IrywzwOMk",
    ] {
        let sp_err = svc
            .feeds()
            .create(FeedService::parse_source(sp_url).unwrap(), CreateFeedInput::default())
            .await
            .unwrap_err();
        let AppError::BadRequest(msg) = sp_err else {
            panic!("expected BadRequest for {sp_url}, got: {sp_err:?}");
        };
        assert!(msg.contains("Spotify"), "got: {msg}");
        assert!(msg.contains("RSS") && msg.contains("Apple Podcasts"), "got: {msg}");
    }

    // 8. Generic HTML page with no feed reports updated RSS, Atom, or JSON copy
    let no_feed_err = svc
        .feeds()
        .create(
            FeedService::parse_source("https://nofeed.example.com/").unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap_err();
    let AppError::BadRequest(msg) = no_feed_err else {
        panic!("expected BadRequest, got: {no_feed_err:?}");
    };
    assert!(msg.contains("No RSS, Atom, or JSON feed found"), "got: {msg}");
}

#[tokio::test]
async fn test_google_podcasts_wrapper_create_update_and_itunes_lookup_rejection() {
    let vsi_url = "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/";
    let vsi_gpod = "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8?sa=X&ved=1";
    let moved_url = "https://moved.example.com/feed/podcast/";
    let moved_gpod =
        "https://podcasts.google.com/feed/aHR0cHM6Ly9tb3ZlZC5leGFtcGxlLmNvbS9mZWVkL3BvZGNhc3Qv";
    let vsi_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Very Short Introductions</title>
            <link>https://oxfordacademic.blubrry.net/</link>
            <itunes:category text="Education"/>
          </channel>
        </rss>"#;
    let itunes_wrapper_json = format!(
        r#"{{"resultCount":1,"results":[{{"kind":"podcast","collectionId":777777,"collectionName":"Wrapped Show","feedUrl":"{vsi_gpod}"}}]}}"#
    );

    let fetcher = MapFeedFetcher(HashMap::from([
        (vsi_url.to_owned(), vsi_xml.to_owned()),
        (moved_url.to_owned(), vsi_xml.to_owned()),
        (
            "https://itunes.apple.com/lookup?id=777777&entity=podcast".to_owned(),
            itunes_wrapper_json,
        ),
    ]));
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let svc = RocheService::new(db, fetcher, Config::default());

    // 1. FeedService::create unwraps podcasts.google.com/feed/<b64> and auto-detects Podcast
    let created = svc
        .feeds()
        .create(FeedService::parse_source(vsi_gpod).unwrap(), CreateFeedInput::default())
        .await
        .unwrap();
    assert_eq!(created.feed_type, FeedType::Podcast);
    assert_eq!(created.url.as_str(), vsi_url);

    // 2. FeedService::update unwraps Google Podcasts wrapper and blocks malformed / SSRF targets
    let updated = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput { url: Some(moved_gpod.to_owned()), ..UpdateFeedInput::default() },
            false,
        )
        .await
        .unwrap();
    assert_eq!(updated.url.as_str(), moved_url);

    let malformed_err = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput {
                url: Some("https://podcasts.google.com/feed/!!!".to_owned()),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap_err();
    assert!(matches!(malformed_err, AppError::BadRequest(_)), "got: {malformed_err:?}");

    let ssrf_err = svc
        .feeds()
        .update(
            &created.id,
            UpdateFeedInput {
                url: Some(
                    "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA"
                        .to_owned(),
                ),
                ..UpdateFeedInput::default()
            },
            false,
        )
        .await
        .unwrap_err();
    assert!(matches!(ssrf_err, AppError::SsrfBlocked(_)), "got: {ssrf_err:?}");

    // 3. iTunes Lookup returning a podcasts.google.com/feed/... wrapper URL is rejected cleanly
    let wrapper_lookup_err = svc
        .feeds()
        .create(
            FeedService::parse_source("https://podcasts.apple.com/us/podcast/wrapped/id777777")
                .unwrap(),
            CreateFeedInput::default(),
        )
        .await
        .unwrap_err();
    assert!(matches!(wrapper_lookup_err, AppError::BadRequest(_)), "got: {wrapper_lookup_err:?}");
}
