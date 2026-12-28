use std::collections::HashSet;

use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    HAS_AUDIO_SELF_SQL_I, HAS_LINKED_AUDIO_SQL_I, HAS_LINKED_PODCAST_SQL_I, IS_ANY_FEED_ITEM_SQL,
    IS_FEED_INBOX_ITEM_SQL, IS_GROUP_CONSUMED_SQL_I, IS_GROUP_DISMISSED_SQL_I,
    IS_IN_ANY_WANT_QUEUE_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_SIB, IS_LIVE_ITEM_SQL,
    IS_LIVE_SIBLING_SQL, IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I, IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I,
    Item, ItemContentProjection, ItemFilter, ItemPage, ItemRepo, SIBLING_HIGHER_PRIORITY_SQL_I,
    SIBLING_IS_FEED_INBOX_SQL, SIBLING_IS_HIDDEN_FEED_SQL, has_linked_content_type_sql_i,
    item_select_query_builder, push_item_select_projection,
};
use crate::db::{
    DbResult as Result, IN_PROGRESS_MIN_PROGRESS, ItemSortField, ItemStatusFilter,
    READER_AUTO_READ_THRESHOLD, SortOrder,
    group_state_cte::{
        CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL, CTE_IS_GROUP_CONSUMED_I_SQL,
        CTE_IS_GROUP_DISMISSED_I_SQL, CTE_NOT_GLOBAL_INBOX_SHADOWED_I_SQL,
        CTE_NOT_GROUP_CONSUMED_I_SQL, CTE_NOT_GROUP_DISMISSED_I_SQL, CTE_NOT_PROP_DISMISSED_I_SQL,
        CTE_NOT_REBROADCAST_SHADOWED_I_SQL, GLOBAL_INBOX_UNREAD_CTES, GroupStateCteSet,
        IN_PROGRESS_CANDIDATES_CTE_SQL,
    },
};
#[cfg(test)]
use crate::db::{InboxState, ItemStatus};

