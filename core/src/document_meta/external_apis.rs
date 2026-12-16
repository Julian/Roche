use chrono::NaiveDate;
use quick_xml::{Reader, events::Event};
use serde::{Deserialize, Serialize};

use super::{
    ExtractedDocumentMetadata, collapse_whitespace,
    dates::{ParsedPublicationDate, is_plausible_year},
    identifiers::{extract_arxiv_id_from_doi, normalize_doi, normalize_isbn},
};
use crate::math::{normalize_plain_text, normalize_title_text, strip_inline_math_delimiters};

/// Parsed Crossref work record together with its Crossref `type` (e.g. `journal-article`,
/// `proceedings-article`, `posted-content`, `proceedings`) for verification and disambiguation.
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CrossrefWorkCandidate {
    pub metadata: ExtractedDocumentMetadata,
    pub work_type: Option<String>,
}

impl CrossrefWorkCandidate {
    /// Returns `true` when this Crossref record represents a container/wrapper (such as an entire
    /// conference proceedings volume, journal issue, or dataset) rather than an individual paper.
    #[must_use]
    pub fn is_container_or_auxiliary_type(&self) -> bool {
        self.work_type.as_deref().is_some_and(|t| {
            matches!(
                t.to_ascii_lowercase().as_str(),
                "proceedings"
                    | "proceedings-series"
                    | "report-series"
                    | "journal"
                    | "journal-issue"
                    | "journal-volume"
                    | "book-series"
                    | "book-set"
                    | "edited-book"
                    | "dataset"
                    | "peer-review"
                    | "component"
                    | "grant"
            )
        })
    }

    /// Returns `true` when this record is a preprint / posted-content DOI (including arXiv DOIs).
    #[must_use]
    pub fn is_preprint(&self) -> bool {
        self.work_type.as_deref().is_some_and(|t| t.eq_ignore_ascii_case("posted-content"))
            || self.metadata.doi.as_deref().is_some_and(|d| d.starts_with("10.48550/arxiv."))
    }
}

/// Parses a Crossref REST API `/works/{doi}` JSON payload into [`ExtractedDocumentMetadata`].
#[must_use]
pub fn parse_crossref_work_json(raw_json: &str) -> Option<ExtractedDocumentMetadata> {
    parse_crossref_work_candidate_json(raw_json).map(|c| c.metadata)
}

/// Parses a Crossref REST API `/works/{doi}` JSON payload into a [`CrossrefWorkCandidate`]
/// preserving Crossref `type` metadata for verification.
#[must_use]
pub fn parse_crossref_work_candidate_json(raw_json: &str) -> Option<CrossrefWorkCandidate> {
    let root: serde_json::Value = serde_json::from_str(raw_json).ok()?;
    let msg = root.get("message").unwrap_or(&root);
    parse_crossref_work_value(msg)
}

/// Parses a Crossref REST API `/works?query...` search response into [`CrossrefWorkCandidate`]s.
#[must_use]
pub fn parse_crossref_search_works_json(raw_json: &str) -> Vec<CrossrefWorkCandidate> {
    let Ok(root) = serde_json::from_str::<serde_json::Value>(raw_json) else {
        return Vec::new();
    };
    let Some(items) =
        root.get("message").and_then(|m| m.get("items")).and_then(serde_json::Value::as_array)
    else {
        return Vec::new();
    };
    items.iter().filter_map(parse_crossref_work_value).collect()
}

fn normalize_structured_author_name(
    given: Option<&str>,
    family: Option<&str>,
    literal: Option<&str>,
) -> Option<String> {
    let raw = match (given.map(str::trim), family.map(str::trim), literal.map(str::trim)) {
        (Some(g), Some(f), _) if !g.is_empty() && !f.is_empty() => format!("{g} {f}"),
        (_, Some(f), _) if !f.is_empty() => f.to_owned(),
        (_, _, Some(n)) if !n.is_empty() => n.to_owned(),
        _ => return None,
    };
    let clean = normalize_plain_text(&raw);
    (!clean.is_empty()).then_some(clean)
}

