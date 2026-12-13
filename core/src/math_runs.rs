use crate::pdf_fonts::PdfFontKind;

const SCRIPT_OFFSET_RATIO: f32 = 0.14;
const MAX_SCRIPT_TEXT_LEN: usize = 16;
const MAX_ROMAN_GLUE_LEN: usize = 14;
const MAX_LOOKAHEAD_GLUE_SPANS: usize = 3;
const MAX_CLOSING_DELIM_LEN: usize = 3;
const MAX_TRAILING_NUMBER_LEN: usize = 8;

/// Direction of the vertical coordinate axis for a positioned-span backend.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VerticalAxis {
    /// Raw PDF coordinate space where `y` increases upward (superscripts have larger `y`).
    Up,
    /// Screen / Poppler `pdftohtml -xml` space where `top` increases downward (superscripts have
    /// smaller `top`).
    Down,
}

/// Geometry thresholds for coalescing inline math spans on a single visual line.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MathRunConfig {
    pub vertical_axis: VerticalAxis,
    pub script_size_ratio: f32,
}

impl MathRunConfig {
    /// Configuration for raw PDF page-stream layout extraction (`y` increases upward).
    pub(crate) const PDF_LAYOUT: Self =
        Self { vertical_axis: VerticalAxis::Up, script_size_ratio: 0.82 };

    /// Configuration for Poppler `pdftohtml -xml` reflow (`top` increases downward).
    pub const XML_REFLOW: Self =
        Self { vertical_axis: VerticalAxis::Down, script_size_ratio: 0.80 };
}

/// Read-only view of a positioned text span on a visual line for math-run coalescing.
pub trait MathRunSpan {
    fn text(&self) -> &str;
    fn font_kind(&self) -> PdfFontKind;
    fn font_size(&self) -> f32;
    fn vertical_pos(&self) -> f32;
}

/// Result of consuming a contiguous inline math run starting at a math span.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConsumedMathRun<'a> {
    pub expr: String,
    pub next_index: usize,
    pub trailing_plain: Option<&'a str>,
}

/// Returns `true` when `span` is scaled down and vertically offset from `base_pos` enough to be
/// a superscript or subscript relative to `base_size`.
#[must_use]
pub fn is_script_span<S: MathRunSpan>(
    span: &S,
    base_pos: f32,
    base_size: f32,
    config: MathRunConfig,
) -> bool {
    span.font_size() <= base_size * config.script_size_ratio
        && (span.vertical_pos() - base_pos).abs() >= base_size * SCRIPT_OFFSET_RATIO
}

/// Returns `true` when `span` sits visually above `base_pos` along `axis`.
#[must_use]
pub fn is_superscript<S: MathRunSpan>(span: &S, base_pos: f32, axis: VerticalAxis) -> bool {
    match axis {
        VerticalAxis::Up => span.vertical_pos() >= base_pos,
        VerticalAxis::Down => span.vertical_pos() < base_pos,
    }
}

