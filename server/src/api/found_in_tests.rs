#![allow(clippy::unwrap_used, clippy::too_many_lines)]

use axum::{
    Router,
    body::{Body, to_bytes},
    http::{Request, StatusCode, header},
};
use roche_core::{
    found_in::FoundInSource,
    identity::{WANT_TO_READ_COLLECTION_ID, collection_entry_natural_key},
};
use serde_json::{Value, json};
use tower::ServiceExt as _;
use url::Url;

use super::ApiRoutes;
use crate::{
    db::{
        ActivityEntityType, ContentType, Db, EntryKind, FeedType, ManualItemInput, NewItem,
        UpsertEntryInput,
    },
    ingest::FeedFetcher,
    service::create_device_token,
};

#[derive(Clone)]
struct DummyFoundInFetcher;

impl FeedFetcher for DummyFoundInFetcher {
    fn fetch_feed(
        &self,
        _url: &Url,
    ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
        std::future::ready(Err(anyhow::anyhow!("unused in found_in_tests")))
    }

    fn fetch_html(
        &self,
        _url: &Url,
    ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
        std::future::ready(Ok(None))
    }
}

async fn setup_test_env() -> (Db, Router, String) {
    let db = Db::connect("sqlite::memory:").await.unwrap();
    let token = create_device_token(db.auth(), "found-in-tests", 32).await.unwrap();
    let app = ApiRoutes::router_with_fetcher(&db, DummyFoundInFetcher);
    (db, app, format!("Bearer {token}"))
}

async fn send_json(
    app: &Router,
    method: &str,
    uri: &str,
    auth: &str,
    body: Option<&Value>,
) -> (StatusCode, Value) {
    let builder = Request::builder().method(method).uri(uri).header(header::AUTHORIZATION, auth);
    let req = match body {
        Some(payload) => builder
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(payload.to_string())),
        None => builder.body(Body::empty()),
    }
    .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let bytes = to_bytes(resp.into_body(), usize::MAX).await.unwrap();
    let parsed = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    (status, parsed)
}

fn encode_query_component(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for b in raw.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                use std::fmt::Write as _;
                let _ = write!(out, "%{b:02X}");
            }
        }
    }
    out
}

