use anyhow::Result;
use url::Url;

use super::{
    ParsedFeedBatch, ParsedFeedItem, non_empty_opt,
    xml_feed::{RawXmlEntry, RawXmlLink, parse_xml_feed},
};
use crate::{
    domain::FeedType,
    media_urls::{self, resolve_and_validate_thumbnail_url},
    url_guard::parse_public_url,
};

fn is_alternate_link(link: &RawXmlLink) -> bool {
    link.rel.as_deref().is_none_or(|r| r.trim().eq_ignore_ascii_case("alternate"))
}

fn finalize_entry(entry: RawXmlEntry) -> Option<ParsedFeedItem> {
    let is_short = entry
        .links
        .iter()
        .any(|link| is_alternate_link(link) && link.href.to_ascii_lowercase().contains("/shorts/"));

    let video_id = entry
        .yt_video_id
        .or_else(|| {
            entry
                .guid
                .as_deref()
                .and_then(|g| g.strip_prefix("yt:video:"))
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned)
        })
        .or_else(|| {
            entry.links.iter().filter(|l| is_alternate_link(l)).find_map(|link| {
                Url::parse(&link.href).ok().and_then(|u| media_urls::extract_youtube_video_id(&u))
            })
        })?
        .trim()
        .to_owned();
    if !media_urls::is_valid_youtube_video_id(&video_id) {
        return None;
    }

    // Always canonicalize to https://www.youtube.com/watch?v={id} (even for Shorts)
    // so deterministic item UUIDs match Android across peer sync.
    let watch_url =
        parse_public_url(&format!("https://www.youtube.com/watch?v={video_id}")).ok()?;
    let title = entry.title.or(entry.media_title).unwrap_or_default();
    let explicit_author =
        entry.named_authors.into_iter().map(|a| a.trim().to_owned()).find(|a| !a.is_empty());
    let raw_content = entry
        .content_html
        .filter(|s| !s.is_empty())
        .or_else(|| entry.summary.clone().filter(|s| !s.is_empty()));
    let description = entry
        .media_description
        .filter(|d| !d.is_empty())
        .or_else(|| entry.summary.filter(|s| !s.is_empty()))
        .or_else(|| raw_content.clone())
        .unwrap_or_default();
    let thumbnail_url = entry
        .media_thumbnails
        .iter()
        .find_map(|thumb| resolve_and_validate_thumbnail_url(&thumb.raw, Some(&watch_url)))
        .or_else(|| media_urls::youtube_thumbnail_url(&watch_url));
    let published_at = entry.published_at.or(entry.updated_at);
    let is_youtube_plain_description = raw_content.is_none() && !description.is_empty();

    Some(ParsedFeedItem {
        title,
        url: Some(watch_url),
        guid: entry.guid,
        authors: explicit_author.into_iter().collect(),
        published_at,
        description,
        content_html: raw_content,
        thumbnail_url,
        audio_url: None,
        video_url: None,
        enclosure_mime_type: None,
        enclosure_file_size: None,
        duration_secs: None,
        chapters: Vec::new(),
        podcastindex_chapter_url: None,
        podcastindex_transcript_url: None,
        podcastindex_transcript_type: None,
        doi: None,
        is_short,
        is_youtube_plain_description,
        has_shared_url: false,
    })
}

