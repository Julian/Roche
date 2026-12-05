use std::{
    collections::{BTreeSet, HashMap, HashSet},
    future::Future,
    pin::Pin,
    time::Duration,
};

use roche_core::identity_norm::{
    fold_latin_diacritics_lowercase, is_valid_musicbrainz_uuid, normalize_isrc,
    strip_album_edition_suffix,
};
use serde_json::Value;
use url::Url;

use super::{normalize_artist_tokens, spotify::MAX_SPOTIFY_HTML_BYTES, strip_leading_the};
use crate::content::{HttpFetchError, SafeHttpClient};

pub const MUSICBRAINZ_USER_AGENT: &str =
    concat!("Roche/", env!("CARGO_PKG_VERSION"), " (https://github.com/grayvines/roche)");

/// Maximum duration divergence (15 seconds) allowed when confirming a canonical recording match.
///
/// Accommodates minor silence/fade-out differences between studio masters, compilations, and
/// remasters while rejecting unmarked radio edits, single cuts, and extended mixes.
pub const MAX_CANONICAL_DURATION_DIFF_MS: u64 = 15_000;

const MAX_API_JSON_BYTES: usize = 512 * 1024;
const MAX_REMASTER_HOPS: usize = 5;
const MAX_FETCH_RETRIES: usize = 1;
const DEFAULT_MB_MIN_INTERVAL: Duration = Duration::from_millis(1_100);
const DEFAULT_DEEZER_MIN_INTERVAL: Duration = Duration::from_millis(120);
const DEFAULT_RETRY_BACKOFF: Duration = Duration::from_millis(1_000);

const REMASTER_KEYWORDS: [&str; 4] = ["remaster", "remastered", "remasters", "remastering"];

const REMASTER_CLAUSE_ALLOWED_WORDS: [&str; 15] = [
    "remaster",
    "remastered",
    "remasters",
    "remastering",
    "digital",
    "digitally",
    "hd",
    "hi",
    "res",
    "stereo",
    "in",
    "anniversary",
    "edition",
    "deluxe",
    "version",
];

const FEATURE_DASH_PREFIXES: [&str; 5] = ["feat.", "feat ", "ft.", "ft ", "featuring "];
const FEATURE_BRACKET_EXTRA_PREFIXES: [&str; 1] = ["with "];

/// Typed fetch error distinguishing definitive 404 misses from retryable upstream/network errors.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CanonicalFetchError {
    NotFound,
    Retryable,
    Failed,
}

/// Async JSON fetcher used by [`CanonicalSongResolver`] with status-aware error classification.
pub trait CanonicalJsonFetcher: Send + Sync {
    fn fetch_json_text<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>>;
}

impl CanonicalJsonFetcher for SafeHttpClient {
    fn fetch_json_text<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>> {
        Box::pin(async move {
            match self.fetch_text(url, max_bytes).await {
                Ok(text) => Ok(text),
                Err(HttpFetchError::HttpStatus { status })
                    if status == reqwest::StatusCode::NOT_FOUND =>
                {
                    Err(CanonicalFetchError::NotFound)
                }
                Err(err) if err.is_retryable() => Err(CanonicalFetchError::Retryable),
                Err(_) => Err(CanonicalFetchError::Failed),
            }
        })
    }
}

#[derive(Debug, Clone)]
pub struct SongLookupQuery<'a> {
    pub title: &'a str,
    pub primary_artist: Option<&'a str>,
    pub album_titles: &'a [String],
    pub duration_ms: Option<u64>,
    pub existing_mbids: &'a [String],
    pub existing_isrcs: &'a [String],
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedCanonicalRecording {
    pub canonical_mbid: Option<String>,
    pub remaster_hop_count: usize,
    pub isrcs: Vec<String>,
    pub mb_length_ms: Option<u64>,
    pub mb_title: Option<String>,
}

#[derive(Debug, Clone)]
struct DeezerTrackRecord {
    title: String,
    artist: String,
    album_title: Option<String>,
    duration_ms: Option<u64>,
    isrc: String,
}

#[derive(Debug, Clone, Default)]
pub struct DeezerLookupResult {
    /// Single unambiguous canonical ISRC confirmed by Deezer.
    pub confirmed_isrc: Option<String>,
    /// Candidate compatible ISRCs returned when Deezer has multiple releases (e.g. standard +
    /// deluxe remaster) to check for convergence in `MusicBrainz`.
    pub candidate_isrcs: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct SpotifyTrackMeta {
    pub duration_ms: Option<u64>,
    pub release_year: Option<i32>,
}

#[derive(Debug, Clone)]
struct MbRecordingRecord {
    id: String,
    title: String,
    artist_credit: Option<String>,
    disambiguation: Option<String>,
    length_ms: Option<u64>,
    isrcs: Vec<String>,
    remaster_of_ids: Vec<String>,
    is_video: bool,
    official_release_count: Option<usize>,
}

/// Strips trailing explicit remaster qualifiers from a song title while strictly preserving
/// distinct recordings such as live, acoustic, remix, radio edit, mono, demo, or re-recordings.
///
/// Handles both bracketed/parenthesized suffixes (`"Heroes (2017 Remaster)"`,
/// `"Come Together (2009 Stereo Remaster)"`) and Spotify-style dash suffixes
/// (`"Come Together - Remastered 2009"`).
#[must_use]
pub fn strip_song_remaster_suffix(title: &str) -> String {
    let mut cur = title.trim();
    loop {
        if let Some((prefix, inner)) = split_trailing_bracketed_clause(cur)
            && is_pure_remaster_clause(inner)
        {
            cur = prefix;
            continue;
        }
        if let Some((prefix, suffix)) = split_trailing_dash_clause(cur)
            && is_pure_remaster_clause(suffix)
        {
            cur = prefix;
            continue;
        }
        break;
    }
    cur.to_owned()
}

/// Returns `true` when `title` has a trailing explicit remaster suffix that can be stripped.
#[must_use]
pub fn has_song_remaster_suffix(title: &str) -> bool {
    strip_song_remaster_suffix(title).len() < title.trim().len()
}

/// Returns `true` when `title` carries a trailing benign edition qualifier.
///
/// Matches tags such as `(Album Version)`, `(LP Version)`, `(Explicit)`, or `(Clean)`,
/// excluding featured-artist annotations and explicit remaster suffixes.
#[must_use]
pub fn has_benign_edition_suffix(title: &str) -> bool {
    strip_song_candidate_suffixes_info(title).1
}

/// Produces a normalized `(primary_artist, base_title)` key used ONLY for grouping *candidate*
/// duplicate songs prior to strict canonical Deezer/`MusicBrainz`/ISRC resolution.
#[must_use]
pub fn normalize_song_candidate_key(artist: &str, title: &str) -> Option<(String, String)> {
    let artist_norm = normalize_artist_component(artist);
    let stripped = strip_song_candidate_suffixes(title);
    let title_norm = normalize_candidate_text(&stripped);
    (!artist_norm.is_empty() && !title_norm.is_empty()).then_some((artist_norm, title_norm))
}

/// Produces an exact normalized `(sorted_creators, exact_title)` key without stripping remaster or
/// version suffixes, used for the exact title + exact millisecond duration fallback when upstream
/// canonical APIs return no match.
#[must_use]
pub fn normalize_exact_song_key(creators: &[String], title: &str) -> Option<(Vec<String>, String)> {
    let mut norm_creators: Vec<String> =
        creators.iter().map(|c| normalize_candidate_text(c)).filter(|c| !c.is_empty()).collect();
    norm_creators.sort();
    norm_creators.dedup();
    let norm_title = normalize_candidate_text(title);
    (!norm_creators.is_empty() && !norm_title.is_empty()).then_some((norm_creators, norm_title))
}

/// Extracts distinct-recording version markers (live, acoustic, remix, radio edit, demo,
/// instrumental, acappella, mono, re-recording, extended, speed edit) from qualifier clauses of a
/// song title (`(...)`, `[...]`, or after ` - ` / ` – ` / ` — `) and optionally from a
/// `MusicBrainz` `disambiguation`.
///
/// Ignoring the main title avoids false positives on songs like `"Live Forever"` or `"Radio Ga Ga"`.
/// Studio mix descriptions such as `"original studio mix"` or `"2015 stereo mix"` are NOT flagged
/// as remixes.
#[must_use]
pub fn song_version_markers(title: &str, disambiguation: Option<&str>) -> BTreeSet<&'static str> {
    let mut markers = BTreeSet::new();
    for clause in extract_title_qualifier_clauses(title) {
        collect_version_markers_from_clause(&clause, &mut markers);
    }
    if let Some(disambig) = disambiguation.map(str::trim).filter(|s| !s.is_empty()) {
        collect_version_markers_from_clause(disambig, &mut markers);
    }
    markers
}

/// Returns `true` when both durations are absent/missing on at least one side, or within
/// [`MAX_CANONICAL_DURATION_DIFF_MS`].
#[must_use]
pub const fn durations_compatible(a_ms: Option<u64>, b_ms: Option<u64>) -> bool {
    match (a_ms, b_ms) {
        (Some(a), Some(b)) if a > 0 && b > 0 => a.abs_diff(b) <= MAX_CANONICAL_DURATION_DIFF_MS,
        _ => true,
    }
}

/// Returns `true` when an upstream artist credit matches the expected artist without false
/// partial-word matches (e.g. `"Bush"` vs `"Kate Bush"` or `"The Who"` vs `"The Guess Who"`).
#[must_use]
pub fn artists_compatible(expected_artist: &str, returned_artist: &str) -> bool {
    let exp_full = normalize_artist_component(expected_artist);
    let ret_full = normalize_artist_component(returned_artist);
    if exp_full.is_empty() || ret_full.is_empty() {
        return false;
    }
    if exp_full == ret_full {
        return true;
    }
    let exp_parts = split_artist_collaborators(expected_artist);
    let ret_parts = split_artist_collaborators(returned_artist);
    if exp_parts.is_empty() || ret_parts.is_empty() {
        return false;
    }
    if exp_parts[0] == ret_parts[0] {
        return true;
    }
    if exp_parts.len() == 1 && ret_parts.len() > 1 && ret_parts.contains(&exp_parts[0]) {
        return true;
    }
    ret_parts.len() == 1 && exp_parts.len() > 1 && exp_parts.contains(&ret_parts[0])
}

/// Returns `true` when an upstream recording title matches the queried song title after stripping
/// explicit remaster suffixes, trailing featured-artist annotations, and benign edition tags.
#[must_use]
pub fn titles_compatible(query_title: &str, mb_title: &str) -> bool {
    let q_norm = normalize_title_for_match(query_title);
    let mb_norm = normalize_title_for_match(mb_title);
    !q_norm.is_empty() && q_norm == mb_norm
}

