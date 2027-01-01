use std::{
    collections::HashSet,
    ffi::OsStr,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use roche_core::{
    document_meta::{
        CrossrefWorkCandidate, ExtractedDocumentMetadata, crossref_work_matches_paper,
        document_metadata_matches_paper, encode_doi_for_url_path, extract_all_arxiv_ids_from_text,
        extract_all_dois_from_text, extract_arxiv_id_from_doi, extract_arxiv_id_from_text,
        extract_doi_from_text, extract_metadata_from_plain_text,
        extract_pdf_metadata_with_front_text, is_auxiliary_document_title, normalize_doi,
        parse_crossref_search_works_json, parse_crossref_work_candidate_json,
        parse_crossref_work_json, parse_datacite_doi_json, select_verified_crossref_match,
        strip_references_section,
    },
    epub::{EpubDocument, EpubError, EpubResource, MAX_EPUB_ARCHIVE_BYTES},
    html::{ExtractedSnapshot, HtmlSanitizer, MAX_SUMMARY_CHARS, extract_arxiv_html5_snapshot},
};
use url::Url;

use super::{TextFetcher, extract_reflowed_pdf_html, process::run_bounded_command_stdout};
use crate::{
    db::{Db, EntryIdentifier},
    domain::{FeedType, MediaType},
    feeds::parse_feed_xml,
    media::MediaStore,
    util::{
        media_urls::{arxiv_html_url, extract_arxiv_id, is_valid_arxiv_id, strip_arxiv_version},
        url_guard::validate_public_url,
    },
};

const MAX_EXTERNAL_DOC_API_BYTES: usize = 512 * 1024;
const MAX_ARXIV_HTML_BYTES: usize = 4 * 1024 * 1024;
const PDFTOTEXT_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_PDFTOTEXT_OUTPUT_BYTES: usize = 128 * 1024;
const MAX_VERIFIED_DOI_CANDIDATES: usize = 4;
const MAX_VERIFIED_ARXIV_CANDIDATES: usize = 2;

/// Optional caller-supplied bibliographic hints (such as curated manifest metadata) used to verify
/// candidate DOIs / arXiv IDs and run Crossref bibliographic search when PDF front-matter omits
/// them.
#[derive(Debug, Default, Clone, Copy)]
pub struct DocumentIdentifierHint<'a> {
    pub title: Option<&'a str>,
    pub authors: &'a [String],
    pub release_year: Option<i32>,
    pub doi: Option<&'a str>,
    pub arxiv_id: Option<&'a str>,
}

/// Canonical result of querying the arXiv Atom API (`export.arxiv.org/api/query?id_list=...`).
#[derive(Debug, Clone)]
pub struct ArxivAtomRecord {
    pub metadata: ExtractedDocumentMetadata,
    pub raw_summary: String,
    pub linked_doi: Option<String>,
}

/// Fetches and parses a single paper record from the arXiv Atom API, rejecting HTTP 200 API error
/// entries and extracting any authoritative `<arxiv:doi>` tag.
pub async fn fetch_arxiv_atom_record<F: TextFetcher>(
    arxiv_id: &str,
    fetcher: &F,
) -> Option<ArxivAtomRecord> {
    let trimmed = arxiv_id.trim();
    if !is_valid_arxiv_id(trimmed) {
        return None;
    }
    let api_url =
        Url::parse_with_params("https://export.arxiv.org/api/query", &[("id_list", trimmed)])
            .ok()?;
    validate_public_url(&api_url).ok()?;
    let xml = fetcher.fetch_text(&api_url, MAX_EXTERNAL_DOC_API_BYTES).await?;
    let aid_owned = strip_arxiv_version(trimmed).to_owned();
    tokio::task::spawn_blocking(move || {
        // arXiv's Atom API returns HTTP 200 with `<id>http://arxiv.org/api/errors#...</id>` and
        // `<title>Error</title>` / `<author><name>arXiv api core</name></author>` on bad IDs.
        if xml.contains("arxiv.org/api/errors") {
            return None;
        }
        let parsed = parse_feed_xml(&xml, None, FeedType::Arxiv).ok()?;
        let paper = parsed.items.into_iter().next()?;
        let linked_doi = paper.doi;
        let clean_title = roche_core::math::normalize_title_text(&paper.title);
        if paper.url.is_none()
            || clean_title.eq_ignore_ascii_case("error")
            || paper.authors.iter().any(|a| a.eq_ignore_ascii_case("arxiv api core"))
        {
            return None;
        }
        let raw_summary = paper.description;
        let clean_summary = HtmlSanitizer::plain_text_truncate(
            &roche_core::math::normalize_plain_text(&raw_summary),
            MAX_SUMMARY_CHARS,
        );
        let metadata = ExtractedDocumentMetadata {
            title: (!clean_title.is_empty()).then_some(clean_title),
            authors: paper.authors,
            published_at: paper.published_at,
            release_year: paper.published_at.map(roche_core::UtcDateTime::year),
            summary: (!clean_summary.is_empty()).then_some(clean_summary),
            doi: linked_doi.clone(),
            arxiv_id: Some(aid_owned),
            isbn: None,
        };
        Some(ArxivAtomRecord { metadata, raw_summary, linked_doi })
    })
    .await
    .ok()
    .flatten()
}

/// Populates missing `arxiv_id` and `doi` fields on `meta` from an entry or document URL.
pub fn seed_identifiers_from_url(meta: &mut ExtractedDocumentMetadata, url: Option<&str>) {
    let Some(u) = url.map(str::trim).filter(|s| !s.is_empty()) else {
        return;
    };
    if meta.arxiv_id.is_none() {
        meta.arxiv_id = extract_arxiv_id(u).or_else(|| extract_arxiv_id_from_text(u));
    }
    if meta.doi.is_none() {
        meta.doi = normalize_doi(u).or_else(|| extract_doi_from_text(u));
    }
}

/// Strips HTML tags, decodes entities, and truncates `meta.summary` cleanly to `MAX_SUMMARY_CHARS`,
/// preserving math inequalities and generic types while clearing empty summaries.
pub fn truncate_doc_summary(meta: &mut ExtractedDocumentMetadata) {
    if let Some(ref mut summary) = meta.summary {
        let plain = roche_core::math::normalize_plain_text(summary);
        let clean = HtmlSanitizer::plain_text_truncate(&plain, MAX_SUMMARY_CHARS);
        if clean.is_empty() {
            meta.summary = None;
        } else {
            *summary = clean;
        }
    }
}

struct LocalPdfExtraction {
    metadata: ExtractedDocumentMetadata,
    rust_front_text: String,
    pdftotext_front: Option<String>,
    info_dois: Vec<String>,
    info_arxiv_ids: Vec<String>,
    year_is_creation_date_only: bool,
}

