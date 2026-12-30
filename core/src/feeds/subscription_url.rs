use std::borrow::Cow;

use url::{Host, Url};

use crate::{
    classify::NON_FEED_WEB_EXTENSIONS,
    document_meta::strip_prefix_ignore_ascii_case,
    media_urls::{is_direct_audio_path, is_direct_video_path},
    url_guard::{
        has_ascii_control_byte, is_strict_decimal_ipv4, starts_with_http_scheme_ci,
        strip_http_scheme_ci,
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

#[must_use]
pub fn is_subscribe_on_android_host(host: Option<&str>) -> bool {
    let Some(raw) = host else {
        return false;
    };
    let trimmed = raw.trim();
    let normalized = trimmed.strip_suffix('.').unwrap_or(trimmed).to_ascii_lowercase();
    normalized == "subscribeonandroid.com" || normalized == "www.subscribeonandroid.com"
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

    // Validate the raw outer authority before WHATWG normalization so parser differentials
    // (`///`, `?next=/`, `#/`, `@`, `:@`, `:`, `..`) are rejected deterministically.
    let after_outer_scheme = strip_http_scheme_ci(&outer_str)?;
    if after_outer_scheme.is_empty() || after_outer_scheme.starts_with(['/', '\\']) {
        return None;
    }
    let authority_end = after_outer_scheme.find(['/', '?', '#'])?;
    if after_outer_scheme.as_bytes()[authority_end] != b'/' {
        return None;
    }
    let outer_authority = &after_outer_scheme[..authority_end];
    if outer_authority.contains(['@', ':']) || !is_subscribe_on_android_host(Some(outer_authority))
    {
        return None;
    }

    let outer = Url::parse(&outer_str).ok()?;
    if !matches!(outer.scheme(), "http" | "https")
        || !is_subscribe_on_android_host(outer.host_str())
        || !outer.username().is_empty()
        || outer.password().is_some()
        || outer.port().is_some()
    {
        return None;
    }

    // Slice the raw tail directly after the outer authority so WHATWG dot-segment collapsing on
    // `subscribeonandroid.com` can never fabricate a fake host segment.
    let raw_tail = &after_outer_scheme[authority_end + 1..];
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

fn unwrap_once(raw: &str) -> Option<(String, FeedSubscriptionSchemeKind)> {
    unwrap_custom_scheme_once(raw).or_else(|| unwrap_subscribe_on_android_once(raw))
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

    // Reject deeper self-nested `subscribeonandroid.com/...` chains.
    if Url::parse(&current).is_ok_and(|u| is_subscribe_on_android_host(u.host_str())) {
        return None;
    }

    Some((current, kind))
}

/// Unwraps recognized podcast/feed subscription wrapper URLs into a normal `http(s)://` URL.
///
/// Handles `subscribeonandroid.com/<feed>`, `www.subscribeonandroid.com/<feed>`, `pcast://`,
/// `itpc://`, `feed://`, `podcast://`, `podcasts://`, `rss://`, and `feed:http(s)://...`.
/// Returns `None` for ordinary `http(s)://` URLs and malformed/empty wrapper URLs. Returned URLs
/// are **not** SSRF-validated here and must still pass normal public-URL / credential checks.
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
        ] {
            let unwrapped = unwrap_feed_subscription_url(creds_raw).unwrap();
            assert!(parse_public_url(&unwrapped).is_err());
            assert!(!is_syncable_public_url(&unwrapped));
            assert!(!is_syncable_item_url(&unwrapped));
        }
    }
}
