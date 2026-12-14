use std::collections::HashMap;

use roche_core::identity_norm::fold_latin_diacritics_lowercase;
use serde_json::Value;
use url::Url;

use super::{normalize_artist_tokens, strip_leading_the};
use crate::content::TextFetcher;
use crate::{
    db::{CatalogEntry, EntryDetailView, strip_album_edition_suffix},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

pub(super) const MAX_ITUNES_JSON_BYTES: usize = 512 * 1024;
pub(super) const MAX_ALBUM_TRACKS: usize = 120;
const MAX_DISCOGRAPHY_ALBUMS: usize = 60;
pub(super) const CURRENT_DISCOGRAPHY_VERSION: u64 = 2;

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct AlbumTrack {
    pub number: u32,
    pub disc: u32,
    pub title: String,
    pub duration_ms: Option<u64>,
    pub artists: Vec<String>,
    pub spotify_uri: Option<String>,
    pub entry_id: Option<String>,
}

/// Returns the album's tracks from either explicit child `Song` entries or cached `metadata.tracks`.
///
/// Always returns an empty list for non-`Album` entries (such as `Artist`, which loads a bounded
/// sample of library songs for internal Spotify artist-URI discovery).
#[must_use]
pub fn extract_album_tracks(detail: &EntryDetailView) -> Vec<AlbumTrack> {
    if detail.entry.kind != EntryKind::Album {
        return Vec::new();
    }
    let song_children: Vec<&CatalogEntry> =
        detail.children.iter().filter(|c| c.kind == EntryKind::Song).collect();
    if !song_children.is_empty() {
        return song_children
            .into_iter()
            .enumerate()
            .map(|(idx, child)| {
                let disc = child
                    .metadata
                    .get("disc_number")
                    .and_then(Value::as_u64)
                    .and_then(|v| u32::try_from(v).ok())
                    .filter(|&d| d > 0)
                    .unwrap_or(1);
                let number = child
                    .metadata
                    .get("track_number")
                    .and_then(Value::as_u64)
                    .and_then(|v| u32::try_from(v).ok())
                    .filter(|&n| n > 0)
                    .unwrap_or_else(|| u32::try_from(idx + 1).unwrap_or(1));
                let duration_ms =
                    child.metadata.get("duration_ms").and_then(Value::as_u64).filter(|&ms| ms > 0);
                let spotify_uri = child
                    .identifier("spotify")
                    .map(str::trim)
                    .filter(|s| s.starts_with("spotify:track:"))
                    .map(ToOwned::to_owned);
                AlbumTrack {
                    number,
                    disc,
                    title: child.title.clone(),
                    duration_ms,
                    artists: child.creators.clone(),
                    spotify_uri,
                    entry_id: Some(child.id.clone()),
                }
            })
            .collect();
    }

    let Some(arr) = detail.entry.metadata.get("tracks").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut tracks = Vec::with_capacity(arr.len().min(MAX_ALBUM_TRACKS));
    for (idx, item) in arr.iter().take(MAX_ALBUM_TRACKS).enumerate() {
        let Some(title) = item.get("title").and_then(Value::as_str).map(str::trim) else {
            continue;
        };
        if title.is_empty() {
            continue;
        }
        let disc = item
            .get("disc")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&d| d > 0)
            .unwrap_or(1);
        let number = item
            .get("number")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&n| n > 0)
            .unwrap_or_else(|| u32::try_from(idx + 1).unwrap_or(1));
        let duration_ms = item.get("duration_ms").and_then(Value::as_u64).filter(|&ms| ms > 0);
        let artists = item.get("artists").and_then(Value::as_array).map_or_default(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned)
                .collect()
        });
        let spotify_uri = item
            .get("spotify_uri")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| s.starts_with("spotify:track:"))
            .map(ToOwned::to_owned);
        tracks.push(AlbumTrack {
            number,
            disc,
            title: title.to_owned(),
            duration_ms,
            artists,
            spotify_uri,
            entry_id: None,
        });
    }
    tracks
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ItunesAlbumLookup {
    pub tracks: Vec<AlbumTrack>,
    pub thumbnail_url: Option<String>,
}

