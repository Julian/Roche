use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
};

use roche_core::{
    html::HtmlSanitizer,
    math::{render_inline_math_html, render_latex_expr_to_mathml, strip_inline_math_delimiters},
};
use url::Url;

use super::{
    code_highlight::{
        CodeHighlighter, can_highlight_code_children, detect_shebang_language,
        extract_language_hint_from_class,
    },
    html_dom::{
        DomElement, DomNode, extract_plain_text_excerpt, has_non_ws_text, parse_html_fragment,
        serialize_nodes,
    },
};

/// Estimates reading time in minutes (at ~230 WPM) from HTML or plain text.
#[must_use]
pub fn estimate_html_reading_minutes(src: &str) -> Option<usize> {
    let mut words = 0usize;
    let mut in_tag = false;
    let mut in_word = false;
    for ch in src.chars() {
        match ch {
            '<' => {
                in_tag = true;
                in_word = false;
            }
            '>' => in_tag = false,
            c if !in_tag => {
                if c.is_whitespace() {
                    in_word = false;
                } else if !in_word {
                    words += 1;
                    in_word = true;
                }
            }
            _ => {}
        }
    }
    if words == 0 { None } else { Some((words / 230).max(1)) }
}

/// Renders a plain-text (or legacy HTML-tagged) summary into safe `<p>...</p>` HTML,
/// typesetting inline LaTeX math and canonical inline formatting while stripping unsafe/block tags.
#[must_use]
pub fn render_summary_paragraphs_html(summary: &str) -> Option<String> {
    let trimmed = summary.trim();
    if trimmed.is_empty() {
        return None;
    }
    let normalized = trimmed.replace("\r\n", "\n").replace('\r', "\n");
    let mut out = String::with_capacity(normalized.len() + 32);
    for para in normalized.split("\n\n").map(str::trim).filter(|p| !p.is_empty()) {
        let rendered = render_inline_math_html(para);
        if rendered.trim().is_empty() {
            continue;
        }
        out.push_str("<p>");
        out.push_str(&rendered);
        out.push_str("</p>\n");
    }
    (!out.is_empty()).then_some(out)
}

fn parse_heading_level(tag_name: &str) -> Option<u8> {
    let bytes = tag_name.as_bytes();
    if bytes.len() == 2 && bytes[0].eq_ignore_ascii_case(&b'h') && (b'1'..=b'6').contains(&bytes[1])
    {
        Some(bytes[1] - b'0')
    } else {
        None
    }
}

const fn heading_tag_for_level(level: u8) -> &'static str {
    match level {
        1 => "h1",
        2 => "h2",
        3 => "h3",
        4 => "h4",
        5 => "h5",
        _ => "h6",
    }
}

fn is_inline_emoji_img(src: &str, alt: &str) -> bool {
    let lower = src.to_ascii_lowercase();
    lower.contains("/images/core/emoji/")
        || lower.contains("/wp-includes/images/smilies/")
        || lower.contains("/wpcom-smileys/")
        || lower.contains("twemoji.maxcdn.com/")
        || lower.contains("/twemoji/")
        || is_footnote_backarrow_emoji(src, alt)
}

fn is_footnote_backarrow_emoji(src: &str, alt: &str) -> bool {
    let trimmed = alt.trim().trim_end_matches(['\u{FE0E}', '\u{FE0F}']);
    if trimmed == "↩" {
        return true;
    }
    let lower = src.to_ascii_lowercase();
    trimmed.is_empty() && (lower.ends_with("/21a9.png") || lower.ends_with("/21a9.svg"))
}

fn is_latex_img_src(src: &str) -> bool {
    src.to_ascii_lowercase().contains("/latex.php")
}

