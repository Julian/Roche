#[cfg(any(feature = "uniffi", test))]
mod ast;
mod harden;
#[cfg(any(feature = "uniffi", test))]
mod preprocess;
#[cfg(test)]
mod tests;

use std::borrow::Cow;

use url::Url;

#[cfg(any(feature = "uniffi", test))]
pub use ast::{ArticleBlock, ParsedArticleDocument, parse_html_article_document};
#[cfg(test)]
use harden::harden_reader_prose_html_with_context;
#[cfg(test)]
pub(in crate::html) use harden::sanitize_and_harden_reader_html;
pub use harden::{CodeHighlightHook, sanitize_and_harden_reader_html_with_highlighter};
#[cfg(any(feature = "uniffi", test))]
pub use preprocess::{
    apply_mark_background_hex, prepare_inline_html_for_compose, strip_inline_html_to_plain_text,
};

use crate::{
    document_meta::{collapse_whitespace, strip_prefix_ignore_ascii_case},
    html::semantic::contains_ascii_case_insensitive,
    math::{render_inline_math_html, strip_inline_math_delimiters},
    url_guard::{resolve_url_against_base, sanitize_public_http_href},
};

/// Shared reading-time rate (words per minute) used across web and Android readers.
const ARTICLE_WORDS_PER_MINUTE: usize = 230;

const PROSE_ID_PREFIX: &str = "prose-";
const FOOTNOTE_BACKARROW_TEXT: &str = "↩\u{FE0E}";
const MAX_HTML_TAG_SCAN_BYTES: usize = 2_048;
const MAX_HTML_ENTITY_LEN: usize = 12;
#[cfg(any(feature = "uniffi", test))]
const MAX_TABLE_ROWS: usize = 200;
#[cfg(any(feature = "uniffi", test))]
const MAX_TABLE_COLS: usize = 24;
const INVISIBLE_NAMED_ENTITIES: [&str; 9] =
    ["nbsp", "ensp", "emsp", "thinsp", "tab", "newline", "zwnj", "zwj", "shy"];

/// Parses an optional non-empty base URL string into a [`Url`].
#[must_use]
pub fn parse_optional_base_url(base_url: Option<&str>) -> Option<Url> {
    let trimmed = base_url?.trim();
    if trimmed.is_empty() {
        return None;
    }
    Url::parse(trimmed).ok()
}

const fn is_invisible_char(ch: char) -> bool {
    ch.is_whitespace()
        || matches!(ch, '\u{00A0}' | '\u{00AD}' | '\u{200B}' | '\u{200C}' | '\u{200D}' | '\u{FEFF}')
}

fn parse_numeric_entity_code_point(entity: &str) -> Option<u32> {
    let rest = entity.strip_prefix('#')?;
    rest.strip_prefix('x')
        .map_or_else(|| rest.parse::<u32>().ok(), |hex| u32::from_str_radix(hex, 16).ok())
}

fn is_invisible_html_entity(entity: &str) -> bool {
    INVISIBLE_NAMED_ENTITIES.contains(&entity)
        || parse_numeric_entity_code_point(entity)
            .and_then(char::from_u32)
            .is_some_and(is_invisible_char)
}

fn advance_past_invisible_entity(html: &str, start_index: usize) -> Option<usize> {
    let rest = &html[start_index + 1..];
    let limit = rest.len().min(MAX_HTML_ENTITY_LEN);
    let rel_semi = rest.as_bytes()[..limit].iter().position(|&b| b == b';')?;
    let entity = rest[..rel_semi].to_ascii_lowercase();
    is_invisible_html_entity(&entity).then_some(start_index + 1 + rel_semi + 1)
}

fn scan_html_tag_end(
    src: &str,
    start: usize,
    max_scan_bytes: Option<usize>,
    consume_unclosed_at_eof: bool,
) -> Option<usize> {
    let bytes = src.as_bytes();
    let next = *bytes.get(start + 1)?;
    if !(next.is_ascii_alphabetic() || matches!(next, b'/' | b'!' | b'?')) {
        return None;
    }
    if bytes.get(start..start + 4) == Some(b"<!--") {
        let search_start = start + 4;
        let end = bytes[search_start..]
            .windows(3)
            .position(|w| w == b"-->")
            .map_or(bytes.len(), |rel_end| search_start + rel_end + 3);
        return Some(end);
    }
    let limit = max_scan_bytes
        .map_or(bytes.len(), |max| bytes.len().min(start.saturating_add(max).saturating_add(1)));
    let mut quote: Option<u8> = None;
    let mut idx = start + 2;
    while idx < limit {
        let b = bytes[idx];
        match quote {
            Some(q) if b == q => quote = None,
            None if matches!(b, b'"' | b'\'') => quote = Some(b),
            None if b == b'>' => return Some(idx + 1),
            None if b == b'<' => return None,
            Some(_) | None => {}
        }
        idx += 1;
    }
    (consume_unclosed_at_eof && limit == bytes.len()).then_some(bytes.len())
}

