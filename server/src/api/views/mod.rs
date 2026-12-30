mod boards;
mod diary;
mod entries;
mod found_in;
mod home;
pub mod links;
mod lists;
mod rank;
mod reader;
#[cfg(test)]
mod search_tests;

use std::collections::{HashMap, HashSet};

use roche_core::{
    domain::compute_remaining_duration_secs,
    feeds::{
        resolve_and_validate_favicon_url, resolve_favicon_candidates,
        sanitize_entry_metadata_podcast_fields, upgrade_http_default_port_to_https,
    },
    math::{render_inline_math_html, strip_inline_math_delimiters},
    media_urls::resolve_and_validate_thumbnail_url,
    url_guard::parse_public_url,
};
use serde::{Deserialize, Serialize};
use url::Url;

use self::links::load_artist_id_by_lower_name;
#[cfg(test)]
pub(super) use self::{
    boards::{
        BoardDismissViewRequest, BoardDismissViewResponse, BoardPromoteViewResponse,
        BoardReaderRichPayload, BoardUndismissViewRequest, BoardUndismissViewResponse,
    },
    diary::{
        DiaryPagePayload, DiaryPageQuery, QueuesPayload, QuickLogApiResponse, WantCompleteRequest,
        WantCompleteResponse,
    },
    entries::{
        EntryDetailRichPayload, EntryDetailRichQuery, EntryLogRequest, EntryLogResponse,
        EntryParentListLink, EntryQueueToggleRequest,
    },
    home::{HomePayload, HomeQueueItem, InboxPagePayload, RefreshAllResponse, RichSearchPayload},
    lists::{
        ListDetailPayload, ListDetailQuery, ListsOverviewPayload, ListsOverviewQuery,
        ResolveAddListEntryRequest, ResolveAddListEntryResponse,
    },
    rank::{RankSessionApiQuery, RankSessionPayload, RankSubmitRequest, RankSubmitResponse},
    reader::{
        FetchFullContentRequest, FinishItemRequest, FinishItemResponse, ItemReaderPayload,
        ItemReaderQuery, PdfMode, ReaderAudioSource, ReaderDiscussionLink, ReaderNewerEditionHint,
        ReaderRebroadcastEdition, ReaderStandaloneRebroadcast, ReaderVideoSource,
        UnfinishItemRequest,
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
    found_in::{
        ReaderFoundInLink, resolve_found_in_links_batch, resolve_found_in_links_for_entry,
        resolve_found_in_links_for_entry_excluding,
    },
    home::{home_get, inbox_page_get, refresh_all_sources, search_rich_get},
    lists::{list_add_resolved_entry, list_detail_get, lists_overview_get},
    rank::{comparison_undo_post, rank_session_get, rank_session_submit},
    reader::{
        ReaderLinkedSource, ReaderRebroadcastInfo, build_reader_linked_sources,
        build_reader_rebroadcast_info, item_audio_get, item_fetch_full_content_post,
        item_finish_post, item_reader_get, item_unfinish_post,
    },
};
use super::error::ApiError;
use crate::{
    content::sanitize_and_harden_reader_html,
    db::{BoardItemView, CatalogEntry, CollectionGeneratorState, CollectionSummary, Feed, Item},
    domain::EntryKind,
    service::{InProgressRow, ItemDetail, RocheService},
};

pub(super) const LIST_PAGE_SIZE: usize = 200;
pub(super) const LIST_PREVIEW_THUMB_LIMIT: usize = 5;

/// Loads up to [`LIST_PREVIEW_THUMB_LIMIT`] sanitized `(title_plain, thumbnail_url)` preview pairs
/// per collection for both Lists Overview and Rich Workspace Search.
pub(super) async fn load_sanitized_collection_previews(
    service: &RocheService,
    collections: &[CollectionSummary],
) -> HashMap<String, Vec<(String, String)>> {
    if collections.is_empty() {
        return HashMap::new();
    }
    let mut previews = service
        .db()
        .catalog()
        .load_collection_preview_thumbnails(collections, LIST_PREVIEW_THUMB_LIMIT)
        .await
        .unwrap_or_default();
    for items in previews.values_mut() {
        items.retain_mut(|(title, thumb)| {
            let Some(clean_thumb) = resolve_and_validate_thumbnail_url(thumb, None) else {
                return false;
            };
            *title = strip_inline_math_delimiters(title);
            *thumb = clean_thumb;
            true
        });
    }
    previews.retain(|_, items| !items.is_empty());
    previews
}

/// Hydrated per-view presentation metadata (`artist_links`, `reader_item_ids`,
/// `subscribed_feed_ids`, `title_html`, `title_plain`) shared across dashboard, search, list,
/// queue, diary, and ranking view assemblers.
pub(super) struct HydratedViewMeta {
    pub(super) artist_links: HashMap<String, String>,
    pub(super) reader_item_ids: HashSet<String>,
    pub(super) subscribed_feed_ids: HashSet<String>,
    pub(super) title_html: HashMap<String, String>,
    pub(super) title_plain: HashMap<String, String>,
}

/// Accumulates creators, reader-openable entry candidates, podcast feed candidates, and
/// `(id, title)` pairs across a view payload and hydrates them concurrently in a single shared
/// pass.
#[derive(Default)]
pub(super) struct ViewHydrationInput<'a> {
    creators: Vec<String>,
    reader_entries: Vec<&'a CatalogEntry>,
    podcast_ids: Vec<String>,
    title_pairs: Vec<(&'a str, &'a str)>,
}

