use std::{
    collections::HashMap,
    io::{Read, Seek},
};

use quick_xml::{Reader, events::Event};

use super::{
    EpubError, EpubLandmarks, EpubTocEntry,
    archive::{
        EpubArchive, MAX_EPUB_FALLBACK_TOC_HEAD_BYTES, MAX_EPUB_FALLBACK_TOC_TOTAL_BYTES,
        MAX_EPUB_TOC_DEPTH, MAX_EPUB_TOC_ENTRIES, MAX_EPUB_XML_ENTRY_BYTES, resolve_epub_href,
    },
    opf::ParsedOpf,
};
use crate::{
    document_meta::collapse_whitespace,
    html::{
        dom::{DomElement, DomNode, parse_html_document},
        policy::normalize_prose_id,
    },
    http_body::decode_xml_or_text_prefix_owned,
    xml_util::{decode_entity, decode_text, doctype_contains_external_entity, find_non_empty_attr},
};

pub(super) fn parse_toc_and_landmarks<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    opf: &ParsedOpf,
) -> Result<(Vec<EpubTocEntry>, EpubLandmarks), EpubError> {
    let guide_landmarks = EpubLandmarks {
        bodymatter_spine_index: opf
            .guide_bodymatter_path
            .as_deref()
            .and_then(|p| opf.spine_index_for_path(p)),
        toc_spine_index: opf.guide_toc_path.as_deref().and_then(|p| opf.spine_index_for_path(p)),
        cover_spine_index: opf
            .guide_cover_path
            .as_deref()
            .and_then(|p| opf.spine_index_for_path(p)),
    };

    let mut landmarks = guide_landmarks;

    // 1. Prefer EPUB 3 Navigation Document (`properties="nav"`). Propagate security/size errors
    // instead of swallowing them; only fall back when the nav entry is missing.
    if let Some(ref nav_path) = opf.nav_path {
        match archive.read_text_bounded(
            nav_path,
            MAX_EPUB_XML_ENTRY_BYTES,
            Some("application/xhtml+xml"),
        ) {
            Ok(nav_html) => {
                let (nav_toc, nav_landmarks) = parse_epub3_nav(&nav_html, nav_path, opf);
                // Per EPUB 3 spec, Nav landmarks take precedence over deprecated EPUB 2 `<guide>`.
                if nav_landmarks.bodymatter_spine_index.is_some() {
                    landmarks.bodymatter_spine_index = nav_landmarks.bodymatter_spine_index;
                }
                if nav_landmarks.toc_spine_index.is_some() {
                    landmarks.toc_spine_index = nav_landmarks.toc_spine_index;
                }
                if nav_landmarks.cover_spine_index.is_some() {
                    landmarks.cover_spine_index = nav_landmarks.cover_spine_index;
                }
                if !nav_toc.is_empty() {
                    return Ok((nav_toc, landmarks));
                }
            }
            Err(EpubError::MissingEntry(_)) => {}
            Err(err) => return Err(err),
        }
    }

    // 2. Fallback to EPUB 2 NCX (`toc.ncx`).
    if let Some(ref ncx_path) = opf.ncx_path {
        match archive.read_text_bounded(
            ncx_path,
            MAX_EPUB_XML_ENTRY_BYTES,
            Some("application/x-dtbncx+xml"),
        ) {
            Ok(ncx_xml) => {
                let ncx_toc = parse_epub2_ncx(&ncx_xml, ncx_path, opf)?;
                if !ncx_toc.is_empty() {
                    return Ok((ncx_toc, landmarks));
                }
            }
            Err(EpubError::MissingEntry(_)) => {}
            Err(err) => return Err(err),
        }
    }

    // 3. Synthesize a flat TOC from linear spine items using a strict head + cumulative budget.
    let fallback = synthesize_spine_toc(archive, opf);
    Ok((fallback, landmarks))
}