/// Coalesces a contiguous math expression starting at `spans[start]` into a LaTeX expression.
///
/// Absorbs adjacent scripts, Roman math glue (delimiters, operators, digits), balanced closing
/// delimiters, and trailing numbers after relation/binary operators.
#[must_use]
pub fn consume_math_run<S: MathRunSpan>(
    spans: &[S],
    start: usize,
    base_pos: f32,
    base_size: f32,
    config: MathRunConfig,
) -> ConsumedMathRun<'_> {
    let mut expr = String::new();
    let mut open_parens = 0usize;
    let mut open_brackets = 0usize;
    let mut j = start;
    let mut trailing_plain: Option<&str> = None;

    while j < spans.len() {
        let sp = &spans[j];
        let trimmed = sp.text().trim();
        if trimmed.is_empty() {
            j += 1;
            continue;
        }
        let is_script = is_script_span(sp, base_pos, base_size, config);
        if sp.font_kind().is_math() {
            append_math_span(&mut expr, sp, base_pos, config.vertical_axis, is_script);
            update_math_delimiters(trimmed, &mut open_parens, &mut open_brackets);
            j += 1;
            continue;
        }
        if is_script && is_math_script_text(trimmed) {
            append_math_span(&mut expr, sp, base_pos, config.vertical_axis, true);
            j += 1;
            continue;
        }
        if sp.font_kind() == PdfFontKind::Roman {
            let next_is_math = has_upcoming_math_span(spans, j + 1, base_pos, base_size, config);
            if next_is_math && is_roman_math_glue(trimmed) {
                append_roman_math_glue(&mut expr, trimmed);
                update_math_delimiters(trimmed, &mut open_parens, &mut open_brackets);
                j += 1;
                continue;
            }
            if is_closing_math_delimiter(trimmed, open_parens, open_brackets) {
                append_roman_math_glue(&mut expr, trimmed);
                update_math_delimiters(trimmed, &mut open_parens, &mut open_brackets);
                j += 1;
                continue;
            }
            if (open_parens > 0 || open_brackets > 0)
                && let Some((closers, rest)) =
                    split_leading_closing_delims(sp.text(), open_parens, open_brackets)
            {
                append_roman_math_glue(&mut expr, closers);
                update_math_delimiters(closers, &mut open_parens, &mut open_brackets);
                trailing_plain = Some(rest);
                j += 1;
                break;
            }
            if is_trailing_math_number_after_op(&expr, trimmed) {
                append_roman_math_glue(&mut expr, trimmed);
                j += 1;
                continue;
            }
        }
        break;
    }

    ConsumedMathRun {
        expr,
        next_index: j.max(start.saturating_add(1)).min(spans.len()),
        trailing_plain,
    }
}

/// Converts every non-empty span on a display-equation line into a single LaTeX expression string.
#[must_use]
pub fn render_spans_as_latex<S: MathRunSpan>(
    spans: &[S],
    base_pos: f32,
    base_size: f32,
    config: MathRunConfig,
) -> String {
    let mut expr = String::new();
    for sp in spans {
        let trimmed = sp.text().trim();
        if trimmed.is_empty() {
            continue;
        }
        let is_script = is_script_span(sp, base_pos, base_size, config);
        append_math_span(&mut expr, sp, base_pos, config.vertical_axis, is_script);
    }
    expr
}

/// Upright Roman named mathematical operators (e.g. `log`, `sin`, `polylog`) shared across
/// LaTeX emission and `MathML` / plain-text rendering.
pub(crate) fn canonical_latex_operator_word(word: &str) -> Option<&'static str> {
    Some(match word {
        "log" => "log",
        "ln" => "ln",
        "lg" => "lg",
        "exp" => "exp",
        "sin" => "sin",
        "cos" => "cos",
        "tan" => "tan",
        "min" => "min",
        "max" => "max",
        "inf" => "inf",
        "sup" => "sup",
        "lim" => "lim",
        "gcd" => "gcd",
        "lcm" => "lcm",
        "det" => "det",
        "dim" => "dim",
        "deg" => "deg",
        "ker" => "ker",
        "hom" => "hom",
        "arg" => "arg",
        "mod" => "mod",
        "Pr" => "Pr",
        "poly" => "poly",
        "polylog" => "polylog",
        "diag" => "diag",
        "wt" => "wt",
        "sgn" => "sgn",
        "supp" => "supp",
        "rank" => "rank",
        "tr" => "tr",
        _ => return None,
    })
}

/// Returns `true` when `word` is an upright Roman named mathematical operator (e.g. `log`, `sin`,
/// `polylog`) that should be emitted as `\word` in LaTeX.
#[must_use]
pub fn is_latex_operator_word(word: &str) -> bool {
    canonical_latex_operator_word(word).is_some()
}

fn split_leading_closing_delims(
    raw: &str,
    mut open_parens: usize,
    mut open_brackets: usize,
) -> Option<(&str, &str)> {
    let trimmed = raw.trim_start();
    let mut split_idx = 0usize;
    for (idx, ch) in trimmed.char_indices() {
        match ch {
            ')' if open_parens > 0 => {
                open_parens -= 1;
                split_idx = idx + ch.len_utf8();
            }
            ']' if open_brackets > 0 => {
                open_brackets -= 1;
                split_idx = idx + ch.len_utf8();
            }
            _ => break,
        }
    }
    (split_idx > 0 && split_idx < trimmed.len())
        .then(|| (&trimmed[..split_idx], &trimmed[split_idx..]))
}

