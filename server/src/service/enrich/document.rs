use std::{
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use roche_core::{
    UtcDateTime,
    document_meta::{ExtractedDocumentMetadata, is_placeholder_entry_title, normalize_doi},
    feeds::{format_strict_plain_text_description_html, parse_youtube_watch_metadata},
    fetch_error::{ArticleFetchError, ArticleFetchErrorKind, format_bot_challenge_message},
    html::{HtmlSanitizer, MAX_SUMMARY_CHARS},
};
use url::Url;

use crate::{
    content::{
        HttpFetchError, TextFetcher,
        document::{
            discover_pdf_metadata_from_bytes, fetch_arxiv_atom_record, fetch_arxiv_html5,
            inspect_epub_shared_bytes, lookup_external_document_metadata,
            seed_identifiers_from_url, store_cover_thumbnail_if_missing, truncate_doc_summary,
        },
        extract_reflowed_pdf_html, is_valid_pdf_bytes, resolve_epub_url, resolve_pdf_url,
    },
    db::EntryDetailView,
    domain::{ContentType, EntryKind, MediaType},
    ingest::{FeedFetcher, FeedIngester},
    service::{ArticleSnapshotError, RocheService},
    util::{
        clock::now_utc,
        media_urls::{canonical_youtube_watch_url, extract_arxiv_id, extract_youtube_video_id},
        url_guard::{sanitize_upstream_error, validate_public_url},
    },
};

const MAX_PDF_READ_BYTES: u64 = 50 * 1024 * 1024;

/// Controls whether background enrichment fetches the target HTML page and whether extracted
/// body/description HTML should be persisted into `entry_content`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HtmlEnrichPolicy {
    Skip,
    MetadataOnly,
    VideoMetadata,
    FullSnapshot,
}

/// Parameters for background enrichment of a newly saved or board-promoted item.
#[derive(Debug, Clone, Copy)]
pub struct SavedItemBackgroundEnrichSpec<'a> {
    pub item_id: &'a str,
    pub item_url: &'a Url,
    pub content_type: ContentType,
    pub arxiv_id: Option<&'a str>,
    pub html_policy: HtmlEnrichPolicy,
    pub lookup_doi_via_enricher: bool,
    pub run_media_ingest: bool,
}

/// Returns `true` when opening an entry page should automatically trigger background document
/// metadata discovery (e.g. a Paper whose title is still a PDF filename/URL or missing authors
/// and abstract, and has not been explicitly edited by the user).
#[must_use]
pub fn should_auto_enrich_document(detail: &EntryDetailView) -> bool {
    let entry = &detail.entry;
    if entry.kind != EntryKind::Paper {
        return false;
    }
    if roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&entry.metadata)).is_some() {
        return false;
    }
    let title_placeholder = is_placeholder_entry_title(&entry.title, entry.url.as_deref());
    let missing_authors = entry.creators.is_empty();
    let missing_summary = entry.summary.as_deref().map(str::trim).is_none_or(str::is_empty);
    let missing_date = entry.published_at.is_none() && entry.release_year.is_none();
    if !(title_placeholder || (missing_authors && (missing_summary || missing_date))) {
        return false;
    }
    has_document_enrichment_source(detail)
}

/// Returns `true` when the entry supports explicit on-demand "Refresh Metadata" discovery.
#[must_use]
pub fn can_refresh_document_metadata(detail: &EntryDetailView) -> bool {
    matches!(detail.entry.kind, EntryKind::Paper | EntryKind::Article | EntryKind::Book)
        && has_document_enrichment_source(detail)
}

fn has_document_enrichment_source(detail: &EntryDetailView) -> bool {
    let entry = &detail.entry;
    entry.url.as_deref().map(str::trim).is_some_and(|u| !u.is_empty())
        || entry.identifier("doi").is_some()
        || entry.identifier("arxiv").is_some()
        || entry.identifier("isbn").is_some()
        || entry.identifier("doc_sha256").is_some()
}

