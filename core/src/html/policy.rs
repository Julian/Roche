use std::borrow::Cow;

use url::Url;

use super::semantic::contains_ascii_case_insensitive;
use crate::{
    document_meta::strip_prefix_ignore_ascii_case, media_urls::resolve_and_validate_thumbnail_url,
};

const MAX_PROSE_ID_LEN: usize = 128;
const MIN_CONTENT_IMG_DIMENSION_PX: u32 = 32;

/// Container tags whose entire contents must be discarded during head/image/feed metadata scans.
pub const META_CLEAN_CONTENT_TAGS: [&str; 6] =
    ["script", "style", "svg", "noscript", "template", "math"];

/// Container tags whose entire contents must be discarded during article prose preprocessing and
/// final sanitization.
pub(crate) const PROSE_CLEAN_CONTENT_TAGS: [&str; 23] = [
    "head",
    "title",
    "script",
    "style",
    "noscript",
    "template",
    "svg",
    "iframe",
    "object",
    "embed",
    "noembed",
    "noframes",
    "xmp",
    "textarea",
    "plaintext",
    "button",
    "select",
    "option",
    "optgroup",
    "datalist",
    "audio",
    "video",
    "canvas",
];

/// Container tags whose contents are discarded during plain-text extraction (every tag in
/// [`PROSE_CLEAN_CONTENT_TAGS`] plus `MathML` `<annotation>` / `<annotation-xml>` so presentation
/// `MathML` text is preserved without doubling hidden TeX/source annotations).
pub(crate) const PLAIN_TEXT_SKIP_TAGS: [&str; 25] = [
    "head",
    "title",
    "script",
    "style",
    "noscript",
    "template",
    "svg",
    "iframe",
    "object",
    "embed",
    "noembed",
    "noframes",
    "xmp",
    "textarea",
    "plaintext",
    "button",
    "select",
    "option",
    "optgroup",
    "datalist",
    "audio",
    "video",
    "canvas",
    "annotation",
    "annotation-xml",
];

/// Strictly safe presentation `MathML` element allowlist shared across HTML preprocessing and
/// sanitization.
pub(super) const SAFE_MATHML_TAGS: [&str; 22] = [
    "math",
    "mi",
    "mn",
    "mo",
    "mtext",
    "mspace",
    "mrow",
    "msup",
    "msub",
    "msubsup",
    "mfrac",
    "msqrt",
    "mroot",
    "mover",
    "munder",
    "munderover",
    "mtable",
    "mtr",
    "mtd",
    "mstyle",
    "mpadded",
    "semantics",
];

/// Result of inspecting a candidate `MathML` layout attribute during `ammonia` attribute filtering.
pub(crate) enum MathMlAttrFilter<'a> {
    Keep(Cow<'a, str>),
    Drop,
    NotHandled,
}

/// Configures an `ammonia::Builder` to preserve strictly safe presentation `MathML` tags and
/// non-URL layout attributes while stripping `<annotation>` / `<annotation-xml>` subtrees.
pub(crate) fn configure_safe_mathml(builder: &mut ammonia::Builder<'_>) {
    builder.add_clean_content_tags(["annotation", "annotation-xml"]);
    builder.add_tags(SAFE_MATHML_TAGS);
    builder.add_tag_attributes("math", ["display"]);
    builder.add_tag_attributes("mi", ["mathvariant"]);
    builder.add_tag_attributes("mn", ["mathvariant"]);
    builder.add_tag_attributes("mtext", ["mathvariant"]);
    builder.add_tag_attributes("mstyle", ["mathvariant"]);
    builder.add_tag_attributes(
        "mo",
        [
            "mathvariant",
            "stretchy",
            "lspace",
            "rspace",
            "fence",
            "separator",
            "accent",
            "largeop",
            "movablelimits",
            "symmetric",
        ],
    );
    builder.add_tag_attributes("mspace", ["width"]);
    builder.add_tag_attributes("mfrac", ["linethickness"]);
    builder.add_tag_attributes("mover", ["accent"]);
    builder.add_tag_attributes("munder", ["accentunder"]);
    builder.add_tag_attributes("munderover", ["accent", "accentunder"]);
    builder.add_tag_attributes("mtable", ["columnalign", "rowalign"]);
    builder.add_tag_attributes("mtr", ["columnalign", "rowalign"]);
    builder.add_tag_attributes("mtd", ["columnalign", "rowalign", "columnspan", "rowspan"]);
}

