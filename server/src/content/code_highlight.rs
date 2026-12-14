use std::{
    collections::HashMap,
    sync::{Arc, OnceLock},
};

use arborium::{Config, GrammarStore, Highlighter, HtmlFormat};

use super::html_dom::{DomElement, DomNode};

/// Maximum characters highlighted in a single `<pre><code>` block to prevent CPU `DoS` on giant dumps.
pub const MAX_HIGHLIGHT_CODE_CHARS: usize = 24_000;
/// Maximum number of `<pre><code>` blocks highlighted per article.
pub const MAX_HIGHLIGHT_BLOCKS_PER_DOC: usize = 64;
/// Maximum total characters highlighted across all `<pre><code>` blocks in a single article.
pub const MAX_HIGHLIGHT_TOTAL_CHARS_PER_DOC: usize = 200_000;

const MAX_LANGUAGE_TOKEN_LEN: usize = 32;

/// Canonical language IDs enabled in `server/Cargo.toml`'s curated `arborium` feature set.
const SUPPORTED_HIGHLIGHT_LANGUAGES: &[&str] = &[
    "bash",
    "c",
    "cpp",
    "css",
    "diff",
    "go",
    "html",
    "java",
    "javascript",
    "json",
    "kotlin",
    "markdown",
    "python",
    "rust",
    "sql",
    "toml",
    "tsx",
    "typescript",
    "xml",
    "yaml",
];

static SHARED_GRAMMAR_STORE: OnceLock<Arc<GrammarStore>> = OnceLock::new();

fn shared_grammar_store() -> &'static Arc<GrammarStore> {
    SHARED_GRAMMAR_STORE.get_or_init(|| Arc::new(GrammarStore::new()))
}

fn is_valid_raw_language_token(raw: &str) -> bool {
    !raw.is_empty()
        && raw.len() <= MAX_LANGUAGE_TOKEN_LEN
        && raw.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'+' | b'#' | b'-'))
}

/// Validates and canonicalizes a raw code language identifier (e.g. `rs` -> `rust`, `py` ->
/// `python`, `c++` -> `cpp`) strictly within `[a-z0-9_+#-]{1,32}`.
#[must_use]
pub fn canonicalize_code_language(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if !is_valid_raw_language_token(trimmed) {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let canonical = match lower.as_str() {
        "rs" | "rust" => "rust",
        "py" | "py3" | "python" | "python3" => "python",
        "ts" | "mts" | "cts" | "typescript" => "typescript",
        "js" | "mjs" | "cjs" | "jsx" | "javascript" => "javascript",
        "tsx" => "tsx",
        "kt" | "kts" | "kotlin" => "kotlin",
        "java" => "java",
        "c" | "h" => "c",
        "cpp" | "c++" | "cxx" | "cc" | "hpp" | "hh" | "hxx" => "cpp",
        "go" | "golang" => "go",
        "bash" | "sh" | "shell" | "zsh" => "bash",
        "sql" | "sqlite" | "postgres" | "postgresql" | "mysql" => "sql",
        "json" | "jsonc" => "json",
        "toml" => "toml",
        "yaml" | "yml" => "yaml",
        "html" | "htm" => "html",
        "css" => "css",
        "xml" | "svg" | "xsl" | "xslt" => "xml",
        "diff" | "patch" => "diff",
        "md" | "mdx" | "markdown" => "markdown",
        _ => return Some(lower),
    };
    Some(canonical.to_owned())
}

/// Returns `true` when `canonical_lang` is compiled into Roche's curated `arborium` grammar set.
#[must_use]
pub fn is_supported_highlight_language(canonical_lang: &str) -> bool {
    SUPPORTED_HIGHLIGHT_LANGUAGES.contains(&canonical_lang)
}

/// Extracts and canonicalizes a `language-*` / `lang-*` / `highlight-source-*` class hint from a
/// whitespace-separated HTML `class` attribute.
#[must_use]
pub fn extract_language_hint_from_class(class_attr: &str) -> Option<String> {
    for raw_tok in class_attr.split_whitespace() {
        let lower = raw_tok.to_ascii_lowercase();
        let candidate = lower
            .strip_prefix("language-")
            .or_else(|| lower.strip_prefix("lang-"))
            .or_else(|| lower.strip_prefix("highlight-source-"))
            .or_else(|| lower.strip_prefix("brush:"));
        if let Some(raw_lang) = candidate
            && let Some(canon) = canonicalize_code_language(raw_lang)
        {
            return Some(canon);
        }
    }
    None
}

/// Extracts a canonical code language hint from an element's `class`, `data-lang`, or
/// `data-language` attributes.
#[must_use]
pub fn extract_language_hint_from_element(el: &DomElement) -> Option<String> {
    if let Some(cls) = el.attr("class")
        && let Some(lang) = extract_language_hint_from_class(cls)
    {
        return Some(lang);
    }
    for attr in ["data-lang", "data-language"] {
        if let Some(raw) = el.attr(attr)
            && let Some(lang) = canonicalize_code_language(raw)
        {
            return Some(lang);
        }
    }
    None
}

/// Normalizes an untrusted `code` element `class` attribute into a single strictly whitelisted
/// `language-<norm>` class token, dropping any other classes.
#[must_use]
pub fn normalize_code_class_attr(class_attr: &str) -> Option<String> {
    extract_language_hint_from_class(class_attr).map(|lang| format!("language-{lang}"))
}

/// Detects a supported scripting language from a leading `#!` shebang line when no explicit
/// `language-*` class hint was provided.
#[must_use]
pub fn detect_shebang_language(source: &str) -> Option<&'static str> {
    let trimmed_leading_newline =
        source.strip_prefix("\r\n").or_else(|| source.strip_prefix('\n')).unwrap_or(source);
    let after_hashbang = trimmed_leading_newline.strip_prefix("#!")?;
    let first_line = after_hashbang.lines().next()?.trim();
    if first_line.is_empty() {
        return None;
    }

    let mut parts = first_line.split_whitespace();
    let first_cmd = parts.next()?;
    let first_base = first_cmd.rsplit('/').next().unwrap_or(first_cmd);
    let prog = if first_base.eq_ignore_ascii_case("env") {
        let mut candidate = None;
        for tok in parts {
            if tok.starts_with('-') || tok.contains('=') {
                continue;
            }
            candidate = Some(tok.rsplit('/').next().unwrap_or(tok));
            break;
        }
        candidate?
    } else {
        first_base
    };

    let lower = prog.to_ascii_lowercase();
    if lower == "python" || lower.starts_with("python2") || lower.starts_with("python3") {
        Some("python")
    } else if matches!(lower.as_str(), "bash" | "sh" | "zsh" | "dash" | "ash" | "ksh") {
        Some("bash")
    } else if matches!(lower.as_str(), "node" | "nodejs" | "deno" | "bun") {
        Some("javascript")
    } else if matches!(lower.as_str(), "ts-node" | "tsx") {
        Some("typescript")
    } else if lower == "rust-script" {
        Some("rust")
    } else {
        None
    }
}

