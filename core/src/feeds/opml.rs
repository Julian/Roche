use std::{borrow::Cow, io::Cursor};

use quick_xml::{
    Reader, Writer,
    events::{BytesDecl, BytesEnd, BytesStart, BytesText, Event},
};
use url::Url;

use super::subscription_url::{
    FeedSubscriptionSchemeKind, is_feed_subscription_wrapper_url,
    unwrap_feed_subscription_url_with_kind,
};
use crate::{
    domain::{FeedType, OpmlOutline},
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url},
    xml_util,
};

const MAX_OPML_OUTLINES: usize = 2_000;

/// Single feed entry for OPML 2.0 XML export.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct OpmlExportEntry {
    pub feed_type: FeedType,
    pub xml_url: String,
    pub title: String,
    pub html_url: Option<String>,
    pub show_in_inbox: bool,
}

fn strip_illegal_xml_control_chars(raw: &str) -> String {
    raw.chars().filter(|&ch| ch >= ' ' || matches!(ch, '\t' | '\n' | '\r')).collect()
}

/// Generates an OPML 2.0 XML document from feed entries.
///
/// Strips XML 1.0 illegal control characters (`< 0x20` except `\t`, `\n`, `\r`) and preserves
/// `rocheFeedType="podcast"` / `rocheFeedType="rss"` for lossless Roche round-trips,
/// `rocheShowInInbox="false"` (omitted when `true`), and optional `htmlUrl`.
#[must_use]
pub fn export_opml_xml(entries: &[OpmlExportEntry], head_title: &str) -> String {
    let mut writer = Writer::new_with_indent(Cursor::new(Vec::new()), ' ', 2);
    let _ = writer.write_event(Event::Decl(BytesDecl::new("1.0", Some("UTF-8"), None)));

    let mut opml_start = BytesStart::new("opml");
    opml_start.push_attribute(("version", "2.0"));
    let _ = writer.write_event(Event::Start(opml_start));

    let clean_head_title = strip_illegal_xml_control_chars(head_title);
    let _ = writer.write_event(Event::Start(BytesStart::new("head")));
    let _ = writer.write_event(Event::Start(BytesStart::new("title")));
    let _ = writer.write_event(Event::Text(BytesText::new(&clean_head_title)));
    let _ = writer.write_event(Event::End(BytesEnd::new("title")));
    let _ = writer.write_event(Event::End(BytesEnd::new("head")));

    let _ = writer.write_event(Event::Start(BytesStart::new("body")));
    for item in entries {
        let clean_title = strip_illegal_xml_control_chars(&item.title);
        let clean_xml_url = strip_illegal_xml_control_chars(&item.xml_url);
        let mut outline = BytesStart::new("outline");
        outline.push_attribute(("type", "rss"));
        match item.feed_type {
            FeedType::Podcast => outline.push_attribute(("rocheFeedType", "podcast")),
            FeedType::Rss => outline.push_attribute(("rocheFeedType", "rss")),
            FeedType::Youtube | FeedType::Arxiv => {}
        }
        if !item.show_in_inbox {
            outline.push_attribute(("rocheShowInInbox", "false"));
        }
        outline.push_attribute(("text", clean_title.as_str()));
        outline.push_attribute(("title", clean_title.as_str()));
        outline.push_attribute(("xmlUrl", clean_xml_url.as_str()));
        if let Some(html_url) = item.html_url.as_deref().filter(|s| !s.trim().is_empty()) {
            let clean_html_url = strip_illegal_xml_control_chars(html_url);
            outline.push_attribute(("htmlUrl", clean_html_url.as_str()));
        }
        let _ = writer.write_event(Event::Empty(outline));
    }
    let _ = writer.write_event(Event::End(BytesEnd::new("body")));
    let _ = writer.write_event(Event::End(BytesEnd::new("opml")));

    let mut out = String::from_utf8(writer.into_inner().into_inner()).unwrap_or_default();
    out.push('\n');
    out
}

fn parse_explicit_roche_feed_type(raw: &str) -> Option<FeedType> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "rss" => Some(FeedType::Rss),
        "podcast" => Some(FeedType::Podcast),
        "youtube" => Some(FeedType::Youtube),
        "arxiv" => Some(FeedType::Arxiv),
        _ => None,
    }
}

