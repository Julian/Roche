use std::borrow::Cow;

use url::{Host, Url};

use crate::{
    classify::NON_FEED_WEB_EXTENSIONS,
    document_meta::strip_prefix_ignore_ascii_case,
    media_urls::{is_direct_audio_path, is_direct_video_path},
    url_guard::{
        MAX_SYNC_URL_LEN, has_ascii_control_byte, is_strict_decimal_ipv4,
        starts_with_http_scheme_ci, strip_http_scheme_ci,
    },
};

/// Whether a subscription wrapper URL specifically denotes a podcast subscription or a generic
/// RSS/Atom feed subscription.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FeedSubscriptionSchemeKind {
    Podcast,
    GenericFeed,
}

const PODCAST_URI_SCHEMES: [&str; 4] = ["pcast:", "itpc:", "podcast:", "podcasts:"];
const GENERIC_FEED_URI_SCHEMES: [&str; 2] = ["feed:", "rss:"];
const NON_HOST_EXTRA_EXTENSIONS: [&str; 5] = ["xml", "rss", "atom", "shtml", "cgi"];
const MAX_UNWRAP_DEPTH: usize = 2;
const MAX_GOOGLE_PODCASTS_BASE64_LEN: usize = 4_096;

#[must_use]
pub fn is_subscribe_on_android_host(host: Option<&str>) -> bool {
    let Some(raw) = host else {
        return false;
    };
    let trimmed = raw.trim();
    let normalized = trimmed.strip_suffix('.').unwrap_or(trimmed).to_ascii_lowercase();
    normalized == "subscribeonandroid.com" || normalized == "www.subscribeonandroid.com"
}

#[must_use]
pub fn is_google_podcasts_host(host: Option<&str>) -> bool {
    let Some(raw) = host else {
        return false;
    };
    let trimmed = raw.trim();
    let normalized = trimmed.strip_suffix('.').unwrap_or(trimmed).to_ascii_lowercase();
    normalized == "podcasts.google.com"
}

/// Returns `true` when `url` is a Google Podcasts `/feed` or `/feed/...` wrapper URL.
#[must_use]
pub fn is_google_podcasts_feed_wrapper_url(url: &Url) -> bool {
    if !matches!(url.scheme(), "http" | "https") || !is_google_podcasts_host(url.host_str()) {
        return false;
    }
    let trimmed_path = url.path().trim_start_matches('/');
    trimmed_path.eq_ignore_ascii_case("feed")
        || strip_prefix_ignore_ascii_case(trimmed_path, "feed/").is_some()
}

/// Returns `true` when `url` is an HTTP(S) subscription wrapper URL (`subscribeonandroid.com` or
/// `podcasts.google.com/feed/...`) that must be unwrapped rather than subscribed to directly.
#[must_use]
pub fn is_feed_subscription_wrapper_url(url: &Url) -> bool {
    matches!(url.scheme(), "http" | "https")
        && (is_subscribe_on_android_host(url.host_str())
            || is_google_podcasts_feed_wrapper_url(url))
}

fn extract_raw_host_from_authority(authority: &str) -> Option<&str> {
    let host_port = authority.rsplit_once('@').map_or(authority, |(_, rest)| rest);
    if host_port.is_empty() {
        return None;
    }
    if host_port.starts_with('[') {
        let close_idx = host_port.find(']')?;
        Some(&host_port[..=close_idx])
    } else {
        let raw_host = host_port.split(':').next().unwrap_or(host_port);
        (!raw_host.is_empty()).then_some(raw_host)
    }
}

fn is_valid_subscribe_on_android_target_host(url: &Url) -> bool {
    match url.host() {
        Some(Host::Ipv4(_) | Host::Ipv6(_)) => true,
        Some(Host::Domain(domain)) => {
            let stripped = domain.strip_suffix('.').unwrap_or(domain);
            let normalized = stripped.to_ascii_lowercase();
            if normalized == "localhost" {
                return true;
            }
            let Some((_, tld)) = normalized.rsplit_once('.') else {
                return false;
            };
            !normalized.split('.').any(str::is_empty)
                && tld.len() >= 2
                && tld.as_bytes()[0].is_ascii_alphabetic()
                && !NON_FEED_WEB_EXTENSIONS.contains(&tld)
                && !NON_HOST_EXTRA_EXTENSIONS.contains(&tld)
                && !is_direct_audio_path(&normalized)
                && !is_direct_video_path(&normalized)
        }
        None => false,
    }
}