#[tokio::test]
async fn lookup_covers_not_found_invalid_ssrf_statuses_variants_merged_and_containers() {
    let (db, app, auth) = setup_test_env().await;

    // 1. Not found public URL -> 200 OK, found=false, queueable=true, canonical_url present.
    let (st, body) = send_json(
        &app,
        "GET",
        &format!(
            "/api/v1/items/lookup?url={}",
            encode_query_component("https://example.com/unknown-article")
        ),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(body["found"], false);
    assert_eq!(body["queueable"], true);
    assert_eq!(body["canonical_url"], "https://example.com/unknown-article");
    assert!(body.get("entry_id").is_none());
    assert!(body.get("found_in").is_none());

    // 2. Invalid / SSRF / unsafe / blank / missing / oversized URLs -> 200 OK, queueable=false.
    let oversized = format!("https://example.com/{}", "a".repeat(2049));
    for bad in [
        "",
        "   ",
        "mailto:alice@example.com",
        "javascript:alert(1)",
        "http://127.0.0.1/secret",
        "http://100.64.0.5/tailnet",
        "http://nas.local/post",
        "https://user:pass@example.com/private",
        "localpdf://doc-42",
        oversized.as_str(),
    ] {
        let (st, res) = send_json(
            &app,
            "GET",
            &format!("/api/v1/items/lookup?url={}", encode_query_component(bad)),
            &auth,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK, "bad url must not 400-spam: {bad:?}");
        assert_eq!(res["found"], false, "bad={bad:?}");
        assert_eq!(res["queueable"], false, "bad={bad:?}");
        assert!(res.get("canonical_url").is_none(), "bad={bad:?}");
    }
    // Missing `?url=` completely also returns 200 OK queueable=false.
    let (st, missing_q) = send_json(&app, "GET", "/api/v1/items/lookup", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(missing_q["found"], false);
    assert_eq!(missing_q["queueable"], false);

    // 3. Publication & Channel feed homepage URLs must NOT falsely match as articles!
    let pub_feed_url = Url::parse("https://danluu.com/atom.xml").unwrap();
    let pub_feed = db
        .feeds()
        .create(FeedType::Rss, &pub_feed_url, Some("Dan Luu"), Some("https://danluu.com/"))
        .await
        .unwrap();
    // Ensure the publication entry has url & url_match_key matching the homepage.
    sqlx::query(
        "UPDATE entries SET url = 'https://danluu.com/', url_match_key = 'https://danluu.com/' WHERE id = ?",
    )
    .bind(&pub_feed.id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query("INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id) VALUES ('url', 'https://danluu.com/', ?)")
        .bind(&pub_feed.id)
        .execute(db.pool())
        .await
        .unwrap();

    let yt_chan_url =
        Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012")
            .unwrap();
    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &yt_chan_url,
            Some("Systems Channel"),
            Some("https://www.youtube.com/@systemschannel"),
        )
        .await
        .unwrap();
    sqlx::query(
        "UPDATE entries SET url = 'https://www.youtube.com/@systemschannel', url_match_key = 'https://youtube.com/@systemschannel' WHERE id = ?",
    )
    .bind(&yt_feed.id)
    .execute(db.pool())
    .await
    .unwrap();

    for container_url in ["https://danluu.com/", "https://www.youtube.com/@systemschannel"] {
        let (st, res) = send_json(
            &app,
            "GET",
            &format!("/api/v1/items/lookup?url={}", encode_query_component(container_url)),
            &auth,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(
            res["found"], false,
            "container URL {container_url} must not match as a content entry"
        );
        assert_eq!(res["queueable"], true);
    }

    // 4. In want:read + starred + tracking-param URL variant + found_in populated.
    let wtr_url = Url::parse("https://example.com/deep-essay").unwrap();
    let src_prov = FoundInSource {
        entry_id: Some("origin-1".to_owned()),
        title: "Origin Essay".to_owned(),
        url: Some("https://origin.example.com/1".to_owned()),
        source_name: Some("Origin Blog".to_owned()),
        saved_at: Some("2026-12-28T10:00:00Z".to_owned()),
    };
    let (wtr_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &wtr_url,
            title: "Deep $O(n)$ Essay",
            summary: None,
            content_html: Some("<p>Essay body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&src_prov),
        })
        .await
        .unwrap();
    db.items().toggle_star(&wtr_item.id).await.unwrap();

    let (st, res) = send_json(
        &app,
        "GET",
        &format!(
            "/api/v1/items/lookup?url={}",
            encode_query_component(
                "http://www.Example.com/deep-essay/?utm_source=hn&ref=rss#section-2"
            )
        ),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(res["found"], true);
    assert_eq!(res["queueable"], true);
    assert_eq!(res["entry_id"], wtr_item.id);
    assert_eq!(res["title"], "Deep O(n) Essay");
    assert_eq!(res["entry_kind"], "article");
    assert_eq!(res["content_type"], "article");
    assert_eq!(res["in_queue"], true);
    assert_eq!(res["is_finished"], false);
    assert_eq!(res["is_dismissed"], false);
    assert_eq!(res["in_inbox"], false);
    assert_eq!(res["is_starred"], true);
    assert_eq!(res["found_in"].as_array().unwrap().len(), 1);
    assert_eq!(res["found_in"][0]["entry_id"], "origin-1");

    // 5. In want:videos + YouTube short/mobile URL canonicalization.
    let yt_watch = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
    let (yt_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &yt_watch,
            title: "Compilers Talk",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Video,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    let (st, yt_res) = send_json(
        &app,
        "GET",
        &format!(
            "/api/v1/items/lookup?url={}",
            encode_query_component("https://youtu.be/dQw4w9WgXcQ?t=42&si=abc")
        ),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(yt_res["found"], true);
    assert_eq!(yt_res["canonical_url"], "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
    assert_eq!(yt_res["entry_id"], yt_item.id);
    assert_eq!(yt_res["entry_kind"], "video");
    assert_eq!(yt_res["content_type"], "video");
    assert_eq!(yt_res["in_queue"], true);

    // 6. arXiv variants (/abs/ stored -> /pdf/v2.pdf and /html/v1/ lookups match).
    let arxiv_url = Url::parse("https://arxiv.org/abs/2301.07041").unwrap();
    let (arxiv_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &arxiv_url,
            title: "Attention Paper",
            summary: None,
            content_html: None,
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Paper,
            tags: &[],
            found_in: None,
        })
        .await
        .unwrap();
    for variant in [
        "https://arxiv.org/pdf/2301.07041v2.pdf",
        "http://arxiv.org/html/2301.07041v1/",
        "https://export.arxiv.org/abs/2301.07041v3",
    ] {
        let (st, ar_res) = send_json(
            &app,
            "GET",
            &format!("/api/v1/items/lookup?url={}", encode_query_component(variant)),
            &auth,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(ar_res["found"], true, "variant={variant}");
        assert_eq!(ar_res["entry_id"], arxiv_item.id, "variant={variant}");
        assert_eq!(ar_res["entry_kind"], "paper");
    }

    // 7. Feed item states: in_inbox -> dismissed -> finished.
    let feed_item_url = Url::parse("https://danluu.com/latency/").unwrap();
    let feed_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pub_feed.id),
            title: "Latency Numbers",
            url: &feed_item_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let (st, inbox_res) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(feed_item_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(inbox_res["found"], true);
    assert_eq!(inbox_res["entry_id"], feed_item.id);
    assert_eq!(inbox_res["feed_title"], "Dan Luu");
    assert_eq!(inbox_res["in_inbox"], true);
    assert_eq!(inbox_res["in_queue"], false);
    assert_eq!(inbox_res["is_dismissed"], false);
    assert_eq!(inbox_res["is_finished"], false);

    // Dismissed feed item
    assert!(db.items().dismiss(&feed_item.id).await.unwrap());
    let (st, dis_res) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(feed_item_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(dis_res["found"], true);
    assert_eq!(dis_res["is_dismissed"], true);
    assert_eq!(dis_res["in_inbox"], false);
    assert_eq!(dis_res["is_finished"], false);

    // Finished feed item
    db.items().finish_reader_item(&feed_item.id, Some("Great read")).await.unwrap();
    let (st, fin_res) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(feed_item_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(fin_res["found"], true);
    assert_eq!(fin_res["is_finished"], true);
    assert_eq!(fin_res["is_dismissed"], false);
    assert_eq!(fin_res["in_inbox"], false);
    assert_eq!(fin_res["in_queue"], false);

    // 8. Merged entry redirect: merge dup -> canon; lookup via dup's old URL & tracking variant.
    let dup_url = Url::parse("https://example.com/old-slug").unwrap();
    let (dup_item, _) = db.items().save_manual_with_tags(&dup_url, "Old Title", &[]).await.unwrap();
    let canon_url = Url::parse("https://example.com/canonical-slug").unwrap();
    let (canon_item, _) =
        db.items().save_manual_with_tags(&canon_url, "Canonical Title", &[]).await.unwrap();
    db.catalog().merge_entries(&dup_item.id, &canon_item.id).await.unwrap();

    for old_variant in
        ["https://example.com/old-slug", "http://www.example.com/old-slug/?utm_source=newsletter"]
    {
        let (st, merged_res) = send_json(
            &app,
            "GET",
            &format!("/api/v1/items/lookup?url={}", encode_query_component(old_variant)),
            &auth,
            None,
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(merged_res["found"], true, "old_variant={old_variant}");
        assert_eq!(merged_res["entry_id"], canon_item.id);
        assert_eq!(merged_res["title"], "Canonical Title");
    }
}

#[tokio::test]
async fn save_item_with_found_in_handles_new_dedup_self_ref_hlc_and_video_queue() {
    let (db, app, auth) = setup_test_env().await;

    // 1. Save new article with found_in (missing saved_at -> auto-stamped).
    let (st, created) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://example.com/target-article",
            "title": "Target Article",
            "found_in": {
                "entry_id": "source-article-1",
                "title": "First Referrer",
                "url": "https://referrer.example.com/one",
                "source_name": "Systems Weekly"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let target_id = created["id"].as_str().unwrap().to_owned();
    assert_eq!(created["in_want_to_read"], true);
    let initial_found_in = created["metadata"]["found_in"].as_array().unwrap();
    assert_eq!(initial_found_in.len(), 1);
    assert_eq!(initial_found_in[0]["entry_id"], "source-article-1");
    assert_eq!(initial_found_in[0]["title"], "First Referrer");
    assert!(
        initial_found_in[0]["saved_at"].as_str().is_some_and(|s| !s.is_empty()),
        "missing saved_at must be stamped"
    );

    let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&target_id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 2. Re-save same URL (with tracking param variant) from a second source -> dedup + merge + HLC bump.
    let (st, deduped) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://example.com/target-article?utm_source=hn",
            "found_in": {
                "entry_id": "source-article-2",
                "title": "Second Referrer",
                "url": "https://referrer.example.com/two"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(deduped["id"], target_id);
    let merged_found_in = deduped["metadata"]["found_in"].as_array().unwrap();
    assert_eq!(merged_found_in.len(), 2);

    let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&target_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(hlc_after > hlc_before, "HLC must advance when found_in provenance is merged");

    // 3. Self-reference ignored cleanly (both by URL variant and by entry_id).
    let (st, self_url_save) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://example.com/self-ref-new",
            "found_in": {
                "title": "Self Link",
                "url": "http://www.example.com/self-ref-new/?utm_source=self#top"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert!(
        self_url_save["metadata"].is_null() || self_url_save["metadata"].get("found_in").is_none(),
        "self-reference must not be stored on new item"
    );

    let (st, self_id_resave) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://example.com/target-article",
            "found_in": {
                "entry_id": target_id,
                "title": "Self ID",
                "url": "https://other.example.com/unrelated"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(self_id_resave["metadata"]["found_in"].as_array().unwrap().len(), 2);

    // 4. Video URL routes to want:videos (NOT want:read) with found_in attached.
    let (st, saved_vid) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://youtu.be/abc123XYZ00",
            "found_in": {
                "entry_id": "source-article-1",
                "title": "First Referrer",
                "url": "https://referrer.example.com/one"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let vid_id = saved_vid["id"].as_str().unwrap();
    assert_eq!(saved_vid["entry_kind"], "video");
    assert_eq!(saved_vid["in_want_to_read"], true);
    assert_eq!(saved_vid["metadata"]["found_in"].as_array().unwrap().len(), 1);

    let in_want_videos: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries ce
         JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE cs.slug = 'want:videos' AND ce.entry_id = ?",
    )
    .bind(vid_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_want_videos.is_some(), "video must be routed to want:videos");

    let in_want_read: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(WANT_TO_READ_COLLECTION_ID)
    .bind(vid_id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_want_read.is_none(), "video must NOT be placed in want:read");

    // 5. Deduplicating onto a finished feed item preserves feed inbox link & consumption_log.
    let feed_url = Url::parse("https://blog.example.com/rss.xml").unwrap();
    let feed =
        db.feeds().create(FeedType::Rss, &feed_url, Some("Example Blog"), None).await.unwrap();
    let post_url = Url::parse("https://blog.example.com/finished-post").unwrap();
    let feed_post = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Finished Post",
            url: &post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    db.items().finish_reader_item(&feed_post.id, Some("Loved it")).await.unwrap();

    let (st, requeued) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": post_url.as_str(),
            "found_in": {
                "entry_id": "source-article-1",
                "title": "First Referrer",
                "url": "https://referrer.example.com/one"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(requeued["id"], feed_post.id);
    assert_eq!(requeued["in_want_to_read"], true);
    assert_eq!(requeued["is_finished"], true);
    assert_eq!(requeued["feed_id"], feed.id);
    assert_eq!(requeued["metadata"]["found_in"].as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn attach_found_in_endpoint_covers_queue_flags_videos_finished_tombstones_self_ref_and_404() {
    let (db, app, auth) = setup_test_env().await;

    // Seed a live reader source article so `found_in` resolves `target_entry_id`.
    let src_url = Url::parse("https://example.com/source-post").unwrap();
    let (src_item, _) =
        db.items().save_manual_with_tags(&src_url, "Source Post $x^2$", &[]).await.unwrap();

    // Seed an unread feed article (not in queue yet).
    let feed_url = Url::parse("https://feed.example.com/rss.xml").unwrap();
    let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Feed"), None).await.unwrap();
    let art_url = Url::parse("https://feed.example.com/article-1").unwrap();
    let art_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Article",
            url: &art_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&art_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    // 1. Attach provenance WITHOUT queueing (add_to_queue omitted -> defaults to false).
    let (st, no_queue) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", art_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Snap Title",
                "url": src_url.as_str()
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(no_queue["in_queue"], false);
    assert_eq!(no_queue["detail"]["in_want_to_read"], false);
    assert_eq!(no_queue["found_in"].as_array().unwrap().len(), 1);
    assert_eq!(no_queue["found_in"][0]["target_entry_id"], src_item.id);
    assert_eq!(no_queue["found_in"][0]["title"], "Source Post x^2");

    let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&art_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(hlc_after > hlc_before);

    // 2. Attach with add_to_queue=true -> adds article to want:read.
    let (st, queued) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", art_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Snap Title",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(queued["in_queue"], true);
    assert_eq!(queued["detail"]["in_want_to_read"], true);

    // 3. Remove from want:read (creates collection_entry tombstone), then re-attach with add_to_queue=true
    //    -> tombstone must be cleared and item re-added to want:read.
    db.catalog().remove_collection_entry(WANT_TO_READ_COLLECTION_ID, &art_item.id).await.unwrap();
    let nat_key = collection_entry_natural_key(WANT_TO_READ_COLLECTION_ID, &art_item.id);
    let tomb_before: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = ? AND natural_key = ?",
    )
    .bind(ActivityEntityType::CollectionEntry.as_str())
    .bind(&nat_key)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(tomb_before.is_some(), "removing from want:read should record tombstone");

    let (st, requeued) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", art_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Snap Title",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(requeued["in_queue"], true);

    let tomb_after: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = ? AND natural_key = ?",
    )
    .bind(ActivityEntityType::CollectionEntry.as_str())
    .bind(&nat_key)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(tomb_after.is_none(), "add_to_queue=true must clear collection_entry tombstone");

    // 4. Video entry routes to want:videos (NOT want:read).
    let vid_url = Url::parse("https://www.youtube.com/watch?v=attachVid01").unwrap();
    let vid_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Video",
            url: &vid_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();
    let (st, vid_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", vid_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Source Post",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(vid_resp["in_queue"], true);
    let in_want_videos: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries ce
         JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE cs.slug = 'want:videos' AND ce.entry_id = ?",
    )
    .bind(&vid_item.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_want_videos.is_some());

    // 5. Already-finished entry preserves consumption_log while being re-added to queue.
    let fin_url = Url::parse("https://example.com/already-finished").unwrap();
    let (fin_item, _) =
        db.items().save_manual_with_tags(&fin_url, "Already Finished", &[]).await.unwrap();
    db.items().finish_reader_item(&fin_item.id, Some("Done once")).await.unwrap();
    let (st, fin_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", fin_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Source Post",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(fin_resp["in_queue"], true);
    assert_eq!(fin_resp["detail"]["is_finished"], true);
    let log_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
    )
    .bind(&fin_item.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(log_count, 1, "consumption_log history must be preserved");

    // 6. Self-reference ignored cleanly (200 OK, no self provenance stored).
    let (st, self_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", src_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Self",
                "url": src_url.as_str()
            },
            "add_to_queue": false
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(self_resp["found_in"], json!([]));

    // 7. Merged `{id}` follows `merged_into_id` and updates canonical entry.
    let dup_url = Url::parse("https://example.com/merge-src").unwrap();
    let (dup_item, _) = db.items().save_manual_with_tags(&dup_url, "Dup", &[]).await.unwrap();
    let dst_url = Url::parse("https://example.com/merge-dst").unwrap();
    let (dst_item, _) = db.items().save_manual_with_tags(&dst_url, "Canon", &[]).await.unwrap();
    db.catalog().merge_entries(&dup_item.id, &dst_item.id).await.unwrap();
    let (st, merged_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", dup_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Source Post",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(merged_resp["detail"]["id"], dst_item.id);
    assert_eq!(merged_resp["found_in"][0]["target_entry_id"], src_item.id);

    // 8. 404 for unknown ID and for container (publication) entry; 400 for invalid found_in.
    let (st, _) = send_json(
        &app,
        "POST",
        "/api/v1/items/does-not-exist/found-in",
        &auth,
        Some(&json!({
            "found_in": { "title": "Origin", "url": "https://example.com/origin" }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);

    let (st, _) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", feed.id),
        &auth,
        Some(&json!({
            "found_in": { "title": "Origin", "url": "https://example.com/origin" }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND, "publication container must return 404");

    let (st, _) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", art_item.id),
        &auth,
        Some(&json!({
            "found_in": { "title": "   ", "url": "http://127.0.0.1/private" }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn view_payloads_resolve_live_merged_promoted_board_and_deleted_found_in_links() {
    let (db, app, auth) = setup_test_env().await;

    // Source 1: Live entry (title updated after snapshot -> payload prefers live clean title).
    let live_src_url = Url::parse("https://example.com/live-src").unwrap();
    let (live_src, _) = db
        .items()
        .save_manual_with_tags(&live_src_url, "Live Updated $O(1)$ Title", &[])
        .await
        .unwrap();

    // Source 2: Entry that gets merged into a canonical entry -> resolves to canonical target_entry_id.
    let merge_old_url = Url::parse("https://example.com/merge-old").unwrap();
    let (merge_old, _) =
        db.items().save_manual_with_tags(&merge_old_url, "Old Merged Title", &[]).await.unwrap();
    let merge_new_url = Url::parse("https://example.com/merge-new").unwrap();
    let (merge_new, _) = db
        .items()
        .save_manual_with_tags(&merge_new_url, "Canonical Target Title", &[])
        .await
        .unwrap();
    db.catalog().merge_entries(&merge_old.id, &merge_new.id).await.unwrap();

    // Source 3: Unpromoted board story (entry_id=None, url only) — initially unresolved, later promoted.
    let board_story_url = "https://board.example.com/great-story";

    // Source 4: Deleted entry -> falls back to target_entry_id=None + url + snapshotted title.
    let deleted_src_url = Url::parse("https://example.com/deleted-src").unwrap();
    let (deleted_src, _) =
        db.items().save_manual_with_tags(&deleted_src_url, "Will Be Deleted", &[]).await.unwrap();
    let deleted_src_id = deleted_src.id.clone();
    sqlx::query("DELETE FROM entries WHERE id = ?")
        .bind(&deleted_src_id)
        .execute(db.pool())
        .await
        .unwrap();

    // Target queued article referencing all 4 provenance sources.
    let target_url = Url::parse("https://example.com/queued-target").unwrap();
    let (target_item, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &target_url,
            title: "Queued Target Article",
            summary: None,
            content_html: Some("<p>Target prose</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&FoundInSource {
                entry_id: Some(live_src.id.clone()),
                title: "Stale Snap Title".to_owned(),
                url: Some(live_src_url.as_str().to_owned()),
                source_name: Some("Blog A".to_owned()),
                saved_at: Some("2026-12-28T01:00:00Z".to_owned()),
            }),
        })
        .await
        .unwrap();

    for src in [
        FoundInSource {
            entry_id: Some(merge_old.id.clone()),
            title: "Old Merged Snap".to_owned(),
            url: Some(merge_old_url.as_str().to_owned()),
            source_name: None,
            saved_at: Some("2026-12-28T02:00:00Z".to_owned()),
        },
        FoundInSource {
            entry_id: None,
            title: "HN Story Snapshot".to_owned(),
            url: Some(format!("{board_story_url}?utm_source=hn")),
            source_name: Some("Hacker News".to_owned()),
            saved_at: Some("2026-12-28T03:00:00Z".to_owned()),
        },
        FoundInSource {
            entry_id: Some(deleted_src_id.clone()),
            title: "Deleted Source Snapshot".to_owned(),
            url: Some(deleted_src_url.as_str().to_owned()),
            source_name: Some("Old Feed".to_owned()),
            saved_at: Some("2026-12-28T04:00:00Z".to_owned()),
        },
    ] {
        db.items().attach_found_in(&target_item.id, &src, false).await.unwrap().unwrap();
    }

    // Check ItemReaderPayload BEFORE board story is promoted.
    let (st, reader_before) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", target_item.id), &auth, None)
            .await;
    assert_eq!(st, StatusCode::OK);
    let links_before = reader_before["found_in"].as_array().unwrap();
    assert_eq!(links_before.len(), 4);

    // 1) Live entry_id
    assert_eq!(links_before[0]["entry_id"], live_src.id);
    assert_eq!(links_before[0]["target_entry_id"], live_src.id);
    assert_eq!(links_before[0]["title"], "Live Updated O(1) Title");
    assert_eq!(links_before[0]["source_name"], "Blog A");

    // 2) Merged entry_id follows merged_into_id to canonical entry
    assert_eq!(links_before[1]["entry_id"], merge_old.id);
    assert_eq!(links_before[1]["target_entry_id"], merge_new.id);
    assert_eq!(links_before[1]["title"], "Canonical Target Title");

    // 3) Unpromoted board URL -> target_entry_id absent, snapshotted title + url preserved
    assert!(links_before[2].get("entry_id").is_none());
    assert!(links_before[2].get("target_entry_id").is_none());
    assert_eq!(links_before[2]["title"], "HN Story Snapshot");
    assert_eq!(links_before[2]["url"], format!("{board_story_url}?utm_source=hn"));
    assert_eq!(links_before[2]["source_name"], "Hacker News");

    // 4) Deleted source -> target_entry_id absent, falls back to snapshotted title + url
    assert_eq!(links_before[3]["entry_id"], deleted_src_id);
    assert!(links_before[3].get("target_entry_id").is_none());
    assert_eq!(links_before[3]["title"], "Deleted Source Snapshot");
    assert_eq!(links_before[3]["url"], deleted_src_url.as_str());

    // Now promote the board story (create a live reader item with matching canonical URL).
    let promoted_url = Url::parse(board_story_url).unwrap();
    let (promoted_board, _) = db
        .items()
        .save_manual_with_tags(&promoted_url, "Promoted Board Article", &[])
        .await
        .unwrap();

    // Also insert a title-only non-reader catalog entry to confirm non-openable entries aren't linked.
    let _catalog_book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Catalog Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    // Check ItemReaderPayload AFTER promotion: board story now resolves to target_entry_id!
    let (st, reader_after) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", target_item.id), &auth, None)
            .await;
    assert_eq!(st, StatusCode::OK);
    let links_after = reader_after["found_in"].as_array().unwrap();
    assert_eq!(links_after[2]["target_entry_id"], promoted_board.id);
    assert_eq!(links_after[2]["title"], "Promoted Board Article");

    // Check QueuesPayload (`GET /api/v1/catalog/queues`): found_in_by_entry_id populated & resolved.
    let (st, queues_json) = send_json(&app, "GET", "/api/v1/catalog/queues", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let q_links = queues_json["found_in_by_entry_id"][&target_item.id].as_array().unwrap();
    assert_eq!(q_links.len(), 4);
    assert_eq!(q_links[0]["target_entry_id"], live_src.id);
    assert_eq!(q_links[1]["target_entry_id"], merge_new.id);
    assert_eq!(q_links[2]["target_entry_id"], promoted_board.id);
    assert!(q_links[3].get("target_entry_id").is_none());
    assert!(
        queues_json["found_in_by_entry_id"].get(&live_src.id).is_none(),
        "entries without found_in must be omitted from found_in_by_entry_id"
    );

    // Check HomePayload (`GET /api/v1/home`): found_in_by_entry_id populated for want_to_read_items.
    let (st, home_json) = send_json(&app, "GET", "/api/v1/home", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let h_links = home_json["found_in_by_entry_id"][&target_item.id].as_array().unwrap();
    assert_eq!(h_links.len(), 4);
    assert_eq!(h_links[0]["target_entry_id"], live_src.id);
    assert_eq!(h_links[2]["target_entry_id"], promoted_board.id);
    assert!(h_links[3].get("target_entry_id").is_none());
}

#[tokio::test]
async fn finished_item_requeued_via_found_in_appears_in_queues_and_home_and_non_live_book_404s() {
    let (db, app, auth) = setup_test_env().await;

    let src_url = Url::parse("https://example.com/ref-origin").unwrap();
    let (src_item, _) =
        db.items().save_manual_with_tags(&src_url, "Reference Origin", &[]).await.unwrap();

    // Finished manual item re-added via POST /api/v1/items/{id}/found-in { add_to_queue: true }
    // must appear in both GET /api/v1/catalog/queues and GET /api/v1/home with read_at & logs intact.
    let fin_url = Url::parse("https://example.com/finished-and-requeued").unwrap();
    let (fin_item, _) =
        db.items().save_manual_with_tags(&fin_url, "Finished Essay", &[]).await.unwrap();
    db.items().finish_reader_item(&fin_item.id, Some("Read before")).await.unwrap();
    let read_at_before: Option<String> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&fin_item.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(read_at_before.is_some());

    let (st, resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", fin_item.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Reference Origin",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(resp["in_queue"], true);
    assert_eq!(resp["detail"]["is_finished"], true);

    let read_at_after: Option<String> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&fin_item.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(read_at_after, read_at_before, "read_at must be preserved on finished items");

    let (st, queues_json) = send_json(&app, "GET", "/api/v1/catalog/queues", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let in_queues = queues_json["queues"]
        .as_array()
        .unwrap()
        .iter()
        .flat_map(|q| q["rows"].as_array().unwrap())
        .any(|r| r["entry"]["id"] == fin_item.id);
    assert!(in_queues, "re-queued finished item must appear in GET /api/v1/catalog/queues");
    assert_eq!(
        queues_json["found_in_by_entry_id"][&fin_item.id][0]["target_entry_id"],
        src_item.id
    );

    let (st, home_json) = send_json(&app, "GET", "/api/v1/home", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let in_home_wtr = home_json["want_to_read_items"]
        .as_array()
        .unwrap()
        .iter()
        .any(|item| item["id"] == fin_item.id);
    assert!(in_home_wtr, "re-queued finished item must appear in GET /api/v1/home");
    assert_eq!(home_json["found_in_by_entry_id"][&fin_item.id][0]["target_entry_id"], src_item.id);

    // Non-live catalog Book with URL returns 404 on POST /api/v1/items/{id}/found-in and
    // found=false on GET /api/v1/items/lookup.
    let book_url = "https://example.com/catalog-book-page";
    let book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Catalog Book".to_owned(),
            url: Some(book_url.to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let (st, book_lookup) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(book_url)),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(book_lookup["found"], false);

    let (st, _) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", book.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": src_item.id,
                "title": "Reference Origin",
                "url": src_url.as_str()
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn reader_and_queues_collapse_duplicate_found_in_links_after_merge_entries() {
    let (db, app, auth) = setup_test_env().await;

    let s1_url = Url::parse("https://example.com/source-dup-1").unwrap();
    let (s1, _) = db.items().save_manual_with_tags(&s1_url, "Source Dup 1", &[]).await.unwrap();
    let s2_url = Url::parse("https://example.com/source-canon-2").unwrap();
    let (s2, _) = db.items().save_manual_with_tags(&s2_url, "Source Canon 2", &[]).await.unwrap();

    // Target records provenance from BOTH S1 (earlier, missing source_name) and S2 (later, with source_name).
    let target_url = Url::parse("https://example.com/target-merged-sources").unwrap();
    let (target, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &target_url,
            title: "Target With Merged Sources",
            summary: None,
            content_html: Some("<p>Body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&FoundInSource {
                entry_id: Some(s1.id.clone()),
                title: "Source Dup 1".to_owned(),
                url: None,
                source_name: None,
                saved_at: Some("2026-12-28T01:00:00Z".to_owned()),
            }),
        })
        .await
        .unwrap();
    db.items()
        .attach_found_in(
            &target.id,
            &FoundInSource {
                entry_id: Some(s2.id.clone()),
                title: "Source Canon 2".to_owned(),
                url: Some(s2_url.as_str().to_owned()),
                source_name: Some("Backfilled Blog".to_owned()),
                saved_at: Some("2026-12-28T02:00:00Z".to_owned()),
            },
            false,
        )
        .await
        .unwrap()
        .unwrap();

    // Merge S1 into S2 -> both provenance entries now resolve to target_entry_id == s2.id!
    db.catalog().merge_entries(&s1.id, &s2.id).await.unwrap();

    let (st, reader_json) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", target.id), &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let links = reader_json["found_in"].as_array().unwrap();
    assert_eq!(
        links.len(),
        1,
        "merged duplicate sources must collapse to a single ReaderFoundInLink"
    );
    assert_eq!(links[0]["target_entry_id"], s2.id);
    assert_eq!(links[0]["title"], "Source Canon 2");
    assert_eq!(links[0]["saved_at"], "2026-12-28T01:00:00Z");
    assert_eq!(links[0]["source_name"], "Backfilled Blog");
    assert_eq!(links[0]["url"], s2_url.as_str());

    let (st, queues_json) = send_json(&app, "GET", "/api/v1/catalog/queues", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(queues_json["found_in_by_entry_id"][&target.id].as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn reader_found_in_merges_across_simulcast_siblings_and_rebroadcast_redirects() {
    use roche_core::{UtcDateTime, simulcast::EntryLinkOrigin};

    let (db, app, auth) = setup_test_env().await;

    let sim_origin_url = Url::parse("https://example.com/origin-a").unwrap();
    let (sim_origin, _) =
        db.items().save_manual_with_tags(&sim_origin_url, "Origin Essay A", &[]).await.unwrap();
    let rb_origin_url = Url::parse("https://example.com/origin-b").unwrap();
    let (rb_origin, _) =
        db.items().save_manual_with_tags(&rb_origin_url, "Origin Essay B", &[]).await.unwrap();

    // 1. Simulcast pair: Podcast episode + linked YouTube video.
    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://pod.example.com/rss.xml").unwrap(),
            Some("Pod Show"),
            None,
        )
        .await
        .unwrap();
    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCaaaaaaaaaaaaaaaaaaaaaa",
            )
            .unwrap(),
            Some("Pod Video"),
            None,
        )
        .await
        .unwrap();
    let pod_ep = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Simulcast Episode",
            url: &Url::parse("https://pod.example.com/ep-10").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let yt_vid = db
        .items()
        .create(&NewItem {
            feed_id: Some(&yt_feed.id),
            title: "Simulcast Episode Video",
            url: &Url::parse("https://www.youtube.com/watch?v=simVid12345").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();
    db.simulcast()
        .link_entries(&pod_ep.id, &yt_vid.id, EntryLinkOrigin::Manual, None)
        .await
        .unwrap();

    // Attach Origin A AND a cross-sibling self-reference (pointing to pod_ep) onto yt_vid.
    db.items()
        .attach_found_in(
            &yt_vid.id,
            &FoundInSource {
                entry_id: Some(sim_origin.id.clone()),
                title: "Origin Essay A".to_owned(),
                url: Some(sim_origin_url.as_str().to_owned()),
                source_name: None,
                saved_at: Some("2026-12-28T05:00:00Z".to_owned()),
            },
            false,
        )
        .await
        .unwrap()
        .unwrap();
    db.items()
        .attach_found_in(
            &yt_vid.id,
            &FoundInSource {
                entry_id: Some(pod_ep.id.clone()),
                title: "Simulcast Episode".to_owned(),
                url: Some(pod_ep.url.as_str().to_owned()),
                source_name: None,
                saved_at: Some("2026-12-28T06:00:00Z".to_owned()),
            },
            false,
        )
        .await
        .unwrap()
        .unwrap();

    // Opening pod_ep in Reader must surface Origin A from its linked YouTube sibling AND exclude pod_ep itself!
    let (st, sim_reader) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", pod_ep.id), &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let sim_links = sim_reader["found_in"].as_array().unwrap();
    assert_eq!(sim_links.len(), 1);
    assert_eq!(sim_links[0]["target_entry_id"], sim_origin.id);

    // 2. Rebroadcast chain in same feed: older Edition 1 -> newer Edition 2.
    let ed1_url = Url::parse("https://pod.example.com/ep-rebroadcast-v1").unwrap();
    let ed2_url = Url::parse("https://pod.example.com/ep-rebroadcast-v2").unwrap();
    let ed1 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Classic Episode",
            url: &ed1_url,
            author: None,
            published_at: Some(UtcDateTime::from_ymd_hms(2025, 1, 1, 0, 0, 0).unwrap()),
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let ed2 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Classic Episode (Rebroadcast)",
            url: &ed2_url,
            author: None,
            published_at: Some(UtcDateTime::from_ymd_hms(2026, 6, 1, 0, 0, 0).unwrap()),
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    db.rebroadcast().link_entries_manual(&ed1.id, &ed2.id, false).await.unwrap();

    // Attach Origin B onto older Edition 1.
    db.items()
        .attach_found_in(
            &ed1.id,
            &FoundInSource {
                entry_id: Some(rb_origin.id.clone()),
                title: "Origin Essay B".to_owned(),
                url: Some(rb_origin_url.as_str().to_owned()),
                source_name: None,
                saved_at: Some("2026-12-28T07:00:00Z".to_owned()),
            },
            false,
        )
        .await
        .unwrap()
        .unwrap();

    // Opening Edition 1 redirects to Edition 2, and Edition 2's ItemReaderPayload preserves Origin B!
    let (st, rb_reader) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", ed1.id), &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(rb_reader["detail"]["id"], ed2.id);
    assert_eq!(rb_reader["rebroadcast"]["redirected_to_latest"], true);
    let rb_links = rb_reader["found_in"].as_array().unwrap();
    assert_eq!(rb_links.len(), 1);
    assert_eq!(rb_links[0]["target_entry_id"], rb_origin.id);

    // Lookup for shadowed older edition returns in_inbox=false while latest edition returns in_inbox=true!
    let (st, old_lookup) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(ed1_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(old_lookup["in_inbox"], false);

    let (st, new_lookup) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(ed2_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(new_lookup["in_inbox"], true);
}

#[tokio::test]
async fn lookup_and_reader_never_leak_untitled_private_feed_url_and_strip_found_in_inline_math() {
    let (db, app, auth) = setup_test_env().await;

    // Untitled private/credentialed feed (title = None -> entries.title falls back to feed_url).
    let secret_feed_url =
        Url::parse("http://user:secretpass@127.0.0.1:8080/private-rss.xml?token=SUPERSECRET")
            .unwrap();
    let priv_feed = db.feeds().create(FeedType::Rss, &secret_feed_url, None, None).await.unwrap();

    let src_url = Url::parse("https://public.example.com/private-feed-post").unwrap();
    let src_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&priv_feed.id),
            title: "Source From Private Feed",
            url: &src_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();

    // 1. Lookup for item in untitled private feed must NOT leak feed_url into feed_title.
    let (st, priv_lookup) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(src_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(priv_lookup["found"], true);
    assert!(
        priv_lookup.get("feed_title").is_none(),
        "untitled private feed_url must never leak into lookup.feed_title: {priv_lookup}"
    );

    // 2. Target item referencing src_item (with source_name = None) must NOT leak feed_url into
    //    ReaderFoundInLink.source_name, AND inline math in found_in titles/source_names must be stripped.
    let target_url = Url::parse("https://public.example.com/cited-from-private").unwrap();
    let (target, _) = db
        .items()
        .save_manual_input_with_tags(&ManualItemInput {
            url: &target_url,
            title: "Cited Article",
            summary: None,
            content_html: Some("<p>Body</p>"),
            thumbnail_url: None,
            audio_url: None,
            duration: None,
            content_type: ContentType::Article,
            tags: &[],
            found_in: Some(&FoundInSource {
                entry_id: Some(src_item.id.clone()),
                title: "Bounds $O(n)$".to_owned(),
                url: Some(src_url.as_str().to_owned()),
                source_name: None,
                saved_at: Some("2026-12-28T01:00:00Z".to_owned()),
            }),
        })
        .await
        .unwrap();
    db.items()
        .attach_found_in(
            &target.id,
            &FoundInSource {
                entry_id: Some("deleted-math-origin".to_owned()),
                title: "Proof of $x^2 + y^2$".to_owned(),
                url: Some("https://math.example.com/proof".to_owned()),
                source_name: Some("Journal $\\alpha$".to_owned()),
                saved_at: Some("2026-12-28T02:00:00Z".to_owned()),
            },
            false,
        )
        .await
        .unwrap()
        .unwrap();

    let (st, reader_json) =
        send_json(&app, "GET", &format!("/api/v1/items/{}/reader", target.id), &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    let links = reader_json["found_in"].as_array().unwrap();
    assert_eq!(links.len(), 2);
    assert!(
        links[0].get("source_name").is_none(),
        "untitled private feed_url must never leak into ReaderFoundInLink.source_name: {}",
        links[0]
    );
    assert_eq!(links[1]["title"], "Proof of x^2+y^2");
    assert_eq!(links[1]["source_name"], "Journal α");

    // detail.metadata.found_in also has inline math stripped by sanitize_item_detail_for_web!
    assert_eq!(reader_json["detail"]["metadata"]["found_in"][0]["title"], "Bounds O(n)");
    assert_eq!(reader_json["detail"]["metadata"]["found_in"][1]["title"], "Proof of x^2+y^2");

    // Lookup for target_url strips inline math on ItemLookupResponse.found_in titles & source_names.
    let (st, target_lookup) = send_json(
        &app,
        "GET",
        &format!("/api/v1/items/lookup?url={}", encode_query_component(target_url.as_str())),
        &auth,
        None,
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(target_lookup["found_in"][0]["title"], "Bounds O(n)");
    assert_eq!(target_lookup["found_in"][1]["title"], "Proof of x^2+y^2");
    assert_eq!(target_lookup["found_in"][1]["source_name"], "Journal α");
}

#[tokio::test]
async fn save_canonicalizes_youtube_avoids_book_and_podcast_hijacking_and_matches_versioned_arxiv()
{
    use roche_core::identity::{canonicalize_url_match_key, deterministic_item_id};

    let (db, app, auth) = setup_test_env().await;

    // 1. YouTube URL canonicalization on POST /api/v1/items/save:
    //    `youtu.be/{id}?t=42&si=...` and `youtube.com/watch?v={id}` produce identical deterministic
    //    UUIDs and `url_match_key` across Android and Server, and report `was_newly_inserted`.
    let expected_yt_url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
    let expected_yt_id = deterministic_item_id(None, expected_yt_url);
    let expected_yt_mk = canonicalize_url_match_key(expected_yt_url).unwrap();

    let (st, yt_first) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://youtu.be/dQw4w9WgXcQ?t=42&si=tracking123"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(yt_first["id"], expected_yt_id);
    assert_eq!(yt_first["url"], expected_yt_url);
    assert_eq!(yt_first["was_newly_inserted"], true);
    assert_eq!(yt_first["entry_kind"], "video");

    let stored_mk: Option<String> =
        sqlx::query_scalar("SELECT url_match_key FROM entries WHERE id = ?")
            .bind(&expected_yt_id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(stored_mk.as_deref(), Some(expected_yt_mk.as_str()));

    let (st, yt_second) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=share"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(yt_second["id"], expected_yt_id);
    assert_eq!(yt_second["was_newly_inserted"], false);

    // 2. Non-live catalog Book with URL is NOT hijacked by POST /api/v1/items/save.
    let book_url = "https://example.com/dune-book-landing";
    let book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Dune".to_owned(),
            url: Some(book_url.to_owned()),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();

    let (st, saved_page) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": book_url,
            "title": "Dune Web Essay",
            "found_in": {
                "entry_id": "src-book-ref",
                "title": "Reading List",
                "url": "https://example.com/reading-list"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(saved_page["was_newly_inserted"], true);
    assert_ne!(saved_page["id"], book.id, "must not hijack non-live catalog Book");
    assert_eq!(saved_page["entry_kind"], "article");
    assert_eq!(saved_page["in_want_to_read"], true);

    let reloaded_book = db.catalog().get_entry(&book.id).await.unwrap().unwrap();
    assert_eq!(reloaded_book.kind, EntryKind::Book);
    assert!(
        reloaded_book.metadata.get("found_in").is_none(),
        "catalog Book metadata must remain untouched"
    );
    let book_in_wtr: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(WANT_TO_READ_COLLECTION_ID)
    .bind(&book.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(book_in_wtr.is_none(), "catalog Book must not be added to want:read");

    // 3. Shared-URL podcast episodes (2+ live podcast_episodes sharing show homepage URL) are NOT
    //    hijacked by POST /api/v1/items/save; saving creates a dedicated standalone article, and
    //    re-saving deduplicates cleanly onto that standalone article.
    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://sharedpod.example.com/feed.xml").unwrap(),
            Some("Shared Pod"),
            None,
        )
        .await
        .unwrap();
    let shared_show_url = "https://sharedpod.example.com/";
    let shared_mk = canonicalize_url_match_key(shared_show_url).unwrap();
    let mut pod_ep_ids = Vec::new();
    for idx in 1..=2 {
        let ep = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: &format!("Shared Episode {idx}"),
                url: &Url::parse(&format!("https://sharedpod.example.com/ep-{idx}")).unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET url = ?, url_match_key = ? WHERE id = ?")
            .bind(shared_show_url)
            .bind(&shared_mk)
            .bind(&ep.id)
            .execute(db.pool())
            .await
            .unwrap();
        pod_ep_ids.push(ep.id);
    }

    let (st, standalone_1) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": shared_show_url, "title": "Shared Pod Homepage" })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(standalone_1["was_newly_inserted"], true);
    let standalone_id = standalone_1["id"].as_str().unwrap().to_owned();
    assert!(
        !pod_ep_ids.contains(&standalone_id),
        "saving shared show URL must not hijack an arbitrary podcast episode"
    );

    let (st, standalone_2) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": shared_show_url })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(standalone_2["id"], standalone_id);
    assert_eq!(standalone_2["was_newly_inserted"], false);

    // 4. Versioned arXiv parity: saving `2301.07041v2` deduplicates onto existing `2301.07041v1`.
    let (st, ar_v1) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://arxiv.org/abs/2301.07041v1",
            "title": "Versioned arXiv Paper"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(ar_v1["was_newly_inserted"], true);

    let (st, ar_v2) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": "https://arxiv.org/pdf/2301.07041v2.pdf"
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(ar_v2["id"], ar_v1["id"], "v2 arXiv save must dedup onto v1 paper");
    assert_eq!(ar_v2["was_newly_inserted"], false);

    // 5. Article-kind entry with a YouTube watch URL routes to `want:videos` on BOTH
    //    `POST /api/v1/items/{id}/found-in` AND `POST /api/v1/items/save`.
    let yt_on_article_url = Url::parse("https://www.youtube.com/watch?v=artVid00001").unwrap();
    let rss_feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://video-blog.example.com/rss.xml").unwrap(),
            Some("Video Blog"),
            None,
        )
        .await
        .unwrap();
    let yt_as_article = db
        .items()
        .create(&NewItem {
            feed_id: Some(&rss_feed.id),
            title: "Embedded YouTube Post",
            url: &yt_on_article_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert_eq!(yt_as_article.entry_kind, EntryKind::Article);

    let (st, attach_yt) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", yt_as_article.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": "src-yt-ref",
                "title": "Newsletter",
                "url": "https://newsletter.example.com/1"
            },
            "add_to_queue": true
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(attach_yt["in_queue"], true);

    let in_want_videos: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries ce
         JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE cs.slug = 'want:videos' AND ce.entry_id = ?",
    )
    .bind(&yt_as_article.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_want_videos.is_some(), "YouTube URL on Article entry must route to want:videos");
    let in_want_read: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(WANT_TO_READ_COLLECTION_ID)
    .bind(&yt_as_article.id)
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(in_want_read.is_none(), "YouTube URL must not be placed in want:read");
}

#[tokio::test]
async fn resave_preserves_read_at_and_state_on_finished_and_feed_entries_only_clearing_dismissed_manual()
 {
    use roche_core::UtcDateTime;

    let (db, app, auth) = setup_test_env().await;

    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://preserve.example.com/rss.xml").unwrap(),
            Some("Preserve Blog"),
            None,
        )
        .await
        .unwrap();

    // 1. Dismissed feed entry with explicit `read_at`: resaving preserves `inbox_state = 'dismissed'`
    //    and `read_at` verbatim!
    let dismissed_feed_url = Url::parse("https://preserve.example.com/dismissed-feed").unwrap();
    let dismissed_feed_item = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Dismissed Feed Post",
            url: &dismissed_feed_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    assert!(db.items().dismiss(&dismissed_feed_item.id).await.unwrap());
    let feed_read_ts = UtcDateTime::parse_rfc3339("2026-12-20T09:15:00Z").unwrap();
    sqlx::query("UPDATE entry_state SET read_at = ? WHERE entry_id = ?")
        .bind(feed_read_ts)
        .bind(&dismissed_feed_item.id)
        .execute(db.pool())
        .await
        .unwrap();

    let (st, resaved_feed) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": dismissed_feed_url.as_str() })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(resaved_feed["id"], dismissed_feed_item.id);
    assert_eq!(resaved_feed["was_newly_inserted"], false);
    assert_eq!(resaved_feed["in_want_to_read"], true);
    let (inbox_after, read_at_after): (String, Option<UtcDateTime>) =
        sqlx::query_as("SELECT inbox_state, read_at FROM entry_state WHERE entry_id = ?")
            .bind(&dismissed_feed_item.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(inbox_after, "dismissed", "resaving feed item must not mutate inbox_state");
    assert_eq!(read_at_after, Some(feed_read_ts), "resaving feed item must preserve read_at");

    // 2. Non-feed finished manual entry: resaving preserves `read_at` AND `consumption_log`!
    let fin_manual_url = Url::parse("https://preserve.example.com/finished-manual").unwrap();
    let (fin_manual, _) =
        db.items().save_manual_with_tags(&fin_manual_url, "Finished Manual", &[]).await.unwrap();
    db.items().finish_reader_item(&fin_manual.id, Some("Completed")).await.unwrap();
    let fin_read_before: Option<UtcDateTime> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&fin_manual.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(fin_read_before.is_some());

    let (st, resaved_fin) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": fin_manual_url.as_str() })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(resaved_fin["id"], fin_manual.id);
    assert_eq!(resaved_fin["was_newly_inserted"], false);
    assert_eq!(resaved_fin["in_want_to_read"], true);
    assert_eq!(resaved_fin["is_finished"], true);
    let fin_read_after: Option<UtcDateTime> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&fin_manual.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert_eq!(
        fin_read_after, fin_read_before,
        "resaving finished non-feed item must preserve read_at"
    );
    let log_count: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
    )
    .bind(&fin_manual.id)
    .fetch_one(db.pool())
    .await
    .unwrap();
    assert_eq!(log_count, 1);

    // 3. Non-feed dismissed (non-finished) manual entry: resaving clears `read_at` back to NULL
    //    and sets `inbox_state = 'none'`.
    let dis_manual_url = Url::parse("https://preserve.example.com/dismissed-manual").unwrap();
    let (dis_manual, _) =
        db.items().save_manual_with_tags(&dis_manual_url, "Dismissed Manual", &[]).await.unwrap();
    assert!(db.items().dismiss(&dis_manual.id).await.unwrap());
    let dis_read_before: Option<UtcDateTime> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&dis_manual.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(dis_read_before.is_some());

    let (st, resaved_dis) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": dis_manual_url.as_str() })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(resaved_dis["id"], dis_manual.id);
    assert_eq!(resaved_dis["status"], "unread");
    assert_eq!(resaved_dis["in_want_to_read"], true);
    let dis_read_after: Option<UtcDateTime> =
        sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
            .bind(&dis_manual.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
    assert!(dis_read_after.is_none(), "resaving dismissed non-feed item must clear read_at");
}

#[tokio::test]
async fn undo_queue_deletes_untouched_newly_inserted_and_preserves_touched_or_existing_entries() {
    use roche_core::identity::item_natural_key;

    let (db, app, auth) = setup_test_env().await;

    // 1. Newly inserted untouched article -> removed from want:read AND deleted cleanly with
    //    both `collection_entry` and `item` tombstones!
    let art_url = "https://example.com/undo-untouched-article";
    let (st, saved_art) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({
            "url": art_url,
            "title": "Untouched Article",
            "found_in": {
                "entry_id": "origin-undo-1",
                "title": "Origin",
                "url": "https://origin.example.com/u1"
            }
        })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(saved_art["was_newly_inserted"], true);
    let art_id = saved_art["id"].as_str().unwrap().to_owned();

    let (st, undo_art) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{art_id}/undo-queue"),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_art["removed_from_queue"], true);
    assert_eq!(undo_art["deleted_entry"], true);

    let (st, _) = send_json(&app, "GET", &format!("/api/v1/items/{art_id}"), &auth, None).await;
    assert_eq!(st, StatusCode::NOT_FOUND);
    assert!(db.catalog().get_entry(&art_id).await.unwrap().is_none());

    let ce_tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = ? AND natural_key = ?",
    )
    .bind(ActivityEntityType::CollectionEntry.as_str())
    .bind(collection_entry_natural_key(WANT_TO_READ_COLLECTION_ID, &art_id))
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(ce_tomb.is_some(), "undo-queue must record collection_entry tombstone");

    let item_tomb: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM sync_tombstones WHERE entity_type = ? AND natural_key = ?",
    )
    .bind(ActivityEntityType::Item.as_str())
    .bind(item_natural_key(None, art_url))
    .fetch_optional(db.pool())
    .await
    .unwrap();
    assert!(item_tomb.is_some(), "undo-queue deleting entry must record item tombstone");

    // 2. Newly inserted untouched YouTube video (in want:videos) -> deleted cleanly!
    let (st, saved_vid) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": "https://youtu.be/undoVid0001" })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(saved_vid["was_newly_inserted"], true);
    let vid_id = saved_vid["id"].as_str().unwrap().to_owned();

    let (st, undo_vid) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{vid_id}/undo-queue"),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_vid["removed_from_queue"], true);
    assert_eq!(undo_vid["deleted_entry"], true);
    assert!(db.catalog().get_entry(&vid_id).await.unwrap().is_none());

    // 3. Newly inserted article that gets STARRED before Undo -> ONLY detached from want:read,
    //    NOT deleted!
    let (st, starred_art) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": "https://example.com/undo-starred", "title": "Starred Article" })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let starred_id = starred_art["id"].as_str().unwrap().to_owned();
    db.items().toggle_star(&starred_id).await.unwrap();

    let (st, undo_starred) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{starred_id}/undo-queue"),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_starred["removed_from_queue"], true);
    assert_eq!(undo_starred["deleted_entry"], false);
    let survived_starred = db.items().get(&starred_id).await.unwrap().unwrap();
    assert!(!survived_starred.in_want_to_read);
    assert!(survived_starred.is_favorite);

    // 4. Newly inserted article with user edit (`edited_hlc`) -> ONLY detached, NOT deleted!
    let (st, edited_art) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": "https://example.com/undo-edited", "title": "Edited Article" })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    let edited_id = edited_art["id"].as_str().unwrap().to_owned();
    db.catalog()
        .update_entry(
            &edited_id,
            &crate::db::UpdateEntryInput {
                title: Some("User Renamed Title".to_owned()),
                ..Default::default()
            },
        )
        .await
        .unwrap();

    let (st, undo_edited) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{edited_id}/undo-queue"),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_edited["removed_from_queue"], true);
    assert_eq!(undo_edited["deleted_entry"], false);
    assert!(db.items().get(&edited_id).await.unwrap().is_some());

    // 5. Existing feed item queued via save (`was_newly_inserted = false`, or even forged `true`)
    //    -> ONLY detached from want:read, feed entry survives intact!
    let feed = db
        .feeds()
        .create(
            FeedType::Rss,
            &Url::parse("https://undo-feed.example.com/rss.xml").unwrap(),
            Some("Undo Feed"),
            None,
        )
        .await
        .unwrap();
    let feed_post_url = Url::parse("https://undo-feed.example.com/post-1").unwrap();
    let feed_post = db
        .items()
        .create(&NewItem {
            feed_id: Some(&feed.id),
            title: "Feed Post",
            url: &feed_post_url,
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Article,
        })
        .await
        .unwrap();
    let (st, queued_feed) = send_json(
        &app,
        "POST",
        "/api/v1/items/save",
        &auth,
        Some(&json!({ "url": feed_post_url.as_str() })),
    )
    .await;
    assert_eq!(st, StatusCode::CREATED);
    assert_eq!(queued_feed["was_newly_inserted"], false);

    let (st, undo_feed) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/undo-queue", feed_post.id),
        &auth,
        Some(&json!({ "was_newly_inserted": false })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_feed["removed_from_queue"], true);
    assert_eq!(undo_feed["deleted_entry"], false);
    let surviving_feed_post = db.items().get(&feed_post.id).await.unwrap().unwrap();
    assert!(!surviving_feed_post.in_want_to_read);
    assert_eq!(surviving_feed_post.feed_id.as_deref(), Some(feed.id.as_str()));

    // 6. Merged `{dup_id}` follows `merged_into_id`, detaches canonical target from want:read,
    //    and never deletes a canonical entry referenced by a merged duplicate.
    let (dup, _) = db
        .items()
        .save_manual_with_tags(&Url::parse("https://example.com/undo-dup").unwrap(), "Dup", &[])
        .await
        .unwrap();
    let (canon, _) = db
        .items()
        .save_manual_with_tags(&Url::parse("https://example.com/undo-canon").unwrap(), "Canon", &[])
        .await
        .unwrap();
    db.catalog().merge_entries(&dup.id, &canon.id).await.unwrap();

    let (st, undo_merged) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/undo-queue", dup.id),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(undo_merged["removed_from_queue"], true);
    assert_eq!(undo_merged["deleted_entry"], false);
    assert!(!db.items().get(&canon.id).await.unwrap().unwrap().in_want_to_read);

    // 7. Unknown ID and non-live catalog Book return 404.
    let (st, _) = send_json(
        &app,
        "POST",
        "/api/v1/items/does-not-exist/undo-queue",
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);

    let book = db
        .catalog()
        .upsert_entry(&UpsertEntryInput {
            kind: Some(EntryKind::Book),
            title: "Non-Live Book".to_owned(),
            ..UpsertEntryInput::default()
        })
        .await
        .unwrap();
    let (st, _) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/undo-queue", book.id),
        &auth,
        Some(&json!({ "was_newly_inserted": true })),
    )
    .await;
    assert_eq!(st, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn simulcast_and_rebroadcast_self_group_found_in_rejected_while_distinct_shared_url_episodes_allowed()
 {
    use roche_core::{
        UtcDateTime, identity::canonicalize_url_match_key, simulcast::EntryLinkOrigin,
    };

    let (db, app, auth) = setup_test_env().await;

    let pod_feed = db
        .feeds()
        .create(
            FeedType::Podcast,
            &Url::parse("https://selfgroup-pod.example.com/rss.xml").unwrap(),
            Some("SelfGroup Pod"),
            None,
        )
        .await
        .unwrap();
    let yt_feed = db
        .feeds()
        .create(
            FeedType::Youtube,
            &Url::parse(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCbbbbbbbbbbbbbbbbbbbbbb",
            )
            .unwrap(),
            Some("SelfGroup Video"),
            None,
        )
        .await
        .unwrap();

    // 1. Simulcast pair: Podcast episode + YouTube video.
    let pod_ep = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Own Podcast Episode",
            url: &Url::parse("https://selfgroup-pod.example.com/ep-1").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let yt_vid = db
        .items()
        .create(&NewItem {
            feed_id: Some(&yt_feed.id),
            title: "Own YouTube Video",
            url: &Url::parse("https://www.youtube.com/watch?v=selfGrp0001").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Video,
        })
        .await
        .unwrap();
    db.simulcast()
        .link_entries(&pod_ep.id, &yt_vid.id, EntryLinkOrigin::Manual, None)
        .await
        .unwrap();

    let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&yt_vid.id)
        .fetch_one(db.pool())
        .await
        .unwrap();

    // Attaching pod_ep (by entry_id OR by URL-only) onto linked yt_vid MUST be rejected at write time!
    for body in [
        json!({
            "found_in": {
                "entry_id": pod_ep.id,
                "title": "Own Podcast Episode",
                "url": pod_ep.url.as_str()
            },
            "add_to_queue": true
        }),
        json!({
            "found_in": {
                "title": "Own Podcast Episode URL Only",
                "url": pod_ep.url.as_str()
            },
            "add_to_queue": true
        }),
    ] {
        let (st, resp) = send_json(
            &app,
            "POST",
            &format!("/api/v1/items/{}/found-in", yt_vid.id),
            &auth,
            Some(&body),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(
            resp["found_in"],
            json!([]),
            "simulcast counterpart must be rejected from found_in"
        );
    }

    let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
        .bind(&yt_vid.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(hlc_after, hlc_before, "rejected self-group provenance must not bump entries.hlc");

    // Queue payload must NOT show `↳ via <Own Podcast Episode>` for yt_vid!
    let (st, queues_json) = send_json(&app, "GET", "/api/v1/catalog/queues", &auth, None).await;
    assert_eq!(st, StatusCode::OK);
    assert!(
        queues_json["found_in_by_entry_id"].get(&yt_vid.id).is_none(),
        "yt_vid must not carry self-group found_in in Queue"
    );

    // 2. Rebroadcast chain (ed1 -> ed2, including has_updates=true) rejects cross-edition found_in.
    let ed1 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Original Edition",
            url: &Url::parse("https://selfgroup-pod.example.com/rb-1").unwrap(),
            author: None,
            published_at: Some(UtcDateTime::from_ymd_hms(2025, 1, 1, 0, 0, 0).unwrap()),
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let ed2 = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Updated Rebroadcast Edition",
            url: &Url::parse("https://selfgroup-pod.example.com/rb-2").unwrap(),
            author: None,
            published_at: Some(UtcDateTime::from_ymd_hms(2026, 6, 1, 0, 0, 0).unwrap()),
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    db.rebroadcast().link_entries_manual(&ed1.id, &ed2.id, true).await.unwrap();

    let (st, rb_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", ed2.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": ed1.id,
                "title": "Original Edition",
                "url": ed1.url.as_str()
            },
            "add_to_queue": false
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(
        rb_resp["found_in"],
        json!([]),
        "rebroadcast counterpart must be rejected from found_in"
    );

    // 3. Two DISTINCT UNLINKED podcast episodes sharing a show homepage URL MUST NOT be falsely
    //    rejected as secondary self-references when `source.entry_id` is `Some(...)`!
    let shared_home = "https://shared-show-home.example.com/";
    let shared_mk = canonicalize_url_match_key(shared_home).unwrap();
    let ep_a = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Distinct Episode A",
            url: &Url::parse("https://shared-show-home.example.com/ep-a").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    let ep_b = db
        .items()
        .create(&NewItem {
            feed_id: Some(&pod_feed.id),
            title: "Distinct Episode B",
            url: &Url::parse("https://shared-show-home.example.com/ep-b").unwrap(),
            author: None,
            published_at: None,
            summary: None,
            content_type: ContentType::Audio,
        })
        .await
        .unwrap();
    for eid in [&ep_a.id, &ep_b.id] {
        sqlx::query("UPDATE entries SET url = ?, url_match_key = ? WHERE id = ?")
            .bind(shared_home)
            .bind(&shared_mk)
            .bind(eid)
            .execute(db.pool())
            .await
            .unwrap();
    }

    let (st, ep_resp) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", ep_b.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": ep_a.id,
                "title": "Distinct Episode A",
                "url": shared_home
            },
            "add_to_queue": false
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    let ep_links = ep_resp["found_in"].as_array().unwrap();
    assert_eq!(
        ep_links.len(),
        1,
        "distinct podcast episode sharing show homepage URL must NOT be rejected as self-ref"
    );
    assert_eq!(ep_links[0]["target_entry_id"], ep_a.id);

    // 4. Verify HTTP `POST /api/v1/items/{id}/found-in` (`add_to_queue: false`) advances
    //    `entries.sync_seq` and exports via incremental `merge_peer_state(since_seq)`.
    let baseline_seq: i64 = sqlx::query_scalar("SELECT current_seq FROM sync_clock WHERE id = 1")
        .fetch_one(db.pool())
        .await
        .unwrap();
    let (st, http_attach) = send_json(
        &app,
        "POST",
        &format!("/api/v1/items/{}/found-in", ep_a.id),
        &auth,
        Some(&json!({
            "found_in": {
                "entry_id": "http-sync-origin",
                "title": "HTTP Sync Origin",
                "url": "https://origin.example.com/http-sync"
            },
            "add_to_queue": false
        })),
    )
    .await;
    assert_eq!(st, StatusCode::OK);
    assert_eq!(http_attach["in_queue"], false);

    let seq_after: i64 = sqlx::query_scalar("SELECT sync_seq FROM entries WHERE id = ?")
        .bind(&ep_a.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(seq_after > baseline_seq);

    let (sync_resp, _) = db
        .sync()
        .merge_peer_state(&crate::db::PeerSyncRequest {
            peer_id: "http-found-in-peer".to_owned(),
            since_seq: baseline_seq,
            ..crate::db::PeerSyncRequest::default()
        })
        .await
        .unwrap();
    let exported = sync_resp
        .entries
        .iter()
        .find(|e| e.id == ep_a.id)
        .expect("incremental sync must include entry updated via POST /found-in");
    let exported_fi = roche_core::found_in::extract_found_in_from_value(exported.metadata.as_ref());
    assert_eq!(exported_fi.len(), 1);
    assert_eq!(exported_fi[0].entry_id.as_deref(), Some("http-sync-origin"));
}
