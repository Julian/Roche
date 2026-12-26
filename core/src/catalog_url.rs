use url::Url;

use crate::{
    document_meta::normalize_doi,
    domain::EntryKind,
    external_links::{
        external_identifier_label, is_allowed_host_for_scheme, is_safe_bare_identifier,
        sanitize_youtube_music_token,
    },
    identity_norm::{extract_spotify_web_entity_and_id, normalize_musicbrainz_id},
    media_urls::{canonical_arxiv_id_from_url, is_valid_youtube_video_id},
    url_guard::decode_percent_utf8,
};

#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ClassifiedCatalogUrl {
    pub scheme_key: String,
    pub source_label: String,
    pub is_english_wikipedia: bool,
    pub inferred_kind: Option<EntryKind>,
    pub identifier_scheme: Option<String>,
    pub identifier_value: Option<String>,
    pub wikipedia_slug_title: Option<String>,
}

const WIKIPEDIA_NON_ARTICLE_NAMESPACES: [&str; 18] = [
    "special",
    "talk",
    "file",
    "image",
    "category",
    "draft",
    "wikipedia",
    "project",
    "help",
    "template",
    "module",
    "portal",
    "user",
    "media",
    "timedtext",
    "mediawiki",
    "book",
    "gadget",
];

const WIKIPEDIA_NON_ARTICLE_QUERY_KEYS: [&str; 4] = ["action", "search", "title", "diff"];

const LETTERBOXD_NON_FILM_SLUGS: [&str; 7] =
    ["popular", "upcoming", "browse", "genre", "year", "decade", "country"];

const IGDB_NON_GAME_SLUGS: [&str; 9] = [
    "top-100",
    "coming_soon",
    "recently_released",
    "new",
    "search",
    "genres",
    "platforms",
    "popular",
    "trending",
];

/// Classifies a shared Wikipedia, academic, or catalog URL using WHATWG `url::Url` parsing and
/// the canonical host allowlists in `external_links`.
///
/// Returns `None` for generic web/blog/news pages, non-article Wikipedia pages (such as
/// `Special:Search`), or URLs with embedded credentials or non-HTTP(S) schemes.
#[must_use]
pub fn classify_catalog_url(raw_url: &str) -> Option<ClassifiedCatalogUrl> {
    let trimmed = raw_url.trim();
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https")
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return None;
    }
    let host = parsed.host_str()?.trim_end_matches('.').to_ascii_lowercase();
    if host.is_empty() {
        return None;
    }

    classify_wikipedia(&parsed, &host)
        .or_else(|| classify_book_or_screen(&parsed, &host))
        .or_else(|| classify_game_or_music(&parsed, trimmed, &host))
        .or_else(|| classify_academic(&parsed, trimmed, &host))
}

fn non_empty_segments(parsed: &Url) -> Vec<&str> {
    parsed.path_segments().map_or_default(|segs| segs.filter(|s| !s.is_empty()).collect())
}

fn leading_digits(segment: &str) -> Option<&str> {
    let head = segment.split('-').next()?;
    (!head.is_empty() && head.bytes().all(|b| b.is_ascii_digit())).then_some(head)
}

fn clean_https_url_without_query(parsed: &Url) -> Option<String> {
    let mut cleaned = parsed.clone();
    cleaned.set_scheme("https").ok()?;
    cleaned.set_query(None);
    cleaned.set_fragment(None);
    Some(cleaned.into())
}

fn build_classified(
    scheme_key: &str,
    inferred_kind: Option<EntryKind>,
    identifier: Option<(&str, String)>,
) -> ClassifiedCatalogUrl {
    ClassifiedCatalogUrl {
        scheme_key: scheme_key.to_owned(),
        source_label: external_identifier_label(scheme_key).to_owned(),
        is_english_wikipedia: false,
        inferred_kind,
        identifier_scheme: identifier.as_ref().map(|(s, _)| (*s).to_owned()),
        identifier_value: identifier.map(|(_, v)| v),
        wikipedia_slug_title: None,
    }
}

