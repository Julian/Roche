use std::{
    borrow::Cow,
    net::{IpAddr, Ipv4Addr, Ipv6Addr},
};

use anyhow::Result;
use thiserror::Error;
use url::{Host, Url};

/// Typed error returned when outbound URL validation blocks an SSRF or disallowed URL target.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
#[error("{0}")]
pub struct SsrfBlockedError(pub String);

const TAILSCALE_ULA_PREFIX: [u8; 6] = [0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0];

/// Maximum allowed byte length for any URL exchanged over peer sync.
pub const MAX_SYNC_URL_LEN: usize = 2048;

/// Local-only Android PDF URI scheme that must never cross peer sync boundaries.
pub const LOCAL_PDF_SCHEME: &str = "localpdf://";

/// Returns `true` when `raw` starts with the local-only `localpdf://` URI scheme
/// (ASCII case-insensitive, leading/trailing whitespace ignored, zero allocation).
#[must_use]
pub fn is_local_pdf_url(raw: &str) -> bool {
    let trimmed = raw.trim();
    trimmed.len() >= LOCAL_PDF_SCHEME.len()
        && trimmed.as_bytes()[..LOCAL_PDF_SCHEME.len()]
            .eq_ignore_ascii_case(LOCAL_PDF_SCHEME.as_bytes())
}

fn has_ascii_control_byte(s: &str) -> bool {
    s.bytes().any(|b| b <= 0x1F || b == 0x7F)
}

fn is_strict_decimal_ipv4(raw_host: &str) -> bool {
    let single_dot_trimmed = raw_host.strip_suffix('.').unwrap_or(raw_host);
    single_dot_trimmed.parse::<Ipv4Addr>().is_ok()
}

/// Validates strict raw HTTP(S) URL syntax before WHATWG parsing and returns the raw host slice.
///
/// Rejects ASCII control characters (`\t`, `\r`, `\n`, etc.), missing or malformed `://`,
/// leading `/` or `\` in the authority, and any `@` or `\` inside the raw authority.
fn extract_strict_http_raw_host(trimmed: &str) -> std::result::Result<&str, SsrfBlockedError> {
    if has_ascii_control_byte(trimmed) {
        return Err(SsrfBlockedError("URL must not contain control characters".to_owned()));
    }
    let after_scheme = if trimmed.get(..8).is_some_and(|p| p.eq_ignore_ascii_case("https://")) {
        &trimmed[8..]
    } else if trimmed.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("http://")) {
        &trimmed[7..]
    } else {
        return Err(SsrfBlockedError("URL scheme must be http or https".to_owned()));
    };
    if after_scheme.is_empty() || after_scheme.starts_with(['/', '\\']) {
        return Err(SsrfBlockedError("URL must include a valid host".to_owned()));
    }
    let authority_end = after_scheme.find(['/', '?', '#']).unwrap_or(after_scheme.len());
    let authority = &after_scheme[..authority_end];
    if authority.is_empty() {
        return Err(SsrfBlockedError("URL must include a valid host".to_owned()));
    }
    if authority.contains('@') {
        return Err(SsrfBlockedError("URL must not contain embedded credentials".to_owned()));
    }
    if authority.contains('\\') {
        return Err(SsrfBlockedError("URL authority must not contain backslashes".to_owned()));
    }
    let raw_host = if authority.starts_with('[') {
        let Some(close_idx) = authority.find(']') else {
            return Err(SsrfBlockedError("URL has malformed IPv6 host".to_owned()));
        };
        &authority[..=close_idx]
    } else {
        authority.split(':').next().unwrap_or(authority)
    };
    if raw_host.is_empty() {
        return Err(SsrfBlockedError("URL must include a valid host".to_owned()));
    }
    Ok(raw_host)
}

/// Returns `true` when `port` is one of the allowed outbound HTTP(S) ports (`80`, `443`, `8080`, `8443`).
#[must_use]
pub const fn is_allowed_public_port(port: u16) -> bool {
    matches!(port, 80 | 443 | 8080 | 8443)
}

/// Parses and validates an external HTTP(S) [`Url`], rejecting SSRF targets and parser differentials.
pub fn parse_public_url(raw_url: &str) -> Result<Url> {
    let trimmed = raw_url.trim();
    let raw_host = extract_strict_http_raw_host(trimmed)?;
    let parsed = Url::parse(trimmed)?;
    if matches!(parsed.host(), Some(Host::Ipv4(_))) && !is_strict_decimal_ipv4(raw_host) {
        return Err(SsrfBlockedError(
            "Non-canonical IPv4 address literals are not allowed".to_owned(),
        )
        .into());
    }
    validate_public_url(&parsed)?;
    Ok(parsed)
}

/// Validates that a [`Url`] uses HTTP(S) on an allowed port and points to a public/global host.
pub fn validate_public_url(parsed: &Url) -> std::result::Result<(), SsrfBlockedError> {
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(SsrfBlockedError("URL scheme must be http or https".to_owned()));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(SsrfBlockedError("URL must not contain embedded credentials".to_owned()));
    }
    if let Some(port) = parsed.port()
        && !is_allowed_public_port(port)
    {
        return Err(SsrfBlockedError(format!("Disallowed URL port: {port}")));
    }

    let Some(host) = parsed.host() else {
        return Err(SsrfBlockedError("URL must include a valid host".to_owned()));
    };

    validate_public_host(&host)
}

fn validate_public_host(host: &Host<&str>) -> std::result::Result<(), SsrfBlockedError> {
    match *host {
        Host::Domain(domain) => {
            let normalized = domain.strip_suffix('.').unwrap_or(domain).to_ascii_lowercase();
            if normalized.is_empty()
                || !normalized.contains('.')
                || normalized.split('.').any(str::is_empty)
                || !normalized
                    .rsplit('.')
                    .next()
                    .is_some_and(|tld| tld.as_bytes().first().is_some_and(u8::is_ascii_alphabetic))
            {
                return Err(SsrfBlockedError(
                    "Single-label or invalid domain names are not allowed".to_owned(),
                ));
            }
            if is_local_or_tailnet_domain(&normalized) {
                return Err(SsrfBlockedError(
                    "Local or Tailnet domain names are not allowed".to_owned(),
                ));
            }
        }
        Host::Ipv4(ipv4) => {
            if !is_global_ip(IpAddr::V4(ipv4)) {
                return Err(SsrfBlockedError(
                    "Private, loopback, or reserved IPv4 addresses are not allowed".to_owned(),
                ));
            }
        }
        Host::Ipv6(ipv6) => {
            if !is_global_ip(IpAddr::V6(ipv6)) {
                return Err(SsrfBlockedError(
                    "Private, loopback, or reserved IPv6 addresses are not allowed".to_owned(),
                ));
            }
        }
    }

    Ok(())
}

/// Returns `true` when `raw_url` is eligible for item sync across peers.
///
/// Requires a valid HTTP(S) URL within [`MAX_SYNC_URL_LEN`] bytes with a non-empty host and no
/// embedded credentials (without requiring a public-internet host).
#[must_use]
pub fn is_syncable_item_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if trimmed.len() > MAX_SYNC_URL_LEN || extract_strict_http_raw_host(trimmed).is_err() {
        return false;
    }
    let Ok(parsed) = Url::parse(trimmed) else {
        return false;
    };
    parsed.as_str().len() <= MAX_SYNC_URL_LEN
        && matches!(parsed.scheme(), "http" | "https")
        && parsed.host_str().is_some_and(|h| !h.is_empty())
        && parsed.username().is_empty()
        && parsed.password().is_none()
}

/// Returns `true` when `raw_url` is a valid public/global HTTP(S) URL within [`MAX_SYNC_URL_LEN`]
/// bytes (eligible for synced feeds, boards, thumbnails, and enclosures).
#[must_use]
pub fn is_syncable_public_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    trimmed.len() <= MAX_SYNC_URL_LEN
        && parse_public_url(trimmed).is_ok_and(|u| u.as_str().len() <= MAX_SYNC_URL_LEN)
}

fn looks_like_board_url_source_key(raw: &str) -> bool {
    let trimmed = raw.trim();
    let bytes = trimmed.as_bytes();
    trimmed.contains("://")
        || bytes.get(..5).is_some_and(|prefix| prefix.eq_ignore_ascii_case(b"http:"))
        || bytes.get(..6).is_some_and(|prefix| prefix.eq_ignore_ascii_case(b"https:"))
}