impl ItemRepo<'_> {
    pub async fn get(&self, id: &str) -> Result<Option<Item>> {
        let mut qb = item_select_query_builder(ItemContentProjection::Full);
        qb.push(" WHERE i.id = ")
            .push_bind(id)
            .push(" AND i.merged_into_id IS NULL AND ")
            .push(IS_LIVE_ITEM_SQL);
        Ok(qb.build_query_as::<Item>().fetch_optional(self.pool).await?)
    }

    /// Loads the parsed `entries.metadata_json` object for a live item, returning `None` when the
    /// stored JSON is empty (`"{}"`) or missing.
    pub async fn get_metadata(&self, id: &str) -> Result<Option<serde_json::Value>> {
        let raw: Option<String> = sqlx::query_scalar(
            "SELECT metadata_json FROM entries WHERE id = ? AND merged_into_id IS NULL",
        )
        .bind(id)
        .fetch_optional(self.pool)
        .await?;
        let parsed = raw
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && *s != "{}")
            .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok())
            .filter(|v| v.as_object().is_some_and(|obj| !obj.is_empty()));
        Ok(parsed)
    }

    /// Returns the subset of `ids` that currently exist as live reader items (matching `get`).
    pub async fn existing_ids(&self, ids: &[String]) -> Result<HashSet<String>> {
        self.filter_existing_live_ids(ids, false).await
    }

    /// Returns the subset of `ids` that are live reader items AND have readable content or a
    /// canonical URL (i.e. `url IS NOT NULL`, `entry_content` exists, or local `entry_media`
    /// exists), preventing title-only catalog entries without content from showing broken reader
    /// links while allowing URL-less local PDFs/HTML documents to open in Reader.
    pub async fn reader_openable_ids(&self, ids: &[String]) -> Result<HashSet<String>> {
        self.filter_existing_live_ids(ids, true).await
    }

    async fn filter_existing_live_ids(
        &self,
        ids: &[String],
        require_source_or_content: bool,
    ) -> Result<HashSet<String>> {
        if ids.is_empty() {
            return Ok(HashSet::new());
        }
        let mut unique_ids: Vec<&str> = Vec::with_capacity(ids.len());
        let mut seen = HashSet::with_capacity(ids.len());
        for id in ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed) {
                unique_ids.push(trimmed);
            }
        }
        if unique_ids.is_empty() {
            return Ok(HashSet::new());
        }

        let mut conn = self.pool.acquire().await?;
        let suffix = if require_source_or_content {
            format!(
                ") AND i.merged_into_id IS NULL AND {IS_LIVE_ITEM_SQL} \
                 AND (i.url IS NOT NULL OR ec.content_html_zstd IS NOT NULL OR NULLIF(TRIM(ec.content_html), '') IS NOT NULL \
                 OR EXISTS (SELECT 1 FROM entry_media em WHERE em.entry_id = i.id AND em.local_path IS NOT NULL))"
            )
        } else {
            format!(") AND i.merged_into_id IS NULL AND {IS_LIVE_ITEM_SQL}")
        };
        let found: Vec<String> = crate::db::query_util::fetch_chunked_scalar_by_ids(
            &mut conn,
            &unique_ids,
            "SELECT i.id
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.id IN (",
            &suffix,
        )
        .await?;
        Ok(found.into_iter().collect())
    }

    #[cfg(test)]
    pub async fn list(
        &self,
        status: Option<ItemStatus>,
        feed_id: Option<&str>,
        limit: Option<usize>,
    ) -> Result<Vec<Item>> {
        let mut conn = self.pool.acquire().await?;
        Self::list_in_tx(&mut conn, status, feed_id, limit).await
    }

    #[cfg(test)]
    pub(crate) async fn list_in_tx(
        conn: &mut SqliteConnection,
        status: Option<ItemStatus>,
        feed_id: Option<&str>,
        limit: Option<usize>,
    ) -> Result<Vec<Item>> {
        let mut qb = item_select_query_builder(ItemContentProjection::List);
        qb.push(" WHERE i.merged_into_id IS NULL AND ");
        if status.is_some() || feed_id.is_some() {
            qb.push("es.inbox_state IN ('unread', 'dismissed')");
        } else {
            qb.push(IS_LIVE_ITEM_SQL);
        }
        if let Some(s) = status {
            qb.push(" AND es.inbox_state = ").push_bind(InboxState::from(s));
        }
        if let Some(f) = feed_id {
            qb.push(
                " AND EXISTS (SELECT 1 FROM collection_entries ce_f WHERE ce_f.entry_id = i.id AND ce_f.collection_id = ",
            )
            .push_bind(f)
            .push(")");
        }
        qb.push(" ORDER BY COALESCE(i.published_at, i.created_at) DESC, i.id DESC");
        if let Some(l) = limit {
            qb.push(" LIMIT ").push_bind(i64::try_from(l).unwrap_or(i64::MAX));
        }

        Ok(qb.build_query_as::<Item>().fetch_all(conn).await?)
    }

    #[cfg(test)]
    pub async fn list_filtered(&self, filter: &ItemFilter) -> Result<Vec<Item>> {
        Ok(self.list_filtered_page(filter).await?.items)
    }

    pub async fn list_filtered_page(&self, filter: &ItemFilter) -> Result<ItemPage> {
        let per_page = filter.per_page.unwrap_or(50).clamp(1, 200);
        let page = filter.page.unwrap_or(1).max(1);
        let offset = page.saturating_sub(1).saturating_mul(per_page);
        let fetch_limit = per_page.saturating_add(1);

        let trimmed_search = filter.search.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let search_terms = trimmed_search.map_or_default(ItemFilter::tokenize_search_terms);
        let fts_query = ItemFilter::join_fts_terms(&search_terms);
        if trimmed_search.is_some() && fts_query.is_none() {
            // Punctuation-only queries cannot match word/feed/tag tokens; fail closed immediately.
            return Ok(ItemPage { items: Vec::new(), page, per_page, has_more: false });
        }

        let sort_by_relevance = fts_query.is_some()
            && matches!(filter.sort, None | Some(ItemSortField::Relevance))
            && !(filter.in_progress_only == Some(true) && filter.sort.is_none());
        let fts_meta_query = if sort_by_relevance {
            crate::db::search_sql::build_scoped_fts_query(&search_terms, "title creators")
        } else {
            None
        };

        let proj = if filter.include_content == Some(false) {
            ItemContentProjection::MetadataOnly
        } else {
            ItemContentProjection::List
        };
        // Two-phase paginate-then-hydrate CTE: filter, sort, and LIMIT to at most `per_page + 1`
        // IDs first using only the joins needed by the active predicates, then hydrate correlated
        // subqueries (`fs_primary`, `entry_media`, `tag_names`, `json_each`, `entry_content`) only
        // for the returned page rows instead of every matching row in the inbox.
        let plan = ListFilteredPlan::for_filter(filter, fts_query.is_some());

        let mut read_tx =
            if fts_query.is_some() { Some(crate::db::begin_read(self.pool).await?) } else { None };
        let (matched_feeds, matched_tags) = if let Some(tx) = read_tx.as_mut() {
            let feeds =
                crate::db::FeedRepo::find_matching_feed_ids_in_conn(tx.conn(), &search_terms)
                    .await?;
            let tags =
                crate::db::search_sql::find_matching_tag_ids_in_conn(tx.conn(), &search_terms)
                    .await?;
            (feeds, tags)
        } else {
            (
                crate::db::search_sql::MatchedCollectionIds::default(),
                crate::db::search_sql::MatchedCollectionIds::default(),
            )
        };

        let all_feeds_json = matched_feeds.all_terms_json();
        let any_feeds_json =
            (search_terms.len() > 1).then(|| matched_feeds.any_term_json()).flatten();
        let fts_any_meta_query = if sort_by_relevance && any_feeds_json.is_some() {
            crate::db::search_sql::build_scoped_fts_or_query(&search_terms, "title creators")
        } else {
            None
        };

        let search_ctx = ItemPageSearchContext {
            search_terms: &search_terms,
            fts_query: fts_query.as_deref(),
            fts_meta_query: fts_meta_query.as_deref(),
            fts_any_meta_query: fts_any_meta_query.as_deref(),
            matched_feeds: &matched_feeds,
            matched_tags: &matched_tags,
            all_feeds_json: all_feeds_json.as_deref(),
            any_feeds_json: any_feeds_json.as_deref(),
        };

        let mut qb = build_list_filtered_page_qb(
            "",
            filter,
            &search_ctx,
            plan,
            PageWindow { fetch_limit, offset, proj },
        );

        let mut items = if let Some(mut tx) = read_tx {
            let rows = qb.build_query_as::<Item>().fetch_all(tx.conn()).await?;
            tx.commit().await?;
            rows
        } else {
            qb.build_query_as::<Item>().fetch_all(self.pool).await?
        };
        let has_more = items.len() > per_page;
        items.truncate(per_page);
        Ok(ItemPage { items, page, per_page, has_more })
    }

    pub async fn count_unread(&self) -> Result<i64> {
        let count = self
            .unread_count_cache
            .get_or_load(self.pool, |conn| Box::pin(ItemRepo::<'static>::count_unread_in_tx(conn)))
            .await?;
        Ok(*count)
    }

    pub(crate) async fn count_unread_in_tx(conn: &mut SqliteConnection) -> Result<i64> {
        let mut qb = build_count_unread_qb("");
        Ok(qb.build_query_scalar().fetch_one(conn).await?)
    }

    /// Executes `EXPLAIN QUERY PLAN` against the exact production SQL + bindings built by
    /// [`Self::list_filtered_page`] for non-search filters so query-plan tests cannot drift from
    /// production code.
    #[cfg(test)]
    pub(crate) async fn explain_list_filtered_page(
        &self,
        filter: &ItemFilter,
    ) -> Result<Vec<String>> {
        let per_page = filter.per_page.unwrap_or(50).clamp(1, 200);
        let page = filter.page.unwrap_or(1).max(1);
        let offset = page.saturating_sub(1).saturating_mul(per_page);
        let fetch_limit = per_page.saturating_add(1);
        let proj = if filter.include_content == Some(false) {
            ItemContentProjection::MetadataOnly
        } else {
            ItemContentProjection::List
        };
        let empty_matched = crate::db::search_sql::MatchedCollectionIds::default();
        let search_ctx = ItemPageSearchContext {
            search_terms: &[],
            fts_query: None,
            fts_meta_query: None,
            fts_any_meta_query: None,
            matched_feeds: &empty_matched,
            matched_tags: &empty_matched,
            all_feeds_json: None,
            any_feeds_json: None,
        };
        let plan = ListFilteredPlan::for_filter(filter, false);
        let mut qb = build_list_filtered_page_qb(
            "EXPLAIN QUERY PLAN ",
            filter,
            &search_ctx,
            plan,
            PageWindow { fetch_limit, offset, proj },
        );
        let rows: Vec<(i64, i64, i64, String)> = qb.build_query_as().fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(|(_, _, _, detail)| detail).collect())
    }

    /// Executes `EXPLAIN QUERY PLAN` against the exact production SQL built by
    /// [`Self::count_unread`].
    #[cfg(test)]
    pub(crate) async fn explain_count_unread(&self) -> Result<Vec<String>> {
        let mut qb = build_count_unread_qb("EXPLAIN QUERY PLAN ");
        let rows: Vec<(i64, i64, i64, String)> = qb.build_query_as().fetch_all(self.pool).await?;
        Ok(rows.into_iter().map(|(_, _, _, detail)| detail).collect())
    }

    /// Returns up to `limit` most recent unread `article` items in `feed_id` along with their
    /// full, un-truncated `entry_content.content_html` (unlike list projections which null out
    /// bodies > 64 KiB) so full-content backfill never downgrades long RSS essays.
    pub async fn list_unread_articles_for_full_content_backfill(
        &self,
        feed_id: &str,
        limit: usize,
    ) -> Result<Vec<(String, url::Url, Option<String>)>> {
        let cap = i64::try_from(limit).unwrap_or(i64::MAX);
        let rows: Vec<(String, String, crate::db::content_codec::DecodedContentHtml)> =
            sqlx::query_as(
                "SELECT e.id, e.url, COALESCE(ec.content_html_zstd, ec.content_html)
                 FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             JOIN entry_state es ON es.entry_id = e.id
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE ce.collection_id = ?
               AND e.merged_into_id IS NULL
               AND e.url IS NOT NULL
               AND es.inbox_state = 'unread'
               AND COALESCE(
                   ec.content_type,
                   CASE e.kind
                       WHEN 'video' THEN 'video'
                       WHEN 'paper' THEN 'paper'
                       WHEN 'podcast_episode' THEN 'audio'
                       ELSE 'article'
                   END
               ) = 'article'
               AND NOT EXISTS (
                   SELECT 1 FROM consumption_log cl
                   WHERE cl.entry_id = e.id AND cl.status = 'consumed'
               )
             ORDER BY COALESCE(
                 strftime('%Y-%m-%dT%H:%M:%fZ', e.published_at),
                 strftime('%Y-%m-%dT%H:%M:%fZ', e.created_at)
             ) DESC, e.id DESC
             LIMIT ?",
            )
            .bind(feed_id)
            .bind(cap)
            .fetch_all(self.pool)
            .await?;

        let mut out = Vec::with_capacity(rows.len());
        for (id, raw_url, content_html) in rows {
            if let Ok(parsed) = url::Url::parse(&raw_url) {
                out.push((id, parsed, content_html.0));
            }
        }
        Ok(out)
    }
}

