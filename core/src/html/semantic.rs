use std::collections::HashMap;

use url::Url;

#[cfg(test)]
use super::dom::parse_html_document;
use super::{
    MAX_SUMMARY_CHARS,
    code_lang::{extract_language_hint_from_element, is_supported_highlight_language},
    dom::{
        DomElement, DomNode, ParsedHtmlDocument, extract_first_paragraph_from_nodes,
        extract_plain_text_excerpt, has_non_ws_text, parse_html_fragment, serialize_nodes,
        walk_elements,
    },
    policy::{
        PROSE_CLEAN_CONTENT_TAGS, is_block_tag, is_void_tag, resolve_thumbnail_from_img_attrs,
    },
    pre_prose,
};
#[cfg(any(feature = "uniffi", test))]
use crate::url_guard::validate_public_url;
use crate::{
    document_meta::collapse_whitespace,
    media_urls::{
        is_valid_youtube_video_id, is_youtube_any_host, resolve_and_validate_thumbnail_url,
    },
    url_guard::resolve_url_against_base,
};

/// Typographic styling flags lifted from stylesheet rules, semantic classes, or inline `style`.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(super) struct TypographicFlags {
    italic: Option<bool>,
    bold: Option<bool>,
    underline: Option<bool>,
    strikethrough: Option<bool>,
    monospace: Option<bool>,
    superscript: Option<bool>,
    subscript: Option<bool>,
    small: Option<bool>,
    hidden: Option<bool>,
}

impl TypographicFlags {
    const fn merge_over(&mut self, other: Self) {
        if other.italic.is_some() {
            self.italic = other.italic;
        }
        if other.bold.is_some() {
            self.bold = other.bold;
        }
        if other.underline.is_some() {
            self.underline = other.underline;
        }
        if other.strikethrough.is_some() {
            self.strikethrough = other.strikethrough;
        }
        if other.monospace.is_some() {
            self.monospace = other.monospace;
        }
        if other.superscript.is_some() {
            self.superscript = other.superscript;
        }
        if other.subscript.is_some() {
            self.subscript = other.subscript;
        }
        if other.small.is_some() {
            self.small = other.small;
        }
        if other.hidden.is_some() {
            self.hidden = other.hidden;
        }
    }

    const fn is_empty(self) -> bool {
        self.italic.is_none()
            && self.bold.is_none()
            && self.underline.is_none()
            && self.strikethrough.is_none()
            && self.monospace.is_none()
            && self.superscript.is_none()
            && self.subscript.is_none()
            && self.small.is_none()
            && self.hidden.is_none()
    }
}

#[derive(Debug, Clone, Copy, Default)]
#[allow(clippy::struct_excessive_bools)]
struct AncestorContext {
    in_pre: bool,
    in_em: bool,
    in_strong: bool,
    in_u: bool,
    in_s: bool,
    in_code: bool,
    in_sup: bool,
    in_sub: bool,
    in_small: bool,
}

impl AncestorContext {
    fn for_tag(self, tag: &str) -> Self {
        let mut next = self;
        match tag {
            "pre" => next.in_pre = true,
            "em" | "i" | "cite" | "dfn" | "var" | "blockquote" | "figcaption" => next.in_em = true,
            "strong" | "b" => next.in_strong = true,
            "u" | "ins" => next.in_u = true,
            "s" | "del" | "strike" => next.in_s = true,
            "code" | "tt" | "kbd" | "samp" => next.in_code = true,
            "sup" => next.in_sup = true,
            "sub" => next.in_sub = true,
            "small" => next.in_small = true,
            _ => {}
        }
        next
    }
}

fn has_block_descendant(el: &DomElement) -> bool {
    el.children.iter().any(|child| match child {
        DomNode::Text(_) | DomNode::TrustedRawHtml(_) => false,
        DomNode::Element(child_el) => is_block_tag(&child_el.tag) || has_block_descendant(child_el),
    })
}

fn has_visible_text(el: &DomElement) -> bool {
    el.children.iter().any(|child| match child {
        DomNode::Text(t) => has_non_ws_text(t),
        DomNode::TrustedRawHtml(h) => !h.trim().is_empty(),
        DomNode::Element(child_el) => !is_void_tag(&child_el.tag) && has_visible_text(child_el),
    })
}

fn element_text_len(el: &DomElement) -> usize {
    el.children
        .iter()
        .map(|child| match child {
            DomNode::Text(t) | DomNode::TrustedRawHtml(t) => {
                t.split_whitespace().map(str::len).sum()
            }
            DomNode::Element(child_el) => element_text_len(child_el),
        })
        .sum()
}

fn element_content_score(el: &DomElement) -> usize {
    element_text_len(el).saturating_add(element_media_bonus(el))
}

const MAX_CSS_MEDIA_DEPTH: usize = 8;

fn element_media_bonus(el: &DomElement) -> usize {
    let own = if el.tag == "img" {
        40
    } else if el.tag == "figure"
        && el
            .attr("class")
            .is_some_and(|c| c.split_whitespace().any(|t| t.eq_ignore_ascii_case("video-embed")))
    {
        80
    } else {
        0
    };
    el.children.iter().fold(own, |acc, child| match child {
        DomNode::Element(child_el) => acc.saturating_add(element_media_bonus(child_el)),
        DomNode::Text(_) | DomNode::TrustedRawHtml(_) => acc,
    })
}

/// Extracts simple class-based typographic rules from inline `<style>` elements in a parsed HTML5
/// document.
///
/// Only unconditional or screen-scoped class selectors without pseudo-classes/pseudo-elements are
/// collected, and `display: none` / `visibility: hidden` are only honored from top-level rules
/// (never from responsive `@media` blocks).
#[must_use]
pub(super) fn parse_stylesheet_typographic_rules_from_dom(
    doc: &ParsedHtmlDocument,
) -> HashMap<String, TypographicFlags> {
    let mut rules: HashMap<String, TypographicFlags> = HashMap::new();
    walk_elements(&doc.nodes, &["svg", "noscript", "template", "math"], &mut |el| {
        if el.tag == "style" {
            let css = el.plain_text();
            if !css.trim().is_empty() {
                parse_css_stylesheet_into(&css, &mut rules);
            }
        }
        true
    });
    rules
}

#[cfg(test)]
#[must_use]
fn parse_stylesheet_typographic_rules(raw_html: &str) -> HashMap<String, TypographicFlags> {
    let doc = parse_html_document(raw_html);
    parse_stylesheet_typographic_rules_from_dom(&doc)
}

fn strip_css_comments(css: &str) -> String {
    let mut out = String::with_capacity(css.len());
    let mut rest = css;
    while let Some(start) = rest.find("/*") {
        out.push_str(&rest[..start]);
        let after = &rest[start + 2..];
        if let Some(end) = after.find("*/") {
            rest = &after[end + 2..];
        } else {
            return out;
        }
    }
    out.push_str(rest);
    out
}