async fn apply_youtube_watch_html_enrichment(
    service: &RocheService,
    item_id: &str,
    fetch_url: &Url,
    raw_html: String,
    persist_desc_html: bool,
) {
    let base_url = fetch_url.clone();
    let Ok((doc_meta, thumb, body_html, duration_secs)) = tokio::task::spawn_blocking(move || {
        let snapshot = HtmlSanitizer::extract_snapshot_with_base(&raw_html, Some(&base_url));
        let yt_meta = parse_youtube_watch_metadata(&raw_html, &base_url);
        let formatted_desc = yt_meta
            .description
            .as_deref()
            .map(format_strict_plain_text_description_html)
            .filter(|h| !h.trim().is_empty());
        let yt_summary = formatted_desc
            .as_deref()
            .map(|h| HtmlSanitizer::plain_text_excerpt_from_clean(h, MAX_SUMMARY_CHARS))
            .filter(|s| !s.trim().is_empty());
        let authors = yt_meta.author.map_or(snapshot.authors, |a| vec![a]);
        let doc_meta = ExtractedDocumentMetadata {
            title: yt_meta.title.or(snapshot.title),
            authors,
            published_at: snapshot.published_at,
            release_year: snapshot.release_year,
            summary: yt_summary.or(snapshot.summary),
            doi: None,
            arxiv_id: None,
            isbn: None,
        };
        let thumb = yt_meta.thumbnail_url.or(snapshot.thumbnail_url);
        let body = persist_desc_html.then_some(formatted_desc).flatten();
        (doc_meta, thumb, body, yt_meta.duration_secs)
    })
    .await
    else {
        return;
    };

    let _ = service
        .db
        .items()
        .apply_document_enrichment(
            item_id,
            &doc_meta,
            thumb.as_deref(),
            body_html.as_deref(),
            false,
        )
        .await;
    if let Some(duration) = duration_secs {
        let _ = service
            .db
            .media()
            .upsert_video_metadata(item_id, Some(fetch_url.as_str()), duration)
            .await;
    }
}

async fn apply_general_html_enrichment(
    service: &RocheService,
    spec: &SavedItemBackgroundEnrichSpec<'_>,
    fetch_url: &Url,
    raw_html: String,
) {
    let base_url = fetch_url.clone();
    let Ok(snapshot) = tokio::task::spawn_blocking(move || {
        HtmlSanitizer::extract_snapshot_with_base(&raw_html, Some(&base_url))
    })
    .await
    else {
        return;
    };
    let body_html = (spec.html_policy == HtmlEnrichPolicy::FullSnapshot)
        .then_some(snapshot.content_html.as_str())
        .filter(|h| !h.trim().is_empty());
    let mut doc_meta = ExtractedDocumentMetadata {
        title: snapshot.title,
        authors: snapshot.authors,
        published_at: snapshot.published_at,
        release_year: snapshot.release_year,
        summary: snapshot.summary,
        doi: snapshot.doi,
        arxiv_id: None,
        isbn: snapshot.isbn,
    };
    if spec.lookup_doi_via_enricher
        && doc_meta.doi.is_some()
        && let Some(client) = service.artist_enricher.active_http_client()
    {
        lookup_external_document_metadata(&mut doc_meta, client).await;
    }
    let _ = service
        .db
        .items()
        .apply_document_enrichment(
            spec.item_id,
            &doc_meta,
            snapshot.thumbnail_url.as_deref(),
            body_html,
            false,
        )
        .await;
    if spec.html_policy == HtmlEnrichPolicy::FullSnapshot
        && body_html.is_none()
        && doc_meta.summary.is_none()
    {
        let unextractable = ArticleFetchError {
            kind: ArticleFetchErrorKind::Unextractable,
            message: "Could not extract readable article content from the original page".to_owned(),
            status: None,
            provider: None,
            at: Some(now_utc().to_rfc3339_secs()),
        };
        let _ = service.db.items().record_fetch_error(spec.item_id, &unextractable).await;
    }
}

/// Classifies an upstream HTML fetch error into a sanitized [`ArticleFetchError`] suitable for
/// persisting on an entry. Returns `None` for non-article responses (PDF/binary) or intentional
/// offline-mode blocks.
#[must_use]
pub fn classify_html_fetch_error(
    err: &anyhow::Error,
    now: UtcDateTime,
) -> Option<ArticleFetchError> {
    let at = Some(now.to_rfc3339_secs());
    for cause in err.chain() {
        if let Some(fetch_err) = cause.downcast_ref::<HttpFetchError>() {
            match fetch_err {
                HttpFetchError::OfflineModeBlocked { .. }
                | HttpFetchError::BinaryHtmlResponse { .. } => return None,
                HttpFetchError::DisallowedContentType { .. }
                    if fetch_err.is_pdf_content_type() || fetch_err.is_epub_content_type() =>
                {
                    return None;
                }
                HttpFetchError::BotChallenge { status, provider } => {
                    return Some(ArticleFetchError {
                        kind: ArticleFetchErrorKind::BotChallenge,
                        message: format_bot_challenge_message(provider.as_deref()),
                        status: Some(status.as_u16()),
                        provider: provider.clone(),
                        at,
                    });
                }
                HttpFetchError::HttpStatus { status } => {
                    return Some(ArticleFetchError {
                        kind: ArticleFetchErrorKind::HttpStatus,
                        message: format!("Upstream server returned HTTP {}", status.as_u16()),
                        status: Some(status.as_u16()),
                        provider: None,
                        at,
                    });
                }
                HttpFetchError::Transport(req_err) => {
                    if req_err.is_timeout() {
                        return Some(ArticleFetchError {
                            kind: ArticleFetchErrorKind::Timeout,
                            message: "Upstream request timed out".to_owned(),
                            status: None,
                            provider: None,
                            at,
                        });
                    }
                    if let Some(status) = req_err.status() {
                        return Some(ArticleFetchError {
                            kind: ArticleFetchErrorKind::HttpStatus,
                            message: format!("Upstream server returned HTTP {}", status.as_u16()),
                            status: Some(status.as_u16()),
                            provider: None,
                            at,
                        });
                    }
                }
                HttpFetchError::TimedOut => {
                    return Some(ArticleFetchError {
                        kind: ArticleFetchErrorKind::Timeout,
                        message: "Upstream request timed out".to_owned(),
                        status: None,
                        provider: None,
                        at,
                    });
                }
                HttpFetchError::BlockedUrl(_)
                | HttpFetchError::DisallowedContentType { .. }
                | HttpFetchError::ContentLengthExceeded { .. }
                | HttpFetchError::BodyLimitExceeded { .. }
                | HttpFetchError::InvalidPdfMagic { .. }
                | HttpFetchError::InvalidEpubMagic { .. }
                | HttpFetchError::InvalidHeader { .. }
                | HttpFetchError::UnsupportedContentEncoding { .. }
                | HttpFetchError::DecompressionFailed { .. }
                | HttpFetchError::RedirectFailed { .. } => {}
            }
        }
    }
    Some(ArticleFetchError {
        kind: ArticleFetchErrorKind::Network,
        message: sanitize_upstream_error(err),
        status: None,
        provider: None,
        at,
    })
}

