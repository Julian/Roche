mod dates;
mod external_apis;
mod heuristics;
mod identifiers;
mod pdf;
mod title;
mod verify;

use serde::{Deserialize, Serialize};

pub(crate) use self::identifiers::is_valid_isbn_checksum;
pub use self::{
    dates::{ParsedPublicationDate, parse_publication_date_str},
    external_apis::{
        CrossrefWorkCandidate, parse_crossref_search_works_json,
        parse_crossref_work_candidate_json, parse_crossref_work_json, parse_datacite_doi_json,
    },
    heuristics::{extract_metadata_from_plain_text, split_author_names},
    identifiers::{
        encode_doi_for_url_path, extract_all_arxiv_ids_from_text, extract_all_dois_from_text,
        extract_arxiv_id_from_doi, extract_arxiv_id_from_text, extract_doi_from_text,
        normalize_doi, normalize_isbn, strip_references_section,
    },
    pdf::{
        LayoutLine, PdfMetadataExtraction, extract_pdf_metadata_with_front_text,
        extract_pdf_metadata_with_options, extract_pdf_pages_lines,
    },
    title::{is_auxiliary_document_title, is_placeholder_entry_title},
    verify::{
        crossref_work_matches_paper, document_metadata_matches_paper,
        select_verified_crossref_match,
    },
};

/// Structured bibliographic metadata auto-discovered from a PDF, HTML page, arXiv, or Crossref.
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ExtractedDocumentMetadata {
    pub title: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<crate::UtcDateTime>,
    pub release_year: Option<i32>,
    pub summary: Option<String>,
    pub doi: Option<String>,
    pub arxiv_id: Option<String>,
    pub isbn: Option<String>,
}

impl ExtractedDocumentMetadata {
    #[must_use]
    pub const fn is_empty(&self) -> bool {
        self.title.is_none()
            && self.authors.is_empty()
            && self.published_at.is_none()
            && self.release_year.is_none()
            && self.summary.is_none()
            && self.doi.is_none()
            && self.arxiv_id.is_none()
            && self.isbn.is_none()
    }

    /// Merges lower-priority `fallback` fields into `self` without overwriting populated fields.
    pub fn fill_missing_from(&mut self, fallback: Self) {
        if self.title.is_none() {
            self.title = fallback.title;
        }
        if self.authors.is_empty() {
            self.authors = fallback.authors;
        }
        if self.published_at.is_none() {
            self.published_at = fallback.published_at;
        }
        if self.release_year.is_none() {
            self.release_year =
                fallback.release_year.or_else(|| self.published_at.map(crate::UtcDateTime::year));
        }
        if self.summary.is_none() {
            self.summary = fallback.summary;
        }
        if self.doi.is_none() {
            self.doi = fallback.doi;
        }
        if self.arxiv_id.is_none() {
            self.arxiv_id = fallback.arxiv_id;
        }
        if self.isbn.is_none() {
            self.isbn = fallback.isbn;
        }
    }
}

/// Extracts bibliographic metadata from plain document text, truncating before any
/// `References`/`Bibliography` section and clearing titles that look like URL/filename
/// placeholders for `source_url`.
#[must_use]
pub fn extract_metadata_from_plain_text_cleaned(
    text: &str,
    source_url: Option<&str>,
) -> ExtractedDocumentMetadata {
    let front = strip_references_section(text);
    let mut meta = extract_metadata_from_plain_text(front);
    if meta.title.as_deref().is_some_and(|title| is_placeholder_entry_title(title, source_url)) {
        meta.title = None;
    }
    meta
}