pub(super) fn extract_apple_music_album_id(entry: &CatalogEntry) -> Option<String> {
    if let Some(raw) = entry.identifier("apple_music").map(str::trim)
        && let Some(id) = parse_numeric_apple_music_id(raw)
    {
        return Some(id);
    }
    entry.url.as_deref().and_then(parse_apple_music_album_id_from_url)
}

fn parse_numeric_apple_music_id(raw: &str) -> Option<String> {
    let clean = raw.rsplit('/').next().unwrap_or(raw).split('?').next().unwrap_or(raw).trim();
    let valid = !clean.is_empty() && clean.len() <= 32 && clean.bytes().all(|b| b.is_ascii_digit());
    valid.then(|| clean.to_owned())
}

fn parse_apple_music_album_id_from_url(raw: &str) -> Option<String> {
    let url = Url::parse(raw.trim()).ok()?;
    let host = url.host_str()?.to_ascii_lowercase();
    if host != "music.apple.com" && host != "itunes.apple.com" {
        return None;
    }
    if !url.path().contains("/album/") {
        return None;
    }
    let last_seg = url.path().trim_end_matches('/').rsplit('/').next()?;
    let digits =
        last_seg.strip_prefix("id").or_else(|| last_seg.strip_prefix("ID")).unwrap_or(last_seg);
    parse_numeric_apple_music_id(digits)
}

fn upgrade_itunes_artwork_url(item: &Value) -> Option<String> {
    if let Some(u100) = item.get("artworkUrl100").and_then(Value::as_str) {
        let upgraded = u100.replace("100x100bb", "600x600bb");
        if let Some(clean) = sanitize_public_http_href(&upgraded) {
            return Some(clean.to_owned());
        }
    }
    if let Some(u60) = item.get("artworkUrl60").and_then(Value::as_str) {
        let upgraded = u60.replace("60x60bb", "600x600bb");
        if let Some(clean) = sanitize_public_http_href(&upgraded) {
            return Some(clean.to_owned());
        }
    }
    None
}

#[cfg(test)]
#[must_use]
pub fn parse_itunes_lookup_tracks(json_str: &str) -> Vec<AlbumTrack> {
    parse_itunes_lookup_album(json_str).tracks
}