/// Shared local PDF metadata extraction pipeline used by both fast ingestion and manifest-verified
/// imports: pure-Rust Info/XMP + pages 1–2 layout extraction, followed by optional `pdftotext`
/// fallback (stripped before `References`/`Bibliography`) and plain-text heuristic merging.
async fn extract_local_pdf_metadata<B: AsRef<[u8]> + Send + 'static>(
    pdf_bytes: B,
    pdf_path: Option<PathBuf>,
    always_run_pdftotext: bool,
) -> LocalPdfExtraction {
    let extraction = tokio::task::spawn_blocking(move || {
        extract_pdf_metadata_with_front_text(pdf_bytes.as_ref())
    })
    .await
    .unwrap_or_default();
    let mut local_meta = extraction.metadata;
    let mut year_is_creation_date_only = extraction.year_is_creation_date_only;

    let needs_pdftotext = always_run_pdftotext
        || local_meta.title.is_none()
        || local_meta.authors.is_empty()
        || local_meta.doi.is_none()
        || local_meta.arxiv_id.is_none();

    let pdftotext_front = if needs_pdftotext
        && let Some(path) = pdf_path.as_deref()
        && let Some(raw) = extract_pages_with_pdftotext(path, 2).await
    {
        let (stripped, fallback) = tokio::task::spawn_blocking(move || {
            let s = strip_references_section(&raw).to_owned();
            let fb = extract_metadata_from_plain_text(&s);
            (s, fb)
        })
        .await
        .unwrap_or_default();
        if year_is_creation_date_only
            && (fallback.release_year.is_some() || fallback.published_at.is_some())
        {
            local_meta.release_year = fallback.release_year;
            local_meta.published_at = fallback.published_at;
            year_is_creation_date_only = false;
        }
        local_meta.fill_missing_from(fallback);
        Some(stripped)
    } else {
        None
    };

    LocalPdfExtraction {
        metadata: local_meta,
        rust_front_text: extraction.front_text,
        pdftotext_front,
        info_dois: extraction.info_dois,
        info_arxiv_ids: extraction.info_arxiv_ids,
        year_is_creation_date_only,
    }
}

/// Extracts bibliographic metadata from raw PDF bytes (pure-Rust Info + XMP + page-1 layout
/// parser), optionally falling back to system `pdftotext` on `pdf_path` if available, and then
/// enriches with authoritative arXiv or Crossref API records when an arXiv ID or DOI is found.
pub async fn discover_pdf_metadata_from_bytes<F: TextFetcher, B: AsRef<[u8]> + Send + 'static>(
    pdf_bytes: B,
    pdf_path: Option<PathBuf>,
    source_url: Option<String>,
    fetcher: Option<&F>,
) -> ExtractedDocumentMetadata {
    let mut meta = extract_local_pdf_metadata(pdf_bytes, pdf_path, false).await.metadata;
    seed_identifiers_from_url(&mut meta, source_url.as_deref());

    if let Some(f) = fetcher {
        lookup_external_document_metadata(&mut meta, f).await;
    }

    truncate_doc_summary(&mut meta);
    meta
}

/// Discovers and verifies bibliographic metadata, DOIs, and arXiv IDs for a PDF using:
/// 1. Pure-Rust PDF Info/XMP + pages 1–2 layout extraction,
/// 2. Optional `pdftotext -f 1 -l 2` (truncated before `References` / `Bibliography`),
/// 3. Optional online verification via arXiv Atom API (including `<arxiv:doi>`) and Crossref
///    `/works/<doi>` + bibliographic search fallback, rejecting proceedings-volume DOIs, errata,
///    and cited-work DOIs while preferring published DOIs over preprint DOIs.
pub async fn discover_verified_pdf_metadata<F: TextFetcher, B: AsRef<[u8]> + Send + 'static>(
    pdf_bytes: B,
    pdf_path: Option<PathBuf>,
    source_url: Option<String>,
    hint: DocumentIdentifierHint<'_>,
    fetcher: Option<&F>,
) -> ExtractedDocumentMetadata {
    let local = extract_local_pdf_metadata(pdf_bytes, pdf_path, true).await;
    let mut local_meta = local.metadata;

    let explicit_hint_doi = hint.doi.and_then(normalize_doi);
    let explicit_hint_arxiv = hint
        .arxiv_id
        .and_then(extract_arxiv_id)
        .filter(|id| is_valid_arxiv_id(id))
        .map(|id| strip_arxiv_version(&id).to_owned());

    let (mut candidate_dois, candidate_arxiv_ids) = collect_pdf_identifier_candidates(
        explicit_hint_doi.as_deref(),
        explicit_hint_arxiv.as_deref(),
        source_url.as_deref(),
        &local_meta,
        &local.info_dois,
        &local.info_arxiv_ids,
        local.pdftotext_front.as_deref(),
        &local.rust_front_text,
    );

    let Some(f) = fetcher else {
        local_meta.doi = candidate_dois
            .iter()
            .find(|d| extract_arxiv_id_from_doi(d).is_none())
            .or_else(|| candidate_dois.first())
            .cloned();
        local_meta.arxiv_id = candidate_arxiv_ids.into_iter().next();
        truncate_doc_summary(&mut local_meta);
        return local_meta;
    };

    let expected_title = hint
        .title
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .or_else(|| local_meta.title.as_deref().map(str::trim).filter(|s| !s.is_empty()))
        .map(ToOwned::to_owned);
    let expected_authors: Vec<String> =
        if hint.authors.is_empty() { local_meta.authors.clone() } else { hint.authors.to_vec() };
    // Never feed PDF `/CreationDate` (file export timestamp) into Crossref search or year-delta
    // rejection, because modern re-typeset/scanned copies of classic papers carry recent timestamps.
    let expected_year = hint.release_year.or_else(|| {
        (!local.year_is_creation_date_only).then_some(local_meta.release_year).flatten()
    });

    let (verified_crossref, verified_arxiv_id, verified_arxiv_meta) =
        verify_pdf_identifiers_online(
            &mut candidate_dois,
            &candidate_arxiv_ids,
            expected_title.as_deref(),
            &expected_authors,
            expected_year,
            f,
        )
        .await;

    assemble_verified_pdf_metadata(
        verified_crossref,
        verified_arxiv_id,
        verified_arxiv_meta,
        local_meta,
        explicit_hint_doi,
        explicit_hint_arxiv,
    )
}

/// Upgrades `meta` using authoritative external bibliographic APIs (arXiv Atom API or Crossref
/// `/works/<doi>`), keeping any populated fallback fields when the upstream omits them.
pub async fn lookup_external_document_metadata<F: TextFetcher>(
    meta: &mut ExtractedDocumentMetadata,
    fetcher: &F,
) {
    if let Some(aid) = meta.arxiv_id.clone()
        && let Some(record) = fetch_arxiv_atom_record(&aid, fetcher).await
    {
        let mut authoritative = record.metadata;
        let fallback = std::mem::take(meta);
        authoritative.fill_missing_from(fallback);
        *meta = authoritative;
        return;
    }

    if let Some(doi) = meta.doi.clone()
        && let Some(encoded_doi) = encode_doi_for_url_path(&doi)
        && let Ok(api_url) = Url::parse(&format!("https://api.crossref.org/works/{encoded_doi}"))
        && validate_public_url(&api_url).is_ok()
        && let Some(json_str) = fetcher.fetch_text(&api_url, MAX_EXTERNAL_DOC_API_BYTES).await
        && let Some(mut authoritative) = parse_crossref_work_json(&json_str)
    {
        truncate_doc_summary(&mut authoritative);
        let fallback = std::mem::take(meta);
        authoritative.fill_missing_from(fallback);
        *meta = authoritative;
    }
}