/// Parses a `DataCite` REST API `/dois/{doi}` JSON payload into a [`CrossrefWorkCandidate`].
///
/// Allows `DataCite`-registered conference and repository DOIs (e.g. `LIPIcs`, Zenodo) to be
/// verified through the same matching pipeline as Crossref DOIs.
#[must_use]
pub fn parse_datacite_doi_json(raw_json: &str) -> Option<CrossrefWorkCandidate> {
    let root: serde_json::Value = serde_json::from_str(raw_json).ok()?;
    let attrs = root.get("data")?.get("attributes")?;
    if !attrs.is_object() {
        return None;
    }

    let doi = attrs.get("doi").and_then(serde_json::Value::as_str).and_then(normalize_doi);
    let arxiv_id = doi.as_deref().and_then(extract_arxiv_id_from_doi);
    let title = attrs
        .get("titles")
        .and_then(serde_json::Value::as_array)
        .and_then(|arr| arr.first())
        .and_then(|t| t.get("title"))
        .and_then(serde_json::Value::as_str)
        .map(normalize_title_text)
        .filter(|s| !s.is_empty());

    let authors: Vec<String> =
        attrs.get("creators").and_then(serde_json::Value::as_array).map_or_default(|arr| {
            arr.iter()
                .filter_map(|c| {
                    normalize_structured_author_name(
                        c.get("givenName").and_then(serde_json::Value::as_str),
                        c.get("familyName").and_then(serde_json::Value::as_str),
                        c.get("name").and_then(serde_json::Value::as_str),
                    )
                })
                .collect()
        });

    let release_year = attrs
        .get("publicationYear")
        .and_then(serde_json::Value::as_i64)
        .and_then(|y| i32::try_from(y).ok())
        .filter(|&y| is_plausible_year(y));

    let summary = attrs
        .get("descriptions")
        .and_then(serde_json::Value::as_array)
        .and_then(|arr| {
            arr.iter()
                .find(|d| {
                    d.get("descriptionType")
                        .and_then(serde_json::Value::as_str)
                        .is_some_and(|dt| dt.eq_ignore_ascii_case("abstract"))
                })
                .or_else(|| arr.first())
        })
        .and_then(|d| d.get("description"))
        .and_then(serde_json::Value::as_str)
        .map(strip_jats_tags)
        .filter(|s| !s.is_empty());

    let raw_type = attrs
        .get("types")
        .and_then(|t| t.get("resourceTypeGeneral").or_else(|| t.get("citeproc")))
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .map(str::to_ascii_lowercase);
    let work_type = match raw_type.as_deref() {
        Some("preprint" | "posted-content") => Some("posted-content".to_owned()),
        Some("dataset" | "collection") => Some("dataset".to_owned()),
        Some("conferenceproceeding") => Some("proceedings".to_owned()),
        Some("journalissue") => Some("journal-issue".to_owned()),
        Some("peerreview") => Some("peer-review".to_owned()),
        Some("bookseries") => Some("book-series".to_owned()),
        Some(other) if !other.is_empty() => Some(other.to_owned()),
        _ => None,
    };

    let metadata = ExtractedDocumentMetadata {
        title,
        authors,
        published_at: None,
        release_year,
        summary,
        doi,
        arxiv_id,
        isbn: None,
    };
    (!metadata.is_empty()).then_some(CrossrefWorkCandidate { metadata, work_type })
}

fn parse_crossref_work_value(msg: &serde_json::Value) -> Option<CrossrefWorkCandidate> {
    if !msg.is_object() {
        return None;
    }

    let title = msg
        .get("title")
        .and_then(serde_json::Value::as_array)
        .and_then(|arr| arr.first())
        .and_then(serde_json::Value::as_str)
        .map(normalize_title_text)
        .filter(|s| !s.is_empty());

    let subtitle = msg
        .get("subtitle")
        .and_then(serde_json::Value::as_array)
        .and_then(|arr| arr.first())
        .and_then(serde_json::Value::as_str)
        .map(normalize_title_text)
        .filter(|s| !s.is_empty());

    let full_title = match (title, subtitle) {
        (Some(t), Some(sub))
            if !strip_inline_math_delimiters(&t)
                .to_ascii_lowercase()
                .contains(&strip_inline_math_delimiters(&sub).to_ascii_lowercase()) =>
        {
            Some(format!("{t}: {sub}"))
        }
        (t, _) => t,
    };

    let authors: Vec<String> =
        msg.get("author").and_then(serde_json::Value::as_array).map_or_default(|arr| {
            arr.iter()
                .filter_map(|a| {
                    normalize_structured_author_name(
                        a.get("given").and_then(serde_json::Value::as_str),
                        a.get("family").and_then(serde_json::Value::as_str),
                        a.get("name").and_then(serde_json::Value::as_str),
                    )
                })
                .collect()
        });

    let parsed_date = ["published-print", "published-online", "published", "issued", "created"]
        .iter()
        .find_map(|key| parse_crossref_date_parts(msg.get(*key)?));

    let summary = msg
        .get("abstract")
        .and_then(serde_json::Value::as_str)
        .map(strip_jats_tags)
        .filter(|s| !s.is_empty());

    let doi = msg.get("DOI").and_then(serde_json::Value::as_str).and_then(normalize_doi);
    let arxiv_id = doi.as_deref().and_then(extract_arxiv_id_from_doi);
    let isbn = msg
        .get("ISBN")
        .and_then(serde_json::Value::as_array)
        .and_then(|arr| arr.iter().find_map(|v| v.as_str().and_then(normalize_isbn)));
    let work_type = msg
        .get("type")
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);

    let metadata = ExtractedDocumentMetadata {
        title: full_title,
        authors,
        published_at: parsed_date.and_then(|d| d.published_at),
        release_year: parsed_date.and_then(|d| d.release_year),
        summary,
        doi,
        arxiv_id,
        isbn,
    };
    (!metadata.is_empty()).then_some(CrossrefWorkCandidate { metadata, work_type })
}

