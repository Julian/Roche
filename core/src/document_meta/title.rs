use std::collections::HashSet;

use url::Url;

use super::{identifiers::looks_like_arxiv_token, strip_prefix_ignore_ascii_case};
use crate::{
    identity_norm::fold_latin_diacritics_lowercase, math::strip_inline_math_delimiters,
    url_guard::decode_percent_utf8,
};

/// Returns `true` when `title` is a URL, raw `.pdf` filename, or generated placeholder title
/// rather than a real human-readable work title (so auto-discovery and CRDT sync may upgrade it).
#[must_use]
pub fn is_placeholder_entry_title(title: &str, url: Option<&str>) -> bool {
    let trimmed = title.trim();
    if trimmed.is_empty() {
        return true;
    }
    if url.is_some_and(|u| {
        let cu = u.trim();
        !cu.is_empty() && trimmed.eq_ignore_ascii_case(cu)
    }) {
        return true;
    }
    let lower = trimmed.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "untitled"
            | "shared pdf"
            | "local pdf"
            | "local pdf — pdf"
            | "shared epub"
            | "local epub"
            | "local epub — epub"
            | "document"
            | "document.pdf"
            | "document.epub"
    ) || lower.ends_with(" — pdf")
        || lower.ends_with(" — epub")
        || lower.ends_with(" — saved entry")
        || lower.ends_with(" - pdf")
        || lower.ends_with(" - epub")
    {
        return true;
    }
    if let Some(after_arxiv) = strip_prefix_ignore_ascii_case(trimmed, "arxiv:")
        && looks_like_arxiv_token(after_arxiv.trim())
    {
        return true;
    }
    let doc_ext_len = std::path::Path::new(trimmed).extension().and_then(|ext| {
        if ext.eq_ignore_ascii_case("pdf") {
            Some(4usize)
        } else if ext.eq_ignore_ascii_case("epub") {
            Some(5usize)
        } else {
            None
        }
    });
    if let Some(ext_len) = doc_ext_len
        && trimmed.len() > ext_len
    {
        if !trimmed.chars().any(char::is_whitespace) {
            return true;
        }
        if let Some(u) = url
            && url_last_path_segment_matches(u, trimmed)
        {
            return true;
        }
    }
    // Also detect stripped filename slugs matching the URL's `.pdf`/`.epub` basename
    // (e.g. `subnlogn` for `.../subnlogn.pdf` or `pg84-images` for `.../pg84-images.epub`),
    // without misclassifying capitalized single-word real titles like `Frankenstein` for
    // `.../frankenstein.epub` as placeholders.
    if !trimmed.chars().any(char::is_whitespace)
        && looks_like_filename_slug(trimmed)
        && let Some(u) = url
        && let Some(seg) = extract_decoded_url_last_segment(u)
        && let Some(ext_len) = std::path::Path::new(&seg).extension().and_then(|ext| {
            if ext.eq_ignore_ascii_case("pdf") {
                Some(4usize)
            } else if ext.eq_ignore_ascii_case("epub") {
                Some(5usize)
            } else {
                None
            }
        })
    {
        let stem = &seg[..seg.len() - ext_len];
        if !stem.is_empty() && trimmed.eq_ignore_ascii_case(stem) {
            return true;
        }
    }
    false
}

/// Returns `true` when a single-token candidate looks like a filename slug rather than a
/// human-readable single-word title (such as `Frankenstein`, `1984`, `Catch-22`,
/// `Slaughterhouse-Five`, or non-Latin titles like `羅生門`):
/// - tokens containing `_` or `.` (e.g. `paper_v2`, `2401.12345`), OR
/// - all-lowercase ASCII slugs (e.g. `subnlogn`, `frankenstein`, `pg84-images`).
fn looks_like_filename_slug(token: &str) -> bool {
    token.contains('_')
        || token.contains('.')
        || (token.bytes().any(|b| b.is_ascii_lowercase()) && !token.chars().any(char::is_uppercase))
}

fn extract_decoded_url_last_segment(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let seg = parsed.path_segments()?.rfind(|s| !s.is_empty())?;
    let decoded = decode_percent_utf8(seg).trim().to_owned();
    (!decoded.is_empty()).then_some(decoded)
}

fn url_last_path_segment_matches(raw_url: &str, candidate: &str) -> bool {
    extract_decoded_url_last_segment(raw_url)
        .is_some_and(|seg| seg.eq_ignore_ascii_case(candidate.trim()))
}

