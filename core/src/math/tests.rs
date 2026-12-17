use super::{latex::latex_expr_to_plain_text, *};
use crate::html_escape::escape_html;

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
    assert_eq!(stripped, "On the recently proposed o(n log n) integer multiplication algorithm");

    // Currency must never be misinterpreted as inline math; `<script>` blocks are dropped
    // and unknown tags remain safely escaped.
    let currency = "Costs $5 today and $10 tomorrow (<script>x</script> <Markup>).";
    let rendered_currency = render_inline_math_html(currency);
    assert!(!rendered_currency.contains("<math>"));
    assert!(rendered_currency.contains("$5 today and $10 tomorrow"));
    assert!(!rendered_currency.contains("<script>"));
    assert!(!rendered_currency.contains('x'));
    assert!(rendered_currency.contains("&lt;Markup&gt;"));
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
    // Attributes are stripped, `<script>` is dropped, unclosed formatting tags are balanced,
    // empty tags are omitted, and unknown tags remain escaped.
    let unsafe_title = r#"<sub onclick="x">2</sub> <sub><script>1</script></sub> <sub>unclosed <sub></sub> <Markup>"#;
    let rendered = render_inline_math_html(unsafe_title);
    assert_eq!(rendered, "<sub>2</sub>  <sub>unclosed </sub> &lt;Markup&gt;");
    assert!(!rendered.contains("onclick"));
    assert!(!rendered.contains("<script>"));
    assert!(rendered.contains("&lt;Markup&gt;"));

    // Multi-byte UTF-8 characters near `<` must never panic on byte-boundary slicing.
    for multibyte in ["Cost < 10€", "x < 20×y", "<ab🚀>", "<xy“quote”>"] {
        let escaped = render_inline_math_html(multibyte);
        assert!(escaped.contains("&lt;"), "expected escaped `<` for {multibyte}: {escaped}");
        assert_eq!(strip_inline_math_delimiters(multibyte), multibyte);
    }
    // Multi-byte UTF-8 characters inside `<sub>` work without byte-slicing issues.
    let greek_sub = format!("A<sub>{}</sub>", "α".repeat(40));
    assert_eq!(render_inline_math_html(&greek_sub), greek_sub);
}

