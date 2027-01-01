use icu_normalizer::{ComposingNormalizerBorrowed, DecomposingNormalizerBorrowed};

use crate::{
    boards::extract_hn_item_id,
    document_meta::{normalize_doi, normalize_isbn, strip_prefix_ignore_ascii_case},
    domain::{EntryIdentifier, EntryKind},
    identity::{
        canonicalize_sync_url, deterministic_catalog_entry_id, deterministic_title_entry_id,
    },
    media_urls::extract_arxiv_id,
    url_guard::decode_percent_utf8,
};

const EDITION_KEYWORDS: [&str; 15] = [
    "deluxe",
    "standard",
    "remaster",
    "remastered",
    "expanded",
    "special",
    "limited",
    "anniversary",
    "bonus",
    "edition",
    "version",
    "reissue",
    "explicit",
    "clean",
    "remasters",
];

pub const PREFERRED_IDENTIFIER_SCHEMES: [&str; 15] = [
    "spotify",
    "musicbrainz_release",
    "musicbrainz_recording",
    "musicbrainz_artist",
    "imdb",
    "tmdb_movie",
    "tmdb_tv",
    "isbn",
    "openlibrary",
    "igdb",
    "arxiv",
    "doi",
    "wikipedia",
    "feed_url",
    "url",
];

/// Returns `true` when `host` is `wikipedia.org` or a subdomain (case-insensitive, optional
/// trailing dot).
#[must_use]
pub fn is_wikipedia_host(host: &str) -> bool {
    const SUFFIX: &[u8] = b".wikipedia.org";
    let bytes = host.trim_end_matches('.').as_bytes();
    bytes.eq_ignore_ascii_case(b"wikipedia.org")
        || (bytes.len() >= SUFFIX.len()
            && bytes[bytes.len() - SUFFIX.len()..].eq_ignore_ascii_case(SUFFIX))
}

/// Returns `true` for canonical `MusicBrainz` web hosts (`musicbrainz.org` and
/// `www.musicbrainz.org`, case-insensitive, optional trailing dot).
#[must_use]
pub(crate) fn is_musicbrainz_host(host: Option<&str>) -> bool {
    host.is_some_and(|h| {
        let norm = h.trim_end_matches('.');
        norm.eq_ignore_ascii_case("musicbrainz.org")
            || norm.eq_ignore_ascii_case("www.musicbrainz.org")
    })
}

/// Returns `true` for Spotify web hosts (`open.spotify.com` and `play.spotify.com`,
/// case-insensitive, optional trailing dot).
#[must_use]
pub fn is_spotify_host(host: Option<&str>) -> bool {
    host.is_some_and(|h| {
        let norm = h.trim_end_matches('.');
        norm.eq_ignore_ascii_case("open.spotify.com")
            || norm.eq_ignore_ascii_case("play.spotify.com")
    })
}

/// Returns `true` when `raw` is an HTTP(S) URL pointing to a Spotify web host.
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

/// Validates a Spotify entity identifier token extracted from a URI or URL path segment
/// (`1..=64` ASCII alphanumeric characters).
#[must_use]
pub(crate) fn is_valid_spotify_entity_token(token: &str) -> bool {
    !token.is_empty() && token.len() <= 64 && token.bytes().all(|b| b.is_ascii_alphanumeric())
}

fn validate_spotify_entity_token(raw: &str) -> Option<String> {
    let clean = raw.split('?').next().unwrap_or(raw).trim();
    is_valid_spotify_entity_token(clean).then(|| clean.to_owned())
}

/// Maps a catalog [`EntryKind`] to its canonical Spotify entity segment (`"album"`, `"track"`,
/// `"artist"`, `"episode"`, `"show"`), returning `None` for non-catalog/unsupported kinds.
#[must_use]
pub(crate) const fn spotify_entity_for_entry_kind(kind: EntryKind) -> Option<&'static str> {
    match kind {
        EntryKind::Album => Some("album"),
        EntryKind::Song => Some("track"),
        EntryKind::Artist => Some("artist"),
        EntryKind::PodcastEpisode => Some("episode"),
        EntryKind::Podcast => Some("show"),
        _ => None,
    }
}