/// Returns `true` when a tombstone `(entity_type, natural_key)` is eligible to cross peer sync.
///
/// Rejects empty keys, `localpdf://` URIs, non-public feed/board URLs, oversized URLs, embedded
/// credentials, and malformed parser-differential URLs while preserving legacy bare UUID keys.
#[must_use]
pub fn is_syncable_tombstone(entity_type: &str, natural_key: &str) -> bool {
    let key = natural_key.trim();
    if key.is_empty() {
        return false;
    }
    match entity_type.trim().to_ascii_lowercase().as_str() {
        "" => false,
        "feed" => {
            if key.contains(':') || key.contains('/') {
                is_syncable_public_url(key)
            } else {
                !is_local_pdf_url(key)
            }
        }
        "item" => match key.split_once('\0') {
            Some(("manual", item_url)) => {
                !item_url.contains('\0') && is_syncable_item_url(item_url)
            }
            Some((feed_url, item_url)) => {
                !item_url.contains('\0')
                    && is_syncable_public_url(feed_url)
                    && is_syncable_item_url(item_url)
            }
            None if is_local_pdf_url(key) => false,
            None if key.contains(':') || key.contains('/') => is_syncable_item_url(key),
            None => true,
        },
        "board" => match key.split_once('\0') {
            Some((adapter, source_key)) => {
                if adapter.trim().is_empty()
                    || is_local_pdf_url(adapter)
                    || source_key.trim().is_empty()
                    || source_key.contains('\0')
                    || is_local_pdf_url(source_key)
                {
                    false
                } else if looks_like_board_url_source_key(source_key) {
                    is_syncable_public_url(source_key)
                } else {
                    true
                }
            }
            None if key.contains(':') || key.contains('/') => is_syncable_public_url(key),
            None => !is_local_pdf_url(key),
        },
        "collection_entry" => key.split_once('\0').is_some_and(|(col, entry)| {
            !col.trim().is_empty()
                && !entry.trim().is_empty()
                && !entry.contains('\0')
                && !is_local_pdf_url(col)
                && !is_local_pdf_url(entry)
        }),
        _ => !is_local_pdf_url(key),
    }
}

/// Returns `true` when `raw_host` resolves to a public host under SSRF rules.
///
/// Accepts domains, strict 4-octet decimal IPv4 literals, and bracketed IPv6 literals while
/// rejecting zone IDs, embedded delimiters, control characters, octal/hex/shorthand IPv4 literals,
/// private/local/tailnet hosts, and non-global IP literals.
#[must_use]
pub fn is_public_host(raw_host: &str) -> bool {
    let trimmed = raw_host.trim();
    if trimmed.is_empty()
        || has_ascii_control_byte(trimmed)
        || trimmed.contains(['%', '\\', '@', '/', '?', '#'])
        || trimmed.chars().any(char::is_whitespace)
    {
        return false;
    }
    Host::parse(trimmed).is_ok_and(|host| {
        if matches!(host, Host::Ipv4(_)) && !is_strict_decimal_ipv4(trimmed) {
            return false;
        }
        let borrowed = match &host {
            Host::Domain(d) => Host::Domain(d.as_str()),
            Host::Ipv4(v4) => Host::Ipv4(*v4),
            Host::Ipv6(v6) => Host::Ipv6(*v6),
        };
        validate_public_host(&borrowed).is_ok()
    })
}

/// Returns `true` when `raw_host` refers to a loopback address (`localhost`, `127.0.0.0/8`, `::1`,
/// or `10.0.2.2` when `allow_emulator_loopback` is enabled).
#[must_use]
pub fn is_loopback_host(raw_host: &str, allow_emulator_loopback: bool) -> bool {
    let lower = raw_host.trim().to_ascii_lowercase();
    let normalized = lower.trim_end_matches('.');
    normalized == "localhost"
        || (allow_emulator_loopback && normalized == "10.0.2.2")
        || normalized == "[::1]"
        || normalized == "::1"
        || normalized.parse::<Ipv4Addr>().is_ok_and(|ip| ip.octets()[0] == 127)
}

/// Returns `true` when `raw_host` is a strict decimal IPv4 literal in the Tailscale CGNAT range
/// (`100.64.0.0/10`).
#[must_use]
pub fn is_tailscale_cgnat_ipv4(raw_host: &str) -> bool {
    let trimmed = raw_host.trim().trim_end_matches('.');
    trimmed.parse::<Ipv4Addr>().is_ok_and(|ip| {
        let [a, b, ..] = ip.octets();
        a == 100 && (64..=127).contains(&b)
    })
}

/// Returns `true` when 16-byte IPv6 octets fall inside Tailscale's ULA prefix (`fd7a:115c:a1e0::/48`).
#[must_use]
pub fn is_tailscale_ula_bytes(bytes: &[u8]) -> bool {
    bytes.len() == 16 && bytes[..6] == TAILSCALE_ULA_PREFIX
}

/// Returns `true` when raw 4-byte IPv4 or 16-byte IPv6 octets belong to Tailscale's CGNAT or ULA
/// address space.
#[must_use]
pub fn is_tailscale_ip_bytes(bytes: &[u8]) -> bool {
    match bytes.len() {
        4 => bytes[0] == 100 && (64..=127).contains(&bytes[1]),
        16 => is_tailscale_ula_bytes(bytes),
        _ => false,
    }
}

/// Returns `true` when `raw_host` is a `*.ts.net` `MagicDNS` hostname, a bracketed Tailscale ULA
/// IPv6 literal, or a Tailscale CGNAT IPv4 literal.
#[must_use]
pub fn is_tailscale_host_or_ip(raw_host: &str) -> bool {
    let lower = raw_host.trim().to_ascii_lowercase();
    let normalized = lower.trim_end_matches('.');
    if normalized.ends_with(".ts.net") && normalized.len() > ".ts.net".len() {
        return true;
    }
    if let Some(inner) = normalized.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
        return inner.parse::<Ipv6Addr>().is_ok_and(|ip| is_tailscale_ula_bytes(&ip.octets()));
    }
    is_tailscale_cgnat_ipv4(normalized)
}

/// Returns `true` when `raw_host` is the bare `roche` `MagicDNS` label or a Tailscale host/IP.
#[must_use]
pub fn is_tailnet_only_host(raw_host: &str) -> bool {
    let lower = raw_host.trim().to_ascii_lowercase();
    let normalized = lower.trim_end_matches('.');
    normalized == "roche" || is_tailscale_host_or_ip(normalized)
}

/// Ensures a link string is an external `http://` or `https://` URL pointing to a public/global host
/// with no embedded credentials (suitable for rendering in browser `href` / `src` attributes).
#[must_use]
pub fn sanitize_public_http_href(raw: &str) -> Option<&str> {
    let trimmed = raw.trim();
    let raw_host = extract_strict_http_raw_host(trimmed).ok()?;
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https")
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return None;
    }
    let host = parsed.host()?;
    if matches!(host, Host::Ipv4(_)) && !is_strict_decimal_ipv4(raw_host) {
        return None;
    }
    validate_public_host(&host).ok()?;
    Some(trimmed)
}

/// Returns `true` if a lowercased, trailing-dot-stripped domain name belongs to a
/// local, private, or Tailnet namespace.
#[must_use]
fn is_local_or_tailnet_domain(normalized_domain: &str) -> bool {
    normalized_domain == "home.arpa"
        || normalized_domain.ends_with(".home.arpa")
        || normalized_domain.ends_with(".ts.net")
        || normalized_domain
            .rsplit('.')
            .next()
            .is_some_and(|tld| matches!(tld, "localhost" | "local" | "internal" | "home" | "lan"))
}

const fn is_global_ipv4(v4: Ipv4Addr) -> bool {
    let [a, b, c, _] = v4.octets();
    // Block every non-global IANA IPv4 Special-Purpose range (RFC 6890 / RFC 7526):
    // - 0.0.0.0/8         "This network" (RFC 1122)
    // - 10.0.0.0/8        Private-Use (RFC 1918)
    // - 100.64.0.0/10     Shared Address Space / CGNAT (RFC 6598)
    // - 127.0.0.0/8       Loopback (RFC 1122)
    // - 169.254.0.0/16    Link-Local (RFC 3927)
    // - 172.16.0.0/12     Private-Use (RFC 1918)
    // - 192.0.0.0/24      IETF Protocol Assignments (RFC 6890, blocked in full)
    // - 192.0.2.0/24      Documentation TEST-NET-1 (RFC 5737)
    // - 192.88.99.0/24    Deprecated 6to4 Relay Anycast (RFC 7526)
    // - 192.168.0.0/16    Private-Use (RFC 1918)
    // - 198.18.0.0/15     Benchmarking (RFC 2544)
    // - 198.51.100.0/24   Documentation TEST-NET-2 (RFC 5737)
    // - 203.0.113.0/24    Documentation TEST-NET-3 (RFC 5737)
    // - 224.0.0.0/4       Multicast (RFC 5771)
    // - 240.0.0.0/4       Reserved for Future Use (RFC 1112; includes 255.255.255.255/32 broadcast)
    !matches!(
        (a, b, c),
        (0 | 10 | 127 | 224..=255, _, _)
            | (100, 64..=127, _)
            | (169, 254, _)
            | (172, 16..=31, _)
            | (192, 0, 0 | 2)
            | (192, 88, 99)
            | (192, 168, _)
            | (198, 18..=19, _)
            | (198, 51, 100)
            | (203, 0, 113)
    )
}

