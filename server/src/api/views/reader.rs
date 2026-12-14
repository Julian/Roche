use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use roche_core::{identity::canonicalize_sync_url, math::render_inline_math_html};
use serde::{Deserialize, Serialize};

use super::{render_reader_content_html, resolve_entry_reader_rank_info};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemPath, ProblemQuery},
        http_media,
    },
    content::{estimate_html_reading_minutes, render_summary_paragraphs_html},
    db::{Feed, Item, LiveBoardDiscussion},
    domain::{ContentType, EntryKind, EntryTriageState, MediaType},
    feeds::{
        PodcastChapter, extract_podcast_metadata_from_value, parse_chapters_from_episode_notes,
    },
    service::{ItemDetail, RocheService},
    web::links::sanitize_non_local_href,
};

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct ItemReaderQuery {
    #[serde(default)]
    view: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderDiscussionLink {
    label: String,
    url: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(rename_all = "lowercase")]
pub(in crate::api) enum PdfMode {
    Extracted,
    Pdf,
    Split,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ItemReaderPayload {
    detail: ItemDetail,
    feed: Option<Feed>,
    title_html: String,
    summary_html: Option<String>,
    content_html: Option<String>,
    reading_minutes: Option<usize>,
    triage_state: EntryTriageState,
    is_consumed: bool,
    can_rank: bool,
    rank_slug: Option<String>,
    entry_release_year: Option<i32>,
    entry_arxiv_id: Option<String>,
    pdf_media_id: Option<String>,
    video_media_id: Option<String>,
    audio_media_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    video_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable, type = "ItemMetadata | null"))]
    metadata: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    chapters: Vec<PodcastChapter>,
    pdf_mode: Option<PdfMode>,
    pdf_unextracted: bool,
    discussions: Vec<ReaderDiscussionLink>,
}

fn format_live_board_discussion_label(disc: &LiveBoardDiscussion) -> String {
    let base = disc.adapter_type.display_label();
    match disc.comment_count {
        Some(1) => format!("{base} (1 comment)"),
        Some(n) if n > 1 => format!("{base} ({n} comments)"),
        _ => base.to_owned(),
    }
}

fn merge_item_discussions(
    item: &Item,
    live_discussions: &[LiveBoardDiscussion],
) -> Vec<ReaderDiscussionLink> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for disc in live_discussions {
        let Some(safe_href) = sanitize_non_local_href(&disc.discussion_url) else {
            continue;
        };
        if !seen.insert(canonicalize_sync_url(safe_href)) {
            continue;
        }
        out.push(ReaderDiscussionLink {
            label: format_live_board_discussion_label(disc),
            url: safe_href.to_owned(),
        });
    }
    for disc in &item.discussions {
        let Some(safe_href) = sanitize_non_local_href(&disc.url) else {
            continue;
        };
        if !seen.insert(canonicalize_sync_url(safe_href)) {
            continue;
        }
        let label = disc.label.as_deref().map(str::trim).filter(|s| !s.is_empty()).map_or_else(
            || {
                let src = disc.source.trim();
                if src.is_empty() {
                    "Discussion".to_owned()
                } else {
                    roche_core::external_links::external_identifier_label(src).to_owned()
                }
            },
            ToOwned::to_owned,
        );
        out.push(ReaderDiscussionLink { label, url: safe_href.to_owned() });
    }
    out
}

