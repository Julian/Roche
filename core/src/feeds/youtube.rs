use std::collections::HashMap;

use anyhow::Result;
use chrono::{DateTime, Utc};
use quick_xml::{Reader, events::Event};
use url::Url;

use super::{MAX_PARSED_FEED_ENTRIES, extract_entry_timestamp};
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
struct FallbackMediaEntry {
    description: Option<String>,
    thumbnail_url: Option<String>,
}

fn is_youtube_shorts_href(href: &str) -> bool {
    href.to_ascii_lowercase().contains("/shorts/")
}

pub struct YouTubeParser;

impl YouTubeParser {
    pub fn parse(content: &str) -> Result<YouTubeFeed> {
        let mut feed = feed_rs::parser::parse(content.as_bytes())?;
        feed.entries.truncate(MAX_PARSED_FEED_ENTRIES);

        let channel_title = feed.title.map_or_default(|t| t.content);
        let channel_author_fallback = {
            let trimmed = channel_title.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_owned())
        };
        let fallback_media = Self::extract_all_media_fallbacks(content);

        let items = feed
            .entries
            .into_iter()
            .filter_map(|entry| {
                let published_at = extract_entry_timestamp(&entry);
                let video_id =
                    entry.id.strip_prefix("yt:video:").unwrap_or(&entry.id).trim().to_string();
                if !media_urls::is_valid_youtube_video_id(&video_id) {
                    return None;
                }

                let is_short = entry.links.iter().any(|l| {
                    l.rel.as_deref().is_none_or(|r| r.eq_ignore_ascii_case("alternate"))
                        && is_youtube_shorts_href(&l.href)
                });

                // Always canonicalize to https://www.youtube.com/watch?v={id} (even for Shorts)
                // so deterministic item UUIDs match Android across peer sync.
                let watch_url =
                    parse_public_url(&format!("https://www.youtube.com/watch?v={video_id}"))
                        .ok()?;
                let title = entry.title.map_or_default(|t| t.content);

                let author = entry
                    .authors
                    .iter()
                    .find_map(|a| {
                        let name = a.name.as_deref()?.trim();
                        (!name.is_empty()).then(|| name.to_owned())
                    })
                    .or_else(|| channel_author_fallback.clone());

                let mut description = entry
                    .media
                    .first()
                    .and_then(|m| m.description.as_ref().map(|d| d.content.clone()))
                    .or_else(|| entry.summary.map(|s| s.content))
                    .unwrap_or_default();

                let fallback = fallback_media.get(&video_id);
                if description.is_empty()
                    && let Some(desc) = fallback.and_then(|f| f.description.as_deref())
                {
                    desc.clone_into(&mut description);
                }

                let thumbnail_url = entry
                    .media
                    .iter()
                    .flat_map(|m| m.thumbnails.iter())
                    .find_map(|t| {
                        resolve_and_validate_thumbnail_url(&t.image.uri, Some(&watch_url))
                    })
                    .or_else(|| {
                        fallback.and_then(|f| f.thumbnail_url.as_deref()).and_then(|raw| {
                            resolve_and_validate_thumbnail_url(raw, Some(&watch_url))
                        })
                    })
                    .or_else(|| media_urls::youtube_thumbnail_url(&watch_url));

                Some(YouTubeVideo {
                    watch_url,
                    title,
                    author,
                    description,
                    thumbnail_url,
                    published_at,
                    is_short,
                })
            })
            .collect();

        Ok(YouTubeFeed { channel_title, items })
    }

    #[cfg(test)]
    fn extract_all_media_descriptions(xml: &str) -> HashMap<String, String> {
        Self::extract_all_media_fallbacks(xml)
            .into_iter()
            .filter_map(|(vid, entry)| entry.description.map(|d| (vid, d)))
            .collect()
    }

    fn extract_all_media_fallbacks(xml: &str) -> HashMap<String, FallbackMediaEntry> {
        let mut reader = Reader::from_str(xml);
        let mut map = HashMap::new();
        let mut current_video_id = None;
        let mut current_desc = None;
        let mut current_thumb = None;
        let mut seen_entries = 0usize;

        loop {
            if seen_entries >= MAX_PARSED_FEED_ENTRIES {
                break;
            }
            match reader.read_event() {
                Ok(Event::Start(tag)) => match tag.name().as_ref() {
                    "entry" => {
                        current_video_id = None;
                        current_desc = None;
                        current_thumb = None;
                    }
                    "yt:videoId" => {
                        if let Some(vid) =
                            xml_util::read_element_text(&mut reader, tag.name().as_ref())
                        {
                            current_video_id = Some(vid.trim().to_owned());
                        }
                    }
                    "id" if current_video_id.is_none() => {
                        if let Some(raw_id) =
                            xml_util::read_element_text(&mut reader, tag.name().as_ref())
                            && let Some(vid) = raw_id.trim().strip_prefix("yt:video:")
                        {
                            current_video_id = Some(vid.trim().to_string());
                        }
                    }
                    "media:description" => {
                        if let Some(desc) =
                            xml_util::read_element_text(&mut reader, tag.name().as_ref())
                        {
                            current_desc = Some(desc.trim().to_owned());
                        }
                    }
                    "media:thumbnail" if current_thumb.is_none() => {
                        if let Some(url) = xml_util::find_attr_ignore_ascii_case(&tag, "url") {
                            let trimmed = url.trim();
                            if !trimmed.is_empty() {
                                current_thumb = Some(trimmed.to_owned());
                            }
                        }
                    }
                    _ => {}
                },
                Ok(Event::Empty(tag)) => {
                    if tag.name().as_ref() == "media:thumbnail"
                        && current_thumb.is_none()
                        && let Some(url) = xml_util::find_attr_ignore_ascii_case(&tag, "url")
                    {
                        let trimmed = url.trim();
                        if !trimmed.is_empty() {
                            current_thumb = Some(trimmed.to_owned());
                        }
                    }
                }
                Ok(Event::End(tag)) if tag.name().as_ref() == "entry" => {
                    seen_entries += 1;
                    if let Some(vid) = current_video_id.take()
                        && media_urls::is_valid_youtube_video_id(&vid)
                        && (current_desc.is_some() || current_thumb.is_some())
                    {
                        map.insert(
                            vid,
                            FallbackMediaEntry {
                                description: current_desc.take(),
                                thumbnail_url: current_thumb.take(),
                            },
                        );
                    } else {
                        current_desc = None;
                        current_thumb = None;
                    }
                }
                Ok(Event::Eof) | Err(_) => break,
                _ => {}
            }
        }
        map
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
}
