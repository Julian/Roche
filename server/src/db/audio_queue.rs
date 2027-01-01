use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use roche_core::{
    domain::{AudioQueuePlacement, NewEpisodesAction},
    identity::{UP_NEXT_COLLECTION_ID, collection_entry_natural_key},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};

use super::{
    ActivityEntityType, CatalogRepo, DbError, DbResult, Item, ItemStatus, SyncRepo, WriteLock,
    WriteTx,
    entries_core::{IS_GROUP_CONSUMED_SQL_I, IS_GROUP_DISMISSED_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_I},
    items::{ItemContentProjection, push_item_select_projection},
};
use crate::util::clock::now_utc;

/// Maximum number of entry IDs accepted in a single audio queue reorder request.
pub const MAX_AUDIO_QUEUE_REORDER_IDS: usize = 2_000;
/// Maximum number of newly polled episodes auto-enqueued in a single feed poll.
pub const MAX_AUTO_QUEUE_PER_POLL: usize = 25;

/// Removes `entry_id` from [`UP_NEXT_COLLECTION_ID`] inside `tx` and records a `collection_entry`
/// tombstone when a row was actually removed so peer sync propagates the removal to Android and
/// other peers.
pub async fn remove_entry_from_audio_queue_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    let trimmed = entry_id.trim();
    if trimmed.is_empty() {
        return Ok(false);
    }
    let res =
        sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
            .bind(UP_NEXT_COLLECTION_ID)
            .bind(trimmed)
            .execute(tx.conn())
            .await?;
    if res.rows_affected() == 0 {
        return Ok(false);
    }
    let nat_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, trimmed);
    SyncRepo::record_tombstone(tx, ActivityEntityType::CollectionEntry, &nat_key, now).await?;
    Ok(true)
}

/// Removes `entry_id` from [`UP_NEXT_COLLECTION_ID`] inside a sync transaction ONLY when the
/// queued row's HLC is older than or equal to `synced_hlc`, without writing a fresh tombstone.
///
/// This preserves genuinely newer re-enqueues while pruning stale queue memberships when a synced
/// `'consumed'` diary log arrives.
pub async fn prune_entry_from_audio_queue_if_older_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    synced_hlc: &str,
) -> std::result::Result<bool, sqlx::Error> {
    let trimmed = entry_id.trim();
    let clean_hlc = synced_hlc.trim();
    if trimmed.is_empty() || clean_hlc.is_empty() {
        return Ok(false);
    }
    let existing_hlc: Option<String> = sqlx::query_scalar(
        "SELECT hlc FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
    )
    .bind(UP_NEXT_COLLECTION_ID)
    .bind(trimmed)
    .fetch_optional(&mut *conn)
    .await?;
    let Some(row_hlc) = existing_hlc else {
        return Ok(false);
    };
    if roche_core::hlc::compare_hlc(&row_hlc, clean_hlc).is_gt() {
        return Ok(false);
    }
    let res =
        sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
            .bind(UP_NEXT_COLLECTION_ID)
            .bind(trimmed)
            .execute(&mut *conn)
            .await?;
    Ok(res.rows_affected() > 0)
}

/// Auto-enqueues a chronologically ordered slice of newly polled playable podcast episode IDs
/// into [`UP_NEXT_COLLECTION_ID`] inside an active feed-poll transaction.
///
/// - [`NewEpisodesAction::Inbox`] is a no-op.
/// - [`NewEpisodesAction::QueueBottom`] appends episodes in chronological order (`[existing..., ep1, ep2]`).
/// - [`NewEpisodesAction::QueueTop`] prepends episodes in chronological order (`[ep1, ep2, existing...]`,
///   equivalent to inserting in reverse chronological order at index 0).
/// - Already-queued IDs are left in place without duplicating or resetting their position.
pub async fn enqueue_audio_entries_in_tx(
    tx: &mut WriteTx<'_>,
    chronological_entry_ids: &[String],
    action: NewEpisodesAction,
    now: UtcDateTime,
) -> std::result::Result<usize, sqlx::Error> {
    if action == NewEpisodesAction::Inbox || chronological_entry_ids.is_empty() {
        return Ok(0);
    }

    let rows = AudioQueueRepo::load_queue_rows_in_conn(tx.conn()).await?;
    let existing_pos: HashMap<String, Option<f64>> = rows.iter().cloned().collect();

    let mut to_insert: Vec<String> = Vec::new();
    let mut seen_new: HashSet<&str> = HashSet::new();
    for raw_id in chronological_entry_ids {
        let trimmed = raw_id.trim();
        if trimmed.is_empty() || existing_pos.contains_key(trimmed) || !seen_new.insert(trimmed) {
            continue;
        }
        to_insert.push(trimmed.to_owned());
    }
    if to_insert.is_empty() {
        return Ok(0);
    }

    let existing_order: Vec<String> = rows.into_iter().map(|(id, _)| id).collect();
    let mut next_order = Vec::with_capacity(existing_order.len() + to_insert.len());
    match action {
        NewEpisodesAction::Inbox => return Ok(0),
        NewEpisodesAction::QueueTop => {
            next_order.extend(to_insert.iter().cloned());
            next_order.extend(existing_order);
        }
        NewEpisodesAction::QueueBottom => {
            next_order.extend(existing_order);
            next_order.extend(to_insert.iter().cloned());
        }
    }

    let inserted_set: HashSet<&str> = to_insert.iter().map(String::as_str).collect();
    AudioQueueRepo::rewrite_queue_positions_in_tx(
        tx,
        &next_order,
        &existing_pos,
        &inserted_set,
        now,
    )
    .await?;
    Ok(to_insert.len())
}

