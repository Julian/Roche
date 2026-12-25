use roche_core::identity_norm::{fold_latin_diacritics_lowercase, normalize_nfc};
use sqlx::{QueryBuilder, Sqlite};

use super::ItemFilter;
use crate::db::search_sql::{self, MatchedCollectionIds};

pub const MAX_SEARCH_TERMS: usize = 8;
pub const MAX_SEARCH_QUERY_CHARS: usize = 256;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchTerm {
    /// FTS5 `MATCH` clause for this term (e.g. `("rust" OR "rust"*)`, `"distributed systems"`,
    /// or `("O" AND "n")`).
    pub fts_clause: String,
    /// SQL `LIKE` substring pattern escaped for `ESCAPE '\'`.
    pub like_pattern: String,
    /// NFC-normalized, quote/`#`-unwrapped token preserving internal punctuation and original
    /// diacritics (e.g. `"édith"`, `"afé"`, `"C++"`, `"O(n)"`, `"distributed systems"`).
    pub raw_token: String,
    /// Diacritic-folded, lowercased token preserving internal punctuation (e.g. `"edith"`,
    /// `"afe"`, `"c++"`, `"o(n)"`, `"distributed systems"`), used for Rust feed/tag/list matching.
    pub folded_token: String,
}

fn strip_token_wrappers(mut s: &str) -> &str {
    loop {
        let next = s.trim().trim_matches('"').trim_start_matches('#');
        if next.len() == s.len() {
            return next;
        }
        s = next;
    }
}

fn build_fts_clause_for_token(cleaned: &str) -> Option<String> {
    let words: Vec<&str> =
        cleaned.split(|c: char| !c.is_alphanumeric()).filter(|w| !w.is_empty()).collect();
    if words.is_empty() {
        return None;
    }
    let has_extra_punct = cleaned.chars().any(|c| !c.is_alphanumeric());
    let parts: Vec<String> = words
        .into_iter()
        .map(|word| {
            // Avoid runaway 1-char prefix wildcards like `"c"*` from `"c++"` or
            // `"O"* AND "n"*` from `"O(n)"` matching unrelated words like `"Cooking"`.
            if has_extra_punct && word.chars().count() == 1 {
                format!("\"{word}\"")
            } else {
                format!("(\"{word}\" OR \"{word}\"*)")
            }
        })
        .collect();
    if parts.len() == 1 {
        parts.into_iter().next()
    } else {
        Some(format!("({})", parts.join(" AND ")))
    }
}

fn push_unquoted_terms(terms: &mut Vec<SearchTerm>, segment: &str) {
    for piece in segment.split_whitespace() {
        let cleaned = strip_token_wrappers(piece);
        if cleaned.is_empty() || !cleaned.chars().any(char::is_alphanumeric) {
            continue;
        }
        let Some(fts_clause) = build_fts_clause_for_token(cleaned) else {
            continue;
        };
        let folded_token = fold_latin_diacritics_lowercase(cleaned);
        if folded_token.is_empty() {
            continue;
        }
        terms.push(SearchTerm {
            fts_clause,
            like_pattern: format!("%{}%", crate::db::escape_like_literal(cleaned)),
            raw_token: cleaned.to_owned(),
            folded_token,
        });
    }
}

impl ItemFilter {
    #[must_use]
    pub fn tokenize_search_terms(input: &str) -> Vec<SearchTerm> {
        let pre_bounded: String = input.trim().chars().take(MAX_SEARCH_QUERY_CHARS * 2).collect();
        let nfc = normalize_nfc(&pre_bounded);
        let bounded: String = nfc.chars().take(MAX_SEARCH_QUERY_CHARS).collect();
        let mut terms = Vec::new();
        let mut chars = bounded.chars().peekable();

        while let Some(&ch) = chars.peek() {
            if ch == '"' {
                chars.next();
                let mut phrase_buf = String::new();
                let mut closed = false;
                for next_ch in chars.by_ref() {
                    if next_ch == '"' {
                        closed = true;
                        break;
                    }
                    phrase_buf.push(next_ch);
                }
                let raw_phrase = strip_token_wrappers(&phrase_buf)
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ");
                let fts_words: Vec<&str> = phrase_buf
                    .split(|c: char| !c.is_alphanumeric())
                    .filter(|w| !w.is_empty())
                    .collect();
                let folded_token = fold_latin_diacritics_lowercase(&raw_phrase);
                if closed
                    && fts_words.len() > 1
                    && raw_phrase.chars().any(char::is_alphanumeric)
                    && !folded_token.is_empty()
                {
                    let fts_phrase = fts_words.join(" ");
                    terms.push(SearchTerm {
                        fts_clause: format!("\"{fts_phrase}\""),
                        like_pattern: format!("%{}%", crate::db::escape_like_literal(&raw_phrase)),
                        raw_token: raw_phrase,
                        folded_token,
                    });
                } else {
                    push_unquoted_terms(&mut terms, &phrase_buf);
                }
            } else {
                let mut unquoted_buf = String::new();
                while let Some(&next_ch) = chars.peek() {
                    if next_ch == '"' {
                        break;
                    }
                    unquoted_buf.push(next_ch);
                    chars.next();
                }
                push_unquoted_terms(&mut terms, &unquoted_buf);
            }
        }

        terms.truncate(MAX_SEARCH_TERMS);
        terms
    }

