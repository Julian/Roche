use std::collections::{HashSet, VecDeque};

use super::{
    code_lang::extract_language_hint_from_element,
    dom::{DomElement, DomNode, has_non_ws_text},
    policy::{is_block_tag, is_void_tag},
};

const MIN_PROSE_NON_WS_CHARS: usize = 200;
const MIN_PROSE_WORDS: usize = 35;
const MIN_EMBEDDED_BLOCK_PROSE_CHARS: usize = 120;
const MIN_EMBEDDED_BLOCK_PROSE_WORDS: usize = 20;
const STRICT_CODE_CHILD_MIN_CHARS: usize = 800;
const MAX_WRAPPER_DEPTH: usize = 48;
const MAX_SETEXT_HEADING_WIDTH: usize = 100;

const CODE_HINT_CLASSES: [&str; 25] = [
    "highlight",
    "highlighter-rouge",
    "prettyprint",
    "prism",
    "shiki",
    "hljs",
    "sourcecode",
    "codehilite",
    "code",
    "codeblock",
    "code-block",
    "listing",
    "programlisting",
    "screen",
    "terminal",
    "console",
    "ascii",
    "ascii-art",
    "diagram",
    "poem",
    "verse",
    "lyrics",
    "diff",
    "patch",
    "linenos",
];

const CODE_LINE_PREFIXES: [&str; 37] = [
    "#include",
    "#define",
    "#ifdef",
    "#ifndef",
    "#endif",
    "#pragma",
    "#!/",
    "import ",
    "package ",
    "using ",
    "namespace ",
    "struct ",
    "enum ",
    "impl ",
    "trait ",
    "fn ",
    "pub fn ",
    "pub struct ",
    "pub enum ",
    "def ",
    "async def ",
    "func ",
    "function ",
    "class ",
    "interface ",
    "const ",
    "let ",
    "var ",
    "return ",
    "public ",
    "private ",
    "protected ",
    "typedef ",
    "SELECT ",
    "CREATE TABLE",
    "DROP TABLE",
    ">>> ",
];

const CODE_OPERATORS: [&str; 15] =
    ["==", "!=", "<=", ">=", "->", "=>", "::", "&&", "||", "/*", "*/", ":=", "+=", "-=", "<<"];

const EMBEDDED_PROSE_BLOCK_TAGS: [&str; 10] =
    ["h1", "h2", "h3", "h4", "h5", "h6", "p", "blockquote", "ul", "ol"];

const NEUTRAL_PRE_CONTAINERS: [&str; 6] = ["div", "section", "article", "main", "center", "body"];

const TRANSPARENT_PRE_WRAPPERS: [&str; 6] = ["tt", "font", "big", "nobr", "span", "div"];

const HTML_DOCUMENT_OR_PROSE_TAGS: [&str; 53] = [
    "!doctype",
    "html",
    "head",
    "body",
    "meta",
    "title",
    "link",
    "script",
    "style",
    "p",
    "div",
    "span",
    "pre",
    "code",
    "tt",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "a",
    "img",
    "br",
    "hr",
    "ul",
    "ol",
    "li",
    "dl",
    "dt",
    "dd",
    "table",
    "tr",
    "td",
    "th",
    "blockquote",
    "figure",
    "section",
    "article",
    "main",
    "header",
    "footer",
    "nav",
    "aside",
    "b",
    "i",
    "em",
    "strong",
    "u",
    "s",
    "sub",
    "sup",
    "math",
];

#[derive(Debug, Clone, Copy)]
struct ProseStats {
    non_ws_chars: usize,
    words: usize,
    alpha_chars: usize,
    code_sym_chars: usize,
    box_draw_chars: usize,
    non_empty_lines: usize,
    code_like_lines: usize,
    tabular_lines: usize,
    sentence_stops: usize,
    long_line_chars: usize,
    total_line_chars: usize,
    transitions: usize,
    mid_sentence_wraps: usize,
    median_non_final_width: usize,
    disqualified_header: bool,
}

impl ProseStats {
    const fn passes_prose_check(self, has_embedded_prose_blocks: bool) -> bool {
        if self.disqualified_header || self.non_empty_lines == 0 {
            return false;
        }
        let min_chars = if has_embedded_prose_blocks {
            MIN_EMBEDDED_BLOCK_PROSE_CHARS
        } else {
            MIN_PROSE_NON_WS_CHARS
        };
        let min_words = if has_embedded_prose_blocks {
            MIN_EMBEDDED_BLOCK_PROSE_WORDS
        } else {
            MIN_PROSE_WORDS
        };
        if self.non_ws_chars < min_chars || self.words < min_words {
            return false;
        }
        if self.alpha_chars.saturating_mul(100) < self.non_ws_chars.saturating_mul(68) {
            return false;
        }
        let max_sym_pct = if has_embedded_prose_blocks { 7 } else { 5 };
        if self.code_sym_chars.saturating_mul(100) > self.non_ws_chars.saturating_mul(max_sym_pct) {
            return false;
        }
        if self.box_draw_chars.saturating_mul(100) >= self.non_ws_chars {
            return false;
        }
        if self.code_like_lines.saturating_mul(100) >= self.non_empty_lines.saturating_mul(15) {
            return false;
        }
        if self.tabular_lines.saturating_mul(100) >= self.non_empty_lines.saturating_mul(30) {
            return false;
        }
        if self.sentence_stops < 2 {
            return false;
        }
        if has_embedded_prose_blocks {
            return true;
        }
        let is_long_line_prose = self.total_line_chars > 0
            && self.long_line_chars.saturating_mul(100) >= self.total_line_chars.saturating_mul(40);
        let is_hard_wrapped_prose = self.transitions >= 2
            && self.median_non_final_width >= 52
            && self.mid_sentence_wraps.saturating_mul(100) >= self.transitions.saturating_mul(35);
        is_long_line_prose || is_hard_wrapped_prose
    }

    const fn passes_strict_code_child_prose_check(self) -> bool {
        self.non_ws_chars >= STRICT_CODE_CHILD_MIN_CHARS
            && self.code_like_lines == 0
            && self.code_sym_chars.saturating_mul(100) <= self.non_ws_chars.saturating_mul(2)
    }
}

/// Detects and reflows document-level plaintext / prose `<pre>` blocks (such as 1990s archive
/// pages wrapped in `<body><pre><tt>...</tt></pre></body>` or plain `<pre>...</pre>`) into
/// normal semantic HTML paragraphs, headings, and horizontal rules while preserving genuine code
/// blocks, poetry, tabular data, and ASCII diagrams.
pub(super) fn reflow_prose_pre_nodes(nodes: &mut Vec<DomNode>) {
    if !contains_pre_tag(nodes) {
        return;
    }

    let doc_non_ws = count_dom_non_ws_chars(nodes);
    if doc_non_ws < MIN_EMBEDDED_BLOCK_PROSE_CHARS {
        return;
    }

    let mut eligible_pre_non_ws = 0usize;
    let mut has_any_embedded_prose_pre = false;
    collect_eligible_pre_chars(
        nodes,
        false,
        &mut eligible_pre_non_ws,
        &mut has_any_embedded_prose_pre,
    );

    if eligible_pre_non_ws == 0 && !has_any_embedded_prose_pre {
        return;
    }

    let non_pre_non_ws = doc_non_ws.saturating_sub(eligible_pre_non_ws);
    let doc_dominant = eligible_pre_non_ws.saturating_mul(100) >= doc_non_ws.saturating_mul(75)
        || (non_pre_non_ws < 250 && eligible_pre_non_ws >= 400);
    let strict_doc_dominant =
        eligible_pre_non_ws.saturating_mul(100) >= doc_non_ws.saturating_mul(90);

    if !doc_dominant && !has_any_embedded_prose_pre {
        return;
    }

    rewrite_prose_pre_nodes(nodes, false, doc_dominant, strict_doc_dominant);
}

/// Returns `true` when `raw` looks like a raw multi-line plain-text document without HTML
/// structural or prose markup (allowing angle-bracket tokens like `Vec<T>` or `<user@host>`).
#[must_use]
pub(super) fn is_raw_plain_text_document(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() || !trimmed.contains('\n') {
        return false;
    }
    !contains_html_tag_markup(trimmed)
}

/// Reflows a raw plain-text document into semantic DOM nodes (`<p>`, Setext `<h2>`/`<h3>`, `<hr>`,
/// and `<pre>` for embedded ASCII diagrams) unless it unmistakably looks like source code, a
/// diff/patch, structured markup source, tabular data, or ASCII art (in which case it is preserved
/// inside `<pre>`).
#[must_use]
pub(super) fn raw_plain_text_to_dom(raw: &str) -> Vec<DomNode> {
    let stats = analyze_prose_stats(raw);
    if looks_like_preformatted_non_prose(&stats) {
        let trimmed = raw.trim_matches(|c| matches!(c, '\r' | '\n'));
        if trimmed.is_empty() {
            Vec::new()
        } else {
            vec![make_el("pre", Vec::new(), vec![DomNode::Text(trimmed.to_owned())])]
        }
    } else {
        reflow_nodes_to_blocks(vec![DomNode::Text(raw.to_owned())])
    }
}