fn normalize_artist_component(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw);
    let with_and = folded.replace('&', " and ");
    let norm = normalize_artist_tokens(&with_and);
    strip_leading_the(&norm).to_owned()
}

fn split_artist_collaborators(raw: &str) -> Vec<String> {
    let mut normalized = format!(" {} ", normalize_candidate_text(raw));
    for sep in [
        " featuring ",
        " feat. ",
        " feat ",
        " ft. ",
        " ft ",
        " with ",
        " & ",
        " and ",
        " x ",
        ", ",
        "; ",
        " / ",
        " + ",
    ] {
        normalized = normalized.replace(sep, "\0");
    }
    normalized.split('\0').map(normalize_artist_component).filter(|s| !s.is_empty()).collect()
}

fn strip_song_candidate_suffixes_info(title: &str) -> (&str, bool) {
    let mut cur = title.trim();
    let mut stripped_benign_edition = false;
    loop {
        if let Some((prefix, inner)) = split_trailing_bracketed_clause(cur) {
            if is_pure_remaster_clause(inner) || is_feature_clause(inner, true) {
                cur = prefix;
                continue;
            }
            if is_benign_edition_clause(inner) {
                cur = prefix;
                stripped_benign_edition = true;
                continue;
            }
        }
        if let Some((prefix, suffix)) = split_trailing_dash_clause(cur) {
            if is_pure_remaster_clause(suffix) || is_feature_clause(suffix, false) {
                cur = prefix;
                continue;
            }
            if is_benign_edition_clause(suffix) {
                cur = prefix;
                stripped_benign_edition = true;
                continue;
            }
        }
        break;
    }
    (cur, stripped_benign_edition)
}

fn strip_song_candidate_suffixes(title: &str) -> String {
    strip_song_candidate_suffixes_info(title).0.to_owned()
}

fn is_feature_clause(clause: &str, allow_with: bool) -> bool {
    let trimmed = clause.trim();
    if !allow_with && trimmed.chars().any(|c| matches!(c, '(' | ')' | '[' | ']')) {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    let rest = FEATURE_DASH_PREFIXES.iter().find_map(|p| lower.strip_prefix(p)).or_else(|| {
        allow_with
            .then(|| FEATURE_BRACKET_EXTRA_PREFIXES.iter().find_map(|p| lower.strip_prefix(p)))
            .flatten()
    });
    let Some(after_prefix) = rest else {
        return false;
    };
    if after_prefix.trim().is_empty() {
        return false;
    }
    let mut markers = BTreeSet::new();
    collect_version_markers_from_clause(trimmed, &mut markers);
    markers.is_empty()
}

/// Matches benign edition suffixes such as `(Album Version)`, `(LP Version)`, `(Explicit)`, and
/// `(Clean)`.
///
/// Explicit/clean variants are intentionally treated as benign edition tags for Roche's catalog
/// model: when canonical ISRC/`MusicBrainz` resolution matches them, they unify into one song
/// entry while `preferred_spotify_uri` opens the user's most-played version.
fn is_benign_edition_clause(clause: &str) -> bool {
    let norm = clause
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .map(str::to_ascii_lowercase)
        .collect::<Vec<_>>()
        .join(" ");
    matches!(
        norm.as_str(),
        "album version"
            | "lp version"
            | "explicit"
            | "explicit version"
            | "clean"
            | "clean version"
    )
}

fn normalize_title_for_match(raw: &str) -> String {
    let stripped = strip_song_candidate_suffixes(raw);
    let base = normalize_candidate_text(&stripped).replace(['\'', '"'], "");
    base.split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
}

fn normalize_exact_album_title_for_match(raw: &str) -> String {
    normalize_candidate_text(raw)
        .replace(['\'', '"'], "")
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
}

fn normalize_album_title_for_match(raw: &str) -> String {
    let stripped = strip_album_edition_suffix(raw);
    normalize_exact_album_title_for_match(&stripped)
}

fn extract_remaster_year(title: &str) -> Option<u16> {
    if !has_song_remaster_suffix(title) {
        return None;
    }
    for clause in extract_title_qualifier_clauses(title) {
        if !is_pure_remaster_clause(&clause) {
            continue;
        }
        for token in clause.split(|c: char| !c.is_alphanumeric()) {
            if is_four_digit_year(token)
                && let Ok(yr) = token.parse::<u16>()
            {
                return Some(yr);
            }
        }
    }
    None
}

fn is_pure_remaster_clause(clause: &str) -> bool {
    let tokens: Vec<String> = clause
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .map(str::to_ascii_lowercase)
        .collect();
    if tokens.is_empty() {
        return false;
    }
    let has_remaster = tokens.iter().any(|t| REMASTER_KEYWORDS.contains(&t.as_str()));
    if !has_remaster {
        return false;
    }
    tokens.iter().all(|t| {
        REMASTER_CLAUSE_ALLOWED_WORDS.contains(&t.as_str())
            || is_four_digit_year(t)
            || is_ordinal_number(t)
    })
}

fn is_four_digit_year(token: &str) -> bool {
    token.len() == 4
        && token.bytes().all(|b| b.is_ascii_digit())
        && token.parse::<u16>().is_ok_and(|yr| (1900..=2100).contains(&yr))
}

fn is_ordinal_number(token: &str) -> bool {
    let Some(num_part) = token
        .strip_suffix("st")
        .or_else(|| token.strip_suffix("nd"))
        .or_else(|| token.strip_suffix("rd"))
        .or_else(|| token.strip_suffix("th"))
    else {
        return false;
    };
    !num_part.is_empty() && num_part.len() <= 3 && num_part.bytes().all(|b| b.is_ascii_digit())
}

fn split_trailing_bracketed_clause(cur: &str) -> Option<(&str, &str)> {
    let last_ch = cur.chars().last()?;
    let open_ch = match last_ch {
        ')' => '(',
        ']' => '[',
        _ => return None,
    };
    let without_close = &cur[..cur.len() - last_ch.len_utf8()];
    let open_idx = without_close.rfind(open_ch)?;
    let inner = &without_close[open_idx + open_ch.len_utf8()..];
    if inner.chars().any(|c| matches!(c, '(' | ')' | '[' | ']')) {
        return None;
    }
    let prefix = without_close[..open_idx].trim_end();
    (!prefix.is_empty()).then_some((prefix, inner.trim()))
}

fn split_trailing_dash_clause(cur: &str) -> Option<(&str, &str)> {
    [" - ", " – ", " — "]
        .into_iter()
        .filter_map(|sep| {
            let idx = cur.rfind(sep)?;
            let prefix = cur[..idx].trim_end();
            let suffix = cur[idx + sep.len()..].trim();
            (!prefix.is_empty() && !suffix.is_empty()).then_some((idx, prefix, suffix))
        })
        .max_by_key(|(idx, _, _)| *idx)
        .map(|(_, prefix, suffix)| (prefix, suffix))
}

fn normalize_candidate_text(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw.trim());
    let mut out = String::with_capacity(folded.len());
    let mut prev_space = true;
    for ch in folded.chars() {
        let mapped = match ch {
            '\u{2018}' | '\u{2019}' | '\u{2032}' => '\'',
            '\u{201C}' | '\u{201D}' => '"',
            '\u{2013}' | '\u{2014}' => '-',
            c => c,
        };
        if mapped.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(mapped);
            prev_space = false;
        }
    }
    if out.ends_with(' ') {
        out.pop();
    }
    out
}

fn extract_title_qualifier_clauses(title: &str) -> Vec<String> {
    let mut clauses = Vec::new();
    let mut depth_paren = 0usize;
    let mut depth_bracket = 0usize;
    let mut start_idx: Option<usize> = None;

    for (idx, ch) in title.char_indices() {
        match ch {
            '(' => {
                if depth_paren == 0 && depth_bracket == 0 {
                    start_idx = Some(idx + ch.len_utf8());
                }
                depth_paren += 1;
            }
            ')' if depth_paren > 0 => {
                depth_paren -= 1;
                if depth_paren == 0
                    && depth_bracket == 0
                    && let Some(s) = start_idx.take()
                {
                    let inner = title[s..idx].trim();
                    if !inner.is_empty() {
                        clauses.push(inner.to_owned());
                    }
                }
            }
            '[' => {
                if depth_paren == 0 && depth_bracket == 0 {
                    start_idx = Some(idx + ch.len_utf8());
                }
                depth_bracket += 1;
            }
            ']' if depth_bracket > 0 => {
                depth_bracket -= 1;
                if depth_paren == 0
                    && depth_bracket == 0
                    && let Some(s) = start_idx.take()
                {
                    let inner = title[s..idx].trim();
                    if !inner.is_empty() {
                        clauses.push(inner.to_owned());
                    }
                }
            }
            _ => {}
        }
    }

    for sep in [" - ", " – ", " — "] {
        if let Some((_, rest)) = title.split_once(sep) {
            for part in rest.split(sep) {
                let trimmed = part.trim();
                if !trimmed.is_empty() {
                    clauses.push(trimmed.to_owned());
                }
            }
        }
    }

    clauses
}

fn collect_version_markers_from_clause(clause: &str, out: &mut BTreeSet<&'static str>) {
    let lower_norm = normalize_candidate_text(clause);
    let tokens: Vec<&str> =
        lower_norm.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty()).collect();
    if tokens.is_empty() {
        return;
    }

    if lower_norm.contains("taylor's version")
        || lower_norm.contains("taylors version")
        || lower_norm.contains("re-record")
        || lower_norm.contains("re recorded")
        || lower_norm.contains("re recording")
        || tokens.iter().any(|t| matches!(*t, "rerecorded" | "rerecording" | "reimagined"))
    {
        out.insert("rerecording");
    }
    if lower_norm.contains("a cappella")
        || lower_norm.contains("a capella")
        || lower_norm.contains("acappella")
    {
        out.insert("acappella");
    }
    if lower_norm.contains("backing track") {
        out.insert("instrumental");
    }
    if lower_norm.contains("sped up") || tokens.contains(&"slowed") || tokens.contains(&"nightcore")
    {
        out.insert("speed_edit");
    }
    if lower_norm.contains("club mix")
        || lower_norm.contains("dub mix")
        || lower_norm.contains("dance mix")
        || lower_norm.contains("extended mix")
        || lower_norm.contains("alternate mix")
        || lower_norm.contains("alternative mix")
        || lower_norm.contains("rough mix")
        || lower_norm.contains("5.1 mix")
        || lower_norm.contains("atmos mix")
        || lower_norm.contains("surround mix")
    {
        out.insert("remix");
    }
    if lower_norm.contains("single version")
        || lower_norm.contains("single edit")
        || lower_norm.contains("single mix")
        || lower_norm.contains("7 inch")
        || lower_norm.contains("7\"")
        || lower_norm.contains("short version")
        || lower_norm.contains("short edit")
        || lower_norm.contains("radio edit")
        || lower_norm.contains("radio version")
        || lower_norm.contains("radio mix")
    {
        out.insert("radio_edit");
    }
    if lower_norm.contains("12 inch")
        || lower_norm.contains("12\"")
        || lower_norm.contains("long version")
        || lower_norm.contains("full length")
    {
        out.insert("extended");
    }

    for &tok in &tokens {
        match tok {
            "live" | "concert" | "session" | "sessions" => {
                out.insert("live");
            }
            "acoustic" | "unplugged" | "stripped" => {
                out.insert("acoustic");
            }
            "remix" | "remixed" | "dub" | "club" | "mashup" | "bootleg" | "rework" | "reworked"
            | "vip" => {
                out.insert("remix");
            }
            "radio" | "edit" | "edited" => {
                out.insert("radio_edit");
            }
            "demo" | "demos" | "rough" | "rehearsal" | "outtake" | "alternate" | "alternative"
            | "take" => {
                out.insert("demo");
            }
            "instrumental" | "karaoke" => {
                out.insert("instrumental");
            }
            "acapella" | "cappella" | "capella" => {
                out.insert("acappella");
            }
            "mono" => {
                out.insert("mono");
            }
            "extended" | "maxi" => {
                out.insert("extended");
            }
            _ => {}
        }
    }
}