pub struct OpmlDocument;

impl OpmlDocument {
    fn parse_outline_tag(tag: &BytesStart<'_>) -> Option<OpmlOutline> {
        let mut xml_url = None;
        let mut html_url = None;
        let mut title = None;
        let mut text = None;
        let mut roche_feed_type = None;
        let mut fallback_feed_type = None;
        let mut type_is_podcast = false;
        let mut show_in_inbox = true;

        for (key, val) in xml_util::iter_attrs(tag) {
            if key.eq_ignore_ascii_case("xmlurl") {
                xml_url = Some(val);
            } else if key.eq_ignore_ascii_case("htmlurl") {
                html_url = parse_public_url(&val)
                    .ok()
                    .filter(|u| u.as_str().len() <= MAX_SYNC_URL_LEN)
                    .map(String::from);
            } else if key.eq_ignore_ascii_case("title") {
                let clean = crate::math::normalize_plain_text(&val);
                if !clean.is_empty() {
                    title = Some(clean);
                }
            } else if key.eq_ignore_ascii_case("text") {
                let clean = crate::math::normalize_plain_text(&val);
                if !clean.is_empty() {
                    text = Some(clean);
                }
            } else if key.eq_ignore_ascii_case("rochefeedtype") {
                if let Some(parsed_type) = parse_explicit_roche_feed_type(&val) {
                    roche_feed_type = Some(parsed_type);
                }
            } else if key.eq_ignore_ascii_case("feedtype") {
                if let Some(parsed_type) = parse_explicit_roche_feed_type(&val) {
                    fallback_feed_type = Some(parsed_type);
                }
            } else if key.eq_ignore_ascii_case("type") && val.trim().eq_ignore_ascii_case("podcast")
            {
                type_is_podcast = true;
            } else if key.eq_ignore_ascii_case("rocheshowininbox") {
                let normalized = val.trim();
                if normalized.eq_ignore_ascii_case("false") || normalized == "0" {
                    show_in_inbox = false;
                } else if normalized.eq_ignore_ascii_case("true") || normalized == "1" {
                    show_in_inbox = true;
                }
            }
        }

        let explicit_attr_type = roche_feed_type
            .or(fallback_feed_type)
            .or_else(|| type_is_podcast.then_some(FeedType::Podcast));
        let (feed_type, normalized_url, explicit_feed_type) =
            xml_url.as_deref().and_then(|u| Self::normalize_outline_url(u, explicit_attr_type))?;
        Some(OpmlOutline {
            feed_type,
            xml_url: normalized_url,
            title: title.or(text),
            html_url,
            show_in_inbox,
            explicit_feed_type,
        })
    }