impl<'a> ViewHydrationInput<'a> {
    pub(super) fn push_entry(&mut self, entry: &'a CatalogEntry, check_reader: bool) {
        self.creators.extend(entry.creators.iter().cloned());
        if check_reader {
            self.reader_entries.push(entry);
        }
        if entry.kind == EntryKind::Podcast {
            self.podcast_ids.push(entry.id.clone());
        }
        self.title_pairs.push((&entry.id, &entry.title));
    }

    pub(super) fn push_in_progress(&mut self, row: &'a InProgressRow) {
        self.creators.extend(row.creators().iter().cloned());
        if let InProgressRow::Catalog { entry, .. } = row {
            self.reader_entries.push(entry);
            if entry.kind == EntryKind::Podcast {
                self.podcast_ids.push(entry.id.clone());
            }
        }
        self.title_pairs.push((row.entry_id(), row.title()));
    }

    pub(super) fn push_title(&mut self, id: &'a str, title: &'a str) {
        self.title_pairs.push((id, title));
    }

    pub(super) async fn hydrate(self, service: &RocheService) -> HydratedViewMeta {
        let (artist_links, reader_item_ids, subscribed_feed_ids) = tokio::join!(
            load_artist_id_by_lower_name(service, &self.creators),
            load_existing_reader_item_ids(service, self.reader_entries),
            load_subscribed_feed_ids(service, &self.podcast_ids),
        );
        let (title_html, title_plain) = render_title_maps(self.title_pairs);
        HydratedViewMeta {
            artist_links,
            reader_item_ids,
            subscribed_feed_ids,
            title_html,
            title_plain,
        }
    }
}

pub(in crate::api) fn render_title_maps<'a, I>(
    pairs: I,
) -> (HashMap<String, String>, HashMap<String, String>)
where
    I: IntoIterator<Item = (&'a str, &'a str)>,
{
    let mut title_html = HashMap::new();
    let mut title_plain = HashMap::new();
    for (id, title) in pairs {
        if !title_html.contains_key(id) {
            title_html.insert(id.to_owned(), render_inline_math_html(title));
            title_plain.insert(id.to_owned(), strip_inline_math_delimiters(title));
        }
    }
    (title_html, title_plain)
}

pub(in crate::api) fn render_title_plain_map<'a, I>(pairs: I) -> HashMap<String, String>
where
    I: IntoIterator<Item = (&'a str, &'a str)>,
{
    let mut map = HashMap::new();
    for (id, title) in pairs {
        if !map.contains_key(id) {
            map.insert(id.to_owned(), strip_inline_math_delimiters(title));
        }
    }
    map
}