fn parse_css_stylesheet_into(raw_css: &str, out: &mut HashMap<String, TypographicFlags>) {
    let cleaned = strip_css_comments(raw_css);
    parse_cleaned_css_into(&cleaned, false, 0, out);
}

fn parse_cleaned_css_into(
    cleaned: &str,
    inside_media: bool,
    depth: usize,
    out: &mut HashMap<String, TypographicFlags>,
) {
    if depth >= MAX_CSS_MEDIA_DEPTH {
        return;
    }
    let bytes = cleaned.as_bytes();
    let mut i = 0usize;

    while i < bytes.len() {
        while i < bytes.len() && (bytes[i].is_ascii_whitespace() || bytes[i] == b';') {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let header_start = i;
        while i < bytes.len() && bytes[i] != b'{' && bytes[i] != b';' {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        if bytes[i] == b';' {
            i += 1;
            continue;
        }
        let header = cleaned[header_start..i].trim();
        let body_start = i + 1;
        let Some(body_end) = find_matching_brace(cleaned, i) else {
            break;
        };
        let body = &cleaned[body_start..body_end];
        i = body_end + 1;

        if header.starts_with('@') {
            let header_lower = header.to_ascii_lowercase();
            if header_lower.starts_with("@media") && !header_lower.contains("print") {
                parse_cleaned_css_into(body, true, depth + 1, out);
            }
            continue;
        }

        let mut flags = parse_css_declarations(body);
        if inside_media {
            flags.hidden = None;
        }
        if flags.is_empty() {
            continue;
        }
        for selector in header.split(',') {
            if let Some(cls) = extract_target_class_from_selector(selector) {
                out.entry(cls).or_default().merge_over(flags);
            }
        }
    }
}

const fn find_matching_brace(s: &str, open_idx: usize) -> Option<usize> {
    let mut depth = 0usize;
    let mut quote: Option<u8> = None;
    let bytes = s.as_bytes();
    let mut i = open_idx;
    while i < bytes.len() {
        let b = bytes[i];
        match quote {
            Some(_) if b == b'\\' => {
                i += 2;
                continue;
            }
            Some(q) if b == q => quote = None,
            None if b == b'"' || b == b'\'' => quote = Some(b),
            None if b == b'{' => depth += 1,
            None if b == b'}' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    return Some(i);
                }
            }
            Some(_) | None => {}
        }
        i += 1;
    }
    None
}

fn extract_target_class_from_selector(raw_selector: &str) -> Option<String> {
    let trimmed = raw_selector.trim();
    if trimmed.is_empty() || trimmed.contains(':') || trimmed.contains('[') {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    for skip_ctx in [
        ".home",
        ".page-id-",
        "header",
        "footer",
        "nav",
        ".sidebar",
        ".comment",
        ".wp-block-comment",
        ".wp-block-latest-comments",
        ".wp-block-navigation",
        ".wp-block-site-",
        ".pp-brand",
        ".pp-summary",
        ".pp-terms",
        ".pp-intro",
    ] {
        if lower.contains(skip_ctx) {
            return None;
        }
    }
    let last_compound =
        trimmed.rsplit(|c: char| c.is_ascii_whitespace() || matches!(c, '>' | '+' | '~')).next()?;
    let dot_pos = last_compound.find('.')?;
    let class_part = &last_compound[dot_pos + 1..];
    // Reject multi-class compound selectors like `.a.b` so we don't over-apply `.a` alone.
    if class_part.is_empty() || class_part.contains('.') || class_part.contains('#') {
        return None;
    }
    let prefix = &last_compound[..dot_pos];
    if !prefix.is_empty() && !prefix.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
        return None;
    }
    if !class_part.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
        return None;
    }
    Some(class_part.to_ascii_lowercase())
}

#[must_use]
fn parse_css_declarations(decls: &str) -> TypographicFlags {
    let mut flags = TypographicFlags::default();
    for part in decls.split(';') {
        let Some((raw_prop, raw_val)) = part.split_once(':') else {
            continue;
        };
        let prop = raw_prop.trim().to_ascii_lowercase();
        let val = raw_val.trim().trim_end_matches("!important").trim().to_ascii_lowercase();
        if val.is_empty() {
            continue;
        }
        apply_css_property(&mut flags, &prop, &val);
    }
    flags
}

fn apply_css_property(flags: &mut TypographicFlags, prop: &str, val: &str) {
    match prop {
        "font-style" => {
            if val.starts_with("italic") || val.starts_with("oblique") {
                flags.italic = Some(true);
            } else if matches!(val, "normal" | "initial" | "unset") {
                flags.italic = Some(false);
            }
        }
        "font-weight" => {
            if matches!(val, "bold" | "bolder") {
                flags.bold = Some(true);
            } else if matches!(val, "normal" | "lighter" | "initial" | "unset") {
                flags.bold = Some(false);
            } else if let Ok(num) = val.parse::<u16>() {
                flags.bold = Some(num >= 600);
            }
        }
        "text-decoration" | "text-decoration-line" => {
            if val == "none" {
                flags.underline = Some(false);
                flags.strikethrough = Some(false);
            } else {
                if val.split_whitespace().any(|t| t == "line-through") {
                    flags.strikethrough = Some(true);
                }
                if val.split_whitespace().any(|t| t == "underline") {
                    flags.underline = Some(true);
                }
            }
        }
        "font-family" => {
            if val.contains("monospace")
                || val.contains("courier")
                || val.contains("menlo")
                || val.contains("consolas")
                || val.contains("monaco")
            {
                flags.monospace = Some(true);
            }
        }
        "vertical-align" => match val {
            "super" => flags.superscript = Some(true),
            "sub" => flags.subscript = Some(true),
            "baseline" | "normal" => {
                flags.superscript = Some(false);
                flags.subscript = Some(false);
            }
            _ => {}
        },
        "font-size" if is_small_css_font_size(val) => {
            flags.small = Some(true);
        }
        "display" if val == "none" => {
            flags.hidden = Some(true);
        }
        "visibility" if val == "hidden" => {
            flags.hidden = Some(true);
        }
        _ => {}
    }
}

fn is_small_css_font_size(val: &str) -> bool {
    if matches!(val, "smaller" | "small" | "x-small" | "xx-small") {
        return true;
    }
    if let Some(num) = val
        .strip_suffix("em")
        .and_then(|s| (!s.ends_with('r')).then(|| s.trim().parse::<f32>().ok()))
        .flatten()
    {
        return num > 0.0 && num <= 0.88;
    }
    if let Some(num) = val.strip_suffix('%').and_then(|s| s.trim().parse::<f32>().ok()) {
        return num > 0.0 && num <= 88.0;
    }
    false
}

