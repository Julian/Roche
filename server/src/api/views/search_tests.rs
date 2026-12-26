#![allow(clippy::unwrap_used, clippy::too_many_lines)]

use axum::{
    body::{Body, to_bytes},
    http::{Request, StatusCode, header},
};
use roche_core::{UtcDateTime, identity::WANT_TO_READ_COLLECTION_ID, simulcast::EntryLinkOrigin};
use serde_json::Value;
use tower::ServiceExt as _;
use url::Url;

use crate::{
    api::ApiRoutes,
    config::Config,
    db::{
        ContentType, CreateFeedParams, Db, FeedType, ItemFilter, ManualItemInput, NewItem,
        SortOrder, UpdateFeedParams, UpsertEntryInput,
    },
    domain::{ConsumptionStatus, EntryKind, ItemSortField},
    ingest::OfflineFeedFetcher,
    service::{RankedCollectionFilter, RocheService, create_device_token},
};

async fn get_json_with_headers(
    app: axum::Router,
    auth: &str,
    uri: &str,
    extra_headers: &[(&str, &str)],
) -> Value {
    let mut builder = Request::builder().method("GET").uri(uri).header(header::AUTHORIZATION, auth);
    for &(name, value) in extra_headers {
        builder = builder.header(name, value);
    }
    let mut req = builder.body(Body::empty()).unwrap();
    if !extra_headers.is_empty() {
        req.extensions_mut().insert(axum::extract::ConnectInfo(std::net::SocketAddr::from((
            [127, 0, 0, 1],
            44321,
        ))));
    }
    let resp = app.oneshot(req).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK, "GET {uri} failed");
    let bytes = to_bytes(resp.into_body(), usize::MAX).await.unwrap();
    serde_json::from_slice(&bytes).unwrap()
}

async fn get_json(app: axum::Router, auth: &str, uri: &str) -> Value {
    get_json_with_headers(app, auth, uri, &[]).await
}

