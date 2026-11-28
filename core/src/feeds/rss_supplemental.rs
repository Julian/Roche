use std::collections::{HashMap, VecDeque};

use quick_xml::{
    Reader,
    events::{BytesStart, Event},
};
use url::Url;

use super::{MAX_PARSED_FEED_ENTRIES, rss::RssParser};
use crate::{
    media_urls::is_direct_audio_url,
    url_guard::{parse_public_url, validate_public_url},
    xml_util,
};

#[derive(Debug, Default, Clone)]
pub(super) struct SupplementalEntryMeta {
    pub(super) entry_id: Option<String>,
    pub(super) entry_link: Option<String>,
    pub(super) enclosure_url: Option<Url>,
    pub(super) duration_secs: Option<i64>,
    pub(super) itunes_image_url: Option<String>,
    pub(super) itunes_author: Option<String>,
}

#[derive(Debug, Default)]
pub(super) struct SupplementalFeedMeta {
    pub(super) feed_image_url: Option<String>,
    pub(super) feed_author: Option<String>,
    pub(super) entries: Vec<SupplementalEntryMeta>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveSupplementalTag {
    EntryId,
    EntryLink,
    Duration,
    ItunesAuthor,
    ChannelImageUrl,
}

impl ActiveSupplementalTag {
    fn matches_end_tag(self, raw_name: &str) -> bool {
        match self {
            Self::EntryId => is_entry_id_tag(raw_name),
            Self::EntryLink => is_link_tag(raw_name),
            Self::Duration => is_itunes_duration(raw_name),
            Self::ItunesAuthor => is_itunes_author(raw_name),
            Self::ChannelImageUrl => raw_name.eq_ignore_ascii_case("url"),
        }
    }
}

#[derive(Debug, Default)]
struct SupplementalXmlState {
    meta: SupplementalFeedMeta,
    current_entry: Option<SupplementalEntryMeta>,
    source_depth: usize,
    entry_child_depth: usize,
    current_entry_has_alt_link: bool,
    in_channel_image: bool,
    active_tag: Option<ActiveSupplementalTag>,
    text_buf: String,
    entry_limit_reached: bool,
}

impl SupplementalXmlState {
    fn push_entry(&mut self, entry: SupplementalEntryMeta) {
        if self.meta.entries.len() < MAX_PARSED_FEED_ENTRIES {
            self.meta.entries.push(entry);
        }
        if self.meta.entries.len() >= MAX_PARSED_FEED_ENTRIES {
            self.entry_limit_reached = true;
        }
    }

    fn begin_text_tag(&mut self, tag: ActiveSupplementalTag) {
        self.active_tag = Some(tag);
        self.text_buf.clear();
    }

    fn handle_open_tag(&mut self, tag: &BytesStart<'_>, is_empty: bool) {
        if self.entry_limit_reached {
            return;
        }
        let qname = tag.name();
        let raw_name = qname.as_ref();
        if is_source_tag(raw_name) {
            if !is_empty {
                self.source_depth += 1;
                self.active_tag = None;
            }
            return;
        }
        if self.source_depth > 0 {
            return;
        }

        if is_entry_tag(raw_name) {
            if let Some(unfinished) = self.current_entry.take() {
                self.push_entry(unfinished);
                if self.entry_limit_reached {
                    self.active_tag = None;
                    return;
                }
            }
            if is_empty {
                self.push_entry(SupplementalEntryMeta::default());
            } else {
                let mut next_entry = SupplementalEntryMeta::default();
                if (raw_name.eq_ignore_ascii_case("item")
                    || raw_name.eq_ignore_ascii_case("rdf:item"))
                    && let Some(about) = extract_attr(tag, "rdf:about")
                {
                    next_entry.entry_id = normalize_entry_id(&about);
                }
                self.current_entry = Some(next_entry);
            }
            self.entry_child_depth = 0;
            self.current_entry_has_alt_link = false;
            self.active_tag = None;
            return;
        }

        let is_direct_entry_child = self.current_entry.is_some() && self.entry_child_depth == 0;
        if !is_empty && self.current_entry.is_some() {
            self.entry_child_depth += 1;
        }

        let local = local_tag_name(raw_name);
        if local.eq_ignore_ascii_case("enclosure")
            || (local.eq_ignore_ascii_case("link") && is_enclosure_link(tag))
        {
            if let Some(ref mut entry) = self.current_entry
                && entry.enclosure_url.is_none()
            {
                entry.enclosure_url = inspect_enclosure_tag(tag);
            }
        } else if is_direct_entry_child
            && is_link_tag(raw_name)
            && let Some(ref mut entry) = self.current_entry
        {
            if let Some(href) = extract_attr(tag, "href") {
                record_atom_entry_link(entry, &mut self.current_entry_has_alt_link, tag, &href);
            } else if !is_empty && entry.entry_link.is_none() {
                self.begin_text_tag(ActiveSupplementalTag::EntryLink);
            }
        } else if !is_empty
            && is_direct_entry_child
            && is_entry_id_tag(raw_name)
            && self.current_entry.as_ref().is_some_and(|e| e.entry_id.is_none())
        {
            self.begin_text_tag(ActiveSupplementalTag::EntryId);
        } else if is_itunes_image(raw_name) {
            if let Some(href) = extract_attr(tag, "href") {
                if let Some(ref mut entry) = self.current_entry {
                    if entry.itunes_image_url.is_none() {
                        entry.itunes_image_url = Some(href);
                    }
                } else if self.meta.feed_image_url.is_none() {
                    self.meta.feed_image_url = Some(href);
                }
            }
        } else if !is_empty {
            self.handle_non_empty_text_or_container_tag(raw_name);
        }
    }

