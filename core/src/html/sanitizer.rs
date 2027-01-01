use std::{borrow::Cow, cell::RefCell, collections::HashSet, sync::LazyLock};

use url::Url;

use super::{
    code_lang::normalize_code_class_attr,
    dom::{self, DomElement, DomNode, ParsedHtmlDocument},
    policy::{
        META_CLEAN_CONTENT_TAGS, MathMlAttrFilter, PLAIN_TEXT_SKIP_TAGS, PROSE_CLEAN_CONTENT_TAGS,
        configure_safe_mathml, filter_mathml_layout_attr, normalize_prose_id,
    },
    pre_prose, semantic,
};
use crate::{
    document_meta::{
        ParsedPublicationDate, collapse_whitespace, extract_doi_from_text, normalize_doi,
        normalize_isbn, parse_publication_date_str, split_author_names,
        strip_prefix_ignore_ascii_case,
    },
    feeds::youtube_html::{extract_json_duration_fallbacks, parse_meta_duration_secs},
    html_escape::push_escaped_html,
    math::{normalize_plain_text, normalize_title_text},
    media_urls::{is_youtube_any_host, resolve_and_validate_thumbnail_url},
    url_guard::{
        decode_percent_utf8, resolve_public_url, resolve_url_against_base,
        sanitize_public_http_href, starts_with_http_scheme_ci, validate_public_url,
    },
};

pub const MAX_SUMMARY_CHARS: usize = 320;

thread_local! {
    static ACTIVE_BASE_URL: RefCell<Option<Url>> = const { RefCell::new(None) };
    static ACTIVE_EPUB_ASSET_PREFIX: RefCell<Option<String>> = const { RefCell::new(None) };
}

struct ActiveBaseUrlGuard {
    prev: Option<Url>,
}

impl ActiveBaseUrlGuard {
    fn push(base: Option<Url>) -> Self {
        let prev = ACTIVE_BASE_URL.with(|cell| cell.replace(base));
        Self { prev }
    }
}

impl Drop for ActiveBaseUrlGuard {
    fn drop(&mut self) {
        let prev = self.prev.take();
        ACTIVE_BASE_URL.with(|cell| {
            let _ = cell.replace(prev);
        });
    }
}

struct ActiveEpubAssetPrefixGuard {
    prev: Option<String>,
}

impl ActiveEpubAssetPrefixGuard {
    fn push(prefix: Option<String>) -> Self {
        let prev = ACTIVE_EPUB_ASSET_PREFIX.with(|cell| cell.replace(prefix));
        Self { prev }
    }
}

impl Drop for ActiveEpubAssetPrefixGuard {
    fn drop(&mut self) {
        let prev = self.prev.take();
        ACTIVE_EPUB_ASSET_PREFIX.with(|cell| {
            let _ = cell.replace(prev);
        });
    }
}

struct ThreadLocalUrlRelative;

impl ammonia::UrlRelativeEvaluate<'_> for ThreadLocalUrlRelative {
    fn evaluate<'a>(&self, url: &'a str) -> Option<Cow<'a, str>> {
        ACTIVE_BASE_URL.with(|cell| {
            cell.borrow().as_ref().map_or(Some(Cow::Borrowed(url)), |base| {
                base.join(url).ok().map(|joined| Cow::Owned(joined.into()))
            })
        })
    }
}

struct ReaderThreadLocalUrlRelative;

impl ammonia::UrlRelativeEvaluate<'_> for ReaderThreadLocalUrlRelative {
    fn evaluate<'a>(&self, url: &'a str) -> Option<Cow<'a, str>> {
        let trimmed = url.trim_start();
        if strip_prefix_ignore_ascii_case(trimmed, "#prose-").is_some_and(|rest| !rest.is_empty()) {
            return Some(Cow::Borrowed(trimmed));
        }
        ThreadLocalUrlRelative.evaluate(url)
    }
}

const READER_HIGHLIGHT_SPAN_CLASSES: [&str; 10] = [
    "syn-cm", "syn-kw", "syn-str", "syn-num", "syn-fn", "syn-ty", "syn-attr", "syn-op", "syn-del",
    "syn-add",
];

fn base_sanitizer_builder() -> ammonia::Builder<'static> {
    let mut builder = ammonia::Builder::default();
    builder.url_schemes(HashSet::from(["http", "https", "mailto"]));
    builder.add_clean_content_tags(PROSE_CLEAN_CONTENT_TAGS);
    configure_safe_mathml(&mut builder);
    builder.add_allowed_classes("figure", ["paper-equation"]);
    builder.add_allowed_classes("span", ["paper-eqno"]);
    builder.add_tag_attributes("code", ["class"]);
    builder.add_generic_attributes(["id"]);
    builder.set_tag_attribute_value("img", "referrerpolicy", "no-referrer");
    builder.set_tag_attribute_value("img", "loading", "lazy");
    builder.set_tag_attribute_value("img", "decoding", "async");
    builder.url_relative(ammonia::UrlRelative::Custom(Box::new(ThreadLocalUrlRelative)));
    builder
}

enum CommonAttrFilter<'a> {
    Keep(Cow<'a, str>),
    Drop,
    NotHandled,
}

fn filter_common_non_url_attr<'a>(
    element: &str,
    attribute: &str,
    value: &'a str,
) -> CommonAttrFilter<'a> {
    if attribute.eq_ignore_ascii_case("id") {
        return normalize_prose_id(value).map_or(CommonAttrFilter::Drop, CommonAttrFilter::Keep);
    }
    if element.eq_ignore_ascii_case("code") && attribute.eq_ignore_ascii_case("class") {
        return normalize_code_class_attr(value)
            .map_or(CommonAttrFilter::Drop, |v| CommonAttrFilter::Keep(Cow::Owned(v)));
    }
    match filter_mathml_layout_attr(element, attribute, value) {
        MathMlAttrFilter::Keep(v) => CommonAttrFilter::Keep(v),
        MathMlAttrFilter::Drop => CommonAttrFilter::Drop,
        MathMlAttrFilter::NotHandled => CommonAttrFilter::NotHandled,
    }
}

fn filter_common_sanitized_attr<'a>(
    element: &str,
    attribute: &str,
    value: &'a str,
) -> Option<Cow<'a, str>> {
    match filter_common_non_url_attr(element, attribute, value) {
        CommonAttrFilter::Keep(v) => return Some(v),
        CommonAttrFilter::Drop => return None,
        CommonAttrFilter::NotHandled => {}
    }
    ACTIVE_BASE_URL.with(|cell| {
        HtmlSanitizer::filter_sanitized_url_attr(element, attribute, value, cell.borrow().as_ref())
    })
}

fn filter_epub_sanitized_attr<'a>(
    element: &str,
    attribute: &str,
    value: &'a str,
) -> Option<Cow<'a, str>> {
    if element.eq_ignore_ascii_case("a") && attribute.eq_ignore_ascii_case("rel") {
        return (value == "noopener noreferrer").then_some(Cow::Borrowed("noopener noreferrer"));
    }
    if element.eq_ignore_ascii_case("pre") && attribute.eq_ignore_ascii_case("tabindex") {
        return (value == "0").then_some(Cow::Borrowed("0"));
    }
    match filter_common_non_url_attr(element, attribute, value) {
        CommonAttrFilter::Keep(v) => return Some(v),
        CommonAttrFilter::Drop => return None,
        CommonAttrFilter::NotHandled => {}
    }
    if element.eq_ignore_ascii_case("img") && attribute.eq_ignore_ascii_case("src") {
        let archive_path = crate::epub::parse_epub_asset_path(value)?;
        let encoded = crate::epub::encode_epub_archive_path(&archive_path);
        return ACTIVE_EPUB_ASSET_PREFIX.with(|cell| {
            let borrowed = cell.borrow();
            let prefix = borrowed.as_deref().unwrap_or(crate::epub::EPUB_ASSET_SCHEME);
            Some(Cow::Owned(format!("{prefix}{encoded}")))
        });
    }
    if element.eq_ignore_ascii_case("a") && attribute.eq_ignore_ascii_case("href") {
        let trimmed = value.trim();
        if let Some(crate::epub::EpubLinkTarget::Spine { spine_index, fragment }) =
            crate::epub::parse_epub_internal_href(trimmed)
        {
            return Some(Cow::Owned(crate::epub::format_epub_spine_href(
                spine_index,
                fragment.as_deref(),
            )));
        }
        if let Some(frag) = trimmed.strip_prefix('#') {
            return normalize_prose_id(frag).map(|id| Cow::Owned(format!("#{id}")));
        }
        if !crate::url_guard::has_ascii_control_byte(trimmed)
            && strip_prefix_ignore_ascii_case(trimmed, "mailto:")
                .is_some_and(|rest| !rest.is_empty())
        {
            return Some(Cow::Borrowed(trimmed));
        }
        return sanitize_public_http_href(trimmed).map(|clean| Cow::Owned(clean.to_owned()));
    }
    if attribute.eq_ignore_ascii_case("src")
        || attribute.eq_ignore_ascii_case("poster")
        || attribute.eq_ignore_ascii_case("cite")
        || attribute.eq_ignore_ascii_case("href")
    {
        return None;
    }
    Some(Cow::Borrowed(value))
}

fn build_epub_sanitizer_builder(allow_highlight_spans: bool) -> ammonia::Builder<'static> {
    let mut builder = base_sanitizer_builder();
    builder.url_schemes(HashSet::from(["http", "https", "mailto", "epub-asset"]));
    builder.url_relative(ammonia::UrlRelative::PassThrough);
    builder.rm_tags(["area", "map"]);
    builder.link_rel(None);
    builder.add_tag_attributes("a", ["rel"]);
    builder.add_tag_attributes("pre", ["tabindex"]);
    builder.add_allowed_classes("a", ["epub-noteref", "epub-backlink"]);
    if allow_highlight_spans {
        builder.add_allowed_classes("span", READER_HIGHLIGHT_SPAN_CLASSES);
    }
    builder.attribute_filter(filter_epub_sanitized_attr);
    builder
}

fn build_reader_sanitizer_builder(allow_highlight_spans: bool) -> ammonia::Builder<'static> {
    let mut builder = base_sanitizer_builder();
    builder.add_allowed_classes("figure", ["video-embed"]);
    builder.url_relative(ammonia::UrlRelative::Custom(Box::new(ReaderThreadLocalUrlRelative)));
    builder.link_rel(None);
    builder.add_tag_attributes("a", ["rel"]);
    builder.add_tag_attributes("pre", ["tabindex"]);
    if allow_highlight_spans {
        builder.add_allowed_classes("span", READER_HIGHLIGHT_SPAN_CLASSES);
    }
    builder.attribute_filter(|element, attribute, value| {
        if element.eq_ignore_ascii_case("a") && attribute.eq_ignore_ascii_case("rel") {
            return (value == "noopener noreferrer")
                .then_some(Cow::Borrowed("noopener noreferrer"));
        }
        if element.eq_ignore_ascii_case("pre") && attribute.eq_ignore_ascii_case("tabindex") {
            return (value == "0").then_some(Cow::Borrowed("0"));
        }
        filter_common_sanitized_attr(element, attribute, value)
    });
    builder
}

static SANITIZER_BUILDER: LazyLock<ammonia::Builder<'static>> = LazyLock::new(|| {
    let mut builder = base_sanitizer_builder();
    builder.add_allowed_classes("figure", ["video-embed"]);
    builder.attribute_filter(filter_common_sanitized_attr);
    builder
});

static READER_SANITIZER_BUILDER: LazyLock<ammonia::Builder<'static>> =
    LazyLock::new(|| build_reader_sanitizer_builder(false));

static READER_HIGHLIGHT_SANITIZER_BUILDER: LazyLock<ammonia::Builder<'static>> =
    LazyLock::new(|| build_reader_sanitizer_builder(true));

static EPUB_SANITIZER_BUILDER: LazyLock<ammonia::Builder<'static>> =
    LazyLock::new(|| build_epub_sanitizer_builder(false));

static EPUB_HIGHLIGHT_SANITIZER_BUILDER: LazyLock<ammonia::Builder<'static>> =
    LazyLock::new(|| build_epub_sanitizer_builder(true));

static READER_ALLOWED_TAGS: LazyLock<HashSet<&'static str>> =
    LazyLock::new(|| READER_SANITIZER_BUILDER.clone_tags());

static READER_CLEAN_CONTENT_TAGS: LazyLock<HashSet<&'static str>> =
    LazyLock::new(|| READER_SANITIZER_BUILDER.clone_clean_content_tags());

pub struct HtmlSanitizer;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ExtractSnapshotOptions {
    /// Whether to extract and sanitize the primary article body HTML.
    pub include_body_html: bool,
    /// When `true`, preserves channel/handle author names (microdata `[itemprop=author]`,
    /// `<meta name="author">`, and JSON-LD `author`) without person-name heuristic filtering
    /// and extracts video duration metadata.
    pub preserve_channel_authors: bool,
}

impl Default for ExtractSnapshotOptions {
    fn default() -> Self {
        Self { include_body_html: true, preserve_channel_authors: false }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ExtractedSnapshot {
    pub title: Option<String>,
    pub author: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<crate::UtcDateTime>,
    pub release_year: Option<i32>,
    pub doi: Option<String>,
    pub isbn: Option<String>,
    pub summary: Option<String>,
    pub content_html: String,
    pub thumbnail_url: Option<String>,
    pub canonical_url: Option<Url>,
    pub duration_secs: Option<i64>,
}

#[derive(Default)]
struct HtmlMetaAccumulator {
    citation_title: Option<String>,
    title: Option<String>,
    og_title: Option<String>,
    twitter_title: Option<String>,
    citation_authors: Vec<String>,
    dc_creators: Vec<String>,
    meta_authors: Vec<String>,
    meta_channel_authors: Vec<String>,
    microdata_authors: Vec<String>,
    microdata_channel_authors: Vec<String>,
    citation_abstract: Option<String>,
    meta_desc: Option<String>,
    og_desc: Option<String>,
    twitter_desc: Option<String>,
    raw_meta_images: Vec<String>,
    saw_base_href: bool,
    base_href: Option<Url>,
    canonical_link: Option<Url>,
    og_url: Option<Url>,
    citation_date: Option<ParsedPublicationDate>,
    meta_date: Option<ParsedPublicationDate>,
    itemprop_date: Option<ParsedPublicationDate>,
    time_date: Option<ParsedPublicationDate>,
    meta_duration_secs: Option<i64>,
    doi: Option<String>,
    isbn: Option<String>,
}

impl HtmlSanitizer {
    #[must_use]
    pub fn clean(html: &str) -> String {
        Self::clean_with_base(html, None)
    }

    #[must_use]
    pub fn clean_with_base(html: &str, base_url: Option<&Url>) -> String {
        let valid_base = base_url.filter(|base| validate_public_url(base).is_ok());
        let prepared = semantic::preprocess_semantic_fragment(html, valid_base);
        Self::sanitize_prepared_html_with_valid_base(&prepared, valid_base)
    }

    /// Extracts the primary article body from a full HTML5 webpage, applying inline `<style>`
    /// typographic rules, boilerplate stripping, video-embed rewriting, and `ammonia` sanitization.
    #[cfg(test)]
    #[must_use]
    fn extract_article_html_with_base(raw_html: &str, base_url: Option<&Url>) -> String {
        let valid_base = base_url.filter(|base| validate_public_url(base).is_ok());
        let doc = dom::parse_html_document(raw_html);
        let css_rules = semantic::parse_stylesheet_typographic_rules_from_dom(&doc);
        let body_nodes = doc.into_body_children();
        let preprocessed = semantic::preprocess_parsed_dom(
            body_nodes,
            &css_rules,
            valid_base,
            semantic::PreprocessDomOptions {
                extract_article: true,
                ..semantic::PreprocessDomOptions::default()
            },
        );
        Self::sanitize_prepared_html_with_valid_base(&preprocessed.html, valid_base)
    }

    fn sanitize_prepared_html_with_valid_base(html: &str, valid_base: Option<&Url>) -> String {
        let _guard = ActiveBaseUrlGuard::push(valid_base.cloned());
        SANITIZER_BUILDER.clean(html).to_string()
    }

    pub(super) fn is_reader_allowed_tag(tag: &str) -> bool {
        READER_ALLOWED_TAGS.contains(tag)
    }

    pub(super) fn is_reader_clean_content_tag(tag: &str) -> bool {
        READER_CLEAN_CONTENT_TAGS.contains(tag)
    }

    pub(crate) fn sanitize_epub_chapter_html(
        html: &str,
        asset_url_prefix: Option<String>,
        allow_highlight_spans: bool,
    ) -> String {
        let _guard = ActiveEpubAssetPrefixGuard::push(asset_url_prefix);
        let builder = if allow_highlight_spans {
            &*EPUB_HIGHLIGHT_SANITIZER_BUILDER
        } else {
            &*EPUB_SANITIZER_BUILDER
        };
        builder.clean(html).to_string()
    }

    pub(super) fn sanitize_reader_html_with_valid_base(
        html: &str,
        valid_base: Option<&Url>,
        allow_highlight_spans: bool,
    ) -> String {
        let _guard = ActiveBaseUrlGuard::push(valid_base.cloned());
        let builder = if allow_highlight_spans {
            &*READER_HIGHLIGHT_SANITIZER_BUILDER
        } else {
            &*READER_SANITIZER_BUILDER
        };
        builder.clean(html).to_string()
    }

    fn filter_sanitized_url_attr<'a>(
        element: &str,
        attribute: &str,
        value: &'a str,
        valid_base: Option<&Url>,
    ) -> Option<Cow<'a, str>> {
        let is_href = attribute.eq_ignore_ascii_case("href");
        let is_media_or_cite = attribute.eq_ignore_ascii_case("src")
            || attribute.eq_ignore_ascii_case("poster")
            || attribute.eq_ignore_ascii_case("cite");
        if !is_href && !is_media_or_cite {
            return Some(Cow::Borrowed(value));
        }
        let trimmed = value.trim();
        if trimmed.is_empty() {
            return None;
        }
        if is_href && (element.eq_ignore_ascii_case("a") || element.eq_ignore_ascii_case("area")) {
            if trimmed.starts_with('#') {
                return Some(Cow::Borrowed(trimmed));
            }
            if strip_prefix_ignore_ascii_case(trimmed, "mailto:")
                .is_some_and(|rest| !rest.is_empty())
            {
                return Some(Cow::Borrowed(trimmed));
            }
        }
        let resolved = resolve_url_against_base(trimmed, valid_base)?;
        sanitize_public_http_href(resolved.as_str())?;
        Some(Cow::Owned(resolved.into()))
    }

