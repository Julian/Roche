use std::{borrow::Cow, collections::HashMap, fmt::Write as _};

use crate::{
    html::{
        dom::{DomElement, DomNode, parse_html_fragment},
        policy::PLAIN_TEXT_SKIP_TAGS,
    },
    html_escape::{escape_html, push_escaped_html},
    xml_util::decode_html_entities,
};

const MAX_INLINE_MATH_LEN: usize = 240;
const MAX_DISPLAY_MATH_LEN: usize = 2048;
const MAX_MATH_DEPTH: usize = 16;
const MAX_INLINE_HTML_DEPTH: usize = 8;
const MAX_INLINE_TAG_BYTES: usize = 1024;
const MAX_MATHML_DOM_DEPTH: usize = 32;

/// Vertical baseline shift for a styled inline-math text run.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MathScript {
    Normal,
    Subscript,
    Superscript,
}

/// Coalesced styled text run emitted by [`render_inline_math_styled_runs`] for rich-text UI
/// toolkits (e.g. Jetpack Compose `AnnotatedString`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StyledMathRun {
    pub text: String,
    pub italic: bool,
    pub bold: bool,
    pub script: MathScript,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum InlineFormat {
    Italic,
    Bold,
    Sub,
    Sup,
}

impl InlineFormat {
    const fn html_tag(self) -> &'static str {
        match self {
            Self::Italic => "i",
            Self::Bold => "b",
            Self::Sub => "sub",
            Self::Sup => "sup",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum KnownTagKind {
    Format(InlineFormat),
    DropContent,
    VoidSpace,
    VoidSilent,
    VoidRequireAttrOrSlash,
    BlockStrip,
    InlineStrip,
}

enum InlineNode<'a> {
    Text(&'a str),
    SpaceBoundary,
    Format(InlineFormat, Vec<Self>),
    Math { expr: &'a str, display: bool },
}

fn strip_known_ns_prefix(raw_name: &str) -> (&str, bool) {
    if let Some((prefix, local)) = raw_name.split_once(':')
        && !local.is_empty()
        && (prefix.eq_ignore_ascii_case("jats")
            || prefix.eq_ignore_ascii_case("xhtml")
            || prefix.eq_ignore_ascii_case("html")
            || prefix.eq_ignore_ascii_case("mml"))
    {
        return (local, true);
    }
    (raw_name, false)
}

fn classify_known_tag(local_lower: &str) -> Option<KnownTagKind> {
    Some(match local_lower {
        "i" | "em" | "cite" | "italic" => KnownTagKind::Format(InlineFormat::Italic),
        "b" | "strong" | "bold" => KnownTagKind::Format(InlineFormat::Bold),
        "sub" => KnownTagKind::Format(InlineFormat::Sub),
        "sup" => KnownTagKind::Format(InlineFormat::Sup),
        "script" | "style" | "noscript" | "template" | "svg" | "iframe" | "object" | "embed"
        | "noembed" | "noframes" | "xmp" | "textarea" | "annotation" | "annotation-xml" => {
            KnownTagKind::DropContent
        }
        "br" | "hr" => KnownTagKind::VoidSpace,
        "wbr" => KnownTagKind::VoidSilent,
        "img" | "meta" | "link" | "input" | "source" | "col" | "area" | "base" | "param"
        | "track" => KnownTagKind::VoidRequireAttrOrSlash,
        "p" | "div" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "li" | "ul" | "ol"
        | "blockquote" | "pre" | "table" | "thead" | "tbody" | "tfoot" | "tr" | "td" | "th"
        | "dl" | "dt" | "dd" | "section" | "article" | "header" | "footer" | "aside" | "main"
        | "nav" | "figure" | "figcaption" | "address" | "details" | "summary" | "caption"
        | "center" | "form" | "hgroup" | "title" | "sec" | "abstract" => KnownTagKind::BlockStrip,
        "span" | "a" | "font" | "small" | "big" | "mark" | "code" | "kbd" | "samp" | "var"
        | "abbr" | "acronym" | "time" | "u" | "s" | "strike" | "del" | "ins" | "q" | "bdi"
        | "bdo" | "data" | "dfn" | "label" | "ruby" | "rb" | "rt" | "rp" | "rtc" | "tt"
        | "button" | "select" | "option" | "audio" | "video" | "picture" | "map" | "meter"
        | "progress" | "output" | "slot" | "sc" | "scp" | "monospace" | "underline"
        | "overline" | "roman" | "sans-serif" | "styled-content" | "named-content" | "ext-link"
        | "xref" | "uri" | "inline-formula" | "tex-math" | "alternatives" | "fn" | "email"
        | "abbrev" | "math" | "mrow" | "mi" | "mn" | "mo" | "mtext" | "mspace" | "msup"
        | "msub" | "msubsup" | "mfrac" | "msqrt" | "mroot" | "mover" | "munder" | "munderover"
        | "mstyle" | "mpadded" | "semantics" | "mtable" | "mtr" | "mtd" => {
            KnownTagKind::InlineStrip
        }
        _ => return None,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum OpenTagAttrs {
    None,
    BareOnly,
    HasValued,
}

struct ParsedOpenTag {
    local_lower: String,
    kind: KnownTagKind,
    attrs: OpenTagAttrs,
    self_closing: bool,
    has_ns_prefix: bool,
    is_all_lowercase: bool,
    end_idx: usize,
}

struct ParsedCloseTag {
    local_lower: String,
    kind: KnownTagKind,
    end_idx: usize,
}

fn parse_tag_name_slice(bytes: &[u8], start: usize) -> Option<usize> {
    let mut i = start;
    if !bytes.get(i).is_some_and(u8::is_ascii_alphabetic) {
        return None;
    }
    i += 1;
    let mut saw_colon = false;
    while i < bytes.len() {
        let b = bytes[i];
        if b.is_ascii_alphanumeric() || b == b'-' {
            i += 1;
        } else if b == b':' && !saw_colon {
            saw_colon = true;
            i += 1;
            if !bytes.get(i).is_some_and(u8::is_ascii_alphabetic) {
                return None;
            }
            i += 1;
        } else {
            break;
        }
    }
    Some(i)
}

fn parse_close_tag(text: &str, start: usize) -> Option<ParsedCloseTag> {
    let bytes = text.as_bytes();
    if bytes.get(start) != Some(&b'<') || bytes.get(start + 1) != Some(&b'/') {
        return None;
    }
    let name_end = parse_tag_name_slice(bytes, start + 2)?;
    let raw_name = &text[start + 2..name_end];
    let (local, _) = strip_known_ns_prefix(raw_name);
    let local_lower = local.to_ascii_lowercase();
    let kind = classify_known_tag(&local_lower)?;

    let mut i = name_end;
    let limit = (start + MAX_INLINE_TAG_BYTES).min(bytes.len());
    while i < limit && bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    if bytes.get(i) == Some(&b'>') {
        Some(ParsedCloseTag { local_lower, kind, end_idx: i + 1 })
    } else {
        None
    }
}

fn scan_open_tag_attrs(
    bytes: &[u8],
    name_end: usize,
    max_end: usize,
    scan_budget: &mut usize,
) -> Option<(OpenTagAttrs, bool, usize)> {
    let mut i = name_end;
    let mut attrs = OpenTagAttrs::None;
    while i < max_end {
        while i < max_end && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= max_end {
            break;
        }
        if bytes[i] == b'>' {
            *scan_budget = scan_budget.saturating_sub(i - name_end);
            return Some((attrs, false, i + 1));
        }
        if bytes[i] == b'/' && bytes.get(i + 1) == Some(&b'>') {
            *scan_budget = scan_budget.saturating_sub(i + 1 - name_end);
            return Some((attrs, true, i + 2));
        }
        if !(bytes[i].is_ascii_alphabetic() || matches!(bytes[i], b'_' | b':')) {
            *scan_budget = scan_budget.saturating_sub(i - name_end);
            return None;
        }
        if attrs == OpenTagAttrs::None {
            attrs = OpenTagAttrs::BareOnly;
        }
        i += 1;
        while i < max_end
            && (bytes[i].is_ascii_alphanumeric() || matches!(bytes[i], b'-' | b'_' | b':' | b'.'))
        {
            i += 1;
        }
        let after_attr_name = i;
        while i < max_end && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i < max_end && bytes[i] == b'=' {
            attrs = OpenTagAttrs::HasValued;
            i += 1;
            while i < max_end && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if i >= max_end {
                break;
            }
            i = match scan_attr_value(bytes, i, max_end) {
                Ok(next_i) => next_i,
                Err(furthest) => {
                    *scan_budget = scan_budget.saturating_sub(furthest.saturating_sub(name_end));
                    return None;
                }
            };
        } else if i == after_attr_name && i < max_end && !matches!(bytes[i], b'>' | b'/') {
            *scan_budget = scan_budget.saturating_sub(i - name_end);
            return None;
        }
    }
    *scan_budget = scan_budget.saturating_sub(i.saturating_sub(name_end));
    None
}

fn scan_attr_value(bytes: &[u8], start: usize, max_end: usize) -> Result<usize, usize> {
    if bytes[start] == b'"' || bytes[start] == b'\'' {
        let quote = bytes[start];
        let rel_end = memchr::memchr(quote, &bytes[start + 1..max_end]).ok_or(max_end)?;
        return Ok(start + 1 + rel_end + 1);
    }
    let mut i = start;
    while i < max_end {
        let b = bytes[i];
        if b.is_ascii_whitespace() || b == b'>' {
            break;
        }
        if b == b'/' && bytes.get(i + 1) == Some(&b'>') {
            break;
        }
        if matches!(b, b'<' | b'"' | b'\'' | b'`' | b'=') {
            return Err(i);
        }
        i += 1;
    }
    if i == start { Err(i) } else { Ok(i) }
}

fn parse_open_tag(text: &str, start: usize, scan_budget: &mut usize) -> Option<ParsedOpenTag> {
    let bytes = text.as_bytes();
    if bytes.get(start) != Some(&b'<') {
        return None;
    }
    let name_end = parse_tag_name_slice(bytes, start + 1)?;
    let raw_name = &text[start + 1..name_end];
    let (local, has_ns_prefix) = strip_known_ns_prefix(raw_name);
    let is_all_lowercase = !local.bytes().any(|b| b.is_ascii_uppercase());
    let local_lower = local.to_ascii_lowercase();
    let kind = classify_known_tag(&local_lower)?;

    let next_byte = *bytes.get(name_end)?;
    let (attrs, self_closing, end_idx) = if next_byte == b'>' {
        (OpenTagAttrs::None, false, name_end + 1)
    } else if next_byte == b'/' && bytes.get(name_end + 1) == Some(&b'>') {
        (OpenTagAttrs::None, true, name_end + 2)
    } else if next_byte.is_ascii_whitespace() && *scan_budget > 0 {
        let max_end = (start + MAX_INLINE_TAG_BYTES).min(bytes.len()).min(name_end + *scan_budget);
        scan_open_tag_attrs(bytes, name_end, max_end, scan_budget)?
    } else {
        return None;
    };

    Some(ParsedOpenTag {
        local_lower,
        kind,
        attrs,
        self_closing,
        has_ns_prefix,
        is_all_lowercase,
        end_idx,
    })
}

fn collect_last_close_positions(text: &str) -> HashMap<String, usize> {
    let mut positions = HashMap::new();
    let bytes = text.as_bytes();
    let mut cursor = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[cursor..]) {
        let pos = cursor + rel;
        if bytes.get(pos + 1) == Some(&b'/')
            && let Some(close) = parse_close_tag(text, pos)
        {
            positions.insert(close.local_lower, pos);
            cursor = close.end_idx;
            continue;
        }
        cursor = pos + 1;
    }
    positions
}

fn find_next_close_tag_end(text: &str, start: usize, target_local_lower: &str) -> Option<usize> {
    let bytes = text.as_bytes();
    let mut cursor = start;
    while let Some(rel) = memchr::memchr(b'<', &bytes[cursor..]) {
        let pos = cursor + rel;
        if bytes.get(pos + 1) == Some(&b'/')
            && let Some(close) = parse_close_tag(text, pos)
            && close.local_lower == target_local_lower
        {
            return Some(close.end_idx);
        }
        cursor = pos + 1;
    }
    None
}

fn is_preceded_by_ident_char(text: &str, idx: usize) -> bool {
    text[..idx]
        .chars()
        .next_back()
        .is_some_and(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | ':'))
}

fn is_followed_by_alnum(text: &str, idx: usize) -> bool {
    text[idx..].chars().next().is_some_and(char::is_alphanumeric)
}

fn should_accept_open_tag(
    text: &str,
    start: usize,
    tag: &ParsedOpenTag,
    last_close: &HashMap<String, usize>,
) -> bool {
    let has_close = last_close.get(&tag.local_lower).is_some_and(|&pos| pos > start);
    should_accept_open_tag_with_close(text, start, tag, has_close)
}

fn should_accept_open_tag_with_close(
    text: &str,
    start: usize,
    tag: &ParsedOpenTag,
    has_close: bool,
) -> bool {
    if tag.attrs == OpenTagAttrs::BareOnly && !has_close && !tag.self_closing {
        return false;
    }
    // Single-letter uppercase generic type arguments glued to an identifier (`Vec<I>`, `Box<B>`,
    // `Option<U>`, `Arc<P>`) must never be mistaken for HTML tags even when a matching lowercase
    // closing tag (`</i>`, `</b>`, ...) appears later in the title.
    if tag.local_lower.len() == 1
        && !tag.is_all_lowercase
        && tag.attrs == OpenTagAttrs::None
        && !tag.has_ns_prefix
        && !tag.self_closing
        && is_preceded_by_ident_char(text, start)
    {
        return false;
    }
    let has_valued_attr = tag.attrs == OpenTagAttrs::HasValued;
    match tag.kind {
        KnownTagKind::VoidSpace | KnownTagKind::VoidSilent => true,
        KnownTagKind::VoidRequireAttrOrSlash => {
            has_valued_attr || tag.self_closing || tag.has_ns_prefix
        }
        KnownTagKind::DropContent => tag.self_closing || has_close,
        KnownTagKind::Format(_) | KnownTagKind::BlockStrip => {
            tag.self_closing
                || has_close
                || has_valued_attr
                || tag.has_ns_prefix
                || matches!(tag.local_lower.as_str(), "italic" | "bold")
                || (tag.is_all_lowercase
                    && !is_preceded_by_ident_char(text, start)
                    && is_followed_by_alnum(text, tag.end_idx))
        }
        KnownTagKind::InlineStrip => {
            tag.self_closing || has_close || has_valued_attr || tag.has_ns_prefix
        }
    }
}

fn contains_encoded_lt(raw: &str) -> bool {
    if !raw.contains('&') {
        return false;
    }
    let bytes = raw.as_bytes();
    let mut cursor = 0usize;
    while let Some(rel) = memchr::memchr(b'&', &bytes[cursor..]) {
        let amp = cursor + rel;
        let rest = &bytes[amp..];
        if rest.len() >= 4 && rest[..4].eq_ignore_ascii_case(b"&lt;") {
            return true;
        }
        if rest.starts_with(b"&#")
            && let Some(semi) = memchr::memchr(b';', &rest[2..rest.len().min(12)])
        {
            let body = &raw[amp + 2..amp + 2 + semi];
            let code = body
                .strip_prefix('x')
                .or_else(|| body.strip_prefix('X'))
                .map_or_else(|| body.parse::<u32>().ok(), |hex| u32::from_str_radix(hex, 16).ok());
            if code == Some(u32::from(b'<')) {
                return true;
            }
        }
        cursor = amp + 1;
    }
    false
}

fn has_balanced_safe_inline_html_tag(decoded: &str) -> bool {
    if !decoded.contains("</") {
        return false;
    }
    let last_close = collect_last_close_positions(decoded);
    if last_close.is_empty() {
        return false;
    }
    let bytes = decoded.as_bytes();
    let mut scan_budget = decoded.len().saturating_mul(2).max(2048);
    let mut cursor = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[cursor..]) {
        let pos = cursor + rel;
        if let Some(open) = parse_open_tag(decoded, pos, &mut scan_budget) {
            if matches!(
                open.kind,
                KnownTagKind::Format(_) | KnownTagKind::InlineStrip | KnownTagKind::BlockStrip
            ) && last_close.get(&open.local_lower).is_some_and(|&close_pos| close_pos > pos)
            {
                return true;
            }
            cursor = open.end_idx;
        } else {
            cursor = pos + 1;
        }
    }
    false
}

/// Unwraps one layer of HTML entity encoding ONLY when `raw` contains no literal `<` yet decoding
/// reveals at least one balanced, non-script HTML/JATS tag pair (such as `&lt;i&gt;Nature&lt;/i&gt;`
/// or `&lt;span class=&quot;x&quot;&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt;`).
///
/// Unpaired encoded tags like `"Using &lt;div&gt; in HTML"` or `"Comparing &lt;i&gt; and &lt;em&gt;"`
/// are left untouched so leaf text decoding renders them as literal tags rather than active markup.
fn maybe_decode_balanced_encoded_tags(raw: &str) -> Cow<'_, str> {
    if raw.contains('<') || !contains_encoded_lt(raw) {
        return Cow::Borrowed(raw);
    }
    let decoded = decode_html_entities(raw);
    if decoded.contains('<') && has_balanced_safe_inline_html_tag(&decoded) {
        Cow::Owned(decoded)
    } else {
        Cow::Borrowed(raw)
    }
}

struct FormatFrame<'a> {
    format: InlineFormat,
    children: Vec<InlineNode<'a>>,
}

struct InlineTreeBuilder<'a> {
    root: Vec<InlineNode<'a>>,
    format_stack: Vec<FormatFrame<'a>>,
}

