use anyhow::Result;
use chrono::{DateTime, Utc};
use url::Url;

use super::{
    MAX_PARSED_FEED_ENTRIES, extract_entry_timestamp,
    podcast::{PodcastChapter, PodcastEpisodeMeta, normalize_podcast_chapters},
    rss_supplemental::{
        SupplementalEnclosure, SupplementalEntryMeta, SupplementalIndex,
        extract_supplemental_xml_metadata, normalize_entry_id, resolve_supp_link,
    },
    select_entry_link,
};
use crate::{
    media_urls::{is_direct_audio_url, is_direct_video_url},
    url_guard::{
        is_non_thumbnail_url, parse_public_url, resolve_and_validate_thumbnail_url,
        validate_public_url,
    },
};

#[derive(Debug, Clone)]
pub struct RssFeed {
    pub title: String,
    pub description: String,
    pub language: String,
}

#[derive(Debug, Clone)]
pub struct RssItem {
    pub guid: Option<String>,
    pub title: String,
    pub link: Option<Url>,
    pub description: String,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<Url>,
    pub video_url: Option<Url>,
    pub enclosure_mime_type: Option<String>,
    pub enclosure_file_size: Option<i64>,
    pub duration: Option<i64>,
    pub chapters: Vec<PodcastChapter>,
    pub podcastindex_chapter_url: Option<String>,
    pub podcastindex_transcript_url: Option<String>,
    pub podcastindex_transcript_type: Option<String>,
    pub authors: Vec<String>,
    pub pub_date: Option<DateTime<Utc>>,
}

impl RssItem {
    #[must_use]
    pub fn podcast_episode_meta(&self) -> PodcastEpisodeMeta {
        PodcastEpisodeMeta {
            chapters: self.chapters.clone(),
            podcastindex_chapter_url: self.podcastindex_chapter_url.clone(),
            podcastindex_transcript_url: self.podcastindex_transcript_url.clone(),
            podcastindex_transcript_type: self.podcastindex_transcript_type.clone(),
            enclosure_mime_type: self.enclosure_mime_type.clone(),
            enclosure_file_size: self.enclosure_file_size,
            video_url: self.video_url.as_ref().map(|u| u.as_str().to_owned()),
        }
    }
}

#[derive(Debug, Clone)]
struct ExtractedEnclosure {
    url: Url,
    mime_type: Option<String>,
    file_size: Option<i64>,
    duration: Option<i64>,
}

fn merge_enclosure(
    primary: Option<ExtractedEnclosure>,
    supp: Option<&SupplementalEnclosure>,
) -> Option<ExtractedEnclosure> {
    match (primary, supp) {
        (Some(mut enc), Some(s)) => {
            if enc.mime_type.is_none() {
                enc.mime_type.clone_from(&s.mime_type);
            }
            if enc.file_size.is_none() {
                enc.file_size = s.file_size;
            }
            Some(enc)
        }
        (Some(enc), None) => Some(enc),
        (None, Some(s)) => Some(ExtractedEnclosure {
            url: s.url.clone(),
            mime_type: s.mime_type.clone(),
            file_size: s.file_size,
            duration: None,
        }),
        (None, None) => None,
    }
}

pub struct RssParser;

impl RssParser {
    pub fn parse(content: &str) -> Result<(RssFeed, Vec<RssItem>)> {
        let mut feed = feed_rs::parser::parse(content.as_bytes())?;
        feed.entries.truncate(MAX_PARSED_FEED_ENTRIES);
        let feed_base_url = select_entry_link(&feed.links);
        let mut supplemental = extract_supplemental_xml_metadata(content, feed_base_url.as_ref());
        for supp_entry in &mut supplemental.entries {
            supp_entry.entry_link = supp_entry
                .entry_link
                .as_deref()
                .and_then(|raw| resolve_supp_link(raw, feed_base_url.as_ref()));
        }

        let feed_fallback_thumb = feed
            .logo
            .as_ref()
            .and_then(|img| resolve_and_validate_thumbnail_url(&img.uri, feed_base_url.as_ref()))
            .or_else(|| {
                feed.icon.as_ref().and_then(|img| {
                    resolve_and_validate_thumbnail_url(&img.uri, feed_base_url.as_ref())
                })
            })
            .or_else(|| {
                supplemental
                    .feed_image_url
                    .as_deref()
                    .and_then(|raw| resolve_and_validate_thumbnail_url(raw, feed_base_url.as_ref()))
            });

        let parsed_feed = RssFeed {
            title: feed.title.map_or_default(|t| t.content),
            description: feed.description.map_or_default(|d| d.content),
            language: feed.language.unwrap_or_default(),
        };

        let mut supp_index = SupplementalIndex::new(&supplemental.entries);
        let items = feed
            .entries
            .into_iter()
            .enumerate()
            .map(|(idx, entry)| {
                let norm_entry_id = normalize_entry_id(&entry.id);
                let primary_link = select_entry_link(&entry.links);
                let norm_entry_link = primary_link.as_ref().map(Url::as_str);
                let supp = supp_index.match_entry(idx, norm_entry_id.as_deref(), norm_entry_link);
                Self::build_rss_item(
                    entry,
                    primary_link,
                    supp,
                    feed_base_url.as_ref(),
                    feed_fallback_thumb.as_deref(),
                    supplemental.feed_author.as_deref(),
                )
            })
            .collect();

        Ok((parsed_feed, items))
    }

