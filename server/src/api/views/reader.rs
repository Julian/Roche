use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use roche_core::{
    feeds::resolve_and_validate_favicon_url,
    html::{
        extract_paragraphs_plain_text, has_full_paper_reader_html, is_abstract_only_paper_html,
    },
    identity::canonicalize_sync_url,
    math::{render_inline_math_html, strip_inline_math_delimiters},
    media_urls::{
        extract_arxiv_id, is_valid_arxiv_id, resolve_and_validate_thumbnail_url,
        youtube_thumbnail_url,
    },
    rebroadcast::{RebroadcastLinkOrigin, parse_rebroadcast_reason_json},
    simulcast::{EntryLinkOrigin, simulcast_primary_rank},
    url_guard::parse_public_url,
};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{
    ReaderFoundInLink,
    links::{discussion_link_label, sanitize_non_local_href},
    render_reader_content_html, resolve_entry_reader_rank_info,
    resolve_found_in_links_for_entry_excluding, resolve_item_favicon_candidates,
    resolve_web_favicon_candidates, sanitize_item_detail_for_web,
};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemPath, ProblemQuery},
        http_auth::RequestSecurityContext,
        http_media,
    },
    content::{estimate_html_reading_minutes, render_summary_paragraphs_html},
    db::{Feed, Item, LinkedEntrySummary, LiveBoardDiscussion, RebroadcastChainView},
    domain::{ContentType, EntryKind, EntryTriageState, FeedType, MediaType},
    feeds::{
        PodcastChapter, extract_podcast_metadata_from_value, parse_chapters_from_episode_notes,
    },
    service::{ItemDetail, RocheService},
    util::media_urls::extract_youtube_video_id,
};

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ItemReaderQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    view: Option<String>,
    /// Set to `"exact"` (e.g. from Diary links or the Reader Editions switcher) to open the
    /// specifically requested edition instead of resolving to the canonical latest edition.
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    edition: Option<String>,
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

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderLinkedSource {
    pub(in crate::api) entry_id: String,
    pub(in crate::api) feed_id: Option<String>,
    pub(in crate::api) feed_title: Option<String>,
    pub(in crate::api) feed_type: Option<FeedType>,
    pub(in crate::api) url: Option<String>,
    pub(in crate::api) title: String,
    pub(in crate::api) entry_kind: EntryKind,
    pub(in crate::api) content_type: ContentType,
    pub(in crate::api) thumbnail_url: Option<String>,
    pub(in crate::api) feed_thumbnail_url: Option<String>,
    pub(in crate::api) favicon_candidates: Vec<String>,
    pub(in crate::api) duration: Option<i64>,
    pub(in crate::api) is_current: bool,
    pub(in crate::api) link_origin: Option<EntryLinkOrigin>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderAudioSource {
    pub(in crate::api) entry_id: String,
    pub(in crate::api) feed_id: Option<String>,
    pub(in crate::api) feed_title: Option<String>,
    pub(in crate::api) audio_url: Option<String>,
    pub(in crate::api) audio_media_id: Option<String>,
    pub(in crate::api) artwork_url: Option<String>,
    pub(in crate::api) duration: Option<i64>,
    pub(in crate::api) read_progress: f64,
    pub(in crate::api) in_audio_queue: bool,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderVideoSource {
    pub(in crate::api) entry_id: String,
    pub(in crate::api) feed_id: Option<String>,
    pub(in crate::api) feed_title: Option<String>,
    pub(in crate::api) url: Option<String>,
    pub(in crate::api) youtube_video_id: Option<String>,
    pub(in crate::api) direct_video_url: Option<String>,
    pub(in crate::api) video_media_id: Option<String>,
    pub(in crate::api) thumbnail_url: Option<String>,
    pub(in crate::api) duration: Option<i64>,
    pub(in crate::api) is_static_video: bool,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_excessive_bools)]
pub(in crate::api) struct ReaderRebroadcastEdition {
    pub(in crate::api) entry_id: String,
    pub(in crate::api) title: String,
    pub(in crate::api) published_at: Option<roche_core::UtcDateTime>,
    pub(in crate::api) duration: Option<i64>,
    pub(in crate::api) is_current: bool,
    pub(in crate::api) is_latest: bool,
    pub(in crate::api) is_consumed: bool,
    pub(in crate::api) has_updates: bool,
    pub(in crate::api) link_origin: Option<RebroadcastLinkOrigin>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderNewerEditionHint {
    pub(in crate::api) entry_id: String,
    pub(in crate::api) title: String,
    pub(in crate::api) published_at: Option<roche_core::UtcDateTime>,
    pub(in crate::api) has_updates: bool,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderRebroadcastInfo {
    pub(in crate::api) requested_entry_id: String,
    pub(in crate::api) resolved_entry_id: String,
    pub(in crate::api) redirected_to_latest: bool,
    pub(in crate::api) original_published_at: Option<roche_core::UtcDateTime>,
    pub(in crate::api) editions: Vec<ReaderRebroadcastEdition>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub(in crate::api) newer_unconsumed_edition: Option<ReaderNewerEditionHint>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub(in crate::api) notes_fallback_entry_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub(in crate::api) notes_fallback_published_at: Option<roche_core::UtcDateTime>,
}

#[derive(Debug, Clone, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ReaderStandaloneRebroadcast {
    pub(in crate::api) cues: Vec<String>,
    pub(in crate::api) has_updates: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub(in crate::api) original_air_hint: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ItemReaderPayload {
    detail: ItemDetail,
    feed: Option<Feed>,
    feed_title_plain: Option<String>,
    title_html: String,
    title_plain: String,
    favicon_candidates: Vec<String>,
    summary_html: Option<String>,
    content_html: Option<String>,
    reading_minutes: Option<usize>,
    triage_state: EntryTriageState,
    is_consumed: bool,
    can_rank: bool,
    rank_slug: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    rank_entry_id: Option<String>,
    entry_release_year: Option<i32>,
    pdf_media_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    epub_media_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    epub_position: Option<roche_core::crdt::EpubReadingPosition>,
    video_media_id: Option<String>,
    audio_media_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    video_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable, type = "ItemMetadata | null"))]
    metadata: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    fetch_error: Option<roche_core::fetch_error::ArticleFetchError>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    chapters: Vec<PodcastChapter>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    podcast_transcript_url: Option<String>,
    pdf_mode: Option<PdfMode>,
    pdf_unextracted: bool,
    discussions: Vec<ReaderDiscussionLink>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    found_in: Vec<ReaderFoundInLink>,
    linked_sources: Vec<ReaderLinkedSource>,
    audio_source: Option<ReaderAudioSource>,
    video_source: Option<ReaderVideoSource>,
    group_progress: f64,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    rebroadcast: Option<ReaderRebroadcastInfo>,
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    standalone_rebroadcast: Option<ReaderStandaloneRebroadcast>,
}

const SPARSE_HTML_PLAIN_CHARS: usize = 300;

const fn prose_kind_priority(kind: EntryKind) -> u8 {
    match kind {
        EntryKind::Article => 0,
        EntryKind::Paper => 1,
        EntryKind::PodcastEpisode => 2,
        EntryKind::Video => 3,
        _ => 4,
    }
}

/// Counts visible plain-text characters in HTML without an excerpt cap so long transcripts
/// accurately outrank shorter show notes during prose selection.
fn plain_html_char_len(html: Option<&str>) -> usize {
    html.map_or(0, |raw| roche_core::html::HtmlSanitizer::plain_text(raw).chars().count())
}

fn sanitize_opt_href(raw: Option<&str>) -> Option<String> {
    raw.and_then(sanitize_non_local_href).map(str::to_owned)
}

fn extract_youtube_id_from_str(raw: Option<&str>) -> Option<String> {
    let safe = raw.and_then(sanitize_non_local_href)?;
    let parsed = Url::parse(safe).ok()?;
    extract_youtube_video_id(&parsed)
}

fn extract_direct_video_url(raw: Option<&str>) -> Option<String> {
    let safe = raw.and_then(sanitize_non_local_href)?;
    let is_yt =
        Url::parse(safe).is_ok_and(|u| roche_core::media_urls::is_youtube_any_host(u.host_str()));
    (!is_yt).then(|| safe.to_owned())
}

fn sanitize_opt_plain_title(raw: Option<&str>) -> Option<String> {
    raw.map(strip_inline_math_delimiters).filter(|s| !s.trim().is_empty())
}

