use std::sync::Arc;

use axum::{
    Json,
    extract::State,
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::Deserialize;

use super::error::{
    ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery, ProblemString,
};
use crate::{
    db::{Feed, ItemFilter, ItemPage},
    domain::{FeedType, PodcastFeedSettingsPatch},
    service::{ExportBundle, FeedBackfillOptions, FeedBackfillResult, FeedService, RocheService},
};

#[derive(Debug, Deserialize)]
pub(super) struct CreateFeedRequest {
    url: String,
    #[serde(default)]
    feed_type: FeedType,
    title: Option<String>,
    description: Option<String>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    #[serde(flatten)]
    podcast_settings: PodcastFeedSettingsPatch,
}

#[derive(Debug, Deserialize)]
pub(super) struct UpdateFeedRequest {
    url: Option<String>,
    title: Option<String>,
    poll_interval: Option<i64>,
    is_active: Option<bool>,
    feed_type: Option<FeedType>,
    include_shorts: Option<bool>,
    fetch_full_content: Option<bool>,
    #[serde(flatten)]
    podcast_settings: PodcastFeedSettingsPatch,
}

#[derive(Debug, Deserialize)]
struct OpmlImportRequest {
    opml: String,
}

#[derive(Debug, Default, Deserialize)]
pub(super) struct BackfillFeedRequest {
    #[serde(default)]
    continuation: Option<String>,
    #[serde(default)]
    api_key: Option<String>,
    #[serde(default)]
    client_version: Option<String>,
    #[serde(default)]
    max_pages: Option<usize>,
    #[serde(default)]
    skip_known_pages: Option<bool>,
    #[serde(default)]
    archive_only: Option<bool>,
}

pub(super) async fn feeds_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let feeds = service.feeds().list().await?;
    Ok(Json(serde_json::json!({ "feeds": feeds })))
}

#[derive(Debug, Default, Deserialize)]
pub(super) struct BackgroundQuery {
    #[serde(default)]
    background: bool,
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
            req.feed_type,
            source,
            req.title.as_deref(),
            req.description.as_deref(),
            req.include_shorts,
            req.fetch_full_content,
            podcast_settings,
        )
        .await?;
    if q.background {
        let _ = service.feeds().refresh_in_background(&feed.id).await;
    }
    Ok((StatusCode::CREATED, Json(feed)))
}

pub(super) async fn feeds_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<Feed>, ApiError> {
    let feed = service.feeds().get(&id).await?;
    Ok(Json(feed))
}

pub(super) async fn feeds_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemJson(req): ProblemJson<UpdateFeedRequest>,
) -> Result<Json<Feed>, ApiError> {
    let previous_feed = if q.background
        && (req.url.is_some() || req.include_shorts.is_some() || req.fetch_full_content.is_some())
    {
        Some(service.feeds().get(&id).await?)
    } else {
        None
    };
    let podcast_settings = (!req.podcast_settings.is_empty()).then_some(req.podcast_settings);
    let updated = service
        .feeds()
        .update(
            &id,
            req.title.as_deref(),
            req.poll_interval,
            req.is_active,
            req.feed_type,
            req.url.as_deref(),
            req.include_shorts,
            req.fetch_full_content,
            podcast_settings,
        )
        .await?;
    let should_refresh = previous_feed.as_ref().is_some_and(|prev| {
        prev.url != updated.url || (!prev.include_shorts && updated.include_shorts)
    });
    let enabled_full_content = updated.feed_type == FeedType::Rss
        && previous_feed
            .as_ref()
            .is_some_and(|prev| !prev.fetch_full_content && updated.fetch_full_content);
    if q.background && updated.is_active {
        if should_refresh {
            let _ = service.feeds().refresh_in_background(&updated.id).await;
        }
        if enabled_full_content {
            service.feeds().spawn_backfill_full_content_for_feed(&updated.id);
        }
    }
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

pub(super) async fn feeds_refresh_all(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let refreshed_count = service.feeds().refresh_all_in_background().await?;
    Ok(Json(serde_json::json!({ "refreshed_count": refreshed_count })))
}

pub(super) async fn feeds_backfill(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<BackfillFeedRequest>,
) -> Result<Json<FeedBackfillResult>, ApiError> {
    let skip_known_pages = req.skip_known_pages.unwrap_or(true);
    let default_max_pages = if skip_known_pages { 3 } else { 1 };
    let opts = FeedBackfillOptions {
        continuation: req.continuation,
        api_key: req.api_key,
        client_version: req.client_version,
        max_pages: req.max_pages.unwrap_or(default_max_pages),
        skip_known_pages,
        archive_only: req.archive_only.unwrap_or(false),
    };
    let result = service.feeds().backfill_youtube(&id, opts).await?;
    Ok(Json(result))
}

pub(super) async fn feeds_items(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(query): ProblemQuery<super::items::ItemListQuery>,
) -> Result<Json<ItemPage>, ApiError> {
    // Verify feed exists first
    let _ = service.feeds().get(&id).await?;
    let page = service
        .items()
        .query()
        .with_filter(ItemFilter::from(query))
        .feed_id(id)
        .list_page()
        .await?;
    Ok(Json(page))
}

pub(super) async fn import_opml(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
    ProblemString(body): ProblemString,
) -> Result<Json<serde_json::Value>, ApiError> {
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
    Ok(Json(serde_json::json!({
        "imported_count": imported.len(),
        "feeds": imported,
    })))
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

pub(super) async fn export_data(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<ExportBundle>, ApiError> {
    let bundle = service.export_data().await?;
    Ok(Json(bundle))
}