    fn build_rss_item(
        entry: feed_rs::model::Entry,
        primary_link: Option<Url>,
        supp: Option<&SupplementalEntryMeta>,
        feed_base_url: Option<&Url>,
        feed_fallback_thumb: Option<&str>,
        feed_author: Option<&str>,
    ) -> RssItem {
        let pub_date = extract_entry_timestamp(&entry);
        let (media_audio, media_video) = Self::extract_entry_media(&entry);
        let resolved_audio =
            merge_enclosure(media_audio, supp.and_then(|s| s.audio_enclosure.as_ref()));
        let resolved_video =
            merge_enclosure(media_video, supp.and_then(|s| s.video_enclosure.as_ref()));
        let primary_enclosure = resolved_audio.as_ref().or(resolved_video.as_ref());
        let enclosure_mime_type = primary_enclosure.and_then(|e| e.mime_type.clone());
        let enclosure_file_size = primary_enclosure.and_then(|e| e.file_size);
        let duration = primary_enclosure
            .and_then(|e| e.duration)
            .or_else(|| resolved_video.as_ref().and_then(|e| e.duration))
            .or_else(|| supp.and_then(|s| s.duration_secs));
        let audio_url = resolved_audio.map(|e| e.url);
        let video_url = resolved_video.map(|e| e.url);
        let has_media_enclosure = audio_url.is_some() || video_url.is_some();
        let link = primary_link
            .or_else(|| parse_public_url(&entry.id).ok())
            .or_else(|| audio_url.clone())
            .or_else(|| video_url.clone());
        let base_for_thumb = link.as_ref().or(feed_base_url);
        let thumbnail_url = Self::extract_entry_thumbnail_url(&entry, base_for_thumb)
            .or_else(|| {
                supp.and_then(|s| s.itunes_image_url.as_deref())
                    .and_then(|raw| resolve_and_validate_thumbnail_url(raw, base_for_thumb))
            })
            .or_else(|| {
                has_media_enclosure.then(|| feed_fallback_thumb.map(str::to_owned)).flatten()
            });
        let title = entry.title.map_or_default(|t| t.content);
        let body = entry.content.and_then(|c| c.body);
        let summary = entry.summary.map(|s| s.content);
        let description = summary.clone().or_else(|| body.clone()).unwrap_or_default();
        let content_html = body.or(summary);
        let guid = supp.and_then(|s| s.entry_id.clone());
        let chapters = supp.map_or_default(|s| normalize_podcast_chapters(s.chapters.clone()));
        let podcastindex_chapter_url = supp.and_then(|s| s.podcastindex_chapter_url.clone());
        let podcastindex_transcript_url = supp.and_then(|s| s.podcastindex_transcript_url.clone());
        let podcastindex_transcript_type =
            supp.and_then(|s| s.podcastindex_transcript_type.clone());
        let authors =
            Self::extract_entry_authors(entry.authors, supp, has_media_enclosure, feed_author);

        RssItem {
            guid,
            title,
            link,
            description,
            content_html,
            thumbnail_url,
            audio_url,
            video_url,
            enclosure_mime_type,
            enclosure_file_size,
            duration,
            chapters,
            podcastindex_chapter_url,
            podcastindex_transcript_url,
            podcastindex_transcript_type,
            authors,
            pub_date,
        }
    }

