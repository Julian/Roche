use std::sync::Arc;

use axum::{Extension, Json, extract::State};

use super::{
    AuthenticatedDevice,
    error::{ApiError, CompressedProblemJson},
};
use crate::{
    db::{PeerSyncRequest, PeerSyncResponse, SyncCollectionMembershipsSnapshot},
    service::{RocheService, SyncStatus},
};

pub(super) async fn sync_status(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<SyncStatus>, ApiError> {
    let status = service.sync().status().await?;
    Ok(Json(status))
}

pub(super) async fn sync_peer(
    State(service): State<Arc<RocheService>>,
    device: Option<Extension<AuthenticatedDevice>>,
    CompressedProblemJson(req): CompressedProblemJson<PeerSyncRequest>,
) -> Result<Json<PeerSyncResponse>, ApiError> {
    let Extension(device) =
        device.ok_or_else(|| ApiError::forbidden("Peer sync requires a device bearer token"))?;
    service.auth().verify_sync_peer_binding(&device.token_id, &req.peer_id).await?;
    let res = service.sync().peer_sync(req).await?;
    Ok(Json(res))
}

pub(super) async fn sync_collection_memberships(
    State(service): State<Arc<RocheService>>,
    device: Option<Extension<AuthenticatedDevice>>,
) -> Result<Json<SyncCollectionMembershipsSnapshot>, ApiError> {
    let Extension(_device) = device.ok_or_else(|| {
        ApiError::forbidden("Peer collection reconciliation requires a device bearer token")
    })?;
    let snapshot = service.sync().collection_memberships_snapshot().await?;
    Ok(Json(snapshot))
}
