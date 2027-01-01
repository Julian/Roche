use roche_core::html::{
    dom::DomElement,
    reader::{CodeHighlightHook, sanitize_and_harden_reader_html_with_highlighter},
};
use url::Url;

pub use roche_core::html::reader::{estimate_html_reading_minutes, render_summary_paragraphs_html};

use super::code_highlight::{
    CodeHighlighter, can_highlight_code_children, detect_shebang_language,
    extract_language_hint_from_class,
};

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

/// Runs `f` with a lazily initialized server-side `CodeHighlightHook` backed by Roche's
/// `CodeHighlighter`, shared between web article hardening and EPUB chapter rendering.
pub fn with_code_highlighter<R>(f: impl FnOnce(CodeHighlightHook<'_>) -> R) -> R {
    let mut code_highlighter: Option<CodeHighlighter> = None;
    let mut hook = |code_el: &mut DomElement, pre_lang: Option<&str>| {
        highlight_pre_code_element(code_el, pre_lang, &mut code_highlighter);
    };
    f(&mut hook)
}

/// Sanitizes untrusted article/board HTML with `ammonia`, applies Roche's shared reader prose
/// accessibility/privacy hardening from `roche-core`, and syntax-highlights `<pre><code>` blocks
/// with `CodeHighlighter`.
#[must_use]
pub fn sanitize_and_harden_reader_html(
    raw_html: &str,
    article_url: Option<&Url>,
    article_title: Option<&str>,
) -> String {
    with_code_highlighter(|hook| {
        sanitize_and_harden_reader_html_with_highlighter(raw_html, article_url, article_title, hook)
    })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn harden_reader_prose_demotes_headings_and_adds_a11y_attrs() {
        let html =
            "<h1>Top</h1><h2>Sub</h2><pre><code>x</code></pre><img src=\"https://a.test/1.png\">";
        let out = sanitize_and_harden_reader_html(html, None, None);
        assert!(out.contains("<h3>Top</h3>"));
        assert!(out.contains("<h4>Sub</h4>"));
        assert!(out.contains("<pre tabindex=\"0\"><code>x</code></pre>"));
        assert!(out.contains("alt=\"\""));
    }

    #[test]
    fn harden_reader_prose_strips_duplicate_h1_and_tracking_pixels() {
        let html = "<h1>Same &amp;&nbsp;Title<br>Subtitle</h1><p id=\"sec1\"></p><p>&nbsp;</p><h2 id=\"sec1\">Body</h2><img src=\"https://feeds.feedburner.com/~r/x\" width=\"1\" height=\"1\">";
        let out = sanitize_and_harden_reader_html(html, None, Some("Same & Title Subtitle"));
        assert!(!out.contains("Same"), "duplicate h1 with <br>/&nbsp; was not stripped: {out}");
        assert!(!out.contains("<p"), "empty paragraphs remained: {out}");
        assert!(!out.contains("feedburner"), "tracking pixel remained: {out}");
        assert!(
            out.contains("<h3 id=\"prose-sec1\">Body</h3>"),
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

        let direct = r##"<p><a href="#top"><img src="https://s.w.org/images/core/emoji/21a9.png" alt="↩">&#xFE0F;&#65039;</a>&#xfe0f; tail</p>"##;
        let direct_out = sanitize_and_harden_reader_html(direct, None, None);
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

        assert!(out.contains("<code class=\"language-rust\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-kw\">fn</span>"), "got: {out}");
        assert!(out.contains("<span class=\"syn-num\">42</span>"), "got: {out}");
        assert!(out.contains("<code class=\"language-python\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-kw\">def</span>"), "got: {out}");
        assert!(out.contains("<code class=\"language-bash\">"), "got: {out}");
        assert!(out.contains("<span class=\"syn-str\">\"hello\"</span>"), "got: {out}");
        assert!(
            out.contains("<pre tabindex=\"0\"><code>$ ls -la\nplain terminal output without language hint</code></pre>"),
            "untagged block was unexpectedly highlighted: {out}"
        );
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

    #[test]
    fn sanitize_and_harden_reflows_legacy_pre_wrapped_plaintext_article() {
        let legacy_pre_article = r"<pre><tt>
<h2>STARING INTO THE SINGULARITY</h2>

<i>If computing  power doubles  every two  years, what  happens when  computers are
doing the research?

Computing power doubles every two years.</i>

<h3>The End of History</h3>

It began four billion years ago in a  pool of muck, when a molecule made a  copy
of itself and so became the ultimate ancestor of all earthly life.
</tt></pre>";
        let out = sanitize_and_harden_reader_html(legacy_pre_article, None, None);
        assert!(!out.contains("<pre"), "legacy prose pre was not reflowed: {out}");
        assert!(!out.contains("<tt"), "legacy tt wrapper survived: {out}");
        assert!(out.contains("<h3>STARING INTO THE SINGULARITY</h3>"), "got: {out}");
        assert!(out.contains("<h4>The End of History</h4>"), "got: {out}");
        assert!(
            out.contains("<p><i>If computing power doubles every two years, what happens when computers are doing the research?</i></p>"),
            "got: {out}"
        );
        assert!(
            out.contains("<p>It began four billion years ago in a pool of muck, when a molecule made a copy of itself and so became the ultimate ancestor of all earthly life.</p>"),
            "got: {out}"
        );
    }
}
