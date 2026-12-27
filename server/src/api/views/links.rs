use std::collections::{HashMap, HashSet};

use roche_core::{
    boards::DiscussionLink,
    external_links::{external_identifier_display_label, is_allowed_host_for_scheme},
    identity::canonicalize_sync_url,
    identity_norm::is_wikipedia_host,
};

pub use crate::util::url_guard::sanitize_public_http_href as sanitize_non_local_href;
use crate::{db::CatalogEntry, domain::EntryKind, service::RocheService};

const IGNORED_WEB_MUSIC_SCHEMES: [&str; 7] =
    ["youtube_music", "apple_music", "tidal", "deezer", "qobuz", "amazon_music", "bandcamp"];

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[serde(rename_all = "snake_case")]
pub enum WebLinkIcon {
    Wikipedia,
    Spotify,
    Film,
    Book,
    Paper,
    Game,
    Rss,
    Discussion,
    External,
}

impl WebLinkIcon {
    #[must_use]
    fn for_scheme(scheme: &str) -> Self {
        match scheme {
            "wikipedia" => Self::Wikipedia,
            "spotify" => Self::Spotify,
            "imdb" | "tmdb_movie" | "tmdb_tv" | "tmdb" => Self::Film,
            "isbn" | "openlibrary" | "goodreads" => Self::Book,
            "arxiv" => Self::Paper,
            "igdb" => Self::Game,
            "feed_url" => Self::Rss,
            "hacker_news" | "lobsters" | "reddit" | "discussion" => Self::Discussion,
            _ => Self::External,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct WebExternalLink {
    pub label: String,
    pub href: String,
    pub icon: WebLinkIcon,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum UrlHostClass {
    Wikipedia,
    Spotify,
    IgnoredMusic,
}

const fn is_music_kind(kind: EntryKind) -> bool {
    matches!(kind, EntryKind::Album | EntryKind::Song | EntryKind::Artist)
}

fn is_web_visible_scheme(kind: EntryKind, scheme: &str) -> bool {
    if IGNORED_WEB_MUSIC_SCHEMES.contains(&scheme) || matches!(scheme, "slug" | "tag") {
        return false;
    }
    if is_music_kind(kind) {
        return matches!(scheme, "wikipedia" | "spotify");
    }
    true
}

fn is_ignored_music_host(host: &str) -> bool {
    IGNORED_WEB_MUSIC_SCHEMES.iter().any(|scheme| is_allowed_host_for_scheme(scheme, host))
}

fn classify_url_host(raw_url: &str) -> Option<UrlHostClass> {
    let parsed = url::Url::parse(raw_url).ok()?;
    let host = parsed.host_str()?;
    if is_ignored_music_host(host) {
        return Some(UrlHostClass::IgnoredMusic);
    }
    if crate::util::is_spotify_host(Some(host)) {
        return Some(UrlHostClass::Spotify);
    }
    if is_wikipedia_host(host) {
        return Some(UrlHostClass::Wikipedia);
    }
    None
}

fn has_valid_scheme(entry: &CatalogEntry, target_scheme: &str) -> bool {
    entry
        .identifiers
        .iter()
        .any(|i| i.scheme.eq_ignore_ascii_case(target_scheme) && i.external_url().is_some())
}

fn build_standalone_url_link(
    kind: EntryKind,
    href: &str,
    generic_label: &str,
    defer_wikipedia: bool,
    defer_spotify: bool,
) -> Option<(Option<UrlHostClass>, WebExternalLink)> {
    match classify_url_host(href) {
        Some(UrlHostClass::Wikipedia) if !defer_wikipedia => Some((
            Some(UrlHostClass::Wikipedia),
            WebExternalLink {
                label: "Wikipedia".to_owned(),
                href: href.to_owned(),
                icon: WebLinkIcon::Wikipedia,
            },
        )),
        Some(UrlHostClass::Spotify) if !defer_spotify => Some((
            Some(UrlHostClass::Spotify),
            WebExternalLink {
                label: "Spotify".to_owned(),
                href: href.to_owned(),
                icon: WebLinkIcon::Spotify,
            },
        )),
        None if !is_music_kind(kind) => Some((
            None,
            WebExternalLink {
                label: generic_label.to_owned(),
                href: href.to_owned(),
                icon: WebLinkIcon::External,
            },
        )),
        _ => None,
    }
}

/// Resolves the display label for a persisted [`DiscussionLink`], falling back from an explicit
/// non-blank label to the canonical source label (or `"Discussion"` when the source is blank).
#[must_use]
pub fn discussion_link_label(disc: &DiscussionLink) -> String {
    disc.label
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map_or_else(|| external_identifier_display_label(&disc.source), ToOwned::to_owned)
}

/// Collects deduplicated external links to render in the web UI.
///
/// Music entries (`Album`, `Song`, `Artist`) only display Wikipedia and Spotify; unused music
/// streaming services are suppressed across all entry kinds.
#[must_use]
pub fn collect_web_external_links(
    entry: &CatalogEntry,
    source_label: Option<&str>,
) -> Vec<WebExternalLink> {
    let mut links = Vec::new();
    let mut seen_urls = HashSet::new();
    let mut seen_wikipedia = false;
    let mut seen_spotify = false;

    if let Some(src_lbl) = source_label
        && let Some(u) = entry.url.as_deref().and_then(sanitize_non_local_href)
        && let Some((cls, link)) = build_standalone_url_link(
            entry.kind,
            u,
            src_lbl,
            has_valid_scheme(entry, "wikipedia"),
            has_valid_scheme(entry, "spotify"),
        )
        && seen_urls.insert(canonicalize_sync_url(u))
    {
        seen_wikipedia |= cls == Some(UrlHostClass::Wikipedia);
        seen_spotify |= cls == Some(UrlHostClass::Spotify);
        links.push(link);
    }

    for ident in entry.sorted_external_identifiers() {
        let scheme = ident.scheme.trim().to_ascii_lowercase();
        if !is_web_visible_scheme(entry.kind, &scheme) {
            continue;
        }
        let Some(ext_url) = ident.external_url() else {
            continue;
        };
        let Some(safe_href) = sanitize_non_local_href(&ext_url) else {
            continue;
        };
        let host_cls = classify_url_host(safe_href);
        match host_cls {
            Some(UrlHostClass::IgnoredMusic) => continue,
            Some(UrlHostClass::Wikipedia) if seen_wikipedia => continue,
            Some(UrlHostClass::Spotify) if seen_spotify => continue,
            Some(UrlHostClass::Wikipedia) => seen_wikipedia = true,
            Some(UrlHostClass::Spotify) => seen_spotify = true,
            None => {}
        }
        if !seen_urls.insert(canonicalize_sync_url(safe_href)) {
            continue;
        }
        let (label, icon) = match (scheme.as_str(), host_cls) {
            ("url", Some(UrlHostClass::Wikipedia)) => ("Wikipedia", WebLinkIcon::Wikipedia),
            ("url", Some(UrlHostClass::Spotify)) => ("Spotify", WebLinkIcon::Spotify),
            _ => (ident.label(), WebLinkIcon::for_scheme(&scheme)),
        };
        links.push(WebExternalLink { label: label.to_owned(), href: safe_href.to_owned(), icon });
    }

    if !is_music_kind(entry.kind)
        && let Some(arr) = entry.metadata.get("discussions").and_then(serde_json::Value::as_array)
    {
        for raw in arr {
            let Ok(disc) = serde_json::from_value::<DiscussionLink>(raw.clone()) else {
                continue;
            };
            let Some(safe_href) = sanitize_non_local_href(&disc.url) else {
                continue;
            };
            if !seen_urls.insert(canonicalize_sync_url(safe_href)) {
                continue;
            }
            links.push(WebExternalLink {
                label: discussion_link_label(&disc),
                href: safe_href.to_owned(),
                icon: WebLinkIcon::Discussion,
            });
        }
    }

    if source_label.is_none()
        && links.is_empty()
        && let Some(u) = entry.url.as_deref().and_then(sanitize_non_local_href)
        && let Some((_, link)) = build_standalone_url_link(entry.kind, u, "Web", false, false)
    {
        links.push(link);
    }

    links
}

/// Resolves the primary external URL for keyboard-opening an entry in the web ranking UI.
#[must_use]
pub fn web_primary_open_url(entry: &CatalogEntry) -> Option<String> {
    collect_web_external_links(entry, Some("Open Source")).into_iter().next().map(|l| l.href)
}

pub async fn load_artist_id_by_lower_name(
    service: &RocheService,
    creator_names: &[String],
) -> HashMap<String, String> {
    let mut lookup = Vec::with_capacity(creator_names.len());
    let mut alias_pairs = Vec::new();
    for raw in creator_names {
        let stripped = roche_core::math::strip_inline_math_delimiters(raw);
        let raw_key = raw.trim().to_lowercase();
        let clean_key = stripped.trim().to_lowercase();
        lookup.push(raw.clone());
        if clean_key != raw_key && !clean_key.is_empty() {
            lookup.push(stripped);
            alias_pairs.push((raw_key, clean_key));
        }
    }
    let mut map =
        service.db().catalog().find_artist_ids_by_names(&lookup).await.unwrap_or_default();
    for (raw_key, clean_key) in alias_pairs {
        if !map.contains_key(&clean_key)
            && let Some(id) = map.get(&raw_key).cloned()
        {
            map.insert(clean_key, id);
        }
    }
    map
}

#[must_use]
pub fn extract_entry_tags(entry: &CatalogEntry) -> Vec<String> {
    let mut tags = Vec::new();
    for key in ["genres", "styles", "topics"] {
        if let Some(arr) = entry.metadata.get(key).and_then(serde_json::Value::as_array) {
            for val in arr {
                if let Some(s) = val.as_str().map(str::trim).filter(|s| !s.is_empty())
                    && !tags.iter().any(|existing: &String| existing.eq_ignore_ascii_case(s))
                {
                    tags.push(s.to_owned());
                    if tags.len() >= 5 {
                        return tags;
                    }
                }
            }
        }
    }
    tags
}

#[cfg(test)]
mod tests {
    use roche_core::UtcDateTime;

    use super::*;
    use crate::domain::EntryIdentifier;

    fn sample_entry(
        kind: EntryKind,
        url: Option<&str>,
        identifiers: Vec<EntryIdentifier>,
        metadata: serde_json::Value,
    ) -> CatalogEntry {
        let now = UtcDateTime::UNIX_EPOCH;
        CatalogEntry {
            id: "entry-1".to_owned(),
            kind,
            title: "Sample".to_owned(),
            creators: Vec::new(),
            release_year: None,
            url: url.map(str::to_owned),
            published_at: None,
            summary: None,
            thumbnail_url: None,
            metadata,
            merged_into_id: None,
            identifiers,
            created_at: now,
            updated_at: now,
        }
    }

    #[test]
    fn suppresses_www_tidal_and_other_ignored_music_hosts() {
        let entry = sample_entry(
            EntryKind::Article,
            Some("https://www.tidal.com/browse/album/12345"),
            vec![
                EntryIdentifier {
                    scheme: "url".to_owned(),
                    value: "https://www.tidal.com/browse/track/999".to_owned(),
                },
                EntryIdentifier {
                    scheme: "url".to_owned(),
                    value: "https://artist.bandcamp.com/album/demo".to_owned(),
                },
                EntryIdentifier {
                    scheme: "url".to_owned(),
                    value: "https://en.wikipedia.org/wiki/Kind_of_Blue".to_owned(),
                },
            ],
            serde_json::json!({}),
        );

        let links = collect_web_external_links(&entry, Some("Source"));
        assert_eq!(links.len(), 1);
        assert_eq!(links[0].label, "Wikipedia");
        assert_eq!(links[0].icon, WebLinkIcon::Wikipedia);
        assert_eq!(links[0].href, "https://en.wikipedia.org/wiki/Kind_of_Blue");
    }

    #[test]
    fn discussion_link_label_normalizes_case_hyphens_and_blanks() {
        let disc = |source: &str, label: Option<&str>| DiscussionLink {
            source: source.to_owned(),
            url: "https://news.ycombinator.com/item?id=1".to_owned(),
            external_id: None,
            label: label.map(str::to_owned),
        };

        assert_eq!(discussion_link_label(&disc("Hacker-News", None)), "Hacker News");
        assert_eq!(discussion_link_label(&disc("HACKER_NEWS", Some("   "))), "Hacker News");
        assert_eq!(discussion_link_label(&disc("  ", None)), "Discussion");
        assert_eq!(discussion_link_label(&disc("Lobsters", None)), "Lobsters");
        assert_eq!(discussion_link_label(&disc("hacker_news", Some("  HN Thread  "))), "HN Thread");
    }
}
