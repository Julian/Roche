mod cmap;
mod decode;
mod encoding;
mod layout;
mod preflight;
#[cfg(test)]
mod tests;
mod xmp;

use chrono::{DateTime, Datelike, Utc};
use hayro_syntax::{
    Pdf,
    metadata::Metadata,
    object::{Dict, Name, Stream, String as PdfString, dict::keys},
};

pub use self::layout::{LayoutLine, extract_pdf_pages_lines};
use self::{
    decode::decode_stream_bounded,
    encoding::{MAX_PDF_SCAN_BYTES, MAX_XMP_BYTES, convert_hayro_datetime, decode_pdf_info_text},
    preflight::{PreflightResult, inspect_pdf_preflight},
    xmp::{extract_xmp_from_stream_bytes, extract_xmp_packet, parse_xmp_metadata},
};
use super::{
    ExtractedDocumentMetadata, collapse_whitespace,
    dates::parse_pdf_date,
    extract_all_arxiv_ids_from_text, extract_all_dois_from_text, extract_metadata_from_plain_text,
    heuristics::{
        extract_metadata_from_layout_lines, is_junk_pdf_author, is_junk_pdf_title,
        split_author_names,
    },
    is_placeholder_entry_title, strip_references_section,
};

const PDF_HEADER_SCAN_BYTES: usize = 1_024;
const MAX_TRAILERLESS_INFO_SCAN_OBJECTS: usize = 128;

pub(super) fn find_pdf_header_offset(pdf_bytes: &[u8]) -> Option<usize> {
    crate::classify::find_pdf_header_offset(pdf_bytes, PDF_HEADER_SCAN_BYTES - 5)
}

#[derive(Debug, Default)]
struct PdfInfoAndXmp {
    title: Option<String>,
    authors: Vec<String>,
    summary: Option<String>,
    creation_date: Option<DateTime<Utc>>,
    doi: Option<String>,
    arxiv_id: Option<String>,
    all_dois: Vec<String>,
    all_arxiv_ids: Vec<String>,
}

impl PdfInfoAndXmp {
    fn record_doi(&mut self, doi: String) {
        if !self.all_dois.contains(&doi) {
            self.all_dois.push(doi.clone());
        }
        if self.doi.is_none() {
            self.doi = Some(doi);
        }
    }

    fn record_arxiv_id(&mut self, id: String) {
        if !self.all_arxiv_ids.contains(&id) {
            self.all_arxiv_ids.push(id.clone());
        }
        if self.arxiv_id.is_none() {
            self.arxiv_id = Some(id);
        }
    }
}

/// Full single-pass result of pure-Rust PDF metadata and front-matter extraction.
#[derive(Debug, Default, Clone)]
pub struct PdfMetadataExtraction {
    pub metadata: ExtractedDocumentMetadata,
    pub front_text: String,
    pub info_dois: Vec<String>,
    pub info_arxiv_ids: Vec<String>,
    /// `true` when `metadata.release_year` was derived solely from PDF `/CreationDate` rather
    /// than a publication date printed on page 1 (important so modern re-typeset/scanned copies
    /// of classic papers are not rejected on publication year during Crossref verification).
    pub year_is_creation_date_only: bool,
}

/// Extracts bibliographic metadata directly from raw PDF bytes.
#[cfg(test)]
#[must_use]
fn extract_pdf_metadata(pdf_bytes: &[u8]) -> ExtractedDocumentMetadata {
    extract_pdf_metadata_with_front_text(pdf_bytes).metadata
}

/// Extracts bibliographic metadata and front-page text directly from raw PDF bytes.
///
/// Uses `/Info`, embedded XMP, and pure-Rust content-stream layout extraction, also returning
/// extracted text from pages 1–2, all candidate DOIs/arXiv IDs found in `/Info` + XMP, and
/// whether `release_year` came only from `/CreationDate`.
#[must_use]
pub fn extract_pdf_metadata_with_front_text(pdf_bytes: &[u8]) -> PdfMetadataExtraction {
    extract_pdf_metadata_with_options(pdf_bytes, None, None)
}

