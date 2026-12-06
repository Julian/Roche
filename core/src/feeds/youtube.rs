use anyhow::Result;
use chrono::{DateTime, SubsecRound, Utc};
use quick_xml::{
    Reader,
    events::{BytesStart, Event},
};
use url::Url;

use super::MAX_PARSED_FEED_ENTRIES;
use crate::{
    media_urls,
    url_guard::{parse_public_url, resolve_and_validate_thumbnail_url},
    xml_util,
};

#[derive(Debug, Clone)]
pub struct YouTubeFeed {
    pub channel_title: String,
    pub items: Vec<YouTubeVideo>,
}

#[derive(Debug, Clone)]
pub struct YouTubeVideo {
    pub watch_url: Url,
    pub title: String,
    pub author: Option<String>,
    pub description: String,
    pub thumbnail_url: Option<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub is_short: bool,
}

#[derive(Default)]
struct RawYouTubeEntry {
    video_id: Option<String>,
    title: Option<String>,
    media_title: Option<String>,
    author: Option<String>,
    description: Option<String>,
    summary: Option<String>,
    thumbnail_url: Option<String>,
    published_at: Option<DateTime<Utc>>,
    updated_at: Option<DateTime<Utc>>,
    is_short: bool,
}

fn is_youtube_shorts_href(href: &str) -> bool {
    href.to_ascii_lowercase().contains("/shorts/")
}

fn parse_atom_timestamp(raw: &str) -> Option<DateTime<Utc>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    DateTime::parse_from_rfc3339(trimmed)
        .or_else(|_| DateTime::parse_from_rfc2822(trimmed))
        .ok()
        .map(|dt| dt.with_timezone(&Utc).trunc_subsecs(0))
}

fn apply_entry_link_attrs(entry: &mut RawYouTubeEntry, tag: &BytesStart<'_>) {
    let rel = xml_util::find_attr_ignore_ascii_case(tag, "rel");
    let is_alternate = rel.as_deref().is_none_or(|r| r.trim().eq_ignore_ascii_case("alternate"));
    if is_alternate
        && let Some(href) = xml_util::find_non_empty_attr(tag, "href")
        && is_youtube_shorts_href(&href)
    {
        entry.is_short = true;
    }
}

fn apply_thumbnail_attr(entry: &mut RawYouTubeEntry, tag: &BytesStart<'_>) {
    if entry.thumbnail_url.is_none()
        && let Some(url) = xml_util::find_non_empty_attr(tag, "url")
    {
        entry.thumbnail_url = Some(url);
    }
}

fn finalize_raw_entry(
    raw: RawYouTubeEntry,
    channel_author_fallback: Option<&str>,
) -> Option<YouTubeVideo> {
    let video_id = raw.video_id?.trim().to_owned();
    if !media_urls::is_valid_youtube_video_id(&video_id) {
        return None;
    }

    // Always canonicalize to https://www.youtube.com/watch?v={id} (even for Shorts)
    // so deterministic item UUIDs match Android across peer sync.
    let watch_url =
        parse_public_url(&format!("https://www.youtube.com/watch?v={video_id}")).ok()?;
    let title = raw.title.or(raw.media_title).unwrap_or_default();
    let author = raw
        .author
        .map(|a| a.trim().to_owned())
        .filter(|a| !a.is_empty())
        .or_else(|| channel_author_fallback.map(ToOwned::to_owned));
    let description = raw.description.filter(|d| !d.is_empty()).or(raw.summary).unwrap_or_default();
    let thumbnail_url = raw
        .thumbnail_url
        .as_deref()
        .and_then(|raw_thumb| resolve_and_validate_thumbnail_url(raw_thumb, Some(&watch_url)))
        .or_else(|| media_urls::youtube_thumbnail_url(&watch_url));
    let published_at = raw.published_at.or(raw.updated_at);

    Some(YouTubeVideo {
        watch_url,
        title,
        author,
        description,
        thumbnail_url,
        published_at,
        is_short: raw.is_short,
    })
}

fn read_trimmed_text(reader: &mut Reader<&[u8]>, tag_name: &str) -> Option<String> {
    xml_util::read_element_text(reader, tag_name).map(|s| s.trim().to_owned())
}