/// Summary payload returned by all `/api/v1/audio-queue*` endpoints.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct AudioQueueResponse {
    pub items: Vec<Item>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub title_html: HashMap<String, String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub title_plain: HashMap<String, String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub favicon_candidates: HashMap<String, Vec<String>>,
    pub remaining_duration_secs: i64,
}

impl AudioQueueResponse {
    #[must_use]
    pub fn from_items(mut items: Vec<Item>, https_only: bool) -> Self {
        let mut remaining_duration_secs = 0_i64;
        let mut title_html = HashMap::with_capacity(items.len());
        let mut title_plain = HashMap::with_capacity(items.len());
        let mut favicon_candidates = HashMap::with_capacity(items.len());
        for item in &mut items {
            title_html.insert(item.id.clone(), render_inline_math_html(&item.title));
            title_plain.insert(item.id.clone(), strip_inline_math_delimiters(&item.title));
            favicon_candidates
                .insert(item.id.clone(), resolve_item_favicon_candidates(item, https_only));
            sanitize_item_plain_fields(item, true);
            if let Some(dur) = item.duration.filter(|&d| d > 0) {
                remaining_duration_secs = remaining_duration_secs
                    .saturating_add(compute_remaining_duration_secs(Some(dur), item.read_progress));
            }
        }
        Self { items, title_html, title_plain, favicon_candidates, remaining_duration_secs }
    }
}

/// Validates and resolves an icon/favicon URL against SSRF guards, upgrading default-port
/// `http://` URLs to `https://` and dropping non-default-port `http://` URLs when `https_only` is
/// true to avoid mixed-content blocks.
#[must_use]
pub(in crate::api) fn sanitize_web_favicon_url(
    raw: Option<&str>,
    base_hint: Option<&str>,
    https_only: bool,
) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    let resolved = resolve_and_validate_favicon_url(trimmed, base_hint)?;
    if https_only && !resolved.starts_with("https://") {
        upgrade_http_default_port_to_https(&resolved)
    } else {
        Some(resolved)
    }
}

/// Resolves SSRF-safe, deduplicated favicon candidate URLs for web clients using
/// `roche_core::feeds::resolve_favicon_candidates`. When `https_only` is true (the web
/// request arrived over HTTPS), upgrades default-port `http://` stored icon URLs to `https://`
/// and drops non-default-port `http://` icons to avoid mixed-content blocks.
#[must_use]
pub(in crate::api) fn resolve_web_favicon_candidates(
    stored_icon_url: Option<&str>,
    site_url: Option<&str>,
    feed_url: Option<&str>,
    item_url: Option<&str>,
    https_only: bool,
) -> Vec<String> {
    let upgraded_stored = if https_only {
        let base_hint = [site_url, feed_url, item_url]
            .into_iter()
            .flatten()
            .map(str::trim)
            .find(|s| !s.is_empty());
        sanitize_web_favicon_url(stored_icon_url, base_hint, true)
    } else {
        None
    };
    let effective_stored = if https_only { upgraded_stored.as_deref() } else { stored_icon_url };
    resolve_favicon_candidates(effective_stored, site_url, feed_url, item_url, https_only, true)
}

pub(in crate::api) fn resolve_item_favicon_candidates(
    item: &Item,
    https_only: bool,
) -> Vec<String> {
    resolve_web_favicon_candidates(
        item.feed_thumbnail_url.as_deref(),
        item.feed_site_url.as_deref(),
        item.feed_url.as_deref(),
        Some(item.url.as_str()),
        https_only,
    )
}

pub(in crate::api) fn resolve_feed_favicon_candidates(
    feed: &Feed,
    https_only: bool,
) -> Vec<String> {
    resolve_web_favicon_candidates(
        feed.thumbnail_url.as_deref(),
        feed.site_url.as_deref(),
        Some(feed.url.as_str()),
        None,
        https_only,
    )
}