fn raw_text_container_tag(tag_bytes: &[u8]) -> Option<&'static [u8]> {
    let inner = tag_bytes.strip_prefix(b"<")?.strip_suffix(b">")?;
    let trimmed_end = inner.iter().rposition(|b| !b.is_ascii_whitespace()).map_or(0, |i| i + 1);
    if trimmed_end > 0 && inner[trimmed_end - 1] == b'/' {
        return None;
    }
    for name in [b"script".as_slice(), b"style".as_slice()] {
        if inner.len() >= name.len()
            && inner[..name.len()].eq_ignore_ascii_case(name)
            && inner.get(name.len()).is_none_or(|&b| b.is_ascii_whitespace() || b == b'/')
        {
            return Some(name);
        }
    }
    None
}

fn skip_raw_text_container(bytes: &[u8], start: usize, tag_name: &[u8]) -> usize {
    let mut pos = start;
    while bytes.len().saturating_sub(pos) > 2 + tag_name.len() {
        let Some(rel_lt) = bytes[pos..].iter().position(|&b| b == b'<') else {
            return bytes.len();
        };
        let lt = pos + rel_lt;
        let name_start = lt + 2;
        let name_end = name_start + tag_name.len();
        if bytes.get(lt + 1) == Some(&b'/')
            && name_end < bytes.len()
            && bytes[name_start..name_end].eq_ignore_ascii_case(tag_name)
            && matches!(bytes[name_end], b'>' | b'/' | b' ' | b'\t' | b'\n' | b'\r' | b'\x0c')
        {
            return bytes[name_end..]
                .iter()
                .position(|&b| b == b'>')
                .map_or(bytes.len(), |rel_gt| name_end + rel_gt + 1);
        }
        pos = lt + 1;
    }
    bytes.len()
}

/// Estimates reading time in minutes (at ~230 WPM) from HTML or plain text.
///
/// Only skips well-formed HTML tags (`<tag ...>`, `</tag>`, `<!-- ... -->`, `<?...?>`),
/// `<script>`/`<style>` raw-text bodies, and invisible entities (`&nbsp;`, zero-width spaces)
/// within a bounded scan window so prose inequalities like `x < 5 ... y > 10` never swallow
/// intervening words.
#[must_use]
pub fn estimate_html_reading_minutes(src: &str) -> Option<usize> {
    let mut words = 0usize;
    let mut in_word = false;
    let mut idx = 0usize;
    let bytes = src.as_bytes();
    while idx < bytes.len() {
        if bytes[idx] == b'<'
            && let Some(tag_end) = scan_html_tag_end(src, idx, Some(MAX_HTML_TAG_SCAN_BYTES), false)
        {
            in_word = false;
            idx = raw_text_container_tag(&bytes[idx..tag_end]).map_or(tag_end, |container_tag| {
                skip_raw_text_container(bytes, tag_end, container_tag)
            });
            continue;
        }
        if bytes[idx] == b'&'
            && let Some(entity_end) = advance_past_invisible_entity(src, idx)
        {
            in_word = false;
            idx = entity_end;
            continue;
        }
        let Some(ch) = src[idx..].chars().next() else {
            break;
        };
        if is_invisible_char(ch) {
            in_word = false;
        } else if !in_word {
            words += 1;
            in_word = true;
        }
        idx += ch.len_utf8();
    }
    if words == 0 { None } else { Some((words / ARTICLE_WORDS_PER_MINUTE).max(1)) }
}

