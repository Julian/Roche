use std::collections::HashSet;

use roche_core::identity::STARRED_COLLECTION_ID;
#[cfg(test)]
use sqlx::SqliteConnection;
use sqlx::{QueryBuilder, Sqlite};

use super::{
    HAS_AUDIO_SELF_SQL_I, HAS_LINKED_AUDIO_SQL_I, HAS_LINKED_PODCAST_SQL_I, IS_ANY_FEED_ITEM_SQL,
    IS_FEED_INBOX_ITEM_SQL, IS_GROUP_CONSUMED_SQL_E, IS_GROUP_CONSUMED_SQL_I,
    IS_GROUP_DISMISSED_SQL_E, IS_GROUP_DISMISSED_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_I,
    IS_IN_ANY_WANT_QUEUE_SQL_SIB, IS_LIVE_ITEM_SQL, IS_LIVE_SIBLING_SQL,
    IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E, IS_SHADOWED_IN_GLOBAL_INBOX_SQL_I, Item,
    ItemContentProjection, ItemFilter, ItemPage, ItemRepo, SIBLING_HIGHER_PRIORITY_SQL_I,
    SIBLING_IS_FEED_INBOX_SQL, SIBLING_IS_HIDDEN_FEED_SQL, has_linked_content_type_sql_i,
    item_select_query_builder, push_item_select_projection,
};
#[cfg(test)]
use crate::db::InboxState;
use crate::db::{
    DbResult as Result, IN_PROGRESS_MIN_PROGRESS, ItemSortField, ItemStatus, ItemStatusFilter,
    READER_AUTO_READ_THRESHOLD, SortOrder,
};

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

    #[allow(clippy::too_many_lines)]
    pub async fn list_filtered_page(&self, filter: &ItemFilter) -> Result<ItemPage> {
        let trimmed_search = filter.search.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let search_terms = trimmed_search.map_or_default(ItemFilter::tokenize_search_terms);
        let fts_query = trimmed_search.and_then(ItemFilter::build_fts_query);

        let proj = if filter.include_content == Some(false) {
            ItemContentProjection::MetadataOnly
        } else {
            ItemContentProjection::List
        };
        // Two-phase paginate-then-hydrate CTE: filter, sort, and LIMIT to at most `per_page + 1`
        // IDs first using only the joins needed by the active predicates, then hydrate correlated
        // subqueries (`fs_primary`, `entry_media`, `tag_names`, `json_each`, `entry_content`) only
        // for the returned page rows instead of every matching row in the inbox.
        let needs_ec = filter.inbox_only != Some(true)
            || filter.content_type.is_some()
            || filter.has_audio.is_some();
        let needs_fav = filter.is_favorite.is_some();

        let mut qb = QueryBuilder::<Sqlite>::new(
            "WITH page_ids(id, ord) AS MATERIALIZED (
                 SELECT page_inner.id, ROW_NUMBER() OVER () AS ord
                 FROM (
                     SELECT i.id
                     FROM entries i
                     LEFT JOIN entry_state es ON es.entry_id = i.id",
        );
        if let Some(col_id) = &filter.collection_id {
            qb.push(" JOIN collection_entries ce_cf ON ce_cf.collection_id = ")
                .push_bind(col_id)
                .push(" AND ce_cf.entry_id = i.id");
        }
        if needs_ec {
            qb.push(" LEFT JOIN entry_content ec ON ec.entry_id = i.id");
        }
        if needs_fav {
            qb.push(" LEFT JOIN collection_entries ce_fav ON ce_fav.collection_id = ")
                .push_bind(STARRED_COLLECTION_ID)
                .push(" AND ce_fav.entry_id = i.id");
        }
        if let Some(fts_match) = &fts_query {
            qb.push(
                " LEFT JOIN (SELECT rowid AS fts_rowid, bm25(entries_fts, 10.0, 5.0, 2.0, 1.0) AS fts_rank FROM entries_fts WHERE entries_fts MATCH ",
            )
            .push_bind(fts_match.clone())
            .push(") fts ON fts.fts_rowid = i.rowid");
        }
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

        // Collapse linked simulcast groups to their deterministic primary representative in Global
        // Inbox (`inbox_only = true, feed_id = None, collection_id = None`) and global item lists
        // (`feed_id = None, collection_id = None`), while keeping per-feed and explicit collection
        // views unshadowed.
        let apply_global_shadowing = filter.feed_id.is_none() && filter.collection_id.is_none();
        if apply_global_shadowing {
            push_simulcast_shadow_clause(&mut qb, filter, fts_query.as_deref(), &search_terms);
        }

        match filter.status {
            Some(ItemStatusFilter::Unread) => {
                if filter.inbox_only == Some(true) {
                    qb.push(" AND es.inbox_state = 'unread'");
                } else {
                    qb.push(
                        " AND (es.inbox_state = 'unread' OR (COALESCE(es.inbox_state, 'none') = 'none' AND (es.read_at IS NULL OR ",
                    )
                    .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                    .push(")))");
                }
                qb.push(" AND NOT ")
                    .push(IS_GROUP_DISMISSED_SQL_I)
                    .push(" AND NOT ")
                    .push(IS_GROUP_CONSUMED_SQL_I);
            }
            Some(ItemStatusFilter::Finished) => {
                qb.push(" AND ").push(IS_GROUP_CONSUMED_SQL_I);
            }
            Some(ItemStatusFilter::Dismissed) => {
                if filter.inbox_only == Some(true) {
                    qb.push(" AND ").push(IS_GROUP_DISMISSED_SQL_I);
                } else {
                    qb.push(" AND (")
                        .push(IS_GROUP_DISMISSED_SQL_I)
                        .push(" OR (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL AND NOT ")
                        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                        .push("))");
                }
                qb.push(" AND NOT ").push(IS_GROUP_CONSUMED_SQL_I);
            }
            Some(ItemStatusFilter::Archived) => {
                if filter.inbox_only == Some(true) {
                    qb.push(" AND ").push(IS_GROUP_DISMISSED_SQL_I);
                } else {
                    qb.push(" AND (")
                        .push(IS_GROUP_DISMISSED_SQL_I)
                        .push(" OR (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL AND NOT ")
                        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
                        .push("))");
                }
            }
            Some(ItemStatusFilter::All) | None => {}
        }
        if let Some(is_read) = filter.is_read {
            if is_read {
                qb.push(" AND es.read_at IS NOT NULL");
            } else {
                qb.push(" AND es.read_at IS NULL");
            }
        }
        if let Some(f) = &filter.feed_id {
            qb.push(
                " AND EXISTS (SELECT 1 FROM collection_entries ce_ff WHERE ce_ff.entry_id = i.id AND ce_ff.collection_id = ",
            )
            .push_bind(f)
            .push(")");
        }
        if let Some(t) = &filter.tag_id {
            qb.push(
                " AND EXISTS (SELECT 1 FROM collection_entries ce_tf WHERE ce_tf.entry_id = i.id AND ce_tf.collection_id = ",
            )
            .push_bind(t)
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
        if let Some(fav) = filter.is_favorite {
            if fav {
                qb.push(" AND ce_fav.entry_id IS NOT NULL");
            } else {
                qb.push(" AND ce_fav.entry_id IS NULL");
            }
        }
        if filter.in_progress_only == Some(true) {
            qb.push(" AND COALESCE(es.progress, 0.0) >= ")
                .push_bind(IN_PROGRESS_MIN_PROGRESS)
                .push(" AND COALESCE(es.progress, 0.0) < ")
                .push_bind(READER_AUTO_READ_THRESHOLD);
        }
        if let Some(search) = trimmed_search {
            Self::append_search_where_clause(&mut qb, search, &search_terms);
        }

        let sort_by_relevance =
            fts_query.is_some() && matches!(filter.sort, None | Some(ItemSortField::Relevance));
        if filter.in_progress_only == Some(true) && filter.sort.is_none() {
            qb.push(
                " ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at), strftime('%Y-%m-%dT%H:%M:%fZ', es.read_at), strftime('%Y-%m-%dT%H:%M:%fZ', i.published_at), strftime('%Y-%m-%dT%H:%M:%fZ', i.created_at)) DESC, i.id DESC",
            );
        } else if sort_by_relevance {
            let rank_dir = match filter.order.unwrap_or_default() {
                SortOrder::Desc => "ASC",
                SortOrder::Asc => "DESC",
            };
            qb.push(format_args!(
                " ORDER BY CASE WHEN fts.fts_rank IS NULL THEN 1 ELSE 0 END ASC, fts.fts_rank {rank_dir}, COALESCE(i.published_at, i.created_at) DESC, i.id DESC"
            ));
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

        let per_page = filter.per_page.unwrap_or(50).clamp(1, 200);
        let page = filter.page.unwrap_or(1).max(1);
        let offset = page.saturating_sub(1).saturating_mul(per_page);
        let fetch_limit = per_page.saturating_add(1);
        qb.push(" LIMIT ")
            .push_bind(i64::try_from(fetch_limit).unwrap_or(51))
            .push(" OFFSET ")
            .push_bind(i64::try_from(offset).unwrap_or(0))
            .push(") page_inner) ");

        push_item_select_projection(&mut qb, proj, "FROM page_ids p JOIN entries i ON i.id = p.id");
        qb.push(" ORDER BY p.ord ASC");

        let mut items = qb.build_query_as::<Item>().fetch_all(self.pool).await?;
        let has_more = items.len() > per_page;
        items.truncate(per_page);
        Ok(ItemPage { items, page, per_page, has_more })
    }

    pub async fn count_by_status(&self, status: ItemStatus) -> Result<i64> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT COUNT(*)
             FROM entry_state es
             JOIN entries e ON e.id = es.entry_id
             WHERE e.merged_into_id IS NULL",
        );
        match status {
            ItemStatus::Unread => {
                qb.push(" AND es.inbox_state = 'unread' AND NOT ")
                    .push(IS_GROUP_DISMISSED_SQL_E)
                    .push(" AND NOT ")
                    .push(IS_GROUP_CONSUMED_SQL_E)
                    .push(" AND NOT ")
                    .push(IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E)
                    .push(
                        " AND EXISTS (
                            SELECT 1 FROM collection_entries ce_f
                            JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                            WHERE ce_f.entry_id = e.id
                              AND fs_f.show_in_inbox = 1
                        )",
                    );
            }
            ItemStatus::Archived => {
                qb.push(" AND es.inbox_state IN ('unread', 'dismissed') AND ")
                    .push(IS_GROUP_DISMISSED_SQL_E)
                    .push(" AND NOT ")
                    .push(IS_SHADOWED_IN_GLOBAL_INBOX_SQL_E)
                    .push(
                        " AND EXISTS (
                            SELECT 1 FROM collection_entries ce_f
                            JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                            WHERE ce_f.entry_id = e.id
                        )",
                    );
            }
        }
        Ok(qb.build_query_scalar().fetch_one(self.pool).await?)
    }

    pub async fn count_unread(&self) -> Result<i64> {
        self.count_by_status(ItemStatus::Unread).await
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

fn push_sibling_orthogonal_filters(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    fts_query: Option<&str>,
    search_terms: &[super::fts::SearchTerm],
) {
    if let Some(is_read) = filter.is_read {
        if is_read {
            qb.push(" AND es_sib.read_at IS NOT NULL");
        } else {
            qb.push(" AND es_sib.read_at IS NULL");
        }
    }
    if let Some(ref tag_id) = filter.tag_id {
        qb.push(
            " AND EXISTS (SELECT 1 FROM collection_entries ce_tf_s WHERE ce_tf_s.entry_id = e_sib.id AND ce_tf_s.collection_id = ",
        )
        .push_bind(tag_id.clone())
        .push(")");
    }
    if let Some(fav) = filter.is_favorite {
        if fav {
            qb.push(" AND EXISTS (SELECT 1 FROM collection_entries ce_fav_s WHERE ce_fav_s.collection_id = ")
                .push_bind(STARRED_COLLECTION_ID)
                .push(" AND ce_fav_s.entry_id = e_sib.id)");
        } else {
            qb.push(" AND NOT EXISTS (SELECT 1 FROM collection_entries ce_fav_s WHERE ce_fav_s.collection_id = ")
                .push_bind(STARRED_COLLECTION_ID)
                .push(" AND ce_fav_s.entry_id = e_sib.id)");
        }
    }
    if filter.in_progress_only == Some(true) {
        qb.push(" AND COALESCE(es_sib.progress, 0.0) >= ")
            .push_bind(IN_PROGRESS_MIN_PROGRESS)
            .push(" AND COALESCE(es_sib.progress, 0.0) < ")
            .push_bind(READER_AUTO_READ_THRESHOLD);
    }
    if filter.search.as_deref().is_some_and(|s| !s.trim().is_empty()) {
        qb.push(" AND ");
        ItemRepo::append_sibling_search_predicate(qb, fts_query, search_terms);
    }
}

fn push_simulcast_shadow_clause(
    qb: &mut QueryBuilder<Sqlite>,
    filter: &ItemFilter,
    fts_query: Option<&str>,
    search_terms: &[super::fts::SearchTerm],
) {
    let has_orthogonal = filter.search.as_deref().is_some_and(|s| !s.trim().is_empty())
        || filter.tag_id.is_some()
        || filter.is_favorite.is_some()
        || filter.is_read.is_some()
        || filter.in_progress_only == Some(true);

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
            push_sibling_orthogonal_filters(qb, filter, fts_query, search_terms);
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
                    qb.push(" AND (es_sib.inbox_state = 'dismissed' OR ")
                        .push(IS_GROUP_DISMISSED_SQL_I)
                        .push(" OR (COALESCE(es_sib.inbox_state, 'none') = 'none' AND es_sib.read_at IS NOT NULL AND NOT ")
                        .push(IS_IN_ANY_WANT_QUEUE_SQL_SIB)
                        .push("))");
                }
                Some(ItemStatusFilter::Finished | ItemStatusFilter::All) | None => {}
            }
            push_sibling_orthogonal_filters(qb, filter, fts_query, search_terms);
        }
        qb.push(")");
    }
    qb.push(")");
}
