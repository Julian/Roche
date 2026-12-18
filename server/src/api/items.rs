use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use chrono::{DateTime, Utc};
use roche_core::math::strip_inline_math_delimiters;
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    error::{ApiError, ProblemJson, ProblemPath},
    views::sanitize_item_detail_for_web,
};
use crate::{
    db::Media,
    domain::{ItemStatus, ProgressSource, ReadAtPatch},
    service::{ItemDetail, RocheService},
    util::clock::now_utc,
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct SaveItemRequest {
    url: Url,
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    tags: Vec<String>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ArchiveBatchRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    item_ids: Vec<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    feed_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    all_unread: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ArchiveBatchResponse {
    archived_count: u64,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UpdateItemRequest {
    #[cfg_attr(test, ts(optional = nullable))]
    status: Option<ItemStatus>,
    #[cfg_attr(test, ts(optional = nullable))]
    is_favorite: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    read_progress: Option<f64>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    progress_source: Option<ProgressSource>,
    #[allow(clippy::option_option)]
    #[serde(default, deserialize_with = "super::deserialize_optional_nullable")]
    #[cfg_attr(test, ts(optional = nullable, as = "Option<DateTime<Utc>>"))]
    read_at: Option<Option<DateTime<Utc>>>,
    #[cfg_attr(test, ts(optional = nullable))]
    is_read: Option<bool>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AddItemTagRequest {
    #[cfg_attr(test, ts(optional = nullable))]
    tag_id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    name: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct SaveItemResponse {
    #[serde(flatten)]
    detail: ItemDetail,
    title_plain: String,
}

#[derive(Debug, Serialize)]
pub(super) struct ItemMediaListResponse {
    media: Vec<Media>,
}

pub(super) async fn items_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().get(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_save(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<SaveItemRequest>,
) -> Result<(StatusCode, Json<SaveItemResponse>), ApiError> {
    let mut detail = service.items().save(&req.url, req.title.as_deref(), &req.tags).await?;
    let title_plain = strip_inline_math_delimiters(&detail.item.title);
    sanitize_item_detail_for_web(&mut detail);
    Ok((StatusCode::CREATED, Json(SaveItemResponse { detail, title_plain })))
}

pub(super) async fn items_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<UpdateItemRequest>,
) -> Result<Json<ItemDetail>, ApiError> {
    let resolved_read_at = match req.read_at {
        Some(Some(ts)) => ReadAtPatch::MarkRead(ts),
        Some(None) => ReadAtPatch::MarkUnread,
        None => match req.is_read {
            Some(true) => ReadAtPatch::MarkRead(now_utc()),
            Some(false) => ReadAtPatch::MarkUnread,
            None => ReadAtPatch::Unchanged,
        },
    };
    let mut detail = service
        .items()
        .update_with_source(
            &id,
            req.status,
            req.is_favorite,
            req.read_progress,
            resolved_read_at,
            req.progress_source,
        )
        .await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_dismiss(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().dismiss(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_archive_batch(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<ArchiveBatchRequest>,
) -> Result<Json<ArchiveBatchResponse>, ApiError> {
    let archived_count = service
        .items()
        .archive_batch(&req.item_ids, req.feed_id.as_deref(), req.all_unread)
        .await?;
    Ok(Json(ArchiveBatchResponse { archived_count }))
}

pub(super) async fn items_unarchive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().unarchive(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_add_tag(
    State(service): State<Arc<RocheService>>,
    ProblemPath(item_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<AddItemTagRequest>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail =
        service.items().add_tag(&item_id, req.tag_id.as_deref(), req.name.as_deref()).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_remove_tag(
    State(service): State<Arc<RocheService>>,
    ProblemPath((item_id, tag_id)): ProblemPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    service.items().remove_tag(&item_id, &tag_id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn items_media_list(
    State(service): State<Arc<RocheService>>,
    ProblemPath(item_id): ProblemPath<String>,
) -> Result<Json<ItemMediaListResponse>, ApiError> {
    let media = service.items().list_media(&item_id).await?;
    Ok(Json(ItemMediaListResponse { media }))
}