/// Maps a Spotify entity segment (`"album"`, `"track"`, `"artist"`, `"episode"`, `"show"`) back
/// to its corresponding catalog [`EntryKind`].
#[must_use]
pub(crate) fn entry_kind_for_spotify_entity(entity: &str) -> Option<EntryKind> {
    match entity {
        "album" => Some(EntryKind::Album),
        "track" => Some(EntryKind::Song),
        "artist" => Some(EntryKind::Artist),
        "episode" => Some(EntryKind::PodcastEpisode),
        "show" => Some(EntryKind::Podcast),
        _ => None,
    }
}

/// Parses a `spotify:<entity>:<id>` or `spotify:user:<user>:playlist:<id>` URI into
/// `(lowercase_entity, id)`.
pub(crate) fn parse_spotify_uri_entity_and_id(raw: &str) -> Option<(String, String)> {
    let rest = raw.strip_prefix("spotify:")?;
    let parts: Vec<&str> = rest.split(':').filter(|s| !s.is_empty()).collect();
    if parts.len() >= 4
        && parts[0].eq_ignore_ascii_case("user")
        && parts[2].eq_ignore_ascii_case("playlist")
    {
        return Some(("playlist".to_owned(), parts[3].to_owned()));
    }
    if parts.len() >= 2 {
        return Some((parts[0].to_ascii_lowercase(), parts[1].to_owned()));
    }
    None
}

pub(crate) fn extract_spotify_web_entity_and_id(raw: &str) -> Option<(String, String)> {
    let parsed = url::Url::parse(raw).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || !is_spotify_host(parsed.host_str()) {
        return None;
    }
    let segments: Vec<&str> =
        parsed.path_segments().map_or_default(|it| it.filter(|s| !s.is_empty()).collect());
    if segments.len() < 2 {
        return None;
    }
    let entity = segments[segments.len() - 2].to_ascii_lowercase();
    let ident = segments[segments.len() - 1];
    (matches!(entity.as_str(), "album" | "track" | "artist" | "episode" | "show" | "playlist")
        && !ident.is_empty())
    .then(|| (entity, ident.to_owned()))
}

/// Extracts a validated Spotify entity ID (`album`, `track`, `artist`, etc.) from an HTTP(S)
/// Spotify web URL (`open.spotify.com` / `play.spotify.com`).
#[must_use]
pub fn extract_spotify_web_entity_id(raw: &str, expected_entity: &str) -> Option<String> {
    let (entity, id) = extract_spotify_web_entity_and_id(raw.trim())?;
    if !entity.eq_ignore_ascii_case(expected_entity) {
        return None;
    }
    validate_spotify_entity_token(&id)
}

/// Extracts a validated Spotify entity ID (`album`, `track`, `artist`, etc.).
///
/// Accepts a `spotify:<entity>:<id>` URI, an HTTP(S) Spotify web URL, or (when `allow_bare_id`
/// is `true`) a bare 15..=30 character alphanumeric Spotify ID.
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
        let (entity, id) = parse_spotify_uri_entity_and_id(trimmed)?;
        if !entity.eq_ignore_ascii_case(expected_entity) {
            return None;
        }
        return validate_spotify_entity_token(&id);
    }
    extract_spotify_web_entity_id(trimmed, expected_entity)
}

/// Normalizes identifier scheme names (`"musicbrainz-release"` -> `"musicbrainz_release"`).
#[must_use]
pub fn normalize_identifier_scheme(raw_scheme: &str) -> String {
    raw_scheme.trim().to_ascii_lowercase().replace('-', "_")
}

