use std::collections::HashSet;

use roche_core::{
    identity_norm::{fold_latin_diacritics_lowercase, normalize_nfc},
    math::strip_inline_math_delimiters,
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use crate::db::items::{MAX_SEARCH_QUERY_CHARS, SearchTerm};

/// Precomputed live collection IDs (subscribed feeds or tags) matching tokenized search terms,
/// evaluated once in Rust via Unicode diacritic folding + inline-math stripping so SQLite queries
/// avoid correlated `feed_sources`/`collection_specs` joins and redundant FTS5 scans.
#[derive(Debug, Clone, Default)]
pub struct MatchedCollectionIds {
    /// Collection IDs whose title matches EVERY term in `terms`.
    pub all_terms: Vec<String>,
    /// Collection IDs whose title matches AT LEAST ONE term in `terms`.
    pub any_term: Vec<String>,
    /// `per_term[i]` holds collection IDs whose title matches `terms[i]`.
    pub per_term: Vec<Vec<String>>,
}

impl MatchedCollectionIds {
    /// Creates an empty match container sized for `term_count` terms.
    #[must_use]
    pub fn with_term_count(term_count: usize) -> Self {
        Self { all_terms: Vec::new(), any_term: Vec::new(), per_term: vec![Vec::new(); term_count] }
    }

    /// Evaluates `haystacks` against `terms` and records `collection_id` in `per_term`, `any_term`,
    /// and `all_terms` as appropriate.
    pub fn record_match(
        &mut self,
        collection_id: &str,
        haystacks: &[String],
        terms: &[SearchTerm],
    ) {
        if haystacks.is_empty() || terms.is_empty() {
            return;
        }
        let mut matched_any = false;
        let mut matched_all = true;
        for (idx, term) in terms.iter().enumerate() {
            let hit = haystacks
                .iter()
                .any(|h| contains_collection_search_token(h, term.folded_token.as_str()));
            if hit {
                matched_any = true;
                if let Some(bucket) = self.per_term.get_mut(idx) {
                    bucket.push(collection_id.to_owned());
                }
            } else {
                matched_all = false;
            }
        }
        if matched_any {
            self.any_term.push(collection_id.to_owned());
        }
        if matched_all {
            self.all_terms.push(collection_id.to_owned());
        }
    }

    /// Returns a JSON array string for `all_terms` when non-empty.
    #[must_use]
    pub fn all_terms_json(&self) -> Option<String> {
        serialize_ids_json(&self.all_terms)
    }

    /// Returns a JSON array string for `any_term` when non-empty.
    #[must_use]
    pub fn any_term_json(&self) -> Option<String> {
        serialize_ids_json(&self.any_term)
    }

    /// Returns a JSON array string for `per_term[idx]` when non-empty.
    #[must_use]
    pub fn per_term_json(&self, idx: usize) -> Option<String> {
        self.per_term.get(idx).and_then(|ids| serialize_ids_json(ids))
    }

    /// Returns a deduplicated JSON array string for the union of `self.any_term` and `other.any_term`.
    #[must_use]
    pub fn union_any_term_json(&self, other: &Self) -> Option<String> {
        serialize_union_ids_json(&self.any_term, &other.any_term)
    }

    /// Returns a deduplicated JSON array string for the union of `self.per_term[idx]` and
    /// `other.per_term[idx]`.
    #[must_use]
    pub fn union_per_term_json(&self, other: &Self, idx: usize) -> Option<String> {
        let a = self.per_term.get(idx).map_or(&[][..], Vec::as_slice);
        let b = other.per_term.get(idx).map_or(&[][..], Vec::as_slice);
        serialize_union_ids_json(a, b)
    }
}

/// Serializes a non-empty slice of string IDs to a JSON array for `json_each(?)`.
#[must_use]
pub fn serialize_ids_json(ids: &[String]) -> Option<String> {
    if ids.is_empty() {
        return None;
    }
    serde_json::to_string(ids).ok()
}

const fn is_cjk_or_kana(ch: char) -> bool {
    matches!(
        ch,
        '\u{3040}'..='\u{30FF}'
            | '\u{31F0}'..='\u{31FF}'
            | '\u{FF65}'..='\u{FF9F}'
            | '\u{3400}'..='\u{4DBF}'
            | '\u{4E00}'..='\u{9FFF}'
            | '\u{F900}'..='\u{FAFF}'
            | '\u{20000}'..='\u{2FA1F}'
    )
}

/// Checks whether `haystack` contains `needle` using word-boundary guards for collection matching.
///
/// - Non-CJK/Kana needles require a leading word boundary (`start == 0` or preceded by a
///   non-alphanumeric char), blocking mid-word false positives like `"ai"` in `"daily"` or `"art"`
///   in `"startup"` while preserving prefixes (`"strat"` -> `"stratechery"`) and
///   punctuation-delimited tokens (`"cs.ai"`, `"ai/ml"`, `"q&a"`, `"llm-inference"`, `"$o(n)$"`).
/// - Short 1-2 char purely alphanumeric non-CJK/Kana needles also require a trailing word
///   boundary so `"ai"` does not match `"airbnb"`, `"go"` does not match `"google"`, `"a"` does
///   not match `"apple"`, and `"in"` does not match `"index"`.
#[must_use]
pub fn contains_collection_search_token(haystack: &str, needle: &str) -> bool {
    let Some(first_char) = needle.chars().next() else {
        return false;
    };
    let require_start_boundary = !is_cjk_or_kana(first_char);
    let require_end_boundary = needle.chars().count() <= 2
        && needle.chars().all(|c| c.is_alphanumeric() && !is_cjk_or_kana(c));

    for (start, matched) in haystack.match_indices(needle) {
        let start_ok = !require_start_boundary
            || start == 0
            || haystack[..start].chars().next_back().is_none_or(|c| !c.is_alphanumeric());
        if !start_ok {
            continue;
        }
        let end = start + matched.len();
        let end_ok = !require_end_boundary
            || end == haystack.len()
            || haystack[end..].chars().next().is_none_or(|c| !c.is_alphanumeric());
        if end_ok {
            return true;
        }
    }
    false
}

fn serialize_union_ids_json(a: &[String], b: &[String]) -> Option<String> {
    if a.is_empty() {
        return serialize_ids_json(b);
    }
    if b.is_empty() {
        return serialize_ids_json(a);
    }
    let mut seen: HashSet<&str> = HashSet::with_capacity(a.len() + b.len());
    let mut combined: Vec<&str> = Vec::with_capacity(a.len() + b.len());
    for id in a.iter().chain(b.iter()) {
        if seen.insert(id.as_str()) {
            combined.push(id.as_str());
        }
    }
    serde_json::to_string(&combined).ok()
}

/// Lowercases, folds Latin/Greek/Cyrillic diacritics, and collapses internal whitespace.
#[must_use]
pub fn normalize_folded_whitespace(raw: &str) -> String {
    let folded = fold_latin_diacritics_lowercase(raw);
    folded.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Appends `candidate` to `out` only if non-empty and not already present.
pub fn push_unique_non_empty(out: &mut Vec<String>, candidate: String) {
    if !candidate.is_empty() && !out.contains(&candidate) {
        out.push(candidate);
    }
}

/// Appends both math-delimiter-stripped and raw folded variants of `raw` to `out` (deduplicated).
pub fn push_plain_and_raw_variants(out: &mut Vec<String>, raw: &str, collapse_whitespace: bool) {
    let plain = strip_inline_math_delimiters(raw);
    let (plain_norm, raw_norm) = if collapse_whitespace {
        (normalize_folded_whitespace(&plain), normalize_folded_whitespace(raw))
    } else {
        (fold_latin_diacritics_lowercase(&plain), fold_latin_diacritics_lowercase(raw))
    };
    push_unique_non_empty(out, plain_norm);
    push_unique_non_empty(out, raw_norm);
}

/// Builds a column-scoped FTS5 `MATCH` expression (e.g. `columns = "title creators"` or
/// `"title creators summary"`) where every search term is scoped to `columns` and `AND`ed together.
///
/// Scoping every individual term avoids FTS5's operator-precedence trap where
/// `{title creators}: A AND B` would only scope `A` and let `B` match `content_html`.
#[must_use]
pub fn build_scoped_fts_query(terms: &[SearchTerm], columns: &str) -> Option<String> {
    build_scoped_fts_joined(terms, columns, " AND ")
}

/// Builds a column-scoped FTS5 `MATCH` expression where every search term is scoped to `columns`
/// and `OR`ed together (e.g. for cross-field title/author relevance boosting).
#[must_use]
pub fn build_scoped_fts_or_query(terms: &[SearchTerm], columns: &str) -> Option<String> {
    build_scoped_fts_joined(terms, columns, " OR ")
}

fn build_scoped_fts_joined(terms: &[SearchTerm], columns: &str, sep: &str) -> Option<String> {
    if terms.is_empty() {
        return None;
    }
    Some(
        terms
            .iter()
            .map(|t| format!("{{{columns}}}: {}", t.fts_clause))
            .collect::<Vec<_>>()
            .join(sep),
    )
}

/// Caps, NFC-normalizes, and strips surrounding quotes from a raw query for plain-text notes
/// substring matching, returning `(cleaned_text, like_pattern)`.
#[must_use]
pub fn clean_notes_search_pattern(raw_query: &str) -> Option<(String, String)> {
    let pre_bounded: String = raw_query.trim().chars().take(MAX_SEARCH_QUERY_CHARS * 2).collect();
    let nfc = normalize_nfc(&pre_bounded);
    let bounded: String = nfc.chars().take(MAX_SEARCH_QUERY_CHARS).collect();
    let cleaned = bounded.trim().trim_matches('"').trim();
    if cleaned.is_empty() {
        return None;
    }
    let like_pattern = format!("%{}%", crate::db::escape_like_literal(cleaned));
    Some((cleaned.to_owned(), like_pattern))
}

/// Builds a SQLite `GLOB` substring pattern (`*...*`) that matches `needle` case-insensitively
/// across Unicode code points (SQLite's built-in `LOWER()` / `LIKE` only folds ASCII `A-Z`).
///
/// Escapes `GLOB` metacharacters (`*`, `?`, `[`) as `[*]`, `[?]`, `[[]` and emits `[<upper><lower>]`
/// character classes for cased code points so SQLite's UTF-8-aware `GLOB` matches mixed-case
/// Cyrillic, Greek, and multi-diacritic Latin names consistently with Rust `.to_lowercase()`.
#[must_use]
pub fn build_unicode_case_insensitive_glob_pattern(needle: &str) -> String {
    let nfc = normalize_nfc(needle);
    let lower = nfc.to_lowercase();
    let mut pat = String::with_capacity(lower.len().saturating_mul(4).saturating_add(2));
    pat.push('*');
    for ch in lower.chars() {
        match ch {
            '*' => pat.push_str("[*]"),
            '?' => pat.push_str("[?]"),
            '[' => pat.push_str("[[]"),
            'σ' | 'ς' => pat.push_str("[Σσς]"),
            'ß' => pat.push_str("[ẞß]"),
            _ => {
                let mut upper_iter = ch.to_uppercase();
                let first_upper = upper_iter.next();
                let is_single_distinct_upper =
                    first_upper.is_some_and(|u| u != ch) && upper_iter.next().is_none();
                if let Some(u) = first_upper
                    && is_single_distinct_upper
                {
                    pat.push('[');
                    pat.push(u);
                    pat.push(ch);
                    pat.push(']');
                } else {
                    pat.push(ch);
                }
            }
        }
    }
    pat.push('*');
    pat
}

/// Loads all live (`merged_into_id IS NULL`) tag collection IDs whose titles match `terms` using
/// Unicode diacritic folding and preserved punctuation tokens.
pub async fn find_matching_tag_ids_in_conn(
    conn: &mut SqliteConnection,
    terms: &[SearchTerm],
) -> std::result::Result<MatchedCollectionIds, sqlx::Error> {
    if terms.is_empty() {
        return Ok(MatchedCollectionIds::default());
    }
    let rows: Vec<(String, String)> = sqlx::query_as(
        "SELECT cs.collection_id, e.title
         FROM collection_specs cs
         JOIN entries e ON e.id = cs.collection_id
         WHERE cs.collection_role = 'tag'
           AND e.merged_into_id IS NULL",
    )
    .fetch_all(&mut *conn)
    .await?;

    let mut matched = MatchedCollectionIds::with_term_count(terms.len());
    let mut haystacks = Vec::with_capacity(2);
    for (collection_id, title) in rows {
        let trimmed = title.trim();
        if trimmed.is_empty() {
            continue;
        }
        haystacks.clear();
        push_plain_and_raw_variants(&mut haystacks, trimmed, true);
        matched.record_match(&collection_id, &haystacks, terms);
    }
    Ok(matched)
}

/// Appends `EXISTS (...)` checking whether entry `<entry_id_expr>` belongs to any collection ID
/// in the JSON array `ids_json`.
pub fn append_entry_in_json_collection_ids(
    qb: &mut QueryBuilder<Sqlite>,
    entry_id_expr: &str,
    ids_json: &str,
) {
    qb.push(
        "EXISTS (SELECT 1 FROM collection_entries ce_mc \
         WHERE ce_mc.entry_id = ",
    )
    .push(entry_id_expr)
    .push(" AND ce_mc.collection_id IN (SELECT value FROM json_each(")
    .push_bind(ids_json.to_owned())
    .push(")))");
}

/// Appends a SQL case-insensitive substring match against `col_expr` using ASCII `LIKE` or
/// Unicode-aware `GLOB` when `raw_text` contains non-ASCII characters.
pub fn append_text_matches_substring(
    qb: &mut QueryBuilder<Sqlite>,
    col_expr: &str,
    raw_text: &str,
    like_pattern: &str,
) {
    if raw_text.is_ascii() {
        qb.push(col_expr).push(" LIKE ").push_bind(like_pattern.to_owned()).push(" ESCAPE '\\'");
    } else {
        let glob_pat = build_unicode_case_insensitive_glob_pattern(raw_text);
        qb.push(col_expr).push(" GLOB ").push_bind(glob_pat);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::ItemFilter;

    #[test]
    fn collection_token_matching_blocks_short_and_mid_word_false_positives() {
        assert!(!contains_collection_search_token("daily tech audio", "ai"));
        assert!(!contains_collection_search_token("airbnb", "ai"));
        assert!(contains_collection_search_token("ai weekly", "ai"));
        assert!(contains_collection_search_token("arxiv cs.ai", "ai"));
        assert!(contains_collection_search_token("ai/ml", "ai"));
        assert!(contains_collection_search_token("airbnb ai lab", "ai"));

        assert!(!contains_collection_search_token("algorithm weekly", "go"));
        assert!(!contains_collection_search_token("google news", "go"));
        assert!(contains_collection_search_token("go weekly", "go"));

        assert!(!contains_collection_search_token("stratechery", "a"));
        assert!(!contains_collection_search_token("apple", "a"));
        assert!(contains_collection_search_token("a list apart", "a"));
        assert!(contains_collection_search_token("q&a", "a"));

        assert!(!contains_collection_search_token("engineering blog", "in"));
        assert!(!contains_collection_search_token("linux", "in"));
        assert!(contains_collection_search_token("this week in rust", "in"));

        assert!(!contains_collection_search_token("startup news", "art"));
        assert!(!contains_collection_search_token("ai weekly", ""));
    }

    #[test]
    fn collection_token_matching_preserves_prefixes_punctuation_and_cjk() {
        assert!(contains_collection_search_token("stratechery", "strat"));
        assert!(contains_collection_search_token("vergecast", "verge"));
        assert!(contains_collection_search_token("research $o(n)$ & c++", "c++"));
        assert!(contains_collection_search_token("research o(n) & c++", "o(n)"));
        assert!(contains_collection_search_token("research $o(n)$ & c++", "$o(n)$"));
        assert!(contains_collection_search_token("llm-inference", "inference"));
        assert!(contains_collection_search_token("日本語ニュース", "ニュース"));
    }

    #[test]
    fn record_match_respects_boundaries_and_quoted_punctuation_phrases() {
        let terms = ItemFilter::tokenize_search_terms("AI safety");
        let mut matched = MatchedCollectionIds::with_term_count(terms.len());
        let mut daily_h = Vec::new();
        push_plain_and_raw_variants(&mut daily_h, "Daily Tech Audio", true);
        let mut ai_h = Vec::new();
        push_plain_and_raw_variants(&mut ai_h, "AI Weekly", true);

        matched.record_match("feed-daily", &daily_h, &terms);
        matched.record_match("feed-ai", &ai_h, &terms);
        assert!(matched.all_terms.is_empty(), "neither feed matches all terms");
        assert_eq!(matched.any_term, vec!["feed-ai"]);
        assert_eq!(matched.per_term[0], vec!["feed-ai"]);
        assert!(matched.per_term[1].is_empty(), "neither feed matches 'safety'");

        for (query, title) in [
            ("\"Cafés & Résumé\"", "Cafés & Résumé Weekly"),
            ("\"O(n) & C++\"", "Research $O(n)$ & C++"),
            ("\"Rock - Roll\"", "Classic Rock - Roll Radio"),
        ] {
            let phrase_terms = ItemFilter::tokenize_search_terms(query);
            assert_eq!(phrase_terms.len(), 1, "expected 1 phrase term for {query}");
            let mut phrase_matched = MatchedCollectionIds::with_term_count(phrase_terms.len());
            let mut h = Vec::new();
            push_plain_and_raw_variants(&mut h, title, true);
            phrase_matched.record_match("feed-1", &h, &phrase_terms);
            assert_eq!(
                phrase_matched.all_terms,
                vec!["feed-1"],
                "expected {query} to match {title:?}"
            );
        }
    }
}
