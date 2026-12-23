use std::sync::Arc;

use axum::{Json, extract::State};
use roche_core::domain::AudioQueuePlacement;
use serde::Deserialize;

use super::{
    error::{ApiError, ProblemJson, ProblemPath},
    http_auth::RequestSecurityContext,
    views::AudioQueueResponse,
};
use crate::service::RocheService;

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AddAudioQueueItemRequest {
    entry_id: String,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    placement: AudioQueuePlacement,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    active_entry_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ReorderAudioQueueRequest {
    entry_ids: Vec<String>,
}

pub(super) async fn audio_queue_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let items = service.db().audio_queue().list_audio_queue().await?;
    Ok(Json(AudioQueueResponse::from_items(items, sec.forwarded_https)))
}

pub(super) async fn audio_queue_add_item(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<AddAudioQueueItemRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let items = service
        .db()
        .audio_queue()
        .add_to_audio_queue(&req.entry_id, req.placement, req.active_entry_id.as_deref())
        .await?;
    Ok(Json(AudioQueueResponse::from_items(items, sec.forwarded_https)))
}

pub(super) async fn audio_queue_reorder(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<ReorderAudioQueueRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let items = service.db().audio_queue().reorder_audio_queue(&req.entry_ids).await?;
    Ok(Json(AudioQueueResponse::from_items(items, sec.forwarded_https)))
}

pub(super) async fn audio_queue_remove_item(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let items = service.db().audio_queue().remove_from_audio_queue(&entry_id).await?;
    Ok(Json(AudioQueueResponse::from_items(items, sec.forwarded_https)))
}

pub(super) async fn audio_queue_clear(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let items = service.db().audio_queue().clear_audio_queue().await?;
    Ok(Json(AudioQueueResponse::from_items(items, sec.forwarded_https)))
}