#[must_use]
pub fn parse_itunes_lookup_album(json_str: &str) -> ItunesAlbumLookup {
    let Ok(val) = serde_json::from_str::<Value>(json_str) else {
        return ItunesAlbumLookup::default();
    };
    let Some(results) = val.get("results").and_then(Value::as_array) else {
        return ItunesAlbumLookup::default();
    };
    let mut collection_thumb: Option<String> = None;
    let mut fallback_track_thumb: Option<String> = None;
    let mut tracks = Vec::new();
    for item in results {
        let wrapper = item.get("wrapperType").and_then(Value::as_str);
        if wrapper == Some("collection") {
            if collection_thumb.is_none() {
                collection_thumb = upgrade_itunes_artwork_url(item);
            }
            continue;
        }
        if wrapper != Some("track") {
            continue;
        }
        if item.get("kind").and_then(Value::as_str).is_some_and(|k| k != "song") {
            continue;
        }
        if fallback_track_thumb.is_none() {
            fallback_track_thumb = upgrade_itunes_artwork_url(item);
        }
        if tracks.len() >= MAX_ALBUM_TRACKS {
            continue;
        }
        let Some(title) = item.get("trackName").and_then(Value::as_str).map(str::trim) else {
            continue;
        };
        if title.is_empty() {
            continue;
        }
        let disc = item
            .get("discNumber")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&d| d > 0)
            .unwrap_or(1);
        let number = item
            .get("trackNumber")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&n| n > 0)
            .unwrap_or_else(|| u32::try_from(tracks.len() + 1).unwrap_or(1));
        let duration_ms = item.get("trackTimeMillis").and_then(Value::as_u64).filter(|&ms| ms > 0);
        let artists = item
            .get("artistName")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map_or_default(|a| vec![a.to_owned()]);
        tracks.push(AlbumTrack {
            number,
            disc,
            title: title.to_owned(),
            duration_ms,
            artists,
            spotify_uri: None,
            entry_id: None,
        });
    }
    tracks.sort_by_key(|t| (t.disc, t.number));
    ItunesAlbumLookup { tracks, thumbnail_url: collection_thumb.or(fallback_track_thumb) }
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct DiscographyAlbum {
    pub title: String,
    pub release_year: Option<i32>,
    pub release_type: String,
    pub track_count: Option<u32>,
    pub thumbnail_url: Option<String>,
    pub apple_music_id: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ItunesArtistDiscography {
    pub albums: Vec<DiscographyAlbum>,
    pub primary_genre: Option<String>,
}

const DASH_EDITION_SUFFIXES: &[&str] = &[
    " - deluxe edition",
    " - deluxe version",
    " - deluxe",
    " - expanded edition",
    " - special edition",
    " - collector's edition",
    " - collectors edition",
    " - anniversary edition",
    " - bonus track version",
    " - bonus edition",
    " - remastered edition",
    " - remastered",
    " - remaster",
    " - super deluxe",
];

fn strip_dash_edition_suffix(raw: &str) -> &str {
    let mut cur = raw.trim();
    loop {
        let lower = cur.to_ascii_lowercase();
        if let Some(matched) = DASH_EDITION_SUFFIXES.iter().find(|suf| lower.ends_with(*suf)) {
            let prefix = cur[..cur.len() - matched.len()].trim_end();
            if !prefix.is_empty() {
                cur = prefix;
                continue;
            }
        }
        // Also strip trailing ` - YYYY Remaster(ed)` or ` - 20th Anniversary Edition`.
        if let Some((prefix, tail)) = cur.rsplit_once(" - ") {
            let tail_lower = tail.trim().to_ascii_lowercase();
            let is_year_edition = tail_lower.len() >= 12
                && tail_lower.as_bytes()[..4].iter().all(u8::is_ascii_digit)
                && (tail_lower[4..].trim_start().starts_with("remaster")
                    || tail_lower[4..].trim_start().starts_with("anniversary"));
            let is_ordinal_anniversary = tail_lower.contains("anniversary")
                && tail_lower.as_bytes().first().is_some_and(u8::is_ascii_digit);
            if (is_year_edition || is_ordinal_anniversary) && !prefix.trim().is_empty() {
                cur = prefix.trim_end();
                continue;
            }
        }
        break;
    }
    cur
}

fn strip_trailing_type_marker(raw: &str) -> (&str, Option<&'static str>) {
    let trimmed = raw.trim();
    let lower = trimmed.to_ascii_lowercase();
    for (suffix, kind) in [
        (" - single", "single"),
        (" (single)", "single"),
        (" [single]", "single"),
        (" - ep", "ep"),
        (" (ep)", "ep"),
        (" [ep]", "ep"),
    ] {
        if lower.ends_with(suffix) {
            let prefix = trimmed[..trimmed.len() - suffix.len()].trim_end();
            if !prefix.is_empty() {
                return (prefix, Some(kind));
            }
        }
    }
    (trimmed, None)
}

fn contains_phrase_tokens(haystack_tokens: &str, phrase: &str) -> bool {
    let h = format!(" {haystack_tokens} ");
    let needle = format!(" {phrase} ");
    h.contains(&needle)
}

fn has_bracketed_live_marker(lower: &str) -> bool {
    for opener in ["(live", "[live"] {
        let mut rest = lower;
        while let Some(idx) = rest.find(opener) {
            let after = &rest[idx + opener.len()..];
            let next_ch = after.chars().next();
            if next_ch.is_none_or(|c| !c.is_alphanumeric()) {
                return true;
            }
            rest = after;
        }
    }
    false
}

fn infer_secondary_release_type(raw_title: &str) -> &'static str {
    let lower = raw_title.to_ascii_lowercase();
    let tokens = normalize_artist_tokens(raw_title);
    let is_live = has_bracketed_live_marker(&lower)
        || lower.ends_with(" - live")
        || lower.contains(" - live ")
        || tokens.starts_with("live at ")
        || tokens.starts_with("live in ")
        || tokens.starts_with("live from ")
        || tokens.starts_with("live on ")
        || contains_phrase_tokens(&tokens, "mtv unplugged")
        || contains_phrase_tokens(&tokens, "unplugged");
    if is_live {
        return "live";
    }
    let is_compilation = contains_phrase_tokens(&tokens, "greatest hits")
        || contains_phrase_tokens(&tokens, "best of")
        || contains_phrase_tokens(&tokens, "very best")
        || contains_phrase_tokens(&tokens, "anthology")
        || contains_phrase_tokens(&tokens, "complete recordings")
        || contains_phrase_tokens(&tokens, "singles collection")
        || contains_phrase_tokens(&tokens, "platinum collection")
        || tokens.starts_with("the essential ")
        || tokens.starts_with("essential ");
    if is_compilation {
        return "compilation";
    }
    "album"
}

