use std::collections::HashSet;

use sqlx::QueryBuilder;
use url::Url;

use super::ItemRepo;
use crate::{
    db::{
        DbError, DbResult as Result,
        entries_core::IS_UNREAD_INBOX_ENTRY_SQL,
        query_util::{
            exec_chunked_by_ids, exec_chunked_with_size, fetch_chunked_scalar_with_builder,
            push_bound_id_list,
        },
    },
    domain::{ActivityAction, ActivityEntityType, ArchiveBatchScope},
};

impl ItemRepo<'_> {
    #[allow(clippy::too_many_lines)]
    pub async fn archive_batch(&self, scope: &ArchiveBatchScope) -> Result<u64> {
        const MAX_BATCH_IDS: usize = 5_000;

        let candidate_ids: Vec<String> = match scope {
            ArchiveBatchScope::Items { item_ids, feed_id } => {
                let mut unique_ids = Vec::new();
                let mut seen = HashSet::new();
                for raw_id in item_ids {
                    let trimmed = raw_id.trim();
                    if !trimmed.is_empty() && seen.insert(trimmed) {
                        unique_ids.push(trimmed);
                        if unique_ids.len() >= MAX_BATCH_IDS {
                            break;
                        }
                    }
                }
                if unique_ids.is_empty() {
                    return Ok(0);
                }
                let mut conn = self.pool.acquire().await?;
                let feed_id_owned = feed_id.clone();
                fetch_chunked_scalar_with_builder(&mut conn, &unique_ids, |chunk| {
                    let mut qb = QueryBuilder::new(
                        "SELECT es.entry_id FROM entry_state es
                         JOIN entries e ON e.id = es.entry_id
                         WHERE e.merged_into_id IS NULL AND ",
                    );
                    qb.push(IS_UNREAD_INBOX_ENTRY_SQL).push(" AND es.entry_id IN (");
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    if let Some(ref fid) = feed_id_owned {
                        qb.push(
                            " AND EXISTS (SELECT 1 FROM collection_entries ce WHERE ce.entry_id = es.entry_id AND ce.collection_id = ",
                        )
                        .push_bind(fid.clone())
                        .push(")");
                    }
                    qb
                })
                .await?
            }
            ArchiveBatchScope::Feed { feed_id } => {
                let max_batch = i64::try_from(MAX_BATCH_IDS).unwrap_or(5_000);
                let mut qb = QueryBuilder::new(
                    "SELECT es.entry_id FROM entry_state es
                     JOIN entries e ON e.id = es.entry_id
                     WHERE e.merged_into_id IS NULL AND ",
                );
                qb.push(IS_UNREAD_INBOX_ENTRY_SQL)
                    .push(
                        " AND EXISTS (SELECT 1 FROM collection_entries ce WHERE ce.entry_id = es.entry_id AND ce.collection_id = ",
                    )
                    .push_bind(feed_id)
                    .push(") LIMIT ")
                    .push_bind(max_batch);
                qb.build_query_scalar().fetch_all(self.pool).await?
            }
            ArchiveBatchScope::AllUnread => {
                let max_batch = i64::try_from(MAX_BATCH_IDS).unwrap_or(5_000);
                let mut qb = QueryBuilder::new(
                    "SELECT es.entry_id FROM entry_state es
                     JOIN entries e ON e.id = es.entry_id
                     WHERE e.merged_into_id IS NULL AND ",
                );
                qb.push(IS_UNREAD_INBOX_ENTRY_SQL)
                    .push(
                        " AND EXISTS (
                            SELECT 1 FROM collection_entries ce
                            JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                            WHERE ce.entry_id = es.entry_id
                        ) LIMIT ",
                    )
                    .push_bind(max_batch);
                qb.build_query_scalar().fetch_all(self.pool).await?
            }
        };

        if candidate_ids.is_empty() {
            return Ok(0);
        }

        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let state_hlc = tx.next_hlc().await?;

        // Batch Dismiss strictly moves New feed items to Dismissed; it never logs `'consumed'`.
        let archived_ids: Vec<String> =
            fetch_chunked_scalar_with_builder(tx.conn(), &candidate_ids, |chunk| {
                let mut qb = QueryBuilder::new(
                    "UPDATE entry_state SET inbox_state = 'dismissed', read_at = NULL, interaction_updated_at = ",
                );
                qb.push_bind(now)
                    .push(", updated_at = ")
                    .push_bind(now)
                    .push(", hlc = ")
                    .push_bind(state_hlc.clone())
                    .push(" WHERE inbox_state = 'unread' AND entry_id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(") RETURNING entry_id");
                qb
            })
            .await?;

        exec_chunked_by_ids(tx.conn(), &archived_ids, |chunk| {
            let mut qb = QueryBuilder::new("UPDATE entries SET updated_at = ");
            qb.push_bind(now).push(" WHERE id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;

        // Each row binds 4 parameters; cap at 200 rows (800 binds) to stay below SQLite's 999 limit.
        exec_chunked_with_size(tx.conn(), &archived_ids, 200, |chunk| {
            let mut qb = QueryBuilder::new(
                "INSERT INTO activity_log (entity_type, entity_id, action, timestamp) ",
            );
            qb.push_values(chunk, |mut b, id| {
                b.push_bind(ActivityEntityType::Item)
                    .push_bind(id.clone())
                    .push_bind(ActivityAction::Archive)
                    .push_bind(now);
            });
            qb
        })
        .await?;

        let queued_archived_ids: Vec<String> =
            fetch_chunked_scalar_with_builder(tx.conn(), &archived_ids, |chunk| {
                let mut qb = QueryBuilder::new(
                    "SELECT entry_id FROM collection_entries WHERE collection_id = ",
                );
                qb.push_bind(crate::db::UP_NEXT_COLLECTION_ID).push(" AND entry_id IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        for qid in queued_archived_ids {
            let _ = crate::db::remove_entry_from_audio_queue_in_tx(&mut tx, &qid, now).await?;
        }

        tx.commit().await?;
        Ok(u64::try_from(archived_ids.len()).unwrap_or(u64::MAX))
    }

    pub async fn normalize_legacy_html_summaries(
        &self,
        normalize: fn(&str, Option<&Url>) -> (String, Option<String>),
    ) -> Result<u64> {
        let candidates = sqlx::query!(
            "SELECT e.id,
                    COALESCE(e.url, '') AS \"url!: String\",
                    e.summary AS \"summary!: String\"
             FROM entries e
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE e.summary IS NOT NULL
               AND (
                 length(e.summary) > 320
                 OR (
                   (ec.content_html IS NULL OR ec.content_html = '' OR e.summary = ec.content_html)
                   AND (e.summary LIKE '%<%' OR e.summary LIKE '%&%;%')
                 )
               )",
        )
        .fetch_all(self.pool)
        .await?;

        if candidates.is_empty() {
            return Ok(0);
        }

        let normalized: Vec<(String, String, Option<String>)> =
            tokio::task::spawn_blocking(move || {
                candidates
                    .into_iter()
                    .filter_map(|row| {
                        let id = row.id;
                        let url_str = row.url;
                        let raw_summary = row.summary;
                        let base_url = Url::parse(&url_str).ok();
                        let (excerpt, thumb) = normalize(&raw_summary, base_url.as_ref());
                        if excerpt == raw_summary { None } else { Some((id, excerpt, thumb)) }
                    })
                    .collect()
            })
            .await
            .map_err(|e| {
                DbError::Internal(format!("Summary normalization worker task failed: {e}"))
            })?;

        if normalized.is_empty() {
            return Ok(0);
        }

        let count = u64::try_from(normalized.len()).unwrap_or(0);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        for (id, excerpt, thumb) in normalized {
            sqlx::query!(
                "INSERT INTO entry_content (entry_id, content_html, content_type)
                 SELECT id, summary, 'article' FROM entries WHERE id = ?
                 ON CONFLICT(entry_id) DO UPDATE SET
                     content_html = COALESCE(NULLIF(entry_content.content_html, ''), (SELECT summary FROM entries WHERE id = ?))",
                id,
                id,
            )
            .execute(tx.conn())
            .await?;

            let entry_hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entries
                 SET thumbnail_url = COALESCE(thumbnail_url, ?),
                     summary = ?,
                     hlc = ?
                 WHERE id = ?",
            )
            .bind(thumb)
            .bind(excerpt)
            .bind(&entry_hlc)
            .bind(&id)
            .execute(tx.conn())
            .await?;
        }
        tx.commit().await?;
        Ok(count)
    }

    pub async fn backfill_missing_thumbnails(
        &self,
        extract_thumb: fn(Option<&str>, Option<&Url>) -> Option<String>,
    ) -> Result<u64> {
        let candidates = sqlx::query!(
            "SELECT e.id,
                    COALESCE(e.url, '') AS \"url!: String\",
                    ec.content_html AS \"content_html?: String\",
                    e.thumbnail_url
             FROM entries e
             LEFT JOIN entry_content ec ON ec.entry_id = e.id
             WHERE (
                 e.thumbnail_url IS NULL
                 AND (
                   (ec.content_html IS NOT NULL AND (ec.content_html LIKE '%<img%' OR ec.content_html LIKE '%<IMG%'))
                   OR e.url LIKE '%youtube.com/%'
                   OR e.url LIKE '%youtu.be/%'
                 )
               )
               OR e.thumbnail_url LIKE '%.svg'
               OR e.thumbnail_url LIKE '%.svg?%'
               OR e.thumbnail_url LIKE '%/images/core/emoji/%'
               OR e.thumbnail_url LIKE '%/wpcom-smileys/%'
               OR e.thumbnail_url LIKE '%/twemoji/%'",
        )
        .fetch_all(self.pool)
        .await?;

        if candidates.is_empty() {
            return Ok(0);
        }

        let updates: Vec<(String, Option<String>)> = tokio::task::spawn_blocking(move || {
            candidates
                .into_iter()
                .filter_map(|row| {
                    let id = row.id;
                    let url_str = row.url;
                    let html_opt = row.content_html;
                    let old_thumb = row.thumbnail_url;
                    let base_url = Url::parse(&url_str).ok();
                    let new_thumb = extract_thumb(html_opt.as_deref(), base_url.as_ref());
                    (new_thumb != old_thumb).then_some((id, new_thumb))
                })
                .collect()
        })
        .await
        .map_err(|e| DbError::Internal(format!("Thumbnail backfill worker task failed: {e}")))?;

        if updates.is_empty() {
            return Ok(0);
        }

        let count = u64::try_from(updates.len()).unwrap_or(0);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        for (id, thumb) in updates {
            let entry_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE entries SET thumbnail_url = ?, hlc = ? WHERE id = ?")
                .bind(thumb)
                .bind(&entry_hlc)
                .bind(&id)
                .execute(tx.conn())
                .await?;
        }
        tx.commit().await?;
        Ok(count)
    }
}