/// Builds the sanitized, deterministically ordered `linked_sources` list for an entry and its
/// live 1-hop `'linked'` siblings (empty when the entry has no linked siblings).
pub(in crate::api) fn build_reader_linked_sources(
    item: &Item,
    feed: Option<&Feed>,
    linked_siblings: &[LinkedEntrySummary],
    https_only: bool,
) -> Vec<ReaderLinkedSource> {
    if linked_siblings.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(linked_siblings.len() + 1);
    let item_base_url = parse_public_url(item.url.as_str()).ok();
    let item_thumb = item
        .thumbnail_url
        .as_deref()
        .and_then(|u| resolve_and_validate_thumbnail_url(u, item_base_url.as_ref()))
        .or_else(|| item_base_url.as_ref().and_then(youtube_thumbnail_url));
    let item_raw_feed_thumb =
        feed.and_then(|f| f.thumbnail_url.as_deref()).or(item.feed_thumbnail_url.as_deref());
    let item_feed_site = feed.and_then(|f| f.site_url.as_deref()).or(item.feed_site_url.as_deref());
    let item_feed_url = feed.map(|f| f.url.as_str()).or(item.feed_url.as_deref());
    let item_feed_thumb = item_raw_feed_thumb.and_then(|u| {
        resolve_and_validate_favicon_url(
            u,
            item_feed_site.or(item_feed_url).or(Some(item.url.as_str())),
        )
    });
    let item_favicons = resolve_web_favicon_candidates(
        item_raw_feed_thumb,
        item_feed_site,
        item_feed_url,
        Some(item.url.as_str()),
        https_only,
    );
    out.push(ReaderLinkedSource {
        entry_id: item.id.clone(),
        feed_id: item.feed_id.clone(),
        feed_title: sanitize_opt_plain_title(
            feed.and_then(|f| f.title.as_deref()).or(item.feed_title.as_deref()),
        ),
        feed_type: feed.map(|f| f.feed_type),
        url: sanitize_opt_href(Some(item.url.as_str())),
        title: strip_inline_math_delimiters(&item.title),
        entry_kind: item.entry_kind,
        content_type: item.content_type,
        thumbnail_url: item_thumb,
        feed_thumbnail_url: item_feed_thumb,
        favicon_candidates: item_favicons,
        duration: item.duration,
        is_current: true,
        link_origin: None,
    });
    for sib in linked_siblings {
        let sib_base_url = sib.url.as_deref().and_then(|u| parse_public_url(u).ok());
        let sib_thumb = sib
            .thumbnail_url
            .as_deref()
            .and_then(|u| resolve_and_validate_thumbnail_url(u, sib_base_url.as_ref()))
            .or_else(|| sib_base_url.as_ref().and_then(youtube_thumbnail_url));
        let sib_feed_thumb = sib.feed_thumbnail_url.as_deref().and_then(|u| {
            resolve_and_validate_favicon_url(
                u,
                sib.feed_site_url.as_deref().or(sib.feed_url.as_deref()).or(sib.url.as_deref()),
            )
        });
        let sib_favicons = resolve_web_favicon_candidates(
            sib.feed_thumbnail_url.as_deref(),
            sib.feed_site_url.as_deref(),
            sib.feed_url.as_deref(),
            sib.url.as_deref(),
            https_only,
        );
        out.push(ReaderLinkedSource {
            entry_id: sib.entry_id.clone(),
            feed_id: sib.feed_id.clone(),
            feed_title: sanitize_opt_plain_title(sib.feed_title.as_deref()),
            feed_type: sib.feed_type,
            url: sanitize_opt_href(sib.url.as_deref()),
            title: strip_inline_math_delimiters(&sib.title),
            entry_kind: sib.entry_kind,
            content_type: sib.content_type,
            thumbnail_url: sib_thumb,
            feed_thumbnail_url: sib_feed_thumb,
            favicon_candidates: sib_favicons,
            duration: sib.duration,
            is_current: false,
            link_origin: Some(sib.link_origin),
        });
    }
    out.sort_by(|a, b| {
        simulcast_primary_rank(a.entry_kind)
            .cmp(&simulcast_primary_rank(b.entry_kind))
            .then_with(|| a.entry_id.as_bytes().cmp(b.entry_id.as_bytes()))
    });
    out
}

fn select_richer_prose_html(
    self_kind: EntryKind,
    self_html: Option<String>,
    self_url: &Url,
    linked_siblings: &[LinkedEntrySummary],
) -> (Option<String>, Option<Url>) {
    if !linked_siblings
        .iter()
        .any(|sib| sib.content_html.as_deref().is_some_and(|h| !h.trim().is_empty()))
    {
        return (self_html, Some(self_url.clone()));
    }

    let self_len = plain_html_char_len(self_html.as_deref());
    let self_rank = prose_kind_priority(self_kind);

    let best_sibling = linked_siblings
        .iter()
        .filter_map(|sib| {
            let html = sib.content_html.as_deref().map(str::trim).filter(|s| !s.is_empty())?;
            let sib_is_paper = sib.entry_kind == EntryKind::Paper
                || sib.content_type == ContentType::Paper
                || sib.url.as_deref().and_then(extract_arxiv_id).is_some();
            if sib_is_paper && is_abstract_only_paper_html(html, sib.summary.as_deref()) {
                return None;
            }
            let len = plain_html_char_len(Some(html));
            (len > 0).then_some((prose_kind_priority(sib.entry_kind), len, sib, html))
        })
        .min_by(|(ra, la, sa, _), (rb, lb, sb, _)| {
            ra.cmp(rb)
                .then_with(|| lb.cmp(la))
                .then_with(|| sa.entry_id.as_bytes().cmp(sb.entry_id.as_bytes()))
        });

    if let Some((sib_rank, sib_len, sib, sib_html)) = best_sibling {
        let should_use_sibling = if self_len == 0 {
            true
        } else if self_len < SPARSE_HTML_PLAIN_CHARS {
            sib_rank < self_rank || sib_len > self_len.saturating_mul(2)
        } else {
            sib_rank < self_rank
                && sib_len > self_len.saturating_mul(2).max(SPARSE_HTML_PLAIN_CHARS)
        };
        if should_use_sibling {
            let sib_base_url = sib
                .url
                .as_deref()
                .and_then(sanitize_non_local_href)
                .and_then(|u| Url::parse(u).ok())
                .or_else(|| Some(self_url.clone()));
            return (Some(sib_html.to_owned()), sib_base_url);
        }
    }

    (self_html, Some(self_url.clone()))
}

fn resolve_audio_source(
    item: &Item,
    feed: Option<&Feed>,
    self_audio_media_id: Option<&str>,
    self_video_media_id: Option<&str>,
    self_video_url: Option<&str>,
    self_in_audio_queue: bool,
    linked_siblings: &[LinkedEntrySummary],
) -> Option<ReaderAudioSource> {
    let self_audio_url = sanitize_opt_href(item.audio_url.as_deref());
    let self_direct_vid = extract_direct_video_url(self_video_url);
    let self_is_playable = self_audio_url.is_some()
        || self_audio_media_id.is_some()
        || (item.entry_kind == EntryKind::PodcastEpisode
            && (self_direct_vid.is_some() || self_video_media_id.is_some()));

    if self_is_playable {
        return Some(ReaderAudioSource {
            entry_id: item.id.clone(),
            feed_id: item.feed_id.clone(),
            feed_title: sanitize_opt_plain_title(
                feed.and_then(|f| f.title.as_deref()).or(item.feed_title.as_deref()),
            ),
            audio_url: self_audio_url,
            audio_media_id: self_audio_media_id.map(str::to_owned),
            artwork_url: sanitize_opt_href(item.thumbnail_url.as_deref()).or_else(|| {
                sanitize_opt_href(
                    feed.and_then(|f| f.thumbnail_url.as_deref())
                        .or(item.feed_thumbnail_url.as_deref()),
                )
            }),
            duration: item.duration,
            read_progress: item.read_progress,
            in_audio_queue: self_in_audio_queue,
        });
    }

    linked_siblings
        .iter()
        .filter_map(|sib| {
            let audio_url = sanitize_opt_href(sib.audio_url.as_deref());
            let direct_vid = extract_direct_video_url(sib.video_url.as_deref());
            let is_playable = audio_url.is_some()
                || sib.audio_media_id.is_some()
                || (sib.entry_kind == EntryKind::PodcastEpisode
                    && (direct_vid.is_some() || sib.video_media_id.is_some()));
            if !is_playable {
                return None;
            }
            let priority = (
                u8::from(sib.entry_kind != EntryKind::PodcastEpisode),
                u8::from(sib.audio_media_id.is_none()),
                simulcast_primary_rank(sib.entry_kind),
            );
            Some((priority, sib, audio_url))
        })
        .min_by(|(pa, sa, _), (pb, sb, _)| {
            pa.cmp(pb).then_with(|| sa.entry_id.as_bytes().cmp(sb.entry_id.as_bytes()))
        })
        .map(|(_, sib, audio_url)| ReaderAudioSource {
            entry_id: sib.entry_id.clone(),
            feed_id: sib.feed_id.clone(),
            feed_title: sanitize_opt_plain_title(sib.feed_title.as_deref()),
            audio_url,
            audio_media_id: sib.audio_media_id.clone(),
            artwork_url: sanitize_opt_href(sib.thumbnail_url.as_deref())
                .or_else(|| sanitize_opt_href(sib.feed_thumbnail_url.as_deref())),
            duration: sib.duration,
            read_progress: sib.read_progress,
            in_audio_queue: sib.in_audio_queue,
        })
}