#[allow(clippy::too_many_lines)]
async fn build_item_reader_payload(
    service: &Arc<RocheService>,
    id: &str,
    requested_view: Option<&str>,
) -> Result<ItemReaderPayload, ApiError> {
    let mut detail = service.items().get(id).await?;
    let feed = if let Some(ref fid) = detail.item.feed_id {
        service.feeds().get(fid).await.ok()
    } else {
        None
    };

    let rank_info = resolve_entry_reader_rank_info(service, id, false).await;

    let triage_state = if rank_info.is_consumed || detail.item.is_finished {
        EntryTriageState::Finished
    } else {
        detail.item.triage_state()
    };

    let pdf_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Pdf).map(|m| m.id.clone());
    let video_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Video).map(|m| m.id.clone());
    let audio_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Audio).map(|m| m.id.clone());
    let has_local_pdf = pdf_media_id.is_some();

    let mut raw_content_html =
        detail.item.content_html.as_deref().filter(|s| !s.trim().is_empty()).map(ToOwned::to_owned);
    let pdf_unextracted =
        raw_content_html.is_none() && has_local_pdf && requested_view == Some("pdf");
    if raw_content_html.is_none()
        && has_local_pdf
        && !pdf_unextracted
        && let Some(extracted) = service
            .enrich()
            .ensure_paper_reader_html(id, rank_info.arxiv_id.as_deref(), Some(&detail.item.title))
            .await
    {
        raw_content_html = Some(extracted);
    }

    let reading_minutes = raw_content_html
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| detail.item.content_html.as_deref().filter(|s| !s.trim().is_empty()))
        .or_else(|| detail.item.summary.as_deref().filter(|s| !s.trim().is_empty()))
        .and_then(estimate_html_reading_minutes);

    let content_html = render_reader_content_html(
        raw_content_html,
        Some(detail.item.url.clone()),
        detail.item.title.clone(),
        "Reader HTML render task failed",
    )
    .await?;

    // Strip pre-hardened raw HTML from the nested Item payload so clients only ever receive
    // sanitized+hardened prose HTML once via top-level `content_html`.
    let raw_item_content_html = detail.item.content_html.take();

    let pdf_mode = has_local_pdf.then(|| match requested_view {
        Some("pdf") => PdfMode::Pdf,
        Some("split") => PdfMode::Split,
        Some("extracted") => PdfMode::Extracted,
        _ => {
            if content_html.is_some() {
                PdfMode::Extracted
            } else {
                PdfMode::Pdf
            }
        }
    });

    let title_html = render_inline_math_html(&detail.item.title);
    let summary_html = detail.item.summary.as_deref().and_then(render_summary_paragraphs_html);
    let live_discussions = service
        .boards()
        .find_live_discussions_for_entry(id, Some(detail.item.url.as_str()))
        .await
        .unwrap_or_default();
    let discussions = merge_item_discussions(&detail.item, &live_discussions);

    let mut metadata = detail.metadata.clone();
    if let Some(ref mut meta) = metadata {
        roche_core::feeds::sanitize_entry_metadata_podcast_fields(meta);
    }
    let podcast_meta = extract_podcast_metadata_from_value(metadata.as_ref());
    let video_url = detail
        .item
        .video_url
        .as_deref()
        .and_then(|u| roche_core::url_guard::parse_public_url(u.trim()).ok())
        .map(String::from)
        .or(podcast_meta.video_url);
    let has_direct_video_url = video_url.as_deref().is_some_and(|raw| {
        !url::Url::parse(raw)
            .is_ok_and(|u| roche_core::media_urls::is_youtube_any_host(u.host_str()))
    });
    let has_audio_or_video = detail.item.audio_url.as_deref().is_some_and(|s| !s.trim().is_empty())
        || audio_media_id.is_some()
        || detail.item.content_type == ContentType::Audio
        || has_direct_video_url
        || video_media_id.is_some();
    let chapters = if !podcast_meta.chapters.is_empty() {
        podcast_meta.chapters
    } else if has_audio_or_video {
        [
            content_html.as_deref(),
            summary_html.as_deref(),
            raw_item_content_html.as_deref(),
            detail.item.summary.as_deref(),
        ]
        .into_iter()
        .flatten()
        .find_map(|notes| {
            let parsed = parse_chapters_from_episode_notes(notes);
            (!parsed.is_empty()).then_some(parsed)
        })
        .unwrap_or_default()
    } else {
        Vec::new()
    };

    Ok(ItemReaderPayload {
        detail,
        feed,
        title_html,
        summary_html,
        content_html,
        reading_minutes,
        triage_state,
        is_consumed: rank_info.is_consumed,
        can_rank: rank_info.can_rank,
        rank_slug: rank_info.rank_slug,
        entry_release_year: rank_info.release_year,
        entry_arxiv_id: rank_info.arxiv_id,
        pdf_media_id,
        video_media_id,
        audio_media_id,
        video_url,
        metadata,
        chapters,
        pdf_mode,
        pdf_unextracted,
        discussions,
    })
}