/// Reflows an already-stored raw plain-text fragment (with no HTML tags and blank-line paragraphs
/// or reflowable prose) into semantic `<p>`/`<h2>`/`<h3>`/`<hr>` DOM nodes, returning `None` for
/// short single-block or non-prose fragments.
#[must_use]
pub(super) fn try_reflow_raw_plain_text_fragment(raw: &str) -> Option<Vec<DomNode>> {
    if !is_raw_plain_text_document(raw) {
        return None;
    }
    let stats = analyze_prose_stats(raw);
    if looks_like_preformatted_non_prose(&stats) {
        return None;
    }
    if stats.passes_prose_check(false) || (has_blank_line_break(raw) && stats.non_empty_lines >= 2)
    {
        Some(reflow_nodes_to_blocks(vec![DomNode::Text(raw.to_owned())]))
    } else {
        None
    }
}

const fn looks_like_preformatted_non_prose(stats: &ProseStats) -> bool {
    if stats.disqualified_header {
        return true;
    }
    if stats.non_empty_lines < 3 || stats.non_ws_chars == 0 {
        return false;
    }
    let low_alpha = stats.alpha_chars.saturating_mul(100) < stats.non_ws_chars.saturating_mul(55);
    let high_code_syms =
        stats.code_sym_chars.saturating_mul(100) > stats.non_ws_chars.saturating_mul(6);
    let has_box_art = stats.box_draw_chars.saturating_mul(100) >= stats.non_ws_chars;
    let high_code_lines =
        stats.code_like_lines.saturating_mul(100) >= stats.non_empty_lines.saturating_mul(20);
    let high_tabular =
        stats.tabular_lines.saturating_mul(100) >= stats.non_empty_lines.saturating_mul(35);
    low_alpha || high_code_syms || has_box_art || high_code_lines || high_tabular
}

/// Extracts an optional document title from the leading heading node produced by
/// [`raw_plain_text_to_dom`] (e.g. a Setext `===` underlined title).
#[must_use]
pub(super) fn leading_plain_text_heading_title(nodes: &[DomNode]) -> Option<String> {
    let DomNode::Element(first) = nodes.first()? else {
        return None;
    };
    if !matches!(first.tag.as_str(), "h1" | "h2") {
        return None;
    }
    let text = collapse_inline_ws(&first.plain_text());
    let trimmed = text.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

fn has_blank_line_break(raw: &str) -> bool {
    let mut saw_non_empty = false;
    let mut saw_blank_after_content = false;
    for line in raw.split('\n') {
        if line.trim().is_empty() {
            if saw_non_empty {
                saw_blank_after_content = true;
            }
        } else if saw_blank_after_content {
            return true;
        } else {
            saw_non_empty = true;
        }
    }
    false
}

fn contains_html_tag_markup(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        let Some(rel_lt) = bytes[i..].iter().position(|&b| b == b'<') else {
            return false;
        };
        let start = i + rel_lt;
        if bytes.get(start..start + 4) == Some(b"<!--") {
            return true;
        }
        let mut cursor = start + 1;
        if bytes.get(cursor) == Some(&b'/') {
            cursor += 1;
        }
        let name_start = cursor;
        while cursor < bytes.len()
            && (bytes[cursor].is_ascii_alphanumeric() || bytes[cursor] == b'!')
        {
            cursor += 1;
        }
        let name_len = cursor.saturating_sub(name_start);
        if name_len > 0 && name_len <= 10 {
            let boundary_ok = bytes
                .get(cursor)
                .is_some_and(|&b| b == b'>' || b == b'/' || b.is_ascii_whitespace());
            if boundary_ok && has_closing_gt(bytes, cursor) {
                let mut lower_buf = [0u8; 10];
                for (dst, &src) in lower_buf.iter_mut().zip(&bytes[name_start..cursor]) {
                    *dst = src.to_ascii_lowercase();
                }
                if let Ok(name) = std::str::from_utf8(&lower_buf[..name_len])
                    && HTML_DOCUMENT_OR_PROSE_TAGS.contains(&name)
                {
                    return true;
                }
            }
        }
        i = start + 1;
    }
    false
}

fn has_closing_gt(bytes: &[u8], start: usize) -> bool {
    let limit = bytes.len().min(start.saturating_add(512));
    let mut quote: Option<u8> = None;
    for &b in &bytes[start..limit] {
        match quote {
            Some(q) if b == q => quote = None,
            None if matches!(b, b'"' | b'\'') => quote = Some(b),
            None if b == b'>' => return true,
            None if b == b'<' => return false,
            Some(_) | None => {}
        }
    }
    false
}

fn contains_pre_tag(nodes: &[DomNode]) -> bool {
    nodes.iter().any(|node| match node {
        DomNode::Element(el) => el.tag == "pre" || contains_pre_tag(&el.children),
        DomNode::Text(_) | DomNode::TrustedRawHtml(_) => false,
    })
}

fn count_dom_non_ws_chars(nodes: &[DomNode]) -> usize {
    nodes.iter().fold(0usize, |acc, node| match node {
        DomNode::Text(t) | DomNode::TrustedRawHtml(t) => {
            acc.saturating_add(t.chars().filter(|c| !c.is_whitespace()).count())
        }
        DomNode::Element(el) => acc.saturating_add(count_dom_non_ws_chars(&el.children)),
    })
}

fn has_code_hint_attr(el: &DomElement) -> bool {
    if extract_language_hint_from_element(el).is_some() {
        return true;
    }
    el.attr("class").is_some_and(|cls| {
        cls.split_whitespace().any(|tok| {
            let lower = tok.to_ascii_lowercase();
            CODE_HINT_CLASSES.contains(&lower.as_str())
                || lower.starts_with("language-")
                || lower.starts_with("lang-")
                || lower.starts_with("brush:")
                || lower.starts_with("highlight-")
        })
    })
}

fn sole_meaningful_child(children: &[DomNode]) -> Option<&DomElement> {
    let mut found: Option<&DomElement> = None;
    for child in children {
        match child {
            DomNode::Text(t) if !has_non_ws_text(t) => {}
            DomNode::Text(_) | DomNode::TrustedRawHtml(_) => return None,
            DomNode::Element(el) => {
                if found.is_some() {
                    return None;
                }
                found = Some(el);
            }
        }
    }
    found
}

fn has_embedded_prose_blocks(nodes: &[DomNode]) -> bool {
    nodes.iter().any(|node| {
        let DomNode::Element(el) = node else {
            return false;
        };
        EMBEDDED_PROSE_BLOCK_TAGS.contains(&el.tag.as_str())
            || has_embedded_prose_blocks(&el.children)
    })
}

fn inspect_pre_code_child(pre: &DomElement) -> (bool, bool) {
    // Returns `(has_code_child, code_child_has_hint)`.
    if let Some(sole) = sole_meaningful_child(&pre.children)
        && sole.tag == "code"
    {
        let hinted = has_code_hint_attr(sole)
            || sole.has_attr("class")
            || sole.has_attr("data-lang")
            || sole.has_attr("data-language");
        return (true, hinted);
    }
    for child in &pre.children {
        if let DomNode::Element(el) = child
            && el.tag == "code"
            && (has_code_hint_attr(el)
                || el.has_attr("class")
                || el.has_attr("data-lang")
                || el.has_attr("data-language"))
        {
            return (true, true);
        }
    }
    (false, false)
}

#[derive(Debug, Clone, Copy)]
enum PreCandidateKind {
    Ineligible,
    EmbeddedProse { non_ws_chars: usize },
    PlainProse { non_ws_chars: usize },
    StrictCodeProse { non_ws_chars: usize },
}

impl PreCandidateKind {
    const fn eligible_chars(self) -> usize {
        match self {
            Self::Ineligible => 0,
            Self::EmbeddedProse { non_ws_chars }
            | Self::PlainProse { non_ws_chars }
            | Self::StrictCodeProse { non_ws_chars } => non_ws_chars,
        }
    }

    const fn is_embedded_prose(self) -> bool {
        matches!(self, Self::EmbeddedProse { .. })
    }

    const fn should_reflow(self, doc_dominant: bool, strict_doc_dominant: bool) -> bool {
        match self {
            Self::Ineligible => false,
            Self::EmbeddedProse { .. } => true,
            Self::PlainProse { .. } => doc_dominant,
            Self::StrictCodeProse { .. } => doc_dominant && strict_doc_dominant,
        }
    }

    const fn unwrap_code_wrapper(self) -> bool {
        matches!(self, Self::StrictCodeProse { .. } | Self::EmbeddedProse { .. })
    }
}

fn evaluate_pre_candidate(pre: &DomElement, ancestor_has_code_hint: bool) -> PreCandidateKind {
    if ancestor_has_code_hint || has_code_hint_attr(pre) {
        return PreCandidateKind::Ineligible;
    }
    let (has_code_child, code_child_hinted) = inspect_pre_code_child(pre);
    if code_child_hinted {
        return PreCandidateKind::Ineligible;
    }
    let has_embedded_blocks = has_embedded_prose_blocks(&pre.children);
    let mut text = String::new();
    extract_pre_analysis_text(&pre.children, &mut text);
    let stats = analyze_prose_stats(&text);
    if !stats.passes_prose_check(has_embedded_blocks) {
        return PreCandidateKind::Ineligible;
    }
    if has_embedded_blocks {
        PreCandidateKind::EmbeddedProse { non_ws_chars: stats.non_ws_chars }
    } else if has_code_child {
        if stats.passes_strict_code_child_prose_check() {
            PreCandidateKind::StrictCodeProse { non_ws_chars: stats.non_ws_chars }
        } else {
            PreCandidateKind::Ineligible
        }
    } else {
        PreCandidateKind::PlainProse { non_ws_chars: stats.non_ws_chars }
    }
}