fn resolve_video_source_candidate(
    item: &Item,
    feed: Option<&Feed>,
    self_video_media_id: Option<&str>,
    self_video_url: Option<&str>,
    linked_siblings: &[LinkedEntrySummary],
) -> Option<ReaderVideoSource> {
    let self_url = sanitize_opt_href(Some(item.url.as_str()));
    let self_yt_id = extract_youtube_id_from_str(self_url.as_deref())
        .or_else(|| extract_youtube_id_from_str(self_video_url));
    let self_direct_vid = extract_direct_video_url(self_video_url);
    let self_has_source = self_yt_id.is_some()
        || self_direct_vid.is_some()
        || self_video_media_id.is_some()
        || self_url.is_some();
    let self_is_video = self_has_source
        && (item.entry_kind == EntryKind::Video
            || item.content_type == ContentType::Video
            || self_yt_id.is_some()
            || self_direct_vid.is_some()
            || self_video_media_id.is_some());

    if self_is_video {
        let thumb = sanitize_opt_href(item.thumbnail_url.as_deref()).or_else(|| {
            self_yt_id.as_deref().map(|vid| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"))
        });
        return Some(ReaderVideoSource {
            entry_id: item.id.clone(),
            feed_id: item.feed_id.clone(),
            feed_title: sanitize_opt_plain_title(
                feed.and_then(|f| f.title.as_deref()).or(item.feed_title.as_deref()),
            ),
            url: self_url,
            youtube_video_id: self_yt_id,
            direct_video_url: self_direct_vid,
            video_media_id: self_video_media_id.map(str::to_owned),
            thumbnail_url: thumb,
            duration: item.duration,
            is_static_video: false,
        });
    }

    linked_siblings
        .iter()
        .filter_map(|sib| {
            let url = sanitize_opt_href(sib.url.as_deref());
            let yt_id = extract_youtube_id_from_str(url.as_deref())
                .or_else(|| extract_youtube_id_from_str(sib.video_url.as_deref()));
            let direct_vid = extract_direct_video_url(sib.video_url.as_deref());
            let has_source = yt_id.is_some()
                || direct_vid.is_some()
                || sib.video_media_id.is_some()
                || url.is_some();
            let is_video = has_source
                && (sib.entry_kind == EntryKind::Video
                    || sib.content_type == ContentType::Video
                    || yt_id.is_some()
                    || direct_vid.is_some()
                    || sib.video_media_id.is_some());
            if !is_video {
                return None;
            }
            let priority = (
                u8::from(yt_id.is_none() && sib.entry_kind != EntryKind::Video),
                u8::from(direct_vid.is_none() && sib.video_media_id.is_none()),
            );
            Some((priority, sib, url, yt_id, direct_vid))
        })
        .min_by(|(pa, sa, _, _, _), (pb, sb, _, _, _)| {
            pa.cmp(pb).then_with(|| sa.entry_id.as_bytes().cmp(sb.entry_id.as_bytes()))
        })
        .map(|(_, sib, url, yt_id, direct_vid)| {
            let thumb = sanitize_opt_href(sib.thumbnail_url.as_deref()).or_else(|| {
                yt_id.as_deref().map(|vid| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"))
            });
            ReaderVideoSource {
                entry_id: sib.entry_id.clone(),
                feed_id: sib.feed_id.clone(),
                feed_title: sanitize_opt_plain_title(sib.feed_title.as_deref()),
                url,
                youtube_video_id: yt_id,
                direct_video_url: direct_vid,
                video_media_id: sib.video_media_id.clone(),
                thumbnail_url: thumb,
                duration: sib.duration,
                is_static_video: false,
            }
        })
}

fn order_linked_siblings_for_audio<'a>(
    linked_siblings: &'a [LinkedEntrySummary],
    preferred_audio_entry_id: Option<&str>,
) -> Vec<&'a LinkedEntrySummary> {
    let mut ordered: Vec<&LinkedEntrySummary> = linked_siblings.iter().collect();
    ordered.sort_by(|a, b| {
        let first_pref = u8::from(preferred_audio_entry_id != Some(a.entry_id.as_str()));
        let second_pref = u8::from(preferred_audio_entry_id != Some(b.entry_id.as_str()));
        first_pref
            .cmp(&second_pref)
            .then_with(|| {
                simulcast_primary_rank(a.entry_kind).cmp(&simulcast_primary_rank(b.entry_kind))
            })
            .then_with(|| a.entry_id.as_bytes().cmp(b.entry_id.as_bytes()))
    });
    ordered
}

fn resolve_linked_chapters_fallback(
    linked_siblings: &[LinkedEntrySummary],
    preferred_audio_entry_id: Option<&str>,
) -> Vec<PodcastChapter> {
    for sib in order_linked_siblings_for_audio(linked_siblings, preferred_audio_entry_id) {
        let mut parsed_meta = serde_json::from_str::<serde_json::Value>(&sib.metadata_json).ok();
        if let Some(ref mut meta) = parsed_meta {
            roche_core::feeds::sanitize_entry_metadata_podcast_fields(meta);
        }
        let pod_meta = extract_podcast_metadata_from_value(parsed_meta.as_ref());
        if !pod_meta.chapters.is_empty() {
            return pod_meta.chapters;
        }
        let is_playable = sib.entry_kind == EntryKind::PodcastEpisode
            || sib.content_type == ContentType::Audio
            || sib.audio_url.as_deref().is_some_and(|u| !u.trim().is_empty())
            || sib.audio_media_id.is_some();
        if is_playable {
            for notes in [sib.content_html.as_deref(), sib.summary.as_deref()].into_iter().flatten()
            {
                let parsed = parse_chapters_from_episode_notes(notes);
                if !parsed.is_empty() {
                    return parsed;
                }
            }
        }
    }
    Vec::new()
}

fn resolve_linked_transcript_url_fallback(
    linked_siblings: &[LinkedEntrySummary],
    preferred_audio_entry_id: Option<&str>,
) -> Option<String> {
    if linked_siblings.is_empty() {
        return None;
    }
    for sib in order_linked_siblings_for_audio(linked_siblings, preferred_audio_entry_id) {
        let mut parsed_meta = serde_json::from_str::<serde_json::Value>(&sib.metadata_json).ok();
        if let Some(ref mut meta) = parsed_meta {
            roche_core::feeds::sanitize_entry_metadata_podcast_fields(meta);
        }
        let pod_meta = extract_podcast_metadata_from_value(parsed_meta.as_ref());
        if let Some(url) = sanitize_opt_href(pod_meta.podcastindex_transcript_url.as_deref())
            .filter(|u| u.len() <= roche_core::url_guard::MAX_SYNC_URL_LEN)
        {
            return Some(url);
        }
    }
    None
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
        out.push(ReaderDiscussionLink {
            label: discussion_link_label(disc),
            url: safe_href.to_owned(),
        });
    }
    out
}

