use std::sync::Arc;

use axum::{
    Extension, Json,
    extract::State,
    http::{HeaderValue, header},
    response::{IntoResponse, Response},
};
use serde::Serialize;

use super::{
    AuthenticatedDevice,
    error::{ApiError, CompressedProblemJson},
};
use crate::{
    db::{PeerSyncRequest, PeerSyncResponse, SyncCollectionMembershipsSnapshot},
    service::{RocheService, SyncStatus},
};

const fn peer_sync_response_is_non_trivial(res: &PeerSyncResponse) -> bool {
    !res.entries.is_empty()
        || !res.collection_entries.is_empty()
        || !res.collection_generators.is_empty()
        || !res.consumption_log.is_empty()
        || !res.comparisons.is_empty()
        || !res.tombstones.is_empty()
        || !res.boards.is_empty()
        || !res.board_item_states.is_empty()
}

const fn memberships_snapshot_is_non_trivial(snapshot: &SyncCollectionMembershipsSnapshot) -> bool {
    !snapshot.collections.is_empty()
}

async fn serialize_json_response<T>(value: T, offload: bool) -> Result<Response, ApiError>
where
    T: Serialize + Send + 'static,
{
    let bytes = if offload {
        tokio::task::spawn_blocking(move || serde_json::to_vec(&value))
            .await
            .map_err(|e| {
                ApiError::internal(anyhow::anyhow!("Sync response serialization task failed: {e}"))
            })?
            .map_err(|e| {
                ApiError::internal(anyhow::anyhow!("Failed to serialize sync response: {e}"))
            })?
    } else {
        serde_json::to_vec(&value).map_err(|e| {
            ApiError::internal(anyhow::anyhow!("Failed to serialize sync response: {e}"))
        })?
    };
    Ok(([(header::CONTENT_TYPE, HeaderValue::from_static("application/json"))], bytes)
        .into_response())
}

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
) -> Result<Response, ApiError> {
    let Extension(device) =
        device.ok_or_else(|| ApiError::forbidden("Peer sync requires a device bearer token"))?;
    service.auth().verify_sync_peer_binding(&device.token_id, &req.peer_id).await?;
    let res = service.sync().peer_sync(req).await?;
    let offload = peer_sync_response_is_non_trivial(&res);
    serialize_json_response(res, offload).await
}

pub(super) async fn sync_collection_memberships(
    State(service): State<Arc<RocheService>>,
    device: Option<Extension<AuthenticatedDevice>>,
) -> Result<Response, ApiError> {
    let Extension(_device) = device.ok_or_else(|| {
        ApiError::forbidden("Peer collection reconciliation requires a device bearer token")
    })?;
    let snapshot = service.sync().collection_memberships_snapshot().await?;
    let offload = memberships_snapshot_is_non_trivial(&snapshot);
    serialize_json_response(snapshot, offload).await
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        extract::Request,
        http::{StatusCode, header},
    };
    use roche_core::http_body::decompress_http_body_owned;
    use tower::ServiceExt as _;

    use crate::{
        api::ApiRoutes,
        db::{
            CollectionRole, Db, EntryKind, PeerSyncResponse, SyncCollectionMembershipsSnapshot,
            UpsertEntryInput,
        },
        ingest::OfflineFeedFetcher,
        service::create_device_token,
    };

    #[tokio::test]
    async fn test_sync_peer_and_memberships_responses_preserve_json_content_type_and_compression() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "compression-phone", 32).await.unwrap();
        let auth = format!("Bearer {token}");

        // Seed a list + entry so both `sync_peer` and `sync_collection_memberships` take the
        // offloaded `spawn_blocking` serialization path and produce >32-byte JSON payloads.
        let list = db
            .catalog()
            .create_manual_collection(
                "Reading List",
                Some("reading-list"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .unwrap();
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Designing Data-Intensive Applications".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().add_collection_entry(&list.id, &entry.id, None).await.unwrap();

        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);
        let sync_req_body = serde_json::json!({
            "peer_id": "android-compress-1",
            "device_name": "Compression Phone",
            "since_seq": 0
        })
        .to_string();

        for encoding in ["gzip", "br"] {
            let req = Request::builder()
                .method("POST")
                .uri("/api/v1/sync/peer")
                .header(header::AUTHORIZATION, &auth)
                .header(header::CONTENT_TYPE, "application/json")
                .header(header::ACCEPT_ENCODING, encoding)
                .body(Body::from(sync_req_body.clone()))
                .unwrap();
            let resp = app.clone().oneshot(req).await.unwrap();
            assert_eq!(resp.status(), StatusCode::OK, "encoding={encoding}");
            assert_eq!(
                resp.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()),
                Some("application/json"),
                "Content-Type must remain application/json for encoding={encoding}"
            );
            assert_eq!(
                resp.headers().get(header::CONTENT_ENCODING).and_then(|v| v.to_str().ok()),
                Some(encoding),
                "CompressionLayer must compress offloaded sync_peer response with {encoding}"
            );
            let wire = to_bytes(resp.into_body(), usize::MAX).await.unwrap().to_vec();
            let decoded =
                decompress_http_body_owned(wire, Some(encoding), 8 * 1024 * 1024).unwrap();
            let parsed: PeerSyncResponse = serde_json::from_slice(&decoded).unwrap();
            assert!(parsed.entries.iter().any(|e| e.id == entry.id));

            let snap_req = Request::builder()
                .method("GET")
                .uri("/api/v1/sync/collection-memberships")
                .header(header::AUTHORIZATION, &auth)
                .header(header::ACCEPT_ENCODING, encoding)
                .body(Body::empty())
                .unwrap();
            let snap_resp = app.clone().oneshot(snap_req).await.unwrap();
            assert_eq!(snap_resp.status(), StatusCode::OK, "memberships encoding={encoding}");
            assert_eq!(
                snap_resp.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()),
                Some("application/json"),
            );
            assert_eq!(
                snap_resp.headers().get(header::CONTENT_ENCODING).and_then(|v| v.to_str().ok()),
                Some(encoding),
            );
            let snap_wire = to_bytes(snap_resp.into_body(), usize::MAX).await.unwrap().to_vec();
            let snap_decoded =
                decompress_http_body_owned(snap_wire, Some(encoding), 8 * 1024 * 1024).unwrap();
            let snap_parsed: SyncCollectionMembershipsSnapshot =
                serde_json::from_slice(&snap_decoded).unwrap();
            assert!(
                snap_parsed
                    .collections
                    .iter()
                    .any(|g| g.collection_id == list.id && g.entry_ids.contains(&entry.id))
            );
        }
    }
}