fn extract_pre_analysis_text(nodes: &[DomNode], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(t) => out.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                if el.tag == "br" {
                    out.push('\n');
                } else if is_block_tag(&el.tag) {
                    if !out.ends_with("\n\n") {
                        out.push_str("\n\n");
                    }
                    extract_pre_analysis_text(&el.children, out);
                    if !out.ends_with("\n\n") {
                        out.push_str("\n\n");
                    }
                } else {
                    extract_pre_analysis_text(&el.children, out);
                }
            }
        }
    }
}

fn collect_eligible_pre_chars(
    nodes: &[DomNode],
    ancestor_has_code_hint: bool,
    eligible_pre_non_ws: &mut usize,
    has_any_embedded_prose_pre: &mut bool,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if el.tag == "pre" {
            let eval = evaluate_pre_candidate(el, ancestor_has_code_hint);
            *eligible_pre_non_ws = eligible_pre_non_ws.saturating_add(eval.eligible_chars());
            if eval.is_embedded_prose() {
                *has_any_embedded_prose_pre = true;
            }
            continue;
        }
        if NEUTRAL_PRE_CONTAINERS.contains(&el.tag.as_str()) {
            let next_hint = ancestor_has_code_hint || has_code_hint_attr(el);
            collect_eligible_pre_chars(
                &el.children,
                next_hint,
                eligible_pre_non_ws,
                has_any_embedded_prose_pre,
            );
        }
    }
}

fn rewrite_prose_pre_nodes(
    nodes: &mut Vec<DomNode>,
    ancestor_has_code_hint: bool,
    doc_dominant: bool,
    strict_doc_dominant: bool,
) {
    let mut out = Vec::with_capacity(nodes.len());
    for node in std::mem::take(nodes) {
        let DomNode::Element(mut el) = node else {
            out.push(node);
            continue;
        };
        if el.tag == "pre" {
            let eval = evaluate_pre_candidate(&el, ancestor_has_code_hint);
            if eval.should_reflow(doc_dominant, strict_doc_dominant) {
                let unwrapped = unwrap_outer_pre_wrappers(el.children, eval.unwrap_code_wrapper());
                out.extend(reflow_nodes_to_blocks(unwrapped));
            } else {
                out.push(DomNode::Element(el));
            }
            continue;
        }
        if NEUTRAL_PRE_CONTAINERS.contains(&el.tag.as_str()) {
            let next_hint = ancestor_has_code_hint || has_code_hint_attr(&el);
            rewrite_prose_pre_nodes(&mut el.children, next_hint, doc_dominant, strict_doc_dominant);
        }
        out.push(DomNode::Element(el));
    }
    *nodes = out;
}

fn unwrap_outer_pre_wrappers(mut children: Vec<DomNode>, unwrap_code: bool) -> Vec<DomNode> {
    for _ in 0..8 {
        let should_unwrap = sole_meaningful_child(&children).is_some_and(|sole| {
            TRANSPARENT_PRE_WRAPPERS.contains(&sole.tag.as_str())
                || (unwrap_code && sole.tag == "code")
        });
        if !should_unwrap {
            break;
        }
        children = children
            .into_iter()
            .find_map(|child| match child {
                DomNode::Element(el) => Some(el.children),
                DomNode::Text(_) | DomNode::TrustedRawHtml(_) => None,
            })
            .unwrap_or_default();
    }
    children
}

// ============================================================================
// Prose vs. Code / ASCII-Art / Tabular / Poetry Classifier
// ============================================================================

fn split_blank_line_paragraphs<'a>(lines: &[&'a str]) -> Vec<Vec<&'a str>> {
    let mut paragraphs = Vec::new();
    let mut current = Vec::new();
    for &line in lines {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            if !current.is_empty() {
                paragraphs.push(std::mem::take(&mut current));
            }
        } else {
            current.push(trimmed);
        }
    }
    if !current.is_empty() {
        paragraphs.push(current);
    }
    paragraphs
}

fn classify_diagram_paragraphs(paragraphs: &[Vec<&str>]) -> (Vec<bool>, bool) {
    let mut total_all_non_ws = 0usize;
    let mut diagram_non_ws = 0usize;
    let mut para_is_diagram = Vec::with_capacity(paragraphs.len());
    for para in paragraphs {
        let is_diag = para.len() >= 2 && looks_like_ascii_diagram_strs(para);
        let para_non_ws: usize =
            para.iter().map(|l| l.chars().filter(|c| !c.is_whitespace()).count()).sum();
        total_all_non_ws += para_non_ws;
        if is_diag {
            diagram_non_ws += para_non_ws;
        }
        para_is_diagram.push(is_diag);
    }
    let exclude_small_diagrams = diagram_non_ws > 0
        && diagram_non_ws.saturating_mul(100) < total_all_non_ws.saturating_mul(45);
    (para_is_diagram, exclude_small_diagrams)
}

fn has_disqualified_code_header(lines: &[&str]) -> bool {
    let first_non_empty = lines.iter().map(|l| l.trim()).find(|l| !l.is_empty()).unwrap_or("");
    let diff_hunk_lines = lines.iter().filter(|l| l.starts_with("@@ ")).count();
    first_non_empty.starts_with("#!")
        || first_non_empty.starts_with("diff --git ")
        || first_non_empty.starts_with("Index: ")
        || first_non_empty.starts_with("--- a/")
        || first_non_empty.starts_with("<?xml")
        || first_non_empty.starts_with("<!DOCTYPE")
        || first_non_empty.starts_with("<!doctype")
        || first_non_empty.starts_with('{')
        || first_non_empty.starts_with('[')
        || diff_hunk_lines >= 2
}

fn analyze_prose_stats(raw: &str) -> ProseStats {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let lines: Vec<&str> = normalized.split('\n').collect();
    let disqualified_header = has_disqualified_code_header(&lines);
    let paragraphs = split_blank_line_paragraphs(&lines);
    let (para_is_diagram, exclude_small_diagrams) = classify_diagram_paragraphs(&paragraphs);

    let mut non_ws_chars = 0usize;
    let mut alpha_chars = 0usize;
    let mut code_sym_chars = 0usize;
    let mut box_draw_chars = 0usize;
    let mut words = 0usize;
    let mut non_empty_lines = 0usize;
    let mut code_like_lines = 0usize;
    let mut tabular_lines = 0usize;
    let mut long_line_chars = 0usize;
    let mut total_line_chars = 0usize;
    let mut sentence_stops = 0usize;
    let mut non_final_widths: Vec<usize> = Vec::new();
    let mut transitions = 0usize;
    let mut mid_sentence_wraps = 0usize;

    for (para, &is_diag) in paragraphs.iter().zip(&para_is_diagram) {
        if is_diag && exclude_small_diagrams {
            continue;
        }
        let mut prose_lines_in_para: Vec<&str> = Vec::with_capacity(para.len());
        for (idx, &trimmed) in para.iter().enumerate() {
            let is_divider_or_underline = is_plaintext_hr(trimmed)
                && (para.len() == 1
                    || (idx == 1 && setext_underline_heading_tag(para[0], trimmed).is_some()));
            if is_divider_or_underline {
                continue;
            }
            non_empty_lines += 1;
            count_line_char_metrics(
                trimmed,
                &mut non_ws_chars,
                &mut alpha_chars,
                &mut code_sym_chars,
                &mut box_draw_chars,
                &mut words,
            );
            if is_code_like_line(trimmed) {
                code_like_lines += 1;
            }
            if is_tabular_line(trimmed) {
                tabular_lines += 1;
            }
            sentence_stops += count_sentence_stops(trimmed);
            let char_count = trimmed.chars().count();
            total_line_chars += char_count;
            if display_width(trimmed) >= 85 {
                long_line_chars += char_count;
            }
            prose_lines_in_para.push(trimmed);
        }
        flush_para_metrics(
            &mut prose_lines_in_para,
            &mut non_final_widths,
            &mut transitions,
            &mut mid_sentence_wraps,
        );
    }

    let median_non_final_width = if non_final_widths.is_empty() {
        0
    } else {
        let mid = non_final_widths.len() / 2;
        let (_, median, _) = non_final_widths.select_nth_unstable(mid);
        *median
    };

    ProseStats {
        non_ws_chars,
        words,
        alpha_chars,
        code_sym_chars,
        box_draw_chars,
        non_empty_lines,
        code_like_lines,
        tabular_lines,
        sentence_stops,
        long_line_chars,
        total_line_chars,
        transitions,
        mid_sentence_wraps,
        median_non_final_width,
        disqualified_header,
    }
}

fn count_line_char_metrics(
    trimmed: &str,
    non_ws_chars: &mut usize,
    alpha_chars: &mut usize,
    code_sym_chars: &mut usize,
    box_draw_chars: &mut usize,
    words: &mut usize,
) {
    let mut in_word = false;
    for ch in trimmed.chars() {
        if ch.is_whitespace() {
            in_word = false;
            continue;
        }
        *non_ws_chars += 1;
        if ch.is_alphabetic() {
            *alpha_chars += 1;
        } else if is_box_drawing_char(ch) {
            *box_draw_chars += 1;
        } else if is_code_symbol(ch) {
            *code_sym_chars += 1;
        }
        if ch.is_alphanumeric() {
            if !in_word {
                *words += 1;
                in_word = true;
            }
        } else {
            in_word = false;
        }
    }
}

