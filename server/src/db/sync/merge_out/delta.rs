use std::collections::HashSet;

use roche_core::UtcDateTime;
use roche_core::{
    identity::UP_NEXT_COLLECTION_ID,
    url_guard::{is_syncable_public_url, is_syncable_tombstone},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    super::{
        merge_in::EchoSkipFilter,
        models::{
            SyncBoardItemStateRecord, SyncBoardRecord, SyncCollectionEntryRecord,
            SyncCollectionGeneratorRecord, SyncComparisonRecord, SyncConsumptionLogRecord,
            SyncEntryLinkRecord, SyncEntryRecord, SyncFeedLinkRecord, SyncRebroadcastCueRecord,
            SyncRebroadcastLinkRecord,
        },
        tombstones::SyncTombstone,
    },
    RawSyncEntryRow, SyncPageDelta, SyncPageWindow, SyncRepo,
};
use crate::db::{
    DbResult as Result,
    query_util::{
        SQLITE_BIND_CHUNK, fetch_chunked_by_ids, fetch_chunked_scalar_by_ids, push_bound_id_list,
    },
};

#[derive(sqlx::FromRow)]
struct SequencedRow<T> {
    #[sqlx(flatten)]
    record: T,
    sync_seq: i64,
}

#[derive(sqlx::FromRow)]
struct RawSyncComparisonRow {
    id: String,
    ts: UtcDateTime,
    scope_collection_id: Option<String>,
    ordering_json: String,
    created_at: UtcDateTime,
    hlc: String,
    sync_seq: i64,
}

struct RawSyncPageDelta {
    raw_entries: Vec<RawSyncEntryRow>,
    collection_entries: Vec<SyncCollectionEntryRecord>,
    collection_generators: Vec<SyncCollectionGeneratorRecord>,
    consumption_log: Vec<SyncConsumptionLogRecord>,
    comparisons: Vec<SyncComparisonRecord>,
    tombstones: Vec<SyncTombstone>,
    feed_links: Vec<SyncFeedLinkRecord>,
    entry_links: Vec<SyncEntryLinkRecord>,
    rebroadcast_links: Vec<SyncRebroadcastLinkRecord>,
    rebroadcast_cues: Vec<SyncRebroadcastCueRecord>,
}

impl RawSyncPageDelta {
    fn filter_non_public_feed_refs(&mut self, non_public_feed_ids: &HashSet<String>) {
        if non_public_feed_ids.is_empty() {
            return;
        }
        self.collection_entries.retain(|ce| {
            !non_public_feed_ids.contains(&ce.collection_id)
                && !non_public_feed_ids.contains(&ce.entry_id)
        });
        self.consumption_log.retain(|log| !non_public_feed_ids.contains(&log.entry_id));
        self.comparisons.retain(|comp| {
            !comp
                .scope_collection_id
                .as_deref()
                .map(str::trim)
                .is_some_and(|id| non_public_feed_ids.contains(id))
                && !comp.ordering.iter().flatten().any(|id| non_public_feed_ids.contains(id.trim()))
        });
        self.feed_links.retain(|fl| {
            !non_public_feed_ids.contains(&fl.feed_a_id)
                && !non_public_feed_ids.contains(&fl.feed_b_id)
        });
        self.entry_links.retain(|el| {
            !non_public_feed_ids.contains(&el.entry_a_id)
                && !non_public_feed_ids.contains(&el.entry_b_id)
        });
        self.rebroadcast_links.retain(|rl| {
            !non_public_feed_ids.contains(&rl.original_entry_id)
                && !non_public_feed_ids.contains(&rl.rebroadcast_entry_id)
        });
        self.rebroadcast_cues.retain(|rc| !non_public_feed_ids.contains(&rc.entry_id));
        self.raw_entries.retain(|row| !non_public_feed_ids.contains(&row.id));
    }

