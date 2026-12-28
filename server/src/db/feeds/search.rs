use std::{collections::HashMap, sync::LazyLock};

use roche_core::{
    identity_norm::fold_latin_diacritics_lowercase,
    math::strip_inline_math_delimiters,
    sort::{cmp_title_id_ignoring_articles, strip_leading_sort_article},
};
use sqlx::{SqliteConnection, SqlitePool};

use super::{Feed, FeedRepo, RawFeedRow, Result, build_feed_select_with_stats_sql};
use crate::{
    db::{
        ItemFilter,
        items::SearchTerm,
        search_sql::{MatchedCollectionIds, push_plain_and_raw_variants, push_unique_non_empty},
    },
    feeds::is_url_placeholder_feed_title,
};

static FEED_SELECT_BY_JSON_IDS_SQL: LazyLock<String> = LazyLock::new(|| {
    build_feed_select_with_stats_sql(
        Some(
            "target_feeds(collection_id) AS MATERIALIZED (
                 SELECT DISTINCT value FROM json_each(?)
             )",
        ),
        "fs_s.collection_id",
        "FROM feed_sources fs_s
    CROSS JOIN collection_entries ce ON ce.collection_id = fs_s.collection_id",
        "\n      AND fs_s.collection_id IN (SELECT collection_id FROM target_feeds)",
        "WHERE fs.collection_id IN (SELECT collection_id FROM target_feeds)
  AND e.merged_into_id IS NULL",
    )
});

#[derive(sqlx::FromRow)]
struct FeedSearchMetaRow {
    collection_id: String,
    feed_title: Option<String>,
    entry_title: String,
    feed_url: String,
    site_url: Option<String>,
    summary: Option<String>,
    is_active: bool,
}

#[derive(sqlx::FromRow)]
struct FeedTitleRow {
    collection_id: String,
    feed_title: Option<String>,
    entry_title: String,
    feed_url: String,
}

struct RankedFeedCandidate {
    id: String,
    tier: u8,
    is_active: bool,
    sort_title: String,
}

fn strip_http_scheme(url: &str) -> &str {
    let trimmed = url.trim();
    if trimmed.len() >= 8 && trimmed.as_bytes()[..8].eq_ignore_ascii_case(b"https://") {
        &trimmed[8..]
    } else if trimmed.len() >= 7 && trimmed.as_bytes()[..7].eq_ignore_ascii_case(b"http://") {
        &trimmed[7..]
    } else {
        trimmed
    }
}

fn rank_feed_candidate(
    row: FeedSearchMetaRow,
    tokens: &[String],
    normalized_query: &str,
) -> Option<RankedFeedCandidate> {
    let real_title = FeedRepo::resolve_real_feed_title(
        row.feed_title.as_deref(),
        &row.entry_title,
        &row.feed_url,
    );

    let mut title_haystacks = Vec::with_capacity(2);
    if let Some(title) = real_title {
        push_plain_and_raw_variants(&mut title_haystacks, title, true);
    }

    let mut secondary_haystacks = Vec::with_capacity(4);
    push_unique_non_empty(
        &mut secondary_haystacks,
        fold_latin_diacritics_lowercase(strip_http_scheme(&row.feed_url)),
    );
    if let Some(site_url) = row.site_url.as_deref().map(strip_http_scheme).filter(|s| !s.is_empty())
    {
        push_unique_non_empty(&mut secondary_haystacks, fold_latin_diacritics_lowercase(site_url));
    }
    if let Some(summary) = row.summary.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        push_plain_and_raw_variants(&mut secondary_haystacks, summary, true);
    }

    let all_tokens_match_any_field = tokens.iter().all(|tok| {
        title_haystacks.iter().any(|h| h.contains(tok.as_str()))
            || secondary_haystacks.iter().any(|h| h.contains(tok.as_str()))
    });
    if !all_tokens_match_any_field {
        return None;
    }

    let tier = if title_haystacks.iter().any(|h| {
        h == normalized_query || strip_leading_sort_article(h.as_str()) == normalized_query
    }) {
        0
    } else if title_haystacks.iter().any(|h| {
        h.starts_with(normalized_query)
            || strip_leading_sort_article(h.as_str()).starts_with(normalized_query)
    }) {
        1
    } else if !title_haystacks.is_empty()
        && tokens.iter().all(|tok| title_haystacks.iter().any(|h| h.contains(tok.as_str())))
    {
        2
    } else {
        3
    };

    let sort_title = real_title.map_or_else(|| row.feed_url, strip_inline_math_delimiters);

    Some(RankedFeedCandidate { id: row.collection_id, tier, is_active: row.is_active, sort_title })
}