    /// Extracts full whitespace-collapsed, entity-decoded plain text from an HTML fragment or
    /// document, skipping `<script>`, `<style>`, `<noscript>`, `<template>`, `<svg>`, and other
    /// non-prose container elements.
    #[must_use]
    pub fn plain_text(html_or_text: &str) -> String {
        if html_or_text.trim().is_empty() {
            return String::new();
        }
        if !html_or_text.contains('<') && !html_or_text.contains('&') {
            return collapse_whitespace(html_or_text);
        }
        let nodes = dom::parse_html_fragment(html_or_text);
        dom::extract_plain_text(&nodes, &PLAIN_TEXT_SKIP_TAGS)
    }

    /// Converts raw HTML into a single-line plain-text excerpt of at most `max_chars` characters
    /// in a single `html5ever` fragment parse, skipping `<script>`, `<style>`, `<noscript>`,
    /// `<template>`, `<svg>`, `MathML` annotations, and other non-prose containers.
    #[must_use]
    pub fn plain_text_excerpt(html_or_text: &str, max_chars: usize) -> String {
        if html_or_text.trim().is_empty() || max_chars == 0 {
            return String::new();
        }
        if !html_or_text.contains('<') && !html_or_text.contains('&') {
            return Self::plain_text_truncate(html_or_text, max_chars);
        }
        let nodes = dom::parse_html_fragment(html_or_text);
        dom::extract_plain_text_excerpt_skipping(&nodes, max_chars, &PLAIN_TEXT_SKIP_TAGS)
    }

    /// Converts HTML or math/generic-bearing text into a single-line plain-text excerpt of at most
    /// `max_chars` characters without letting `ammonia` corrupt `$...$` inequalities or generic
    /// type syntax (`Vec<T>`, `Result<T, E>`, `Option<U>`).
    #[must_use]
    pub fn plain_text_excerpt_preserving_math(html_or_text: &str, max_chars: usize) -> String {
        if html_or_text.trim().is_empty() || max_chars == 0 {
            return String::new();
        }
        let clean = normalize_plain_text(html_or_text);
        Self::plain_text_truncate(&clean, max_chars)
    }

    /// Converts Atom `type="text"` content/summary into escaped HTML paragraphs, preserving
    /// intentional single line breaks as `<br>` while escaping `<`, `>`, and `&`.
    #[must_use]
    pub(crate) fn format_atom_plain_text_html(raw: &str) -> Option<String> {
        let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
        let mut out = String::new();
        let mut para_lines: Vec<String> = Vec::new();
        let flush = |out: &mut String, lines: &mut Vec<String>| {
            if lines.is_empty() {
                return;
            }
            out.push_str("<p>");
            for (idx, line) in lines.iter().enumerate() {
                if idx > 0 {
                    out.push_str("<br>");
                }
                push_escaped_html(out, line);
            }
            out.push_str("</p>");
            lines.clear();
        };
        for line in normalized.split('\n') {
            let collapsed = collapse_whitespace(line);
            if collapsed.is_empty() {
                flush(&mut out, &mut para_lines);
            } else {
                para_lines.push(collapsed);
            }
        }
        flush(&mut out, &mut para_lines);
        (!out.is_empty()).then_some(out)
    }

    /// Collapses whitespace and truncates an already-plain-text string without running HTML tag stripping.
    #[must_use]
    pub fn plain_text_truncate(plain_text: &str, max_chars: usize) -> String {
        if plain_text.trim().is_empty() || max_chars == 0 {
            return String::new();
        }
        let collapsed = collapse_whitespace(plain_text);
        dom::truncate_excerpt(&collapsed, max_chars)
    }

    /// Extracts a plain-text excerpt from already-sanitized HTML, stripping all markup tags,
    /// decoding character/entity references, collapsing whitespace, and truncating at `max_chars`.
    #[must_use]
    pub fn plain_text_excerpt_from_clean(clean_html: &str, max_chars: usize) -> String {
        if clean_html.trim().is_empty() || max_chars == 0 {
            return String::new();
        }
        let nodes = dom::parse_html_fragment(clean_html);
        dom::extract_plain_text_excerpt(&nodes, max_chars)
    }

    /// Extracts `<title>`, `<meta name="description">` / `<meta property="og:description">`,
    /// bibliographic/JSON-LD metadata, and sanitized `content_html` from a raw HTML5 document in
    /// a single `html5ever` parse followed by one final `ammonia` sanitization pass.
    #[cfg(test)]
    #[must_use]
    fn extract_snapshot(raw_html: &str) -> ExtractedSnapshot {
        Self::extract_snapshot_with_base(raw_html, None)
    }

    #[must_use]
    pub fn extract_snapshot_with_base(raw_html: &str, base_url: Option<&Url>) -> ExtractedSnapshot {
        Self::extract_snapshot_with_options(raw_html, base_url, ExtractSnapshotOptions::default())
    }

    /// Extracts `<title>`, meta/microdata/JSON-LD bibliographic & video metadata, and optionally
    /// sanitized article `content_html` from a raw HTML5 document in a single `html5ever` parse.
    #[must_use]
    pub fn extract_snapshot_with_options(
        raw_html: &str,
        base_url: Option<&Url>,
        options: ExtractSnapshotOptions,
    ) -> ExtractedSnapshot {
        if pre_prose::is_raw_plain_text_document(raw_html) {
            return Self::extract_plain_text_snapshot(raw_html, base_url, options);
        }

        let doc = dom::parse_html_document(raw_html);
        Self::extract_snapshot_from_parsed_dom(raw_html, doc, base_url, options)
    }

    fn extract_snapshot_from_parsed_dom(
        raw_html: &str,
        doc: ParsedHtmlDocument,
        base_url: Option<&Url>,
        options: ExtractSnapshotOptions,
    ) -> ExtractedSnapshot {
        let mut acc = Self::collect_title_and_meta(&doc, base_url);
        let mut jsonld = Self::extract_jsonld_metadata_from_dom(&doc);

        let base_href = acc.base_href.take();
        let canonical_url = acc.canonical_link.take().or_else(|| acc.og_url.take());
        let effective_base = base_href.as_ref().or(base_url).or(canonical_url.as_ref());

        let title = acc
            .citation_title
            .take()
            .or_else(|| acc.og_title.take())
            .or_else(|| acc.twitter_title.take())
            .or_else(|| acc.title.take())
            .or_else(|| jsonld.title.take());
        let authors =
            resolve_snapshot_authors(&mut acc, &mut jsonld, options.preserve_channel_authors);
        let author = (!authors.is_empty()).then(|| authors.join(", "));

        let best_date = acc
            .citation_date
            .or(acc.meta_date)
            .or(acc.itemprop_date)
            .or(jsonld.date)
            .or(acc.time_date);
        let published_at = best_date.and_then(|d| d.published_at);
        let release_year = best_date
            .and_then(|d| d.release_year)
            .or_else(|| published_at.map(crate::UtcDateTime::year));
        let doi = acc.doi.take().or_else(|| jsonld.doi.take()).or_else(|| {
            base_url.and_then(|u| {
                normalize_doi(u.as_str())
                    .or_else(|| extract_doi_from_text(&decode_percent_utf8(u.path())))
                    .or_else(|| {
                        u.query_pairs().find_map(|(k, v)| {
                            k.eq_ignore_ascii_case("doi").then(|| normalize_doi(&v)).flatten()
                        })
                    })
            })
        });
        let isbn = acc.isbn.take().or_else(|| jsonld.isbn.take());
        let meta_image = resolve_preferred_meta_thumbnail_url(&acc.raw_meta_images, effective_base);
        let meta_summary = resolve_preferred_meta_summary(
            acc.citation_abstract.take(),
            acc.meta_desc.take(),
            acc.og_desc.take(),
            acc.twitter_desc.take(),
        );

        let is_yt = base_url.is_some_and(|u| is_youtube_any_host(u.host_str()))
            || canonical_url.as_ref().is_some_and(|u| is_youtube_any_host(u.host_str()));
        let duration_secs = if options.preserve_channel_authors || is_yt {
            acc.meta_duration_secs.or_else(|| extract_json_duration_fallbacks(raw_html, None))
        } else {
            None
        };

        let (content_html, thumbnail_url, summary) = if options.include_body_html {
            Self::extract_snapshot_body_and_fallbacks(doc, effective_base, meta_image, meta_summary)
        } else {
            (String::new(), meta_image, meta_summary)
        };

        ExtractedSnapshot {
            title,
            author,
            authors,
            published_at,
            release_year,
            doi,
            isbn,
            summary,
            content_html,
            thumbnail_url,
            canonical_url,
            duration_secs,
        }
    }

    fn extract_plain_text_snapshot(
        raw_text: &str,
        base_url: Option<&Url>,
        options: ExtractSnapshotOptions,
    ) -> ExtractedSnapshot {
        let doi = base_url.and_then(|u| {
            normalize_doi(u.as_str())
                .or_else(|| extract_doi_from_text(&decode_percent_utf8(u.path())))
                .or_else(|| {
                    u.query_pairs().find_map(|(k, v)| {
                        k.eq_ignore_ascii_case("doi").then(|| normalize_doi(&v)).flatten()
                    })
                })
        });
        let nodes = pre_prose::raw_plain_text_to_dom(raw_text);
        let title = pre_prose::leading_plain_text_heading_title(&nodes);
        let summary = dom::extract_first_paragraph_from_nodes(&nodes)
            .map(|p| Self::plain_text_truncate(&p, MAX_SUMMARY_CHARS))
            .filter(|s| !s.is_empty())
            .or_else(|| {
                let excerpt = dom::extract_plain_text_excerpt(&nodes, MAX_SUMMARY_CHARS);
                (!excerpt.is_empty()).then_some(excerpt)
            });
        let content_html = if options.include_body_html {
            let mut serialized = String::with_capacity(raw_text.len().clamp(256, 8192));
            dom::serialize_nodes(&nodes, &mut serialized);
            let valid_base = base_url.filter(|base| validate_public_url(base).is_ok());
            Self::sanitize_prepared_html_with_valid_base(&serialized, valid_base)
        } else {
            String::new()
        };
        ExtractedSnapshot {
            title,
            author: None,
            authors: Vec::new(),
            published_at: None,
            release_year: None,
            doi,
            isbn: None,
            summary,
            content_html,
            thumbnail_url: None,
            canonical_url: None,
            duration_secs: None,
        }
    }

    fn extract_snapshot_body_and_fallbacks(
        doc: ParsedHtmlDocument,
        effective_base: Option<&Url>,
        meta_image: Option<String>,
        meta_summary: Option<String>,
    ) -> (String, Option<String>, Option<String>) {
        let css_rules = semantic::parse_stylesheet_typographic_rules_from_dom(&doc);
        let body_nodes = doc.into_body_children();
        let valid_base = effective_base.filter(|base| validate_public_url(base).is_ok());
        let preprocessed = semantic::preprocess_parsed_dom(
            body_nodes,
            &css_rules,
            valid_base,
            semantic::PreprocessDomOptions {
                extract_article: true,
                find_first_image: meta_image.is_none(),
                extract_summary_fallbacks: meta_summary.is_none(),
                preserve_img_class: false,
                ..semantic::PreprocessDomOptions::default()
            },
        );
        let sanitized =
            Self::sanitize_prepared_html_with_valid_base(&preprocessed.html, valid_base);
        let thumb = meta_image.or(preprocessed.first_thumbnail);
        let sum = meta_summary
            .or_else(|| {
                preprocessed
                    .first_paragraph
                    .map(|p| Self::plain_text_truncate(&p, MAX_SUMMARY_CHARS))
                    .filter(|s| !s.is_empty())
            })
            .or(preprocessed.plain_text_fallback);
        (sanitized, thumb, sum)
    }

    fn collect_title_and_meta(
        doc: &ParsedHtmlDocument,
        base_url: Option<&Url>,
    ) -> HtmlMetaAccumulator {
        let mut acc = HtmlMetaAccumulator::default();
        Self::walk_meta_nodes(&doc.nodes, false, false, base_url, &mut acc);
        acc
    }

