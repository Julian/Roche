use crate::identity_norm::{fold_latin_diacritics_lowercase, strip_album_edition_suffix};

const DASH_EDITION_SUFFIXES: [&str; 14] = [
    " - deluxe edition",
    " - deluxe version",
    " - deluxe",
    " - expanded edition",
    " - special edition",
    " - collector's edition",
    " - collectors edition",
    " - anniversary edition",
    " - bonus track version",
    " - bonus edition",
    " - remastered edition",
    " - remastered",
    " - remaster",
    " - super deluxe",
];

const TYPE_MARKER_SUFFIXES: [(&str, &str); 6] = [
    (" - single", "single"),
    (" (single)", "single"),
    (" [single]", "single"),
    (" - ep", "ep"),
    (" (ep)", "ep"),
    (" [ep]", "ep"),
];

/// Cleaned display title and canonical recording type (`album`, `ep`, `single`, `live`, or
/// `compilation`) inferred from a raw album or collection title.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct CleanedReleaseTitle {
    pub title: String,
    pub release_type: String,
}

/// Validates and canonicalizes a recording release type wire string (`album`, `ep`, `single`,
/// `live`, `compilation`).
#[must_use]
pub fn canonical_release_type(raw: &str) -> Option<&'static str> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "album" => Some("album"),
        "ep" => Some("ep"),
        "single" => Some("single"),
        "live" => Some("live"),
        "compilation" => Some("compilation"),
        _ => None,
    }
}

/// Returns the deterministic sort priority for a discography release type (lower sorts earlier:
/// `album`, `ep`, `live`, `compilation`, `single`, then any unknown type).
#[must_use]
pub fn release_type_sort_rank(release_type: &str) -> u8 {
    match release_type.trim().to_ascii_lowercase().as_str() {
        "album" => 0,
        "ep" => 1,
        "live" => 2,
        "compilation" => 3,
        "single" => 4,
        _ => 5,
    }
}

