use roche_core::{UtcDateTime, time::duration_days};
use serde::{Deserialize, Serialize};
use sqlx::SqliteConnection;

use super::SyncRepo;
use crate::db::{ActivityEntityType, DbResult as Result, WriteTx};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
pub struct SyncTombstone {
    pub entity_type: ActivityEntityType,
    pub natural_key: String,
    pub deleted_at: UtcDateTime,
    #[serde(default)]
    pub hlc: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct TombstoneWriteOutcome {
    pub applied_incoming: bool,
    pub prev_sync_seq: Option<i64>,
}

impl SyncRepo<'_> {
    pub(crate) async fn record_tombstone(
        tx: &mut WriteTx<'_>,
        entity_type: ActivityEntityType,
        natural_key: &str,
        deleted_at: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let hlc = tx.next_hlc().await?;
        Self::record_tombstone_with_hlc(tx.conn(), entity_type, natural_key, deleted_at, &hlc).await
    }

    pub async fn record_tombstone_with_hlc(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        natural_key: &str,
        deleted_at: UtcDateTime,
        hlc: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let _ = Self::record_tombstone_with_hlc_tracked(
            conn,
            entity_type,
            natural_key,
            deleted_at,
            hlc,
        )
        .await?;
        Ok(())
    }

    pub(super) async fn record_tombstone_with_hlc_tracked(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        natural_key: &str,
        deleted_at: UtcDateTime,
        hlc: &str,
    ) -> std::result::Result<TombstoneWriteOutcome, sqlx::Error> {
        let recorded_at = crate::util::clock::now_utc();
        let existing: Option<(String, Option<UtcDateTime>, i64)> = sqlx::query_as(
            "SELECT hlc, recorded_at, sync_seq
             FROM sync_tombstones
             WHERE entity_type = ? AND natural_key = ?",
        )
        .bind(entity_type)
        .bind(natural_key)
        .fetch_optional(&mut *conn)
        .await?;

        match existing {
            None => {
                sqlx::query(
                    "INSERT INTO sync_tombstones (entity_type, natural_key, deleted_at, hlc, recorded_at)
                     VALUES (?, ?, ?, ?, ?)",
                )
                .bind(entity_type)
                .bind(natural_key)
                .bind(deleted_at)
                .bind(hlc)
                .bind(recorded_at)
                .execute(conn)
                .await?;
                Ok(TombstoneWriteOutcome { applied_incoming: true, prev_sync_seq: None })
            }
            Some((existing_hlc, existing_recorded_at, existing_sync_seq)) => {
                if roche_core::hlc::compare_hlc(hlc, &existing_hlc).is_gt() {
                    sqlx::query(
                        "UPDATE sync_tombstones
                         SET deleted_at = ?, hlc = ?, recorded_at = ?
                         WHERE entity_type = ? AND natural_key = ?",
                    )
                    .bind(deleted_at)
                    .bind(hlc)
                    .bind(recorded_at)
                    .bind(entity_type)
                    .bind(natural_key)
                    .execute(conn)
                    .await?;
                    Ok(TombstoneWriteOutcome {
                        applied_incoming: true,
                        prev_sync_seq: Some(existing_sync_seq),
                    })
                } else {
                    if existing_recorded_at.is_none() {
                        sqlx::query(
                            "UPDATE sync_tombstones
                             SET recorded_at = ?
                             WHERE entity_type = ? AND natural_key = ?",
                        )
                        .bind(recorded_at)
                        .bind(entity_type)
                        .bind(natural_key)
                        .execute(conn)
                        .await?;
                    }
                    Ok(TombstoneWriteOutcome {
                        applied_incoming: false,
                        prev_sync_seq: Some(existing_sync_seq),
                    })
                }
            }
        }
    }

    pub async fn clear_tombstone(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        natural_key: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        sqlx::query!(
            "DELETE FROM sync_tombstones WHERE entity_type = ? AND natural_key = ?",
            entity_type as _,
            natural_key,
        )
        .execute(conn)
        .await?;
        Ok(())
    }

    pub(crate) async fn copy_item_tombstones_for_feed_url_change(
        conn: &mut SqliteConnection,
        old_feed_url: &str,
        new_feed_url: &str,
    ) -> std::result::Result<(), sqlx::Error> {
        let old_canon = roche_core::identity::canonicalize_sync_url(old_feed_url);
        let new_canon = roche_core::identity::canonicalize_sync_url(new_feed_url);
        if old_canon.is_empty() || new_canon.is_empty() || old_canon == new_canon {
            return Ok(());
        }
        let old_prefix = format!("{old_canon}\0");
        let old_prefix_end = format!("{old_canon}\u{0001}");
        let rows: Vec<(String, UtcDateTime, String)> = sqlx::query_as(
            "SELECT natural_key, deleted_at, hlc
             FROM sync_tombstones
             WHERE entity_type = 'item'
               AND natural_key >= ?
               AND natural_key < ?",
        )
        .bind(&old_prefix)
        .bind(&old_prefix_end)
        .fetch_all(&mut *conn)
        .await?;
        for (natural_key, deleted_at, hlc) in rows {
            if let Some(item_part) = natural_key.strip_prefix(&old_prefix) {
                let migrated_key = format!("{new_canon}\0{item_part}");
                Self::record_tombstone_with_hlc(
                    &mut *conn,
                    ActivityEntityType::Item,
                    &migrated_key,
                    deleted_at,
                    &hlc,
                )
                .await?;
            }
        }
        Ok(())
    }

    pub async fn prune_tombstones_older_than_days(&self, days: i64) -> Result<u64> {
        let cutoff = crate::util::clock::now_utc().saturating_sub(duration_days(days.max(0)));
        let has_expired: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM sync_tombstones
             WHERE strftime('%Y-%m-%dT%H:%M:%fZ', COALESCE(recorded_at, deleted_at))
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ?)
             LIMIT 1",
        )
        .bind(cutoff)
        .fetch_optional(self.pool)
        .await?;
        if has_expired.is_none() {
            return Ok(0);
        }

        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let pruned_seqs: Vec<i64> = sqlx::query_scalar(
            "DELETE FROM sync_tombstones
             WHERE strftime('%Y-%m-%dT%H:%M:%fZ', COALESCE(recorded_at, deleted_at))
                 < strftime('%Y-%m-%dT%H:%M:%fZ', ?)
             RETURNING sync_seq",
        )
        .bind(cutoff)
        .fetch_all(tx.conn())
        .await?;

        if let Some(max_seq) = pruned_seqs.iter().copied().max() {
            sqlx::query(
                "UPDATE sync_clock SET min_retained_seq = MAX(min_retained_seq, ?) WHERE id = 1",
            )
            .bind(max_seq)
            .execute(tx.conn())
            .await?;
        }

        tx.commit().await?;
        Ok(u64::try_from(pruned_seqs.len()).unwrap_or(0))
    }
}
