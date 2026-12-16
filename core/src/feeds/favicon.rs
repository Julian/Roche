use std::collections::HashSet;

use url::Url;

use crate::{
    html::{
        dom::{DomElement, DomNode, parse_html_document},
        policy::META_CLEAN_CONTENT_TAGS,
    },
    url_guard::{is_svg_favicon_url, parse_public_url, resolve_and_validate_favicon_url},
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FaviconKind {
    LinkAppleTouch,
    LinkIcon,
    LinkFluid,
    MetaTileImage,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeclaredIconSize {
    Square(u32),
    Any,
    Unspecified,
    NonSquareOnly,
}

#[derive(Debug, Clone)]
pub struct RawFaviconCandidate {
    pub url: String,
    pub kind: FaviconKind,
    pub declared_size: DeclaredIconSize,
    pub is_svg: bool,
    pub format_rank: u8,
    pub doc_order: usize,
}

impl RawFaviconCandidate {
    fn sort_key(&self) -> (u8, u8, u32, u8, usize) {
        if self.is_svg {
            let tier = match self.kind {
                FaviconKind::MetaTileImage => 4,
                FaviconKind::LinkAppleTouch | FaviconKind::LinkIcon | FaviconKind::LinkFluid => 3,
            };
            return (tier, 0, 0, 0, self.doc_order);
        }

        match self.kind {
            FaviconKind::MetaTileImage => (2, 0, 0, self.format_rank, self.doc_order),
            FaviconKind::LinkAppleTouch | FaviconKind::LinkIcon | FaviconKind::LinkFluid => {
                match self.declared_size {
                    DeclaredIconSize::Square(s) if (64..=192).contains(&s) => {
                        (0, 0, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) if (32..=256).contains(&s) => {
                        (0, 1, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) if s > 256 => {
                        (1, 0, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Any => (1, 1, 0, self.format_rank, self.doc_order),
                    DeclaredIconSize::Unspecified => {
                        let sub = 2 + u8::from(matches!(self.kind, FaviconKind::LinkIcon));
                        (1, sub, 0, self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) => {
                        (1, 4, 32u32.saturating_sub(s), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::NonSquareOnly => (1, 5, 0, self.format_rank, self.doc_order),
                }
            }
        }
    }
}

fn size_preference_key(size: u32) -> (u8, u32) {
    if (64..=192).contains(&size) {
        (0, size.abs_diff(128))
    } else if (32..=256).contains(&size) {
        (1, size.abs_diff(128))
    } else if size > 256 {
        (2, size)
    } else {
        (3, 32u32.saturating_sub(size))
    }
}

fn parse_declared_icon_size(raw: Option<&str>) -> DeclaredIconSize {
    let Some(attr) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return DeclaredIconSize::Unspecified;
    };
    let mut best_square: Option<u32> = None;
    let mut saw_any = false;
    let mut saw_non_square = false;
    for token in attr.split_whitespace() {
        if token.eq_ignore_ascii_case("any") {
            saw_any = true;
            continue;
        }
        let Some((w_str, h_str)) = token
            .split_once('x')
            .or_else(|| token.split_once('X'))
            .or_else(|| token.split_once('\u{00D7}'))
        else {
            continue;
        };
        let (Ok(w), Ok(h)) = (w_str.parse::<u32>(), h_str.parse::<u32>()) else {
            continue;
        };
        if w == 0 || h == 0 {
            continue;
        }
        if w == h {
            if best_square.is_none_or(|cur| size_preference_key(w) < size_preference_key(cur)) {
                best_square = Some(w);
            }
        } else {
            saw_non_square = true;
        }
    }
    best_square.map_or_else(
        || {
            if saw_any {
                DeclaredIconSize::Any
            } else if saw_non_square {
                DeclaredIconSize::NonSquareOnly
            } else {
                DeclaredIconSize::Unspecified
            }
        },
        DeclaredIconSize::Square,
    )
}

/// Resolves an HTML `<base href="...">` against `current_base` while enforcing [`parse_public_url`]
/// so malicious/private/non-canonical base URLs cannot hijack relative link resolution.
#[must_use]
pub fn resolve_public_base_href(raw: &str, current_base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    match Url::parse(trimmed) {
        Ok(_) => parse_public_url(trimmed).ok(),
        Err(url::ParseError::RelativeUrlWithoutBase) => {
            let joined = current_base?.join(trimmed).ok()?;
            parse_public_url(joined.as_str()).ok()
        }
        Err(_) => None,
    }
}

fn raster_format_rank(url: &str, mime_essence: &str) -> u8 {
    match mime_essence {
        "image/png" | "image/webp" | "image/jpeg" | "image/jpg" | "image/avif" => return 0,
        "image/x-icon" | "image/vnd.microsoft.icon" | "image/ico" => return 1,
        _ => {}
    }
    let path_part = Url::parse(url).map_or_else(
        |_| url.split('#').next().unwrap_or(url).split('?').next().unwrap_or(url).to_owned(),
        |parsed| parsed.path().to_owned(),
    );
    let ext = std::path::Path::new(&path_part)
        .extension()
        .and_then(|e| e.to_str())
        .map(str::to_ascii_lowercase);
    match ext.as_deref() {
        Some("png" | "webp" | "jpg" | "jpeg" | "avif") => 0,
        Some("ico") => 1,
        _ => 2,
    }
}

pub fn collect_link_favicon_candidate(
    el: &DomElement,
    base: Option<&Url>,
    doc_order: usize,
    out: &mut Vec<RawFaviconCandidate>,
) {
    let Some(rel_raw) = el.attr("rel") else {
        return;
    };
    let mut kind: Option<FaviconKind> = None;
    for tok in rel_raw.split_whitespace() {
        if tok.eq_ignore_ascii_case("apple-touch-icon")
            || tok.eq_ignore_ascii_case("apple-touch-icon-precomposed")
        {
            kind = Some(FaviconKind::LinkAppleTouch);
            break;
        }
        if tok.eq_ignore_ascii_case("icon") {
            kind = Some(FaviconKind::LinkIcon);
        } else if tok.eq_ignore_ascii_case("fluid-icon") && kind.is_none() {
            kind = Some(FaviconKind::LinkFluid);
        }
    }
    let Some(kind) = kind else {
        return;
    };

    let Some(raw_href) = el.attr("href") else {
        return;
    };
    let Some(valid_url) = resolve_and_validate_favicon_url(raw_href, base.map(Url::as_str)) else {
        return;
    };

    let mime_lower = el.attr("type").unwrap_or("").to_ascii_lowercase();
    let mime_essence = mime_lower.split(';').next().unwrap_or("").trim();
    let is_svg = mime_essence == "image/svg+xml" || is_svg_favicon_url(&valid_url);
    let declared_size = parse_declared_icon_size(el.attr("sizes"));
    let format_rank = raster_format_rank(&valid_url, mime_essence);

    out.push(RawFaviconCandidate {
        url: valid_url,
        kind,
        declared_size,
        is_svg,
        format_rank,
        doc_order,
    });
}

pub fn collect_meta_favicon_candidate(
    el: &DomElement,
    base: Option<&Url>,
    doc_order: usize,
    out: &mut Vec<RawFaviconCandidate>,
) {
    let is_tile_image = el
        .attr("name")
        .is_some_and(|name| name.trim().eq_ignore_ascii_case("msapplication-TileImage"));
    if !is_tile_image {
        return;
    }
    let Some(content) = el.attr("content") else {
        return;
    };
    let Some(valid_url) = resolve_and_validate_favicon_url(content, base.map(Url::as_str)) else {
        return;
    };
    let is_svg = is_svg_favicon_url(&valid_url);
    let format_rank = raster_format_rank(&valid_url, "");

    out.push(RawFaviconCandidate {
        url: valid_url,
        kind: FaviconKind::MetaTileImage,
        declared_size: DeclaredIconSize::Unspecified,
        is_svg,
        format_rank,
        doc_order,
    });
}

pub fn rank_favicon_candidates(mut candidates: Vec<RawFaviconCandidate>) -> Vec<String> {
    candidates.sort_by_key(RawFaviconCandidate::sort_key);
    let mut seen = HashSet::with_capacity(candidates.len());
    let mut out = Vec::with_capacity(candidates.len());
    for cand in candidates {
        if seen.insert(cand.url.clone()) {
            out.push(cand.url);
        }
    }
    out
}

struct FaviconWalkState {
    effective_base: Option<Url>,
    saw_base_href: bool,
    doc_order: usize,
    candidates: Vec<RawFaviconCandidate>,
}

fn walk_favicon_nodes(nodes: &[DomNode], state: &mut FaviconWalkState) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
            continue;
        }
        match el.tag.as_str() {
            "base" => {
                if !state.saw_base_href
                    && let Some(href) = el.attr("href")
                {
                    state.saw_base_href = true;
                    if let Some(u) = resolve_public_base_href(href, state.effective_base.as_ref()) {
                        state.effective_base = Some(u);
                    }
                }
            }
            "link" => {
                let order = state.doc_order;
                state.doc_order += 1;
                collect_link_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    order,
                    &mut state.candidates,
                );
            }
            "meta" => {
                let order = state.doc_order;
                state.doc_order += 1;
                collect_meta_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    order,
                    &mut state.candidates,
                );
            }
            _ => {}
        }
        if !el.children.is_empty() {
            walk_favicon_nodes(&el.children, state);
        }
    }
}

/// Extracts and deterministically ranks all valid public favicon URLs declared in an HTML document.
///
/// Inspects `<link rel="icon|shortcut icon|apple-touch-icon|apple-touch-icon-precomposed|fluid-icon">`
/// and `<meta name="msapplication-TileImage">`, honoring the first valid `<base href>`.
///
/// Ranking order:
/// 1. Raster `apple-touch-icon` / `icon` / `fluid-icon` with declared square size `32..=256`
///    (preferring `64..=192px` PNG/WebP/JPEG/AVIF over `.ico`).
/// 2. Raster `apple-touch-icon` / `icon` / `shortcut icon` (other sizes or unspecified).
/// 3. Raster `<meta name="msapplication-TileImage">`.
/// 4. SVG icons (ranked after raster so raster-only consumers like Android Coil get crisp raster
///    icons whenever offered, while still capturing SVG-only sites).
#[must_use]
pub fn extract_html_favicon_urls(html: &str, page_url: &str) -> Vec<String> {
    let base = Url::parse(page_url.trim()).ok();
    let doc = parse_html_document(html);
    let mut state = FaviconWalkState {
        effective_base: base,
        saw_base_href: false,
        doc_order: 0,
        candidates: Vec::new(),
    };
    walk_favicon_nodes(&doc.nodes, &mut state);
    rank_favicon_candidates(state.candidates)
}

/// Returns the single highest-ranked valid public favicon URL declared in `html`.
#[must_use]
pub fn pick_best_html_favicon_url(html: &str, page_url: &str) -> Option<String> {
    extract_html_favicon_urls(html, page_url).into_iter().next()
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn starts_with_ascii_ci(haystack: &[u8], prefix: &[u8]) -> bool {
    haystack.get(..prefix.len()).is_some_and(|head| head.eq_ignore_ascii_case(prefix))
}

const fn trim_leading_ascii_ws(mut bytes: &[u8]) -> &[u8] {
    while let Some((&first, rest)) = bytes.split_first() {
        if first.is_ascii_whitespace() {
            bytes = rest;
        } else {
            break;
        }
    }
    bytes
}

fn skip_leading_xml_prolog_and_comments(bytes: &[u8]) -> Option<&[u8]> {
    let mut rest = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    loop {
        rest = trim_leading_ascii_ws(rest);
        if let Some(after_comment) = rest.strip_prefix(b"<!--") {
            let end = find_subslice(after_comment, b"-->")?;
            rest = &after_comment[end + 3..];
        } else if let Some(after_pi) = rest.strip_prefix(b"<?") {
            let end = find_subslice(after_pi, b"?>")?;
            rest = &after_pi[end + 2..];
        } else {
            return Some(rest);
        }
    }
}

fn skip_doctype_tag(bytes: &[u8]) -> Option<&[u8]> {
    let mut quote: Option<u8> = None;
    for (idx, &b) in bytes.iter().enumerate() {
        match quote {
            Some(q) if b == q => quote = None,
            None if b == b'"' || b == b'\'' => quote = Some(b),
            None if b == b'>' => return Some(&bytes[idx + 1..]),
            Some(_) | None => {}
        }
    }
    None
}

fn has_tag_boundary(bytes: &[u8], len: usize) -> bool {
    bytes.get(len).is_some_and(|&b| b.is_ascii_whitespace() || b == b'>' || b == b'/')
}

fn looks_like_html_bytes(bytes: &[u8]) -> bool {
    let Some(rest) = skip_leading_xml_prolog_and_comments(bytes) else {
        return false;
    };
    if starts_with_ascii_ci(rest, b"<!doctype") && rest.get(9).is_some_and(u8::is_ascii_whitespace)
    {
        let after_ws = trim_leading_ascii_ws(&rest[9..]);
        if starts_with_ascii_ci(after_ws, b"html")
            && after_ws.get(4).is_none_or(|&b| b.is_ascii_whitespace() || b == b'>')
        {
            return true;
        }
    }
    (starts_with_ascii_ci(rest, b"<html") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<head") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<body") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<script") && has_tag_boundary(rest, 7))
        || (starts_with_ascii_ci(rest, b"<title") && has_tag_boundary(rest, 6))
}

fn looks_like_svg_bytes(bytes: &[u8]) -> bool {
    if bytes.is_empty() || bytes.contains(&0) || looks_like_html_bytes(bytes) {
        return false;
    }
    let Some(mut rest) = skip_leading_xml_prolog_and_comments(bytes) else {
        return false;
    };
    if starts_with_ascii_ci(rest, b"<!doctype") {
        if !rest.get(9).is_some_and(u8::is_ascii_whitespace) {
            return false;
        }
        let after_ws = trim_leading_ascii_ws(&rest[9..]);
        if !starts_with_ascii_ci(after_ws, b"svg")
            || !after_ws.get(3).is_some_and(|&b| b.is_ascii_whitespace() || b == b'>')
        {
            return false;
        }
        let Some(after_doctype) = skip_doctype_tag(after_ws) else {
            return false;
        };
        let Some(after_trailing) = skip_leading_xml_prolog_and_comments(after_doctype) else {
            return false;
        };
        rest = after_trailing;
    }
    (starts_with_ascii_ci(rest, b"<svg") && has_tag_boundary(rest, 4))
        || (starts_with_ascii_ci(rest, b"<svg:svg") && has_tag_boundary(rest, 8))
}

fn has_raster_image_magic(bytes: &[u8]) -> bool {
    // PNG
    bytes.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A])
        // JPEG
        || bytes.starts_with(&[0xFF, 0xD8, 0xFF])
        // GIF
        || bytes.starts_with(b"GIF87a")
        || bytes.starts_with(b"GIF89a")
        // WebP
        || (bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP")
        // ICO / CUR (header requires image count > 0)
        || (bytes.len() >= 6
            && (bytes.starts_with(&[0x00, 0x00, 0x01, 0x00])
                || bytes.starts_with(&[0x00, 0x00, 0x02, 0x00]))
            && u16::from_le_bytes([bytes[4], bytes[5]]) > 0)
        // BMP (reserved1 & reserved2 header fields at bytes 6..10 must be 0)
        || (bytes.len() >= 14 && bytes.starts_with(b"BM") && bytes[6..10] == [0, 0, 0, 0])
        // TIFF
        || bytes.starts_with(&[b'I', b'I', 0x2A, 0x00])
        || bytes.starts_with(&[b'M', b'M', 0x00, 0x2A])
        // AVIF / HEIF
        || (bytes.len() >= 12
            && &bytes[4..8] == b"ftyp"
            && matches!(&bytes[8..12], b"avif" | b"avis" | b"mif1" | b"heic"))
        // Apple ICNS
        || (bytes.len() >= 8 && bytes.starts_with(b"icns"))
}

/// Validates an HTTP 2xx favicon probe response by inspecting its `Content-Type` header and
/// leading response bytes.
///
/// Only permits SVG payloads when `allow_svg` is `true` AND `Content-Type` is `image/svg+xml`
/// with `<svg` as the root XML element. Raster `image/*` and generic icon/octet-stream types
/// strictly require valid raster image magic bytes.
#[must_use]
pub fn is_valid_favicon_response(
    content_type: Option<&str>,
    body_prefix: &[u8],
    allow_svg: bool,
) -> bool {
    if body_prefix.is_empty() || looks_like_html_bytes(body_prefix) {
        return false;
    }
    let mime =
        content_type.map(|ct| ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase());
    match mime.as_deref() {
        Some("image/svg+xml") => allow_svg && looks_like_svg_bytes(body_prefix),
        Some(m) if m.starts_with("image/") => has_raster_image_magic(body_prefix),
        None
        | Some(
            ""
            | "application/octet-stream"
            | "application/ico"
            | "application/x-ico"
            | "application/x-icon"
            | "binary/octet-stream",
        ) => has_raster_image_magic(body_prefix),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_html_favicon_urls_ranks_sizes_raster_tile_and_svg() {
        let html = r##"<!doctype html>
        <html>
          <head>
            <link rel="icon" type="image/svg+xml" href="/brand.svg">
            <link rel="icon" sizes="16x16" href="/icon-16.png">
            <meta name="msapplication-TileImage" content="/ms-tile.png">
            <link rel="shortcut icon" href="/favicon.ico">
            <link rel="icon" type="image/png" sizes="32x32" href="/icon-32.png">
            <link rel="apple-touch-icon" sizes="180x180" href="/apple-180.png">
            <link rel="mask-icon" href="/safari-mask.svg" color="#000000">
          </head>
          <body></body>
        </html>"##;

        let urls = extract_html_favicon_urls(html, "https://blog.example.com/posts/hello");
        assert_eq!(
            urls,
            vec![
                "https://blog.example.com/apple-180.png",
                "https://blog.example.com/icon-32.png",
                "https://blog.example.com/favicon.ico",
                "https://blog.example.com/icon-16.png",
                "https://blog.example.com/ms-tile.png",
                "https://blog.example.com/brand.svg",
            ]
        );
        assert_eq!(
            pick_best_html_favicon_url(html, "https://blog.example.com/posts/hello").as_deref(),
            Some("https://blog.example.com/apple-180.png")
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_respects_base_href_dedups_and_blocks_ssrf_and_noise() {
        let html = r#"<!doctype html>
        <html>
          <head>
            <base href="https://cdn.example.com/static/">
            <base href="https://ignored-second.example.com/">
            <link rel="icon" href="http://127.0.0.1/evil.ico">
            <link rel="icon" href="data:image/png;base64,AAAA">
            <link rel="icon" href="https://s.w.org/images/core/emoji/15/72x72/1f600.png">
            <link rel="shortcut icon" href="icons/app.png">
            <link rel="apple-touch-icon-precomposed" sizes="128x128" href="icons/app.png">
            <link rel="fluid-icon" href="icons/fluid.png">
          </head>
          <body>
            <script><link rel="icon" sizes="128x128" href="https://evil.example.com/in-script.png"></script>
          </body>
        </html>"#;

        let urls = extract_html_favicon_urls(html, "https://blog.example.com/");
        assert_eq!(
            urls,
            vec![
                "https://cdn.example.com/static/icons/app.png",
                "https://cdn.example.com/static/icons/fluid.png",
            ]
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_captures_svg_only_and_multi_size_attrs() {
        let svg_only = r#"<html><head><link rel="icon" href="/mark.svg?v=3"></head></html>"#;
        assert_eq!(
            extract_html_favicon_urls(svg_only, "https://svg.example.com/"),
            vec!["https://svg.example.com/mark.svg?v=3"]
        );

        let multi_sizes = r#"<html><head>
            <link rel="icon" sizes="16x16 32x32 96x96" href="/multi.png">
            <link rel="icon" sizes="32x32" href="/small32.png">
        </head></html>"#;
        assert_eq!(
            extract_html_favicon_urls(multi_sizes, "https://multi.example.com/"),
            vec!["https://multi.example.com/multi.png", "https://multi.example.com/small32.png"]
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_ranks_high_res_square_any_nonsquare_and_blocks_private_base()
    {
        let html = r#"<!doctype html>
        <html>
          <head>
            <base href="http://127.0.0.1/private/">
            <link rel="icon" sizes="310x150" href="/wide-tile.png">
            <link rel="shortcut icon" href="/favicon.ico">
            <link rel="icon" sizes="any" href="/multi.ico">
            <link rel="icon" sizes="512x512" href="/icon-512.png">
          </head>
        </html>"#;

        let urls = extract_html_favicon_urls(html, "https://site.example.com/article");
        assert_eq!(
            urls,
            vec![
                "https://site.example.com/icon-512.png",
                "https://site.example.com/multi.ico",
                "https://site.example.com/favicon.ico",
                "https://site.example.com/wide-tile.png",
            ]
        );
    }

    #[test]
    fn test_is_valid_favicon_response_handles_svg_gating_html_comments_utf8_and_tight_magic() {
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00];
        let valid_ico = [0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10];
        let zero_image_ico = [0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x10, 0x10];
        let valid_bmp =
            [b'B', b'M', 0x46, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x36, 0x00, 0x00, 0x00];
        let fake_bmp_text = b"BM is a plain text message, not a bitmap";
        let valid_svg =
            b"\xEF\xBB\xBF<!-- brand --><?xml version=\"1.0\"?><!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\"><svg xmlns=\"http://www.w3.org/2000/svg\"></svg>";
        let html_404_with_comment_and_svg =
            b"<!-- Soft 404 --><?xml version=\"1.0\"?><!DOCTYPE html><html><body><svg></svg></body></html>";
        let html_with_multibyte_at_64 = format!(
            "<!-- {} --><!DOCTYPE html><html><body><svg/></body></html>",
            "\u{2014}".repeat(22) // 66 UTF-8 bytes straddling offset 64
        );

        assert!(is_valid_favicon_response(Some("image/png"), &png, false));
        assert!(is_valid_favicon_response(Some("image/x-icon"), &valid_ico, false));
        assert!(is_valid_favicon_response(Some("application/octet-stream"), &valid_ico, false));
        assert!(is_valid_favicon_response(Some("image/bmp"), &valid_bmp, false));
        assert!(is_valid_favicon_response(Some("image/svg+xml; charset=utf-8"), valid_svg, true));

        // 1. SVG only allowed when allow_svg=true AND Content-Type is image/svg+xml
        assert!(!is_valid_favicon_response(Some("image/svg+xml"), valid_svg, false));
        assert!(!is_valid_favicon_response(Some("image/x-icon"), valid_svg, true));
        assert!(!is_valid_favicon_response(Some("application/octet-stream"), valid_svg, true));
        assert!(!is_valid_favicon_response(None, valid_svg, true));

        // 2 & 3. HTML soft-404 with leading comments/PI/multibyte UTF-8 + inline <svg> rejected
        assert!(!is_valid_favicon_response(
            Some("image/svg+xml"),
            html_404_with_comment_and_svg,
            true
        ));
        assert!(!is_valid_favicon_response(
            Some("image/svg+xml"),
            html_with_multibyte_at_64.as_bytes(),
            true
        ));
        assert!(!is_valid_favicon_response(Some("image/svg+xml"), b"<div><svg></svg></div>", true));

        // 4. 0-image ICO and plain-text "BM..." rejected
        assert!(!is_valid_favicon_response(Some("image/x-icon"), &zero_image_ico, false));
        assert!(!is_valid_favicon_response(Some("application/octet-stream"), fake_bmp_text, false));
        assert!(!is_valid_favicon_response(Some("image/bmp"), fake_bmp_text, false));
    }
}