/// Normalizes external identifier values so equivalent representations collide deterministically
/// across Rust, Kotlin, and CLI migrations.
#[must_use]
pub fn normalize_identifier_value(kind: EntryKind, scheme: &str, raw_value: &str) -> String {
    let trimmed = raw_value.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    match normalize_identifier_scheme(scheme).as_str() {
        "url" | "feed_url" => canonicalize_sync_url(trimmed),
        "slug" | "tag" => trimmed.to_lowercase(),
        "doc_sha256" => trimmed.to_ascii_lowercase(),
        "spotify" => normalize_spotify_identifier(kind, trimmed),
        "imdb" => normalize_imdb_identifier(trimmed),
        "wikipedia" => normalize_wikipedia_identifier(trimmed),
        "arxiv" => extract_arxiv_id(trimmed).unwrap_or_else(|| trimmed.to_owned()),
        "doi" => normalize_doi(trimmed).unwrap_or_else(|| trimmed.to_owned()),
        "isbn" => normalize_isbn(trimmed).unwrap_or_else(|| trimmed.to_owned()),
        "isrc" => normalize_isrc(trimmed).unwrap_or_else(|| trimmed.to_owned()),
        "musicbrainz_recording" => {
            normalize_musicbrainz_id(trimmed, "recording").unwrap_or_else(|| trimmed.to_owned())
        }
        "musicbrainz_release" => {
            normalize_musicbrainz_id(trimmed, "release").unwrap_or_else(|| trimmed.to_owned())
        }
        "musicbrainz_artist" => {
            normalize_musicbrainz_id(trimmed, "artist").unwrap_or_else(|| trimmed.to_owned())
        }
        "hacker_news" => extract_hn_item_id(trimmed).unwrap_or_else(|| trimmed.to_owned()),
        _ => trimmed.to_owned(),
    }
}

#[must_use]
pub fn normalize_spotify_identifier(kind: EntryKind, raw: &str) -> String {
    if raw.starts_with("spotify:") {
        return parse_spotify_uri_entity_and_id(raw)
            .map_or_else(|| raw.to_owned(), |(entity, ident)| format!("spotify:{entity}:{ident}"));
    }
    if let Some((entity, ident)) = extract_spotify_web_entity_and_id(raw) {
        return format!("spotify:{entity}:{ident}");
    }
    if let Some(entity) = spotify_entity_for_entry_kind(kind)
        && !raw.contains(':')
        && !raw.contains('/')
    {
        return format!("spotify:{entity}:{raw}");
    }
    raw.to_owned()
}

/// Validates a single `tt<digits>` `IMDb` title identifier token (at least 2 digits, ASCII
/// case-insensitive `"tt"` prefix) and returns its canonical lowercase `"tt<digits>"` form.
#[must_use]
pub(crate) fn canonicalize_imdb_title_id(token: &str) -> Option<String> {
    let digits = strip_prefix_ignore_ascii_case(token, "tt")?;
    (digits.len() >= 2 && digits.bytes().all(|b| b.is_ascii_digit())).then(|| format!("tt{digits}"))
}

fn normalize_imdb_identifier(raw: &str) -> String {
    // Extract `tt<digits>` from URLs (`https://www.imdb.com/title/tt0079944/...`) or uppercase IDs (`TT0079944`).
    raw.split(|c: char| !c.is_ascii_alphanumeric())
        .find_map(canonicalize_imdb_title_id)
        .unwrap_or_else(|| raw.to_owned())
}

#[must_use]
pub fn normalize_isrc(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let without_prefix = strip_prefix_ignore_ascii_case(trimmed, "urn:isrc:")
        .or_else(|| strip_prefix_ignore_ascii_case(trimmed, "isrc:"))
        .unwrap_or(trimmed);
    let mut cleaned = String::with_capacity(12);
    for ch in without_prefix.chars() {
        if matches!(ch, '-' | ' ' | '\t') {
            continue;
        }
        if !ch.is_ascii_alphanumeric() {
            return None;
        }
        cleaned.push(ch.to_ascii_uppercase());
    }
    let bytes = cleaned.as_bytes();
    if bytes.len() != 12 {
        return None;
    }
    let valid = bytes[0..2].iter().all(u8::is_ascii_alphabetic)
        && bytes[2..5].iter().all(u8::is_ascii_alphanumeric)
        && bytes[5..12].iter().all(u8::is_ascii_digit);
    valid.then_some(cleaned)
}

