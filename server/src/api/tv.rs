use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};

use super::error::{ApiError, ProblemJson, ProblemPath};
use crate::{
    db::TvDeviceSummary,
    service::{
        RocheService, TvControlAction, TvControlResult, TvDeviceStatus, TvPlayResult, TvQueueResult,
    },
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct PairTvDeviceRequest {
    pairing_code: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    name: Option<String>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct PlayTvRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    video_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    item_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    start_seconds: Option<f64>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct QueueTvRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    video_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    item_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ControlTvRequest {
    action: TvControlAction,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    position_seconds: Option<f64>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    volume: Option<u8>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct TvDevicesResponse {
    devices: Vec<TvDeviceSummary>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct TvPairResponse {
    device: TvDeviceSummary,
}

pub(super) async fn tv_devices_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<TvDevicesResponse>, ApiError> {
    let devices = service.smarttube().list_devices().await?;
    Ok(Json(TvDevicesResponse { devices }))
}

pub(super) async fn tv_devices_pair(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<PairTvDeviceRequest>,
) -> Result<(StatusCode, Json<TvPairResponse>), ApiError> {
    let device = service.smarttube().pair(&req.pairing_code, req.name.as_deref()).await?;
    Ok((StatusCode::CREATED, Json(TvPairResponse { device })))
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