/// Maps an `arborium` / tree-sitter capture name onto Roche's warm-editorial `syn-*` CSS classes
/// (all backed by WCAG AA >= 4.5:1 palette tokens in `web/src/styles/prose.css`).
#[must_use]
pub fn map_capture_to_syn_class(raw_capture: &str) -> Option<&'static str> {
    let capture = raw_capture.strip_prefix('@').unwrap_or(raw_capture);
    match capture {
        "preproc.macro" => return Some("syn-fn"),
        "tag.attribute" => return Some("syn-attr"),
        "tag.delimiter" | "punctuation.special" => return Some("syn-op"),
        "tag.error" | "diff.deletion" | "diff.minus" => return Some("syn-del"),
        "diff.addition" | "diff.plus" | "diff.delta" => return Some("syn-add"),
        "text.uri" | "markup.link" | "markup.link.url" => return Some("syn-str"),
        "text.title" | "markup.heading" => return Some("syn-ty"),
        _ if capture.starts_with("markup.heading.") => return Some("syn-ty"),
        _ => {}
    }

    let head = capture.split('.').next().unwrap_or(capture);
    match head {
        "comment" => Some("syn-cm"),
        "keyword" | "include" | "conditional" | "repeat" | "exception" | "storageclass"
        | "preproc" | "define" | "structure" | "tag" => Some("syn-kw"),
        "string" | "character" | "escape" => Some("syn-str"),
        "number" | "float" | "constant" | "boolean" => Some("syn-num"),
        "function" | "method" | "macro" | "constructor" => Some("syn-fn"),
        "type" | "namespace" | "module" => Some("syn-ty"),
        "attribute" | "property" | "label" => Some("syn-attr"),
        "operator" => Some("syn-op"),
        "error" => Some("syn-del"),
        _ => None,
    }
}

