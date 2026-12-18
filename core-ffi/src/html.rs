// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::html::{
    ExtractSnapshotOptions, ExtractedSnapshot, HtmlSanitizer,
    reader::{
        ParsedArticleDocument, apply_mark_background_hex, estimate_html_reading_minutes,
        parse_html_article_document, parse_optional_base_url, prepare_inline_html_for_compose,
        resolve_safe_anchor_href, strip_inline_html_to_plain_text,
    },
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiWebPageSnapshot {
    pub title: Option<String>,
    pub author: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<String>,
    pub release_year: Option<i32>,
    pub doi: Option<String>,
    pub isbn: Option<String>,
    pub summary: Option<String>,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub canonical_url: Option<String>,
    pub duration_secs: Option<i64>,
}

impl From<ExtractedSnapshot> for FfiWebPageSnapshot {
    fn from(snap: ExtractedSnapshot) -> Self {
        let published_at = snap.published_at.map(|dt| dt.format("%Y-%m-%dT%H:%M:%SZ").to_string());
        let content_html = (!snap.content_html.trim().is_empty()).then_some(snap.content_html);
        Self {
            title: snap.title,
            author: snap.author,
            authors: snap.authors,
            published_at,
            release_year: snap.release_year,
            doi: snap.doi,
            isbn: snap.isbn,
            summary: snap.summary,
            content_html,
            thumbnail_url: snap.thumbnail_url,
            canonical_url: snap.canonical_url.map(String::from),
            duration_secs: snap.duration_secs,
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn html_sanitize(raw_html: String, base_url: Option<String>) -> String {
    let parsed = parse_optional_base_url(base_url.as_deref());
    HtmlSanitizer::clean_with_base(&raw_html, parsed.as_ref())
}

#[uniffi::export]
#[must_use]
pub fn html_preprocess_semantic_fragment(raw_html: String, base_url: Option<String>) -> String {
    let parsed = parse_optional_base_url(base_url.as_deref());
    HtmlSanitizer::preprocess_reader_fragment(&raw_html, parsed.as_ref())
}

#[uniffi::export]
#[must_use]
pub fn html_extract_snapshot(
    raw_html: String,
    page_url: String,
    include_body_html: bool,
    preserve_channel_authors: bool,
) -> FfiWebPageSnapshot {
    let parsed = parse_optional_base_url(Some(&page_url));
    HtmlSanitizer::extract_snapshot_with_options(
        &raw_html,
        parsed.as_ref(),
        ExtractSnapshotOptions { include_body_html, preserve_channel_authors },
    )
    .into()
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
    fn test_html_preprocess_semantic_fragment_ffi_strips_containers_without_ammonia_rel() {
        let raw = concat!(
            r#"<p class="author-line"><a href="https://example.org/a">Ada</a></p>"#,
            "<noscript><p>Hidden noscript</p></noscript>",
            "<template><p>Hidden template</p></template>",
            r#"<iframe src="https://www.youtube.com/embed/dQw4w9WgXcQ">inner</iframe>"#,
            r#"<p>Solve <img class="latex" src="https://example.org/eq.png" alt="x^2 + 1"></p>"#,
            r#"<p>Hi <img class="wp-smiley" src="https://example.org/s.png" alt="🙂"></p>"#,
            r#"<img class="hidden" src="https://example.org/secret.png" alt="hidden">"#,
        );
        let out = html_preprocess_semantic_fragment(
            raw.to_owned(),
            Some("https://example.org/post".to_owned()),
        );
        assert!(out.contains(r#"<p><em><a href="https://example.org/a">Ada</a></em></p>"#));
        assert!(!out.contains("noopener"));
        assert!(!out.contains("Hidden noscript"));
        assert!(!out.contains("Hidden template"));
        assert!(out.contains(r#"<figure class="video-embed">"#));
        assert!(out.contains(r#"class="latex""#));
        assert!(out.contains(r#"class="wp-smiley""#));
        assert!(!out.contains("secret.png"));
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
        assert_eq!(video_snap.published_at.as_deref(), Some("2024-06-15T12:00:00Z"));
        assert_eq!(video_snap.release_year, Some(2024));
        assert_eq!(video_snap.duration_secs, Some(754));
        assert_eq!(video_snap.content_html, None);

        let article_snap = html_extract_snapshot(
            html.to_owned(),
            "https://example.org/essay".to_owned(),
            true,
            false,
        );
        assert!(article_snap.content_html.as_deref().unwrap_or("").contains("Body text"));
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
    }
}