fn validate_unwrapped_http_url(candidate: &str) -> Option<Url> {
    if has_ascii_control_byte(candidate)
        || candidate.contains('\\')
        || candidate.chars().any(char::is_whitespace)
    {
        return None;
    }
    let after_scheme = strip_http_scheme_ci(candidate)?;
    if after_scheme.is_empty() || after_scheme.starts_with(['/', '\\']) {
        return None;
    }
    let authority_end = after_scheme.find(['/', '?', '#']).unwrap_or(after_scheme.len());
    let authority = &after_scheme[..authority_end];
    if authority.is_empty() {
        return None;
    }
    let raw_host = extract_raw_host_from_authority(authority)?;
    let parsed = Url::parse(candidate).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none_or(str::is_empty) {
        return None;
    }
    // Reject empty-userinfo `@` / `:@` parser differentials (e.g. `pcast://@example.com/feed.xml`,
    // `pcast://:@example.com/feed.xml`) while preserving non-empty `user:pass@` so downstream
    // validators surface explicit SSRF/cred errors.
    if authority.contains('@')
        && parsed.username().is_empty()
        && parsed.password().is_none_or(str::is_empty)
    {
        return None;
    }
    // Reject non-canonical IPv4 literals (hex/octal/integer) before WHATWG canonicalizes them
    // into decimal IPv4 strings that would otherwise bypass downstream raw-host checks.
    if matches!(parsed.host(), Some(Host::Ipv4(_))) && !is_strict_decimal_ipv4(raw_host) {
        return None;
    }
    Some(parsed)
}

fn unwrap_custom_scheme_once(raw: &str) -> Option<(String, FeedSubscriptionSchemeKind)> {
    let (rest, kind) = PODCAST_URI_SCHEMES
        .iter()
        .find_map(|prefix| {
            strip_prefix_ignore_ascii_case(raw, prefix)
                .map(|r| (r, FeedSubscriptionSchemeKind::Podcast))
        })
        .or_else(|| {
            GENERIC_FEED_URI_SCHEMES.iter().find_map(|prefix| {
                strip_prefix_ignore_ascii_case(raw, prefix)
                    .map(|r| (r, FeedSubscriptionSchemeKind::GenericFeed))
            })
        })?;

    if let Some(after_slashes) = rest.strip_prefix("//") {
        if after_slashes.is_empty() || after_slashes.starts_with(['/', '\\']) {
            return None;
        }
        let candidate = if starts_with_http_scheme_ci(after_slashes) {
            Cow::Borrowed(after_slashes)
        } else {
            let before_query = after_slashes.split(['?', '#']).next().unwrap_or(after_slashes);
            if before_query.contains("://") {
                return None;
            }
            Cow::Owned(format!("https://{after_slashes}"))
        };
        let unwrapped = validate_unwrapped_http_url(&candidate)?;
        return Some((unwrapped.into(), kind));
    }

    if starts_with_http_scheme_ci(rest) {
        let unwrapped = validate_unwrapped_http_url(rest)?;
        return Some((unwrapped.into(), kind));
    }

    None
}

fn strip_collapsed_http_scheme_ci(raw: &str) -> Option<(&'static str, &str)> {
    if let Some(rest) = strip_prefix_ignore_ascii_case(raw, "https:/") {
        if !rest.is_empty() && !rest.starts_with(['/', '\\']) {
            return Some(("https://", rest));
        }
    } else if let Some(rest) = strip_prefix_ignore_ascii_case(raw, "http:/")
        && !rest.is_empty()
        && !rest.starts_with(['/', '\\'])
    {
        return Some(("http://", rest));
    }
    None
}

fn is_dot_segment(segment: &str) -> bool {
    segment == "."
        || segment == ".."
        || segment.eq_ignore_ascii_case("%2e")
        || segment.eq_ignore_ascii_case(".%2e")
        || segment.eq_ignore_ascii_case("%2e.")
        || segment.eq_ignore_ascii_case("%2e%2e")
}

fn raw_path_contains_dot_segment(raw_path: &str) -> bool {
    raw_path.split('/').any(is_dot_segment)
}

fn extract_verified_wrapper_raw_tail(
    outer_str: &str,
    matches_host: impl Fn(Option<&str>) -> bool,
) -> Option<&str> {
    // Validate the raw outer authority before WHATWG normalization so parser differentials
    // (`///`, `?next=/`, `#/`, `@`, `:@`, `:`, `..`) are rejected deterministically.
    let after_outer_scheme = strip_http_scheme_ci(outer_str)?;
    if after_outer_scheme.is_empty() || after_outer_scheme.starts_with(['/', '\\']) {
        return None;
    }
    let authority_end = after_outer_scheme.find(['/', '?', '#'])?;
    if after_outer_scheme.as_bytes()[authority_end] != b'/' {
        return None;
    }
    let outer_authority = &after_outer_scheme[..authority_end];
    if outer_authority.contains(['@', ':']) || !matches_host(Some(outer_authority)) {
        return None;
    }

    let outer = Url::parse(outer_str).ok()?;
    if !matches!(outer.scheme(), "http" | "https")
        || !matches_host(outer.host_str())
        || !outer.username().is_empty()
        || outer.password().is_some()
        || outer.port().is_some()
    {
        return None;
    }

    Some(&after_outer_scheme[authority_end + 1..])
}

