use std::sync::Arc;

use axum::{Json, extract::State};
use roche_core::{
    math::strip_inline_math_delimiters, media_urls::resolve_and_validate_thumbnail_url,
    url_guard::parse_public_url,
};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    hydrate_board_item_for_web, render_reader_content_html, resolve_board_item_favicon_candidates,
    resolve_entry_reader_rank_info,
};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath},
        http_auth::RequestSecurityContext,
    },
    content::{estimate_html_reading_minutes, render_summary_paragraphs_html},
    db::{BoardItemState, BoardItemView, BoardPromoteAction, Tag},
    domain::EntryKind,
    service::{BoardDismissOutcome, BoardPromoteResult, BoardReaderView, RocheService},
};

fn hydrate_board_item_plain_and_favicons(
    item: &mut Option<BoardItemView>,
    https_only: bool,
) -> (Option<String>, Option<Vec<String>>) {
    item.as_mut().map_or((None, None), |bi| {
        let plain = strip_inline_math_delimiters(&bi.title);
        let favs = resolve_board_item_favicon_candidates(bi, https_only);
        hydrate_board_item_for_web(bi, true);
        (Some(plain), Some(favs))
    })
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct BoardReaderRichPayload {
    view: BoardReaderView,
    board_title_plain: String,
    title_html: String,
    title_plain: String,
    favicon_candidates: Vec<String>,
    content_html: Option<String>,
    fallback_summary_html: Option<String>,
    reading_minutes: Option<usize>,
    tags: Vec<Tag>,
    can_rank: bool,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn board_reader_view_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
) -> Result<Json<BoardReaderRichPayload>, ApiError> {
    let mut view = service.boards().open_reader(&board_id, &external_id).await?;

    let default_can_rank = EntryKind::Article.default_list_slug().is_some();
    let (tags, rank_slug, can_rank) = if let Some(ref linked) = view.linked_entry {
        let tags_repo = service.db().tags();
        let (tags_res, rank_info) = tokio::join!(
            tags_repo.list_for_item(&linked.id),
            resolve_entry_reader_rank_info(&service, linked, default_can_rank),
        );
        (tags_res.unwrap_or_default(), rank_info.rank_slug, rank_info.can_rank)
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
    let board_title_plain = strip_inline_math_delimiters(&view.board.title);
    let title_plain = strip_inline_math_delimiters(&view.item.title);
    let favicon_candidates = resolve_board_item_favicon_candidates(&view.item, sec.forwarded_https);
    let fallback_summary_html = view
        .extracted_summary
        .as_deref()
        .or(view.item.summary.as_deref())
        .and_then(render_summary_paragraphs_html);
    hydrate_board_item_for_web(&mut view.item, false);
    if let Some(raw_thumb) = view.thumbnail_url.take() {
        let base = parse_public_url(&view.item.url).ok();
        view.thumbnail_url = resolve_and_validate_thumbnail_url(&raw_thumb, base.as_ref());
    }
    if view.thumbnail_url.is_none() {
        view.thumbnail_url.clone_from(&view.item.thumbnail_url);
    }
    let title_html = view.item.title_html.clone();

    Ok(Json(BoardReaderRichPayload {
        view,
        board_title_plain,
        title_html,
        title_plain,
        favicon_candidates,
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
    replacement_title_plain: Option<String>,
    replacement_favicon_candidates: Option<Vec<String>>,
    visible_count: i64,
    dismissed_count: i64,
}

pub(in crate::api) async fn board_dismiss_view_post(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
    OptionalProblemJson(req): OptionalProblemJson<BoardDismissViewRequest>,
) -> Result<Json<BoardDismissViewResponse>, ApiError> {
    let mut outcome = service
        .boards()
        .dismiss(&board_id, &external_id, req.backfill_offset, req.url.as_deref())
        .await?;
    let (replacement_title_plain, replacement_favicon_candidates) =
        hydrate_board_item_plain_and_favicons(&mut outcome.replacement_item, sec.forwarded_https);
    let board = service.boards().get(&board_id).await?;
    Ok(Json(BoardDismissViewResponse {
        outcome,
        replacement_title_plain,
        replacement_favicon_candidates,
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
    board_item_title_plain: Option<String>,
    board_item_favicon_candidates: Option<Vec<String>>,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn board_promote_view_post(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath((board_id, external_id)): ProblemPath<(String, String)>,
    ProblemJson(action): ProblemJson<BoardPromoteAction>,
) -> Result<Json<BoardPromoteViewResponse>, ApiError> {
    let is_finish = matches!(action, BoardPromoteAction::Finish { .. });
    let mut result = service.boards().promote(&board_id, &external_id, action).await?;
    let (board_item_title_plain, board_item_favicon_candidates) =
        hydrate_board_item_plain_and_favicons(&mut result.board_item, sec.forwarded_https);
    let rank_slug = if is_finish {
        service
            .catalog()
            .rank_target_for_kind_after_consumption(result.item.entry_kind)
            .await
            .ok()
            .flatten()
    } else {
        None
    };
    Ok(Json(BoardPromoteViewResponse {
        result,
        board_item_title_plain,
        board_item_favicon_candidates,
        rank_slug,
    }))
}
