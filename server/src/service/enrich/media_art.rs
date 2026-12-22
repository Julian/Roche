use roche_core::{
    document_meta::normalize_isbn, html::HtmlSanitizer,
    identity_norm::fold_latin_diacritics_lowercase,
};
use serde_json::Value;
use url::Url;

use super::{
    itunes::{self, MAX_ITUNES_JSON_BYTES},
    normalize_artist_tokens, strip_leading_the, truncate_summary,
    wikipedia::{
        MAX_WIKIPEDIA_BYTES, WikipediaSearchHit, build_wikipedia_summary_url,
        clean_wiki_search_phrase, clean_wikipedia_description, contains_word,
        contains_word_sequence, existing_wikipedia_slug, parse_wikipedia_base_summary,
        parse_wikipedia_search_json, select_wikipedia_media_image, split_wikipedia_disambiguator,
    },
};
use crate::{
    content::{TextFetchError, TextFetcher},
    db::{CatalogEntry, EntryDetailView},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

const MAX_OPENLIBRARY_BYTES: usize = 256 * 1024;
const MAX_LEAD_CLAUSE_CHARS: usize = 220;
const MAX_SNIPPET_CLAUSE_CHARS: usize = 320;
const MAX_WIKI_SUMMARY_CANDIDATES: usize = 2;
const MAX_QUERY_TITLE_CHARS: usize = 160;
const MAX_QUERY_CREATOR_CHARS: usize = 80;
const MAX_WIKI_QUERY_TITLE_CHARS: usize = 120;
const MAX_WIKI_QUERY_CREATOR_CHARS: usize = 60;
const OPENLIBRARY_FIELDS: &str = "title,subtitle,author_name,first_publish_year,cover_i,key,isbn";

const IGNORED_NAME_SUFFIXES: &[&str] = &["jr", "sr", "ii", "iii", "iv", "phd", "md"];

const COMMON_ABBREVIATIONS: &[&str] = &[
    "mr", "mrs", "ms", "dr", "st", "jr", "sr", "prof", "rev", "gen", "col", "lt", "sgt", "capt",
    "gov", "sen", "rep", "vol", "no", "vs", "etc", "inc", "ltd", "co", "mt", "ft",
];

const BOOK_DISAMBIG_WORDS: &[&str] = &[
    "book",
    "novel",
    "novella",
    "memoir",
    "biography",
    "autobiography",
    "monograph",
    "nonfiction",
    "essay",
    "essays",
    "anthology",
    "poem",
    "poetry",
    "play",
    "manga",
    "comic",
    "comics",
    "treatise",
    "textbook",
    "handbook",
    "chronicle",
    "trilogy",
];

const BOOK_DISAMBIG_PHRASES: &[&[&str]] = &[
    &["non", "fiction"],
    &["short", "story"],
    &["short", "stories"],
    &["graphic", "novel"],
    &["book", "series"],
    &["novel", "series"],
];

const BOOK_REJECTED_DISAMBIG: &[&str] = &[
    "film",
    "movie",
    "television",
    "tv",
    "miniseries",
    "sitcom",
    "anime",
    "episode",
    "season",
    "album",
    "song",
    "single",
    "ep",
    "band",
    "musician",
    "singer",
    "rapper",
    "soundtrack",
    "game",
    "character",
    "actor",
    "actress",
    "director",
    "politician",
    "footballer",
    "municipality",
    "planet",
    "asteroid",
    "company",
    "software",
    "magazine",
    "newspaper",
    "disambiguation",
];

const BOOK_EXCLUDED: &[&[&str]] = &[
    &["visual", "novel"],
    &["extended", "play"],
    &["role", "playing"],
    &["comic", "book", "film"],
    &["comic", "book", "movie"],
    &["comic", "book", "character"],
    &["comic", "book", "superhero"],
    &["fictional", "character"],
    &["fictional", "superhero"],
    &["superhero", "appearing"],
];

const EXPLICIT_TV_WORDS: &[&str] = &["miniseries", "sitcom", "docuseries", "telenovela"];

const EXPLICIT_TV_PHRASES: &[&[&str]] = &[
    &["television", "series"],
    &["tv", "series"],
    &["television", "show"],
    &["television", "program"],
    &["television", "drama"],
    &["tv", "show"],
    &["tv", "program"],
    &["animated", "series"],
    &["web", "series"],
    &["streaming", "series"],
    &["mini", "series"],
    &["soap", "opera"],
];

const MOVIE_DISAMBIG_WORDS: &[&str] = &["film", "movie", "cinema", "documentary"];

const MOVIE_REJECTED_DISAMBIG: &[&str] = &[
    "album",
    "song",
    "single",
    "ep",
    "band",
    "musician",
    "singer",
    "soundtrack",
    "score",
    "book",
    "novel",
    "novella",
    "memoir",
    "play",
    "manga",
    "comic",
    "comics",
    "game",
    "television",
    "tv",
    "miniseries",
    "sitcom",
    "episode",
    "season",
    "character",
    "person",
    "company",
    "municipality",
    "planet",
    "disambiguation",
];

const TV_DISAMBIG_WORDS: &[&str] =
    &["television", "tv", "miniseries", "sitcom", "anime", "docuseries", "telenovela"];

const TV_DISAMBIG_PHRASES: &[&[&str]] = &[
    &["tv", "series"],
    &["television", "series"],
    &["mini", "series"],
    &["web", "series"],
    &["tv", "program"],
    &["television", "program"],
    &["television", "show"],
    &["tv", "show"],
    &["drama", "series"],
    &["animated", "series"],
    &["streaming", "series"],
    &["soap", "opera"],
];

const TV_REJECTED_DISAMBIG: &[&str] = &[
    "film",
    "movie",
    "album",
    "song",
    "single",
    "ep",
    "band",
    "musician",
    "singer",
    "soundtrack",
    "book",
    "novel",
    "novella",
    "memoir",
    "game",
    "episode",
    "character",
    "company",
    "municipality",
    "planet",
    "disambiguation",
];

const GAME_DISAMBIG_WORDS: &[&str] = &["game"];

const GAME_DISAMBIG_PHRASES: &[&[&str]] = &[
    &["video", "game"],
    &["board", "game"],
    &["card", "game"],
    &["tabletop", "game"],
    &["role", "playing", "game"],
    &["arcade", "game"],
    &["computer", "game"],
    &["mobile", "game"],
    &["puzzle", "game"],
    &["indie", "game"],
];

const GAME_REJECTED_DISAMBIG: &[&str] = &[
    "film",
    "movie",
    "television",
    "tv",
    "miniseries",
    "sitcom",
    "anime",
    "episode",
    "album",
    "song",
    "single",
    "ep",
    "band",
    "musician",
    "singer",
    "soundtrack",
    "book",
    "novel",
    "novella",
    "memoir",
    "comic",
    "comics",
    "manga",
    "character",
    "company",
    "municipality",
    "planet",
    "sport",
    "disambiguation",
];

const TV_EXTRA_KEYWORDS: &[&str] =
    &["minisodes", "minisode", "aftershow", "after show", "soundtrack", "bonus", "featurette"];

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MediaArtOutcome {
    pub thumbnail_url: Option<String>,
    pub summary: Option<String>,
    pub wikipedia_slug: Option<String>,
    pub openlibrary_key: Option<String>,
    pub completed_attempt: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OpenLibraryBookMatch {
    pub cover_url: Option<String>,
    pub openlibrary_key: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct WikipediaMediaSummary {
    pub thumbnail_url: Option<String>,
    pub extract: Option<String>,
    pub description: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ItunesMediaMatch {
    pub thumbnail_url: String,
    pub summary: Option<String>,
}

#[derive(Debug, Default)]
struct FetchTracker {
    retryable: usize,
}

impl FetchTracker {
    async fn fetch_text<M: TextFetcher>(
        &mut self,
        fetcher: &M,
        url: &Url,
        max_bytes: usize,
    ) -> Option<String> {
        match fetcher.fetch_text_classified(url, max_bytes).await {
            Ok(body) => Some(body),
            Err(TextFetchError::Retryable) => {
                self.retryable += 1;
                None
            }
            Err(TextFetchError::NotFound | TextFetchError::Failed) => None,
        }
    }

    const fn should_stamp_attempt(&self, found_thumbnail: bool) -> bool {
        self.retryable == 0 || found_thumbnail
    }
}

pub(super) async fn resolve_media_art_bundle<M: TextFetcher>(
    detail: &EntryDetailView,
    fetcher: &M,
    need_thumb: bool,
    need_summary: bool,
) -> MediaArtOutcome {
    if !need_thumb && !need_summary {
        return MediaArtOutcome { completed_attempt: true, ..MediaArtOutcome::default() };
    }
    match detail.entry.kind {
        EntryKind::Book => resolve_book_media_art(detail, fetcher, need_thumb, need_summary).await,
        EntryKind::Movie | EntryKind::Tv | EntryKind::Game => {
            resolve_screen_or_game_media_art(detail, fetcher, need_thumb, need_summary).await
        }
        _ => MediaArtOutcome { completed_attempt: true, ..MediaArtOutcome::default() },
    }
}

async fn resolve_openlibrary_book<M: TextFetcher>(
    entry: &CatalogEntry,
    need_thumb: bool,
    need_ol_key: bool,
    fetcher: &M,
) -> (Option<String>, Option<String>, FetchTracker) {
    let mut tracker = FetchTracker::default();
    let (mut ol_thumb, mut ol_key) = if (need_thumb || need_ol_key)
        && let Some(raw_isbn) = entry.identifier("isbn")
        && let Some((clean_isbn, url)) = build_openlibrary_isbn_search_url(raw_isbn)
        && let Some(raw_json) = tracker.fetch_text(fetcher, &url, MAX_OPENLIBRARY_BYTES).await
        && let Some(matched) = parse_openlibrary_isbn_match(&raw_json, &clean_isbn, &entry.title)
    {
        (matched.cover_url, matched.openlibrary_key)
    } else {
        (None, None)
    };

    if ol_thumb.is_none()
        && (need_thumb || (ol_key.is_none() && need_ol_key))
        && !entry.title.trim().is_empty()
    {
        let first_creator =
            entry.creators.iter().map(String::as_str).find(|c| !c.trim().is_empty());
        if let Some(url) = build_openlibrary_title_search_url(&entry.title, first_creator)
            && let Some(raw_json) = tracker.fetch_text(fetcher, &url, MAX_OPENLIBRARY_BYTES).await
            && let Some(matched) = parse_openlibrary_title_match(
                &raw_json,
                &entry.title,
                &entry.creators,
                entry.release_year,
            )
        {
            if ol_thumb.is_none() {
                ol_thumb = matched.cover_url;
            }
            if ol_key.is_none() {
                ol_key = matched.openlibrary_key;
            }
        }
    }

    (ol_thumb, ol_key, tracker)
}

async fn resolve_book_media_art<M: TextFetcher>(
    detail: &EntryDetailView,
    fetcher: &M,
    need_thumb: bool,
    need_summary: bool,
) -> MediaArtOutcome {
    let entry = &detail.entry;
    let need_ol_key = entry.identifier("openlibrary").is_none();

    let (ol_thumb, ol_key, ol_tracker, wiki_slug, wiki_summary, wiki_tracker) = if need_summary {
        let mut wiki_tracker = FetchTracker::default();
        let ol_fut = resolve_openlibrary_book(entry, need_thumb, need_ol_key, fetcher);
        let wiki_fut =
            resolve_wikipedia_media_bundle(detail, EntryKind::Book, fetcher, &mut wiki_tracker);
        let ((ol_thumb, ol_key, ol_tracker), (wiki_slug, wiki_summary)) =
            tokio::join!(ol_fut, wiki_fut);
        (ol_thumb, ol_key, ol_tracker, wiki_slug, wiki_summary, wiki_tracker)
    } else {
        let (ol_thumb, ol_key, ol_tracker) =
            resolve_openlibrary_book(entry, need_thumb, need_ol_key, fetcher).await;
        let mut wiki_tracker = FetchTracker::default();
        let (wiki_slug, wiki_summary) = if need_thumb && ol_thumb.is_none() {
            resolve_wikipedia_media_bundle(detail, EntryKind::Book, fetcher, &mut wiki_tracker)
                .await
        } else {
            (None, None)
        };
        (ol_thumb, ol_key, ol_tracker, wiki_slug, wiki_summary, wiki_tracker)
    };

    let wiki_thumb = wiki_summary.as_ref().and_then(|s| s.thumbnail_url.clone());
    let summary = wiki_summary.and_then(|s| s.extract).filter(|_| need_summary);
    let thumbnail_url = ol_thumb.or(wiki_thumb).filter(|_| need_thumb);
    let combined_tracker =
        FetchTracker { retryable: ol_tracker.retryable + wiki_tracker.retryable };

    MediaArtOutcome {
        completed_attempt: combined_tracker.should_stamp_attempt(thumbnail_url.is_some()),
        thumbnail_url,
        summary,
        wikipedia_slug: wiki_slug.filter(|_| entry.identifier("wikipedia").is_none()),
        openlibrary_key: ol_key.filter(|_| need_ol_key),
    }
}

async fn resolve_screen_or_game_media_art<M: TextFetcher>(
    detail: &EntryDetailView,
    fetcher: &M,
    need_thumb: bool,
    need_summary: bool,
) -> MediaArtOutcome {
    let entry = &detail.entry;
    let kind = entry.kind;
    let mut tracker = FetchTracker::default();

    let (wiki_slug, wiki_summary) =
        resolve_wikipedia_media_bundle(detail, kind, fetcher, &mut tracker).await;
    let mut thumbnail_url =
        wiki_summary.as_ref().and_then(|s| s.thumbnail_url.clone()).filter(|_| need_thumb);
    let mut summary = wiki_summary.and_then(|s| s.extract).filter(|_| need_summary);

    let need_itunes_fallback = matches!(kind, EntryKind::Movie | EntryKind::Tv)
        && ((need_thumb && thumbnail_url.is_none()) || (need_summary && summary.is_none()))
        && !entry.title.trim().is_empty();
    if need_itunes_fallback
        && let Some(url) = build_itunes_media_search_url(kind, &entry.title)
        && let Some(raw_json) = tracker.fetch_text(fetcher, &url, MAX_ITUNES_JSON_BYTES).await
        && let Some(matched) = parse_itunes_media_match(
            &raw_json,
            kind,
            &entry.title,
            &entry.creators,
            entry.release_year,
        )
    {
        if need_thumb && thumbnail_url.is_none() {
            thumbnail_url = Some(matched.thumbnail_url);
        }
        if need_summary && summary.is_none() {
            summary = matched.summary;
        }
    }

    MediaArtOutcome {
        completed_attempt: tracker.should_stamp_attempt(thumbnail_url.is_some()),
        thumbnail_url,
        summary,
        wikipedia_slug: wiki_slug.filter(|_| entry.identifier("wikipedia").is_none()),
        openlibrary_key: None,
    }
}

async fn resolve_wikipedia_media_bundle<M: TextFetcher>(
    detail: &EntryDetailView,
    kind: EntryKind,
    fetcher: &M,
    tracker: &mut FetchTracker,
) -> (Option<String>, Option<WikipediaMediaSummary>) {
    let entry = &detail.entry;
    if let Some(existing_slug) = existing_wikipedia_slug(entry) {
        let summary = fetch_wikipedia_media_summary(
            &existing_slug,
            kind,
            false,
            &entry.title,
            None,
            fetcher,
            tracker,
        )
        .await;
        return (None, summary);
    }

    let title = entry.title.trim();
    if title.is_empty() {
        return (None, None);
    }
    let Some(search_url) =
        build_wikipedia_media_search_url(kind, title, &entry.creators, entry.release_year)
    else {
        return (None, None);
    };
    let Some(search_json) = tracker.fetch_text(fetcher, &search_url, MAX_WIKIPEDIA_BYTES).await
    else {
        return (None, None);
    };
    let hits = parse_wikipedia_search_json(&search_json);
    let candidate_slugs = select_ranked_media_wikipedia_slugs(
        &hits,
        kind,
        title,
        &entry.creators,
        entry.release_year,
        MAX_WIKI_SUMMARY_CANDIDATES,
    );
    for slug in candidate_slugs {
        if let Some(summary) = fetch_wikipedia_media_summary(
            &slug,
            kind,
            true,
            title,
            entry.release_year,
            fetcher,
            tracker,
        )
        .await
        {
            return (Some(slug), Some(summary));
        }
    }
    (None, None)
}

async fn fetch_wikipedia_media_summary<M: TextFetcher>(
    slug: &str,
    kind: EntryKind,
    require_kind_context: bool,
    entry_title: &str,
    expected_release_year: Option<i32>,
    fetcher: &M,
    tracker: &mut FetchTracker,
) -> Option<WikipediaMediaSummary> {
    let url = build_wikipedia_summary_url(slug)?;
    let raw_json = tracker.fetch_text(fetcher, &url, MAX_WIKIPEDIA_BYTES).await?;
    let parsed = parse_wikipedia_media_summary_json(&raw_json, kind, require_kind_context)?;
    if require_kind_context
        && let Some(expected_year) = expected_release_year
        && !wikipedia_summary_matches_year(&parsed, kind, entry_title, expected_year)
    {
        return None;
    }
    Some(parsed)
}

fn wikipedia_summary_matches_year(
    summary: &WikipediaMediaSummary,
    kind: EntryKind,
    entry_title: &str,
    expected_year: i32,
) -> bool {
    let max_diff = if kind == EntryKind::Book { 2 } else { 1 };
    if let Some(desc) = summary.description.as_deref()
        && let Some(desc_year) = leading_four_digit_year(desc)
    {
        return expected_year.abs_diff(desc_year) <= max_diff;
    }
    if let Some(extract) = summary.extract.as_deref() {
        let open_clause = primary_opening_clause(extract);
        let open_years = extract_years(&open_clause);
        if !open_years.is_empty() {
            if open_years.iter().any(|&y| expected_year.abs_diff(y) <= max_diff) {
                return true;
            }
            let title_years = extract_years(entry_title);
            if open_years.iter().any(|y| !title_years.contains(y)) {
                return false;
            }
        }
    }
    true
}

#[must_use]
pub fn extract_openlibrary_work_key(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_matches('/');
    let key = trimmed.strip_prefix("works/").unwrap_or(trimmed).trim();
    let digits = key.strip_prefix("OL")?.strip_suffix('W')?;
    let valid =
        !digits.is_empty() && digits.len() <= 16 && digits.bytes().all(|b| b.is_ascii_digit());
    valid.then(|| key.to_owned())
}

#[must_use]
pub fn build_openlibrary_isbn_search_url(raw_isbn: &str) -> Option<(String, Url)> {
    let clean_isbn = normalize_isbn(raw_isbn)?;
    let url = Url::parse_with_params(
        "https://openlibrary.org/search.json",
        [("isbn", clean_isbn.as_str()), ("limit", "3"), ("fields", OPENLIBRARY_FIELDS)],
    )
    .ok()?;
    Some((clean_isbn, url))
}

#[must_use]
pub fn build_openlibrary_title_search_url(title: &str, first_creator: Option<&str>) -> Option<Url> {
    let bounded_title = bound_query_chars(title, MAX_QUERY_TITLE_CHARS);
    if bounded_title.is_empty() {
        return None;
    }
    let mut params: Vec<(&str, String)> = vec![("title", bounded_title)];
    if let Some(author) = first_creator
        .map(|a| bound_query_chars(a, MAX_QUERY_CREATOR_CHARS))
        .filter(|a| !a.is_empty())
    {
        params.push(("author", author));
    }
    params.push(("limit", "6".to_owned()));
    params.push(("fields", OPENLIBRARY_FIELDS.to_owned()));
    Url::parse_with_params("https://openlibrary.org/search.json", &params).ok()
}

fn openlibrary_cover_url(doc: &Value) -> Option<String> {
    let cover_i = doc.get("cover_i").and_then(Value::as_u64).filter(|&id| id > 0)?;
    let raw = format!("https://covers.openlibrary.org/b/id/{cover_i}-L.jpg?default=false");
    sanitize_https_public_url(&raw)
}

fn isbn10_to_isbn13(isbn10: &str) -> Option<String> {
    if isbn10.len() != 10 || !isbn10.as_bytes()[..9].iter().all(u8::is_ascii_digit) {
        return None;
    }
    let core = format!("978{}", &isbn10[..9]);
    let sum: u32 = core
        .bytes()
        .enumerate()
        .map(|(idx, b)| {
            let digit = u32::from(b - b'0');
            if idx % 2 == 0 { digit } else { digit * 3 }
        })
        .sum();
    let check = (10 - (sum % 10)) % 10;
    Some(format!("{core}{check}"))
}

fn isbns_equivalent(clean_a: &str, clean_b: &str) -> bool {
    if clean_a == clean_b {
        return true;
    }
    let canon_a = isbn10_to_isbn13(clean_a);
    let canon_b = isbn10_to_isbn13(clean_b);
    canon_a.as_deref().unwrap_or(clean_a) == canon_b.as_deref().unwrap_or(clean_b)
}

fn openlibrary_doc_title_score(doc: &Value, norm_target: &str) -> i32 {
    let Some(raw_doc_title) = doc.get("title").and_then(Value::as_str) else {
        return 0;
    };
    let base_score = title_match_strength(norm_target, &normalize_media_tokens(raw_doc_title));
    let combined_score = doc
        .get("subtitle")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map_or(0, |sub| {
            title_match_strength(
                norm_target,
                &normalize_media_tokens(&format!("{raw_doc_title} {sub}")),
            )
        });
    base_score.max(combined_score)
}

#[must_use]
pub fn parse_openlibrary_isbn_match(
    raw_json: &str,
    clean_isbn: &str,
    entry_title: &str,
) -> Option<OpenLibraryBookMatch> {
    let root = serde_json::from_str::<Value>(raw_json).ok()?;
    let docs = root.get("docs").and_then(Value::as_array)?;
    let norm_target_title = normalize_media_tokens(entry_title);

    let mut best: Option<((bool, i32), OpenLibraryBookMatch)> = None;
    for doc in docs {
        let isbn_list = doc.get("isbn").and_then(Value::as_array);
        let exact_isbn = isbn_list.is_some_and(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .filter_map(normalize_isbn)
                .any(|cand| isbns_equivalent(&cand, clean_isbn))
        });
        let doc_title = doc.get("title").and_then(Value::as_str).unwrap_or("");
        let title_match = !norm_target_title.is_empty()
            && openlibrary_doc_title_score(doc, &norm_target_title) > 0;
        let isbn_list_present = isbn_list.is_some_and(|arr| !arr.is_empty());
        if isbn_list_present && !exact_isbn {
            continue;
        }
        if !isbn_list_present
            && !norm_target_title.is_empty()
            && !title_match
            && !doc_title.is_empty()
        {
            continue;
        }

        let cover_url = openlibrary_cover_url(doc);
        let openlibrary_key =
            doc.get("key").and_then(Value::as_str).and_then(extract_openlibrary_work_key);
        if cover_url.is_none() && openlibrary_key.is_none() {
            continue;
        }

        let mut score = 0;
        if exact_isbn {
            score += 40;
        }
        if title_match {
            score += 16;
        }
        if openlibrary_key.is_some() {
            score += 4;
        }
        let rank = (cover_url.is_some(), score);

        if best.as_ref().is_none_or(|(best_rank, _)| rank > *best_rank) {
            best = Some((rank, OpenLibraryBookMatch { cover_url, openlibrary_key }));
        }
    }

    best.map(|(_, matched)| matched)
}

#[must_use]
pub fn parse_openlibrary_title_match(
    raw_json: &str,
    entry_title: &str,
    creators: &[String],
    release_year: Option<i32>,
) -> Option<OpenLibraryBookMatch> {
    let root = serde_json::from_str::<Value>(raw_json).ok()?;
    let docs = root.get("docs").and_then(Value::as_array)?;
    let norm_target = normalize_media_tokens(entry_title);
    if norm_target.is_empty() {
        return None;
    }

    let clean_creators: Vec<&str> =
        creators.iter().map(String::as_str).map(str::trim).filter(|c| !c.is_empty()).collect();
    let uncorroborated = clean_creators.is_empty() && release_year.is_none();
    if uncorroborated
        && norm_target.chars().count() < 4
        && norm_target.split_whitespace().count() < 2
    {
        return None;
    }

    let min_identity_score = if clean_creators.is_empty() { 20 } else { 36 };
    let mut best: Option<((bool, i32), OpenLibraryBookMatch)> = None;

    for doc in docs {
        let title_score = openlibrary_doc_title_score(doc, &norm_target);
        if title_score == 0 || (uncorroborated && title_score < 24) {
            continue;
        }

        let mut identity_score = title_score;
        if !clean_creators.is_empty() {
            let doc_authors: Vec<&str> = doc
                .get("author_name")
                .and_then(Value::as_array)
                .map_or_default(|arr| arr.iter().filter_map(Value::as_str).collect());
            let creator_score = best_creator_match_against_names(&clean_creators, &doc_authors);
            if creator_score == 0 {
                continue;
            }
            identity_score += creator_score;
        }

        if let Some(target_year) = release_year
            && let Some(doc_year) = doc
                .get("first_publish_year")
                .and_then(Value::as_i64)
                .and_then(|y| i32::try_from(y).ok())
                .filter(|&y| (1..=2100).contains(&y))
        {
            let diff = target_year.abs_diff(doc_year);
            if diff > 2 {
                continue;
            }
            identity_score += if diff == 0 { 16 } else { 10 };
        }

        if identity_score < min_identity_score {
            continue;
        }

        let cover_url = openlibrary_cover_url(doc);
        let openlibrary_key =
            doc.get("key").and_then(Value::as_str).and_then(extract_openlibrary_work_key);
        if cover_url.is_none() && openlibrary_key.is_none() {
            continue;
        }

        let rank = (cover_url.is_some(), identity_score);
        if best.as_ref().is_none_or(|(best_rank, _)| rank > *best_rank) {
            best = Some((rank, OpenLibraryBookMatch { cover_url, openlibrary_key }));
        }
    }

    best.map(|(_, matched)| matched)
}

#[must_use]
pub fn build_wikipedia_media_search_url(
    kind: EntryKind,
    title: &str,
    creators: &[String],
    release_year: Option<i32>,
) -> Option<Url> {
    let clean_title = clean_wiki_search_phrase(title, MAX_WIKI_QUERY_TITLE_CHARS);
    if clean_title.is_empty() {
        return None;
    }
    let first_creator = creators
        .iter()
        .map(|c| clean_wiki_search_phrase(c, MAX_WIKI_QUERY_CREATOR_CHARS))
        .find(|s| !s.is_empty());

    let srsearch = match kind {
        EntryKind::Book => {
            let mut q = format!(
                "\"{clean_title}\" (book OR novel OR nonfiction OR memoir OR monograph OR biography OR manga OR comic OR play OR poem)"
            );
            if let Some(creator) = first_creator {
                q.push(' ');
                q.push_str(&creator);
            } else if let Some(year) = release_year.filter(|&y| (1400..=2100).contains(&y)) {
                q.push(' ');
                q.push_str(&year.to_string());
            }
            q
        }
        EntryKind::Movie => {
            let mut q = format!("\"{clean_title}\" (film OR movie)");
            if let Some(year) = release_year.filter(|&y| (1880..=2100).contains(&y)) {
                q.push(' ');
                q.push_str(&year.to_string());
            } else if let Some(creator) = first_creator {
                q.push(' ');
                q.push_str(&creator);
            }
            q
        }
        EntryKind::Tv => {
            let mut q = format!(
                "\"{clean_title}\" (\"television series\" OR \"TV series\" OR miniseries OR anime)"
            );
            if let Some(year) = release_year.filter(|&y| (1880..=2100).contains(&y)) {
                q.push(' ');
                q.push_str(&year.to_string());
            }
            q
        }
        EntryKind::Game => {
            let mut q = format!("\"{clean_title}\" (\"video game\" OR \"board game\")");
            if let Some(year) = release_year.filter(|&y| (1950..=2100).contains(&y)) {
                q.push(' ');
                q.push_str(&year.to_string());
            }
            q
        }
        _ => return None,
    };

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

#[must_use]
pub fn select_ranked_media_wikipedia_slugs(
    hits: &[WikipediaSearchHit],
    kind: EntryKind,
    title: &str,
    creators: &[String],
    release_year: Option<i32>,
    limit: usize,
) -> Vec<String> {
    if hits.is_empty() || limit == 0 {
        return Vec::new();
    }
    let mut scored: Vec<(i32, usize, String)> = hits
        .iter()
        .enumerate()
        .filter_map(|(idx, hit)| {
            let score = score_media_wikipedia_hit(hit, kind, title, creators, release_year);
            if score <= 0 {
                return None;
            }
            let slug = hit.title.trim().replace(' ', "_");
            (!slug.is_empty()).then_some((score, idx, slug))
        })
        .collect();

    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    let mut out = Vec::with_capacity(scored.len().min(limit));
    for (_, _, slug) in scored {
        if !out.contains(&slug) {
            out.push(slug);
            if out.len() >= limit {
                break;
            }
        }
    }
    out
}

#[must_use]
pub fn score_media_wikipedia_hit(
    hit: &WikipediaSearchHit,
    kind: EntryKind,
    title: &str,
    creators: &[String],
    release_year: Option<i32>,
) -> i32 {
    if !matches!(kind, EntryKind::Book | EntryKind::Movie | EntryKind::Tv | EntryKind::Game) {
        return 0;
    }
    let norm_target = normalize_media_tokens(title);
    if norm_target.is_empty() {
        return 0;
    }

    let raw_title = hit.title.trim();
    if raw_title.starts_with("List of ")
        || raw_title.starts_with("Category:")
        || raw_title.starts_with("Draft:")
        || raw_title.starts_with("Template:")
        || raw_title.starts_with("Wikipedia:")
        || raw_title.starts_with("Portal:")
    {
        return 0;
    }

    let (base_title, disambiguator) = split_wikipedia_disambiguator(raw_title);
    let lower_base = base_title.to_ascii_lowercase();
    if lower_base.ends_with(" discography")
        || lower_base.ends_with(" filmography")
        || lower_base.ends_with(" bibliography")
        || lower_base.ends_with(" soundtrack")
    {
        return 0;
    }

    let norm_base = normalize_media_tokens(base_title);
    let title_score = title_match_strength(&norm_target, &norm_base);
    if title_score == 0 {
        return 0;
    }

    let norm_disambig = normalize_media_tokens(disambiguator);
    if has_rejected_disambiguator(&norm_disambig, kind) {
        return 0;
    }

    let has_kind_disambig = has_positive_disambiguator(&norm_disambig, kind);
    let disambig_is_pure_year = is_pure_four_digit_year(&norm_disambig);
    if !norm_disambig.is_empty() && !has_kind_disambig && !disambig_is_pure_year {
        return 0;
    }

    let mut score = title_score;
    if let Some(target_year) = release_year {
        let disambig_years = extract_years(disambiguator);
        if !disambig_years.is_empty() {
            let max_diff = if kind == EntryKind::Book { 2 } else { 1 };
            let min_diff =
                disambig_years.iter().map(|&y| target_year.abs_diff(y)).min().unwrap_or(u32::MAX);
            if min_diff > max_diff {
                return 0;
            }
            score += if min_diff == 0 { 22 } else { 10 };
        }
    }

    let clean_snippet = HtmlSanitizer::plain_text_excerpt(&hit.snippet, 1_024);
    let snippet_norm = snippet_clause(&clean_snippet);
    if !has_kind_disambig && is_wrong_kind_clauses("", &snippet_norm, kind) {
        return 0;
    }

    let has_kind_snippet = has_positive_kind_clauses("", &snippet_norm, kind);
    if !has_kind_disambig && !has_kind_snippet {
        return 0;
    }

    if has_kind_disambig {
        score += 18;
        if kind == EntryKind::Movie
            && (contains_word(&norm_disambig, "series")
                || contains_word(&norm_disambig, "franchise"))
        {
            score -= 10;
        }
    }
    if has_kind_snippet {
        score += 8;
    }

    if let Some(target_year) = release_year {
        let snippet_years = extract_years(&clean_snippet);
        if snippet_years.contains(&target_year) {
            score += 14;
        } else if snippet_years.iter().any(|&y| target_year.abs_diff(y) == 1) {
            score += 8;
        }
    }

    let clean_creators: Vec<&str> =
        creators.iter().map(String::as_str).map(str::trim).filter(|c| !c.is_empty()).collect();
    if !clean_creators.is_empty() {
        let norm_snippet = normalize_media_tokens(&clean_snippet);
        if !norm_disambig.is_empty()
            && best_creator_match_in_prose(&clean_creators, &norm_disambig) > 0
        {
            score += 16;
        }
        score += best_creator_match_in_prose(&clean_creators, &norm_snippet);
    }

    score
}

#[must_use]
pub fn parse_wikipedia_media_summary_json(
    raw_json: &str,
    kind: EntryKind,
    require_kind_context: bool,
) -> Option<WikipediaMediaSummary> {
    let base = parse_wikipedia_base_summary(raw_json)?;

    if require_kind_context {
        let desc_clause = primary_opening_clause(&base.description);
        let open_clause = primary_opening_clause(&base.extract_raw);
        if is_wrong_kind_clauses(&desc_clause, &open_clause, kind) {
            return None;
        }
        if !has_positive_kind_clauses(&desc_clause, &open_clause, kind) {
            return None;
        }
    }

    let thumbnail_url = select_wikipedia_media_image(&base.root);
    let extract = (!base.extract_raw.is_empty()).then(|| truncate_summary(&base.extract_raw));
    let clean_description = clean_wikipedia_description(&base.description, 160);
    Some(WikipediaMediaSummary { thumbnail_url, extract, description: clean_description })
}

#[must_use]
pub fn build_itunes_media_search_url(kind: EntryKind, title: &str) -> Option<Url> {
    let bounded_title = bound_query_chars(title, MAX_QUERY_TITLE_CHARS);
    if bounded_title.is_empty() {
        return None;
    }
    let params = match kind {
        EntryKind::Movie => [
            ("term", bounded_title.as_str()),
            ("media", "movie"),
            ("entity", "movie"),
            ("limit", "8"),
        ],
        EntryKind::Tv => [
            ("term", bounded_title.as_str()),
            ("media", "tvShow"),
            ("entity", "tvSeason"),
            ("limit", "25"),
        ],
        _ => return None,
    };
    Url::parse_with_params("https://itunes.apple.com/search", params).ok()
}

#[must_use]
pub fn parse_itunes_media_match(
    raw_json: &str,
    kind: EntryKind,
    title: &str,
    creators: &[String],
    release_year: Option<i32>,
) -> Option<ItunesMediaMatch> {
    if !matches!(kind, EntryKind::Movie | EntryKind::Tv) {
        return None;
    }
    let root = serde_json::from_str::<Value>(raw_json).ok()?;
    let results = root.get("results").and_then(Value::as_array)?;
    let norm_target = normalize_media_tokens(title);
    if norm_target.is_empty() {
        return None;
    }
    let clean_creators: Vec<&str> =
        creators.iter().map(String::as_str).map(str::trim).filter(|c| !c.is_empty()).collect();

    let mut best: Option<(i32, i32, ItunesMediaMatch)> = None;
    for item in results {
        let Some((score, year_tie, matched)) =
            score_itunes_media_item(item, kind, &norm_target, &clean_creators, release_year)
        else {
            continue;
        };
        let replace = best.as_ref().is_none_or(|(best_score, best_year, _)| {
            score > *best_score || (score == *best_score && year_tie < *best_year)
        });
        if replace {
            best = Some((score, year_tie, matched));
        }
    }
    best.map(|(_, _, matched)| matched)
}

fn score_itunes_media_item(
    item: &Value,
    kind: EntryKind,
    norm_target: &str,
    clean_creators: &[&str],
    release_year: Option<i32>,
) -> Option<(i32, i32, ItunesMediaMatch)> {
    match kind {
        EntryKind::Movie => {
            score_itunes_movie_item(item, norm_target, clean_creators, release_year)
        }
        EntryKind::Tv => score_itunes_tv_item(item, norm_target, release_year),
        _ => None,
    }
}

fn score_itunes_movie_item(
    item: &Value,
    norm_target: &str,
    clean_creators: &[&str],
    release_year: Option<i32>,
) -> Option<(i32, i32, ItunesMediaMatch)> {
    if item.get("wrapperType").and_then(Value::as_str) != Some("track")
        || item.get("kind").and_then(Value::as_str) != Some("feature-movie")
    {
        return None;
    }
    let track_name = item.get("trackName").and_then(Value::as_str)?.trim();
    if track_name.is_empty() {
        return None;
    }

    let (base_title, disambig) = split_wikipedia_disambiguator(track_name);
    let title_year = parse_pure_four_digit_year(&normalize_media_tokens(disambig));
    let full_score = title_match_strength(norm_target, &normalize_media_tokens(track_name));
    let base_score = if title_year.is_some() {
        title_match_strength(norm_target, &normalize_media_tokens(base_title))
    } else {
        0
    };
    let title_score = full_score.max(base_score);
    if title_score == 0 {
        return None;
    }

    let thumbnail_url = itunes::upgrade_itunes_artwork_url(item)
        .filter(|u| u.to_ascii_lowercase().starts_with("https://"))?;

    let mut score = title_score;
    if !clean_creators.is_empty()
        && let Some(director) =
            item.get("artistName").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty())
    {
        let creator_score = best_creator_match_against_names(clean_creators, &[director]);
        if creator_score == 0 {
            return None;
        }
        score += creator_score;
    }

    let release_date_year = extract_itunes_release_year(item);
    let effective_year = title_year.or(release_date_year);
    if let (Some(target_year), Some(found_year)) = (release_year, effective_year) {
        let diff = target_year.abs_diff(found_year);
        if diff > 1 {
            return None;
        }
        score += if diff == 0 { 16 } else { 10 };
    }

    let summary = extract_itunes_summary(item);
    Some((score, effective_year.unwrap_or(i32::MAX), ItunesMediaMatch { thumbnail_url, summary }))
}

fn score_itunes_tv_item(
    item: &Value,
    norm_target: &str,
    release_year: Option<i32>,
) -> Option<(i32, i32, ItunesMediaMatch)> {
    if item.get("wrapperType").and_then(Value::as_str) != Some("collection")
        || !item
            .get("collectionType")
            .and_then(Value::as_str)
            .is_some_and(|t| t.eq_ignore_ascii_case("TV Season"))
    {
        return None;
    }

    let coll_name =
        item.get("collectionName").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty());
    let lower_coll = coll_name.map_or_default(str::to_ascii_lowercase);
    if !lower_coll.is_empty()
        && TV_EXTRA_KEYWORDS.iter().any(|kw| lower_coll.contains(kw) && !norm_target.contains(kw))
    {
        return None;
    }

    let title_score = coll_name.map_or_else(
        || {
            item.get("artistName")
                .and_then(Value::as_str)
                .map_or(0, |a| title_match_strength(norm_target, &normalize_media_tokens(a)))
        },
        |coll| {
            title_match_strength(norm_target, &normalize_media_tokens(strip_tv_season_suffix(coll)))
        },
    );
    if title_score == 0 {
        return None;
    }

    let thumbnail_url = itunes::upgrade_itunes_artwork_url(item)
        .filter(|u| u.to_ascii_lowercase().starts_with("https://"))?;

    let mut score = title_score;
    let item_year = extract_itunes_release_year(item);
    let is_complete_series = lower_coll.contains("complete series");
    if let (Some(target_year), Some(found_year)) = (release_year, item_year) {
        if is_complete_series {
            if found_year < target_year {
                return None;
            }
            score += if target_year.abs_diff(found_year) <= 1 { 12 } else { 8 };
        } else {
            let diff = target_year.abs_diff(found_year);
            if diff > 1 {
                return None;
            }
            score += if diff == 0 { 16 } else { 10 };
        }
    }

    if lower_coll.contains("season 1")
        || lower_coll.contains("first season")
        || lower_coll.contains("complete series")
    {
        score += 2;
    }

    let summary = extract_itunes_summary(item);
    Some((score, item_year.unwrap_or(i32::MAX), ItunesMediaMatch { thumbnail_url, summary }))
}

fn extract_itunes_release_year(item: &Value) -> Option<i32> {
    item.get("releaseDate")
        .and_then(Value::as_str)
        .and_then(|d| d.get(..4))
        .and_then(|y| y.parse::<i32>().ok())
        .filter(|&y| (1880..=2100).contains(&y))
}

fn extract_itunes_summary(item: &Value) -> Option<String> {
    item.get("longDescription")
        .or_else(|| item.get("shortDescription"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(truncate_summary)
}

fn strip_tv_season_suffix(raw: &str) -> &str {
    const MARKERS: &[&str] = &[
        ", season ",
        ": season ",
        " - season ",
        " (season ",
        ", series ",
        ": series ",
        " - series ",
        " (series ",
        ", volume ",
        ": volume ",
        " - volume ",
        ", vol. ",
        ": vol. ",
        ", the complete ",
        ": the complete ",
        " - the complete ",
        ", complete ",
        ": complete ",
        " - complete ",
        " (complete ",
        " (miniseries)",
        ", miniseries",
        ": miniseries",
    ];
    let trimmed = raw.trim();
    let lower = trimmed.to_ascii_lowercase();
    if let Some(idx) = MARKERS.iter().filter_map(|m| lower.find(m)).min() {
        let prefix = trimmed[..idx].trim();
        if !prefix.is_empty() {
            return prefix;
        }
    }
    trimmed
}

fn bound_query_chars(raw: &str, max_chars: usize) -> String {
    raw.trim().chars().take(max_chars).collect::<String>().trim().to_owned()
}

fn sanitize_https_public_url(raw: &str) -> Option<String> {
    sanitize_public_http_href(raw)
        .filter(|u| u.to_ascii_lowercase().starts_with("https://"))
        .map(ToOwned::to_owned)
}

fn normalize_media_tokens(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw).replace('&', " and ");
    normalize_artist_tokens(&folded)
}

fn title_match_strength(norm_target: &str, norm_candidate: &str) -> i32 {
    if norm_target.is_empty() || norm_candidate.is_empty() {
        return 0;
    }
    if norm_candidate == norm_target {
        return 24;
    }
    let stripped_target = strip_leading_the(norm_target);
    let stripped_cand = strip_leading_the(norm_candidate);
    if !stripped_target.is_empty() && stripped_target == stripped_cand {
        return 20;
    }
    0
}

fn meaningful_name_tokens(raw: &str) -> Vec<String> {
    normalize_media_tokens(raw)
        .split_whitespace()
        .filter(|tok| tok.chars().count() >= 2 && !IGNORED_NAME_SUFFIXES.contains(tok))
        .map(ToOwned::to_owned)
        .collect()
}

fn extract_surname(raw: &str) -> Option<String> {
    if let Some((before_comma, _)) = raw.split_once(',') {
        let surname_tokens = meaningful_name_tokens(before_comma);
        if let Some(last) = surname_tokens.into_iter().last() {
            return Some(last);
        }
    }
    meaningful_name_tokens(raw).into_iter().last()
}

fn best_creator_match_against_names(entry_creators: &[&str], candidate_names: &[&str]) -> i32 {
    let mut best = 0;
    for &cand in candidate_names {
        let norm_cand = normalize_media_tokens(cand);
        let cand_words: Vec<&str> = norm_cand.split_whitespace().collect();
        if cand_words.is_empty() {
            continue;
        }
        for &creator in entry_creators {
            let tokens = meaningful_name_tokens(creator);
            if tokens.is_empty() {
                continue;
            }
            if tokens.iter().all(|tok| cand_words.contains(&tok.as_str())) {
                best = best.max(24);
                continue;
            }
            if let Some(surname) = extract_surname(creator)
                && cand_words.contains(&surname.as_str())
            {
                best = best.max(16);
            }
        }
    }
    best
}

fn best_creator_match_in_prose(entry_creators: &[&str], norm_prose: &str) -> i32 {
    let prose_words: Vec<&str> = norm_prose.split_whitespace().collect();
    if prose_words.is_empty() {
        return 0;
    }
    let mut best = 0;
    for &creator in entry_creators {
        let tokens = meaningful_name_tokens(creator);
        if tokens.is_empty() {
            continue;
        }
        if tokens.len() >= 2 && tokens.iter().all(|tok| prose_words.contains(&tok.as_str())) {
            best = best.max(14);
            continue;
        }
        if let Some(surname) = extract_surname(creator)
            && surname.chars().count() >= 3
            && prose_words.contains(&surname.as_str())
        {
            best = best.max(8);
        }
    }
    best
}

fn extract_years(text: &str) -> Vec<i32> {
    text.split(|c: char| !c.is_ascii_digit())
        .filter(|tok| tok.len() == 4)
        .filter_map(|tok| tok.parse::<i32>().ok())
        .filter(|&y| (1400..=2100).contains(&y))
        .collect()
}

fn leading_four_digit_year(text: &str) -> Option<i32> {
    let first = text.split_whitespace().next()?;
    let trimmed = first.trim_matches(|c: char| !c.is_ascii_alphanumeric());
    parse_pure_four_digit_year(trimmed)
}

fn parse_pure_four_digit_year(raw: &str) -> Option<i32> {
    if raw.len() == 4 && raw.bytes().all(|b| b.is_ascii_digit()) {
        raw.parse::<i32>().ok().filter(|&y| (1400..=2100).contains(&y))
    } else {
        None
    }
}

fn is_pure_four_digit_year(norm_disambig: &str) -> bool {
    parse_pure_four_digit_year(norm_disambig).is_some()
}

fn has_rejected_disambiguator(norm_disambig: &str, kind: EntryKind) -> bool {
    if norm_disambig.is_empty() {
        return false;
    }
    let words: Vec<&str> = norm_disambig.split_whitespace().collect();
    let rejected = match kind {
        EntryKind::Book => BOOK_REJECTED_DISAMBIG,
        EntryKind::Movie => MOVIE_REJECTED_DISAMBIG,
        EntryKind::Tv => TV_REJECTED_DISAMBIG,
        EntryKind::Game => GAME_REJECTED_DISAMBIG,
        _ => return true,
    };
    if rejected.iter().any(|w| contains_word(norm_disambig, w)) {
        return true;
    }
    if kind == EntryKind::Book {
        if contains_word_sequence(&words, &["visual", "novel"])
            || contains_word_sequence(&words, &["extended", "play"])
        {
            return true;
        }
        if contains_word(norm_disambig, "series")
            && !contains_word_sequence(&words, &["book", "series"])
            && !contains_word_sequence(&words, &["novel", "series"])
        {
            return true;
        }
    }
    false
}

fn has_positive_disambiguator(norm_disambig: &str, kind: EntryKind) -> bool {
    if norm_disambig.is_empty() {
        return false;
    }
    let words: Vec<&str> = norm_disambig.split_whitespace().collect();
    match kind {
        EntryKind::Book => {
            BOOK_DISAMBIG_WORDS.iter().any(|w| contains_word(norm_disambig, w))
                || BOOK_DISAMBIG_PHRASES.iter().any(|phrase| contains_word_sequence(&words, phrase))
        }
        EntryKind::Movie => MOVIE_DISAMBIG_WORDS.iter().any(|w| contains_word(norm_disambig, w)),
        EntryKind::Tv => {
            TV_DISAMBIG_WORDS.iter().any(|w| contains_word(norm_disambig, w))
                || TV_DISAMBIG_PHRASES.iter().any(|phrase| contains_word_sequence(&words, phrase))
        }
        EntryKind::Game => {
            GAME_DISAMBIG_WORDS.iter().any(|w| contains_word(norm_disambig, w))
                || GAME_DISAMBIG_PHRASES.iter().any(|phrase| contains_word_sequence(&words, phrase))
        }
        _ => false,
    }
}

fn is_abbreviation_before_period(token: &str) -> bool {
    let clean = token.trim_start_matches(['"', '\'', '(', '[', '\u{201c}']);
    if clean.is_empty() {
        return false;
    }
    if clean.len() == 1 && clean.as_bytes()[0].is_ascii_alphabetic() {
        return true;
    }
    if COMMON_ABBREVIATIONS.iter().any(|abbr| clean.eq_ignore_ascii_case(abbr)) {
        return true;
    }
    if clean.contains('.')
        && clean.split('.').all(|seg| {
            !seg.is_empty() && seg.len() <= 2 && seg.bytes().all(|b| b.is_ascii_alphabetic())
        })
    {
        return true;
    }
    false
}

fn extract_first_sentence(text: &str) -> &str {
    let bytes = text.as_bytes();
    let mut idx = 0;
    while idx < bytes.len() {
        if bytes[idx] == b'.' && text[idx + 1..].chars().next().is_some_and(char::is_whitespace) {
            let tok_start = text[..idx]
                .char_indices()
                .rfind(|(_, ch)| ch.is_whitespace())
                .map_or(0, |(ws, ch)| ws + ch.len_utf8());
            let prev_tok = &text[tok_start..idx];
            if !is_abbreviation_before_period(prev_tok) {
                return &text[..idx];
            }
        }
        idx += 1;
    }
    text
}

fn strip_adaptation_tail(bounded: &str) -> String {
    let norm = normalize_media_tokens(bounded);
    let words: Vec<&str> = norm.split_whitespace().collect();
    let cutoff = words
        .windows(2)
        .enumerate()
        .skip(1)
        .find_map(|(pos, w)| {
            matches!(w, ["based", "on"] | ["adapted", "from" | "into"] | ["inspired", "by"])
                .then_some(pos)
        })
        .unwrap_or(words.len());
    words[..cutoff].join(" ")
}

fn primary_opening_clause(text: &str) -> String {
    let first_sentence = extract_first_sentence(text);
    let bounded: String = first_sentence.chars().take(MAX_LEAD_CLAUSE_CHARS).collect();
    strip_adaptation_tail(&bounded)
}

fn snippet_clause(text: &str) -> String {
    let bounded: String = text.chars().take(MAX_SNIPPET_CLAUSE_CHARS).collect();
    strip_adaptation_tail(&bounded)
}

fn has_any_phrase(words: &[&str], phrases: &[&[&str]]) -> bool {
    phrases.iter().any(|phrase| contains_word_sequence(words, phrase))
}

fn has_strong_book_clause(words: &[&str]) -> bool {
    const BOOK_WORDS: &[&str] = &[
        "novel",
        "novella",
        "memoir",
        "biography",
        "autobiography",
        "monograph",
        "nonfiction",
        "textbook",
        "treatise",
        "anthology",
        "handbook",
        "novelization",
        "manga",
        "poem",
        "poems",
        "poetry",
    ];
    const BOOK_PHRASES: &[&[&str]] = &[
        &["non", "fiction"],
        &["graphic", "novel"],
        &["light", "novel"],
        &["short", "story"],
        &["short", "stories"],
        &["is", "a", "book"],
        &["was", "a", "book"],
        &["book", "by"],
        &["book", "written"],
        &["novel", "series"],
        &["book", "series"],
        &["biography", "of"],
        &["biography", "by"],
        &["essay", "collection"],
        &["collection", "of", "essays"],
        &["poetry", "collection"],
        &["epic", "poem"],
        &["narrative", "poem"],
        &["written", "and", "illustrated"],
        &["comic", "series"],
        &["comic", "book", "series"],
        &["comic", "book", "limited", "series"],
        &["is", "a", "comic"],
        &["is", "a", "play"],
        &["was", "a", "play"],
        &["stage", "play"],
        &["play", "by"],
        &["tragedy", "by"],
    ];
    if has_any_phrase(words, BOOK_EXCLUDED) {
        return false;
    }
    let ends_with_comics_publisher = matches!(words.last().copied(), Some("comics"))
        && words
            .len()
            .checked_sub(2)
            .and_then(|idx| words.get(idx).copied())
            .is_some_and(|prev| matches!(prev, "marvel" | "dc"));
    let ends_with_bare_book_word = match words.last().copied() {
        Some("comics") => !ends_with_comics_publisher && !words.contains(&"superhero"),
        Some("comic") => !words.contains(&"superhero"),
        Some(
            "book" | "novel" | "memoir" | "monograph" | "manga" | "poem" | "poetry" | "biography"
            | "play",
        ) => true,
        _ => false,
    };
    words.iter().any(|w| BOOK_WORDS.contains(w))
        || has_any_phrase(words, BOOK_PHRASES)
        || ends_with_bare_book_word
}

fn has_strong_movie_clause(words: &[&str]) -> bool {
    const MOVIE_REJECTED: &[&[&str]] =
        &[&["film", "score"], &["film", "soundtrack"], &["soundtrack", "album"]];
    const MOVIE_PHRASES: &[&[&str]] = &[
        &["feature", "film"],
        &["animated", "film"],
        &["documentary", "film"],
        &["short", "film"],
        &["silent", "film"],
        &["motion", "picture"],
        &["directed", "by"],
        &["film", "by"],
        &["film", "directed"],
        &["is", "a", "film"],
        &["is", "a", "movie"],
    ];
    if has_any_phrase(words, MOVIE_REJECTED)
        || words.iter().any(|w| EXPLICIT_TV_WORDS.contains(w))
        || has_any_phrase(words, EXPLICIT_TV_PHRASES)
        || matches!(words.last().copied(), Some("soundtrack" | "score" | "album"))
    {
        return false;
    }
    has_any_phrase(words, MOVIE_PHRASES)
        || words.contains(&"film")
        || words.contains(&"movie")
        || words.contains(&"cinema")
}

fn has_strong_tv_clause(words: &[&str]) -> bool {
    const TV_REJECTED: &[&[&str]] =
        &[&["television", "film"], &["tv", "film"], &["anime", "film"], &["episode", "of"]];
    if has_any_phrase(words, TV_REJECTED) || words.last().copied() == Some("episode") {
        return false;
    }
    if words.iter().any(|w| EXPLICIT_TV_WORDS.contains(w))
        || has_any_phrase(words, EXPLICIT_TV_PHRASES)
    {
        return true;
    }
    if words.contains(&"film") || words.contains(&"movie") {
        return false;
    }
    words.contains(&"anime") || words.contains(&"television")
}

fn has_strong_game_clause(words: &[&str]) -> bool {
    const GAME_WORDS: &[&str] = &[
        "platformer",
        "roguelike",
        "roguelite",
        "metroidvania",
        "gameplay",
        "mmorpg",
        "jrpg",
        "wargame",
    ];
    const GAME_PHRASES: &[&[&str]] = &[
        &["video", "game"],
        &["board", "game"],
        &["card", "game"],
        &["tabletop", "game"],
        &["computer", "game"],
        &["mobile", "game"],
        &["console", "game"],
        &["role", "playing", "game"],
        &["action", "role", "playing"],
        &["tactical", "role", "playing"],
        &["visual", "novel"],
        &["survival", "horror", "game"],
        &["action", "adventure", "game"],
        &["first", "person", "shooter"],
        &["third", "person", "shooter"],
        &["real", "time", "strategy"],
        &["turn", "based", "strategy"],
        &["tower", "defense"],
        &["battle", "royale"],
        &["adventure", "game"],
        &["strategy", "game"],
        &["puzzle", "game"],
        &["racing", "game"],
        &["fighting", "game"],
        &["indie", "game"],
        &["arcade", "game"],
        &["sandbox", "game"],
        &["simulation", "game"],
        &["stealth", "game"],
        &["rhythm", "game"],
        &["sports", "game"],
        &["horror", "game"],
        &["party", "game"],
    ];
    let has_explicit_screen_medium = words.contains(&"film")
        || words.contains(&"movie")
        || has_any_phrase(words, &[&["television", "series"], &["tv", "series"]]);
    if has_explicit_screen_medium
        && !has_any_phrase(words, &[&["video", "game"], &["board", "game"]])
    {
        return false;
    }
    words.iter().any(|w| GAME_WORDS.contains(w))
        || has_any_phrase(words, GAME_PHRASES)
        || words.last().copied() == Some("game")
}

fn is_music_clause(words: &[&str]) -> bool {
    const MUSIC_PHRASES: &[&[&str]] = &[
        &["studio", "album"],
        &["live", "album"],
        &["compilation", "album"],
        &["debut", "album"],
        &["soundtrack", "album"],
        &["extended", "play"],
        &["film", "score"],
        &["is", "an", "album"],
        &["is", "a", "song"],
        &["is", "a", "single"],
        &["is", "an", "ep"],
        &["ep", "by"],
        &["album", "by"],
        &["song", "by"],
        &["single", "by"],
        &["pop", "song"],
        &["rock", "song"],
        &["rock", "band"],
        &["is", "a", "band"],
    ];
    has_any_phrase(words, MUSIC_PHRASES)
        || matches!(
            words.last().copied(),
            Some(
                "album" | "song" | "single" | "ep" | "soundtrack" | "band" | "musician" | "singer"
            )
        )
}

fn is_wrong_kind_clauses(desc_clause: &str, open_clause: &str, kind: EntryKind) -> bool {
    let desc_words: Vec<&str> = desc_clause.split_whitespace().collect();
    let open_words: Vec<&str> = open_clause.split_whitespace().collect();

    let is_self_kind = |words: &[&str]| match kind {
        EntryKind::Book => has_strong_book_clause(words),
        EntryKind::Movie => has_strong_movie_clause(words),
        EntryKind::Tv => has_strong_tv_clause(words),
        EntryKind::Game => has_strong_game_clause(words),
        _ => false,
    };

    let check_words = |words: &[&str]| -> bool {
        if words.is_empty() {
            return false;
        }
        if is_music_clause(words) {
            return true;
        }
        match kind {
            EntryKind::Book => {
                has_strong_movie_clause(words)
                    || has_strong_tv_clause(words)
                    || has_strong_game_clause(words)
            }
            EntryKind::Movie => {
                has_strong_book_clause(words)
                    || has_strong_tv_clause(words)
                    || has_strong_game_clause(words)
                    || matches!(words.last().copied(), Some("manga" | "play"))
            }
            EntryKind::Tv => {
                has_strong_movie_clause(words)
                    || has_strong_book_clause(words)
                    || has_strong_game_clause(words)
                    || has_any_phrase(
                        words,
                        &[
                            &["episode", "of"],
                            &["television", "film"],
                            &["tv", "film"],
                            &["anime", "film"],
                        ],
                    )
                    || matches!(words.last().copied(), Some("episode" | "manga"))
            }
            EntryKind::Game => {
                has_strong_movie_clause(words)
                    || has_strong_tv_clause(words)
                    || has_strong_book_clause(words)
                    || matches!(words.last().copied(), Some("manga"))
            }
            _ => true,
        }
    };

    if !desc_words.is_empty() {
        if is_self_kind(&desc_words) {
            return false;
        }
        if check_words(&desc_words) {
            return true;
        }
    }
    if is_self_kind(&open_words) {
        return false;
    }
    check_words(&open_words)
}

fn has_positive_kind_clauses(desc_clause: &str, open_clause: &str, kind: EntryKind) -> bool {
    let combined = format!("{desc_clause} {open_clause}");
    let words: Vec<&str> = combined.split_whitespace().collect();
    if words.is_empty() {
        return false;
    }

    match kind {
        EntryKind::Book => {
            if has_any_phrase(&words, BOOK_EXCLUDED) {
                return false;
            }
            has_strong_book_clause(&words)
                || words.contains(&"book")
                || has_any_phrase(
                    &words,
                    &[&["written", "by"], &["first", "published"], &["published", "in"]],
                )
        }
        EntryKind::Movie => {
            has_strong_movie_clause(&words)
                || words.contains(&"screenplay")
                || words.contains(&"starring")
                || words.contains(&"theatrical")
                || has_any_phrase(&words, &[&["box", "office"]])
        }
        EntryKind::Tv => {
            has_strong_tv_clause(&words)
                || words.contains(&"broadcast")
                || words.contains(&"aired")
                || words.contains(&"showrunner")
                || has_any_phrase(&words, &[&["tv", "series"], &["television", "series"]])
        }
        EntryKind::Game => {
            has_strong_game_clause(&words)
                || has_any_phrase(
                    &words,
                    &[
                        &["single", "player"],
                        &["game", "designer"],
                        &["game", "director"],
                        &["game", "engine"],
                    ],
                )
                || words.contains(&"multiplayer")
        }
        _ => false,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::service::enrich::wikipedia::sanitize_wikipedia_media_image_url;

    #[test]
    fn test_openlibrary_isbn_lookup_equivalence_and_default_false() {
        let (clean, url) = build_openlibrary_isbn_search_url("978-0-441-17271-9").unwrap();
        assert_eq!(clean, "9780441172719");
        assert!(url.as_str().starts_with("https://openlibrary.org/search.json?"));
        assert!(url.query_pairs().any(|(k, v)| k == "isbn" && v == "9780441172719"));
        assert!(url.query_pairs().any(|(k, v)| k == "fields" && v.contains("subtitle")));
        assert!(build_openlibrary_isbn_search_url("not-an-isbn").is_none());

        assert_eq!(extract_openlibrary_work_key("/works/OL893415W").as_deref(), Some("OL893415W"));
        assert_eq!(extract_openlibrary_work_key("OL42W").as_deref(), Some("OL42W"));
        assert_eq!(extract_openlibrary_work_key("/books/OL893415M"), None);
        assert_eq!(extract_openlibrary_work_key("/works/OLbadW"), None);

        // ISBN-10 ("0441172717") matches equivalent ISBN-13 ("9780441172719"), prefers cover,
        // and appends `?default=false`.
        let json = r#"{"docs":[
            {"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,"cover_i":0,"key":"/works/OL1W","isbn":["9780441172719"]},
            {"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,"cover_i":8231990,"key":"/works/OL893415W","isbn":["0441172717"]}
        ]}"#;
        let matched = parse_openlibrary_isbn_match(json, "9780441172719", "Dune").unwrap();
        assert_eq!(
            matched.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/8231990-L.jpg?default=false")
        );
        assert_eq!(matched.openlibrary_key.as_deref(), Some("OL893415W"));

        // Non-matching ISBN list must be rejected even if title matches.
        let wrong_isbn_json = r#"{"docs":[
            {"title":"Dune","cover_i":8231990,"key":"/works/OL893415W","isbn":["9780262033848"]}
        ]}"#;
        assert!(parse_openlibrary_isbn_match(wrong_isbn_json, "9780441172719", "Dune").is_none());
    }

    #[test]
    fn test_openlibrary_title_scoring_cover_preference_subtitle_and_short_guard() {
        // Cover-bearing verified match strictly beats a coverless exact-year edition.
        let cover_pref_json = r#"{"docs":[
            {"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":1965,"key":"/works/OL1W"},
            {"title":"The Dune","author_name":["F. Herbert"],"first_publish_year":1966,"cover_i":444,"key":"/works/OL444W"}
        ]}"#;
        let preferred = parse_openlibrary_title_match(
            cover_pref_json,
            "Dune",
            &["Frank Herbert".to_owned()],
            Some(1965),
        )
        .unwrap();
        assert_eq!(
            preferred.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/444-L.jpg?default=false")
        );

        // Subtitle field matches `title + subtitle`.
        let subtitle_json = r#"{"docs":[
            {"title":"Sapiens","subtitle":"A Brief History of Humankind","author_name":["Yuval Noah Harari"],"first_publish_year":2011,"cover_i":555,"key":"/works/OL555W"}
        ]}"#;
        let sub_match = parse_openlibrary_title_match(
            subtitle_json,
            "Sapiens: A Brief History of Humankind",
            &["Yuval Noah Harari".to_owned()],
            Some(2011),
        )
        .unwrap();
        assert_eq!(
            sub_match.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/555-L.jpg?default=false")
        );

        // Short single-word title without creator or year is rejected; leading-"The" without
        // creator/year also rejected.
        let short_json = r#"{"docs":[
            {"title":"It","author_name":["Stephen King"],"first_publish_year":1986,"cover_i":777,"key":"/works/OL777W"},
            {"title":"The Road","author_name":["Cormac McCarthy"],"first_publish_year":2006,"cover_i":888,"key":"/works/OL888W"}
        ]}"#;
        assert!(parse_openlibrary_title_match(short_json, "It", &[], None).is_none());
        assert!(parse_openlibrary_title_match(short_json, "Road", &[], None).is_none());
        // With author/year, short title succeeds cleanly!
        assert!(
            parse_openlibrary_title_match(
                short_json,
                "It",
                &["Stephen King".to_owned()],
                Some(1986),
            )
            .is_some()
        );

        // Wrong author and wrong year (> ±2 yrs) are rejected.
        let wrong_year = r#"{"docs":[
            {"title":"Dune","author_name":["Frank Herbert"],"first_publish_year":2020,"cover_i":333,"key":"/works/OL333W"}
        ]}"#;
        assert!(
            parse_openlibrary_title_match(
                wrong_year,
                "Dune",
                &["Frank Herbert".to_owned()],
                Some(1965),
            )
            .is_none()
        );
        assert!(
            parse_openlibrary_title_match(
                cover_pref_json,
                "Dune",
                &["Isaac Asimov".to_owned()],
                Some(1965),
            )
            .is_none()
        );
    }

    #[test]
    fn test_wikipedia_media_disambiguation_and_cross_kind_rejection() {
        let dune_hits = vec![
            WikipediaSearchHit {
                title: "Dune".to_owned(),
                snippet: "Dune is a 1965 epic science fiction novel by American author Frank Herbert."
                    .to_owned(),
            },
            WikipediaSearchHit {
                title: "Dune (1984 film)".to_owned(),
                snippet: "Dune is a 1984 American epic space opera film directed by David Lynch."
                    .to_owned(),
            },
            WikipediaSearchHit {
                title: "Dune (2021 film)".to_owned(),
                snippet: "Dune is a 2021 American epic science fiction film directed by Denis Villeneuve."
                    .to_owned(),
            },
            WikipediaSearchHit {
                title: "Dune (video game)".to_owned(),
                snippet: "Dune is a 1992 adventure strategy video game developed by Cryo Interactive."
                    .to_owned(),
            },
            WikipediaSearchHit {
                title: "Dune (album)".to_owned(),
                snippet: "Dune is a 1979 studio album by Klaus Schulze.".to_owned(),
            },
        ];

        assert_eq!(
            select_ranked_media_wikipedia_slugs(
                &dune_hits,
                EntryKind::Movie,
                "Dune",
                &["Denis Villeneuve".to_owned()],
                Some(2021),
                2,
            ),
            vec!["Dune_(2021_film)".to_owned()]
        );
        assert_eq!(
            score_media_wikipedia_hit(
                &dune_hits[0],
                EntryKind::Movie,
                "Dune",
                &["Denis Villeneuve".to_owned()],
                Some(2021),
            ),
            0
        );
        assert_eq!(
            score_media_wikipedia_hit(
                &dune_hits[1],
                EntryKind::Movie,
                "Dune",
                &["Denis Villeneuve".to_owned()],
                Some(2021),
            ),
            0
        );
        assert_eq!(
            score_media_wikipedia_hit(&dune_hits[4], EntryKind::Movie, "Dune", &[], None),
            0
        );
        assert_eq!(
            select_ranked_media_wikipedia_slugs(
                &dune_hits,
                EntryKind::Book,
                "Dune",
                &["Frank Herbert".to_owned()],
                Some(1965),
                2,
            ),
            vec!["Dune".to_owned()]
        );
        assert_eq!(
            select_ranked_media_wikipedia_slugs(
                &dune_hits,
                EntryKind::Game,
                "Dune",
                &[],
                Some(1992),
                2,
            ),
            vec!["Dune_(video_game)".to_owned()]
        );
    }

    #[test]
    fn test_wikipedia_abbreviations_mid_paragraph_snippets_and_special_slugs() {
        // Abbreviations in titles/extracts must not truncate the opening sentence.
        for (kind, extract) in [
            (
                EntryKind::Tv,
                "Mr. Robot is an American drama thriller television series created by Sam Esmail. It stars Rami Malek.",
            ),
            (
                EntryKind::Movie,
                "Dr. Strangelove is a 1964 political satire black comedy film directed by Stanley Kubrick.",
            ),
            (
                EntryKind::Movie,
                "L.A. Confidential is a 1997 American neo-noir crime film directed by Curtis Hanson.",
            ),
            (
                EntryKind::Movie,
                "E.T. the Extra-Terrestrial is a 1982 science fiction film directed by Steven Spielberg.",
            ),
            (
                EntryKind::Book,
                "Mrs. Dalloway is a novel by Virginia Woolf published on 14 May 1925.",
            ),
        ] {
            let json = serde_json::json!({
                "type": "standard",
                "description": "",
                "extract": extract,
            })
            .to_string();
            assert!(
                parse_wikipedia_media_summary_json(&json, kind, true).is_some(),
                "expected abbreviation extract to pass for {kind:?}: {extract}"
            );
        }

        // Mid-paragraph Wikipedia search snippet with a leading period still matches!
        let mid_para_hit = WikipediaSearchHit {
            title: "Breaking Bad".to_owned(),
            snippet: "series. Breaking Bad is an American crime drama television series created by Vince Gilligan.".to_owned(),
        };
        assert!(
            score_media_wikipedia_hit(
                &mid_para_hit,
                EntryKind::Tv,
                "Breaking Bad",
                &[],
                Some(2008)
            ) > 0
        );

        // Special characters `#`, `?`, `%` are encoded intact in summary URLs without corruption.
        assert_eq!(
            build_wikipedia_summary_url("#Alive").unwrap().as_str(),
            "https://en.wikipedia.org/api/rest_v1/page/summary/%23Alive"
        );
        assert_eq!(
            build_wikipedia_summary_url("Who_Framed_Roger_Rabbit?").unwrap().as_str(),
            "https://en.wikipedia.org/api/rest_v1/page/summary/Who_Framed_Roger_Rabbit%3F"
        );
    }

    #[test]
    fn test_wikipedia_kind_context_edge_cases_and_remake_year_rejection() {
        // Plays, poems, manga, and biographies pass for Book.
        for extract in [
            "Waiting for Godot is a play by Samuel Beckett.",
            "The Odyssey is one of two major ancient Greek epic poems attributed to Homer.",
            "Berserk is a Japanese manga series written and illustrated by Kentaro Miura.",
            "Steve Jobs is the authorized self-titled biography of Apple co-founder Steve Jobs.",
        ] {
            let json = serde_json::json!({"type": "standard", "extract": extract}).to_string();
            assert!(
                parse_wikipedia_media_summary_json(&json, EntryKind::Book, true).is_some(),
                "expected Book match for: {extract}"
            );
        }

        // TV miniseries referencing a film in the same opening sentence still matches TV!
        let tv_spinoff = r#"{
            "type":"standard",
            "description":"2024 American television miniseries",
            "extract":"The Penguin is an American crime drama miniseries, a spin-off from the film The Batman."
        }"#;
        assert!(parse_wikipedia_media_summary_json(tv_spinoff, EntryKind::Tv, true).is_some());

        // Non-game software ("developed by") and academic press ("published by") must NOT match Game.
        let software = r#"{
            "type":"standard",
            "description":"General-purpose programming language",
            "extract":"Rust is a general-purpose programming language developed by Graydon Hoare."
        }"#;
        let press = r#"{
            "type":"standard",
            "description":"Academic periodical",
            "extract":"Mind is a quarterly peer-reviewed journal published by Oxford University Press."
        }"#;
        assert!(parse_wikipedia_media_summary_json(software, EntryKind::Game, true).is_none());
        assert!(parse_wikipedia_media_summary_json(press, EntryKind::Game, true).is_none());

        // Remake year rejection when `description` omits the year ("Suspiria" 1977 vs 2018).
        let suspiria_1977 = WikipediaMediaSummary {
            thumbnail_url: Some("https://upload.wikimedia.org/orig/Suspiria1977.jpg".to_owned()),
            extract: Some(
                "Suspiria is a 1977 Italian supernatural horror film directed by Dario Argento."
                    .to_owned(),
            ),
            description: Some("Italian supernatural horror film by Dario Argento".to_owned()),
        };
        assert!(!wikipedia_summary_matches_year(
            &suspiria_1977,
            EntryKind::Movie,
            "Suspiria",
            2018
        ));
        assert!(wikipedia_summary_matches_year(&suspiria_1977, EntryKind::Movie, "Suspiria", 1977));

        // Movie whose title itself contains a year ("2001: A Space Odyssey", 1968) still passes!
        let odyssey = WikipediaMediaSummary {
            thumbnail_url: None,
            extract: Some(
                "2001: A Space Odyssey is a 1968 epic science fiction film directed by Stanley Kubrick."
                    .to_owned(),
            ),
            description: Some("Science fiction film by Stanley Kubrick".to_owned()),
        };
        assert!(wikipedia_summary_matches_year(
            &odyssey,
            EntryKind::Movie,
            "2001: A Space Odyssey",
            1968
        ));
    }

    #[test]
    fn test_wikipedia_summary_image_selection_tif_fallback_and_tiny_rejection() {
        // Prefers originalimage when width in 200..=1400.
        let good_orig = r#"{
            "type":"standard",
            "description":"2021 science fiction film by Denis Villeneuve",
            "extract":"Dune is a 2021 American epic science fiction film directed by Denis Villeneuve, based on the 1965 novel.",
            "thumbnail":{"source":"https://upload.wikimedia.org/thumb/220px-Dune.jpg","width":220},
            "originalimage":{"source":"https://upload.wikimedia.org/orig/Dune_poster.jpg","width":320}
        }"#;
        let parsed = parse_wikipedia_media_summary_json(good_orig, EntryKind::Movie, true).unwrap();
        assert_eq!(
            parsed.thumbnail_url.as_deref(),
            Some("https://upload.wikimedia.org/orig/Dune_poster.jpg")
        );
        assert!(parse_wikipedia_media_summary_json(good_orig, EntryKind::Book, true).is_none());

        // Non-browser `.tif` original falls back cleanly to Wikimedia's rasterized `.jpg` thumbnail!
        let tif_orig = r#"{
            "type":"standard",
            "description":"1965 science fiction novel by Frank Herbert",
            "extract":"Dune is a 1965 science fiction novel by American author Frank Herbert.",
            "thumbnail":{"source":"https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Dune.tif/lossy-page1-330px-Dune.tif.jpg","width":330},
            "originalimage":{"source":"https://upload.wikimedia.org/wikipedia/commons/a/ab/Dune.tif","width":800}
        }"#;
        let parsed_tif =
            parse_wikipedia_media_summary_json(tif_orig, EntryKind::Book, true).unwrap();
        assert_eq!(
            parsed_tif.thumbnail_url.as_deref(),
            Some(
                "https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/Dune.tif/lossy-page1-330px-Dune.tif.jpg"
            )
        );

        // Tiny `< 200px` originalimage must NOT fall through to thumbnail; `< 120px` thumbnail rejected.
        let tiny_orig = r#"{
            "type":"standard",
            "description":"2021 film",
            "extract":"Tiny is a 2021 film.",
            "thumbnail":{"source":"https://upload.wikimedia.org/thumb/Tiny.jpg","width":150},
            "originalimage":{"source":"https://upload.wikimedia.org/orig/Tiny.jpg","width":150}
        }"#;
        assert_eq!(
            parse_wikipedia_media_summary_json(tiny_orig, EntryKind::Movie, true)
                .unwrap()
                .thumbnail_url,
            None
        );
        let tiny_thumb = r#"{
            "type":"standard",
            "description":"2021 film",
            "extract":"Tiny is a 2021 film.",
            "thumbnail":{"source":"https://upload.wikimedia.org/thumb/Tiny.jpg","width":80}
        }"#;
        assert_eq!(
            parse_wikipedia_media_summary_json(tiny_thumb, EntryKind::Movie, true)
                .unwrap()
                .thumbnail_url,
            None
        );

        // Rejects non-raster formats, SVGs, placeholders, and insecure/private URLs.
        for bad in [
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Scan.tif",
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Scan.tiff",
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Book.djvu",
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Art.xcf",
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Doc.pdf",
            "https://upload.wikimedia.org/wikipedia/commons/9/99/Question_book-new.svg",
            "https://upload.wikimedia.org/wikipedia/commons/thumb/9/99/Question_book-new.svg/250px-Question_book-new.svg.png",
            "https://upload.wikimedia.org/wikipedia/commons/4/4a/Commons-logo.svg",
            "https://upload.wikimedia.org/wikipedia/commons/a/ab/Wiki_letter_w.png",
            "https://upload.wikimedia.org/wikipedia/commons/c/c3/Flag_of_France.png",
            "https://upload.wikimedia.org/wikipedia/commons/e/e0/Symbol_question.png",
            "https://upload.wikimedia.org/wikipedia/commons/a/ac/No_image_available.png",
            "https://upload.wikimedia.org/favicon.ico",
            "http://upload.wikimedia.org/insecure.jpg",
            "https://127.0.0.1/ssrf.jpg",
        ] {
            assert!(
                sanitize_wikipedia_media_image_url(bad).is_none(),
                "expected image URL to be rejected: {bad}"
            );
        }
    }

    #[test]
    fn test_itunes_movie_remake_year_missing_fields_and_tv_spinoffs() {
        // Missing wrapperType/kind must be rejected; `(YYYY)` movie remakes match & validate year;
        // `100x100mv` upgrades safely in trailing path segment only.
        let movie_json = r#"{"resultCount":4,"results":[
            {"trackName":"Suspiria","artistName":"Luca Guadagnino","releaseDate":"2018-10-26T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/missing/100x100bb.jpg"},
            {"wrapperType":"track","kind":"feature-movie","trackName":"Suspiria (1977)","artistName":"Dario Argento","releaseDate":"1977-02-01T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/1977/100x100bb.jpg"},
            {"wrapperType":"track","kind":"feature-movie","trackName":"Suspiria (2018)","artistName":"Luca Guadagnino","releaseDate":"2018-10-26T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/2018/100x100mv.jpg"}
        ]}"#;
        let remake = parse_itunes_media_match(
            movie_json,
            EntryKind::Movie,
            "Suspiria",
            &["Luca Guadagnino".to_owned()],
            Some(2018),
        )
        .unwrap();
        assert_eq!(remake.thumbnail_url, "https://is1-ssl.mzstatic.com/2018/600x600mv.jpg");

        // Missing wrapperType/kind item alone must be rejected.
        let incomplete_movie = r#"{"resultCount":1,"results":[
            {"trackName":"Suspiria","artistName":"Luca Guadagnino","releaseDate":"2018-10-26T07:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/missing/100x100bb.jpg"}
        ]}"#;
        assert!(
            parse_itunes_media_match(
                incomplete_movie,
                EntryKind::Movie,
                "Suspiria",
                &[],
                Some(2018)
            )
            .is_none()
        );

        // TV: rejects spinoffs/minisodes even when artistName matches, handles case-insensitive
        // season suffix, and allows Complete Series box sets released after premiere year.
        let tv_json = r#"{"resultCount":3,"results":[
            {"wrapperType":"collection","collectionType":"TV Season","artistName":"Breaking Bad","collectionName":"Breaking Bad: Minisodes","releaseDate":"2009-01-01T08:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/mini/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"TV Season","artistName":"Breaking Bad","collectionName":"Better Call Saul, Season 1","releaseDate":"2015-02-08T08:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/bcs/100x100bb.jpg"},
            {"wrapperType":"collection","collectionType":"TV Season","artistName":"Breaking Bad","collectionName":"Breaking Bad: Complete Series","releaseDate":"2013-09-30T08:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/complete/100x100bb.jpg"}
        ]}"#;
        let tv_match =
            parse_itunes_media_match(tv_json, EntryKind::Tv, "Breaking Bad", &[], Some(2008))
                .unwrap();
        assert_eq!(tv_match.thumbnail_url, "https://is1-ssl.mzstatic.com/complete/600x600bb.jpg");

        // Spinoff alone must return None.
        let spinoff_only = r#"{"resultCount":1,"results":[
            {"wrapperType":"collection","collectionType":"TV Season","artistName":"Breaking Bad","collectionName":"Breaking Bad: Minisodes","releaseDate":"2008-05-01T08:00:00Z","artworkUrl100":"https://is1-ssl.mzstatic.com/mini/100x100bb.jpg"}
        ]}"#;
        assert!(
            parse_itunes_media_match(spinoff_only, EntryKind::Tv, "Breaking Bad", &[], Some(2008))
                .is_none()
        );
    }

    #[test]
    fn test_query_hygiene_bounds_and_kind_hints() {
        let long_title = format!("{}\\quote\"", "A".repeat(200));
        let ol_url =
            build_openlibrary_title_search_url(&long_title, Some(&"B".repeat(120))).unwrap();
        let ol_title_param = ol_url.query_pairs().find(|(k, _)| k == "title").unwrap().1;
        let ol_author_param = ol_url.query_pairs().find(|(k, _)| k == "author").unwrap().1;
        assert!(ol_title_param.chars().count() <= MAX_QUERY_TITLE_CHARS);
        assert!(ol_author_param.chars().count() <= MAX_QUERY_CREATOR_CHARS);

        // Movie with no release_year includes director; TV and Game include release_year; `\` stripped.
        let movie_url = build_wikipedia_media_search_url(
            EntryKind::Movie,
            r#"Arrival \ "Cut""#,
            &["Denis Villeneuve".to_owned()],
            None,
        )
        .unwrap();
        let movie_q = movie_url.query_pairs().find(|(k, _)| k == "srsearch").unwrap().1;
        assert!(movie_q.contains("Denis Villeneuve"));
        assert!(!movie_q.contains('\\'));

        let tv_url =
            build_wikipedia_media_search_url(EntryKind::Tv, "Severance", &[], Some(2022)).unwrap();
        let tv_q = tv_url.query_pairs().find(|(k, _)| k == "srsearch").unwrap().1;
        assert!(tv_q.contains("2022"));

        let game_url =
            build_wikipedia_media_search_url(EntryKind::Game, "Hades", &[], Some(2020)).unwrap();
        let game_q = game_url.query_pairs().find(|(k, _)| k == "srsearch").unwrap().1;
        assert!(game_q.contains("2020"));

        // Book query includes biography/manga/comic/play/poem AND stays <= 300 CirrusSearch chars.
        let max_book_url = build_wikipedia_media_search_url(
            EntryKind::Book,
            &"X".repeat(250),
            &["Y".repeat(120)],
            Some(2024),
        )
        .unwrap();
        let book_q = max_book_url.query_pairs().find(|(k, _)| k == "srsearch").unwrap().1;
        assert!(
            book_q.contains("biography") && book_q.contains("manga") && book_q.contains("poem")
        );
        assert!(
            book_q.chars().count() <= 300,
            "Book CirrusSearch query exceeded 300 chars: {}",
            book_q.chars().count()
        );

        // iTunes TV search uses limit=25 so long-running shows include Season 1 / Complete Series.
        let itunes_tv = build_itunes_media_search_url(EntryKind::Tv, "The Simpsons").unwrap();
        assert!(itunes_tv.query_pairs().any(|(k, v)| k == "limit" && v == "25"));
    }

    #[test]
    fn test_unicode_whitespace_extract_first_sentence_and_title_start_adaptation() {
        // Multi-byte Unicode whitespace (`\u{00A0}` NBSP and `\u{3000}` ideographic space) before
        // `". "` must NEVER panic and must still recognize abbreviations like `Mr.`.
        let nbsp = "Title\u{00A0}Mr. Robot is an American television series. Second sentence.";
        assert_eq!(
            extract_first_sentence(nbsp),
            "Title\u{00A0}Mr. Robot is an American television series"
        );
        let ideographic = "作品\u{3000}Dr. Strangelove is a 1964 film.\u{00A0}More text.";
        assert_eq!(
            extract_first_sentence(ideographic),
            "作品\u{3000}Dr. Strangelove is a 1964 film"
        );

        // Titles starting with "Based on ..." must not be truncated to empty by strip_adaptation_tail.
        let based_on_tv = r#"{
            "type":"standard",
            "description":"2023 American comedy thriller television series",
            "extract":"Based on a True Story is a 2023 American comedy thriller television series created by Craig Rosenberg."
        }"#;
        assert!(parse_wikipedia_media_summary_json(based_on_tv, EntryKind::Tv, true).is_some());
    }

    #[test]
    fn test_cross_medium_rejections_characters_eps_action_adventure_and_desc_authority() {
        // Spider-Man / Marvel / DC superhero characters and EPs must NOT pass Book!
        for bad_book in [
            r#"{"type":"standard","description":"Comic book character","extract":"Spider-Man is a comic book character created by Stan Lee."}"#,
            r#"{"type":"standard","description":"Superhero published by Marvel Comics","extract":"Wolverine is a fictional superhero appearing in American comic books published by Marvel Comics."}"#,
            r#"{"type":"standard","description":"1994 EP by Alice in Chains","extract":"Jar of Flies is an extended play by Alice in Chains, written by Jerry Cantrell."}"#,
        ] {
            assert!(
                parse_wikipedia_media_summary_json(bad_book, EntryKind::Book, true).is_none(),
                "expected Book rejection for: {bad_book}"
            );
        }

        // Disambiguator rejections for Book: character, visual novel, extended play.
        for (title, snippet) in [
            ("Batman (comic book character)", "Batman is a superhero published by DC Comics."),
            ("Clannad (visual novel)", "Clannad is a 2004 Japanese visual novel developed by Key."),
            ("Jar of Flies (extended play)", "Jar of Flies is an EP by Alice in Chains."),
        ] {
            let hit = WikipediaSearchHit { title: title.to_owned(), snippet: snippet.to_owned() };
            let base = split_wikipedia_disambiguator(title).0;
            assert_eq!(
                score_media_wikipedia_hit(&hit, EntryKind::Book, base, &[], None),
                0,
                "expected 0 Book score for {title}"
            );
        }

        // Action-adventure film and animated TV series must NOT pass Game!
        let uncharted_film = r#"{"type":"standard","description":"2022 action-adventure film","extract":"Uncharted is a 2022 American action-adventure film directed by Ruben Fleischer."}"#;
        let avatar_tv = r#"{"type":"standard","description":"American animated television series","extract":"Avatar is an American animated action-adventure television series."}"#;
        assert!(
            parse_wikipedia_media_summary_json(uncharted_film, EntryKind::Game, true).is_none()
        );
        assert!(parse_wikipedia_media_summary_json(avatar_tv, EntryKind::Game, true).is_none());

        // Miniseries mentioning a film ("The Penguin") must pass TV and be REJECTED for Movie!
        let penguin = r#"{"type":"standard","description":"2024 American television miniseries","extract":"The Penguin is an American crime drama miniseries, a spin-off from the film The Batman."}"#;
        assert!(parse_wikipedia_media_summary_json(penguin, EntryKind::Tv, true).is_some());
        assert!(parse_wikipedia_media_summary_json(penguin, EntryKind::Movie, true).is_none());

        // Authoritative wrong-kind description rejects even if extract incidentally mentions target kind.
        let desc_wins = r#"{"type":"standard","description":"2021 film by Denis Villeneuve","extract":"Dune is an adaptation of a famous novel and book by Frank Herbert."}"#;
        assert!(parse_wikipedia_media_summary_json(desc_wins, EntryKind::Book, true).is_none());
    }
}