fn is_math_script_text(trimmed: &str) -> bool {
    !trimmed.is_empty()
        && trimmed.len() <= MAX_SCRIPT_TEXT_LEN
        && trimmed
            .chars()
            .all(|c| c.is_alphanumeric() || matches!(c, '+' | '-' | '=' | '(' | ')' | ',' | '*'))
}

fn has_upcoming_math_span<S: MathRunSpan>(
    spans: &[S],
    start: usize,
    base_pos: f32,
    base_size: f32,
    config: MathRunConfig,
) -> bool {
    let mut glue_seen = 0usize;
    for sp in spans.iter().skip(start) {
        let trimmed = sp.text().trim();
        if trimmed.is_empty() {
            continue;
        }
        if sp.font_kind().is_math()
            || (is_script_span(sp, base_pos, base_size, config) && is_math_script_text(trimmed))
        {
            return true;
        }
        if sp.font_kind() == PdfFontKind::Roman
            && is_roman_math_glue(trimmed)
            && glue_seen < MAX_LOOKAHEAD_GLUE_SPANS
        {
            glue_seen += 1;
            continue;
        }
        return false;
    }
    false
}

fn is_roman_math_glue(trimmed: &str) -> bool {
    if is_latex_operator_word(trimmed) {
        return true;
    }
    if trimmed.len() > MAX_ROMAN_GLUE_LEN {
        return false;
    }
    trimmed.chars().all(|c| {
        c.is_ascii_digit()
            || matches!(
                c,
                '(' | ')'
                    | '['
                    | ']'
                    | '{'
                    | '}'
                    | '+'
                    | '-'
                    | '−'
                    | '='
                    | '<'
                    | '>'
                    | '≤'
                    | '≥'
                    | '≠'
                    | '/'
                    | ','
                    | ':'
                    | ';'
                    | '|'
                    | '!'
                    | '.'
                    | ' '
            )
    })
}

fn is_closing_math_delimiter(trimmed: &str, open_parens: usize, open_brackets: usize) -> bool {
    if trimmed.is_empty() || trimmed.len() > MAX_CLOSING_DELIM_LEN {
        return false;
    }
    let mut need_p = 0usize;
    let mut need_b = 0usize;
    for ch in trimmed.chars() {
        match ch {
            ')' => need_p += 1,
            ']' => need_b += 1,
            _ => return false,
        }
    }
    (need_p > 0 || need_b > 0) && need_p <= open_parens && need_b <= open_brackets
}

fn is_trailing_math_number_after_op(expr: &str, trimmed: &str) -> bool {
    if trimmed.is_empty()
        || trimmed.len() > MAX_TRAILING_NUMBER_LEN
        || !trimmed.bytes().all(|b| b.is_ascii_digit())
    {
        return false;
    }
    let tail = expr.trim_end();
    tail.ends_with(['=', '<', '>', '+', '-', '−', '≤', '≥', '≠', '≈', '≡'])
        || tail.ends_with("\\leq")
        || tail.ends_with("\\geq")
        || tail.ends_with("\\neq")
        || tail.ends_with("\\sim")
        || tail.ends_with("\\approx")
        || tail.ends_with("\\cdot")
        || tail.ends_with("\\times")
}

fn update_math_delimiters(trimmed: &str, open_parens: &mut usize, open_brackets: &mut usize) {
    for ch in trimmed.chars() {
        match ch {
            '(' => *open_parens = open_parens.saturating_add(1),
            ')' => *open_parens = open_parens.saturating_sub(1),
            '[' => *open_brackets = open_brackets.saturating_add(1),
            ']' => *open_brackets = open_brackets.saturating_sub(1),
            _ => {}
        }
    }
}