/// Swaps `old_entry_id` in-place for `new_entry_id` inside [`UP_NEXT_COLLECTION_ID`], preserving
/// `old_entry_id`'s exact queue slot (and removing any duplicate row for `new_entry_id` if it was
/// already auto-enqueued elsewhere in the queue).
///
/// Returns `Ok(true)` if `old_entry_id` was queued and replaced, or `Ok(false)` if `old_entry_id`
/// was not in `UP_NEXT_COLLECTION_ID`.
pub async fn replace_audio_queue_entry_in_tx(
    tx: &mut WriteTx<'_>,
    old_entry_id: &str,
    new_entry_id: &str,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    let old_trimmed = old_entry_id.trim();
    let new_trimmed = new_entry_id.trim();
    if old_trimmed.is_empty() || new_trimmed.is_empty() || old_trimmed == new_trimmed {
        return Ok(false);
    }

    let rows = AudioQueueRepo::load_queue_rows_in_conn(tx.conn()).await?;
    let Some(old_idx) = rows.iter().position(|(id, _)| id == old_trimmed) else {
        return Ok(false);
    };

    let existing_pos: HashMap<String, Option<f64>> = rows.iter().cloned().collect();
    let mut next_order: Vec<String> = Vec::with_capacity(rows.len());
    for (idx, (id, _)) in rows.into_iter().enumerate() {
        if idx == old_idx {
            next_order.push(new_trimmed.to_owned());
        } else if id != new_trimmed {
            next_order.push(id);
        }
    }

    let _ = remove_entry_from_audio_queue_in_tx(tx, old_trimmed, now).await?;
    let mut inserted_set: HashSet<&str> = HashSet::new();
    if !existing_pos.contains_key(new_trimmed) {
        inserted_set.insert(new_trimmed);
    }
    AudioQueueRepo::rewrite_queue_positions_in_tx(
        tx,
        &next_order,
        &existing_pos,
        &inserted_set,
        now,
    )
    .await?;
    Ok(true)
}

/// Loads all entry IDs currently in [`UP_NEXT_COLLECTION_ID`] in explicit queue order.
pub async fn load_audio_queue_entry_ids_in_conn(
    conn: &mut SqliteConnection,
) -> std::result::Result<Vec<String>, sqlx::Error> {
    let rows = AudioQueueRepo::load_queue_rows_in_conn(conn).await?;
    Ok(rows.into_iter().map(|(id, _)| id).collect())
}

/// Applies an explicit full queue ordering to [`UP_NEXT_COLLECTION_ID`] inside `tx`, inserting
/// any newly queued IDs (clearing stale tombstones) and updating positions/HLCs only on modified
/// rows so repeated imports are idempotent.
pub async fn replace_audio_queue_order_in_tx(
    tx: &mut WriteTx<'_>,
    ordered_ids: &[String],
    now: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    if ordered_ids.is_empty() {
        return Ok(());
    }
    let rows = AudioQueueRepo::load_queue_rows_in_conn(tx.conn()).await?;
    let existing_pos: HashMap<String, Option<f64>> = rows.into_iter().collect();
    let inserted_set: HashSet<&str> = ordered_ids
        .iter()
        .map(String::as_str)
        .filter(|id| !existing_pos.contains_key(*id))
        .collect();
    AudioQueueRepo::rewrite_queue_positions_in_tx(
        tx,
        ordered_ids,
        &existing_pos,
        &inserted_set,
        now,
    )
    .await
}

/// Appends the canonical SQL `AND ...` predicates that decide whether `entries i` (joined with
/// `LEFT JOIN entry_state es ON es.entry_id = i.id`) is eligible to appear in Audio `Up Next`.
pub fn push_audio_queue_eligibility_where_sql(qb: &mut QueryBuilder<Sqlite>) {
    qb.push(" AND i.merged_into_id IS NULL AND NOT ")
        .push(IS_GROUP_DISMISSED_SQL_I)
        .push(
            " AND NOT (
                  COALESCE(es.inbox_state, 'none') = 'none'
                  AND es.read_at IS NOT NULL
                  AND NOT ",
        )
        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
        .push(") AND NOT ")
        .push(IS_GROUP_CONSUMED_SQL_I)
        .push(
            " AND (
                  EXISTS (
                      SELECT 1 FROM entry_media m_qa
                      WHERE m_qa.entry_id = i.id
                        AND m_qa.media_type = 'audio'
                        AND m_qa.remote_url IS NOT NULL
                        AND TRIM(m_qa.remote_url) != ''
                  )
                  OR (
                      i.kind = 'podcast_episode'
                      AND (
                          EXISTS (
                              SELECT 1 FROM entry_media m_qv
                              WHERE m_qv.entry_id = i.id
                                AND m_qv.media_type = 'video'
                                AND m_qv.id LIKE 'enclosure:%'
                                AND m_qv.remote_url IS NOT NULL
                                AND TRIM(m_qv.remote_url) != ''
                          )
                          OR TRIM(COALESCE(json_extract(i.metadata_json, '$.video_url'), '')) != ''
                      )
                  )
              )",
        );
}

#[derive(Debug, Clone, Copy)]
pub struct AudioQueueRepo<'a> {
    pool: &'a SqlitePool,
    write_lock: &'a WriteLock,
}