const fn item_sort_sql_expr(field: ItemSortField, has_collection_join: bool) -> &'static str {
    match field {
        ItemSortField::CreatedAt => "i.created_at",
        ItemSortField::PublishedAt | ItemSortField::Relevance => {
            "COALESCE(i.published_at, i.created_at)"
        }
        ItemSortField::AddedAt => {
            if has_collection_join {
                "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', ce_cf.added_at), strftime('%Y-%m-%dT%H:%M:%fZ', i.created_at))"
            } else {
                "strftime('%Y-%m-%dT%H:%M:%fZ', i.created_at)"
            }
        }
        ItemSortField::Title => crate::db::sql_sort_title_expr!("i.title"),
    }
}

const fn sort_order_sql(order: SortOrder) -> &'static str {
    match order {
        SortOrder::Asc => "ASC",
        SortOrder::Desc => "DESC",
    }
}

struct ItemPageSearchContext<'a> {
    search_terms: &'a [super::fts::SearchTerm],
    fts_query: Option<&'a str>,
    fts_meta_query: Option<&'a str>,
    fts_any_meta_query: Option<&'a str>,
    matched_feeds: &'a crate::db::search_sql::MatchedCollectionIds,
    matched_tags: &'a crate::db::search_sql::MatchedCollectionIds,
    all_feeds_json: Option<&'a str>,
    any_feeds_json: Option<&'a str>,
}