fn canonical_release_type(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "album" => Some("album"),
        "ep" => Some("ep"),
        "single" => Some("single"),
        "live" => Some("live"),
        "compilation" => Some("compilation"),
        _ => None,
    }
}

/// Extracts a clean display title and canonical recording type (`album`, `ep`, `single`, `live`,
/// `compilation`) from a raw album/collection title.
#[must_use]
pub fn classify_and_clean_release_title(raw_title: &str) -> (String, String) {
    let trimmed = raw_title.trim();
    let mut cur = trimmed.to_owned();
    let mut explicit_type: Option<&'static str> = None;
    for _ in 0..8 {
        let before = cur.clone();
        let (after_marker, found_marker) = strip_trailing_type_marker(&cur);
        if explicit_type.is_none() {
            explicit_type = found_marker;
        }
        let stripped_brackets = strip_album_edition_suffix(after_marker);
        let stripped_dash = strip_dash_edition_suffix(&stripped_brackets);
        stripped_dash.clone_into(&mut cur);
        if cur == before {
            break;
        }
    }
    let display_title = if cur.is_empty() { trimmed.to_owned() } else { cur };
    let release_type = explicit_type.unwrap_or_else(|| infer_secondary_release_type(trimmed));
    (display_title, release_type.to_owned())
}

/// Infers a canonical recording type for a catalog entry (`metadata.release_type` if stored,
/// else title classification for `Album` entries, else the entry's kind wire name).
#[must_use]
pub fn infer_album_release_type(entry: &CatalogEntry) -> String {
    if let Some(explicit) =
        entry.metadata.get("release_type").and_then(Value::as_str).and_then(canonical_release_type)
    {
        return explicit.to_owned();
    }
    if entry.kind == EntryKind::Album {
        return classify_and_clean_release_title(&entry.title).1;
    }
    entry.kind.as_str().to_owned()
}

fn release_type_sort_rank(rt: &str) -> u8 {
    match rt {
        "album" => 0,
        "ep" => 1,
        "live" => 2,
        "compilation" => 3,
        "single" => 4,
        _ => 5,
    }
}

#[must_use]
pub fn normalize_album_match_key(title: &str) -> String {
    let (clean, _) = classify_and_clean_release_title(title);
    let folded = fold_latin_diacritics_lowercase(&clean).replace('&', " and ");
    strip_leading_the(&normalize_artist_tokens(&folded)).to_owned()
}