impl<'a> InlineTreeBuilder<'a> {
    const fn new() -> Self {
        Self { root: Vec::new(), format_stack: Vec::new() }
    }

    fn current_children_mut(&mut self) -> &mut Vec<InlineNode<'a>> {
        self.format_stack.last_mut().map_or(&mut self.root, |f| &mut f.children)
    }

    fn push_node(&mut self, node: InlineNode<'a>) {
        self.current_children_mut().push(node);
    }

    fn push_text(&mut self, text: &'a str) {
        if !text.is_empty() {
            self.push_node(InlineNode::Text(text));
        }
    }

    fn push_space_boundary(&mut self) {
        let target = self.current_children_mut();
        if !matches!(target.last(), Some(InlineNode::SpaceBoundary)) {
            target.push(InlineNode::SpaceBoundary);
        }
    }

    fn open_format(&mut self, fmt: InlineFormat) {
        if self.format_stack.len() >= MAX_INLINE_HTML_DEPTH {
            return;
        }
        if self.format_stack.iter().any(|f| f.format == fmt) {
            return;
        }
        self.format_stack.push(FormatFrame { format: fmt, children: Vec::new() });
    }

    fn close_format(&mut self, fmt: InlineFormat) {
        let Some(pos) = self.format_stack.iter().rposition(|f| f.format == fmt) else {
            return;
        };
        let mut reopened: Vec<InlineFormat> = Vec::new();
        while self.format_stack.len() > pos + 1 {
            if let Some(frame) = self.format_stack.pop() {
                reopened.push(frame.format);
                self.commit_format_frame(frame);
            }
        }
        if let Some(matched) = self.format_stack.pop() {
            self.commit_format_frame(matched);
        }
        for inner_fmt in reopened.into_iter().rev() {
            self.open_format(inner_fmt);
        }
    }

    fn commit_format_frame(&mut self, frame: FormatFrame<'a>) {
        if !frame.children.is_empty() {
            self.push_node(InlineNode::Format(frame.format, frame.children));
        }
    }

    fn finish(mut self) -> Vec<InlineNode<'a>> {
        while let Some(frame) = self.format_stack.pop() {
            self.commit_format_frame(frame);
        }
        self.root
    }
}

fn apply_accepted_open_tag(
    text: &str,
    open: &ParsedOpenTag,
    builder: &mut InlineTreeBuilder<'_>,
) -> usize {
    match open.kind {
        KnownTagKind::DropContent => {
            if open.self_closing {
                open.end_idx
            } else {
                find_next_close_tag_end(text, open.end_idx, &open.local_lower)
                    .unwrap_or(open.end_idx)
            }
        }
        KnownTagKind::VoidSpace | KnownTagKind::BlockStrip => {
            builder.push_space_boundary();
            open.end_idx
        }
        KnownTagKind::VoidSilent
        | KnownTagKind::VoidRequireAttrOrSlash
        | KnownTagKind::InlineStrip => open.end_idx,
        KnownTagKind::Format(fmt) => {
            if !open.self_closing {
                builder.open_format(fmt);
            }
            open.end_idx
        }
    }
}

fn apply_close_tag(close: &ParsedCloseTag, builder: &mut InlineTreeBuilder<'_>) {
    match close.kind {
        KnownTagKind::Format(fmt) => builder.close_format(fmt),
        KnownTagKind::BlockStrip => builder.push_space_boundary(),
        KnownTagKind::InlineStrip
        | KnownTagKind::DropContent
        | KnownTagKind::VoidSpace
        | KnownTagKind::VoidSilent
        | KnownTagKind::VoidRequireAttrOrSlash => {}
    }
}

/// Parses inline `$...$` / `$$...$$` math and safe bounded HTML/JATS inline tags in a single
/// guaranteed-O(N) pass.
fn parse_inline_nodes(text: &str) -> Vec<InlineNode<'_>> {
    let has_lt = text.contains('<');
    let has_dollar = text.contains('$');
    if !has_lt && !has_dollar {
        return if text.is_empty() { Vec::new() } else { vec![InlineNode::Text(text)] };
    }

    let last_close = if has_lt && text.contains("</") {
        collect_last_close_positions(text)
    } else {
        HashMap::new()
    };
    let last_gt = if has_lt { text.rfind('>') } else { None };
    let mut scan_budget = text.len().saturating_mul(2).max(2048);

    let bytes = text.as_bytes();
    let mut builder = InlineTreeBuilder::new();
    let mut i = 0usize;
    let mut plain_start = 0usize;

    while i < bytes.len() {
        let b = bytes[i];
        if b == b'$' {
            if is_escaped_dollar(bytes, i, plain_start) {
                i += 1;
                continue;
            }
            let is_display = bytes.get(i + 1) == Some(&b'$');
            let found = if is_display {
                find_display_math_end(text, i + 2).map(|end| (i + 2, end, end + 2, true))
            } else {
                find_inline_math_end(text, i + 1).map(|end| (i + 1, end, end + 1, false))
            };
            if let Some((expr_start, expr_end, next_i, display)) = found {
                builder.push_text(&text[plain_start..i]);
                builder.push_node(InlineNode::Math { expr: &text[expr_start..expr_end], display });
                i = next_i;
                plain_start = next_i;
            } else {
                i += if is_display { 2 } else { 1 };
            }
            continue;
        }

        if b == b'<' && last_gt.is_some_and(|gt| gt > i) {
            if bytes[i..].starts_with(b"<!--") {
                builder.push_text(&text[plain_start..i]);
                let next_i = memchr::memmem::find(&bytes[i + 4..], b"-->")
                    .map_or(bytes.len(), |rel| i + 4 + rel + 3);
                i = next_i;
                plain_start = next_i;
                continue;
            }
            if bytes.get(i + 1) == Some(&b'/')
                && let Some(close) = parse_close_tag(text, i)
            {
                builder.push_text(&text[plain_start..i]);
                apply_close_tag(&close, &mut builder);
                i = close.end_idx;
                plain_start = close.end_idx;
                continue;
            }
            if let Some(open) = parse_open_tag(text, i, &mut scan_budget)
                && should_accept_open_tag(text, i, &open, &last_close)
            {
                builder.push_text(&text[plain_start..i]);
                let next_i = apply_accepted_open_tag(text, &open, &mut builder);
                i = next_i;
                plain_start = next_i;
                continue;
            }
        }

        i += 1;
    }

    builder.push_text(&text[plain_start..]);
    builder.finish()
}

fn unescape_escaped_dollars(raw: &str) -> Cow<'_, str> {
    if !raw.contains("\\$") {
        return Cow::Borrowed(raw);
    }
    let bytes = raw.as_bytes();
    let mut out = String::with_capacity(raw.len());
    let mut chunk_start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'$' && is_escaped_dollar(bytes, i, chunk_start) {
            out.push_str(&raw[chunk_start..i - 1]);
            out.push('$');
            i += 1;
            chunk_start = i;
        } else {
            i += 1;
        }
    }
    if chunk_start < raw.len() {
        out.push_str(&raw[chunk_start..]);
    }
    Cow::Owned(out)
}

fn decode_leaf_text_for_render(raw: &str) -> Cow<'_, str> {
    let unescaped = unescape_escaped_dollars(raw);
    if !unescaped.contains('&') {
        return unescaped;
    }
    Cow::Owned(decode_html_entities(&unescaped))
}

const fn is_escaped_dollar(bytes: &[u8], dollar_idx: usize, min_idx: usize) -> bool {
    let mut backslashes = 0usize;
    let mut pos = dollar_idx;
    while pos > min_idx && bytes[pos - 1] == b'\\' {
        backslashes += 1;
        pos -= 1;
    }
    backslashes % 2 == 1
}

/// Lazily opens nested canonical formatting tags (`<i>`, `<b>`, `<sub>`, `<sup>`) only when real
/// visible content is emitted inside them, preventing empty or whitespace-only tags while ensuring
/// every opened tag is cleanly closed.
struct CanonicalTagEmitter {
    out: String,
    started: bool,
    pending_space: bool,
    last_ended_ws: bool,
    desired_tags: Vec<InlineFormat>,
    opened_depth: usize,
}

impl CanonicalTagEmitter {
    fn with_capacity(cap: usize) -> Self {
        Self {
            out: String::with_capacity(cap),
            started: false,
            pending_space: false,
            last_ended_ws: false,
            desired_tags: Vec::new(),
            opened_depth: 0,
        }
    }

    fn sync_open_tags(&mut self) {
        while self.opened_depth < self.desired_tags.len() {
            let tag = self.desired_tags[self.opened_depth].html_tag();
            self.out.push('<');
            self.out.push_str(tag);
            self.out.push('>');
            self.opened_depth += 1;
        }
    }

    fn close_down_to(&mut self, target_depth: usize) {
        while self.opened_depth > target_depth {
            self.opened_depth -= 1;
            let tag = self.desired_tags[self.opened_depth].html_tag();
            self.out.push_str("</");
            self.out.push_str(tag);
            self.out.push('>');
        }
    }

    fn flush_boundary_space_if_needed(&mut self, next_starts_ws: bool) {
        if self.pending_space {
            self.pending_space = false;
            if self.started && !self.last_ended_ws && !next_starts_ws {
                self.out.push(' ');
                self.last_ended_ws = true;
            }
        }
    }

