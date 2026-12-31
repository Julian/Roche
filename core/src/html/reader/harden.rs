use std::collections::{HashMap, HashSet};

use url::Url;

use super::{
    FOOTNOTE_BACKARROW_TEXT, PROSE_ID_PREFIX, extract_same_page_fragment, heading_tag_for_level,
    is_footnote_backarrow_emoji, is_inline_emoji_img, is_latex_img_src,
    normalize_title_for_comparison, parse_heading_level, reciprocal_footnote_candidates,
    strip_leading_variation_selectors,
};
use crate::{
    html::{
        HtmlSanitizer,
        code_lang::{extract_language_hint_from_class, normalize_code_class_attr},
        dom::{DomElement, DomNode, extract_plain_text_excerpt, has_non_ws_text, serialize_nodes},
        policy::{normalize_prose_id, parse_non_negative_html_pixel_dimension},
        semantic::preprocess_semantic_fragment_nodes,
    },
    math::render_latex_expr_to_mathml,
    media_urls::is_tracking_image_url,
    url_guard::{resolve_url_against_base, sanitize_public_http_href, validate_public_url},
};

fn is_tracking_pixel_img(src: &str, width: Option<&str>, height: Option<&str>) -> bool {
    let is_tiny =
        |raw: &str| parse_non_negative_html_pixel_dimension(raw).is_some_and(|px| px <= 4);
    width.is_some_and(is_tiny) || height.is_some_and(is_tiny) || is_tracking_image_url(src)
}

const MAX_LEADING_H1_DEPTH: usize = 32;

#[derive(Clone, Copy, PartialEq, Eq)]
enum LeadingH1Search {
    /// Subtree contained no visible content yet; continue scanning subsequent siblings.
    Empty,
    /// Found and removed a leading `<h1>` matching the article title.
    Removed,
    /// Encountered visible content before any matching `<h1>`; stop scanning.
    Blocked,
}

fn is_whitespace_only_children(children: &[DomNode]) -> bool {
    children.iter().all(|c| matches!(c, DomNode::Text(t) if !has_non_ws_text(t)))
}

fn is_ignorable_leading_nodes(nodes: &[DomNode], depth: usize) -> bool {
    if depth >= MAX_LEADING_H1_DEPTH {
        return false;
    }
    nodes.iter().all(|node| match node {
        DomNode::Text(t) => !has_non_ws_text(t),
        DomNode::TrustedRawHtml(raw) => !has_non_ws_text(raw),
        DomNode::Element(el) => match el.tag.as_str() {
            "br" => true,
            "img" => is_tracking_pixel_img(
                el.attr("src").unwrap_or(""),
                el.attr("width"),
                el.attr("height"),
            ),
            "span" | "p" | "div" | "section" | "header" | "hgroup" | "article" | "main" => {
                is_ignorable_leading_nodes(&el.children, depth + 1)
            }
            _ => false,
        },
    })
}

fn strip_duplicate_leading_h1(nodes: &mut Vec<DomNode>, article_title: Option<&str>) {
    let Some(title) = article_title.map(str::trim).filter(|t| !t.is_empty()) else {
        return;
    };
    let expected = normalize_title_for_comparison(title);
    if expected.is_empty() {
        return;
    }
    let _ = strip_duplicate_leading_h1_in_nodes(nodes, &expected, 0);
}

