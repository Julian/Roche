use percent_encoding::{AsciiSet, NON_ALPHANUMERIC, utf8_percent_encode};

use roche_core::html::HtmlSanitizer;
use serde_json::Value;
use url::Url;

use super::{normalize_artist_tokens, strip_leading_the, truncate_summary};
use crate::{
    content::TextFetcher,
    db::{CatalogEntry, EntryDetailView, strip_album_edition_suffix},
    util::url_guard::{decode_percent_utf8, sanitize_public_http_href},
};

pub(super) const MAX_WIKIPEDIA_BYTES: usize = 128 * 1024;
const MAX_LEAD_SENTENCE_CHARS: usize = 180;
const WIKI_ORIG_IMAGE_MIN_WIDTH: u64 = 200;
const WIKI_ORIG_IMAGE_MAX_WIDTH: u64 = 1_400;
const WIKI_THUMB_IMAGE_MIN_WIDTH: u64 = 120;

const ALLOWED_WIKI_RASTER_EXTS: &[&str] = &["jpg", "jpeg", "png", "webp", "avif", "gif"];

const DISALLOWED_WIKI_IMAGE_SUBSTRINGS: &[&str] = &[
    "question_book",
    "wiki_letter",
    "flag_of_",
    "commons-logo",
    "commons_logo",
    "symbol_",
    "no_image",
    "noimage",
    "replace_this_image",
    "ambox_",
    "edit-clear",
    "disambig_gray",
    "wikipedia-logo",
    "stub_icon",
    "nuvola_",
    "crystal_clear_",
    "folder_hexagonal",
    "text_document_with_shapes",
];

const ARTIST_DISAMBIG_WORDS: &[&str] = &[
    "band",
    "musician",
    "musicians",
    "singer",
    "rapper",
    "group",
    "duo",
    "trio",
    "quartet",
    "ensemble",
    "orchestra",
    "composer",
    "dj",
    "producer",
    "vocalist",
    "guitarist",
    "pianist",
    "saxophonist",
    "trumpeter",
    "drummer",
    "bassist",
    "songwriter",
    "artist",
    "collective",
    "choir",
    "act",
];

const REJECTED_DISAMBIG_WORDS: &[&str] = &[
    "album",
    "song",
    "single",
    "ep",
    "film",
    "movie",
    "novel",
    "book",
    "television",
    "tv",
    "series",
    "episode",
    "tour",
    "soundtrack",
    "video",
    "game",
    "company",
    "magazine",
    "journal",
    "surname",
    "mythology",
    "planet",
    "asteroid",
    "painting",
    "disambiguation",
    "footballer",
    "politician",
    "municipality",
];

const MUSIC_BIO_WORDS: &[&str] = &[
    "band",
    "musician",
    "musicians",
    "singer",
    "songwriter",
    "rapper",
    "vocalist",
    "composer",
    "guitarist",
    "pianist",
    "saxophonist",
    "trumpeter",
    "drummer",
    "bassist",
    "producer",
    "dj",
    "duo",
    "trio",
    "quartet",
    "orchestra",
    "ensemble",
    "musical",
    "recording",
    "albums",
    "grammy",
    "discography",
    "rock",
    "jazz",
    "pop",
    "folk",
    "electronic",
    "metal",
    "punk",
    "country",
    "soul",
    "blues",
    "classical",
    "artist",
    "lyricist",
    "conductor",
    "collective",
];