#[must_use]
pub const fn is_valid_musicbrainz_uuid(candidate: &str) -> bool {
    candidate.len() == uuid::fmt::Hyphenated::LENGTH && uuid::Uuid::try_parse(candidate).is_ok()
}

#[must_use]
pub fn normalize_musicbrainz_id(raw: &str, entity_segment: &str) -> Option<String> {
    let trimmed = raw.trim();
    if is_valid_musicbrainz_uuid(trimmed) {
        return Some(trimmed.to_ascii_lowercase());
    }
    let parsed = url::Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || !is_musicbrainz_host(parsed.host_str()) {
        return None;
    }
    let mut segments = parsed.path_segments()?.filter(|s| !s.is_empty());
    let seg = segments.next()?;
    let id = segments.next()?;
    (seg.eq_ignore_ascii_case(entity_segment) && is_valid_musicbrainz_uuid(id))
        .then(|| id.to_ascii_lowercase())
}

#[must_use]
fn normalize_wikipedia_identifier(raw: &str) -> String {
    if let Ok(parsed) = url::Url::parse(raw)
        && parsed.host_str().is_some_and(is_wikipedia_host)
        && let Some(wiki_part) = parsed.path().strip_prefix("/wiki/")
    {
        let decoded = decode_percent_utf8(wiki_part.trim_matches('/'));
        let clean = decoded.replace(' ', "_");
        if !clean.is_empty() {
            return clean;
        }
    }
    decode_percent_utf8(raw).replace(' ', "_")
}

const fn is_combining_mark(ch: char) -> bool {
    matches!(
        ch,
        '\u{0300}'..='\u{036F}'
            | '\u{1AB0}'..='\u{1AFF}'
            | '\u{1DC0}'..='\u{1DFF}'
            | '\u{20D0}'..='\u{20FF}'
            | '\u{FE20}'..='\u{FE2F}'
    )
}

const fn should_decompose_diacritics(ch: char) -> bool {
    matches!(
        ch,
        // Latin-1 Supplement, Latin Extended-A/B, IPA Extensions, Spacing Modifier Letters
        '\u{00C0}'..='\u{02AF}'
            // Greek & Coptic, Cyrillic, Cyrillic Supplement
            | '\u{0370}'..='\u{052F}'
            // Cyrillic Extended-C, Phonetic Extensions, Latin Extended Additional, Greek Extended
            | '\u{1C80}'..='\u{1FFF}'
            // Angstrom sign (canonically decomposes to Latin A + combining ring)
            | '\u{212B}'
            // Latin Extended-C, Cyrillic Extended-B, Latin Extended-D, Latin Extended-E
            | '\u{2C60}'..='\u{2C7F}'
            | '\u{A640}'..='\u{A7FF}'
            | '\u{AB30}'..='\u{AB6F}'
    )
}

const fn fold_latin_special(ch: char) -> &'static str {
    match ch {
        'ı' => "i",
        'ø' => "o",
        'ł' => "l",
        'đ' | 'ð' => "d",
        'ħ' => "h",
        'ŧ' => "t",
        'ß' => "ss",
        'æ' => "ae",
        'œ' => "oe",
        'þ' => "th",
        _ => "",
    }
}

fn push_folded_char(out: &mut String, ch: char) {
    if is_combining_mark(ch) {
        return;
    }
    let folded = fold_latin_special(ch);
    if folded.is_empty() {
        out.push(ch);
    } else {
        out.push_str(folded);
    }
}

const NFC_NORMALIZER: ComposingNormalizerBorrowed<'static> = ComposingNormalizerBorrowed::new_nfc();
const NFD_NORMALIZER: DecomposingNormalizerBorrowed<'static> =
    DecomposingNormalizerBorrowed::new_nfd();

/// Canonically composes `raw` to Unicode Normalization Form C (NFC).
///
/// Keeps decomposed diacritics (e.g. macOS/iOS NFD `"Re\u{0301}sume\u{0301}"`) composed as
/// alphanumeric code points during search tokenization and SQL `GLOB`/`LIKE` matching.
#[must_use]
pub fn normalize_nfc(raw: &str) -> String {
    if raw.is_ascii() { raw.to_owned() } else { NFC_NORMALIZER.normalize(raw).into_owned() }
}