pub(in crate::api) fn resolve_board_item_favicon_candidates(
    item: &BoardItemView,
    https_only: bool,
) -> Vec<String> {
    resolve_web_favicon_candidates(
        item.linked_feed_thumbnail_url.as_deref(),
        item.linked_feed_site_url.as_deref(),
        item.linked_feed_url.as_deref().or(Some(item.url.as_str())),
        Some(item.url.as_str()),
        https_only,
    )
}

pub(in crate::api) fn sanitize_opt_plain(opt: &mut Option<String>) {
    if let Some(val) = opt.as_mut() {
        *val = strip_inline_math_delimiters(val);
    }
}

pub(in crate::api) fn sanitize_item_plain_fields(item: &mut Item, sanitize_summary: bool) {
    sanitize_opt_plain(&mut item.feed_title);
    sanitize_opt_plain(&mut item.author);
    if sanitize_summary {
        sanitize_opt_plain(&mut item.summary);
    }
}

pub(in crate::api) fn sanitize_catalog_creators(entry: &mut CatalogEntry) {
    for creator in &mut entry.creators {
        *creator = strip_inline_math_delimiters(creator);
    }
}

pub(in crate::api) fn sanitize_in_progress_plain_fields(row: &mut InProgressRow) {
    match row {
        InProgressRow::Item { item, .. } => sanitize_item_plain_fields(item, true),
        InProgressRow::Catalog { entry, .. } => sanitize_catalog_creators(entry),
    }
}

pub(in crate::api) fn sanitize_collection_plain_fields(col: &mut CollectionSummary) {
    col.title = strip_inline_math_delimiters(&col.title);
    sanitize_opt_plain(&mut col.summary);
}

pub(in crate::api) fn sanitize_generator_plain_fields(generator: &mut CollectionGeneratorState) {
    generator.collection_title = strip_inline_math_delimiters(&generator.collection_title);
    if let Some(entry) = generator.current_entry.as_mut() {
        sanitize_catalog_creators(entry);
    }
}

pub(in crate::api) fn collect_item_favicons_and_sanitize(
    items: &mut [Item],
    https_only: bool,
    sanitize_summary: bool,
    out: &mut HashMap<String, Vec<String>>,
) {
    for item in items {
        out.entry(item.id.clone())
            .or_insert_with(|| resolve_item_favicon_candidates(item, https_only));
        sanitize_item_plain_fields(item, sanitize_summary);
    }
}

/// Sanitizes an `ItemDetail` payload returned to web clients: strips non-public/SSRF `video_url`
/// values on both `item.video_url` and `metadata`, sanitizes podcast metadata fields, and strips
/// inline HTML/LaTeX from plain-rendered `feed_title` and `author`.
pub(in crate::api) fn sanitize_item_detail_for_web(detail: &mut ItemDetail) {
    if let Some(ref mut meta) = detail.metadata {
        sanitize_entry_metadata_podcast_fields(meta);
        if meta.get(roche_core::found_in::ENTRY_FOUND_IN_META_KEY).is_some() {
            let mut cleaned = roche_core::found_in::extract_found_in_from_value(Some(meta));
            for src in &mut cleaned {
                src.title = strip_inline_math_delimiters(&src.title);
                sanitize_opt_plain(&mut src.source_name);
            }
            if let Some(obj) = meta.as_object_mut() {
                if cleaned.is_empty() {
                    obj.remove(roche_core::found_in::ENTRY_FOUND_IN_META_KEY);
                } else if let Ok(val) = serde_json::to_value(&cleaned) {
                    obj.insert(roche_core::found_in::ENTRY_FOUND_IN_META_KEY.to_owned(), val);
                }
            }
        }
    }
    detail.item.video_url = detail
        .item
        .video_url
        .as_deref()
        .and_then(|u| parse_public_url(u.trim()).ok())
        .map(String::from);
    sanitize_item_plain_fields(&mut detail.item, false);
}

