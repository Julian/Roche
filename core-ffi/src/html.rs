// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::html::{
    ExtractSnapshotOptions, ExtractedSnapshot, HtmlSanitizer, extract_arxiv_html5_snapshot,
    has_full_paper_reader_html, is_abstract_only_paper_html,
    reader::{
        ParsedArticleDocument, apply_mark_background_hex, estimate_html_reading_minutes,
        parse_html_article_document, parse_optional_base_url, prepare_inline_html_for_compose,
        resolve_safe_anchor_href, strip_inline_html_to_plain_text,
    },
};

#[uniffi::export]
#[must_use]
pub fn html_sanitize(raw_html: String, base_url: Option<String>) -> String {
    let parsed = parse_optional_base_url(base_url.as_deref());
    HtmlSanitizer::clean_with_base(&raw_html, parsed.as_ref())
}

#[uniffi::export]
#[must_use]
pub fn html_extract_snapshot(
    raw_html: String,
    page_url: String,
    include_body_html: bool,
    preserve_channel_authors: bool,
) -> ExtractedSnapshot {
    let parsed = parse_optional_base_url(Some(&page_url));
    HtmlSanitizer::extract_snapshot_with_options(
        &raw_html,
        parsed.as_ref(),
        ExtractSnapshotOptions { include_body_html, preserve_channel_authors },
    )
}

#[uniffi::export]
#[must_use]
pub fn html_extract_arxiv_html5_snapshot(
    raw_html: String,
    page_url: String,
) -> Option<ExtractedSnapshot> {
    let parsed = parse_optional_base_url(Some(&page_url));
    extract_arxiv_html5_snapshot(&raw_html, parsed.as_ref())
}