fn handle_entry_start_tag(
    reader: &mut Reader<&[u8]>,
    tag: &BytesStart<'_>,
    entry: &mut RawYouTubeEntry,
    in_author: &mut bool,
) {
    let name = tag.name();
    let tag_name = name.as_ref();
    match tag_name {
        "author" => *in_author = true,
        "name" if *in_author => {
            if entry.author.is_none()
                && let Some(text) = read_trimmed_text(reader, tag_name)
                && !text.is_empty()
            {
                entry.author = Some(text);
            }
        }
        "yt:videoId" => {
            if let Some(vid) = read_trimmed_text(reader, tag_name)
                && !vid.is_empty()
            {
                entry.video_id = Some(vid);
            }
        }
        "id" if entry.video_id.is_none() => {
            if let Some(raw_id) = read_trimmed_text(reader, tag_name)
                && let Some(vid) = raw_id.strip_prefix("yt:video:")
            {
                let trimmed = vid.trim();
                if !trimmed.is_empty() {
                    entry.video_id = Some(trimmed.to_owned());
                }
            }
        }
        "title" if !*in_author => {
            if let Some(text) = read_trimmed_text(reader, tag_name) {
                entry.title = Some(text);
            }
        }
        "media:title" => {
            if let Some(text) = read_trimmed_text(reader, tag_name)
                && !text.is_empty()
            {
                entry.media_title = Some(text);
            }
        }
        "media:description" => {
            if let Some(text) = read_trimmed_text(reader, tag_name) {
                entry.description = Some(text);
            }
        }
        "summary" => {
            if let Some(text) = read_trimmed_text(reader, tag_name) {
                entry.summary = Some(text);
            }
        }
        "published" => {
            if let Some(text) = read_trimmed_text(reader, tag_name) {
                entry.published_at = parse_atom_timestamp(&text);
            }
        }
        "updated" => {
            if let Some(text) = read_trimmed_text(reader, tag_name) {
                entry.updated_at = parse_atom_timestamp(&text);
            }
        }
        "link" => apply_entry_link_attrs(entry, tag),
        "media:thumbnail" => apply_thumbnail_attr(entry, tag),
        _ => {}
    }
}

pub struct YouTubeParser;

impl YouTubeParser {
    /// Parses a `YouTube` Atom feed directly via `quick_xml`, avoiding `feed-rs`'s panic/error on
    /// empty `<media:description></media:description>` elements and tolerating unknown HTML
    /// entities inside descriptions.
    pub fn parse(content: &str) -> Result<YouTubeFeed> {
        let mut reader = Reader::from_str(content);
        let mut saw_feed_root = false;
        let mut in_entry = false;
        let mut in_author = false;
        let mut channel_title = String::new();
        let mut raw_entries: Vec<RawYouTubeEntry> = Vec::new();
        let mut current: Option<RawYouTubeEntry> = None;

        loop {
            match reader.read_event() {
                Ok(Event::Start(tag)) => {
                    let name = tag.name();
                    let tag_name = name.as_ref();
                    if !saw_feed_root {
                        if tag_name == "feed" || tag_name.ends_with(":feed") {
                            saw_feed_root = true;
                        }
                        continue;
                    }
                    if in_entry {
                        if let Some(entry) = current.as_mut() {
                            handle_entry_start_tag(&mut reader, &tag, entry, &mut in_author);
                        }
                    } else {
                        match tag_name {
                            "entry" if raw_entries.len() < MAX_PARSED_FEED_ENTRIES => {
                                in_entry = true;
                                in_author = false;
                                current = Some(RawYouTubeEntry::default());
                            }
                            "author" => in_author = true,
                            "title" if !in_author && channel_title.is_empty() => {
                                if let Some(text) = read_trimmed_text(&mut reader, tag_name) {
                                    channel_title = text;
                                }
                            }
                            _ => {}
                        }
                    }
                }
                Ok(Event::Empty(tag)) => {
                    let name = tag.name();
                    let tag_name = name.as_ref();
                    if !saw_feed_root {
                        if tag_name == "feed" || tag_name.ends_with(":feed") {
                            saw_feed_root = true;
                        }
                        continue;
                    }
                    if in_entry && let Some(entry) = current.as_mut() {
                        match tag_name {
                            "link" => apply_entry_link_attrs(entry, &tag),
                            "media:thumbnail" => apply_thumbnail_attr(entry, &tag),
                            _ => {}
                        }
                    }
                }
                Ok(Event::End(tag)) => match tag.name().as_ref() {
                    "author" => in_author = false,
                    "entry" if in_entry => {
                        in_entry = false;
                        in_author = false;
                        if let Some(entry) = current.take() {
                            raw_entries.push(entry);
                        }
                    }
                    _ => {}
                },
                Ok(Event::Eof) => break,
                Err(err) => {
                    if !saw_feed_root {
                        anyhow::bail!("Unable to parse YouTube Atom feed: {err}");
                    }
                    break;
                }
                _ => {}
            }
        }

        if !saw_feed_root {
            anyhow::bail!("Unable to parse YouTube Atom feed: missing <feed> element");
        }

        let channel_author_fallback = {
            let trimmed = channel_title.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_owned())
        };