/// Layer 1 of paper reflow: fetches official arXiv HTML5+`MathML` (`https://arxiv.org/html/<id>`)
/// when available and sanitizes it into clean presentation `MathML` + semantic prose alongside
/// fallback bibliographic metadata.
pub async fn fetch_arxiv_html5_snapshot<F: TextFetcher>(
    arxiv_id: &str,
    fetcher: &F,
) -> Option<ExtractedSnapshot> {
    let html_url = arxiv_html_url(arxiv_id)?;
    validate_public_url(&html_url).ok()?;
    let raw_html = fetcher.fetch_text(&html_url, MAX_ARXIV_HTML_BYTES).await?;
    let base = html_url.clone();
    tokio::task::spawn_blocking(move || extract_arxiv_html5_snapshot(&raw_html, Some(&base)))
        .await
        .ok()
        .flatten()
}

/// Layer 1 of paper reflow: fetches official arXiv HTML5+`MathML` (`https://arxiv.org/html/<id>`)
/// when available and returns sanitized semantic prose + presentation `MathML`.
pub async fn fetch_arxiv_html5<F: TextFetcher>(arxiv_id: &str, fetcher: &F) -> Option<String> {
    fetch_arxiv_html5_snapshot(arxiv_id, fetcher).await.map(|snap| snap.content_html)
}

/// Layered reflow resolution for academic papers:
/// 1. Tries official arXiv HTML5+`MathML` (`https://arxiv.org/html/<id>`) when `arxiv_id` and
///    `fetcher` are available.
/// 2. Falls back to font/layout-aware PDF reflow (`pdftohtml -xml` or pure-Rust PDF fallback)
///    using `pdf_path` and/or `pdf_bytes`.
pub async fn resolve_paper_reader_html<F: TextFetcher>(
    arxiv_id: Option<&str>,
    pdf_path: Option<&Path>,
    pdf_bytes: Option<Vec<u8>>,
    strip_title: Option<&str>,
    fetcher: Option<&F>,
) -> Option<String> {
    if let (Some(aid), Some(f)) = (arxiv_id, fetcher)
        && let Some(arxiv_html) = fetch_arxiv_html5(aid, f).await
    {
        return Some(arxiv_html);
    }
    extract_reflowed_pdf_html(pdf_path, pdf_bytes, strip_title).await
}

fn assemble_verified_pdf_metadata(
    verified_crossref: Option<CrossrefWorkCandidate>,
    verified_arxiv_id: Option<String>,
    verified_arxiv_meta: Option<ExtractedDocumentMetadata>,
    mut local_meta: ExtractedDocumentMetadata,
    explicit_hint_doi: Option<String>,
    explicit_hint_arxiv: Option<String>,
) -> ExtractedDocumentMetadata {
    // Assemble final metadata strictly from verified identifiers (plus explicit caller hints).
    // Clear `arxiv_meta.doi` too so any `<arxiv:doi>` rejected by Crossref never leaks back in.
    local_meta.doi = None;
    local_meta.arxiv_id = None;

    let mut out = verified_crossref.map_or_default(|c| c.metadata);
    if let Some(mut arxiv_meta) = verified_arxiv_meta {
        arxiv_meta.doi = None;
        out.fill_missing_from(arxiv_meta);
    }
    out.fill_missing_from(local_meta);

    if out.doi.is_none() {
        out.doi = explicit_hint_doi;
    }
    if let Some(aid) = verified_arxiv_id {
        out.arxiv_id = Some(aid);
    } else if out.arxiv_id.is_none() {
        out.arxiv_id = out
            .doi
            .as_deref()
            .and_then(extract_arxiv_id_from_doi)
            .map(|id| strip_arxiv_version(&id).to_owned())
            .or(explicit_hint_arxiv);
    } else if let Some(ref existing_aid) = out.arxiv_id {
        out.arxiv_id = Some(strip_arxiv_version(existing_aid).to_owned());
    }

    truncate_doc_summary(&mut out);
    out
}

#[expect(clippy::too_many_arguments)]
fn collect_pdf_identifier_candidates(
    explicit_hint_doi: Option<&str>,
    explicit_hint_arxiv: Option<&str>,
    source_url: Option<&str>,
    local_meta: &ExtractedDocumentMetadata,
    info_dois: &[String],
    info_arxiv_ids: &[String],
    pdftotext_front: Option<&str>,
    rust_front_text: &str,
) -> (Vec<String>, Vec<String>) {
    let mut candidate_dois = Vec::new();
    let mut candidate_arxiv_ids = Vec::new();

    if let Some(doi) = explicit_hint_doi {
        push_unique_doi(&mut candidate_dois, doi);
    }
    if let Some(aid) = explicit_hint_arxiv {
        push_unique_arxiv(&mut candidate_arxiv_ids, aid);
    }
    if let Some(url) = source_url {
        if let Some(doi) = normalize_doi(url) {
            push_unique_doi(&mut candidate_dois, &doi);
        }
        for doi in extract_all_dois_from_text(url) {
            push_unique_doi(&mut candidate_dois, &doi);
        }
        if let Some(aid) = extract_arxiv_id(url) {
            push_unique_arxiv(&mut candidate_arxiv_ids, &aid);
        }
        for aid in extract_all_arxiv_ids_from_text(url) {
            push_unique_arxiv(&mut candidate_arxiv_ids, &aid);
        }
    }
    for doi in info_dois {
        push_unique_doi(&mut candidate_dois, doi);
    }
    for aid in info_arxiv_ids {
        push_unique_arxiv(&mut candidate_arxiv_ids, aid);
    }
    if let Some(ref doi) = local_meta.doi {
        push_unique_doi(&mut candidate_dois, doi);
    }
    if let Some(ref aid) = local_meta.arxiv_id {
        push_unique_arxiv(&mut candidate_arxiv_ids, aid);
    }
    if let Some(text) = pdftotext_front {
        for doi in extract_all_dois_from_text(text) {
            push_unique_doi(&mut candidate_dois, &doi);
        }
        for aid in extract_all_arxiv_ids_from_text(text) {
            push_unique_arxiv(&mut candidate_arxiv_ids, &aid);
        }
    }
    let rust_stripped = strip_references_section(rust_front_text);
    for doi in extract_all_dois_from_text(rust_stripped) {
        push_unique_doi(&mut candidate_dois, &doi);
    }
    for aid in extract_all_arxiv_ids_from_text(rust_stripped) {
        push_unique_arxiv(&mut candidate_arxiv_ids, &aid);
    }
    let arxiv_from_dois: Vec<String> =
        candidate_dois.iter().filter_map(|d| extract_arxiv_id_from_doi(d)).collect();
    for aid in arxiv_from_dois {
        push_unique_arxiv(&mut candidate_arxiv_ids, &aid);
    }
    (candidate_dois, candidate_arxiv_ids)
}

