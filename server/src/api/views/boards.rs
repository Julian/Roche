use std::sync::Arc;

use axum::{Json, extract::State};
use roche_core::math::render_inline_math_html;
use serde::{Deserialize, Serialize};
use url::Url;

use super::{render_reader_content_html, resolve_entry_reader_rank_info};
use crate::{
    api::error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath},
    content::{estimate_html_reading_minutes, render_summary_paragraphs_html},
    db::{BoardItemState, BoardPromoteAction, Tag},
    domain::EntryKind,
    service::{BoardDismissOutcome, BoardPromoteResult, BoardReaderView, RocheService},
};

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardReaderRichPayload {
    view: BoardReaderView,
    title_html: String,
    content_html: Option<String>,
    fallback_summary_html: Option<String>,
    reading_minutes: Option<usize>,
    tags: Vec<Tag>,
    can_rank: bool,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn board_reader_view_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
) -> Result<Json<BoardReaderRichPayload>, ApiError> {
    let mut view = service.boards().open_reader(&board_id, &external_id).await?;

    let default_can_rank = EntryKind::Article.default_list_slug().is_some();
    let (tags, rank_slug, can_rank) = if let Some(ref linked) = view.linked_entry {
        let items = service.items();
        let (detail_tags_res, rank_info) = tokio::join!(
            items.get(&linked.id),
            resolve_entry_reader_rank_info(&service, &linked.id, default_can_rank),
        );
        let detail_tags = detail_tags_res.ok().map_or_default(|d| d.tags);
        (detail_tags, rank_info.rank_slug, rank_info.can_rank)
    } else {
        (Vec::new(), None, default_can_rank)
    };

    let raw_html = view.content_html.take().filter(|s| !s.trim().is_empty());
    let content_html = render_reader_content_html(
        raw_html,
        Url::parse(&view.item.url).ok(),
        view.item.title.clone(),
        "Board reader HTML render failed",
    )
    .await?;

    let reading_minutes = content_html.as_deref().and_then(estimate_html_reading_minutes);
    let title_html = render_inline_math_html(&view.item.title);
    let fallback_summary_html = view
        .extracted_summary
        .as_deref()
        .or(view.item.summary.as_deref())
        .and_then(render_summary_paragraphs_html);

    Ok(Json(BoardReaderRichPayload {
        view,
        title_html,
        content_html,
        fallback_summary_html,
        reading_minutes,
        tags,
        can_rank,
        rank_slug,
    }))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardDismissViewRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    backfill_offset: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    url: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardUndismissViewRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    url: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardDismissViewResponse {
    outcome: BoardDismissOutcome,
    visible_count: i64,
    dismissed_count: i64,
}

pub(in crate::api) async fn board_dismiss_view_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
    OptionalProblemJson(req): OptionalProblemJson<BoardDismissViewRequest>,
) -> Result<Json<BoardDismissViewResponse>, ApiError> {
    let outcome = service
        .boards()
        .dismiss(&board_id, &external_id, req.backfill_offset, req.url.as_deref())
        .await?;
    let board = service.boards().get(&board_id).await?;
    Ok(Json(BoardDismissViewResponse {
        outcome,
        visible_count: board.visible_count.max(0),
        dismissed_count: (board.item_count - board.visible_count).max(0),
    }))
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardUndismissViewResponse {
    state: BoardItemState,
    visible_count: i64,
    dismissed_count: i64,
}

pub(in crate::api) async fn board_undismiss_view_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
    OptionalProblemJson(req): OptionalProblemJson<BoardUndismissViewRequest>,
) -> Result<Json<BoardUndismissViewResponse>, ApiError> {
    let state = service.boards().undismiss(&board_id, &external_id, req.url.as_deref()).await?;
    let board = service.boards().get(&board_id).await?;
    Ok(Json(BoardUndismissViewResponse {
        state,
        visible_count: board.visible_count.max(0),
        dismissed_count: (board.item_count - board.visible_count).max(0),
    }))
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardPromoteViewResponse {
    result: BoardPromoteResult,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn board_promote_view_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
    ProblemJson(action): ProblemJson<BoardPromoteAction>,
) -> Result<Json<BoardPromoteViewResponse>, ApiError> {
    let is_finish = matches!(action, BoardPromoteAction::Finish { .. });
    let result = service.boards().promote(&board_id, &external_id, action).await?;
    let rank_slug = if is_finish
        && let Ok(Some(ed)) = service.db().catalog().get_entry_detail(&result.entry_id).await
    {
        service.catalog().rank_target_after_consumption(&ed.entry).await.ok().flatten()
    } else {
        None
    };
    Ok(Json(BoardPromoteViewResponse { result, rank_slug }))
}