/// Returns `true` when `<code>` children contain only decoded text and attribute-less `<span>`
/// wrappers (such as origin-blog Prism/Pygments markup whose classes were stripped by `ammonia`),
/// meaning it is safe to flatten and re-highlight without losing links or marks.
#[must_use]
pub fn can_highlight_code_children(nodes: &[DomNode]) -> bool {
    nodes.iter().all(|node| match node {
        DomNode::Text(_) => true,
        DomNode::TrustedRawHtml(_) => false,
        DomNode::Element(el) => {
            el.tag == "span"
                && el.attrs.iter().all(|(k, v)| k == "class" && v.trim().is_empty())
                && can_highlight_code_children(&el.children)
        }
    })
}

/// Bounded per-document tree-sitter highlighter wrapping a shared `arborium::GrammarStore`.
pub struct CodeHighlighter {
    highlighter: Highlighter,
    highlighted_blocks: usize,
    highlighted_chars: usize,
}

impl CodeHighlighter {
    #[must_use]
    pub fn new() -> Self {
        let config = Config { max_injection_depth: 1, html_format: HtmlFormat::ClassNames };
        Self {
            highlighter: Highlighter::with_store_and_config(
                Arc::clone(shared_grammar_store()),
                config,
            ),
            highlighted_blocks: 0,
            highlighted_chars: 0,
        }
    }

    /// Highlights `source` using `canonical_lang`, emitting safe `DomNode` text and
    /// `<span class="syn-*">` nodes (so all source characters are strictly HTML-escaped by
    /// `html_dom::serialize_nodes`).
    ///
    /// Returns `None` if the language is unsupported, budgets are exceeded, or no highlight spans
    /// were matched.
    pub fn highlight_to_dom_nodes(
        &mut self,
        canonical_lang: &str,
        source: &str,
    ) -> Option<Vec<DomNode>> {
        if source.is_empty() || !is_supported_highlight_language(canonical_lang) {
            return None;
        }
        if self.highlighted_blocks >= MAX_HIGHLIGHT_BLOCKS_PER_DOC {
            return None;
        }
        let char_count = source.chars().count();
        if char_count > MAX_HIGHLIGHT_CODE_CHARS
            || self.highlighted_chars.saturating_add(char_count) > MAX_HIGHLIGHT_TOTAL_CHARS_PER_DOC
        {
            return None;
        }

        self.highlighted_blocks += 1;
        self.highlighted_chars = self.highlighted_chars.saturating_add(char_count);

        let raw_spans = self.highlighter.highlight_spans(canonical_lang, source).ok()?;
        let segments = resolve_syn_segments(source, raw_spans);
        if !segments.iter().any(|(_, cls)| cls.is_some()) {
            return None;
        }

        let nodes = segments
            .into_iter()
            .map(|(slice, cls)| {
                cls.map_or_else(
                    || DomNode::Text(slice.to_owned()),
                    |class_name| {
                        DomNode::Element(DomElement {
                            tag: "span".to_owned(),
                            attrs: vec![("class".to_owned(), class_name.to_owned())],
                            children: vec![DomNode::Text(slice.to_owned())],
                        })
                    },
                )
            })
            .collect();
        Some(nodes)
    }
}

struct SynSpan {
    start: usize,
    end: usize,
    class_name: &'static str,
}