#[must_use]
pub fn extract_artist_discography(entry: &CatalogEntry) -> Vec<DiscographyAlbum> {
    let Some(arr) = entry.metadata.get("discography").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .take(MAX_DISCOGRAPHY_ALBUMS)
        .filter_map(|item| {
            let title = item.get("title").and_then(Value::as_str).map(str::trim)?;
            if title.is_empty() {
                return None;
            }
            let release_year = item
                .get("release_year")
                .and_then(Value::as_i64)
                .and_then(|y| i32::try_from(y).ok())
                .filter(|&y| (1900..=2100).contains(&y));
            let release_type = item
                .get("release_type")
                .and_then(Value::as_str)
                .and_then(canonical_release_type)
                .map_or_else(|| classify_and_clean_release_title(title).1, ToOwned::to_owned);
            let track_count = item
                .get("track_count")
                .and_then(Value::as_u64)
                .and_then(|v| u32::try_from(v).ok())
                .filter(|&n| n > 0);
            let thumbnail_url = item
                .get("thumbnail_url")
                .and_then(Value::as_str)
                .and_then(sanitize_public_http_href)
                .map(ToOwned::to_owned);
            let apple_music_id = item
                .get("apple_music_id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
                .map(ToOwned::to_owned);
            Some(DiscographyAlbum {
                title: title.to_owned(),
                release_year,
                release_type,
                track_count,
                thumbnail_url,
                apple_music_id,
            })
        })
        .collect()
}

pub(super) fn serialize_discography(albums: &[DiscographyAlbum]) -> Vec<Value> {
    albums
        .iter()
        .map(|a| {
            let mut obj = serde_json::Map::new();
            obj.insert("title".to_owned(), Value::from(a.title.clone()));
            if let Some(yr) = a.release_year {
                obj.insert("release_year".to_owned(), Value::from(yr));
            }
            obj.insert("release_type".to_owned(), Value::from(a.release_type.clone()));
            if let Some(tc) = a.track_count {
                obj.insert("track_count".to_owned(), Value::from(tc));
            }
            if let Some(thumb) = &a.thumbnail_url {
                obj.insert("thumbnail_url".to_owned(), Value::from(thumb.clone()));
            }
            if let Some(am_id) = &a.apple_music_id {
                obj.insert("apple_music_id".to_owned(), Value::from(am_id.clone()));
            }
            Value::Object(obj)
        })
        .collect()
}

fn fold_clean_title_key(clean_title: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(clean_title).replace('&', " and ");
    strip_leading_the(&normalize_artist_tokens(&folded)).to_owned()
}

pub(super) async fn resolve_itunes_artist_discography<M: TextFetcher>(
    artist_name: &str,
    fetcher: &M,
) -> Option<ItunesArtistDiscography> {
    let trimmed = artist_name.trim();
    if trimmed.is_empty() {
        return None;
    }
    let encoded: String = url::form_urlencoded::byte_serialize(trimmed.as_bytes()).collect();
    let url_str = format!(
        "https://itunes.apple.com/search?term={encoded}&entity=album&attribute=artistTerm&limit=200",
    );
    let url = Url::parse(&url_str).ok()?;
    let json_str = fetcher.fetch_text(&url, MAX_ITUNES_JSON_BYTES).await?;
    parse_itunes_artist_discography_bundle_checked(&json_str, trimmed)
}

#[cfg(test)]
#[must_use]
pub fn parse_itunes_artist_discography(json_str: &str, artist_name: &str) -> Vec<DiscographyAlbum> {
    parse_itunes_artist_discography_bundle_checked(json_str, artist_name).unwrap_or_default().albums
}

#[allow(clippy::too_many_lines)]
fn parse_itunes_artist_discography_bundle_checked(
    json_str: &str,
    artist_name: &str,
) -> Option<ItunesArtistDiscography> {
    let val = serde_json::from_str::<Value>(json_str).ok()?;
    let results = val.get("results").and_then(Value::as_array)?;
    let target_artist = fold_artist_match_key(artist_name);
    if target_artist.is_empty() {
        return Some(ItunesArtistDiscography::default());
    }

    let mut by_key: HashMap<(String, String), DiscographyAlbum> = HashMap::new();
    let mut genre_counts: HashMap<String, usize> = HashMap::new();
    for item in results {
        if item.get("wrapperType").and_then(Value::as_str) != Some("collection") {
            continue;
        }
        if item.get("collectionType").and_then(Value::as_str).is_some_and(|t| t != "Album") {
            continue;
        }
        let Some(found_artist) = item.get("artistName").and_then(Value::as_str) else {
            continue;
        };
        if fold_artist_match_key(found_artist) != target_artist {
            continue;
        }
        let Some(raw_title) = item.get("collectionName").and_then(Value::as_str).map(str::trim)
        else {
            continue;
        };
        let lower_title = raw_title.to_ascii_lowercase();
        if raw_title.is_empty()
            || lower_title.contains("karaoke")
            || lower_title.contains("tribute to ")
        {
            continue;
        }
        if let Some(genre) = item
            .get("primaryGenreName")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|g| !g.is_empty() && !g.eq_ignore_ascii_case("music"))
        {
            *genre_counts.entry(genre.to_owned()).or_insert(0) += 1;
        }

        let (display_title, release_type) = classify_and_clean_release_title(raw_title);
        let key = fold_clean_title_key(&display_title);
        if key.is_empty() {
            continue;
        }
        let release_year = item
            .get("releaseDate")
            .and_then(Value::as_str)
            .and_then(|d| d.get(..4))
            .and_then(|y| y.parse::<i32>().ok())
            .filter(|&y| (1900..=2100).contains(&y));
        let track_count = item
            .get("trackCount")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&n| n > 0);
        let thumbnail_url = upgrade_itunes_artwork_url(item);
        let apple_music_id =
            item.get("collectionId").and_then(Value::as_u64).map(|id| id.to_string());

        let bucket_key = (key, release_type.clone());
        let candidate = DiscographyAlbum {
            title: display_title,
            release_year,
            release_type,
            track_count,
            thumbnail_url,
            apple_music_id,
        };
        match by_key.get_mut(&bucket_key) {
            Some(existing) => {
                let earlier = match (candidate.release_year, existing.release_year) {
                    (Some(cy), Some(ey)) => cy < ey,
                    (Some(_), None) => true,
                    _ => false,
                };
                if earlier {
                    existing.title = candidate.title;
                    existing.release_year = candidate.release_year;
                    if candidate.apple_music_id.is_some() {
                        existing.apple_music_id = candidate.apple_music_id;
                    }
                    if candidate.thumbnail_url.is_some() {
                        existing.thumbnail_url = candidate.thumbnail_url;
                    }
                    if candidate.track_count.is_some() {
                        existing.track_count = candidate.track_count;
                    }
                } else {
                    if existing.thumbnail_url.is_none() && candidate.thumbnail_url.is_some() {
                        existing.thumbnail_url = candidate.thumbnail_url;
                    }
                    if existing.apple_music_id.is_none() && candidate.apple_music_id.is_some() {
                        existing.apple_music_id = candidate.apple_music_id;
                    }
                    if existing.track_count.is_none() && candidate.track_count.is_some() {
                        existing.track_count = candidate.track_count;
                    }
                }
            }
            None => {
                by_key.insert(bucket_key, candidate);
            }
        }
    }

    // Prioritize non-single releases ahead of singles when enforcing MAX_DISCOGRAPHY_ALBUMS so
    // prolific streaming singles never evict classic studio albums, then sort reverse-chronologically.
    let mut non_singles: Vec<DiscographyAlbum> = Vec::new();
    let mut singles: Vec<DiscographyAlbum> = Vec::new();
    for album in by_key.into_values() {
        if album.release_type == "single" {
            singles.push(album);
        } else {
            non_singles.push(album);
        }
    }
    let sort_discog = |a: &DiscographyAlbum, b: &DiscographyAlbum| {
        b.release_year
            .cmp(&a.release_year)
            .then_with(|| {
                release_type_sort_rank(&a.release_type)
                    .cmp(&release_type_sort_rank(&b.release_type))
            })
            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
    };
    non_singles.sort_by(sort_discog);
    singles.sort_by(sort_discog);
    non_singles.truncate(MAX_DISCOGRAPHY_ALBUMS);
    let remaining = MAX_DISCOGRAPHY_ALBUMS.saturating_sub(non_singles.len());
    singles.truncate(remaining);

    let mut out = non_singles;
    out.extend(singles);
    out.sort_by(sort_discog);

    let primary_genre = genre_counts
        .into_iter()
        .max_by(|(ga, ca), (gb, cb)| ca.cmp(cb).then_with(|| gb.cmp(ga)))
        .map(|(g, _)| g);

    Some(ItunesArtistDiscography { albums: out, primary_genre })
}