fn parse_epub3_nav(
    nav_html: &str,
    nav_path: &str,
    opf: &ParsedOpf,
) -> (Vec<EpubTocEntry>, EpubLandmarks) {
    let doc = parse_html_document(nav_html);
    let mut toc_nav: Option<&DomElement> = None;
    let mut landmarks_nav: Option<&DomElement> = None;
    let mut first_list_nav: Option<&DomElement> = None;

    find_nav_elements(&doc.nodes, &mut toc_nav, &mut landmarks_nav, &mut first_list_nav);

    let mut toc = Vec::new();
    if let Some(nav) = toc_nav.or(first_list_nav) {
        let mut root_lists = Vec::new();
        collect_top_level_lists(&nav.children, &mut root_lists);
        for list in root_lists {
            collect_nav_list_items(list, nav_path, opf, None, 0, &mut toc);
        }
    }

    let mut landmarks = EpubLandmarks::default();
    if let Some(lm_nav) = landmarks_nav {
        collect_nav_landmarks(&lm_nav.children, nav_path, opf, &mut landmarks);
    }

    (toc, landmarks)
}

fn find_nav_elements<'a>(
    nodes: &'a [DomNode],
    toc_nav: &mut Option<&'a DomElement>,
    landmarks_nav: &mut Option<&'a DomElement>,
    first_list_nav: &mut Option<&'a DomElement>,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "nav" {
            let epub_type = el.attr("epub:type").or_else(|| el.attr("type")).unwrap_or("");
            let role = el.attr("role").unwrap_or("");
            let has_toc_token = epub_type.split_whitespace().any(|t| t.eq_ignore_ascii_case("toc"))
                || role.split_whitespace().any(|t| t.eq_ignore_ascii_case("doc-toc"));
            let has_landmarks_token =
                epub_type.split_whitespace().any(|t| t.eq_ignore_ascii_case("landmarks"))
                    || role.split_whitespace().any(|t| t.eq_ignore_ascii_case("doc-landmarks"));

            if has_toc_token && toc_nav.is_none() {
                *toc_nav = Some(el);
            } else if has_landmarks_token && landmarks_nav.is_none() {
                *landmarks_nav = Some(el);
            } else if first_list_nav.is_none() && contains_descendant_list(&el.children) {
                *first_list_nav = Some(el);
            }
        }
        find_nav_elements(&el.children, toc_nav, landmarks_nav, first_list_nav);
    }
}

fn contains_descendant_list(nodes: &[DomNode]) -> bool {
    nodes.iter().any(|node| {
        let DomNode::Element(el) = node else {
            return false;
        };
        matches!(el.tag.as_str(), "ol" | "ul") || contains_descendant_list(&el.children)
    })
}

/// Finds outermost `<ol>`/`<ul>` descendants (even if wrapped in `<div>`/`<section>`) without
/// descending into nested lists.
fn collect_top_level_lists<'a>(nodes: &'a [DomNode], out: &mut Vec<&'a DomElement>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if matches!(el.tag.as_str(), "ol" | "ul") {
            out.push(el);
        } else if !matches!(el.tag.as_str(), "script" | "style" | "svg") {
            collect_top_level_lists(&el.children, out);
        }
    }
}

/// Extracts `(label, optional_href)` from the non-list descendants of a nav `<li>`, always
/// preferring the first non-empty `<a>` over `<span>` / fallback text (handling patterns such as
/// `<li><span><a href="...">Ch</a></span></li>`, `<li><span>1.</span> <a href="...">Intro</a></li>`,
/// and `<li><p><a href="...">Ch</a></p></li>`).
fn extract_nav_li_label_and_href(li: &DomElement) -> (Option<String>, Option<String>) {
    if let Some((label, href)) = find_first_anchor_outside_lists(&li.children) {
        return (Some(label), href);
    }
    let fallback = collect_text_outside_lists(&li.children);
    let clean = collapse_whitespace(&fallback);
    ((!clean.is_empty()).then_some(clean), None)
}

fn find_first_anchor_outside_lists(nodes: &[DomNode]) -> Option<(String, Option<String>)> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if matches!(el.tag.as_str(), "ol" | "ul" | "script" | "style" | "svg") {
            continue;
        }
        if el.tag == "a" {
            let txt = collapse_whitespace(&el.plain_text());
            if !txt.is_empty() {
                return Some((txt, el.attr("href").map(str::to_owned)));
            }
        }
        if let Some(found) = find_first_anchor_outside_lists(&el.children) {
            return Some(found);
        }
    }
    None
}