/// Canonical song resolver backed by Deezer Search (fast ISRC lookup, ~8 req/sec) and
/// `MusicBrainz` Recording/ISRC WS/2 (canonical recording MBID + `remaster` graph, 1 req/sec).
pub struct CanonicalSongResolver<F> {
    fetcher: F,
    mb_min_interval: Duration,
    deezer_min_interval: Duration,
    retry_backoff: Duration,
    last_mb_request: Option<tokio::time::Instant>,
    last_deezer_request: Option<tokio::time::Instant>,
    last_spotify_request: Option<tokio::time::Instant>,
    deezer_search_cache: HashMap<(String, String), Vec<DeezerTrackRecord>>,
    mb_recording_cache: HashMap<String, Option<MbRecordingRecord>>,
    mb_isrc_cache: HashMap<String, Vec<MbRecordingRecord>>,
    mb_search_cache: HashMap<(String, String), Vec<MbRecordingRecord>>,
    spotify_meta_cache: HashMap<String, Option<SpotifyTrackMeta>>,
    lookup_errors: usize,
}

impl<F: CanonicalJsonFetcher> CanonicalSongResolver<F> {
    #[must_use]
    pub fn new(fetcher: F) -> Self {
        Self::with_timing(
            fetcher,
            DEFAULT_MB_MIN_INTERVAL,
            DEFAULT_DEEZER_MIN_INTERVAL,
            DEFAULT_RETRY_BACKOFF,
        )
    }

    #[must_use]
    pub fn with_timing(
        fetcher: F,
        mb_min_interval: Duration,
        deezer_min_interval: Duration,
        retry_backoff: Duration,
    ) -> Self {
        Self {
            fetcher,
            mb_min_interval,
            deezer_min_interval,
            retry_backoff,
            last_mb_request: None,
            last_deezer_request: None,
            last_spotify_request: None,
            deezer_search_cache: HashMap::new(),
            mb_recording_cache: HashMap::new(),
            mb_isrc_cache: HashMap::new(),
            mb_search_cache: HashMap::new(),
            spotify_meta_cache: HashMap::new(),
            lookup_errors: 0,
        }
    }

    /// Number of upstream requests that failed after retries (e.g. HTTP 429/503 or timeouts).
    #[must_use]
    pub const fn lookup_errors(&self) -> usize {
        self.lookup_errors
    }

