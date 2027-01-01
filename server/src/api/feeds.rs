use std::{collections::HashMap, sync::Arc};

use axum::{
    Json,
    body::Body,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt as _;
use roche_core::{
    UtcDateTime,
    feeds::{
        AntennaPodImportReport, MAX_ANTENNAPOD_DB_BYTES, MIN_ANTENNAPOD_DB_BYTES,
        validate_antennapod_db_header,
    },
    math::strip_inline_math_delimiters,
};
use serde::{Deserialize, Serialize};
use tokio::io::AsyncWriteExt as _;

use super::{
    BackgroundQuery,
    error::{ApiError, OptionalProblemJson, ProblemBytes, ProblemJson, ProblemPath, ProblemQuery},
    http_auth::RequestSecurityContext,
    views::resolve_feed_favicon_candidates,
};
use crate::{
    db::Feed,
    domain::{FeedType, PodcastFeedSettingsPatch},
    service::{
        CreateFeedInput, FeedBackfillOptions, FeedBackfillResult, FeedService, RocheService,
        UpdateFeedInput,
    },
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct CreateFeedRequest {
    url: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional))]
    feed_type: Option<FeedType>,
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    description: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    include_shorts: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    fetch_full_content: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    show_in_inbox: Option<bool>,
    #[serde(flatten)]
    podcast_settings: PodcastFeedSettingsPatch,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct FeedsListResponse {
    #[cfg_attr(test, ts(as = "Vec<Feed>"))]
    feeds: Arc<Vec<Feed>>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
}

#[derive(Debug, Deserialize)]
struct OpmlImportRequest {
    opml: String,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct OpmlImportResponse {
    imported_count: usize,
    feeds: Vec<Feed>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "FeedBackfillRequest"))]
pub(super) struct BackfillFeedRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    continuation: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    api_key: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    client_version: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    oldest_published_at: Option<UtcDateTime>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    max_pages: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    skip_known_pages: Option<bool>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    archive_only: Option<bool>,
}

pub(super) async fn feeds_list(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<FeedsListResponse>, ApiError> {
    let feeds = service.feeds().list_shared().await?;
    let title_plain = feeds
        .iter()
        .filter_map(|f| f.title.as_deref().map(|t| (f.id.clone(), strip_inline_math_delimiters(t))))
        .collect();
    let favicon_candidates = feeds
        .iter()
        .map(|f| (f.id.clone(), resolve_feed_favicon_candidates(f, sec.forwarded_https)))
        .collect();
    Ok(Json(FeedsListResponse { feeds, title_plain, favicon_candidates }))
}

pub(super) async fn feeds_create(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemJson(req): ProblemJson<CreateFeedRequest>,
) -> Result<(StatusCode, Json<Feed>), ApiError> {
    let source = FeedService::parse_source(&req.url)?;
    let podcast_settings = (!req.podcast_settings.is_empty()).then_some(req.podcast_settings);
    let feed = service
        .feeds()
        .create(
            source,
            CreateFeedInput {
                feed_type: req.feed_type,
                title: req.title.as_deref(),
                description: req.description.as_deref(),
                include_shorts: req.include_shorts,
                fetch_full_content: req.fetch_full_content,
                show_in_inbox: req.show_in_inbox,
                podcast_settings,
            },
        )
        .await?;
    if q.background {
        let _ = service.feeds().refresh_in_background(&feed.id).await;
    }
    Ok((StatusCode::CREATED, Json(feed)))
}

pub(super) async fn feeds_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemJson(req): ProblemJson<UpdateFeedInput>,
) -> Result<Json<Feed>, ApiError> {
    let updated = service.feeds().update(&id, req, q.background).await?;
    Ok(Json(updated))
}

