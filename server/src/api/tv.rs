use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::Deserialize;

use super::error::{ApiError, ProblemJson, ProblemPath};
use crate::service::{
    RocheService, TvControlAction, TvControlResult, TvDeviceStatus, TvPlayResult, TvQueueResult,
};

#[derive(Debug, Deserialize)]
pub(super) struct PairTvDeviceRequest {
    pairing_code: String,
    #[serde(default)]
    name: Option<String>,
}

#[derive(Debug, Deserialize)]
pub(super) struct PlayTvRequest {
    #[serde(default)]
    video_id: Option<String>,
    #[serde(default)]
    item_id: Option<String>,
    #[serde(default)]
    start_seconds: Option<f64>,
}

#[derive(Debug, Deserialize)]
pub(super) struct QueueTvRequest {
    #[serde(default)]
    video_id: Option<String>,
    #[serde(default)]
    item_id: Option<String>,
}

#[derive(Debug, Deserialize)]
pub(super) struct ControlTvRequest {
    action: TvControlAction,
    #[serde(default)]
    position_seconds: Option<f64>,
    #[serde(default)]
    volume: Option<u8>,
}

pub(super) async fn tv_devices_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let devices = service.smarttube().list_devices().await?;
    Ok(Json(serde_json::json!({ "devices": devices })))
}

pub(super) async fn tv_devices_pair(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<PairTvDeviceRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), ApiError> {
    let device = service.smarttube().pair(&req.pairing_code, req.name.as_deref()).await?;
    Ok((StatusCode::CREATED, Json(serde_json::json!({ "device": device }))))
}

pub(super) async fn tv_devices_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    service.smarttube().delete(&id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn tv_devices_status(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<TvDeviceStatus>, ApiError> {
    let status = service.smarttube().status(&id).await?;
    Ok(Json(status))
}

pub(super) async fn tv_devices_play(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<PlayTvRequest>,
) -> Result<Json<TvPlayResult>, ApiError> {
    let result = service
        .smarttube()
        .play(&id, req.video_id.as_deref(), req.item_id.as_deref(), req.start_seconds)
        .await?;
    Ok(Json(result))
}

pub(super) async fn tv_devices_queue(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<QueueTvRequest>,
) -> Result<Json<TvQueueResult>, ApiError> {
    let result =
        service.smarttube().queue(&id, req.video_id.as_deref(), req.item_id.as_deref()).await?;
    Ok(Json(result))
}

pub(super) async fn tv_devices_control(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<ControlTvRequest>,
) -> Result<Json<TvControlResult>, ApiError> {
    let result =
        service.smarttube().control(&id, req.action, req.position_seconds, req.volume).await?;
    Ok(Json(result))
}