    fn push_rendered_html_nodes(&mut self, nodes: &[InlineNode<'_>]) {
        for node in nodes {
            match node {
                InlineNode::SpaceBoundary => {
                    if self.started && !self.last_ended_ws {
                        self.pending_space = true;
                    }
                }
                InlineNode::Text(raw) => {
                    let decoded = decode_leaf_text_for_render(raw);
                    if decoded.is_empty() {
                        continue;
                    }
                    let has_non_ws = decoded.chars().any(|c| !c.is_whitespace());
                    let starts_ws = decoded.chars().next().is_some_and(char::is_whitespace);
                    let ends_ws = decoded.chars().last().is_some_and(char::is_whitespace);
                    if !has_non_ws {
                        // Emit pure whitespace outside unopened formatting tags so `<i> </i>`
                        // never produces empty italic tags.
                        if !self.pending_space {
                            push_escaped_html(&mut self.out, &decoded);
                            self.started = true;
                            self.last_ended_ws = true;
                        }
                        continue;
                    }
                    self.flush_boundary_space_if_needed(starts_ws);
                    self.sync_open_tags();
                    push_escaped_html(&mut self.out, &decoded);
                    self.started = true;
                    self.last_ended_ws = ends_ws;
                }
                InlineNode::Math { expr, display } => {
                    let mathml = render_latex_expr_to_mathml(expr, *display);
                    if mathml.is_empty() {
                        continue;
                    }
                    self.flush_boundary_space_if_needed(false);
                    self.sync_open_tags();
                    self.out.push_str(&mathml);
                    self.started = true;
                    self.last_ended_ws = false;
                }
                InlineNode::Format(fmt, children) => {
                    let prev_len = self.desired_tags.len();
                    self.desired_tags.push(*fmt);
                    self.push_rendered_html_nodes(children);
                    self.close_down_to(prev_len);
                    self.desired_tags.truncate(prev_len);
                }
            }
        }
    }

    fn push_normalized_text_leaf(
        &mut self,
        raw: &str,
        preserve_format: bool,
        node_has_next: bool,
        following_closes: FormatCloseMask,
    ) {
        let decoded = if raw.contains('&') {
            Cow::Owned(decode_html_entities(raw))
        } else {
            Cow::Borrowed(raw)
        };
        if decoded.is_empty() {
            return;
        }
        let starts_ws = decoded.chars().next().is_some_and(char::is_whitespace);
        let ends_ws = decoded.chars().last().is_some_and(char::is_whitespace);
        if starts_ws && self.started {
            self.pending_space = true;
        }
        let collapsed: String = decoded.split_whitespace().collect::<Vec<_>>().join(" ");
        if collapsed.is_empty() {
            if ends_ws && self.started {
                self.pending_space = true;
            }
            return;
        }
        let safe_leaf = if preserve_format {
            escape_active_tags_in_leaf(&collapsed, !ends_ws && node_has_next, following_closes)
        } else {
            Cow::Borrowed(collapsed.as_str())
        };
        if self.started && self.pending_space {
            // Space before the first word of an unopened formatting tag sits outside
            // the tag (`in <i>Nature</i>`), while interior spaces stay inside
            // (`<i>Nature Reviews</i>`).
            self.out.push(' ');
        }
        self.pending_space = false;
        self.sync_open_tags();
        self.out.push_str(&safe_leaf);
        self.started = true;
        self.last_ended_ws = false;
        if ends_ws {
            self.pending_space = true;
        }
    }

    fn push_normalized_nodes(
        &mut self,
        nodes: &[InlineNode<'_>],
        preserve_format: bool,
        has_following_sibling: bool,
        outer_close_mask: FormatCloseMask,
    ) {
        let suffix_masks = if preserve_format {
            compute_following_format_masks(nodes, outer_close_mask)
        } else {
            Vec::new()
        };
        for (idx, node) in nodes.iter().enumerate() {
            let node_has_next = has_following_sibling || idx + 1 < nodes.len();
            let following_closes =
                if preserve_format { suffix_masks[idx] } else { FormatCloseMask::EMPTY };
            match node {
                InlineNode::SpaceBoundary => {
                    if self.started {
                        self.pending_space = true;
                    }
                }
                InlineNode::Text(raw) => {
                    self.push_normalized_text_leaf(
                        raw,
                        preserve_format,
                        node_has_next,
                        following_closes,
                    );
                }
                InlineNode::Math { expr, display } => {
                    let collapsed: String = expr.split_whitespace().collect::<Vec<_>>().join(" ");
                    if collapsed.is_empty() {
                        continue;
                    }
                    if self.started && self.pending_space {
                        self.out.push(' ');
                    }
                    self.pending_space = false;
                    self.sync_open_tags();
                    if *display {
                        self.out.push_str("$$");
                        self.out.push_str(&collapsed);
                        self.out.push_str("$$");
                    } else {
                        self.out.push('$');
                        self.out.push_str(&collapsed);
                        self.out.push('$');
                    }
                    self.started = true;
                    self.last_ended_ws = false;
                }
                InlineNode::Format(fmt, children) => {
                    if preserve_format {
                        let prev_len = self.desired_tags.len();
                        self.desired_tags.push(*fmt);
                        self.push_normalized_nodes(
                            children,
                            true,
                            node_has_next,
                            following_closes.with(*fmt),
                        );
                        self.close_down_to(prev_len);
                        self.desired_tags.truncate(prev_len);
                    } else {
                        self.push_normalized_nodes(
                            children,
                            false,
                            node_has_next,
                            FormatCloseMask::EMPTY,
                        );
                    }
                }
            }
        }
    }

    fn finish(mut self) -> String {
        self.close_down_to(0);
        self.out
    }
}

/// Bitmask of canonical closing tags (`</i>`, `</b>`, `</sub>`, `</sup>`) that can appear after
/// the current leaf in the normalized output (from enclosing formatting frames or following
/// sibling subtrees).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct FormatCloseMask(u8);

impl FormatCloseMask {
    const EMPTY: Self = Self(0);

    const fn bit(fmt: InlineFormat) -> u8 {
        match fmt {
            InlineFormat::Italic => 1 << 0,
            InlineFormat::Bold => 1 << 1,
            InlineFormat::Sub => 1 << 2,
            InlineFormat::Sup => 1 << 3,
        }
    }

    const fn with(self, fmt: InlineFormat) -> Self {
        Self(self.0 | Self::bit(fmt))
    }

    const fn union(self, other: Self) -> Self {
        Self(self.0 | other.0)
    }

    fn matches_local(self, local_lower: &str) -> bool {
        match local_lower {
            "i" => (self.0 & (1 << 0)) != 0,
            "b" => (self.0 & (1 << 1)) != 0,
            "sub" => (self.0 & (1 << 2)) != 0,
            "sup" => (self.0 & (1 << 3)) != 0,
            _ => false,
        }
    }
}

fn collect_format_mask_in_node(node: &InlineNode<'_>) -> FormatCloseMask {
    match node {
        InlineNode::Format(fmt, children) => {
            let mut mask = FormatCloseMask::EMPTY.with(*fmt);
            for child in children {
                mask = mask.union(collect_format_mask_in_node(child));
            }
            mask
        }
        InlineNode::Text(_) | InlineNode::SpaceBoundary | InlineNode::Math { .. } => {
            FormatCloseMask::EMPTY
        }
    }
}

fn compute_following_format_masks(
    nodes: &[InlineNode<'_>],
    outer_close_mask: FormatCloseMask,
) -> Vec<FormatCloseMask> {
    let mut masks = vec![FormatCloseMask::EMPTY; nodes.len()];
    let mut acc = outer_close_mask;
    for idx in (0..nodes.len()).rev() {
        masks[idx] = acc;
        acc = acc.union(collect_format_mask_in_node(&nodes[idx]));
    }
    masks
}

/// Re-encodes `<` / `>` ONLY for substrings inside a decoded leaf text run that
/// `parse_inline_nodes` would otherwise interpret as an active open tag, close tag, or HTML
/// comment (`<script>...</script>`, `<br>`, `</div>`, `<a href="/">`, `<!-- comment -->`,
/// `<i>foo`, etc.). Benign `<` such as `x < y`, `Vec<T>`, and `Using <div> in HTML` stay decoded.
///
/// When an escaped comment or open tag contains a nested `<` in its interior, only the leading
/// `<` is escaped and scanning continues at `pos + 1` so nested active tags are also escaped in
/// linear time.
fn escape_active_tags_in_leaf(
    decoded: &str,
    followed_by_adjacent_sibling: bool,
    following_closes: FormatCloseMask,
) -> Cow<'_, str> {
    if !decoded.contains('<') {
        return Cow::Borrowed(decoded);
    }
    let last_close =
        if decoded.contains("</") { collect_last_close_positions(decoded) } else { HashMap::new() };
    let bytes = decoded.as_bytes();
    let mut scan_budget = decoded.len().saturating_mul(2).max(2048);
    let mut out = String::new();
    let mut copied = 0usize;
    let mut cursor = 0usize;

    while let Some(rel) = memchr::memchr(b'<', &bytes[cursor..]) {
        let pos = cursor + rel;
        if bytes[pos..].starts_with(b"<!--") {
            if out.is_empty() {
                out.reserve(decoded.len() + 16);
            }
            out.push_str(&decoded[copied..pos]);
            if let Some(rel_end) = memchr::memmem::find(&bytes[pos + 4..], b"-->") {
                let end = pos + 4 + rel_end + 3;
                let interior = &decoded[pos + 1..end - 1];
                if !interior.contains('<') {
                    out.push_str("&lt;");
                    out.push_str(interior);
                    out.push_str("&gt;");
                    copied = end;
                    cursor = end;
                    continue;
                }
            }
            out.push_str("&lt;");
            copied = pos + 1;
            cursor = pos + 1;
            continue;
        }
        if bytes.get(pos + 1) == Some(&b'/')
            && let Some(close) = parse_close_tag(decoded, pos)
        {
            if out.is_empty() {
                out.reserve(decoded.len() + 16);
            }
            out.push_str(&decoded[copied..pos]);
            out.push_str("&lt;");
            out.push_str(&decoded[pos + 1..close.end_idx - 1]);
            out.push_str("&gt;");
            copied = close.end_idx;
            cursor = close.end_idx;
            continue;
        }
        if let Some(open) = parse_open_tag(decoded, pos, &mut scan_budget) {
            let has_close = last_close.get(&open.local_lower).is_some_and(|&p| p > pos)
                || following_closes.matches_local(&open.local_lower);
            let active = should_accept_open_tag_with_close(decoded, pos, &open, has_close)
                || (followed_by_adjacent_sibling
                    && open.end_idx == decoded.len()
                    && matches!(open.kind, KnownTagKind::Format(_) | KnownTagKind::BlockStrip)
                    && open.is_all_lowercase
                    && open.attrs == OpenTagAttrs::None
                    && !is_preceded_by_ident_char(decoded, pos));
            if active {
                if out.is_empty() {
                    out.reserve(decoded.len() + 16);
                }
                out.push_str(&decoded[copied..pos]);
                let interior = &decoded[pos + 1..open.end_idx - 1];
                out.push_str("&lt;");
                if interior.contains('<') {
                    copied = pos + 1;
                    cursor = pos + 1;
                } else {
                    out.push_str(interior);
                    out.push_str("&gt;");
                    copied = open.end_idx;
                    cursor = open.end_idx;
                }
                continue;
            }
        }
        cursor = pos + 1;
    }

    if out.is_empty() {
        Cow::Borrowed(decoded)
    } else {
        out.push_str(&decoded[copied..]);
        Cow::Owned(out)
    }
}

struct PlainStripEmitter {
    out: String,
    started: bool,
    pending_space: bool,
    last_ended_ws: bool,
}

impl PlainStripEmitter {
    fn with_capacity(cap: usize) -> Self {
        Self {
            out: String::with_capacity(cap),
            started: false,
            pending_space: false,
            last_ended_ws: false,
        }
    }

    fn push_nodes(&mut self, nodes: &[InlineNode<'_>]) {
        for node in nodes {
            match node {
                InlineNode::SpaceBoundary => {
                    if self.started && !self.last_ended_ws {
                        self.pending_space = true;
                    }
                }
                InlineNode::Text(raw) => {
                    let decoded = decode_leaf_text_for_render(raw);
                    if decoded.is_empty() {
                        continue;
                    }
                    let starts_ws = decoded.chars().next().is_some_and(char::is_whitespace);
                    let ends_ws = decoded.chars().last().is_some_and(char::is_whitespace);
                    if self.pending_space {
                        self.pending_space = false;
                        if self.started && !self.last_ended_ws && !starts_ws {
                            self.out.push(' ');
                        }
                    }
                    self.out.push_str(&decoded);
                    self.started = true;
                    self.last_ended_ws = ends_ws;
                }
                InlineNode::Math { expr, .. } => {
                    let plain = latex_expr_to_plain_text(expr);
                    if plain.is_empty() {
                        continue;
                    }
                    if self.pending_space {
                        self.pending_space = false;
                        if self.started && !self.last_ended_ws {
                            self.out.push(' ');
                        }
                    }
                    self.out.push_str(&plain);
                    self.started = true;
                    self.last_ended_ws = plain.chars().last().is_some_and(char::is_whitespace);
                }
                InlineNode::Format(_, children) => self.push_nodes(children),
            }
        }
    }
}

#[derive(Clone, Copy)]
struct StyledInlineCtx {
    italic: bool,
    bold: bool,
    script: MathScript,
}

impl Default for StyledInlineCtx {
    fn default() -> Self {
        Self { italic: false, bold: false, script: MathScript::Normal }
    }
}

fn emit_styled_inline_nodes(
    nodes: &[InlineNode<'_>],
    ctx: StyledInlineCtx,
    writer: &mut StyledMathWriter,
    started: &mut bool,
    pending_space: &mut bool,
    last_ended_ws: &mut bool,
) {
    for node in nodes {
        match node {
            InlineNode::SpaceBoundary => {
                if *started && !*last_ended_ws {
                    *pending_space = true;
                }
            }
            InlineNode::Text(raw) => {
                let decoded = decode_leaf_text_for_render(raw);
                if decoded.is_empty() {
                    continue;
                }
                let starts_ws = decoded.chars().next().is_some_and(char::is_whitespace);
                let ends_ws = decoded.chars().last().is_some_and(char::is_whitespace);
                if *pending_space {
                    *pending_space = false;
                    if *started && !*last_ended_ws && !starts_ws {
                        writer.push_run(" ", false, false, MathScript::Normal);
                    }
                }
                writer.push_run(&decoded, ctx.italic, ctx.bold, ctx.script);
                *started = true;
                *last_ended_ws = ends_ws;
            }
            InlineNode::Math { expr, .. } => {
                if let Some(math_nodes) = parse_latex_nodes(expr) {
                    if *pending_space {
                        *pending_space = false;
                        if *started && !*last_ended_ws {
                            writer.push_run(" ", false, false, MathScript::Normal);
                        }
                    }
                    let before_len = writer.runs.len();
                    let before_text_len = writer.runs.last().map_or(0, |r| r.text.len());
                    writer.write_math_expr(&math_nodes);
                    let wrote = writer.runs.len() > before_len
                        || writer.runs.last().is_some_and(|r| r.text.len() > before_text_len);
                    if wrote {
                        *started = true;
                        *last_ended_ws = writer
                            .runs
                            .last()
                            .and_then(|r| r.text.chars().last())
                            .is_some_and(char::is_whitespace);
                    }
                }
            }
            InlineNode::Format(fmt, children) => {
                let mut child_ctx = ctx;
                match fmt {
                    InlineFormat::Italic => child_ctx.italic = true,
                    InlineFormat::Bold => child_ctx.bold = true,
                    InlineFormat::Sub => child_ctx.script = MathScript::Subscript,
                    InlineFormat::Sup => child_ctx.script = MathScript::Superscript,
                }
                emit_styled_inline_nodes(
                    children,
                    child_ctx,
                    writer,
                    started,
                    pending_space,
                    last_ended_ws,
                );
            }
        }
    }
}

/// Normalizes an entry/item title for storage.
///
/// - Preserves canonical attribute-free `<i>`, `<b>`, `<sub>`, `<sup>` inline formatting tags
///   (normalizing `<em>`/`<cite>`/`<italic>` -> `<i>`, `<strong>`/`<bold>` -> `<b>`, supporting
///   safe bounded nesting and always balancing open tags).
/// - Strips all other known HTML/JATS tags (inserting spaces on block/`<br>` boundaries) and drops
///   HTML comments and `<script>`/`<style>` blocks.
/// - Preserves non-HTML angle brackets (`Vec<T>`, `Result<T, E>`, `Option<U>`, `x < y`), inline
///   `$...$` math, and escaped `\$`.
/// - Decodes HTML/XML named & numeric entities (rejecting NUL `&#0;`) without introducing active
///   tags or comments from encoded markup (guaranteeing strict idempotency and render equivalence),
///   and collapses whitespace.
#[must_use]
pub fn normalize_title_text(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let nodes = parse_inline_nodes(raw);
    let mut emitter = CanonicalTagEmitter::with_capacity(raw.len());
    emitter.push_normalized_nodes(&nodes, true, false, FormatCloseMask::EMPTY);
    emitter.finish()
}

/// Normalizes a feed title that may have been double-encoded in RSS `<title>` or Atom
/// `<title type="html">` (unwrapping one layer of balanced, safe inline HTML tags before
/// running [`normalize_title_text`]).
#[must_use]
pub fn normalize_feed_title_text(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let prepared = maybe_decode_balanced_encoded_tags(raw);
    normalize_title_text(&prepared)
}

/// Returns `true` when `text` contains at least one recognized inline formatting tag (`<i>`, `<b>`,
/// `<sub>`, `<sup>`, `<em>`, `<strong>`, `<cite>`, `<italic>`, `<bold>`).
#[must_use]
pub fn has_canonical_inline_format_tags(text: &str) -> bool {
    if !text.contains('<') {
        return false;
    }
    parse_inline_nodes(text).iter().any(|node| matches!(node, InlineNode::Format(_, _)))
}

/// Returns `true` when an unedited existing entry title should be healed to `candidate_title`.
///
/// Heals when:
/// - `existing_title` contains raw unnormalized HTML, entities, extra whitespace, or
///   double-encoded safe inline tags that normalize to `candidate_title` (or share its
///   math-stripped plain text), or
/// - `existing_title` lacks inline formatting tags and `candidate_title` adds canonical inline
///   formatting (`<i>`, `<b>`, `<sub>`, `<sup>`) for the exact same math-stripped plain text.
#[must_use]
pub fn should_heal_unnormalized_title(existing_title: &str, candidate_title: &str) -> bool {
    let trimmed_cand = candidate_title.trim();
    if trimmed_cand.is_empty() || trimmed_cand == existing_title {
        return false;
    }
    let norm_cand = normalize_title_text(trimmed_cand);
    if norm_cand.is_empty() || norm_cand == existing_title {
        return false;
    }
    let collapse = |s: &str| s.split_whitespace().collect::<Vec<_>>().join(" ");
    let plain_existing = collapse(&strip_inline_math_delimiters(existing_title));
    let plain_cand = collapse(&strip_inline_math_delimiters(&norm_cand));

    let norm_existing = normalize_title_text(existing_title);
    let unwrapped_existing = normalize_feed_title_text(existing_title);
    if norm_existing != existing_title || unwrapped_existing != existing_title {
        if norm_existing == norm_cand || unwrapped_existing == norm_cand {
            return true;
        }
        if !plain_existing.is_empty() && plain_existing == plain_cand {
            return true;
        }
    }

    has_canonical_inline_format_tags(&norm_cand)
        && !has_canonical_inline_format_tags(existing_title)
        && !plain_existing.is_empty()
        && plain_existing == plain_cand
}

/// Normalizes plain-only metadata text (feed titles, authors, chapter titles, plain descriptions).
///
/// Strips ALL known HTML/JATS tags (preserving inner text and block/`<br>` spacing), drops
/// comments and `<script>`/`<style>` blocks, decodes HTML/XML entities, preserves non-HTML
/// angle brackets (`Vec<T>`, `x < y`) and `$...$` math verbatim, and collapses whitespace.
#[must_use]
pub fn normalize_plain_text(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let nodes = parse_inline_nodes(raw);
    let mut emitter = CanonicalTagEmitter::with_capacity(raw.len());
    emitter.push_normalized_nodes(&nodes, false, false, FormatCloseMask::EMPTY);
    emitter.finish()
}

/// Normalizes plain-only feed metadata (RSS/Atom `type="html"` feed titles, descriptions, authors)
/// that may contain one layer of double-encoded balanced safe HTML tags.
#[must_use]
pub fn normalize_feed_plain_text(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let prepared = maybe_decode_balanced_encoded_tags(raw);
    normalize_plain_text(&prepared)
}

/// Normalizes multi-paragraph plain text while preserving `\n\n` paragraph breaks.
///
/// Splits on blank lines (including whitespace-only blank lines), applies
/// [`normalize_plain_text`] to each non-empty paragraph, and rejoins with `"\n\n"`.
#[must_use]
pub fn normalize_plain_paragraphs(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let mut paragraphs = Vec::new();
    let mut current = String::new();
    for line in normalized.split('\n') {
        if line.trim().is_empty() {
            if !current.is_empty() {
                let clean = normalize_plain_text(&current);
                if !clean.is_empty() {
                    paragraphs.push(clean);
                }
                current.clear();
            }
        } else {
            if !current.is_empty() {
                current.push('\n');
            }
            current.push_str(line);
        }
    }
    if !current.is_empty() {
        let clean = normalize_plain_text(&current);
        if !clean.is_empty() {
            paragraphs.push(clean);
        }
    }
    paragraphs.join("\n\n")
}

fn is_reader_markup_tag(local_lower: &str) -> bool {
    matches!(
        local_lower,
        "p" | "div"
            | "ul"
            | "ol"
            | "li"
            | "blockquote"
            | "pre"
            | "h1"
            | "h2"
            | "h3"
            | "h4"
            | "h5"
            | "h6"
            | "table"
            | "thead"
            | "tbody"
            | "tfoot"
            | "tr"
            | "td"
            | "th"
            | "dl"
            | "dt"
            | "dd"
            | "section"
            | "article"
            | "header"
            | "footer"
            | "aside"
            | "main"
            | "nav"
            | "figure"
            | "figcaption"
            | "details"
            | "summary"
            | "form"
            | "br"
            | "hr"
            | "img"
            | "a"
            | "math"
            | "audio"
            | "video"
            | "picture"
            | "iframe"
            | "svg"
    )
}

/// Returns `true` when `raw` contains genuine structural or rich HTML markup.
///
/// Detects block and rich embedded tags (`<p>`, `<div>`, `<ul>`, `<ol>`, `<li>`, `<blockquote>`,
/// `<pre>`, `<h1>`..`<h6>`, `<table>`, `<figure>`, `<br>`, `<hr>`, `<img ...>`, `<a href=...>`,
/// `<math>`).
///
/// Returns `false` for generic type syntax (`Vec<P>`, `Box<TR>`, `Arc<UL>`, `Box<BR>`), unpaired
/// prose tag references (`Using <div> in HTML`), inline math (`$x < p$`), and simple inline-only
/// formatting (`<i>`, `<b>`, `<sub>`, `<sup>`) that can render in plain paragraph components.
#[must_use]
pub fn contains_reader_html_markup(raw: &str) -> bool {
    if !raw.contains('<') || !raw.contains('>') {
        return false;
    }
    let last_close =
        if raw.contains("</") { collect_last_close_positions(raw) } else { HashMap::new() };
    let mut scan_budget = raw.len().saturating_mul(2).max(2048);
    let bytes = raw.as_bytes();
    let mut i = 0usize;
    let mut plain_start = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b'$' if !is_escaped_dollar(bytes, i, plain_start) => {
                let is_display = bytes.get(i + 1) == Some(&b'$');
                let found = if is_display {
                    find_display_math_end(raw, i + 2).map(|end| end + 2)
                } else {
                    find_inline_math_end(raw, i + 1).map(|end| end + 1)
                };
                if let Some(next_i) = found {
                    i = next_i;
                    plain_start = next_i;
                } else {
                    i += if is_display { 2 } else { 1 };
                }
            }
            b'<' if bytes[i..].starts_with(b"<!--") => {
                let next_i = memchr::memmem::find(&bytes[i + 4..], b"-->")
                    .map_or(bytes.len(), |rel| i + 4 + rel + 3);
                i = next_i;
                plain_start = next_i;
            }
            b'<' => {
                if let Some(open) = parse_open_tag(raw, i, &mut scan_budget) {
                    if is_reader_markup_tag(&open.local_lower)
                        && should_accept_open_tag(raw, i, &open, &last_close)
                    {
                        let is_break_generic_false_positive =
                            matches!(open.local_lower.as_str(), "br" | "hr")
                                && !open.self_closing
                                && open.attrs == OpenTagAttrs::None
                                && !open.is_all_lowercase
                                && is_preceded_by_ident_char(raw, i)
                                && !is_followed_by_alnum(raw, open.end_idx);
                        if !is_break_generic_false_positive {
                            return true;
                        }
                    }
                    i = open.end_idx;
                } else {
                    i += 1;
                }
            }
            _ => i += 1,
        }
    }
    false
}

/// Renders inline math and safe HTML/JATS formatting tags into sanitized, attribute-free HTML.
///
/// Supports `$...$` / `$$...$$` math and `<i>`, `<em>`, `<cite>`, `<italic>`, `<b>`, `<strong>`,
/// `<bold>`, `<sub>`, `<sup>` tags (emitted as `<i>`, `<b>`, `<sub>`, `<sup>`, `<math>`).
/// Ordinary currency values (`$5 and $10`), non-HTML angle brackets (`Vec<T>`, `x < y && z > w`),
/// and entity-encoded tags (`Using &lt;div&gt; in HTML`, `&lt;i&gt;foo&lt;/i&gt;`) are preserved
/// safely as escaped text. All output HTML tags carry zero attributes and are strictly balanced.
#[must_use]
pub fn render_inline_math_html(text: &str) -> String {
    if !text.contains(['$', '<', '&']) {
        return escape_html(text);
    }
    let nodes = parse_inline_nodes(text);
    let mut emitter = CanonicalTagEmitter::with_capacity(text.len() + 32);
    emitter.push_rendered_html_nodes(&nodes);
    emitter.finish()
}

/// Strips inline `$...$` / `$$...$$` math delimiters and known HTML/JATS tags into plain Unicode
/// text, decoding residual HTML entities while preserving non-HTML angle brackets (`Vec<T>`,
/// `x < y`).
///
/// Suitable for `<title>`, `alt` attributes, duplicate `<h1>` matching, search indexing, and sorting.
#[must_use]
pub fn strip_inline_math_delimiters(text: &str) -> String {
    if !text.contains(['$', '<', '&']) {
        return text.to_owned();
    }
    let nodes = parse_inline_nodes(text);
    let mut emitter = PlainStripEmitter::with_capacity(text.len());
    emitter.push_nodes(&nodes);
    emitter.out
}

/// Renders inline math and safe HTML/JATS tags into coalesced styled text runs.
///
/// Suitable for rich-text UI toolkits such as Jetpack Compose `AnnotatedString`.
#[must_use]
pub fn render_inline_math_styled_runs(text: &str) -> Vec<StyledMathRun> {
    if text.is_empty() {
        return Vec::new();
    }
    if !text.contains(['$', '<', '&']) {
        return vec![StyledMathRun {
            text: text.to_owned(),
            italic: false,
            bold: false,
            script: MathScript::Normal,
        }];
    }
    let nodes = parse_inline_nodes(text);
    let mut writer = StyledMathWriter::new();
    let mut started = false;
    let mut pending_space = false;
    let mut last_ended_ws = false;
    emit_styled_inline_nodes(
        &nodes,
        StyledInlineCtx::default(),
        &mut writer,
        &mut started,
        &mut pending_space,
        &mut last_ended_ws,
    );
    writer.finish()
}

/// Converts a Presentation `MathML` fragment (`<math>...</math>`) into coalesced styled text runs
/// suitable for rich-text UI toolkits that do not render native `MathML` (e.g. Android Compose).
///
/// Skips `<annotation>`, `<annotation-xml>`, `<script>`, and other non-presentation containers.
#[must_use]
pub fn render_mathml_styled_runs(mathml: &str) -> Vec<StyledMathRun> {
    let trimmed = mathml.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let dom = parse_html_fragment(trimmed);
    let math_nodes = mathml_dom_to_math_nodes(&dom, 0);
    if math_nodes.is_empty() {
        return Vec::new();
    }
    let mut writer = StyledMathWriter::new();
    writer.write_math_expr(&math_nodes);
    writer.finish()
}

fn mathml_dom_to_math_nodes(nodes: &[DomNode], depth: usize) -> Vec<MathNode> {
    if depth >= MAX_MATHML_DOM_DEPTH {
        return Vec::new();
    }
    let mut out = Vec::new();
    for node in nodes {
        match node {
            DomNode::Text(t) => {
                let collapsed: String = t.split_whitespace().collect::<Vec<_>>().join(" ");
                if !collapsed.is_empty() {
                    out.push(MathNode::Mtext(collapsed));
                }
            }
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if let Some(converted) = mathml_element_to_node(el, depth + 1) {
                    out.push(converted);
                }
            }
        }
    }
    insert_operator_spacing(&out)
}

fn canonical_mathml_variant(raw: Option<&str>) -> Option<&'static str> {
    match raw?.trim().to_ascii_lowercase().as_str() {
        "normal" => Some("normal"),
        "bold" => Some("bold"),
        "italic" => Some("italic"),
        "bold-italic" => Some("bold-italic"),
        "script" => Some("script"),
        _ => None,
    }
}

