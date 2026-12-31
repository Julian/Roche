use std::collections::HashSet;

use jiff::SignedDuration;
use roche_core::UtcDateTime;
use roche_core::{
    crdt::resolve_incoming_consumption_log_id,
    hlc::{compare_hlc, max_hlc},
    identity::{
        WANT_TO_READ_COLLECTION_ID, collection_entry_natural_key,
        deterministic_auto_consumption_log_id, deterministic_consumption_log_id,
    },
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    CatalogRepo,
    batch::BatchTxCache,
    models::{
        ActiveStartedEntry, ConsumptionLogRow, ConsumptionLogView, DiaryQuery, UpsertEntryInput,
    },
};
use crate::{
    db::{DbError, DbResult, WriteTx, sync::SyncRepo},
    domain::{ActivityEntityType, ConsumptionStatus, EntryKind},
    util::clock::now_utc,
};

/// Input for replaying a peer-synced `consumption_log` record inside a write transaction.
pub struct SyncedConsumptionLog<'a> {
    pub incoming_log_id: &'a str,
    pub raw_entry_id: &'a str,
    pub status: ConsumptionStatus,
    pub notes: Option<&'a str>,
    pub event_ts: UtcDateTime,
    pub now: UtcDateTime,
    pub explicit_hlc: Option<&'a str>,
}

struct ConsumptionWrite<'a> {
    log_id: &'a str,
    entry_id: &'a str,
    status: ConsumptionStatus,
    clean_notes: Option<&'a str>,
    event_ts: UtcDateTime,
    now: UtcDateTime,
    advance_generators: bool,
    explicit_hlc: Option<&'a str>,
}

/// Removes `entry_id` from all `Want` queues inside `tx` and records `collection_entry`
/// tombstones so peer sync propagates the promotion out of offline Want queues.
pub async fn remove_from_want_queues_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    ts: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    let want_col_ids: Vec<String> = sqlx::query_scalar(
        "SELECT ce.collection_id
         FROM collection_entries ce
         LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE ce.entry_id = ?
           AND (cs.collection_role = 'want' OR ce.collection_id = ?)",
    )
    .bind(entry_id)
    .bind(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
    .fetch_all(tx.conn())
    .await?;

    for col_id in want_col_ids {
        sqlx::query!(
            "DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            &col_id,
            entry_id,
        )
        .execute(tx.conn())
        .await?;
        let nat_key = collection_entry_natural_key(&col_id, entry_id);
        SyncRepo::record_tombstone(tx, ActivityEntityType::CollectionEntry, &nat_key, ts).await?;
        sqlx::query!("UPDATE entries SET updated_at = ? WHERE id = ?", ts as _, &col_id,)
            .execute(tx.conn())
            .await?;
    }
    Ok(())
}

/// Removes `entry_id` from all `Want` queues inside a sync transaction ONLY when the queued
/// membership's HLC is older than or equal to `synced_hlc`, without recording a `collection_entry`
/// tombstone.
///
/// Mirrors [`crate::db::prune_entry_from_audio_queue_if_older_in_tx`]: preserves genuinely newer
/// Want-queue re-additions while silently pruning stale memberships when a synced `'consumed'`
/// diary log arrives.
pub async fn prune_entry_from_want_queues_if_older_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    synced_hlc: &str,
) -> std::result::Result<usize, sqlx::Error> {
    let trimmed = entry_id.trim();
    let clean_hlc = synced_hlc.trim();
    if trimmed.is_empty() || clean_hlc.is_empty() {
        return Ok(0);
    }
    let rows: Vec<(String, String)> = sqlx::query_as(
        "SELECT ce.collection_id, ce.hlc
         FROM collection_entries ce
         LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
         WHERE ce.entry_id = ?
           AND (cs.collection_role = 'want' OR ce.collection_id = ?)",
    )
    .bind(trimmed)
    .bind(WANT_TO_READ_COLLECTION_ID)
    .fetch_all(&mut *conn)
    .await?;

    let mut pruned = 0usize;
    for (col_id, row_hlc) in rows {
        if compare_hlc(&row_hlc, clean_hlc).is_le() {
            let res = sqlx::query(
                "DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
            )
            .bind(&col_id)
            .bind(trimmed)
            .execute(&mut *conn)
            .await?;
            if res.rows_affected() > 0 {
                pruned = pruned.saturating_add(1);
            }
        }
    }
    Ok(pruned)
}