impl FeedRepo<'_> {
    /// Resolves a feed's genuine human title (`feed_sources.feed_title` first, falling back to
    /// `entries.title` only when `feed_title` is blank/placeholder), returning `None` for untitled
    /// feeds whose only title is a URL placeholder.
    #[must_use]
    pub(crate) fn resolve_real_feed_title<'a>(
        feed_title: Option<&'a str>,
        entry_title: &'a str,
        feed_url: &str,
    ) -> Option<&'a str> {
        let clean_feed = feed_title
            .map(str::trim)
            .filter(|t| !t.is_empty() && !is_url_placeholder_feed_title(t, feed_url));
        if clean_feed.is_some() {
            return clean_feed;
        }
        let trimmed_entry = entry_title.trim();
        (!trimmed_entry.is_empty() && !is_url_placeholder_feed_title(trimmed_entry, feed_url))
            .then_some(trimmed_entry)
    }

    /// Evaluates `terms` once in Rust against all live subscribed feed titles (excluding untitled
    /// URL-placeholder feeds and merged rows) using Unicode diacritic folding and inline-math
    /// delimiter stripping.
    pub(crate) async fn find_matching_feed_ids_in_pool(
        pool: &SqlitePool,
        terms: &[SearchTerm],
    ) -> Result<MatchedCollectionIds> {
        if terms.is_empty() {
            return Ok(MatchedCollectionIds::default());
        }
        let mut conn = pool.acquire().await?;
        Ok(Self::find_matching_feed_ids_in_conn(&mut conn, terms).await?)
    }

    #[cfg(test)]
    pub(crate) async fn find_matching_feed_ids(
        &self,
        terms: &[SearchTerm],
    ) -> Result<MatchedCollectionIds> {
        Self::find_matching_feed_ids_in_pool(self.pool, terms).await
    }

    /// Transaction/connection-scoped variant of [`Self::find_matching_feed_ids`].
    pub(crate) async fn find_matching_feed_ids_in_conn(
        conn: &mut SqliteConnection,
        terms: &[SearchTerm],
    ) -> std::result::Result<MatchedCollectionIds, sqlx::Error> {
        if terms.is_empty() {
            return Ok(MatchedCollectionIds::default());
        }
        let rows: Vec<FeedTitleRow> = sqlx::query_as(
            "SELECT fs.collection_id,
                    fs.feed_title,
                    e.title AS entry_title,
                    fs.feed_url
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE e.merged_into_id IS NULL",
        )
        .fetch_all(&mut *conn)
        .await?;

        let mut matched = MatchedCollectionIds::with_term_count(terms.len());
        let mut haystacks = Vec::with_capacity(2);
        for row in rows {
            let Some(real_title) = Self::resolve_real_feed_title(
                row.feed_title.as_deref(),
                &row.entry_title,
                &row.feed_url,
            ) else {
                continue;
            };
            haystacks.clear();
            push_plain_and_raw_variants(&mut haystacks, real_title, true);
            matched.record_match(&row.collection_id, &haystacks, terms);
        }
        Ok(matched)
    }

    /// Searches all subscribed feeds (RSS, Podcast, `YouTube`, arXiv; both active and paused) using
    /// Unicode-aware, diacritic-folding, math-delimiter-stripped multi-token & substring matching,
    /// hydrating full [`Feed`] statistics only for the top `limit` ranked matches.
    pub async fn search(&self, query: &str, limit: usize) -> Result<Vec<Feed>> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let tokens: Vec<String> =
            ItemFilter::tokenize_search_terms(query).into_iter().map(|t| t.folded_token).collect();
        if tokens.is_empty() {
            return Ok(Vec::new());
        }
        let normalized_query = tokens.join(" ");

        let mut tx = crate::db::begin_read(self.pool).await?;
        let meta_rows: Vec<FeedSearchMetaRow> = sqlx::query_as(
            "SELECT fs.collection_id,
                    fs.feed_title,
                    e.title AS entry_title,
                    fs.feed_url,
                    fs.site_url,
                    e.summary,
                    fs.is_active
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE e.merged_into_id IS NULL",
        )
        .fetch_all(tx.conn())
        .await?;

        let mut ranked: Vec<RankedFeedCandidate> = meta_rows
            .into_iter()
            .filter_map(|row| rank_feed_candidate(row, &tokens, &normalized_query))
            .collect();
        if ranked.is_empty() {
            tx.commit().await?;
            return Ok(Vec::new());
        }

        ranked.sort_by(|a, b| {
            a.tier.cmp(&b.tier).then_with(|| b.is_active.cmp(&a.is_active)).then_with(|| {
                cmp_title_id_ignoring_articles(&a.sort_title, &a.id, &b.sort_title, &b.id)
            })
        });
        ranked.truncate(limit);

        let ordered_ids: Vec<String> = ranked.into_iter().map(|c| c.id).collect();
        let ids_json = serde_json::to_string(&ordered_ids).unwrap_or_else(|_| "[]".to_owned());

        let raw_rows: Vec<RawFeedRow> =
            sqlx::query_as(sqlx::AssertSqlSafe(FEED_SELECT_BY_JSON_IDS_SQL.as_str()))
                .bind(&ids_json)
                .fetch_all(tx.conn())
                .await?;
        tx.commit().await?;

        let mut by_id: HashMap<String, Feed> = HashMap::with_capacity(raw_rows.len());
        for raw in raw_rows {
            let feed = Feed::try_from(raw)?;
            by_id.insert(feed.id.clone(), feed);
        }

        let mut out = Vec::with_capacity(ordered_ids.len());
        for id in ordered_ids {
            if let Some(feed) = by_id.remove(&id) {
                out.push(feed);
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use url::Url;

    use crate::{
        db::{ContentType, CreateFeedParams, Db, FeedType, ItemFilter, NewItem},
        domain::ConsumptionStatus,
    };

    #[tokio::test]
    async fn feed_search_matches_all_types_tiers_unicode_math_punctuation_and_stats() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feeds = db.feeds();

        let exact_article = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://verge.example.com/rss.xml").unwrap(),
                Some("The Verge"),
                Some("Technology news and reviews"),
            )
            .await
            .unwrap();
        let prefix_feed = feeds
            .create(
                FeedType::Podcast,
                &Url::parse("https://pod.example.com/vergecast.xml").unwrap(),
                Some("Vergecast"),
                Some("Weekly tech podcast"),
            )
            .await
            .unwrap();
        let paused_prefix = feeds
            .create(
                FeedType::Youtube,
                &Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UCverge123")
                    .unwrap(),
                Some("Verge Video Archive"),
                Some("Paused channel"),
            )
            .await
            .unwrap();
        feeds
            .update_with_options(
                &paused_prefix.id,
                crate::db::UpdateFeedParams {
                    is_active: Some(false),
                    ..crate::db::UpdateFeedParams::default()
                },
            )
            .await
            .unwrap();
        let substring_feed = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://notes.example.com/substack.xml").unwrap(),
                Some("Substack Notes"),
                Some("Essays on Verge and media"),
            )
            .await
            .unwrap();
        let url_desc_feed = feeds
            .create_with_params(
                FeedType::Arxiv,
                &Url::parse("https://export.arxiv.org/rss/cs.AI").unwrap(),
                CreateFeedParams {
                    title: Some("Research $O(n)$ & C++"),
                    description: Some("Daily papers on Verge algorithms"),
                    site_url: Some("https://arxiv.org/list/cs.AI/recent"),
                    poll_interval: 30,
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let cafe_feed = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://cafe.example.com/feed.xml").unwrap(),
                Some("CAFÉ WEEKLY"),
                Some("Culture & coffee"),
            )
            .await
            .unwrap();
        let untitled_url_feed = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://ars-technica.example.com/rss.xml").unwrap(),
                None,
                None,
            )
            .await
            .unwrap();

        // Add items to `exact_article` so we verify full hydrated stats on returned feeds.
        let i1 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&exact_article.id),
                title: "First story",
                url: &Url::parse("https://verge.example.com/1").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let i2 = db
            .items()
            .create(&NewItem {
                feed_id: Some(&exact_article.id),
                title: "Second story",
                url: &Url::parse("https://verge.example.com/2").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&i2.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        assert_ne!(i1.id, i2.id);

        // Blank, whitespace, and punctuation-only queries return empty.
        for empty_q in ["", "   ", "###", "/", ":", "://", ".", "-", "\"\"", "#\"#\""] {
            assert!(
                feeds.search(empty_q, 10).await.unwrap().is_empty(),
                "expected empty result for {empty_q:?}"
            );
        }
        assert!(feeds.search("verge", 0).await.unwrap().is_empty());

        // URL scheme prefixes ("https" / "http") must not match every feed.
        assert!(feeds.search("https", 10).await.unwrap().is_empty());
        assert!(feeds.search("http", 10).await.unwrap().is_empty());

        // Tier ordering for "verge":
        // Tier 0: "The Verge" (exact match ignoring leading "the ")
        // Tier 1 (active): "Vergecast" (prefix)
        // Tier 1 (paused): "Verge Video Archive" (prefix, paused after active)
        // Tier 3 (description): "Research $O(n)$ & C++", "Substack Notes" (sorted ignoring articles)
        let verge_hits = feeds.search("verge", 10).await.unwrap();
        let verge_ids: Vec<&str> = verge_hits.iter().map(|f| f.id.as_str()).collect();
        assert_eq!(
            verge_ids,
            vec![
                exact_article.id.as_str(),
                prefix_feed.id.as_str(),
                paused_prefix.id.as_str(),
                url_desc_feed.id.as_str(),
                substring_feed.id.as_str(),
            ]
        );
        // Hydrated stats are accurate on matched feeds.
        assert_eq!(verge_hits[0].entry_count, 2);
        assert_eq!(verge_hits[0].unread_count, 1);
        assert_eq!(verge_hits[0].consumed_count, 1);
        assert!(!verge_hits[2].is_active);

        // Respects limit while preserving top-ranked order.
        let top_two = feeds.search("verge", 2).await.unwrap();
        assert_eq!(
            top_two.iter().map(|f| f.id.as_str()).collect::<Vec<_>>(),
            vec![exact_article.id.as_str(), prefix_feed.id.as_str()]
        );

        // Substring match ("stack" -> "Substack Notes").
        let sub_hits = feeds.search("stack", 10).await.unwrap();
        assert_eq!(sub_hits.len(), 1);
        assert_eq!(sub_hits[0].id, substring_feed.id);

        // Unicode case, diacritic, and NFD decomposition folding.
        for q in ["café", "cafe", "#CAFÉ weekly", "Cafe\u{0301}"] {
            let hits = feeds.search(q, 10).await.unwrap();
            assert_eq!(hits.len(), 1, "expected match for query {q:?}");
            assert_eq!(hits[0].id, cafe_feed.id);
        }

        // Inline math delimiters stripped + punctuation preserved ("O(n)", "c++", "cs.AI").
        for q in ["O(n)", "$O(n)$", "c++", "cs.AI", "research c++"] {
            let hits = feeds.search(q, 10).await.unwrap();
            assert_eq!(hits.len(), 1, "expected match for query {q:?}");
            assert_eq!(hits[0].id, url_desc_feed.id);
        }

        // Untitled feed matches via its URL in `FeedRepo::search` (Tier 3),
        // but NEVER matches `find_matching_feed_ids` (no URL placeholder pollution).
        let url_hits = feeds.search("ars-technica", 10).await.unwrap();
        assert_eq!(url_hits.len(), 1);
        assert_eq!(url_hits[0].id, untitled_url_feed.id);
        for url_token in ["rss", "xml", "https", "com", "ars-technica"] {
            let terms = ItemFilter::tokenize_search_terms(url_token);
            let matched = feeds.find_matching_feed_ids(&terms).await.unwrap();
            assert!(
                !matched.any_term.contains(&untitled_url_feed.id),
                "untitled feed must not match title token {url_token:?}"
            );
        }
    }

    #[tokio::test]
    async fn feed_search_ignores_stale_entry_title_and_excludes_deleted_and_merged_feeds() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feeds = db.feeds();

        let renamed = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://renamed.example.com/rss").unwrap(),
                Some("Current Feed Title"),
                None,
            )
            .await
            .unwrap();
        // Simulate stale `entries.title` diverging from `feed_sources.feed_title`.
        sqlx::query("UPDATE entries SET title = 'Ghost Legacy Name' WHERE id = ?")
            .bind(&renamed.id)
            .execute(db.pool())
            .await
            .unwrap();
        assert!(feeds.search("Ghost Legacy", 10).await.unwrap().is_empty());
        assert_eq!(feeds.search("Current Feed", 10).await.unwrap().len(), 1);

        let merged_target = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://target.example.com/rss").unwrap(),
                Some("Surviving Feed"),
                None,
            )
            .await
            .unwrap();
        let merged_source = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://merged.example.com/rss").unwrap(),
                Some("Merged Duplicate Feed"),
                None,
            )
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
            .bind(&merged_target.id)
            .bind(&merged_source.id)
            .execute(db.pool())
            .await
            .unwrap();
        assert!(feeds.search("Merged Duplicate", 10).await.unwrap().is_empty());
        let merged_terms = ItemFilter::tokenize_search_terms("Merged Duplicate");
        assert!(
            feeds.find_matching_feed_ids(&merged_terms).await.unwrap().any_term.is_empty(),
            "merged feed must not match find_matching_feed_ids"
        );

        feeds.delete(&renamed.id).await.unwrap();
        assert!(feeds.search("Current Feed", 10).await.unwrap().is_empty());
    }

    #[tokio::test]
    async fn feed_search_ranks_title_token_match_above_url_and_sorts_ignoring_articles() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let feeds = db.feeds();

        let feed_the_b = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://one.example.com/rss").unwrap(),
                Some("The Bravo Rust Weekly"),
                None,
            )
            .await
            .unwrap();
        let feed_a = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://two.example.com/rss").unwrap(),
                Some("Alpha Rust Weekly"),
                None,
            )
            .await
            .unwrap();
        let feed_url_only = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://rust-weekly.example.com/rss").unwrap(),
                Some("Systems Notes"),
                None,
            )
            .await
            .unwrap();
        let feed_exact = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://three.example.com/rss").unwrap(),
                Some("Rust Weekly"),
                None,
            )
            .await
            .unwrap();

        let hits = feeds.search("rust weekly", 10).await.unwrap();
        assert_eq!(
            hits.iter().map(|f| f.id.as_str()).collect::<Vec<_>>(),
            vec![
                feed_exact.id.as_str(),
                feed_a.id.as_str(),
                feed_the_b.id.as_str(),
                feed_url_only.id.as_str(),
            ]
        );

        // Quoted phrases with standalone punctuation and collapsed-whitespace summaries match.
        let punct_feed = feeds
            .create(
                FeedType::Rss,
                &Url::parse("https://cafes.example.com/feed").unwrap(),
                Some("Cafés & Résumé Weekly"),
                Some("Deep\n  dives   into  systems"),
            )
            .await
            .unwrap();
        for q in ["\"Cafés & Résumé\"", "\"deep dives into\""] {
            let matched = feeds.search(q, 10).await.unwrap();
            assert_eq!(matched.len(), 1, "expected FeedRepo::search match for {q}");
            assert_eq!(matched[0].id, punct_feed.id);
        }
    }
}