fn resolve_syn_segments(
    source: &str,
    mut raw_spans: Vec<arborium::advanced::Span>,
) -> Vec<(&str, Option<&'static str>)> {
    if raw_spans.is_empty() {
        return Vec::new();
    }

    // Match tree-sitter/arborium resolution: longer spans first at the same start, and for exact
    // duplicate ranges prefer styled over unstyled and higher pattern_index (later in query wins).
    raw_spans.sort_by(|a, b| a.start.cmp(&b.start).then_with(|| b.end.cmp(&a.end)));

    let mut deduped: HashMap<(u32, u32), (Option<&'static str>, u32)> = HashMap::new();
    for span in raw_spans {
        let start = span.start as usize;
        let end = span.end as usize;
        if start >= end
            || end > source.len()
            || !source.is_char_boundary(start)
            || !source.is_char_boundary(end)
        {
            continue;
        }
        let class_name = map_capture_to_syn_class(&span.capture);
        let key = (span.start, span.end);
        match deduped.get(&key).copied() {
            Some((existing_cls, existing_pat)) => {
                let replace = match (class_name.is_some(), existing_cls.is_some()) {
                    (true, false) => true,
                    (false, true) => false,
                    _ => span.pattern_index >= existing_pat,
                };
                if replace {
                    deduped.insert(key, (class_name, span.pattern_index));
                }
            }
            None => {
                deduped.insert(key, (class_name, span.pattern_index));
            }
        }
    }

    let mut spans: Vec<SynSpan> = deduped
        .into_iter()
        .filter_map(|((start, end), (class_name, _))| {
            Some(SynSpan { start: start as usize, end: end as usize, class_name: class_name? })
        })
        .collect();
    if spans.is_empty() {
        return Vec::new();
    }
    spans.sort_by(|a, b| a.start.cmp(&b.start).then_with(|| b.end.cmp(&a.end)));

    let mut events: Vec<(usize, bool, usize)> = Vec::with_capacity(spans.len() * 2);
    for (idx, span) in spans.iter().enumerate() {
        events.push((span.start, true, idx));
        events.push((span.end, false, idx));
    }
    // End events (`false`) sort before start events (`true`) at the same byte offset.
    events.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)));

    let mut ranges: Vec<(usize, usize, Option<&'static str>)> = Vec::with_capacity(spans.len() * 2);
    let mut stack: Vec<usize> = Vec::new();
    let mut last_pos = 0usize;

    for (pos, is_start, span_idx) in events {
        if pos > last_pos && pos <= source.len() {
            let active_cls = stack.last().map(|&top| spans[top].class_name);
            push_coalesced_range(&mut ranges, last_pos, pos, active_cls);
            last_pos = pos;
        }
        if is_start {
            stack.push(span_idx);
        } else if let Some(found) = stack.iter().rposition(|&x| x == span_idx) {
            stack.remove(found);
        }
    }
    if last_pos < source.len() {
        let active_cls = stack.last().map(|&top| spans[top].class_name);
        push_coalesced_range(&mut ranges, last_pos, source.len(), active_cls);
    }

    ranges.into_iter().map(|(s, e, cls)| (&source[s..e], cls)).collect()
}

