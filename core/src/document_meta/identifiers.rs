use percent_encoding::{AsciiSet, NON_ALPHANUMERIC, utf8_percent_encode};
use url::Url;

use super::strip_prefix_ignore_ascii_case;
use crate::{
    media_urls::extract_arxiv_id,
    url_guard::{decode_percent_utf8, trim_trailing_url_punctuation},
};

const DOI_PATH_ENCODE_SET: &AsciiSet =
    &NON_ALPHANUMERIC.remove(b'-').remove(b'_').remove(b'.').remove(b'~').remove(b'/');

/// Normalizes a DOI string or `doi.org` URL to its canonical lowercase bare form (`10.xxxx/...`).
#[must_use]
pub fn normalize_doi(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let candidate = if let Ok(parsed) = Url::parse(trimmed)
        && matches!(
            parsed.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase()).as_deref(),
            Some("doi.org" | "dx.doi.org" | "www.doi.org")
        ) {
        decode_percent_utf8(parsed.path().trim_start_matches('/'))
    } else if let Some(rest) = strip_prefix_ignore_ascii_case(trimmed, "doi:") {
        rest.trim().to_owned()
    } else if let Some(rest) = strip_prefix_ignore_ascii_case(trimmed, "doi ") {
        rest.trim().to_owned()
    } else {
        trimmed.to_owned()
    };

    let cleaned = trim_doi_token(&candidate);
    is_valid_doi(cleaned).then(|| cleaned.to_ascii_lowercase())
}

fn trim_doi_token(raw: &str) -> &str {
    let start_trimmed = raw.trim().trim_start_matches(['(', '[', '{', '<', '"', '\'']);
    trim_trailing_url_punctuation(start_trimmed).trim()
}

fn is_valid_doi(candidate: &str) -> bool {
    if candidate.len() < 7 || candidate.len() > 256 {
        return false;
    }
    let Some((prefix, suffix)) = candidate.split_once('/') else {
        return false;
    };
    let Some(registrant) = prefix.strip_prefix("10.") else {
        return false;
    };
    let reg_valid = registrant.len() >= 4
        && registrant.len() <= 20
        && registrant.bytes().all(|b| b.is_ascii_digit() || b == b'.')
        && registrant.split('.').next().is_some_and(|first| first.len() >= 4 && first.len() <= 9);
    if !reg_valid || suffix.is_empty() {
        return false;
    }
    !candidate.contains("..")
        && !candidate.contains("://")
        && !candidate.chars().any(|c| c.is_whitespace() || c.is_control())
}

/// Normalizes an ISBN-10 or ISBN-13 string by stripping prefixes, hyphens, and spaces.
#[must_use]
pub fn normalize_isbn(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let without_urn = strip_prefix_ignore_ascii_case(trimmed, "urn:isbn:").unwrap_or(trimmed);
    let stripped = strip_prefix_ignore_ascii_case(without_urn, "isbn-13:")
        .or_else(|| strip_prefix_ignore_ascii_case(without_urn, "isbn-10:"))
        .or_else(|| strip_prefix_ignore_ascii_case(without_urn, "isbn:"))
        .or_else(|| strip_prefix_ignore_ascii_case(without_urn, "isbn "))
        .unwrap_or(without_urn);
    let compact: String = stripped
        .chars()
        .filter(|c| !matches!(c, '-' | ' ' | '\t' | '\u{2010}' | '\u{2013}'))
        .map(|c| c.to_ascii_uppercase())
        .collect();
    let is_isbn13 = compact.len() == 13
        && (compact.starts_with("978") || compact.starts_with("979"))
        && compact.bytes().all(|b| b.is_ascii_digit());
    let is_isbn10 = compact.len() == 10
        && compact.as_bytes()[..9].iter().all(u8::is_ascii_digit)
        && matches!(compact.as_bytes()[9], b'0'..=b'9' | b'X');
    (is_isbn13 || is_isbn10).then_some(compact)
}