pub(in crate::api) fn build_reader_rebroadcast_info(
    chain: &RebroadcastChainView,
    requested_entry_id: &str,
    resolved_entry_id: &str,
    redirected_to_latest: bool,
    notes_fallback: Option<(String, Option<roche_core::UtcDateTime>)>,
) -> ReaderRebroadcastInfo {
    let original_published_at = chain.editions.first().and_then(|e| e.published_at);
    let editions: Vec<ReaderRebroadcastEdition> = chain
        .editions
        .iter()
        .map(|ed| ReaderRebroadcastEdition {
            entry_id: ed.entry_id.clone(),
            title: strip_inline_math_delimiters(&ed.title),
            published_at: ed.published_at,
            duration: ed.duration,
            is_current: ed.entry_id == resolved_entry_id,
            is_latest: ed.entry_id == chain.canonical_latest_id,
            is_consumed: ed.is_consumed,
            has_updates: ed.has_updates,
            link_origin: ed.link_origin,
        })
        .collect();

    // When viewing an older edition directly (e.g. from Diary or Editions switcher), subtly hint
    // about the latest edition ONLY if that newer edition has not been consumed yet.
    let newer_unconsumed_edition = if resolved_entry_id == chain.canonical_latest_id {
        None
    } else {
        chain.editions.last().filter(|latest| !latest.is_consumed).map(|latest| {
            let has_updates_since_current =
                !chain.can_carry_playback_progress(resolved_entry_id, &latest.entry_id);
            ReaderNewerEditionHint {
                entry_id: latest.entry_id.clone(),
                title: strip_inline_math_delimiters(&latest.title),
                published_at: latest.published_at,
                has_updates: has_updates_since_current || latest.has_updates,
            }
        })
    };

    let (notes_fallback_entry_id, notes_fallback_published_at) = match notes_fallback {
        Some((entry_id, published_at)) => (Some(entry_id), published_at),
        None => (None, None),
    };

    ReaderRebroadcastInfo {
        requested_entry_id: requested_entry_id.to_owned(),
        resolved_entry_id: resolved_entry_id.to_owned(),
        redirected_to_latest,
        original_published_at,
        editions,
        newer_unconsumed_edition,
        notes_fallback_entry_id,
        notes_fallback_published_at,
    }
}

struct EditionProseSelection {
    html: Option<String>,
    base_url: Option<Url>,
    fallback_source: Option<(String, Option<roche_core::UtcDateTime>)>,
}

fn select_richer_edition_prose_html(
    current_id: &str,
    current_html: Option<String>,
    current_base_url: Option<Url>,
    chain: &RebroadcastChainView,
) -> EditionProseSelection {
    let cur_len = plain_html_char_len(current_html.as_deref());
    if cur_len >= SPARSE_HTML_PLAIN_CHARS {
        return EditionProseSelection {
            html: current_html,
            base_url: current_base_url,
            fallback_source: None,
        };
    }
    let best_other = chain
        .editions
        .iter()
        .filter(|ed| ed.entry_id != current_id)
        .filter_map(|ed| {
            let html = ed.content_html.as_deref().map(str::trim).filter(|s| !s.is_empty())?;
            let len = plain_html_char_len(Some(html));
            (len > cur_len.saturating_mul(2) || (cur_len == 0 && len > 0))
                .then_some((len, ed, html))
        })
        .max_by(|(la, ea, _), (lb, eb, _)| {
            la.cmp(lb)
                .then_with(|| ea.published_at.cmp(&eb.published_at))
                .then_with(|| ea.entry_id.as_bytes().cmp(eb.entry_id.as_bytes()))
        });
    if let Some((_, ed, html)) = best_other {
        let base_url = ed
            .url
            .as_deref()
            .and_then(sanitize_non_local_href)
            .and_then(|u| Url::parse(u).ok())
            .or(current_base_url);
        return EditionProseSelection {
            html: Some(html.to_owned()),
            base_url,
            fallback_source: Some((ed.entry_id.clone(), ed.published_at)),
        };
    }
    EditionProseSelection { html: current_html, base_url: current_base_url, fallback_source: None }
}

/// Resolves playback/reading progress by recency (`interaction_updated_at`) across the active
/// edition's own raw progress, its simulcast siblings, and un-updated (`has_updates = false`)
/// rebroadcast editions so seeking backwards, restarting, or unfinishing is never snapped back by
/// an older edition.
fn compute_reader_group_progress(
    item: &Item,
    linked_siblings: &[crate::db::LinkedEntrySummary],
    chain: Option<&RebroadcastChainView>,
    resolved_id: &str,
    partial_only: bool,
) -> f64 {
    let own_edition = chain.and_then(|c| c.editions.iter().find(|ed| ed.entry_id == resolved_id));
    let own_raw_progress = own_edition.map_or(item.read_progress, |ed| ed.read_progress);
    let own_ts = own_edition.map_or(item.interaction_updated_at, |ed| ed.interaction_updated_at);
    let clamped_own =
        if own_raw_progress.is_finite() { own_raw_progress.clamp(0.0, 1.0) } else { 0.0 };
    if clamped_own >= 1.0 && !partial_only {
        return clamped_own;
    }

    // Seed with `resolved_id`'s own positive progress so seeking backwards on the active edition
    // is never snapped back by an older edition, while merely opening/starring an untouched `0.0`
    // edition still allows carry-over from an un-updated peer (matching `compute_group_progress`).
    let mut best: Option<(Option<roche_core::UtcDateTime>, f64, &str)> =
        if clamped_own > 0.0 && (!partial_only || clamped_own < 1.0) {
            Some((own_ts, clamped_own, resolved_id))
        } else {
            None
        };

    let candidates = linked_siblings
        .iter()
        .map(|sib| (sib.read_progress, sib.interaction_updated_at, sib.entry_id.as_str()))
        .chain(chain.into_iter().flat_map(|c| {
            c.editions.iter().filter_map(move |ed| {
                (ed.entry_id != resolved_id
                    && ed.read_progress > 0.0
                    && ed.read_progress < 1.0
                    && c.can_carry_playback_progress(&ed.entry_id, resolved_id))
                .then_some((ed.read_progress, ed.interaction_updated_at, ed.entry_id.as_str()))
            })
        }));

    for (progress, ts, entry_id) in candidates {
        if !progress.is_finite() || progress <= 0.0 {
            continue;
        }
        let clamped = progress.clamp(0.0, 1.0);
        if partial_only && clamped >= 1.0 {
            continue;
        }
        let replace = match best {
            None => true,
            Some((best_ts, best_p, best_id)) => {
                ts > best_ts
                    || (ts == best_ts
                        && (clamped > best_p
                            || ((clamped - best_p).abs() <= f64::EPSILON
                                && entry_id.as_bytes() < best_id.as_bytes())))
            }
        };
        if replace {
            best = Some((ts, clamped, entry_id));
        }
    }

    best.map_or(0.0, |(_, p, _)| p)
}

async fn resolve_reader_group_found_in(
    service: &RocheService,
    resolved_id: &str,
    canonical_requested_id: &str,
    detail: &ItemDetail,
    linked_siblings: &[LinkedEntrySummary],
    chain: Option<&RebroadcastChainView>,
    rebroadcast_found_in_map: &std::collections::HashMap<
        String,
        Vec<roche_core::found_in::FoundInSource>,
    >,
) -> Vec<ReaderFoundInLink> {
    let mut merged = roche_core::found_in::extract_found_in_from_value(detail.metadata.as_ref());
    for sib in linked_siblings {
        let sib_sources =
            roche_core::found_in::extract_found_in_from_metadata_json(&sib.metadata_json);
        if !sib_sources.is_empty() {
            merged = roche_core::found_in::merge_found_in_lists(&merged, &sib_sources);
        }
    }
    if let Some(c) = chain {
        for ed in &c.editions {
            if ed.entry_id != resolved_id
                && let Some(ed_sources) = rebroadcast_found_in_map.get(&ed.entry_id)
                && !ed_sources.is_empty()
            {
                merged = roche_core::found_in::merge_found_in_lists(&merged, ed_sources);
            }
        }
    }
    if merged.is_empty() {
        return Vec::new();
    }

    let mut group_ids: HashSet<&str> = HashSet::new();
    group_ids.insert(resolved_id);
    group_ids.insert(canonical_requested_id);
    let mut group_urls: Vec<&str> = vec![detail.item.url.as_str()];
    for sib in linked_siblings {
        group_ids.insert(sib.entry_id.as_str());
        if let Some(u) = sib.url.as_deref() {
            group_urls.push(u);
        }
    }
    if let Some(c) = chain {
        for ed in &c.editions {
            group_ids.insert(ed.entry_id.as_str());
            if let Some(u) = ed.url.as_deref() {
                group_urls.push(u);
            }
        }
    }

    let filtered: Vec<roche_core::found_in::FoundInSource> = merged
        .into_iter()
        .filter(|src| {
            let matches_id = group_ids
                .iter()
                .any(|&gid| roche_core::found_in::is_self_reference(src, Some(gid), None));
            let matches_url = src.entry_id.is_none()
                && group_urls
                    .iter()
                    .any(|&gurl| roche_core::found_in::is_self_reference(src, None, Some(gurl)));
            !matches_id && !matches_url
        })
        .collect();

    resolve_found_in_links_for_entry_excluding(service, resolved_id, &filtered, &group_ids).await
}