    fn handle_non_empty_text_or_container_tag(&mut self, raw_name: &str) {
        if self.current_entry.is_none() && raw_name.eq_ignore_ascii_case("image") {
            self.in_channel_image = true;
        } else if self.in_channel_image
            && self.current_entry.is_none()
            && raw_name.eq_ignore_ascii_case("url")
        {
            self.begin_text_tag(ActiveSupplementalTag::ChannelImageUrl);
        } else if is_itunes_duration(raw_name) && self.current_entry.is_some() {
            self.begin_text_tag(ActiveSupplementalTag::Duration);
        } else if is_itunes_author(raw_name) {
            self.begin_text_tag(ActiveSupplementalTag::ItunesAuthor);
        }
    }

    fn handle_end_tag(&mut self, raw_name: &str) {
        if is_source_tag(raw_name) {
            self.source_depth = self.source_depth.saturating_sub(1);
            return;
        }
        if self.source_depth > 0 {
            return;
        }
        if is_entry_tag(raw_name) {
            if let Some(finished) = self.current_entry.take() {
                self.push_entry(finished);
            }
            self.entry_child_depth = 0;
            self.current_entry_has_alt_link = false;
            self.active_tag = None;
            return;
        }

        if self.current_entry.is_some() {
            self.entry_child_depth = self.entry_child_depth.saturating_sub(1);
        }
        if raw_name.eq_ignore_ascii_case("image") && self.current_entry.is_none() {
            self.in_channel_image = false;
            if self.active_tag == Some(ActiveSupplementalTag::ChannelImageUrl) {
                self.active_tag = None;
            }
        } else if self.active_tag.is_some_and(|tag| tag.matches_end_tag(raw_name))
            && let Some(tag) = self.active_tag.take()
        {
            self.commit_active_text(tag);
        }
    }

    fn commit_active_text(&mut self, tag: ActiveSupplementalTag) {
        let val = self.text_buf.trim();
        if val.is_empty() {
            return;
        }
        match tag {
            ActiveSupplementalTag::EntryId => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.entry_id.is_none()
                {
                    entry.entry_id = normalize_entry_id(val);
                }
            }
            ActiveSupplementalTag::EntryLink => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.entry_link.is_none()
                {
                    entry.entry_link = Some(val.to_owned());
                }
            }
            ActiveSupplementalTag::Duration => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.duration_secs.is_none()
                {
                    entry.duration_secs = RssParser::parse_duration_seconds(val);
                }
            }
            ActiveSupplementalTag::ItunesAuthor => {
                if let Some(ref mut entry) = self.current_entry {
                    if entry.itunes_author.is_none() {
                        entry.itunes_author = Some(val.to_owned());
                    }
                } else if self.meta.feed_author.is_none() {
                    self.meta.feed_author = Some(val.to_owned());
                }
            }
            ActiveSupplementalTag::ChannelImageUrl => {
                if self.meta.feed_image_url.is_none() {
                    self.meta.feed_image_url = Some(val.to_owned());
                }
            }
        }
    }

    fn finish(mut self) -> SupplementalFeedMeta {
        if let Some(unfinished) = self.current_entry.take() {
            self.push_entry(unfinished);
        }
        self.meta
    }
}