/// Validates the ISBN-10 (mod 11) or ISBN-13 (mod 10) check digit of a normalized ISBN string.
#[must_use]
pub fn is_valid_isbn_checksum(normalized: &str) -> bool {
    let bytes = normalized.as_bytes();
    if bytes.len() == 13 && bytes.iter().all(u8::is_ascii_digit) {
        let sum: u32 = bytes
            .iter()
            .enumerate()
            .map(|(i, &b)| {
                let d = u32::from(b - b'0');
                if i.is_multiple_of(2) { d } else { d * 3 }
            })
            .sum();
        return sum.is_multiple_of(10);
    }
    if bytes.len() == 10
        && bytes[..9].iter().all(u8::is_ascii_digit)
        && matches!(bytes[9], b'0'..=b'9' | b'X')
    {
        let sum: u32 = bytes
            .iter()
            .enumerate()
            .map(|(i, &b)| {
                let val = if b == b'X' { 10 } else { u32::from(b - b'0') };
                let weight = u32::try_from(10 - i).unwrap_or(0);
                val * weight
            })
            .sum();
        return sum.is_multiple_of(11);
    }
    false
}

/// Percent-encodes a normalized DOI for safe inclusion in a `https://doi.org/{encoded}` or
/// Crossref/DataCite REST URL path while preserving `/` separators and unreserved RFC 3986 chars.
#[must_use]
pub fn encode_doi_for_url_path(doi: &str) -> Option<String> {
    let norm = normalize_doi(doi)?;
    Some(utf8_percent_encode(&norm, DOI_PATH_ENCODE_SET).to_string())
}

/// Scans free text (e.g. PDF front matter or HTML metadata) for all distinct valid DOIs in order
/// of appearance.
#[must_use]
pub fn extract_all_dois_from_text(text: &str) -> Vec<String> {
    let bytes = text.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i + 7 <= bytes.len() {
        if bytes[i] == b'1'
            && bytes[i + 1] == b'0'
            && bytes[i + 2] == b'.'
            && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
            && text.is_char_boundary(i)
        {
            let start = i;
            let mut end = i + 3;
            for (rel, ch) in text[i + 3..].char_indices() {
                if ch.is_whitespace() || matches!(ch, '<' | '>' | '"' | '\'' | ';' | ',') {
                    break;
                }
                end = i + 3 + rel + ch.len_utf8();
            }
            if let Some(slice) = text.get(start..end)
                && let Some(doi) = normalize_doi(slice)
            {
                if !out.contains(&doi) {
                    out.push(doi);
                }
                i = end;
            } else {
                i += 3;
            }
        } else {
            i += 1;
        }
    }
    out
}

/// Scans free text (e.g. PDF page 1 or HTML metadata) for the first valid DOI.
#[must_use]
pub fn extract_doi_from_text(text: &str) -> Option<String> {
    extract_all_dois_from_text(text).into_iter().next()
}

/// Extracts an arXiv identifier from an arXiv-issued `DataCite` DOI (`10.48550/arXiv.<id>`).
#[must_use]
pub fn extract_arxiv_id_from_doi(doi: &str) -> Option<String> {
    let norm = normalize_doi(doi)?;
    let suffix = norm.strip_prefix("10.48550/arxiv.")?;
    (looks_like_arxiv_token(suffix)).then(|| extract_arxiv_id(suffix)).flatten()
}

/// Truncates extracted document text before a standalone `References` / `Bibliography` heading so
/// identifier scanning across front pages never picks up DOIs or arXiv IDs of cited works.
#[must_use]
pub fn strip_references_section(text: &str) -> &str {
    let mut offset = 0usize;
    for line in text.split_inclusive('\n') {
        let trimmed = strip_section_number_prefix(line.trim());
        let lower = trimmed.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "references"
                | "bibliography"
                | "works cited"
                | "literature cited"
                | "references and notes"
        ) {
            return &text[..offset];
        }
        offset += line.len();
    }
    text
}