fn strip_duplicate_leading_h1_in_nodes(
    nodes: &mut Vec<DomNode>,
    expected_title: &str,
    depth: usize,
) -> LeadingH1Search {
    if depth >= MAX_LEADING_H1_DEPTH {
        return LeadingH1Search::Blocked;
    }
    for idx in 0..nodes.len() {
        match &mut nodes[idx] {
            DomNode::Text(t) if !has_non_ws_text(t) => {}
            DomNode::TrustedRawHtml(raw) if !has_non_ws_text(raw) => {}
            DomNode::Element(el) if el.tag == "br" => {}
            DomNode::Element(el)
                if el.tag == "img"
                    && is_tracking_pixel_img(
                        el.attr("src").unwrap_or(""),
                        el.attr("width"),
                        el.attr("height"),
                    ) => {}
            DomNode::Element(el) if el.tag == "h1" => {
                let heading_text = extract_plain_text_excerpt(&el.children, 512);
                let normalized = normalize_title_for_comparison(&heading_text);
                if normalized.is_empty() {
                    continue;
                }
                if normalized == expected_title {
                    nodes.remove(idx);
                    return LeadingH1Search::Removed;
                }
                return LeadingH1Search::Blocked;
            }
            DomNode::Element(el)
                if el.tag == "p" && is_ignorable_leading_nodes(&el.children, depth + 1) => {}
            DomNode::Element(el)
                if matches!(
                    el.tag.as_str(),
                    "div" | "section" | "header" | "hgroup" | "article" | "main" | "span"
                ) =>
            {
                match strip_duplicate_leading_h1_in_nodes(
                    &mut el.children,
                    expected_title,
                    depth + 1,
                ) {
                    LeadingH1Search::Empty => {}
                    LeadingH1Search::Removed => {
                        if !el.has_attr("id") && is_whitespace_only_children(&el.children) {
                            nodes.remove(idx);
                        }
                        return LeadingH1Search::Removed;
                    }
                    LeadingH1Search::Blocked => return LeadingH1Search::Blocked,
                }
            }
            DomNode::Text(_) | DomNode::TrustedRawHtml(_) | DomNode::Element(_) => {
                return LeadingH1Search::Blocked;
            }
        }
    }
    LeadingH1Search::Empty
}

#[derive(Default)]
struct DomAnalysis {
    min_heading_level: Option<u8>,
    known_ids: HashSet<String>,
    referenced_frags: HashSet<String>,
}

fn analyze_reader_dom(nodes: &[DomNode], article_url: Option<&Url>, out: &mut DomAnalysis) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if let Some(lvl) = parse_heading_level(&el.tag)
            && !extract_plain_text_excerpt(&el.children, 64).is_empty()
        {
            out.min_heading_level = Some(out.min_heading_level.map_or(lvl, |cur| cur.min(lvl)));
        }
        if let Some(id) = el.attr("id").map(str::trim).filter(|s| !s.is_empty()) {
            out.known_ids.insert(id.to_owned());
        }
        if el.tag == "a"
            && let Some(href) = el.attr("href")
            && let Some(frag) = extract_same_page_fragment(href, article_url)
        {
            let frag_str = frag.as_ref();
            let norm = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
            if !norm.is_empty() {
                out.referenced_frags.insert(norm.to_owned());
            }
        }
        analyze_reader_dom(&el.children, article_url, out);
    }
}

fn synthesize_paired_footnote_ids(
    referenced_frags: &HashSet<String>,
    known_ids: &mut HashSet<String>,
) -> HashMap<String, String> {
    let mut synthetic_by_href_frag = HashMap::new();
    for frag in referenced_frags {
        for recip in reciprocal_footnote_candidates(frag) {
            let prose_recip = format!("{PROSE_ID_PREFIX}{recip}");
            if referenced_frags.contains(&recip)
                && !known_ids.contains(&recip)
                && !known_ids.contains(&prose_recip)
            {
                known_ids.insert(prose_recip.clone());
                synthetic_by_href_frag.insert(frag.clone(), prose_recip);
                break;
            }
        }
    }
    synthetic_by_href_frag
}

fn resolve_local_prose_fragment<'a>(
    href: &str,
    article_url: Option<&Url>,
    known_ids: &'a HashSet<String>,
) -> Option<&'a str> {
    let raw_frag = extract_same_page_fragment(href, article_url)?;
    let raw_str = raw_frag.as_ref();
    if let Some(exact) = known_ids.get(raw_str) {
        return Some(exact.as_str());
    }
    let stripped = raw_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(raw_str);
    if let Some(exact) = known_ids.get(stripped) {
        return Some(exact.as_str());
    }
    let prefixed = format!("{PROSE_ID_PREFIX}{stripped}");
    known_ids.get(&prefixed).map(String::as_str)
}

pub type CodeHighlightHook<'a> = &'a mut dyn FnMut(&mut DomElement, Option<&str>);

struct HardenState<'a, 'h> {
    article_url: Option<&'a Url>,
    heading_shift: u8,
    known_ids: HashSet<String>,
    synthetic_ids: HashMap<String, String>,
    seen_ids: HashSet<String>,
    trim_next_variation_selectors: bool,
    ensure_external_link_rel: bool,
    highlight_code: Option<CodeHighlightHook<'h>>,
}

