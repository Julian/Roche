use std::{borrow::Cow, fmt::Write as _};

use crate::html_escape::{escape_html, push_escaped_html};

const MAX_INLINE_MATH_LEN: usize = 240;
const MAX_DISPLAY_MATH_LEN: usize = 2048;
const MAX_MATH_DEPTH: usize = 16;
const MAX_INLINE_SCRIPT_TAG_LEN: usize = 64;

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

enum ScriptTagKind {
    Sub,
    Sup,
}

enum ScriptTagSegment<'a> {
    Plain(&'a str),
    Script { kind: ScriptTagKind, inner: &'a str },
}

fn match_inline_script_tag(text: &str, start: usize) -> Option<(ScriptTagKind, &str, usize)> {
    let rest = text.get(start..)?;
    let prefix = rest.as_bytes().get(..5)?;
    let (kind, close_tag) = if prefix.eq_ignore_ascii_case(b"<sub>") {
        (ScriptTagKind::Sub, "</sub>")
    } else if prefix.eq_ignore_ascii_case(b"<sup>") {
        (ScriptTagKind::Sup, "</sup>")
    } else {
        return None;
    };
    let inner_start = start + 5;
    let remaining = text.get(inner_start..)?;
    let max_window_bytes =
        MAX_INLINE_SCRIPT_TAG_LEN.saturating_mul(4).saturating_add(close_tag.len());
    let search_limit = remaining.floor_char_boundary(remaining.len().min(max_window_bytes));
    let window = &remaining[..search_limit];
    let rel_close = window
        .as_bytes()
        .windows(close_tag.len())
        .position(|w| w.eq_ignore_ascii_case(close_tag.as_bytes()))?;
    let inner = &window[..rel_close];
    if inner.is_empty() || inner.chars().count() > MAX_INLINE_SCRIPT_TAG_LEN || inner.contains('<')
    {
        return None;
    }
    Some((kind, inner, inner_start + rel_close + close_tag.len()))
}

fn for_each_inline_script_segment<'a>(
    text: &'a str,
    mut on_segment: impl FnMut(ScriptTagSegment<'a>),
) {
    if !text.contains('<') {
        if !text.is_empty() {
            on_segment(ScriptTagSegment::Plain(text));
        }
        return;
    }
    let bytes = text.as_bytes();
    let mut i = 0usize;
    let mut plain_start = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'<'
            && let Some((kind, inner, next_i)) = match_inline_script_tag(text, i)
        {
            if plain_start < i {
                on_segment(ScriptTagSegment::Plain(&text[plain_start..i]));
            }
            on_segment(ScriptTagSegment::Script { kind, inner });
            i = next_i;
            plain_start = next_i;
        } else {
            i += 1;
        }
    }
    if plain_start < text.len() {
        on_segment(ScriptTagSegment::Plain(&text[plain_start..]));
    }
}

fn push_plain_with_inline_scripts(out: &mut String, raw: &str) {
    for_each_inline_script_segment(raw, |seg| match seg {
        ScriptTagSegment::Plain(text) => {
            push_escaped_html(out, &unescape_escaped_dollars(text));
        }
        ScriptTagSegment::Script { kind, inner } => {
            let tag = match kind {
                ScriptTagKind::Sub => "sub",
                ScriptTagKind::Sup => "sup",
            };
            out.push('<');
            out.push_str(tag);
            out.push('>');
            push_escaped_html(out, &unescape_escaped_dollars(inner));
            out.push_str("</");
            out.push_str(tag);
            out.push('>');
        }
    });
}