/// Lowercases `raw` into space-separated alphanumeric tokens, eliding apostrophes (`'` / `’`)
/// inside contractions and collapsing runs of punctuation/whitespace into single spaces.
#[must_use]
pub fn normalize_alnum_tokens(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_space = true;
    for ch in raw.chars().flat_map(char::to_lowercase) {
        if ch.is_alphanumeric() {
            out.push(ch);
            prev_space = false;
        } else if !prev_space && !matches!(ch, '\'' | '\u{2019}') {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim().to_owned()
}

fn strip_dash_edition_suffix(raw: &str) -> &str {
    let mut cur = raw.trim();
    loop {
        let lower = cur.to_ascii_lowercase();
        if let Some(matched) = DASH_EDITION_SUFFIXES.iter().find(|suf| lower.ends_with(*suf)) {
            let prefix = cur[..cur.len() - matched.len()].trim_end();
            if !prefix.is_empty() {
                cur = prefix;
                continue;
            }
        }
        // Also strip trailing ` - YYYY Remaster(ed)` or ` - 50th Anniversary Edition`.
        if let Some((prefix, tail)) = cur.rsplit_once(" - ") {
            let tail_lower = tail.trim().to_ascii_lowercase();
            let is_year_or_ordinal_edition =
                tail_lower.as_bytes().first().is_some_and(u8::is_ascii_digit)
                    && (tail_lower.contains("remaster") || tail_lower.contains("anniversary"));
            if is_year_or_ordinal_edition && !prefix.trim().is_empty() {
                cur = prefix.trim_end();
                continue;
            }
        }
        break;
    }
    cur
}

fn strip_trailing_type_marker(raw: &str) -> (&str, Option<&'static str>) {
    let trimmed = raw.trim();
    let lower = trimmed.to_ascii_lowercase();
    for (suffix, kind) in TYPE_MARKER_SUFFIXES {
        if lower.ends_with(suffix) {
            let prefix = trimmed[..trimmed.len() - suffix.len()].trim_end();
            if !prefix.is_empty() {
                return (prefix, Some(kind));
            }
        }
    }
    (trimmed, None)
}

fn contains_phrase_tokens(haystack_tokens: &str, phrase: &str) -> bool {
    let h = format!(" {haystack_tokens} ");
    let needle = format!(" {phrase} ");
    h.contains(&needle)
}

fn has_bracketed_live_marker(lower: &str) -> bool {
    for opener in ["(live", "[live"] {
        let mut rest = lower;
        while let Some(idx) = rest.find(opener) {
            let after = &rest[idx + opener.len()..];
            let next_ch = after.chars().next();
            if next_ch.is_none_or(|c| !c.is_alphanumeric()) {
                return true;
            }
            rest = after;
        }
    }
    false
}

fn infer_secondary_release_type(raw_title: &str) -> &'static str {
    let lower = raw_title.to_ascii_lowercase();
    let tokens = normalize_alnum_tokens(raw_title);
    let is_live = has_bracketed_live_marker(&lower)
        || lower.ends_with(" - live")
        || lower.contains(" - live ")
        || tokens.starts_with("live at ")
        || tokens.starts_with("live in ")
        || tokens.starts_with("live from ")
        || tokens.starts_with("live on ")
        || contains_phrase_tokens(&tokens, "mtv unplugged")
        || contains_phrase_tokens(&tokens, "unplugged");
    if is_live {
        return "live";
    }
    let is_compilation = contains_phrase_tokens(&tokens, "greatest hits")
        || contains_phrase_tokens(&tokens, "best of")
        || contains_phrase_tokens(&tokens, "very best")
        || contains_phrase_tokens(&tokens, "anthology")
        || contains_phrase_tokens(&tokens, "complete recordings")
        || contains_phrase_tokens(&tokens, "singles collection")
        || contains_phrase_tokens(&tokens, "platinum collection")
        || tokens.starts_with("the essential ")
        || tokens.starts_with("essential ");
    if is_compilation {
        return "compilation";
    }
    "album"
}

/// Extracts a clean display title and canonical recording type (`album`, `ep`, `single`, `live`,
/// `compilation`) from a raw album or collection title.
#[must_use]
pub fn classify_and_clean_release_title(raw_title: &str) -> CleanedReleaseTitle {
    let trimmed = raw_title.trim();
    if trimmed.is_empty() {
        return CleanedReleaseTitle { title: String::new(), release_type: "album".to_owned() };
    }
    let mut cur = trimmed.to_owned();
    let mut explicit_type: Option<&'static str> = None;
    for _ in 0..8 {
        let before = cur.clone();
        let (after_marker, found_marker) = strip_trailing_type_marker(&cur);
        if explicit_type.is_none() {
            explicit_type = found_marker;
        }
        let stripped_brackets = strip_album_edition_suffix(after_marker);
        let stripped_dash = strip_dash_edition_suffix(&stripped_brackets);
        stripped_dash.clone_into(&mut cur);
        if cur == before {
            break;
        }
    }
    let title = if cur.is_empty() { trimmed.to_owned() } else { cur };
    let release_type = explicit_type.unwrap_or_else(|| infer_secondary_release_type(trimmed));
    CleanedReleaseTitle { title, release_type: release_type.to_owned() }
}

/// Folds an already-cleaned title or artist name into a diacritic-, ampersand-, punctuation-, and
/// leading-`"the "`-normalized matching key.
#[must_use]
pub fn fold_clean_match_key(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw).replace('&', " and ");
    let tokens = normalize_alnum_tokens(&folded);
    tokens.strip_prefix("the ").unwrap_or(&tokens).trim().to_owned()
}

/// Folds an already-cleaned album display title into a diacritic-, ampersand-, punctuation-, and
/// leading-`"the "`-normalized matching key.
#[must_use]
pub fn fold_clean_release_title_key(clean_title: &str) -> String {
    fold_clean_match_key(clean_title)
}