    fn walk_meta_nodes(
        nodes: &[DomNode],
        inside_author: bool,
        in_head: bool,
        base_url: Option<&Url>,
        acc: &mut HtmlMetaAccumulator,
    ) {
        for node in nodes {
            let DomNode::Element(el) = node else {
                continue;
            };
            if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
                continue;
            }
            let child_inside_author = inside_author
                || el.attr("itemprop").is_some_and(|v| {
                    v.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("author"))
                });
            let child_in_head =
                (in_head && !matches!(el.tag.as_str(), "body" | "object")) || el.tag == "head";
            match el.tag.as_str() {
                "title" if acc.title.is_none() => {
                    let clean = normalize_title_text(&el.plain_text());
                    if !clean.is_empty() {
                        acc.title = Some(clean);
                    }
                }
                "base" if in_head && !acc.saw_base_href => {
                    if let Some(raw_href) = el.attr("href") {
                        acc.saw_base_href = true;
                        let trimmed_href = raw_href.trim();
                        if !trimmed_href.is_empty()
                            && trimmed_href.len() <= crate::url_guard::MAX_SYNC_URL_LEN
                            && base_url.is_none_or(|b| validate_public_url(b).is_ok())
                            && let Some(resolved) = resolve_public_url(trimmed_href, base_url)
                            && resolved.as_str().len() <= crate::url_guard::MAX_SYNC_URL_LEN
                            && base_url.is_none_or(|b| b.origin() == resolved.origin())
                        {
                            acc.base_href = Some(resolved);
                        }
                    }
                }
                "meta" => Self::inspect_meta_element(el, inside_author, base_url, acc),
                "link" => Self::inspect_link_element(el, inside_author, base_url, acc),
                "time" if acc.time_date.is_none() => {
                    if let Some(dt_attr) = el.attr("datetime")
                        && let Some(parsed) = parse_publication_date_str(dt_attr)
                    {
                        acc.time_date = Some(parsed);
                    }
                }
                _ => {}
            }
            if !el.children.is_empty() {
                Self::walk_meta_nodes(
                    &el.children,
                    child_inside_author,
                    child_in_head,
                    base_url,
                    acc,
                );
            }
        }
    }

    fn inspect_link_element(
        el: &DomElement,
        inside_author: bool,
        base_url: Option<&Url>,
        acc: &mut HtmlMetaAccumulator,
    ) {
        if acc.canonical_link.is_none()
            && el.attr("rel").is_some_and(|v| {
                v.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("canonical"))
            })
        {
            acc.canonical_link = el.attr("href").and_then(|raw| resolve_public_url(raw, base_url));
        }
        if inside_author
            && el
                .attr("itemprop")
                .is_some_and(|v| v.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("name")))
            && let Some(raw_content) = el.attr("content")
        {
            record_microdata_author(raw_content, acc);
        }
    }

    fn extract_jsonld_metadata_from_dom(doc: &ParsedHtmlDocument) -> JsonLdMetadata {
        let mut out = JsonLdMetadata::default();
        let mut inspected = 0usize;
        dom::walk_elements(&doc.nodes, &["svg", "noscript", "template", "math"], &mut |el| {
            if inspected >= 12 {
                return false;
            }
            if el.tag == "script"
                && el.attr("type").is_some_and(|t| t.to_ascii_lowercase().contains("ld+json"))
            {
                inspected += 1;
                let raw = el.plain_text();
                let json_text = raw.trim();
                if !json_text.is_empty()
                    && json_text.len() <= 256_000
                    && let Ok(val) = serde_json::from_str::<serde_json::Value>(json_text)
                {
                    Self::collect_jsonld_value(&val, &mut out, 0);
                }
            }
            true
        });
        out
    }

    fn collect_jsonld_value(val: &serde_json::Value, out: &mut JsonLdMetadata, depth: usize) {
        if depth > 4 {
            return;
        }
        match val {
            serde_json::Value::Array(arr) => {
                for item in arr.iter().take(24) {
                    Self::collect_jsonld_value(item, out, depth + 1);
                }
            }
            serde_json::Value::Object(map) => {
                if let Some(graph) = map.get("@graph") {
                    Self::collect_jsonld_value(graph, out, depth + 1);
                }
                if out.title.is_none() {
                    for key in ["headline", "name"] {
                        if let Some(raw_title) = map.get(key).and_then(serde_json::Value::as_str) {
                            let clean = normalize_title_text(raw_title);
                            if !clean.is_empty() {
                                out.title = Some(clean);
                                break;
                            }
                        }
                    }
                }
                if out.date.is_none() {
                    for key in ["datePublished", "dateCreated", "uploadDate"] {
                        if let Some(raw_date) = map.get(key).and_then(serde_json::Value::as_str)
                            && let Some(parsed) = parse_publication_date_str(raw_date)
                        {
                            out.date = Some(parsed);
                            break;
                        }
                    }
                }
                if let Some(author_val) = map.get("author") {
                    if out.authors.is_empty() {
                        collect_jsonld_authors(author_val, &mut out.authors);
                    }
                    if out.raw_authors.is_empty() {
                        collect_jsonld_raw_authors(author_val, &mut out.raw_authors);
                    }
                }
                if out.isbn.is_none()
                    && let Some(raw_isbn) = map.get("isbn").and_then(serde_json::Value::as_str)
                {
                    out.isbn = normalize_isbn(raw_isbn);
                }
                if out.doi.is_none() {
                    for key in ["doi", "identifier", "sameAs"] {
                        if let Some(val) = map.get(key)
                            && let Some(doi) = extract_jsonld_doi(val)
                        {
                            out.doi = Some(doi);
                            break;
                        }
                    }
                }
            }
            _ => {}
        }
    }

    fn inspect_meta_element(
        el: &DomElement,
        inside_author: bool,
        base_url: Option<&Url>,
        acc: &mut HtmlMetaAccumulator,
    ) {
        let mut attr_names: Vec<(bool, String)> = Vec::new();
        let mut itemprop_tokens: Vec<String> = Vec::new();
        let mut attr_content: Option<&str> = None;

        for (key, val) in &el.attrs {
            if key.eq_ignore_ascii_case("name") || key.eq_ignore_ascii_case("property") {
                let trimmed = val.trim();
                if !trimmed.is_empty() {
                    attr_names
                        .push((key.eq_ignore_ascii_case("name"), trimmed.to_ascii_lowercase()));
                }
            } else if key.eq_ignore_ascii_case("itemprop") {
                for tok in val.split_whitespace() {
                    itemprop_tokens.push(tok.to_ascii_lowercase());
                }
            } else if key.eq_ignore_ascii_case("content") {
                attr_content = Some(val.as_str());
            }
        }

        if attr_names.is_empty() && itemprop_tokens.is_empty() {
            return;
        }
        let Some(content) = attr_content.map(|c| c.trim().to_owned()).filter(|c| !c.is_empty())
        else {
            return;
        };

        for (is_name_attr, lower) in attr_names {
            Self::apply_named_meta_tag(is_name_attr, &lower, &content, base_url, acc);
        }
        for tok in itemprop_tokens {
            match tok.as_str() {
                "name" if inside_author => record_microdata_author(&content, acc),
                "datepublished" | "uploaddate" if acc.itemprop_date.is_none() => {
                    acc.itemprop_date = parse_publication_date_str(&content);
                }
                "duration" if acc.meta_duration_secs.is_none() => {
                    acc.meta_duration_secs = parse_meta_duration_secs(&content);
                }
                _ => {}
            }
        }
    }

    fn apply_named_meta_tag(
        is_name_attr: bool,
        lower: &str,
        content: &str,
        base_url: Option<&Url>,
        acc: &mut HtmlMetaAccumulator,
    ) {
        match lower {
            "citation_title" if acc.citation_title.is_none() => {
                let clean = normalize_title_text(content);
                if !clean.is_empty() {
                    acc.citation_title = Some(clean);
                }
            }
            "og:title" if acc.og_title.is_none() => {
                let clean = normalize_title_text(content);
                if !clean.is_empty() {
                    acc.og_title = Some(clean);
                }
            }
            "twitter:title" if acc.twitter_title.is_none() => {
                let clean = normalize_title_text(content);
                if !clean.is_empty() {
                    acc.twitter_title = Some(clean);
                }
            }
            "citation_abstract" if acc.citation_abstract.is_none() => {
                acc.citation_abstract = Some(content.to_owned());
            }
            "description" if acc.meta_desc.is_none() => {
                acc.meta_desc = Some(content.to_owned());
            }
            "og:description" if acc.og_desc.is_none() => {
                acc.og_desc = Some(content.to_owned());
            }
            "twitter:description" if acc.twitter_desc.is_none() => {
                acc.twitter_desc = Some(content.to_owned());
            }
            "citation_author" => {
                let clean = normalize_plain_text(content);
                if !clean.is_empty() && !starts_with_http_scheme_ci(&clean) {
                    acc.citation_authors.push(clean);
                }
            }
            "dc.creator" | "dcterms.creator" => {
                collect_split_or_raw_author(content, &mut acc.dc_creators);
            }
            "author" | "authors" | "article:author" | "article-author" | "byl" => {
                if is_name_attr
                    && lower == "author"
                    && let Some(clean) = clean_video_channel_name(content)
                {
                    acc.meta_channel_authors.push(clean);
                }
                collect_split_or_raw_author(content, &mut acc.meta_authors);
            }
            "citation_publication_date" | "citation_date" | "citation_online_date"
                if acc.citation_date.is_none() =>
            {
                acc.citation_date = parse_publication_date_str(content);
            }
            "article:published_time"
            | "og:article:published_time"
            | "pubdate"
            | "publishdate"
            | "publish_date"
            | "datepublished"
            | "dc.date"
            | "dc.date.issued"
            | "dcterms.issued"
            | "dcterms.created"
            | "sailthru.date"
            | "date"
                if acc.meta_date.is_none() =>
            {
                acc.meta_date = parse_publication_date_str(content);
            }
            "citation_doi" | "prism.doi" | "doi" if acc.doi.is_none() => {
                acc.doi = normalize_doi(content);
            }
            "dc.identifier" | "dcterms.identifier" if acc.doi.is_none() => {
                acc.doi = normalize_doi(content).or_else(|| extract_doi_from_text(content));
            }
            "citation_isbn" | "book:isbn" | "books:isbn" | "isbn" if acc.isbn.is_none() => {
                acc.isbn = normalize_isbn(content);
            }
            "og:image"
            | "og:image:secure_url"
            | "og:image:url"
            | "twitter:image"
            | "twitter:image:src"
                if acc.raw_meta_images.len() < 16 =>
            {
                acc.raw_meta_images.push(content.to_owned());
            }
            "og:url" if acc.og_url.is_none() => {
                acc.og_url = resolve_public_url(content, base_url);
            }
            _ => {}
        }
    }
}

/// Extracts a validated preview thumbnail URL from HTML `<head>` meta tags.
///
/// Performs a lightweight DOM pass that inspects only `<meta>` image tags (`og:image`,
/// `og:image:secure_url`, `og:image:url`, `twitter:image`, `twitter:image:src`) plus optional
/// `<link rel="canonical">` / `og:url` base hints—skipping JSON-LD, bibliographic metadata,
/// summary extraction, and body `<img>` fallbacks. Prefers the first valid HTTPS candidate over
/// cleartext HTTP candidates and enforces full SSRF, length, non-thumbnail, and relative-URL
/// validation.
#[must_use]
pub fn extract_preview_thumbnail_from_html(html: &str, base_url: Option<&Url>) -> Option<String> {
    if html.trim().is_empty()
        || pre_prose::is_raw_plain_text_document(html)
        || !contains_ascii_meta_tag_hint(html)
    {
        return None;
    }
    let doc = dom::parse_html_document(html);
    let mut raw_meta_images = Vec::new();
    let mut canonical_link = None;
    let mut og_url = None;
    collect_preview_meta_nodes(
        &doc.nodes,
        base_url,
        &mut raw_meta_images,
        &mut canonical_link,
        &mut og_url,
    );
    if raw_meta_images.is_empty() {
        return None;
    }
    let effective_base = base_url.or(canonical_link.as_ref()).or(og_url.as_ref());
    resolve_preferred_meta_thumbnail_url(&raw_meta_images, effective_base)
}

fn contains_ascii_meta_tag_hint(html: &str) -> bool {
    let bytes = html.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[pos..]) {
        let lt = pos + rel;
        if let Some(after) = bytes.get(lt + 1..lt + 5)
            && after.eq_ignore_ascii_case(b"meta")
        {
            return true;
        }
        pos = lt + 1;
    }
    false
}

fn collect_preview_meta_nodes(
    nodes: &[DomNode],
    base_url: Option<&Url>,
    raw_meta_images: &mut Vec<String>,
    canonical_link: &mut Option<Url>,
    og_url: &mut Option<Url>,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
            continue;
        }
        match el.tag.as_str() {
            "meta" => {
                let mut attr_content: Option<&str> = None;
                let mut is_image_meta = false;
                let mut is_og_url = false;
                for (key, val) in &el.attrs {
                    if key.eq_ignore_ascii_case("content") {
                        attr_content = Some(val.as_str());
                    } else if key.eq_ignore_ascii_case("property")
                        || key.eq_ignore_ascii_case("name")
                    {
                        let trimmed = val.trim();
                        if trimmed.eq_ignore_ascii_case("og:image")
                            || trimmed.eq_ignore_ascii_case("og:image:secure_url")
                            || trimmed.eq_ignore_ascii_case("og:image:url")
                            || trimmed.eq_ignore_ascii_case("twitter:image")
                            || trimmed.eq_ignore_ascii_case("twitter:image:src")
                        {
                            is_image_meta = true;
                        } else if trimmed.eq_ignore_ascii_case("og:url") {
                            is_og_url = true;
                        }
                    }
                }
                if let Some(content) = attr_content.map(str::trim).filter(|c| !c.is_empty()) {
                    if is_image_meta && raw_meta_images.len() < 16 {
                        raw_meta_images.push(content.to_owned());
                    }
                    if is_og_url && base_url.is_none() && og_url.is_none() {
                        *og_url = resolve_public_url(content, base_url);
                    }
                }
            }
            "link"
                if base_url.is_none()
                    && canonical_link.is_none()
                    && el.attr("rel").is_some_and(|v| {
                        v.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("canonical"))
                    }) =>
            {
                *canonical_link = el.attr("href").and_then(|raw| resolve_public_url(raw, base_url));
            }
            _ => {}
        }
        if !el.children.is_empty() {
            collect_preview_meta_nodes(
                &el.children,
                base_url,
                raw_meta_images,
                canonical_link,
                og_url,
            );
        }
    }
}

const MIN_CONCISE_SOCIAL_DESC_CHARS: usize = 20;

const fn is_cjk_summary_char(ch: char) -> bool {
    matches!(
        ch,
        '\u{3040}'..='\u{30FF}'
            | '\u{3400}'..='\u{4DBF}'
            | '\u{4E00}'..='\u{9FFF}'
            | '\u{AC00}'..='\u{D7AF}'
            | '\u{F900}'..='\u{FAFF}'
    )
}

fn effective_summary_length(text: &str) -> usize {
    text.chars().map(|ch| if is_cjk_summary_char(ch) { 3 } else { 1 }).sum()
}

fn resolve_preferred_meta_summary(
    citation_abstract: Option<String>,
    meta_desc: Option<String>,
    og_desc: Option<String>,
    twitter_desc: Option<String>,
) -> Option<String> {
    if let Some(abs) = citation_abstract {
        let s = HtmlSanitizer::plain_text_excerpt_preserving_math(&abs, MAX_SUMMARY_CHARS);
        if !s.is_empty() {
            return Some(s);
        }
    }
    let meta_clean = meta_desc.map(|d| normalize_plain_text(&d)).filter(|s| !s.is_empty());
    let social_candidates: Vec<String> = [og_desc, twitter_desc]
        .into_iter()
        .flatten()
        .map(|d| normalize_plain_text(&d))
        .filter(|s| !s.is_empty())
        .collect();
    let chosen = match meta_clean {
        Some(meta) => {
            if meta.chars().count() > MAX_SUMMARY_CHARS {
                social_candidates
                    .into_iter()
                    .find(|social| {
                        social.chars().count() <= MAX_SUMMARY_CHARS
                            && effective_summary_length(social) >= MIN_CONCISE_SOCIAL_DESC_CHARS
                    })
                    .unwrap_or(meta)
            } else {
                meta
            }
        }
        None => social_candidates.into_iter().next()?,
    };
    let truncated = HtmlSanitizer::plain_text_truncate(&chosen, MAX_SUMMARY_CHARS);
    (!truncated.is_empty()).then_some(truncated)
}

fn resolve_preferred_meta_thumbnail_url(
    raw_images: &[String],
    base_url: Option<&Url>,
) -> Option<String> {
    let mut http_fallback: Option<String> = None;
    for raw in raw_images {
        let Some(resolved) = resolve_and_validate_thumbnail_url(raw, base_url) else {
            continue;
        };
        if resolved.starts_with("https://") {
            return Some(resolved);
        }
        if http_fallback.is_none() {
            http_fallback = Some(resolved);
        }
    }
    http_fallback
}

#[derive(Default)]
struct JsonLdMetadata {
    title: Option<String>,
    date: Option<ParsedPublicationDate>,
    authors: Vec<String>,
    raw_authors: Vec<String>,
    doi: Option<String>,
    isbn: Option<String>,
}

fn clean_video_channel_name(raw: &str) -> Option<String> {
    let clean = normalize_plain_text(raw);
    (!clean.is_empty() && !starts_with_http_scheme_ci(&clean)).then_some(clean)
}

fn collect_split_or_raw_author(raw: &str, out: &mut Vec<String>) {
    let clean = normalize_plain_text(raw);
    if clean.is_empty() || starts_with_http_scheme_ci(&clean) {
        return;
    }
    let parsed = split_author_names(&clean);
    if parsed.is_empty() {
        out.push(clean);
    } else {
        out.extend(parsed);
    }
}

fn record_microdata_author(raw: &str, acc: &mut HtmlMetaAccumulator) {
    if let Some(clean) = clean_video_channel_name(raw) {
        acc.microdata_channel_authors.push(clean.clone());
        acc.microdata_authors.extend(split_author_names(&clean));
    }
}

fn resolve_snapshot_authors(
    acc: &mut HtmlMetaAccumulator,
    jsonld: &mut JsonLdMetadata,
    preserve_channel_authors: bool,
) -> Vec<String> {
    if preserve_channel_authors {
        if !acc.microdata_channel_authors.is_empty() {
            return dedup_preserve_order(std::mem::take(&mut acc.microdata_channel_authors));
        }
        if !acc.meta_channel_authors.is_empty() {
            return dedup_preserve_order(std::mem::take(&mut acc.meta_channel_authors));
        }
        if !jsonld.raw_authors.is_empty() {
            return dedup_preserve_order(std::mem::take(&mut jsonld.raw_authors));
        }
    }
    if !acc.citation_authors.is_empty() {
        dedup_preserve_order(std::mem::take(&mut acc.citation_authors))
    } else if !acc.dc_creators.is_empty() {
        dedup_preserve_order(std::mem::take(&mut acc.dc_creators))
    } else if !acc.meta_authors.is_empty() {
        dedup_preserve_order(std::mem::take(&mut acc.meta_authors))
    } else if !jsonld.authors.is_empty() {
        dedup_preserve_order(std::mem::take(&mut jsonld.authors))
    } else {
        dedup_preserve_order(std::mem::take(&mut acc.microdata_authors))
    }
}

fn extract_jsonld_doi(val: &serde_json::Value) -> Option<String> {
    match val {
        serde_json::Value::String(s) => normalize_doi(s).or_else(|| extract_doi_from_text(s)),
        serde_json::Value::Object(obj) => obj
            .get("value")
            .and_then(serde_json::Value::as_str)
            .and_then(|s| normalize_doi(s).or_else(|| extract_doi_from_text(s))),
        serde_json::Value::Array(arr) => arr.iter().take(16).find_map(extract_jsonld_doi),
        _ => None,
    }
}

fn collect_jsonld_authors(val: &serde_json::Value, out: &mut Vec<String>) {
    match val {
        serde_json::Value::String(s) => {
            let clean = normalize_plain_text(s);
            if !clean.is_empty() && !starts_with_http_scheme_ci(&clean) {
                out.extend(split_author_names(&clean));
            }
        }
        serde_json::Value::Object(obj) => {
            if let Some(name) = obj.get("name").and_then(serde_json::Value::as_str) {
                collect_split_or_raw_author(name, out);
            }
        }
        serde_json::Value::Array(arr) => {
            for item in arr.iter().take(24) {
                collect_jsonld_authors(item, out);
            }
        }
        _ => {}
    }
}

fn collect_jsonld_raw_authors(val: &serde_json::Value, out: &mut Vec<String>) {
    match val {
        serde_json::Value::String(s) => {
            if let Some(clean) = clean_video_channel_name(s) {
                out.push(clean);
            }
        }
        serde_json::Value::Object(obj) => {
            if let Some(name) = obj.get("name").and_then(serde_json::Value::as_str)
                && let Some(clean) = clean_video_channel_name(name)
            {
                out.push(clean);
            }
        }
        serde_json::Value::Array(arr) => {
            for item in arr.iter().take(24) {
                collect_jsonld_raw_authors(item, out);
            }
        }
        _ => {}
    }
}

fn dedup_preserve_order(items: Vec<String>) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for item in items {
        let trimmed = item.trim();
        if !trimmed.is_empty() && seen.insert(trimmed.to_lowercase()) {
            out.push(trimmed.to_owned());
        }
    }
    out
}

const MIN_ARXIV_HTML5_PLAIN_CHARS: usize = 200;
const MAX_ABSTRACT_ONLY_PAPER_PLAIN_CHARS: usize = 2_400;
const MIN_TRUNCATED_SUMMARY_PREFIX_CHARS: usize = 40;
const MIN_FULL_PAPER_UNSTRUCTURED_CHARS: usize = 400;
const PAPER_STRUCTURAL_BODY_TAGS: [&str; 7] = ["figure", "img", "table", "pre", "ol", "ul", "dl"];
const PAPER_HEADING_TAGS: [&str; 6] = ["h1", "h2", "h3", "h4", "h5", "h6"];

/// Classification of `entry_content.content_html` stored on a `Paper` entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PaperHtmlClassification {
    Empty,
    AbstractOnly,
    ShortTeaser { plain_chars: usize },
    FullBody,
}

fn dom_has_ltx_document(nodes: &[DomNode]) -> bool {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
            continue;
        }
        if matches!(el.tag.as_str(), "article" | "div" | "section")
            && el.attr("class").is_some_and(|cls| {
                cls.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("ltx_document"))
            })
        {
            return true;
        }
        if dom_has_ltx_document(&el.children) {
            return true;
        }
    }
    false
}