const WORK_OPENING_PHRASES: &[&[&str]] = &[
    &["studio", "album"],
    &["live", "album"],
    &["compilation", "album"],
    &["debut", "album"],
    &["soundtrack", "album"],
    &["remix", "album"],
    &["double", "album"],
    &["concept", "album"],
    &["extended", "play"],
    &["is", "an", "album"],
    &["is", "a", "song"],
    &["is", "a", "single"],
    &["is", "an", "ep"],
    &["song", "written"],
    &["song", "recorded"],
    &["single", "recorded"],
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WikipediaSearchHit {
    pub title: String,
    pub snippet: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WikipediaArtistSummary {
    pub thumbnail_url: Option<String>,
    pub extract: Option<String>,
    pub description: Option<String>,
}

pub(super) async fn resolve_wikipedia_artist_bundle<M: TextFetcher>(
    detail: &EntryDetailView,
    fetcher: &M,
) -> (Option<String>, Option<WikipediaArtistSummary>) {
    if let Some(existing_slug) = existing_wikipedia_slug(&detail.entry) {
        let summary = fetch_wikipedia_artist_summary(&existing_slug, false, fetcher).await;
        return (None, summary);
    }

    let artist_name = detail.entry.title.trim();
    if artist_name.is_empty() {
        return (None, None);
    }
    let Some(search_url) = build_wikipedia_artist_search_url(artist_name) else {
        return (None, None);
    };
    let Some(search_json) = fetcher.fetch_text(&search_url, MAX_WIKIPEDIA_BYTES).await else {
        return (None, None);
    };
    let hits = parse_wikipedia_search_json(&search_json);
    let child_titles: Vec<String> = detail.children.iter().map(|c| c.title.clone()).collect();
    let Some(candidate_slug) = select_best_artist_wikipedia_slug(&hits, artist_name, &child_titles)
    else {
        return (None, None);
    };

    fetch_wikipedia_artist_summary(&candidate_slug, true, fetcher)
        .await
        .map_or((None, None), |summary| (Some(candidate_slug), Some(summary)))
}

fn is_wikipedia_host(host: &str) -> bool {
    let lower = host.trim_end_matches('.').to_ascii_lowercase();
    lower == "wikipedia.org" || lower.ends_with(".wikipedia.org")
}

pub(super) fn existing_wikipedia_slug(entry: &CatalogEntry) -> Option<String> {
    parse_wikipedia_slug_from_identifier(entry.identifier("wikipedia")?)
}

fn parse_wikipedia_slug_from_identifier(raw: &str) -> Option<String> {
    let raw = raw.trim();
    if raw.is_empty() {
        return None;
    }
    if raw.contains("://") {
        let parsed = Url::parse(raw).ok()?;
        if !matches!(parsed.scheme(), "http" | "https") {
            return None;
        }
        let host = parsed.host_str()?;
        if !is_wikipedia_host(host) {
            return None;
        }
        let page_path = parsed.path().strip_prefix("/wiki/")?;
        let decoded = decode_percent_utf8(page_path.trim_matches('/')).replace(' ', "_");
        return (!decoded.is_empty() && !matches!(decoded.as_str(), "." | "..")).then_some(decoded);
    }
    let normalized = raw.trim_matches('/').replace(' ', "_");
    (!normalized.is_empty() && !matches!(normalized.as_str(), "." | "..")).then_some(normalized)
}

pub(super) fn clean_wiki_search_phrase(raw: &str, max_chars: usize) -> String {
    let cleaned: String =
        raw.chars().map(|c| if matches!(c, '"' | '(' | ')' | '\\') { ' ' } else { c }).collect();
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    collapsed.chars().take(max_chars).collect::<String>().trim().to_owned()
}

pub(super) fn build_wikipedia_summary_url(slug: &str) -> Option<Url> {
    let canonical = slug.trim().replace(' ', "_");
    if canonical.is_empty() || matches!(canonical.as_str(), "." | "..") {
        return None;
    }
    let encoded_slug = encode_wiki_path_segment(&canonical);
    if encoded_slug.is_empty() || matches!(encoded_slug.as_str(), "." | "..") {
        return None;
    }
    Url::parse(&format!("https://en.wikipedia.org/api/rest_v1/page/summary/{encoded_slug}")).ok()
}

fn build_wikipedia_artist_search_url(artist_name: &str) -> Option<Url> {
    let trimmed = clean_wiki_search_phrase(artist_name, 160);
    if trimmed.is_empty() {
        return None;
    }
    let srsearch = format!(
        "\"{trimmed}\" (band OR musician OR singer OR rapper OR composer OR songwriter OR vocalist OR duo OR group OR orchestra)"
    );
    Url::parse_with_params(
        "https://en.wikipedia.org/w/api.php",
        [
            ("action", "query"),
            ("list", "search"),
            ("srlimit", "8"),
            ("utf8", "1"),
            ("format", "json"),
            ("srsearch", srsearch.as_str()),
        ],
    )
    .ok()
}

async fn fetch_wikipedia_artist_summary<M: TextFetcher>(
    slug: &str,
    require_music_context: bool,
    fetcher: &M,
) -> Option<WikipediaArtistSummary> {
    let url = build_wikipedia_summary_url(slug)?;
    let raw_json = fetcher.fetch_text(&url, MAX_WIKIPEDIA_BYTES).await?;
    parse_wikipedia_artist_summary_json(&raw_json, require_music_context)
}

const WIKI_PATH_SEGMENT: &AsciiSet = &NON_ALPHANUMERIC
    .remove(b'-')
    .remove(b'_')
    .remove(b'.')
    .remove(b'~')
    .remove(b'(')
    .remove(b')')
    .remove(b':');

/// Strictly percent-encodes a Wikipedia REST v1 `/page/summary/{title}` path segment.
///
/// Kept explicit rather than using `url::Url::path_segments_mut()` because WHATWG path-segment
/// encoding leaves sub-delimiters (`&`, `'`, `+`) raw and resolves `.`/`..` dot segments,
/// whereas Wikipedia title segments preserve `(`, `)`, `:`, `~` while percent-encoding `/`, `?`,
/// `#`, `%`, spaces, sub-delims, and non-ASCII UTF-8 bytes.
#[must_use]
pub fn encode_wiki_path_segment(slug: &str) -> String {
    utf8_percent_encode(slug, WIKI_PATH_SEGMENT).to_string()
}

#[must_use]
pub fn parse_wikipedia_search_json(raw_json: &str) -> Vec<WikipediaSearchHit> {
    let Ok(root) = serde_json::from_str::<Value>(raw_json) else {
        return Vec::new();
    };
    let Some(arr) = root.get("query").and_then(|q| q.get("search")).and_then(Value::as_array)
    else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let title = item.get("title").and_then(Value::as_str)?.trim();
            if title.is_empty() {
                return None;
            }
            let snippet = item.get("snippet").and_then(Value::as_str).unwrap_or("");
            Some(WikipediaSearchHit { title: title.to_owned(), snippet: snippet.to_owned() })
        })
        .collect()
}

