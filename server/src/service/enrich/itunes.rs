use std::collections::HashMap;

use roche_core::discography::{
    canonical_release_type,
    classify_and_clean_release_title as core_classify_and_clean_release_title,
    fold_clean_match_key, fold_clean_release_title_key, normalize_album_match_key,
    release_type_sort_rank,
};
use serde_json::Value;
use url::Url;

use crate::content::TextFetcher;
use crate::{
    db::{CatalogEntry, EntryDetailView, strip_album_edition_suffix},
    domain::EntryKind,
    util::url_guard::sanitize_public_http_href,
};

pub(super) const MAX_ITUNES_JSON_BYTES: usize = 512 * 1024;
pub(super) const MAX_ALBUM_TRACKS: usize = 120;
const MAX_APPLE_MUSIC_LOOKUP_IDS: usize = 4;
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

/// Parses cached enriched tracks from `entry.metadata["tracks"]` for an `Album` entry.
///
/// Always returns an empty list for non-`Album` entries or albums whose tracklist has not yet
/// been enriched into `metadata.tracks`.
#[must_use]
pub fn extract_metadata_album_tracks(entry: &CatalogEntry) -> Vec<AlbumTrack> {
    if entry.kind != EntryKind::Album {
        return Vec::new();
    }
    let Some(arr) = entry.metadata.get("tracks").and_then(Value::as_array) else {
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
            .and_then(|s| crate::util::extract_spotify_entity_id(s, "track", false))
            .map(|id| format!("spotify:track:{id}"));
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

fn canonical_spotify_track_uri(raw: &str) -> Option<String> {
    crate::util::extract_spotify_entity_id(raw, "track", false)
        .map(|id| format!("spotify:track:{id}"))
}

fn child_song_spotify_uris(child: &CatalogEntry) -> Vec<String> {
    let mut uris = Vec::new();
    let mut push_unique = |raw: &str| {
        if let Some(uri) = canonical_spotify_track_uri(raw)
            && !uris.iter().any(|u| u == &uri)
        {
            uris.push(uri);
        }
    };
    // Prioritize attached Spotify identifiers (with preferred_spotify_uri promoted only if still
    // attached via `child.identifier("spotify")`), falling back to an unattached
    // `preferred_spotify_uri` only after all attached identifiers.
    if let Some(pref) = child.identifier("spotify") {
        push_unique(pref);
    }
    for ident in &child.identifiers {
        if ident.scheme.eq_ignore_ascii_case("spotify") {
            push_unique(&ident.value);
        }
    }
    if let Some(pref) = child.metadata.get("preferred_spotify_uri").and_then(Value::as_str) {
        push_unique(pref);
    }
    uris
}

fn child_song_duration_ms(child: &CatalogEntry) -> Option<u64> {
    child.metadata.get("duration_ms").and_then(Value::as_u64).filter(|&ms| ms > 0)
}

fn child_song_explicit_disc(child: &CatalogEntry) -> Option<u32> {
    child
        .metadata
        .get("disc_number")
        .and_then(Value::as_u64)
        .and_then(|v| u32::try_from(v).ok())
        .filter(|&d| d > 0)
}

fn child_song_explicit_track_number(child: &CatalogEntry) -> Option<u32> {
    child
        .metadata
        .get("track_number")
        .and_then(Value::as_u64)
        .and_then(|v| u32::try_from(v).ok())
        .filter(|&n| n > 0)
}

struct IndexedChildSong<'a> {
    entry: &'a CatalogEntry,
    spotify_uris: Vec<String>,
    norm_title_key: String,
    explicit_disc: Option<u32>,
    explicit_number: Option<u32>,
}

fn assign_child_song_tier<F>(
    meta_tracks: &[AlbumTrack],
    indexed: &[IndexedChildSong<'_>],
    assigned: &mut [Option<usize>],
    used: &mut [bool],
    matches: F,
) where
    F: Fn(&AlbumTrack, &IndexedChildSong<'_>) -> bool,
{
    for (track_idx, track) in meta_tracks.iter().enumerate() {
        if assigned[track_idx].is_some() {
            continue;
        }
        if let Some(child_idx) = indexed
            .iter()
            .enumerate()
            .find_map(|(i, c)| (!used[i] && matches(track, c)).then_some(i))
        {
            assigned[track_idx] = Some(child_idx);
            used[child_idx] = true;
        }
    }
}

fn link_meta_tracks_with_child_songs(
    meta_tracks: &mut [AlbumTrack],
    song_children: &[&CatalogEntry],
) {
    if song_children.is_empty() {
        return;
    }
    let indexed: Vec<IndexedChildSong<'_>> = song_children
        .iter()
        .map(|&entry| IndexedChildSong {
            entry,
            spotify_uris: child_song_spotify_uris(entry),
            norm_title_key: normalize_album_match_key(&entry.title),
            explicit_disc: child_song_explicit_disc(entry),
            explicit_number: child_song_explicit_track_number(entry),
        })
        .collect();
    let track_norm_keys: Vec<String> =
        meta_tracks.iter().map(|t| normalize_album_match_key(&t.title)).collect();
    let mut assigned: Vec<Option<usize>> = vec![None; meta_tracks.len()];
    let mut used = vec![false; indexed.len()];

    // Pass 1: exact Spotify track URI match across all tracks.
    assign_child_song_tier(meta_tracks, &indexed, &mut assigned, &mut used, |track, child| {
        track.spotify_uri.as_deref().is_some_and(|uri| child.spotify_uris.iter().any(|u| u == uri))
    });

    // Pass 2: exact case-insensitive title match (preferring explicit disc+track, then disc, then any).
    let exact_title = |track: &AlbumTrack, child: &IndexedChildSong<'_>| {
        child.entry.title.trim().eq_ignore_ascii_case(track.title.trim())
    };
    assign_child_song_tier(meta_tracks, &indexed, &mut assigned, &mut used, |track, child| {
        exact_title(track, child)
            && child.explicit_disc == Some(track.disc)
            && child.explicit_number == Some(track.number)
    });
    assign_child_song_tier(meta_tracks, &indexed, &mut assigned, &mut used, |track, child| {
        exact_title(track, child) && child.explicit_disc == Some(track.disc)
    });
    assign_child_song_tier(meta_tracks, &indexed, &mut assigned, &mut used, exact_title);

    // Pass 3: normalized title match (preferring explicit disc+track, then disc, then any).
    let assign_norm_tier =
        |assigned: &mut [Option<usize>],
         used: &mut [bool],
         extra: &dyn Fn(&AlbumTrack, &IndexedChildSong<'_>) -> bool| {
            for (track_idx, track) in meta_tracks.iter().enumerate() {
                if assigned[track_idx].is_some() {
                    continue;
                }
                let norm_key = &track_norm_keys[track_idx];
                if norm_key.is_empty() {
                    continue;
                }
                if let Some(child_idx) = indexed.iter().enumerate().find_map(|(i, c)| {
                    (!used[i] && c.norm_title_key == *norm_key && extra(track, c)).then_some(i)
                }) {
                    assigned[track_idx] = Some(child_idx);
                    used[child_idx] = true;
                }
            }
        };
    assign_norm_tier(&mut assigned, &mut used, &|track, child| {
        child.explicit_disc == Some(track.disc) && child.explicit_number == Some(track.number)
    });
    assign_norm_tier(&mut assigned, &mut used, &|track, child| {
        child.explicit_disc == Some(track.disc)
    });
    assign_norm_tier(&mut assigned, &mut used, &|_, _| true);

    for (track_idx, maybe_child_idx) in assigned.into_iter().enumerate() {
        if let Some(child_idx) = maybe_child_idx {
            let child = &indexed[child_idx];
            let track = &mut meta_tracks[track_idx];
            track.entry_id = Some(child.entry.id.clone());
            if track.duration_ms.is_none() {
                track.duration_ms = child_song_duration_ms(child.entry);
            }
            if track.spotify_uri.is_none() {
                track.spotify_uri = child.spotify_uris.first().cloned();
            }
        }
    }
}

fn build_tracks_from_child_songs(song_children: &[&CatalogEntry]) -> Vec<AlbumTrack> {
    let mut rows: Vec<(u32, Option<u32>, usize, &CatalogEntry)> = song_children
        .iter()
        .enumerate()
        .map(|(idx, &child)| {
            let disc = child_song_explicit_disc(child).unwrap_or(1);
            let explicit_number = child_song_explicit_track_number(child);
            (disc, explicit_number, idx, child)
        })
        .collect();
    let has_explicit_ordering = rows.iter().any(|(disc, num, _, _)| *disc > 1 || num.is_some());
    if has_explicit_ordering {
        rows.sort_by_key(|(disc, num, idx, _)| (*disc, num.unwrap_or(u32::MAX), *idx));
    }
    let mut current_disc: u32 = 0;
    let mut next_num: u32 = 1;
    rows.into_iter()
        .take(MAX_ALBUM_TRACKS)
        .map(|(disc, explicit_number, _, child)| {
            if disc != current_disc {
                current_disc = disc;
                next_num = 1;
            }
            let number = if let Some(explicit) = explicit_number {
                next_num = next_num.max(explicit.saturating_add(1));
                explicit
            } else {
                let assigned = next_num;
                next_num = next_num.saturating_add(1);
                assigned
            };
            AlbumTrack {
                number,
                disc,
                title: child.title.clone(),
                duration_ms: child_song_duration_ms(child),
                artists: child.creators.clone(),
                spotify_uri: child_song_spotify_uris(child).into_iter().next(),
                entry_id: Some(child.id.clone()),
            }
        })
        .collect()
}

/// Returns the album's tracks, preferring enriched `metadata.tracks` (linked to any matching
/// child `Song` entries so library links stay clickable) and falling back to owned child `Song`
/// entries when `metadata.tracks` has not yet been enriched.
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
    let mut meta_tracks = extract_metadata_album_tracks(&detail.entry);
    if !meta_tracks.is_empty() {
        link_meta_tracks_with_child_songs(&mut meta_tracks, &song_children);
        return meta_tracks;
    }

    if !song_children.is_empty() {
        return build_tracks_from_child_songs(&song_children);
    }

    Vec::new()
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ItunesAlbumLookup {
    pub tracks: Vec<AlbumTrack>,
    pub thumbnail_url: Option<String>,
}

pub(super) fn extract_apple_music_album_ids(entry: &CatalogEntry) -> Vec<String> {
    let mut ids = Vec::new();
    let mut push_unique = |id: String| {
        if ids.len() < MAX_APPLE_MUSIC_LOOKUP_IDS && !ids.contains(&id) {
            ids.push(id);
        }
    };
    for ident in &entry.identifiers {
        if ident.scheme.eq_ignore_ascii_case("apple_music") {
            let trimmed = ident.value.trim();
            let extracted = if trimmed.contains("://") {
                parse_apple_music_album_id_from_url(trimmed)
            } else {
                parse_numeric_apple_music_id(trimmed)
            };
            if let Some(id) = extracted {
                push_unique(id);
            }
        }
    }
    if let Some(raw) = entry.url.as_deref()
        && let Some(id) = parse_apple_music_album_id_from_url(raw)
    {
        push_unique(id);
    }
    ids
}

#[cfg(test)]
pub(super) fn extract_apple_music_album_id(entry: &CatalogEntry) -> Option<String> {
    extract_apple_music_album_ids(entry).into_iter().next()
}

fn parse_numeric_apple_music_id(raw: &str) -> Option<String> {
    let without_query = raw.split(['?', '#']).next().unwrap_or(raw).trim().trim_end_matches('/');
    let last_seg = without_query.rsplit('/').next().unwrap_or(without_query).trim();
    let digits = if last_seg.get(..2).is_some_and(|p| p.eq_ignore_ascii_case("id")) {
        &last_seg[2..]
    } else {
        last_seg
    };
    let valid =
        !digits.is_empty() && digits.len() <= 32 && digits.bytes().all(|b| b.is_ascii_digit());
    valid.then(|| digits.to_owned())
}

fn parse_apple_music_album_id_from_url(raw: &str) -> Option<String> {
    let url = Url::parse(raw.trim()).ok()?;
    if !matches!(url.scheme(), "http" | "https") {
        return None;
    }
    let host = url.host_str()?.to_ascii_lowercase();
    let norm_host = host.trim_end_matches('.');
    if norm_host != "music.apple.com"
        && norm_host != "geo.music.apple.com"
        && norm_host != "itunes.apple.com"
    {
        return None;
    }
    if !url.path().to_ascii_lowercase().contains("/album/") {
        return None;
    }
    let last_seg = url.path().trim_end_matches('/').rsplit('/').next()?;
    parse_numeric_apple_music_id(last_seg)
}

fn upgrade_itunes_artwork_segment(raw_url: &str, from_dim: &str, to_dim: &str) -> Option<String> {
    let mut parsed = Url::parse(raw_url.trim()).ok()?;
    let path = parsed.path().to_owned();
    let (prefix, last_seg) = path.rsplit_once('/')?;
    for suffix in ["bb", "mv", "sr"] {
        let needle = format!("{from_dim}{suffix}");
        if let Some(rest) = last_seg.strip_prefix(&needle) {
            parsed.set_path(&format!("{prefix}/{to_dim}{suffix}{rest}"));
            break;
        }
    }
    sanitize_public_http_href(parsed.as_str()).map(ToOwned::to_owned)
}

pub(super) fn upgrade_itunes_artwork_url(item: &Value) -> Option<String> {
    if let Some(u100) = item.get("artworkUrl100").and_then(Value::as_str)
        && let Some(clean) = upgrade_itunes_artwork_segment(u100, "100x100", "600x600")
    {
        return Some(clean);
    }
    if let Some(u60) = item.get("artworkUrl60").and_then(Value::as_str)
        && let Some(clean) = upgrade_itunes_artwork_segment(u60, "60x60", "600x600")
    {
        return Some(clean);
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

/// Extracts a clean display title and canonical recording type (`album`, `ep`, `single`, `live`,
/// `compilation`) from a raw album/collection title.
#[must_use]
pub fn classify_and_clean_release_title(raw_title: &str) -> (String, String) {
    let cleaned = core_classify_and_clean_release_title(raw_title);
    (cleaned.title, cleaned.release_type)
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
    let target_artist = fold_clean_match_key(artist_name);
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
        if fold_clean_match_key(found_artist) != target_artist {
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
        let key = fold_clean_release_title_key(&display_title);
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
            .then_with(|| roche_core::sort::cmp_title_ignoring_articles(&a.title, &b.title))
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

    let target_album_key = normalize_album_match_key(album_title);
    if target_album_key.is_empty() {
        return None;
    }
    let (_, target_release_type) = classify_and_clean_release_title(album_title);
    let target_artist_keys: Vec<String> = creators
        .iter()
        .map(String::as_str)
        .filter(|c| !c.trim().is_empty() && !c.trim().eq_ignore_ascii_case("various artists"))
        .map(fold_clean_match_key)
        .filter(|k| !k.is_empty())
        .collect();
    if target_artist_keys.is_empty() {
        return None;
    }
    let joined_artist_key = (creators.len() > 1).then(|| fold_clean_match_key(&creators.join(" ")));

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
        let found_artist_key = fold_clean_match_key(found_artist);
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
        if normalize_album_match_key(raw_title) != target_album_key {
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