fn is_tracking_pixel_img(src: &str, width: Option<&str>, height: Option<&str>) -> bool {
    let is_tiny = |raw: &str| {
        let trimmed = raw.trim();
        !trimmed.ends_with('%')
            && trimmed
                .trim_end_matches("px")
                .trim_end_matches("PX")
                .trim()
                .parse::<u32>()
                .is_ok_and(|px| px <= 4)
    };
    if width.is_some_and(is_tiny) || height.is_some_and(is_tiny) {
        return true;
    }
    let lower = src.to_ascii_lowercase();
    lower.contains("feeds.feedburner.com/~")
        || lower.contains("/1x1.gif")
        || lower.contains("/pixel.gif")
        || lower.contains("/spacer.gif")
}

fn normalize_title_for_compare(raw: &str) -> String {
    raw.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase()
}

fn strip_duplicate_leading_h1(nodes: &mut Vec<DomNode>, article_title: Option<&str>) {
    let Some(title) = article_title.map(str::trim).filter(|t| !t.is_empty()) else {
        return;
    };
    let Some(first_idx) =
        nodes.iter().position(|n| !matches!(n, DomNode::Text(t) if !has_non_ws_text(t)))
    else {
        return;
    };
    let DomNode::Element(el) = &nodes[first_idx] else {
        return;
    };
    if el.tag != "h1" {
        return;
    }
    let heading_text = extract_plain_text_excerpt(&el.children, 512);
    if normalize_title_for_compare(&strip_inline_math_delimiters(&heading_text))
        == normalize_title_for_compare(&strip_inline_math_delimiters(title))
    {
        nodes.drain(..=first_idx);
    }
}

fn extract_same_page_fragment<'a>(
    href: &'a str,
    article_url: Option<&Url>,
) -> Option<Cow<'a, str>> {
    let trimmed = href.trim();
    let raw_frag: Cow<'_, str> = if let Some(frag) = trimmed.strip_prefix('#') {
        Cow::Borrowed(frag)
    } else {
        let base = article_url?;
        let parsed = Url::parse(trimmed).ok()?;
        let frag = parsed.fragment()?;
        let same_host =
            parsed.host_str().zip(base.host_str()).is_some_and(|(a, b)| a.eq_ignore_ascii_case(b));
        let same_path = parsed.path().trim_end_matches('/') == base.path().trim_end_matches('/');
        if !same_host || !same_path || parsed.query() != base.query() {
            return None;
        }
        Cow::Owned(frag.to_owned())
    };
    (!raw_frag.is_empty()).then_some(raw_frag)
}