#[derive(Debug, Clone, Copy)]
struct PageWindow {
    fetch_limit: usize,
    offset: usize,
    proj: ItemContentProjection,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PageIdsDriver {
    /// Full-text search candidates (`search_candidates sc JOIN entries i`).
    SearchCandidates,
    /// Partial-progress candidates (`_in_progress_candidates ip CROSS JOIN entries i`).
    InProgressCandidates,
    /// Global Inbox Unread streaming straight from `idx_entry_state_inbox_sort` with ZERO
    /// `entries` join inside `page_ids` (only valid when no `i.*` / `ec.*` predicates apply).
    GlobalInboxUnreadIndexOnly,
    /// Global Inbox Unread driving from `entry_state es CROSS JOIN entries i` (used when `i.*` /
    /// `ec.*` filters or non-default sort/order are active).
    GlobalInboxUnreadWithEntries { use_entry_state_sort_order: bool },
    /// General `entries i LEFT JOIN entry_state es` scan (with optional link-driven CTEs).
    EntriesScan,
}

impl PageIdsDriver {
    const fn drives_from_global_inbox_unread_es(self) -> bool {
        matches!(self, Self::GlobalInboxUnreadIndexOnly | Self::GlobalInboxUnreadWithEntries { .. })
    }

    const fn uses_entry_state_sort_order(self) -> bool {
        matches!(
            self,
            Self::GlobalInboxUnreadIndexOnly
                | Self::GlobalInboxUnreadWithEntries { use_entry_state_sort_order: true }
        )
    }
}

#[derive(Debug, Clone, Copy)]
struct ListFilteredPlan {
    driver: PageIdsDriver,
    group_ctes: GroupStateCteSet,
    needs_ec: bool,
}

impl ListFilteredPlan {
    fn for_filter(filter: &ItemFilter, has_search: bool) -> Self {
        // Exhaustively destructure `ItemFilter` so adding any future filter field referencing
        // `i.*` or `ec.*` forces a compile-time review of `GlobalInboxUnreadIndexOnly` eligibility.
        let ItemFilter {
            status,
            feed_id,
            tag_id,
            collection_id,
            inbox_only,
            in_progress_only,
            content_type,
            has_audio,
            podcast_only,
            include_content: _,
            search: _,
            sort,
            order,
            page: _,
            per_page: _,
        } = filter;

        let needs_ec = *inbox_only != Some(true) || content_type.is_some() || has_audio.is_some();
        if has_search {
            return Self {
                driver: PageIdsDriver::SearchCandidates,
                group_ctes: GroupStateCteSet::empty(),
                needs_ec,
            };
        }
        if *in_progress_only == Some(true) {
            return Self {
                driver: PageIdsDriver::InProgressCandidates,
                group_ctes: GroupStateCteSet::empty(),
                needs_ec,
            };
        }
        if collection_id.is_some() {
            return Self {
                driver: PageIdsDriver::EntriesScan,
                group_ctes: GroupStateCteSet::empty(),
                needs_ec,
            };
        }

        let has_orthogonal = tag_id.is_some();
        let apply_global_shadowing = feed_id.is_none();
        let mut group_ctes = GroupStateCteSet::empty();
        match status {
            Some(ItemStatusFilter::Unread) => {
                group_ctes = group_ctes.with_dismissed().with_consumed();
                if !has_orthogonal {
                    group_ctes = group_ctes.with_rebroadcast_shadow();
                }
            }
            Some(ItemStatusFilter::Finished) => {
                group_ctes = group_ctes.with_consumed();
            }
            Some(ItemStatusFilter::Dismissed) => {
                group_ctes = group_ctes.with_dismissed().with_consumed();
            }
            Some(ItemStatusFilter::Archived) => {
                group_ctes = group_ctes.with_dismissed();
            }
            Some(ItemStatusFilter::All) | None => {}
        }
        if apply_global_shadowing && *inbox_only == Some(true) && !has_orthogonal {
            group_ctes = group_ctes.with_global_inbox_shadow();
        }

        let drive_from_unread_es = *inbox_only == Some(true)
            && feed_id.is_none()
            && tag_id.is_none()
            && matches!(status, Some(ItemStatusFilter::Unread));
        let driver = if drive_from_unread_es {
            let use_entry_state_sort_order = sort.unwrap_or_default() == ItemSortField::PublishedAt
                && order.unwrap_or_default() == SortOrder::Desc;
            let has_entry_or_content_predicates =
                needs_ec || content_type.is_some() || has_audio.is_some() || podcast_only.is_some();
            if use_entry_state_sort_order && !has_entry_or_content_predicates {
                PageIdsDriver::GlobalInboxUnreadIndexOnly
            } else {
                PageIdsDriver::GlobalInboxUnreadWithEntries { use_entry_state_sort_order }
            }
        } else {
            PageIdsDriver::EntriesScan
        };

        Self { driver, group_ctes, needs_ec }
    }
}

fn build_count_unread_qb(prefix: &str) -> QueryBuilder<Sqlite> {
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    GLOBAL_INBOX_UNREAD_CTES.push_with_clause(&mut qb);
    qb.push(
        "SELECT COUNT(*)
         FROM entry_state es
         WHERE ",
    )
    .push(CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL);
    qb
}

#[allow(clippy::too_many_lines)]
fn build_list_filtered_page_qb(
    prefix: &str,
    filter: &ItemFilter,
    ctx: &ItemPageSearchContext<'_>,
    plan: ListFilteredPlan,
    window: PageWindow,
) -> QueryBuilder<Sqlite> {
    let sort_by_relevance = ctx.fts_meta_query.is_some();
    let has_any_term_feeds = ctx.fts_any_meta_query.is_some();
    let has_search = ctx.fts_query.is_some();

    let mut qb = build_list_filtered_page_header_qb(prefix, filter, ctx, plan);
    if plan.driver.drives_from_global_inbox_unread_es() {
        // Driving from `entry_state es` via `idx_entry_state_inbox_sort`: keep
        // `es.inbox_state = 'unread'` as a pure leading equality predicate and evaluate all
        // Bloom-filtered CTE exclusions against `es.entry_id` before any `entries` lookup.
        qb.push(" WHERE ").push(CTE_IS_GLOBAL_INBOX_UNREAD_ES_SQL);
    } else {
        qb.push(" WHERE i.merged_into_id IS NULL AND ");
        if filter.inbox_only == Some(true) {
            if filter.feed_id.is_some() {
                qb.push(IS_ANY_FEED_ITEM_SQL);
            } else {
                qb.push(IS_FEED_INBOX_ITEM_SQL);
            }
        } else {
            qb.push(IS_LIVE_ITEM_SQL);
        }

        // Collapse linked simulcast groups to their deterministic primary representative in
        // Global Inbox (`inbox_only = true, feed_id = None, collection_id = None`) and global
        // item lists (`feed_id = None, collection_id = None`), while keeping per-feed and
        // explicit collection views unshadowed.
        let apply_global_shadowing = filter.feed_id.is_none() && filter.collection_id.is_none();
        if apply_global_shadowing {
            if plan.group_ctes.has_global_inbox_shadow() {
                qb.push(" AND ").push(CTE_NOT_GLOBAL_INBOX_SHADOWED_I_SQL);
            } else {
                push_simulcast_shadow_clause(
                    &mut qb,
                    filter,
                    has_search,
                    plan.group_ctes.has_dismissed(),
                );
            }
        }

        push_status_filter_clause(&mut qb, filter, has_search, plan.group_ctes);
    }
    if let Some(f) = &filter.feed_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_ff WHERE ce_ff.entry_id = i.id AND ce_ff.collection_id = ",
        )
        .push_bind(f.clone())
        .push(")");
    }
    if let Some(t) = &filter.tag_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_tf WHERE ce_tf.entry_id = i.id AND ce_tf.collection_id = ",
        )
        .push_bind(t.clone())
        .push(")");
    }
    if let Some(ct) = filter.content_type {
        qb.push(" AND (")
            .push(crate::db::entries_core::ENTRY_DEFAULT_CONTENT_TYPE_SQL)
            .push(" = ")
            .push_bind(ct)
            .push(" OR ")
            .push(has_linked_content_type_sql_i(ct))
            .push(")");
    }
    if let Some(podcast_only) = filter.podcast_only {
        if podcast_only {
            qb.push(" AND (i.kind = 'podcast_episode' OR ")
                .push(HAS_LINKED_PODCAST_SQL_I)
                .push(")");
        } else {
            qb.push(" AND i.kind != 'podcast_episode' AND NOT ").push(HAS_LINKED_PODCAST_SQL_I);
        }
    }
    if let Some(has_audio) = filter.has_audio {
        if has_audio {
            qb.push(" AND (")
                .push(HAS_AUDIO_SELF_SQL_I)
                .push(" OR ")
                .push(HAS_LINKED_AUDIO_SQL_I)
                .push(")");
        } else {
            qb.push(" AND NOT (")
                .push(HAS_AUDIO_SELF_SQL_I)
                .push(" OR ")
                .push(HAS_LINKED_AUDIO_SQL_I)
                .push(")");
        }
    }
    if filter.in_progress_only == Some(true) {
        qb.push(" AND (")
            .push(crate::db::entries_core::EFFECTIVE_READ_PROGRESS_SQL_I)
            .push(") >= ")
            .push_bind(IN_PROGRESS_MIN_PROGRESS)
            .push(" AND (")
            .push(crate::db::entries_core::EFFECTIVE_READ_PROGRESS_SQL_I)
            .push(") < ")
            .push_bind(READER_AUTO_READ_THRESHOLD);
    }

    if plan.driver.uses_entry_state_sort_order() {
        qb.push(" ORDER BY es.sort_ts DESC, es.entry_id DESC");
    } else if filter.in_progress_only == Some(true) && filter.sort.is_none() {
        qb.push(
            " ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at), strftime('%Y-%m-%dT%H:%M:%fZ', es.read_at), strftime('%Y-%m-%dT%H:%M:%fZ', i.published_at), strftime('%Y-%m-%dT%H:%M:%fZ', i.created_at)) DESC, i.id DESC",
        );
    } else if sort_by_relevance {
        push_relevance_order_by(&mut qb, filter.order.unwrap_or_default(), has_any_term_feeds);
    } else {
        let sort_field = filter.sort.unwrap_or_default();
        let sort_order = filter.order.unwrap_or_default();
        if sort_field == ItemSortField::Title {
            match sort_order {
                SortOrder::Asc => {
                    qb.push(concat!(
                        " ORDER BY ",
                        crate::db::sql_order_by_title!("i.title", "ASC"),
                        ", i.id ASC"
                    ));
                }
                SortOrder::Desc => {
                    qb.push(concat!(
                        " ORDER BY ",
                        crate::db::sql_order_by_title!("i.title", "DESC"),
                        ", i.id DESC"
                    ));
                }
            }
        } else {
            let sort_col = item_sort_sql_expr(sort_field, filter.collection_id.is_some());
            let sort_dir = sort_order_sql(sort_order);
            qb.push(format_args!(" ORDER BY {sort_col} {sort_dir}, i.id DESC"));
        }
    }

    qb.push(" LIMIT ")
        .push_bind(i64::try_from(window.fetch_limit).unwrap_or(51))
        .push(" OFFSET ")
        .push_bind(i64::try_from(window.offset).unwrap_or(0))
        .push(") page_inner) ");

    push_item_select_projection(
        &mut qb,
        window.proj,
        "FROM page_ids p CROSS JOIN entries i ON i.id = p.id",
    );
    qb.push(" ORDER BY p.ord ASC");
    qb
}

