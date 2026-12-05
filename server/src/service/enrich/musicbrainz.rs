use std::{
    collections::{BTreeSet, HashMap, HashSet},
    future::Future,
    pin::Pin,
    time::Duration,
};

use roche_core::identity_norm::{is_valid_musicbrainz_uuid, normalize_isrc};
use serde_json::Value;
use url::Url;

use super::{normalize_artist_tokens, strip_leading_the};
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
const MAX_FETCH_RETRIES: usize = 2;
const DEFAULT_MB_MIN_INTERVAL: Duration = Duration::from_millis(1_100);
const DEFAULT_LB_MIN_INTERVAL: Duration = Duration::from_millis(120);
const DEFAULT_RETRY_BACKOFF: Duration = Duration::from_millis(1_500);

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

const FEATURE_PREFIXES: [&str; 4] = ["feat.", "feat ", "ft.", "ft "];
const FEATURE_EXTRA_PREFIXES: [&str; 2] = ["featuring ", "with "];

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
    pub duration_ms: Option<u64>,
    pub existing_mbids: &'a [String],
    pub existing_isrcs: &'a [String],
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedCanonicalRecording {
    pub canonical_mbid: String,
    pub remaster_hop_count: usize,
    pub isrcs: Vec<String>,
    pub mb_length_ms: Option<u64>,
    pub mb_title: Option<String>,
}