    /// Best-effort lookup of a Spotify track's duration and release year from its public embed
    /// page (`open.spotify.com/embed/track/<id>`) when the catalog entry lacks `duration_ms`.
    pub async fn fetch_spotify_track_meta(
        &mut self,
        spotify_uri: &str,
    ) -> Option<SpotifyTrackMeta> {
        let track_id = extract_spotify_track_id(spotify_uri)?;
        if let Some(cached) = self.spotify_meta_cache.get(&track_id) {
            return cached.clone();
        }
        let url_str = format!("https://open.spotify.com/embed/track/{track_id}");
        let url = Url::parse(&url_str).ok()?;
        self.pace_spotify().await;
        match self.fetcher.fetch_json_text(&url, MAX_SPOTIFY_HTML_BYTES).await {
            Ok(html) => {
                let parsed = parse_spotify_embed_track_meta(&html);
                self.spotify_meta_cache.insert(track_id, parsed.clone());
                parsed
            }
            Err(CanonicalFetchError::NotFound) => {
                self.spotify_meta_cache.insert(track_id, None);
                None
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => None,
        }
    }

    /// Fast first-pass lookup using Deezer's public search API (cached per `(artist, base_title)`).
    ///
    /// Uses plain `q=<artist> <base_title>` first (falling back to strict `artist:"..." track:"..."`
    /// if no compatible track appears in the top 15 results) and applies strict local artist,
    /// title, version-marker, and duration guards.
    pub async fn resolve_deezer(&mut self, query: &SongLookupQuery<'_>) -> DeezerLookupResult {
        let Some(artist) = query.primary_artist.map(str::trim).filter(|s| !s.is_empty()) else {
            return DeezerLookupResult::default();
        };
        let base_title = strip_song_candidate_suffixes(query.title);
        if base_title.is_empty() {
            return DeezerLookupResult::default();
        }
        let tracks = self.search_deezer(artist, &base_title, false).await;
        let result = pick_deezer_isrcs(query, artist, &tracks);
        if result.confirmed_isrc.is_some() || !result.candidate_isrcs.is_empty() {
            return result;
        }
        // Fallback to strict field-qualified search if generic plain search crowded out the track
        let strict_tracks = self.search_deezer(artist, &base_title, true).await;
        pick_deezer_isrcs(query, artist, &strict_tracks)
    }

    /// Resolves a song via `MusicBrainz` (stored MBIDs -> stored/Deezer ISRCs -> `MusicBrainz`
    /// official recording search), following `remaster` relationships back to the original MBID.
    pub async fn resolve_via_musicbrainz(
        &mut self,
        query: &SongLookupQuery<'_>,
        confirmed_extra_isrcs: &[String],
        ambiguous_deezer_isrcs: &[String],
    ) -> Option<ResolvedCanonicalRecording> {
        // 1. Try resolving every stored `MusicBrainz` Recording MBID before falling back
        let mut first_valid_stored_mbid: Option<String> = None;
        for raw_mbid in query.existing_mbids {
            let mbid = raw_mbid.trim().to_ascii_lowercase();
            if !is_valid_musicbrainz_uuid(&mbid) {
                continue;
            }
            if first_valid_stored_mbid.is_none() {
                first_valid_stored_mbid = Some(mbid.clone());
            }
            if let Some(resolved) = self.resolve_from_mbid(&mbid, query, true).await {
                return Some(resolved);
            }
        }
        if let Some(mbid) = first_valid_stored_mbid {
            return Some(ResolvedCanonicalRecording {
                canonical_mbid: Some(mbid),
                remaster_hop_count: 0,
                isrcs: query.existing_isrcs.to_vec(),
                mb_length_ms: None,
                mb_title: None,
            });
        }

        // 2. Stored or unambiguous Deezer ISRCs -> `MusicBrainz` ISRC lookup
        for raw_isrc in query.existing_isrcs.iter().chain(confirmed_extra_isrcs.iter()) {
            let Some(isrc) = normalize_isrc(raw_isrc) else {
                continue;
            };
            if let Some(resolved) = self.resolve_from_isrc(&isrc, query).await {
                return Some(resolved);
            }
        }

        // 3. Multiple compatible Deezer ISRCs (e.g. Rumours + Rumours Super Deluxe): accept only
        // if every candidate ISRC resolves to one canonical `MusicBrainz` recording MBID.
        // If any two candidates diverge to distinct MBIDs, abort immediately instead of falling
        // through to MB search.
        if !ambiguous_deezer_isrcs.is_empty() {
            match self.resolve_convergent_isrcs(ambiguous_deezer_isrcs, query).await {
                ConvergentIsrcOutcome::Converged(resolved) => return Some(resolved),
                ConvergentIsrcOutcome::Diverged => return None,
                ConvergentIsrcOutcome::Unresolved => {}
            }
        }

        // 4. Direct `MusicBrainz` official recording search (cached per `(artist, base_title)`)
        let artist = query.primary_artist.map(str::trim).filter(|s| !s.is_empty())?;
        let base_title = strip_song_candidate_suffixes(query.title);
        if base_title.is_empty() {
            return None;
        }
        self.resolve_via_mb_search(artist, &base_title, query).await
    }

    async fn resolve_convergent_isrcs(
        &mut self,
        candidate_isrcs: &[String],
        query: &SongLookupQuery<'_>,
    ) -> ConvergentIsrcOutcome {
        let mut normalized: Vec<String> = Vec::new();
        for raw in candidate_isrcs {
            if let Some(isrc) = normalize_isrc(raw)
                && !normalized.contains(&isrc)
            {
                normalized.push(isrc);
            }
        }
        if normalized.is_empty() || normalized.len() > 3 {
            return ConvergentIsrcOutcome::Unresolved;
        }

        let mut converged: Option<ResolvedCanonicalRecording> = None;
        let mut all_isrcs: BTreeSet<String> = BTreeSet::new();
        let mut any_unresolved = false;
        for isrc in &normalized {
            let Some(resolved) = self.resolve_from_isrc(isrc, query).await else {
                any_unresolved = true;
                continue;
            };
            if resolved.canonical_mbid.is_none() {
                any_unresolved = true;
                continue;
            }
            if let Some(ref first) = converged {
                if resolved.canonical_mbid != first.canonical_mbid {
                    return ConvergentIsrcOutcome::Diverged;
                }
                all_isrcs.extend(resolved.isrcs);
            } else {
                all_isrcs.extend(resolved.isrcs.iter().cloned());
                converged = Some(resolved);
            }
        }
        if any_unresolved {
            return ConvergentIsrcOutcome::Unresolved;
        }
        converged.map_or(ConvergentIsrcOutcome::Unresolved, |first| {
            ConvergentIsrcOutcome::Converged(ResolvedCanonicalRecording {
                isrcs: all_isrcs.into_iter().collect(),
                ..first
            })
        })
    }

    /// Convenience single-song entry point used in tests: tries fast Deezer ISRC lookup first,
    /// then resolves via `MusicBrainz`.
    #[cfg(test)]
    pub async fn resolve_song(
        &mut self,
        query: &SongLookupQuery<'_>,
    ) -> Option<ResolvedCanonicalRecording> {
        let dz = if query.existing_mbids.is_empty() && query.existing_isrcs.is_empty() {
            self.resolve_deezer(query).await
        } else {
            DeezerLookupResult::default()
        };
        let extra: Vec<String> = dz.confirmed_isrc.iter().cloned().collect();
        if let Some(resolved) =
            self.resolve_via_musicbrainz(query, &extra, &dz.candidate_isrcs).await
        {
            return Some(resolved);
        }
        dz.confirmed_isrc.map(|isrc| ResolvedCanonicalRecording {
            canonical_mbid: None,
            remaster_hop_count: 0,
            isrcs: vec![isrc],
            mb_length_ms: None,
            mb_title: None,
        })
    }

    async fn resolve_via_mb_search(
        &mut self,
        artist: &str,
        base_title: &str,
        query: &SongLookupQuery<'_>,
    ) -> Option<ResolvedCanonicalRecording> {
        let candidates = self.search_mb_recordings(artist, base_title).await;
        if candidates.is_empty() {
            return None;
        }
        let query_markers = song_version_markers(query.title, None);
        let mut compatible: Vec<(usize, String)> = Vec::new();
        for rec in candidates {
            if rec.is_video || rec.official_release_count == Some(0) {
                continue;
            }
            if !titles_compatible(query.title, &rec.title) {
                continue;
            }
            let Some(mb_artist) = rec.artist_credit.as_deref() else {
                continue;
            };
            if !artists_compatible(artist, mb_artist) {
                continue;
            }
            let rec_markers = song_version_markers(&rec.title, rec.disambiguation.as_deref());
            if rec_markers != query_markers
                || !durations_compatible(query.duration_ms, rec.length_ms)
            {
                continue;
            }
            if !compatible.iter().any(|(_, id)| id == &rec.id) {
                compatible.push((rec.official_release_count.unwrap_or(0), rec.id));
            }
        }
        // Rank by most official releases first so studio album recordings beat sparse compilations.
        compatible.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
        let compatible_ids: Vec<String> =
            compatible.into_iter().take(3).map(|(_, id)| id).collect();
        if compatible_ids.is_empty() {
            return None;
        }

        // Resolve the top compatible search hits through the recording endpoint (which includes
        // `remaster` links + full ISRCs) and return early on divergence to avoid wasted 1 req/sec calls.
        let mut converged: Option<ResolvedCanonicalRecording> = None;
        let mut all_isrcs: BTreeSet<String> = BTreeSet::new();
        for id in compatible_ids {
            let Some(resolved) = self.resolve_from_mbid(&id, query, false).await else {
                continue;
            };
            if let Some(ref first) = converged {
                if resolved.canonical_mbid != first.canonical_mbid {
                    return None;
                }
                all_isrcs.extend(resolved.isrcs);
            } else {
                all_isrcs.extend(resolved.isrcs.iter().cloned());
                converged = Some(resolved);
            }
        }
        converged.map(|first| ResolvedCanonicalRecording {
            isrcs: all_isrcs.into_iter().collect(),
            ..first
        })
    }

    async fn resolve_from_isrc(
        &mut self,
        isrc: &str,
        query: &SongLookupQuery<'_>,
    ) -> Option<ResolvedCanonicalRecording> {
        let recordings = self.lookup_mb_isrc(isrc).await;
        if recordings.is_empty() {
            return None;
        }

        let query_markers = song_version_markers(query.title, None);
        let mut resolved_candidates: Vec<ResolvedCanonicalRecording> = Vec::new();
        for rec in recordings {
            if rec.is_video {
                continue;
            }
            let rec_markers = song_version_markers(&rec.title, rec.disambiguation.as_deref());
            if rec_markers != query_markers
                || !durations_compatible(query.duration_ms, rec.length_ms)
            {
                continue;
            }
            if !query.title.trim().is_empty() && !titles_compatible(query.title, &rec.title) {
                continue;
            }
            if let (Some(expected_artist), Some(mb_artist)) =
                (query.primary_artist, rec.artist_credit.as_deref())
                && !artists_compatible(expected_artist, mb_artist)
            {
                continue;
            }
            if let Some(resolved) = self.follow_remaster_chain(rec, query).await {
                resolved_candidates.push(resolved);
            }
        }

        let first = resolved_candidates.first()?.clone();
        if resolved_candidates.iter().all(|c| c.canonical_mbid == first.canonical_mbid) {
            let mut merged_isrcs: BTreeSet<String> = first.isrcs.into_iter().collect();
            merged_isrcs.insert(isrc.to_owned());
            for cand in resolved_candidates.into_iter().skip(1) {
                merged_isrcs.extend(cand.isrcs);
            }
            Some(ResolvedCanonicalRecording { isrcs: merged_isrcs.into_iter().collect(), ..first })
        } else {
            None
        }
    }

    async fn resolve_from_mbid(
        &mut self,
        mbid: &str,
        query: &SongLookupQuery<'_>,
        trust_initial_mbid: bool,
    ) -> Option<ResolvedCanonicalRecording> {
        let rec = self.fetch_mb_recording(mbid).await?;
        if !trust_initial_mbid {
            if rec.is_video || !titles_compatible(query.title, &rec.title) {
                return None;
            }
            if let Some(expected_artist) = query.primary_artist {
                let mb_artist = rec.artist_credit.as_deref()?;
                if !artists_compatible(expected_artist, mb_artist) {
                    return None;
                }
            }
            let query_markers = song_version_markers(query.title, None);
            let rec_markers = song_version_markers(&rec.title, rec.disambiguation.as_deref());
            if rec_markers != query_markers
                || !durations_compatible(query.duration_ms, rec.length_ms)
            {
                return None;
            }
        }
        self.follow_remaster_chain(rec, query).await
    }

    async fn follow_remaster_chain(
        &mut self,
        initial: MbRecordingRecord,
        query: &SongLookupQuery<'_>,
    ) -> Option<ResolvedCanonicalRecording> {
        let initial_markers =
            song_version_markers(&initial.title, initial.disambiguation.as_deref());
        let mut visited: HashSet<String> = HashSet::from([initial.id.clone()]);
        let mut isrcs: BTreeSet<String> = initial.isrcs.iter().cloned().collect();
        let mut current = initial;
        let mut hops = 0usize;

        while hops < MAX_REMASTER_HOPS {
            let unique_targets: BTreeSet<&str> =
                current.remaster_of_ids.iter().map(String::as_str).collect();
            if unique_targets.len() != 1 {
                break;
            }
            let Some(&next_id) = unique_targets.iter().next() else {
                break;
            };
            if !visited.insert(next_id.to_owned()) {
                break;
            }
            let Some(next_rec) = self.fetch_mb_recording(next_id).await else {
                break;
            };
            let next_markers =
                song_version_markers(&next_rec.title, next_rec.disambiguation.as_deref());
            if next_markers != initial_markers
                || !durations_compatible(current.length_ms, next_rec.length_ms)
                || !durations_compatible(query.duration_ms, next_rec.length_ms)
            {
                break;
            }
            isrcs.extend(next_rec.isrcs.iter().cloned());
            current = next_rec;
            hops += 1;
        }

        Some(ResolvedCanonicalRecording {
            canonical_mbid: Some(current.id),
            remaster_hop_count: hops,
            isrcs: isrcs.into_iter().collect(),
            mb_length_ms: current.length_ms,
            mb_title: Some(current.title),
        })
    }

    async fn fetch_with_retry(
        &mut self,
        url: &Url,
        is_mb: bool,
    ) -> Result<String, CanonicalFetchError> {
        for attempt in 0..=MAX_FETCH_RETRIES {
            if is_mb {
                self.pace_mb().await;
            } else {
                self.pace_deezer().await;
            }
            match self.fetcher.fetch_json_text(url, MAX_API_JSON_BYTES).await {
                Ok(body) => {
                    if !is_mb && let Some(dz_err) = classify_deezer_error(&body) {
                        if dz_err == CanonicalFetchError::Retryable && attempt < MAX_FETCH_RETRIES {
                            self.sleep_retry(attempt).await;
                            continue;
                        }
                        self.lookup_errors += 1;
                        return Err(dz_err);
                    }
                    return Ok(body);
                }
                Err(CanonicalFetchError::NotFound) => return Err(CanonicalFetchError::NotFound),
                Err(CanonicalFetchError::Retryable) if attempt < MAX_FETCH_RETRIES => {
                    self.sleep_retry(attempt).await;
                }
                Err(err) => {
                    self.lookup_errors += 1;
                    return Err(err);
                }
            }
        }
        self.lookup_errors += 1;
        Err(CanonicalFetchError::Retryable)
    }

    async fn sleep_retry(&self, attempt: usize) {
        let mult = u32::try_from(attempt + 1).unwrap_or(1);
        let wait = self.retry_backoff.saturating_mul(mult);
        if !wait.is_zero() {
            tokio::time::sleep(wait).await;
        }
    }

    async fn search_deezer(
        &mut self,
        artist: &str,
        base_title: &str,
        strict_fields: bool,
    ) -> Vec<DeezerTrackRecord> {
        let mode_prefix = if strict_fields { "strict:" } else { "plain:" };
        let cache_key = (
            format!("{mode_prefix}{}", normalize_artist_component(artist)),
            normalize_title_for_match(base_title),
        );
        if let Some(cached) = self.deezer_search_cache.get(&cache_key) {
            return cached.clone();
        }
        let clean_artist = sanitize_deezer_phrase(artist);
        let clean_title = sanitize_deezer_phrase(base_title);
        let query = if strict_fields {
            format!("artist:\"{clean_artist}\" track:\"{clean_title}\"")
        } else {
            format!("{clean_artist} {clean_title}")
        };
        let Ok(mut url) = Url::parse("https://api.deezer.com/search") else {
            return Vec::new();
        };
        url.query_pairs_mut().append_pair("q", &query).append_pair("limit", "15");

        match self.fetch_with_retry(&url, false).await {
            Ok(body) => {
                let records = parse_deezer_search_json(&body);
                self.deezer_search_cache.insert(cache_key, records.clone());
                records
            }
            Err(CanonicalFetchError::NotFound) => {
                self.deezer_search_cache.insert(cache_key, Vec::new());
                Vec::new()
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => Vec::new(),
        }
    }

    async fn search_mb_recordings(
        &mut self,
        artist: &str,
        base_title: &str,
    ) -> Vec<MbRecordingRecord> {
        let cache_key = (normalize_artist_component(artist), normalize_title_for_match(base_title));
        if let Some(cached) = self.mb_search_cache.get(&cache_key) {
            return cached.clone();
        }
        let escaped_title = escape_lucene_phrase(base_title);
        let escaped_artist = escape_lucene_phrase(artist);
        let lucene_query = format!(
            "recording:\"{escaped_title}\" AND artist:\"{escaped_artist}\" AND status:official"
        );
        let Ok(mut url) = Url::parse("https://musicbrainz.org/ws/2/recording") else {
            return Vec::new();
        };
        url.query_pairs_mut()
            .append_pair("query", &lucene_query)
            .append_pair("limit", "10")
            .append_pair("fmt", "json");

        match self.fetch_with_retry(&url, true).await {
            Ok(body) => {
                let records = parse_mb_recordings_list_json(&body);
                self.mb_search_cache.insert(cache_key, records.clone());
                records
            }
            Err(CanonicalFetchError::NotFound) => {
                self.mb_search_cache.insert(cache_key, Vec::new());
                Vec::new()
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => Vec::new(),
        }
    }

    async fn fetch_mb_recording(&mut self, mbid: &str) -> Option<MbRecordingRecord> {
        let lower = mbid.trim().to_ascii_lowercase();
        if !is_valid_musicbrainz_uuid(&lower) {
            return None;
        }
        if let Some(cached) = self.mb_recording_cache.get(&lower) {
            return cached.clone();
        }
        let url_str = format!(
            "https://musicbrainz.org/ws/2/recording/{lower}?inc=recording-rels+isrcs+artist-credits&fmt=json"
        );
        let url = Url::parse(&url_str).ok()?;
        match self.fetch_with_retry(&url, true).await {
            Ok(body) => {
                let parsed = parse_mb_recording_json(&body);
                self.mb_recording_cache.insert(lower, parsed.clone());
                parsed
            }
            Err(CanonicalFetchError::NotFound) => {
                self.mb_recording_cache.insert(lower, None);
                None
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => None,
        }
    }

    async fn lookup_mb_isrc(&mut self, isrc: &str) -> Vec<MbRecordingRecord> {
        if let Some(cached) = self.mb_isrc_cache.get(isrc) {
            return cached.clone();
        }
        let url_str = format!(
            "https://musicbrainz.org/ws/2/isrc/{isrc}?inc=recording-rels+isrcs+artist-credits&fmt=json"
        );
        let Ok(url) = Url::parse(&url_str) else {
            return Vec::new();
        };
        match self.fetch_with_retry(&url, true).await {
            Ok(body) => {
                let records = parse_mb_recordings_list_json(&body);
                for rec in &records {
                    self.mb_recording_cache
                        .entry(rec.id.clone())
                        .or_insert_with(|| Some(rec.clone()));
                }
                self.mb_isrc_cache.insert(isrc.to_owned(), records.clone());
                records
            }
            Err(CanonicalFetchError::NotFound) => {
                self.mb_isrc_cache.insert(isrc.to_owned(), Vec::new());
                Vec::new()
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => Vec::new(),
        }
    }

    async fn pace_mb(&mut self) {
        if self.mb_min_interval.is_zero() {
            return;
        }
        if let Some(last) = self.last_mb_request {
            let elapsed = last.elapsed();
            if let Some(remaining) = self.mb_min_interval.checked_sub(elapsed)
                && !remaining.is_zero()
            {
                tokio::time::sleep(remaining).await;
            }
        }
        self.last_mb_request = Some(tokio::time::Instant::now());
    }

    async fn pace_deezer(&mut self) {
        if self.deezer_min_interval.is_zero() {
            return;
        }
        if let Some(last) = self.last_deezer_request {
            let elapsed = last.elapsed();
            if let Some(remaining) = self.deezer_min_interval.checked_sub(elapsed)
                && !remaining.is_zero()
            {
                tokio::time::sleep(remaining).await;
            }
        }
        self.last_deezer_request = Some(tokio::time::Instant::now());
    }

    async fn pace_spotify(&mut self) {
        if self.deezer_min_interval.is_zero() {
            return;
        }
        if let Some(last) = self.last_spotify_request {
            let elapsed = last.elapsed();
            if let Some(remaining) = self.deezer_min_interval.checked_sub(elapsed)
                && !remaining.is_zero()
            {
                tokio::time::sleep(remaining).await;
            }
        }
        self.last_spotify_request = Some(tokio::time::Instant::now());
    }
}

enum ConvergentIsrcOutcome {
    Converged(ResolvedCanonicalRecording),
    Diverged,
    Unresolved,
}

fn sanitize_deezer_phrase(raw: &str) -> String {
    raw.chars().map(|c| if c == '"' || c.is_control() { ' ' } else { c }).collect()
}

fn escape_lucene_phrase(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if ch.is_control() {
            out.push(' ');
        } else if ch == '\\' || ch == '"' {
            out.push('\\');
            out.push(ch);
        } else {
            out.push(ch);
        }
    }
    out
}

fn isrcs_to_deezer_result(isrcs: BTreeSet<&str>) -> DeezerLookupResult {
    if isrcs.len() == 1 {
        DeezerLookupResult {
            confirmed_isrc: isrcs.into_iter().next().map(ToOwned::to_owned),
            candidate_isrcs: Vec::new(),
        }
    } else {
        DeezerLookupResult {
            confirmed_isrc: None,
            candidate_isrcs: isrcs.into_iter().map(ToOwned::to_owned).collect(),
        }
    }
}

fn unique_deezer_isrcs<'a>(tracks: &[&'a DeezerTrackRecord]) -> BTreeSet<&'a str> {
    tracks.iter().map(|t| t.isrc.as_str()).collect()
}

fn filter_deezer_tracks_by_album<'a>(
    tracks: &[&'a DeezerTrackRecord],
    album_titles: &[String],
    normalize: fn(&str) -> String,
) -> Vec<&'a DeezerTrackRecord> {
    let target_albums: HashSet<String> =
        album_titles.iter().map(|a| normalize(a)).filter(|a| !a.is_empty()).collect();
    tracks
        .iter()
        .copied()
        .filter(|tr| {
            tr.album_title.as_deref().map(normalize).is_some_and(|a| target_albums.contains(&a))
        })
        .collect()
}

