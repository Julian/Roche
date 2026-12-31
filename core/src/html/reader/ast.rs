use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
};

use url::Url;

use super::{
    MAX_TABLE_COLS, MAX_TABLE_ROWS, PROSE_ID_PREFIX, normalize_title_for_comparison,
    parse_heading_level, parse_optional_base_url,
    preprocess::{
        BR_XHTML, DOUBLE_BR_XHTML, NormalizedInlineContent, contains_any_tag, ensure_strong_html,
        extract_pre_code_text, format_list_item_element_html, has_visible_dom_text,
        has_visible_html_text, normalize_dom_element_inline_html, normalize_dom_inline_content,
        normalize_dom_nodes_inline_content, normalize_dom_nodes_inline_paragraphs,
        parse_preprocessed_article_nodes, select_own_list_items, strip_inline_html_to_plain_text,
        validate_article_img_element,
    },
    resolve_safe_public_http_href_with_url,
};
use crate::html::dom::{DomElement, DomNode, extract_plain_text};

const MIN_HEADING: u32 = 1;
const MAX_HEADING: u32 = 6;
const MAX_TABLE_COLSPAN: usize = 8;
const VIDEO_EMBED_FIGURE_CLASS: &str = "video-embed";

const EMBEDDED_QUOTE_BLOCK_TAGS: [&str; 4] = ["pre", "img", "figure", "table"];
const COMPOSITE_FIGURE_TAGS: [&str; 3] = ["blockquote", "pre", "table"];
const COMPOSITE_CAPTION_BREAK_TAGS: [&str; 8] =
    ["blockquote", "pre", "table", "ul", "ol", "hr", "figure", "div"];

const BLOCK_LEVEL_TAGS: [&str; 26] = [
    "pre",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "blockquote",
    "ul",
    "ol",
    "hr",
    "figure",
    "p",
    "table",
    "div",
    "section",
    "article",
    "header",
    "footer",
    "main",
    "aside",
    "center",
    "nav",
    "dl",
    "dd",
    "dt",
];

/// Structured block node extracted from sanitized article HTML for native UI rendering (e.g.
/// Jetpack `Compose`).
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum ArticleBlock {
    Heading {
        level: u32,
        html: String,
        plain_text: String,
    },
    CodeBlock {
        code: String,
    },
    Blockquote {
        html: String,
        attribution_html: Option<String>,
    },
    ListBlock {
        ordered: bool,
        items_html: Vec<String>,
        start_index: i32,
    },
    HorizontalRule,
    Paragraph {
        html: String,
    },
    TableBlock {
        headers: Vec<String>,
        rows: Vec<Vec<String>>,
        column_max_chars: Vec<u32>,
    },
    ImageBlock {
        url: String,
        alt: Option<String>,
        caption_html: Option<String>,
        caption_plain_text: Option<String>,
        width: Option<u32>,
        height: Option<u32>,
        link_url: Option<String>,
        is_video_embed: bool,
    },
}

/// Single-pass parsed article block AST with precomputed outline headings and in-page anchor
/// block indices.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedArticleDocument {
    pub blocks: Vec<ArticleBlock>,
    pub outline_headings: Vec<String>,
    pub ordered_heading_block_indices: Vec<u32>,
    pub anchor_block_indices: HashMap<String, u32>,
}

#[derive(Clone, Copy)]
struct AstWalkCtx<'a> {
    base_url: Option<&'a Url>,
    allow_epub_internal: bool,
}

/// Parses raw or sanitized article HTML into a structured `Compose`-ready block AST.
///
/// Runs in a single `html5ever` DOM pass, stripping duplicate leading `<h1>` headings matching
/// `article_title` and resolving local footnote/section anchor indices.
#[must_use]
pub fn parse_html_article_document(
    raw_html: &str,
    base_url: Option<&str>,
    article_title: Option<&str>,
) -> ParsedArticleDocument {
    parse_html_article_document_internal(raw_html, base_url, article_title, false)
}

/// Parses sanitized EPUB chapter HTML into a `Compose`-ready block AST, additionally preserving
/// validated `epub-asset://` image URLs and `#epub-spine-...` cross-chapter links.
#[must_use]
pub fn parse_epub_chapter_article_document(
    sanitized_chapter_html: &str,
    chapter_title: Option<&str>,
) -> ParsedArticleDocument {
    parse_html_article_document_internal(sanitized_chapter_html, None, chapter_title, true)
}