fn harden_dom_nodes(nodes: Vec<DomNode>, state: &mut HardenState<'_, '_>) -> Vec<DomNode> {
    let mut out = Vec::with_capacity(nodes.len());

    for node in nodes {
        match node {
            DomNode::Text(mut raw) => {
                if state.trim_next_variation_selectors {
                    strip_leading_variation_selectors(&mut raw);
                    if !raw.is_empty() {
                        state.trim_next_variation_selectors = false;
                    }
                }
                if !raw.is_empty() {
                    out.push(DomNode::Text(raw));
                }
            }
            DomNode::TrustedRawHtml(raw) => {
                state.trim_next_variation_selectors = false;
                out.push(DomNode::TrustedRawHtml(raw));
            }
            DomNode::Element(el) => {
                state.trim_next_variation_selectors = false;
                if el.tag == "img" {
                    harden_img_element(el, state, &mut out);
                } else if let Some(hardened) = harden_non_img_element(el, state) {
                    out.push(DomNode::Element(hardened));
                }
            }
        }
    }
    out
}

fn harden_img_element(mut el: DomElement, state: &mut HardenState<'_, '_>, out: &mut Vec<DomNode>) {
    let src = el.attr("src").unwrap_or("");
    let alt = el.attr("alt").unwrap_or("");
    let width = el.attr("width");
    let height = el.attr("height");

    if is_latex_img_src(src) && !alt.trim().is_empty() {
        let expr = alt.trim().trim_matches('$').trim();
        let mathml = render_latex_expr_to_mathml(expr, false);
        if !mathml.is_empty() {
            out.push(DomNode::TrustedRawHtml(mathml));
        }
        return;
    }
    if is_inline_emoji_img(src, alt) {
        if is_footnote_backarrow_emoji(src, alt) {
            out.push(DomNode::Text(FOOTNOTE_BACKARROW_TEXT.to_owned()));
            state.trim_next_variation_selectors = true;
        } else {
            let trimmed = alt.trim();
            if !trimmed.is_empty() {
                out.push(DomNode::Text(trimmed.to_owned()));
            }
        }
        return;
    }
    if is_tracking_pixel_img(src, width, height) {
        return;
    }
    if let Some(id_val) = el.attr("id").map(str::to_owned)
        && !state.seen_ids.insert(id_val)
    {
        el.remove_attrs(&["id"]);
    }
    if !el.has_attr("alt") {
        el.attrs.push(("alt".to_owned(), String::new()));
    }
    out.push(DomNode::Element(el));
}

fn harden_non_img_element(
    mut el: DomElement,
    state: &mut HardenState<'_, '_>,
) -> Option<DomElement> {
    let mut inserted_id: Option<String> = None;
    if let Some(id_val) = el.attr("id").map(str::to_owned) {
        if state.seen_ids.insert(id_val.clone()) {
            inserted_id = Some(id_val);
        } else {
            el.remove_attrs(&["id"]);
        }
    }

    el.children = harden_dom_nodes(el.children, state);

    if el.tag == "p"
        && el.children.iter().all(|c| matches!(c, DomNode::Text(t) if !has_non_ws_text(t)))
    {
        if let Some(id) = inserted_id {
            state.seen_ids.remove(&id);
        }
        return None;
    }

    if let Some(lvl) = parse_heading_level(&el.tag) {
        heading_tag_for_level((lvl + state.heading_shift).min(6)).clone_into(&mut el.tag);
    } else if el.tag == "a" {
        let local_target = if state.known_ids.is_empty() {
            None
        } else {
            el.attr("href").and_then(|href| {
                resolve_local_prose_fragment(href, state.article_url, &state.known_ids)
                    .map(|local_id| (href.to_owned(), local_id.to_owned()))
            })
        };
        if let Some((href, local_id)) = local_target {
            let inject_id = if el.has_attr("id") {
                None
            } else {
                extract_same_page_fragment(&href, state.article_url).and_then(|frag| {
                    let frag_str = frag.as_ref();
                    let norm = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
                    state.synthetic_ids.get(norm).and_then(|synth| {
                        state.seen_ids.insert(synth.clone()).then(|| synth.clone())
                    })
                })
            };
            el.remove_attrs(&["target", "rel"]);
            el.set_attr("href", format!("#{local_id}"));
            if let Some(synth) = inject_id {
                el.attrs.insert(0, ("id".to_owned(), synth));
            }
        } else if state.ensure_external_link_rel {
            el.remove_attrs(&["target"]);
            if let Some(href) = el.attr("href") {
                let trimmed = href.trim();
                if trimmed.starts_with('#')
                    && let Some(base) = state.article_url
                    && let Ok(joined) = base.join(trimmed)
                {
                    el.set_attr("href", joined.into());
                }
            }
            el.set_attr("rel", "noopener noreferrer".to_owned());
        }
    } else if el.tag == "pre" {
        el.set_attr("tabindex", "0".to_owned());
        if let Some(highlight_code) = state.highlight_code.as_deref_mut() {
            let pre_lang = el.attr("class").and_then(extract_language_hint_from_class);
            for child in &mut el.children {
                if let DomNode::Element(code_el) = child
                    && code_el.tag == "code"
                {
                    highlight_code(code_el, pre_lang.as_deref());
                }
            }
        }
    }

    Some(el)
}

