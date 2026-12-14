use std::borrow::Cow;

use url::Url;

use crate::url_guard::{resolve_and_validate_thumbnail_url, validate_public_url};

const MAX_PROSE_ID_LEN: usize = 128;

/// Container tags whose entire contents must be discarded during head/image/feed metadata scans.
pub const META_CLEAN_CONTENT_TAGS: [&str; 6] =
    ["script", "style", "svg", "noscript", "template", "math"];

/// Container tags whose entire contents must be discarded during article prose preprocessing and
/// final sanitization.
pub const PROSE_CLEAN_CONTENT_TAGS: [&str; 15] = [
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
];

/// Container tags whose contents are discarded during plain-text extraction (every tag in
/// [`PROSE_CLEAN_CONTENT_TAGS`] plus `MathML` `<annotation>` / `<annotation-xml>` so presentation
/// `MathML` text is preserved without doubling hidden TeX/source annotations).
pub(crate) const PLAIN_TEXT_SKIP_TAGS: [&str; 17] = [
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
    "annotation",
    "annotation-xml",
];

/// Strictly safe presentation `MathML` element allowlist shared across HTML preprocessing and
/// sanitization.
pub const SAFE_MATHML_TAGS: [&str; 22] = [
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
pub enum MathMlAttrFilter<'a> {
    Keep(Cow<'a, str>),
    Drop,
    NotHandled,
}

/// Configures an `ammonia::Builder` to preserve strictly safe presentation `MathML` tags and
/// non-URL layout attributes while stripping `<annotation>` / `<annotation-xml>` subtrees.
pub fn configure_safe_mathml(builder: &mut ammonia::Builder<'_>) {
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
pub fn filter_mathml_layout_attr<'a>(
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
pub fn normalize_prose_id(raw: &str) -> Option<Cow<'_, str>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_PROSE_ID_LEN {
        return None;
    }
    if !trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b':'))
    {
        return None;
    }
    if trimmed.len() > 6 && trimmed[..6].eq_ignore_ascii_case("prose-") {
        Some(Cow::Borrowed(trimmed))
    } else {
        Some(Cow::Owned(format!("prose-{trimmed}")))
    }
}

/// Resolves an HTML canonical URL (`<link rel="canonical">` or `<meta property="og:url">`)
/// against `fallback_base`, enforcing public HTTP(S) safety and rejecting internal `.roche.local`
/// hosts.
#[must_use]
pub fn resolve_public_canonical_url(raw: &str, fallback_base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let candidate = match Url::parse(trimmed) {
        Ok(u) => u,
        Err(url::ParseError::RelativeUrlWithoutBase) => fallback_base?.join(trimmed).ok()?,
        Err(_) => return None,
    };
    if !matches!(candidate.scheme(), "http" | "https") {
        return None;
    }
    if let Some(host) = candidate.host_str()
        && (host.eq_ignore_ascii_case("roche.local")
            || host.to_ascii_lowercase().ends_with(".roche.local"))
    {
        return None;
    }
    validate_public_url(&candidate).ok()?;
    Some(candidate)
}

/// Returns `true` for HTML5 void elements that never carry a closing tag.
#[must_use]
pub fn is_void_tag(tag: &str) -> bool {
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

/// Returns `true` for HTML block-level container elements.
#[must_use]
pub fn is_block_tag(tag: &str) -> bool {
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

/// Validates and resolves a candidate thumbnail `<img>` from parsed HTML attributes, rejecting tiny
/// icons (`<= 32px`), `WordPress` smilies/emojis, footnote backarrows, SVGs, and non-public URLs.
#[must_use]
pub fn resolve_thumbnail_from_img_attrs(
    src: Option<&str>,
    width: Option<&str>,
    height: Option<&str>,
    class_attr: Option<&str>,
    alt_attr: Option<&str>,
    base_url: Option<&Url>,
) -> Option<String> {
    if width.is_some_and(is_small_thumbnail_dimension)
        || height.is_some_and(is_small_thumbnail_dimension)
    {
        return None;
    }

    if let Some(cls) = class_attr {
        let lower = cls.to_ascii_lowercase();
        if lower.contains("wp-smiley") || lower.contains("emoji") || lower.contains("smiley") {
            return None;
        }
    }

    if alt_attr.is_some_and(|a| matches!(a.trim(), "↩" | "↩︎")) {
        return None;
    }

    resolve_and_validate_thumbnail_url(src?, base_url)
}

fn is_small_thumbnail_dimension(raw: &str) -> bool {
    let trimmed = raw.trim().trim_end_matches("px").trim();
    trimmed.parse::<u32>().is_ok_and(|dim| dim <= 32)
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
    fn test_resolve_public_canonical_url_rejects_internal_and_non_http() {
        let base = Url::parse("https://example.org/posts/").expect("valid base");
        assert_eq!(
            resolve_public_canonical_url("/about", Some(&base)).as_ref().map(Url::as_str),
            Some("https://example.org/about")
        );
        assert!(resolve_public_canonical_url("https://roche.local/doc", None).is_none());
        assert!(resolve_public_canonical_url("http://127.0.0.1/doc", None).is_none());
        assert!(resolve_public_canonical_url("javascript:alert(1)", None).is_none());
    }
}
