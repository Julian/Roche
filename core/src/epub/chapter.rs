use std::{
    borrow::Cow,
    collections::HashMap,
    io::{Read, Seek},
};

use percent_encoding::percent_decode_str;

use super::{
    EPUB_ASSET_SCHEME, EpubChapterRenderOptions, EpubError, EpubRenderedChapter, EpubSearchMatch,
    archive::{
        EpubArchive, MAX_EPUB_CHAPTER_BYTES, MAX_EPUB_CHAPTER_STYLESHEETS,
        MAX_EPUB_SEARCH_QUERY_BYTES, MAX_EPUB_STYLESHEET_BYTES, MAX_EPUB_TOTAL_SCAN_BYTES,
        encode_epub_archive_path, normalize_raster_image_media_type, resolve_epub_href,
    },
    format_epub_spine_href,
    opf::ParsedOpf,
    toc::extract_chapter_title_from_nodes,
};
use crate::{
    document_meta::{collapse_whitespace, strip_prefix_ignore_ascii_case},
    html::{
        HtmlSanitizer,
        dom::{DomElement, DomNode, extract_plain_text, parse_html_document, serialize_nodes},
        policy::{
            PLAIN_TEXT_SKIP_TAGS, normalize_prose_id, parse_non_negative_html_pixel_dimension,
        },
        reader::{
            CodeHighlightHook, estimate_reading_minutes_for_words, harden_epub_dom_nodes,
            resolve_safe_anchor_href,
        },
        semantic::{
            PreprocessDomOptions, TypographicFlags, parse_css_stylesheet_into,
            parse_stylesheet_typographic_rules_from_dom, preprocess_parsed_dom_nodes,
        },
    },
    url_guard::{has_ascii_control_byte, sanitize_public_http_href},
};

const SEARCH_SNIPPET_RADIUS_CHARS: usize = 80;
const MAX_SEARCH_MATCHES_HARD_CAP: usize = 500;

/// Validates a caller-supplied `asset_url_prefix` (either a safe same-origin absolute path like
/// `/api/v1/media/123/epub-asset/` or a public `http(s)://` URL prefix) and guarantees it ends
/// with `/`.
fn validate_asset_url_prefix(raw: &str) -> Result<String, EpubError> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.contains("..")
        || trimmed.contains('\\')
        || has_ascii_control_byte(trimmed)
        || trimmed
            .bytes()
            .any(|b| b <= 0x20 || matches!(b, b'"' | b'\'' | b'<' | b'>' | b'&' | b'?' | b'#'))
    {
        return Err(EpubError::InvalidPath(raw.to_owned()));
    }
    let allowed = (trimmed.starts_with('/') && !trimmed.starts_with("//"))
        || sanitize_public_http_href(trimmed).is_some();
    if !allowed {
        return Err(EpubError::InvalidPath(raw.to_owned()));
    }
    Ok(if trimmed.ends_with('/') { trimmed.to_owned() } else { format!("{trimmed}/") })
}