/// Validates and clamps presentation `MathML` layout attributes so untrusted markup cannot inject
/// invalid variants, scripts, or unbounded CSS lengths.
#[must_use]
pub(crate) fn filter_mathml_layout_attr<'a>(
    element: &str,
    attribute: &str,
    value: &'a str,
) -> MathMlAttrFilter<'a> {
    let attr = attribute.to_ascii_lowercase();
    let trimmed = value.trim();
    let filtered: Option<Cow<'a, str>> = match attr.as_str() {
        "display" if element.eq_ignore_ascii_case("math") => {
            matches!(trimmed.to_ascii_lowercase().as_str(), "block" | "inline")
                .then(|| Cow::Owned(trimmed.to_ascii_lowercase()))
        }
        "mathvariant" => matches!(
            trimmed.to_ascii_lowercase().as_str(),
            "normal"
                | "bold"
                | "italic"
                | "bold-italic"
                | "double-struck"
                | "script"
                | "fraktur"
                | "sans-serif"
                | "monospace"
        )
        .then(|| Cow::Owned(trimmed.to_ascii_lowercase())),
        "stretchy" | "fence" | "separator" | "accent" | "accentunder" | "largeop"
        | "movablelimits" | "symmetric" => {
            matches!(trimmed.to_ascii_lowercase().as_str(), "true" | "false")
                .then(|| Cow::Owned(trimmed.to_ascii_lowercase()))
        }
        "columnalign" => trimmed
            .split_whitespace()
            .all(|tok| matches!(tok, "left" | "center" | "right"))
            .then_some(Cow::Borrowed(trimmed))
            .filter(|s| !s.is_empty() && s.len() <= 64),
        "rowalign" => trimmed
            .split_whitespace()
            .all(|tok| matches!(tok, "top" | "bottom" | "center" | "baseline" | "axis"))
            .then_some(Cow::Borrowed(trimmed))
            .filter(|s| !s.is_empty() && s.len() <= 64),
        "columnspan" | "rowspan" => trimmed
            .parse::<u32>()
            .ok()
            .filter(|&n| (1..=32).contains(&n))
            .map(|n| Cow::Owned(n.to_string())),
        "width" | "lspace" | "rspace" | "linethickness"
            if matches!(element.to_ascii_lowercase().as_str(), "mspace" | "mo" | "mfrac") =>
        {
            is_safe_mathml_length(trimmed).then_some(Cow::Borrowed(trimmed))
        }
        _ => return MathMlAttrFilter::NotHandled,
    };
    filtered.map_or(MathMlAttrFilter::Drop, MathMlAttrFilter::Keep)
}

fn is_safe_mathml_length(raw: &str) -> bool {
    if matches!(
        raw,
        "thin"
            | "medium"
            | "thick"
            | "verythinmathspace"
            | "thinmathspace"
            | "mediummathspace"
            | "thickmathspace"
            | "verythickmathspace"
            | "0"
    ) {
        return true;
    }
    if raw.is_empty() || raw.len() > 16 {
        return false;
    }
    let unit = ["em", "ex", "px", "pt", "%"].iter().find(|&&u| raw.ends_with(u));
    let Some(&u) = unit else {
        return false;
    };
    let num_str = &raw[..raw.len() - u.len()];
    let Ok(val) = num_str.parse::<f32>() else {
        return false;
    };
    if !val.is_finite() {
        return false;
    }
    match u {
        "em" | "ex" => (-4.0..=12.0).contains(&val),
        "px" | "pt" => (-32.0..=96.0).contains(&val),
        "%" => (0.0..=300.0).contains(&val),
        _ => false,
    }
}

/// Validates a DOM `id` attribute and prefixes it with `prose-` (idempotently) so article anchors
/// can never collide with Roche's own page element IDs.
#[must_use]
pub(crate) fn normalize_prose_id(raw: &str) -> Option<Cow<'_, str>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if !trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b':'))
    {
        return None;
    }
    if let Some(rest) = strip_prefix_ignore_ascii_case(trimmed, "prose-") {
        if rest.is_empty() || rest.len() > MAX_PROSE_ID_LEN {
            return None;
        }
        return Some(Cow::Borrowed(trimmed));
    }
    if trimmed.len() > MAX_PROSE_ID_LEN {
        return None;
    }
    Some(Cow::Owned(format!("prose-{trimmed}")))
}