fn builtin_class_flags(class_attr: &str) -> TypographicFlags {
    let mut flags = TypographicFlags::default();
    for raw_tok in class_attr.split_whitespace() {
        let tok = raw_tok.to_ascii_lowercase();
        match tok.as_str() {
            "sr-only"
            | "screen-reader-text"
            | "visually-hidden"
            | "pp-visually-hidden"
            | "d-none"
            | "u-hidden"
            | "hidden"
            | "sharedaddy"
            | "jp-relatedposts"
            | "jetpack-likes-widget-wrapper" => {
                flags.hidden = Some(true);
            }
            "author-line" | "byline" | "post-byline" | "article-byline" | "entry-byline"
            | "author-bio" | "author-credit" | "author-affiliation" | "subtitle"
            | "post-subtitle" | "article-subtitle" | "entry-subtitle" | "subhead" | "deck"
            | "dek" | "standfirst" | "epigraph" | "caption" | "wp-caption-text"
            | "wp-element-caption" | "image-caption" | "photo-caption" | "figure-caption"
            | "credit" | "photo-credit" | "attribution" | "italic" | "italics" | "font-italic"
            | "is-italic" | "oblique" => {
                flags.italic = Some(true);
            }
            "bold" | "font-bold" | "font-semibold" | "is-bold" => {
                flags.bold = Some(true);
            }
            "underline" | "is-underlined" => {
                flags.underline = Some(true);
            }
            "line-through" | "strike" | "strikethrough" | "is-strikethrough" => {
                flags.strikethrough = Some(true);
            }
            "monospace" | "font-mono" => {
                flags.monospace = Some(true);
            }
            "pp-in-reply-to" | "pp-series-note" | "series-note" | "editors-note"
            | "editor-note" => {
                flags.small = Some(true);
            }
            _ => {}
        }
    }
    flags
}

pub(super) fn contains_ascii_case_insensitive(haystack: &str, needle: &[u8]) -> bool {
    haystack.as_bytes().windows(needle.len()).any(|w| w.eq_ignore_ascii_case(needle))
}

pub(super) struct PreprocessedHtml {
    pub(super) html: String,
    pub(super) first_thumbnail: Option<String>,
    pub(super) first_paragraph: Option<String>,
    pub(super) plain_text_fallback: Option<String>,
}

#[derive(Debug, Clone, Copy, Default)]
#[allow(clippy::struct_excessive_bools)]
pub(super) struct PreprocessDomOptions {
    pub(super) extract_article: bool,
    pub(super) find_first_image: bool,
    pub(super) extract_summary_fallbacks: bool,
    pub(super) preserve_img_class: bool,
}

#[derive(Clone, Copy)]
struct TransformConfig<'a> {
    css_rules: &'a HashMap<String, TypographicFlags>,
    preserve_img_class: bool,
}

/// Parses an HTML fragment via `html5ever`, lifts typographic styles/classes into semantic HTML
/// elements, and rewrites recognized video embeds.
///
/// The returned HTML must still be passed through the final `ammonia` sanitizer pass.
#[cfg(test)]
#[must_use]
fn preprocess_semantic_html(
    raw_html: &str,
    css_rules: &HashMap<String, TypographicFlags>,
    extract_article: bool,
) -> String {
    let nodes = if extract_article {
        parse_html_document(raw_html).into_body_children()
    } else {
        parse_html_fragment(raw_html)
    };
    preprocess_parsed_dom(
        nodes,
        css_rules,
        None,
        PreprocessDomOptions { extract_article, ..PreprocessDomOptions::default() },
    )
    .html
}

/// Fast-path fragment preprocessor for [`super::HtmlSanitizer::clean_with_base`]: skips DOM parsing
/// entirely when no class/style/hidden/embed attributes or tags are present.
#[must_use]
pub(super) fn preprocess_semantic_fragment(raw_html: &str, base_url: Option<&Url>) -> String {
    if !contains_ascii_case_insensitive(raw_html, b"class=")
        && !contains_ascii_case_insensitive(raw_html, b"style=")
        && !contains_ascii_case_insensitive(raw_html, b"hidden")
        && !contains_ascii_case_insensitive(raw_html, b"data-lang")
        && !contains_ascii_case_insensitive(raw_html, b"<iframe")
        && !contains_ascii_case_insensitive(raw_html, b"<lite-youtube")
        && !contains_ascii_case_insensitive(raw_html, b"<lite-vimeo")
        && !contains_ascii_case_insensitive(raw_html, b"<annotation")
        && !contains_ascii_case_insensitive(raw_html, b"<pre")
    {
        return raw_html.to_owned();
    }
    let root = parse_html_fragment(raw_html);
    preprocess_parsed_dom(root, &HashMap::new(), base_url, PreprocessDomOptions::default()).html
}

/// Parses `raw_html` once via `html5ever`, strips clean-content containers, rewrites recognized
/// video embeds, lifts semantic typographic styles/classes, and returns the transformed DOM tree.
#[must_use]
pub(super) fn preprocess_semantic_fragment_nodes(
    raw_html: &str,
    base_url: Option<&Url>,
) -> Vec<DomNode> {
    if raw_html.is_empty() {
        return Vec::new();
    }
    if let Some(reflowed) = pre_prose::try_reflow_raw_plain_text_fragment(raw_html) {
        return reflowed;
    }
    if !raw_html.contains(['<', '&']) {
        return vec![DomNode::Text(raw_html.to_owned())];
    }
    let mut root = parse_html_fragment(raw_html);
    strip_clean_content_tags(&mut root);
    rewrite_video_embeds(&mut root, base_url);
    pre_prose::reflow_prose_pre_nodes(&mut root);
    let empty_rules = HashMap::new();
    let config = TransformConfig { css_rules: &empty_rules, preserve_img_class: false };
    let mut transformed = Vec::with_capacity(root.len());
    for node in root {
        transform_node(
            node,
            config,
            TypographicFlags::default(),
            AncestorContext::default(),
            None,
            &mut transformed,
        );
    }
    transformed
}

/// Parses `raw_html` once via `html5ever` and applies reader semantic preprocessing directly to
/// the DOM tree without an intermediate HTML serialization/re-parse round-trip.
#[cfg(any(feature = "uniffi", test))]
#[must_use]
pub(super) fn preprocess_reader_fragment_nodes(
    raw_html: &str,
    base_url: Option<&Url>,
) -> Vec<DomNode> {
    if raw_html.is_empty() {
        return Vec::new();
    }
    if let Some(reflowed) = pre_prose::try_reflow_raw_plain_text_fragment(raw_html) {
        return reflowed;
    }
    if !raw_html.contains(['<', '&']) {
        return vec![DomNode::Text(raw_html.to_owned())];
    }
    let valid_base = base_url.filter(|base| validate_public_url(base).is_ok());
    let mut root = parse_html_fragment(raw_html);
    strip_clean_content_tags(&mut root);
    rewrite_video_embeds(&mut root, valid_base);
    pre_prose::reflow_prose_pre_nodes(&mut root);
    let config = TransformConfig { css_rules: &HashMap::new(), preserve_img_class: true };
    let mut transformed = Vec::with_capacity(root.len());
    for node in root {
        transform_node(
            node,
            config,
            TypographicFlags::default(),
            AncestorContext::default(),
            None,
            &mut transformed,
        );
    }
    transformed
}

