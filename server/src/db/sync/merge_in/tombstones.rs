use chrono::{DateTime, Utc};
use roche_core::{
    boards::BoardType,
    crdt::tombstone_beats_record,
    hlc::{clamp_incoming_timestamp, compare_hlc, max_hlc, resolve_or_synthesize_hlc},
    identity::{
        board_natural_key, canonicalize_sync_url, collection_entry_natural_key,
        deterministic_feed_id, deterministic_item_id, feed_natural_key,
        is_protected_system_collection_id, item_natural_key, tag_natural_key,
    },
};
use sqlx::SqliteConnection;

use super::super::{SyncRepo, SyncTombstone};
use super::MergeContext;
use crate::db::{ActivityEntityType, DbResult as Result, FeedRepo, ItemRepo, WriteTx};

#[derive(sqlx::FromRow)]
struct FeedTombstoneTarget {
    collection_id: String,
    fs_hlc: String,
    entry_hlc: String,
}

#[derive(sqlx::FromRow)]
struct ItemTombstoneCandidate {
    id: String,
    entry_hlc: String,
    state_hlc: String,
}

#[derive(Clone, Copy)]
enum SimpleTombstoneTable {
    CollectionGenerator,
    ConsumptionLog,
    Comparison,
}

impl SimpleTombstoneTable {
    const fn select_hlc_sql(self) -> &'static str {
        match self {
            Self::CollectionGenerator => {
                "SELECT hlc FROM collection_generators WHERE collection_id = ?"
            }
            Self::ConsumptionLog => "SELECT hlc FROM consumption_log WHERE id = ?",
            Self::Comparison => "SELECT hlc FROM comparisons WHERE id = ?",
        }
    }

    const fn delete_sql(self) -> &'static str {
        match self {
            Self::CollectionGenerator => {
                "DELETE FROM collection_generators WHERE collection_id = ?"
            }
            Self::ConsumptionLog => "DELETE FROM consumption_log WHERE id = ?",
            Self::Comparison => "DELETE FROM comparisons WHERE id = ?",
        }
    }

    const fn entity_type(self) -> ActivityEntityType {
        match self {
            Self::CollectionGenerator => ActivityEntityType::CollectionGenerator,
            Self::ConsumptionLog => ActivityEntityType::ConsumptionLog,
            Self::Comparison => ActivityEntityType::Comparison,
        }
    }
}

fn normalize_tombstone<'a>(
    tomb: &'a SyncTombstone,
    now: DateTime<Utc>,
    peer_id: &str,
) -> Option<(&'a str, DateTime<Utc>, String)> {
    let key = tomb.natural_key.trim();
    if key.is_empty() {
        return None;
    }
    let safe_deleted_at = clamp_incoming_timestamp(tomb.deleted_at, now);
    let tomb_hlc = resolve_or_synthesize_hlc(&tomb.hlc, Some(safe_deleted_at), now, peer_id);
    Some((key, safe_deleted_at, tomb_hlc))
}

