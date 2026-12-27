use std::{
    collections::{HashMap, HashSet},
    hash::BuildHasher,
};

use jiff::civil::Date;
use serde::{Deserialize, Serialize};
use url::Url;

use crate::{
    domain::{EntryKind, FeedType},
    identity::canonicalize_url_match_key,
    identity_norm::fold_latin_diacritics_lowercase,
    media_urls::{
        extract_youtube_channel_id, extract_youtube_feed_channel_id, extract_youtube_video_id,
        is_valid_youtube_handle, is_youtube_any_host, is_youtube_host,
    },
    simulcast::{EntryLinkOrigin, canonical_link_pair, sanitize_link_confidence},
    url_guard::starts_with_http_scheme_ci,
};

/// Maximum distinct cross-feed target entries a single entry may reference via Tier-1 URL links
/// before it is treated as a linkdump/newsletter roundup and skipped.
pub const TIER1_MAX_CROSS_LINKS_PER_ENTRY: usize = 3;

/// Maximum publish-date gap (21 days) allowing a Tier-1 explicit cross-link without title overlap.
pub const TIER1_MAX_DATE_DIFF_SECS: i64 = 21 * 86_400;

/// Minimum core-title token overlap required for a Tier-1 cross-link outside the 21-day window.
const TIER1_MIN_TITLE_OVERLAP_FALLBACK: f64 = 0.45;

/// Standard Tier-2 publish-date window (35 days).
const TIER2_MAX_DATE_DIFF_SECS: i64 = 35 * 86_400;

/// Extended Tier-2 publish-date window (90 days) when BOTH exact core title AND episode number match.
pub const TIER2_EXTENDED_DATE_DIFF_SECS: i64 = 90 * 86_400;

/// Minimum confidence score accepted by the Tier-2 structured content matcher.
const TIER2_MIN_CONFIDENCE: f64 = 0.78;

/// Why two subscribed feeds of different [`FeedType`]s were discovered as a simulcast pair.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
pub enum FeedMatchReason {
    SiteUrlYoutubeMatch,
    ExactNormalizedTitle,
    ObservedCrossLinks,
    SharedDomainAndTitle,
    PartialTitleOverlap,
}

/// Pure metadata snapshot of a subscribed feed for [`discover_feed_links`].
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedMatchCandidate {
    pub id: String,
    pub title: String,
    pub source_type: FeedType,
    pub feed_url: String,
    pub site_url: Option<String>,
}

/// Discovered cross-type feed pair (either high-confidence auto-link or user-confirm suggestion).
#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DiscoveredFeedLink {
    pub feed_a_id: String,
    pub feed_b_id: String,
    pub reason: FeedMatchReason,
    pub confidence: f64,
    pub observed_cross_links: u32,
}

/// Output of [`discover_feed_links`].
#[derive(Debug, Default, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedLinkDiscovery {
    pub auto_links: Vec<DiscoveredFeedLink>,
    pub suggestions: Vec<DiscoveredFeedLink>,
}

/// Pure metadata snapshot of a feed entry for Tier-1 / Tier-2 simulcast matching.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EntryMatchCandidate {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub summary: Option<String>,
    pub published_at_secs: Option<i64>,
    pub duration_secs: Option<i64>,
    pub feed_id: String,
    pub feed_title: String,
    pub feed_type: FeedType,
}

/// Scored candidate entry pair returned by [`match_linked_feed_entries`].
#[derive(Debug, Clone, PartialEq)]
pub struct ScoredEntryMatch {
    pub entry_a_id: String,
    pub entry_b_id: String,
    pub origin: EntryLinkOrigin,
    pub confidence: f64,
    pub reason: String,
}

/// Generic hosting / media network / social domains that MUST NOT trigger `SharedDomainAndTitle`.
const GENERIC_HOSTING_DOMAINS: &[&str] = &[
    "abc.net.au",
    "abcnews.go.com",
    "acast.com",
    "amazonaws.com",
    "anchor.fm",
    "apple.com",
    "archive.org",
    "arstechnica.com",
    "art19.com",
    "arxiv.org",
    "audioboom.com",
    "bandcamp.com",
    "bbc.co.uk",
    "bbc.com",
    "bearblog.dev",
    "beehiiv.com",
    "blogger.com",
    "blogspot.com",
    "bloomberg.com",
    "blubrry.com",
    "bsky.app",
    "buttondown.com",
    "buttondown.email",
    "buymeacoffee.com",
    "buzzsprout.com",
    "captivate.fm",
    "castos.com",
    "cbc.ca",
    "cbsnews.com",
    "chtbl.com",
    "cloudfront.net",
    "cnn.com",
    "convertkit.com",
    "discord.com",
    "discord.gg",
    "earwolf.com",
    "economist.com",
    "facebook.com",
    "feedburner.com",
    "feedpress.me",
    "feedproxy.google.com",
    "fireside.fm",
    "fly.dev",
    "foxnews.com",
    "ghost.io",
    "gimletmedia.com",
    "github.com",
    "github.io",
    "gitlab.io",
    "google.com",
    "googleapis.com",
    "headgum.com",
    "herokuapp.com",
    "iheart.com",
    "instagram.com",
    "ivoox.com",
    "kit.com",
    "ko-fi.com",
    "libsyn.com",
    "linkedin.com",
    "linktr.ee",
    "mailchimp.com",
    "mastodon.social",
    "maximumfun.org",
    "medium.com",
    "megaphone.fm",
    "megaphone.link",
    "nbcnews.com",
    "netlify.app",
    "newyorker.com",
    "notion.site",
    "notion.so",
    "npr.org",
    "nytimes.com",
    "omny.fm",
    "omnystudio.com",
    "op3.dev",
    "overcast.fm",
    "pages.dev",
    "patreon.com",
    "pbs.org",
    "pca.st",
    "pinecast.com",
    "pocketcasts.com",
    "pod.co",
    "podbay.fm",
    "podbean.com",
    "podigee.io",
    "podnews.net",
    "podomatic.com",
    "podtrac.com",
    "prx.org",
    "pushkin.fm",
    "radiotopia.fm",
    "redcircle.com",
    "reddit.com",
    "relay.fm",
    "revue.co",
    "rss.com",
    "simplecast.com",
    "siriusxm.com",
    "slate.com",
    "soundcloud.com",
    "spotify.com",
    "spotify.link",
    "spreaker.com",
    "squarespace.com",
    "substack.com",
    "techcrunch.com",
    "theatlantic.com",
    "theguardian.com",
    "theverge.com",
    "threads.net",
    "tiktok.com",
    "transistor.fm",
    "tumblr.com",
    "twit.tv",
    "twitch.tv",
    "twitter.com",
    "vercel.app",
    "vimeo.com",
    "vox.com",
    "washingtonpost.com",
    "weebly.com",
    "wired.com",
    "wixsite.com",
    "wondery.com",
    "wordpress.com",
    "wsj.com",
    "x.com",
    "youtu.be",
    "youtube.com",
    "zencastr.com",
];

/// Domains ignored during Tier-1 cross-link extraction (social profiles, support links, directory
/// listings, and boilerplate ad/privacy links).
const TIER1_BOILERPLATE_DOMAINS: &[&str] = &[
    "amazon.com",
    "amzn.to",
    "bsky.app",
    "buymeacoffee.com",
    "discord.com",
    "discord.gg",
    "facebook.com",
    "fb.com",
    "gofundme.com",
    "iheart.com",
    "instagram.com",
    "itunes.apple.com",
    "ko-fi.com",
    "linkedin.com",
    "linktr.ee",
    "mastodon.social",
    "megaphone.fm",
    "omnystudio.com",
    "open.spotify.com",
    "patreon.com",
    "paypal.com",
    "paypal.me",
    "podcasts.apple.com",
    "t.me",
    "threads.net",
    "tiktok.com",
    "twitter.com",
    "venmo.com",
    "x.com",
];

/// Known HTML tag names stripped from titles/summaries while preserving non-HTML angle-bracketed
/// names such as `<datasette-lite>`.
const KNOWN_HTML_TAGS: &[&str] = &[
    "a",
    "abbr",
    "b",
    "blockquote",
    "br",
    "code",
    "del",
    "div",
    "em",
    "figcaption",
    "figure",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "hr",
    "i",
    "iframe",
    "img",
    "ins",
    "li",
    "mark",
    "ol",
    "p",
    "pre",
    "q",
    "s",
    "script",
    "small",
    "span",
    "strong",
    "style",
    "sub",
    "sup",
    "table",
    "tbody",
    "td",
    "th",
    "thead",
    "tr",
    "u",
    "ul",
];

/// Generic feed-title descriptors stripped when building feed base names for containment checks.
const FEED_TITLE_NOISE_WORDS: &[&str] = &[
    "a", "an", "and", "blog", "channel", "feed", "of", "official", "podcast", "rss", "show", "the",
    "videos", "weblog", "with", "youtube",
];

/// Minimal functional stopword list for entry core-title comparison (intentionally excludes
/// question/content words like `ask`, `me`, `anything`, `how`, `why`, `what`, `who`, `not`, `no`,
/// and month/year tokens).
const CONTENT_STOPWORDS: &[&str] = &[
    "a", "about", "an", "and", "are", "as", "at", "be", "been", "but", "by", "did", "do", "does",
    "for", "from", "in", "into", "is", "it", "its", "of", "on", "or", "our", "that", "the", "this",
    "to", "was", "we", "were", "with", "you", "your",
];

/// Generic show/episode affix keywords allowed inside a stripped prefix/suffix segment.
const GENERIC_AFFIX_WORDS: &[&str] = &[
    "audio",
    "bonus",
    "clip",
    "ep",
    "episode",
    "full",
    "interview",
    "live",
    "official",
    "podcast",
    "premises",
    "season",
    "series",
    "show",
    "special",
    "the",
    "video",
    "with",
];

/// Maximum allowed day drift between two explicit calendar dates appearing in paired titles
/// (permits recording-vs-publish timezone/weekend offsets such as Thu recording vs Sat release
/// while hard-vetoing distinct weekly episodes 7+ days apart).
const MAX_TITLE_DATE_DRIFT_DAYS: i32 = 3;

/// Neutral show/format words allowed inside a bare episode-number-only title (intentionally
/// excludes sub-series or variant qualifiers such as `bonus`, `special`, `premises`, `clip`, or
/// `interview` so variants never match the main numbered episode).
const NEUTRAL_EPISODE_TITLE_WORDS: &[&str] =
    &["audio", "ep", "episode", "full", "official", "podcast", "show", "video"];

/// Connector stopwords allowed inside a bare show+episode-number title even when not explicitly
/// present in the feed title (intentionally omits pronouns/verbs like `we`, `you`, `was` so
/// spin-off sub-series such as `We Made It Weird` cannot masquerade as `You Made It Weird`).
const BARE_SHOW_CONNECTOR_WORDS: &[&str] =
    &["a", "an", "and", "for", "in", "of", "on", "the", "to", "with"];

/// Calendar month names and standard abbreviations mapped to month numbers `1..=12` for pure
/// calendar-date edge segments (e.g. `The Skeptics Guide #1120 - Dec 26 2026`).
const CALENDAR_MONTH_NAMES: &[(&str, i8)] = &[
    ("apr", 4),
    ("april", 4),
    ("aug", 8),
    ("august", 8),
    ("dec", 12),
    ("december", 12),
    ("feb", 2),
    ("february", 2),
    ("jan", 1),
    ("january", 1),
    ("jul", 7),
    ("july", 7),
    ("jun", 6),
    ("june", 6),
    ("mar", 3),
    ("march", 3),
    ("may", 5),
    ("nov", 11),
    ("november", 11),
    ("oct", 10),
    ("october", 10),
    ("sep", 9),
    ("sept", 9),
    ("september", 9),
];

/// Weekday names and standard abbreviations allowed as an optional prefix inside a pure date
/// edge segment (e.g. `Sat, Dec 26, 2026`).
const CALENDAR_WEEKDAY_NAMES: &[&str] = &[
    "fri",
    "friday",
    "mon",
    "monday",
    "sat",
    "saturday",
    "sun",
    "sunday",
    "thu",
    "thur",
    "thurs",
    "thursday",
    "tue",
    "tues",
    "tuesday",
    "wed",
    "wednesday",
    "weds",
];

/// Preview/trailer/clip marker words that veto matching a clip/teaser against a full episode
/// when present in only one title (especially when `YouTube` duration metadata is absent).
const PREVIEW_OR_CLIP_MARKERS: &[&str] = &[
    "clip",
    "clips",
    "highlight",
    "highlights",
    "preview",
    "promo",
    "short",
    "shorts",
    "teaser",
    "trailer",
];

/// Common two-label public suffixes for lightweight offline registrable-domain extraction.
const TWO_LABEL_PUBLIC_SUFFIXES: &[&str] = &[
    "ac.uk", "co.il", "co.jp", "co.kr", "co.nz", "co.uk", "co.za", "com.au", "com.br", "com.cn",
    "com.mx", "com.sg", "com.tr", "com.tw", "edu.au", "go.jp", "gov.au", "gov.uk", "ne.jp",
    "net.au", "or.jp", "org.au", "org.uk",
];

/// Decodes HTML entities and strips ONLY recognized HTML tags (`<p>`, `</a>`, `<br/>`, etc.) in
/// strictly linear `O(N)` time, leaving non-HTML angle-bracketed identifiers like `<datasette-lite>`
/// intact so their words tokenize cleanly as `datasette lite`.
fn clean_known_html_tags(raw: &str) -> String {
    let decoded = crate::xml_util::decode_html_entities(raw);
    let mut out = String::with_capacity(decoded.len());
    let bytes = decoded.as_bytes();
    let mut idx = 0;
    // Cached position of the next `>` strictly after `idx` so adversarial `<<<<...` runs in O(N).
    let mut cached_gt: Option<usize> = None;
    let mut no_more_gt = false;

    while idx < bytes.len() {
        if bytes[idx] == b'<' && !no_more_gt {
            let gt_pos = match cached_gt {
                Some(pos) if pos > idx => Some(pos),
                _ => decoded[idx + 1..].find('>').map_or_else(
                    || {
                        no_more_gt = true;
                        None
                    },
                    |rel| {
                        let abs = idx + 1 + rel;
                        cached_gt = Some(abs);
                        Some(abs)
                    },
                ),
            };
            if let Some(close_abs) = gt_pos {
                let inside = &decoded[idx + 1..close_abs];
                let trimmed_inside = inside.trim();
                let tag_part = trimmed_inside.strip_prefix('/').unwrap_or(trimmed_inside);
                let tag_name = tag_part
                    .split(|c: char| c.is_whitespace() || c == '/')
                    .next()
                    .unwrap_or("")
                    .to_ascii_lowercase();
                if KNOWN_HTML_TAGS.binary_search(&tag_name.as_str()).is_ok() {
                    out.push(' ');
                    idx = close_abs + 1;
                    continue;
                }
            }
        }
        if let Some(ch) = decoded[idx..].chars().next() {
            out.push(ch);
            idx += ch.len_utf8();
        } else {
            break;
        }
    }
    out
}

/// Folds Latin/Greek/Cyrillic diacritics and lowercases `raw` while preserving CJK, Hebrew,
/// Arabic, and other non-ASCII scripts, then strips possessive `'s` / `’s` and folds apostrophes.
pub(crate) fn fold_and_clean_text(raw: &str) -> String {
    let tag_cleaned = clean_known_html_tags(raw);
    let folded = fold_latin_diacritics_lowercase(&tag_cleaned);
    let mut out = String::with_capacity(folded.len());
    let chars: Vec<char> = folded.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let ch = chars[i];
        if matches!(ch, '\'' | '\u{2019}' | '\u{2018}') {
            let prev_alnum = i > 0 && chars[i - 1].is_alphanumeric();
            let next_is_s = i + 1 < chars.len() && chars[i + 1] == 's';
            let after_s_boundary = i + 2 >= chars.len() || !chars[i + 2].is_alphanumeric();
            if prev_alnum && next_is_s && after_s_boundary {
                // Strip possessive `'s` (e.g. `carroll's` -> `carroll`, `godel's` -> `godel`).
                i += 2;
                continue;
            }
            if prev_alnum && i + 1 < chars.len() && chars[i + 1].is_alphanumeric() {
                // Drop contraction apostrophe inside a word (`don't` -> `dont`).
                i += 1;
                continue;
            }
        }
        if ch == ',' {
            // Collapse single-group thousands commas (`1,000` -> `1000`) while leaving multi-group
            // numbers and date commas (`Dec 26, 2026`, `26,2026`) untouched.
            let prev_group_ok = (1..=3).any(|len| {
                i >= len
                    && chars[i - len..i].iter().all(char::is_ascii_digit)
                    && (i == len
                        || (!chars[i - len - 1].is_ascii_digit() && chars[i - len - 1] != ','))
            });
            let after_three_digits = i + 3 < chars.len()
                && chars[i + 1].is_ascii_digit()
                && chars[i + 2].is_ascii_digit()
                && chars[i + 3].is_ascii_digit()
                && (i + 4 >= chars.len()
                    || (!chars[i + 4].is_ascii_digit() && chars[i + 4] != ','));
            if prev_group_ok && after_three_digits {
                i += 1;
                continue;
            }
        }
        out.push(ch);
        i += 1;
    }
    out
}

/// Normalizes a feed or entry title to lowercase Unicode alphanumeric characters only, folding
/// Latin diacritics while preserving CJK/Hebrew/Arabic/Cyrillic/Greek scripts.
#[must_use]
fn normalize_alnum_key(raw: &str) -> String {
    let folded = fold_and_clean_text(raw);
    folded.chars().filter(|c| c.is_alphanumeric()).collect()
}

