use std::{
    collections::{HashMap, HashSet},
    hash::BuildHasher,
};

use jiff::{Timestamp, civil::Date, tz::Offset};
use serde::{Deserialize, Serialize};
use url::Url;

use crate::{
    identity::canonicalize_url_match_key,
    simulcast::sanitize_link_confidence,
    simulcast_match::{
        ParsedEntryTitle, ShowAffixVocab, TitleDate, build_show_affix_vocab_from_iter,
        compute_content_token_overlap, date_matches_year_month, dates_within_drift,
        extract_cross_link_urls, fold_and_clean_text, has_conflicting_part_number,
        has_conflicting_podcast_label, has_conflicting_season_episode,
        has_conflicting_season_number, has_conflicting_title_date, has_non_latin_script,
        has_preview_or_clip_marker, is_content_stopword, make_civil_date, parse_calendar_day,
        parse_calendar_month, parse_calendar_year, parse_date_affix_segment, parse_entry_title,
        split_title_segments, tokenize_alnum,
    },
    url_guard::clean_display_host,
};

/// Default minimum confidence score accepted by [`detect_feed_rebroadcasts`].
pub const REBROADCAST_DEFAULT_MIN_CONFIDENCE: f64 = 0.80;

/// Normal minimum publish-date separation (14 days) for title-only rebroadcast matches.
/// Closer pairs require Tier-1 identity reuse, an explicit rebroadcast/update marker, or strong
/// non-boilerplate description shingle overlap.
const MIN_TITLE_ONLY_GAP_SECS: i64 = 14 * 86_400;

/// Minimum publish-date separation (45 days) for relaxed Tier-3 content-only matching without
/// title overlap or rebroadcast cues (prevents short 2-4 week seasonal templates from colliding).
const MIN_CONTENT_ONLY_GAP_SECS: i64 = 45 * 86_400;

/// Maximum tokens per entry used to construct 4-word description shingles.
const MAX_SHINGLE_TOKENS: usize = 400;

/// Number of words per sliding description shingle.
const SHINGLE_WINDOW: usize = 4;

/// Absolute ceiling on document frequency for non-boilerplate shingles and chapter titles in large
/// feeds (genuine rebroadcasts repeat an episode's unique phrasing at most a handful of times,
/// whereas seasonal promos, credits, and CTAs repeat across dozens of episodes).
const MAX_NON_BOILERPLATE_DF: usize = 5;

/// Minimum non-boilerplate shared shingles for corroborating description containment.
const MIN_SHARED_SHINGLES: usize = 8;

/// Minimum non-boilerplate shared shingles for standalone Tier-3 `description_shingles` matches.
const MIN_STANDALONE_SHINGLES: usize = 10;

/// Maximum distinct same-feed older entries an entry's show notes may link to before being treated
/// as a "related episodes" list rather than a single backlink to an original episode.
const MAX_SAME_FEED_OUTBOUND_LINKS: usize = 2;

/// Maximum allowed day drift between an extracted exact original-air-date hint and `published_at`
/// (accommodates timezone and radio-vs-podcast release offsets without jumping to adjacent weekly
/// episodes on multi-episode-per-week feeds).
const MAX_EXACT_AIR_DATE_DRIFT_DAYS: i32 = 2;

/// Minimum positive duration increase (seconds) to suspect new update material beyond typical DAI
/// ad-load variation.
const UPDATE_DURATION_MIN_DELTA_SECS: i64 = 600;

/// Minimum relative duration increase (`delta / older_duration`) required alongside
/// [`UPDATE_DURATION_MIN_DELTA_SECS`] to flag `duration_significantly_longer`.
const UPDATE_DURATION_MIN_RATIO: f64 = 0.12;

/// Maximum hops when unwrapping chained podcast analytics/DAI redirect prefixes.
const MAX_AUDIO_REDIRECT_UNWRAP_HOPS: usize = 6;

/// Query parameter keys stripped when normalizing podcast enclosure audio URLs (tracking,
/// analytics, and cachebuster parameters); episode-identifying parameters are preserved.
/// MUST stay sorted lexicographically for binary search.
const AUDIO_NOISE_QUERY_KEYS: &[&str] = &[
    "_",
    "app",
    "cachebuster",
    "cb",
    "client",
    "d",
    "dest",
    "dl",
    "download",
    "fbclid",
    "feed",
    "gclid",
    "platform",
    "player",
    "ref",
    "rss",
    "s",
    "source",
    "src",
    "t",
    "timestamp",
    "ts",
    "u",
    "updated",
    "v",
    "ver",
    "version",
];

/// Known podcast analytics/DAI redirect prefix hosts whose path wraps the origin audio URL.
/// MUST stay sorted lexicographically for binary search.
const PODCAST_ANALYTICS_PREFIX_HOSTS: &[&str] = &[
    "aphid.fireside.fm",
    "arttrk.com",
    "chrt.fm",
    "chtbl.com",
    "claritaspod.com",
    "dts.podtrac.com",
    "mgln.ai",
    "op3.dev",
    "pdst.fm",
    "pfx.vpixl.com",
    "play.podtrac.com",
    "podtrac.com",
    "prfx.byspotify.com",
    "pscrb.fm",
    "swap.fm",
    "tracking.swap.fm",
    "verifi.podscribe.com",
];

/// Generic chapter titles ignored when comparing podcast chapter fingerprints.
/// MUST stay sorted lexicographically for binary search.
const GENERIC_CHAPTER_TITLES: &[&str] = &[
    "ad",
    "ad break",
    "ads",
    "advertisement",
    "break",
    "chapter",
    "closing",
    "commercial",
    "commercial break",
    "credits",
    "end",
    "host in",
    "hosts in",
    "intro",
    "introduction",
    "marker",
    "midroll",
    "music",
    "opening",
    "outro",
    "part",
    "postroll",
    "preroll",
    "preview",
    "promo",
    "segment",
    "sponsor",
    "sponsor break",
    "sponsors",
    "start",
    "teaser",
    "welcome",
    "wrap up",
];

/// Multi-word rebroadcast phrases checked in normalized title affixes / edge segments.
const REBROADCAST_TITLE_PHRASES: &[&str] = &[
    "best of",
    "encore episode",
    "encore presentation",
    "fan favorite",
    "fan favourite",
    "from our archive",
    "from our archives",
    "from the archive",
    "from the archives",
    "from the vault",
    "holiday replay",
    "in case you missed it",
    "in the archives",
    "listener favorite",
    "listener favourite",
    "out of the vault",
    "re air",
    "re broadcast",
    "re issue",
    "re post",
    "re release",
    "re run",
    "summer replay",
    "summer series",
    "winter replay",
    "winter series",
];

/// Single-word rebroadcast markers recognized as edge affixes or bracketed tags.
/// MUST stay sorted lexicographically for binary search.
const REBROADCAST_TITLE_WORDS: &[&str] = &[
    "archive",
    "archives",
    "classic",
    "classics",
    "encore",
    "flashback",
    "icymi",
    "reair",
    "rebroadcast",
    "redux",
    "reissue",
    "repeat",
    "replay",
    "repost",
    "rerelease",
    "rerun",
    "selects",
    "throwback",
    "vault",
];

/// Multi-word update / revisited phrases recognized in title affixes.
/// Includes both `"director cut"` (after possessive `'s` stripping on `"Director's Cut"`) and
/// `"directors cut"`.
const UPDATE_TITLE_PHRASES: &[&str] = &[
    "an update",
    "deluxe edition",
    "director cut",
    "directors cut",
    "follow up",
    "new update",
    "plus update",
    "re examined",
    "with an update",
    "with update",
];

/// Single-word update / revisited markers recognized in title affixes.
/// MUST stay sorted lexicographically for binary search.
const UPDATE_TITLE_WORDS: &[&str] = &[
    "epilogue",
    "extended",
    "followup",
    "reexamined",
    "reloaded",
    "remastered",
    "revisit",
    "revisited",
    "update",
    "updated",
];

/// Unambiguous rebroadcast cues scanned in the opening ~600 characters of show notes.
const SHOW_NOTES_REBROADCAST_PHRASES: &[&str] = &[
    "bringing back a favorite",
    "bringing back an episode",
    "bringing back one of our",
    "bringing back this episode",
    "encore episode",
    "encore presentation",
    "first aired",
    "first broadcast",
    "from our archive",
    "from our archives",
    "from our vault",
    "from the archive",
    "from the archives",
    "from the vault",
    "in this encore",
    "in this rebroadcast",
    "into our archive",
    "into the archive",
    "originally aired",
    "originally broadcast",
    "originally ran",
    "out of the vault",
    "pulling an episode from",
    "re airing",
    "re release of",
    "re releasing",
    "reairing",
    "rebroadcast of",
    "rerelease of",
    "rereleasing",
    "revisiting an episode",
    "revisiting our episode",
    "revisiting this episode",
    "this encore",
    "this is a rebroadcast",
    "this rebroadcast",
];

/// Publish/release cues that require nearby episode/podcast context so film/album/book podcasts
/// ("when this album was originally released in 1997") do not trigger false rebroadcast cues.
const SHOW_NOTES_CONTEXT_RELEASE_PHRASES: &[&str] =
    &["first published", "first released", "originally published", "originally released"];

/// Context words validating [`SHOW_NOTES_CONTEXT_RELEASE_PHRASES`] in show notes.
/// MUST stay sorted lexicographically for binary search.
const EPISODE_CONTEXT_WORDS: &[&str] = &[
    "archive",
    "archives",
    "broadcast",
    "classic",
    "conversation",
    "encore",
    "episode",
    "episodes",
    "interview",
    "podcast",
    "rebroadcast",
    "rerun",
    "segment",
    "series",
    "show",
    "story",
    "vault",
];

/// Non-episode creative-work nouns that invalidate a following `"originally published"` /
/// `"first published"` / `"originally released"` / `"first released"` phrase when no episode
/// context word intervenes (e.g. `"talk about that book, originally published in 2020"`).
/// MUST stay sorted lexicographically for binary search.
const NON_EPISODE_WORK_NOUNS: &[&str] = &[
    "album",
    "article",
    "biography",
    "book",
    "comic",
    "documentary",
    "essay",
    "film",
    "manifesto",
    "memoir",
    "movie",
    "novel",
    "paper",
    "play",
    "poem",
    "song",
    "study",
];

/// Unambiguous trailing bare title suffixes stripped even without parentheses/delimiters
/// (e.g. `"Kevin Barnett Re-Release"`, `"Bo Burnham #3 Re-Release"`).
const TRAILING_BARE_REBROADCAST_SUFFIXES: &[&str] =
    &["re-release", "rerelease", "rebroadcast", "re-run", "rerun"];

/// Strong update cues scanned in the opening ~800 characters of show notes that explicitly
/// indicate an updated rebroadcast (eligible both to corroborate a rebroadcast pair and to flag
/// `has_updates`).
const SHOW_NOTES_STRONG_UPDATE_PHRASES: &[&str] = &[
    "check back in with",
    "checked back in",
    "checking back in",
    "new epilogue",
    "new intro",
    "new outro",
    "revisit this story",
    "revisiting this story",
    "since this episode aired",
    "since this episode first",
    "since this first aired",
    "since this originally aired",
    "since we first aired",
    "since we first released",
    "update at the end",
    "update at the top",
    "update on what happened",
    "updated edition",
    "updated version",
    "updated with",
    "we added a",
    "we check back in",
    "we updated",
    "weve added",
    "weve updated",
    "with a new update",
    "with an update",
];

/// Conversational show-notes phrases that commonly appear in ordinary non-rebroadcast episodes
/// ("in this new interview...", "we catch up with..."). They flag `has_updates` once a pair is
/// already confirmed as a rebroadcast, but never unlock weak title/link matches on their own.
const SHOW_NOTES_SOFT_UPDATE_PHRASES: &[&str] = &[
    "catch up with",
    "catching up with",
    "caught up with",
    "new conversation",
    "new interview",
    "new reporting",
    "new update",
    "what happened next",
];

/// Explicit original-air lead phrases scanned in show notes (always valid on word boundaries).
const SHOW_NOTES_EXPLICIT_AIR_DATE_PHRASES: &[&str] = &[
    "originally aired",
    "originally broadcast",
    "originally ran",
    "originally recorded",
    "first aired",
    "first broadcast",
    "episode from",
];

/// Bracketed title air-date lead phrases (strictly excludes unqualified `"released in"` /
/// `"published in"` / `"back in"` so movie/book titles like `"Inception (Released in 2010)"` are
/// never stripped or flagged as rebroadcasts).
const BRACKET_AIR_DATE_LEAD_PHRASES: &[&str] = &[
    "originally aired",
    "originally broadcast",
    "originally recorded",
    "first aired",
    "first broadcast",
];

/// Month abbreviations whose trailing `.` must not be treated as a sentence boundary.
/// MUST stay sorted lexicographically for binary search.
const MONTH_DOT_ABBREVS: &[&str] =
    &["apr", "aug", "dec", "feb", "jan", "jul", "jun", "mar", "nov", "oct", "sep", "sept"];

/// Detection tier classifying how a rebroadcast pair was identified.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum RebroadcastTier {
    IdentityReuse,
    TitleAndStructure,
    ContentFingerprint,
}

impl RebroadcastTier {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::IdentityReuse => "identity_reuse",
            Self::TitleAndStructure => "title_and_structure",
            Self::ContentFingerprint => "content_fingerprint",
        }
    }
}

impl std::str::FromStr for RebroadcastTier {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> anyhow::Result<Self> {
        match s.trim().to_ascii_lowercase().replace('-', "_").as_str() {
            "identity_reuse" => Ok(Self::IdentityReuse),
            "title_and_structure" => Ok(Self::TitleAndStructure),
            "content_fingerprint" => Ok(Self::ContentFingerprint),
            other => anyhow::bail!(
                "Invalid rebroadcast tier '{other}': expected 'identity_reuse', 'title_and_structure', or 'content_fingerprint'"
            ),
        }
    }
}

/// Extracted hint about when a rebroadcast episode originally aired.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "precision", rename_all = "snake_case")]
pub enum OriginalAirDateHint {
    Exact {
        year: i16,
        month: i8,
        day: i8,
    },
    /// Numeric `A/B/YYYY` where both `A` and `B` are `1..=12` (valid as both MDY and DMY).
    Ambiguous {
        year: i16,
        mdy_month: i8,
        mdy_day: i8,
        dmy_month: i8,
        dmy_day: i8,
    },
    YearMonth {
        year: i16,
        month: i8,
    },
    Year {
        year: i16,
    },
}

impl OriginalAirDateHint {
    #[must_use]
    pub fn format_short(self) -> String {
        match self {
            Self::Exact { year, month, day } => format!("{year:04}-{month:02}-{day:02}"),
            Self::Ambiguous { year, mdy_month, mdy_day, dmy_month, dmy_day } => {
                format!("{year:04}-{mdy_month:02}-{mdy_day:02}/{dmy_month:02}-{dmy_day:02}")
            }
            Self::YearMonth { year, month } => format!("{year:04}-{month:02}"),
            Self::Year { year } => format!("{year:04}"),
        }
    }

    #[must_use]
    const fn year(self) -> i16 {
        match self {
            Self::Exact { year, .. }
            | Self::Ambiguous { year, .. }
            | Self::YearMonth { year, .. }
            | Self::Year { year } => year,
        }
    }

    #[must_use]
    const fn is_exact_like(self) -> bool {
        matches!(self, Self::Exact { .. } | Self::Ambiguous { .. })
    }

    fn matches_date(self, candidate: Date) -> bool {
        match self {
            Self::Exact { year, month, day } => {
                make_civil_date(year, month, day).is_some_and(|hint| {
                    dates_within_drift(hint, candidate, MAX_EXACT_AIR_DATE_DRIFT_DAYS)
                })
            }
            Self::Ambiguous { year, mdy_month, mdy_day, dmy_month, dmy_day } => {
                make_civil_date(year, mdy_month, mdy_day).is_some_and(|hint| {
                    dates_within_drift(hint, candidate, MAX_EXACT_AIR_DATE_DRIFT_DAYS)
                }) || make_civil_date(year, dmy_month, dmy_day).is_some_and(|hint| {
                    dates_within_drift(hint, candidate, MAX_EXACT_AIR_DATE_DRIFT_DAYS)
                })
            }
            Self::YearMonth { year, month } => {
                date_matches_year_month(candidate, year, month, MAX_EXACT_AIR_DATE_DRIFT_DAYS)
            }
            Self::Year { year } => candidate.year() == year,
        }
    }

    /// Strict 0-day calendar match for exact air-date hints (same UTC calendar date).
    fn matches_same_calendar_day(self, candidate: Date) -> bool {
        match self {
            Self::Exact { year, month, day } => {
                make_civil_date(year, month, day).is_some_and(|hint| hint == candidate)
            }
            Self::Ambiguous { year, mdy_month, mdy_day, dmy_month, dmy_day } => {
                make_civil_date(year, mdy_month, mdy_day).is_some_and(|hint| hint == candidate)
                    || make_civil_date(year, dmy_month, dmy_day)
                        .is_some_and(|hint| hint == candidate)
            }
            Self::YearMonth { .. } | Self::Year { .. } => false,
        }
    }
}

/// Pure metadata snapshot of an entry within a single feed for rebroadcast scanning.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RebroadcastEntryCandidate {
    pub id: String,
    pub title: String,
    pub summary: Option<String>,
    pub content_html: Option<String>,
    pub url: Option<String>,
    pub url_match_key: Option<String>,
    pub audio_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub transcript_url: Option<String>,
    pub chapter_titles: Vec<String>,
    pub published_at_secs: Option<i64>,
    pub created_at_secs: i64,
    pub feed_title: String,
}

/// Configuration for [`detect_feed_rebroadcasts`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RebroadcastMatchConfig {
    /// Minimum accepted match confidence (default [`REBROADCAST_DEFAULT_MIN_CONFIDENCE`]).
    pub min_confidence: f64,
}

impl Default for RebroadcastMatchConfig {
    fn default() -> Self {
        Self { min_confidence: REBROADCAST_DEFAULT_MIN_CONFIDENCE }
    }
}

/// A matched pair linking a newer rebroadcast entry to an older original entry in the same feed.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ScoredRebroadcastMatch {
    /// Newer rebroadcast entry ID.
    pub rebroadcast_id: String,
    /// Matched older entry ID (immediate matched predecessor).
    pub original_id: String,
    /// Earliest original entry ID in the resolved edition chain.
    pub root_original_id: String,
    /// Newest entry ID in the resolved edition chain (canonical edition for Reader/playback).
    pub canonical_latest_id: String,
    pub tier: RebroadcastTier,
    pub confidence: f64,
    pub reasons: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub days_apart: i64,
    pub duration_delta_secs: Option<i64>,
    pub original_air_hint: Option<OriginalAirDateHint>,
}

/// Chronological edition chain `[oldest, ..., newest]` resolved from matched rebroadcast pairs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct RebroadcastEditionChain {
    /// Entry IDs ordered chronologically from oldest original to newest rebroadcast.
    pub edition_ids: Vec<String>,
    /// Earliest edition ID (`edition_ids[0]`).
    pub root_original_id: String,
    /// Newest edition ID (`edition_ids.last()`), preferred when opening any entry in the chain.
    pub canonical_latest_id: String,
    /// True if any rebroadcast edge in the chain carries update signals.
    pub has_updates: bool,
}

/// Entry with explicit rebroadcast/archive cues whose original episode was not found in the feed.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct StandaloneRebroadcastCue {
    pub entry_id: String,
    pub cues: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub original_air_hint: Option<OriginalAirDateHint>,
}

/// Full per-feed output of [`detect_feed_rebroadcasts`].
#[derive(Debug, Default, Clone, PartialEq, Serialize)]
pub struct FeedRebroadcastDetection {
    pub matches: Vec<ScoredRebroadcastMatch>,
    pub chains: Vec<RebroadcastEditionChain>,
    pub standalone: Vec<StandaloneRebroadcastCue>,
}

// ---------------------------------------------------------------------------
// Canonical Podcast Audio URL Unwrapping
// ---------------------------------------------------------------------------

fn is_audio_redirect_prefix_host(host: &str) -> bool {
    let clean = host.trim_end_matches('.').to_ascii_lowercase();
    let no_www = clean.strip_prefix("www.").unwrap_or(&clean);
    PODCAST_ANALYTICS_PREFIX_HOSTS.binary_search(&no_www).is_ok()
}

fn looks_like_embedded_hostname(segment: &str) -> bool {
    if segment.len() < 4 || !segment.contains('.') {
        return false;
    }
    let lower = segment.to_ascii_lowercase();
    if [
        ".mp3", ".m4a", ".mp4", ".ogg", ".opus", ".wav", ".aac", ".flac", ".xml", ".rss", ".json",
        ".html",
    ]
    .iter()
    .any(|ext| lower.ends_with(ext))
    {
        return false;
    }
    let Some(first) = lower.split('.').next() else {
        return false;
    };
    let Some(last) = lower.rsplit('.').next() else {
        return false;
    };
    !first.is_empty()
        && last.len() >= 2
        && last.bytes().all(|b| b.is_ascii_alphabetic())
        && lower.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-'))
}