/// Classifies an [`ArticleSnapshotError`] from full-article extraction into a sanitized
/// [`ArticleFetchError`] suitable for persisting on an empty entry.
#[must_use]
pub fn classify_snapshot_error_for_entry(
    err: &ArticleSnapshotError,
    now: UtcDateTime,
) -> Option<ArticleFetchError> {
    let at = Some(now.to_rfc3339_secs());
    match err {
        ArticleSnapshotError::Pdf | ArticleSnapshotError::Binary => None,
        ArticleSnapshotError::BotChallenge { status, provider } => Some(ArticleFetchError {
            kind: ArticleFetchErrorKind::BotChallenge,
            message: format_bot_challenge_message(provider.as_deref()),
            status: Some(*status),
            provider: provider.clone(),
            at,
        }),
        ArticleSnapshotError::Timeout => Some(ArticleFetchError {
            kind: ArticleFetchErrorKind::Timeout,
            message: "Timed out fetching original article".to_owned(),
            status: None,
            provider: None,
            at,
        }),
        ArticleSnapshotError::Unextractable => Some(ArticleFetchError {
            kind: ArticleFetchErrorKind::Unextractable,
            message: "Could not extract readable article content from the original page".to_owned(),
            status: None,
            provider: None,
            at,
        }),
        ArticleSnapshotError::FetchFailed(inner) => classify_html_fetch_error(inner, now),
    }
}

/// Shared background enrichment workflow for manually saved items and board-promoted items:
enum HtmlEnrichOutcome {
    Continue { fetched_youtube_watch_html: bool },
    HandledAsEpub,
}

async fn run_background_html_enrichment(
    service: &RocheService,
    spec: &SavedItemBackgroundEnrichSpec<'_>,
) -> HtmlEnrichOutcome {
    if spec.html_policy == HtmlEnrichPolicy::Skip || spec.arxiv_id.is_some() {
        return HtmlEnrichOutcome::Continue { fetched_youtube_watch_html: false };
    }
    let is_youtube_video = spec.content_type == ContentType::Video
        && extract_youtube_video_id(spec.item_url).is_some();
    let fetch_url = if is_youtube_video {
        canonical_youtube_watch_url(spec.item_url).unwrap_or_else(|| spec.item_url.clone())
    } else {
        spec.item_url.clone()
    };

    match tokio::time::timeout(Duration::from_secs(10), service.fetcher.fetch_html(&fetch_url))
        .await
    {
        Ok(Ok(Some(raw_html))) => {
            if is_youtube_video {
                apply_youtube_watch_html_enrichment(
                    service,
                    spec.item_id,
                    &fetch_url,
                    raw_html,
                    spec.html_policy == HtmlEnrichPolicy::VideoMetadata,
                )
                .await;
                return HtmlEnrichOutcome::Continue { fetched_youtube_watch_html: true };
            }
            apply_general_html_enrichment(service, spec, &fetch_url, raw_html).await;
        }
        Ok(Ok(None)) => {}
        Ok(Err(e)) => {
            let is_epub_upstream = e.chain().any(|cause| {
                cause
                    .downcast_ref::<HttpFetchError>()
                    .is_some_and(HttpFetchError::is_epub_content_type)
            });
            if is_epub_upstream {
                let ctx = service.media_ingest_context();
                FeedIngester::ingest_epub_media(&ctx, spec.item_id, &fetch_url).await;
                return HtmlEnrichOutcome::HandledAsEpub;
            }
            tracing::warn!(url = %fetch_url, error = %e, "Failed to fetch HTML snapshot in background");
            if spec.html_policy == HtmlEnrichPolicy::FullSnapshot
                && let Some(fetch_err) = classify_html_fetch_error(&e, now_utc())
            {
                let _ = service.db.items().record_fetch_error(spec.item_id, &fetch_err).await;
            }
        }
        Err(_) => {
            tracing::warn!(url = %fetch_url, "Timed out fetching HTML snapshot in background");
            if spec.html_policy == HtmlEnrichPolicy::FullSnapshot {
                let timeout_err = ArticleFetchError {
                    kind: ArticleFetchErrorKind::Timeout,
                    message: "Timed out fetching original article".to_owned(),
                    status: None,
                    provider: None,
                    at: Some(now_utc().to_rfc3339_secs()),
                };
                let _ = service.db.items().record_fetch_error(spec.item_id, &timeout_err).await;
            }
        }
    }
    HtmlEnrichOutcome::Continue { fetched_youtube_watch_html: false }
}