fn push_status_filter_clause(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    has_search: bool,
    group_ctes: GroupStateCteSet,
) {
    match filter.status {
        Some(ItemStatusFilter::Unread) => {
            if filter.inbox_only == Some(true) {
                qb.push(" AND es.inbox_state = 'unread'");
                if group_ctes.has_dismissed() {
                    qb.push(" AND ").push(CTE_NOT_PROP_DISMISSED_I_SQL);
                } else {
                    qb.push(" AND NOT ").push(IS_GROUP_DISMISSED_SQL_I);
                }
            } else {
                qb.push(
                    " AND (es.inbox_state = 'unread' OR (COALESCE(es.inbox_state, 'none') = 'none' AND (es.read_at IS NULL OR ",
                )
                .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                .push(")))");
                if group_ctes.has_dismissed() {
                    qb.push(" AND ").push(CTE_NOT_GROUP_DISMISSED_I_SQL);
                } else {
                    qb.push(" AND NOT ").push(IS_GROUP_DISMISSED_SQL_I);
                }
            }
            if group_ctes.has_rebroadcast_shadow() {
                qb.push(" AND ").push(CTE_NOT_REBROADCAST_SHADOWED_I_SQL);
            }
            if group_ctes.has_consumed() {
                qb.push(" AND ").push(CTE_NOT_GROUP_CONSUMED_I_SQL);
            } else {
                qb.push(" AND NOT ").push(IS_GROUP_CONSUMED_SQL_I);
            }
            if !group_ctes.has_rebroadcast_shadow() {
                push_rebroadcast_shadow_clause(qb, filter, has_search);
            }
        }
        Some(ItemStatusFilter::Finished) => {
            if group_ctes.has_consumed() {
                qb.push(" AND ").push(CTE_IS_GROUP_CONSUMED_I_SQL);
            } else {
                qb.push(" AND ").push(IS_GROUP_CONSUMED_SQL_I);
            }
        }
        Some(ItemStatusFilter::Dismissed) => {
            let group_dismissed_sql = if group_ctes.has_dismissed() {
                CTE_IS_GROUP_DISMISSED_I_SQL
            } else {
                IS_GROUP_DISMISSED_SQL_I
            };
            if filter.inbox_only == Some(true) {
                qb.push(" AND ").push(group_dismissed_sql);
            } else {
                qb.push(" AND (")
                    .push(group_dismissed_sql)
                    .push(" OR (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL AND NOT ")
                    .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                    .push("))");
            }
            if group_ctes.has_consumed() {
                qb.push(" AND ").push(CTE_NOT_GROUP_CONSUMED_I_SQL);
            } else {
                qb.push(" AND NOT ").push(IS_GROUP_CONSUMED_SQL_I);
            }
        }
        Some(ItemStatusFilter::Archived) => {
            let group_dismissed_sql = if group_ctes.has_dismissed() {
                CTE_IS_GROUP_DISMISSED_I_SQL
            } else {
                IS_GROUP_DISMISSED_SQL_I
            };
            if filter.inbox_only == Some(true) {
                qb.push(" AND ").push(group_dismissed_sql);
            } else {
                qb.push(" AND (")
                    .push(group_dismissed_sql)
                    .push(" OR (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL AND NOT ")
                    .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                    .push("))");
            }
        }
        Some(ItemStatusFilter::All) | None => {}
    }
}