impl CatalogRepo<'_> {
    pub async fn log_consumption(
        &self,
        entry_id: &str,
        status: ConsumptionStatus,
        notes: Option<&str>,
        ts: Option<UtcDateTime>,
    ) -> DbResult<ConsumptionLogView> {
        let now = now_utc();
        let event_ts = ts.unwrap_or(now);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let (log_id, canon_id) =
            Self::log_consumption_in_tx(&mut tx, entry_id, status, notes, event_ts, now).await?;
        tx.commit().await?;

        self.load_consumption_log_view(&log_id, &canon_id).await
    }

    /// Atomically upserts a catalog entry and records a consumption log event in a single
    /// SQLite write transaction.
    pub async fn upsert_and_log_consumption(
        &self,
        input: &UpsertEntryInput,
        status: ConsumptionStatus,
        notes: Option<&str>,
        ts: Option<UtcDateTime>,
    ) -> DbResult<ConsumptionLogView> {
        let kind =
            input.kind.ok_or_else(|| DbError::InvalidInput("Entry kind is required".to_owned()))?;
        let title = input.title.trim();
        if title.is_empty() {
            return Err(DbError::InvalidInput("Entry title cannot be empty".to_owned()));
        }

        let now = now_utc();
        let event_ts = ts.unwrap_or(now);
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let (entry_id, _) = Self::upsert_entry_in_tx(
            &mut tx,
            input,
            kind,
            title,
            now,
            super::UpsertEntryTxOptions::default(),
        )
        .await?;
        let (log_id, canon_id) =
            Self::log_consumption_in_tx(&mut tx, &entry_id, status, notes, event_ts, now).await?;
        tx.commit().await?;

        self.load_consumption_log_view(&log_id, &canon_id).await
    }

    pub(crate) async fn load_consumption_log_view(
        &self,
        log_id: &str,
        canon_id: &str,
    ) -> DbResult<ConsumptionLogView> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let entry = Self::get_entry_in_tx(tx.conn(), canon_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{canon_id}'")))?;
        let row = sqlx::query_as!(
            ConsumptionLogRow,
            r#"SELECT id as "id!", entry_id as "entry_id!", ts as "ts!: UtcDateTime",
                      status as "status!: ConsumptionStatus", notes as "notes?",
                      created_at as "created_at!: UtcDateTime"
               FROM consumption_log
               WHERE id = ?"#,
            log_id,
        )
        .fetch_one(tx.conn())
        .await?;
        tx.commit().await?;
        Ok(ConsumptionLogView {
            id: row.id,
            entry,
            ts: row.ts,
            status: row.status,
            notes: row.notes,
            created_at: row.created_at,
        })
    }

    pub(crate) async fn log_consumption_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        status: ConsumptionStatus,
        notes: Option<&str>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> DbResult<(String, String)> {
        Self::log_consumption_cached_in_tx(tx, entry_id, status, notes, event_ts, now, None).await
    }

    pub(super) async fn log_consumption_cached_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        status: ConsumptionStatus,
        notes: Option<&str>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
        cache: Option<&mut BatchTxCache>,
    ) -> DbResult<(String, String)> {
        let canon_id = Self::follow_merged_id_in_tx(tx.conn(), entry_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))?;
        let clean_notes = notes.map(str::trim).filter(|s| !s.is_empty());
        let log_id = deterministic_consumption_log_id(
            &canon_id,
            event_ts.timestamp_millis(),
            status.as_str(),
        );
        Self::insert_consumption_and_engage_in_tx(
            tx,
            &ConsumptionWrite {
                log_id: &log_id,
                entry_id: &canon_id,
                status,
                clean_notes,
                event_ts,
                now,
                advance_generators: true,
                explicit_hlc: None,
            },
            cache,
        )
        .await?;
        Ok((log_id, canon_id))
    }

    /// Replays a peer-synced `consumption_log` record while preserving custom/timestamped log IDs,
    /// canonicalizing merged entry IDs, and deduplicating auto-completion log IDs across devices.
    ///
    /// Returns `(saved_log_id, canonical_entry_id, inserted_new)` so callers know whether a new
    /// log row was created or an existing row was deduplicated onto.
    ///
    /// Intentionally defers generator advancement so `merge_incoming_generators_in_tx` can first
    /// merge the peer's own generator state (with its HLC) before advancing any remaining terminal
    /// local draws.
    pub(crate) async fn log_consumption_with_id_in_tx(
        tx: &mut WriteTx<'_>,
        input: &SyncedConsumptionLog<'_>,
    ) -> DbResult<(String, String, bool)> {
        let canon_id = Self::follow_merged_id_in_tx(tx.conn(), input.raw_entry_id)
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{}'", input.raw_entry_id)))?;
        let resolved = resolve_incoming_consumption_log_id(
            input.incoming_log_id,
            input.raw_entry_id,
            &canon_id,
            input.event_ts.timestamp_millis(),
            input.status.as_str(),
        );
        if resolved.is_auto_log
            && let Some((auto_id, inserted_new)) =
                Self::ensure_auto_consumed_with_parents_inner_in_tx(
                    tx,
                    &canon_id,
                    input.notes,
                    input.event_ts,
                    input.now,
                    false,
                    input.explicit_hlc,
                )
                .await?
        {
            return Ok((auto_id, canon_id, inserted_new));
        }

        let clean_notes = input.notes.map(str::trim).filter(|s| !s.is_empty());
        let inserted_new = Self::insert_consumption_and_engage_in_tx(
            tx,
            &ConsumptionWrite {
                log_id: &resolved.log_id,
                entry_id: &canon_id,
                status: input.status,
                clean_notes,
                event_ts: input.event_ts,
                now: input.now,
                advance_generators: false,
                explicit_hlc: input.explicit_hlc,
            },
            None,
        )
        .await?;
        Ok((resolved.log_id, canon_id, inserted_new))
    }

    async fn detach_want_and_audio_queues_for_consumed_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        now: UtcDateTime,
        synced_hlc: Option<&str>,
    ) -> std::result::Result<(), sqlx::Error> {
        let sibling_ids =
            crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(tx.conn(), entry_id).await?;
        let rebroadcast_ids =
            crate::db::RebroadcastRepo::list_satisfied_rebroadcast_ids_in_tx(tx.conn(), entry_id)
                .await?;
        let all_ids = std::iter::once(entry_id)
            .chain(sibling_ids.iter().map(String::as_str))
            .chain(rebroadcast_ids.iter().map(String::as_str));
        if let Some(clean_hlc) = synced_hlc.map(str::trim).filter(|s| !s.is_empty()) {
            for target_id in all_ids {
                let _ =
                    prune_entry_from_want_queues_if_older_in_tx(tx.conn(), target_id, clean_hlc)
                        .await?;
                let _ = crate::db::prune_entry_from_audio_queue_if_older_in_tx(
                    tx.conn(),
                    target_id,
                    clean_hlc,
                )
                .await?;
            }
        } else {
            for target_id in all_ids {
                remove_from_want_queues_in_tx(tx, target_id, now).await?;
                let _ = crate::db::remove_entry_from_audio_queue_in_tx(tx, target_id, now).await?;
            }
        }
        Ok(())
    }

    /// Runs Want-queue cleanup, audio-queue HLC-guarded pruning, and parent engagement side
    /// effects when an existing log transitions to `Consumed` via a synced LWW update.
    pub(crate) async fn promote_entry_consumed_side_effects_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        event_ts: UtcDateTime,
        now: UtcDateTime,
        synced_hlc: &str,
    ) -> DbResult<()> {
        Self::detach_want_and_audio_queues_for_consumed_in_tx(tx, entry_id, now, Some(synced_hlc))
            .await?;
        Self::engage_consumed_parents_in_tx(tx, entry_id, event_ts, now).await?;
        Ok(())
    }

    /// Idempotently ensures `entry_id` has a `'consumed'` log using `deterministic_auto_consumption_log_id`
    /// (unless it already has a `'consumed'` log), removes it from `Want` queues, and engages parent
    /// `podcast`/`publication`/`channel`/`artist` entries.
    pub(crate) async fn ensure_auto_consumed_with_parents_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        notes: Option<&str>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> DbResult<Option<String>> {
        Ok(Self::ensure_auto_consumed_with_parents_inner_in_tx(
            tx, entry_id, notes, event_ts, now, true, None,
        )
        .await?
        .map(|(id, _)| id))
    }

    /// Same as [`Self::ensure_auto_consumed_with_parents_in_tx`], also reporting whether a new
    /// `'consumed'` row was actually inserted (`(log_id, inserted_new)`).
    pub(crate) async fn ensure_auto_consumed_with_parents_checked_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        notes: Option<&str>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> DbResult<Option<(String, bool)>> {
        Self::ensure_auto_consumed_with_parents_inner_in_tx(
            tx, entry_id, notes, event_ts, now, true, None,
        )
        .await
    }

    async fn ensure_auto_consumed_with_parents_inner_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        notes: Option<&str>,
        event_ts: UtcDateTime,
        now: UtcDateTime,
        advance_generators: bool,
        explicit_hlc: Option<&str>,
    ) -> DbResult<Option<(String, bool)>> {
        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), entry_id).await? else {
            return Ok(None);
        };
        let clean_notes = notes.map(str::trim).filter(|s| !s.is_empty());
        let clean_explicit = explicit_hlc.map(str::trim).filter(|s| !s.is_empty());

        let existing_consumed: Option<(String, Option<String>, String)> = sqlx::query_as(
            "SELECT id, notes, hlc
             FROM consumption_log
             WHERE entry_id = ? AND status = 'consumed'
             LIMIT 1",
        )
        .bind(&canon_id)
        .fetch_optional(tx.conn())
        .await?;

        if let Some((existing_id, existing_notes, existing_hlc)) = existing_consumed {
            if let Some(n) = clean_notes {
                if let Some(sync_hlc) = clean_explicit {
                    let next_hlc = max_hlc(&existing_hlc, sync_hlc);
                    let next_notes = existing_notes.as_deref().unwrap_or(n);
                    if existing_notes.is_none() || next_hlc != existing_hlc {
                        sqlx::query("UPDATE consumption_log SET notes = ?, hlc = ? WHERE id = ?")
                            .bind(next_notes)
                            .bind(next_hlc)
                            .bind(&existing_id)
                            .execute(tx.conn())
                            .await?;
                    }
                } else if existing_notes.is_none() {
                    let next_hlc = tx.next_hlc().await?;
                    sqlx::query("UPDATE consumption_log SET notes = ?, hlc = ? WHERE id = ?")
                        .bind(n)
                        .bind(&next_hlc)
                        .bind(&existing_id)
                        .execute(tx.conn())
                        .await?;
                }
            } else if let Some(sync_hlc) = clean_explicit {
                let next_hlc = max_hlc(&existing_hlc, sync_hlc);
                if next_hlc != existing_hlc {
                    sqlx::query("UPDATE consumption_log SET hlc = ? WHERE id = ?")
                        .bind(next_hlc)
                        .bind(&existing_id)
                        .execute(tx.conn())
                        .await?;
                }
            }
            Self::detach_want_and_audio_queues_for_consumed_in_tx(
                tx,
                &canon_id,
                now,
                clean_explicit,
            )
            .await?;
            Self::engage_consumed_parents_in_tx(tx, &canon_id, event_ts, now).await?;
            return Ok(Some((existing_id, false)));
        }

        let auto_id = deterministic_auto_consumption_log_id(&canon_id);
        let inserted_new = Self::insert_consumption_and_engage_in_tx(
            tx,
            &ConsumptionWrite {
                log_id: &auto_id,
                entry_id: &canon_id,
                status: ConsumptionStatus::Consumed,
                clean_notes,
                event_ts,
                now,
                advance_generators,
                explicit_hlc: clean_explicit,
            },
            None,
        )
        .await?;
        Ok(Some((auto_id, inserted_new)))
    }

    async fn insert_consumption_and_engage_in_tx(
        tx: &mut WriteTx<'_>,
        write: &ConsumptionWrite<'_>,
        cache: Option<&mut BatchTxCache>,
    ) -> DbResult<bool> {
        let existing: Option<(Option<String>, ConsumptionStatus, String)> =
            sqlx::query_as("SELECT notes, status, hlc FROM consumption_log WHERE id = ?")
                .bind(write.log_id)
                .fetch_optional(tx.conn())
                .await?;

        let explicit_non_empty = write.explicit_hlc.map(str::trim).filter(|s| !s.is_empty());
        if let Some((ref existing_notes, existing_status, _)) = existing
            && explicit_non_empty.is_none()
        {
            Self::handle_existing_local_consumption_in_tx(
                tx,
                write,
                existing_status,
                existing_notes.as_deref(),
                cache,
            )
            .await?;
            return Ok(false);
        }

        SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::ConsumptionLog, write.log_id)
            .await?;

        let existed_before = existing.is_some();
        let incoming_hlc = match explicit_non_empty {
            Some(h) => h.to_owned(),
            None => tx.next_hlc().await?,
        };
        let final_hlc = existing.as_ref().map_or_else(
            || incoming_hlc.clone(),
            |(_, _, ex_hlc)| max_hlc(ex_hlc, &incoming_hlc).to_owned(),
        );
        sqlx::query(
            "INSERT INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
             VALUES (?, ?, ?, ?, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                notes = COALESCE(excluded.notes, consumption_log.notes),
                hlc = excluded.hlc",
        )
        .bind(write.log_id)
        .bind(write.entry_id)
        .bind(write.event_ts)
        .bind(write.status)
        .bind(write.clean_notes)
        .bind(write.now)
        .bind(&final_hlc)
        .execute(tx.conn())
        .await?;

        Self::apply_consumption_side_effects_in_tx(tx, write, None, cache).await?;
        Ok(!existed_before)
    }

    async fn handle_existing_local_consumption_in_tx(
        tx: &mut WriteTx<'_>,
        write: &ConsumptionWrite<'_>,
        existing_status: ConsumptionStatus,
        existing_notes: Option<&str>,
        cache: Option<&mut BatchTxCache>,
    ) -> DbResult<()> {
        if write.clean_notes.is_some() && existing_notes != write.clean_notes {
            SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::ConsumptionLog, write.log_id)
                .await?;
            let log_hlc = tx.next_hlc().await?;
            sqlx::query("UPDATE consumption_log SET notes = ?, hlc = ? WHERE id = ?")
                .bind(write.clean_notes)
                .bind(&log_hlc)
                .bind(write.log_id)
                .execute(tx.conn())
                .await?;
        }
        Self::apply_consumption_side_effects_in_tx(tx, write, Some(existing_status), cache).await
    }

    async fn apply_consumption_side_effects_in_tx(
        tx: &mut WriteTx<'_>,
        write: &ConsumptionWrite<'_>,
        existing_local_status: Option<ConsumptionStatus>,
        mut cache: Option<&mut BatchTxCache>,
    ) -> DbResult<()> {
        let already_engaged = write.status == ConsumptionStatus::Consumed
            && cache
                .as_deref()
                .is_some_and(|c| c.engaged_consumed_entries.contains(write.entry_id));
        if write.status == ConsumptionStatus::Consumed && !already_engaged {
            if existing_local_status.is_some() {
                remove_from_want_queues_in_tx(tx, write.entry_id, write.now).await?;
                let _ =
                    crate::db::remove_entry_from_audio_queue_in_tx(tx, write.entry_id, write.now)
                        .await?;
            } else {
                Self::detach_want_and_audio_queues_for_consumed_in_tx(
                    tx,
                    write.entry_id,
                    write.now,
                    write.explicit_hlc,
                )
                .await?;
            }
            if existing_local_status != Some(ConsumptionStatus::Consumed) {
                Self::engage_consumed_parents_cached_in_tx(
                    tx,
                    write.entry_id,
                    write.event_ts,
                    write.now,
                    cache.as_deref_mut(),
                )
                .await?;
            }
            if let Some(c) = cache {
                c.engaged_consumed_entries.insert(write.entry_id.to_owned());
            }
        }
        let skip_gen = existing_local_status.is_some() && already_engaged;
        if write.advance_generators
            && !skip_gen
            && matches!(write.status, ConsumptionStatus::Consumed | ConsumptionStatus::Abandoned)
        {
            Self::advance_generators_for_entry_in_tx(tx, write.entry_id, write.now).await?;
        }
        Ok(())
    }

    async fn engage_consumed_parents_in_tx(
        tx: &mut WriteTx<'_>,
        canon_id: &str,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> DbResult<()> {
        Self::engage_consumed_parents_cached_in_tx(tx, canon_id, event_ts, now, None).await
    }

    async fn engage_consumed_parents_cached_in_tx(
        tx: &mut WriteTx<'_>,
        canon_id: &str,
        event_ts: UtcDateTime,
        now: UtcDateTime,
        mut cache: Option<&mut BatchTxCache>,
    ) -> DbResult<()> {
        let row_meta = sqlx::query!(
            r#"SELECT kind as "kind!: EntryKind", creators_json as "creators_json!"
               FROM entries WHERE id = ?"#,
            canon_id,
        )
        .fetch_one(tx.conn())
        .await?;
        let entry_kind = row_meta.kind;
        let creators_json = row_meta.creators_json;

        // Engage parent `podcast` / `publication` / `channel` when an episode/article/video is consumed.
        // Note: consuming a `song` intentionally NEVER auto-consumes its parent `album`!
        if !matches!(entry_kind, EntryKind::Song | EntryKind::Album) {
            let parent_feed_cols: Vec<String> = sqlx::query_scalar(
                "SELECT ce.collection_id
                 FROM collection_entries ce
                 JOIN entries pe ON pe.id = ce.collection_id
                 WHERE ce.entry_id = ?
                   AND pe.merged_into_id IS NULL
                   AND pe.kind IN ('podcast', 'publication', 'channel')",
            )
            .bind(canon_id)
            .fetch_all(tx.conn())
            .await?;
            for parent_id in parent_feed_cols {
                Self::ensure_once_consumed_in_tx(tx, &parent_id, event_ts, now).await?;
            }
        }

        // Engage `artist` creators when an `album` or `song` is consumed
        if matches!(entry_kind, EntryKind::Album | EntryKind::Song) {
            let creators: Vec<String> = serde_json::from_str(&creators_json).unwrap_or_default();
            for creator in creators {
                if !creator.trim().is_empty() {
                    let artist_id = Self::ensure_artist_entry_cached_in_tx(
                        tx,
                        &creator,
                        now,
                        cache.as_deref_mut(),
                    )
                    .await?;
                    let ce_hlc = tx.next_hlc().await?;
                    sqlx::query(
                        "INSERT OR IGNORE INTO collection_entries (collection_id, entry_id, added_at, hlc)
                         VALUES (?, ?, ?, ?)",
                    )
                    .bind(&artist_id)
                    .bind(canon_id)
                    .bind(now)
                    .bind(&ce_hlc)
                    .execute(tx.conn())
                    .await?;
                    let artist_already_consumed =
                        cache.as_deref().is_some_and(|c| c.consumed_artists.contains(&artist_id));
                    if !artist_already_consumed {
                        Self::ensure_once_consumed_in_tx(tx, &artist_id, event_ts, now).await?;
                        if let Some(c) = cache.as_deref_mut() {
                            c.consumed_artists.insert(artist_id);
                        }
                    }
                }
            }
        }
        Ok(())
    }

    pub(crate) async fn ensure_once_consumed_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        event_ts: UtcDateTime,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let already = sqlx::query_scalar!(
            r#"SELECT 1 as "found!: i64" FROM consumption_log WHERE entry_id = ? AND status = 'consumed' LIMIT 1"#,
            entry_id,
        )
        .fetch_optional(tx.conn())
        .await?;
        if already.is_none() {
            let log_id = deterministic_auto_consumption_log_id(entry_id);
            let log_hlc = tx.next_hlc().await?;
            let res = sqlx::query(
                "INSERT OR IGNORE INTO consumption_log (id, entry_id, ts, status, notes, created_at, hlc)
                 VALUES (?, ?, ?, 'consumed', NULL, ?, ?)",
            )
            .bind(&log_id)
            .bind(entry_id)
            .bind(event_ts)
            .bind(now)
            .bind(&log_hlc)
            .execute(tx.conn())
            .await?;
            if res.rows_affected() > 0 {
                SyncRepo::clear_tombstone(tx.conn(), ActivityEntityType::ConsumptionLog, &log_id)
                    .await?;
            }
        }
        Ok(())
    }

    async fn hydrate_diary_log_views(
        mut tx: crate::db::ReadTx<'_>,
        log_rows: Vec<ConsumptionLogRow>,
    ) -> DbResult<Vec<ConsumptionLogView>> {
        let unique_entry_ids: Vec<String> = log_rows
            .iter()
            .map(|r| r.entry_id.clone())
            .collect::<HashSet<_>>()
            .into_iter()
            .collect();
        let entry_map = Self::load_entries_by_ids_in_tx(tx.conn(), &unique_entry_ids).await?;
        tx.commit().await?;

        let mut out = Vec::with_capacity(log_rows.len());
        for row in log_rows {
            if let Some(entry) = entry_map.get(&row.entry_id) {
                out.push(ConsumptionLogView {
                    id: row.id,
                    entry: entry.clone(),
                    ts: row.ts,
                    status: row.status,
                    notes: row.notes,
                    created_at: row.created_at,
                });
            }
        }
        Ok(out)
    }

    pub async fn list_diary(&self, query: DiaryQuery) -> DbResult<Vec<ConsumptionLogView>> {
        let cap = i64::try_from(query.limit.clamp(1, 2_000)).unwrap_or(200);
        let skip = i64::try_from(query.offset).unwrap_or(0).max(0);
        validate_diary_year(query.year)?;

        // Drive from `entries CROSS JOIN consumption_log` for sparse non-song views (so 200k
        // song plays are never scanned to find books/albums/films), and from
        // `consumption_log CROSS JOIN entries` for `All` / `Only(Song)` (walking `ts_iso`
        // backwards in O(limit) with zero temp B-tree).
        let drive_from_entries = query.kind_filter.drives_from_entries();
        let year = query.year;
        let status = query.status;
        let kind_filter = query.kind_filter;

        let mut qb = if drive_from_entries {
            QueryBuilder::<Sqlite>::new(
                "SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
                 FROM entries e
                 CROSS JOIN consumption_log cl ON cl.entry_id = e.id
                 WHERE e.merged_into_id IS NULL",
            )
        } else {
            QueryBuilder::<Sqlite>::new(
                "SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
                 FROM consumption_log cl
                 CROSS JOIN entries e ON e.id = cl.entry_id
                 WHERE e.merged_into_id IS NULL",
            )
        };
        append_diary_kind_filter_sql(&mut qb, kind_filter);
        if let Some(y) = year {
            qb.push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) >= ")
                .push_bind(format!("{y:04}-01-01T00:00:00.000Z"))
                .push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) < ")
                .push_bind(format!("{:04}-01-01T00:00:00.000Z", y + 1));
        }
        if let Some(st) = status {
            append_diary_status_filter_sql(&mut qb, st, drive_from_entries);
        }
        qb.push(" ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, cl.id DESC LIMIT ")
            .push_bind(cap)
            .push(" OFFSET ")
            .push_bind(skip);

        let mut tx = crate::db::begin_read(self.pool).await?;
        let log_rows: Vec<ConsumptionLogRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        Self::hydrate_diary_log_views(tx, log_rows).await
    }

    /// Lists non-merged, diary-visible entries whose latest `consumption_log` status is `started`
    /// (with no subsequent or same-timestamp `consumed`/`abandoned` log), ordered by start time
    /// descending.
    pub async fn list_active_started_entries(
        &self,
        limit: Option<usize>,
    ) -> DbResult<Vec<ActiveStartedEntry>> {
        let cap = i64::try_from(limit.unwrap_or(100).clamp(1, 200)).unwrap_or(100);
        let mut tx = crate::db::begin_read(self.pool).await?;
        let log_rows: Vec<ConsumptionLogRow> = sqlx::query_as(
            "WITH started_candidates AS (
                 SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at,
                        ROW_NUMBER() OVER (
                            PARTITION BY cl.entry_id
                            ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC,
                                     strftime('%Y-%m-%dT%H:%M:%fZ', cl.created_at) DESC,
                                     cl.id DESC
                        ) AS rn
                 FROM consumption_log cl
                 JOIN entries e ON e.id = cl.entry_id
                 WHERE cl.status != 'consumed'
                   AND cl.status = 'started'
                   AND e.merged_into_id IS NULL
                   AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')
             )
             SELECT sc.id, sc.entry_id, sc.ts, sc.status, sc.notes, sc.created_at
             FROM started_candidates sc
             WHERE sc.rn = 1
               AND NOT EXISTS (
                   SELECT 1
                   FROM consumption_log cl_later
                   WHERE cl_later.entry_id = sc.entry_id
                     AND cl_later.status IN ('consumed', 'abandoned')
                     AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_later.ts) >= strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)
               )
               AND NOT EXISTS (
                   SELECT 1
                   FROM entry_state es
                   WHERE es.entry_id = sc.entry_id
                     AND (
                         es.inbox_state = 'dismissed'
                         OR (
                             COALESCE(es.inbox_state, 'none') = 'none'
                             AND es.read_at IS NOT NULL
                             AND NOT EXISTS (
                                 SELECT 1
                                 FROM collection_entries ce_w
                                 LEFT JOIN collection_specs cs_w ON cs_w.collection_id = ce_w.collection_id
                                 WHERE ce_w.entry_id = sc.entry_id
                                   AND (ce_w.collection_id = ? OR cs_w.collection_role = 'want')
                             )
                         )
                     )
                     AND COALESCE(
                         strftime('%Y-%m-%dT%H:%M:%fZ', es.interaction_updated_at),
                         strftime('%Y-%m-%dT%H:%M:%fZ', es.read_at),
                         strftime('%Y-%m-%dT%H:%M:%fZ', es.updated_at)
                     ) >= strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)
               )
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts) DESC, sc.id DESC
             LIMIT ?",
        )
        .bind(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
        .bind(cap)
        .fetch_all(tx.conn())
        .await?;

        let unique_entry_ids: Vec<String> = log_rows
            .iter()
            .map(|r| r.entry_id.clone())
            .collect::<HashSet<_>>()
            .into_iter()
            .collect();
        let entry_map = Self::load_entries_by_ids_in_tx(tx.conn(), &unique_entry_ids).await?;
        tx.commit().await?;

        let mut out = Vec::with_capacity(log_rows.len());
        for row in log_rows {
            if let Some(entry) = entry_map.get(&row.entry_id) {
                out.push(ActiveStartedEntry {
                    log_id: row.id,
                    entry: entry.clone(),
                    ts: row.ts,
                    notes: row.notes,
                });
            }
        }
        Ok(out)
    }

    /// Returns the subset of `entry_ids` currently queued in the canonical Queue
    /// (`WANT_TO_READ_COLLECTION_ID`).
    pub async fn want_entry_ids_in(&self, entry_ids: &[String]) -> DbResult<HashSet<String>> {
        if entry_ids.is_empty() {
            return Ok(HashSet::new());
        }
        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String,)> =
            crate::db::query_util::fetch_chunked_with_builder(&mut conn, entry_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT ce.entry_id
                     FROM collection_entries ce
                     WHERE ce.collection_id = ",
                );
                qb.push_bind(WANT_TO_READ_COLLECTION_ID).push(" AND ce.entry_id IN (");
                crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        Ok(rows.into_iter().map(|(id,)| id).collect())
    }

    /// Searches diary logs matching `query` via `entries_fts` (`title`/`creators`/`summary`),
    /// `consumption_log.notes`, or subscribed feed titles (including multi-term cross-field
    /// queries combining feed title with entry metadata/notes), returning newest entries first up
    /// to `limit`.
    pub async fn search_diary_logs(
        &self,
        query: &str,
        limit: usize,
    ) -> DbResult<Vec<ConsumptionLogView>> {
        let trimmed = query.trim();
        let terms = crate::db::ItemFilter::tokenize_search_terms(trimmed);
        let Some(fts_query) =
            crate::db::search_sql::build_scoped_fts_query(&terms, "title creators summary")
        else {
            return Ok(Vec::new());
        };
        let cap = i64::try_from(limit.clamp(1, 200)).unwrap_or(20);
        let notes_filter = crate::db::search_sql::clean_notes_search_pattern(trimmed);

        let mut tx = crate::db::begin_read(self.pool).await?;
        let matched_feeds =
            crate::db::FeedRepo::find_matching_feed_ids_in_conn(tx.conn(), &terms).await?;

        // Split FTS, notes, and precomputed matched-feed branches with UNION so FTS drives its
        // branch, partial index `idx_consumption_log_notes_id` drives notes, and precomputed feed
        // IDs drive feed-title / cross-field matches without ever scanning 200k NULL-note songs.
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT id, entry_id, ts, status, notes, created_at
             FROM (
                 SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
                 FROM entries_fts f
                 JOIN entries e ON e.rowid = f.rowid
                 CROSS JOIN consumption_log cl ON cl.entry_id = e.id
                 WHERE entries_fts MATCH ",
        );
        qb.push_bind(fts_query).push(
            " AND e.merged_into_id IS NULL
                   AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')",
        );
        if let Some((ref clean_notes, ref notes_pattern)) = notes_filter {
            qb.push(
                " UNION
                  SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
                  FROM consumption_log cl
                  JOIN entries e ON e.id = cl.entry_id
                  WHERE cl.notes IS NOT NULL
                    AND ",
            );
            crate::db::search_sql::append_text_matches_substring(
                &mut qb,
                "cl.notes",
                clean_notes,
                notes_pattern,
            );
            qb.push(
                " AND e.merged_into_id IS NULL
                  AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')",
            );
        }
        append_diary_search_feed_branches(&mut qb, &terms, &matched_feeds);
        qb.push(
            " )
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC, id DESC
             LIMIT ",
        )
        .push_bind(cap);

        let log_rows: Vec<ConsumptionLogRow> = qb.build_query_as().fetch_all(tx.conn()).await?;
        Self::hydrate_diary_log_views(tx, log_rows).await
    }

    /// Returns exact `(year, count)` totals for the specified status and kind filter.
    pub async fn list_diary_year_counts(&self, query: DiaryQuery) -> DbResult<Vec<(i32, i64)>> {
        let drive_from_entries = query.kind_filter.drives_from_entries();
        let status = query.status;
        let kind_filter = query.kind_filter;
        let mut qb = if drive_from_entries {
            QueryBuilder::<Sqlite>::new(
                "SELECT CAST(strftime('%Y', cl.ts) AS INTEGER) AS yr, COUNT(*) AS cnt
                 FROM entries e
                 CROSS JOIN consumption_log cl ON cl.entry_id = e.id
                 WHERE e.merged_into_id IS NULL
                   AND strftime('%Y', cl.ts) IS NOT NULL",
            )
        } else {
            QueryBuilder::<Sqlite>::new(
                "SELECT CAST(strftime('%Y', cl.ts) AS INTEGER) AS yr, COUNT(*) AS cnt
                 FROM consumption_log cl
                 CROSS JOIN entries e ON e.id = cl.entry_id
                 WHERE e.merged_into_id IS NULL
                   AND strftime('%Y', cl.ts) IS NOT NULL",
            )
        };
        append_diary_kind_filter_sql(&mut qb, kind_filter);
        if let Some(st) = status {
            append_diary_status_filter_sql(&mut qb, st, drive_from_entries);
        }
        qb.push(" GROUP BY yr ORDER BY yr DESC");
        let rows: Vec<(i32, i64)> = qb.build_query_as().fetch_all(self.pool).await?;
        Ok(rows)
    }

    /// Fast count of diary rows per non-song kind plus whether any `song` logs exist, without
    /// scanning hundreds of thousands of `song` rows on default `/diary` loads.
    pub async fn list_diary_kind_summary(
        &self,
        query: DiaryQuery,
    ) -> DbResult<(Vec<(EntryKind, usize)>, bool)> {
        let year = query.year;
        let status = query.status;
        validate_diary_year(year)?;
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.kind, COUNT(*) AS cnt
             FROM entries e
             CROSS JOIN consumption_log cl ON cl.entry_id = e.id
             WHERE e.merged_into_id IS NULL",
        );
        append_diary_kind_filter_sql(&mut qb, super::models::DiaryKindFilter::DefaultNonSong);
        if let Some(y) = year {
            qb.push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) >= ")
                .push_bind(format!("{y:04}-01-01T00:00:00.000Z"))
                .push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) < ")
                .push_bind(format!("{:04}-01-01T00:00:00.000Z", y + 1));
        }
        if let Some(st) = status {
            append_diary_status_filter_sql(&mut qb, st, true);
        }
        qb.push(" GROUP BY e.kind ORDER BY cnt DESC, e.kind ASC");
        let rows: Vec<(EntryKind, i64)> = qb.build_query_as().fetch_all(self.pool).await?;
        let non_song_counts: Vec<(EntryKind, usize)> = rows
            .into_iter()
            .filter_map(|(k, c)| usize::try_from(c).ok().filter(|&n| n > 0).map(|n| (k, n)))
            .collect();

        // Check in O(1) via `EXISTS` whether at least one matching `song` log exists.
        // Without year/status filters, drive from `entries` so 0-song catalogs never scan logs.
        let mut sqb = if year.is_none() && status.is_none() {
            QueryBuilder::<Sqlite>::new(
                "SELECT EXISTS(
                    SELECT 1
                    FROM entries e
                    CROSS JOIN consumption_log cl ON cl.entry_id = e.id
                    WHERE e.merged_into_id IS NULL AND e.kind = 'song'",
            )
        } else {
            QueryBuilder::<Sqlite>::new(
                "SELECT EXISTS(
                    SELECT 1
                    FROM consumption_log cl
                    CROSS JOIN entries e ON e.id = cl.entry_id
                    WHERE e.merged_into_id IS NULL AND e.kind = 'song'",
            )
        };
        if let Some(y) = year {
            sqb.push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) >= ")
                .push_bind(format!("{y:04}-01-01T00:00:00.000Z"))
                .push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) < ")
                .push_bind(format!("{:04}-01-01T00:00:00.000Z", y + 1));
        }
        if let Some(st) = status {
            append_diary_status_filter_sql(&mut sqb, st, false);
        }
        sqb.push(")");
        let has_songs: i64 = sqb.build_query_scalar().fetch_one(self.pool).await?;
        Ok((non_song_counts, has_songs != 0))
    }

    /// Updates an existing diary log's status, notes, and/or timestamp in a single transaction,
    /// recording an update activity event so `PeerSync` propagates the edit via LWW HLC.
    pub async fn update_consumption_log(
        &self,
        log_id: &str,
        status: Option<ConsumptionStatus>,
        notes: crate::util::Patch<&str>,
        ts: Option<UtcDateTime>,
    ) -> DbResult<ConsumptionLogView> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<ConsumptionLogRow> = sqlx::query_as(
            "SELECT id, entry_id, ts, status, notes, created_at
             FROM consumption_log WHERE id = ?",
        )
        .bind(log_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some(row) = existing else {
            return Err(DbError::NotFound(format!("Consumption log '{log_id}'")));
        };
        let next_status = status.unwrap_or(row.status);
        let next_notes = match notes {
            crate::util::Patch::Set(raw) => {
                let trimmed = raw.trim();
                (!trimmed.is_empty()).then(|| trimmed.to_owned())
            }
            crate::util::Patch::Clear => None,
            crate::util::Patch::Unchanged => row.notes,
        };
        let next_ts = ts.unwrap_or(row.ts);
        let log_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE consumption_log
             SET status = ?, notes = ?, ts = ?, hlc = ?
             WHERE id = ?",
        )
        .bind(next_status)
        .bind(next_notes.as_deref())
        .bind(next_ts)
        .bind(&log_hlc)
        .bind(&row.id)
        .execute(tx.conn())
        .await?;
        if next_status == ConsumptionStatus::Consumed && row.status != ConsumptionStatus::Consumed {
            Self::detach_want_and_audio_queues_for_consumed_in_tx(
                &mut tx,
                &row.entry_id,
                now,
                None,
            )
            .await?;
            Self::engage_consumed_parents_in_tx(&mut tx, &row.entry_id, next_ts, now).await?;
        } else if row.status == ConsumptionStatus::Consumed
            && next_status != ConsumptionStatus::Consumed
        {
            let _ = Self::record_auto_unfinish_tombstone_if_no_consumed_in_tx(
                &mut tx,
                &row.entry_id,
                &[row.id.as_str()],
                now,
            )
            .await?;
        }
        tx.commit().await?;
        self.load_consumption_log_view(&row.id, &row.entry_id).await
    }

    async fn record_auto_unfinish_tombstone_if_no_consumed_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        already_tombstoned_ids: &[&str],
        now: UtcDateTime,
    ) -> DbResult<bool> {
        let remaining: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
        )
        .bind(entry_id)
        .fetch_one(tx.conn())
        .await?;
        if remaining == 0 {
            Self::record_auto_unfinish_tombstone_if_safe_in_tx(
                tx,
                entry_id,
                already_tombstoned_ids,
                now,
            )
            .await?;
        }
        Ok(remaining > 0)
    }

    async fn record_auto_unfinish_tombstone_if_safe_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        already_tombstoned_ids: &[&str],
        now: UtcDateTime,
    ) -> DbResult<()> {
        let auto_id = deterministic_auto_consumption_log_id(entry_id);
        if already_tombstoned_ids.iter().any(|id| *id == auto_id) {
            return Ok(());
        }
        let live_auto_exists: Option<i64> =
            sqlx::query_scalar("SELECT 1 FROM consumption_log WHERE id = ? LIMIT 1")
                .bind(&auto_id)
                .fetch_optional(tx.conn())
                .await?;
        if live_auto_exists.is_none() {
            SyncRepo::record_tombstone(tx, ActivityEntityType::ConsumptionLog, &auto_id, now)
                .await?;
        }
        Ok(())
    }

    /// Deletes a single diary log by ID, recording a sync tombstone.
    pub async fn delete_consumption_log(&self, log_id: &str) -> DbResult<bool> {
        let now = crate::util::clock::now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let existing: Option<(String, ConsumptionStatus)> =
            sqlx::query_as("SELECT entry_id, status FROM consumption_log WHERE id = ?")
                .bind(log_id)
                .fetch_optional(tx.conn())
                .await?;
        let Some((entry_id, status)) = existing else {
            return Ok(false);
        };
        let res = sqlx::query("DELETE FROM consumption_log WHERE id = ?")
            .bind(log_id)
            .execute(tx.conn())
            .await?;
        if res.rows_affected() == 0 {
            return Ok(false);
        }
        SyncRepo::record_tombstone(&mut tx, ActivityEntityType::ConsumptionLog, log_id, now)
            .await?;
        if status == ConsumptionStatus::Consumed {
            let _ = Self::record_auto_unfinish_tombstone_if_no_consumed_in_tx(
                &mut tx,
                &entry_id,
                &[log_id],
                now,
            )
            .await?;
        }
        tx.commit().await?;
        Ok(true)
    }

    pub(crate) async fn delete_consumed_logs_for_entry_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        now: UtcDateTime,
    ) -> DbResult<usize> {
        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), entry_id).await? else {
            return Ok(0);
        };
        let log_ids: Vec<String> = sqlx::query_scalar(
            "SELECT id FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
        )
        .bind(&canon_id)
        .fetch_all(tx.conn())
        .await?;
        for log_id in &log_ids {
            sqlx::query("DELETE FROM consumption_log WHERE id = ?")
                .bind(log_id)
                .execute(tx.conn())
                .await?;
            SyncRepo::record_tombstone(tx, ActivityEntityType::ConsumptionLog, log_id, now).await?;
        }
        if !log_ids.is_empty() {
            let deleted_refs: Vec<&str> = log_ids.iter().map(String::as_str).collect();
            Self::record_auto_unfinish_tombstone_if_safe_in_tx(tx, &canon_id, &deleted_refs, now)
                .await?;
        }
        Ok(log_ids.len())
    }

    /// Deletes only the single most recent un-noted `'consumed'` log created within `max_age`
    /// (used to reverse an accidental teaser auto-finish without wiping historical or annotated
    /// Diary entries). Returns `(deleted_recent, has_remaining_consumed_logs)`.
    pub(crate) async fn delete_recent_auto_consumed_log_for_entry_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        now: UtcDateTime,
        max_age: SignedDuration,
    ) -> DbResult<(bool, bool)> {
        let Some(canon_id) = Self::follow_merged_id_in_tx(tx.conn(), entry_id).await? else {
            return Ok((false, false));
        };
        let cutoff = now - max_age;
        let recent_id: Option<String> = sqlx::query_scalar(
            "SELECT id FROM consumption_log
             WHERE entry_id = ?
               AND status = 'consumed'
               AND (notes IS NULL OR TRIM(notes) = '')
               AND strftime('%Y-%m-%dT%H:%M:%fZ', created_at) >= strftime('%Y-%m-%dT%H:%M:%fZ', ?)
             ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', created_at) DESC,
                      strftime('%Y-%m-%dT%H:%M:%fZ', ts) DESC
             LIMIT 1",
        )
        .bind(&canon_id)
        .bind(cutoff)
        .fetch_optional(tx.conn())
        .await?;

        let Some(log_id) = recent_id else {
            let remaining: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM consumption_log WHERE entry_id = ? AND status = 'consumed'",
            )
            .bind(&canon_id)
            .fetch_one(tx.conn())
            .await?;
            return Ok((false, remaining > 0));
        };

        sqlx::query("DELETE FROM consumption_log WHERE id = ?")
            .bind(&log_id)
            .execute(tx.conn())
            .await?;
        SyncRepo::record_tombstone(tx, ActivityEntityType::ConsumptionLog, &log_id, now).await?;

        let has_remaining = Self::record_auto_unfinish_tombstone_if_no_consumed_in_tx(
            tx,
            &canon_id,
            &[log_id.as_str()],
            now,
        )
        .await?;
        Ok((true, has_remaining))
    }

    /// Computes exact per-month diary counts (`(month_1_to_12, count)`) for `year` in SQL so
    /// monthly cadence charts remain exact even across multi-page (>200 entry) diary years.
    pub async fn diary_month_counts_for_year(
        &self,
        year: i32,
        query: DiaryQuery,
    ) -> DbResult<Vec<(u32, usize)>> {
        validate_diary_year(Some(year))?;
        let status = query.status;
        let kind_filter = query.kind_filter;
        let drive_from_entries = kind_filter.drives_from_entries();
        let mut qb = if drive_from_entries {
            QueryBuilder::<Sqlite>::new(
                "SELECT CAST(strftime('%m', cl.ts) AS INTEGER) AS mo, COUNT(*) AS cnt
                 FROM entries e
                 CROSS JOIN consumption_log cl ON cl.entry_id = e.id
                 WHERE e.merged_into_id IS NULL",
            )
        } else {
            QueryBuilder::<Sqlite>::new(
                "SELECT CAST(strftime('%m', cl.ts) AS INTEGER) AS mo, COUNT(*) AS cnt
                 FROM consumption_log cl
                 CROSS JOIN entries e ON e.id = cl.entry_id
                 WHERE e.merged_into_id IS NULL",
            )
        };
        qb.push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) >= ")
            .push_bind(format!("{year:04}-01-01T00:00:00.000Z"))
            .push(" AND strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) < ")
            .push_bind(format!("{:04}-01-01T00:00:00.000Z", year + 1));
        append_diary_kind_filter_sql(&mut qb, kind_filter);
        if let Some(st) = status {
            append_diary_status_filter_sql(&mut qb, st, drive_from_entries);
        }
        qb.push(" AND strftime('%m', cl.ts) IS NOT NULL GROUP BY mo ORDER BY mo ASC");
        let rows: Vec<(i64, i64)> = qb.build_query_as().fetch_all(self.pool).await?;
        Ok(rows
            .into_iter()
            .filter_map(|(mo, cnt)| {
                let m = u32::try_from(mo).ok()?;
                (1..=12).contains(&m).then(|| (m, usize::try_from(cnt).unwrap_or(0)))
            })
            .collect())
    }
}