/// Runs post-save background enrichment for an item:
/// 1. Queries the arXiv Atom API when `spec.arxiv_id` is present and valid.
/// 2. Optionally fetches and sanitizes an HTML snapshot (with optional Crossref DOI lookup).
/// 3. Optionally downloads and caches item media (PDF, EPUB, audio, thumbnails).
pub async fn enrich_saved_item_in_background(
    service: &RocheService,
    spec: SavedItemBackgroundEnrichSpec<'_>,
) {
    if let Some(aid) = spec.arxiv_id
        && let Ok(Some(record)) = tokio::time::timeout(
            Duration::from_secs(10),
            fetch_arxiv_atom_record(aid, &service.fetcher),
        )
        .await
    {
        let _ = service
            .db
            .items()
            .apply_background_enrichment(
                spec.item_id,
                record.metadata.title.as_deref(),
                &record.metadata.authors,
                record.metadata.published_at,
                record.metadata.summary.as_deref(),
                None,
                None,
            )
            .await;
    }

    let fetched_youtube_watch_html = match run_background_html_enrichment(service, &spec).await {
        HtmlEnrichOutcome::Continue { fetched_youtube_watch_html } => fetched_youtube_watch_html,
        HtmlEnrichOutcome::HandledAsEpub => return,
    };

    if spec.run_media_ingest {
        let ctx = service.media_ingest_context();
        if fetched_youtube_watch_html {
            FeedIngester::ingest_item_media_without_youtube_meta(
                &ctx,
                spec.item_id,
                spec.content_type,
                spec.item_url,
            )
            .await;
        } else {
            FeedIngester::ingest_item_media(&ctx, spec.item_id, spec.content_type, spec.item_url)
                .await;
        }
    } else if let Some(aid) = spec.arxiv_id
        && !service.fetcher.is_offline()
        && let Ok(Some(arxiv_html)) =
            tokio::time::timeout(Duration::from_secs(12), fetch_arxiv_html5(aid, &service.fetcher))
                .await
    {
        let _ = service.db.items().save_paper_reader_html(spec.item_id, &arxiv_html, true).await;
    }
}

async fn inspect_document_sources<M: TextFetcher>(
    service: &RocheService,
    detail: &EntryDetailView,
    parsed_url: Option<&Url>,
    preserve_existing_cover: bool,
    fetcher: Option<&M>,
    meta: &mut ExtractedDocumentMetadata,
) -> (bool, bool) {
    let entry_id = detail.entry.id.as_str();
    let mut inspected_epub =
        inspect_local_cached_epub(service, entry_id, preserve_existing_cover, meta).await;
    let mut inspected_pdf = if inspected_epub {
        false
    } else {
        inspect_local_cached_pdf(service, entry_id, detail.entry.url.as_deref(), meta).await
    };
    if !inspected_epub
        && !inspected_pdf
        && fetcher.is_some()
        && let Some(url) = parsed_url
    {
        if detail.entry.kind == EntryKind::Paper {
            inspected_pdf = fetch_and_inspect_remote_pdf(service, entry_id, url, meta).await;
        } else if detail.entry.kind == EntryKind::Book {
            inspected_epub = fetch_and_inspect_remote_epub(
                service,
                entry_id,
                url,
                preserve_existing_cover,
                meta,
            )
            .await;
        }
    }
    (inspected_epub, inspected_pdf)
}

async fn resolve_paper_html_if_needed<M: TextFetcher>(
    service: &RocheService,
    entry_id: &str,
    entry_kind: EntryKind,
    fallback_title: &str,
    force_refresh: bool,
    meta: &ExtractedDocumentMetadata,
    fetcher: Option<&M>,
) -> Option<String> {
    if entry_kind != EntryKind::Paper {
        return None;
    }
    let already_has_full = !force_refresh
        && service.db.items().get(entry_id).await.ok().flatten().is_some_and(|existing| {
            existing.content_html.as_deref().is_some_and(|h| {
                roche_core::html::has_full_paper_reader_html(h, existing.summary.as_deref())
            })
        });
    if already_has_full {
        return None;
    }
    let strip_title = meta.title.as_deref().or(Some(fallback_title));
    extract_paper_reader_html(service, entry_id, meta.arxiv_id.as_deref(), strip_title, fetcher)
        .await
}