/// Strips edition/type suffixes from `title` and folds the remaining display title into a
/// normalized discography match key.
#[must_use]
pub fn normalize_album_match_key(title: &str) -> String {
    let cleaned = classify_and_clean_release_title(title);
    fold_clean_release_title_key(&cleaned.title)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn canonical_type_and_sort_rank_are_case_insensitive() {
        assert_eq!(canonical_release_type(" Album "), Some("album"));
        assert_eq!(canonical_release_type("EP"), Some("ep"));
        assert_eq!(canonical_release_type("SINGLE"), Some("single"));
        assert_eq!(canonical_release_type("Live"), Some("live"));
        assert_eq!(canonical_release_type("compilation"), Some("compilation"));
        assert_eq!(canonical_release_type("soundtrack"), None);

        assert_eq!(release_type_sort_rank("album"), 0);
        assert_eq!(release_type_sort_rank("EP"), 1);
        assert_eq!(release_type_sort_rank("live"), 2);
        assert_eq!(release_type_sort_rank("COMPILATION"), 3);
        assert_eq!(release_type_sort_rank("single"), 4);
        assert_eq!(release_type_sort_rank("other"), 5);
    }

    #[test]
    fn classify_and_clean_handles_editions_markers_live_compilation_and_edge_cases() {
        assert_eq!(
            classify_and_clean_release_title("Kind of Blue (Legacy Edition) - 2019 Remaster"),
            CleanedReleaseTitle {
                title: "Kind of Blue".to_owned(),
                release_type: "album".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Abbey Road - 50th Anniversary Edition"),
            CleanedReleaseTitle {
                title: "Abbey Road".to_owned(),
                release_type: "album".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Into the Flame (Deluxe Edition) - EP"),
            CleanedReleaseTitle {
                title: "Into the Flame".to_owned(),
                release_type: "ep".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Into the Flame - EP (Deluxe Edition)"),
            CleanedReleaseTitle {
                title: "Into the Flame".to_owned(),
                release_type: "ep".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Brother - Single"),
            CleanedReleaseTitle { title: "Brother".to_owned(), release_type: "single".to_owned() }
        );
        assert_eq!(
            classify_and_clean_release_title("Groove (Lively Mix)"),
            CleanedReleaseTitle {
                title: "Groove (Lively Mix)".to_owned(),
                release_type: "album".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Unplugged in New York (Live)"),
            CleanedReleaseTitle {
                title: "Unplugged in New York (Live)".to_owned(),
                release_type: "live".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("Greatest Hits"),
            CleanedReleaseTitle {
                title: "Greatest Hits".to_owned(),
                release_type: "compilation".to_owned(),
            }
        );
        assert_eq!(
            classify_and_clean_release_title("EP"),
            CleanedReleaseTitle { title: "EP".to_owned(), release_type: "album".to_owned() }
        );
        assert_eq!(
            classify_and_clean_release_title("   "),
            CleanedReleaseTitle { title: String::new(), release_type: "album".to_owned() }
        );
    }

    #[test]
    fn normalize_album_match_key_folds_editions_diacritics_ampersands_and_the() {
        assert_eq!(
            normalize_album_match_key("Kind of Blue (Legacy Edition) - 2019 Remaster"),
            "kind of blue"
        );
        assert_eq!(normalize_album_match_key("Élan (Deluxe Edition)"), "elan");
        assert_eq!(normalize_album_match_key("The Bends"), "bends");
        assert_eq!(normalize_album_match_key("Simon & Garfunkel - EP"), "simon and garfunkel");
        assert_eq!(normalize_alnum_tokens("Don't Look Back — Live!"), "dont look back live");
        assert_eq!(fold_clean_match_key("The Mamas & The Papas"), "mamas and the papas");
        assert_eq!(fold_clean_match_key("Björk"), "bjork");
    }
}
