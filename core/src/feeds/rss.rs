use std::collections::{HashMap, HashSet};

use anyhow::Result;
use url::Url;

use super::{
    ParsedFeedBatch, ParsedFeedItem,
    favicon::{is_svg_favicon_url, resolve_and_validate_favicon_url},
    non_empty_opt,
    podcast::{PodcastChapter, normalize_podcast_chapters},
    subscription_url::{is_feed_subscription_wrapper_url, unwrap_feed_subscription_url},
    xml_feed::{
        RawXmlEntry, RawXmlFeed, RawXmlTranscript, RawXmlUrl, parse_xml_feed,
        select_feed_base_link, select_preferred_link,
    },
};
use crate::{
    domain::FeedType,
    html::HtmlSanitizer,
    identity::canonicalize_sync_url,
    media_urls::{
        is_direct_audio_url, is_direct_video_url, is_youtube_host,
        resolve_and_validate_thumbnail_url,
    },
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url, resolve_public_url},
};

#[derive(Debug, Clone)]
pub(super) struct ExtractedEnclosure {
    pub(super) url: Url,
    pub(super) mime_type: Option<String>,
    pub(super) file_size: Option<i64>,
    pub(super) duration: Option<i64>,
    pub(super) is_primary_enclosure: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum EnclosureMediaKind {
    Audio,
    Video,
}

fn mime_essence_lower(mime: Option<&str>) -> Option<String> {
    let raw = mime?;
    let essence = raw.split(';').next().unwrap_or(raw).trim();
    (!essence.is_empty()).then(|| essence.to_ascii_lowercase())
}

fn url_extension_lower(url: &Url) -> Option<String> {
    std::path::Path::new(url.path())
        .extension()
        .and_then(|ext| ext.to_str())
        .map(str::to_ascii_lowercase)
}

fn audio_extension_priority(url: &Url) -> u8 {
    match url_extension_lower(url).as_deref() {
        Some("mp3" | "m4a" | "aac") => 4,
        Some("ogg" | "oga" | "opus") => 3,
        Some("flac" | "wav") => 2,
        _ => 0,
    }
}

fn video_extension_priority(url: &Url) -> u8 {
    match url_extension_lower(url).as_deref() {
        Some("mp4" | "m4v" | "webm") => 3,
        Some("mov") => 2,
        _ => 0,
    }
}

pub(super) fn classify_enclosure_media(
    mime_essence: &str,
    medium: Option<&str>,
    url: &Url,
) -> Option<EnclosureMediaKind> {
    if mime_essence.starts_with("audio/") {
        return Some(EnclosureMediaKind::Audio);
    }
    if mime_essence.starts_with("video/") {
        return Some(EnclosureMediaKind::Video);
    }
    if mime_essence.starts_with("image/") {
        return None;
    }
    match medium {
        Some("audio") => Some(EnclosureMediaKind::Audio),
        Some("video") => Some(EnclosureMediaKind::Video),
        Some("image") => None,
        _ if is_direct_audio_url(url) => Some(EnclosureMediaKind::Audio),
        _ if is_direct_video_url(url) => Some(EnclosureMediaKind::Video),
        _ => None,
    }
}

fn enclosure_format_priority(enclosure: &ExtractedEnclosure, kind: EnclosureMediaKind) -> u8 {
    let mime = mime_essence_lower(enclosure.mime_type.as_deref());
    match kind {
        EnclosureMediaKind::Audio => match mime.as_deref() {
            Some(
                "audio/mpeg" | "audio/mp3" | "audio/x-mpeg" | "audio/x-mp3" | "audio/mpeg3"
                | "audio/x-mpeg-3" | "audio/mp4" | "audio/m4a" | "audio/x-m4a" | "audio/aac"
                | "audio/x-aac" | "audio/aacp",
            ) => 4,
            Some("audio/ogg" | "audio/opus" | "audio/vorbis" | "audio/webm") => 3,
            Some("audio/flac" | "audio/x-flac" | "audio/wav" | "audio/x-wav" | "audio/wave") => 2,
            Some(m) if m.starts_with("audio/") => audio_extension_priority(&enclosure.url).max(1),
            _ => audio_extension_priority(&enclosure.url),
        },
        EnclosureMediaKind::Video => match mime.as_deref() {
            Some("video/mp4" | "video/x-mp4" | "video/webm" | "video/m4v" | "video/x-m4v") => 3,
            Some("video/quicktime" | "video/ogg") => 2,
            Some(m) if m.starts_with("video/") => video_extension_priority(&enclosure.url).max(1),
            _ => video_extension_priority(&enclosure.url),
        },
    }
}

fn should_replace_enclosure(
    existing: &ExtractedEnclosure,
    candidate: &ExtractedEnclosure,
    kind: EnclosureMediaKind,
) -> bool {
    if candidate.is_primary_enclosure != existing.is_primary_enclosure {
        return candidate.is_primary_enclosure;
    }
    let existing_fmt = enclosure_format_priority(existing, kind);
    let candidate_fmt = enclosure_format_priority(candidate, kind);
    if candidate_fmt != existing_fmt {
        return candidate_fmt > existing_fmt;
    }
    if let (Some(existing_dur), Some(candidate_dur)) = (existing.duration, candidate.duration)
        && candidate_dur != existing_dur
    {
        return candidate_dur > existing_dur;
    }
    if let (Some(existing_size), Some(candidate_size)) = (existing.file_size, candidate.file_size)
        && candidate_size != existing_size
    {
        return candidate_size > existing_size;
    }
    false
}

pub(super) fn record_enclosure_candidate(
    slot: &mut Option<ExtractedEnclosure>,
    candidate: ExtractedEnclosure,
    kind: EnclosureMediaKind,
) {
    match slot {
        None => *slot = Some(candidate),
        Some(existing) if existing.url == candidate.url => {
            if existing.mime_type.is_none() {
                existing.mime_type = candidate.mime_type;
            }
            if existing.file_size.is_none() {
                existing.file_size = candidate.file_size;
            }
            if existing.duration.is_none() {
                existing.duration = candidate.duration;
            }
            existing.is_primary_enclosure |= candidate.is_primary_enclosure;
        }
        Some(existing) => {
            if should_replace_enclosure(existing, &candidate, kind) {
                *existing = candidate;
            }
        }
    }
}

fn validate_new_feed_url(raw: &str, current_feed_url: Option<&Url>) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let unwrapped = unwrap_feed_subscription_url(trimmed);
    let effective = unwrapped.as_deref().unwrap_or(trimmed);
    let mut parsed = parse_public_url(effective).ok()?;
    parsed.set_fragment(None);
    if parsed.as_str().len() > MAX_SYNC_URL_LEN || is_feed_subscription_wrapper_url(&parsed) {
        return None;
    }
    if let Some(current) = current_feed_url {
        let mut current_no_frag = current.clone();
        current_no_frag.set_fragment(None);
        if canonicalize_sync_url(parsed.as_str()) == canonicalize_sync_url(current_no_frag.as_str())
        {
            return None;
        }
    }
    Some(parsed.into())
}

pub(super) fn analyze_podcast_feed_signals(
    raw_feed: &RawXmlFeed,
    extracted_media: &[(Option<ExtractedEnclosure>, Option<ExtractedEnclosure>)],
) -> (bool, bool) {
    let sig = raw_feed.podcast_signals;
    let strong_channel_signals = usize::from(sig.has_itunes_category)
        + usize::from(sig.has_itunes_owner)
        + usize::from(sig.has_itunes_type)
        + usize::from(sig.has_itunes_explicit)
        + usize::from(sig.has_podcast_locked)
        + usize::from(sig.has_podcast_guid)
        + usize::from(sig.has_other_podcast_channel_tag);
    let weak_channel_signals = usize::from(raw_feed.itunes_image.is_some())
        + usize::from(raw_feed.itunes_author.is_some())
        + usize::from(raw_feed.itunes_summary.is_some() || raw_feed.itunes_subtitle.is_some());

    let total_items = raw_feed.entries.len();
    if total_items == 0 {
        let is_empty_podcast = strong_channel_signals >= 2
            || (strong_channel_signals >= 1 && weak_channel_signals >= 1);
        return (is_empty_podcast, false);
    }

    let mut audio_items = 0usize;
    let mut media_items = 0usize;
    let mut podcast_item_signals = 0usize;

    for (entry, (audio, video)) in raw_feed.entries.iter().zip(extracted_media) {
        if audio.is_some() {
            audio_items += 1;
            media_items += 1;
        } else if video.is_some() {
            media_items += 1;
        }
        if entry.itunes_duration_secs.is_some()
            || entry.has_itunes_episode_meta
            || !entry.chapters.is_empty()
            || entry.podcastindex_chapter_url.is_some()
            || !entry.transcripts.is_empty()
        {
            podcast_item_signals += 1;
        }
    }

    let has_any_media = media_items > 0;
    if !has_any_media {
        return (false, false);
    }

    let has_any_podcast_meta =
        strong_channel_signals > 0 || weak_channel_signals > 0 || podcast_item_signals > 0;
    let detected = (strong_channel_signals >= 1 && media_items * 2 >= total_items)
        || (has_any_podcast_meta && media_items * 2 > total_items)
        || (total_items >= 2 && audio_items * 2 > total_items);
    (detected, true)
}

pub(super) fn parse_rss_feed_batch(
    content: &str,
    feed_url: Option<&Url>,
    is_podcast: bool,
) -> Result<ParsedFeedBatch> {
    let raw_feed = parse_xml_feed(content, feed_url)?;
    let site_url = select_preferred_link(&raw_feed.links, feed_url);
    let feed_base_url = select_feed_base_link(&raw_feed.links, feed_url);
    let extracted_media: Vec<(Option<ExtractedEnclosure>, Option<ExtractedEnclosure>)> = raw_feed
        .entries
        .iter()
        .map(|entry| {
            let entry_base = entry.xml_base.as_deref().or(feed_base_url.as_ref());
            extract_entry_media(entry, entry_base)
        })
        .collect();
    let (detected_podcast, has_any_media_enclosure) =
        analyze_podcast_feed_signals(&raw_feed, &extracted_media);
    let effective_is_podcast = is_podcast || detected_podcast;

    let icon_candidates = if effective_is_podcast {
        [
            raw_feed.itunes_image.as_ref(),
            raw_feed.channel_image.as_ref(),
            raw_feed.icon.as_ref(),
            raw_feed.logo.as_ref(),
        ]
    } else {
        [
            raw_feed.icon.as_ref(),
            raw_feed.channel_image.as_ref(),
            raw_feed.itunes_image.as_ref(),
            raw_feed.logo.as_ref(),
        ]
    };
    let feed_thumbnail_url = select_feed_icon(icon_candidates, feed_base_url.as_ref());

    let episode_fallback_thumbnail_url = [
        raw_feed.itunes_image.as_ref(),
        raw_feed.channel_image.as_ref(),
        raw_feed.logo.as_ref(),
        raw_feed.icon.as_ref(),
    ]
    .into_iter()
    .flatten()
    .find_map(|img| resolve_raw_thumbnail(img, feed_base_url.as_ref()));

    let shared_links = collect_shared_entry_links(
        raw_feed.entries.iter().map(|entry| {
            let entry_base = entry.xml_base.as_deref().or(feed_base_url.as_ref());
            (select_preferred_link(&entry.links, entry_base), entry.guid.as_deref())
        }),
        site_url.as_ref(),
        feed_url,
        effective_is_podcast || has_any_media_enclosure,
    );

    let new_feed_url = raw_feed
        .itunes_new_feed_url
        .as_deref()
        .and_then(|raw| validate_new_feed_url(raw, feed_url));

    let items = raw_feed
        .entries
        .into_iter()
        .zip(extracted_media)
        .map(|(entry, media)| {
            build_rss_item(
                entry,
                media,
                feed_base_url.as_ref(),
                raw_feed.itunes_author.as_deref(),
                effective_is_podcast,
                (!shared_links.is_empty()).then_some(&shared_links),
            )
        })
        .collect();

    Ok(ParsedFeedBatch {
        resolved_feed_type: if effective_is_podcast { FeedType::Podcast } else { FeedType::Rss },
        title: non_empty_opt(raw_feed.title),
        description: non_empty_opt(raw_feed.description),
        language: non_empty_opt(raw_feed.language),
        site_url,
        feed_thumbnail_url,
        episode_fallback_thumbnail_url,
        new_feed_url,
        items,
    })
}