fn parse_crossref_date_parts(val: &serde_json::Value) -> Option<ParsedPublicationDate> {
    let parts = val.get("date-parts")?.as_array()?.first()?.as_array()?;
    let year = i32::try_from(parts.first()?.as_i64()?).ok()?;
    if !is_plausible_year(year) {
        return None;
    }
    let month =
        parts.get(1).and_then(serde_json::Value::as_u64).and_then(|m| u32::try_from(m).ok());
    let day = parts.get(2).and_then(serde_json::Value::as_u64).and_then(|d| u32::try_from(d).ok());
    let published_at = match (month, day) {
        (Some(m), Some(d)) => NaiveDate::from_ymd_opt(year, m, d)
            .and_then(|nd| nd.and_hms_opt(12, 0, 0))
            .map(|dt| dt.and_utc()),
        (Some(m), None) => NaiveDate::from_ymd_opt(year, m, 1)
            .and_then(|nd| nd.and_hms_opt(12, 0, 0))
            .map(|dt| dt.and_utc()),
        _ => None,
    };
    Some(ParsedPublicationDate { published_at, release_year: Some(year) })
}

fn is_inline_jats_tag(raw_name: &str) -> bool {
    let local = raw_name.rsplit_once(':').map_or(raw_name, |(_, l)| l);
    matches!(
        local.to_ascii_lowercase().as_str(),
        "italic"
            | "bold"
            | "i"
            | "b"
            | "em"
            | "strong"
            | "sup"
            | "sub"
            | "scp"
            | "monospace"
            | "underline"
            | "overline"
            | "strike"
            | "roman"
            | "sans-serif"
            | "styled-content"
            | "named-content"
            | "ext-link"
            | "xref"
            | "uri"
            | "a"
            | "span"
            | "code"
    )
}

fn maybe_push_jats_space(out: &mut String, tag_name: &str) {
    if !is_inline_jats_tag(tag_name) && !out.is_empty() && !out.ends_with(' ') {
        out.push(' ');
    }
}

fn escape_non_tag_lt(raw: &str) -> std::borrow::Cow<'_, str> {
    let bytes = raw.as_bytes();
    let Some(first_lt) = memchr::memchr(b'<', bytes) else {
        return std::borrow::Cow::Borrowed(raw);
    };
    let mut out = String::with_capacity(raw.len());
    let mut cursor = 0usize;
    let mut pos = first_lt;
    loop {
        let tail = &bytes[pos..];
        if tail.starts_with(b"<!--") {
            let after_comment = memchr::memmem::find(&bytes[pos + 4..], b"-->")
                .map_or(bytes.len(), |rel| pos + 4 + rel + 3);
            out.push_str(&raw[cursor..after_comment]);
            cursor = after_comment;
        } else if tail.starts_with(b"<![CDATA[") {
            let after_cdata = memchr::memmem::find(&bytes[pos + 9..], b"]]>")
                .map_or(bytes.len(), |rel| pos + 9 + rel + 3);
            out.push_str(&raw[cursor..after_cdata]);
            cursor = after_cdata;
        } else if bytes.get(pos + 1).is_some_and(|&b| {
            b.is_ascii_alphabetic() || matches!(b, b'/' | b'!' | b'?' | b'_' | b':')
        }) {
            out.push_str(&raw[cursor..=pos]);
            cursor = pos + 1;
        } else {
            out.push_str(&raw[cursor..pos]);
            out.push_str("&lt;");
            cursor = pos + 1;
        }
        let Some(rel) = memchr::memchr(b'<', &bytes[cursor..]) else {
            break;
        };
        pos = cursor + rel;
    }
    out.push_str(&raw[cursor..]);
    std::borrow::Cow::Owned(out)
}