pub(super) fn render_chapter_from_archive<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    opf: &ParsedOpf,
    spine_index: u32,
    options: &EpubChapterRenderOptions,
    highlight_code: Option<CodeHighlightHook<'_>>,
) -> Result<EpubRenderedChapter, EpubError> {
    let validated_prefix =
        options.asset_url_prefix.as_deref().map(validate_asset_url_prefix).transpose()?;

    let count = u32::try_from(opf.spine.len()).unwrap_or(u32::MAX);
    let idx = usize::try_from(spine_index)
        .map_err(|_| EpubError::InvalidSpineIndex { index: spine_index, count })?;
    let spine_item =
        opf.spine.get(idx).ok_or(EpubError::InvalidSpineIndex { index: spine_index, count })?;
    let chapter_path = spine_item.path.clone();
    let media_type = spine_item.media_type.clone();

    // Fixed-layout / manga EPUBs can list raster image pages directly in `<spine>`.
    if normalize_raster_image_media_type(Some(&media_type), &chapter_path).is_some() {
        if !archive.contains_path(&chapter_path) {
            return Err(EpubError::MissingEntry(chapter_path));
        }
        let encoded = encode_epub_archive_path(&chapter_path);
        let raw_figure =
            format!("<figure><img src=\"{EPUB_ASSET_SCHEME}{encoded}\" alt=\"\"></figure>");
        let clean_html =
            HtmlSanitizer::sanitize_epub_chapter_html(&raw_figure, validated_prefix, false);
        return Ok(EpubRenderedChapter {
            spine_index,
            path: chapter_path,
            title: None,
            html: clean_html,
            plain_char_count: 0,
            word_count: 0,
            reading_minutes: None,
        });
    }

    let raw_html =
        archive.read_text_bounded(&chapter_path, MAX_EPUB_CHAPTER_BYTES, Some(&media_type))?;
    let doc = parse_html_document(&raw_html);
    let title = extract_chapter_title_from_nodes(&doc.nodes);
    let mut css_cache = HashMap::new();
    let css_rules =
        load_merged_chapter_css_rules(archive, &chapter_path, &doc, &mut css_cache, None);

    let mut body_nodes = doc.into_body_children();
    unwrap_svg_cover_images(&mut body_nodes);
    promote_legacy_anchor_ids(&mut body_nodes);
    rewrite_epub_dom_links_and_images(&mut body_nodes, &chapter_path, spine_index, archive, opf);

    let preprocessed_nodes = preprocess_parsed_dom_nodes(
        body_nodes,
        &css_rules,
        None,
        PreprocessDomOptions {
            extract_article: false,
            rewrite_video_embeds: false,
            preserve_epub_anchor_classes: true,
            ..PreprocessDomOptions::default()
        },
    );

    let allow_highlight_spans = highlight_code.is_some();
    let hardened_nodes = harden_epub_dom_nodes(preprocessed_nodes, highlight_code);

    let plain = extract_plain_text(&hardened_nodes, &PLAIN_TEXT_SKIP_TAGS);
    let plain_char_count = u32::try_from(plain.chars().count()).unwrap_or(u32::MAX);
    let word_count_usize = plain.split_whitespace().count();
    let word_count = u32::try_from(word_count_usize).unwrap_or(u32::MAX);
    let reading_minutes = estimate_reading_minutes_for_words(word_count_usize);

    let mut serialized = String::with_capacity(raw_html.len().min(65_536));
    serialize_nodes(&hardened_nodes, &mut serialized);
    let clean_html = HtmlSanitizer::sanitize_epub_chapter_html(
        &serialized,
        validated_prefix,
        allow_highlight_spans,
    );

    Ok(EpubRenderedChapter {
        spine_index,
        path: chapter_path,
        title,
        html: clean_html,
        plain_char_count,
        word_count,
        reading_minutes,
    })
}

type CssRuleCache = HashMap<String, HashMap<String, TypographicFlags>>;

fn load_merged_chapter_css_rules<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    chapter_path: &str,
    doc: &crate::html::dom::ParsedHtmlDocument,
    css_cache: &mut CssRuleCache,
    remaining_budget: Option<&mut usize>,
) -> HashMap<String, TypographicFlags> {
    let mut rules = load_linked_stylesheet_rules(
        archive,
        chapter_path,
        &doc.nodes,
        css_cache,
        remaining_budget,
    );
    for (cls, inline_flags) in parse_stylesheet_typographic_rules_from_dom(doc) {
        rules
            .entry(cls)
            .and_modify(|existing| existing.merge_over(inline_flags))
            .or_insert(inline_flags);
    }
    rules
}