const fn is_global_ipv6(v6: Ipv6Addr) -> bool {
    if v6.is_multicast() {
        return false;
    }
    if let Some(v4) = v6.to_ipv4_mapped() {
        return is_global_ipv4(v4);
    }
    let s = v6.segments();
    // Block every non-global IANA IPv6 Special-Purpose / deprecated range:
    // - ::/96             Deprecated IPv4-compatible (also covers ::/128 unspecified & ::1/128 loopback)
    // - ::ffff:0:0:0/96   SIIT IPv4-translated (RFC 2765)
    // - 64:ff9b::/32      NAT64 Well-Known (64:ff9b::/96, RFC 6052) & Local-Use (64:ff9b:1::/48, RFC 8215)
    // - 100::/64          Discard-Only (RFC 6666)
    // - 2001::/23         IETF Protocol Assignments (RFC 2928; includes Teredo 2001:0::/32,
    //                     Benchmarking 2001:2::/48, ORCHIDv1 2001:10::/28, ORCHIDv2 2001:20::/28)
    // - 2001:db8::/32     Documentation (RFC 3849)
    // - 2002::/16         6to4 (RFC 3056; can embed private/loopback IPv4 addresses)
    // - 3fff::/20         Documentation (RFC 9637)
    // - 5f00::/16         SRv6 SIDs (RFC 9602)
    // - fc00::/7          Unique Local Address / ULA (RFC 4193)
    // - fe80::/10         Link-Local Unicast (RFC 4291)
    // - fec0::/10         Deprecated Site-Local (RFC 3879)
    !(matches!(s, [0, 0, 0, 0, 0 | 0xffff, 0, _, _])
        || (s[0] == 0x0064 && s[1] == 0xff9b)
        || (s[0] == 0x0100 && s[1] == 0 && s[2] == 0 && s[3] == 0)
        || (s[0] == 0x2001 && (s[1] < 0x0200 || s[1] == 0x0db8))
        || s[0] == 0x2002
        || (s[0] == 0x3fff && (s[1] & 0xf000) == 0x0000)
        || s[0] == 0x5f00
        || (s[0] & 0xfe00) == 0xfc00
        || (s[0] & 0xffc0) == 0xfe80
        || (s[0] & 0xffc0) == 0xfec0)
}

/// Returns `true` if `ip` is globally routable (blocking loopback, private, link-local,
/// CGNAT, ULA, NAT64, Teredo, 6to4, ORCHIDv1/v2, `SRv6`, documentation, and IPv4-mapped/compatible
/// private targets).
#[must_use]
pub const fn is_global_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_global_ipv4(v4),
        IpAddr::V6(v6) => is_global_ipv6(v6),
    }
}

/// Decodes `%XX` percent-encoded UTF-8 byte sequences lossily while leaving invalid escapes literal.
#[must_use]
pub fn decode_percent_utf8(input: &str) -> String {
    percent_encoding::percent_decode_str(input).decode_utf8_lossy().into_owned()
}

/// Wraps an unbracketed IPv6 literal in `[...]` for `host:port` formatting.
#[must_use]
pub fn bracket_ipv6_host(host: &str) -> Cow<'_, str> {
    if host.contains(':') && !host.starts_with('[') {
        Cow::Owned(format!("[{host}]"))
    } else {
        Cow::Borrowed(host)
    }
}

/// Extracts the first non-empty percent-decoded query parameter value matching `key=` from a raw
/// URL query string (without a leading `?`).
#[must_use]
pub fn extract_query_param(raw_query: &str, key: &str) -> Option<String> {
    let trimmed = raw_query.trim();
    if trimmed.is_empty() || key.is_empty() {
        return None;
    }
    for segment in trimmed.split('&') {
        if let Some((k, v)) = segment.split_once('=')
            && k == key
        {
            let decoded = decode_percent_utf8(v);
            let clean = decoded.trim();
            if !clean.is_empty() {
                return Some(clean.to_owned());
            }
            return None;
        }
    }
    None
}

pub(crate) fn clean_display_host(host: &str) -> Option<String> {
    let normalized = host.trim_end_matches('.').to_ascii_lowercase();
    if normalized.is_empty() {
        return None;
    }
    let clean = normalized
        .strip_prefix("www.")
        .filter(|rest| rest.contains('.'))
        .unwrap_or(normalized.as_str());
    Some(clean.to_owned())
}

pub(crate) fn extract_clean_domain_opt(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    clean_display_host(parsed.host_str()?)
}

/// Extracts a clean display domain (lowercase, trailing dot and leading `www.` stripped) from a
/// URL, falling back to the trimmed raw string when parsing fails.
#[must_use]
pub fn extract_clean_domain(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    extract_clean_domain_opt(trimmed).unwrap_or_else(|| trimmed.to_owned())
}

/// Builds `{scheme}://{host}{:port}/apple-touch-icon.png` for a valid HTTP(S) URL.
#[must_use]
pub fn resolve_origin_favicon_url(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    let scheme = parsed.scheme();
    if !matches!(scheme, "http" | "https") {
        return None;
    }
    let host = parsed.host_str().filter(|h| !h.is_empty())?;
    let port_part = parsed.port().map_or_else(String::new, |p| format!(":{p}"));
    Some(format!("{scheme}://{host}{port_part}/apple-touch-icon.png"))
}

/// Resolves a `DuckDuckGo` fallback favicon URL for public non-IP domain names, blocking private,
/// local, tailnet, non-HTTP(S), and raw IP hosts so internal hostnames are never leaked.
#[must_use]
pub fn resolve_fallback_favicon_url(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    let Host::Domain(domain) = parsed.host()? else {
        return None;
    };
    validate_public_host(&Host::Domain(domain)).ok()?;
    let clean = clean_display_host(domain)?;
    Some(format!("https://icons.duckduckgo.com/ip3/{clean}.ico"))
}

const EMOJI_IMAGE_URL_MARKERS: [&str; 5] = [
    "/images/core/emoji/",
    "/wp-includes/images/smilies/",
    "/wpcom-smileys/",
    "twemoji.maxcdn.com/",
    "/twemoji/",
];

const TRACKING_IMAGE_URL_MARKERS: [&str; 5] =
    ["feeds.feedburner.com/~", "/spacer.gif", "/blank.gif", "/1x1.gif", "/pixel.gif"];

const FAVICON_TRACKING_PATH_MARKERS: [&str; 7] =
    ["/1x1.", "/1x1/", "/spacer.", "/blank.gif", "/blank.png", "/pixel.gif", "/pixel.png"];

const FEED_PROXY_HOSTS: [&str; 22] = [
    "feeds.feedburner.com",
    "feeds2.feedburner.com",
    "feedproxy.google.com",
    "feedburner.google.com",
    "feeds.megaphone.fm",
    "feeds.simplecast.com",
    "feeds.transistor.fm",
    "anchor.fm",
    "feeds.acast.com",
    "rss.acast.com",
    "feeds.buzzsprout.com",
    "rss.buzzsprout.com",
    "feeds.captivate.fm",
    "feeds.libsyn.com",
    "feeds.fireside.fm",
    "feeds.redcircle.com",
    "feeds.soundcloud.com",
    "feeds.podbean.com",
    "feed.podbean.com",
    "feeds.spreaker.com",
    "rss.art19.com",
    "omnycontent.com",
];

fn has_disallowed_image_scheme(candidate: &str) -> bool {
    let lower = candidate.to_ascii_lowercase();
    lower.starts_with("data:")
        || lower.starts_with("javascript:")
        || lower.starts_with("mailto:")
        || lower.starts_with("blob:")
}

/// Returns `true` when `raw_url` points to a known WordPress/Twemoji inline emoji asset.
#[must_use]
pub fn is_emoji_image_url(raw_url: &str) -> bool {
    let lower = raw_url.to_ascii_lowercase();
    EMOJI_IMAGE_URL_MARKERS.iter().any(|marker| lower.contains(marker))
}

