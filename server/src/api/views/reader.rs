use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use roche_core::{
    identity::canonicalize_sync_url,
    math::{render_inline_math_html, strip_inline_math_delimiters},
};
use serde::{Deserialize, Serialize};

use super::{
    links::{discussion_link_label, sanitize_non_local_href},
    render_reader_content_html, resolve_entry_reader_rank_info, resolve_item_favicon_candidates,
    resolve_web_favicon_candidates, sanitize_item_detail_for_web,
};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemPath, ProblemQuery},
        http_auth::RequestSecurityContext,
        http_media,
    },
    content::{estimate_html_reading_minutes, render_summary_paragraphs_html},
    db::{Feed, Item, LiveBoardDiscussion},
    domain::{ContentType, EntryKind, EntryTriageState, MediaType},
    feeds::{
        PodcastChapter, extract_podcast_metadata_from_value, parse_chapters_from_episode_notes,
    },
    service::{ItemDetail, RocheService},
};

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ItemReaderQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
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
    #[serde(skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    fetch_error: Option<roche_core::fetch_error::ArticleFetchError>,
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
        out.push(ReaderDiscussionLink {
            label: discussion_link_label(disc),
            url: safe_href.to_owned(),
        });
    }
    out
}

#[allow(clippy::too_many_lines)]
async fn build_item_reader_payload(
    service: &Arc<RocheService>,
    id: &str,
    requested_view: Option<&str>,
    https_only: bool,
) -> Result<ItemReaderPayload, ApiError> {
    let mut detail = service.items().get(id).await?;
    let feed_fut = async {
        match detail.item.feed_id.as_deref() {
            Some(fid) => service.feeds().get(fid).await.ok(),
            None => None,
        }
    };
    let live_discussions_fut = async {
        service
            .boards()
            .find_live_discussions_for_entry(id, Some(detail.item.url.as_str()))
            .await
            .unwrap_or_default()
    };
    let (feed, rank_info, live_discussions) = tokio::join!(
        feed_fut,
        resolve_entry_reader_rank_info(service, &detail.item, false),
        live_discussions_fut,
    );

    let triage_state = detail.item.triage_state();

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
    let summary_html = detail.item.summary.as_deref().and_then(render_summary_paragraphs_html);
    let discussions = merge_item_discussions(&detail.item, &live_discussions);

    sanitize_item_detail_for_web(&mut detail);
    let metadata = detail.metadata.clone();
    let podcast_meta = extract_podcast_metadata_from_value(metadata.as_ref());
    let video_url = detail.item.video_url.clone().or(podcast_meta.video_url);
    let has_direct_video_url = video_url.as_deref().is_some_and(|raw| {
        !url::Url::parse(raw)
            .is_ok_and(|u| roche_core::media_urls::is_youtube_any_host(u.host_str()))
    });
    let has_audio_or_video = detail.item.audio_url.as_deref().is_some_and(|s| !s.trim().is_empty())
        || audio_media_id.is_some()
        || detail.item.content_type == ContentType::Audio
        || has_direct_video_url
        || video_media_id.is_some();
    let mut chapters = if !podcast_meta.chapters.is_empty() {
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
    for chapter in &mut chapters {
        chapter.title = strip_inline_math_delimiters(&chapter.title);
    }

    let feed_title_plain =
        feed.as_ref().and_then(|f| f.title.as_deref()).map(strip_inline_math_delimiters);
    let fetch_error = (content_html.is_none() && summary_html.is_none())
        .then(|| roche_core::fetch_error::extract_fetch_error_from_value(metadata.as_ref()))
        .flatten();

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
        entry_release_year: rank_info.release_year,
        entry_arxiv_id: rank_info.arxiv_id,
        pdf_media_id,
        video_media_id,
        audio_media_id,
        video_url,
        metadata,
        fetch_error,
        chapters,
        pdf_mode,
        pdf_unextracted,
        discussions,
    })
}

pub(in crate::api) async fn item_reader_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<ItemReaderQuery>,
) -> Result<Json<ItemReaderPayload>, ApiError> {
    let requested_view = q.view.as_deref().map(str::trim);
    Ok(Json(build_item_reader_payload(&service, &id, requested_view, sec.forwarded_https).await?))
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
    Ok(Json(build_item_reader_payload(&service, &id, None, sec.forwarded_https).await?))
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
    let mut item = service.items().get(&id).await?;
    sanitize_item_detail_for_web(&mut item);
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
}