fn flush_para_metrics(
    cur_para: &mut Vec<&str>,
    non_final_widths: &mut Vec<usize>,
    transitions: &mut usize,
    mid_sentence_wraps: &mut usize,
) {
    if cur_para.len() >= 2 {
        for pair in cur_para.windows(2) {
            let a = pair[0];
            let b = pair[1];
            non_final_widths.push(display_width(a));
            *transitions += 1;
            let a_ends_sentence = a
                .chars()
                .last()
                .is_some_and(|c| matches!(c, '.' | '!' | '?' | ':' | '。' | '！' | '？'));
            let b_first_alnum = b.chars().find(|c| c.is_alphanumeric());
            let b_continues = b_first_alnum.is_some_and(|c| !c.is_uppercase());
            if !a_ends_sentence && b_continues {
                *mid_sentence_wraps += 1;
            }
        }
    }
    cur_para.clear();
}

const fn is_box_drawing_char(ch: char) -> bool {
    matches!(ch, '\u{2500}'..='\u{257F}')
}

const fn is_code_symbol(ch: char) -> bool {
    matches!(
        ch,
        '{' | '}'
            | '['
            | ']'
            | '<'
            | '>'
            | '='
            | '\\'
            | '|'
            | '~'
            | '^'
            | '@'
            | '#'
            | '$'
            | '%'
            | '*'
            | '+'
            | '_'
            | '/'
    )
}

fn is_code_like_line(trimmed: &str) -> bool {
    if trimmed.ends_with(['{', '}', ';', '\\']) {
        return true;
    }
    if CODE_LINE_PREFIXES.iter().any(|p| trimmed.starts_with(p)) {
        return true;
    }
    if trimmed.starts_with("# ")
        || trimmed.starts_with("$ ")
        || trimmed.starts_with("[INFO]")
        || trimmed.starts_with("[WARN]")
        || trimmed.starts_with("[ERROR]")
        || trimmed.starts_with("[DEBUG]")
    {
        return true;
    }
    if trimmed.starts_with("from ") && trimmed.contains(" import ") {
        return true;
    }
    if trimmed.ends_with(':')
        && (trimmed.starts_with("if ")
            || trimmed.starts_with("elif ")
            || trimmed.starts_with("for ")
            || trimmed.starts_with("while ")
            || trimmed.starts_with("with ")
            || trimmed.starts_with("except ")
            || matches!(trimmed, "else:" | "try:" | "finally:"))
    {
        return true;
    }
    if CODE_OPERATORS.iter().any(|op| trimmed.contains(op)) {
        return true;
    }
    if contains_code_slash_comment(trimmed) {
        return true;
    }
    starts_with_iso_timestamp(trimmed)
}

const fn contains_code_slash_comment(line: &str) -> bool {
    let bytes = line.as_bytes();
    let mut i = 0usize;
    while i + 1 < bytes.len() {
        if bytes[i] == b'/' && bytes[i + 1] == b'/' {
            let preceded_by_colon = i > 0 && bytes[i - 1] == b':';
            if !preceded_by_colon {
                return true;
            }
        }
        i += 1;
    }
    false
}

fn starts_with_iso_timestamp(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() >= 16
        && b[0..4].iter().all(u8::is_ascii_digit)
        && b[4] == b'-'
        && b[5..7].iter().all(u8::is_ascii_digit)
        && b[7] == b'-'
        && b[8..10].iter().all(u8::is_ascii_digit)
        && matches!(b[10], b'T' | b' ')
        && b[11..13].iter().all(u8::is_ascii_digit)
        && b[13] == b':'
}

fn is_tabular_line(trimmed: &str) -> bool {
    if trimmed.contains('\t') {
        return true;
    }
    let mut wide_space_runs = 0usize;
    let mut space_run = 0usize;
    for ch in trimmed.chars() {
        if ch == ' ' {
            space_run += 1;
            if space_run == 3 {
                wide_space_runs += 1;
                if wide_space_runs >= 2 {
                    return true;
                }
            }
        } else {
            space_run = 0;
        }
    }
    false
}

fn count_sentence_stops(trimmed: &str) -> usize {
    let chars: Vec<char> = trimmed.chars().collect();
    let mut count = 0usize;
    for (idx, &ch) in chars.iter().enumerate() {
        if matches!(ch, '。' | '！' | '？') {
            count += 1;
            continue;
        }
        if matches!(ch, '.' | '!' | '?') {
            let mut next = idx + 1;
            while next < chars.len()
                && matches!(chars[next], '"' | '\'' | '”' | '’' | '»' | ')' | ']')
            {
                next += 1;
            }
            if next >= chars.len() || chars[next].is_whitespace() {
                count += 1;
            }
        }
    }
    count
}

fn display_width(s: &str) -> usize {
    s.chars().map(char_display_width).sum()
}

const fn char_display_width(ch: char) -> usize {
    let cp = ch as u32;
    if matches!(
        cp,
        0x1100..=0x115F
            | 0x2E80..=0xA4CF
            | 0xAC00..=0xD7A3
            | 0xF900..=0xFAFF
            | 0xFE10..=0xFE19
            | 0xFE30..=0xFE6F
            | 0xFF00..=0xFF60
            | 0xFFE0..=0xFFE6
            | 0x20000..=0x2FFFD
            | 0x30000..=0x3FFFD
    ) {
        2
    } else {
        1
    }
}

// ============================================================================
// DOM-Preserving Reflow Engine
// ============================================================================

#[derive(Clone)]
struct ActiveInlineWrapper {
    id: usize,
    tag: String,
    attrs: Vec<(String, String)>,
}

enum LinePiece {
    Text(String),
    Node(DomNode),
}

struct InlineSegment {
    wrappers: Vec<ActiveInlineWrapper>,
    piece: LinePiece,
}

#[derive(Default)]
struct PreLine {
    raw_text: String,
    segments: Vec<InlineSegment>,
    has_markup: bool,
    has_media: bool,
}

impl PreLine {
    fn is_blank(&self) -> bool {
        !self.has_media && self.raw_text.trim().is_empty()
    }

    fn leading_indent(&self) -> usize {
        let mut cols = 0usize;
        for ch in self.raw_text.chars() {
            match ch {
                ' ' => cols += 1,
                '\t' => cols += 4,
                _ => break,
            }
        }
        cols
    }
}

enum PreItem {
    Block(DomNode),
    Line(PreLine),
}

struct PreFlattener {
    items: Vec<PreItem>,
    cur_line: PreLine,
    has_cur_line: bool,
    wrapper_stack: Vec<ActiveInlineWrapper>,
    next_wrapper_id: usize,
}

impl PreFlattener {
    fn new() -> Self {
        Self {
            items: Vec::new(),
            cur_line: PreLine::default(),
            has_cur_line: false,
            wrapper_stack: Vec::new(),
            next_wrapper_id: 1,
        }
    }

    fn finish_line(&mut self) {
        if self.has_cur_line {
            let line = std::mem::take(&mut self.cur_line);
            self.items.push(PreItem::Line(line));
            self.has_cur_line = false;
        }
    }

    fn push_text_str(&mut self, text: &str) {
        let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
        for (idx, part) in normalized.split('\n').enumerate() {
            if idx > 0 {
                self.finish_line();
                self.has_cur_line = true;
            }
            if !part.is_empty() {
                self.has_cur_line = true;
                self.cur_line.raw_text.push_str(part);
                if !self.wrapper_stack.is_empty() {
                    self.cur_line.has_markup = true;
                }
                self.cur_line.segments.push(InlineSegment {
                    wrappers: self.wrapper_stack.clone(),
                    piece: LinePiece::Text(part.to_owned()),
                });
            }
        }
    }

    fn push_nodes(&mut self, nodes: Vec<DomNode>) {
        for node in nodes {
            self.push_node(node);
        }
    }

    fn push_node(&mut self, node: DomNode) {
        match node {
            DomNode::Text(t) => self.push_text_str(&t),
            DomNode::TrustedRawHtml(raw) => {
                self.has_cur_line = true;
                self.cur_line.has_markup = true;
                self.cur_line.has_media = true;
                self.cur_line.segments.push(InlineSegment {
                    wrappers: self.wrapper_stack.clone(),
                    piece: LinePiece::Node(DomNode::TrustedRawHtml(raw)),
                });
            }
            DomNode::Element(el) => self.push_element(el),
        }
    }

    fn push_element(&mut self, mut el: DomElement) {
        let tag = el.tag.as_str();
        if tag == "br" {
            self.has_cur_line = true;
            self.finish_line();
            self.has_cur_line = true;
            return;
        }
        if is_block_tag(tag) {
            self.finish_line();
            match tag {
                "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
                    normalize_inline_dom_whitespace(&mut el.children);
                    trim_edge_dom_whitespace(&mut el.children);
                    if !el.children.is_empty() {
                        self.items.push(PreItem::Block(DomNode::Element(el)));
                    }
                }
                "div" | "section" | "article" | "main" | "center" | "p" => {
                    let inner = reflow_nodes_to_blocks(el.children);
                    for blk in inner {
                        self.items.push(PreItem::Block(blk));
                    }
                }
                "blockquote" => {
                    let inner = reflow_nodes_to_blocks(el.children);
                    if !inner.is_empty() {
                        el.children = inner;
                        self.items.push(PreItem::Block(DomNode::Element(el)));
                    }
                }
                _ => {
                    self.items.push(PreItem::Block(DomNode::Element(el)));
                }
            }
            return;
        }
        if is_void_tag(tag) {
            self.has_cur_line = true;
            self.cur_line.has_markup = true;
            self.cur_line.has_media = true;
            self.cur_line.segments.push(InlineSegment {
                wrappers: self.wrapper_stack.clone(),
                piece: LinePiece::Node(DomNode::Element(el)),
            });
            return;
        }
        if matches!(tag, "font" | "big" | "nobr") || self.wrapper_stack.len() >= MAX_WRAPPER_DEPTH {
            self.push_nodes(el.children);
            return;
        }

