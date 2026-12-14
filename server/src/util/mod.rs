pub mod clock;
pub mod fs_perms;
pub mod hash;
pub use roche_core::media_urls;
pub mod rate_limit;
pub mod terminal;
pub mod url_guard;

pub const fn default_true() -> bool {
    true
}

#[must_use]
pub fn is_spotify_host(host: Option<&str>) -> bool {
    host.is_some_and(|h| {
        let norm = h.trim_end_matches('.');
        norm.eq_ignore_ascii_case("open.spotify.com")
            || norm.eq_ignore_ascii_case("play.spotify.com")
    })
}

#[must_use]
pub fn is_spotify_web_url(raw: &str) -> bool {
    url::Url::parse(raw).is_ok_and(|parsed| {
        matches!(parsed.scheme(), "http" | "https") && is_spotify_host(parsed.host_str())
    })
}

/// Validates a bare Spotify base-62 identifier token (15..=30 ASCII alphanumeric characters).
#[must_use]
pub fn is_valid_spotify_id(id: &str) -> bool {
    (15..=30).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric())
}

fn validate_spotify_entity_token(raw: &str) -> Option<String> {
    let clean = raw.split('?').next().unwrap_or(raw).trim();
    (!clean.is_empty() && clean.len() <= 64 && clean.bytes().all(|b| b.is_ascii_alphanumeric()))
        .then(|| clean.to_owned())
}

fn extract_normalized_spotify_entity_id(raw: &str, expected_entity: &str) -> Option<String> {
    let normalized = roche_core::identity_norm::normalize_spotify_identifier(
        crate::domain::EntryKind::Article,
        raw,
    );
    let rest = normalized.strip_prefix("spotify:")?;
    let (entity, id) = rest.split_once(':')?;
    if !entity.eq_ignore_ascii_case(expected_entity) {
        return None;
    }
    validate_spotify_entity_token(id)
}

/// Extracts a validated Spotify entity ID (`album`, `track`, `artist`, etc.) from an HTTP(S)
/// Spotify web URL (`open.spotify.com` / `play.spotify.com`), delegating URL normalization to
/// [`roche_core::identity_norm::normalize_spotify_identifier`].
#[must_use]
pub fn extract_spotify_web_entity_id(raw: &str, expected_entity: &str) -> Option<String> {
    let trimmed = raw.trim();
    if !is_spotify_web_url(trimmed) {
        return None;
    }
    extract_normalized_spotify_entity_id(trimmed, expected_entity)
}

/// Extracts a validated Spotify entity ID (`album`, `track`, `artist`, etc.) from a
/// `spotify:<entity>:<id>` URI, an HTTP(S) Spotify web URL, or (when `allow_bare_id` is `true`)
/// a bare 15..=30 character alphanumeric Spotify ID.
#[must_use]
pub fn extract_spotify_entity_id(
    raw: &str,
    expected_entity: &str,
    allow_bare_id: bool,
) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if allow_bare_id && is_valid_spotify_id(trimmed) {
        return Some(trimmed.to_owned());
    }
    if let Some(uri_rest) = trimmed.strip_prefix("spotify:") {
        if uri_rest.split(':').count() != 2 {
            return None;
        }
        return extract_normalized_spotify_entity_id(trimmed, expected_entity);
    }
    extract_spotify_web_entity_id(trimmed, expected_entity)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_spotify_entity_id_handles_uris_urls_bare_ids_and_rejects_invalid() {
        assert_eq!(
            extract_spotify_entity_id("spotify:album:1weenld61qoidwYuZ1GESA", "album", true)
                .as_deref(),
            Some("1weenld61qoidwYuZ1GESA")
        );
        assert_eq!(
            extract_spotify_entity_id(
                "HTTPS://open.spotify.com/intl-en/album/1weenld61qoidwYuZ1GESA?si=abc",
                "album",
                true
            )
            .as_deref(),
            Some("1weenld61qoidwYuZ1GESA")
        );
        assert_eq!(
            extract_spotify_entity_id(
                "https://open.spotify.com./album/1weenld61qoidwYuZ1GESA?si=abc",
                "album",
                false
            )
            .as_deref(),
            Some("1weenld61qoidwYuZ1GESA")
        );
        assert_eq!(
            extract_spotify_entity_id(
                "https://play.spotify.com./track/6Fe3Flc9SjE03pqwD6PVQl?si=xyz",
                "track",
                false
            )
            .as_deref(),
            Some("6Fe3Flc9SjE03pqwD6PVQl")
        );
        assert_eq!(
            extract_spotify_entity_id("1weenld61qoidwYuZ1GESA", "album", true).as_deref(),
            Some("1weenld61qoidwYuZ1GESA")
        );
        // Bare IDs rejected when disallowed or too short.
        assert_eq!(extract_spotify_entity_id("6Fe3Flc9SjE03pqwD6PVQl", "track", false), None);
        assert_eq!(extract_spotify_entity_id("shortid", "album", true), None);
        // Extra URI segments are rejected.
        assert_eq!(
            extract_spotify_entity_id("spotify:album:1weenld61qoidwYuZ1GESA:extra", "album", true),
            None
        );
        // Wrong entity, non-Spotify host, non-HTTP scheme, and non-ASCII are rejected.
        assert_eq!(
            extract_spotify_entity_id("spotify:track:6Fe3Flc9SjE03pqwD6PVQl", "album", true),
            None
        );
        assert_eq!(
            extract_spotify_entity_id(
                "https://evil.example/track/6Fe3Flc9SjE03pqwD6PVQl",
                "track",
                false
            ),
            None
        );
        assert_eq!(
            extract_spotify_entity_id(
                "ftp://open.spotify.com/track/6Fe3Flc9SjE03pqwD6PVQl",
                "track",
                false
            ),
            None
        );
        assert_eq!(extract_spotify_entity_id("日本語テストアルバム", "album", true), None);
        // URL-only helper rejects URIs and bare IDs.
        assert_eq!(
            extract_spotify_web_entity_id("spotify:album:1weenld61qoidwYuZ1GESA", "album"),
            None
        );
        assert_eq!(extract_spotify_web_entity_id("1weenld61qoidwYuZ1GESA", "album"), None);
    }
}