fn build_rss_item(
    entry: RawXmlEntry,
    (resolved_audio, resolved_video): (Option<ExtractedEnclosure>, Option<ExtractedEnclosure>),
    feed_base_url: Option<&Url>,
    feed_itunes_author: Option<&str>,
    effective_is_podcast: bool,
    shared_podcast_links: Option<&HashSet<String>>,
) -> ParsedFeedItem {
    let entry_base = entry.xml_base.as_deref().or(feed_base_url);
    let published_at = entry.published_at.or(entry.updated_at);
    let primary_enclosure = resolved_audio.as_ref().or(resolved_video.as_ref());
    let enclosure_mime_type = primary_enclosure.and_then(|e| e.mime_type.clone());
    let enclosure_file_size = primary_enclosure.and_then(|e| e.file_size);
    let duration_secs = primary_enclosure
        .and_then(|e| e.duration)
        .or_else(|| resolved_video.as_ref().and_then(|e| e.duration))
        .or(entry.itunes_duration_secs)
        .or(entry.media_group_duration_secs);
    let audio_url = resolved_audio.map(|e| e.url);
    let video_url = resolved_video.map(|e| e.url);
    let has_media_enclosure = audio_url.is_some() || video_url.is_some();

    let primary_link = select_preferred_link(&entry.links, entry_base);
    let guid_permalink = entry
        .guid_is_permalink()
        .then_some(entry.guid.as_deref())
        .flatten()
        .and_then(|g| parse_public_url(g).ok());
    let (url, has_shared_url) = select_item_link(
        primary_link.as_ref(),
        guid_permalink,
        audio_url.as_ref(),
        video_url.as_ref(),
        shared_podcast_links,
    );

    let base_for_thumb = primary_link.as_ref().or(entry_base);
    let thumbnail_url = extract_entry_thumbnail_url(
        &entry,
        base_for_thumb,
        effective_is_podcast || has_media_enclosure,
    );

    let title = entry.title.or(entry.media_title).unwrap_or_default();
    let body = format_entry_text_field(entry.content_html, entry.content_is_plain_text);
    let summary = format_entry_text_field(entry.summary, entry.summary_is_plain_text)
        .or(entry.itunes_summary)
        .or(entry.media_description)
        .or(entry.itunes_subtitle);
    let description = summary.clone().or_else(|| body.clone()).unwrap_or_default();
    let content_html = body.or(summary);

    let chapters = normalize_podcast_chapters(
        entry
            .chapters
            .into_iter()
            .map(|ch| PodcastChapter {
                title: ch.title,
                start_ms: ch.start_ms,
                link: ch
                    .href
                    .as_ref()
                    .and_then(|u| resolve_raw_url(u, entry_base))
                    .map(String::from),
                image_url: ch
                    .image
                    .as_ref()
                    .and_then(|u| resolve_raw_url(u, entry_base))
                    .map(String::from),
            })
            .collect(),
    );

    let podcastindex_chapter_url = entry
        .podcastindex_chapter_url
        .as_ref()
        .and_then(|u| resolve_raw_url(u, entry_base))
        .map(String::from);

    let (podcastindex_transcript_url, podcastindex_transcript_type) =
        select_best_transcript(&entry.transcripts, entry_base);

    let authors = resolve_entry_authors(
        entry.named_authors,
        entry.email_authors,
        entry.itunes_author.as_deref(),
        has_media_enclosure,
        feed_itunes_author,
    );

    let is_short = url.as_ref().is_some_and(|u| {
        is_youtube_host(u.host_str()) && u.as_str().to_ascii_lowercase().contains("/shorts/")
    });

    ParsedFeedItem {
        title,
        url,
        guid: entry.guid,
        authors,
        published_at,
        description,
        content_html,
        thumbnail_url,
        audio_url,
        video_url,
        enclosure_mime_type,
        enclosure_file_size,
        duration_secs,
        chapters,
        podcastindex_chapter_url,
        podcastindex_transcript_url,
        podcastindex_transcript_type,
        doi: None,
        is_short,
        is_youtube_plain_description: false,
        has_shared_url,
    }
}

pub(super) fn collect_shared_entry_links<'a>(
    entries: impl IntoIterator<Item = (Option<Url>, Option<&'a str>)>,
    site_url: Option<&Url>,
    feed_url: Option<&Url>,
    treat_channel_urls_as_shared: bool,
) -> HashSet<String> {
    let mut shared = HashSet::new();
    if treat_channel_urls_as_shared {
        if let Some(su) = site_url {
            shared.insert(canonicalize_sync_url(su.as_str()));
        }
        if let Some(fu) = feed_url {
            shared.insert(canonicalize_sync_url(fu.as_str()));
        }
    }
    let mut counts: HashMap<String, usize> = HashMap::new();
    let mut guid_counts: HashMap<String, usize> = HashMap::new();
    let mut distinct_guids: HashMap<String, HashSet<&str>> = HashMap::new();
    for (link, raw_guid) in entries {
        if let Some(pl) = link {
            let key = canonicalize_sync_url(pl.as_str());
            *counts.entry(key.clone()).or_insert(0) += 1;
            if let Some(guid) = raw_guid.map(str::trim).filter(|g| !g.is_empty()) {
                *guid_counts.entry(key.clone()).or_insert(0) += 1;
                distinct_guids.entry(key).or_default().insert(guid);
            }
        }
    }
    for (url_key, count) in counts {
        let guid_entry_count = guid_counts.get(&url_key).copied().unwrap_or(0);
        let distinct_guid_len = distinct_guids.get(&url_key).map_or(0, HashSet::len);
        let has_distinct_guids = distinct_guid_len > 1;
        let all_same_guid = guid_entry_count == count && distinct_guid_len == 1;
        if has_distinct_guids || (treat_channel_urls_as_shared && count > 1 && !all_same_guid) {
            shared.insert(url_key);
        }
    }
    shared
}

fn format_entry_text_field(raw: Option<String>, is_plain_text: bool) -> Option<String> {
    if is_plain_text {
        raw.as_deref().and_then(HtmlSanitizer::format_atom_plain_text_html)
    } else {
        raw
    }
}

pub(super) fn select_item_link(
    primary_link: Option<&Url>,
    guid_permalink: Option<Url>,
    audio_url: Option<&Url>,
    video_url: Option<&Url>,
    shared_podcast_links: Option<&HashSet<String>>,
) -> (Option<Url>, bool) {
    let is_shared = |u: &Url| {
        shared_podcast_links.is_some_and(|set| set.contains(&canonicalize_sync_url(u.as_str())))
    };
    let chosen = if primary_link.is_some_and(is_shared) {
        guid_permalink
            .as_ref()
            .filter(|u| !is_shared(u))
            .cloned()
            .or_else(|| audio_url.cloned())
            .or_else(|| video_url.cloned())
            .or_else(|| primary_link.cloned())
    } else {
        primary_link
            .cloned()
            .or_else(|| guid_permalink.as_ref().filter(|u| !is_shared(u)).cloned())
            .or_else(|| audio_url.cloned())
            .or_else(|| video_url.cloned())
            .or(guid_permalink)
    };
    let has_shared = chosen.as_ref().is_some_and(is_shared);
    (chosen, has_shared)
}

fn resolve_entry_authors(
    named_authors: Vec<String>,
    email_authors: Vec<String>,
    itunes_author: Option<&str>,
    has_media_enclosure: bool,
    feed_itunes_author: Option<&str>,
) -> Vec<String> {
    if !named_authors.is_empty() {
        return named_authors;
    }
    if !email_authors.is_empty() {
        return email_authors;
    }
    if let Some(fallback) = itunes_author
        .or_else(|| has_media_enclosure.then_some(feed_itunes_author).flatten())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return vec![fallback.to_owned()];
    }
    Vec::new()
}

pub(super) fn extract_entry_media(
    entry: &RawXmlEntry,
    entry_base: Option<&Url>,
) -> (Option<ExtractedEnclosure>, Option<ExtractedEnclosure>) {
    let mut found_audio: Option<ExtractedEnclosure> = None;
    let mut found_video: Option<ExtractedEnclosure> = None;

    for media in &entry.media_items {
        let effective_base = media.xml_base.as_deref().or(entry_base);
        let Some(url) = resolve_public_url(&media.url, effective_base) else {
            continue;
        };
        let mime_essence =
            media.mime_type.as_deref().and_then(|m| m.split(';').next()).map_or("", str::trim);
        let Some(kind) = classify_enclosure_media(mime_essence, media.medium.as_deref(), &url)
        else {
            continue;
        };
        let candidate = ExtractedEnclosure {
            url,
            mime_type: media.mime_type.clone(),
            file_size: media.file_size,
            duration: media.duration_secs,
            is_primary_enclosure: !media.is_media_content,
        };
        match kind {
            EnclosureMediaKind::Audio => {
                record_enclosure_candidate(&mut found_audio, candidate, EnclosureMediaKind::Audio);
            }
            EnclosureMediaKind::Video => {
                record_enclosure_candidate(&mut found_video, candidate, EnclosureMediaKind::Video);
            }
        }
    }

    (found_audio, found_video)
}

fn extract_entry_thumbnail_url(
    entry: &RawXmlEntry,
    base_url: Option<&Url>,
    prefer_itunes_image: bool,
) -> Option<String> {
    if prefer_itunes_image
        && let Some(img) = entry.itunes_image.as_ref()
        && let Some(url) = resolve_raw_thumbnail(img, base_url)
    {
        return Some(url);
    }
    for thumb in &entry.media_thumbnails {
        if let Some(url) = resolve_raw_thumbnail(thumb, base_url) {
            return Some(url);
        }
    }
    for media in &entry.media_items {
        let is_image_mime = media.mime_type.as_deref().is_some_and(|m| m.starts_with("image/"));
        let is_image_medium = media.medium.as_deref() == Some("image");
        let effective_base = media.xml_base.as_deref().or(base_url);
        let should_try = if media.is_media_content {
            is_image_mime
                || is_image_medium
                || resolve_public_url(&media.url, effective_base)
                    .is_some_and(|u| has_image_extension(u.path()))
        } else {
            is_image_mime
        };
        if should_try
            && let Some(url) = resolve_and_validate_thumbnail_url(&media.url, effective_base)
        {
            return Some(url);
        }
    }
    if !prefer_itunes_image {
        return entry.itunes_image.as_ref().and_then(|img| resolve_raw_thumbnail(img, base_url));
    }
    None
}

