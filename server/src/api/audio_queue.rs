use std::sync::Arc;

use axum::{Json, extract::State};
use roche_core::domain::AudioQueuePlacement;
use serde::Deserialize;

use super::error::{ApiError, ProblemJson, ProblemPath};
use crate::{db::AudioQueueResponse, service::RocheService};

#[derive(Debug, Deserialize)]
pub(super) struct AddAudioQueueItemRequest {
    entry_id: String,
    #[serde(default)]
    placement: AudioQueuePlacement,
    #[serde(default)]
    active_entry_id: Option<String>,
}

#[derive(Debug, Deserialize)]
pub(super) struct ReorderAudioQueueRequest {
    entry_ids: Vec<String>,
}

pub(super) async fn audio_queue_get(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    Ok(Json(service.audio_queue().list().await?))
}

pub(super) async fn audio_queue_add_item(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<AddAudioQueueItemRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service
        .audio_queue()
        .add_item(&req.entry_id, req.placement, req.active_entry_id.as_deref())
        .await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_reorder(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<ReorderAudioQueueRequest>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service.audio_queue().reorder(&req.entry_ids).await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_remove_item(
    State(service): State<Arc<RocheService>>,
    ProblemPath(entry_id): ProblemPath<String>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    let resp = service.audio_queue().remove_item(&entry_id).await?;
    Ok(Json(resp))
}

pub(super) async fn audio_queue_clear(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<AudioQueueResponse>, ApiError> {
    Ok(Json(service.audio_queue().clear().await?))
}