fn pick_deezer_isrcs(
    query: &SongLookupQuery<'_>,
    artist: &str,
    tracks: &[DeezerTrackRecord],
) -> DeezerLookupResult {
    let query_markers = song_version_markers(query.title, None);
    let mut pool: Vec<&DeezerTrackRecord> = tracks
        .iter()
        .filter(|tr| {
            artists_compatible(artist, &tr.artist)
                && titles_compatible(query.title, &tr.title)
                && song_version_markers(&tr.title, None) == query_markers
                && durations_compatible(query.duration_ms, tr.duration_ms)
        })
        .collect();
    if pool.is_empty() {
        return DeezerLookupResult::default();
    }

    // 1. All compatible Deezer tracks share one unique ISRC -> unambiguous
    let isrcs = unique_deezer_isrcs(&pool);
    if isrcs.len() == 1 {
        return isrcs_to_deezer_result(isrcs);
    }

    // 2. Narrow by parent album title (exact normalized title first, then edition-stripped)
    if !query.album_titles.is_empty() {
        let exact = filter_deezer_tracks_by_album(
            &pool,
            query.album_titles,
            normalize_exact_album_title_for_match,
        );
        if exact.is_empty() {
            let stripped = filter_deezer_tracks_by_album(
                &pool,
                query.album_titles,
                normalize_album_title_for_match,
            );
            if !stripped.is_empty() {
                pool = stripped;
            }
        } else {
            pool = exact;
        }
        let isrcs = unique_deezer_isrcs(&pool);
        if isrcs.len() == 1 {
            return isrcs_to_deezer_result(isrcs);
        }
    }

    // 3. Narrow by explicit remaster year in title (e.g. `Remastered 2009`)
    if let Some(yr) = extract_remaster_year(query.title) {
        let year_matched: Vec<&DeezerTrackRecord> = pool
            .iter()
            .copied()
            .filter(|tr| extract_remaster_year(&tr.title) == Some(yr))
            .collect();
        if !year_matched.is_empty() {
            pool = year_matched;
            let isrcs = unique_deezer_isrcs(&pool);
            if isrcs.len() == 1 {
                return isrcs_to_deezer_result(isrcs);
            }
        }
    }

    // 4. Un-remastered query: prefer non-remaster Deezer tracks when present
    if !has_song_remaster_suffix(query.title) {
        let non_remaster: Vec<&DeezerTrackRecord> =
            pool.iter().copied().filter(|tr| !has_song_remaster_suffix(&tr.title)).collect();
        if !non_remaster.is_empty() {
            pool = non_remaster;
        }
    }

    isrcs_to_deezer_result(unique_deezer_isrcs(&pool))
}

fn extract_spotify_track_id(uri: &str) -> Option<String> {
    let trimmed = uri.trim();
    let id = if let Some(rest) = trimmed.strip_prefix("spotify:track:") {
        rest.to_owned()
    } else if let Ok(parsed) = Url::parse(trimmed) {
        let host = parsed.host_str()?.trim_end_matches('.');
        if !host.eq_ignore_ascii_case("open.spotify.com")
            && !host.eq_ignore_ascii_case("play.spotify.com")
        {
            return None;
        }
        let segs: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
        if segs.len() >= 2 && segs[segs.len() - 2].eq_ignore_ascii_case("track") {
            segs[segs.len() - 1].to_owned()
        } else {
            return None;
        }
    } else {
        return None;
    };
    let clean = id.split('?').next().unwrap_or(&id).trim();
    (!clean.is_empty() && clean.len() <= 64 && clean.bytes().all(|b| b.is_ascii_alphanumeric()))
        .then(|| clean.to_owned())
}

fn parse_spotify_embed_track_meta(html: &str) -> Option<SpotifyTrackMeta> {
    let marker = "id=\"__NEXT_DATA__\"";
    let start_marker = html.find(marker)?;
    let after_tag_open = html[start_marker..].find('>')?;
    let json_start = start_marker + after_tag_open + 1;
    let json_end_rel = html[json_start..].find("</script>")?;
    let json_str = &html[json_start..json_start + json_end_rel];
    let val: Value = serde_json::from_str(json_str).ok()?;
    let entity = val.get("props")?.get("pageProps")?.get("state")?.get("data")?.get("entity")?;
    let duration_ms = entity.get("duration").and_then(Value::as_u64).filter(|&ms| ms > 0);
    let release_year = entity
        .get("releaseDate")
        .and_then(|rd| rd.get("isoString"))
        .and_then(Value::as_str)
        .and_then(|iso| iso.get(..4))
        .and_then(|yr| yr.parse::<i32>().ok())
        .filter(|yr| (1900..=2100).contains(yr));
    (duration_ms.is_some() || release_year.is_some())
        .then_some(SpotifyTrackMeta { duration_ms, release_year })
}