/// Full fragment preprocessor for reader DOM pipelines that are not followed by `ammonia`: always
/// strips clean-content container tags (`<script>`, `<style>`, `<noscript>`, `<template>`, `<svg>`,
/// `<object>`, `<embed>`, `<annotation-xml>`, etc.), rewrites recognized video embeds, removes
/// unrecognized `<iframe>` elements, preserves `<img>` `class` attributes for downstream inline
/// LaTeX/emoji detection, and lifts semantic styles/classes.
#[cfg(any(feature = "uniffi", test))]
#[must_use]
pub(super) fn preprocess_reader_fragment(raw_html: &str, base_url: Option<&Url>) -> String {
    if !raw_html.contains('<') {
        return raw_html.to_owned();
    }
    let transformed = preprocess_reader_fragment_nodes(raw_html, base_url);
    let mut out = String::with_capacity(raw_html.len().clamp(256, 4096));
    serialize_nodes(&transformed, &mut out);
    out
}

/// Runs semantic HTML rewriting, optional readability extraction, thumbnail discovery, and
/// fallback summary extraction directly on an already-parsed `html5ever` DOM tree — eliminating
/// intermediate `ammonia` / `quick_xml` round-trips.
#[must_use]
pub(super) fn preprocess_parsed_dom(
    mut root: Vec<DomNode>,
    css_rules: &HashMap<String, TypographicFlags>,
    base_url: Option<&Url>,
    options: PreprocessDomOptions,
) -> PreprocessedHtml {
    strip_clean_content_tags(&mut root);
    if options.extract_article {
        strip_page_boilerplate(&mut root, false);
    }
    rewrite_video_embeds(&mut root, base_url);
    if options.extract_article {
        root = select_primary_article_container(root);
    }
    pre_prose::reflow_prose_pre_nodes(&mut root);
    let first_thumbnail =
        options.find_first_image.then(|| find_first_thumbnail_in_dom(&root, base_url)).flatten();
    let config = TransformConfig { css_rules, preserve_img_class: options.preserve_img_class };
    let mut transformed = Vec::with_capacity(root.len());
    for node in root {
        transform_node(
            node,
            config,
            TypographicFlags::default(),
            AncestorContext::default(),
            None,
            &mut transformed,
        );
    }
    let (first_paragraph, plain_text_fallback) = if options.extract_summary_fallbacks {
        let first_p = extract_first_paragraph_from_nodes(&transformed);
        let fallback = if first_p.is_none() {
            let excerpt = extract_plain_text_excerpt(&transformed, MAX_SUMMARY_CHARS);
            (!excerpt.is_empty()).then_some(excerpt)
        } else {
            None
        };
        (first_p, fallback)
    } else {
        (None, None)
    };
    let mut out = String::with_capacity(256);
    serialize_nodes(&transformed, &mut out);
    PreprocessedHtml { html: out, first_thumbnail, first_paragraph, plain_text_fallback }
}

fn strip_clean_content_tags(nodes: &mut Vec<DomNode>) {
    nodes.retain_mut(|node| {
        let DomNode::Element(el) = node else {
            return true;
        };
        let tag = el.tag.as_str();
        if (tag != "iframe" && PROSE_CLEAN_CONTENT_TAGS.contains(&tag))
            || matches!(tag, "annotation" | "annotation-xml")
        {
            return false;
        }
        strip_clean_content_tags(&mut el.children);
        true
    });
}

fn find_first_thumbnail_in_dom(nodes: &[DomNode], base_url: Option<&Url>) -> Option<String> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "math" {
            continue;
        }
        if el.tag == "img" {
            if let Some(url) = resolve_thumbnail_from_img_attrs(
                el.attr("src"),
                el.attr("width"),
                el.attr("height"),
                el.attr("class"),
                el.attr("alt"),
                base_url,
            ) {
                return Some(url);
            }
            continue;
        }
        if let Some(url) = find_first_thumbnail_in_dom(&el.children, base_url) {
            return Some(url);
        }
    }
    None
}

struct RecognizedVideoEmbed {
    watch_url: String,
    poster_url: Option<String>,
    provider_label: &'static str,
    title: Option<String>,
}

fn rewrite_video_embeds(nodes: &mut Vec<DomNode>, base_url: Option<&Url>) {
    nodes.retain_mut(|node| {
        let DomNode::Element(el) = node else {
            return true;
        };
        if matches!(el.tag.as_str(), "iframe" | "lite-youtube" | "lite-vimeo") {
            if let Some(embed) = recognize_video_embed(el, base_url) {
                *el = build_video_embed_figure(embed);
                return true;
            }
            return false;
        }
        rewrite_video_embeds(&mut el.children, base_url);
        true
    });
}

fn recognize_video_embed(el: &DomElement, base_url: Option<&Url>) -> Option<RecognizedVideoEmbed> {
    match el.tag.as_str() {
        "lite-youtube" => recognize_lite_youtube(el, base_url),
        "lite-vimeo" => recognize_lite_vimeo(el, base_url),
        "iframe" => recognize_video_iframe(el, base_url),
        _ => None,
    }
}

fn recognize_lite_youtube(el: &DomElement, base_url: Option<&Url>) -> Option<RecognizedVideoEmbed> {
    let video_id = el.attr("videoid").map(str::trim)?;
    if !is_valid_youtube_video_id(video_id) || video_id.eq_ignore_ascii_case("videoseries") {
        return None;
    }
    let poster_url = el
        .attr("poster")
        .and_then(|raw| resolve_and_validate_thumbnail_url(raw, base_url))
        .or_else(|| Some(format!("https://i.ytimg.com/vi/{video_id}/hqdefault.jpg")));
    let title = extract_clean_video_embed_title(el);
    Some(RecognizedVideoEmbed {
        watch_url: format!("https://www.youtube.com/watch?v={video_id}"),
        poster_url,
        provider_label: "YouTube",
        title,
    })
}

fn recognize_lite_vimeo(el: &DomElement, base_url: Option<&Url>) -> Option<RecognizedVideoEmbed> {
    let video_id = el.attr("videoid").map(str::trim)?;
    if !is_valid_vimeo_video_id(video_id) {
        return None;
    }
    let poster_url =
        el.attr("poster").and_then(|raw| resolve_and_validate_thumbnail_url(raw, base_url));
    let title = extract_clean_video_embed_title(el);
    Some(RecognizedVideoEmbed {
        watch_url: format!("https://vimeo.com/{video_id}"),
        poster_url,
        provider_label: "Vimeo",
        title,
    })
}

fn recognize_video_iframe(el: &DomElement, base_url: Option<&Url>) -> Option<RecognizedVideoEmbed> {
    let title = extract_clean_video_embed_title(el);
    for attr in ["src", "data-src", "data-lazy-src"] {
        let Some(raw_src) = el
            .attr(attr)
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("about:blank"))
        else {
            continue;
        };
        if let Some(embed) = recognize_video_iframe_url(raw_src, base_url, title.clone()) {
            return Some(embed);
        }
    }
    None
}