    #[must_use]
    pub(crate) fn join_fts_terms(terms: &[SearchTerm]) -> Option<String> {
        if terms.is_empty() {
            None
        } else {
            Some(terms.iter().map(|t| t.fts_clause.as_str()).collect::<Vec<_>>().join(" AND "))
        }
    }
}

fn append_multi_term_and_predicate(
    qb: &mut QueryBuilder<Sqlite>,
    entry_rowid_expr: &str,
    entry_id_expr: &str,
    search_terms: &[SearchTerm],
    matched_feeds: &MatchedCollectionIds,
    matched_tags: &MatchedCollectionIds,
) {
    qb.push("(");
    for (idx, term) in search_terms.iter().enumerate() {
        if idx > 0 {
            qb.push(" AND ");
        }
        qb.push("(")
            .push(entry_rowid_expr)
            .push(" IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ")
            .push_bind(term.fts_clause.clone())
            .push(")");
        if let Some(per_term_json) = matched_feeds.union_per_term_json(matched_tags, idx) {
            qb.push(" OR ");
            search_sql::append_entry_in_json_collection_ids(qb, entry_id_expr, &per_term_json);
        }
        qb.push(")");
    }
    qb.push(")");
}

/// Appends the `search_candidates(rowid) AS MATERIALIZED (...)` `UNION` CTE driving both main
/// item search and global simulcast sibling shadowing without scanning `entries`.
pub(super) fn append_search_candidates_cte(
    qb: &mut QueryBuilder<Sqlite>,
    fts_query: &str,
    search_terms: &[SearchTerm],
    matched_feeds: &MatchedCollectionIds,
    matched_tags: &MatchedCollectionIds,
) {
    let any_col_json = matched_feeds.union_any_term_json(matched_tags);
    qb.push(
        "search_candidates(rowid) AS MATERIALIZED (\
         SELECT rowid FROM entries_fts WHERE entries_fts MATCH ",
    )
    .push_bind(fts_query.to_owned());

    if let Some(ref any_json) = any_col_json {
        if search_terms.len() == 1 {
            qb.push(
                " UNION \
                 SELECT e_sc.rowid \
                 FROM collection_entries ce_sc \
                 JOIN entries e_sc ON e_sc.id = ce_sc.entry_id \
                 WHERE e_sc.merged_into_id IS NULL \
                   AND ce_sc.collection_id IN (SELECT value FROM json_each(",
            )
            .push_bind(any_json.clone())
            .push("))");
        } else {
            qb.push(
                " UNION \
                 SELECT e_sc.rowid \
                 FROM (SELECT DISTINCT ce_sc.entry_id \
                       FROM collection_entries ce_sc \
                       WHERE ce_sc.collection_id IN (SELECT value FROM json_each(",
            )
            .push_bind(any_json.clone())
            .push("))) col_e JOIN entries e_sc ON e_sc.id = col_e.entry_id WHERE e_sc.merged_into_id IS NULL AND ");

            let all_feeds_json = matched_feeds.all_terms_json();
            let all_tags_json = matched_tags.all_terms_json();
            if all_feeds_json.is_some() || all_tags_json.is_some() {
                qb.push("(");
                let wrote_shortcut = all_feeds_json.as_deref().is_some_and(|af_json| {
                    search_sql::append_entry_in_json_collection_ids(qb, "e_sc.id", af_json);
                    true
                });
                if let Some(at_json) = all_tags_json {
                    if wrote_shortcut {
                        qb.push(" OR ");
                    }
                    search_sql::append_entry_in_json_collection_ids(qb, "e_sc.id", &at_json);
                }
                qb.push(" OR ");
                append_multi_term_and_predicate(
                    qb,
                    "e_sc.rowid",
                    "e_sc.id",
                    search_terms,
                    matched_feeds,
                    matched_tags,
                );
                qb.push(")");
            } else {
                append_multi_term_and_predicate(
                    qb,
                    "e_sc.rowid",
                    "e_sc.id",
                    search_terms,
                    matched_feeds,
                    matched_tags,
                );
            }
        }
    }
    qb.push(")");
}
