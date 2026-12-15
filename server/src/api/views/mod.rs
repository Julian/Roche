mod boards;
mod diary;
mod entries;
mod home;
pub mod links;
mod lists;
mod rank;
mod reader;

use std::collections::{HashMap, HashSet};

use roche_core::math::render_inline_math_html;
use url::Url;

use self::links::load_artist_id_by_lower_name;
#[cfg(test)]
pub(super) use self::{
    boards::{
        BoardDismissViewRequest, BoardDismissViewResponse, BoardPromoteViewResponse,
        BoardReaderRichPayload, BoardUndismissViewRequest, BoardUndismissViewResponse,
    },
    diary::{DiaryPagePayload, QueuesPayload, WantCompleteRequest, WantCompleteResponse},
    entries::{
        EntryDetailRichPayload, EntryLogRequest, EntryLogResponse, EntryParentListLink,
        EntryQueueToggleRequest,
    },
    home::{HomePayload, InboxPagePayload, RefreshAllResponse, RichSearchPayload},
    lists::{ListDetailPayload, ListsOverviewPayload, ResolveAddListEntryRequest},
    rank::{RankSessionPayload, RankSubmitRequest, RankSubmitResponse},
    reader::{
        FetchFullContentRequest, FinishItemRequest, FinishItemResponse, ItemReaderPayload, PdfMode,
        ReaderDiscussionLink, UnfinishItemRequest,
    },
};
pub(super) use self::{
    boards::{
        board_dismiss_view_post, board_promote_view_post, board_reader_view_get,
        board_undismiss_view_post,
    },
    diary::{diary_page_get, queues_get, quick_log_post, want_complete_post},
    entries::{
        entry_detail_rich_get, entry_log_post, entry_queue_toggle_post, entry_refresh_metadata_post,
    },
    home::{home_get, inbox_page_get, refresh_all_sources, search_rich_get},
    lists::{list_add_resolved_entry, list_detail_get, lists_overview_get},
    rank::{comparison_undo_post, rank_session_get, rank_session_submit},
    reader::{
        item_audio_get, item_fetch_full_content_post, item_finish_post, item_reader_get,
        item_unfinish_post,
    },
};
use super::error::ApiError;
use crate::{
    content::sanitize_and_harden_reader_html,
    db::CatalogEntry,
    domain::{ConsumptionStatus, EntryKind},
    service::{InProgressRow, RocheService},
};

pub(super) const LIST_PAGE_SIZE: usize = 200;

/// Hydrated per-view presentation metadata (`artist_links`, `reader_item_ids`, `title_html`)
/// shared across dashboard, search, list, queue, diary, and ranking view assemblers.
pub(super) struct HydratedViewMeta {
    pub(super) artist_links: HashMap<String, String>,
    pub(super) reader_item_ids: HashSet<String>,
    pub(super) title_html: HashMap<String, String>,
}

/// Accumulates creators, reader-openable entry candidates, and `(id, title)` pairs across a view
/// payload and hydrates them concurrently in a single shared pass.
#[derive(Default)]
pub(super) struct ViewHydrationInput<'a> {
    creators: Vec<String>,
    reader_entries: Vec<&'a CatalogEntry>,
    title_pairs: Vec<(&'a str, &'a str)>,
}

impl<'a> ViewHydrationInput<'a> {
    pub(super) fn push_entry(&mut self, entry: &'a CatalogEntry, check_reader: bool) {
        self.creators.extend(entry.creators.iter().cloned());
        if check_reader {
            self.reader_entries.push(entry);
        }
        self.title_pairs.push((&entry.id, &entry.title));
    }

    pub(super) fn push_in_progress(&mut self, row: &'a InProgressRow) {
        self.creators.extend(row.creators().iter().cloned());
        if let InProgressRow::Catalog { entry, .. } = row {
            self.reader_entries.push(entry);
        }
        self.title_pairs.push((row.entry_id(), row.title()));
    }