fn recognize_video_iframe_url(
    raw_src: &str,
    base_url: Option<&Url>,
    title: Option<String>,
) -> Option<RecognizedVideoEmbed> {
    let parsed = parse_embed_iframe_url(raw_src, base_url)?;

    if is_youtube_any_host(parsed.host_str()) {
        let mut segments = parsed.path_segments()?;
        let prefix = segments.next()?;
        let candidate = segments.next()?;
        if (prefix.eq_ignore_ascii_case("embed")
            || prefix.eq_ignore_ascii_case("v")
            || prefix.eq_ignore_ascii_case("shorts"))
            && is_valid_youtube_video_id(candidate)
            && !candidate.eq_ignore_ascii_case("videoseries")
        {
            return Some(RecognizedVideoEmbed {
                watch_url: format!("https://www.youtube.com/watch?v={candidate}"),
                poster_url: Some(format!("https://i.ytimg.com/vi/{candidate}/hqdefault.jpg")),
                provider_label: "YouTube",
                title,
            });
        }
    } else if parsed
        .host_str()
        .is_some_and(|h| h.trim_end_matches('.').eq_ignore_ascii_case("player.vimeo.com"))
    {
        let mut segments = parsed.path_segments()?;
        let prefix = segments.next()?;
        let candidate = segments.next()?;
        if prefix.eq_ignore_ascii_case("video") && is_valid_vimeo_video_id(candidate) {
            return Some(RecognizedVideoEmbed {
                watch_url: format!("https://vimeo.com/{candidate}"),
                poster_url: None,
                provider_label: "Vimeo",
                title,
            });
        }
    }

    None
}

fn parse_embed_iframe_url(raw_src: &str, base_url: Option<&Url>) -> Option<Url> {
    let parsed = if raw_src.starts_with("//") {
        Url::parse(&format!("https:{raw_src}")).ok()?
    } else {
        resolve_url_against_base(raw_src, base_url)?
    };
    matches!(parsed.scheme(), "http" | "https").then_some(parsed)
}

fn is_valid_vimeo_video_id(candidate: &str) -> bool {
    (1..=16).contains(&candidate.len()) && candidate.bytes().all(|b| b.is_ascii_digit())
}

fn extract_clean_video_embed_title(el: &DomElement) -> Option<String> {
    for attr in ["title", "playlabel", "data-title"] {
        let Some(raw) = el.attr(attr) else {
            continue;
        };
        let collapsed = collapse_whitespace(raw);
        if collapsed.is_empty() {
            continue;
        }
        let lower = collapsed.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "play"
                | "play video"
                | "video"
                | "video player"
                | "embedded video"
                | "youtube video player"
                | "vimeo video player"
        ) {
            continue;
        }
        let truncated: String = collapsed.chars().take(160).collect();
        return Some(truncated);
    }
    None
}

fn build_video_embed_figure(embed: RecognizedVideoEmbed) -> DomElement {
    let default_action = format!("Watch on {}", embed.provider_label);
    let caption_text = embed
        .title
        .as_ref()
        .map_or_else(|| default_action.clone(), |title| format!("{title} · {default_action}"));
    let alt_text = embed.title.unwrap_or(default_action);

    let mut figure_children = Vec::new();
    if let Some(poster_url) = embed.poster_url {
        figure_children.push(DomNode::Element(DomElement {
            tag: "a".to_owned(),
            attrs: vec![("href".to_owned(), embed.watch_url.clone())],
            children: vec![DomNode::Element(DomElement {
                tag: "img".to_owned(),
                attrs: vec![("src".to_owned(), poster_url), ("alt".to_owned(), alt_text)],
                children: Vec::new(),
            })],
        }));
    }
    figure_children.push(DomNode::Element(DomElement {
        tag: "figcaption".to_owned(),
        attrs: Vec::new(),
        children: vec![DomNode::Element(DomElement {
            tag: "a".to_owned(),
            attrs: vec![("href".to_owned(), embed.watch_url)],
            children: vec![DomNode::Text(caption_text)],
        })],
    }));

    DomElement {
        tag: "figure".to_owned(),
        attrs: vec![("class".to_owned(), "video-embed".to_owned())],
        children: figure_children,
    }
}

fn nodes_content_score(nodes: &[DomNode]) -> usize {
    nodes.iter().fold(0usize, |acc, node| match node {
        DomNode::Text(t) | DomNode::TrustedRawHtml(t) => {
            acc.saturating_add(t.split_whitespace().map(str::len).sum::<usize>())
        }
        DomNode::Element(el) => acc.saturating_add(element_content_score(el)),
    })
}

fn select_primary_article_container(nodes: Vec<DomNode>) -> Vec<DomNode> {
    // 1. Prefer explicit article-body containers (e.g. WordPress `.entry-content`, `.wp-block-post-content`).
    if let Some(best) = find_best_container(&nodes, is_explicit_article_body) {
        return best.children;
    }
    // 2. Otherwise prefer the richest `<article>` (already excluding comments/sidebar).
    if let Some(best) = find_best_container(&nodes, |el| el.tag == "article") {
        return best.children;
    }
    // 3. Otherwise `<main>` or `[role="main"]`.
    if let Some(best) = find_best_container(&nodes, |el| {
        el.tag == "main" || el.attr("role").is_some_and(|r| r.eq_ignore_ascii_case("main"))
    }) {
        return best.children;
    }
    // 4 & 5. Semantic single-post (`.post`, `.hentry`, ...) and generic content wrappers
    // (`#content-container`, `#main-content`, ...), restricted to block containers and guarded so
    // tiny stray promo cards cannot discard the actual article body.
    let root_score = nodes_content_score(&nodes);
    let generic_wrapper = find_best_container(&nodes, is_generic_content_container)
        .filter(|el| element_content_score(el).saturating_mul(5) >= root_score);
    let semantic_post = find_best_container(&nodes, is_semantic_post_container);

    if let Some(wrapper) = generic_wrapper {
        let wrapper_score = element_content_score(&wrapper);
        if let Some(inner_post) = find_best_container(&wrapper.children, is_semantic_post_container)
            && element_content_score(&inner_post).saturating_mul(3) >= wrapper_score
        {
            return inner_post.children;
        }
        if let Some(post) = semantic_post
            && element_content_score(&post).saturating_mul(2) >= wrapper_score
        {
            return post.children;
        }
        if wrapper_score.saturating_mul(3) >= root_score {
            return wrapper.children;
        }
    } else if let Some(post) = semantic_post
        && element_content_score(&post).saturating_mul(5) >= root_score
    {
        return post.children;
    }
    nodes
}

