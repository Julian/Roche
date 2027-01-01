use roche_core::UtcDateTime;
use roche_core::{
    boards::BoardType,
    crdt::tombstone_beats_record,
    hlc::{clamp_incoming_timestamp, compare_hlc, max_hlc, resolve_or_synthesize_hlc},
    identity::{
        board_natural_key, canonicalize_legacy_want_collection_id, canonicalize_sync_url,
        canonicalize_url_match_key, collection_entry_natural_key, deterministic_entity_uuid,
        deterministic_feed_id, feed_natural_key, is_legacy_want_collection_id,
        is_protected_system_collection_id, item_natural_key, parse_item_tombstone_natural_key,
        tag_natural_key,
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

macro_rules! item_tombstone_candidates_sql {
    ($inbox_states:literal, $scope_predicate:literal) => {
        concat!(
            "WITH candidate_ids(id) AS (
     SELECT id FROM entries WHERE id = ?
     UNION
     SELECT id FROM entries WHERE url_match_key = ? AND url_match_key IS NOT NULL AND url = ?
     UNION
     SELECT entry_id FROM entry_identifiers WHERE scheme = 'url' AND value = ?
 )
 SELECT e.id, e.hlc AS entry_hlc, es.hlc AS state_hlc
 FROM candidate_ids c
 JOIN entries e ON e.id = c.id
 JOIN entry_state es ON es.entry_id = e.id
 WHERE e.merged_into_id IS NULL
   AND es.inbox_state IN (",
            $inbox_states,
            ")
   AND (
       e.id = ?
       OR ",
            $scope_predicate,
            "
   )"
        )
    };
}

const FIND_FEED_ITEM_TOMBSTONE_CANDIDATES_SQL: &str = item_tombstone_candidates_sql!(
    "'unread', 'dismissed'",
    "EXISTS (
           SELECT 1 FROM collection_entries ce
           JOIN feed_sources fs ON fs.collection_id = ce.collection_id
           WHERE ce.entry_id = e.id
             AND (fs.feed_url = ? OR fs.collection_id = ?)
       )"
);

const FIND_MANUAL_ITEM_TOMBSTONE_CANDIDATES_SQL: &str = item_tombstone_candidates_sql!(
    "'unread', 'dismissed', 'none'",
    "NOT EXISTS (
           SELECT 1 FROM collection_entries ce
           JOIN feed_sources fs ON fs.collection_id = ce.collection_id
           WHERE ce.entry_id = e.id
       )"
);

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

struct NormalizedTombstone<'a> {
    key: &'a str,
    safe_deleted_at: UtcDateTime,
    tomb_hlc: String,
    input_exact: bool,
}

fn normalize_tombstone<'a>(
    tomb: &'a SyncTombstone,
    now: UtcDateTime,
    peer_id: &str,
) -> Option<NormalizedTombstone<'a>> {
    let key = tomb.natural_key.trim();
    if key.is_empty() {
        return None;
    }
    let safe_deleted_at = clamp_incoming_timestamp(tomb.deleted_at, now);
    let tomb_hlc = resolve_or_synthesize_hlc(&tomb.hlc, Some(safe_deleted_at), now, peer_id);
    let input_exact = key == tomb.natural_key
        && safe_deleted_at == tomb.deleted_at
        && !tomb.hlc.trim().is_empty()
        && tomb_hlc == tomb.hlc.trim();
    Some(NormalizedTombstone { key, safe_deleted_at, tomb_hlc, input_exact })
}