/// Renders a plain-text (or legacy HTML-tagged) summary into safe `<p>...</p>` HTML,
/// typesetting inline LaTeX math and canonical inline formatting while stripping unsafe/block tags.
#[must_use]
pub fn render_summary_paragraphs_html(summary: &str) -> Option<String> {
    let trimmed = summary.trim();
    if trimmed.is_empty() {
        return None;
    }
    let normalized = trimmed.replace("\r\n", "\n").replace('\r', "\n");
    let mut out = String::with_capacity(normalized.len() + 32);
    for para in normalized.split("\n\n").map(str::trim).filter(|p| !p.is_empty()) {
        let rendered = render_inline_math_html(para);
        if rendered.trim().is_empty() {
            continue;
        }
        out.push_str("<p>");
        out.push_str(&rendered);
        out.push_str("</p>\n");
    }
    (!out.is_empty()).then_some(out)
}

const fn parse_heading_level(tag_name: &str) -> Option<u8> {
    let bytes = tag_name.as_bytes();
    if bytes.len() == 2
        && bytes[0].eq_ignore_ascii_case(&b'h')
        && bytes[1] >= b'1'
        && bytes[1] <= b'6'
    {
        Some(bytes[1] - b'0')
    } else {
        None
    }
}

const fn heading_tag_for_level(level: u8) -> &'static str {
    match level {
        1 => "h1",
        2 => "h2",
        3 => "h3",
        4 => "h4",
        5 => "h5",
        _ => "h6",
    }
}

#[cfg(any(feature = "uniffi", test))]
fn strip_variation_chars(text: &str) -> String {
    text.chars().filter(|&c| !matches!(c, '\u{FE0E}' | '\u{FE0F}')).collect()
}

fn strip_leading_variation_selectors(raw: &mut String) {
    let trimmed_len = raw.trim_start_matches(['\u{FE0E}', '\u{FE0F}']).len();
    let prefix_len = raw.len() - trimmed_len;
    if prefix_len > 0 {
        raw.drain(..prefix_len);
    }
}

#[cfg(any(feature = "uniffi", test))]
fn is_footnote_backarrow_alt(alt: &str) -> bool {
    strip_variation_chars(alt).trim() == "↩"
}

fn is_footnote_backarrow_src(src: &str) -> bool {
    let trimmed = src.trim().as_bytes();
    trimmed.len() >= 9
        && (trimmed[trimmed.len() - 9..].eq_ignore_ascii_case(b"/21a9.png")
            || trimmed[trimmed.len() - 9..].eq_ignore_ascii_case(b"/21a9.svg"))
}

fn is_footnote_backarrow_emoji(src: &str, alt: &str) -> bool {
    let trimmed = alt.trim().trim_end_matches(['\u{FE0E}', '\u{FE0F}']);
    if trimmed == "↩" {
        return true;
    }
    trimmed.is_empty() && is_footnote_backarrow_src(src)
}

fn is_inline_emoji_img(src: &str, alt: &str) -> bool {
    crate::media_urls::is_emoji_image_url(src) || is_footnote_backarrow_emoji(src, alt)
}

fn is_latex_img_src(src: &str) -> bool {
    contains_ascii_case_insensitive(src, b"/latex.php")
}

fn parse_non_negative_html_pixel_dimension(raw: &str) -> Option<u32> {
    let trimmed = raw.trim();
    if trimmed.ends_with('%') {
        return None;
    }
    let without_px = if trimmed.len() >= 2
        && trimmed.as_bytes()[trimmed.len() - 2..].eq_ignore_ascii_case(b"px")
    {
        &trimmed[..trimmed.len() - 2]
    } else {
        trimmed
    };
    without_px.trim().parse::<u32>().ok().filter(|&px| i32::try_from(px).is_ok())
}

#[cfg(any(feature = "uniffi", test))]
fn parse_html_pixel_dimension(raw: &str) -> Option<u32> {
    parse_non_negative_html_pixel_dimension(raw).filter(|&px| px > 0)
}

/// Normalizes an article title or heading string for duplicate-heading comparison by stripping
/// inline HTML tags and LaTeX math delimiters, collapsing whitespace, and lowercasing.
#[must_use]
pub(super) fn normalize_title_for_comparison(raw: &str) -> String {
    collapse_whitespace(&strip_inline_math_delimiters(raw)).to_lowercase()
}

