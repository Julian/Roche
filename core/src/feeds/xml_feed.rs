use std::{borrow::Cow, rc::Rc};

use anyhow::{Result, bail};
use quick_xml::{
    Reader,
    events::{BytesRef, BytesStart, Event},
};
use url::Url;

use super::{
    MAX_PARSED_FEED_ENTRIES,
    date::parse_feed_date,
    parse_clock_duration_parts,
    podcast::{MAX_PODCAST_CHAPTERS, parse_podlove_timestamp_ms},
};
use crate::{
    html::policy::is_void_tag,
    html_escape::push_escaped_html,
    math::{
        normalize_feed_plain_text, normalize_feed_title_text, normalize_plain_text,
        normalize_title_text,
    },
    url_guard::resolve_public_url,
    xml_util,
};

const MAX_XML_BASE_DEPTH: usize = 64;
const MAX_XML_BASE_LEN: usize = 4_096;
const MAX_LINKS: usize = 64;
const MAX_MEDIA_ITEMS: usize = 64;
const MAX_THUMBNAILS: usize = 32;
const MAX_TRANSCRIPTS: usize = 32;
const MAX_AUTHORS: usize = 64;
const MAX_HTML_CAPTURE_BYTES: usize = 2 * 1024 * 1024;
const MAX_TEXT_CAPTURE_BYTES: usize = 16 * 1024;
const MAX_AUTHOR_RAW_BYTES: usize = 1_024;
const MAX_CAPTURE_NESTING_DEPTH: usize = 64;
const MAX_CONTAINER_STACK_DEPTH: usize = 64;

#[derive(Debug, Clone)]
pub(super) struct RawXmlUrl {
    pub(super) raw: String,
    pub(super) xml_base: Option<Rc<Url>>,
}

#[derive(Debug, Clone)]
pub(super) struct RawXmlLink {
    pub(super) href: String,
    pub(super) rel: Option<String>,
    pub(super) media_type: Option<String>,
    pub(super) xml_base: Option<Rc<Url>>,
}

#[derive(Debug, Clone)]
pub(super) struct RawXmlMedia {
    pub(super) url: String,
    pub(super) mime_type: Option<String>,
    pub(super) medium: Option<String>,
    pub(super) file_size: Option<i64>,
    pub(super) duration_secs: Option<i64>,
    pub(super) is_media_content: bool,
    pub(super) xml_base: Option<Rc<Url>>,
}

#[derive(Debug, Clone)]
pub(super) struct RawXmlChapter {
    pub(super) title: String,
    pub(super) start_ms: i64,
    pub(super) href: Option<RawXmlUrl>,
    pub(super) image: Option<RawXmlUrl>,
}

#[derive(Debug, Clone)]
pub(super) struct RawXmlTranscript {
    pub(super) url: RawXmlUrl,
    pub(super) mime_type: Option<String>,
}

#[derive(Debug, Default, Clone)]
#[expect(clippy::struct_excessive_bools)]
pub(super) struct RawXmlEntry {
    pub(super) guid: Option<String>,
    pub(super) has_explicit_guid: bool,
    /// `false` by default (per RSS 2.0 spec, `<guid>` is a permalink unless `isPermaLink="false"`).
    pub(super) guid_is_not_permalink: bool,
    pub(super) title: Option<String>,
    pub(super) media_title: Option<String>,
    pub(super) links: Vec<RawXmlLink>,
    pub(super) summary: Option<String>,
    pub(super) summary_is_plain_text: bool,
    pub(super) content_html: Option<String>,
    pub(super) content_is_plain_text: bool,
    pub(super) itunes_summary: Option<String>,
    pub(super) itunes_subtitle: Option<String>,
    pub(super) media_description: Option<String>,
    pub(super) named_authors: Vec<String>,
    pub(super) email_authors: Vec<String>,
    pub(super) itunes_author: Option<String>,
    pub(super) published_at: Option<crate::UtcDateTime>,
    pub(super) updated_at: Option<crate::UtcDateTime>,
    pub(super) media_items: Vec<RawXmlMedia>,
    pub(super) media_thumbnails: Vec<RawXmlUrl>,
    pub(super) itunes_image: Option<RawXmlUrl>,
    pub(super) itunes_duration_secs: Option<i64>,
    pub(super) media_group_duration_secs: Option<i64>,
    pub(super) chapters: Vec<RawXmlChapter>,
    pub(super) podcastindex_chapter_url: Option<RawXmlUrl>,
    pub(super) transcripts: Vec<RawXmlTranscript>,
    pub(super) has_itunes_episode_meta: bool,
    pub(super) arxiv_doi: Option<String>,
    pub(super) yt_video_id: Option<String>,
    pub(super) xml_base: Option<Rc<Url>>,
}

impl RawXmlEntry {
    pub(super) const fn guid_is_permalink(&self) -> bool {
        !self.guid_is_not_permalink
    }

    const fn author_count(&self) -> usize {
        self.named_authors.len() + self.email_authors.len()
    }
}

#[derive(Debug, Default, Clone, Copy)]
#[expect(clippy::struct_excessive_bools)]
pub(super) struct RawXmlPodcastSignals {
    pub(super) has_itunes_category: bool,
    pub(super) has_itunes_owner: bool,
    pub(super) has_itunes_type: bool,
    pub(super) has_itunes_explicit: bool,
    pub(super) has_podcast_locked: bool,
    pub(super) has_podcast_guid: bool,
    pub(super) has_other_podcast_channel_tag: bool,
}