fn append_query_if_missing(candidate: &mut String, parsed: &Url) {
    if let Some(q) = parsed.query()
        && !candidate.contains('?')
    {
        candidate.push('?');
        candidate.push_str(q);
    }
}

fn unwrap_one_audio_prefix(parsed: &Url) -> Option<Url> {
    let host = parsed.host_str()?;
    if !is_audio_redirect_prefix_host(host) {
        return None;
    }
    let raw_path = parsed.path().trim_start_matches('/');
    if raw_path.is_empty() {
        return None;
    }
    if let Some(pos) = raw_path.find("https://").or_else(|| raw_path.find("http://")) {
        let mut candidate = raw_path[pos..].to_owned();
        append_query_if_missing(&mut candidate, parsed);
        return Url::parse(&candidate).ok();
    }
    // Path-encoded downstream URL without scheme, e.g.:
    // `https://dts.podtrac.com/redirect.mp3/traffic.libsyn.com/secure/show/ep42.mp3?episode_id=1`
    let mut byte_offset = 0usize;
    for seg in raw_path.split('/') {
        if looks_like_embedded_hostname(seg) {
            let tail = &raw_path[byte_offset..];
            if tail.contains('/') {
                let mut candidate = format!("https://{tail}");
                append_query_if_missing(&mut candidate, parsed);
                return Url::parse(&candidate).ok();
            }
        }
        byte_offset += seg.len() + 1;
    }
    None
}

fn is_audio_noise_query_key(raw_key: &str) -> bool {
    let lower = raw_key.trim().to_ascii_lowercase();
    lower.starts_with("utm_") || AUDIO_NOISE_QUERY_KEYS.binary_search(&lower.as_str()).is_ok()
}

