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