#[derive(Debug, Default)]
pub(super) struct RawXmlFeed {
    pub(super) is_atom: bool,
    pub(super) title: String,
    pub(super) description: String,
    pub(super) itunes_summary: Option<String>,
    pub(super) itunes_subtitle: Option<String>,
    pub(super) language: String,
    pub(super) xml_lang: Option<String>,
    pub(super) links: Vec<RawXmlLink>,
    pub(super) logo: Option<RawXmlUrl>,
    pub(super) icon: Option<RawXmlUrl>,
    pub(super) channel_image: Option<RawXmlUrl>,
    pub(super) itunes_image: Option<RawXmlUrl>,
    pub(super) itunes_author: Option<String>,
    pub(super) itunes_new_feed_url: Option<String>,
    pub(super) podcast_signals: RawXmlPodcastSignals,
    pub(super) entries: Vec<RawXmlEntry>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CaptureMode {
    PlainText,
    AtomPlainText,
    AtomHtmlText,
    AtomXhtmlText,
    RawHtml,
    AtomXhtmlMarkup,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CaptureTarget {
    FeedTitle,
    FeedDescription,
    FeedItunesSummary,
    FeedItunesSubtitle,
    FeedLanguage,
    FeedLink,
    FeedLogo,
    FeedIcon,
    FeedChannelImageUrl,
    FeedItunesAuthor,
    FeedItunesNewFeedUrl,
    EntryGuid { is_permalink: bool },
    EntryTitle,
    EntryMediaTitle,
    EntryLink,
    EntrySummary,
    EntryContent,
    EntryItunesSummary,
    EntryItunesSubtitle,
    EntryMediaDescription,
    EntryPublished,
    EntryUpdated,
    EntryDcCreator,
    EntryItunesAuthor,
    EntryDuration,
    EntryArxivDoi,
    EntryYtVideoId,
    AuthorName,
    AuthorEmail,
}

impl CaptureTarget {
    const fn max_bytes(self) -> usize {
        match self {
            Self::FeedDescription
            | Self::FeedItunesSummary
            | Self::FeedItunesSubtitle
            | Self::EntrySummary
            | Self::EntryContent
            | Self::EntryItunesSummary
            | Self::EntryItunesSubtitle
            | Self::EntryMediaDescription => MAX_HTML_CAPTURE_BYTES,
            Self::FeedTitle
            | Self::FeedLanguage
            | Self::FeedLink
            | Self::FeedLogo
            | Self::FeedIcon
            | Self::FeedChannelImageUrl
            | Self::FeedItunesAuthor
            | Self::FeedItunesNewFeedUrl
            | Self::EntryGuid { .. }
            | Self::EntryTitle
            | Self::EntryMediaTitle
            | Self::EntryLink
            | Self::EntryPublished
            | Self::EntryUpdated
            | Self::EntryDcCreator
            | Self::EntryItunesAuthor
            | Self::EntryDuration
            | Self::EntryArxivDoi
            | Self::EntryYtVideoId
            | Self::AuthorName
            | Self::AuthorEmail => MAX_TEXT_CAPTURE_BYTES,
        }
    }
}

#[derive(Debug)]
struct ActiveCapture {
    target: CaptureTarget,
    mode: CaptureMode,
    end_tag: String,
    open_tags: Vec<String>,
    skipped_xhtml_div: bool,
    xml_base: Option<Rc<Url>>,
    max_bytes: usize,
    buf: String,
}

#[derive(Debug, Default)]
struct AuthorBuffer {
    name: Option<String>,
    email: Option<String>,
    raw_text: String,
    subtag_depth: usize,
}

#[derive(Debug)]
struct XmlBaseFrame {
    tag_name: String,
    entry_scoped: bool,
    url: Rc<Url>,
}

#[derive(Default)]
struct XmlFeedParserState {
    saw_root: bool,
    root_prefix: Option<String>,
    initial_base: Option<Rc<Url>>,
    xml_base_stack: Vec<XmlBaseFrame>,
    feed: RawXmlFeed,
    current_entry: Option<RawXmlEntry>,
    source_depth: usize,
    skip_depth: usize,
    skip_root_tag: Option<String>,
    unknown_container_stack: Vec<String>,
    channel_image_depth: usize,
    media_depth: usize,
    media_group_duration_secs: Option<i64>,
    psc_chapters_depth: usize,
    in_author: bool,
    author_buf: AuthorBuffer,
    active_capture: Option<ActiveCapture>,
    entry_limit_reached: bool,
}

impl XmlFeedParserState {
    fn new(initial_base: Option<&Url>) -> Self {
        Self { initial_base: initial_base.map(|u| Rc::new(u.clone())), ..Self::default() }
    }

    fn current_xml_base(&self) -> Option<Rc<Url>> {
        self.xml_base_stack.last().map(|f| Rc::clone(&f.url)).or_else(|| self.initial_base.clone())
    }

    fn resolve_tag_xml_base(&self, tag: &BytesStart<'_>) -> Option<Rc<Url>> {
        let raw_base = xml_util::find_non_empty_attr(tag, "xml:base")?;
        if raw_base.len() > MAX_XML_BASE_LEN {
            return None;
        }
        let resolved = resolve_public_url(&raw_base, self.current_xml_base().as_deref())?;
        if resolved.as_str().len() > MAX_XML_BASE_LEN {
            return None;
        }
        Some(Rc::new(resolved))
    }

    fn maybe_push_xml_base(&mut self, raw_name: &str, tag: &BytesStart<'_>, entry_scoped: bool) {
        if self.xml_base_stack.len() >= MAX_XML_BASE_DEPTH {
            return;
        }
        if let Some(url) = self.resolve_tag_xml_base(tag) {
            self.xml_base_stack.push(XmlBaseFrame {
                tag_name: raw_name.to_owned(),
                entry_scoped,
                url,
            });
        }
    }

    fn effective_xml_base_for_tag(&self, tag: &BytesStart<'_>) -> Option<Rc<Url>> {
        self.resolve_tag_xml_base(tag).or_else(|| self.current_xml_base())
    }

    fn is_core_prefix(&self, prefix: Option<&str>) -> bool {
        prefix.is_none_or(|p| {
            p.eq_ignore_ascii_case("atom")
                || p.eq_ignore_ascii_case("rss")
                || self
                    .root_prefix
                    .as_deref()
                    .is_some_and(|rp| !rp.eq_ignore_ascii_case("rdf") && p.eq_ignore_ascii_case(rp))
        })
    }

    fn push_entry(&mut self, entry: RawXmlEntry) {
        if self.feed.entries.len() < MAX_PARSED_FEED_ENTRIES {
            self.feed.entries.push(entry);
        }
        if self.feed.entries.len() >= MAX_PARSED_FEED_ENTRIES {
            self.entry_limit_reached = true;
        }
    }

    fn reset_entry_state(&mut self) {
        self.xml_base_stack.retain(|f| !f.entry_scoped);
        self.media_depth = 0;
        self.media_group_duration_secs = None;
        self.psc_chapters_depth = 0;
        self.skip_depth = 0;
        self.skip_root_tag = None;
        self.unknown_container_stack.clear();
        self.channel_image_depth = 0;
        self.in_author = false;
        self.author_buf = AuthorBuffer::default();
        self.active_capture = None;
    }

    fn finish_current_entry(&mut self) {
        if self.in_author {
            self.commit_author();
        }
        if let Some(entry) = self.current_entry.take() {
            self.push_entry(entry);
        }
        self.reset_entry_state();
    }

    fn begin_capture(
        &mut self,
        target: CaptureTarget,
        mode: CaptureMode,
        end_tag: &str,
        xml_base: Option<Rc<Url>>,
    ) {
        self.active_capture = Some(ActiveCapture {
            target,
            mode,
            end_tag: end_tag.to_owned(),
            open_tags: Vec::new(),
            skipped_xhtml_div: false,
            xml_base,
            max_bytes: target.max_bytes(),
            buf: String::new(),
        });
    }

    fn push_unknown_container(&mut self, raw_name: &str) {
        let local = split_qname(raw_name).1;
        if is_html_void_element(local) {
            return;
        }
        if self.unknown_container_stack.len() < MAX_CONTAINER_STACK_DEPTH {
            self.unknown_container_stack.push(raw_name.to_owned());
        }
    }

    fn handle_open_tag(&mut self, tag: &BytesStart<'_>, is_empty: bool) -> Result<()> {
        let qname = tag.name();
        let raw_name = qname.as_ref();
        let (prefix, local) = split_qname(raw_name);

        if !self.saw_root {
            if !is_supported_feed_root(local) {
                bail!("Unsupported feed root element: {raw_name}");
            }
            self.saw_root = true;
            self.feed.is_atom = local.eq_ignore_ascii_case("feed");
            self.root_prefix = prefix.map(str::to_owned);
            if !is_empty {
                self.maybe_push_xml_base(raw_name, tag, false);
            }
            if let Some(lang) = xml_util::find_non_empty_attr(tag, "xml:lang") {
                self.feed.xml_lang = Some(lang);
            }
            return Ok(());
        }

        if self.entry_limit_reached && self.current_entry.is_none() {
            return Ok(());
        }

        let is_entry_boundary = self.source_depth == 0 && self.is_entry_boundary_tag(prefix, local);

        if self.active_capture.is_some() {
            if is_entry_boundary {
                if let Some(finished) = self.active_capture.take() {
                    self.commit_capture(finished);
                }
                self.handle_entry_open(raw_name, tag, is_empty);
                return Ok(());
            }
            if let Some(ref mut capture) = self.active_capture {
                if is_empty || (capture.treats_void_tags_as_empty() && is_html_void_element(local))
                {
                    capture.append_empty_child(local, tag);
                } else {
                    capture.append_start_child(local, tag);
                }
            }
            return Ok(());
        }

        if local.eq_ignore_ascii_case("source") {
            if !is_empty {
                self.source_depth += 1;
            }
            return Ok(());
        }
        if self.source_depth > 0 {
            return Ok(());
        }

        if is_entry_boundary {
            self.handle_entry_open(raw_name, tag, is_empty);
            return Ok(());
        }

        if self.skip_depth > 0 {
            if !is_empty {
                self.skip_depth += 1;
            }
            return Ok(());
        }

        if !self.unknown_container_stack.is_empty() {
            if !is_empty && !is_html_void_element(local) {
                self.push_unknown_container(raw_name);
            }
            return Ok(());
        }

        if is_ignored_container(prefix, local) {
            if self.current_entry.is_none()
                && is_prefix_eq(prefix, "itunes")
                && local.eq_ignore_ascii_case("owner")
            {
                self.feed.podcast_signals.has_itunes_owner = true;
            }
            if !is_empty {
                self.skip_depth = 1;
                self.skip_root_tag = Some(raw_name.to_owned());
            }
            return Ok(());
        }

        if self.in_author {
            self.handle_author_child_open(raw_name, prefix, local, is_empty);
            return Ok(());
        }

        if self.current_entry.is_some() {
            self.handle_entry_child_open(raw_name, prefix, local, tag, is_empty);
        } else {
            self.handle_feed_child_open(raw_name, prefix, local, tag, is_empty);
        }
        Ok(())
    }

    fn is_entry_boundary_tag(&self, prefix: Option<&str>, local: &str) -> bool {
        if local.eq_ignore_ascii_case("entry") {
            return self.is_core_prefix(prefix);
        }
        if local.eq_ignore_ascii_case("item") {
            return self.is_core_prefix(prefix)
                || prefix.is_some_and(|p| p.eq_ignore_ascii_case("rdf"));
        }
        false
    }

    fn handle_entry_open(&mut self, raw_name: &str, tag: &BytesStart<'_>, is_empty: bool) {
        if self.current_entry.is_some() {
            self.finish_current_entry();
            if self.entry_limit_reached {
                return;
            }
        } else {
            self.reset_entry_state();
        }
        if self.entry_limit_reached {
            return;
        }
        let entry_xml_base = if is_empty {
            self.effective_xml_base_for_tag(tag)
        } else {
            self.maybe_push_xml_base(raw_name, tag, true);
            self.current_xml_base()
        };
        let mut next = RawXmlEntry { xml_base: entry_xml_base, ..RawXmlEntry::default() };
        if let Some(about) = xml_util::find_non_empty_attr(tag, "rdf:about") {
            next.guid = Some(about);
            next.guid_is_not_permalink = false;
        }
        if is_empty {
            self.push_entry(next);
        } else {
            self.current_entry = Some(next);
        }
    }

    fn handle_author_child_open(
        &mut self,
        raw_name: &str,
        prefix: Option<&str>,
        local: &str,
        is_empty: bool,
    ) {
        if is_empty {
            return;
        }
        if self.author_buf.subtag_depth == 0 && self.is_core_prefix(prefix) {
            if local.eq_ignore_ascii_case("name") {
                self.begin_capture(
                    CaptureTarget::AuthorName,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
                return;
            }
            if local.eq_ignore_ascii_case("email") {
                self.begin_capture(
                    CaptureTarget::AuthorEmail,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
                return;
            }
        }
        self.author_buf.subtag_depth += 1;
    }

    fn handle_feed_child_open(
        &mut self,
        raw_name: &str,
        prefix: Option<&str>,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) {
        if self.channel_image_depth > 0 {
            if !is_empty
                && self.is_core_prefix(prefix)
                && local.eq_ignore_ascii_case("url")
                && self.feed.channel_image.is_none()
            {
                let base = self.effective_xml_base_for_tag(tag);
                self.begin_capture(
                    CaptureTarget::FeedChannelImageUrl,
                    CaptureMode::PlainText,
                    raw_name,
                    base,
                );
            } else if !is_empty {
                self.channel_image_depth += 1;
            }
            return;
        }

        if self.is_core_prefix(prefix) && local.eq_ignore_ascii_case("channel") {
            if !is_empty {
                self.maybe_push_xml_base(raw_name, tag, false);
            }
            if self.feed.xml_lang.is_none()
                && let Some(lang) = xml_util::find_non_empty_attr(tag, "xml:lang")
            {
                self.feed.xml_lang = Some(lang);
            }
            return;
        }

        if self.is_core_prefix(prefix) && local.eq_ignore_ascii_case("image") {
            if is_empty {
                if self.feed.channel_image.is_none()
                    && let Some(res) = xml_util::find_non_empty_attr(tag, "rdf:resource")
                {
                    let base = self.effective_xml_base_for_tag(tag);
                    self.feed.channel_image = Some(RawXmlUrl { raw: res, xml_base: base });
                }
            } else {
                self.maybe_push_xml_base(raw_name, tag, false);
                self.channel_image_depth = 1;
            }
            return;
        }

        if self.handle_feed_extension_open(raw_name, prefix, local, tag, is_empty) {
            return;
        }

        if !self.is_core_prefix(prefix) {
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return;
        }

        if local.eq_ignore_ascii_case("author") {
            if !is_empty {
                self.in_author = true;
                self.author_buf = AuthorBuffer::default();
            }
            return;
        }

        if local.eq_ignore_ascii_case("link") {
            let base = self.effective_xml_base_for_tag(tag);
            if let Some(href) = xml_util::find_non_empty_attr(tag, "href") {
                if self.feed.links.len() < MAX_LINKS {
                    self.feed.links.push(RawXmlLink {
                        href,
                        rel: xml_util::find_non_empty_attr(tag, "rel"),
                        media_type: xml_util::find_non_empty_attr(tag, "type"),
                        xml_base: base,
                    });
                }
                if !is_empty {
                    self.push_unknown_container(raw_name);
                }
            } else if !is_empty {
                self.begin_capture(CaptureTarget::FeedLink, CaptureMode::PlainText, raw_name, base);
            }
            return;
        }

        if !is_empty && !self.handle_feed_core_text_open(raw_name, local, tag) {
            self.push_unknown_container(raw_name);
        }
    }

    fn handle_feed_core_text_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
    ) -> bool {
        if local.eq_ignore_ascii_case("title") {
            if self.feed.title.is_empty() {
                let mode = atom_text_capture_mode(tag);
                self.begin_capture(CaptureTarget::FeedTitle, mode, raw_name, None);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("description")
            || local.eq_ignore_ascii_case("subtitle")
            || local.eq_ignore_ascii_case("tagline")
        {
            if self.feed.description.is_empty() {
                let mode = atom_text_capture_mode(tag);
                self.begin_capture(CaptureTarget::FeedDescription, mode, raw_name, None);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("language") {
            if self.feed.language.is_empty() {
                self.begin_capture(
                    CaptureTarget::FeedLanguage,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("logo") {
            if self.feed.logo.is_none() {
                let base = self.effective_xml_base_for_tag(tag);
                self.begin_capture(CaptureTarget::FeedLogo, CaptureMode::PlainText, raw_name, base);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("icon") {
            if self.feed.icon.is_none() {
                let base = self.effective_xml_base_for_tag(tag);
                self.begin_capture(CaptureTarget::FeedIcon, CaptureMode::PlainText, raw_name, base);
                return true;
            }
            return false;
        }
        false
    }

    fn handle_feed_extension_open(
        &mut self,
        raw_name: &str,
        prefix: Option<&str>,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if is_prefix_eq(prefix, "itunes") {
            if !self.handle_feed_itunes_open(raw_name, local, tag, is_empty) && !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }
        if is_prefix_eq(prefix, "podcast") {
            self.record_feed_podcast_channel_tag(local);
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }
        if is_prefix_eq(prefix, "dc") && local.eq_ignore_ascii_case("language") {
            if !is_empty && self.feed.language.is_empty() {
                self.begin_capture(
                    CaptureTarget::FeedLanguage,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
            } else if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }
        false
    }

    const fn record_feed_podcast_channel_tag(&mut self, local: &str) {
        if local.eq_ignore_ascii_case("locked") {
            self.feed.podcast_signals.has_podcast_locked = true;
        } else if local.eq_ignore_ascii_case("guid") {
            self.feed.podcast_signals.has_podcast_guid = true;
        } else if local.eq_ignore_ascii_case("funding")
            || local.eq_ignore_ascii_case("trailer")
            || local.eq_ignore_ascii_case("liveitem")
            || local.eq_ignore_ascii_case("podroll")
            || local.eq_ignore_ascii_case("value")
        {
            self.feed.podcast_signals.has_other_podcast_channel_tag = true;
        }
    }

    fn handle_feed_itunes_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if local.eq_ignore_ascii_case("image") {
            if self.feed.itunes_image.is_none()
                && let Some(href) = xml_util::find_non_empty_attr(tag, "href")
            {
                let base = self.effective_xml_base_for_tag(tag);
                self.feed.itunes_image = Some(RawXmlUrl { raw: href, xml_base: base });
            }
            return is_empty;
        }
        if local.eq_ignore_ascii_case("category") {
            self.feed.podcast_signals.has_itunes_category = true;
            return is_empty;
        }
        if local.eq_ignore_ascii_case("type") {
            self.feed.podcast_signals.has_itunes_type = true;
            return is_empty;
        }
        if local.eq_ignore_ascii_case("explicit") {
            self.feed.podcast_signals.has_itunes_explicit = true;
            return is_empty;
        }
        if local.eq_ignore_ascii_case("new-feed-url") {
            self.feed.podcast_signals.has_other_podcast_channel_tag = true;
            if !is_empty && self.feed.itunes_new_feed_url.is_none() {
                self.begin_capture(
                    CaptureTarget::FeedItunesNewFeedUrl,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
                return true;
            }
            return is_empty;
        }
        if is_empty {
            return true;
        }
        if local.eq_ignore_ascii_case("author") && self.feed.itunes_author.is_none() {
            self.begin_capture(
                CaptureTarget::FeedItunesAuthor,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("summary") && self.feed.itunes_summary.is_none() {
            self.begin_capture(
                CaptureTarget::FeedItunesSummary,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("subtitle") && self.feed.itunes_subtitle.is_none() {
            self.begin_capture(
                CaptureTarget::FeedItunesSubtitle,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        false
    }

    fn handle_entry_child_open(
        &mut self,
        raw_name: &str,
        prefix: Option<&str>,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) {
        if self.psc_chapters_depth > 0 {
            if local.eq_ignore_ascii_case("chapter") {
                let base = self.effective_xml_base_for_tag(tag);
                if let Some(ref mut entry) = self.current_entry
                    && entry.chapters.len() < MAX_PODCAST_CHAPTERS
                    && let Some(ch) = parse_raw_psc_chapter(tag, base)
                {
                    entry.chapters.push(ch);
                }
            }
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return;
        }

        if is_prefix_eq(prefix, "media") {
            if !self.handle_entry_media_open(raw_name, local, tag, is_empty) && !is_empty {
                self.push_unknown_container(raw_name);
            }
            return;
        }

        // Inside `<media:group>` / `<media:content>`, isolate non-media tags so they cannot
        // clobber entry-level fields.
        if self.media_depth > 0 {
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return;
        }

        if self.handle_entry_extension_open(raw_name, prefix, local, tag, is_empty) {
            return;
        }

        if !self.is_core_prefix(prefix) {
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return;
        }

        if !self.handle_entry_core_open(raw_name, local, tag, is_empty) && !is_empty {
            self.push_unknown_container(raw_name);
        }
    }

    fn handle_entry_podcast_extension_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if local.eq_ignore_ascii_case("chapters") {
            if let Some(url_str) = xml_util::find_non_empty_attr(tag, "url") {
                let base = self.effective_xml_base_for_tag(tag);
                if let Some(ref mut entry) = self.current_entry
                    && entry.podcastindex_chapter_url.is_none()
                {
                    entry.podcastindex_chapter_url =
                        Some(RawXmlUrl { raw: url_str, xml_base: base });
                }
                if !is_empty {
                    self.push_unknown_container(raw_name);
                }
            } else if !is_empty {
                self.maybe_push_xml_base(raw_name, tag, true);
                self.psc_chapters_depth += 1;
            }
            return true;
        }

        if local.eq_ignore_ascii_case("transcript") {
            if let Some(url_str) = xml_util::find_non_empty_attr(tag, "url") {
                let base = self.effective_xml_base_for_tag(tag);
                if let Some(ref mut entry) = self.current_entry
                    && entry.transcripts.len() < MAX_TRANSCRIPTS
                {
                    let mime = xml_util::find_non_empty_attr(tag, "type")
                        .filter(|s| !s.is_empty() && s.len() <= 128);
                    entry.transcripts.push(RawXmlTranscript {
                        url: RawXmlUrl { raw: url_str, xml_base: base },
                        mime_type: mime,
                    });
                }
            }
            if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        false
    }

    fn handle_entry_extension_open(
        &mut self,
        raw_name: &str,
        prefix: Option<&str>,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if self.handle_entry_podcast_extension_open(raw_name, local, tag, is_empty) {
            return true;
        }

        if is_prefix_eq(prefix, "itunes") {
            if !self.handle_entry_itunes_open(raw_name, local, tag, is_empty) && !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        if is_prefix_eq(prefix, "content") && local.eq_ignore_ascii_case("encoded") {
            if !is_empty && self.current_entry.as_ref().is_some_and(|e| e.content_html.is_none()) {
                self.begin_capture(
                    CaptureTarget::EntryContent,
                    CaptureMode::RawHtml,
                    raw_name,
                    None,
                );
            } else if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        if is_prefix_eq(prefix, "dc") || is_prefix_eq(prefix, "dcterms") {
            if !is_empty && !self.handle_entry_dc_open(raw_name, local) {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        if is_prefix_eq(prefix, "arxiv") && local.eq_ignore_ascii_case("doi") {
            if !is_empty && self.current_entry.as_ref().is_some_and(|e| e.arxiv_doi.is_none()) {
                self.begin_capture(
                    CaptureTarget::EntryArxivDoi,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
            } else if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        if is_prefix_eq(prefix, "yt") && local.eq_ignore_ascii_case("videoid") {
            if !is_empty && self.current_entry.as_ref().is_some_and(|e| e.yt_video_id.is_none()) {
                self.begin_capture(
                    CaptureTarget::EntryYtVideoId,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
            } else if !is_empty {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        if !is_empty && local.eq_ignore_ascii_case("duration") {
            if self.current_entry.as_ref().is_some_and(|e| e.itunes_duration_secs.is_none()) {
                self.begin_capture(
                    CaptureTarget::EntryDuration,
                    CaptureMode::PlainText,
                    raw_name,
                    None,
                );
            } else {
                self.push_unknown_container(raw_name);
            }
            return true;
        }

        false
    }

    fn handle_entry_dc_open(&mut self, raw_name: &str, local: &str) -> bool {
        if local.eq_ignore_ascii_case("creator") {
            self.begin_capture(
                CaptureTarget::EntryDcCreator,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("date")
            || local.eq_ignore_ascii_case("issued")
            || local.eq_ignore_ascii_case("created")
        {
            self.begin_capture(
                CaptureTarget::EntryPublished,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("modified") {
            self.begin_capture(CaptureTarget::EntryUpdated, CaptureMode::PlainText, raw_name, None);
            return true;
        }
        false
    }

    fn handle_entry_core_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if local.eq_ignore_ascii_case("enclosure") {
            let base = self.effective_xml_base_for_tag(tag);
            if let Some(media) = parse_raw_media_tag(tag, false, base)
                && let Some(ref mut entry) = self.current_entry
                && entry.media_items.len() < MAX_MEDIA_ITEMS
            {
                entry.media_items.push(media);
            }
            return is_empty;
        }

        if local.eq_ignore_ascii_case("link") {
            let base = self.effective_xml_base_for_tag(tag);
            if let Some(href) = xml_util::find_non_empty_attr(tag, "href") {
                let rel = xml_util::find_non_empty_attr(tag, "rel");
                if rel.as_deref().is_some_and(|r| r.eq_ignore_ascii_case("enclosure")) {
                    if let Some(media) = parse_raw_media_tag(tag, false, base)
                        && let Some(ref mut entry) = self.current_entry
                        && entry.media_items.len() < MAX_MEDIA_ITEMS
                    {
                        entry.media_items.push(media);
                    }
                } else if let Some(ref mut entry) = self.current_entry
                    && entry.links.len() < MAX_LINKS
                {
                    entry.links.push(RawXmlLink {
                        href,
                        rel,
                        media_type: xml_util::find_non_empty_attr(tag, "type"),
                        xml_base: base,
                    });
                }
                return is_empty;
            }
            if !is_empty {
                self.begin_capture(
                    CaptureTarget::EntryLink,
                    CaptureMode::PlainText,
                    raw_name,
                    base,
                );
                return true;
            }
            return true;
        }

        if local.eq_ignore_ascii_case("author") {
            if !is_empty {
                self.in_author = true;
                self.author_buf = AuthorBuffer::default();
            }
            return true;
        }

        if is_empty {
            return true;
        }

        self.handle_entry_core_text_open(raw_name, local, tag)
    }

    fn handle_entry_core_text_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
    ) -> bool {
        if local.eq_ignore_ascii_case("guid") || local.eq_ignore_ascii_case("id") {
            let is_permalink = xml_util::find_non_empty_attr(tag, "isPermaLink")
                .is_none_or(|v| !v.eq_ignore_ascii_case("false"));
            self.begin_capture(
                CaptureTarget::EntryGuid { is_permalink },
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("title") {
            if self.current_entry.as_ref().is_some_and(|e| e.title.is_none()) {
                let mode = atom_text_capture_mode(tag);
                self.begin_capture(CaptureTarget::EntryTitle, mode, raw_name, None);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("description") || local.eq_ignore_ascii_case("summary") {
            if self.current_entry.as_ref().is_some_and(|e| e.summary.is_none()) {
                let mode = atom_html_capture_mode(tag);
                self.begin_capture(CaptureTarget::EntrySummary, mode, raw_name, None);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("content") {
            if self.current_entry.as_ref().is_some_and(|e| e.content_html.is_none()) {
                let mode = atom_html_capture_mode(tag);
                self.begin_capture(CaptureTarget::EntryContent, mode, raw_name, None);
                return true;
            }
            return false;
        }
        if local.eq_ignore_ascii_case("pubdate")
            || local.eq_ignore_ascii_case("published")
            || local.eq_ignore_ascii_case("issued")
            || local.eq_ignore_ascii_case("created")
        {
            self.begin_capture(
                CaptureTarget::EntryPublished,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("updated") || local.eq_ignore_ascii_case("modified") {
            self.begin_capture(CaptureTarget::EntryUpdated, CaptureMode::PlainText, raw_name, None);
            return true;
        }
        false
    }

    fn handle_entry_media_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if local.eq_ignore_ascii_case("group") {
            let group_dur = xml_util::find_non_empty_attr(tag, "duration")
                .and_then(|d| parse_duration_secs(&d));
            if let Some(secs) = group_dur
                && let Some(ref mut entry) = self.current_entry
                && entry.media_group_duration_secs.is_none()
            {
                entry.media_group_duration_secs = Some(secs);
            }
            if !is_empty {
                self.maybe_push_xml_base(raw_name, tag, true);
                self.media_depth += 1;
                if self.media_group_duration_secs.is_none() {
                    self.media_group_duration_secs = group_dur;
                }
            }
            return true;
        }
        if local.eq_ignore_ascii_case("content") {
            let base = if is_empty {
                self.effective_xml_base_for_tag(tag)
            } else {
                self.maybe_push_xml_base(raw_name, tag, true);
                self.current_xml_base()
            };
            if let Some(mut media) = parse_raw_media_tag(tag, true, base) {
                if media.duration_secs.is_none() {
                    media.duration_secs = self.media_group_duration_secs;
                }
                if let Some(ref mut entry) = self.current_entry
                    && entry.media_items.len() < MAX_MEDIA_ITEMS
                {
                    entry.media_items.push(media);
                }
            }
            if !is_empty {
                self.media_depth += 1;
            }
            return true;
        }
        if local.eq_ignore_ascii_case("thumbnail") {
            if let Some(url_str) = xml_util::find_non_empty_attr(tag, "url")
                .or_else(|| xml_util::find_non_empty_attr(tag, "href"))
            {
                let base = self.effective_xml_base_for_tag(tag);
                if let Some(ref mut entry) = self.current_entry
                    && entry.media_thumbnails.len() < MAX_THUMBNAILS
                {
                    entry.media_thumbnails.push(RawXmlUrl { raw: url_str, xml_base: base });
                }
            }
            return is_empty;
        }
        if is_empty {
            return true;
        }
        if local.eq_ignore_ascii_case("description")
            && self.current_entry.as_ref().is_some_and(|e| e.media_description.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryMediaDescription,
                CaptureMode::RawHtml,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("title")
            && self.current_entry.as_ref().is_some_and(|e| e.media_title.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryMediaTitle,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        false
    }

    fn handle_entry_itunes_open(
        &mut self,
        raw_name: &str,
        local: &str,
        tag: &BytesStart<'_>,
        is_empty: bool,
    ) -> bool {
        if local.eq_ignore_ascii_case("image") {
            if let Some(href) = xml_util::find_non_empty_attr(tag, "href") {
                let base = self.effective_xml_base_for_tag(tag);
                if let Some(ref mut entry) = self.current_entry
                    && entry.itunes_image.is_none()
                {
                    entry.itunes_image = Some(RawXmlUrl { raw: href, xml_base: base });
                }
            }
            return is_empty;
        }
        if local.eq_ignore_ascii_case("episode")
            || local.eq_ignore_ascii_case("season")
            || local.eq_ignore_ascii_case("episodetype")
            || local.eq_ignore_ascii_case("explicit")
        {
            if let Some(ref mut entry) = self.current_entry {
                entry.has_itunes_episode_meta = true;
            }
            return is_empty;
        }
        if is_empty {
            return true;
        }
        if local.eq_ignore_ascii_case("duration")
            && self.current_entry.as_ref().is_some_and(|e| e.itunes_duration_secs.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryDuration,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("author")
            && self.current_entry.as_ref().is_some_and(|e| e.itunes_author.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryItunesAuthor,
                CaptureMode::PlainText,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("summary")
            && self.current_entry.as_ref().is_some_and(|e| e.itunes_summary.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryItunesSummary,
                CaptureMode::RawHtml,
                raw_name,
                None,
            );
            return true;
        }
        if local.eq_ignore_ascii_case("subtitle")
            && self.current_entry.as_ref().is_some_and(|e| e.itunes_subtitle.is_none())
        {
            self.begin_capture(
                CaptureTarget::EntryItunesSubtitle,
                CaptureMode::RawHtml,
                raw_name,
                None,
            );
            return true;
        }
        false
    }

    fn handle_text(&mut self, text: &str) {
        if self.source_depth > 0 || self.skip_depth > 0 || !self.unknown_container_stack.is_empty()
        {
            return;
        }
        if let Some(ref mut capture) = self.active_capture {
            capture.append_text(text);
        } else if self.in_author && self.author_buf.subtag_depth == 0 {
            push_str_capped(&mut self.author_buf.raw_text, text, MAX_AUTHOR_RAW_BYTES);
        }
    }

    fn handle_cdata(&mut self, cdata: &str) {
        if self.source_depth > 0 || self.skip_depth > 0 || !self.unknown_container_stack.is_empty()
        {
            return;
        }
        if let Some(ref mut capture) = self.active_capture {
            capture.append_cdata(cdata);
        } else if self.in_author && self.author_buf.subtag_depth == 0 {
            push_str_capped(&mut self.author_buf.raw_text, cdata, MAX_AUTHOR_RAW_BYTES);
        }
    }

    fn handle_end_tag(&mut self, raw_name: &str) {
        let (prefix, local) = split_qname(raw_name);
        let is_entry_boundary = self.source_depth == 0
            && self.current_entry.is_some()
            && self.is_entry_boundary_tag(prefix, local);

        if let Some(ref mut capture) = self.active_capture {
            let matches_outer = raw_name.eq_ignore_ascii_case(&capture.end_tag);
            let outer_local = split_qname(&capture.end_tag).1;
            if matches_outer && !capture.has_open_tag_matching(outer_local) {
                if let Some(finished) = self.active_capture.take() {
                    self.commit_capture(finished);
                }
                return;
            }
            if is_entry_boundary {
                if let Some(finished) = self.active_capture.take() {
                    self.commit_capture(finished);
                }
                self.finish_current_entry();
                return;
            }
            capture.append_end_child(local);
            return;
        }

        if local.eq_ignore_ascii_case("source") {
            self.source_depth = self.source_depth.saturating_sub(1);
            return;
        }
        if self.source_depth > 0 {
            return;
        }

        if is_entry_boundary {
            self.finish_current_entry();
            return;
        }

        if self.skip_depth > 0 {
            if self.skip_root_tag.as_deref().is_some_and(|t| t.eq_ignore_ascii_case(raw_name)) {
                self.skip_depth = 0;
                self.skip_root_tag = None;
            } else {
                self.skip_depth = self.skip_depth.saturating_sub(1);
                if self.skip_depth == 0 {
                    self.skip_root_tag = None;
                }
            }
            return;
        }

        if !self.unknown_container_stack.is_empty() {
            if let Some(pos) =
                self.unknown_container_stack.iter().rposition(|t| t.eq_ignore_ascii_case(raw_name))
            {
                self.unknown_container_stack.truncate(pos);
                return;
            }
            let closes_outer_media = self.current_entry.is_some()
                && self.media_depth > 0
                && is_prefix_eq(prefix, "media")
                && (local.eq_ignore_ascii_case("group") || local.eq_ignore_ascii_case("content"));
            let closes_outer_chapters = self.current_entry.is_some()
                && self.psc_chapters_depth > 0
                && local.eq_ignore_ascii_case("chapters");
            let closes_outer_channel = self.current_entry.is_none()
                && self.is_core_prefix(prefix)
                && local.eq_ignore_ascii_case("channel");
            if closes_outer_media || closes_outer_chapters || closes_outer_channel {
                self.unknown_container_stack.clear();
            } else {
                return;
            }
        }

        // Only pop `xml_base_stack` when a matching open tag actually closes (stray end tags
        // never corrupt active `xml:base`).
        if self.xml_base_stack.last().is_some_and(|f| f.tag_name.eq_ignore_ascii_case(raw_name)) {
            self.xml_base_stack.pop();
        }

        if self.in_author {
            if self.is_core_prefix(prefix) && local.eq_ignore_ascii_case("author") {
                self.commit_author();
            } else {
                self.author_buf.subtag_depth = self.author_buf.subtag_depth.saturating_sub(1);
            }
            return;
        }

        if self.current_entry.is_some() {
            if local.eq_ignore_ascii_case("chapters") {
                self.psc_chapters_depth = self.psc_chapters_depth.saturating_sub(1);
            } else if is_prefix_eq(prefix, "media")
                && (local.eq_ignore_ascii_case("group") || local.eq_ignore_ascii_case("content"))
            {
                self.media_depth = self.media_depth.saturating_sub(1);
                if self.media_depth == 0 || local.eq_ignore_ascii_case("group") {
                    self.media_group_duration_secs = None;
                }
            }
        } else if self.channel_image_depth > 0 {
            if self.is_core_prefix(prefix) && local.eq_ignore_ascii_case("image") {
                self.channel_image_depth = 0;
            } else {
                self.channel_image_depth = self.channel_image_depth.saturating_sub(1);
            }
        }
    }

    fn commit_author(&mut self) {
        let buf = std::mem::take(&mut self.author_buf);
        self.in_author = false;
        let Some(ref mut entry) = self.current_entry else {
            return;
        };
        if entry.author_count() >= MAX_AUTHORS {
            return;
        }
        if let Some(name) = buf.name {
            push_unique_author(&mut entry.named_authors, &name);
        } else if let Some(email) = buf.email {
            push_unique_author(&mut entry.email_authors, &email);
        } else if let Some((parsed, is_email)) = parse_rss_author_text(&buf.raw_text) {
            if is_email {
                push_unique_author(&mut entry.email_authors, &parsed);
            } else {
                let clean = normalize_plain_text(&parsed);
                if !clean.is_empty() {
                    push_unique_author(&mut entry.named_authors, &clean);
                }
            }
        }
    }

    #[expect(clippy::too_many_lines)]
    fn commit_capture(&mut self, capture: ActiveCapture) {
        let finalized = match capture.mode {
            CaptureMode::AtomXhtmlText => match capture.target {
                CaptureTarget::EntryTitle | CaptureTarget::EntryMediaTitle => {
                    normalize_title_text(&capture.buf)
                }
                CaptureTarget::FeedTitle
                | CaptureTarget::FeedDescription
                | CaptureTarget::FeedItunesSummary
                | CaptureTarget::FeedItunesSubtitle
                | CaptureTarget::FeedItunesAuthor
                | CaptureTarget::AuthorName
                | CaptureTarget::EntryDcCreator
                | CaptureTarget::EntryItunesAuthor => normalize_plain_text(&capture.buf),
                _ => capture.buf.trim().to_owned(),
            },
            CaptureMode::AtomHtmlText | CaptureMode::PlainText => match capture.target {
                CaptureTarget::EntryTitle | CaptureTarget::EntryMediaTitle => {
                    normalize_feed_title_text(&capture.buf)
                }
                CaptureTarget::FeedTitle
                | CaptureTarget::FeedDescription
                | CaptureTarget::FeedItunesSummary
                | CaptureTarget::FeedItunesSubtitle
                | CaptureTarget::FeedItunesAuthor
                | CaptureTarget::AuthorName
                | CaptureTarget::EntryDcCreator
                | CaptureTarget::EntryItunesAuthor => normalize_feed_plain_text(&capture.buf),
                _ => capture.buf.trim().to_owned(),
            },
            CaptureMode::AtomPlainText | CaptureMode::RawHtml | CaptureMode::AtomXhtmlMarkup => {
                capture.buf.trim().to_owned()
            }
        };
        if finalized.is_empty() {
            return;
        }

        match capture.target {
            CaptureTarget::FeedTitle => {
                if self.feed.title.is_empty() {
                    self.feed.title = finalized;
                }
            }
            CaptureTarget::FeedDescription => {
                if self.feed.description.is_empty() {
                    self.feed.description = finalized;
                }
            }
            CaptureTarget::FeedItunesSummary => {
                if self.feed.itunes_summary.is_none() {
                    self.feed.itunes_summary = Some(finalized);
                }
            }
            CaptureTarget::FeedItunesSubtitle => {
                if self.feed.itunes_subtitle.is_none() {
                    self.feed.itunes_subtitle = Some(finalized);
                }
            }
            CaptureTarget::FeedLanguage => {
                if self.feed.language.is_empty() {
                    self.feed.language = finalized;
                }
            }
            CaptureTarget::FeedLink => {
                if self.feed.links.len() < MAX_LINKS {
                    self.feed.links.push(RawXmlLink {
                        href: finalized,
                        rel: None,
                        media_type: None,
                        xml_base: capture.xml_base,
                    });
                }
            }
            CaptureTarget::FeedLogo => {
                if self.feed.logo.is_none() {
                    self.feed.logo = Some(RawXmlUrl { raw: finalized, xml_base: capture.xml_base });
                }
            }
            CaptureTarget::FeedIcon => {
                if self.feed.icon.is_none() {
                    self.feed.icon = Some(RawXmlUrl { raw: finalized, xml_base: capture.xml_base });
                }
            }
            CaptureTarget::FeedChannelImageUrl => {
                if self.feed.channel_image.is_none() {
                    self.feed.channel_image =
                        Some(RawXmlUrl { raw: finalized, xml_base: capture.xml_base });
                }
            }
            CaptureTarget::FeedItunesAuthor => {
                if self.feed.itunes_author.is_none() {
                    self.feed.itunes_author = Some(finalized);
                }
            }
            CaptureTarget::FeedItunesNewFeedUrl => {
                if self.feed.itunes_new_feed_url.is_none() {
                    self.feed.itunes_new_feed_url = Some(finalized);
                }
            }
            CaptureTarget::AuthorName => {
                if self.author_buf.name.is_none() {
                    self.author_buf.name = Some(finalized);
                }
            }
            CaptureTarget::AuthorEmail => {
                if self.author_buf.email.is_none() {
                    self.author_buf.email = Some(finalized);
                }
            }
            CaptureTarget::EntryGuid { is_permalink } => {
                if let Some(ref mut entry) = self.current_entry
                    && !entry.has_explicit_guid
                {
                    entry.guid = Some(finalized);
                    entry.has_explicit_guid = true;
                    entry.guid_is_not_permalink = !is_permalink;
                }
            }
            CaptureTarget::EntryTitle => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.title.is_none()
                {
                    entry.title = Some(finalized);
                }
            }
            CaptureTarget::EntryMediaTitle => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.media_title.is_none()
                {
                    entry.media_title = Some(finalized);
                }
            }
            CaptureTarget::EntryLink => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.links.len() < MAX_LINKS
                {
                    entry.links.push(RawXmlLink {
                        href: finalized,
                        rel: None,
                        media_type: None,
                        xml_base: capture.xml_base,
                    });
                }
            }
            CaptureTarget::EntrySummary => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.summary.is_none()
                {
                    entry.summary = Some(finalized);
                    entry.summary_is_plain_text = capture.mode == CaptureMode::AtomPlainText;
                }
            }
            CaptureTarget::EntryContent => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.content_html.is_none()
                {
                    entry.content_html = Some(finalized);
                    entry.content_is_plain_text = capture.mode == CaptureMode::AtomPlainText;
                }
            }
            CaptureTarget::EntryItunesSummary => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.itunes_summary.is_none()
                {
                    entry.itunes_summary = Some(finalized);
                }
            }
            CaptureTarget::EntryItunesSubtitle => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.itunes_subtitle.is_none()
                {
                    entry.itunes_subtitle = Some(finalized);
                }
            }
            CaptureTarget::EntryMediaDescription => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.media_description.is_none()
                {
                    entry.media_description = Some(finalized);
                }
            }
            CaptureTarget::EntryPublished => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.published_at.is_none()
                {
                    entry.published_at = parse_feed_date(&finalized);
                }
            }
            CaptureTarget::EntryUpdated => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.updated_at.is_none()
                {
                    entry.updated_at = parse_feed_date(&finalized);
                }
            }
            CaptureTarget::EntryDcCreator => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.author_count() < MAX_AUTHORS
                {
                    push_unique_author(&mut entry.named_authors, &finalized);
                }
            }
            CaptureTarget::EntryItunesAuthor => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.itunes_author.is_none()
                {
                    entry.itunes_author = Some(finalized);
                }
            }
            CaptureTarget::EntryDuration => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.itunes_duration_secs.is_none()
                {
                    entry.itunes_duration_secs = parse_duration_secs(&finalized);
                }
            }
            CaptureTarget::EntryArxivDoi => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.arxiv_doi.is_none()
                {
                    entry.arxiv_doi = Some(finalized);
                }
            }
            CaptureTarget::EntryYtVideoId => {
                if let Some(ref mut entry) = self.current_entry
                    && entry.yt_video_id.is_none()
                {
                    entry.yt_video_id = Some(finalized);
                }
            }
        }
    }

    fn finish(mut self) -> Result<RawXmlFeed> {
        if !self.saw_root {
            bail!("Feed XML is empty or missing a supported root element");
        }
        if let Some(capture) = self.active_capture.take() {
            self.commit_capture(capture);
        }
        if self.current_entry.is_some() {
            self.finish_current_entry();
        }
        if self.feed.description.is_empty()
            && let Some(fallback) =
                self.feed.itunes_summary.take().or_else(|| self.feed.itunes_subtitle.take())
        {
            self.feed.description = fallback;
        }
        if self.feed.language.is_empty()
            && let Some(lang) = self.feed.xml_lang.take()
        {
            self.feed.language = lang;
        }
        Ok(self.feed)
    }
}

impl ActiveCapture {
    const fn is_xhtml_mode(&self) -> bool {
        matches!(self.mode, CaptureMode::AtomXhtmlMarkup | CaptureMode::AtomXhtmlText)
    }

    const fn treats_void_tags_as_empty(&self) -> bool {
        matches!(
            self.mode,
            CaptureMode::RawHtml | CaptureMode::PlainText | CaptureMode::AtomHtmlText
        )
    }

    const fn serializes_markup(&self) -> bool {
        self.is_xhtml_mode()
            || (matches!(self.mode, CaptureMode::RawHtml) && !self.open_tags.is_empty())
    }

    fn has_open_tag_matching(&self, local: &str) -> bool {
        self.open_tags.iter().any(|t| t.eq_ignore_ascii_case(local))
    }

    fn append_text(&mut self, text: &str) {
        if self.buf.len() >= self.max_bytes {
            return;
        }
        if self.serializes_markup() {
            let mut escaped = String::with_capacity(text.len());
            push_escaped_html(&mut escaped, text);
            push_str_capped(&mut self.buf, &escaped, self.max_bytes);
        } else {
            push_str_capped(&mut self.buf, text, self.max_bytes);
        }
    }

    fn append_cdata(&mut self, cdata: &str) {
        if self.buf.len() >= self.max_bytes {
            return;
        }
        if self.is_xhtml_mode() {
            let mut escaped = String::with_capacity(cdata.len());
            push_escaped_html(&mut escaped, cdata);
            push_str_capped(&mut self.buf, &escaped, self.max_bytes);
        } else {
            push_str_capped(&mut self.buf, cdata, self.max_bytes);
        }
    }

    fn append_boundary_space(&mut self) {
        if !self.buf.is_empty() && !self.buf.ends_with(char::is_whitespace) {
            push_str_capped(&mut self.buf, " ", self.max_bytes);
        }
    }

    fn append_start_child(&mut self, local: &str, tag: &BytesStart<'_>) {
        if self.is_xhtml_mode()
            && self.open_tags.is_empty()
            && !self.skipped_xhtml_div
            && local.eq_ignore_ascii_case("div")
            && self.buf.trim().is_empty()
        {
            self.buf.clear();
            self.skipped_xhtml_div = true;
            self.open_tags.push(local.to_owned());
            return;
        }

        if self.open_tags.len() < MAX_CAPTURE_NESTING_DEPTH {
            self.open_tags.push(local.to_owned());
        }
        if matches!(self.mode, CaptureMode::PlainText)
            && crate::html::policy::is_block_or_break_tag_ignore_ascii_case(local)
        {
            self.append_boundary_space();
        }
        if (self.is_xhtml_mode() || matches!(self.mode, CaptureMode::RawHtml))
            && is_valid_html_tag_name(local)
        {
            let serialized = serialize_open_tag(local, tag, false);
            push_str_capped(&mut self.buf, &serialized, self.max_bytes);
        }
    }

    fn append_empty_child(&mut self, local: &str, tag: &BytesStart<'_>) {
        if self.is_xhtml_mode()
            && self.open_tags.is_empty()
            && !self.skipped_xhtml_div
            && local.eq_ignore_ascii_case("div")
            && self.buf.trim().is_empty()
        {
            self.buf.clear();
            self.skipped_xhtml_div = true;
            return;
        }

        if matches!(self.mode, CaptureMode::PlainText)
            && crate::html::policy::is_block_or_break_tag_ignore_ascii_case(local)
        {
            self.append_boundary_space();
        }
        if (self.is_xhtml_mode() || matches!(self.mode, CaptureMode::RawHtml))
            && is_valid_html_tag_name(local)
        {
            let is_void = is_html_void_element(local);
            let mut serialized = serialize_open_tag(local, tag, is_void);
            if !is_void {
                serialized.push_str("</");
                serialized.push_str(local);
                serialized.push('>');
            }
            push_str_capped(&mut self.buf, &serialized, self.max_bytes);
        }
    }

    fn append_end_child(&mut self, local: &str) {
        let Some(match_idx) = self.open_tags.iter().rposition(|t| t.eq_ignore_ascii_case(local))
        else {
            return;
        };

        while self.open_tags.len() > match_idx {
            let Some(popped) = self.open_tags.pop() else {
                break;
            };
            if self.open_tags.is_empty()
                && self.skipped_xhtml_div
                && popped.eq_ignore_ascii_case("div")
            {
                self.skipped_xhtml_div = false;
                continue;
            }
            if matches!(self.mode, CaptureMode::PlainText)
                && crate::html::policy::is_block_or_break_tag_ignore_ascii_case(&popped)
            {
                self.append_boundary_space();
            }
            if (self.is_xhtml_mode() || matches!(self.mode, CaptureMode::RawHtml))
                && is_valid_html_tag_name(&popped)
            {
                let close = format!("</{popped}>");
                push_str_capped(&mut self.buf, &close, self.max_bytes);
            }
        }
    }
}

pub(super) fn parse_xml_feed(content: &str, base_url: Option<&Url>) -> Result<RawXmlFeed> {
    let clean = content.strip_prefix('\u{FEFF}').unwrap_or(content);
    let mut reader = Reader::from_str(clean);
    reader.config_mut().check_end_names = false;

    let mut state = XmlFeedParserState::new(base_url);

    loop {
        if state.entry_limit_reached && state.current_entry.is_none() {
            break;
        }
        match reader.read_event() {
            Ok(Event::DocType(dt)) if !state.saw_root => {
                if xml_util::doctype_contains_external_entity(dt.as_ref()) {
                    bail!("External XML entities are not allowed in feed XML");
                }
            }
            Ok(Event::Start(tag)) => state.handle_open_tag(&tag, false)?,
            Ok(Event::Empty(tag)) => state.handle_open_tag(&tag, true)?,
            Ok(Event::Text(text)) => {
                if state.active_capture.is_some() || state.in_author {
                    state.handle_text(text.as_ref());
                }
            }
            Ok(Event::GeneralRef(entity)) => {
                if state.active_capture.is_some() || state.in_author {
                    let decoded = decode_feed_entity(&entity);
                    state.handle_text(&decoded);
                }
            }
            Ok(Event::CData(cdata)) => {
                if state.active_capture.is_some() || state.in_author {
                    state.handle_cdata(cdata.as_ref());
                }
            }
            Ok(Event::End(tag)) => {
                let qname = tag.name();
                state.handle_end_tag(qname.as_ref());
            }
            Ok(Event::Eof) => break,
            Err(err) => {
                if !state.saw_root {
                    bail!("Unable to parse feed XML: {err}");
                }
                break;
            }
            _ => {}
        }
    }

    state.finish()
}

/// Picks the preferred validated HTTP(S) content link for an item/entry.
///
/// Preference order:
/// 1. `rel="alternate"` (or omitted `rel`) with omitted or HTML/XHTML `type` (stripping `; params`)
/// 2. `rel="alternate"` (or omitted `rel`) with any other `type`
/// 3. Content fallback relations (`rel="canonical"`, `"related"`, or `"via"`)
///
/// Never selects non-content relations such as `self`, `replies`, `hub`, `edit`, `edit-media`,
/// `next`, `prev`, `previous`, `first`, `last`, `search`, `payment`, `license`, `service`,
/// `icon`, `stylesheet`, or `enclosure`.
#[must_use]
pub(super) fn select_preferred_link(links: &[RawXmlLink], feed_base: Option<&Url>) -> Option<Url> {
    let resolve = |link: &RawXmlLink| {
        let effective_base = link.xml_base.as_deref().or(feed_base);
        resolve_public_url(&link.href, effective_base)
    };
    let is_alternate =
        |link: &RawXmlLink| link.rel.as_deref().is_none_or(|r| r.eq_ignore_ascii_case("alternate"));
    let is_html_or_untyped = |link: &RawXmlLink| {
        link.media_type.as_deref().is_none_or(|mt| {
            let essence = mt.split(';').next().unwrap_or(mt).trim();
            essence.is_empty()
                || essence.eq_ignore_ascii_case("text/html")
                || essence.eq_ignore_ascii_case("application/xhtml+xml")
        })
    };
    let is_content_fallback = |link: &RawXmlLink| {
        link.rel.as_deref().is_some_and(|r| {
            r.eq_ignore_ascii_case("canonical")
                || r.eq_ignore_ascii_case("related")
                || r.eq_ignore_ascii_case("via")
        })
    };

    links
        .iter()
        .filter(|l| is_alternate(l) && is_html_or_untyped(l))
        .find_map(resolve)
        .or_else(|| links.iter().filter(|l| is_alternate(l)).find_map(resolve))
        .or_else(|| links.iter().filter(|l| is_content_fallback(l)).find_map(resolve))
}

/// Picks the feed-level base URL for resolving relative links, falling back to the caller-supplied
/// `feed_url` and finally a feed-level `rel="self"` link (never `rel="hub"` or `rel="replies"`).
#[must_use]
pub(super) fn select_feed_base_link(links: &[RawXmlLink], feed_url: Option<&Url>) -> Option<Url> {
    select_preferred_link(links, feed_url).or_else(|| feed_url.cloned()).or_else(|| {
        links
            .iter()
            .filter(|l| l.rel.as_deref().is_some_and(|r| r.eq_ignore_ascii_case("self")))
            .find_map(|link| {
                let effective_base = link.xml_base.as_deref().or(feed_url);
                resolve_public_url(&link.href, effective_base)
            })
    })
}

#[must_use]
pub fn parse_duration_secs(raw: &str) -> Option<i64> {
    parse_clock_duration_parts(raw, true).map(|(secs, _)| secs).filter(|&total| total > 0)
}

fn push_str_capped(dst: &mut String, src: &str, max_bytes: usize) {
    let remaining = max_bytes.saturating_sub(dst.len());
    if remaining == 0 {
        return;
    }
    if src.len() <= remaining {
        dst.push_str(src);
    } else {
        let end = src.floor_char_boundary(remaining);
        dst.push_str(&src[..end]);
    }
}

fn split_qname(raw: &str) -> (Option<&str>, &str) {
    match raw.split_once(':') {
        Some((prefix, local)) => (Some(prefix), local),
        None => (None, raw),
    }
}

fn is_prefix_eq(prefix: Option<&str>, expected: &str) -> bool {
    prefix.is_some_and(|p| p.eq_ignore_ascii_case(expected))
}

const fn is_supported_feed_root(local: &str) -> bool {
    local.eq_ignore_ascii_case("rss")
        || local.eq_ignore_ascii_case("rdf")
        || local.eq_ignore_ascii_case("feed")
}

fn is_html_void_element(local: &str) -> bool {
    if local.bytes().any(|b| b.is_ascii_uppercase()) {
        is_void_tag(&local.to_ascii_lowercase())
    } else {
        is_void_tag(local)
    }
}

fn is_valid_html_tag_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    bytes.first().is_some_and(u8::is_ascii_alphabetic)
        && bytes.iter().all(|&b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn is_valid_attr_name(name: &str) -> bool {
    !name.is_empty()
        && !name.bytes().any(|b| {
            b.is_ascii_whitespace() || matches!(b, b'"' | b'\'' | b'<' | b'>' | b'/' | b'=')
        })
}

fn starts_with_ignore_ascii_case(s: &str, prefix: &str) -> bool {
    s.get(..prefix.len()).is_some_and(|p| p.eq_ignore_ascii_case(prefix))
}

fn is_ignored_container(prefix: Option<&str>, local: &str) -> bool {
    local.eq_ignore_ascii_case("textinput")
        || local.eq_ignore_ascii_case("contributor")
        || (is_prefix_eq(prefix, "itunes") && local.eq_ignore_ascii_case("owner"))
        || local.eq_ignore_ascii_case("skiphours")
        || local.eq_ignore_ascii_case("skipdays")
}

fn atom_text_capture_mode(tag: &BytesStart<'_>) -> CaptureMode {
    let Some(raw_type) = xml_util::find_non_empty_attr(tag, "type") else {
        return CaptureMode::PlainText;
    };
    let essence = raw_type.split(';').next().unwrap_or(&raw_type).trim();
    if essence.eq_ignore_ascii_case("html") || essence.eq_ignore_ascii_case("text/html") {
        CaptureMode::AtomHtmlText
    } else if essence.eq_ignore_ascii_case("xhtml")
        || essence.eq_ignore_ascii_case("application/xhtml+xml")
    {
        CaptureMode::AtomXhtmlText
    } else {
        CaptureMode::PlainText
    }
}

fn atom_html_capture_mode(tag: &BytesStart<'_>) -> CaptureMode {
    let Some(raw_type) = xml_util::find_non_empty_attr(tag, "type") else {
        return CaptureMode::RawHtml;
    };
    let essence = raw_type.split(';').next().unwrap_or(&raw_type).trim();
    if essence.eq_ignore_ascii_case("xhtml")
        || essence.eq_ignore_ascii_case("application/xhtml+xml")
    {
        CaptureMode::AtomXhtmlMarkup
    } else if essence.eq_ignore_ascii_case("text") || essence.eq_ignore_ascii_case("text/plain") {
        CaptureMode::AtomPlainText
    } else {
        CaptureMode::RawHtml
    }
}

fn parse_positive_i64_attr(tag: &BytesStart<'_>, name: &str) -> Option<i64> {
    xml_util::find_non_empty_attr(tag, name)?.parse::<i64>().ok().filter(|&n| n > 0)
}

fn parse_raw_media_tag(
    tag: &BytesStart<'_>,
    is_media_content: bool,
    xml_base: Option<Rc<Url>>,
) -> Option<RawXmlMedia> {
    let url = xml_util::find_non_empty_attr(tag, "url")
        .or_else(|| xml_util::find_non_empty_attr(tag, "href"))?;
    let mime_type = xml_util::find_non_empty_attr(tag, "type")
        .map(|m| m.to_ascii_lowercase())
        .filter(|m| !m.is_empty() && m.len() <= 128);
    let medium = xml_util::find_non_empty_attr(tag, "medium").map(|m| m.to_ascii_lowercase());
    let file_size =
        parse_positive_i64_attr(tag, "length").or_else(|| parse_positive_i64_attr(tag, "fileSize"));
    let duration_secs =
        xml_util::find_non_empty_attr(tag, "duration").and_then(|d| parse_duration_secs(&d));
    Some(RawXmlMedia {
        url,
        mime_type,
        medium,
        file_size,
        duration_secs,
        is_media_content,
        xml_base,
    })
}

fn parse_raw_psc_chapter(tag: &BytesStart<'_>, xml_base: Option<Rc<Url>>) -> Option<RawXmlChapter> {
    let start_raw = xml_util::find_non_empty_attr(tag, "start")?;
    let start_ms = parse_podlove_timestamp_ms(&start_raw)?;
    let raw_title = xml_util::find_non_empty_attr(tag, "title")?;
    let title = normalize_plain_text(&raw_title);
    if title.is_empty() {
        return None;
    }
    let href = xml_util::find_non_empty_attr(tag, "href")
        .map(|raw| RawXmlUrl { raw, xml_base: xml_base.clone() });
    let image = xml_util::find_non_empty_attr(tag, "image").map(|raw| RawXmlUrl { raw, xml_base });
    Some(RawXmlChapter { title, start_ms, href, image })
}

fn serialize_open_tag(local_name: &str, tag: &BytesStart<'_>, self_closing: bool) -> String {
    let mut out = String::with_capacity(local_name.len() + 16);
    out.push('<');
    out.push_str(local_name);
    for (k, v) in xml_util::iter_attrs(tag) {
        if k.eq_ignore_ascii_case("xmlns")
            || starts_with_ignore_ascii_case(k, "xmlns:")
            || !is_valid_attr_name(k)
        {
            continue;
        }
        out.push(' ');
        out.push_str(k);
        out.push_str("=\"");
        push_escaped_html(&mut out, &v);
        out.push('"');
    }
    if self_closing {
        out.push_str("/>");
    } else {
        out.push('>');
    }
    out
}

pub(super) fn push_unique_author(out: &mut Vec<String>, candidate: &str) {
    let trimmed = candidate.trim();
    if trimmed.is_empty() {
        return;
    }
    if !out.iter().any(|existing| existing.eq_ignore_ascii_case(trimmed)) {
        out.push(trimmed.to_owned());
    }
}

/// Parses RSS `<author>` text such as `"alice@example.com (Alice Smith)"`,
/// `"Alice Smith <alice@example.com>"`, `"alice@example.com"`, or `"Alice Smith"`.
///
/// Returns `(display_name, is_bare_email)`.
fn parse_rss_author_text(raw: &str) -> Option<(String, bool)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    if let Some(without_close) = trimmed.strip_suffix(')')
        && let Some((before, inside)) = without_close.split_once('(')
    {
        let before = before.trim();
        let inside = inside.trim();
        if looks_like_email(before) {
            return if inside.is_empty() {
                Some((before.to_owned(), true))
            } else {
                Some((inside.to_owned(), false))
            };
        }
        if looks_like_email(inside) && !before.is_empty() {
            return Some((before.to_owned(), false));
        }
    }

    if let Some(without_gt) = trimmed.strip_suffix('>')
        && let Some((before, inside)) = without_gt.split_once('<')
    {
        let before = before.trim().trim_matches('"').trim();
        let inside = inside.trim();
        if looks_like_email(inside) {
            return if before.is_empty() {
                Some((inside.to_owned(), true))
            } else {
                Some((before.to_owned(), false))
            };
        }
    }

    if looks_like_email(trimmed) {
        return Some((trimmed.to_owned(), true));
    }

    Some((trimmed.to_owned(), false))
}

fn looks_like_email(s: &str) -> bool {
    if s.chars().any(char::is_whitespace) {
        return false;
    }
    let Some((local, domain)) = s.split_once('@') else {
        return false;
    };
    !local.is_empty() && !domain.is_empty() && !domain.contains('@')
}

fn decode_feed_entity(entity: &BytesRef<'_>) -> Cow<'static, str> {
    let name = entity.as_ref();
    xml_util::resolve_entity_name(name).unwrap_or_else(|| Cow::Owned(format!("&{name};")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_xml_feed_title_and_plain_text_normalization() {
        assert_eq!(normalize_plain_text("<em>Rust</em> &amp; Systems"), "Rust & Systems");
        assert_eq!(normalize_plain_text("<p>First</p><p>Second<br>Line</p>"), "First Second Line");
        assert_eq!(
            normalize_plain_text("<!-- hidden --><script>evil()</script>Safe &mdash; Title"),
            "Safe \u{2014} Title"
        );
        assert_eq!(
            normalize_plain_text("Alpha A &#0; &#x0; <b>Beta</b>"),
            "Alpha A &#0; &#x0; Beta"
        );
        assert_eq!(
            normalize_title_text("<span class=\"x\"><i>Nature</i></span> &amp; Systems"),
            "<i>Nature</i> & Systems"
        );
    }
}