        let wrapper_id = self.next_wrapper_id;
        self.next_wrapper_id = self.next_wrapper_id.saturating_add(1);
        self.wrapper_stack.push(ActiveInlineWrapper {
            id: wrapper_id,
            tag: el.tag,
            attrs: el.attrs,
        });
        self.push_nodes(el.children);
        let _ = self.wrapper_stack.pop();
    }

    fn into_items(mut self) -> Vec<PreItem> {
        self.finish_line();
        self.items
    }
}

fn reflow_nodes_to_blocks(nodes: Vec<DomNode>) -> Vec<DomNode> {
    let mut flattener = PreFlattener::new();
    flattener.push_nodes(nodes);
    let items = flattener.into_items();

    let mut blocks = Vec::new();
    let mut emitted_wrapper_ids = HashSet::new();
    let mut pending_lines: Vec<PreLine> = Vec::new();

    for item in items {
        match item {
            PreItem::Block(blk) => {
                flush_line_run(&mut pending_lines, &mut emitted_wrapper_ids, &mut blocks);
                blocks.push(blk);
            }
            PreItem::Line(line) => {
                pending_lines.push(line);
            }
        }
    }
    flush_line_run(&mut pending_lines, &mut emitted_wrapper_ids, &mut blocks);
    blocks
}

fn flush_line_run(
    lines: &mut Vec<PreLine>,
    emitted_wrapper_ids: &mut HashSet<usize>,
    out: &mut Vec<DomNode>,
) {
    if lines.is_empty() {
        return;
    }
    let taken = std::mem::take(lines);
    let mut group: Vec<PreLine> = Vec::new();
    for line in taken {
        if line.is_blank() {
            emit_line_group(&mut group, emitted_wrapper_ids, out);
        } else {
            if let Some(prev) = group.last()
                && should_split_on_first_line_indent(prev, &line)
            {
                emit_line_group(&mut group, emitted_wrapper_ids, out);
            }
            group.push(line);
        }
    }
    emit_line_group(&mut group, emitted_wrapper_ids, out);
}

fn should_split_on_first_line_indent(prev: &PreLine, cur: &PreLine) -> bool {
    let prev_indent = prev.leading_indent();
    let cur_indent = cur.leading_indent();
    if prev_indent != 0 || !(2..=8).contains(&cur_indent) {
        return false;
    }
    let prev_trimmed = prev.raw_text.trim();
    if prev_trimmed.is_empty() {
        return false;
    }
    ends_with_terminal_punctuation(prev_trimmed)
}

fn ends_with_terminal_punctuation(trimmed: &str) -> bool {
    let stripped = trimmed.trim_end_matches(['"', '\'', '”', '’', '»', ')', ']']);
    stripped.chars().last().is_some_and(|c| matches!(c, '.' | '!' | '?' | '…' | '。' | '！' | '？'))
}

fn emit_line_group(
    group: &mut Vec<PreLine>,
    emitted_wrapper_ids: &mut HashSet<usize>,
    out: &mut Vec<DomNode>,
) {
    if group.is_empty() {
        return;
    }
    let mut lines = VecDeque::from(std::mem::take(group));

    // Handle consecutive Setext underlined headings (`Title\n=====` or `Section\n-------`)
    // iteratively in O(N) time and O(1) stack space so untrusted inputs cannot overflow the stack.
    while lines.len() >= 2
        && !lines[1].has_markup
        && let Some(heading_tag) =
            setext_underline_heading_tag(&lines[0].raw_text, &lines[1].raw_text)
    {
        if let Some(title_line) = lines.pop_front() {
            let _underline = lines.pop_front();
            let heading_children = build_paragraph_children(vec![title_line], emitted_wrapper_ids);
            if !heading_children.is_empty() {
                out.push(make_el(heading_tag, Vec::new(), heading_children));
            }
        }
    }

    if lines.is_empty() {
        return;
    }
    let lines: Vec<PreLine> = lines.into();

    if lines.len() == 1 && !lines[0].has_markup && is_plaintext_hr(&lines[0].raw_text) {
        out.push(make_el("hr", Vec::new(), Vec::new()));
        return;
    }

    if lines.len() >= 2
        && lines.iter().all(|l| !l.has_markup && !l.has_media)
        && looks_like_ascii_diagram(&lines)
    {
        let mut raw = String::new();
        for (idx, line) in lines.iter().enumerate() {
            if idx > 0 {
                raw.push('\n');
            }
            raw.push_str(line.raw_text.trim_end());
        }
        out.push(make_el("pre", Vec::new(), vec![DomNode::Text(raw)]));
        return;
    }

    let para_children = build_paragraph_children(lines, emitted_wrapper_ids);
    if !para_children.is_empty() {
        out.push(make_el("p", Vec::new(), para_children));
    }
}

fn setext_underline_heading_tag(title_raw: &str, underline_raw: &str) -> Option<&'static str> {
    let title = title_raw.trim();
    if title.is_empty()
        || display_width(title) > MAX_SETEXT_HEADING_WIDTH
        || title.ends_with([',', ';'])
    {
        return None;
    }
    let u = underline_raw.trim();
    if u.len() < 3 {
        return None;
    }
    if u.bytes().all(|b| b == b'=') {
        Some("h2")
    } else if u.bytes().all(|b| b == b'-') {
        Some("h3")
    } else {
        None
    }
}

fn is_plaintext_hr(raw: &str) -> bool {
    let trimmed = raw.trim();
    let mut non_space_char: Option<char> = None;
    let mut count = 0usize;
    for ch in trimmed.chars() {
        if ch == ' ' || ch == '\t' {
            continue;
        }
        if !matches!(ch, '-' | '=' | '*' | '_' | '~') {
            return false;
        }
        if let Some(prev) = non_space_char {
            if prev != ch {
                return false;
            }
        } else {
            non_space_char = Some(ch);
        }
        count += 1;
    }
    count >= 3
}

fn looks_like_ascii_diagram(lines: &[PreLine]) -> bool {
    let trimmed_lines: Vec<&str> = lines.iter().map(|l| l.raw_text.trim()).collect();
    looks_like_ascii_diagram_strs(&trimmed_lines)
}

fn looks_like_ascii_diagram_strs(trimmed_lines: &[&str]) -> bool {
    let mut total_non_ws = 0usize;
    let mut alpha_chars = 0usize;
    let mut diagram_chars = 0usize;
    let mut has_connector = false;

    for &trimmed in trimmed_lines {
        if trimmed.contains("+--")
            || trimmed.contains("--+")
            || trimmed.contains("|--")
            || trimmed.contains("--|")
            || trimmed.contains("-->")
            || trimmed.contains("<--")
            || trimmed.contains("==>")
            || trimmed.contains("<==")
        {
            has_connector = true;
        }
        for ch in trimmed.chars() {
            if ch.is_whitespace() {
                continue;
            }
            total_non_ws += 1;
            if ch.is_alphabetic() {
                alpha_chars += 1;
            } else if is_box_drawing_char(ch)
                || matches!(ch, '+' | '-' | '|' | '/' | '\\' | '_' | '=' | '^' | '<' | '>')
            {
                diagram_chars += 1;
                if is_box_drawing_char(ch) {
                    has_connector = true;
                }
            }
        }
    }
    total_non_ws >= 12
        && has_connector
        && alpha_chars.saturating_mul(100) < total_non_ws.saturating_mul(50)
        && diagram_chars.saturating_mul(100) >= total_non_ws.saturating_mul(25)
}

struct OpenWrapperFrame {
    id: usize,
    tag: String,
    attrs: Vec<(String, String)>,
    children: Vec<DomNode>,
}

fn build_paragraph_children(
    lines: Vec<PreLine>,
    emitted_wrapper_ids: &mut HashSet<usize>,
) -> Vec<DomNode> {
    let mut merged: Vec<InlineSegment> = Vec::new();
    for (line_idx, line) in lines.into_iter().enumerate() {
        if line_idx > 0
            && let Some(first_seg) = line.segments.first()
            && let Some(prev_seg) = merged.last()
        {
            let common_len = prev_seg
                .wrappers
                .iter()
                .zip(&first_seg.wrappers)
                .take_while(|(a, b)| a.id == b.id)
                .count();
            merged.push(InlineSegment {
                wrappers: prev_seg.wrappers[..common_len].to_vec(),
                piece: LinePiece::Text(" ".to_owned()),
            });
        }
        merged.extend(line.segments);
    }

    let mut root_children: Vec<DomNode> = Vec::new();
    let mut open_stack: Vec<OpenWrapperFrame> = Vec::new();
    let mut has_emitted_content = false;
    let mut last_was_space = false;

    for seg in merged {
        match seg.piece {
            LinePiece::Text(raw_text) => {
                let mut collapsed = String::with_capacity(raw_text.len());
                for ch in raw_text.chars() {
                    if ch.is_whitespace() {
                        if has_emitted_content && !last_was_space {
                            collapsed.push(' ');
                            last_was_space = true;
                        }
                    } else {
                        collapsed.push(ch);
                        has_emitted_content = true;
                        last_was_space = false;
                    }
                }
                if collapsed.is_empty() {
                    continue;
                }
                sync_open_wrappers(
                    &mut open_stack,
                    &seg.wrappers,
                    emitted_wrapper_ids,
                    &mut root_children,
                );
                let target =
                    open_stack.last_mut().map_or(&mut root_children, |frame| &mut frame.children);
                push_coalesced_text(target, collapsed);
            }
            LinePiece::Node(node) => {
                sync_open_wrappers(
                    &mut open_stack,
                    &seg.wrappers,
                    emitted_wrapper_ids,
                    &mut root_children,
                );
                let target =
                    open_stack.last_mut().map_or(&mut root_children, |frame| &mut frame.children);
                target.push(node);
                has_emitted_content = true;
                last_was_space = false;
            }
        }
    }

    close_wrappers_down_to(&mut open_stack, 0, &mut root_children);
    trim_trailing_dom_whitespace(&mut root_children);
    root_children
}

