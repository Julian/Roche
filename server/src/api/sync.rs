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
    error::{ApiError, CompressedProblemJson, ProblemJson},
};
use crate::{
    db::{
        PeerSyncRequest, PeerSyncResponse, SyncCollectionMembershipsSnapshot,
        SyncMembershipRepairRequest, SyncMembershipRepairResponse,
    },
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
        || !res.feed_links.is_empty()
        || !res.entry_links.is_empty()
        || !res.rebroadcast_links.is_empty()
        || !res.rebroadcast_cues.is_empty()
}

const fn memberships_snapshot_is_non_trivial(snapshot: &SyncCollectionMembershipsSnapshot) -> bool {
    !snapshot.collections.is_empty()
}

const fn membership_repair_is_non_trivial(res: &SyncMembershipRepairResponse) -> bool {
    !res.entries.is_empty()
        || !res.collection_entries.is_empty()
        || !res.collection_generators.is_empty()
        || !res.tombstones.is_empty()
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

pub(super) async fn sync_collection_memberships_repair(
    State(service): State<Arc<RocheService>>,
    device: Option<Extension<AuthenticatedDevice>>,
    ProblemJson(req): ProblemJson<SyncMembershipRepairRequest>,
) -> Result<Response, ApiError> {
    let Extension(_device) = device.ok_or_else(|| {
        ApiError::forbidden("Peer collection repair requires a device bearer token")
    })?;
    let res = service.sync().repair_collection_memberships(req).await?;
    let offload = membership_repair_is_non_trivial(&res);
    serialize_json_response(res, offload).await
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        extract::Request,
        http::{StatusCode, header},
    };
    use jiff::SignedDuration;
    use roche_core::UtcDateTime;
    use roche_core::{hlc::HlcTimestamp, http_body::decompress_http_body_owned};
    use tower::ServiceExt as _;

    use crate::{
        api::ApiRoutes,
        db::{
            CollectionRole, ContentType, Db, EntryKind, MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS,
            PeerSyncResponse, SyncCollectionMembershipsSnapshot, SyncMembershipRepairPair,
            SyncMembershipRepairRequest, SyncMembershipRepairResponse, UpsertEntryInput,
        },
        ingest::OfflineFeedFetcher,
        service::{create_device_token, create_pairing_code},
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

    #[tokio::test]
    async fn test_sync_collection_memberships_repair_auth_bounds_and_payload() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "repair-phone", 32).await.unwrap();
        let auth = format!("Bearer {token}");

        let list = db
            .catalog()
            .create_manual_collection("Repair List", None, CollectionRole::List, None, None)
            .await
            .unwrap();
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Repair Target".to_owned(),
                url: Some("https://example.org/repair-target".to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_content (entry_id, content_html, content_type)
             VALUES (?, '<p>Full repair body</p>', ?)",
        )
        .bind(&entry.id)
        .bind(ContentType::Article)
        .execute(db.pool())
        .await
        .unwrap();
        db.catalog().add_collection_entry(&list.id, &entry.id, None).await.unwrap();

        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);
        let repair_body = serde_json::to_string(&SyncMembershipRepairRequest {
            pairs: vec![SyncMembershipRepairPair {
                collection_id: list.id.clone(),
                entry_id: entry.id.clone(),
            }],
            generator_collection_ids: Vec::new(),
        })
        .unwrap();

        // 1. Missing auth -> 401
        let unauth = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(repair_body.clone()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(unauth.status(), StatusCode::UNAUTHORIZED);

        // 2. Web session cookie (without device bearer token) -> 403
        let code = create_pairing_code(db.auth(), 300).await.unwrap();
        let login_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/login")
                    .header(header::CONTENT_TYPE, "application/json")
                    .header("sec-fetch-site", "same-origin")
                    .body(Body::from(serde_json::json!({ "pairing_code": code }).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(login_resp.status(), StatusCode::OK);
        let cookie = login_resp
            .headers()
            .get_all(header::SET_COOKIE)
            .iter()
            .filter_map(|v| v.to_str().ok())
            .find(|v| v.starts_with("roche_session="))
            .unwrap()
            .split(';')
            .next()
            .unwrap()
            .to_owned();
        let web_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::COOKIE, &cookie)
                    .header(header::CONTENT_TYPE, "application/json")
                    .header("sec-fetch-site", "same-origin")
                    .body(Body::from(repair_body.clone()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(web_resp.status(), StatusCode::FORBIDDEN);

        // 3. Exceeding pair or generator bounds -> 400 Bad Request
        let too_many_pairs = SyncMembershipRepairRequest {
            pairs: (0..=MAX_REPAIR_PAIRS)
                .map(|idx| SyncMembershipRepairPair {
                    collection_id: format!("c-{idx}"),
                    entry_id: format!("e-{idx}"),
                })
                .collect(),
            generator_collection_ids: Vec::new(),
        };
        let bad_pairs_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::to_string(&too_many_pairs).unwrap()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(bad_pairs_resp.status(), StatusCode::BAD_REQUEST);

        let too_many_gens = SyncMembershipRepairRequest {
            pairs: Vec::new(),
            generator_collection_ids: (0..=MAX_REPAIR_GENERATORS)
                .map(|idx| format!("g-{idx}"))
                .collect(),
        };
        let bad_gens_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::to_string(&too_many_gens).unwrap()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(bad_gens_resp.status(), StatusCode::BAD_REQUEST);

        // 4. Valid device bearer token -> 200 OK with full content & compression
        let ok_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .header(header::ACCEPT_ENCODING, "gzip")
                    .body(Body::from(repair_body))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(ok_resp.status(), StatusCode::OK);
        assert_eq!(
            ok_resp.headers().get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()),
            Some("application/json"),
        );
        assert_eq!(
            ok_resp.headers().get(header::CONTENT_ENCODING).and_then(|v| v.to_str().ok()),
            Some("gzip"),
        );
        let wire = to_bytes(ok_resp.into_body(), usize::MAX).await.unwrap().to_vec();
        let decoded = decompress_http_body_owned(wire, Some("gzip"), 8 * 1024 * 1024).unwrap();
        let parsed: SyncMembershipRepairResponse = serde_json::from_slice(&decoded).unwrap();
        assert_eq!(parsed.collection_entries.len(), 1);
        assert_eq!(parsed.collection_entries[0].collection_id, list.id);
        assert_eq!(parsed.collection_entries[0].entry_id, entry.id);
        let target = parsed.entries.iter().find(|e| e.id == entry.id).expect("repaired entry");
        assert_eq!(
            target.content.as_ref().and_then(|c| c.content_html.as_deref()),
            Some("<p>Full repair body</p>")
        );
    }

    #[tokio::test]
    async fn test_sync_peer_omit_unchanged_echo_suppresses_clean_and_echoes_sanitized() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "echo-phone", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);

        // Initial handshake to establish non-zero since_seq.
        let init_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/peer")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "peer_id": "android-echo-1",
                            "device_name": "Echo Phone",
                            "since_seq": 0
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(init_resp.status(), StatusCode::OK);
        let init_parsed: PeerSyncResponse =
            serde_json::from_slice(&to_bytes(init_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();

        let now = UtcDateTime::now() - SignedDuration::from_secs(5);
        let hlc1 = HlcTimestamp::new(now.timestamp_millis(), 1, "android-echo-1").encode();
        let hlc2 = HlcTimestamp::new(now.timestamp_millis(), 2, "android-echo-1").encode();

        // 1. Clean entry with omit_unchanged_echo=true -> empty delta & cursor advances.
        let clean_id = "11111111-1111-4111-8111-111111111111";
        let clean_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/peer")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "peer_id": "android-echo-1",
                            "device_name": "Echo Phone",
                            "since_seq": init_parsed.sync_seq,
                            "omit_unchanged_echo": true,
                            "entries": [{
                                "id": clean_id,
                                "kind": "book",
                                "title": "Clean Book",
                                "creators": ["Ada Lovelace"],
                                "summary": "Already clean.",
                                "created_at": now,
                                "updated_at": now,
                                "hlc": hlc1
                            }]
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(clean_resp.status(), StatusCode::OK);
        let clean_parsed: PeerSyncResponse =
            serde_json::from_slice(&to_bytes(clean_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        assert!(clean_parsed.entries.is_empty(), "clean upload must not be echoed");
        assert!(!clean_parsed.has_more);
        assert!(clean_parsed.sync_seq > init_parsed.sync_seq);
        assert!(clean_parsed.collection_memberships_digest.is_some());

        // 2. Entry altered by HTML sanitization must be echoed back even with omit_unchanged_echo=true.
        let dirty_id = "22222222-2222-4222-8222-222222222222";
        let dirty_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/peer")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "peer_id": "android-echo-1",
                            "device_name": "Echo Phone",
                            "since_seq": clean_parsed.sync_seq,
                            "omit_unchanged_echo": true,
                            "entries": [{
                                "id": dirty_id,
                                "kind": "article",
                                "title": "Sanitized Article",
                                "url": "https://example.org/sanitized",
                                "summary": "Safe excerpt",
                                "created_at": now,
                                "updated_at": now,
                                "hlc": hlc2,
                                "content": {
                                    "content_type": "article",
                                    "content_html": "<p>Safe</p><script>alert(1)</script>"
                                }
                            }]
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(dirty_resp.status(), StatusCode::OK);
        let dirty_parsed: PeerSyncResponse =
            serde_json::from_slice(&to_bytes(dirty_resp.into_body(), usize::MAX).await.unwrap())
                .unwrap();
        let echoed = dirty_parsed
            .entries
            .iter()
            .find(|e| e.id == dirty_id)
            .expect("sanitized entry must be echoed back");
        assert_eq!(
            echoed.content.as_ref().and_then(|c| c.content_html.as_deref()),
            Some("<p>Safe</p>")
        );
    }

    #[tokio::test]
    async fn test_sync_collection_memberships_repair_accepts_max_uuid_payload_body_limit() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "repair-max-body", 32).await.unwrap();
        let auth = format!("Bearer {token}");

        let list = db
            .catalog()
            .create_manual_collection("Max Repair List", None, CollectionRole::List, None, None)
            .await
            .unwrap();
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Max Payload Book".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog().add_collection_entry(&list.id, &entry.id, None).await.unwrap();

        let mut pairs = Vec::with_capacity(MAX_REPAIR_PAIRS);
        pairs.push(SyncMembershipRepairPair {
            collection_id: list.id.clone(),
            entry_id: entry.id.clone(),
        });
        for idx in 1..MAX_REPAIR_PAIRS {
            pairs.push(SyncMembershipRepairPair {
                collection_id: format!("10000000-0000-4000-8000-{idx:012}"),
                entry_id: format!("20000000-0000-4000-8000-{idx:012}"),
            });
        }
        let generator_collection_ids: Vec<String> = (0..MAX_REPAIR_GENERATORS)
            .map(|idx| format!("30000000-0000-4000-8000-{idx:012}"))
            .collect();

        // Pretty-printed max-size UUID payload exceeds API_STANDARD_BODY_LIMIT (64 KiB)
        // and must succeed under API_REPAIR_BODY_LIMIT (256 KiB).
        let payload = serde_json::to_string_pretty(&SyncMembershipRepairRequest {
            pairs,
            generator_collection_ids,
        })
        .unwrap();
        assert!(
            payload.len() > 64 * 1024 && payload.len() < 256 * 1024,
            "expected payload between 64 KiB and 256 KiB, got {} bytes",
            payload.len()
        );

        let app = ApiRoutes::router_with_fetcher(&db, OfflineFeedFetcher);
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(payload))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let parsed: SyncMembershipRepairResponse =
            serde_json::from_slice(&to_bytes(resp.into_body(), usize::MAX).await.unwrap()).unwrap();
        assert_eq!(parsed.collection_entries.len(), 1);
        assert_eq!(parsed.collection_entries[0].collection_id, list.id);
        assert_eq!(parsed.collection_entries[0].entry_id, entry.id);

        // Oversized body (> 256 KiB) must be rejected with 413 Payload Too Large.
        let oversized_body = format!("{{\"pairs\":[],\"padding\":\"{}\"}}", "x".repeat(260 * 1024));
        let too_large = app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/sync/collection-memberships/repair")
                    .header(header::AUTHORIZATION, &auth)
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(oversized_body))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(too_large.status(), StatusCode::PAYLOAD_TOO_LARGE);
    }
}