fn build_list_filtered_page_header_qb(
    prefix: &str,
    filter: &ItemFilter,
    ctx: &ItemPageSearchContext<'_>,
    plan: ListFilteredPlan,
) -> QueryBuilder<Sqlite> {
    let sort_by_relevance = ctx.fts_meta_query.is_some();
    let mut qb = QueryBuilder::<Sqlite>::new(prefix);
    qb.push("WITH ");
    match plan.driver {
        PageIdsDriver::SearchCandidates => {
            if let Some(fts_match) = ctx.fts_query {
                super::fts::append_search_candidates_cte(
                    &mut qb,
                    fts_match,
                    ctx.search_terms,
                    ctx.matched_feeds,
                    ctx.matched_tags,
                );
                qb.push(", ");
            }
        }
        PageIdsDriver::InProgressCandidates => {
            qb.push(IN_PROGRESS_CANDIDATES_CTE_SQL);
            qb.push(",\n");
        }
        PageIdsDriver::GlobalInboxUnreadIndexOnly
        | PageIdsDriver::GlobalInboxUnreadWithEntries { .. }
        | PageIdsDriver::EntriesScan => {
            if !plan.group_ctes.is_empty() {
                plan.group_ctes.push_ctes(&mut qb);
                qb.push(",\n");
            }
        }
    }
    qb.push(
        "page_ids(id, ord) AS MATERIALIZED (
             SELECT page_inner.id, ROW_NUMBER() OVER () AS ord
             FROM (
                 SELECT ",
    );
    if plan.driver == PageIdsDriver::GlobalInboxUnreadIndexOnly {
        qb.push("es.entry_id AS id");
    } else {
        qb.push("i.id");
    }
    if sort_by_relevance {
        if let Some(all_json) = ctx.all_feeds_json {
            qb.push(", ");
            crate::db::search_sql::append_entry_in_json_collection_ids(&mut qb, "i.id", all_json);
            qb.push(" AS in_matched_feeds");
        } else {
            qb.push(", 0 AS in_matched_feeds");
        }
        if let Some(any_json) = ctx.any_feeds_json {
            qb.push(", ");
            crate::db::search_sql::append_entry_in_json_collection_ids(&mut qb, "i.id", any_json);
            qb.push(" AS in_any_term_feeds");
        }
    }
    match plan.driver {
        PageIdsDriver::SearchCandidates => {
            qb.push(
                " FROM search_candidates sc
                  JOIN entries i ON i.rowid = sc.rowid
                  LEFT JOIN entry_state es ON es.entry_id = i.id",
            );
        }
        PageIdsDriver::InProgressCandidates => {
            qb.push(
                " FROM _in_progress_candidates ip
                  CROSS JOIN entries i ON i.id = ip.id
                  LEFT JOIN entry_state es ON es.entry_id = i.id",
            );
        }
        PageIdsDriver::GlobalInboxUnreadIndexOnly => {
            qb.push(" FROM entry_state es");
        }
        PageIdsDriver::GlobalInboxUnreadWithEntries { .. } => {
            qb.push(
                " FROM entry_state es
                  CROSS JOIN entries i ON i.id = es.entry_id",
            );
        }
        PageIdsDriver::EntriesScan => {
            qb.push(
                " FROM entries i
                  LEFT JOIN entry_state es ON es.entry_id = i.id",
            );
        }
    }
    if let Some(col_id) = &filter.collection_id {
        qb.push(" JOIN collection_entries ce_cf ON ce_cf.collection_id = ")
            .push_bind(col_id.clone())
            .push(" AND ce_cf.entry_id = i.id");
    }
    if plan.needs_ec {
        qb.push(" LEFT JOIN entry_content ec ON ec.entry_id = i.id");
    }
    push_fts_relevance_joins(&mut qb, ctx, sort_by_relevance);
    qb
}

fn push_fts_relevance_joins(
    qb: &mut QueryBuilder<Sqlite>,
    ctx: &ItemPageSearchContext<'_>,
    sort_by_relevance: bool,
) {
    if sort_by_relevance && let Some(fts_match) = ctx.fts_query {
        qb.push(
            " LEFT JOIN (SELECT rowid AS fts_rowid, bm25(entries_fts, 10.0, 5.0, 2.0, 1.0) AS fts_rank FROM entries_fts WHERE entries_fts MATCH ",
        )
        .push_bind(fts_match.to_owned())
        .push(") fts ON fts.fts_rowid = i.rowid");
    }
    if let Some(meta_match) = ctx.fts_meta_query {
        qb.push(" LEFT JOIN (SELECT rowid AS fts_rowid FROM entries_fts WHERE entries_fts MATCH ")
            .push_bind(meta_match.to_owned())
            .push(") fts_meta ON fts_meta.fts_rowid = i.rowid");
    }
    if let Some(any_meta_match) = ctx.fts_any_meta_query {
        qb.push(" LEFT JOIN (SELECT rowid AS fts_rowid FROM entries_fts WHERE entries_fts MATCH ")
            .push_bind(any_meta_match.to_owned())
            .push(") fts_any_meta ON fts_any_meta.fts_rowid = i.rowid");
    }
}

fn push_relevance_order_by(
    qb: &mut QueryBuilder<Sqlite>,
    order: SortOrder,
    has_any_term_feeds: bool,
) {
    let dir = match order {
        SortOrder::Desc => "ASC",
        SortOrder::Asc => "DESC",
    };
    if has_any_term_feeds {
        qb.push(format_args!(
            " ORDER BY \
             CASE \
                 WHEN fts_meta.fts_rowid IS NOT NULL OR in_matched_feeds THEN 0 \
                 WHEN in_any_term_feeds OR fts.fts_rowid IS NOT NULL THEN 1 \
                 ELSE 2 \
             END {dir}, \
             CASE \
                 WHEN fts_meta.fts_rowid IS NOT NULL THEN 0 \
                 WHEN in_matched_feeds THEN 1 \
                 WHEN in_any_term_feeds AND fts_any_meta.fts_rowid IS NOT NULL THEN 0 \
                 WHEN in_any_term_feeds THEN 1 \
                 WHEN fts.fts_rowid IS NOT NULL THEN 2 \
                 ELSE 3 \
             END {dir}, \
             CASE \
                 WHEN fts_meta.fts_rowid IS NOT NULL THEN fts.fts_rank \
                 WHEN in_matched_feeds THEN 0.0 \
                 ELSE COALESCE(fts.fts_rank, 0.0) \
             END {dir}, \
             COALESCE(i.published_at, i.created_at) DESC, i.id DESC"
        ));
    } else {
        qb.push(format_args!(
            " ORDER BY \
             CASE \
                 WHEN fts_meta.fts_rowid IS NOT NULL OR in_matched_feeds THEN 0 \
                 WHEN fts.fts_rowid IS NOT NULL THEN 1 \
                 ELSE 2 \
             END {dir}, \
             CASE WHEN fts_meta.fts_rowid IS NOT NULL THEN 0 ELSE 1 END {dir}, \
             CASE \
                 WHEN fts_meta.fts_rowid IS NOT NULL THEN fts.fts_rank \
                 WHEN in_matched_feeds THEN 0.0 \
                 ELSE COALESCE(fts.fts_rank, 0.0) \
             END {dir}, \
             COALESCE(i.published_at, i.created_at) DESC, i.id DESC"
        ));
    }
}

fn push_sibling_orthogonal_filters(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    has_search: bool,
) {
    if let Some(ref tag_id) = filter.tag_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_tf_s WHERE ce_tf_s.entry_id = e_sib.id AND ce_tf_s.collection_id = ",
        )
        .push_bind(tag_id.clone())
        .push(")");
    }
    if filter.in_progress_only == Some(true) {
        qb.push(" AND COALESCE(es_sib.progress, 0.0) >= ")
            .push_bind(IN_PROGRESS_MIN_PROGRESS)
            .push(" AND COALESCE(es_sib.progress, 0.0) < ")
            .push_bind(READER_AUTO_READ_THRESHOLD);
    }
    if has_search {
        qb.push(" AND e_sib.rowid IN (SELECT rowid FROM search_candidates)");
    }
}