fn load_linked_stylesheet_rules<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    chapter_path: &str,
    nodes: &[DomNode],
    css_cache: &mut CssRuleCache,
    mut remaining_budget: Option<&mut usize>,
) -> HashMap<String, TypographicFlags> {
    let mut hrefs = Vec::new();
    collect_stylesheet_hrefs(nodes, &mut hrefs);
    let mut rules = HashMap::new();
    for raw_href in hrefs.into_iter().take(MAX_EPUB_CHAPTER_STYLESHEETS) {
        let Some((css_path, _)) = resolve_epub_href(chapter_path, &raw_href) else {
            continue;
        };
        let sheet_rules = if let Some(cached) = css_cache.get(&css_path) {
            cached
        } else {
            let mut parsed = HashMap::new();
            let css_res = match remaining_budget.as_deref_mut() {
                Some(budget) if *budget > 0 => archive.read_text_with_budget(
                    &css_path,
                    MAX_EPUB_STYLESHEET_BYTES,
                    budget,
                    Some("text/css"),
                ),
                Some(_) => Err(EpubError::EntryTooLarge {
                    path: css_path.clone(),
                    max_bytes: MAX_EPUB_STYLESHEET_BYTES as u64,
                }),
                None => archive.read_text_bounded(
                    &css_path,
                    MAX_EPUB_STYLESHEET_BYTES,
                    Some("text/css"),
                ),
            };
            if let Ok(css_text) = css_res {
                parse_css_stylesheet_into(&css_text, &mut parsed);
            }
            css_cache.entry(css_path.clone()).or_insert(parsed)
        };
        for (cls, flags) in sheet_rules {
            rules
                .entry(cls.clone())
                .and_modify(|existing: &mut TypographicFlags| existing.merge_over(*flags))
                .or_insert(*flags);
        }
    }
    rules
}

fn collect_stylesheet_hrefs(nodes: &[DomNode], out: &mut Vec<String>) {
    for node in nodes {
        if out.len() >= MAX_EPUB_CHAPTER_STYLESHEETS {
            return;
        }
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "link"
            && is_active_screen_stylesheet(el)
            && let Some(href) = el.attr("href").map(str::trim).filter(|s| !s.is_empty())
        {
            out.push(href.to_owned());
            if out.len() >= MAX_EPUB_CHAPTER_STYLESHEETS {
                return;
            }
        }
        if !matches!(el.tag.as_str(), "body" | "svg" | "script" | "style") {
            collect_stylesheet_hrefs(&el.children, out);
        }
    }
}

fn is_active_screen_stylesheet(link_el: &DomElement) -> bool {
    let Some(rel) = link_el.attr("rel") else {
        return false;
    };
    let mut has_stylesheet = false;
    for tok in rel.split_whitespace() {
        if tok.eq_ignore_ascii_case("alternate") {
            return false;
        }
        if tok.eq_ignore_ascii_case("stylesheet") {
            has_stylesheet = true;
        }
    }
    if !has_stylesheet {
        return false;
    }
    link_el.attr("media").is_none_or(|media| {
        let lower = media.trim().to_ascii_lowercase();
        lower.is_empty()
            || lower.split(',').any(|query| {
                let q = query.trim();
                q.is_empty()
                    || q == "all"
                    || q == "screen"
                    || q.starts_with("all ")
                    || q.starts_with("screen ")
                    || q.starts_with("only screen")
                    || q.starts_with("only all")
                    || q.starts_with('(')
            })
    })
}

/// Promotes legacy EPUB 2 `<a name="...">` and EPUB 3 `xml:id="..."` targets into `id` when no
/// `id` attribute is already present.
fn promote_legacy_anchor_ids(nodes: &mut [DomNode]) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if !el.has_attr("id") {
            let legacy_id = el
                .attr("xml:id")
                .or_else(|| (el.tag == "a").then(|| el.attr("name")).flatten())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            if let Some(id_val) = legacy_id {
                el.set_attr("id", id_val);
            }
        }
        promote_legacy_anchor_ids(&mut el.children);
    }
}

