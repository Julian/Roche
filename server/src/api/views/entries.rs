use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use roche_core::math::render_inline_math_html;
use serde::{Deserialize, Serialize};

use super::{
    links::{
        WebExternalLink, collect_web_external_links, extract_entry_tags,
        load_artist_id_by_lower_name,
    },
    render_title_html_map,
};
use crate::{
    api::error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
    content::render_summary_paragraphs_html,
    db::{CollectionSummary, ConsumptionLogView, EntryDetailView},
    domain::{CollectionRole, ConsumptionStatus, EntryKind},
    service::{
        AppError, EntryListAppearance, EntryQueueToggleOutcome, RocheService,
        enrich::{
            AlbumTrack, DiscographyAlbum, EnrichService, extract_album_tracks,
            extract_artist_discography, infer_album_release_type, normalize_album_match_key,
        },
    },
};

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct EntryDetailRichQuery {
    #[serde(default)]
    merge_preview: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryParentListLink {
    id: String,
    slug: String,
    title: String,
    has_generator: bool,
    is_editable_manual: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryDetailRichPayload {
    detail: EntryDetailView,
    needs_enrich: bool,
    can_refresh: bool,
    appearances: Vec<EntryListAppearance>,
    #[cfg_attr(test, ts(type = "Record<string, TierLetter>"))]
    child_tiers: HashMap<String, char>,
    child_release_types: HashMap<String, String>,
    artist_subtitle: Option<String>,
    has_reader_item: bool,
    artist_links: HashMap<String, String>,
    external_links: Vec<WebExternalLink>,
    tags: Vec<String>,
    tracks: Vec<AlbumTrack>,
    external_discography: Vec<DiscographyAlbum>,
    want_queue_slug: Option<String>,
    parent_lists: Vec<EntryParentListLink>,
    available_manual_lists: Vec<CollectionSummary>,
    title_html: String,
    summary_html: Option<String>,
    child_title_html: HashMap<String, String>,
    merge_preview: Option<EntryDetailView>,
    merge_preview_error: Option<String>,
}

#[allow(clippy::too_many_lines)]
pub(in crate::api) async fn entry_detail_rich_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<EntryDetailRichQuery>,
) -> Result<Json<EntryDetailRichPayload>, ApiError> {
    let mut detail = service
        .db()
        .catalog()
        .get_entry_detail(&id)
        .await?
        .ok_or_else(|| ApiError::not_found(format!("Entry '{id}' not found")))?;

    let needs_enrich = service.enrich().needs_enrichment(&detail);
    let can_refresh = EnrichService::can_manual_refresh(&detail);

    // Artist pages load a bounded sample of Song children internally for Spotify artist-URI
    // discovery; exclude songs from the UI payload so they never pollute tracks or discography.
    if detail.entry.kind == EntryKind::Artist {
        detail.children.retain(|c| c.kind != EntryKind::Song);
    }

    let mut relevant_creators: Vec<String> = detail.entry.creators.clone();
    relevant_creators.extend(detail.children.iter().flat_map(|c| c.creators.iter().cloned()));
    relevant_creators.extend(detail.parents.iter().flat_map(|p| p.creators.iter().cloned()));

    let catalog = service.catalog();
    let repo = catalog.repo();
    let items = service.items();
    let (artist_links, appearances, collections_res, reader_ids_res, child_tiers) = tokio::join!(
        load_artist_id_by_lower_name(&service, &relevant_creators),
        catalog.load_entry_ranked_appearances(&detail),
        repo.list_collections(true, false),
        items.reader_openable_ids(std::slice::from_ref(&detail.entry.id)),
        catalog.load_tiers_for_entries(&detail.children),
    );
    let all_lists = collections_res.unwrap_or_default();
    let list_by_id: HashMap<&str, &CollectionSummary> =
        all_lists.iter().map(|c| (c.id.as_str(), c)).collect();

    let want_queue_slug =
        detail.parents.iter().filter(|p| p.kind == EntryKind::Collection).find_map(|p| {
            let col = list_by_id.get(p.id.as_str())?;
            (col.role == CollectionRole::Want)
                .then(|| col.slug.clone().unwrap_or_else(|| col.id.clone()))
        });

    let parent_lists: Vec<EntryParentListLink> = detail
        .parents
        .iter()
        .filter(|p| p.kind == EntryKind::Collection)
        .filter_map(|p| {
            let col = list_by_id.get(p.id.as_str())?;
            if !matches!(col.role, CollectionRole::List | CollectionRole::System) {
                return None;
            }
            Some(EntryParentListLink {
                id: col.id.clone(),
                slug: col.slug.clone().unwrap_or_else(|| col.id.clone()),
                title: col.title.clone(),
                has_generator: col.has_generator,
                is_editable_manual: col.is_manual()
                    && !col.has_generator
                    && col.role == CollectionRole::List,
            })
        })
        .collect();
    let joined_list_ids: HashSet<&str> = parent_lists.iter().map(|p| p.id.as_str()).collect();
    let available_manual_lists: Vec<CollectionSummary> = all_lists
        .into_iter()
        .filter(|c| {
            c.is_manual()
                && !c.has_generator
                && c.role == CollectionRole::List
                && !joined_list_ids.contains(c.id.as_str())
        })
        .collect();

    let (merge_preview, merge_preview_error) = if let Some(raw_target) =
        q.merge_preview.as_deref().map(str::trim).filter(|s| !s.is_empty())
    {
        match repo.resolve_entry(raw_target, None, None).await {
            Ok(target) if target.id == detail.entry.id => {
                (None, Some("Cannot merge an entry into itself.".to_owned()))
            }
            Ok(target) => match repo.get_entry_detail(&target.id).await {
                Ok(Some(td)) => (Some(td), None),
                _ => (None, Some(format!("Could not load canonical target '{}'.", target.title))),
            },
            Err(err) => {
                let app_err = AppError::from(err);
                let safe_err = match &app_err {
                    AppError::NotFound(m) | AppError::BadRequest(m) => {
                        format!("Could not find target '{raw_target}': {m}")
                    }
                    AppError::AmbiguousLookup { detail, .. } => detail.clone(),
                    _ => {
                        tracing::error!(error = %app_err, target = %raw_target, "merge preview lookup failed");
                        "Unable to resolve merge target right now.".to_owned()
                    }
                };
                (None, Some(safe_err))
            }
        }
    } else {
        (None, None)
    };

    let has_reader_item = reader_ids_res.is_ok_and(|ids| ids.contains(&detail.entry.id));
    let tracks =
        if detail.entry.kind == EntryKind::Album { extract_album_tracks(&detail) } else { vec![] };
    let external_links = collect_web_external_links(&detail.entry, None);
    let tags = extract_entry_tags(&detail.entry);

    let artist_subtitle = if detail.entry.kind == EntryKind::Artist {
        detail
            .entry
            .metadata
            .get("subtitle")
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
    } else {
        None
    };

    let child_release_types: HashMap<String, String> = if detail.entry.kind == EntryKind::Artist {
        detail.children.iter().map(|c| (c.id.clone(), infer_album_release_type(c))).collect()
    } else {
        HashMap::new()
    };

    // Filter external iTunes discography against already-owned Album children using
    // Apple Music ID first, then folded (title_key, release_type) so a Single, Book, or
    // title-track Song never suppresses a Studio Album (and vice versa).
    let owned_apple_ids: HashSet<String> = detail
        .children
        .iter()
        .filter(|c| c.kind == EntryKind::Album)
        .filter_map(|c| c.identifier("apple_music").map(|s| s.trim().to_owned()))
        .filter(|s| !s.is_empty())
        .collect();
    let owned_typed_keys: HashSet<(String, String)> = detail
        .children
        .iter()
        .filter(|c| c.kind == EntryKind::Album)
        .filter_map(|c| {
            let key = normalize_album_match_key(&c.title);
            (!key.is_empty()).then(|| (key, infer_album_release_type(c)))
        })
        .collect();
    let external_discography: Vec<DiscographyAlbum> = if detail.entry.kind == EntryKind::Artist {
        extract_artist_discography(&detail.entry)
            .into_iter()
            .filter(|a| {
                let id_match =
                    a.apple_music_id.as_deref().is_some_and(|am| owned_apple_ids.contains(am));
                let title_key = normalize_album_match_key(&a.title);
                let typed_match = owned_typed_keys.contains(&(title_key, a.release_type.clone()));
                !id_match && !typed_match
            })
            .collect()
    } else {
        Vec::new()
    };

    let title_html = render_inline_math_html(&detail.entry.title);
    let summary_html = detail.entry.summary.as_deref().and_then(render_summary_paragraphs_html);
    let child_title_html =
        render_title_html_map(detail.children.iter().map(|c| (c.id.as_str(), c.title.as_str())));

    Ok(Json(EntryDetailRichPayload {
        detail,
        needs_enrich,
        can_refresh,
        appearances,
        child_tiers,
        child_release_types,
        artist_subtitle,
        has_reader_item,
        artist_links,
        external_links,
        tags,
        tracks,
        external_discography,
        want_queue_slug,
        parent_lists,
        available_manual_lists,
        title_html,
        summary_html,
        child_title_html,
        merge_preview,
        merge_preview_error,
    }))
}

pub(in crate::api) async fn entry_refresh_metadata_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<EntryDetailView>, ApiError> {
    let updated = service.enrich().refresh_entry_metadata_now(&id).await?;
    Ok(Json(updated))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryQueueToggleRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    queue: Option<String>,
}

pub(in crate::api) async fn entry_queue_toggle_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<EntryQueueToggleRequest>,
) -> Result<Json<EntryQueueToggleOutcome>, ApiError> {
    let outcome = service.catalog().toggle_entry_want_queue(&id, req.queue.as_deref()).await?;
    Ok(Json(outcome))
}

