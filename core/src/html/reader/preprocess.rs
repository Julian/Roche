use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
};

use url::Url;

use super::{
    FOOTNOTE_BACKARROW_TEXT, MAX_TABLE_COLS, MAX_TABLE_ROWS, PROSE_ID_PREFIX,
    advance_past_invisible_entity, extract_same_page_fragment, is_footnote_backarrow_src,
    is_invisible_char, is_latex_img_src, parse_optional_base_url, reciprocal_footnote_candidates,
    resolve_safe_anchor_href_with_url, scan_html_tag_end, strip_leading_variation_selectors,
    strip_variation_chars,
};
use crate::{
    html::{
        dom::{DomElement, DomNode, extract_plain_text, parse_html_fragment, serialize_nodes},
        policy::{
            PLAIN_TEXT_SKIP_TAGS, has_emoji_image_class, is_footnote_backarrow_alt,
            is_rejected_content_img_attrs, is_void_tag, parse_non_negative_html_pixel_dimension,
        },
        semantic::{contains_ascii_case_insensitive, preprocess_reader_fragment_nodes},
    },
    html_escape::{push_escaped_html, push_escaped_html_text},
    math::{MathScript, StyledMathRun, render_latex_expr_styled_runs, render_mathml_styled_runs},
    media_urls::{is_emoji_image_url, resolve_and_validate_thumbnail_url},
};

pub(super) const BR_XHTML: &str = "<br/>";
pub(super) const DOUBLE_BR_XHTML: &str = "<br/><br/>";

const MAX_NESTING_PASSES: usize = 4;
const LINE_NUMBER_TABLE_PRE_COUNT: usize = 2;
const BLANK_LINE_NEWLINES: usize = 2;
const PLAIN_BULLET_PREFIX: &str = "- ";

const STRIPPED_INLINE_MEDIA_TAGS: [&str; 10] = [
    "img", "figure", "svg", "iframe", "script", "style", "noscript", "template", "object", "embed",
];

const INLINE_UNWRAP_CONTAINER_TAGS: [&str; 11] = [
    "div", "section", "article", "header", "footer", "main", "aside", "details", "summary",
    "center", "span",
];

const INLINE_LIST_WRAPPER_TAGS: [&str; 4] = ["b", "strong", "i", "em"];

const INLINE_MATH_HOST_TAGS: [&str; 23] = [
    "p",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "li",
    "dt",
    "dd",
    "td",
    "th",
    "figcaption",
    "caption",
    "blockquote",
    "span",
    "a",
    "em",
    "i",
    "strong",
    "b",
    "cite",
    "q",
];

#[derive(Debug, Clone)]
pub(super) struct ValidatedArticleImg {
    pub(super) url: String,
    pub(super) alt: Option<String>,
    pub(super) width: Option<u32>,
    pub(super) height: Option<u32>,
}

#[derive(Debug, Clone)]
pub(super) struct NormalizedInlineContent {
    pub(super) html: String,
    pub(super) plain_text: String,
    pub(super) max_line_length: usize,
}

#[derive(Clone, Copy)]
struct MathWalkContext {
    inside_math: bool,
    inside_pre: bool,
    inside_inline_host: bool,
}

/// Whitespace predicate matching JVM/Kotlin `Char.isWhitespace` so `&nbsp;` (`\u{00A0}`)
/// indentation is preserved during inline HTML edge-trimming.
const fn is_html_trim_ws(ch: char) -> bool {
    ch.is_whitespace() && !matches!(ch, '\u{00A0}' | '\u{2007}' | '\u{202F}')
}

pub(super) fn trim_html_ws(s: &str) -> &str {
    s.trim_matches(is_html_trim_ws)
}

fn make_element(tag: &str, attrs: Vec<(String, String)>, children: Vec<DomNode>) -> DomNode {
    DomNode::Element(DomElement { tag: tag.to_owned(), attrs, children })
}

fn make_br() -> DomNode {
    make_element("br", Vec::new(), Vec::new())
}

fn is_valid_css_hex_color(raw: &str) -> Option<&str> {
    let trimmed = raw.trim();
    let digits = trimmed.strip_prefix('#')?;
    if matches!(digits.len(), 3 | 4 | 6 | 8) && digits.as_bytes().iter().all(u8::is_ascii_hexdigit)
    {
        Some(trimmed)
    } else {
        None
    }
}

fn is_allowed_compose_attr(tag: &str, name: &str, value: &str) -> bool {
    match name {
        "id" => true,
        "href" => tag == "a",
        "style" => {
            tag == "span"
                && value
                    .strip_prefix("background-color:")
                    .is_some_and(|hex| is_valid_css_hex_color(hex) == Some(hex))
        }
        _ => false,
    }
}

fn serialize_compose_nodes(nodes: &[DomNode], out: &mut String, self_close_br: bool) {
    for node in nodes {
        match node {
            DomNode::Text(text) => push_escaped_compose_text(out, text),
            DomNode::TrustedRawHtml(raw) => out.push_str(raw),
            DomNode::Element(el) => {
                if el.tag == "br" && el.attrs.is_empty() && el.children.is_empty() {
                    out.push_str(if self_close_br { BR_XHTML } else { "<br>" });
                    continue;
                }
                out.push('<');
                out.push_str(&el.tag);
                for (k, v) in &el.attrs {
                    if !is_allowed_compose_attr(&el.tag, k, v) {
                        continue;
                    }
                    out.push(' ');
                    out.push_str(k);
                    out.push_str("=\"");
                    push_escaped_html(out, v);
                    out.push('"');
                }
                out.push('>');
                if !(is_void_tag(&el.tag) && el.children.is_empty()) {
                    serialize_compose_nodes(&el.children, out, self_close_br);
                    out.push_str("</");
                    out.push_str(&el.tag);
                    out.push('>');
                }
            }
        }
    }
}

fn push_escaped_compose_text(out: &mut String, text: &str) {
    for (idx, part) in text.split('\u{00A0}').enumerate() {
        if idx > 0 {
            out.push_str("&nbsp;");
        }
        push_escaped_html_text(out, part);
    }
}

/// Parses and preprocesses an article HTML fragment in a single `html5ever` pass, ready for
/// structured `ArticleBlock` AST extraction.
pub(super) fn parse_preprocessed_article_nodes(
    raw_html: &str,
    base_url: Option<&Url>,
    allow_epub_internal: bool,
) -> Vec<DomNode> {
    // EPUB chapter HTML is already semantically preprocessed, hardened, and sanitized by
    // `core::epub::render_chapter`, so skip redundant `preprocess_reader_fragment_nodes`.
    let mut nodes = if allow_epub_internal {
        parse_html_fragment(raw_html)
    } else {
        preprocess_reader_fragment_nodes(raw_html, base_url)
    };
    if !allow_epub_internal {
        synthesize_footnote_ids(&mut nodes, base_url);
    }
    let known_ids = collect_local_anchor_ids(&nodes);
    let _ = transform_inline_images(&mut nodes, base_url, allow_epub_internal);
    transform_mathml_elements(
        &mut nodes,
        MathWalkContext { inside_math: false, inside_pre: false, inside_inline_host: false },
    );
    remove_orphan_backlinks(&mut nodes, base_url, &known_ids, allow_epub_internal);
    let anchor_mode =
        if allow_epub_internal { AnchorLinkMode::EpubChapter } else { AnchorLinkMode::Article };
    sanitize_anchor_links(&mut nodes, base_url, &known_ids, anchor_mode);
    unwrap_line_number_tables(&mut nodes);
    transform_details_elements(&mut nodes);
    nodes
}

