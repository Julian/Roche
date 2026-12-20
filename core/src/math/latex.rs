use super::{
    MAX_DISPLAY_MATH_LEN, MAX_INLINE_MATH_LEN, MAX_MATH_DEPTH, MathNode, MathScript, StyledMathRun,
    inline_text::is_escaped_dollar,
};

/// Renders a single LaTeX math expression into coalesced styled text runs.
///
/// Accepts expressions with or without surrounding `$` / `$$` / `\(...\)` / `\[...\]` delimiters
/// for rich-text UI toolkits (such as Jetpack Compose `AnnotatedString` or inline Compose HTML).
#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
fn strip_surrounding_latex_math_delimiters(raw: &str) -> &str {
    let trimmed = raw.trim();
    for (open, close) in [("$$", "$$"), ("$", "$"), (r"\(", r"\)"), (r"\[", r"\]")] {
        if let Some(inner) = trimmed.strip_prefix(open).and_then(|s| s.strip_suffix(close)) {
            return inner.trim();
        }
    }
    trimmed
}

pub(super) fn parse_latex_nodes(expr: &str) -> Option<Vec<MathNode>> {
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

/// Converts a LaTeX math expression into readable plain Unicode text (e.g.
/// `o(n \log n)` -> `o(n log n)`, `\frac{a}{b}` -> `a/b`).
#[must_use]
pub(super) fn latex_expr_to_plain_text(expr: &str) -> String {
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
        crate::document_meta::collapse_whitespace(&self.out)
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

pub(super) struct StyledMathWriter {
    pub(super) runs: Vec<StyledMathRun>,
    pending_space: bool,
    last_char_in_math: Option<char>,
    script: MathScript,
}

impl StyledMathWriter {
    pub(super) const fn new() -> Self {
        Self {
            runs: Vec::new(),
            pending_space: false,
            last_char_in_math: None,
            script: MathScript::Normal,
        }
    }

    pub(super) fn finish(self) -> Vec<StyledMathRun> {
        self.runs
    }

    pub(super) fn push_run(&mut self, text: &str, italic: bool, bold: bool, script: MathScript) {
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

    pub(super) fn write_math_expr(&mut self, nodes: &[MathNode]) {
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

pub(super) fn find_display_math_end(text: &str, start: usize) -> Option<usize> {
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

pub(super) fn find_inline_math_end(text: &str, start: usize) -> Option<usize> {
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

pub(super) fn collapse_mrow(mut nodes: Vec<MathNode>) -> MathNode {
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
pub(super) fn insert_operator_spacing(nodes: &[MathNode]) -> Vec<MathNode> {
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

pub(super) fn is_fence_char(op: &str) -> bool {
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