fn strip_jats_tags(raw: &str) -> String {
    let prepared = escape_non_tag_lt(raw);
    let mut reader = Reader::from_str(prepared.as_ref());
    reader.config_mut().check_end_names = false;
    reader.config_mut().check_comments = false;
    reader.config_mut().allow_dangling_amp = true;
    let mut out = String::with_capacity(prepared.len());
    loop {
        let before_pos = usize::try_from(reader.buffer_position()).unwrap_or(prepared.len());
        match reader.read_event() {
            Ok(Event::Start(tag) | Event::Empty(tag)) => {
                maybe_push_jats_space(&mut out, tag.name().as_ref());
            }
            Ok(Event::End(tag)) => {
                maybe_push_jats_space(&mut out, tag.name().as_ref());
            }
            Ok(Event::Text(text)) => {
                out.push_str(text.as_ref());
            }
            Ok(Event::CData(cdata)) => {
                out.push_str(cdata.as_ref());
            }
            Ok(Event::GeneralRef(entity)) => {
                let name = entity.as_ref();
                if let Some(decoded) = crate::xml_util::resolve_entity_name(name) {
                    out.push_str(&decoded);
                } else {
                    out.push('&');
                    out.push_str(name);
                    out.push(';');
                }
            }
            Ok(Event::Eof) => break,
            Ok(_) => {}
            Err(_) => {
                if let Some(tail) = prepared.get(before_pos..) {
                    out.push_str(&crate::xml_util::decode_html_entities(tail));
                }
                break;
            }
        }
    }
    collapse_whitespace(&out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_strip_jats_tags_xml_entities_attrs_comments_and_block_separation() {
        assert_eq!(
            strip_jats_tags(
                "<jats:title>Abstract</jats:title><jats:p>First.</jats:p><jats:p>Second.</jats:p>"
            ),
            "Abstract First. Second."
        );
        assert_eq!(
            strip_jats_tags(
                r#"<!-- draft --><jats:ext-link title="a > b">Read</jats:ext-link> H<sub>2</sub>O &mdash; OK"#
            ),
            "Read H2O \u{2014} OK"
        );
        assert_eq!(
            strip_jats_tags("<jats:p>x &lt; y &amp; &#x2014; &#0;</jats:p>"),
            "x < y & \u{2014} &#0;"
        );
        assert_eq!(strip_jats_tags("Bounds when x < y"), "Bounds when x < y");
        assert_eq!(
            strip_jats_tags("<jats:p>AT&T and R & D</jats:p><jats:p>Results</jats:p>"),
            "AT&T and R & D Results"
        );
        assert_eq!(
            strip_jats_tags("<jats:p>Bounds when x < y.</jats:p><jats:p>Second.</jats:p>"),
            "Bounds when x < y. Second."
        );
        assert_eq!(
            strip_jats_tags("<jats:p>We show x < 5 and z > 3.</jats:p>"),
            "We show x < 5 and z > 3."
        );
        assert_eq!(
            strip_jats_tags("<!-- x < y --><jats:p><![CDATA[a < b & c]]></jats:p>"),
            "a < b & c"
        );
    }

    #[test]
    fn test_crossref_and_datacite_preserve_canonical_inline_jats_in_titles() {
        let crossref = r#"{
            "message": {
                "DOI": "10.1038/s41586-026-00001-1",
                "type": "journal-article",
                "title": ["&alpha;-synuclein in <italic>Nature</italic> and H<jats:sub>2</jats:sub>O"],
                "subtitle": ["A <bold>Review</bold>"],
                "author": [{"given": "Ada", "family": "Lovelace &amp; Co."}],
                "abstract": "<jats:p>Study of &beta;-sheets in <jats:italic>Nature</jats:italic>.</jats:p>"
            }
        }"#;
        let parsed = parse_crossref_work_json(crossref).expect("crossref");
        assert_eq!(
            parsed.title.as_deref(),
            Some("α-synuclein in <i>Nature</i> and H<sub>2</sub>O: A <b>Review</b>")
        );
        assert_eq!(parsed.authors, vec!["Ada Lovelace & Co."]);
        assert_eq!(parsed.summary.as_deref(), Some("Study of β-sheets in Nature."));
    }
}