fn parse_html_article_document_internal(
    raw_html: &str,
    base_url: Option<&str>,
    article_title: Option<&str>,
    allow_epub_internal: bool,
) -> ParsedArticleDocument {
    if raw_html.trim().is_empty() {
        return ParsedArticleDocument {
            blocks: Vec::new(),
            outline_headings: Vec::new(),
            ordered_heading_block_indices: Vec::new(),
            anchor_block_indices: HashMap::new(),
        };
    }

    let parsed_base = parse_optional_base_url(base_url);
    let body_nodes =
        parse_preprocessed_article_nodes(raw_html, parsed_base.as_ref(), allow_epub_internal);
    let ctx = AstWalkCtx { base_url: parsed_base.as_ref(), allow_epub_internal };
    let mut blocks = Vec::new();
    let mut anchor_block_indices = HashMap::new();
    walk_dom_nodes(&body_nodes, ctx, &mut blocks, Some(&mut anchor_block_indices));

    if strip_duplicate_leading_heading(&mut blocks, article_title) {
        shift_anchor_block_indices(&mut anchor_block_indices);
    }

    let (outline_headings, ordered_heading_block_indices) = compute_heading_outline(&blocks);
    ParsedArticleDocument {
        blocks,
        outline_headings,
        ordered_heading_block_indices,
        anchor_block_indices,
    }
}

fn to_u32_clamped(val: usize) -> u32 {
    u32::try_from(val).unwrap_or(u32::MAX)
}

fn resolve_heading_plain_text<'a>(plain_text: &'a str, html: &str) -> Cow<'a, str> {
    if plain_text.trim().is_empty() {
        Cow::Owned(strip_inline_html_to_plain_text(html))
    } else {
        Cow::Borrowed(plain_text)
    }
}

fn strip_duplicate_leading_heading(
    blocks: &mut Vec<ArticleBlock>,
    article_title: Option<&str>,
) -> bool {
    let Some(title) = article_title else {
        return false;
    };
    let expected = normalize_title_for_comparison(title);
    if expected.is_empty() {
        return false;
    }
    let matches = matches!(
        blocks.first(),
        Some(ArticleBlock::Heading { level, html, plain_text })
            if *level == MIN_HEADING
                && normalize_title_for_comparison(&resolve_heading_plain_text(plain_text, html))
                    == expected
    );
    if matches {
        blocks.remove(0);
    }
    matches
}

fn shift_anchor_block_indices(anchor_block_indices: &mut HashMap<String, u32>) {
    anchor_block_indices.retain(|_, idx| {
        if *idx > 0 {
            *idx -= 1;
            true
        } else {
            false
        }
    });
}

fn compute_heading_outline(blocks: &[ArticleBlock]) -> (Vec<String>, Vec<u32>) {
    let mut seen = HashSet::new();
    let mut headings = Vec::new();
    let mut indices = Vec::new();
    for (block_idx, block) in blocks.iter().enumerate() {
        let ArticleBlock::Heading { html, plain_text, .. } = block else {
            continue;
        };
        let text = resolve_heading_plain_text(plain_text, html).into_owned();
        if !text.is_empty() && seen.insert(text.clone()) {
            headings.push(text);
            indices.push(to_u32_clamped(block_idx));
        }
    }
    (headings, indices)
}

fn register_anchor_id(
    raw_id: Option<&str>,
    block_index: usize,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    let Some(map) = anchor_block_indices.as_deref_mut() else {
        return;
    };
    let Some(id) = raw_id.map(str::trim).filter(|s| !s.is_empty()) else {
        return;
    };
    let idx = to_u32_clamped(block_index);
    map.entry(id.to_owned()).or_insert(idx);
    let stripped = id.strip_prefix(PROSE_ID_PREFIX).unwrap_or(id);
    map.entry(stripped.to_owned()).or_insert(idx);
}

fn register_element_anchors(
    element: &DomElement,
    block_index: usize,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    if anchor_block_indices.is_none() {
        return;
    }
    register_anchor_id(element.attr("id"), block_index, anchor_block_indices);
    register_node_anchors(&element.children, block_index, anchor_block_indices);
}

fn register_node_anchors(
    nodes: &[DomNode],
    block_index: usize,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    if anchor_block_indices.is_none() {
        return;
    }
    for node in nodes {
        if let DomNode::Element(el) = node {
            register_element_anchors(el, block_index, anchor_block_indices);
        }
    }
}

fn is_block_level_tag(tag: &str) -> bool {
    BLOCK_LEVEL_TAGS.contains(&tag)
}

fn walk_dom_nodes(
    nodes: &[DomNode],
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
    mut anchor_block_indices: Option<&mut HashMap<String, u32>>,
) {
    let mut inline_nodes: Vec<&DomNode> = Vec::new();
    for node in nodes {
        if let DomNode::Element(el) = node
            && is_block_level_tag(&el.tag)
        {
            flush_tracked_inline_nodes(&inline_nodes, ctx, out, &mut anchor_block_indices);
            inline_nodes.clear();
            append_block_element(el, ctx, out, &mut anchor_block_indices);
        } else {
            inline_nodes.push(node);
        }
    }
    flush_tracked_inline_nodes(&inline_nodes, ctx, out, &mut anchor_block_indices);
}

