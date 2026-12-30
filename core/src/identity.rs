use std::collections::HashMap;
use std::sync::LazyLock;

use sha2::{Digest, Sha256};
use url::Url;

use crate::{
    media_urls::{canonical_arxiv_id_from_url, extract_youtube_video_id},
    url_guard::{clean_display_host, decode_percent_utf8},
};

const TRACKING_QUERY_KEYS: [&str; 28] = [
    "fbclid",
    "gclid",
    "dclid",
    "gbraid",
    "wbraid",
    "msclkid",
    "yclid",
    "twclid",
    "ttclid",
    "li_fat_id",
    "mc_cid",
    "mc_eid",
    "_hsenc",
    "_hsmi",
    "hsctatracking",
    "mkt_tok",
    "vero_id",
    "oly_enc_id",
    "oly_anon_id",
    "ck_subscriber_id",
    "igshid",
    "si",
    "ref_src",
    "ref_url",
    "guccounter",
    "guce_referrer",
    "guce_referrer_sig",
    "spm",
];

const TRACKING_REF_VALUES: [&str; 18] = [
    "rss",
    "feed",
    "hn",
    "hackernews",
    "hacker-news",
    "ycombinator",
    "newsletter",
    "email",
    "twitter",
    "x",
    "reddit",
    "lobsters",
    "producthunt",
    "substack",
    "dailydev",
    "homepage",
    "home",
    "blog",
];

/// Formats 16 UUID bytes into canonical lowercase hyphenated RFC 4122 representation (`8-4-4-4-12`).
fn format_uuid_bytes(bytes: [u8; 16]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(36);
    for (idx, b) in bytes.into_iter().enumerate() {
        if matches!(idx, 4 | 6 | 8 | 10) {
            out.push('-');
        }
        out.push(HEX[usize::from(b >> 4)] as char);
        out.push(HEX[usize::from(b & 0x0f)] as char);
    }
    out
}

/// Generates a deterministic RFC 4122 v5-shaped UUID from `(kind, natural_key)` using SHA-256
/// so every peer (Rust, Android, CLI, Web) derives the exact same UUID for the same entity.
#[must_use]
pub fn deterministic_entity_uuid(kind: &str, natural_key: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(b"roche:entity:v1:");
    hasher.update(kind.as_bytes());
    hasher.update(b":");
    hasher.update(natural_key.as_bytes());
    let digest = hasher.finalize();
    let mut bytes = [0u8; 16];
    bytes.copy_from_slice(&digest[..16]);
    bytes[6] = (bytes[6] & 0x0f) | 0x50;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format_uuid_bytes(bytes)
}

#[must_use]
pub fn canonicalize_sync_url(raw: &str) -> String {
    let trimmed = raw.trim();
    Url::parse(trimmed).map_or_else(|_| trimmed.to_ascii_lowercase(), String::from)
}

fn is_tracking_query_param(raw_key: &str, raw_value: Option<&str>) -> bool {
    let key_lower = decode_percent_utf8(raw_key).trim().to_ascii_lowercase();
    if key_lower.is_empty() {
        return false;
    }
    if key_lower.starts_with("utm_") || TRACKING_QUERY_KEYS.contains(&key_lower.as_str()) {
        return true;
    }
    if key_lower == "ref" {
        let val_lower = raw_value.map(|v| decode_percent_utf8(v).trim().to_ascii_lowercase());
        return match val_lower.as_deref() {
            None | Some("") => true,
            Some(v) => {
                TRACKING_REF_VALUES.contains(&v)
                    || v.starts_with("hn")
                    || v.starts_with("rss")
                    || v.starts_with("feed")
            }
        };
    }
    false
}

fn canonical_arxiv_match_key(parsed: &Url) -> Option<String> {
    let versionless = canonical_arxiv_id_from_url(parsed, true)?;
    Some(format!("https://arxiv.org/abs/{versionless}"))
}

/// Computes a loose canonical HTTP(S) match key for linking equivalent URLs across feeds, boards,
/// and saved entries without altering sync identity (`canonicalize_sync_url`).
///
/// Normalizes scheme (`http` -> `https`), strips trailing dot and leading `www.`, drops default
/// HTTP(S) ports, strips fragments and trailing slashes on non-root paths, filters common tracking
/// query parameters, sorts remaining query parameters, and collapses arXiv (`/abs/`, `/pdf/`,
/// `/html/`, version suffixes) and `YouTube` (`youtu.be`, `m.youtube.com`, `/shorts/`, `/embed/`)
/// variants to a single canonical key.
#[must_use]
pub fn canonicalize_url_match_key(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return None;
    }
    if parsed.host_str().is_none_or(|h| h.trim_end_matches('.').is_empty()) {
        return None;
    }

    if let Some(arxiv_key) = canonical_arxiv_match_key(&parsed) {
        return Some(arxiv_key);
    }
    if let Some(video_id) = extract_youtube_video_id(&parsed) {
        return Some(format!("https://youtube.com/watch?v={video_id}"));
    }

    let host = clean_display_host(parsed.host_str()?)?;
    let port_part = match parsed.port() {
        Some(port) if port != 80 && port != 443 => format!(":{port}"),
        _ => String::new(),
    };
    let raw_path = parsed.path();
    let trimmed_path = raw_path.trim_end_matches('/');
    let norm_path = if trimmed_path.is_empty() { "/" } else { trimmed_path };

    let mut out = String::with_capacity(
        "https://".len() + host.len() + port_part.len() + norm_path.len() + 32,
    );
    out.push_str("https://");
    out.push_str(&host);
    out.push_str(&port_part);
    out.push_str(norm_path);
    append_sorted_filtered_query(&mut out, parsed.query(), |k, v| !is_tracking_query_param(k, v));
    Some(out)
}