    pub(super) fn push_title(&mut self, id: &'a str, title: &'a str) {
        self.title_pairs.push((id, title));
    }

    pub(super) async fn hydrate(self, service: &RocheService) -> HydratedViewMeta {
        let (artist_links, reader_item_ids) = tokio::join!(
            load_artist_id_by_lower_name(service, &self.creators),
            load_existing_reader_item_ids(service, self.reader_entries),
        );
        let title_html = render_title_html_map(self.title_pairs);
        HydratedViewMeta { artist_links, reader_item_ids, title_html }
    }
}

pub(super) fn render_title_html_map<'a, I>(pairs: I) -> HashMap<String, String>
where
    I: IntoIterator<Item = (&'a str, &'a str)>,
{
    let mut map = HashMap::new();
    for (id, title) in pairs {
        if !map.contains_key(id) {
            map.insert(id.to_owned(), render_inline_math_html(title));
        }
    }
    map
}

async fn load_existing_reader_item_ids<'a, I>(service: &RocheService, entries: I) -> HashSet<String>
where
    I: IntoIterator<Item = &'a CatalogEntry>,
{
    let candidate_ids: Vec<String> = entries
        .into_iter()
        .filter(|e| e.kind.is_reader_openable() || e.kind == EntryKind::Book)
        .map(|e| e.id.clone())
        .collect();
    if candidate_ids.is_empty() {
        return HashSet::new();
    }
    service.items().reader_openable_ids(&candidate_ids).await.unwrap_or_default()
}

/// Shared reader-view lookup resolving an entry's consumption status, ranking eligibility,
/// post-consumption rank slug, release year, and arXiv ID.
pub(super) struct EntryReaderRankInfo {
    pub(super) is_consumed: bool,
    pub(super) rank_slug: Option<String>,
    pub(super) can_rank: bool,
    pub(super) release_year: Option<i32>,
    pub(super) arxiv_id: Option<String>,
}

pub(super) async fn resolve_entry_reader_rank_info(
    service: &RocheService,
    entry_id: &str,
    default_can_rank: bool,
) -> EntryReaderRankInfo {
    match service.db().catalog().get_entry_detail(entry_id).await {
        Ok(Some(ed)) => {
            let is_consumed = ed.has_consumed_log
                || ed.log_history.iter().any(|l| l.status == ConsumptionStatus::Consumed);
            let rank_slug = if is_consumed {
                service.catalog().rank_target_after_consumption(&ed.entry).await.ok().flatten()
            } else {
                None
            };
            let can_rank = rank_slug.is_some()
                || ed.entry.kind.default_list_slug().is_some()
                || ed.parents.iter().any(|p| p.kind == EntryKind::Collection);
            let arxiv_id = ed.entry.identifier("arxiv").map(str::to_owned);
            EntryReaderRankInfo {
                is_consumed,
                rank_slug,
                can_rank,
                release_year: ed.entry.release_year,
                arxiv_id,
            }
        }
        _ => EntryReaderRankInfo {
            is_consumed: false,
            rank_slug: None,
            can_rank: default_can_rank,
            release_year: None,
            arxiv_id: None,
        },
    }
}

/// Runs `sanitize_and_harden_reader_html` on a blocking thread and suppresses blank output.
pub(super) async fn render_reader_content_html(
    raw_html: Option<String>,
    base_url: Option<Url>,
    title: String,
    err_context: &'static str,
) -> Result<Option<String>, ApiError> {
    let Some(raw) = raw_html else {
        return Ok(None);
    };
    let rendered = tokio::task::spawn_blocking(move || {
        sanitize_and_harden_reader_html(&raw, base_url.as_ref(), Some(&title))
    })
    .await
    .map_err(|e| ApiError::internal(anyhow::anyhow!("{err_context}: {e}")))?;
    Ok((!rendered.trim().is_empty()).then_some(rendered))
}