fn flush_tracked_inline_nodes(
    inline_nodes: &[&DomNode],
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    if inline_nodes.is_empty() {
        return;
    }
    let start_idx = out.len();
    flush_inline_node_refs(inline_nodes, ctx, out, true, anchor_block_indices);
    if out.len() > start_idx && anchor_block_indices.is_some() {
        for node in inline_nodes {
            if let DomNode::Element(el) = node {
                register_element_anchors(el, start_idx, anchor_block_indices);
            }
        }
    }
}

fn append_block_element(
    element: &DomElement,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    let start_idx = out.len();
    let is_leaf_block =
        dispatch_block_element(element, ctx, out, anchor_block_indices.as_deref_mut());
    if out.len() > start_idx {
        if is_leaf_block {
            register_element_anchors(element, start_idx, anchor_block_indices);
        } else {
            register_anchor_id(element.attr("id"), start_idx, anchor_block_indices);
        }
    }
}

fn dispatch_block_element(
    element: &DomElement,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
    anchor_block_indices: Option<&mut HashMap<String, u32>>,
) -> bool {
    match element.tag.as_str() {
        "pre" => {
            append_pre_block(element, out);
            true
        }
        "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
            if let Some(heading) = parse_heading_element(element) {
                out.push(heading);
            }
            true
        }
        "blockquote" => {
            append_quote_blocks(element, ctx, out);
            true
        }
        "ul" | "ol" => {
            append_list_blocks(element, element.tag == "ol", ctx, out);
            true
        }
        "dl" => {
            append_definition_list_blocks(element, ctx, out);
            true
        }
        "dt" => {
            append_standalone_term_block(element, out);
            true
        }
        "hr" => {
            out.push(ArticleBlock::HorizontalRule);
            true
        }
        "figure" => {
            parse_figure_element(element, ctx, out);
            true
        }
        "p" => {
            let refs: Vec<&DomNode> = element.children.iter().collect();
            let mut no_anchors: Option<&mut HashMap<String, u32>> = None;
            flush_inline_node_refs(&refs, ctx, out, false, &mut no_anchors);
            true
        }
        "table" => {
            append_table_blocks(element, out);
            true
        }
        _ => {
            walk_dom_nodes(&element.children, ctx, out, anchor_block_indices);
            false
        }
    }
}

fn append_pre_block(element: &DomElement, out: &mut Vec<ArticleBlock>) {
    let code = extract_pre_code_text(element);
    if !code.trim().is_empty() {
        out.push(ArticleBlock::CodeBlock { code });
    }
}

fn parse_heading_element(element: &DomElement) -> Option<ArticleBlock> {
    let normalized = normalize_dom_inline_content(element, false);
    if normalized.plain_text.is_empty() {
        return None;
    }
    let level =
        parse_heading_level(&element.tag).map_or(2, u32::from).clamp(MIN_HEADING, MAX_HEADING);
    Some(ArticleBlock::Heading { level, html: normalized.html, plain_text: normalized.plain_text })
}

fn append_quote_blocks(
    quote_element: &DomElement,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let mut clone = quote_element.clone();
    let attribution = extract_quote_attribution(&mut clone).filter(|h| has_visible_html_text(h));
    if contains_any_tag(&clone.children, &EMBEDDED_QUOTE_BLOCK_TAGS) {
        append_complex_quote_blocks(&clone, attribution, ctx, out);
    } else {
        let clean_body = normalize_dom_element_inline_html(&clone, false);
        if has_visible_html_text(&clean_body) {
            out.push(ArticleBlock::Blockquote { html: clean_body, attribution_html: attribution });
        }
    }
}

fn append_complex_quote_blocks(
    quote_clone: &DomElement,
    attribution: Option<String>,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let mut inner_blocks = Vec::new();
    walk_dom_nodes(&quote_clone.children, ctx, &mut inner_blocks, None);
    let mut coalesced = coalesce_quote_inner_blocks(inner_blocks);
    if let Some(attr) = attribution {
        attach_attribution_to_quote(&mut coalesced, attr);
    }
    out.extend(coalesced);
}

fn coalesce_quote_inner_blocks(inner_blocks: Vec<ArticleBlock>) -> Vec<ArticleBlock> {
    let mut result = Vec::new();
    let mut pending_text_segments = Vec::new();
    for block in inner_blocks {
        if let Some(fragment) = quote_text_fragment(&block) {
            pending_text_segments.push(fragment);
        } else {
            flush_quote_text_segments(&mut pending_text_segments, &mut result);
            result.push(block);
        }
    }
    flush_quote_text_segments(&mut pending_text_segments, &mut result);
    result
}

fn flush_quote_text_segments(segments: &mut Vec<String>, out: &mut Vec<ArticleBlock>) {
    if segments.is_empty() {
        return;
    }
    let joined = segments.join(DOUBLE_BR_XHTML);
    segments.clear();
    if has_visible_html_text(&joined) {
        out.push(ArticleBlock::Blockquote { html: joined, attribution_html: None });
    }
}