/// Returns `true` for HTML5 void elements that never carry a closing tag.
#[must_use]
pub(crate) fn is_void_tag(tag: &str) -> bool {
    matches!(
        tag,
        "area"
            | "base"
            | "br"
            | "col"
            | "embed"
            | "hr"
            | "img"
            | "input"
            | "link"
            | "meta"
            | "param"
            | "source"
            | "track"
            | "wbr"
    )
}

/// Returns `true` for HTML block-level container elements (expects lowercase ASCII tag name).
#[must_use]
pub(crate) fn is_block_tag(tag: &str) -> bool {
    matches!(
        tag,
        "address"
            | "article"
            | "aside"
            | "blockquote"
            | "caption"
            | "center"
            | "dd"
            | "details"
            | "div"
            | "dl"
            | "dt"
            | "figcaption"
            | "figure"
            | "footer"
            | "form"
            | "h1"
            | "h2"
            | "h3"
            | "h4"
            | "h5"
            | "h6"
            | "header"
            | "hgroup"
            | "hr"
            | "li"
            | "main"
            | "nav"
            | "ol"
            | "p"
            | "pre"
            | "section"
            | "summary"
            | "table"
            | "tbody"
            | "td"
            | "tfoot"
            | "th"
            | "thead"
            | "tr"
            | "ul"
    )
}

/// Returns `true` for `<br>` or any HTML block-level element (expects lowercase ASCII tag name).
#[must_use]
pub(crate) fn is_block_or_break_tag(tag: &str) -> bool {
    tag == "br" || is_block_tag(tag)
}

fn matches_ascii_tag_lowercase<const MAX_LEN: usize>(
    tag: &str,
    predicate: impl FnOnce(&str) -> bool,
) -> bool {
    let bytes = tag.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_LEN || !bytes.is_ascii() {
        return false;
    }
    let mut buf = [0u8; MAX_LEN];
    for (dst, &src) in buf.iter_mut().zip(bytes) {
        *dst = src.to_ascii_lowercase();
    }
    std::str::from_utf8(&buf[..bytes.len()]).is_ok_and(predicate)
}

/// ASCII case-insensitive variant of [`is_block_or_break_tag`] without heap allocation.
#[must_use]
pub(crate) fn is_block_or_break_tag_ignore_ascii_case(tag: &str) -> bool {
    // 10 is the exact max byte length across `is_block_tag` (`blockquote` / `figcaption`).
    matches_ascii_tag_lowercase::<10>(tag, is_block_or_break_tag)
}

/// Returns `true` for core prose HTML block container tags (`p`, `div`, `ul`, `ol`, `li`,
/// `h1`–`h6`, `blockquote`, `pre`, `table`) matched ASCII case-insensitively without allocation.
///
/// Intentionally excludes semantic tags frequently used as CLI/prose angle-bracket placeholders
/// (`<address>`, `<header>`, `<main>`, `<summary>`, `<form>`).
#[must_use]
pub(crate) fn is_core_prose_block_tag_ignore_ascii_case(tag: &str) -> bool {
    // 10 is the exact max byte length in this set (`blockquote`).
    matches_ascii_tag_lowercase::<10>(tag, |lower| {
        matches!(
            lower,
            "p" | "div"
                | "ul"
                | "ol"
                | "li"
                | "h1"
                | "h2"
                | "h3"
                | "h4"
                | "h5"
                | "h6"
                | "blockquote"
                | "pre"
                | "table"
        )
    })
}

