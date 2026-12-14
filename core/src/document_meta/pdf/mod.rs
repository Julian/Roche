mod cmap;
mod layout;
mod stream;
mod xmp;

use chrono::{DateTime, Datelike, Utc};

pub use self::layout::{LayoutLine, extract_pdf_pages_lines};
use self::{
    stream::{MAX_PDF_SCAN_BYTES, find_pdf_dict_string, find_subslice},
    xmp::{extract_xmp_packet, parse_xmp_metadata},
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

pub(super) fn find_pdf_header_offset(pdf_bytes: &[u8]) -> Option<usize> {
    if pdf_bytes.len() < 5 {
        return None;
    }
    let scan_end = pdf_bytes.len().min(PDF_HEADER_SCAN_BYTES);
    find_subslice(&pdf_bytes[..scan_end], b"%PDF-")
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

/// Extracts bibliographic metadata directly from raw PDF bytes using:
/// 1. PDF `/Info` dictionary & embedded XMP metadata (`<x:xmpmeta>`), filtering software junk.
/// 2. Pure-Rust first-page content stream decompression (`FlateDecode`) and layout-aware text
///    extraction (`Tf` font sizes, `Td`/`Tm` coordinates, `TJ`/`Tj` runs, `ToUnicode` `CMap`, and
///    OT1 Computer Modern ligatures) fed into academic header heuristics.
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
    let info_meta = extract_info_and_xmp(bounded, source_url);
    let pages = extract_pdf_pages_lines(bounded, 2);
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

    if let Some(raw_plain) = page1_plain_text.filter(|s| !s.trim().is_empty()) {
        let front_plain = strip_references_section(raw_plain);
        let mut plain_meta = extract_metadata_from_plain_text(front_plain);
        if plain_meta.title.as_deref().is_some_and(|t| is_placeholder_entry_title(t, source_url)) {
            plain_meta.title = None;
        }
        if let (Some(layout_year), Some(plain_dt)) =
            (layout_meta.release_year, plain_meta.published_at)
            && plain_dt.year() != layout_year
        {
            plain_meta.published_at = None;
        }
        layout_meta.fill_missing_from(plain_meta);
        if front_text.is_empty() {
            front_plain.clone_into(&mut front_text);
        }
    }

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

fn extract_info_and_xmp(bytes: &[u8], source_url: Option<&str>) -> PdfInfoAndXmp {
    let mut out = PdfInfoAndXmp::default();

    // 1. Parse XMP packet (`<x:xmpmeta ...>...</x:xmpmeta>`) if present
    if let Some(xmp_xml) = extract_xmp_packet(bytes) {
        parse_xmp_metadata(&xmp_xml, source_url, &mut out);
    }

    // 2. Parse classic PDF `/Info` dictionary keys (`/Title`, `/Author`, `/Subject`, `/CreationDate`)
    if out.title.is_none()
        && let Some(raw_title) = find_pdf_dict_string(bytes, b"/Title")
    {
        let clean = collapse_whitespace(&raw_title);
        if !clean.is_empty()
            && !is_junk_pdf_title(&clean)
            && !is_placeholder_entry_title(&clean, source_url)
        {
            out.title = Some(clean);
        }
    }
    if out.authors.is_empty()
        && let Some(raw_author) = find_pdf_dict_string(bytes, b"/Author")
    {
        let clean = collapse_whitespace(&raw_author);
        if !clean.is_empty() && !is_junk_pdf_author(&clean) {
            let split = split_author_names(&clean);
            if split.is_empty() {
                out.authors = vec![clean];
            } else {
                out.authors = split;
            }
        }
    }
    if let Some(raw_subj) = find_pdf_dict_string(bytes, b"/Subject") {
        let clean = collapse_whitespace(&raw_subj);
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
    if let Some(raw_kw) = find_pdf_dict_string(bytes, b"/Keywords") {
        let clean = collapse_whitespace(&raw_kw);
        for d in extract_all_dois_from_text(&clean) {
            out.record_doi(d);
        }
        for aid in extract_all_arxiv_ids_from_text(&clean) {
            out.record_arxiv_id(aid);
        }
    }
    if out.creation_date.is_none()
        && let Some(raw_date) = find_pdf_dict_string(bytes, b"/CreationDate")
    {
        out.creation_date = parse_pdf_date(&raw_date);
    }
    if let Some(raw_doi) =
        find_pdf_dict_string(bytes, b"/doi").or_else(|| find_pdf_dict_string(bytes, b"/DOI"))
    {
        for d in extract_all_dois_from_text(&raw_doi) {
            out.record_doi(d);
        }
    }

    out
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::io::Write;

    use flate2::{Compression, write::ZlibEncoder};

    use super::*;

    fn build_minimal_pdf(info_dict: &str, page1_stream: &str) -> Vec<u8> {
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(page1_stream.as_bytes()).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut pdf = Vec::new();
        pdf.extend_from_slice(b"%PDF-1.5\n");
        pdf.extend_from_slice(format!("1 0 obj\n<< {info_dict} >>\nendobj\n").as_bytes());
        pdf.extend_from_slice(
            format!("2 0 obj\n<< /Length {} /Filter /FlateDecode >>\nstream\n", compressed.len())
                .as_bytes(),
        );
        pdf.extend_from_slice(&compressed);
        pdf.extend_from_slice(b"\nendstream\nendobj\n%%EOF\n");
        pdf
    }

    #[test]
    fn test_extract_pdf_metadata_from_latex_page1_when_info_blank() {
        let stream = r"BT
/F38 17.2154 Tf 182.797 665.305 Td [(On)-302(the)-302(recen)26(tly)-302(p)1(r)-1(op)-26(osed)]TJ/F40 17.2154 Tf 179.934 0 Td [(o)]TJ/F38 17.2154 Tf 8.104 0 Td [(\050)]TJ/F40 17.2154 Tf 6.096 0 Td [(n)]TJ/F38 17.2154 Tf 12.931 0 Td [(log)]TJ/F40 17.2154 Tf 23.183 0 Td [(n)]TJ/F38 17.2154 Tf 10.062 0 Td [(\051)]TJ -226.793 -21.918 Td [(in)26(teger)-302(m)26(ultiplication)-302(algorithm)]TJ
/F39 11.9552 Tf 32.712 -37.086 Td [(Da)27(vid)-326(Harv)27(ey)82(,)-327(UNSW)-326(Sydney)]TJ
29.337 -31.233 Td [(20th)-326(Octob)-27(er)-327(2026)]TJ
/F64 9.9626 Tf 25.719 -28.319 Td [(Abstract)]TJ
/F28 9.9626 Tf -169.865 -18.978 Td [(I)-413(o\013er)-414(some)-413(thoughts)-414(about)-413(the)-413(algorithm.)]TJ
ET";
        let pdf =
            build_minimal_pdf("/Title() /Author() /CreationDate (D:20261020135200+11'00')", stream);
        let meta = extract_pdf_metadata(&pdf);
        assert_eq!(
            meta.title.as_deref(),
            Some("On the recently proposed o(n log n) integer multiplication algorithm")
        );
        assert_eq!(meta.authors, vec!["David Harvey"]);
        assert_eq!(meta.release_year, Some(2026));
        assert_eq!(meta.published_at.unwrap().format("%Y-%m-%d").to_string(), "2026-10-20");
        assert_eq!(meta.summary.as_deref(), Some("I offer some thoughts about the algorithm."));
    }

    #[test]
    fn test_extract_pdf_metadata_prefers_clean_info_and_ignores_junk() {
        let stream = "BT /F1 16 Tf 72 720 Td (Real Paper Title) Tj /F2 11 Tf 0 -24 Td (Alice Smith and Bob Jones) Tj ET";
        let pdf = build_minimal_pdf("/Title (Microsoft Word - draft.docx) /Author (Admin)", stream);
        let meta = extract_pdf_metadata(&pdf);
        assert_eq!(meta.title.as_deref(), Some("Real Paper Title"));
        assert_eq!(meta.authors, vec!["Alice Smith", "Bob Jones"]);

        let good_info = build_minimal_pdf(
            "/Title (Attention Is All You Need) /Author (Ashish Vaswani; Noam Shazeer) /CreationDate (D:20170612000000Z)",
            "",
        );
        let meta2 = extract_pdf_metadata(&good_info);
        assert_eq!(meta2.title.as_deref(), Some("Attention Is All You Need"));
        assert_eq!(meta2.authors, vec!["Ashish Vaswani", "Noam Shazeer"]);
        assert_eq!(meta2.release_year, Some(2017));
    }

    #[test]
    fn test_extract_pdf_metadata_detects_math_font_runs_as_latex() {
        let stream = r"BT
/F38 17.2154 Tf 182.797 665.305 Td [(On)-302(the)-302(recen)26(tly)-302(p)1(r)-1(op)-26(osed)]TJ/F40 17.2154 Tf 179.934 0 Td [(o)]TJ/F38 17.2154 Tf 8.104 0 Td [(\050)]TJ/F40 17.2154 Tf 6.096 0 Td [(n)]TJ/F38 17.2154 Tf 12.931 0 Td [(log)]TJ/F40 17.2154 Tf 23.183 0 Td [(n)]TJ/F38 17.2154 Tf 10.062 0 Td [(\051)]TJ -226.793 -21.918 Td [(in)26(teger)-302(m)26(ultiplication)-302(algorithm)]TJ
/F39 11.9552 Tf 32.712 -37.086 Td [(Da)27(vid)-326(Harv)27(ey)82(,)-327(UNSW)-326(Sydney)]TJ
29.337 -31.233 Td [(20th)-326(Octob)-27(er)-327(2026)]TJ
/F64 9.9626 Tf 25.719 -28.319 Td [(Abstract)]TJ
/F28 9.9626 Tf -169.865 -18.978 Td [(We)-300(study)]TJ /F40 9.9626 Tf 50 0 Td [(n)]TJ /F31 9.9626 Tf 12 0 Td [(important)]TJ /F28 9.9626 Tf 55 0 Td [(bounds.)]TJ
ET";
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(stream.as_bytes()).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut pdf = Vec::new();
        pdf.extend_from_slice(b"%PDF-1.5\n");
        pdf.extend_from_slice(b"1 0 obj\n<< /Title() /Author() >>\nendobj\n");
        pdf.extend_from_slice(
            b"3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /FRQZFX+CMR17 >>\nendobj\n",
        );
        pdf.extend_from_slice(
            b"4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /ENDZGJ+CMMI12 >>\nendobj\n",
        );
        pdf.extend_from_slice(
            b"5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /GJXXPT+CMTI10 >>\nendobj\n",
        );
        pdf.extend_from_slice(
            b"6 0 obj\n<< /Resources << /Font << /F38 3 0 R /F40 4 0 R /F31 5 0 R >> >> >>\nendobj\n",
        );
        pdf.extend_from_slice(
            format!("2 0 obj\n<< /Length {} /Filter /FlateDecode >>\nstream\n", compressed.len())
                .as_bytes(),
        );
        pdf.extend_from_slice(&compressed);
        pdf.extend_from_slice(b"\nendstream\nendobj\n%%EOF\n");

        let meta = extract_pdf_metadata(&pdf);
        assert_eq!(
            meta.title.as_deref(),
            Some("On the recently proposed $o(n \\log n)$ integer multiplication algorithm")
        );
        // CMTI text italics (`important`) must NOT be wrapped in `$...$`
        assert_eq!(meta.summary.as_deref(), Some("We study $n$ important bounds."));
    }

    #[test]
    fn test_extract_pdf_metadata_reads_doi_and_arxiv_from_subject_keywords_and_xmp() {
        let mut pdf = build_minimal_pdf(
            "/Title (Empirical Study of Types) /Author (Alice Smith) /Subject (ACM OOPSLA doi:10.1145/3133873) /Keywords (software engineering, arXiv:1707.01234)",
            "",
        );
        // Append XMP with dc:description (>= 25 chars) so out.summary is already populated before /Subject runs
        pdf.extend_from_slice(
            b"<x:xmpmeta><dc:description><rdf:Alt><rdf:li>XMP abstract text describing empirical type studies.</rdf:li></rdf:Alt></dc:description></x:xmpmeta>\n",
        );
        let meta = extract_pdf_metadata(&pdf);
        assert_eq!(
            meta.summary.as_deref(),
            Some("XMP abstract text describing empirical type studies.")
        );
        assert_eq!(meta.doi.as_deref(), Some("10.1145/3133873"));
        assert_eq!(meta.arxiv_id.as_deref(), Some("1707.01234"));

        let mut xmp_id_pdf = build_minimal_pdf("/Title (Preprint Study) /Author (Bob Jones)", "");
        xmp_id_pdf.extend_from_slice(
            b"<x:xmpmeta><dc:identifier rdf:resource=\"urn:skip\"/><dc:identifier>doi:10.1109/ICSE.2019.00042</dc:identifier></x:xmpmeta>\n",
        );
        let meta2 = extract_pdf_metadata(&xmp_id_pdf);
        assert_eq!(meta2.doi.as_deref(), Some("10.1109/icse.2019.00042"));

        // Attribute shorthand prism:doi + multiple DOIs across /Subject and /Keywords
        let mut multi_doi_pdf = build_minimal_pdf(
            "/Title (Multi DOI Paper) /Author (Carol Lin) /Subject (Proc 10.1145/2635868) /Keywords (doi:10.1145/2635868.2635922) /CreationDate (D:20250101000000Z)",
            "",
        );
        multi_doi_pdf.extend_from_slice(
            b"<x:xmpmeta><rdf:Description prism:doi=\"10.1145/2635868.9999999\"/></x:xmpmeta>\n",
        );
        let full = extract_pdf_metadata_with_front_text(&multi_doi_pdf);
        assert!(full.year_is_creation_date_only);
        assert!(full.info_dois.contains(&"10.1145/2635868.9999999".to_owned()));
        assert!(full.info_dois.contains(&"10.1145/2635868".to_owned()));
        assert!(full.info_dois.contains(&"10.1145/2635868.2635922".to_owned()));
    }

    #[test]
    fn test_winansi_windows_1252_decoding_preserves_extended_punctuation() {
        // Windows-1252 bytes in 0x80..=0x9F: ™ (0x99), Œ (0x8C), † (0x86), Š (0x8A), — (0x97)
        let raw = [b'R', b'o', b'c', b'h', b'e', 0x99, b' ', 0x8C, b' ', 0x86, b' ', 0x8A, 0x97];
        let decoded = stream::decode_pdf_text_bytes(&raw);
        assert_eq!(decoded, "Roche™ Œ † Š—");
        assert_eq!(stream::decode_winansi_byte(0x99), '™');
        assert_eq!(stream::decode_winansi_byte(0x8C), 'Œ');
        assert_eq!(stream::decode_winansi_byte(0x86), '†');
        assert_eq!(stream::decode_winansi_byte(0x8A), 'Š');
        assert_eq!(stream::decode_winansi_byte(0x97), '—');
    }

    #[test]
    fn test_tounicode_cmaps_are_scoped_per_font_without_glyph_id_collision() {
        // Two subsetted fonts F1 and F2 both assign glyph code 0x0001..=0x0005 to different
        // Unicode strings. A global merged CMap would clobber F2's glyphs with F1's.
        let cmap_f1 = b"beginbfchar\n\
            <0001> <0041>\n\
            <0002> <006C>\n\
            <0003> <0070>\n\
            <0004> <0068>\n\
            <0005> <0061>\n\
            endbfchar\n";
        let cmap_f2 = b"beginbfchar\n\
            <0001> <004F>\n\
            <0002> <006D>\n\
            <0003> <0065>\n\
            <0004> <0067>\n\
            <0005> <0061>\n\
            endbfchar\n";
        let content_stream = b"BT\n\
            /F1 16 Tf 72 720 Td <00010002000300040005> Tj\n\
            /F2 16 Tf 60 0 Td <00010002000300040005> Tj\n\
            ET\n";

        let mut pdf = Vec::new();
        pdf.extend_from_slice(b"%PDF-1.5\n");
        pdf.extend_from_slice(
            b"3 0 obj\n<< /Type /Font /Subtype /Type0 /BaseFont /AAA+FontOne /ToUnicode 10 0 R >>\nendobj\n",
        );
        pdf.extend_from_slice(
            b"4 0 obj\n<< /Type /Font /Subtype /Type0 /BaseFont /BBB+FontTwo /ToUnicode 11 0 R >>\nendobj\n",
        );
        pdf.extend_from_slice(
            b"5 0 obj\n<< /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> >>\nendobj\n",
        );
        pdf.extend_from_slice(
            format!("10 0 obj\n<< /Length {} >>\nstream\n", cmap_f1.len()).as_bytes(),
        );
        pdf.extend_from_slice(cmap_f1);
        pdf.extend_from_slice(b"\nendstream\nendobj\n");
        pdf.extend_from_slice(
            format!("11 0 obj\n<< /Length {} >>\nstream\n", cmap_f2.len()).as_bytes(),
        );
        pdf.extend_from_slice(cmap_f2);
        pdf.extend_from_slice(b"\nendstream\nendobj\n");
        pdf.extend_from_slice(
            format!("12 0 obj\n<< /Length {} >>\nstream\n", content_stream.len()).as_bytes(),
        );
        pdf.extend_from_slice(content_stream);
        pdf.extend_from_slice(b"\nendstream\nendobj\n%%EOF\n");

        let pages = extract_pdf_pages_lines(&pdf, 1);
        assert_eq!(pages.len(), 1);
        assert_eq!(pages[0].len(), 1);
        assert_eq!(pages[0][0].text, "Alpha Omega");
    }

    #[test]
    fn test_extract_pdf_metadata_with_options_handles_offset_header_placeholder_url_and_fallback() {
        let mut pdf = b"LEADING-BOM-JUNK".to_vec();
        pdf.extend_from_slice(&build_minimal_pdf(
            "/Title (My Paper File.pdf) /CreationDate (D:20260501120000Z)",
            "",
        ));
        let fallback_page1 = "\
Deep Algebraic Algorithms
Ada Lovelace and Alan Turing
1979
Abstract
We develop a fast algebraic algorithm with near-linear complexity for symbolic computation.
References
[1] Cited Work 10.1145/9999999.0000001
";
        let res = extract_pdf_metadata_with_options(
            &pdf,
            Some("https://example.org/papers/My%20Paper%20File.pdf"),
            Some(fallback_page1),
        );
        assert_eq!(res.metadata.title.as_deref(), Some("Deep Algebraic Algorithms"));
        assert_eq!(res.metadata.authors, vec!["Ada Lovelace", "Alan Turing"]);
        // Page-1 bare year (1979) conflicts with /CreationDate (2026), so published_at is cleared.
        assert_eq!(res.metadata.release_year, Some(1979));
        assert!(res.metadata.published_at.is_none());
        // References section DOI must NOT leak into extracted metadata.
        assert!(res.metadata.doi.is_none());
    }

    #[test]
    fn test_preceding_image_stream_does_not_poison_following_content_stream_dict() {
        let stream = "BT\n/F1 17 Tf\n100 720 Td (Fast Modular Multiplication) Tj\n/F1 12 Tf\n0 -24 Td (Grace Hopper) Tj\n0 -20 Td (March 10, 2024) Tj\nET\n";
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(stream.as_bytes()).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut pdf = b"%PDF-1.5\n".to_vec();
        pdf.extend_from_slice(
            b"1 0 obj << /Subtype /Image /Filter /DCTDecode /Length 4 >>\nstream\nABCD\nendstream\nendobj\n",
        );
        pdf.extend_from_slice(
            format!("2 0 obj << /Length {} /Filter /FlateDecode >>\nstream\n", compressed.len())
                .as_bytes(),
        );
        pdf.extend_from_slice(&compressed);
        pdf.extend_from_slice(
            b"\nendstream\nendobj\n3 0 obj << /CreationDate (D:20261101120000Z) >> endobj\n%%EOF\n",
        );

        let meta = extract_pdf_metadata(&pdf);
        assert_eq!(meta.title.as_deref(), Some("Fast Modular Multiplication"));
        assert_eq!(meta.authors, vec!["Grace Hopper"]);
        assert_eq!(meta.release_year, Some(2024));
        assert_eq!(meta.published_at_iso().as_deref(), Some("2024-03-10T12:00:00Z"));
    }

    #[test]
    fn test_dict_boundary_ignores_name_substrings_and_guards_conflicting_plain_date() {
        // Polish 5: `/Myendobj` and `/endobj` inside the current dictionary must NOT truncate
        // `/Filter /FlateDecode` before `stream`.
        let stream = "BT\n/F1 17 Tf\n100 720 Td (Classic Paper From 1979) Tj\n/F1 12 Tf\n0 -24 Td (Donald Knuth) Tj\n0 -20 Td (1979) Tj\nET\n";
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(stream.as_bytes()).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut pdf = b"%PDF-1.5\n".to_vec();
        pdf.extend_from_slice(
            format!(
                "2 0 obj << /Filter /FlateDecode /Myendobj 1 /endobj 2 /Length {} >>\nstream\n",
                compressed.len()
            )
            .as_bytes(),
        );
        pdf.extend_from_slice(&compressed);
        pdf.extend_from_slice(b"\nendstream\nendobj\n%%EOF\n");

        // Polish 6: Layout found bare year 1979; a conflicting plain-text date from 2024 must not
        // overwrite or pair `published_at` with `release_year = 1979`.
        let conflicting_plain = "Classic Paper From 1979\nDonald Knuth\nMarch 10, 2024\n";
        let res = extract_pdf_metadata_with_options(&pdf, None, Some(conflicting_plain));
        assert_eq!(res.metadata.title.as_deref(), Some("Classic Paper From 1979"));
        assert_eq!(res.metadata.release_year, Some(1979));
        assert!(res.metadata.published_at.is_none());
    }
}