/// Replaces benign `<svg><image href/xlink:href="..."/></svg>` cover/illustration wrappers with
/// standard `<img>` elements before `PROSE_CLEAN_CONTENT_TAGS` strips `<svg>`.
///
/// Any `<svg>` containing `<script>`, `<foreignobject>`, `<iframe>`, `<object>`, or `<embed>` is
/// left untouched so `ammonia`/clean-content stripping drops it completely.
fn unwrap_svg_cover_images(nodes: &mut Vec<DomNode>) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "svg" {
            if !svg_contains_unsafe_tags(&el.children)
                && let Some(mut img_el) = extract_raster_image_from_svg(&el.children)
            {
                if !img_el.has_attr("id")
                    && let Some(svg_id) = el.attr("id").or_else(|| el.attr("xml:id"))
                {
                    img_el.set_attr("id", svg_id.to_owned());
                }
                *el = img_el;
            }
        } else {
            unwrap_svg_cover_images(&mut el.children);
        }
    }
}

fn svg_contains_unsafe_tags(nodes: &[DomNode]) -> bool {
    nodes.iter().any(|node| {
        let DomNode::Element(el) = node else {
            return false;
        };
        matches!(el.tag.as_str(), "script" | "foreignobject" | "iframe" | "object" | "embed")
            || svg_contains_unsafe_tags(&el.children)
    })
}

fn extract_raster_image_from_svg(nodes: &[DomNode]) -> Option<DomElement> {
    let mut found: Option<DomElement> = None;
    let mut count = 0usize;
    collect_svg_images(nodes, &mut found, &mut count);
    (count == 1).then_some(found).flatten()
}

fn collect_svg_images(nodes: &[DomNode], found: &mut Option<DomElement>, count: &mut usize) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "image" {
            *count += 1;
            if *count == 1
                && let Some(href) = el
                    .attr("href")
                    .or_else(|| el.attr("xlink:href"))
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
            {
                let mut attrs = vec![("src".to_owned(), href.to_owned())];
                if let Some(id) = el.attr("id").or_else(|| el.attr("xml:id")) {
                    attrs.push(("id".to_owned(), id.trim().to_owned()));
                }
                if let Some(alt) = el.attr("alt").or_else(|| el.attr("aria-label")) {
                    attrs.push(("alt".to_owned(), alt.trim().to_owned()));
                }
                if let Some(w) = el.attr("width").and_then(parse_non_negative_html_pixel_dimension)
                {
                    attrs.push(("width".to_owned(), w.to_string()));
                }
                if let Some(h) = el.attr("height").and_then(parse_non_negative_html_pixel_dimension)
                {
                    attrs.push(("height".to_owned(), h.to_string()));
                }
                *found = Some(DomElement { tag: "img".to_owned(), attrs, children: Vec::new() });
            }
        } else {
            collect_svg_images(&el.children, found, count);
        }
    }
}

fn rewrite_epub_dom_links_and_images<R: Read + Seek>(
    nodes: &mut Vec<DomNode>,
    chapter_path: &str,
    current_spine_index: u32,
    archive: &EpubArchive<R>,
    opf: &ParsedOpf,
) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        if el.tag == "img" {
            if let Some(rewritten) = rewrite_epub_img(el, chapter_path, archive, opf) {
                out.push(DomNode::Element(rewritten));
            }
            continue;
        }
        rewrite_epub_dom_links_and_images(
            &mut el.children,
            chapter_path,
            current_spine_index,
            archive,
            opf,
        );
        if el.tag == "a" {
            rewrite_epub_anchor(&mut el, chapter_path, current_spine_index, opf);
        }
        out.push(DomNode::Element(el));
    }
    *nodes = out;
}