fn collect_text_outside_lists(nodes: &[DomNode]) -> String {
    let mut out = String::new();
    for node in nodes {
        match node {
            DomNode::Text(t) => out.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if !matches!(el.tag.as_str(), "ol" | "ul" | "script" | "style" | "svg") {
                    out.push_str(&collect_text_outside_lists(&el.children));
                }
            }
        }
    }
    out
}

fn collect_nav_list_items(
    list_el: &DomElement,
    nav_path: &str,
    opf: &ParsedOpf,
    parent_index: Option<u32>,
    depth: usize,
    out: &mut Vec<EpubTocEntry>,
) {
    if depth >= MAX_EPUB_TOC_DEPTH || out.len() >= MAX_EPUB_TOC_ENTRIES {
        return;
    }
    for child in &list_el.children {
        if out.len() >= MAX_EPUB_TOC_ENTRIES {
            break;
        }
        let DomNode::Element(li) = child else {
            continue;
        };
        if li.tag != "li" {
            continue;
        }

        let (label, raw_href) = extract_nav_li_label_and_href(li);
        let mut nested_lists = Vec::new();
        collect_top_level_lists(&li.children, &mut nested_lists);

        let (next_parent, next_depth) = label.map_or((parent_index, depth), |entry_label| {
            let (href, spine_index, fragment) =
                resolve_toc_target(raw_href.as_deref(), nav_path, opf);
            let idx = u32::try_from(out.len()).unwrap_or(u32::MAX);
            out.push(EpubTocEntry {
                index: idx,
                parent_index,
                depth: u32::try_from(depth).unwrap_or(u32::MAX),
                label: entry_label,
                href,
                spine_index,
                fragment,
            });
            (Some(idx), depth + 1)
        });

        for nested in nested_lists {
            collect_nav_list_items(nested, nav_path, opf, next_parent, next_depth, out);
        }
    }
}

fn collect_nav_landmarks(
    nodes: &[DomNode],
    nav_path: &str,
    opf: &ParsedOpf,
    out: &mut EpubLandmarks,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "a"
            && let Some(raw_href) = el.attr("href")
            && let Some(epub_type) = el.attr("epub:type").or_else(|| el.attr("type"))
            && let Some((resolved_path, _)) = resolve_epub_href(nav_path, raw_href)
            && let Some(spine_idx) = opf.spine_index_for_path(&resolved_path)
        {
            for tok in epub_type.split_whitespace() {
                if tok.eq_ignore_ascii_case("bodymatter") && out.bodymatter_spine_index.is_none() {
                    out.bodymatter_spine_index = Some(spine_idx);
                } else if tok.eq_ignore_ascii_case("toc") && out.toc_spine_index.is_none() {
                    out.toc_spine_index = Some(spine_idx);
                } else if tok.eq_ignore_ascii_case("cover") && out.cover_spine_index.is_none() {
                    out.cover_spine_index = Some(spine_idx);
                }
            }
        }
        collect_nav_landmarks(&el.children, nav_path, opf, out);
    }
}

struct NcxNavFrame {
    parent_index: Option<u32>,
    effective_depth: usize,
    emitted_index: Option<u32>,
    label: String,
    src: Option<String>,
}

struct NcxParserState {
    in_nav_map: bool,
    in_nav_label: bool,
    in_text: bool,
    stack: Vec<NcxNavFrame>,
}