fn select_best_transcript(
    transcripts: &[RawXmlTranscript],
    entry_base: Option<&Url>,
) -> (Option<String>, Option<String>) {
    let mut best_url: Option<String> = None;
    let mut best_type: Option<String> = None;
    let mut best_prio: u8 = 0;

    for tr in transcripts {
        let Some(resolved) = resolve_raw_url(&tr.url, entry_base) else {
            continue;
        };
        let prio = transcript_mime_priority(tr.mime_type.as_deref());
        if best_url.is_none() || prio > best_prio {
            best_url = Some(resolved.into());
            best_type.clone_from(&tr.mime_type);
            best_prio = prio;
        }
    }

    (best_url, best_type)
}

fn has_image_extension(path: &str) -> bool {
    std::path::Path::new(path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "jpg" | "jpeg" | "png" | "webp" | "gif" | "avif"
        )
    })
}

fn resolve_raw_url(raw: &RawXmlUrl, fallback_base: Option<&Url>) -> Option<Url> {
    resolve_public_url(&raw.raw, raw.xml_base.as_deref().or(fallback_base))
}

fn resolve_raw_thumbnail(raw: &RawXmlUrl, fallback_base: Option<&Url>) -> Option<String> {
    resolve_and_validate_thumbnail_url(&raw.raw, raw.xml_base.as_deref().or(fallback_base))
}

pub(super) fn select_feed_icon_from_urls<'a>(
    candidates: impl IntoIterator<Item = (&'a str, Option<&'a Url>)>,
) -> Option<String> {
    let mut first_svg: Option<String> = None;
    for (raw, base) in candidates {
        if let Some(resolved) = resolve_and_validate_favicon_url(raw, base.map(Url::as_str)) {
            if !is_svg_favicon_url(&resolved) {
                return Some(resolved);
            }
            if first_svg.is_none() {
                first_svg = Some(resolved);
            }
        }
    }
    first_svg
}

fn select_feed_icon(
    candidates: [Option<&RawXmlUrl>; 4],
    fallback_base: Option<&Url>,
) -> Option<String> {
    select_feed_icon_from_urls(
        candidates
            .into_iter()
            .flatten()
            .map(|raw| (raw.raw.as_str(), raw.xml_base.as_deref().or(fallback_base))),
    )
}