impl SyncRepo<'_> {
    /// Applies entry-level tombstones (`feed`, `board`, `item`, `tag`, `entry`) prior to
    /// `merge_incoming_entries_in_tx` so tombstones suppress resurrected entries in the same batch.
    pub(super) async fn apply_incoming_entry_tombstones(
        tx: &mut WriteTx<'_>,
        tombstones: &[SyncTombstone],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        for tomb in tombstones {
            let Some((key, safe_deleted_at, tomb_hlc)) =
                normalize_tombstone(tomb, ctx.now, ctx.peer_id)
            else {
                continue;
            };

            match tomb.entity_type {
                ActivityEntityType::Feed => {
                    Self::apply_feed_tombstone_in_tx(tx, key, safe_deleted_at, &tomb_hlc, ctx.now)
                        .await?;
                }
                ActivityEntityType::Board => {
                    Self::apply_board_tombstone_in_tx(tx.conn(), key, safe_deleted_at, &tomb_hlc)
                        .await?;
                }
                ActivityEntityType::Item => {
                    Self::apply_item_tombstone_in_tx(tx, key, safe_deleted_at, &tomb_hlc, ctx.now)
                        .await?;
                }
                ActivityEntityType::Tag => {
                    Self::apply_tag_tombstone_in_tx(
                        tx.conn(),
                        key,
                        safe_deleted_at,
                        &tomb_hlc,
                        ctx,
                    )
                    .await?;
                }
                ActivityEntityType::Entry => {
                    Self::apply_entry_tombstone_in_tx(
                        tx.conn(),
                        key,
                        safe_deleted_at,
                        &tomb_hlc,
                        ctx,
                    )
                    .await?;
                }
                ActivityEntityType::CollectionEntry
                | ActivityEntityType::CollectionGenerator
                | ActivityEntityType::ConsumptionLog
                | ActivityEntityType::Media
                | ActivityEntityType::Collection
                | ActivityEntityType::Comparison => {}
            }
        }
        Ok(())
    }

    /// Applies graph-level tombstones (`collection_entry`, `collection_generator`,
    /// `consumption_log`, `comparison`) *after* `merge_incoming_entries_in_tx` populates
    /// `ctx.id_resolver` and *before* incoming memberships, consumption logs, and generators merge,
    /// then completes any deferred `entry` deletions whose catalog references were removed in this
    /// phase.
    pub(super) async fn apply_incoming_graph_tombstones(
        conn: &mut SqliteConnection,
        tombstones: &[SyncTombstone],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        for tomb in tombstones {
            let Some((key, safe_deleted_at, tomb_hlc)) =
                normalize_tombstone(tomb, ctx.now, ctx.peer_id)
            else {
                continue;
            };

            match tomb.entity_type {
                ActivityEntityType::CollectionEntry => {
                    Self::apply_collection_entry_tombstone_in_tx(
                        conn,
                        key,
                        safe_deleted_at,
                        &tomb_hlc,
                        ctx,
                    )
                    .await?;
                }
                ActivityEntityType::CollectionGenerator => {
                    let col_id = ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, key).await?;
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::CollectionGenerator,
                        &col_id,
                        safe_deleted_at,
                        &tomb_hlc,
                    )
                    .await?;
                }
                ActivityEntityType::ConsumptionLog => {
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::ConsumptionLog,
                        key,
                        safe_deleted_at,
                        &tomb_hlc,
                    )
                    .await?;
                }
                ActivityEntityType::Comparison => {
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::Comparison,
                        key,
                        safe_deleted_at,
                        &tomb_hlc,
                    )
                    .await?;
                }
                ActivityEntityType::Feed
                | ActivityEntityType::Board
                | ActivityEntityType::Item
                | ActivityEntityType::Tag
                | ActivityEntityType::Entry
                | ActivityEntityType::Media
                | ActivityEntityType::Collection => {}
            }
        }
        Self::finalize_deferred_entry_deletes_in_tx(conn, ctx).await?;
        Ok(())
    }

    async fn finalize_deferred_entry_deletes_in_tx(
        conn: &mut SqliteConnection,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let deferred = std::mem::take(&mut ctx.deferred_entry_deletes);
        for (raw_key, deleted_at, tomb_hlc) in deferred {
            let key = raw_key.trim();
            if key.is_empty()
                || is_protected_system_collection_id(key)
                || Self::is_protected_collection_spec_in_tx(&mut *conn, key).await?
            {
                continue;
            }
            let existing: Option<(String, Option<String>)> =
                sqlx::query_as("SELECT hlc, merged_into_id FROM entries WHERE id = ?")
                    .bind(key)
                    .fetch_optional(&mut *conn)
                    .await?;
            if existing.as_ref().is_some_and(|(h, merged_into_id)| {
                merged_into_id.as_deref().is_some_and(|m| !m.trim().is_empty())
                    || !tombstone_beats_record(&tomb_hlc, h)
            }) {
                continue;
            }
            if !ItemRepo::entry_has_catalog_history_in_tx(&mut *conn, key).await? {
                sqlx::query("DELETE FROM entries WHERE id = ?")
                    .bind(key)
                    .execute(&mut *conn)
                    .await?;
                if ctx.tag_index.is_loaded() {
                    ctx.tag_index.remove(key);
                }
                Self::record_tombstone_with_hlc(
                    &mut *conn,
                    ActivityEntityType::Entry,
                    key,
                    deleted_at,
                    &tomb_hlc,
                )
                .await?;
            }
        }
        Ok(())
    }

    async fn apply_feed_tombstone_in_tx(
        tx: &mut WriteTx<'_>,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let trimmed_key = key.trim();
        let canon_key = feed_natural_key(trimmed_key);
        let existing: Option<FeedTombstoneTarget> = sqlx::query_as(
            "SELECT fs.collection_id, fs.hlc AS fs_hlc, e.hlc AS entry_hlc
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id = ? OR fs.feed_url = ?
             ORDER BY CASE WHEN fs.collection_id = ? THEN 0 ELSE 1 END
             LIMIT 1",
        )
        .bind(trimmed_key)
        .bind(&canon_key)
        .bind(trimmed_key)
        .fetch_optional(tx.conn())
        .await?;

        if let Some(target) = existing {
            let live_hlc = max_hlc(&target.fs_hlc, &target.entry_hlc);
            if !tombstone_beats_record(tomb_hlc, live_hlc) {
                return Ok(());
            }
            FeedRepo::delete_feed_preserving_history_at_hlc_in_tx(
                tx,
                &target.collection_id,
                now,
                Some((tomb_hlc, deleted_at)),
            )
            .await?;
        }
        Self::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Feed,
            &canon_key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        Ok(())
    }

    async fn apply_board_tombstone_in_tx(
        conn: &mut SqliteConnection,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
    ) -> Result<()> {
        let trimmed = key.trim();
        let lower_key = trimmed.to_ascii_lowercase();
        let existing: Option<(String, BoardType, String, String)> = sqlx::query_as(
            "SELECT id, adapter_type, source_key, hlc
             FROM boards
             WHERE id = ? OR (LOWER(adapter_type) || char(0) || LOWER(source_key)) = ?
             ORDER BY CASE WHEN id = ? THEN 0 ELSE 1 END
             LIMIT 1",
        )
        .bind(trimmed)
        .bind(&lower_key)
        .bind(trimmed)
        .fetch_optional(&mut *conn)
        .await?;

        let record_key = if let Some((board_id, adapter_type, source_key, live_hlc)) = existing {
            if !tombstone_beats_record(tomb_hlc, &live_hlc) {
                return Ok(());
            }
            sqlx::query("DELETE FROM boards WHERE id = ?")
                .bind(&board_id)
                .execute(&mut *conn)
                .await?;
            board_natural_key(adapter_type.as_str(), &source_key)
        } else if let Some((adapter_part, source_part)) = trimmed.split_once('\0') {
            board_natural_key(adapter_part, source_part)
        } else {
            trimmed.to_owned()
        };

        Self::record_tombstone_with_hlc(
            &mut *conn,
            ActivityEntityType::Board,
            &record_key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        Ok(())
    }

    async fn find_item_tombstone_candidates_in_tx(
        conn: &mut SqliteConnection,
        det_id: &str,
        canon_feed_opt: Option<&str>,
        canon_item: &str,
    ) -> Result<Vec<ItemTombstoneCandidate>> {
        if let Some(cf) = canon_feed_opt {
            let parent_feed_id = deterministic_feed_id(cf);
            Ok(sqlx::query_as(
                "SELECT e.id, e.hlc AS entry_hlc, es.hlc AS state_hlc
                 FROM entries e
                 JOIN entry_state es ON es.entry_id = e.id
                 WHERE e.merged_into_id IS NULL
                   AND es.inbox_state IN ('unread', 'dismissed')
                   AND (
                       e.id = ?
                       OR (
                           (
                               e.url = ?
                               OR EXISTS (
                                   SELECT 1 FROM entry_identifiers ei
                                   WHERE ei.entry_id = e.id
                                     AND ei.scheme = 'url'
                                     AND ei.value = ?
                               )
                           )
                           AND EXISTS (
                               SELECT 1 FROM collection_entries ce
                               JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                               WHERE ce.entry_id = e.id
                                 AND (fs.feed_url = ? OR fs.collection_id = ?)
                           )
                       )
                   )",
            )
            .bind(det_id)
            .bind(canon_item)
            .bind(canon_item)
            .bind(cf)
            .bind(&parent_feed_id)
            .fetch_all(&mut *conn)
            .await?)
        } else {
            Ok(sqlx::query_as(
                "SELECT e.id, e.hlc AS entry_hlc, es.hlc AS state_hlc
                 FROM entries e
                 JOIN entry_state es ON es.entry_id = e.id
                 WHERE e.merged_into_id IS NULL
                   AND es.inbox_state IN ('unread', 'dismissed', 'none')
                   AND (
                       e.id = ?
                       OR (
                           (
                               e.url = ?
                               OR EXISTS (
                                   SELECT 1 FROM entry_identifiers ei
                                   WHERE ei.entry_id = e.id
                                     AND ei.scheme = 'url'
                                     AND ei.value = ?
                               )
                           )
                           AND NOT EXISTS (
                               SELECT 1 FROM collection_entries ce
                               JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                               WHERE ce.entry_id = e.id
                           )
                       )
                   )",
            )
            .bind(det_id)
            .bind(canon_item)
            .bind(canon_item)
            .fetch_all(&mut *conn)
            .await?)
        }
    }

    async fn apply_item_tombstone_in_tx(
        tx: &mut WriteTx<'_>,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let (canon_key, det_id, canon_feed_opt, canon_item) =
            if let Some(item_url) = key.strip_prefix("manual\0") {
                let ci = canonicalize_sync_url(item_url);
                let ck = item_natural_key(None, &ci);
                let did = deterministic_item_id(None, &ci);
                (ck, did, None, ci)
            } else if let Some((feed_url, item_url)) = key.split_once('\0') {
                let cf = canonicalize_sync_url(feed_url);
                let ci = canonicalize_sync_url(item_url);
                let ck = item_natural_key(Some(&cf), &ci);
                let did = deterministic_item_id(Some(&cf), &ci);
                (ck, did, Some(cf), ci)
            } else {
                Self::record_tombstone_with_hlc(
                    tx.conn(),
                    ActivityEntityType::Item,
                    key,
                    deleted_at,
                    tomb_hlc,
                )
                .await?;
                return Ok(());
            };

        let candidates = Self::find_item_tombstone_candidates_in_tx(
            tx.conn(),
            &det_id,
            canon_feed_opt.as_deref(),
            &canon_item,
        )
        .await?;

        if candidates.iter().any(|cand| {
            !tombstone_beats_record(tomb_hlc, max_hlc(&cand.state_hlc, &cand.entry_hlc))
        }) {
            return Ok(());
        }
        for cand in candidates {
            let _ = ItemRepo::delete_inbox_item_preserving_history_at_hlc_in_tx(
                tx,
                &cand.id,
                true,
                now,
                Some((tomb_hlc, deleted_at)),
            )
            .await?;
        }
        Self::record_tombstone_with_hlc(
            tx.conn(),
            ActivityEntityType::Item,
            &canon_key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        if let Some(ref cf) = canon_feed_opt {
            Self::copy_late_item_tombstone_to_moved_feed_in_tx(
                tx.conn(),
                cf,
                &canon_item,
                deleted_at,
                tomb_hlc,
            )
            .await?;
        }
        Ok(())
    }

    /// If a feed originally created at `old_canon_feed` has since moved to a new URL,
    /// copy an incoming `old_canon_feed\0item_url` tombstone to the current URL prefix so
    /// polling the new URL doesn't resurrect the deleted item.
    async fn copy_late_item_tombstone_to_moved_feed_in_tx(
        conn: &mut SqliteConnection,
        old_canon_feed: &str,
        canon_item: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
    ) -> Result<()> {
        let parent_feed_id = deterministic_feed_id(old_canon_feed);
        let moved_url: Option<String> =
            sqlx::query_scalar("SELECT feed_url FROM feed_sources WHERE collection_id = ? LIMIT 1")
                .bind(&parent_feed_id)
                .fetch_optional(&mut *conn)
                .await?;
        if let Some(ref current_url) = moved_url
            && canonicalize_sync_url(current_url) != old_canon_feed
        {
            let migrated_key = item_natural_key(Some(current_url), canon_item);
            Self::record_tombstone_with_hlc(
                conn,
                ActivityEntityType::Item,
                &migrated_key,
                deleted_at,
                tomb_hlc,
            )
            .await?;
        }
        Ok(())
    }

    pub(super) async fn enforce_item_tombstones_for_feed_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        feed_url: &str,
        now: DateTime<Utc>,
    ) -> Result<()> {
        let canon_feed = canonicalize_sync_url(feed_url);
        if canon_feed.is_empty() {
            return Ok(());
        }
        let prefix = format!("{canon_feed}\0");
        let prefix_end = format!("{canon_feed}\u{0001}");
        let tombs: Vec<(String, DateTime<Utc>, String)> = sqlx::query_as(
            "SELECT natural_key, deleted_at, hlc
             FROM sync_tombstones
             WHERE entity_type = 'item'
               AND natural_key >= ?
               AND natural_key < ?",
        )
        .bind(&prefix)
        .bind(&prefix_end)
        .fetch_all(tx.conn())
        .await?;
        if tombs.is_empty() {
            return Ok(());
        }
        let mut tomb_by_item_url: std::collections::HashMap<
            String,
            (String, DateTime<Utc>, String),
        > = std::collections::HashMap::with_capacity(tombs.len());
        for (nat_key, deleted_at, hlc) in tombs {
            if let Some(item_part) = nat_key.strip_prefix(&prefix) {
                let canon_item = canonicalize_sync_url(item_part);
                tomb_by_item_url
                    .entry(canon_item)
                    .and_modify(|cur| {
                        if compare_hlc(&hlc, &cur.2).is_gt() {
                            *cur = (nat_key.clone(), deleted_at, hlc.clone());
                        }
                    })
                    .or_insert((nat_key, deleted_at, hlc));
            }
        }
        let members: Vec<(String, Option<String>, String, String)> = sqlx::query_as(
            "SELECT e.id, e.url, e.hlc, es.hlc
             FROM collection_entries ce
             JOIN entries e ON e.id = ce.entry_id
             JOIN entry_state es ON es.entry_id = e.id
             WHERE ce.collection_id = ?
               AND e.merged_into_id IS NULL
               AND es.inbox_state IN ('unread', 'dismissed')",
        )
        .bind(feed_id)
        .fetch_all(tx.conn())
        .await?;
        for (entry_id, raw_url, entry_hlc, state_hlc) in members {
            let Some(item_url) = raw_url.as_deref().map(canonicalize_sync_url) else {
                continue;
            };
            let Some((nat_key, tomb_deleted_at, tomb_hlc)) = tomb_by_item_url.get(&item_url) else {
                continue;
            };
            if tombstone_beats_record(tomb_hlc, max_hlc(&state_hlc, &entry_hlc)) {
                let _ = ItemRepo::delete_inbox_item_preserving_history_at_hlc_in_tx(
                    tx,
                    &entry_id,
                    true,
                    now,
                    Some((tomb_hlc, *tomb_deleted_at)),
                )
                .await?;
            } else {
                Self::clear_tombstone(tx.conn(), ActivityEntityType::Item, nat_key).await?;
            }
        }
        Ok(())
    }

    async fn apply_tag_tombstone_in_tx(
        conn: &mut SqliteConnection,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let canon_key = tag_natural_key(key);
        ctx.tag_index.ensure_loaded(&mut *conn).await?;
        let matched = ctx.tag_index.find_all_for_tombstone(&canon_key);

        if matched.iter().any(|tag| !tombstone_beats_record(tomb_hlc, &tag.hlc)) {
            return Ok(());
        }
        for tag in matched {
            sqlx::query("DELETE FROM entries WHERE id = ?")
                .bind(&tag.id)
                .execute(&mut *conn)
                .await?;
            ctx.tag_index.remove(&tag.id);
        }
        Self::record_tombstone_with_hlc(
            &mut *conn,
            ActivityEntityType::Tag,
            &canon_key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        Ok(())
    }

    async fn apply_collection_entry_tombstone_in_tx(
        conn: &mut SqliteConnection,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
        ctx: &MergeContext<'_>,
    ) -> Result<()> {
        let Some((raw_col, raw_entry)) = key.split_once('\0') else {
            return Ok(());
        };
        let col_id = ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, raw_col).await?;
        let entry_id = ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, raw_entry).await?;
        let canon_key = collection_entry_natural_key(&col_id, &entry_id);

        let existing_hlc: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&col_id)
        .bind(&entry_id)
        .fetch_optional(&mut *conn)
        .await?;

        if existing_hlc.as_deref().is_some_and(|h| !tombstone_beats_record(tomb_hlc, h)) {
            return Ok(());
        }
        // Generator advancement for any collection whose `current_entry_id` was removed
        // is intentionally deferred to `merge_incoming_generators_in_tx` (after peer
        // generator state merges) so peer-drawn replacements are not overwritten by
        // server `now` HLCs.
        sqlx::query("DELETE FROM collection_entries WHERE collection_id = ? AND entry_id = ?")
            .bind(&col_id)
            .bind(&entry_id)
            .execute(&mut *conn)
            .await?;
        Self::record_tombstone_with_hlc(
            &mut *conn,
            ActivityEntityType::CollectionEntry,
            &canon_key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        Ok(())
    }

    async fn is_protected_collection_spec_in_tx(
        conn: &mut SqliteConnection,
        key: &str,
    ) -> Result<bool> {
        let protected_spec: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_specs
             WHERE collection_id = ?
               AND (rule_json IS NOT NULL OR collection_role IN ('system', 'feed', 'tag'))",
        )
        .bind(key)
        .fetch_optional(&mut *conn)
        .await?;
        Ok(protected_spec.is_some())
    }

    async fn apply_entry_tombstone_in_tx(
        conn: &mut SqliteConnection,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        if is_protected_system_collection_id(key)
            || Self::is_protected_collection_spec_in_tx(&mut *conn, key).await?
        {
            return Ok(());
        }
        let existing: Option<(String, Option<String>)> =
            sqlx::query_as("SELECT hlc, merged_into_id FROM entries WHERE id = ?")
                .bind(key)
                .fetch_optional(&mut *conn)
                .await?;
        if existing.as_ref().is_some_and(|(h, merged_into_id)| {
            merged_into_id.as_deref().is_some_and(|m| !m.trim().is_empty())
                || !tombstone_beats_record(tomb_hlc, h)
        }) {
            return Ok(());
        }
        if ItemRepo::entry_has_catalog_history_in_tx(&mut *conn, key).await? {
            ctx.deferred_entry_deletes.push((key.to_owned(), deleted_at, tomb_hlc.to_owned()));
            return Ok(());
        }
        sqlx::query("DELETE FROM entries WHERE id = ?").bind(key).execute(&mut *conn).await?;
        if ctx.tag_index.is_loaded() {
            ctx.tag_index.remove(key);
        }
        Self::record_tombstone_with_hlc(
            &mut *conn,
            ActivityEntityType::Entry,
            key,
            deleted_at,
            tomb_hlc,
        )
        .await?;
        Ok(())
    }

    async fn apply_simple_pk_tombstone_in_tx(
        conn: &mut SqliteConnection,
        table: SimpleTombstoneTable,
        key: &str,
        deleted_at: DateTime<Utc>,
        tomb_hlc: &str,
    ) -> Result<()> {
        let existing_hlc: Option<String> =
            sqlx::query_scalar(table.select_hlc_sql()).bind(key).fetch_optional(&mut *conn).await?;
        if existing_hlc.as_deref().is_some_and(|h| !tombstone_beats_record(tomb_hlc, h)) {
            return Ok(());
        }
        sqlx::query(table.delete_sql()).bind(key).execute(&mut *conn).await?;
        let entity_type = table.entity_type();
        Self::record_tombstone_with_hlc(&mut *conn, entity_type, key, deleted_at, tomb_hlc).await?;
        Ok(())
    }
}