/// Parses a `YouTube` Atom feed via the shared XML feed parser in [`super::xml_feed`],
/// handling empty `<media:description></media:description>` elements cleanly and tolerating
/// unknown HTML entities inside descriptions.
pub(super) fn parse_youtube_feed_batch(content: &str) -> Result<ParsedFeedBatch> {
    let raw_feed = parse_xml_feed(content, None)?;
    anyhow::ensure!(
        raw_feed.is_atom,
        "Unable to parse YouTube Atom feed: unsupported root element"
    );

    let site_url = raw_feed
        .links
        .iter()
        .filter(|l| is_alternate_link(l))
        .find_map(|l| parse_public_url(&l.href).ok());

    let items = raw_feed.entries.into_iter().filter_map(finalize_entry).collect();
    Ok(ParsedFeedBatch {
        resolved_feed_type: FeedType::Youtube,
        title: non_empty_opt(raw_feed.title),
        description: None,
        language: None,
        site_url,
        feed_thumbnail_url: None,
        episode_fallback_thumbnail_url: None,
        new_feed_url: None,
        items,
    })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn extract_all_media_descriptions(xml: &str) -> std::collections::HashMap<String, String> {
        parse_youtube_feed_batch(xml).map_or_default(|feed| {
            feed.items
                .into_iter()
                .filter_map(|item| {
                    let vid = media_urls::extract_youtube_video_id(item.url.as_ref()?)?;
                    (!item.description.is_empty()).then_some((vid, item.description))
                })
                .collect()
        })
    }

    #[test]
    fn test_is_youtube_feed_url_rejects_spoofed_hosts() {
        let valid = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA",
        )
        .unwrap();
        assert!(media_urls::is_youtube_feed_url(&valid));

        for spoofed in [
            "https://evil.example/page?q=youtube.com/feeds/videos.xml",
            "https://evil.example/youtube.com/feeds/videos.xml",
            "https://notyoutube.com/feeds/videos.xml",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        ] {
            let parsed = Url::parse(spoofed).unwrap();
            assert!(!media_urls::is_youtube_feed_url(&parsed), "expected false for {spoofed}");
        }
    }

    #[test]
    fn test_extract_channel_id() {
        assert_eq!(
            media_urls::extract_youtube_channel_id("UCX6OQ3DkcsbYNE6H8uQQuVA"),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA".to_string())
        );
        assert_eq!(
            media_urls::extract_youtube_channel_id(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA".to_string())
        );
        assert_eq!(
            media_urls::extract_youtube_channel_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA/videos"
            ),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA".to_string())
        );
        assert_eq!(
            media_urls::extract_youtube_channel_id(
                "https://evil.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            None
        );
        assert_eq!(
            media_urls::extract_youtube_channel_id(
                "https://www.youtube.com/channel/not-a-valid-id"
            ),
            None
        );
    }

    #[test]
    fn test_parse_youtube_atom_feed_multi_entry_descriptions() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <link rel="self" href="http://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"/>
         <id>yt:channel:UCX6OQ3DkcsbYNE6H8uQQuVA</id>
         <title>Test Channel</title>
         <entry>
          <id>yt:video:dQw4w9WgXcQ</id>
          <yt:videoId>dQw4w9WgXcQ</yt:videoId>
          <title>Test Video</title>
          <link rel="alternate" href="https://www.youtube.com/watch?v=dQw4w9WgXcQ"/>
          <published>2026-10-14T08:00:00+00:00</published>
          <media:group>
           <media:title>Test Video</media:title>
           <media:description>A description mentioning secondVidId</media:description>
           <media:thumbnail url="https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" width="480" height="360"/>
          </media:group>
         </entry>
         <entry>
          <id>yt:video:secondVidId</id>
          <yt:videoId>secondVidId</yt:videoId>
          <title>Second Video Without Description</title>
          <link rel="alternate" href="https://www.youtube.com/watch?v=secondVidId"/>
         </entry>
        </feed>"#;

        let feed = parse_youtube_feed_batch(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Test Channel"));
        assert_eq!(feed.items.len(), 2);
        assert_eq!(
            feed.items[0].url.as_ref().map(Url::as_str),
            Some("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(feed.items[0].title, "Test Video");
        assert_eq!(feed.items[0].description, "A description mentioning secondVidId");
        assert_eq!(
            feed.items[0].published_at.map(crate::UtcDateTime::to_rfc3339),
            Some("2026-10-14T08:00:00+00:00".to_string())
        );
        assert_eq!(
            feed.items[1].url.as_ref().map(Url::as_str),
            Some("https://www.youtube.com/watch?v=secondVidId")
        );
        assert_eq!(feed.items[1].description, "");
        assert_eq!(feed.items[1].published_at, None);
    }

    #[test]
    fn test_extract_media_descriptions_tolerates_unknown_html_entities() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <yt:channelId>UCX6OQ3DkcsbYNE6H8uQQuVA</yt:channelId>
         <entry>
          <yt:videoId>vidWithEnt1</yt:videoId>
          <yt:channelId>UCX6OQ3DkcsbYNE6H8uQQuVA</yt:channelId>
          <media:description>Hello&nbsp;world &mdash; Rust &amp; &notarealentity; Friends</media:description>
         </entry>
         <entry>
          <yt:videoId>vidAfterEnt</yt:videoId>
          <media:description>Second entry still parsed</media:description>
         </entry>
        </feed>"#;

        let descriptions = extract_all_media_descriptions(xml);
        assert_eq!(
            descriptions.get("vidWithEnt1").map(String::as_str),
            Some("Hello\u{00A0}world \u{2014} Rust & &notarealentity; Friends")
        );
        assert_eq!(
            descriptions.get("vidAfterEnt").map(String::as_str),
            Some("Second entry still parsed")
        );
    }

    #[test]
    fn test_parse_youtube_atom_detects_shorts_canonicalizes_url_and_prefers_entry_author() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <title>3Blue1Brown</title>
         <entry>
          <id>yt:video:shortVid123</id>
          <yt:videoId>shortVid123</yt:videoId>
          <title>Quick Math Short</title>
          <link rel="alternate" href="https://www.youtube.com/shorts/shortVid123"/>
          <author><name>Grant Sanderson</name></author>
          <media:group>
           <media:description>Short description</media:description>
           <media:thumbnail url="https://i2.ytimg.com/vi/shortVid123/hqdefault.jpg" width="480" height="360"/>
          </media:group>
         </entry>
         <entry>
          <id>yt:video:longVid4567</id>
          <yt:videoId>longVid4567</yt:videoId>
          <title>Full Lecture</title>
          <link rel="alternate" href="https://www.youtube.com/watch?v=longVid4567"/>
          <media:group>
           <media:description>Long description</media:description>
          </media:group>
         </entry>
        </feed>"#;

        let feed = parse_youtube_feed_batch(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("3Blue1Brown"));
        assert_eq!(feed.items.len(), 2);

        let short = &feed.items[0];
        assert!(short.is_short);
        assert_eq!(
            short.url.as_ref().map(Url::as_str),
            Some("https://www.youtube.com/watch?v=shortVid123")
        );
        assert_eq!(short.authors, vec!["Grant Sanderson"]);
        assert_eq!(
            short.thumbnail_url.as_deref(),
            Some("https://i2.ytimg.com/vi/shortVid123/hqdefault.jpg")
        );

        let long = &feed.items[1];
        assert!(!long.is_short);
        assert_eq!(
            long.url.as_ref().map(Url::as_str),
            Some("https://www.youtube.com/watch?v=longVid4567")
        );
        assert_eq!(long.authors, Vec::<String>::new());
        assert_eq!(
            long.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/longVid4567/hqdefault.jpg")
        );
    }

    #[test]
    fn test_parse_youtube_atom_handles_empty_media_description_and_rejects_html() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <title>Armin Ronacher</title>
         <entry>
          <id>yt:video:R_JSATvB4GQ</id>
          <yt:videoId>R_JSATvB4GQ</yt:videoId>
          <title>Armin Ronacher Live Stream</title>
          <link rel="alternate" href="https://www.youtube.com/watch?v=R_JSATvB4GQ"/>
          <author><name>Armin Ronacher</name></author>
          <published>2026-10-20T20:37:13+00:00</published>
          <media:group>
           <media:title>Armin Ronacher Live Stream</media:title>
           <media:thumbnail url="https://i3.ytimg.com/vi/R_JSATvB4GQ/hqdefault.jpg" width="480" height="360"/>
           <media:description></media:description>
          </media:group>
         </entry>
        </feed>"#;

        let feed = parse_youtube_feed_batch(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Armin Ronacher"));
        assert_eq!(feed.items.len(), 1);
        assert_eq!(
            feed.items[0].url.as_ref().map(Url::as_str),
            Some("https://www.youtube.com/watch?v=R_JSATvB4GQ")
        );
        assert_eq!(feed.items[0].description, "");
        assert_eq!(
            feed.items[0].thumbnail_url.as_deref(),
            Some("https://i3.ytimg.com/vi/R_JSATvB4GQ/hqdefault.jpg")
        );

        assert!(
            parse_youtube_feed_batch("<!DOCTYPE html><html><body>Error</body></html>").is_err()
        );
        assert!(
            parse_youtube_feed_batch(
                "<rss version=\"2.0\"><channel><title>RSS</title></channel></rss>"
            )
            .is_err()
        );

        // Empty <summary></summary> must not shadow non-empty <content>.
        let empty_summary_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
         <title>Fallback Channel</title>
         <entry>
          <yt:videoId>dQw4w9WgXcQ</yt:videoId>
          <title>Fallback Video</title>
          <summary></summary>
          <content>Fallback content body</content>
         </entry>
        </feed>"#;
        let fallback_feed = parse_youtube_feed_batch(empty_summary_xml).unwrap();
        assert_eq!(fallback_feed.items[0].description, "Fallback content body");
    }
}