/// Appends `?k=v&...` to `out` for all non-empty query segments accepted by `keep`, sorted
/// lexicographically by `(key, value)`.
pub(crate) fn append_sorted_filtered_query(
    out: &mut String,
    query: Option<&str>,
    mut keep: impl FnMut(&str, Option<&str>) -> bool,
) {
    let Some(q) = query else {
        return;
    };
    let mut kept_params: Vec<(&str, Option<&str>)> = q
        .split('&')
        .filter(|seg| !seg.is_empty())
        .filter_map(|seg| {
            let (k, v) = match seg.split_once('=') {
                Some((k, v)) => (k, Some(v)),
                None => (seg, None),
            };
            keep(k, v).then_some((k, v))
        })
        .collect();
    if kept_params.is_empty() {
        return;
    }
    kept_params.sort_unstable();
    out.push('?');
    for (idx, (k, v)) in kept_params.into_iter().enumerate() {
        if idx > 0 {
            out.push('&');
        }
        out.push_str(k);
        if let Some(val) = v {
            out.push('=');
            out.push_str(val);
        }
    }
}

#[must_use]
pub fn feed_natural_key(url: &str) -> String {
    canonicalize_sync_url(url)
}

#[must_use]
pub fn item_natural_key(feed_url: Option<&str>, item_url: &str) -> String {
    let canon_item = canonicalize_sync_url(item_url);
    feed_url.map(str::trim).filter(|s| !s.is_empty()).map_or_else(
        || format!("manual\0{canon_item}"),
        |f_url| format!("{}\0{canon_item}", canonicalize_sync_url(f_url)),
    )
}

/// Parsed representation of an item tombstone `natural_key` (`"<feed_url>\0<item_url>"` or
/// `"manual\0<item_url>"`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedItemTombstoneKey {
    /// Canonicalized feed URL (`None` for `"manual\0..."` tombstones).
    pub feed_url: Option<String>,
    /// Canonicalized item URL (everything after the first `\0`).
    pub item_url: String,
    /// Whether the raw item suffix after the first `\0` was non-empty.
    pub has_non_empty_item: bool,
    /// Canonicalized `item_natural_key(feed_url, item_url)`.
    pub canonical_key: String,
    /// Deterministic item UUID when the key has an exact two-part `<prefix>\0<item>` shape
    /// (i.e. no extra `\0` bytes in the item portion).
    pub deterministic_id: Option<String>,
}

/// Parses an item tombstone `natural_key` (`"manual\0<url>"` or `"<feed_url>\0<url>"`) into its
/// canonical feed/item URLs, canonical key, and deterministic item UUID.
///
/// Returns `None` when `natural_key` does not contain a `\0` delimiter (e.g. legacy bare UUIDs).
#[must_use]
pub fn parse_item_tombstone_natural_key(natural_key: &str) -> Option<ParsedItemTombstoneKey> {
    let (feed_part, raw_item) = natural_key.split_once('\0')?;
    let feed_url = (feed_part != "manual").then(|| canonicalize_sync_url(feed_part));
    let item_url = canonicalize_sync_url(raw_item);
    let canonical_key = feed_url
        .as_deref()
        .filter(|s| !s.is_empty())
        .map_or_else(|| format!("manual\0{item_url}"), |f| format!("{f}\0{item_url}"));
    let deterministic_id =
        (!raw_item.contains('\0')).then(|| deterministic_entity_uuid("item", &canonical_key));
    Some(ParsedItemTombstoneKey {
        feed_url,
        item_url,
        has_non_empty_item: !raw_item.is_empty(),
        canonical_key,
        deterministic_id,
    })
}

#[must_use]
pub fn tag_natural_key(name: &str) -> String {
    name.trim().to_lowercase()
}

#[must_use]
pub fn deterministic_feed_id(url: &str) -> String {
    deterministic_entity_uuid("feed", &feed_natural_key(url))
}