/// Populates sanitized `title_html`, validates `thumbnail_url` via SSRF/non-thumbnail guards, and
/// strips inline HTML/LaTeX from plain-rendered board item metadata fields (`author`,
/// `linked_feed_title`, and optionally `summary`) at the API boundary.
pub(in crate::api) fn hydrate_board_item_for_web(item: &mut BoardItemView, sanitize_summary: bool) {
    item.title_html = render_inline_math_html(&item.title);
    if let Some(raw_thumb) = item.thumbnail_url.take() {
        let base = parse_public_url(&item.url).ok();
        item.thumbnail_url = resolve_and_validate_thumbnail_url(&raw_thumb, base.as_ref());
    }
    sanitize_opt_plain(&mut item.author);
    sanitize_opt_plain(&mut item.linked_feed_title);
    if sanitize_summary {
        sanitize_opt_plain(&mut item.summary);
    }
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
    service.db().items().reader_openable_ids(&candidate_ids).await.unwrap_or_default()
}

async fn load_subscribed_feed_ids(service: &RocheService, ids: &[String]) -> HashSet<String> {
    if ids.is_empty() {
        return HashSet::new();
    }
    service.db().feeds().subscribed_ids_in(ids).await.unwrap_or_default()
}

/// Shared reader-view lookup resolving an entry's consumption status, ranking eligibility,
/// post-consumption rank slug + consumed entry ID, release year, and arXiv ID.
pub(super) struct EntryReaderRankInfo {
    pub(super) is_consumed: bool,
    pub(super) rank_slug: Option<String>,
    pub(super) rank_entry_id: Option<String>,
    pub(super) can_rank: bool,
    pub(super) release_year: Option<i32>,
    pub(super) arxiv_id: Option<String>,
}

