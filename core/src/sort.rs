use std::cmp::Ordering;

const LEADING_ARTICLES: [&[u8]; 3] = [b"the ", b"an ", b"a "];

fn strip_leading_sort_article_with<'a>(
    trimmed: &'a str,
    trim_rest: impl FnOnce(&'a str) -> &'a str,
) -> &'a str {
    let bytes = trimmed.as_bytes();
    let Some(after_article) = LEADING_ARTICLES.into_iter().find_map(|prefix| {
        bytes
            .get(..prefix.len())
            .is_some_and(|head| head.eq_ignore_ascii_case(prefix))
            .then(|| &trimmed[prefix.len()..])
    }) else {
        return trimmed;
    };
    let rest = trim_rest(after_article);
    if rest.is_empty() { trimmed } else { rest }
}

/// Strips a single leading English article (`"the "`, `"an "`, or `"a "`) from a trimmed title.
///
/// Case-insensitive; trims any spaces immediately following the article and returns the trimmed
/// original title unchanged when stripping would leave an empty string.
#[must_use]
pub fn strip_leading_sort_article(title: &str) -> &str {
    strip_leading_sort_article_with(title.trim(), str::trim_start)
}

/// Strips a single leading English article using `SQLite`'s ASCII-space `TRIM`/`LTRIM` semantics
/// so Rust comparisons match `SQLite` keyset pagination and `ORDER BY` expressions identically.
#[must_use]
pub(crate) fn strip_leading_sort_article_sqlite(title: &str) -> &str {
    strip_leading_sort_article_with(title.trim_matches(' '), |s| s.trim_start_matches(' '))
}

/// Computes the lowercased article-ignoring primary sort key for `title`.
#[must_use]
pub(crate) fn sort_title_key(title: &str) -> String {
    strip_leading_sort_article(title).to_lowercase()
}

/// Computes the `SQLite`-parity ASCII-lowercased article-ignoring primary sort key for `title`.
#[must_use]
pub fn sort_title_key_sqlite(title: &str) -> String {
    strip_leading_sort_article_sqlite(title).to_ascii_lowercase()
}

/// Compares two titles ignoring a single leading English article (`"the "`, `"an "`, `"a "`).
///
/// Ties are broken lexicographically on the full lowercased title (e.g. `"Beatles"` before
/// `"The Beatles"`, `"The Web"` before `"Web"`).
#[must_use]
pub fn cmp_title_ignoring_articles(a: &str, b: &str) -> Ordering {
    sort_title_key(a).cmp(&sort_title_key(b)).then_with(|| a.to_lowercase().cmp(&b.to_lowercase()))
}

/// Compares two `(title, id)` pairs using [`cmp_title_ignoring_articles`] and breaking remaining
/// ties by `id`.
#[must_use]
pub fn cmp_title_id_ignoring_articles(
    a_title: &str,
    a_id: &str,
    b_title: &str,
    b_id: &str,
) -> Ordering {
    cmp_title_ignoring_articles(a_title, b_title).then_with(|| a_id.cmp(b_id))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_leading_article_handles_english_articles_and_edge_cases() {
        assert_eq!(strip_leading_sort_article("The Beatles"), "Beatles");
        assert_eq!(strip_leading_sort_article("Beatles"), "Beatles");
        assert_eq!(strip_leading_sort_article("  The   Strokes "), "Strokes");
        assert_eq!(strip_leading_sort_article("THE VELVET UNDERGROUND"), "VELVET UNDERGROUND");
        assert_eq!(strip_leading_sort_article("A Clockwork Orange"), "Clockwork Orange");
        assert_eq!(strip_leading_sort_article("An American Tail"), "American Tail");
        assert_eq!(strip_leading_sort_article("The"), "The");
        assert_eq!(strip_leading_sort_article("The   "), "The");
        assert_eq!(strip_leading_sort_article("A"), "A");
        assert_eq!(strip_leading_sort_article("An"), "An");
        assert_eq!(strip_leading_sort_article("There Will Be Blood"), "There Will Be Blood");
        assert_eq!(strip_leading_sort_article("Ant-Man"), "Ant-Man");
        assert_eq!(strip_leading_sort_article("A-ha"), "A-ha");
        assert_eq!(strip_leading_sort_article("The The"), "The");
        assert_eq!(strip_leading_sort_article("A A"), "A");
        assert_eq!(strip_leading_sort_article("The A Team"), "A Team");
        assert_eq!(strip_leading_sort_article("Die Hard"), "Die Hard");
        assert_eq!(strip_leading_sort_article("La La Land"), "La La Land");
        assert_eq!(strip_leading_sort_article("Los Angeles"), "Los Angeles");
        assert_eq!(strip_leading_sort_article("El Camino"), "El Camino");
        assert_eq!(strip_leading_sort_article(""), "");
        assert_eq!(strip_leading_sort_article("   "), "");
    }

    #[test]
    fn sort_title_key_and_comparisons_establish_deterministic_total_order() {
        assert_eq!(sort_title_key("The Beatles"), "beatles");
        assert_eq!(sort_title_key("Beatles"), "beatles");
        assert_eq!(sort_title_key("  The   Strokes "), "strokes");
        assert_eq!(sort_title_key("A Clockwork Orange"), "clockwork orange");
        assert_eq!(sort_title_key("An American Tail"), "american tail");
        assert_eq!(sort_title_key("The"), "the");
        assert_eq!(sort_title_key("A"), "a");
        assert_eq!(sort_title_key("An"), "an");
        assert_eq!(sort_title_key("There Will Be Blood"), "there will be blood");
        assert_eq!(sort_title_key("Ant-Man"), "ant-man");
        assert_eq!(sort_title_key("A-ha"), "a-ha");

        // Full-lowercased-title tie-break: "beatles" < "the beatles", while "the web" < "web".
        assert_eq!(cmp_title_ignoring_articles("Beatles", "The Beatles"), Ordering::Less);
        assert_eq!(cmp_title_ignoring_articles("The Beatles", "Beatles"), Ordering::Greater);
        assert_eq!(cmp_title_ignoring_articles("The Web", "Web"), Ordering::Less);
        assert_eq!(cmp_title_ignoring_articles("The Beatles", "the beatles"), Ordering::Equal);
        assert_eq!(
            cmp_title_id_ignoring_articles("The Beatles", "id-1", "the beatles", "id-2"),
            Ordering::Less
        );

        let mut titles = [
            "The Strokes",
            "There Will Be Blood",
            "The Beatles",
            "Beatles",
            "A-ha",
            "An American Tail",
            "Ant-Man",
            "A Clockwork Orange",
            "The",
            "A",
            "An",
            "Die Hard",
            "La La Land",
        ];
        titles.sort_by(|a, b| cmp_title_ignoring_articles(a, b));
        assert_eq!(
            titles,
            [
                "A",
                "A-ha",
                "An American Tail",
                "An",
                "Ant-Man",
                "Beatles",
                "The Beatles",
                "A Clockwork Orange",
                "Die Hard",
                "La La Land",
                "The Strokes",
                "The",
                "There Will Be Blood",
            ]
        );
    }

    #[test]
    fn sqlite_key_helper_matches_ascii_case_and_space_trimming() {
        assert_eq!(sort_title_key_sqlite("  The   Beatles "), "beatles");
        assert_eq!(sort_title_key_sqlite("The Édith"), "Édith");
        assert_eq!(sort_title_key_sqlite("The"), "the");
        assert_eq!(sort_title_key_sqlite("An Awesome Wave"), "awesome wave");
        assert_eq!(sort_title_key_sqlite("A Tribe Called Quest"), "tribe called quest");
    }
}