/// Lowercases `raw` and folds Latin, Greek, and Cyrillic diacritics plus common Latin ligatures
/// (`ß` -> `"ss"`, `æ` -> `"ae"`, `œ` -> `"oe"`, `þ` -> `"th"`, `ø` -> `"o"`, `ł` -> `"l"`,
/// `đ`/`ð` -> `"d"`).
///
/// Canonically decomposes Latin/Greek/Cyrillic letters to NFD and strips combining diacritical
/// marks so `fold(NFC(s)) == fold(NFD(s))`, while keeping CJK, Japanese kana (e.g. `が`), Hangul,
/// and punctuation intact.
#[must_use]
pub fn fold_latin_diacritics_lowercase(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if is_combining_mark(ch) {
            continue;
        }
        for lc in ch.to_lowercase() {
            if is_combining_mark(lc) {
                continue;
            }
            if should_decompose_diacritics(lc) {
                for d in NFD_NORMALIZER.normalize_iter(std::iter::once(lc)) {
                    push_folded_char(&mut out, d);
                }
            } else {
                push_folded_char(&mut out, lc);
            }
        }
    }
    out
}

/// Strips trailing bracketed/parenthesized edition suffixes (e.g. `(Deluxe Edition)`, `[2019 Remaster]`).
///
/// Uses whole-word keyword matching while preserving distinct works like `(Live)`, `(Demos)`,
/// `"Expedition"`, `"Subversion"`, or `"Cleaner"`, and never stripping `" - ..."` subtitles.
#[must_use]
pub fn strip_album_edition_suffix(title: &str) -> String {
    let mut cur = title.trim();
    while let Some(last_ch) = cur.chars().last() {
        let open_ch = match last_ch {
            ')' => '(',
            ']' => '[',
            _ => break,
        };
        let without_close = &cur[..cur.len() - last_ch.len_utf8()];
        let Some(open_idx) = without_close.rfind(open_ch) else {
            break;
        };
        let inner = &without_close[open_idx + open_ch.len_utf8()..];
        if inner.chars().any(|c| matches!(c, '(' | ')' | '[' | ']')) {
            break;
        }
        let has_edition_word =
            inner.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty()).any(|w| {
                let lower = w.to_ascii_lowercase();
                EDITION_KEYWORDS.contains(&lower.as_str())
            });
        if !has_edition_word {
            break;
        }
        let prefix = without_close[..open_idx].trim_end();
        if prefix.is_empty() {
            break;
        }
        cur = prefix;
    }
    cur.to_owned()
}

/// Selects a canonical deterministic UUID for a catalog entry using a raw wire `kind` string,
/// preserving unknown future `kind` wire values without coercing them to `"article"`.
#[must_use]
pub fn choose_deterministic_entry_id_raw(
    explicit_id: Option<&str>,
    kind_wire: &str,
    title: &str,
    creators: &[String],
    identifiers: &[EntryIdentifier],
) -> String {
    if let Some(id) = explicit_id.map(str::trim).filter(|s| !s.is_empty()) {
        return id.to_owned();
    }
    for preferred in PREFERRED_IDENTIFIER_SCHEMES {
        if let Some(ident) = identifiers
            .iter()
            .filter(|i| i.scheme == preferred && !i.value.trim().is_empty())
            .min_by(|a, b| a.value.cmp(&b.value))
        {
            return deterministic_catalog_entry_id(kind_wire, &ident.scheme, &ident.value);
        }
    }
    if let Some(best_ident) = identifiers
        .iter()
        .filter(|i| !i.scheme.trim().is_empty() && !i.value.trim().is_empty())
        .min_by(|a, b| a.scheme.cmp(&b.scheme).then_with(|| a.value.cmp(&b.value)))
    {
        return deterministic_catalog_entry_id(kind_wire, &best_ident.scheme, &best_ident.value);
    }
    let normalized_title = if kind_wire.trim().eq_ignore_ascii_case("album") {
        strip_album_edition_suffix(title)
    } else {
        title.trim().to_owned()
    };
    let title_key = creators.iter().map(|c| c.trim()).find(|c| !c.is_empty()).map_or_else(
        || normalized_title.to_lowercase(),
        |primary_creator| {
            format!("{}\0{}", primary_creator.to_lowercase(), normalized_title.to_lowercase())
        },
    );
    deterministic_title_entry_id(kind_wire, &title_key)
}