    /// Parses `<outline>` elements from an OPML XML document using `quick-xml`, stripping any
    /// leading UTF-8 BOM and tolerating minor HTML/XML quirks such as unclosed `<meta>` tags or
    /// mismatched end-tag casing.
    #[must_use]
    pub fn parse(opml: &str) -> Vec<OpmlOutline> {
        let clean = opml.strip_prefix('\u{FEFF}').unwrap_or(opml);
        let mut reader = Reader::from_str(clean);
        reader.config_mut().trim_text(true);
        reader.config_mut().check_end_names = false;
        let mut results = Vec::new();

        loop {
            if results.len() >= MAX_OPML_OUTLINES {
                break;
            }
            match reader.read_event() {
                Ok(Event::Start(tag) | Event::Empty(tag))
                    if tag.local_name().as_ref().eq_ignore_ascii_case("outline") =>
                {
                    if let Some(outline) = Self::parse_outline_tag(&tag) {
                        results.push(outline);
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
        }

        results
    }

    /// Validates and parses an OPML XML document in a single pass.
    ///
    /// Rejects empty documents, non-XML/plain-text/JSON payloads, malformed XML, non-`<opml>`
    /// root elements, and unclosed `<opml>` roots while accepting valid empty OPML documents
    /// (`<opml/>`, `<opml><body></body></opml>`) and namespace-prefixed roots (`<opml:opml>`).
    ///
    /// # Errors
    /// Returns a human-readable validation error message when `opml` is not a valid OPML document.
    pub fn parse_strict(opml: &str) -> Result<Vec<OpmlOutline>, String> {
        let clean = opml.strip_prefix('\u{FEFF}').unwrap_or(opml);
        if clean.trim().is_empty() {
            return Err("OPML document is empty".to_owned());
        }
        let mut reader = Reader::from_str(clean);
        reader.config_mut().trim_text(true);
        reader.config_mut().check_end_names = false;
        let mut results = Vec::new();
        let mut saw_root_element = false;
        let mut root_is_opml = false;
        let mut opml_depth: usize = 0;
        let mut closed_opml_root = false;

        loop {
            match reader.read_event() {
                Ok(Event::Text(text)) if !saw_root_element && !text.as_ref().trim().is_empty() => {
                    return Err("Invalid OPML: expected an <opml> XML document".to_owned());
                }
                Ok(Event::CData(_)) if !saw_root_element => {
                    return Err("Invalid OPML: unexpected CDATA before <opml> root".to_owned());
                }
                Ok(Event::End(_)) if !saw_root_element => {
                    return Err("Invalid OPML: malformed XML before <opml> root".to_owned());
                }
                Ok(Event::Start(tag)) => {
                    let is_opml = tag.local_name().as_ref().eq_ignore_ascii_case("opml");
                    if !saw_root_element {
                        saw_root_element = true;
                        if !is_opml {
                            return Err("Invalid OPML: root element must be <opml>".to_owned());
                        }
                        root_is_opml = true;
                        opml_depth = 1;
                    } else if is_opml {
                        opml_depth = opml_depth.saturating_add(1);
                    } else if tag.local_name().as_ref().eq_ignore_ascii_case("outline")
                        && results.len() < MAX_OPML_OUTLINES
                        && let Some(outline) = Self::parse_outline_tag(&tag)
                    {
                        results.push(outline);
                    }
                }
                Ok(Event::Empty(tag)) => {
                    let is_opml = tag.local_name().as_ref().eq_ignore_ascii_case("opml");
                    if !saw_root_element {
                        saw_root_element = true;
                        if !is_opml {
                            return Err("Invalid OPML: root element must be <opml>".to_owned());
                        }
                        root_is_opml = true;
                        closed_opml_root = true;
                    } else if tag.local_name().as_ref().eq_ignore_ascii_case("outline")
                        && results.len() < MAX_OPML_OUTLINES
                        && let Some(outline) = Self::parse_outline_tag(&tag)
                    {
                        results.push(outline);
                    }
                }
                Ok(Event::End(tag)) => {
                    if root_is_opml && tag.local_name().as_ref().eq_ignore_ascii_case("opml") {
                        opml_depth = opml_depth.saturating_sub(1);
                        if opml_depth == 0 {
                            closed_opml_root = true;
                        }
                    }
                }
                Ok(Event::Eof) => break,
                Err(_) => return Err("Invalid OPML: malformed XML".to_owned()),
                _ => {}
            }
        }

        if !root_is_opml || !closed_opml_root {
            return Err("Invalid OPML: missing or unclosed <opml> root element".to_owned());
        }
        Ok(results)
    }

    #[must_use]
    pub fn to_xml(outlines: &[OpmlOutline]) -> String {
        let entries: Vec<OpmlExportEntry> = outlines
            .iter()
            .map(|item| OpmlExportEntry {
                feed_type: item.feed_type,
                xml_url: item.xml_url.as_str().to_owned(),
                title: item.title.clone().unwrap_or_else(|| item.xml_url.as_str().to_owned()),
                html_url: item.html_url.clone(),
                show_in_inbox: item.show_in_inbox,
            })
            .collect();
        export_opml_xml(&entries, "Roche Feeds")
    }

    fn normalize_outline_url(
        raw_url: &str,
        explicit_attr_type: Option<FeedType>,
    ) -> Option<(FeedType, Url, bool)> {
        let (candidate, wrapper_kind) = match unwrap_feed_subscription_url_with_kind(raw_url) {
            Some((unwrapped, kind)) => (Cow::Owned(unwrapped), Some(kind)),
            None => (Cow::Borrowed(raw_url), None),
        };
        let url = parse_public_url(&candidate).ok()?;
        if is_feed_subscription_wrapper_url(&url) {
            return None;
        }
        let source = if wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast) {
            super::FeedSource::PodcastUrl(url)
        } else {
            super::FeedSource::Url(url)
        };
        let (feed_type, normalized_url) = source.resolve_feed_url(explicit_attr_type).ok()?;
        let explicit_feed_type = explicit_attr_type.is_some()
            || wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast)
            || matches!(feed_type, FeedType::Youtube | FeedType::Arxiv);
        Some((feed_type, normalized_url, explicit_feed_type))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_opml_parser_handles_quotes_entities_and_comments() {
        let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <body>
            <!-- <outline xmlUrl="https://commented-out.example.com/feed.xml" /> -->
            <outlineGroup title="Tech">
              <outline type="rss" text="Fake xmlUrl='https://spoofed.example.com/rss'" title="Rust &amp; Friends &#38; &#x26;" xmlUrl = "https://blog.rust-lang.org/feed.xml?a=1&amp;b=2" />
            </outlineGroup>
          </body>
        </opml>"#;

        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 1);
        assert_eq!(outlines[0].xml_url.as_str(), "https://blog.rust-lang.org/feed.xml?a=1&b=2");
        assert_eq!(outlines[0].title.as_deref(), Some("Rust & Friends & &"));
        assert_eq!(outlines[0].feed_type, FeedType::Rss);
    }

    #[test]
    fn test_opml_parser_skips_single_arxiv_paper_urls_and_keeps_valid_feeds() {
        let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <body>
            <outline type="rss" title="Rust Blog" xmlUrl="https://blog.rust-lang.org/feed.xml" />
            <outline type="rss" title="arXiv cs.AI" xmlUrl="https://rss.arxiv.org/rss/cs.AI" />
            <outline type="rss" title="Single arXiv Abs" xmlUrl="https://arxiv.org/abs/2301.07041" />
            <outline type="rss" title="Single arXiv PDF" xmlUrl="https://arxiv.org/pdf/2301.07041.pdf" />
            <outline type="rss" title="YouTube Channel" xmlUrl="https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA" />
          </body>
        </opml>"#;

        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 3);
        assert_eq!(outlines[0].feed_type, FeedType::Rss);
        assert_eq!(outlines[0].xml_url.as_str(), "https://blog.rust-lang.org/feed.xml");
        assert_eq!(outlines[1].feed_type, FeedType::Arxiv);
        assert_eq!(outlines[1].xml_url.as_str(), "https://rss.arxiv.org/rss/cs.AI");
        assert_eq!(outlines[2].feed_type, FeedType::Youtube);
        assert_eq!(
            outlines[2].xml_url.as_str(),
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
        );
    }