impl NcxParserState {
    fn handle_start(
        &mut self,
        tag: &quick_xml::events::BytesStart<'_>,
        ncx_path: &str,
        opf: &ParsedOpf,
        out: &mut Vec<EpubTocEntry>,
    ) {
        let local = tag.local_name().as_ref().to_ascii_lowercase();
        match local.as_str() {
            "navmap" => self.in_nav_map = true,
            "navpoint" if self.in_nav_map => {
                if let Some(parent) = self.stack.last_mut() {
                    flush_ncx_frame(parent, ncx_path, opf, out);
                }
                let (parent_index, effective_depth) = self.stack.last().map_or((None, 0), |p| {
                    p.emitted_index.map_or((p.parent_index, p.effective_depth), |idx| {
                        (Some(idx), p.effective_depth + 1)
                    })
                });
                self.stack.push(NcxNavFrame {
                    parent_index,
                    effective_depth,
                    emitted_index: None,
                    label: String::new(),
                    src: None,
                });
            }
            "navlabel" if !self.stack.is_empty() => {
                self.in_nav_label = true;
                if let Some(frame) = self.stack.last_mut()
                    && !frame.label.is_empty()
                {
                    frame.label.push(' ');
                }
            }
            "text" if self.in_nav_label => self.in_text = true,
            "content" => self.record_content_src(tag),
            _ => {}
        }
    }

    fn record_content_src(&mut self, tag: &quick_xml::events::BytesStart<'_>) {
        if let Some(frame) = self.stack.last_mut()
            && frame.src.is_none()
        {
            frame.src = find_non_empty_attr(tag, "src");
        }
    }
}

fn parse_epub2_ncx(
    xml: &str,
    ncx_path: &str,
    opf: &ParsedOpf,
) -> Result<Vec<EpubTocEntry>, EpubError> {
    let mut reader = Reader::from_str(xml);
    let mut state = NcxParserState {
        in_nav_map: false,
        in_nav_label: false,
        in_text: false,
        stack: Vec::new(),
    };
    let mut out: Vec<EpubTocEntry> = Vec::new();

    loop {
        match reader.read_event() {
            Ok(Event::DocType(dt)) => {
                if doctype_contains_external_entity(dt.as_ref()) {
                    return Err(EpubError::ExternalDtdBlocked);
                }
            }
            Ok(Event::Start(ref tag)) => state.handle_start(tag, ncx_path, opf, &mut out),
            Ok(Event::Empty(ref tag))
                if tag.local_name().as_ref().eq_ignore_ascii_case("content") =>
            {
                state.record_content_src(tag);
            }
            Ok(Event::Text(ref text)) if state.in_text => {
                if let Some(frame) = state.stack.last_mut() {
                    frame.label.push_str(&decode_text(text));
                }
            }
            Ok(Event::CData(ref cdata)) if state.in_text => {
                if let Some(frame) = state.stack.last_mut() {
                    frame.label.push_str(cdata.as_ref());
                }
            }
            Ok(Event::GeneralRef(ref entity)) if state.in_text => {
                if let Some(frame) = state.stack.last_mut() {
                    frame.label.push_str(&decode_entity(entity));
                }
            }
            Ok(Event::End(ref tag)) => {
                match tag.local_name().as_ref().to_ascii_lowercase().as_str() {
                    "text" => state.in_text = false,
                    "navlabel" => {
                        state.in_text = false;
                        state.in_nav_label = false;
                    }
                    "navpoint" => {
                        if let Some(mut frame) = state.stack.pop() {
                            flush_ncx_frame(&mut frame, ncx_path, opf, &mut out);
                        }
                    }
                    "navmap" => state.in_nav_map = false,
                    _ => {}
                }
            }
            Ok(Event::Eof) => break,
            Err(err) => {
                return Err(EpubError::MalformedXml {
                    path: ncx_path.to_owned(),
                    message: err.to_string(),
                });
            }
            _ => {}
        }
    }

    Ok(out)
}

fn flush_ncx_frame(
    frame: &mut NcxNavFrame,
    ncx_path: &str,
    opf: &ParsedOpf,
    out: &mut Vec<EpubTocEntry>,
) {
    if frame.emitted_index.is_some()
        || frame.effective_depth >= MAX_EPUB_TOC_DEPTH
        || out.len() >= MAX_EPUB_TOC_ENTRIES
    {
        return;
    }
    let clean_label = collapse_whitespace(&frame.label);
    if clean_label.is_empty() {
        return;
    }
    let (href, spine_index, fragment) = resolve_toc_target(frame.src.as_deref(), ncx_path, opf);
    let idx = u32::try_from(out.len()).unwrap_or(u32::MAX);
    out.push(EpubTocEntry {
        index: idx,
        parent_index: frame.parent_index,
        depth: u32::try_from(frame.effective_depth).unwrap_or(u32::MAX),
        label: clean_label,
        href,
        spine_index,
        fragment,
    });
    frame.emitted_index = Some(idx);
}