fn push_rebroadcast_shadow_clause(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    has_search: bool,
) {
    let has_orthogonal = has_search
        || filter.tag_id.is_some()
        || filter.collection_id.is_some()
        || filter.in_progress_only == Some(true);

    if !has_orthogonal {
        qb.push(" AND NOT ").push(IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I);
        return;
    }

    qb.push(
        " AND NOT EXISTS (
            SELECT 1
            FROM rebroadcast_links rl_sh
            JOIN entries e_rl_sh ON e_rl_sh.id = rl_sh.rebroadcast_entry_id
            JOIN entry_state es_rl_sh ON es_rl_sh.entry_id = e_rl_sh.id
            WHERE rl_sh.original_entry_id = i.id
              AND rl_sh.status = 'linked'
              AND e_rl_sh.merged_into_id IS NULL
              AND es_rl_sh.inbox_state IN ('unread', 'dismissed')",
    );
    if let Some(ref tag_id) = filter.tag_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_rb_tf WHERE ce_rb_tf.entry_id = e_rl_sh.id AND ce_rb_tf.collection_id = ",
        )
        .push_bind(tag_id.clone())
        .push(")");
    }
    if let Some(ref col_id) = filter.collection_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_rb_cf WHERE ce_rb_cf.entry_id = e_rl_sh.id AND ce_rb_cf.collection_id = ",
        )
        .push_bind(col_id.clone())
        .push(")");
    }
    if filter.in_progress_only == Some(true) {
        // Only shadow `i` in the In-Progress view when `e_rl_sh` itself appears in In-Progress
        // (either via its own partial progress or by inheriting `i`'s progress across an
        // un-updated `has_updates = 0` link where `e_rl_sh` was not more recently interacted with).
        qb.push(" AND ((COALESCE(es_rl_sh.progress, 0.0) >= ")
            .push_bind(IN_PROGRESS_MIN_PROGRESS)
            .push(" AND COALESCE(es_rl_sh.progress, 0.0) < ")
            .push_bind(READER_AUTO_READ_THRESHOLD)
            .push(
                ") OR (rl_sh.has_updates = 0 AND COALESCE(es_rl_sh.progress, 0.0) < 1.0 \
                 AND COALESCE(es.progress, 0.0) >= ",
            )
            .push_bind(IN_PROGRESS_MIN_PROGRESS)
            .push(" AND COALESCE(es.progress, 0.0) < ")
            .push_bind(READER_AUTO_READ_THRESHOLD)
            .push(
                " AND (COALESCE(es_rl_sh.progress, 0.0) <= 0.0 \
                   OR es_rl_sh.interaction_updated_at IS NULL \
                   OR (es.interaction_updated_at IS NOT NULL \
                       AND strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at) \
                         > strftime('%Y-%m-%dT%H:%M:%fZ', es_rl_sh.interaction_updated_at)))))",
            );
    }
    if has_search {
        qb.push(" AND e_rl_sh.rowid IN (SELECT rowid FROM search_candidates)");
    }
    qb.push(")");
}