    fn retain_excluding_entries(&mut self, skipped_ids: &HashSet<String>) {
        if skipped_ids.is_empty() {
            return;
        }
        self.collection_entries.retain(|ce| {
            !skipped_ids.contains(&ce.collection_id) && !skipped_ids.contains(&ce.entry_id)
        });
        self.feed_links.retain(|fl| {
            !skipped_ids.contains(&fl.feed_a_id) && !skipped_ids.contains(&fl.feed_b_id)
        });
        self.entry_links.retain(|el| {
            !skipped_ids.contains(&el.entry_a_id) && !skipped_ids.contains(&el.entry_b_id)
        });
        self.rebroadcast_links.retain(|rl| {
            !skipped_ids.contains(&rl.original_entry_id)
                && !skipped_ids.contains(&rl.rebroadcast_entry_id)
        });
        self.rebroadcast_cues.retain(|rc| !skipped_ids.contains(&rc.entry_id));
    }

    fn collect_missing_referenced_entry_ids(&self, state: &RefEntryBundleState<'_>) -> Vec<String> {
        let mut missing = HashSet::new();
        let mut push_ref = |id: &str| {
            if state.is_missing_selectable(id) {
                missing.insert(id.trim().to_owned());
            }
        };

        for row in &self.raw_entries {
            if let Some(ref target) = row.merged_into_id {
                push_ref(target);
            }
        }
        for ce in &self.collection_entries {
            push_ref(&ce.collection_id);
            push_ref(&ce.entry_id);
        }
        for g in &self.collection_generators {
            push_ref(&g.collection_id);
            if let Some(ref cur) = g.current_entry_id {
                push_ref(cur);
            }
        }
        for log in &self.consumption_log {
            push_ref(&log.entry_id);
        }
        for comp in &self.comparisons {
            if let Some(ref sc) = comp.scope_collection_id {
                push_ref(sc);
            }
            for group in &comp.ordering {
                for eid in group {
                    push_ref(eid);
                }
            }
        }
        for fl in &self.feed_links {
            push_ref(&fl.feed_a_id);
            push_ref(&fl.feed_b_id);
        }
        for el in &self.entry_links {
            push_ref(&el.entry_a_id);
            push_ref(&el.entry_b_id);
        }
        for rl in &self.rebroadcast_links {
            push_ref(&rl.original_entry_id);
            push_ref(&rl.rebroadcast_entry_id);
        }
        for rc in &self.rebroadcast_cues {
            push_ref(&rc.entry_id);
        }
        missing.into_iter().collect()
    }

    fn into_delta(
        self,
        entries: Vec<SyncEntryRecord>,
        boards: Vec<SyncBoardRecord>,
        board_item_states: Vec<SyncBoardItemStateRecord>,
    ) -> SyncPageDelta {
        SyncPageDelta {
            entries,
            collection_entries: self.collection_entries,
            collection_generators: self.collection_generators,
            consumption_log: self.consumption_log,
            comparisons: self.comparisons,
            tombstones: self.tombstones,
            boards,
            board_item_states,
            feed_links: self.feed_links,
            entry_links: self.entry_links,
            rebroadcast_links: self.rebroadcast_links,
            rebroadcast_cues: self.rebroadcast_cues,
        }
    }
}

struct RefEntryBundleState<'a> {
    present_ids: HashSet<String>,
    future_ref_ids: HashSet<String>,
    excluded_ids: &'a HashSet<String>,
    cutoff_seq: i64,
    remaining_stub_budget: Option<usize>,
}

impl RefEntryBundleState<'_> {
    fn is_missing_selectable(&self, id: &str) -> bool {
        let trimmed = id.trim();
        !trimmed.is_empty()
            && trimmed != UP_NEXT_COLLECTION_ID
            && !self.present_ids.contains(trimmed)
            && !self.excluded_ids.contains(trimmed)
    }

    fn consume_fetched(&mut self, rows: &[RawSyncEntryRow], used_bytes: usize) {
        self.remaining_stub_budget =
            self.remaining_stub_budget.map(|budget| budget.saturating_sub(used_bytes));
        for row in rows {
            self.present_ids.insert(row.id.clone());
            self.future_ref_ids.insert(row.id.clone());
        }
    }
}