fn extract_same_page_fragment<'a>(
    href: &'a str,
    article_url: Option<&Url>,
) -> Option<Cow<'a, str>> {
    let trimmed = href.trim();
    let raw_frag: Cow<'_, str> = if let Some(frag) = trimmed.strip_prefix('#') {
        Cow::Borrowed(frag.trim())
    } else {
        let base = article_url?;
        let parsed = resolve_url_against_base(trimmed, Some(base))?;
        let frag = parsed.fragment()?.trim();
        let same_scheme = parsed.scheme().eq_ignore_ascii_case(base.scheme());
        let same_host =
            parsed.host_str().zip(base.host_str()).is_some_and(|(a, b)| a.eq_ignore_ascii_case(b));
        let same_port = parsed.port_or_known_default() == base.port_or_known_default();
        let same_path = parsed.path().trim_end_matches('/') == base.path().trim_end_matches('/');
        if !same_scheme || !same_host || !same_port || !same_path || parsed.query() != base.query()
        {
            return None;
        }
        Cow::Owned(frag.to_owned())
    };
    (!raw_frag.is_empty()).then_some(raw_frag)
}

fn reciprocal_footnote_candidates(raw_frag: &str) -> Vec<String> {
    let frag = raw_frag.strip_prefix(PROSE_ID_PREFIX).unwrap_or(raw_frag);
    if let Some(base) = frag.strip_suffix("-link") {
        return vec![base.to_owned()];
    }
    if let Some(rest) = frag.strip_prefix("footnote_") {
        return vec![format!("identifier_{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("identifier_") {
        return vec![format!("footnote_{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("fnref") {
        return vec![format!("fn{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("fn") {
        return vec![format!("fnref{rest}"), format!("{frag}-link")];
    }
    if let Some(rest) =
        frag.strip_prefix("footnote-anchor-").or_else(|| frag.strip_prefix("footnote-ref-"))
    {
        return vec![format!("footnote-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("footnote-") {
        return vec![
            format!("footnote-anchor-{rest}"),
            format!("footnote-ref-{rest}"),
            format!("{frag}-link"),
        ];
    }
    if let Some(rest) = frag.strip_prefix("cite_note-") {
        return vec![format!("cite_ref-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("cite_ref-") {
        return vec![format!("cite_note-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("noteref-") {
        return vec![format!("note-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("note-") {
        return vec![format!("noteref-{rest}"), format!("{frag}-link")];
    }
    vec![format!("{frag}-link")]
}

fn is_valid_mailto_href(trimmed: &str) -> bool {
    strip_prefix_ignore_ascii_case(trimmed, "mailto:").is_some_and(|rest| !rest.is_empty())
}

fn has_explicit_uri_scheme(candidate: &str) -> bool {
    let bytes = candidate.as_bytes();
    let Some(&first) = bytes.first() else {
        return false;
    };
    if !first.is_ascii_alphabetic() {
        return false;
    }
    for &b in &bytes[1..] {
        if b == b':' {
            return true;
        }
        if !(b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.')) {
            return false;
        }
    }
    false
}

/// Resolves an anchor `href` against an optional `base_url` and allows only public `http://`,
/// `https://`, and `mailto:` targets without control characters or embedded credentials.
#[must_use]
pub fn resolve_safe_anchor_href(raw_href: &str, base_url: Option<&str>) -> Option<String> {
    let parsed_base = parse_optional_base_url(base_url);
    resolve_safe_anchor_href_with_url(raw_href, parsed_base.as_ref())
}

fn resolve_safe_public_http_href_with_url(
    raw_href: &str,
    base_url: Option<&Url>,
) -> Option<String> {
    let trimmed = raw_href.trim();
    if trimmed.is_empty() || trimmed.chars().any(char::is_control) {
        return None;
    }
    if let Some(clean) = sanitize_public_http_href(trimmed) {
        return Some(clean.to_owned());
    }
    if has_explicit_uri_scheme(trimmed) {
        return None;
    }
    let joined = base_url?.join(trimmed).ok()?;
    sanitize_public_http_href(joined.as_str()).map(str::to_owned)
}

fn resolve_safe_anchor_href_with_url(raw_href: &str, base_url: Option<&Url>) -> Option<String> {
    let trimmed = raw_href.trim();
    if trimmed.is_empty() || trimmed.chars().any(char::is_control) {
        return None;
    }
    if is_valid_mailto_href(trimmed) {
        return Some(trimmed.to_owned());
    }
    resolve_safe_public_http_href_with_url(trimmed, base_url)
}