async fn verify_pdf_identifiers_online<F: TextFetcher>(
    candidate_dois: &mut Vec<String>,
    candidate_arxiv_ids: &[String],
    expected_title: Option<&str>,
    expected_authors: &[String],
    expected_year: Option<i32>,
    fetcher: &F,
) -> (Option<CrossrefWorkCandidate>, Option<String>, Option<ExtractedDocumentMetadata>) {
    // 1. Verify candidate arXiv IDs and harvest any authoritative `<arxiv:doi>`.
    let mut verified_arxiv_id: Option<String> = None;
    let mut verified_arxiv_meta: Option<ExtractedDocumentMetadata> = None;
    for cand_aid in candidate_arxiv_ids.iter().take(MAX_VERIFIED_ARXIV_CANDIDATES) {
        if let Some(record) = fetch_arxiv_atom_record(cand_aid, fetcher).await {
            let arxiv_meta = record.metadata;
            let matches = expected_title.is_none_or(|exp_t| {
                document_metadata_matches_paper(
                    exp_t,
                    expected_authors,
                    expected_year,
                    arxiv_meta.title.as_deref(),
                    &arxiv_meta.authors,
                    arxiv_meta.release_year,
                )
            });
            if matches {
                verified_arxiv_id = Some(cand_aid.clone());
                verified_arxiv_meta = Some(arxiv_meta);
                if let Some(doi) = record.linked_doi {
                    prepend_unique_doi(candidate_dois, &doi);
                }
                break;
            }
        }
    }

    // Backfill expected bibliographic targets from verified arXiv metadata when the PDF itself
    // yielded no title (e.g. scanned/image-only PDF with an embedded arXiv ID).
    let eff_title = expected_title
        .map(ToOwned::to_owned)
        .or_else(|| verified_arxiv_meta.as_ref().and_then(|m| m.title.clone()));
    let eff_authors: Vec<String> = if expected_authors.is_empty() {
        verified_arxiv_meta.as_ref().map_or_else(Vec::new, |m| m.authors.clone())
    } else {
        expected_authors.to_vec()
    };
    let eff_year =
        expected_year.or_else(|| verified_arxiv_meta.as_ref().and_then(|m| m.release_year));

    // 2. Verify candidate DOIs against Crossref `/works/<doi>` (with DataCite fallback).
    let mut verified_crossref_candidates: Vec<CrossrefWorkCandidate> = Vec::new();
    for cand_doi in candidate_dois.iter().take(MAX_VERIFIED_DOI_CANDIDATES) {
        let resolved = match fetch_crossref_work_candidate(cand_doi, fetcher).await {
            Some(cand) => Some(cand),
            None => fetch_datacite_work_candidate(cand_doi, fetcher).await,
        };
        if let Some(cand) = resolved {
            if cand.is_container_or_auxiliary_type() {
                continue;
            }
            let matches = match eff_title.as_deref() {
                Some(exp_t) => crossref_work_matches_paper(exp_t, &eff_authors, eff_year, &cand),
                None => {
                    cand.metadata.title.as_deref().is_none_or(|t| !is_auxiliary_document_title(t))
                }
            };
            if matches {
                if verified_arxiv_id.is_none()
                    && let Some(ref aid) = cand.metadata.arxiv_id
                {
                    verified_arxiv_id = Some(strip_arxiv_version(aid).to_owned());
                }
                verified_crossref_candidates.push(cand);
            }
        }
    }

    let mut verified_crossref = eff_title.as_deref().map_or_else(
        || {
            verified_crossref_candidates
                .iter()
                .find(|c| !c.is_preprint())
                .or_else(|| verified_crossref_candidates.first())
                .cloned()
        },
        |exp_t| {
            select_verified_crossref_match(
                exp_t,
                &eff_authors,
                eff_year,
                &verified_crossref_candidates,
            )
            .cloned()
        },
    );

    // 3. Crossref bibliographic search fallback when no verified publisher DOI was found yet.
    if verified_crossref.as_ref().is_none_or(CrossrefWorkCandidate::is_preprint)
        && let Some(exp_t) = eff_title.as_deref()
    {
        let query = build_crossref_bibliographic_query(exp_t, &eff_authors, eff_year);
        if let Some(search_candidates) = search_crossref_works(&query, fetcher).await
            && let Some(best) =
                select_verified_crossref_match(exp_t, &eff_authors, eff_year, &search_candidates)
        {
            if verified_arxiv_id.is_none()
                && let Some(ref aid) = best.metadata.arxiv_id
            {
                verified_arxiv_id = Some(strip_arxiv_version(aid).to_owned());
            }
            if verified_crossref.is_none() || !best.is_preprint() {
                verified_crossref = Some(best.clone());
            }
        }
    }

    (verified_crossref, verified_arxiv_id, verified_arxiv_meta)
}

fn push_unique_doi(out: &mut Vec<String>, raw: &str) {
    if let Some(norm) = normalize_doi(raw)
        && !out.contains(&norm)
    {
        out.push(norm);
    }
}

fn prepend_unique_doi(out: &mut Vec<String>, raw: &str) {
    if let Some(norm) = normalize_doi(raw) {
        out.retain(|existing| existing != &norm);
        out.insert(0, norm);
    }
}

fn push_unique_arxiv(out: &mut Vec<String>, raw: &str) {
    if let Some(aid) = extract_arxiv_id(raw)
        && is_valid_arxiv_id(&aid)
    {
        let versionless = strip_arxiv_version(&aid).to_owned();
        if !out.contains(&versionless) {
            out.push(versionless);
        }
    }
}

fn build_crossref_bibliographic_query(
    title: &str,
    authors: &[String],
    year: Option<i32>,
) -> String {
    let mut parts: Vec<String> = vec![title.split_whitespace().collect::<Vec<_>>().join(" ")];
    for author in authors.iter().take(2) {
        let cleaned = author
            .trim()
            .trim_end_matches("et al.")
            .trim_end_matches("et al")
            .trim()
            .trim_end_matches(',');
        if !cleaned.is_empty() {
            parts.push(cleaned.to_owned());
        }
    }
    if let Some(yr) = year {
        parts.push(yr.to_string());
    }
    let joined = parts.join(" ");
    let end = joined.floor_char_boundary(240);
    joined[..end].trim().to_owned()
}

async fn fetch_crossref_work_candidate<F: TextFetcher>(
    doi: &str,
    fetcher: &F,
) -> Option<CrossrefWorkCandidate> {
    let encoded_doi = encode_doi_for_url_path(doi)?;
    let api_url = Url::parse(&format!("https://api.crossref.org/works/{encoded_doi}")).ok()?;
    validate_public_url(&api_url).ok()?;
    let json_str = fetcher.fetch_text(&api_url, MAX_EXTERNAL_DOC_API_BYTES).await?;
    let mut cand = parse_crossref_work_candidate_json(&json_str)?;
    truncate_doc_summary(&mut cand.metadata);
    Some(cand)
}

async fn fetch_datacite_work_candidate<F: TextFetcher>(
    doi: &str,
    fetcher: &F,
) -> Option<CrossrefWorkCandidate> {
    let encoded_doi = encode_doi_for_url_path(doi)?;
    let api_url = Url::parse(&format!("https://api.datacite.org/dois/{encoded_doi}")).ok()?;
    validate_public_url(&api_url).ok()?;
    let json_str = fetcher.fetch_text(&api_url, MAX_EXTERNAL_DOC_API_BYTES).await?;
    let mut cand = parse_datacite_doi_json(&json_str)?;
    truncate_doc_summary(&mut cand.metadata);
    Some(cand)
}

async fn search_crossref_works<F: TextFetcher>(
    bibliographic_query: &str,
    fetcher: &F,
) -> Option<Vec<CrossrefWorkCandidate>> {
    let trimmed = bibliographic_query.trim();
    if trimmed.is_empty() {
        return None;
    }
    let api_url = Url::parse_with_params(
        "https://api.crossref.org/works",
        &[("query.bibliographic", trimmed), ("rows", "5")],
    )
    .ok()?;
    validate_public_url(&api_url).ok()?;
    let json_str = fetcher.fetch_text(&api_url, MAX_EXTERNAL_DOC_API_BYTES).await?;
    let mut candidates = parse_crossref_search_works_json(&json_str);
    for cand in &mut candidates {
        truncate_doc_summary(&mut cand.metadata);
    }
    (!candidates.is_empty()).then_some(candidates)
}