impl SyncRepo<'_> {
    async fn load_raw_sync_page_delta_in_tx(
        conn: &mut SqliteConnection,
        window: &SyncPageWindow<'_>,
    ) -> Result<RawSyncPageDelta> {
        let mut collection_entries = Self::load_outgoing_collection_entries_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let mut collection_generators = Self::load_outgoing_generators_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        filter_non_public_feed_generators(window.non_public_feed_ids, &mut collection_generators);
        Self::append_missing_generator_memberships_in_tx(
            conn,
            &mut collection_entries,
            &collection_generators,
        )
        .await?;

        let consumption_log = Self::load_outgoing_consumption_log_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let comparisons = Self::load_comparisons_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let tombstones = Self::load_outgoing_tombstones_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let feed_links = Self::load_outgoing_feed_links_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let entry_links = Self::load_outgoing_entry_links_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let rebroadcast_links = Self::load_outgoing_rebroadcast_links_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let rebroadcast_cues = Self::load_outgoing_rebroadcast_cues_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;
        let raw_entries = Self::load_outgoing_raw_entries_in_tx(
            conn,
            window.effective_since,
            window.cutoff_seq,
            window.echo_filter,
        )
        .await?;

        Ok(RawSyncPageDelta {
            raw_entries,
            collection_entries,
            collection_generators,
            consumption_log,
            comparisons,
            tombstones,
            feed_links,
            entry_links,
            rebroadcast_links,
            rebroadcast_cues,
        })
    }

    pub(super) async fn load_sync_page_delta_in_tx(
        conn: &mut SqliteConnection,
        window: &SyncPageWindow<'_>,
    ) -> Result<Option<SyncPageDelta>> {
        let mut draft = Self::load_raw_sync_page_delta_in_tx(conn, window).await?;
        draft.filter_non_public_feed_refs(window.non_public_feed_ids);
        let (pure_private_drop_ids, mut force_content_ids) =
            Self::filter_pure_private_feed_entries_and_links_in_tx(
                conn,
                &mut draft.raw_entries,
                &mut draft.entry_links,
                &mut draft.rebroadcast_links,
                &mut draft.rebroadcast_cues,
                window.non_public_feed_ids,
            )
            .await?;
        let mut excluded_for_refs: HashSet<String> = window.non_public_feed_ids.clone();
        excluded_for_refs.extend(pure_private_drop_ids);

        let Some((future_ref_ids, gen_ref_ids)) =
            Self::append_referenced_entries_in_tx(conn, &mut draft, &excluded_for_refs, window)
                .await?
        else {
            return Ok(None);
        };
        force_content_ids.extend(gen_ref_ids);

        let raw_entries = std::mem::take(&mut draft.raw_entries);
        let (entries, skipped_feed_ids) = Self::hydrate_outgoing_entries(
            conn,
            raw_entries,
            &future_ref_ids,
            window.content_since,
            &force_content_ids,
            None,
        )
        .await?;
        draft.retain_excluding_entries(&skipped_feed_ids);
        let (boards, board_item_states) = Self::load_outgoing_boards_and_states_in_tx(
            conn,
            window.effective_since,
            window.content_since,
            window.cutoff_seq,
            window.now,
            window.echo_filter,
        )
        .await?;

        Ok(Some(draft.into_delta(entries, boards, board_item_states)))
    }

    async fn load_sequenced_outgoing_in_tx<T>(
        conn: &mut SqliteConnection,
        sql: &'static str,
        effective_since: i64,
        cutoff_seq: i64,
        keep: impl Fn(&T, i64) -> bool,
    ) -> Result<Vec<T>>
    where
        for<'r> T: sqlx::FromRow<'r, sqlx::sqlite::SqliteRow> + Send + Unpin,
    {
        let rows: Vec<SequencedRow<T>> = sqlx::query_as(sql)
            .bind(effective_since)
            .bind(cutoff_seq)
            .fetch_all(&mut *conn)
            .await?;
        Ok(rows
            .into_iter()
            .filter(|row| keep(&row.record, row.sync_seq))
            .map(|row| row.record)
            .collect())
    }

    async fn load_outgoing_feed_links_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncFeedLinkRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT feed_a_id, feed_b_id, status, origin, static_video_feed_id,
                    created_at, updated_at, hlc, sync_seq
             FROM feed_links
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncFeedLinkRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        sync_seq,
                        |c| &c.feed_links,
                        || (row.feed_a_id.clone(), row.feed_b_id.clone()),
                    )
                })
            },
        )
        .await
    }

    async fn load_outgoing_entry_links_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncEntryLinkRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT entry_a_id, entry_b_id, status, origin, confidence,
                    created_at, updated_at, hlc, sync_seq
             FROM entry_links
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncEntryLinkRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        sync_seq,
                        |c| &c.entry_links,
                        || (row.entry_a_id.clone(), row.entry_b_id.clone()),
                    )
                })
            },
        )
        .await
    }

    async fn load_outgoing_rebroadcast_links_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncRebroadcastLinkRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc, sync_seq
             FROM rebroadcast_links
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncRebroadcastLinkRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        sync_seq,
                        |c| &c.rebroadcast_links,
                        || (row.original_entry_id.clone(), row.rebroadcast_entry_id.clone()),
                    )
                })
            },
        )
        .await
    }

    async fn load_outgoing_rebroadcast_cues_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncRebroadcastCueRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc, sync_seq
             FROM rebroadcast_cues
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncRebroadcastCueRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(sync_seq, |c| &c.rebroadcast_cues, || row.entry_id.clone())
                })
            },
        )
        .await
    }

    async fn load_outgoing_collection_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncCollectionEntryRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc, ce.sync_seq
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE ce.sync_seq > ? AND ce.sync_seq <= ?
               AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
             ORDER BY ce.sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncCollectionEntryRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        sync_seq,
                        |c| &c.collection_entries,
                        || (row.collection_id.clone(), row.entry_id.clone()),
                    )
                })
            },
        )
        .await
    }

    async fn load_outgoing_generators_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncCollectionGeneratorRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT collection_id, enabled, current_entry_id, drawn_at, updated_at, hlc, sync_seq
             FROM collection_generators
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncCollectionGeneratorRecord, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_key(sync_seq, |c| &c.collection_generators, row.collection_id.as_str())
                })
            },
        )
        .await
    }

    async fn load_outgoing_consumption_log_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncConsumptionLogRecord>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT id, entry_id, ts, status, notes, created_at, hlc, sync_seq
             FROM consumption_log
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |row: &SyncConsumptionLogRecord, sync_seq| {
                !echo_filter
                    .is_some_and(|f| f.skip_key(sync_seq, |c| &c.consumption_log, row.id.as_str()))
            },
        )
        .await
    }

    async fn load_outgoing_raw_entries_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<RawSyncEntryRow>> {
        let mut rows: Vec<RawSyncEntryRow> = sqlx::query_as(concat!(
            "SELECT ",
            sync_entry_columns!(),
            " FROM entries
             WHERE sync_seq > ? AND sync_seq <= ? AND ",
            exclude_dynamic_or_system_collection_sql!(),
            " ORDER BY sync_seq ASC"
        ))
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;
        if let Some(filter) = echo_filter {
            rows.retain(|row| !filter.skip_key(row.sync_seq, |c| &c.entries, row.id.as_str()));
        }
        Ok(rows)
    }

    pub(super) async fn load_non_public_feed_ids_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<HashSet<String>> {
        let rows: Vec<(String, String)> =
            sqlx::query_as("SELECT collection_id, feed_url FROM feed_sources")
                .fetch_all(&mut *conn)
                .await?;
        Ok(rows
            .into_iter()
            .filter_map(|(id, url)| (!is_syncable_public_url(&url)).then_some(id))
            .collect())
    }

    #[allow(clippy::too_many_lines)]
    async fn classify_private_feed_entries_in_tx(
        conn: &mut SqliteConnection,
        candidate_ids: &[String],
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<(HashSet<String>, HashSet<String>)> {
        if non_public_feed_ids.is_empty() || candidate_ids.is_empty() {
            return Ok((HashSet::new(), HashSet::new()));
        }
        let memberships: Vec<(String, String)> = fetch_chunked_by_ids(
            conn,
            candidate_ids,
            "SELECT ce.entry_id, ce.collection_id
             FROM collection_entries ce
             LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
               AND ce.entry_id IN (",
            ")",
        )
        .await?;

        let mut in_private_feed: HashSet<String> = HashSet::new();
        let mut in_syncable_collection: HashSet<String> = HashSet::new();
        for (entry_id, collection_id) in memberships {
            if non_public_feed_ids.contains(&collection_id) {
                in_private_feed.insert(entry_id);
            } else {
                in_syncable_collection.insert(entry_id);
            }
        }
        if in_private_feed.is_empty() {
            return Ok((HashSet::new(), HashSet::new()));
        }

        let mut surviving_private_members = in_private_feed.clone();
        let mut remaining: Vec<String> =
            in_private_feed.into_iter().filter(|id| !in_syncable_collection.contains(id)).collect();
        if remaining.is_empty() {
            return Ok((HashSet::new(), surviving_private_members));
        }

        let retain_unmatched = |remaining: &mut Vec<String>, matched: Vec<String>| {
            if !matched.is_empty() {
                let preserved: HashSet<String> = matched.into_iter().collect();
                remaining.retain(|id| !preserved.contains(id));
            }
        };

        let log_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT entry_id FROM consumption_log WHERE entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, log_matches);
        if remaining.is_empty() {
            return Ok((HashSet::new(), surviving_private_members));
        }

        let list_want_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT ce.entry_id
             FROM collection_entries ce
             JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE cs.collection_role IN ('list', 'want')
               AND ce.entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, list_want_matches);
        if remaining.is_empty() {
            return Ok((HashSet::new(), surviving_private_members));
        }

        let generator_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT current_entry_id
             FROM collection_generators
             WHERE current_entry_id IS NOT NULL
               AND current_entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, generator_matches);
        if remaining.is_empty() {
            return Ok((HashSet::new(), surviving_private_members));
        }

        let comparison_matches = fetch_chunked_scalar_by_ids::<String, _>(
            conn,
            &remaining,
            "SELECT DISTINCT entry_id FROM comparison_entries WHERE entry_id IN (",
            ")",
        )
        .await?;
        retain_unmatched(&mut remaining, comparison_matches);

        let drop_ids: HashSet<String> = remaining.into_iter().collect();
        if !drop_ids.is_empty() {
            surviving_private_members.retain(|id| !drop_ids.contains(id));
        }
        Ok((drop_ids, surviving_private_members))
    }

    pub(super) async fn filter_pure_private_feed_entries_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<HashSet<String>> {
        if non_public_feed_ids.is_empty() || raw_entries.is_empty() {
            return Ok(HashSet::new());
        }
        let entry_ids: Vec<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let (drop_ids, surviving_private_members) =
            Self::classify_private_feed_entries_in_tx(conn, &entry_ids, non_public_feed_ids)
                .await?;
        if !drop_ids.is_empty() {
            raw_entries.retain(|row| !drop_ids.contains(&row.id));
        }
        Ok(surviving_private_members)
    }

    /// Drops pure private-feed entries from `raw_entries` AND drops any `entry_links` referencing
    /// pure private-feed entries BEFORE `append_referenced_entries_in_tx`, ensuring private-feed
    /// entries are never pulled back as stubs or emitted as dangling links.
    async fn filter_pure_private_feed_entries_and_links_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        entry_links: &mut Vec<SyncEntryLinkRecord>,
        rebroadcast_links: &mut Vec<SyncRebroadcastLinkRecord>,
        rebroadcast_cues: &mut Vec<SyncRebroadcastCueRecord>,
        non_public_feed_ids: &HashSet<String>,
    ) -> Result<(HashSet<String>, HashSet<String>)> {
        if non_public_feed_ids.is_empty()
            || (raw_entries.is_empty()
                && entry_links.is_empty()
                && rebroadcast_links.is_empty()
                && rebroadcast_cues.is_empty())
        {
            return Ok((HashSet::new(), HashSet::new()));
        }
        let cap = raw_entries.len()
            + entry_links.len() * 2
            + rebroadcast_links.len() * 2
            + rebroadcast_cues.len();
        let mut seen: HashSet<String> = HashSet::with_capacity(cap);
        let mut candidate_ids: Vec<String> = Vec::with_capacity(cap);
        for row in raw_entries.iter() {
            if seen.insert(row.id.clone()) {
                candidate_ids.push(row.id.clone());
            }
        }
        for link in entry_links.iter() {
            if seen.insert(link.entry_a_id.clone()) {
                candidate_ids.push(link.entry_a_id.clone());
            }
            if seen.insert(link.entry_b_id.clone()) {
                candidate_ids.push(link.entry_b_id.clone());
            }
        }
        for link in rebroadcast_links.iter() {
            if seen.insert(link.original_entry_id.clone()) {
                candidate_ids.push(link.original_entry_id.clone());
            }
            if seen.insert(link.rebroadcast_entry_id.clone()) {
                candidate_ids.push(link.rebroadcast_entry_id.clone());
            }
        }
        for cue in rebroadcast_cues.iter() {
            if seen.insert(cue.entry_id.clone()) {
                candidate_ids.push(cue.entry_id.clone());
            }
        }
        let (drop_ids, surviving_private_members) =
            Self::classify_private_feed_entries_in_tx(conn, &candidate_ids, non_public_feed_ids)
                .await?;
        if !drop_ids.is_empty() {
            raw_entries.retain(|row| !drop_ids.contains(&row.id));
            entry_links.retain(|el| {
                !drop_ids.contains(&el.entry_a_id) && !drop_ids.contains(&el.entry_b_id)
            });
            rebroadcast_links.retain(|rl| {
                !drop_ids.contains(&rl.original_entry_id)
                    && !drop_ids.contains(&rl.rebroadcast_entry_id)
            });
            rebroadcast_cues.retain(|rc| !drop_ids.contains(&rc.entry_id));
        }
        Ok((drop_ids, surviving_private_members))
    }

    /// Ensures every outgoing child record on this page has its referenced `entries` present
    /// (bundling generator target entries regardless of `sync_seq` and fetching future-seq stubs
    /// for other child references). Returns `Ok(None)` if required stubs overflow `stub_budget`.
    async fn append_referenced_entries_in_tx(
        conn: &mut SqliteConnection,
        draft: &mut RawSyncPageDelta,
        excluded_ids: &HashSet<String>,
        window: &SyncPageWindow<'_>,
    ) -> Result<Option<(HashSet<String>, HashSet<String>)>> {
        let mut state = RefEntryBundleState {
            present_ids: draft.raw_entries.iter().map(|r| r.id.clone()).collect(),
            future_ref_ids: HashSet::new(),
            excluded_ids,
            cutoff_seq: window.cutoff_seq,
            remaining_stub_budget: window.stub_budget,
        };
        let mut gen_ref_ids: HashSet<String> = HashSet::new();
        let generator_entry_refs =
            collect_missing_generator_entry_ids(&state, &draft.collection_generators);
        if !generator_entry_refs.is_empty() {
            let Some((extra_gen, used_gen)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &generator_entry_refs,
                None,
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            state.consume_fetched(&extra_gen, used_gen);
            gen_ref_ids.extend(extra_gen.iter().map(|r| r.id.clone()));
            draft.raw_entries.extend(extra_gen);
        }

        let missing_refs = draft.collect_missing_referenced_entry_ids(&state);
        if !missing_refs.is_empty() {
            let Some((extra, used)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &missing_refs,
                Some(state.cutoff_seq),
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(None);
            };
            state.consume_fetched(&extra, used);
            let next_merge_targets = collect_missing_merge_targets(&extra, &state);
            draft.raw_entries.extend(extra);

            if !Self::follow_future_merge_targets_in_tx(
                conn,
                &mut draft.raw_entries,
                &mut state,
                next_merge_targets,
            )
            .await?
            {
                return Ok(None);
            }
        }
        Ok(Some((state.future_ref_ids, gen_ref_ids)))
    }

    async fn follow_future_merge_targets_in_tx(
        conn: &mut SqliteConnection,
        raw_entries: &mut Vec<RawSyncEntryRow>,
        state: &mut RefEntryBundleState<'_>,
        mut next_targets: Vec<String>,
    ) -> Result<bool> {
        for _ in 0..16 {
            if next_targets.is_empty() {
                break;
            }
            let Some((hop_rows, used_hop)) = Self::fetch_referenced_entries_in_tx(
                conn,
                &next_targets,
                Some(state.cutoff_seq),
                state.remaining_stub_budget,
            )
            .await?
            else {
                return Ok(false);
            };
            if hop_rows.is_empty() {
                break;
            }
            state.consume_fetched(&hop_rows, used_hop);
            next_targets = collect_missing_merge_targets(&hop_rows, state);
            raw_entries.extend(hop_rows);
        }
        Ok(true)
    }

    async fn load_outgoing_tombstones_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncTombstone>> {
        Self::load_sequenced_outgoing_in_tx(
            conn,
            "SELECT entity_type, natural_key, deleted_at, hlc, sync_seq
             FROM sync_tombstones
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
            effective_since,
            cutoff_seq,
            |t: &SyncTombstone, sync_seq| {
                !echo_filter.is_some_and(|f| {
                    f.skip_lazy(
                        sync_seq,
                        |c| &c.tombstones,
                        || (t.entity_type, t.natural_key.clone()),
                    )
                }) && is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key)
            },
        )
        .await
    }

    async fn load_comparisons_in_tx(
        conn: &mut SqliteConnection,
        effective_since: i64,
        cutoff_seq: i64,
        echo_filter: Option<&EchoSkipFilter>,
    ) -> Result<Vec<SyncComparisonRecord>> {
        let raw_comparisons: Vec<RawSyncComparisonRow> = sqlx::query_as(
            "SELECT id, ts, scope_collection_id, ordering_json, created_at, hlc, sync_seq
             FROM comparisons
             WHERE sync_seq > ? AND sync_seq <= ?
             ORDER BY sync_seq ASC",
        )
        .bind(effective_since)
        .bind(cutoff_seq)
        .fetch_all(&mut *conn)
        .await?;

        Ok(raw_comparisons
            .into_iter()
            .filter(|row| {
                !echo_filter
                    .is_some_and(|f| f.skip_key(row.sync_seq, |c| &c.comparisons, row.id.as_str()))
            })
            .filter_map(|row| {
                let ordering: Vec<Vec<String>> = serde_json::from_str(&row.ordering_json).ok()?;
                Some(SyncComparisonRecord {
                    id: row.id,
                    ts: row.ts,
                    scope_collection_id: row.scope_collection_id,
                    ordering,
                    created_at: Some(row.created_at),
                    hlc: row.hlc,
                })
            })
            .collect())
    }

    /// Appends the `(collection_id, current_entry_id)` pool membership row for every outgoing
    /// collection generator when not already present on this page, so incremental peers always
    /// receive the drawn work's membership alongside the draw itself.
    pub(super) async fn append_missing_generator_memberships_in_tx(
        conn: &mut SqliteConnection,
        collection_entries: &mut Vec<SyncCollectionEntryRecord>,
        collection_generators: &[SyncCollectionGeneratorRecord],
    ) -> Result<()> {
        if collection_generators.is_empty() {
            return Ok(());
        }
        let mut seen: HashSet<(String, String)> = collection_entries
            .iter()
            .map(|ce| (ce.collection_id.clone(), ce.entry_id.clone()))
            .collect();
        let mut missing_pairs: Vec<(String, String)> = Vec::new();
        for generator in collection_generators {
            let Some(cur_id) =
                generator.current_entry_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
            else {
                continue;
            };
            let key = (generator.collection_id.clone(), cur_id.to_owned());
            if seen.insert(key.clone()) {
                missing_pairs.push(key);
            }
        }
        for chunk in missing_pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(cid, eid) AS (");
            qb.push_values(chunk, |mut b, (cid, eid)| {
                b.push_bind(cid).push_bind(eid);
            });
            qb.push(
                ") SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
                   FROM k
                   JOIN collection_entries ce
                     ON ce.collection_id = k.cid AND ce.entry_id = k.eid
                   LEFT JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                   WHERE cs.rule_json IS NULL OR TRIM(cs.rule_json) = ''
                   ORDER BY ce.collection_id ASC, ce.entry_id ASC",
            );
            let rows: Vec<SyncCollectionEntryRecord> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            collection_entries.extend(rows);
        }
        Ok(())
    }

    /// Fetches referenced entries in `candidate_ids`, optionally restricted to `sync_seq > cutoff`
    /// when `min_sync_seq` is `Some(cutoff)`.
    ///
    /// When `stub_budget` is `Some(max_bytes)` and the required stubs exceed `max_bytes`, returns
    /// `Ok(None)` immediately so the caller can shrink `cutoff_seq` and retry without omitting
    /// referenced entries.
    pub(super) async fn fetch_referenced_entries_in_tx(
        conn: &mut SqliteConnection,
        candidate_ids: &[String],
        min_sync_seq: Option<i64>,
        stub_budget: Option<usize>,
    ) -> Result<Option<(Vec<RawSyncEntryRow>, usize)>> {
        let mut out = Vec::new();
        let mut used = 0usize;
        for chunk in candidate_ids.chunks(SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new(concat!(
                "SELECT ",
                sync_entry_columns!(),
                " FROM entries WHERE "
            ));
            if let Some(cutoff_seq) = min_sync_seq {
                qb.push("sync_seq > ").push_bind(cutoff_seq).push(" AND ");
            }
            qb.push("id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(concat!(") AND ", exclude_dynamic_or_system_collection_sql!()));
            let rows: Vec<RawSyncEntryRow> = qb.build_query_as().fetch_all(&mut *conn).await?;
            for row in rows {
                let est = 256usize
                    .saturating_add(row.title.len())
                    .saturating_add(row.summary.as_deref().map_or(0, str::len))
                    .saturating_add(row.creators_json.len())
                    .saturating_add(row.metadata_json.len());
                used = used.saturating_add(est);
                if stub_budget.is_some_and(|budget| used > budget) {
                    return Ok(None);
                }
                out.push(row);
            }
        }
        Ok(Some((out, used)))
    }
}