fn classify_deezer_error(body: &str) -> Option<CanonicalFetchError> {
    let val = serde_json::from_str::<Value>(body).ok()?;
    let err = val.get("error")?;
    let code = err.get("code").and_then(Value::as_u64);
    if matches!(code, Some(4 | 700)) {
        Some(CanonicalFetchError::Retryable)
    } else {
        Some(CanonicalFetchError::Failed)
    }
}

fn parse_deezer_search_json(body: &str) -> Vec<DeezerTrackRecord> {
    let Ok(val) = serde_json::from_str::<Value>(body) else {
        return Vec::new();
    };
    let Some(data) = val.get("data").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(data.len());
    for item in data {
        let Some(isrc) = item.get("isrc").and_then(Value::as_str).and_then(normalize_isrc) else {
            continue;
        };
        let Some(title) = item.get("title").and_then(Value::as_str).map(str::trim) else {
            continue;
        };
        let Some(artist) =
            item.get("artist").and_then(|a| a.get("name")).and_then(Value::as_str).map(str::trim)
        else {
            continue;
        };
        if title.is_empty() || artist.is_empty() {
            continue;
        }
        let album_title = item
            .get("album")
            .and_then(|a| a.get("title"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        let duration_ms = item
            .get("duration")
            .and_then(Value::as_u64)
            .filter(|&secs| secs > 0)
            .map(|secs| secs.saturating_mul(1_000));
        out.push(DeezerTrackRecord {
            title: title.to_owned(),
            artist: artist.to_owned(),
            album_title,
            duration_ms,
            isrc,
        });
    }
    out
}

fn parse_mb_artist_credit(val: &Value) -> Option<String> {
    let credits = val.get("artist-credit").and_then(Value::as_array)?;
    let mut joined = String::new();
    for item in credits {
        let name = item
            .get("name")
            .and_then(Value::as_str)
            .or_else(|| item.get("artist").and_then(|a| a.get("name")).and_then(Value::as_str))
            .unwrap_or_default();
        joined.push_str(name);
        if let Some(jp) = item.get("joinphrase").and_then(Value::as_str) {
            joined.push_str(jp);
        }
    }
    let trimmed = joined.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

fn parse_mb_recording_value(val: &Value) -> Option<MbRecordingRecord> {
    let id = val.get("id").and_then(Value::as_str)?.trim().to_ascii_lowercase();
    if !is_valid_musicbrainz_uuid(&id) {
        return None;
    }
    let title = val.get("title").and_then(Value::as_str).map_or_default(str::trim);
    let artist_credit = parse_mb_artist_credit(val);
    let disambiguation = val
        .get("disambiguation")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let length_ms = val.get("length").and_then(Value::as_u64).filter(|&ms| ms > 0);
    let is_video = val.get("video").and_then(Value::as_bool).unwrap_or(false);
    let mut isrcs: BTreeSet<String> = BTreeSet::new();
    if let Some(arr) = val.get("isrcs").and_then(Value::as_array) {
        for item in arr {
            if let Some(norm) = item.as_str().and_then(normalize_isrc) {
                isrcs.insert(norm);
            }
        }
    }
    let mut remaster_of_ids: Vec<String> = Vec::new();
    if let Some(rels) = val.get("relations").and_then(Value::as_array) {
        for rel in rels {
            let rel_type = rel.get("type").and_then(Value::as_str).unwrap_or_default();
            let direction = rel.get("direction").and_then(Value::as_str).unwrap_or_default();
            if rel_type.eq_ignore_ascii_case("remaster")
                && direction.eq_ignore_ascii_case("forward")
                && let Some(target_id) = rel
                    .get("recording")
                    .and_then(|r| r.get("id"))
                    .and_then(Value::as_str)
                    .map(|s| s.trim().to_ascii_lowercase())
                && is_valid_musicbrainz_uuid(&target_id)
            {
                remaster_of_ids.push(target_id);
            }
        }
    }
    let official_release_count = val.get("releases").and_then(Value::as_array).map(|rels| {
        rels.iter()
            .filter(|r| {
                r.get("status")
                    .and_then(Value::as_str)
                    .is_some_and(|s| s.eq_ignore_ascii_case("Official"))
            })
            .count()
    });
    Some(MbRecordingRecord {
        id,
        title: title.to_owned(),
        artist_credit,
        disambiguation,
        length_ms,
        isrcs: isrcs.into_iter().collect(),
        remaster_of_ids,
        is_video,
        official_release_count,
    })
}

fn parse_mb_recording_json(body: &str) -> Option<MbRecordingRecord> {
    let val: Value = serde_json::from_str(body).ok()?;
    parse_mb_recording_value(&val)
}

fn parse_mb_recordings_list_json(body: &str) -> Vec<MbRecordingRecord> {
    let Ok(val) = serde_json::from_str::<Value>(body) else {
        return Vec::new();
    };
    let Some(arr) = val.get("recordings").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter().filter_map(parse_mb_recording_value).collect()
}

#[cfg(test)]
mod tests {
    use std::{collections::HashMap, sync::Mutex};

    use super::*;

    struct MockFetcher {
        responses: HashMap<String, Result<String, CanonicalFetchError>>,
    }

    impl MockFetcher {
        fn ok_map(map: HashMap<String, String>) -> Self {
            Self { responses: map.into_iter().map(|(k, v)| (k, Ok(v))).collect() }
        }
    }

    impl CanonicalJsonFetcher for MockFetcher {
        fn fetch_json_text<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>>
        {
            let res = self
                .responses
                .get(url.as_str())
                .cloned()
                .unwrap_or(Err(CanonicalFetchError::NotFound));
            Box::pin(async move { res })
        }
    }

    struct FlakyFetcher {
        attempts: Mutex<HashMap<String, usize>>,
        fail_first_n: usize,
        responses: HashMap<String, String>,
    }

    impl CanonicalJsonFetcher for FlakyFetcher {
        fn fetch_json_text<'a>(
            &'a self,
            url: &'a Url,
            _max_bytes: usize,
        ) -> Pin<Box<dyn Future<Output = Result<String, CanonicalFetchError>> + Send + 'a>>
        {
            let key = url.as_str().to_owned();
            let attempt = {
                let mut guard = self.attempts.lock().expect("lock");
                let next = guard.get(&key).copied().unwrap_or(0) + 1;
                guard.insert(key.clone(), next);
                drop(guard);
                next
            };
            let res = if attempt <= self.fail_first_n {
                Err(CanonicalFetchError::Retryable)
            } else {
                self.responses.get(&key).cloned().ok_or(CanonicalFetchError::NotFound)
            };
            Box::pin(async move { res })
        }
    }

    #[test]
    fn strip_song_remaster_suffix_handles_remasters_and_preserves_distinct_versions() {
        assert_eq!(strip_song_remaster_suffix("Come Together - Remastered 2009"), "Come Together");
        assert_eq!(
            strip_song_remaster_suffix("Come Together (2009 Stereo Remaster)"),
            "Come Together"
        );
        assert_eq!(strip_song_remaster_suffix("Dreams (Remastered in 2018)"), "Dreams");
        assert_eq!(strip_song_remaster_suffix("Heroes (2017 Remaster)"), "Heroes");
        assert_eq!(strip_song_remaster_suffix("Money [2011 Digital Remaster]"), "Money");
        assert_eq!(strip_song_remaster_suffix("Paranoid - 2012 Remastered Version"), "Paranoid");
        assert_eq!(
            strip_song_remaster_suffix("Creep (Acoustic) - 2016 Remaster"),
            "Creep (Acoustic)"
        );

        assert_eq!(
            strip_song_remaster_suffix("Come Together - Live / Remastered 2009"),
            "Come Together - Live / Remastered 2009"
        );
        assert_eq!(
            strip_song_remaster_suffix("Yesterday - Mono / Remastered"),
            "Yesterday - Mono / Remastered"
        );
        assert_eq!(
            strip_song_remaster_suffix("Take On Me - 1985 Radio Edit"),
            "Take On Me - 1985 Radio Edit"
        );
        assert_eq!(
            strip_song_remaster_suffix("Love Story (Taylor's Version)"),
            "Love Story (Taylor's Version)"
        );
        assert_eq!(
            strip_song_remaster_suffix("Starman - 2012 Remaster - Single Mix"),
            "Starman - 2012 Remaster - Single Mix"
        );
    }

    #[test]
    fn song_version_markers_allows_original_studio_mix_and_flags_distinct_versions() {
        assert!(song_version_markers("Live Forever", None).is_empty());
        assert!(song_version_markers("Radio Ga Ga", None).is_empty());
        assert!(song_version_markers("Come Together", Some("original studio mix")).is_empty());
        assert!(song_version_markers("Come Together", Some("2015 stereo mix")).is_empty());

        assert_eq!(
            song_version_markers("Live Forever - Live at Maine Road", None),
            BTreeSet::from(["live"])
        );
        assert_eq!(song_version_markers("Creep (Acoustic)", None), BTreeSet::from(["acoustic"]));
        assert_eq!(
            song_version_markers("Take On Me (Radio Edit)", None),
            BTreeSet::from(["radio_edit"])
        );
        assert_eq!(
            song_version_markers("Blue Monday (12\" Extended Remix)", None),
            BTreeSet::from(["extended", "remix"])
        );
        assert_eq!(song_version_markers("Song (Club Mix)", None), BTreeSet::from(["remix"]));
        assert_eq!(
            song_version_markers("Love Story (Taylor's Version)", None),
            BTreeSet::from(["rerecording"])
        );
        assert_eq!(song_version_markers("Song (A Cappella)", None), BTreeSet::from(["acappella"]));
        assert_eq!(
            song_version_markers("Song (Instrumental)", None),
            BTreeSet::from(["instrumental"])
        );
        assert_eq!(
            song_version_markers("Song (Slowed + Reverb)", None),
            BTreeSet::from(["speed_edit"])
        );
    }

    #[test]
    fn artists_and_titles_compatible_reject_false_partial_matches() {
        assert!(artists_compatible("The Beatles", "Beatles"));
        assert!(artists_compatible("Daft Punk", "Daft Punk feat. Pharrell Williams"));
        assert!(artists_compatible("Simon & Garfunkel", "Simon and Garfunkel"));

        assert!(!artists_compatible("Bush", "Kate Bush"));
        assert!(!artists_compatible("Air", "Air Supply"));
        assert!(!artists_compatible("The Who", "The Guess Who"));
        assert!(!artists_compatible("The Band", "The Steve Miller Band"));
        assert!(!artists_compatible("Black", "Black Sabbath"));
        assert!(!artists_compatible("Prince", "Bonnie 'Prince' Billy"));

        assert!(titles_compatible("Come Together - Remastered 2009", "Come Together"));
        assert!(titles_compatible("Don’t Stop Believin’", "Don't Stop Believin'"));
        assert!(titles_compatible("Get Lucky (feat. Pharrell Williams)", "Get Lucky"));
        assert!(titles_compatible("Get Lucky - feat. Pharrell Williams", "Get Lucky"));
        assert!(titles_compatible("Song (Album Version)", "Song"));
        assert!(titles_compatible("Song (Explicit)", "Song"));
        assert!(titles_compatible("Déjà Vu", "Deja Vu"));
        assert!(artists_compatible("Beyoncé", "Beyonce"));
        assert!(artists_compatible("Sigur Rós", "Sigur Ros"));
        assert!(artists_compatible("Motörhead", "Motorhead"));
        assert!(!titles_compatible("Something - With You", "Something"));
        assert!(!titles_compatible("My Unindexed Track", "My Track"));
    }

    #[test]
    fn normalize_song_candidate_key_unifies_diacritics_ampersands_and_benign_suffixes() {
        // Featured-artist clauses (bracketed and dash forms)
        let get_lucky = normalize_song_candidate_key("Daft Punk", "Get Lucky");
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky (feat. Pharrell Williams)"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky [feat. Pharrell Williams]"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky (ft. Pharrell Williams)"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky (featuring Pharrell Williams)"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky (with Pharrell Williams)"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky - feat. Pharrell Williams"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky - ft. Pharrell Williams"),
            get_lucky
        );
        assert_eq!(
            normalize_song_candidate_key("Daft Punk", "Get Lucky - featuring Pharrell Williams"),
            get_lucky
        );

        // Benign edition tags (bracketed and dash forms, including stacked with remasters)
        let base_song = normalize_song_candidate_key("Artist", "Song");
        assert_eq!(normalize_song_candidate_key("Artist", "Song (Album Version)"), base_song);
        assert_eq!(normalize_song_candidate_key("Artist", "Song (Explicit)"), base_song);
        assert_eq!(normalize_song_candidate_key("Artist", "Song - LP Version"), base_song);
        assert_eq!(normalize_song_candidate_key("Artist", "Song [Clean]"), base_song);
        assert_eq!(normalize_song_candidate_key("Artist", "Song (Clean Version)"), base_song);
        assert_eq!(normalize_song_candidate_key("Artist", "Song - Explicit Version"), base_song);
        assert_eq!(
            normalize_song_candidate_key("Artist", "Song (Album Version) - 2009 Remaster"),
            base_song
        );

        // `&` vs `and` in artist keys
        assert_eq!(
            normalize_song_candidate_key("Simon & Garfunkel", "The Sound of Silence"),
            normalize_song_candidate_key("Simon and Garfunkel", "The Sound of Silence")
        );
        assert_eq!(
            normalize_song_candidate_key("A&B", "Track"),
            normalize_song_candidate_key("A and B", "Track")
        );

        // Diacritic folding in artist and title (NFC + NFD)
        assert_eq!(
            normalize_song_candidate_key("Beyoncé", "Déjà Vu"),
            normalize_song_candidate_key("Beyonce", "Deja Vu")
        );
        assert_eq!(
            normalize_song_candidate_key("Beyoncé", "De\u{0301}ja\u{0300} Vu"),
            normalize_song_candidate_key("Beyonce", "Deja Vu")
        );
        assert_eq!(
            normalize_song_candidate_key("Sigur Rós", "Hoppípolla"),
            normalize_song_candidate_key("Sigur Ros", "Hoppipolla")
        );
        assert_eq!(
            normalize_song_candidate_key("Motörhead", "Ace of Spades"),
            normalize_song_candidate_key("Motorhead", "Ace of Spades")
        );
    }

    #[test]
    fn normalize_song_candidate_key_never_collapses_distinct_versions() {
        let base_song = normalize_song_candidate_key("Artist", "Song");
        for distinct in [
            "Song (Live)",
            "Song - Live at Wembley",
            "Song (Radio Edit)",
            "Song - Single Version",
            "Song (Acoustic)",
            "Song (Remix)",
            "Song (Mono)",
            "Song (Demo)",
            "Song (Instrumental)",
            "Song (A Cappella)",
            "Song (Extended)",
            "Song (Taylor's Version)",
            "Song (Slowed + Reverb)",
            "Song (Explicit Radio Edit)",
            "Song (Live / Explicit)",
            "Song - feat. Guest (Live)",
            "Song (feat. Guest Remix)",
        ] {
            assert_ne!(
                normalize_song_candidate_key("Artist", distinct),
                base_song,
                "distinct version `{distinct}` must not collapse into base song key"
            );
        }

        // Benign edition tags must not trigger false version markers
        for benign in [
            "Song (Explicit)",
            "Song (Album Version)",
            "Song - LP Version",
            "Song [Clean]",
            "Song (Clean Version)",
            "Song - Explicit Version",
        ] {
            assert!(
                song_version_markers(benign, None).is_empty(),
                "benign edition tag `{benign}` must not produce version markers"
            );
        }
    }

    #[test]
    fn has_benign_edition_suffix_and_exact_song_key_boundaries() {
        assert!(has_benign_edition_suffix("Song (Album Version)"));
        assert!(has_benign_edition_suffix("Song (Explicit)"));
        assert!(has_benign_edition_suffix("Song - LP Version"));
        assert!(has_benign_edition_suffix("Song [Clean]"));
        assert!(has_benign_edition_suffix("Song (Clean Version)"));
        assert!(has_benign_edition_suffix("Song - Explicit Version"));
        assert!(has_benign_edition_suffix("Song (Album Version) - 2009 Remaster"));
        assert!(has_benign_edition_suffix("Song (Live) (Explicit)"));

        assert!(!has_benign_edition_suffix("Song"));
        assert!(!has_benign_edition_suffix("Song (feat. Pharrell Williams)"));
        assert!(!has_benign_edition_suffix("Song - feat. Pharrell Williams"));
        assert!(!has_benign_edition_suffix("Song - 2009 Remaster"));
        assert!(!has_benign_edition_suffix("Song (Live)"));
        assert!(!has_benign_edition_suffix("Song (Explicit Radio Edit)"));

        // Remaster helpers stay strictly for remasters
        assert!(!has_song_remaster_suffix("Song (Album Version)"));
        assert!(!has_song_remaster_suffix("Song (Explicit)"));
        assert!(!has_song_remaster_suffix("Song (feat. Pharrell Williams)"));

        // Exact song key remains strict (does not strip remaster, feature, or edition suffixes)
        let creators = vec!["Artist".to_owned()];
        let plain = normalize_exact_song_key(&creators, "Song");
        let album_ver = normalize_exact_song_key(&creators, "Song (Album Version)");
        let feat = normalize_exact_song_key(&creators, "Song (feat. X)");
        let remaster = normalize_exact_song_key(&creators, "Song - 2009 Remaster");
        assert_ne!(plain, album_ver);
        assert_ne!(plain, feat);
        assert_ne!(plain, remaster);
        assert_ne!(album_ver, feat);
        assert_ne!(album_ver, remaster);
        assert_ne!(feat, remaster);
    }

    #[tokio::test]
    async fn resolver_uses_deezer_isrc_and_musicbrainz_remaster_graph_with_guards() {
        let orig_id = "11111111-1111-1111-1111-111111111111";
        let remaster_id = "22222222-2222-2222-2222-222222222222";
        let mut responses = HashMap::new();

        responses.insert(
            "https://api.deezer.com/search?q=The+Beatles+Come+Together&limit=15".to_owned(),
            r#"{"data":[
                {"title":"Come Together (Remastered 2009)","isrc":"GBAYE0601690","duration":259,"artist":{"name":"The Beatles"},"album":{"title":"Abbey Road (Remastered)"}},
                {"title":"Come Together (Remastered 2015)","isrc":"GBUM71505891","duration":259,"artist":{"name":"The Beatles"},"album":{"title":"1 (Remastered 2015)"}}
            ]}"#.to_owned(),
        );
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/GBAYE0601690?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{remaster_id}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"2009 remaster","length":260000,"isrcs":["GBAYE0601690"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{orig_id}","title":"Come Together"}}}}]}}]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{orig_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{orig_id}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"original studio mix","length":259000,"isrcs":["GBAYE6900522"],"relations":[]}}"#
            ),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher::ok_map(responses),
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );

        let canonical = resolver
            .resolve_song(&SongLookupQuery {
                title: "Come Together - Remastered 2009",
                primary_artist: Some("The Beatles"),
                album_titles: &["Abbey Road".to_owned()],
                duration_ms: Some(259_800),
                existing_mbids: &[],
                existing_isrcs: &[],
            })
            .await
            .expect("should resolve remaster via Deezer ISRC + MB remaster hop");
        assert_eq!(canonical.canonical_mbid.as_deref(), Some(orig_id));
        assert_eq!(canonical.remaster_hop_count, 1);
        assert_eq!(canonical.isrcs, vec!["GBAYE0601690".to_owned(), "GBAYE6900522".to_owned()]);

        // Short radio edit is rejected by duration guard
        assert!(
            resolver
                .resolve_song(&SongLookupQuery {
                    title: "Come Together",
                    primary_artist: Some("The Beatles"),
                    album_titles: &["Abbey Road".to_owned()],
                    duration_ms: Some(150_000),
                    existing_mbids: &[],
                    existing_isrcs: &[],
                })
                .await
                .is_none()
        );

        // Live track is rejected by version marker guard
        assert!(
            resolver
                .resolve_song(&SongLookupQuery {
                    title: "Come Together (Live)",
                    primary_artist: Some("The Beatles"),
                    album_titles: &[],
                    duration_ms: Some(260_000),
                    existing_mbids: &[],
                    existing_isrcs: &[],
                })
                .await
                .is_none()
        );
    }

    #[tokio::test]
    async fn resolver_retries_transient_errors_without_negative_caching() {
        let orig_id = "11111111-1111-1111-1111-111111111111";
        let mut responses = HashMap::new();
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{orig_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{orig_id}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"disambiguation":"","length":257000,"isrcs":["USRE10400888"],"relations":[]}}"#
            ),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            FlakyFetcher { attempts: Mutex::new(HashMap::new()), fail_first_n: 1, responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );

        let canonical = resolver
            .resolve_song(&SongLookupQuery {
                title: "Dreams",
                primary_artist: Some("Fleetwood Mac"),
                album_titles: &[],
                duration_ms: Some(257_000),
                existing_mbids: &[orig_id.to_owned()],
                existing_isrcs: &[],
            })
            .await
            .expect("should recover after retryable 429/503");
        assert_eq!(canonical.canonical_mbid.as_deref(), Some(orig_id));
        assert_eq!(canonical.isrcs, vec!["USRE10400888".to_owned()]);
        assert_eq!(resolver.lookup_errors(), 0);
    }

    #[tokio::test]
    async fn deezer_plain_falls_back_to_strict_and_narrows_multi_isrc_album_pool() {
        let mut responses = HashMap::new();
        // Plain search returns only unrelated tracks -> triggers strict artist/track fallback.
        responses.insert(
            "https://api.deezer.com/search?q=The+Beatles+Come+Together&limit=15".to_owned(),
            r#"{"data":[
                {"title":"Come Together","isrc":"USZZ99900001","duration":259,"artist":{"name":"Tribute Band"},"album":{"title":"Covers"}}
            ]}"#.to_owned(),
        );
        // Strict search returns both original and 2009 remaster under edition-stripped album match.
        responses.insert(
            "https://api.deezer.com/search?q=artist%3A%22The+Beatles%22+track%3A%22Come+Together%22&limit=15"
                .to_owned(),
            r#"{"data":[
                {"title":"Come Together","isrc":"GBAYE6900522","duration":259,"artist":{"name":"The Beatles"},"album":{"title":"Abbey Road (Super Deluxe)"}},
                {"title":"Come Together (Remastered 2009)","isrc":"GBAYE0601690","duration":260,"artist":{"name":"The Beatles"},"album":{"title":"Abbey Road (Remastered)"}}
            ]}"#.to_owned(),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher::ok_map(responses),
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );

        // Both tracks match stripped album "Abbey Road"; Step 3 narrows by remaster year 2009.
        let remaster_dz = resolver
            .resolve_deezer(&SongLookupQuery {
                title: "Come Together - Remastered 2009",
                primary_artist: Some("The Beatles"),
                album_titles: &["Abbey Road".to_owned()],
                duration_ms: Some(260_000),
                existing_mbids: &[],
                existing_isrcs: &[],
            })
            .await;
        assert_eq!(remaster_dz.confirmed_isrc.as_deref(), Some("GBAYE0601690"));
        assert_eq!(remaster_dz.candidate_isrcs, Vec::<String>::new());

        // Step 4 narrows un-remastered query to the non-remaster ISRC without hitting MusicBrainz.
        let orig_dz = resolver
            .resolve_deezer(&SongLookupQuery {
                title: "Come Together",
                primary_artist: Some("The Beatles"),
                album_titles: &["Abbey Road".to_owned()],
                duration_ms: Some(259_000),
                existing_mbids: &[],
                existing_isrcs: &[],
            })
            .await;
        assert_eq!(orig_dz.confirmed_isrc.as_deref(), Some("GBAYE6900522"));
        assert_eq!(orig_dz.candidate_isrcs, Vec::<String>::new());
    }

    #[tokio::test]
    async fn resolve_convergent_isrcs_handles_convergence_divergence_and_partial_resolution() {
        let orig_mbid = "11111111-1111-1111-1111-111111111111";
        let remaster_a = "22222222-2222-2222-2222-222222222222";
        let remaster_b = "33333333-3333-3333-3333-333333333333";
        let distinct_mbid = "44444444-4444-4444-4444-444444444444";

        let mut responses = HashMap::new();
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/USWB10400046?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{remaster_a}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"disambiguation":"2004 remaster","length":257000,"isrcs":["USWB10400046"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{orig_mbid}","title":"Dreams"}}}}]}}]}}"#
            ),
        );
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/USWB11301111?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{remaster_b}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"disambiguation":"2013 remaster","length":257500,"isrcs":["USWB11301111"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{orig_mbid}","title":"Dreams"}}}}]}}]}}"#
            ),
        );
        responses.insert(
            "https://musicbrainz.org/ws/2/isrc/USWB19900001?inc=recording-rels+isrcs+artist-credits&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{distinct_mbid}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"disambiguation":"","length":257000,"isrcs":["USWB19900001"],"relations":[]}}]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{orig_mbid}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{orig_mbid}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"disambiguation":"","length":257000,"isrcs":["USRE10400888"],"relations":[]}}"#
            ),
        );
        // Poison MB recording search response that would falsely succeed if divergence fell through.
        responses.insert(
            "https://musicbrainz.org/ws/2/recording?query=recording%3A%22Dreams%22+AND+artist%3A%22Fleetwood+Mac%22+AND+status%3Aofficial&limit=10&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[{{"id":"{orig_mbid}","title":"Dreams","artist-credit":[{{"name":"Fleetwood Mac","joinphrase":""}}],"length":257000,"releases":[{{"status":"Official"}}]}}]}}"#
            ),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher::ok_map(responses),
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let query = SongLookupQuery {
            title: "Dreams - 2004 Remaster",
            primary_artist: Some("Fleetwood Mac"),
            album_titles: &[],
            duration_ms: Some(257_000),
            existing_mbids: &[],
            existing_isrcs: &[],
        };

        // 1. All candidates converge on `orig_mbid` -> succeeds.
        let converged = resolver
            .resolve_via_musicbrainz(
                &query,
                &[],
                &["USWB10400046".to_owned(), "USWB11301111".to_owned()],
            )
            .await
            .expect("convergent ISRCs should resolve");
        assert_eq!(converged.canonical_mbid.as_deref(), Some(orig_mbid));
        assert_eq!(converged.remaster_hop_count, 1);
        assert!(converged.isrcs.contains(&"USWB10400046".to_owned()));
        assert!(converged.isrcs.contains(&"USWB11301111".to_owned()));

        // 2. Divergent candidates abort immediately without falling through to MB search.
        let diverged = resolver
            .resolve_via_musicbrainz(
                &query,
                &[],
                &["USWB10400046".to_owned(), "USWB19900001".to_owned()],
            )
            .await;
        assert!(diverged.is_none());

        // 3. Partial resolution (one ISRC missing in MB) refuses to claim convergence.
        let partial = resolver
            .resolve_convergent_isrcs(
                &["USWB10400046".to_owned(), "USZZ00000000".to_owned()],
                &query,
            )
            .await;
        assert!(matches!(partial, ConvergentIsrcOutcome::Unresolved));
    }

    #[tokio::test]
    async fn mb_search_drops_bootlegs_and_ranks_official_release_counts() {
        let bootleg_id = "11111111-1111-1111-1111-111111111111";
        let studio_id = "22222222-2222-2222-2222-222222222222";
        let remaster_id = "33333333-3333-3333-3333-333333333333";

        let mut responses = HashMap::new();
        responses.insert(
            "https://musicbrainz.org/ws/2/recording?query=recording%3A%22Amber%22+AND+artist%3A%22311%22+AND+status%3Aofficial&limit=10&fmt=json".to_owned(),
            format!(
                r#"{{"recordings":[
                    {{"id":"{bootleg_id}","title":"Amber","artist-credit":[{{"name":"311","joinphrase":""}}],"length":207000,"releases":[{{"status":"Bootleg"}}]}},
                    {{"id":"{remaster_id}","title":"Amber","artist-credit":[{{"name":"311","joinphrase":""}}],"length":207000,"releases":[{{"status":"Official"}}]}},
                    {{"id":"{studio_id}","title":"Amber","artist-credit":[{{"name":"311","joinphrase":""}}],"length":207000,"releases":[{{"status":"Official"}},{{"status":"Official"}},{{"status":"Official"}}]}}
                ]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{studio_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{studio_id}","title":"Amber","artist-credit":[{{"name":"311","joinphrase":""}}],"disambiguation":"","length":207000,"isrcs":["USVR10100044"],"relations":[]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{remaster_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{remaster_id}","title":"Amber","artist-credit":[{{"name":"311","joinphrase":""}}],"disambiguation":"remaster","length":207000,"isrcs":["USVR10400099"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{studio_id}","title":"Amber"}}}}]}}"#
            ),
        );

        let mut resolver = CanonicalSongResolver::with_timing(
            MockFetcher::ok_map(responses),
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        let canonical = resolver
            .resolve_via_musicbrainz(
                &SongLookupQuery {
                    title: "Amber",
                    primary_artist: Some("311"),
                    album_titles: &[],
                    duration_ms: Some(207_000),
                    existing_mbids: &[],
                    existing_isrcs: &[],
                },
                &[],
                &[],
            )
            .await
            .expect("bootleg should be dropped while official recordings converge");
        assert_eq!(canonical.canonical_mbid.as_deref(), Some(studio_id));
        assert!(canonical.isrcs.contains(&"USVR10100044".to_owned()));
        assert!(canonical.isrcs.contains(&"USVR10400099".to_owned()));
    }

    #[tokio::test]
    async fn spotify_embed_parser_and_meta_fetch_avoid_negative_caching_transient_errors() {
        assert_eq!(
            extract_spotify_track_id("spotify:track:6Fe3Flc9SjE03pqwD6PVQl").as_deref(),
            Some("6Fe3Flc9SjE03pqwD6PVQl")
        );
        assert_eq!(
            extract_spotify_track_id(
                "https://open.spotify.com/track/6Fe3Flc9SjE03pqwD6PVQl?si=abc"
            )
            .as_deref(),
            Some("6Fe3Flc9SjE03pqwD6PVQl")
        );
        assert!(
            extract_spotify_track_id("https://evil.example/track/6Fe3Flc9SjE03pqwD6PVQl").is_none()
        );

        let html = r#"<html><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":{"duration":206973,"releaseDate":{"isoString":"2001-06-19T00:00:00Z"}}}}}}}</script></html>"#;
        let parsed = parse_spotify_embed_track_meta(html).expect("parse embed html");
        assert_eq!(parsed.duration_ms, Some(206_973));
        assert_eq!(parsed.release_year, Some(2001));

        let mut responses = HashMap::new();
        responses.insert(
            "https://open.spotify.com/embed/track/6Fe3Flc9SjE03pqwD6PVQl".to_owned(),
            html.to_owned(),
        );
        let mut resolver = CanonicalSongResolver::with_timing(
            FlakyFetcher { attempts: Mutex::new(HashMap::new()), fail_first_n: 1, responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );
        // First call fails transiently -> returns None without negative-caching.
        assert!(
            resolver
                .fetch_spotify_track_meta("spotify:track:6Fe3Flc9SjE03pqwD6PVQl")
                .await
                .is_none()
        );
        // Second call hits network again and succeeds.
        let meta = resolver
            .fetch_spotify_track_meta("spotify:track:6Fe3Flc9SjE03pqwD6PVQl")
            .await
            .expect("should recover after transient failure");
        assert_eq!(meta.duration_ms, Some(206_973));
        assert_eq!(meta.release_year, Some(2001));
    }
}