impl<'a> AudioQueueRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    async fn list_audio_queue_in_conn(
        conn: &mut SqliteConnection,
    ) -> std::result::Result<Vec<Item>, sqlx::Error> {
        let mut qb = QueryBuilder::<Sqlite>::new("");
        push_item_select_projection(
            &mut qb,
            ItemContentProjection::MetadataOnly,
            "FROM collection_entries ce_q JOIN entries i ON i.id = ce_q.entry_id",
        );
        qb.push(" WHERE ce_q.collection_id = ").push_bind(UP_NEXT_COLLECTION_ID);
        push_audio_queue_eligibility_where_sql(&mut qb);
        qb.push(
            " ORDER BY COALESCE(ce_q.position, 1e12) ASC, ce_q.added_at ASC, ce_q.entry_id ASC",
        );
        qb.build_query_as::<Item>().fetch_all(&mut *conn).await
    }

    async fn load_item_by_id_in_conn(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<Option<Item>, sqlx::Error> {
        let mut qb = QueryBuilder::<Sqlite>::new("");
        push_item_select_projection(&mut qb, ItemContentProjection::MetadataOnly, "FROM entries i");
        qb.push(" WHERE i.id = ").push_bind(entry_id).push(" AND i.merged_into_id IS NULL");
        qb.build_query_as::<Item>().fetch_optional(&mut *conn).await
    }

    async fn load_queue_rows_in_conn(
        conn: &mut SqliteConnection,
    ) -> std::result::Result<Vec<(String, Option<f64>)>, sqlx::Error> {
        sqlx::query_as(
            "SELECT entry_id, position
             FROM collection_entries
             WHERE collection_id = ?
             ORDER BY COALESCE(position, 1e12) ASC, added_at ASC, entry_id ASC",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .fetch_all(&mut *conn)
        .await
    }

    async fn rewrite_queue_positions_in_tx(
        tx: &mut WriteTx<'_>,
        ordered_ids: &[String],
        existing_pos: &HashMap<String, Option<f64>>,
        inserted_ids: &HashSet<&str>,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let mut promoted_ids: Vec<String> = Vec::new();
        for (idx, eid) in ordered_ids.iter().enumerate() {
            #[expect(clippy::cast_precision_loss)]
            let new_pos = (idx + 1) as f64;
            if inserted_ids.contains(eid.as_str()) {
                let nat_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, eid);
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::CollectionEntry, &nat_key)
                    .await?;
                let ce_hlc = tx.next_hlc().await?;
                sqlx::query(
                    "INSERT INTO collection_entries (collection_id, entry_id, position, added_at, hlc)
                     VALUES (?, ?, ?, ?, ?)
                     ON CONFLICT(collection_id, entry_id) DO UPDATE SET
                         position = excluded.position,
                         hlc = excluded.hlc",
                )
                .bind(UP_NEXT_COLLECTION_ID)
                .bind(eid)
                .bind(new_pos)
                .bind(now)
                .bind(&ce_hlc)
                .execute(tx.conn())
                .await?;
                promoted_ids.push(eid.clone());
            } else {
                let needs_update = existing_pos
                    .get(eid)
                    .copied()
                    .flatten()
                    .is_none_or(|old_pos| (old_pos - new_pos).abs() > f64::EPSILON);
                if needs_update {
                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "UPDATE collection_entries
                         SET position = ?, hlc = ?
                         WHERE collection_id = ? AND entry_id = ?",
                    )
                    .bind(new_pos)
                    .bind(&ce_hlc)
                    .bind(UP_NEXT_COLLECTION_ID)
                    .bind(eid)
                    .execute(tx.conn())
                    .await?;
                }
            }
        }
        if !promoted_ids.is_empty() {
            crate::db::FeedRepo::bump_private_feed_members_on_promotion_in_tx(
                tx.conn(),
                &promoted_ids,
            )
            .await?;
        }
        Ok(())
    }

    /// Lists playable, non-archived, non-finished items currently in the synced audio queue
    /// (`UP_NEXT_COLLECTION_ID`) in explicit queue order.
    pub async fn list_audio_queue(&self) -> DbResult<Vec<Item>> {
        let mut conn = self.pool.acquire().await?;
        Ok(Self::list_audio_queue_in_conn(&mut conn).await?)
    }

    /// Returns `true` if `entry_id` is currently active in [`UP_NEXT_COLLECTION_ID`] (matching
    /// [`Self::list_audio_queue`]'s group-dismissed and group-consumed exclusion rules).
    pub async fn is_entry_in_audio_queue(&self, entry_id: &str) -> DbResult<bool> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT 1
             FROM collection_entries ce_q
             JOIN entries i ON i.id = ce_q.entry_id
             LEFT JOIN entry_state es ON es.entry_id = i.id
             WHERE ce_q.collection_id = ",
        );
        qb.push_bind(UP_NEXT_COLLECTION_ID)
            .push(" AND ce_q.entry_id = ")
            .push_bind(entry_id)
            .push(" AND i.merged_into_id IS NULL AND NOT ")
            .push(IS_GROUP_DISMISSED_SQL_I)
            .push(
                " AND NOT (
                      COALESCE(es.inbox_state, 'none') = 'none'
                      AND es.read_at IS NOT NULL
                      AND NOT ",
            )
            .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
            .push(") AND NOT ")
            .push(IS_GROUP_CONSUMED_SQL_I)
            .push(" LIMIT 1");
        let found: Option<i64> = qb.build_query_scalar().fetch_optional(self.pool).await?;
        Ok(found.is_some())
    }

    /// Adds (or repositions) a playable entry in the synced audio queue (`UP_NEXT_COLLECTION_ID`).
    pub async fn add_to_audio_queue(
        &self,
        entry_id: &str,
        placement: AudioQueuePlacement,
        active_entry_id: Option<&str>,
    ) -> DbResult<Vec<Item>> {
        let trimmed = entry_id.trim();
        if trimmed.is_empty() {
            return Err(DbError::NotFound("Entry".to_owned()));
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let canon_id = CatalogRepo::follow_merged_id_in_tx(tx.conn(), trimmed)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{trimmed}'")))?;

        let item = Self::load_item_by_id_in_conn(tx.conn(), &canon_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{canon_id}'")))?;

        if item.is_finished || matches!(item.status, ItemStatus::Archived) {
            return Err(DbError::InvalidInput(
                "Archived or finished items cannot be added to the audio queue".to_owned(),
            ));
        }
        if !item.is_audio_queue_playable() {
            return Err(DbError::InvalidInput(
                "Entry has no playable audio or podcast video stream".to_owned(),
            ));
        }

        let rows = Self::load_queue_rows_in_conn(tx.conn()).await?;
        let existing_pos: HashMap<String, Option<f64>> = rows.iter().cloned().collect();
        let already_queued = existing_pos.contains_key(&canon_id);

        let canon_active = match active_entry_id.map(str::trim).filter(|s| !s.is_empty()) {
            Some(raw_active) => CatalogRepo::follow_merged_id_in_tx(tx.conn(), raw_active)
                .await?
                .or_else(|| Some(raw_active.to_owned())),
            None => None,
        };

        let mut ordered_ids: Vec<String> = rows.into_iter().map(|(id, _)| id).collect();
        let mut should_rewrite = true;

        match placement {
            AudioQueuePlacement::End => {
                if already_queued {
                    should_rewrite = false;
                } else {
                    ordered_ids.push(canon_id.clone());
                }
            }
            AudioQueuePlacement::Top => {
                ordered_ids.retain(|id| id != &canon_id);
                ordered_ids.insert(0, canon_id.clone());
            }
            AudioQueuePlacement::Next => {
                if already_queued && canon_active.as_deref() == Some(canon_id.as_str()) {
                    should_rewrite = false;
                } else {
                    ordered_ids.retain(|id| id != &canon_id);
                    let insert_idx = canon_active
                        .as_deref()
                        .and_then(|aid| ordered_ids.iter().position(|id| id == aid))
                        .map_or(0, |idx| idx + 1);
                    ordered_ids.insert(insert_idx, canon_id.clone());
                }
            }
        }

        if should_rewrite {
            let mut inserted_ids = HashSet::new();
            if !already_queued {
                inserted_ids.insert(canon_id.as_str());
            }
            Self::rewrite_queue_positions_in_tx(
                &mut tx,
                &ordered_ids,
                &existing_pos,
                &inserted_ids,
                now,
            )
            .await?;
        }

        let items = Self::list_audio_queue_in_conn(tx.conn()).await?;
        tx.commit().await?;
        Ok(items)
    }

    /// Reorders current members of the synced audio queue according to `entry_ids`.
    ///
    /// Unknown or non-queued IDs are ignored; any currently-queued items omitted from `entry_ids`
    /// are preserved at the end in their existing relative order.
    pub async fn reorder_audio_queue(&self, entry_ids: &[String]) -> DbResult<Vec<Item>> {
        if entry_ids.len() > MAX_AUDIO_QUEUE_REORDER_IDS {
            return Err(DbError::InvalidInput(format!(
                "Cannot reorder more than {MAX_AUDIO_QUEUE_REORDER_IDS} audio queue entries at once"
            )));
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let rows = Self::load_queue_rows_in_conn(tx.conn()).await?;
        if rows.is_empty() {
            tx.commit().await?;
            return Ok(Vec::new());
        }
        let existing_pos: HashMap<String, Option<f64>> = rows.iter().cloned().collect();

        let mut new_order: Vec<String> = Vec::with_capacity(rows.len());
        let mut seen_raw: HashSet<&str> = HashSet::with_capacity(entry_ids.len());
        let mut seen: HashSet<String> = HashSet::with_capacity(rows.len());

        for raw_id in entry_ids {
            let trimmed = raw_id.trim();
            if trimmed.is_empty() || !seen_raw.insert(trimmed) {
                continue;
            }
            let resolved = if existing_pos.contains_key(trimmed) {
                trimmed.to_owned()
            } else if let Some(canon) =
                CatalogRepo::follow_merged_id_in_tx(tx.conn(), trimmed).await?
                && existing_pos.contains_key(&canon)
            {
                canon
            } else {
                continue;
            };
            if seen.insert(resolved.clone()) {
                new_order.push(resolved);
            }
        }

        for (existing_id, _) in rows {
            if seen.insert(existing_id.clone()) {
                new_order.push(existing_id);
            }
        }

        let empty_inserted = HashSet::new();
        Self::rewrite_queue_positions_in_tx(
            &mut tx,
            &new_order,
            &existing_pos,
            &empty_inserted,
            now,
        )
        .await?;
        let items = Self::list_audio_queue_in_conn(tx.conn()).await?;
        tx.commit().await?;
        Ok(items)
    }

    /// Removes `entry_id` from the synced audio queue and records a `collection_entry` tombstone
    /// so peer sync propagates the removal.
    pub async fn remove_from_audio_queue(&self, entry_id: &str) -> DbResult<Vec<Item>> {
        let trimmed = entry_id.trim();
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        if !trimmed.is_empty() {
            let canon_id = CatalogRepo::follow_merged_id_in_tx(tx.conn(), trimmed)
                .await?
                .unwrap_or_else(|| trimmed.to_owned());
            let _ = remove_entry_from_audio_queue_in_tx(&mut tx, &canon_id, now).await?;
        }

        let items = Self::list_audio_queue_in_conn(tx.conn()).await?;
        tx.commit().await?;
        Ok(items)
    }

    /// Removes all items from the synced audio queue and records a `collection_entry` tombstone
    /// for every removed entry.
    pub async fn clear_audio_queue(&self) -> DbResult<Vec<Item>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let removed_ids: Vec<String> = sqlx::query_scalar(
            "SELECT entry_id FROM collection_entries WHERE collection_id = ?
             ORDER BY COALESCE(position, 1e12) ASC, added_at ASC, entry_id ASC",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .fetch_all(tx.conn())
        .await?;

        if !removed_ids.is_empty() {
            sqlx::query("DELETE FROM collection_entries WHERE collection_id = ?")
                .bind(UP_NEXT_COLLECTION_ID)
                .execute(tx.conn())
                .await?;
            for eid in removed_ids {
                let nat_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, &eid);
                SyncRepo::record_tombstone(
                    &mut tx,
                    ActivityEntityType::CollectionEntry,
                    &nat_key,
                    now,
                )
                .await?;
            }
        }

        tx.commit().await?;
        Ok(Vec::new())
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::domain::{
        ArchiveBatchOptions, ArchiveBatchScope, AudioQueuePlacement, FeedType, ItemStatus,
        ProgressSource,
    };
    use url::Url;

    use super::*;
    use crate::db::{Db, ReadAtPatch};

    async fn seed_podcast_episodes(db: &Db) -> (String, Vec<String>) {
        let feed_url = Url::parse("https://queuepod.example.com/feed.xml").unwrap();
        let feed =
            db.feeds().create(FeedType::Podcast, &feed_url, Some("Queue Pod"), None).await.unwrap();
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Queue Pod</title>
            <item>
                <title>Ep 1</title>
                <guid>q-ep-1</guid>
                <link>https://queuepod.example.com/ep/1</link>
                <enclosure url="https://cdn.queuepod.example.com/ep1.mp3" length="1000000" type="audio/mpeg"/>
                <itunes:duration>10:00</itunes:duration>
            </item>
            <item>
                <title>Ep 2</title>
                <guid>q-ep-2</guid>
                <link>https://queuepod.example.com/ep/2</link>
                <enclosure url="https://cdn.queuepod.example.com/ep2.mp3" length="2000000" type="audio/mpeg"/>
                <itunes:duration>20:00</itunes:duration>
            </item>
            <item>
                <title>Ep 3 No Duration</title>
                <guid>q-ep-3</guid>
                <link>https://queuepod.example.com/ep/3</link>
                <enclosure url="https://cdn.queuepod.example.com/ep3.mp3" length="3000000" type="audio/mpeg"/>
            </item>
            <item>
                <title>Ep 4 Video Podcast</title>
                <guid>q-ep-4</guid>
                <link>https://queuepod.example.com/ep/4</link>
                <enclosure url="https://cdn.queuepod.example.com/ep4.mp4" length="4000000" type="video/mp4"/>
                <itunes:duration>30:00</itunes:duration>
            </item>
        </channel>
        </rss>"#;
        let batch =
            crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml).unwrap();
        let ids: Vec<String> = db
            .feeds()
            .record_poll_batch(&feed.id, &batch)
            .await
            .unwrap()
            .into_iter()
            .map(|(id, _)| id)
            .collect();
        (feed.id, ids)
    }

    #[tokio::test]
    async fn test_audio_queue_add_placements_validation_merged_id_and_durations() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_feed_id, eps) = seed_podcast_episodes(&db).await;
        let (ep1, ep2, ep3, ep4) = (&eps[0], &eps[1], &eps[2], &eps[3]);

        // Set partial progress on ep1 (50% of 600s -> 300s remaining)
        db.items()
            .update_with_source(
                ep1,
                None,
                None,
                Some(0.5),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap();

        // End placement appends; duplicate End is idempotent no-op
        let q =
            db.audio_queue().add_to_audio_queue(ep1, AudioQueuePlacement::End, None).await.unwrap();
        assert_eq!(q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(), vec![ep1.as_str()]);
        let q =
            db.audio_queue().add_to_audio_queue(ep2, AudioQueuePlacement::End, None).await.unwrap();
        assert_eq!(
            q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep1.as_str(), ep2.as_str()]
        );
        let q =
            db.audio_queue().add_to_audio_queue(ep1, AudioQueuePlacement::End, None).await.unwrap();
        assert_eq!(
            q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep1.as_str(), ep2.as_str()]
        );

        // Top inserts at index 0
        let q =
            db.audio_queue().add_to_audio_queue(ep3, AudioQueuePlacement::Top, None).await.unwrap();
        assert_eq!(
            q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep3.as_str(), ep1.as_str(), ep2.as_str()]
        );

        // Next with active_entry_id inserts right after active item (ep4 is a video podcast episode!)
        let q = db
            .audio_queue()
            .add_to_audio_queue(ep4, AudioQueuePlacement::Next, Some(ep1))
            .await
            .unwrap();
        assert_eq!(
            q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep3.as_str(), ep1.as_str(), ep4.as_str(), ep2.as_str()]
        );

        // Next with missing active_entry_id falls back to index 0
        let q = db
            .audio_queue()
            .add_to_audio_queue(ep2, AudioQueuePlacement::Next, Some("not-in-queue"))
            .await
            .unwrap();
        assert_eq!(
            q.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep2.as_str(), ep3.as_str(), ep1.as_str(), ep4.as_str()]
        );

        // Duration totals: ep2=1200 (rem 1200), ep3=None (0), ep1=600 (rem 300), ep4=1800 (rem 1800)
        let mut q_with_rich_title = q;
        q_with_rich_title[0].title = "Ep 2 in <i>Nature</i> &amp; H<sub>2</sub>O".to_owned();
        let resp = crate::api::views::AudioQueueResponse::from_items(q_with_rich_title, false);
        assert_eq!(resp.items.len(), 4);
        assert_eq!(resp.remaining_duration_secs, 3300);
        assert_eq!(
            resp.title_html.get(ep2.as_str()).map(String::as_str),
            Some("Ep 2 in <i>Nature</i> &amp; H<sub>2</sub>O")
        );
        assert_eq!(resp.title_html.get(ep1.as_str()).map(String::as_str), Some("Ep 1"));
        assert_eq!(roche_core::domain::compute_remaining_duration_secs(Some(100), 0.333), 67);
        assert_eq!(roche_core::domain::compute_remaining_duration_secs(Some(1000), 0.98), 0);
        assert_eq!(roche_core::domain::compute_remaining_duration_secs(Some(1000), 0.99), 0);
        assert_eq!(roche_core::domain::compute_remaining_duration_secs(Some(1000), 0.97), 30);
        assert_eq!(roche_core::domain::compute_remaining_duration_secs(None, 0.5), 0);

        // Reject unplayable article and plain YouTube video
        let art_url = Url::parse("https://blog.example.com/post").unwrap();
        let art = db.items().save_manual_with_tags(&art_url, "Blog Post", &[]).await.unwrap().0;
        assert!(matches!(
            db.audio_queue().add_to_audio_queue(&art.id, AudioQueuePlacement::End, None).await,
            Err(DbError::InvalidInput(_))
        ));

        let yt_url = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let yt = db.items().save_manual_with_tags(&yt_url, "YT Vid", &[]).await.unwrap().0;
        assert!(matches!(
            db.audio_queue().add_to_audio_queue(&yt.id, AudioQueuePlacement::End, None).await,
            Err(DbError::InvalidInput(_))
        ));

        // Reject missing ID -> NotFound
        assert!(matches!(
            db.audio_queue()
                .add_to_audio_queue("does-not-exist", AudioQueuePlacement::End, None)
                .await,
            Err(DbError::NotFound(_))
        ));

        // Merged ID resolves through merged_into_id
        sqlx::query(
            "INSERT INTO entries (id, kind, title, merged_into_id, created_at, updated_at, hlc)
             VALUES ('merged-ep1', 'podcast_episode', 'Old Ep 1', ?, ?, ?, '0001-0000-s')",
        )
        .bind(ep1)
        .bind(now_utc())
        .bind(now_utc())
        .execute(db.pool())
        .await
        .unwrap();
        let q = db
            .audio_queue()
            .add_to_audio_queue("merged-ep1", AudioQueuePlacement::Top, None)
            .await
            .unwrap();
        assert_eq!(q[0].id, *ep1);

        // Archived/dismissed & finished episodes are rejected
        db.items().dismiss(ep3).await.unwrap();
        assert!(matches!(
            db.audio_queue().add_to_audio_queue(ep3, AudioQueuePlacement::End, None).await,
            Err(DbError::InvalidInput(_))
        ));
        db.items().finish_reader_item(ep4, None).await.unwrap();
        assert!(matches!(
            db.audio_queue().add_to_audio_queue(ep4, AudioQueuePlacement::End, None).await,
            Err(DbError::InvalidInput(_))
        ));
    }

    #[tokio::test]
    async fn test_audio_queue_reorder_remove_clear_and_auto_prune_tombstones() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_feed_id, eps) = seed_podcast_episodes(&db).await;
        let (ep1, ep2, ep3, ep4) = (&eps[0], &eps[1], &eps[2], &eps[3]);

        for ep in [ep1, ep2, ep3, ep4] {
            db.audio_queue().add_to_audio_queue(ep, AudioQueuePlacement::End, None).await.unwrap();
        }

        // Partial reorder ignores unknown IDs and preserves omitted items at end
        let reordered = db
            .audio_queue()
            .reorder_audio_queue(&[
                "unknown-id".to_owned(),
                ep3.clone(),
                ep1.clone(),
                ep3.clone(), // duplicate ignored
            ])
            .await
            .unwrap();
        assert_eq!(
            reordered.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep3.as_str(), ep1.as_str(), ep2.as_str(), ep4.as_str()]
        );

        // Remove writes collection_entry tombstone
        let after_rm = db.audio_queue().remove_from_audio_queue(ep3).await.unwrap();
        assert_eq!(
            after_rm.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(),
            vec![ep1.as_str(), ep2.as_str(), ep4.as_str()]
        );
        let rm_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep3);
        let rm_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&rm_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(rm_tomb.is_some(), "remove must record collection_entry tombstone");

        // Re-adding ep3 clears its tombstone
        db.audio_queue().add_to_audio_queue(ep3, AudioQueuePlacement::End, None).await.unwrap();
        let cleared_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&rm_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(cleared_tomb.is_none(), "re-adding must clear collection_entry tombstone");

        // Auto-prune on finish_reader_item removes from UP_NEXT and records tombstone
        db.items().finish_reader_item(ep1, None).await.unwrap();
        let fin_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep1);
        let fin_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&fin_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(fin_tomb.is_some(), "finish must auto-prune audio queue with tombstone");

        // Auto-prune on audio playback auto-finish (>= 0.98) records tombstone
        db.items()
            .update_with_source(
                ep2,
                None,
                None,
                Some(0.99),
                ReadAtPatch::Unchanged,
                Some(ProgressSource::Audio),
            )
            .await
            .unwrap();
        let autofin_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep2);
        let autofin_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&autofin_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(autofin_tomb.is_some(), "auto-finish must auto-prune audio queue with tombstone");

        // Batch dismiss protects Audio Up Next items: leaves ep4 unread & queued with no tombstone
        let batch_outcome = db
            .items()
            .archive_batch(
                &ArchiveBatchScope::Items { item_ids: vec![ep4.clone()], feed_id: None },
                ArchiveBatchOptions::default(),
            )
            .await
            .unwrap();
        assert_eq!(batch_outcome.archived_count, 0);
        assert_eq!(batch_outcome.archived_ids, Vec::<String>::new());
        assert_eq!(batch_outcome.protected_count, 1);
        assert_eq!(db.items().get(ep4).await.unwrap().unwrap().status, ItemStatus::Unread);
        assert_eq!(db.audio_queue().list_audio_queue().await.unwrap().len(), 2);
        let ep4_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep4);
        let pre_dismiss_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&ep4_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            pre_dismiss_tomb.is_none(),
            "batch dismiss must not prune or tombstone Audio Up Next items"
        );

        // Single-item dismiss still auto-prunes Audio Up Next and records tombstone
        assert!(db.items().dismiss(ep4).await.unwrap());
        assert_eq!(db.items().get(ep4).await.unwrap().unwrap().status, ItemStatus::Archived);
        let dismiss_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&ep4_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            dismiss_tomb.is_some(),
            "single-item dismiss must auto-prune audio queue with tombstone"
        );

        // Remaining item is ep3; clear removes it and writes tombstone
        assert_eq!(db.audio_queue().list_audio_queue().await.unwrap().len(), 1);
        let cleared = db.audio_queue().clear_audio_queue().await.unwrap();
        assert!(cleared.is_empty());
        let ep3_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&rm_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            ep3_tomb.is_some(),
            "clear must record collection_entry tombstones for all removed items"
        );

        // [B4] Reorder rejects > MAX_AUDIO_QUEUE_REORDER_IDS with InvalidInput
        let oversized: Vec<String> =
            (0..=MAX_AUDIO_QUEUE_REORDER_IDS).map(|i| format!("id-{i}")).collect();
        assert!(matches!(
            db.audio_queue().reorder_audio_queue(&oversized).await,
            Err(DbError::InvalidInput(_))
        ));
    }

    #[tokio::test]
    async fn test_audio_queue_prune_on_diary_transition_non_history_delete_and_synced_consumed() {
        use roche_core::hlc::HlcTimestamp;

        use crate::db::{ConsumptionStatus, PeerSyncRequest, SyncConsumptionLogRecord};

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_feed_id, eps) = seed_podcast_episodes(&db).await;
        let (ep1, ep2, ep3, ep4) = (&eps[0], &eps[1], &eps[2], &eps[3]);
        for ep in [ep1, ep2, ep3, ep4] {
            db.audio_queue().add_to_audio_queue(ep, AudioQueuePlacement::End, None).await.unwrap();
        }

        // 1. Diary status transition Started -> Consumed removes from audio queue with tombstone
        let started_log = db
            .catalog()
            .log_consumption(ep1, ConsumptionStatus::Started, None, None)
            .await
            .unwrap();
        assert!(
            db.audio_queue().list_audio_queue().await.unwrap().iter().any(|i| i.id == *ep1),
            "Started log should keep episode queued"
        );
        db.catalog()
            .update_consumption_log(
                &started_log.id,
                Some(ConsumptionStatus::Consumed),
                crate::util::Patch::Unchanged,
                None,
            )
            .await
            .unwrap();
        let ep1_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep1);
        let ep1_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&ep1_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(ep1_tomb.is_some(), "diary transition to Consumed must emit queue tombstone");

        // 2. Non-history item delete emits collection_entry tombstone before CASCADE delete
        assert!(db.items().delete(ep2).await.unwrap());
        let ep2_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep2);
        let ep2_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&ep2_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            ep2_tomb.is_some(),
            "deleting a non-history item must emit collection_entry tombstone before cascade"
        );

        // 3. Synced consumed log with newer HLC prunes queued row (without writing a fresh tombstone)
        let newer_hlc = HlcTimestamp::from_datetime(
            now_utc() + jiff::SignedDuration::from_secs(60),
            "peer-remote",
        )
        .encode();
        let older_hlc = HlcTimestamp::from_datetime(
            now_utc() - jiff::SignedDuration::from_secs(60),
            "peer-old",
        )
        .encode();
        db.sync()
            .merge_peer_state(&PeerSyncRequest {
                peer_id: "peer-remote".to_owned(),
                since_seq: 0,
                consumption_log: vec![
                    SyncConsumptionLogRecord {
                        id: "sync-consumed-ep3".to_owned(),
                        entry_id: ep3.clone(),
                        ts: now_utc(),
                        status: ConsumptionStatus::Consumed,
                        notes: None,
                        created_at: Some(now_utc()),
                        hlc: newer_hlc,
                    },
                    SyncConsumptionLogRecord {
                        id: "sync-consumed-ep4-stale".to_owned(),
                        entry_id: ep4.clone(),
                        ts: now_utc() - jiff::SignedDuration::from_secs(60),
                        status: ConsumptionStatus::Consumed,
                        notes: None,
                        created_at: Some(now_utc() - jiff::SignedDuration::from_secs(60)),
                        hlc: older_hlc,
                    },
                ],
                ..PeerSyncRequest::default()
            })
            .await
            .unwrap();

        let ep3_queued: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(ep3)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(ep3_queued.is_none(), "synced newer Consumed log must prune queued row");
        let ep3_key = collection_entry_natural_key(UP_NEXT_COLLECTION_ID, ep3);
        let ep3_tomb: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'collection_entry' AND natural_key = ?",
        )
        .bind(&ep3_key)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            ep3_tomb.is_none(),
            "synced HLC-guarded prune must not mint a new server tombstone"
        );

        let ep4_queued: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(ep4)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            ep4_queued.is_some(),
            "older synced Consumed log must preserve newer UP_NEXT re-enqueue"
        );
    }

    #[tokio::test]
    async fn test_merge_entries_up_next_tombstone_lww_position_and_terminal_canonical() {
        use roche_core::hlc::HlcTimestamp;

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_feed_id, eps) = seed_podcast_episodes(&db).await;
        let (canon1, dup1, canon2, dup2) = (&eps[0], &eps[1], &eps[2], &eps[3]);

        // Case 1: Tombstoned UP_NEXT removal on canonical is NOT resurrected by merging a stale dup
        db.audio_queue().add_to_audio_queue(canon1, AudioQueuePlacement::End, None).await.unwrap();
        db.audio_queue().add_to_audio_queue(dup1, AudioQueuePlacement::End, None).await.unwrap();
        let stale_dup_hlc = HlcTimestamp::from_datetime(
            now_utc() - jiff::SignedDuration::from_secs(120),
            "peer-stale",
        )
        .encode();
        sqlx::query(
            "UPDATE collection_entries SET hlc = ? WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&stale_dup_hlc)
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(dup1)
        .execute(db.pool())
        .await
        .unwrap();
        // Removing canon1 records a fresh tombstone newer than stale_dup_hlc
        db.audio_queue().remove_from_audio_queue(canon1).await.unwrap();

        db.catalog().merge_entries(dup1, canon1).await.unwrap();
        let canon1_in_queue: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(canon1)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            canon1_in_queue.is_none(),
            "stale queued dup must NOT resurrect a tombstoned UP_NEXT removal on canonical"
        );

        // Case 2: Newer-HLC dup UP_NEXT position overwrites older canonical position cleanly
        db.audio_queue().add_to_audio_queue(canon2, AudioQueuePlacement::End, None).await.unwrap();
        db.audio_queue().add_to_audio_queue(dup2, AudioQueuePlacement::End, None).await.unwrap();
        let older_canon_hlc = HlcTimestamp::from_datetime(
            now_utc() - jiff::SignedDuration::from_secs(60),
            "peer-old",
        )
        .encode();
        let newer_dup_hlc = HlcTimestamp::from_datetime(
            now_utc() + jiff::SignedDuration::from_secs(60),
            "peer-new",
        )
        .encode();
        sqlx::query(
            "UPDATE collection_entries SET position = 9.0, hlc = ? WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&older_canon_hlc)
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(canon2)
        .execute(db.pool())
        .await
        .unwrap();
        sqlx::query(
            "UPDATE collection_entries SET position = 1.5, hlc = ? WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&newer_dup_hlc)
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(dup2)
        .execute(db.pool())
        .await
        .unwrap();

        db.catalog().merge_entries(dup2, canon2).await.unwrap();
        let (merged_pos, merged_hlc): (Option<f64>, String) = sqlx::query_as(
            "SELECT position, hlc FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(canon2)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(merged_pos, Some(1.5));
        assert_eq!(merged_hlc, newer_dup_hlc);

        // Case 3: Merging a queued dup onto an already-finished or archived/dismissed canonical
        //         does NOT create a zombie UP_NEXT row
        let feed2_url = Url::parse("https://mergepod2.example.com/feed.xml").unwrap();
        let feed2 = db
            .feeds()
            .create(FeedType::Podcast, &feed2_url, Some("Merge Pod 2"), None)
            .await
            .unwrap();
        let xml2 = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Merge Pod 2</title>
            <item>
                <title>Finished Canon</title>
                <guid>m2-1</guid>
                <enclosure url="https://cdn.mergepod2.example.com/1.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
                <title>Queued Dup 1</title>
                <guid>m2-2</guid>
                <enclosure url="https://cdn.mergepod2.example.com/2.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
                <title>Dismissed Canon</title>
                <guid>m2-3</guid>
                <enclosure url="https://cdn.mergepod2.example.com/3.mp3" length="1000" type="audio/mpeg"/>
            </item>
            <item>
                <title>Queued Dup 2</title>
                <guid>m2-4</guid>
                <enclosure url="https://cdn.mergepod2.example.com/4.mp3" length="1000" type="audio/mpeg"/>
            </item>
        </channel>
        </rss>"#;
        let batch2 =
            crate::ingest::FeedIngester::parse_feed_content(FeedType::Podcast, xml2).unwrap();
        let ids2: Vec<String> = db
            .feeds()
            .record_poll_batch(&feed2.id, &batch2)
            .await
            .unwrap()
            .into_iter()
            .map(|(id, _)| id)
            .collect();
        let (fin_canon, fin_dup, dism_canon, dism_dup) = (&ids2[0], &ids2[1], &ids2[2], &ids2[3]);

        db.items().finish_reader_item(fin_canon, None).await.unwrap();
        db.audio_queue().add_to_audio_queue(fin_dup, AudioQueuePlacement::End, None).await.unwrap();
        db.catalog().merge_entries(fin_dup, fin_canon).await.unwrap();
        let fin_zombie: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(fin_canon)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            fin_zombie.is_none(),
            "merging queued dup into finished canonical must not create zombie UP_NEXT"
        );

        db.items().dismiss(dism_canon).await.unwrap();
        db.audio_queue()
            .add_to_audio_queue(dism_dup, AudioQueuePlacement::End, None)
            .await
            .unwrap();
        db.catalog().merge_entries(dism_dup, dism_canon).await.unwrap();
        let dism_zombie: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(dism_canon)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(
            dism_zombie.is_none(),
            "merging queued dup into dismissed/archived canonical must not create zombie UP_NEXT"
        );
    }
}