pub(super) fn filter_non_public_feed_generators(
    non_public_feed_ids: &HashSet<String>,
    collection_generators: &mut Vec<SyncCollectionGeneratorRecord>,
) {
    if non_public_feed_ids.is_empty() {
        return;
    }
    collection_generators.retain(|g| !non_public_feed_ids.contains(&g.collection_id));
    for g in collection_generators {
        if g.current_entry_id
            .as_deref()
            .map(str::trim)
            .is_some_and(|id| non_public_feed_ids.contains(id))
        {
            g.current_entry_id = None;
            g.drawn_at = None;
        }
    }
}

fn collect_missing_generator_entry_ids(
    state: &RefEntryBundleState<'_>,
    collection_generators: &[SyncCollectionGeneratorRecord],
) -> Vec<String> {
    let mut missing = HashSet::new();
    let mut push_ref = |id: &str| {
        if state.is_missing_selectable(id) {
            missing.insert(id.trim().to_owned());
        }
    };
    for g in collection_generators {
        push_ref(&g.collection_id);
        if let Some(ref cur) = g.current_entry_id {
            push_ref(cur);
        }
    }
    missing.into_iter().collect()
}

fn collect_missing_merge_targets(
    rows: &[RawSyncEntryRow],
    state: &RefEntryBundleState<'_>,
) -> Vec<String> {
    let mut missing = HashSet::new();
    for row in rows {
        if let Some(target) = row
            .merged_into_id
            .as_deref()
            .map(str::trim)
            .filter(|target| state.is_missing_selectable(target))
        {
            missing.insert(target.to_owned());
        }
    }
    missing.into_iter().collect()
}