#[derive(Debug, Clone)]
struct ListenBrainzMapping {
    recording_mbid: String,
    artist_credit_name: Option<String>,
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
        if let Some(prefix) = strip_trailing_bracketed_remaster(cur) {
            cur = prefix;
            continue;
        }
        if let Some(prefix) = strip_trailing_dash_remaster(cur) {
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

/// Produces a normalized `(primary_artist, base_title)` key used ONLY for grouping *candidate*
/// duplicate songs prior to strict canonical `MusicBrainz`/ISRC resolution.
#[must_use]
pub fn normalize_song_candidate_key(artist: &str, title: &str) -> Option<(String, String)> {
    let artist_tokens = normalize_artist_tokens(artist);
    let artist_norm = strip_leading_the(&artist_tokens).to_owned();
    let stripped = strip_song_remaster_suffix(title);
    let title_norm = normalize_candidate_text(&stripped);
    (!artist_norm.is_empty() && !title_norm.is_empty()).then_some((artist_norm, title_norm))
}

/// Extracts distinct-recording version markers (live, acoustic, remix, radio edit, demo,
/// instrumental, acappella, mono, re-recording, extended, speed edit) from qualifier clauses of a
/// song title (`(...)`, `[...]`, or after ` - ` / ` – ` / ` — `) and optionally from a
/// `MusicBrainz` `disambiguation`.
///
/// Ignoring the main title avoids false positives on songs like `"Live Forever"` or `"Radio Ga Ga"`.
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
/// explicit remaster suffixes and trailing featured-artist annotations.
#[must_use]
pub fn titles_compatible(query_title: &str, mb_title: &str) -> bool {
    let q_norm = normalize_title_for_match(query_title);
    let mb_norm = normalize_title_for_match(mb_title);
    !q_norm.is_empty() && q_norm == mb_norm
}

fn normalize_artist_component(raw: &str) -> String {
    let norm = normalize_artist_tokens(raw);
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

fn strip_trailing_feature_clause(title: &str) -> String {
    let mut cur = title.trim();
    while let Some(last_ch) = cur.chars().last() {
        let open_ch = match last_ch {
            ')' => '(',
            ']' => '[',
            _ => break,
        };
        let without_close = &cur[..cur.len() - last_ch.len_utf8()];
        let Some(open_idx) = without_close.rfind(open_ch) else {
            break;
        };
        let inner = without_close[open_idx + open_ch.len_utf8()..].trim();
        let inner_lower = inner.to_ascii_lowercase();
        let is_feat = FEATURE_PREFIXES.iter().any(|p| inner_lower.starts_with(p))
            || FEATURE_EXTRA_PREFIXES.iter().any(|p| inner_lower.starts_with(p));
        if !is_feat {
            break;
        }
        let prefix = without_close[..open_idx].trim_end();
        if prefix.is_empty() {
            break;
        }
        cur = prefix;
    }
    cur.to_owned()
}

fn normalize_title_for_match(raw: &str) -> String {
    let without_remaster = strip_song_remaster_suffix(raw);
    let without_feat = strip_trailing_feature_clause(&without_remaster);
    let base = normalize_candidate_text(&without_feat).replace(['\'', '"'], "");
    base.split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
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

fn strip_trailing_bracketed_remaster(cur: &str) -> Option<&str> {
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
    if !is_pure_remaster_clause(inner) {
        return None;
    }
    let prefix = without_close[..open_idx].trim_end();
    (!prefix.is_empty()).then_some(prefix)
}

fn strip_trailing_dash_remaster(cur: &str) -> Option<&str> {
    for sep in [" - ", " – ", " — "] {
        if let Some((prefix, suffix)) = cur.rsplit_once(sep) {
            let trimmed_prefix = prefix.trim_end();
            if !trimmed_prefix.is_empty() && is_pure_remaster_clause(suffix) {
                return Some(trimmed_prefix);
            }
        }
    }
    None
}

fn normalize_candidate_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_space = true;
    for ch in raw.trim().chars() {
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
            for lower in mapped.to_lowercase() {
                out.push(lower);
            }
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
            "remix" | "remixed" | "mix" | "dub" | "club" | "mashup" | "bootleg" | "rework"
            | "reworked" | "vip" => {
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

/// Canonical song resolver backed by the `ListenBrainz` MBID Mapper and `MusicBrainz` Recording WS/2.
pub struct CanonicalSongResolver<F> {
    fetcher: F,
    mb_min_interval: Duration,
    lb_min_interval: Duration,
    retry_backoff: Duration,
    last_mb_request: Option<tokio::time::Instant>,
    last_lb_request: Option<tokio::time::Instant>,
    mapper_cache: HashMap<(String, String), Option<ListenBrainzMapping>>,
    mb_recording_cache: HashMap<String, Option<MbRecordingRecord>>,
    mb_isrc_cache: HashMap<String, Vec<MbRecordingRecord>>,
    lookup_errors: usize,
}

impl<F: CanonicalJsonFetcher> CanonicalSongResolver<F> {
    #[must_use]
    pub fn new(fetcher: F) -> Self {
        Self::with_timing(
            fetcher,
            DEFAULT_MB_MIN_INTERVAL,
            DEFAULT_LB_MIN_INTERVAL,
            DEFAULT_RETRY_BACKOFF,
        )
    }

    #[must_use]
    pub fn with_timing(
        fetcher: F,
        mb_min_interval: Duration,
        lb_min_interval: Duration,
        retry_backoff: Duration,
    ) -> Self {
        Self {
            fetcher,
            mb_min_interval,
            lb_min_interval,
            retry_backoff,
            last_mb_request: None,
            last_lb_request: None,
            mapper_cache: HashMap::new(),
            mb_recording_cache: HashMap::new(),
            mb_isrc_cache: HashMap::new(),
            lookup_errors: 0,
        }
    }

    /// Number of upstream requests that failed after retries (e.g. HTTP 429/503 or timeouts).
    #[must_use]
    pub const fn lookup_errors(&self) -> usize {
        self.lookup_errors
    }

    /// Resolves a song to its canonical original `MusicBrainz` Recording MBID (following `remaster`
    /// relationships) and verified ISRCs. Returns `None` when no strict canonical match is found.
    pub async fn resolve_song(
        &mut self,
        query: &SongLookupQuery<'_>,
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
            if let Some(resolved) = self.resolve_from_mbid(&mbid, query, None, true).await {
                return Some(resolved);
            }
        }
        if let Some(mbid) = first_valid_stored_mbid {
            return Some(ResolvedCanonicalRecording {
                canonical_mbid: mbid,
                remaster_hop_count: 0,
                isrcs: query.existing_isrcs.to_vec(),
                mb_length_ms: None,
                mb_title: None,
            });
        }

        // 2. Existing ISRC on the entry -> `MusicBrainz` ISRC lookup
        for raw_isrc in query.existing_isrcs {
            let Some(isrc) = normalize_isrc(raw_isrc) else {
                continue;
            };
            if let Some(resolved) = self.resolve_from_isrc(&isrc, query).await {
                return Some(resolved);
            }
        }

        // 3. `ListenBrainz` MBID Mapper -> `MusicBrainz` Recording + remaster graph
        let artist = query.primary_artist.map(str::trim).filter(|s| !s.is_empty())?;
        let raw_title = query.title.trim();
        if raw_title.is_empty() {
            return None;
        }

        if let Some(resolved) = self.resolve_via_listenbrainz(artist, raw_title, query).await {
            return Some(resolved);
        }

        let stripped = strip_song_remaster_suffix(raw_title);
        if stripped != raw_title
            && let Some(resolved) = self.resolve_via_listenbrainz(artist, &stripped, query).await
        {
            return Some(resolved);
        }

        None
    }

    async fn resolve_via_listenbrainz(
        &mut self,
        artist: &str,
        lookup_title: &str,
        query: &SongLookupQuery<'_>,
    ) -> Option<ResolvedCanonicalRecording> {
        let mapping = self.lookup_listenbrainz_mapper(artist, lookup_title).await?;
        if let Some(ref returned_artist) = mapping.artist_credit_name
            && !artists_compatible(artist, returned_artist)
        {
            return None;
        }
        self.resolve_from_mbid(
            &mapping.recording_mbid,
            query,
            mapping.artist_credit_name.as_deref(),
            false,
        )
        .await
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
        mapper_artist: Option<&str>,
        trust_initial_mbid: bool,
    ) -> Option<ResolvedCanonicalRecording> {
        let rec = self.fetch_mb_recording(mbid).await?;
        if !trust_initial_mbid {
            if !titles_compatible(query.title, &rec.title) {
                return None;
            }
            if let Some(expected_artist) = query.primary_artist {
                let lb_verified = match mapper_artist {
                    Some(lb_artist) if artists_compatible(expected_artist, lb_artist) => true,
                    Some(_) => return None,
                    None => false,
                };
                let mb_verified = match rec.artist_credit.as_deref() {
                    Some(mb_artist) if artists_compatible(expected_artist, mb_artist) => true,
                    Some(_) => return None,
                    None => false,
                };
                if !lb_verified && !mb_verified {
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
            canonical_mbid: current.id,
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
                self.pace_lb().await;
            }
            match self.fetcher.fetch_json_text(url, MAX_API_JSON_BYTES).await {
                Ok(body) => return Ok(body),
                Err(CanonicalFetchError::NotFound) => return Err(CanonicalFetchError::NotFound),
                Err(CanonicalFetchError::Retryable) if attempt < MAX_FETCH_RETRIES => {
                    let mult = u32::try_from(attempt + 1).unwrap_or(1);
                    let wait = self.retry_backoff.saturating_mul(mult);
                    if !wait.is_zero() {
                        tokio::time::sleep(wait).await;
                    }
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

    async fn lookup_listenbrainz_mapper(
        &mut self,
        artist: &str,
        title: &str,
    ) -> Option<ListenBrainzMapping> {
        let cache_key = (artist.to_lowercase(), title.to_lowercase());
        if let Some(cached) = self.mapper_cache.get(&cache_key) {
            return cached.clone();
        }
        let mut url = Url::parse("https://mapper.listenbrainz.org/mapping/lookup").ok()?;
        url.query_pairs_mut()
            .append_pair("artist_credit_name", artist)
            .append_pair("recording_name", title);
        match self.fetch_with_retry(&url, false).await {
            Ok(body) => {
                let parsed = parse_listenbrainz_mapping_json(&body);
                self.mapper_cache.insert(cache_key, parsed.clone());
                parsed
            }
            Err(CanonicalFetchError::NotFound) => {
                self.mapper_cache.insert(cache_key, None);
                None
            }
            Err(CanonicalFetchError::Retryable | CanonicalFetchError::Failed) => None,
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
                let records = parse_mb_isrc_json(&body);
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

    async fn pace_lb(&mut self) {
        if self.lb_min_interval.is_zero() {
            return;
        }
        if let Some(last) = self.last_lb_request {
            let elapsed = last.elapsed();
            if let Some(remaining) = self.lb_min_interval.checked_sub(elapsed)
                && !remaining.is_zero()
            {
                tokio::time::sleep(remaining).await;
            }
        }
        self.last_lb_request = Some(tokio::time::Instant::now());
    }
}

fn parse_listenbrainz_mapping_json(body: &str) -> Option<ListenBrainzMapping> {
    let val: Value = serde_json::from_str(body).ok()?;
    let mbid = val.get("recording_mbid").and_then(Value::as_str)?.trim().to_ascii_lowercase();
    if !is_valid_musicbrainz_uuid(&mbid) {
        return None;
    }
    let artist_credit_name = val
        .get("artist_credit_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    Some(ListenBrainzMapping { recording_mbid: mbid, artist_credit_name })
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
    Some(MbRecordingRecord {
        id,
        title: title.to_owned(),
        artist_credit,
        disambiguation,
        length_ms,
        isrcs: isrcs.into_iter().collect(),
        remaster_of_ids,
    })
}

fn parse_mb_recording_json(body: &str) -> Option<MbRecordingRecord> {
    let val: Value = serde_json::from_str(body).ok()?;
    parse_mb_recording_value(&val)
}

fn parse_mb_isrc_json(body: &str) -> Vec<MbRecordingRecord> {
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
    fn song_version_markers_distinguishes_versions_and_separates_acappella_from_instrumental() {
        assert!(song_version_markers("Live Forever", None).is_empty());
        assert!(song_version_markers("Radio Ga Ga", None).is_empty());
        assert!(
            song_version_markers("Come Together - Remastered 2009", Some("2009 remaster"))
                .is_empty()
        );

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
        assert_eq!(
            song_version_markers("Love Story (Taylor's Version)", None),
            BTreeSet::from(["rerecording"])
        );
        assert_eq!(song_version_markers("Song (A Cappella)", None), BTreeSet::from(["acappella"]));
        assert_eq!(
            song_version_markers("Song (Instrumental)", None),
            BTreeSet::from(["instrumental"])
        );
        assert_ne!(
            song_version_markers("Song (A Cappella)", None),
            song_version_markers("Song (Instrumental)", None)
        );
        assert_eq!(
            song_version_markers("Song (Slowed + Reverb)", None),
            BTreeSet::from(["speed_edit"])
        );
        assert_eq!(song_version_markers("Song (Sped Up)", None), BTreeSet::from(["speed_edit"]));
        assert_eq!(
            song_version_markers("Song (Reimagined)", None),
            BTreeSet::from(["rerecording"])
        );
    }

    #[test]
    fn artists_and_titles_compatible_reject_false_partial_matches() {
        assert!(artists_compatible("The Beatles", "Beatles"));
        assert!(artists_compatible("Daft Punk", "Daft Punk feat. Pharrell Williams"));
        assert!(artists_compatible("Simon & Garfunkel", "Simon and Garfunkel"));

        // Distinct artists sharing a word must NOT match
        assert!(!artists_compatible("Bush", "Kate Bush"));
        assert!(!artists_compatible("Air", "Air Supply"));
        assert!(!artists_compatible("The Who", "The Guess Who"));
        assert!(!artists_compatible("The Band", "The Steve Miller Band"));
        assert!(!artists_compatible("Black", "Black Sabbath"));
        assert!(!artists_compatible("Prince", "Bonnie 'Prince' Billy"));

        assert!(titles_compatible("Come Together - Remastered 2009", "Come Together"));
        assert!(titles_compatible("Don’t Stop Believin’", "Don't Stop Believin'"));
        assert!(titles_compatible("Get Lucky (feat. Pharrell Williams)", "Get Lucky"));
        assert!(!titles_compatible("My Unindexed Track", "My Track"));
    }

    fn come_together_mock_responses(orig_id: &str, remaster_id: &str) -> HashMap<String, String> {
        let mut responses = HashMap::new();
        responses.insert(
            "https://mapper.listenbrainz.org/mapping/lookup?artist_credit_name=The+Beatles&recording_name=Come+Together".to_owned(),
            format!(
                r#"{{"recording_mbid":"{remaster_id}","artist_credit_name":"The Beatles","recording_name":"Come Together"}}"#
            ),
        );
        responses.insert(
            "https://mapper.listenbrainz.org/mapping/lookup?artist_credit_name=The+Beatles&recording_name=Come+Together+Unindexed".to_owned(),
            format!(
                r#"{{"recording_mbid":"{orig_id}","artist_credit_name":"The Beatles","recording_name":"Come Together"}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{remaster_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{remaster_id}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"2009 remaster","length":260000,"isrcs":["GBAYE0601690"],"relations":[{{"type":"remaster","direction":"forward","recording":{{"id":"{orig_id}","title":"Come Together"}}}}]}}"#
            ),
        );
        responses.insert(
            format!(
                "https://musicbrainz.org/ws/2/recording/{orig_id}?inc=recording-rels+isrcs+artist-credits&fmt=json"
            ),
            format!(
                r#"{{"id":"{orig_id}","title":"Come Together","artist-credit":[{{"name":"The Beatles","joinphrase":""}}],"disambiguation":"","length":259000,"isrcs":["GBAYE6900522"],"relations":[]}}"#
            ),
        );
        responses
    }

    #[tokio::test]
    async fn resolver_follows_remaster_chain_and_rejects_fuzzy_title_or_duration_mismatch() {
        let orig_id = "11111111-1111-1111-1111-111111111111";
        let remaster_id = "22222222-2222-2222-2222-222222222222";
        let responses = come_together_mock_responses(orig_id, remaster_id);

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
                duration_ms: Some(259_800),
                existing_mbids: &[],
                existing_isrcs: &[],
            })
            .await
            .expect("should resolve remaster to original MBID");
        assert_eq!(canonical.canonical_mbid, orig_id);
        assert_eq!(canonical.remaster_hop_count, 1);
        assert_eq!(canonical.isrcs, vec!["GBAYE0601690".to_owned(), "GBAYE6900522".to_owned()]);

        // Fuzzy title mismatch must be rejected
        assert!(
            resolver
                .resolve_song(&SongLookupQuery {
                    title: "Come Together Unindexed",
                    primary_artist: Some("The Beatles"),
                    duration_ms: Some(259_000),
                    existing_mbids: &[],
                    existing_isrcs: &[],
                })
                .await
                .is_none()
        );

        // Unmarked radio edit rejected by duration guard
        assert!(
            resolver
                .resolve_song(&SongLookupQuery {
                    title: "Come Together",
                    primary_artist: Some("The Beatles"),
                    duration_ms: Some(150_000),
                    existing_mbids: &[],
                    existing_isrcs: &[],
                })
                .await
                .is_none()
        );

        // Live version rejected by version marker guard
        assert!(
            resolver
                .resolve_song(&SongLookupQuery {
                    title: "Come Together (Live)",
                    primary_artist: Some("The Beatles"),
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

        // Fail first 2 calls (recovers on 3rd attempt within MAX_FETCH_RETRIES = 2)
        let mut resolver = CanonicalSongResolver::with_timing(
            FlakyFetcher { attempts: Mutex::new(HashMap::new()), fail_first_n: 2, responses },
            Duration::ZERO,
            Duration::ZERO,
            Duration::ZERO,
        );

        let canonical = resolver
            .resolve_song(&SongLookupQuery {
                title: "Dreams",
                primary_artist: Some("Fleetwood Mac"),
                duration_ms: Some(257_000),
                existing_mbids: &[orig_id.to_owned()],
                existing_isrcs: &[],
            })
            .await
            .expect("should recover after retryable 429/503");
        assert_eq!(canonical.canonical_mbid, orig_id);
        assert_eq!(canonical.isrcs, vec!["USRE10400888".to_owned()]);
        assert_eq!(resolver.lookup_errors(), 0);
    }
}