fn append_math_span<S: MathRunSpan>(
    expr: &mut String,
    span: &S,
    base_pos: f32,
    axis: VerticalAxis,
    is_script: bool,
) {
    let trimmed = span.text().trim();
    if trimmed.is_empty() {
        return;
    }
    let formatted = if span.font_kind() == PdfFontKind::BlackboardBold
        && trimmed.chars().all(|c| c.is_ascii_uppercase())
    {
        format!("\\mathbb{{{trimmed}}}")
    } else if span.font_kind() == PdfFontKind::Roman && is_latex_operator_word(trimmed) {
        format!("\\{trimmed}")
    } else {
        trimmed.to_owned()
    };

    if is_script && !expr.is_empty() {
        let marker = if is_superscript(span, base_pos, axis) { '^' } else { '_' };
        expr.push(marker);
        expr.push('{');
        expr.push_str(&formatted);
        expr.push('}');
        return;
    }

    if !expr.is_empty() && needs_space_between_math_tokens(expr, &formatted) {
        expr.push(' ');
    }
    expr.push_str(&formatted);
}

fn append_roman_math_glue(expr: &mut String, trimmed: &str) {
    if is_latex_operator_word(trimmed) {
        if !expr.is_empty() && !expr.ends_with([' ', '(', '[', '{']) {
            expr.push(' ');
        }
        expr.push('\\');
        expr.push_str(trimmed);
        return;
    }
    if !expr.is_empty() && needs_space_between_math_tokens(expr, trimmed) {
        expr.push(' ');
    }
    expr.push_str(trimmed);
}