pub(crate) fn collapse_whitespace(raw: &str) -> String {
    raw.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub(crate) fn strip_prefix_ignore_ascii_case<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    if s.len() >= prefix.len()
        && s.is_char_boundary(prefix.len())
        && s[..prefix.len()].eq_ignore_ascii_case(prefix)
    {
        Some(&s[prefix.len()..])
    } else {
        None
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_doi_and_isbn() {
        assert_eq!(
            normalize_doi("https://doi.org/10.1145/3453483.3454032.").as_deref(),
            Some("10.1145/3453483.3454032")
        );
        assert_eq!(normalize_doi("DOI: 10.1000/XYZ-123").as_deref(), Some("10.1000/xyz-123"));
        assert!(normalize_doi("not-a-doi").is_none());

        assert_eq!(normalize_isbn("ISBN 978-0-14-312755-0").as_deref(), Some("9780143127550"));
        assert_eq!(normalize_isbn("0-201-63361-2").as_deref(), Some("0201633612"));
        assert_eq!(normalize_isbn("0-8044-2957-x").as_deref(), Some("080442957X"));
        assert!(normalize_isbn("12345").is_none());
    }

    #[test]
    fn test_extract_doi_and_arxiv_from_text() {
        let text = "Published in STOC 2026. https://doi.org/10.1145/3564246.3585200, see also arXiv:2610.01234v1 [cs.DS].";
        assert_eq!(extract_doi_from_text(text).as_deref(), Some("10.1145/3564246.3585200"));
        assert_eq!(extract_arxiv_id_from_text(text).as_deref(), Some("2610.01234v1"));
    }

    #[test]
    fn test_placeholder_entry_title_detection() {
        let url = Some("https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf");
        assert!(is_placeholder_entry_title("subnlogn.pdf", url));
        assert!(is_placeholder_entry_title("subnlogn", url));
        assert!(is_placeholder_entry_title(
            "https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf",
            url
        ));
        assert!(is_placeholder_entry_title("web.maths.unsw.edu.au — PDF", url));
        assert!(is_placeholder_entry_title("arXiv:2401.12345v2", None));
        assert!(!is_placeholder_entry_title(
            "On the recently proposed o(n log n) integer multiplication algorithm",
            url
        ));
        let epub_url = Some("https://books.example.org/files/frankenstein.epub");
        assert!(is_placeholder_entry_title("frankenstein.epub", epub_url));
        assert!(is_placeholder_entry_title("frankenstein", epub_url));
        assert!(is_placeholder_entry_title(
            "pg84-images",
            Some("https://books.example.org/files/pg84-images.epub")
        ));
        assert!(!is_placeholder_entry_title("Frankenstein", epub_url));
        assert!(!is_placeholder_entry_title(
            "Frankenstein",
            Some("https://books.example.org/files/Frankenstein.epub")
        ));
        assert!(!is_placeholder_entry_title("1984", Some("https://books.example.org/1984.epub")));
        assert!(!is_placeholder_entry_title(
            "Catch-22",
            Some("https://books.example.org/Catch-22.epub")
        ));
        assert!(!is_placeholder_entry_title(
            "Slaughterhouse-Five",
            Some("https://books.example.org/Slaughterhouse-Five.epub")
        ));
        assert!(!is_placeholder_entry_title(
            "羅生門",
            Some("https://books.example.org/%E7%BE%85%E7%94%9F%E9%96%80.epub")
        ));
    }

    #[test]
    fn test_parse_publication_date_str_variants() {
        let d1 = parse_publication_date_str("20th October 2026").unwrap();
        assert_eq!(d1.release_year, Some(2026));
        assert_eq!(d1.published_at.unwrap().to_ymd_string(), "2026-10-20");

        let d2 = parse_publication_date_str("October 20, 2026").unwrap();
        assert_eq!(d2.release_year, Some(2026));
        assert_eq!(d2.published_at.unwrap().to_ymd_string(), "2026-10-20");

        let d3 = parse_publication_date_str("2026-10-20").unwrap();
        assert_eq!(d3.release_year, Some(2026));
        assert_eq!(d3.published_at.unwrap().to_ymd_string(), "2026-10-20");

        let d4 = parse_publication_date_str("D:20261020135200+11'00'").unwrap();
        assert_eq!(d4.release_year, Some(2026));
        assert_eq!(d4.published_at.unwrap().to_ymd_string(), "2026-10-20");

        let d5 = parse_publication_date_str("1979").unwrap();
        assert_eq!(d5.release_year, Some(1979));
        assert!(d5.published_at.is_none());
    }

    #[test]
    fn test_parse_crossref_work_json() {
        let json = r#"{
            "status": "ok",
            "message": {
                "DOI": "10.1145/3453483.3454032",
                "title": ["Integer multiplication in time O(n log n)"],
                "author": [
                    {"given": "David", "family": "Harvey"},
                    {"given": "Joris", "family": "van der Hoeven"}
                ],
                "published-print": {"date-parts": [[2021, 3, 15]]},
                "abstract": "<jats:p>We show how to multiply two n-bit integers.</jats:p>"
            }
        }"#;
        let meta = parse_crossref_work_json(json).unwrap();
        assert_eq!(meta.title.as_deref(), Some("Integer multiplication in time O(n log n)"));
        assert_eq!(meta.authors, vec!["David Harvey", "Joris van der Hoeven"]);
        assert_eq!(meta.release_year, Some(2021));
        assert_eq!(meta.published_at.unwrap().to_ymd_string(), "2021-03-15");
        assert_eq!(meta.summary.as_deref(), Some("We show how to multiply two n-bit integers."));
        assert_eq!(meta.doi.as_deref(), Some("10.1145/3453483.3454032"));
    }

    #[test]
    fn test_plain_text_academic_paper_header_extraction() {
        let text = "\
On the recently proposed o(n log n)
integer multiplication algorithm
David Harvey, UNSW Sydney
20th October 2026
Abstract
I offer some thoughts about the recently proposed integer multiplication algorithm whose
complexity is claimed to be o(n log n) bit operations.

1 Executive summary
I have not checked most of the details.
";
        let meta = extract_metadata_from_plain_text(text);
        assert_eq!(
            meta.title.as_deref(),
            Some("On the recently proposed o(n log n) integer multiplication algorithm")
        );
        assert_eq!(meta.authors, vec!["David Harvey"]);
        assert_eq!(meta.release_year, Some(2026));
        assert_eq!(meta.published_at.unwrap().to_ymd_string(), "2026-10-20");
        assert!(meta.summary.as_deref().unwrap().starts_with("I offer some thoughts"));

        let cleaned_placeholder = extract_metadata_from_plain_text_cleaned(
            "subnlogn.pdf\nAda Lovelace\n2024\nReferences\n[1] Cited 10.1145/9999999.0000001 arXiv:1901.00001\n",
            Some("https://example.org/subnlogn.pdf"),
        );
        assert!(cleaned_placeholder.title.is_none());
        assert_eq!(cleaned_placeholder.authors, vec!["Ada Lovelace"]);
        assert_eq!(cleaned_placeholder.release_year, Some(2024));
        assert!(cleaned_placeholder.doi.is_none());
        assert!(cleaned_placeholder.arxiv_id.is_none());
    }

    #[test]
    fn test_utf8_char_boundary_safety_and_crossref_jats_title() {
        // Multi-byte UTF-8 prefixes must never panic on ASCII prefix slicing
        assert!(normalize_doi("a🎉").is_none());
        assert!(normalize_doi("doi:🎉").is_none());
        assert_eq!(split_author_names("🎉x"), Vec::<String>::new());
        assert_eq!(split_author_names("by 🎉 Alice Smith"), vec!["🎉 Alice Smith"]);
        let _ = extract_metadata_from_plain_text("a🎉\nAbstract🎉\n🎉x\nBody text line.");

        // Crossref titles containing JATS/HTML inline tags and entities must be cleaned safely
        let json = r#"{
            "message": {
                "DOI": "10.1000/jats-title",
                "title": ["Study of <italic>o(n log n)</italic> &amp; <sub>2</sub> bounds"],
                "abstract": "<jats:p>We prove x &lt; y &amp; &lt;script&gt; stays text &#x2014; QED.</jats:p>",
                "published": {"date-parts": [[2025, 6, 1]]}
            }
        }"#;
        let meta = parse_crossref_work_json(json).unwrap();
        assert_eq!(meta.title.as_deref(), Some("Study of <i>o(n log n)</i> & <sub>2</sub> bounds"));
        assert_eq!(
            meta.summary.as_deref(),
            Some("We prove x < y & <script> stays text \u{2014} QED.")
        );
        assert_eq!(meta.release_year, Some(2025));
    }

    #[test]
    fn test_extract_all_dois_arxiv_from_doi_and_strip_references() {
        let text = "\
A Large Scale Study of Programming Languages and Code Quality in Github
Proceedings DOI: 10.1145/2635868
Article DOI: https://doi.org/10.1145/2635868.2635922.
Preprint: 10.48550/arXiv.2407.12345 and arXiv:2407.12345v2 [cs.SE].

7. References
[1] Some cited work https://doi.org/10.1109/TSE.2010.999999 arXiv:1901.00001
";
        let front = strip_references_section(text);
        assert!(!front.contains("10.1109/TSE.2010.999999"));
        assert!(!front.contains("1901.00001"));

        let dois = extract_all_dois_from_text(front);
        assert_eq!(
            dois,
            vec!["10.1145/2635868", "10.1145/2635868.2635922", "10.48550/arxiv.2407.12345"]
        );
        assert_eq!(
            extract_arxiv_id_from_doi("10.48550/arXiv.2407.12345").as_deref(),
            Some("2407.12345")
        );
        assert!(extract_arxiv_id_from_doi("10.1145/2635868.2635922").is_none());
        assert_eq!(extract_all_arxiv_ids_from_text(front), vec!["2407.12345v2"]);
    }

    #[test]
    fn test_crossref_verification_rejects_proceedings_errata_and_prefers_published_doi() {
        let search_json = r#"{
            "status": "ok",
            "message": {
                "items": [
                    {
                        "type": "proceedings",
                        "DOI": "10.1145/2635868",
                        "title": ["Proceedings of the 22nd ACM SIGSOFT International Symposium on Foundations of Software Engineering"],
                        "issued": {"date-parts": [[2014]]}
                    },
                    {
                        "type": "journal-article",
                        "DOI": "10.1145/9999999.erratum",
                        "title": ["Erratum: A Large Scale Study of Programming Languages and Code Quality in Github"],
                        "author": [{"given": "Baishakhi", "family": "Ray"}],
                        "issued": {"date-parts": [[2015]]}
                    },
                    {
                        "type": "posted-content",
                        "DOI": "10.48550/arXiv.1408.0001",
                        "title": ["A Large Scale Study of Programming Languages and Code Quality in Github"],
                        "author": [{"given": "Baishakhi", "family": "Ray"}, {"given": "Daryl", "family": "Posnett"}],
                        "issued": {"date-parts": [[2014]]}
                    },
                    {
                        "type": "proceedings-article",
                        "DOI": "10.1145/2635868.2635922",
                        "title": ["A Large Scale Study of Programming Languages and Code Quality in Github"],
                        "author": [{"given": "Baishakhi", "family": "Ray"}, {"given": "Daryl", "family": "Posnett"}],
                        "issued": {"date-parts": [[2014, 11, 11]]}
                    }
                ]
            }
        }"#;

        let candidates = parse_crossref_search_works_json(search_json);
        assert_eq!(candidates.len(), 4);
        assert!(!crossref_work_matches_paper(
            "A Large Scale Study of Programming Languages and Code Quality in Github",
            &["Ray et al.".to_owned()],
            Some(2014),
            &candidates[0],
        ));
        assert!(!crossref_work_matches_paper(
            "A Large Scale Study of Programming Languages and Code Quality in Github",
            &["Ray et al.".to_owned()],
            Some(2014),
            &candidates[1],
        ));

        let best = select_verified_crossref_match(
            "A Large Scale Study of Programming Languages and Code Quality in Github",
            &["Ray, Baishakhi".to_owned(), "Posnett et al.".to_owned()],
            Some(2014),
            &candidates,
        )
        .unwrap();
        assert_eq!(best.metadata.doi.as_deref(), Some("10.1145/2635868.2635922"));
        assert!(!best.is_preprint());
    }

    #[test]
    fn test_crossref_verification_diacritics_and_author_corrections() {
        // Diacritics folding + subtitle handling
        let umlaut_cand = CrossrefWorkCandidate {
            metadata: ExtractedDocumentMetadata {
                title: Some(
                    "No Silver Bullet: Essence and Accidents of Software Engineering".to_owned(),
                ),
                authors: vec!["Dag Sjøberg".to_owned(), "Marcel Böhme".to_owned()],
                release_year: Some(2020),
                doi: Some("10.1109/tse.2020.12345".to_owned()),
                ..ExtractedDocumentMetadata::default()
            },
            work_type: Some("journal-article".to_owned()),
        };
        assert!(crossref_work_matches_paper(
            "No Silver Bullet",
            &["Sjoberg".to_owned(), "Bohme".to_owned()],
            Some(2020),
            &umlaut_cand,
        ));
        assert!(!crossref_work_matches_paper(
            "No Silver Bullet",
            &["Completely Unrelated Author".to_owned()],
            Some(2020),
            &umlaut_cand,
        ));

        // NFD decomposed combining diacritics (`Bo\u{0308}hme`) must match NFC (`Böhme`)
        assert!(crossref_work_matches_paper(
            "No Silver Bullet",
            &["Marcel Bo\u{0308}hme".to_owned()],
            Some(2020),
            &umlaut_cand,
        ));

        // Nature/Springer "Author Correction:" must be rejected
        let author_corr = CrossrefWorkCandidate {
            metadata: ExtractedDocumentMetadata {
                title: Some("Author Correction: No Silver Bullet".to_owned()),
                authors: vec!["Dag Sjøberg".to_owned()],
                release_year: Some(2020),
                doi: Some("10.1038/s41562-020-0001".to_owned()),
                ..ExtractedDocumentMetadata::default()
            },
            work_type: Some("journal-article".to_owned()),
        };
        assert!(!crossref_work_matches_paper(
            "No Silver Bullet",
            &["Sjoberg".to_owned()],
            Some(2020),
            &author_corr,
        ));

        // Primary journal article with full author names must beat secondary yearbook digest
        // with inverted single-letter family names (`"Yang L"`) even if digest year is closer.
        let yearbook_digest = CrossrefWorkCandidate {
            metadata: ExtractedDocumentMetadata {
                title: Some(
                    "The effects of remote work on collaboration among information workers"
                        .to_owned(),
                ),
                authors: vec!["Yang L".to_owned(), "Holtz D".to_owned()],
                release_year: Some(2022),
                doi: Some("10.1530/ey.19.15.13".to_owned()),
                ..ExtractedDocumentMetadata::default()
            },
            work_type: Some("journal-article".to_owned()),
        };
        let primary_nature = CrossrefWorkCandidate {
            metadata: ExtractedDocumentMetadata {
                title: Some(
                    "The effects of remote work on collaboration among information workers"
                        .to_owned(),
                ),
                authors: vec!["Longqi Yang".to_owned(), "David Holtz".to_owned()],
                release_year: Some(2021),
                doi: Some("10.1038/s41562-021-01196-4".to_owned()),
                ..ExtractedDocumentMetadata::default()
            },
            work_type: Some("journal-article".to_owned()),
        };
        let digest_candidates = [yearbook_digest, primary_nature];
        let chosen = select_verified_crossref_match(
            "The Effects of Remote Work on Collaboration Among Information Workers",
            &["Longqi Yang".to_owned(), "David Holtz".to_owned()],
            Some(2022),
            &digest_candidates,
        )
        .unwrap();
        assert_eq!(chosen.metadata.doi.as_deref(), Some("10.1038/s41562-021-01196-4"));
    }

    #[test]
    fn test_doi_url_encoding_nbsp_roman_refs_arxiv_order_and_datacite_json() {
        // SICI DOI with `<`, `>`, `#`, `?` must percent-encode cleanly while keeping `/`
        let sici = "10.1002/(SICI)1097-0258(19980815)17:15/16<1661::AID-SIM968>3.0.CO;2-2";
        let enc = encode_doi_for_url_path(sici).unwrap();
        assert!(!enc.contains('<') && !enc.contains('>'));
        assert!(enc.starts_with("10.1002/"));
        assert!(enc.contains("%3C1661") && enc.contains("%3E3.0.co"));

        // NBSP, semicolon-separated DOIs, and malformed `10.bad` adjacent to real DOI
        let messy = "10.1145/111.222\u{00A0}and 10.bad;10.1145/333.444,10.1109/tse.2020.555";
        assert_eq!(
            extract_all_dois_from_text(messy),
            vec!["10.1145/111.222", "10.1145/333.444", "10.1109/tse.2020.555"]
        );

        // IEEE Roman-numeral `VI. REFERENCES` truncation
        let ieee = "Intro text 10.1109/icse.2019.00001\nVI. REFERENCES\n[1] 10.1145/999.999\n";
        let front = strip_references_section(ieee);
        assert_eq!(extract_all_dois_from_text(front), vec!["10.1109/icse.2019.00001"]);

        // True left-to-right arXiv ordering across URL vs prefix forms + version validation + UTF-8 safety
        let arxiv_text = "See arXiv:preprint\u{2013}v1 and https://arxiv.org/abs/2101.00001.PDF and arXiv:2407.99999vXYZ and arXiv:2202.00002V3:";
        assert_eq!(extract_all_arxiv_ids_from_text(arxiv_text), vec!["2101.00001", "2202.00002V3"]);

        // DataCite JSON parsing (e.g. LIPIcs / Zenodo) and container rejection
        let dc_json = r#"{
            "data": {
                "attributes": {
                    "doi": "10.4230/LIPIcs.ECOOP.2021.12",
                    "titles": [{"title": "Empirical Type Soundness"}],
                    "creators": [{"givenName": "Ada", "familyName": "Lovelace"}],
                    "publicationYear": 2021,
                    "types": {"resourceTypeGeneral": "ConferencePaper"},
                    "descriptions": [{"descriptionType": "Abstract", "description": "Study of type soundness."}]
                }
            }
        }"#;
        let dc = parse_datacite_doi_json(dc_json).unwrap();
        assert_eq!(dc.metadata.doi.as_deref(), Some("10.4230/lipics.ecoop.2021.12"));
        assert_eq!(dc.metadata.title.as_deref(), Some("Empirical Type Soundness"));
        assert_eq!(dc.metadata.authors, vec!["Ada Lovelace"]);
        assert_eq!(dc.metadata.release_year, Some(2021));
        assert!(!dc.is_preprint());
        assert!(!dc.is_container_or_auxiliary_type());

        let dc_proc_json = r#"{
            "data": {
                "attributes": {
                    "doi": "10.4230/LIPIcs.ECOOP.2021",
                    "titles": [{"title": "35th European Conference on Object-Oriented Programming"}],
                    "publicationYear": 2021,
                    "types": {"resourceTypeGeneral": "ConferenceProceeding"}
                }
            }
        }"#;
        let dc_proc = parse_datacite_doi_json(dc_proc_json).unwrap();
        assert!(dc_proc.is_container_or_auxiliary_type());
    }
}