fn is_wikipedia_non_article_namespace(decoded: &str) -> bool {
    let Some((prefix, _)) = decoded.split_once(':') else {
        return false;
    };
    let norm = prefix.trim().to_ascii_lowercase().replace(' ', "_");
    norm.ends_with("_talk") || WIKIPEDIA_NON_ARTICLE_NAMESPACES.contains(&norm.as_str())
}

fn classify_wikipedia(parsed: &Url, host: &str) -> Option<ClassifiedCatalogUrl> {
    if !is_allowed_host_for_scheme("wikipedia", host) {
        return None;
    }
    let raw_slug = parsed.path().strip_prefix("/wiki/")?;
    let has_non_article_query = parsed
        .query_pairs()
        .any(|(k, _)| WIKIPEDIA_NON_ARTICLE_QUERY_KEYS.contains(&k.to_ascii_lowercase().as_str()));
    if has_non_article_query {
        return None;
    }
    let trimmed_slug = raw_slug.trim_matches('/');
    let decoded = decode_percent_utf8(trimmed_slug);
    let clean = decoded.trim();
    if clean.is_empty()
        || clean == "."
        || clean == ".."
        || clean.contains("..")
        || clean.chars().any(char::is_control)
        || is_wikipedia_non_article_namespace(clean)
    {
        return None;
    }
    let is_english = matches!(host, "en.wikipedia.org" | "en.m.wikipedia.org");
    let canonical_slug = clean.replace(' ', "_");
    let slug_title = clean.replace('_', " ").trim().to_owned();
    Some(ClassifiedCatalogUrl {
        scheme_key: "wikipedia".to_owned(),
        source_label: external_identifier_label("wikipedia").to_owned(),
        is_english_wikipedia: is_english,
        inferred_kind: None,
        identifier_scheme: is_english.then(|| "wikipedia".to_owned()),
        identifier_value: is_english.then_some(canonical_slug),
        wikipedia_slug_title: (!slug_title.is_empty()).then_some(slug_title),
    })
}

fn classify_book_or_screen(parsed: &Url, host: &str) -> Option<ClassifiedCatalogUrl> {
    let segs = non_empty_segments(parsed);
    if is_allowed_host_for_scheme("goodreads", host) {
        let ident = match segs.as_slice() {
            [a, b, id_slug, ..]
                if a.eq_ignore_ascii_case("book")
                    && b.eq_ignore_ascii_case("show")
                    && id_slug.bytes().next().is_some_and(|c| c.is_ascii_digit())
                    && is_safe_bare_identifier(id_slug) =>
            {
                Some(("goodreads", (*id_slug).to_owned()))
            }
            _ => None,
        };
        return Some(build_classified("goodreads", Some(EntryKind::Book), ident));
    }
    if is_allowed_host_for_scheme("openlibrary", host) {
        let ident = match segs.as_slice() {
            [a, work_id, ..]
                if a.eq_ignore_ascii_case("works") && is_openlibrary_work_id(work_id) =>
            {
                Some(("openlibrary", work_id.to_ascii_uppercase()))
            }
            _ => None,
        };
        return Some(build_classified("openlibrary", Some(EntryKind::Book), ident));
    }
    if is_allowed_host_for_scheme("letterboxd", host) {
        let ident = match segs.as_slice() {
            [a, slug, ..]
                if a.eq_ignore_ascii_case("film")
                    && is_safe_bare_identifier(slug)
                    && !LETTERBOXD_NON_FILM_SLUGS.contains(&slug.to_ascii_lowercase().as_str()) =>
            {
                Some(("letterboxd", slug.to_ascii_lowercase()))
            }
            _ => None,
        };
        return Some(build_classified("letterboxd", Some(EntryKind::Movie), ident));
    }
    if is_allowed_host_for_scheme("imdb", host) {
        let ident = segs
            .windows(2)
            .find(|w| w[0].eq_ignore_ascii_case("title") && is_imdb_title_id(w[1]))
            .map(|w| ("imdb", format!("tt{}", &w[1][2..])));
        return Some(build_classified("imdb", Some(EntryKind::Movie), ident));
    }
    if is_allowed_host_for_scheme("tmdb", host) {
        return Some(classify_tmdb(&segs));
    }
    None
}