fn needs_space_between_math_tokens(expr: &str, next: &str) -> bool {
    if expr.ends_with([' ', '(', '[', '{', '^', '_'])
        || next.starts_with([')', ']', '}', ',', ';', ':'])
    {
        return false;
    }
    // Separate LaTeX command like `\log` from following identifier `n` (`\log n`).
    if let Some(last_slash) = expr.rfind('\\') {
        let after = &expr[last_slash + 1..];
        if !after.is_empty()
            && after.chars().all(|c| c.is_ascii_alphabetic())
            && next.chars().next().is_some_and(|c| c.is_ascii_alphanumeric())
        {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    struct TestSpan {
        text: &'static str,
        kind: PdfFontKind,
        size: f32,
        pos: f32,
    }

    impl MathRunSpan for TestSpan {
        fn text(&self) -> &str {
            self.text
        }
        fn font_kind(&self) -> PdfFontKind {
            self.kind
        }
        fn font_size(&self) -> f32 {
            self.size
        }
        fn vertical_pos(&self) -> f32 {
            self.pos
        }
    }

    #[test]
    fn coalesces_math_run_with_scripts_and_partial_closing_delim_in_both_axes() {
        // PDF axis (Up): higher y is superscript, lower y is subscript.
        let pdf_spans = [
            TestSpan { text: "F", kind: PdfFontKind::BlackboardBold, size: 10.0, pos: 100.0 },
            TestSpan { text: "2", kind: PdfFontKind::Roman, size: 7.0, pos: 97.0 },
            TestSpan { text: "n", kind: PdfFontKind::MathItalic, size: 7.0, pos: 104.0 },
            TestSpan { text: "(", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "x", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: ") and prose", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
        ];
        let run = consume_math_run(&pdf_spans, 0, 100.0, 10.0, MathRunConfig::PDF_LAYOUT);
        assert_eq!(run.expr, r"\mathbb{F}_{2}^{n}(x)");
        assert_eq!(run.next_index, 6);
        assert_eq!(run.trailing_plain, Some(" and prose"));

        // Poppler XML axis (Down): lower top is superscript, higher top is subscript.
        let xml_spans = [
            TestSpan { text: "x", kind: PdfFontKind::MathItalic, size: 14.0, pos: 200.0 },
            TestSpan { text: "i", kind: PdfFontKind::MathItalic, size: 10.0, pos: 205.0 },
            TestSpan { text: "2", kind: PdfFontKind::Roman, size: 10.0, pos: 194.0 },
        ];
        let xml_run = consume_math_run(&xml_spans, 0, 200.0, 14.0, MathRunConfig::XML_REFLOW);
        assert_eq!(xml_run.expr, "x_{i}^{2}");
        assert_eq!(xml_run.next_index, 3);
        assert_eq!(xml_run.trailing_plain, None);
    }

    #[test]
    fn renders_display_equation_spans_with_operator_commands() {
        let eq_spans = [
            TestSpan { text: "T", kind: PdfFontKind::MathItalic, size: 14.0, pos: 456.0 },
            TestSpan { text: "(", kind: PdfFontKind::Roman, size: 14.0, pos: 456.0 },
            TestSpan { text: "n", kind: PdfFontKind::MathItalic, size: 14.0, pos: 456.0 },
            TestSpan { text: ") = ", kind: PdfFontKind::Roman, size: 14.0, pos: 456.0 },
            TestSpan { text: "log", kind: PdfFontKind::Roman, size: 14.0, pos: 456.0 },
            TestSpan { text: "n", kind: PdfFontKind::MathItalic, size: 14.0, pos: 456.0 },
        ];
        assert_eq!(
            render_spans_as_latex(&eq_spans, 456.0, 14.0, MathRunConfig::XML_REFLOW),
            r"T(n) =\log n"
        );
    }

    #[test]
    fn handles_bounds_trailing_numbers_delimiters_whitespace_operators_and_text_italic_stops() {
        // Out-of-bounds / empty slice clamps next_index to spans.len().
        let empty: [TestSpan; 0] = [];
        let empty_run = consume_math_run(&empty, 0, 100.0, 10.0, MathRunConfig::PDF_LAYOUT);
        assert_eq!(empty_run.expr, "");
        assert_eq!(empty_run.next_index, 0);
        assert_eq!(empty_run.trailing_plain, None);

        // Trailing number after relation operator, mid-run whitespace, Roman operator glue, and
        // TextItalic terminating the run.
        let spans = [
            TestSpan { text: " ", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "o", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "(", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "   ", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "n", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "log", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "n", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: ") ≤", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "42", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "important", kind: PdfFontKind::TextItalic, size: 10.0, pos: 100.0 },
        ];
        // Note: `") ≤"` has no upcoming math span, so split_leading_closing_delims splits `)` off
        // and leaves `" ≤"` as trailing_plain unless a math span follows. Let's test both cases!
        let split_run = consume_math_run(&spans, 0, 100.0, 10.0, MathRunConfig::PDF_LAYOUT);
        assert_eq!(split_run.expr, r"o(n \log n)");
        assert_eq!(split_run.next_index, 8);
        assert_eq!(split_run.trailing_plain, Some(" ≤"));

        // Direct trailing number after a math symbol relation (`≤`) + TextItalic/Bold stop.
        let rel_spans = [
            TestSpan { text: "x", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "≤", kind: PdfFontKind::MathSymbol, size: 10.0, pos: 100.0 },
            TestSpan { text: "2", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "Theorem", kind: PdfFontKind::Bold, size: 10.0, pos: 100.0 },
        ];
        let rel_run = consume_math_run(&rel_spans, 0, 100.0, 10.0, MathRunConfig::PDF_LAYOUT);
        assert_eq!(rel_run.expr, "x≤2");
        assert_eq!(rel_run.next_index, 3);
        assert_eq!(rel_run.trailing_plain, None);

        // Excess closing delimiters: only 1 open `(`, span has `))`, absorbs 1 `)` and keeps `)`
        // as trailing_plain.
        let excess_spans = [
            TestSpan { text: "f", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "(", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
            TestSpan { text: "x", kind: PdfFontKind::MathItalic, size: 10.0, pos: 100.0 },
            TestSpan { text: "))", kind: PdfFontKind::Roman, size: 10.0, pos: 100.0 },
        ];
        let excess_run = consume_math_run(&excess_spans, 0, 100.0, 10.0, MathRunConfig::PDF_LAYOUT);
        assert_eq!(excess_run.expr, "f(x)");
        assert_eq!(excess_run.next_index, 4);
        assert_eq!(excess_run.trailing_plain, Some(")"));
    }
}