/// Selects a canonical deterministic UUID for a catalog entry across Rust and Kotlin.
#[must_use]
pub fn choose_deterministic_entry_id(
    explicit_id: Option<&str>,
    kind: EntryKind,
    title: &str,
    creators: &[String],
    identifiers: &[EntryIdentifier],
) -> String {
    choose_deterministic_entry_id_raw(explicit_id, kind.as_str(), title, creators, identifiers)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_wikipedia_identifier_rejects_spoofed_host() {
        assert_eq!(
            normalize_wikipedia_identifier("https://evilwikipedia.org/wiki/Fake"),
            "https://evilwikipedia.org/wiki/Fake"
        );
        assert_eq!(
            normalize_wikipedia_identifier("https://en.wikipedia.org/wiki/Stalker_(1979_film)"),
            "Stalker_(1979_film)"
        );
    }

    #[test]
    fn test_normalize_isrc_and_musicbrainz_ids() {
        assert_eq!(normalize_isrc("us-rc1-76-07839").as_deref(), Some("USRC17607839"));
        assert_eq!(normalize_isrc("urn:isrc:GB-AYE-06-01690").as_deref(), Some("GBAYE0601690"));
        assert_eq!(normalize_isrc("isrc:usre10400888").as_deref(), Some("USRE10400888"));
        assert_eq!(normalize_isrc("123456789012"), None);
        assert_eq!(normalize_isrc("USRC1760783"), None);
        // Non-ASCII multi-byte UTF-8 inputs straddling byte offsets 5 and 9 must never panic
        assert_eq!(normalize_isrc("äääää"), None);
        assert_eq!(normalize_isrc("🔥USRC17607839"), None);

        let mbid = "b635a685-b01c-41f1-b683-2a89c7f5d8e1";
        assert!(is_valid_musicbrainz_uuid(mbid));
        assert!(is_valid_musicbrainz_uuid("B635A685-B01C-41F1-B683-2A89C7F5D8E1"));
        // Reject non-hyphenated (32-char simple), braced, and URN UUID formats.
        assert!(!is_valid_musicbrainz_uuid("b635a685b01c41f1b6832a89c7f5d8e1"));
        assert!(!is_valid_musicbrainz_uuid("{b635a685-b01c-41f1-b683-2a89c7f5d8e1}"));
        assert!(!is_valid_musicbrainz_uuid("urn:uuid:b635a685-b01c-41f1-b683-2a89c7f5d8e1"));
        assert_eq!(
            normalize_musicbrainz_id("B635A685-B01C-41F1-B683-2A89C7F5D8E1", "recording")
                .as_deref(),
            Some(mbid)
        );
        assert_eq!(
            normalize_musicbrainz_id(
                "https://musicbrainz.org/recording/B635A685-B01C-41F1-B683-2A89C7F5D8E1/?foo=1",
                "recording"
            )
            .as_deref(),
            Some(mbid)
        );
        // Wrong entity segment or spoofed host must not match
        assert_eq!(
            normalize_musicbrainz_id(
                "https://musicbrainz.org/release/B635A685-B01C-41F1-B683-2A89C7F5D8E1",
                "recording"
            ),
            None
        );
        assert_eq!(
            normalize_musicbrainz_id(
                "https://evilmusicbrainz.org/recording/B635A685-B01C-41F1-B683-2A89C7F5D8E1",
                "recording"
            ),
            None
        );
    }

    #[test]
    fn test_fold_latin_diacritics_lowercase() {
        // Precomposed (NFC) Latin diacritics
        assert_eq!(fold_latin_diacritics_lowercase("Beyoncé"), "beyonce");
        assert_eq!(fold_latin_diacritics_lowercase("Sigur Rós"), "sigur ros");
        assert_eq!(fold_latin_diacritics_lowercase("Motörhead"), "motorhead");
        assert_eq!(fold_latin_diacritics_lowercase("Déjà Vu"), "deja vu");
        assert_eq!(fold_latin_diacritics_lowercase("Dag Sjøberg"), "dag sjoberg");
        assert_eq!(fold_latin_diacritics_lowercase("Marcel Böhme"), "marcel bohme");

        // Decomposed (NFD) combining marks match NFC
        assert_eq!(
            fold_latin_diacritics_lowercase("Marcel Bo\u{0308}hme"),
            fold_latin_diacritics_lowercase("Marcel Böhme")
        );
        assert_eq!(
            fold_latin_diacritics_lowercase("De\u{0301}ja\u{0300} Vu"),
            fold_latin_diacritics_lowercase("Déjà Vu")
        );
        // Turkish dotted capital I (`İ` lowercases to `i\u{0307}`)
        assert_eq!(fold_latin_diacritics_lowercase("İSTANBUL"), "istanbul");

        // Ligatures and special Latin letters
        assert_eq!(fold_latin_diacritics_lowercase("Straße"), "strasse");
        assert_eq!(fold_latin_diacritics_lowercase("Æther & Cœur"), "aether & coeur");
        assert_eq!(fold_latin_diacritics_lowercase("Þór"), "thor");

        // Non-Latin scripts and punctuation are preserved cleanly; Greek/Cyrillic diacritics fold
        // identically in NFC and NFD, while Japanese dakuten stays intact.
        assert_eq!(fold_latin_diacritics_lowercase("Кино — Группа крови"), "кино — группа крови");
        assert_eq!(fold_latin_diacritics_lowercase("Αθήνα"), "αθηνα");
        assert_eq!(
            fold_latin_diacritics_lowercase("宇多田ヒカル (First Love)"),
            "宇多田ヒカル (first love)"
        );
        assert_eq!(fold_latin_diacritics_lowercase("が"), "が");
        assert_eq!(fold_latin_diacritics_lowercase("か\u{3099}"), "か\u{3099}");
        assert_eq!(normalize_nfc("Re\u{0301}sume\u{0301}"), "Résumé");

        // NFC == NFD parity across Latin Extended Additional, Pinyin caron vowels, Greek, Cyrillic,
        // and Latin ligatures/stroked letters.
        for (input, expected) in [
            ("Tiếng Việt", "tieng viet"),
            ("Hǎo", "hao"),
            ("Ṣaḥīḥ", "sahih"),
            ("Αθήνα", "αθηνα"),
            ("Ёлка", "елка"),
            ("Café", "cafe"),
            ("Straße", "strasse"),
            ("Strasse", "strasse"),
            ("Œuvre", "oeuvre"),
            ("Đà Nẵng", "da nang"),
            ("Łódź", "lodz"),
            ("Ǽ", "ae"),
            ("Ǿ", "o"),
        ] {
            let nfc = NFC_NORMALIZER.normalize(input);
            let nfd = NFD_NORMALIZER.normalize(input);
            assert_eq!(fold_latin_diacritics_lowercase(&nfc), expected, "NFC mismatch for {input}");
            assert_eq!(fold_latin_diacritics_lowercase(&nfd), expected, "NFD mismatch for {input}");
        }
    }

    #[test]
    fn test_extract_spotify_entity_id_handles_uris_urls_bare_ids_and_rejects_invalid() {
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
        assert_eq!(extract_spotify_entity_id("6Fe3Flc9SjE03pqwD6PVQl", "track", false), None);
        assert_eq!(extract_spotify_entity_id("shortid", "album", true), None);
        assert_eq!(
            extract_spotify_entity_id("spotify:album:1weenld61qoidwYuZ1GESA:extra", "album", true),
            None
        );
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
        assert_eq!(
            extract_spotify_web_entity_id("spotify:album:1weenld61qoidwYuZ1GESA", "album"),
            None
        );
        assert_eq!(extract_spotify_web_entity_id("1weenld61qoidwYuZ1GESA", "album"), None);
    }
}