fn count_sanitized_html_plain_chars_capped(clean_html: &str, cap: usize) -> usize {
    let mut count = 0usize;
    let mut in_tag = false;
    let mut attr_quote: Option<char> = None;
    let mut prev_ws = true;
    for ch in clean_html.chars() {
        if count >= cap {
            break;
        }
        if in_tag {
            match attr_quote {
                Some(q) if ch == q => attr_quote = None,
                None if ch == '"' || ch == '\'' => attr_quote = Some(ch),
                None if ch == '>' => {
                    in_tag = false;
                    prev_ws = true;
                }
                Some(_) | None => {}
            }
            continue;
        }
        match ch {
            '<' => {
                in_tag = true;
                attr_quote = None;
            }
            c if c.is_whitespace() => {
                if !prev_ws {
                    count += 1;
                    prev_ws = true;
                }
            }
            _ => {
                count += 1;
                prev_ws = false;
            }
        }
    }
    count
}

/// Returns `true` when `raw_html` appears to be an official arXiv `LaTeXML` HTML5 document rather
/// than arXiv's "HTML is not available" notice or abstract landing page.
#[cfg(test)]
#[must_use]
fn is_arxiv_html5_document(raw_html: &str) -> bool {
    if !raw_html.contains("ltx_document") {
        return false;
    }
    let doc = dom::parse_html_document(raw_html);
    dom_has_ltx_document(&doc.nodes)
}

/// Extracts and sanitizes an official arXiv HTML5+`MathML` document into an [`ExtractedSnapshot`]
/// when `raw_html` is a valid `LaTeXML` paper with substantial readable body text.
#[must_use]
pub fn extract_arxiv_html5_snapshot(
    raw_html: &str,
    base_url: Option<&Url>,
) -> Option<ExtractedSnapshot> {
    if !raw_html.contains("ltx_document") {
        return None;
    }
    let doc = dom::parse_html_document(raw_html);
    if !dom_has_ltx_document(&doc.nodes) {
        return None;
    }
    let snap = HtmlSanitizer::extract_snapshot_from_parsed_dom(
        raw_html,
        doc,
        base_url,
        ExtractSnapshotOptions::default(),
    );
    let plain_chars =
        count_sanitized_html_plain_chars_capped(&snap.content_html, MIN_ARXIV_HTML5_PLAIN_CHARS);
    (plain_chars >= MIN_ARXIV_HTML5_PLAIN_CHARS).then_some(snap)
}

#[derive(Default)]
struct PaperDomAnalysis {
    has_body_structure: bool,
    has_abstract_heading: bool,
    heading_count: usize,
    paragraph_count: usize,
    plain_text: String,
}

fn walk_paper_html_analysis(nodes: &[DomNode], acc: &mut PaperDomAnalysis) {
    for node in nodes {
        match node {
            DomNode::Text(t) => {
                if !t.is_empty() {
                    acc.plain_text.push_str(t);
                }
            }
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                let tag = el.tag.as_str();
                if PLAIN_TEXT_SKIP_TAGS.contains(&tag) {
                    continue;
                }
                if PAPER_STRUCTURAL_BODY_TAGS.contains(&tag) {
                    acc.has_body_structure = true;
                }
                if PAPER_HEADING_TAGS.contains(&tag) {
                    acc.heading_count += 1;
                    let heading_plain = collapse_whitespace(&el.plain_text());
                    let clean_heading =
                        heading_plain.trim().trim_end_matches([':', '.', '—', '–', '-']).trim();
                    if clean_heading.eq_ignore_ascii_case("abstract") {
                        acc.has_abstract_heading = true;
                    }
                    if acc.heading_count >= 2 || !clean_heading.eq_ignore_ascii_case("abstract") {
                        acc.has_body_structure = true;
                    }
                }
                let is_block = matches!(
                    tag,
                    "p" | "div"
                        | "section"
                        | "article"
                        | "blockquote"
                        | "br"
                        | "h1"
                        | "h2"
                        | "h3"
                        | "h4"
                        | "h5"
                        | "h6"
                        | "li"
                );
                let len_before = acc.plain_text.len();
                let paras_before = acc.paragraph_count;
                if is_block && !acc.plain_text.is_empty() && !acc.plain_text.ends_with(' ') {
                    acc.plain_text.push(' ');
                }
                walk_paper_html_analysis(&el.children, acc);
                let has_new_text = acc.plain_text[len_before..].chars().any(|c| !c.is_whitespace());
                if has_new_text
                    && (tag == "p" || (tag == "blockquote" && acc.paragraph_count == paras_before))
                {
                    acc.paragraph_count += 1;
                }
                if is_block && !acc.plain_text.ends_with(' ') {
                    acc.plain_text.push(' ');
                }
            }
        }
    }
}

fn strip_optional_arxiv_announce_header(trimmed: &str) -> (&str, bool) {
    let Some(after_arxiv) = strip_prefix_ignore_ascii_case(trimmed, "arxiv:") else {
        return (trimmed, false);
    };
    let rest = after_arxiv.trim_start();
    let Some(ws_idx) = rest.find(char::is_whitespace) else {
        return (trimmed, false);
    };
    let after_id = rest[ws_idx..].trim_start();
    let Some(after_announce) = strip_prefix_ignore_ascii_case(after_id, "announce type:") else {
        return (trimmed, false);
    };
    let after_label = after_announce.trim_start();
    let Some(type_end) = after_label.find(char::is_whitespace) else {
        return ("", true);
    };
    (after_label[type_end..].trim_start(), true)
}

#[derive(Clone, Copy)]
struct StrippedAbstractText<'a> {
    text: &'a str,
    had_announce: bool,
    had_punctuated_abstract: bool,
    had_any_abstract_word: bool,
}

impl<'a> StrippedAbstractText<'a> {
    const fn text_or_full(self, full: &'a str) -> &'a str {
        if self.had_announce || self.had_punctuated_abstract || !self.had_any_abstract_word {
            self.text
        } else {
            full
        }
    }
}

fn strip_optional_abstract_prefix(text: &str) -> StrippedAbstractText<'_> {
    let trimmed = text.trim();
    let (after_announce, had_announce) = strip_optional_arxiv_announce_header(trimmed);
    if let Some(rest) = strip_prefix_ignore_ascii_case(after_announce, "abstract") {
        let rest_trimmed = rest.trim_start();
        if let Some(after_sep) = rest_trimmed
            .strip_prefix(':')
            .or_else(|| rest_trimmed.strip_prefix('.'))
            .or_else(|| rest_trimmed.strip_prefix('—'))
            .or_else(|| rest_trimmed.strip_prefix('–'))
            .or_else(|| rest_trimmed.strip_prefix('-'))
        {
            return StrippedAbstractText {
                text: after_sep.trim_start(),
                had_announce,
                had_punctuated_abstract: true,
                had_any_abstract_word: true,
            };
        }
        if rest.starts_with(char::is_whitespace) {
            return StrippedAbstractText {
                text: rest.trim_start(),
                had_announce,
                had_punctuated_abstract: false,
                had_any_abstract_word: true,
            };
        }
    }
    StrippedAbstractText {
        text: after_announce,
        had_announce,
        had_punctuated_abstract: false,
        had_any_abstract_word: false,
    }
}

fn looks_like_multi_section_plain_paper(plain: &str) -> bool {
    let lower = plain.to_ascii_lowercase();
    let has_intro = lower.contains("1. introduction") || lower.contains("1 introduction");
    let has_later = lower.contains("2. ")
        || lower.contains("2 related work")
        || lower.contains("2 background")
        || lower.contains("2 method")
        || lower.contains("conclusion")
        || lower.contains("references");
    has_intro && has_later
}

/// Classifies `content_html` stored on a `Paper` entry in a single DOM pass.
#[must_use]
pub fn classify_paper_reader_html(
    content_html: &str,
    summary: Option<&str>,
) -> PaperHtmlClassification {
    if content_html.trim().is_empty() {
        return PaperHtmlClassification::Empty;
    }
    let nodes = dom::parse_html_fragment(content_html);
    let mut analysis = PaperDomAnalysis::default();
    walk_paper_html_analysis(&nodes, &mut analysis);
    if analysis.has_body_structure {
        return PaperHtmlClassification::FullBody;
    }
    let collapsed_plain = collapse_whitespace(&analysis.plain_text);
    let stripped = strip_optional_abstract_prefix(&collapsed_plain);
    let has_explicit_abstract_label =
        stripped.had_punctuated_abstract || analysis.has_abstract_heading;
    let plain = if has_explicit_abstract_label {
        stripped.text
    } else {
        stripped.text_or_full(&collapsed_plain)
    };
    let plain_chars = plain.chars().count();
    if plain_chars == 0 {
        return if stripped.had_announce || has_explicit_abstract_label {
            PaperHtmlClassification::AbstractOnly
        } else {
            PaperHtmlClassification::Empty
        };
    }
    if plain_chars <= MAX_ABSTRACT_ONLY_PAPER_PLAIN_CHARS {
        if stripped.had_announce
            || (has_explicit_abstract_label
                && analysis.paragraph_count <= 2
                && !looks_like_multi_section_plain_paper(plain))
        {
            return PaperHtmlClassification::AbstractOnly;
        }
        if let Some(raw_summary) = summary {
            let collapsed_summary = collapse_whitespace(raw_summary);
            let sum_stripped = strip_optional_abstract_prefix(&collapsed_summary);
            let candidate_pairs = [
                (stripped.text, sum_stripped.text),
                (collapsed_plain.as_str(), collapsed_summary.as_str()),
            ];
            for (p, s) in candidate_pairs {
                if !s.is_empty()
                    && !p.is_empty()
                    && matches_abstract_summary(p, p.chars().count(), s, analysis.paragraph_count)
                {
                    return PaperHtmlClassification::AbstractOnly;
                }
            }
        }
    }
    if plain_chars >= MIN_FULL_PAPER_UNSTRUCTURED_CHARS {
        PaperHtmlClassification::FullBody
    } else {
        PaperHtmlClassification::ShortTeaser { plain_chars }
    }
}

fn matches_abstract_summary(
    plain: &str,
    plain_chars: usize,
    sum: &str,
    paragraph_count: usize,
) -> bool {
    if plain == sum {
        return true;
    }
    let sum_is_truncated = sum.ends_with('…') || sum.ends_with("...");
    if sum_is_truncated {
        let sum_prefix = sum.trim_end_matches('…').trim_end_matches("...").trim_end();
        if sum_prefix.chars().count() >= MIN_TRUNCATED_SUMMARY_PREFIX_CHARS
            && plain.starts_with(sum_prefix)
            && paragraph_count <= 3
            && !looks_like_multi_section_plain_paper(plain)
        {
            return true;
        }
    } else {
        let sum_chars = sum.chars().count();
        if sum.starts_with(plain)
            || (plain.starts_with(sum) && plain_chars <= sum_chars.saturating_add(16))
        {
            return true;
        }
    }
    false
}

/// Conservatively detects whether `content_html` stored on a `Paper` entry is merely a legacy
/// plain-paragraph abstract stub rather than full paper HTML (arXiv HTML5 or PDF reflow).
#[must_use]
pub fn is_abstract_only_paper_html(content_html: &str, summary: Option<&str>) -> bool {
    matches!(
        classify_paper_reader_html(content_html, summary),
        PaperHtmlClassification::Empty | PaperHtmlClassification::AbstractOnly
    )
}

/// Returns `true` when `content_html` on a `Paper` entry already holds full paper body HTML.
///
/// Rejects empty bodies, legacy abstract-only stubs, and short plain-paragraph RSS teasers.
#[must_use]
pub fn has_full_paper_reader_html(content_html: &str, summary: Option<&str>) -> bool {
    matches!(classify_paper_reader_html(content_html, summary), PaperHtmlClassification::FullBody)
}

fn collect_paragraph_blocks(nodes: &[DomNode], cur: &mut String, out: &mut Vec<String>) {
    for node in nodes {
        match node {
            DomNode::Text(t) => cur.push_str(t),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                let tag = el.tag.as_str();
                if PLAIN_TEXT_SKIP_TAGS.contains(&tag) {
                    continue;
                }
                if tag == "br" {
                    let trimmed = collapse_whitespace(cur);
                    if !trimmed.is_empty() {
                        out.push(trimmed);
                    }
                    cur.clear();
                    continue;
                }
                let is_para = matches!(
                    tag,
                    "p" | "blockquote"
                        | "div"
                        | "section"
                        | "article"
                        | "li"
                        | "h1"
                        | "h2"
                        | "h3"
                        | "h4"
                        | "h5"
                        | "h6"
                );
                if is_para {
                    let trimmed = collapse_whitespace(cur);
                    if !trimmed.is_empty() {
                        out.push(trimmed);
                    }
                    cur.clear();
                    collect_paragraph_blocks(&el.children, cur, out);
                    let trimmed_after = collapse_whitespace(cur);
                    if !trimmed_after.is_empty() {
                        out.push(trimmed_after);
                    }
                    cur.clear();
                } else {
                    collect_paragraph_blocks(&el.children, cur, out);
                }
            }
        }
    }
}