fn rewrite_epub_img<R: Read + Seek>(
    mut el: DomElement,
    chapter_path: &str,
    archive: &EpubArchive<R>,
    opf: &ParsedOpf,
) -> Option<DomElement> {
    let raw_src = el.attr("src").map(str::trim).filter(|s| !s.is_empty())?;
    let (resolved_path, _) = resolve_epub_href(chapter_path, raw_src)?;
    if !archive.contains_path(&resolved_path) {
        return None;
    }
    let declared_mt = opf.manifest_entry(&resolved_path).map(|m| m.media_type.as_str());
    normalize_raster_image_media_type(declared_mt, &resolved_path)?;
    let encoded = encode_epub_archive_path(&resolved_path);
    el.set_attr("src", format!("{EPUB_ASSET_SCHEME}{encoded}"));
    if !el.has_attr("alt") {
        el.set_attr("alt", String::new());
    }
    Some(el)
}

fn append_class_token(el: &mut DomElement, token: &str) {
    match el.attr("class").map(str::trim).filter(|s| !s.is_empty()) {
        Some(existing) if existing.split_whitespace().any(|t| t.eq_ignore_ascii_case(token)) => {}
        Some(existing) => el.set_attr("class", format!("{existing} {token}")),
        None => el.set_attr("class", token.to_owned()),
    }
}

fn rewrite_epub_anchor(
    el: &mut DomElement,
    chapter_path: &str,
    current_spine_index: u32,
    opf: &ParsedOpf,
) {
    let epub_type = el.attr("epub:type").unwrap_or("");
    let role = el.attr("role").unwrap_or("");
    let is_noteref = epub_type.split_whitespace().any(|t| t.eq_ignore_ascii_case("noteref"))
        || role.split_whitespace().any(|t| t.eq_ignore_ascii_case("doc-noteref"));
    let is_backlink = epub_type.split_whitespace().any(|t| t.eq_ignore_ascii_case("backlink"))
        || role.split_whitespace().any(|t| t.eq_ignore_ascii_case("doc-backlink"));
    if is_noteref {
        append_class_token(el, "epub-noteref");
    } else if is_backlink {
        append_class_token(el, "epub-backlink");
    }

    let Some(raw_href) =
        el.attr("href").map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
    else {
        return;
    };

    // 1. Same-chapter fragment (`#fn1`, including percent-encoded fragments like `#fn%3A1`).
    if let Some(raw_frag) = raw_href.strip_prefix('#') {
        let decoded = percent_decode_str(raw_frag.trim()).decode_utf8_lossy();
        if let Some(norm) = normalize_prose_id(&decoded) {
            el.set_attr("href", format!("#{norm}"));
            el.remove_attrs(&["rel", "target"]);
        } else {
            el.remove_attrs(&["href", "rel", "target"]);
        }
        return;
    }

    // 2. Internal archive link (`ch02.xhtml#sec1` or `ch01.xhtml#fn1`).
    if let Some((target_path, raw_frag)) = resolve_epub_href(chapter_path, &raw_href) {
        if let Some(target_spine_idx) = opf.spine_index_for_path(&target_path) {
            let norm_frag = raw_frag.as_deref().and_then(normalize_prose_id).map(Cow::into_owned);
            let rewritten = if target_spine_idx == current_spine_index {
                norm_frag.map_or_else(
                    || format_epub_spine_href(target_spine_idx, None),
                    |frag| format!("#{frag}"),
                )
            } else {
                format_epub_spine_href(target_spine_idx, norm_frag.as_deref())
            };
            el.set_attr("href", rewritten);
            el.remove_attrs(&["rel", "target"]);
        } else {
            el.remove_attrs(&["href", "rel", "target"]);
        }
        return;
    }

    // 3. External public HTTP(S) or `mailto:` link.
    if let Some(safe_href) = resolve_safe_anchor_href(&raw_href, None) {
        let is_http = strip_prefix_ignore_ascii_case(&safe_href, "http://").is_some()
            || strip_prefix_ignore_ascii_case(&safe_href, "https://").is_some();
        el.set_attr("href", safe_href);
        el.remove_attrs(&["target"]);
        if is_http {
            el.set_attr("rel", "noopener noreferrer".to_owned());
        } else {
            el.remove_attrs(&["rel"]);
        }
    } else {
        el.remove_attrs(&["href", "rel", "target"]);
    }
}

