use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use roche_core::math::strip_inline_math_delimiters;
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    error::{ApiError, ProblemJson, ProblemPath},
    views::sanitize_item_detail_for_web,
};
use crate::{
    db::Media,
    domain::{ArchiveBatchOptions, ItemStatus, ProgressSource},
    service::{ItemDetail, RocheService},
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
    #[cfg_attr(test, ts(optional = nullable))]
    older_than_days: Option<u32>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    dry_run: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ArchiveBatchResponse {
    archived_count: u64,
    archived_ids: Vec<String>,
    protected_count: u64,
    remaining_count: u64,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct RestoreBatchRequest {
    #[serde(default)]
    item_ids: Vec<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct RestoreBatchResponse {
    restored_count: u64,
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
    let mut detail = service
        .items()
        .update_with_source(
            &id,
            req.status,
            req.is_favorite,
            req.read_progress,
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
    let outcome = service
        .items()
        .archive_batch(
            &req.item_ids,
            req.feed_id.as_deref(),
            req.all_unread,
            ArchiveBatchOptions { older_than_days: req.older_than_days, dry_run: req.dry_run },
        )
        .await?;
    Ok(Json(ArchiveBatchResponse {
        archived_count: outcome.archived_count,
        archived_ids: outcome.archived_ids,
        protected_count: outcome.protected_count,
        remaining_count: outcome.remaining_count,
    }))
}

pub(super) async fn items_restore_batch(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<RestoreBatchRequest>,
) -> Result<Json<RestoreBatchResponse>, ApiError> {
    let restored_count = service.items().restore_batch(&req.item_ids).await?;
    Ok(Json(RestoreBatchResponse { restored_count }))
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