#[uniffi::export]
#[must_use]
pub fn html_is_abstract_only_paper_html(content_html: String, summary: Option<String>) -> bool {
    is_abstract_only_paper_html(&content_html, summary.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn html_has_full_paper_reader_html(content_html: String, summary: Option<String>) -> bool {
    has_full_paper_reader_html(&content_html, summary.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn html_plain_text(raw_html: String) -> String {
    HtmlSanitizer::plain_text(&raw_html)
}

#[uniffi::export]
#[must_use]
pub fn html_contains_reader_markup(raw: String) -> bool {
    roche_core::math::contains_reader_html_markup(&raw)
}

#[uniffi::export]
#[must_use]
pub fn html_parse_article_document(
    raw_html: String,
    base_url: Option<String>,
    article_title: Option<String>,
) -> ParsedArticleDocument {
    parse_html_article_document(&raw_html, base_url.as_deref(), article_title.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn html_prepare_inline_for_compose(
    html_fragment: String,
    base_url: Option<String>,
    mark_background_hex: Option<String>,
) -> String {
    prepare_inline_html_for_compose(
        &html_fragment,
        base_url.as_deref(),
        mark_background_hex.as_deref(),
    )
}

#[uniffi::export]
#[must_use]
pub fn html_apply_mark_background_hex(html: String, mark_background_hex: String) -> String {
    apply_mark_background_hex(&html, &mark_background_hex)
}

#[uniffi::export]
#[must_use]
pub fn html_resolve_safe_anchor_href(raw_href: String, base_url: Option<String>) -> Option<String> {
    resolve_safe_anchor_href(&raw_href, base_url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn html_strip_inline_to_plain_text(html_fragment: String) -> String {
    strip_inline_html_to_plain_text(&html_fragment)
}

#[uniffi::export]
#[must_use]
pub fn html_estimate_reading_minutes(src: String) -> Option<u32> {
    estimate_html_reading_minutes(&src).map(|mins| u32::try_from(mins).unwrap_or(u32::MAX))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_html_sanitize_ffi_handles_mathml_mxss_video_embeds_and_ids() {
        let dirty = concat!(
            r#"<p class="author-line"><a href="https://example.org/a">Ada</a></p>"#,
            r#"<math display="BLOCK" onclick="alert(1)"><semantics><mrow><mi mathvariant="BOLD">x</mi>"#,
            r#"<mspace width="9999em"></mspace><mspace width="0.167em"></mspace></mrow>"#,
            r#"<annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml>"#,
            "</semantics></math>",
            r#"<lite-youtube videoid="dQw4w9WgXcQ" title="Demo"></lite-youtube>"#,
            r#"<iframe src="https://evil.example/embed">secret_iframe</iframe>"#,
            r#"<ol><li id="fn-1">Note</li></ol>"#,
        );
        let cleaned =
            html_sanitize(dirty.to_owned(), Some("https://blog.example.org/posts/1".to_owned()));
        assert!(cleaned.contains(r#"<p><em><a href="https://example.org/a""#));
        assert!(cleaned.contains(r#"<math display="block">"#));
        assert!(cleaned.contains(r#"<mi mathvariant="bold">x</mi>"#));
        assert!(cleaned.contains(r#"width="0.167em""#));
        assert!(cleaned.contains(r#"<figure class="video-embed">"#));
        assert!(cleaned.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        assert!(cleaned.contains(r#"id="prose-fn-1""#));
        for forbidden in [
            "onclick",
            "onerror",
            "<script",
            "alert(",
            "annotation-xml",
            "9999em",
            "secret_iframe",
            "<iframe",
        ] {
            assert!(!cleaned.contains(forbidden), "unexpected '{forbidden}' in: {cleaned}");
        }
    }

    #[test]
    fn test_html_extract_snapshot_and_plain_text_ffi() {
        let html = r#"<html><head>
            <meta property="og:title" content="Essence of Linear Algebra" />
            <meta property="og:description" content="Visual intuition." />
            <meta property="og:image" content="https://i.ytimg.com/vi/abc123XYZ89/hqdefault.jpg" />
            <meta itemprop="datePublished" content="2024-06-15" />
            <meta itemprop="duration" content="PT12M34S" />
        </head><body>
            <span itemprop="author"><link itemprop="name" content="3Blue1Brown" /></span>
            <article><p>Body text</p></article>
        </body></html>"#;

        let video_snap = html_extract_snapshot(
            html.to_owned(),
            "https://www.youtube.com/watch?v=abc123XYZ89".to_owned(),
            false,
            true,
        );
        assert_eq!(video_snap.title.as_deref(), Some("Essence of Linear Algebra"));
        assert_eq!(video_snap.authors, vec!["3Blue1Brown"]);
        assert_eq!(
            video_snap.published_at.map(roche_core::UtcDateTime::to_rfc3339_secs).as_deref(),
            Some("2024-06-15T12:00:00Z")
        );
        // Sub-second HTML publication dates must lower over UniFFI as whole seconds.
        let subsec_snap = html_extract_snapshot(
            r#"<html><head><meta itemprop="datePublished" content="2024-06-15T12:34:56.789Z" /></head><body><p>Hi</p></body></html>"#.to_owned(),
            "https://example.org/post".to_owned(),
            false,
            false,
        );
        assert_eq!(
            subsec_snap.published_at.map(roche_core::UtcDateTime::to_rfc3339_secs).as_deref(),
            Some("2024-06-15T12:34:56Z")
        );
        assert_eq!(video_snap.release_year, Some(2024));
        assert_eq!(video_snap.duration_secs, Some(754));
        assert_eq!(video_snap.content_html, "");

        let article_snap = html_extract_snapshot(
            html.to_owned(),
            "https://example.org/essay".to_owned(),
            true,
            false,
        );
        assert!(article_snap.content_html.contains("Body text"));
        assert_eq!(article_snap.duration_secs, None);

        assert_eq!(
            html_plain_text(
                "<script>bad()</script><p>Hello &amp; <b>world</b><br/>Next</p>".to_owned()
            ),
            "Hello & world Next"
        );
        assert!(html_contains_reader_markup("<p>In <i>Nature</i></p>".to_owned()));
        assert!(!html_contains_reader_markup("Vec<P> and Box<TR> and Arc<UL>".to_owned()));
        assert!(!html_contains_reader_markup("In <i>Nature</i> and H<sub>2</sub>O".to_owned()));
    }

    #[test]
    fn test_html_reader_ast_compose_helpers_and_reading_minutes_ffi() {
        use roche_core::html::reader::ArticleBlock;

        let doc = html_parse_article_document(
            "<h1>Same Title</h1><h2>Intro</h2><p>Use <code>cargo</code> &amp; <mark>key</mark></p>"
                .to_owned(),
            Some("https://example.org/post".to_owned()),
            Some("Same Title".to_owned()),
        );
        assert_eq!(doc.outline_headings, vec!["Intro"]);
        assert_eq!(doc.ordered_heading_block_indices, vec![0]);
        assert_eq!(
            doc.blocks[1],
            ArticleBlock::Paragraph {
                html: "Use <tt>cargo</tt> &amp; <mark>key</mark>".to_owned(),
            }
        );

        assert_eq!(
            html_prepare_inline_for_compose(
                "<ins>a</ins> <q>b</q> <mark>c</mark>".to_owned(),
                None,
                Some("#3D3424".to_owned()),
            ),
            r#"<u>a</u> “b” <span style="background-color:#3D3424">c</span>"#
        );
        assert_eq!(
            html_apply_mark_background_hex("<mark>hi</mark>".to_owned(), "#E8D8B8".to_owned()),
            r#"<span style="background-color:#E8D8B8">hi</span>"#
        );
        assert_eq!(
            html_resolve_safe_anchor_href(
                "/posts/2".to_owned(),
                Some("https://example.org/posts/1".to_owned()),
            ),
            Some("https://example.org/posts/2".to_owned())
        );
        assert_eq!(html_resolve_safe_anchor_href("javascript:alert(1)".to_owned(), None), None);
        assert_eq!(
            html_strip_inline_to_plain_text("Figure <b>1</b> &amp; notes".to_owned()),
            "Figure 1 & notes"
        );
        assert_eq!(
            html_estimate_reading_minutes(format!("<p>{}</p>", "word ".repeat(460))),
            Some(2)
        );
        assert_eq!(html_estimate_reading_minutes("   ".to_owned()), None);

        let html5_doc = concat!(
            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>"#,
            r#"<article class="ltx_document"><h1>Riemann-8K</h1><section><h2>1 Introduction</h2>"#,
            r#"<p>We construct a verified Lean proof benchmark from intermediate theorem states and evaluate open-weight mathematical reasoning models across four public benchmarks.</p>"#,
            r#"<p>Fine-tuned models consistently outperform multi-attempt baselines across every evaluation suite.</p>"#,
            r#"</section></article></body></html>"#,
        );
        let arxiv_snap = html_extract_arxiv_html5_snapshot(
            html5_doc.to_owned(),
            "https://arxiv.org/html/2612.32252".to_owned(),
        )
        .expect("valid arXiv HTML5 snapshot");
        assert!(arxiv_snap.content_html.contains("<h2>1 Introduction</h2>"));
        assert!(
            html_extract_arxiv_html5_snapshot(
                "<html><body>HTML is not available for this paper.</body></html>".to_owned(),
                "https://arxiv.org/html/2612.32252".to_owned(),
            )
            .is_none()
        );
        let abstract_text = "We construct a verified Lean proof benchmark from intermediate theorem states across four public benchmarks.";
        assert!(html_is_abstract_only_paper_html(
            format!("<p>{abstract_text}</p>"),
            Some(abstract_text.to_owned()),
        ));
        assert!(!html_has_full_paper_reader_html(
            format!("<p>{abstract_text}</p>"),
            Some(abstract_text.to_owned()),
        ));
        assert!(!html_has_full_paper_reader_html("<p>Short teaser.</p>".to_owned(), None));
        assert!(!html_is_abstract_only_paper_html(
            arxiv_snap.content_html.clone(),
            Some(abstract_text.to_owned()),
        ));
        assert!(html_has_full_paper_reader_html(
            arxiv_snap.content_html,
            Some(abstract_text.to_owned()),
        ));
    }
}
