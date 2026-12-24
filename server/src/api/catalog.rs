use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use roche_core::UtcDateTime;
use roche_core::math::strip_inline_math_delimiters;
use serde::{Deserialize, Serialize};

use super::{
    error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath},
    views::{
        sanitize_catalog_creators, sanitize_collection_plain_fields,
        sanitize_generator_plain_fields,
    },
};
use crate::{
    db::{
        CatalogEntry, CollectionGeneratorState, CollectionSummary, ConsumptionLogView,
        EntryDetailView, UpsertEntryInput,
    },
    domain::{CollectionRole, ConsumptionStatus},
    service::{RocheService, UpdateEntryPatch},
    util::Patch,
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct CreateCollectionRequest {
    title: String,
    #[cfg_attr(test, ts(optional = nullable))]
    slug: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    role: CollectionRole,
    #[cfg_attr(test, ts(optional = nullable))]
    summary: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    color: Option<String>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AddCollectionEntryRequest {
    entry_id: String,
    #[cfg_attr(test, ts(optional = nullable))]
    position: Option<f64>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct MergeEntryRequest {
    canonical_id: String,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct GeneratorUpdateRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    enabled: Option<bool>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    current_entry_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    drawn_at: Option<UtcDateTime>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct GeneratorAdvanceRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    notes: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct GeneratorAdvanceResponse {
    completed_entry: CatalogEntry,
    completed_title_plain: String,
    generator: CollectionGeneratorState,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UpsertEntryResponse {
    #[serde(flatten)]
    entry: CatalogEntry,
    title_plain: String,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UpdateDiaryLogRequest {
    #[cfg_attr(test, ts(optional = nullable))]
    status: Option<ConsumptionStatus>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable, as = "Option<String>"))]
    notes: Patch<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    ts: Option<UtcDateTime>,
}

pub(super) async fn catalog_lists_create(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<CreateCollectionRequest>,
) -> Result<(StatusCode, Json<CollectionSummary>), ApiError> {
    let mut created = service
        .db()
        .catalog()
        .create_manual_collection(
            &req.title,
            req.slug.as_deref(),
            req.role,
            req.summary.as_deref(),
            req.color.as_deref(),
        )
        .await?;
    sanitize_collection_plain_fields(&mut created);
    Ok((StatusCode::CREATED, Json(created)))
}

pub(super) async fn catalog_list_add_entry(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug_or_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<AddCollectionEntryRequest>,
) -> Result<StatusCode, ApiError> {
    service.db().catalog().add_collection_entry(&slug_or_id, &req.entry_id, req.position).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_list_remove_entry(
    State(service): State<Arc<RocheService>>,
    ProblemPath((slug_or_id, entry_id)): ProblemPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    if !service.db().catalog().remove_collection_entry(&slug_or_id, &entry_id).await? {
        return Err(ApiError::not_found("Entry is not in the specified collection"));
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_entries_upsert(
    State(service): State<Arc<RocheService>>,
    ProblemJson(input): ProblemJson<UpsertEntryInput>,
) -> Result<(StatusCode, Json<UpsertEntryResponse>), ApiError> {
    let mut entry = service.db().catalog().upsert_entry(&input).await?;
    let title_plain = strip_inline_math_delimiters(&entry.title);
    sanitize_catalog_creators(&mut entry);
    Ok((StatusCode::CREATED, Json(UpsertEntryResponse { entry, title_plain })))
}

pub(super) async fn catalog_entry_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<UpdateEntryPatch>,
) -> Result<Json<EntryDetailView>, ApiError> {
    let updated = service.catalog().update_entry_patch(&id, req).await?;
    Ok(Json(updated))
}

pub(super) async fn catalog_entry_enrich(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<EntryDetailView>, ApiError> {
    let detail = service.enrich().enrich_entry_now(&id).await?;
    Ok(Json(detail))
}

pub(super) async fn catalog_entry_merge(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<MergeEntryRequest>,
) -> Result<Json<CatalogEntry>, ApiError> {
    let merged = service.catalog().merge_entries(&id, &req.canonical_id).await?;
    Ok(Json(merged))
}

pub(super) async fn catalog_diary_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<UpdateDiaryLogRequest>,
) -> Result<Json<ConsumptionLogView>, ApiError> {
    let updated = service
        .db()
        .catalog()
        .update_consumption_log(&id, req.status, req.notes.as_deref(), req.ts)
        .await?;
    Ok(Json(updated))
}

pub(super) async fn catalog_diary_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    if !service.db().catalog().delete_consumption_log(&id).await? {
        return Err(ApiError::not_found(format!("Consumption log '{id}' not found")));
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_want_remove(
    State(service): State<Arc<RocheService>>,
    ProblemPath((queue, entry_id_or_query)): ProblemPath<(String, String)>,
) -> Result<Json<CatalogEntry>, ApiError> {
    let removed = service.db().catalog().unwant_entry(&queue, &entry_id_or_query).await?;
    Ok(Json(removed))
}

pub(super) async fn catalog_list_generator_patch(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug_or_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<GeneratorUpdateRequest>,
) -> Result<Json<CollectionGeneratorState>, ApiError> {
    let mut state = service
        .db()
        .catalog()
        .update_collection_generator(
            &slug_or_id,
            req.enabled,
            req.current_entry_id.as_deref(),
            req.drawn_at,
        )
        .await?;
    sanitize_generator_plain_fields(&mut state);
    Ok(Json(state))
}

pub(super) async fn catalog_list_generator_finish(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug_or_id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<GeneratorAdvanceRequest>,
) -> Result<Json<GeneratorAdvanceResponse>, ApiError> {
    let (mut completed_entry, mut generator) = service
        .db()
        .catalog()
        .finish_active_generator_entry(&slug_or_id, req.notes.as_deref())
        .await?;
    let completed_title_plain = strip_inline_math_delimiters(&completed_entry.title);
    sanitize_catalog_creators(&mut completed_entry);
    sanitize_generator_plain_fields(&mut generator);
    Ok(Json(GeneratorAdvanceResponse { completed_entry, completed_title_plain, generator }))
}

pub(super) async fn catalog_list_generator_abandon(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug_or_id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<GeneratorAdvanceRequest>,
) -> Result<Json<GeneratorAdvanceResponse>, ApiError> {
    let (mut completed_entry, mut generator) = service
        .db()
        .catalog()
        .abandon_active_generator_entry(&slug_or_id, req.notes.as_deref())
        .await?;
    let completed_title_plain = strip_inline_math_delimiters(&completed_entry.title);
    sanitize_catalog_creators(&mut completed_entry);
    sanitize_generator_plain_fields(&mut generator);
    Ok(Json(GeneratorAdvanceResponse { completed_entry, completed_title_plain, generator }))
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use axum::{
        Router,
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::{Value, json};
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::ApiRoutes,
        config::Config,
        db::{ContentType, Db, MediaType, NewItem},
        ingest::OfflineFeedFetcher,
        media::MediaStore,
        service::{RocheService, create_device_token},
    };

    async fn send_api(
        app: &Router,
        method: &str,
        uri: &str,
        auth: &str,
        body: Option<&Value>,
    ) -> (StatusCode, Value) {
        let mut builder =
            Request::builder().method(method).uri(uri).header(header::AUTHORIZATION, auth);
        let req = match body {
            Some(payload) => {
                builder = builder.header(header::CONTENT_TYPE, "application/json");
                builder.body(Body::from(payload.to_string())).unwrap()
            }
            None => builder.body(Body::empty()).unwrap(),
        };
        let resp = app.clone().oneshot(req).await.unwrap();
        let status = resp.status();
        let bytes = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
        let parsed = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
        (status, parsed)
    }

    async fn setup_catalog_test_app() -> (tempfile::TempDir, Db, MediaStore, Router, String) {
        let tmp_dir = tempfile::tempdir().unwrap();
        let mut config = Config::default();
        config.storage.media_dir = tmp_dir.path().to_path_buf();
        let media_store = MediaStore::new(&config.storage.media_dir);
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "catalog-thumb-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let service = RocheService::new(db.clone(), OfflineFeedFetcher, config);
        let app = ApiRoutes::router_with_service(service);
        (tmp_dir, db, media_store, app, auth)
    }

    #[tokio::test]
    async fn patch_entry_thumbnail_edit_and_clear_purges_stale_local_thumbnail_media() {
        let (tmp_dir, db, media_store, app, auth) = setup_catalog_test_app().await;
        let item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Video Talk",
                url: &Url::parse("https://example.com/talk-1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        let thumb_path = "thumbnails/talk-1.jpg";
        let video_path = "downloads/talk-1.mp4";
        let thumb_size = media_store.write_bytes(thumb_path, b"fake-jpeg").await.unwrap();
        let video_size = media_store.write_bytes(video_path, b"fake-mp4").await.unwrap();
        let thumb_media = db
            .media()
            .create(&item.id, MediaType::Thumbnail, thumb_path, Some(thumb_size), None)
            .await
            .unwrap();
        let video_media = db
            .media()
            .create(&item.id, MediaType::Video, video_path, Some(video_size), Some(90))
            .await
            .unwrap();

        let patch_uri = format!("/api/v1/catalog/entries/{}", item.id);
        let item_uri = format!("/api/v1/items/{}", item.id);

        // 1. Editing unrelated title preserves local thumbnail_media_id and file on disk.
        let (st1, _) =
            send_api(&app, "PATCH", &patch_uri, &auth, Some(&json!({ "title": "Renamed Talk" })))
                .await;
        assert_eq!(st1, StatusCode::OK);
        let (_, after_title) = send_api(&app, "GET", &item_uri, &auth, None).await;
        assert_eq!(after_title["thumbnail_media_id"], thumb_media.id);
        assert!(tmp_dir.path().join(thumb_path).exists());

        // 2. Editing thumbnail_url purges stale thumbnail media & file while keeping video media.
        let (st2, _) = send_api(
            &app,
            "PATCH",
            &patch_uri,
            &auth,
            Some(&json!({ "thumbnail_url": "https://cdn.example.com/custom-cover.webp" })),
        )
        .await;
        assert_eq!(st2, StatusCode::OK);
        let (_, after_edit) = send_api(&app, "GET", &item_uri, &auth, None).await;
        assert!(after_edit["thumbnail_media_id"].is_null());
        assert_eq!(after_edit["thumbnail_url"], "https://cdn.example.com/custom-cover.webp");
        assert!(!tmp_dir.path().join(thumb_path).exists());
        assert!(tmp_dir.path().join(video_path).exists());
        let remaining_media = db.media().list_for_item(&item.id).await.unwrap();
        assert_eq!(remaining_media.len(), 1);
        assert_eq!(remaining_media[0].id, video_media.id);

        // 3. Clearing thumbnail_url (null) also purges a local thumbnail media row & file.
        let thumb_path2 = "thumbnails/talk-1-v2.jpg";
        let thumb_size2 = media_store.write_bytes(thumb_path2, b"fake-jpeg-2").await.unwrap();
        let _ = db
            .media()
            .create(&item.id, MediaType::Thumbnail, thumb_path2, Some(thumb_size2), None)
            .await
            .unwrap();
        let (st3, _) =
            send_api(&app, "PATCH", &patch_uri, &auth, Some(&json!({ "thumbnail_url": null })))
                .await;
        assert_eq!(st3, StatusCode::OK);
        let (_, after_clear) = send_api(&app, "GET", &item_uri, &auth, None).await;
        assert!(after_clear["thumbnail_media_id"].is_null());
        assert!(after_clear["thumbnail_url"].is_null());
        assert!(!tmp_dir.path().join(thumb_path2).exists());
    }

    #[tokio::test]
    async fn patch_entry_thumbnail_clear_preserves_shared_local_file_referenced_by_other_entry() {
        let (tmp_dir, db, media_store, app, auth) = setup_catalog_test_app().await;

        let item_a = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Item A",
                url: &Url::parse("https://example.com/shared-a").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let item_b = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Item B",
                url: &Url::parse("https://example.com/shared-b").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let shared_path = "thumbnails/shared.jpg";
        let shared_size = media_store.write_bytes(shared_path, b"shared-img").await.unwrap();
        let _ = db
            .media()
            .create(&item_a.id, MediaType::Thumbnail, shared_path, Some(shared_size), None)
            .await
            .unwrap();
        let media_b = db
            .media()
            .create(&item_b.id, MediaType::Thumbnail, shared_path, Some(shared_size), None)
            .await
            .unwrap();

        // Clearing item A's thumbnail removes item A's row even though entries.thumbnail_url was
        // already NULL, while keeping the shared file on disk for item B!
        let (st, _) = send_api(
            &app,
            "PATCH",
            &format!("/api/v1/catalog/entries/{}", item_a.id),
            &auth,
            Some(&json!({ "thumbnail_url": null })),
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        let (_, view_a) =
            send_api(&app, "GET", &format!("/api/v1/items/{}", item_a.id), &auth, None).await;
        let (_, view_b) =
            send_api(&app, "GET", &format!("/api/v1/items/{}", item_b.id), &auth, None).await;
        assert!(view_a["thumbnail_media_id"].is_null());
        assert_eq!(view_b["thumbnail_media_id"], media_b.id);
        assert!(tmp_dir.path().join(shared_path).exists());
    }
}