/// Extracts paragraph-separated plain text from an HTML fragment (preserving paragraph boundaries
/// and inline LaTeX `$...$` delimiters without double-decoding entities).
#[must_use]
pub fn extract_paragraphs_plain_text(html: &str) -> String {
    if html.trim().is_empty() {
        return String::new();
    }
    let nodes = dom::parse_html_fragment(html);
    let mut cur = String::new();
    let mut paragraphs = Vec::new();
    collect_paragraph_blocks(&nodes, &mut cur, &mut paragraphs);
    let tail = collapse_whitespace(&cur);
    if !tail.is_empty() {
        paragraphs.push(tail);
    }
    paragraphs.join("\n\n")
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_html_sanitizer_strips_scripts() {
        let clean =
            HtmlSanitizer::clean("<html><body><script>alert(1)</script><p>Hello</p></body></html>");
        assert!(!clean.contains("<script>"));
        assert!(clean.contains("<p>Hello</p>"));
    }

    #[test]
    fn test_extract_snapshot() {
        let html = r#"<!DOCTYPE html>
        <html>
          <head>
            <script>if (1 < 2 && 3 > 1) { console.log("<title>Fake</title>"); }</script>
            <title>Deep Systems &amp; Storage</title>
            <meta name="description" content="A guide to crash-safe SQLite & WAL." />
          </head>
          <body>
            <svg><title>Icon Title</title></svg>
            <script>evil()</script>
            <article><p>First paragraph body.</p></article>
          </body>
        </html>"#;

        let snap = HtmlSanitizer::extract_snapshot(html);
        assert_eq!(snap.title.as_deref(), Some("Deep Systems & Storage"));
        assert_eq!(snap.summary.as_deref(), Some("A guide to crash-safe SQLite & WAL."));
        assert!(snap.content_html.contains("<p>First paragraph body.</p>"));
        assert!(!snap.content_html.contains("<script>"));
        assert!(!snap.content_html.contains("Deep Systems"));
        assert!(!snap.content_html.contains("Icon Title"));
    }

    #[test]
    fn test_plain_text_excerpt_strips_html_decodes_entities_and_truncates() {
        let html = r#"<figure><img src="https://example.com/chart.png" alt="chart"></figure><p>We had some <strong>big drawdowns</strong> &amp; volatility &mdash; in the market.</p><p>Second paragraph here.</p>"#;
        let excerpt = HtmlSanitizer::plain_text_excerpt(html, 320);
        assert_eq!(
            excerpt,
            "We had some big drawdowns & volatility \u{2014} in the market. Second paragraph here."
        );
        assert!(!excerpt.contains('<'));
        assert!(!excerpt.contains("&amp;"));

        let truncated = HtmlSanitizer::plain_text_excerpt(html, 40);
        assert!(truncated.ends_with('…'));
        assert!(truncated.chars().count() <= 40);

        // Heavily indented HTML with > 600 whitespace characters before text should not truncate early
        let indented_html = format!(
            "<div>\n{}\n<p>{}\n<br/>Second line after break</p></div>",
            " ".repeat(600),
            "word ".repeat(50)
        );
        let indented_excerpt = HtmlSanitizer::plain_text_excerpt(&indented_html, 320);
        assert!(indented_excerpt.contains("Second line after break"));
        assert!(indented_excerpt.chars().count() > 250);

        let snap = HtmlSanitizer::extract_snapshot(
            "<html><body><p>First line<br>Second line</p></body></html>",
        );
        assert_eq!(snap.summary.as_deref(), Some("First line Second line"));

        // Single-pass plain_text_excerpt must strip all non-prose containers and MathML annotations.
        let unsafe_html = concat!(
            "<head><title>Hidden Title</title><style>.x{color:red}</style></head>",
            "<script>evil()</script><noscript>NoJS</noscript><template>Tpl</template>",
            "<svg><text>SvgIcon</text></svg><iframe src='https://evil.example'>IfBody</iframe>",
            "<textarea>Draft</textarea>",
            r#"<p>Keep <math><semantics><mrow><mi>x</mi></mrow><annotation encoding="application/x-tex">x_tex</annotation><annotation-xml encoding="text/html"><b>injected</b></annotation-xml></semantics></math> here.</p>"#,
        );
        assert_eq!(HtmlSanitizer::plain_text_excerpt(unsafe_html, 320), "Keep x here.");
        assert_eq!(
            HtmlSanitizer::plain_text_excerpt("  Plain   text\nline  ", 320),
            "Plain text line"
        );
    }

    #[test]
    fn test_extract_first_image_url_with_base_resolves_relative_and_skips_emojis_svg_and_small_icons()
     {
        let base = Url::parse("https://blog.example.com/posts/2026/predicate-logic/").unwrap();
        let html = r#"
            <p>Emoji <img src="https://s.w.org/images/core/emoji/17.0.2/72x72/21a9.png" alt="↩"> and
            smiley <img class="wp-smiley" src="https://blog.example.com/smile.png"> and
            tiny <img src="/icon.png" width="24" height="24"> and
            vector <img src="/diagram.svg"> and
            real <img src="img/quantifier-breakdown.png"></p>
        "#;
        let extracted = crate::media_urls::extract_first_image_url_with_base(html, Some(&base));
        assert_eq!(
            extracted.as_deref(),
            Some(
                "https://blog.example.com/posts/2026/predicate-logic/img/quantifier-breakdown.png"
            )
        );

        let root_rel = crate::media_urls::extract_first_image_url_with_base(
            r#"<img src="/static/hero.webp">"#,
            Some(&base),
        );
        assert_eq!(root_rel.as_deref(), Some("https://blog.example.com/static/hero.webp"));

        // Images inside <script>, <noscript>, <template>, <style>, <svg>, <math> must be ignored,
        // and `<` inside <script> must not abort extraction of the real image below.
        let tricky_html = r#"
            <script>if (a < b) { const fake = '<img src="https://evil.example.com/script.jpg">'; }</script>
            <noscript><img src="https://tracker.example.com/beacon.png"></noscript>
            <template><img src="https://evil.example.com/template.png"></template>
            <style>.x { content: "<img src='https://evil.example.com/style.png'>"; }</style>
            <p><img src="https://blog.example.com/real-hero.jpg" width="800" height="600"></p>
        "#;
        let extracted_safe =
            crate::media_urls::extract_first_image_url_with_base(tricky_html, Some(&base));
        assert_eq!(extracted_safe.as_deref(), Some("https://blog.example.com/real-hero.jpg"));
    }

    #[test]
    fn test_extract_first_image_url_handles_mixed_case_and_image_free_html() {
        let base = Url::parse("https://blog.example.com/posts/demo/").unwrap();
        assert!(crate::media_urls::extract_first_image_url_with_base("", Some(&base)).is_none());
        assert!(crate::media_urls::extract_first_image_url_with_base("<p>", Some(&base)).is_none());
        assert!(
            crate::media_urls::extract_first_image_url_with_base(
                "<article><p>No images in this article at all.</p></article>",
                Some(&base),
            )
            .is_none()
        );
        assert_eq!(
            crate::media_urls::extract_first_image_url_with_base(
                r#"<p><Img src="https://cdn.example.com/mixed.jpg" width="640"></p>"#,
                Some(&base),
            )
            .as_deref(),
            Some("https://cdn.example.com/mixed.jpg")
        );
        assert_eq!(
            crate::media_urls::extract_first_image_url_with_base(
                r#"<p><iMg SRC="/hero.webp"></p>"#,
                Some(&base),
            )
            .as_deref(),
            Some("https://blog.example.com/hero.webp")
        );
    }

    #[test]
    fn test_clean_with_base_blocks_private_tailnet_and_exotic_schemes() {
        let base = Url::parse("https://blog.example.com/posts/demo/").unwrap();
        let dirty = r##"
            <p><img src="https://secret.tail1234.ts.net/pixel.png"></p>
            <p><img src="http://127.0.0.1:8080/internal.png"></p>
            <p><img src="mailto:user@example.com"></p>
            <p><img src="/assets/diagram.png"></p>
            <p><a href="irc://irc.example.com/room">IRC</a></p>
            <p><a href="https://nas.local/admin">Local</a></p>
            <p><a href="mailto:author@example.com">Email</a></p>
            <p><a href="#fn1">Footnote</a></p>
            <p><a href="/about">About</a></p>
        "##;
        let cleaned = HtmlSanitizer::clean_with_base(dirty, Some(&base));
        assert!(!cleaned.contains("tail1234.ts.net"));
        assert!(!cleaned.contains("127.0.0.1"));
        assert!(!cleaned.contains("irc://"));
        assert!(!cleaned.contains("nas.local"));
        assert!(!cleaned.contains(r#"src="mailto:"#));
        assert!(cleaned.contains("https://blog.example.com/assets/diagram.png"));
        assert!(cleaned.contains("mailto:author@example.com"));
        assert!(cleaned.contains("https://blog.example.com/posts/demo/#fn1"));
        assert!(cleaned.contains("https://blog.example.com/about"));
        assert!(
            HtmlSanitizer::clean(r##"<a href="#fn1">Footnote</a>"##).contains(r##"href="#fn1""##)
        );

        // Private base_url is ignored so relative img/a URLs cannot rewrite to Tailnet/loopback
        let private_base = Url::parse("https://roche.tail1234.ts.net/items/1").unwrap();
        let cleaned_priv = HtmlSanitizer::clean_with_base(
            r#"<img src="/secret.png"><a href="/logout">Out</a>"#,
            Some(&private_base),
        );
        assert!(!cleaned_priv.contains("secret.png"));
        assert!(!cleaned_priv.contains("logout"));
    }

    #[test]
    fn test_clean_and_extract_snapshot_preserve_byline_italics_inline_styles_and_idempotency() {
        let base = Url::parse("https://proofsandprompts.com/2026/11/22/a-mathematical-community/")
            .unwrap();
        let rss_html = r#"
            <p class="author-line wp-block-paragraph"><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a>, Emeritus from IMJ</p>
            <p class="pp-in-reply-to wp-block-paragraph"><strong>In reply to</strong> <a href="https://proofsandprompts.com/2026/11/03/slow-maths/">Slow Maths</a></p>
            <p>Inline <span style="font-style: italic">italics</span>, <span style="font-weight: 700">bold</span>, <span style="text-decoration: underline">under</span>, <span style="text-decoration: line-through">strike</span><span style="display:none">hidden</span>.</p>
            <ol><li id="fn-1">Footnote text</li></ol>
        "#;
        let clean1 = HtmlSanitizer::clean_with_base(rss_html, Some(&base));
        assert!(clean1.contains(
            "<p><em><a href=\"https://www.jm-kantor.fr/\" rel=\"noopener noreferrer\">Jean-Michel Kantor</a>, Emeritus from IMJ</em></p>"
        ));
        assert!(clean1.contains("<p><small><strong>In reply to</strong>"));
        assert!(clean1.contains("<em>italics</em>"));
        assert!(clean1.contains("<strong>bold</strong>"));
        assert!(clean1.contains("<u>under</u>"));
        assert!(clean1.contains("<s>strike</s>"));
        assert!(!clean1.contains("hidden"));
        assert!(clean1.contains("id=\"prose-fn-1\""));

        // Running clean_with_base a second time (as Web reader does) must be strictly idempotent.
        let clean2 = HtmlSanitizer::clean_with_base(&clean1, Some(&base));
        assert_eq!(clean1, clean2);

        // Full webpage extraction lifts site <style> rules, picks .entry-content over sidebar <article> comments,
        // and strips Jetpack share widgets and chrome.
        let full_page = r#"<!DOCTYPE html>
        <html>
          <head>
            <title>A mathematical community? – Proofs and Prompts</title>
            <style>.custom-dek { font-style: italic; } .author-line { font-style: italic; }</style>
          </head>
          <body>
            <header><nav><a href="/">Home</a></nav></header>
            <main>
              <div class="entry-content wp-block-post-content">
                <p class="author-line wp-block-paragraph"><a href="https://www.jm-kantor.fr/">Jean-Michel Kantor</a>, Emeritus</p>
                <p class="custom-dek">A reply to Isabelle Gallagher.</p>
                <p>Body text.</p>
                <div class="sharedaddy"><h3>Share this:</h3><a href="/share">Mastodon</a></div>
              </div>
              <aside>
                <ul class="wp-block-latest-comments">
                  <li class="wp-block-latest-comments__comment"><article><p>Sidebar comment noise</p></article></li>
                </ul>
              </aside>
            </main>
          </body>
        </html>"#;
        let snap = HtmlSanitizer::extract_snapshot_with_base(full_page, Some(&base));
        assert!(snap.content_html.contains("<em><a href=\"https://www.jm-kantor.fr/\""));
        assert!(snap.content_html.contains("<p><em>A reply to Isabelle Gallagher.</em></p>"));
        assert!(snap.content_html.contains("<p>Body text.</p>"));
        assert!(!snap.content_html.contains("Sidebar comment noise"));
        assert!(!snap.content_html.contains("Share this:"));

        // Direct article-only extraction matches extract_snapshot_with_base content_html.
        let article_only = HtmlSanitizer::extract_article_html_with_base(full_page, Some(&base));
        assert_eq!(article_only, snap.content_html);
    }

    #[test]
    fn test_extract_snapshot_extracts_bibliographic_citation_jsonld_and_time_metadata() {
        let scholar_base = Url::parse("https://journal.example.org/papers/42").unwrap();
        let scholar_html = r#"<!DOCTYPE html>
        <html>
          <head>
            <title>Journal Wrapper Title</title>
            <meta name="citation_title" content="Integer multiplication in time O(n log n)" />
            <meta name="citation_author" content="David Harvey" />
            <meta name="citation_author" content="Joris van der Hoeven" />
            <meta name="citation_publication_date" content="2021/03/15" />
            <meta name="citation_doi" content="https://doi.org/10.4007/ANNALS.2021.193.2.4" />
            <meta name="citation_isbn" content="978-0-306-40615-7" />
            <meta name="citation_abstract" content="We prove that n-bit integers can be multiplied in O(n log n) bit operations." />
          </head>
          <body><article><p>Paper landing page.</p></article></body>
        </html>"#;
        let snap = HtmlSanitizer::extract_snapshot_with_base(scholar_html, Some(&scholar_base));
        assert_eq!(snap.title.as_deref(), Some("Integer multiplication in time O(n log n)"));
        assert_eq!(snap.authors, vec!["David Harvey", "Joris van der Hoeven"]);
        assert_eq!(snap.author.as_deref(), Some("David Harvey, Joris van der Hoeven"));
        assert_eq!(snap.release_year, Some(2021));
        assert_eq!(
            snap.published_at.map(crate::UtcDateTime::to_ymd_string).as_deref(),
            Some("2021-03-15")
        );
        assert_eq!(snap.doi.as_deref(), Some("10.4007/annals.2021.193.2.4"));
        assert_eq!(snap.isbn.as_deref(), Some("9780306406157"));
        assert!(snap.summary.as_deref().unwrap_or("").contains("O(n log n)"));

        let ld_base = Url::parse("https://blog.example.org/posts/distributed-clocks").unwrap();
        let ld_html = r#"<!DOCTYPE html>
        <html>
          <head>
            <title>Logical Clocks</title>
            <script type="application/ld+json">
              {
                "@context": "https://schema.org",
                "@graph": [
                  {
                    "@type": "ScholarlyArticle",
                    "headline": "Time, Clocks, and the Ordering of Events",
                    "author": [{"@type": "Person", "name": "Leslie Lamport"}],
                    "datePublished": "1978-07-01",
                    "identifier": "doi:10.1145/359545.359563"
                  }
                ]
              }
            </script>
          </head>
          <body>
            <article>
              <time datetime="1978-07-01">July 1, 1978</time>
              <p>Distributed systems essay body.</p>
            </article>
          </body>
        </html>"#;
        let ld_snap = HtmlSanitizer::extract_snapshot_with_base(ld_html, Some(&ld_base));
        assert_eq!(ld_snap.authors, vec!["Leslie Lamport"]);
        assert_eq!(ld_snap.release_year, Some(1978));
        assert_eq!(
            ld_snap.published_at.map(crate::UtcDateTime::to_ymd_string).as_deref(),
            Some("1978-07-01")
        );
        assert_eq!(ld_snap.doi.as_deref(), Some("10.1145/359545.359563"));
    }

    #[test]
    fn test_clean_preserves_safe_mathml_and_strips_annotations_and_scripts() {
        let dirty = r#"
            <p>Complexity <math class="ltx_Math" display="inline" href="javascript:alert(1)">
              <semantics>
                <mrow><mi>o</mi><mo stretchy="false">(</mo><mi>n</mi><mo lspace="0.167em">log</mo><mi>n</mi><mo stretchy="false">)</mo></mrow>
                <annotation-xml encoding="MathML-Content"><ci>secret</ci></annotation-xml>
                <annotation encoding="application/x-tex">o(n\log n)</annotation>
              </semantics>
              <script>alert(1)</script>
            </math>.</p>
            <figure class="paper-equation"><math display="block"><mfrac><msup><mi>x</mi><mn>2</mn></msup><mn>2</mn></mfrac></math><span class="paper-eqno">(1)</span></figure>
        "#;
        let cleaned = HtmlSanitizer::clean(dirty);
        assert!(cleaned.contains("<math display=\"inline\">"));
        assert!(cleaned.contains("<mi>o</mi>"));
        assert!(cleaned.contains("<mo stretchy=\"false\">(</mo>"));
        assert!(cleaned.contains("<figure class=\"paper-equation\"><math display=\"block\">"));
        assert!(cleaned.contains("<span class=\"paper-eqno\">(1)</span>"));
        assert!(!cleaned.contains("javascript:"));
        assert!(!cleaned.contains("alert(1)"));
        assert!(!cleaned.contains("annotation"));
        assert!(!cleaned.contains("secret"));
        assert!(!cleaned.contains(r"o(n\log n)"));
        // Idempotent
        assert_eq!(cleaned, HtmlSanitizer::clean(&cleaned));
    }

    #[test]
    fn test_clean_clamps_mathml_attributes_and_strips_embedded_containers() {
        let dirty = r#"
            <p>Safe <math display="block">
              <mspace width="0.167em"></mspace>
              <mspace width="verythickmathspace"></mspace>
              <mo lspace="verythinmathspace">+</mo>
              <mspace width="99999em"></mspace>
              <mspace width="1000px"></mspace>
              <mi mathvariant="normal">log</mi>
              <mi mathvariant="javascript:alert(1)">x</mi>
              <mtable><mtr><mtd columnspan="2">a</mtd><mtd columnspan="999">b</mtd></mtr></mtable>
            </math></p>
            <math display="evil"><mi>y</mi></math>
            <iframe src="https://evil.example">iframe_secret</iframe>
            <textarea>textarea_secret</textarea>
            <object data="https://evil.example">object_secret</object>
        "#;
        let cleaned = HtmlSanitizer::clean(dirty);
        assert!(cleaned.contains(r#"display="block""#));
        assert!(cleaned.contains(r#"width="0.167em""#));
        assert!(cleaned.contains(r#"width="verythickmathspace""#));
        assert!(cleaned.contains(r#"lspace="verythinmathspace""#));
        assert!(cleaned.contains(r#"mathvariant="normal""#));
        assert!(cleaned.contains(r#"columnspan="2""#));
        assert!(!cleaned.contains("99999em"));
        assert!(!cleaned.contains("1000px"));
        assert!(!cleaned.contains(r#"columnspan="999""#));
        assert!(!cleaned.contains(r#"display="evil""#));
        assert!(!cleaned.contains("javascript:"));
        assert!(!cleaned.contains("iframe_secret"));
        assert!(!cleaned.contains("textarea_secret"));
        assert!(!cleaned.contains("object_secret"));
    }

    #[test]
    fn test_extract_snapshot_jsonld_headline_array_identifier_and_same_as_doi() {
        let base = Url::parse("https://journal.example.org/p/99").unwrap();
        let html = r#"<!DOCTYPE html>
        <html>
          <head>
            <script type="application/ld+json">
              {
                "@context": "https://schema.org",
                "@type": "ScholarlyArticle",
                "headline": "Fast Matrix Multiplication Revisited",
                "author": [{"@type": "Person", "name": "Volker Strassen"}],
                "datePublished": "2024-05-10",
                "identifier": ["urn:custom:1", {"@type": "PropertyValue", "value": "https://doi.org/10.1000/array-doi"}],
                "sameAs": "https://doi.org/10.1000/fallback-doi"
              }
            </script>
          </head>
          <body><article><p>Article body text.</p></article></body>
        </html>"#;
        let snap = HtmlSanitizer::extract_snapshot_with_base(html, Some(&base));
        assert_eq!(snap.title.as_deref(), Some("Fast Matrix Multiplication Revisited"));
        assert_eq!(snap.authors, vec!["Volker Strassen"]);
        assert_eq!(snap.doi.as_deref(), Some("10.1000/array-doi"));

        let same_as_html = r#"<!DOCTYPE html>
        <html><head><script type="application/ld+json">
          {"@type": "Article", "name": "SameAs Fallback", "sameAs": ["https://doi.org/10.1000/sameas-doi"]}
        </script></head><body><article><p>Body.</p></article></body></html>"#;
        let snap2 = HtmlSanitizer::extract_snapshot_with_base(same_as_html, Some(&base));
        assert_eq!(snap2.title.as_deref(), Some("SameAs Fallback"));
        assert_eq!(snap2.doi.as_deref(), Some("10.1000/sameas-doi"));
    }

    #[test]
    fn test_extract_snapshot_canonical_url_meta_image_fallback_and_dom_thumbnail() {
        // 1. Invalid first og:image (.svg) falls back to twitter:image; relative URLs resolve via
        //    canonical_url when base_url is None; dual property+name og:url still matches.
        let html_meta_fallback = r#"<!DOCTYPE html>
        <html>
          <head>
            <title>Canonical Resolution</title>
            <meta property=" og:url " name="twitter:url" content="https://essay.example.org/2026/post/">
            <meta property="og:image" content="/brand-logo.svg">
            <meta name="twitter:image" content="hero.webp">
          </head>
          <body><article><p>Read <a href="part2">Part 2</a>.</p></article></body>
        </html>"#;
        let snap = HtmlSanitizer::extract_snapshot_with_base(html_meta_fallback, None);
        assert_eq!(
            snap.canonical_url.as_ref().map(Url::as_str),
            Some("https://essay.example.org/2026/post/")
        );
        assert_eq!(
            snap.thumbnail_url.as_deref(),
            Some("https://essay.example.org/2026/post/hero.webp")
        );
        assert!(snap.content_html.contains("https://essay.example.org/2026/post/part2"));

        // 2. DOM fallback thumbnail skips <math>, tracking pixels, emojis, and .svg, and picks
        //    the first valid raster image resolved against canonical_url.
        let html_dom_thumb = r#"<!DOCTYPE html>
        <html>
          <head>
            <link rel="canonical" href="https://paper.example.org/posts/math/">
          </head>
          <body>
            <article>
              <math><mtext><img src="https://evil.example.org/inside-math.png"></mtext></math>
              <p><img src="/pixel.gif" width="1" height="1"></p>
              <p><img class="emoji" src="/smile.png"></p>
              <p><img src="/diagram.svg"></p>
              <p><img src="figures/chart.png" width="640" height="480"></p>
            </article>
          </body>
        </html>"#;
        let snap_dom = HtmlSanitizer::extract_snapshot_with_base(html_dom_thumb, None);
        assert_eq!(
            snap_dom.canonical_url.as_ref().map(Url::as_str),
            Some("https://paper.example.org/posts/math/")
        );
        assert_eq!(
            snap_dom.thumbnail_url.as_deref(),
            Some("https://paper.example.org/posts/math/figures/chart.png")
        );

        // 3. Explicit private base_url must NOT be overridden by canonical_url for relative URLs.
        let private_base = Url::parse("https://roche.tail1234.ts.net/items/1").unwrap();
        let snap_priv =
            HtmlSanitizer::extract_snapshot_with_base(html_dom_thumb, Some(&private_base));
        assert!(!snap_priv.content_html.contains("figures/chart.png"));
    }

    const KOTTKE_SINGLE_POST_FIXTURE: &str = r##"<!DOCTYPE html>
        <html lang="en">
          <head>
            <title>For their track Idioteque on Kid A, Radiohead pulled samples...</title>
            <meta name="description" content="For their track Idioteque on Kid A, Radiohead pulled samples from a 1976 album." />
          </head>
          <body>
            <div class="grid-container">
              <div class="grid-item" id="logo-container">
                <div class="logo-grid">
                  <div aria-hidden="true" class="logo-grid-item"><a href="/"><img src="/images/2024/logo-colors/color-26.jpg" alt="go to homepage"></a></div>
                  <div class="logo-grid-item"><img src="/images/2024/logo-colors/circle-mask.png" alt="go to homepage"></div>
                </div>
              </div>
              <div class="grid-item" id="menu-container">
                <label id="menu-label"><div id="burger">MENU</div></label>
                <nav><ul><li><a href="/">Home</a></li></ul></nav>
              </div>
              <div class="grid-item" id="boring-container">
                <div class="boring-title">Advertise here with Carbon Ads</div>
              </div>
              <div class="grid-item" id="extras-container">
                <div id="socials"><h3>Socials &amp; More</h3></div>
              </div>
              <div class="grid-item" id="content-container">
                <div id="video-lightbox" class="lightbox hidden"><iframe id="lightbox-iframe" src=""></iframe></div>
                <div class="post">
                  <div class="post-meta">posted <time datetime="2026-12-10T15:40:00Z">19m ago</time> by Jason Kottke</div>
                  <p>For their track Idioteque on Kid A, Radiohead <a href="https://www.youtube.com/shorts/vYV02ObXmlA">pulled samples</a> from <a href="https://www.youtube.com/playlist?list=OLAK5uy_k9CXKTNKZW6CEOSH1KgXz1B8sw0eAQdfs">a 1976 album</a>.</p>
                  <div class="url-card">
                    <div><lite-youtube videoid="vYV02ObXmlA" posterquality="maxresdefault" short poster="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg"></lite-youtube></div>
                    <a href="https://www.youtube.com/watch?v=vYV02ObXmlA" target="_blank" style="text-decoration: none;" aria-hidden="true"><div class="url-card-content">
                      <div class="url-card-title">The rare samples in Radiohead’s “Idioteque”<span class="url-card-url"> · youtube.com</span></div>
                    </div></a>
                  </div>
                  <div class="post-actions">
                    <a href="#" class="fave">Fave · 0</a>
                    <div class="share-menu"><div class="share-dropdown"><a href="/copy">Copy link</a></div></div>
                  </div>
                </div>
                <div class="post-tabs">
                  <div class="rcmt-tabs"><button type="button">Comments 0</button><button type="button">Related Posts 5</button></div>
                  <div id="rcmt-tab1">
                    <div id="comment-section">
                      <h3>Comments 0</h3>
                      <div id="modal4" class="modal"><p>If you feel like this comment goes against guidelines.</p></div>
                      <div class="thread-end-disclaimer"><p>In order to comment or fave, you need to be a member.</p></div>
                    </div>
                  </div>
                </div>
              </div>
            </div>
            <div id="modal1" class="modal"><p>Neverending login loop of death</p></div>
            <div id="modal3" class="modal"><p>You cannot comment or reply to this thread.</p></div>
          </body>
        </html>"##;

    #[test]
    fn test_extract_snapshot_selects_single_post_preserves_lite_youtube_and_strips_chrome_modals_and_comments()
     {
        let base = Url::parse("https://kottke.org/26/12/0050065-pulled-samples").unwrap();
        let snap =
            HtmlSanitizer::extract_snapshot_with_base(KOTTKE_SINGLE_POST_FIXTURE, Some(&base));
        assert!(snap.content_html.contains("Radiohead"), "body missing: {}", snap.content_html);
        assert!(
            snap.content_html.contains(r#"<figure class="video-embed">"#),
            "video-embed figure missing: {}",
            snap.content_html
        );
        assert!(
            snap.content_html.contains("https://www.youtube.com/watch?v=vYV02ObXmlA"),
            "youtube watch link missing: {}",
            snap.content_html
        );
        assert!(
            snap.content_html.contains("https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg"),
            "youtube poster missing: {}",
            snap.content_html
        );
        assert!(snap.content_html.contains("Watch on YouTube"));
        assert!(snap.content_html.contains("The rare samples in Radiohead"));
        // Fallback DOM thumbnail must pick the video poster inside the article, not header logo images.
        assert_eq!(
            snap.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg")
        );
        for forbidden in [
            "logo-colors",
            "circle-mask.png",
            "MENU",
            "Carbon Ads",
            "Socials",
            "19m ago",
            "Fave",
            "Copy link",
            "Comments 0",
            "goes against guidelines",
            "need to be a member",
            "login loop",
            "cannot comment",
            "<lite-youtube",
            "<iframe",
        ] {
            assert!(
                !snap.content_html.contains(forbidden),
                "unexpected boilerplate '{forbidden}' in: {}",
                snap.content_html
            );
        }

        // Re-cleaning is idempotent and preserves <figure class="video-embed"> without duplicating
        // wrappers (ignore ammonia's randomized HashMap order for injected <img> attrs).
        let re_cleaned = HtmlSanitizer::clean_with_base(&snap.content_html, Some(&base));
        let strip_img_meta = |s: &str| {
            s.replace(r#" referrerpolicy="no-referrer""#, "")
                .replace(r#" loading="lazy""#, "")
                .replace(r#" decoding="async""#, "")
        };
        assert_eq!(strip_img_meta(&snap.content_html), strip_img_meta(&re_cleaned));
        assert!(re_cleaned.contains(r#"referrerpolicy="no-referrer""#));
        assert!(re_cleaned.contains(r#"loading="lazy""#));
        assert!(re_cleaned.contains(r#"decoding="async""#));
    }

    #[test]
    fn test_clean_preserves_youtube_and_vimeo_embeds_and_strips_untrusted_iframes() {
        let base = Url::parse("https://blog.example.org/posts/demo").unwrap();
        let raw = r#"
            <lite-youtube videoid="dQw4w9WgXcQ" title="Rick &amp; Roll &lt;HD&gt;">fallback_secret</lite-youtube>
            <lite-vimeo videoid="123456789" poster="https://cdn.example.org/v.jpg" title="Vimeo Film"></lite-vimeo>
            <iframe src="https://www.youtube-nocookie.com/embed/aircAruvnKk" title="YouTube video player">yt_inner</iframe>
            <iframe src="about:blank" data-src="//www.youtube.com/embed/vYV02ObXmlA">lazy_inner</iframe>
            <iframe src="https://example.org/placeholder.html" data-src="https://www.youtube.com/embed/9bZkp7q19f0">placeholder_inner</iframe>
            <iframe src="https://player.vimeo.com/video/987654321" title="Demo Talk">vimeo_inner</iframe>
            <iframe src="https://www.youtube.com/embed/videoseries?list=PL123">playlist_inner</iframe>
            <iframe src="https://evil.example/embed/1">iframe_secret</iframe>
            <lite-youtube videoid="bad/id" poster="http://127.0.0.1/p.jpg">bad_yt</lite-youtube>
        "#;
        let cleaned = HtmlSanitizer::clean_with_base(raw, Some(&base));
        assert!(cleaned.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        assert!(cleaned.contains("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"));
        assert!(cleaned.contains("Rick &amp; Roll &lt;HD&gt; · Watch on YouTube"));
        assert!(cleaned.contains("https://vimeo.com/123456789"));
        assert!(cleaned.contains("https://cdn.example.org/v.jpg"));
        assert!(cleaned.contains("Vimeo Film · Watch on Vimeo"));
        assert!(cleaned.contains("https://www.youtube.com/watch?v=aircAruvnKk"));
        assert!(cleaned.contains("https://www.youtube.com/watch?v=vYV02ObXmlA"));
        assert!(cleaned.contains("https://www.youtube.com/watch?v=9bZkp7q19f0"));
        assert!(cleaned.contains("https://vimeo.com/987654321"));
        assert!(cleaned.contains("Demo Talk · Watch on Vimeo"));
        for forbidden in [
            "<iframe",
            "<lite-youtube",
            "<lite-vimeo",
            "fallback_secret",
            "yt_inner",
            "lazy_inner",
            "placeholder_inner",
            "vimeo_inner",
            "playlist_inner",
            "videoseries",
            "evil.example",
            "iframe_secret",
            "127.0.0.1",
            "bad_yt",
            "YouTube video player",
        ] {
            assert!(!cleaned.contains(forbidden), "unexpected '{forbidden}' in: {cleaned}");
        }
    }

    #[test]
    fn test_extract_snapshot_guards_tier4_tier5_fallbacks_and_preserves_lightbox_images() {
        let base = Url::parse("https://blog.example.org/compilers").unwrap();

        // 1. `<h1 id="content">` skip-link target must NOT match Tier 5 and drop the essay;
        //    and `<a class="lightbox"><img ...></a>` must NOT be stripped as boilerplate.
        let heading_id_html = r#"<!DOCTYPE html><html><body>
            <h1 id="content">How Compilers Work</h1>
            <p>Compilers translate source programs into machine instructions through lexing, parsing, and optimization.</p>
            <a class="lightbox" href="https://blog.example.org/diagram-full.png"><img src="https://blog.example.org/diagram.png" alt="Pipeline"></a>
        </body></html>"#;
        let snap1 = HtmlSanitizer::extract_snapshot_with_base(heading_id_html, Some(&base));
        assert!(snap1.content_html.contains("machine instructions"));
        assert!(snap1.content_html.contains("https://blog.example.org/diagram.png"));

        // 2. A tiny stray `.story` promo card must NOT beat a long `#content` essay.
        let long_body =
            "Detailed technical analysis of compiler backends and register allocation. ".repeat(12);
        let promo_html = format!(
            r#"<!DOCTYPE html><html><body>
                <div id="content"><p>{long_body}</p></div>
                <div class="promo"><div class="story">Short promo</div></div>
            </body></html>"#
        );
        let snap2 = HtmlSanitizer::extract_snapshot_with_base(&promo_html, Some(&base));
        assert!(snap2.content_html.contains("register allocation"));
        assert!(!snap2.content_html.contains("Short promo"));
    }

    #[test]
    fn test_mathml_and_annotation_xml_mxss_payloads_are_neutralized() {
        let base = Url::parse("https://blog.example.org/math-mxss").unwrap();
        let payloads = [
            "<math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math>",
            r#"<p class="math-mxss"><math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math></p>"#,
            r#"<math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math>"#,
            r#"<p class="math-mxss"><math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math></p>"#,
            r#"<div><math display="BLOCK"><semantics><mrow><mi>x</mi></mrow><annotation-xml encoding="application/xhtml+xml"><p>injected</p><script>alert(3)</script></annotation-xml></semantics></math></div>"#,
            r#"<p>Formula:<math display="BLOCK"><semantics><mrow><mi>x</mi></mrow><annotation-xml encoding="application/xhtml+xml"><span>injected</span><p><img src=x onerror=alert(1)><script>alert(4)</script></p></annotation-xml></semantics></math></p>"#,
        ];
        for payload in payloads {
            let cleaned = HtmlSanitizer::clean(payload);
            let cleaned_with_base = HtmlSanitizer::clean_with_base(payload, Some(&base));
            let snap = HtmlSanitizer::extract_snapshot_with_base(payload, Some(&base));
            for out in [&cleaned, &cleaned_with_base, &snap.content_html] {
                let lower = out.to_ascii_lowercase();
                assert!(!lower.contains("onerror"), "onerror survived in: {out}");
                assert!(!lower.contains("<script"), "script tag survived in: {out}");
                assert!(!lower.contains("alert("), "script payload survived in: {out}");
                assert!(!lower.contains("annotation-xml"), "annotation-xml survived in: {out}");
                assert!(!lower.contains("injected"), "annotation-xml content survived in: {out}");
            }
        }
    }

    fn serialize_reader_fragment_nodes(raw: &str, base: Option<&Url>) -> String {
        let nodes = semantic::preprocess_reader_fragment_nodes(raw, base);
        let mut out = String::new();
        dom::serialize_nodes(&nodes, &mut out);
        out
    }

    #[test]
    fn test_preprocess_reader_fragment_strips_dangerous_containers_and_lifts_semantics() {
        let raw = concat!(
            r#"<p class="author-line"><a href="https://example.org/a">Author</a></p>"#,
            "<p>Visible</p>",
            "<noscript><p>Hidden noscript</p></noscript>",
            "<template><p>Hidden template</p></template>",
            "<object data=\"x\">Hidden object</object>",
            "<embed src=\"y\"/>",
            r#"<lite-youtube videoid="dQw4w9WgXcQ"></lite-youtube>"#,
            r#"<iframe src="https://evil.example/embed">bad_iframe</iframe>"#,
        );
        let base = Url::parse("https://example.org/post").unwrap();
        let out = serialize_reader_fragment_nodes(raw, Some(&base));
        assert!(out.contains(r#"<p><em><a href="https://example.org/a">Author</a></em></p>"#));
        assert!(out.contains("<p>Visible</p>"));
        assert!(out.contains(r#"<figure class="video-embed">"#));
        assert!(out.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        for forbidden in [
            "Hidden noscript",
            "Hidden template",
            "Hidden object",
            "bad_iframe",
            "<embed",
            "<iframe",
        ] {
            assert!(!out.contains(forbidden), "unexpected '{forbidden}' in: {out}");
        }
    }

    #[test]
    fn test_preprocess_reader_fragment_preserves_inline_img_classes_and_drops_hidden_imgs() {
        let raw = concat!(
            r#"<p>Solve <img class="latex" src="https://blog.example.org/math/eq1.png" alt="x^2 + 1">.</p>"#,
            r#"<p>Hi <img class="wp-smiley" src="https://blog.example.org/assets/smile.png" alt="🙂">"#,
            r#" <img class="emoji" src="https://blog.example.org/assets/wave.png" alt="👋"></p>"#,
            r#"<p><img class="hidden" src="https://blog.example.org/secret1.png" alt="h1">"#,
            r#"<img style="display:none" src="https://blog.example.org/secret2.png" alt="h2"></p>"#,
        );
        let base = Url::parse("https://blog.example.org/post").unwrap();
        let reader_out = serialize_reader_fragment_nodes(raw, Some(&base));
        assert!(reader_out.contains(r#"class="latex""#), "latex img class lost: {reader_out}");
        assert!(
            reader_out.contains(r#"class="wp-smiley""#),
            "wp-smiley img class lost: {reader_out}"
        );
        assert!(reader_out.contains(r#"class="emoji""#), "emoji img class lost: {reader_out}");
        assert!(!reader_out.contains("secret1.png"), "hidden class img survived: {reader_out}");
        assert!(!reader_out.contains("secret2.png"), "display:none img survived: {reader_out}");

        // The ammonia-backed sanitizer still strips `class` from `<img>` while preserving
        // case-insensitive `<figure class="VIDEO-EMBED">`.
        let sanitized = HtmlSanitizer::clean_with_base(
            concat!(
                r#"<p><img class="latex" src="https://blog.example.org/math/eq1.png" alt="x^2 + 1"></p>"#,
                r#"<figure class="VIDEO-EMBED"><img src="https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" alt="Demo"></figure>"#,
            ),
            Some(&base),
        );
        assert!(
            !sanitized.contains(r#"class="latex""#),
            "ammonia should strip img class: {sanitized}"
        );
        assert!(
            sanitized.contains(r#"<figure class="video-embed">"#),
            "mixed-case video-embed figure class not normalized: {sanitized}"
        );
    }

    #[test]
    fn test_plain_text_collapses_whitespace_decodes_entities_and_skips_non_prose_containers() {
        assert_eq!(HtmlSanitizer::plain_text("  Plain\n  snippet\t "), "Plain snippet");
        assert_eq!(HtmlSanitizer::plain_text("   "), "");
        assert_eq!(
            HtmlSanitizer::plain_text(
                "<html><head><title>Page Title</title><style>.x { color: red; }</style></head>\
                 <body><script>evil()</script><noscript>Hidden</noscript><template>Tpl</template>\
                 <svg><text>Icon</text></svg><p>CO<sub>2</sub> &amp; H<sub>2</sub>O</p>\
                 <p>Line 1<br/>Line 2</p></body></html>"
            ),
            "CO2 & H2O Line 1 Line 2"
        );
        assert_eq!(HtmlSanitizer::plain_text("a < b &amp; c > d"), "a < b & c > d");
        assert_eq!(
            HtmlSanitizer::plain_text(
                r#"<p>Value <math><semantics><mrow><mi>x</mi></mrow><annotation encoding="application/x-tex">x</annotation></semantics></math> ok</p><textarea>draft</textarea>"#
            ),
            "Value x ok"
        );
    }

    #[test]
    fn test_extract_snapshot_with_options_handles_video_channels_duration_doi_url_and_no_body() {
        let yt_url = Url::parse("https://www.youtube.com/watch?v=abc123XYZ89").unwrap();
        let yt_html = r#"<html><head>
            <title>Essence of Linear Algebra - YouTube</title>
            <meta property="og:title" content="Essence of Linear Algebra" />
            <meta property="og:description" content="Visual intuition for matrices." />
            <meta property="og:image" content="https://i.ytimg.com/vi/abc123XYZ89/hqdefault.jpg" />
            <meta itemprop="datePublished" content="2024-06-15" />
            <meta itemprop="duration" content="PT45M10S" />
        </head><body>
            <span itemprop="author"><link itemprop="name" content="3Blue1Brown" /></span>
            <article><p>Should not be stored as reader HTML</p></article>
        </body></html>"#;

        let snap = HtmlSanitizer::extract_snapshot_with_options(
            yt_html,
            Some(&yt_url),
            ExtractSnapshotOptions { include_body_html: false, preserve_channel_authors: true },
        );
        assert_eq!(snap.title.as_deref(), Some("Essence of Linear Algebra"));
        assert_eq!(snap.authors, vec!["3Blue1Brown"]);
        assert_eq!(snap.author.as_deref(), Some("3Blue1Brown"));
        assert_eq!(snap.release_year, Some(2024));
        assert_eq!(
            snap.published_at.map(crate::UtcDateTime::to_rfc3339_secs).as_deref(),
            Some("2024-06-15T12:00:00Z")
        );
        assert_eq!(snap.summary.as_deref(), Some("Visual intuition for matrices."));
        assert_eq!(
            snap.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/abc123XYZ89/hqdefault.jpg")
        );
        assert_eq!(snap.duration_secs, Some(2_710));
        assert_eq!(snap.content_html, "");

        // Fallback JSON duration + JSON-LD uploadDate & raw channel author
        let vimeo_url = Url::parse("https://vimeo.com/123456789").unwrap();
        let vimeo_html = r#"<html><head>
            <script type="application/ld+json">
              {"@type":"VideoObject","name":"Talk","author":{"@type":"Person","name":"2MinutePapers"},"uploadDate":"2025-02-01"}
            </script>
        </head><body><script>{"lengthSeconds":"615"}</script></body></html>"#;
        let vimeo_snap = HtmlSanitizer::extract_snapshot_with_options(
            vimeo_html,
            Some(&vimeo_url),
            ExtractSnapshotOptions { include_body_html: false, preserve_channel_authors: true },
        );
        assert_eq!(vimeo_snap.authors, vec!["2MinutePapers"]);
        assert_eq!(vimeo_snap.release_year, Some(2025));
        assert_eq!(vimeo_snap.duration_secs, Some(615));

        // DOI fallback from page URL (query/fragment stripping, %2F decoding, ?doi= query param)
        let doi_url =
            Url::parse("https://dl.acm.org/doi/10.1145/359545.359563?utm_source=hn#abstract")
                .unwrap();
        let book_html = r#"<html><head>
            <meta name="description" content="Generic site description" />
            <meta name="citation_abstract" content="Primary abstract summary." />
            <meta property="books:isbn" content="978-0-306-40615-7" />
        </head><body><article><p>Body.</p></article></body></html>"#;
        let book_snap = HtmlSanitizer::extract_snapshot_with_base(book_html, Some(&doi_url));
        assert_eq!(book_snap.doi.as_deref(), Some("10.1145/359545.359563"));
        assert_eq!(book_snap.isbn.as_deref(), Some("9780306406157"));
        assert_eq!(book_snap.summary.as_deref(), Some("Primary abstract summary."));
        assert_eq!(book_snap.duration_secs, None);

        let pct_doi_url =
            Url::parse("https://onlinelibrary.wiley.com/doi/10.1002%2Fasi.24567?ref=1").unwrap();
        let pct_snap = HtmlSanitizer::extract_snapshot_with_options(
            "<html><body><p>Hi</p></body></html>",
            Some(&pct_doi_url),
            ExtractSnapshotOptions { include_body_html: false, preserve_channel_authors: false },
        );
        assert_eq!(pct_snap.doi.as_deref(), Some("10.1002/asi.24567"));

        let query_doi_url =
            Url::parse("https://publisher.example/article?doi=10.1145/359545.359563&ref=1")
                .unwrap();
        let query_snap = HtmlSanitizer::extract_snapshot_with_options(
            "<html><body><p>Hi</p></body></html>",
            Some(&query_doi_url),
            ExtractSnapshotOptions { include_body_html: false, preserve_channel_authors: false },
        );
        assert_eq!(query_snap.doi.as_deref(), Some("10.1145/359545.359563"));
    }

    #[test]
    fn test_extract_snapshot_normalizes_html_meta_and_jsonld_titles_authors_and_abstracts() {
        let html = r#"<!DOCTYPE html>
        <html>
          <head>
            <meta name="citation_abstract" content="&lt;p&gt;In &lt;i&gt;Nature&lt;/i&gt;, &alpha;-synuclein &mdash; key result.&lt;/p&gt;" />
            <meta name="twitter:title" content="&lt;span class=&quot;x&quot;&gt;&lt;em&gt;Nature&lt;/em&gt;&lt;/span&gt; &mdash; Review" />
            <script type="application/ld+json">
              {
                "@context": "https://schema.org",
                "@type": "Article",
                "headline": "It&#8217;s in <i>Nature</i> &mdash; Review",
                "author": { "@type": "Person", "name": "<b>Ada</b> Lovelace &amp; <i>Alan</i> Turing" }
              }
            </script>
          </head>
          <body><article><p>Body text.</p></article></body>
        </html>"#;

        let snap = HtmlSanitizer::extract_snapshot(html);
        assert_eq!(snap.title.as_deref(), Some("<i>Nature</i> — Review"));
        assert_eq!(snap.summary.as_deref(), Some("In Nature, α-synuclein — key result."));
        assert_eq!(snap.authors, vec!["Ada Lovelace", "Alan Turing"]);

        // JSON-LD headline fallback decodes entities & preserves canonical inline formatting.
        let jsonld_only = r#"<!DOCTYPE html>
        <html><head>
          <script type="application/ld+json">
            { "@type": "Article", "headline": "It&#8217;s in <span class=\"j\"><i>Nature</i></span> &mdash; Review" }
          </script>
        </head><body></body></html>"#;
        let jsonld_snap = HtmlSanitizer::extract_snapshot(jsonld_only);
        assert_eq!(jsonld_snap.title.as_deref(), Some("It\u{2019}s in <i>Nature</i> — Review"));

        // Atom plain-text formatter escapes `<`/`>`/`&` inequalities and XSS markup cleanly,
        // splits paragraphs on whitespace-only blank lines, and preserves single newlines as `<br>`.
        assert_eq!(
            HtmlSanitizer::format_atom_plain_text_html(
                "For $x < y$ and $z > w$ & <script>alert(1)</script>.\n   \nSecond paragraph with Vec<T>."
            ),
            Some(
                "<p>For $x &lt; y$ and $z &gt; w$ &amp; &lt;script&gt;alert(1)&lt;/script&gt;.</p><p>Second paragraph with Vec&lt;T&gt;.</p>"
                    .to_owned()
            )
        );
        assert_eq!(
            HtmlSanitizer::format_atom_plain_text_html(
                "Line 1: Vec<T>\nLine 2: a < b\n \t \nPara 2"
            ),
            Some("<p>Line 1: Vec&lt;T&gt;<br>Line 2: a &lt; b</p><p>Para 2</p>".to_owned())
        );
        assert_eq!(
            HtmlSanitizer::plain_text_excerpt_preserving_math(
                "<p>Using Vec<T>, Result<T, E>, and Option<U> in <i>Rust</i>.</p>",
                320
            ),
            "Using Vec<T>, Result<T, E>, and Option<U> in Rust."
        );
    }

    fn fresh_builder_sanitize_for_parity(html: &str, base_url: Option<&Url>) -> String {
        let valid_base = base_url.filter(|base| validate_public_url(base).is_ok()).cloned();
        let filter_base = valid_base.clone();
        let mut builder = ammonia::Builder::default();
        builder.url_schemes(HashSet::from(["http", "https", "mailto"]));
        builder.add_clean_content_tags(PROSE_CLEAN_CONTENT_TAGS);
        configure_safe_mathml(&mut builder);
        builder.add_allowed_classes("figure", ["paper-equation"]);
        builder.add_allowed_classes("span", ["paper-eqno"]);
        builder.add_tag_attributes("code", ["class"]);
        builder.add_generic_attributes(["id"]);
        builder.set_tag_attribute_value("img", "referrerpolicy", "no-referrer");
        builder.set_tag_attribute_value("img", "loading", "lazy");
        builder.set_tag_attribute_value("img", "decoding", "async");
        if let Some(base) = valid_base {
            builder.url_relative(ammonia::UrlRelative::RewriteWithBase(base));
        }
        builder.attribute_filter(move |element, attribute, value| {
            if attribute.eq_ignore_ascii_case("id") {
                return normalize_prose_id(value);
            }
            if element.eq_ignore_ascii_case("code") && attribute.eq_ignore_ascii_case("class") {
                return normalize_code_class_attr(value).map(Cow::Owned);
            }
            match filter_mathml_layout_attr(element, attribute, value) {
                MathMlAttrFilter::Keep(v) => return Some(v),
                MathMlAttrFilter::Drop => return None,
                MathMlAttrFilter::NotHandled => {}
            }
            HtmlSanitizer::filter_sanitized_url_attr(
                element,
                attribute,
                value,
                filter_base.as_ref(),
            )
        });
        builder.clean(html).to_string()
    }

    #[test]
    fn test_cached_ammonia_builder_matches_fresh_builder_parity_and_isolates_threads() {
        let normalize_img_attr_order = |s: &str| {
            // `ammonia` iterates a HashMap when injecting static `<img>` attributes.
            s.replace(r#" referrerpolicy="no-referrer""#, "")
                .replace(r#" loading="lazy""#, "")
                .replace(r#" decoding="async""#, "")
        };
        let public_base = Url::parse("https://blog.example.org/posts/2026/").unwrap();
        let private_base = Url::parse("https://roche.tail1234.ts.net/posts/2026/").unwrap();
        let cases = [
            r##"<p id="sec-1"><a href="/about">About</a> <a href="sub/page">Rel</a> <a href="#fn1">Fn</a> <a href="mailto:hi@example.org">Mail</a> <a href="javascript:alert(1)">XSS</a> <a href="http://127.0.0.1/x">Priv</a></p>"##,
            r#"<figure class="paper-equation"><math display="block"><mfrac><mi mathvariant="bold">x</mi><mn>2</mn></mfrac><annotation>drop</annotation></math><span class="paper-eqno">(1)</span></figure>"#,
            r#"<pre><code class="language-rust">fn main() {}</code></pre><img src="/img/pic.png" alt="Pic"><img src="//cdn.example.org/hero.webp" alt="CDN">"#,
            r#"<script>alert(1)</script><blockquote cite="/source"><p>Quote</p></blockquote>"#,
        ];

        for html in cases {
            for base in [None, Some(&public_base), Some(&private_base)] {
                let expected = fresh_builder_sanitize_for_parity(html, base);
                let valid_base = base.filter(|u| validate_public_url(u).is_ok());
                let actual =
                    HtmlSanitizer::sanitize_prepared_html_with_valid_base(html, valid_base);
                assert_eq!(
                    normalize_img_attr_order(&actual),
                    normalize_img_attr_order(&expected),
                    "cached builder diverged for base={base:?} html={html}"
                );
                if expected.contains("<img") {
                    assert!(actual.contains(r#"referrerpolicy="no-referrer""#));
                    assert!(actual.contains(r#"loading="lazy""#));
                    assert!(actual.contains(r#"decoding="async""#));
                }
            }
        }

        // Concurrent threads with distinct base URLs must never bleed base URLs across threads.
        let handles: Vec<_> = (0..8)
            .map(|idx| {
                std::thread::spawn(move || {
                    let base = Url::parse(&format!("https://site{idx}.example.org/dir/")).unwrap();
                    for _ in 0..64 {
                        let out = HtmlSanitizer::clean_with_base(
                            r#"<p><a href="page.html">P</a><img src="/pic.png"></p>"#,
                            Some(&base),
                        );
                        assert!(
                            out.contains(&format!("https://site{idx}.example.org/dir/page.html"))
                        );
                        assert!(out.contains(&format!("https://site{idx}.example.org/pic.png")));
                        let no_base =
                            HtmlSanitizer::clean(r##"<a href="#local">L</a><img src="/rel.png">"##);
                        assert!(no_base.contains(r##"href="#local""##));
                        assert!(!no_base.contains("rel.png"));
                    }
                })
            })
            .collect();
        for handle in handles {
            handle.join().unwrap();
        }
    }

    #[test]
    fn test_extract_preview_thumbnail_meta_variants_https_preference_and_ssrf_guard() {
        let base = Url::parse("https://blog.example.com/posts/hello").unwrap();

        // 1. Prefers og:image:secure_url (HTTPS) over cleartext og:image (HTTP)
        let http_then_https = r#"<!doctype html><html><head>
            <meta property="og:image" content="http://cdn.example.com/hero.jpg">
            <meta property="og:image:secure_url" content="https://cdn.example.com/hero.jpg">
        </head><body><img src="https://cdn.example.com/body.png"></body></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(http_then_https, Some(&base)).as_deref(),
            Some("https://cdn.example.com/hero.jpg")
        );

        // 2. Matches og:image:url and twitter:image:src and resolves relative URLs against base
        let og_url_html = r#"<html><head>
            <meta property="og:image:url" content="/assets/card.webp">
        </head><body></body></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(og_url_html, Some(&base)).as_deref(),
            Some("https://blog.example.com/assets/card.webp")
        );

        let twitter_src_html = r#"<html><head>
            <meta name="twitter:image:src" content="cover.png">
        </head><body></body></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(twitter_src_html, Some(&base)).as_deref(),
            Some("https://blog.example.com/posts/cover.png")
        );

        // 3. Falls back to valid HTTP when no valid HTTPS candidate exists
        let http_only = r#"<html><head>
            <meta property="og:image" content="http://legacy.example.com/card.jpg">
        </head><body></body></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(http_only, Some(&base)).as_deref(),
            Some("http://legacy.example.com/card.jpg")
        );

        // 4. Rejects SSRF private/loopback, credentials, SVG/ICO, emoji, and tracking pixels
        //    and picks the first valid HTTPS candidate after them
        let guarded = r#"<html><head>
            <meta property="og:image" content="http://127.0.0.1/secret.jpg">
            <meta property="og:image:secure_url" content="https://169.254.169.254/meta.jpg">
            <meta property="og:image:url" content="https://user:pass@cdn.example.com/a.jpg">
            <meta name="twitter:image" content="https://cdn.example.com/logo.svg">
            <meta name="twitter:image:src" content="https://cdn.example.com/favicon.ico">
            <meta property="og:image" content="https://s.w.org/images/core/emoji/15/72x72/1f600.png">
            <meta property="og:image" content="https://cdn.example.com/pixel.gif">
            <meta property="og:image" content="http://fallback.example.com/ok.jpg">
            <meta name="twitter:image:src" content="https://safe.example.com/final.webp">
        </head></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(guarded, Some(&base)).as_deref(),
            Some("https://safe.example.com/final.webp")
        );

        // 5. Does NOT fall back to arbitrary body <img> tags (immune to nav/avatar images)
        let body_only_img = r#"<html><head><title>No Meta</title></head>
            <body><nav><img src="https://cdn.example.com/avatar.jpg"></nav>
            <article><img src="https://cdn.example.com/hero.jpg"></article></body></html>"#;
        assert_eq!(extract_preview_thumbnail_from_html(body_only_img, Some(&base)), None);
        // Full snapshot with include_body_html=true still extracts the article body image
        let full = HtmlSanitizer::extract_snapshot_with_base(body_only_img, Some(&base));
        assert_eq!(full.thumbnail_url.as_deref(), Some("https://cdn.example.com/hero.jpg"));
    }

    #[test]
    fn test_extract_preview_thumbnail_handles_truncation_canonical_base_and_max_url_len() {
        let base = Url::parse("https://blog.example.com/posts/hello").unwrap();

        // Works on truncated HTML missing </head> and </body>, and resolves relative URLs
        // against <link rel="canonical"> when no explicit base_url is supplied
        let truncated = r#"<!doctype html><html><head><title>Hi</title><meta property="og:image" content="https://cdn.example.com/trunc.jpg"><meta name="description" content="cut off"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(truncated, Some(&base)).as_deref(),
            Some("https://cdn.example.com/trunc.jpg")
        );
        let canonical_base_html = r#"<html><head><link rel="canonical" href="https://canon.example.com/posts/1"><meta property="og:image" content="/images/card.webp"></head></html>"#;
        assert_eq!(
            extract_preview_thumbnail_from_html(canonical_base_html, None).as_deref(),
            Some("https://canon.example.com/images/card.webp")
        );

        // Rejects oversized thumbnail URLs (> MAX_SYNC_URL_LEN = 2048)
        let prefix = "https://cdn.example.com/";
        let exact_2048 = format!(
            "{prefix}{}.jpg",
            "a".repeat(crate::url_guard::MAX_SYNC_URL_LEN - prefix.len() - 4)
        );
        let over_2049 = format!("{exact_2048}x");
        assert_eq!(
            resolve_and_validate_thumbnail_url(&exact_2048, None).as_deref(),
            Some(exact_2048.as_str())
        );
        assert_eq!(resolve_and_validate_thumbnail_url(&over_2049, None), None);
        // Relative path that resolves past 2048 bytes when joined with a long base URL is rejected
        let long_base = Url::parse(&format!(
            "https://blog.example.com/{}/",
            "d".repeat(crate::url_guard::MAX_SYNC_URL_LEN - 40)
        ))
        .unwrap();
        assert_eq!(
            resolve_and_validate_thumbnail_url("aaaaaaaaaaaaaaaaaaaa.jpg", Some(&long_base)),
            None
        );
        assert_eq!(extract_preview_thumbnail_from_html("   ", Some(&base)), None);
    }

    #[test]
    fn test_extract_arxiv_html5_snapshot_and_abstract_only_detection() {
        let unavailable = "<html><head><title>No HTML for 2401.00001</title></head><body>HTML is not available for this paper.</body></html>";
        assert!(!is_arxiv_html5_document(unavailable));
        assert!(extract_arxiv_html5_snapshot(unavailable, None).is_none());

        let base = Url::parse("https://arxiv.org/html/2612.32252").unwrap();
        let valid_html5 = concat!(
            r#"<!doctype html><html><head><base href="/html/2612.32252v1/"><title>Riemann-8K</title></head><body>"#,
            r#"<article class="ltx_document"><h1>Riemann-8K</h1>"#,
            r#"<section><h2>1 Introduction</h2>"#,
            r#"<p>We introduce Riemann-8K, a formal reasoning benchmark derived from a large Lean library with thousands of verified intermediate goals and tactics for training mathematical theorem provers.</p>"#,
            r#"<p>Evaluation across four public benchmarks shows substantial improvements in pass@1 and pass@4 accuracy for open-weight models trained on verified demonstrations.</p>"#,
            r#"<figure><img src="fig/overview.png" alt="Overview"></figure>"#,
            r#"</section></article></body></html>"#,
        );
        assert!(is_arxiv_html5_document(valid_html5));
        let snap = extract_arxiv_html5_snapshot(valid_html5, Some(&base)).unwrap();
        assert!(snap.content_html.contains("<h2>1 Introduction</h2>"));
        assert!(snap.content_html.contains("https://arxiv.org/html/2612.32252v1/fig/overview.png"));
        assert!(!is_abstract_only_paper_html(&snap.content_html, snap.summary.as_deref()));

        // Legacy abstract-only <p> stored in entry_content matches both exact and 320-char truncated summary.
        let abstract_text = "In November 2026, a formal proof library spanning more than 17 million lines of Lean was released. Replaying a proof up to a chosen step recovers both the goal and the facts available to prove it. We use this context to turn intermediate theorems into training problems and verify candidate solutions in Lean against the original statement across four benchmarks.";
        let abstract_html = format!("<p>{abstract_text}</p>");
        let truncated_summary =
            HtmlSanitizer::plain_text_truncate(abstract_text, MAX_SUMMARY_CHARS);
        assert!(is_abstract_only_paper_html(&abstract_html, Some(abstract_text)));
        assert!(is_abstract_only_paper_html(&abstract_html, Some(&truncated_summary)));
        assert!(is_abstract_only_paper_html(
            &format!("<blockquote><p>Abstract: {abstract_text}</p></blockquote>"),
            Some(&truncated_summary)
        ));

        // Non-abstract reflowed body or structured HTML must never be misclassified as abstract-only.
        assert!(!is_abstract_only_paper_html("<p>Reflowed PDF body</p>", Some("Abstract")));
        assert!(!is_abstract_only_paper_html(
            &format!("<h2>Introduction</h2><p>{abstract_text}</p>"),
            Some(&truncated_summary)
        ));
    }

    #[test]
    fn test_paper_html_classification_utf8_rss_math_and_false_positive_guards() {
        // Multi-byte UTF-8 straddling byte offset 8 must never panic.
        assert!(!is_abstract_only_paper_html("<p>日本語の論文です</p>", None));
        assert!(is_abstract_only_paper_html(
            "<p>“ABC” is a theorem about manifolds.</p>",
            Some("“ABC” is a theorem about manifolds."),
        ));
        assert!(is_abstract_only_paper_html(
            "<p>Über — die Mannigfaltigkeiten</p>",
            Some("Über — die Mannigfaltigkeiten"),
        ));

        // Legacy arXiv RSS 2.0 announce header & punctuation variants (even with summary=None).
        let abs = "We prove convergence bounds for adaptive optimizers under heavy-tailed noise across convex and non-convex objectives.";
        assert!(is_abstract_only_paper_html(
            &format!("<p>arXiv:2604.01234v1 Announce Type: new Abstract: {abs}</p>"),
            None,
        ));
        assert!(is_abstract_only_paper_html(
            &format!("<p>arXiv:2604.01234v1 Announce Type: replace Abstract: {abs}</p>"),
            Some(abs),
        ));
        assert!(is_abstract_only_paper_html(
            &format!("<p><strong>Abstract.</strong> {abs}</p>"),
            None
        ));
        assert!(is_abstract_only_paper_html(&format!("<p>Abstract — {abs}</p>"), None));

        // Math-bearing abstracts and Abstract-only headings must still be detected as abstract-only.
        assert!(is_abstract_only_paper_html(
            "<section><h2>Abstract</h2><p>We prove <math><mi>P</mi><mo>=</mo><mi>N</mi><mi>P</mi></math> for small instances.</p></section>",
            Some("We prove P=NP for small instances."),
        ));
        assert!(is_abstract_only_paper_html(
            "<!-- <img> --><p title=\"<figure>\">We prove convergence bounds for adaptive optimizers under heavy-tailed noise.</p>",
            Some("We prove convergence bounds for adaptive optimizers under heavy-tailed noise."),
        ));
        assert!(!has_full_paper_reader_html("<p>Short RSS teaser.</p>", None));

        // Real short plain-<p> paper starting with an untruncated summary must NOT false-positive.
        let complete_summary = "We study attention scaling laws in small transformer models.";
        let real_plain_paper = format!(
            "<p>{complete_summary} Additional context motivates our design.</p><p>1. Introduction. {}</p><p>2. Method. {}</p>",
            "Experiments confirm the scaling trend across depths. ".repeat(8),
            "Further analysis validates every ablation. ".repeat(8),
        );
        assert!(!is_abstract_only_paper_html(&real_plain_paper, Some(complete_summary)));
        assert!(has_full_paper_reader_html(&real_plain_paper, Some(complete_summary)));

        // Non-LaTeXML text mentioning ltx_document in a script/comment must not pass is_arxiv_html5_document.
        assert!(!is_arxiv_html5_document(
            "<html><body><script>var x = 'ltx_document';</script><p>HTML is not available.</p></body></html>"
        ));

        // Unpunctuated "Abstract interpretation..." prose must NOT false-positive without a
        // matching summary or Abstract heading.
        let abstract_interp = format!(
            "<p>Abstract interpretation is a general theory of sound semantic approximation. {}</p>",
            "Static analyzers compute fixpoints over abstract domains. ".repeat(10),
        );
        assert!(!is_abstract_only_paper_html(&abstract_interp, None));
        assert!(has_full_paper_reader_html(&abstract_interp, None));

        // MathML <annotation> TeX source must be skipped in both classification and paragraph extraction.
        let math_with_annotation = concat!(
            "<p>We prove <math><semantics><mrow><mi>P</mi><mo>=</mo><mi>N</mi><mi>P</mi></mrow>",
            r#"<annotation encoding="application/x-tex">P=NP</annotation></semantics></math> here.</p>"#,
        );
        assert!(is_abstract_only_paper_html(math_with_annotation, Some("We prove P=NP here.")));

        // <blockquote> wrapping two <p> paragraphs must not double-count paragraph_count.
        assert!(is_abstract_only_paper_html(
            &format!(
                "<blockquote><p>Abstract: {abs}</p><p>Second paragraph of abstract.</p></blockquote>"
            ),
            None,
        ));

        // extract_paragraphs_plain_text preserves paragraph breaks, inline LaTeX, and skips annotations/scripts.
        let extracted = extract_paragraphs_plain_text(concat!(
            "<p>First paragraph with $x &lt; y$ and ",
            "<math><semantics><mrow><mi>a</mi><mo>+</mo><mi>b</mi></mrow>",
            r#"<annotation encoding="application/x-tex">a+b</annotation></semantics></math>.</p>"#,
            "<script>ignored()</script><p>Line 1<br>Line 2</p>",
        ));
        assert_eq!(extracted, "First paragraph with $x < y$ and a+b.\n\nLine 1\n\nLine 2");
    }

    #[test]
    fn test_base_href_security_and_html5_first_base_semantics() {
        let base = Url::parse("https://arxiv.org/html/2612.32252").unwrap();

        // Cross-origin <base> is ignored AND blocks a subsequent same-origin <base>.
        let cross_then_same = concat!(
            r#"<html><head><base href="https://evil.example/x/"><base href="/html/2612.32252v1/"></head>"#,
            r#"<body><article class="ltx_document"><h2>1 Intro</h2><p>"#,
            "Enough prose to survive sanitization and test base resolution across paragraphs in the paper body for verification. ",
            "Enough prose to survive sanitization and test base resolution across paragraphs in the paper body for verification.",
            r#"</p><figure><img src="fig/a.png" alt="A"></figure></article></body></html>"#,
        );
        let snap = HtmlSanitizer::extract_snapshot_with_base(cross_then_same, Some(&base));
        assert!(!snap.content_html.contains("evil.example"));
        assert!(!snap.content_html.contains("2612.32252v1/fig/a.png"));
        assert!(snap.content_html.contains("https://arxiv.org/html/fig/a.png"));

        // <base> inside <body> must be ignored.
        let base_in_body = concat!(
            r#"<html><head><title>Test</title></head><body><base href="/hijack/">"#,
            r#"<article><p>Body text with image.</p><figure><img src="fig/b.png" alt="B"></figure></article></body></html>"#,
        );
        let snap_body = HtmlSanitizer::extract_snapshot_with_base(base_in_body, Some(&base));
        assert!(!snap_body.content_html.contains("/hijack/"));
        assert!(snap_body.content_html.contains("https://arxiv.org/html/fig/b.png"));

        // Empty <base href=""> freezes base URL and blocks later <base>.
        let empty_then_same = concat!(
            r#"<html><head><base href=""><base href="/html/2612.32252v1/"></head>"#,
            r#"<body><article><p>Body text.</p><figure><img src="fig/c.png" alt="C"></figure></article></body></html>"#,
        );
        let snap_empty = HtmlSanitizer::extract_snapshot_with_base(empty_then_same, Some(&base));
        assert!(!snap_empty.content_html.contains("2612.32252v1"));
    }

    #[test]
    fn test_extract_snapshot_handles_blog_google_article_body_and_metadata() {
        let base = Url::parse(
            "https://blog.google/innovation-and-ai/technology/safety-security/unauthorized-exfiltration-testing-environment/",
        )
        .unwrap();
        let long_body_desc = "On December 24 and 25, 2026, Google experienced a cyber intrusion into a standalone cloud testing environment hosting Gemini models. ".repeat(4);
        let html = format!(
            r#"<!DOCTYPE html>
            <html>
              <head>
                <title>Unauthorized exfiltration from a testing environment</title>
                <meta name="description" content="{long_body_desc}" />
                <meta name="article-author" content="Heather Adkins, Chris Betz" />
                <meta property="og:title" content="Unauthorized exfiltration from a testing environment" />
                <meta property="og:description" content="Security teams recently identified unauthorized external access to a standalone testing environment. Here&#x27;s what we know." />
                <meta name="authors" content="Heather Adkins,Chris Betz" />
                <script type="application/ld+json">
                  {{"@type":"NewsArticle","author":{{"@type":"Person","name":"Heather Adkins"}}}}
                </script>
              </head>
              <body>
                <main>
                  <article class="uni-article-wrapper">
                    <section class="uni-article-hero">
                      <h1>Unauthorized exfiltration from a testing environment</h1>
                      <p>Dec 29, 2026</p><span>|</span>
                      <div class="uni-share-dropdown" data-component="uni-share-dropdown">
                        <uni-cta aria-haspopup="menu">Share</uni-cta>
                        <div class="uni-share-dropdown__menu" aria-hidden="true">
                          <ul class="uni-social-share">
                            <li><a href="https://twitter.com/intent/tweet">x.com</a></li>
                            <li><button><span>Copy link</span></button></li>
                          </ul>
                        </div>
                      </div>
                      <hr>
                      <a href="https://blog.google/authors/heather-adkins/"><p>Heather Adkins</p><p>VP, Security Engineering</p></a>
                      <p>Chris Betz</p><p>CISO, Google Cloud</p>
                      <hr>
                    </section>
                    <div class="article-container__ai-box-container">
                      <audio controls><p>Your browser does not support the audio element.</p></audio>
                      <button>Listen to article</button>
                      <select><option>1X</option><option>1.5X</option></select>
                    </div>
                    <section class="uni-container article-container">
                      <div class="uni-content uni-blog-article-container article-container__content" data-component="uni-article-body">
                        <div class="rich-text">
                          <p>On December 24 and 25, 2026, Google experienced a cyber intrusion into a standalone cloud testing environment.</p>
                          <p>Our security teams blocked the attacker’s access to the testing environment.</p>
                        </div>
                        <div class="uni-blog-article-tags article-tags" data-component="uni-article-tags">
                          <span>Posted in:</span>
                          <nav><a href="https://blog.google/innovation-and-ai/technology/safety-security/">Safety &amp; Security</a></nav>
                        </div>
                      </div>
                    </section>
                  </article>
                </main>
              </body>
            </html>"#
        );

        let snap = HtmlSanitizer::extract_snapshot_with_base(&html, Some(&base));
        assert_eq!(snap.authors, vec!["Heather Adkins", "Chris Betz"]);
        assert_eq!(snap.author.as_deref(), Some("Heather Adkins, Chris Betz"));
        assert_eq!(
            snap.summary.as_deref(),
            Some(
                "Security teams recently identified unauthorized external access to a standalone testing environment. Here's what we know."
            )
        );
        assert!(snap.content_html.contains("On December 24 and 25, 2026"));
        assert!(snap.content_html.contains("blocked the attacker"));
        for forbidden in [
            "Dec 29, 2026",
            "x.com",
            "Copy link",
            "Share",
            "Heather Adkins",
            "Chris Betz",
            "Your browser does not support",
            "Listen to article",
            "1.5X",
            "Posted in:",
        ] {
            assert!(
                !snap.content_html.contains(forbidden),
                "unexpected '{forbidden}' in: {}",
                snap.content_html
            );
        }

        // Concise `<meta name="description">` still takes priority over `og:description`.
        let concise_meta_html = r#"<html><head>
            <meta name="description" content="Concise editorial summary from meta description." />
            <meta property="og:description" content="Different social share summary text." />
        </head><body><article><p>Body text.</p></article></body></html>"#;
        let concise_snap = HtmlSanitizer::extract_snapshot(concise_meta_html);
        assert_eq!(
            concise_snap.summary.as_deref(),
            Some("Concise editorial summary from meta description.")
        );
    }

    #[test]
    fn test_extract_snapshot_strips_css_layer_popovers_and_interactive_controls() {
        let base = Url::parse("https://blog.example.org/posts/demo").unwrap();
        let layered_article = r#"<html><head><style>
            @layer components {
                .popover-menu { display: grid; visibility: hidden; }
                .desktop-callout { display: none; }
                @media (min-width: 1024px) { .desktop-callout { display: block; } }
            }
        </style></head><body><article>
            <div class="popover-menu"><ul><li><a href="https://x.com">x.com</a></li></ul></div>
            <div class="desktop-callout"><p>Desktop callout stays visible.</p></div>
            <button>Like 31</button>
            <select><option>English</option></select>
            <audio><p>No audio support</p></audio>
            <video><p>No video support</p></video>
            <canvas>Canvas fallback</canvas>
            <p>Clean essay paragraph.</p>
        </article></body></html>"#;
        let layered_snap = HtmlSanitizer::extract_snapshot_with_base(layered_article, Some(&base));
        assert!(layered_snap.content_html.contains("Desktop callout stays visible."));
        assert!(layered_snap.content_html.contains("Clean essay paragraph."));
        for forbidden in [
            "x.com",
            "Like 31",
            "English",
            "No audio support",
            "No video support",
            "Canvas fallback",
        ] {
            assert!(
                !layered_snap.content_html.contains(forbidden),
                "unexpected '{forbidden}' in: {}",
                layered_snap.content_html
            );
        }
        assert_eq!(
            HtmlSanitizer::plain_text_excerpt(
                "<button>Copy</button><audio>No audio</audio><p>Visible prose.</p>",
                320
            ),
            "Visible prose."
        );
        assert_eq!(
            HtmlSanitizer::plain_text_excerpt_preserving_math(
                "<button>Copy</button><select><option>1X</option></select><audio>No audio</audio><p>Keep Option&lt;T&gt; prose.</p>",
                320
            ),
            "Keep Option<T> prose."
        );

        // Concise CJK og:description (< 20 raw chars) and twitter:description fallback when
        // og:description is out of range are both handled cleanly.
        let long_meta = "Detailed body text dumped verbatim into meta description. ".repeat(10);
        let cjk_html = format!(
            r#"<html><head>
                <meta name="description" content="{long_meta}" />
                <meta property="og:description" content="テスト環境からの不正流出について" />
            </head><body><article><p>Body.</p></article></body></html>"#
        );
        assert_eq!(
            HtmlSanitizer::extract_snapshot(&cjk_html).summary.as_deref(),
            Some("テスト環境からの不正流出について")
        );

        let twitter_fallback_html = format!(
            r#"<html><head>
                <meta name="description" content="{long_meta}" />
                <meta property="og:description" content="Short" />
                <meta name="twitter:description" content="Clean concise standfirst summary from Twitter card." />
            </head><body><article><p>Body.</p></article></body></html>"#
        );
        assert_eq!(
            HtmlSanitizer::extract_snapshot(&twitter_fallback_html).summary.as_deref(),
            Some("Clean concise standfirst summary from Twitter card.")
        );
    }
}
