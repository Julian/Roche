// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::document_meta::{
    ExtractedDocumentMetadata, ParsedPublicationDate, encode_doi_for_url_path,
    extract_arxiv_id_from_text, extract_doi_from_text, extract_metadata_from_plain_text,
    extract_pdf_metadata_with_options, is_placeholder_entry_title, parse_crossref_work_json,
    parse_publication_date_str, split_author_names, strip_references_section,
};

const MAX_FFI_PDF_BYTES: usize = 25 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedPublicationDate {
    pub published_at: Option<String>,
    pub release_year: Option<i32>,
}

impl From<ParsedPublicationDate> for FfiParsedPublicationDate {
    fn from(date: ParsedPublicationDate) -> Self {
        Self { published_at: date.published_at_iso(), release_year: date.release_year }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiExtractedDocumentMetadata {
    pub title: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<String>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub doi: Option<String>,
    pub arxiv_id: Option<String>,
    pub isbn: Option<String>,
}

impl From<ExtractedDocumentMetadata> for FfiExtractedDocumentMetadata {
    fn from(meta: ExtractedDocumentMetadata) -> Self {
        let published_at = meta.published_at_iso();
        Self {
            title: meta.title,
            authors: meta.authors,
            published_at,
            release_year: meta.release_year,
            summary: meta.summary,
            doi: meta.doi,
            arxiv_id: meta.arxiv_id,
            isbn: meta.isbn,
        }
    }
}

// ---------------------------------------------------------------------------
// Document Identifiers, Titles, Dates, and External API Parsers
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn doc_extract_doi_from_text(text: String) -> Option<String> {
    extract_doi_from_text(&text)
}

#[uniffi::export]
#[must_use]
pub fn doc_encode_doi_url_path(doi: String) -> Option<String> {
    encode_doi_for_url_path(&doi)
}

#[uniffi::export]
#[must_use]
pub fn doc_extract_arxiv_id_from_text(text: String) -> Option<String> {
    extract_arxiv_id_from_text(&text)
}

#[uniffi::export]
#[must_use]
pub fn doc_is_placeholder_entry_title(title: String, url: Option<String>) -> bool {
    is_placeholder_entry_title(&title, url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn doc_parse_publication_date(raw: String) -> Option<FfiParsedPublicationDate> {
    parse_publication_date_str(&raw).map(FfiParsedPublicationDate::from)
}

#[uniffi::export]
#[must_use]
pub fn doc_parse_crossref_work_json(raw_json: String) -> Option<FfiExtractedDocumentMetadata> {
    parse_crossref_work_json(&raw_json).map(FfiExtractedDocumentMetadata::from)
}

// ---------------------------------------------------------------------------
// Document Heuristics & PDF Metadata Extraction
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn doc_split_author_names(raw: String) -> Vec<String> {
    split_author_names(&raw)
}

#[uniffi::export]
#[must_use]
pub fn doc_extract_metadata_from_plain_text(
    text: String,
    source_url: Option<String>,
) -> FfiExtractedDocumentMetadata {
    let front = strip_references_section(&text);
    let mut meta = extract_metadata_from_plain_text(front);
    if meta
        .title
        .as_deref()
        .is_some_and(|title| is_placeholder_entry_title(title, source_url.as_deref()))
    {
        meta.title = None;
    }
    FfiExtractedDocumentMetadata::from(meta)
}

#[uniffi::export]
#[must_use]
pub fn doc_extract_pdf_metadata(
    pdf_bytes: Vec<u8>,
    source_url: Option<String>,
    page1_plain_text: Option<String>,
) -> FfiExtractedDocumentMetadata {
    let bounded = &pdf_bytes[..pdf_bytes.len().min(MAX_FFI_PDF_BYTES)];
    let extracted = extract_pdf_metadata_with_options(
        bounded,
        source_url.as_deref(),
        page1_plain_text.as_deref(),
    );
    FfiExtractedDocumentMetadata::from(extracted.metadata)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_document_identifiers_dates_titles_and_crossref_ffi() {
        assert_eq!(
            doc_extract_doi_from_text("Ref: doi:10.48550/arXiv.2301.07041, 2023.".to_owned())
                .as_deref(),
            Some("10.48550/arxiv.2301.07041")
        );
        assert_eq!(
            doc_encode_doi_url_path("10.1002/<1661>3.0".to_owned()).as_deref(),
            Some("10.1002/%3C1661%3E3.0")
        );
        assert_eq!(
            doc_extract_arxiv_id_from_text("See arXiv:2301.07041v2 [cs.DS]".to_owned()).as_deref(),
            Some("2301.07041v2")
        );
        assert!(doc_is_placeholder_entry_title(
            "subnlogn.pdf".to_owned(),
            Some("https://example.org/subnlogn.pdf".to_owned())
        ));

        let pdf_date = doc_parse_publication_date("D:20261020103249+11'00'".to_owned()).unwrap();
        assert_eq!(pdf_date.release_year, Some(2026));
        assert_eq!(pdf_date.published_at.as_deref(), Some("2026-10-19T23:32:49Z"));

        let crossref = doc_parse_crossref_work_json(
            r#"{"message":{"title":["Fast Algorithms"],"author":[{"given":"Ada","family":"Lovelace"}],"published-print":{"date-parts":[[2021,3,1]]},"DOI":"10.4007/ANNALS.2021.193.2.4","abstract":"<jats:p>A &amp; B bound.</jats:p>"}}"#.to_owned(),
        )
        .unwrap();
        assert_eq!(crossref.title.as_deref(), Some("Fast Algorithms"));
        assert_eq!(crossref.authors, vec!["Ada Lovelace"]);
        assert_eq!(crossref.published_at.as_deref(), Some("2021-03-01T12:00:00Z"));
        assert_eq!(crossref.summary.as_deref(), Some("A & B bound."));
        assert_eq!(crossref.doi.as_deref(), Some("10.4007/annals.2021.193.2.4"));
    }

    #[test]
    fn test_document_heuristics_and_pdf_metadata_ffi() {
        assert_eq!(
            doc_split_author_names("Alice Smith and Margaret Hamilton".to_owned()),
            vec!["Alice Smith", "Margaret Hamilton"]
        );
        assert_eq!(
            doc_split_author_names("MIT Computer Science Laboratory".to_owned()),
            Vec::<String>::new()
        );

        let plain = doc_extract_metadata_from_plain_text(
            "subnlogn.pdf\nAda Lovelace\n2024\nReferences\n[1] Cited 10.1145/9999999.0000001 arXiv:1901.00001\n"
                .to_owned(),
            Some("https://example.org/subnlogn.pdf".to_owned()),
        );
        assert!(plain.title.is_none());
        assert_eq!(plain.authors, vec!["Ada Lovelace"]);
        assert_eq!(plain.release_year, Some(2024));
        assert!(plain.doi.is_none());
        assert!(plain.arxiv_id.is_none());

        // Non-PDF bytes return empty metadata cleanly.
        let non_pdf = doc_extract_pdf_metadata(b"<html>/Title (Fake)</html>".to_vec(), None, None);
        assert!(non_pdf.title.is_none());

        // Minimal PDF with XMP and page-1 fallback text.
        let pdf = b"%PDF-1.5\n1 0 obj << /Title (Untitled) /Author (Ada Lovelace) /CreationDate (D:20240501120000Z) >> endobj\n<x:xmpmeta><dc:title><rdf:Alt><rdf:li>Notes on the Analytical Engine</rdf:li></rdf:Alt></dc:title><prism:doi>10.1000/analytical.1843</prism:doi></x:xmpmeta>\n%%EOF\n";
        let extracted = doc_extract_pdf_metadata(pdf.to_vec(), None, None);
        assert_eq!(extracted.title.as_deref(), Some("Notes on the Analytical Engine"));
        assert_eq!(extracted.authors, vec!["Ada Lovelace"]);
        assert_eq!(extracted.release_year, Some(2024));
        assert_eq!(extracted.doi.as_deref(), Some("10.1000/analytical.1843"));
    }
}
