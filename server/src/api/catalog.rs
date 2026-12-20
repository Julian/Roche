use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use chrono::{DateTime, Utc};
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

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct LogConsumptionRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    entry_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    entry: Option<UpsertEntryInput>,
    status: ConsumptionStatus,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    notes: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    ts: Option<DateTime<Utc>>,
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
    drawn_at: Option<DateTime<Utc>>,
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
    ts: Option<DateTime<Utc>>,
}

pub(super) async fn catalog_lists_create(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<CreateCollectionRequest>,
) -> Result<(StatusCode, Json<CollectionSummary>), ApiError> {
    let mut created = service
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
    service.catalog().add_collection_entry(&slug_or_id, &req.entry_id, req.position).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_list_remove_entry(
    State(service): State<Arc<RocheService>>,
    ProblemPath((slug_or_id, entry_id)): ProblemPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    if !service.catalog().remove_collection_entry(&slug_or_id, &entry_id).await? {
        return Err(ApiError::not_found("Entry is not in the specified collection"));
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_entries_upsert(
    State(service): State<Arc<RocheService>>,
    ProblemJson(input): ProblemJson<UpsertEntryInput>,
) -> Result<(StatusCode, Json<UpsertEntryResponse>), ApiError> {
    let mut entry = service.catalog().upsert_entry(&input).await?;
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
        .catalog()
        .update_consumption_log(&id, req.status, req.notes.as_deref(), req.ts)
        .await?;
    Ok(Json(updated))
}

pub(super) async fn catalog_diary_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    if !service.catalog().delete_consumption_log(&id).await? {
        return Err(ApiError::not_found(format!("Consumption log '{id}' not found")));
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn catalog_log_create(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<LogConsumptionRequest>,
) -> Result<(StatusCode, Json<ConsumptionLogView>), ApiError> {
    let logged = service
        .catalog()
        .log_entry_resolved_or_upsert(
            req.entry_id.as_deref(),
            req.entry.as_ref(),
            req.status,
            req.notes.as_deref(),
            req.ts,
        )
        .await?;
    Ok((StatusCode::CREATED, Json(logged)))
}

pub(super) async fn catalog_want_remove(
    State(service): State<Arc<RocheService>>,
    ProblemPath((queue, entry_id_or_query)): ProblemPath<(String, String)>,
) -> Result<Json<CatalogEntry>, ApiError> {
    let removed = service.catalog().unwant_entry(&queue, &entry_id_or_query).await?;
    Ok(Json(removed))
}

pub(super) async fn catalog_list_generator_patch(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug_or_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<GeneratorUpdateRequest>,
) -> Result<Json<CollectionGeneratorState>, ApiError> {
    let mut state = service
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
    let (mut completed_entry, mut generator) =
        service.catalog().finish_active_generator_entry(&slug_or_id, req.notes.as_deref()).await?;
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
    let (mut completed_entry, mut generator) =
        service.catalog().abandon_active_generator_entry(&slug_or_id, req.notes.as_deref()).await?;
    let completed_title_plain = strip_inline_math_delimiters(&completed_entry.title);
    sanitize_catalog_creators(&mut completed_entry);
    sanitize_generator_plain_fields(&mut generator);
    Ok(Json(GeneratorAdvanceResponse { completed_entry, completed_title_plain, generator }))
}