fn push_simulcast_shadow_clause(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    has_search: bool,
    has_dismissed_cte: bool,
) {
    let has_orthogonal =
        has_search || filter.tag_id.is_some() || filter.in_progress_only == Some(true);

    if filter.inbox_only == Some(true) && !has_orthogonal {
        qb.push(" AND NOT ").push(IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I);
        return;
    }

    qb.push(" AND NOT (");
    for arm in 0..2 {
        if arm == 1 {
            qb.push(" OR ");
        }
        if arm == 0 {
            qb.push(
                "EXISTS (
                    SELECT 1
                    FROM entry_links el_sa
                    JOIN entries e_sib ON e_sib.id = el_sa.entry_b_id
                    LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
            );
        } else {
            qb.push(
                "EXISTS (
                    SELECT 1
                    FROM entry_links el_sb
                    JOIN entries e_sib ON e_sib.id = el_sb.entry_a_id
                    LEFT JOIN entry_state es_sib ON es_sib.entry_id = e_sib.id",
            );
        }
        if filter.inbox_only != Some(true) {
            qb.push(" LEFT JOIN entry_content ec_sib ON ec_sib.entry_id = e_sib.id");
        }
        if arm == 0 {
            qb.push(" WHERE el_sa.entry_a_id = i.id AND el_sa.status = 'linked'");
        } else {
            qb.push(" WHERE el_sb.entry_b_id = i.id AND el_sb.status = 'linked'");
        }
        qb.push(" AND e_sib.merged_into_id IS NULL AND ").push(SIBLING_HIGHER_PRIORITY_SQL_I);

        if filter.inbox_only == Some(true) {
            qb.push(" AND ")
                .push(SIBLING_IS_FEED_INBOX_SQL)
                .push(" AND (")
                .push(SIBLING_IS_HIDDEN_FEED_SQL)
                .push(" OR (1 = 1");
            push_sibling_orthogonal_filters(qb, filter, has_search);
            qb.push("))");
        } else {
            qb.push(" AND ").push(IS_LIVE_SIBLING_SQL);
            match filter.status {
                Some(ItemStatusFilter::Unread) => {
                    qb.push(
                        " AND (es_sib.inbox_state = 'unread' OR (COALESCE(es_sib.inbox_state, 'none') = 'none' AND (es_sib.read_at IS NULL OR ",
                    )
                    .push(IS_IN_ANY_WANT_QUEUE_SQL_SIB)
                    .push(")))");
                }
                Some(ItemStatusFilter::Dismissed | ItemStatusFilter::Archived) => {
                    let group_dismissed_sql = if has_dismissed_cte {
                        CTE_IS_GROUP_DISMISSED_I_SQL
                    } else {
                        IS_GROUP_DISMISSED_SQL_I
                    };
                    qb.push(" AND (es_sib.inbox_state = 'dismissed' OR ")
                        .push(group_dismissed_sql)
                        .push(" OR (COALESCE(es_sib.inbox_state, 'none') = 'none' AND es_sib.read_at IS NOT NULL AND NOT ")
                        .push(IS_IN_ANY_WANT_QUEUE_SQL_SIB)
                        .push("))");
                }
                Some(ItemStatusFilter::Finished | ItemStatusFilter::All) | None => {}
            }
            push_sibling_orthogonal_filters(qb, filter, has_search);
        }
        qb.push(")");
    }
    qb.push(")");
}