pub(crate) fn tokenize_alnum(folded: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for ch in folded.chars() {
        if ch.is_alphanumeric() {
            current.push(ch);
        } else if !current.is_empty() {
            tokens.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

pub(crate) fn is_content_stopword(tok: &str) -> bool {
    CONTENT_STOPWORDS.binary_search(&tok).is_ok()
}

fn is_feed_noise_word(tok: &str) -> bool {
    FEED_TITLE_NOISE_WORDS.binary_search(&tok).is_ok()
}

fn is_generic_affix_word(tok: &str) -> bool {
    GENERIC_AFFIX_WORDS.binary_search(&tok).is_ok()
}

fn is_preview_or_clip_marker(tok: &str) -> bool {
    PREVIEW_OR_CLIP_MARKERS.binary_search(&tok).is_ok()
}

pub(crate) fn has_preview_or_clip_marker(raw: &str) -> bool {
    let folded = fold_and_clean_text(raw);
    tokenize_alnum(&folded).iter().any(|tok| is_preview_or_clip_marker(tok))
}

fn has_asymmetric_preview_or_clip_marker(raw_a: &str, raw_b: &str) -> bool {
    has_preview_or_clip_marker(raw_a) != has_preview_or_clip_marker(raw_b)
}

pub(crate) fn has_non_latin_script(text: &str) -> bool {
    text.chars().any(|c| c.is_alphabetic() && !c.is_ascii())
}

pub(crate) fn is_clip_duration_mismatch(d1: Option<i64>, d2: Option<i64>) -> bool {
    if let (Some(first_dur), Some(second_dur)) = (d1, d2)
        && first_dur > 0
        && second_dur > 0
    {
        let shorter = first_dur.min(second_dur);
        let longer = first_dur.max(second_dur);
        #[allow(clippy::cast_precision_loss)]
        let ratio = (shorter as f64) / (longer as f64);
        return ratio < 0.55 && (shorter < 600 || longer.saturating_sub(shorter) > 1_200);
    }
    false
}

fn extract_domain_stem(effective_domain: &str) -> Option<String> {
    let lead = effective_domain.split('.').next()?;
    let key = normalize_alnum_key(lead);
    (key.chars().count() >= 6).then_some(key)
}

fn extract_effective_domain(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    let host = parsed.host_str()?.trim_end_matches('.').to_ascii_lowercase();
    if host.is_empty() || !host.contains('.') {
        return None;
    }
    // Reject IP literals as shared domains.
    if host.starts_with('[') || host.parse::<std::net::Ipv4Addr>().is_ok() {
        return None;
    }
    let stripped = host.strip_prefix("www.").unwrap_or(&host);
    let labels: Vec<&str> = stripped.split('.').filter(|s| !s.is_empty()).collect();
    if labels.len() < 2 {
        return None;
    }
    let last_two = format!("{}.{}", labels[labels.len() - 2], labels[labels.len() - 1]);
    if labels.len() >= 3 && TWO_LABEL_PUBLIC_SUFFIXES.binary_search(&last_two.as_str()).is_ok() {
        Some(format!("{}.{last_two}", labels[labels.len() - 3]))
    } else {
        Some(last_two)
    }
}

fn is_generic_hosting_domain(domain: &str) -> bool {
    GENERIC_HOSTING_DOMAINS.binary_search(&domain).is_ok()
}

fn is_tier1_boilerplate_url(parsed: &Url) -> bool {
    let Some(raw_host) = parsed.host_str() else {
        return true;
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    let host_no_www = host.strip_prefix("www.").unwrap_or(&host);
    if TIER1_BOILERPLATE_DOMAINS.iter().any(|&blocked| {
        host_no_www == blocked
            || host_no_www.ends_with(&format!(".{blocked}"))
            || host == blocked
            || host.ends_with(&format!(".{blocked}"))
    }) {
        return true;
    }
    // Keep YouTube video links (`/watch`, `/shorts`, `/live`, `youtu.be/<id>`), ignore channel/root pages.
    if is_youtube_any_host(Some(&host)) && extract_youtube_video_id(parsed).is_none() {
        return true;
    }
    false
}

/// Extracts a normalized `YouTube` `@handle` (or `/c/<name>` / `/user/<name>`) from a `YouTube`
/// URL (for example `https://www.youtube.com/@aboutlogic` -> `Some("aboutlogic")`).
#[must_use]
fn extract_youtube_handle_key(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || !is_youtube_host(parsed.host_str()) {
        return None;
    }
    let mut segments = parsed.path_segments()?.filter(|s| !s.is_empty());
    let first = segments.next()?;
    if let Some(handle_body) = first.strip_prefix('@') {
        if is_valid_youtube_handle(first) {
            let key = normalize_alnum_key(handle_body);
            return (!key.is_empty()).then_some(key);
        }
        return None;
    }
    if (first.eq_ignore_ascii_case("c") || first.eq_ignore_ascii_case("user"))
        && let Some(name) = segments.next()
    {
        let key = normalize_alnum_key(name);
        return (!key.is_empty()).then_some(key);
    }
    None
}

struct PreparedFeed<'a> {
    raw: &'a FeedMatchCandidate,
    alnum_title: String,
    raw_tokens: Vec<String>,
    stripped_tokens: Vec<String>,
    stripped_alnum: String,
    yt_channel_id: Option<String>,
    site_yt_channel_id: Option<String>,
    site_yt_handle: Option<String>,
    non_generic_domain: Option<String>,
    non_generic_domain_stem: Option<String>,
}

impl<'a> PreparedFeed<'a> {
    fn from_candidate(raw: &'a FeedMatchCandidate) -> Self {
        let alnum_title = normalize_alnum_key(&raw.title);
        let folded = fold_and_clean_text(&raw.title);
        let raw_tokens = tokenize_alnum(&folded);
        let stripped_tokens: Vec<String> =
            raw_tokens.iter().filter(|tok| !is_feed_noise_word(tok)).cloned().collect();
        let stripped_alnum: String = stripped_tokens.concat();

        let yt_channel_id = if raw.source_type == FeedType::Youtube {
            extract_youtube_feed_channel_id(&raw.feed_url)
                .or_else(|| raw.site_url.as_deref().and_then(extract_youtube_channel_id))
        } else {
            None
        };
        let site_yt_channel_id = raw.site_url.as_deref().and_then(extract_youtube_channel_id);
        let site_yt_handle = raw.site_url.as_deref().and_then(extract_youtube_handle_key);

        let non_generic_domain = raw
            .site_url
            .as_deref()
            .and_then(extract_effective_domain)
            .filter(|d| !is_generic_hosting_domain(d))
            .or_else(|| {
                extract_effective_domain(&raw.feed_url).filter(|d| !is_generic_hosting_domain(d))
            });
        let non_generic_domain_stem = non_generic_domain.as_deref().and_then(extract_domain_stem);

        Self {
            raw,
            alnum_title,
            raw_tokens,
            stripped_tokens,
            stripped_alnum,
            yt_channel_id,
            site_yt_channel_id,
            site_yt_handle,
            non_generic_domain,
            non_generic_domain_stem,
        }
    }
}

fn has_contiguous_token_subsequence(haystack: &[String], needle: &[String]) -> bool {
    if needle.is_empty() || needle.len() > haystack.len() {
        return false;
    }
    haystack.windows(needle.len()).any(|win| win == needle)
}

fn check_site_url_youtube_match(first: &PreparedFeed<'_>, second: &PreparedFeed<'_>) -> bool {
    let (yt, other) = match (first.raw.source_type, second.raw.source_type) {
        (FeedType::Youtube, t) if t != FeedType::Youtube => (first, second),
        (t, FeedType::Youtube) if t != FeedType::Youtube => (second, first),
        _ => return false,
    };
    if let (Some(yt_cid), Some(other_cid)) = (&yt.yt_channel_id, &other.site_yt_channel_id)
        && yt_cid == other_cid
    {
        return true;
    }
    if let Some(ref handle) = other.site_yt_handle
        && handle.chars().count() >= 4
        && (handle == &yt.alnum_title || yt.site_yt_handle.as_deref() == Some(handle.as_str()))
    {
        return true;
    }
    false
}

fn check_domain_stem_matches_title(first: &PreparedFeed<'_>, second: &PreparedFeed<'_>) -> bool {
    if let Some(ref stem) = first.non_generic_domain_stem
        && !second.alnum_title.is_empty()
        && stem == &second.alnum_title
    {
        return true;
    }
    if let Some(ref stem) = second.non_generic_domain_stem
        && !first.alnum_title.is_empty()
        && stem == &first.alnum_title
    {
        return true;
    }
    false
}

fn check_strong_title_containment(first: &PreparedFeed<'_>, second: &PreparedFeed<'_>) -> bool {
    let (shorter, longer) = if first.stripped_alnum.len() <= second.stripped_alnum.len() {
        (first, second)
    } else {
        (second, first)
    };
    let short_chars = shorter.stripped_alnum.chars().count();
    if shorter.stripped_tokens.len() >= 2
        && short_chars >= 6
        && has_contiguous_token_subsequence(&longer.stripped_tokens, &shorter.stripped_tokens)
    {
        return true;
    }
    // Also allow an exact multi-token prefix match on raw feed titles (e.g.
    // `Podcast Italiano` <-> `Podcast Italiano | Learn Italian (Intermediate & Advanced)`),
    // while blocking single-word generic tokens (`Criminal`, `Italiano`).
    let (raw_shorter, raw_longer) = if first.raw_tokens.len() <= second.raw_tokens.len() {
        (first, second)
    } else {
        (second, first)
    };
    raw_shorter.raw_tokens.len() >= 2
        && raw_shorter.alnum_title.chars().count() >= 6
        && raw_longer.raw_tokens.starts_with(&raw_shorter.raw_tokens)
}

fn feeds_have_identity_corroboration_prepared(
    first: &PreparedFeed<'_>,
    second: &PreparedFeed<'_>,
) -> bool {
    if first.raw.source_type == second.raw.source_type {
        return false;
    }
    if check_site_url_youtube_match(first, second) {
        return true;
    }
    if !first.alnum_title.is_empty()
        && !first.stripped_tokens.is_empty()
        && first.alnum_title == second.alnum_title
        && first.alnum_title.chars().count() >= 4
    {
        return true;
    }
    if first.non_generic_domain.is_some() && first.non_generic_domain == second.non_generic_domain {
        return true;
    }
    if check_domain_stem_matches_title(first, second) {
        return true;
    }
    check_strong_title_containment(first, second)
}

/// Returns `true` when two cross-type feeds share a strong identity signal.
///
/// Signals include `YouTube` handle/channel match, exact normalized title, shared non-generic
/// domain, domain stem matching title, or multi-token title containment.
#[must_use]
fn feeds_have_identity_corroboration(
    first: &FeedMatchCandidate,
    second: &FeedMatchCandidate,
) -> bool {
    if first.source_type == second.source_type {
        return false;
    }
    let prep_a = PreparedFeed::from_candidate(first);
    let prep_b = PreparedFeed::from_candidate(second);
    feeds_have_identity_corroboration_prepared(&prep_a, &prep_b)
}

/// Returns `true` when a validated Tier-1 explicit cross-link between entries in `first` and
/// `second` is eligible to be persisted as a simulcast `entry_links` row.
///
/// Prevents third-party linkblogs (e.g. `kottke.org`) or commentary blogs from merging their posts
/// into another creator's `YouTube` video or podcast on a 1-2 link mention.
#[must_use]
pub fn is_feed_pair_tier1_eligible(
    first: &FeedMatchCandidate,
    second: &FeedMatchCandidate,
    is_active_linked_feed_pair: bool,
    is_rejected_feed_pair: bool,
    observed_cross_links: usize,
) -> bool {
    if first.source_type == second.source_type || is_rejected_feed_pair {
        return false;
    }
    if is_active_linked_feed_pair || observed_cross_links >= 3 {
        return true;
    }
    feeds_have_identity_corroboration(first, second)
}

fn sort_discovered_feed_links(links: &mut [DiscoveredFeedLink]) {
    links.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| b.observed_cross_links.cmp(&a.observed_cross_links))
            .then_with(|| a.feed_a_id.as_bytes().cmp(b.feed_a_id.as_bytes()))
            .then_with(|| a.feed_b_id.as_bytes().cmp(b.feed_b_id.as_bytes()))
    });
}

enum FeedPairClassification {
    AutoLink(DiscoveredFeedLink),
    Suggestion(DiscoveredFeedLink),
}

fn classify_feed_pair(
    first: &PreparedFeed<'_>,
    second: &PreparedFeed<'_>,
    min_id: String,
    max_id: String,
    cross_count_usize: usize,
) -> Option<FeedPairClassification> {
    let cross_count = u32::try_from(cross_count_usize).unwrap_or(u32::MAX);

    // Auto-link rules (highest confidence first).
    if check_site_url_youtube_match(first, second) {
        return Some(FeedPairClassification::AutoLink(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::SiteUrlYoutubeMatch,
            confidence: 0.98,
            observed_cross_links: cross_count,
        }));
    }

    if !first.alnum_title.is_empty()
        && !first.stripped_tokens.is_empty()
        && first.alnum_title == second.alnum_title
        && first.alnum_title.chars().count() >= 4
    {
        return Some(FeedPairClassification::AutoLink(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::ExactNormalizedTitle,
            confidence: 0.95,
            observed_cross_links: cross_count,
        }));
    }

    let identity_corroborated = feeds_have_identity_corroboration_prepared(first, second);
    if (cross_count_usize >= 2 && identity_corroborated) || cross_count_usize >= 5 {
        #[allow(clippy::cast_precision_loss)]
        let bonus = (cross_count_usize.saturating_sub(2) as f64 * 0.02).min(0.08);
        return Some(FeedPairClassification::AutoLink(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::ObservedCrossLinks,
            confidence: sanitize_link_confidence(Some(0.90 + bonus)).unwrap_or(0.90),
            observed_cross_links: cross_count,
        }));
    }

    // Suggestion rules (surfaced for 1-click user confirmation).
    if cross_count_usize >= 3 || (cross_count_usize >= 1 && identity_corroborated) {
        return Some(FeedPairClassification::Suggestion(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::ObservedCrossLinks,
            confidence: 0.78,
            observed_cross_links: cross_count,
        }));
    }

    let shares_non_generic_domain = match (&first.non_generic_domain, &second.non_generic_domain) {
        (Some(dom_a), Some(dom_b)) => dom_a == dom_b,
        _ => false,
    };
    if shares_non_generic_domain {
        let first_set: HashSet<&str> = first.stripped_tokens.iter().map(String::as_str).collect();
        let shares_token = second
            .stripped_tokens
            .iter()
            .any(|tok| tok.chars().count() >= 3 && first_set.contains(tok.as_str()));
        let is_podcast_pair = first.raw.source_type == FeedType::Podcast
            || second.raw.source_type == FeedType::Podcast;
        if shares_token || is_podcast_pair {
            return Some(FeedPairClassification::Suggestion(DiscoveredFeedLink {
                feed_a_id: min_id,
                feed_b_id: max_id,
                reason: FeedMatchReason::SharedDomainAndTitle,
                confidence: if shares_token { 0.80 } else { 0.74 },
                observed_cross_links: cross_count,
            }));
        }
    }

    if check_domain_stem_matches_title(first, second) {
        return Some(FeedPairClassification::Suggestion(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::SharedDomainAndTitle,
            confidence: 0.76,
            observed_cross_links: cross_count,
        }));
    }

    if check_strong_title_containment(first, second) {
        return Some(FeedPairClassification::Suggestion(DiscoveredFeedLink {
            feed_a_id: min_id,
            feed_b_id: max_id,
            reason: FeedMatchReason::PartialTitleOverlap,
            confidence: 0.70,
            observed_cross_links: cross_count,
        }));
    }

    None
}

/// Discovers cross-type simulcast feed pairs, splitting high-confidence automatic links from
/// lower-confidence user-review suggestions.
///
/// - Never links or suggests two feeds of the same [`FeedType`].
/// - Skips every canonical pair already present in `existing_pairs` (`'linked'` or `'rejected'`).
#[must_use]
pub fn discover_feed_links<S1: BuildHasher, S2: BuildHasher>(
    feeds: &[FeedMatchCandidate],
    observed_cross_links: &HashMap<(String, String), usize, S1>,
    existing_pairs: &HashSet<(String, String), S2>,
) -> FeedLinkDiscovery {
    let prepared: Vec<PreparedFeed<'_>> = feeds.iter().map(PreparedFeed::from_candidate).collect();
    let mut discovery = FeedLinkDiscovery::default();

    for i in 0..prepared.len() {
        for j in (i + 1)..prepared.len() {
            let first = &prepared[i];
            let second = &prepared[j];
            if first.raw.source_type == second.raw.source_type {
                continue;
            }
            let Some((min_id, max_id)) = canonical_link_pair(&first.raw.id, &second.raw.id) else {
                continue;
            };
            let pair_key = (min_id.clone(), max_id.clone());
            if existing_pairs.contains(&pair_key) {
                continue;
            }

            let cross_count_usize = observed_cross_links.get(&pair_key).copied().unwrap_or(0);
            match classify_feed_pair(first, second, min_id, max_id, cross_count_usize) {
                Some(FeedPairClassification::AutoLink(link)) => discovery.auto_links.push(link),
                Some(FeedPairClassification::Suggestion(link)) => discovery.suggestions.push(link),
                None => {}
            }
        }
    }

    sort_discovered_feed_links(&mut discovery.auto_links);
    sort_discovered_feed_links(&mut discovery.suggestions);
    discovery
}

// ---------------------------------------------------------------------------
// Tier 1: Explicit Cross-Link Extraction & Guardrails
// ---------------------------------------------------------------------------

/// Finds the first ASCII case-insensitive occurrence of `needle_lower` (must be pure lowercase
/// ASCII bytes) in `haystack[start..]`, returning its absolute byte index.
fn find_ascii_ci(haystack: &[u8], start: usize, needle_lower: &[u8]) -> Option<usize> {
    if needle_lower.is_empty() || start + needle_lower.len() > haystack.len() {
        return None;
    }
    let first = needle_lower[0];
    let limit = haystack.len() - needle_lower.len();
    let mut i = start;
    while i <= limit {
        if haystack[i].to_ascii_lowercase() == first
            && haystack[i..i + needle_lower.len()].eq_ignore_ascii_case(needle_lower)
        {
            return Some(i);
        }
        i += 1;
    }
    None
}

fn scan_plain_http_urls(text: &str, out: &mut Vec<String>) {
    let bytes = text.as_bytes();
    let mut cursor = 0;
    while cursor < bytes.len() {
        let next_https = find_ascii_ci(bytes, cursor, b"https://");
        let next_http = find_ascii_ci(bytes, cursor, b"http://");
        let Some(start) = (match (next_https, next_http) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        }) else {
            break;
        };
        let slice = &text[start..];
        let end_rel = slice
            .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>'))
            .unwrap_or(slice.len());
        let candidate = crate::url_guard::trim_trailing_url_punctuation(slice[..end_rel].trim());
        if !candidate.is_empty() {
            out.push(candidate.to_owned());
        }
        cursor = if end_rel > 0 {
            start + end_rel
        } else {
            start + slice.chars().next().map_or(1, char::len_utf8)
        };
    }
}