fn unwrap_subscribe_on_android_once(raw: &str) -> Option<(String, FeedSubscriptionSchemeKind)> {
    let outer_str = if starts_with_http_scheme_ci(raw) {
        Cow::Borrowed(raw)
    } else if strip_prefix_ignore_ascii_case(raw, "subscribeonandroid.com/").is_some()
        || strip_prefix_ignore_ascii_case(raw, "www.subscribeonandroid.com/").is_some()
    {
        Cow::Owned(format!("https://{raw}"))
    } else {
        return None;
    };

    // Slice the raw tail directly after the outer authority so WHATWG dot-segment collapsing on
    // `subscribeonandroid.com` can never fabricate a fake host segment.
    let raw_tail = extract_verified_wrapper_raw_tail(&outer_str, is_subscribe_on_android_host)?;
    if raw_tail.is_empty() || raw_tail.starts_with(['/', '\\', '?', '#']) {
        return None;
    }
    let raw_path_part = raw_tail.split(['?', '#']).next().unwrap_or(raw_tail);
    if raw_path_contains_dot_segment(raw_path_part) {
        return None;
    }

    let (candidate, is_schemeless) = if starts_with_http_scheme_ci(raw_tail) {
        (Cow::Borrowed(raw_tail), false)
    } else if let Some((scheme, rest)) = strip_collapsed_http_scheme_ci(raw_tail) {
        (Cow::Owned(format!("{scheme}{rest}")), false)
    } else {
        // Require a target path or query so bare/single-segment subscribeonandroid.com pages
        // (e.g. `/about`, `/faq.html`) are never misinterpreted as feed targets.
        let has_query = raw_tail.contains('?');
        if !raw_path_part.contains('/') && !has_query {
            return None;
        }
        if raw_path_part.contains("://") {
            return None;
        }
        (Cow::Owned(format!("https://{raw_tail}")), true)
    };

    let unwrapped = validate_unwrapped_http_url(&candidate)?;
    if is_schemeless && !is_valid_subscribe_on_android_target_host(&unwrapped) {
        return None;
    }
    Some((unwrapped.into(), FeedSubscriptionSchemeKind::Podcast))
}

fn decode_google_podcasts_base64(raw_encoded: &str) -> Option<String> {
    if raw_encoded.is_empty() || raw_encoded.len() > MAX_GOOGLE_PODCASTS_BASE64_LEN {
        return None;
    }

    let bytes = raw_encoded.as_bytes();
    let mut normalized = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let hex = bytes.get(i + 1..i + 3)?;
            if hex.eq_ignore_ascii_case(b"3D") {
                normalized.push(b'=');
            } else if hex.eq_ignore_ascii_case(b"2B") {
                normalized.push(b'+');
            } else if hex.eq_ignore_ascii_case(b"2F") {
                normalized.push(b'/');
            } else {
                return None;
            }
            i += 3;
        } else {
            normalized.push(bytes[i]);
            i += 1;
        }
    }

    let pad_count = normalized.iter().rev().take_while(|&&b| b == b'=').count();
    if pad_count > 2 || (pad_count > 0 && !normalized.len().is_multiple_of(4)) {
        return None;
    }
    let data = &normalized[..normalized.len() - pad_count];
    if data.is_empty() || data.len() % 4 == 1 {
        return None;
    }

    let remainder_bytes = match data.len() % 4 {
        0 => 0,
        2 => 1,
        3 => 2,
        _ => return None,
    };
    let decoded_len = (data.len() / 4) * 3 + remainder_bytes;
    if decoded_len == 0 || decoded_len > MAX_SYNC_URL_LEN {
        return None;
    }

    let mut saw_std = false;
    let mut saw_url_safe = false;
    let mut vals = Vec::with_capacity(data.len());
    for &b in data {
        let v = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'+' => {
                saw_std = true;
                62
            }
            b'/' => {
                saw_std = true;
                63
            }
            b'-' => {
                saw_url_safe = true;
                62
            }
            b'_' => {
                saw_url_safe = true;
                63
            }
            _ => return None,
        };
        vals.push(v);
    }
    if saw_std && saw_url_safe {
        return None;
    }

    let mut out = Vec::with_capacity(decoded_len);
    let (chunks, remainder) = vals.as_chunks::<4>();
    for chunk in chunks {
        out.push((chunk[0] << 2) | (chunk[1] >> 4));
        out.push((chunk[1] << 4) | (chunk[2] >> 2));
        out.push((chunk[2] << 6) | chunk[3]);
    }
    match remainder {
        [] => {}
        [a, b] => {
            if (b & 0x0F) != 0 {
                return None;
            }
            out.push((a << 2) | (b >> 4));
        }
        [a, b, c] => {
            if (c & 0x03) != 0 {
                return None;
            }
            out.push((a << 2) | (b >> 4));
            out.push((b << 4) | (c >> 2));
        }
        _ => return None,
    }

    String::from_utf8(out).ok()
}

fn unwrap_google_podcasts_once(raw: &str) -> Option<(String, FeedSubscriptionSchemeKind)> {
    let outer_str = if starts_with_http_scheme_ci(raw) {
        Cow::Borrowed(raw)
    } else if strip_prefix_ignore_ascii_case(raw, "podcasts.google.com/").is_some() {
        Cow::Owned(format!("https://{raw}"))
    } else {
        return None;
    };

    let raw_tail = extract_verified_wrapper_raw_tail(&outer_str, is_google_podcasts_host)?;
    let raw_path_part = raw_tail.split(['?', '#']).next().unwrap_or(raw_tail);
    if raw_path_part.is_empty()
        || raw_path_part.starts_with(['/', '\\'])
        || raw_path_part.contains("//")
        || raw_path_part.contains('\\')
        || raw_path_contains_dot_segment(raw_path_part)
    {
        return None;
    }

    let after_feed = strip_prefix_ignore_ascii_case(raw_path_part, "feed/")?;
    let raw_encoded = after_feed.strip_suffix('/').unwrap_or(after_feed);
    let decoded = decode_google_podcasts_base64(raw_encoded)?;
    let unwrapped = validate_unwrapped_http_url(&decoded)?;
    if unwrapped.as_str().len() > MAX_SYNC_URL_LEN {
        return None;
    }
    Some((unwrapped.into(), FeedSubscriptionSchemeKind::Podcast))
}