#[tokio::test]
async fn inbox_search_ranks_feed_title_hits_above_many_body_html_mentions_and_paginates_stably() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    let target_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://quantum-digest.example.com/rss.xml").unwrap(),
            Some("Quantum Digest"),
            None,
        )
        .await
        .unwrap();
    let noise_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://general-news.example.com/rss.xml").unwrap(),
            Some("General News"),
            None,
        )
        .await
        .unwrap();

    // 30 body-only mentions of "Quantum Digest" across another feed.
    for idx in 0..30usize {
        let published =
            UtcDateTime::parse_rfc3339(&format!("2026-06-{:02}T12:00:00Z", (idx % 28) + 1))
                .unwrap();
        let item = items
            .create(&NewItem {
                feed_id: Some(&noise_feed.id),
                title: &format!("Weekly Link Roundup #{idx}"),
                url: &Url::parse(&format!("https://general-news.example.com/post-{idx}")).unwrap(),
                author: Some("Staff"),
                published_at: Some(published),
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        items
            .save_extracted_content_html_if_empty(
                &item.id,
                "<p>We highly recommend reading Quantum Digest; Quantum Digest covers physics.</p>",
            )
            .await
            .unwrap();
    }

    // 2 articles published by "Quantum Digest" that do NOT mention "Quantum Digest" in their text.
    let older_feed_item = items
        .create(&NewItem {
            feed_id: Some(&target_feed.id),
            title: "Error Correction Milestones",
            url: &Url::parse("https://quantum-digest.example.com/a").unwrap(),
            author: Some("Alice"),
            published_at: Some(UtcDateTime::parse_rfc3339("2026-05-01T10:00:00Z").unwrap()),
            summary: Some("Surface codes in silicon."),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let newer_feed_item = items
        .create(&NewItem {
            feed_id: Some(&target_feed.id),
            title: "Cryogenic Interconnects",
            url: &Url::parse("https://quantum-digest.example.com/b").unwrap(),
            author: Some("Bob"),
            published_at: Some(UtcDateTime::parse_rfc3339("2026-05-15T10:00:00Z").unwrap()),
            summary: Some("Photonic links between fridges."),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Multi-page pagination stability (`page=1..=3`, `per_page=10`): zero duplicates, exact order.
    let mut seen_ids = std::collections::HashSet::new();
    let mut paged_ids = Vec::new();
    for page_num in 1..=3usize {
        let p = items
            .list_filtered_page(&ItemFilter {
                search: Some("Quantum Digest".to_owned()),
                page: Some(page_num),
                per_page: Some(10),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(p.items.len(), 10);
        assert!(p.has_more);
        for it in p.items {
            assert!(seen_ids.insert(it.id.clone()), "duplicate item across pages: {}", it.id);
            paged_ids.push(it.id);
        }
    }
    assert_eq!(paged_ids.len(), 30);
    assert_eq!(paged_ids[0], newer_feed_item.id);
    assert_eq!(paged_ids[1], older_feed_item.id);

    // Direct title match joins Tier 0 ahead of feed-title-only items, and both stay above all
    // 30 body-only HTML mentions.
    let title_hit = items
        .create(&NewItem {
            feed_id: Some(&noise_feed.id),
            title: "Quantum Digest Annual Review",
            url: &Url::parse("https://general-news.example.com/review").unwrap(),
            author: Some("Carol"),
            published_at: Some(UtcDateTime::parse_rfc3339("2026-04-01T10:00:00Z").unwrap()),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let with_title = items
        .list_filtered_page(&ItemFilter {
            search: Some("Quantum Digest".to_owned()),
            per_page: Some(10),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(with_title.items[0].id, title_hit.id);
    assert_eq!(with_title.items[1].id, newer_feed_item.id);
    assert_eq!(with_title.items[2].id, older_feed_item.id);

    // Reversed relevance order (`SortOrder::Asc`) places body mentions before Tier 0 hits.
    let asc_page = items
        .list_filtered_page(&ItemFilter {
            search: Some("Quantum Digest".to_owned()),
            sort: Some(ItemSortField::Relevance),
            order: Some(SortOrder::Asc),
            per_page: Some(100),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(asc_page.items.len(), 33);
    assert_eq!(asc_page.items.last().unwrap().id, title_hit.id);
    assert!(asc_page.items[..30].iter().all(|it| it.id != newer_feed_item.id
        && it.id != older_feed_item.id
        && it.id != title_hit.id));
}

#[tokio::test]
async fn inbox_search_handles_cross_field_granularity_unicode_and_simulcast_shadowing() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let items = db.items();

    // Cross-field query: "Stratechery Apple" ranks feed+title ahead of feed+body footnote,
    // which ranks ahead of unrelated body-only mentions, which ranks ahead of tag-only.
    let strat_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://stratechery.example.com/rss").unwrap(),
            Some("Stratechery"),
            None,
        )
        .await
        .unwrap();
    let other_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://other.example.com/rss").unwrap(),
            Some("Random Notes"),
            None,
        )
        .await
        .unwrap();

    let feed_title_item = items
        .create(&NewItem {
            feed_id: Some(&strat_feed.id),
            title: "Apple Services Margin",
            url: &Url::parse("https://stratechery.example.com/apple").unwrap(),
            author: Some("Ben"),
            published_at: Some(UtcDateTime::parse_rfc3339("2026-05-01T10:00:00Z").unwrap()),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let feed_body_item = items
        .create(&NewItem {
            feed_id: Some(&strat_feed.id),
            title: "Semiconductor Supply Chains",
            url: &Url::parse("https://stratechery.example.com/chips").unwrap(),
            author: Some("Ben"),
            published_at: Some(UtcDateTime::parse_rfc3339("2026-06-01T10:00:00Z").unwrap()),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    items
        .save_extracted_content_html_if_empty(
            &feed_body_item.id,
            "<p>Footnote: Apple is TSMC's largest customer.</p>",
        )
        .await
        .unwrap();
    let body_item = items
        .create(&NewItem {
            feed_id: Some(&other_feed.id),
            title: "Weekend Links",
            url: &Url::parse("https://other.example.com/links").unwrap(),
            author: None,
            published_at: Some(UtcDateTime::parse_rfc3339("2026-06-15T10:00:00Z").unwrap()),
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    items
        .save_extracted_content_html_if_empty(
            &body_item.id,
            "<p>A passing mention of Stratechery and Apple in a long link post.</p>",
        )
        .await
        .unwrap();
    let (tag_only_item, _) = items
        .save_manual_input_with_tags(&ManualItemInput {
            url: &Url::parse("https://manual.example.com/tagged").unwrap(),
            title: "Unrelated Essay",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &["Stratechery".to_owned(), "Apple".to_owned()],
        })
        .await
        .unwrap();

    let cross_results = items
        .list_filtered(&ItemFilter {
            search: Some("Stratechery Apple".to_owned()),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(
        cross_results.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![
            feed_title_item.id.as_str(),
            feed_body_item.id.as_str(),
            body_item.id.as_str(),
            tag_only_item.id.as_str(),
        ]
    );

    // Unicode / diacritic feed-title and tag matching.
    let cafe_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://cafe.example.com/rss").unwrap(),
            Some("Café Chronique"),
            None,
        )
        .await
        .unwrap();
    let cafe_item = items
        .create(&NewItem {
            feed_id: Some(&cafe_feed.id),
            title: "Morning Dispatch",
            url: &Url::parse("https://cafe.example.com/1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    for q in ["cafe", "Cafe\u{0301}", "CAFÉ"] {
        let hits = items
            .list_filtered(&ItemFilter { search: Some(q.to_owned()), ..Default::default() })
            .await
            .unwrap();
        assert_eq!(hits.len(), 1, "expected match for {q:?}");
        assert_eq!(hits[0].id, cafe_item.id);
    }

    // Simulcast global shadowing consistency AND `search_link_candidates` feed-title/cross-field.
    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://pod.example.com/tech.xml").unwrap(),
            Some("Daily Tech Audio"),
            None,
        )
        .await
        .unwrap();
    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCdailytech").unwrap(),
            Some("Daily Tech Video"),
            None,
        )
        .await
        .unwrap();
    let pod_ep = items
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Episode 42",
            url: &Url::parse("https://pod.example.com/ep42").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let yt_vid = items
        .create(&NewItem {
            feed_id: Some(&yt_feed.id),
            title: "Episode 42",
            url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();

    // Before linking: `search_link_candidates` finds `yt_vid` via cross-field feed + title query.
    let link_cands = db
        .simulcast()
        .search_link_candidates(&pod_ep.id, Some("Daily Video 42"), 10)
        .await
        .unwrap();
    assert_eq!(link_cands.len(), 1);
    assert_eq!(link_cands[0].entry_id, yt_vid.id);

    db.simulcast()
        .link_entries(&pod_ep.id, &yt_vid.id, EntryLinkOrigin::Manual, None)
        .await
        .unwrap();

    // Searching "Daily Tech Video" matches ONLY `yt_vid` (not falsely shadowed by `pod_ep`).
    let yt_search = items
        .list_filtered(&ItemFilter {
            search: Some("Daily Tech Video".to_owned()),
            inbox_only: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(yt_search.len(), 1);
    assert_eq!(yt_search[0].id, yt_vid.id);

    // Searching "Daily Tech" matches BOTH feeds, so podcast primary shadows YouTube sibling once.
    let shared_search = items
        .list_filtered(&ItemFilter {
            search: Some("Daily Tech".to_owned()),
            inbox_only: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(shared_search.len(), 1);
    assert_eq!(shared_search[0].id, pod_ep.id);
}

#[tokio::test]
async fn untitled_feeds_punctuation_c_plus_plus_wildcards_and_nfd_behave_cleanly() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());

    let untitled_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://untitled.example.com/rss.xml?a=1&copy=2").unwrap(),
            None,
            None,
        )
        .await
        .unwrap();
    let cooking_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://cooking.example.com/rss.xml").unwrap(),
            Some("Cooking Gazette"),
            None,
        )
        .await
        .unwrap();
    let math_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://math.example.com/rss.xml").unwrap(),
            Some("Research $O(n)$ & C++"),
            None,
        )
        .await
        .unwrap();
    let nfd_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://cafes.example.com/rss.xml").unwrap(),
            Some("Cafés & Résumé Weekly"),
            None,
        )
        .await
        .unwrap();

    let untitled_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&untitled_feed.id),
            title: "Plain Unrelated Note",
            url: &Url::parse("https://untitled.example.com/post").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let cooking_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&cooking_feed.id),
            title: "Sourdough Hydration",
            url: &Url::parse("https://cooking.example.com/bread").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let math_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&math_feed.id),
            title: "Asymptotic Bounds",
            url: &Url::parse("https://math.example.com/bounds").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let nfd_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&nfd_feed.id),
            title: "Writing a Résumé",
            url: &Url::parse("https://cafes.example.com/resume").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    for id in [&untitled_item.id, &cooking_item.id, &math_item.id, &nfd_item.id] {
        db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, id, None).await.unwrap();
        db.catalog().log_consumption(id, ConsumptionStatus::Consumed, None, None).await.unwrap();
    }
    // Re-attach to Want (logging Consumed detaches Want).
    for id in [&untitled_item.id, &cooking_item.id, &math_item.id, &nfd_item.id] {
        db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, id, None).await.unwrap();
    }

    // 1. Untitled feed MUST NOT flood Inbox, Want, Diary, or Simulcast on URL parts.
    for url_part in ["rss", "xml", "https", "com"] {
        assert!(
            db.items()
                .list_filtered(&ItemFilter {
                    search: Some(url_part.to_owned()),
                    ..Default::default()
                })
                .await
                .unwrap()
                .is_empty(),
            "untitled feed polluted inbox on {url_part:?}"
        );
        assert!(
            db.catalog().search_want_entries(url_part, 10).await.unwrap().is_empty(),
            "untitled feed polluted want entries on {url_part:?}"
        );
        assert!(
            db.catalog().search_diary_logs(url_part, 10).await.unwrap().is_empty(),
            "untitled feed polluted diary logs on {url_part:?}"
        );
    }
    // `load_primary_feed_titles_for_entries` skips untitled feeds (never returns URL or `&copy=2` -> `©=2`).
    let untitled_titles = db
        .catalog()
        .load_primary_feed_titles_for_entries(std::slice::from_ref(&untitled_item.id))
        .await
        .unwrap();
    assert!(!untitled_titles.contains_key(&untitled_item.id));

    // 2. "C++" and "O(n)" match ONLY `math_item` and NEVER falsely match "Cooking Gazette".
    for q in ["C++", "O(n)"] {
        let inbox_hits = db
            .items()
            .list_filtered(&ItemFilter { search: Some(q.to_owned()), ..Default::default() })
            .await
            .unwrap();
        assert_eq!(
            inbox_hits.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![math_item.id.as_str()],
            "inbox mismatch for {q:?}"
        );
        let want_hits = db.catalog().search_want_entries(q, 10).await.unwrap();
        assert_eq!(
            want_hits.iter().map(|w| w.entry.id.as_str()).collect::<Vec<_>>(),
            vec![math_item.id.as_str()],
            "want mismatch for {q:?}"
        );
        let diary_hits = db.catalog().search_diary_logs(q, 10).await.unwrap();
        assert_eq!(
            diary_hits.iter().map(|d| d.entry.id.as_str()).collect::<Vec<_>>(),
            vec![math_item.id.as_str()],
            "diary mismatch for {q:?}"
        );
    }

    // 3. NFD decomposed Unicode works across Feeds, Inbox, Catalog, Want, and Diary.
    for nfd_q in ["Re\u{0301}sume\u{0301}", "Cafe\u{0301}s"] {
        let ws = service.search_workspace(nfd_q, 10).await.unwrap();
        assert_eq!(ws.feeds.len(), 1, "feeds NFD miss for {nfd_q:?}");
        assert_eq!(ws.feeds[0].id, nfd_feed.id);
        assert!(ws.inbox_items.iter().any(|i| i.id == nfd_item.id), "inbox NFD miss for {nfd_q:?}");
        assert!(
            ws.want_entries.iter().any(|w| w.entry.id == nfd_item.id),
            "want NFD miss for {nfd_q:?}"
        );
        assert!(
            ws.diary_logs.iter().any(|d| d.entry.id == nfd_item.id),
            "diary NFD miss for {nfd_q:?}"
        );
    }
    let catalog_nfd =
        db.catalog().search_entries(Some("Re\u{0301}sume\u{0301}"), None, 10).await.unwrap();
    assert!(catalog_nfd.iter().any(|e| e.id == nfd_item.id));

    // 4. Punctuation-only and SQL LIKE wildcard queries fail closed without matching unrelated rows.
    for q in ["/", ":", "://", ".", "-", "\"\"", "#\"#\"", "%", "_", "\\", "100% real_deal \\ test"]
    {
        let ws = service.search_workspace(q, 10).await.unwrap();
        assert!(ws.feeds.is_empty(), "feeds matched {q:?}");
        assert!(ws.catalog_entries.is_empty(), "catalog matched {q:?}");
        assert!(ws.collections.is_empty(), "collections matched {q:?}");
        assert!(ws.want_entries.is_empty(), "want matched {q:?}");
        assert!(ws.inbox_items.is_empty(), "inbox matched {q:?}");
        assert!(ws.diary_logs.is_empty(), "diary matched {q:?}");
    }
}

#[tokio::test]
async fn want_diary_cross_field_and_list_detail_compared_vs_uncompared_parity() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());

    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://sysjournal.example.com/rss.xml").unwrap(),
            Some("Systems $O(n)$ Journal"),
            None,
        )
        .await
        .unwrap();

    // Two identical-pattern pairs: one compared, one uncompared, to prove strict parity!
    let cmp_rust = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Stabilizing Rust Async Closures",
            url: &Url::parse("https://sysjournal.example.com/rust-cmp").unwrap(),
            author: Some("Édith Piaf"),
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let uncmp_rust = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Stabilizing Rust Async Closures II",
            url: &Url::parse("https://sysjournal.example.com/rust-uncmp").unwrap(),
            author: Some("Édith Piaf"),
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let cmp_cafe = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "CAFÉ DAILY REPORT",
            url: &Url::parse("https://cafe.example.com/cmp").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let uncmp_cafe = db
        .items()
        .create(&NewItem {
            feed_id: None,
            title: "CAFÉ DAILY EDITION",
            url: &Url::parse("https://cafe.example.com/uncmp").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Cross-field Want & Diary search: feed title + entry title ("Systems Closures") AND
    // feed title + diary notes ("Systems favorite").
    db.catalog()
        .add_collection_entry(WANT_TO_READ_COLLECTION_ID, &cmp_rust.id, None)
        .await
        .unwrap();
    let want_cross = db.catalog().search_want_entries("Systems Closures", 10).await.unwrap();
    assert_eq!(want_cross.len(), 1);
    assert_eq!(want_cross[0].entry.id, cmp_rust.id);

    db.catalog()
        .log_consumption(&cmp_rust.id, ConsumptionStatus::Consumed, Some("my favorite essay"), None)
        .await
        .unwrap();
    let diary_cross_title = db.catalog().search_diary_logs("Systems Closures", 10).await.unwrap();
    assert_eq!(diary_cross_title.len(), 1);
    assert_eq!(diary_cross_title[0].entry.id, cmp_rust.id);
    let diary_cross_notes = db.catalog().search_diary_logs("Systems favorite", 10).await.unwrap();
    assert_eq!(diary_cross_notes.len(), 1);
    assert_eq!(diary_cross_notes[0].entry.id, cmp_rust.id);

    // Star all 4 items and compare ONLY `cmp_rust` vs `cmp_cafe`, leaving `uncmp_*` uncompared.
    for id in [&cmp_rust.id, &uncmp_rust.id, &cmp_cafe.id, &uncmp_cafe.id] {
        db.items().toggle_star(id).await.unwrap();
    }
    db.catalog()
        .append_comparison(None, &[vec![cmp_rust.id.clone()], vec![cmp_cafe.id.clone()]], None)
        .await
        .unwrap();

    // Non-contiguous multi-word, `#`-prefixed, non-ASCII creator, and feed-title queries must all
    // return BOTH compared AND uncompared matching entries identically.
    for q in ["rust closures", "#rust", "édith", "#édith", "Systems O(n) Journal"] {
        let page = service
            .catalog()
            .get_ranked_collection_page(
                "starred",
                false,
                &RankedCollectionFilter { query: Some(q), ..Default::default() },
                1,
                50,
                true,
            )
            .await
            .unwrap();
        let ids: Vec<&str> = page.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
        assert_eq!(ids.len(), 2, "parity mismatch on starred query {q:?}: {ids:?}");
        assert!(ids.contains(&cmp_rust.id.as_str()));
        assert!(ids.contains(&uncmp_rust.id.as_str()));
    }

    // Non-ASCII substring ("afé") and diacritic-folded ("cafe") match BOTH compared & uncompared.
    for q in ["afé", "cafe"] {
        let page = service
            .catalog()
            .get_ranked_collection_page(
                "starred",
                false,
                &RankedCollectionFilter { query: Some(q), ..Default::default() },
                1,
                50,
                true,
            )
            .await
            .unwrap();
        let ids: Vec<&str> = page.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
        assert_eq!(ids.len(), 2, "parity mismatch on cafe query {q:?}: {ids:?}");
        assert!(ids.contains(&cmp_cafe.id.as_str()));
        assert!(ids.contains(&uncmp_cafe.id.as_str()));
    }
}

#[tokio::test]
async fn workspace_search_prevents_catalog_starvation_and_tracks_has_more() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());

    let feed1 = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://horizon1.example.com/rss").unwrap(),
            Some("Horizon Alpha Feed"),
            None,
        )
        .await
        .unwrap();
    let feed2 = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://horizon2.example.com/rss").unwrap(),
            Some("Horizon Beta Podcast"),
            None,
        )
        .await
        .unwrap();
    let book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            id: Some("book-horizon-1".to_owned()),
            kind: Some(EntryKind::Book),
            title: "Horizon Zero Dawn Artbook".to_owned(),
            creators: vec!["Guerrilla".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    assert_ne!(feed1.id, feed2.id);

    // With `limit = 1`, SQL excludes subscribed feeds BEFORE LIMIT so the book is NOT starved!
    let ws = service.search_workspace("Horizon", 1).await.unwrap();
    assert_eq!(ws.feeds.len(), 1);
    assert!(ws.feeds_has_more);
    assert_eq!(ws.catalog_entries.len(), 1);
    assert_eq!(ws.catalog_entries[0].id, book.id);
    assert!(!ws.catalog_entries_has_more);
}

#[tokio::test]
async fn search_rich_queues_diary_and_list_detail_api_hydrate_feeds_security_and_feed_titles() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let token = create_device_token(db.auth(), "feed-search-api-test", 32).await.unwrap();
    let auth = format!("Bearer {token}");
    let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

    let rss_feed = db
        .feeds()
        .create_with_params(
            FeedType::Rss,
            &Url::parse("https://math-blog.example.com/rss.xml").unwrap(),
            CreateFeedParams {
                title: Some("Research $O(n)$ Pod"),
                description: Some("Notes on $x^2$ complexity"),
                site_url: Some("https://math-blog.example.com/"),
                thumbnail_url: Some("http://math-blog.example.com/icon.png"),
                poll_interval: 30,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let ssrf_feed = db
        .feeds()
        .create_with_params(
            FeedType::Podcast,
            &Url::parse("https://sub-pod.example.com/rss.xml").unwrap(),
            CreateFeedParams {
                title: Some("Subscribed Pod"),
                description: Some("Weekly podcast"),
                thumbnail_url: Some("http://127.0.0.1/secret.png"),
                poll_interval: 30,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let paused_yt = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCpodarchive")
                .unwrap(),
            Some("Paused Pod Channel"),
            None,
        )
        .await
        .unwrap();
    db.feeds()
        .update_with_options(
            &paused_yt.id,
            UpdateFeedParams { is_active: Some(false), ..UpdateFeedParams::default() },
        )
        .await
        .unwrap();

    let manual_pod = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            id: Some("manual-pod-search-1".to_owned()),
            kind: Some(EntryKind::Podcast),
            title: "Manual Pod Show".to_owned(),
            creators: vec!["Host".to_owned()],
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let queued_article = db
        .items()
        .create(&NewItem {
            feed_id: Some(&rss_feed.id),
            title: "Queued Paper Pod",
            url: &Url::parse("https://math-blog.example.com/queued").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.catalog()
        .add_collection_entry(WANT_TO_READ_COLLECTION_ID, &queued_article.id, None)
        .await
        .unwrap();
    db.items().toggle_star(&queued_article.id).await.unwrap();

    let diary_article = db
        .items()
        .create(&NewItem {
            feed_id: Some(&rss_feed.id),
            title: "Finished Paper Pod",
            url: &Url::parse("https://math-blog.example.com/done").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.catalog()
        .log_consumption(&diary_article.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();

    // 1. Blank rich search returns empty feeds & entry_feed_titles.
    let empty_json = get_json(app.clone(), &auth, "/api/v1/search/rich?q=").await;
    assert_eq!(empty_json["results"]["feeds"], serde_json::json!([]));
    assert_eq!(empty_json["entry_feed_titles"], serde_json::json!({}));

    // 2. Non-empty rich search under `X-Forwarded-Proto: https`:
    //    - upgrades default-port `http://` feed thumbnail to `https://`
    //    - strips loopback SSRF `feed.thumbnail_url` to `null`
    //    - exposes `entry_feed_titles` and `reader_item_ids` for catalog/want/diary rows
    let rich_json = get_json_with_headers(
        app.clone(),
        &auth,
        "/api/v1/search/rich?q=Pod",
        &[("X-Forwarded-Proto", "https")],
    )
    .await;
    let feed_rows = rich_json["results"]["feeds"].as_array().unwrap();
    let feed_ids: Vec<&str> = feed_rows.iter().filter_map(|f| f["id"].as_str()).collect();
    assert_eq!(feed_ids.len(), 3);
    assert_eq!(feed_ids.last().copied(), Some(paused_yt.id.as_str()));

    let rss_row = feed_rows.iter().find(|f| f["id"] == rss_feed.id).unwrap();
    assert_eq!(rss_row["title"], "Research $O(n)$ Pod");
    assert_eq!(rss_row["description"], "Notes on x^2 complexity");
    assert_eq!(rss_row["thumbnail_url"], "https://math-blog.example.com/icon.png");
    let ssrf_row = feed_rows.iter().find(|f| f["id"] == ssrf_feed.id).unwrap();
    assert!(ssrf_row["thumbnail_url"].is_null(), "SSRF thumbnail_url must be stripped");

    assert_eq!(rich_json["title_plain"][&rss_feed.id], "Research O(n) Pod");
    assert!(rich_json["title_html"][&rss_feed.id].is_string());
    assert!(
        rich_json["favicon_candidates"][&rss_feed.id].as_array().is_some_and(|arr| !arr.is_empty())
    );
    assert_eq!(rich_json["entry_feed_titles"][&queued_article.id], "Research O(n) Pod");
    assert_eq!(rich_json["entry_feed_titles"][&diary_article.id], "Research O(n) Pod");
    assert!(
        rich_json["reader_item_ids"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(Value::as_str)
            .any(|id| id == diary_article.id.as_str())
    );

    let catalog_ids: Vec<&str> = rich_json["results"]["catalog_entries"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|e| e["id"].as_str())
        .collect();
    assert!(catalog_ids.contains(&manual_pod.id.as_str()));
    assert!(!catalog_ids.contains(&rss_feed.id.as_str()));
    assert!(!catalog_ids.contains(&ssrf_feed.id.as_str()));
    assert!(!catalog_ids.contains(&paused_yt.id.as_str()));

    let subscribed_ids: Vec<&str> = rich_json["subscribed_feed_ids"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(Value::as_str)
        .collect();
    assert!(subscribed_ids.contains(&ssrf_feed.id.as_str()));
    assert!(subscribed_ids.contains(&rss_feed.id.as_str()));
    assert!(subscribed_ids.contains(&paused_yt.id.as_str()));
    assert!(!subscribed_ids.contains(&manual_pod.id.as_str()));

    // 3. `/api/v1/catalog/queues` hydrates `entry_feed_titles` with math-stripped feed titles.
    let queues_json = get_json(app.clone(), &auth, "/api/v1/catalog/queues").await;
    assert_eq!(queues_json["entry_feed_titles"][&queued_article.id], "Research O(n) Pod");

    // 4. `/api/v1/catalog/diary/page` hydrates `entry_feed_titles` with math-stripped feed titles.
    let diary_json = get_json(app.clone(), &auth, "/api/v1/catalog/diary/page").await;
    assert_eq!(diary_json["entry_feed_titles"][&diary_article.id], "Research O(n) Pod");

    // 5. `/api/v1/catalog/lists/starred/detail` hydrates `entry_feed_titles`.
    let list_json = get_json(app, &auth, "/api/v1/catalog/lists/starred/detail").await;
    assert_eq!(list_json["entry_feed_titles"][&queued_article.id], "Research O(n) Pod");
}

#[tokio::test]
async fn ai_safety_word_boundary_prevents_daily_feed_false_positives_across_surfaces() {
    let db = Db::connect("sqlite::memory:").await.unwrap();

    let daily_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://daily-tech.example.com/rss.xml").unwrap(),
            Some("Daily Tech Audio"),
            None,
        )
        .await
        .unwrap();
    let ai_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://ai-weekly.example.com/rss.xml").unwrap(),
            Some("AI Weekly"),
            None,
        )
        .await
        .unwrap();
    let anchor_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://anchor.example.com/rss.xml").unwrap(),
            Some("Other Dispatch"),
            None,
        )
        .await
        .unwrap();

    let food_safety = db
        .items()
        .create(&NewItem {
            feed_id: Some(&daily_feed.id),
            title: "Food Safety Standards",
            url: &Url::parse("https://daily-tech.example.com/food").unwrap(),
            author: None,
            published_at: None,
            summary: Some("Kitchen temperature checklists."),
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let ai_safety = db
        .items()
        .create(&NewItem {
            feed_id: Some(&ai_feed.id),
            title: "Alignment Safety Benchmarks",
            url: &Url::parse("https://ai-weekly.example.com/safety").unwrap(),
            author: None,
            published_at: None,
            summary: Some("Evaluating frontier model guardrails."),
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let anchor_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&anchor_feed.id),
            title: "Anchor Episode",
            url: &Url::parse("https://anchor.example.com/anchor").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    for id in [&food_safety.id, &ai_safety.id] {
        db.catalog().log_consumption(id, ConsumptionStatus::Consumed, None, None).await.unwrap();
        db.catalog().add_collection_entry(WANT_TO_READ_COLLECTION_ID, id, None).await.unwrap();
    }

    let inbox_hits = db
        .items()
        .list_filtered(&ItemFilter { search: Some("AI safety".to_owned()), ..Default::default() })
        .await
        .unwrap();
    assert_eq!(
        inbox_hits.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
        vec![ai_safety.id.as_str()]
    );

    let want_hits = db.catalog().search_want_entries("AI safety", 10).await.unwrap();
    assert_eq!(
        want_hits.iter().map(|w| w.entry.id.as_str()).collect::<Vec<_>>(),
        vec![ai_safety.id.as_str()]
    );

    let diary_hits = db.catalog().search_diary_logs("AI safety", 10).await.unwrap();
    assert_eq!(
        diary_hits.iter().map(|d| d.entry.id.as_str()).collect::<Vec<_>>(),
        vec![ai_safety.id.as_str()]
    );

    let link_hits = db
        .simulcast()
        .search_link_candidates(&anchor_item.id, Some("AI safety"), 10)
        .await
        .unwrap();
    assert_eq!(
        link_hits.iter().map(|c| c.entry_id.as_str()).collect::<Vec<_>>(),
        vec![ai_safety.id.as_str()]
    );
}

#[tokio::test]
async fn quoted_punctuation_phrase_and_cross_field_list_detail_match_compared_and_uncompared() {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let service = RocheService::new(db.clone(), OfflineFeedFetcher, Config::default());
    let token = create_device_token(db.auth(), "round2-search-test", 32).await.unwrap();
    let auth = format!("Bearer {token}");
    let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

    let cafes_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://cafes-resume.example.com/rss.xml").unwrap(),
            Some("Cafés & Résumé Weekly"),
            None,
        )
        .await
        .unwrap();
    let quantum_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://quantum.example.com/rss.xml").unwrap(),
            Some("Quantum Digest"),
            None,
        )
        .await
        .unwrap();
    let general_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://general.example.com/rss.xml").unwrap(),
            Some("General News"),
            None,
        )
        .await
        .unwrap();

    // Quoted punctuation phrase entries (compared + uncompared) inside "Cafés & Résumé Weekly".
    let cmp_cafe = db
        .items()
        .create(&NewItem {
            feed_id: Some(&cafes_feed.id),
            title: "Morning Notes I",
            url: &Url::parse("https://cafes-resume.example.com/1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let uncmp_cafe = db
        .items()
        .create(&NewItem {
            feed_id: Some(&cafes_feed.id),
            title: "Morning Notes II",
            url: &Url::parse("https://cafes-resume.example.com/2").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // Cross-field "Quantum Milestones" entries (compared + uncompared) + negative controls.
    let cmp_quantum = db
        .items()
        .create(&NewItem {
            feed_id: Some(&quantum_feed.id),
            title: "Error Correction Milestones",
            url: &Url::parse("https://quantum.example.com/1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let uncmp_quantum = db
        .items()
        .create(&NewItem {
            feed_id: Some(&quantum_feed.id),
            title: "Photonic Interconnect Milestones",
            url: &Url::parse("https://quantum.example.com/2").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let quantum_other_title = db
        .items()
        .create(&NewItem {
            feed_id: Some(&quantum_feed.id),
            title: "Cryogenic Cooling Basics",
            url: &Url::parse("https://quantum.example.com/3").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let general_milestones = db
        .items()
        .create(&NewItem {
            feed_id: Some(&general_feed.id),
            title: "Bridge Construction Milestones",
            url: &Url::parse("https://general.example.com/1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    for id in [
        &cmp_cafe.id,
        &uncmp_cafe.id,
        &cmp_quantum.id,
        &uncmp_quantum.id,
        &quantum_other_title.id,
        &general_milestones.id,
    ] {
        db.items().toggle_star(id).await.unwrap();
    }
    db.catalog()
        .log_consumption(&cmp_cafe.id, ConsumptionStatus::Consumed, None, None)
        .await
        .unwrap();
    db.catalog()
        .add_collection_entry(WANT_TO_READ_COLLECTION_ID, &cmp_cafe.id, None)
        .await
        .unwrap();
    db.catalog()
        .append_comparison(
            None,
            &[
                vec![cmp_quantum.id.clone()],
                vec![cmp_cafe.id.clone()],
                vec![general_milestones.id.clone()],
            ],
            None,
        )
        .await
        .unwrap();

    // 1. Quoted phrase with standalone punctuation matches across Feeds, Inbox, Want, Diary, and List Detail.
    let phrase_q = "\"Cafés & Résumé\"";
    let feed_hits = db.feeds().search(phrase_q, 10).await.unwrap();
    assert_eq!(
        feed_hits.iter().map(|f| f.id.as_str()).collect::<Vec<_>>(),
        vec![cafes_feed.id.as_str()]
    );

    let inbox_phrase = db
        .items()
        .list_filtered(&ItemFilter { search: Some(phrase_q.to_owned()), ..Default::default() })
        .await
        .unwrap();
    let inbox_phrase_ids: Vec<&str> = inbox_phrase.iter().map(|i| i.id.as_str()).collect();
    assert_eq!(inbox_phrase_ids.len(), 2);
    assert!(inbox_phrase_ids.contains(&cmp_cafe.id.as_str()));
    assert!(inbox_phrase_ids.contains(&uncmp_cafe.id.as_str()));

    let want_phrase = db.catalog().search_want_entries(phrase_q, 10).await.unwrap();
    assert_eq!(
        want_phrase.iter().map(|w| w.entry.id.as_str()).collect::<Vec<_>>(),
        vec![cmp_cafe.id.as_str()]
    );

    let diary_phrase = db.catalog().search_diary_logs(phrase_q, 10).await.unwrap();
    assert_eq!(
        diary_phrase.iter().map(|d| d.entry.id.as_str()).collect::<Vec<_>>(),
        vec![cmp_cafe.id.as_str()]
    );

    let starred_phrase = service
        .catalog()
        .get_ranked_collection_page(
            "starred",
            false,
            &RankedCollectionFilter { query: Some(phrase_q), ..Default::default() },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    let starred_phrase_ids: Vec<&str> =
        starred_phrase.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
    assert_eq!(starred_phrase_ids.len(), 2);
    assert!(starred_phrase_ids.contains(&cmp_cafe.id.as_str()));
    assert!(starred_phrase_ids.contains(&uncmp_cafe.id.as_str()));

    // 2. Cross-field "Quantum Milestones" matches BOTH compared AND uncompared entries in list detail,
    //    and excludes same-feed non-matching titles as well as other-feed matching titles.
    let starred_cross = service
        .catalog()
        .get_ranked_collection_page(
            "starred",
            false,
            &RankedCollectionFilter { query: Some("Quantum Milestones"), ..Default::default() },
            1,
            50,
            true,
        )
        .await
        .unwrap();
    let cross_ids: Vec<&str> =
        starred_cross.view.rows.iter().map(|r| r.entry.id.as_str()).collect();
    assert_eq!(
        cross_ids.len(),
        2,
        "expected compared + uncompared cross-field hits: {cross_ids:?}"
    );
    assert!(cross_ids.contains(&cmp_quantum.id.as_str()));
    assert!(cross_ids.contains(&uncmp_quantum.id.as_str()));
    assert!(!cross_ids.contains(&quantum_other_title.id.as_str()));
    assert!(!cross_ids.contains(&general_milestones.id.as_str()));

    // Verify HTTP `/api/v1/catalog/lists/starred/detail?q=Quantum%20Milestones` matches identically,
    // and `/api/v1/catalog/lists/overview?q=Quantum` excludes manual collections in SQL.
    let _col = db
        .catalog()
        .create_manual_collection(
            "Quantum Reading List",
            Some("quantum-reading-list"),
            crate::domain::CollectionRole::List,
            None,
            None,
        )
        .await
        .unwrap();
    let detail_json =
        get_json(app.clone(), &auth, "/api/v1/catalog/lists/starred/detail?q=Quantum%20Milestones")
            .await;
    let detail_ids: Vec<&str> = detail_json["view"]["rows"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|r| r["entry"]["id"].as_str())
        .collect();
    assert_eq!(detail_ids.len(), 2);
    assert!(detail_ids.contains(&cmp_quantum.id.as_str()));
    assert!(detail_ids.contains(&uncmp_quantum.id.as_str()));

    let overview_json = get_json(app, &auth, "/api/v1/catalog/lists/overview?q=Quantum").await;
    let overview_entries = overview_json["search_entries"].as_array().unwrap();
    assert!(overview_entries.iter().all(|e| e["kind"] != "collection"));
}
