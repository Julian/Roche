use std::collections::HashSet;

use roche_core::discography::normalize_alnum_tokens;
use serde_json::Value;
use url::Url;

use super::itunes::{AlbumTrack, MAX_ALBUM_TRACKS};
use crate::{
    content::{
        TextFetcher,
        html_dom::{parse_html_document, walk_elements},
        html_policy::META_CLEAN_CONTENT_TAGS,
    },
    db::CatalogEntry,
    util::url_guard::sanitize_public_http_href,
};

pub(super) const MAX_SPOTIFY_HTML_BYTES: usize = 2 * 1024 * 1024;
const MAX_SPOTIFY_ALBUM_LOOKUP_IDS: usize = 4;

pub(super) async fn resolve_spotify_artist_from_children<M: TextFetcher>(
    artist_name: &str,
    children: &[CatalogEntry],
    fetcher: &M,
) -> Option<String> {
    for child in children.iter().filter(|c| child_spotify_web_url(c).is_some()).take(4) {
        let Some(url) = child_spotify_web_url(child) else {
            continue;
        };
        let Some(html) = fetcher.fetch_text(&url, MAX_SPOTIFY_HTML_BYTES).await else {
            continue;
        };
        let allow_single_fallback = child.creators.len() <= 1;
        if let Some(uri) =
            extract_spotify_artist_uri_from_album_html(&html, artist_name, allow_single_fallback)
        {
            return Some(uri);
        }
    }
    None
}

pub(super) fn child_spotify_web_url(child: &CatalogEntry) -> Option<Url> {
    let val = child.identifier("spotify")?;
    let ext = roche_core::external_links::external_identifier_url_for_kind(
        "spotify",
        val,
        Some(child.kind),
    )?;
    let parsed = Url::parse(&ext).ok()?;
    if !crate::util::is_spotify_host(parsed.host_str()) {
        return None;
    }
    let path = parsed.path();
    (path.starts_with("/album/") || path.starts_with("/track/")).then_some(parsed)
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SpotifyAlbumEmbed {
    pub tracks: Vec<AlbumTrack>,
    pub thumbnail_url: Option<String>,
}

pub(super) fn extract_spotify_album_ids(entry: &CatalogEntry) -> Vec<String> {
    let mut ids = Vec::new();
    let mut push_unique = |id: String| {
        if ids.len() < MAX_SPOTIFY_ALBUM_LOOKUP_IDS && !ids.contains(&id) {
            ids.push(id);
        }
    };
    if let Some(raw) = entry.identifier("spotify")
        && let Some(id) = crate::util::extract_spotify_entity_id(raw, "album", true)
    {
        push_unique(id);
    }
    for ident in &entry.identifiers {
        if ident.scheme.eq_ignore_ascii_case("spotify")
            && let Some(id) = crate::util::extract_spotify_entity_id(&ident.value, "album", true)
        {
            push_unique(id);
        }
    }
    if let Some(raw) = entry.url.as_deref()
        && let Some(id) = crate::util::extract_spotify_web_entity_id(raw, "album")
    {
        push_unique(id);
    }
    ids
}

#[cfg(test)]
pub(super) fn extract_spotify_album_id(entry: &CatalogEntry) -> Option<String> {
    extract_spotify_album_ids(entry).into_iter().next()
}

#[must_use]
pub fn extract_spotify_artist_uri_from_album_html(
    html: &str,
    artist_name: &str,
    allow_single_fallback: bool,
) -> Option<String> {
    if artist_name.trim().eq_ignore_ascii_case("various artists") {
        return None;
    }

    let doc = parse_html_document(html);
    let target_norm = normalize_alnum_tokens(artist_name);
    let mut matched_uri: Option<String> = None;
    let mut unique_fallback_ids: HashSet<String> = HashSet::new();

    walk_elements(&doc.nodes, &META_CLEAN_CONTENT_TAGS, &mut |el| {
        let attr_val = match el.tag.as_str() {
            "a" | "link" => el.attr("href"),
            "meta" => el.attr("content"),
            _ => None,
        };
        if let Some(id) = attr_val.and_then(extract_artist_id_from_attr) {
            if el.tag == "a"
                && !target_norm.is_empty()
                && normalize_alnum_tokens(&el.plain_text_skipping(&META_CLEAN_CONTENT_TAGS))
                    == target_norm
            {
                matched_uri = Some(format!("spotify:artist:{id}"));
                return false;
            }
            unique_fallback_ids.insert(id);
        }
        true
    });

    if matched_uri.is_some() {
        return matched_uri;
    }

    if allow_single_fallback && unique_fallback_ids.len() == 1 {
        unique_fallback_ids.into_iter().next().map(|id| format!("spotify:artist:{id}"))
    } else {
        None
    }
}

fn extract_artist_id_from_attr(attr: &str) -> Option<String> {
    let trimmed = attr.trim();
    let after_marker = if let Some(rest) = trimmed.strip_prefix("/artist/") {
        rest
    } else {
        let idx = trimmed.find("open.spotify.com/artist/")?;
        &trimmed[idx + "open.spotify.com/artist/".len()..]
    };
    let token: String = after_marker.chars().take_while(char::is_ascii_alphanumeric).collect();
    crate::util::is_valid_spotify_id(&token).then_some(token)
}

#[cfg(test)]
#[must_use]
pub fn parse_spotify_embed_tracks(html: &str) -> Vec<AlbumTrack> {
    parse_spotify_embed_album(html).tracks
}

#[must_use]
pub fn parse_spotify_embed_album(html: &str) -> SpotifyAlbumEmbed {
    let Some(entity) = extract_spotify_embed_entity(html) else {
        return SpotifyAlbumEmbed::default();
    };
    let thumbnail_url = extract_spotify_embed_artwork(&entity);
    let tracks = entity
        .get("trackList")
        .and_then(Value::as_array)
        .map_or_else(Vec::new, |list| parse_spotify_track_list(list));
    SpotifyAlbumEmbed { tracks, thumbnail_url }
}

pub(super) fn extract_spotify_embed_entity(html: &str) -> Option<Value> {
    let doc = parse_html_document(html);
    let mut next_data: Option<String> = None;
    walk_elements(&doc.nodes, &[], &mut |el| {
        if el.tag == "script" && el.attr("id") == Some("__NEXT_DATA__") {
            next_data = Some(el.plain_text());
            return false;
        }
        true
    });
    let val = serde_json::from_str::<Value>(next_data?.trim()).ok()?;
    val.pointer("/props/pageProps/state/data/entity").cloned()
}

fn extract_spotify_embed_artwork(entity: &Value) -> Option<String> {
    let candidates = [
        entity.pointer("/visualIdentity/image").and_then(Value::as_array),
        entity.pointer("/coverArt/sources").and_then(Value::as_array),
        entity.get("images").and_then(Value::as_array),
    ];
    for arr in candidates.into_iter().flatten() {
        let best = arr
            .iter()
            .filter_map(|item| {
                let raw_url = item.get("url").and_then(Value::as_str)?;
                let clean = sanitize_public_http_href(raw_url)?;
                let width = item
                    .get("maxWidth")
                    .or_else(|| item.get("width"))
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                let height = item
                    .get("maxHeight")
                    .or_else(|| item.get("height"))
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                Some((width.max(height), clean.to_owned()))
            })
            .max_by_key(|(dim, _)| *dim);
        if let Some((_, url)) = best {
            return Some(url);
        }
    }
    None
}

fn parse_spotify_track_list(list: &[Value]) -> Vec<AlbumTrack> {
    let mut out = Vec::with_capacity(list.len().min(MAX_ALBUM_TRACKS));
    for item in list.iter().take(MAX_ALBUM_TRACKS) {
        let non_empty_str = |key: &str| {
            item.get(key).and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty())
        };
        let Some(title) = non_empty_str("title").or_else(|| non_empty_str("name")) else {
            continue;
        };
        let positive_u64 = |key: &str| item.get(key).and_then(Value::as_u64).filter(|&ms| ms > 0);
        let duration_ms = positive_u64("duration").or_else(|| positive_u64("duration_ms"));
        let subtitle = item.get("subtitle").and_then(Value::as_str).unwrap_or("");
        let mut artists: Vec<String> = subtitle
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .collect();
        if artists.is_empty()
            && let Some(arr) = item.get("artists").and_then(Value::as_array)
        {
            artists = arr
                .iter()
                .filter_map(|artist| {
                    artist
                        .as_str()
                        .or_else(|| artist.get("name").and_then(Value::as_str))
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToOwned::to_owned)
                })
                .collect();
        }
        let spotify_uri = item
            .get("uri")
            .and_then(Value::as_str)
            .and_then(|s| crate::util::extract_spotify_entity_id(s, "track", false))
            .map(|id| format!("spotify:track:{id}"));
        out.push(AlbumTrack {
            number: u32::try_from(out.len() + 1).unwrap_or(1),
            disc: 1,
            title: title.to_owned(),
            duration_ms,
            artists,
            spotify_uri,
            entry_id: None,
        });
    }
    out
}