pub(super) async fn feeds_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    service.feeds().delete(&id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn feeds_archive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<Feed>, ApiError> {
    let archived = service.feeds().archive(&id).await?;
    Ok(Json(archived))
}

pub(super) async fn feeds_unarchive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<Feed>, ApiError> {
    let unarchived = service.feeds().unarchive(&id).await?;
    Ok(Json(unarchived))
}

pub(super) async fn feeds_refresh(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
) -> Result<Json<Feed>, ApiError> {
    if q.background {
        let feed = service.feeds().refresh_in_background(&id).await?;
        return Ok(Json(feed));
    }
    let refreshed = service.feeds().refresh(&id).await?;
    Ok(Json(refreshed))
}

pub(super) async fn feeds_backfill(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<BackfillFeedRequest>,
) -> Result<Json<FeedBackfillResult>, ApiError> {
    let skip_known_pages = req.skip_known_pages.unwrap_or(true);
    let default_max_pages = if skip_known_pages { 10 } else { 1 };
    let opts = FeedBackfillOptions {
        continuation: req.continuation,
        api_key: req.api_key,
        client_version: req.client_version,
        oldest_published_at: req.oldest_published_at,
        max_pages: req.max_pages.unwrap_or(default_max_pages),
        skip_known_pages,
        archive_only: req.archive_only.unwrap_or(false),
    };
    let result = service.feeds().backfill_youtube(&id, opts).await?;
    Ok(Json(result))
}

pub(super) async fn import_opml(
    State(service): State<Arc<RocheService>>,
    headers: HeaderMap,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemBytes(raw_bytes): ProblemBytes,
) -> Result<Json<OpmlImportResponse>, ApiError> {
    let content_type = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    let opml_str = tokio::task::spawn_blocking(move || -> Result<String, ApiError> {
        let body = roche_core::http_body::decode_xml_or_text_owned(
            Vec::from(raw_bytes),
            content_type.as_deref(),
        );
        if body.trim_start().starts_with('{') {
            serde_json::from_str::<OpmlImportRequest>(&body)
                .map(|r| r.opml)
                .map_err(|e| ApiError::bad_request(format!("Invalid JSON payload: {e}")))
        } else {
            Ok(body)
        }
    })
    .await
    .map_err(|e| ApiError::internal(anyhow::anyhow!("OPML request decode task failed: {e}")))??;

    let outcome = service.feeds().import_opml_detailed(opml_str).await?;
    if q.background && !outcome.feeds.is_empty() {
        let _ = service.feeds().refresh_feeds_in_background_with_auto_detect(
            outcome.feeds.clone(),
            outcome.auto_detect_podcast_feed_ids,
        );
    }
    Ok(Json(OpmlImportResponse { imported_count: outcome.feeds.len(), feeds: outcome.feeds }))
}

#[derive(Debug, Default, Deserialize)]
pub(super) struct AntennaPodImportQuery {
    #[serde(default)]
    dry_run: bool,
    #[serde(default)]
    background: bool,
}

const ANTENNAPOD_HEADER_PROBE_BYTES: usize = 100;
const _: () = assert!(ANTENNAPOD_HEADER_PROBE_BYTES as u64 == MIN_ANTENNAPOD_DB_BYTES);

pub(super) async fn import_antennapod(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<AntennaPodImportQuery>,
    body: Body,
) -> Result<Json<AntennaPodImportReport>, ApiError> {
    let _import_permit = service.try_acquire_antennapod_import_permit()?;
    let tmp =
        service.media_store().create_private_staging_file("antennapod").await.map_err(|e| {
            ApiError::internal(anyhow::anyhow!("Failed to create AntennaPod staging file: {e}"))
        })?;
    let async_std_file = tmp.reopen().map_err(|e| {
        ApiError::internal(anyhow::anyhow!("Failed to open AntennaPod staging file: {e}"))
    })?;
    let mut writer = tokio::fs::File::from_std(async_std_file);

    let mut stream = body.into_data_stream();
    let mut header_buf: Vec<u8> = Vec::with_capacity(ANTENNAPOD_HEADER_PROBE_BYTES);
    let mut header_validated = false;
    let mut total_bytes: u64 = 0;

    while let Some(chunk_res) = stream.next().await {
        let chunk = chunk_res
            .map_err(|e| ApiError::bad_request(format!("Failed reading upload stream: {e}")))?;
        if chunk.is_empty() {
            continue;
        }
        total_bytes = total_bytes.saturating_add(u64::try_from(chunk.len()).unwrap_or(u64::MAX));
        if total_bytes > MAX_ANTENNAPOD_DB_BYTES {
            return Err(ApiError::payload_too_large_with_limit(
                format!(
                    "AntennaPod backup exceeds maximum allowed size of {} MiB",
                    MAX_ANTENNAPOD_DB_BYTES / (1024 * 1024)
                ),
                MAX_ANTENNAPOD_DB_BYTES,
            ));
        }
        if header_buf.len() < ANTENNAPOD_HEADER_PROBE_BYTES {
            let take = (ANTENNAPOD_HEADER_PROBE_BYTES - header_buf.len()).min(chunk.len());
            header_buf.extend_from_slice(&chunk[..take]);
            if !header_validated && header_buf.len() >= ANTENNAPOD_HEADER_PROBE_BYTES {
                validate_antennapod_db_header(&header_buf, total_bytes)
                    .map_err(|e| ApiError::bad_request(e.to_string()))?;
                header_validated = true;
            }
        }
        writer.write_all(&chunk).await.map_err(|e| {
            ApiError::internal(anyhow::anyhow!("Failed to buffer AntennaPod backup: {e}"))
        })?;
    }

    if !header_validated {
        validate_antennapod_db_header(&header_buf, total_bytes)
            .map_err(|e| ApiError::bad_request(e.to_string()))?;
    }
    writer.flush().await.map_err(|e| {
        ApiError::internal(anyhow::anyhow!("Failed to flush AntennaPod backup: {e}"))
    })?;
    drop(writer);

    let report = service.feeds().import_antennapod_db(tmp.path(), q.dry_run).await;
    let _ = tokio::task::spawn_blocking(move || drop(tmp)).await;
    let report = report?;

    if !q.dry_run && q.background && report.feeds_created > 0 {
        let _ = service.feeds().refresh_all_in_background().await;
    }
    Ok(Json(report))
}

pub(super) async fn export_feeds_opml(
    State(service): State<Arc<RocheService>>,
) -> Result<Response, ApiError> {
    let xml = service.feeds().export_opml().await?;
    Ok((
        [
            (header::CONTENT_TYPE, "text/x-opml; charset=utf-8"),
            (header::CONTENT_DISPOSITION, "attachment; filename=\"roche-feeds.opml\""),
        ],
        xml,
    )
        .into_response())
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::Value;
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::ApiRoutes,
        db::{Db, FeedType},
        ingest::FeedFetcher,
        service::{RocheService, create_device_token},
    };

    #[derive(Clone)]
    struct DummyFeedsFetcher;

    impl FeedFetcher for DummyFeedsFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unused")))
        }
    }

    #[tokio::test]
    async fn feeds_list_preserves_raw_feed_title_and_emits_title_plain_sidecar() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "feeds-sidecar-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyFeedsFetcher);

        let raw_title = "Notes on $O(n)$ &amp; ML";
        let feed_url = Url::parse("https://math.example.com/rss.xml").expect("parse url");
        let feed = db
            .feeds()
            .create(FeedType::Rss, &feed_url, Some(raw_title), None)
            .await
            .expect("create feed");
        let raw_dollar_title = "$uicideboy$ News";
        let dollar_url = Url::parse("https://music.example.com/rss.xml").expect("parse url");
        let dollar_feed = db
            .feeds()
            .create(FeedType::Rss, &dollar_url, Some(raw_dollar_title), None)
            .await
            .expect("create dollar feed");

        let resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/api/v1/feeds")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("build req"),
            )
            .await
            .expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let json: Value = serde_json::from_slice(
            &to_bytes(resp.into_body(), usize::MAX).await.expect("read body"),
        )
        .expect("parse json");

        let feeds = json["feeds"].as_array().expect("feeds array");
        let find_title =
            |id: &str| feeds.iter().find(|f| f["id"] == id).and_then(|f| f["title"].as_str());
        assert_eq!(find_title(&feed.id), Some(raw_title));
        assert_eq!(find_title(&dollar_feed.id), Some(raw_dollar_title));
        assert_eq!(json["title_plain"][&feed.id], "Notes on O(n) & ML");
        assert_eq!(json["title_plain"][&dollar_feed.id], "uicideboy News");
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines, clippy::unwrap_used)]
    async fn opml_import_scoped_refresh_opaque_podcast_autodetect_non_utf8_and_validation() {
        use std::sync::{Arc, Mutex};

        #[derive(Clone)]
        struct RecordingOpmlFetcher {
            feeds: Arc<HashMap<String, String>>,
            fetched: Arc<Mutex<Vec<String>>>,
        }

        impl FeedFetcher for RecordingOpmlFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                self.fetched.lock().unwrap().push(url.as_str().to_owned());
                let res = self
                    .feeds
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("unexpected URL: {url}"));
                std::future::ready(res)
            }
        }

        let podcast_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Opaque Pod</title>
            <link>https://opaque.example.com/</link>
            <itunes:category text="Science"/>
            <itunes:explicit>false</itunes:explicit>
            <item>
              <title>Ep 1</title>
              <link>https://opaque.example.com/ep1</link>
              <guid isPermaLink="false">ep-1</guid>
              <enclosure url="https://cdn.opaque.example.com/ep1.mp3" length="5000000" type="audio/mpeg"/>
              <itunes:duration>12:34</itunes:duration>
            </item>
          </channel>
        </rss>"#;

        let existing_url = "https://already-subscribed.example.com/rss.xml";
        let opaque_url = "https://opaque.example.com/main.xml";
        let explicit_rss_url = "https://explicit-rss.example.com/main.xml";
        let previously_polled_url = "https://previously-polled.example.com/main.xml";

        let recorded_urls = Arc::new(Mutex::new(Vec::new()));
        let fetcher = RecordingOpmlFetcher {
            feeds: Arc::new(HashMap::from([
                (existing_url.to_owned(), podcast_xml.to_owned()),
                (opaque_url.to_owned(), podcast_xml.to_owned()),
                (explicit_rss_url.to_owned(), podcast_xml.to_owned()),
                (previously_polled_url.to_owned(), podcast_xml.to_owned()),
            ])),
            fetched: Arc::clone(&recorded_urls),
        };

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "opml-audit-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let service = RocheService::new(db.clone(), fetcher, crate::config::Config::default());
        let app = ApiRoutes::router_with_service(service.clone());

        // Pre-seed an existing active feed (must NOT be touched by scoped OPML background refresh)
        let _existing_feed = db
            .feeds()
            .create(FeedType::Rss, &Url::parse(existing_url).unwrap(), Some("Existing"), None)
            .await
            .unwrap();

        // Pre-seed an archived RSS feed that WAS already polled (must NOT flip to Podcast on OPML)
        let polled_feed = db
            .feeds()
            .create(
                FeedType::Rss,
                &Url::parse(previously_polled_url).unwrap(),
                Some("Already Polled"),
                None,
            )
            .await
            .unwrap();
        db.feeds().record_unchanged_poll(&polled_feed.id).await.unwrap();
        assert!(db.feeds().archive(&polled_feed.id).await.unwrap());

        // 1. Invalid / malformed / non-OPML payloads MUST return 400 Bad Request
        for bad_body in [
            "",
            "   ",
            "not xml at all",
            "<html><body>hello</body></html>",
            "<rss version=\"2.0\"><channel/></rss>",
            "<opml version=\"2.0\"><body><outline xmlUrl=\"https://a.example/rss.xml\" />",
            r#"{"opml":"not xml at all"}"#,
            r#"{"opml":"<rss><channel/></rss>"}"#,
        ] {
            let resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/v1/import/opml")
                        .header(header::AUTHORIZATION, &auth)
                        .body(Body::from(bad_body))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(
                resp.status(),
                StatusCode::BAD_REQUEST,
                "expected 400 for invalid OPML: {bad_body:?}"
            );
        }

        // 2. Valid empty OPML returns 200 OK with imported_count: 0
        let empty_ok = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/import/opml")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::from(
                        r#"<?xml version="1.0"?><opml version="2.0"><head/><body/></opml>"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(empty_ok.status(), StatusCode::OK);
        let empty_json: Value =
            serde_json::from_slice(&to_bytes(empty_ok.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(empty_json["imported_count"], 0);

        // 3. POST /api/v1/import/opml?background=true with scoped refresh + opaque podcast auto-detect
        let opml = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0">
              <body>
                <outline type="rss" text="Opaque" xmlUrl="{opaque_url}" />
                <outline type="rss" rocheFeedType="rss" text="Explicit RSS" xmlUrl="{explicit_rss_url}" />
                <outline type="rss" text="Previously Polled" xmlUrl="{previously_polled_url}" />
              </body>
            </opml>"#
        );
        let import_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/import/opml?background=true")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::from(opml))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(import_resp.status(), StatusCode::OK);
        let import_json: Value =
            serde_json::from_slice(&to_bytes(import_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(import_json["imported_count"], 3);

        // Wait for background tasks to complete
        for _ in 0..80 {
            if !service.is_refreshing() && service.background_task_count() == 0 {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }

        // Scoped refresh MUST NOT poll the pre-existing unrelated feed
        let fetched_urls = recorded_urls.lock().unwrap().clone();
        assert!(
            !fetched_urls.iter().any(|u| u == existing_url),
            "existing feed must NOT be refreshed by scoped OPML import: {fetched_urls:?}"
        );
        assert!(fetched_urls.iter().any(|u| u == opaque_url));

        let all_feeds = db.feeds().list().await.unwrap();
        let opaque_feed = all_feeds.iter().find(|f| f.url.as_str() == opaque_url).unwrap();
        let explicit_feed = all_feeds.iter().find(|f| f.url.as_str() == explicit_rss_url).unwrap();
        let repolled_feed =
            all_feeds.iter().find(|f| f.url.as_str() == previously_polled_url).unwrap();

        assert_eq!(
            opaque_feed.feed_type,
            FeedType::Podcast,
            "opaque OPML podcast without explicit_feed_type must auto-upgrade on first poll"
        );
        let opaque_items = db.items().list(None, Some(&opaque_feed.id), Some(10)).await.unwrap();
        assert_eq!(opaque_items.len(), 1);
        assert_eq!(opaque_items[0].entry_kind, crate::domain::EntryKind::PodcastEpisode);
        assert_eq!(opaque_items[0].content_type, crate::domain::ContentType::Audio);

        assert_eq!(
            explicit_feed.feed_type,
            FeedType::Rss,
            "explicit rocheFeedType=\"rss\" must NEVER flip to Podcast"
        );
        let explicit_items =
            db.items().list(None, Some(&explicit_feed.id), Some(10)).await.unwrap();
        assert_eq!(explicit_items.len(), 1);
        assert_eq!(explicit_items[0].entry_kind, crate::domain::EntryKind::Article);

        assert_eq!(
            repolled_feed.feed_type,
            FeedType::Rss,
            "already-polled feed must NEVER flip to Podcast"
        );

        // 4. Non-UTF-8 raw OPML bodies (ISO-8859-1 and UTF-16 LE with BOM) decode cleanly
        let mut latin1_opml = b"<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><opml version=\"2.0\"><body><outline type=\"rss\" title=\"Caf".to_vec();
        latin1_opml.push(0xE9);
        latin1_opml.push(b' ');
        latin1_opml.push(0x97);
        latin1_opml.extend_from_slice(
            b" News\" xmlUrl=\"https://latin1.example.com/feed.xml\" /></body></opml>",
        );
        let latin1_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/import/opml")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "text/xml; charset=iso-8859-1")
                    .body(Body::from(latin1_opml))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(latin1_resp.status(), StatusCode::OK);
        let latin1_json: Value =
            serde_json::from_slice(&to_bytes(latin1_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(latin1_json["imported_count"], 1);
        assert_eq!(latin1_json["feeds"][0]["title"], "Café — News");

        let utf16_src = r#"<?xml version="1.0" encoding="UTF-16"?><opml version="2.0"><body><outline type="rss" title="Ünicode Feed" xmlUrl="https://utf16.example.com/feed.xml" /></body></opml>"#;
        let mut utf16_bytes = vec![0xFFu8, 0xFE];
        for unit in utf16_src.encode_utf16() {
            utf16_bytes.extend_from_slice(&unit.to_le_bytes());
        }
        let utf16_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/import/opml")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::from(utf16_bytes))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(utf16_resp.status(), StatusCode::OK);
        let utf16_json: Value =
            serde_json::from_slice(&to_bytes(utf16_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(utf16_json["imported_count"], 1);
        assert_eq!(utf16_json["feeds"][0]["title"], "Ünicode Feed");

        // 5. Oversized OPML payload (> 16 MiB route limit) returns 413 Payload Too Large
        let oversized = vec![b' '; 16 * 1024 * 1024 + 1];
        let too_large_resp = app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/import/opml")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::from(oversized))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(too_large_resp.status(), StatusCode::PAYLOAD_TOO_LARGE);
    }

    #[derive(Clone)]
    struct RecordingPodcastFetcher {
        responses: std::sync::Arc<HashMap<String, String>>,
        recorded_urls: std::sync::Arc<std::sync::Mutex<Vec<String>>>,
    }

    impl FeedFetcher for RecordingPodcastFetcher {
        #[expect(clippy::unwrap_used)]
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            self.recorded_urls.lock().unwrap().push(url.as_str().to_owned());
            let res = self
                .responses
                .get(url.as_str())
                .cloned()
                .ok_or_else(|| anyhow::anyhow!("HTTP 404 for {url}"));
            std::future::ready(res)
        }
    }

    fn sample_distance_podcast_xml() -> &'static str {
        r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>The Distance</title>
            <item>
              <title>Episode 1</title>
              <link>https://thedistance.basecamp.com/episodes/1</link>
              <guid isPermaLink="false">ep-1</guid>
              <enclosure url="https://cdn.thedistance.example.com/ep1.mp3" length="4000000" type="audio/mpeg"/>
              <itunes:duration>22:10</itunes:duration>
            </item>
          </channel>
        </rss>"#
    }

    fn podcast_web_patch_body(url: &str, with_custom_settings: bool) -> String {
        if with_custom_settings {
            serde_json::json!({
                "url": url,
                "title": "The Distance",
                "poll_interval": 30,
                "feed_type": "podcast",
                "show_in_inbox": true,
                "auto_download_episodes": true,
                "custom_playback_speed": 1.5,
                "skip_intro_secs": 15,
                "skip_ending_secs": 10,
                "skip_silence": true,
                "volume_boost": "medium_boost",
                "new_episodes_action": "queue_bottom",
                "include_filter": "episode",
                "exclude_filter": "trailer",
                "min_duration_secs": 300
            })
            .to_string()
        } else {
            serde_json::json!({
                "url": url,
                "feed_type": "podcast",
                "auto_download_episodes": false,
                "custom_playback_speed": null,
                "skip_intro_secs": 0,
                "skip_ending_secs": 0,
                "skip_silence": null,
                "volume_boost": null,
                "new_episodes_action": "inbox",
                "include_filter": "",
                "exclude_filter": "",
                "min_duration_secs": null
            })
            .to_string()
        }
    }

    async fn wait_for_background_refreshes(service: &RocheService) {
        for _ in 0..120 {
            if !service.is_refreshing() && service.background_task_count() == 0 {
                return;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
    }

    #[tokio::test]
    #[expect(clippy::unwrap_used)]
    async fn patch_podcast_feed_url_with_full_web_payload_updates_url_refreshes_and_reports_named_conflicts()
     {
        use std::sync::{Arc, Mutex};

        let old_url = "https://old.thedistance.example.com/feed.xml";
        let new_url = "https://thedistance.basecamp.com/podcast-feed.xml";
        let conflict_url = "https://existing.example.com/podcast-feed.xml";

        let recorded_urls = Arc::new(Mutex::new(Vec::new()));
        let fetcher = RecordingPodcastFetcher {
            responses: Arc::new(HashMap::from([(
                new_url.to_owned(),
                sample_distance_podcast_xml().to_owned(),
            )])),
            recorded_urls: Arc::clone(&recorded_urls),
        };
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "podcast-url-edit-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let service = RocheService::new(db.clone(), fetcher, crate::config::Config::default());
        let app = ApiRoutes::router_with_service(service.clone());

        let feed = db
            .feeds()
            .create(FeedType::Podcast, &Url::parse(old_url).unwrap(), Some("The Distance"), None)
            .await
            .unwrap();
        db.feeds().mark_error(&feed.id, "HTTP 404 Not Found").await.unwrap();
        let other = db
            .feeds()
            .create(
                FeedType::Podcast,
                &Url::parse(conflict_url).unwrap(),
                Some("Duplicate Distance"),
                None,
            )
            .await
            .unwrap();
        assert!(db.feeds().archive(&other.id).await.unwrap());

        let patch_uri = format!("/api/v1/feeds/{}?background=true", feed.id);

        // 1. Conflict against another paused feed returns 409 RFC 9457 Problem Details naming it
        let conflict_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(&patch_uri)
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(podcast_web_patch_body(conflict_url, false)))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(conflict_resp.status(), StatusCode::CONFLICT);
        assert_eq!(
            conflict_resp.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()),
            Some("application/problem+json")
        );
        let conflict_json: Value =
            serde_json::from_slice(&to_bytes(conflict_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(conflict_json["type"].as_str(), Some("urn:roche:problem:conflict"));
        let expected_conflict =
            format!("Another feed ('Duplicate Distance', paused) already uses '{conflict_url}'");
        assert_eq!(conflict_json["detail"].as_str(), Some(expected_conflict.as_str()));
        let untouched = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(untouched.url.as_str(), old_url);
        assert_eq!(untouched.last_error.as_deref(), Some("HTTP 404 Not Found"));

        // 2. Full web PATCH payload with non-null podcast settings succeeds, clears error, and polls new URL
        let ok_resp = app
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(&patch_uri)
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(podcast_web_patch_body(new_url, true)))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(ok_resp.status(), StatusCode::OK);
        let updated: Value =
            serde_json::from_slice(&to_bytes(ok_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert_eq!(updated["url"], new_url);
        assert!(updated["last_error"].is_null());
        assert_eq!(updated["consecutive_failures"], 0);
        assert_eq!(updated["custom_playback_speed"], 1.5);
        assert_eq!(updated["min_duration_secs"], 300);

        wait_for_background_refreshes(&service).await;
        assert!(!service.is_refreshing());
        assert_eq!(service.background_task_count(), 0);
        let urls = recorded_urls.lock().unwrap().clone();
        assert!(urls.iter().any(|u| u == new_url));
        assert!(!urls.iter().any(|u| u == old_url));

        let final_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(final_feed.url.as_str(), new_url);
        assert!(final_feed.last_error.is_none());
        assert_eq!(final_feed.entry_count, 1);
    }

    #[tokio::test]
    #[expect(clippy::unwrap_used)]
    async fn patch_url_while_old_poll_in_flight_discards_stale_error_and_queues_new_url_refresh() {
        use std::sync::{Arc, Mutex};
        use tokio::sync::Notify;

        #[derive(Clone)]
        struct GatedFetcher {
            old_url: String,
            new_url: String,
            new_xml: String,
            old_started: Arc<Notify>,
            release_old: Arc<Notify>,
            recorded_urls: Arc<Mutex<Vec<String>>>,
        }

        impl FeedFetcher for GatedFetcher {
            #[expect(clippy::unwrap_used)]
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let target = url.as_str().to_owned();
                self.recorded_urls.lock().unwrap().push(target.clone());
                let old_url = self.old_url.clone();
                let new_url = self.new_url.clone();
                let new_xml = self.new_xml.clone();
                let old_started = Arc::clone(&self.old_started);
                let release_old = Arc::clone(&self.release_old);
                async move {
                    if target == old_url {
                        old_started.notify_one();
                        release_old.notified().await;
                        Err(anyhow::anyhow!("HTTP 503 Service Unavailable"))
                    } else if target == new_url {
                        Ok(new_xml)
                    } else {
                        Err(anyhow::anyhow!("Unexpected URL {target}"))
                    }
                }
            }
        }

        let old_url = "https://slow-old.example.com/feed.xml";
        let new_url = "https://thedistance.basecamp.com/podcast-feed.xml";
        let old_started = Arc::new(Notify::new());
        let release_old = Arc::new(Notify::new());
        let recorded_urls = Arc::new(Mutex::new(Vec::new()));
        let fetcher = GatedFetcher {
            old_url: old_url.to_owned(),
            new_url: new_url.to_owned(),
            new_xml: sample_distance_podcast_xml().to_owned(),
            old_started: Arc::clone(&old_started),
            release_old: Arc::clone(&release_old),
            recorded_urls: Arc::clone(&recorded_urls),
        };
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "race-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let service = RocheService::new(db.clone(), fetcher, crate::config::Config::default());
        let app = ApiRoutes::router_with_service(service.clone());

        let feed = db
            .feeds()
            .create(FeedType::Podcast, &Url::parse(old_url).unwrap(), Some("The Distance"), None)
            .await
            .unwrap();

        // Start a background refresh of old_url and wait until it holds feed_poll_locks.
        service.feeds().refresh_in_background(&feed.id).await.unwrap();
        old_started.notified().await;

        // While old_url's poll is in flight, update URL to new_url with background=true.
        let patch_resp = app
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/feeds/{}?background=true", feed.id))
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(podcast_web_patch_body(new_url, false)))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(patch_resp.status(), StatusCode::OK);

        // Now let old_url fail; its stale error must be ignored and queued new_url must poll.
        release_old.notify_one();
        wait_for_background_refreshes(&service).await;

        let urls = recorded_urls.lock().unwrap().clone();
        assert_eq!(urls, vec![old_url.to_owned(), new_url.to_owned()]);
        let final_feed = db.feeds().get(&feed.id).await.unwrap().unwrap();
        assert_eq!(final_feed.url.as_str(), new_url);
        assert!(final_feed.last_error.is_none());
        assert_eq!(final_feed.consecutive_failures, 0);
        assert_eq!(final_feed.entry_count, 1);
    }

    #[tokio::test]
    #[expect(clippy::unwrap_used)]
    async fn foreground_refresh_returns_502_problem_details_on_failure_and_clears_error_on_recovery()
     {
        use std::sync::{Arc, Mutex};

        #[derive(Clone)]
        struct MutableFetcher {
            responses: Arc<Mutex<HashMap<String, String>>>,
        }

        impl FeedFetcher for MutableFetcher {
            #[expect(clippy::unwrap_used)]
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                let res = self
                    .responses
                    .lock()
                    .unwrap()
                    .get(url.as_str())
                    .cloned()
                    .ok_or_else(|| anyhow::anyhow!("HTTP 503 Service Unavailable"));
                std::future::ready(res)
            }
        }

        let feed_url = "https://thedistance.basecamp.com/podcast-feed.xml";
        let responses = Arc::new(Mutex::new(HashMap::<String, String>::new()));

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "fg-refresh-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let service = RocheService::new(
            db.clone(),
            MutableFetcher { responses: Arc::clone(&responses) },
            crate::config::Config::default(),
        );
        let app = ApiRoutes::router_with_service(service);
        let feed = db
            .feeds()
            .create(FeedType::Podcast, &Url::parse(feed_url).unwrap(), Some("The Distance"), None)
            .await
            .unwrap();
        let refresh_uri = format!("/api/v1/feeds/{}/refresh", feed.id);

        // 1. Failing foreground refresh returns 502 Problem Details and records last_error
        let fail_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(&refresh_uri)
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(fail_resp.status(), StatusCode::BAD_GATEWAY);
        assert_eq!(
            fail_resp.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()),
            Some("application/problem+json")
        );
        let fail_json: Value =
            serde_json::from_slice(&to_bytes(fail_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert!(fail_json["detail"].as_str().unwrap_or_default().contains("503"));
        assert!(db.feeds().get(&feed.id).await.unwrap().unwrap().last_error.is_some());

        // 2. Subsequent succeeding foreground refresh returns 200 and clears last_error
        responses
            .lock()
            .unwrap()
            .insert(feed_url.to_owned(), sample_distance_podcast_xml().to_owned());
        let ok_resp = app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(&refresh_uri)
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(ok_resp.status(), StatusCode::OK);
        let ok_json: Value =
            serde_json::from_slice(&to_bytes(ok_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert!(ok_json["last_error"].is_null());
        assert_eq!(ok_json["entry_count"], 1);
    }
}