/// Normalizes untrusted DOM nodes and attributes before single-pass reader hardening so
/// `harden_dom_nodes` sees the same allowed tag structure, canonical `id`, `code[class]`, public
/// `img[src]`, and safe `<span>` attributes that Pass 2 `ammonia` enforces downstream.
fn prepare_untrusted_dom_for_hardening(
    nodes: Vec<DomNode>,
    valid_base: Option<&Url>,
    in_pre: bool,
    in_math: bool,
) -> Vec<DomNode> {
    let mut out = Vec::with_capacity(nodes.len());
    for node in nodes {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        if HtmlSanitizer::is_reader_clean_content_tag(&el.tag) {
            continue;
        }
        if !HtmlSanitizer::is_reader_allowed_tag(&el.tag) {
            // Unwrap disallowed container elements (preserving children, dropping the tag and all
            // its attributes such as `id`); disallowed void elements like `<input>` have no
            // children and vanish cleanly.
            let children =
                prepare_untrusted_dom_for_hardening(el.children, valid_base, in_pre, in_math);
            out.extend(children);
            continue;
        }
        if let Some(raw_id) = el.attr("id").map(str::to_owned) {
            if let Some(norm_id) = normalize_prose_id(&raw_id) {
                el.set_attr("id", norm_id.into_owned());
            } else {
                el.remove_attrs(&["id"]);
            }
        }
        if el.tag == "img"
            && let Some(raw_src) = el.attr("src").map(str::to_owned)
        {
            let safe_src = resolve_url_against_base(&raw_src, valid_base)
                .filter(|resolved| sanitize_public_http_href(resolved.as_str()).is_some());
            if let Some(resolved) = safe_src {
                el.set_attr("src", resolved.into());
            } else {
                el.remove_attrs(&["src"]);
            }
        } else if el.tag == "code"
            && let Some(raw_cls) = el.attr("class").map(str::to_owned)
        {
            if let Some(norm_cls) = normalize_code_class_attr(&raw_cls) {
                el.set_attr("class", norm_cls);
            } else {
                el.remove_attrs(&["class"]);
            }
        } else if el.tag == "span" {
            if in_pre || in_math {
                el.attrs.retain(|(k, _)| k.eq_ignore_ascii_case("id"));
            } else if let Some(cls) = el.attr("class") {
                if cls.split_whitespace().any(|t| t == "paper-eqno") {
                    el.set_attr("class", "paper-eqno".to_owned());
                } else {
                    el.remove_attrs(&["class"]);
                }
            }
        } else if in_math {
            el.remove_attrs(&["class"]);
        }

        let next_pre = in_pre || el.tag == "pre";
        let next_math = in_math || el.tag == "math";
        el.children =
            prepare_untrusted_dom_for_hardening(el.children, valid_base, next_pre, next_math);
        out.push(DomNode::Element(el));
    }
    out
}