fn transcript_mime_priority(mime: Option<&str>) -> u8 {
    match mime.map(|m| m.trim().to_ascii_lowercase()).as_deref() {
        Some("text/vtt") => 5,
        Some("application/x-subrip" | "application/srt" | "text/srt") => 4,
        Some("application/json") => 3,
        Some("text/plain") => 2,
        Some("text/html") => 1,
        _ => 0,
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::feeds::MAX_PARSED_FEED_ENTRIES;

    fn parse_rss(xml: &str) -> Result<ParsedFeedBatch> {
        parse_rss_feed_batch(xml, None, false)
    }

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

        let feed = parse_rss(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Sample Feed"));
        assert_eq!(feed.items.len(), 1);
        assert_eq!(feed.items[0].title, "Article 1");
        assert_eq!(feed.items[0].url.as_ref().map(Url::as_str), Some("https://example.com/1"));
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

        let feed = parse_rss(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Atom Feed"));
        assert_eq!(feed.items.len(), 1);
        assert_eq!(feed.items[0].title, "Atom Article");
        assert_eq!(feed.items[0].url.as_ref().map(Url::as_str), Some("https://example.com/atom1"));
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

        let feed = parse_rss(xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Acquired"));
        assert_eq!(feed.items.len(), 2);

        assert_eq!(feed.items[0].title, "NVIDIA: The GPU Company (Part III)");
        assert_eq!(
            feed.items[0].url.as_ref().map(Url::as_str),
            Some("https://www.acquired.fm/episodes/nvidia-part-3")
        );
        assert_eq!(
            feed.items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/nvidia-part-3.mp3")
        );
        assert_eq!(feed.items[0].duration_secs, Some(4 * 3600 + 12 * 60 + 20));
        assert_eq!(feed.items[0].thumbnail_url, None);
        assert_eq!(
            feed.items[0]
                .effective_thumbnail_url(feed.episode_fallback_thumbnail_url.as_deref())
                .as_deref(),
            Some("https://cdn.example.com/acquired-cover.jpg")
        );
        assert_eq!(feed.items[0].authors, vec!["Ben Gilbert & David Rosenthal"]);

        assert_eq!(
            feed.items[1].url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/linkless.m4a")
        );
        assert_eq!(
            feed.items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/linkless.m4a")
        );
        assert_eq!(feed.items[1].duration_secs, Some(48 * 60 + 15));
        assert_eq!(
            feed.items[1].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/ep-custom-art.png")
        );
        assert_eq!(feed.items[1].authors, vec!["Guest Host"]);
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

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Distributed Audio"));
        assert_eq!(items.len(), 3);

        assert_eq!(items[0].title, "Episode 1 With Source Block");
        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://podcast.example.com/episodes/1")
        );
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-1.mp3")
        );
        assert_eq!(items[0].duration_secs, Some(15 * 60 + 30));
        assert_eq!(items[0].thumbnail_url.as_deref(), Some("https://cdn.example.com/art/ep-1.jpg"));
        assert_eq!(items[0].authors, vec!["Host One"]);

        assert_eq!(items[1].title, "Episode 2 Missing ID Matched By Link");
        assert_eq!(
            items[1].url.as_ref().map(Url::as_str),
            Some("https://podcast.example.com/episodes/2")
        );
        assert_eq!(
            items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-2.mp3")
        );
        assert_eq!(items[1].duration_secs, Some(42 * 60 + 10));
        assert_eq!(items[1].thumbnail_url.as_deref(), Some("https://cdn.example.com/art/ep-2.jpg"));
        assert_eq!(items[1].authors, vec!["Host Two"]);

        assert_eq!(items[2].title, "Episode 3 Missing ID And Link");
        assert_eq!(
            items[2].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/audio/ep-3.mp3")
        );
        assert_eq!(items[2].duration_secs, Some(8 * 60 + 5));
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

        let items = parse_rss(&xml).unwrap().items;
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

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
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

        // Item 1: missing XML <guid> -> None, video enclosure captured
        assert_eq!(items[1].guid, None);
        assert!(items[1].audio_url.is_none());
        assert_eq!(
            items[1].video_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep2.mp4")
        );
        assert_eq!(items[1].url.as_ref().map(Url::as_str), Some("https://cdn.example.com/ep2.mp4"));
        assert_eq!(items[1].enclosure_mime_type.as_deref(), Some("video/mp4"));
        assert_eq!(items[1].enclosure_file_size, Some(250_000_000));
        assert_eq!(items[1].duration_secs, Some(32 * 60 + 10));
        assert_eq!(
            items[1]
                .effective_thumbnail_url(feed.episode_fallback_thumbnail_url.as_deref())
                .as_deref(),
            Some("https://cdn.example.com/show.jpg")
        );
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

        let items = parse_rss(xml).unwrap().items;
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

    #[test]
    fn test_parse_rss1_rdf_sibling_items_and_channel_image_isolation() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                 xmlns="http://purl.org/rss/1.0/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/"
                 xmlns:content="http://purl.org/rss/1.0/modules/content/">
          <channel rdf:about="https://rdf.example.org/">
            <title>RDF Journal</title>
            <link>https://rdf.example.org/</link>
            <description>RSS 1.0 feed</description>
            <dc:language>en-US</dc:language>
            <image rdf:resource="https://rdf.example.org/logo.png"/>
            <items>
              <rdf:Seq>
                <rdf:li rdf:resource="https://rdf.example.org/p/1"/>
              </rdf:Seq>
            </items>
          </channel>
          <image rdf:about="https://rdf.example.org/logo.png">
            <title>Wrong Image Title</title>
            <url>https://rdf.example.org/logo.png</url>
            <link>https://rdf.example.org/wrong-image-link</link>
          </image>
          <item rdf:about="https://rdf.example.org/p/1">
            <title>RDF Article One</title>
            <description>Short RDF teaser</description>
            <content:encoded><![CDATA[<p>Full RDF article body.</p>]]></content:encoded>
            <dc:creator>Ada Lovelace</dc:creator>
            <dc:date>2026-04-10T09:00:00Z</dc:date>
          </item>
        </rdf:RDF>"#;

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("RDF Journal"));
        assert_eq!(feed.description.as_deref(), Some("RSS 1.0 feed"));
        assert_eq!(feed.language.as_deref(), Some("en-US"));
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].guid.as_deref(), Some("https://rdf.example.org/p/1"));
        assert_eq!(items[0].url.as_ref().map(Url::as_str), Some("https://rdf.example.org/p/1"));
        assert_eq!(items[0].description, "Short RDF teaser");
        assert_eq!(items[0].content_html.as_deref(), Some("<p>Full RDF article body.</p>"));
        assert_eq!(items[0].authors, vec!["Ada Lovelace"]);
        assert_eq!(
            items[0].published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-04-10T09:00:00Z".to_owned())
        );
    }

    #[test]
    fn test_parse_rss2_authors_guid_permalink_and_channel_subcontainers() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:dc="http://purl.org/dc/elements/1.1/"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Engineering Notes</title>
            <link>https://eng.example.com/</link>
            <description>Notes</description>
            <image>
                <title>Must Not Clobber Feed Title</title>
                <url>https://eng.example.com/feed-art.png</url>
                <link>https://eng.example.com/wrong</link>
            </image>
            <textInput>
                <title>Search Box</title>
                <description>Must Not Clobber Desc</description>
                <link>https://eng.example.com/search</link>
            </textInput>
            <itunes:owner>
                <itunes:name>Owner Name</itunes:name>
                <itunes:email>owner@eng.example.com</itunes:email>
            </itunes:owner>
            <item>
                <title>Permalink From Guid</title>
                <guid>https://eng.example.com/posts/from-guid</guid>
                <author>alice@example.com (Alice Smith)</author>
                <dc:creator>alice smith</dc:creator>
                <pubDate>Mon, 5 Jan 2026 9:05 EST</pubDate>
                <itunes:summary>Fallback summary from iTunes</itunes:summary>
            </item>
            <item>
                <title>Non-Permalink Guid With Email Author</title>
                <guid isPermaLink="false">https://eng.example.com/not-a-link</guid>
                <author>Bob Jones &lt;bob@example.com&gt;</author>
                <enclosure url="https://cdn.example.com/ep.mp3" type="audio/mpeg" length="1024"/>
            </item>
            <item>
                <title>Opaque Guid Without Link Stays Linkless</title>
                <guid>opaque-42</guid>
                <author>solo@example.com</author>
            </item>
        </channel>
        </rss>"#;

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Engineering Notes"));
        assert_eq!(feed.description.as_deref(), Some("Notes"));
        assert_eq!(items.len(), 3);

        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://eng.example.com/posts/from-guid")
        );
        assert_eq!(items[0].authors, vec!["Alice Smith"]);
        assert_eq!(
            items[0].published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-01-05T14:05:00Z".to_owned())
        );
        assert_eq!(items[0].description, "Fallback summary from iTunes");
        assert_eq!(items[0].content_html.as_deref(), Some("Fallback summary from iTunes"));

        // isPermaLink="false" must NOT override audio enclosure fallback
        assert_eq!(items[1].url.as_ref().map(Url::as_str), Some("https://cdn.example.com/ep.mp3"));
        assert_eq!(items[1].authors, vec!["Bob Jones"]);
        assert_eq!(
            items[1]
                .effective_thumbnail_url(feed.episode_fallback_thumbnail_url.as_deref())
                .as_deref(),
            Some("https://eng.example.com/feed-art.png")
        );

        // Non-URL opaque guid must NOT be resolved as relative URL against channel link
        assert!(items[2].url.is_none());
        assert_eq!(items[2].guid.as_deref(), Some("opaque-42"));
        assert_eq!(items[2].authors, vec!["solo@example.com"]);
    }

    #[test]
    fn test_parse_atom_html_xhtml_xml_base_and_atom03_compat() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <a:feed xmlns:a="http://www.w3.org/2005/Atom" xml:lang="en" xml:base="https://blog.example.org/journal/">
          <a:title type="html">&lt;em&gt;Rust&lt;/em&gt; &amp;amp; Systems</a:title>
          <a:tagline>Atom 0.3 tagline description</a:tagline>
          <a:logo>/img/feed-logo.png</a:logo>
          <a:entry xml:base="2026/">
            <a:id>urn:uuid:xhtml-1</a:id>
            <a:title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml">Less: <em>&lt;</em> &amp; <code>Vec&lt;T&gt;</code></div></a:title>
            <a:link rel="alternate" type="application/pdf" href="post-1.pdf"/>
            <a:link rel="alternate" type="text/html" href="post-1.html"/>
            <a:content type="xhtml">
              <div xmlns="http://www.w3.org/1999/xhtml">
                <p>Compare 1 &lt; 2 &amp; <b>bold</b></p>
              </div>
            </a:content>
            <a:issued>2026-06-01T10:00:00Z</a:issued>
            <a:author><a:uri>https://blog.example.org/author</a:uri><a:email>writer@example.org</a:email></a:author>
          </a:entry>
        </a:feed>"#;

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Rust & Systems"));
        assert_eq!(feed.description.as_deref(), Some("Atom 0.3 tagline description"));
        assert_eq!(feed.language.as_deref(), Some("en"));
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Less: <i><</i> & Vec<T>");
        assert_eq!(
            crate::math::render_inline_math_html(&items[0].title),
            "Less: <i>&lt;</i> &amp; Vec&lt;T&gt;"
        );
        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://blog.example.org/journal/2026/post-1.html")
        );
        assert_eq!(
            items[0].content_html.as_deref(),
            Some("<p>Compare 1 &lt; 2 &amp; <b>bold</b></p>")
        );
        assert_eq!(items[0].authors, vec!["writer@example.org"]);
        assert_eq!(
            items[0].published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-06-01T10:00:00Z".to_owned())
        );
    }

    #[test]
    fn test_parse_with_base_resolves_relative_links_and_media_group_thumbnails() {
        let feed_url = Url::parse("https://news.example.com/feeds/main.xml").unwrap();
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/">
        <channel>
            <title>Relative News</title>
            <item>
                <title>Story &mdash; &rsquo;26 &unknownent;</title>
                <link>/stories/1</link>
                <media:group duration="245">
                    <media:content url="/media/story1.mp3" type="audio/mpeg" fileSize="50000"/>
                    <media:thumbnail url="/thumbs/story1.webp"/>
                    <media:description>Media group fallback description</media:description>
                </media:group>
            </item>
            <item>
                <title>Image Enclosure Post</title>
                <link>/stories/2</link>
                <enclosure url="/img/hero2.jpg" type="image/jpeg" length="12000"/>
            </item>
        </channel>
        </rss>"#;

        let items = parse_rss_feed_batch(xml, Some(&feed_url), false).unwrap().items;
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "Story — ’26 &unknownent;");
        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://news.example.com/stories/1")
        );
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://news.example.com/media/story1.mp3")
        );
        assert_eq!(items[0].duration_secs, Some(245));
        assert_eq!(items[0].enclosure_file_size, Some(50_000));
        assert_eq!(
            items[0].thumbnail_url.as_deref(),
            Some("https://news.example.com/thumbs/story1.webp")
        );
        assert_eq!(items[0].description, "Media group fallback description");

        assert_eq!(
            items[1].thumbnail_url.as_deref(),
            Some("https://news.example.com/img/hero2.jpg")
        );
    }

    #[test]
    fn test_security_billion_laughs_non_feeds_bom_and_truncated_xml() {
        // 1. Billion Laughs / DTD entity expansion must NEVER expand custom entities
        let dtd_xml = r#"<?xml version="1.0"?>
        <!DOCTYPE lolz [
          <!ENTITY lol "lol">
          <!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">
        ]>
        <rss version="2.0"><channel>
          <title>Safe &lol2; Feed</title>
          <item><title>Item &lol;</title><link>https://example.com/1</link></item>
        </channel></rss>"#;
        let feed = parse_rss(dtd_xml).unwrap();
        assert_eq!(feed.title.as_deref(), Some("Safe &lol2; Feed"));
        assert_eq!(feed.items[0].title, "Item &lol;");

        // 2. Leading UTF-8 BOM + unclosed tag recovery + truncated tail
        let bom_truncated = "\u{FEFF}<?xml version=\"1.0\"?>\
            <rss version=\"2.0\"><channel><title>BOM Feed</title>\
            <item><title>First</title><link>https://example.com/1</link><description>Unclosed desc</item>\
            <item><title>Second</title><link>https://example.com/2</link>";
        let bom_feed = parse_rss(bom_truncated).unwrap();
        assert_eq!(bom_feed.title.as_deref(), Some("BOM Feed"));
        assert_eq!(bom_feed.items.len(), 2);
        assert_eq!(bom_feed.items[0].description, "Unclosed desc");
        assert_eq!(bom_feed.items[1].title, "Second");

        // 3. Reject HTML, JSON, OPML, and empty inputs cleanly
        for bad in [
            "",
            "   \n  ",
            "<!DOCTYPE html><html><head><title>Not a feed</title></head><body>Hi</body></html>",
            r#"{"title": "JSON Feed"}"#,
            "<opml version=\"2.0\"><body></body></opml>",
            "just plain text",
        ] {
            assert!(parse_rss(bad).is_err(), "expected Err for non-feed input: {bad}");
        }
    }

    #[test]
    fn test_dos_caps_nested_xml_base_and_collection_fanout() {
        use std::fmt::Write as _;

        // 1. Deeply nested relative xml:base + SSRF xml:base must remain bounded and safe
        let mut nested_xml = String::from(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:media="http://search.yahoo.com/mrss/" xml:base="https://base.example.com/">
              <title>Nested Base</title>
              <entry xml:base="http://127.0.0.1/evil/">
                <title>Entry 1</title>"#,
        );
        for _ in 0..100 {
            nested_xml.push_str(r#"<media:group xml:base="seg/seg/seg/seg/seg/seg/seg/seg/">"#);
        }
        nested_xml.push_str(r#"<media:content url="audio.mp3" type="audio/mpeg"/>"#);
        for _ in 0..100 {
            nested_xml.push_str("</media:group>");
        }
        nested_xml.push_str(r#"<link rel="alternate" href="post-1"/></entry></feed>"#);

        let items = parse_rss(&nested_xml).unwrap().items;
        assert_eq!(items.len(), 1);
        // SSRF xml:base on <entry> must be ignored; falls back to public feed xml:base
        assert_eq!(items[0].url.as_ref().map(Url::as_str), Some("https://base.example.com/post-1"));
        assert!(items[0].audio_url.is_some());
        assert!(items[0].audio_url.as_ref().unwrap().as_str().len() <= 4_200);

        // 2. Massive fan-out of authors and links is capped cleanly without OOM
        let mut fanout_xml = String::from(
            r#"<?xml version="1.0" encoding="UTF-8"?><feed xmlns="http://www.w3.org/2005/Atom"><title>Fanout</title><entry><title>Many</title>"#,
        );
        for i in 0..200 {
            let _ = write!(fanout_xml, "<author><name>Author {i}</name></author>");
            let _ = write!(
                fanout_xml,
                r#"<link rel="alternate" href="https://example.com/post/{i}"/>"#
            );
        }
        fanout_xml.push_str("</entry></feed>");

        let fanout_items = parse_rss(&fanout_xml).unwrap().items;
        assert_eq!(fanout_items.len(), 1);
        assert_eq!(fanout_items[0].authors.len(), 64);
        assert_eq!(
            fanout_items[0].url.as_ref().map(Url::as_str),
            Some("https://example.com/post/0")
        );
    }

    #[test]
    fn test_sloppy_html_void_and_unclosed_tags_do_not_swallow_items_or_fields() {
        // 1. Channel description with unescaped <br> must NOT swallow <item>
        let xml_chan = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <title>Sloppy Channel</title>
            <description>Line 1<br>Line 2</description>
            <item>
                <title>Item After Channel Br</title>
                <link>https://example.com/1</link>
                <description><p>Line 1<br>Line 2</description>
                <pubDate>Fri, 01 May 2026 12:00:00 GMT</pubDate>
                <enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="4096"/>
            </item>
        </channel></rss>"#;

        let feed = parse_rss(xml_chan).unwrap();
        let items = &feed.items;
        assert_eq!(feed.description.as_deref(), Some("Line 1 Line 2"));
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].title, "Item After Channel Br");
        assert_eq!(items[0].description, "<p>Line 1<br/>Line 2");
        assert_eq!(
            items[0].published_at.map(crate::UtcDateTime::to_rfc3339_secs),
            Some("2026-05-01T12:00:00Z".to_owned())
        );
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep1.mp3")
        );

        // 2. Unclosed channel description before <item> still commits and opens the item
        let xml_unclosed = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <title>Unclosed Desc</title>
            <description>Forgot closing tag
            <item><title>Recovered Item</title><link>https://example.com/recovered</link></item>
        </channel></rss>"#;
        let feed2 = parse_rss(xml_unclosed).unwrap();
        assert_eq!(feed2.description.as_deref(), Some("Forgot closing tag"));
        assert_eq!(feed2.items.len(), 1);
        assert_eq!(feed2.items[0].title, "Recovered Item");

        // 3. Nested HTML <details><summary>...</summary></details> inside Atom <summary type="xhtml">
        let xml_details = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Details Feed</title>
          <entry>
            <title>Collapsible Entry</title>
            <link rel="alternate" href="https://example.com/details"/>
            <summary type="xhtml">
              <div xmlns="http://www.w3.org/1999/xhtml">
                <details><summary>Toggle</summary><p>Hidden body</p></details>
              </div>
            </summary>
          </entry>
        </feed>"#;
        let items3 = parse_rss(xml_details).unwrap().items;
        assert_eq!(
            items3[0].description,
            "<details><summary>Toggle</summary><p>Hidden body</p></details>"
        );
    }

    #[test]
    fn test_xml_base_stack_isolation_and_unclosed_textinput_recovery() {
        // 1. Stray </p> must not pop xml:base; Entry 1's xml:base with unclosed <br> must not leak to Entry 2
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xml:base="https://root.example.com/">
          <title>Base Isolation</title>
          <entry xml:base="https://e1.example.com/dir/">
            <title>Entry 1</title>
            <summary>Text</p> still here</summary>
            <br>
            <link rel="alternate" href="page1.html"/>
          </entry>
          <entry>
            <title>Entry 2</title>
            <link rel="alternate" href="page2.html"/>
          </entry>
        </feed>"#;

        let items = parse_rss(xml).unwrap().items;
        assert_eq!(items.len(), 2);
        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://e1.example.com/dir/page1.html")
        );
        assert_eq!(
            items[1].url.as_ref().map(Url::as_str),
            Some("https://root.example.com/page2.html")
        );

        // 2. Unclosed tag inside <textInput> must NOT skip Entry 1 or subsequent channel fields
        let xml_ti = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
            <textInput><title>Search<unclosed></textInput>
            <title>Real Channel Title</title>
            <item><title>Entry 1</title><link>https://example.com/e1</link></item>
        </channel></rss>"#;
        let feed_ti = parse_rss(xml_ti).unwrap();
        assert_eq!(feed_ti.title.as_deref(), Some("Real Channel Title"));
        assert_eq!(feed_ti.items.len(), 1);
        assert_eq!(feed_ti.items[0].title, "Entry 1");
    }

    #[test]
    fn test_link_relation_filtering_and_mime_parameters() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Rel Filter Feed</title>
          <link rel="hub" href="https://hub.pubsub.example/"/>
          <link rel="self" href="https://site.example.com/feeds/atom.xml"/>
          <entry>
            <title>Only Non-Content Rels</title>
            <id>urn:uuid:no-content-rel</id>
            <link rel="replies" href="https://site.example.com/comments/1"/>
            <link rel="self" href="https://site.example.com/api/1"/>
            <link rel="hub" href="https://hub.pubsub.example/"/>
            <link rel="edit" href="https://site.example.com/edit/1"/>
          </entry>
          <entry>
            <title>Charset Parameter Prefers Html</title>
            <id>urn:uuid:charset-html</id>
            <link rel="alternate" type="application/pdf" href="/posts/2.pdf"/>
            <link rel="alternate" type="text/html; charset=utf-8" href="/posts/2.html"/>
          </entry>
          <entry>
            <title>Relative Redirect With Scheme In Query</title>
            <id>urn:uuid:rel-query-scheme</id>
            <link rel="alternate" href="/redirect?url=https://partner.example.com/1"/>
          </entry>
        </feed>"#;

        let items = parse_rss(xml).unwrap().items;
        assert_eq!(items.len(), 3);
        // Non-content relations must never hijack item link
        assert!(items[0].url.is_none());
        // Feed-level rel="self" (NOT rel="hub") acts as feed_base_url; text/html; charset=utf-8 wins over PDF
        assert_eq!(
            items[1].url.as_ref().map(Url::as_str),
            Some("https://site.example.com/posts/2.html")
        );
        // Relative URL containing `://` in query string resolves cleanly against feed_base_url
        assert_eq!(
            items[2].url.as_ref().map(Url::as_str),
            Some("https://site.example.com/redirect?url=https://partner.example.com/1")
        );
    }

    #[test]
    fn test_xhtml_local_names_non_void_empty_tags_and_entity_nul_uppercase_hex() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:xh="http://www.w3.org/1999/xhtml">
          <title type="html">Alpha &#X41; &#0; &lt;b&gt;Beta&lt;/b&gt;</title>
          <entry>
            <title>Prefixed &#X41; &#0; &#x0; Title</title>
            <link rel="alternate" href="https://example.com/xhtml"/>
            <content type="xhtml">
              <xh:div><xh:a id="top"/><xh:p>Hello<xh:br/>World</xh:p><xh:textarea/></xh:div>
            </content>
          </entry>
          <entry>
            <title>Empty Wrapper Div</title>
            <link rel="alternate" href="https://example.com/empty-div"/>
            <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"/></content>
          </entry>
        </feed>"#;

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Alpha A &#0; Beta"));
        assert!(!feed.title.as_deref().unwrap().contains('\0'));

        assert_eq!(items[0].title, "Prefixed A &#0; &#x0; Title");
        assert!(!items[0].title.contains('\0'));
        assert_eq!(
            items[0].content_html.as_deref(),
            Some(r#"<a id="top"></a><p>Hello<br/>World</p><textarea></textarea>"#)
        );
        assert_eq!(items[1].content_html, None);
    }

    #[test]
    fn test_enclosure_url_isolation_unknown_containers_and_itunes_subtitle_priority() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:media="http://search.yahoo.com/mrss/"
             xmlns:podcast="https://podcastindex.org/namespace/1.0">
        <channel>
            <podcast:liveItem status="live">
                <title>Live Stream Must Not Clobber</title>
                <link>https://live.example.com/stream</link>
            </podcast:liveItem>
            <title>Real Podcast</title>
            <link>https://pod.example.com/</link>
            <itunes:subtitle>Short show subtitle</itunes:subtitle>
            <itunes:summary>Full show summary wins over subtitle</itunes:summary>
            <item>
                <image>
                    <title>Nested Image Title Must Not Clobber</title>
                    <link>https://pod.example.com/wrong-icon</link>
                </image>
                <title>Distinct Enclosures</title>
                <link>https://pod.example.com/ep/1</link>
                <itunes:subtitle>Short ep subtitle</itunes:subtitle>
                <itunes:summary>Full ep summary wins over subtitle</itunes:summary>
                <enclosure url="https://cdn.example.com/ep1-main.mp3" type="audio/mpeg"/>
                <media:content url="https://cdn.example.com/ep1-alt.mp3" type="audio/mpeg" fileSize="99999" duration="600"/>
            </item>
            <item>
                <title>Same URL Enclosures Merge</title>
                <link>https://pod.example.com/ep/2</link>
                <enclosure url="https://cdn.example.com/ep2.mp3" type="audio/mpeg"/>
                <media:content url="https://cdn.example.com/ep2.mp3" fileSize="55555" duration="320"/>
            </item>
        </channel>
        </rss>"#;

        let feed = parse_rss(xml).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Real Podcast"));
        assert_eq!(feed.description.as_deref(), Some("Full show summary wins over subtitle"));
        assert_eq!(items.len(), 2);

        // Item 0: nested <image> isolated; <itunes:summary> beats earlier <itunes:subtitle>;
        // distinct enclosure URLs must NOT mix file_size or duration.
        assert_eq!(items[0].title, "Distinct Enclosures");
        assert_eq!(items[0].url.as_ref().map(Url::as_str), Some("https://pod.example.com/ep/1"));
        assert_eq!(items[0].description, "Full ep summary wins over subtitle");
        assert_eq!(
            items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep1-main.mp3")
        );
        assert_eq!(items[0].enclosure_file_size, None);
        assert_eq!(items[0].duration_secs, None);

        // Item 1: same URL merges missing file_size and duration cleanly.
        assert_eq!(
            items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep2.mp3")
        );
        assert_eq!(items[1].enclosure_mime_type.as_deref(), Some("audio/mpeg"));
        assert_eq!(items[1].enclosure_file_size, Some(55_555));
        assert_eq!(items[1].duration_secs, Some(320));
    }

    #[test]
    fn test_xxe_rejection_and_mrss_relative_thumbnail_base_resolution() {
        let xxe = r#"<!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <rss version="2.0"><channel><title>&xxe;</title></channel></rss>"#;
        assert!(parse_rss(xxe).is_err());

        let cdata_ok = r#"<rss version="2.0"><channel><title>Safe</title><item>
            <title>Post</title><link>https://example.com/1</link>
            <description><![CDATA[<!ENTITY xxe SYSTEM "file:///etc/passwd">]]></description>
        </item></channel></rss>"#;
        let safe_items = parse_rss(cdata_ok).unwrap().items;
        assert_eq!(safe_items.len(), 1);

        let mrss = r#"<?xml version="1.0"?>
        <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/"><channel>
            <title>Media Feed</title>
            <item>
                <title>Clip 1</title>
                <media:group>
                    <media:content url="https://cdn.example.com/clip1.mp4" type="video/mp4"/>
                    <media:thumbnail url="/thumbs/clip1.jpg"/>
                </media:group>
            </item>
        </channel></rss>"#;
        let media_base = Url::parse("https://media.example.com/rss.xml").unwrap();
        let items = parse_rss_feed_batch(mrss, Some(&media_base), false).unwrap().items;
        assert_eq!(
            items[0].url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/clip1.mp4")
        );
        assert_eq!(
            items[0].thumbnail_url.as_deref(),
            Some("https://media.example.com/thumbs/clip1.jpg")
        );
    }

    #[test]
    fn test_title_html_normalization_atom_plain_text_and_entity_decoding() {
        let atom = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title type="html">&lt;span class="b"&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt; &amp;amp; News</title>
          <subtitle>&lt;p&gt;Daily &lt;b&gt;Science&lt;/b&gt; &amp;mdash; updates&lt;/p&gt;</subtitle>
          <entry>
            <id>tag:example.com,2026:1</id>
            <title type="html">&lt;span class="x"&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt; &amp;mdash; &amp;alpha;-synuclein in H&lt;sub&gt;2&lt;/sub&gt;O</title>
            <link rel="alternate" href="https://example.com/1"/>
            <author><name>&lt;b&gt;Ada&lt;/b&gt; &amp;amp; Bob</name></author>
            <summary type="text">Using Vec&lt;T&gt; when x &lt; y &amp; z &gt; w</summary>
          </entry>
          <entry>
            <id>tag:example.com,2026:2</id>
            <title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><p>First</p><p>Second<br/>Line</p></div></title>
            <link rel="alternate" href="https://example.com/2"/>
            <content type="text/plain">Paragraph 1: a &lt; b&#10;&#10;Paragraph 2: Vec&lt;T&gt;</content>
          </entry>
        </feed>"#;

        let feed = parse_rss(atom).unwrap();
        let items = &feed.items;
        assert_eq!(feed.title.as_deref(), Some("Nature & News"));
        assert_eq!(feed.description.as_deref(), Some("Daily Science — updates"));
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "<i>Nature</i> — α-synuclein in H<sub>2</sub>O");
        assert_eq!(items[0].authors, vec!["Ada & Bob"]);
        assert_eq!(
            items[0].content_html.as_deref(),
            Some("<p>Using Vec&lt;T&gt; when x &lt; y &amp; z &gt; w</p>")
        );
        assert_eq!(
            HtmlSanitizer::plain_text_excerpt(items[0].content_html.as_deref().unwrap(), 320),
            "Using Vec<T> when x < y & z > w"
        );
        assert_eq!(items[1].title, "First Second Line");
        assert_eq!(
            items[1].content_html.as_deref(),
            Some("<p>Paragraph 1: a &lt; b</p><p>Paragraph 2: Vec&lt;T&gt;</p>")
        );

        let rss = r#"<?xml version="1.0" encoding="utf-8"?>
        <rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:psc="http://podlove.org/simple-chapters">
          <channel>
            <title>&lt;i&gt;Nature&lt;/i&gt; Briefing</title>
            <description>&lt;p&gt;Top stories in &lt;em&gt;Nature&lt;/em&gt;.&lt;/p&gt;</description>
            <item>
              <title>&lt;span class="j"&gt;&lt;i&gt;Nature&lt;/i&gt;&lt;/span&gt;: &amp;mdash; Review</title>
              <link>https://example.com/rss-1</link>
              <dc:creator>&lt;em&gt;Jane Doe&lt;/em&gt; &amp;amp; Team</dc:creator>
              <psc:chapters version="1.2">
                <psc:chapter start="00:00:00" title="&lt;b&gt;Intro&lt;/b&gt; &amp;mdash; Welcome"/>
              </psc:chapters>
            </item>
            <item>
              <title>Review of &amp;lt;i&amp;gt;Nature&amp;lt;/i&amp;gt;</title>
              <link>https://example.com/rss-2</link>
            </item>
          </channel>
        </rss>"#;

        let rss_feed = parse_rss(rss).unwrap();
        let rss_items = &rss_feed.items;
        assert_eq!(rss_feed.title.as_deref(), Some("Nature Briefing"));
        assert_eq!(rss_feed.description.as_deref(), Some("Top stories in Nature."));
        assert_eq!(rss_items[0].title, "<i>Nature</i>: — Review");
        assert_eq!(rss_items[0].authors, vec!["Jane Doe & Team"]);
        assert_eq!(rss_items[0].chapters[0].title, "Intro — Welcome");
        assert_eq!(rss_items[1].title, "Review of <i>Nature</i>");

        // Atom `type="xhtml"` preserves formatting tags, strips `<script>`, and keeps escaped
        // `&lt;i&gt;foo&lt;/i&gt;` non-active.
        let atom_xhtml = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><script>bad()</script><i>Nature</i> &amp; News</div></title>
          <entry>
            <id>tag:example.com,2026:xhtml-rich</id>
            <title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><script>alert(1)</script><i>Nature</i> &amp; <b>H<sub>2</sub>O</b><sup>+</sup></div></title>
            <link rel="alternate" href="https://example.com/xhtml-rich"/>
          </entry>
          <entry>
            <id>tag:example.com,2026:xhtml-escaped</id>
            <title type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml">Literal &lt;i&gt;foo&lt;/i&gt;</div></title>
            <link rel="alternate" href="https://example.com/xhtml-escaped"/>
          </entry>
        </feed>"#;
        let xh_feed = parse_rss(atom_xhtml).unwrap();
        let xh_items = &xh_feed.items;
        assert_eq!(xh_feed.title.as_deref(), Some("Nature & News"));
        assert_eq!(xh_items[0].title, "<i>Nature</i> & <b>H<sub>2</sub>O</b><sup>+</sup>");
        assert_eq!(xh_items[1].title, "Literal &lt;i&gt;foo&lt;/i&gt;");
        assert_eq!(
            crate::math::render_inline_math_html(&xh_items[1].title),
            "Literal &lt;i&gt;foo&lt;/i&gt;"
        );
    }

    #[test]
    fn test_feed_icon_priority_for_rss_atom_and_podcasts_allows_ico_and_svg() {
        // 1. Non-podcast Atom feed prefers square <icon> (even .ico) over wide <logo> banner
        let atom_ico = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Blog</title>
          <logo>/banner.png</logo>
          <icon>/favicon.ico</icon>
          <entry><title>Post</title><link rel="alternate" href="/post-1"/></entry>
        </feed>"#;
        let base = Url::parse("https://blog.example.com/atom.xml").unwrap();
        let feed_ico = parse_rss_feed_batch(atom_ico, Some(&base), false).unwrap();
        assert_eq!(
            feed_ico.feed_thumbnail_url.as_deref(),
            Some("https://blog.example.com/favicon.ico")
        );

        // 2. Non-podcast RSS prefers <image><url> over <itunes:image>, while podcast prefers <itunes:image>
        let hybrid = r#"<?xml version="1.0" encoding="utf-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Hybrid</title>
            <link>https://hybrid.example.com/</link>
            <image><url>/site-icon.png</url></image>
            <itunes:image href="https://cdn.example.com/pod-cover.jpg"/>
          </channel>
        </rss>"#;
        let hybrid_url = Url::parse("https://hybrid.example.com/rss.xml").unwrap();
        let as_rss = parse_rss_feed_batch(hybrid, Some(&hybrid_url), false).unwrap();
        assert_eq!(
            as_rss.feed_thumbnail_url.as_deref(),
            Some("https://hybrid.example.com/site-icon.png")
        );
        let as_pod = parse_rss_feed_batch(hybrid, Some(&hybrid_url), true).unwrap();
        assert_eq!(
            as_pod.feed_thumbnail_url.as_deref(),
            Some("https://cdn.example.com/pod-cover.jpg")
        );

        // 3. When <icon> is .svg and <logo> is raster .png, raster is preferred; SVG-only is still captured
        let svg_plus_raster = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Mixed</title>
          <icon>https://mixed.example.com/mark.svg</icon>
          <logo>https://mixed.example.com/mark.png</logo>
        </feed>"#;
        let mixed = parse_rss_feed_batch(svg_plus_raster, None, false).unwrap();
        assert_eq!(mixed.feed_thumbnail_url.as_deref(), Some("https://mixed.example.com/mark.png"));

        let svg_only = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Vector Blog</title>
          <icon>/brand.svg</icon>
        </feed>"#;
        let vec_feed = parse_rss_feed_batch(svg_only, Some(&base), false).unwrap();
        assert_eq!(
            vec_feed.feed_thumbnail_url.as_deref(),
            Some("https://blog.example.com/brand.svg")
        );
    }

    #[test]
    fn test_podcast_shared_homepage_item_links_prefer_distinct_permalink_or_enclosure() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Shared Link Show</title>
            <link>https://show.example.com/</link>
            <item>
              <title>Ep 1 (non-permalink guid + shared site_url link)</title>
              <guid isPermaLink="false">ep-guid-1</guid>
              <link>https://show.example.com/</link>
              <enclosure url="https://cdn.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
              <title>Ep 2 (distinct guid permalink + shared link)</title>
              <guid isPermaLink="true">https://show.example.com/episodes/2</guid>
              <link>https://show.example.com/</link>
              <enclosure url="https://cdn.example.com/ep2.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
              <title>Ep 3 (repeated non-homepage link + video enclosure)</title>
              <guid isPermaLink="false">ep-guid-3</guid>
              <link>https://show.example.com/all-episodes</link>
              <enclosure url="https://cdn.example.com/ep3.mp4" length="2000" type="video/mp4"/>
            </item>
            <item>
              <title>Ep 4 (same repeated non-homepage link + no enclosure -> fallback)</title>
              <guid isPermaLink="false">ep-guid-4</guid>
              <link>https://show.example.com/all-episodes</link>
            </item>
          </channel>
        </rss>"#;
        let feed_url = Url::parse("https://show.example.com/feed.xml").unwrap();
        let items = parse_rss_feed_batch(xml, Some(&feed_url), true).unwrap().items;
        assert_eq!(items.len(), 4);
        assert_eq!(items[0].url.as_ref().map(Url::as_str), Some("https://cdn.example.com/ep1.mp3"));
        assert_eq!(
            items[1].url.as_ref().map(Url::as_str),
            Some("https://show.example.com/episodes/2")
        );
        assert_eq!(items[2].url.as_ref().map(Url::as_str), Some("https://cdn.example.com/ep3.mp4"));
        assert_eq!(
            items[3].url.as_ref().map(Url::as_str),
            Some("https://show.example.com/all-episodes")
        );
        assert!(!items[0].has_shared_url);
        assert!(!items[1].has_shared_url);
        assert!(!items[2].has_shared_url);
        assert!(items[3].has_shared_url);
    }

    #[test]
    fn test_shared_link_detection_handles_duplicate_same_guid_and_shared_guid_permalink() {
        // 1. Two duplicate RSS items with identical GUID and identical link must NOT mark the link shared.
        let dup_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Dup Feed</title>
            <link>https://dup.example.com/</link>
            <item>
              <title>Ep 1</title>
              <guid isPermaLink="false">same-guid-1</guid>
              <link>https://dup.example.com/ep/1</link>
              <enclosure url="https://cdn.dup.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
              <title>Ep 1 Duplicate</title>
              <guid isPermaLink="false">same-guid-1</guid>
              <link>https://dup.example.com/ep/1</link>
              <enclosure url="https://cdn.dup.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
            </item>
          </channel>
        </rss>"#;
        let dup_feed_url = Url::parse("https://dup.example.com/feed.xml").unwrap();
        let dup_items = parse_rss_feed_batch(dup_xml, Some(&dup_feed_url), true).unwrap().items;
        assert_eq!(dup_items.len(), 2);
        assert_eq!(
            dup_items[0].url.as_ref().map(Url::as_str),
            Some("https://dup.example.com/ep/1")
        );
        assert!(!dup_items[0].has_shared_url);

        // 2. When `<link>` is absent and `<guid isPermaLink="true">` points at the shared channel
        //    homepage, prefer the audio enclosure URL over the shared guid permalink.
        let linkless_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Shared Guid Permalink Show</title>
            <link>https://perm.example.com/</link>
            <item>
              <title>Ep With Audio</title>
              <guid isPermaLink="true">https://perm.example.com/</guid>
              <enclosure url="https://cdn.perm.example.com/ep1.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
              <title>Ep Without Audio</title>
              <guid isPermaLink="true">https://perm.example.com/</guid>
            </item>
          </channel>
        </rss>"#;
        let perm_feed_url = Url::parse("https://perm.example.com/feed.xml").unwrap();
        let perm_items =
            parse_rss_feed_batch(linkless_xml, Some(&perm_feed_url), true).unwrap().items;
        assert_eq!(perm_items.len(), 2);
        assert_eq!(
            perm_items[0].url.as_ref().map(Url::as_str),
            Some("https://cdn.perm.example.com/ep1.mp3")
        );
        assert!(!perm_items[0].has_shared_url);
        assert_eq!(perm_items[1].url.as_ref().map(Url::as_str), Some("https://perm.example.com/"));
        assert!(perm_items[1].has_shared_url);
    }

    #[test]
    fn test_podcast_auto_detection_positive_fixtures() {
        // 1. Realistic Blubrry PowerPress podcast feed parsed with is_podcast = false -> Podcast!
        let blubrry_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:podcast="https://podcastindex.org/namespace/1.0"
             xmlns:content="http://purl.org/rss/1.0/modules/content/">
          <channel>
            <title>Very Short Introductions Podcast</title>
            <link>https://oxfordacademic.blubrry.net/</link>
            <description>Concise introductions to big topics.</description>
            <image><url>https://oxfordacademic.blubrry.net/wp-icon.png</url></image>
            <itunes:author>Oxford University Press</itunes:author>
            <itunes:explicit>false</itunes:explicit>
            <itunes:type>episodic</itunes:type>
            <itunes:owner>
              <itunes:name>Oxford Academic</itunes:name>
              <itunes:email>podcast@example.com</itunes:email>
            </itunes:owner>
            <itunes:image href="https://oxfordacademic.blubrry.net/vsi-cover.jpg"/>
            <itunes:category text="Education">
              <itunes:category text="Courses"/>
            </itunes:category>
            <podcast:locked>yes</podcast:locked>
            <podcast:guid>917393e3-1b1e-5cef-ace4-edaa54e1f810</podcast:guid>
            <item>
              <title>Quantum Theory</title>
              <link>https://oxfordacademic.blubrry.net/2026/01/quantum-theory/</link>
              <guid isPermaLink="false">https://oxfordacademic.blubrry.net/?p=101</guid>
              <description>An introduction to quantum mechanics.</description>
              <enclosure url="https://media.blubrry.com/vsi/ep101.mp3" length="24000000" type="audio/mpeg"/>
              <itunes:duration>18:45</itunes:duration>
              <itunes:episode>101</itunes:episode>
            </item>
          </channel>
        </rss>"#;
        let blubrry = parse_rss(blubrry_xml).unwrap();
        assert_eq!(blubrry.resolved_feed_type, FeedType::Podcast);
        assert_eq!(
            blubrry.feed_thumbnail_url.as_deref(),
            Some("https://oxfordacademic.blubrry.net/vsi-cover.jpg"),
            "auto-detected podcast must prefer <itunes:image> over <image><url>"
        );
        assert_eq!(blubrry.items.len(), 1);
        assert_eq!(
            blubrry.items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://media.blubrry.com/vsi/ep101.mp3")
        );
        assert_eq!(blubrry.items[0].duration_secs, Some(18 * 60 + 45));
        assert_eq!(blubrry.items[0].authors, vec!["Oxford University Press"]);

        // 2. Brand-new podcast with strong podcast channel metadata and 0 episodes -> Podcast!
        let brand_new_empty_pod = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:podcast="https://podcastindex.org/namespace/1.0">
          <channel>
            <title>Upcoming Show</title>
            <link>https://upcoming.example.com/</link>
            <itunes:category text="Technology"/>
            <itunes:explicit>false</itunes:explicit>
            <itunes:owner><itunes:name>Host</itunes:name></itunes:owner>
            <itunes:image href="https://upcoming.example.com/art.jpg"/>
            <podcast:guid>11111111-2222-3333-4444-555555555555</podcast:guid>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(brand_new_empty_pod).unwrap().resolved_feed_type, FeedType::Podcast);

        // 3. Brand-new podcast with 1 episode -> Podcast!
        let one_ep_pod = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Pilot Episode Pod</title>
            <link>https://pilot.example.com/</link>
            <itunes:category text="Science"/>
            <item>
              <title>Trailer</title>
              <link>https://pilot.example.com/trailer</link>
              <enclosure url="https://cdn.pilot.example.com/trailer.mp3" length="5000000" type="audio/mpeg"/>
              <itunes:duration>03:10</itunes:duration>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(one_ep_pod).unwrap().resolved_feed_type, FeedType::Podcast);
    }

    #[test]
    fn test_podcast_auto_detection_video_bare_audio_and_atom_fixtures() {
        // Video podcast (iTunes channel metadata + video enclosures) -> Podcast!
        let video_pod = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Video Pod</title>
            <link>https://videopod.example.com/</link>
            <itunes:category text="Technology"/>
            <item>
              <title>Ep 1</title>
              <link>https://videopod.example.com/1</link>
              <enclosure url="https://cdn.videopod.example.com/1.mp4" length="50000000" type="video/mp4"/>
              <itunes:duration>25:00</itunes:duration>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(video_pod).unwrap().resolved_feed_type, FeedType::Podcast);

        // 5. Bare 2-item audio-only RSS podcast (no iTunes/Podcasting 2.0 tags) -> Podcast!
        let bare_audio_pod = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Minimal Audio Feed</title>
            <link>https://audio.example.com/</link>
            <item>
              <title>Ep 1</title>
              <link>https://audio.example.com/1</link>
              <enclosure url="https://cdn.audio.example.com/1.mp3" length="1000000" type="audio/mpeg"/>
            </item>
            <item>
              <title>Ep 2</title>
              <link>https://audio.example.com/2</link>
              <enclosure url="https://cdn.audio.example.com/2.mp3" length="1000000" type="audio/mpeg"/>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(bare_audio_pod).unwrap().resolved_feed_type, FeedType::Podcast);

        // 6. Atom feed with audio enclosures + podcast metadata -> Podcast!
        let atom_pod = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom"
              xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <title>Atom Podcast</title>
          <link rel="alternate" href="https://atompod.example.com/"/>
          <itunes:author>Host</itunes:author>
          <entry>
            <id>ep-1</id>
            <title>Ep 1</title>
            <link rel="enclosure" href="https://cdn.atompod.example.com/1.mp3" type="audio/mpeg"/>
          </entry>
        </feed>"#;
        assert_eq!(parse_rss(atom_pod).unwrap().resolved_feed_type, FeedType::Podcast);
    }

    #[test]
    fn test_podcast_auto_detection_negative_fixtures() {
        // 1. NEGATIVE: Text blog with 10 articles where 1 article embeds an .mp3 enclosure -> Rss!
        let mut blog_with_one_mp3 = String::from(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Essays Newsletter</title>
                <link>https://essays.example.com/</link>
                <itunes:image href="https://essays.example.com/logo.png"/>
                <item>
                  <title>Narrated Essay 1</title>
                  <link>https://essays.example.com/1</link>
                  <enclosure url="https://cdn.essays.example.com/1.mp3" length="1000000" type="audio/mpeg"/>
                  <itunes:duration>10:00</itunes:duration>
                </item>"#,
        );
        for idx in 2..=10 {
            use std::fmt::Write as _;
            let _ = write!(
                blog_with_one_mp3,
                "<item><title>Essay {idx}</title><link>https://essays.example.com/{idx}</link><description>Text post {idx}</description></item>"
            );
        }
        blog_with_one_mp3.push_str("</channel></rss>");
        assert_eq!(parse_rss(&blog_with_one_mp3).unwrap().resolved_feed_type, FeedType::Rss);

        // 2. NEGATIVE: WordPress site with generic <itunes:image> and text posts (0 audio) -> Rss!
        let wp_itunes_img_blog = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>WordPress Blog</title>
            <link>https://wp.example.com/</link>
            <itunes:image href="https://wp.example.com/logo.png"/>
            <item><title>Post 1</title><link>https://wp.example.com/1</link></item>
            <item><title>Post 2</title><link>https://wp.example.com/2</link></item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(wp_itunes_img_blog).unwrap().resolved_feed_type, FeedType::Rss);

        // 3. NEGATIVE: Regular Atom news feed (even with <source> containing itunes tags) -> Rss!
        let atom_news = r#"<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom"
              xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <title>Tech News</title>
          <link rel="alternate" href="https://news.example.com/"/>
          <entry>
            <id>tag:news.example.com,2026:1</id>
            <title>Breaking Story</title>
            <link rel="alternate" href="https://news.example.com/1"/>
            <source>
              <itunes:category text="News"/>
              <itunes:owner><itunes:name>Origin</itunes:name></itunes:owner>
            </source>
          </entry>
        </feed>"#;
        assert_eq!(parse_rss(atom_news).unwrap().resolved_feed_type, FeedType::Rss);
    }

    #[test]
    fn test_podcast_auto_detection_negative_media_and_powerpress_blog_fixtures() {
        // Plain video MediaRSS feed (no iTunes/podcast tags) -> Rss!
        let plain_video_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/">
          <channel>
            <title>Video Clips</title>
            <link>https://clips.example.com/</link>
            <item>
              <title>Clip 1</title>
              <link>https://clips.example.com/1</link>
              <media:content url="https://cdn.clips.example.com/1.mp4" type="video/mp4"/>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(plain_video_rss).unwrap().resolved_feed_type, FeedType::Rss);

        // 5. NEGATIVE: RSS with image enclosures (`image/jpeg`) -> Rss!
        let image_enclosure_rss = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>Photo Blog</title>
            <link>https://photos.example.com/</link>
            <item>
              <title>Photo 1</title>
              <link>https://photos.example.com/1</link>
              <enclosure url="https://cdn.photos.example.com/1.jpg" length="50000" type="image/jpeg"/>
            </item>
            <item>
              <title>Photo 2</title>
              <link>https://photos.example.com/2</link>
              <enclosure url="https://cdn.photos.example.com/2.jpg" length="50000" type="image/jpeg"/>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(image_enclosure_rss).unwrap().resolved_feed_type, FeedType::Rss);

        // 6. NEGATIVE: WordPress blog with PowerPress channel tags but 0 audio or 1/10 audio -> Rss!
        let wp_powerpress_zero_audio = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Main Blog Feed</title>
            <link>https://wp-blog.example.com/</link>
            <itunes:category text="Education"/>
            <itunes:owner><itunes:name>Org</itunes:name></itunes:owner>
            <item><title>Post 1</title><link>https://wp-blog.example.com/1</link></item>
            <item><title>Post 2</title><link>https://wp-blog.example.com/2</link></item>
            <item><title>Post 3</title><link>https://wp-blog.example.com/3</link></item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(wp_powerpress_zero_audio).unwrap().resolved_feed_type, FeedType::Rss);

        let mut wp_powerpress_one_of_ten = String::from(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Main Blog Feed</title>
                <link>https://wp-blog.example.com/</link>
                <itunes:category text="Education"/>
                <itunes:owner><itunes:name>Org</itunes:name></itunes:owner>
                <item>
                  <title>Audio Post</title>
                  <link>https://wp-blog.example.com/1</link>
                  <enclosure url="https://cdn.wp-blog.example.com/1.mp3" length="100000" type="audio/mpeg"/>
                </item>"#,
        );
        for idx in 2..=10 {
            use std::fmt::Write as _;
            let _ = write!(
                wp_powerpress_one_of_ten,
                "<item><title>Post {idx}</title><link>https://wp-blog.example.com/{idx}</link></item>"
            );
        }
        wp_powerpress_one_of_ten.push_str("</channel></rss>");
        assert_eq!(parse_rss(&wp_powerpress_one_of_ten).unwrap().resolved_feed_type, FeedType::Rss);
    }

    #[test]
    fn test_itunes_new_feed_url_capture_ssrf_blocking_and_scope_isolation() {
        let migrated_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Migrated Show</title>
            <link>https://old.example.com/</link>
            <itunes:new-feed-url>  https://feeds.example.com/show.xml?token=1&amp;v=2  </itunes:new-feed-url>
            <item>
              <title>Ep 1</title>
              <link>https://old.example.com/ep1</link>
              <enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="123456"/>
            </item>
          </channel>
        </rss>"#;
        let migrated = parse_rss(migrated_xml).unwrap();
        assert_eq!(migrated.resolved_feed_type, FeedType::Podcast);
        assert_eq!(
            migrated.new_feed_url.as_deref(),
            Some("https://feeds.example.com/show.xml?token=1&v=2")
        );

        // Subscription wrappers in <itunes:new-feed-url> unwrap cleanly when targeting a public host
        let wrapped_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Wrapped Redirect</title>
            <itunes:new-feed-url>pcast://new.example.com/podcast.xml</itunes:new-feed-url>
          </channel>
        </rss>"#;
        assert_eq!(
            parse_rss(wrapped_xml).unwrap().new_feed_url.as_deref(),
            Some("https://new.example.com/podcast.xml")
        );

        // SSRF, credentialed, non-HTTP(S), relative, and bare subscribeonandroid URLs MUST yield None
        for blocked in [
            "http://127.0.0.1/evil",
            "http://localhost:8080/feed.xml",
            "http://169.254.169.254/latest/meta-data",
            "http://100.64.0.1/feed.xml",
            "https://nas.tail123.ts.net/feed.xml",
            "https://user:pass@example.com/feed.xml",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "ftp://example.com/feed.xml",
            "/relative/new-feed.xml",
            "https://subscribeonandroid.com/",
            "https://subscribeonandroid.com/about",
            "https://subscribeonandroid.com/127.0.0.1/evil.xml",
            "https://podcasts.google.com/feed/",
            "https://podcasts.google.com/feed/!!!",
            "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9ldmlsLnhtbA",
            "pcast://127.0.0.1/evil.xml",
        ] {
            let xml = format!(
                r#"<?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
                  <channel>
                    <title>Hostile</title>
                    <itunes:new-feed-url>{blocked}</itunes:new-feed-url>
                  </channel>
                </rss>"#
            );
            assert_eq!(
                parse_rss(&xml).unwrap().new_feed_url,
                None,
                "expected None for blocked new-feed-url: {blocked}"
            );
        }

        // Must be ignored inside <item>, <source>, and <podcast:liveItem>
        let scoped_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:podcast="https://podcastindex.org/namespace/1.0">
          <channel>
            <title>Scoped Feed</title>
            <podcast:liveItem status="live">
              <itunes:new-feed-url>https://evil.example.com/live.xml</itunes:new-feed-url>
            </podcast:liveItem>
            <source>
              <itunes:new-feed-url>https://evil.example.com/source.xml</itunes:new-feed-url>
            </source>
            <item>
              <title>Ep 1</title>
              <itunes:new-feed-url>https://evil.example.com/item.xml</itunes:new-feed-url>
              <link>https://scoped.example.com/ep1</link>
            </item>
          </channel>
        </rss>"#;
        assert_eq!(parse_rss(scoped_xml).unwrap().new_feed_url, None);
    }

    #[test]
    fn test_episode_itunes_image_beats_media_thumbnail_and_falls_back_when_invalid() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:media="http://search.yahoo.com/mrss/">
          <channel>
            <title>Art Priority Show</title>
            <link>https://pod.example.com/</link>
            <itunes:category text="Technology"/>
            <itunes:image href="https://cdn.example.com/show.jpg"/>
            <item>
              <title>Ep With Both Itunes And Media Thumbnail</title>
              <link>https://pod.example.com/ep1</link>
              <media:thumbnail url="https://cdn.example.com/tiny-thumb.jpg"/>
              <media:content url="https://cdn.example.com/inline.png" type="image/png"/>
              <itunes:image href="https://cdn.example.com/ep1-highres.jpg"/>
              <enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="20000000"/>
            </item>
            <item>
              <title>Ep With SSRF Itunes Image Falls Back To Media Thumbnail</title>
              <link>https://pod.example.com/ep2</link>
              <itunes:image href="http://127.0.0.1/private.jpg"/>
              <media:thumbnail url="https://cdn.example.com/ep2-thumb.jpg"/>
              <enclosure url="https://cdn.example.com/ep2.mp3" type="audio/mpeg" length="20000000"/>
            </item>
          </channel>
        </rss>"#;
        let feed = parse_rss(xml).unwrap();
        assert_eq!(feed.resolved_feed_type, FeedType::Podcast);
        assert_eq!(
            feed.items[0].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/ep1-highres.jpg")
        );
        assert_eq!(
            feed.items[1].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/ep2-thumb.jpg")
        );
    }

    #[test]
    fn test_multi_enclosure_selection_ranks_format_quality_and_ties_deterministically() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Multi Enclosure Show</title>
            <link>https://multi.example.com/</link>
            <itunes:category text="Technology"/>
            <item>
              <title>Preview Clip Followed By Full MP3</title>
              <link>https://multi.example.com/ep1</link>
              <enclosure url="https://cdn.example.com/ep1-preview.mp3" type="audio/mpeg" length="450000"/>
              <enclosure url="https://cdn.example.com/ep1-full.mp3" type="audio/mpeg" length="48000000"/>
            </item>
            <item>
              <title>Obscure Format And Ogg Followed By Standard MP3</title>
              <link>https://multi.example.com/ep2</link>
              <enclosure url="https://cdn.example.com/ep2.wma" type="audio/x-ms-wma" length="80000000"/>
              <enclosure url="https://cdn.example.com/ep2.ogg" type="audio/ogg; codecs=opus" length="30000000"/>
              <enclosure url="https://cdn.example.com/ep2.mp3" type="audio/mpeg" length="25000000"/>
            </item>
            <item>
              <title>Equal Priority And Length Keeps First Seen</title>
              <link>https://multi.example.com/ep3</link>
              <enclosure url="https://cdn.example.com/ep3.m4a" type="audio/mp4" length="20000000"/>
              <enclosure url="https://cdn.example.com/ep3.mp3" type="audio/mpeg" length="20000000"/>
            </item>
            <item>
              <title>Image Enclosure Plus Audio Enclosure</title>
              <link>https://multi.example.com/ep4</link>
              <enclosure url="https://cdn.example.com/ep4-cover.jpg" type="image/jpeg" length="250000"/>
              <enclosure url="https://cdn.example.com/ep4.mp3" type="audio/mpeg" length="35000000"/>
            </item>
          </channel>
        </rss>"#;
        let feed = parse_rss(xml).unwrap();
        assert_eq!(feed.items.len(), 4);

        // 1. Full MP3 beats tiny preview clip
        assert_eq!(
            feed.items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep1-full.mp3")
        );
        assert_eq!(feed.items[0].enclosure_file_size, Some(48_000_000));

        // 2. Standard MP3 beats obscure WMA and Ogg
        assert_eq!(
            feed.items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep2.mp3")
        );
        assert_eq!(feed.items[1].enclosure_mime_type.as_deref(), Some("audio/mpeg"));

        // 3. Equal tier + equal size preserves first-seen deterministically
        assert_eq!(
            feed.items[2].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep3.m4a")
        );
        assert_eq!(feed.items[2].enclosure_mime_type.as_deref(), Some("audio/mp4"));

        // 4. Image enclosure populates thumbnail while audio enclosure populates audio_url
        assert_eq!(
            feed.items[3].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/ep4.mp3")
        );
        assert_eq!(
            feed.items[3].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/ep4-cover.jpg")
        );
    }

    #[test]
    fn test_itunes_new_feed_url_cdata_self_suppression_fragment_and_length_bounds() {
        // 1. CDATA + fragment stripping + subscribeonandroid valid unwrap
        let cdata_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>CDATA Redirect</title>
            <itunes:new-feed-url><![CDATA[https://subscribeonandroid.com/new.example.com/show.xml#frag]]></itunes:new-feed-url>
          </channel>
        </rss>"#;
        let current = Url::parse("https://old.example.com/show.xml").unwrap();
        let parsed = parse_rss_feed_batch(cdata_xml, Some(&current), true).unwrap();
        assert_eq!(parsed.new_feed_url.as_deref(), Some("https://new.example.com/show.xml"));

        // 2. Self-referential <itunes:new-feed-url> (same canonical URL, case/default-port/fragment variants) -> None
        let self_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Self Redirect</title>
            <itunes:new-feed-url>HTTPS://OLD.EXAMPLE.COM:443/show.xml#top</itunes:new-feed-url>
          </channel>
        </rss>"#;
        assert_eq!(
            parse_rss_feed_batch(self_xml, Some(&current), true).unwrap().new_feed_url,
            None
        );

        // 3. Genuine http:// -> https:// migration is preserved!
        let http_current = Url::parse("http://old.example.com/show.xml").unwrap();
        assert_eq!(
            parse_rss_feed_batch(self_xml, Some(&http_current), true)
                .unwrap()
                .new_feed_url
                .as_deref(),
            Some("https://old.example.com/show.xml")
        );

        // 4. Overlong URL (> MAX_SYNC_URL_LEN) yields None
        let too_long = format!("https://new.example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        let long_xml = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel><title>Long</title><itunes:new-feed-url>{too_long}</itunes:new-feed-url></channel>
            </rss>"#
        );
        assert_eq!(parse_rss(&long_xml).unwrap().new_feed_url, None);
    }

    #[test]
    fn test_enclosure_priority_guards_primary_duration_legacy_mime_ssrf_and_non_podcast_art() {
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:media="http://search.yahoo.com/mrss/">
          <channel>
            <title>Edge Cases</title>
            <link>https://edge.example.com/</link>
            <item>
              <title>Primary Enclosure Never Hijacked By Media Content</title>
              <link>https://edge.example.com/1</link>
              <enclosure url="https://cdn.example.com/canonical.ogg" type="audio/ogg" length="15000000"/>
              <media:content url="https://cdn.example.com/promo.mp3" type="audio/mpeg" fileSize="50000000" duration="3600"/>
            </item>
            <item>
              <title>Duration Beats Larger File Size And Legacy X-MP3 Supported</title>
              <link>https://edge.example.com/2</link>
              <media:content url="https://cdn.example.com/trailer-hq.mp3" type="audio/x-mp3" fileSize="60000000" duration="300"/>
              <media:content url="https://cdn.example.com/full-ep.mp3" type="audio/x-custom" fileSize="35000000" duration="2400"/>
            </item>
            <item>
              <title>SSRF Enclosure Dropped And MIME Overrides Misleading Extension</title>
              <link>https://edge.example.com/3</link>
              <enclosure url="http://127.0.0.1/private.mp3" type="audio/mpeg" length="99000000"/>
              <enclosure url="https://cdn.example.com/not-audio.mp3" type="video/mp4" length="25000000"/>
              <enclosure url="https://cdn.example.com/thumb.mp3" type="image/jpeg" length="50000"/>
              <enclosure url="https://cdn.example.com/real.mp3" type="audio/x-mpeg-3" length="10000000"/>
            </item>
          </channel>
        </rss>"#;
        let feed = parse_rss_feed_batch(xml, None, true).unwrap();
        assert_eq!(feed.items.len(), 3);

        // 1. Canonical <enclosure> beats <media:content> even when media:content has higher format/size
        assert_eq!(
            feed.items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/canonical.ogg")
        );

        // 2. Both media:content -> audio/x-custom with .mp3 extension scores tier 4 like audio/x-mp3,
        //    and 2400s full episode beats 300s high-bitrate trailer despite smaller byte size
        assert_eq!(
            feed.items[1].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/full-ep.mp3")
        );
        assert_eq!(feed.items[1].duration_secs, Some(2_400));

        // 3. SSRF mp3 dropped; video/mp4 with .mp3 extension goes to video_url; image/jpeg with .mp3
        //    extension goes to thumbnail_url; audio/x-mpeg-3 goes to audio_url
        assert_eq!(
            feed.items[2].audio_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/real.mp3")
        );
        assert_eq!(
            feed.items[2].video_url.as_ref().map(Url::as_str),
            Some("https://cdn.example.com/not-audio.mp3")
        );
        assert_eq!(
            feed.items[2].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/thumb.mp3")
        );

        // 4. Non-podcast pure text article keeps <media:thumbnail> ahead of <itunes:image>,
        //    and falls back to <itunes:image> when no <media:thumbnail> exists
        let text_blog_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:media="http://search.yahoo.com/mrss/">
          <channel>
            <title>Text Blog</title>
            <link>https://blog.example.com/</link>
            <item>
              <title>Essay With Both</title>
              <link>https://blog.example.com/1</link>
              <media:thumbnail url="https://cdn.example.com/article-hero.jpg"/>
              <itunes:image href="https://cdn.example.com/generic-itunes.jpg"/>
            </item>
            <item>
              <title>Essay With Only Itunes Image</title>
              <link>https://blog.example.com/2</link>
              <itunes:image href="https://cdn.example.com/fallback-itunes.jpg"/>
            </item>
          </channel>
        </rss>"#;
        let text_blog = parse_rss(text_blog_xml).unwrap();
        assert_eq!(text_blog.resolved_feed_type, FeedType::Rss);
        assert_eq!(
            text_blog.items[0].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/article-hero.jpg")
        );
        assert_eq!(
            text_blog.items[1].thumbnail_url.as_deref(),
            Some("https://cdn.example.com/fallback-itunes.jpg")
        );
    }
}