fn scan_html_attr_urls(html: &str, needle_lower: &[u8], out: &mut Vec<String>) {
    let bytes = html.as_bytes();
    let mut cursor = 0;
    while cursor < bytes.len() {
        let Some(attr_start) = find_ascii_ci(bytes, cursor, needle_lower) else {
            break;
        };
        let val_start = attr_start + needle_lower.len();
        if val_start >= bytes.len() {
            break;
        }
        let (raw_val, next_pos) = match bytes[val_start] {
            b'"' | b'\'' => {
                let quote = bytes[val_start];
                let inner_start = val_start + 1;
                if let Some(end_rel) = bytes[inner_start..].iter().position(|&b| b == quote) {
                    (&html[inner_start..inner_start + end_rel], inner_start + end_rel + 1)
                } else {
                    break;
                }
            }
            _ => {
                let end_rel = html[val_start..]
                    .find(|c: char| c.is_whitespace() || c == '>')
                    .unwrap_or(html.len() - val_start);
                (&html[val_start..val_start + end_rel], val_start + end_rel)
            }
        };
        let decoded = crate::xml_util::decode_html_entities(raw_val);
        let trimmed = decoded.trim();
        if starts_with_http_scheme_ci(trimmed) {
            out.push(trimmed.to_owned());
        }
        cursor = if next_pos > val_start {
            next_pos
        } else {
            val_start + html[val_start..].chars().next().map_or(1, char::len_utf8)
        };
    }
}

fn is_root_homepage_url(parsed: &Url) -> bool {
    let path = parsed.path().trim_end_matches('/');
    path.is_empty() && parsed.query().is_none()
}

/// Extracts deduplicated, canonicalized (`canonicalize_url_match_key`) HTTP(S) cross-link URLs
/// from an entry's `content_html` (`href`, `src`, and bare URLs) and `summary`.
///
/// Filters out `self_url`, root homepage URLs (`/`), `blocked_exact_keys` (such as subscribed
/// feeds' `site_url` / `feed_url`), and boilerplate social/support/directory domains.
#[must_use]
pub fn extract_cross_link_urls<S: BuildHasher>(
    content_html: Option<&str>,
    summary: Option<&str>,
    self_url: Option<&str>,
    blocked_exact_keys: &HashSet<String, S>,
) -> Vec<String> {
    let mut raw_urls = Vec::new();
    if let Some(html) = content_html {
        scan_html_attr_urls(html, b"href=", &mut raw_urls);
        scan_html_attr_urls(html, b"src=", &mut raw_urls);
        let decoded_html = crate::xml_util::decode_html_entities(html);
        scan_plain_http_urls(&decoded_html, &mut raw_urls);
    }
    if let Some(sum) = summary {
        let decoded_sum = crate::xml_util::decode_html_entities(sum);
        scan_plain_http_urls(&decoded_sum, &mut raw_urls);
    }

    let self_key = self_url.and_then(canonicalize_url_match_key);
    let mut unique: HashSet<String> = HashSet::new();
    let mut out: Vec<String> = Vec::new();

    for raw in raw_urls {
        let Ok(parsed) = Url::parse(raw.trim()) else {
            continue;
        };
        if !matches!(parsed.scheme(), "http" | "https") {
            continue;
        }
        if is_tier1_boilerplate_url(&parsed) || is_root_homepage_url(&parsed) {
            continue;
        }
        let Some(key) = canonicalize_url_match_key(parsed.as_str()) else {
            continue;
        };
        // Re-check root homepage AFTER canonicalization strips tracking query params
        // (e.g. `https://example.com/?utm_source=rss` -> `https://example.com/`).
        if Url::parse(&key).is_ok_and(|canon| is_root_homepage_url(&canon)) {
            continue;
        }
        if self_key.as_deref() == Some(key.as_str()) || blocked_exact_keys.contains(&key) {
            continue;
        }
        if unique.insert(key.clone()) {
            out.push(key);
        }
    }

    out.sort();
    out
}

pub(crate) const fn has_conflicting_part_number(p1: Option<u32>, p2: Option<u32>) -> bool {
    match (p1, p2) {
        (Some(a), Some(b)) => a != b,
        // Block unlabeled Part 1 from merging with Part Two / Pt2 / Part 3+.
        (Some(n), None) | (None, Some(n)) => n >= 2,
        (None, None) => false,
    }
}

pub(crate) const fn has_conflicting_season_episode(
    se1: Option<(u32, u32)>,
    se2: Option<(u32, u32)>,
) -> bool {
    match (se1, se2) {
        (Some((sa, ea)), Some((sb, eb))) => sa != sb || ea != eb,
        _ => false,
    }
}

pub(crate) const fn has_conflicting_season_number(s1: Option<u32>, s2: Option<u32>) -> bool {
    match (s1, s2) {
        (Some(a), Some(b)) => a != b,
        // Block unlabeled Season 1 / bare `#N` from merging with Season 2+ (`S02E05` vs `#5`).
        (Some(s), None) | (None, Some(s)) => s >= 2,
        (None, None) => false,
    }
}

pub(crate) fn has_conflicting_podcast_label(first: Option<&str>, second: Option<&str>) -> bool {
    matches!((first, second), (Some(a), Some(b)) if a != b)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum TitleDate {
    /// Unambiguous calendar date (`YYYY-MM-DD`, `Dec 26 2026`, `26 Dec 2026`, `12/26/2026`).
    Exact(Date),
    /// Month-level date (`December 2026`).
    YearMonth { year: i16, month: i8 },
    /// Numeric `A/B/YYYY` where both `A` and `B` are `1..=12`, so MDY and DMY are both valid.
    Ambiguous { mdy: Date, dmy: Date },
}

pub(crate) fn dates_within_drift(first: Date, second: Date, max_drift_days: i32) -> bool {
    first.until(second).is_ok_and(|span| span.get_days().abs() <= max_drift_days)
}

pub(crate) fn date_matches_year_month(
    date: Date,
    year: i16,
    month: i8,
    max_drift_days: i32,
) -> bool {
    if date.year() == year && date.month() == month {
        return true;
    }
    max_drift_days > 0
        && Date::new(year, month, 1).is_ok_and(|first_day| {
            dates_within_drift(date, first_day, max_drift_days)
                || dates_within_drift(date, first_day.last_of_month(), max_drift_days)
        })
}

pub(crate) fn has_conflicting_title_date(
    first: Option<TitleDate>,
    second: Option<TitleDate>,
    ep_match: bool,
) -> bool {
    let (Some(a), Some(b)) = (first, second) else {
        return false;
    };
    // Allow recording-vs-publish drift only when a matching episode number already identifies
    // the episode; for unnumbered date-keyed shows (e.g. daily briefings), require exact dates.
    let max_drift = if ep_match { MAX_TITLE_DATE_DRIFT_DAYS } else { 0 };
    match (a, b) {
        (TitleDate::Exact(d1), TitleDate::Exact(d2)) => !dates_within_drift(d1, d2, max_drift),
        (
            TitleDate::YearMonth { year: y1, month: m1 },
            TitleDate::YearMonth { year: y2, month: m2 },
        ) => y1 != y2 || m1 != m2,
        (TitleDate::Exact(d), TitleDate::YearMonth { year, month })
        | (TitleDate::YearMonth { year, month }, TitleDate::Exact(d)) => {
            !date_matches_year_month(d, year, month, max_drift)
        }
        (TitleDate::Ambiguous { mdy: m1, dmy: d1 }, TitleDate::Ambiguous { mdy: m2, dmy: d2 }) => {
            // Require BOTH MDY and DMY interpretations to stay within drift so identical dates
            // match while European `01-10-2026` vs `01-12-2026` (61d apart) is hard-vetoed.
            !(dates_within_drift(m1, m2, max_drift) && dates_within_drift(d1, d2, max_drift))
        }
        (TitleDate::Exact(d), TitleDate::Ambiguous { mdy, dmy })
        | (TitleDate::Ambiguous { mdy, dmy }, TitleDate::Exact(d)) => {
            !(dates_within_drift(d, mdy, max_drift) || dates_within_drift(d, dmy, max_drift))
        }
        (TitleDate::YearMonth { year, month }, TitleDate::Ambiguous { mdy, dmy })
        | (TitleDate::Ambiguous { mdy, dmy }, TitleDate::YearMonth { year, month }) => {
            !(date_matches_year_month(mdy, year, month, max_drift)
                || date_matches_year_month(dmy, year, month, max_drift))
        }
    }
}

fn has_hard_parsed_title_conflict(first: &ParsedEntryTitle, second: &ParsedEntryTitle) -> bool {
    let ep_match = first.episode_number.is_some() && first.episode_number == second.episode_number;
    // Reject conflicting part numbers (`Part One` != `Part Two`, unlabeled vs `Part Two`),
    // season/episode tags (`S01E01` != `S01E02`, `S02E05` vs `#5`, `Season 1` != `Season 2`),
    // episode numbers (`#26` != `#27`), umbrella sub-show labels (`PODCAST: A` != `PODCAST: B`),
    // explicit title dates (`Dec 19 2026` != `Dec 26 2026`, `Nov 2026` != `Dec 2026`), and
    // asymmetric bare episode-number-only titles (prevents clips/bonuses/topics merging into bare
    // numbered episodes via show-name/number token overlap).
    has_conflicting_part_number(first.part_number, second.part_number)
        || has_conflicting_season_episode(first.season_episode, second.season_episode)
        || has_conflicting_season_number(first.season_number, second.season_number)
        || matches!((first.episode_number, second.episode_number), (Some(e1), Some(e2)) if e1 != e2)
        || has_conflicting_podcast_label(
            first.podcast_label.as_deref(),
            second.podcast_label.as_deref(),
        )
        || has_conflicting_title_date(first.title_date, second.title_date, ep_match)
        || first.is_show_episode_only != second.is_show_episode_only
}

/// Validates a Tier-1 explicit cross-link pair `(first, second)` with cross-type,
/// episode/part/clip/preview, and title-compatibility guardrails and returns its confidence score
/// if eligible.
#[must_use]
pub fn validate_tier1_cross_link_pair(
    first: &EntryMatchCandidate,
    second: &EntryMatchCandidate,
) -> Option<f64> {
    if first.id == second.id
        || first.feed_id == second.feed_id
        || first.feed_type == second.feed_type
    {
        return None;
    }

    if is_clip_duration_mismatch(first.duration_secs, second.duration_secs) {
        return None;
    }

    if has_asymmetric_preview_or_clip_marker(&first.title, &second.title) {
        return None;
    }

    let within_21d = match (first.published_at_secs, second.published_at_secs) {
        (Some(t1), Some(t2)) => t1.abs_diff(t2) <= TIER1_MAX_DATE_DIFF_SECS.unsigned_abs(),
        _ => false,
    };

    let vocab = build_show_affix_vocab(&first.feed_title, &second.feed_title);
    let parsed_first = parse_entry_title(&first.title, &vocab);
    let parsed_second = parse_entry_title(&second.title, &vocab);

    if has_hard_parsed_title_conflict(&parsed_first, &parsed_second) {
        return None;
    }

    let ep_match = parsed_first.episode_number.is_some()
        && parsed_first.episode_number == parsed_second.episode_number;
    let bare_ep_match =
        ep_match && parsed_first.is_show_episode_only && parsed_second.is_show_episode_only;
    let exact_core =
        !parsed_first.core_alnum.is_empty() && parsed_first.core_alnum == parsed_second.core_alnum;
    let core_chars = parsed_first.core_alnum.chars().count();
    let non_latin_exact = has_non_latin_script(&parsed_first.core_alnum) && core_chars >= 6;
    let title_overlap =
        compute_content_token_overlap(&parsed_first.content_tokens, &parsed_second.content_tokens);
    let exact_core_strong =
        exact_core && (title_overlap.shared >= 2 || core_chars >= 10 || non_latin_exact);

    let title_compatible_21d = exact_core
        || bare_ep_match
        || (ep_match && title_overlap.shared >= 1)
        || (title_overlap.shared >= 2
            && (title_overlap.jaccard >= 0.30 || title_overlap.min_overlap >= 0.60));
    let title_compatible_strict = exact_core_strong
        || bare_ep_match
        || (title_overlap.shared >= 3
            && title_overlap.min_overlap >= 0.65
            && title_overlap.jaccard >= TIER1_MIN_TITLE_OVERLAP_FALLBACK);

    if within_21d && title_compatible_21d {
        Some(if exact_core_strong || title_compatible_strict || ep_match { 0.95 } else { 0.92 })
    } else if !within_21d && title_compatible_strict {
        Some(0.90)
    } else {
        None
    }
}

// ---------------------------------------------------------------------------
// Tier 2: Structured Content Matcher
// ---------------------------------------------------------------------------

pub(crate) struct ParsedEntryTitle {
    pub(crate) core_alnum: String,
    pub(crate) content_tokens: Vec<String>,
    pub(crate) part_number: Option<u32>,
    pub(crate) season_episode: Option<(u32, u32)>,
    pub(crate) season_number: Option<u32>,
    pub(crate) episode_number: Option<u32>,
    pub(crate) title_date: Option<TitleDate>,
    pub(crate) podcast_label: Option<String>,
    pub(crate) is_show_episode_only: bool,
}

pub(crate) struct TokenOverlap {
    pub(crate) shared: usize,
    pub(crate) jaccard: f64,
    pub(crate) min_overlap: f64,
}

pub(crate) fn compute_content_token_overlap(first: &[String], second: &[String]) -> TokenOverlap {
    let set_first: HashSet<&str> = first.iter().map(String::as_str).collect();
    let set_second: HashSet<&str> = second.iter().map(String::as_str).collect();
    if set_first.is_empty() || set_second.is_empty() {
        return TokenOverlap { shared: 0, jaccard: 0.0, min_overlap: 0.0 };
    }
    let shared = set_first.intersection(&set_second).count();
    let union = set_first.len() + set_second.len() - shared;
    let min_len = set_first.len().min(set_second.len());
    #[allow(clippy::cast_precision_loss)]
    let jaccard = (shared as f64) / (union as f64);
    #[allow(clippy::cast_precision_loss)]
    let min_overlap = (shared as f64) / (min_len as f64);
    TokenOverlap { shared, jaccard, min_overlap }
}

pub(crate) struct ShowAffixVocab {
    pub(crate) tokens: HashSet<String>,
    pub(crate) title_stopwords: HashSet<String>,
}

pub(crate) fn build_show_affix_vocab_from_iter<'a>(
    feed_titles: impl IntoIterator<Item = &'a str>,
) -> ShowAffixVocab {
    let mut tokens: HashSet<String> = HashSet::new();
    let mut title_stopwords: HashSet<String> = HashSet::new();
    for title in feed_titles {
        let folded = fold_and_clean_text(title);
        let words = tokenize_alnum(&folded);
        for word in &words {
            if is_content_stopword(word) {
                title_stopwords.insert(word.clone());
            } else if word.chars().count() >= 2 {
                tokens.insert(word.clone());
            }
        }
        // Compact concatenated form (e.g. `"You Are Not So Smart"` -> `"youarenotsosmart"`).
        if words.len() >= 2 {
            let joined: String = words.concat();
            if joined.chars().count() >= 4 {
                tokens.insert(joined);
            }
            // Initials acronyms require >= 3 chars so 2-letter common words (`ai`, `us`, `go`, `os`)
            // are never stripped out of episode titles. Compact `#`-tagged prefixes like `al#27` are
            // already handled by `is_show_or_episode_affix_segment`.
            let full_initials: String = words.iter().filter_map(|w| w.chars().next()).collect();
            if full_initials.chars().count() >= 3 {
                tokens.insert(full_initials);
            }
            let content_initials: String = words
                .iter()
                .filter(|w| !is_content_stopword(w))
                .filter_map(|w| w.chars().next())
                .collect();
            if content_initials.chars().count() >= 3 {
                tokens.insert(content_initials);
            }
        }
    }
    ShowAffixVocab { tokens, title_stopwords }
}

fn build_show_affix_vocab(first_feed_title: &str, second_feed_title: &str) -> ShowAffixVocab {
    build_show_affix_vocab_from_iter([first_feed_title, second_feed_title])
}

fn parse_small_part_value(tok: &str) -> Option<u32> {
    if let Ok(num) = tok.parse::<u32>() {
        return (1..=20).contains(&num).then_some(num);
    }
    match tok {
        "one" | "i" => Some(1),
        "two" | "ii" => Some(2),
        "three" | "iii" => Some(3),
        "four" | "iv" => Some(4),
        "five" | "v" => Some(5),
        "six" | "vi" => Some(6),
        "seven" | "vii" => Some(7),
        "eight" | "viii" => Some(8),
        "nine" | "ix" => Some(9),
        "ten" | "x" => Some(10),
        _ => None,
    }
}

fn extract_part_number(folded: &str) -> Option<u32> {
    let tokens = tokenize_alnum(folded);
    for (idx, tok) in tokens.iter().enumerate() {
        let s = tok.as_str();
        // Compact `pt1` / `pt2` / `part1` / `part2`.
        if let Some(suffix) = s.strip_prefix("part").or_else(|| s.strip_prefix("pt"))
            && !suffix.is_empty()
            && suffix.bytes().all(|b| b.is_ascii_digit())
            && let Ok(num) = suffix.parse::<u32>()
            && (1..=20).contains(&num)
        {
            return Some(num);
        }
        if idx + 1 < tokens.len()
            && matches!(s, "part" | "pt")
            && let Some(val) = parse_small_part_value(&tokens[idx + 1])
        {
            return Some(val);
        }
    }
    None
}

fn parse_season_episode_token(tok: &str) -> Option<(u32, u32)> {
    let after_s = tok.strip_prefix('s')?;
    let (s_str, e_str) = after_s.split_once('e')?;
    if s_str.is_empty()
        || e_str.is_empty()
        || !s_str.bytes().all(|b| b.is_ascii_digit())
        || !e_str.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let season = s_str.parse::<u32>().ok()?;
    let ep = e_str.parse::<u32>().ok()?;
    ((1..=99).contains(&season) && (1..=999).contains(&ep)).then_some((season, ep))
}

fn extract_season_episode(folded: &str) -> Option<(u32, u32)> {
    tokenize_alnum(folded).iter().find_map(|tok| parse_season_episode_token(tok))
}

fn extract_season_number(folded: &str) -> Option<u32> {
    let tokens = tokenize_alnum(folded);
    for idx in 0..tokens.len().saturating_sub(1) {
        if tokens[idx] == "season" {
            let next = tokens[idx + 1].as_str();
            if next.bytes().all(|b| b.is_ascii_digit())
                && let Ok(season) = next.parse::<u32>()
                && (1..=99).contains(&season)
            {
                return Some(season);
            }
            if let Some(season) = parse_small_part_value(next) {
                return Some(season);
            }
        }
    }
    None
}