fn quote_text_fragment(block: &ArticleBlock) -> Option<String> {
    match block {
        ArticleBlock::Paragraph { html } => Some(html.clone()),
        ArticleBlock::Heading { html, .. } => Some(ensure_strong_html(html)),
        ArticleBlock::Blockquote { html, attribution_html } => Some(
            attribution_html
                .as_deref()
                .map_or_else(|| html.clone(), |attr| format!("{html}{BR_XHTML}{attr}")),
        ),
        ArticleBlock::ListBlock { ordered, items_html, start_index } => {
            let formatted: Vec<String> = items_html
                .iter()
                .enumerate()
                .map(|(idx, item)| {
                    if *ordered {
                        let offset = i32::try_from(idx).unwrap_or(0);
                        format!("{}. {item}", start_index.saturating_add(offset))
                    } else {
                        format!("• {item}")
                    }
                })
                .collect();
            Some(formatted.join(BR_XHTML))
        }
        ArticleBlock::CodeBlock { .. }
        | ArticleBlock::HorizontalRule
        | ArticleBlock::TableBlock { .. }
        | ArticleBlock::ImageBlock { .. } => None,
    }
}

fn attach_attribution_to_quote(blocks: &mut Vec<ArticleBlock>, attribution_html: String) {
    if let Some(ArticleBlock::Blockquote { attribution_html: slot, .. }) =
        blocks.iter_mut().rev().find(|b| matches!(b, ArticleBlock::Blockquote { .. }))
    {
        *slot = Some(attribution_html);
    } else {
        blocks.push(ArticleBlock::Blockquote { html: attribution_html, attribution_html: None });
    }
}

fn extract_quote_attribution(quote_clone: &mut DomElement) -> Option<String> {
    let last_el_idx =
        quote_clone.children.iter().rposition(|n| matches!(n, DomNode::Element(_)))?;
    if has_trailing_visible_text(&quote_clone.children[last_el_idx + 1..]) {
        return None;
    }
    if !has_visible_dom_text(&quote_clone.children[..last_el_idx]) {
        return None;
    }
    let preceding_body_plain = extract_plain_text(&quote_clone.children[..last_el_idx], &[]);
    let DomNode::Element(last_el) = &quote_clone.children[last_el_idx] else {
        return None;
    };
    let tag = last_el.tag.as_str();
    let is_citation_tag = matches!(tag, "cite" | "footer" | "figcaption");
    let is_cite_paragraph = tag == "p" && starts_with_cite_element(last_el);
    let last_el_plain = extract_plain_text(&last_el.children, &[]);
    let is_dash_paragraph = tag == "p"
        && starts_with_attribution_dash_text(&last_el_plain)
        && !starts_with_attribution_dash_text(&preceding_body_plain);

    if !(is_citation_tag || is_cite_paragraph || is_dash_paragraph) {
        return None;
    }
    let DomNode::Element(mut attr_el) = quote_clone.children.remove(last_el_idx) else {
        return None;
    };
    if is_citation_tag || is_cite_paragraph {
        unwrap_descendant_tag(&mut attr_el.children, "cite");
    }
    Some(normalize_dom_element_inline_html(&attr_el, false))
}

fn unwrap_descendant_tag(nodes: &mut Vec<DomNode>, target_tag: &str) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        unwrap_descendant_tag(&mut el.children, target_tag);
        if el.tag == target_tag {
            out.extend(el.children);
        } else {
            out.push(DomNode::Element(el));
        }
    }
    *nodes = out;
}

fn has_trailing_visible_text(nodes: &[DomNode]) -> bool {
    nodes
        .iter()
        .any(|node| matches!(node, DomNode::Text(t) if t.chars().any(|c| !c.is_whitespace())))
}

fn starts_with_cite_element(element: &DomElement) -> bool {
    let first_meaningful = element.children.iter().find(|node| match node {
        DomNode::Text(t) => !strip_attribution_dash_prefix(t).trim().is_empty(),
        DomNode::Element(_) => true,
        DomNode::TrustedRawHtml(_) => false,
    });
    matches!(first_meaningful, Some(DomNode::Element(el)) if el.tag == "cite")
}

fn starts_with_attribution_dash_text(plain_text: &str) -> bool {
    let trimmed = plain_text.trim_start();
    trimmed.starts_with('—') || trimmed.starts_with('–') || trimmed.starts_with("-- ")
}

fn strip_attribution_dash_prefix(text: &str) -> &str {
    let s = text.trim_start();
    let s = s.strip_prefix('—').unwrap_or(s);
    let s = s.strip_prefix('–').unwrap_or(s);
    s.strip_prefix("--").unwrap_or(s)
}