fn is_openlibrary_work_id(seg: &str) -> bool {
    seg.is_ascii()
        && seg.len() >= 4
        && seg[..2].eq_ignore_ascii_case("ol")
        && seg[seg.len() - 1..].eq_ignore_ascii_case("w")
        && seg[2..seg.len() - 1].bytes().all(|b| b.is_ascii_digit())
}

fn is_imdb_title_id(seg: &str) -> bool {
    seg.is_ascii()
        && seg.len() >= 4
        && seg[..2].eq_ignore_ascii_case("tt")
        && seg[2..].bytes().all(|b| b.is_ascii_digit())
}

fn classify_tmdb(segs: &[&str]) -> ClassifiedCatalogUrl {
    match segs {
        [a, id_seg, ..] if a.eq_ignore_ascii_case("tv") => {
            let ident = leading_digits(id_seg).map(|id| ("tmdb_tv", id.to_owned()));
            build_classified("tmdb", Some(EntryKind::Tv), ident)
        }
        [a, id_seg, ..] if a.eq_ignore_ascii_case("movie") => {
            let ident = leading_digits(id_seg).map(|id| ("tmdb_movie", id.to_owned()));
            build_classified("tmdb", Some(EntryKind::Movie), ident)
        }
        [a] if a.eq_ignore_ascii_case("tv") => build_classified("tmdb", Some(EntryKind::Tv), None),
        _ => build_classified("tmdb", Some(EntryKind::Movie), None),
    }
}

fn classify_game_or_music(parsed: &Url, raw_url: &str, host: &str) -> Option<ClassifiedCatalogUrl> {
    let segs = non_empty_segments(parsed);
    if is_allowed_host_for_scheme("steam", host) {
        let ident = match segs.as_slice() {
            [a, app_id, ..]
                if a.eq_ignore_ascii_case("app")
                    && !app_id.is_empty()
                    && app_id.bytes().all(|b| b.is_ascii_digit()) =>
            {
                Some(("steam", (*app_id).to_owned()))
            }
            _ => None,
        };
        return Some(build_classified("steam", Some(EntryKind::Game), ident));
    }
    if is_allowed_host_for_scheme("igdb", host) {
        let ident = match segs.as_slice() {
            [a, slug, ..]
                if a.eq_ignore_ascii_case("games")
                    && is_safe_bare_identifier(slug)
                    && !IGDB_NON_GAME_SLUGS.contains(&slug.to_ascii_lowercase().as_str()) =>
            {
                Some(("igdb", slug.to_ascii_lowercase()))
            }
            _ => None,
        };
        return Some(build_classified("igdb", Some(EntryKind::Game), ident));
    }
    if is_allowed_host_for_scheme("spotify", host) {
        return Some(classify_spotify(raw_url));
    }
    if is_allowed_host_for_scheme("apple_music", host) {
        return Some(classify_apple_music(parsed, &segs));
    }
    if is_allowed_host_for_scheme("youtube_music", host) {
        return Some(classify_youtube_music(parsed, &segs));
    }
    classify_other_music(parsed, raw_url, host, &segs)
}

fn classify_spotify(raw_url: &str) -> ClassifiedCatalogUrl {
    if let Some((entity, id)) = extract_spotify_web_entity_and_id(raw_url)
        && !id.is_empty()
        && id.len() <= 64
        && id.bytes().all(|b| b.is_ascii_alphanumeric())
    {
        let kind = match entity.as_str() {
            "album" => EntryKind::Album,
            "track" => EntryKind::Song,
            "episode" => EntryKind::PodcastEpisode,
            "show" => EntryKind::Podcast,
            "artist" => EntryKind::Artist,
            _ => return build_classified("spotify", None, None),
        };
        return build_classified(
            "spotify",
            Some(kind),
            Some(("spotify", format!("spotify:{entity}:{id}"))),
        );
    }
    build_classified("spotify", Some(EntryKind::Album), None)
}