/// Normalizes an inline HTML fragment for Android `Compose` (`AnnotatedString.fromHtml`).
///
/// Sanitizes anchors, renders `MathML` to inline tags, maps semantic inline tags (`code`, `kbd`,
/// `samp`, `var`, `dfn`, `ins`, `q`), and optionally themes `<mark>` elements.
#[must_use]
pub fn prepare_inline_html_for_compose(
    html_fragment: &str,
    base_url: Option<&str>,
    mark_background_hex: Option<&str>,
) -> String {
    prepare_inline_html_for_compose_internal(html_fragment, base_url, mark_background_hex, false)
}

/// Normalizes an inline EPUB chapter HTML fragment for Android `Compose`, additionally preserving
/// validated `#epub-spine-...` cross-chapter links.
#[must_use]
pub fn prepare_epub_inline_html_for_compose(
    html_fragment: &str,
    mark_background_hex: Option<&str>,
) -> String {
    prepare_inline_html_for_compose_internal(html_fragment, None, mark_background_hex, true)
}

fn prepare_inline_html_for_compose_internal(
    html_fragment: &str,
    base_url: Option<&str>,
    mark_background_hex: Option<&str>,
    allow_epub_internal: bool,
) -> String {
    let valid_mark_hex = mark_background_hex.and_then(is_valid_css_hex_color);
    let has_mark =
        valid_mark_hex.is_some() && contains_ascii_case_insensitive(html_fragment, b"<mark");
    if !has_mark && !contains_custom_inline_tags(html_fragment) {
        return html_fragment.to_owned();
    }
    let parsed_base = parse_optional_base_url(base_url);
    let mut nodes = parse_html_fragment(html_fragment);
    let anchor_mode = if allow_epub_internal {
        AnchorLinkMode::EpubInlineFragment
    } else {
        AnchorLinkMode::Article
    };
    sanitize_anchor_links(&mut nodes, parsed_base.as_ref(), &HashMap::new(), anchor_mode);
    transform_mathml_elements(
        &mut nodes,
        MathWalkContext { inside_math: false, inside_pre: false, inside_inline_host: false },
    );
    normalize_compose_inline_tags(&mut nodes);
    if let Some(hex) = valid_mark_hex {
        rewrite_mark_tags(&mut nodes, hex);
    }
    let mut out = String::with_capacity(html_fragment.len() + 32);
    serialize_compose_nodes(&nodes, &mut out, false);
    out
}

/// Rewrites `<mark>` tags into `<span style="background-color:{mark_background_hex}">` for
/// `Compose` `AnnotatedString.fromHtml` rendering.
#[must_use]
pub fn apply_mark_background_hex(html: &str, mark_background_hex: &str) -> String {
    let Some(hex) = is_valid_css_hex_color(mark_background_hex) else {
        return html.to_owned();
    };
    if !contains_ascii_case_insensitive(html, b"<mark") {
        return html.to_owned();
    }
    let mut nodes = parse_html_fragment(html);
    rewrite_mark_tags(&mut nodes, hex);
    let mut out = String::with_capacity(html.len() + 32);
    serialize_compose_nodes(&nodes, &mut out, false);
    out
}

/// Strips inline HTML markup and decodes entities into whitespace-trimmed plain text.
#[must_use]
pub fn strip_inline_html_to_plain_text(html_fragment: &str) -> String {
    if html_fragment.trim().is_empty() {
        return String::new();
    }
    if !html_fragment.contains(['<', '&']) {
        return html_fragment.replace('\u{00A0}', " ").trim().to_owned();
    }
    let nodes = parse_html_fragment(html_fragment);
    extract_plain_text(&nodes, &PLAIN_TEXT_SKIP_TAGS)
}

fn contains_custom_inline_tags(html: &str) -> bool {
    contains_ascii_case_insensitive(html, b"<a")
        || contains_ascii_case_insensitive(html, b"<code")
        || contains_ascii_case_insensitive(html, b"<kbd")
        || contains_ascii_case_insensitive(html, b"<samp")
        || contains_ascii_case_insensitive(html, b"<var")
        || contains_ascii_case_insensitive(html, b"<dfn")
        || contains_ascii_case_insensitive(html, b"<ins")
        || contains_ascii_case_insensitive(html, b"<q")
        || contains_ascii_case_insensitive(html, b"<math")
}

fn rewrite_mark_tags(nodes: &mut [DomNode], mark_background_hex: &str) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "mark" {
            "span".clone_into(&mut el.tag);
            el.attrs =
                vec![("style".to_owned(), format!("background-color:{mark_background_hex}"))];
        }
        rewrite_mark_tags(&mut el.children, mark_background_hex);
    }
}

fn normalize_compose_inline_tags(nodes: &mut Vec<DomNode>) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        normalize_compose_inline_tags(&mut el.children);
        match el.tag.as_str() {
            "code" | "kbd" | "samp" => {
                "tt".clone_into(&mut el.tag);
                out.push(DomNode::Element(el));
            }
            "var" | "dfn" => {
                "em".clone_into(&mut el.tag);
                out.push(DomNode::Element(el));
            }
            "ins" => {
                "u".clone_into(&mut el.tag);
                out.push(DomNode::Element(el));
            }
            "q" => {
                if has_visible_dom_text(&el.children) {
                    out.push(DomNode::Text("“".to_owned()));
                    out.extend(el.children);
                    out.push(DomNode::Text("”".to_owned()));
                }
            }
            _ => out.push(DomNode::Element(el)),
        }
    }
    *nodes = out;
}

pub(super) fn has_visible_dom_text(nodes: &[DomNode]) -> bool {
    nodes.iter().any(|node| match node {
        DomNode::Text(t) => t.chars().any(|c| !is_invisible_char(c)),
        DomNode::TrustedRawHtml(raw) => has_visible_html_text(raw),
        DomNode::Element(el) => has_visible_dom_text(&el.children),
    })
}

pub(super) fn contains_any_tag(nodes: &[DomNode], tags: &[&str]) -> bool {
    nodes.iter().any(|node| {
        let DomNode::Element(el) = node else {
            return false;
        };
        tags.contains(&el.tag.as_str()) || contains_any_tag(&el.children, tags)
    })
}

pub(super) fn has_visible_html_text(html_fragment: &str) -> bool {
    if html_fragment.trim().is_empty() {
        return false;
    }
    if !html_fragment.contains(['<', '&']) {
        return html_fragment.chars().any(|c| !c.is_whitespace());
    }
    scan_visible_inline_html_text(html_fragment)
}

fn scan_visible_inline_html_text(html: &str) -> bool {
    let mut index = 0usize;
    let bytes = html.as_bytes();
    while index < bytes.len() {
        let Some(next) = step_past_invisible_token(html, index) else {
            return true;
        };
        index = next;
    }
    false
}

fn step_past_invisible_token(html: &str, index: usize) -> Option<usize> {
    let bytes = html.as_bytes();
    match bytes[index] {
        b'<' => scan_html_tag_end(html, index, None, true),
        b'&' => advance_past_invisible_entity(html, index),
        _ => {
            let ch = html[index..].chars().next()?;
            is_invisible_char(ch).then_some(index + ch.len_utf8())
        }
    }
}

fn collect_local_anchor_ids(nodes: &[DomNode]) -> HashMap<String, String> {
    let mut known = HashMap::new();
    collect_local_anchor_ids_into(nodes, &mut known);
    known
}