pub(in crate::api) async fn item_reader_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<ItemReaderQuery>,
) -> Result<Json<ItemReaderPayload>, ApiError> {
    let requested_view = q.view.as_deref().map(str::trim);
    Ok(Json(build_item_reader_payload(&service, &id, requested_view).await?))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct FetchFullContentRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    undo_auto_finish: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    requeue_non_feed: bool,
}

pub(in crate::api) async fn item_fetch_full_content_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<FetchFullContentRequest>,
) -> Result<Json<ItemReaderPayload>, ApiError> {
    service
        .items()
        .fetch_full_content_with_options(&id, req.undo_auto_finish, req.requeue_non_feed)
        .await?;
    Ok(Json(build_item_reader_payload(&service, &id, None).await?))
}

fn see_other_no_referrer(url: &str) -> Option<Response> {
    let val = header::HeaderValue::from_str(url).ok()?;
    let mut resp = StatusCode::SEE_OTHER.into_response();
    resp.headers_mut().insert(header::LOCATION, val);
    resp.headers_mut()
        .insert(header::REFERRER_POLICY, header::HeaderValue::from_static("no-referrer"));
    Some(resp)
}

pub(in crate::api) async fn item_audio_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let detail = service.items().get(&id).await?;
    if let Some(local_audio) = detail.media.iter().find(|m| m.media_type == MediaType::Audio)
        && let Ok(resp) = http_media::serve_media_stream(&service, &local_audio.id, &headers).await
    {
        return Ok(resp);
    }
    if let Some(ext_audio) = detail.item.audio_url.as_deref().and_then(sanitize_non_local_href)
        && let Some(resp) = see_other_no_referrer(ext_audio)
    {
        return Ok(resp);
    }
    if detail.item.entry_kind == EntryKind::PodcastEpisode {
        if let Some(local_video) = detail
            .media
            .iter()
            .find(|m| m.media_type == MediaType::Video && m.id.starts_with("enclosure:"))
            && let Ok(resp) =
                http_media::serve_media_stream(&service, &local_video.id, &headers).await
        {
            return Ok(resp);
        }
        if let Some(ext_video) = detail.item.video_url.as_deref().and_then(sanitize_non_local_href)
            && let Some(resp) = see_other_no_referrer(ext_video)
        {
            return Ok(resp);
        }
    }
    Err(ApiError::not_found("Audio stream not found for this item"))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct FinishItemRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    notes: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct FinishItemResponse {
    item: ItemDetail,
    has_feed: bool,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn item_finish_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<FinishItemRequest>,
) -> Result<Json<FinishItemResponse>, ApiError> {
    let finished = service.items().finish_reader_item(&id, req.notes.as_deref()).await?;
    let rank_slug = service
        .catalog()
        .rank_target_after_consumption(&finished.logged.entry)
        .await
        .ok()
        .flatten();
    let item = service.items().get(&id).await?;
    Ok(Json(FinishItemResponse { item, has_feed: finished.has_feed, rank_slug }))
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct UnfinishItemRequest {
    #[serde(default = "crate::util::default_true")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    requeue: bool,
}

impl Default for UnfinishItemRequest {
    fn default() -> Self {
        Self { requeue: true }
    }
}

pub(in crate::api) async fn item_unfinish_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<UnfinishItemRequest>,
) -> Result<Json<ItemDetail>, ApiError> {
    service.items().unfinish_reader_item_with_options(&id, req.requeue).await?;
    let item = service.items().get(&id).await?;
    Ok(Json(item))
}