pub(super) async fn resolve_entry_reader_rank_info(
    service: &RocheService,
    item: &Item,
    default_can_rank: bool,
) -> EntryReaderRankInfo {
    let is_consumed = item.is_finished;
    let rank_fut = async {
        if !is_consumed {
            return (None, None, false);
        }
        let mut consumed_member =
            service.db().simulcast().find_consumed_group_member(&item.id).await.ok().flatten();
        if consumed_member.is_none() {
            consumed_member = service
                .db()
                .rebroadcast()
                .find_consumed_satisfying_member(&item.id)
                .await
                .ok()
                .flatten();
        }
        let Some((consumed_id, consumed_kind)) = consumed_member else {
            return (None, None, false);
        };
        let self_is_consumed = consumed_id == item.id;
        let slug = service
            .catalog()
            .rank_target_for_kind_after_consumption(consumed_kind)
            .await
            .ok()
            .flatten();
        let entry_id = slug.as_ref().map(|_| consumed_id);
        (slug, entry_id, self_is_consumed)
    };
    let catalog_repo = service.db().catalog();
    let ((rank_slug, rank_entry_id, self_is_consumed), meta_res) =
        tokio::join!(rank_fut, catalog_repo.get_entry_reader_meta(&item.id));
    let has_default_list = item.entry_kind.default_list_slug().is_some();
    let allow_self_rank = !is_consumed || self_is_consumed;
    match meta_res {
        Ok(Some(meta)) => EntryReaderRankInfo {
            is_consumed,
            can_rank: rank_slug.is_some()
                || (allow_self_rank && (has_default_list || meta.has_parent_collection)),
            rank_slug,
            rank_entry_id,
            release_year: meta.release_year,
            arxiv_id: meta.arxiv_id,
        },
        _ => EntryReaderRankInfo {
            is_consumed,
            can_rank: rank_slug.is_some()
                || (allow_self_rank && (has_default_list || default_can_rank)),
            rank_slug,
            rank_entry_id,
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

#[cfg(test)]
mod tests {
    use std::path::PathBuf;

    use serde::Deserialize;

    use super::*;

    #[derive(Deserialize)]
    struct CrossStackInlineMathVectors {
        inline_math: Vec<InlineMathVector>,
    }

    #[derive(Deserialize)]
    struct InlineMathVector {
        input: String,
        expected: String,
    }

    #[test]
    fn title_plain_maps_match_all_cross_stack_inline_math_vectors() {
        let vectors_path =
            PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../testdata/cross_stack_vectors.json");
        let raw = std::fs::read_to_string(&vectors_path).expect("read cross_stack_vectors.json");
        let parsed: CrossStackInlineMathVectors =
            serde_json::from_str(&raw).expect("parse cross_stack_vectors.json");
        assert_eq!(parsed.inline_math.len(), 9, "expected all 9 golden inline_math vectors");

        let keyed: Vec<(String, &str)> = parsed
            .inline_math
            .iter()
            .enumerate()
            .map(|(idx, v)| (format!("vec-{idx}"), v.input.as_str()))
            .collect();
        let (html_map, plain_map) =
            render_title_maps(keyed.iter().map(|(id, input)| (id.as_str(), *input)));
        let plain_only_map =
            render_title_plain_map(keyed.iter().map(|(id, input)| (id.as_str(), *input)));

        for (idx, vec_case) in parsed.inline_math.iter().enumerate() {
            let key = format!("vec-{idx}");
            assert_eq!(
                plain_map.get(&key).map(String::as_str),
                Some(vec_case.expected.as_str()),
                "render_title_maps title_plain mismatch for {:?}",
                vec_case.input
            );
            assert_eq!(
                plain_only_map.get(&key).map(String::as_str),
                Some(vec_case.expected.as_str()),
                "render_title_plain_map mismatch for {:?}",
                vec_case.input
            );
            assert!(
                html_map.contains_key(&key),
                "render_title_maps must emit title_html for {key}"
            );
        }
    }

    #[test]
    fn resolve_web_favicon_candidates_enforces_https_upgrade_proxy_preference_and_ssrf_guard() {
        // HTTPS page upgrades default-port http:// stored icon & prefers non-proxy site host.
        let https_cands = resolve_web_favicon_candidates(
            Some("http://blog.example.com:80/icon.png"),
            Some("https://blog.example.com/"),
            Some("https://feeds.feedburner.com/example"),
            None,
            true,
        );
        assert_eq!(
            https_cands.first().map(String::as_str),
            Some("https://blog.example.com/icon.png")
        );
        assert!(https_cands.iter().any(|u| u == "https://blog.example.com/favicon.ico"));
        assert!(
            https_cands
                .iter()
                .any(|u| u == "https://icons.duckduckgo.com/ip3/blog.example.com.ico")
        );
        assert!(https_cands.iter().all(|u| !u.contains("feedburner.com")));

        // HTTPS page drops non-default-port http:// stored icon (mixed content) while HTTP keeps it.
        let non_default_https = resolve_web_favicon_candidates(
            Some("http://example.com:8080/icon.png"),
            Some("https://example.com/"),
            None,
            None,
            true,
        );
        assert!(!non_default_https.iter().any(|u| u.contains(":8080")));
        let non_default_http = resolve_web_favicon_candidates(
            Some("http://example.com:8080/icon.png"),
            Some("https://example.com/"),
            None,
            None,
            false,
        );
        assert_eq!(
            non_default_http.first().map(String::as_str),
            Some("http://example.com:8080/icon.png")
        );

        // Web allows SVG icons, and blocks loopback/private/tailnet/credentialed SSRF targets.
        let svg_cands = resolve_web_favicon_candidates(
            Some("https://example.com/logo.svg"),
            Some("https://example.com/"),
            None,
            None,
            true,
        );
        assert_eq!(svg_cands.first().map(String::as_str), Some("https://example.com/logo.svg"));

        let ssrf_cands = resolve_web_favicon_candidates(
            Some("http://127.0.0.1/icon.png"),
            Some("http://100.64.0.1/"),
            Some("http://roche.ts.net/feed.xml"),
            Some("http://[::1]/post"),
            true,
        );
        assert!(ssrf_cands.is_empty(), "private/loopback/tailnet hosts must yield no candidates");
    }
}