pub(super) fn primary_searchable_album_artist(creators: &[String]) -> Option<&str> {
    creators
        .iter()
        .map(String::as_str)
        .map(str::trim)
        .find(|c| !c.is_empty() && !c.eq_ignore_ascii_case("various artists"))
}

pub(super) fn has_searchable_album_identity(entry: &CatalogEntry) -> bool {
    !entry.title.trim().is_empty() && primary_searchable_album_artist(&entry.creators).is_some()
}

fn fold_artist_match_key(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw).replace('&', " and ");
    strip_leading_the(&normalize_artist_tokens(&folded)).to_owned()
}

fn fold_album_match_key(raw: &str) -> String {
    normalize_album_match_key(raw)
}

pub(super) async fn resolve_itunes_album_match<M: TextFetcher>(
    album_title: &str,
    creators: &[String],
    release_year: Option<i32>,
    fetcher: &M,
) -> Option<DiscographyAlbum> {
    let primary_artist = primary_searchable_album_artist(creators)?;
    let stripped = strip_album_edition_suffix(album_title);
    let query_title = if stripped.trim().is_empty() { album_title.trim() } else { stripped.trim() };
    if query_title.is_empty() {
        return None;
    }
    let term = format!("{primary_artist} {query_title}");
    let encoded: String = url::form_urlencoded::byte_serialize(term.as_bytes()).collect();
    let url_str = format!("https://itunes.apple.com/search?term={encoded}&entity=album&limit=15");
    let url = Url::parse(&url_str).ok()?;
    let json_str = fetcher.fetch_text(&url, MAX_ITUNES_JSON_BYTES).await?;
    parse_itunes_album_search_match(&json_str, album_title, creators, release_year)
}