fn sync_open_wrappers(
    open_stack: &mut Vec<OpenWrapperFrame>,
    desired: &[ActiveInlineWrapper],
    emitted_wrapper_ids: &mut HashSet<usize>,
    root_children: &mut Vec<DomNode>,
) {
    let common =
        open_stack.iter().zip(desired).take_while(|(open, want)| open.id == want.id).count();
    close_wrappers_down_to(open_stack, common, root_children);
    for want in &desired[common..] {
        let first_use = emitted_wrapper_ids.insert(want.id);
        let attrs = if first_use {
            want.attrs.clone()
        } else {
            want.attrs.iter().filter(|(k, _)| !k.eq_ignore_ascii_case("id")).cloned().collect()
        };
        open_stack.push(OpenWrapperFrame {
            id: want.id,
            tag: want.tag.clone(),
            attrs,
            children: Vec::new(),
        });
    }
}

fn close_wrappers_down_to(
    open_stack: &mut Vec<OpenWrapperFrame>,
    target_len: usize,
    root_children: &mut Vec<DomNode>,
) {
    while open_stack.len() > target_len {
        let Some(frame) = open_stack.pop() else {
            break;
        };
        if frame.children.is_empty() {
            continue;
        }
        let el = make_el(&frame.tag, frame.attrs, frame.children);
        let parent =
            open_stack.last_mut().map_or(&mut *root_children, |parent| &mut parent.children);
        parent.push(el);
    }
}

fn push_coalesced_text(target: &mut Vec<DomNode>, text: String) {
    if let Some(DomNode::Text(prev)) = target.last_mut() {
        prev.push_str(&text);
    } else {
        target.push(DomNode::Text(text));
    }
}

fn normalize_inline_dom_whitespace(nodes: &mut [DomNode]) {
    for node in nodes {
        match node {
            DomNode::Text(t) => *t = collapse_inline_ws(t),
            DomNode::Element(el) => normalize_inline_dom_whitespace(&mut el.children),
            DomNode::TrustedRawHtml(_) => {}
        }
    }
}

fn collapse_inline_ws(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_ws = false;
    for ch in raw.chars() {
        if ch.is_whitespace() {
            if !prev_ws {
                out.push(' ');
                prev_ws = true;
            }
        } else {
            out.push(ch);
            prev_ws = false;
        }
    }
    out
}

fn trim_edge_dom_whitespace(nodes: &mut Vec<DomNode>) {
    trim_leading_dom_whitespace(nodes);
    trim_trailing_dom_whitespace(nodes);
}

fn trim_leading_dom_whitespace(nodes: &mut Vec<DomNode>) {
    while let Some(first) = nodes.first_mut() {
        match first {
            DomNode::Text(t) => {
                let trimmed = t.trim_start();
                if trimmed.is_empty() {
                    nodes.remove(0);
                    continue;
                }
                if trimmed.len() != t.len() {
                    *t = trimmed.to_owned();
                }
                break;
            }
            DomNode::Element(el) if !is_void_tag(&el.tag) => {
                trim_leading_dom_whitespace(&mut el.children);
                if el.children.is_empty() {
                    nodes.remove(0);
                    continue;
                }
                break;
            }
            DomNode::Element(_) | DomNode::TrustedRawHtml(_) => break,
        }
    }
}

fn trim_trailing_dom_whitespace(nodes: &mut Vec<DomNode>) {
    while let Some(last) = nodes.last_mut() {
        match last {
            DomNode::Text(t) => {
                let trimmed = t.trim_end();
                if trimmed.is_empty() {
                    let _ = nodes.pop();
                    continue;
                }
                if trimmed.len() != t.len() {
                    *t = trimmed.to_owned();
                }
                break;
            }
            DomNode::Element(el) if !is_void_tag(&el.tag) => {
                trim_trailing_dom_whitespace(&mut el.children);
                if el.children.is_empty() {
                    let _ = nodes.pop();
                    continue;
                }
                break;
            }
            DomNode::Element(_) | DomNode::TrustedRawHtml(_) => break,
        }
    }
}