fn push_stripped_inline_scripts(out: &mut String, raw: &str) {
    for_each_inline_script_segment(raw, |seg| match seg {
        ScriptTagSegment::Plain(text) | ScriptTagSegment::Script { inner: text, .. } => {
            out.push_str(&unescape_escaped_dollars(text));
        }
    });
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

enum MathSegment<'a> {
    Plain(&'a str),
    Math { expr: &'a str, display: bool },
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

/// Scans `text` for balanced `$...$` inline math and `$$...$$` display math segments while
/// preserving escaped `\$` (unescaped later on leaf text runs so `<sub>`/`<sup>` tags stay intact)
/// and ordinary currency values like `$5 and $10`.
fn for_each_math_segment(text: &str, mut on_segment: impl FnMut(MathSegment<'_>)) {
    let bytes = text.as_bytes();
    let mut i = 0usize;
    let mut plain_start = 0usize;

    while i < bytes.len() {
        if bytes[i] != b'$' {
            i += 1;
            continue;
        }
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
            if plain_start < i {
                on_segment(MathSegment::Plain(&text[plain_start..i]));
            }
            on_segment(MathSegment::Math { expr: &text[expr_start..expr_end], display });
            i = next_i;
            plain_start = next_i;
        } else {
            i += if is_display { 2 } else { 1 };
        }
    }
    if plain_start < text.len() {
        on_segment(MathSegment::Plain(&text[plain_start..]));
    }
}

/// Renders inline `$...$` / `$$...$$` math and safe `<sub>`/`<sup>` tags into HTML.
///
/// Ordinary currency values like `$5` or `$5 and $10` and all unrecognized or attributed HTML tags
/// are left untouched as escaped text.
#[must_use]
pub fn render_inline_math_html(text: &str) -> String {
    if !text.contains('$') && !text.contains('<') {
        return escape_html(text);
    }
    let mut out = String::with_capacity(text.len() + 32);
    for_each_math_segment(text, |segment| match segment {
        MathSegment::Plain(raw) => push_plain_with_inline_scripts(&mut out, raw),
        MathSegment::Math { expr, display } => {
            out.push_str(&render_latex_expr_to_mathml(expr, display));
        }
    });
    out
}

/// Strips inline `$...$` / `$$...$$` math delimiters and safe `<sub>`/`<sup>` tags into plain text.
///
/// Suitable for `<title>`, `alt` attributes, search indexing, and sorting.
#[must_use]
pub fn strip_inline_math_delimiters(text: &str) -> String {
    if !text.contains('$') && !text.contains('<') {
        return text.to_owned();
    }
    let mut out = String::with_capacity(text.len());
    for_each_math_segment(text, |segment| match segment {
        MathSegment::Plain(raw) => push_stripped_inline_scripts(&mut out, raw),
        MathSegment::Math { expr, .. } => out.push_str(&latex_expr_to_plain_text(expr)),
    });
    out
}

/// Renders inline `$...$` / `$$...$$` math and safe `<sub>`/`<sup>` tags into coalesced styled
/// text runs suitable for rich-text UI toolkits (e.g. Jetpack Compose `AnnotatedString`).
#[must_use]
pub fn render_inline_math_styled_runs(text: &str) -> Vec<StyledMathRun> {
    if text.is_empty() {
        return Vec::new();
    }
    if !text.contains('$') && !text.contains('<') {
        return vec![StyledMathRun {
            text: text.to_owned(),
            italic: false,
            bold: false,
            script: MathScript::Normal,
        }];
    }
    let mut writer = StyledMathWriter::new();
    for_each_math_segment(text, |segment| match segment {
        MathSegment::Plain(raw) => {
            for_each_inline_script_segment(raw, |seg| match seg {
                ScriptTagSegment::Plain(s) => {
                    writer.push_run(&unescape_escaped_dollars(s), false, false, MathScript::Normal);
                }
                ScriptTagSegment::Script { kind, inner } => {
                    let script = match kind {
                        ScriptTagKind::Sub => MathScript::Subscript,
                        ScriptTagKind::Sup => MathScript::Superscript,
                    };
                    writer.push_run(&unescape_escaped_dollars(inner), false, false, script);
                }
            });
        }
        MathSegment::Math { expr, .. } => {
            if let Some(nodes) = parse_latex_nodes(expr) {
                writer.write_math_expr(&nodes);
            }
        }
    });
    writer.finish()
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
                    let italic = variant.is_none() || *variant == Some("italic");
                    let bold = *variant == Some("bold");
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

        // Currency must never be misinterpreted as inline math
        let currency = "Costs $5 today and $10 tomorrow (<script>x</script>).";
        let rendered_currency = render_inline_math_html(currency);
        assert!(!rendered_currency.contains("<math>"));
        assert!(rendered_currency.contains("$5 today and $10 tomorrow"));
        assert!(rendered_currency.contains("&lt;script&gt;"));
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
        // Attributed, nested, unclosed, empty, or unknown tags must remain escaped.
        let unsafe_title = r#"<sub onclick="x">2</sub> <sub><script>1</script></sub> <sub>unclosed <sub></sub> <Markup>"#;
        let rendered = render_inline_math_html(unsafe_title);
        assert!(!rendered.contains("<sub>"));
        assert!(!rendered.contains("<script>"));
        assert!(rendered.contains("&lt;sub onclick="));
        assert!(rendered.contains("&lt;Markup&gt;"));

        // Multi-byte UTF-8 characters near `<` must never panic on byte-boundary slicing.
        for multibyte in ["Cost < 10€", "x < 20×y", "<ab🚀>", "<xy“quote”>"] {
            let escaped = render_inline_math_html(multibyte);
            assert!(escaped.contains("&lt;"), "expected escaped `<` for {multibyte}: {escaped}");
            assert_eq!(strip_inline_math_delimiters(multibyte), multibyte);
        }
        // Multi-byte UTF-8 characters inside `<sub>` count by Unicode scalar chars (not bytes).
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

        // Safe HTML <sub>/<sup> tags emit script runs while unsafe/attributed tags stay plain.
        let chem =
            render_inline_math_styled_runs("Measuring CO<sub>2</sub> and 10<sup>6</sup> stars");
        let chem_text: String = chem.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(chem_text, "Measuring CO2 and 106 stars");
        assert!(chem.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
        assert!(chem.iter().any(|r| r.text == "6" && r.script == MathScript::Superscript));

        let unsafe_html = r#"<sub class="x">2</sub> <sub>unclosed <Markup>"#;
        let unsafe_runs = render_inline_math_styled_runs(unsafe_html);
        let unsafe_text: String = unsafe_runs.iter().map(|r| r.text.as_str()).collect();
        assert_eq!(unsafe_text, unsafe_html);
        assert!(unsafe_runs.iter().all(|r| r.script == MathScript::Normal));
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
}