fn push_coalesced_range(
    ranges: &mut Vec<(usize, usize, Option<&'static str>)>,
    start: usize,
    end: usize,
    cls: Option<&'static str>,
) {
    if let Some(last) = ranges.last_mut()
        && last.2 == cls
        && last.1 == start
    {
        last.1 = end;
        return;
    }
    ranges.push((start, end, cls));
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::content::html_dom::serialize_nodes;

    fn highlight_html(lang: &str, source: &str) -> String {
        let mut hl = CodeHighlighter::new();
        let nodes = hl.highlight_to_dom_nodes(lang, source).unwrap();
        let mut out = String::new();
        serialize_nodes(&nodes, &mut out);
        out
    }

    #[test]
    fn language_hint_normalization_and_validation() {
        assert_eq!(extract_language_hint_from_class("hljs language-rs"), Some("rust".to_owned()));
        assert_eq!(extract_language_hint_from_class("lang-py3"), Some("python".to_owned()));
        assert_eq!(extract_language_hint_from_class("language-c++"), Some("cpp".to_owned()));
        assert_eq!(
            extract_language_hint_from_class("highlight-source-ts"),
            Some("typescript".to_owned())
        );
        assert_eq!(normalize_code_class_attr("evil lang-sh other"), Some("language-bash".into()));
        assert_eq!(extract_language_hint_from_class("language-bad!chars"), None);
        assert_eq!(extract_language_hint_from_class("language-"), None);
        assert_eq!(extract_language_hint_from_class(&format!("language-{}", "a".repeat(33))), None);
        assert_eq!(extract_language_hint_from_class("plain-class no-hint"), None);
    }

    #[test]
    fn shebang_detection_identifies_scripts_and_ignores_plain_blocks() {
        assert_eq!(detect_shebang_language("#!/usr/bin/env python3\nprint(1)"), Some("python"));
        assert_eq!(detect_shebang_language("\n#!/bin/bash\necho hi"), Some("bash"));
        assert_eq!(
            detect_shebang_language("#!/usr/bin/env -S node\nconsole.log(1)"),
            Some("javascript")
        );
        assert_eq!(detect_shebang_language("# just a comment\nx = 1"), None);
        assert_eq!(detect_shebang_language("plain terminal output"), None);
    }

    #[test]
    fn highlights_rust_attribute_css_hex_js_decrement_and_c_include_accurately() {
        // 1. Rust `#[derive(Debug)]` must NOT be treated as a comment (`syn-cm`).
        let rust_src = "#[derive(Debug)]\nfn main() {\n    let x = 42;\n}\n";
        let rust_html = highlight_html("rust", rust_src);
        assert!(
            !rust_html.contains("syn-cm"),
            "Rust attribute misclassified as comment: {rust_html}"
        );
        assert!(rust_html.contains("<span class=\"syn-kw\">fn</span>"), "got: {rust_html}");
        assert!(rust_html.contains("<span class=\"syn-fn\">main</span>"), "got: {rust_html}");
        assert!(rust_html.contains("<span class=\"syn-num\">42</span>"), "got: {rust_html}");

        // 2. CSS `#fff` hex color must NOT be treated as a comment (`syn-cm`).
        let css_src = "body { color: #fff; }\n";
        let css_html = highlight_html("css", css_src);
        assert!(!css_html.contains("syn-cm"), "CSS hex color misclassified as comment: {css_html}");
        assert!(css_html.contains("#fff"), "CSS hex value lost: {css_html}");

        // 3. JavaScript `--i` decrement must NOT be treated as a SQL comment (`syn-cm`).
        let js_src = "for (let i = 10; i > 0; --i) { run(i); }\n";
        let js_html = highlight_html("javascript", js_src);
        assert!(!js_html.contains("syn-cm"), "JS --i misclassified as comment: {js_html}");
        assert!(js_html.contains("<span class=\"syn-kw\">for</span>"), "got: {js_html}");
        assert!(js_html.contains("<span class=\"syn-fn\">run</span>"), "got: {js_html}");

        // 4. C `#include <stdio.h>` must NOT be treated as a comment and `<stdio.h>` must be escaped.
        let c_src = "#include <stdio.h>\nint main(void) { return 0; }\n";
        let c_html = highlight_html("c", c_src);
        assert!(!c_html.contains("syn-cm"), "C #include misclassified as comment: {c_html}");
        assert!(c_html.contains("&lt;stdio.h&gt;"), "C angle brackets not escaped: {c_html}");
        assert!(c_html.contains("<span class=\"syn-kw\">return</span>"), "got: {c_html}");
    }

    #[test]
    fn escapes_malicious_html_payloads_inside_highlighted_code() {
        let xss_src = "const s = \"<script>alert(1)</script><img src=x onerror=alert(2)>\";\n";
        let html = highlight_html("javascript", xss_src);
        assert!(!html.contains("<script>"), "raw <script> leaked: {html}");
        assert!(!html.contains("<img"), "raw <img> leaked: {html}");
        assert!(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "got: {html}");

        let html_src = "<script>alert(1)</script>\n";
        let html_out = highlight_html("html", html_src);
        assert!(!html_out.contains("<script>"), "raw <script> leaked in html lang: {html_out}");
        assert!(html_out.contains("&lt;"), "got: {html_out}");
    }

    #[test]
    fn skips_oversized_blocks_and_respects_per_document_block_budget() {
        let mut hl = CodeHighlighter::new();
        let oversized = format!("let x = \"{}\";", "a".repeat(MAX_HIGHLIGHT_CODE_CHARS));
        assert!(hl.highlight_to_dom_nodes("rust", &oversized).is_none());

        for _ in 0..MAX_HIGHLIGHT_BLOCKS_PER_DOC {
            assert!(hl.highlight_to_dom_nodes("rust", "fn a() {}").is_some());
        }
        assert!(hl.highlight_to_dom_nodes("rust", "fn overflow() {}").is_none());
    }

    #[test]
    fn highlights_multibyte_utf8_source_without_corrupting_byte_offsets() {
        fn collect_text(nodes: &[DomNode], out: &mut String) {
            for node in nodes {
                match node {
                    DomNode::Text(t) => out.push_str(t),
                    DomNode::Element(el) => collect_text(&el.children, out),
                    DomNode::TrustedRawHtml(raw) => out.push_str(raw),
                }
            }
        }

        let src = "// 日本語 🚀 — café\nfn greet() { let s = \"こんにちは\"; }\n";
        let mut hl = CodeHighlighter::new();
        let nodes = hl.highlight_to_dom_nodes("rust", src).expect("should highlight rust");

        let mut round_trip = String::new();
        collect_text(&nodes, &mut round_trip);
        assert_eq!(round_trip, src, "multibyte UTF-8 text corrupted during highlighting");

        let mut html = String::new();
        serialize_nodes(&nodes, &mut html);
        assert!(html.contains("<span class=\"syn-cm\">// 日本語 🚀 — café</span>"), "got: {html}");
        assert!(html.contains("<span class=\"syn-kw\">fn</span>"), "got: {html}");
        assert!(html.contains("<span class=\"syn-str\">"), "got: {html}");
        assert!(html.contains("こんにちは"), "got: {html}");
    }
}