fn collect_local_anchor_ids_into(nodes: &[DomNode], known: &mut HashMap<String, String>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if let Some(id) = el.attr("id").map(str::trim).filter(|s| !s.is_empty()) {
            known.entry(id.to_owned()).or_insert_with(|| id.to_owned());
            let stripped = id.strip_prefix(PROSE_ID_PREFIX).unwrap_or(id);
            known.entry(stripped.to_owned()).or_insert_with(|| id.to_owned());
        }
        collect_local_anchor_ids_into(&el.children, known);
    }
}

fn resolve_local_anchor_target<'a>(
    raw_href: &str,
    base_url: Option<&Url>,
    known_ids: &'a HashMap<String, String>,
) -> Option<&'a str> {
    if known_ids.is_empty() {
        return None;
    }
    let frag = extract_same_page_fragment(raw_href, base_url)?;
    let frag_str = frag.as_ref();
    if let Some(target) = known_ids.get(frag_str) {
        return Some(target.as_str());
    }
    let stripped = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
    known_ids.get(stripped).map(String::as_str)
}

fn collect_referenced_fragments(
    nodes: &[DomNode],
    base_url: Option<&Url>,
    out: &mut HashSet<String>,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "a"
            && let Some(href) = el.attr("href")
            && let Some(frag) = extract_same_page_fragment(href, base_url)
        {
            let frag_str = frag.as_ref();
            let norm = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
            if !norm.is_empty() {
                out.insert(norm.to_owned());
            }
        }
        collect_referenced_fragments(&el.children, base_url, out);
    }
}

fn synthesize_footnote_ids(nodes: &mut [DomNode], base_url: Option<&Url>) {
    let mut existing_ids = collect_local_anchor_ids(nodes);
    let mut referenced_frags = HashSet::new();
    collect_referenced_fragments(nodes, base_url, &mut referenced_frags);
    if referenced_frags.is_empty() {
        return;
    }
    assign_synthetic_footnote_ids(nodes, base_url, &referenced_frags, &mut existing_ids, None);
}

fn assign_synthetic_footnote_ids(
    nodes: &mut [DomNode],
    base_url: Option<&Url>,
    referenced_frags: &HashSet<String>,
    existing_ids: &mut HashMap<String, String>,
    mut pending_li_id: Option<&mut Option<String>>,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "li" {
            let has_id = el.attr("id").is_some_and(|id| !id.trim().is_empty());
            if has_id {
                assign_synthetic_footnote_ids(
                    &mut el.children,
                    base_url,
                    referenced_frags,
                    existing_ids,
                    None,
                );
            } else {
                let mut li_synth_id: Option<String> = None;
                assign_synthetic_footnote_ids(
                    &mut el.children,
                    base_url,
                    referenced_frags,
                    existing_ids,
                    Some(&mut li_synth_id),
                );
                if let Some(synth_id) = li_synth_id {
                    el.set_attr("id", synth_id);
                }
            }
            continue;
        }
        if el.tag == "a" {
            try_assign_anchor_footnote_id(
                el,
                base_url,
                referenced_frags,
                existing_ids,
                pending_li_id.as_deref_mut(),
            );
        }
        assign_synthetic_footnote_ids(
            &mut el.children,
            base_url,
            referenced_frags,
            existing_ids,
            pending_li_id.as_deref_mut(),
        );
    }
}

fn try_assign_anchor_footnote_id(
    anchor: &mut DomElement,
    base_url: Option<&Url>,
    referenced_frags: &HashSet<String>,
    existing_ids: &mut HashMap<String, String>,
    pending_li_id: Option<&mut Option<String>>,
) {
    let Some(href) = anchor.attr("href") else {
        return;
    };
    let Some(raw_frag) = extract_same_page_fragment(href, base_url) else {
        return;
    };
    let frag_str = raw_frag.as_ref();
    let norm_frag = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
    let Some(recip) = reciprocal_footnote_candidates(norm_frag)
        .into_iter()
        .find(|cand| referenced_frags.contains(cand) && !existing_ids.contains_key(cand))
    else {
        return;
    };
    let synth_id = format!("{PROSE_ID_PREFIX}{recip}");
    let anchor_has_id = anchor.attr("id").is_some_and(|id| !id.trim().is_empty());
    if is_footnote_backlink(anchor)
        && let Some(slot) = pending_li_id
        && slot.is_none()
    {
        *slot = Some(synth_id.clone());
        existing_ids.insert(synth_id.clone(), synth_id.clone());
        existing_ids.insert(recip, synth_id);
    } else if !anchor_has_id {
        anchor.set_attr("id", synth_id.clone());
        existing_ids.insert(synth_id.clone(), synth_id.clone());
        existing_ids.insert(recip, synth_id);
    }
}

fn collect_descendant_imgs<'a>(nodes: &'a [DomNode], out: &mut Vec<&'a DomElement>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "img" {
            out.push(el);
        } else {
            collect_descendant_imgs(&el.children, out);
        }
    }
}

fn is_footnote_backlink(anchor: &DomElement) -> bool {
    let mut imgs = Vec::new();
    collect_descendant_imgs(&anchor.children, &mut imgs);
    let plain = extract_plain_text(&anchor.children, &[]);
    let clean_text = strip_variation_chars(&plain);
    let trimmed = clean_text.trim();
    let has_only_arrow_imgs = !imgs.is_empty()
        && imgs.iter().all(|img| {
            is_footnote_backarrow_alt(img.attr("alt").unwrap_or(""))
                || is_footnote_backarrow_src(img.attr("src").unwrap_or(""))
        });
    let is_backlink_text =
        matches!(trimmed, "↩" | "⤴" | "↑" | "↵") || trimmed.eq_ignore_ascii_case("[return]");
    (trimmed.is_empty() && has_only_arrow_imgs) || (imgs.is_empty() && is_backlink_text)
}

fn normalize_backlink_arrow_text(anchor: &mut DomElement) {
    if contains_any_tag(&anchor.children, &["img"]) {
        return;
    }
    let plain = extract_plain_text(&anchor.children, &[]);
    if strip_variation_chars(&plain).trim() == "↩" {
        anchor.children = vec![DomNode::Text(FOOTNOTE_BACKARROW_TEXT.to_owned())];
    }
}