async fn extract_pages_with_pdftotext(pdf_path: &Path, last_page: u32) -> Option<String> {
    let last_page_str = last_page.max(1).to_string();
    let args = [
        OsStr::new("-f"),
        OsStr::new("1"),
        OsStr::new("-l"),
        OsStr::new(&last_page_str),
        OsStr::new("-enc"),
        OsStr::new("UTF-8"),
        pdf_path.as_os_str(),
        OsStr::new("-"),
    ];
    let buf = run_bounded_command_stdout(
        "pdftotext",
        args,
        MAX_PDFTOTEXT_OUTPUT_BYTES,
        PDFTOTEXT_TIMEOUT,
    )
    .await?;
    let text = String::from_utf8_lossy(&buf).into_owned();
    (!text.trim().is_empty()).then_some(text)
}

/// Distinguishes local filesystem I/O errors from EPUB validation/parsing errors when inspecting
/// a staged or stored EPUB file on disk (so server-side I/O failures map to 500 without leaking
/// host filesystem paths).
#[derive(Debug)]
pub enum EpubFileInspectError {
    Io(std::io::Error),
    Epub(EpubError),
}

/// Inspects an EPUB archive directly from an open local file descriptor on a blocking thread,
/// checking file type and size limits before parsing OPF metadata and optionally extracting its
/// raster cover image.
pub fn inspect_epub_file_blocking(
    path: &Path,
    extract_cover: bool,
) -> Result<(ExtractedDocumentMetadata, Option<EpubResource>), EpubFileInspectError> {
    let file = std::fs::File::open(path).map_err(EpubFileInspectError::Io)?;
    let meta = file.metadata().map_err(EpubFileInspectError::Io)?;
    if !meta.is_file() {
        return Err(EpubFileInspectError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "EPUB path is not a regular file",
        )));
    }
    if meta.len() > MAX_EPUB_ARCHIVE_BYTES as u64 {
        return Err(EpubFileInspectError::Epub(EpubError::TooLarge {
            max_bytes: MAX_EPUB_ARCHIVE_BYTES as u64,
        }));
    }
    let mut doc = EpubDocument::from_reader(file).map_err(EpubFileInspectError::Epub)?;
    let doc_meta = doc.metadata().to_document_metadata();
    let cover = if extract_cover { doc.extract_cover().ok().flatten() } else { None };
    Ok((doc_meta, cover))
}

/// Parses EPUB metadata (and optionally extracts its cover) off the async runtime using a shared
/// `Arc<[u8]>` handle so large archives up to 100 MiB are never cloned in RAM.
pub async fn inspect_epub_shared_bytes(
    bytes: Arc<[u8]>,
    extract_cover: bool,
) -> Result<(ExtractedDocumentMetadata, Option<EpubResource>), EpubError> {
    tokio::task::spawn_blocking(move || {
        let mut doc = EpubDocument::from_bytes(&bytes)?;
        let doc_meta = doc.metadata().to_document_metadata();
        let cover = if extract_cover { doc.extract_cover().ok().flatten() } else { None };
        Ok::<_, EpubError>((doc_meta, cover))
    })
    .await
    .map_err(|_| EpubError::InvalidArchive("EPUB metadata task failed".to_owned()))?
}

/// Persists an extracted EPUB cover image as a local `MediaType::Thumbnail` when `entry_id` does
/// not already have a local thumbnail, optionally respecting existing `entries.thumbnail_url` and
/// user edits (`edited_hlc`) so custom or cleared covers are never overwritten.
pub async fn store_cover_thumbnail_if_missing(
    media_store: &MediaStore,
    db: &Db,
    entry_id: &str,
    cover: Option<&EpubResource>,
    respect_entry_cover_and_edits: bool,
) -> bool {
    let Some(cover_res) = cover else {
        return false;
    };
    let Ok(existing_media) = db.media().list_for_item(entry_id).await else {
        return false;
    };
    if existing_media.iter().any(|m| m.media_type == MediaType::Thumbnail) {
        return false;
    }
    if respect_entry_cover_and_edits
        && let Ok(Some(entry)) = db.catalog().get_entry(entry_id).await
        && (entry.thumbnail_url.is_some()
            || roche_core::crdt::extract_entry_edited_hlc_from_value(Some(&entry.metadata))
                .is_some())
    {
        return false;
    }
    match media_store
        .store_thumbnail_with_db(db, entry_id, &cover_res.media_type, &cover_res.bytes)
        .await
    {
        Ok(Some(_)) => true,
        Ok(None) => false,
        Err(err) => {
            tracing::debug!(
                entry_id = %entry_id,
                error = %err,
                "Failed persisting extracted EPUB cover thumbnail"
            );
            false
        }
    }
}

/// Strips control characters, collapses ASCII/Unicode whitespace, and caps length to `max_chars`.
#[must_use]
pub fn sanitize_document_text(raw: &str, max_chars: usize) -> Option<String> {
    let filtered: String = raw.chars().map(|c| if c.is_control() { ' ' } else { c }).collect();
    let collapsed = filtered.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        return None;
    }
    let truncated: String = collapsed.chars().take(max_chars).collect();
    let trimmed = truncated.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

/// Resolves a clean document title across explicit user/manifest title, discovered document
/// metadata, filename stem, and format fallback.
#[must_use]
pub fn resolve_document_title(
    explicit_title: Option<&str>,
    discovered_title: Option<&str>,
    filename: Option<&str>,
    fallback: &str,
    max_chars: usize,
) -> String {
    for cand in [explicit_title, discovered_title] {
        if let Some(clean) = cand.and_then(|s| sanitize_document_text(s, max_chars)) {
            return clean;
        }
    }
    if let Some(fname) = filename
        && let Some(stem) = Path::new(fname).file_stem().and_then(|s| s.to_str())
    {
        let spaced = stem.replace(['_', '-'], " ");
        if let Some(clean) = sanitize_document_text(&spaced, max_chars) {
            return clean;
        }
    }
    fallback.to_owned()
}

/// Resolves a bounded plain-text document summary across explicit user/manifest summary and
/// discovered document description/abstract.
#[must_use]
pub fn resolve_document_summary(
    explicit_summary: Option<&str>,
    discovered_summary: Option<&str>,
) -> Option<String> {
    if let Some(explicit) = explicit_summary.map(str::trim).filter(|s| !s.is_empty()) {
        let clean = HtmlSanitizer::plain_text_truncate(explicit, MAX_SUMMARY_CHARS);
        if !clean.is_empty() {
            return Some(clean);
        }
    }
    discovered_summary.and_then(|raw| {
        let clean = HtmlSanitizer::plain_text_truncate(raw, MAX_SUMMARY_CHARS);
        (!clean.is_empty()).then_some(clean)
    })
}