/// Full PDF metadata extraction with optional `source_url` placeholder-title filtering and an
/// optional caller-supplied page-1 plain-text fallback (e.g. Android `PdfRenderer` text).
#[must_use]
pub fn extract_pdf_metadata_with_options(
    pdf_bytes: &[u8],
    source_url: Option<&str>,
    page1_plain_text: Option<&str>,
) -> PdfMetadataExtraction {
    let Some(header_offset) = find_pdf_header_offset(pdf_bytes) else {
        return PdfMetadataExtraction::default();
    };
    let aligned = &pdf_bytes[header_offset..];
    let bounded = &aligned[..aligned.len().min(MAX_PDF_SCAN_BYTES)];

    let (info_meta, pages) = if let Some(preflight) = inspect_pdf_preflight(bounded)
        && let Ok(pdf) = Pdf::new(bounded.to_vec())
    {
        (
            extract_info_and_xmp_from_pdf(&pdf, bounded, preflight, source_url),
            layout::extract_pages_lines_from_pdf(&pdf, 2),
        )
    } else {
        let mut info = PdfInfoAndXmp::default();
        if let Some(xmp_xml) = extract_xmp_packet(bounded) {
            parse_xmp_metadata(&xmp_xml, source_url, &mut info);
        }
        (info, Vec::new())
    };

    let page1_lines = pages.first().map_or(&[][..], Vec::as_slice);
    let mut layout_meta = extract_metadata_from_layout_lines(page1_lines);
    if layout_meta.title.as_deref().is_some_and(|t| is_placeholder_entry_title(t, source_url)) {
        layout_meta.title = None;
    }
    let mut front_text = pages
        .into_iter()
        .flat_map(IntoIterator::into_iter)
        .map(|l| l.text)
        .collect::<Vec<_>>()
        .join("\n");

    apply_page1_plain_fallback(page1_plain_text, source_url, &mut layout_meta, &mut front_text);

    combine_pdf_metadata(info_meta, layout_meta, front_text)
}

fn apply_page1_plain_fallback(
    page1_plain_text: Option<&str>,
    source_url: Option<&str>,
    layout_meta: &mut ExtractedDocumentMetadata,
    front_text: &mut String,
) {
    let Some(raw_plain) = page1_plain_text.filter(|s| !s.trim().is_empty()) else {
        return;
    };
    let front_plain = strip_references_section(raw_plain);
    let mut plain_meta = extract_metadata_from_plain_text(front_plain);
    if plain_meta.title.as_deref().is_some_and(|t| is_placeholder_entry_title(t, source_url)) {
        plain_meta.title = None;
    }
    if let (Some(layout_year), Some(plain_dt)) = (layout_meta.release_year, plain_meta.published_at)
        && plain_dt.year() != layout_year
    {
        plain_meta.published_at = None;
    }
    layout_meta.fill_missing_from(plain_meta);
    if front_text.is_empty() {
        front_plain.clone_into(front_text);
    }
}

fn combine_pdf_metadata(
    info_meta: PdfInfoAndXmp,
    mut layout_meta: ExtractedDocumentMetadata,
    front_text: String,
) -> PdfMetadataExtraction {
    // Combine: prefer clean Info/XMP title/author when present, but fall back to page-1 layout
    // (critical for LaTeX/pdfTeX papers where `/Title()` and `/Author()` are empty).
    // For publication date, prefer explicit page-1 date over PDF `/CreationDate`, and avoid
    // pairing a `/CreationDate` timestamp with a conflicting printed page-1 `release_year`.
    let title = info_meta.title.or_else(|| layout_meta.title.take());
    let authors = if info_meta.authors.is_empty() {
        std::mem::take(&mut layout_meta.authors)
    } else {
        info_meta.authors
    };
    let year_is_creation_date_only = layout_meta.release_year.is_none()
        && layout_meta.published_at.is_none()
        && info_meta.creation_date.is_some();
    let published_at =
        match (layout_meta.published_at, layout_meta.release_year, info_meta.creation_date) {
            (Some(dt), _, _) => Some(dt),
            (None, Some(layout_year), Some(info_dt)) if info_dt.year() == layout_year => {
                Some(info_dt)
            }
            (None, Some(_), _) => None,
            (None, None, info_dt) => info_dt,
        };
    let release_year = layout_meta.release_year.or_else(|| published_at.map(|dt| dt.year()));
    let summary = layout_meta.summary.or(info_meta.summary);
    let doi = info_meta.doi.or(layout_meta.doi);
    let arxiv_id = info_meta.arxiv_id.or(layout_meta.arxiv_id);

    PdfMetadataExtraction {
        metadata: ExtractedDocumentMetadata {
            title,
            authors,
            published_at,
            release_year,
            summary,
            doi,
            arxiv_id,
            isbn: None,
        },
        front_text,
        info_dois: info_meta.all_dois,
        info_arxiv_ids: info_meta.all_arxiv_ids,
        year_is_creation_date_only,
    }
}