/// Normalizes a podcast enclosure audio URL by unwrapping known analytics/DAI redirect prefixes
/// and stripping tracking/cachebuster query params while preserving identifying query parameters.
#[must_use]
pub fn canonicalize_podcast_audio_url(raw: &str) -> Option<String> {
    let mut current = Url::parse(raw.trim()).ok()?;
    if !matches!(current.scheme(), "http" | "https") {
        return None;
    }
    for _ in 0..MAX_AUDIO_REDIRECT_UNWRAP_HOPS {
        if let Some(next) = unwrap_one_audio_prefix(&current) {
            current = next;
        } else {
            break;
        }
    }
    let host = clean_display_host(current.host_str()?)?;
    let path = current.path().trim_end_matches('/');
    if path.len() < 4 || path == "/" {
        return None;
    }
    let mut kept_params: Vec<(&str, Option<&str>)> = current.query().map_or_default(|q| {
        q.split('&')
            .filter(|seg| !seg.is_empty())
            .filter_map(|seg| {
                let (k, v) = match seg.split_once('=') {
                    Some((k, v)) => (k, Some(v)),
                    None => (seg, None),
                };
                (!is_audio_noise_query_key(k)).then_some((k, v))
            })
            .collect()
    });
    kept_params.sort_unstable();

    let mut out = format!("https://{host}{path}");
    if !kept_params.is_empty() {
        out.push('?');
        for (idx, (k, v)) in kept_params.into_iter().enumerate() {
            if idx > 0 {
                out.push('&');
            }
            out.push_str(k);
            if let Some(val) = v {
                out.push('=');
                out.push_str(val);
            }
        }
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// Rebroadcast & Update Affix / Show-Notes Extraction
// ---------------------------------------------------------------------------

#[derive(Debug, Default)]
struct TitleAffixAnalysis {
    cleaned_title: String,
    rebroadcast_cues: Vec<String>,
    update_cues: Vec<String>,
    air_date_hint: Option<OriginalAirDateHint>,
}

fn contains_phrase_tokens(haystack_words: &[String], phrase: &str) -> bool {
    let needle: Vec<&str> = phrase.split_whitespace().collect();
    if needle.is_empty() || needle.len() > haystack_words.len() {
        return false;
    }
    haystack_words
        .windows(needle.len())
        .any(|win| win.iter().zip(needle.iter()).all(|(a, b)| a.as_str() == *b))
}

fn contains_calendar_date_or_year(words: &[String]) -> bool {
    words.iter().any(|w| parse_calendar_year(w).is_some() || parse_calendar_month(w).is_some())
}

fn is_only_show_or_ep_prefix(segment: &str, show_tokens: &HashSet<String>) -> bool {
    let words = tokenize_alnum(segment);
    if words.is_empty() || words.len() > 5 {
        return false;
    }
    words.iter().all(|w| {
        let s = w.as_str();
        s.bytes().all(|b| b.is_ascii_digit())
            || show_tokens.contains(s)
            || is_content_stopword(s)
            || matches!(s, "ep" | "episode" | "no" | "part" | "podcast" | "pt" | "season" | "show")
    })
}

fn segment_rebroadcast_and_update_flags(
    segment: &str,
    show_tokens: &HashSet<String>,
    is_bracketed: bool,
) -> (bool, bool, bool) {
    let words = tokenize_alnum(segment);
    if words.is_empty() {
        return (false, false, false);
    }
    let has_rebroadcast_phrase =
        REBROADCAST_TITLE_PHRASES.iter().any(|p| contains_phrase_tokens(&words, p));
    let has_rebroadcast_word =
        words.iter().any(|w| REBROADCAST_TITLE_WORDS.binary_search(&w.as_str()).is_ok());
    let has_update_phrase = UPDATE_TITLE_PHRASES.iter().any(|p| contains_phrase_tokens(&words, p));
    let has_update_word =
        words.iter().any(|w| UPDATE_TITLE_WORDS.binary_search(&w.as_str()).is_ok());

    let has_rebroadcast = has_rebroadcast_phrase || has_rebroadcast_word;
    let has_update = has_update_phrase || has_update_word;
    if !has_rebroadcast && !has_update {
        return (false, false, false);
    }

    // Never treat `"Best of 2025"` / `"Best of the Year"` compilations as rebroadcast wrappers.
    if contains_phrase_tokens(&words, "best of")
        && (contains_calendar_date_or_year(&words) || contains_phrase_tokens(&words, "the year"))
    {
        return (false, false, false);
    }

    // Never strip dated periodic updates such as `(May 2024 Update)` / `(2025 Edition Update)`
    // because stripping them erases `title_date` and causes distinct annual/monthly editions to
    // collide.
    if has_update && !has_rebroadcast && contains_calendar_date_or_year(&words) {
        return (false, false, false);
    }

    // Check if the entire segment is ONLY wrapper/affix tokens (rebroadcast/update/show/ep/year).
    let is_pure_affix = words.iter().all(|w| {
        let s = w.as_str();
        REBROADCAST_TITLE_WORDS.binary_search(&s).is_ok()
            || UPDATE_TITLE_WORDS.binary_search(&s).is_ok()
            || show_tokens.contains(s)
            || is_content_stopword(s)
            || matches!(
                s,
                "air"
                    | "aired"
                    | "best"
                    | "broadcast"
                    | "case"
                    | "cut"
                    | "deluxe"
                    | "director"
                    | "directors"
                    | "edition"
                    | "ep"
                    | "episode"
                    | "examined"
                    | "fan"
                    | "favorite"
                    | "favourite"
                    | "follow"
                    | "holiday"
                    | "issue"
                    | "listener"
                    | "missed"
                    | "new"
                    | "originally"
                    | "out"
                    | "plus"
                    | "podcast"
                    | "post"
                    | "presentation"
                    | "published"
                    | "re"
                    | "release"
                    | "released"
                    | "run"
                    | "series"
                    | "show"
                    | "special"
                    | "summer"
                    | "up"
                    | "version"
                    | "winter"
            )
            || (s.bytes().all(|b| b.is_ascii_digit()) && s.len() <= 4)
            || (is_bracketed
                && (parse_calendar_month(s).is_some()
                    || parse_calendar_day(s).is_some()
                    || parse_calendar_year(s).is_some()))
    });

    (has_rebroadcast, has_update, is_pure_affix)
}

fn extract_bracket_air_date_hint(
    inner: &str,
    entry_date: Option<Date>,
) -> Option<OriginalAirDateHint> {
    let entry_year = entry_date.map(Date::year);
    let (hint, is_recorded) =
        extract_air_date_matching_phrases(inner, BRACKET_AIR_DATE_LEAD_PHRASES, entry_year, false)?;
    if is_recorded && entry_date.is_none() {
        return None;
    }
    is_hint_strictly_older_than_entry(hint, entry_date).then_some(hint)
}

fn strip_bracketed_tags(
    folded: &str,
    show_tokens: &HashSet<String>,
    entry_date: Option<Date>,
    analysis: &mut TitleAffixAnalysis,
) -> String {
    let mut text = folded.trim().to_owned();
    // Repeatedly peel leading or trailing `(...)` / `[...]` tags that are rebroadcast/update/air-date notes.
    for _ in 0..4 {
        let trimmed = text.trim();
        let mut changed = false;

        // Trailing `(...)` or `[...]`
        if let Some((open, close)) = match trimmed.as_bytes().last().copied() {
            Some(b')') => Some(('(', ')')),
            Some(b']') => Some(('[', ']')),
            _ => None,
        } && let Some(open_idx) = trimmed.rfind(open)
            && open_idx > 0
            && !trimmed[open_idx + 1..trimmed.len() - 1].contains([open, close])
        {
            let inner = trimmed[open_idx + 1..trimmed.len() - 1].trim();
            let base = trimmed[..open_idx].trim();
            if !base.is_empty() && !is_only_show_or_ep_prefix(base, show_tokens) {
                let hint = extract_bracket_air_date_hint(inner, entry_date);
                let (has_re, has_up, pure) =
                    segment_rebroadcast_and_update_flags(inner, show_tokens, true);
                if (pure && (has_re || has_up)) || hint.is_some() {
                    if has_re || hint.is_some() {
                        analysis.rebroadcast_cues.push(format!("title_tag:{inner}"));
                    }
                    if has_up {
                        analysis.update_cues.push(format!("title_update_tag:{inner}"));
                    }
                    if analysis.air_date_hint.is_none() {
                        analysis.air_date_hint = hint;
                    }
                    text = base.to_owned();
                    changed = true;
                }
            }
        }

        // Leading `(...)` or `[...]`
        let trimmed2 = text.trim();
        if let Some((open, close)) = match trimmed2.as_bytes().first().copied() {
            Some(b'(') => Some(('(', ')')),
            Some(b'[') => Some(('[', ']')),
            _ => None,
        } && let Some(close_idx) = trimmed2.find(close)
            && close_idx + 1 < trimmed2.len()
            && !trimmed2[1..close_idx].contains([open, close])
        {
            let inner = trimmed2[1..close_idx].trim();
            let rest = trimmed2[close_idx + 1..]
                .trim_start_matches(|c: char| c.is_whitespace() || matches!(c, ':' | '-' | '|'));
            if !rest.is_empty() {
                let hint = extract_bracket_air_date_hint(inner, entry_date);
                let (has_re, has_up, pure) =
                    segment_rebroadcast_and_update_flags(inner, show_tokens, true);
                if (pure && (has_re || has_up)) || hint.is_some() {
                    if has_re || hint.is_some() {
                        analysis.rebroadcast_cues.push(format!("title_tag:{inner}"));
                    }
                    if has_up {
                        analysis.update_cues.push(format!("title_update_tag:{inner}"));
                    }
                    if analysis.air_date_hint.is_none() {
                        analysis.air_date_hint = hint;
                    }
                    text = rest.to_owned();
                    changed = true;
                }
            }
        }

        if !changed {
            break;
        }
    }
    text
}

fn peel_colon_rebroadcast_prefix(
    segment: &str,
    show_tokens: &HashSet<String>,
    analysis: &mut TitleAffixAnalysis,
) -> String {
    let mut cur = segment.trim();
    for _ in 0..3 {
        let Some(colon_idx) = cur.find(':') else {
            break;
        };
        let prefix = cur[..colon_idx].trim();
        let rest = cur[colon_idx + 1..].trim();
        if prefix.is_empty() || rest.is_empty() {
            break;
        }
        // Guard against stripping `"Best of: 2025"` compilations where remainder is just a year.
        if parse_calendar_year(rest).is_some() {
            break;
        }
        let (has_re, has_up, pure) =
            segment_rebroadcast_and_update_flags(prefix, show_tokens, false);
        if pure && (has_re || has_up) {
            if has_re {
                analysis.rebroadcast_cues.push(format!("title_prefix:{prefix}"));
            }
            if has_up {
                analysis.update_cues.push(format!("title_update_prefix:{prefix}"));
            }
            cur = rest;
        } else {
            break;
        }
    }
    // Also peel trailing `: An Update` / `: Rebroadcast` / `: Revisited`, UNLESS the base before
    // `:` is purely an episode/show prefix (e.g. `"Episode 42: The Vault"` or `"#42: Flashback"`).
    if let Some(colon_idx) = cur.rfind(':') {
        let base = cur[..colon_idx].trim();
        let suffix = cur[colon_idx + 1..].trim();
        if !base.is_empty() && !suffix.is_empty() && !is_only_show_or_ep_prefix(base, show_tokens) {
            let (has_re, has_up, pure) =
                segment_rebroadcast_and_update_flags(suffix, show_tokens, false);
            if pure && (has_re || has_up) {
                if has_re {
                    analysis.rebroadcast_cues.push(format!("title_suffix:{suffix}"));
                }
                if has_up {
                    analysis.update_cues.push(format!("title_update_suffix:{suffix}"));
                }
                cur = base;
            }
        }
    }
    cur.to_owned()
}

fn normalize_leading_dot_episode_number(text: &str) -> String {
    let trimmed = text.trim_start();
    let digit_len = trimmed.bytes().take_while(u8::is_ascii_digit).count();
    if (1..=4).contains(&digit_len)
        && trimmed[digit_len..].starts_with('.')
        && trimmed[digit_len + 1..].chars().next().is_some_and(char::is_whitespace)
        && let Ok(num) = trimmed[..digit_len].parse::<u32>()
        && (1..=9_999).contains(&num)
        && !(1_900..=2_100).contains(&num)
    {
        return format!("{}:{}", &trimmed[..digit_len], &trimmed[digit_len + 1..]);
    }
    text.to_owned()
}

fn analyze_and_strip_title_affixes(
    folded: &str,
    show_tokens: &HashSet<String>,
    entry_date: Option<Date>,
) -> TitleAffixAnalysis {
    let mut analysis = TitleAffixAnalysis::default();
    let unbracketed = strip_bracketed_tags(folded, show_tokens, entry_date, &mut analysis);
    let segments = split_title_segments(&unbracketed);

    if segments.is_empty() {
        analysis.cleaned_title = normalize_leading_dot_episode_number(&unbracketed);
        return analysis;
    }

    let mut kept: Vec<String> = Vec::with_capacity(segments.len());
    for (idx, &seg) in segments.iter().enumerate() {
        let is_edge = idx == 0 || idx + 1 == segments.len();
        if is_edge && segments.len() > 1 {
            let trailing_after_ep_only = idx + 1 == segments.len()
                && segments[..idx].iter().all(|s| is_only_show_or_ep_prefix(s, show_tokens));
            if !trailing_after_ep_only {
                let (has_re, has_up, pure) =
                    segment_rebroadcast_and_update_flags(seg, show_tokens, false);
                if pure && (has_re || has_up) {
                    if has_re {
                        analysis.rebroadcast_cues.push(format!("title_segment:{seg}"));
                    }
                    if has_up {
                        analysis.update_cues.push(format!("title_update_segment:{seg}"));
                    }
                    continue;
                }
            }
        }
        // Peel inline colon prefixes/suffixes (including inside `412 | Classic: Topic` or
        // `Rebroadcast: Topic`).
        let peeled = peel_colon_rebroadcast_prefix(seg, show_tokens, &mut analysis);
        // Also peel a trailing `[Classic]` / `(Revisited)` that sat inside a segment before `| Show`.
        let peeled_inner = strip_bracketed_tags(&peeled, show_tokens, entry_date, &mut analysis);
        if !peeled_inner.trim().is_empty() {
            kept.push(peeled_inner);
        }
    }

    // Handle `#412: Rebroadcast: Topic`, `412. [Encore] Topic`, and multi-segment
    // `#412: Encore: Topic | Show Name` where a leading episode number precedes the affix.
    if let Some(first) = kept.first_mut() {
        *first = normalize_leading_dot_episode_number(first);
        if let Some(first_colon) = first.find(':') {
            let head = first[..first_colon].trim();
            let tail = first[first_colon + 1..].trim();
            let head_words = tokenize_alnum(head);
            let head_has_explicit_marker = head.contains('#')
                || head_words.iter().any(|w| matches!(w.as_str(), "ep" | "episode" | "no"));
            let head_has_ep_num = head_words.iter().any(|w| {
                w.bytes().all(|b| b.is_ascii_digit())
                    && w.parse::<u32>().is_ok_and(|num| {
                        (1..=9_999).contains(&num)
                            && (head_has_explicit_marker || !(1_900..=2_100).contains(&num))
                    })
            });
            let head_is_ep = !head_words.is_empty()
                && head_words.len() <= 3
                && head_has_ep_num
                && head_words.iter().all(|w| {
                    w.bytes().all(|b| b.is_ascii_digit())
                        || show_tokens.contains(w)
                        || matches!(w.as_str(), "ep" | "episode" | "no" | "podcast" | "show")
                });
            if head_is_ep && !tail.is_empty() {
                let stripped_tail =
                    strip_bracketed_tags(tail, show_tokens, entry_date, &mut analysis);
                let peeled_tail =
                    peel_colon_rebroadcast_prefix(&stripped_tail, show_tokens, &mut analysis);
                // Strip the leading episode prefix when we peeled an inline affix or when `head`
                // uses `#N:` (which would otherwise cause `parse_entry_title` to treat a short
                // topic segment before `| Show` as a bare episode affix). `pre_strip_parsed`
                // preserves `episode_number` before affix stripping.
                if !peeled_tail.is_empty() && (peeled_tail != tail || head.contains('#')) {
                    *first = peeled_tail;
                }
            }
        }
    }

    strip_trailing_bare_rebroadcast_suffix(&mut kept, show_tokens, &mut analysis);

    if kept.is_empty() {
        analysis.cleaned_title = normalize_leading_dot_episode_number(&unbracketed);
    } else {
        analysis.cleaned_title = kept.join(" | ");
    }
    analysis
}

/// Strips unambiguous bare trailing suffixes without parentheses/delimiters
/// (`"Kevin Barnett Re-Release"`, `"Bo Burnham #3 Re-Release"`, and
/// `"Kevin Barnett Re-Release | You Made It Weird"` where a trailing show-name segment follows).
fn strip_trailing_bare_rebroadcast_suffix(
    kept: &mut [String],
    show_tokens: &HashSet<String>,
    analysis: &mut TitleAffixAnalysis,
) {
    let trailing_suffix_idx = if kept.len() >= 2
        && kept.last().is_some_and(|seg| is_only_show_or_ep_prefix(seg, show_tokens))
    {
        Some(kept.len() - 2)
    } else if !kept.is_empty() {
        Some(kept.len() - 1)
    } else {
        None
    };
    let Some(target_idx) = trailing_suffix_idx else {
        return;
    };
    let trimmed = kept[target_idx].trim_end();
    for &suffix in TRAILING_BARE_REBROADCAST_SUFFIXES {
        if let Some(prefix) = trimmed.strip_suffix(suffix)
            && prefix.chars().last().is_some_and(char::is_whitespace)
        {
            let base = prefix.trim_end();
            let base_words = tokenize_alnum(base);
            let has_content_word = base_words.iter().any(|w| {
                let s = w.as_str();
                !is_content_stopword(s)
                    && !show_tokens.contains(s)
                    && !s.bytes().all(|b| b.is_ascii_digit())
                    && !matches!(
                        s,
                        "a" | "an"
                            | "the"
                            | "ep"
                            | "episode"
                            | "no"
                            | "part"
                            | "podcast"
                            | "pt"
                            | "season"
                            | "show"
                    )
            });
            if has_content_word && !is_only_show_or_ep_prefix(base, show_tokens) {
                analysis.rebroadcast_cues.push(format!("title_suffix:{suffix}"));
                let new_seg = base.to_owned();
                kept[target_idx] = new_seg;
                break;
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Show-Notes Analysis & Original Air-Date Extraction
// ---------------------------------------------------------------------------

fn timestamp_to_utc_date(secs: i64) -> Option<Date> {
    Timestamp::from_second(secs).ok().map(|ts| Offset::UTC.to_datetime(ts).date())
}

/// Normalizes runs of horizontal whitespace and single line-wraps to `' '` while preserving
/// paragraph breaks (`\n\n` -> `\n`) so phrase matching survives HTML tag stripping and wrapped
/// RSS descriptions without crossing paragraph boundaries.
fn normalize_prose_whitespace(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut pending_space = false;
    let mut newline_run = 0usize;
    for ch in raw.chars() {
        if ch == '\n' {
            newline_run += 1;
            pending_space = true;
        } else if ch.is_whitespace() {
            pending_space = true;
        } else {
            if !out.is_empty() {
                if newline_run >= 2 {
                    out.push('\n');
                } else if pending_space {
                    out.push(' ');
                }
            }
            out.push(ch);
            pending_space = false;
            newline_run = 0;
        }
    }
    out
}

fn is_word_boundary_match(text: &str, start: usize, end: usize) -> bool {
    let before_ok = text[..start].chars().next_back().is_none_or(|c| !c.is_alphanumeric());
    let after_ok = text[end..].chars().next().is_none_or(|c| !c.is_alphanumeric());
    before_ok && after_ok
}

/// Truncates `after` at the first sentence or paragraph boundary while preserving month
/// abbreviations (`Sept. 12, 2021`) and dotted numeric dates (`12.05.2021`).
fn slice_to_sentence_end(after: &str, max_chars: usize) -> &str {
    let mut end_byte = after.len();
    for (idx, (byte_pos, ch)) in after.char_indices().enumerate() {
        if idx >= max_chars {
            end_byte = byte_pos;
            break;
        }
        if matches!(ch, '\n' | '!' | '?' | ';') {
            end_byte = byte_pos;
            break;
        }
        if ch == '.' {
            let next_char = after[byte_pos + 1..].chars().next();
            let boundary_after = next_char.is_none_or(char::is_whitespace);
            if boundary_after {
                let prev_word =
                    after[..byte_pos].rsplit(|c: char| !c.is_alphanumeric()).next().unwrap_or("");
                if MONTH_DOT_ABBREVS.binary_search(&prev_word).is_err() {
                    end_byte = byte_pos;
                    break;
                }
            }
        }
    }
    &after[..end_byte]
}

fn sentence_containing_span(text: &str, start: usize, end: usize) -> &str {
    let mut seg_start = 0usize;
    for (byte_pos, ch) in text[..start].char_indices() {
        let is_period_boundary = ch == '.'
            && text[byte_pos + 1..start].chars().next().is_some_and(char::is_whitespace)
            && {
                let prev_word =
                    text[..byte_pos].rsplit(|c: char| !c.is_alphanumeric()).next().unwrap_or("");
                MONTH_DOT_ABBREVS.binary_search(&prev_word).is_err()
            };
        if matches!(ch, '\n' | '!' | '?' | ';') || is_period_boundary {
            seg_start = byte_pos + ch.len_utf8();
        }
    }
    let tail = slice_to_sentence_end(&text[end..], 160);
    &text[seg_start..end + tail.len()]
}

fn has_episode_context_word(sentence: &str) -> bool {
    tokenize_alnum(sentence)
        .iter()
        .any(|w| EPISODE_CONTEXT_WORDS.binary_search(&w.as_str()).is_ok())
}

/// Returns `true` when the clause immediately preceding `phrase_start` indicates either:
/// - An inline erratum/correction on an original episode (`"when we first published this episode,
///   we said..."`), OR
/// - A non-episode creative work (`"his classic book Case Closed, first published in 1993"`,
///   `"talk about that book, originally published in 2020"`) with no intervening episode noun.
fn is_non_rebroadcast_release_mention(
    norm: &str,
    phrase_start: usize,
    check_work_noun: bool,
) -> bool {
    let mut seg_start = 0usize;
    for (byte_pos, ch) in norm[..phrase_start].char_indices() {
        let is_period_boundary = ch == '.'
            && norm[byte_pos + 1..phrase_start].chars().next().is_some_and(char::is_whitespace)
            && {
                let prev_word =
                    norm[..byte_pos].rsplit(|c: char| !c.is_alphanumeric()).next().unwrap_or("");
                MONTH_DOT_ABBREVS.binary_search(&prev_word).is_err()
            };
        if matches!(ch, '\n' | '!' | '?' | ';') || is_period_boundary {
            seg_start = byte_pos + ch.len_utf8();
        }
    }
    let before_tokens = tokenize_alnum(&norm[seg_start..phrase_start]);
    let n = before_tokens.len();
    if n >= 2
        && before_tokens[n - 2] == "when"
        && matches!(before_tokens[n - 1].as_str(), "we" | "i")
    {
        return true;
    }
    if before_tokens.first().is_some_and(|w| matches!(w.as_str(), "correction" | "erratum"))
        && before_tokens.iter().any(|w| w == "when")
    {
        return true;
    }
    if check_work_noun {
        for tok in before_tokens.iter().rev().take(6) {
            if EPISODE_CONTEXT_WORDS.binary_search(&tok.as_str()).is_ok() {
                return false;
            }
            if NON_EPISODE_WORK_NOUNS.binary_search(&tok.as_str()).is_ok() {
                return true;
            }
        }
    }
    false
}

fn parse_first_date_in_window(
    window: &str,
    entry_year: Option<i16>,
) -> Option<OriginalAirDateHint> {
    // 1. Try explicit slash/dash numeric dates (`2022-05-12`, `05/12/2022`) on leading tokens.
    for raw_tok in window.split_whitespace().take(8) {
        let cleaned = raw_tok.trim_matches(|c: char| {
            matches!(c, ',' | '.' | ';' | ':' | '(' | ')' | '[' | ']' | '"' | '\'')
        });
        if let Some(td) = parse_date_affix_segment(cleaned) {
            return Some(match td {
                TitleDate::Exact(d) => {
                    OriginalAirDateHint::Exact { year: d.year(), month: d.month(), day: d.day() }
                }
                TitleDate::Ambiguous { mdy, dmy } => OriginalAirDateHint::Ambiguous {
                    year: mdy.year(),
                    mdy_month: mdy.month(),
                    mdy_day: mdy.day(),
                    dmy_month: dmy.month(),
                    dmy_day: dmy.day(),
                },
                TitleDate::YearMonth { year, month } => {
                    OriginalAirDateHint::YearMonth { year, month }
                }
            });
        }
    }

    let tokens = tokenize_alnum(window);
    let limit = tokens.len().min(8);
    // 2. Month + Day + Year (`may 12 2022`) or Day + Month + Year (`12 may 2022`)
    for i in 0..limit.saturating_sub(2) {
        if let (Some(month), Some(day), Some(year)) = (
            parse_calendar_month(&tokens[i]),
            parse_calendar_day(&tokens[i + 1]),
            parse_calendar_year(&tokens[i + 2]),
        ) && make_civil_date(year, month, day).is_some()
        {
            return Some(OriginalAirDateHint::Exact { year, month, day });
        }
        if let (Some(day), Some(month), Some(year)) = (
            parse_calendar_day(&tokens[i]),
            parse_calendar_month(&tokens[i + 1]),
            parse_calendar_year(&tokens[i + 2]),
        ) && make_civil_date(year, month, day).is_some()
        {
            return Some(OriginalAirDateHint::Exact { year, month, day });
        }
    }
    // 3. Month + [of] + Year (`may 2022`, `may of 2022`)
    for i in 0..limit.saturating_sub(1) {
        if let Some(month) = parse_calendar_month(&tokens[i]) {
            if let Some(year) = parse_calendar_year(&tokens[i + 1]) {
                return Some(OriginalAirDateHint::YearMonth { year, month });
            }
            if i + 2 < limit
                && tokens[i + 1] == "of"
                && let Some(year) = parse_calendar_year(&tokens[i + 2])
            {
                return Some(OriginalAirDateHint::YearMonth { year, month });
            }
        }
    }
    // 4. Bare year strictly earlier than the entry's publish year (`in 2021`, `from 2019`).
    for tok in tokens.iter().take(limit) {
        if let Some(year) = parse_calendar_year(tok)
            && entry_year.is_none_or(|ey| year < ey)
        {
            return Some(OriginalAirDateHint::Year { year });
        }
    }
    None
}

/// Scans `folded_text` on normalized word boundaries across all occurrences of `phrases`,
/// returning `(hint, matched_originally_recorded)`.
fn extract_air_date_matching_phrases(
    folded_text: &str,
    phrases: &[&str],
    entry_year: Option<i16>,
    require_episode_context: bool,
) -> Option<(OriginalAirDateHint, bool)> {
    let norm = normalize_prose_whitespace(folded_text);
    for &phrase in phrases {
        let mut cursor = 0usize;
        while cursor < norm.len() {
            let Some(rel) = norm[cursor..].find(phrase) else {
                break;
            };
            let start = cursor + rel;
            let end = start + phrase.len();
            cursor = end;
            if !is_word_boundary_match(&norm, start, end) {
                continue;
            }
            if require_episode_context {
                let sentence = sentence_containing_span(&norm, start, end);
                if !has_episode_context_word(sentence)
                    || is_non_rebroadcast_release_mention(&norm, start, true)
                {
                    continue;
                }
            } else if is_non_rebroadcast_release_mention(&norm, start, false) {
                continue;
            }
            let window = slice_to_sentence_end(&norm[end..], 80);
            if let Some(hint) = parse_first_date_in_window(window, entry_year) {
                return Some((hint, phrase == "originally recorded"));
            }
        }
    }
    None
}

fn is_hint_strictly_older_than_entry(hint: OriginalAirDateHint, entry_date: Option<Date>) -> bool {
    let Some(ed) = entry_date else {
        return true;
    };
    match hint {
        OriginalAirDateHint::Exact { year, month, day } => make_civil_date(year, month, day)
            .is_some_and(|hd| hd.until(ed).is_ok_and(|span| span.get_days() >= 30)),
        OriginalAirDateHint::Ambiguous { year, mdy_month, mdy_day, dmy_month, dmy_day } => {
            let deltas = [
                make_civil_date(year, mdy_month, mdy_day)
                    .and_then(|hd| hd.until(ed).ok())
                    .map(|span| span.get_days()),
                make_civil_date(year, dmy_month, dmy_day)
                    .and_then(|hd| hd.until(ed).ok())
                    .map(|span| span.get_days()),
            ];
            let any_old_enough = deltas.into_iter().flatten().any(|d| d >= 30);
            let any_recent = deltas.into_iter().flatten().any(|d| (0..30).contains(&d));
            any_old_enough && !any_recent
        }
        OriginalAirDateHint::YearMonth { year, month } => {
            Date::new(year, month, 1).is_ok_and(|first| {
                first.last_of_month().until(ed).is_ok_and(|span| span.get_days() >= 30)
            })
        }
        OriginalAirDateHint::Year { year } => Date::new(year, 12, 31)
            .is_ok_and(|dec31| dec31.until(ed).is_ok_and(|span| span.get_days() >= 30)),
    }
}

#[derive(Debug, Default)]
struct ShowNotesAnalysis {
    rebroadcast_cues: Vec<String>,
    update_cues: Vec<String>,
    soft_update_cues: Vec<String>,
    air_date_hint: Option<OriginalAirDateHint>,
}

/// Returns `true` when every word-boundary occurrence of `phrase` (`"first broadcast"` /
/// `"originally broadcast"`) in `norm_600` is immediately followed by `" on "` + non-date network
/// attribution (e.g., BBC World Service `"This programme was first broadcast on the BBC World
/// Service."`), indicating an original broadcast-channel credit rather than a podcast rerun.
fn is_broadcast_network_credit_only(norm_600: &str, phrase: &str, entry_year: Option<i16>) -> bool {
    let mut cursor = 0usize;
    let mut saw_any = false;
    while cursor < norm_600.len() {
        let Some(rel) = norm_600[cursor..].find(phrase) else {
            break;
        };
        let start = cursor + rel;
        let end = start + phrase.len();
        cursor = end;
        if !is_word_boundary_match(norm_600, start, end) {
            continue;
        }
        saw_any = true;
        let window = slice_to_sentence_end(&norm_600[end..], 60);
        let is_channel_credit =
            window.starts_with(" on ") && parse_first_date_in_window(window, entry_year).is_none();
        if !is_channel_credit {
            return false;
        }
    }
    saw_any
}

fn has_context_release_phrase(norm_600: &str) -> Option<&'static str> {
    for &phrase in SHOW_NOTES_CONTEXT_RELEASE_PHRASES {
        let mut cursor = 0usize;
        while cursor < norm_600.len() {
            let Some(rel) = norm_600[cursor..].find(phrase) else {
                break;
            };
            let start = cursor + rel;
            let end = start + phrase.len();
            cursor = end;
            if is_word_boundary_match(norm_600, start, end)
                && has_episode_context_word(sentence_containing_span(norm_600, start, end))
                && !is_non_rebroadcast_release_mention(norm_600, start, true)
            {
                return Some(phrase);
            }
        }
    }
    None
}

fn is_only_erratum_occurrence(norm_600: &str, phrase: &str) -> bool {
    let mut cursor = 0usize;
    let mut saw_any = false;
    while cursor < norm_600.len() {
        let Some(rel) = norm_600[cursor..].find(phrase) else {
            break;
        };
        let start = cursor + rel;
        let end = start + phrase.len();
        cursor = end;
        if !is_word_boundary_match(norm_600, start, end) {
            continue;
        }
        saw_any = true;
        if !is_non_rebroadcast_release_mention(norm_600, start, false) {
            return false;
        }
    }
    saw_any
}

fn analyze_single_notes_opening(folded_notes: &str, entry_date: Option<Date>) -> ShowNotesAnalysis {
    let mut out = ShowNotesAnalysis::default();
    if folded_notes.trim().is_empty() {
        return out;
    }
    let opening_600: String = folded_notes.chars().take(600).collect();
    let opening_800: String = folded_notes.chars().take(800).collect();
    let norm_600 = normalize_prose_whitespace(&opening_600);
    let entry_year = entry_date.map(Date::year);

    let extracted = extract_air_date_matching_phrases(
        &opening_600,
        SHOW_NOTES_EXPLICIT_AIR_DATE_PHRASES,
        entry_year,
        false,
    )
    .or_else(|| {
        extract_air_date_matching_phrases(
            &opening_600,
            SHOW_NOTES_CONTEXT_RELEASE_PHRASES,
            entry_year,
            true,
        )
    });
    if let Some((hint, is_recorded)) = extracted
        && (!is_recorded || entry_date.is_some())
        && is_hint_strictly_older_than_entry(hint, entry_date)
    {
        out.air_date_hint = Some(hint);
    }

    let words_600 = tokenize_alnum(&opening_600);
    for phrase in SHOW_NOTES_REBROADCAST_PHRASES {
        if contains_phrase_tokens(&words_600, phrase) {
            if matches!(*phrase, "first broadcast" | "originally broadcast")
                && out.air_date_hint.is_none()
                && is_broadcast_network_credit_only(&norm_600, phrase, entry_year)
            {
                continue;
            }
            if matches!(
                *phrase,
                "first aired"
                    | "originally aired"
                    | "first broadcast"
                    | "originally broadcast"
                    | "originally ran"
            ) && is_only_erratum_occurrence(&norm_600, phrase)
            {
                continue;
            }
            out.rebroadcast_cues.push(format!("notes:{phrase}"));
            if out.rebroadcast_cues.len() >= 3 {
                break;
            }
        }
    }
    if out.rebroadcast_cues.len() < 3
        && let Some(phrase) = has_context_release_phrase(&norm_600)
    {
        out.rebroadcast_cues.push(format!("notes:{phrase}"));
    }
    // Handle `originally recorded` ONLY when paired with a date strictly >= 30 days older.
    if out.rebroadcast_cues.is_empty()
        && contains_phrase_tokens(&words_600, "originally recorded")
        && entry_date.is_some()
        && out.air_date_hint.is_some()
    {
        out.rebroadcast_cues.push("notes:originally recorded".to_owned());
    }
    // `in case you missed it` only in the very opening (~240 chars) so footer promos don't trip it.
    let opening_240: String = folded_notes.chars().take(240).collect();
    let words_240 = tokenize_alnum(&opening_240);
    if contains_phrase_tokens(&words_240, "in case you missed") {
        out.rebroadcast_cues.push("notes:in case you missed".to_owned());
    }

    let words_800 = tokenize_alnum(&opening_800);
    for phrase in SHOW_NOTES_STRONG_UPDATE_PHRASES {
        if contains_phrase_tokens(&words_800, phrase) {
            out.update_cues.push(format!("notes_update:{phrase}"));
            if out.update_cues.len() >= 3 {
                break;
            }
        }
    }
    for phrase in SHOW_NOTES_SOFT_UPDATE_PHRASES {
        if contains_phrase_tokens(&words_800, phrase) {
            out.soft_update_cues.push(format!("notes_update:{phrase}"));
            if out.soft_update_cues.len() >= 3 {
                break;
            }
        }
    }

    out
}

const fn merge_air_date_hints(
    primary: Option<OriginalAirDateHint>,
    secondary: Option<OriginalAirDateHint>,
) -> Option<OriginalAirDateHint> {
    match (primary, secondary) {
        (Some(a), Some(b)) if b.is_exact_like() && !a.is_exact_like() => Some(b),
        (Some(a), _) => Some(a),
        (None, b) => b,
    }
}

fn merge_show_notes_analyses(
    primary: ShowNotesAnalysis,
    secondary: ShowNotesAnalysis,
) -> ShowNotesAnalysis {
    let mut rebroadcast_cues = primary.rebroadcast_cues;
    for cue in secondary.rebroadcast_cues {
        if !rebroadcast_cues.contains(&cue) {
            rebroadcast_cues.push(cue);
        }
    }
    let mut update_cues = primary.update_cues;
    for cue in secondary.update_cues {
        if !update_cues.contains(&cue) {
            update_cues.push(cue);
        }
    }
    let mut soft_update_cues = primary.soft_update_cues;
    for cue in secondary.soft_update_cues {
        if !soft_update_cues.contains(&cue) {
            soft_update_cues.push(cue);
        }
    }
    let air_date_hint = merge_air_date_hints(primary.air_date_hint, secondary.air_date_hint);
    ShowNotesAnalysis { rebroadcast_cues, update_cues, soft_update_cues, air_date_hint }
}

// ---------------------------------------------------------------------------
// Boilerplate-Stripped Shingles & Chapters
// ---------------------------------------------------------------------------

fn fnv1a_shingle_hash(window: &[String]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for word in window {
        for &b in word.as_bytes() {
            hash ^= u64::from(b);
            hash = hash.wrapping_mul(0x0100_0000_01b3);
        }
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    hash
}

fn fnv1a_word_hash(word: &str) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in word.as_bytes() {
        hash ^= u64::from(b);
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    hash
}

fn build_entry_shingles_and_words(folded_notes: &str) -> (Vec<u64>, Vec<u64>) {
    let tokens: Vec<String> =
        tokenize_alnum(folded_notes).into_iter().take(MAX_SHINGLE_TOKENS).collect();
    let mut word_set: HashSet<u64> = HashSet::with_capacity(tokens.len() / 2);
    for tok in &tokens {
        if (tok.chars().count() >= 4 || has_non_latin_script(tok))
            && !is_content_stopword(tok)
            && !tok.bytes().all(|b| b.is_ascii_digit())
        {
            word_set.insert(fnv1a_word_hash(tok));
        }
    }
    let mut words: Vec<u64> = word_set.into_iter().collect();
    words.sort_unstable();

    if tokens.len() < SHINGLE_WINDOW {
        return (Vec::new(), words);
    }
    let mut set: HashSet<u64> = HashSet::with_capacity(tokens.len());
    for win in tokens.windows(SHINGLE_WINDOW) {
        set.insert(fnv1a_shingle_hash(win));
    }
    let mut shingles: Vec<u64> = set.into_iter().collect();
    shingles.sort_unstable();
    (shingles, words)
}

fn normalize_chapter_key(raw: &str) -> Option<String> {
    let folded = fold_and_clean_text(raw);
    let words = tokenize_alnum(&folded);
    if words.is_empty() {
        return None;
    }
    let joined = words.join(" ");
    if GENERIC_CHAPTER_TITLES.binary_search(&joined.as_str()).is_ok() {
        return None;
    }
    // Strip trailing pure-digit ordinals (`"AD BREAK 1"`, `"Marker 01"`, `"Chapter 3"`) so
    // numbered DAW/ad-break chapter markers never form bogus fingerprints.
    let trimmed_len = words
        .iter()
        .rposition(|w| !w.bytes().all(|b| b.is_ascii_digit()))
        .map_or(0, |last| last + 1);
    if trimmed_len == 0 {
        return None;
    }
    let stem = words[..trimmed_len].join(" ");
    if GENERIC_CHAPTER_TITLES.binary_search(&stem.as_str()).is_ok() {
        return None;
    }
    let key: String = words.into_iter().filter(|w| !is_content_stopword(w)).collect();
    (key.chars().count() >= 4).then_some(key)
}

fn sorted_u64_intersection_count(a: &[u64], b: &[u64]) -> usize {
    let (mut i, mut j, mut count) = (0, 0, 0);
    while i < a.len() && j < b.len() {
        match a[i].cmp(&b[j]) {
            std::cmp::Ordering::Equal => {
                count += 1;
                i += 1;
                j += 1;
            }
            std::cmp::Ordering::Less => i += 1,
            std::cmp::Ordering::Greater => j += 1,
        }
    }
    count
}

fn is_root_homepage_key(url_key: &str) -> bool {
    Url::parse(url_key)
        .is_ok_and(|u| u.path().trim_end_matches('/').is_empty() && u.query().is_none())
}

fn is_generic_transcript_url(url_key: &str) -> bool {
    let Ok(parsed) = Url::parse(url_key) else {
        return true;
    };
    let path = parsed.path().trim_matches('/').to_ascii_lowercase();
    if path.is_empty() {
        return true;
    }
    matches!(
        path.as_str(),
        "transcript" | "transcripts" | "episodes" | "podcast" | "archive" | "archives"
    )
}

/// Directional duration mismatch veto for rebroadcast pairs:
/// - Always vetoes short clip/trailer mismatches (`shorter < 600s` and `ratio < 0.55`) in either
///   direction.
/// - Vetoes large shortening (`newer < older`, `older - newer > 1200s`, `ratio < 0.55`, e.g. a
///   condensed highlight reel of a much longer original).
/// - Permits heavily expanded/updated rebroadcasts (`newer > older` where `older >= 600s`, e.g. a
///   20-30 min original rereleased with a 25-min new follow-up interview).
fn is_rebroadcast_duration_mismatch(older_dur: Option<i64>, newer_dur: Option<i64>) -> bool {
    let (Some(o), Some(n)) = (older_dur.filter(|&d| d > 0), newer_dur.filter(|&d| d > 0)) else {
        return false;
    };
    let shorter = o.min(n);
    let longer = o.max(n);
    #[allow(clippy::cast_precision_loss)]
    let ratio = (shorter as f64) / (longer as f64);
    if ratio >= 0.55 {
        return false;
    }
    if shorter < 600 {
        return true;
    }
    n < o && o.saturating_sub(n) > 1_200
}

fn novel_cues_for_pair(newer_cues: &[String], older_cues: &[String]) -> Vec<String> {
    newer_cues
        .iter()
        .filter(|c| !c.starts_with("notes") || !older_cues.contains(c))
        .cloned()
        .collect()
}

/// Drops `#` immediately preceding non-numeric hashtags (`#Mengohistoria`, `#Segurola`) while
/// preserving numeric episode markers (`#412`, `# 42`) so `parse_entry_title` never mistakes
/// social hashtags for bare episode-affix segments.
fn strip_non_numeric_hash_prefixes(text: &str) -> String {
    if !text.contains('#') {
        return text.to_owned();
    }
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars().peekable();
    while let Some(ch) = chars.next() {
        if ch == '#' && chars.peek().is_some_and(|next| next.is_alphabetic()) {
            continue;
        }
        out.push(ch);
    }
    out
}

/// Prefers an explicit `episode <N>` / `ep <N>` / `ep<N>` marker over earlier secondary ordinals
/// such as `Session 3: Episode 08`.
fn extract_explicit_episode_word_number(folded: &str) -> Option<u32> {
    let tokens = tokenize_alnum(folded);
    for (idx, tok) in tokens.iter().enumerate() {
        if let Some(rest) = tok.strip_prefix("ep")
            && !rest.is_empty()
            && rest.bytes().all(|b| b.is_ascii_digit())
            && let Ok(n) = rest.parse::<u32>()
            && (1..=9_999).contains(&n)
            && !(1_900..=2_100).contains(&n)
        {
            return Some(n);
        }
        if matches!(tok.as_str(), "ep" | "episode")
            && let Some(next) = tokens.get(idx + 1)
            && next.bytes().all(|b| b.is_ascii_digit())
            && let Ok(n) = next.parse::<u32>()
            && (1..=9_999).contains(&n)
            && !(1_900..=2_100).contains(&n)
        {
            return Some(n);
        }
    }
    None
}

fn parse_small_roman_numeral(tok: &str) -> Option<u32> {
    match tok {
        "i" => Some(1),
        "ii" => Some(2),
        "iii" => Some(3),
        "iv" => Some(4),
        "v" => Some(5),
        "vi" => Some(6),
        "vii" => Some(7),
        "viii" => Some(8),
        "ix" => Some(9),
        "x" => Some(10),
        _ => None,
    }
}

/// Extracts extended multi-part ranges (`Parts 1-3` vs `Parts 4-6`), foreign part/chapter numbers
/// (`CAPITULO 1` vs `CAPITULO 2`, `Parte 1`, `Partie 2`, `Teil 2`), or trailing Roman numerals
/// (`Update II` vs `Update III`) that `simulcast_match::parse_entry_title` does not track.
fn extract_extended_part_marker(folded: &str) -> Option<(u32, u32)> {
    let tokens = tokenize_alnum(folded);
    for idx in 0..tokens.len() {
        let tok = tokens[idx].as_str();
        // Plural part ranges: `parts 1-3`, `parts 1 to 3`, `pts 4-6`.
        if matches!(tok, "parts" | "pts")
            && let Some(a) = tokens
                .get(idx + 1)
                .and_then(|t| t.parse::<u32>().ok())
                .filter(|&v| (1..=30).contains(&v))
        {
            let b_idx = if tokens.get(idx + 2).is_some_and(|t| matches!(t.as_str(), "to" | "and")) {
                idx + 3
            } else {
                idx + 2
            };
            if let Some(b) =
                tokens.get(b_idx).and_then(|t| t.parse::<u32>().ok()).filter(|&v| v > a && v <= 30)
            {
                return Some((a, b));
            }
        }
        // Foreign part/chapter markers: `capitulo 1`, `parte 2`, `partie 1`, `teil 2`.
        if matches!(tok, "capitulo" | "parte" | "partie" | "teil")
            && let Some(next) = tokens.get(idx + 1)
            && let Some(n) = next
                .parse::<u32>()
                .ok()
                .filter(|&v| (1..=50).contains(&v))
                .or_else(|| parse_small_roman_numeral(next))
        {
            return Some((n, n));
        }
        // Non-leading numbered installment suffix (`Pariah No. 1` vs `Pariah No. 2`). Excludes
        // leading episode prefixes (`No. 15 - Topic`, `Episode No. 15 - Topic`) so renumbered
        // reruns are handled by `episode_number`, and excludes bare `"i"` so `"No, I ..."` never
        // fabricates part 1.
        if tok == "no"
            && idx > 0
            && !matches!(tokens[idx - 1].as_str(), "ep" | "episode" | "podcast" | "show")
            && let Some(next) = tokens.get(idx + 1)
            && let Some(n) = next
                .parse::<u32>()
                .ok()
                .filter(|&v| (1..=50).contains(&v))
                .or_else(|| parse_small_roman_numeral(next).filter(|&v| v >= 2))
        {
            return Some((n, n));
        }
    }
    // Trailing standalone Roman numeral (`Update II` vs `Update III`); exclude bare `"i"` unless
    // preceded by an installment word so titles ending in pronoun `"I"` never false-fire.
    if let Some(last) = tokens.last()
        && let Some(num) = parse_small_roman_numeral(last)
        && (num >= 2
            || tokens.len() >= 2
                && matches!(
                    tokens[tokens.len() - 2].as_str(),
                    "act" | "book" | "chapter" | "part" | "phase" | "pt" | "update" | "vol"
                ))
    {
        return Some((num, num));
    }
    None
}

/// Extracts a yearless calendar day stamp from a title (`October 16` vs `October 9th`, or
/// numeric `31-05` / `22/12`) so distinct weekly/daily updates with identical base titles are
/// recognized as date-conflicting entries.
fn extract_yearless_title_month_day(folded: &str) -> Option<(i8, i8)> {
    // 1. Standalone numeric `A-B` or `A/B` (excluding `YYYY-MM-DD`, `M/D/YY`, and `parts 1-3`).
    let mut prev_tok = "";
    for raw in folded.split_whitespace() {
        let cleaned = raw.trim_matches(|c: char| !c.is_ascii_alphanumeric());
        let sep = if cleaned.contains('-') {
            Some('-')
        } else if cleaned.contains('/') {
            Some('/')
        } else {
            None
        };
        if let Some(s) = sep
            && !matches!(prev_tok, "part" | "parts" | "pt" | "pts" | "ep" | "episode" | "episodes")
        {
            let parts: Vec<&str> = cleaned.split(s).collect();
            if parts.len() == 2
                && (1..=2).contains(&parts[0].len())
                && (1..=2).contains(&parts[1].len())
                && let (Ok(a), Ok(b)) = (parts[0].parse::<i8>(), parts[1].parse::<i8>())
                && a >= 1
                && b >= 1
                && ((a <= 12 && b <= 31) || (b <= 12 && a <= 31))
            {
                return Some((a, b));
            }
        }
        prev_tok = cleaned;
    }

    // 2. Named month + day without an adjacent 4-digit year (`October 16`, `October 9th`).
    let tokens = tokenize_alnum(folded);
    for i in 0..tokens.len().saturating_sub(1) {
        if let (Some(month), Some(day)) =
            (parse_calendar_month(&tokens[i]), parse_calendar_day(&tokens[i + 1]))
            && tokens.get(i + 2).is_none_or(|t| parse_calendar_year(t).is_none())
        {
            return Some((month, day));
        }
    }
    None
}

// ---------------------------------------------------------------------------
// Prepared Entry & Pair Scoring
// ---------------------------------------------------------------------------

struct PreparedRebroadcastEntry<'a> {
    raw: &'a RebroadcastEntryCandidate,
    effective_ts: i64,
    /// Strictly derived from `published_at_secs` (never `created_at_secs`) so undated archive
    /// imports do not falsely match or reject calendar air-date hints.
    published_date: Option<Date>,
    has_preview_marker: bool,
    parsed_title: ParsedEntryTitle,
    extended_part: Option<(u32, u32)>,
    yearless_month_day: Option<(i8, i8)>,
    content_key: String,
    distinctive_title_tokens: Vec<String>,
    rebroadcast_cues: Vec<String>,
    update_cues: Vec<String>,
    soft_update_cues: Vec<String>,
    air_date_hint: Option<OriginalAirDateHint>,
    audio_key: Option<String>,
    permalink_key: Option<String>,
    transcript_key: Option<String>,
    outbound_url_keys: HashSet<String>,
    shingles: Vec<u64>,
    notes_word_hashes: Vec<u64>,
    chapter_keys: Vec<String>,
}

struct PairEvaluation<'a> {
    older: &'a PreparedRebroadcastEntry<'a>,
    newer: &'a PreparedRebroadcastEntry<'a>,
    feed_size: usize,
    core_title_freq: usize,
    ep_num_is_unique_in_feed: bool,
    exact_day_cand_count: usize,
    allow_explicit_link: bool,
    min_confidence: f64,
}

/// Checks whether two distinctive title token sets share a substantive topic word or
/// morphological stem (requiring `>= 5` chars on standalone 1-word matches, or `>= 3` chars when
/// corroborated by shared non-boilerplate show-notes words, so generic 3-letter question words like
/// `"why"` / `"how"` never trigger single-token air-date matches).
fn has_substantive_title_stem(a: &[String], b: &[String], has_notes_corroboration: bool) -> bool {
    let min_single_len = if has_notes_corroboration { 3 } else { 5 };
    for ta in a {
        if ta.bytes().all(|byte| byte.is_ascii_digit()) {
            continue;
        }
        let ca = ta.chars().count();
        for tb in b {
            if tb.bytes().all(|byte| byte.is_ascii_digit()) {
                continue;
            }
            if ta == tb && ca >= min_single_len {
                return true;
            }
            let cb = tb.chars().count();
            let (short, long) =
                if ca <= cb { (ta.as_str(), tb.as_str()) } else { (tb.as_str(), ta.as_str()) };
            let short_len = ca.min(cb);
            let long_len = ca.max(cb);
            if short_len >= min_single_len
                && long_len <= short_len + 4
                && long.starts_with(short)
                && (short_len >= 4 || long[short.len()..].starts_with('s'))
            {
                return true;
            }
            // Shared stem with differing inflectional suffix (`organizing` vs `organized`).
            if short_len >= 6 {
                let common = ta.chars().zip(tb.chars()).take_while(|(x, y)| x == y).count();
                if common >= 6 {
                    return true;
                }
            }
        }
    }
    false
}

struct RawScoredPair {
    older_idx: usize,
    newer_idx: usize,
    tier: RebroadcastTier,
    confidence: f64,
    reasons: Vec<String>,
    has_updates: bool,
    update_reasons: Vec<String>,
    days_apart: i64,
    duration_delta_secs: Option<i64>,
}

#[allow(clippy::too_many_lines)]
fn evaluate_rebroadcast_pair(ctx: &PairEvaluation<'_>) -> Option<RawScoredPair> {
    let older = ctx.older;
    let newer = ctx.newer;

    if older.raw.id == newer.raw.id || newer.effective_ts <= older.effective_ts {
        return None;
    }

    if older.has_preview_marker != newer.has_preview_marker {
        return None;
    }
    if is_rebroadcast_duration_mismatch(older.raw.duration_secs, newer.raw.duration_secs) {
        return None;
    }

    if has_conflicting_part_number(older.parsed_title.part_number, newer.parsed_title.part_number)
        || matches!((older.extended_part, newer.extended_part), (Some(a), Some(b)) if a != b)
        || has_conflicting_season_episode(
            older.parsed_title.season_episode,
            newer.parsed_title.season_episode,
        )
        || has_conflicting_season_number(
            older.parsed_title.season_number,
            newer.parsed_title.season_number,
        )
        || has_conflicting_podcast_label(
            older.parsed_title.podcast_label.as_deref(),
            newer.parsed_title.podcast_label.as_deref(),
        )
    {
        return None;
    }

    let gap_secs = newer.effective_ts.saturating_sub(older.effective_ts);
    let days_apart = gap_secs / 86_400;

    let overlap = compute_content_token_overlap(
        &older.parsed_title.content_tokens,
        &newer.parsed_title.content_tokens,
    );
    let distinctive_overlap = compute_content_token_overlap(
        &older.distinctive_title_tokens,
        &newer.distinctive_title_tokens,
    );
    let novel_rebroadcast_cues =
        novel_cues_for_pair(&newer.rebroadcast_cues, &older.rebroadcast_cues);
    let novel_strong_update_cues = novel_cues_for_pair(&newer.update_cues, &older.update_cues);
    let novel_soft_update_cues =
        novel_cues_for_pair(&newer.soft_update_cues, &older.soft_update_cues);
    let has_rebroadcast_cue = !novel_rebroadcast_cues.is_empty();
    let has_update_cue = !novel_strong_update_cues.is_empty();
    let has_any_cue = has_rebroadcast_cue || has_update_cue;

    let air_date_matches_older = matches!(
        (newer.air_date_hint, older.published_date),
        (Some(hint), Some(older_date)) if hint.matches_date(older_date)
    );
    let exact_air_date_matches_older = matches!(
        (newer.air_date_hint, older.published_date),
        (Some(hint), Some(older_date)) if hint.is_exact_like() && hint.matches_date(older_date)
    );
    let same_calendar_day_matches_older = matches!(
        (newer.air_date_hint, older.published_date),
        (Some(hint), Some(older_date)) if hint.matches_same_calendar_day(older_date)
    );

    // Description shingle containment (feed/seasonal boilerplate removed; unique df=1 shingles
    // retained in the denominator so short promos cannot inflate containment to 100%).
    let shared_shingles = sorted_u64_intersection_count(&older.shingles, &newer.shingles);
    let min_shingles = older.shingles.len().min(newer.shingles.len());
    #[allow(clippy::cast_precision_loss)]
    let shingle_containment = if min_shingles >= MIN_SHARED_SHINGLES {
        (shared_shingles as f64) / (min_shingles as f64)
    } else {
        0.0
    };
    #[allow(clippy::cast_precision_loss)]
    let short_shingle_containment =
        if min_shingles >= 3 { (shared_shingles as f64) / (min_shingles as f64) } else { 0.0 };

    // Non-boilerplate description content-word containment (distinguishes genuine unmarked reruns
    // with edited blurbs from returning guests / annual specials sharing only a title).
    let shared_notes_words =
        sorted_u64_intersection_count(&older.notes_word_hashes, &newer.notes_word_hashes);
    let min_notes_words = older.notes_word_hashes.len().min(newer.notes_word_hashes.len());
    #[allow(clippy::cast_precision_loss)]
    let notes_word_containment = if min_notes_words >= 8 {
        (shared_notes_words as f64) / (min_notes_words as f64)
    } else {
        0.0
    };

    // Gate single-token exact title matches on non-stopword character length (excluding stopwords
    // so `"Into the History"` vs `"About History"` cannot masquerade as a 14-char title), unless
    // corroborated by an explicit rebroadcast cue plus an air-date match or show-notes proof
    // (`Criminal`'s `"Cecilia"` / `"The Manual"`, `You Are Not So Smart`'s `"Narcissism"`).
    let content_chars: usize =
        older.parsed_title.content_tokens.iter().map(|t| t.chars().count()).sum();
    let non_latin_min = older.parsed_title.content_tokens.iter().any(|t| has_non_latin_script(t))
        && content_chars >= 6;
    let short_title_corroborated = has_rebroadcast_cue
        && content_chars >= 3
        && (air_date_matches_older
            || (short_shingle_containment >= 0.25 && shared_shingles >= 3)
            || (notes_word_containment >= 0.30 && shared_notes_words >= 5));
    let exact_core = !older.parsed_title.core_alnum.is_empty()
        && older.parsed_title.core_alnum == newer.parsed_title.core_alnum
        && (overlap.shared >= 2
            || content_chars >= 12
            || non_latin_min
            || short_title_corroborated);
    let exact_content = !older.parsed_title.content_tokens.is_empty()
        && older.parsed_title.content_tokens == newer.parsed_title.content_tokens
        && (older.parsed_title.content_tokens.len() >= 2
            || content_chars >= 12
            || non_latin_min
            || short_title_corroborated);
    let exact_title = exact_core || exact_content;

    let ep_match_raw = older.parsed_title.episode_number.is_some()
        && older.parsed_title.episode_number == newer.parsed_title.episode_number;
    // Only treat matching episode numbers as a positive anchor when that episode number is unique
    // in the feed (not a per-guest visit count like `#2`/`#3` appearing on dozens of episodes).
    let ep_match = ep_match_raw && ctx.ep_num_is_unique_in_feed;
    let ep_conflict = matches!(
        (older.parsed_title.episode_number, newer.parsed_title.episode_number),
        (Some(a), Some(b)) if a != b
    );
    let title_date_conflict = has_conflicting_title_date(
        older.parsed_title.title_date,
        newer.parsed_title.title_date,
        ep_match,
    );
    let yearless_date_conflict = matches!(
        (older.yearless_month_day, newer.yearless_month_day),
        (Some(a), Some(b)) if a != b
    );

    // Chapter-title overlap (non-boilerplate chapters, retaining df=1 chapters in denominator).
    let chapter_overlap = if older.chapter_keys.len() >= 3 && newer.chapter_keys.len() >= 3 {
        compute_content_token_overlap(&older.chapter_keys, &newer.chapter_keys)
    } else {
        crate::simulcast_match::TokenOverlap { shared: 0, jaccard: 0.0, min_overlap: 0.0 }
    };

    // Tier 1 deterministic identity checks (CBR enclosure file sizes are intentionally excluded).
    let same_audio_url = older.audio_key.is_some() && older.audio_key == newer.audio_key;
    let same_permalink =
        older.permalink_key.is_some() && older.permalink_key == newer.permalink_key;
    let same_transcript =
        older.transcript_key.is_some() && older.transcript_key == newer.transcript_key;
    let explicit_link_to_older = ctx.allow_explicit_link
        && older.permalink_key.as_deref().is_some_and(|k| newer.outbound_url_keys.contains(k));

    let duration_delta_secs = match (older.raw.duration_secs, newer.raw.duration_secs) {
        (Some(o), Some(n)) if o > 0 && n > 0 => Some(n - o),
        _ => None,
    };
    let duration_close = match (older.raw.duration_secs, newer.raw.duration_secs) {
        (Some(o), Some(n)) if o > 0 && n > 0 => {
            let diff = o.abs_diff(n);
            #[allow(clippy::cast_precision_loss)]
            let ratio = (diff as f64) / (o.max(n) as f64);
            diff <= 300 || ratio <= 0.15
        }
        _ => false,
    };
    let exact_duration_match = match (older.raw.duration_secs, newer.raw.duration_secs) {
        (Some(o), Some(n)) if o >= 180 && n >= 180 => o.abs_diff(n) <= 5,
        _ => false,
    };
    let tight_duration_close = match (older.raw.duration_secs, newer.raw.duration_secs) {
        (Some(o), Some(n)) if o > 0 && n > 0 => o.abs_diff(n) <= 60,
        _ => false,
    };

    let has_tier1_anchor = same_audio_url || same_permalink || same_transcript;

    // Episode-number conflict guardrail: allow renumbered reruns (`#412: Encore: Topic` vs
    // `#185: Topic`, `249 - Topic (rebroadcast)` vs `222 - Topic - Guest Name`, or single-word
    // topic `132 - Practice (rebroadcast)` vs `030 - Practice - David Epstein`) ONLY when
    // corroborated by Tier 1, exact title + cue/content proof, or explicit rebroadcast cue with
    // strictly increasing episode number + near-complete title containment + notes overlap.
    let renumbered_ep_advances = matches!(
        (older.parsed_title.episode_number, newer.parsed_title.episode_number),
        (Some(o_ep), Some(n_ep)) if n_ep > o_ep
    );
    let single_topic_subset_corroborated = has_rebroadcast_cue
        && distinctive_overlap.shared == 1
        && distinctive_overlap.min_overlap >= 0.99
        && ((short_shingle_containment >= 0.30 && shared_shingles >= 3)
            || (notes_word_containment >= 0.42 && shared_notes_words >= 7 && duration_close));
    let renumbered_rerun_override = has_rebroadcast_cue
        && renumbered_ep_advances
        && ((distinctive_overlap.shared >= 2
            && distinctive_overlap.min_overlap >= 0.90
            && (shingle_containment >= 0.30
                || (notes_word_containment >= 0.35 && shared_notes_words >= 6)))
            || single_topic_subset_corroborated);
    if ep_conflict
        && !has_tier1_anchor
        && !renumbered_rerun_override
        && !(exact_title
            && (has_any_cue
                || (shingle_containment >= 0.45 && shared_shingles >= MIN_SHARED_SHINGLES)
                || (chapter_overlap.shared >= 3 && chapter_overlap.min_overlap >= 0.65)
                || air_date_matches_older))
    {
        return None;
    }

    // Conflicting title dates (e.g. `Dec 2024` vs `Dec 2025`, `Oct 9th` vs `Oct 16`, `12-05` vs
    // `31-05`): veto unless backed by strong identity or verbatim content fingerprint.
    let strong_date_override = has_tier1_anchor
        || (shingle_containment >= 0.55 && shared_shingles >= MIN_STANDALONE_SHINGLES)
        || (chapter_overlap.shared >= 3 && chapter_overlap.min_overlap >= 0.65);
    if (title_date_conflict && !strong_date_override)
        || (yearless_date_conflict
            && !(has_tier1_anchor
                || (shingle_containment >= 0.92 && shared_shingles >= MIN_STANDALONE_SHINGLES)))
    {
        return None;
    }

    let pair_topic_corroboration = exact_title
        || exact_air_date_matches_older
        || (distinctive_overlap.shared >= 2 && distinctive_overlap.min_overlap >= 0.50)
        || (shingle_containment >= 0.45 && shared_shingles >= MIN_SHARED_SHINGLES)
        || (chapter_overlap.shared >= 3 && chapter_overlap.min_overlap >= 0.65);

    let recurring_title = ctx.core_title_freq >= 3;
    let strong_content_proof = (shingle_containment >= 0.50
        && shared_shingles >= MIN_SHARED_SHINGLES)
        || (chapter_overlap.shared >= 3 && chapter_overlap.min_overlap >= 0.65)
        || (ep_match && air_date_matches_older);

    // Guard against bare exact-title collisions on returning guests (`Margaret Atwood`,
    // `Paul Scheer`) and recurring specials (`Numbers of the Year`, `Live from Montreal`) whose
    // rich show notes share zero phrasing and no rerun cues.
    let exact_title_corroborated = has_any_cue
        || ep_match
        || air_date_matches_older
        || (shingle_containment >= 0.20 && shared_shingles >= 4)
        || (notes_word_containment >= 0.45 && shared_notes_words >= 8 && duration_close)
        || (exact_duration_match && (min_notes_words < 10 || notes_word_containment >= 0.25))
        || (min_notes_words < 10
            && (tight_duration_close
                || older.raw.duration_secs.is_none()
                || newer.raw.duration_secs.is_none())
            && older.parsed_title.content_tokens.len() >= 3);

    let small_feed_guard = ctx.feed_size >= 5
        || has_any_cue
        || exact_air_date_matches_older
        || distinctive_overlap.shared >= 1;

    let chapter_fingerprint_eligible = chapter_overlap.shared >= 3
        && chapter_overlap.min_overlap >= 0.70
        && small_feed_guard
        && (gap_secs >= MIN_CONTENT_ONLY_GAP_SECS
            || has_any_cue
            || exact_air_date_matches_older
            || (distinctive_overlap.shared >= 2 && distinctive_overlap.min_overlap >= 0.50));

    let shingle_only_eligible =
        if gap_secs >= MIN_CONTENT_ONLY_GAP_SECS || has_any_cue || exact_air_date_matches_older {
            small_feed_guard
                && shingle_containment >= 0.60
                && shared_shingles >= MIN_STANDALONE_SHINGLES
                && (has_any_cue
                    || air_date_matches_older
                    || distinctive_overlap.shared >= 1
                    || (shingle_containment >= 0.78 && shared_shingles >= 14))
        } else {
            small_feed_guard && shingle_containment >= 0.85 && shared_shingles >= 14
        };

    let mut reasons: Vec<String> = Vec::new();
    let (tier, mut score) = if same_audio_url
        && (!ep_conflict || pair_topic_corroboration || has_any_cue)
    {
        reasons.push("same_audio_url".to_owned());
        (RebroadcastTier::IdentityReuse, 0.98)
    } else if same_transcript && pair_topic_corroboration {
        reasons.push("same_transcript_url".to_owned());
        (RebroadcastTier::IdentityReuse, 0.96)
    } else if same_permalink && pair_topic_corroboration {
        reasons.push("same_permalink_url".to_owned());
        (RebroadcastTier::IdentityReuse, 0.95)
    } else if explicit_link_to_older
        && pair_topic_corroboration
        && (exact_title
            || strong_content_proof
            || (has_any_cue
                && (exact_air_date_matches_older
                    || (distinctive_overlap.shared >= 2
                        && distinctive_overlap.min_overlap >= 0.50
                        && gap_secs >= MIN_TITLE_ONLY_GAP_SECS))))
    {
        // Require BOTH topic/content corroboration for the linked older entry AND explicit
        // rerun/update/exact-title/content proof so Encores linking to unrelated earlier
        // episodes and ordinary sequel posts never falsely match as IdentityReuse.
        reasons.push("explicit_link_to_original".to_owned());
        (RebroadcastTier::IdentityReuse, 0.94)
    } else if exact_title
        && !recurring_title
        && (gap_secs >= MIN_TITLE_ONLY_GAP_SECS
            || has_any_cue
            || (shingle_containment >= 0.55 && shared_shingles >= MIN_SHARED_SHINGLES))
    {
        reasons.push("exact_core_title".to_owned());
        let base = if exact_title_corroborated { 0.84 } else { 0.74 };
        (RebroadcastTier::TitleAndStructure, base)
    } else if exact_title && recurring_title && strong_content_proof {
        reasons.push("recurring_title_with_content_proof".to_owned());
        (RebroadcastTier::TitleAndStructure, 0.85)
    } else if !recurring_title
        && ((distinctive_overlap.shared >= 2
            && ((distinctive_overlap.jaccard >= 0.65 && distinctive_overlap.min_overlap >= 0.78)
                || (has_rebroadcast_cue
                    && distinctive_overlap.min_overlap >= 0.90
                    && distinctive_overlap.jaccard >= 0.40
                    && (shingle_containment >= 0.30
                        || (notes_word_containment >= 0.35 && shared_notes_words >= 5)
                        || air_date_matches_older))))
            || single_topic_subset_corroborated)
        && (gap_secs >= MIN_TITLE_ONLY_GAP_SECS
            || has_any_cue
            || exact_air_date_matches_older
            || (shingle_containment >= 0.55 && shared_shingles >= MIN_SHARED_SHINGLES))
        && (has_any_cue
            || ep_match
            || air_date_matches_older
            || (shingle_containment >= 0.45 && shared_shingles >= MIN_SHARED_SHINGLES)
            || (chapter_overlap.shared >= 3 && chapter_overlap.min_overlap >= 0.65))
    {
        reasons.push("strong_title_overlap".to_owned());
        #[allow(clippy::suboptimal_flops)]
        let base = 0.78 + 0.08 * distinctive_overlap.jaccard.max(0.50);
        (RebroadcastTier::TitleAndStructure, base)
    } else if ep_match
        && (older.parsed_title.is_show_episode_only && newer.parsed_title.is_show_episode_only
            || has_any_cue)
        && ((shingle_containment >= 0.35 && shared_shingles >= MIN_SHARED_SHINGLES)
            || air_date_matches_older
            || (has_any_cue
                && older.distinctive_title_tokens.iter().any(|tok| {
                    !tok.bytes().all(|b| b.is_ascii_digit())
                        && newer.distinctive_title_tokens.contains(tok)
                })))
    {
        reasons.push("same_episode_number".to_owned());
        (RebroadcastTier::TitleAndStructure, 0.83)
    } else if chapter_fingerprint_eligible {
        reasons.push("chapter_title_fingerprint".to_owned());
        (RebroadcastTier::ContentFingerprint, 0.88)
    } else if shingle_only_eligible {
        reasons.push("description_shingles".to_owned());
        let base = if shingle_containment >= 0.78 { 0.88 } else { 0.84 };
        (RebroadcastTier::ContentFingerprint, base)
    } else if exact_air_date_matches_older
        && ((distinctive_overlap.shared >= 2
            && (distinctive_overlap.min_overlap >= 0.45
                || (distinctive_overlap.min_overlap >= 0.25
                    && (min_notes_words < 8 || notes_word_containment >= 0.20))))
            || (has_rebroadcast_cue
                && distinctive_overlap.shared >= 1
                && notes_word_containment >= 0.30
                && shared_notes_words >= 5)
            || (shingle_containment >= 0.35 && shared_shingles >= MIN_SHARED_SHINGLES)
            || (has_rebroadcast_cue
                && notes_word_containment >= 0.42
                && shared_notes_words >= 8
                && duration_close)
            || (same_calendar_day_matches_older
                && has_rebroadcast_cue
                && duration_close
                && ((has_substantive_title_stem(
                    &older.distinctive_title_tokens,
                    &newer.distinctive_title_tokens,
                    notes_word_containment >= 0.15 && shared_notes_words >= 3,
                ) && (min_notes_words < 8
                    || (notes_word_containment >= 0.12 && shared_notes_words >= 2)))
                    || (notes_word_containment >= 0.22 && shared_notes_words >= 4)
                    || (ctx.exact_day_cand_count == 1
                        && tight_duration_close
                        && notes_word_containment >= 0.15
                        && shared_notes_words >= 3))))
    {
        reasons.push("air_date_and_topic_match".to_owned());
        (RebroadcastTier::ContentFingerprint, 0.86)
    } else {
        return None;
    };

    // Corroborating boosts and transparent audit reasons.
    if has_rebroadcast_cue {
        score += 0.06;
        reasons.push("rebroadcast_cue".to_owned());
    }
    if has_update_cue {
        score += 0.04;
        reasons.push("update_cue".to_owned());
    }
    if ep_match && !reasons.iter().any(|r| r == "same_episode_number") {
        score += 0.06;
        reasons.push("same_episode_number".to_owned());
    }
    if shingle_containment >= 0.40
        && shared_shingles >= MIN_SHARED_SHINGLES
        && !reasons.iter().any(|r| r == "description_shingles")
    {
        score += 0.06;
        reasons.push(format!("shingles:{:.0}%", shingle_containment * 100.0));
    }
    if chapter_overlap.shared >= 3
        && chapter_overlap.min_overlap >= 0.65
        && !reasons.iter().any(|r| r == "chapter_title_fingerprint")
    {
        score += 0.05;
        reasons.push(format!("chapters:{}", chapter_overlap.shared));
    }
    if air_date_matches_older {
        score += if exact_air_date_matches_older { 0.07 } else { 0.04 };
        reasons.push("air_date_match".to_owned());
    }
    if duration_close {
        score += 0.02;
    }

    let confidence = sanitize_link_confidence(Some(score))?;
    if !ctx.min_confidence.is_finite() || confidence < ctx.min_confidence {
        return None;
    }

    let mut update_reasons = novel_strong_update_cues;
    for cue in novel_soft_update_cues {
        if !update_reasons.contains(&cue) {
            update_reasons.push(cue);
        }
    }
    if let (Some(o_dur), Some(delta)) =
        (older.raw.duration_secs.filter(|&d| d > 0), duration_delta_secs)
    {
        #[allow(clippy::cast_precision_loss)]
        let growth_ratio = (delta as f64) / (o_dur as f64);
        if delta >= UPDATE_DURATION_MIN_DELTA_SECS && growth_ratio >= UPDATE_DURATION_MIN_RATIO {
            update_reasons.push(format!(
                "duration_longer:+{}m({:.0}%)",
                delta / 60,
                growth_ratio * 100.0
            ));
        }
    }
    let has_updates = !update_reasons.is_empty();

    Some(RawScoredPair {
        older_idx: 0,
        newer_idx: 0,
        tier,
        confidence,
        reasons,
        has_updates,
        update_reasons,
        days_apart,
        duration_delta_secs,
    })
}

// ---------------------------------------------------------------------------
// Per-Feed Scanner & Edition-Chain Resolver
// ---------------------------------------------------------------------------

struct FeedInvertedIndex<'a> {
    audio_key: HashMap<&'a str, Vec<usize>>,
    permalink: HashMap<&'a str, Vec<usize>>,
    transcript: HashMap<&'a str, Vec<usize>>,
    core_alnum: HashMap<&'a str, Vec<usize>>,
    content_key: HashMap<&'a str, Vec<usize>>,
    episode_num: HashMap<u32, Vec<usize>>,
    title_token: HashMap<&'a str, Vec<usize>>,
    shingle: HashMap<u64, Vec<usize>>,
    chapter: HashMap<&'a str, Vec<usize>>,
    by_year: HashMap<i16, Vec<usize>>,
}

impl<'a> FeedInvertedIndex<'a> {
    fn build(
        entries: &'a [PreparedRebroadcastEntry<'a>],
        shingle_df: &HashMap<u64, usize>,
        chapter_df: &HashMap<String, usize>,
    ) -> Self {
        let mut idx = Self {
            audio_key: HashMap::new(),
            permalink: HashMap::new(),
            transcript: HashMap::new(),
            core_alnum: HashMap::new(),
            content_key: HashMap::new(),
            episode_num: HashMap::new(),
            title_token: HashMap::new(),
            shingle: HashMap::new(),
            chapter: HashMap::new(),
            by_year: HashMap::new(),
        };
        for (i, entry) in entries.iter().enumerate() {
            if let Some(ref k) = entry.audio_key {
                idx.audio_key.entry(k.as_str()).or_default().push(i);
            }
            if let Some(ref k) = entry.permalink_key {
                idx.permalink.entry(k.as_str()).or_default().push(i);
            }
            if let Some(ref k) = entry.transcript_key {
                idx.transcript.entry(k.as_str()).or_default().push(i);
            }
            if !entry.parsed_title.core_alnum.is_empty() {
                idx.core_alnum.entry(entry.parsed_title.core_alnum.as_str()).or_default().push(i);
            }
            if !entry.content_key.is_empty() {
                idx.content_key.entry(entry.content_key.as_str()).or_default().push(i);
            }
            if let Some(ep) = entry.parsed_title.episode_number {
                idx.episode_num.entry(ep).or_default().push(i);
            }
            for tok in &entry.parsed_title.content_tokens {
                if tok.chars().count() >= 2 || has_non_latin_script(tok) {
                    idx.title_token.entry(tok.as_str()).or_default().push(i);
                }
            }
            // Only index shingles/chapters that appear in >= 2 entries; unique df=1 items remain
            // in `entry.shingles` / `entry.chapter_keys` for an accurate containment denominator.
            for &sh in &entry.shingles {
                if shingle_df.get(&sh).copied().unwrap_or(0) >= 2 {
                    idx.shingle.entry(sh).or_default().push(i);
                }
            }
            for ch in &entry.chapter_keys {
                if chapter_df.get(ch.as_str()).copied().unwrap_or(0) >= 2 {
                    idx.chapter.entry(ch.as_str()).or_default().push(i);
                }
            }
            if let Some(d) = entry.published_date {
                idx.by_year.entry(d.year()).or_default().push(i);
            }
        }
        idx
    }

    fn count_older_outbound_targets(
        &self,
        newer_idx: usize,
        newer: &PreparedRebroadcastEntry<'_>,
    ) -> usize {
        let mut distinct: HashSet<usize> = HashSet::new();
        for target_key in &newer.outbound_url_keys {
            if let Some(list) = self.permalink.get(target_key.as_str()) {
                for &cand in list {
                    if cand < newer_idx {
                        distinct.insert(cand);
                        if distinct.len() > MAX_SAME_FEED_OUTBOUND_LINKS {
                            return distinct.len();
                        }
                    }
                }
            }
        }
        distinct.len()
    }

    fn collect_older_candidates(
        &self,
        newer_idx: usize,
        newer: &PreparedRebroadcastEntry<'_>,
        seen_stamp: &mut [usize],
        stamp: usize,
        max_token_posting: usize,
        out: &mut Vec<usize>,
    ) {
        out.clear();
        let mut add_list = |list: &[usize]| {
            for &cand in list {
                if cand < newer_idx && seen_stamp[cand] != stamp {
                    seen_stamp[cand] = stamp;
                    out.push(cand);
                }
            }
        };

        if let Some(ref k) = newer.audio_key
            && let Some(list) = self.audio_key.get(k.as_str())
        {
            add_list(list);
        }
        if let Some(ref k) = newer.permalink_key
            && let Some(list) = self.permalink.get(k.as_str())
        {
            add_list(list);
        }
        if let Some(ref k) = newer.transcript_key
            && let Some(list) = self.transcript.get(k.as_str())
        {
            add_list(list);
        }
        for target_key in &newer.outbound_url_keys {
            if let Some(list) = self.permalink.get(target_key.as_str()) {
                add_list(list);
            }
        }
        if !newer.parsed_title.core_alnum.is_empty()
            && let Some(list) = self.core_alnum.get(newer.parsed_title.core_alnum.as_str())
        {
            add_list(list);
        }
        if !newer.content_key.is_empty()
            && let Some(list) = self.content_key.get(newer.content_key.as_str())
        {
            add_list(list);
        }
        if let Some(ep) = newer.parsed_title.episode_number
            && let Some(list) = self.episode_num.get(&ep)
        {
            add_list(list);
        }
        for tok in &newer.parsed_title.content_tokens {
            if let Some(list) = self.title_token.get(tok.as_str())
                && list.len() <= max_token_posting
            {
                add_list(list);
            }
        }
        for &sh in &newer.shingles {
            if let Some(list) = self.shingle.get(&sh) {
                add_list(list);
            }
        }
        for ch in &newer.chapter_keys {
            if let Some(list) = self.chapter.get(ch.as_str()) {
                add_list(list);
            }
        }
        if let Some(hint) = newer.air_date_hint {
            let y = hint.year();
            for yr in [y.saturating_sub(1), y, y.saturating_add(1)] {
                if let Some(list) = self.by_year.get(&yr) {
                    add_list(list);
                }
            }
        }
    }
}

const fn find_root(parent: &mut [usize], mut x: usize) -> usize {
    while parent[x] != x {
        parent[x] = parent[parent[x]];
        x = parent[x];
    }
    x
}

const fn union_nodes(parent: &mut [usize], a: usize, b: usize) {
    let ra = find_root(parent, a);
    let rb = find_root(parent, b);
    if ra != rb {
        if ra < rb {
            parent[rb] = ra;
        } else {
            parent[ra] = rb;
        }
    }
}

/// Monotonic per-feed document-frequency cap for non-boilerplate shingles and chapters.
/// Strips universal footers (`df == n`) for every feed with `n >= 3`, and caps large archives at
/// [`MAX_NON_BOILERPLATE_DF`] (5) so seasonal promos/credits spanning 6+ episodes are always dropped.
const fn max_non_boilerplate_df_for_feed(n: usize) -> usize {
    match n {
        0..=7 => 2,
        8..=10 => 3,
        11..=14 => 4,
        _ => MAX_NON_BOILERPLATE_DF,
    }
}

/// Monotonic per-feed cap on shared episode permalinks.
const fn max_permalink_count_for_feed(n: usize) -> usize {
    if n >= 10 { 3 } else { 2 }
}

/// Monotonic per-feed cap on shared audio/transcript asset URLs.
const fn max_shared_asset_count_for_feed(n: usize) -> usize {
    match n {
        0..=7 => 2,
        8..=14 => 3,
        _ => MAX_NON_BOILERPLATE_DF,
    }
}

/// Detects same-feed rebroadcasted episodes (and standalone self-declared reruns) within a single
/// feed, assembling chronological edition chains where the newest edition is canonical.
#[must_use]
#[allow(clippy::too_many_lines)]
pub fn detect_feed_rebroadcasts<S: BuildHasher>(
    entries: &[RebroadcastEntryCandidate],
    blocked_feed_url_keys: &HashSet<String, S>,
    config: RebroadcastMatchConfig,
) -> FeedRebroadcastDetection {
    if entries.is_empty() {
        return FeedRebroadcastDetection::default();
    }

    let min_confidence = if config.min_confidence.is_finite() {
        config.min_confidence.clamp(0.0, 1.0)
    } else {
        REBROADCAST_DEFAULT_MIN_CONFIDENCE
    };

    let mut ordered: Vec<&RebroadcastEntryCandidate> = entries.iter().collect();
    ordered.sort_by(|a, b| {
        let ta = a.published_at_secs.unwrap_or(a.created_at_secs);
        let tb = b.published_at_secs.unwrap_or(b.created_at_secs);
        ta.cmp(&tb).then_with(|| a.id.as_bytes().cmp(b.id.as_bytes()))
    });

    let vocab: ShowAffixVocab =
        build_show_affix_vocab_from_iter(ordered.iter().take(1).map(|e| e.feed_title.as_str()));

    let n = ordered.len();
    // Pass 1: compute raw keys, shingles, chapters, and opening show-notes analyses while dropping
    // full folded bodies immediately to avoid multi-copy memory amplification on large feeds.
    let mut permalink_counts: HashMap<String, usize> = HashMap::new();
    let mut raw_permalinks: Vec<Option<String>> = Vec::with_capacity(n);
    let mut audio_counts: HashMap<String, usize> = HashMap::new();
    let mut raw_audio_keys: Vec<Option<String>> = Vec::with_capacity(n);
    let mut transcript_counts: HashMap<String, usize> = HashMap::new();
    let mut raw_transcript_keys: Vec<Option<String>> = Vec::with_capacity(n);
    let mut raw_shingles: Vec<Vec<u64>> = Vec::with_capacity(n);
    let mut shingle_df: HashMap<u64, usize> = HashMap::new();
    let mut raw_notes_words: Vec<Vec<u64>> = Vec::with_capacity(n);
    let mut notes_word_df: HashMap<u64, usize> = HashMap::new();
    let mut raw_chapters: Vec<Vec<String>> = Vec::with_capacity(n);
    let mut chapter_df: HashMap<String, usize> = HashMap::new();
    let mut notes_analyses: Vec<ShowNotesAnalysis> = Vec::with_capacity(n);

    for entry in &ordered {
        let published_date = entry.published_at_secs.and_then(timestamp_to_utc_date);

        let pkey = entry
            .url_match_key
            .clone()
            .or_else(|| entry.url.as_deref().and_then(canonicalize_url_match_key))
            .filter(|k| !blocked_feed_url_keys.contains(k) && !is_root_homepage_key(k));
        if let Some(ref k) = pkey {
            *permalink_counts.entry(k.clone()).or_insert(0) += 1;
        }
        raw_permalinks.push(pkey);

        let akey = entry.audio_url.as_deref().and_then(canonicalize_podcast_audio_url);
        if let Some(ref k) = akey {
            *audio_counts.entry(k.clone()).or_insert(0) += 1;
        }
        raw_audio_keys.push(akey);

        let tkey =
            entry.transcript_url.as_deref().and_then(canonicalize_url_match_key).filter(|k| {
                !blocked_feed_url_keys.contains(k)
                    && !is_root_homepage_key(k)
                    && !is_generic_transcript_url(k)
            });
        if let Some(ref k) = tkey {
            *transcript_counts.entry(k.clone()).or_insert(0) += 1;
        }
        raw_transcript_keys.push(tkey);

        let folded_summary = entry.summary.as_deref().map(fold_and_clean_text);
        let folded_html = entry.content_html.as_deref().map(fold_and_clean_text);
        let summary_analysis =
            folded_summary.as_deref().map_or_else(ShowNotesAnalysis::default, |s| {
                analyze_single_notes_opening(s, published_date)
            });
        let html_analysis = folded_html.as_deref().map_or_else(ShowNotesAnalysis::default, |h| {
            analyze_single_notes_opening(h, published_date)
        });
        notes_analyses.push(merge_show_notes_analyses(summary_analysis, html_analysis));

        let best_notes = match (folded_summary.as_deref(), folded_html.as_deref()) {
            (Some(s), Some(h)) => {
                if h.chars().count() >= s.chars().count() {
                    h
                } else {
                    s
                }
            }
            (Some(s), None) => s,
            (None, Some(h)) => h,
            (None, None) => "",
        };
        let (shingles, notes_words) = build_entry_shingles_and_words(best_notes);
        for &sh in &shingles {
            *shingle_df.entry(sh).or_insert(0) += 1;
        }
        for &wh in &notes_words {
            *notes_word_df.entry(wh).or_insert(0) += 1;
        }
        raw_shingles.push(shingles);
        raw_notes_words.push(notes_words);

        let mut ch_set: HashSet<String> = HashSet::new();
        for ch in &entry.chapter_titles {
            if let Some(key) = normalize_chapter_key(ch) {
                ch_set.insert(key);
            }
        }
        let mut ch_keys: Vec<String> = ch_set.into_iter().collect();
        ch_keys.sort();
        for ck in &ch_keys {
            *chapter_df.entry(ck.clone()).or_insert(0) += 1;
        }
        raw_chapters.push(ch_keys);
    }

    let max_non_boilerplate_df = max_non_boilerplate_df_for_feed(n);
    let max_notes_word_df = match n {
        0..=2 => 2,
        3..=11 => n - 1,
        _ => (n / 4).max(5),
    };
    let max_permalink_count = max_permalink_count_for_feed(n);
    let max_shared_asset_count = max_shared_asset_count_for_feed(n);

    // Pass 2: build PreparedRebroadcastEntry with boilerplate removed.
    let mut prepared: Vec<PreparedRebroadcastEntry<'_>> = Vec::with_capacity(n);
    let mut core_title_freq: HashMap<String, usize> = HashMap::new();
    let mut episode_num_df: HashMap<u32, usize> = HashMap::new();

    for (i, notes_analysis) in notes_analyses.into_iter().enumerate() {
        let raw = ordered[i];
        let effective_ts = raw.published_at_secs.unwrap_or(raw.created_at_secs);
        let published_date = raw.published_at_secs.and_then(timestamp_to_utc_date);

        let folded_title = fold_and_clean_text(&raw.title);
        let pre_strip_clean =
            strip_non_numeric_hash_prefixes(&normalize_leading_dot_episode_number(&folded_title));
        let pre_strip_parsed = parse_entry_title(&pre_strip_clean, &vocab);
        let title_affix =
            analyze_and_strip_title_affixes(&folded_title, &vocab.tokens, published_date);
        let cleaned_for_parse = strip_non_numeric_hash_prefixes(&title_affix.cleaned_title);
        let mut parsed_title = parse_entry_title(&cleaned_for_parse, &vocab);
        if let Some(explicit_ep) = extract_explicit_episode_word_number(&folded_title) {
            parsed_title.episode_number = Some(explicit_ep);
        } else if parsed_title.episode_number.is_none() {
            parsed_title.episode_number = pre_strip_parsed.episode_number;
        }
        if parsed_title.season_episode.is_none() {
            parsed_title.season_episode = pre_strip_parsed.season_episode;
        }
        if parsed_title.season_number.is_none() {
            parsed_title.season_number = pre_strip_parsed.season_number;
        }
        let extended_part = extract_extended_part_marker(&cleaned_for_parse);
        let yearless_month_day = if parsed_title.title_date.is_none() {
            extract_yearless_title_month_day(&cleaned_for_parse)
        } else {
            None
        };
        let content_key = parsed_title.content_tokens.join(" ");

        let mut rebroadcast_cues = title_affix.rebroadcast_cues;
        for cue in notes_analysis.rebroadcast_cues {
            if !rebroadcast_cues.contains(&cue) {
                rebroadcast_cues.push(cue);
            }
        }
        let mut update_cues = title_affix.update_cues;
        for cue in notes_analysis.update_cues {
            if !update_cues.contains(&cue) {
                update_cues.push(cue);
            }
        }
        let soft_update_cues = notes_analysis.soft_update_cues;
        let air_date_hint =
            merge_air_date_hints(title_affix.air_date_hint, notes_analysis.air_date_hint);

        if rebroadcast_cues.is_empty() {
            if !parsed_title.core_alnum.is_empty() {
                *core_title_freq.entry(parsed_title.core_alnum.clone()).or_insert(0) += 1;
            }
            if let Some(ep) = parsed_title.episode_number {
                *episode_num_df.entry(ep).or_insert(0) += 1;
            }
        }

        let permalink_key = raw_permalinks[i]
            .as_ref()
            .filter(|k| permalink_counts.get(*k).copied().unwrap_or(0) <= max_permalink_count)
            .cloned();
        let audio_key = raw_audio_keys[i]
            .as_ref()
            .filter(|k| audio_counts.get(*k).copied().unwrap_or(0) <= max_shared_asset_count)
            .cloned();
        let transcript_key = raw_transcript_keys[i]
            .as_ref()
            .filter(|k| transcript_counts.get(*k).copied().unwrap_or(0) <= max_shared_asset_count)
            .cloned();

        let outbound_url_keys: HashSet<String> = extract_cross_link_urls(
            raw.content_html.as_deref(),
            raw.summary.as_deref(),
            raw.url.as_deref(),
            blocked_feed_url_keys,
        )
        .into_iter()
        .collect();

        // Keep unique (df=1) shingles, words & chapters so the containment denominator reflects
        // the full non-boilerplate episode description rather than only shared promo fragments.
        let filtered_shingles: Vec<u64> = raw_shingles[i]
            .iter()
            .copied()
            .filter(|sh| shingle_df.get(sh).copied().unwrap_or(0) <= max_non_boilerplate_df)
            .collect();
        let filtered_notes_words: Vec<u64> = raw_notes_words[i]
            .iter()
            .copied()
            .filter(|wh| notes_word_df.get(wh).copied().unwrap_or(0) <= max_notes_word_df)
            .collect();

        let filtered_chapters: Vec<String> = raw_chapters[i]
            .iter()
            .filter(|ck| chapter_df.get(*ck).copied().unwrap_or(0) <= max_non_boilerplate_df)
            .cloned()
            .collect();

        prepared.push(PreparedRebroadcastEntry {
            raw,
            effective_ts,
            published_date,
            has_preview_marker: has_preview_or_clip_marker(&raw.title),
            parsed_title,
            extended_part,
            yearless_month_day,
            content_key,
            distinctive_title_tokens: Vec::new(),
            rebroadcast_cues,
            update_cues,
            soft_update_cues,
            air_date_hint,
            audio_key,
            permalink_key,
            transcript_key,
            outbound_url_keys,
            shingles: filtered_shingles,
            notes_word_hashes: filtered_notes_words,
            chapter_keys: filtered_chapters,
        });
    }

    // Pass 2b: strip feed-wide title-template tokens (e.g. `"No Such Thing As A ..."`,
    // `"Dear Life Kit"`, `"Classic Desert Island Discs"`) from fuzzy title overlap comparisons
    // while retaining numbers/years (`2021` vs `2022`, `No. 1` vs `No. 2`, `#232` vs `#235`) so
    // numbered/annual series remain distinguishable.
    let mut title_token_df: HashMap<String, usize> = HashMap::new();
    for entry in &prepared {
        let mut seen_toks: HashSet<&str> = HashSet::new();
        for tok in &entry.parsed_title.content_tokens {
            if seen_toks.insert(tok.as_str()) {
                *title_token_df.entry(tok.clone()).or_insert(0) += 1;
            }
        }
    }
    let max_title_template_df = if n >= 12 { (n / 5).max(5) } else { usize::MAX };
    for entry in &mut prepared {
        entry.distinctive_title_tokens = entry
            .parsed_title
            .content_tokens
            .iter()
            .filter(|tok| {
                title_token_df.get(tok.as_str()).copied().unwrap_or(0) <= max_title_template_df
            })
            .cloned()
            .collect();
    }

    // Pass 3: inverted-index candidate search; pick the best older match for each newer entry.
    let index = FeedInvertedIndex::build(&prepared, &shingle_df, &chapter_df);
    let max_token_posting = (n / 3).max(20);
    let mut seen_stamp = vec![0usize; n];
    let mut candidate_buf = Vec::new();
    let mut best_pairs: Vec<RawScoredPair> = Vec::new();
    let mut matched_newer_indices: HashSet<usize> = HashSet::new();

    for newer_idx in 1..n {
        let stamp = newer_idx;
        index.collect_older_candidates(
            newer_idx,
            &prepared[newer_idx],
            &mut seen_stamp,
            stamp,
            max_token_posting,
            &mut candidate_buf,
        );
        let allow_explicit_link = index
            .count_older_outbound_targets(newer_idx, &prepared[newer_idx])
            <= MAX_SAME_FEED_OUTBOUND_LINKS;
        let newer_freq =
            core_title_freq.get(&prepared[newer_idx].parsed_title.core_alnum).copied().unwrap_or(0);
        let exact_day_cand_count = prepared[newer_idx].air_date_hint.map_or(0, |hint| {
            candidate_buf
                .iter()
                .filter(|&&oidx| {
                    prepared[oidx].published_date.is_some_and(|d| hint.matches_same_calendar_day(d))
                })
                .count()
        });

        let mut best: Option<RawScoredPair> = None;
        for &older_idx in &candidate_buf {
            let older_freq = core_title_freq
                .get(&prepared[older_idx].parsed_title.core_alnum)
                .copied()
                .unwrap_or(0);
            let ep_num_is_unique_in_feed =
                prepared[older_idx].parsed_title.episode_number.is_none_or(|ep| {
                    episode_num_df.get(&ep).copied().unwrap_or(0) <= max_non_boilerplate_df
                });
            if let Some(mut scored) = evaluate_rebroadcast_pair(&PairEvaluation {
                older: &prepared[older_idx],
                newer: &prepared[newer_idx],
                feed_size: n,
                core_title_freq: older_freq.max(newer_freq),
                ep_num_is_unique_in_feed,
                exact_day_cand_count,
                allow_explicit_link,
                min_confidence,
            }) {
                scored.older_idx = older_idx;
                scored.newer_idx = newer_idx;
                let replace = best.as_ref().is_none_or(|cur| {
                    scored
                        .confidence
                        .total_cmp(&cur.confidence)
                        .then_with(|| cur.older_idx.cmp(&scored.older_idx))
                        .is_gt()
                });
                if replace {
                    best = Some(scored);
                }
            }
        }
        if let Some(chosen) = best {
            matched_newer_indices.insert(newer_idx);
            best_pairs.push(chosen);
        }
    }

    // Pass 4: union-find edition chains (`[oldest, ..., newest]`) so every matched entry knows
    // both `root_original_id` and `canonical_latest_id`.
    let mut parent: Vec<usize> = (0..n).collect();
    for pair in &best_pairs {
        union_nodes(&mut parent, pair.older_idx, pair.newer_idx);
    }

    let mut groups: HashMap<usize, Vec<usize>> = HashMap::new();
    for pair in &best_pairs {
        let root = find_root(&mut parent, pair.older_idx);
        groups.entry(root).or_default().push(pair.older_idx);
        groups.entry(root).or_default().push(pair.newer_idx);
    }

    let mut chain_meta_by_member: HashMap<usize, (String, String)> = HashMap::new();
    let mut group_has_updates: HashMap<usize, bool> = HashMap::new();
    for pair in &best_pairs {
        let root = find_root(&mut parent, pair.older_idx);
        if pair.has_updates {
            group_has_updates.insert(root, true);
        }
    }

    let mut chains: Vec<RebroadcastEditionChain> = Vec::with_capacity(groups.len());
    for (root, mut members) in groups {
        members.sort_unstable();
        members.dedup();
        if members.len() < 2 {
            continue;
        }
        let root_original_id = prepared[members[0]].raw.id.clone();
        let canonical_latest_id = prepared[*members.last().unwrap_or(&members[0])].raw.id.clone();
        for &m in &members {
            chain_meta_by_member.insert(m, (root_original_id.clone(), canonical_latest_id.clone()));
        }
        chains.push(RebroadcastEditionChain {
            edition_ids: members.into_iter().map(|i| prepared[i].raw.id.clone()).collect(),
            root_original_id,
            canonical_latest_id,
            has_updates: group_has_updates.get(&root).copied().unwrap_or(false),
        });
    }
    chains.sort_by(|a, b| {
        b.edition_ids
            .len()
            .cmp(&a.edition_ids.len())
            .then_with(|| a.canonical_latest_id.as_bytes().cmp(b.canonical_latest_id.as_bytes()))
    });

    let mut matches: Vec<ScoredRebroadcastMatch> = best_pairs
        .into_iter()
        .map(|p| {
            let rebroadcast_id = prepared[p.newer_idx].raw.id.clone();
            let original_id = prepared[p.older_idx].raw.id.clone();
            let (root_original_id, canonical_latest_id) = chain_meta_by_member
                .get(&p.newer_idx)
                .cloned()
                .unwrap_or_else(|| (original_id.clone(), rebroadcast_id.clone()));
            ScoredRebroadcastMatch {
                rebroadcast_id,
                original_id,
                root_original_id,
                canonical_latest_id,
                tier: p.tier,
                confidence: p.confidence,
                reasons: p.reasons,
                has_updates: p.has_updates,
                update_reasons: p.update_reasons,
                days_apart: p.days_apart,
                duration_delta_secs: p.duration_delta_secs,
                original_air_hint: prepared[p.newer_idx].air_date_hint,
            }
        })
        .collect();

    matches.sort_by(|a, b| {
        b.confidence
            .total_cmp(&a.confidence)
            .then_with(|| a.rebroadcast_id.as_bytes().cmp(b.rebroadcast_id.as_bytes()))
    });

    // Pass 5: standalone rebroadcasts (explicit rebroadcast cues with no matching older entry).
    // Suppress recurring sub-show prefix `ICYMI | ...` (e.g. Slate's *ICYMI* show syndicated in
    // *Slate Debates*) when 5+ unmatched entries carry only `title_segment:icymi` / `title_prefix:icymi`
    // with no air-date hint.
    let is_pure_icymi_subshow = |entry: &PreparedRebroadcastEntry<'_>| {
        entry.air_date_hint.is_none()
            && entry.rebroadcast_cues.len() == 1
            && matches!(
                entry.rebroadcast_cues[0].as_str(),
                "title_segment:icymi" | "title_prefix:icymi"
            )
    };
    let unmatched_pure_icymi_count = prepared
        .iter()
        .enumerate()
        .filter(|(i, e)| !matched_newer_indices.contains(i) && is_pure_icymi_subshow(e))
        .count();
    let suppress_icymi_subshow = unmatched_pure_icymi_count >= 5;

    let mut standalone: Vec<StandaloneRebroadcastCue> = Vec::new();
    for (i, entry) in prepared.iter().enumerate() {
        if matched_newer_indices.contains(&i) || entry.rebroadcast_cues.is_empty() {
            continue;
        }
        if suppress_icymi_subshow && is_pure_icymi_subshow(entry) {
            continue;
        }
        let mut update_reasons = entry.update_cues.clone();
        for cue in &entry.soft_update_cues {
            if !update_reasons.contains(cue) {
                update_reasons.push(cue.clone());
            }
        }
        standalone.push(StandaloneRebroadcastCue {
            entry_id: entry.raw.id.clone(),
            cues: entry.rebroadcast_cues.clone(),
            has_updates: !update_reasons.is_empty(),
            update_reasons,
            original_air_hint: entry.air_date_hint,
        });
    }
    standalone.sort_by(|a, b| a.entry_id.as_bytes().cmp(b.entry_id.as_bytes()));

    FeedRebroadcastDetection { matches, chains, standalone }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    const DAY: i64 = 86_400;
    const BASE_TS: i64 = 1_650_000_000; // 2022-04-15

    fn pod_entry(
        id: &str,
        title: &str,
        day_offset: i64,
        duration_secs: Option<i64>,
    ) -> RebroadcastEntryCandidate {
        RebroadcastEntryCandidate {
            id: id.to_owned(),
            title: title.to_owned(),
            summary: None,
            content_html: None,
            url: None,
            url_match_key: None,
            audio_url: None,
            duration_secs,
            transcript_url: None,
            chapter_titles: Vec::new(),
            published_at_secs: Some(BASE_TS + day_offset * DAY),
            created_at_secs: BASE_TS + day_offset * DAY,
            feed_title: "99% Invisible".to_owned(),
        }
    }

    #[test]
    fn all_binary_searched_const_tables_are_strictly_sorted() {
        assert!(AUDIO_NOISE_QUERY_KEYS.is_sorted());
        assert!(PODCAST_ANALYTICS_PREFIX_HOSTS.is_sorted());
        assert!(GENERIC_CHAPTER_TITLES.is_sorted());
        assert!(REBROADCAST_TITLE_WORDS.is_sorted());
        assert!(UPDATE_TITLE_WORDS.is_sorted());
        assert!(EPISODE_CONTEXT_WORDS.is_sorted());
        assert!(NON_EPISODE_WORK_NOUNS.is_sorted());
        assert!(MONTH_DOT_ABBREVS.is_sorted());

        // Invariant: every phrase in REBROADCAST_TITLE_PHRASES / UPDATE_TITLE_PHRASES must qualify
        // as `is_pure_affix = true` on its own so no dead phrases slip in.
        let empty_show: HashSet<String> = HashSet::new();
        for &phrase in REBROADCAST_TITLE_PHRASES {
            let (has_re, _has_up, pure) =
                segment_rebroadcast_and_update_flags(phrase, &empty_show, true);
            assert!(
                has_re && pure,
                "REBROADCAST_TITLE_PHRASES entry '{phrase}' must be pure rebroadcast affix"
            );
        }
        for &phrase in UPDATE_TITLE_PHRASES {
            let (_has_re, has_up, pure) =
                segment_rebroadcast_and_update_flags(phrase, &empty_show, true);
            assert!(
                has_up && pure,
                "UPDATE_TITLE_PHRASES entry '{phrase}' must be pure update affix"
            );
        }
    }

    #[test]
    fn canonicalize_podcast_audio_url_unwraps_chained_prefixes_and_preserves_id_queries() {
        assert_eq!(
            canonicalize_podcast_audio_url(
                "https://pdst.fm/e/chrt.fm/track/479722/dts.podtrac.com/redirect.mp3/traffic.megaphone.fm/VMP12345.mp3?updated=17000"
            ),
            Some("https://traffic.megaphone.fm/VMP12345.mp3".to_owned())
        );
        assert_eq!(
            canonicalize_podcast_audio_url(
                "https://op3.dev/e/https://cdn.example.org/episodes/ep42.mp3?utm_source=rss"
            ),
            Some("https://cdn.example.org/episodes/ep42.mp3".to_owned())
        );
        // Path-encoded redirects MUST preserve non-noise query parameters so distinct episodes do
        // not collide and wrapped vs direct URLs normalize identically.
        assert_eq!(
            canonicalize_podcast_audio_url(
                "https://dts.podtrac.com/redirect.mp3/cdn.example.org/play.mp3?episode_id=1&updated=10"
            ),
            Some("https://cdn.example.org/play.mp3?episode_id=1".to_owned())
        );
        assert_ne!(
            canonicalize_podcast_audio_url(
                "https://dts.podtrac.com/redirect.mp3/cdn.example.org/play.mp3?episode_id=1"
            ),
            canonicalize_podcast_audio_url(
                "https://dts.podtrac.com/redirect.mp3/cdn.example.org/play.mp3?episode_id=2"
            )
        );
        assert_eq!(
            canonicalize_podcast_audio_url(
                "https://dts.podtrac.com/redirect.mp3/cdn.example.org/play.mp3?episode_id=1"
            ),
            canonicalize_podcast_audio_url("https://cdn.example.org/play.mp3?episode_id=1")
        );
        assert_eq!(canonicalize_podcast_audio_url("https://example.org/"), None);
    }

    #[test]
    fn detects_rebroadcast_affix_and_renumbered_rerun_with_updates() {
        let mut orig = pod_entry("ep-185", "185 - The Curb Cut Effect", 0, Some(2_100));
        orig.summary = Some(
            "When disability advocates in Berkeley took jackhammers to sidewalks, they reshaped urban design for everyone."
                .to_owned(),
        );
        let mut rerun = pod_entry(
            "ep-550",
            "550 - [Rebroadcast] The Curb Cut Effect (Updated)",
            700,
            Some(2_820),
        );
        rerun.summary = Some(
            "We're revisiting this classic episode with a new update at the end. Originally aired April 15, 2022. When disability advocates in Berkeley took jackhammers to sidewalks, they reshaped urban design for everyone."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[orig, rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches.len(), 1);
        let m = &res.matches[0];
        assert_eq!(m.original_id, "ep-185");
        assert_eq!(m.rebroadcast_id, "ep-550");
        assert_eq!(m.canonical_latest_id, "ep-550");
        assert!(m.has_updates);
        assert!(m.confidence >= 0.90);
        assert_eq!(
            m.original_air_hint,
            Some(OriginalAirDateHint::Exact { year: 2022, month: 4, day: 15 })
        );
        assert_eq!(res.standalone, Vec::new());
    }

    #[test]
    fn resolves_three_edition_chain_with_newest_canonical() {
        let v1 = pod_entry("v1", "The Mystery of Dark Matter", 0, Some(3_000));
        let v2 = pod_entry("v2", "Classic: The Mystery of Dark Matter", 365, Some(3_060));
        let v3 =
            pod_entry("v3", "Encore: The Mystery of Dark Matter (Revisited)", 900, Some(3_700));

        let res = detect_feed_rebroadcasts(
            &[v3, v1, v2],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.chains.len(), 1);
        assert_eq!(res.chains[0].edition_ids, vec!["v1", "v2", "v3"]);
        assert_eq!(res.chains[0].root_original_id, "v1");
        assert_eq!(res.chains[0].canonical_latest_id, "v3");
        assert!(res.chains[0].has_updates);
        assert!(res.matches.iter().all(|m| m.canonical_latest_id == "v3"));
    }

    #[test]
    fn suppresses_recurring_titles_without_content_proof() {
        let mut entries = Vec::new();
        for i in 0..4 {
            let mut e = pod_entry(&format!("ama-{i}"), "Ask Me Anything", i * 30, Some(3_600));
            e.summary = Some(format!(
                "Listener questions for episode number {i} covering completely unique subject matter topic alpha{i} beta{i} gamma{i}."
            ));
            entries.push(e);
        }

        let res =
            detect_feed_rebroadcasts(&entries, &HashSet::new(), RebroadcastMatchConfig::default());
        assert_eq!(res.matches, Vec::new());
    }

    #[test]
    fn detects_completely_retitled_rerun_via_boilerplate_stripped_shingles() {
        let boilerplate = "Support our independent journalism at patreon dot com slash show. Learn more about your ad choices at megaphone dot fm slash adchoices.";
        let mut entries = Vec::new();
        for i in 0..6 {
            let mut filler = pod_entry(
                &format!("other-{i}"),
                &format!("Unrelated Episode {i}"),
                i * 14,
                Some(2_400),
            );
            filler.summary = Some(format!(
                "This episode explores unrelated topic number {i} in history and science. {boilerplate}"
            ));
            entries.push(filler);
        }

        let mut orig = pod_entry("orig", "The Secret Life of Slime Molds", 100, Some(2_700));
        orig.summary = Some(format!(
            "Biologists put single celled slime molds inside miniature Tokyo rail network mazes and discovered astonishing emergent routing algorithms without a brain. {boilerplate}"
        ));
        let mut retitled =
            pod_entry("rerun", "Can a Single Cell Solve Tokyo Transit?", 500, Some(2_760));
        retitled.summary = Some(format!(
            "We are out for the winter holidays so we are bringing back a favorite from our archives. Biologists put single celled slime molds inside miniature Tokyo rail network mazes and discovered astonishing emergent routing algorithms without a brain. {boilerplate}"
        ));
        entries.push(orig);
        entries.push(retitled);

        let res =
            detect_feed_rebroadcasts(&entries, &HashSet::new(), RebroadcastMatchConfig::default());
        assert_eq!(res.matches.len(), 1);
        assert_eq!(res.matches[0].original_id, "orig");
        assert_eq!(res.matches[0].rebroadcast_id, "rerun");
        assert_eq!(res.matches[0].tier, RebroadcastTier::ContentFingerprint);
    }

    #[test]
    fn detects_tier1_audio_url_reuse() {
        let mut orig = pod_entry("orig", "Designing Subway Maps", 0, Some(2_400));
        orig.audio_url = Some(
            "https://dts.podtrac.com/redirect.mp3/cdn.example.org/audio/subway-maps.mp3?v=1"
                .to_owned(),
        );
        let mut rerun = pod_entry("rerun", "Re-air: Designing Subway Maps", 400, Some(2_400));
        rerun.audio_url =
            Some("https://op3.dev/e/cdn.example.org/audio/subway-maps.mp3?v=2".to_owned());

        let res = detect_feed_rebroadcasts(
            &[orig, rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches.len(), 1);
        assert_eq!(res.matches[0].tier, RebroadcastTier::IdentityReuse);
        assert!(res.matches[0].reasons.iter().any(|r| r == "same_audio_url"));
    }

    #[test]
    fn detects_chapter_fingerprint_and_rejects_recent_recurring_chapter_templates() {
        let mut entries = Vec::new();
        for i in 0..10 {
            let mut filler =
                pod_entry(&format!("f-{i}"), &format!("Weekly Show #{i}"), i * 7, Some(3_600));
            filler.chapter_titles = vec![
                "Intro".to_owned(),
                "News Items".to_owned(),
                "Science or Fiction".to_owned(),
                format!("Unique Segment {i}"),
            ];
            entries.push(filler);
        }
        // New 5-episode weekly template (7 days apart, df=5 <= 5) MUST NOT match as rebroadcasts.
        let template_titles = [
            "Solar Flares and Satellite Shielding",
            "Ocean Currents in the North Atlantic",
            "Volcanic Ash Plume Telemetry",
            "Glacial Moraines of Patagonia",
            "Tidal Bore Resonance Mechanics",
        ];
        for (i, title) in template_titles.iter().enumerate() {
            let mut tmpl = pod_entry(
                &format!("t-{i}"),
                title,
                200 + i64::try_from(i).unwrap() * 7,
                Some(3_600),
            );
            tmpl.chapter_titles = vec![
                "Opening Monologue".to_owned(),
                "Featured Guest Panel".to_owned(),
                "Listener Mailbag Questions".to_owned(),
            ];
            entries.push(tmpl);
        }
        // Genuine retitled rebroadcast 350 days later with unique episode chapters MUST match.
        let mut orig = pod_entry("ep-10", "Acoustic Levitation", 100, Some(3_600));
        orig.chapter_titles = vec![
            "Intro".to_owned(),
            "News Items".to_owned(),
            "Standing Ultrasonic Waves".to_owned(),
            "Levitating Water Droplets".to_owned(),
            "Pharmaceutical Manufacturing Applications".to_owned(),
        ];
        let mut rerun = pod_entry("ep-99", "Floating Matter with Sound", 450, Some(3_720));
        rerun.chapter_titles = vec![
            "Intro".to_owned(),
            "Standing Ultrasonic Waves".to_owned(),
            "Levitating Water Droplets".to_owned(),
            "Pharmaceutical Manufacturing Applications".to_owned(),
        ];
        entries.push(orig);
        entries.push(rerun);

        let res =
            detect_feed_rebroadcasts(&entries, &HashSet::new(), RebroadcastMatchConfig::default());
        assert_eq!(res.matches.len(), 1);
        assert_eq!(res.matches[0].original_id, "ep-10");
        assert_eq!(res.matches[0].rebroadcast_id, "ep-99");
        assert_eq!(res.matches[0].tier, RebroadcastTier::ContentFingerprint);
    }

    #[test]
    fn guards_small_feeds_with_shared_footers_against_false_shingle_matches() {
        let footer = "Support our independent show on patreon dot com slash tinyshow and subscribe to our weekly newsletter for bonus content and live event tickets.";
        let mut e1 = pod_entry("e1", "History of Salt", 0, Some(2_400));
        e1.summary = Some(format!("Salt trade routes across Africa. {footer}"));
        let mut e2 = pod_entry("e2", "Evolution of Whales", 60, Some(2_420));
        e2.summary = Some(format!("How land mammals returned to oceans. {footer}"));
        let mut e3 = pod_entry("e3", "Origins of Chess", 120, Some(2_410));
        e3.summary = Some(format!("Ancient board games from India. {footer}"));

        let res = detect_feed_rebroadcasts(
            &[e1, e2, e3],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches, Vec::new());
    }

    #[test]
    fn allows_heavily_extended_updated_rebroadcasts_while_vetoing_clips_and_excerpts() {
        // 25 min original -> 55 min updated extended rebroadcast MUST match.
        let orig = pod_entry("ext-1", "The Architecture of Submarines", 0, Some(1_500));
        let extended =
            pod_entry("ext-2", "The Architecture of Submarines (Extended)", 400, Some(3_300));
        // 60 min original -> 15 min excerpt MUST be vetoed.
        let full = pod_entry("clip-1", "Deep Sea Exploration", 0, Some(3_600));
        let excerpt = pod_entry("clip-2", "Deep Sea Exploration", 200, Some(900));
        // 60 min original -> 3 min trailer MUST be vetoed.
        let trailer = pod_entry("clip-3", "Preview: Deep Sea Exploration", 60, Some(180));
        // Part 1 vs Part 2 MUST be vetoed.
        let p1 = pod_entry("p1", "History of Rome, Part 1", 0, Some(3_000));
        let p2 = pod_entry("p2", "History of Rome, Part 2", 30, Some(3_000));

        let res = detect_feed_rebroadcasts(
            &[orig, extended, full, excerpt, trailer, p1, p2],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches.len(), 1);
        assert_eq!(res.matches[0].original_id, "ext-1");
        assert_eq!(res.matches[0].rebroadcast_id, "ext-2");
        assert!(res.matches[0].has_updates);
    }

    #[test]
    fn blocks_follow_up_episode_linking_to_earlier_same_topic_episode() {
        let mut ep1 = pod_entry("a1", "The History of Apple Silicon", 0, Some(2_400));
        ep1.url = Some("https://show.example.org/ep/apple-silicon".to_owned());
        ep1.summary = Some("How custom ARM processors transformed laptop efficiency.".to_owned());

        let mut ep2 = pod_entry("a2", "The Future of Apple Silicon", 300, Some(2_500));
        ep2.url = Some("https://show.example.org/ep/future-apple-silicon".to_owned());
        ep2.summary = Some(
            "For background see our earlier episode https://show.example.org/ep/apple-silicon covering early chip designs."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[ep1, ep2],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches, Vec::new());
    }

    #[test]
    fn air_date_word_boundaries_sentence_limits_ambiguous_dmy_and_dual_notes() {
        // 1. Word-boundary & context traps must NOT produce false rebroadcast cues or air hints.
        let mut repaired = pod_entry("r1", "Bridge Repairs (Repaired in 2021)", 800, Some(2_400));
        repaired.summary = Some(
            "Back in 2020 the viaduct suffered a setback in 2021 and received feedback in 2022. The film was originally released in 1997."
                .to_owned(),
        );
        let movie = pod_entry("r2", "Inception (Released in 2010)", 810, Some(2_400));
        let mut recent_rec = pod_entry(
            "r3",
            "Live from SXSW (Originally Recorded April 14, 2022)",
            0, // BASE_TS is 2022-04-15 (1 day later!)
            Some(2_400),
        );
        recent_rec.summary = Some(
            "Originally recorded yesterday. The panel discusses the 2020 election in detail."
                .to_owned(),
        );

        let traps = detect_feed_rebroadcasts(
            &[repaired, movie, recent_rec],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(traps.matches, Vec::new());
        assert_eq!(traps.standalone, Vec::new());

        // 2. HTML-split `"Originally aired"` in `summary` still works even when `content_html` is
        //    much longer, and ambiguous UK DMY `05/03/2021` matches March 5, 2021!
        let mut uk_orig = pod_entry("uk-1", "London Underground Acoustics", 0, Some(2_400));
        uk_orig.published_at_secs = Some(1_614_945_600); // 2021-03-05T12:00:00Z
        uk_orig.created_at_secs = 1_614_945_600;
        let mut uk_rerun = pod_entry("uk-2", "London Acoustics: Subway Echoes", 800, Some(2_420));
        uk_rerun.summary =
            Some("<p><em>Originally</em>\naired 05/03/2021 on BBC Radio.</p>".to_owned());
        uk_rerun.content_html = Some(format!(
            "<p>Long show notes without air date header. {}</p>",
            "Extra transcript context about acoustics and architecture. ".repeat(20)
        ));

        let uk_res = detect_feed_rebroadcasts(
            &[uk_orig, uk_rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(uk_res.matches.len(), 1);
        assert_eq!(uk_res.matches[0].original_id, "uk-1");
        assert!(uk_res.matches[0].reasons.iter().any(|r| r == "air_date_and_topic_match"));
        assert!(matches!(
            uk_res.matches[0].original_air_hint,
            Some(OriginalAirDateHint::Ambiguous {
                year: 2021,
                mdy_month: 5,
                mdy_day: 3,
                dmy_month: 3,
                dmy_day: 5
            })
        ));

        // 3. Recency guard enforces a true >=30-day lower bound for YearMonth, Year, and Ambiguous.
        assert!(!is_hint_strictly_older_than_entry(
            OriginalAirDateHint::YearMonth { year: 2024, month: 2 },
            make_civil_date(2024, 3, 1),
        ));
        assert!(is_hint_strictly_older_than_entry(
            OriginalAirDateHint::YearMonth { year: 2024, month: 2 },
            make_civil_date(2024, 3, 31),
        ));
        assert!(!is_hint_strictly_older_than_entry(
            OriginalAirDateHint::Year { year: 2024 },
            make_civil_date(2025, 1, 2),
        ));
        assert!(is_hint_strictly_older_than_entry(
            OriginalAirDateHint::Year { year: 2024 },
            make_civil_date(2025, 2, 1),
        ));
        let ambig_2026 = OriginalAirDateHint::Ambiguous {
            year: 2026,
            mdy_month: 5,
            mdy_day: 3,
            dmy_month: 3,
            dmy_day: 5,
        };
        assert!(is_hint_strictly_older_than_entry(ambig_2026, make_civil_date(2026, 4, 10)));
        assert!(!is_hint_strictly_older_than_entry(ambig_2026, make_civil_date(2026, 5, 4)));
    }

    #[test]
    fn title_affixes_preserve_dated_updates_real_titles_ep_numbers_multi_segments_and_directors_cut()
     {
        // 1. Dated periodic updates must NOT match each other.
        let m24 = pod_entry("m24", "Market Briefing (May 2024 Update)", 0, Some(1_800));
        let m25 = pod_entry("m25", "Market Briefing (May 2025 Update)", 365, Some(1_800));
        let dated_res = detect_feed_rebroadcasts(
            &[m24, m25],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(dated_res.matches, Vec::new());

        // 2. Real titles after episode colon and year-end Best Of compilations must NOT become
        //    standalone rebroadcasts.
        let vault_ep = pod_entry("ep42", "Episode 42: The Vault", 0, Some(2_400));
        let best_of = pod_entry("bo25", "Best of 2025: Our Favorite Stories", 300, Some(3_600));
        let real_res = detect_feed_rebroadcasts(
            &[vault_ep, best_of],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(real_res.matches, Vec::new());
        assert_eq!(real_res.standalone, Vec::new());

        // 3. Multi-segment `#412: Encore: Topic | Show` and `(Director's Cut)` match cleanly.
        let orig = pod_entry("d1", "185: The Secret of Bridges | 99% Invisible", 0, Some(2_400));
        let rerun = pod_entry(
            "d2",
            "#412: Encore: The Secret of Bridges (Director's Cut) | 99% Invisible",
            500,
            Some(2_600),
        );
        let dir_res = detect_feed_rebroadcasts(
            &[orig, rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(dir_res.matches.len(), 1);
        assert!(dir_res.matches[0].has_updates);

        // 4. `Encore Episode 185 - Topic` preserves episode_number 185 to match `Episode 185`.
        let ep185 = pod_entry("e185", "Episode 185 - Urban Acoustics", 0, Some(2_400));
        let ep185_encore =
            pod_entry("e185-r", "Encore Episode 185 - Urban Acoustics", 400, Some(2_400));
        let ep_res = detect_feed_rebroadcasts(
            &[ep185, ep185_encore],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(ep_res.matches.len(), 1);
        assert!(ep_res.matches[0].reasons.iter().any(|r| r == "same_episode_number"));
    }

    #[test]
    fn indexes_short_acronyms_blocks_stopword_padded_single_words_and_sanitizes_nan_threshold() {
        // 1. 2-letter acronyms with differing stopwords (`AI & VR` vs `AI and VR`) must match.
        let ai1 = pod_entry("ai1", "AI & VR", 0, Some(2_400));
        let ai2 = pod_entry("ai2", "AI and VR", 120, Some(2_400));
        let ai_res = detect_feed_rebroadcasts(
            &[ai1, ai2],
            &HashSet::new(),
            RebroadcastMatchConfig { min_confidence: f64::NAN },
        );
        assert_eq!(ai_res.matches.len(), 1);

        // 2. Stopword-padded single-word titles (`Into the History` vs `About History`) must NOT
        //    satisfy exact_content.
        let h1 = pod_entry("h1", "Into the History", 0, Some(2_400));
        let h2 = pod_entry("h2", "About History", 120, Some(2_400));
        let h_res =
            detect_feed_rebroadcasts(&[h1, h2], &HashSet::new(), RebroadcastMatchConfig::default());
        assert_eq!(h_res.matches, Vec::new());
    }

    #[test]
    fn rejects_shared_transcripts_seasonal_boilerplate_and_template_titles() {
        let mut entries = Vec::new();
        let seasonal_promo = "Tickets for our autumn live tour are available now at example dot com slash tour join our supporters club for ad free episodes.";
        for i in 0..40 {
            let mut ep = pod_entry(
                &format!("ep-{i}"),
                &format!("Completely Distinct Guest Number {i}"),
                i * 7,
                Some(538),
            );
            ep.transcript_url = Some("https://show.example.org/transcripts".to_owned());
            let mut desc = format!(
                "In this episode our hosts interview historian number {i} about obscure medieval maritime trade routes across archipelago {i} and currency reform {i}."
            );
            if i < 10 {
                desc.push(' ');
                desc.push_str(seasonal_promo);
            }
            if (20..23).contains(&i) {
                desc.push_str(
                    " Special three week holiday merch giveaway enter code winter at checkout.",
                );
            }
            ep.summary = Some(desc);
            entries.push(ep);
        }

        let mut classic_absent = pod_entry(
            "classic-absent",
            "Classic Desert Island Discs - Jens Stoltenberg",
            400,
            Some(538),
        );
        classic_absent.summary = Some("Originally aired in 2019 with Jens Stoltenberg.".to_owned());
        entries.push(classic_absent);

        let res =
            detect_feed_rebroadcasts(&entries, &HashSet::new(), RebroadcastMatchConfig::default());
        assert_eq!(res.matches, Vec::new());
        assert_eq!(res.standalone.len(), 1);
        assert_eq!(res.standalone[0].entry_id, "classic-absent");
    }

    #[test]
    fn blocks_related_episodes_link_hubs_and_week_old_air_date_drift() {
        let mut e1 = pod_entry("e1", "Cycadology (RARE PLANT DRAMA)", 0, Some(3_400));
        e1.url = Some("https://ologies.example.org/cycadology".to_owned());
        let mut e2 = pod_entry("e2", "Xylology (LUMBER)", 10, Some(3_500));
        e2.url = Some("https://ologies.example.org/xylology".to_owned());
        let mut e3 = pod_entry("e3", "Dipterology (FLIES)", 20, Some(3_600));
        e3.url = Some("https://ologies.example.org/dipterology".to_owned());

        let mut encore_other = pod_entry("e4", "Mycology (MUSHROOMS) Encore", 400, Some(3_800));
        encore_other.url = Some("https://ologies.example.org/mycology-encore".to_owned());
        encore_other.summary = Some(
            "Related episodes: https://ologies.example.org/cycadology https://ologies.example.org/xylology https://ologies.example.org/dipterology"
                .to_owned(),
        );

        let ologies_res = detect_feed_rebroadcasts(
            &[e1, e2, e3, encore_other],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(ologies_res.matches, Vec::new());

        let orig_other = pod_entry("lk-1", "What to know about prostate cancer", 0, Some(1_380));
        let mut rerun_diff =
            pod_entry("lk-2", "How to cope if you are struggling to find a job", 365, Some(1_220));
        rerun_diff.summary = Some(
            "This episode originally aired on April 21, 2022. Job hunting advice for career transitions."
                .to_owned(),
        );
        let lk_res = detect_feed_rebroadcasts(
            &[orig_other, rerun_diff],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(lk_res.matches, Vec::new());
    }

    #[test]
    fn handles_dot_ep_numbers_repeat_tag_and_novel_update_cues() {
        let freako_orig =
            pod_entry("f1", "602. Is Screen Time as Poisonous as We Think?", 0, Some(2_429));
        let freako_upd =
            pod_entry("f2", "Is Screen Time as Poisonous as We Think? (Update)", 800, Some(2_450));
        let freako_res = detect_feed_rebroadcasts(
            &[freako_orig, freako_upd],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(freako_res.matches.len(), 1);
        assert!(freako_res.matches[0].has_updates);
        assert!(freako_res.matches[0].reasons.iter().any(|r| r == "exact_core_title"));

        let mut crim_orig = pod_entry("c1", "Holdout", 0, Some(2_400));
        crim_orig.summary = Some(
            "In 1992 a broadcast terrified television viewers across Britain, and what happened next became television legend."
                .to_owned(),
        );
        let mut crim_rerun = pod_entry("c2", "Holdout (Repeat)", 600, Some(2_405));
        crim_rerun.summary = Some(
            "In 1992 a broadcast terrified television viewers across Britain, and what happened next became television legend."
                .to_owned(),
        );
        let crim_res = detect_feed_rebroadcasts(
            &[crim_orig, crim_rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(crim_res.matches.len(), 1);
        assert!(!crim_res.matches[0].has_updates);
        assert!(crim_res.matches[0].reasons.iter().any(|r| r == "rebroadcast_cue"));
    }

    #[test]
    fn real_library_precision_guards_returning_guests_links_parts_dates_and_credits() {
        // 1. Returning guest with identical title and completely different show notes must NOT
        //    match at default min_confidence (e.g. Desert Island Discs / Pete Holmes).
        let mut g1 = pod_entry("g1", "Margaret Atwood", 0, Some(2_165));
        g1.summary = Some(
            "Sue Lawley welcomes Canadian novelist Margaret Atwood to discuss childhood in the northern forest, poetry, and her dystopian novels."
                .to_owned(),
        );
        let mut g2 = pod_entry("g2", "Margaret Atwood", 4_000, Some(3_221));
        g2.summary = Some(
            "Lauren Laverne interviews author Margaret Atwood about her latest memoir, climate activism, bird conservation, and eight new tracks."
                .to_owned(),
        );

        // 2. Encore linking to an UNRELATED earlier episode in show notes must NOT match it.
        let mut cycad = pod_entry("cycad", "Cycadology (RARE PLANT DRAMA)", 10, Some(3_491));
        cycad.url = Some("https://ologies.example.org/cycadology".to_owned());
        let mut myco = pod_entry("myco", "Mycology (MUSHROOMS) (Encore)", 300, Some(4_711));
        myco.summary = Some(
            "If you enjoyed mushrooms, also listen to https://ologies.example.org/cycadology."
                .to_owned(),
        );

        // 3. Plural part ranges, Spanish capitulo, trailing Roman numerals, and yearless dates.
        let p13 = pod_entry("k1", "CZM Rewind: Kissinger Parts 1-3", 0, Some(15_271));
        let p46 = pod_entry("k2", "CZM Rewind: Kissinger Parts 4-6", 2, Some(15_234));
        let cap1 = pod_entry("c1", "Club de Lectura: Soy XL CAPITULO 1", 0, Some(1_051));
        let cap2 = pod_entry("c2", "Club de Lectura: Soy XL CAPITULO 2", 7, Some(1_074));
        let rom2 = pod_entry("r2", "Oath Keepers Trial Update II", 0, Some(1_800));
        let rom3 = pod_entry("r3", "Oath Keepers Trial Update III", 6, Some(1_800));
        let d1 = pod_entry("d1", "Trials of the Administration, October 9th", 0, Some(2_400));
        let d2 = pod_entry("d2", "Trials of the Administration, October 16", 7, Some(2_400));

        // 4. DAW / ad-break chapters (`AD BREAK 1`, `AD BREAK 2`, `Hosts in`) ignored.
        let mut ch1 = pod_entry("ch1", "Behind the Scenes: Bureaucracy", 0, Some(1_684));
        ch1.chapter_titles = vec![
            "Marker 06".to_owned(),
            "Hosts in".to_owned(),
            "AD BREAK 1".to_owned(),
            "AD BREAK 2".to_owned(),
        ];
        let mut ch2 = pod_entry("ch2", "Poison Control History", 344, Some(2_164));
        ch2.chapter_titles = vec![
            "Marker 01".to_owned(),
            "Hosts in".to_owned(),
            "AD BREAK 1".to_owned(),
            "AD BREAK 2".to_owned(),
        ];

        // 5. Soft conversational update cue (`new interview`) must NOT turn two distinct news
        //    episodes into a rebroadcast match.
        let ai1 = pod_entry("ai1", "Is OpenAI Secretly Training GPT-5?", 0, Some(1_200));
        let mut ai2 = pod_entry("ai2", "OpenAI Is Officially Training GPT-5", 70, Some(1_800));
        ai2.summary = Some(
            "In this new interview with industry analysts we cover fresh GPT-5 compute rumors."
                .to_owned(),
        );

        // 6. BBC broadcast-channel credit without a date must NOT emit a standalone rerun cue.
        let mut bbc = pod_entry("bbc", "WS MoreOrLess: Princess Charlotte", 0, Some(600));
        bbc.summary = Some(
            "Checking newspaper estimates about royal babies. This programme was first broadcast on the BBC World Service."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[
                g1, g2, cycad, myco, p13, p46, cap1, cap2, rom2, rom3, d1, d2, ch1, ch2, ai1, ai2,
                bbc,
            ],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches, Vec::new());
        // Only `myco` (explicit Encore) should appear in standalone — NOT `bbc`.
        assert_eq!(res.standalone.len(), 1);
        assert_eq!(res.standalone[0].entry_id, "myco");
    }

    #[test]
    fn guards_numbered_series_annual_recaps_backward_ep_numbers_and_daily_air_date_neighbors() {
        let par1 = pod_entry("par1", "Pariah No. 1", 0, Some(1_800));
        let par2 = pod_entry("par2", "Pariah No. 2", 14, Some(1_800));
        let yr21 =
            pod_entry("yr21", "Sake Revolution 2021 Recap: Our Year in Sake", 0, Some(2_400));
        let yr22 =
            pod_entry("yr22", "Sake Revolution 2022 Recap: Our Year in Sake", 365, Some(2_400));
        let mk4 = pod_entry("mk4", "Moshe Kasher #4", 0, Some(5_000));
        let mk2 = pod_entry("mk2", "Moshe Kasher #2 (Re-Release)", 500, Some(5_000));
        let mut ind_other = pod_entry("ind1", "Why is everyone buying gold?", 0, Some(600));
        ind_other.summary = Some(
            "Central banks and retail buyers have surged into gold bullion markets across Asia and Europe."
                .to_owned(),
        );
        let mut ind_encore = pod_entry(
            "ind2",
            "Why Americans don't want to move for jobs anymore (Encore)",
            90,
            Some(605),
        );
        ind_encore.summary = Some(
            "Originally aired April 16, 2022. Housing lock-in and remote work reduced interstate job migration."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[par1, par2, yr21, yr22, mk4, mk2, ind_other, ind_encore],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches, Vec::new());
        let solo_ids: Vec<&str> = res.standalone.iter().map(|s| s.entry_id.as_str()).collect();
        assert_eq!(solo_ids, vec!["ind2", "mk2"]);

        // Deluxe Edition tag must strip and flag updates; renumbered leading `No. 15` vs `No. 48`
        // with shared audio URL must NOT be hard-vetoed; `"No, I ..."` must not parse as part 1.
        let deluxe_orig = pod_entry("dlx1", "The Curb Cut Effect", 0, Some(2_400));
        let deluxe_new =
            pod_entry("dlx2", "The Curb Cut Effect (Deluxe Edition)", 400, Some(2_900));
        let mut no15 = pod_entry("no15", "No. 15 - The Architecture of Bridges", 0, Some(2_400));
        no15.audio_url = Some("https://cdn.example.org/bridges.mp3".to_owned());
        let mut no48 =
            pod_entry("no48", "No. 48 - The Architecture of Bridges (Encore)", 300, Some(2_400));
        no48.audio_url = Some("https://cdn.example.org/bridges.mp3".to_owned());
        assert_eq!(extract_extended_part_marker("no, i don't think so"), None);
        assert_eq!(extract_extended_part_marker("episode no. 15 - topic"), None);
        assert_eq!(extract_extended_part_marker("pariah no. 2"), Some((2, 2)));

        let ok_res = detect_feed_rebroadcasts(
            &[deluxe_orig, deluxe_new, no15, no48],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(ok_res.matches.len(), 2);
        let dlx_m = ok_res.matches.iter().find(|m| m.rebroadcast_id == "dlx2").unwrap();
        assert!(dlx_m.has_updates);
        assert!(
            ok_res.matches.iter().any(|m| m.original_id == "no15" && m.rebroadcast_id == "no48")
        );
    }

    #[test]
    fn real_library_recall_catches_retitled_air_date_and_renumbered_guest_dropped_reruns() {
        // 1. Retitled Life Kit rerun with exact original air date + 2 shared topic tokens on a
        //    long rewritten title (`min_overlap < 0.50` but `>= 0.25`).
        let mut lk_orig = pod_entry(
            "lk-orig",
            "Can't decide on a Halloween costume? These 5 questions can help",
            0,
            Some(1_200),
        );
        lk_orig.published_at_secs = Some(1_697_544_000); // 2023-10-17T12:00:00Z
        lk_orig.created_at_secs = 1_697_544_000;
        let mut lk_rerun = pod_entry(
            "lk-rerun",
            "How to DIY a clever (and low-budget) Halloween costume",
            1_100,
            Some(1_210),
        );
        lk_rerun.published_at_secs = Some(1_793_016_000); // 2026-10-26T12:00:00Z
        lk_rerun.created_at_secs = 1_793_016_000;
        lk_rerun.summary = Some(
            "Sophie Strauss shares tips. This episode originally aired on Oct 17, 2023.".to_owned(),
        );

        // 2. Renumbered `(rebroadcast)` where guest name was dropped (`ep 249` vs `ep 222`).
        let mut y_orig =
            pod_entry("y-orig", "222 - The Power of Surprise - Michael Rousell", 0, Some(3_000));
        y_orig.summary = Some(
            "Author Michael Rousell explains the neuroscience of surprise, human memory, brain structure, and emotional learning."
                .to_owned(),
        );
        let mut y_rerun =
            pod_entry("y-rerun", "249 - The Power of Surprise (rebroadcast)", 362, Some(3_020));
        y_rerun.summary = Some(
            "In this episode author Michael Rousell explores the neuroscience of surprise, human memory, brain structure, and learning."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[lk_orig, lk_rerun, y_orig, y_rerun],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches.len(), 2);
        assert!(
            res.matches
                .iter()
                .any(|m| m.original_id == "lk-orig" && m.rebroadcast_id == "lk-rerun")
        );
        assert!(
            res.matches.iter().any(|m| m.original_id == "y-orig" && m.rebroadcast_id == "y-rerun")
        );
    }

    #[test]
    fn standalone_recall_and_false_cue_guards_handle_short_titles_exact_day_bare_suffix_and_books()
    {
        // 1. Short 1-word corroborated title (`Criminal`: `Cecilia` with air-date year + cue).
        let mut cec_orig = pod_entry("cec1", "Cecilia", 0, Some(2_041));
        cec_orig.published_at_secs = Some(1_558_700_000); // 2019-05-24
        cec_orig.created_at_secs = 1_558_700_000;
        cec_orig.summary = Some(
            "When Cecilia Gentili was growing up in Argentina she felt different from everyone around her."
                .to_owned(),
        );
        let mut cec_rerun = pod_entry("cec2", "Cecilia", 2_485, Some(2_125));
        cec_rerun.published_at_secs = Some(1_773_400_000); // 2026-03-13
        cec_rerun.created_at_secs = 1_773_400_000;
        cec_rerun.summary = Some(
            "When Cecilia Gentili was growing up in Argentina she felt different. This episode was originally released in 2019."
                .to_owned(),
        );

        // 2. Single-word renumbered guest-dropped rerun (`030 - Practice - David Epstein` ->
        //    `132 - Practice (rebroadcast)`).
        let mut prac_orig = pod_entry("p1", "030 - Practice - David Epstein", 0, Some(3_000));
        prac_orig.summary = Some(
            "David Epstein explores deliberate practice, sports science, cognitive mastery, violin performance, and genetic talent."
                .to_owned(),
        );
        let mut prac_rerun = pod_entry("p2", "132 - Practice (rebroadcast)", 1_400, Some(3_010));
        prac_rerun.summary = Some(
            "David Epstein explores deliberate practice, sports science, cognitive mastery, violin performance, and genetic talent."
                .to_owned(),
        );

        // 3. Exact-day heavily retitled rerun (unique episode published on 2024-12-09 + stem match).
        let mut lk_orig =
            pod_entry("lk1", "How to thrive, not just survive in winter", 0, Some(1_406));
        lk_orig.published_at_secs = Some(1_733_745_600); // 2024-12-09
        lk_orig.created_at_secs = 1_733_745_600;
        let mut lk_rerun =
            pod_entry("lk2", "How to actually look forward to winter", 350, Some(1_377));
        lk_rerun.published_at_secs = Some(1_763_985_600); // 2025-11-24
        lk_rerun.created_at_secs = 1_763_985_600;
        lk_rerun.summary = Some(
            "Psychologist Kari Leibowitz explains mindset shifts. This episode was originally published on December 9, 2024."
                .to_owned(),
        );

        // 4. Bare trailing `Re-Release` without parens.
        let mut kb_orig = pod_entry("kb1", "Kevin Barnett", 0, Some(5_700));
        kb_orig.summary = Some("Kevin Barnett makes it weird!".to_owned());
        let mut kb_rerun = pod_entry("kb2", "Kevin Barnett Re-Release", 938, Some(5_720));
        kb_rerun.summary =
            Some("In memory of Kevin Barnett, we are re-releasing his episode.".to_owned());

        // 5. Adjacent-day (1-day-off) episode sharing only a generic word (`"season"`) must NOT
        //    match when the hinted exact date (`2023-10-31`) is missing from the DB.
        let mut soup = pod_entry(
            "soup1",
            "It's soup season! Get cooking with these tips from Sohla El-Waylly",
            0,
            Some(1_109),
        );
        soup.published_at_secs = Some(1_698_649_259); // 2023-10-30
        soup.created_at_secs = 1_698_649_259;
        soup.summary =
            Some("Learn how to season broth, saute aromatics, and make hearty soups.".to_owned());
        let mut open_enr = pod_entry(
            "enr1",
            "It's open enrollment season. Here's how to make the best decision for you",
            1_071,
            Some(982),
        );
        open_enr.published_at_secs = Some(1_791_270_001); // 2026-10-06
        open_enr.created_at_secs = 1_791_270_001;
        open_enr.summary = Some(
            "Compare deductibles, premiums, and health insurance plans. This episode was originally published on October 31, 2023."
                .to_owned(),
        );

        // 6. Non-rebroadcast book mention & inline erratum must NOT produce standalone cues.
        let mut book_ep =
            pod_entry("book1", "Ideological Exclusions with Julia Kraut", 500, Some(3_100));
        book_ep.summary = Some(
            "On today's episode, Julia Kraut joins us to talk about that book, originally published in 2020, and immigration law."
                .to_owned(),
        );
        let mut erratum_ep = pod_entry("err1", "The Malone Interview", 600, Some(2_600));
        erratum_ep.summary = Some(
            "UPDATE 2/11/22: When we first published this episode, we said one case instead of two."
                .to_owned(),
        );

        let res = detect_feed_rebroadcasts(
            &[
                cec_orig, cec_rerun, prac_orig, prac_rerun, lk_orig, lk_rerun, kb_orig, kb_rerun,
                soup, open_enr, book_ep, erratum_ep,
            ],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(res.matches.len(), 4, "matches={:?}", res.matches);
        assert!(res.matches.iter().any(|m| m.original_id == "cec1" && m.rebroadcast_id == "cec2"));
        assert!(res.matches.iter().any(|m| m.original_id == "p1" && m.rebroadcast_id == "p2"));
        assert!(res.matches.iter().any(|m| m.original_id == "lk1" && m.rebroadcast_id == "lk2"));
        assert!(res.matches.iter().any(|m| m.original_id == "kb1" && m.rebroadcast_id == "kb2"));
        let solo_ids: Vec<&str> = res.standalone.iter().map(|s| s.entry_id.as_str()).collect();
        assert_eq!(
            solo_ids,
            vec!["enr1"],
            "only missing-original open enrollment episode should emit a standalone cue"
        );
    }

    #[test]
    fn bare_suffix_before_show_segment_stopword_titles_and_broadcast_erratum_guards() {
        // Trailing bare suffix before trailing show segment (`Topic Re-Release | Show Name`),
        // non-stripping of stopword-only titles (`The Rebroadcast` / `A Rerun`), and
        // `originally broadcast` inline erratum guard.
        let mut pipe_orig =
            pod_entry("pipe1", "Kevin Barnett | You Made It Weird", 10, Some(3_000));
        pipe_orig.feed_title = "You Made It Weird".to_owned();
        pipe_orig.summary = Some("Pete talks with Kevin Barnett about comedy and life.".to_owned());
        let mut pipe_rerun =
            pod_entry("pipe2", "Kevin Barnett Re-Release | You Made It Weird", 400, Some(3_000));
        pipe_rerun.feed_title = "You Made It Weird".to_owned();
        pipe_rerun.summary =
            Some("Pete talks with Kevin Barnett about comedy and life.".to_owned());
        let literal_title_1 = pod_entry("lit1", "The Rebroadcast", 100, Some(1_800));
        let literal_title_2 = pod_entry("lit2", "A Rerun", 120, Some(1_800));
        let mut erratum_broadcast = pod_entry("err2", "Historical Review", 200, Some(2_400));
        erratum_broadcast.summary = Some(
            "Correction: when this segment was originally broadcast, we misstated the date of the treaty."
                .to_owned(),
        );
        let edge_res = detect_feed_rebroadcasts(
            &[pipe_orig, pipe_rerun, literal_title_1, literal_title_2, erratum_broadcast],
            &HashSet::new(),
            RebroadcastMatchConfig::default(),
        );
        assert_eq!(edge_res.matches.len(), 1);
        assert_eq!(edge_res.matches[0].original_id, "pipe1");
        assert_eq!(edge_res.matches[0].rebroadcast_id, "pipe2");
        assert!(
            edge_res.standalone.is_empty(),
            "stopword-only titles and broadcast errata must not emit standalone cues: {:?}",
            edge_res.standalone
        );
    }
}