    #[test]
    fn test_opml_roundtrip_preserves_podcast_feed_type() {
        let exported = OpmlDocument::to_xml(&[
            OpmlOutline {
                feed_type: FeedType::Rss,
                xml_url: Url::parse("https://blog.example.com/feed.xml").unwrap(),
                title: Some("Essay Blog".to_owned()),
                html_url: Some("https://blog.example.com/".to_owned()),
                show_in_inbox: true,
                explicit_feed_type: false,
            },
            OpmlOutline {
                feed_type: FeedType::Podcast,
                xml_url: Url::parse("https://shows.example.com/pod.xml").unwrap(),
                title: Some("Deep Dive Pod".to_owned()),
                html_url: None,
                show_in_inbox: false,
                explicit_feed_type: true,
            },
        ]);
        assert!(exported.contains(r#"rocheFeedType="podcast""#));
        assert!(exported.contains(r#"htmlUrl="https://blog.example.com/""#));
        assert!(exported.contains(r#"rocheShowInInbox="false""#));
        // Default `show_in_inbox: true` must NOT emit `rocheShowInInbox`
        assert!(!exported.contains(r#"rocheShowInInbox="true""#));
        assert_eq!(exported.matches("rocheShowInInbox").count(), 1);

        let reparsed = OpmlDocument::parse(&exported);
        assert_eq!(reparsed.len(), 2);
        assert_eq!(reparsed[0].feed_type, FeedType::Rss);
        assert_eq!(reparsed[0].html_url.as_deref(), Some("https://blog.example.com/"));
        assert!(reparsed[0].show_in_inbox);
        assert_eq!(reparsed[1].feed_type, FeedType::Podcast);
        assert_eq!(reparsed[1].html_url, None);
        assert!(!reparsed[1].show_in_inbox);

        // Private/SSRF htmlUrl is stripped while preserving the valid outline itself
        let ssrf_html = r#"<opml version="2.0"><body>
          <outline type="rss" title="Safe Feed" xmlUrl="https://safe.example.com/rss.xml" htmlUrl="http://127.0.0.1/admin" />
        </body></opml>"#;
        let parsed_ssrf = OpmlDocument::parse(ssrf_html);
        assert_eq!(parsed_ssrf.len(), 1);
        assert_eq!(parsed_ssrf[0].html_url, None);

        let podcatcher = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0"><body>
          <outline type="podcast" text="Third-Party Pod" xmlUrl="https://casts.example.com/rss" />
        </body></opml>"#;
        let parsed_podcatcher = OpmlDocument::parse(podcatcher);
        assert_eq!(parsed_podcatcher.len(), 1);
        assert_eq!(parsed_podcatcher[0].feed_type, FeedType::Podcast);
    }

    #[test]
    fn test_export_opml_xml_strips_control_chars_and_preserves_html_url() {
        let xml = export_opml_xml(
            &[OpmlExportEntry {
                feed_type: FeedType::Podcast,
                xml_url: "https://shows.example.com/feed.xml".to_owned(),
                title: "Show\u{0000} &\u{0007} Tell".to_owned(),
                html_url: Some("https://shows.example.com/".to_owned()),
                show_in_inbox: true,
            }],
            "Roche Feeds Export",
        );
        assert!(!xml.contains('\u{0000}'));
        assert!(!xml.contains('\u{0007}'));
        assert!(xml.contains("<title>Roche Feeds Export</title>"));
        assert!(xml.contains(r#"rocheFeedType="podcast""#));
        assert!(xml.contains(r#"htmlUrl="https://shows.example.com/""#));
        assert!(!xml.contains("rocheShowInInbox"));
    }

    #[test]
    fn test_opml_parse_roche_show_in_inbox_variants() {
        let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <body>
            <outline type="rss" title="Omitted" xmlUrl="https://omitted.example.com/feed.xml" />
            <outline type="rss" title="False" rocheShowInInbox="false" xmlUrl="https://false.example.com/feed.xml" />
            <outline type="rss" title="Zero" rocheShowInInbox="0" xmlUrl="https://zero.example.com/feed.xml" />
            <outline type="rss" title="UpperFalse" ROCHESHOWININBOX=" FALSE " xmlUrl="https://upper.example.com/feed.xml" />
            <outline type="rss" title="True" rocheShowInInbox="true" xmlUrl="https://true.example.com/feed.xml" />
            <outline type="rss" title="One" rocheShowInInbox="1" xmlUrl="https://one.example.com/feed.xml" />
            <outline type="rss" title="Garbage" rocheShowInInbox="maybe" xmlUrl="https://garbage.example.com/feed.xml" />
          </body>
        </opml>"#;
        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 7);
        assert!(outlines[0].show_in_inbox);
        assert!(!outlines[1].show_in_inbox);
        assert!(!outlines[2].show_in_inbox);
        assert!(!outlines[3].show_in_inbox);
        assert!(outlines[4].show_in_inbox);
        assert!(outlines[5].show_in_inbox);
        assert!(outlines[6].show_in_inbox);
    }

    #[test]
    fn test_opml_parser_tolerates_utf8_bom_unclosed_head_meta_and_mismatched_end_tags() {
        let quirky = "\u{FEFF}<?xml version=\"1.0\" encoding=\"UTF-8\"?>\
            <opml version=\"2.0\">\
              <head><meta charset=\"utf-8\"><title>My Feeds</title></head>\
              <body>\
                <outline type=\"rss\" title=\"First\" xmlUrl=\"https://first.example.com/rss.xml\" />\
                <outline type=\"podcast\" text=\"Pod\" xmlUrl=\"https://pod.example.com/feed.xml\" />\
              </BODY>\
            </opml>";
        let outlines = OpmlDocument::parse(quirky);
        assert_eq!(outlines.len(), 2);
        assert_eq!(outlines[0].xml_url.as_str(), "https://first.example.com/rss.xml");
        assert_eq!(outlines[0].title.as_deref(), Some("First"));
        assert_eq!(outlines[1].feed_type, FeedType::Podcast);
        assert_eq!(outlines[1].xml_url.as_str(), "https://pod.example.com/feed.xml");

        // HTML tags & named HTML entities in OPML attributes decode cleanly.
        let with_entities = r#"<opml version="2.0"><body>
            <outline type="rss" title="&lt;i&gt;Nature&lt;/i&gt; &mdash; Briefing" xmlUrl="https://nature.example.com/rss.xml" />
            <outline type="rss" title="  " text="Caf&eacute; Notes" xmlUrl="https://cafe.example.com/rss.xml" />
        </body></opml>"#;
        let entity_outlines = OpmlDocument::parse(with_entities);
        assert_eq!(entity_outlines.len(), 2);
        assert_eq!(entity_outlines[0].title.as_deref(), Some("Nature — Briefing"));
        assert_eq!(entity_outlines[1].title.as_deref(), Some("Café Notes"));
    }

    #[test]
    fn test_opml_parser_unwraps_subscription_wrappers_and_rejects_bare_or_ssrf() {
        let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <body>
            <outline type="rss" title="VSI Pod" xmlUrl="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/" />
            <outline type="rss" title="Google Podcasts VSI" xmlUrl="https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8?sa=X&amp;ved=1" />
            <outline type="rss" title="Blubrry Direct VSI" xmlUrl="https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/" />
            <outline type="rss" title="Pcast Pod" xmlUrl="pcast://shows.example.com/feed.xml" />
            <outline type="rss" title="Feed Scheme Blog" xmlUrl="feed://blog.example.com/rss.xml" />
            <outline type="podcast" title="Explicit Feed Pod" xmlUrl="feed://audio.example.com/rss.xml" />
            <outline type="rss" title="Pcast YouTube Handle" xmlUrl="pcast://www.youtube.com/@3Blue1Brown" />
            <outline type="rss" title="Bare SoA" xmlUrl="https://subscribeonandroid.com/" />
            <outline type="rss" title="SoA About" xmlUrl="https://subscribeonandroid.com/about/" />
            <outline type="rss" title="Bare Google Podcasts" xmlUrl="https://podcasts.google.com/feed/" />
            <outline type="rss" title="Bad Google Podcasts" xmlUrl="https://podcasts.google.com/feed/!!!" />
            <outline type="rss" title="Non-URL Google Podcasts" xmlUrl="https://podcasts.google.com/feed/aGVsbG8=" />
            <outline type="rss" title="SSRF Google Podcasts" xmlUrl="https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA" />
            <outline type="rss" title="SSRF SoA" xmlUrl="https://subscribeonandroid.com/127.0.0.1/feed.xml" />
            <outline type="rss" title="SSRF Pcast" xmlUrl="pcast://127.0.0.1/feed.xml" />
          </body>
        </opml>"#;
        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 7);
        assert_eq!(outlines[0].feed_type, FeedType::Podcast);
        assert_eq!(
            outlines[0].xml_url.as_str(),
            "https://oxfordacademic.blubrry.net/feed/podcast/"
        );
        assert_eq!(outlines[1].feed_type, FeedType::Podcast);
        assert_eq!(
            outlines[1].xml_url.as_str(),
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
        );
        assert_eq!(outlines[2].feed_type, FeedType::Podcast);
        assert_eq!(
            outlines[2].xml_url.as_str(),
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
        );
        assert_eq!(outlines[3].feed_type, FeedType::Podcast);
        assert_eq!(outlines[3].xml_url.as_str(), "https://shows.example.com/feed.xml");
        assert_eq!(outlines[4].feed_type, FeedType::Rss);
        assert_eq!(outlines[4].xml_url.as_str(), "https://blog.example.com/rss.xml");
        assert_eq!(outlines[5].feed_type, FeedType::Podcast);
        assert_eq!(outlines[5].xml_url.as_str(), "https://audio.example.com/rss.xml");
        assert_eq!(outlines[6].feed_type, FeedType::Youtube);
        assert_eq!(outlines[6].xml_url.as_str(), "https://www.youtube.com/@3Blue1Brown");
        assert!(outlines[0].explicit_feed_type);
        assert!(outlines[1].explicit_feed_type);
        assert!(!outlines[2].explicit_feed_type);
        assert!(outlines[3].explicit_feed_type);
        assert!(!outlines[4].explicit_feed_type);
        assert!(outlines[5].explicit_feed_type);
        assert!(outlines[6].explicit_feed_type);
    }

    #[test]
    fn test_opml_podcast_app_exports_infer_podcast_and_honor_explicit_roche_rss_override() {
        // Real-world Apple Podcasts / Overcast / Pocket Casts / AntennaPod / Castro OPML exports
        // emit generic `type="rss"` on every podcast subscription.
        let opml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <head><title>Podcast Subscriptions</title></head>
          <body>
            <outline text="feeds">
              <outline type="rss" text="The Vergecast" xmlUrl="https://feeds.megaphone.fm/vergecast" />
              <outline type="rss" text="99% Invisible" xmlUrl="https://feeds.simplecast.com/BqbsxVfO" />
              <outline type="rss" text="Transistor Show" xmlUrl="https://feeds.transistor.fm/my-show" />
              <outline type="rss" text="Buzzsprout Pod" xmlUrl="https://feeds.buzzsprout.com/123456.rss" />
              <outline type="rss" text="Libsyn Pod" xmlUrl="https://feeds.libsyn.com/98765/rss" />
              <outline type="rss" text="Acast Pod" xmlUrl="https://feeds.acast.com/public/shows/demo" />
              <outline type="rss" text="Captivate Pod" xmlUrl="https://feeds.captivate.fm/demo-show/" />
              <outline type="rss" text="ART19 Daily" xmlUrl="https://rss.art19.com/the-daily" />
              <outline type="rss" text="Anchor Show" xmlUrl="https://anchor.fm/s/1234abcd/podcast/rss" />
              <outline type="rss" text="Blubrry Show" xmlUrl="https://feeds.blubrry.com/feeds/example.xml" />
              <outline type="rss" text="WP PowerPress" xmlUrl="https://example.org/feed/podcast/" />
              <outline type="rss" text="Custom Path Pod" xmlUrl="https://example.org/podcast/rss" />
              <outline type="rss" text="Custom Domain Pod" xmlUrl="https://custompod.example.org/feed.xml" />
              <outline type="rss" rocheFeedType="rss" text="Explicit RSS On Megaphone" xmlUrl="https://feeds.megaphone.fm/kept-as-rss" />
              <outline type="podcast" rocheFeedType="rss" text="Roche RSS Beats Type Podcast" xmlUrl="https://example.org/feed/podcast/override" />
              <outline type="rss" rocheFeedType="podcast" text="Explicit Roche Pod" xmlUrl="https://custom.example.org/feed.xml" />
            </outline>
          </body>
        </opml>"#;

        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 16);

        // First 12 are inferred as Podcast from known hosts & podcast paths with explicit_feed_type = false
        for (idx, outline) in outlines[..12].iter().enumerate() {
            assert_eq!(
                outline.feed_type,
                FeedType::Podcast,
                "expected Podcast for outline[{idx}] ({})",
                outline.xml_url
            );
            assert!(
                !outline.explicit_feed_type,
                "generic type=rss should set explicit_feed_type=false for outline[{idx}]"
            );
        }

        // Index 12: custom-domain feed with generic type="rss" -> FeedType::Rss, explicit_feed_type = false
        assert_eq!(outlines[12].feed_type, FeedType::Rss);
        assert!(!outlines[12].explicit_feed_type);

        // Index 13 & 14: explicit rocheFeedType="rss" overrides podcast host/path inference and type="podcast"
        assert_eq!(outlines[13].feed_type, FeedType::Rss);
        assert!(outlines[13].explicit_feed_type);
        assert_eq!(outlines[14].feed_type, FeedType::Rss);
        assert!(outlines[14].explicit_feed_type);

        // Index 15: explicit rocheFeedType="podcast"
        assert_eq!(outlines[15].feed_type, FeedType::Podcast);
        assert!(outlines[15].explicit_feed_type);

        // Lossless Roche-to-Roche export round-trip: BOTH RSS and Podcast emit explicit
        // `rocheFeedType`, so custom-domain manual RSS feeds and podcast-host RSS overrides both
        // round-trip with `explicit_feed_type == true`.
        let exported = OpmlDocument::to_xml(&[
            OpmlOutline {
                feed_type: FeedType::Rss,
                xml_url: Url::parse("https://feeds.megaphone.fm/kept-as-rss").unwrap(),
                title: Some("Kept RSS".to_owned()),
                html_url: None,
                show_in_inbox: true,
                explicit_feed_type: true,
            },
            OpmlOutline {
                feed_type: FeedType::Rss,
                xml_url: Url::parse("https://blog.example.org/rss.xml").unwrap(),
                title: Some("Normal Blog".to_owned()),
                html_url: None,
                show_in_inbox: true,
                explicit_feed_type: false,
            },
        ]);
        assert_eq!(exported.matches(r#"rocheFeedType="rss""#).count(), 2);
        let reparsed = OpmlDocument::parse(&exported);
        assert_eq!(reparsed.len(), 2);
        assert_eq!(reparsed[0].feed_type, FeedType::Rss);
        assert!(reparsed[0].explicit_feed_type);
        assert_eq!(reparsed[1].feed_type, FeedType::Rss);
        assert!(reparsed[1].explicit_feed_type);

        // `rocheFeedType` always beats `feedType` regardless of XML attribute order
        let attr_order_opml = r#"<opml version="2.0"><body>
            <outline type="rss" rocheFeedType="rss" feedType="podcast" xmlUrl="https://a.example.org/feed.xml" />
            <outline type="rss" feedType="podcast" rocheFeedType="rss" xmlUrl="https://b.example.org/feed.xml" />
        </body></opml>"#;
        let ordered = OpmlDocument::parse(attr_order_opml);
        assert_eq!(ordered.len(), 2);
        assert_eq!(ordered[0].feed_type, FeedType::Rss);
        assert!(ordered[0].explicit_feed_type);
        assert_eq!(ordered[1].feed_type, FeedType::Rss);
        assert!(ordered[1].explicit_feed_type);
    }

    #[test]
    fn test_opml_parse_strict_accepts_prefixed_and_empty_and_rejects_invalid() {
        let prefixed = r#"<?xml version="1.0" encoding="UTF-8"?>
        <opml:opml xmlns:opml="http://opml.org/spec2" version="2.0">
          <opml:body>
            <opml:outline type="rss" title="Prefixed" xmlUrl="https://prefixed.example.com/rss.xml" />
          </opml:body>
        </opml:opml>"#;
        let parsed = OpmlDocument::parse_strict(prefixed).unwrap();
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].title.as_deref(), Some("Prefixed"));

        assert_eq!(OpmlDocument::parse_strict("<opml/>").unwrap(), Vec::new());
        assert_eq!(OpmlDocument::parse_strict("<opml><body></body></opml>").unwrap(), Vec::new());

        for bad in [
            "",
            "   \n  ",
            "not xml at all",
            r#"{"opml": "<opml><body></body></opml>"}"#,
            "<rss><channel><title>Not OPML</title></channel></rss>",
            "<opml><body><outline xmlUrl=\"https://a.example/feed\" />",
            "<opml><body",
        ] {
            assert!(OpmlDocument::parse_strict(bad).is_err(), "expected error for {bad:?}");
        }
    }
}