/// Enriches a `Paper`, `Article`, or `Book` entry using its local cached EPUB/PDF (if any),
/// remote EPUB/PDF download, embedded/linked arXiv or Crossref API lookup, and/or HTML page
/// snapshot.
pub async fn enrich_document_detail_with_fetcher<M: TextFetcher>(
    service: &RocheService,
    detail: &mut EntryDetailView,
    fetcher: Option<&M>,
    force_refresh: bool,
) {
    if !matches!(detail.entry.kind, EntryKind::Paper | EntryKind::Article | EntryKind::Book) {
        return;
    }

    let entry_id = detail.entry.id.clone();
    let entry_url = detail.entry.url.clone();
    let mut meta = ExtractedDocumentMetadata {
        doi: detail.entry.identifier("doi").and_then(normalize_doi),
        arxiv_id: detail.entry.identifier("arxiv").map(str::to_owned),
        isbn: detail.entry.identifier("isbn").map(str::to_owned),
        ..ExtractedDocumentMetadata::default()
    };
    seed_identifiers_from_url(&mut meta, entry_url.as_deref());

    let parsed_url = entry_url.as_deref().and_then(|u| Url::parse(u.trim()).ok());
    let preserve_existing_cover = detail.entry.thumbnail_url.is_some()
        || roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&detail.entry.metadata))
            .is_some();
    let (inspected_epub, inspected_pdf) = inspect_document_sources(
        service,
        detail,
        parsed_url.as_ref(),
        preserve_existing_cover,
        fetcher,
        &mut meta,
    )
    .await;

    if let Some(f) = fetcher {
        lookup_external_document_metadata(&mut meta, f).await;
    }

    let (thumb, mut content_html) = if inspected_epub {
        (None, None)
    } else {
        enrich_from_html_snapshot(
            service,
            detail.entry.kind,
            parsed_url.as_ref(),
            fetcher,
            inspected_pdf,
            &mut meta,
        )
        .await
    };

    if content_html.is_none() {
        content_html = resolve_paper_html_if_needed(
            service,
            &entry_id,
            detail.entry.kind,
            &detail.entry.title,
            force_refresh,
            &meta,
            fetcher,
        )
        .await;
    }

    truncate_doc_summary(&mut meta);

    let pass_html_to_apply = if detail.entry.kind == EntryKind::Paper && !force_refresh {
        None
    } else {
        content_html.as_deref()
    };
    let enriched_ok = if inspected_epub {
        service
            .db
            .items()
            .apply_epub_document_enrichment(&entry_id, &meta, force_refresh)
            .await
            .is_ok()
    } else {
        service
            .db
            .items()
            .apply_document_enrichment(
                &entry_id,
                &meta,
                thumb.as_deref(),
                pass_html_to_apply,
                force_refresh,
            )
            .await
            .is_ok()
    };
    if enriched_ok {
        if detail.entry.kind == EntryKind::Paper
            && !force_refresh
            && let Some(ref paper_html) = content_html
        {
            let _ = service.db.items().save_paper_reader_html(&entry_id, paper_html, true).await;
        }
        if let Ok(Some(refreshed)) = service.db().catalog().get_entry_detail(&entry_id).await {
            *detail = refreshed;
        }
    }
}

/// Returns `true` when `entry_id` has a readable cached local PDF file on disk.
pub async fn has_cached_pdf_for_item(service: &RocheService, entry_id: &str) -> bool {
    find_cached_pdf_path(service, entry_id).await.is_some()
}

/// Extracts reflowed HTML + `MathML` solely from an already-cached local PDF for `entry_id`.
pub async fn extract_cached_pdf_reader_html(
    service: &RocheService,
    entry_id: &str,
    strip_title: Option<&str>,
) -> Option<String> {
    let safe_path = find_cached_pdf_path(service, entry_id).await?;
    extract_reflowed_pdf_html(Some(&safe_path), None, strip_title).await
}

/// Layered reflow extraction for papers:
/// 1. Tries official arXiv HTML5+`MathML` (`https://arxiv.org/html/<id>`) when an arXiv ID is known.
/// 2. Falls back to font/layout-aware PDF reflow with `MathML` on the local cached PDF.
pub async fn extract_paper_reader_html<M: TextFetcher>(
    service: &RocheService,
    entry_id: &str,
    arxiv_id: Option<&str>,
    strip_title: Option<&str>,
    fetcher: Option<&M>,
) -> Option<String> {
    if let (Some(aid), Some(f)) = (arxiv_id, fetcher)
        && let Ok(Some(arxiv_html)) =
            tokio::time::timeout(Duration::from_secs(8), fetch_arxiv_html5(aid, f)).await
    {
        return Some(arxiv_html);
    }
    extract_cached_pdf_reader_html(service, entry_id, strip_title).await
}