#[cfg(test)]
mod tests {
    use super::extract_spotify_artist_uri_from_album_html;

    #[test]
    fn test_spotify_artist_html_parser_terminates_on_malformed_xml() {
        // Malformed unclosed tags / broken attribute syntax must terminate promptly (no infinite loop)
        let broken =
            r#"<a href="/artist/0123456789abcdefghijkl" broken="unterminated><<<&bogus;<<a"#;
        let _ = extract_spotify_artist_uri_from_album_html(broken, "Some Artist", true);
        let valid = r#"<div><a href="https://open.spotify.com/artist/4Z8W4fKeB5YxbusRsdQVPb">Radiohead</a></div>"#;
        assert_eq!(
            extract_spotify_artist_uri_from_album_html(valid, "Radiohead", true).as_deref(),
            Some("spotify:artist:4Z8W4fKeB5YxbusRsdQVPb")
        );
    }

    #[test]
    fn test_spotify_artist_anchor_ignores_nested_svg_style_and_script_text() {
        let html = r#"<div>
            <a href="https://open.spotify.com/artist/1111111111111111111111">Other Artist</a>
            <a href="https://open.spotify.com/artist/4Z8W4fKeB5YxbusRsdQVPb"><svg><title>Verified</title></svg><style>.badge { color: blue; }</style><script>const x = 1;</script>Radiohead</a>
        </div>"#;
        assert_eq!(
            extract_spotify_artist_uri_from_album_html(html, "Radiohead", false).as_deref(),
            Some("spotify:artist:4Z8W4fKeB5YxbusRsdQVPb")
        );
    }
}