fn strip_page_boilerplate(nodes: &mut Vec<DomNode>, inside_blockquote: bool) {
    nodes.retain_mut(|node| {
        let DomNode::Element(el) = node else {
            return true;
        };
        if is_page_boilerplate_element(el, inside_blockquote) {
            return false;
        }
        let next_in_quote = inside_blockquote || el.tag == "blockquote";
        strip_page_boilerplate(&mut el.children, next_in_quote);
        true
    });
}

fn is_page_boilerplate_element(el: &DomElement, inside_blockquote: bool) -> bool {
    if matches!(el.tag.as_str(), "nav" | "aside" | "form" | "dialog") {
        return true;
    }
    if !inside_blockquote && matches!(el.tag.as_str(), "header" | "footer") {
        let role = el.attr("role").unwrap_or("");
        let has_article_header_class = el.attr("class").is_some_and(|c| {
            let l = c.to_ascii_lowercase();
            l.contains("entry-header") || l.contains("post-header") || l.contains("article-header")
        });
        if role.eq_ignore_ascii_case("banner")
            || role.eq_ignore_ascii_case("contentinfo")
            || !has_article_header_class
        {
            return true;
        }
    }
    if el.attr("aria-modal").is_some_and(|v| v.trim().eq_ignore_ascii_case("true")) {
        return true;
    }
    if let Some(role) = el.attr("role")
        && matches!(
            role.to_ascii_lowercase().as_str(),
            "navigation"
                | "banner"
                | "contentinfo"
                | "complementary"
                | "search"
                | "dialog"
                | "alertdialog"
        )
    {
        return true;
    }
    if el.attr("id").is_some_and(is_boilerplate_id) {
        return true;
    }
    el.attr("class").is_some_and(|cls| cls.split_whitespace().any(is_boilerplate_class))
}

fn is_boilerplate_id(id: &str) -> bool {
    matches!(
        id.to_ascii_lowercase().as_str(),
        "comments"
            | "comment-section"
            | "comments-section"
            | "comments-area"
            | "comment-list"
            | "comment-form"
            | "respond"
            | "disqus_thread"
            | "utterances"
            | "giscus"
            | "commento"
            | "isso-thread"
            | "sidebar"
            | "footer"
            | "header"
            | "site-header"
            | "site-footer"
            | "site-navigation"
            | "site-nav"
            | "main-nav"
            | "primary-nav"
            | "logo-container"
            | "menu-container"
            | "cookie-banner"
            | "cookie-notice"
            | "video-lightbox"
            | "likes-other-gravatars"
    )
}

fn is_boilerplate_class(raw_tok: &str) -> bool {
    matches!(
        raw_tok.to_ascii_lowercase().as_str(),
        "comments"
            | "comments-area"
            | "comment-section"
            | "comments-section"
            | "comment-list"
            | "comment-respond"
            | "comment-form"
            | "comments-wrapper"
            | "comment-thread"
            | "post-comments"
            | "article-comments"
            | "entry-comments"
            | "disqus-thread"
            | "thread-end-disclaimer"
            | "wp-block-comments"
            | "wp-block-latest-comments"
            | "wp-block-post-comments-form"
            | "modal"
            | "modal-dialog"
            | "modal-backdrop"
            | "post-actions"
            | "entry-actions"
            | "article-actions"
            | "post-tabs"
            | "post-meta"
            | "entry-meta"
            | "sharedaddy"
            | "sd-sharing"
            | "jetpack-likes-widget-wrapper"
            | "jp-relatedposts"
            | "jp-relatedposts-i2"
            | "pp-read-next"
            | "related-posts"
            | "related-articles"
            | "more-stories"
            | "share-menu"
            | "share-dropdown"
            | "share-buttons"
            | "share-links"
            | "social-share"
            | "social-links"
            | "site-header"
            | "site-footer"
            | "logo-grid"
            | "sidebar"
            | "widget-area"
            | "breadcrumb"
            | "breadcrumbs"
            | "cookie-banner"
            | "cookie-notice"
            | "cookie-consent"
            | "newsletter-signup"
            | "subscribe-box"
            | "ltx_page_logo"
            | "ltx_page_header"
            | "ltx_page_footer"
            | "ltx_pagination"
            | "ar5iv-footer"
    )
}

fn is_explicit_article_body(el: &DomElement) -> bool {
    if el.attr("itemprop").is_some_and(|p| p.eq_ignore_ascii_case("articlebody")) {
        return true;
    }
    let Some(cls) = el.attr("class") else {
        return false;
    };
    cls.split_whitespace().any(|tok| {
        matches!(
            tok.to_ascii_lowercase().as_str(),
            "entry-content"
                | "post-content"
                | "wp-block-post-content"
                | "article-content"
                | "article-body"
                | "post-body"
                | "story-body"
                | "markdown-body"
                | "post-full-content"
                | "gh-content"
                | "available-content"
        )
    })
}

fn is_container_tag(tag: &str) -> bool {
    matches!(tag, "div" | "section" | "article" | "main")
}

fn is_semantic_post_container(el: &DomElement) -> bool {
    if !is_container_tag(&el.tag) {
        return false;
    }
    let Some(cls) = el.attr("class") else {
        return false;
    };
    cls.split_whitespace().any(|tok| {
        matches!(
            tok.to_ascii_lowercase().as_str(),
            "post" | "hentry" | "blog-post" | "single-post" | "post-entry" | "article" | "story"
        )
    })
}

fn is_generic_content_container(el: &DomElement) -> bool {
    if !is_container_tag(&el.tag) {
        return false;
    }
    if let Some(id) = el.attr("id")
        && matches!(
            id.to_ascii_lowercase().as_str(),
            "content" | "main-content" | "content-container" | "main" | "article" | "post"
        )
    {
        return true;
    }
    let Some(cls) = el.attr("class") else {
        return false;
    };
    cls.split_whitespace().any(|tok| {
        matches!(tok.to_ascii_lowercase().as_str(), "main-content" | "content-container")
    })
}

fn find_best_container<F: Fn(&DomElement) -> bool + Copy>(
    nodes: &[DomNode],
    predicate: F,
) -> Option<DomElement> {
    let mut best: Option<(usize, DomElement)> = None;
    collect_best_container(nodes, predicate, &mut best);
    best.map(|(_, el)| el)
}

fn collect_best_container<F: Fn(&DomElement) -> bool + Copy>(
    nodes: &[DomNode],
    predicate: F,
    best: &mut Option<(usize, DomElement)>,
) {
    for node in nodes {
        if let DomNode::Element(el) = node {
            if predicate(el) {
                let score = element_content_score(el);
                if score > 0 && best.as_ref().is_none_or(|(best_score, _)| score > *best_score) {
                    *best = Some((score, el.clone()));
                }
            }
            collect_best_container(&el.children, predicate, best);
        }
    }
}