fn append_list_blocks(
    list_element: &DomElement,
    ordered: bool,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let li_items = select_own_list_items(list_element);
    if li_items.is_empty() {
        walk_dom_nodes(&list_element.children, ctx, out, None);
        return;
    }
    let mut next_index = list_element
        .attr("start")
        .and_then(|s| s.parse::<i32>().ok())
        .filter(|&n| n > 0)
        .unwrap_or(1);
    let mut current_items = Vec::new();
    for item in li_items {
        let item_html = format_list_item_element_html(&item);
        if has_visible_html_text(&item_html) {
            current_items.push(item_html);
        }
        let mut li_imgs = Vec::new();
        collect_parsed_imgs(&item.element.children, ctx, &mut li_imgs);
        if !li_imgs.is_empty() {
            next_index = flush_list_items(ordered, next_index, &mut current_items, out);
            out.extend(li_imgs);
        }
    }
    let _ = flush_list_items(ordered, next_index, &mut current_items, out);
}

fn flush_list_items(
    ordered: bool,
    start_index: i32,
    current_items: &mut Vec<String>,
    out: &mut Vec<ArticleBlock>,
) -> i32 {
    if current_items.is_empty() {
        return start_index;
    }
    let count = i32::try_from(current_items.len()).unwrap_or(0);
    let next_index = start_index.saturating_add(count);
    out.push(ArticleBlock::ListBlock {
        ordered,
        items_html: std::mem::take(current_items),
        start_index,
    });
    next_index
}

fn append_definition_list_blocks(
    dl_element: &DomElement,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let mut children = Vec::with_capacity(dl_element.children.len());
    for child in &dl_element.children {
        if let DomNode::Element(el) = child
            && el.tag == "div"
        {
            children.extend(el.children.iter());
        } else {
            children.push(child);
        }
    }
    let mut pending_term_html: Option<String> = None;
    for child in children {
        let DomNode::Element(el) = child else {
            continue;
        };
        match el.tag.as_str() {
            "dt" => {
                if let Some(prev_term) = pending_term_html.take() {
                    out.push(ArticleBlock::Paragraph { html: ensure_strong_html(&prev_term) });
                }
                let html = normalize_dom_element_inline_html(el, false);
                pending_term_html = has_visible_html_text(&html).then_some(html);
            }
            "dd" => {
                append_definition_desc_blocks(el, pending_term_html.take(), ctx, out);
            }
            _ => {
                walk_dom_nodes(&el.children, ctx, out, None);
            }
        }
    }
    if let Some(term) = pending_term_html {
        out.push(ArticleBlock::Paragraph { html: ensure_strong_html(&term) });
    }
}

fn append_definition_desc_blocks(
    dd_element: &DomElement,
    pending_term_html: Option<String>,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let mut dd_blocks = Vec::new();
    walk_dom_nodes(&dd_element.children, ctx, &mut dd_blocks, None);
    if let Some(term) = pending_term_html {
        let term_html = ensure_strong_html(&term);
        if let Some(ArticleBlock::Paragraph { html }) = dd_blocks.first_mut() {
            *html = format!("{term_html}{BR_XHTML}{html}");
        } else {
            dd_blocks.insert(0, ArticleBlock::Paragraph { html: term_html });
        }
    }
    out.extend(dd_blocks);
}

fn append_standalone_term_block(element: &DomElement, out: &mut Vec<ArticleBlock>) {
    let html = normalize_dom_element_inline_html(element, false);
    if has_visible_html_text(&html) {
        out.push(ArticleBlock::Paragraph { html: ensure_strong_html(&html) });
    }
}

fn append_table_blocks(element: &DomElement, out: &mut Vec<ArticleBlock>) {
    let Some(table_block) = parse_table_element(element) else {
        return;
    };
    let caption = element.children.iter().find_map(|child| match child {
        DomNode::Element(el) if el.tag == "caption" => {
            let html = normalize_dom_element_inline_html(el, false);
            has_visible_html_text(&html).then_some(html)
        }
        _ => None,
    });
    if let Some(cap) = caption {
        out.push(ArticleBlock::Paragraph { html: ensure_strong_html(&cap) });
    }
    out.push(table_block);
}

struct TableRowRef<'a> {
    tr: &'a DomElement,
    in_thead: bool,
}

struct ExpandedTableRow {
    cells_html: Vec<String>,
    cell_char_lengths: Vec<u32>,
}

fn collect_own_table_rows<'a>(
    nodes: &'a [DomNode],
    in_thead: bool,
    out: &mut Vec<TableRowRef<'a>>,
) {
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
            out.push(TableRowRef { tr: el, in_thead });
        } else {
            collect_own_table_rows(&el.children, in_thead || el.tag == "thead", out);
        }
    }
}