fn remove_orphan_backlinks(
    nodes: &mut Vec<DomNode>,
    base_url: Option<&Url>,
    known_ids: &HashMap<String, String>,
    allow_epub_internal: bool,
) {
    let mut out = Vec::with_capacity(nodes.len());
    let mut trim_next_variation = false;
    for node in std::mem::take(nodes) {
        match node {
            DomNode::Text(mut text) => {
                if trim_next_variation {
                    strip_leading_variation_selectors(&mut text);
                    trim_next_variation = false;
                }
                if !text.is_empty() {
                    out.push(DomNode::Text(text));
                }
            }
            DomNode::TrustedRawHtml(raw) => {
                trim_next_variation = false;
                out.push(DomNode::TrustedRawHtml(raw));
            }
            DomNode::Element(mut el) => {
                trim_next_variation = false;
                if el.tag == "a" && is_footnote_backlink(&el) {
                    let href = el.attr("href").unwrap_or("");
                    if resolve_local_anchor_target(href, base_url, known_ids).is_some()
                        || (allow_epub_internal && crate::epub::is_valid_epub_spine_href(href))
                    {
                        normalize_backlink_arrow_text(&mut el);
                        out.push(DomNode::Element(el));
                    } else if extract_same_page_fragment(href, base_url).is_some() {
                        trim_next_variation = true;
                    } else {
                        out.push(DomNode::Element(el));
                    }
                } else {
                    remove_orphan_backlinks(
                        &mut el.children,
                        base_url,
                        known_ids,
                        allow_epub_internal,
                    );
                    out.push(DomNode::Element(el));
                }
            }
        }
    }
    *nodes = out;
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum AnchorLinkMode {
    Article,
    EpubChapter,
    EpubInlineFragment,
}

fn sanitize_anchor_links(
    nodes: &mut Vec<DomNode>,
    base_url: Option<&Url>,
    known_ids: &HashMap<String, String>,
    mode: AnchorLinkMode,
) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        sanitize_anchor_links(&mut el.children, base_url, known_ids, mode);
        if el.tag == "a" {
            let raw_href = el.attr("href").unwrap_or("").to_owned();
            if let Some(local_target) = resolve_local_anchor_target(&raw_href, base_url, known_ids)
            {
                el.set_attr("href", format!("#{local_target}"));
                out.push(DomNode::Element(el));
            } else if matches!(
                mode,
                AnchorLinkMode::EpubChapter | AnchorLinkMode::EpubInlineFragment
            ) && let Some(target) = crate::epub::parse_epub_internal_href(&raw_href)
            {
                match target {
                    crate::epub::EpubLinkTarget::Spine { spine_index, fragment } => {
                        el.set_attr(
                            "href",
                            crate::epub::format_epub_spine_href(spine_index, fragment.as_deref()),
                        );
                        out.push(DomNode::Element(el));
                    }
                    crate::epub::EpubLinkTarget::SameChapter { fragment }
                        if mode == AnchorLinkMode::EpubInlineFragment =>
                    {
                        el.set_attr("href", format!("#{fragment}"));
                        out.push(DomNode::Element(el));
                    }
                    crate::epub::EpubLinkTarget::SameChapter { .. } => {
                        out.extend(el.children);
                    }
                }
            } else if extract_same_page_fragment(&raw_href, base_url).is_some() {
                out.extend(el.children);
            } else if let Some(safe_href) = resolve_safe_anchor_href_with_url(&raw_href, base_url) {
                el.set_attr("href", safe_href);
                out.push(DomNode::Element(el));
            } else {
                out.extend(el.children);
            }
        } else {
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

fn is_inline_emoji_source(src: &str, class_attr: Option<&str>) -> bool {
    is_emoji_image_url(src) || has_emoji_image_class(class_attr)
}

fn is_inline_latex_source(src: &str, class_lower: &str) -> bool {
    is_latex_img_src(src) || class_lower.contains("latex")
}

pub(super) fn validate_article_img_element(
    img: &DomElement,
    base_url: Option<&Url>,
    allow_epub_internal: bool,
) -> Option<ValidatedArticleImg> {
    let raw_src = img.attr("src").map(str::trim).filter(|s| !s.is_empty())?;
    let width = img.attr("width").and_then(parse_non_negative_html_pixel_dimension);
    let height = img.attr("height").and_then(parse_non_negative_html_pixel_dimension);
    let class_attr = img.attr("class");
    let alt = img
        .attr("alt")
        .filter(|s| !s.trim().is_empty())
        .or_else(|| img.attr("title"))
        .map(str::trim)
        .filter(|s| !s.is_empty());

    if allow_epub_internal && let Some(archive_path) = crate::epub::parse_epub_asset_path(raw_src) {
        let canonical = format!(
            "{}{}",
            crate::epub::EPUB_ASSET_SCHEME,
            crate::epub::encode_epub_archive_path(&archive_path)
        );
        return Some(ValidatedArticleImg {
            url: canonical,
            alt: alt.map(str::to_owned),
            width,
            height,
        });
    }
    if is_rejected_content_img_attrs(width, height, class_attr, alt) || is_emoji_image_url(raw_src)
    {
        return None;
    }
    let candidate_src = if raw_src.contains("&amp;") {
        Cow::Owned(raw_src.replace("&amp;", "&"))
    } else {
        Cow::Borrowed(raw_src)
    };
    let resolved_url = resolve_and_validate_thumbnail_url(&candidate_src, base_url)?;
    Some(ValidatedArticleImg { url: resolved_url, alt: alt.map(str::to_owned), width, height })
}

fn transform_inline_images(
    nodes: &mut Vec<DomNode>,
    base_url: Option<&Url>,
    allow_epub_internal: bool,
) -> bool {
    let mut out = Vec::with_capacity(nodes.len());
    let mut removed_any_img = false;
    let mut trim_next_variation = false;

    for node in std::mem::take(nodes) {
        match node {
            DomNode::Text(mut text) => {
                if trim_next_variation {
                    strip_leading_variation_selectors(&mut text);
                    trim_next_variation = false;
                }
                if !text.is_empty() {
                    out.push(DomNode::Text(text));
                }
            }
            DomNode::TrustedRawHtml(raw) => {
                trim_next_variation = false;
                out.push(DomNode::TrustedRawHtml(raw));
            }
            DomNode::Element(mut el) => {
                trim_next_variation = false;
                if el.tag == "img" {
                    let src = el.attr("src").unwrap_or("");
                    let class_lower = el.attr("class").unwrap_or("").to_ascii_lowercase();
                    let alt = el
                        .attr("alt")
                        .filter(|s| !s.trim().is_empty())
                        .or_else(|| el.attr("title"))
                        .unwrap_or("")
                        .trim();
                    if is_footnote_backarrow_alt(alt) || is_footnote_backarrow_src(src) {
                        out.push(DomNode::Text(FOOTNOTE_BACKARROW_TEXT.to_owned()));
                        trim_next_variation = true;
                    } else if is_inline_latex_source(src, &class_lower) {
                        let math_nodes = if alt.is_empty() {
                            Vec::new()
                        } else {
                            styled_math_runs_to_dom_nodes(render_latex_expr_styled_runs(alt))
                        };
                        if math_nodes.is_empty() {
                            removed_any_img = true;
                        } else {
                            out.push(make_element("span", Vec::new(), math_nodes));
                        }
                    } else if is_inline_emoji_source(src, Some(&class_lower)) {
                        if !alt.is_empty() {
                            out.push(DomNode::Text(alt.to_owned()));
                        }
                    } else if validate_article_img_element(&el, base_url, allow_epub_internal)
                        .is_none()
                    {
                        removed_any_img = true;
                    } else {
                        out.push(DomNode::Element(el));
                    }
                } else {
                    let child_removed =
                        transform_inline_images(&mut el.children, base_url, allow_epub_internal);
                    if el.tag == "a"
                        && child_removed
                        && !has_visible_dom_text(&el.children)
                        && !contains_any_tag(&el.children, &["img"])
                    {
                        continue;
                    }
                    out.push(DomNode::Element(el));
                }
            }
        }
    }
    *nodes = out;
    removed_any_img
}

fn styled_math_runs_to_dom_nodes(runs: Vec<StyledMathRun>) -> Vec<DomNode> {
    let mut out = Vec::with_capacity(runs.len());
    for run in runs {
        if run.text.is_empty() {
            continue;
        }
        let mut node = DomNode::Text(run.text);
        if run.italic {
            node = make_element("i", Vec::new(), vec![node]);
        }
        if run.bold {
            node = make_element("b", Vec::new(), vec![node]);
        }
        match run.script {
            MathScript::Normal => {}
            MathScript::Subscript => node = make_element("sub", Vec::new(), vec![node]),
            MathScript::Superscript => node = make_element("sup", Vec::new(), vec![node]),
        }
        out.push(node);
    }
    out
}

fn transform_mathml_elements(nodes: &mut Vec<DomNode>, ctx: MathWalkContext) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        if el.tag == "math" {
            if ctx.inside_math || ctx.inside_pre {
                out.push(DomNode::Element(el));
                continue;
            }
            let is_block = el.attr("display").is_some_and(|d| d.eq_ignore_ascii_case("block"));
            let mut raw_mathml = String::with_capacity(128);
            serialize_nodes(&[DomNode::Element(el)], &mut raw_mathml);
            let math_nodes = styled_math_runs_to_dom_nodes(render_mathml_styled_runs(&raw_mathml));
            if math_nodes.is_empty() {
                continue;
            }
            if is_block && !ctx.inside_inline_host {
                out.push(make_element("p", Vec::new(), math_nodes));
            } else if is_block {
                out.push(make_br());
                out.push(make_element("span", Vec::new(), math_nodes));
                out.push(make_br());
            } else {
                out.push(make_element("span", Vec::new(), math_nodes));
            }
        } else {
            let next_ctx = MathWalkContext {
                inside_math: ctx.inside_math,
                inside_pre: ctx.inside_pre || el.tag == "pre",
                inside_inline_host: ctx.inside_inline_host
                    || INLINE_MATH_HOST_TAGS.contains(&el.tag.as_str()),
            };
            transform_mathml_elements(&mut el.children, next_ctx);
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

pub(super) fn extract_pre_code_text(pre_element: &DomElement) -> String {
    let mut buf = String::new();
    collect_pre_whole_text(&pre_element.children, &mut buf);
    buf.trim_matches(|c| matches!(c, '\r' | '\n')).to_owned()
}

fn collect_pre_whole_text(nodes: &[DomNode], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(t) => out.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if el.tag == "br" {
                    out.push('\n');
                } else {
                    collect_pre_whole_text(&el.children, out);
                }
            }
        }
    }
}