pub(super) struct SupplementalIndex<'a> {
    entries: &'a [SupplementalEntryMeta],
    by_id: HashMap<&'a str, VecDeque<usize>>,
    by_link_without_id: HashMap<&'a str, VecDeque<usize>>,
    used: Vec<bool>,
}

impl<'a> SupplementalIndex<'a> {
    pub(super) fn new(entries: &'a [SupplementalEntryMeta]) -> Self {
        let mut by_id: HashMap<&'a str, VecDeque<usize>> = HashMap::new();
        let mut by_link_without_id: HashMap<&'a str, VecDeque<usize>> = HashMap::new();
        for (idx, entry) in entries.iter().enumerate() {
            if let Some(id) = entry.entry_id.as_deref() {
                by_id.entry(id).or_default().push_back(idx);
            } else if let Some(link) = entry.entry_link.as_deref() {
                by_link_without_id.entry(link).or_default().push_back(idx);
            }
        }
        Self { entries, by_id, by_link_without_id, used: vec![false; entries.len()] }
    }

    fn take_first_unused(queue: &mut VecDeque<usize>, used: &mut [bool]) -> Option<usize> {
        while let Some(idx) = queue.pop_front() {
            if !used[idx] {
                used[idx] = true;
                return Some(idx);
            }
        }
        None
    }

    pub(super) fn match_entry(
        &mut self,
        idx: usize,
        norm_entry_id: Option<&str>,
        norm_entry_link: Option<&str>,
    ) -> Option<&'a SupplementalEntryMeta> {
        if let Some(eid) = norm_entry_id
            && let Some(queue) = self.by_id.get_mut(eid)
            && let Some(found_idx) = Self::take_first_unused(queue, &mut self.used)
        {
            return Some(&self.entries[found_idx]);
        }

        if let Some(elink) = norm_entry_link
            && let Some(queue) = self.by_link_without_id.get_mut(elink)
            && let Some(found_idx) = Self::take_first_unused(queue, &mut self.used)
        {
            return Some(&self.entries[found_idx]);
        }

        if let Some(candidate) = self.entries.get(idx)
            && !self.used[idx]
        {
            let id_conflict =
                candidate.entry_id.as_deref().is_some_and(|cid| norm_entry_id != Some(cid));
            let link_conflict = candidate.entry_link.as_deref() != norm_entry_link;
            if !id_conflict && !link_conflict {
                self.used[idx] = true;
                return Some(candidate);
            }
        }

        None
    }
}

