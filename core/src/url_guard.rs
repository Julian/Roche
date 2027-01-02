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

/// Local-only Android document URI schemes that must never cross peer sync boundaries.
const LOCAL_PDF_SCHEME: &str = "localpdf://";
const LOCAL_EPUB_SCHEME: &str = "localepub://";

/// Returns `true` when `raw` starts with the local-only `localpdf://` URI scheme
/// (ASCII case-insensitive, leading/trailing whitespace ignored, zero allocation).
#[must_use]
fn is_local_pdf_url(raw: &str) -> bool {
    crate::document_meta::strip_prefix_ignore_ascii_case(raw.trim(), LOCAL_PDF_SCHEME).is_some()
}

/// Returns `true` when `raw` starts with the local-only `localepub://` URI scheme
/// (ASCII case-insensitive, leading/trailing whitespace ignored, zero allocation).
#[must_use]
fn is_local_epub_url(raw: &str) -> bool {
    crate::document_meta::strip_prefix_ignore_ascii_case(raw.trim(), LOCAL_EPUB_SCHEME).is_some()
}

/// Returns `true` when `raw` starts with any local-only Android document URI scheme
/// (`localpdf://` or `localepub://`).
#[must_use]
fn is_local_document_url(raw: &str) -> bool {
    is_local_pdf_url(raw) || is_local_epub_url(raw)
}

pub(crate) fn has_ascii_control_byte(s: &str) -> bool {
    s.bytes().any(|b| b <= 0x1F || b == 0x7F)
}

/// Returns `true` when `candidate` begins with an RFC 3986 URI scheme (`ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ) ":"`).
#[must_use]
pub(crate) fn has_ascii_uri_scheme(candidate: &str) -> bool {
    let Some((scheme, _)) = candidate.split_once(':') else {
        return false;
    };
    let mut bytes = scheme.bytes();
    let Some(first) = bytes.next() else {
        return false;
    };
    first.is_ascii_alphabetic()
        && bytes.all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.'))
}

pub(crate) fn is_strict_decimal_ipv4(raw_host: &str) -> bool {
    let single_dot_trimmed = raw_host.strip_suffix('.').unwrap_or(raw_host);
    single_dot_trimmed.parse::<Ipv4Addr>().is_ok()
}

/// Strips a leading ASCII case-insensitive `https://` or `http://` prefix from `raw`, returning
/// the remainder after `://` without allocating or trimming whitespace.
#[must_use]
pub(crate) fn strip_http_scheme_ci(raw: &str) -> Option<&str> {
    let bytes = raw.as_bytes();
    if bytes.get(..8).is_some_and(|p| p.eq_ignore_ascii_case(b"https://")) {
        Some(&raw[8..])
    } else if bytes.get(..7).is_some_and(|p| p.eq_ignore_ascii_case(b"http://")) {
        Some(&raw[7..])
    } else {
        None
    }
}

/// Returns `true` when `raw` starts with an ASCII case-insensitive `http://` or `https://`
/// prefix, without allocating or trimming whitespace.
#[must_use]
pub(crate) fn starts_with_http_scheme_ci(raw: &str) -> bool {
    strip_http_scheme_ci(raw).is_some()
}