fn resolve_toc_target(
    raw_href: Option<&str>,
    base_doc_path: &str,
    opf: &ParsedOpf,
) -> (Option<String>, Option<u32>, Option<String>) {
    let Some(raw) = raw_href.map(str::trim).filter(|s| !s.is_empty()) else {
        return (None, None, None);
    };
    let Some((path, raw_frag)) = resolve_epub_href(base_doc_path, raw) else {
        return (None, None, None);
    };
    let spine_index = opf.spine_index_for_path(&path);
    let fragment =
        raw_frag.as_deref().and_then(normalize_prose_id).map(std::borrow::Cow::into_owned);
    (Some(path), spine_index, fragment)
}

fn synthesize_spine_toc<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    opf: &ParsedOpf,
) -> Vec<EpubTocEntry> {
    let mut out = Vec::new();
    let mut remaining_budget = MAX_EPUB_FALLBACK_TOC_TOTAL_BYTES;
    let mut title_cache: HashMap<String, Option<String>> = HashMap::new();

    for item in &opf.spine {
        if !item.linear || out.len() >= MAX_EPUB_TOC_ENTRIES {
            continue;
        }
        let is_raster =
            opf.manifest_entry(&item.path).is_some_and(|m| m.raster_image_media_type().is_some());

        let detected_title = if is_raster {
            None
        } else if let Some(cached) = title_cache.get(&item.path) {
            cached.clone()
        } else if remaining_budget > 0 {
            let found = archive
                .read_entry_prefix_with_budget(
                    &item.path,
                    MAX_EPUB_FALLBACK_TOC_HEAD_BYTES,
                    &mut remaining_budget,
                )
                .ok()
                .filter(|bytes| !bytes.is_empty())
                .and_then(|bytes| {
                    let html = decode_xml_or_text_prefix_owned(bytes, Some(&item.media_type));
                    let doc = parse_html_document(&html);
                    extract_chapter_title_from_nodes(&doc.nodes)
                });
            title_cache.insert(item.path.clone(), found.clone());
            found
        } else {
            None
        };

        let label = detected_title.unwrap_or_else(|| format!("Section {}", item.index + 1));
        let idx = u32::try_from(out.len()).unwrap_or(u32::MAX);
        out.push(EpubTocEntry {
            index: idx,
            parent_index: None,
            depth: 0,
            label,
            href: Some(item.path.clone()),
            spine_index: Some(item.index),
            fragment: None,
        });
    }
    out
}

/// Extracts a human-readable chapter title from an already-parsed document's first visible
/// heading (`<h1>`–`<h3>`) or `<head><title>` element (never `<svg><title>`).
#[must_use]
pub(super) fn extract_chapter_title_from_nodes(nodes: &[DomNode]) -> Option<String> {
    find_first_heading_text(nodes).or_else(|| find_head_title_text(nodes))
}

fn find_first_heading_text(nodes: &[DomNode]) -> Option<String> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.has_attr("hidden")
            || matches!(
                el.tag.as_str(),
                "head" | "script" | "style" | "svg" | "noscript" | "iframe" | "template"
            )
        {
            continue;
        }
        if matches!(el.tag.as_str(), "h1" | "h2" | "h3") {
            let clean = collapse_whitespace(&el.plain_text());
            if !clean.is_empty() {
                return Some(clean);
            }
        }
        if let Some(found) = find_first_heading_text(&el.children) {
            return Some(found);
        }
    }
    None
}

fn find_head_title_text(nodes: &[DomNode]) -> Option<String> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "head" {
            return find_direct_title_in_head(&el.children);
        }
        if el.tag == "html"
            && let Some(found) = find_head_title_text(&el.children)
        {
            return Some(found);
        }
    }
    None
}

fn find_direct_title_in_head(nodes: &[DomNode]) -> Option<String> {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "title" {
            let clean = collapse_whitespace(&el.plain_text());
            if !clean.is_empty() {
                return Some(clean);
            }
        }
    }
    None
}