pub(super) fn extract_supplemental_xml_metadata(content: &str) -> SupplementalFeedMeta {
    let mut reader = Reader::from_str(content);
    reader.config_mut().check_end_names = false;
    let mut state = SupplementalXmlState::default();

    loop {
        if state.entry_limit_reached && state.current_entry.is_none() {
            break;
        }
        match reader.read_event() {
            Ok(Event::Start(tag)) => state.handle_open_tag(&tag, false),
            Ok(Event::Empty(tag)) => state.handle_open_tag(&tag, true),
            Ok(Event::Text(text)) if state.active_tag.is_some() => {
                state.text_buf.push_str(&xml_util::decode_text(&text));
            }
            Ok(Event::GeneralRef(entity)) if state.active_tag.is_some() => {
                state.text_buf.push_str(&xml_util::decode_entity(&entity));
            }
            Ok(Event::CData(cdata)) if state.active_tag.is_some() => {
                state.text_buf.push_str(cdata.as_ref());
            }
            Ok(Event::End(tag)) => {
                let qname = tag.name();
                state.handle_end_tag(qname.as_ref());
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
    }

    state.finish()
}

pub(super) fn normalize_entry_id(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

pub(super) fn resolve_supp_link(raw: &str, base_url: Option<&Url>) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(url) = parse_public_url(trimmed) {
        return Some(url.into());
    }
    let joined = base_url?.join(trimmed).ok()?;
    validate_public_url(&joined).ok()?;
    Some(joined.into())
}

fn record_atom_entry_link(
    entry: &mut SupplementalEntryMeta,
    has_alt_link: &mut bool,
    tag: &BytesStart<'_>,
    href: &str,
) {
    let rel = extract_attr(tag, "rel");
    if rel.as_deref().is_some_and(|r| r.eq_ignore_ascii_case("enclosure")) {
        return;
    }
    let is_alternate = rel.as_deref().is_none_or(|r| r.eq_ignore_ascii_case("alternate"));
    if is_alternate {
        if !*has_alt_link {
            entry.entry_link = Some(href.to_owned());
            *has_alt_link = true;
        }
    } else if entry.entry_link.is_none() {
        entry.entry_link = Some(href.to_owned());
    }
}

fn local_tag_name(raw: &str) -> &str {
    raw.rsplit(':').next().unwrap_or(raw)
}

fn is_source_tag(raw: &str) -> bool {
    local_tag_name(raw).eq_ignore_ascii_case("source")
}

const fn is_entry_tag(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("item")
        || raw.eq_ignore_ascii_case("entry")
        || raw.eq_ignore_ascii_case("rdf:item")
        || raw.eq_ignore_ascii_case("atom:entry")
}

const fn is_entry_id_tag(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("id")
        || raw.eq_ignore_ascii_case("atom:id")
        || raw.eq_ignore_ascii_case("guid")
}

const fn is_link_tag(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("link")
        || raw.eq_ignore_ascii_case("atom:link")
        || raw.eq_ignore_ascii_case("rss:link")
}

fn is_enclosure_link(tag: &BytesStart<'_>) -> bool {
    extract_attr(tag, "rel").is_some_and(|r| r.eq_ignore_ascii_case("enclosure"))
}

const fn is_itunes_image(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("itunes:image")
}

fn is_itunes_duration(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("itunes:duration")
        || local_tag_name(raw).eq_ignore_ascii_case("duration")
}

const fn is_itunes_author(raw: &str) -> bool {
    raw.eq_ignore_ascii_case("itunes:author")
}

fn extract_attr(tag: &BytesStart<'_>, name: &str) -> Option<String> {
    xml_util::find_non_empty_attr(tag, name)
}

fn inspect_enclosure_tag(tag: &BytesStart<'_>) -> Option<Url> {
    let url_str = extract_attr(tag, "url").or_else(|| extract_attr(tag, "href"))?;
    let parsed = parse_public_url(&url_str).ok()?;
    let mime = extract_attr(tag, "type").unwrap_or_default().to_ascii_lowercase();
    if mime.starts_with("audio/") || is_direct_audio_url(&parsed) { Some(parsed) } else { None }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_match_supplemental_entry_handles_reordered_and_conflicting_metadata() {
        let entries = vec![
            SupplementalEntryMeta {
                entry_id: Some("ep-skipped".to_string()),
                entry_link: Some("https://podcast.example.com/ep-skipped".to_string()),
                duration_secs: Some(999),
                ..SupplementalEntryMeta::default()
            },
            SupplementalEntryMeta {
                entry_id: None,
                entry_link: Some("https://podcast.example.com/ep-by-link".to_string()),
                duration_secs: Some(240),
                ..SupplementalEntryMeta::default()
            },
            SupplementalEntryMeta {
                entry_id: Some("ep-by-id".to_string()),
                entry_link: Some("https://podcast.example.com/shared".to_string()),
                duration_secs: Some(360),
                ..SupplementalEntryMeta::default()
            },
        ];
        let mut index = SupplementalIndex::new(&entries);

        let m1 = index
            .match_entry(0, Some("ep-by-id"), Some("https://podcast.example.com/shared"))
            .unwrap();
        assert_eq!(m1.duration_secs, Some(360));

        let m2 = index
            .match_entry(
                1,
                Some("synthesized-feed-rs-hash"),
                Some("https://podcast.example.com/ep-by-link"),
            )
            .unwrap();
        assert_eq!(m2.duration_secs, Some(240));

        let m3 = index.match_entry(
            0,
            Some("ep-different"),
            Some("https://podcast.example.com/ep-different"),
        );
        assert!(m3.is_none());
        assert!(!index.used[0]);
    }
}