#[must_use]
pub fn board_natural_key(adapter_type: &str, source_key: &str) -> String {
    format!(
        "{}\0{}",
        adapter_type.trim().to_ascii_lowercase(),
        source_key.trim().to_ascii_lowercase()
    )
}

#[must_use]
pub fn deterministic_board_id(adapter_type: &str, source_key: &str) -> String {
    deterministic_entity_uuid("board", &board_natural_key(adapter_type, source_key))
}

#[must_use]
pub fn deterministic_item_id(feed_url: Option<&str>, item_url: &str) -> String {
    deterministic_entity_uuid("item", &item_natural_key(feed_url, item_url))
}

#[must_use]
pub fn deterministic_feed_guid_item_id(feed_url: &str, guid: &str) -> String {
    let key = format!("{}\0guid\0{}", canonicalize_sync_url(feed_url), guid.trim());
    deterministic_entity_uuid("item", &key)
}

pub const STARRED_COLLECTION_ID: &str = "533b1315-6e2e-57d3-ba85-dc88531c5a0b";
pub const UP_NEXT_COLLECTION_ID: &str = "3864ff37-5ed3-5256-9380-f85ff8054f1c";
pub const WANT_TO_READ_SLUG: &str = "want:read";
pub const WANT_TO_READ_TITLE: &str = "Queue";
pub const WANT_TO_READ_COLLECTION_ID: &str = "2ef71101-a716-5331-9515-cb7b5ce8b3c3";

#[must_use]
pub fn is_canonical_queue_id(id: &str) -> bool {
    id.trim().eq_ignore_ascii_case(WANT_TO_READ_COLLECTION_ID)
}

/// Legacy per-kind and verb-based `want:*` collection slugs that were collapsed into the single
/// canonical Queue collection (`WANT_TO_READ_COLLECTION_ID` / `"want:read"`).
pub const LEGACY_WANT_SLUGS: &[&str] = &[
    "want:videos",
    "want:movies",
    "want:tv",
    "want:artists",
    "want:albums",
    "want:songs",
    "want:books",
    "want:podcasts",
    "want:podcast_episodes",
    "want:games",
    "want:channels",
    "want:publications",
    "want:articles",
    "want:papers",
    "want:watch",
    "want:listen",
    "want:play",
    "want:read_books",
    "want:video",
    "want:movie",
    "want:book",
    "want:album",
    "want:game",
    "want:song",
    "want:podcast",
    "want:episode",
    "want:podcast_episode",
    "want:artist",
    "want:channel",
    "want:publication",
    "want:article",
    "want:paper",
];

static LEGACY_WANT_ID_TO_SLUG: LazyLock<HashMap<String, &'static str>> = LazyLock::new(|| {
    LEGACY_WANT_SLUGS.iter().map(|&slug| (deterministic_system_collection_id(slug), slug)).collect()
});

#[must_use]
pub fn legacy_want_slug_for_collection_id(id: &str) -> Option<&'static str> {
    let trimmed = id.trim();
    if let Some(&slug) = LEGACY_WANT_ID_TO_SLUG.get(trimmed) {
        return Some(slug);
    }
    if trimmed.bytes().any(|b| b.is_ascii_uppercase()) {
        return LEGACY_WANT_ID_TO_SLUG.get(&trimmed.to_ascii_lowercase()).copied();
    }
    None
}

#[must_use]
pub fn is_legacy_want_collection_id(id: &str) -> bool {
    legacy_want_slug_for_collection_id(id).is_some()
}

#[must_use]
pub fn canonicalize_legacy_want_collection_id(id: &str) -> &str {
    if is_canonical_queue_id(id) || is_legacy_want_collection_id(id) {
        WANT_TO_READ_COLLECTION_ID
    } else {
        id
    }
}

#[must_use]
pub fn is_protected_system_collection_id(id: &str) -> bool {
    let trimmed = id.trim();
    trimmed.eq_ignore_ascii_case(STARRED_COLLECTION_ID)
        || trimmed.eq_ignore_ascii_case(UP_NEXT_COLLECTION_ID)
        || trimmed.eq_ignore_ascii_case(WANT_TO_READ_COLLECTION_ID)
}

#[must_use]
pub fn deterministic_tag_id(name: &str) -> String {
    deterministic_entity_uuid("tag", &tag_natural_key(name))
}

#[must_use]
pub fn deterministic_system_collection_id(slug: &str) -> String {
    deterministic_entity_uuid("system_collection", &slug.trim().to_lowercase())
}

#[must_use]
pub fn deterministic_catalog_entry_id(kind: &str, scheme: &str, value: &str) -> String {
    let key = format!(
        "{}\0{}\0{}",
        kind.trim().to_lowercase(),
        scheme.trim().to_lowercase(),
        value.trim()
    );
    deterministic_entity_uuid("entry", &key)
}

#[must_use]
pub fn deterministic_title_entry_id(kind: &str, title: &str) -> String {
    let key = format!("{}\0{}", kind.trim().to_lowercase(), title.trim().to_lowercase());
    deterministic_entity_uuid("entry_title", &key)
}

