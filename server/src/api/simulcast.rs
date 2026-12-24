use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use roche_core::{
    UtcDateTime,
    feeds::resolve_and_validate_favicon_url,
    math::strip_inline_math_delimiters,
    media_urls::{resolve_and_validate_thumbnail_url, youtube_thumbnail_url},
    url_guard::parse_public_url,
};
use serde::{Deserialize, Serialize};

use super::{
    error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
    http_auth::RequestSecurityContext,
    views::{
        ReaderLinkedSource, build_reader_linked_sources, links::sanitize_non_local_href,
        resolve_web_favicon_candidates, sanitize_opt_plain,
    },
};
use crate::{
    db::{FeedLinkView, LinkCandidateRow},
    domain::{ContentType, EntryKind, FeedType},
    service::{FeedLinkSuggestionView, RocheService, SimulcastScanOptions, SimulcastScanReport},
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct LinkEntriesRequest {
    target_entry_id: String,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct EntryLinksResponse {
    entry_id: String,
    linked_sources: Vec<ReaderLinkedSource>,
}

#[derive(Debug, Default, Deserialize)]
pub(super) struct LinkCandidatesQuery {
    #[serde(default)]
    q: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct LinkCandidateItem {
    entry_id: String,
    title: String,
    url: Option<String>,
    thumbnail_url: Option<String>,
    feed_id: Option<String>,
    feed_title: Option<String>,
    feed_type: Option<FeedType>,
    feed_thumbnail_url: Option<String>,
    favicon_candidates: Vec<String>,
    entry_kind: EntryKind,
    content_type: ContentType,
    published_at: Option<UtcDateTime>,
    duration: Option<i64>,
}

impl LinkCandidateItem {
    fn from_row(row: LinkCandidateRow, https_only: bool) -> Self {
        let base_url = row.url.as_deref().and_then(|u| parse_public_url(u).ok());
        let thumbnail_url = row
            .thumbnail_url
            .as_deref()
            .and_then(|u| resolve_and_validate_thumbnail_url(u, base_url.as_ref()))
            .or_else(|| base_url.as_ref().and_then(youtube_thumbnail_url));
        let feed_thumbnail_url = row.feed_thumbnail_url.as_deref().and_then(|u| {
            resolve_and_validate_favicon_url(
                u,
                row.feed_site_url.as_deref().or(row.feed_url.as_deref()).or(row.url.as_deref()),
            )
        });
        let favicon_candidates = resolve_web_favicon_candidates(
            row.feed_thumbnail_url.as_deref(),
            row.feed_site_url.as_deref(),
            row.feed_url.as_deref(),
            row.url.as_deref(),
            https_only,
        );
        Self {
            entry_id: row.entry_id,
            title: strip_inline_math_delimiters(&row.title),
            url: row.url.as_deref().and_then(sanitize_non_local_href).map(str::to_owned),
            thumbnail_url,
            feed_id: row.feed_id,
            feed_title: row
                .feed_title
                .as_deref()
                .map(strip_inline_math_delimiters)
                .filter(|s| !s.trim().is_empty()),
            feed_type: row.feed_type,
            feed_thumbnail_url,
            favicon_candidates,
            entry_kind: row.entry_kind,
            content_type: row.content_type,
            published_at: row.published_at,
            duration: row.duration,
        }
    }
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct LinkCandidatesResponse {
    candidates: Vec<LinkCandidateItem>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct FeedLinksResponse {
    links: Vec<FeedLinkView>,
    #[serde(default)]
    suggestions: Vec<FeedLinkSuggestionView>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct SimulcastScanRequest {
    #[serde(default)]
    dry_run: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    feed_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[allow(clippy::struct_field_names)]
pub(super) struct FeedLinkMutationRequest {
    feed_a_id: String,
    feed_b_id: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    static_video_feed_id: Option<String>,
}

fn sanitize_feed_link_view(view: &mut FeedLinkView, https_only: bool) {
    sanitize_opt_plain(&mut view.feed_a_title);
    sanitize_opt_plain(&mut view.feed_b_title);
    view.feed_a_favicon_candidates = resolve_web_favicon_candidates(
        view.feed_a_thumbnail_url.as_deref(),
        view.feed_a_site_url.as_deref(),
        Some(view.feed_a_url.as_str()),
        None,
        https_only,
    );
    view.feed_b_favicon_candidates = resolve_web_favicon_candidates(
        view.feed_b_thumbnail_url.as_deref(),
        view.feed_b_site_url.as_deref(),
        Some(view.feed_b_url.as_str()),
        None,
        https_only,
    );
    view.feed_a_thumbnail_url = view.feed_a_thumbnail_url.as_deref().and_then(|u| {
        resolve_and_validate_favicon_url(
            u,
            view.feed_a_site_url.as_deref().or(Some(view.feed_a_url.as_str())),
        )
    });
    view.feed_b_thumbnail_url = view.feed_b_thumbnail_url.as_deref().and_then(|u| {
        resolve_and_validate_favicon_url(
            u,
            view.feed_b_site_url.as_deref().or(Some(view.feed_b_url.as_str())),
        )
    });
}

fn hydrate_feed_link_suggestion_for_web(view: &mut FeedLinkSuggestionView, https_only: bool) {
    view.feed_a_favicon_candidates = resolve_web_favicon_candidates(
        view.feed_a_thumbnail_url.as_deref(),
        view.feed_a_site_url.as_deref(),
        Some(view.feed_a_url.as_str()),
        None,
        https_only,
    );
    view.feed_b_favicon_candidates = resolve_web_favicon_candidates(
        view.feed_b_thumbnail_url.as_deref(),
        view.feed_b_site_url.as_deref(),
        Some(view.feed_b_url.as_str()),
        None,
        https_only,
    );
    view.feed_a_thumbnail_url = view.feed_a_thumbnail_url.as_deref().and_then(|u| {
        resolve_and_validate_favicon_url(
            u,
            view.feed_a_site_url.as_deref().or(Some(view.feed_a_url.as_str())),
        )
    });
    view.feed_b_thumbnail_url = view.feed_b_thumbnail_url.as_deref().and_then(|u| {
        resolve_and_validate_favicon_url(
            u,
            view.feed_b_site_url.as_deref().or(Some(view.feed_b_url.as_str())),
        )
    });
}

async fn build_entry_links_response(
    service: &RocheService,
    entry_id: &str,
    https_only: bool,
) -> Result<EntryLinksResponse, ApiError> {
    let detail = service.items().get(entry_id).await?;
    let feed = match detail.item.feed_id.as_deref() {
        Some(fid) => service.feeds().get(fid).await.ok(),
        None => None,
    };
    let siblings = service.db().simulcast().list_linked_entries(&detail.item.id).await?;
    let linked_sources =
        build_reader_linked_sources(&detail.item, feed.as_ref(), &siblings, https_only);
    Ok(EntryLinksResponse { entry_id: detail.item.id, linked_sources })
}

pub(super) async fn entry_links_create(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<LinkEntriesRequest>,
) -> Result<Json<EntryLinksResponse>, ApiError> {
    let outcome = service.simulcast().link_entries(&entry_id, &req.target_entry_id).await?;
    Ok(Json(
        build_entry_links_response(&service, &outcome.resolved_entry_id, sec.forwarded_https)
            .await?,
    ))
}

pub(super) async fn entry_links_delete(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath((entry_id, target_id)): ProblemPath<(String, String)>,
) -> Result<Json<EntryLinksResponse>, ApiError> {
    let resolved_entry_id = service.simulcast().unlink_entry_pair(&entry_id, &target_id).await?;
    Ok(Json(build_entry_links_response(&service, &resolved_entry_id, sec.forwarded_https).await?))
}

pub(super) async fn entry_split_post(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<Json<EntryLinksResponse>, ApiError> {
    let outcome = service.simulcast().split_entry(&entry_id).await?;
    Ok(Json(
        build_entry_links_response(&service, &outcome.resolved_entry_id, sec.forwarded_https)
            .await?,
    ))
}

pub(super) async fn entry_link_candidates_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<LinkCandidatesQuery>,
) -> Result<Json<LinkCandidatesResponse>, ApiError> {
    let rows =
        service.simulcast().search_link_candidates(&entry_id, q.q.as_deref(), q.limit).await?;
    let candidates =
        rows.into_iter().map(|row| LinkCandidateItem::from_row(row, sec.forwarded_https)).collect();
    Ok(Json(LinkCandidatesResponse { candidates }))
}

pub(super) async fn feed_links_list(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<FeedLinksResponse>, ApiError> {
    let mut links = service.db().simulcast().list_feed_links().await?;
    for link in &mut links {
        sanitize_feed_link_view(link, sec.forwarded_https);
    }
    let mut suggestions = service.simulcast().list_feed_link_suggestions().await?;
    for suggestion in &mut suggestions {
        hydrate_feed_link_suggestion_for_web(suggestion, sec.forwarded_https);
    }
    Ok(Json(FeedLinksResponse { links, suggestions }))
}

pub(super) async fn simulcast_scan_post(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    OptionalProblemJson(req): OptionalProblemJson<SimulcastScanRequest>,
) -> Result<Json<SimulcastScanReport>, ApiError> {
    let mut report = service
        .simulcast()
        .scan(SimulcastScanOptions { dry_run: req.dry_run, feed_id: req.feed_id })
        .await?;
    for suggestion in &mut report.proposed_feed_links {
        hydrate_feed_link_suggestion_for_web(suggestion, sec.forwarded_https);
    }
    for suggestion in &mut report.suggested_feed_links {
        hydrate_feed_link_suggestion_for_web(suggestion, sec.forwarded_https);
    }
    Ok(Json(report))
}

pub(super) async fn feed_links_create(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<FeedLinkMutationRequest>,
) -> Result<Json<FeedLinkView>, ApiError> {
    let mut view = service
        .simulcast()
        .create_feed_link(&req.feed_a_id, &req.feed_b_id, req.static_video_feed_id.as_deref())
        .await?;
    sanitize_feed_link_view(&mut view, sec.forwarded_https);
    Ok(Json(view))
}

pub(super) async fn feed_links_update(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<FeedLinkMutationRequest>,
) -> Result<Json<FeedLinkView>, ApiError> {
    let mut view = service
        .simulcast()
        .update_feed_link(&req.feed_a_id, &req.feed_b_id, req.static_video_feed_id.as_deref())
        .await?;
    sanitize_feed_link_view(&mut view, sec.forwarded_https);
    Ok(Json(view))
}

pub(super) async fn feed_links_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath((first_feed_id, second_feed_id)): ProblemPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    service.simulcast().delete_feed_link(&first_feed_id, &second_feed_id).await?;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use axum::{
        Router,
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use jiff::SignedDuration;
    use roche_core::{UtcDateTime, domain::AudioQueuePlacement};
    use serde_json::Value;
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::ApiRoutes,
        db::{ContentType, CreateFeedParams, Db, FeedType, NewItem},
        ingest::OfflineFeedFetcher,
        service::create_device_token,
    };

    async fn call_api(
        app: &Router,
        method: &str,
        uri: &str,
        auth: &str,
        body: Option<&str>,
    ) -> (StatusCode, Vec<u8>) {
        let builder =
            Request::builder().method(method).uri(uri).header(header::AUTHORIZATION, auth);
        let req = match body {
            Some(json_str) => builder
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(json_str.to_owned())),
            None => builder.body(Body::empty()),
        }
        .unwrap();
        let resp = app.clone().oneshot(req).await.unwrap();
        let status = resp.status();
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.unwrap().to_vec();
        (status, bytes)
    }

    async fn call_json(
        app: &Router,
        method: &str,
        uri: &str,
        auth: &str,
        body: Option<&str>,
    ) -> Value {
        let (status, bytes) = call_api(app, method, uri, auth, body).await;
        assert_eq!(
            status,
            StatusCode::OK,
            "{method} {uri} returned {status}: {}",
            String::from_utf8_lossy(&bytes)
        );
        serde_json::from_slice(&bytes).unwrap()
    }

    #[tokio::test]
    async fn unified_reader_and_simulcast_rest_endpoints_work_and_sanitize_ssrf() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "simulcast-api-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        // 1. Seed Podcast feed + episode (with audio enclosure, chapters, sparse show notes)
        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://mindscape.example.com/podcast.xml").unwrap(),
                Some("Mindscape $O(1)$ Podcast"),
                None,
            )
            .await
            .unwrap();
        let pod_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Ep 300: Quantum Gravity",
                url: &Url::parse("https://mindscape.example.com/ep300").unwrap(),
                author: Some("Sean Carroll"),
                published_at: None,
                summary: Some("Short pod teaser"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:ep300', ?, 'audio', 'https://cdn.mindscape.example.com/ep300.mp3', 3900)",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE entries
             SET metadata_json = '{\"chapters\":[{\"start_ms\":0,\"title\":\"Intro\"},{\"start_ms\":600000,\"title\":\"Main $E=mc^2$\"}]}',
                 thumbnail_url = 'https://cdn.mindscape.example.com/cover.jpg'
             WHERE id = ?",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Short show notes.</p>', 'audio')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        db.audio_queue()
            .add_to_audio_queue(&pod_item.id, AudioQueuePlacement::End, None)
            .await
            .unwrap();

        // 2. Seed YouTube feed + video (with YouTube URL, thumbnail, duration, empty HTML)
        let yt_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC5234567890123456789012",
                )
                .unwrap(),
                Some("Mindscape YouTube"),
                None,
            )
            .await
            .unwrap();
        let yt_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Ep 300: Quantum Gravity (Video)",
                url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                author: Some("Sean Carroll"),
                published_at: None,
                summary: Some("Watch on YouTube"),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('ytmeta:ep300', ?, 'video', 'https://www.youtube.com/watch?v=dQw4w9WgXcQ', 4200)",
        )
        .bind(&yt_item.id)
        .execute(db.pool())
        .await
        .unwrap();

        // 3. Seed Website RSS feed + rich article HTML
        let web_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://blog.mindscape.example.com/rss.xml").unwrap(),
                Some("Mindscape Blog"),
                None,
            )
            .await
            .unwrap();
        let web_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&web_feed.id),
                title: "Quantum Gravity Full Transcript",
                url: &Url::parse("https://blog.mindscape.example.com/ep300").unwrap(),
                author: Some("Sean Carroll"),
                published_at: None,
                summary: Some("Full transcript"),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let long_prose =
            format!("<article><p>{}</p></article>", "Quantum gravity discussion. ".repeat(40));
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, ?, 'article')
             ON CONFLICT(entry_id) DO UPDATE SET content_html = excluded.content_html",
        )
        .bind(&web_item.id)
        .bind(&long_prose)
        .execute(db.pool())
        .await
        .unwrap();

        // Set newer non-zero progress on Podcast (0.45) vs older on YouTube (0.10)
        let now = UtcDateTime::now();
        let older = now - SignedDuration::from_mins(10);
        sqlx::query(
            "UPDATE entry_state SET progress = 0.45, interaction_updated_at = ? WHERE entry_id = ?",
        )
        .bind(now)
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE entry_state SET progress = 0.10, interaction_updated_at = ? WHERE entry_id = ?",
        )
        .bind(older)
        .bind(&yt_item.id)
        .execute(db.pool())
        .await
        .unwrap();

        // 4. Link candidates endpoint finds YouTube and Website before linking
        let cands = call_json(
            &app,
            "GET",
            &format!("/api/v1/entries/{}/link-candidates?q=Quantum&limit=10", pod_item.id),
            &auth,
            None,
        )
        .await;
        let cand_ids: Vec<&str> = cands["candidates"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| c["entry_id"].as_str().unwrap())
            .collect();
        assert!(cand_ids.contains(&yt_item.id.as_str()));
        assert!(cand_ids.contains(&web_item.id.as_str()));
        assert!(!cand_ids.contains(&pod_item.id.as_str()));

        // 5. Link Podcast <-> YouTube and Podcast <-> Website via REST API (clique closure -> 3-way)
        let link1 = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/links", pod_item.id),
            &auth,
            Some(&serde_json::json!({ "target_entry_id": yt_item.id }).to_string()),
        )
        .await;
        assert_eq!(link1["linked_sources"].as_array().unwrap().len(), 2);

        let link2 = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/links", pod_item.id),
            &auth,
            Some(&serde_json::json!({ "target_entry_id": web_item.id }).to_string()),
        )
        .await;
        assert_eq!(link2["linked_sources"].as_array().unwrap().len(), 3);

        // 6. Create & update feed_links marking YouTube feed as static_video_feed_id
        let fl_created = call_json(
            &app,
            "POST",
            "/api/v1/feed-links",
            &auth,
            Some(
                &serde_json::json!({
                    "feed_a_id": pod_feed.id,
                    "feed_b_id": yt_feed.id,
                    "static_video_feed_id": yt_feed.id
                })
                .to_string(),
            ),
        )
        .await;
        assert_eq!(fl_created["static_video_feed_id"], yt_feed.id);
        let fl_list = call_json(&app, "GET", "/api/v1/feed-links", &auth, None).await;
        assert_eq!(fl_list["links"].as_array().unwrap().len(), 1);

        // 7. Unified Reader opened from BOTH Podcast ID and YouTube ID returns identical audio_source,
        //    video_source (with is_static_video=true), rich article content_html, podcast chapters,
        //    and group_progress!
        for opened_id in [&pod_item.id, &yt_item.id] {
            let reader =
                call_json(&app, "GET", &format!("/api/v1/items/{opened_id}/reader"), &auth, None)
                    .await;

            assert_eq!(reader["linked_sources"].as_array().unwrap().len(), 3);
            let current_entries: Vec<&str> = reader["linked_sources"]
                .as_array()
                .unwrap()
                .iter()
                .filter(|s| s["is_current"] == true)
                .map(|s| s["entry_id"].as_str().unwrap())
                .collect();
            assert_eq!(current_entries, vec![opened_id.as_str()]);

            assert_eq!(reader["audio_source"]["entry_id"], pod_item.id);
            assert_eq!(reader["audio_source"]["feed_id"], pod_feed.id);
            assert_eq!(reader["audio_source"]["feed_title"], "Mindscape O(1) Podcast");
            assert_eq!(
                reader["audio_source"]["audio_url"],
                "https://cdn.mindscape.example.com/ep300.mp3"
            );
            assert_eq!(reader["audio_source"]["duration"], 3900);
            assert_eq!(reader["audio_source"]["in_audio_queue"], true);

            assert_eq!(reader["video_source"]["entry_id"], yt_item.id);
            assert_eq!(reader["video_source"]["feed_id"], yt_feed.id);
            assert_eq!(reader["video_source"]["youtube_video_id"], "dQw4w9WgXcQ");
            assert_eq!(
                reader["video_source"]["thumbnail_url"],
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
            );
            assert_eq!(reader["video_source"]["duration"], 4200);
            assert_eq!(reader["video_source"]["is_static_video"], true);

            assert!(
                reader["content_html"].as_str().unwrap().contains("Quantum gravity discussion."),
                "opened={opened_id} should render richer linked article prose HTML"
            );
            assert_eq!(reader["chapters"].as_array().unwrap().len(), 2);
            assert_eq!(reader["chapters"][1]["title"], "Main E=mc^2");
            assert!((reader["group_progress"].as_f64().unwrap() - 0.45).abs() < 1e-6);
        }

        // 8. SSRF sanitization: inject private loopback/tailnet URLs into linked audio/video/source
        //    and confirm Reader strips them cleanly!
        sqlx::query(
            "UPDATE entry_media SET remote_url = 'http://127.0.0.1:9000/secret.mp3' WHERE entry_id = ?",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE entries
             SET url = 'http://100.64.0.1/private-ep',
                 thumbnail_url = 'http://192.168.1.5/thumb.png'
             WHERE id = ?",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();

        let sanitized_reader =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", yt_item.id), &auth, None)
                .await;
        assert!(
            sanitized_reader["audio_source"].is_null(),
            "private loopback audio_url must be stripped so no private audio_source leaks"
        );
        let pod_src = sanitized_reader["linked_sources"]
            .as_array()
            .unwrap()
            .iter()
            .find(|s| s["entry_id"] == pod_item.id)
            .unwrap();
        assert!(pod_src["url"].is_null(), "private linked_source url must be stripped");

        // 9. PATCH + DELETE feed_links, DELETE single entry link, and POST split
        let fl_patched = call_json(
            &app,
            "PATCH",
            "/api/v1/feed-links",
            &auth,
            Some(
                &serde_json::json!({
                    "feed_a_id": pod_feed.id,
                    "feed_b_id": yt_feed.id,
                    "static_video_feed_id": null
                })
                .to_string(),
            ),
        )
        .await;
        assert!(fl_patched["static_video_feed_id"].is_null());

        let (del_status, _) = call_api(
            &app,
            "DELETE",
            &format!("/api/v1/feed-links/{}/{}", pod_feed.id, yt_feed.id),
            &auth,
            None,
        )
        .await;
        assert_eq!(del_status, StatusCode::NO_CONTENT);
        let fl_after_del = call_json(&app, "GET", "/api/v1/feed-links", &auth, None).await;
        assert_eq!(fl_after_del["links"], serde_json::json!([]));

        let after_unlink = call_json(
            &app,
            "DELETE",
            &format!("/api/v1/entries/{}/links/{}", pod_item.id, web_item.id),
            &auth,
            None,
        )
        .await;
        assert_eq!(after_unlink["linked_sources"].as_array().unwrap().len(), 2);

        let after_split =
            call_json(&app, "POST", &format!("/api/v1/entries/{}/split", pod_item.id), &auth, None)
                .await;
        assert_eq!(after_split["linked_sources"], serde_json::json!([]));
    }

    #[tokio::test]
    async fn m3_m6_minor11_canonical_redirect_audio_fallback_empty_video_rank_and_long_transcript()
    {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "simulcast-m6-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        // 1. Seed Podcast (5,000-char show notes + public audio) + YouTube + Article (30,000-char transcript).
        let pod_feed = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse("https://pod-m6.example.com/feed.xml").unwrap(),
                Some("Pod M6"),
                None,
            )
            .await
            .unwrap();
        let pod_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Ep M6",
                url: &Url::parse("https://pod-m6.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: Some("Show notes"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let pod_notes_html = format!("<p>{}</p>", "a ".repeat(2_500));
        sqlx::query("UPDATE entry_content SET content_html = ? WHERE entry_id = ?")
            .bind(&pod_notes_html)
            .bind(&pod_item.id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:m6', ?, 'audio', 'https://cdn.example.com/ep-m6.mp3', 1800)",
        )
        .bind(&pod_item.id)
        .execute(db.pool())
        .await
        .unwrap();

        let yt_feed = db
            .feeds()
            .create(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC8234567890123456789012",
                )
                .unwrap(),
                Some("YT M6"),
                None,
            )
            .await
            .unwrap();
        let yt_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Ep M6 Video",
                url: &Url::parse("https://www.youtube.com/watch?v=9bZkp7q19f0").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        let web_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse("https://blog-m6.example.com/rss.xml").unwrap(),
                Some("Blog M6"),
                None,
            )
            .await
            .unwrap();
        let web_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&web_feed.id),
                title: "Ep M6 Transcript",
                url: &Url::parse("https://blog-m6.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let long_transcript = format!("<p>TRANSCRIPT_MARKER {}</p>", "word ".repeat(6_000));
        sqlx::query("UPDATE entry_content SET content_html = ? WHERE entry_id = ?")
            .bind(&long_transcript)
            .bind(&web_item.id)
            .execute(db.pool())
            .await
            .unwrap();

        // M3: Merge a duplicate into `pod_item`, then call `POST /api/v1/entries/{dup}/links`
        //     -> resolves canonical `pod_item.id` without 404!
        let dup_item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Dup Pod",
                url: &Url::parse("https://pod-m6.example.com/ep1-dup").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        db.catalog().merge_entries(&dup_item.id, &pod_item.id).await.unwrap();

        let linked_via_dup = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/links", dup_item.id),
            &auth,
            Some(&serde_json::json!({ "target_entry_id": yt_item.id }).to_string()),
        )
        .await;
        assert_eq!(linked_via_dup["entry_id"], pod_item.id);
        let _ = call_json(
            &app,
            "POST",
            &format!("/api/v1/entries/{}/links", pod_item.id),
            &auth,
            Some(&serde_json::json!({ "target_entry_id": web_item.id }).to_string()),
        )
        .await;

        // Minor 11: Opening Podcast reader renders the 30,000-char Article transcript over 5,000-char show notes!
        let pod_reader =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", pod_item.id), &auth, None)
                .await;
        assert!(
            pod_reader["content_html"].as_str().unwrap_or("").contains("TRANSCRIPT_MARKER"),
            "30,000-char linked transcript must outrank 5,000-char show notes"
        );

        // M6a: `GET /api/v1/items/{yt_id}/audio` falls back to linked Podcast's public audio URL (303)!
        let audio_req = Request::builder()
            .method("GET")
            .uri(format!("/api/v1/items/{}/audio", yt_item.id))
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .unwrap();
        let audio_resp = app.clone().oneshot(audio_req).await.unwrap();
        assert_eq!(audio_resp.status(), StatusCode::SEE_OTHER);
        assert_eq!(
            audio_resp.headers().get(header::LOCATION).unwrap(),
            "https://cdn.example.com/ep-m6.mp3"
        );

        // M6b: Reader `rank_slug` & `rank_entry_id`:
        // Seed a second consumed video so `videos` list IS rankable (>= 2 videos).
        let other_vid = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Other Video",
                url: &Url::parse("https://www.youtube.com/watch?v=M7lc1UVf-VE").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let other_vid2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Other Video 2",
                url: &Url::parse("https://www.youtube.com/watch?v=jNQXAC9IVRw").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let _ = db.items().finish_reader_item(&other_vid.id, None).await.unwrap();
        let _ = db.items().finish_reader_item(&other_vid2.id, None).await.unwrap();

        // Finish Podcast (EntryKind::PodcastEpisode has NO default rank list).
        // Opening YouTube reader must NOT advertise bogus `rank_slug = "videos"`!
        let _ = db.items().finish_reader_item(&pod_item.id, None).await.unwrap();
        let yt_reader_after_pod_finish =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", yt_item.id), &auth, None)
                .await;
        assert_eq!(yt_reader_after_pod_finish["is_consumed"], true);
        assert!(yt_reader_after_pod_finish["rank_slug"].is_null());
        assert!(yt_reader_after_pod_finish.get("rank_entry_id").is_none());
        assert_eq!(yt_reader_after_pod_finish["can_rank"], false);

        // Unfinish, seed 1 other consumed article so `articles` is rankable, then finish `web_item`
        // -> opening `yt_item` exposes `rank_slug = "articles"` AND `rank_entry_id = web_item.id`!
        let _ = db.items().unfinish_reader_item(&pod_item.id).await.unwrap();
        let other_art = db
            .items()
            .create(&NewItem {
                feed_id: Some(&web_feed.id),
                title: "Other Article",
                url: &Url::parse("https://blog-m6.example.com/other").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let _ = db.items().finish_reader_item(&other_art.id, None).await.unwrap();
        let _ = db.items().finish_reader_item(&web_item.id, None).await.unwrap();

        let yt_reader_after_art_finish =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", yt_item.id), &auth, None)
                .await;
        assert_eq!(yt_reader_after_art_finish["rank_slug"], "articles");
        assert_eq!(yt_reader_after_art_finish["rank_entry_id"], web_item.id);
        assert_eq!(yt_reader_after_art_finish["can_rank"], true);

        // M6c: Video item whose URL & video_url are both private/local must return `video_source: null`
        //      (never an empty unplayable `ReaderVideoSource`).
        let priv_vid = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Private LAN Video",
                url: &Url::parse("http://127.0.0.1:9000/private-video").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        sqlx::query(
            "UPDATE entries SET metadata_json = '{\"video_url\":\"http://127.0.0.1:9000/v.mp4\"}' WHERE id = ?",
        )
        .bind(&priv_vid.id)
        .execute(db.pool())
        .await
        .unwrap();
        let priv_reader =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", priv_vid.id), &auth, None)
                .await;
        assert!(
            priv_reader["video_source"].is_null(),
            "video item with no public/local playable video source must not emit an empty ReaderVideoSource"
        );
    }

    #[tokio::test]
    async fn feed_link_suggestions_manual_link_auto_match_and_simulcast_scan_endpoint() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "simulcast-stage2-api", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);
        let now = UtcDateTime::now();

        // 1. Suggestion pair: partial title containment across RSS + YouTube
        let blog_feed = db
            .feeds()
            .create_with_params(
                FeedType::Rss,
                &Url::parse("https://lucumr.example.com/feed.atom").unwrap(),
                CreateFeedParams {
                    title: Some("Armin Ronacher's Dark Thoughts"),
                    site_url: Some("https://lucumr.example.com/"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC8888888888888888888888",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Armin Ronacher"),
                    site_url: Some("https://www.youtube.com/channel/UC8888888888888888888888"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let _blog_entry = db
            .items()
            .create(&NewItem {
                feed_id: Some(&blog_feed.id),
                title: "Building Reliable Async Rust Servers in Production",
                url: &Url::parse("https://lucumr.example.com/async-rust").unwrap(),
                author: Some("Armin Ronacher"),
                published_at: Some(now),
                summary: Some("Deep dive into reliable async Rust servers."),
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let _yt_entry = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Building Reliable Async Rust Servers in Production",
                url: &Url::parse("https://www.youtube.com/watch?v=99999999999").unwrap(),
                author: Some("Armin Ronacher"),
                published_at: Some(now + SignedDuration::from_hours(6)),
                summary: Some("Deep dive into reliable async Rust servers."),
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // 2. Auto-discoverable exact-title pair: Podcast + YouTube
        let al_pod = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://aboutlogic.example.com/rss.xml").unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    site_url: Some("https://www.youtube.com/@aboutlogic"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let al_yt = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC7777777777777777777777",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("aboutlogic"),
                    site_url: Some("https://www.youtube.com/channel/UC7777777777777777777777"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let _al_ep_pod = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_pod.id),
                title: "al#27 | Modal Logic and Possible Worlds",
                url: &Url::parse("https://aboutlogic.example.com/27").unwrap(),
                author: None,
                published_at: Some(now),
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        let _al_ep_yt = db
            .items()
            .create(&NewItem {
                feed_id: Some(&al_yt.id),
                title: "Modal Logic and Possible Worlds | aboutlogic #27",
                url: &Url::parse("https://www.youtube.com/watch?v=77777777777").unwrap(),
                author: None,
                published_at: Some(now + SignedDuration::from_hours(3)),
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();

        // GET /api/v1/feed-links surfaces suggestions (Armin Ronacher)
        let listed = call_json(&app, "GET", "/api/v1/feed-links", &auth, None).await;
        assert_eq!(listed["links"].as_array().unwrap().len(), 0);
        let suggestions = listed["suggestions"].as_array().unwrap();
        assert!(
            suggestions.iter().any(|s| {
                let a = s["feed_a_id"].as_str().unwrap();
                let b = s["feed_b_id"].as_str().unwrap();
                (a == blog_feed.id && b == yt_feed.id) || (a == yt_feed.id && b == blog_feed.id)
            }),
            "expected Armin Ronacher suggestion, got {suggestions:?}"
        );

        // POST /api/v1/feed-links immediately runs Tier-2 matching for the newly linked pair
        let created = call_json(
            &app,
            "POST",
            "/api/v1/feed-links",
            &auth,
            Some(
                &serde_json::json!({
                    "feed_a_id": blog_feed.id,
                    "feed_b_id": yt_feed.id
                })
                .to_string(),
            ),
        )
        .await;
        assert_eq!(created["newly_linked_entries"], 1);

        // POST /api/v1/simulcast/scan dry_run=true previews aboutlogic without mutating DB
        let dry_scan =
            call_json(&app, "POST", "/api/v1/simulcast/scan", &auth, Some(r#"{"dry_run":true}"#))
                .await;
        assert_eq!(dry_scan["dry_run"], true);
        assert_eq!(dry_scan["feed_links_created"], 0);
        assert_eq!(dry_scan["entry_links_created"], 0);
        assert_eq!(dry_scan["proposed_feed_links"].as_array().unwrap().len(), 1);
        assert_eq!(dry_scan["proposed_entry_links"].as_array().unwrap().len(), 1);

        // POST /api/v1/simulcast/scan with empty body applies changes (dry_run defaults to false)
        let live_scan = call_json(&app, "POST", "/api/v1/simulcast/scan", &auth, None).await;
        assert_eq!(live_scan["dry_run"], false);
        assert_eq!(live_scan["feed_links_created"], 1);
        assert_eq!(live_scan["entry_links_created"], 1);

        // Re-running scan is idempotent
        let second_scan = call_json(&app, "POST", "/api/v1/simulcast/scan", &auth, None).await;
        assert_eq!(second_scan["feed_links_created"], 0);
        assert_eq!(second_scan["entry_links_created"], 0);

        // M8: Blank feed_id -> 400 Bad Request; ambiguous feed title (`aboutlogic`) -> 409 with candidates!
        let (blank_status, _) = call_api(
            &app,
            "POST",
            "/api/v1/simulcast/scan",
            &auth,
            Some(r#"{"dry_run":true,"feed_id":"   "}"#),
        )
        .await;
        assert_eq!(blank_status, StatusCode::BAD_REQUEST);

        let (ambig_status, ambig_bytes) = call_api(
            &app,
            "POST",
            "/api/v1/simulcast/scan",
            &auth,
            Some(r#"{"dry_run":true,"feed_id":"aboutlogic"}"#),
        )
        .await;
        assert_eq!(ambig_status, StatusCode::CONFLICT);
        let ambig_json: Value = serde_json::from_slice(&ambig_bytes).unwrap();
        assert_eq!(ambig_json["candidates"].as_array().unwrap().len(), 2);
    }

    #[tokio::test]
    async fn simulcast_endpoints_expose_sanitized_thumbnails_and_https_favicon_candidates() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "simulcast-thumbs-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        // Seed Podcast + YouTube feeds with icons (one http default-port, one private SSRF)
        let pod_feed = db
            .feeds()
            .create_with_params(
                FeedType::Podcast,
                &Url::parse("https://show.example.com/podcast.xml").unwrap(),
                CreateFeedParams {
                    title: Some("Signal Show"),
                    site_url: Some("https://show.example.com/"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let yt_feed = db
            .feeds()
            .create_with_params(
                FeedType::Youtube,
                &Url::parse(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC9123456789012345678901",
                )
                .unwrap(),
                CreateFeedParams {
                    title: Some("Signal Show"),
                    site_url: Some("https://www.youtube.com/channel/UC9123456789012345678901"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("http://show.example.com/icon.png")
            .bind(&pod_feed.id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("http://127.0.0.1/private-icon.png")
            .bind(&yt_feed.id)
            .execute(db.pool())
            .await
            .unwrap();

        let pod_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&pod_feed.id),
                title: "Ep 1: Networks",
                url: &Url::parse("https://show.example.com/ep1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("https://cdn.show.example.com/ep1.jpg")
            .bind(&pod_item.id)
            .execute(db.pool())
            .await
            .unwrap();

        let yt_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&yt_feed.id),
                title: "Ep 1: Networks Video",
                url: &Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        // Inject an unsafe SVG thumbnail on yt_item -> should fall back to deterministic YouTube thumbnail!
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("https://evil.example.com/bad.svg")
            .bind(&yt_item.id)
            .execute(db.pool())
            .await
            .unwrap();

        let loopback_peer = std::net::SocketAddr::from(([127, 0, 0, 1], 12345));

        // 1. Feed link suggestion (via GET /api/v1/feed-links over HTTPS) exposes sanitized thumbnails & favicons
        let mut fl_req = Request::builder()
            .method("GET")
            .uri("/api/v1/feed-links")
            .header(header::AUTHORIZATION, &auth)
            .header("x-forwarded-proto", "https")
            .body(Body::empty())
            .unwrap();
        fl_req.extensions_mut().insert(axum::extract::ConnectInfo(loopback_peer));
        let fl_resp = app.clone().oneshot(fl_req).await.unwrap();
        assert_eq!(fl_resp.status(), StatusCode::OK);
        let fl_bytes = to_bytes(fl_resp.into_body(), usize::MAX).await.unwrap();
        let fl_json: Value = serde_json::from_slice(&fl_bytes).unwrap();
        let sugg = &fl_json["suggestions"][0];
        let (pod_prefix, yt_prefix) = if sugg["feed_a_id"] == pod_feed.id {
            ("feed_a", "feed_b")
        } else {
            ("feed_b", "feed_a")
        };
        assert_eq!(sugg[format!("{pod_prefix}_thumbnail_url")], "http://show.example.com/icon.png");
        // Under X-Forwarded-Proto: https, default-port http icon upgrades to https in favicon_candidates!
        assert_eq!(
            sugg[format!("{pod_prefix}_favicon_candidates")][0],
            "https://show.example.com/icon.png"
        );
        // Private 127.0.0.1 feed icon is stripped from feed_thumbnail_url and never appears in favicon_candidates
        assert!(sugg[format!("{yt_prefix}_thumbnail_url")].is_null());
        assert!(
            sugg[format!("{yt_prefix}_favicon_candidates")]
                .as_array()
                .unwrap()
                .iter()
                .all(|v| !v.as_str().unwrap().contains("127.0.0.1"))
        );

        // 2. Link candidates picker exposes sanitized thumbnail_url, feed_thumbnail_url, and favicon_candidates
        let mut cands_req = Request::builder()
            .method("GET")
            .uri(format!("/api/v1/entries/{}/link-candidates?q=Networks", pod_item.id))
            .header(header::AUTHORIZATION, &auth)
            .header("x-forwarded-proto", "https")
            .body(Body::empty())
            .unwrap();
        cands_req.extensions_mut().insert(axum::extract::ConnectInfo(loopback_peer));
        let cands_resp = app.clone().oneshot(cands_req).await.unwrap();
        assert_eq!(cands_resp.status(), StatusCode::OK);
        let cands_bytes = to_bytes(cands_resp.into_body(), usize::MAX).await.unwrap();
        let cands_json: Value = serde_json::from_slice(&cands_bytes).unwrap();
        let yt_cand = &cands_json["candidates"][0];
        assert_eq!(yt_cand["entry_id"], yt_item.id);
        assert_eq!(yt_cand["thumbnail_url"], "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg");
        assert!(yt_cand["feed_thumbnail_url"].is_null());
        assert_ne!(yt_cand["favicon_candidates"].as_array().unwrap().len(), 0);

        // 3. Linked sources (on POST /api/v1/entries/{id}/links AND GET /api/v1/items/{id}/reader)
        //    include thumbnail_url, feed_thumbnail_url, and https-upgraded favicon_candidates for EVERY source
        let mut link_req = Request::builder()
            .method("POST")
            .uri(format!("/api/v1/entries/{}/links", pod_item.id))
            .header(header::AUTHORIZATION, &auth)
            .header("x-forwarded-proto", "https")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(serde_json::json!({ "target_entry_id": yt_item.id }).to_string()))
            .unwrap();
        link_req.extensions_mut().insert(axum::extract::ConnectInfo(loopback_peer));
        let link_resp = app.clone().oneshot(link_req).await.unwrap();
        assert_eq!(link_resp.status(), StatusCode::OK);
        let link_bytes = to_bytes(link_resp.into_body(), usize::MAX).await.unwrap();
        let link_json: Value = serde_json::from_slice(&link_bytes).unwrap();
        let sources = link_json["linked_sources"].as_array().unwrap();
        assert_eq!(sources.len(), 2);
        let pod_src = sources.iter().find(|s| s["entry_id"] == pod_item.id).unwrap();
        assert_eq!(pod_src["thumbnail_url"], "https://cdn.show.example.com/ep1.jpg");
        assert_eq!(pod_src["feed_thumbnail_url"], "http://show.example.com/icon.png");
        assert_eq!(pod_src["favicon_candidates"][0], "https://show.example.com/icon.png");
        let yt_src = sources.iter().find(|s| s["entry_id"] == yt_item.id).unwrap();
        assert_eq!(yt_src["thumbnail_url"], "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg");
        assert!(yt_src["feed_thumbnail_url"].is_null());
        assert_ne!(yt_src["favicon_candidates"].as_array().unwrap().len(), 0);

        // 4. POST /api/v1/feed-links returns FeedLinkView with sanitized thumbnails & favicon_candidates
        let mut created_fl_req = Request::builder()
            .method("POST")
            .uri("/api/v1/feed-links")
            .header(header::AUTHORIZATION, &auth)
            .header("x-forwarded-proto", "https")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(
                serde_json::json!({ "feed_a_id": pod_feed.id, "feed_b_id": yt_feed.id })
                    .to_string(),
            ))
            .unwrap();
        created_fl_req.extensions_mut().insert(axum::extract::ConnectInfo(loopback_peer));
        let created_fl_resp = app.oneshot(created_fl_req).await.unwrap();
        assert_eq!(created_fl_resp.status(), StatusCode::OK);
        let created_fl_bytes = to_bytes(created_fl_resp.into_body(), usize::MAX).await.unwrap();
        let created_fl: Value = serde_json::from_slice(&created_fl_bytes).unwrap();
        assert_eq!(
            created_fl[format!("{pod_prefix}_thumbnail_url")],
            "http://show.example.com/icon.png"
        );
        assert_eq!(
            created_fl[format!("{pod_prefix}_favicon_candidates")][0],
            "https://show.example.com/icon.png"
        );
        assert!(created_fl[format!("{yt_prefix}_thumbnail_url")].is_null());
    }
}