fn extract_info_and_xmp_from_pdf(
    pdf: &Pdf,
    raw_bytes: &[u8],
    preflight: PreflightResult,
    source_url: Option<&str>,
) -> PdfInfoAndXmp {
    let mut out = PdfInfoAndXmp::default();

    // 1. Parse XMP metadata from `/Root -> /Metadata` (with bounded raw fallback if absent)
    if let Some(xmp_xml) = extract_xmp_from_pdf(pdf, raw_bytes) {
        parse_xmp_metadata(&xmp_xml, source_url, &mut out);
    }

    // 2. Prefer resolving the trailer `/Info` dictionary directly (following `/Prev` chains and
    //    `/ObjStm` compression) so Roche's `parse_pdf_date` noon convention and `/doi`/`/DOI` keys
    //    are preserved; fall back to `pdf.metadata()` when trailer `/Info` is absent.
    if let Some(info_id) = preflight.info_ref
        && let Some(dict) = pdf.xref().get::<Dict<'_>>(info_id)
    {
        apply_info_dict_fields(&dict, source_url, &mut out);
    } else {
        let meta = pdf.metadata();
        apply_hayro_metadata(meta, source_url, &mut out);
        if is_metadata_empty(meta) && !preflight.has_startxref {
            // Trailer-less PDF where `hayro-syntax` succeeded via brute-force xref recovery.
            for obj in pdf.objects().into_iter().take(MAX_TRAILERLESS_INFO_SCAN_OBJECTS) {
                if let Some(dict) = obj.into_dict()
                    && is_info_dict_candidate(&dict)
                {
                    apply_info_dict_fields(&dict, source_url, &mut out);
                }
            }
        }
    }

    out
}

fn extract_xmp_from_pdf(pdf: &Pdf, raw_bytes: &[u8]) -> Option<String> {
    if let Some(catalog) = pdf.xref().get::<Dict<'_>>(pdf.xref().root_id())
        && let Some(meta_stream) = catalog.get::<Stream<'_>>(keys::METADATA)
        && let Some(decoded) = decode_stream_bounded(&meta_stream, MAX_XMP_BYTES)
        && let Some(xmp) = extract_xmp_from_stream_bytes(&decoded)
    {
        return Some(xmp);
    }
    extract_xmp_packet(raw_bytes)
}

fn apply_hayro_metadata(meta: &Metadata, source_url: Option<&str>, out: &mut PdfInfoAndXmp) {
    if let Some(raw_title) = meta.title.as_deref() {
        apply_title_bytes(raw_title, source_url, out);
    }
    if let Some(raw_author) = meta.author.as_deref() {
        apply_author_bytes(raw_author, out);
    }
    if let Some(raw_subj) = meta.subject.as_deref() {
        apply_subject_bytes(raw_subj, out);
    }
    if let Some(raw_kw) = meta.keywords.as_deref() {
        apply_keywords_bytes(raw_kw, out);
    }
    if out.creation_date.is_none()
        && let Some(dt) = meta.creation_date.as_ref()
    {
        out.creation_date = convert_hayro_datetime(dt);
    }
}

