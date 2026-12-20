use std::fmt::Write as _;

use super::{
    MAX_DISPLAY_MATH_LEN, MathNode,
    latex::{is_fence_char, parse_latex_nodes},
};
#[cfg(any(feature = "uniffi", test))]
use super::{
    StyledMathRun,
    latex::{StyledMathWriter, collapse_mrow, insert_operator_spacing},
};
use crate::html_escape::push_escaped_html;
#[cfg(any(feature = "uniffi", test))]
use crate::{
    document_meta::collapse_whitespace,
    html::{
        dom::{DomElement, DomNode, parse_html_fragment},
        policy::PLAIN_TEXT_SKIP_TAGS,
    },
};

#[cfg(any(feature = "uniffi", test))]
const MAX_MATHML_DOM_DEPTH: usize = 32;

/// Converts a Presentation `MathML` fragment (`<math>...</math>`) into coalesced styled text runs
/// suitable for rich-text UI toolkits that do not render native `MathML` (e.g. Android Compose).
///
/// Skips `<annotation>`, `<annotation-xml>`, `<script>`, and other non-presentation containers.
#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
fn mathml_dom_to_math_nodes(nodes: &[DomNode], depth: usize) -> Vec<MathNode> {
    if depth >= MAX_MATHML_DOM_DEPTH {
        return Vec::new();
    }
    let mut out = Vec::new();
    for node in nodes {
        match node {
            DomNode::Text(t) => {
                let collapsed = collapse_whitespace(t);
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

#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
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

#[cfg(any(feature = "uniffi", test))]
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
            let collapsed = collapse_whitespace(&text);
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

#[cfg(any(feature = "uniffi", test))]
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
