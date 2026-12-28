use std::{collections::HashMap, sync::Arc};

use axum::{
    Json,
    body::Body,
    extract::State,
    http::{StatusCode, header},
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
    error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery, ProblemString},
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
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    feed_type: FeedType,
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
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemString(body): ProblemString,
) -> Result<Json<OpmlImportResponse>, ApiError> {
    let opml_str = tokio::task::spawn_blocking(move || -> Result<String, ApiError> {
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

    let imported = service.feeds().import_opml(opml_str).await?;
    if q.background && !imported.is_empty() {
        let _ = service.feeds().refresh_all_in_background().await;
    }
    Ok(Json(OpmlImportResponse { imported_count: imported.len(), feeds: imported }))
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
        service::create_device_token,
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
}