fn collect_descendant_pres<'a>(nodes: &'a [DomNode], out: &mut Vec<&'a DomElement>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "pre" {
            out.push(el);
        } else {
            collect_descendant_pres(&el.children, out);
        }
    }
}

fn is_line_numbers_only_text(text: &str) -> bool {
    !text.is_empty()
        && text.chars().any(|c| c.is_ascii_digit())
        && text.chars().all(|c| c.is_ascii_digit() || c.is_whitespace())
}

fn extract_line_number_table_pre(table: &DomElement) -> Option<DomElement> {
    if contains_any_tag(&table.children, &["table"]) {
        return None;
    }
    let mut pres = Vec::new();
    collect_descendant_pres(&table.children, &mut pres);
    if pres.len() != LINE_NUMBER_TABLE_PRE_COUNT {
        return None;
    }
    let first_text = extract_pre_code_text(pres[0]);
    is_line_numbers_only_text(first_text.trim()).then(|| pres[1].clone())
}

fn unwrap_line_number_tables(nodes: &mut [DomNode]) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "table"
            && let Some(code_pre) = extract_line_number_table_pre(el)
        {
            *el = code_pre;
            continue;
        }
        unwrap_line_number_tables(&mut el.children);
    }
}

fn transform_details_elements(nodes: &mut Vec<DomNode>) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        transform_details_elements(&mut el.children);
        if el.tag == "details" {
            for child in el.children {
                match child {
                    DomNode::Element(mut summary) if summary.tag == "summary" => {
                        trim_edge_nodes(&mut summary.children, false);
                        let mut strong_children = Vec::with_capacity(summary.children.len() + 1);
                        strong_children.push(DomNode::Text("▾ ".to_owned()));
                        strong_children.extend(summary.children);
                        let strong = make_element("strong", Vec::new(), strong_children);
                        out.push(make_element("p", Vec::new(), vec![strong]));
                    }
                    other => out.push(other),
                }
            }
        } else {
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

pub(super) fn ensure_strong_html(html: &str) -> String {
    if html.starts_with("<strong>") && html.ends_with("</strong>") {
        html.to_owned()
    } else {
        format!("<strong>{html}</strong>")
    }
}

pub(super) fn normalize_dom_element_inline_html(
    element: &DomElement,
    is_inside_list: bool,
) -> String {
    normalize_dom_nodes_inline_content(&element.children, is_inside_list).html
}

pub(super) fn normalize_dom_inline_content(
    element: &DomElement,
    is_inside_list: bool,
) -> NormalizedInlineContent {
    normalize_dom_nodes_inline_content(&element.children, is_inside_list)
}

const MAX_INLINE_SPLIT_DEPTH: usize = 32;
const MAX_SPLIT_ATTR_CLONE_BYTES: usize = 64 * 1024;

pub(super) struct SplitInlineParagraph {
    pub(super) html: String,
    pub(super) anchor_ids: Vec<String>,
}

struct SplitInlineResult {
    leading_break: bool,
    segments: Vec<Vec<DomNode>>,
    trailing_break: bool,
}

fn is_br_node(node: &DomNode) -> bool {
    matches!(node, DomNode::Element(el) if el.tag == "br" && el.children.is_empty())
}

fn allowed_compose_attrs(tag: &str, attrs: &[(String, String)]) -> Vec<(String, String)> {
    attrs.iter().filter(|(k, v)| is_allowed_compose_attr(tag, k, v)).cloned().collect()
}

fn attrs_without_id(attrs: &[(String, String)]) -> Vec<(String, String)> {
    attrs.iter().filter(|(k, _)| !k.eq_ignore_ascii_case("id")).cloned().collect()
}

fn attrs_byte_len(attrs: &[(String, String)]) -> usize {
    attrs.iter().map(|(k, v)| k.len() + v.len()).sum()
}

fn collect_dom_anchor_ids(nodes: &[DomNode], out: &mut Vec<String>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if let Some(id) = el.attr("id").map(str::trim).filter(|s| !s.is_empty()) {
            out.push(id.to_owned());
        }
        collect_dom_anchor_ids(&el.children, out);
    }
}

#[derive(Default)]
struct DoubleBrSplitState {
    leading_break: bool,
    segments: Vec<Vec<DomNode>>,
    current: Vec<DomNode>,
    pending_br_count: usize,
    pending_ws: Vec<DomNode>,
}

impl DoubleBrSplitState {
    fn mark_paragraph_break(&mut self) {
        self.pending_br_count = self.pending_br_count.max(2);
        self.pending_ws.clear();
    }

    fn flush_breaks(&mut self) {
        if self.pending_br_count >= 2 {
            if self.current.is_empty() && self.segments.is_empty() {
                self.leading_break = true;
            } else if !self.current.is_empty() {
                self.segments.push(std::mem::take(&mut self.current));
            }
            self.pending_br_count = 0;
            self.pending_ws.clear();
        } else if self.pending_br_count == 1 {
            self.current.push(make_br());
            self.current.append(&mut self.pending_ws);
            self.pending_br_count = 0;
        }
    }