async fn find_cached_pdf_path(service: &RocheService, entry_id: &str) -> Option<PathBuf> {
    let media_list = service.db.media().list_for_item(entry_id).await.ok()?;
    let pdf_media = media_list.into_iter().find(|m| m.media_type == MediaType::Pdf)?;
    let safe_path =
        service.media_store.validate_path_async(Path::new(&pdf_media.path)).await.ok()?;
    let file_meta = tokio::fs::metadata(&safe_path).await.ok()?;
    (file_meta.len() <= MAX_PDF_READ_BYTES).then_some(safe_path)
}

async fn inspect_local_cached_epub(
    service: &RocheService,
    entry_id: &str,
    preserve_existing_cover: bool,
    meta: &mut ExtractedDocumentMetadata,
) -> bool {
    let Ok(media_list) = service.db.media().list_for_item(entry_id).await else {
        return false;
    };
    let Some(epub_media) = media_list.iter().find(|m| m.media_type == MediaType::Epub) else {
        return false;
    };
    let extract_cover = !preserve_existing_cover
        && !media_list.iter().any(|m| m.media_type == MediaType::Thumbnail);
    let media_store = service.media_store.clone();
    let stored_path = epub_media.path.clone();
    let Ok(Ok((epub_meta, cover))) = tokio::task::spawn_blocking(move || {
        let (_safe_path, file) = media_store.open_std_file(&stored_path)?;
        let mut doc = roche_core::epub::EpubDocument::from_reader(file)?;
        let doc_meta = doc.metadata().to_document_metadata();
        let cover = if extract_cover { doc.extract_cover().ok().flatten() } else { None };
        Ok::<_, anyhow::Error>((doc_meta, cover))
    })
    .await
    else {
        return false;
    };
    let _ = store_cover_thumbnail_if_missing(
        &service.media_store,
        &service.db,
        entry_id,
        cover.as_ref(),
        true,
    )
    .await;
    meta.fill_missing_from(epub_meta);
    true
}

async fn fetch_and_inspect_remote_epub(
    service: &RocheService,
    entry_id: &str,
    url: &Url,
    preserve_existing_cover: bool,
    meta: &mut ExtractedDocumentMetadata,
) -> bool {
    let Some(epub_url) = resolve_epub_url(url) else {
        return false;
    };
    if validate_public_url(&epub_url).is_err() {
        return false;
    }
    let Ok(Ok(Some(bytes))) =
        tokio::time::timeout(Duration::from_secs(12), service.fetcher.fetch_epub(&epub_url)).await
    else {
        return false;
    };
    let shared: Arc<[u8]> = bytes.into();
    let Ok((epub_meta, cover)) =
        inspect_epub_shared_bytes(Arc::clone(&shared), !preserve_existing_cover).await
    else {
        return false;
    };
    let _ = service.media_store.store_epub_with_db(&service.db, entry_id, &shared, false).await;
    let _ = store_cover_thumbnail_if_missing(
        &service.media_store,
        &service.db,
        entry_id,
        cover.as_ref(),
        true,
    )
    .await;
    meta.fill_missing_from(epub_meta);
    true
}

async fn inspect_local_cached_pdf(
    service: &RocheService,
    entry_id: &str,
    entry_url: Option<&str>,
    meta: &mut ExtractedDocumentMetadata,
) -> bool {
    let Some(safe_path) = find_cached_pdf_path(service, entry_id).await else {
        return false;
    };
    let Ok(bytes) = tokio::fs::read(&safe_path).await else {
        return false;
    };
    if !is_valid_pdf_bytes(&bytes) {
        return false;
    }
    let pdf_meta = discover_pdf_metadata_from_bytes(
        bytes,
        Some(safe_path),
        entry_url.map(ToOwned::to_owned),
        None::<&crate::content::SafeHttpClient>,
    )
    .await;
    meta.fill_missing_from(pdf_meta);
    true
}

async fn fetch_and_inspect_remote_pdf(
    service: &RocheService,
    entry_id: &str,
    url: &Url,
    meta: &mut ExtractedDocumentMetadata,
) -> bool {
    let Some(pdf_url) = resolve_pdf_url(url) else {
        return false;
    };
    if validate_public_url(&pdf_url).is_err() {
        return false;
    }
    let Ok(Ok(Some(bytes))) =
        tokio::time::timeout(Duration::from_secs(12), service.fetcher.fetch_pdf(&pdf_url)).await
    else {
        return false;
    };
    if !is_valid_pdf_bytes(&bytes) {
        return false;
    }
    let saved_path = service
        .media_store
        .store_pdf_with_db(&service.db, entry_id, &bytes, false)
        .await
        .ok()
        .map(|(_, path)| path);
    let pdf_meta = discover_pdf_metadata_from_bytes(
        bytes,
        saved_path,
        Some(url.to_string()),
        None::<&crate::content::SafeHttpClient>,
    )
    .await;
    meta.fill_missing_from(pdf_meta);
    true
}