    fn extract_entry_authors(
        entry_authors: Vec<feed_rs::model::Person>,
        supp: Option<&SupplementalEntryMeta>,
        has_audio: bool,
        feed_author: Option<&str>,
    ) -> Vec<String> {
        let mut authors: Vec<String> = entry_authors
            .into_iter()
            .filter_map(|a| {
                let trimmed = a.name.as_deref()?.trim();
                (!trimmed.is_empty()).then(|| trimmed.to_owned())
            })
            .collect();
        if authors.is_empty()
            && let Some(fallback) = supp
                .and_then(|s| s.itunes_author.as_deref())
                .or_else(|| has_audio.then_some(feed_author).flatten())
                .map(str::trim)
                .filter(|s| !s.is_empty())
        {
            authors.push(fallback.to_owned());
        }
        authors
    }

    fn extract_entry_media(
        entry: &feed_rs::model::Entry,
    ) -> (Option<ExtractedEnclosure>, Option<ExtractedEnclosure>) {
        let mut found_audio: Option<ExtractedEnclosure> = None;
        let mut found_video: Option<ExtractedEnclosure> = None;

        for media in &entry.media {
            let media_level_secs = media
                .duration
                .map(|dur| i64::try_from(dur.as_secs()).unwrap_or(0))
                .filter(|&s| s > 0);
            for content in &media.content {
                let Some(ref url) = content.url else {
                    continue;
                };
                if validate_public_url(url).is_err() {
                    continue;
                }
                let mime_str = content
                    .content_type
                    .as_ref()
                    .map(|m| m.to_string().to_ascii_lowercase())
                    .filter(|m| !m.is_empty() && m.len() <= 128);
                let is_audio_mime = content
                    .content_type
                    .as_ref()
                    .is_some_and(|mime| mime.ty().as_str().eq_ignore_ascii_case("audio"));
                let is_video_mime = content
                    .content_type
                    .as_ref()
                    .is_some_and(|mime| mime.ty().as_str().eq_ignore_ascii_case("video"));
                let file_size = content.size.and_then(|s| i64::try_from(s).ok()).filter(|&n| n > 0);
                let duration = content
                    .duration
                    .map(|dur| i64::try_from(dur.as_secs()).unwrap_or(0))
                    .filter(|&s| s > 0)
                    .or(media_level_secs);
                if found_audio.is_none() && (is_audio_mime || is_direct_audio_url(url)) {
                    found_audio = Some(ExtractedEnclosure {
                        url: url.clone(),
                        mime_type: mime_str,
                        file_size,
                        duration,
                    });
                } else if found_video.is_none() && (is_video_mime || is_direct_video_url(url)) {
                    found_video = Some(ExtractedEnclosure {
                        url: url.clone(),
                        mime_type: mime_str,
                        file_size,
                        duration,
                    });
                }
            }
        }

        if found_audio.is_none() || found_video.is_none() {
            for link in &entry.links {
                let is_enclosure =
                    link.rel.as_deref().is_some_and(|r| r.eq_ignore_ascii_case("enclosure"));
                if !is_enclosure {
                    continue;
                }
                let Ok(parsed) = parse_public_url(&link.href) else {
                    continue;
                };
                let mime_str = link
                    .media_type
                    .as_deref()
                    .map(|mt| mt.trim().to_ascii_lowercase())
                    .filter(|m| !m.is_empty() && m.len() <= 128);
                let file_size = link.length.and_then(|s| i64::try_from(s).ok()).filter(|&n| n > 0);
                let is_audio_mime = mime_str.as_deref().is_some_and(|mt| mt.starts_with("audio/"));
                let is_video_mime = mime_str.as_deref().is_some_and(|mt| mt.starts_with("video/"));
                if found_audio.is_none() && (is_audio_mime || is_direct_audio_url(&parsed)) {
                    found_audio = Some(ExtractedEnclosure {
                        url: parsed,
                        mime_type: mime_str,
                        file_size,
                        duration: None,
                    });
                } else if found_video.is_none() && (is_video_mime || is_direct_video_url(&parsed)) {
                    found_video = Some(ExtractedEnclosure {
                        url: parsed,
                        mime_type: mime_str,
                        file_size,
                        duration: None,
                    });
                }
            }
        }

        (found_audio, found_video)
    }