    fn push_split_element(&mut self, mut el: DomElement, child_split: SplitInlineResult) {
        if !child_split.leading_break
            && !child_split.trailing_break
            && child_split.segments.len() <= 1
        {
            self.flush_breaks();
            el.children = child_split.segments.into_iter().next().unwrap_or_default();
            self.current.push(DomNode::Element(el));
            return;
        }
        let allowed_attrs = allowed_compose_attrs(&el.tag, &el.attrs);
        let visible_count =
            child_split.segments.iter().filter(|seg| has_visible_dom_text(seg)).count();
        if visible_count > 1
            && attrs_byte_len(&allowed_attrs).saturating_mul(visible_count)
                > MAX_SPLIT_ATTR_CLONE_BYTES
        {
            if child_split.leading_break {
                self.mark_paragraph_break();
            }
            self.flush_breaks();
            let trailing = child_split.trailing_break;
            el.attrs = allowed_attrs;
            el.children = rejoin_split_children(child_split);
            self.current.push(DomNode::Element(el));
            if trailing {
                self.mark_paragraph_break();
            }
            return;
        }
        if child_split.leading_break {
            self.mark_paragraph_break();
        }
        let mut emitted_first = false;
        let mut attrs_no_id: Option<Vec<(String, String)>> = None;
        for (seg_idx, mut child_seg) in child_split.segments.into_iter().enumerate() {
            if seg_idx > 0 {
                self.mark_paragraph_break();
            }
            trim_edge_nodes(&mut child_seg, true);
            if !has_visible_dom_text(&child_seg) {
                continue;
            }
            self.flush_breaks();
            let attrs = if emitted_first {
                attrs_no_id.get_or_insert_with(|| attrs_without_id(&allowed_attrs)).clone()
            } else {
                emitted_first = true;
                allowed_attrs.clone()
            };
            self.current.push(DomNode::Element(DomElement {
                tag: el.tag.clone(),
                attrs,
                children: child_seg,
            }));
        }
        if child_split.trailing_break {
            self.mark_paragraph_break();
        }
    }

    fn finish(mut self) -> SplitInlineResult {
        let mut trailing_break = false;
        if self.pending_br_count >= 2 {
            if self.current.is_empty() && self.segments.is_empty() {
                self.leading_break = true;
            } else {
                trailing_break = true;
            }
        } else if self.pending_br_count == 1 && !self.current.is_empty() {
            self.current.push(make_br());
            self.current.append(&mut self.pending_ws);
        }
        if !self.current.is_empty() {
            self.segments.push(self.current);
        }
        SplitInlineResult {
            leading_break: self.leading_break,
            segments: self.segments,
            trailing_break,
        }
    }
}

fn rejoin_split_children(child_split: SplitInlineResult) -> Vec<DomNode> {
    let mut joined = Vec::new();
    for (idx, seg) in child_split.segments.into_iter().enumerate() {
        if idx > 0 {
            joined.push(make_br());
            joined.push(make_br());
        }
        joined.extend(seg);
    }
    joined
}

fn split_dom_nodes_on_double_br(nodes: Vec<DomNode>, depth: usize) -> SplitInlineResult {
    let mut state = DoubleBrSplitState::default();

    for node in nodes {
        if is_br_node(&node) {
            state.pending_br_count += 1;
            state.pending_ws.clear();
            continue;
        }
        if state.pending_br_count > 0
            && matches!(&node, DomNode::Text(t) if t.chars().all(is_html_trim_ws))
        {
            state.pending_ws.push(node);
            continue;
        }
        match node {
            DomNode::Element(mut el)
                if depth < MAX_INLINE_SPLIT_DEPTH && !el.children.is_empty() =>
            {
                let child_split =
                    split_dom_nodes_on_double_br(std::mem::take(&mut el.children), depth + 1);
                state.push_split_element(el, child_split);
            }
            other => {
                state.flush_breaks();
                state.current.push(other);
            }
        }
    }

    state.finish()
}

pub(super) fn normalize_dom_nodes_inline_paragraphs(
    nodes: &[DomNode],
) -> Vec<SplitInlineParagraph> {
    let work = normalize_inline_dom_nodes_with_options(nodes, false, true);
    if !has_visible_dom_text(&work) {
        return Vec::new();
    }
    let split = split_dom_nodes_on_double_br(work, 0);
    let mut paragraphs = Vec::with_capacity(split.segments.len());
    for mut seg in split.segments {
        trim_edge_nodes(&mut seg, true);
        if !has_visible_dom_text(&seg) {
            continue;
        }
        let mut anchor_ids = Vec::new();
        collect_dom_anchor_ids(&seg, &mut anchor_ids);
        unwrap_container_tags_in_dom(&mut seg, false);
        trim_edge_nodes(&mut seg, true);
        let mut raw_html = String::with_capacity(64);
        serialize_compose_nodes(&seg, &mut raw_html, true);
        let collapsed = collapse_excess_br_tags(&raw_html);
        let html = trim_html_ws(&collapsed);
        if has_visible_html_text(html) {
            paragraphs.push(SplitInlineParagraph { html: html.to_owned(), anchor_ids });
        }
    }
    paragraphs
}

pub(super) fn normalize_dom_nodes_inline_content(
    nodes: &[DomNode],
    is_inside_list: bool,
) -> NormalizedInlineContent {
    let work = normalize_inline_dom_nodes(nodes, is_inside_list);
    let plain_text = extract_plain_text(&work, &[]);
    if plain_text.is_empty() {
        return NormalizedInlineContent {
            html: String::new(),
            plain_text: String::new(),
            max_line_length: 0,
        };
    }
    let max_line_length = compute_dom_cell_max_line_length(&work);
    let mut raw_html = String::with_capacity(plain_text.len() + 32);
    serialize_compose_nodes(&work, &mut raw_html, true);
    let collapsed = collapse_excess_br_tags(&raw_html);
    let html = trim_html_ws(&collapsed).to_owned();
    NormalizedInlineContent { html, plain_text, max_line_length }
}

fn normalize_inline_dom_nodes(nodes: &[DomNode], is_inside_list: bool) -> Vec<DomNode> {
    normalize_inline_dom_nodes_with_options(nodes, is_inside_list, false)
}

fn normalize_inline_dom_nodes_with_options(
    nodes: &[DomNode],
    is_inside_list: bool,
    preserve_id_containers: bool,
) -> Vec<DomNode> {
    let mut work = nodes.to_vec();
    strip_inline_media(&mut work);
    flatten_nested_quotes(&mut work);
    flatten_inline_pre_and_tables(&mut work);
    flatten_lists_in_dom(&mut work, is_inside_list);
    unwrap_paragraphs_in_dom(&mut work);
    unwrap_container_tags_in_dom(&mut work, preserve_id_containers);
    normalize_compose_inline_tags(&mut work);
    normalize_text_nodes_in_dom(&mut work);
    trim_edge_nodes(&mut work, true);
    work
}

fn strip_inline_media(nodes: &mut Vec<DomNode>) {
    nodes.retain_mut(|node| {
        let DomNode::Element(el) = node else {
            return true;
        };
        if STRIPPED_INLINE_MEDIA_TAGS.contains(&el.tag.as_str()) {
            return false;
        }
        strip_inline_media(&mut el.children);
        true
    });
}

fn flatten_nested_quotes(nodes: &mut [DomNode]) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "blockquote" {
            "p".clone_into(&mut el.tag);
        }
        flatten_nested_quotes(&mut el.children);
    }
}

fn collect_direct_table_trs<'a>(nodes: &'a [DomNode], out: &mut Vec<&'a DomElement>) {
    for node in nodes {
        if out.len() >= MAX_TABLE_ROWS {
            return;
        }
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "table" {
            continue;
        }
        if el.tag == "tr" {
            out.push(el);
        } else {
            collect_direct_table_trs(&el.children, out);
        }
    }
}