async fn enrich_from_html_snapshot<M: TextFetcher>(
    service: &RocheService,
    kind: EntryKind,
    parsed_url: Option<&Url>,
    fetcher: Option<&M>,
    inspected_pdf: bool,
    meta: &mut ExtractedDocumentMetadata,
) -> (Option<String>, Option<String>) {
    let Some(f) = fetcher else {
        return (None, None);
    };
    let Some(url) = parsed_url else {
        return (None, None);
    };
    let is_direct_doc = Path::new(url.path())
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("pdf") || ext.eq_ignore_ascii_case("epub"));
    let has_missing_title = meta.title.is_none();
    let has_missing_authors = meta.authors.is_empty();
    let has_missing_date = meta.published_at.is_none() && meta.release_year.is_none();
    let needs_more = has_missing_title
        || has_missing_authors
        || has_missing_date
        || meta.summary.is_none()
        || meta.doi.is_none();
    if is_direct_doc || (inspected_pdf && !needs_more) || validate_public_url(url).is_err() {
        return (None, None);
    }
    let Some(raw_html) = fetch_html_for_enrichment(service, f, url).await else {
        return (None, None);
    };
    let base_url = url.clone();
    let Ok(snap) = tokio::task::spawn_blocking(move || {
        HtmlSanitizer::extract_snapshot_with_base(&raw_html, Some(&base_url))
    })
    .await
    else {
        return (None, None);
    };
    let html_meta = ExtractedDocumentMetadata {
        title: snap.title,
        authors: snap.authors,
        published_at: snap.published_at,
        release_year: snap.release_year,
        summary: snap.summary,
        doi: snap.doi,
        arxiv_id: extract_arxiv_id(url.as_str()),
        isbn: snap.isbn,
    };
    let had_doi_or_arxiv = meta.doi.is_some() || meta.arxiv_id.is_some();
    meta.fill_missing_from(html_meta);
    let content_html = (kind == EntryKind::Article && !snap.content_html.trim().is_empty())
        .then_some(snap.content_html);
    if !had_doi_or_arxiv && (meta.doi.is_some() || meta.arxiv_id.is_some()) {
        lookup_external_document_metadata(meta, f).await;
    }
    (snap.thumbnail_url, content_html)
}