/// Returns `true` when `url`'s path ends with `.svg` or `.svgz` (ASCII case-insensitive),
/// ignoring any query string or fragment.
#[must_use]
pub fn is_svg_favicon_url(url: &str) -> bool {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return false;
    }
    let path_part = Url::parse(trimmed).map_or_else(
        |_| {
            trimmed
                .split('#')
                .next()
                .unwrap_or(trimmed)
                .split('?')
                .next()
                .unwrap_or(trimmed)
                .to_owned()
        },
        |parsed| parsed.path().to_owned(),
    );
    std::path::Path::new(&path_part)
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("svg") || ext.eq_ignore_ascii_case("svgz"))
}

/// Returns `true` when `host` is a known third-party feed-hosting or feed-proxy domain.
///
/// Examples include `FeedBurner`, Megaphone, Simplecast, Transistor, Anchor, Acast, and Buzzsprout,
/// whose origin favicon represents the hosting platform rather than the publisher.
#[must_use]
pub fn is_feed_proxy_host(host: &str) -> bool {
    let normalized = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if normalized.is_empty() {
        return false;
    }
    normalized == "feedburner.com"
        || normalized.ends_with(".feedburner.com")
        || normalized.ends_with(".omnycontent.com")
        || FEED_PROXY_HOSTS.contains(&normalized.as_str())
}

fn is_favicon_noise_url(parsed: &Url) -> bool {
    let full = parsed.as_str();
    if is_emoji_image_url(full) {
        return true;
    }
    let full_lower = full.to_ascii_lowercase();
    if full_lower.contains("twemoji")
        || TRACKING_IMAGE_URL_MARKERS.iter().any(|marker| full_lower.contains(marker))
    {
        return true;
    }
    let path_lower = parsed.path().to_ascii_lowercase();
    FAVICON_TRACKING_PATH_MARKERS.iter().any(|marker| path_lower.contains(marker))
}

/// Resolves and validates a candidate favicon/feed-icon URL against an optional `base_url`.
///
/// Enforces [`parse_public_url`] (SSRF-safe HTTP(S), allowed ports, no private/loopback/tailnet
/// targets or embedded credentials) and sync length limits, blocks emoji and tracking-pixel
/// assets, and allows `.ico`, `.png`, `.webp`, `.jpg`, `.jpeg`, `.gif`, `.avif`, `.svg`, and
/// extensionless CDN icon URLs.
#[must_use]
pub fn resolve_and_validate_favicon_url(raw: &str, base_url: Option<&str>) -> Option<String> {
    let candidate = raw.trim();
    if candidate.is_empty()
        || has_ascii_control_byte(candidate)
        || has_disallowed_image_scheme(candidate)
    {
        return None;
    }
    let parsed = if candidate.starts_with("//") {
        let base = Url::parse(base_url?.trim()).ok()?;
        if !matches!(base.scheme(), "http" | "https") {
            return None;
        }
        let abs = format!("{}:{candidate}", base.scheme());
        parse_public_url(&abs).ok()?
    } else {
        match Url::parse(candidate) {
            Ok(_) => parse_public_url(candidate).ok()?,
            Err(url::ParseError::RelativeUrlWithoutBase) => {
                let base = parse_public_url(base_url?.trim()).ok()?;
                let joined = base.join(candidate).ok()?;
                parse_public_url(joined.as_str()).ok()?
            }
            Err(_) => return None,
        }
    };
    if parsed.as_str().len() > MAX_SYNC_URL_LEN || is_favicon_noise_url(&parsed) {
        return None;
    }
    Some(parsed.into())
}

fn url_is_feed_proxy(url: &Url) -> bool {
    url.host_str().is_some_and(is_feed_proxy_host)
}

/// Upgrades a public default-port `http://` URL (`http://host/...` or `http://host:80/...`) to
/// `https://host/...`.
///
/// Returns `None` if `raw` is not a valid public URL, is already `https://`, or specifies a
/// non-default port such as `:8080`.
#[must_use]
pub fn upgrade_http_default_port_to_https(raw: &str) -> Option<String> {
    let mut parsed = parse_public_url(raw).ok()?;
    if parsed.scheme() != "http" {
        return None;
    }
    if parsed.port().is_some_and(|p| p != 80) {
        return None;
    }
    let _ = parsed.set_port(None);
    parsed.set_scheme("https").ok()?;
    Some(parsed.into())
}

fn build_origin_for_favicon(parsed: &Url, https_only: bool) -> Option<String> {
    let host = parsed.host_str().filter(|h| !h.is_empty())?;
    let host_lower = bracket_ipv6_host(host).to_ascii_lowercase();
    let port = parsed.port();
    let (scheme, effective_port) = match parsed.scheme() {
        "https" => ("https", port),
        "http" if !https_only => ("http", port),
        "http" if port.is_none() || port == Some(80) => ("https", None),
        _ => return None,
    };
    Some(effective_port.map_or_else(
        || format!("{scheme}://{host_lower}"),
        |p| format!("{scheme}://{host_lower}:{p}"),
    ))
}

fn non_empty_trimmed(opt: Option<&str>) -> Option<&str> {
    opt.map(str::trim).filter(|s| !s.is_empty())
}

/// Builds a clean, deduplicated, ordered list of public favicon URLs for a feed or item:
/// 1. Validated `stored_icon_url` (skipped if `https_only` & `http://`, or `!allow_svg` & SVG).
/// 2. Primary site origin candidates (`{origin}/favicon.ico`, `{origin}/apple-touch-icon.png`),
///    preferring the first non-proxy public URL from `site_url`, `item_url`, then `feed_url`
///    (upgrading default-port `http://` to `https://` when `https_only` is `true`).
/// 3. `DuckDuckGo` fallback `https://icons.duckduckgo.com/ip3/{clean_host}.ico` for distinct
///    non-proxy public domain hosts (falling back to a proxy host only when no non-proxy host
///    exists).
#[must_use]
pub fn resolve_favicon_candidates(
    stored_icon_url: Option<&str>,
    site_url: Option<&str>,
    feed_url: Option<&str>,
    item_url: Option<&str>,
    https_only: bool,
    allow_svg: bool,
) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();
    let mut push_unique = |candidate: String| {
        if seen.insert(candidate.clone()) {
            out.push(candidate);
        }
    };

    let base_hint = non_empty_trimmed(site_url)
        .or_else(|| non_empty_trimmed(feed_url))
        .or_else(|| non_empty_trimmed(item_url));
    if let Some(raw_stored) = non_empty_trimmed(stored_icon_url)
        && let Some(valid) = resolve_and_validate_favicon_url(raw_stored, base_hint)
    {
        let scheme_ok = !https_only || valid.starts_with("https://");
        let format_ok = allow_svg || !is_svg_favicon_url(&valid);
        if scheme_ok && format_ok {
            push_unique(valid);
        }
    }

    let parsed_sources: Vec<Url> = [site_url, item_url, feed_url]
        .into_iter()
        .flatten()
        .filter_map(|raw| parse_public_url(raw).ok())
        .collect();

    let primary_origin = parsed_sources
        .iter()
        .filter(|u| !url_is_feed_proxy(u))
        .find_map(|u| build_origin_for_favicon(u, https_only))
        .or_else(|| parsed_sources.iter().find_map(|u| build_origin_for_favicon(u, https_only)));
    if let Some(origin) = primary_origin {
        push_unique(format!("{origin}/favicon.ico"));
        push_unique(format!("{origin}/apple-touch-icon.png"));
    }

    let mut added_non_proxy_ddg = false;
    for src in parsed_sources.iter().filter(|u| !url_is_feed_proxy(u)) {
        if let Some(ddg) = resolve_fallback_favicon_url(src.as_str()) {
            added_non_proxy_ddg = true;
            push_unique(ddg);
        }
    }
    if !added_non_proxy_ddg {
        for src in &parsed_sources {
            if let Some(ddg) = resolve_fallback_favicon_url(src.as_str()) {
                push_unique(ddg);
                break;
            }
        }
    }

    out
}

/// Returns `true` when `raw_url` points to an icon, vector graphic, emoji asset, or tracking pixel
/// that should not be used as an article thumbnail.
#[must_use]
pub fn is_non_thumbnail_url(raw_url: &str) -> bool {
    let path_part =
        raw_url.split('#').next().unwrap_or(raw_url).split('?').next().unwrap_or(raw_url);
    if std::path::Path::new(path_part).extension().is_some_and(|ext| {
        ext.eq_ignore_ascii_case("svg")
            || ext.eq_ignore_ascii_case("svgz")
            || ext.eq_ignore_ascii_case("ico")
    }) {
        return true;
    }
    if is_emoji_image_url(raw_url) {
        return true;
    }
    let full_lower = raw_url.to_ascii_lowercase();
    TRACKING_IMAGE_URL_MARKERS.iter().any(|marker| full_lower.contains(marker))
}