#[expect(clippy::too_many_lines)]
async fn build_item_reader_payload(
    service: &Arc<RocheService>,
    id: &str,
    requested_view: Option<&str>,
    requested_edition: Option<&str>,
    https_only: bool,
) -> Result<ItemReaderPayload, ApiError> {
    let exact_edition = requested_edition.is_some_and(|e| e.eq_ignore_ascii_case("exact"));
    let canonical_requested_id = service
        .db()
        .rebroadcast()
        .resolve_canonical_entry_id(id)
        .await
        .ok()
        .flatten()
        .unwrap_or_else(|| id.to_owned());
    let chain =
        service.db().rebroadcast().get_edition_chain(&canonical_requested_id).await.ok().flatten();
    let (active_id, mut redirected_to_latest) = match chain.as_ref() {
        Some(c) if !exact_edition && c.canonical_latest_id != canonical_requested_id => {
            (c.canonical_latest_id.clone(), true)
        }
        _ => (canonical_requested_id.clone(), false),
    };

    let mut detail = match service.items().get(&active_id).await {
        Ok(d) => d,
        Err(_) if redirected_to_latest => {
            redirected_to_latest = false;
            service.items().get(&canonical_requested_id).await?
        }
        Err(err) => return Err(err.into()),
    };
    let resolved_id = detail.item.id.clone();
    let feed_fut = async {
        match detail.item.feed_id.as_deref() {
            Some(fid) => service.feeds().get(fid).await.ok(),
            None => None,
        }
    };
    let live_discussions_fut = async {
        service
            .boards()
            .find_live_discussions_for_entry(&resolved_id, Some(detail.item.url.as_str()))
            .await
            .unwrap_or_default()
    };
    let linked_siblings_fut = async {
        service.db().simulcast().list_linked_entries(&resolved_id).await.unwrap_or_default()
    };
    let self_in_audio_queue_fut = async {
        service.db().audio_queue().is_entry_in_audio_queue(&resolved_id).await.unwrap_or(false)
    };
    let standalone_cue_fut = async {
        if chain.is_none() {
            service.db().rebroadcast().get_standalone_cue(&resolved_id).await.ok().flatten()
        } else {
            None
        }
    };
    let rebroadcast_found_in_fut = async {
        let Some(ref c) = chain else {
            return std::collections::HashMap::new();
        };
        let other_ids: Vec<String> = c
            .editions
            .iter()
            .filter(|ed| ed.entry_id != resolved_id)
            .map(|ed| ed.entry_id.clone())
            .collect();
        if other_ids.is_empty() {
            return std::collections::HashMap::new();
        }
        match service.db().items().load_found_in_for_entry_ids(&other_ids).await {
            Ok(map) => map,
            Err(err) => {
                tracing::warn!(
                    error = %err,
                    entry_id = %resolved_id,
                    "Failed to load found_in provenance for rebroadcast editions"
                );
                std::collections::HashMap::new()
            }
        }
    };
    let (
        feed,
        rank_info,
        live_discussions,
        linked_siblings,
        self_in_audio_queue,
        standalone_cue,
        rebroadcast_found_in_map,
    ) = tokio::join!(
        feed_fut,
        resolve_entry_reader_rank_info(service, &detail.item, false),
        live_discussions_fut,
        linked_siblings_fut,
        self_in_audio_queue_fut,
        standalone_cue_fut,
        rebroadcast_found_in_fut,
    );

    let found_in = resolve_reader_group_found_in(
        service,
        &resolved_id,
        &canonical_requested_id,
        &detail,
        &linked_siblings,
        chain.as_ref(),
        &rebroadcast_found_in_map,
    )
    .await;

    let triage_state = detail.item.triage_state();

    let pdf_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Pdf).map(|m| m.id.clone());
    let epub_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Epub).map(|m| m.id.clone());
    let video_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Video).map(|m| m.id.clone());
    let audio_media_id =
        detail.media.iter().find(|m| m.media_type == MediaType::Audio).map(|m| m.id.clone());
    let has_local_pdf = pdf_media_id.is_some();

    let effective_arxiv_id = rank_info
        .arxiv_id
        .clone()
        .or_else(|| extract_arxiv_id(detail.item.url.as_str()).filter(|id| is_valid_arxiv_id(id)));
    let is_paper = detail.item.entry_kind == EntryKind::Paper
        || detail.item.content_type == ContentType::Paper
        || effective_arxiv_id.is_some();

    let mut raw_content_html =
        detail.item.content_html.as_deref().filter(|s| !s.trim().is_empty()).map(ToOwned::to_owned);
    let mut has_abstract_stub = is_paper
        && raw_content_html
            .as_deref()
            .is_some_and(|h| is_abstract_only_paper_html(h, detail.item.summary.as_deref()));
    let has_short_arxiv_teaser = effective_arxiv_id.is_some()
        && !has_abstract_stub
        && raw_content_html
            .as_deref()
            .is_some_and(|h| !has_full_paper_reader_html(h, detail.item.summary.as_deref()));
    let needs_lazy_paper_html =
        raw_content_html.is_none() || has_abstract_stub || has_short_arxiv_teaser;
    let pdf_unextracted = (raw_content_html.is_none() || has_abstract_stub)
        && has_local_pdf
        && requested_view == Some("pdf");
    let can_try_paper_hydration =
        has_local_pdf || (effective_arxiv_id.is_some() && !service.fetcher().is_offline());
    if needs_lazy_paper_html
        && can_try_paper_hydration
        && !pdf_unextracted
        && let Some(extracted) = service
            .enrich()
            .ensure_paper_reader_html(
                &resolved_id,
                effective_arxiv_id.as_deref(),
                Some(&detail.item.title),
                has_abstract_stub || has_short_arxiv_teaser,
            )
            .await
    {
        raw_content_html = Some(extracted);
        has_abstract_stub = false;
    }

    // Never return a legacy abstract-only stub as full `content_html` (which would hide the paper
    // fallback UI and falsely fire short-page auto-read detection). Preserve it as fallback
    // abstract prose for `summary_html` instead.
    let demoted_abstract_html = if has_abstract_stub { raw_content_html.take() } else { None };

    let (selected_raw_html, prose_base_url) = select_richer_prose_html(
        detail.item.entry_kind,
        raw_content_html,
        &detail.item.url,
        &linked_siblings,
    );
    let (selected_raw_html, prose_base_url, notes_fallback) = if let Some(ref c) = chain {
        let sel =
            select_richer_edition_prose_html(&resolved_id, selected_raw_html, prose_base_url, c);
        (sel.html, sel.base_url, sel.fallback_source)
    } else {
        (selected_raw_html, prose_base_url, None)
    };

    let is_epub = detail.item.content_type == ContentType::Epub || epub_media_id.is_some();
    let reading_minutes = if is_paper || is_epub {
        selected_raw_html
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .and_then(estimate_html_reading_minutes)
    } else {
        selected_raw_html
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| detail.item.content_html.as_deref().filter(|s| !s.trim().is_empty()))
            .or_else(|| detail.item.summary.as_deref().filter(|s| !s.trim().is_empty()))
            .and_then(estimate_html_reading_minutes)
    };

    let content_html = render_reader_content_html(
        selected_raw_html,
        prose_base_url,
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
    let title_plain = strip_inline_math_delimiters(&detail.item.title);
    let favicon_candidates = feed.as_ref().map_or_else(
        || resolve_item_favicon_candidates(&detail.item, https_only),
        |f| {
            resolve_web_favicon_candidates(
                f.thumbnail_url.as_deref(),
                f.site_url.as_deref(),
                Some(f.url.as_str()),
                Some(detail.item.url.as_str()),
                https_only,
            )
        },
    );
    let summary_html = if let Some(demoted) = demoted_abstract_html {
        let plain = extract_paragraphs_plain_text(&demoted);
        (!plain.is_empty())
            .then(|| render_summary_paragraphs_html(&plain))
            .flatten()
            .or_else(|| detail.item.summary.as_deref().and_then(render_summary_paragraphs_html))
    } else {
        detail.item.summary.as_deref().and_then(render_summary_paragraphs_html)
    };
    let discussions = merge_item_discussions(&detail.item, &live_discussions);
    let linked_sources =
        build_reader_linked_sources(&detail.item, feed.as_ref(), &linked_siblings, https_only);
    let group_progress = compute_reader_group_progress(
        &detail.item,
        &linked_siblings,
        chain.as_ref(),
        &resolved_id,
        false,
    );
    let audio_resume_progress = compute_reader_group_progress(
        &detail.item,
        &linked_siblings,
        chain.as_ref(),
        &resolved_id,
        true,
    );

    sanitize_item_detail_for_web(&mut detail);
    let mut metadata = detail.metadata.clone();
    let podcast_meta = extract_podcast_metadata_from_value(metadata.as_ref());
    let video_url = detail.item.video_url.clone().or(podcast_meta.video_url);
    let mut audio_source = resolve_audio_source(
        &detail.item,
        feed.as_ref(),
        audio_media_id.as_deref(),
        video_media_id.as_deref(),
        video_url.as_deref(),
        self_in_audio_queue,
        &linked_siblings,
    );
    if let Some(ref mut audio_src) = audio_source
        && audio_src.read_progress < 1.0
    {
        audio_src.read_progress = audio_resume_progress;
    }
    let mut video_source = resolve_video_source_candidate(
        &detail.item,
        feed.as_ref(),
        video_media_id.as_deref(),
        video_url.as_deref(),
        &linked_siblings,
    );
    if let Some(ref mut vs) = video_source
        && let Some(ref vid_feed_id) = vs.feed_id
        && !linked_siblings.is_empty()
    {
        let mut other_feed_ids: Vec<String> = Vec::new();
        if let Some(ref sfid) = detail.item.feed_id
            && sfid != vid_feed_id
        {
            other_feed_ids.push(sfid.clone());
        }
        for sib in &linked_siblings {
            if let Some(ref sfid) = sib.feed_id
                && sfid != vid_feed_id
            {
                other_feed_ids.push(sfid.clone());
            }
        }
        if !other_feed_ids.is_empty() {
            vs.is_static_video = service
                .db()
                .simulcast()
                .is_feed_marked_static_video_for_group(vid_feed_id, &other_feed_ids)
                .await
                .unwrap_or(false);
        }
    }

    let has_direct_video_url = video_url.as_deref().is_some_and(|raw| {
        !url::Url::parse(raw)
            .is_ok_and(|u| roche_core::media_urls::is_youtube_any_host(u.host_str()))
    });
    let has_audio_or_video = detail.item.audio_url.as_deref().is_some_and(|s| !s.trim().is_empty())
        || audio_media_id.is_some()
        || detail.item.content_type == ContentType::Audio
        || has_direct_video_url
        || video_media_id.is_some()
        || video_source.as_ref().is_some_and(|v| v.youtube_video_id.is_some());
    let podcast_transcript_url =
        sanitize_opt_href(podcast_meta.podcastindex_transcript_url.as_deref())
            .filter(|u| u.len() <= roche_core::url_guard::MAX_SYNC_URL_LEN)
            .or_else(|| {
                resolve_linked_transcript_url_fallback(
                    &linked_siblings,
                    audio_source.as_ref().map(|a| a.entry_id.as_str()),
                )
            });

    let mut chapters = if podcast_meta.chapters.is_empty() {
        let fetched_chapters = if !service.fetcher().is_offline()
            && let Some(ch_url) = podcast_meta.podcastindex_chapter_url.as_deref()
        {
            let fetched = crate::ingest::fetch_and_cache_podcast_chapters(
                service.db(),
                &service.fetcher(),
                &resolved_id,
                ch_url,
            )
            .await;
            if !fetched.is_empty()
                && let Some(serde_json::Value::Object(ref mut obj)) = metadata
                && let Ok(val) = serde_json::to_value(&fetched)
            {
                obj.insert("chapters".to_owned(), val);
                detail.metadata.clone_from(&metadata);
            }
            fetched
        } else {
            Vec::new()
        };
        if !fetched_chapters.is_empty() {
            fetched_chapters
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
        }
    } else {
        podcast_meta.chapters
    };
    if chapters.is_empty() && !linked_siblings.is_empty() {
        chapters = resolve_linked_chapters_fallback(
            &linked_siblings,
            audio_source.as_ref().map(|a| a.entry_id.as_str()),
        );
    }
    for chapter in &mut chapters {
        chapter.title = strip_inline_math_delimiters(&chapter.title);
    }

    let feed_title_plain =
        feed.as_ref().and_then(|f| f.title.as_deref()).map(strip_inline_math_delimiters);
    let fetch_error = (content_html.is_none() && summary_html.is_none())
        .then(|| roche_core::fetch_error::extract_fetch_error_from_value(metadata.as_ref()))
        .flatten();
    let epub_position = roche_core::crdt::extract_epub_position_from_value(metadata.as_ref());

    let rebroadcast = chain.as_ref().map(|c| {
        build_reader_rebroadcast_info(c, id, &resolved_id, redirected_to_latest, notes_fallback)
    });
    let standalone_rebroadcast = standalone_cue.map(|cue| ReaderStandaloneRebroadcast {
        cues: parse_rebroadcast_reason_json(&cue.cues_json),
        has_updates: cue.has_updates,
        original_air_hint: cue.original_air_hint,
    });

    Ok(ItemReaderPayload {
        detail,
        feed,
        feed_title_plain,
        title_html,
        title_plain,
        favicon_candidates,
        summary_html,
        content_html,
        reading_minutes,
        triage_state,
        is_consumed: rank_info.is_consumed,
        can_rank: rank_info.can_rank,
        rank_slug: rank_info.rank_slug,
        rank_entry_id: rank_info.rank_entry_id,
        entry_release_year: rank_info.release_year,
        pdf_media_id,
        epub_media_id,
        epub_position,
        video_media_id,
        audio_media_id,
        video_url,
        metadata,
        fetch_error,
        chapters,
        podcast_transcript_url,
        pdf_mode,
        pdf_unextracted,
        discussions,
        found_in,
        linked_sources,
        audio_source,
        video_source,
        group_progress,
        rebroadcast,
        standalone_rebroadcast,
    })
}

