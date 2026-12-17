use std::sync::Arc;

use axum::{Json, extract::State};
use roche_core::domain::AudioQueuePlacement;
use serde::Deserialize;

use super::{
    error::{ApiError, ProblemJson, ProblemPath},
    http_auth::RequestSecurityContext,
};
use crate::service::{AudioQueueResponse, RocheService};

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
    Ok(Json(service.audio_queue().list(sec.forwarded_https).await?))
}

pub(super) async fn audio_queue_add_item(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<AddAudioQueueItemRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service
        .audio_queue()
        .add_item(&req.entry_id, req.placement, req.active_entry_id.as_deref(), sec.forwarded_https)
        .await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_reorder(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemJson(req): ProblemJson<ReorderAudioQueueRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service.audio_queue().reorder(&req.entry_ids, sec.forwarded_https).await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_remove_item(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service.audio_queue().remove_item(&entry_id, sec.forwarded_https).await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_clear(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    Ok(Json(service.audio_queue().clear(sec.forwarded_https).await?))
}