fn unwrap_once(raw: &str) -> Option<(String, FeedSubscriptionSchemeKind)> {
    unwrap_custom_scheme_once(raw)
        .or_else(|| unwrap_subscribe_on_android_once(raw))
        .or_else(|| unwrap_google_podcasts_once(raw))
}

/// Unwraps recognized podcast/feed subscription wrapper URLs into a normalized `http://` or
/// `https://` URL, returning both the unwrapped URL and whether the wrapper specifically denotes
/// a podcast subscription.
///
/// Unwrapping is purely syntactic: callers must still apply SSRF/public-host/credential validation
/// (`parse_public_url`, `validate_public_url`, `is_syncable_public_url`, `is_syncable_item_url`)
/// to the returned URL.
#[must_use]
pub fn unwrap_feed_subscription_url_with_kind(
    raw_url: &str,
) -> Option<(String, FeedSubscriptionSchemeKind)> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty()
        || has_ascii_control_byte(trimmed)
        || trimmed.contains('\\')
        || trimmed.chars().any(char::is_whitespace)
    {
        return None;
    }

    let (mut current, mut kind) = unwrap_once(trimmed)?;
    for _ in 1..MAX_UNWRAP_DEPTH {
        let Some((next, next_kind)) = unwrap_once(&current) else {
            break;
        };
        current = next;
        if next_kind == FeedSubscriptionSchemeKind::Podcast {
            kind = FeedSubscriptionSchemeKind::Podcast;
        }
    }

    // Reject deeper self-nested or un-unwrappable wrapper chains.
    if Url::parse(&current).is_ok_and(|u| is_feed_subscription_wrapper_url(&u)) {
        return None;
    }

    Some((current, kind))
}