fn reciprocal_footnote_candidates(raw_frag: &str) -> Vec<String> {
    let frag = raw_frag.strip_prefix("prose-").unwrap_or(raw_frag);
    if let Some(base) = frag.strip_suffix("-link") {
        return vec![base.to_owned()];
    }
    if let Some(rest) = frag.strip_prefix("footnote_") {
        return vec![format!("identifier_{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("identifier_") {
        return vec![format!("footnote_{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("fnref") {
        return vec![format!("fn{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("fn") {
        return vec![format!("fnref{rest}"), format!("{frag}-link")];
    }
    if let Some(rest) =
        frag.strip_prefix("footnote-anchor-").or_else(|| frag.strip_prefix("footnote-ref-"))
    {
        return vec![format!("footnote-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("footnote-") {
        return vec![
            format!("footnote-anchor-{rest}"),
            format!("footnote-ref-{rest}"),
            format!("{frag}-link"),
        ];
    }
    if let Some(rest) = frag.strip_prefix("cite_note-") {
        return vec![format!("cite_ref-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("cite_ref-") {
        return vec![format!("cite_note-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("noteref-") {
        return vec![format!("note-{rest}")];
    }
    if let Some(rest) = frag.strip_prefix("note-") {
        return vec![format!("noteref-{rest}"), format!("{frag}-link")];
    }
    vec![format!("{frag}-link")]
}

#[derive(Default)]
struct ReaderDomAnalysis {
    min_heading_level: Option<u8>,
    known_ids: HashSet<String>,
    referenced_frags: HashSet<String>,
}

fn analyze_reader_dom(nodes: &[DomNode], article_url: Option<&Url>, out: &mut ReaderDomAnalysis) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if let Some(lvl) = parse_heading_level(&el.tag) {
            out.min_heading_level = Some(out.min_heading_level.map_or(lvl, |cur| cur.min(lvl)));
        }
        if let Some(id) = el.attr("id").map(str::trim).filter(|s| !s.is_empty()) {
            out.known_ids.insert(id.to_owned());
        }
        if el.tag == "a"
            && let Some(href) = el.attr("href")
            && let Some(frag) = extract_same_page_fragment(href, article_url)
        {
            let frag_str = frag.as_ref();
            let norm = frag_str.strip_prefix("prose-").unwrap_or(frag_str);
            if !norm.is_empty() {
                out.referenced_frags.insert(norm.to_owned());
            }
        }
        analyze_reader_dom(&el.children, article_url, out);
    }
}

fn synthesize_paired_footnote_ids(
    referenced_frags: &HashSet<String>,
    known_ids: &mut HashSet<String>,
) -> HashMap<String, String> {
    let mut synthetic_by_href_frag = HashMap::new();
    for frag in referenced_frags {
        for recip in reciprocal_footnote_candidates(frag) {
            let prose_recip = format!("prose-{recip}");
            if referenced_frags.contains(&recip)
                && !known_ids.contains(&recip)
                && !known_ids.contains(&prose_recip)
            {
                known_ids.insert(prose_recip.clone());
                synthetic_by_href_frag.insert(frag.clone(), prose_recip);
                break;
            }
        }
    }
    synthetic_by_href_frag
}

fn resolve_local_prose_fragment<'a>(
    href: &str,
    article_url: Option<&Url>,
    known_ids: &'a HashSet<String>,
) -> Option<&'a str> {
    let raw_frag = extract_same_page_fragment(href, article_url)?;
    let raw_str = raw_frag.as_ref();
    if let Some(exact) = known_ids.get(raw_str) {
        return Some(exact.as_str());
    }
    let stripped = raw_str.strip_prefix("prose-").unwrap_or(raw_str);
    if let Some(exact) = known_ids.get(stripped) {
        return Some(exact.as_str());
    }
    let prefixed = format!("prose-{stripped}");
    known_ids.get(&prefixed).map(String::as_str)
}

struct ReaderHardenState<'a> {
    article_url: Option<&'a Url>,
    heading_shift: u8,
    known_ids: HashSet<String>,
    synthetic_ids: HashMap<String, String>,
    seen_ids: HashSet<String>,
    trim_next_variation_selectors: bool,
    code_highlighter: Option<CodeHighlighter>,
}

fn highlight_pre_code_element(
    code_el: &mut DomElement,
    pre_lang: Option<&str>,
    highlighter: &mut Option<CodeHighlighter>,
) {
    if !can_highlight_code_children(&code_el.children) {
        return;
    }
    let source = code_el.plain_text();
    let Some(lang) = code_el
        .attr("class")
        .and_then(extract_language_hint_from_class)
        .or_else(|| pre_lang.map(str::to_owned))
        .or_else(|| detect_shebang_language(&source).map(str::to_owned))
    else {
        return;
    };
    code_el.set_attr("class", format!("language-{lang}"));
    if let Some(nodes) =
        highlighter.get_or_insert_with(CodeHighlighter::new).highlight_to_dom_nodes(&lang, &source)
    {
        code_el.children = nodes;
    }
}

fn strip_leading_variation_selectors(raw: &mut String) {
    let trimmed_len = raw.trim_start_matches(['\u{FE0E}', '\u{FE0F}']).len();
    let prefix_len = raw.len() - trimmed_len;
    if prefix_len > 0 {
        raw.drain(..prefix_len);
    }
}

fn harden_dom_nodes(nodes: Vec<DomNode>, state: &mut ReaderHardenState<'_>) -> Vec<DomNode> {
    let mut out = Vec::with_capacity(nodes.len());

    for node in nodes {
        match node {
            DomNode::Text(mut raw) => {
                if state.trim_next_variation_selectors {
                    strip_leading_variation_selectors(&mut raw);
                    if !raw.is_empty() {
                        state.trim_next_variation_selectors = false;
                    }
                }
                if !raw.is_empty() {
                    out.push(DomNode::Text(raw));
                }
            }
            DomNode::TrustedRawHtml(raw) => {
                state.trim_next_variation_selectors = false;
                out.push(DomNode::TrustedRawHtml(raw));
            }
            DomNode::Element(el) => {
                state.trim_next_variation_selectors = false;
                if el.tag == "img" {
                    harden_img_element(el, state, &mut out);
                } else if let Some(hardened) = harden_non_img_element(el, state) {
                    out.push(DomNode::Element(hardened));
                }
            }
        }
    }
    out
}

fn harden_img_element(
    mut el: DomElement,
    state: &mut ReaderHardenState<'_>,
    out: &mut Vec<DomNode>,
) {
    let src = el.attr("src").unwrap_or("");
    let alt = el.attr("alt").unwrap_or("");
    let width = el.attr("width");
    let height = el.attr("height");

    if is_latex_img_src(src) && !alt.trim().is_empty() {
        let expr = alt.trim().trim_matches('$').trim();
        let mathml = render_latex_expr_to_mathml(expr, false);
        if !mathml.is_empty() {
            out.push(DomNode::TrustedRawHtml(mathml));
        }
        return;
    }
    if is_inline_emoji_img(src, alt) {
        if is_footnote_backarrow_emoji(src, alt) {
            out.push(DomNode::Text("↩\u{FE0E}".to_owned()));
            state.trim_next_variation_selectors = true;
        } else {
            let trimmed = alt.trim();
            if !trimmed.is_empty() {
                out.push(DomNode::Text(trimmed.to_owned()));
            }
        }
        return;
    }
    if is_tracking_pixel_img(src, width, height) {
        return;
    }
    if let Some(id_val) = el.attr("id").map(str::to_owned)
        && !state.seen_ids.insert(id_val)
    {
        el.remove_attrs(&["id"]);
    }
    if !el.has_attr("alt") {
        el.attrs.push(("alt".to_owned(), String::new()));
    }
    out.push(DomNode::Element(el));
}

fn harden_non_img_element(
    mut el: DomElement,
    state: &mut ReaderHardenState<'_>,
) -> Option<DomElement> {
    let mut inserted_id: Option<String> = None;
    if let Some(id_val) = el.attr("id").map(str::to_owned) {
        if state.seen_ids.insert(id_val.clone()) {
            inserted_id = Some(id_val);
        } else {
            el.remove_attrs(&["id"]);
        }
    }

    el.children = harden_dom_nodes(el.children, state);

    if el.tag == "p"
        && el.children.iter().all(|c| matches!(c, DomNode::Text(t) if !has_non_ws_text(t)))
    {
        if let Some(id) = inserted_id {
            state.seen_ids.remove(&id);
        }
        return None;
    }

    if let Some(lvl) = parse_heading_level(&el.tag) {
        heading_tag_for_level((lvl + state.heading_shift).min(6)).clone_into(&mut el.tag);
    } else if el.tag == "a"
        && !state.known_ids.is_empty()
        && let Some(href) = el.attr("href").map(str::to_owned)
        && let Some(local_id) =
            resolve_local_prose_fragment(&href, state.article_url, &state.known_ids)
                .map(str::to_owned)
    {
        let inject_id = if el.has_attr("id") {
            None
        } else {
            extract_same_page_fragment(&href, state.article_url).and_then(|frag| {
                let frag_str = frag.as_ref();
                let norm = frag_str.strip_prefix("prose-").unwrap_or(frag_str);
                state
                    .synthetic_ids
                    .get(norm)
                    .and_then(|synth| state.seen_ids.insert(synth.clone()).then(|| synth.clone()))
            })
        };
        el.remove_attrs(&["target", "rel"]);
        el.set_attr("href", format!("#{local_id}"));
        if let Some(synth) = inject_id {
            el.attrs.insert(0, ("id".to_owned(), synth));
        }
    } else if el.tag == "pre" {
        if !el.has_attr("tabindex") {
            el.attrs.push(("tabindex".to_owned(), "0".to_owned()));
        }
        let pre_lang = el.attr("class").and_then(extract_language_hint_from_class);
        for child in &mut el.children {
            if let DomNode::Element(code_el) = child
                && code_el.tag == "code"
            {
                highlight_pre_code_element(
                    code_el,
                    pre_lang.as_deref(),
                    &mut state.code_highlighter,
                );
            }
        }
    }

    Some(el)
}

/// Sanitizes untrusted article/board HTML with `ammonia` and applies Roche's reader prose
/// accessibility/privacy hardening in a single atomic pipeline for embedding under the Reader's
/// `<h2>` title:
///
/// - Strips a duplicate leading `<h1>` when it repeats the article title.
/// - Replaces WordPress/Twemoji emoji `<img>` tags with Unicode `alt` text, converts `latex.php`
///   math images into native presentation `MathML` (`<math>`), and strips tracking pixels.
/// - Drops empty `<p></p>` blocks, deduplicates `id` attributes, and rewires in-page footnote
///   links (`#fn1` / `<article-url>#fn1`) to matching `#prose-...` targets inside the article.
/// - Dynamically demotes headings from the highest heading level present so top article
///   headings land on `<h3>` (and subheadings on `<h4>`/`<h5>`, capped at `<h6>`), preserving
///   a single `<h1>` and a clean prose heading hierarchy without skipping levels.
/// - Ensures `<pre>` blocks carry `tabindex="0"` for keyboard scrolling.
/// - Ensures `<img>` tags without an `alt` attribute default to `alt=""`.
#[must_use]
pub fn sanitize_and_harden_reader_html(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    let cleaned = HtmlSanitizer::clean_with_base(raw_html, article_url);
    harden_reader_prose_html_with_context(&cleaned, article_url, article_title)
}

#[must_use]
fn harden_reader_prose_html_with_context(
    clean_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    let mut nodes = parse_html_fragment(clean_html);
    strip_duplicate_leading_h1(&mut nodes, article_title);

    let mut analysis = ReaderDomAnalysis::default();
    analyze_reader_dom(&nodes, article_url, &mut analysis);
    let heading_shift = analysis.min_heading_level.map_or(0, |min_lvl| 3u8.saturating_sub(min_lvl));
    let synthetic_ids =
        synthesize_paired_footnote_ids(&analysis.referenced_frags, &mut analysis.known_ids);

    let mut state = ReaderHardenState {
        article_url,
        heading_shift,
        known_ids: analysis.known_ids,
        synthetic_ids,
        seen_ids: HashSet::new(),
        trim_next_variation_selectors: false,
        code_highlighter: None,
    };
    let hardened = harden_dom_nodes(nodes, &mut state);
    let mut out = String::with_capacity(clean_html.len() + 64);
    serialize_nodes(&hardened, &mut out);
    out
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn harden_reader_prose_demotes_headings_and_adds_a11y_attrs() {
        let html =
            "<h1>Top</h1><h2>Sub</h2><pre><code>x</code></pre><img src=\"https://a.test/1.png\">";
        let out = harden_reader_prose_html_with_context(html, None, None);
        assert!(out.contains("<h3>Top</h3>"));
        assert!(out.contains("<h4>Sub</h4>"));
        assert!(out.contains("<pre tabindex=\"0\"><code>x</code></pre>"));
        assert!(out.contains("alt=\"\""));
    }

    #[test]
    fn harden_reader_prose_strips_duplicate_h1_and_tracking_pixels() {
        let html = "<h1>Same &amp;&nbsp;Title<br>Subtitle</h1><p id=\"sec1\"></p><p>&nbsp;</p><h2 id=\"sec1\">Body</h2><img src=\"https://feeds.feedburner.com/~r/x\" width=\"1\" height=\"1\">";
        let out = harden_reader_prose_html_with_context(html, None, Some("Same & Title Subtitle"));
        assert!(!out.contains("Same"), "duplicate h1 with <br>/&nbsp; was not stripped: {out}");
        assert!(!out.contains("<p"), "empty paragraphs remained: {out}");
        assert!(!out.contains("feedburner"), "tracking pixel remained: {out}");
        assert!(
            out.contains("<h3 id=\"sec1\">Body</h3>"),
            "dropped empty <p id> poisoned subsequent element id: {out}"
        );
    }

    #[test]
    fn harden_reader_prose_renders_wordpress_latex_images_as_safe_mathml() {
        let html = r#"<p>Prime <img src="https://s0.wp.com/latex.php?latex=p%5Cgeq+17" alt="p\geq 17"> and <img src="https://s0.wp.com/latex.php?latex=x" alt="$\alpha_i + x^{n+1} \in \mathbb{R}$"> and <img src="https://s0.wp.com/latex.php?latex=xss" alt="<script>alert(1)</script>"></p>"#;
        let out = sanitize_and_harden_reader_html(html, None, None);
        assert!(out.contains("<math><mi>p</mi><mo>≥</mo><mn>17</mn></math>"), "got: {out}");
        assert!(out.contains("<msub><mi>α</mi><mi>i</mi></msub>"), "got: {out}");
        assert!(
            out.contains("<msup><mi>x</mi><mrow><mi>n</mi><mo>+</mo><mn>1</mn></mrow></msup>"),
            "got: {out}"
        );
        assert!(out.contains("<mi mathvariant=\"normal\">ℝ</mi>"), "got: {out}");
        assert!(!out.contains("<script>"), "got: {out}");
    }

    #[test]
    fn harden_reader_prose_rewrites_footnotes_dedups_ids_and_escapes_emoji_alt() {
        let article_url = Url::parse("https://blog.example.org/post").unwrap();
        let html = r##"
            <p id="sec-1">See note <a href="https://blog.example.org/post#fn1" target="_blank" rel="noopener noreferrer">1</a> and <img src="https://s.w.org/images/core/emoji/17.0.2/72x72/1f600.png" alt="<evil>">.</p>
            <p id="sec-1">Second para.</p>
            <figure><img id="fig-1" src="https://blog.example.org/a.png" alt="A"><p id="fig-1">Caption</p><img id="fig-1" src="https://blog.example.org/b.png" alt="B"></figure>
            <ol><li id="fn1">Footnote body <a href="#fnref1"><img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩"></a>&#xFE0F;</li></ol>
        "##;
        let out = sanitize_and_harden_reader_html(html, Some(&article_url), None);
        assert_eq!(out.matches("id=\"prose-sec-1\"").count(), 1, "duplicate id leaked: {out}");
        assert_eq!(out.matches("id=\"prose-fig-1\"").count(), 1, "duplicate img id leaked: {out}");
        assert!(out.contains("id=\"prose-fnref1\""), "synthetic footnote id missing: {out}");
        assert!(out.contains("href=\"#prose-fn1\""), "footnote ref not rewritten: {out}");
        assert!(out.contains("href=\"#prose-fnref1\""), "footnote backlink not rewritten: {out}");
        assert!(!out.contains("target=\"_blank\""), "local anchor kept target: {out}");
        assert!(!out.contains("<evil>"), "unescaped emoji alt injected HTML: {out}");
        assert!(out.contains("&lt;evil&gt;"), "escaped emoji alt missing: {out}");
        assert!(out.contains("↩\u{FE0E}"), "footnote backarrow missing: {out}");
        assert!(
            !out.contains('\u{FE0F}') && !out.contains("&#xFE0F;"),
            "trailing emoji variation selector leaked after </a>: {out}"
        );

        // Direct entity-encoded and inside-<a> variation selectors are also stripped.
        let direct = r##"<p><a href="#top"><img src="https://s.w.org/images/core/emoji/21a9.png" alt="↩">&#xFE0F;&#65039;</a>&#xfe0f; tail</p>"##;
        let direct_out = harden_reader_prose_html_with_context(direct, None, None);
        assert!(direct_out.contains("↩\u{FE0E}</a> tail"), "got: {direct_out}");
        assert!(
            !direct_out.contains('\u{FE0F}')
                && !direct_out.contains("&#xFE0F;")
                && !direct_out.contains("&#xfe0f;")
                && !direct_out.contains("&#65039;"),
            "entity variation selector leaked: {direct_out}"
        );
    }

    #[test]
    fn sanitize_and_harden_neutralizes_mathml_and_annotation_xml_mxss_payloads() {
        let article_url = Url::parse("https://blog.example.org/math-mxss").unwrap();
        let payloads = [
            "<math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math>",
            r#"<p class="math-mxss"><math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math></p>"#,
            r#"<math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math>"#,
            r#"<p class="math-mxss"><math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math></p>"#,
        ];
        for payload in payloads {
            let out = sanitize_and_harden_reader_html(payload, Some(&article_url), None);
            let lower = out.to_ascii_lowercase();
            assert!(!lower.contains("onerror"), "onerror survived reader hardening: {out}");
            assert!(!lower.contains("<script"), "script tag survived reader hardening: {out}");
            assert!(!lower.contains("alert("), "script payload survived reader hardening: {out}");
            assert!(
                !lower.contains("annotation-xml"),
                "annotation-xml survived reader hardening: {out}"
            );
        }
    }

    #[test]
    fn sanitize_and_harden_highlights_tagged_and_shebang_code_blocks_and_leaves_untagged_plain() {
        let html = r#"
            <pre class="language-rs"><code>#[derive(Debug)]
fn main() { let x = 42; }</code></pre>
            <div class="language-py highlighter-rouge"><pre><code><span class="k">def</span> <span class="nf">hi</span>(): return "ok"</code></pre></div>
            <pre><code>#!/usr/bin/env bash
echo "hello"</code></pre>
            <pre><code>$ ls -la
plain terminal output without language hint</code></pre>
            <pre><code class="language-js evil-class">const x = "&lt;script&gt;alert(1)&lt;/script&gt;"; --i;</code></pre>
        "#;
        let out = sanitize_and_harden_reader_html(html, None, None);

        // Rust block normalized to language-rust, highlighted, attribute not treated as comment.
        assert!(out.contains("<code class=\"language-rust\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-kw\">fn</span>"), "got: {out}");
        assert!(out.contains("<span class=\"syn-num\">42</span>"), "got: {out}");

        // Wrapper div language-py propagated into stripped-span code block -> language-python.
        assert!(out.contains("<code class=\"language-python\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-kw\">def</span>"), "got: {out}");

        // Shebang block detected as bash and highlighted.
        assert!(out.contains("<code class=\"language-bash\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-str\">\"hello\"</span>"), "got: {out}");

        // Untagged terminal output remains clean plain text inside <code> without any syn-* spans.
        assert!(
            out.contains("<pre tabindex=\"0\"><code>$ ls -la\nplain terminal output without language hint</code></pre>"),
            "untagged block was unexpectedly highlighted: {out}"
        );

        // JS block stripped untrusted class, escaped <script>, did not misclassify --i as comment.
        assert!(out.contains("<code class=\"language-javascript\">"), "got: {out}");
        assert!(!out.contains("evil-class"), "untrusted class survived: {out}");
        assert!(!out.contains("<script>"), "raw <script> leaked: {out}");
        assert!(out.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "got: {out}");
    }

    #[test]
    fn sanitize_and_harden_skips_oversized_code_blocks_safely() {
        let big = format!(
            "<pre><code class=\"language-rust\">let s = \"{}\";</code></pre>",
            "a".repeat(super::super::code_highlight::MAX_HIGHLIGHT_CODE_CHARS + 10)
        );
        let out = sanitize_and_harden_reader_html(&big, None, None);
        assert!(out.contains("<code class=\"language-rust\">let s = \"aaaa"));
        assert!(!out.contains("syn-"), "oversized code block should not be highlighted");
    }

    #[test]
    fn sanitize_and_harden_ignores_natural_language_wrapper_classes_and_allows_shebang() {
        let html = r#"
            <div class="lang-en">
                <pre><code>#!/usr/bin/env bash
echo hi</code></pre>
                <pre><code>plain</code></pre>
            </div>
            <section data-lang="en"><pre><code>still plain</code></pre></section>
        "#;
        let out = sanitize_and_harden_reader_html(html, None, None);

        assert!(
            !out.contains("language-en"),
            "natural-language wrapper leaked onto code block: {out}"
        );
        assert!(
            out.contains("<code class=\"language-bash\">"),
            "shebang highlighting was suppressed by natural-language wrapper: {out}"
        );
        assert!(
            out.contains("<pre tabindex=\"0\"><code>plain</code></pre>"),
            "plain block should stay unhighlighted without language-en: {out}"
        );
        assert!(
            out.contains("<pre tabindex=\"0\"><code>still plain</code></pre>"),
            "section data-lang=en leaked onto plain code block: {out}"
        );
    }

    #[test]
    fn sanitize_and_harden_preserves_links_in_code_blocks_and_is_idempotent() {
        let linked = r#"<pre><code class="language-rust"><a href="https://example.com">fn</a> main() {}</code></pre>"#;
        let out_linked = sanitize_and_harden_reader_html(linked, None, None);
        assert!(
            out_linked.contains("<a href=\"https://example.com/\""),
            "anchor inside <code> was stripped or flattened: {out_linked}"
        );
        assert!(out_linked.contains(">fn</a>"), "anchor text lost: {out_linked}");
        assert!(
            !out_linked.contains("syn-"),
            "code block containing links should not be flattened/re-highlighted: {out_linked}"
        );
        assert_eq!(
            sanitize_and_harden_reader_html(&out_linked, None, None),
            out_linked,
            "linked code block hardening should be idempotent"
        );

        let highlighted =
            r#"<pre><code class="language-rust">fn main() { let x = 42; }</code></pre>"#;
        let once = sanitize_and_harden_reader_html(highlighted, None, None);
        assert!(once.contains("<span class=\"syn-kw\">fn</span>"), "got: {once}");
        let twice = sanitize_and_harden_reader_html(&once, None, None);
        assert_eq!(twice, once, "highlighting should be idempotent on already-highlighted HTML");
    }

    #[test]
    fn strip_duplicate_leading_h1_matches_inline_html_and_math_titles_and_summary_cleans_legacy_html()
     {
        let body = "<h1>Review in <em>Nature</em> of $o(n \\log n)$</h1><p>Article prose.</p>";
        let hardened = sanitize_and_harden_reader_html(
            body,
            None,
            Some("Review in <i>Nature</i> of $o(n \\log n)$"),
        );
        assert!(!hardened.contains("<h1>"), "duplicate h1 was not stripped: {hardened}");
        assert!(hardened.contains("<p>Article prose.</p>"), "prose lost: {hardened}");

        let body_plain_h1 = "<h1>Study of H<sub>2</sub>O in Nature</h1><p>Details.</p>";
        let hardened_plain = sanitize_and_harden_reader_html(
            body_plain_h1,
            None,
            Some("Study of H<sub>2</sub>O in <i>Nature</i>"),
        );
        assert!(
            !hardened_plain.contains("<h1>"),
            "duplicate formatted h1 was not stripped: {hardened_plain}"
        );

        let legacy_summary =
            render_summary_paragraphs_html("<p>In <i>Nature</i>, &alpha;-synuclein is key.</p>");
        assert_eq!(
            legacy_summary.as_deref(),
            Some("<p>In <i>Nature</i>, α-synuclein is key.</p>\n")
        );
        assert_eq!(render_summary_paragraphs_html("<script>evil()</script>"), None);
    }
}