fn extract_podcast_label(segment: &str) -> Option<String> {
    let rest = segment.trim_start().strip_prefix("podcast:")?;
    let tokens = tokenize_alnum(rest);
    if tokens.is_empty() || tokens.len() > 5 {
        return None;
    }
    let key: String = tokens
        .iter()
        .map(String::as_str)
        .filter(|tok| {
            !tok.bytes().all(|b| b.is_ascii_digit())
                && !matches!(*tok, "ep" | "episode")
                && parse_ep_prefixed_number(tok).is_none()
                && parse_season_episode_token(tok).is_none()
        })
        .collect();
    (!key.is_empty()).then_some(key)
}

const fn is_valid_episode_num(n: u32) -> bool {
    n >= 1 && n <= 9_999 && (n < 1_900 || n > 2_100)
}

fn parse_ep_prefixed_number(tok: &str) -> Option<u32> {
    let suffix = tok.strip_prefix("ep")?;
    if suffix.is_empty() || !suffix.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    suffix.parse::<u32>().ok().filter(|&n| is_valid_episode_num(n))
}

fn extract_hash_number(folded: &str) -> Option<u32> {
    let bytes = folded.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'#' {
            let mut j = i + 1;
            while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                j += 1;
            }
            let start = j;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j > start
                && let Ok(num) = folded[start..j].parse::<u32>()
                && is_valid_episode_num(num)
            {
                return Some(num);
            }
        }
        i += 1;
    }
    None
}

fn extract_episode_number(folded: &str, show_tokens: &HashSet<String>) -> Option<u32> {
    // 1. Explicit `#N` anywhere (e.g. `al#27`, `aboutlogic #27`, `al:premises#13`, `#376`).
    if let Some(num) = extract_hash_number(folded) {
        return Some(num);
    }

    // 2. Leading `<N> |`, `<N>:`, `<N> - `, `<N> —`, `<N> –`.
    // Require whitespace (or EOL) after ASCII `-` so hyphenated compounds and numeric dates
    // (`5-Minute`, `1-800-PODCAST`, `12-26-2026`) never fabricate bogus episode numbers.
    let trimmed = folded.trim_start();
    let digit_len = trimmed.bytes().take_while(u8::is_ascii_digit).count();
    if digit_len > 0 && digit_len <= 4 {
        let rest = trimmed[digit_len..].trim_start();
        let has_sep = rest.starts_with('|')
            || rest.starts_with(':')
            || rest
                .strip_prefix('-')
                .is_some_and(|after| after.is_empty() || after.starts_with(char::is_whitespace))
            || rest.starts_with('\u{2014}')
            || rest.starts_with('\u{2013}');
        if has_sep
            && let Ok(num) = trimmed[..digit_len].parse::<u32>()
            && is_valid_episode_num(num)
        {
            return Some(num);
        }
    }

    let tokens = tokenize_alnum(folded);
    // 3. Explicit marker + number (`ep 27`, `ep27`, `episode 27`, `weekly 262`, `day 20`, `issue 14`).
    for idx in 0..tokens.len() {
        let tok = tokens[idx].as_str();
        if let Some(num) = parse_ep_prefixed_number(tok) {
            return Some(num);
        }
        if idx + 1 < tokens.len()
            && matches!(
                tok,
                "ep" | "episode"
                    | "weekly"
                    | "day"
                    | "issue"
                    | "vol"
                    | "volume"
                    | "session"
                    | "lecture"
                    | "chapter"
            )
            && let Ok(num) = tokens[idx + 1].parse::<u32>()
            && is_valid_episode_num(num)
        {
            return Some(num);
        }
    }

    // 4. `<show_token> <N>` (e.g. `Mindscape 376`, `Podcast 42`).
    for idx in 0..tokens.len().saturating_sub(1) {
        let tok = tokens[idx].as_str();
        if (show_tokens.contains(tok) || matches!(tok, "podcast" | "show"))
            && let Ok(num) = tokens[idx + 1].parse::<u32>()
            && is_valid_episode_num(num)
        {
            return Some(num);
        }
    }

    None
}

pub(crate) fn split_title_segments(folded: &str) -> Vec<&str> {
    let mut segments = Vec::new();
    let mut start = 0;
    let chars: Vec<(usize, char)> = folded.char_indices().collect();
    let mut i = 0;
    while i < chars.len() {
        let (byte_idx, ch) = chars[i];
        let is_sep = match ch {
            '|' | '\u{2014}' | '\u{2013}' => true,
            '-' => {
                let prev_ws = i > 0 && chars[i - 1].1.is_whitespace();
                let next_ws = i + 1 < chars.len() && chars[i + 1].1.is_whitespace();
                prev_ws && next_ws
            }
            _ => false,
        };
        if is_sep {
            let seg = folded[start..byte_idx].trim();
            if !seg.is_empty() {
                segments.push(seg);
            }
            start = byte_idx + ch.len_utf8();
        }
        i += 1;
    }
    let tail = folded[start..].trim();
    if !tail.is_empty() {
        segments.push(tail);
    }
    segments
}

pub(crate) fn parse_calendar_month(tok: &str) -> Option<i8> {
    CALENDAR_MONTH_NAMES
        .binary_search_by_key(&tok, |&(name, _)| name)
        .ok()
        .map(|idx| CALENDAR_MONTH_NAMES[idx].1)
}

fn is_calendar_weekday_name(tok: &str) -> bool {
    CALENDAR_WEEKDAY_NAMES.binary_search(&tok).is_ok()
}

fn is_neutral_episode_title_word(tok: &str) -> bool {
    NEUTRAL_EPISODE_TITLE_WORDS.binary_search(&tok).is_ok()
}

fn is_bare_show_connector_word(tok: &str) -> bool {
    BARE_SHOW_CONNECTOR_WORDS.binary_search(&tok).is_ok()
}

pub(crate) fn parse_calendar_year(tok: &str) -> Option<i16> {
    if tok.len() != 4 || !tok.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    tok.parse::<i16>().ok().filter(|&y| (1_990..=2_100).contains(&y))
}

fn parse_two_digit_calendar_year(tok: &str) -> Option<i16> {
    if tok.len() != 2 || !tok.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let yy = tok.parse::<i16>().ok()?;
    match yy {
        0..=49 => Some(2_000 + yy),
        90..=99 => Some(1_900 + yy),
        _ => None,
    }
}

fn parse_small_calendar_num(tok: &str, max_val: i8) -> Option<i8> {
    if !(1..=2).contains(&tok.len()) || !tok.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    tok.parse::<i8>().ok().filter(|&v| (1..=max_val).contains(&v))
}

pub(crate) fn parse_calendar_day(tok: &str) -> Option<i8> {
    let digits = tok
        .strip_suffix("st")
        .or_else(|| tok.strip_suffix("nd"))
        .or_else(|| tok.strip_suffix("rd"))
        .or_else(|| tok.strip_suffix("th"))
        .unwrap_or(tok);
    parse_small_calendar_num(digits, 31)
}

pub(crate) fn make_civil_date(year: i16, month: i8, day: i8) -> Option<Date> {
    Date::new(year, month, day).ok()
}

/// Parses a pure calendar publish-date segment (such as `Dec 26 2026`, `December 26th, 2026`,
/// `26 Dec 2026`, `2026-12-26`, `12/26/2026`, `[Dec 26, 2026]`, `Sat, 2026-12-26`, or
/// `December 2026`) into a structured [`TitleDate`].
///
/// Always requires a modern calendar year (`1990..=2100`, or slash-delimited `90..=99`/`00..=49`)
/// so yearless holiday/historical topics (`July 4th`, `September 11`, `May 1968`) never parse as
/// publish-date affixes.
pub(crate) fn parse_date_affix_segment(segment: &str) -> Option<TitleDate> {
    let mut text = segment.trim();
    if let Some(inner) = text
        .strip_prefix('(')
        .and_then(|rest| rest.strip_suffix(')'))
        .or_else(|| text.strip_prefix('[').and_then(|rest| rest.strip_suffix(']')))
    {
        text = inner.trim();
    }
    if text.is_empty() {
        return None;
    }

    // Strip an optional leading weekday word (`sat, 2026-12-26`, `sat 21st november 2026`) directly
    // from `text` so subsequent numeric/character checks inspect only the date payload.
    if let Some((word_end, _)) = text.char_indices().find(|&(_, ch)| !ch.is_alphanumeric()) {
        let lead = &text[..word_end];
        if is_calendar_weekday_name(lead) {
            let rest = text[word_end..]
                .trim_start_matches(|ch: char| ch.is_whitespace() || matches!(ch, ',' | '.'));
            if !rest.is_empty() {
                text = rest;
            }
        }
    }

    // 1. Strictly numeric dates using a single consistent delimiter (`YYYY-MM-DD`, `MM/DD/YYYY`,
    //    `DD.MM.YYYY`, or slash-only `MM/DD/YY`) with no embedded whitespace or stray punctuation.
    if let Some(sep) = ['-', '/', '.'].into_iter().find(|&ch| text.contains(ch))
        && text.bytes().all(|byte| byte.is_ascii_digit() || byte == sep as u8)
    {
        let mut parts = text.split(sep);
        let (Some(first_part), Some(second_part), Some(third_part), None) =
            (parts.next(), parts.next(), parts.next(), parts.next())
        else {
            return None;
        };
        if let (Some(year), Some(month), Some(day)) = (
            parse_calendar_year(first_part),
            parse_small_calendar_num(second_part, 12),
            parse_small_calendar_num(third_part, 31),
        ) {
            return make_civil_date(year, month, day).map(TitleDate::Exact);
        }
        let year = parse_calendar_year(third_part).or_else(|| {
            (sep == '/').then(|| parse_two_digit_calendar_year(third_part)).flatten()
        })?;
        let first_n = parse_small_calendar_num(first_part, 31)?;
        let second_n = parse_small_calendar_num(second_part, 31)?;
        let mdy = make_civil_date(year, first_n, second_n);
        let dmy = make_civil_date(year, second_n, first_n);
        return match (mdy, dmy) {
            (Some(mdy_date), Some(dmy_date)) if mdy_date == dmy_date => {
                Some(TitleDate::Exact(mdy_date))
            }
            (Some(mdy_date), Some(dmy_date)) => {
                Some(TitleDate::Ambiguous { mdy: mdy_date, dmy: dmy_date })
            }
            (Some(mdy_date), None) => Some(TitleDate::Exact(mdy_date)),
            (None, Some(dmy_date)) => Some(TitleDate::Exact(dmy_date)),
            (None, None) => None,
        };
    }

    // 2. Month-name dates (`Dec 26 2026`, `26th December 2026`, `26-Dec-2026`, `December 2026`).
    if !text
        .chars()
        .all(|ch| ch.is_alphanumeric() || ch.is_whitespace() || matches!(ch, ',' | '.' | '-'))
    {
        return None;
    }
    let tokens = tokenize_alnum(text);
    match tokens.as_slice() {
        [first_tok, second_tok] => {
            let month = parse_calendar_month(first_tok)?;
            let year = parse_calendar_year(second_tok)?;
            Some(TitleDate::YearMonth { year, month })
        }
        [first_tok, second_tok, third_tok] => {
            let year = parse_calendar_year(third_tok)?;
            if let (Some(month), Some(day)) =
                (parse_calendar_month(first_tok), parse_calendar_day(second_tok))
            {
                make_civil_date(year, month, day).map(TitleDate::Exact)
            } else if let (Some(day), Some(month)) =
                (parse_calendar_day(first_tok), parse_calendar_month(second_tok))
            {
                make_civil_date(year, month, day).map(TitleDate::Exact)
            } else {
                None
            }
        }
        _ => None,
    }
}

fn split_trailing_inline_date(segment: &str) -> (&str, Option<TitleDate>) {
    let trimmed = segment.trim_end();
    // 1. Trailing balanced `(...)` or `[...]` date (e.g. `Mindscape #42 (Dec 26, 2026)`).
    if let Some((open, close)) = match trimmed.as_bytes().last().copied() {
        Some(b')') => Some(('(', ')')),
        Some(b']') => Some(('[', ']')),
        _ => None,
    } && let Some(open_idx) = trimmed.rfind(open)
        && open_idx > 0
        && !trimmed[open_idx + 1..trimmed.len() - 1].contains([open, close])
        && let Some(date) = parse_date_affix_segment(&trimmed[open_idx..])
    {
        let base = trimmed[..open_idx].trim_end();
        if !base.is_empty() {
            return (base, Some(date));
        }
    }

    // 2. Trailing `: <date>` (e.g. `Monthly Roundup #48: November 2026`, `Daily Show: 12/26/2026`).
    if let Some(colon_idx) = trimmed.rfind(':') {
        let base = trimmed[..colon_idx].trim_end();
        let after = trimmed[colon_idx + 1..].trim();
        if !base.is_empty()
            && !after.is_empty()
            && let Some(date) = parse_date_affix_segment(after)
        {
            return (base, Some(date));
        }
    }

    (trimmed, None)
}

fn split_leading_inline_date(segment: &str) -> (&str, Option<TitleDate>) {
    let trimmed = segment.trim_start();
    // 1. Leading balanced `(...)` or `[...]` date (e.g. `[2026-12-26] Skeptics Guide #1120`).
    if let Some((open, close)) = match trimmed.as_bytes().first().copied() {
        Some(b'(') => Some(('(', ')')),
        Some(b'[') => Some(('[', ']')),
        _ => None,
    } && let Some(close_idx) = trimmed.find(close)
        && close_idx + 1 < trimmed.len()
        && !trimmed[1..close_idx].contains([open, close])
        && let Some(date) = parse_date_affix_segment(&trimmed[..=close_idx])
    {
        let rest =
            trimmed[close_idx + 1..].trim_start_matches(|ch: char| ch.is_whitespace() || ch == ':');
        if !rest.is_empty() {
            return (rest, Some(date));
        }
    }

    // 2. Leading `<date>: ` (e.g. `2026-12-26: The Skeptics Guide #1120`,
    //    `Dec 19, 2026: Morning Global Market Briefing`).
    if let Some(colon_idx) = trimmed.find(':') {
        let before = trimmed[..colon_idx].trim();
        let rest = trimmed[colon_idx + 1..].trim_start();
        if !before.is_empty()
            && !rest.is_empty()
            && let Some(date) = parse_date_affix_segment(before)
        {
            return (rest, Some(date));
        }
    }

    (trimmed, None)
}

fn split_inline_date(segment: &str, prefer_leading: bool) -> (&str, Option<TitleDate>) {
    if prefer_leading {
        let (base, date) = split_leading_inline_date(segment);
        if date.is_some() {
            return (base, date);
        }
        split_trailing_inline_date(segment)
    } else {
        let (base, date) = split_trailing_inline_date(segment);
        if date.is_some() {
            return (base, date);
        }
        split_leading_inline_date(segment)
    }
}

struct TitleDateSegments<'a> {
    title_date: Option<TitleDate>,
    non_date_parts: Vec<&'a str>,
    ep_source: String,
}

/// Identifies peripheral whole-segment dates and outer inline `(date)` / `[date]` / `: date` /
/// `date:` affixes BEFORE episode-number extraction so numeric/DMY dates never fabricate bogus
/// episode numbers or mask a real episode number later in the title.
fn extract_title_date_segments<'a>(
    raw_segments: &[&'a str],
    vocab: &ShowAffixVocab,
) -> TitleDateSegments<'a> {
    let seg_dates: Vec<Option<TitleDate>> =
        raw_segments.iter().map(|seg| parse_date_affix_segment(seg)).collect();
    let is_seg_affix_or_date = |idx: usize| -> bool {
        seg_dates[idx].is_some()
            || is_show_or_episode_affix_segment(raw_segments[idx], &vocab.tokens)
    };

    let mut is_strippable_date = vec![false; raw_segments.len()];
    let mut title_date: Option<TitleDate> = None;
    for (idx, maybe_date) in seg_dates.iter().enumerate() {
        if let Some(date) = maybe_date {
            let peripheral = (0..idx).all(&is_seg_affix_or_date)
                || ((idx + 1)..raw_segments.len()).all(&is_seg_affix_or_date);
            if peripheral {
                is_strippable_date[idx] = true;
                title_date.get_or_insert(*date);
            }
        }
    }

    // When no whole-segment date was found, probe outer non-date segments (stepping past any
    // trailing or leading show/episode affixes) for inline `(date)` / `[date]` / `: date` / `date:`.
    let mut inline_date_split: Option<(usize, &'a str)> = None;
    if title_date.is_none() {
        for idx in (0..raw_segments.len()).rev() {
            if is_strippable_date[idx] {
                continue;
            }
            if let (base, Some(date)) = split_inline_date(raw_segments[idx], false) {
                title_date = Some(date);
                inline_date_split = Some((idx, base));
                break;
            }
            if !is_seg_affix_or_date(idx) {
                break;
            }
        }
    }
    if title_date.is_none() {
        for idx in 0..raw_segments.len() {
            if is_strippable_date[idx] {
                continue;
            }
            if let (base, Some(date)) = split_inline_date(raw_segments[idx], true) {
                title_date = Some(date);
                inline_date_split = Some((idx, base));
                break;
            }
            if !is_seg_affix_or_date(idx) {
                break;
            }
        }
    }

    let mut non_date_parts: Vec<&'a str> = Vec::with_capacity(raw_segments.len());
    let mut stripped_any_date_seg = false;
    for (idx, &seg) in raw_segments.iter().enumerate() {
        if is_strippable_date[idx] {
            stripped_any_date_seg = true;
        } else if let Some((split_idx, base)) = inline_date_split
            && idx == split_idx
        {
            non_date_parts.push(base);
        } else {
            non_date_parts.push(seg);
        }
    }
    let ep_source = if non_date_parts.len() == 1 && stripped_any_date_seg {
        format!("{} |", non_date_parts[0])
    } else {
        non_date_parts.join(" | ")
    };

    TitleDateSegments { title_date, non_date_parts, ep_source }
}

fn is_bare_show_episode_segment(
    segment: &str,
    episode_number: u32,
    season_episode: Option<(u32, u32)>,
    vocab: &ShowAffixVocab,
) -> bool {
    let tokens = tokenize_alnum(segment);
    if tokens.is_empty() {
        return false;
    }
    tokens.iter().all(|tok| {
        let s = tok.as_str();
        vocab.tokens.contains(s)
            || is_neutral_episode_title_word(s)
            || is_bare_show_connector_word(s)
            || vocab.title_stopwords.contains(s)
            || (s.bytes().all(|b| b.is_ascii_digit())
                && s.parse::<u32>().ok() == Some(episode_number))
            || parse_ep_prefixed_number(s) == Some(episode_number)
            || (season_episode.is_some() && parse_season_episode_token(s) == season_episode)
    })
}