impl SyncRepo<'_> {
    async fn record_incoming_tombstone_in_tx(
        conn: &mut SqliteConnection,
        entity_type: ActivityEntityType,
        persisted_key: &str,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> std::result::Result<(), sqlx::Error> {
        let outcome = Self::record_tombstone_with_hlc_tracked(
            conn,
            entity_type,
            persisted_key,
            norm.safe_deleted_at,
            &norm.tomb_hlc,
        )
        .await?;
        let is_clean = norm.input_exact
            && persisted_key == norm.key
            && outcome.applied_incoming
            && outcome.prev_sync_seq.is_none_or(|seq| seq <= ctx.since_seq);
        ctx.echo(|s| s.tombstones.record((entity_type, persisted_key.to_owned()), is_clean));
        Ok(())
    }

    /// Applies entry-level tombstones (`feed`, `board`, `item`, `tag`, `entry`) prior to
    /// `merge_incoming_entries_in_tx` so tombstones suppress resurrected entries in the same batch.
    pub(super) async fn apply_incoming_entry_tombstones(
        tx: &mut WriteTx<'_>,
        tombstones: &[SyncTombstone],
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        for tomb in tombstones {
            let Some(norm) = normalize_tombstone(tomb, ctx.now, ctx.peer_id) else {
                continue;
            };

            match tomb.entity_type {
                ActivityEntityType::Feed => {
                    Self::apply_feed_tombstone_in_tx(tx, &norm, ctx).await?;
                }
                ActivityEntityType::Board => {
                    Self::apply_board_tombstone_in_tx(tx.conn(), &norm, ctx).await?;
                }
                ActivityEntityType::Item => {
                    Self::apply_item_tombstone_in_tx(tx, &norm, ctx).await?;
                }
                ActivityEntityType::Tag => {
                    Self::apply_tag_tombstone_in_tx(tx.conn(), &norm, ctx).await?;
                }
                ActivityEntityType::Entry => {
                    Self::apply_entry_tombstone_in_tx(tx.conn(), &norm, ctx).await?;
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
            let Some(norm) = normalize_tombstone(tomb, ctx.now, ctx.peer_id) else {
                continue;
            };

            match tomb.entity_type {
                ActivityEntityType::CollectionEntry => {
                    Self::apply_collection_entry_tombstone_in_tx(conn, &norm, ctx).await?;
                }
                ActivityEntityType::CollectionGenerator => {
                    let col_id =
                        ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, norm.key).await?;
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::CollectionGenerator,
                        &col_id,
                        &norm,
                        ctx,
                    )
                    .await?;
                }
                ActivityEntityType::ConsumptionLog => {
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::ConsumptionLog,
                        norm.key,
                        &norm,
                        ctx,
                    )
                    .await?;
                }
                ActivityEntityType::Comparison => {
                    Self::apply_simple_pk_tombstone_in_tx(
                        conn,
                        SimpleTombstoneTable::Comparison,
                        norm.key,
                        &norm,
                        ctx,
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
            if key.is_empty() || is_protected_system_collection_id(key) {
                continue;
            }
            let existing: Option<(String, Option<String>)> =
                sqlx::query_as("SELECT hlc, merged_into_id FROM entries WHERE id = ?")
                    .bind(key)
                    .fetch_optional(&mut *conn)
                    .await?;
            if let Some((ref h, ref merged_into_id)) = existing {
                if Self::is_protected_collection_spec_in_tx(&mut *conn, key).await?
                    || merged_into_id.as_deref().is_some_and(|m| !m.trim().is_empty())
                    || !tombstone_beats_record(&tomb_hlc, h)
                {
                    continue;
                }
                if ItemRepo::entry_has_catalog_history_in_tx(&mut *conn, key).await? {
                    continue;
                }
                sqlx::query("DELETE FROM entries WHERE id = ?")
                    .bind(key)
                    .execute(&mut *conn)
                    .await?;
                ctx.echo(|s| s.entries.taint(key.to_owned()));
                ctx.id_resolver.invalidate_deleted(key);
                if ctx.tag_index.is_loaded() {
                    ctx.tag_index.remove(key);
                }
            }
            Self::record_tombstone_with_hlc(
                &mut *conn,
                ActivityEntityType::Entry,
                key,
                deleted_at,
                &tomb_hlc,
            )
            .await?;
            ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Entry, key.to_owned())));
        }
        Ok(())
    }

    async fn apply_feed_tombstone_in_tx(
        tx: &mut WriteTx<'_>,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let trimmed_key = norm.key.trim();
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
            ctx.echo(|s| s.entries.taint(target.collection_id.clone()));
            let live_hlc = max_hlc(&target.fs_hlc, &target.entry_hlc);
            if !tombstone_beats_record(&norm.tomb_hlc, live_hlc) {
                ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Feed, canon_key.clone())));
                return Ok(());
            }
            FeedRepo::delete_feed_preserving_history_at_hlc_in_tx(
                tx,
                &target.collection_id,
                ctx.now,
                Some((&norm.tomb_hlc, norm.safe_deleted_at)),
            )
            .await?;
        }
        Self::record_incoming_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::Feed,
            &canon_key,
            norm,
            ctx,
        )
        .await?;
        Ok(())
    }

    async fn apply_board_tombstone_in_tx(
        conn: &mut SqliteConnection,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let trimmed = norm.key.trim();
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
            ctx.echo(|s| s.boards.taint(board_id.clone()));
            let natural = board_natural_key(adapter_type.as_str(), &source_key);
            if !tombstone_beats_record(&norm.tomb_hlc, &live_hlc) {
                ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Board, natural.clone())));
                return Ok(());
            }
            sqlx::query("DELETE FROM boards WHERE id = ?")
                .bind(&board_id)
                .execute(&mut *conn)
                .await?;
            natural
        } else if let Some((adapter_part, source_part)) = trimmed.split_once('\0') {
            board_natural_key(adapter_part, source_part)
        } else {
            trimmed.to_owned()
        };

        Self::record_incoming_tombstone_in_tx(
            &mut *conn,
            ActivityEntityType::Board,
            &record_key,
            norm,
            ctx,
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
        let match_key = canonicalize_url_match_key(canon_item);
        if let Some(cf) = canon_feed_opt {
            let parent_feed_id = deterministic_feed_id(cf);
            Ok(sqlx::query_as(FIND_FEED_ITEM_TOMBSTONE_CANDIDATES_SQL)
                .bind(det_id)
                .bind(match_key.as_deref())
                .bind(canon_item)
                .bind(canon_item)
                .bind(det_id)
                .bind(cf)
                .bind(&parent_feed_id)
                .fetch_all(&mut *conn)
                .await?)
        } else {
            Ok(sqlx::query_as(FIND_MANUAL_ITEM_TOMBSTONE_CANDIDATES_SQL)
                .bind(det_id)
                .bind(match_key.as_deref())
                .bind(canon_item)
                .bind(canon_item)
                .bind(det_id)
                .fetch_all(&mut *conn)
                .await?)
        }
    }

    async fn apply_item_tombstone_in_tx(
        tx: &mut WriteTx<'_>,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let key = norm.key;
        let Some(parsed) = parse_item_tombstone_natural_key(key) else {
            Self::record_incoming_tombstone_in_tx(
                tx.conn(),
                ActivityEntityType::Item,
                key,
                norm,
                ctx,
            )
            .await?;
            return Ok(());
        };
        let det_id = parsed
            .deterministic_id
            .unwrap_or_else(|| deterministic_entity_uuid("item", &parsed.canonical_key));
        let (canon_key, canon_feed_opt, canon_item) =
            (parsed.canonical_key, parsed.feed_url, parsed.item_url);

        let candidates = Self::find_item_tombstone_candidates_in_tx(
            tx.conn(),
            &det_id,
            canon_feed_opt.as_deref(),
            &canon_item,
        )
        .await?;

        if candidates.iter().any(|cand| {
            !tombstone_beats_record(&norm.tomb_hlc, max_hlc(&cand.state_hlc, &cand.entry_hlc))
        }) {
            ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Item, canon_key.clone())));
            return Ok(());
        }
        for cand in candidates {
            ctx.echo(|s| s.entries.taint(cand.id.clone()));
            let _ = ItemRepo::delete_inbox_item_preserving_history_at_hlc_in_tx(
                tx,
                &cand.id,
                true,
                ctx.now,
                Some((&norm.tomb_hlc, norm.safe_deleted_at)),
            )
            .await?;
        }
        Self::record_incoming_tombstone_in_tx(
            tx.conn(),
            ActivityEntityType::Item,
            &canon_key,
            norm,
            ctx,
        )
        .await?;
        if let Some(ref cf) = canon_feed_opt {
            Self::copy_late_item_tombstone_to_moved_feed_in_tx(
                tx.conn(),
                cf,
                &canon_item,
                norm.safe_deleted_at,
                &norm.tomb_hlc,
                ctx,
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
        deleted_at: UtcDateTime,
        tomb_hlc: &str,
        ctx: &mut MergeContext<'_>,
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
            ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Item, migrated_key.clone())));
        }
        Ok(())
    }

    pub(super) async fn enforce_item_tombstones_for_feed_in_tx(
        tx: &mut WriteTx<'_>,
        feed_id: &str,
        feed_url: &str,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let canon_feed = canonicalize_sync_url(feed_url);
        if canon_feed.is_empty() {
            return Ok(());
        }
        let prefix = format!("{canon_feed}\0");
        let prefix_end = format!("{canon_feed}\u{0001}");
        let tombs: Vec<(String, UtcDateTime, String)> = sqlx::query_as(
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
        let mut tomb_by_item_url: std::collections::HashMap<String, (String, UtcDateTime, String)> =
            std::collections::HashMap::with_capacity(tombs.len());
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
               AND es.inbox_state IN ('unread', 'dismissed')
               AND NOT (
                   e.url_match_key IS NULL
                   AND EXISTS (
                       SELECT 1 FROM entry_identifiers ei
                       WHERE ei.entry_id = e.id AND ei.scheme = 'feed_guid'
                   )
                   AND NOT EXISTS (
                       SELECT 1 FROM entry_identifiers ei
                       WHERE ei.entry_id = e.id AND ei.scheme = 'url'
                   )
               )",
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
                ctx.echo(|s| s.entries.taint(entry_id.clone()));
                let _ = ItemRepo::delete_inbox_item_preserving_history_at_hlc_in_tx(
                    tx,
                    &entry_id,
                    true,
                    ctx.now,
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
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let canon_key = tag_natural_key(norm.key);
        ctx.tag_index.ensure_loaded(&mut *conn).await?;
        let matched = ctx.tag_index.find_all_for_tombstone(&canon_key);

        if matched.iter().any(|tag| !tombstone_beats_record(&norm.tomb_hlc, &tag.hlc)) {
            ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Tag, canon_key.clone())));
            return Ok(());
        }
        for tag in matched {
            ctx.echo(|s| s.entries.taint(tag.id.clone()));
            sqlx::query("DELETE FROM entries WHERE id = ?")
                .bind(&tag.id)
                .execute(&mut *conn)
                .await?;
            ctx.id_resolver.invalidate_deleted(&tag.id);
            ctx.tag_index.remove(&tag.id);
        }
        Self::record_incoming_tombstone_in_tx(
            &mut *conn,
            ActivityEntityType::Tag,
            &canon_key,
            norm,
            ctx,
        )
        .await?;
        Ok(())
    }

    async fn apply_collection_entry_tombstone_in_tx(
        conn: &mut SqliteConnection,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let Some((raw_col, raw_entry)) = norm.key.split_once('\0') else {
            return Ok(());
        };
        let mapped_col =
            canonicalize_legacy_want_collection_id(ctx.id_resolver.mapped(raw_col)).to_owned();
        let col_id = ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, &mapped_col).await?;
        let entry_id = ctx.id_resolver.resolve_or_fallback_in_tx(&mut *conn, raw_entry).await?;
        let canon_key = collection_entry_natural_key(&col_id, &entry_id);
        ctx.echo(|s| s.collection_entries.taint((col_id.clone(), entry_id.clone())));

        let existing_hlc: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(&col_id)
        .bind(&entry_id)
        .fetch_optional(&mut *conn)
        .await?;

        if existing_hlc.as_deref().is_some_and(|h| !tombstone_beats_record(&norm.tomb_hlc, h)) {
            ctx.echo(|s| {
                s.tombstones.taint((ActivityEntityType::CollectionEntry, canon_key.clone()));
            });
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
        Self::record_incoming_tombstone_in_tx(
            &mut *conn,
            ActivityEntityType::CollectionEntry,
            &canon_key,
            norm,
            ctx,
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
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let key = norm.key;
        if is_protected_system_collection_id(key) || is_legacy_want_collection_id(key) {
            ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Entry, key.to_owned())));
            return Ok(());
        }
        let existing: Option<(String, Option<String>)> =
            sqlx::query_as("SELECT hlc, merged_into_id FROM entries WHERE id = ?")
                .bind(key)
                .fetch_optional(&mut *conn)
                .await?;
        if let Some((ref h, ref merged_into_id)) = existing {
            ctx.echo(|s| s.entries.taint(key.to_owned()));
            if Self::is_protected_collection_spec_in_tx(&mut *conn, key).await?
                || merged_into_id.as_deref().is_some_and(|m| !m.trim().is_empty())
                || !tombstone_beats_record(&norm.tomb_hlc, h)
            {
                ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Entry, key.to_owned())));
                return Ok(());
            }
            if ItemRepo::entry_has_catalog_history_in_tx(&mut *conn, key).await? {
                ctx.echo(|s| s.tombstones.taint((ActivityEntityType::Entry, key.to_owned())));
                ctx.deferred_entry_deletes.push((
                    key.to_owned(),
                    norm.safe_deleted_at,
                    norm.tomb_hlc.clone(),
                ));
                return Ok(());
            }
            sqlx::query("DELETE FROM entries WHERE id = ?").bind(key).execute(&mut *conn).await?;
            ctx.id_resolver.invalidate_deleted(key);
            if ctx.tag_index.is_loaded() {
                ctx.tag_index.remove(key);
            }
        }
        Self::record_incoming_tombstone_in_tx(
            &mut *conn,
            ActivityEntityType::Entry,
            key,
            norm,
            ctx,
        )
        .await?;
        Ok(())
    }

    async fn apply_simple_pk_tombstone_in_tx(
        conn: &mut SqliteConnection,
        table: SimpleTombstoneTable,
        key: &str,
        norm: &NormalizedTombstone<'_>,
        ctx: &mut MergeContext<'_>,
    ) -> Result<()> {
        let entity_type = table.entity_type();
        ctx.echo(|s| match table {
            SimpleTombstoneTable::CollectionGenerator => {
                s.collection_generators.taint(key.to_owned());
            }
            SimpleTombstoneTable::ConsumptionLog => s.consumption_log.taint(key.to_owned()),
            SimpleTombstoneTable::Comparison => s.comparisons.taint(key.to_owned()),
        });
        let existing_hlc: Option<String> =
            sqlx::query_scalar(table.select_hlc_sql()).bind(key).fetch_optional(&mut *conn).await?;
        if existing_hlc.as_deref().is_some_and(|h| !tombstone_beats_record(&norm.tomb_hlc, h)) {
            ctx.echo(|s| s.tombstones.taint((entity_type, key.to_owned())));
            return Ok(());
        }
        sqlx::query(table.delete_sql()).bind(key).execute(&mut *conn).await?;
        Self::record_incoming_tombstone_in_tx(&mut *conn, entity_type, key, norm, ctx).await?;
        Ok(())
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::collections::HashSet;

    use roche_core::UtcDateTime;
    use roche_core::{
        hlc::HlcTimestamp,
        identity::{deterministic_feed_id, deterministic_item_id},
    };

    use super::{
        FIND_FEED_ITEM_TOMBSTONE_CANDIDATES_SQL, FIND_MANUAL_ITEM_TOMBSTONE_CANDIDATES_SQL,
        MergeContext, SyncRepo, canonicalize_url_match_key,
    };
    use crate::db::Db;

    async fn seed_entry_with_state(
        conn: &mut sqlx::SqliteConnection,
        id: &str,
        url: Option<&str>,
        inbox_state: &str,
        merged_into_id: Option<&str>,
        hlc: &str,
    ) {
        let now = UtcDateTime::now();
        let match_key = url.and_then(canonicalize_url_match_key);
        sqlx::query(
            "INSERT INTO entries (id, kind, title, url, url_match_key, merged_into_id, created_at, updated_at, hlc)
             VALUES (?, 'article', ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(id)
        .bind(url)
        .bind(match_key.as_deref())
        .bind(merged_into_id)
        .bind(now)
        .bind(now)
        .bind(hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
             VALUES (?, ?, 0.0, ?, ?)",
        )
        .bind(id)
        .bind(inbox_state)
        .bind(now)
        .bind(hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
    }

    async fn seed_feed(
        conn: &mut sqlx::SqliteConnection,
        feed_id: &str,
        feed_url: &str,
        hlc: &str,
    ) {
        let now = UtcDateTime::now();
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'publication', ?, ?, ?, ?)",
        )
        .bind(feed_id)
        .bind(feed_id)
        .bind(now)
        .bind(now)
        .bind(hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, collection_role) VALUES (?, 'feed')",
        )
        .bind(feed_id)
        .execute(&mut *conn)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO feed_sources (collection_id, feed_url, source_type, poll_interval, is_active, hlc)
             VALUES (?, ?, 'rss', 30, 1, ?)",
        )
        .bind(feed_id)
        .bind(feed_url)
        .bind(hlc)
        .execute(&mut *conn)
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn find_item_tombstone_candidates_uses_indexed_union_seeks_without_table_scans() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let mut conn = db.pool().acquire().await.unwrap();
        let hlc = HlcTimestamp::from_datetime(UtcDateTime::now(), "peer-plan").encode();
        let feed_url = "https://example.org/feed.xml";
        let feed_id = deterministic_feed_id(feed_url);
        seed_feed(&mut conn, &feed_id, feed_url, &hlc).await;
        for i in 0..32 {
            let id = format!("noise-item-{i}");
            let url = format!("https://example.org/post/{i}");
            seed_entry_with_state(&mut conn, &id, Some(&url), "unread", None, &hlc).await;
        }
        sqlx::query("ANALYZE").execute(&mut *conn).await.unwrap();

        let feed_plan_sql = format!("EXPLAIN QUERY PLAN {FIND_FEED_ITEM_TOMBSTONE_CANDIDATES_SQL}");
        let target_mk = canonicalize_url_match_key("https://example.org/post/1");
        let feed_plan: Vec<(i64, i64, i64, String)> =
            sqlx::query_as(sqlx::AssertSqlSafe(feed_plan_sql))
                .bind("det-id")
                .bind(target_mk.as_deref())
                .bind("https://example.org/post/1")
                .bind("https://example.org/post/1")
                .bind("det-id")
                .bind(feed_url)
                .bind(&feed_id)
                .fetch_all(&mut *conn)
                .await
                .unwrap();
        let feed_details: Vec<&str> = feed_plan.iter().map(|r| r.3.as_str()).collect();
        for line in &feed_details {
            assert!(
                !line.contains("SCAN entry_state")
                    && !line.contains("SCAN entries")
                    && !line.contains("SCAN entry_identifiers"),
                "feed tombstone query must not scan base tables; plan={feed_details:?}"
            );
        }
        assert!(
            feed_details.iter().any(|d| d.contains("idx_entries_url_match_key")),
            "expected idx_entries_url_match_key seek in feed plan={feed_details:?}"
        );

        let manual_plan_sql =
            format!("EXPLAIN QUERY PLAN {FIND_MANUAL_ITEM_TOMBSTONE_CANDIDATES_SQL}");
        let manual_plan: Vec<(i64, i64, i64, String)> =
            sqlx::query_as(sqlx::AssertSqlSafe(manual_plan_sql))
                .bind("det-id")
                .bind(target_mk.as_deref())
                .bind("https://example.org/post/1")
                .bind("https://example.org/post/1")
                .bind("det-id")
                .fetch_all(&mut *conn)
                .await
                .unwrap();
        let manual_details: Vec<&str> = manual_plan.iter().map(|r| r.3.as_str()).collect();
        for line in &manual_details {
            assert!(
                !line.contains("SCAN entry_state")
                    && !line.contains("SCAN entries")
                    && !line.contains("SCAN entry_identifiers"),
                "manual tombstone query must not scan base tables; plan={manual_details:?}"
            );
        }
        assert!(
            manual_details.iter().any(|d| d.contains("idx_entries_url_match_key")),
            "expected idx_entries_url_match_key seek in manual plan={manual_details:?}"
        );
    }

    async fn seed_tombstone_semantics_fixture(
        conn: &mut sqlx::SqliteConnection,
        now: UtcDateTime,
        hlc: &str,
        primary_feed_url: &str,
        other_feed_url: &str,
        target_url: &str,
    ) -> (String, String) {
        let primary_feed_id = deterministic_feed_id(primary_feed_url);
        let other_feed_id = deterministic_feed_id(other_feed_url);
        seed_feed(conn, &primary_feed_id, primary_feed_url, hlc).await;
        seed_feed(conn, &other_feed_id, other_feed_url, hlc).await;

        let det_feed_a_id = deterministic_item_id(Some(primary_feed_url), target_url);
        let det_manual_id = deterministic_item_id(None, target_url);

        seed_entry_with_state(conn, &det_feed_a_id, Some(target_url), "unread", None, hlc).await;
        seed_entry_with_state(conn, "feed-a-by-url", Some(target_url), "dismissed", None, hlc)
            .await;
        seed_entry_with_state(
            conn,
            "feed-a-by-ident",
            Some("https://site.example.org/raw-utm"),
            "unread",
            None,
            hlc,
        )
        .await;
        sqlx::query("INSERT INTO entry_identifiers (scheme, value, entry_id) VALUES ('url', ?, ?)")
            .bind(target_url)
            .bind("feed-a-by-ident")
            .execute(&mut *conn)
            .await
            .unwrap();
        seed_entry_with_state(conn, "feed-a-none", Some(target_url), "none", None, hlc).await;
        seed_entry_with_state(
            conn,
            "feed-a-merged",
            Some(target_url),
            "unread",
            Some(&det_feed_a_id),
            hlc,
        )
        .await;
        seed_entry_with_state(conn, "feed-b-item", Some(target_url), "unread", None, hlc).await;
        seed_entry_with_state(conn, &det_manual_id, Some(target_url), "unread", None, hlc).await;
        seed_entry_with_state(conn, "manual-none", Some(target_url), "none", None, hlc).await;

        for (cid, eid) in [
            (&primary_feed_id, "feed-a-by-url"),
            (&primary_feed_id, "feed-a-by-ident"),
            (&primary_feed_id, "feed-a-none"),
            (&primary_feed_id, "feed-a-merged"),
            (&other_feed_id, "feed-b-item"),
        ] {
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES (?, ?, ?, ?)",
            )
            .bind(cid)
            .bind(eid)
            .bind(now)
            .bind(hlc)
            .execute(&mut *conn)
            .await
            .unwrap();
        }
        (det_feed_a_id, det_manual_id)
    }

    #[tokio::test]
    async fn find_item_tombstone_candidates_preserves_exact_feed_and_manual_semantics() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let mut conn = db.pool().acquire().await.unwrap();
        let now = UtcDateTime::now();
        let hlc = HlcTimestamp::from_datetime(now, "peer-sem").encode();
        let primary_feed_url = "https://feeds.example.org/a.xml";
        let other_feed_url = "https://feeds.example.org/b.xml";
        let target_url = "https://site.example.org/shared-story";

        let (det_feed_a_id, det_manual_id) = seed_tombstone_semantics_fixture(
            &mut conn,
            now,
            &hlc,
            primary_feed_url,
            other_feed_url,
            target_url,
        )
        .await;

        let feed_cands = SyncRepo::find_item_tombstone_candidates_in_tx(
            &mut conn,
            &det_feed_a_id,
            Some(primary_feed_url),
            target_url,
        )
        .await
        .unwrap();
        let feed_ids: HashSet<&str> = feed_cands.iter().map(|c| c.id.as_str()).collect();
        assert_eq!(feed_cands.len(), feed_ids.len(), "candidates must be deduplicated");
        assert_eq!(
            feed_ids,
            HashSet::from([det_feed_a_id.as_str(), "feed-a-by-url", "feed-a-by-ident"])
        );

        let manual_cands = SyncRepo::find_item_tombstone_candidates_in_tx(
            &mut conn,
            &det_manual_id,
            None,
            target_url,
        )
        .await
        .unwrap();
        let manual_ids: HashSet<&str> = manual_cands.iter().map(|c| c.id.as_str()).collect();
        assert_eq!(manual_cands.len(), manual_ids.len(), "candidates must be deduplicated");
        assert!(manual_ids.contains(det_manual_id.as_str()));
        assert!(manual_ids.contains("manual-none"));
        assert!(!manual_ids.contains("feed-a-by-url"));
        assert!(!manual_ids.contains("feed-b-item"));
    }

    #[tokio::test]
    async fn apply_entry_tombstone_short_circuits_history_scan_when_entry_does_not_exist() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let mut conn = db.pool().acquire().await.unwrap();
        let now = UtcDateTime::now();
        let hlc = HlcTimestamp::from_datetime(now, "peer-short").encode();
        let missing_id = "missing-entry-id";

        // Seed a stray comparison mentioning `missing_id`: if `entry_has_catalog_history_in_tx`
        // were called when `existing.is_none()`, deletion would be deferred instead of recording
        // the tombstone immediately.
        sqlx::query(
            "INSERT INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc)
             VALUES ('comp-stray', ?, NULL, ?, ?, ?)",
        )
        .bind(now)
        .bind(format!(r#"[["{missing_id}"],["other-id"]]"#))
        .bind(now)
        .bind(&hlc)
        .execute(&mut *conn)
        .await
        .unwrap();

        let mut ctx = MergeContext::new("peer-short", now);
        let norm = super::NormalizedTombstone {
            key: missing_id,
            safe_deleted_at: now,
            tomb_hlc: hlc.clone(),
            input_exact: true,
        };
        SyncRepo::apply_entry_tombstone_in_tx(&mut conn, &norm, &mut ctx).await.unwrap();
        assert_eq!(ctx.deferred_entry_deletes.len(), 0);

        let recorded: Option<String> = sqlx::query_scalar(
            "SELECT hlc FROM sync_tombstones WHERE entity_type = 'entry' AND natural_key = ?",
        )
        .bind(missing_id)
        .fetch_optional(&mut *conn)
        .await
        .unwrap();
        assert_eq!(recorded.as_deref(), Some(hlc.as_str()));
    }
}