/// Extracts visible plain text from a chapter document, stripping CSS/attribute-hidden elements
/// so spine weights and in-book search match rendered chapter text consistently.
fn extract_visible_chapter_plain_text<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    chapter_path: &str,
    doc: crate::html::dom::ParsedHtmlDocument,
    css_cache: &mut CssRuleCache,
    remaining_budget: &mut usize,
) -> (Option<String>, String) {
    let title = extract_chapter_title_from_nodes(&doc.nodes);
    let css_rules = load_merged_chapter_css_rules(
        archive,
        chapter_path,
        &doc,
        css_cache,
        Some(remaining_budget),
    );
    let nodes = preprocess_parsed_dom_nodes(
        doc.into_body_children(),
        &css_rules,
        None,
        PreprocessDomOptions {
            extract_article: false,
            rewrite_video_embeds: false,
            preserve_epub_anchor_classes: false,
            ..PreprocessDomOptions::default()
        },
    );
    let plain = extract_plain_text(&nodes, &PLAIN_TEXT_SKIP_TAGS);
    (title, plain)
}

/// Computes visible plain-text character weights for each spine item (in spine order) using
/// path deduplication, linked CSS caching, and a strict cumulative [`MAX_EPUB_TOTAL_SCAN_BYTES`]
/// decompression cap.
pub(super) fn compute_spine_weights_from_archive<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    opf: &ParsedOpf,
) -> Vec<u32> {
    let mut weights = Vec::with_capacity(opf.spine.len());
    let mut cached_by_path: HashMap<String, u32> = HashMap::new();
    let mut css_cache: CssRuleCache = HashMap::new();
    let mut remaining_budget = MAX_EPUB_TOTAL_SCAN_BYTES;

    for item in &opf.spine {
        if normalize_raster_image_media_type(Some(&item.media_type), &item.path).is_some() {
            weights.push(0);
            continue;
        }
        if let Some(&cached) = cached_by_path.get(&item.path) {
            weights.push(cached);
            continue;
        }
        let weight = if remaining_budget == 0 {
            0
        } else {
            archive
                .read_text_with_budget(
                    &item.path,
                    MAX_EPUB_CHAPTER_BYTES,
                    &mut remaining_budget,
                    Some(&item.media_type),
                )
                .ok()
                .map_or(0, |raw_html| {
                    let doc = parse_html_document(&raw_html);
                    let (_, plain) = extract_visible_chapter_plain_text(
                        archive,
                        &item.path,
                        doc,
                        &mut css_cache,
                        &mut remaining_budget,
                    );
                    u32::try_from(plain.chars().count()).unwrap_or(u32::MAX)
                })
        };
        cached_by_path.insert(item.path.clone(), weight);
        weights.push(weight);
    }
    weights
}

