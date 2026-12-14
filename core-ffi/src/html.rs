// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::html::HtmlSanitizer;
use url::Url;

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
}