#[must_use]
pub fn select_best_artist_wikipedia_slug(
    hits: &[WikipediaSearchHit],
    artist_name: &str,
    child_titles: &[String],
) -> Option<String> {
    if artist_name.trim().eq_ignore_ascii_case("various artists") {
        return None;
    }
    let norm_artist = normalize_artist_tokens(artist_name);
    if norm_artist.is_empty() || hits.is_empty() {
        return None;
    }
    let norm_children: Vec<String> = child_titles
        .iter()
        .map(|t| normalize_artist_tokens(&strip_album_edition_suffix(t)))
        .filter(|t| t.len() >= 3)
        .collect();

    let mut best_hit: Option<&WikipediaSearchHit> = None;
    let mut best_score = 0;
    for hit in hits {
        let score = score_artist_wikipedia_hit(hit, &norm_artist, &norm_children);
        if score > best_score {
            best_score = score;
            best_hit = Some(hit);
        }
    }
    best_hit.map(|h| h.title.trim().replace(' ', "_")).filter(|slug| !slug.is_empty())
}

#[cfg(test)]
#[must_use]
pub fn score_artist_wikipedia_hit_for_artist(
    hit: &WikipediaSearchHit,
    artist_name: &str,
    child_titles: &[String],
) -> i32 {
    if artist_name.trim().eq_ignore_ascii_case("various artists") {
        return 0;
    }
    let norm_artist = normalize_artist_tokens(artist_name);
    if norm_artist.is_empty() {
        return 0;
    }
    let norm_children: Vec<String> = child_titles
        .iter()
        .map(|t| normalize_artist_tokens(&strip_album_edition_suffix(t)))
        .filter(|t| t.len() >= 3)
        .collect();
    score_artist_wikipedia_hit(hit, &norm_artist, &norm_children)
}

fn score_artist_wikipedia_hit(
    hit: &WikipediaSearchHit,
    norm_artist: &str,
    norm_children: &[String],
) -> i32 {
    let raw_title = hit.title.trim();
    if raw_title.starts_with("List of ")
        || raw_title.starts_with("Category:")
        || raw_title.starts_with("Draft:")
    {
        return 0;
    }
    let (base_title, disambiguator) = split_wikipedia_disambiguator(raw_title);
    if base_title.to_lowercase().ends_with(" discography") {
        return 0;
    }

    let norm_base = normalize_artist_tokens(base_title);
    let exact_base = norm_base == norm_artist;
    let the_equivalent = strip_leading_the(&norm_base) == strip_leading_the(norm_artist)
        && !strip_leading_the(&norm_base).is_empty();
    if !exact_base && !the_equivalent {
        return 0;
    }

    let norm_disambig = normalize_artist_tokens(disambiguator);
    if REJECTED_DISAMBIG_WORDS.iter().any(|w| contains_word(&norm_disambig, w)) {
        return 0;
    }

    let clean_snippet = HtmlSanitizer::plain_text_excerpt(&hit.snippet, 1_024);
    let norm_snippet = normalize_artist_tokens(&clean_snippet);
    if disambiguator.is_empty() && is_work_opening_clause("", &clean_snippet) {
        return 0;
    }

    let has_artist_disambig =
        ARTIST_DISAMBIG_WORDS.iter().any(|w| contains_word(&norm_disambig, w));
    let has_music_snippet = MUSIC_BIO_WORDS.iter().any(|w| contains_word(&norm_snippet, w))
        || norm_snippet.contains("hip hop");
    if !has_artist_disambig && !has_music_snippet {
        return 0;
    }

    let mut score = if exact_base { 24 } else { 20 };
    if has_artist_disambig {
        score += 18;
    }
    if has_music_snippet {
        score += 8;
    }
    if norm_children.iter().any(|child| norm_snippet.contains(child.as_str())) {
        score += 8;
    }
    score
}