/// Performs case-insensitive Unicode in-book search over visible chapter text across the EPUB
/// spine, strictly bounded by [`MAX_EPUB_SEARCH_QUERY_BYTES`], [`MAX_EPUB_TOTAL_SCAN_BYTES`]
/// (including CSS and failed oversized entries), path deduplication, and `max_matches`.
pub(super) fn search_epub_in_archive<R: Read + Seek>(
    archive: &mut EpubArchive<R>,
    opf: &ParsedOpf,
    toc_titles: &HashMap<u32, String>,
    query: &str,
    max_matches: usize,
) -> Vec<EpubSearchMatch> {
    if query.len() > MAX_EPUB_SEARCH_QUERY_BYTES {
        return Vec::new();
    }
    let needle = collapse_whitespace(query).to_lowercase();
    let limit = max_matches.min(MAX_SEARCH_MATCHES_HARD_CAP);
    if needle.is_empty() || limit == 0 {
        return Vec::new();
    }

    let mut matches = Vec::new();
    let mut seen_paths = std::collections::HashSet::new();
    let mut css_cache: CssRuleCache = HashMap::new();
    let mut remaining_budget = MAX_EPUB_TOTAL_SCAN_BYTES;

    for item in &opf.spine {
        if matches.len() >= limit || remaining_budget == 0 {
            break;
        }
        if normalize_raster_image_media_type(Some(&item.media_type), &item.path).is_some() {
            continue;
        }
        if !seen_paths.insert(item.path.as_str()) {
            continue;
        }
        let Ok(raw_html) = archive.read_text_with_budget(
            &item.path,
            MAX_EPUB_CHAPTER_BYTES,
            &mut remaining_budget,
            Some(&item.media_type),
        ) else {
            continue;
        };
        let doc = parse_html_document(&raw_html);
        let (detected_title, plain) = extract_visible_chapter_plain_text(
            archive,
            &item.path,
            doc,
            &mut css_cache,
            &mut remaining_budget,
        );
        if plain.is_empty() {
            continue;
        }
        let chapter_title = toc_titles.get(&item.index).cloned().or(detected_title);
        collect_matches_in_text(
            &plain,
            &needle,
            item.index,
            chapter_title.as_deref(),
            limit,
            &mut matches,
        );
    }

    matches
}

fn collect_matches_in_text(
    plain: &str,
    needle_lower: &str,
    spine_index: u32,
    chapter_title: Option<&str>,
    limit: usize,
    out: &mut Vec<EpubSearchMatch>,
) {
    // Build a char-by-char lowercase buffer alongside original char indices so multi-byte
    // case mappings (e.g. `İ` -> `i\u{307}`, `ß` -> `ß`) map both start and end accurately.
    let orig_chars: Vec<char> = plain.chars().collect();
    let mut lowered = String::with_capacity(plain.len());
    let mut lower_byte_to_orig_char: Vec<(usize, usize)> = Vec::with_capacity(orig_chars.len());
    for (char_idx, &ch) in orig_chars.iter().enumerate() {
        let byte_start = lowered.len();
        for lch in ch.to_lowercase() {
            lowered.push(lch);
        }
        lower_byte_to_orig_char.push((byte_start, char_idx));
    }

    let mut search_start = 0usize;
    while out.len() < limit && search_start < lowered.len() {
        let Some(rel_pos) = lowered[search_start..].find(needle_lower) else {
            break;
        };
        let match_start_byte = search_start + rel_pos;
        let match_end_byte = match_start_byte.saturating_add(needle_lower.len());
        let orig_start = map_lower_byte_to_char(&lower_byte_to_orig_char, match_start_byte);
        let orig_end = if match_end_byte >= lowered.len() {
            orig_chars.len()
        } else {
            map_lower_byte_to_char(&lower_byte_to_orig_char, match_end_byte).max(orig_start + 1)
        };

        let snip_start = orig_start.saturating_sub(SEARCH_SNIPPET_RADIUS_CHARS);
        let snip_end = orig_end.saturating_add(SEARCH_SNIPPET_RADIUS_CHARS).min(orig_chars.len());

        let mut snippet = String::new();
        if snip_start > 0 {
            snippet.push('…');
        }
        let body: String = orig_chars[snip_start..snip_end].iter().collect();
        snippet.push_str(body.trim());
        if snip_end < orig_chars.len() {
            snippet.push('…');
        }

        out.push(EpubSearchMatch {
            spine_index,
            chapter_title: chapter_title.map(str::to_owned),
            snippet,
            char_offset: u32::try_from(orig_start).unwrap_or(u32::MAX),
        });

        search_start = match_end_byte.max(match_start_byte + 1);
    }
}

fn map_lower_byte_to_char(table: &[(usize, usize)], byte_pos: usize) -> usize {
    match table.binary_search_by_key(&byte_pos, |&(b, _)| b) {
        Ok(i) => table[i].1,
        Err(i) => table.get(i.saturating_sub(1)).map_or(0, |&(_, c)| c),
    }
}