fn append_diary_search_feed_branches(
    qb: &mut QueryBuilder<Sqlite>,
    terms: &[crate::db::SearchTerm],
    matched_feeds: &crate::db::search_sql::MatchedCollectionIds,
) {
    if let Some(all_json) = matched_feeds.all_terms_json() {
        qb.push(
            " UNION
              SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
              FROM (SELECT DISTINCT ce_mf.entry_id
                    FROM collection_entries ce_mf
                    WHERE ce_mf.collection_id IN (SELECT value FROM json_each(",
        )
        .push_bind(all_json)
        .push(
            "))) mf_e
              JOIN entries e ON e.id = mf_e.entry_id
              CROSS JOIN consumption_log cl ON cl.entry_id = e.id
              WHERE e.merged_into_id IS NULL
                AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')",
        );
    }
    if terms.len() > 1
        && let Some(any_json) = matched_feeds.any_term_json()
    {
        qb.push(
            " UNION
              SELECT cl.id, cl.entry_id, cl.ts, cl.status, cl.notes, cl.created_at
              FROM (SELECT DISTINCT ce_af.entry_id
                    FROM collection_entries ce_af
                    WHERE ce_af.collection_id IN (SELECT value FROM json_each(",
        )
        .push_bind(any_json)
        .push(
            "))) af_e
              JOIN entries e ON e.id = af_e.entry_id
              CROSS JOIN consumption_log cl ON cl.entry_id = e.id
              WHERE e.merged_into_id IS NULL
                AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')",
        );
        for (idx, term) in terms.iter().enumerate() {
            let term_fts = format!("{{title creators summary}}: {}", term.fts_clause);
            qb.push(" AND (e.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ")
                .push_bind(term_fts)
                .push(") OR (cl.notes IS NOT NULL AND ");
            crate::db::search_sql::append_text_matches_substring(
                qb,
                "cl.notes",
                &term.raw_token,
                &term.like_pattern,
            );
            qb.push(")");
            if let Some(pt_json) = matched_feeds.per_term_json(idx) {
                qb.push(" OR ");
                crate::db::search_sql::append_entry_in_json_collection_ids(qb, "e.id", &pt_json);
            }
            qb.push(")");
        }
    }
}

fn append_diary_status_filter_sql(
    qb: &mut QueryBuilder<Sqlite>,
    status: ConsumptionStatus,
    drive_from_entries: bool,
) {
    if !drive_from_entries && status != ConsumptionStatus::Consumed {
        // Explicit `!= 'consumed'` enables SQLite's partial-index matcher for
        // `idx_consumption_log_status_ts_iso WHERE status != 'consumed'`.
        qb.push(" AND cl.status != 'consumed' AND cl.status = ").push_bind(status);
    } else {
        qb.push(" AND cl.status = ").push_bind(status);
    }
}

fn validate_diary_year(year: Option<i32>) -> DbResult<()> {
    if let Some(y) = year
        && !(1..=9998).contains(&y)
    {
        return Err(DbError::InvalidInput("Year filter must be between 1 and 9998".to_owned()));
    }
    Ok(())
}

fn append_diary_kind_filter_sql(
    qb: &mut QueryBuilder<Sqlite>,
    kind_filter: super::models::DiaryKindFilter,
) {
    use super::models::DiaryKindFilter;

    match kind_filter {
        DiaryKindFilter::DefaultNonSong => {
            // Positive `IN (...)` list enables SQLite to seek `idx_entries_kind_lower_title_id`
            // directly when driving from `entries CROSS JOIN consumption_log`.
            qb.push(
                " AND e.kind IN ('article', 'paper', 'video', 'podcast_episode', \
                 'movie', 'book', 'game', 'album', 'tv', 'collection')",
            );
        }
        DiaryKindFilter::All => {
            qb.push(" AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')");
        }
        DiaryKindFilter::Only(kind) => {
            qb.push(" AND e.kind = ").push_bind(kind);
        }
    }
}