/// Returns `true` when `title` begins with an auxiliary/erratum prefix (e.g. `Erratum`,
/// `Author Correction`, `Retraction`, `Front Matter`) indicating it is not the primary paper.
#[must_use]
pub fn is_auxiliary_document_title(title: &str) -> bool {
    const AUX_PREFIXES: [&str; 17] = [
        "erratum",
        "corrigendum",
        "correction to",
        "correction:",
        "author correction",
        "publisher correction",
        "retraction",
        "comment on ",
        "reply to ",
        "addendum",
        "editorial",
        "preface",
        "foreword",
        "table of contents",
        "front matter",
        "back matter",
        "book review",
    ];
    let plain = strip_inline_math_delimiters(title);
    let lower = plain.trim().to_ascii_lowercase();
    AUX_PREFIXES.iter().any(|prefix| lower.starts_with(prefix))
}

pub(super) fn is_spurious_auxiliary_title(expected_title: &str, candidate_title: &str) -> bool {
    is_auxiliary_document_title(candidate_title) && !is_auxiliary_document_title(expected_title)
}

pub(super) fn normalize_title_tokens(raw: &str) -> Vec<String> {
    let plain = strip_inline_math_delimiters(raw);
    let folded = fold_latin_diacritics_lowercase(&plain);
    let mut tokens = Vec::new();
    let mut cur = String::new();
    for ch in folded.chars() {
        if ch.is_alphanumeric() {
            cur.push(ch);
        } else if matches!(ch, '\'' | '\u{2019}' | '\u{2018}') {
            // Join contractions (`don't` -> `dont`, `developer's` -> `developers`)
        } else if !cur.is_empty() {
            tokens.push(std::mem::take(&mut cur));
        }
    }
    if !cur.is_empty() {
        tokens.push(cur);
    }
    tokens
}

pub(super) fn title_main_part_matches(a: &str, b: &str) -> bool {
    let plain_a = strip_inline_math_delimiters(a);
    let plain_b = strip_inline_math_delimiters(b);
    let main_a = plain_a.split([':', '—', '–']).next().unwrap_or(&plain_a);
    let main_b = plain_b.split([':', '—', '–']).next().unwrap_or(&plain_b);
    let ta = normalize_title_tokens(main_a);
    let tb = normalize_title_tokens(main_b);
    ta.len() >= 3 && ta == tb
}

pub(super) fn token_f1(a: &[String], b: &[String]) -> f64 {
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    let set_a: HashSet<&str> = a.iter().map(String::as_str).collect();
    let set_b: HashSet<&str> = b.iter().map(String::as_str).collect();
    let inter = set_a.intersection(&set_b).count();
    if inter == 0 {
        return 0.0;
    }
    #[expect(clippy::cast_precision_loss)]
    let f = (2 * inter) as f64 / (set_a.len() + set_b.len()) as f64;
    f
}

pub(super) fn count_author_surname_overlap(expected: &[String], candidate: &[String]) -> usize {
    let exp_surnames: HashSet<String> =
        expected.iter().filter_map(|n| extract_author_surname(n)).collect();
    if exp_surnames.is_empty() {
        return 0;
    }
    let cand_surnames: HashSet<String> =
        candidate.iter().filter_map(|n| extract_author_surname(n)).collect();
    exp_surnames.intersection(&cand_surnames).count()
}

fn is_name_suffix_or_etal(tok: &str) -> bool {
    matches!(tok, "jr" | "sr" | "ii" | "iii" | "iv" | "phd" | "md" | "et" | "al")
}

fn extract_author_surname(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    // Strip trailing `et al.` / `et al` so `"Ray et al."` resolves to `"ray"`.
    let cleaned = trimmed
        .strip_suffix("et al.")
        .or_else(|| trimmed.strip_suffix("et al"))
        .or_else(|| {
            let lower = trimmed.to_ascii_lowercase();
            if lower.ends_with(" et al.") {
                trimmed.get(..trimmed.len() - " et al.".len())
            } else if lower.ends_with(" et al") {
                trimmed.get(..trimmed.len() - " et al".len())
            } else {
                None
            }
        })
        .unwrap_or(trimmed)
        .trim()
        .trim_end_matches(',');

    // Handle `"Last, First"` format (e.g. `"Vaswani, Ashish"`, `"van der Hoeven, Joris"`),
    // while avoiding `"First Last, Jr."`.
    if let Some((before, after)) = cleaned.split_once(',') {
        let before_tokens = normalize_title_tokens(before);
        let after_tokens = normalize_title_tokens(after);
        let after_is_suffix =
            !after_tokens.is_empty() && after_tokens.iter().all(|t| is_name_suffix_or_etal(t));
        if !before_tokens.is_empty() && before_tokens.len() <= 3 && !after_is_suffix {
            return before_tokens
                .into_iter()
                .rev()
                .find(|t| !is_name_suffix_or_etal(t) && t.len() >= 2);
        }
    }

    let tokens = normalize_title_tokens(cleaned);
    tokens.into_iter().rev().find(|t| !is_name_suffix_or_etal(t) && t.len() >= 2)
}
