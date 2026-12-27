use roche_core::UtcDateTime;
use sqlx::{QueryBuilder, Sqlite, SqlitePool};

use super::{
    DbResult, InboxState,
    content_codec::{CONTENT_HTML_VALUE_SQL, DecodedContentHtml},
    entries_core::{
        ENTRY_AUDIO_URL_SUBQUERY_SQL_I, ENTRY_DURATION_SUBQUERY_SQL_I, IS_GROUP_CONSUMED_SQL_I,
        IS_GROUP_DISMISSED_SQL_I, IS_LIVE_ITEM_SQL, LINKED_SIBLING_COUNT_SQL_I,
    },
};

/// Read-only per-entry snapshot loaded for dry-run rebroadcast detection within a single feed.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct RebroadcastScanEntryRow {
    pub id: String,
    pub title: String,
    pub summary: Option<String>,
    #[sqlx(try_from = "DecodedContentHtml")]
    pub content_html: Option<String>,
    pub url: Option<String>,
    pub url_match_key: Option<String>,
    pub audio_url: Option<String>,
    pub duration: Option<i64>,
    pub published_at: Option<UtcDateTime>,
    pub created_at: UtcDateTime,
    pub metadata_json: String,
    pub inbox_state: Option<InboxState>,
    pub is_directly_consumed: bool,
    pub is_group_consumed: bool,
    pub is_group_dismissed: bool,
    pub linked_simulcast_count: i64,
}

#[derive(Debug, Clone, Copy)]
pub struct RebroadcastRepo<'a> {
    pool: &'a SqlitePool,
}

impl<'a> RebroadcastRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool) -> Self {
        Self { pool }
    }

    /// Lists all live reader-openable entries belonging to `feed_id` along with decoded show
    /// notes, audio enclosure metadata, podcast `metadata_json`, and group consumption/dismissal
    /// status for read-only rebroadcast analysis.
    pub async fn list_scan_entries_for_feed(
        &self,
        feed_id: &str,
    ) -> DbResult<Vec<RebroadcastScanEntryRow>> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.id,
                    i.title,
                    i.summary, ",
        );
        qb.push(CONTENT_HTML_VALUE_SQL)
            .push(
                " AS content_html,
                    i.url,
                    i.url_match_key, ",
            )
            .push(ENTRY_AUDIO_URL_SUBQUERY_SQL_I)
            .push(" AS audio_url, ")
            .push(ENTRY_DURATION_SUBQUERY_SQL_I)
            .push(
                " AS duration,
                    i.published_at,
                    i.created_at,
                    i.metadata_json,
                    es.inbox_state,
                    EXISTS (
                        SELECT 1 FROM consumption_log cl_dc
                        WHERE cl_dc.entry_id = i.id AND cl_dc.status = 'consumed'
                    ) AS is_directly_consumed, ",
            )
            .push(IS_GROUP_CONSUMED_SQL_I)
            .push(" AS is_group_consumed, COALESCE(")
            .push(IS_GROUP_DISMISSED_SQL_I)
            .push(", 0) AS is_group_dismissed, ")
            .push(LINKED_SIBLING_COUNT_SQL_I)
            .push(
                " AS linked_simulcast_count
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             JOIN entries i ON i.id = ce.entry_id
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE ce.collection_id = ",
            )
            .push_bind(feed_id)
            .push(
                " AND i.merged_into_id IS NULL
                  AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
                  AND ",
            )
            .push(IS_LIVE_ITEM_SQL)
            .push(" ORDER BY ce.added_at ASC, i.id ASC");

        Ok(qb.build_query_as::<RebroadcastScanEntryRow>().fetch_all(self.pool).await?)
    }
}
