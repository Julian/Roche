pub use roche_core::html::{ExtractedSnapshot, MAX_SUMMARY_CHARS};
use roche_core::{
    feeds::youtube_html::{self, DiscoveredFeedMetadata, YouTubeWatchMetadata},
    html::HtmlSanitizer as CoreHtmlSanitizer,
};
use url::Url;

pub struct HtmlSanitizer;

impl HtmlSanitizer {
    #[must_use]
    pub fn clean(html: &str) -> String {
        CoreHtmlSanitizer::clean(html)
    }

    #[must_use]
    pub fn clean_with_base(html: &str, base_url: Option<&Url>) -> String {
        CoreHtmlSanitizer::clean_with_base(html, base_url)
    }

    #[must_use]
    pub fn plain_text_excerpt(html_or_text: &str, max_chars: usize) -> String {
        CoreHtmlSanitizer::plain_text_excerpt(html_or_text, max_chars)
    }

    #[must_use]
    pub fn plain_text_excerpt_preserving_math(html_or_text: &str, max_chars: usize) -> String {
        CoreHtmlSanitizer::plain_text_excerpt_preserving_math(html_or_text, max_chars)
    }

    #[must_use]
    pub fn format_plain_text_paragraphs_html(raw: &str) -> Option<String> {
        CoreHtmlSanitizer::format_plain_text_paragraphs_html(raw)
    }

    #[must_use]
    pub fn plain_text_truncate(plain_text: &str, max_chars: usize) -> String {
        CoreHtmlSanitizer::plain_text_truncate(plain_text, max_chars)
    }

    #[must_use]
    pub fn plain_text_excerpt_from_clean(clean_html: &str, max_chars: usize) -> String {
        CoreHtmlSanitizer::plain_text_excerpt_from_clean(clean_html, max_chars)
    }

    #[must_use]
    pub fn extract_snapshot_with_base(raw_html: &str, base_url: Option<&Url>) -> ExtractedSnapshot {
        CoreHtmlSanitizer::extract_snapshot_with_base(raw_html, base_url)
    }

    #[cfg(test)]
    #[must_use]
    pub fn extract_canonical_url_with_base(
        raw_html: &str,
        fallback_base: Option<&Url>,
    ) -> Option<Url> {
        CoreHtmlSanitizer::extract_canonical_url_with_base(raw_html, fallback_base)
    }

    #[must_use]
    pub fn extract_first_image_url_with_base(html: &str, base_url: Option<&Url>) -> Option<String> {
        CoreHtmlSanitizer::extract_first_image_url_with_base(html, base_url)
    }

    #[must_use]
    pub fn resolve_and_validate_thumbnail_url(raw: &str, base_url: Option<&Url>) -> Option<String> {
        CoreHtmlSanitizer::resolve_and_validate_thumbnail_url(raw, base_url)
    }

    /// Discovers candidate RSS/Atom/`YouTube` feed URLs and optional `YouTube` channel metadata
    /// (channel ID and channel avatar URL) from an HTML document.
    #[must_use]
    pub fn discover_feed_metadata(raw_html: &str, base_url: &Url) -> DiscoveredFeedMetadata {
        youtube_html::discover_feed_metadata(raw_html, base_url)
    }

    /// Extracts lightweight watch-page metadata (title, channel/author, description, thumbnail,
    /// duration) from a `YouTube` watch page HTML response without spawning `yt-dlp`.
    #[must_use]
    pub fn parse_youtube_watch_metadata(raw_html: &str, base_url: &Url) -> YouTubeWatchMetadata {
        youtube_html::parse_youtube_watch_metadata(raw_html, base_url)
    }

    /// Formats a plain-text description into sanitized HTML paragraphs (`<p>` / `<br>`) with
    /// escaped HTML entities and linkified public HTTP(S) URLs.
    #[must_use]
    pub fn format_plain_text_description_html(raw: &str) -> String {
        youtube_html::format_plain_text_description_html(raw)
    }
}