fn make_el(tag: &str, attrs: Vec<(String, String)>, children: Vec<DomNode>) -> DomNode {
    DomNode::Element(DomElement { tag: tag.to_owned(), attrs, children })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use url::Url;

    use crate::html::{
        HtmlSanitizer,
        reader::{ArticleBlock, parse_html_article_document, sanitize_and_harden_reader_html},
    };

    const SINGSTAR_STYLE_HTML: &str = r#"<HTML><HEAD><meta name=viewport content="width=device-width, initial-scale=1">
	<title>Eliezer S. Yudkowsky : STARING INTO THE SINGULARITY</title>
</head>
<body><pre><tt>
<h2>STARING INTO THE SINGULARITY</h2>

<b>From The Low Beyond. &copy;1996, &copy;1999 by Eliezer S. Yudkowsky </b>


<i><b>The short version:</b>

If computing  power doubles  every two  years, what  happens when  computers are
doing the research?

Computing power doubles every two years.

Two years after  computers reach human  equivalence, their power  doubles again.
One year later, their speed doubles again.

It's expected in 2035. (Oops, make that 2025.) </i>


<h3>The End of History</h3>

It began four billion years ago in a  pool of muck, when a molecule made a  copy
of itself and so became the ultimate ancestor of all earthly life.

It  began two  and a  half million  years ago,  when the  first human  awoke to
consciousness.

   Fifty thousand years ago with the rise of the Cro-Magnons.

Vernor Vinge saw it first. At some  point in the near future, someone will  come
up with a method of increasing  the maximum intelligence on the planet  - either
coding  a  true  Artificial Intelligence  or  enhancing  human intelligence.  An
enhanced human would be better at thinking up ways of enhancing humans; he would
have an "increased capacity for invention".

<h3>Smarter Than We Are</h3>

  <i> "The toughest challenge for a writer is a character brighter than the author.
   It's not impossible. Puzzles the writer needs months to solve, or to  design,
   the character may solve in moments." - Larry Niven

   "Of course, I never wrote the  'important' story, the sequel about the  first
   amplified human." - Vernor Vinge</i>
<script defer src="https://static.cloudflareinsights.com/beacon.min.js"></script></BODY></html>"#;

    #[test]
    fn reflows_pre_tt_prose_archive_html_across_extraction_web_and_android_ast() {
        let base = Url::parse(
            "https://textfiles.meulie.net/russian/cyberlib.narod.ru/lib/critica/sing/singstar.html",
        )
        .unwrap();
        let snap = HtmlSanitizer::extract_snapshot_with_base(SINGSTAR_STYLE_HTML, Some(&base));

        assert_eq!(
            snap.title.as_deref(),
            Some("Eliezer S. Yudkowsky : STARING INTO THE SINGULARITY")
        );
        assert!(!snap.content_html.contains("<pre"), "giant pre survived: {}", snap.content_html);
        assert!(!snap.content_html.contains("<tt"), "tt wrapper survived: {}", snap.content_html);
        assert!(!snap.content_html.contains("<script"), "script survived: {}", snap.content_html);
        assert!(snap.content_html.contains("<h2>STARING INTO THE SINGULARITY</h2>"));
        assert!(snap.content_html.contains("<h3>The End of History</h3>"));
        assert!(snap.content_html.contains("<h3>Smarter Than We Are</h3>"));
        assert!(
            snap.content_html.contains(
                "<p><b>From The Low Beyond. ©1996, ©1999 by Eliezer S. Yudkowsky</b></p>"
            )
        );
        // Multi-paragraph `<i>` splits cleanly into separate italic `<p>` paragraphs with
        // full-justification double-spaces collapsed and hard wraps joined.
        assert!(snap.content_html.contains("<p><i><b>The short version:</b></i></p>"));
        assert!(snap.content_html.contains(
            "<p><i>If computing power doubles every two years, what happens when computers are doing the research?</i></p>"
        ));
        assert!(snap.content_html.contains(
            "<p><i>Two years after computers reach human equivalence, their power doubles again. One year later, their speed doubles again.</i></p>"
        ));
        assert!(snap.content_html.contains(
            "<p>It began four billion years ago in a pool of muck, when a molecule made a copy of itself and so became the ultimate ancestor of all earthly life.</p>"
        ));
        assert!(snap.content_html.contains(
            "<p><i>\"The toughest challenge for a writer is a character brighter than the author. It's not impossible. Puzzles the writer needs months to solve, or to design, the character may solve in moments.\" - Larry Niven</i></p>"
        ));
        assert!(snap.content_html.contains(
            "<p><i>\"Of course, I never wrote the 'important' story, the sequel about the first amplified human.\" - Vernor Vinge</i></p>"
        ));

        // Web reader hardening on the extracted HTML is idempotent and demotes headings for TOC.
        let hardened =
            sanitize_and_harden_reader_html(&snap.content_html, Some(&base), snap.title.as_deref());
        assert!(!hardened.contains("<pre"), "got: {hardened}");
        assert!(hardened.contains("<h3>STARING INTO THE SINGULARITY</h3>"), "got: {hardened}");
        assert!(hardened.contains("<h4>The End of History</h4>"), "got: {hardened}");
        assert_eq!(
            sanitize_and_harden_reader_html(&hardened, Some(&base), snap.title.as_deref()),
            hardened
        );

        // Already-saved legacy DB `content_html` (still wrapped in `<pre>...</pre>`) reflows on
        // the fly for both Web reader hardening and Android Compose AST parsing.
        let legacy_saved_pre = format!(
            "<pre>{}</pre>",
            SINGSTAR_STYLE_HTML.split("<tt>").nth(1).unwrap().split("<script").next().unwrap()
        );
        let web_legacy =
            sanitize_and_harden_reader_html(&legacy_saved_pre, Some(&base), snap.title.as_deref());
        assert!(
            !web_legacy.contains("<pre"),
            "legacy saved pre survived web hardening: {web_legacy}"
        );
        assert!(web_legacy.contains("<h4>The End of History</h4>"));
        assert!(web_legacy.contains("<p>It began four billion years ago"));

        let android_doc = parse_html_article_document(
            &legacy_saved_pre,
            Some(base.as_str()),
            snap.title.as_deref(),
        );
        assert!(
            !android_doc.blocks.iter().any(|b| matches!(b, ArticleBlock::CodeBlock { .. })),
            "legacy saved pre produced CodeBlock on Android: {:?}",
            android_doc.blocks
        );
        assert_eq!(
            android_doc.outline_headings,
            vec!["STARING INTO THE SINGULARITY", "The End of History", "Smarter Than We Are",]
        );
        assert!(
            android_doc.blocks.iter().any(|b| matches!(
                b,
                ArticleBlock::Paragraph { html }
                    if html.contains("It began four billion years ago in a pool of muck")
            )),
            "reflowed paragraph missing in Android AST: {:?}",
            android_doc.blocks
        );
    }

    #[test]
    fn reflows_plain_pre_hard_wrapped_cyrillic_soft_wrapped_and_embedded_ascii_diagrams() {
        // 1. Hard-wrapped Russian (Cyrillic) essay inside plain `<body><pre>...</pre></body>`.
        let russian_html = r"<html><head><title>Сингулярность</title></head><body><pre>
Технологическая сингулярность — гипотетический момент в будущем, по прошествии
которого технический прогресс станет настолько быстрым и сложным, что окажется
недоступным для понимания современному человеку.

Впервые эту идею подробно сформулировал математик и писатель-фантаст Вернор
Виндж в своём знаменитом эссе 1993 года. Он утверждал, что создание машин,
превосходящих человека по интеллекту, неизбежно приведёт к лавинообразному
ускорению технологических изменений во всех областях науки и техники.

* * *

---
</pre></body></html>";
        let ru_snap = HtmlSanitizer::extract_snapshot_with_base(russian_html, None);
        assert!(!ru_snap.content_html.contains("<pre"), "got: {}", ru_snap.content_html);
        assert!(ru_snap.content_html.contains("<p>Технологическая сингулярность — гипотетический момент в будущем, по прошествии которого технический прогресс"));
        assert!(ru_snap.content_html.contains("<hr>"));

        // 2. Soft-wrapped (long single-line paragraphs) + Setext heading + embedded ASCII diagram.
        let mixed_pre = r"<html><body><pre>
Notes on Distributed Consensus
==============================

In the early years of the web, many long essays and archived Usenet articles were published as plain text files or wrapped in a single HTML pre element. Because browsers preserve literal line breaks inside pre elements, readers on narrow phone screens or wide desktop monitors are forced to scroll horizontally or squint at tiny monospace text.

   +---------------+       HTTP/2       +---------------+
   |  Web Browser  | -----------------> |  Roche Server |
   +---------------+                    +---------------+

When the text is genuinely natural-language prose rather than source code or an ASCII diagram, reflowing those paragraphs into standard semantic paragraphs makes the document dramatically more readable across both desktop and mobile viewports.
</pre></body></html>";
        let mixed_snap = HtmlSanitizer::extract_snapshot_with_base(mixed_pre, None);
        assert!(mixed_snap.content_html.contains("<h2>Notes on Distributed Consensus</h2>"));
        assert!(mixed_snap.content_html.contains("<p>In the early years of the web,"));
        assert!(mixed_snap.content_html.contains("<p>When the text is genuinely natural-language"));
        assert!(
            mixed_snap.content_html.contains("<pre>")
                && mixed_snap.content_html.contains("Web Browser"),
            "embedded ASCII diagram should stay inside <pre>: {}",
            mixed_snap.content_html
        );
    }

    #[test]
    fn reflows_raw_plain_text_documents_and_preserves_angle_brackets() {
        let raw_txt = "\
Staring Into the Singularity
============================

It began four billion years ago in a pool of muck, when a molecule made a copy
of itself and so became the ultimate ancestor of all earthly life.

Notice that generic types like Vec<T> and addresses like <alice@example.org> or
inequalities x < y must survive plain-text extraction without being stripped as
unknown HTML tags.

----------

Second section prose continues smoothly across hard-wrapped lines at eighty
columns so readers can comfortably read on phones and desktops alike.
";
        let snap = HtmlSanitizer::extract_snapshot_with_base(raw_txt, None);
        assert_eq!(snap.title.as_deref(), Some("Staring Into the Singularity"));
        assert!(snap.content_html.contains("<h2>Staring Into the Singularity</h2>"));
        assert!(snap.content_html.contains("<p>It began four billion years ago"));
        assert!(snap.content_html.contains("Vec&lt;T&gt;"));
        assert!(snap.content_html.contains("&lt;alice@example.org&gt;"));
        assert!(snap.content_html.contains("x &lt; y"));
        assert!(snap.content_html.contains("<hr>"));
        assert!(!snap.content_html.contains("<pre"));

        // Already-stored raw plain-text fragment also reflows cleanly on Web and Android.
        let hardened = sanitize_and_harden_reader_html(raw_txt, None, None);
        assert!(hardened.contains("<p>It began four billion years ago"));
        assert!(hardened.contains("Vec&lt;T&gt;"));
        let android_doc = parse_html_article_document(raw_txt, None, None);
        assert!(android_doc.blocks.iter().any(|b| matches!(b, ArticleBlock::Heading { .. })));
        assert!(android_doc.blocks.iter().any(|b| matches!(b, ArticleBlock::HorizontalRule)));
    }

    #[test]
    fn preserves_code_blocks_poetry_and_tables_in_pre() {
        // 1. Rust source code page wrapped in `<pre>` MUST stay `<pre>`.
        let rust_page = r"<html><body><pre>
use std::collections::HashMap;

/// Computes the frequency of every word in the given input text and returns
/// a map from lowercase word to count.
pub fn count_words(input: &str) -> HashMap<String, usize> {
    let mut counts = HashMap::new();
    for token in input.split_whitespace() {
        let key = token.to_lowercase();
        *counts.entry(key).or_insert(0) += 1;
    }
    counts
}
</pre></body></html>";
        let rust_snap = HtmlSanitizer::extract_snapshot_with_base(rust_page, None);
        assert!(
            rust_snap.content_html.contains("<pre>"),
            "Rust code was reflowed: {}",
            rust_snap.content_html
        );

        // 2. Python script with long docstring wrapped in `<pre>` MUST stay `<pre>`.
        let python_page = r##"<html><body><pre>
#!/usr/bin/env python3
def parse_records(lines):
    """Parse whitespace-delimited records from an iterator of lines."""
    results = []
    for line in lines:
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(",")
        results.append((parts[0], int(parts[1])))
    return results
</pre></body></html>"##;
        let py_snap = HtmlSanitizer::extract_snapshot_with_base(python_page, None);
        assert!(
            py_snap.content_html.contains("<pre>"),
            "Python code was reflowed: {}",
            py_snap.content_html
        );

        // 3. Poem in `<pre>` MUST preserve line breaks inside `<pre>`.
        let poem_page = r"<html><body><pre>
Two roads diverged in a yellow wood,
And sorry I could not travel both
And be one traveler, long I stood
And looked down one as far as I could
To where it bent in the undergrowth;

Then took the other, as just as fair,
And having perhaps the better claim,
Because it was grassy and wanted wear;
Though as for that the passing there
Had worn them really about the same,

And both that morning equally lay
In leaves no step had trodden black.
Oh, I kept the first for another day!
Yet knowing how way leads on to way,
I doubted if I should ever come back.
</pre></body></html>";
        let poem_snap = HtmlSanitizer::extract_snapshot_with_base(poem_page, None);
        assert!(
            poem_snap.content_html.contains("<pre>"),
            "Poem was reflowed: {}",
            poem_snap.content_html
        );

        // 4. Columnar table in `<pre>` MUST stay `<pre>`.
        let table_page = r"<html><body><pre>
Name                 Country          Population     Area (km2)
Tokyo                Japan            37,400,068     2,194
Delhi                India            28,514,000     1,484
Shanghai             China            25,582,000     6,341
Sao Paulo            Brazil           21,650,000     1,521
Mexico City          Mexico           21,581,000     1,485
Cairo                Egypt            20,076,000     3,085
Mumbai               India            19,980,000     603
</pre></body></html>";
        let table_snap = HtmlSanitizer::extract_snapshot_with_base(table_page, None);
        assert!(
            table_snap.content_html.contains("<pre>"),
            "Table was reflowed: {}",
            table_snap.content_html
        );
    }

    #[test]
    fn preserves_hinted_embedded_ascii_art_and_raw_plain_code() {
        // 5. `<pre class="language-text">` / syntax-highlighted block MUST stay `<pre>`.
        let hinted_page = r#"<html><body><pre class="language-markdown">
This block has an explicit language class so even though it contains full
sentences wrapped neatly at seventy-five characters across multiple lines,
the author intentionally formatted it as a literal code example.

Keeping explicit language-hinted blocks intact guarantees syntax highlighting
and literal formatting are never disrupted.
</pre></body></html>"#;
        let hinted_snap = HtmlSanitizer::extract_snapshot_with_base(hinted_page, None);
        assert!(
            hinted_snap.content_html.contains("<pre>"),
            "Language-hinted pre was reflowed: {}",
            hinted_snap.content_html
        );

        // 6. Prose `<pre>` embedded inside a normal article with substantial `<p>` prose MUST stay `<pre>`.
        let embedded_pre_article = format!(
            "<html><body><article><p>{}</p><pre>{}</pre><p>{}</p></article></body></html>",
            "This is a normal HTML blog post discussing historical archive formats and typography. ".repeat(15),
            "Dear colleague, this quoted plain-text excerpt sits inside a normal blog post\n\
             wrapped at seventy-five characters to show the exact original formatting of the\n\
             archived message.\n\n\
             Because the surrounding article already has abundant semantic paragraphs, this\n\
             embedded pre block should remain preformatted as intended by the author.",
            "Returning to the main HTML article prose with further commentary and references. ".repeat(15),
        );
        let embedded_snap = HtmlSanitizer::extract_snapshot_with_base(&embedded_pre_article, None);
        assert!(
            embedded_snap.content_html.contains("<pre>"),
            "Non-dominant embedded pre in normal article was reflowed: {}",
            embedded_snap.content_html
        );

        // 7. Pure ASCII art page wrapped in `<pre>` MUST stay `<pre>`.
        let ascii_art_page = r"<html><body><pre>
   +---------------+       HTTP/2       +---------------+
   |               | -----------------> |               |
   |  Web Browser  |                    |  Roche Server |
   |               | <----------------- |               |
   +---------------+     JSON / HTML    +---------------+
                                               |
                                               v
                                        +-------------+
                                        |   SQLite    |
                                        +-------------+
</pre></body></html>";
        let art_snap = HtmlSanitizer::extract_snapshot_with_base(ascii_art_page, None);
        assert!(
            art_snap.content_html.contains("<pre>"),
            "ASCII art was reflowed: {}",
            art_snap.content_html
        );

        // 8. `<div class="highlight"><pre>` with prose MUST stay `<pre>`.
        let highlight_wrapper = r#"<html><body><div class="highlight"><pre>
Even though this text is wrapped at seventy-five characters with multiple
normal sentences and paragraphs, its parent container carries a syntax
highlighter class indicating literal preformatted display.

Therefore the pre block must remain untouched inside the highlight wrapper.
</pre></div></body></html>"#;
        let hl_snap = HtmlSanitizer::extract_snapshot_with_base(highlight_wrapper, None);
        assert!(
            hl_snap.content_html.contains("<pre>"),
            "Highlighted wrapper pre was reflowed: {}",
            hl_snap.content_html
        );

        // 9. Raw `text/plain` source code (no HTML tags) stays preformatted inside `<pre>` with
        //    angle brackets safely escaped.
        let raw_rust_txt = "\
use std::collections::HashMap;

pub fn collect_items<T>(items: Vec<T>) -> usize {
    let mut total = 0;
    for _item in items {
        total += 1;
    }
    total
}
";
        let raw_code_snap = HtmlSanitizer::extract_snapshot_with_base(raw_rust_txt, None);
        assert!(
            raw_code_snap.content_html.contains("<pre>")
                && raw_code_snap.content_html.contains("Vec&lt;T&gt;"),
            "Raw plain-text code should stay in <pre> with escaped generics: {}",
            raw_code_snap.content_html
        );
    }

    #[test]
    fn handles_first_line_indent_paragraphs_inline_links_and_paginated_pres() {
        // 1. Classic first-line-indented plaintext prose without blank lines between paragraphs.
        let indented_prose = r"<html><body><pre>
   It began four billion years ago in a pool of muck, when a molecule made a
copy of itself and became the ultimate ancestor of all earthly life.
   It began two and a half million years ago, when the first human awoke to
consciousness and began shaping tools from stone.
   In less than forty years, according to Vinge's classic essay, the rate of
technological change will surpass human comprehension.
</pre></body></html>";
        let indented_snap = HtmlSanitizer::extract_snapshot_with_base(indented_prose, None);
        assert!(
            !indented_snap.content_html.contains("<pre"),
            "got: {}",
            indented_snap.content_html
        );
        assert_eq!(
            indented_snap.content_html.matches("<p>").count(),
            3,
            "expected 3 paragraphs split on first-line indent: {}",
            indented_snap.content_html
        );

        // 2. Links and id attributes inside multi-paragraph inline elements stay distinct and deduped.
        let linked_pre = r#"<html><body><pre>
<h2>Linked Archive</h2>

See <a href="https://example.org/a">first link</a> and <a href="https://example.org/b">second link</a>
for background on the archive.

<span id="intro">First paragraph inside span that wraps across seventy-five columns
to continue smoothly on the next line.

Second paragraph inside the same span must not duplicate the span id attribute.</span>
</pre></body></html>"#;
        let linked_snap = HtmlSanitizer::extract_snapshot_with_base(linked_pre, None);
        assert!(!linked_snap.content_html.contains("<pre"), "got: {}", linked_snap.content_html);
        assert!(linked_snap.content_html.contains("https://example.org/a"));
        assert!(linked_snap.content_html.contains("https://example.org/b"));
        assert_eq!(
            linked_snap.content_html.matches("id=\"prose-intro\"").count(),
            1,
            "duplicate id across split span paragraphs: {}",
            linked_snap.content_html
        );

        // 3. Paginated `<pre>` document: prose `<pre>` pages reflow while an ASCII diagram `<pre>` stays `<pre>`.
        let paginated = r"<html><body>
<p>Archive mirror</p>
<pre>
First page of a long plain-text technical essay wrapped neatly at seventy-six
characters per line so readers on vintage terminals could read every sentence
without horizontal scrolling.

Multiple paragraphs continue smoothly across the first page of the document
before reaching an architectural figure below.
</pre>
<pre>
   +--------+     HTTP     +--------+
   | Client | -----------> | Server |
   +--------+              +--------+
</pre>
<pre>
Second page of the same technical essay resumes immediately after the diagram
with additional hard-wrapped paragraphs explaining the protocol invariants and
failure modes in detail.

Both prose pages should reflow cleanly into standard paragraphs while leaving
the diagram untouched.
</pre>
</body></html>";
        let page_snap = HtmlSanitizer::extract_snapshot_with_base(paginated, None);
        assert!(page_snap.content_html.contains("<p>First page of a long plain-text"));
        assert!(page_snap.content_html.contains("<p>Second page of the same technical essay"));
        assert_eq!(
            page_snap.content_html.matches("<pre>").count(),
            1,
            "only the ASCII diagram <pre> should remain: {}",
            page_snap.content_html
        );
        assert!(page_snap.content_html.contains("| Client |"));
    }

    #[test]
    fn handles_many_consecutive_setext_headings_without_stack_overflow() {
        const COUNT: usize = 25_000;
        let mut raw = String::with_capacity(COUNT * 24);
        for _ in 0..COUNT {
            raw.push_str("Section heading line.\n---\n");
        }
        let mut pre_html = String::with_capacity(raw.len() + 64);
        pre_html.push_str("<html><body><pre>");
        for _ in 0..COUNT {
            pre_html.push_str(
                "This prose heading line is intentionally long enough to pass the preformatted prose check.\n---\n",
            );
        }
        pre_html.push_str("</pre></body></html>");

        // Run on a constrained 512 KiB stack (matching Android JNI/coroutine stacks) so any
        // unbounded recursion fails deterministically instead of passing on a large default stack.
        let handle = std::thread::Builder::new()
            .name("setext-stack-regression".to_owned())
            .stack_size(512 * 1024)
            .spawn(move || {
                let dom = super::raw_plain_text_to_dom(&raw);
                assert_eq!(dom.len(), COUNT);

                let raw_snap = HtmlSanitizer::extract_snapshot_with_base(&raw, None);
                assert_eq!(raw_snap.content_html.matches("<h3>").count(), COUNT);

                let pre_snap = HtmlSanitizer::extract_snapshot_with_base(&pre_html, None);
                assert_eq!(pre_snap.content_html.matches("<h3>").count(), COUNT);
            })
            .expect("spawn constrained stack test thread");
        handle.join().expect("Setext heading reflow overflowed constrained stack");
    }
}