/// `entry_identifiers.scheme` for feed-scoped item `<guid>` / `<id>` / `rdf:about` identity.
pub const SCHEME_FEED_GUID: &str = "feed_guid";
/// Maximum allowed byte length for a raw feed item `<guid>` / `<id>`.
pub(crate) const MAX_FEED_GUID_LEN: usize = 512;

/// Formats a canonical feed-scoped `<guid>` identifier value (`"{feed_id}:{guid}"`, preserving
/// case). Returns `None` when either input trims to empty or `raw_guid` exceeds 512 bytes.
#[must_use]
pub fn feed_guid_identifier_value(feed_id: &str, raw_guid: &str) -> Option<String> {
    let clean_feed = feed_id.trim();
    let clean_guid = raw_guid.trim();
    if clean_feed.is_empty() || clean_guid.is_empty() || clean_guid.len() > MAX_FEED_GUID_LEN {
        return None;
    }
    Some(format!("{clean_feed}:{clean_guid}"))
}

#[must_use]
pub fn deterministic_enclosure_media_id(entry_id: &str) -> String {
    format!("enclosure:{}", entry_id.trim())
}

#[must_use]
pub fn deterministic_video_enclosure_media_id(entry_id: &str) -> String {
    format!("enclosure:video:{}", entry_id.trim())
}

#[must_use]
pub fn deterministic_consumption_log_id(entry_id: &str, ts_millis: i64, status: &str) -> String {
    let key = format!("{}\0{ts_millis}\0{}", entry_id.trim(), status.trim().to_lowercase());
    deterministic_entity_uuid("consumption_log", &key)
}

/// Deterministic consumption-log UUID for automatic feed/parent completion so online peers
/// independently auto-logging the same finished item converge on a single Diary row.
#[must_use]
pub fn deterministic_auto_consumption_log_id(entry_id: &str) -> String {
    deterministic_entity_uuid("auto_consumption_log", entry_id.trim())
}

#[must_use]
pub fn canonical_ordering_json(ordering: &[Vec<String>]) -> String {
    let normalized: Vec<Vec<String>> = ordering
        .iter()
        .map(|group| {
            let mut sorted: Vec<String> = group.iter().map(|s| s.trim().to_owned()).collect();
            sorted.sort();
            sorted
        })
        .collect();
    serde_json::to_string(&normalized).unwrap_or_else(|_| "[]".to_owned())
}

#[must_use]
pub fn deterministic_comparison_id(
    scope_collection_id: Option<&str>,
    ts_millis: i64,
    ordering: &[Vec<String>],
) -> String {
    let scope_key =
        scope_collection_id.map(str::trim).filter(|s| !s.is_empty()).unwrap_or("global");
    let ord_json = canonical_ordering_json(ordering);
    deterministic_entity_uuid("comparison", &format!("{scope_key}\0{ts_millis}\0{ord_json}"))
}

#[must_use]
pub fn collection_entry_natural_key(collection_id: &str, entry_id: &str) -> String {
    format!("{}\0{}", collection_id.trim(), entry_id.trim())
}

/// Incremental SHA-256 hasher for canonical manual/want collection membership anti-entropy digests.
///
/// Expects `(collection_id, entry_id)` pairs streamed in UTF-8 binary order (`COLLATE BINARY`),
/// framing each pair with ASCII Unit Separator (`0x1F`) and LF (`\n`).
#[derive(Debug, Clone)]
pub struct CollectionMembershipsDigestHasher {
    hasher: Sha256,
}

impl Default for CollectionMembershipsDigestHasher {
    fn default() -> Self {
        Self::new()
    }
}

impl CollectionMembershipsDigestHasher {
    #[must_use]
    pub fn new() -> Self {
        Self { hasher: Sha256::new() }
    }

    pub fn update(&mut self, collection_id: &str, entry_id: &str) {
        self.hasher.update(collection_id.as_bytes());
        self.hasher.update([0x1F]);
        self.hasher.update(entry_id.as_bytes());
        self.hasher.update(*b"\n");
    }

    #[must_use]
    pub fn finalize(self) -> String {
        const HEX: &[u8; 16] = b"0123456789abcdef";
        let digest = self.hasher.finalize();
        let mut out = String::with_capacity(digest.len() * 2);
        for b in digest {
            out.push(HEX[usize::from(b >> 4)] as char);
            out.push(HEX[usize::from(b & 0x0f)] as char);
        }
        out
    }
}

/// Computes the canonical lowercase SHA-256 hex digest over `(collection_id, entry_id)` pairs
/// ordered in UTF-8 binary order, matching the server anti-entropy snapshot digest byte-for-byte.
#[cfg(test)]
#[must_use]
fn compute_collection_memberships_digest(pairs: &[(String, String)]) -> String {
    let mut hasher = CollectionMembershipsDigestHasher::new();
    for (collection_id, entry_id) in pairs {
        hasher.update(collection_id, entry_id);
    }
    hasher.finalize()
}