fn mathml_binary_node(
    children: &[DomNode],
    depth: usize,
    build: fn(Box<MathNode>, Box<MathNode>) -> MathNode,
) -> Option<MathNode> {
    let mut kids = mathml_child_elements(children, depth);
    match kids.len() {
        0 => None,
        1 => Some(kids.remove(0)),
        _ => {
            let first = kids.remove(0);
            let second = kids.remove(0);
            Some(build(Box::new(first), Box::new(second)))
        }
    }
}

fn mathml_mover_node(children: &[DomNode], depth: usize) -> Option<MathNode> {
    let mut kids = mathml_child_elements(children, depth);
    match kids.len() {
        0 => None,
        1 => Some(kids.remove(0)),
        _ => {
            let base = kids.remove(0);
            let over = kids.remove(0);
            if let MathNode::Mo(ref op, _) = over
                && let Some(accent) = match op.as_str() {
                    "~" | "˜" => Some("~"),
                    "^" | "ˆ" => Some("^"),
                    "¯" | "‾" | "-" | "−" => Some("¯"),
                    "→" => Some("→"),
                    _ => None,
                }
            {
                Some(MathNode::Mover(Box::new(base), accent))
            } else {
                Some(MathNode::Msup(Box::new(base), Box::new(over)))
            }
        }
    }
}

fn mathml_separated_node(
    children: &[DomNode],
    depth: usize,
    sep: &str,
    space: Option<&'static str>,
) -> Option<MathNode> {
    let items = mathml_child_elements(children, depth);
    if items.is_empty() {
        return None;
    }
    let mut flat = Vec::new();
    for (idx, item) in items.into_iter().enumerate() {
        if idx > 0 {
            flat.push(MathNode::Mo(sep.to_owned(), true));
            if let Some(w) = space {
                flat.push(MathNode::Mspace(w));
            }
        }
        flat.push(item);
    }
    Some(collapse_mrow(flat))
}

fn mathml_element_to_node(el: &DomElement, depth: usize) -> Option<MathNode> {
    if depth >= MAX_MATHML_DOM_DEPTH || PLAIN_TEXT_SKIP_TAGS.contains(&el.tag.as_str()) {
        return None;
    }
    match el.tag.as_str() {
        "mi" => {
            let text = el.plain_text_skipping(&PLAIN_TEXT_SKIP_TAGS);
            let trimmed = text.trim();
            if trimmed.is_empty() {
                return None;
            }
            let variant = canonical_mathml_variant(el.attr("mathvariant"))
                .or_else(|| (trimmed.chars().count() > 1).then_some("normal"));
            Some(MathNode::Mi(trimmed.to_owned(), variant))
        }
        "mn" => {
            let text = el.plain_text_skipping(&PLAIN_TEXT_SKIP_TAGS);
            let trimmed = text.trim();
            (!trimmed.is_empty()).then(|| MathNode::Mn(trimmed.to_owned()))
        }
        "mo" => {
            let text = el.plain_text_skipping(&PLAIN_TEXT_SKIP_TAGS);
            let cleaned: String = text
                .trim()
                .chars()
                .filter(|&c| !matches!(c, '\u{2061}' | '\u{2062}' | '\u{2063}' | '\u{2064}'))
                .collect();
            (!cleaned.is_empty()).then_some(MathNode::Mo(cleaned, true))
        }
        "mtext" => {
            let text = el.plain_text_skipping(&PLAIN_TEXT_SKIP_TAGS);
            let collapsed: String = text.split_whitespace().collect::<Vec<_>>().join(" ");
            (!collapsed.is_empty()).then_some(MathNode::Mtext(collapsed))
        }
        "mspace" => Some(MathNode::Mspace("0.167em")),
        "msup" => mathml_binary_node(&el.children, depth, MathNode::Msup),
        "msub" | "munder" => mathml_binary_node(&el.children, depth, MathNode::Msub),
        "mfrac" => mathml_binary_node(&el.children, depth, MathNode::Mfrac),
        "msubsup" | "munderover" => {
            let mut kids = mathml_child_elements(&el.children, depth);
            match kids.len() {
                0 => None,
                1 => Some(kids.remove(0)),
                2 => {
                    let base = kids.remove(0);
                    let sub = kids.remove(0);
                    Some(MathNode::Msub(Box::new(base), Box::new(sub)))
                }
                _ => {
                    let base = kids.remove(0);
                    let sub = kids.remove(0);
                    let sup = kids.remove(0);
                    Some(MathNode::Msubsup(Box::new(base), Box::new(sub), Box::new(sup)))
                }
            }
        }
        "msqrt" => {
            let kids = mathml_dom_to_math_nodes(&el.children, depth);
            (!kids.is_empty()).then(|| MathNode::Msqrt(Box::new(collapse_mrow(kids))))
        }
        "mroot" => {
            let mut kids = mathml_child_elements(&el.children, depth);
            match kids.len() {
                0 => None,
                1 => Some(MathNode::Msqrt(Box::new(kids.remove(0)))),
                _ => {
                    let base = kids.remove(0);
                    let index = kids.remove(0);
                    Some(MathNode::Mrow(vec![
                        MathNode::Msup(Box::new(MathNode::Mrow(Vec::new())), Box::new(index)),
                        MathNode::Msqrt(Box::new(base)),
                    ]))
                }
            }
        }
        "mover" => mathml_mover_node(&el.children, depth),
        "mtable" => mathml_separated_node(&el.children, depth, ";", Some("0.222em")),
        "mtr" => mathml_separated_node(&el.children, depth, ",", None),
        _ => {
            let kids = mathml_dom_to_math_nodes(&el.children, depth);
            (!kids.is_empty()).then(|| collapse_mrow(kids))
        }
    }
}

fn mathml_child_elements(nodes: &[DomNode], depth: usize) -> Vec<MathNode> {
    nodes
        .iter()
        .filter_map(|node| match node {
            DomNode::Element(el) => {
                if depth >= MAX_MATHML_DOM_DEPTH || PLAIN_TEXT_SKIP_TAGS.contains(&el.tag.as_str())
                {
                    None
                } else {
                    Some(
                        mathml_element_to_node(el, depth + 1)
                            .unwrap_or_else(|| MathNode::Mrow(Vec::new())),
                    )
                }
            }
            DomNode::Text(_) | DomNode::TrustedRawHtml(_) => None,
        })
        .collect()
}

/// Renders a single LaTeX math expression into coalesced styled text runs.
///
/// Accepts expressions with or without surrounding `$` / `$$` / `\(...\)` / `\[...\]` delimiters
/// for rich-text UI toolkits (such as Jetpack Compose `AnnotatedString` or inline Compose HTML).
#[must_use]
pub fn render_latex_expr_styled_runs(expr: &str) -> Vec<StyledMathRun> {
    let stripped = strip_surrounding_latex_math_delimiters(expr);
    let Some(nodes) = parse_latex_nodes(stripped) else {
        return Vec::new();
    };
    let mut writer = StyledMathWriter::new();
    writer.write_math_expr(&nodes);
    writer.finish()
}

fn strip_surrounding_latex_math_delimiters(raw: &str) -> &str {
    let trimmed = raw.trim();
    for (open, close) in [("$$", "$$"), ("$", "$"), (r"\(", r"\)"), (r"\[", r"\]")] {
        if let Some(inner) = trimmed.strip_prefix(open).and_then(|s| s.strip_suffix(close)) {
            return inner.trim();
        }
    }
    trimmed
}

fn parse_latex_nodes(expr: &str) -> Option<Vec<MathNode>> {
    let trimmed = expr.trim();
    if trimmed.is_empty() {
        return None;
    }
    let bounded = if trimmed.len() > MAX_DISPLAY_MATH_LEN {
        &trimmed[..trimmed.floor_char_boundary(MAX_DISPLAY_MATH_LEN)]
    } else {
        trimmed
    };
    let tokens = tokenize_latex(bounded);
    let mut parser = MathParser::new(&tokens);
    Some(parser.parse_sequence(0, false))
}

/// Converts a single LaTeX math expression (without surrounding `$` delimiters) into native HTML5
/// presentation `MathML` (`<math>...</math>`).
#[must_use]
pub fn render_latex_expr_to_mathml(expr: &str, display_block: bool) -> String {
    let Some(nodes) = parse_latex_nodes(expr) else {
        return String::new();
    };
    let mut out = String::with_capacity(expr.len().min(MAX_DISPLAY_MATH_LEN) * 3 + 32);
    if display_block {
        out.push_str("<math display=\"block\">");
    } else {
        out.push_str("<math>");
    }
    render_math_nodes(&nodes, &mut out, display_block);
    out.push_str("</math>");
    out
}

/// Converts a LaTeX math expression into readable plain Unicode text (e.g.
/// `o(n \log n)` -> `o(n log n)`, `\frac{a}{b}` -> `a/b`).
#[must_use]
pub fn latex_expr_to_plain_text(expr: &str) -> String {
    let Some(nodes) = parse_latex_nodes(expr) else {
        return String::new();
    };
    let mut writer = PlainMathWriter::with_capacity(expr.len().min(MAX_DISPLAY_MATH_LEN));
    writer.write_nodes(&nodes);
    writer.finish()
}

struct PlainMathWriter {
    out: String,
    pending_space: bool,
}