fn is_show_or_episode_affix_segment(segment: &str, show_tokens: &HashSet<String>) -> bool {
    let tokens = tokenize_alnum(segment);
    if tokens.is_empty() {
        return true;
    }
    // Pure episode-number prefix like `377` (from `377 | Title`).
    if tokens.len() == 1 && tokens[0].bytes().all(|b| b.is_ascii_digit()) {
        return true;
    }
    // Every non-numeric, non-stopword token belongs to show_tokens or GENERIC_AFFIX_WORDS
    // (e.g. `PODCAST: The Joy of Why`, `Sean Carroll's Mindscape`, `aboutlogic: premises #13`).
    let non_numeric: Vec<&str> = tokens
        .iter()
        .map(String::as_str)
        .filter(|t| !t.bytes().all(|b| b.is_ascii_digit()) && !is_content_stopword(t))
        .collect();
    if !non_numeric.is_empty()
        && non_numeric.iter().all(|t| show_tokens.contains(*t) || is_generic_affix_word(t))
    {
        return true;
    }
    // Compact episode tag segment like `al#27`, `al:premises#13`, `ep 42`, `ep27`, `ttf #7`.
    // Only match `ep` + ASCII digits (NEVER real words like `epistemology`, `epidemic`, `epoch`).
    let has_explicit_ep_tag = segment.contains('#')
        || tokens.iter().any(|t| {
            matches!(t.as_str(), "ep" | "episode") || parse_ep_prefixed_number(t).is_some()
        });
    if has_explicit_ep_tag && non_numeric.len() <= 2 {
        return true;
    }
    // Explicit show-label suffix/prefix like `PODCAST: The Joy of Why` under an umbrella publisher
    // feed (`Quanta Magazine`).
    if segment.trim_start().starts_with("podcast:") && tokens.len() <= 6 {
        return true;
    }
    false
}

fn strip_leading_and_trailing_show_tokens(
    tokens: Vec<String>,
    show_tokens: &HashSet<String>,
) -> Vec<String> {
    let mut start = 0;
    let mut end = tokens.len();

    // Strip leading show tokens / episode tag prefix (e.g. `Mindscape 376 ...`, `Mindscape Ask Me...`).
    while start < end {
        let tok = tokens[start].as_str();
        if show_tokens.contains(tok) || matches!(tok, "podcast" | "episode" | "ep") {
            start += 1;
            // Also skip an immediately following episode number (`Mindscape 376`).
            if start < end
                && tokens[start].bytes().all(|b| b.is_ascii_digit())
                && tokens[start].parse::<u32>().is_ok_and(is_valid_episode_num)
            {
                start += 1;
            }
        } else {
            break;
        }
    }

    // Strip trailing show-name attribution (e.g. `..., Sean Carroll`, `... with Sean Carroll`).
    while end > start {
        let tok = tokens[end - 1].as_str();
        if show_tokens.contains(tok) {
            end -= 1;
            if end > start && matches!(tokens[end - 1].as_str(), "with" | "by" | "from") {
                end -= 1;
            }
        } else {
            break;
        }
    }

    if end.saturating_sub(start) >= 2 { tokens[start..end].to_vec() } else { tokens }
}

pub(crate) fn parse_entry_title(raw_title: &str, vocab: &ShowAffixVocab) -> ParsedEntryTitle {
    let folded = fold_and_clean_text(raw_title);
    let raw_segments = split_title_segments(&folded);

    // 1. Identify peripheral/inline calendar dates BEFORE extracting `episode_number`.
    let date_segs = extract_title_date_segments(&raw_segments, vocab);
    let part_number = extract_part_number(&date_segs.ep_source);
    let season_episode = extract_season_episode(&date_segs.ep_source);
    let season_number =
        season_episode.map(|(s, _)| s).or_else(|| extract_season_number(&date_segs.ep_source));
    let episode_number = extract_episode_number(&date_segs.ep_source, &vocab.tokens)
        .or_else(|| season_episode.map(|(_, ep)| ep));

    // 2. Drop date affixes ONLY when an episode number uniquely identifies the entry (preserving
    //    date-differentiated titles without episode numbers such as `Ask Me Anything | December 2026`).
    let segments = if episode_number.is_some() && !date_segs.non_date_parts.is_empty() {
        date_segs.non_date_parts
    } else {
        raw_segments
    };

    // Extract umbrella `podcast: <sub-show>` labels ONLY from edge segments when `segments.len() > 1`
    // (single-segment `PODCAST: <Headline>` titles are episode headlines, not sub-show affixes).
    let podcast_label = if segments.len() > 1 {
        extract_podcast_label(segments[0])
            .or_else(|| segments.last().and_then(|seg| extract_podcast_label(seg)))
    } else {
        None
    };

    // 3. Evaluate bare show+episode-only status on `segments` BEFORE show-affix stripping so
    //    dropped variant edges (`Bonus | SGU #1120 | Live`, `Season 2 | ...`) never masquerade as
    //    bare main numbered episodes.
    let is_show_episode_only = episode_number.is_some_and(|ep_num| {
        !segments.is_empty()
            && segments
                .iter()
                .all(|seg| is_bare_show_episode_segment(seg, ep_num, season_episode, vocab))
    });

    // 4. Strip outer show/episode affix segments; fall back to `segments` if stripping leaves no
    //    non-affix topic content (preventing 3-segment variant titles from dropping distinguishing
    //    edges).
    let mut kept_segments: Vec<&str> = Vec::with_capacity(segments.len());
    for (idx, &seg) in segments.iter().enumerate() {
        let is_edge = idx == 0 || idx + 1 == segments.len();
        if is_edge && segments.len() > 1 && is_show_or_episode_affix_segment(seg, &vocab.tokens) {
            continue;
        }
        kept_segments.push(seg);
    }
    if kept_segments.is_empty()
        || kept_segments.iter().all(|seg| is_show_or_episode_affix_segment(seg, &vocab.tokens))
    {
        kept_segments = segments;
    }

    let mut all_tokens = Vec::new();
    for seg in kept_segments {
        let seg_tokens = strip_leading_and_trailing_show_tokens(tokenize_alnum(seg), &vocab.tokens);
        all_tokens.extend(seg_tokens);
    }

    // Also strip a lone leading episode number before colon (e.g. `219: Some Topic` -> `some topic`).
    if all_tokens.len() >= 3
        && let Some(first_ep) =
            all_tokens[0].parse::<u32>().ok().filter(|&n| is_valid_episode_num(n))
        && episode_number == Some(first_ep)
    {
        all_tokens.remove(0);
    }

    let content_tokens: Vec<String> =
        all_tokens.iter().filter(|t| !is_content_stopword(t)).cloned().collect();
    let core_alnum: String = all_tokens.concat();

    ParsedEntryTitle {
        core_alnum,
        content_tokens,
        part_number,
        season_episode,
        season_number,
        episode_number,
        title_date: date_segs.title_date,
        podcast_label,
        is_show_episode_only,
    }
}

fn summary_opening_tokens(summary: Option<&str>) -> Vec<String> {
    let Some(raw) = summary.map(str::trim).filter(|s| !s.is_empty()) else {
        return Vec::new();
    };
    let folded = fold_and_clean_text(raw);
    tokenize_alnum(&folded)
        .into_iter()
        .filter(|t| t.chars().count() >= 3 && !is_content_stopword(t))
        .take(60)
        .collect()
}

struct PreparedEntry<'a> {
    raw: &'a EntryMatchCandidate,
    has_preview_marker: bool,
    parsed: ParsedEntryTitle,
    summary_tokens: Vec<String>,
}

impl<'a> PreparedEntry<'a> {
    fn new(raw: &'a EntryMatchCandidate, vocab: &ShowAffixVocab) -> Self {
        Self {
            raw,
            has_preview_marker: has_preview_or_clip_marker(&raw.title),
            parsed: parse_entry_title(&raw.title, vocab),
            summary_tokens: summary_opening_tokens(raw.summary.as_deref()),
        }
    }
}

#[allow(clippy::too_many_lines)]
fn score_prepared_entry_pair(
    first: &PreparedEntry<'_>,
    second: &PreparedEntry<'_>,
    min_id: String,
    max_id: String,
    date_diff_secs: Option<u64>,
) -> Option<ScoredEntryMatch> {
    if first.has_preview_marker != second.has_preview_marker {
        return None;
    }

    if has_hard_parsed_title_conflict(&first.parsed, &second.parsed) {
        return None;
    }

    let ep_match = first.parsed.episode_number.is_some()
        && first.parsed.episode_number == second.parsed.episode_number;
    let overlap =
        compute_content_token_overlap(&first.parsed.content_tokens, &second.parsed.content_tokens);

    let core_chars = first.parsed.core_alnum.chars().count();
    let non_latin_exact_min = has_non_latin_script(&first.parsed.core_alnum) && core_chars >= 6;
    let exact_core = !first.parsed.core_alnum.is_empty()
        && first.parsed.core_alnum == second.parsed.core_alnum
        && (overlap.shared >= 3 || core_chars >= 14 || non_latin_exact_min);
    let exact_content = !first.parsed.content_tokens.is_empty()
        && first.parsed.content_tokens == second.parsed.content_tokens
        && (first.parsed.content_tokens.len() >= 3 || core_chars >= 14 || non_latin_exact_min);

    let max_window = TIER2_MAX_DATE_DIFF_SECS.unsigned_abs();
    let extended_window = TIER2_EXTENDED_DATE_DIFF_SECS.unsigned_abs();
    match date_diff_secs {
        Some(diff) if diff > extended_window => return None,
        Some(diff) if diff > max_window => {
            if !((exact_core || exact_content) && ep_match) {
                return None;
            }
        }
        None => {
            if !(exact_core && (core_chars >= 14 || non_latin_exact_min)) {
                return None;
            }
        }
        Some(_) => {}
    }

    let summary_overlap = if first.summary_tokens.len() >= 6 && second.summary_tokens.len() >= 6 {
        compute_content_token_overlap(&first.summary_tokens, &second.summary_tokens).min_overlap
    } else {
        0.0
    };

    let within_72h = date_diff_secs.is_some_and(|d| d <= 72 * 3_600);
    let within_24h = date_diff_secs.is_some_and(|d| d <= 24 * 3_600);

    let (mut score, reason) = if exact_core || exact_content {
        (0.90, "exact_core_title")
    } else if within_72h {
        if overlap.shared >= 2 && overlap.jaccard >= 0.65 && overlap.min_overlap >= 0.75 {
            (0.12_f64.mul_add(overlap.jaccard, 0.78), "strong_title_72h")
        } else if overlap.shared >= 2 && overlap.min_overlap >= 0.65 && summary_overlap >= 0.45 {
            (0.08_f64.mul_add(overlap.min_overlap, 0.78), "title_and_summary_72h")
        } else if ep_match && overlap.shared >= 2 && overlap.min_overlap >= 0.65 {
            (0.08_f64.mul_add(overlap.jaccard, 0.80), "episode_and_title")
        } else if ep_match
            && first.parsed.is_show_episode_only
            && second.parsed.is_show_episode_only
        {
            (0.84, "episode_number_only_title")
        } else {
            return None;
        }
    } else if overlap.shared >= 3 && overlap.jaccard >= 0.75 && overlap.min_overlap >= 0.85 {
        (0.12_f64.mul_add(overlap.jaccard, 0.78), "strict_title_match")
    } else if ep_match && overlap.shared >= 2 && overlap.min_overlap >= 0.65 {
        (0.10_f64.mul_add(overlap.jaccard, 0.78), "episode_and_title")
    } else if ep_match
        && first.parsed.is_show_episode_only
        && second.parsed.is_show_episode_only
        && summary_overlap >= 0.40
    {
        (0.82, "episode_number_only_title")
    } else {
        return None;
    };

    if ep_match {
        score += 0.08;
    }
    if summary_overlap >= 0.40 {
        score += 0.08;
    }
    if within_24h {
        score += 0.05;
    }

    let confidence = sanitize_link_confidence(Some(score))?;
    if confidence < TIER2_MIN_CONFIDENCE {
        return None;
    }

    Some(ScoredEntryMatch {
        entry_a_id: min_id,
        entry_b_id: max_id,
        origin: EntryLinkOrigin::AutoMatch,
        confidence,
        reason: reason.to_owned(),
    })
}

/// Scores two entries from linked feeds using Tier-2 structured content matching.
///
/// Uses normalized core titles, show-affix stripping, part/episode number vetoes, clip duration
/// and preview vetoes, publish-window guard, and summary similarity bonus.
///
/// Returns `Some(ScoredEntryMatch)` iff all hard vetoes pass and `confidence >= 0.78`.
#[cfg(test)]
#[must_use]
fn score_simulcast_entry_pair(
    first: &EntryMatchCandidate,
    second: &EntryMatchCandidate,
) -> Option<ScoredEntryMatch> {
    if first.feed_id == second.feed_id {
        return None;
    }
    // Cheap date-window & duration short-circuits before any string/token allocations.
    let date_diff_secs = match (first.published_at_secs, second.published_at_secs) {
        (Some(t1), Some(t2)) => Some(t1.abs_diff(t2)),
        _ => None,
    };
    if date_diff_secs.is_some_and(|d| d > TIER2_EXTENDED_DATE_DIFF_SECS.unsigned_abs()) {
        return None;
    }
    if is_clip_duration_mismatch(first.duration_secs, second.duration_secs) {
        return None;
    }

    let (min_id, max_id) = canonical_link_pair(&first.id, &second.id)?;
    let vocab = build_show_affix_vocab(&first.feed_title, &second.feed_title);
    let prep_first = PreparedEntry::new(first, &vocab);
    let prep_second = PreparedEntry::new(second, &vocab);
    score_prepared_entry_pair(&prep_first, &prep_second, min_id, max_id, date_diff_secs)
}

/// Performs deterministic 1-to-1 greedy optimal assignment between entries of two linked feeds,
/// skipping any canonical pair in `blocked_pairs` (`'linked'` or `'rejected'`).
#[must_use]
pub fn match_linked_feed_entries<S: BuildHasher>(
    first_entries: &[EntryMatchCandidate],
    second_entries: &[EntryMatchCandidate],
    blocked_pairs: &HashSet<(String, String), S>,
) -> Vec<ScoredEntryMatch> {
    if first_entries.is_empty() || second_entries.is_empty() {
        return Vec::new();
    }

    let mut distinct_titles: HashSet<&str> = HashSet::new();
    for entry in first_entries.iter().chain(second_entries.iter()) {
        distinct_titles.insert(entry.feed_title.as_str());
    }
    let vocab = build_show_affix_vocab_from_iter(distinct_titles);
    let prepared_first: Vec<PreparedEntry<'_>> =
        first_entries.iter().map(|e| PreparedEntry::new(e, &vocab)).collect();
    let prepared_second: Vec<PreparedEntry<'_>> =
        second_entries.iter().map(|e| PreparedEntry::new(e, &vocab)).collect();

    let extended_window = TIER2_EXTENDED_DATE_DIFF_SECS.unsigned_abs();
    let mut candidates: Vec<(ScoredEntryMatch, u64, usize, usize)> = Vec::new();

    for (idx_a, prep_a) in prepared_first.iter().enumerate() {
        for (idx_b, prep_b) in prepared_second.iter().enumerate() {
            if prep_a.raw.feed_id == prep_b.raw.feed_id {
                continue;
            }
            let date_diff = match (prep_a.raw.published_at_secs, prep_b.raw.published_at_secs) {
                (Some(t1), Some(t2)) => Some(t1.abs_diff(t2)),
                _ => None,
            };
            if date_diff.is_some_and(|d| d > extended_window) {
                continue;
            }
            if prep_a.has_preview_marker != prep_b.has_preview_marker
                || is_clip_duration_mismatch(prep_a.raw.duration_secs, prep_b.raw.duration_secs)
            {
                continue;
            }
            let Some((min_id, max_id)) = canonical_link_pair(&prep_a.raw.id, &prep_b.raw.id) else {
                continue;
            };
            if blocked_pairs.contains(&(min_id.clone(), max_id.clone())) {
                continue;
            }
            if let Some(scored) =
                score_prepared_entry_pair(prep_a, prep_b, min_id, max_id, date_diff)
            {
                candidates.push((scored, date_diff.unwrap_or(u64::MAX), idx_a, idx_b));
            }
        }
    }

    candidates.sort_by(|(ma, da, _, _), (mb, db, _, _)| {
        mb.confidence
            .total_cmp(&ma.confidence)
            .then_with(|| da.cmp(db))
            .then_with(|| ma.entry_a_id.as_bytes().cmp(mb.entry_a_id.as_bytes()))
            .then_with(|| ma.entry_b_id.as_bytes().cmp(mb.entry_b_id.as_bytes()))
    });

    let mut used_first: HashSet<usize> = HashSet::new();
    let mut used_second: HashSet<usize> = HashSet::new();
    let mut out = Vec::new();

    for (matched, _, idx_a, idx_b) in candidates {
        if used_first.contains(&idx_a) || used_second.contains(&idx_b) {
            continue;
        }
        used_first.insert(idx_a);
        used_second.insert(idx_b);
        out.push(matched);
    }

    out.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| a.entry_a_id.as_bytes().cmp(b.entry_a_id.as_bytes()))
            .then_with(|| a.entry_b_id.as_bytes().cmp(b.entry_b_id.as_bytes()))
    });
    out
}

#[cfg(test)]
#[allow(clippy::too_many_lines)]
mod tests {
    use super::*;

    const DAY: i64 = 86_400;
    const BASE_TS: i64 = 1_797_000_000;

    fn make_entry(
        id: &str,
        title: &str,
        day_offset: i64,
        duration_secs: Option<i64>,
        feed_id: &str,
        feed_title: &str,
        feed_type: FeedType,
    ) -> EntryMatchCandidate {
        let kind = match feed_type {
            FeedType::Podcast => EntryKind::PodcastEpisode,
            FeedType::Youtube => EntryKind::Video,
            FeedType::Arxiv => EntryKind::Paper,
            FeedType::Rss => EntryKind::Article,
        };
        EntryMatchCandidate {
            id: id.to_owned(),
            kind,
            title: title.to_owned(),
            summary: None,
            published_at_secs: Some(BASE_TS + day_offset * DAY),
            duration_secs,
            feed_id: feed_id.to_owned(),
            feed_title: feed_title.to_owned(),
            feed_type,
        }
    }