/// Builds a deduplicated identifier list across optional `doc_sha256`, `doi`, `arxiv`, `isbn`,
/// and any extra identifiers so HTTP upload and CLI `import-docs` share identical dedup keys.
#[must_use]
pub fn build_document_identifiers(
    sha256_hex: Option<&str>,
    doi: Option<&str>,
    arxiv_id: Option<&str>,
    isbn: Option<&str>,
    extra: &[EntryIdentifier],
) -> Vec<EntryIdentifier> {
    let mut out = Vec::new();
    let mut seen: HashSet<(String, String)> = HashSet::new();
    let mut push = |scheme: &str, val: &str| {
        let s = scheme.trim().to_ascii_lowercase();
        let v =
            if s == "doc_sha256" { val.trim().to_ascii_lowercase() } else { val.trim().to_owned() };
        if !s.is_empty() && !v.is_empty() && seen.insert((s.clone(), v.clone())) {
            out.push(EntryIdentifier { scheme: s, value: v });
        }
    };
    if let Some(hash) = sha256_hex {
        push("doc_sha256", hash);
    }
    if let Some(d) = doi {
        push("doi", d);
    }
    if let Some(a) = arxiv_id {
        push("arxiv", a);
    }
    if let Some(i) = isbn {
        push("isbn", i);
    }
    for ident in extra {
        push(&ident.scheme, &ident.value);
    }
    out
}