impl PlainMathWriter {
    fn with_capacity(cap: usize) -> Self {
        Self { out: String::with_capacity(cap), pending_space: false }
    }

    fn finish(self) -> String {
        self.out.split_whitespace().collect::<Vec<_>>().join(" ")
    }

    fn ends_with_tight_open(&self) -> bool {
        self.out.is_empty()
            || self.out.ends_with([' ', '(', '[', '{', '^', '_', '/', '√', '⟨', '⌊', '⌈'])
    }

    fn flush_space_if_allowed(&mut self, next_first: char) {
        if self.pending_space {
            self.pending_space = false;
            if !self.ends_with_tight_open() && !is_plain_tight_following_char(next_first) {
                self.out.push(' ');
            }
        }
    }

    fn push_tight_separator(&mut self, ch: char) {
        self.pending_space = false;
        self.out.push(ch);
    }

    fn write_nodes(&mut self, nodes: &[MathNode]) {
        for node in nodes {
            self.write_node(node);
        }
    }

    fn write_node(&mut self, node: &MathNode) {
        match node {
            MathNode::Mi(s, _) | MathNode::Mn(s) => {
                if let Some(first) = s.chars().next() {
                    self.flush_space_if_allowed(first);
                    self.out.push_str(s);
                }
            }
            MathNode::Mtext(t) => {
                let trimmed = t.trim();
                if let Some(first) = trimmed.chars().next() {
                    if !self.ends_with_tight_open()
                        && self.out.chars().last().is_some_and(is_mtext_preceding_char)
                    {
                        self.pending_space = true;
                    }
                    self.flush_space_if_allowed(first);
                    self.out.push_str(trimmed);
                    self.pending_space = true;
                }
            }
            MathNode::Mo(op, _) => {
                let plain = normalize_plain_op(op);
                if is_plain_spaced_operator(plain) {
                    if !self.ends_with_tight_open() {
                        self.out.push(' ');
                    }
                    self.pending_space = false;
                    self.out.push_str(plain);
                    self.pending_space = true;
                } else if let Some(first) = plain.chars().next() {
                    self.flush_space_if_allowed(first);
                    self.out.push_str(plain);
                }
            }
            MathNode::Mspace(_) => {
                if !self.ends_with_tight_open() {
                    self.pending_space = true;
                }
            }
            MathNode::Mrow(children) => self.write_nodes(children),
            MathNode::Msup(base, sup) => {
                self.write_node(base);
                self.push_tight_separator('^');
                self.write_node(sup);
            }
            MathNode::Msub(base, sub) => {
                self.write_node(base);
                self.push_tight_separator('_');
                self.write_node(sub);
            }
            MathNode::Msubsup(base, sub, sup) => {
                self.write_node(base);
                self.push_tight_separator('_');
                self.write_node(sub);
                self.push_tight_separator('^');
                self.write_node(sup);
            }
            MathNode::Mfrac(num, den) => {
                self.write_node(num);
                self.push_tight_separator('/');
                self.write_node(den);
            }
            MathNode::Msqrt(inner) => {
                self.flush_space_if_allowed('√');
                self.out.push('√');
                self.pending_space = false;
                self.write_node(inner);
            }
            MathNode::Mover(inner, accent) => {
                let prev_len = self.out.len();
                self.write_node(inner);
                if self.out.len() > prev_len
                    && let Some(mark) = combining_accent_mark(accent)
                {
                    self.out.push_str(mark);
                }
            }
        }
    }
}

fn combining_accent_mark(accent: &str) -> Option<&'static str> {
    match accent {
        "~" => Some("\u{0303}"),
        "^" => Some("\u{0302}"),
        "¯" => Some("\u{0304}"),
        "→" => Some("\u{20D7}"),
        _ => None,
    }
}

struct StyledMathWriter {
    runs: Vec<StyledMathRun>,
    pending_space: bool,
    last_char_in_math: Option<char>,
    script: MathScript,
}

impl StyledMathWriter {
    const fn new() -> Self {
        Self {
            runs: Vec::new(),
            pending_space: false,
            last_char_in_math: None,
            script: MathScript::Normal,
        }
    }

    fn finish(self) -> Vec<StyledMathRun> {
        self.runs
    }

    fn push_run(&mut self, text: &str, italic: bool, bold: bool, script: MathScript) {
        if text.is_empty() {
            return;
        }
        if let Some(last) = self.runs.last_mut()
            && last.italic == italic
            && last.bold == bold
            && last.script == script
        {
            last.text.push_str(text);
        } else {
            self.runs.push(StyledMathRun { text: text.to_owned(), italic, bold, script });
        }
    }

    fn push_math(&mut self, text: &str, italic: bool, bold: bool) {
        if text.is_empty() {
            return;
        }
        self.last_char_in_math = text.chars().last();
        self.push_run(text, italic, bold, self.script);
    }

    const fn ends_with_tight_open(&self) -> bool {
        matches!(
            self.last_char_in_math,
            None | Some(' ' | '(' | '[' | '{' | '/' | '√' | '⟨' | '⌊' | '⌈')
        )
    }

    fn flush_space_if_allowed(&mut self, next_first: char) {
        if self.pending_space {
            self.pending_space = false;
            if !self.ends_with_tight_open() && !is_plain_tight_following_char(next_first) {
                self.push_math(" ", false, false);
            }
        }
    }

    fn write_math_expr(&mut self, nodes: &[MathNode]) {
        self.pending_space = false;
        self.last_char_in_math = None;
        self.script = MathScript::Normal;
        self.write_nodes(nodes);
        self.pending_space = false;
        self.last_char_in_math = None;
        self.script = MathScript::Normal;
    }

    fn write_nodes(&mut self, nodes: &[MathNode]) {
        for node in nodes {
            self.write_node(node);
        }
    }

    fn write_script_child(&mut self, child: &MathNode, script: MathScript) {
        let prev_script = self.script;
        let prev_last_char = self.last_char_in_math;
        self.pending_space = false;
        self.last_char_in_math = None;
        self.script = script;
        self.write_node(child);
        self.script = prev_script;
        self.pending_space = false;
        if self.last_char_in_math.is_none() {
            self.last_char_in_math = prev_last_char;
        }
    }

    fn write_operator(&mut self, op: &str) {
        if is_styled_spaced_operator(op, self.script) {
            if !self.ends_with_tight_open() {
                self.push_math(" ", false, false);
            }
            self.pending_space = false;
            self.push_math(op, false, false);
            self.pending_space = true;
        } else if op == "," {
            self.pending_space = false;
            self.push_math(",", false, false);
            if self.script == MathScript::Normal {
                self.pending_space = true;
            }
        } else if let Some(first) = op.chars().next() {
            let check_char = normalize_plain_op(op).chars().next().unwrap_or(first);
            self.flush_space_if_allowed(check_char);
            self.push_math(op, false, false);
        }
    }

    fn write_node(&mut self, node: &MathNode) {
        match node {
            MathNode::Mi(s, variant) => {
                if let Some(first) = s.chars().next() {
                    self.flush_space_if_allowed(first);
                    let italic = variant.is_none()
                        || *variant == Some("italic")
                        || *variant == Some("bold-italic");
                    let bold = *variant == Some("bold") || *variant == Some("bold-italic");
                    self.push_math(s, italic, bold);
                }
            }
            MathNode::Mn(s) => {
                if let Some(first) = s.chars().next() {
                    self.flush_space_if_allowed(first);
                    self.push_math(s, false, false);
                }
            }
            MathNode::Mtext(t) => {
                let trimmed = t.trim();
                if let Some(first) = trimmed.chars().next() {
                    if !self.ends_with_tight_open()
                        && self.last_char_in_math.is_some_and(is_mtext_preceding_char)
                    {
                        self.pending_space = true;
                    }
                    self.flush_space_if_allowed(first);
                    self.push_math(trimmed, false, false);
                    self.pending_space = true;
                }
            }
            MathNode::Mo(op, _) => self.write_operator(op),
            MathNode::Mspace(_) => {
                if !self.ends_with_tight_open() {
                    self.pending_space = true;
                }
            }
            MathNode::Mrow(children) => self.write_nodes(children),
            MathNode::Msup(base, sup) => {
                self.write_node(base);
                self.write_script_child(sup, MathScript::Superscript);
            }
            MathNode::Msub(base, sub) => {
                self.write_node(base);
                self.write_script_child(sub, MathScript::Subscript);
            }
            MathNode::Msubsup(base, sub, sup) => {
                self.write_node(base);
                self.write_script_child(sub, MathScript::Subscript);
                self.write_script_child(sup, MathScript::Superscript);
            }
            MathNode::Mfrac(num, den) => {
                self.write_node(num);
                self.pending_space = false;
                self.push_math("/", false, false);
                self.write_node(den);
            }
            MathNode::Msqrt(inner) => {
                self.flush_space_if_allowed('√');
                let compound = matches!(inner.as_ref(), MathNode::Mrow(v) if v.len() > 1)
                    || matches!(inner.as_ref(), MathNode::Mfrac(_, _));
                self.pending_space = false;
                if compound {
                    self.push_math("√(", false, false);
                    self.write_node(inner);
                    self.pending_space = false;
                    self.push_math(")", false, false);
                } else {
                    self.push_math("√", false, false);
                    self.write_node(inner);
                }
            }
            MathNode::Mover(inner, accent) => {
                let prev_len = self.runs.last().map_or(0, |r| r.text.len());
                let prev_count = self.runs.len();
                self.write_node(inner);
                let wrote_inner = self.runs.len() > prev_count
                    || self.runs.last().is_some_and(|r| r.text.len() > prev_len);
                if wrote_inner
                    && let Some(mark) = combining_accent_mark(accent)
                    && let Some(last) = self.runs.last_mut()
                {
                    last.text.push_str(mark);
                    self.last_char_in_math = mark.chars().last();
                }
            }
        }
    }
}

fn normalize_plain_op(op: &str) -> &str {
    match op {
        "−" => "-",
        "∗" => "*",
        "′" => "'",
        _ => op,
    }
}

fn is_mtext_preceding_char(ch: char) -> bool {
    ch.is_alphanumeric()
        || matches!(ch, ')' | ']' | '}' | '⟩' | '⌋' | '⌉' | '\u{0300}'..='\u{036F}' | '\u{20D7}')
}

const fn is_plain_tight_following_char(ch: char) -> bool {
    matches!(
        ch,
        ')' | ']'
            | '}'
            | '⟩'
            | '⌋'
            | '⌉'
            | ','
            | ';'
            | ':'
            | '^'
            | '_'
            | '/'
            | '+'
            | '-'
            | '*'
            | '\''
            | '='
            | '<'
            | '>'
    )
}

fn is_styled_spaced_operator(op: &str, script: MathScript) -> bool {
    is_plain_spaced_operator(op)
        || (script == MathScript::Normal && matches!(op, "×" | "·" | "±" | "∓" | "⊥" | "∗" | "⋆"))
}

fn is_plain_spaced_operator(op: &str) -> bool {
    matches!(
        op,
        "∈" | "∉"
            | "≤"
            | "≥"
            | "≪"
            | "≫"
            | "≠"
            | "≈"
            | "≡"
            | "∼"
            | "≅"
            | "⊆"
            | "⊂"
            | "⊇"
            | "⊃"
            | "∪"
            | "∩"
            | "→"
            | "←"
            | "↦"
            | "⇒"
            | "⇐"
            | "⇔"
            | "⊗"
            | "⊕"
    )
}

fn find_display_math_end(text: &str, start: usize) -> Option<usize> {
    let rest = text.get(start..)?;
    let bytes = rest.as_bytes();
    let limit = bytes.len().min(MAX_DISPLAY_MATH_LEN);
    let mut i = 0usize;
    while i + 1 < limit {
        if bytes[i] == b'$' && bytes[i + 1] == b'$' && !is_escaped_dollar(bytes, i, 0) {
            return (!rest[..i].trim().is_empty()).then_some(start + i);
        }
        i += 1;
    }
    None
}

fn find_inline_math_end(text: &str, start: usize) -> Option<usize> {
    let rest = text.get(start..)?;
    let bytes = rest.as_bytes();
    let first = *bytes.first()?;
    if first.is_ascii_whitespace() || first == b'$' {
        return None;
    }
    let limit = bytes.len().min(MAX_INLINE_MATH_LEN);
    let mut i = 0usize;
    while i < limit {
        let b = bytes[i];
        if b == b'\n' || b == b'\r' {
            return None;
        }
        if b == b'$' && !is_escaped_dollar(bytes, i, 0) {
            if i == 0 || bytes[i - 1].is_ascii_whitespace() {
                return None;
            }
            if bytes.get(i + 1).is_some_and(u8::is_ascii_digit) {
                return None;
            }
            let inner = &rest[..i];
            if looks_like_currency_span(inner) {
                return None;
            }
            return Some(start + i);
        }
        i += 1;
    }
    None
}

fn looks_like_currency_span(inner: &str) -> bool {
    let trimmed = inner.trim();
    if trimmed.is_empty() {
        return true;
    }
    let starts_digit = trimmed.as_bytes().first().is_some_and(u8::is_ascii_digit);
    if !starts_digit {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    lower.contains(" and ")
        || lower.contains(" or ")
        || lower.contains(" to ")
        || lower.contains(" per ")
        || lower.contains(" for ")
        || lower.contains(" million")
        || lower.contains(" billion")
        || lower.contains(" thousand")
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum MathTok {
    Command(String),
    Ident(String),
    Number(String),
    Op(char),
    LBrace,
    RBrace,
    Caret,
    Underscore,
    Space,
}

fn tokenize_latex(input: &str) -> Vec<MathTok> {
    let mut out = Vec::new();
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '{' => out.push(MathTok::LBrace),
            '}' => out.push(MathTok::RBrace),
            '^' => out.push(MathTok::Caret),
            '_' => out.push(MathTok::Underscore),
            '\\' => {
                if let Some(&next) = chars.peek() {
                    if next.is_ascii_alphabetic() {
                        let mut name = String::new();
                        while let Some(&c) = chars.peek() {
                            if c.is_ascii_alphabetic() {
                                name.push(c);
                                chars.next();
                            } else {
                                break;
                            }
                        }
                        out.push(MathTok::Command(name));
                    } else {
                        chars.next();
                        out.push(MathTok::Command(next.to_string()));
                    }
                }
            }
            c if c.is_whitespace() => {
                if !matches!(out.last(), Some(MathTok::Space)) {
                    out.push(MathTok::Space);
                }
            }
            c if c.is_ascii_digit() => {
                let mut num = String::new();
                num.push(c);
                while let Some(&next) = chars.peek() {
                    if next.is_ascii_digit() || next == '.' {
                        num.push(next);
                        chars.next();
                    } else {
                        break;
                    }
                }
                out.push(MathTok::Number(num));
            }
            c if c.is_alphabetic() => {
                let mut ident = String::new();
                ident.push(c);
                while let Some(&next) = chars.peek() {
                    if next.is_ascii_alphabetic() && c.is_ascii_alphabetic() {
                        ident.push(next);
                        chars.next();
                    } else {
                        break;
                    }
                }
                if ident.len() > 1 && is_bare_named_operator(&ident) {
                    out.push(MathTok::Command(ident));
                } else {
                    for letter in ident.chars() {
                        out.push(MathTok::Ident(letter.to_string()));
                    }
                }
            }
            other => out.push(MathTok::Op(other)),
        }
    }
    out
}

#[derive(Debug, Clone)]
enum MathNode {
    Mi(String, Option<&'static str>),
    Mn(String),
    Mo(String, bool), // (text, stretchy_false)
    Mtext(String),
    Mspace(&'static str),
    Mrow(Vec<Self>),
    Msup(Box<Self>, Box<Self>),
    Msub(Box<Self>, Box<Self>),
    Msubsup(Box<Self>, Box<Self>, Box<Self>),
    Mfrac(Box<Self>, Box<Self>),
    Msqrt(Box<Self>),
    Mover(Box<Self>, &'static str),
}

struct MathParser<'a> {
    tokens: &'a [MathTok],
    pos: usize,
}

impl<'a> MathParser<'a> {
    const fn new(tokens: &'a [MathTok]) -> Self {
        Self { tokens, pos: 0 }
    }

    fn peek(&self) -> Option<&'a MathTok> {
        self.tokens.get(self.pos)
    }

    fn next(&mut self) -> Option<&'a MathTok> {
        let tok = self.tokens.get(self.pos)?;
        self.pos += 1;
        Some(tok)
    }