    #[test]
    fn unicode_normalization_folds_diacritics_and_preserves_cjk_hebrew_arabic() {
        assert_eq!(normalize_alnum_key("Slavoj Žižek"), "slavojzizek");
        assert_eq!(normalize_alnum_key("Sergiu Paşca"), "sergiupasca");
        assert_eq!(normalize_alnum_key("You Are Not So Smart"), "youarenotsosmart");
        assert_eq!(normalize_alnum_key("YouAreNotSoSmart"), "youarenotsosmart");

        // CJK, Hebrew, and Arabic titles MUST remain distinct non-empty keys!
        let cjk = normalize_alnum_key("美食作家王刚");
        let hebrew = normalize_alnum_key("ערבית מדוברת");
        let arabic = normalize_alnum_key("بودكاست فنجان");
        assert_ne!(cjk, "");
        assert_ne!(hebrew, "");
        assert_ne!(arabic, "");
        assert_ne!(cjk, hebrew);
        assert_ne!(hebrew, arabic);
    }

    #[test]
    fn feed_discovery_auto_links_suggestions_unicode_and_hosting_blocklist() {
        let feeds = vec![
            FeedMatchCandidate {
                id: "f-about-pod".to_owned(),
                title: "aboutlogic".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.example.org/aboutlogic.xml".to_owned(),
                site_url: Some("https://www.youtube.com/@aboutlogic".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-about-yt".to_owned(),
                title: "aboutlogic".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            FeedMatchCandidate {
                id: "f-yanss-pod".to_owned(),
                title: "You Are Not So Smart".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.megaphone.fm/yanss".to_owned(),
                site_url: Some("https://siriusxm.com/yanss".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-yanss-yt".to_owned(),
                title: "YouAreNotSoSmart".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC2234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            // Unrelated podcast on generic `siriusxm.com` MUST NOT be suggested with RSS/YT!
            FeedMatchCandidate {
                id: "f-other-sxm".to_owned(),
                title: "Completely Unrelated Show".to_owned(),
                source_type: FeedType::Rss,
                feed_url: "https://siriusxm.com/unrelated.xml".to_owned(),
                site_url: Some("https://siriusxm.com/unrelated".to_owned()),
            },
            // Sean Carroll: auto-linked via >= 2 observed Tier-1 cross-links
            FeedMatchCandidate {
                id: "f-sean-pod".to_owned(),
                title: "Sean Carroll's Mindscape".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.simplecast.com/sean".to_owned(),
                site_url: Some("https://www.preposterousuniverse.com/podcast/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-sean-yt".to_owned(),
                title: "Sean Carroll".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC3234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            // Quanta / The Joy of Why: shared non-generic domain suggestion
            FeedMatchCandidate {
                id: "f-joy-pod".to_owned(),
                title: "The Joy of Why".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.simplecast.com/joy".to_owned(),
                site_url: Some("https://www.quantamagazine.org/tag/the-joy-of-why/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-quanta-rss".to_owned(),
                title: "Quanta Magazine".to_owned(),
                source_type: FeedType::Rss,
                feed_url: "https://www.quantamagazine.org/feed/".to_owned(),
                site_url: Some("https://www.quantamagazine.org/".to_owned()),
            },
            // Simon Willison's Weblog <-> Simon Willison (domain stem `simonwillison` matches YT title!)
            FeedMatchCandidate {
                id: "f-simon-rss".to_owned(),
                title: "Simon Willison's Weblog".to_owned(),
                source_type: FeedType::Rss,
                feed_url: "https://simonwillison.net/atom/everything/".to_owned(),
                site_url: Some("https://simonwillison.net/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-simon-yt".to_owned(),
                title: "Simon Willison".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC4234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            // Armin Ronacher's Dark Thoughts <-> Armin Ronacher (partial title containment suggestion)
            FeedMatchCandidate {
                id: "f-armin-rss".to_owned(),
                title: "Armin Ronacher's Dark Thoughts".to_owned(),
                source_type: FeedType::Rss,
                feed_url: "https://lucumr.pocoo.org/feed.atom".to_owned(),
                site_url: Some("https://lucumr.pocoo.org/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-armin-yt".to_owned(),
                title: "Armin Ronacher".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC6234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            // Non-ASCII feeds MUST NOT collide!
            FeedMatchCandidate {
                id: "f-cjk-yt".to_owned(),
                title: "美食作家王刚".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC5234567890123456789012"
                        .to_owned(),
                site_url: None,
            },
            FeedMatchCandidate {
                id: "f-heb-pod".to_owned(),
                title: "ערבית מדוברת".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.example.org/hebrew.xml".to_owned(),
                site_url: None,
            },
        ];

        let mut observed = HashMap::new();
        observed.insert(("f-sean-pod".to_owned(), "f-sean-yt".to_owned()), 3);

        let discovery = discover_feed_links(&feeds, &observed, &HashSet::new());

        let auto_pairs: HashMap<(String, String), FeedMatchReason> = discovery
            .auto_links
            .iter()
            .map(|d| ((d.feed_a_id.clone(), d.feed_b_id.clone()), d.reason))
            .collect();
        assert_eq!(
            auto_pairs.get(&("f-about-pod".to_owned(), "f-about-yt".to_owned())),
            Some(&FeedMatchReason::SiteUrlYoutubeMatch)
        );
        assert_eq!(
            auto_pairs.get(&("f-yanss-pod".to_owned(), "f-yanss-yt".to_owned())),
            Some(&FeedMatchReason::ExactNormalizedTitle)
        );
        assert_eq!(
            auto_pairs.get(&("f-sean-pod".to_owned(), "f-sean-yt".to_owned())),
            Some(&FeedMatchReason::ObservedCrossLinks)
        );
        assert_eq!(auto_pairs.len(), 3);

        let sug_pairs: HashMap<(String, String), FeedMatchReason> = discovery
            .suggestions
            .iter()
            .map(|d| ((d.feed_a_id.clone(), d.feed_b_id.clone()), d.reason))
            .collect();
        assert_eq!(
            sug_pairs.get(&("f-joy-pod".to_owned(), "f-quanta-rss".to_owned())),
            Some(&FeedMatchReason::SharedDomainAndTitle)
        );
        assert_eq!(
            sug_pairs.get(&("f-simon-rss".to_owned(), "f-simon-yt".to_owned())),
            Some(&FeedMatchReason::SharedDomainAndTitle)
        );
        assert_eq!(
            sug_pairs.get(&("f-armin-rss".to_owned(), "f-armin-yt".to_owned())),
            Some(&FeedMatchReason::PartialTitleOverlap)
        );
        // Generic `siriusxm.com` and non-ASCII feeds MUST NOT produce any false pair!
        assert!(!sug_pairs.contains_key(&("f-other-sxm".to_owned(), "f-yanss-pod".to_owned())));
        assert!(!sug_pairs.contains_key(&("f-cjk-yt".to_owned(), "f-heb-pod".to_owned())));
        assert!(!auto_pairs.contains_key(&("f-cjk-yt".to_owned(), "f-heb-pod".to_owned())));
    }

    #[test]
    fn feed_discovery_real_data_refinements_domain_stem_single_word_and_uncorroborated_xlinks() {
        let feeds = vec![
            FeedMatchCandidate {
                id: "f-joy-pod".to_owned(),
                title: "The Joy of Why".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://www.quantamagazine.org/feed/feed/the-joy-of-why".to_owned(),
                site_url: Some("https://quantamagazine.org/tag/the-joy-of-why".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-quanta-yt".to_owned(),
                title: "Quanta Magazine".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UCTpmmkp1E4nmZqWPS-dl5bg"
                        .to_owned(),
                site_url: Some(
                    "https://www.youtube.com/channel/UCTpmmkp1E4nmZqWPS-dl5bg".to_owned(),
                ),
            },
            FeedMatchCandidate {
                id: "f-3b1b-pod".to_owned(),
                title: "The 3b1b Podcast".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://anchor.fm/s/636b4820/podcast/rss".to_owned(),
                site_url: Some("https://www.3blue1brown.com/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-3b1b-yt".to_owned(),
                title: "3Blue1Brown".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
                        .to_owned(),
                site_url: None,
            },
            // Single-word generic bases MUST NOT falsely match (`Criminal` vs `JCS - Criminal Psychology`)
            FeedMatchCandidate {
                id: "f-criminal-pod".to_owned(),
                title: "Criminal".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.megaphone.fm/criminal".to_owned(),
                site_url: Some("https://thisiscriminal.com/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-jcs-yt".to_owned(),
                title: "JCS - Criminal Psychology".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UCYwVxWpjeKFWwu8TML-Te9A"
                        .to_owned(),
                site_url: None,
            },
            // Multi-word raw prefix SHOULD match (`Podcast Italiano` <-> `Podcast Italiano | Learn Italian`),
            // while single stripped word `italiano` MUST NOT link to `Italiano Piano Piano`!
            FeedMatchCandidate {
                id: "f-pi-yt".to_owned(),
                title: "Podcast Italiano".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UCegEedDeryCYSVT7eBCm-RQ"
                        .to_owned(),
                site_url: None,
            },
            FeedMatchCandidate {
                id: "f-pi-pod".to_owned(),
                title: "Podcast Italiano | Learn Italian (Intermediate & Advanced)".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://rss.buzzsprout.com/2413795.rss".to_owned(),
                site_url: Some("https://podcastitaliano.com/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-ipp-pod".to_owned(),
                title: "Italiano Piano Piano".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.ivoox.com/ipp.xml".to_owned(),
                site_url: None,
            },
            // Uncorroborated third-party linkblog (`kottke.org` <-> `NPR Music`) with only 2 cross-links
            FeedMatchCandidate {
                id: "f-kottke-rss".to_owned(),
                title: "kottke.org".to_owned(),
                source_type: FeedType::Rss,
                feed_url: "https://feeds.kottke.org/main".to_owned(),
                site_url: Some("https://kottke.org/".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-npr-yt".to_owned(),
                title: "NPR Music".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC4eYXhJI4-7wSWc8UNRwD4A"
                        .to_owned(),
                site_url: None,
            },
        ];

        let mut observed = HashMap::new();
        observed.insert(("f-kottke-rss".to_owned(), "f-npr-yt".to_owned()), 2);

        let discovery = discover_feed_links(&feeds, &observed, &HashSet::new());
        let auto_pairs: HashSet<(String, String)> = discovery
            .auto_links
            .iter()
            .map(|d| (d.feed_a_id.clone(), d.feed_b_id.clone()))
            .collect();
        let sug_pairs: HashMap<(String, String), FeedMatchReason> = discovery
            .suggestions
            .iter()
            .map(|d| ((d.feed_a_id.clone(), d.feed_b_id.clone()), d.reason))
            .collect();

        // Domain-stem -> YT title suggestions catch Quanta YT <-> Joy of Why AND 3b1b Podcast <-> 3Blue1Brown!
        assert_eq!(
            sug_pairs.get(&("f-joy-pod".to_owned(), "f-quanta-yt".to_owned())),
            Some(&FeedMatchReason::SharedDomainAndTitle)
        );
        assert_eq!(
            sug_pairs.get(&("f-3b1b-pod".to_owned(), "f-3b1b-yt".to_owned())),
            Some(&FeedMatchReason::SharedDomainAndTitle)
        );
        assert_eq!(
            sug_pairs.get(&("f-pi-pod".to_owned(), "f-pi-yt".to_owned())),
            Some(&FeedMatchReason::SharedDomainAndTitle)
        );
        // Single-word false positives are blocked!
        assert!(!sug_pairs.contains_key(&("f-criminal-pod".to_owned(), "f-jcs-yt".to_owned())));
        assert!(!sug_pairs.contains_key(&("f-ipp-pod".to_owned(), "f-pi-yt".to_owned())));
        // Third-party linkblog (`kottke.org` <-> `NPR Music`) with only 2 cross-links is NOT auto-linked
        // and NOT Tier-1 eligible!
        assert!(!auto_pairs.contains(&("f-kottke-rss".to_owned(), "f-npr-yt".to_owned())));
        assert!(!is_feed_pair_tier1_eligible(&feeds[9], &feeds[10], false, false, 2));
        // But `Joy of Why` <-> `Quanta YT` IS corroborated and eligible (unless rejected).
        assert!(is_feed_pair_tier1_eligible(&feeds[0], &feeds[1], false, false, 1));
        assert!(!is_feed_pair_tier1_eligible(&feeds[0], &feeds[1], false, true, 5));
    }

    #[test]
    fn tier1_cross_link_extraction_and_guardrails() {
        let mut blocked = HashSet::new();
        blocked.insert("https://simonwillison.net/".to_owned());

        let html = r#"
            <p>Watch the demo of <datasette-lite> here:
            <iframe src="https://www.youtube.com/embed/9bZkp7q19f0?rel=0"></iframe>
            Support on <a href="https://www.patreon.com/creator">Patreon</a> or visit
            <a href="https://simonwillison.net/">homepage</a>.</p>
        "#;
        let summary = "Also on https://youtu.be/9bZkp7q19f0. Follow https://x.com/simonw!";
        let urls = extract_cross_link_urls(
            Some(html),
            Some(summary),
            Some("https://simonwillison.net/2026/May/1/datasette/"),
            &blocked,
        );
        assert_eq!(urls, vec!["https://youtube.com/watch?v=9bZkp7q19f0".to_owned()]);

        // Companion YouTube + Blog post within 2 days -> accepted!
        let blog = make_entry(
            "e-blog",
            "Building <datasette-lite> in WebAssembly",
            0,
            None,
            "f-simon-rss",
            "Simon Willison's Weblog",
            FeedType::Rss,
        );
        let yt_recent = make_entry(
            "e-yt-new",
            "datasette-lite WebAssembly Demo",
            1,
            Some(900),
            "f-simon-yt",
            "Simon Willison",
            FeedType::Youtube,
        );
        assert!(validate_tier1_cross_link_pair(&blog, &yt_recent).is_some());

        // 5-year-old unrelated video casually cited in 2026 blog post -> VETOED!
        let yt_old_citation = make_entry(
            "e-yt-2019",
            "SQLite Full Text Search Tutorial",
            -5 * 365,
            Some(1200),
            "f-simon-yt",
            "Simon Willison",
            FeedType::Youtube,
        );
        assert!(validate_tier1_cross_link_pair(&blog, &yt_old_citation).is_none());

        // Clip duration veto on Tier 1: 4-min clip vs 45-min podcast -> VETOED!
        let pod = make_entry(
            "e-pod",
            "Lateral Episode 100",
            0,
            Some(2708),
            "f-lat-pod",
            "Lateral with Tom Scott",
            FeedType::Podcast,
        );
        let clip = make_entry(
            "e-clip",
            "Lateral Episode 100 Best Moment",
            0,
            Some(240),
            "f-lat-yt",
            "Lateral with Tom Scott",
            FeedType::Youtube,
        );
        assert!(validate_tier1_cross_link_pair(&pod, &clip).is_none());

        // Same-type RSS <-> RSS citation (e.g. MIT Tech Review newsletter citing Nature) -> VETOED!
        let mit_newsletter = make_entry(
            "e-mit",
            "The Download: AI and Climate",
            0,
            None,
            "f-mit-rss",
            "MIT Technology Review",
            FeedType::Rss,
        );
        let nature_article = make_entry(
            "e-nature",
            "The Download: AI and Climate",
            0,
            None,
            "f-nature-rss",
            "Nature",
            FeedType::Rss,
        );
        assert!(validate_tier1_cross_link_pair(&mit_newsletter, &nature_article).is_none());

        // Conflicting episode# on explicit link (`aboutlogic #23` <-> `aboutlogic premises #10`) -> VETOED!
        let al_23 = make_entry(
            "e-al-23",
            "Rebuilding Mathematics from the Ground Up | Giovanni Sambin | aboutlogic #23",
            0,
            None,
            "f-al-yt",
            "aboutlogic",
            FeedType::Youtube,
        );
        let al_prem_10 = make_entry(
            "e-al-p10",
            "aboutlogic premises #10 | Is Unique Choice Really a Choice? (Follow-up to Giovanni Sambin)",
            5,
            Some(1928),
            "f-al-pod",
            "aboutlogic",
            FeedType::Podcast,
        );
        assert!(validate_tier1_cross_link_pair(&al_23, &al_prem_10).is_none());

        // Release-note blog post citing an Advent video with low title overlap -> VETOED!
        let release_post = make_entry(
            "e-rel",
            "datasette-llm 0.3a0",
            0,
            None,
            "f-simon-rss",
            "Simon Willison's Weblog",
            FeedType::Rss,
        );
        let advent_vid = make_entry(
            "e-adv7",
            "The LLM CLI tool with reasoning, OpenAI endpoints, and integration with Datasette (Advent Day 7)",
            0,
            Some(306),
            "f-simon-yt",
            "Simon Willison",
            FeedType::Youtube,
        );
        assert!(validate_tier1_cross_link_pair(&release_post, &advent_vid).is_none());
    }

    #[test]
    fn tier2_real_world_patterns_aboutlogic_btb_mindscape_quanta_and_lateral() {
        // 1. aboutlogic reordered affixes (`al#27 | ...` <-> `... | aboutlogic #27`, `al:premises#13`)
        let al_pod = make_entry(
            "al-pod-27",
            "al#27 | What Is Intuitionistic Logic?",
            0,
            Some(3600),
            "f-al-pod",
            "aboutlogic",
            FeedType::Podcast,
        );
        let al_yt = make_entry(
            "al-yt-27",
            "What Is Intuitionistic Logic? | aboutlogic #27",
            1,
            Some(3610),
            "f-al-yt",
            "aboutlogic",
            FeedType::Youtube,
        );
        let m_al = score_simulcast_entry_pair(&al_pod, &al_yt).expect("aboutlogic #27 must match");
        assert!(m_al.confidence >= 0.95);

        let al_prem_pod = make_entry(
            "al-pod-p13",
            "al:premises#13 | Gödel's Incompleteness Theorem",
            0,
            Some(1800),
            "f-al-pod",
            "aboutlogic",
            FeedType::Podcast,
        );
        let al_prem_yt = make_entry(
            "al-yt-p13",
            "Godel's Incompleteness Theorem | aboutlogic: premises #13",
            0,
            Some(1810),
            "f-al-yt",
            "aboutlogic",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&al_prem_pod, &al_prem_yt).is_some());

        // 2. Behind the Bastards: DAI 14-min duration gap allowed; Part One vs Part Two vetoed; Weekly 261 vs 262 vetoed!
        let btb_pod_p1 = make_entry(
            "btb-pod-1",
            "Part One: The Worst Grifter in History",
            0,
            Some(4794),
            "f-btb-pod",
            "Behind the Bastards",
            FeedType::Podcast,
        );
        let btb_yt_p1 = make_entry(
            "btb-yt-1",
            "Part One: The Worst Grifter in History",
            0,
            Some(3948),
            "f-btb-yt",
            "Behind the Bastards",
            FeedType::Youtube,
        );
        let btb_yt_p2 = make_entry(
            "btb-yt-2",
            "Part Two: The Worst Grifter in History",
            2,
            Some(3900),
            "f-btb-yt",
            "Behind the Bastards",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&btb_pod_p1, &btb_yt_p1).is_some());
        assert!(
            score_simulcast_entry_pair(&btb_pod_p1, &btb_yt_p2).is_none(),
            "Part One vs Part Two must hard-veto"
        );

        let weekly_261 = make_entry(
            "w-261",
            "Executive Disorder: Weekly 261",
            0,
            Some(3000),
            "f-btb-pod",
            "Behind the Bastards",
            FeedType::Podcast,
        );
        let weekly_262 = make_entry(
            "w-262",
            "Executive Disorder: Weekly 262",
            7,
            Some(2900),
            "f-btb-yt",
            "Behind the Bastards",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&weekly_261, &weekly_262).is_none(),
            "Weekly 261 vs Weekly 262 must hard-veto"
        );

        // 3. Sean Carroll's Mindscape: diacritics (`Žižek`/`Zizek`, `Paşca`/`Pasca`) & AMA title affixes!
        let sc_pod_zizek = make_entry(
            "sc-pod-z",
            "376 | Slavoj Žižek on Philosophy and Reality",
            0,
            Some(4200),
            "f-sc-pod",
            "Sean Carroll's Mindscape",
            FeedType::Podcast,
        );
        let sc_yt_zizek = make_entry(
            "sc-yt-z",
            "Slavoj Zizek on Philosophy and Reality | Mindscape 376",
            1,
            Some(4180),
            "f-sc-yt",
            "Sean Carroll",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&sc_pod_zizek, &sc_yt_zizek).is_some());

        let sc_pod_ama = make_entry(
            "sc-pod-ama",
            "Ask Me Anything | December 2026",
            0,
            Some(7200),
            "f-sc-pod",
            "Sean Carroll's Mindscape",
            FeedType::Podcast,
        );
        let sc_yt_ama = make_entry(
            "sc-yt-ama",
            "Mindscape Ask Me Anything, Sean Carroll | December 2026",
            1,
            Some(7190),
            "f-sc-yt",
            "Sean Carroll",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&sc_pod_ama, &sc_yt_ama).is_some());

        // 4. Quanta / The Joy of Why: 14-day YouTube delay + `"How Do You"` vs `"How To ... | PODCAST: The Joy of Why"`
        let joy_pod = make_entry(
            "joy-pod-1",
            "How Do You Build a Thinking Machine?",
            0,
            Some(2800),
            "f-joy-pod",
            "The Joy of Why",
            FeedType::Podcast,
        );
        let joy_yt = make_entry(
            "joy-yt-1",
            "How To Build a Thinking Machine | PODCAST: The Joy of Why",
            14,
            Some(2790),
            "f-quanta-yt",
            "Quanta Magazine",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&joy_pod, &joy_yt).is_some(),
            "Quanta 14-day delayed YouTube episode must match Joy of Why podcast"
        );
        // Also verify umbrella publisher feed (`Quanta Magazine` RSS <-> `Quanta Magazine` YT)
        // strips explicit `| PODCAST: The Joy of Why` suffix cleanly!
        let quanta_rss_ep = make_entry(
            "quanta-rss-bh",
            "How Do You Take a Picture of a Black Hole?",
            0,
            Some(3586),
            "f-quanta-rss",
            "Quanta Magazine",
            FeedType::Rss,
        );
        let quanta_yt_bh = make_entry(
            "quanta-yt-bh",
            "How To Take a Picture of a Black Hole | PODCAST: The Joy of Why",
            14,
            None,
            "f-quanta-yt",
            "Quanta Magazine",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&quanta_rss_ep, &quanta_yt_bh).is_some(),
            "Umbrella publisher feed pair must strip explicit `| PODCAST: ...` suffix"
        );

        // 5. Lateral clip veto: 4-min YT clip (240s) MUST NOT match 45-min podcast (2708s)!
        let lat_pod = make_entry(
            "lat-pod-1",
            "Why Does Time Slow Down Near Black Holes?",
            0,
            Some(2708),
            "f-lat-pod",
            "Lateral with Tom Scott",
            FeedType::Podcast,
        );
        let lat_clip = make_entry(
            "lat-clip-1",
            "Why Does Time Slow Down Near Black Holes?",
            1,
            Some(240),
            "f-lat-yt",
            "Lateral with Tom Scott",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&lat_pod, &lat_clip).is_none(),
            "4-min YouTube clip must be vetoed against 45-min podcast episode"
        );

        // 5b. Asymmetric preview/trailer title veto (even when YouTube duration is None!)
        let yanss_pod = make_entry(
            "yanss-pod-264",
            "264 - Nobody's Fool - Dan Simons and Christopher Chabris",
            0,
            Some(2926),
            "f-yanss-pod",
            "You Are Not So Smart",
            FeedType::Podcast,
        );
        let yanss_preview = make_entry(
            "yanss-yt-prev",
            "Nobody's Fool Preview - You Are Not So Smart Podcast",
            0,
            None,
            "f-yanss-yt",
            "YouAreNotSoSmart",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&yanss_pod, &yanss_preview).is_none(),
            "Preview video must be vetoed against full podcast episode even without duration"
        );

        // 6. 1-to-1 greedy assignment ensures unique pairing and skips blocked pairs
        let matched = match_linked_feed_entries(
            std::slice::from_ref(&btb_pod_p1),
            &[btb_yt_p1, btb_yt_p2],
            &HashSet::new(),
        );
        assert_eq!(matched.len(), 1);
        assert_eq!(matched[0].entry_a_id, "btb-pod-1");
        assert_eq!(matched[0].entry_b_id, "btb-yt-1");
    }

    #[test]
    fn stage2_review_regressions_utf8_ep_parts_seasons_overflow_cjk_and_generic_feeds() {
        // B1: Multi-byte Unicode whitespace immediately after `href=` / `src=` MUST NOT panic!
        let nbsp_html = "<a href=\u{00A0}https://example.com/post-1>Link</a> <img src=\u{3000}foo> <a HREF=\"HTTPS://EXAMPLE.COM/post-2?utm_source=rss\">Up</a> <a href=\"https://example.com/?utm_source=rss\">Home</a>";
        let extracted = extract_cross_link_urls(Some(nbsp_html), None, None, &HashSet::new());
        assert!(extracted.contains(&"https://example.com/post-1".to_owned()));
        assert!(extracted.contains(&"https://example.com/post-2".to_owned()));
        // Minor 2: Root homepage with only tracking params MUST be filtered after canonicalization!
        assert!(!extracted.contains(&"https://example.com/".to_owned()));

        // M4: Real words starting with `ep` (`Epistemology`, `Epidemic`, `Epilogue`, `Epoch`)
        // MUST NOT be stripped as episode tags!
        let epi_pod = make_entry(
            "epi-1",
            "Epistemology | Foundations of Belief",
            0,
            Some(3000),
            "f-phil-pod",
            "Philosophy Show",
            FeedType::Podcast,
        );
        let epi_yt_diff = make_entry(
            "epi-2",
            "Metaphysics | Foundations of Belief",
            0,
            Some(3000),
            "f-phil-yt",
            "Philosophy Show",
            FeedType::Youtube,
        );
        // `Epistemology` vs `Metaphysics` must remain in core tokens (only 2/4 = 0.50 Jaccard < 0.65).
        assert!(
            score_simulcast_entry_pair(&epi_pod, &epi_yt_diff).is_none(),
            "Epistemology must NOT be stripped as an episode affix"
        );

        // M5: Compact `Pt1`/`Pt2`, `Part1`/`Part2`, `S01E01`/`S01E02`, and unlabeled Part 1 vs Part Two!
        let pt1 = make_entry(
            "pt-1",
            "History of Computing Pt1",
            0,
            Some(3000),
            "f-h-pod",
            "Tech History",
            FeedType::Podcast,
        );
        let pt2 = make_entry(
            "pt-2",
            "History of Computing Pt2",
            1,
            Some(3000),
            "f-h-yt",
            "Tech History",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&pt1, &pt2).is_none());
        assert!(validate_tier1_cross_link_pair(&pt1, &pt2).is_none());

        let unlabeled_p1 = make_entry(
            "unlab-1",
            "History of Computing in Europe",
            0,
            Some(3000),
            "f-h-pod",
            "Tech History",
            FeedType::Podcast,
        );
        let labeled_p2 = make_entry(
            "lab-2",
            "History of Computing in Europe Part Two",
            2,
            Some(3000),
            "f-h-yt",
            "Tech History",
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&unlabeled_p1, &labeled_p2).is_none(),
            "Unlabeled Part 1 must not merge with Part Two"
        );
        assert!(validate_tier1_cross_link_pair(&unlabeled_p1, &labeled_p2).is_none());

        let s1e1 = make_entry(
            "se-1",
            "S01E01 Deep Dive Into Compilers",
            0,
            Some(3000),
            "f-h-pod",
            "Tech History",
            FeedType::Podcast,
        );
        let s1e2 = make_entry(
            "se-2",
            "S01E02 Deep Dive Into Compilers",
            1,
            Some(3000),
            "f-h-yt",
            "Tech History",
            FeedType::Youtube,
        );
        let s2e1 = make_entry(
            "se-3",
            "S02E01 Deep Dive Into Compilers",
            1,
            Some(3000),
            "f-h-yt",
            "Tech History",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&s1e1, &s1e2).is_none());
        assert!(score_simulcast_entry_pair(&s1e1, &s2e1).is_none());
        assert!(validate_tier1_cross_link_pair(&s1e1, &s1e2).is_none());

        // M7: Extreme `i64::MIN` / `i64::MAX` timestamps MUST NOT panic on subtraction!
        let mut min_ts_entry = unlabeled_p1;
        min_ts_entry.published_at_secs = Some(i64::MIN);
        let mut max_ts_entry = make_entry(
            "max-ts",
            "History of Computing in Europe",
            0,
            Some(3000),
            "f-h-yt",
            "Tech History",
            FeedType::Youtube,
        );
        max_ts_entry.published_at_secs = Some(i64::MAX);
        assert!(score_simulcast_entry_pair(&min_ts_entry, &max_ts_entry).is_none());
        assert!(
            validate_tier1_cross_link_pair(&min_ts_entry, &max_ts_entry).is_some(),
            "Overflow-safe Tier-1 date diff still allows strong exact core match"
        );
        let _ = match_linked_feed_entries(
            std::slice::from_ref(&min_ts_entry),
            std::slice::from_ref(&max_ts_entry),
            &HashSet::new(),
        );

        // Minor 1: Generic feed titles (`"Podcast"`, `"Blog"`) MUST NOT auto-link on ExactNormalizedTitle,
        // and newly added hosting domains (`ivoox.com`, `bandcamp.com`, `pocketcasts.com`) MUST NOT match.
        let generic_feeds = vec![
            FeedMatchCandidate {
                id: "f-gen-1".to_owned(),
                title: "Podcast".to_owned(),
                source_type: FeedType::Podcast,
                feed_url: "https://feeds.ivoox.com/a.xml".to_owned(),
                site_url: Some("https://www.ivoox.com/a".to_owned()),
            },
            FeedMatchCandidate {
                id: "f-gen-2".to_owned(),
                title: "Podcast".to_owned(),
                source_type: FeedType::Youtube,
                feed_url:
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC1111111111111111111111"
                        .to_owned(),
                site_url: Some("https://www.ivoox.com/b".to_owned()),
            },
        ];
        let disc = discover_feed_links(&generic_feeds, &HashMap::new(), &HashSet::new());
        assert_eq!(disc.auto_links.len(), 0);
        assert_eq!(disc.suggestions.len(), 0);

        // Minor 2: Identical CJK titles (>= 6 chars) match in Tier-2 even without ASCII spaces!
        let cjk_pod = make_entry(
            "cjk-1",
            "如何理解量子计算基础原理",
            0,
            Some(2400),
            "f-cjk-pod",
            "科技播客",
            FeedType::Podcast,
        );
        let cjk_yt = make_entry(
            "cjk-2",
            "如何理解量子计算基础原理",
            1,
            Some(2410),
            "f-cjk-yt",
            "科技播客",
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&cjk_pod, &cjk_yt).is_some());

        // Minor 2: Linear-time `clean_known_html_tags` on adversarial unmatched `<` sequence.
        let adversarial = format!("{}<p>ok</p>", "<".repeat(5_000));
        assert!(clean_known_html_tags(&adversarial).contains("ok"));
    }

    #[test]
    fn extract_cross_link_urls_preserves_semicolonless_query_params_like_copy_reg_para() {
        let blocked = HashSet::new();
        let html = concat!(
            r#"<p><a href="https://example.org/ep1?id=1&copy=2&reg=3&para=4">Href</a></p>"#,
            r#"<p><a href="https://example.org/ep2?id=1&amp;copy=2&amp;reg=3">Escaped</a></p>"#,
            r#"<iframe src="https://example.org/embed?a=1&reg=us&copy=1"></iframe>"#,
            r#"<p>Plain: https://example.org/ep3?foo=1&copy=yes&para=2.</p>"#,
        );
        let summary = "Summary link: https://example.org/ep4?x=1&reg=eu&copy=true&amp;ok=1";
        let links = extract_cross_link_urls(Some(html), Some(summary), None, &blocked);

        assert!(
            links.iter().any(|u| u == "https://example.org/ep1?copy=2&id=1&para=4&reg=3"),
            "href query params corrupted: {links:?}"
        );
        assert!(
            links.iter().any(|u| u == "https://example.org/ep2?copy=2&id=1&reg=3"),
            "escaped href query params failed: {links:?}"
        );
        assert!(
            links.iter().any(|u| u == "https://example.org/embed?a=1&copy=1&reg=us"),
            "src query params corrupted: {links:?}"
        );
        assert!(
            links.iter().any(|u| u == "https://example.org/ep3?copy=yes&foo=1&para=2"),
            "plain HTML URL query params corrupted: {links:?}"
        );
        assert!(
            links.iter().any(|u| u == "https://example.org/ep4?copy=true&ok=1&reg=eu&x=1"),
            "summary plain URL query params corrupted: {links:?}"
        );
        for u in &links {
            assert!(
                !u.contains('\u{00A9}') && !u.contains('\u{00AE}') && !u.contains('\u{00B6}'),
                "legacy semicolon-less entity corrupted URL: {u}"
            );
        }
    }

    #[test]
    fn numbered_episode_date_affixes_and_bare_show_episode_titles() {
        let sgu_pod_feed = "The Skeptics' Guide to the Universe";
        let sgu_yt_feed = "TheSkepticsGuide";

        // 1. Exact SGU #1120 pattern: podcast adds `- Dec 26 2026`, YouTube omits date.
        let mut sgu_1120_pod = make_entry(
            "sgu-pod-1120",
            "The Skeptics Guide #1120 - Dec 26 2026",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        sgu_1120_pod.summary = Some(
            "Live from Sydney with Guest Rogue Dr. Karl Kruszelnicki; What Have You Changed Your Mind About; Red Flag Green Flag; Science or Fiction"
                .to_owned(),
        );
        let mut sgu_1120_yt = make_entry(
            "sgu-yt-1120",
            "Skeptics Guide #1120",
            0,
            Some(7077),
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        sgu_1120_yt.published_at_secs = sgu_1120_pod.published_at_secs.map(|t| t + 1_297);
        sgu_1120_yt.summary.clone_from(&sgu_1120_pod.summary);

        let m_1120 = score_simulcast_entry_pair(&sgu_1120_pod, &sgu_1120_yt)
            .expect("SGU #1120 podcast and YouTube entries must match");
        assert!(m_1120.confidence >= 0.95);
        assert_eq!(m_1120.reason, "exact_core_title");
        assert!(
            validate_tier1_cross_link_pair(&sgu_1120_pod, &sgu_1120_yt).is_some(),
            "Tier 1 must also accept date-suffixed numbered episode cross-links"
        );

        // 2. SGU #1119 pattern: differing summary wording (podcast blurb vs YouTube show notes).
        let mut sgu_1119_pod = make_entry(
            "sgu-pod-1119",
            "The Skeptics Guide #1119 - Dec 19 2026",
            -7,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        sgu_1119_pod.summary =
            Some("Interview with Massimo Pigliucci; News Items: Learning is Hard".to_owned());
        let mut sgu_1119_yt = make_entry(
            "sgu-yt-1119",
            "Skeptics Guide #1119",
            -7,
            None,
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        sgu_1119_yt.summary = Some(
            "The Skeptic’s Guide to the Universe Skepticast #1119 December 17th 2026 Segment #1. News Items"
                .to_owned(),
        );
        assert!(
            score_simulcast_entry_pair(&sgu_1119_pod, &sgu_1119_yt).is_some(),
            "SGU #1119 must match even when YouTube uses expanded show notes"
        );

        // 3. Different date formats (ISO, slash, dot, 2-digit slash year, brackets, weekday+ISO,
        //    NBSP, inline parens, colon date, and peripheral middle date behind show affixes).
        for dated_title in [
            "The Skeptics Guide #1115 - Nov 21 2026",
            "The Skeptics Guide #1115 - 2026-11-21",
            "The Skeptics Guide #1115 - 11/21/2026",
            "The Skeptics Guide #1115 - 11/21/26",
            "The Skeptics Guide #1115 - 21.11.2026",
            "The Skeptics Guide #1115 - [Nov 21, 2026]",
            "The Skeptics Guide #1115 - Nov\u{00A0}21 2026",
            "Sat, 2026-11-21 | The Skeptics Guide #1115",
            "Sat, 21st November 2026 | The Skeptics Guide #1115",
            "The Skeptics Guide #1115 (Nov 21, 2026)",
            "The Skeptics Guide #1115: November 2026",
            "Skeptics Guide | Nov 21 2026 | #1115",
        ] {
            let pod = make_entry(
                "sgu-pod-1115",
                dated_title,
                -35,
                None,
                "f-sgu-pod",
                sgu_pod_feed,
                FeedType::Podcast,
            );
            let yt = make_entry(
                "sgu-yt-1115",
                "Skeptics Guide #1115",
                -34,
                None,
                "f-sgu-yt",
                sgu_yt_feed,
                FeedType::Youtube,
            );
            assert!(
                score_simulcast_entry_pair(&pod, &yt).is_some(),
                "date format '{dated_title}' must strip cleanly and match"
            );
        }

        // Topic + show affix + date (trailing or behind show affix) strips both cleanly.
        for pod_title in [
            "The Skeptics Guide #1120 - Dr. Karl Live in Sydney - Dec 26, 2026",
            "The Skeptics Guide #1120 | Dec 26, 2026 | Dr. Karl Live in Sydney",
        ] {
            let pod_topic_date = make_entry(
                "pod-topic-date",
                pod_title,
                0,
                None,
                "f-sgu-pod",
                sgu_pod_feed,
                FeedType::Podcast,
            );
            let yt_topic = make_entry(
                "yt-topic",
                "Dr. Karl Live in Sydney | Skeptics Guide #1120",
                0,
                None,
                "f-sgu-yt",
                sgu_yt_feed,
                FeedType::Youtube,
            );
            assert!(score_simulcast_entry_pair(&pod_topic_date, &yt_topic).is_some());
        }

        // Leading-date + numbered episode (`12-26-2026 | Episode 42`, `26-Dec-2026 - Episode 12`,
        // `2026-12-26 | 376 | Topic`, `12 - Dec 26 2026`, `My Show S01E05 - Dec 26 2026`).
        let leading_date_ep42 = make_entry(
            "ld-42-a",
            "12-26-2026 | Episode 42",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        let bare_ep42 = make_entry(
            "ld-42-b",
            "Episode 42",
            0,
            None,
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&leading_date_ep42, &bare_ep42).is_some());

        let leading_dmy_ep12 = make_entry(
            "ld-12-a",
            "26-Dec-2026 - Episode 12",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        let bare_ep12 = make_entry(
            "ld-12-b",
            "Episode 12",
            0,
            None,
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&leading_dmy_ep12, &bare_ep12).is_some());

        let s01e05_pod = make_entry(
            "s1e5-a",
            "The Skeptics Guide S01E05 - Dec 26 2026",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        let s01e05_yt =
            make_entry("s1e5-b", "SGU S01E05", 0, None, "f-sgu-yt", sgu_yt_feed, FeedType::Youtube);
        assert_eq!(
            score_simulcast_entry_pair(&s01e05_pod, &s01e05_yt).map(|m| m.reason),
            Some("episode_number_only_title".to_owned())
        );

        // 4. Bare show+episode-number titles using distinct show abbreviations (`SGU #1120`) and
        //    Tier-1 >21d / Ep1120 parity.
        let sgu_abbrev_yt_72h = make_entry(
            "sgu-yt-abbrev-1",
            "SGU #1120",
            1,
            Some(7077),
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        let m_abbrev = score_simulcast_entry_pair(&sgu_1120_pod, &sgu_abbrev_yt_72h)
            .expect("Abbreviated bare episode title `SGU #1120` within 72h must match");
        assert_eq!(m_abbrev.reason, "episode_number_only_title");

        let mut sgu_abbrev_yt_delayed = make_entry(
            "sgu-yt-abbrev-2",
            "SGU #1120",
            10,
            Some(7077),
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(
            score_simulcast_entry_pair(&sgu_1120_pod, &sgu_abbrev_yt_delayed).is_none(),
            "Abbreviated bare episode title >72h apart without summary overlap must not match"
        );
        sgu_abbrev_yt_delayed.summary.clone_from(&sgu_1120_pod.summary);
        let m_abbrev_delayed = score_simulcast_entry_pair(&sgu_1120_pod, &sgu_abbrev_yt_delayed)
            .expect("Abbreviated bare episode title >72h apart with matching summary must match");
        assert_eq!(m_abbrev_delayed.reason, "episode_number_only_title");

        // Tier-1 explicit link parity for Ep1120 and >21d bare episode links.
        let sgu_ep1120 = make_entry(
            "sgu-ep1120",
            "The Skeptics Guide Ep1120 - Dec 26 2026",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );
        let sgu_abbrev_25d = make_entry(
            "sgu-yt-25d",
            "SGU #1120",
            25,
            Some(7077),
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(validate_tier1_cross_link_pair(&sgu_ep1120, &sgu_abbrev_yt_72h).is_some());
        assert!(validate_tier1_cross_link_pair(&sgu_1120_pod, &sgu_abbrev_25d).is_some());

        // Window guardrails: 60d extended window allows exact bare SGU match, rejects abbreviated;
        // `published_at = None` never fires `episode_number_only_title`.
        let sgu_yt_60d = make_entry(
            "sgu-yt-60d",
            "Skeptics Guide #1120",
            60,
            Some(7077),
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&sgu_1120_pod, &sgu_yt_60d).is_some());
        let mut sgu_abbrev_60d = sgu_abbrev_yt_delayed;
        sgu_abbrev_60d.published_at_secs = sgu_1120_pod.published_at_secs.map(|t| t + 60 * DAY);
        assert!(score_simulcast_entry_pair(&sgu_1120_pod, &sgu_abbrev_60d).is_none());
        let mut sgu_abbrev_no_ts = sgu_abbrev_yt_72h;
        sgu_abbrev_no_ts.published_at_secs = None;
        assert!(score_simulcast_entry_pair(&sgu_1120_pod, &sgu_abbrev_no_ts).is_none());

        // Conflicting episode numbers (#1120 vs #1119) and unnumbered videos remain vetoed.
        assert!(score_simulcast_entry_pair(&sgu_1120_pod, &sgu_1119_yt).is_none());
        assert!(validate_tier1_cross_link_pair(&sgu_1120_pod, &sgu_1119_yt).is_none());
        let sgu_other_vid = make_entry(
            "sgu-yt-other",
            "The Face Value of a Study",
            -2,
            None,
            "f-sgu-yt",
            sgu_yt_feed,
            FeedType::Youtube,
        );
        assert!(score_simulcast_entry_pair(&sgu_1120_pod, &sgu_other_vid).is_none());
    }

    #[test]
    fn date_affix_and_bare_episode_adversarial_vetoes() {
        let sgu_pod_feed = "The Skeptics' Guide to the Universe";
        let sgu_yt_feed = "TheSkepticsGuide";
        let sgu_1120_pod = make_entry(
            "sgu-pod-1120",
            "The Skeptics Guide #1120 - Dec 26 2026",
            0,
            None,
            "f-sgu-pod",
            sgu_pod_feed,
            FeedType::Podcast,
        );

        // 1. Numeric/DMY dates & hyphenated prefixes MUST NOT fabricate episode numbers or merge
        //    different dated episodes (including across the 90-day window).
        for (feed_a, feed_b, title_a, title_b, day_gap) in [
            (
                "Daily Tech News Show",
                "Daily Tech News Show",
                "Daily Tech News Show - 12/25/2026",
                "Daily Tech News Show - 12/10/2026",
                15,
            ),
            (
                "Daily Tech News Show",
                "Daily Tech News Show",
                "Daily Tech News Show: 12/25/2026",
                "Daily Tech News Show: 12/10/2026",
                15,
            ),
            (
                "Daily Tech News Show",
                "Daily Tech News Show",
                "Daily Tech News Show - 26 Oct 2026",
                "Daily Tech News Show - 26 Dec 2026",
                61,
            ),
            (
                "Executive Disorder",
                "Executive Disorder",
                "Executive Disorder Weekly - 12/05/2026",
                "Executive Disorder Weekly - 12/19/2026",
                14,
            ),
            (
                "Weekly News Roundup",
                "Weekly News Roundup",
                "12-05-2026 | Weekly News Roundup",
                "12-19-2026 | Weekly News Roundup",
                14,
            ),
            (
                "Ask Me Anything",
                "Ask Me Anything",
                "01-10-2026 | Ask Me Anything",
                "01-12-2026 | Ask Me Anything",
                61,
            ),
            (
                "News Briefing",
                "News Briefing",
                "5-Minute News Briefing | Dec 19 2026",
                "5-Minute News Briefing | Dec 26 2026",
                7,
            ),
            (
                "News Briefing",
                "News Briefing",
                "Top #5 News Stories | Dec 19 2026",
                "Top #5 News Stories | Dec 26 2026",
                7,
            ),
            ("Q&A Show", "Q&A Show", "Q&A #1 | November 2026", "Q&A #1 | December 2026", 30),
            (
                "Sean Carroll's Mindscape",
                "Sean Carroll",
                "Ask Me Anything | November 2026",
                "Mindscape Ask Me Anything, Sean Carroll | December 2026",
                30,
            ),
        ] {
            let a = make_entry("adv-a", title_a, 0, None, "f-a", feed_a, FeedType::Podcast);
            let b = make_entry("adv-b", title_b, day_gap, None, "f-b", feed_b, FeedType::Youtube);
            assert!(
                score_simulcast_entry_pair(&a, &b).is_none(),
                "Tier 2 MUST veto distinct dated episodes: '{title_a}' vs '{title_b}'"
            );
            assert!(
                validate_tier1_cross_link_pair(&a, &b).is_none(),
                "Tier 1 MUST veto distinct dated episodes: '{title_a}' vs '{title_b}'"
            );
        }

        // 2. Asymmetric bareness & variant/clip/bonus/holiday/malformed-date vetoes against bare
        //    SGU #1120 (both Tier 2 and Tier 1).
        for bad_yt_title in [
            "Why Aliens Have Not Visited Us | Skeptics Guide #1120",
            "Why Aliens Have Not Visited Us (Skeptics Guide #1120)",
            "The Skeptics Guide #1120: Why Aliens Have Not Visited Us",
            "Bonus: The Skeptics Guide #1120",
            "The Skeptics Guide #1120 Q&A",
            "Bonus | Skeptics Guide #1120 | Live",
            "Bonus | SGU | Patreon #1120",
            "Bonus #1120 | The 1120",
            "July 4th | Skeptics Guide #1120",
            "The Skeptics Guide #1120 - 1/2 30",
            "The Skeptics Guide #1120 - 05/15/68",
            "SGU #1120 & #1121",
        ] {
            let bad_yt = make_entry(
                "bad-yt",
                bad_yt_title,
                0,
                None,
                "f-sgu-yt",
                sgu_yt_feed,
                FeedType::Youtube,
            );
            assert!(
                score_simulcast_entry_pair(&sgu_1120_pod, &bad_yt).is_none(),
                "Tier 2 MUST veto '{bad_yt_title}' against bare SGU #1120"
            );
            assert!(
                validate_tier1_cross_link_pair(&sgu_1120_pod, &bad_yt).is_none(),
                "Tier 1 MUST veto '{bad_yt_title}' against bare SGU #1120"
            );
        }

        // 3. Historical topics, extra numeric tokens, season conflicts, umbrella podcast labels,
        //    and real-world sub-series/numeric titles from production feeds.
        for (feed_a, feed_b, title_a, title_b) in [
            (sgu_pod_feed, sgu_yt_feed, "The Skeptics Guide #42 - May 1968", "Skeptics Guide #42"),
            (sgu_pod_feed, sgu_yt_feed, "The Skeptics Guide #42: May 1968", "Skeptics Guide #42"),
            (sgu_pod_feed, sgu_yt_feed, "The Skeptics Guide #42 - 1968", "SGU #42"),
            (sgu_pod_feed, sgu_yt_feed, "The Skeptics Guide #42 - 9/11", "SGU #42"),
            (
                sgu_pod_feed,
                sgu_yt_feed,
                "The Skeptics Guide S02E05 - Dec 26 2026",
                "Skeptics Guide #5",
            ),
            ("aboutlogic", "aboutlogic", "aboutlogic #13", "aboutlogic: premises #13"),
            (sgu_pod_feed, sgu_yt_feed, "Bonus Episode #42", "SGU #42"),
            (
                "My Show",
                "My Show",
                "Season 2 | Show Episode 5 | Official",
                "Season 1 | Show Episode 5 | Audio",
            ),
            (
                "My Show",
                "My Show",
                "Season Two | Show Episode 5 | Official",
                "Season One | Show Episode 5 | Audio",
            ),
            (
                "Quanta Magazine",
                "Quanta Magazine",
                "PODCAST: The Joy of Why | Episode 42 | Official",
                "PODCAST: The Joy of x | Episode 42 | Audio",
            ),
            (
                "Financial Times",
                "Financial Times",
                "Morning Market Briefing - Dec 25, 2026",
                "Morning Market Briefing - Dec 26, 2026",
            ),
            (
                "Financial Times",
                "Financial Times",
                "Morning Market Briefing - Dec 25, 2026",
                "Morning Market Briefing - Dec 28, 2026",
            ),
            (
                "DTNS",
                "DTNS",
                "Daily Tech News Show: 12/25/2026",
                "Daily Tech News Show: 12/26/2026",
            ),
            (
                "Daily Tech News Show",
                "Daily Tech News Show",
                "Daily Tech News Show (2026-12-25) | Morning Tech Briefing",
                "Daily Tech News Show (2026-12-10) | Morning Tech Briefing",
            ),
            (
                "Daily Tech News Show",
                "Daily Tech News Show",
                "Daily Tech News Show: 12/25/2026 | Morning Tech Briefing",
                "Daily Tech News Show: 12/10/2026 | Morning Tech Briefing",
            ),
            (
                "Daily News",
                "Daily News",
                "Morning Global Market Briefing (Dec 19, 2026) | Daily News",
                "Morning Global Market Briefing (Dec 26, 2026) | Daily News",
            ),
            (
                "Bloomberg",
                "Bloomberg",
                "Dec 19, 2026: Morning Global Market Briefing",
                "Dec 26, 2026: Morning Global Market Briefing",
            ),
            ("Planet Money", "Planet Money", "Episode 1,000", "Planet Money #1"),
            ("99% Invisible", "99% Invisible", "1-800-PODCAST", "99% Invisible #1"),
            ("Giant Robots", "Giant Robots", "202: A Full 360", "Giant Robots #202"),
            ("The History of Rome", "The History of Rome", "066- 666", "The History of Rome #66"),
            (
                "You Made It Weird with Pete Holmes",
                "You Made It Weird with Pete Holmes",
                "We Made It Weird #219",
                "You Made It Weird #219",
            ),
        ] {
            let a = make_entry("veto-a", title_a, 0, None, "f-va", feed_a, FeedType::Podcast);
            let b = make_entry("veto-b", title_b, 0, None, "f-vb", feed_b, FeedType::Youtube);
            assert!(
                score_simulcast_entry_pair(&a, &b).is_none(),
                "Tier 2 MUST veto '{title_a}' vs '{title_b}'"
            );
            assert!(
                validate_tier1_cross_link_pair(&a, &b).is_none(),
                "Tier 1 MUST veto '{title_a}' vs '{title_b}'"
            );
        }

        // Positive parity regressions:
        // - `Episode 1,000` matches `#1000`
        // - `S02E05` matches `Season 2 Episode 5` and `Season Two Episode 5`
        // - Single-segment `PODCAST: <Headline>` and numbered `PODCAST: Show #42 | Topic` match
        // - Leading inline date `2026-12-26: ...` and affix-followed inline date `(Dec 26, 2026) | Full Episode`
        // - Numbered episode with 2-day recording-vs-release drift still matches
        for (feed_a, feed_b, title_a, title_b) in [
            ("Planet Money", "Planet Money", "Episode 1,000", "Planet Money #1000"),
            (
                "My Show",
                "My Show",
                "My Show S02E05: Deep Dive Into Compilers",
                "My Show Season 2 Episode 5: Deep Dive Into Compilers",
            ),
            (
                "My Show",
                "My Show",
                "My Show S02E05: Deep Dive Into Compilers",
                "My Show Season Two Episode 5: Deep Dive Into Compilers",
            ),
            (
                "Science Weekly",
                "Science Weekly",
                "PODCAST: Quantum Gravity Explained",
                "PODCAST: Quantum Gravity Explained Full",
            ),
            (
                "Quanta Magazine",
                "Quanta Magazine",
                "PODCAST: The Joy of Why #42 | How To Build a Thinking Machine",
                "PODCAST: The Joy of Why | How To Build a Thinking Machine",
            ),
            (
                sgu_pod_feed,
                sgu_yt_feed,
                "2026-12-26: The Skeptics Guide #1120",
                "Skeptics Guide #1120",
            ),
            (
                sgu_pod_feed,
                sgu_yt_feed,
                "Skeptics Guide #1120 (Dec 26, 2026) | Full Episode",
                "The Skeptics Guide #1120 - Dec 26 2026",
            ),
            (
                sgu_pod_feed,
                sgu_yt_feed,
                "The Skeptics Guide #1119 - Dec 19 2026",
                "Skeptics Guide #1119 - Dec 17 2026",
            ),
        ] {
            let a = make_entry("pos-a", title_a, 0, None, "f-pa", feed_a, FeedType::Podcast);
            let b = make_entry("pos-b", title_b, 0, None, "f-pb", feed_b, FeedType::Youtube);
            assert!(
                score_simulcast_entry_pair(&a, &b).is_some(),
                "Tier 2 MUST match '{title_a}' vs '{title_b}'"
            );
            assert!(
                validate_tier1_cross_link_pair(&a, &b).is_some(),
                "Tier 1 MUST match '{title_a}' vs '{title_b}'"
            );
        }
    }

    #[test]
    fn binary_searched_lookup_tables_are_strictly_sorted() {
        for (name, slice) in [
            ("GENERIC_HOSTING_DOMAINS", GENERIC_HOSTING_DOMAINS),
            ("TIER1_BOILERPLATE_DOMAINS", TIER1_BOILERPLATE_DOMAINS),
            ("KNOWN_HTML_TAGS", KNOWN_HTML_TAGS),
            ("FEED_TITLE_NOISE_WORDS", FEED_TITLE_NOISE_WORDS),
            ("CONTENT_STOPWORDS", CONTENT_STOPWORDS),
            ("GENERIC_AFFIX_WORDS", GENERIC_AFFIX_WORDS),
            ("NEUTRAL_EPISODE_TITLE_WORDS", NEUTRAL_EPISODE_TITLE_WORDS),
            ("BARE_SHOW_CONNECTOR_WORDS", BARE_SHOW_CONNECTOR_WORDS),
            ("CALENDAR_WEEKDAY_NAMES", CALENDAR_WEEKDAY_NAMES),
            ("PREVIEW_OR_CLIP_MARKERS", PREVIEW_OR_CLIP_MARKERS),
            ("TWO_LABEL_PUBLIC_SUFFIXES", TWO_LABEL_PUBLIC_SUFFIXES),
        ] {
            for pair in slice.windows(2) {
                assert!(
                    pair[0] < pair[1],
                    "{name} must be strictly ASCII-sorted without duplicates: {:?} >= {:?}",
                    pair[0],
                    pair[1]
                );
            }
        }
        for pair in CALENDAR_MONTH_NAMES.windows(2) {
            assert!(
                pair[0].0 < pair[1].0,
                "CALENDAR_MONTH_NAMES must be strictly ASCII-sorted without duplicates: {:?} >= {:?}",
                pair[0].0,
                pair[1].0
            );
            assert!(
                (1..=12).contains(&pair[0].1) && (1..=12).contains(&pair[1].1),
                "CALENDAR_MONTH_NAMES month values must be in 1..=12"
            );
        }
    }
}
