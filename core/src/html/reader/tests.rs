#![expect(clippy::unwrap_used)]

use std::time::Instant;

use url::Url;

use super::{
    ArticleBlock, apply_mark_background_hex, estimate_html_reading_minutes,
    harden_reader_prose_html_with_context, normalize_title_for_comparison,
    parse_html_article_document, prepare_inline_html_for_compose,
    preprocess::has_visible_html_text, render_summary_paragraphs_html, resolve_safe_anchor_href,
    sanitize_and_harden_reader_html, sanitize_and_harden_reader_html_with_highlighter,
    strip_inline_html_to_plain_text,
};
use crate::html::dom::DomNode;

#[test]
fn reading_minutes_uses_230_wpm_and_ignores_inequalities_as_tags() {
    assert_eq!(estimate_html_reading_minutes(""), None);
    assert_eq!(estimate_html_reading_minutes("   \n\t "), None);
    assert_eq!(estimate_html_reading_minutes("<p>   </p><br/>"), None);
    assert_eq!(estimate_html_reading_minutes("<p>Hello <b>world</b></p>"), Some(1));

    let math_plain = format!("if x < 5 {}then y > 10", "word ".repeat(540));
    // 548 words / 230 WPM = 2m (must NOT swallow the 540 words between `<` and `>`).
    assert_eq!(estimate_html_reading_minutes(&math_plain), Some(2));

    let long_html = format!("<p>{}</p>", "word ".repeat(690));
    assert_eq!(estimate_html_reading_minutes(&long_html), Some(3));

    // Quoted `>` inside HTML tag attribute must not count as extra words.
    assert_eq!(estimate_html_reading_minutes(r#"<a title="1 > 0">Hello</a>"#), Some(1));
}

#[test]
fn summary_paragraphs_renders_inline_math_and_strips_scripts() {
    let legacy =
        render_summary_paragraphs_html("<p>In <i>Nature</i>, &alpha;-synuclein is key.</p>");
    assert_eq!(legacy.as_deref(), Some("<p>In <i>Nature</i>, α-synuclein is key.</p>\n"));
    assert_eq!(render_summary_paragraphs_html("<script>evil()</script>"), None);
    assert_eq!(render_summary_paragraphs_html("   "), None);
}

#[test]
fn server_hardening_demotes_headings_strips_duplicate_h1_and_invokes_highlighter() {
    let html = "<h1>Same &amp;&nbsp;Title<br>Subtitle</h1><p id=\"sec1\"></p><p>&nbsp;</p><h2 id=\"sec1\">Body</h2><pre class=\"language-rust\"><code>fn main() {}</code></pre><img src=\"https://a.test/1.png\"><img src=\"https://feeds.feedburner.com/~r/x\" width=\"1\" height=\"1\">";
    let mut highlighted_langs = Vec::new();
    let out = sanitize_and_harden_reader_html_with_highlighter(
        html,
        None,
        Some("Same & Title Subtitle"),
        &mut |code_el, pre_lang| {
            highlighted_langs.push(
                code_el.attr("class").map(str::to_owned).or_else(|| pre_lang.map(str::to_owned)),
            );
            code_el.children = vec![DomNode::Text("HIGHLIGHTED".to_owned())];
        },
    );
    assert!(!out.contains("Same"), "duplicate h1 survived: {out}");
    assert!(!out.contains("<p>") && !out.contains("<p "), "empty paragraphs remained: {out}");
    assert!(!out.contains("feedburner"), "tracking pixel remained: {out}");
    assert!(out.contains("<h3 id=\"prose-sec1\">Body</h3>"), "got: {out}");
    assert!(
        out.contains("<pre tabindex=\"0\"><code class=\"language-rust\">HIGHLIGHTED</code></pre>"),
        "got: {out}"
    );
    assert!(out.contains("alt=\"\""), "got: {out}");
    assert_eq!(highlighted_langs, vec![Some("language-rust".to_owned())]);

    let hardened = harden_reader_prose_html_with_context(
        "<h1>Top</h1><h2>Sub</h2><pre><code>x</code></pre><img src=\"https://a.test/1.png\">",
        None,
        None,
    );
    assert!(hardened.contains("<h3>Top</h3>"));
    assert!(hardened.contains("<h4>Sub</h4>"));
    assert!(hardened.contains("<pre tabindex=\"0\"><code>x</code></pre>"));
    assert!(hardened.contains("alt=\"\""));
}

#[test]
fn server_hardening_rewrites_footnotes_latex_and_emojis() {
    let article_url = Url::parse("https://blog.example.org/post").unwrap();
    let html = r##"
        <p id="sec-1">See note <a href="https://blog.example.org/post#fn1" target="_blank" rel="noopener noreferrer">1</a> and <img src="https://s0.wp.com/latex.php?latex=p" alt="p\geq 17"> and <img src="https://s.w.org/images/core/emoji/17.0.2/72x72/1f600.png" alt="<evil>">.</p>
        <p id="sec-1">Second para.</p>
        <ol><li id="fn1">Footnote body <a href="#fnref1"><img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩"></a>&#xFE0F;</li></ol>
    "##;
    let out = sanitize_and_harden_reader_html(html, Some(&article_url), None);
    assert_eq!(out.matches("id=\"prose-sec-1\"").count(), 1, "got: {out}");
    assert!(out.contains("id=\"prose-fnref1\""), "got: {out}");
    assert!(out.contains("href=\"#prose-fn1\""), "got: {out}");
    assert!(out.contains("href=\"#prose-fnref1\""), "got: {out}");
    assert!(out.contains("<math><mi>p</mi><mo>≥</mo><mn>17</mn></math>"), "got: {out}");
    assert!(out.contains("&lt;evil&gt;"), "got: {out}");
    assert!(out.contains("↩\u{FE0E}"), "got: {out}");
    assert!(!out.contains('\u{FE0F}'), "got: {out}");
    assert!(!out.contains("noopener"), "local footnotes should not carry rel: {out}");

    // Spoofed `syn-*` classes outside highlighter output must never survive the 2-pass pipeline,
    // and external links must always retain `rel="noopener noreferrer"`.
    let spoofed = concat!(
        r#"<p><span class="syn-kw">fake</span> <a href="https://example.org/ext">ext</a></p>"#,
        r#"<math><mtext><span class="syn-kw">math-fake</span></mtext></math>"#,
    );
    let hardened_spoof =
        sanitize_and_harden_reader_html_with_highlighter(spoofed, None, None, &mut |_, _| {});
    assert!(!hardened_spoof.contains("syn-kw"), "spoofed syn-kw survived: {hardened_spoof}");
    assert!(
        hardened_spoof.contains(r#"href="https://example.org/ext" rel="noopener noreferrer""#),
        "external link missing rel: {hardened_spoof}"
    );
}

#[test]
fn server_hardening_two_pass_security_and_dom_parity() {
    let article_url = Url::parse("https://blog.example.org/post").unwrap();

    // 1. Unresolved `#fragment` links (including non-`prose-` host DOM IDs and dangling
    //    `#prose-*` anchors) must resolve against `article_url` with `rel="noopener noreferrer"`.
    let frag_html = r##"<p><a href="#comments">Comments</a> <a href="#roche-up-next-drawer">Drawer</a> <a href="#prose-missing">Missing</a></p>"##;
    let frag_out = sanitize_and_harden_reader_html(frag_html, Some(&article_url), None);
    assert!(
        frag_out
            .contains(r#"href="https://blog.example.org/post#comments" rel="noopener noreferrer""#),
        "unresolved #comments leaked bare fragment: {frag_out}"
    );
    assert!(
        frag_out.contains(
            r#"href="https://blog.example.org/post#roche-up-next-drawer" rel="noopener noreferrer""#
        ),
        "host DOM ID #roche-up-next-drawer leaked bare fragment: {frag_out}"
    );
    assert!(
        frag_out.contains(
            r#"href="https://blog.example.org/post#prose-missing" rel="noopener noreferrer""#
        ),
        "dangling #prose-missing leaked bare fragment: {frag_out}"
    );
    assert!(!frag_out.contains(r##"href="#comments""##), "got: {frag_out}");
    assert!(!frag_out.contains(r##"href="#roche-up-next-drawer""##), "got: {frag_out}");

    // Non-public `article_url` is rejected consistently across Pass 1 and Pass 2.
    let loopback_url = Url::parse("http://127.0.0.1/post").unwrap();
    let loopback_out = sanitize_and_harden_reader_html(
        r##"<p><a href="#comments">Comments</a></p>"##,
        Some(&loopback_url),
        None,
    );
    assert!(!loopback_out.contains("127.0.0.1"), "loopback base leaked: {loopback_out}");

    // 2. Untrusted `<pre tabindex="-1">` / `<pre tabindex="2">` is normalized to `tabindex="0"`.
    let pre_out = sanitize_and_harden_reader_html(
        r#"<pre tabindex="-1"><code>a</code></pre><pre tabindex="2"><code>b</code></pre>"#,
        None,
        None,
    );
    assert_eq!(pre_out.matches(r#"<pre tabindex="0">"#).count(), 2, "got: {pre_out}");

    // 3. Disallowed tags stripped/unwrapped before Pass 1 cannot corrupt ID dedup, footnote
    //    rewiring, duplicate leading `<h1>` stripping, or empty `<p>` pruning.
    let id_collision = sanitize_and_harden_reader_html(
        r#"<form id="fn1"></form><p id="fn1">Real note</p>"#,
        None,
        None,
    );
    assert!(
        id_collision.contains(r#"<p id="prose-fn1">Real note</p>"#),
        "disallowed <form id=fn1> stole id from <p>: {id_collision}"
    );

    let dangling_footnote = sanitize_and_harden_reader_html(
        r##"<p><a href="#fn1">1</a></p><section id="fn1">Note</section>"##,
        Some(&article_url),
        None,
    );
    assert!(
        !dangling_footnote.contains(r##"href="#prose-fn1""##),
        "disallowed <section id=fn1> caused dangling #prose-fn1 rewire: {dangling_footnote}"
    );
    assert!(
        dangling_footnote
            .contains(r#"href="https://blog.example.org/post#fn1" rel="noopener noreferrer""#),
        "expected external resolution for stripped target: {dangling_footnote}"
    );

    let wrapped_h1 = sanitize_and_harden_reader_html(
        "<section><h1>Article Title</h1><p>Body</p></section>",
        None,
        Some("Article Title"),
    );
    assert!(!wrapped_h1.contains("Article Title"), "wrapped duplicate h1 survived: {wrapped_h1}");
    assert!(wrapped_h1.contains("<p>Body</p>"), "got: {wrapped_h1}");

    let hidden_input_p =
        sanitize_and_harden_reader_html(r#"<p><input type="hidden"></p><p>Keep</p>"#, None, None);
    assert_eq!(
        hidden_input_p.matches("<p>").count(),
        1,
        "empty <p><input></p> survived: {hidden_input_p}"
    );
    assert!(hidden_input_p.contains("<p>Keep</p>"), "got: {hidden_input_p}");
}

#[test]
fn ast_normalizes_inline_tags_headings_tables_and_caps() {
    let html = concat!(
        "<h2>Using <code>cargo</code> &amp; <var>x</var></h2>",
        "<p>Press <kbd>Ctrl+C</kbd> to see <samp>ok</samp> and <code>done</code>.</p>",
        "<pre><code>fn keep_raw() {}</code></pre>",
        "<table><thead><tr><th>Metric</th><th>Description</th></tr></thead>",
        "<tbody><tr><td><code>p99</code></td>",
        "<td>Short<br/>Much longer second line value</td></tr></tbody></table>",
    );
    let doc = parse_html_article_document(html, Some("https://example.com/post"), None);
    assert_eq!(doc.outline_headings, vec!["Using cargo & x"]);
    assert_eq!(doc.ordered_heading_block_indices, vec![0]);

    assert_eq!(
        doc.blocks[0],
        ArticleBlock::Heading {
            level: 2,
            html: "Using <tt>cargo</tt> &amp; <em>x</em>".to_owned(),
            plain_text: "Using cargo & x".to_owned(),
        }
    );
    assert_eq!(
        doc.blocks[1],
        ArticleBlock::Paragraph {
            html: "Press <tt>Ctrl+C</tt> to see <tt>ok</tt> and <tt>done</tt>.".to_owned(),
        }
    );
    assert_eq!(doc.blocks[2], ArticleBlock::CodeBlock { code: "fn keep_raw() {}".to_owned() });
    assert_eq!(
        doc.blocks[3],
        ArticleBlock::TableBlock {
            headers: vec!["Metric".to_owned(), "Description".to_owned()],
            rows: vec![vec![
                "<tt>p99</tt>".to_owned(),
                "Short<br/>Much longer second line value".to_owned(),
            ]],
            column_max_chars: vec![6, 29],
        }
    );

    let mut wide_row = String::new();
    for i in 1..=40 {
        use std::fmt::Write as _;
        let _ = write!(wide_row, "<td>c{i}</td>");
    }
    let many_rows = format!("<tr>{wide_row}</tr>").repeat(250);
    let capped_doc = parse_html_article_document(
        &format!("<table><tbody>{many_rows}</tbody></table>"),
        None,
        None,
    );
    let ArticleBlock::TableBlock { rows, column_max_chars, .. } = &capped_doc.blocks[0] else {
        panic!("expected table block");
    };
    assert_eq!(rows.len(), 200);
    assert_eq!(rows[0].len(), 24);
    assert_eq!(column_max_chars.len(), 24);

    let norm_table_doc = parse_html_article_document(
        "<table><tbody><tr><td><p>First</p><p>Second</p></td><td><figure><figcaption>Very long stripped caption</figcaption></figure>OK</td></tr></tbody></table>",
        None,
        None,
    );
    let ArticleBlock::TableBlock { column_max_chars: norm_cols, .. } = &norm_table_doc.blocks[0]
    else {
        panic!("expected table block");
    };
    assert_eq!(norm_cols, &vec![6, 2]);
}

#[test]
fn ast_extracts_figures_inline_images_and_skips_tracking_pixels() {
    let base = "https://dark.ronacher.eu/2026/10/31/golden-age/";
    let html = concat!(
        r#"<figure><img src="/static/images/circus.jpg" alt="Circus show" width="1024" height="579">"#,
        r#"<figcaption>The Halloween <a href="https://dark.ronacher.eu">circus</a> show.</figcaption></figure>"#,
        r#"<p><a href="https://minimaxir.com/full.png"><img src="costpertask.png" alt="Chart"></a> "#,
        r#"Model quality vs cost-per-task.</p>"#,
        r#"<p><img src="https://example.com/pixel.gif" width="1" height="1">"#,
        r#"<img src="https://example.com/icon.svg">Visible paragraph</p>"#,
    );
    let doc = parse_html_article_document(html, Some(base), None);
    assert_eq!(doc.blocks.len(), 4);
    assert_eq!(
        doc.blocks[0],
        ArticleBlock::ImageBlock {
            url: "https://dark.ronacher.eu/static/images/circus.jpg".to_owned(),
            alt: Some("Circus show".to_owned()),
            caption_html: Some(
                r#"The Halloween <a href="https://dark.ronacher.eu">circus</a> show."#.to_owned()
            ),
            caption_plain_text: Some("The Halloween circus show.".to_owned()),
            width: Some(1024),
            height: Some(579),
            link_url: None,
            is_video_embed: false,
        }
    );
    assert_eq!(
        doc.blocks[1],
        ArticleBlock::ImageBlock {
            url: "https://dark.ronacher.eu/2026/10/31/golden-age/costpertask.png".to_owned(),
            alt: Some("Chart".to_owned()),
            caption_html: None,
            caption_plain_text: None,
            width: None,
            height: None,
            link_url: None,
            is_video_embed: false,
        }
    );
    assert_eq!(
        doc.blocks[2],
        ArticleBlock::Paragraph { html: "Model quality vs cost-per-task.".to_owned() }
    );
    assert_eq!(doc.blocks[3], ArticleBlock::Paragraph { html: "Visible paragraph".to_owned() });
}

#[test]
fn ast_handles_blockquotes_lists_line_tables_details_and_dl() {
    let rich = concat!(
        r#"<p>Assume <img src="https://s0.wp.com/latex.php?latex=p%5Cgeq+17" alt="p\geq 17">"#,
        r#" and smile <img src="https://s0.wp.com/wp-content/mu-plugins/wpcom-smileys/twemoji/2/svg/1f61b.svg" alt="😛">.</p>"#,
        r#"<ol><li><img src="https://s0.wp.com/wp-content/mu-plugins/wpcom-smileys/twemoji/2/svg/1f389.svg" alt="🎉"> "#,
        r##"<a href="#identifier_0_3289"><img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩">︎</a></li></ol>"##,
        "<ul><li>Outer 1<ul><li>Nested 1a</li><li>Nested 1b</li></ul></li><li>Outer 2</li></ul>",
        "<table><tbody><tr><td><pre>1\n2</pre></td><td><pre><code>val x = 1\nval y = 2</code></pre></td></tr></tbody></table>",
        "<details><summary>More</summary><p>Inside</p></details>",
        "<ul><b><li>Bold item</li></b></ul>",
        "<dl><dt>Term</dt><dd>Definition</dd></dl>",
        "<blockquote><p>Before code</p><pre><code>val a = 1</code></pre><p>After code</p><cite>Author</cite></blockquote>",
    );
    let doc = parse_html_article_document(rich, None, None);
    assert_eq!(
        doc.blocks[0],
        ArticleBlock::Paragraph { html: "Assume <i>p</i> ≥ 17 and smile 😛.".to_owned() }
    );
    assert_eq!(
        doc.blocks[1],
        ArticleBlock::ListBlock {
            ordered: true,
            items_html: vec!["🎉".to_owned()],
            start_index: 1,
        }
    );
    assert_eq!(
        doc.blocks[2],
        ArticleBlock::ListBlock {
            ordered: false,
            items_html: vec![
                "Outer 1<br/>&nbsp;&nbsp;◦ Nested 1a<br/>&nbsp;&nbsp;◦ Nested 1b".to_owned(),
                "Outer 2".to_owned(),
            ],
            start_index: 1,
        }
    );
    assert_eq!(doc.blocks[3], ArticleBlock::CodeBlock { code: "val x = 1\nval y = 2".to_owned() });
    assert_eq!(
        doc.blocks[4],
        ArticleBlock::Paragraph { html: "<strong>▾ More</strong>".to_owned() }
    );
    assert_eq!(doc.blocks[5], ArticleBlock::Paragraph { html: "Inside".to_owned() });
    assert_eq!(
        doc.blocks[6],
        ArticleBlock::ListBlock {
            ordered: false,
            items_html: vec!["<b>Bold item</b>".to_owned()],
            start_index: 1,
        }
    );
    assert_eq!(
        doc.blocks[7],
        ArticleBlock::Paragraph { html: "<strong>Term</strong><br/>Definition".to_owned() }
    );
    assert_eq!(
        doc.blocks[8],
        ArticleBlock::Blockquote { html: "Before code".to_owned(), attribution_html: None }
    );
    assert_eq!(doc.blocks[9], ArticleBlock::CodeBlock { code: "val a = 1".to_owned() });
    assert_eq!(
        doc.blocks[10],
        ArticleBlock::Blockquote {
            html: "After code".to_owned(),
            attribution_html: Some("Author".to_owned()),
        }
    );
}

#[test]
fn ast_separates_blockquote_attributions_and_strips_hidden_containers() {
    let quotes = concat!(
        "<blockquote>\n<p>Quote body.</p>\n<cite>Author, <em>Work</em></cite></blockquote>",
        r#"<figure><blockquote>Agents rock.</blockquote><figcaption>— <a href="https://x.com/yc">YC</a></figcaption></figure>"#,
        "<blockquote><p>Line.</p><p>— Tagore</p></blockquote>",
        "<blockquote><p>I watched <cite>Voyager</cite> last night.</p></blockquote>",
    );
    let doc = parse_html_article_document(quotes, None, None);
    assert_eq!(doc.blocks.len(), 4);
    assert_eq!(
        doc.blocks[0],
        ArticleBlock::Blockquote {
            html: "Quote body.".to_owned(),
            attribution_html: Some("Author, <em>Work</em>".to_owned()),
        }
    );
    assert_eq!(
        doc.blocks[1],
        ArticleBlock::Blockquote {
            html: "Agents rock.".to_owned(),
            attribution_html: Some(r#"— <a href="https://x.com/yc">YC</a>"#.to_owned()),
        }
    );
    assert_eq!(
        doc.blocks[2],
        ArticleBlock::Blockquote {
            html: "Line.".to_owned(),
            attribution_html: Some("— Tagore".to_owned()),
        }
    );
    assert_eq!(
        doc.blocks[3],
        ArticleBlock::Blockquote {
            html: "I watched <cite>Voyager</cite> last night.".to_owned(),
            attribution_html: None,
        }
    );

    let hidden = concat!(
        "<p>Visible</p>",
        "<noscript><p>Hidden noscript</p></noscript>",
        "<template><p>Hidden template</p></template>",
        "<object data='x'>Hidden object</object><embed src='y'/>",
        r#"<p><img class="hidden" src="https://example.org/h1.png" alt="h1">"#,
        r#"<img style="display:none" src="https://example.org/h2.png" alt="h2"></p>"#,
        r#"<p><img class="latex" src="https://example.org/eq.png" alt="a &lt; b &amp; c &gt; d"></p>"#,
    );
    let cleaned_doc = parse_html_article_document(hidden, Some("https://example.org"), None);
    assert_eq!(cleaned_doc.blocks.len(), 2);
    assert_eq!(cleaned_doc.blocks[0], ArticleBlock::Paragraph { html: "Visible".to_owned() });
    assert_eq!(
        cleaned_doc.blocks[1],
        ArticleBlock::Paragraph {
            html: "<i>a</i>&lt;<i>b</i>&amp;<i>c</i>&gt;<i>d</i>".to_owned()
        }
    );
}

#[test]
fn ast_strips_duplicate_h1_shifts_anchors_and_synthesizes_legacy_footnotes() {
    let base = "https://proofsandprompts.com/2026/11/22/a-mathematical-community/";
    let html = format!(
        concat!(
            "<h1>A mathematical community?</h1>",
            r#"<p class="author-line"><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a></p>"#,
            "<p>She said <q>hello</q> with <ins>added</ins>, <dfn>lemma</dfn>, <mark>key</mark>, ",
            r#"and note<sup><a id="prose-fn-1-link" href="{base}#prose-fn-1">1</a></sup>.</p>"#,
            "<h2>1. Section</h2>",
            r#"<ol><li id="prose-fn-1">Footnote text "#,
            r#"<a href="{base}#prose-fn-1-link"><img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩">︎</a></li></ol>"#,
        ),
        base = base,
    );
    let doc = parse_html_article_document(&html, Some(base), Some("A mathematical community?"));
    assert_eq!(doc.outline_headings, vec!["1. Section"]);
    assert_eq!(doc.ordered_heading_block_indices, vec![2]);
    assert_eq!(doc.anchor_block_indices.get("prose-fn-1-link"), Some(&1));
    assert_eq!(doc.anchor_block_indices.get("prose-fn-1"), Some(&3));

    let ArticleBlock::Paragraph { html: byline_html } = &doc.blocks[0] else {
        panic!("expected byline paragraph");
    };
    assert!(
        byline_html
            .contains(r#"<em><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a></em>"#),
        "got: {byline_html}"
    );
    let ArticleBlock::Paragraph { html: body_html } = &doc.blocks[1] else {
        panic!("expected body paragraph");
    };
    assert!(body_html.contains("“hello”") && body_html.contains("<u>added</u>"));
    assert!(body_html.contains("<em>lemma</em>") && body_html.contains("<mark>key</mark>"));
    assert!(
        body_html.contains(r##"<sup><a id="prose-fn-1-link" href="#prose-fn-1">1</a></sup>"##),
        "got: {body_html}"
    );
    assert_eq!(
        doc.blocks[3],
        ArticleBlock::ListBlock {
            ordered: true,
            items_html: vec![r##"Footnote text <a href="#prose-fn-1-link">↩︎</a>"##.to_owned()],
            start_index: 1,
        }
    );

    let legacy = format!(
        concat!(
            r#"<p>See note<sup><a href="{base}#3f6c1a52-8d4e">1</a></sup>.</p>"#,
            "<p>Middle paragraph.</p>",
            r#"<ol><li>Source <a href="{base}#3f6c1a52-8d4e-link">"#,
            r#"<img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩">︎</a></li></ol>"#,
        ),
        base = base,
    );
    let legacy_doc = parse_html_article_document(&legacy, Some(base), None);
    assert_eq!(legacy_doc.anchor_block_indices.get("prose-3f6c1a52-8d4e-link"), Some(&0));
    assert_eq!(legacy_doc.anchor_block_indices.get("prose-3f6c1a52-8d4e"), Some(&2));
    let ArticleBlock::Paragraph { html: legacy_body } = &legacy_doc.blocks[0] else {
        panic!("expected paragraph");
    };
    assert!(
        legacy_body
            .contains(r##"<a href="#prose-3f6c1a52-8d4e" id="prose-3f6c1a52-8d4e-link">1</a>"##),
        "got: {legacy_body}"
    );
    assert_eq!(
        legacy_doc.blocks[2],
        ArticleBlock::ListBlock {
            ordered: true,
            items_html: vec![r##"Source <a href="#prose-3f6c1a52-8d4e-link">↩︎</a>"##.to_owned(),],
            start_index: 1,
        }
    );
}

#[test]
fn inline_compose_helpers_and_safe_anchors() {
    assert_eq!(
        apply_mark_background_hex("<mark>key</mark>", "#3D3424"),
        r#"<span style="background-color:#3D3424">key</span>"#
    );
    assert_eq!(
        prepare_inline_html_for_compose(
            "<ins>ins</ins> <q>q</q> <dfn>def</dfn> <mark>hi</mark>",
            None,
            Some("#E8D8B8"),
        ),
        r#"<u>ins</u> “q” <em>def</em> <span style="background-color:#E8D8B8">hi</span>"#
    );
    assert_eq!(
        prepare_inline_html_for_compose(
            "Run <code>cargo test</code> with <kbd>Ctrl+C</kbd> for <var>x</var>",
            None,
            None,
        ),
        "Run <tt>cargo test</tt> with <tt>Ctrl+C</tt> for <em>x</em>"
    );

    assert_eq!(
        resolve_safe_anchor_href("/2026/other-post", Some("https://blog.example.com/posts/intro"))
            .as_deref(),
        Some("https://blog.example.com/2026/other-post")
    );
    assert_eq!(
        resolve_safe_anchor_href("part-2.html", Some("https://blog.example.com/posts/intro"))
            .as_deref(),
        Some("https://blog.example.com/posts/part-2.html")
    );
    assert_eq!(
        resolve_safe_anchor_href("https://example.com", None).as_deref(),
        Some("https://example.com")
    );
    assert_eq!(
        resolve_safe_anchor_href("mailto:editor@example.com", Some("https://blog.example.com"))
            .as_deref(),
        Some("mailto:editor@example.com")
    );
    assert_eq!(
        resolve_safe_anchor_href("javascript:alert(1)", Some("https://blog.example.com")),
        None
    );
    assert_eq!(resolve_safe_anchor_href("/relative/only", None), None);

    assert_eq!(
        strip_inline_html_to_plain_text("Figure <strong>2</strong> &amp; notes"),
        "Figure 2 & notes"
    );
    assert_eq!(strip_inline_html_to_plain_text("  Plain\u{00A0}text  "), "Plain text");
}

#[test]
fn visible_html_title_normalization_mathml_and_video_embeds() {
    assert!(!has_visible_html_text(""));
    assert!(!has_visible_html_text("<br/><br/>"));
    assert!(!has_visible_html_text("<em>&nbsp;&#160;&#xA0;&#0160;&#32;&#x20;&ensp;</em>"));
    assert!(!has_visible_html_text(r#"<a title="1 > 0" href="https://example.com"></a>"#));
    assert!(!has_visible_html_text("<em"));
    assert!(has_visible_html_text("< 5 <em></em>"));
    assert!(has_visible_html_text("<strong>&amp;</strong>"));
    assert!(has_visible_html_text("<tt>a</tt>"));

    assert_eq!(
        normalize_title_for_comparison("Review of <i>Nature</i>"),
        normalize_title_for_comparison("Review of Nature")
    );
    assert_eq!(
        normalize_title_for_comparison("H<sub>2</sub>O"),
        normalize_title_for_comparison("H2O")
    );
    assert_eq!(
        normalize_title_for_comparison(r"On $o(n \log n)$"),
        normalize_title_for_comparison("On o(n log n)")
    );

    let math_doc = parse_html_article_document(
        concat!(
            "<p>Before</p>",
            r#"<math display="block"><semantics><mrow><mi>E</mi><mo>=</mo><mi>m</mi><msup><mi>c</mi><mn>2</mn></msup></mrow>"#,
            r#"<annotation encoding="application/x-tex">E = mc^2</annotation></semantics></math>"#,
            "<p>After</p>",
        ),
        Some("https://example.org/paper"),
        None,
    );
    assert_eq!(math_doc.blocks.len(), 3);
    let ArticleBlock::Paragraph { html: eq_html } = &math_doc.blocks[1] else {
        panic!("expected equation paragraph");
    };
    assert!(eq_html.contains("<i>E</i>") && eq_html.contains("<sup>2</sup>"), "got: {eq_html}");
    assert!(!eq_html.contains("application/x-tex") && !eq_html.contains("mc^2"), "got: {eq_html}");

    let video_doc = parse_html_article_document(
        concat!(
            "<p>Intro paragraph.</p>",
            r#"<figure class="video-embed"><a href="https://www.youtube.com/watch?v=vYV02ObXmlA">"#,
            r#"<img src="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg" alt="Watch on YouTube"></a>"#,
            r#"<figcaption><a href="https://www.youtube.com/watch?v=vYV02ObXmlA">Watch on YouTube</a></figcaption></figure>"#,
        ),
        Some("https://kottke.org/26/12/0050065-pulled-samples"),
        None,
    );
    let ArticleBlock::ImageBlock { url, link_url, is_video_embed, caption_html, .. } =
        &video_doc.blocks[1]
    else {
        panic!("expected image block");
    };
    assert_eq!(url, "https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg");
    assert_eq!(link_url.as_deref(), Some("https://www.youtube.com/watch?v=vYV02ObXmlA"));
    assert!(*is_video_embed);
    assert!(caption_html.as_deref().unwrap_or("").contains("Watch on YouTube"));
}

#[test]
fn mark_background_hex_rejects_css_injection_and_strips_untrusted_attrs() {
    for bad_hex in [
        "#fff;background:url(https://evil.example/x)",
        "red",
        "#12",
        "#12345",
        "#1234567",
        "#123456789",
        "#gggggg",
        r#"#fff" onclick="alert(1)"#,
    ] {
        assert_eq!(apply_mark_background_hex("<mark>hi</mark>", bad_hex), "<mark>hi</mark>");
        assert_eq!(
            prepare_inline_html_for_compose("<ins>ok</ins> <mark>hi</mark>", None, Some(bad_hex)),
            "<u>ok</u> <mark>hi</mark>"
        );
    }

    assert_eq!(
        apply_mark_background_hex("<mark>hi</mark>", " #abc "),
        r#"<span style="background-color:#abc">hi</span>"#
    );
    assert_eq!(
        apply_mark_background_hex("<mark>hi</mark>", "#abcd"),
        r#"<span style="background-color:#abcd">hi</span>"#
    );
    assert_eq!(
        apply_mark_background_hex("<mark>hi</mark>", "#3D3424CC"),
        r#"<span style="background-color:#3D3424CC">hi</span>"#
    );

    assert_eq!(
        apply_mark_background_hex(r#"<mark onclick="alert(1)" data-x="1">hi</mark>"#, "#E8D8B8"),
        r#"<span style="background-color:#E8D8B8">hi</span>"#
    );
    assert_eq!(
        prepare_inline_html_for_compose(
            r#"<span onclick="alert(1)" style="background:url(evil)"><mark onerror="x">hi</mark></span>"#,
            None,
            Some("#E8D8B8"),
        ),
        r#"<span><span style="background-color:#E8D8B8">hi</span></span>"#
    );
    assert_eq!(
        apply_mark_background_hex(
            r#"<span style="background-color:#E8D8B8;color:red"><mark>hi</mark></span>"#,
            "#3D3424",
        ),
        r#"<span><span style="background-color:#3D3424">hi</span></span>"#
    );
}

#[test]
fn safe_anchor_href_blocks_control_chars_ssrf_and_mailto_video_embeds() {
    let base = Some("https://blog.example.com/posts/1");
    for rejected in [
        "ht\ttps://evil.example/p",
        "ht\ntps://evil.example/p",
        "java\tscript:alert(1)",
        "mailto:editor@example.com\r\nbcc:evil@example.com",
        "https://example.com/\0path",
        "http://127.0.0.1/admin",
        "http://169.254.169.254/latest/meta-data/",
        "http://10.0.0.1/internal",
        "http://[::1]/",
        "https://roche.ts.net/api",
        "https://user:pass@example.com/secret",
        "//127.0.0.1/admin",
        "mailto:",
    ] {
        assert_eq!(resolve_safe_anchor_href(rejected, base), None, "should reject {rejected:?}");
    }
    assert_eq!(resolve_safe_anchor_href("/posts/2", Some("http://127.0.0.1/posts/1")), None);

    let mailto_video = parse_html_article_document(
        concat!(
            r#"<figure class="video-embed"><a href="mailto:evil@example.com">"#,
            r#"<img src="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg" alt="Watch"></a>"#,
            r#"<figcaption><a href="mailto:evil@example.com">Mail</a></figcaption></figure>"#,
        ),
        base,
        None,
    );
    let ArticleBlock::ImageBlock { link_url, is_video_embed, .. } = &mailto_video.blocks[0] else {
        panic!("expected video embed image block");
    };
    assert!(*is_video_embed);
    assert_eq!(*link_url, None);

    let ssrf_video = parse_html_article_document(
        concat!(
            r#"<figure class="video-embed"><a href="http://127.0.0.1/watch">"#,
            r#"<img src="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg" alt="Watch"></a></figure>"#,
        ),
        base,
        None,
    );
    let ArticleBlock::ImageBlock { link_url, is_video_embed, .. } = &ssrf_video.blocks[0] else {
        panic!("expected video embed image block");
    };
    assert!(*is_video_embed);
    assert_eq!(*link_url, None);

    let oversized_dim_doc = parse_html_article_document(
        r#"<img src="https://example.com/photo.jpg" width="3000000000" height="2147483647">"#,
        base,
        None,
    );
    let ArticleBlock::ImageBlock { width, height, .. } = &oversized_dim_doc.blocks[0] else {
        panic!("expected image block");
    };
    assert_eq!(*width, None);
    assert_eq!(*height, Some(2_147_483_647));

    let hardened = harden_reader_prose_html_with_context(
        concat!(
            r#"<p>Keep <img src=" https://s.w.org/images/core/emoji/21a9.png " alt=""></p>"#,
            r#"<img src="https://a.test/p1.png" width="1Px">"#,
            r#"<img src="https://a.test/p2.png" width="0">"#,
            r#"<img src="https://a.test/blank.gif">"#,
        ),
        None,
        None,
    );
    assert!(hardened.contains("Keep ↩\u{FE0E}"), "got: {hardened}");
    assert!(!hardened.contains("p1.png"), "mixed-case px pixel survived: {hardened}");
    assert!(!hardened.contains("p2.png"), "zero-width pixel survived: {hardened}");
    assert!(!hardened.contains("blank.gif"), "blank.gif pixel survived: {hardened}");
}

#[test]
fn html_comment_apostrophes_raw_text_containers_and_invisible_entities() {
    assert!(has_visible_html_text("<!-- don't -->Hello"));
    assert!(!has_visible_html_text("<!-- don't -->"));
    assert_eq!(estimate_html_reading_minutes("<!-- don't -->Hello"), Some(1));

    let comment_doc = parse_html_article_document("<p><!-- don't -->Hello</p>", None, None);
    assert_eq!(comment_doc.blocks, vec![ArticleBlock::Paragraph { html: "Hello".to_owned() }]);

    assert_eq!(
        estimate_html_reading_minutes("<script>alert(1); const x = 'foo bar';</script>"),
        None
    );
    assert_eq!(
        estimate_html_reading_minutes(
            r#"<SCRIPT type="module">const x = "</scripted>";</SCRIPT><p>Hello</p>"#
        ),
        Some(1)
    );
    assert_eq!(
        estimate_html_reading_minutes("<style>body { color: red; font-size: 14px; }</style>"),
        None
    );
    assert_eq!(
        estimate_html_reading_minutes(
            "<p>&nbsp;&#160;&#xa0;&ensp;&emsp;&thinsp;&zwnj;&zwj;&shy;&#8203;&#x200b;</p>"
        ),
        None
    );
    assert_eq!(estimate_html_reading_minutes("<p>alpha&nbsp;beta</p>"), Some(1));

    assert_eq!(
        strip_inline_html_to_plain_text(
            "<script>alert(1)</script><style>.x { color: red; }</style>"
        ),
        ""
    );
    assert_eq!(
        strip_inline_html_to_plain_text("<script>evil()</script>Visible <b>text</b>"),
        "Visible text"
    );
    assert_eq!(strip_inline_html_to_plain_text("<p>&nbsp;</p>"), "");
}

#[test]
fn adversarial_dos_inputs_complete_in_linear_time() {
    let start = Instant::now();

    let many_brs = format!("<p>{}Hello</p>", "<br>".repeat(20_000));
    let br_doc = parse_html_article_document(&many_brs, None, None);
    assert_eq!(br_doc.blocks, vec![ArticleBlock::Paragraph { html: "Hello".to_owned() }]);

    let many_empty_ps =
        format!("<blockquote><p>Start</p>{}<p>Quote</p></blockquote>", "<p></p>".repeat(10_000));
    let quote_doc = parse_html_article_document(&many_empty_ps, None, None);
    assert_eq!(
        quote_doc.blocks,
        vec![ArticleBlock::Blockquote {
            html: "Start<br/><br/>Quote".to_owned(),
            attribution_html: None,
        }]
    );

    let mut nested_tables = "Leaf".to_owned();
    for _ in 0..16 {
        nested_tables = format!("<table><tr><td>Outer</td><td>{nested_tables}</td></tr></table>");
    }
    let nested_doc =
        parse_html_article_document(&format!("<ul><li>{nested_tables}</li></ul>"), None, None);
    assert_eq!(
        nested_doc.blocks,
        vec![ArticleBlock::ListBlock {
            ordered: false,
            items_html: vec!["Outer".to_owned()],
            start_index: 1,
        }]
    );

    let wide_row = format!("<tr>{}</tr>", "<td>c</td>".repeat(40));
    let huge_inline_table = format!("<ul><li><table>{}</table></li></ul>", wide_row.repeat(260));
    let capped_doc = parse_html_article_document(&huge_inline_table, None, None);
    let ArticleBlock::ListBlock { items_html, .. } = &capped_doc.blocks[0] else {
        panic!("expected list block");
    };
    assert_eq!(items_html.len(), 1);
    assert_eq!(items_html[0].split("<br/>").count(), 200);
    assert_eq!(items_html[0].split("<br/>").next().unwrap().split(" · ").count(), 24);

    let open_tags = "<a".repeat(50_000);
    assert_eq!(estimate_html_reading_minutes(&open_tags), Some(1));
    assert_eq!(estimate_html_reading_minutes(&"<!--".repeat(50_000)), None);
    assert_eq!(estimate_html_reading_minutes(&"&".repeat(50_000)), Some(1));

    let many_caption_spans = format!(
        "<figure><figcaption>{}<pre>code()</pre></figcaption></figure>",
        "<span></span>".repeat(5_000)
    );
    let fig_doc = parse_html_article_document(&many_caption_spans, None, None);
    assert_eq!(fig_doc.blocks, vec![ArticleBlock::CodeBlock { code: "code()".to_owned() }]);

    assert!(start.elapsed().as_secs() < 5, "adversarial inputs took {:?}", start.elapsed());
}

#[test]
fn article_image_validation_unescapes_double_amp_and_rejects_icons_emojis_and_ssrf() {
    let doc = parse_html_article_document(
        concat!(
            r#"<img src="/zero.png" width="0" height="100">"#,
            r#"<img src="/tiny.png" width="32px">"#,
            r#"<img src="/smiley.png" class="WP-Smiley">"#,
            r#"<img src="/back.png" alt="↩&#xFE0F;">"#,
            r#"<img src="http://127.0.0.1/ssrf.png">"#,
            r#"<img src="https://example.com/photo.jpg?x=1&amp;amp;y=2" width="640" height="480" alt="Photo">"#,
        ),
        Some("https://example.com/posts/1/"),
        None,
    );
    assert_eq!(
        doc.blocks,
        vec![
            ArticleBlock::Paragraph { html: "↩\u{fe0e}".to_owned() },
            ArticleBlock::ImageBlock {
                url: "https://example.com/photo.jpg?x=1&y=2".to_owned(),
                alt: Some("Photo".to_owned()),
                caption_html: None,
                caption_plain_text: None,
                width: Some(640),
                height: Some(480),
                link_url: None,
                is_video_embed: false,
            },
        ]
    );
}

#[test]
fn arxiv_html5_in_page_fragments_and_latexml_chrome_stripping() {
    let raw = concat!(
        r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
        r#"<div class="ltx_page_navbar"><a href="/">arXiv nav</a></div>"#,
        r#"<div class="ltx_watermark">arXiv:2612.32252v1</div>"#,
        r#"<article class="ltx_document"><h1>Riemann-8K</h1>"#,
        r#"<section><h2 id="S1">1 Introduction</h2>"#,
        r##"<p>See <a href="#S2">Section 2</a> and <a href="#bib.bib1">[1]</a> for formal verification details spanning millions of Lean proof lines and theorem states across benchmarks.</p>"##,
        r#"<p>Evaluation shows consistent accuracy improvements across every open-weight model family tested on formal reasoning benchmarks.</p>"#,
        r#"</section><section><h2 id="S2">2 Experiments</h2>"#,
        r#"<p>We preserve inline math <math><semantics><mrow><mi>x</mi><mo>+</mo><mn>1</mn></mrow><annotation encoding="application/x-tex">x+1</annotation></semantics></math>.</p>"#,
        r#"<ol><li id="bib.bib1">Lean Mathlib, 2026.</li></ol>"#,
        r#"</section></article></body></html>"#,
    );
    let html_base = Url::parse("https://arxiv.org/html/2612.32252").expect("valid html base");
    let snap = crate::html::extract_arxiv_html5_snapshot(raw, Some(&html_base))
        .expect("valid arXiv HTML5 snapshot");
    assert!(!snap.content_html.contains("arXiv nav"));
    assert!(!snap.content_html.contains("ltx_watermark"));
    assert!(snap.content_html.contains("<math>"));
    assert!(!snap.content_html.contains("<annotation"));

    // Stored entries use canonical /abs/<id>; fragment links rewritten against versioned
    // <base href="/html/2612.32252v1/"> must still resolve as in-page #prose-* jumps!
    let abs_url = Url::parse("https://arxiv.org/abs/2612.32252").expect("valid abs url");
    let hardened =
        sanitize_and_harden_reader_html(&snap.content_html, Some(&abs_url), Some("Riemann-8K"));
    assert!(hardened.contains(r##"href="#prose-S2""##), "section jump broken: {hardened}");
    assert!(hardened.contains(r##"href="#prose-bib.bib1""##), "citation jump broken: {hardened}");
    assert!(hardened.contains(r#"id="prose-S2""#), "section target id missing: {hardened}");
}

#[test]
fn server_hardening_strips_duplicate_leading_h1_through_empty_and_nested_wrappers() {
    // Nested wrapper divs with preceding empty divs (e.g., blog.google / Wikipedia / Substack).
    let wrapped = concat!(
        r#"<div><div><div id="siteNotice"></div><div></div></div>"#,
        r#"<div><div><h1>Unauthorized exfiltration from a testing environment</h1></div></div></div>"#,
        r#"<p>First body paragraph.</p><h2>Details</h2>"#,
    );
    let out = sanitize_and_harden_reader_html(
        wrapped,
        None,
        Some("Unauthorized exfiltration from a testing environment"),
    );
    assert!(!out.contains("Unauthorized exfiltration"), "wrapped duplicate h1 survived: {out}");
    assert!(out.contains("<p>First body paragraph.</p>"), "body lost: {out}");
    // Remaining top heading (`h2`) shifts cleanly to `h3` after duplicate `h1` is removed.
    assert!(out.contains("<h3>Details</h3>"), "heading shift wrong: {out}");

    // Non-leading `<h1>` after visible prose must NOT be stripped.
    let non_leading = "<div><p>Lead-in sentence.</p><h1>Same Title</h1></div>";
    let kept = sanitize_and_harden_reader_html(non_leading, None, Some("Same Title"));
    assert!(kept.contains("<h3>Same Title</h3>"), "non-leading h1 was stripped: {kept}");

    // Non-matching leading `<h1>` must NOT be stripped.
    let mismatch = "<div><div><h1>Different Heading</h1></div><p>Body</p></div>";
    let kept_mismatch = sanitize_and_harden_reader_html(mismatch, None, Some("Article Title"));
    assert!(kept_mismatch.contains("<h3>Different Heading</h3>"), "got: {kept_mismatch}");

    // Deeply nested wrappers stay within depth cap without stack overflow.
    let deep = format!("{}<h1>Title</h1>{}<p>Body</p>", "<div>".repeat(80), "</div>".repeat(80));
    let deep_out = sanitize_and_harden_reader_html(&deep, None, Some("Title"));
    assert!(deep_out.contains("<p>Body</p>"));

    // Leading `<br>`, empty `<h1>`, `<p><br></p>`, and tracking pixel do not block stripping.
    let ignorable_prefix = concat!(
        r#"<br><p><br></p><p><span></span></p><img src="https://feeds.feedburner.com/~r/x" width="1" height="1">"#,
        r#"<h1></h1><div><h1>Exact Title</h1></div><p>Body text.</p><h2>Section</h2>"#,
    );
    let stripped_prefix =
        sanitize_and_harden_reader_html(ignorable_prefix, None, Some("Exact Title"));
    assert!(!stripped_prefix.contains("Exact Title"), "got: {stripped_prefix}");
    assert!(stripped_prefix.contains("<p>Body text.</p>"), "got: {stripped_prefix}");
    assert!(
        stripped_prefix.contains("<h3>Section</h3>"),
        "empty h1 skewed shift: {stripped_prefix}"
    );
}

#[test]
fn ast_splits_block_containing_anchors_and_inline_wrappers_into_balanced_paragraphs() {
    let html = concat!(
        r#"<div><a id="author-1" href="https://blog.google/authors/heather-adkins/">"#,
        r#"<p>Heather Adkins</p><p>VP, Security Engineering</p></a></div>"#,
        r#"<div><em>First line<br><br>Second line</em></div>"#,
        r#"<div><a href="https://example.org/stay">Single<br>Break</a></div>"#,
        r#"<div>Before <em><br><br>After</em></div>"#,
        r#"<div><strong><em>Nested trailing<br><br></em></strong>Following</div>"#,
        r#"<div><strong>Mid<em><br><br></em></strong>AfterMid</div>"#,
        r#"<div>Lead <strong><em>   <br><br>Inner</em></strong></div>"#,
        r#"<div><strong><em>Trimmed<br><br>   </em></strong>Tail</div>"#,
        r#"<div><a id="author-2" href="https://blog.google/authors/chris/"><em> </em><br><br>Chris Betz</a></div>"#,
        "<div>Pretty<br>\n<br>Printed</div>",
    );
    let doc = parse_html_article_document(html, Some("https://blog.google/post"), None);
    assert_eq!(
        doc.blocks,
        vec![
            ArticleBlock::Paragraph {
                html: r#"<a id="author-1" href="https://blog.google/authors/heather-adkins/">Heather Adkins</a>"#
                    .to_owned(),
            },
            ArticleBlock::Paragraph {
                html: r#"<a href="https://blog.google/authors/heather-adkins/">VP, Security Engineering</a>"#
                    .to_owned(),
            },
            ArticleBlock::Paragraph { html: "<em>First line</em>".to_owned() },
            ArticleBlock::Paragraph { html: "<em>Second line</em>".to_owned() },
            ArticleBlock::Paragraph {
                html: r#"<a href="https://example.org/stay">Single<br/>Break</a>"#.to_owned(),
            },
            ArticleBlock::Paragraph { html: "Before".to_owned() },
            ArticleBlock::Paragraph { html: "<em>After</em>".to_owned() },
            ArticleBlock::Paragraph { html: "<strong><em>Nested trailing</em></strong>".to_owned() },
            ArticleBlock::Paragraph { html: "Following".to_owned() },
            ArticleBlock::Paragraph { html: "<strong>Mid</strong>".to_owned() },
            ArticleBlock::Paragraph { html: "AfterMid".to_owned() },
            ArticleBlock::Paragraph { html: "Lead".to_owned() },
            ArticleBlock::Paragraph { html: "<strong><em>Inner</em></strong>".to_owned() },
            ArticleBlock::Paragraph { html: "<strong><em>Trimmed</em></strong>".to_owned() },
            ArticleBlock::Paragraph { html: "Tail".to_owned() },
            ArticleBlock::Paragraph {
                html: r#"<a id="author-2" href="https://blog.google/authors/chris/">Chris Betz</a>"#
                    .to_owned(),
            },
            ArticleBlock::Paragraph { html: "Pretty".to_owned() },
            ArticleBlock::Paragraph { html: "Printed".to_owned() },
        ]
    );
    assert_eq!(doc.anchor_block_indices.get("author-1"), Some(&0));
    assert_eq!(doc.anchor_block_indices.get("author-2"), Some(&15));

    // Per-paragraph anchor accuracy when inline siblings split across multiple paragraphs.
    let split_anchors = parse_html_article_document(
        r#"<div>First<br><br><span id="sec2">Second</span></div>"#,
        None,
        None,
    );
    assert_eq!(split_anchors.blocks.len(), 2);
    assert_eq!(split_anchors.anchor_block_indices.get("sec2"), Some(&1));

    // Adversarial large-attribute + many-double-`<br>` inputs stay bounded in memory & time.
    let start = Instant::now();
    let big_data = "x".repeat(50_000);
    let repeated_breaks = "a<br><br>".repeat(2_000);
    let data_attr_input =
        format!(r#"<div><em data-x="{big_data}">{repeated_breaks}end</em></div>"#);
    let data_doc = parse_html_article_document(&data_attr_input, None, None);
    assert_eq!(data_doc.blocks.len(), 2_001);

    let long_href_input =
        format!(r#"<div><a href="https://example.org/{big_data}">{repeated_breaks}end</a></div>"#);
    let href_doc = parse_html_article_document(&long_href_input, None, None);
    assert_eq!(href_doc.blocks.len(), 1);
    assert!(start.elapsed() < std::time::Duration::from_secs(3));
}