fn parse_table_element(table: &DomElement) -> Option<ArticleBlock> {
    let mut rows = Vec::new();
    collect_own_table_rows(&table.children, false, &mut rows);
    if rows.is_empty() {
        return None;
    }

    let mut header_rows = Vec::new();
    let mut data_rows = Vec::new();

    for (row_index, row_ref) in rows.into_iter().enumerate() {
        let cell_elements: Vec<&DomElement> = row_ref
            .tr
            .children
            .iter()
            .filter_map(|child| match child {
                DomNode::Element(cell) if matches!(cell.tag.as_str(), "th" | "td") => Some(cell),
                _ => None,
            })
            .collect();
        let all_th = !cell_elements.is_empty() && cell_elements.iter().all(|c| c.tag == "th");
        let is_header = !cell_elements.is_empty()
            && (row_ref.in_thead || (row_index == 0 && header_rows.is_empty() && all_th));
        let expanded = expand_row_cells_with_lengths(&cell_elements, is_header);
        if expanded.cells_html.iter().any(|c| has_visible_html_text(c)) {
            if is_header {
                header_rows.push(expanded);
            } else {
                data_rows.push(expanded);
            }
        }
    }

    let column_max_chars = compute_table_column_max_chars(&header_rows, &data_rows);
    let merged_headers = merge_table_header_rows(&header_rows);
    let body_cells: Vec<Vec<String>> = data_rows.into_iter().map(|r| r.cells_html).collect();
    if merged_headers.is_empty() && body_cells.is_empty() {
        None
    } else {
        Some(ArticleBlock::TableBlock {
            headers: merged_headers,
            rows: body_cells,
            column_max_chars,
        })
    }
}

fn expand_row_cells_with_lengths(
    cell_elements: &[&DomElement],
    is_header_row: bool,
) -> ExpandedTableRow {
    let mut expanded_html = Vec::new();
    let mut expanded_lengths = Vec::new();
    for cell in cell_elements {
        if expanded_html.len() >= MAX_TABLE_COLS {
            break;
        }
        let normalized = normalize_dom_inline_content(cell, false);
        let styled_html = if !is_header_row && cell.tag == "th" && !normalized.plain_text.is_empty()
        {
            ensure_strong_html(&normalized.html)
        } else {
            normalized.html
        };
        let colspan = cell
            .attr("colspan")
            .and_then(|s| s.trim().parse::<usize>().ok())
            .map_or(1, |n| n.clamp(1, MAX_TABLE_COLSPAN));
        expanded_html.push(styled_html);
        expanded_lengths.push(to_u32_clamped(normalized.max_line_length));
        let extra = (colspan - 1).min(MAX_TABLE_COLS.saturating_sub(expanded_html.len()));
        for _ in 0..extra {
            expanded_html.push(String::new());
            expanded_lengths.push(0);
        }
    }
    ExpandedTableRow { cells_html: expanded_html, cell_char_lengths: expanded_lengths }
}

fn compute_table_column_max_chars(
    header_rows: &[ExpandedTableRow],
    data_rows: &[ExpandedTableRow],
) -> Vec<u32> {
    let max_cols = header_rows
        .iter()
        .chain(data_rows.iter())
        .map(|r| r.cell_char_lengths.len())
        .max()
        .unwrap_or(0);
    if max_cols == 0 {
        return Vec::new();
    }
    (0..max_cols)
        .map(|col_idx| {
            header_rows
                .iter()
                .chain(data_rows.iter())
                .filter_map(|r| r.cell_char_lengths.get(col_idx).copied())
                .max()
                .unwrap_or(0)
        })
        .collect()
}

fn merge_table_header_rows(header_rows: &[ExpandedTableRow]) -> Vec<String> {
    if header_rows.is_empty() {
        return Vec::new();
    }
    if header_rows.len() == 1 {
        return header_rows[0].cells_html.clone();
    }
    let max_cols = header_rows.iter().map(|r| r.cells_html.len()).max().unwrap_or(0);
    (0..max_cols)
        .map(|col_idx| {
            let mut seen = HashSet::new();
            let mut parts = Vec::new();
            for row in header_rows {
                if let Some(cell) = row.cells_html.get(col_idx)
                    && !cell.trim().is_empty()
                    && seen.insert(cell.as_str())
                {
                    parts.push(cell.as_str());
                }
            }
            parts.join(BR_XHTML)
        })
        .collect()
}

fn find_first_descendant_tag<'a>(nodes: &'a [DomNode], tag: &str) -> Option<&'a DomElement> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == tag {
            return Some(el);
        }
        if let Some(found) = find_first_descendant_tag(&el.children, tag) {
            return Some(found);
        }
    }
    None
}

fn remove_descendant_tag(nodes: &mut Vec<DomNode>, target_tag: &str) {
    nodes.retain_mut(|node| {
        let DomNode::Element(el) = node else {
            return true;
        };
        if el.tag == target_tag {
            return false;
        }
        remove_descendant_tag(&mut el.children, target_tag);
        true
    });
}