    fn skip_spaces(&mut self) {
        while matches!(self.peek(), Some(MathTok::Space)) {
            self.pos += 1;
        }
    }

    fn skip_spaces_and_limit_modifiers(&mut self) {
        while match self.peek() {
            Some(MathTok::Space) => true,
            Some(MathTok::Command(c)) => matches!(c.as_str(), "limits" | "nolimits"),
            _ => false,
        } {
            self.pos += 1;
        }
    }

    fn parse_sequence(&mut self, depth: usize, stop_at_rbrace: bool) -> Vec<MathNode> {
        if depth >= MAX_MATH_DEPTH {
            return Vec::new();
        }
        let mut nodes = Vec::new();
        while let Some(tok) = self.peek() {
            match tok {
                MathTok::RBrace if stop_at_rbrace => {
                    self.pos += 1;
                    break;
                }
                MathTok::RBrace | MathTok::Space => {
                    self.pos += 1;
                }
                _ => {
                    if let Some(atom) = self.parse_scripted_atom(depth) {
                        nodes.push(atom);
                    }
                }
            }
        }
        insert_operator_spacing(&nodes)
    }

    fn parse_scripted_atom(&mut self, depth: usize) -> Option<MathNode> {
        let base = self.parse_atom(depth)?;
        let mut sub: Option<MathNode> = None;
        let mut sup: Option<MathNode> = None;
        for _ in 0..2 {
            self.skip_spaces_and_limit_modifiers();
            match self.peek() {
                Some(MathTok::Caret) if sup.is_none() => {
                    self.pos += 1;
                    self.skip_spaces();
                    sup = self.parse_atom(depth + 1);
                }
                Some(MathTok::Underscore) if sub.is_none() => {
                    self.pos += 1;
                    self.skip_spaces();
                    sub = self.parse_atom(depth + 1);
                }
                _ => break,
            }
        }
        Some(match (sub, sup) {
            (Some(b), Some(p)) => MathNode::Msubsup(Box::new(base), Box::new(b), Box::new(p)),
            (Some(b), None) => MathNode::Msub(Box::new(base), Box::new(b)),
            (None, Some(p)) => MathNode::Msup(Box::new(base), Box::new(p)),
            (None, None) => base,
        })
    }

    fn parse_atom(&mut self, depth: usize) -> Option<MathNode> {
        if depth >= MAX_MATH_DEPTH {
            let _ = self.next();
            return None;
        }
        self.skip_spaces();
        let tok = self.next()?.clone();
        match tok {
            MathTok::LBrace => {
                let inner = self.parse_sequence(depth + 1, true);
                Some(collapse_mrow(inner))
            }
            MathTok::RBrace | MathTok::Space => None,
            MathTok::Ident(s) => Some(MathNode::Mi(s, None)),
            MathTok::Number(n) => Some(MathNode::Mn(n)),
            MathTok::Op(ch) => Some(op_char_node(ch)),
            MathTok::Caret => Some(MathNode::Mo("^".to_owned(), true)),
            MathTok::Underscore => Some(MathNode::Mo("_".to_owned(), true)),
            MathTok::Command(cmd) => self.parse_command(&cmd, depth),
        }
    }

    fn parse_command(&mut self, cmd: &str, depth: usize) -> Option<MathNode> {
        match cmd {
            "frac" | "tfrac" | "dfrac" => {
                let num = self.parse_atom(depth + 1).unwrap_or_else(|| MathNode::Mrow(Vec::new()));
                let den = self.parse_atom(depth + 1).unwrap_or_else(|| MathNode::Mrow(Vec::new()));
                Some(MathNode::Mfrac(Box::new(num), Box::new(den)))
            }
            "sqrt" => {
                let inner =
                    self.parse_atom(depth + 1).unwrap_or_else(|| MathNode::Mrow(Vec::new()));
                Some(MathNode::Msqrt(Box::new(inner)))
            }
            "tilde" | "widetilde" => {
                let inner = self.parse_atom(depth + 1)?;
                Some(MathNode::Mover(Box::new(inner), "~"))
            }
            "hat" | "widehat" => {
                let inner = self.parse_atom(depth + 1)?;
                Some(MathNode::Mover(Box::new(inner), "^"))
            }
            "bar" | "overline" => {
                let inner = self.parse_atom(depth + 1)?;
                Some(MathNode::Mover(Box::new(inner), "¯"))
            }
            "vec" => {
                let inner = self.parse_atom(depth + 1)?;
                Some(MathNode::Mover(Box::new(inner), "→"))
            }
            "mathbb" => {
                let raw = self.parse_plain_arg();
                let mapped: String = raw.chars().map(to_blackboard_bold).collect();
                Some(MathNode::Mi(mapped, Some("normal")))
            }
            "mathcal" => {
                let raw = self.parse_plain_arg();
                Some(MathNode::Mi(raw, Some("script")))
            }
            "mathrm" | "operatorname" => {
                let raw = self.parse_plain_arg();
                Some(MathNode::Mi(raw, Some("normal")))
            }
            "mathbf" | "boldsymbol" | "textbf" => {
                let raw = self.parse_plain_arg();
                Some(MathNode::Mi(raw, Some("bold")))
            }
            "mathit" => {
                let raw = self.parse_plain_arg();
                Some(MathNode::Mi(raw, Some("italic")))
            }
            "text" | "textrm" | "textit" | "texttt" | "mathsf" | "mathtt" => {
                let raw = self.parse_plain_arg();
                Some(MathNode::Mtext(raw))
            }
            "left" | "right" | "big" | "Big" | "bigg" | "Bigg" | "bigl" | "bigr" | "Bigl"
            | "Bigr" | "biggl" | "biggr" | "Biggl" | "Biggr" => {
                self.skip_spaces();
                match self.peek() {
                    Some(MathTok::Op('.')) => {
                        self.pos += 1;
                        None
                    }
                    _ => self.parse_atom(depth + 1),
                }
            }
            "," => Some(MathNode::Mspace("0.167em")),
            ";" | ":" | " " => Some(MathNode::Mspace("0.222em")),
            "quad" => Some(MathNode::Mspace("1em")),
            "qquad" => Some(MathNode::Mspace("2em")),
            "!" | "displaystyle" | "textstyle" | "scriptstyle" | "scriptscriptstyle" | "limits"
            | "nolimits" => None,
            "{" | "}" | "|" => Some(MathNode::Mo(cmd.to_owned(), true)),
            _ => named_operator_text(cmd).map_or_else(
                || {
                    latex_symbol_text(cmd).map_or_else(
                        || Some(MathNode::Mi(cmd.to_owned(), Some("normal"))),
                        |sym| {
                            let is_letter = sym.chars().count() == 1
                                && sym.chars().next().is_some_and(char::is_alphabetic);
                            if is_letter {
                                Some(MathNode::Mi(sym.to_owned(), None))
                            } else {
                                Some(MathNode::Mo(sym.to_owned(), true))
                            }
                        },
                    )
                },
                |op| Some(MathNode::Mi(op.to_owned(), Some("normal"))),
            ),
        }
    }

    fn parse_plain_arg(&mut self) -> String {
        self.skip_spaces();
        if matches!(self.peek(), Some(MathTok::LBrace)) {
            self.pos += 1;
            let mut out = String::new();
            let mut brace_depth = 1usize;
            while let Some(tok) = self.next() {
                match tok {
                    MathTok::LBrace => brace_depth += 1,
                    MathTok::RBrace => {
                        brace_depth -= 1;
                        if brace_depth == 0 {
                            break;
                        }
                    }
                    MathTok::Ident(s) | MathTok::Number(s) => out.push_str(s),
                    MathTok::Op(c) => out.push(*c),
                    MathTok::Space => out.push(' '),
                    MathTok::Command(c) => {
                        if let Some(sym) = latex_symbol_text(c) {
                            out.push_str(sym);
                        } else if let Some(op) = named_operator_text(c) {
                            out.push_str(op);
                        } else {
                            out.push_str(c);
                        }
                    }
                    MathTok::Caret => out.push('^'),
                    MathTok::Underscore => out.push('_'),
                }
            }
            out
        } else if let Some(tok) = self.next() {
            match tok {
                MathTok::Ident(s) | MathTok::Number(s) => s.clone(),
                MathTok::Op(c) => c.to_string(),
                MathTok::Command(c) => latex_symbol_text(c).unwrap_or(c).to_owned(),
                _ => String::new(),
            }
        } else {
            String::new()
        }
    }
}

fn collapse_mrow(mut nodes: Vec<MathNode>) -> MathNode {
    if nodes.len() == 1 { nodes.remove(0) } else { MathNode::Mrow(nodes) }
}

fn op_char_node(ch: char) -> MathNode {
    match ch {
        '-' => MathNode::Mo("−".to_owned(), true),
        '*' => MathNode::Mo("∗".to_owned(), true),
        '\'' => MathNode::Mo("′".to_owned(), true),
        other => MathNode::Mo(other.to_string(), true),
    }
}

/// Inserts thin `MathML` spacing around upright named operators (`log`, `sin`, `mod`, `diag`, …)
/// when directly adjacent to variables, numbers, roots, fractions, or closing fences so
/// `$o(n \log n)$` and `$O(n \log^2 n)$` read cleanly.
fn insert_operator_spacing(nodes: &[MathNode]) -> Vec<MathNode> {
    let mut out = Vec::with_capacity(nodes.len() + 4);
    for (idx, node) in nodes.iter().enumerate() {
        let is_named_op = is_named_op_node(node);
        if is_named_op
            && let Some(prev) = out.last()
            && needs_thin_space_before_op(prev)
        {
            out.push(MathNode::Mspace("0.167em"));
        }
        out.push(node.clone());
        if is_named_op
            && let Some(next) = nodes.get(idx + 1)
            && needs_thin_space_after_op(next)
        {
            out.push(MathNode::Mspace("0.167em"));
        }
    }
    out
}

fn is_named_op_node(node: &MathNode) -> bool {
    match node {
        MathNode::Mi(s, Some("normal")) => is_named_operator_output(s),
        MathNode::Msup(base, _) | MathNode::Msub(base, _) | MathNode::Msubsup(base, _, _) => {
            is_named_op_node(base)
        }
        _ => false,
    }
}

fn needs_thin_space_before_op(node: &MathNode) -> bool {
    needs_thin_space_after_op(node)
        || matches!(node, MathNode::Mo(op, _) if matches!(op.as_str(), ")" | "]" | "}" | "⟩" | "⌋" | "⌉"))
}

const fn needs_thin_space_after_op(node: &MathNode) -> bool {
    matches!(
        node,
        MathNode::Mi(_, _)
            | MathNode::Mn(_)
            | MathNode::Msup(_, _)
            | MathNode::Msub(_, _)
            | MathNode::Msubsup(_, _, _)
            | MathNode::Msqrt(_)
            | MathNode::Mfrac(_, _)
            | MathNode::Mover(_, _)
    )
}

fn render_math_nodes(nodes: &[MathNode], out: &mut String, display_block: bool) {
    for node in nodes {
        render_math_node(node, out, display_block);
    }
}

fn render_math_node(node: &MathNode, out: &mut String, display_block: bool) {
    match node {
        MathNode::Mi(s, variant) => {
            if let Some(v) = variant {
                let _ = write!(out, "<mi mathvariant=\"{v}\">");
            } else {
                out.push_str("<mi>");
            }
            push_escaped_html(out, s);
            out.push_str("</mi>");
        }
        MathNode::Mn(n) => {
            out.push_str("<mn>");
            push_escaped_html(out, n);
            out.push_str("</mn>");
        }
        MathNode::Mo(op, stretchy_false) => {
            if !display_block && *stretchy_false && is_fence_char(op) {
                out.push_str("<mo stretchy=\"false\">");
            } else {
                out.push_str("<mo>");
            }
            push_escaped_html(out, op);
            out.push_str("</mo>");
        }
        MathNode::Mtext(t) => {
            out.push_str("<mtext>");
            push_escaped_html(out, t);
            out.push_str("</mtext>");
        }
        MathNode::Mspace(w) => {
            let _ = write!(out, "<mspace width=\"{w}\"></mspace>");
        }
        MathNode::Mrow(children) => {
            out.push_str("<mrow>");
            render_math_nodes(children, out, display_block);
            out.push_str("</mrow>");
        }
        MathNode::Msup(base, sup) => {
            out.push_str("<msup>");
            render_math_node(base, out, display_block);
            render_math_node(sup, out, display_block);
            out.push_str("</msup>");
        }
        MathNode::Msub(base, sub) => {
            out.push_str("<msub>");
            render_math_node(base, out, display_block);
            render_math_node(sub, out, display_block);
            out.push_str("</msub>");
        }
        MathNode::Msubsup(base, sub, sup) => {
            out.push_str("<msubsup>");
            render_math_node(base, out, display_block);
            render_math_node(sub, out, display_block);
            render_math_node(sup, out, display_block);
            out.push_str("</msubsup>");
        }
        MathNode::Mfrac(num, den) => {
            out.push_str("<mfrac>");
            render_math_node(num, out, display_block);
            render_math_node(den, out, display_block);
            out.push_str("</mfrac>");
        }
        MathNode::Msqrt(inner) => {
            out.push_str("<msqrt>");
            render_math_node(inner, out, display_block);
            out.push_str("</msqrt>");
        }
        MathNode::Mover(inner, accent) => {
            out.push_str("<mover accent=\"true\">");
            render_math_node(inner, out, display_block);
            let _ = write!(out, "<mo>{accent}</mo></mover>");
        }
    }
}

fn is_fence_char(op: &str) -> bool {
    matches!(op, "(" | ")" | "[" | "]" | "{" | "}" | "|" | "⟨" | "⟩" | "⌊" | "⌋" | "⌈" | "⌉")
}

fn is_bare_named_operator(s: &str) -> bool {
    crate::math_runs::is_latex_operator_word(s)
}

fn is_named_operator_output(s: &str) -> bool {
    matches!(s, "lim sup" | "lim inf") || named_operator_text(s).is_some()
}

fn named_operator_text(cmd: &str) -> Option<&'static str> {
    match cmd {
        "limsup" => Some("lim sup"),
        "liminf" => Some("lim inf"),
        "bmod" | "pmod" => Some("mod"),
        "cot" => Some("cot"),
        "sec" => Some("sec"),
        "csc" => Some("csc"),
        "arcsin" => Some("arcsin"),
        "arccos" => Some("arccos"),
        "arctan" => Some("arctan"),
        "sinh" => Some("sinh"),
        "cosh" => Some("cosh"),
        "tanh" => Some("tanh"),
        other => crate::math_runs::canonical_latex_operator_word(other),
    }
}

fn latex_symbol_text(cmd: &str) -> Option<&'static str> {
    Some(match cmd {
        "geq" | "ge" => "≥",
        "leq" | "le" => "≤",
        "ll" => "≪",
        "gg" => "≫",
        "neq" | "ne" => "≠",
        "approx" => "≈",
        "equiv" => "≡",
        "sim" => "∼",
        "simeq" | "cong" => "≅",
        "times" => "×",
        "cdot" => "·",
        "cdots" => "⋯",
        "ldots" | "dots" => "…",
        "pm" => "±",
        "mp" => "∓",
        "infty" => "∞",
        "notin" => "∉",
        "in" => "∈",
        "subseteq" => "⊆",
        "subset" => "⊂",
        "supseteq" => "⊇",
        "supset" => "⊃",
        "cup" => "∪",
        "cap" => "∩",
        "otimes" => "⊗",
        "oplus" => "⊕",
        "perp" | "bot" => "⊥",
        "top" => "⊤",
        "ast" => "∗",
        "star" => "⋆",
        "circ" => "∘",
        "forall" => "∀",
        "exists" => "∃",
        "emptyset" | "varnothing" => "∅",
        "nabla" => "∇",
        "partial" => "∂",
        "rightarrow" | "to" => "→",
        "leftarrow" => "←",
        "mapsto" => "↦",
        "Rightarrow" => "⇒",
        "Leftarrow" => "⇐",
        "iff" | "Leftrightarrow" => "⇔",
        "langle" => "⟨",
        "rangle" => "⟩",
        "lfloor" => "⌊",
        "rfloor" => "⌋",
        "lceil" => "⌈",
        "rceil" => "⌉",
        "sum" => "∑",
        "prod" => "∏",
        "int" => "∫",
        "ell" => "ℓ",
        "alpha" => "α",
        "beta" => "β",
        "gamma" => "γ",
        "delta" => "δ",
        "epsilon" | "varepsilon" => "ε",
        "zeta" => "ζ",
        "eta" => "η",
        "theta" | "vartheta" => "θ",
        "iota" => "ι",
        "kappa" => "κ",
        "lambda" => "λ",
        "mu" => "μ",
        "nu" => "ν",
        "xi" => "ξ",
        "pi" | "varpi" => "π",
        "rho" | "varrho" => "ρ",
        "sigma" | "varsigma" => "σ",
        "tau" => "τ",
        "upsilon" => "υ",
        "phi" | "varphi" => "φ",
        "chi" => "χ",
        "psi" => "ψ",
        "omega" => "ω",
        "Gamma" => "Γ",
        "Delta" => "Δ",
        "Theta" => "Θ",
        "Lambda" => "Λ",
        "Xi" => "Ξ",
        "Pi" => "Π",
        "Sigma" => "Σ",
        "Upsilon" => "Υ",
        "Phi" => "Φ",
        "Psi" => "Ψ",
        "Omega" => "Ω",
        _ => return None,
    })
}