/// Resolves an article `<img src>` URL against an optional `base_url`, unescaping `&amp;`,
/// rejecting non-HTTP(S) schemes, emojis, tracking pixels, and `.svg`/`.ico` assets.
#[must_use]
pub fn resolve_article_image_url(raw_url: &str, base_url: Option<&str>) -> Option<String> {
    let candidate = raw_url.trim().replace("&amp;", "&");
    if candidate.is_empty() || has_disallowed_image_scheme(&candidate) {
        return None;
    }
    let parsed = match Url::parse(&candidate) {
        Ok(url) if matches!(url.scheme(), "http" | "https") => url,
        Err(url::ParseError::RelativeUrlWithoutBase) => {
            let base = Url::parse(base_url?.trim()).ok()?;
            base.join(&candidate).ok()?
        }
        _ => return None,
    };
    if !matches!(parsed.scheme(), "http" | "https") || is_non_thumbnail_url(parsed.as_str()) {
        return None;
    }
    Some(parsed.into())
}

/// Resolves and validates a candidate thumbnail image URL against an optional `base_url`,
/// rejecting SSRF targets, non-HTTP(S) schemes, emojis, tracking pixels, and `.svg`/`.ico` assets.
#[must_use]
pub fn resolve_and_validate_thumbnail_url(raw: &str, base_url: Option<&Url>) -> Option<String> {
    let candidate = raw.trim();
    if candidate.is_empty() || has_disallowed_image_scheme(candidate) {
        return None;
    }
    let parsed = match Url::parse(candidate) {
        Ok(url) => url,
        Err(url::ParseError::RelativeUrlWithoutBase) => base_url?.join(candidate).ok()?,
        Err(_) => return None,
    };
    validate_public_url(&parsed).ok()?;
    if is_non_thumbnail_url(parsed.as_str()) {
        return None;
    }
    Some(parsed.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_public_url_blocks_ssrf_targets() {
        assert!(parse_public_url("https://example.com/feed.xml").is_ok());
        assert!(parse_public_url("ftp://example.com/feed.xml").is_err());
        assert!(parse_public_url("http://user:pass@example.com/feed.xml").is_err());
        assert!(parse_public_url("http://example.com:6379/").is_err());
        assert!(parse_public_url("http://localhost:8080/admin").is_err());
        assert!(parse_public_url("http://localhost.:8080/admin").is_err());
        assert!(parse_public_url("http://nas.local./").is_err());
        assert!(parse_public_url("http://home.arpa/").is_err());
        assert!(parse_public_url("http://router.home.arpa/").is_err());
        assert!(parse_public_url("http://router.home.arpa./").is_err());
        assert!(parse_public_url("http://my-node.tail1234.ts.net/").is_err());
        assert!(parse_public_url("http://singlelabel/").is_err());
        assert!(parse_public_url("http://127.0.0.1:8080/").is_err());
        assert!(parse_public_url("http://0177.0.0.1/").is_err());
        assert!(parse_public_url("http://0x7f000001/").is_err());
        assert!(parse_public_url("http://2130706433/").is_err());
        assert!(parse_public_url("http://169.254.169.254/latest/meta-data").is_err());
        assert!(parse_public_url("http://192.168.1.1/").is_err());
        assert!(parse_public_url("http://192.88.99.1/").is_err());
        assert!(parse_public_url("http://192.0.2.1/").is_err());
        assert!(parse_public_url("http://198.18.0.1/").is_err());
        assert!(parse_public_url("http://100.100.100.100/").is_err());
        assert!(parse_public_url("http://100.64.0.5:8080/").is_err());
        assert!(parse_public_url("http://[::1]:8080/").is_err());
        assert!(parse_public_url("http://[::8.8.8.8]/").is_err());
        assert!(parse_public_url("http://[::ffff:127.0.0.1]/").is_err());
        assert!(parse_public_url("http://[::ffff:0:127.0.0.1]/").is_err());
        assert!(parse_public_url("http://[64:ff9b::127.0.0.1]/").is_err());
        assert!(parse_public_url("http://[100::1]/").is_err());
        assert!(parse_public_url("http://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/").is_err());
        assert!(parse_public_url("http://[2001:10::1]/").is_err());
        assert!(parse_public_url("http://[2001:20::1]/").is_err());
        assert!(parse_public_url("http://[2001:db8::1]/").is_err());
        assert!(parse_public_url("http://[3fff::1]/").is_err());
        assert!(parse_public_url("http://[3fff:0fff::1]/").is_err());
        assert!(parse_public_url("http://[5f00::1]/").is_err());
        assert!(parse_public_url("http://[fc00::1]/").is_err());
        assert!(parse_public_url("http://[fe80::1]/").is_err());
        assert!(parse_public_url("http://[fec0::1]/").is_err());
        assert!(parse_public_url("http://[2002:7f00:0001::]/").is_err());
        assert!(parse_public_url("http://[2002:c0a8:0101::1]/").is_err());
        // Public global IPv6 immediately outside 3fff::/20
        assert!(parse_public_url("http://[2606:4700:4700::1111]/").is_ok());
    }

    #[test]
    fn test_decode_percent_utf8_and_bracket_ipv6_host() {
        assert_eq!(decode_percent_utf8("Bj%C3%B6rk"), "Björk");
        assert_eq!(decode_percent_utf8("plain"), "plain");
        assert_eq!(decode_percent_utf8("100%20pure%ZZ"), "100 pure%ZZ");

        assert_eq!(bracket_ipv6_host("127.0.0.1"), "127.0.0.1");
        assert_eq!(bracket_ipv6_host("::1"), "[::1]");
        assert_eq!(bracket_ipv6_host("[::1]"), "[::1]");
    }

    #[test]
    fn test_sanitize_public_http_href_accepts_case_insensitive_schemes_and_blocks_ssrf() {
        assert_eq!(
            sanitize_public_http_href("  HTTPS://Example.COM/path?a=1  "),
            Some("HTTPS://Example.COM/path?a=1")
        );
        assert_eq!(
            sanitize_public_http_href("HtTp://example.org:8080/feed"),
            Some("HtTp://example.org:8080/feed")
        );
        assert_eq!(
            sanitize_public_http_href("HTTPS://[2606:4700:4700::1111]/"),
            Some("HTTPS://[2606:4700:4700::1111]/")
        );
        assert_eq!(sanitize_public_http_href("HTTPS://127.0.0.1/admin"), None);
        assert_eq!(sanitize_public_http_href("HTTP://user:pass@example.com/"), None);
        assert_eq!(sanitize_public_http_href("HTTPS://nas.local/"), None);
        assert_eq!(sanitize_public_http_href("HTTPS://box.tail1234.ts.net/"), None);
        assert_eq!(sanitize_public_http_href("FTP://example.com/file"), None);
        assert_eq!(sanitize_public_http_href("javascript:alert(1)"), None);
    }

    #[test]
    fn test_host_ip_bytes_loopback_tailscale_and_favicon_helpers() {
        assert!(is_allowed_public_port(80));
        assert!(is_allowed_public_port(443));
        assert!(is_allowed_public_port(8080));
        assert!(is_allowed_public_port(8443));
        assert!(!is_allowed_public_port(0));
        assert!(!is_allowed_public_port(6379));

        assert!(is_public_host("example.com"));
        assert!(is_public_host("xn--bcher-kva.example"));
        assert!(!is_public_host("example..com"));
        assert!(!is_public_host(".example.com"));
        assert!(!is_public_host("[2606:2800:220:1::1%eth0]"));
        assert!(!is_public_host("0177.0.0.1"));
        assert!(!is_public_host("0x7f.0.0.1"));
        assert!(!is_public_host("2130706433"));
        assert!(!is_public_host("127.1"));
        assert!(!is_public_host("[::ffff:127.0.0.1]"));
        assert!(!is_public_host("[::ffff:7f00:1]"));

        assert!(is_syncable_item_url("https://example.com:8443/article"));
        assert!(is_syncable_item_url("http://127.0.0.1:8080/article"));
        assert!(!is_syncable_item_url("https://user:pass@example.com/article"));
        assert!(!is_syncable_item_url("localpdf://doc-1"));
        assert!(!is_syncable_item_url("ftp://example.com/file"));

        assert!(is_loopback_host("localhost", false));
        assert!(is_loopback_host("127.0.0.1", false));
        assert!(is_loopback_host("[::1]", false));
        assert!(!is_loopback_host("10.0.2.2", false));
        assert!(is_loopback_host("10.0.2.2", true));
        assert!(!is_loopback_host("0177.0.0.1", true));

        assert!(is_tailscale_cgnat_ipv4("100.64.0.1"));
        assert!(!is_tailscale_cgnat_ipv4("100.63.255.255"));
        assert!(is_tailscale_host_or_ip("roche.tail1234.ts.net"));
        assert!(is_tailscale_host_or_ip("[fd7a:115c:a1e0::1]"));
        assert!(!is_tailscale_host_or_ip("example.com"));
        assert!(is_tailnet_only_host("roche"));
        assert!(is_tailscale_ip_bytes(&[100, 100, 100, 100]));
        assert!(is_tailscale_ula_bytes(&[
            0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
        ]));

        let messy = "https://www.ArsTechnica.com:8443/2026/04/my article [draft]|v2?q=a b#s";
        assert_eq!(extract_clean_domain(messy), "arstechnica.com");
        assert_eq!(
            resolve_origin_favicon_url(messy).as_deref(),
            Some("https://www.arstechnica.com:8443/apple-touch-icon.png")
        );
        assert_eq!(
            resolve_fallback_favicon_url(messy).as_deref(),
            Some("https://icons.duckduckgo.com/ip3/arstechnica.com.ico")
        );
        assert_eq!(resolve_fallback_favicon_url("https://93.184.216.34/feed.xml"), None);
        assert_eq!(resolve_fallback_favicon_url("https://roche.tail1234.ts.net/feed.xml"), None);
        assert!(is_emoji_image_url("https://s.w.org/images/core/emoji/15/72x72/1f600.png"));
        assert!(is_emoji_image_url(
            "https://example.com/wp-includes/images/smilies/icon_smile.gif"
        ));
        assert!(is_non_thumbnail_url("https://example.com/icon.svg?v=2"));
        assert_eq!(
            resolve_article_image_url("/b.jpg", Some("https://example.com/post/")).as_deref(),
            Some("https://example.com/b.jpg")
        );
        assert_eq!(
            extract_query_param("a=1&v=dQw4w9WgXcQ&t=5", "v").as_deref(),
            Some("dQw4w9WgXcQ")
        );
    }

    #[test]
    fn test_blocks_non_canonical_ipv4_parser_differentials_crlf_and_non_http_favicons() {
        // Blocking #1: octal, hex, decimal integer, and shorthand IPv4 literals that WHATWG
        // maps to globally routable IPs must be rejected to prevent parser-differential SSRF.
        for non_canonical in [
            "0127.0.0.1",
            "010.0.0.1",
            "0100.0100.0.1",
            "0172.020.0.1",
            "0x5db8d822",
            "1572395042",
            "93.12113954",
            "93.184.216.34..",
            "example.com..",
        ] {
            assert!(!is_public_host(non_canonical), "is_public_host must reject {non_canonical}");
            let raw_url = format!("https://{non_canonical}/feed.xml");
            assert!(parse_public_url(&raw_url).is_err(), "parse_public_url must reject {raw_url}");
            assert_eq!(
                sanitize_public_http_href(&raw_url),
                None,
                "sanitize_public_http_href must reject {raw_url}"
            );
        }
        // Strict 4-octet decimal IPv4 (with at most one trailing dot) remains allowed.
        assert!(is_public_host("93.184.216.34"));
        assert!(is_public_host("93.184.216.34."));
        assert!(parse_public_url("https://93.184.216.34./rss").is_ok());
        // RFC 6890 192.0.0.0/24 blocked in full (including 192.0.0.9 / 192.0.0.10).
        assert!(!is_global_ip(IpAddr::V4(Ipv4Addr::new(192, 0, 0, 9))));
        assert!(!is_global_ip(IpAddr::V4(Ipv4Addr::new(192, 0, 0, 10))));

        // Blocking #2: authority confusion (`\@`), control chars/CRLF, missing `//`, empty `@`.
        for malformed in [
            "https://example.com\\@127.0.0.1/admin",
            "https://example.com/a\r\nX-Injected: 1",
            "ht\ttps://example.com/feed",
            "https:example.com/feed",
            "https:///example.com/feed",
            "https:\\\\example.com/feed",
            "https://\\example.com/feed",
            "https://@example.com/feed",
            "https://:@example.com/feed",
        ] {
            assert!(
                parse_public_url(malformed).is_err(),
                "parse_public_url must reject {malformed:?}"
            );
            assert!(
                !is_syncable_item_url(malformed),
                "is_syncable_item_url must reject {malformed:?}"
            );
            assert_eq!(
                sanitize_public_http_href(malformed),
                None,
                "sanitize_public_http_href must reject {malformed:?}"
            );
        }

        // Blocking #3: non-HTTP(S) schemes must never leak to DuckDuckGo favicon resolver.
        assert_eq!(resolve_fallback_favicon_url("localpdf://tax-return-2025.pdf"), None);
        assert_eq!(resolve_fallback_favicon_url("ftp://example.com/file"), None);
        assert_eq!(resolve_fallback_favicon_url("mailto:user@example.com"), None);
        assert_eq!(resolve_fallback_favicon_url("https://example.com../rss.xml"), None);
    }

    #[test]
    fn test_is_global_ipv4_cidr_boundaries() {
        let ipv4_cases: [(&str, bool); 47] = [
            // 0.0.0.0/8
            ("0.0.0.0", false),
            ("0.255.255.255", false),
            ("1.0.0.0", true),
            // 10.0.0.0/8
            ("9.255.255.255", true),
            ("10.0.0.0", false),
            ("10.255.255.255", false),
            ("11.0.0.0", true),
            // 100.64.0.0/10
            ("100.63.255.255", true),
            ("100.64.0.0", false),
            ("100.127.255.255", false),
            ("100.128.0.0", true),
            // 127.0.0.0/8
            ("126.255.255.255", true),
            ("127.0.0.0", false),
            ("127.255.255.255", false),
            ("128.0.0.0", true),
            // 169.254.0.0/16
            ("169.253.255.255", true),
            ("169.254.0.0", false),
            ("169.254.255.255", false),
            ("169.255.0.0", true),
            // 172.16.0.0/12
            ("172.15.255.255", true),
            ("172.16.0.0", false),
            ("172.31.255.255", false),
            ("172.32.0.0", true),
            // 192.0.0.0/24 and 192.0.2.0/24
            ("191.255.255.255", true),
            ("192.0.0.0", false),
            ("192.0.0.255", false),
            ("192.0.1.0", true),
            ("192.0.1.255", true),
            ("192.0.2.0", false),
            ("192.0.2.255", false),
            ("192.0.3.0", true),
            // 192.88.99.0/24
            ("192.88.98.255", true),
            ("192.88.99.0", false),
            ("192.88.99.255", false),
            ("192.88.100.0", true),
            // 192.168.0.0/16
            ("192.167.255.255", true),
            ("192.168.0.0", false),
            ("192.168.255.255", false),
            ("192.169.0.0", true),
            // 198.18.0.0/15
            ("198.17.255.255", true),
            ("198.18.0.0", false),
            ("198.19.255.255", false),
            ("198.20.0.0", true),
            // 198.51.100.0/24
            ("198.51.99.255", true),
            ("198.51.100.0", false),
            ("198.51.100.255", false),
            ("198.51.101.0", true),
        ];
        let ipv4_tail: [(&str, bool); 9] = [
            // 203.0.113.0/24
            ("203.0.112.255", true),
            ("203.0.113.0", false),
            ("203.0.113.255", false),
            ("203.0.114.0", true),
            // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved + 255.255.255.255/32 broadcast)
            ("223.255.255.255", true),
            ("224.0.0.0", false),
            ("239.255.255.255", false),
            ("240.0.0.0", false),
            ("255.255.255.255", false),
        ];
        for (raw, expected) in ipv4_cases.into_iter().chain(ipv4_tail) {
            let ip: IpAddr = raw.parse().expect("valid IPv4 test literal");
            assert_eq!(is_global_ip(ip), expected, "IPv4 boundary mismatch for {raw}");
        }
    }

    #[test]
    fn test_is_global_ipv6_cidr_boundaries() {
        let ipv6_cases: [(&str, bool); 40] = [
            // ::/96 (unspecified, loopback, deprecated IPv4-compatible)
            ("::", false),
            ("::1", false),
            ("::ffff:ffff", false),
            // ::ffff:0:0/96 (IPv4-mapped delegates to IPv4 global rules)
            ("::ffff:93.184.216.34", true),
            ("::ffff:127.0.0.1", false),
            ("::ffff:192.0.0.9", false),
            ("::ffff:198.18.0.1", false),
            // ::ffff:0:0:0/96 (SIIT IPv4-translated)
            ("::ffff:0:0.0.0.0", false),
            ("::ffff:0:93.184.216.34", false),
            // 64:ff9b::/32 (NAT64 well-known + local-use)
            ("64:ff9b::", false),
            ("64:ff9b::93.184.216.34", false),
            ("64:ff9b:1::1", false),
            ("64:ff9b:ffff:ffff:ffff:ffff:ffff:ffff", false),
            // 100::/64 (Discard-Only)
            ("100::", false),
            ("100::ffff:ffff:ffff:ffff", false),
            ("100:0:0:1::", true),
            // 2001::/23 (IETF Protocol Assignments: Teredo, Benchmarking, ORCHIDv1/v2, etc.)
            ("2001::", false),
            ("2001:1::1", false),
            ("2001:2::1", false),
            ("2001:10::1", false),
            ("2001:20::1", false),
            ("2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("2001:200::", true),
            // 2001:db8::/32 (Documentation)
            ("2001:db7:ffff:ffff:ffff:ffff:ffff:ffff", true),
            ("2001:db8::", false),
            ("2001:db8:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("2001:db9::", true),
            // 2002::/16 (6to4)
            ("2001:ffff:ffff:ffff:ffff:ffff:ffff:ffff", true),
            ("2002::", false),
            ("2002:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("2003::", true),
            // 3fff::/20 (RFC 9637 Documentation)
            ("3ffe:ffff:ffff:ffff:ffff:ffff:ffff:ffff", true),
            ("3fff::", false),
            ("3fff:0fff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("3fff:1000::", true),
            // 5f00::/16 (RFC 9602 SRv6 SIDs)
            ("5eff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", true),
            ("5f00::", false),
            ("5f00:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("5f01::", true),
            // ULA, link-local, site-local, multicast
            ("fc00::", false),
        ];
        let ipv6_tail: [(&str, bool); 9] = [
            ("fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", true),
            ("fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("fe80::", false),
            ("febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("fec0::", false),
            ("feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
            ("ff00::", false),
            ("ff0e::1", false),
            ("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", false),
        ];
        for (raw, expected) in ipv6_cases.into_iter().chain(ipv6_tail) {
            let ip: IpAddr = raw.parse().expect("valid IPv6 test literal");
            assert_eq!(is_global_ip(ip), expected, "IPv6 boundary mismatch for {raw}");
        }
    }

    #[test]
    fn test_local_pdf_and_sync_url_len() {
        assert!(is_local_pdf_url("localpdf://doc-1"));
        assert!(is_local_pdf_url("  LOCALPDF://doc-2.pdf  "));
        assert!(!is_local_pdf_url("localpdf:/doc-1"));
        assert!(!is_local_pdf_url("https://example.com/localpdf://doc"));
        assert!(!is_local_pdf_url(""));

        let prefix = "https://example.com/";
        let exact_2048 = format!("{prefix}{}", "a".repeat(MAX_SYNC_URL_LEN - prefix.len()));
        let over_2049 = format!("{prefix}{}", "a".repeat(MAX_SYNC_URL_LEN - prefix.len() + 1));
        assert_eq!(exact_2048.len(), MAX_SYNC_URL_LEN);
        assert_eq!(over_2049.len(), MAX_SYNC_URL_LEN + 1);

        assert!(is_syncable_item_url(&exact_2048));
        assert!(!is_syncable_item_url(&over_2049));
        assert!(is_syncable_public_url(&exact_2048));
        assert!(!is_syncable_public_url(&over_2049));
        // General web fetch parser still allows >2048-byte public URLs.
        assert!(parse_public_url(&over_2049).is_ok());

        // URLs whose raw length is <= 2048 but percent-encode beyond 2048 must also be rejected.
        let expanding_2048 = format!("{prefix}{}z", " ".repeat(1_024));
        assert!(expanding_2048.len() <= MAX_SYNC_URL_LEN);
        assert!(!is_syncable_item_url(&expanding_2048));
        assert!(!is_syncable_public_url(&expanding_2048));

        assert!(!is_syncable_public_url("http://127.0.0.1/feed.xml"));
        assert!(!is_syncable_public_url("https://node.tail1234.ts.net/feed.xml"));
        assert!(!is_syncable_public_url("localpdf://doc-1"));
    }

    #[test]
    fn test_syncable_tombstone_filtering() {
        let prefix = "https://example.com/";
        let over_2049 = format!("{prefix}{}", "a".repeat(MAX_SYNC_URL_LEN - prefix.len() + 1));

        assert!(!is_syncable_tombstone("entry", ""));
        assert!(!is_syncable_tombstone("entry", "   "));
        assert!(!is_syncable_tombstone("", "550e8400-e29b-41d4-a716-446655440000"));
        assert!(is_syncable_tombstone("feed", "https://example.com/rss.xml"));
        assert!(is_syncable_tombstone("FEED", "550e8400-e29b-41d4-a716-446655440000"));
        assert!(!is_syncable_tombstone("feed", "http://192.168.1.5/rss.xml"));
        assert!(!is_syncable_tombstone("feed", "https://node.tail1234.ts.net/rss.xml"));
        assert!(!is_syncable_tombstone("feed", "localpdf://doc-1"));
        assert!(!is_syncable_tombstone("feed", &over_2049));
        assert!(!is_syncable_tombstone("feed", "http:example.com/feed.xml"));
        assert!(!is_syncable_tombstone("feed", "http:127.0.0.1"));
        assert!(!is_syncable_tombstone("feed", "https:user:pass@example.com"));

        assert!(is_syncable_tombstone("item", "manual\0https://example.com/post"));
        assert!(is_syncable_tombstone("item", "manual\0http://192.168.1.5/post"));
        assert!(!is_syncable_tombstone("item", "manual\0localpdf://doc-1"));
        assert!(!is_syncable_tombstone("item", "manual\0https://user:pass@example.com/post"));
        assert!(!is_syncable_tombstone("item", "manual\0https://example.com/post\0extra"));
        assert!(!is_syncable_tombstone("item", &format!("manual\0{over_2049}")));
        assert!(is_syncable_tombstone(
            "item",
            "https://example.com/rss.xml\0https://example.com/post"
        ));
        assert!(!is_syncable_tombstone(
            "item",
            "https://example.com/rss.xml\0https://example.com/post\0extra"
        ));
        assert!(!is_syncable_tombstone(
            "item",
            "http://192.168.1.5/rss.xml\0https://example.com/post"
        ));
        assert!(is_syncable_tombstone("item", "550e8400-e29b-41d4-a716-446655440000"));
        assert!(!is_syncable_tombstone("item", "localpdf://doc-1"));
        assert!(!is_syncable_tombstone("item", "https://user:pass@example.com/post"));
        assert!(!is_syncable_tombstone("item", "http:127.0.0.1"));
        assert!(!is_syncable_tombstone("item", "https:user:pass@example.com"));

        assert!(is_syncable_tombstone("board", "hacker_news\0top"));
        assert!(is_syncable_tombstone("board", "reddit\0r/rust"));
        assert!(is_syncable_tombstone("board", "rss\0https://example.com/board"));
        assert!(!is_syncable_tombstone("board", "rss\0http://127.0.0.1/board"));
        assert!(!is_syncable_tombstone("board", "rss\0http:127.0.0.1"));
        assert!(!is_syncable_tombstone("board", "rss\0HTTP:127.0.0.1"));
        assert!(!is_syncable_tombstone("board", "\0top"));
        assert!(!is_syncable_tombstone("board", "localpdf://doc\0top"));
        assert!(!is_syncable_tombstone("board", "hacker_news\0top\0extra"));
        assert!(!is_syncable_tombstone("board", "hacker_news\0   "));
        assert!(!is_syncable_tombstone("board", "http:127.0.0.1"));
        assert!(!is_syncable_tombstone("board", "localpdf://board"));

        assert!(is_syncable_tombstone("collection_entry", "col-1\0entry-1"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0entry-1\0extra"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0localpdf://doc-1"));
        assert!(!is_syncable_tombstone("collection_entry", "localpdf://col\0entry-1"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0   "));
        assert!(!is_syncable_tombstone("collection_entry", "col-1-no-sep"));

        assert!(is_syncable_tombstone("entry", "550e8400-e29b-41d4-a716-446655440000"));
        assert!(!is_syncable_tombstone("entry", "localpdf://doc-1"));
        assert!(is_syncable_tombstone("tag", "rust"));
        assert!(!is_syncable_tombstone("tag", "LOCALPDF://tag"));
    }

    #[test]
    fn test_favicon_validation_svg_and_proxy_detection() {
        assert!(is_svg_favicon_url("https://example.com/favicon.svg"));
        assert!(is_svg_favicon_url("https://example.com/icon.SVG?v=2#top"));
        assert!(is_svg_favicon_url("https://example.com/icon.svgz"));
        assert!(is_svg_favicon_url("/static/mark.svg?rev=3"));
        assert!(!is_svg_favicon_url("https://example.svg"));
        assert!(!is_svg_favicon_url("https://example.com/favicon.png"));
        assert!(!is_svg_favicon_url("https://example.com/favicon.ico"));

        // Valid favicon formats including .ico, .svg, raster, relative, and protocol-relative
        assert_eq!(
            resolve_and_validate_favicon_url("https://example.com/favicon.ico", None).as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            resolve_and_validate_favicon_url("https://example.com/logo.svg?v=1", None).as_deref(),
            Some("https://example.com/logo.svg?v=1")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "/assets/icon.png",
                Some("https://blog.example.com/post")
            )
            .as_deref(),
            Some("https://blog.example.com/assets/icon.png")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "//cdn.example.com/icon.webp",
                Some("https://blog.example.com/")
            )
            .as_deref(),
            Some("https://cdn.example.com/icon.webp")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "https://yt3.googleusercontent.com/ytc/avatar=s900",
                None
            )
            .as_deref(),
            Some("https://yt3.googleusercontent.com/ytc/avatar=s900")
        );

        // SSRF, parser-differential, disallowed schemes, emoji, and tracking pixels rejected
        for bad in [
            "",
            "   ",
            "data:image/png;base64,iVBORw0KGgo=",
            "javascript:alert(1)",
            "http://127.0.0.1/favicon.ico",
            "http://192.168.1.5/favicon.ico",
            "https://roche.tail1234.ts.net/favicon.ico",
            "https://user:pass@example.com/favicon.ico",
            "http://0x5db8d822/favicon.ico",
            "https://example.com\\@127.0.0.1/favicon.ico",
            "https://example.com:6379/favicon.ico",
            "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
            "https://twemoji.maxcdn.com/v/latest/72x72/1f600.png",
            "https://cdn.jsdelivr.net/gh/twitter/twemoji@14/assets/svg/1f600.svg",
            "https://example.com/img/1x1.png",
            "https://example.com/spacer.gif",
            "https://feeds.feedburner.com/~r/blog/~4/abc",
        ] {
            assert_eq!(
                resolve_and_validate_favicon_url(bad, Some("https://example.com/")),
                None,
                "expected favicon rejection for {bad}"
            );
        }
        assert_eq!(
            resolve_and_validate_favicon_url(
                "//0x5db8d822/favicon.ico",
                Some("https://example.com/")
            ),
            None
        );

        // Feed proxy hosts
        for proxy in [
            "feeds.feedburner.com",
            "FEEDS2.FEEDBURNER.COM.",
            "feedproxy.google.com",
            "feeds.megaphone.fm",
            "feeds.simplecast.com",
            "feeds.transistor.fm",
            "anchor.fm",
            "feeds.acast.com",
            "feeds.buzzsprout.com",
            "feeds.captivate.fm",
            "feeds.libsyn.com",
            "feeds.fireside.fm",
            "feeds.redcircle.com",
            "feeds.soundcloud.com",
            "feeds.podbean.com",
            "feeds.spreaker.com",
        ] {
            assert!(is_feed_proxy_host(proxy), "expected proxy host: {proxy}");
        }
        assert!(!is_feed_proxy_host("blog.example.com"));
        assert!(!is_feed_proxy_host("rss.arxiv.org"));
        assert!(!is_feed_proxy_host("feeds.npr.org"));
    }

    #[test]
    #[allow(clippy::too_many_lines)]
    fn test_resolve_favicon_candidates_ordering_proxy_https_and_svg_flags() {
        // 1. Proxy feed URL prefers site_url / item_url and omits feedburner DDG fallback
        let cands = resolve_favicon_candidates(
            Some("https://stratechery.com/wp-content/icon.png"),
            Some("https://stratechery.com/"),
            Some("https://feeds.feedburner.com/stratechery"),
            Some("https://stratechery.com/2026/post"),
            true,
            true,
        );
        assert_eq!(
            cands,
            vec![
                "https://stratechery.com/wp-content/icon.png",
                "https://stratechery.com/favicon.ico",
                "https://stratechery.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/stratechery.com.ico",
            ]
        );

        // 2. https_only skips HTTP stored icon & upgrades default-port HTTP site origin to HTTPS
        let https_only = resolve_favicon_candidates(
            Some("http://legacy.example.com/icon.png"),
            Some("http://legacy.example.com/blog"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(
            https_only,
            vec![
                "https://legacy.example.com/favicon.ico",
                "https://legacy.example.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/legacy.example.com.ico",
            ]
        );

        // 3. allow_svg=false skips SVG stored icon; allow_svg=true keeps it first
        let no_svg = resolve_favicon_candidates(
            Some("https://rust-lang.org/favicon.svg"),
            Some("https://www.rust-lang.org/"),
            None,
            None,
            true,
            false,
        );
        assert_eq!(
            no_svg,
            vec![
                "https://www.rust-lang.org/favicon.ico",
                "https://www.rust-lang.org/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/rust-lang.org.ico",
            ]
        );
        let with_svg = resolve_favicon_candidates(
            Some("https://rust-lang.org/favicon.svg"),
            Some("https://www.rust-lang.org/"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(with_svg[0], "https://rust-lang.org/favicon.svg");

        // 4. Distinct non-proxy hosts (e.g. arxiv.org item + rss.arxiv.org feed) include both DDG fallbacks
        let arxiv = resolve_favicon_candidates(
            None,
            None,
            Some("https://rss.arxiv.org/rss/cs.AI"),
            Some("https://arxiv.org/abs/2501.00001"),
            true,
            true,
        );
        assert_eq!(
            arxiv,
            vec![
                "https://arxiv.org/favicon.ico",
                "https://arxiv.org/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/arxiv.org.ico",
                "https://icons.duckduckgo.com/ip3/rss.arxiv.org.ico",
            ]
        );

        // 5. Proxy-only feed with no site_url or item_url falls back to proxy origin + DDG
        let proxy_only = resolve_favicon_candidates(
            None,
            None,
            Some("https://feeds.simplecast.com/show123"),
            None,
            true,
            true,
        );
        assert_eq!(
            proxy_only,
            vec![
                "https://feeds.simplecast.com/favicon.ico",
                "https://feeds.simplecast.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/feeds.simplecast.com.ico",
            ]
        );

        // 6. Private/local URLs produce empty list
        assert_eq!(
            resolve_favicon_candidates(
                Some("http://127.0.0.1/icon.ico"),
                Some("http://192.168.1.1/"),
                Some("https://node.tail1234.ts.net/rss.xml"),
                Some("localpdf://doc-1"),
                false,
                true,
            ),
            Vec::<String>::new()
        );
    }

    #[test]
    fn test_favicon_upgrade_https_and_candidate_edge_cases() {
        assert_eq!(
            upgrade_http_default_port_to_https("http://example.com/favicon.ico").as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            upgrade_http_default_port_to_https("http://example.com:80/icon.png?v=1").as_deref(),
            Some("https://example.com/icon.png?v=1")
        );
        assert_eq!(upgrade_http_default_port_to_https("https://example.com/favicon.ico"), None);
        assert_eq!(upgrade_http_default_port_to_https("http://example.com:8080/favicon.ico"), None);
        assert_eq!(upgrade_http_default_port_to_https("http://127.0.0.1/favicon.ico"), None);

        // Blank site_url does not shadow feed_url for relative stored_icon_url resolution
        let blank_site = resolve_favicon_candidates(
            Some("/brand.png"),
            Some("   "),
            Some("https://blog.example.com/rss.xml"),
            None,
            true,
            true,
        );
        assert_eq!(blank_site[0], "https://blog.example.com/brand.png");

        // Explicit https://host:80 preserves port 80 instead of stripping it
        let https_port80 = resolve_favicon_candidates(
            None,
            Some("https://weird.example.com:80/"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(https_port80[0], "https://weird.example.com:80/favicon.ico");

        // http://host:8080 with https_only=true falls through to subsequent https:// non-proxy source
        let fallthrough = resolve_favicon_candidates(
            None,
            Some("http://legacy.example.com:8080/"),
            Some("https://modern.example.com/feed.xml"),
            None,
            true,
            true,
        );
        assert_eq!(fallthrough[0], "https://modern.example.com/favicon.ico");
        assert_eq!(fallthrough[1], "https://modern.example.com/apple-touch-icon.png");
    }
}