fn deserialize_consumption_status<'de, D>(deserializer: D) -> Result<ConsumptionStatus, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let raw = String::deserialize(deserializer)?;
    raw.parse::<ConsumptionStatus>().map_err(serde::de::Error::custom)
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryLogRequest {
    #[serde(deserialize_with = "deserialize_consumption_status")]
    status: ConsumptionStatus,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    notes: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    rank_after: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryLogResponse {
    logged: ConsumptionLogView,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn entry_log_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<EntryLogRequest>,
) -> Result<Json<EntryLogResponse>, ApiError> {
    let (logged, rank_slug) = service
        .log_entry_and_resolve_rank_target(&id, req.status, req.notes.as_deref(), req.rank_after)
        .await?;
    Ok(Json(EntryLogResponse { logged, rank_slug }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn entry_log_request_accepts_consumption_status_aliases_and_rejects_invalid() {
        let finished: EntryLogRequest =
            serde_json::from_str(r#"{"status":" Finished "}"#).expect("finished alias");
        assert_eq!(finished.status, ConsumptionStatus::Consumed);

        let skipped: EntryLogRequest =
            serde_json::from_str(r#"{"status":"SKIPPED"}"#).expect("skipped alias");
        assert_eq!(skipped.status, ConsumptionStatus::Abandoned);

        let err = serde_json::from_str::<EntryLogRequest>(r#"{"status":"paused"}"#)
            .expect_err("invalid status should fail");
        assert!(err.to_string().contains("Unknown consumption status 'paused'"));
    }
}