const fn to_blackboard_bold(c: char) -> char {
    match c {
        'C' => 'ℂ',
        'F' => '𝔽',
        'H' => 'ℍ',
        'N' => 'ℕ',
        'P' => 'ℙ',
        'Q' => 'ℚ',
        'R' => 'ℝ',
        'Z' => 'ℤ',
        other => other,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_render_inline_math_html_typesets_complexity_and_skips_currency() {
        let html = render_inline_math_html(
            "On the recently proposed $o(n \\log n)$ integer multiplication algorithm",
        );
        assert!(html.contains("<math><mi>o</mi><mo stretchy=\"false\">(</mo><mi>n</mi>"));
        assert!(html.contains("<mi mathvariant=\"normal\">log</mi>"));
        assert!(html.contains("<mi>n</mi><mo stretchy=\"false\">)</mo></math>"));

        let stripped = strip_inline_math_delimiters(
            "On the recently proposed $o(n \\log n)$ integer multiplication algorithm",
        );
        assert_eq!(
            stripped,
            "On the recently proposed o(n log n) integer multiplication algorithm"
        );

        // Currency must never be misinterpreted as inline math; `<script>` blocks are dropped
        // and unknown tags remain safely escaped.
        let currency = "Costs $5 today and $10 tomorrow (<script>x</script> <Markup>).";
        let rendered_currency = render_inline_math_html(currency);
        assert!(!rendered_currency.contains("<math>"));
        assert!(rendered_currency.contains("$5 today and $10 tomorrow"));
        assert!(!rendered_currency.contains("<script>"));
        assert!(!rendered_currency.contains('x'));
        assert!(rendered_currency.contains("&lt;Markup&gt;"));
    }

    #[test]
    fn test_render_inline_math_html_preserves_safe_sub_and_sup_tags_and_escapes_unsafe_markup() {
        assert_eq!(
            render_inline_math_html(
                "Measuring CO<sub>2</sub> & H<sub>2</sub>O in 10<sup>6</sup> stars"
            ),
            "Measuring CO<sub>2</sub> &amp; H<sub>2</sub>O in 10<sup>6</sup> stars"
        );
        assert_eq!(
            render_inline_math_html("Mixed <SUB>a & b</SUB> and $x^2$"),
            "Mixed <sub>a &amp; b</sub> and <math><msup><mi>x</mi><mn>2</mn></msup></math>"
        );
        assert_eq!(
            strip_inline_math_delimiters("Measuring CO<sub>2</sub> in 10<sup>6</sup> stars"),
            "Measuring CO2 in 106 stars"
        );
        // Attributes are stripped, `<script>` is dropped, unclosed formatting tags are balanced,
        // empty tags are omitted, and unknown tags remain escaped.
        let unsafe_title = r#"<sub onclick="x">2</sub> <sub><script>1</script></sub> <sub>unclosed <sub></sub> <Markup>"#;
        let rendered = render_inline_math_html(unsafe_title);
        assert_eq!(rendered, "<sub>2</sub>  <sub>unclosed </sub> &lt;Markup&gt;");
        assert!(!rendered.contains("onclick"));
        assert!(!rendered.contains("<script>"));
        assert!(rendered.contains("&lt;Markup&gt;"));

        // Multi-byte UTF-8 characters near `<` must never panic on byte-boundary slicing.
        for multibyte in ["Cost < 10€", "x < 20×y", "<ab🚀>", "<xy“quote”>"] {
            let escaped = render_inline_math_html(multibyte);
            assert!(escaped.contains("&lt;"), "expected escaped `<` for {multibyte}: {escaped}");
            assert_eq!(strip_inline_math_delimiters(multibyte), multibyte);
        }
        // Multi-byte UTF-8 characters inside `<sub>` work without byte-slicing issues.
        let greek_sub = format!("A<sub>{}</sub>", "α".repeat(40));
        assert_eq!(render_inline_math_html(&greek_sub), greek_sub);
    }

    #[test]
    fn test_render_latex_expr_to_mathml_handles_scripts_fracs_greek_and_blackboard() {
        let html = render_inline_math_html(r"$O(n (\log n)^{1-\varepsilon})$ in $\mathbb{F}_2^m$");
        assert!(html.contains("<msup>"));
        assert!(html.contains("<mi>ε</mi>"));
        assert!(
            html.contains(
                "<msubsup><mi mathvariant=\"normal\">𝔽</mi><mn>2</mn><mi>m</mi></msubsup>"
            )
        );

        let frac = render_latex_expr_to_mathml(r"\frac{a + b}{\sqrt{n}}", true);
        assert!(frac.starts_with("<math display=\"block\"><mfrac>"));
        assert!(frac.contains("<msqrt><mi>n</mi></msqrt>"));
    }

    #[test]
    fn test_latex_expr_to_plain_text_formats_frac_and_blackboard() {
        assert_eq!(latex_expr_to_plain_text(r"\frac{a+1}{b}"), "a+1/b");
        assert_eq!(latex_expr_to_plain_text(r"x \in \mathbb{R}^2"), "x ∈ ℝ^2");
        assert_eq!(latex_expr_to_plain_text(r"\sqrt{n} + \alpha_i"), "√n+α_i");
        assert_eq!(
            strip_inline_math_delimiters(r"Ratio $\frac{a+1}{b}$ over $\mathbb{R}$"),
            "Ratio a+1/b over ℝ"
        );
    }

    #[test]
    fn test_plain_text_and_mathml_operator_spacing_text_commands_and_style_directives() {
        // Scripted, multi-word, and PDF-emitted operators keep spacing in plain text and MathML.
        assert_eq!(latex_expr_to_plain_text(r"O(n \log^2 n)"), "O(n log^2 n)");
        assert_eq!(latex_expr_to_plain_text(r"O(n \log_2 n)"), "O(n log_2 n)");
        assert_eq!(latex_expr_to_plain_text(r"\lim_{n \to \infty} a_n"), "lim_n → ∞ a_n");
        assert_eq!(latex_expr_to_plain_text(r"x \limsup n"), "x lim sup n");
        assert_eq!(latex_expr_to_plain_text(r"n \lg n"), "n lg n");
        assert_eq!(latex_expr_to_plain_text(r"\rank A + \tr B"), "rank A+tr B");
        assert_eq!(latex_expr_to_plain_text(r"\sqrt{n} \log n"), "√n log n");
        assert_eq!(latex_expr_to_plain_text(r"\log \frac{n}{k}"), "log n/k");
        assert_eq!(latex_expr_to_plain_text(r"\frac{1}{n} \log n"), "1/n log n");
        assert_eq!(latex_expr_to_plain_text(r"f(x) \log n"), "f(x) log n");

        // Tight boundaries around \text{}, scripts, slashes, closers, roots, and arrows.
        assert_eq!(latex_expr_to_plain_text(r"(\text{foo})"), "(foo)");
        assert_eq!(latex_expr_to_plain_text(r"\text{max}^2"), "max^2");
        assert_eq!(latex_expr_to_plain_text(r"\frac{\text{a}}{\text{b}}"), "a/b");
        assert_eq!(latex_expr_to_plain_text(r"x_{\text{max}}, y"), "x_max,y");
        assert_eq!(latex_expr_to_plain_text(r"x_{\text{max}} + 1"), "x_max+1");
        assert_eq!(latex_expr_to_plain_text(r"\sqrt{\text{foo}}"), "√foo");
        assert_eq!(latex_expr_to_plain_text(r"(\to)"), "(→)");
        assert_eq!(latex_expr_to_plain_text(r"1 - \varepsilon"), "1-ε");
        assert_eq!(latex_expr_to_plain_text(r"f'(x)"), "f'(x)");

        // \texttt and style directives (\displaystyle, \limits) behave cleanly.
        assert_eq!(
            render_latex_expr_to_mathml(
                r"\displaystyle \texttt{foo} + \sum\limits_{i=1}^n i",
                false
            ),
            "<math><mtext>foo</mtext><mo>+</mo><msubsup><mo>∑</mo><mrow><mi>i</mi><mo>=</mo><mn>1</mn></mrow><mi>n</mi></msubsup><mi>i</mi></math>"
        );
        assert_eq!(latex_expr_to_plain_text(r"\displaystyle \frac{a}{b}"), "a/b");
    }

    #[test]
    fn test_pdf_emitted_operators_and_ll_gg_commands() {
        // Escaped commands emitted by PDF math-run coalescing plus \ll and \gg.
        assert_eq!(latex_expr_to_plain_text(r"n \lg n"), "n lg n");
        assert_eq!(latex_expr_to_plain_text(r"\lcm(a, b)"), "lcm(a,b)");
        assert_eq!(latex_expr_to_plain_text(r"\sgn(x)"), "sgn(x)");
        assert_eq!(latex_expr_to_plain_text(r"\supp(f)"), "supp(f)");
        assert_eq!(latex_expr_to_plain_text(r"\rank(M) + \tr(M)"), "rank(M)+tr(M)");
        assert_eq!(latex_expr_to_plain_text(r"a \ll b \gg c"), "a ≪ b ≫ c");

        // Bare operator words also render upright with proper spacing in MathML.
        for op in ["lg", "lcm", "sgn", "supp", "rank", "tr"] {
            let mathml = render_latex_expr_to_mathml(&format!("{op} x"), false);
            assert!(
                mathml.contains(&format!("<mi mathvariant=\"normal\">{op}</mi>")),
                "expected upright operator for bare '{op}' in {mathml}"
            );
        }
        let rel_mathml = render_latex_expr_to_mathml(r"a \ll b \gg c", false);
        assert!(rel_mathml.contains("<mo>≪</mo>"), "missing ≪ in {rel_mathml}");
        assert!(rel_mathml.contains("<mo>≫</mo>"), "missing ≫ in {rel_mathml}");
    }

    #[test]
    fn test_styled_runs_accents_escaped_dollars_scripts_and_bold() {
        // Escaped dollar unescapes cleanly without pairing with following $x$.
        let escaped_runs = render_inline_math_styled_runs(r"Price \$5 and $x$");
        let escaped_text: String = escaped_runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(escaped_text, "Price $5 and x");
        assert!(escaped_runs.iter().any(|r| r.italic && r.text == "x"));

        // Bare and escaped named operators stay upright while variables are italic.
        let bare = render_inline_math_styled_runs("$o(n log n)$");
        let bare_text: String = bare.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(bare_text, "o(n log n)");
        assert!(bare.iter().any(|r| r.italic && r.text == "o"));
        assert!(bare.iter().any(|r| r.italic && r.text == "n"));
        assert!(bare.iter().all(|r| !(r.italic && r.text.contains("log"))));

        // Scripts combine with italic/bold cleanly, and Mtext inside subscripts has no leading space.
        let scripts =
            render_inline_math_styled_runs(r"$\mathbb{F}_2^m$ and $x_{\text{max}} + \mathbf{v}$");
        assert!(
            scripts.iter().any(|r| r.text == "𝔽" && !r.italic && r.script == MathScript::Normal)
        );
        assert!(scripts.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
        assert!(
            scripts
                .iter()
                .any(|r| r.text == "m" && r.italic && r.script == MathScript::Superscript)
        );
        assert!(
            scripts
                .iter()
                .any(|r| r.text == "max" && !r.italic && r.script == MathScript::Subscript)
        );
        assert!(scripts.iter().any(|r| r.text == "v" && r.bold && !r.italic));

        // Combining accents are preserved in both plain text and styled runs.
        assert_eq!(
            strip_inline_math_delimiters(
                r"$\hat{x}\log n$ and $\tilde{y}\log n$ and $\bar{z}\log n$ and $\vec{v}\log n$"
            ),
            "x\u{0302} log n and y\u{0303} log n and z\u{0304} log n and v\u{20D7} log n"
        );
        let accent_runs = render_inline_math_styled_runs(r"$\hat{x}\log n$");
        assert!(accent_runs.iter().any(|r| r.italic && r.text == "x\u{0302}"));

        // Safe HTML <sub>/<sup> tags strip attributes and balance unclosed tags while unknown
        // tags stay literal text.
        let chem =
            render_inline_math_styled_runs("Measuring CO<sub>2</sub> and 10<sup>6</sup> stars");
        let chem_text: String = chem.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(chem_text, "Measuring CO2 and 106 stars");
        assert!(chem.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
        assert!(chem.iter().any(|r| r.text == "6" && r.script == MathScript::Superscript));

        let attributed_html = r#"<sub class="x">2</sub> <sub>unclosed <Markup>"#;
        let attributed_runs = render_inline_math_styled_runs(attributed_html);
        let attributed_text: String = attributed_runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(attributed_text, "2 unclosed <Markup>");
        assert!(attributed_runs.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
        assert!(
            attributed_runs
                .iter()
                .any(|r| r.text.contains("<Markup>") && r.script == MathScript::Subscript)
        );
    }

    #[test]
    fn test_escaped_dollar_inside_script_tags_empty_mover_and_styled_spacing() {
        // Blocking 1: `\$` inside `<sub>`/`<sup>` must not split or leak raw HTML tags.
        let sub_dollar = r"Price <sub>\$5</sub> and <sup>\$10</sup>";
        assert_eq!(render_inline_math_html(sub_dollar), "Price <sub>$5</sub> and <sup>$10</sup>");
        assert_eq!(strip_inline_math_delimiters(sub_dollar), "Price $5 and $10");
        let sub_runs = render_inline_math_styled_runs(sub_dollar);
        let sub_text: String = sub_runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(sub_text, "Price $5 and $10");
        assert!(sub_runs.iter().any(|r| r.text == "$5" && r.script == MathScript::Subscript));
        assert!(sub_runs.iter().any(|r| r.text == "$10" && r.script == MathScript::Superscript));

        // Blocking 2: StyledMathWriter spaces commas and binary operators in normal script,
        // while keeping subscript commas and superscript stars tight.
        let styled = |s: &str| -> String {
            render_inline_math_styled_runs(s).into_iter().map(|r| r.text).collect()
        };
        assert_eq!(styled(r"$\langle\tilde{x}, \hat{n}\rangle$"), "⟨x\u{0303}, n\u{0302}⟩");
        assert_eq!(styled(r"$\lcm(a, b)$"), "lcm(a, b)");
        assert_eq!(
            styled(r"$a \times b \pm c \cdot d \mp e \perp f \star g$"),
            "a × b ± c · d ∓ e ⊥ f ⋆ g"
        );
        assert_eq!(styled(r"$a_{i,j}$"), "ai,j");
        assert_eq!(styled(r"$x^*$"), "x∗");

        // Blocking 3: Empty Mover (`\hat{}`) must not attach a combining mark to preceding chars.
        assert_eq!(strip_inline_math_delimiters(r"$a + \hat{}$"), "a+");
        assert_eq!(styled(r"$a + \hat{}$"), "a+");

        // Polish 7: Combining marks before \text{}, Unicode fences, and empty scripts before ops.
        assert_eq!(strip_inline_math_delimiters(r"$\hat{x}\text{foo}$"), "x\u{0302} foo");
        assert_eq!(styled(r"$\hat{x}\text{foo}$"), "x\u{0302} foo");
        assert_eq!(strip_inline_math_delimiters(r"$\langle\text{foo}\rangle$"), "⟨foo⟩");
        assert_eq!(styled(r"$\langle\text{foo}\rangle$"), "⟨foo⟩");
        assert_eq!(styled(r"$x^{}\log n$"), "x log n");
    }

    #[test]
    fn test_render_latex_expr_styled_runs_handles_bare_delimited_and_prefix_safe_commands() {
        let bare = render_latex_expr_styled_runs(r"p\geq 17");
        let bare_text: String = bare.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(bare_text, "p ≥ 17");
        assert!(bare.iter().any(|r| r.text == "p" && r.italic));

        let delimited = render_latex_expr_styled_runs(r"$x^2 + 1$");
        let delimited_text: String = delimited.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(delimited_text, "x2+1");
        assert!(delimited.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));

        let complex = render_latex_expr_styled_runs(
            r"\left( \int_0^1 x^\top \alpha \le \textbf{M} \in \mathbb{R} \right)",
        );
        let complex_text: String = complex.iter().map(|r| r.text.as_str()).collect();
        assert!(complex_text.contains('∫'));
        assert!(complex_text.contains('⊤'));
        assert!(complex_text.contains('α'));
        assert!(complex_text.contains('≤'));
        assert!(complex_text.contains('∈'));
        assert!(complex_text.contains('ℝ'));
        assert!(!complex_text.contains("≤ft"));
        assert!(!complex_text.contains("∈t"));
        assert!(!complex_text.contains("→p"));
        assert!(complex.iter().any(|r| r.text == "M" && r.bold && !r.italic));
        assert!(complex.iter().any(|r| r.text == "⊤" && r.script == MathScript::Superscript));

        assert_eq!(render_latex_expr_styled_runs("  $$  "), Vec::new());
        assert_eq!(render_latex_expr_styled_runs(""), Vec::new());
    }

    #[test]
    fn test_inline_html_formatting_nesting_entities_and_non_html_preservation() {
        // Basic italic/bold/sub/sup & JATS tags.
        assert_eq!(
            render_inline_math_html("Review in <i>Nature</i> &amp; <em>Science</em>"),
            "Review in <i>Nature</i> &amp; <i>Science</i>"
        );
        assert_eq!(
            render_inline_math_html(
                "<cite>Cell</cite>, <jats:italic>PNAS</jats:italic>, <bold>Bold</bold>, <strong>Strong</strong>"
            ),
            "<i>Cell</i>, <i>PNAS</i>, <b>Bold</b>, <b>Strong</b>"
        );

        // Nested formatting tags & attribute stripping.
        assert_eq!(
            render_inline_math_html(r#"<i class="journal" onclick="alert(1)">H<sub>2</sub>O</i>"#),
            "<i>H<sub>2</sub>O</i>"
        );
        assert_eq!(
            render_inline_math_html("<sup><i>n</i></sup> and <b><i>Nature</i></b>"),
            "<sup><i>n</i></sup> and <b><i>Nature</i></b>"
        );
        assert_eq!(
            render_inline_math_html(r#"<span class="x"><i data-id="1">Nature</i></span>"#),
            "<i>Nature</i>"
        );

        // Unclosed formatting tags are cleanly balanced.
        assert_eq!(render_inline_math_html(r#"<i class="j">Nature"#), "<i>Nature</i>");
        assert_eq!(render_inline_math_html("In <i>Nature"), "In <i>Nature</i>");
        // Misnested tags are rebalanced cleanly.
        assert_eq!(render_inline_math_html("<b><i>foo</b>bar</i>"), "<b><i>foo</i></b><i>bar</i>");

        // Comments, script, style are dropped safely; block/<br> tags insert space.
        assert_eq!(
            render_inline_math_html(
                "Hello<!-- secret --><script>alert(1)</script><style>body{}</style><br/>World"
            ),
            "Hello World"
        );
        assert_eq!(render_inline_math_html("<p>Alpha</p><p>Beta</p>"), "Alpha Beta");
    }

    #[test]
    fn test_inline_html_preserves_non_html_brackets_and_decodes_entities() {
        // Non-HTML angle brackets and generic types MUST remain intact.
        for literal in [
            "Vec<T>",
            "Result<T, E>",
            "std::vector<int>",
            "Option<U>",
            "Either<A, B>",
            "Box<S>",
            "Vec<I>",
            "a<b>c",
            "a<b and c>d",
            "x < y && z > w",
            "a < b",
            "Costs $5 and $10",
        ] {
            let html = render_inline_math_html(literal);
            assert_eq!(html, escape_html(literal), "HTML corrupted literal: {literal}");
            assert_eq!(strip_inline_math_delimiters(literal), literal);
            assert_eq!(normalize_title_text(literal), literal);
            assert_eq!(normalize_plain_text(literal), literal);
        }

        // Unpaired entity-encoded tags stay literal text (do NOT become active tags).
        assert_eq!(
            render_inline_math_html("Using &lt;div&gt; in HTML"),
            "Using &lt;div&gt; in HTML"
        );
        assert_eq!(
            strip_inline_math_delimiters("Using &lt;div&gt; in HTML"),
            "Using <div> in HTML"
        );
        assert_eq!(normalize_title_text("Using &lt;div&gt; in HTML"), "Using <div> in HTML");
        assert_eq!(
            render_inline_math_html(&normalize_title_text("Using &lt;div&gt; in HTML")),
            "Using &lt;div&gt; in HTML"
        );
        assert_eq!(
            render_inline_math_html("Comparing &lt;i&gt; and &lt;em&gt;"),
            "Comparing &lt;i&gt; and &lt;em&gt;"
        );
        assert_eq!(
            render_inline_math_html(&normalize_title_text("Comparing &lt;i&gt; and &lt;em&gt;")),
            "Comparing &lt;i&gt; and &lt;em&gt;"
        );

        // Balanced double-encoded safe inline tags are unwrapped ONLY by feed-specific helpers,
        // while `normalize_title_text` / `render_inline_math_html` preserve entity-encoded markup
        // literally so XHTML titles and `<code>&lt;i&gt;foo&lt;/i&gt;</code>` stay safe.
        assert_eq!(
            normalize_feed_title_text("Review of &lt;i&gt;Nature&lt;/i&gt;"),
            "Review of <i>Nature</i>"
        );
        assert_eq!(
            normalize_feed_plain_text("Review of &lt;i&gt;Nature&lt;/i&gt;"),
            "Review of Nature"
        );
        assert_eq!(
            render_inline_math_html("Review of &lt;i&gt;Nature&lt;/i&gt;"),
            "Review of &lt;i&gt;Nature&lt;/i&gt;"
        );
        assert_eq!(
            strip_inline_math_delimiters("Review of &lt;i&gt;Nature&lt;/i&gt;"),
            "Review of <i>Nature</i>"
        );

        // Greek & typographic HTML entities decode in leaf text.
        assert_eq!(
            render_inline_math_html("&alpha;-synuclein &mdash; 2&times;10<sup>6</sup>"),
            "α-synuclein — 2×10<sup>6</sup>"
        );
        assert_eq!(
            normalize_title_text("&alpha;-synuclein &mdash; <i>in vivo</i>"),
            "α-synuclein — <i>in vivo</i>"
        );
        assert_eq!(
            normalize_plain_text("  <span><i>Nature</i></span> &mdash; News  "),
            "Nature — News"
        );

        // Styled runs carry nested italic/bold/sub/sup styles.
        let runs = render_inline_math_styled_runs("<b><i>H<sub>2</sub>O</i></b> &amp; &alpha;");
        let combined: String = runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(combined, "H2O & α");
        assert!(
            runs.iter()
                .any(|r| r.text == "H" && r.bold && r.italic && r.script == MathScript::Normal)
        );
        assert!(
            runs.iter()
                .any(|r| r.text == "2" && r.bold && r.italic && r.script == MathScript::Subscript)
        );
        assert!(runs.iter().any(|r| r.text == " & α" && !r.bold && !r.italic));
    }

    #[test]
    fn test_render_mathml_styled_runs_handles_presentation_mathml_and_skips_annotations() {
        let mathml = r#"<math xmlns="http://www.w3.org/1998/Math/MathML">
            <semantics>
                <mrow>
                    <mi>x</mi>
                    <mo>+</mo>
                    <mfrac><mn>1</mn><msqrt><mi>n</mi></msqrt></mfrac>
                    <mo>+</mo>
                    <msubsup><mi mathvariant="bold-italic">M</mi><mn>0</mn><mn>2</mn></msubsup>
                    <mo>+</mo>
                    <mi>log</mi><mi>n</mi>
                </mrow>
                <annotation encoding="application/x-tex">x + \frac{1}{\sqrt{n}}</annotation>
            </semantics>
        </math>"#;
        let runs = render_mathml_styled_runs(mathml);
        let text: String = runs.iter().map(|r| r.text.as_str()).collect();
        assert!(!text.contains("\\frac"), "annotation must be skipped: {text}");
        assert!(text.contains("x+1/√n"), "unexpected MathML text: {text}");
        assert!(text.contains("log n"), "multi-char <mi> should space cleanly: {text}");
        assert!(runs.iter().any(|r| r.text == "x" && r.italic && !r.bold));
        assert!(runs.iter().any(|r| r.text == "M" && r.bold && r.italic));
        assert!(runs.iter().any(|r| r.text == "0" && r.script == MathScript::Subscript));
        assert!(runs.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));
        assert!(runs.iter().any(|r| r.text.contains("log") && !r.italic));

        // Operator spacing via `insert_operator_spacing`: before+after ops, tight before `(`,
        // and scripted operators (`log^2 n`).
        let join = |m: &str| -> String {
            render_mathml_styled_runs(m).into_iter().map(|r| r.text).collect()
        };
        assert_eq!(join("<math><mi>n</mi><mi>log</mi><mi>n</mi></math>"), "n log n");
        assert_eq!(join("<math><mi>log</mi><mo>(</mo><mi>n</mi><mo>)</mo></math>"), "log(n)");
        assert_eq!(join("<math><msup><mi>log</mi><mn>2</mn></msup><mi>n</mi></math>"), "log2 n");

        // Empty `<mrow></mrow>` placeholder slots must not shift superscripts into subscripts.
        let empty_sub = render_mathml_styled_runs(
            "<math><msubsup><mi>x</mi><mrow></mrow><mn>2</mn></msubsup></math>",
        );
        assert_eq!(empty_sub.iter().map(|r| r.text.as_str()).collect::<String>(), "x2");
        assert!(empty_sub.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));

        let pre_sup = render_mathml_styled_runs(
            "<math><msup><mrow></mrow><mn>14</mn></msup><mi>C</mi></math>",
        );
        assert_eq!(pre_sup.iter().map(|r| r.text.as_str()).collect::<String>(), "14C");
        assert!(pre_sup.iter().any(|r| r.text == "14" && r.script == MathScript::Superscript));
        assert!(pre_sup.iter().any(|r| r.text == "C" && r.script == MathScript::Normal));
    }

    #[test]
    fn test_normalize_title_text_idempotency_and_render_equivalence() {
        let cases = [
            "Using &lt;script&gt;alert(1)&lt;/script&gt;",
            "Using &lt;br&gt; in HTML",
            "Using &lt;/div&gt; here",
            "Using &lt;a href=&quot;/&quot;&gt; link",
            "Using &lt;!-- comment --&gt;",
            "Using &lt;i&gt;foo",
            "<code>&lt;i&gt;foo&lt;/i&gt;</code>",
            "<i>Note</i>: &lt;i&gt;foo&lt;/i&gt;",
            "Using &lt;i&gt;<span>foo</span>",
            "<i>Using &lt;i&gt; in HTML</i>",
            "Comparing &lt;i&gt; and <i>Nature</i>",
            "Using &lt;sub&gt; in H<sub>2</sub>O",
            "Using &lt;!-- &lt;br&gt; --&gt;",
            "Using &lt;a title=&quot;&lt;br&gt;&quot;&gt;",
            "Using &lt;div&gt; in HTML",
            "Comparing &lt;i&gt; and &lt;em&gt;",
            "Vec&lt;T&gt; &amp; Result&lt;T, E&gt;",
            "Bounds when x &lt; y &amp;&amp; z &gt; w",
            "Review in <i>Nature</i> &mdash; H<sub>2</sub>O &amp; $o(n \\log n)$",
            "Alpha &#0; &#x0; &alpha;-synuclein",
        ];
        for raw in cases {
            let once = normalize_title_text(raw);
            let twice = normalize_title_text(&once);
            assert_eq!(twice, once, "normalize_title_text not idempotent for {raw:?}");
            assert_eq!(
                render_inline_math_html(&once),
                render_inline_math_html(raw),
                "render_inline_math_html diverged after normalize_title_text for {raw:?} (norm={once:?})"
            );
        }
        // Benign `<` still decodes cleanly while active encoded tags stay escaped.
        assert_eq!(normalize_title_text("x &lt; y"), "x < y");
        assert_eq!(normalize_title_text("Vec&lt;T&gt;"), "Vec<T>");
        assert_eq!(normalize_title_text("Using &lt;div&gt; in HTML"), "Using <div> in HTML");
        assert_eq!(
            normalize_title_text("Using &lt;script&gt;alert(1)&lt;/script&gt;"),
            "Using &lt;script&gt;alert(1)&lt;/script&gt;"
        );
        assert_eq!(normalize_title_text("Using &lt;br&gt; in HTML"), "Using &lt;br&gt; in HTML");
        assert_eq!(normalize_title_text("Using &lt;/div&gt; here"), "Using &lt;/div&gt; here");
        assert_eq!(
            normalize_title_text("Using &lt;!-- comment --&gt;"),
            "Using &lt;!-- comment --&gt;"
        );
        assert_eq!(normalize_title_text("Using &lt;i&gt;foo"), "Using &lt;i&gt;foo");
    }

    #[test]
    fn test_normalize_plain_paragraphs_and_contains_reader_html_markup() {
        assert_eq!(
            normalize_plain_paragraphs(
                "First <i>para</i> &mdash; line 1\nline 2\r\n  \r\nSecond para with $x < y$ & Vec<T>\n\t\nThird <b>para</b>"
            ),
            "First para — line 1 line 2\n\nSecond para with $x < y$ & Vec<T>\n\nThird para"
        );

        // Structural/rich HTML markup returns true.
        for markup in [
            "<p>In <i>Nature</i></p>",
            "<p>Truncated summary",
            "<div>Block</div>",
            "<ul><li>Item</li></ul>",
            "Line 1<br>Line 2",
            "Line 1<br/>Line 2",
            "See <a href=\"https://example.com\">paper</a>",
            "<img src=\"https://example.com/a.png\">",
            "<math><mi>x</mi></math>",
            "<table><tr><td>1</td></tr></table>",
        ] {
            assert!(contains_reader_html_markup(markup), "expected true for {markup:?}");
        }

        // Generic types, inequalities, math, comments, and simple inline-only formatting return false.
        for plain in [
            "Vec<P>",
            "Box<TR>",
            "Arc<UL>",
            "Box<BR>",
            "Vec<HR>",
            "Option<A>",
            "Using <div> in HTML",
            "In <i>Nature</i> and H<sub>2</sub>O with <b>bold</b>",
            "Bounds when $x < p$ and $a > b$",
            "<!-- comment only --> plain text",
            "x < y && z > w",
        ] {
            assert!(!contains_reader_html_markup(plain), "expected false for {plain:?}");
        }
    }

    #[test]
    fn test_should_heal_unnormalized_title_edge_cases() {
        // Generic uppercase single-letter type params alongside real italic tags.
        assert!(should_heal_unnormalized_title("Vec<I> in Nature", "Vec<I> in <i>Nature</i>"));
        assert_eq!(normalize_title_text("Vec<I> in <i>Nature</i>"), "Vec<I> in <i>Nature</i>");
        // Numeric double-encoded balanced safe inline tags.
        assert!(should_heal_unnormalized_title(
            "Review of &#60;i&#62;Nature&#60;/i&#62;",
            "Review of <i>Nature</i>"
        ));
        // Encoded `<script>` title must NOT heal into a truncated title that dropped its text.
        assert!(!should_heal_unnormalized_title(
            "XSS via &lt;script&gt;alert(1)&lt;/script&gt; in JS",
            "XSS via in JS"
        ));
        // Standard legacy healing & distinct-title protection.
        assert!(should_heal_unnormalized_title(
            r#"<span class="j"><i>Nature</i></span> &mdash; Study"#,
            "<i>Nature</i> — Study"
        ));
        assert!(should_heal_unnormalized_title(
            r"Bounds for $o(n \log n)$ in Nature",
            r"Bounds for $o(n \log n)$ in <i>Nature</i>"
        ));
        assert!(!should_heal_unnormalized_title("Bounds in <i>Nature</i>", "Bounds in Nature"));
        assert!(!should_heal_unnormalized_title("Old <em>Title</em>", "Completely Different"));
    }
}
