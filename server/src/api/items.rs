use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use roche_core::{
    crdt::EpubReadingPosition, found_in::FoundInSource, math::strip_inline_math_delimiters,
};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
    views::{
        ReaderFoundInLink, resolve_found_in_links_for_entry, sanitize_item_detail_for_web,
        sanitize_opt_plain,
    },
};
use crate::{
    db::Media,
    domain::{ArchiveBatchOptions, ContentType, EntryKind, ItemStatus, ProgressSource},
    service::{ItemDetail, RocheService, SaveItemOutcome},
};

#[derive(Debug, Default, Deserialize)]
pub(super) struct ItemLookupQuery {
    #[serde(default)]
    url: String,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_excessive_bools)]
pub(super) struct ItemLookupResponse {
    found: bool,
    queueable: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    canonical_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    entry_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    feed_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    entry_kind: Option<EntryKind>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    content_type: Option<ContentType>,
    in_queue: bool,
    is_finished: bool,
    is_dismissed: bool,
    in_inbox: bool,
    is_starred: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    found_in: Vec<FoundInSource>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct SaveItemRequest {
    url: Url,
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    tags: Vec<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    found_in: Option<FoundInSource>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AttachFoundInRequest {
    found_in: FoundInSource,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    add_to_queue: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AttachFoundInResponse {
    detail: ItemDetail,
    in_queue: bool,
    found_in: Vec<ReaderFoundInLink>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UndoInlineQueueRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    was_newly_inserted: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UndoInlineQueueResponse {
    deleted_entry: bool,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ArchiveBatchRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    item_ids: Vec<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    feed_id: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    all_unread: bool,
    #[cfg_attr(test, ts(optional = nullable))]
    older_than_days: Option<u32>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    dry_run: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct ArchiveBatchResponse {
    archived_count: u64,
    archived_ids: Vec<String>,
    protected_count: u64,
    remaining_count: u64,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct RestoreBatchRequest {
    #[serde(default)]
    item_ids: Vec<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct RestoreBatchResponse {
    restored_count: u64,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UpdateItemRequest {
    #[cfg_attr(test, ts(optional = nullable))]
    status: Option<ItemStatus>,
    #[cfg_attr(test, ts(optional = nullable))]
    is_favorite: Option<bool>,
    #[cfg_attr(test, ts(optional = nullable))]
    read_progress: Option<f64>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    progress_source: Option<ProgressSource>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    epub_position: Option<EpubReadingPosition>,
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct AddItemTagRequest {
    #[cfg_attr(test, ts(optional = nullable))]
    tag_id: Option<String>,
    #[cfg_attr(test, ts(optional = nullable))]
    name: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct SaveItemResponse {
    #[serde(flatten)]
    pub(super) detail: ItemDetail,
    pub(super) title_plain: String,
    #[serde(default)]
    pub(super) was_newly_inserted: bool,
}

#[derive(Debug, Serialize)]
pub(super) struct ItemMediaListResponse {
    media: Vec<Media>,
}

pub(super) async fn items_lookup(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<ItemLookupQuery>,
) -> Result<Json<ItemLookupResponse>, ApiError> {
    let lookup = service.items().lookup_by_url(&q.url).await?;
    let resp = match lookup.matched {
        Some(mut m) => {
            sanitize_opt_plain(&mut m.feed_title);
            for src in &mut m.found_in {
                src.title = strip_inline_math_delimiters(&src.title);
                sanitize_opt_plain(&mut src.source_name);
            }
            ItemLookupResponse {
                found: true,
                queueable: lookup.queueable,
                canonical_url: lookup.canonical_url,
                entry_id: Some(m.entry_id),
                title: Some(strip_inline_math_delimiters(&m.title)),
                feed_title: m.feed_title,
                entry_kind: Some(m.entry_kind),
                content_type: Some(m.content_type),
                in_queue: m.in_queue,
                is_finished: m.is_finished,
                is_dismissed: m.is_dismissed,
                in_inbox: m.in_inbox,
                is_starred: m.is_starred,
                found_in: m.found_in,
            }
        }
        None => ItemLookupResponse {
            found: false,
            queueable: lookup.queueable,
            canonical_url: lookup.canonical_url,
            entry_id: None,
            title: None,
            feed_title: None,
            entry_kind: None,
            content_type: None,
            in_queue: false,
            is_finished: false,
            is_dismissed: false,
            in_inbox: false,
            is_starred: false,
            found_in: Vec::new(),
        },
    };
    Ok(Json(resp))
}

pub(super) async fn items_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().get(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_save(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<SaveItemRequest>,
) -> Result<(StatusCode, Json<SaveItemResponse>), ApiError> {
    let SaveItemOutcome { mut detail, was_newly_inserted } = service
        .items()
        .save(&req.url, req.title.as_deref(), &req.tags, req.found_in.as_ref())
        .await?;
    let title_plain = strip_inline_math_delimiters(&detail.item.title);
    sanitize_item_detail_for_web(&mut detail);
    Ok((StatusCode::CREATED, Json(SaveItemResponse { detail, title_plain, was_newly_inserted })))
}

pub(super) async fn items_undo_queue(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<UndoInlineQueueRequest>,
) -> Result<Json<UndoInlineQueueResponse>, ApiError> {
    let outcome = service.items().undo_inline_queue(&id, req.was_newly_inserted).await?;
    Ok(Json(UndoInlineQueueResponse { deleted_entry: outcome.deleted_entry }))
}

pub(super) async fn items_attach_found_in(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<AttachFoundInRequest>,
) -> Result<Json<AttachFoundInResponse>, ApiError> {
    let (mut detail, in_queue, raw_found_in) =
        service.items().attach_found_in(&id, &req.found_in, req.add_to_queue).await?;
    let found_in = resolve_found_in_links_for_entry(&service, &detail.item.id, &raw_found_in).await;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(AttachFoundInResponse { detail, in_queue, found_in }))
}

pub(super) async fn items_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<UpdateItemRequest>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service
        .items()
        .update_with_source_and_epub_position(
            &id,
            req.status,
            req.is_favorite,
            req.read_progress,
            req.progress_source,
            req.epub_position.as_ref(),
        )
        .await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_dismiss(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().dismiss(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_archive_batch(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<ArchiveBatchRequest>,
) -> Result<Json<ArchiveBatchResponse>, ApiError> {
    let outcome = service
        .items()
        .archive_batch(
            &req.item_ids,
            req.feed_id.as_deref(),
            req.all_unread,
            ArchiveBatchOptions { older_than_days: req.older_than_days, dry_run: req.dry_run },
        )
        .await?;
    Ok(Json(ArchiveBatchResponse {
        archived_count: outcome.archived_count,
        archived_ids: outcome.archived_ids,
        protected_count: outcome.protected_count,
        remaining_count: outcome.remaining_count,
    }))
}

pub(super) async fn items_restore_batch(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<RestoreBatchRequest>,
) -> Result<Json<RestoreBatchResponse>, ApiError> {
    let restored_count = service.items().restore_batch(&req.item_ids).await?;
    Ok(Json(RestoreBatchResponse { restored_count }))
}

pub(super) async fn items_unarchive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail = service.items().unarchive(&id).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_add_tag(
    State(service): State<Arc<RocheService>>,
    ProblemPath(item_id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<AddItemTagRequest>,
) -> Result<Json<ItemDetail>, ApiError> {
    let mut detail =
        service.items().add_tag(&item_id, req.tag_id.as_deref(), req.name.as_deref()).await?;
    sanitize_item_detail_for_web(&mut detail);
    Ok(Json(detail))
}

pub(super) async fn items_remove_tag(
    State(service): State<Arc<RocheService>>,
    ProblemPath((item_id, tag_id)): ProblemPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    service.items().remove_tag(&item_id, &tag_id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn items_media_list(
    State(service): State<Arc<RocheService>>,
    ProblemPath(item_id): ProblemPath<String>,
) -> Result<Json<ItemMediaListResponse>, ApiError> {
    let media = service.items().list_media(&item_id).await?;
    Ok(Json(ItemMediaListResponse { media }))
}