/// Unwraps recognized podcast/feed subscription wrapper URLs into a normal `http(s)://` URL.
///
/// Handles `subscribeonandroid.com/<feed>`, `www.subscribeonandroid.com/<feed>`,
/// `podcasts.google.com/feed/<base64>`, `pcast://`, `itpc://`, `feed://`, `podcast://`,
/// `podcasts://`, `rss://`, and `feed:http(s)://...`. Returns `None` for ordinary `http(s)://`
/// URLs and malformed/empty wrapper URLs. Returned URLs are **not** SSRF-validated here and must
/// still pass normal public-URL / credential checks.
#[must_use]
pub fn unwrap_feed_subscription_url(raw_url: &str) -> Option<String> {
    unwrap_feed_subscription_url_with_kind(raw_url).map(|(url, _)| url)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::url_guard::{is_syncable_item_url, is_syncable_public_url, parse_public_url};

    #[test]
    fn unwraps_subscribe_on_android_variants_and_rejects_non_feed_or_malformed() {
        for (raw, expected) in [
            (
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                "https://oxfordacademic.blubrry.net/feed/podcast/",
            ),
            (
                "http://www.subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/?format=xml&lang=en",
                "https://oxfordacademic.blubrry.net/feed/podcast/?format=xml&lang=en",
            ),
            (
                "HTTPS://SUBSCRIBEONANDROID.COM/feeds.example.com/show.xml?token=abc",
                "https://feeds.example.com/show.xml?token=abc",
            ),
            (
                "https://subscribeonandroid.com/https://example.com/feed.xml?a=1",
                "https://example.com/feed.xml?a=1",
            ),
            (
                "http://subscribeonandroid.com/http://example.com/feed.xml",
                "http://example.com/feed.xml",
            ),
            (
                "https://subscribeonandroid.com/https:/example.com/feed.xml",
                "https://example.com/feed.xml",
            ),
            (
                "subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                "https://oxfordacademic.blubrry.net/feed/podcast/",
            ),
            (
                "https://subscribeonandroid.com/example.com?feed=podcast",
                "https://example.com/?feed=podcast",
            ),
            (
                "https://subscribeonandroid.com/example.com:8443/feed.xml?a=1#frag",
                "https://example.com:8443/feed.xml?a=1#frag",
            ),
            (
                "https://subscribeonandroid.com/[2606:4700:4700::1111]/feed.xml",
                "https://[2606:4700:4700::1111]/feed.xml",
            ),
        ] {
            assert_eq!(
                unwrap_feed_subscription_url(raw).as_deref(),
                Some(expected),
                "unexpected unwrap for {raw}"
            );
        }

        for rejected in [
            "https://subscribeonandroid.com",
            "https://subscribeonandroid.com/",
            "http://www.subscribeonandroid.com/",
            "https://subscribeonandroid.com/?foo=bar",
            "https://subscribeonandroid.com/about",
            "https://subscribeonandroid.com/about/",
            "https://subscribeonandroid.com/about?ref=1",
            "https://subscribeonandroid.com/blog/guide",
            "https://subscribeonandroid.com/faq.html",
            "https://subscribeonandroid.com/faq.html?v=1",
            "https://subscribeonandroid.com/index.php?p=1",
            "https://subscribeonandroid.com/sitemap.xml?page=1",
            "https://subscribeonandroid.com/v1.2/guide",
            "https://subscribeonandroid.com/release.2026/notes",
            "https://subscribeonandroid.com/main.c?v=1",
            "https://subscribeonandroid.com/example.com../feed.xml",
            "https://subscribeonandroid.com/https://example.com/../../etc/passwd",
            "https://subscribeonandroid.com/https://example.com/%2e%2e/%2e%2e/etc/passwd",
            "https://subscribeonandroid.com/example.com/%2e%2e/secret",
            "https://subscribeonandroid.com?next=/example.com/feed.xml",
            "https://subscribeonandroid.com#/example.com/feed.xml",
            "https:///subscribeonandroid.com/example.com/feed.xml",
            "https://@subscribeonandroid.com/example.com/feed.xml",
            "https://:@subscribeonandroid.com/example.com/feed.xml",
            "https://subscribeonandroid.com../example.com/feed.xml",
            "https://subscribeonandroid.com:/example.com/feed.xml",
            "https://subscribeonandroid.com//example.com/feed.xml",
            "https://subscribeonandroid.com/file:///etc/passwd",
            "https://subscribeonandroid.com/javascript:alert(1)",
            "https://subscribeonandroid.com/ftp://example.com/feed.xml",
            "https://user:pass@subscribeonandroid.com/example.com/feed.xml",
            "https://subscribeonandroid.com:8443/example.com/feed.xml",
            "https://subscribeonandroid.com/evil.com\\@good.com/feed.xml",
            "https://subscribeonandroid.com\\example.com/feed.xml",
            "https://subscribeonandroid.com/@example.com/feed.xml",
            "https://subscribeonandroid.com/:@example.com/feed.xml",
            "https://subscribeonandroid.com/0x5db8d822/feed.xml",
            "https://subscribeonandroid.com/2130706433/feed.xml",
            "https://subscribeonandroid.com/subscribeonandroid.com/subscribeonandroid.com/example.com/feed.xml",
        ] {
            assert_eq!(
                unwrap_feed_subscription_url(rejected),
                None,
                "expected None for {rejected}"
            );
        }
    }

    #[test]
    fn unwraps_custom_podcast_and_feed_schemes_with_kind() {
        for (raw, expected_url, expected_kind) in [
            (
                "pcast://oxfordacademic.blubrry.net/feed/podcast/",
                "https://oxfordacademic.blubrry.net/feed/podcast/",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "ITPC://feeds.megaphone.fm/vergecast?x=1",
                "https://feeds.megaphone.fm/vergecast?x=1",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "podcast://example.com/pod.xml",
                "https://example.com/pod.xml",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "podcasts://example.com/pod.xml",
                "https://example.com/pod.xml",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "pcast://example.com:8443/feed.xml?a=1#frag",
                "https://example.com:8443/feed.xml?a=1#frag",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "pcast://[2606:4700:4700::1111]/feed.xml",
                "https://[2606:4700:4700::1111]/feed.xml",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "feed://blog.example.com/rss.xml",
                "https://blog.example.com/rss.xml",
                FeedSubscriptionSchemeKind::GenericFeed,
            ),
            (
                "rss://blog.example.com/feed",
                "https://blog.example.com/feed",
                FeedSubscriptionSchemeKind::GenericFeed,
            ),
            (
                "feed:https://blog.example.com/rss.xml?a=1",
                "https://blog.example.com/rss.xml?a=1",
                FeedSubscriptionSchemeKind::GenericFeed,
            ),
            (
                "feed:http://blog.example.com/rss.xml",
                "http://blog.example.com/rss.xml",
                FeedSubscriptionSchemeKind::GenericFeed,
            ),
            (
                "pcast:https://pod.example.com/feed.xml",
                "https://pod.example.com/feed.xml",
                FeedSubscriptionSchemeKind::Podcast,
            ),
            (
                "feed://https://blog.example.com/atom.xml",
                "https://blog.example.com/atom.xml",
                FeedSubscriptionSchemeKind::GenericFeed,
            ),
            (
                "feed:https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                "https://oxfordacademic.blubrry.net/feed/podcast/",
                FeedSubscriptionSchemeKind::Podcast,
            ),
        ] {
            let (url, kind) = unwrap_feed_subscription_url_with_kind(raw)
                .unwrap_or_else(|| panic!("expected unwrap for {raw}"));
            assert_eq!(url, expected_url, "url mismatch for {raw}");
            assert_eq!(kind, expected_kind, "kind mismatch for {raw}");
        }

        for rejected in [
            "https://example.com/feed.xml",
            "pcast://",
            "pcast:///feed.xml",
            "pcast://@example.com/feed.xml",
            "pcast://:@example.com/feed.xml",
            "pcast://0x5db8d822/feed.xml",
            "pcast://0177.0.0.1/feed.xml",
            "feed:example.com/rss.xml",
            "feed:javascript:alert(1)",
            "feed:file:///etc/passwd",
            "pcast://ftp://example.com/feed.xml",
            "feed://evil.com\\@good.com/feed.xml",
            "pcast://example.com/feed\n.xml",
            "pcast://example.com/has space.xml",
        ] {
            assert_eq!(
                unwrap_feed_subscription_url(rejected),
                None,
                "expected None for {rejected}"
            );
        }
    }

    #[test]
    fn unwrapped_ssrf_and_credentialed_targets_remain_blocked_by_security_validators() {
        for (raw, expected) in [
            ("https://subscribeonandroid.com/127.0.0.1/feed.xml", "https://127.0.0.1/feed.xml"),
            (
                "https://subscribeonandroid.com/http://127.0.0.1/feed.xml",
                "http://127.0.0.1/feed.xml",
            ),
            ("https://subscribeonandroid.com/100.64.0.1/feed.xml", "https://100.64.0.1/feed.xml"),
            ("https://subscribeonandroid.com/[::1]/feed.xml", "https://[::1]/feed.xml"),
            ("https://subscribeonandroid.com/localhost/feed.xml", "https://localhost/feed.xml"),
            ("pcast://localhost/feed.xml", "https://localhost/feed.xml"),
            ("pcast://nas.tail123.ts.net/feed.xml", "https://nas.tail123.ts.net/feed.xml"),
        ] {
            let unwrapped = unwrap_feed_subscription_url(raw)
                .unwrap_or_else(|| panic!("expected unwrap for {raw}"));
            assert_eq!(unwrapped, expected, "unwrap mismatch for {raw}");
            assert!(parse_public_url(&unwrapped).is_err(), "SSRF must block {unwrapped}");
            assert!(!is_syncable_public_url(&unwrapped), "syncable public must block {unwrapped}");
        }

        for creds_raw in [
            "https://subscribeonandroid.com/user:pass@example.com/feed.xml",
            "pcast://user:pass@example.com/feed.xml",
            "https://podcasts.google.com/feed/aHR0cHM6Ly91c2VyOnBhc3NAZXhhbXBsZS5jb20vZmVlZC54bWw=",
        ] {
            let unwrapped = unwrap_feed_subscription_url(creds_raw).unwrap();
            assert!(parse_public_url(&unwrapped).is_err());
            assert!(!is_syncable_public_url(&unwrapped));
            assert!(!is_syncable_item_url(&unwrapped));
        }
    }

    fn encode_b64(input: &[u8], url_safe: bool, padded: bool) -> String {
        let table: &[u8; 64] = if url_safe {
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        } else {
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        };
        let mut out = String::new();
        let (chunks, remainder) = input.as_chunks::<3>();
        for chunk in chunks {
            let n = (u32::from(chunk[0]) << 16) | (u32::from(chunk[1]) << 8) | u32::from(chunk[2]);
            out.push(table[((n >> 18) & 0x3F) as usize] as char);
            out.push(table[((n >> 12) & 0x3F) as usize] as char);
            out.push(table[((n >> 6) & 0x3F) as usize] as char);
            out.push(table[(n & 0x3F) as usize] as char);
        }
        match remainder {
            [] => {}
            [a] => {
                let n = u32::from(*a) << 16;
                out.push(table[((n >> 18) & 0x3F) as usize] as char);
                out.push(table[((n >> 12) & 0x3F) as usize] as char);
                if padded {
                    out.push_str("==");
                }
            }
            [a, b] => {
                let n = (u32::from(*a) << 16) | (u32::from(*b) << 8);
                out.push(table[((n >> 18) & 0x3F) as usize] as char);
                out.push(table[((n >> 12) & 0x3F) as usize] as char);
                out.push(table[((n >> 6) & 0x3F) as usize] as char);
                if padded {
                    out.push('=');
                }
            }
            _ => unreachable!(),
        }
        out
    }

    const VSI_B64: &str = "aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8";
    const VSI_URL: &str =
        "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/";

    #[test]
    fn unwraps_google_podcasts_base64_variants_and_blocks_ssrf_downstream() {
        // Standard and URL-safe base64 with `/` (`_`) and `+` (`-`) characters.
        let query_feed = "https://example.com/rss?a=1";
        let query_std = encode_b64(query_feed.as_bytes(), false, true);
        let query_urlsafe = encode_b64(query_feed.as_bytes(), true, false);
        assert!(query_std.contains('/'));
        assert!(query_urlsafe.contains('_'));
        let query_pct = query_std.replace('/', "%2F").replace('=', "%3D");

        let plus_feed = "https://example.com/feed?x=~~~";
        let plus_std = encode_b64(plus_feed.as_bytes(), false, false);
        let plus_urlsafe = encode_b64(plus_feed.as_bytes(), true, false);
        assert!(plus_std.contains('+'));
        assert!(plus_urlsafe.contains('-'));
        let plus_pct = plus_std.replace('+', "%2B");

        let two_pad_feed = "https://a.co/";
        let two_pad_raw = encode_b64(two_pad_feed.as_bytes(), false, true);
        let two_pad_unpadded = encode_b64(two_pad_feed.as_bytes(), false, false);
        let two_pad_pct = two_pad_raw.replace('=', "%3d");
        assert!(two_pad_raw.ends_with("=="));

        let nested_soa = format!(
            "https://podcasts.google.com/feed/{}",
            encode_b64(
                b"https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                true,
                false
            )
        );
        let double_wrapped_gpod = format!(
            "https://podcasts.google.com/feed/{}",
            encode_b64(
                format!("https://podcasts.google.com/feed/{VSI_B64}").as_bytes(),
                true,
                false
            )
        );

        let valid_cases = [
            (format!("https://podcasts.google.com/feed/{VSI_B64}"), VSI_URL),
            (format!("https://podcasts.google.com./feed/{VSI_B64}"), VSI_URL),
            (format!("http://podcasts.google.com/feed/{VSI_B64}"), VSI_URL),
            (format!("https://podcasts.google.com/feed/{VSI_B64}/"), VSI_URL),
            (format!("https://podcasts.google.com/feed/{VSI_B64}="), VSI_URL),
            (format!("https://podcasts.google.com/feed/{VSI_B64}%3D"), VSI_URL),
            (format!("https://podcasts.google.com/feed/{VSI_B64}%3d/"), VSI_URL),
            (format!("https://podcasts.google.com/feed/{VSI_B64}?sa=X&ved=0CAMQ4aUD"), VSI_URL),
            (
                format!("https://podcasts.google.com/feed/{VSI_B64}/?sa=X&ved=0CAMQ4aUD#top"),
                VSI_URL,
            ),
            (format!("podcasts.google.com/feed/{VSI_B64}"), VSI_URL),
            (format!("feed:https://podcasts.google.com/feed/{VSI_B64}"), VSI_URL),
            (format!("https://podcasts.google.com/feed/{query_std}"), query_feed),
            (format!("https://podcasts.google.com/feed/{query_urlsafe}"), query_feed),
            (format!("https://podcasts.google.com/feed/{query_pct}"), query_feed),
            (format!("https://podcasts.google.com/feed/{plus_std}"), plus_feed),
            (format!("https://podcasts.google.com/feed/{plus_urlsafe}"), plus_feed),
            (format!("https://podcasts.google.com/feed/{plus_pct}"), plus_feed),
            (format!("https://podcasts.google.com/feed/{two_pad_raw}"), two_pad_feed),
            (format!("https://podcasts.google.com/feed/{two_pad_unpadded}"), two_pad_feed),
            (format!("https://podcasts.google.com/feed/{two_pad_pct}"), two_pad_feed),
            (nested_soa, "https://oxfordacademic.blubrry.net/feed/podcast/"),
            (double_wrapped_gpod, VSI_URL),
        ];
        for (raw, expected) in valid_cases {
            let (url, kind) = unwrap_feed_subscription_url_with_kind(&raw)
                .unwrap_or_else(|| panic!("expected unwrap for {raw}"));
            assert_eq!(url, expected, "url mismatch for {raw}");
            assert_eq!(kind, FeedSubscriptionSchemeKind::Podcast, "kind mismatch for {raw}");
        }

        // SSRF targets unwrap cleanly so downstream public-URL checks explicitly block them.
        for (inner, expected) in [
            ("http://127.0.0.1/feed.xml", "http://127.0.0.1/feed.xml"),
            ("https://100.64.0.1/feed.xml", "https://100.64.0.1/feed.xml"),
            ("https://[::1]/feed.xml", "https://[::1]/feed.xml"),
            ("https://localhost/feed.xml", "https://localhost/feed.xml"),
            ("https://nas.tail123.ts.net/feed.xml", "https://nas.tail123.ts.net/feed.xml"),
        ] {
            let raw = format!(
                "https://podcasts.google.com/feed/{}",
                encode_b64(inner.as_bytes(), true, false)
            );
            let unwrapped = unwrap_feed_subscription_url(&raw)
                .unwrap_or_else(|| panic!("expected unwrap for {raw}"));
            assert_eq!(unwrapped, expected);
            assert!(parse_public_url(&unwrapped).is_err());
            assert!(!is_syncable_public_url(&unwrapped));
        }
    }

    #[test]
    fn rejects_malformed_google_podcasts_urls() {
        let two_pad_unpadded = encode_b64(b"https://a.co/", false, false);
        let oversized_url = format!("https://example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        let oversized_b64 = encode_b64(oversized_url.as_bytes(), true, false);
        let huge_encoded = "A".repeat(MAX_GOOGLE_PODCASTS_BASE64_LEN + 4);
        let mixed_both_std = encode_b64(b"https://example.com/rss?a=~~~", false, false);
        assert!(mixed_both_std.contains('/') && mixed_both_std.contains('+'));
        let mixed_alphabet = mixed_both_std.replacen('/', "_", 1);
        let gpod_b64 = |raw: &[u8]| {
            format!("https://podcasts.google.com/feed/{}", encode_b64(raw, true, false))
        };
        let nested_invalid = gpod_b64(b"https://podcasts.google.com/feed/invalid");
        let triple_nested = {
            let inner1 = format!("https://podcasts.google.com/feed/{VSI_B64}");
            let inner2 = gpod_b64(inner1.as_bytes());
            gpod_b64(inner2.as_bytes())
        };

        let rejected_cases = [
            "https://podcasts.google.com".to_owned(),
            "https://podcasts.google.com/".to_owned(),
            "https://podcasts.google.com/feed".to_owned(),
            "https://podcasts.google.com/feed/".to_owned(),
            "https://podcasts.google.com/feed/?sa=X".to_owned(),
            "https://podcasts.google.com/feed/!!!".to_owned(),
            "https://podcasts.google.com/feed/not-base64!".to_owned(),
            format!("https://www.podcasts.google.com/feed/{VSI_B64}"),
            format!("https://podcasts.google.com../feed/{VSI_B64}"),
            format!("https://@podcasts.google.com/feed/{VSI_B64}"),
            format!("https://:@podcasts.google.com/feed/{VSI_B64}"),
            format!("https://podcasts.google.com:/feed/{VSI_B64}"),
            format!("https:///podcasts.google.com/feed/{VSI_B64}"),
            format!("https://podcasts.google.com?next=/feed/{VSI_B64}"),
            format!("https://podcasts.google.com#/feed/{VSI_B64}"),
            format!("https://user:pass@podcasts.google.com/feed/{VSI_B64}"),
            format!("https://podcasts.google.com:8443/feed/{VSI_B64}"),
            format!("https://podcasts.google.com//feed/{VSI_B64}"),
            format!("https://podcasts.google.com/feed//{VSI_B64}"),
            format!("https://podcasts.google.com/feed/{VSI_B64}//"),
            format!("https://podcasts.google.com/feed/../feed/{VSI_B64}"),
            format!("https://podcasts.google.com/feed/%2e%2e/{VSI_B64}"),
            format!("https://podcasts.google.com\\feed/{VSI_B64}"),
            format!("https://podcasts.google.com/feed/{VSI_B64}/episode/MTIz"),
            format!("https://podcasts.google.com/feed/{VSI_B64}=="),
            format!("https://podcasts.google.com/feed/{VSI_B64}==="),
            format!("https://podcasts.google.com/feed/{VSI_B64}%ZZ"),
            format!("https://podcasts.google.com/feed/{VSI_B64}%3"),
            format!("https://podcasts.google.com/feed/{VSI_B64}%20"),
            format!("https://podcasts.google.com/feed/{VSI_B64}%253D"),
            "https://podcasts.google.com/feed/aHR0=cHM6Ly9hLmNvLw==".to_owned(),
            format!("https://podcasts.google.com/feed/{two_pad_unpadded}="),
            format!("https://podcasts.google.com/feed/{}", encode_b64(b"hello", true, true)),
            gpod_b64(b"https://example.com/\xff\xfe"),
            gpod_b64(b"javascript:alert(1)"),
            gpod_b64(b"file:///etc/passwd"),
            gpod_b64(b"ftp://example.com/feed.xml"),
            gpod_b64(b"https://example.com/a\nb"),
            gpod_b64(b"https://evil.com\\@good.com/feed"),
            gpod_b64(b"https://@example.com/feed.xml"),
            gpod_b64(b"https://0x7f000001/feed.xml"),
            "https://podcasts.google.com/feed/aHR0cHM6Ly9hLmNvLx".to_owned(),
            // 3-char remainder with non-zero trailing bits (`https://a.co/x` -> `...L3g`, `h` sets low bit)
            "https://podcasts.google.com/feed/aHR0cHM6Ly9hLmNvL3h".to_owned(),
            format!("https://podcasts.google.com/feed/{mixed_alphabet}"),
            format!("https://podcasts.google.com/feed/{oversized_b64}"),
            format!("https://podcasts.google.com/feed/{huge_encoded}"),
            nested_invalid,
            triple_nested,
        ];
        for rejected in rejected_cases {
            assert_eq!(
                unwrap_feed_subscription_url(&rejected),
                None,
                "expected None for {rejected}"
            );
        }
    }

    #[test]
    fn detects_feed_subscription_wrapper_urls() {
        for wrapper in [
            "https://subscribeonandroid.com/",
            "http://www.subscribeonandroid.com/about",
            "https://podcasts.google.com/feed",
            "https://podcasts.google.com/feed/",
            "https://podcasts.google.com/feed/!!!",
            "https://podcasts.google.com//feed/not-base64",
            &format!("https://podcasts.google.com/feed/{VSI_B64}"),
        ] {
            assert!(
                is_feed_subscription_wrapper_url(&Url::parse(wrapper).unwrap()),
                "expected wrapper=true for {wrapper}"
            );
        }
        for non_wrapper in [
            "https://example.com/feed.xml",
            VSI_URL,
            "https://www.podcasts.google.com/feed/abc",
            "https://podcasts.google.com/",
            "https://podcasts.google.com/about",
            "ftp://podcasts.google.com/feed/abc",
        ] {
            assert!(
                !is_feed_subscription_wrapper_url(&Url::parse(non_wrapper).unwrap()),
                "expected wrapper=false for {non_wrapper}"
            );
        }
    }
}
