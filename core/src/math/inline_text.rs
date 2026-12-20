use std::{borrow::Cow, collections::HashMap};

use super::{
    MathScript, StyledMathRun,
    latex::{
        StyledMathWriter, find_display_math_end, find_inline_math_end, latex_expr_to_plain_text,
        parse_latex_nodes,
    },
    mathml::render_latex_expr_to_mathml,
};
use crate::{
    document_meta::collapse_whitespace,
    html::policy::is_block_tag,
    html_escape::{escape_html, push_escaped_html},
    xml_util::decode_html_entities,
};

const MAX_INLINE_HTML_DEPTH: usize = 8;
const MAX_INLINE_TAG_BYTES: usize = 1024;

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
    RawText(&'a str),
    SpaceBoundary,
    Format(InlineFormat, Vec<Self>),
    Math { expr: &'a str, display: bool },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum KnownNsPrefix {
    None,
    Jats,
    Other,
}

fn strip_known_ns_prefix(raw_name: &str) -> (&str, KnownNsPrefix) {
    if let Some((prefix, local)) = raw_name.split_once(':')
        && !local.is_empty()
    {
        if prefix.eq_ignore_ascii_case("jats") {
            return (local, KnownNsPrefix::Jats);
        }
        if prefix.eq_ignore_ascii_case("xhtml")
            || prefix.eq_ignore_ascii_case("html")
            || prefix.eq_ignore_ascii_case("mml")
        {
            return (local, KnownNsPrefix::Other);
        }
    }
    (raw_name, KnownNsPrefix::None)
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
        "title" | "sec" | "abstract" => KnownTagKind::BlockStrip,
        tag if is_block_tag(tag) => KnownTagKind::BlockStrip,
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
    let (local, ns_prefix) = strip_known_ns_prefix(raw_name);
    let local_lower = local.to_ascii_lowercase();
    let kind = classify_known_tag(&local_lower)
        .or_else(|| (ns_prefix == KnownNsPrefix::Jats).then_some(KnownTagKind::BlockStrip))?;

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
    let (local, ns_prefix) = strip_known_ns_prefix(raw_name);
    let has_ns_prefix = ns_prefix != KnownNsPrefix::None;
    let is_all_lowercase = !local.bytes().any(|b| b.is_ascii_uppercase());
    let local_lower = local.to_ascii_lowercase();
    let kind = classify_known_tag(&local_lower)
        .or_else(|| (ns_prefix == KnownNsPrefix::Jats).then_some(KnownTagKind::BlockStrip))?;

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
            if bytes[i..].starts_with(b"<![CDATA[") {
                builder.push_text(&text[plain_start..i]);
                let cdata_start = i + 9;
                if let Some(rel) = memchr::memmem::find(&bytes[cdata_start..], b"]]>") {
                    let cdata_end = cdata_start + rel;
                    if cdata_end > cdata_start {
                        builder.push_node(InlineNode::RawText(&text[cdata_start..cdata_end]));
                    }
                    let next_i = cdata_end + 3;
                    i = next_i;
                    plain_start = next_i;
                } else {
                    if cdata_start < bytes.len() {
                        builder.push_node(InlineNode::RawText(&text[cdata_start..]));
                    }
                    i = bytes.len();
                    plain_start = bytes.len();
                }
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

pub(super) const fn is_escaped_dollar(bytes: &[u8], dollar_idx: usize, min_idx: usize) -> bool {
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
                InlineNode::Text(raw) | InlineNode::RawText(raw) => {
                    let decoded = if matches!(node, InlineNode::RawText(_)) {
                        Cow::Borrowed(*raw)
                    } else {
                        decode_leaf_text_for_render(raw)
                    };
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
        decode_entities: bool,
        preserve_format: bool,
        node_has_next: bool,
        following_closes: FormatCloseMask,
    ) {
        let decoded = if decode_entities && raw.contains('&') {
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
        let collapsed = collapse_whitespace(&decoded);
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
                InlineNode::Text(raw) | InlineNode::RawText(raw) => {
                    self.push_normalized_text_leaf(
                        raw,
                        matches!(node, InlineNode::Text(_)),
                        preserve_format,
                        node_has_next,
                        following_closes,
                    );
                }
                InlineNode::Math { expr, display } => {
                    let collapsed = collapse_whitespace(expr);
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
        InlineNode::Text(_)
        | InlineNode::RawText(_)
        | InlineNode::SpaceBoundary
        | InlineNode::Math { .. } => FormatCloseMask::EMPTY,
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
                InlineNode::Text(raw) | InlineNode::RawText(raw) => {
                    let decoded = if matches!(node, InlineNode::RawText(_)) {
                        Cow::Borrowed(*raw)
                    } else {
                        decode_leaf_text_for_render(raw)
                    };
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
            InlineNode::Text(raw) | InlineNode::RawText(raw) => {
                let decoded = if matches!(node, InlineNode::RawText(_)) {
                    Cow::Borrowed(*raw)
                } else {
                    decode_leaf_text_for_render(raw)
                };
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
/// `<title type="html">`.
///
/// Unwraps one layer of balanced, safe inline HTML tags before running [`normalize_title_text`].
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
fn has_canonical_inline_format_tags(text: &str) -> bool {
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
    let plain_existing = collapse_whitespace(&strip_inline_math_delimiters(existing_title));
    let plain_cand = collapse_whitespace(&strip_inline_math_delimiters(&norm_cand));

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