/// Canonicalizes `(collection_id, entry_id)` pairs by trimming whitespace, dropping blank entries,
/// sorting in UTF-8 byte order, and deduplicating before computing the SHA-256 hex digest.
#[must_use]
pub fn canonicalize_and_digest_memberships(pairs: &[(String, String)]) -> String {
    let mut clean: Vec<(&str, &str)> = pairs
        .iter()
        .filter_map(|(col_id, entry_id)| {
            let col = col_id.trim();
            let entry = entry_id.trim();
            (!col.is_empty() && !entry.is_empty()).then_some((col, entry))
        })
        .collect();
    clean.sort_unstable_by(|a, b| {
        a.0.as_bytes().cmp(b.0.as_bytes()).then_with(|| a.1.as_bytes().cmp(b.1.as_bytes()))
    });
    clean.dedup();
    let mut hasher = CollectionMembershipsDigestHasher::new();
    for (col_id, entry_id) in clean {
        hasher.update(col_id, entry_id);
    }
    hasher.finalize()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_canonicalize_sync_url_preserves_empty_segments_port_zero_and_ipv6() {
        assert_eq!(canonicalize_sync_url("https://example.com/a//b"), "https://example.com/a//b");
        assert_eq!(canonicalize_sync_url("https://example.com///"), "https://example.com///");
        assert_eq!(canonicalize_sync_url("https://example.com/a//.."), "https://example.com/a/");
        assert_eq!(canonicalize_sync_url("http://example.com:0/foo"), "http://example.com:0/foo");
        assert_eq!(canonicalize_sync_url("http://example.com:/foo"), "http://example.com/foo");
        assert_eq!(canonicalize_sync_url("http://[::1]:/foo"), "http://[::1]/foo");
        assert_eq!(
            canonicalize_sync_url("http://[2001:0db8:0000:0000:0000:0000:0000:0001]:80/a"),
            "http://[2001:db8::1]/a"
        );
        assert_eq!(
            canonicalize_sync_url("http://[2001:db8:0:1:1:1:1:1]/a"),
            "http://[2001:db8:0:1:1:1:1:1]/a"
        );
        assert_eq!(
            canonicalize_sync_url("http://[::ffff:192.0.2.128]/a"),
            "http://[::ffff:c000:280]/a"
        );
        assert_eq!(
            canonicalize_sync_url("http://[2001:0:0:1:0:0:2:3]/a"),
            "http://[2001::1:0:0:2:3]/a"
        );
        assert_eq!(
            canonicalize_sync_url("http://[2001:0:0:1:0:0:0:1]/a"),
            "http://[2001:0:0:1::1]/a"
        );
        assert_eq!(canonicalize_sync_url("http://[1:0:0:0:0:0:0:0]/a"), "http://[1::]/a");
        assert_eq!(
            canonicalize_sync_url("http://[1::2:3:4:5:6:7]/a"),
            "http://[1:0:2:3:4:5:6:7]/a"
        );
        // Malformed authorities with extra colons or invalid ports fall back untouched.
        for malformed in [
            "http://example.com::/foo",
            "http://example.com:6379:/foo",
            "http://example.com:80:80/foo",
            "http://2001:db8::/foo",
            "http://example.com:+80/foo",
            "http://example.com:-1/foo",
            "http://example.com:65536/foo",
            "http://[::1]:+80/foo",
        ] {
            assert_eq!(canonicalize_sync_url(malformed), malformed, "malformed={malformed}");
        }
    }

    #[test]
    fn test_canonicalize_url_match_key_normalizes_feed_and_board_variants() {
        // Scheme, www., trailing slash, tracking query params, fragment
        assert_eq!(
            canonicalize_url_match_key(
                "http://www.Example.com/2026/post/?utm_source=rss&utm_medium=feed&ref=hn#comments"
            )
            .as_deref(),
            Some("https://example.com/2026/post")
        );
        assert_eq!(
            canonicalize_url_match_key("https://example.com/2026/post").as_deref(),
            Some("https://example.com/2026/post")
        );
        assert_eq!(
            canonicalize_url_match_key("https://example.com").as_deref(),
            Some("https://example.com/")
        );
        assert_eq!(
            canonicalize_url_match_key("http://www.example.com:80/").as_deref(),
            Some("https://example.com/")
        );
        assert_eq!(
            canonicalize_url_match_key("https://www.com/page/").as_deref(),
            Some("https://www.com/page")
        );
        // Preserves non-default port, path case, and meaningful query params (sorted)
        assert_eq!(
            canonicalize_url_match_key(
                "http://example.com:8080/CasePath/?b=2&utm_campaign=x&a=1&fbclid=zzz"
            )
            .as_deref(),
            Some("https://example.com:8080/CasePath?a=1&b=2")
        );
        // Preserves non-tracking ref (e.g. git branch) while stripping referrer ref
        assert_eq!(
            canonicalize_url_match_key("https://github.com/org/repo?ref=main").as_deref(),
            Some("https://github.com/org/repo?ref=main")
        );
        assert_eq!(
            canonicalize_url_match_key("https://blog.example.com/post?ref=rss").as_deref(),
            Some("https://blog.example.com/post")
        );
        // Preserves HN item IDs so Ask HN posts never collide
        assert_eq!(
            canonicalize_url_match_key("https://news.ycombinator.com/item?id=42001").as_deref(),
            Some("https://news.ycombinator.com/item?id=42001")
        );
        // arXiv abs/pdf/html and version suffixes all collapse
        for arxiv in [
            "http://arxiv.org/abs/2301.07041v2",
            "https://arxiv.org/pdf/2301.07041v3.pdf",
            "https://arxiv.org/html/2301.07041v1/",
            "https://export.arxiv.org/abs/2301.07041",
        ] {
            assert_eq!(
                canonicalize_url_match_key(arxiv).as_deref(),
                Some("https://arxiv.org/abs/2301.07041"),
                "arxiv={arxiv}"
            );
        }
        // YouTube short/mobile/shorts/embed/timestamp variants all collapse
        for yt in [
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=abc&t=42",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ&feature=share",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
        ] {
            assert_eq!(
                canonicalize_url_match_key(yt).as_deref(),
                Some("https://youtube.com/watch?v=dQw4w9WgXcQ"),
                "yt={yt}"
            );
        }
        // Non-HTTP, localpdf, credentialed, or invalid URLs return None
        assert_eq!(canonicalize_url_match_key("localpdf://abc"), None);
        assert_eq!(canonicalize_url_match_key("https://user:pass@example.com/post"), None);
        assert_eq!(canonicalize_url_match_key("https://user:@example.com/post"), None);
        assert_eq!(canonicalize_url_match_key("https://:pass@example.com/post"), None);
        assert_eq!(canonicalize_url_match_key("not a url"), None);
        assert_eq!(canonicalize_url_match_key(""), None);
    }

    #[test]
    fn test_canonicalize_url_match_key_cross_stack_parity_edge_cases() {
        assert_eq!(
            canonicalize_url_match_key("https://@example.com/post").as_deref(),
            Some("https://example.com/post")
        );
        assert_eq!(
            canonicalize_url_match_key("https://:@example.com/post").as_deref(),
            Some("https://example.com/post")
        );
        assert_eq!(
            canonicalize_url_match_key("https://example.com:443/post").as_deref(),
            Some("https://example.com/post")
        );
        assert_eq!(
            canonicalize_url_match_key("http://example.com:0/post").as_deref(),
            Some("https://example.com:0/post")
        );
        assert_eq!(
            canonicalize_url_match_key("http://[2001:0db8::1]:80/post/").as_deref(),
            Some("https://[2001:db8::1]/post")
        );
        assert_eq!(
            canonicalize_url_match_key("https://arxiv.org/pdf/2301.07041V2.PDF").as_deref(),
            Some("https://arxiv.org/abs/2301.07041")
        );
        // Special-query percent-encoding parity (WHATWG: ' -> %27, []^`{|}\ stay raw)
        assert_eq!(
            canonicalize_url_match_key("https://example.com/search?q=a'b&f=[1]|{2}^`\\").as_deref(),
            Some("https://example.com/search?f=[1]|{2}^`\\&q=a%27b")
        );
        // YouTube edge cases: unencoded query/fragment chars, dot segments, multiple v=, double slash
        assert_eq!(
            canonicalize_url_match_key("https://youtu.be/dQw4w9WgXcQ?si=a|b#[frag]").as_deref(),
            Some("https://youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(
            canonicalize_url_match_key("https://www.youtube.com/a/../watch?v=dQw4w9WgXcQ&t=42")
                .as_deref(),
            Some("https://youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(
            canonicalize_url_match_key("https://www.youtube.com/watch?v=&v=dQw4w9WgXcQ").as_deref(),
            Some("https://youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(
            canonicalize_url_match_key("https://youtu.be//dQw4w9WgXcQ").as_deref(),
            Some("https://youtu.be//dQw4w9WgXcQ")
        );
        assert_eq!(
            canonicalize_url_match_key("https://www.youtube.com//shorts/dQw4w9WgXcQ").as_deref(),
            Some("https://youtube.com//shorts/dQw4w9WgXcQ")
        );
    }

    #[test]
    fn test_feed_guid_identifier_value_and_non_clickable_link() {
        assert_eq!(
            feed_guid_identifier_value(" feed-123 ", " Ep-ABC-42 ").as_deref(),
            Some("feed-123:Ep-ABC-42")
        );
        assert_eq!(feed_guid_identifier_value("", "ep-1"), None);
        assert_eq!(feed_guid_identifier_value("   ", "ep-1"), None);
        assert_eq!(feed_guid_identifier_value("feed-1", ""), None);
        assert_eq!(feed_guid_identifier_value("feed-1", "   "), None);
        assert_eq!(
            feed_guid_identifier_value("feed-1", &"g".repeat(MAX_FEED_GUID_LEN)).as_deref(),
            Some(format!("feed-1:{}", "g".repeat(MAX_FEED_GUID_LEN)).as_str())
        );
        assert_eq!(feed_guid_identifier_value("feed-1", &"g".repeat(MAX_FEED_GUID_LEN + 1)), None);
        assert!(
            crate::external_links::external_identifier_url(
                SCHEME_FEED_GUID,
                "feed-1:https://example.com/ep1"
            )
            .is_none()
        );
        assert_eq!(deterministic_video_enclosure_media_id("entry-1"), "enclosure:video:entry-1");
        assert_eq!(
            compute_collection_memberships_digest(&[]),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        let d = compute_collection_memberships_digest(&[
            ("col-a".to_owned(), "entry-1".to_owned()),
            ("col-b".to_owned(), "entry-2".to_owned()),
        ]);
        assert_eq!(d.len(), 64);
    }

    #[test]
    fn test_format_uuid_bytes_and_deterministic_uuids() {
        assert_eq!(
            format_uuid_bytes([
                0x01, 0x23, 0x45, 0x67, 0x89, 0xab, 0xcd, 0xef, 0xfe, 0xdc, 0xba, 0x98, 0x76, 0x54,
                0x32, 0x10,
            ]),
            "01234567-89ab-cdef-fedc-ba9876543210"
        );
        assert_eq!(format_uuid_bytes([0x00; 16]), "00000000-0000-0000-0000-000000000000");
        assert_eq!(format_uuid_bytes([0xff; 16]), "ffffffff-ffff-ffff-ffff-ffffffffffff");
        assert_eq!(deterministic_system_collection_id("starred"), STARRED_COLLECTION_ID);
        assert_eq!(deterministic_system_collection_id("up_next"), UP_NEXT_COLLECTION_ID);
        assert_eq!(
            deterministic_system_collection_id(WANT_TO_READ_SLUG),
            WANT_TO_READ_COLLECTION_ID
        );
        assert_eq!(WANT_TO_READ_TITLE, "Queue");
        assert!(is_canonical_queue_id(WANT_TO_READ_COLLECTION_ID));
        assert!(is_canonical_queue_id(&WANT_TO_READ_COLLECTION_ID.to_ascii_uppercase()));
        assert!(is_protected_system_collection_id(&STARRED_COLLECTION_ID.to_ascii_uppercase()));
        assert!(!is_legacy_want_collection_id(WANT_TO_READ_COLLECTION_ID));
        assert_eq!(
            canonicalize_legacy_want_collection_id(
                &WANT_TO_READ_COLLECTION_ID.to_ascii_uppercase()
            ),
            WANT_TO_READ_COLLECTION_ID
        );
        for &slug in LEGACY_WANT_SLUGS {
            let legacy_id = deterministic_system_collection_id(slug);
            assert_ne!(legacy_id, WANT_TO_READ_COLLECTION_ID);
            assert!(is_legacy_want_collection_id(&legacy_id), "missing legacy slug {slug}");
            assert!(is_legacy_want_collection_id(&legacy_id.to_ascii_uppercase()));
            assert_eq!(legacy_want_slug_for_collection_id(&legacy_id), Some(slug));
            assert_eq!(
                canonicalize_legacy_want_collection_id(&legacy_id),
                WANT_TO_READ_COLLECTION_ID
            );
        }
        assert!(!is_legacy_want_collection_id(STARRED_COLLECTION_ID));
        assert_eq!(canonicalize_legacy_want_collection_id("custom-list-id"), "custom-list-id");
    }

    #[test]
    fn test_canonicalize_and_digest_memberships_utf8_order_trim_and_dedup() {
        assert_eq!(
            canonicalize_and_digest_memberships(&[]),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            canonicalize_and_digest_memberships(&[
                ("  ".to_owned(), "entry-1".to_owned()),
                ("col-a".to_owned(), String::new()),
            ]),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );

        let messy = vec![
            ("  col-b ".to_owned(), " entry-3 ".to_owned()),
            ("col-a".to_owned(), "entry-2".to_owned()),
            (" col-a ".to_owned(), " entry-1 ".to_owned()),
            ("col-a".to_owned(), "entry-2".to_owned()),
            (String::new(), "ignored".to_owned()),
        ];
        assert_eq!(
            canonicalize_and_digest_memberships(&messy),
            "ef8a21591a30d190f2fe54f0fb20ced13da3b0a9bf8eb4fbfd8a2a6e08e50b4a"
        );

        // UTF-8 byte order puts U+E000 (0xEE 0x80 0x80) BEFORE U+10000 (0xF0 0x90 0x80 0x80),
        // opposite to UTF-16 code unit order (0xE000 > 0xD800).
        let utf8_ordered = compute_collection_memberships_digest(&[
            ("col-\u{E000}".to_owned(), "entry-pua".to_owned()),
            ("col-\u{10000}".to_owned(), "entry-astral".to_owned()),
        ]);
        let utf16_ordered = compute_collection_memberships_digest(&[
            ("col-\u{10000}".to_owned(), "entry-astral".to_owned()),
            ("col-\u{E000}".to_owned(), "entry-pua".to_owned()),
        ]);
        assert_ne!(utf8_ordered, utf16_ordered);
        assert_eq!(
            canonicalize_and_digest_memberships(&[
                ("col-\u{10000}".to_owned(), "entry-astral".to_owned()),
                ("col-\u{E000}".to_owned(), "entry-pua".to_owned()),
            ]),
            utf8_ordered
        );

        let mut streaming = CollectionMembershipsDigestHasher::default();
        streaming.update("col-\u{E000}", "entry-pua");
        streaming.update("col-\u{10000}", "entry-astral");
        assert_eq!(streaming.finalize(), utf8_ordered);
    }

    #[test]
    fn test_parse_item_tombstone_natural_key_covers_manual_feed_edge_cases_and_legacy_uuids() {
        let manual = parse_item_tombstone_natural_key("manual\0HTTPS://Example.COM:443/post")
            .expect("manual key parses");
        assert_eq!(manual.feed_url, None);
        assert_eq!(manual.item_url, "https://example.com/post");
        assert!(manual.has_non_empty_item);
        assert_eq!(manual.canonical_key, "manual\0https://example.com/post");
        assert_eq!(
            manual.deterministic_id.as_deref(),
            Some(deterministic_item_id(None, "https://example.com/post").as_str())
        );

        let feed = parse_item_tombstone_natural_key(
            "HTTPS://Feed.Example.COM:443/rss.xml\0HTTPS://Example.COM/a/../b",
        )
        .expect("feed key parses");
        assert_eq!(feed.feed_url.as_deref(), Some("https://feed.example.com/rss.xml"));
        assert_eq!(feed.item_url, "https://example.com/b");
        assert!(feed.has_non_empty_item);
        assert_eq!(feed.canonical_key, "https://feed.example.com/rss.xml\0https://example.com/b");
        assert_eq!(
            feed.deterministic_id.as_deref(),
            Some(
                deterministic_item_id(
                    Some("https://feed.example.com/rss.xml"),
                    "https://example.com/b",
                )
                .as_str()
            )
        );

        let empty_item =
            parse_item_tombstone_natural_key("manual\0").expect("trailing NUL key parses");
        assert_eq!(empty_item.feed_url, None);
        assert_eq!(empty_item.item_url, "");
        assert!(!empty_item.has_non_empty_item);
        assert_eq!(empty_item.canonical_key, "manual\0");
        assert_eq!(
            empty_item.deterministic_id.as_deref(),
            Some(deterministic_item_id(None, "").as_str())
        );

        let blank_item =
            parse_item_tombstone_natural_key("manual\0   ").expect("blank suffix key parses");
        assert_eq!(blank_item.feed_url, None);
        assert_eq!(blank_item.item_url, "");
        assert!(blank_item.has_non_empty_item);
        assert_eq!(blank_item.canonical_key, "manual\0");
        assert_eq!(blank_item.deterministic_id, empty_item.deterministic_id);

        let empty_feed = parse_item_tombstone_natural_key("\0https://example.com/empty-feed")
            .expect("empty feed key parses");
        assert_eq!(empty_feed.feed_url.as_deref(), Some(""));
        assert_eq!(empty_feed.item_url, "https://example.com/empty-feed");
        assert!(empty_feed.has_non_empty_item);
        assert_eq!(empty_feed.canonical_key, "manual\0https://example.com/empty-feed");
        assert_eq!(
            empty_feed.deterministic_id.as_deref(),
            Some(deterministic_item_id(None, "https://example.com/empty-feed").as_str())
        );

        let embedded_nul = parse_item_tombstone_natural_key(
            "https://feed.example.com/rss\0https://example.com/extra\0tail",
        )
        .expect("embedded NUL key parses");
        assert_eq!(embedded_nul.feed_url.as_deref(), Some("https://feed.example.com/rss"));
        assert_eq!(embedded_nul.item_url, "https://example.com/extra%00tail");
        assert!(embedded_nul.has_non_empty_item);
        assert_eq!(embedded_nul.deterministic_id, None);

        assert_eq!(parse_item_tombstone_natural_key("550e8400-e29b-41d4-a716-446655440000"), None);
        assert_eq!(parse_item_tombstone_natural_key(""), None);
    }
}