async fn fetch_html_for_enrichment<M: TextFetcher>(
    service: &RocheService,
    fetcher: &M,
    url: &Url,
) -> Option<String> {
    match tokio::time::timeout(Duration::from_secs(8), service.fetcher.fetch_html(url)).await {
        Ok(Ok(Some(html))) => return Some(html),
        Ok(Err(err))
            if err.chain().any(|cause| {
                matches!(
                    cause.downcast_ref::<HttpFetchError>(),
                    Some(
                        HttpFetchError::DisallowedContentType { .. }
                            | HttpFetchError::BinaryHtmlResponse { .. }
                            | HttpFetchError::InvalidPdfMagic { .. }
                            | HttpFetchError::InvalidEpubMagic { .. }
                            | HttpFetchError::BotChallenge { .. }
                            | HttpFetchError::BlockedUrl(_)
                            | HttpFetchError::OfflineModeBlocked { .. }
                    )
                )
            }) =>
        {
            return None;
        }
        Ok(Ok(None) | Err(_)) | Err(_) => {}
    }
    fetcher.fetch_text(url, 2 * 1024 * 1024).await
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::{
        config::Config,
        db::{Db, ManualItemInput},
    };

    struct StaticHtmlFetcher(&'static str);

    impl FeedFetcher for StaticHtmlFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Ok(String::new()))
        }

        fn fetch_html(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let html = self.0.to_owned();
            std::future::ready(Ok(Some(html)))
        }
    }

    #[tokio::test]
    async fn test_enrich_saved_item_in_background_respects_html_policy() {
        let html = r#"<!doctype html>
            <html>
              <head>
                <title>Systems Thinking</title>
                <meta name="author" content="Donella Meadows" />
                <meta name="description" content="A concise introduction to feedback loops." />
              </head>
              <body>
                <article>
                  <h1>Systems Thinking</h1>
                  <p>Feedback loops govern complex adaptive systems across disciplines and timescales.</p>
                </article>
              </body>
            </html>"#;
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let service = RocheService::new(db.clone(), StaticHtmlFetcher(html), Config::default());

        let meta_url = Url::parse("https://example.org/video-page").unwrap();
        let (meta_item, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &meta_url,
                title: meta_url.as_str(),
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Video,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();
        enrich_saved_item_in_background(
            &service,
            SavedItemBackgroundEnrichSpec {
                item_id: &meta_item.id,
                item_url: &meta_url,
                content_type: ContentType::Video,
                arxiv_id: None,
                html_policy: HtmlEnrichPolicy::MetadataOnly,
                lookup_doi_via_enricher: false,
                run_media_ingest: false,
            },
        )
        .await;
        let reloaded_meta = db.items().get(&meta_item.id).await.unwrap().unwrap();
        assert_eq!(reloaded_meta.title, "Systems Thinking");
        assert!(
            reloaded_meta.content_html.as_deref().is_none_or(|s| s.trim().is_empty()),
            "MetadataOnly must not persist article body HTML"
        );

        let full_url = Url::parse("https://example.org/article-page").unwrap();
        let (full_item, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &full_url,
                title: full_url.as_str(),
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();
        enrich_saved_item_in_background(
            &service,
            SavedItemBackgroundEnrichSpec {
                item_id: &full_item.id,
                item_url: &full_url,
                content_type: ContentType::Article,
                arxiv_id: None,
                html_policy: HtmlEnrichPolicy::FullSnapshot,
                lookup_doi_via_enricher: false,
                run_media_ingest: false,
            },
        )
        .await;
        let reloaded_full = db.items().get(&full_item.id).await.unwrap().unwrap();
        assert_eq!(reloaded_full.title, "Systems Thinking");
        assert!(
            reloaded_full.content_html.as_deref().unwrap_or("").contains("Feedback loops govern"),
            "FullSnapshot must persist sanitized article body HTML"
        );
    }

    #[tokio::test]
    async fn test_background_bot_challenge_persists_fetch_error_and_clears_on_success() {
        use std::sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        };

        struct ChallengeThenOkFetcher(Arc<AtomicBool>);

        impl FeedFetcher for ChallengeThenOkFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Ok(String::new()))
            }

            fn fetch_html(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = if self.0.load(Ordering::SeqCst) {
                    Ok(Some(
                        "<html><head><title>Picasso Post</title></head><body><article><p>Recovered full article body text.</p></article></body></html>"
                            .to_owned(),
                    ))
                } else {
                    Err(HttpFetchError::BotChallenge {
                        status: reqwest::StatusCode::FORBIDDEN,
                        provider: Some("Cloudflare".to_owned()),
                    }
                    .into())
                };
                std::future::ready(res)
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let allow_ok = Arc::new(AtomicBool::new(false));
        let service = RocheService::new(
            db.clone(),
            ChallengeThenOkFetcher(Arc::clone(&allow_ok)),
            Config::default(),
        );
        let url =
            Url::parse("https://www.science.org/content/blog-post/was-it-picasso-s-work-it-yours")
                .unwrap();
        let (item, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &url,
                title: url.as_str(),
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
                found_in: None,
            })
            .await
            .unwrap();

        enrich_saved_item_in_background(
            &service,
            SavedItemBackgroundEnrichSpec {
                item_id: &item.id,
                item_url: &url,
                content_type: ContentType::Article,
                arxiv_id: None,
                html_policy: HtmlEnrichPolicy::FullSnapshot,
                lookup_doi_via_enricher: false,
                run_media_ingest: false,
            },
        )
        .await;

        let meta_after_fail = db.items().get_metadata(&item.id).await.unwrap();
        let stored_err =
            roche_core::fetch_error::extract_fetch_error_from_value(meta_after_fail.as_ref())
                .expect("expected persisted fetch_error after Cloudflare 403");
        assert_eq!(stored_err.kind, ArticleFetchErrorKind::BotChallenge);
        assert_eq!(stored_err.status, Some(403));
        assert_eq!(stored_err.provider.as_deref(), Some("Cloudflare"));
        assert!(stored_err.message.contains("Cloudflare anti-bot challenge"));

        let manual_err = service.items().fetch_full_content(&item.id).await.unwrap_err();
        assert!(
            manual_err.to_string().contains("Cloudflare anti-bot challenge"),
            "unexpected error: {manual_err}"
        );

        allow_ok.store(true, Ordering::SeqCst);
        let refreshed = service.items().fetch_full_content(&item.id).await.unwrap();
        assert!(
            refreshed.item.content_html.as_deref().unwrap_or("").contains("Recovered full article")
        );
        let meta_after_ok = db.items().get_metadata(&item.id).await.unwrap();
        assert!(
            roche_core::fetch_error::extract_fetch_error_from_value(meta_after_ok.as_ref())
                .is_none(),
            "fetch_error must clear once article HTML is saved"
        );
    }

    #[test]
    fn classify_http_fetch_error_timed_out_maps_to_timeout_kind() {
        let now = UtcDateTime::from_ymd_hms(2026, 12, 30, 12, 0, 0).unwrap();
        let classified =
            classify_html_fetch_error(&anyhow::Error::from(HttpFetchError::TimedOut), now)
                .expect("TimedOut must produce an ArticleFetchError");
        assert_eq!(classified.kind, ArticleFetchErrorKind::Timeout);
        assert_eq!(classified.message, "Upstream request timed out");
        assert_eq!(classified.status, None);
        assert_eq!(classified.provider, None);
    }
}