#[must_use]
pub fn parse_itunes_album_search_match(
    json_str: &str,
    album_title: &str,
    creators: &[String],
    release_year: Option<i32>,
) -> Option<DiscographyAlbum> {
    let val = serde_json::from_str::<Value>(json_str).ok()?;
    let results = val.get("results").and_then(Value::as_array)?;

    let target_album_key = fold_album_match_key(album_title);
    if target_album_key.is_empty() {
        return None;
    }
    let (_, target_release_type) = classify_and_clean_release_title(album_title);
    let target_artist_keys: Vec<String> = creators
        .iter()
        .map(String::as_str)
        .filter(|c| !c.trim().is_empty() && !c.trim().eq_ignore_ascii_case("various artists"))
        .map(fold_artist_match_key)
        .filter(|k| !k.is_empty())
        .collect();
    if target_artist_keys.is_empty() {
        return None;
    }
    let joined_artist_key =
        (creators.len() > 1).then(|| fold_artist_match_key(&creators.join(" ")));

    let mut best: Option<DiscographyAlbum> = None;
    for item in results {
        if item.get("wrapperType").and_then(Value::as_str) != Some("collection") {
            continue;
        }
        if item.get("collectionType").and_then(Value::as_str).is_some_and(|t| t != "Album") {
            continue;
        }
        let Some(found_artist) = item.get("artistName").and_then(Value::as_str) else {
            continue;
        };
        let found_artist_key = fold_artist_match_key(found_artist);
        let artist_matches = target_artist_keys.contains(&found_artist_key)
            || joined_artist_key.as_deref() == Some(found_artist_key.as_str());
        if !artist_matches {
            continue;
        }
        let Some(raw_title) = item.get("collectionName").and_then(Value::as_str).map(str::trim)
        else {
            continue;
        };
        if raw_title.is_empty() || raw_title.to_ascii_lowercase().contains("karaoke") {
            continue;
        }
        if fold_album_match_key(raw_title) != target_album_key {
            continue;
        }
        let found_year = item
            .get("releaseDate")
            .and_then(Value::as_str)
            .and_then(|d| d.get(..4))
            .and_then(|y| y.parse::<i32>().ok())
            .filter(|&y| (1900..=2100).contains(&y));
        let thumbnail_url = upgrade_itunes_artwork_url(item);
        let apple_music_id =
            item.get("collectionId").and_then(Value::as_u64).map(|id| id.to_string());

        let (display_title, release_type) = classify_and_clean_release_title(raw_title);
        let track_count = item
            .get("trackCount")
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&n| n > 0);
        let candidate = DiscographyAlbum {
            title: display_title,
            release_year: found_year,
            release_type,
            track_count,
            thumbnail_url,
            apple_music_id,
        };

        let replace = best.as_ref().is_none_or(|cur| {
            album_match_rank(&candidate, release_year, &target_release_type)
                < album_match_rank(cur, release_year, &target_release_type)
        });
        if replace {
            best = Some(candidate);
        }
    }
    best
}

fn album_match_rank(
    candidate: &DiscographyAlbum,
    target_year: Option<i32>,
    target_release_type: &str,
) -> (u8, u8, u32, u8, i32) {
    let single_mismatch =
        u8::from((target_release_type == "single") != (candidate.release_type == "single"));
    let missing_art = u8::from(candidate.thumbnail_url.is_none());
    let year_diff = match (target_year, candidate.release_year) {
        (Some(t), Some(c)) => t.abs_diff(c),
        (Some(_), None) => u32::MAX,
        (None, Some(_)) => 0,
        (None, None) => 1,
    };
    let type_rank = if candidate.release_type == target_release_type {
        0
    } else {
        release_type_sort_rank(&candidate.release_type).saturating_add(1)
    };
    let year_tie = candidate.release_year.unwrap_or(i32::MAX);
    (single_mismatch, missing_art, year_diff, type_rank, year_tie)
}