fn strip_optional_apple_id_prefix(segment: &str) -> Option<&str> {
    let digits = segment
        .strip_prefix("id")
        .or_else(|| segment.strip_prefix("ID"))
        .or_else(|| segment.strip_prefix("Id"))
        .or_else(|| segment.strip_prefix("iD"))
        .unwrap_or(segment);
    (!digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit())).then_some(digits)
}

fn classify_apple_music(parsed: &Url, segs: &[&str]) -> ClassifiedCatalogUrl {
    let has_track_query = parsed
        .query_pairs()
        .any(|(k, v)| k == "i" && !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit()));
    let has_song_seg = segs.iter().any(|s| s.eq_ignore_ascii_case("song"));
    if has_track_query || has_song_seg {
        return build_classified("apple_music", Some(EntryKind::Song), None);
    }
    let album_idx = segs.iter().position(|s| s.eq_ignore_ascii_case("album"));
    let numeric_album_id = album_idx.and_then(|idx| {
        segs[idx + 1..].iter().rev().find_map(|s| strip_optional_apple_id_prefix(s))
    });
    let ident = numeric_album_id.map(|id| ("apple_music", id.to_owned()));
    build_classified("apple_music", Some(EntryKind::Album), ident)
}

fn classify_youtube_music(parsed: &Url, segs: &[&str]) -> ClassifiedCatalogUrl {
    if segs == ["watch"] {
        let has_video =
            parsed.query_pairs().any(|(k, v)| k == "v" && is_valid_youtube_video_id(&v));
        if has_video {
            return build_classified("youtube_music", Some(EntryKind::Song), None);
        }
    }
    if let [a, seg] = segs
        && a.eq_ignore_ascii_case("browse")
        && seg.starts_with("MPREb")
    {
        let token = sanitize_youtube_music_token(seg);
        let ident = is_safe_bare_identifier(&token).then_some(("youtube_music", token));
        return build_classified("youtube_music", Some(EntryKind::Album), ident);
    }
    if segs == ["playlist"]
        && let Some((_, list_val)) = parsed.query_pairs().find(|(k, _)| k == "list")
    {
        let token = sanitize_youtube_music_token(&list_val);
        let is_album_playlist = (token.starts_with("OLAK5uy_") && token.len() > 8)
            || (token.starts_with("PL") && token.len() > 2);
        let ident = (is_album_playlist && is_safe_bare_identifier(&token))
            .then_some(("youtube_music", token));
        return build_classified("youtube_music", Some(EntryKind::Album), ident);
    }
    build_classified("youtube_music", Some(EntryKind::Album), None)
}

fn classify_other_music(
    parsed: &Url,
    raw_url: &str,
    host: &str,
    segs: &[&str],
) -> Option<ClassifiedCatalogUrl> {
    if is_allowed_host_for_scheme("bandcamp", host) {
        return Some(match segs {
            [a, slug] if a.eq_ignore_ascii_case("track") && !slug.is_empty() => build_classified(
                "bandcamp",
                Some(EntryKind::Song),
                clean_https_url_without_query(parsed).map(|u| ("bandcamp", u)),
            ),
            [a, slug] if a.eq_ignore_ascii_case("album") && !slug.is_empty() => build_classified(
                "bandcamp",
                Some(EntryKind::Album),
                clean_https_url_without_query(parsed).map(|u| ("bandcamp", u)),
            ),
            _ => build_classified("bandcamp", Some(EntryKind::Album), None),
        });
    }
    if is_allowed_host_for_scheme("discogs", host) {
        let release_id = segs
            .windows(2)
            .find(|w| w[0].eq_ignore_ascii_case("release"))
            .and_then(|w| leading_digits(w[1]));
        return Some(build_classified(
            "discogs",
            Some(EntryKind::Album),
            release_id.map(|id| ("discogs", id.to_owned())),
        ));
    }
    if is_allowed_host_for_scheme("rym", host) {
        let is_release = segs.len() >= 4 && segs[0].eq_ignore_ascii_case("release");
        let ident = if is_release {
            clean_https_url_without_query(parsed).map(|u| ("rym", u))
        } else {
            None
        };
        return Some(build_classified("rym", Some(EntryKind::Album), ident));
    }
    if is_allowed_host_for_scheme("musicbrainz", host) {
        if let Some(uuid) = normalize_musicbrainz_id(raw_url, "release") {
            return Some(build_classified(
                "musicbrainz",
                Some(EntryKind::Album),
                Some(("musicbrainz_release", uuid)),
            ));
        }
        if let Some(uuid) = normalize_musicbrainz_id(raw_url, "recording") {
            return Some(build_classified(
                "musicbrainz",
                Some(EntryKind::Song),
                Some(("musicbrainz_recording", uuid)),
            ));
        }
        return Some(build_classified("musicbrainz", Some(EntryKind::Album), None));
    }
    classify_streaming_music_host(parsed, host, segs)
}