/// Derives a canonical, Android-syncable public HTTPS URL for a PDF from (in priority order):
/// explicit manifest/upload URL, published (non-arXiv-DataCite) DOI, arXiv abstract URL, or
/// preprint DOI. Percent-encodes special DOI characters (`<`, `>`, `#`, `?`, `[`, `]`) safely.
#[must_use]
pub fn derive_pdf_canonical_url(
    explicit_url: Option<&str>,
    doi: Option<&str>,
    arxiv_id: Option<&str>,
) -> Option<String> {
    if let Some(u) = explicit_url.map(str::trim).filter(|s| !s.is_empty()) {
        return Some(u.to_owned());
    }
    if let Some(d) = doi
        && extract_arxiv_id_from_doi(d).is_none()
        && let Some(encoded) = encode_doi_for_url_path(d)
        && let Ok(parsed) = Url::parse(&format!("https://doi.org/{encoded}"))
        && validate_public_url(&parsed).is_ok()
    {
        return Some(parsed.to_string());
    }
    if let Some(aid) = arxiv_id {
        let clean = strip_arxiv_version(aid);
        if let Ok(parsed) = Url::parse(&format!("https://arxiv.org/abs/{clean}"))
            && validate_public_url(&parsed).is_ok()
        {
            return Some(parsed.to_string());
        }
    }
    doi.and_then(encode_doi_for_url_path).and_then(|enc| {
        let parsed = Url::parse(&format!("https://doi.org/{enc}")).ok()?;
        validate_public_url(&parsed).ok()?;
        Some(parsed.to_string())
    })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn build_synthetic_latex_pdf(content_stream: &str) -> Vec<u8> {
        let mut pdf = Vec::new();
        pdf.extend_from_slice(b"%PDF-1.5\n");
        pdf.extend_from_slice(b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        pdf.extend_from_slice(b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
        pdf.extend_from_slice(
            b"3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n",
        );
        pdf.extend_from_slice(
            format!("4 0 obj\n<< /Length {} >>\nstream\n", content_stream.len()).as_bytes(),
        );
        pdf.extend_from_slice(content_stream.as_bytes());
        pdf.extend_from_slice(b"\nendstream\nendobj\n");
        // Blank pdfTeX /Info dictionary like subnlogn.pdf
        pdf.extend_from_slice(
            b"5 0 obj\n<< /Title () /Author () /Producer (pdfTeX-1.40.25) /CreationDate (D:20261020103249+11'00') >>\nendobj\n",
        );
        pdf.extend_from_slice(b"%%EOF\n");
        pdf
    }

    #[tokio::test]
    async fn test_discover_pdf_metadata_handles_blank_latex_info_and_crossref_lookup() {
        let stream = "\
BT\n\
/F1 17.28 Tf\n\
100 720 Td (Integer multiplication in time O\\(n log n\\)) Tj\n\
/F1 12 Tf\n\
0 -28 Td (David Harvey and Joris van der Hoeven) Tj\n\
/F1 10 Tf\n\
0 -20 Td (October 20, 2026) Tj\n\
0 -28 Td (Abstract) Tj\n\
0 -14 Td (We prove that n-bit integers can be multiplied in O\\(n log n\\) bit operations. DOI: 10.4007/annals.2021.193.2.4) Tj\n\
ET\n";
        let pdf_bytes = build_synthetic_latex_pdf(stream);

        // 1. Offline discovery purely from compressed stream (no external fetcher)
        let no_fetcher: Option<&fn(&Url) -> Option<String>> = None;
        let offline = discover_pdf_metadata_from_bytes(
            pdf_bytes.clone(),
            None,
            Some("https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf".to_owned()),
            no_fetcher,
        )
        .await;
        assert_eq!(offline.title.as_deref(), Some("Integer multiplication in time O(n log n)"));
        assert_eq!(offline.authors, vec!["David Harvey", "Joris van der Hoeven"]);
        assert_eq!(offline.release_year, Some(2026));
        assert_eq!(offline.doi.as_deref(), Some("10.4007/annals.2021.193.2.4"));
        assert!(offline.summary.as_deref().unwrap_or("").contains("O(n log n)"));

        // 2. With Crossref lookup mocked, authoritative Crossref record upgrades metadata while
        // preserving PDF abstract when Crossref omits it.
        let mock_fetcher = |url: &Url| -> Option<String> {
            if url.as_str().contains("api.crossref.org/works/10.4007/annals.2021.193.2.4") {
                Some(
                    r#"{
                        "message": {
                            "title": ["Integer multiplication in time O(n log n) (Annals Edition)"],
                            "author": [
                                {"given": "David", "family": "Harvey"},
                                {"given": "Joris", "family": "van der Hoeven"}
                            ],
                            "published-print": {"date-parts": [[2021, 3, 1]]},
                            "DOI": "10.4007/annals.2021.193.2.4"
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };
        let online = discover_pdf_metadata_from_bytes(
            pdf_bytes,
            None,
            Some("https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf".to_owned()),
            Some(&mock_fetcher),
        )
        .await;
        assert_eq!(
            online.title.as_deref(),
            Some("Integer multiplication in time O(n log n) (Annals Edition)")
        );
        assert_eq!(online.authors, vec!["David Harvey", "Joris van der Hoeven"]);
        assert_eq!(online.release_year, Some(2021));
        assert!(online.summary.as_deref().unwrap_or("").contains("n-bit integers"));
    }

    #[tokio::test]
    async fn test_discover_verified_pdf_metadata_rejects_proceedings_doi_and_uses_search_and_arxiv_doi()
     {
        let stream = "\
BT\n\
/F1 16 Tf\n\
72 720 Td (A Large Scale Study of Programming Languages and Code Quality in Github) Tj\n\
/F1 11 Tf\n\
0 -24 Td (Baishakhi Ray and Daryl Posnett) Tj\n\
0 -18 Td (Proceedings DOI: 10.1145/2635868  arXiv:1408.1234v2) Tj\n\
ET\n";
        let pdf_bytes = build_synthetic_latex_pdf(stream);

        let mock_fetcher = |url: &Url| -> Option<String> {
            let s = url.as_str();
            if s.contains("export.arxiv.org/api/query") && s.contains("1408.1234") {
                Some(
                    r#"<?xml version="1.0" encoding="UTF-8"?>
                    <feed xmlns="http://www.w3.org/2005/Atom" xmlns:arxiv="http://arxiv.org/schemas/atom">
                      <title>ArXiv Query</title>
                      <entry>
                        <id>http://arxiv.org/abs/1408.1234v2</id>
                        <published>2014-08-05T00:00:00Z</published>
                        <title>A Large Scale Study of Programming Languages and Code Quality in Github</title>
                        <summary>Empirical study of 729 GitHub projects across 17 languages.</summary>
                        <author><name>Baishakhi Ray</name></author>
                        <author><name>Daryl Posnett</name></author>
                        <arxiv:doi>10.1145/2635868.2635922</arxiv:doi>
                      </entry>
                    </feed>"#
                        .to_owned(),
                )
            } else if s.contains("api.crossref.org/works/10.1145/2635868.2635922") {
                Some(
                    r#"{
                        "message": {
                            "type": "proceedings-article",
                            "DOI": "10.1145/2635868.2635922",
                            "title": ["A Large Scale Study of Programming Languages and Code Quality in Github"],
                            "author": [
                                {"given": "Baishakhi", "family": "Ray"},
                                {"given": "Daryl", "family": "Posnett"}
                            ],
                            "issued": {"date-parts": [[2014, 11, 11]]}
                        }
                    }"#
                    .to_owned(),
                )
            } else if s.contains("api.crossref.org/works/10.1145/2635868") {
                Some(
                    r#"{
                        "message": {
                            "type": "proceedings",
                            "DOI": "10.1145/2635868",
                            "title": ["Proceedings of FSE 2014"],
                            "issued": {"date-parts": [[2014]]}
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };

        let authors = vec!["Baishakhi Ray".to_owned(), "Daryl Posnett".to_owned()];
        let verified = discover_verified_pdf_metadata(
            pdf_bytes,
            None,
            None,
            DocumentIdentifierHint {
                title: Some(
                    "A Large Scale Study of Programming Languages and Code Quality in Github",
                ),
                authors: &authors,
                release_year: Some(2014),
                doi: None,
                arxiv_id: None,
            },
            Some(&mock_fetcher),
        )
        .await;

        assert_eq!(verified.doi.as_deref(), Some("10.1145/2635868.2635922"));
        assert_eq!(verified.arxiv_id.as_deref(), Some("1408.1234"));
        assert_eq!(verified.release_year, Some(2014));
        assert!(verified.summary.as_deref().unwrap().contains("729 GitHub projects"));
    }

    #[tokio::test]
    async fn test_discover_verified_pdf_metadata_falls_back_to_crossref_search_and_drops_bogus_doi()
    {
        let stream = "\
BT\n\
/F1 16 Tf\n\
72 720 Td (On the Criteria To Be Used in Decomposing Systems into Modules) Tj\n\
/F1 11 Tf\n\
0 -24 Td (David L. Parnas) Tj\n\
0 -18 Td (See prior work 10.1145/0000000.unrelated) Tj\n\
ET\n";
        let pdf_bytes = build_synthetic_latex_pdf(stream);

        let mock_fetcher = |url: &Url| -> Option<String> {
            let s = url.as_str();
            if s.contains("api.crossref.org/works/10.1145/0000000.unrelated") {
                Some(
                    r#"{
                        "message": {
                            "type": "journal-article",
                            "DOI": "10.1145/0000000.unrelated",
                            "title": ["Totally Unrelated Cited Paper"],
                            "author": [{"given": "Other", "family": "Person"}],
                            "issued": {"date-parts": [[1970]]}
                        }
                    }"#
                    .to_owned(),
                )
            } else if s.contains("api.crossref.org/works?query.bibliographic=") {
                Some(
                    r#"{
                        "message": {
                            "items": [
                                {
                                    "type": "journal-article",
                                    "DOI": "10.1145/361598.361623",
                                    "title": ["On the criteria to be used in decomposing systems into modules"],
                                    "author": [{"given": "D. L.", "family": "Parnas"}],
                                    "issued": {"date-parts": [[1972, 12]]}
                                }
                            ]
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };

        let authors = vec!["David L. Parnas".to_owned()];
        let verified = discover_verified_pdf_metadata(
            pdf_bytes.clone(),
            None,
            None,
            DocumentIdentifierHint {
                title: Some("On the Criteria To Be Used in Decomposing Systems into Modules"),
                authors: &authors,
                release_year: Some(1972),
                doi: None,
                arxiv_id: None,
            },
            Some(&mock_fetcher),
        )
        .await;
        assert_eq!(verified.doi.as_deref(), Some("10.1145/361598.361623"));
        assert!(verified.arxiv_id.is_none());

        let reject_only_fetcher = |url: &Url| -> Option<String> {
            if url.as_str().contains("10.1145/0000000.unrelated") {
                Some(
                    r#"{
                        "message": {
                            "type": "journal-article",
                            "DOI": "10.1145/0000000.unrelated",
                            "title": ["Totally Unrelated Cited Paper"],
                            "author": [{"given": "Other", "family": "Person"}],
                            "issued": {"date-parts": [[1970]]}
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };
        let rejected = discover_verified_pdf_metadata(
            pdf_bytes,
            None,
            None,
            DocumentIdentifierHint {
                title: Some("On the Criteria To Be Used in Decomposing Systems into Modules"),
                authors: &authors,
                release_year: Some(1972),
                doi: None,
                arxiv_id: None,
            },
            Some(&reject_only_fetcher),
        )
        .await;
        assert!(rejected.doi.is_none(), "unrelated embedded DOI must be rejected");
    }

    #[tokio::test]
    async fn test_discover_verified_pdf_metadata_rejects_leaked_arxiv_doi_and_error_entries() {
        let stream_arxiv = "\
BT\n\
/F1 16 Tf\n\
72 720 Td (Sound Empirical Evaluation of Compilers) Tj\n\
/F1 11 Tf\n\
0 -24 Td (Ada Lovelace) Tj\n\
0 -18 Td (arXiv:2401.11111) Tj\n\
ET\n";
        let pdf_arxiv = build_synthetic_latex_pdf(stream_arxiv);
        let proc_leak_fetcher = |url: &Url| -> Option<String> {
            let s = url.as_str();
            if s.contains("export.arxiv.org/api/query") && s.contains("2401.11111") {
                Some(
                    r#"<?xml version="1.0" encoding="UTF-8"?>
                    <feed xmlns="http://www.w3.org/2005/Atom" xmlns:arxiv="http://arxiv.org/schemas/atom">
                      <entry>
                        <id>http://arxiv.org/abs/2401.11111v1</id>
                        <published>2024-01-10T00:00:00Z</published>
                        <title>Sound Empirical Evaluation of Compilers</title>
                        <summary>Compiler testing study.</summary>
                        <author><name>Ada Lovelace</name></author>
                        <arxiv:doi>10.1145/9999999</arxiv:doi>
                      </entry>
                    </feed>"#
                        .to_owned(),
                )
            } else if s.contains("api.crossref.org/works/10.1145/9999999") {
                Some(
                    r#"{"message":{"type":"proceedings","DOI":"10.1145/9999999","title":["Proceedings of PLDI 2024"],"issued":{"date-parts":[[2024]]}}}"#
                        .to_owned(),
                )
            } else {
                None
            }
        };
        let res_no_leak = discover_verified_pdf_metadata(
            pdf_arxiv,
            None,
            None,
            DocumentIdentifierHint::default(),
            Some(&proc_leak_fetcher),
        )
        .await;
        assert_eq!(res_no_leak.arxiv_id.as_deref(), Some("2401.11111"));
        assert!(
            res_no_leak.doi.is_none(),
            "rejected proceedings <arxiv:doi> must not leak into out.doi"
        );

        let empty_pdf =
            build_synthetic_latex_pdf("BT /F1 10 Tf 72 720 Td (arXiv:9999.99999) Tj ET");
        let err_arxiv_fetcher = |url: &Url| -> Option<String> {
            if url.as_str().contains("export.arxiv.org/api/query") {
                Some(
                    r#"<?xml version="1.0" encoding="UTF-8"?>
                    <feed xmlns="http://www.w3.org/2005/Atom">
                      <entry>
                        <id>http://arxiv.org/api/errors#incorrect_id_format</id>
                        <title>Error</title>
                        <summary>incorrect id format</summary>
                        <author><name>arXiv api core</name></author>
                      </entry>
                    </feed>"#
                        .to_owned(),
                )
            } else {
                None
            }
        };
        let err_res = discover_verified_pdf_metadata(
            empty_pdf,
            None,
            None,
            DocumentIdentifierHint::default(),
            Some(&err_arxiv_fetcher),
        )
        .await;
        assert!(err_res.arxiv_id.is_none(), "arXiv API error entry must not be accepted");
        assert_ne!(err_res.title.as_deref(), Some("Error"));
    }

    #[tokio::test]
    async fn test_discover_verified_pdf_metadata_ignores_creation_date_and_uses_datacite_fallback()
    {
        let classic_stream = "\
BT\n\
/F1 16 Tf\n\
72 720 Td (On the Criteria To Be Used in Decomposing Systems into Modules) Tj\n\
/F1 11 Tf\n\
0 -24 Td (David L. Parnas) Tj\n\
ET\n";
        let classic_pdf = build_synthetic_latex_pdf(classic_stream);
        let classic_fetcher = |url: &Url| -> Option<String> {
            let s = url.as_str();
            if s.contains("api.crossref.org/works?query.bibliographic=") {
                assert!(
                    !s.contains("2026"),
                    "PDF /CreationDate year 2026 must not poison Crossref search query: {s}"
                );
                Some(
                    r#"{
                        "message": {
                            "items": [{
                                "type": "journal-article",
                                "DOI": "10.1145/361598.361623",
                                "title": ["On the criteria to be used in decomposing systems into modules"],
                                "author": [{"given": "D. L.", "family": "Parnas"}],
                                "issued": {"date-parts": [[1972, 12]]}
                            }]
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };
        let classic_res = discover_verified_pdf_metadata(
            classic_pdf,
            None,
            None,
            DocumentIdentifierHint::default(),
            Some(&classic_fetcher),
        )
        .await;
        assert_eq!(classic_res.doi.as_deref(), Some("10.1145/361598.361623"));
        assert_eq!(classic_res.release_year, Some(1972));

        let lipics_stream = "\
BT\n\
/F1 16 Tf\n\
72 720 Td (Empirical Type Soundness) Tj\n\
/F1 11 Tf\n\
0 -24 Td (Ada Lovelace) Tj\n\
0 -18 Td (DOI: 10.4230/LIPIcs.ECOOP.2021.12) Tj\n\
ET\n";
        let lipics_pdf = build_synthetic_latex_pdf(lipics_stream);
        let datacite_fetcher = |url: &Url| -> Option<String> {
            if url.as_str().contains("api.datacite.org/dois/10.4230/lipics.ecoop.2021.12") {
                Some(
                    r#"{
                        "data": {
                            "attributes": {
                                "doi": "10.4230/LIPIcs.ECOOP.2021.12",
                                "titles": [{"title": "Empirical Type Soundness"}],
                                "creators": [{"givenName": "Ada", "familyName": "Lovelace"}],
                                "publicationYear": 2021,
                                "types": {"resourceTypeGeneral": "ConferencePaper"}
                            }
                        }
                    }"#
                    .to_owned(),
                )
            } else {
                None
            }
        };
        let dc_res = discover_verified_pdf_metadata(
            lipics_pdf,
            None,
            None,
            DocumentIdentifierHint::default(),
            Some(&datacite_fetcher),
        )
        .await;
        assert_eq!(dc_res.doi.as_deref(), Some("10.4230/lipics.ecoop.2021.12"));
    }

    #[tokio::test]
    async fn test_resolve_paper_reader_html_prefers_arxiv_html5_and_falls_back_to_pdf() {
        let arxiv_html = r#"<!doctype html>
            <html><body><div class="ltx_document"><article>
              <p>We establish an optimal lower bound for dynamic connectivity in planar graphs using amortized potential functions across arbitrary update sequences, proving tightness up to logarithmic factors in every dense regime.</p>
              <p>Our construction extends classic separator decompositions to handle arbitrary insertions and deletions while preserving worst-case query bounds.</p>
            </article></div></body></html>"#;
        let hit_fetcher = |url: &Url| -> Option<String> {
            (url.as_str() == "https://arxiv.org/html/2401.12345").then(|| arxiv_html.to_owned())
        };

        // Layer-1 hit must return arXiv HTML5 even when fallback PDF bytes are invalid.
        let hit = resolve_paper_reader_html(
            Some("2401.12345"),
            None,
            Some(b"not-a-pdf".to_vec()),
            None,
            Some(&hit_fetcher),
        )
        .await
        .expect("Layer-1 arXiv HTML5 hit should return sanitized HTML");
        assert!(hit.contains("optimal lower bound for dynamic connectivity"));

        // Layer-1 miss falls back to PDF reflow on valid synthetic PDF bytes.
        let miss_fetcher = |_url: &Url| -> Option<String> { None };
        let pdf_stream = "\
BT\n\
/F1 12 Tf\n\
72 720 Td (1 Introduction) Tj\n\
/F1 10 Tf\n\
0 -20 Td (We analyze cache-oblivious matrix transposition across hierarchical memory models.) Tj\n\
0 -14 Td (This synthetic paragraph provides enough prose for pure-Rust PDF reflow extraction.) Tj\n\
0 -14 Td (Additional methodological details confirm that Layer 2 executes on arXiv HTML5 miss.) Tj\n\
ET\n";
        let fallback_pdf = build_synthetic_latex_pdf(pdf_stream);
        let fallback = resolve_paper_reader_html(
            Some("2401.12345"),
            None,
            Some(fallback_pdf),
            None,
            Some(&miss_fetcher),
        )
        .await
        .expect("Layer-1 miss should fall back to PDF reflow");
        assert!(fallback.contains("cache-oblivious matrix transposition"));
    }

    #[test]
    fn test_truncate_doc_summary_strips_html_and_preserves_math_inequalities() {
        let mut meta = ExtractedDocumentMetadata {
            summary: Some(
                "<p>In <i>Nature</i>, we prove $x < y$ and $z > w$ for Vec<T> &mdash; key.</p>"
                    .to_owned(),
            ),
            ..ExtractedDocumentMetadata::default()
        };
        truncate_doc_summary(&mut meta);
        assert_eq!(
            meta.summary.as_deref(),
            Some("In Nature, we prove $x < y$ and $z > w$ for Vec<T> — key.")
        );
    }
}
