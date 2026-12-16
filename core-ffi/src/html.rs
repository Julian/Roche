// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::html::{ExtractSnapshotOptions, ExtractedSnapshot, HtmlSanitizer};
use url::Url;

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

fn parse_optional_base_url(base_url: Option<&str>) -> Option<Url> {
    let trimmed = base_url?.trim();
    if trimmed.is_empty() {
        return None;
    }
    Url::parse(trimmed).ok()
}

#[uniffi::export]
#[must_use]
pub fn html_sanitize(raw_html: String, base_url: Option<String>) -> String {
    let parsed = parse_optional_base_url(base_url.as_deref());
    HtmlSanitizer::clean_with_base(&raw_html, parsed.as_ref())
}

#[uniffi::export]
#[must_use]
pub fn html_extract_article(raw_html: String, base_url: Option<String>) -> String {
    let parsed = parse_optional_base_url(base_url.as_deref());
    HtmlSanitizer::extract_article_html_with_base(&raw_html, parsed.as_ref())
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
    fn test_html_extract_article_ffi_lifts_stylesheet_and_strips_boilerplate() {
        let page = r#"<!DOCTYPE html><html><head>
            <style>.custom-dek { font-style: italic; }</style>
        </head><body>
            <aside><article><p>Sidebar comment noise.</p></article></aside>
            <main><div class="entry-content">
                <p class="custom-dek">Lead dek.</p>
                <p>Body copy.</p>
                <div class="sharedaddy">Share on X</div>
            </div></main>
        </body></html>"#;
        let out = html_extract_article(
            page.to_owned(),
            Some("https://blog.example.org/posts/essay".to_owned()),
        );
        assert!(out.contains("<p><em>Lead dek.</em></p>"));
        assert!(out.contains("<p>Body copy.</p>"));
        assert!(!out.contains("Sidebar comment noise"));
        assert!(!out.contains("Share on X"));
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
}