fn find_first_anchor_href(nodes: &[DomNode]) -> Option<&str> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "a"
            && let Some(href) = el.attr("href")
        {
            return Some(href);
        }
        if let Some(found) = find_first_anchor_href(&el.children) {
            return Some(found);
        }
    }
    None
}

fn parse_figure_element(figure: &DomElement, ctx: AstWalkCtx<'_>, out: &mut Vec<ArticleBlock>) {
    let is_video_embed = figure.attr("class").is_some_and(|cls| {
        cls.split_whitespace().any(|tok| tok.eq_ignore_ascii_case(VIDEO_EMBED_FIGURE_CLASS))
    });
    let figcaption = find_first_descendant_tag(&figure.children, "figcaption");
    let (explicit_caption, trailing_caption_blocks) = split_figcaption_content(figcaption, ctx);

    let mut without_caption = figure.clone();
    remove_descendant_tag(&mut without_caption.children, "figcaption");

    let mut images = Vec::new();
    collect_parsed_imgs(&without_caption.children, ctx, &mut images);
    let has_composite_blocks = contains_any_tag(&without_caption.children, &COMPOSITE_FIGURE_TAGS);
    if images.is_empty() || has_composite_blocks {
        append_composite_figure_blocks(&without_caption, explicit_caption.as_ref(), ctx, out);
    } else {
        let figure_video_link = if is_video_embed {
            find_first_anchor_href(&without_caption.children)
                .or_else(|| figcaption.and_then(|fc| find_first_anchor_href(&fc.children)))
                .and_then(|href| resolve_safe_public_http_href_with_url(href, ctx.base_url))
        } else {
            None
        };
        append_simple_figure_images(
            images,
            &without_caption,
            explicit_caption.as_ref(),
            is_video_embed,
            figure_video_link.as_deref(),
            out,
        );
    }
    out.extend(trailing_caption_blocks);
}

fn append_simple_figure_images(
    images: Vec<ArticleBlock>,
    without_caption: &DomElement,
    explicit_caption: Option<&NormalizedInlineContent>,
    is_video_embed: bool,
    figure_video_link: Option<&str>,
    out: &mut Vec<ArticleBlock>,
) {
    let fallback_caption = if explicit_caption.is_none() {
        let norm = normalize_dom_inline_content(without_caption, false);
        (!norm.plain_text.is_empty()).then_some(norm)
    } else {
        None
    };
    let effective = explicit_caption.or(fallback_caption.as_ref());
    let last_idx = images.len().saturating_sub(1);
    for (index, block) in images.into_iter().enumerate() {
        if let ArticleBlock::ImageBlock { url, alt, width, height, link_url, .. } = block {
            let attach = index == last_idx;
            out.push(ArticleBlock::ImageBlock {
                url,
                alt,
                caption_html: if attach { effective.map(|c| c.html.clone()) } else { None },
                caption_plain_text: if attach {
                    effective.map(|c| c.plain_text.clone())
                } else {
                    None
                },
                width,
                height,
                link_url: link_url.or_else(|| figure_video_link.map(str::to_owned)),
                is_video_embed,
            });
        }
    }
}

fn split_figcaption_content(
    figcaption: Option<&DomElement>,
    ctx: AstWalkCtx<'_>,
) -> (Option<NormalizedInlineContent>, Vec<ArticleBlock>) {
    let Some(fc) = figcaption else {
        return (None, Vec::new());
    };
    if !contains_any_tag(&fc.children, &COMPOSITE_FIGURE_TAGS) {
        let caption = normalize_dom_inline_content(fc, false);
        let opt = (!caption.plain_text.is_empty()).then_some(caption);
        return (opt, Vec::new());
    }
    let mut caption_nodes = Vec::new();
    let mut remainder_nodes = Vec::new();
    let mut in_remainder = false;
    let mut has_caption = false;
    for node in &fc.children {
        if !in_remainder && should_break_figcaption(node, has_caption) {
            in_remainder = true;
        }
        if in_remainder {
            remainder_nodes.push(node.clone());
        } else {
            if !has_caption && has_visible_dom_text(std::slice::from_ref(node)) {
                has_caption = true;
            }
            caption_nodes.push(node.clone());
        }
    }
    let norm = normalize_dom_nodes_inline_content(&caption_nodes, false);
    let caption = (!norm.plain_text.is_empty()).then_some(norm);
    let mut trailing_blocks = Vec::new();
    walk_dom_nodes(&remainder_nodes, ctx, &mut trailing_blocks, None);
    (caption, trailing_blocks)
}

fn should_break_figcaption(node: &DomNode, has_caption_already: bool) -> bool {
    let DomNode::Element(el) = node else {
        return false;
    };
    contains_any_tag(&el.children, &COMPOSITE_FIGURE_TAGS)
        || COMPOSITE_CAPTION_BREAK_TAGS.contains(&el.tag.as_str())
        || (el.tag == "p" && has_caption_already)
}