#[test]
fn test_render_latex_expr_to_mathml_handles_scripts_fracs_greek_and_blackboard() {
    let html = render_inline_math_html(r"$O(n (\log n)^{1-\varepsilon})$ in $\mathbb{F}_2^m$");
    assert!(html.contains("<msup>"));
    assert!(html.contains("<mi>ε</mi>"));
    assert!(
        html.contains("<msubsup><mi mathvariant=\"normal\">𝔽</mi><mn>2</mn><mi>m</mi></msubsup>")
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
        render_latex_expr_to_mathml(r"\displaystyle \texttt{foo} + \sum\limits_{i=1}^n i", false),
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
    assert!(scripts.iter().any(|r| r.text == "𝔽" && !r.italic && r.script == MathScript::Normal));
    assert!(scripts.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
    assert!(
        scripts.iter().any(|r| r.text == "m" && r.italic && r.script == MathScript::Superscript)
    );
    assert!(
        scripts.iter().any(|r| r.text == "max" && !r.italic && r.script == MathScript::Subscript)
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

    // Safe HTML <sub>/<sup> tags strip attributes and balance unclosed tags while unknown
    // tags stay literal text.
    let chem = render_inline_math_styled_runs("Measuring CO<sub>2</sub> and 10<sup>6</sup> stars");
    let chem_text: String = chem.iter().map(|r| r.text.as_str()).collect();
    assert_eq!(chem_text, "Measuring CO2 and 106 stars");
    assert!(chem.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
    assert!(chem.iter().any(|r| r.text == "6" && r.script == MathScript::Superscript));

    let attributed_html = r#"<sub class="x">2</sub> <sub>unclosed <Markup>"#;
    let attributed_runs = render_inline_math_styled_runs(attributed_html);
    let attributed_text: String = attributed_runs.iter().map(|r| r.text.as_str()).collect();
    assert_eq!(attributed_text, "2 unclosed <Markup>");
    assert!(attributed_runs.iter().any(|r| r.text == "2" && r.script == MathScript::Subscript));
    assert!(
        attributed_runs
            .iter()
            .any(|r| r.text.contains("<Markup>") && r.script == MathScript::Subscript)
    );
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

#[test]
fn test_inline_html_formatting_nesting_entities_and_non_html_preservation() {
    // Basic italic/bold/sub/sup & JATS tags.
    assert_eq!(
        render_inline_math_html("Review in <i>Nature</i> &amp; <em>Science</em>"),
        "Review in <i>Nature</i> &amp; <i>Science</i>"
    );
    assert_eq!(
        render_inline_math_html(
            "<cite>Cell</cite>, <jats:italic>PNAS</jats:italic>, <bold>Bold</bold>, <strong>Strong</strong>"
        ),
        "<i>Cell</i>, <i>PNAS</i>, <b>Bold</b>, <b>Strong</b>"
    );

    // Nested formatting tags & attribute stripping.
    assert_eq!(
        render_inline_math_html(r#"<i class="journal" onclick="alert(1)">H<sub>2</sub>O</i>"#),
        "<i>H<sub>2</sub>O</i>"
    );
    assert_eq!(
        render_inline_math_html("<sup><i>n</i></sup> and <b><i>Nature</i></b>"),
        "<sup><i>n</i></sup> and <b><i>Nature</i></b>"
    );
    assert_eq!(
        render_inline_math_html(r#"<span class="x"><i data-id="1">Nature</i></span>"#),
        "<i>Nature</i>"
    );

    // Unclosed formatting tags are cleanly balanced.
    assert_eq!(render_inline_math_html(r#"<i class="j">Nature"#), "<i>Nature</i>");
    assert_eq!(render_inline_math_html("In <i>Nature"), "In <i>Nature</i>");
    // Misnested tags are rebalanced cleanly.
    assert_eq!(render_inline_math_html("<b><i>foo</b>bar</i>"), "<b><i>foo</i></b><i>bar</i>");

    // Comments, script, style are dropped safely; block/<br> tags insert space.
    assert_eq!(
        render_inline_math_html(
            "Hello<!-- secret --><script>alert(1)</script><style>body{}</style><br/>World"
        ),
        "Hello World"
    );
    assert_eq!(render_inline_math_html("<p>Alpha</p><p>Beta</p>"), "Alpha Beta");
}

#[test]
fn test_inline_html_preserves_non_html_brackets_and_decodes_entities() {
    // Non-HTML angle brackets and generic types MUST remain intact.
    for literal in [
        "Vec<T>",
        "Result<T, E>",
        "std::vector<int>",
        "Option<U>",
        "Either<A, B>",
        "Box<S>",
        "Vec<I>",
        "a<b>c",
        "a<b and c>d",
        "x < y && z > w",
        "a < b",
        "Costs $5 and $10",
    ] {
        let html = render_inline_math_html(literal);
        assert_eq!(html, escape_html(literal), "HTML corrupted literal: {literal}");
        assert_eq!(strip_inline_math_delimiters(literal), literal);
        assert_eq!(normalize_title_text(literal), literal);
        assert_eq!(normalize_plain_text(literal), literal);
    }

    // Unpaired entity-encoded tags stay literal text (do NOT become active tags).
    assert_eq!(render_inline_math_html("Using &lt;div&gt; in HTML"), "Using &lt;div&gt; in HTML");
    assert_eq!(strip_inline_math_delimiters("Using &lt;div&gt; in HTML"), "Using <div> in HTML");
    assert_eq!(normalize_title_text("Using &lt;div&gt; in HTML"), "Using <div> in HTML");
    assert_eq!(
        render_inline_math_html(&normalize_title_text("Using &lt;div&gt; in HTML")),
        "Using &lt;div&gt; in HTML"
    );
    assert_eq!(
        render_inline_math_html("Comparing &lt;i&gt; and &lt;em&gt;"),
        "Comparing &lt;i&gt; and &lt;em&gt;"
    );
    assert_eq!(
        render_inline_math_html(&normalize_title_text("Comparing &lt;i&gt; and &lt;em&gt;")),
        "Comparing &lt;i&gt; and &lt;em&gt;"
    );

    // Balanced double-encoded safe inline tags are unwrapped ONLY by feed-specific helpers,
    // while `normalize_title_text` / `render_inline_math_html` preserve entity-encoded markup
    // literally so XHTML titles and `<code>&lt;i&gt;foo&lt;/i&gt;</code>` stay safe.
    assert_eq!(
        normalize_feed_title_text("Review of &lt;i&gt;Nature&lt;/i&gt;"),
        "Review of <i>Nature</i>"
    );
    assert_eq!(
        normalize_feed_plain_text("Review of &lt;i&gt;Nature&lt;/i&gt;"),
        "Review of Nature"
    );
    assert_eq!(
        render_inline_math_html("Review of &lt;i&gt;Nature&lt;/i&gt;"),
        "Review of &lt;i&gt;Nature&lt;/i&gt;"
    );
    assert_eq!(
        strip_inline_math_delimiters("Review of &lt;i&gt;Nature&lt;/i&gt;"),
        "Review of <i>Nature</i>"
    );

    // Greek & typographic HTML entities decode in leaf text.
    assert_eq!(
        render_inline_math_html("&alpha;-synuclein &mdash; 2&times;10<sup>6</sup>"),
        "α-synuclein — 2×10<sup>6</sup>"
    );
    assert_eq!(
        normalize_title_text("&alpha;-synuclein &mdash; <i>in vivo</i>"),
        "α-synuclein — <i>in vivo</i>"
    );
    assert_eq!(
        normalize_plain_text("  <span><i>Nature</i></span> &mdash; News  "),
        "Nature — News"
    );

    // Styled runs carry nested italic/bold/sub/sup styles.
    let runs = render_inline_math_styled_runs("<b><i>H<sub>2</sub>O</i></b> &amp; &alpha;");
    let combined: String = runs.iter().map(|r| r.text.as_str()).collect();
    assert_eq!(combined, "H2O & α");
    assert!(
        runs.iter().any(|r| r.text == "H" && r.bold && r.italic && r.script == MathScript::Normal)
    );
    assert!(
        runs.iter()
            .any(|r| r.text == "2" && r.bold && r.italic && r.script == MathScript::Subscript)
    );
    assert!(runs.iter().any(|r| r.text == " & α" && !r.bold && !r.italic));
}

#[test]
fn test_render_mathml_styled_runs_handles_presentation_mathml_and_skips_annotations() {
    let mathml = r#"<math xmlns="http://www.w3.org/1998/Math/MathML">
        <semantics>
            <mrow>
                <mi>x</mi>
                <mo>+</mo>
                <mfrac><mn>1</mn><msqrt><mi>n</mi></msqrt></mfrac>
                <mo>+</mo>
                <msubsup><mi mathvariant="bold-italic">M</mi><mn>0</mn><mn>2</mn></msubsup>
                <mo>+</mo>
                <mi>log</mi><mi>n</mi>
            </mrow>
            <annotation encoding="application/x-tex">x + \frac{1}{\sqrt{n}}</annotation>
        </semantics>
    </math>"#;
    let runs = render_mathml_styled_runs(mathml);
    let text: String = runs.iter().map(|r| r.text.as_str()).collect();
    assert!(!text.contains("\\frac"), "annotation must be skipped: {text}");
    assert!(text.contains("x+1/√n"), "unexpected MathML text: {text}");
    assert!(text.contains("log n"), "multi-char <mi> should space cleanly: {text}");
    assert!(runs.iter().any(|r| r.text == "x" && r.italic && !r.bold));
    assert!(runs.iter().any(|r| r.text == "M" && r.bold && r.italic));
    assert!(runs.iter().any(|r| r.text == "0" && r.script == MathScript::Subscript));
    assert!(runs.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));
    assert!(runs.iter().any(|r| r.text.contains("log") && !r.italic));

    // Operator spacing via `insert_operator_spacing`: before+after ops, tight before `(`,
    // and scripted operators (`log^2 n`).
    let join =
        |m: &str| -> String { render_mathml_styled_runs(m).into_iter().map(|r| r.text).collect() };
    assert_eq!(join("<math><mi>n</mi><mi>log</mi><mi>n</mi></math>"), "n log n");
    assert_eq!(join("<math><mi>log</mi><mo>(</mo><mi>n</mi><mo>)</mo></math>"), "log(n)");
    assert_eq!(join("<math><msup><mi>log</mi><mn>2</mn></msup><mi>n</mi></math>"), "log2 n");

    // Empty `<mrow></mrow>` placeholder slots must not shift superscripts into subscripts.
    let empty_sub = render_mathml_styled_runs(
        "<math><msubsup><mi>x</mi><mrow></mrow><mn>2</mn></msubsup></math>",
    );
    assert_eq!(empty_sub.iter().map(|r| r.text.as_str()).collect::<String>(), "x2");
    assert!(empty_sub.iter().any(|r| r.text == "2" && r.script == MathScript::Superscript));

    let pre_sup =
        render_mathml_styled_runs("<math><msup><mrow></mrow><mn>14</mn></msup><mi>C</mi></math>");
    assert_eq!(pre_sup.iter().map(|r| r.text.as_str()).collect::<String>(), "14C");
    assert!(pre_sup.iter().any(|r| r.text == "14" && r.script == MathScript::Superscript));
    assert!(pre_sup.iter().any(|r| r.text == "C" && r.script == MathScript::Normal));
}

#[test]
fn test_normalize_title_text_idempotency_and_render_equivalence() {
    let cases = [
        "Using &lt;script&gt;alert(1)&lt;/script&gt;",
        "Using &lt;br&gt; in HTML",
        "Using &lt;/div&gt; here",
        "Using &lt;a href=&quot;/&quot;&gt; link",
        "Using &lt;!-- comment --&gt;",
        "Using &lt;i&gt;foo",
        "<code>&lt;i&gt;foo&lt;/i&gt;</code>",
        "<i>Note</i>: &lt;i&gt;foo&lt;/i&gt;",
        "Using &lt;i&gt;<span>foo</span>",
        "<i>Using &lt;i&gt; in HTML</i>",
        "Comparing &lt;i&gt; and <i>Nature</i>",
        "Using &lt;sub&gt; in H<sub>2</sub>O",
        "Using &lt;!-- &lt;br&gt; --&gt;",
        "Using &lt;a title=&quot;&lt;br&gt;&quot;&gt;",
        "Using &lt;div&gt; in HTML",
        "Comparing &lt;i&gt; and &lt;em&gt;",
        "Vec&lt;T&gt; &amp; Result&lt;T, E&gt;",
        "Bounds when x &lt; y &amp;&amp; z &gt; w",
        "Review in <i>Nature</i> &mdash; H<sub>2</sub>O &amp; $o(n \\log n)$",
        "Alpha &#0; &#x0; &alpha;-synuclein",
    ];
    for raw in cases {
        let once = normalize_title_text(raw);
        let twice = normalize_title_text(&once);
        assert_eq!(twice, once, "normalize_title_text not idempotent for {raw:?}");
        assert_eq!(
            render_inline_math_html(&once),
            render_inline_math_html(raw),
            "render_inline_math_html diverged after normalize_title_text for {raw:?} (norm={once:?})"
        );
    }
    // Benign `<` still decodes cleanly while active encoded tags stay escaped.
    assert_eq!(normalize_title_text("x &lt; y"), "x < y");
    assert_eq!(normalize_title_text("Vec&lt;T&gt;"), "Vec<T>");
    assert_eq!(normalize_title_text("Using &lt;div&gt; in HTML"), "Using <div> in HTML");
    assert_eq!(
        normalize_title_text("Using &lt;script&gt;alert(1)&lt;/script&gt;"),
        "Using &lt;script&gt;alert(1)&lt;/script&gt;"
    );
    assert_eq!(normalize_title_text("Using &lt;br&gt; in HTML"), "Using &lt;br&gt; in HTML");
    assert_eq!(normalize_title_text("Using &lt;/div&gt; here"), "Using &lt;/div&gt; here");
    assert_eq!(
        normalize_title_text("Using &lt;!-- comment --&gt;"),
        "Using &lt;!-- comment --&gt;"
    );
    assert_eq!(normalize_title_text("Using &lt;i&gt;foo"), "Using &lt;i&gt;foo");
}

#[test]
fn test_normalize_plain_paragraphs_and_contains_reader_html_markup() {
    assert_eq!(
        normalize_plain_paragraphs(
            "First <i>para</i> &mdash; line 1\nline 2\r\n  \r\nSecond para with $x < y$ & Vec<T>\n\t\nThird <b>para</b>"
        ),
        "First para — line 1 line 2\n\nSecond para with $x < y$ & Vec<T>\n\nThird para"
    );

    // Structural/rich HTML markup returns true.
    for markup in [
        "<p>In <i>Nature</i></p>",
        "<p>Truncated summary",
        "<div>Block</div>",
        "<ul><li>Item</li></ul>",
        "Line 1<br>Line 2",
        "Line 1<br/>Line 2",
        "See <a href=\"https://example.com\">paper</a>",
        "<img src=\"https://example.com/a.png\">",
        "<math><mi>x</mi></math>",
        "<table><tr><td>1</td></tr></table>",
    ] {
        assert!(contains_reader_html_markup(markup), "expected true for {markup:?}");
    }

    // Generic types, inequalities, math, comments, and simple inline-only formatting return false.
    for plain in [
        "Vec<P>",
        "Box<TR>",
        "Arc<UL>",
        "Box<BR>",
        "Vec<HR>",
        "Option<A>",
        "Using <div> in HTML",
        "In <i>Nature</i> and H<sub>2</sub>O with <b>bold</b>",
        "Bounds when $x < p$ and $a > b$",
        "<!-- comment only --> plain text",
        "x < y && z > w",
    ] {
        assert!(!contains_reader_html_markup(plain), "expected false for {plain:?}");
    }
}

#[test]
fn test_should_heal_unnormalized_title_edge_cases() {
    // Generic uppercase single-letter type params alongside real italic tags.
    assert!(should_heal_unnormalized_title("Vec<I> in Nature", "Vec<I> in <i>Nature</i>"));
    assert_eq!(normalize_title_text("Vec<I> in <i>Nature</i>"), "Vec<I> in <i>Nature</i>");
    // Numeric double-encoded balanced safe inline tags.
    assert!(should_heal_unnormalized_title(
        "Review of &#60;i&#62;Nature&#60;/i&#62;",
        "Review of <i>Nature</i>"
    ));
    // Encoded `<script>` title must NOT heal into a truncated title that dropped its text.
    assert!(!should_heal_unnormalized_title(
        "XSS via &lt;script&gt;alert(1)&lt;/script&gt; in JS",
        "XSS via in JS"
    ));
    // Standard legacy healing & distinct-title protection.
    assert!(should_heal_unnormalized_title(
        r#"<span class="j"><i>Nature</i></span> &mdash; Study"#,
        "<i>Nature</i> — Study"
    ));
    assert!(should_heal_unnormalized_title(
        r"Bounds for $o(n \log n)$ in Nature",
        r"Bounds for $o(n \log n)$ in <i>Nature</i>"
    ));
    assert!(!should_heal_unnormalized_title("Bounds in <i>Nature</i>", "Bounds in Nature"));
    assert!(!should_heal_unnormalized_title("Old <em>Title</em>", "Completely Different"));
}
