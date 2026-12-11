use std::sync::Arc;

use axum::{Extension, Json, extract::State};
use serde::Deserialize;

use super::{
    AuthenticatedDevice,
    error::{ApiError, ProblemJson, ProblemQuery},
};
use crate::{
    db::{PeerSyncRequest, PeerSyncResponse, SyncCollectionMembershipsSnapshot},
    service::{RocheService, SyncChanges, SyncStatus},
};

#[derive(Debug, Default, Deserialize)]
pub(super) struct SyncChangesQuery {
    since_id: Option<i64>,
    limit: Option<i64>,
}

pub(super) async fn sync_status(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<SyncStatus>, ApiError> {
    let status = service.sync().status().await?;
    Ok(Json(status))
}

pub(super) async fn sync_changes(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(query): ProblemQuery<SyncChangesQuery>,
) -> Result<Json<SyncChanges>, ApiError> {
    let changes = service.sync().changes(query.since_id, query.limit).await?;
    Ok(Json(changes))
}

pub(super) async fn sync_peer(
    State(service): State<Arc<RocheService>>,
    device: Option<Extension<AuthenticatedDevice>>,
    ProblemJson(req): ProblemJson<PeerSyncRequest>,
) -> Result<Json<PeerSyncResponse>, ApiError> {
    let Extension(device) =
        device.ok_or_else(|| ApiError::forbidden("Peer sync requires a device bearer token"))?;
    service.auth().verify_sync_peer_binding(&device.token_id, &req.peer_id).await?;
    let has_ranking_changes = !req.comparisons.is_empty()
        || req.entries.iter().any(|e| e.merged_into_id.is_some())
        || req
            .tombstones
            .iter()
            .any(|t| t.entity_type == crate::db::ActivityEntityType::Comparison);
    let res = service.sync().peer_sync(req).await?;
    if has_ranking_changes {
        service.spawn_ep_cache_warm();
    }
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