fn resolve_element_flags(
    el: &DomElement,
    css_rules: &HashMap<String, TypographicFlags>,
) -> TypographicFlags {
    let mut flags = TypographicFlags::default();
    if el.has_attr("hidden") {
        flags.hidden = Some(true);
    }
    if let Some(class_attr) = el.attr("class") {
        for raw_tok in class_attr.split_whitespace() {
            let tok = raw_tok.to_ascii_lowercase();
            if let Some(css_flags) = css_rules.get(&tok) {
                flags.merge_over(*css_flags);
            }
        }
        flags.merge_over(builtin_class_flags(class_attr));
    }
    if let Some(style_attr) = el.attr("style") {
        flags.merge_over(parse_css_declarations(style_attr));
    }
    flags
}

fn normalize_pre_code_children(children: &mut [DomNode], pre_lang: Option<&str>) {
    for child in children {
        let DomNode::Element(code_el) = child else {
            continue;
        };
        if code_el.tag != "code" {
            continue;
        }
        let resolved_lang =
            extract_language_hint_from_element(code_el).or_else(|| pre_lang.map(str::to_owned));
        code_el.remove_attrs(&[
            "class",
            "style",
            "hidden",
            "role",
            "itemprop",
            "aria-modal",
            "data-lang",
            "data-language",
        ]);
        if let Some(lang) = resolved_lang {
            code_el.attrs.push(("class".to_owned(), format!("language-{lang}")));
        }
    }
}

fn preserved_class_for_element(
    el: &DomElement,
    own_code_lang: Option<&str>,
    preserve_img_class: bool,
) -> Option<String> {
    match el.tag.as_str() {
        "figure" => el.attr("class").and_then(|c| {
            if c.split_whitespace().any(|t| t.eq_ignore_ascii_case("video-embed")) {
                Some("video-embed".to_owned())
            } else if c.split_whitespace().any(|t| t.eq_ignore_ascii_case("paper-equation")) {
                Some("paper-equation".to_owned())
            } else {
                None
            }
        }),
        "span"
            if el.attr("class").is_some_and(|c| {
                c.split_whitespace().any(|t| t.eq_ignore_ascii_case("paper-eqno"))
            }) =>
        {
            Some("paper-eqno".to_owned())
        }
        "code" => own_code_lang.map(|lang| format!("language-{lang}")),
        "img" if preserve_img_class => {
            el.attr("class").map(str::trim).filter(|c| !c.is_empty()).map(str::to_owned)
        }
        _ => None,
    }
}

fn transform_node(
    node: DomNode,
    config: TransformConfig<'_>,
    inherited: TypographicFlags,
    ctx: AncestorContext,
    inherited_code_lang: Option<&str>,
    out: &mut Vec<DomNode>,
) {
    let DomNode::Element(mut el) = node else {
        out.push(node);
        return;
    };

    let own = resolve_element_flags(&el, config.css_rules);
    if own.hidden == Some(true) {
        return;
    }

    // Preserve presentation MathML subtrees untouched; `ammonia` sanitizes tags & attributes downstream.
    if el.tag == "math" {
        el.remove_attrs(&["class", "style", "hidden", "role", "itemprop", "aria-modal"]);
        out.push(DomNode::Element(el));
        return;
    }

    let own_code_lang = match el.tag.as_str() {
        "pre" | "code" => extract_language_hint_from_element(&el),
        "div" | "figure" | "section" => extract_language_hint_from_element(&el)
            .filter(|lang| is_supported_highlight_language(lang)),
        _ => None,
    };

    let mut effective = inherited;
    effective.merge_over(own);

    let preserved_class =
        preserved_class_for_element(&el, own_code_lang.as_deref(), config.preserve_img_class);

    el.remove_attrs(&[
        "class",
        "style",
        "hidden",
        "role",
        "itemprop",
        "aria-modal",
        "data-lang",
        "data-language",
    ]);
    if let Some(cls) = preserved_class {
        el.attrs.push(("class".to_owned(), cls));
    }

    if is_void_tag(&el.tag) {
        out.push(DomNode::Element(el));
        return;
    }

    let next_ctx = ctx.for_tag(&el.tag);
    if next_ctx.in_pre {
        if el.tag == "pre" {
            let effective_pre_lang = own_code_lang.as_deref().or(inherited_code_lang);
            normalize_pre_code_children(&mut el.children, effective_pre_lang);
        }
        out.push(DomNode::Element(el));
        return;
    }

    let next_code_lang = if matches!(el.tag.as_str(), "div" | "figure" | "section") {
        own_code_lang.as_deref().or(inherited_code_lang)
    } else {
        None
    };

    let has_block_child = has_block_descendant(&el);

    if has_block_child {
        // Container block (e.g. `<div class="byline"><p>...</p></div>`): propagate style flags
        // down to leaf blocks rather than emitting invalid `<em><p>...</p></em>`.
        let mut new_children = Vec::with_capacity(el.children.len());
        for child in el.children {
            transform_node(child, config, effective, next_ctx, next_code_lang, &mut new_children);
        }
        el.children = new_children;
        out.push(DomNode::Element(el));
        return;
    }

    // Leaf block (e.g. `<p class="author-line">...`) or inline element (`<span style="...">`):
    // recurse into children first with cleared inherited flags, then wrap our own inline content.
    let child_ctx = context_with_flags(next_ctx, effective, &el.tag);
    let mut new_children = Vec::with_capacity(el.children.len());
    for child in el.children {
        transform_node(
            child,
            config,
            TypographicFlags::default(),
            child_ctx,
            next_code_lang,
            &mut new_children,
        );
    }
    el.children = new_children;

    if has_visible_text(&el) {
        el.children = wrap_inline_children(el.children, effective, next_ctx, &el.tag);
    }

    // Unwrap bare `<span>` without `id` if its styles were lifted into semantic child elements.
    if el.tag == "span" && el.attrs.is_empty() && !effective.is_empty() {
        out.extend(el.children);
    } else {
        out.push(DomNode::Element(el));
    }
}

fn context_with_flags(
    mut ctx: AncestorContext,
    flags: TypographicFlags,
    tag: &str,
) -> AncestorContext {
    if flags.italic == Some(true) {
        ctx.in_em = true;
    }
    if flags.bold == Some(true) {
        ctx.in_strong = true;
    }
    if flags.underline == Some(true) && tag != "a" {
        ctx.in_u = true;
    }
    if flags.strikethrough == Some(true) {
        ctx.in_s = true;
    }
    if flags.monospace == Some(true) {
        ctx.in_code = true;
    }
    if flags.superscript == Some(true) {
        ctx.in_sup = true;
    }
    if flags.subscript == Some(true) {
        ctx.in_sub = true;
    }
    if flags.small == Some(true) {
        ctx.in_small = true;
    }
    ctx
}

fn sole_meaningful_child_tag(children: &[DomNode]) -> Option<&str> {
    let mut found: Option<&str> = None;
    for child in children {
        match child {
            DomNode::Text(t) if !has_non_ws_text(t) => {}
            DomNode::Text(_) | DomNode::TrustedRawHtml(_) => return None,
            DomNode::Element(el) => {
                if found.is_some() {
                    return None;
                }
                found = Some(el.tag.as_str());
            }
        }
    }
    found
}