        let items = raw_entries
            .into_iter()
            .filter_map(|entry| finalize_raw_entry(entry, channel_author_fallback.as_deref()))
            .collect();

        Ok(YouTubeFeed { channel_title, items })
    }

    #[cfg(test)]
    fn extract_all_media_descriptions(xml: &str) -> std::collections::HashMap<String, String> {
        Self::parse(xml).map_or_default(|feed| {
            feed.items
                .into_iter()
                .filter_map(|item| {
                    let vid = media_urls::extract_youtube_video_id(&item.watch_url)?;
                    (!item.description.is_empty()).then_some((vid, item.description))
                })
                .collect()
        })
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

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

        let feed = YouTubeParser::parse(xml).unwrap();
        assert_eq!(feed.channel_title, "Test Channel");
        assert_eq!(feed.items.len(), 2);
        assert_eq!(feed.items[0].watch_url.as_str(), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assert_eq!(feed.items[0].title, "Test Video");
        assert_eq!(feed.items[0].description, "A description mentioning secondVidId");
        assert_eq!(
            feed.items[0].published_at.map(|dt| dt.to_rfc3339()),
            Some("2026-10-14T08:00:00+00:00".to_string())
        );
        assert_eq!(feed.items[1].watch_url.as_str(), "https://www.youtube.com/watch?v=secondVidId");
        assert_eq!(feed.items[1].description, "");
        assert_eq!(feed.items[1].published_at, None);
    }

    #[test]
    fn test_extract_media_descriptions_tolerates_unknown_html_entities() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
         <entry>
          <yt:videoId>vidWithEnt1</yt:videoId>
          <media:description>Hello&nbsp;world &mdash; Rust &amp; Friends</media:description>
         </entry>
         <entry>
          <yt:videoId>vidAfterEnt</yt:videoId>
          <media:description>Second entry still parsed</media:description>
         </entry>
        </feed>"#;

        let descriptions = YouTubeParser::extract_all_media_descriptions(xml);
        assert_eq!(
            descriptions.get("vidWithEnt1").map(String::as_str),
            Some("Hello&nbsp;world &mdash; Rust & Friends")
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

        let feed = YouTubeParser::parse(xml).unwrap();
        assert_eq!(feed.items.len(), 2);

        let short = &feed.items[0];
        assert!(short.is_short);
        assert_eq!(short.watch_url.as_str(), "https://www.youtube.com/watch?v=shortVid123");
        assert_eq!(short.author.as_deref(), Some("Grant Sanderson"));
        assert_eq!(
            short.thumbnail_url.as_deref(),
            Some("https://i2.ytimg.com/vi/shortVid123/hqdefault.jpg")
        );

        let long = &feed.items[1];
        assert!(!long.is_short);
        assert_eq!(long.watch_url.as_str(), "https://www.youtube.com/watch?v=longVid4567");
        assert_eq!(long.author.as_deref(), Some("3Blue1Brown"));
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

        let feed = YouTubeParser::parse(xml).unwrap();
        assert_eq!(feed.channel_title, "Armin Ronacher");
        assert_eq!(feed.items.len(), 1);
        assert_eq!(feed.items[0].watch_url.as_str(), "https://www.youtube.com/watch?v=R_JSATvB4GQ");
        assert_eq!(feed.items[0].description, "");
        assert_eq!(
            feed.items[0].thumbnail_url.as_deref(),
            Some("https://i3.ytimg.com/vi/R_JSATvB4GQ/hqdefault.jpg")
        );

        assert!(YouTubeParser::parse("<!DOCTYPE html><html><body>Error</body></html>").is_err());
    }
}