    #[must_use]
    pub(super) fn parse_duration_seconds(raw: &str) -> Option<i64> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        let parts: Vec<&str> = trimmed.split(':').collect();
        let parse_part = |s: &str| -> Option<i64> {
            let clean = s.trim().split('.').next().unwrap_or("");
            clean.parse::<i64>().ok().filter(|&v| v >= 0)
        };
        let total = match parts.as_slice() {
            [secs] => parse_part(secs)?,
            [mins, secs] => parse_part(mins)?.checked_mul(60)?.checked_add(parse_part(secs)?)?,
            [hours, mins, secs] => parse_part(hours)?
                .checked_mul(3600)?
                .checked_add(parse_part(mins)?.checked_mul(60)?)?
                .checked_add(parse_part(secs)?)?,
            _ => return None,
        };
        (total > 0).then_some(total)
    }

    fn extract_entry_thumbnail_url(
        entry: &feed_rs::model::Entry,
        base_url: Option<&Url>,
    ) -> Option<String> {
        for media in &entry.media {
            for thumb in &media.thumbnails {
                if let Some(url) = resolve_and_validate_thumbnail_url(&thumb.image.uri, base_url) {
                    return Some(url);
                }
            }
            for content in &media.content {
                let is_image_mime = content
                    .content_type
                    .as_ref()
                    .is_some_and(|mime| mime.ty().as_str().eq_ignore_ascii_case("image"));
                if let Some(ref url) = content.url {
                    let has_img_ext = Self::has_image_extension(url.path());
                    if (is_image_mime || has_img_ext)
                        && !is_non_thumbnail_url(url)
                        && validate_public_url(url).is_ok()
                    {
                        return Some(url.as_str().to_owned());
                    }
                }
            }
        }
        for link in &entry.links {
            let is_enclosure =
                link.rel.as_deref().is_some_and(|r| r.eq_ignore_ascii_case("enclosure"));
            let is_image_mime = link
                .media_type
                .as_deref()
                .is_some_and(|mt| mt.trim().to_ascii_lowercase().starts_with("image/"));
            if is_enclosure
                && is_image_mime
                && let Some(url) = resolve_and_validate_thumbnail_url(&link.href, base_url)
            {
                return Some(url);
            }
        }
        None
    }

    fn has_image_extension(path: &str) -> bool {
        std::path::Path::new(path).extension().is_some_and(|ext| {
            matches!(
                ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
                "jpg" | "jpeg" | "png" | "webp" | "gif" | "avif"
            )
        })
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_rss2() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8" ?>
        <rss version="2.0">
        <channel>
            <title>Sample Feed</title>
            <description>A test RSS feed</description>
            <link>https://example.com</link>
            <item>
                <title>Article 1</title>
                <link>https://example.com/1</link>
                <description>First article</description>
                <guid>guid-1</guid>
            </item>
        </channel>
        </rss>"#;

        let (feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(feed.title, "Sample Feed");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Article 1");
        assert_eq!(items[0].link.as_ref().map(Url::as_str), Some("https://example.com/1"));
    }

    #[test]
    fn test_parse_atom_prefers_alternate_link() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
            <title>Atom Feed</title>
            <link rel="self" href="https://example.com/atom.xml"/>
            <link rel="alternate" href="https://example.com"/>
            <entry>
                <title>Atom Article</title>
                <id>urn:uuid:1234</id>
                <link rel="edit" href="https://example.com/edit/atom1"/>
                <link rel="alternate" href="https://example.com/atom1"/>
                <summary>Atom summary</summary>
            </entry>
        </feed>"#;

        let (feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(feed.title, "Atom Feed");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Atom Article");
        assert_eq!(items[0].link.as_ref().map(Url::as_str), Some("https://example.com/atom1"));
    }

    #[test]
    fn test_parse_podcast_rss_enclosure_duration_and_itunes_artwork() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Acquired</title>
            <link>https://www.acquired.fm</link>
            <description>Every company has a story.</description>
            <itunes:author>Ben Gilbert &amp; David Rosenthal</itunes:author>
            <itunes:image href="https://cdn.example.com/acquired-cover.jpg"/>
            <item>
                <title>NVIDIA: The GPU Company (Part III)</title>
                <link>https://www.acquired.fm/episodes/nvidia-part-3</link>
                <guid isPermaLink="false">ep-nvidia-3</guid>
                <description><![CDATA[<p>00:00 Intro<br/>18:40 CUDA Ecosystem</p>]]></description>
                <enclosure url="https://cdn.example.com/audio/nvidia-part-3.mp3" length="151200000" type="audio/mpeg"/>
                <itunes:duration>04:12:20</itunes:duration>
            </item>
            <item>
                <title>Linkless Episode With Custom Art</title>
                <guid isPermaLink="false">ep-linkless</guid>
                <description>Episode without link tag</description>
                <enclosure url="https://cdn.example.com/audio/linkless.m4a" length="45000000" type="audio/mp4"/>
                <itunes:duration>48:15</itunes:duration>
                <itunes:image href="https://cdn.example.com/ep-custom-art.png"/>
                <itunes:author>Guest Host</itunes:author>
            </item>
        </channel>
        </rss>"#;

        let (feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(feed.title, "Acquired");
        assert_eq!(items.len(), 2);

        assert_eq!(items[0].title, "NVIDIA: The GPU Company (Part III)");
        assert_eq!(
            items[0].link.as_ref().map(Url::as_str),
            Some("https://www.acquired.fm/episodes/nvidia-part-3")
        );
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/nvidia-part-3.mp3")
        );
        assert_eq!(items[0].duration, Some(4 * 3600 + 12 * 60 + 20));
        assert_eq!(
            items[0].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/acquired-cover.jpg")
        );
        assert_eq!(items[0].authors, vec!["Ben Gilbert & David Rosenthal"]);

        assert_eq!(
            items[1].link.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/linkless.m4a")
        );
        assert_eq!(
            items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/linkless.m4a")
        );
        assert_eq!(items[1].duration, Some(48 * 60 + 15));
        assert_eq!(
            items[1].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/ep-custom-art.png")
        );
        assert_eq!(items[1].authors, vec!["Guest Host"]);
    }

    #[test]
    fn test_parse_atom_podcast_ignores_nested_source_entries_and_handles_missing_ids() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom"
              xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <title>Distributed Audio</title>
            <link rel="alternate" href="https://podcast.example.com"/>
            <itunes:author>Network Default</itunes:author>
            <itunes:image href="https://cdn.example.com/default-cover.jpg"/>
            <entry>
                <id>urn:uuid:ep-1</id>
                <title>Episode 1 With Source Block</title>
                <link rel="alternate" href="https://podcast.example.com/episodes/1"/>
                <source>
                    <id>urn:uuid:origin-feed</id>
                    <title>Origin Syndicated Feed</title>
                    <itunes:author>Wrong Source Author</itunes:author>
                    <itunes:image href="https://cdn.example.com/wrong-source-cover.jpg"/>
                    <entry>
                        <id>urn:uuid:nested-source-ep</id>
                        <title>Nested Source Episode</title>
                        <link rel="alternate" href="https://origin.example.com/nested"/>
                        <enclosure url="https://cdn.example.com/wrong-nested.mp3" type="audio/mpeg"/>
                        <itunes:duration>99:59</itunes:duration>
                        <itunes:image href="https://cdn.example.com/wrong-nested.jpg"/>
                        <itunes:author>Wrong Nested Host</itunes:author>
                    </entry>
                </source>
                <enclosure url="https://cdn.example.com/audio/ep-1.mp3" type="audio/mpeg"/>
                <itunes:duration>15:30</itunes:duration>
                <itunes:image href="https://cdn.example.com/art/ep-1.jpg"/>
                <itunes:author>Host One</itunes:author>
            </entry>
            <entry>
                <title>Episode 2 Missing ID Matched By Link</title>
                <link rel="edit" href="https://podcast.example.com/edit/2"/>
                <link rel="alternate" href="https://podcast.example.com/episodes/2"/>
                <enclosure url="https://cdn.example.com/audio/ep-2.mp3" type="audio/mpeg"/>
                <itunes:duration>42:10</itunes:duration>
                <itunes:image href="https://cdn.example.com/art/ep-2.jpg"/>
                <itunes:author>Host Two</itunes:author>
            </entry>
            <entry>
                <title>Episode 3 Missing ID And Link</title>
                <enclosure url="https://cdn.example.com/audio/ep-3.mp3" type="audio/mpeg"/>
                <itunes:duration>08:05</itunes:duration>
                <itunes:image href="https://cdn.example.com/art/ep-3.jpg"/>
                <itunes:author>Host Three</itunes:author>
            </entry>
        </feed>"#;

        let (feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(feed.title, "Distributed Audio");
        assert_eq!(items.len(), 3);

        assert_eq!(items[0].title, "Episode 1 With Source Block");
        assert_eq!(
            items[0].link.as_ref().map(Url::as_str),
            Some("https://podcast.example.com/episodes/1")
        );
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-1.mp3")
        );
        assert_eq!(items[0].duration, Some(15 * 60 + 30));
        assert_eq!(items[0].thumbnail_url.as_deref(), Some("https://cdn.example.com/art/ep-1.jpg"));
        assert_eq!(items[0].authors, vec!["Host One"]);

        assert_eq!(items[1].title, "Episode 2 Missing ID Matched By Link");
        assert_eq!(
            items[1].link.as_ref().map(Url::as_str),
            Some("https://podcast.example.com/episodes/2")
        );
        assert_eq!(
            items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-2.mp3")
        );
        assert_eq!(items[1].duration, Some(42 * 60 + 10));
        assert_eq!(items[1].thumbnail_url.as_deref(), Some("https://cdn.example.com/art/ep-2.jpg"));
        assert_eq!(items[1].authors, vec!["Host Two"]);

        assert_eq!(items[2].title, "Episode 3 Missing ID And Link");
        assert_eq!(
            items[2].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-3.mp3")
        );
        assert_eq!(items[2].duration, Some(8 * 60 + 5));
        assert_eq!(items[2].thumbnail_url.as_deref(), Some("https://cdn.example.com/art/ep-3.jpg"));
        assert_eq!(items[2].authors, vec!["Host Three"]);
    }

    #[test]
    fn test_rss_parser_caps_and_linearly_parses_large_feeds() {
        use std::fmt::Write as _;

        let mut xml = String::from(
            r#"<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Big</title>"#,
        );
        for i in 0..1_250 {
            let _ = write!(
                xml,
                "<item><title>Item {i}</title><guid>g-{i}</guid><link>https://example.com/{i}</link></item>"
            );
        }
        xml.push_str("</channel></rss>");

        let (_feed, items) = RssParser::parse(&xml).unwrap();
        assert_eq!(items.len(), MAX_PARSED_FEED_ENTRIES);
        assert_eq!(items[0].title, "Item 0");
        assert_eq!(items[0].guid.as_deref(), Some("g-0"));
    }

    #[test]
    fn test_parse_podcast_guid_psc_chapters_podcast20_and_video_enclosures() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:psc="http://podlove.org/simple-chapters"
             xmlns:podcast="https://podcastindex.org/namespace/1.0">
        <channel>
            <title>Deep Tech Video Pod</title>
            <link>https://pod.example.com</link>
            <itunes:author>Show Hosts</itunes:author>
            <itunes:image href="https://cdn.example.com/show.jpg"/>
            <item>
                <title>Episode With Chapters And Transcript</title>
                <guid isPermaLink="false">Ep-Guid-CaseSensitive-01</guid>
                <link>https://pod.example.com/ep/1</link>
                <enclosure url="https://cdn.example.com/ep1.mp3" length="98765432" type="audio/mpeg"/>
                <itunes:duration>01:00:00</itunes:duration>
                <psc:chapters version="1.2">
                    <psc:chapter start="00:15:30.500" title="Second Part" href="https://pod.example.com/notes#2" image="https://cdn.example.com/ch2.png"/>
                    <psc:chapter start="00:00:00" title="Intro" href="http://127.0.0.1/blocked" image="http://192.168.1.1/blocked.png"/>
                </psc:chapters>
                <podcast:chapters url="https://cdn.example.com/ep1-chapters.json" type="application/json+chapters"/>
                <podcast:transcript url="https://cdn.example.com/ep1.txt" type="text/plain"/>
                <podcast:transcript url="https://cdn.example.com/ep1.vtt" type="text/vtt"/>
                <podcast:transcript url="http://127.0.0.1/evil.vtt" type="text/vtt"/>
            </item>
            <item>
                <title>Video Episode Without Guid</title>
                <enclosure url="https://cdn.example.com/ep2.mp4" length="250000000" type="video/mp4"/>
                <itunes:duration>32:10</itunes:duration>
            </item>
        </channel>
        </rss>"#;

        let (_feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(items.len(), 2);

        // Item 0: explicit GUID, audio enclosure size/mime, sorted Podlove chapters, Podcasting 2.0 tags
        assert_eq!(items[0].guid.as_deref(), Some("Ep-Guid-CaseSensitive-01"));
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep1.mp3")
        );
        assert!(items[0].video_url.is_none());
        assert_eq!(items[0].enclosure_mime_type.as_deref(), Some("audio/mpeg"));
        assert_eq!(items[0].enclosure_file_size, Some(98_765_432));
        assert_eq!(items[0].chapters.len(), 2);
        assert_eq!(items[0].chapters[0].title, "Intro");
        assert_eq!(items[0].chapters[0].start_ms, 0);
        assert!(items[0].chapters[0].link.is_none(), "SSRF chapter href must be dropped");
        assert!(items[0].chapters[0].image_url.is_none(), "SSRF chapter image must be dropped");
        assert_eq!(items[0].chapters[1].title, "Second Part");
        assert_eq!(items[0].chapters[1].start_ms, 930_500);
        assert_eq!(items[0].chapters[1].link.as_deref(), Some("https://pod.example.com/notes#2"));
        assert_eq!(
            items[0].chapters[1].image_url.as_deref(),
            Some("https://cdn.example.com/ch2.png")
        );
        assert_eq!(
            items[0].podcastindex_chapter_url.as_deref(),
            Some("https://cdn.example.com/ep1-chapters.json")
        );
        assert_eq!(
            items[0].podcastindex_transcript_url.as_deref(),
            Some("https://cdn.example.com/ep1.vtt")
        );
        assert_eq!(items[0].podcastindex_transcript_type.as_deref(), Some("text/vtt"));

        // Item 1: missing XML <guid> -> None (NOT feed-rs synthesized MD5), video enclosure captured
        assert_eq!(items[1].guid, None);
        assert!(items[1].audio_url.is_none());
        assert_eq!(
            items[1].video_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep2.mp4")
        );
        assert_eq!(
            items[1].link.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep2.mp4")
        );
        assert_eq!(items[1].enclosure_mime_type.as_deref(), Some("video/mp4"));
        assert_eq!(items[1].enclosure_file_size, Some(250_000_000));
        assert_eq!(items[1].duration, Some(32 * 60 + 10));
        assert_eq!(items[1].thumbnail_url.as_deref(), Some("https://cdn.example.com/show.jpg"));
        assert_eq!(items[1].authors, vec!["Show Hosts"]);
    }

    #[test]
    fn test_parse_media_content_video_and_relative_podcast_urls() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:media="http://search.yahoo.com/mrss/"
             xmlns:psc="http://podlove.org/simple-chapters"
             xmlns:podcast="https://podcastindex.org/namespace/1.0">
        <channel>
            <title>Relative Media Pod</title>
            <link>https://show.example.com/podcast/</link>
            <item>
                <title>Relative Episode</title>
                <guid>rel-ep-1</guid>
                <link>https://show.example.com/podcast/ep1</link>
                <media:content url="/streams/ep1-hd" medium="video" fileSize="777000" />
                <psc:chapters version="1.2">
                    <psc:chapter start="00:00:00" title="Start" href="/notes/start" image="/img/start.png" />
                </psc:chapters>
                <podcast:chapters url="/chapters/ep1.json" type="application/json+chapters" />
                <podcast:transcript url="/transcripts/ep1.vtt" type="text/vtt" />
            </item>
        </channel>
        </rss>"#;

        let (_feed, items) = RssParser::parse(xml).unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(
            items[0].video_url.as_ref().map(Url::as_str),
            Some("https://show.example.com/streams/ep1-hd")
        );
        assert_eq!(items[0].enclosure_file_size, Some(777_000));
        assert_eq!(
            items[0].podcastindex_chapter_url.as_deref(),
            Some("https://show.example.com/chapters/ep1.json")
        );
        assert_eq!(
            items[0].podcastindex_transcript_url.as_deref(),
            Some("https://show.example.com/transcripts/ep1.vtt")
        );
        assert_eq!(items[0].chapters.len(), 1);
        assert_eq!(
            items[0].chapters[0].link.as_deref(),
            Some("https://show.example.com/notes/start")
        );
        assert_eq!(
            items[0].chapters[0].image_url.as_deref(),
            Some("https://show.example.com/img/start.png")
        );
    }
}