fn sanitize_and_harden_reader_html_inner(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
    highlight_code: Option<CodeHighlightHook<'_>>,
) -> String {
    if raw_html.trim().is_empty() {
        return String::new();
    }
    let valid_base = article_url.filter(|base| validate_public_url(base).is_ok());
    let allow_highlight_spans = highlight_code.is_some();

    // Pass 1 (`html5ever`): semantic preprocessing + reader hardening + optional highlighting.
    let nodes = preprocess_semantic_fragment_nodes(raw_html, valid_base);
    let prepared = prepare_untrusted_dom_for_hardening(nodes, valid_base, false, false);
    let hardened_html = harden_parsed_dom_nodes(
        prepared,
        raw_html.len(),
        valid_base,
        article_title,
        true,
        highlight_code,
    );

    // Pass 2 (`ammonia` / `html5ever`): final allowlist sanitization on the hardened output.
    HtmlSanitizer::sanitize_reader_html_with_valid_base(
        &hardened_html,
        valid_base,
        allow_highlight_spans,
    )
}

/// Sanitizes untrusted article/board HTML with `ammonia` and applies Roche's reader prose
/// accessibility/privacy hardening without code syntax highlighting.
#[cfg(test)]
#[must_use]
pub(in crate::html) fn sanitize_and_harden_reader_html(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    sanitize_and_harden_reader_html_inner(raw_html, article_url, article_title, None)
}

/// Sanitizes untrusted article/board HTML with `ammonia` and applies Roche's reader prose
/// accessibility/privacy hardening, invoking `highlight_code` for every `<pre><code>` element.
///
/// - Strips a duplicate leading `<h1>` when it repeats the article title.
/// - Replaces `WordPress`/`Twemoji` emoji `<img>` tags with Unicode `alt` text, converts
///   `latex.php` math images into native presentation `MathML` (`<math>`), and strips tracking
///   pixels.
/// - Drops empty `<p></p>` blocks, deduplicates `id` attributes, and rewires in-page footnote
///   links (`#fn1` / `<article-url>#fn1`) to matching `#prose-...` targets inside the article.
/// - Dynamically demotes headings from the highest heading level present so top article
///   headings land on `<h3>` (and subheadings on `<h4>`/`<h5>`, capped at `<h6>`).
/// - Ensures `<pre>` blocks carry `tabindex="0"` for keyboard scrolling.
/// - Ensures `<img>` tags without an `alt` attribute default to `alt=""`.
#[must_use]
pub fn sanitize_and_harden_reader_html_with_highlighter(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
    highlight_code: CodeHighlightHook<'_>,
) -> String {
    sanitize_and_harden_reader_html_inner(
        raw_html,
        article_url,
        article_title,
        Some(highlight_code),
    )
}

/// Applies reader prose accessibility/privacy hardening to already-sanitized HTML without code
/// syntax highlighting.
#[cfg(test)]
#[must_use]
pub(super) fn harden_reader_prose_html_with_context(
    clean_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    let nodes = crate::html::dom::parse_html_fragment(clean_html);
    harden_parsed_dom_nodes(nodes, clean_html.len(), article_url, article_title, false, None)
}

fn harden_parsed_dom_nodes(
    mut nodes: Vec<DomNode>,
    capacity_hint: usize,
    article_url: Option<&Url>,
    article_title: Option<&str>,
    ensure_external_link_rel: bool,
    highlight_code: Option<CodeHighlightHook<'_>>,
) -> String {
    strip_duplicate_leading_h1(&mut nodes, article_title);

    let mut analysis = DomAnalysis::default();
    analyze_reader_dom(&nodes, article_url, &mut analysis);
    let heading_shift = analysis.min_heading_level.map_or(0, |min_lvl| 3u8.saturating_sub(min_lvl));
    let synthetic_ids =
        synthesize_paired_footnote_ids(&analysis.referenced_frags, &mut analysis.known_ids);

    let mut state = HardenState {
        article_url,
        heading_shift,
        known_ids: analysis.known_ids,
        synthetic_ids,
        seen_ids: HashSet::new(),
        trim_next_variation_selectors: false,
        ensure_external_link_rel,
        highlight_code,
    };
    let hardened = harden_dom_nodes(nodes, &mut state);
    let mut out = String::with_capacity(capacity_hint + 64);
    serialize_nodes(&hardened, &mut out);
    out
}

