use std::collections::HashSet;

use url::Url;

use super::identifiers::{looks_like_arxiv_token, strip_prefix_ignore_ascii_case};
use crate::url_guard::decode_percent_utf8;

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
        "untitled" | "shared pdf" | "local pdf" | "local pdf — pdf" | "document" | "document.pdf"
    ) || lower.ends_with(" — pdf")
        || lower.ends_with(" — saved entry")
        || lower.ends_with(" - pdf")
    {
        return true;
    }
    if let Some(after_arxiv) = strip_prefix_ignore_ascii_case(trimmed, "arxiv:")
        && looks_like_arxiv_token(after_arxiv.trim())
    {
        return true;
    }
    let has_pdf_ext = std::path::Path::new(trimmed)
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"));
    if has_pdf_ext && trimmed.len() > 4 {
        if !trimmed.chars().any(char::is_whitespace) {
            return true;
        }
        if let Some(u) = url
            && url_last_path_segment_matches(u, trimmed)
        {
            return true;
        }
    }
    // Also detect stripped filename matching the URL's `.pdf` basename (e.g. `subnlogn` for `.../subnlogn.pdf`)
    if !trimmed.chars().any(char::is_whitespace)
        && let Some(u) = url
        && let Some(seg) = extract_decoded_url_last_segment(u)
        && std::path::Path::new(&seg).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"))
    {
        let stem = &seg[..seg.len() - 4];
        if !stem.is_empty() && trimmed.eq_ignore_ascii_case(stem) {
            return true;
        }
    }
    false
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
    let lower = title.trim().to_ascii_lowercase();
    AUX_PREFIXES.iter().any(|prefix| lower.starts_with(prefix))
}

pub(super) fn is_spurious_auxiliary_title(expected_title: &str, candidate_title: &str) -> bool {
    is_auxiliary_document_title(candidate_title) && !is_auxiliary_document_title(expected_title)
}

const fn is_combining_mark(ch: char) -> bool {
    matches!(
        ch,
        '\u{0300}'..='\u{036F}'
            | '\u{1AB0}'..='\u{1AFF}'
            | '\u{1DC0}'..='\u{1DFF}'
            | '\u{20D0}'..='\u{20FF}'
            | '\u{FE20}'..='\u{FE2F}'
    )
}

const fn fold_latin_char(ch: char) -> &'static str {
    match ch {
        'á' | 'à' | 'â' | 'ä' | 'ã' | 'å' | 'ā' | 'ă' | 'ą' => "a",
        'é' | 'è' | 'ê' | 'ë' | 'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' => "e",
        'í' | 'ì' | 'î' | 'ï' | 'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' => "i",
        'ó' | 'ò' | 'ô' | 'ö' | 'õ' | 'ø' | 'ō' | 'ŏ' | 'ő' => "o",
        'ú' | 'ù' | 'û' | 'ü' | 'ũ' | 'ū' | 'ŭ' | 'ů' | 'ű' | 'ų' => "u",
        'ñ' | 'ń' | 'ņ' | 'ň' => "n",
        'ç' | 'ć' | 'ĉ' | 'ċ' | 'č' => "c",
        'ý' | 'ÿ' | 'ŷ' => "y",
        'ś' | 'ŝ' | 'ş' | 'š' => "s",
        'ź' | 'ż' | 'ž' => "z",
        'ł' | 'ĺ' | 'ļ' | 'ľ' => "l",
        'ř' | 'ŕ' | 'ŗ' => "r",
        'ď' | 'đ' | 'ð' => "d",
        'ť' | 'ţ' | 'ŧ' => "t",
        'ğ' | 'ĝ' | 'ġ' | 'ģ' => "g",
        'ß' => "ss",
        'æ' => "ae",
        'œ' => "oe",
        _ => "",
    }
}

pub(super) fn normalize_title_tokens(raw: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut cur = String::new();
    for ch in raw.chars() {
        if is_combining_mark(ch) {
            // Strip NFD combining diacritics without splitting tokens (`Bo\u{0308}hme` -> `bohme`)
        } else if ch.is_alphanumeric() {
            for lc in ch.to_lowercase() {
                let folded = fold_latin_char(lc);
                if folded.is_empty() {
                    cur.push(lc);
                } else {
                    cur.push_str(folded);
                }
            }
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
    let main_a = a.split([':', '—', '–']).next().unwrap_or(a);
    let main_b = b.split([':', '—', '–']).next().unwrap_or(b);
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
    #[allow(clippy::cast_precision_loss)]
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