/// Validates strict raw HTTP(S) URL syntax before WHATWG parsing and returns the raw host slice.
///
/// Rejects ASCII control characters (`\t`, `\r`, `\n`, etc.), missing or malformed `://`,
/// leading `/` or `\` in the authority, and any `@` or `\` inside the raw authority.
fn extract_strict_http_raw_host(trimmed: &str) -> std::result::Result<&str, SsrfBlockedError> {
    if has_ascii_control_byte(trimmed) {
        return Err(SsrfBlockedError("URL must not contain control characters".to_owned()));
    }
    let Some(after_scheme) = strip_http_scheme_ci(trimmed) else {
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

/// Resolves `raw` against an optional `base` URL, handling protocol-relative (`//host/...`),
/// absolute, and relative references without applying SSRF filtering.
#[must_use]
pub(crate) fn resolve_url_against_base(raw: &str, base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("//") {
        let base = base?;
        if !matches!(base.scheme(), "http" | "https") {
            return None;
        }
        return Url::parse(&format!("{}:{trimmed}", base.scheme())).ok();
    }
    match Url::parse(trimmed) {
        Ok(url) => Some(url),
        Err(url::ParseError::RelativeUrlWithoutBase) => base?.join(trimmed).ok(),
        Err(_) => None,
    }
}

/// Resolves `raw` against an optional `base` URL (supporting protocol-relative, absolute, and
/// relative references) and enforces strict public-URL SSRF validation via [`parse_public_url`].
#[must_use]
pub(crate) fn resolve_public_url(raw: &str, base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("//") {
        let base = base?;
        if !matches!(base.scheme(), "http" | "https") {
            return None;
        }
        return parse_public_url(&format!("{}:{trimmed}", base.scheme())).ok();
    }
    match Url::parse(trimmed) {
        Ok(_) => parse_public_url(trimmed).ok(),
        Err(url::ParseError::RelativeUrlWithoutBase) => {
            let joined = base?.join(trimmed).ok()?;
            parse_public_url(joined.as_str()).ok()
        }
        Err(_) => None,
    }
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

pub(crate) fn validate_public_host(host: &Host<&str>) -> std::result::Result<(), SsrfBlockedError> {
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

fn parse_syncable_item_url_inner(raw_url: &str) -> Option<(&str, Url)> {
    let trimmed = raw_url.trim();
    if trimmed.len() > MAX_SYNC_URL_LEN {
        return None;
    }
    let raw_host = extract_strict_http_raw_host(trimmed).ok()?;
    let parsed = Url::parse(trimmed).ok()?;
    if parsed.as_str().len() > MAX_SYNC_URL_LEN
        || !matches!(parsed.scheme(), "http" | "https")
        || parsed.host_str().is_none_or(str::is_empty)
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return None;
    }
    Some((raw_host, parsed))
}

/// Parses and validates an item URL eligible for peer sync, returning `(parsed_url, is_public)`
/// where `is_public` indicates whether the URL also passes public-internet SSRF validation.
#[must_use]
pub fn parse_syncable_item_url(raw_url: &str) -> Option<(Url, bool)> {
    let (raw_host, parsed) = parse_syncable_item_url_inner(raw_url)?;
    let is_strict_ipv4 =
        !matches!(parsed.host(), Some(Host::Ipv4(_))) || is_strict_decimal_ipv4(raw_host);
    let is_public = is_strict_ipv4 && validate_public_url(&parsed).is_ok();
    Some((parsed, is_public))
}

/// Returns `true` when `raw_url` is eligible for item sync across peers.
///
/// Requires a valid HTTP(S) URL within [`MAX_SYNC_URL_LEN`] bytes with a non-empty host and no
/// embedded credentials (without requiring a public-internet host).
#[must_use]
pub fn is_syncable_item_url(raw_url: &str) -> bool {
    parse_syncable_item_url_inner(raw_url).is_some()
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
/// Rejects empty keys, `localpdf://` / `localepub://` URIs, non-public feed/board URLs, oversized
/// URLs, embedded credentials, and malformed parser-differential URLs while preserving legacy bare
/// UUID keys.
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
                !is_local_document_url(key)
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
            None if is_local_document_url(key) => false,
            None if key.contains(':') || key.contains('/') => is_syncable_item_url(key),
            None => true,
        },
        "board" => match key.split_once('\0') {
            Some((adapter, source_key)) => {
                if adapter.trim().is_empty()
                    || is_local_document_url(adapter)
                    || source_key.trim().is_empty()
                    || source_key.contains('\0')
                    || is_local_document_url(source_key)
                {
                    false
                } else if looks_like_board_url_source_key(source_key) {
                    is_syncable_public_url(source_key)
                } else {
                    true
                }
            }
            None if key.contains(':') || key.contains('/') => is_syncable_public_url(key),
            None => !is_local_document_url(key),
        },
        "collection_entry" => key.split_once('\0').is_some_and(|(col, entry)| {
            !col.trim().is_empty()
                && !entry.trim().is_empty()
                && !entry.contains('\0')
                && !is_local_document_url(col)
                && !is_local_document_url(entry)
        }),
        _ => !is_local_document_url(key),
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

const fn nat64_well_known_embedded_ipv4(v6: Ipv6Addr) -> Option<Ipv4Addr> {
    match v6.octets() {
        [0x00, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, a, b, c, d] => {
            Some(Ipv4Addr::new(a, b, c, d))
        }
        _ => None,
    }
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

/// Returns `true` if a DNS-resolved `ip` for an already-validated public hostname is globally
/// routable.
///
/// Matches [`is_global_ip`] plus RFC 6052 Well-Known NAT64 (`64:ff9b::/96`) when the embedded
/// 32-bit IPv4 address is itself globally routable, so IPv4-only hosts work on IPv6-only/DNS64
/// mobile networks while keeping private/loopback/link-local embedded IPv4 targets and raw
/// `[64:ff9b::...]` URL literals blocked.
#[must_use]
pub const fn is_global_resolved_ip(ip: IpAddr) -> bool {
    if is_global_ip(ip) {
        return true;
    }
    match ip {
        IpAddr::V4(_) => false,
        IpAddr::V6(v6) => match nat64_well_known_embedded_ipv4(v6) {
            Some(v4) => is_global_ipv4(v4),
            None => false,
        },
    }
}

const fn is_disallowed_server_ipv4(v4: Ipv4Addr) -> bool {
    let [a, b, ..] = v4.octets();
    // Reject non-host/local/link-local/multicast/reserved ranges while allowing RFC 1918 LAN
    // (`10/8`, `172.16/12`, `192.168/16`), Tailscale CGNAT (`100.64/10`), and global IPs for
    // self-hosted Roche server endpoints.
    matches!((a, b), (0 | 127 | 224..=255, _) | (169, 254))
}

const fn is_disallowed_server_ipv6(v6: Ipv6Addr) -> bool {
    if v6.is_loopback() || v6.is_unspecified() || v6.is_multicast() {
        return true;
    }
    if let Some(v4) = v6.to_ipv4_mapped() {
        return is_disallowed_server_ipv4(v4);
    }
    let s = v6.segments();
    if s[0] == 0x0064 && s[1] == 0xff9b {
        // Allow only RFC 6052 Well-Known NAT64 (`64:ff9b::/96`) embedding a globally routable
        // IPv4 address (so public IPv4-only self-hosted servers work on IPv6-only/DNS64 mobile
        // networks). Block RFC 8215 Local-Use NAT64 (`64:ff9b:1::/48`) and non-global embedded
        // IPv4 targets.
        return match nat64_well_known_embedded_ipv4(v6) {
            Some(v4) => !is_global_ipv4(v4),
            None => true,
        };
    }
    // Reject link-local (`fe80::/10`), deprecated site-local (`fec0::/10`), deprecated
    // IPv4-compatible (`::/96`), SIIT (`::ffff:0:0:0/96`, RFC 2765), Teredo (`2001:0::/32`,
    // RFC 4380), and 6to4 (`2002::/16`, RFC 3056) while allowing ULA (`fc00::/7`) and global
    // IPv6 servers.
    (s[0] & 0xffc0) == 0xfe80
        || (s[0] & 0xffc0) == 0xfec0
        || matches!(s, [0, 0, 0, 0, 0 | 0xffff, 0, _, _])
        || (s[0] == 0x2001 && s[1] == 0x0000)
        || s[0] == 0x2002
}

/// Returns `true` when `ip` is disallowed as a resolved self-hosted Roche server endpoint address.
///
/// Rejects loopback, unspecified, link-local, deprecated site-local, multicast, reserved, `::/96`,
/// SIIT `::ffff:0:0:0/96`, local-use NAT64 `64:ff9b:1::/48`, NAT64 `64:ff9b::/96` embedding
/// non-global IPv4, Teredo `2001:0::/32`, 6to4 `2002::/16`, and IPv4-mapped disallowed IPv4
/// targets while permitting global, NAT64 `64:ff9b::/96` embedding global IPv4, RFC 1918 LAN,
/// Tailscale CGNAT, and IPv6 ULA server addresses.
#[must_use]
const fn is_disallowed_server_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_disallowed_server_ipv4(v4),
        IpAddr::V6(v6) => is_disallowed_server_ipv6(v6),
    }
}

#[must_use]
fn decode_ip_bytes(bytes: &[u8]) -> Option<IpAddr> {
    match bytes {
        [a, b, c, d] => Some(IpAddr::V4(Ipv4Addr::new(*a, *b, *c, *d))),
        slice => <[u8; 16]>::try_from(slice).ok().map(|v6| IpAddr::V6(Ipv6Addr::from(v6))),
    }
}

/// Returns `true` when raw 4-byte IPv4 or 16-byte IPv6 octets represent a globally routable public
/// IP address (returns `false` for unrecognized address byte lengths).
#[must_use]
pub fn is_global_ip_bytes(bytes: &[u8]) -> bool {
    decode_ip_bytes(bytes).is_some_and(is_global_ip)
}

/// Returns `true` when raw IP octets represent a globally routable DNS-resolved IP address.
///
/// Matches [`is_global_ip_bytes`] plus RFC 6052 `64:ff9b::/96` NAT64 addresses whose embedded
/// IPv4 address is globally routable.
#[must_use]
pub fn is_global_resolved_ip_bytes(bytes: &[u8]) -> bool {
    decode_ip_bytes(bytes).is_some_and(is_global_resolved_ip)
}

/// Returns `true` when raw 4-byte IPv4 or 16-byte IPv6 octets represent a disallowed server
/// endpoint address (or an unrecognized address byte length).
#[must_use]
pub fn is_disallowed_server_ip_bytes(bytes: &[u8]) -> bool {
    decode_ip_bytes(bytes).is_none_or(is_disallowed_server_ip)
}

/// Trims trailing sentence punctuation and unmatched closing delimiters (`)`, `]`, `}`) from a
/// plain-text URL slice in strictly linear `O(N)` time while preserving balanced delimiters
/// inside paths (e.g. Wikipedia URLs like `https://en.wikipedia.org/wiki/Rust_(lang)`).
#[must_use]
pub(crate) fn trim_trailing_url_punctuation(raw: &str) -> &str {
    // Pre-compute excess unmatched closing delimiters in one O(N) pass so stripping trailing
    // `)` / `]` / `}` runs in O(N) total time (open delimiters are never stripped from the right).
    let mut excess_paren: isize = 0;
    let mut excess_bracket: isize = 0;
    let mut excess_brace: isize = 0;
    for &b in raw.as_bytes() {
        match b {
            b'(' => excess_paren -= 1,
            b')' => excess_paren += 1,
            b'[' => excess_bracket -= 1,
            b']' => excess_bracket += 1,
            b'{' => excess_brace -= 1,
            b'}' => excess_brace += 1,
            _ => {}
        }
    }

    let mut end = raw.len();
    while end > 0 {
        let ch = raw[..end].chars().next_back().unwrap_or(' ');
        let should_strip = match ch {
            '.' | ',' | ';' | ':' | '!' | '?' | '\'' | '"' | '>' | '\u{201D}' | '\u{2019}' => true,
            ')' if excess_paren > 0 => {
                excess_paren -= 1;
                true
            }
            ']' if excess_bracket > 0 => {
                excess_bracket -= 1;
                true
            }
            '}' if excess_brace > 0 => {
                excess_brace -= 1;
                true
            }
            _ => false,
        };
        if should_strip {
            end -= ch.len_utf8();
        } else {
            break;
        }
    }
    &raw[..end]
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
    let trimmed = host.trim_end_matches('.');
    if trimmed.is_empty() {
        return None;
    }
    let stripped = crate::document_meta::strip_prefix_ignore_ascii_case(trimmed, "www.")
        .filter(|rest| rest.contains('.'))
        .unwrap_or(trimmed);
    Some(stripped.to_ascii_lowercase())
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

        assert!(is_local_epub_url("localepub://book-1"));
        assert!(is_local_epub_url("  LOCALEPUB://book-2.epub  "));
        assert!(!is_local_epub_url("localepub:/book-1"));
        assert!(!is_local_epub_url("https://example.com/localepub://book"));
        assert!(!is_local_epub_url(""));
        assert!(is_local_document_url("localpdf://doc-1"));
        assert!(is_local_document_url("localepub://book-1"));
        assert!(!is_local_document_url("https://example.com/book.epub"));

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
        assert!(!is_syncable_public_url("localepub://book-1"));
        assert!(!is_syncable_item_url("localepub://book-1"));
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
        assert!(!is_syncable_tombstone("feed", "localepub://book-1"));
        assert!(!is_syncable_tombstone("feed", &over_2049));
        assert!(!is_syncable_tombstone("feed", "http:example.com/feed.xml"));
        assert!(!is_syncable_tombstone("feed", "http:127.0.0.1"));
        assert!(!is_syncable_tombstone("feed", "https:user:pass@example.com"));

        assert!(is_syncable_tombstone("item", "manual\0https://example.com/post"));
        assert!(is_syncable_tombstone("item", "manual\0http://192.168.1.5/post"));
        assert!(!is_syncable_tombstone("item", "manual\0localpdf://doc-1"));
        assert!(!is_syncable_tombstone("item", "manual\0localepub://book-1"));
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
        assert!(!is_syncable_tombstone("item", "localepub://book-1"));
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
        assert!(!is_syncable_tombstone("board", "localepub://doc\0top"));
        assert!(!is_syncable_tombstone("board", "localepub://board"));

        assert!(is_syncable_tombstone("collection_entry", "col-1\0entry-1"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0entry-1\0extra"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0localpdf://doc-1"));
        assert!(!is_syncable_tombstone("collection_entry", "localpdf://col\0entry-1"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0localepub://book-1"));
        assert!(!is_syncable_tombstone("collection_entry", "localepub://col\0entry-1"));
        assert!(!is_syncable_tombstone("collection_entry", "col-1\0   "));
        assert!(!is_syncable_tombstone("collection_entry", "col-1-no-sep"));

        assert!(is_syncable_tombstone("entry", "550e8400-e29b-41d4-a716-446655440000"));
        assert!(!is_syncable_tombstone("entry", "localpdf://doc-1"));
        assert!(!is_syncable_tombstone("entry", "localepub://book-1"));
        assert!(is_syncable_tombstone("tag", "rust"));
        assert!(!is_syncable_tombstone("tag", "LOCALPDF://tag"));
        assert!(!is_syncable_tombstone("tag", "LOCALEPUB://tag"));
    }

    #[test]
    fn test_is_disallowed_server_ip_permits_lan_tailscale_and_global_while_blocking_special() {
        // Allowed self-hosted server targets: global, RFC 1918 LAN, Tailscale CGNAT/ULA
        for allowed in [
            "93.184.216.34",
            "10.0.0.5",
            "172.16.1.1",
            "192.168.1.50",
            "100.64.0.1",
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
            "fc00::1",
            "fd7a:115c:a1e0::1",
            "::ffff:192.168.1.50",
            "::ffff:93.184.216.34",
            "64:ff9b::93.184.216.34",
        ] {
            let ip: IpAddr = allowed.parse().expect("valid test ip");
            assert!(!is_disallowed_server_ip(ip), "expected allowed server IP: {allowed}");
            let bytes = match ip {
                IpAddr::V4(v4) => v4.octets().to_vec(),
                IpAddr::V6(v6) => v6.octets().to_vec(),
            };
            assert!(
                !is_disallowed_server_ip_bytes(&bytes),
                "expected allowed server IP bytes: {allowed}"
            );
        }

        // Disallowed: 0/8, 127/8, 169.254/16, 224+, ::, ::1, fe80::/10, ff00::/8, ::/96, SIIT, mapped bad
        for blocked in [
            "0.0.0.0",
            "0.1.2.3",
            "127.0.0.1",
            "169.254.169.254",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
            "::",
            "::1",
            "::192.168.1.1",
            "::ffff:0:192.168.1.1",
            "::ffff:127.0.0.1",
            "::ffff:169.254.169.254",
            "fe80::1",
            "febf::1",
            "fec0::1",
            "feff::1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::192.0.2.1",
            "64:ff9b::10.0.0.1",
            "64:ff9b:1::127.0.0.1",
            "64:ff9b:1::169.254.169.254",
            "64:ff9b:1::93.184.216.34",
            "2001:0::1",
            "2001:0:ffff::1",
            "2002::1",
            "2002:7f00:1::1",
            "ff02::1",
        ] {
            let ip: IpAddr = blocked.parse().expect("valid test ip");
            assert!(is_disallowed_server_ip(ip), "expected blocked server IP: {blocked}");
            let bytes = match ip {
                IpAddr::V4(v4) => v4.octets().to_vec(),
                IpAddr::V6(v6) => v6.octets().to_vec(),
            };
            assert!(
                is_disallowed_server_ip_bytes(&bytes),
                "expected blocked server IP bytes: {blocked}"
            );
        }

        assert!(is_disallowed_server_ip_bytes(&[]));
        assert!(is_disallowed_server_ip_bytes(&[1, 2, 3]));
    }

    #[test]
    fn test_parse_syncable_item_url_distinguishes_public_private_non_canonical_and_rejected() {
        // Public HTTP(S) URLs and strict decimal public IPv4 -> Some((_, true)).
        for public_url in [
            "https://example.com/post?a=1",
            "  http://example.org:8080/article  ",
            "https://93.184.216.34/post",
            "https://[2606:4700:4700::1111]/post",
        ] {
            let (parsed, is_public) =
                parse_syncable_item_url(public_url).expect("expected syncable public URL");
            assert!(is_public, "expected public=true for {public_url} (parsed={parsed})");
        }

        // Private, loopback, Tailnet, disallowed-port, and non-canonical IPv4 literals ->
        // still syncable as item URLs (matching `is_syncable_item_url`), but `is_public == false`.
        for non_public_url in [
            "http://127.0.0.1:8080/article",
            "http://192.168.1.50/note",
            "https://roche.tail1234.ts.net/item",
            "https://roche.local/doc",
            "https://example.com:9000/custom-port",
            "https://0x5db8d822/post",
            "https://0177.0.0.1/post",
        ] {
            let (parsed, is_public) =
                parse_syncable_item_url(non_public_url).expect("expected syncable non-public URL");
            assert!(!is_public, "expected public=false for {non_public_url} (parsed={parsed})");
        }

        // Non-HTTP(S), `localpdf://`, embedded credentials, control chars, and > MAX_SYNC_URL_LEN
        // (both raw and after percent-encoding) -> None.
        let over_raw = format!("https://example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        // Raw length == MAX_SYNC_URL_LEN, but space encodes to `%20` pushing parsed length over cap.
        let prefix = "https://example.com/";
        let over_encoded = format!("{prefix}{} x", "a".repeat(MAX_SYNC_URL_LEN - prefix.len() - 2));
        assert_eq!(over_encoded.len(), MAX_SYNC_URL_LEN);

        for rejected in [
            "",
            "localpdf://doc-1",
            "LOCALPDF://doc-2",
            "javascript:alert(1)",
            "https://user:pass@example.com/secret",
            "https://example.com/line\nbreak",
            "https://example.com/tab\there",
            over_raw.as_str(),
            over_encoded.as_str(),
        ] {
            assert!(
                parse_syncable_item_url(rejected).is_none(),
                "expected None for rejected URL: {rejected:?}"
            );
        }
    }

    #[test]
    fn test_trim_trailing_url_punctuation_handles_delimiters_quotes_and_nesting() {
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/post."),
            "https://example.com/post"
        );
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/post\u{201D}"),
            "https://example.com/post"
        );
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/post\u{2019},"),
            "https://example.com/post"
        );
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/post})]."),
            "https://example.com/post"
        );
        // Balanced delimiters inside path are preserved; extra outer closers are stripped.
        assert_eq!(
            trim_trailing_url_punctuation(
                "https://en.wikipedia.org/wiki/Rust_(programming_language)"
            ),
            "https://en.wikipedia.org/wiki/Rust_(programming_language)"
        );
        assert_eq!(
            trim_trailing_url_punctuation(
                "https://en.wikipedia.org/wiki/Rust_(programming_language))."
            ),
            "https://en.wikipedia.org/wiki/Rust_(programming_language)"
        );
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/a[1]{2}(3)]})"),
            "https://example.com/a[1]{2}(3)"
        );
        assert_eq!(
            trim_trailing_url_punctuation("https://example.com/a(b(c)))]"),
            "https://example.com/a(b(c))"
        );
    }

    #[test]
    fn test_resolve_public_url_rejects_internal_and_non_http() {
        let base = Url::parse("https://example.org/posts/").expect("valid base");
        assert_eq!(
            resolve_public_url("/about", Some(&base)).as_ref().map(Url::as_str),
            Some("https://example.org/about")
        );
        assert!(resolve_public_url("https://roche.local/doc", None).is_none());
        assert!(resolve_public_url("https://ROCHE.LOCAL./doc", None).is_none());
        assert!(resolve_public_url("https://sub.roche.local/doc", None).is_none());
        assert!(resolve_public_url("https://sub.roche.local:443/doc", None).is_none());
        assert!(resolve_public_url("https://roche.local:8443/doc", None).is_none());
        assert!(resolve_public_url("//roche.local/doc", Some(&base)).is_none());
        let local_base = Url::parse("https://roche.local/").expect("valid local base");
        assert!(resolve_public_url("/about", Some(&local_base)).is_none());
        assert!(resolve_public_url("http://127.0.0.1/doc", None).is_none());
        assert!(resolve_public_url("javascript:alert(1)", None).is_none());
    }

    #[test]
    fn test_is_global_ip_bytes() {
        assert!(is_global_ip_bytes(&[93, 184, 216, 34]));
        assert!(!is_global_ip_bytes(&[127, 0, 0, 1]));
        assert!(!is_global_ip_bytes(&[10, 0, 0, 1]));
        assert!(is_global_ip_bytes(&Ipv6Addr::new(0x2606, 0x4700, 0, 0, 0, 0, 0, 1).octets()));
        assert!(!is_global_ip_bytes(&Ipv6Addr::LOCALHOST.octets()));
        assert!(!is_global_ip_bytes(&[1, 2, 3]));
        assert!(!is_global_ip_bytes(&[]));
    }

    #[test]
    fn test_is_global_resolved_ip_allows_nat64_public_ipv4_and_blocks_private_nat64() {
        // Well-known NAT64 (64:ff9b::/96) embedding public IPv4 is allowed for DNS resolution,
        // while strict `is_global_ip` still rejects raw NAT64 literals.
        for allowed in ["64:ff9b::93.184.216.34", "64:ff9b::1.2.3.4", "64:ff9b::3.226.15.8"] {
            let ip: IpAddr = allowed.parse().expect("valid test ip");
            assert!(!is_global_ip(ip), "raw URL literal must remain blocked: {allowed}");
            assert!(is_global_resolved_ip(ip), "DNS NAT64 public IPv4 should pass: {allowed}");
            let IpAddr::V6(v6) = ip else { unreachable!() };
            assert!(is_global_resolved_ip_bytes(&v6.octets()));
        }

        // Well-known NAT64 embedding non-global IPv4 and local-use NAT64 (64:ff9b:1::/48)
        // must remain strictly blocked even for DNS resolution.
        for blocked in [
            "64:ff9b::0.0.0.0",
            "64:ff9b::10.0.0.1",
            "64:ff9b::100.64.0.1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::169.254.169.254",
            "64:ff9b::172.16.0.1",
            "64:ff9b::192.0.2.1",
            "64:ff9b::192.168.1.1",
            "64:ff9b::224.0.0.1",
            "64:ff9b:1::93.184.216.34",
            "64:ff9b:0:1::93.184.216.34",
            "64:ff9b:ffff:ffff::93.184.216.34",
        ] {
            let ip: IpAddr = blocked.parse().expect("valid test ip");
            assert!(!is_global_resolved_ip(ip), "unsafe NAT64 must remain blocked: {blocked}");
            let IpAddr::V6(v6) = ip else { unreachable!() };
            assert!(!is_global_resolved_ip_bytes(&v6.octets()));
        }

        assert!(is_global_resolved_ip_bytes(&[93, 184, 216, 34]));
        assert!(!is_global_resolved_ip_bytes(&[127, 0, 0, 1]));
        assert!(!is_global_resolved_ip_bytes(&[]));
    }
}