fn strip_section_number_prefix(raw: &str) -> &str {
    let after_digits =
        raw.trim_start_matches(|c: char| c.is_ascii_digit() || matches!(c, '.' | ')' | ' '));
    // Also strip Roman numeral IEEE headings like `VI. REFERENCES` or `IV) References`.
    if let Some((prefix, rest)) =
        after_digits.split_once(|c: char| c.is_whitespace() || matches!(c, '.' | ')'))
        && !prefix.is_empty()
        && prefix.len() <= 6
        && prefix.bytes().all(|b| matches!(b.to_ascii_uppercase(), b'I' | b'V' | b'X'))
    {
        let stripped = rest.trim_start_matches(['.', ')', ' ']).trim();
        if !stripped.is_empty() {
            return stripped;
        }
    }
    after_digits.trim()
}

/// Scans free text (e.g. PDF page 1–2 margin stamps) for all distinct embedded `arXiv:<id>` or
/// arXiv URLs in true left-to-right order of appearance.
#[must_use]
pub fn extract_all_arxiv_ids_from_text(text: &str) -> Vec<String> {
    const NEEDLES: [&str; 3] = ["arxiv:", "arxiv.org/abs/", "arxiv.org/pdf/"];
    let lower = text.to_ascii_lowercase();
    let mut matches: Vec<(usize, String)> = Vec::new();
    for needle in NEEDLES {
        let mut search_start = 0;
        while let Some(rel) = lower[search_start..].find(needle) {
            let match_pos = search_start + rel;
            let abs = match_pos + needle.len();
            let Some(rest) = text.get(abs..).map(str::trim_start) else {
                break;
            };
            let token_end = rest
                .find(|c: char| {
                    c.is_whitespace()
                        || matches!(c, '[' | ']' | '(' | ')' | '<' | '>' | ',' | ';' | '"' | '\'')
                })
                .unwrap_or(rest.len());
            let raw_token = rest[..token_end].trim_end_matches(['.', ':', '"', '\'']);
            let token = strip_ascii_pdf_suffix(raw_token);
            if looks_like_arxiv_token(token)
                && let Some(id) = extract_arxiv_id(token)
            {
                matches.push((match_pos, id));
            }
            search_start = abs;
        }
    }
    matches.sort_by_key(|(pos, _)| *pos);
    let mut out = Vec::new();
    for (_, id) in matches {
        if !out.contains(&id) {
            out.push(id);
        }
    }
    out
}

/// Scans free text (e.g. PDF page 1 margin stamp) for an embedded `arXiv:<id>` or arXiv URL.
#[must_use]
pub fn extract_arxiv_id_from_text(text: &str) -> Option<String> {
    extract_all_arxiv_ids_from_text(text).into_iter().next()
}

fn strip_ascii_pdf_suffix(token: &str) -> &str {
    if token.len() > 4 && token.as_bytes()[token.len() - 4..].eq_ignore_ascii_case(b".pdf") {
        &token[..token.len() - 4]
    } else {
        token
    }
}

fn strip_optional_arxiv_version(rest: &str) -> Option<&str> {
    match rest.split_once(['v', 'V']) {
        Some((num_part, ver)) => {
            if (1..=3).contains(&ver.len()) && ver.bytes().all(|b| b.is_ascii_digit()) {
                Some(num_part)
            } else {
                None
            }
        }
        None => Some(rest),
    }
}

pub(super) fn looks_like_arxiv_token(token: &str) -> bool {
    let clean = strip_ascii_pdf_suffix(token);
    // Modern form: YYMM.NNNNN[vN]
    if let Some((yymm, rest)) = clean.split_once('.')
        && yymm.len() == 4
        && yymm.bytes().all(|b| b.is_ascii_digit())
        && let Some(num_part) = strip_optional_arxiv_version(rest)
        && (4..=5).contains(&num_part.len())
        && num_part.bytes().all(|b| b.is_ascii_digit())
    {
        return true;
    }
    // Legacy form: archive/YYMMNNN[vN]
    if let Some((arch, rest)) = clean.split_once('/')
        && !arch.is_empty()
        && arch.len() <= 24
        && arch.bytes().all(|b| b.is_ascii_alphabetic() || b == b'-' || b == b'.')
        && let Some(num_part) = strip_optional_arxiv_version(rest)
        && num_part.len() == 7
        && num_part.bytes().all(|b| b.is_ascii_digit())
    {
        return true;
    }
    false
}