pub(in crate::api) async fn item_reader_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<ItemReaderQuery>,
) -> Result<Json<ItemReaderPayload>, ApiError> {
    let requested_view = q.view.as_deref().map(str::trim);
    let requested_edition = q.edition.as_deref().map(str::trim);
    Ok(Json(
        build_item_reader_payload(
            &service,
            &id,
            requested_view,
            requested_edition,
            sec.forwarded_https,
        )
        .await?,
    ))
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
    sec: RequestSecurityContext,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<FetchFullContentRequest>,
) -> Result<Json<ItemReaderPayload>, ApiError> {
    service
        .items()
        .fetch_full_content_with_options(&id, req.undo_auto_finish, req.requeue_non_feed)
        .await?;
    Ok(Json(
        build_item_reader_payload(&service, &id, None, Some("exact"), sec.forwarded_https).await?,
    ))
}

fn see_other_no_referrer(url: &str) -> Option<Response> {
    let val = header::HeaderValue::from_str(url).ok()?;
    let mut resp = StatusCode::SEE_OTHER.into_response();
    resp.headers_mut().insert(header::LOCATION, val);
    resp.headers_mut()
        .insert(header::REFERRER_POLICY, header::HeaderValue::from_static("no-referrer"));
    Some(resp)
}

async fn try_serve_entry_audio(
    service: &RocheService,
    headers: &HeaderMap,
    entry_kind: EntryKind,
    local_audio_media_id: Option<&str>,
    remote_audio_url: Option<&str>,
    local_enclosure_video_media_id: Option<&str>,
    remote_video_url: Option<&str>,
) -> Option<Response> {
    if let Some(mid) = local_audio_media_id
        && let Ok(resp) = http_media::serve_media_stream(service, mid, headers).await
    {
        return Some(resp);
    }
    if let Some(ext_audio) = remote_audio_url.and_then(sanitize_non_local_href)
        && let Some(resp) = see_other_no_referrer(ext_audio)
    {
        return Some(resp);
    }
    if entry_kind == EntryKind::PodcastEpisode {
        if let Some(mid) = local_enclosure_video_media_id
            && let Ok(resp) = http_media::serve_media_stream(service, mid, headers).await
        {
            return Some(resp);
        }
        if let Some(ext_video) = remote_video_url.and_then(sanitize_non_local_href)
            && let Some(resp) = see_other_no_referrer(ext_video)
        {
            return Some(resp);
        }
    }
    None
}

pub(in crate::api) async fn item_audio_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let detail = service.items().get(&id).await?;
    let self_local_audio =
        detail.media.iter().find(|m| m.media_type == MediaType::Audio).map(|m| m.id.as_str());
    let self_local_enclosure_video = detail
        .media
        .iter()
        .find(|m| m.media_type == MediaType::Video && m.id.starts_with("enclosure:"))
        .map(|m| m.id.as_str());
    if let Some(resp) = try_serve_entry_audio(
        &service,
        &headers,
        detail.item.entry_kind,
        self_local_audio,
        detail.item.audio_url.as_deref(),
        self_local_enclosure_video,
        detail.item.video_url.as_deref(),
    )
    .await
    {
        return Ok(resp);
    }

    // Fall back to the resolved linked audio sibling when called with a linked YouTube/Article ID.
    let linked_siblings =
        service.db().simulcast().list_linked_entries(&detail.item.id).await.unwrap_or_default();
    if let Some(audio_src) =
        resolve_audio_source(&detail.item, None, None, None, None, false, &linked_siblings)
        && let Some(sib) = linked_siblings.iter().find(|s| s.entry_id == audio_src.entry_id)
    {
        let sib_enclosure_video =
            sib.video_media_id.as_deref().filter(|mid| mid.starts_with("enclosure:"));
        let sib_direct_video = extract_direct_video_url(sib.video_url.as_deref());
        if let Some(resp) = try_serve_entry_audio(
            &service,
            &headers,
            sib.entry_kind,
            sib.audio_media_id.as_deref(),
            sib.audio_url.as_deref(),
            sib_enclosure_video,
            sib_direct_video.as_deref(),
        )
        .await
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
    rank_slug: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    rank_entry_id: Option<String>,
}