fn apply_info_dict_fields(dict: &Dict<'_>, source_url: Option<&str>, out: &mut PdfInfoAndXmp) {
    if let Some(raw_title) = dict.get::<PdfString<'_>>(keys::TITLE) {
        apply_title_bytes(raw_title.as_bytes(), source_url, out);
    }
    if let Some(raw_author) = dict.get::<PdfString<'_>>(keys::AUTHOR) {
        apply_author_bytes(raw_author.as_bytes(), out);
    }
    if let Some(raw_subj) = dict.get::<PdfString<'_>>(keys::SUBJECT) {
        apply_subject_bytes(raw_subj.as_bytes(), out);
    }
    if let Some(raw_kw) = dict.get::<PdfString<'_>>(keys::KEYWORDS) {
        apply_keywords_bytes(raw_kw.as_bytes(), out);
    }
    if out.creation_date.is_none()
        && let Some(raw_date) = dict.get::<PdfString<'_>>(keys::CREATION_DATE)
    {
        let decoded = decode_pdf_info_text(raw_date.as_bytes());
        out.creation_date = parse_pdf_date(&decoded);
    }
    if let Some(raw_doi) =
        dict.get::<PdfString<'_>>(b"doi").or_else(|| dict.get::<PdfString<'_>>(b"DOI"))
    {
        let decoded = decode_pdf_info_text(raw_doi.as_bytes());
        for d in extract_all_dois_from_text(&decoded) {
            out.record_doi(d);
        }
    }
}

fn is_info_dict_candidate(dict: &Dict<'_>) -> bool {
    if let Some(ty) = dict.get::<Name<'_>>(keys::TYPE)
        && matches!(
            ty.as_ref(),
            keys::CATALOG
                | keys::PAGES
                | keys::PAGE
                | keys::FONT
                | keys::XOBJECT
                | keys::XREF
                | keys::OBJ_STM
                | keys::ANNOT
                | keys::EXT_G_STATE
        )
    {
        return false;
    }
    dict.get::<PdfString<'_>>(keys::TITLE).is_some()
        || dict.get::<PdfString<'_>>(keys::AUTHOR).is_some()
        || dict.get::<PdfString<'_>>(keys::SUBJECT).is_some()
        || dict.get::<PdfString<'_>>(keys::KEYWORDS).is_some()
        || dict.get::<PdfString<'_>>(keys::CREATION_DATE).is_some()
        || dict.get::<PdfString<'_>>(b"doi").is_some()
        || dict.get::<PdfString<'_>>(b"DOI").is_some()
}

fn apply_title_bytes(raw: &[u8], source_url: Option<&str>, out: &mut PdfInfoAndXmp) {
    if out.title.is_some() {
        return;
    }
    let clean = collapse_whitespace(&decode_pdf_info_text(raw));
    if !clean.is_empty()
        && !is_junk_pdf_title(&clean)
        && !is_placeholder_entry_title(&clean, source_url)
    {
        out.title = Some(clean);
    }
}

fn apply_author_bytes(raw: &[u8], out: &mut PdfInfoAndXmp) {
    if !out.authors.is_empty() {
        return;
    }
    let clean = collapse_whitespace(&decode_pdf_info_text(raw));
    if !clean.is_empty() && !is_junk_pdf_author(&clean) {
        let split = split_author_names(&clean);
        out.authors = if split.is_empty() { vec![clean] } else { split };
    }
}

fn apply_subject_bytes(raw: &[u8], out: &mut PdfInfoAndXmp) {
    let clean = collapse_whitespace(&decode_pdf_info_text(raw));
    for d in extract_all_dois_from_text(&clean) {
        out.record_doi(d);
    }
    for aid in extract_all_arxiv_ids_from_text(&clean) {
        out.record_arxiv_id(aid);
    }
    if out.summary.is_none() && clean.len() >= 25 {
        out.summary = Some(clean);
    }
}

fn apply_keywords_bytes(raw: &[u8], out: &mut PdfInfoAndXmp) {
    let clean = collapse_whitespace(&decode_pdf_info_text(raw));
    for d in extract_all_dois_from_text(&clean) {
        out.record_doi(d);
    }
    for aid in extract_all_arxiv_ids_from_text(&clean) {
        out.record_arxiv_id(aid);
    }
}

const fn is_metadata_empty(meta: &Metadata) -> bool {
    meta.title.is_none()
        && meta.author.is_none()
        && meta.subject.is_none()
        && meta.keywords.is_none()
        && meta.creation_date.is_none()
}
