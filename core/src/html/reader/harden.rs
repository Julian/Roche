use std::collections::{HashMap, HashSet};

use url::Url;

use super::{
    FOOTNOTE_BACKARROW_TEXT, PROSE_ID_PREFIX, extract_same_page_fragment, heading_tag_for_level,
    is_footnote_backarrow_emoji, is_inline_emoji_img, is_latex_img_src,
    normalize_title_for_comparison, parse_heading_level, parse_non_negative_html_pixel_dimension,
    reciprocal_footnote_candidates, strip_leading_variation_selectors,
};
use crate::{
    html::{
        HtmlSanitizer,
        code_lang::extract_language_hint_from_class,
        dom::{
            DomElement, DomNode, extract_plain_text_excerpt, has_non_ws_text, parse_html_fragment,
            serialize_nodes,
        },
    },
    math::render_latex_expr_to_mathml,
    media_urls::is_tracking_image_url,
};

fn is_tracking_pixel_img(src: &str, width: Option<&str>, height: Option<&str>) -> bool {
    let is_tiny =
        |raw: &str| parse_non_negative_html_pixel_dimension(raw).is_some_and(|px| px <= 4);
    width.is_some_and(is_tiny) || height.is_some_and(is_tiny) || is_tracking_image_url(src)
}

fn strip_duplicate_leading_h1(nodes: &mut Vec<DomNode>, article_title: Option<&str>) {
    let Some(title) = article_title.map(str::trim).filter(|t| !t.is_empty()) else {
        return;
    };
    let Some(first_idx) =
        nodes.iter().position(|n| !matches!(n, DomNode::Text(t) if !has_non_ws_text(t)))
    else {
        return;
    };
    let DomNode::Element(el) = &nodes[first_idx] else {
        return;
    };
    if el.tag != "h1" {
        return;
    }
    let heading_text = extract_plain_text_excerpt(&el.children, 512);
    if normalize_title_for_comparison(&heading_text) == normalize_title_for_comparison(title) {
        nodes.drain(..=first_idx);
    }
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
        if let Some(lvl) = parse_heading_level(&el.tag) {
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
    } else if el.tag == "a"
        && !state.known_ids.is_empty()
        && let Some(href) = el.attr("href").map(str::to_owned)
        && let Some(local_id) =
            resolve_local_prose_fragment(&href, state.article_url, &state.known_ids)
                .map(str::to_owned)
    {
        let inject_id = if el.has_attr("id") {
            None
        } else {
            extract_same_page_fragment(&href, state.article_url).and_then(|frag| {
                let frag_str = frag.as_ref();
                let norm = frag_str.strip_prefix(PROSE_ID_PREFIX).unwrap_or(frag_str);
                state
                    .synthetic_ids
                    .get(norm)
                    .and_then(|synth| state.seen_ids.insert(synth.clone()).then(|| synth.clone()))
            })
        };
        el.remove_attrs(&["target", "rel"]);
        el.set_attr("href", format!("#{local_id}"));
        if let Some(synth) = inject_id {
            el.attrs.insert(0, ("id".to_owned(), synth));
        }
    } else if el.tag == "pre" {
        if !el.has_attr("tabindex") {
            el.attrs.push(("tabindex".to_owned(), "0".to_owned()));
        }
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

/// Sanitizes untrusted article/board HTML with `ammonia` and applies Roche's reader prose
/// accessibility/privacy hardening without code syntax highlighting.
#[must_use]
pub fn sanitize_and_harden_reader_html(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    let cleaned = HtmlSanitizer::clean_with_base(raw_html, article_url);
    harden_reader_prose_html_inner(&cleaned, article_url, article_title, None)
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
    let cleaned = HtmlSanitizer::clean_with_base(raw_html, article_url);
    harden_reader_prose_html_inner(&cleaned, article_url, article_title, Some(highlight_code))
}

/// Applies reader prose accessibility/privacy hardening to already-sanitized HTML without code
/// syntax highlighting.
#[must_use]
pub fn harden_reader_prose_html_with_context(
    clean_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    harden_reader_prose_html_inner(clean_html, article_url, article_title, None)
}

fn harden_reader_prose_html_inner(
    clean_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
    highlight_code: Option<CodeHighlightHook<'_>>,
) -> String {
    let mut nodes = parse_html_fragment(clean_html);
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
        highlight_code,
    };
    let hardened = harden_dom_nodes(nodes, &mut state);
    let mut out = String::with_capacity(clean_html.len() + 64);
    serialize_nodes(&hardened, &mut out);
    out
}