fn flatten_inline_pre_and_tables(nodes: &mut Vec<DomNode>) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        if el.tag == "pre" {
            let code_text = extract_pre_code_text(&el);
            if !code_text.is_empty() {
                out.push(make_br());
                for (idx, line) in code_text.split('\n').enumerate() {
                    if idx > 0 {
                        out.push(make_br());
                    }
                    let line = line.trim_end_matches('\r');
                    let leading_spaces = line.bytes().take_while(|&b| b == b' ').count();
                    if leading_spaces > 0 {
                        out.push(DomNode::Text("\u{00A0}".repeat(leading_spaces)));
                    }
                    let rest = &line[leading_spaces..];
                    out.push(make_element("tt", Vec::new(), vec![DomNode::Text(rest.to_owned())]));
                }
                out.push(make_br());
            }
        } else if el.tag == "table" {
            let mut trs = Vec::new();
            collect_direct_table_trs(&el.children, &mut trs);
            let mut row_texts = Vec::new();
            for tr in trs {
                let cells: Vec<String> = tr
                    .children
                    .iter()
                    .filter_map(|child| match child {
                        DomNode::Element(cell) if matches!(cell.tag.as_str(), "th" | "td") => {
                            Some(cell)
                        }
                        _ => None,
                    })
                    .take(MAX_TABLE_COLS)
                    .filter_map(|cell| {
                        let text = extract_plain_text(&cell.children, &["table"]);
                        (!text.is_empty()).then_some(text)
                    })
                    .collect();
                if !cells.is_empty() {
                    row_texts.push(cells.join(" · "));
                }
            }
            if !row_texts.is_empty() {
                out.push(make_br());
                for (idx, row_text) in row_texts.into_iter().enumerate() {
                    if idx > 0 {
                        out.push(make_br());
                    }
                    out.push(DomNode::Text(row_text));
                }
                out.push(make_br());
            }
        } else {
            flatten_inline_pre_and_tables(&mut el.children);
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

fn flatten_lists_in_dom(nodes: &mut Vec<DomNode>, root_is_list_item: bool) {
    for _ in 0..MAX_NESTING_PASSES {
        if !flatten_leaf_lists_pass(nodes, root_is_list_item, false) {
            break;
        }
    }
}

fn flatten_leaf_lists_pass(
    nodes: &mut Vec<DomNode>,
    root_is_list_item: bool,
    has_ancestor_list: bool,
) -> bool {
    let mut changed = false;
    let mut out = Vec::with_capacity(nodes.len());

    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        let is_list = matches!(el.tag.as_str(), "ul" | "ol");
        if is_list && !contains_any_tag(&el.children, &["ul", "ol"]) {
            changed = true;
            let nested_in_list = root_is_list_item || has_ancestor_list;
            let ordered = el.tag == "ol";
            let indent = if nested_in_list { "\u{00A0}\u{00A0}" } else { "" };
            let bullet = if nested_in_list { "◦" } else { "•" };
            let inline_nodes = format_dom_list_items_inline(&el, ordered, indent, bullet);
            trim_trailing_ws_of_last_text(&mut out);
            out.extend(inline_nodes);
        } else {
            if flatten_leaf_lists_pass(
                &mut el.children,
                root_is_list_item,
                has_ancestor_list || is_list,
            ) {
                changed = true;
            }
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
    changed
}

pub(super) struct OwnListItem<'a> {
    pub(super) element: &'a DomElement,
    pub(super) wrapper_tag: Option<&'a str>,
}

pub(super) fn select_own_list_items(list_element: &DomElement) -> Vec<OwnListItem<'_>> {
    let mut out = Vec::new();
    collect_own_list_items(&list_element.children, None, &mut out);
    out
}

fn collect_own_list_items<'a>(
    nodes: &'a [DomNode],
    parent_tag: Option<&'a str>,
    out: &mut Vec<OwnListItem<'a>>,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "li" {
            let wrapper_tag = parent_tag.filter(|t| INLINE_LIST_WRAPPER_TAGS.contains(t));
            out.push(OwnListItem { element: el, wrapper_tag });
        } else if !matches!(el.tag.as_str(), "ul" | "ol") {
            collect_own_list_items(&el.children, Some(el.tag.as_str()), out);
        }
    }
}

pub(super) fn format_list_item_element_html(item: &OwnListItem<'_>) -> String {
    let normalized = normalize_dom_element_inline_html(item.element, true);
    if let Some(wrapper) = item.wrapper_tag
        && has_visible_html_text(&normalized)
    {
        format!("<{wrapper}>{normalized}</{wrapper}>")
    } else {
        normalized
    }
}

fn format_dom_list_items_inline(
    list_element: &DomElement,
    ordered: bool,
    indent: &str,
    bullet_symbol: &str,
) -> Vec<DomNode> {
    let items: Vec<Vec<DomNode>> = select_own_list_items(list_element)
        .into_iter()
        .filter_map(|item| {
            let normalized = normalize_inline_dom_nodes(&item.element.children, true);
            if !has_visible_dom_text(&normalized) {
                return None;
            }
            let mut nodes = normalized;
            if let Some(wrapper) = item.wrapper_tag {
                nodes = vec![make_element(wrapper, Vec::new(), nodes)];
            }
            Some(nodes)
        })
        .collect();
    if items.is_empty() {
        return Vec::new();
    }
    let start_idx = list_element
        .attr("start")
        .and_then(|s| s.parse::<i32>().ok())
        .filter(|&n| n > 0)
        .unwrap_or(1);
    let mut out = Vec::new();
    for (idx, item_nodes) in items.into_iter().enumerate() {
        out.push(make_br());
        let offset = i32::try_from(idx).unwrap_or(0);
        let marker = if ordered {
            format!("{indent}{}. ", start_idx.saturating_add(offset))
        } else {
            format!("{indent}{bullet_symbol} ")
        };
        out.push(DomNode::Text(marker));
        out.extend(item_nodes);
    }
    out
}

fn trim_trailing_ws_of_last_text(out: &mut Vec<DomNode>) {
    if let Some(DomNode::Text(prev)) = out.last_mut() {
        let trimmed = prev.trim_end_matches(is_html_trim_ws).to_owned();
        if trimmed.is_empty() {
            out.pop();
        } else {
            *prev = trimmed;
        }
    }
}

fn is_visible_paragraph_sibling(node: &DomNode) -> bool {
    match node {
        DomNode::Text(t) => !t.chars().all(is_html_trim_ws),
        DomNode::TrustedRawHtml(raw) => has_visible_html_text(raw),
        DomNode::Element(el) => el.tag != "br" && has_visible_dom_text(&el.children),
    }
}

fn unwrap_paragraphs_in_dom(nodes: &mut Vec<DomNode>) {
    let mut input = std::mem::take(nodes);
    let last_visible_idx = if input.len() > 1
        && input.iter().any(|n| matches!(n, DomNode::Element(el) if el.tag == "p"))
    {
        input.iter().rposition(is_visible_paragraph_sibling)
    } else {
        None
    };
    let mut out = Vec::with_capacity(input.len());
    let mut idx = 0usize;
    while idx < input.len() {
        let is_p = matches!(&input[idx], DomNode::Element(el) if el.tag == "p");
        if is_p {
            trim_trailing_ws_of_last_text(&mut out);
            if let Some(DomNode::Text(next_text)) = input.get_mut(idx + 1) {
                let trimmed = next_text.trim_start_matches(is_html_trim_ws).to_owned();
                *next_text = trimmed;
            }
            let has_after = last_visible_idx.is_some_and(|last| last > idx);
            let node = std::mem::replace(&mut input[idx], DomNode::Text(String::new()));
            if let DomNode::Element(mut p_el) = node {
                unwrap_paragraphs_in_dom(&mut p_el.children);
                out.extend(p_el.children);
            }
            if has_after {
                out.push(make_br());
                out.push(make_br());
            }
        } else {
            let node = std::mem::replace(&mut input[idx], DomNode::Text(String::new()));
            match node {
                DomNode::Text(t) if t.is_empty() => {}
                DomNode::Element(mut el) => {
                    unwrap_paragraphs_in_dom(&mut el.children);
                    out.push(DomNode::Element(el));
                }
                other => out.push(other),
            }
        }
        idx += 1;
    }
    *nodes = out;
}