pub(super) struct WikipediaBaseSummary {
    pub root: Value,
    pub description: String,
    pub extract_raw: String,
}

pub(super) fn parse_wikipedia_base_summary(raw_json: &str) -> Option<WikipediaBaseSummary> {
    let root = serde_json::from_str::<Value>(raw_json).ok()?;
    let page_type = root.get("type").and_then(Value::as_str).unwrap_or("standard");
    if matches!(page_type, "disambiguation" | "no-extract") {
        return None;
    }
    let description = root.get("description").and_then(Value::as_str).unwrap_or("").to_owned();
    let extract_raw = root.get("extract").and_then(Value::as_str).unwrap_or("").trim().to_owned();
    Some(WikipediaBaseSummary { root, description, extract_raw })
}

pub(super) fn clean_wikipedia_description(raw: &str, max_chars: usize) -> Option<String> {
    let trimmed = raw.trim();
    let valid = !trimmed.is_empty()
        && trimmed.chars().count() <= max_chars
        && !trimmed.to_ascii_lowercase().contains("disambiguation");
    valid.then(|| trimmed.to_owned())
}

#[must_use]
pub fn sanitize_wikipedia_media_image_url(raw: &str) -> Option<String> {
    let clean = sanitize_public_http_href(raw)
        .filter(|u| u.to_ascii_lowercase().starts_with("https://"))?
        .to_owned();
    let parsed = Url::parse(&clean).ok()?;
    let decoded_path = decode_percent_utf8(parsed.path()).to_ascii_lowercase();
    let has_allowed_raster_ext = std::path::Path::new(&decoded_path)
        .extension()
        .and_then(std::ffi::OsStr::to_str)
        .is_some_and(|ext| ALLOWED_WIKI_RASTER_EXTS.contains(&ext));
    if !has_allowed_raster_ext
        || decoded_path.contains(".svg/")
        || decoded_path.ends_with(".svg.png")
    {
        return None;
    }
    if DISALLOWED_WIKI_IMAGE_SUBSTRINGS.iter().any(|needle| decoded_path.contains(needle)) {
        return None;
    }
    Some(clean)
}

pub(super) fn select_wikipedia_media_image(root: &Value) -> Option<String> {
    if let Some(orig) = root.get("originalimage")
        && let Some(orig_width) = orig.get("width").and_then(Value::as_u64)
    {
        if orig_width < WIKI_ORIG_IMAGE_MIN_WIDTH {
            return None;
        }
        if orig_width <= WIKI_ORIG_IMAGE_MAX_WIDTH
            && let Some(src) = orig.get("source").and_then(Value::as_str)
            && let Some(clean) = sanitize_wikipedia_media_image_url(src)
        {
            return Some(clean);
        }
    }
    let thumb = root.get("thumbnail")?;
    if thumb.get("width").and_then(Value::as_u64).is_some_and(|w| w < WIKI_THUMB_IMAGE_MIN_WIDTH) {
        return None;
    }
    thumb.get("source").and_then(Value::as_str).and_then(sanitize_wikipedia_media_image_url)
}

