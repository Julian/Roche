use std::{borrow::Cow, io::Cursor};

use quick_xml::{
    Reader, Writer,
    events::{BytesDecl, BytesEnd, BytesStart, BytesText, Event},
};
use url::Url;

use super::subscription_url::{
    FeedSubscriptionSchemeKind, is_subscribe_on_android_host,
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
/// `rocheFeedType="podcast"`, `rocheShowInInbox="false"` (omitted when `true`), and optional
/// `htmlUrl`.
#[must_use]
pub fn export_opml_xml(entries: &[OpmlExportEntry], head_title: &str) -> String {
    let mut writer = Writer::new_with_indent(Cursor::new(Vec::new()), b' ', 2);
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
        if item.feed_type == FeedType::Podcast {
            outline.push_attribute(("rocheFeedType", "podcast"));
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

pub struct OpmlDocument;

impl OpmlDocument {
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
                    if tag.name().as_ref().eq_ignore_ascii_case("outline") =>
                {
                    let mut xml_url = None;
                    let mut html_url = None;
                    let mut title = None;
                    let mut text = None;
                    let mut explicit_podcast = false;
                    let mut show_in_inbox = true;

                    for (key, val) in xml_util::iter_attrs(&tag) {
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
                        } else if (key.eq_ignore_ascii_case("type")
                            || key.eq_ignore_ascii_case("rochefeedtype")
                            || key.eq_ignore_ascii_case("feedtype"))
                            && val.trim().eq_ignore_ascii_case("podcast")
                        {
                            explicit_podcast = true;
                        } else if key.eq_ignore_ascii_case("rocheshowininbox") {
                            let normalized = val.trim();
                            if normalized.eq_ignore_ascii_case("false") || normalized == "0" {
                                show_in_inbox = false;
                            } else if normalized.eq_ignore_ascii_case("true") || normalized == "1" {
                                show_in_inbox = true;
                            }
                        }
                    }

                    if let Some((feed_type, normalized_url)) = xml_url
                        .as_deref()
                        .and_then(|u| Self::normalize_outline_url(u, explicit_podcast))
                    {
                        results.push(OpmlOutline {
                            feed_type,
                            xml_url: normalized_url,
                            title: title.or(text),
                            html_url,
                            show_in_inbox,
                        });
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
        }

        results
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

    fn normalize_outline_url(raw_url: &str, explicit_podcast: bool) -> Option<(FeedType, Url)> {
        let (candidate, wrapper_kind) = match unwrap_feed_subscription_url_with_kind(raw_url) {
            Some((unwrapped, kind)) => (Cow::Owned(unwrapped), Some(kind)),
            None => (Cow::Borrowed(raw_url), None),
        };
        let url = parse_public_url(&candidate).ok()?;
        if is_subscribe_on_android_host(url.host_str()) {
            return None;
        }
        let requested_type =
            if explicit_podcast || wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast) {
                FeedType::Podcast
            } else {
                FeedType::Rss
            };
        super::FeedSource::Url(url).into_feed_url(requested_type).ok()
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
            },
            OpmlOutline {
                feed_type: FeedType::Podcast,
                xml_url: Url::parse("https://shows.example.com/pod.xml").unwrap(),
                title: Some("Deep Dive Pod".to_owned()),
                html_url: None,
                show_in_inbox: false,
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
            <outline type="rss" title="Pcast Pod" xmlUrl="pcast://shows.example.com/feed.xml" />
            <outline type="rss" title="Feed Scheme Blog" xmlUrl="feed://blog.example.com/rss.xml" />
            <outline type="podcast" title="Explicit Feed Pod" xmlUrl="feed://audio.example.com/rss.xml" />
            <outline type="rss" title="Pcast YouTube Handle" xmlUrl="pcast://www.youtube.com/@3Blue1Brown" />
            <outline type="rss" title="Bare SoA" xmlUrl="https://subscribeonandroid.com/" />
            <outline type="rss" title="SoA About" xmlUrl="https://subscribeonandroid.com/about/" />
            <outline type="rss" title="SSRF SoA" xmlUrl="https://subscribeonandroid.com/127.0.0.1/feed.xml" />
            <outline type="rss" title="SSRF Pcast" xmlUrl="pcast://127.0.0.1/feed.xml" />
          </body>
        </opml>"#;
        let outlines = OpmlDocument::parse(opml);
        assert_eq!(outlines.len(), 5);
        assert_eq!(outlines[0].feed_type, FeedType::Podcast);
        assert_eq!(
            outlines[0].xml_url.as_str(),
            "https://oxfordacademic.blubrry.net/feed/podcast/"
        );
        assert_eq!(outlines[1].feed_type, FeedType::Podcast);
        assert_eq!(outlines[1].xml_url.as_str(), "https://shows.example.com/feed.xml");
        assert_eq!(outlines[2].feed_type, FeedType::Rss);
        assert_eq!(outlines[2].xml_url.as_str(), "https://blog.example.com/rss.xml");
        assert_eq!(outlines[3].feed_type, FeedType::Podcast);
        assert_eq!(outlines[3].xml_url.as_str(), "https://audio.example.com/rss.xml");
        assert_eq!(outlines[4].feed_type, FeedType::Youtube);
        assert_eq!(outlines[4].xml_url.as_str(), "https://www.youtube.com/@3Blue1Brown");
    }
}