fn wrap_in_tag(tag: &str, children: Vec<DomNode>) -> Vec<DomNode> {
    vec![DomNode::Element(DomElement { tag: tag.to_owned(), attrs: Vec::new(), children })]
}

fn wrap_inline_children(
    mut children: Vec<DomNode>,
    flags: TypographicFlags,
    ctx: AncestorContext,
    host_tag: &str,
) -> Vec<DomNode> {
    if flags.monospace == Some(true)
        && !ctx.in_code
        && sole_meaningful_child_tag(&children) != Some("code")
    {
        children = wrap_in_tag("code", children);
    }
    if flags.italic == Some(true)
        && !ctx.in_em
        && !matches!(sole_meaningful_child_tag(&children), Some("em" | "i" | "cite" | "dfn"))
    {
        children = wrap_in_tag("em", children);
    }
    if flags.bold == Some(true)
        && !ctx.in_strong
        && !matches!(sole_meaningful_child_tag(&children), Some("strong" | "b"))
    {
        children = wrap_in_tag("strong", children);
    }
    if flags.underline == Some(true)
        && host_tag != "a"
        && !ctx.in_u
        && !matches!(sole_meaningful_child_tag(&children), Some("u" | "ins"))
    {
        children = wrap_in_tag("u", children);
    }
    if flags.strikethrough == Some(true)
        && !ctx.in_s
        && !matches!(sole_meaningful_child_tag(&children), Some("s" | "del" | "strike"))
    {
        children = wrap_in_tag("s", children);
    }
    if flags.superscript == Some(true)
        && !ctx.in_sup
        && sole_meaningful_child_tag(&children) != Some("sup")
    {
        children = wrap_in_tag("sup", children);
    } else if flags.subscript == Some(true)
        && !ctx.in_sub
        && sole_meaningful_child_tag(&children) != Some("sub")
    {
        children = wrap_in_tag("sub", children);
    }
    if flags.small == Some(true)
        && !ctx.in_small
        && sole_meaningful_child_tag(&children) != Some("small")
    {
        children = wrap_in_tag("small", children);
    }
    children
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_stylesheet_extracts_author_line_italic_and_ignores_media_hidden() {
        let html = r"
        <html><head><style>
            .author-line {
                color: #26430a;
                font-style: italic;
                font-size: 1.25rem;
            }
            .custom-bold { font-weight: 700; }
            .hidden-banner { display: none; }
            @media (max-width: 899px) { .pp-sidenotes { display: none; } }
            .wp-block-navigation .nav-only { font-style: italic; }
        </style></head><body></body></html>
        ";
        let rules = parse_stylesheet_typographic_rules(html);
        assert_eq!(rules.get("author-line").and_then(|f| f.italic), Some(true));
        assert_eq!(rules.get("custom-bold").and_then(|f| f.bold), Some(true));
        assert_eq!(rules.get("hidden-banner").and_then(|f| f.hidden), Some(true));
        assert_eq!(rules.get("pp-sidenotes").and_then(|f| f.hidden), None);
        assert!(!rules.contains_key("nav-only"));
    }

    #[test]
    fn test_preprocess_lifts_author_line_inline_styles_and_respects_normal_override() {
        let html = r#"
            <p class="author-line wp-block-paragraph"><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a>, Emeritus from IMJ</p>
            <p class="pp-series-note" style="font-size:0.8em;font-style:normal"><strong>SERIES</strong> · Note</p>
            <p>Text with <span style="font-style: italic; font-weight: 700;">both</span> and <span style="text-decoration: line-through;">removed</span> and <span style="display:none">secret</span>.</p>
        "#;
        let out = preprocess_semantic_html(html, &HashMap::new(), false);
        assert!(out.contains("<p><em><a href=\"https://www.jm-kantor.fr/\">Jean-Michel Kantor</a>, Emeritus from IMJ</em></p>"));
        assert!(out.contains("<p><small><strong>SERIES</strong> · Note</small></p>"));
        assert!(out.contains("<strong><em>both</em></strong>"));
        assert!(out.contains("<s>removed</s>"));
        assert!(!out.contains("secret"));
    }

    #[test]
    fn test_parse_stylesheet_caps_deeply_nested_media_without_stack_overflow() {
        let nesting = 20_000usize;
        let mut css = String::with_capacity(nesting * 8 + 128);
        for _ in 0..nesting {
            css.push_str("@media{");
        }
        css.push_str(".too-deep { font-style: italic; }");
        for _ in 0..nesting {
            css.push('}');
        }
        css.push_str("/* trailing comment */ .after-deep { font-weight: 700; }");
        let html = format!("<html><head><style>{css}</style></head><body></body></html>");

        let started = std::time::Instant::now();
        let rules = parse_stylesheet_typographic_rules(&html);
        assert!(
            started.elapsed() < std::time::Duration::from_secs(2),
            "deeply nested @media CSS parsing took {:?}",
            started.elapsed()
        );
        assert!(!rules.contains_key("too-deep"));
        assert_eq!(rules.get("after-deep").and_then(|f| f.bold), Some(true));
    }

    #[test]
    fn test_rewrite_video_embeds_handles_many_sibling_untrusted_iframes_linearly() {
        let count = 10_000usize;
        let mut html = String::with_capacity(count * 40 + 128);
        for _ in 0..count {
            html.push_str(r#"<iframe src="https://evil.example/ad"></iframe>"#);
        }
        html.push_str(r#"<iframe src="https://www.youtube.com/embed/dQw4w9WgXcQ"></iframe>"#);

        let started = std::time::Instant::now();
        let out = preprocess_semantic_html(&html, &HashMap::new(), false);
        assert!(
            started.elapsed() < std::time::Duration::from_secs(3),
            "rewriting {count} sibling iframes took {:?}",
            started.elapsed()
        );
        assert!(!out.contains("<iframe"));
        assert!(!out.contains("evil.example"));
        assert!(out.contains(r#"<figure class="video-embed">"#));
        assert!(out.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
    }

    #[test]
    fn test_preserved_classes_match_ascii_case_insensitively() {
        let html = concat!(
            r#"<figure class="VIDEO-EMBED extra"><img src="https://example.org/p.jpg" alt="p"></figure>"#,
            r#"<figure class="PAPER-EQUATION"><math><mi>x</mi></math><span class="PAPER-EQNO">(1)</span></figure>"#,
        );
        let out = preprocess_semantic_html(html, &HashMap::new(), false);
        assert!(out.contains(r#"<figure class="video-embed">"#), "got: {out}");
        assert!(out.contains(r#"<figure class="paper-equation">"#), "got: {out}");
        assert!(out.contains(r#"<span class="paper-eqno">(1)</span>"#), "got: {out}");
        assert!(!out.contains("extra"), "unlisted class leaked: {out}");
    }
}