pub(in crate::api) async fn item_finish_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<FinishItemRequest>,
) -> Result<Json<FinishItemResponse>, ApiError> {
    let logged = service.items().finish_reader_item(&id, req.notes.as_deref()).await?;
    let rank_slug =
        service.catalog().rank_target_after_consumption(&logged.entry).await.ok().flatten();
    let rank_entry_id = rank_slug.as_ref().map(|_| logged.entry.id.clone());
    let mut item = service.items().get(&id).await?;
    sanitize_item_detail_for_web(&mut item);
    Ok(Json(FinishItemResponse { item, rank_slug, rank_entry_id }))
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
    let mut item = service.items().get(&id).await?;
    sanitize_item_detail_for_web(&mut item);
    Ok(Json(item))
}

#[cfg(test)]
mod tests {
    use axum::{
        Router,
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::Value;
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::ApiRoutes,
        db::{ContentType, Db, FeedType, NewItem},
        ingest::FeedFetcher,
        service::create_device_token,
    };

    #[derive(Clone)]
    struct DummyReaderFetcher;

    impl FeedFetcher for DummyReaderFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unused")))
        }
    }

    async fn call_json(
        app: &Router,
        method: &str,
        uri: &str,
        auth: &str,
        body: Option<&str>,
    ) -> Value {
        let builder =
            Request::builder().method(method).uri(uri).header(header::AUTHORIZATION, auth);
        let req = match body {
            Some(json_str) => builder
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(json_str.to_owned())),
            None => builder.body(Body::empty()),
        }
        .expect("build request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK, "{method} {uri} returned {}", resp.status());
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.expect("read body");
        serde_json::from_slice(&bytes).expect("parse json")
    }

    fn assert_detail_sanitized(detail: &Value, ctx: &str) {
        assert!(
            detail["video_url"].is_null(),
            "{ctx}: private item.video_url must be stripped, got {:?}",
            detail["video_url"]
        );
        assert!(
            detail["metadata"].get("video_url").is_none(),
            "{ctx}: private metadata.video_url must be stripped, got {:?}",
            detail["metadata"]
        );
        assert_eq!(detail["author"], "Ada & Bob", "{ctx}: author should be plain text");
        assert_eq!(
            detail["feed_title"], "Research O(n) & Notes",
            "{ctx}: feed_title should be plain text"
        );
    }

    #[tokio::test]
    async fn item_mutations_keep_private_video_url_and_markup_sanitized() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "reader-sanitize-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyReaderFetcher);

        let raw_feed_title = "Research $O(n)$ &amp; Notes";
        let feed_url = Url::parse("https://blog.example.com/rss.xml").expect("parse feed url");
        let feed = db
            .feeds()
            .create(FeedType::Rss, &feed_url, Some(raw_feed_title), None)
            .await
            .expect("create feed");
        let item_url = Url::parse("https://blog.example.com/post-1").expect("parse item url");
        let item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Notes on $O(n)$",
                url: &item_url,
                author: Some("<i>Ada</i> &amp; Bob"),
                published_at: None,
                summary: Some("Summary"),
                content_type: ContentType::Video,
            })
            .await
            .expect("create item");

        sqlx::query(
            "UPDATE entries SET metadata_json = '{\"video_url\":\"http://127.0.0.1:8080/private.mp4\"}' WHERE id = ?",
        )
        .bind(&item.id)
        .execute(db.pool())
        .await
        .expect("inject private video_url");

        let reader_json =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", item.id), &auth, None).await;
        assert!(reader_json.get("video_url").is_none());
        assert_eq!(reader_json["feed"]["title"], raw_feed_title);
        assert_eq!(reader_json["feed_title_plain"], "Research O(n) & Notes");
        assert_detail_sanitized(&reader_json["detail"], "reader_get");

        let finish_json = call_json(
            &app,
            "POST",
            &format!("/api/v1/items/{}/finish", item.id),
            &auth,
            Some("{}"),
        )
        .await;
        assert_detail_sanitized(&finish_json["item"], "item_finish_post");

        let unfinish_json = call_json(
            &app,
            "POST",
            &format!("/api/v1/items/{}/unfinish", item.id),
            &auth,
            Some("{\"requeue\":false}"),
        )
        .await;
        assert_detail_sanitized(&unfinish_json, "item_unfinish_post");

        let tag_json = call_json(
            &app,
            "POST",
            &format!("/api/v1/items/{}/tags", item.id),
            &auth,
            Some("{\"name\":\"systems\"}"),
        )
        .await;
        assert_detail_sanitized(&tag_json, "items_add_tag");

        let unarchive_json =
            call_json(&app, "POST", &format!("/api/v1/items/{}/mark-new", item.id), &auth, None)
                .await;
        assert_detail_sanitized(&unarchive_json, "items_unarchive");
    }

    #[derive(Clone)]
    struct ArxivHtml5ReaderFetcher;

    impl FeedFetcher for ArxivHtml5ReaderFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let s = url.as_str().to_owned();
            async move {
                if s == "https://arxiv.org/html/2612.32252" {
                    Ok(concat!(
                        r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
                        r#"<article class="ltx_document"><h1>Riemann-8K</h1><section><h2>1 Introduction</h2>"#,
                        r#"<p>We introduce Riemann-8K, a formal reasoning benchmark derived from a large Lean library with thousands of verified intermediate goals and tactics for theorem provers.</p>"#,
                        r#"<p>Evaluation across four public benchmarks shows substantial improvements in pass@1 and pass@4 accuracy for open-weight models trained on verified demonstrations.</p>"#,
                        r#"</section></article></body></html>"#,
                    )
                    .to_owned())
                } else if s == "https://arxiv.org/html/2401.99999" {
                    Ok("<html><body>HTML is not available for this paper.</body></html>".to_owned())
                } else {
                    Err(anyhow::anyhow!("unexpected url: {s}"))
                }
            }
        }
    }

    const LEGACY_ARXIV_ABSTRACT: &str = "In November 2026, a formal proof library spanning more than 17 million lines of Lean was released with complexity $x < y$. Replaying a proof up to a chosen step recovers both the goal and the facts available to prove it. We turn intermediate theorems into verified training demonstrations and evaluate three open-weight models across four public benchmarks.";

    async fn seed_legacy_arxiv_abstract_paper(db: &Db, raw_url: &str, title: &str) -> String {
        let truncated_summary = roche_core::html::HtmlSanitizer::plain_text_truncate(
            LEGACY_ARXIV_ABSTRACT,
            roche_core::html::MAX_SUMMARY_CHARS,
        );
        let url = Url::parse(raw_url).expect("valid url");
        let item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title,
                url: &url,
                author: Some("Ada Lovelace"),
                published_at: None,
                summary: Some(&truncated_summary),
                content_type: ContentType::Paper,
            })
            .await
            .expect("create paper");
        db.items()
            .save_extracted_content_html_if_empty(
                &item.id,
                &format!("<p>{LEGACY_ARXIV_ABSTRACT}</p>"),
            )
            .await
            .expect("seed legacy abstract stub");
        item.id
    }

    #[tokio::test]
    async fn test_arxiv_reader_upgrades_legacy_abstract_stub_to_html5() {
        let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
        let token =
            create_device_token(db.auth(), "arxiv-reader-upgrade", 32).await.expect("device token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, ArxivHtml5ReaderFetcher);

        let item_id =
            seed_legacy_arxiv_abstract_paper(&db, "https://arxiv.org/abs/2612.32252", "Riemann-8K")
                .await;

        let upgraded_json =
            call_json(&app, "GET", &format!("/api/v1/items/{item_id}/reader"), &auth, None).await;
        let upgraded_html = upgraded_json["content_html"].as_str().expect("full HTML5 content");
        assert!(upgraded_html.contains("1 Introduction"), "got: {upgraded_html}");
        assert!(upgraded_json["pdf_media_id"].is_null());
        let persisted = db.items().get(&item_id).await.expect("db get").expect("exists");
        let persisted_html = persisted.content_html.as_deref().expect("persisted html5");
        assert!(persisted_html.contains("1 Introduction"));
    }

    #[tokio::test]
    async fn test_arxiv_reader_demotes_unavailable_abstract_stub() {
        let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
        let token =
            create_device_token(db.auth(), "arxiv-reader-demote", 32).await.expect("device token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, ArxivHtml5ReaderFetcher);

        let item_id = seed_legacy_arxiv_abstract_paper(
            &db,
            "https://arxiv.org/abs/2401.99999",
            "Legacy Paper",
        )
        .await;

        let fallback_json =
            call_json(&app, "GET", &format!("/api/v1/items/{item_id}/reader"), &auth, None).await;
        assert!(
            fallback_json["content_html"].is_null(),
            "abstract-only paper stub must not be returned as content_html"
        );
        assert!(
            fallback_json["reading_minutes"].is_null(),
            "abstract-only paper must not report bogus reading_minutes"
        );
        let summary_html =
            fallback_json["summary_html"].as_str().expect("untruncated abstract in summary_html");
        assert!(summary_html.contains("four public benchmarks"));
        assert!(
            summary_html.contains("<math"),
            "demoted abstract summary_html must preserve inline LaTeX MathML: {summary_html}"
        );
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines, clippy::unwrap_used)]
    async fn test_reader_fetches_and_caches_podcast_json_chapters_and_exposes_transcript_url() {
        use std::sync::{
            Arc,
            atomic::{AtomicUsize, Ordering},
        };

        #[derive(Clone)]
        struct ChaptersMockFetcher {
            chapter_hits: Arc<AtomicUsize>,
            failing_hits: Arc<AtomicUsize>,
            empty_count: Arc<AtomicUsize>,
        }

        impl FeedFetcher for ChaptersMockFetcher {
            fn fetch_feed(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                match url.as_str() {
                    "https://chapters.example.com/ep1.json"
                    | "https://chapters.example.com/ep2-fixed.json" => {
                        self.chapter_hits.fetch_add(1, Ordering::SeqCst);
                        std::future::ready(Ok(r#"{
                            "version": "1.2.0",
                            "chapters": [
                                {"startTime": 0, "title": "Intro"},
                                {"startTime": 125.5, "title": "Deep Dive", "url": "https://show.example.com/notes"},
                                {"startTime": 200, "title": "Hidden Ad", "toc": false}
                            ]
                        }"#
                        .to_owned()))
                    }
                    "https://chapters.example.com/empty.json" => {
                        self.empty_count.fetch_add(1, Ordering::SeqCst);
                        std::future::ready(Ok(r#"{"version":"1.2.0","chapters":[]}"#.to_owned()))
                    }
                    _ => {
                        self.failing_hits.fetch_add(1, Ordering::SeqCst);
                        std::future::ready(Err(anyhow::anyhow!("unreachable: {url}")))
                    }
                }
            }
        }

        let db = Db::connect("sqlite::memory:").await.expect("in-memory db");
        let token =
            create_device_token(db.auth(), "podcast-2-reader", 32).await.expect("device token");
        let auth = format!("Bearer {token}");
        let chapter_calls = Arc::new(AtomicUsize::new(0));
        let failing_calls = Arc::new(AtomicUsize::new(0));
        let empty_calls = Arc::new(AtomicUsize::new(0));
        let app = ApiRoutes::router_with_fetcher(
            &db,
            ChaptersMockFetcher {
                chapter_hits: Arc::clone(&chapter_calls),
                failing_hits: Arc::clone(&failing_calls),
                empty_count: Arc::clone(&empty_calls),
            },
        );

        let feed_url = Url::parse("https://show.example.com/podcast.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Podcast, &feed_url, Some("Pod 2.0"), None).await.unwrap();

        // 1. Episode with external podcastindex_chapter_url + public podcastindex_transcript_url
        let ep1_url = Url::parse("https://show.example.com/ep/1").unwrap();
        let ep1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Episode 1",
                url: &ep1_url,
                author: Some("Host"),
                published_at: None,
                summary: Some("Show notes"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
            .bind(
                serde_json::json!({
                    "podcastindex_chapter_url": "https://chapters.example.com/ep1.json",
                    "podcastindex_transcript_url": "https://transcripts.example.com/ep1.vtt",
                    "podcastindex_transcript_type": "text/vtt"
                })
                .to_string(),
            )
            .bind(&ep1.id)
            .execute(db.pool())
            .await
            .unwrap();

        let first =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep1.id), &auth, None).await;
        assert_eq!(chapter_calls.load(Ordering::SeqCst), 1);
        assert_eq!(first["podcast_transcript_url"], "https://transcripts.example.com/ep1.vtt");
        let ch1 = first["chapters"].as_array().expect("fetched chapters");
        assert_eq!(ch1.len(), 2, "toc:false chapter must be omitted");
        assert_eq!(ch1[0]["title"], "Intro");
        assert_eq!(ch1[0]["start_ms"], 0);
        assert_eq!(ch1[1]["title"], "Deep Dive");
        assert_eq!(ch1[1]["start_ms"], 125_500);
        assert_eq!(ch1[1]["link"], "https://show.example.com/notes");

        // Second reader open MUST serve cached chapters from DB with ZERO network calls!
        let second =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep1.id), &auth, None).await;
        assert_eq!(chapter_calls.load(Ordering::SeqCst), 1, "second open must hit DB cache");
        assert_eq!(second["chapters"].as_array().unwrap().len(), 2);

        // 2. Unreachable chapter URL falls back cleanly to show-notes timestamps, negative-caches
        //    so a second open makes ZERO additional upstream calls, retries immediately when the
        //    chapter URL changes, and strips SSRF transcript URLs.
        let ep2_url = Url::parse("https://show.example.com/ep/2").unwrap();
        let ep2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Episode 2",
                url: &ep2_url,
                author: Some("Host"),
                published_at: None,
                summary: Some("00:00 Welcome\n05:30 Main Topic"),
                content_type: ContentType::Audio,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
            .bind(
                serde_json::json!({
                    "podcastindex_chapter_url": "https://unreachable.example.com/missing.json",
                    "podcastindex_transcript_url": "http://127.0.0.1/private-transcript.vtt"
                })
                .to_string(),
            )
            .bind(&ep2.id)
            .execute(db.pool())
            .await
            .unwrap();

        let fallback =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep2.id), &auth, None).await;
        assert_eq!(failing_calls.load(Ordering::SeqCst), 1);
        assert!(
            fallback.get("podcast_transcript_url").is_none(),
            "SSRF transcript URL must never be surfaced: {:?}",
            fallback.get("podcast_transcript_url")
        );
        let fallback_ch = fallback["chapters"].as_array().expect("show-notes fallback chapters");
        assert_eq!(fallback_ch.len(), 2);
        assert_eq!(fallback_ch[0]["title"], "Welcome");
        assert_eq!(fallback_ch[1]["title"], "Main Topic");

        // Opening ep2 a second time hits negative-cache cooldown -> still only 1 upstream fetch!
        let fallback_second =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep2.id), &auth, None).await;
        assert_eq!(
            failing_calls.load(Ordering::SeqCst),
            1,
            "negative-cache cooldown must suppress repeat fetches for failing chapter URL"
        );
        assert_eq!(fallback_second["chapters"].as_array().unwrap().len(), 2);

        // Empty `{"chapters":[]}` JSON payload ALSO negative-caches across repeat opens.
        sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
            .bind(
                serde_json::json!({
                    "podcastindex_chapter_url": "https://chapters.example.com/empty.json"
                })
                .to_string(),
            )
            .bind(&ep2.id)
            .execute(db.pool())
            .await
            .unwrap();
        let _ =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep2.id), &auth, None).await;
        let _ =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep2.id), &auth, None).await;
        assert_eq!(
            empty_calls.load(Ordering::SeqCst),
            1,
            "empty chapters JSON must also cool down across repeat opens"
        );

        // Updating `podcastindex_chapter_url` to a new valid URL bypasses the old URL's cooldown
        // immediately and caches the newly fetched chapters.
        sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
            .bind(
                serde_json::json!({
                    "podcastindex_chapter_url": "https://chapters.example.com/ep2-fixed.json"
                })
                .to_string(),
            )
            .bind(&ep2.id)
            .execute(db.pool())
            .await
            .unwrap();
        let fixed =
            call_json(&app, "GET", &format!("/api/v1/items/{}/reader", ep2.id), &auth, None).await;
        assert_eq!(chapter_calls.load(Ordering::SeqCst), 2);
        assert_eq!(fixed["chapters"][0]["title"], "Intro");
    }
}