fn unwrap_container_tags_in_dom(nodes: &mut Vec<DomNode>, preserve_id_containers: bool) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        unwrap_container_tags_in_dom(&mut el.children, preserve_id_containers);
        let keep_for_id =
            preserve_id_containers && el.attr("id").is_some_and(|id| !id.trim().is_empty());
        if INLINE_UNWRAP_CONTAINER_TAGS.contains(&el.tag.as_str()) && !keep_for_id {
            out.extend(el.children);
        } else {
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

fn normalize_text_nodes_in_dom(nodes: &mut Vec<DomNode>) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        match node {
            DomNode::Text(raw) => {
                if raw.contains(['\n', '\r']) {
                    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
                    replace_newlines_in_text_node(&normalized, &mut out);
                } else {
                    out.push(DomNode::Text(raw));
                }
            }
            DomNode::TrustedRawHtml(raw) => out.push(DomNode::TrustedRawHtml(raw)),
            DomNode::Element(mut el) => {
                normalize_text_nodes_in_dom(&mut el.children);
                out.push(DomNode::Element(el));
            }
        }
    }
    *nodes = out;
}

fn replace_newlines_in_text_node(raw: &str, out: &mut Vec<DomNode>) {
    let core = raw.trim_matches(|c| matches!(c, ' ' | '\t' | '\n'));
    if core.is_empty() {
        if raw.bytes().filter(|&b| b == b'\n').count() >= BLANK_LINE_NEWLINES {
            out.push(make_br());
            out.push(make_br());
        } else {
            out.push(DomNode::Text(" ".to_owned()));
        }
        return;
    }
    let leading_len = raw.find(|c: char| !is_html_trim_ws(c)).unwrap_or(raw.len());
    let leading_ws = &raw[..leading_len];
    let trailing_start = raw
        .rfind(|c: char| !is_html_trim_ws(c))
        .map_or(0, |pos| pos + raw[pos..].chars().next().map_or(0, char::len_utf8));
    let trailing_ws = &raw[trailing_start..];
    let leading_break = leading_ws.bytes().filter(|&b| b == b'\n').count() >= BLANK_LINE_NEWLINES;
    let trailing_break = trailing_ws.bytes().filter(|&b| b == b'\n').count() >= BLANK_LINE_NEWLINES;

    if leading_break {
        out.push(make_br());
        out.push(make_br());
    }
    let mut current_text = String::new();
    if !leading_break && !leading_ws.is_empty() {
        current_text.push(' ');
    }
    append_multiline_core_nodes(core, &mut current_text, out);
    if !trailing_break && !trailing_ws.is_empty() {
        current_text.push(' ');
    }
    flush_text_builder(&mut current_text, out);
    if trailing_break {
        out.push(make_br());
        out.push(make_br());
    }
}

fn append_multiline_core_nodes(core: &str, current_text: &mut String, out: &mut Vec<DomNode>) {
    let mut blank_line_pending = false;
    for (idx, line) in core.split('\n').enumerate() {
        let clean = line.trim_matches(|c| matches!(c, ' ' | '\t'));
        if clean.is_empty() {
            blank_line_pending = true;
        } else if idx == 0 {
            current_text.push_str(clean);
        } else if let Some(rest) = clean.strip_prefix(PLAIN_BULLET_PREFIX) {
            flush_text_builder(current_text, out);
            out.push(make_br());
            current_text.push_str("• ");
            current_text.push_str(rest);
            blank_line_pending = false;
        } else if blank_line_pending {
            flush_text_builder(current_text, out);
            out.push(make_br());
            out.push(make_br());
            current_text.push_str(clean);
            blank_line_pending = false;
        } else {
            current_text.push(' ');
            current_text.push_str(clean);
        }
    }
}

fn flush_text_builder(buf: &mut String, out: &mut Vec<DomNode>) {
    if !buf.is_empty() {
        out.push(DomNode::Text(std::mem::take(buf)));
    }
}

fn is_removable_edge_node(node: &DomNode, strip_br: bool) -> bool {
    match node {
        DomNode::Text(t) => t.chars().all(is_html_trim_ws),
        DomNode::Element(el) => strip_br && el.tag == "br",
        DomNode::TrustedRawHtml(_) => false,
    }
}

fn trim_edge_nodes(nodes: &mut Vec<DomNode>, strip_br: bool) {
    let Some(first_keep) = nodes.iter().position(|n| !is_removable_edge_node(n, strip_br)) else {
        nodes.clear();
        return;
    };
    if first_keep > 0 {
        nodes.drain(..first_keep);
    }
    if let Some(last_keep) = nodes.iter().rposition(|n| !is_removable_edge_node(n, strip_br)) {
        nodes.truncate(last_keep + 1);
    }
    if let Some(DomNode::Text(first_text)) = nodes.first_mut() {
        let trimmed = first_text.trim_start_matches(is_html_trim_ws).to_owned();
        *first_text = trimmed;
    }
    if let Some(DomNode::Text(last_text)) = nodes.last_mut() {
        let trimmed = last_text.trim_end_matches(is_html_trim_ws).to_owned();
        *last_text = trimmed;
    }
}

fn collapse_excess_br_tags(html: &str) -> String {
    let triple = "<br/><br/><br/>";
    if !html.contains(triple) {
        return html.to_owned();
    }
    let mut out = String::with_capacity(html.len());
    let mut rest = html;
    let mut consecutive_brs = 0usize;
    while let Some(pos) = rest.find(BR_XHTML) {
        if pos > 0 {
            out.push_str(&rest[..pos]);
            consecutive_brs = 0;
        }
        consecutive_brs += 1;
        if consecutive_brs <= 2 {
            out.push_str(BR_XHTML);
        }
        rest = &rest[pos + BR_XHTML.len()..];
    }
    out.push_str(rest);
    out
}

fn compute_dom_cell_max_line_length(nodes: &[DomNode]) -> usize {
    let mut lines = String::new();
    append_dom_text_with_line_breaks(nodes, &mut lines);
    lines
        .split('\n')
        .map(|line| line.replace('\u{00A0}', " ").trim().chars().count())
        .max()
        .unwrap_or(0)
}

fn append_dom_text_with_line_breaks(nodes: &[DomNode], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(t) => push_collapsed_inline_ws(t, out),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if el.tag == "br" {
                    out.push('\n');
                } else {
                    append_dom_text_with_line_breaks(&el.children, out);
                }
            }
        }
    }
}

fn push_collapsed_inline_ws(text: &str, out: &mut String) {
    let mut last_was_space = false;
    for ch in text.chars() {
        if is_html_trim_ws(ch) {
            if !last_was_space {
                out.push(' ');
                last_was_space = true;
            }
        } else {
            out.push(ch);
            last_was_space = false;
        }
    }
}