/// Parses a non-negative HTML pixel dimension attribute (e.g. `"32"`, `"32px"`, `"0"`), rejecting
/// percentages, negative numbers, and values overflowing `i32`.
#[must_use]
pub(crate) fn parse_non_negative_html_pixel_dimension(raw: &str) -> Option<u32> {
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

const fn is_small_icon_dimension(width: Option<u32>, height: Option<u32>) -> bool {
    matches!(width, Some(w) if w <= MIN_CONTENT_IMG_DIMENSION_PX)
        || matches!(height, Some(h) if h <= MIN_CONTENT_IMG_DIMENSION_PX)
}

pub(super) fn has_emoji_image_class(class_attr: Option<&str>) -> bool {
    class_attr.is_some_and(|cls| {
        // `b"smiley"` also covers `wp-smiley`.
        contains_ascii_case_insensitive(cls, b"emoji")
            || contains_ascii_case_insensitive(cls, b"smiley")
    })
}

pub(super) fn is_footnote_backarrow_alt(alt: &str) -> bool {
    let mut chars =
        alt.chars().filter(|&c| !c.is_whitespace() && !matches!(c, '\u{FE0E}' | '\u{FE0F}'));
    chars.next() == Some('↩') && chars.next().is_none()
}

/// Returns `true` when an `<img>` element's metadata marks it as a non-content image (small icon
/// `<= 32px`, `WordPress`/emoji CSS class, or footnote backarrow `alt` text).
#[must_use]
pub(super) fn is_rejected_content_img_attrs(
    width: Option<u32>,
    height: Option<u32>,
    class_attr: Option<&str>,
    alt_attr: Option<&str>,
) -> bool {
    is_small_icon_dimension(width, height)
        || has_emoji_image_class(class_attr)
        || alt_attr.is_some_and(is_footnote_backarrow_alt)
}

/// Validates and resolves a candidate thumbnail `<img>` from parsed HTML attributes, rejecting tiny
/// icons (`<= 32px`), `WordPress` smilies/emojis, footnote backarrows, SVGs, and non-public URLs.
#[must_use]
pub(crate) fn resolve_thumbnail_from_img_attrs(
    src: Option<&str>,
    width: Option<&str>,
    height: Option<&str>,
    class_attr: Option<&str>,
    alt_attr: Option<&str>,
    base_url: Option<&Url>,
) -> Option<String> {
    let parsed_width = width.and_then(parse_non_negative_html_pixel_dimension);
    let parsed_height = height.and_then(parse_non_negative_html_pixel_dimension);
    if is_rejected_content_img_attrs(parsed_width, parsed_height, class_attr, alt_attr) {
        return None;
    }

    resolve_and_validate_thumbnail_url(src?, base_url)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_prose_id_is_safe_and_idempotent() {
        assert_eq!(normalize_prose_id("fn:1").as_deref(), Some("prose-fn:1"));
        assert_eq!(normalize_prose_id("prose-fn:1").as_deref(), Some("prose-fn:1"));
        assert_eq!(normalize_prose_id("has space"), None);
        assert_eq!(normalize_prose_id(""), None);
    }

    #[test]
    fn test_block_tag_ignore_ascii_case_helpers() {
        for tag in ["BLOCKQUOTE", "FigCaption", "BR", "P", "Div", "H6", "TABLE"] {
            assert!(is_block_or_break_tag_ignore_ascii_case(tag), "expected true for {tag}");
        }
        for non_block in ["", "span", "B", "a", "superlongtagname", "p\u{00e9}"] {
            assert!(
                !is_block_or_break_tag_ignore_ascii_case(non_block),
                "expected false for {non_block}"
            );
        }

        for core in ["P", "DIV", "BLOCKQUOTE", "Pre", "H1", "Table", "UL", "OL", "LI"] {
            assert!(is_core_prose_block_tag_ignore_ascii_case(core), "expected true for {core}");
        }
        for excluded in ["address", "header", "main", "summary", "form", "br", "span", "figcaption"]
        {
            assert!(
                !is_core_prose_block_tag_ignore_ascii_case(excluded),
                "expected false for {excluded}"
            );
        }
    }

    #[test]
    fn test_resolve_thumbnail_from_img_attrs_rejects_icons_emojis_and_backarrows() {
        let base = Url::parse("https://example.com/post/").ok();
        assert_eq!(
            resolve_thumbnail_from_img_attrs(
                Some("/zero.png"),
                Some("0"),
                None,
                None,
                None,
                base.as_ref()
            ),
            None
        );
        assert_eq!(
            resolve_thumbnail_from_img_attrs(
                Some("/icon.png"),
                Some("32px"),
                None,
                None,
                None,
                base.as_ref()
            ),
            None
        );
        assert_eq!(
            resolve_thumbnail_from_img_attrs(
                Some("/smile.png"),
                None,
                None,
                Some("WP-Smiley"),
                None,
                base.as_ref()
            ),
            None
        );
        assert_eq!(
            resolve_thumbnail_from_img_attrs(
                Some("/back.png"),
                None,
                None,
                None,
                Some("↩\u{FE0F}"),
                base.as_ref()
            ),
            None
        );
        assert_eq!(
            resolve_thumbnail_from_img_attrs(
                Some("/hero.png"),
                Some("33px"),
                Some("40"),
                None,
                Some("Hero"),
                base.as_ref()
            )
            .as_deref(),
            Some("https://example.com/hero.png")
        );
    }
}