fn append_composite_figure_blocks(
    without_caption: &DomElement,
    explicit_caption: Option<&NormalizedInlineContent>,
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
) {
    let mut figure_blocks = Vec::new();
    walk_dom_nodes(&without_caption.children, ctx, &mut figure_blocks, None);
    if figure_blocks.is_empty() {
        if let Some(cap) = explicit_caption {
            out.push(italic_caption_paragraph(&cap.html));
        }
    } else {
        if let Some(cap) = explicit_caption {
            attach_figure_caption(&mut figure_blocks, cap);
        }
        out.extend(figure_blocks);
    }
}

fn italic_caption_paragraph(caption_html: &str) -> ArticleBlock {
    ArticleBlock::Paragraph { html: format!("<em>{caption_html}</em>") }
}

fn attach_figure_caption(blocks: &mut Vec<ArticleBlock>, caption: &NormalizedInlineContent) {
    let Some(last) = blocks.last_mut() else {
        return;
    };
    match last {
        ArticleBlock::ImageBlock { caption_html, caption_plain_text, .. }
            if caption_html.is_none() =>
        {
            *caption_html = Some(caption.html.clone());
            *caption_plain_text = Some(caption.plain_text.clone());
        }
        ArticleBlock::Blockquote { attribution_html, .. } if attribution_html.is_none() => {
            *attribution_html = Some(caption.html.clone());
        }
        _ => {
            blocks.push(italic_caption_paragraph(&caption.html));
        }
    }
}

fn flush_inline_node_refs(
    nodes: &[&DomNode],
    ctx: AstWalkCtx<'_>,
    out: &mut Vec<ArticleBlock>,
    split_double_br: bool,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    if nodes.is_empty() {
        return;
    }
    let mut buffer: Vec<DomNode> = Vec::new();
    for &node in nodes {
        match node {
            DomNode::Element(el) if el.tag == "img" => {
                flush_inline_scratch_buffer(
                    &mut buffer,
                    out,
                    split_double_br,
                    anchor_block_indices,
                );
                if let Some(img_block) = parse_img_element(el, ctx) {
                    let block_idx = out.len();
                    out.push(img_block);
                    register_anchor_id(el.attr("id"), block_idx, anchor_block_indices);
                }
            }
            DomNode::Element(el) if contains_any_tag(&el.children, &["img"]) => {
                let mut images = Vec::new();
                collect_parsed_imgs(&el.children, ctx, &mut images);
                if has_visible_dom_text(&el.children) {
                    let mut text_clone = el.clone();
                    remove_descendant_tag(&mut text_clone.children, "img");
                    buffer.push(DomNode::Element(text_clone));
                }
                flush_inline_scratch_buffer(
                    &mut buffer,
                    out,
                    split_double_br,
                    anchor_block_indices,
                );
                out.extend(images);
            }
            _ => buffer.push(node.clone()),
        }
    }
    flush_inline_scratch_buffer(&mut buffer, out, split_double_br, anchor_block_indices);
}

fn flush_inline_scratch_buffer(
    buffer: &mut Vec<DomNode>,
    out: &mut Vec<ArticleBlock>,
    split_double_br: bool,
    anchor_block_indices: &mut Option<&mut HashMap<String, u32>>,
) {
    if buffer.is_empty() {
        return;
    }
    if split_double_br {
        for para in normalize_dom_nodes_inline_paragraphs(buffer) {
            let block_idx = out.len();
            out.push(ArticleBlock::Paragraph { html: para.html });
            for id in &para.anchor_ids {
                register_anchor_id(Some(id.as_str()), block_idx, anchor_block_indices);
            }
        }
        buffer.clear();
    } else {
        let normalized = normalize_dom_nodes_inline_content(buffer, false).html;
        buffer.clear();
        if has_visible_html_text(&normalized) {
            out.push(ArticleBlock::Paragraph { html: normalized });
        }
    }
}

fn collect_parsed_imgs(nodes: &[DomNode], ctx: AstWalkCtx<'_>, out: &mut Vec<ArticleBlock>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "img" {
            if let Some(img_block) = parse_img_element(el, ctx) {
                out.push(img_block);
            }
        } else {
            collect_parsed_imgs(&el.children, ctx, out);
        }
    }
}

fn parse_img_element(img: &DomElement, ctx: AstWalkCtx<'_>) -> Option<ArticleBlock> {
    let valid = validate_article_img_element(img, ctx.base_url, ctx.allow_epub_internal)?;
    Some(ArticleBlock::ImageBlock {
        url: valid.url,
        alt: valid.alt,
        caption_html: None,
        caption_plain_text: None,
        width: valid.width,
        height: valid.height,
        link_url: None,
        is_video_embed: false,
    })
}