#[must_use]
pub fn parse_wikipedia_artist_summary_json(
    raw_json: &str,
    require_music_context: bool,
) -> Option<WikipediaArtistSummary> {
    let base = parse_wikipedia_base_summary(raw_json)?;

    if require_music_context {
        if is_work_opening_clause(&base.description, &base.extract_raw) {
            return None;
        }
        let norm_lead =
            normalize_artist_tokens(&format!("{} {}", base.description, base.extract_raw));
        let is_music_bio = MUSIC_BIO_WORDS.iter().any(|w| contains_word(&norm_lead, w))
            || norm_lead.contains("hip hop")
            || norm_lead.contains("multi instrumentalist");
        if !is_music_bio {
            return None;
        }
    }

    let thumbnail_url = base
        .root
        .get("thumbnail")
        .and_then(|t| t.get("source"))
        .and_then(Value::as_str)
        .and_then(sanitize_wikipedia_media_image_url);
    let extract = (!base.extract_raw.is_empty()).then(|| truncate_summary(&base.extract_raw));
    let clean_description = clean_wikipedia_description(&base.description, 120);
    Some(WikipediaArtistSummary { thumbnail_url, extract, description: clean_description })
}

fn is_work_opening_clause(description: &str, extract: &str) -> bool {
    let norm_desc = normalize_artist_tokens(description);
    if !norm_desc.is_empty() {
        let desc_words: Vec<&str> = norm_desc.split_whitespace().collect();
        if WORK_OPENING_PHRASES.iter().any(|phrase| contains_word_sequence(&desc_words, phrase))
            || matches!(
                desc_words.last().copied(),
                Some("album" | "song" | "single" | "ep" | "soundtrack" | "film")
            )
        {
            return true;
        }
    }

    let first_sentence = extract.split(". ").next().unwrap_or(extract);
    let bounded: String = first_sentence.chars().take(MAX_LEAD_SENTENCE_CHARS).collect();
    let norm_open = normalize_artist_tokens(&bounded);
    let open_words: Vec<&str> = norm_open.split_whitespace().collect();
    WORK_OPENING_PHRASES.iter().any(|phrase| contains_word_sequence(&open_words, phrase))
}

pub(super) fn split_wikipedia_disambiguator(raw_title: &str) -> (&str, &str) {
    let trimmed = raw_title.trim();
    if let Some(without_close) = trimmed.strip_suffix(')')
        && let Some((base, disambig)) = without_close.rsplit_once(" (")
        && !base.trim().is_empty()
    {
        return (base.trim(), disambig.trim());
    }
    (trimmed, "")
}

pub(super) fn contains_word(haystack: &str, word: &str) -> bool {
    haystack.split_whitespace().any(|tok| tok == word)
}

pub(super) fn contains_word_sequence(haystack: &[&str], needle: &[&str]) -> bool {
    !needle.is_empty() && haystack.windows(needle.len()).any(|win| win == needle)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_wiki_path_segment_handles_special_chars_and_utf8() {
        assert_eq!(encode_wiki_path_segment("AC/DC"), "AC%2FDC");
        assert_eq!(encode_wiki_path_segment("What?_Yes"), "What%3F_Yes");
        assert_eq!(encode_wiki_path_segment("C#"), "C%23");
        assert_eq!(encode_wiki_path_segment("100%"), "100%25");
        assert_eq!(encode_wiki_path_segment("Björk"), "Bj%C3%B6rk");
        assert_eq!(encode_wiki_path_segment("Nirvana_(band)"), "Nirvana_(band)");
        assert_eq!(encode_wiki_path_segment("Category:Music"), "Category:Music");
        assert_eq!(encode_wiki_path_segment("Miles Davis"), "Miles%20Davis");
        // Strictly percent-encodes sub-delims (&, ', +) that WHATWG URL path encoding leaves raw.
        assert_eq!(encode_wiki_path_segment("Simon_&_Garfunkel"), "Simon_%26_Garfunkel");
        assert_eq!(encode_wiki_path_segment("Guns_N'_Roses"), "Guns_N%27_Roses");
        assert_eq!(encode_wiki_path_segment("A+B"), "A%2BB");
    }

    #[test]
    fn existing_wikipedia_slug_rejects_dot_segments_and_non_wikipedia_hosts() {
        for bad in [
            ".",
            "..",
            "https://en.wikipedia.org/wiki/.",
            "https://en.wikipedia.org/wiki/..",
            "https://en.wikipedia.org/wiki/%2E%2E",
            "https://evil.example/wiki/Dune",
        ] {
            assert_eq!(parse_wikipedia_slug_from_identifier(bad), None, "expected None for {bad}");
        }
        assert_eq!(parse_wikipedia_slug_from_identifier("#Alive").as_deref(), Some("#Alive"));
        assert_eq!(
            parse_wikipedia_slug_from_identifier("Who_Framed_Roger_Rabbit?").as_deref(),
            Some("Who_Framed_Roger_Rabbit?")
        );
    }
}