/// Applies reader accessibility/hygiene hardening directly to semantically preprocessed EPUB
/// chapter DOM nodes (deduplicating `id`s, dropping empty `<p>` blocks, stripping untrusted
/// `<span>` classes before syntax highlighting, normalizing `<code>` language classes, setting
/// `tabindex="0"` on `<pre>`, ensuring `alt=""` on `<img>`, and running an optional code
/// highlighter).
#[must_use]
pub fn harden_epub_dom_nodes(
    nodes: Vec<DomNode>,
    mut highlight_code: Option<CodeHighlightHook<'_>>,
) -> Vec<DomNode> {
    let mut seen_ids = HashSet::new();
    harden_epub_nodes_recursive(nodes, &mut seen_ids, &mut highlight_code, false, false)
}

fn harden_epub_nodes_recursive(
    nodes: Vec<DomNode>,
    seen_ids: &mut HashSet<String>,
    highlight_code: &mut Option<CodeHighlightHook<'_>>,
    in_pre: bool,
    in_math: bool,
) -> Vec<DomNode> {
    let mut out = Vec::with_capacity(nodes.len());
    for node in nodes {
        match node {
            DomNode::Text(_) | DomNode::TrustedRawHtml(_) => out.push(node),
            DomNode::Element(mut el) => {
                let mut inserted_id: Option<String> = None;
                if let Some(raw_id) = el.attr("id").map(str::to_owned) {
                    if let Some(norm_id) = normalize_prose_id(&raw_id) {
                        let owned = norm_id.into_owned();
                        if seen_ids.insert(owned.clone()) {
                            el.set_attr("id", owned.clone());
                            inserted_id = Some(owned);
                        } else {
                            el.remove_attrs(&["id"]);
                        }
                    } else {
                        el.remove_attrs(&["id"]);
                    }
                }

                if el.tag == "img" {
                    if !el.has_attr("alt") {
                        el.attrs.push(("alt".to_owned(), String::new()));
                    }
                    out.push(DomNode::Element(el));
                    continue;
                }

                if el.tag == "span" {
                    // Strip untrusted author `span[class]` (including `syn-*` tokens) before
                    // `highlight_code` inserts trusted syntax highlight spans, while preserving
                    // equation number spans (`paper-eqno`) outside `<pre>` / `<math>`.
                    if in_pre || in_math {
                        el.remove_attrs(&["class"]);
                    } else if el.attr("class").is_some_and(|c| {
                        c.split_whitespace().any(|t| t.eq_ignore_ascii_case("paper-eqno"))
                    }) {
                        el.set_attr("class", "paper-eqno".to_owned());
                    } else {
                        el.remove_attrs(&["class"]);
                    }
                } else if in_math {
                    el.remove_attrs(&["class"]);
                } else if el.tag == "code"
                    && let Some(raw_cls) = el.attr("class").map(str::to_owned)
                {
                    if let Some(norm_cls) = normalize_code_class_attr(&raw_cls) {
                        el.set_attr("class", norm_cls);
                    } else {
                        el.remove_attrs(&["class"]);
                    }
                }

                let next_pre = in_pre || el.tag == "pre";
                let next_math = in_math || el.tag == "math";
                el.children = harden_epub_nodes_recursive(
                    el.children,
                    seen_ids,
                    highlight_code,
                    next_pre,
                    next_math,
                );

                if el.tag == "p"
                    && el
                        .children
                        .iter()
                        .all(|c| matches!(c, DomNode::Text(t) if !has_non_ws_text(t)))
                {
                    if let Some(id) = inserted_id {
                        seen_ids.remove(&id);
                    }
                    continue;
                }

                if el.tag == "pre" {
                    el.set_attr("tabindex", "0".to_owned());
                    if let Some(hook) = highlight_code.as_deref_mut() {
                        let pre_lang = el.attr("class").and_then(extract_language_hint_from_class);
                        for child in &mut el.children {
                            if let DomNode::Element(code_el) = child
                                && code_el.tag == "code"
                            {
                                hook(code_el, pre_lang.as_deref());
                            }
                        }
                    }
                }
                out.push(DomNode::Element(el));
            }
        }
    }
    out
}