fn classify_streaming_music_host(
    parsed: &Url,
    host: &str,
    segs: &[&str],
) -> Option<ClassifiedCatalogUrl> {
    for scheme in ["tidal", "deezer", "qobuz", "amazon_music"] {
        if !is_allowed_host_for_scheme(scheme, host) {
            continue;
        }
        let has_track =
            segs.windows(2).any(|w| w[0].eq_ignore_ascii_case("track") && !w[1].is_empty());
        let has_album = segs.windows(2).any(|w| {
            (w[0].eq_ignore_ascii_case("album") || w[0].eq_ignore_ascii_case("albums"))
                && !w[1].is_empty()
        });
        let kind = if has_track { EntryKind::Song } else { EntryKind::Album };
        let ident = if has_track || has_album {
            clean_https_url_without_query(parsed).map(|u| (scheme, u))
        } else {
            None
        };
        return Some(build_classified(scheme, Some(kind), ident));
    }
    None
}

fn classify_academic(parsed: &Url, raw_url: &str, host: &str) -> Option<ClassifiedCatalogUrl> {
    if is_allowed_host_for_scheme("arxiv", host) {
        let arxiv_id = canonical_arxiv_id_from_url(parsed, true)?;
        return Some(build_classified("arxiv", Some(EntryKind::Paper), Some(("arxiv", arxiv_id))));
    }
    if is_allowed_host_for_scheme("doi", host) {
        let doi = normalize_doi(raw_url)?;
        return Some(build_classified("doi", Some(EntryKind::Paper), Some(("doi", doi))));
    }
    None
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn wikipedia_classifies_english_non_english_and_rejects_namespaces_or_dots() {
        let en = classify_catalog_url("https://en.wikipedia.org/wiki/Piranesi_(novel)?wprov=sfla1")
            .unwrap();
        assert!(en.is_english_wikipedia);
        assert_eq!(en.source_label, "Wikipedia");
        assert_eq!(en.identifier_scheme.as_deref(), Some("wikipedia"));
        assert_eq!(en.identifier_value.as_deref(), Some("Piranesi_(novel)"));
        assert_eq!(en.wikipedia_slug_title.as_deref(), Some("Piranesi (novel)"));

        let fr = classify_catalog_url("https://fr.wikipedia.org/wiki/Les_Mis%C3%A9rables").unwrap();
        assert!(!fr.is_english_wikipedia);
        assert!(fr.identifier_scheme.is_none());
        assert_eq!(fr.wikipedia_slug_title.as_deref(), Some("Les Misérables"));

        let cpp = classify_catalog_url("https://en.wikipedia.org/wiki/C%2B%2B").unwrap();
        assert_eq!(cpp.wikipedia_slug_title.as_deref(), Some("C++"));

        let colon_title =
            classify_catalog_url("https://en.wikipedia.org/wiki/Dune:_Messiah").unwrap();
        assert_eq!(colon_title.identifier_value.as_deref(), Some("Dune:_Messiah"));

        assert!(
            classify_catalog_url("https://en.wikipedia.org/wiki/Special:Search?search=Dune")
                .is_none()
        );
        assert!(
            classify_catalog_url("https://en.wikipedia.org/wiki/Talk:Piranesi_(novel)").is_none()
        );
        assert!(classify_catalog_url("https://en.wikipedia.org/wiki/File:Cover.jpg").is_none());
        assert!(classify_catalog_url("https://en.wikipedia.org/wiki/Category:Novels").is_none());
        assert!(classify_catalog_url("https://en.wikipedia.org/wiki/..").is_none());
        assert!(classify_catalog_url("https://en.wikipedia.org/wiki/%2E%2E").is_none());
        assert!(
            classify_catalog_url("https://en.wikipedia.org/wiki/Piranesi?action=edit").is_none()
        );
    }

    #[test]
    fn book_screen_game_urls_extract_canonical_ids_from_path_only() {
        let gr = classify_catalog_url(
            "https://www.goodreads.com/book/show/50202953-piranesi?from_search=true",
        )
        .unwrap();
        assert_eq!(gr.inferred_kind, Some(EntryKind::Book));
        assert_eq!(gr.identifier_scheme.as_deref(), Some("goodreads"));
        assert_eq!(gr.identifier_value.as_deref(), Some("50202953-piranesi"));

        let ol =
            classify_catalog_url("https://openlibrary.org/works/OL20829400W/Piranesi").unwrap();
        assert_eq!(ol.identifier_scheme.as_deref(), Some("openlibrary"));
        assert_eq!(ol.identifier_value.as_deref(), Some("OL20829400W"));

        let ol_query_trap =
            classify_catalog_url("https://openlibrary.org/search?q=/works/OL20829400W").unwrap();
        assert!(ol_query_trap.identifier_scheme.is_none());

        let imdb =
            classify_catalog_url("https://www.imdb.com/title/tt0079944/?ref_=fn_al_tt_1").unwrap();
        assert_eq!(imdb.identifier_scheme.as_deref(), Some("imdb"));
        assert_eq!(imdb.identifier_value.as_deref(), Some("tt0079944"));

        let imdb_localized =
            classify_catalog_url("https://www.imdb.com/de/title/tt0079944/").unwrap();
        assert_eq!(imdb_localized.identifier_scheme.as_deref(), Some("imdb"));
        assert_eq!(imdb_localized.identifier_value.as_deref(), Some("tt0079944"));

        let imdb_query_trap =
            classify_catalog_url("https://www.imdb.com/search/title/?redirect=/title/tt0079944")
                .unwrap();
        assert!(imdb_query_trap.identifier_scheme.is_none());

        let lb = classify_catalog_url("https://letterboxd.com/film/stalker/reviews/?utm_source=x")
            .unwrap();
        assert_eq!(lb.identifier_scheme.as_deref(), Some("letterboxd"));
        assert_eq!(lb.identifier_value.as_deref(), Some("stalker"));

        let tmdb_tv =
            classify_catalog_url("https://www.themoviedb.org/tv/95396-severance?language=en-US")
                .unwrap();
        assert_eq!(tmdb_tv.inferred_kind, Some(EntryKind::Tv));
        assert_eq!(tmdb_tv.identifier_scheme.as_deref(), Some("tmdb_tv"));
        assert_eq!(tmdb_tv.identifier_value.as_deref(), Some("95396"));

        let tmdb_popular = classify_catalog_url("https://www.themoviedb.org/tv/popular").unwrap();
        assert_eq!(tmdb_popular.inferred_kind, Some(EntryKind::Tv));
        assert!(tmdb_popular.identifier_scheme.is_none());

        let steam =
            classify_catalog_url("https://store.steampowered.com/app/1145360/Hades/?snr=1_7")
                .unwrap();
        assert_eq!(steam.inferred_kind, Some(EntryKind::Game));
        assert_eq!(steam.identifier_scheme.as_deref(), Some("steam"));
        assert_eq!(steam.identifier_value.as_deref(), Some("1145360"));

        let igdb_top = classify_catalog_url("https://www.igdb.com/games/top-100").unwrap();
        assert!(igdb_top.identifier_scheme.is_none());
    }

    #[test]
    fn music_and_academic_urls_handle_apple_tracks_yt_music_spotify_mb_doi_and_arxiv_html() {
        let am_album =
            classify_catalog_url("https://music.apple.com/us/album/in-rainbows/1109714933")
                .unwrap();
        assert_eq!(am_album.inferred_kind, Some(EntryKind::Album));
        assert_eq!(am_album.identifier_scheme.as_deref(), Some("apple_music"));
        assert_eq!(am_album.identifier_value.as_deref(), Some("1109714933"));

        let am_song = classify_catalog_url(
            "https://music.apple.com/us/album/in-rainbows/1109714933?i=1109715100",
        )
        .unwrap();
        assert_eq!(am_song.inferred_kind, Some(EntryKind::Song));
        assert!(am_song.identifier_scheme.is_none());

        let ytm_song =
            classify_catalog_url("https://music.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        assert_eq!(ytm_song.inferred_kind, Some(EntryKind::Song));
        assert!(ytm_song.identifier_scheme.is_none());

        let ytm_artist =
            classify_catalog_url("https://music.youtube.com/browse/UC1234567890123456789012")
                .unwrap();
        assert!(ytm_artist.identifier_scheme.is_none());

        let ytm_album =
            classify_catalog_url("https://music.youtube.com/browse/MPREb_xyz789").unwrap();
        assert_eq!(ytm_album.identifier_scheme.as_deref(), Some("youtube_music"));
        assert_eq!(ytm_album.identifier_value.as_deref(), Some("MPREb_xyz789"));

        let sp_http =
            classify_catalog_url("http://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT").unwrap();
        assert_eq!(sp_http.inferred_kind, Some(EntryKind::Song));
        assert_eq!(
            sp_http.identifier_value.as_deref(),
            Some("spotify:track:4cOdK2wGLETKBW3PvgPWqT")
        );

        let itunes_id_prefix =
            classify_catalog_url("https://itunes.apple.com/us/album/in-rainbows/id1109714933")
                .unwrap();
        assert_eq!(itunes_id_prefix.identifier_scheme.as_deref(), Some("apple_music"));
        assert_eq!(itunes_id_prefix.identifier_value.as_deref(), Some("1109714933"));

        let sp_playlist =
            classify_catalog_url("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M")
                .unwrap();
        assert!(sp_playlist.inferred_kind.is_none());
        assert!(sp_playlist.identifier_scheme.is_none());

        let sp_malformed = classify_catalog_url("https://open.spotify.com/album/foo@bar").unwrap();
        assert!(sp_malformed.identifier_scheme.is_none());

        let sp_bad = classify_catalog_url("https://open.spotify.com/album/").unwrap();
        assert!(sp_bad.identifier_scheme.is_none());

        let mb_bad = classify_catalog_url("https://musicbrainz.org/release/add").unwrap();
        assert!(mb_bad.identifier_scheme.is_none());

        let arxiv_html = classify_catalog_url("https://arxiv.org/html/2401.12345v2").unwrap();
        assert_eq!(arxiv_html.inferred_kind, Some(EntryKind::Paper));
        assert_eq!(arxiv_html.identifier_scheme.as_deref(), Some("arxiv"));
        assert_eq!(arxiv_html.identifier_value.as_deref(), Some("2401.12345"));

        let www_doi = classify_catalog_url("https://www.doi.org/10.1145/359545.359563").unwrap();
        assert_eq!(www_doi.inferred_kind, Some(EntryKind::Paper));
        assert_eq!(www_doi.identifier_scheme.as_deref(), Some("doi"));
        assert_eq!(www_doi.identifier_value.as_deref(), Some("10.1145/359545.359563"));

        assert!(classify_catalog_url("https://blog.example.com/why-i-loved-piranesi").is_none());
        assert!(classify_catalog_url("https://user:pass@imdb.com/title/tt0079944").is_none());
    }
}
