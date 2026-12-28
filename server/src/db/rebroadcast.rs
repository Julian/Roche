use std::collections::{BTreeMap, HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    rebroadcast::{
        MAX_REBROADCAST_CHAIN_SIZE, RebroadcastCueMergeSnapshot, RebroadcastCueStatus,
        RebroadcastLinkMergeSnapshot, RebroadcastLinkOrigin, canonical_directed_rebroadcast_pair,
        is_forward_rebroadcast_cycle_winner, order_directed_rebroadcast_pair,
        parse_rebroadcast_reason_json, resolve_merged_rebroadcast_cue,
        resolve_merged_rebroadcast_link, sanitize_original_air_hint,
        sanitize_rebroadcast_reason_json,
    },
    rebroadcast_match::RebroadcastTier,
    simulcast::{LinkStatus, sanitize_link_confidence},
};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};

use super::{
    CatalogRepo, DbError, DbResult, EntryKind, InboxState, WriteLock, WriteTx,
    audio_queue::{remove_entry_from_audio_queue_in_tx, replace_audio_queue_entry_in_tx},
    content_codec::{CONTENT_HTML_VALUE_SQL, DecodedContentHtml},
    entries_core::{
        ENTRY_AUDIO_URL_SUBQUERY_SQL_I, ENTRY_DURATION_SUBQUERY_SQL_I,
        ENTRY_PRIMARY_FEED_JOIN_SQL_I, IS_GROUP_CONSUMED_SQL_I, IS_LIVE_ITEM_SQL,
        IS_SIMULCAST_GROUP_CONSUMED_SQL_I, IS_SIMULCAST_GROUP_DISMISSED_SQL_I,
        LINKED_SIBLING_COUNT_SQL_I,
    },
    escape_like_literal,
    items::MAX_SEARCH_QUERY_CHARS,
    query_util::{fetch_chunked_by_ids, fetch_chunked_scalar_with_builder, push_bound_id_list},
    simulcast::{LinkCandidateRow, push_link_candidate_select},
};
use crate::util::clock::now_utc;

/// Raw row from `rebroadcast_links`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, sqlx::FromRow)]
pub struct RebroadcastLink {
    pub original_entry_id: String,
    pub rebroadcast_entry_id: String,
    pub status: LinkStatus,
    pub origin: RebroadcastLinkOrigin,
    pub confidence: Option<f64>,
    pub match_tier: Option<RebroadcastTier>,
    pub reasons_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Raw row from `rebroadcast_cues`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
pub struct RebroadcastCue {
    pub entry_id: String,
    pub status: RebroadcastCueStatus,
    pub cues_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub original_air_hint: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Read-only per-entry snapshot loaded for rebroadcast detection within a single feed.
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

/// Hydrated edition member of a rebroadcast edition chain for Reader resolution and UI display.
#[derive(Debug, Clone)]
pub struct RebroadcastEditionSummary {
    pub entry_id: String,
    pub url: Option<String>,
    pub title: String,
    pub content_html: Option<String>,
    pub duration: Option<i64>,
    pub published_at: Option<UtcDateTime>,
    pub read_progress: f64,
    pub interaction_updated_at: Option<UtcDateTime>,
    pub is_consumed: bool,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub link_origin: Option<RebroadcastLinkOrigin>,
}

/// Chronologically ordered edition chain `[oldest, ..., newest]` loaded for an entry.
#[derive(Debug, Clone)]
pub struct RebroadcastChainView {
    pub editions: Vec<RebroadcastEditionSummary>,
    pub canonical_latest_id: String,
    pub active_edges: Vec<RebroadcastLink>,
}

impl RebroadcastChainView {
    /// Returns `true` when there is NO update edge (`has_updates == true`) on the path between
    /// `older_id` and `newer_id`, meaning playback resume position can safely carry over.
    #[must_use]
    pub fn can_carry_playback_progress(&self, from_id: &str, to_id: &str) -> bool {
        if from_id == to_id {
            return true;
        }
        let Some(from_idx) = self.editions.iter().position(|e| e.entry_id == from_id) else {
            return false;
        };
        let Some(to_idx) = self.editions.iter().position(|e| e.entry_id == to_id) else {
            return false;
        };
        let (lo, hi) = if from_idx < to_idx { (from_idx, to_idx) } else { (to_idx, from_idx) };
        let older_id = &self.editions[lo].entry_id;
        let newer_id = &self.editions[hi].entry_id;
        if let Some(edge) = self
            .active_edges
            .iter()
            .find(|e| e.original_entry_id == *older_id && e.rebroadcast_entry_id == *newer_id)
        {
            return !edge.has_updates;
        }
        !self.editions[lo + 1..=hi].iter().any(|ed| ed.has_updates)
    }
}

/// Auto-detected directed rebroadcast edge passed to [`RebroadcastRepo::apply_feed_scan_results`].
#[derive(Debug, Clone)]
pub struct AutoRebroadcastEdgeInput {
    pub original_entry_id: String,
    pub rebroadcast_entry_id: String,
    pub confidence: f64,
    pub match_tier: RebroadcastTier,
    pub reasons: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
}

/// Auto-detected standalone rebroadcast cue passed to [`RebroadcastRepo::apply_feed_scan_results`].
#[derive(Debug, Clone)]
pub struct AutoRebroadcastCueInput {
    pub entry_id: String,
    pub cues: Vec<String>,
    pub has_updates: bool,
    pub update_reasons: Vec<String>,
    pub original_air_hint: Option<String>,
}

/// Summary counters returned by [`RebroadcastRepo::apply_feed_scan_results`].
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize)]
pub struct ApplyRebroadcastScanOutcome {
    pub links_created: usize,
    pub links_updated: usize,
    pub cues_created: usize,
    pub queue_swapped: usize,
    pub queue_pruned: usize,
}

#[derive(Debug, sqlx::FromRow)]
struct RawEditionRow {
    entry_id: String,
    url: Option<String>,
    title: String,
    #[sqlx(try_from = "DecodedContentHtml")]
    content_html: Option<String>,
    duration: Option<i64>,
    published_at: Option<UtcDateTime>,
    created_at: UtcDateTime,
    read_progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    is_consumed: bool,
}

#[derive(Debug, sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct EntryChronoMeta {
    id: String,
    kind: EntryKind,
    published_at: Option<UtcDateTime>,
    created_at: UtcDateTime,
    is_live_item: bool,
    is_playable: bool,
    is_simulcast_consumed: bool,
    is_simulcast_dismissed: bool,
}

impl EntryChronoMeta {
    fn effective_ts(&self) -> UtcDateTime {
        self.published_at.unwrap_or(self.created_at)
    }
}

pub const REBROADCAST_LINK_INSERT_SQL: &str = "INSERT INTO rebroadcast_links
     (original_entry_id, rebroadcast_entry_id, status, origin, confidence, match_tier,
      reasons_json, has_updates, update_reasons_json, created_at, updated_at, hlc)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

pub const REBROADCAST_LINK_UPDATE_SQL: &str = "UPDATE rebroadcast_links
     SET status = ?, origin = ?, confidence = ?, match_tier = ?,
         reasons_json = ?, has_updates = ?, update_reasons_json = ?,
         updated_at = ?, hlc = ?
     WHERE original_entry_id = ? AND rebroadcast_entry_id = ?";

pub const REBROADCAST_CUE_INSERT_SQL: &str = "INSERT INTO rebroadcast_cues
     (entry_id, status, cues_json, has_updates, update_reasons_json, original_air_hint,
      created_at, updated_at, hlc)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

pub const REBROADCAST_CUE_UPDATE_SQL: &str = "UPDATE rebroadcast_cues
     SET status = ?, cues_json = ?, has_updates = ?, update_reasons_json = ?,
         original_air_hint = ?, updated_at = ?, hlc = ?
     WHERE entry_id = ?";

#[derive(Debug, Clone, Copy)]
pub struct RebroadcastRepo<'a> {
    pool: &'a SqlitePool,
    write_lock: &'a WriteLock,
}

impl<'a> RebroadcastRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    /// Lists all live reader-openable entries belonging to `feed_id` along with decoded show
    /// notes, audio enclosure metadata, podcast `metadata_json`, and simulcast-only consumption /
    /// dismissal status for rebroadcast analysis.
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
            .push(IS_SIMULCAST_GROUP_CONSUMED_SQL_I)
            .push(" AS is_group_consumed, COALESCE(")
            .push(IS_SIMULCAST_GROUP_DISMISSED_SQL_I)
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

    /// Returns `(all_existing_pairs, active_linked_pairs)` for `rebroadcast_links` involving
    /// entries in `feed_id`.
    pub async fn list_existing_link_pairs_for_feed(
        &self,
        feed_id: &str,
    ) -> DbResult<(HashSet<(String, String)>, HashSet<(String, String)>)> {
        let rows: Vec<(String, String, LinkStatus)> = sqlx::query_as(
            "SELECT DISTINCT rl.original_entry_id, rl.rebroadcast_entry_id, rl.status
             FROM rebroadcast_links rl
             JOIN collection_entries ce
               ON ce.entry_id = rl.original_entry_id OR ce.entry_id = rl.rebroadcast_entry_id
             WHERE ce.collection_id = ?",
        )
        .bind(feed_id)
        .fetch_all(self.pool)
        .await?;
        let mut all_pairs = HashSet::with_capacity(rows.len());
        let mut active_pairs = HashSet::with_capacity(rows.len());
        for (orig, reb, status) in rows {
            all_pairs.insert((orig.clone(), reb.clone()));
            if status == LinkStatus::Linked {
                active_pairs.insert((orig, reb));
            }
        }
        Ok((all_pairs, active_pairs))
    }

    /// Returns the set of entry IDs in `feed_id` whose standalone `rebroadcast_cues` row has
    /// `status = 'rejected'`.
    pub async fn list_rejected_cue_entry_ids_for_feed(
        &self,
        feed_id: &str,
    ) -> DbResult<HashSet<String>> {
        let rows: Vec<String> = sqlx::query_scalar(
            "SELECT rc.entry_id
             FROM rebroadcast_cues rc
             JOIN collection_entries ce ON ce.entry_id = rc.entry_id
             WHERE ce.collection_id = ? AND rc.status = 'rejected'",
        )
        .bind(feed_id)
        .fetch_all(self.pool)
        .await?;
        Ok(rows.into_iter().collect())
    }

    /// Groups newly inserted entry IDs by their parent `podcast` feed ID so cooperative peer-sync
    /// ingestion can run incremental post-poll rebroadcast detection on newly synced episodes.
    pub async fn group_podcast_entry_ids_by_feed(
        &self,
        entry_ids: &[String],
    ) -> DbResult<BTreeMap<String, Vec<String>>> {
        if entry_ids.is_empty() {
            return Ok(BTreeMap::new());
        }
        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, String)> = fetch_chunked_by_ids(
            &mut conn,
            entry_ids,
            "SELECT DISTINCT ce.collection_id, ce.entry_id
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             WHERE fs.source_type = 'podcast'
               AND ce.entry_id IN (",
            ")",
        )
        .await?;
        let mut grouped: BTreeMap<String, Vec<String>> = BTreeMap::new();
        for (feed_id, entry_id) in rows {
            grouped.entry(feed_id).or_default().push(entry_id);
        }
        Ok(grouped)
    }

    pub(crate) async fn write_link_row_in_tx(
        conn: &mut SqliteConnection,
        pair: (&str, &str),
        created_at: Option<UtcDateTime>,
        snap: &RebroadcastLinkMergeSnapshot,
    ) -> std::result::Result<(), sqlx::Error> {
        if let Some(created) = created_at {
            sqlx::query(REBROADCAST_LINK_INSERT_SQL)
                .bind(pair.0)
                .bind(pair.1)
                .bind(snap.status)
                .bind(snap.origin)
                .bind(snap.confidence)
                .bind(snap.match_tier)
                .bind(&snap.reasons_json)
                .bind(snap.has_updates)
                .bind(&snap.update_reasons_json)
                .bind(created)
                .bind(snap.updated_at)
                .bind(&snap.hlc)
                .execute(conn)
                .await?;
        } else {
            sqlx::query(REBROADCAST_LINK_UPDATE_SQL)
                .bind(snap.status)
                .bind(snap.origin)
                .bind(snap.confidence)
                .bind(snap.match_tier)
                .bind(&snap.reasons_json)
                .bind(snap.has_updates)
                .bind(&snap.update_reasons_json)
                .bind(snap.updated_at)
                .bind(&snap.hlc)
                .bind(pair.0)
                .bind(pair.1)
                .execute(conn)
                .await?;
        }
        Ok(())
    }

    pub(crate) async fn write_cue_row_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        created_at: Option<UtcDateTime>,
        snap: &RebroadcastCueMergeSnapshot,
    ) -> std::result::Result<(), sqlx::Error> {
        if let Some(created) = created_at {
            sqlx::query(REBROADCAST_CUE_INSERT_SQL)
                .bind(entry_id)
                .bind(snap.status)
                .bind(&snap.cues_json)
                .bind(snap.has_updates)
                .bind(&snap.update_reasons_json)
                .bind(&snap.original_air_hint)
                .bind(created)
                .bind(snap.updated_at)
                .bind(&snap.hlc)
                .execute(conn)
                .await?;
        } else {
            sqlx::query(REBROADCAST_CUE_UPDATE_SQL)
                .bind(snap.status)
                .bind(&snap.cues_json)
                .bind(snap.has_updates)
                .bind(&snap.update_reasons_json)
                .bind(&snap.original_air_hint)
                .bind(snap.updated_at)
                .bind(&snap.hlc)
                .bind(entry_id)
                .execute(conn)
                .await?;
        }
        Ok(())
    }

    async fn load_entry_chrono_meta_in_tx(
        conn: &mut SqliteConnection,
        ids: &[String],
    ) -> std::result::Result<HashMap<String, EntryChronoMeta>, sqlx::Error> {
        if ids.is_empty() {
            return Ok(HashMap::new());
        }
        let prefix = format!(
            "SELECT i.id,
                    i.kind,
                    i.published_at,
                    i.created_at,
                    ({IS_LIVE_ITEM_SQL}) AS is_live_item,
                    (EXISTS (
                        SELECT 1 FROM entry_media m_p
                        WHERE m_p.entry_id = i.id
                          AND m_p.media_type = 'audio'
                          AND m_p.remote_url IS NOT NULL
                          AND TRIM(m_p.remote_url) != ''
                    ) OR (
                        i.kind = 'podcast_episode'
                        AND (
                            EXISTS (
                                SELECT 1 FROM entry_media m_pv
                                WHERE m_pv.entry_id = i.id
                                  AND m_pv.media_type = 'video'
                                  AND m_pv.id LIKE 'enclosure:%'
                                  AND m_pv.remote_url IS NOT NULL
                                  AND TRIM(m_pv.remote_url) != ''
                            )
                            OR TRIM(COALESCE(json_extract(i.metadata_json, '$.video_url'), '')) != ''
                        )
                    )) AS is_playable,
                    {IS_SIMULCAST_GROUP_CONSUMED_SQL_I} AS is_simulcast_consumed,
                    COALESCE({IS_SIMULCAST_GROUP_DISMISSED_SQL_I}, 0) AS is_simulcast_dismissed
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.merged_into_id IS NULL AND i.id IN ("
        );
        let rows: Vec<EntryChronoMeta> = fetch_chunked_by_ids(conn, ids, &prefix, ")").await?;
        Ok(rows.into_iter().map(|r| (r.id.clone(), r)).collect())
    }

    async fn load_incident_links_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> std::result::Result<Vec<RebroadcastLink>, sqlx::Error> {
        if entry_ids.is_empty() {
            return Ok(Vec::new());
        }
        let mut by_pair: BTreeMap<(String, String), RebroadcastLink> = BTreeMap::new();
        let a_rows: Vec<RebroadcastLink> = fetch_chunked_by_ids(
            conn,
            entry_ids,
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE original_entry_id IN (",
            ")",
        )
        .await?;
        let b_rows: Vec<RebroadcastLink> = fetch_chunked_by_ids(
            conn,
            entry_ids,
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE rebroadcast_entry_id IN (",
            ")",
        )
        .await?;
        for row in a_rows.into_iter().chain(b_rows) {
            by_pair.insert((row.original_entry_id.clone(), row.rebroadcast_entry_id.clone()), row);
        }
        Ok(by_pair.into_values().collect())
    }

    /// Persists auto-detected rebroadcast edges (with transitive closure up to
    /// [`MAX_REBROADCAST_CHAIN_SIZE`]) and standalone cues inside a single write transaction.
    ///
    /// - Never overwrites `status = 'rejected'` or `origin = 'manual'` rows.
    /// - Swaps any unread queued older edition in Audio `Up Next` in-place for the canonical
    ///   latest edition.
    /// - When `newly_polled_ids` is provided (post-poll incremental hook), removes newly polled
    ///   rebroadcasts of already-consumed/dismissed episodes from Audio `Up Next` (so pure reruns
    ///   are auto-dismissed and updated rebroadcasts surface in Inbox only).
    pub async fn apply_feed_scan_results(
        &self,
        edges: &[AutoRebroadcastEdgeInput],
        cues: &[AutoRebroadcastCueInput],
        newly_polled_ids: Option<&HashSet<String>>,
    ) -> DbResult<ApplyRebroadcastScanOutcome> {
        if edges.is_empty() && cues.is_empty() {
            return Ok(ApplyRebroadcastScanOutcome::default());
        }

        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let (existing_by_pair, meta_by_id) =
            Self::load_scan_graph_in_tx(tx.conn(), edges, cues).await?;
        let rejected_undirected = build_user_rejected_undirected_pairs(&existing_by_pair);
        let mut direct_auto_by_pair =
            filter_incoming_auto_edges(edges, &meta_by_id, &rejected_undirected);
        let components = build_auto_scan_components(
            &existing_by_pair,
            &meta_by_id,
            &rejected_undirected,
            &mut direct_auto_by_pair,
        );

        let mut state = AutoChainWriteState {
            existing_by_pair,
            rejected_undirected,
            direct_auto_by_pair,
            now,
            outcome: ApplyRebroadcastScanOutcome::default(),
            newly_linked_rebroadcast_pairs: Vec::new(),
        };
        let mut linked_entry_ids: HashSet<String> = HashSet::new();
        let mut touched_chains: Vec<(Vec<String>, Vec<bool>)> = Vec::new();

        for mut members in components {
            if members.len() < 2 {
                continue;
            }
            members.sort_by(|a, b| {
                let ta = meta_by_id[a].effective_ts();
                let tb = meta_by_id[b].effective_ts();
                ta.cmp(&tb).then_with(|| a.as_bytes().cmp(b.as_bytes()))
            });
            // Cap transitive expansion for oversized chains by keeping the newest window.
            if members.len() > MAX_REBROADCAST_CHAIN_SIZE {
                let drop_n = members.len() - MAX_REBROADCAST_CHAIN_SIZE;
                members.drain(..drop_n);
            }
            // Only process components that touch at least one incoming auto edge.
            let has_incoming = members.iter().enumerate().any(|(i, a)| {
                members[i + 1..]
                    .iter()
                    .any(|b| state.direct_auto_by_pair.contains_key(&(a.clone(), b.clone())))
            });
            for m in &members {
                linked_entry_ids.insert(m.clone());
            }
            if !has_incoming {
                continue;
            }

            let step_updates = compute_auto_chain_step_updates(
                &members,
                &state.existing_by_pair,
                &state.direct_auto_by_pair,
            );
            if Self::materialize_auto_chain_in_tx(&mut tx, &members, &step_updates, &mut state)
                .await?
            {
                touched_chains.push((members, step_updates));
            }
        }

        Self::persist_auto_scan_cues_in_tx(
            &mut tx,
            cues,
            &linked_entry_ids,
            &meta_by_id,
            now,
            &mut state.outcome,
        )
        .await?;

        reconcile_scan_up_next_in_tx(
            &mut tx,
            &touched_chains,
            &state.newly_linked_rebroadcast_pairs,
            &meta_by_id,
            newly_polled_ids,
            now,
            &mut state.outcome,
        )
        .await?;

        tx.commit().await?;
        Ok(state.outcome)
    }

    async fn load_scan_graph_in_tx(
        conn: &mut SqliteConnection,
        edges: &[AutoRebroadcastEdgeInput],
        cues: &[AutoRebroadcastCueInput],
    ) -> std::result::Result<
        (HashMap<(String, String), RebroadcastLink>, HashMap<String, EntryChronoMeta>),
        sqlx::Error,
    > {
        // Collect all referenced entry IDs and expand one hop via existing links so transitive
        // closure seamlessly connects new editions to existing persisted chains.
        let mut seed_ids: HashSet<String> = HashSet::new();
        for e in edges {
            if let Some((o, r)) =
                canonical_directed_rebroadcast_pair(&e.original_entry_id, &e.rebroadcast_entry_id)
            {
                seed_ids.insert(o);
                seed_ids.insert(r);
            }
        }
        for c in cues {
            let trimmed = c.entry_id.trim();
            if !trimmed.is_empty() {
                seed_ids.insert(trimmed.to_owned());
            }
        }
        let seed_vec: Vec<String> = seed_ids.iter().cloned().collect();
        let mut existing_rows = Self::load_incident_links_in_tx(conn, &seed_vec).await?;
        let mut expanded_ids = seed_ids;
        for row in &existing_rows {
            expanded_ids.insert(row.original_entry_id.clone());
            expanded_ids.insert(row.rebroadcast_entry_id.clone());
        }
        let all_id_vec: Vec<String> = expanded_ids.iter().cloned().collect();
        if all_id_vec.len() > seed_vec.len() {
            existing_rows = Self::load_incident_links_in_tx(conn, &all_id_vec).await?;
        }
        let meta_by_id = Self::load_entry_chrono_meta_in_tx(conn, &all_id_vec).await?;
        let existing_by_pair: HashMap<(String, String), RebroadcastLink> = existing_rows
            .into_iter()
            .map(|r| ((r.original_entry_id.clone(), r.rebroadcast_entry_id.clone()), r))
            .collect();
        Ok((existing_by_pair, meta_by_id))
    }

    async fn reject_stale_reverse_auto_link_in_tx(
        tx: &mut WriteTx<'_>,
        rev_pair: (String, String),
        state: &mut AutoChainWriteState<'_>,
    ) -> DbResult<()> {
        let Some(rev_ex) = state.existing_by_pair.get(&rev_pair).cloned() else {
            return Ok(());
        };
        if rev_ex.status != LinkStatus::Linked {
            return Ok(());
        }
        let rev_hlc = tx.next_hlc().await?;
        let rev_snap = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: rev_ex.confidence,
            match_tier: rev_ex.match_tier,
            reasons_json: rev_ex.reasons_json.clone(),
            has_updates: rev_ex.has_updates,
            update_reasons_json: rev_ex.update_reasons_json.clone(),
            updated_at: state.now,
            hlc: rev_hlc.clone(),
        };
        Self::write_link_row_in_tx(tx.conn(), (&rev_pair.0, &rev_pair.1), None, &rev_snap).await?;
        state.existing_by_pair.insert(
            rev_pair,
            RebroadcastLink {
                status: LinkStatus::Rejected,
                updated_at: state.now,
                hlc: rev_hlc,
                ..rev_ex
            },
        );
        Ok(())
    }

    async fn materialize_auto_chain_in_tx(
        tx: &mut WriteTx<'_>,
        members: &[String],
        step_updates: &[bool],
        state: &mut AutoChainWriteState<'_>,
    ) -> DbResult<bool> {
        let m_len = members.len();
        let mut chain_changed = false;
        for lo in 0..m_len {
            for hi in (lo + 1)..m_len {
                let pair = (members[lo].clone(), members[hi].clone());
                let rev_pair = (pair.1.clone(), pair.0.clone());
                // Never override rejected or manual rows (checking BOTH directions
                // independently so an active `AutoMatch` forward row doesn't mask a
                // `Manual` reverse row).
                let forward_protected = state.existing_by_pair.get(&pair).is_some_and(|ex| {
                    ex.status == LinkStatus::Rejected || ex.origin == RebroadcastLinkOrigin::Manual
                });
                let reverse_protected = state.existing_by_pair.get(&rev_pair).is_some_and(|ex| {
                    (ex.status == LinkStatus::Linked && ex.origin == RebroadcastLinkOrigin::Manual)
                        || (ex.status == LinkStatus::Rejected
                            && state.rejected_undirected.contains(&pair))
                });
                if forward_protected || reverse_protected {
                    continue;
                }
                // Reject any stale reverse-direction active edge to prevent 2-cycles.
                Self::reject_stale_reverse_auto_link_in_tx(tx, rev_pair, state).await?;

                let direct = state.direct_auto_by_pair.get(&pair).copied();
                let cumulative_updates = step_updates[lo + 1..=hi].iter().any(|&u| u);
                let (confidence, match_tier, reasons_json, update_reasons_json) =
                    resolve_auto_pair_metadata(direct, state.existing_by_pair.get(&pair));

                if let Some(ex) = state.existing_by_pair.get(&pair)
                    && ex.status == LinkStatus::Linked
                    && ex.has_updates == cumulative_updates
                    && ex.reasons_json == reasons_json
                    && ex.update_reasons_json == update_reasons_json
                    && ex.match_tier == match_tier
                {
                    continue;
                }

                let next_hlc = tx.next_hlc().await?;
                let snap = RebroadcastLinkMergeSnapshot {
                    status: LinkStatus::Linked,
                    origin: RebroadcastLinkOrigin::AutoMatch,
                    confidence,
                    match_tier,
                    reasons_json,
                    has_updates: cumulative_updates,
                    update_reasons_json,
                    updated_at: state.now,
                    hlc: next_hlc.clone(),
                };
                let is_insert = !state.existing_by_pair.contains_key(&pair);
                Self::write_link_row_in_tx(
                    tx.conn(),
                    (&pair.0, &pair.1),
                    is_insert.then_some(state.now),
                    &snap,
                )
                .await?;
                if is_insert {
                    state.outcome.links_created += 1;
                    state.newly_linked_rebroadcast_pairs.push(pair.clone());
                } else {
                    state.outcome.links_updated += 1;
                }
                chain_changed = true;
                state.existing_by_pair.insert(
                    pair.clone(),
                    RebroadcastLink {
                        original_entry_id: pair.0,
                        rebroadcast_entry_id: pair.1,
                        status: snap.status,
                        origin: snap.origin,
                        confidence: snap.confidence,
                        match_tier: snap.match_tier,
                        reasons_json: snap.reasons_json,
                        has_updates: snap.has_updates,
                        update_reasons_json: snap.update_reasons_json,
                        created_at: state.now,
                        updated_at: state.now,
                        hlc: next_hlc,
                    },
                );
            }
        }
        Ok(chain_changed)
    }

    async fn persist_auto_scan_cues_in_tx(
        tx: &mut WriteTx<'_>,
        cues: &[AutoRebroadcastCueInput],
        linked_entry_ids: &HashSet<String>,
        meta_by_id: &HashMap<String, EntryChronoMeta>,
        now: UtcDateTime,
        outcome: &mut ApplyRebroadcastScanOutcome,
    ) -> DbResult<()> {
        if cues.is_empty() {
            return Ok(());
        }
        let cue_ids: Vec<String> = cues
            .iter()
            .map(|c| c.entry_id.trim().to_owned())
            .filter(|id| !id.is_empty() && !linked_entry_ids.contains(id))
            .collect();
        let existing_cues: HashMap<String, RebroadcastCue> = if cue_ids.is_empty() {
            HashMap::new()
        } else {
            fetch_chunked_by_ids::<RebroadcastCue, _>(
                tx.conn(),
                &cue_ids,
                "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                        original_air_hint, created_at, updated_at, hlc
                 FROM rebroadcast_cues
                 WHERE entry_id IN (",
                ")",
            )
            .await?
            .into_iter()
            .map(|c| (c.entry_id.clone(), c))
            .collect()
        };

        for cue in cues {
            let eid = cue.entry_id.trim();
            if eid.is_empty()
                || linked_entry_ids.contains(eid)
                || !meta_by_id.get(eid).is_some_and(|m| m.kind.is_reader_openable())
            {
                continue;
            }
            let ex = existing_cues.get(eid);
            if ex.is_some_and(|row| row.status == RebroadcastCueStatus::Rejected) {
                continue;
            }
            let cues_json = serde_json::to_string(&cue.cues)
                .map_or_else(|_| "[]".to_owned(), |s| sanitize_rebroadcast_reason_json(&s));
            let update_reasons_json = serde_json::to_string(&cue.update_reasons)
                .map_or_else(|_| "[]".to_owned(), |s| sanitize_rebroadcast_reason_json(&s));
            let air_hint = sanitize_original_air_hint(cue.original_air_hint.as_deref());
            if let Some(prev) = ex
                && prev.status == RebroadcastCueStatus::Detected
                && prev.cues_json == cues_json
                && prev.has_updates == cue.has_updates
                && prev.update_reasons_json == update_reasons_json
                && prev.original_air_hint == air_hint
            {
                continue;
            }
            let next_hlc = tx.next_hlc().await?;
            let snap = RebroadcastCueMergeSnapshot {
                status: RebroadcastCueStatus::Detected,
                cues_json,
                has_updates: cue.has_updates,
                update_reasons_json,
                original_air_hint: air_hint,
                updated_at: now,
                hlc: next_hlc,
            };
            Self::write_cue_row_in_tx(tx.conn(), eid, ex.is_none().then_some(now), &snap).await?;
            if ex.is_none() {
                outcome.cues_created += 1;
            }
        }
        Ok(())
    }

    /// Manually links two live reader-openable entries from the same feed as editions of a
    /// rebroadcast chain, chronologically ordered (`older -> newer`), materializing transitive
    /// closure with accurate adjacent-step `has_updates` up to [`MAX_REBROADCAST_CHAIN_SIZE`].
    #[allow(clippy::too_many_lines)]
    pub async fn link_entries_manual(
        &self,
        first_entry_id: &str,
        second_entry_id: &str,
        has_updates: bool,
    ) -> DbResult<RebroadcastLink> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let canon_first = CatalogRepo::follow_merged_id_in_tx(tx.conn(), first_entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{first_entry_id}'")))?;
        let canon_second = CatalogRepo::follow_merged_id_in_tx(tx.conn(), second_entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{second_entry_id}'")))?;
        if canon_first == canon_second {
            return Err(DbError::InvalidInput("Cannot link an entry to itself".to_owned()));
        }
        if !entries_share_feed_in_tx(tx.conn(), &canon_first, &canon_second).await? {
            return Err(DbError::InvalidInput(
                "Rebroadcast editions must belong to the same feed".to_owned(),
            ));
        }

        let seed = vec![canon_first.clone(), canon_second.clone()];
        let existing_rows = Self::load_incident_links_in_tx(tx.conn(), &seed).await?;
        let mut member_set: HashSet<String> = seed.into_iter().collect();
        for row in &existing_rows {
            if row.status == LinkStatus::Linked {
                member_set.insert(row.original_entry_id.clone());
                member_set.insert(row.rebroadcast_entry_id.clone());
            }
        }
        let member_vec: Vec<String> = member_set.iter().cloned().collect();
        if member_vec.len() > MAX_REBROADCAST_CHAIN_SIZE {
            return Err(DbError::InvalidInput(format!(
                "Rebroadcast chain cannot exceed {MAX_REBROADCAST_CHAIN_SIZE} editions"
            )));
        }

        let meta_by_id = Self::load_entry_chrono_meta_in_tx(tx.conn(), &member_vec).await?;
        let first_meta = meta_by_id
            .get(&canon_first)
            .ok_or_else(|| DbError::NotFound(format!("Entry '{first_entry_id}'")))?;
        let second_meta = meta_by_id
            .get(&canon_second)
            .ok_or_else(|| DbError::NotFound(format!("Entry '{second_entry_id}'")))?;
        if !first_meta.is_live_item || !second_meta.is_live_item {
            return Err(DbError::InvalidInput(
                "Only live reader items can be linked as rebroadcast editions".to_owned(),
            ));
        }
        if !first_meta.kind.is_reader_openable() || !second_meta.kind.is_reader_openable() {
            return Err(DbError::InvalidInput(
                "Only reader-openable entries can be linked as rebroadcast editions".to_owned(),
            ));
        }

        let (direct_orig, direct_reb) = order_directed_rebroadcast_pair(
            &canon_first,
            first_meta.effective_ts(),
            &canon_second,
            second_meta.effective_ts(),
        )
        .ok_or_else(|| DbError::InvalidInput("Cannot link identical entries".to_owned()))?;

        let all_existing = Self::load_incident_links_in_tx(tx.conn(), &member_vec).await?;
        let existing_by_pair: HashMap<(String, String), RebroadcastLink> = all_existing
            .into_iter()
            .map(|r| ((r.original_entry_id.clone(), r.rebroadcast_entry_id.clone()), r))
            .collect();

        let mut ordered: Vec<String> = meta_by_id.keys().cloned().collect();
        ordered.sort_by(|a, b| {
            let ta = meta_by_id[a].effective_ts();
            let tb = meta_by_id[b].effective_ts();
            ta.cmp(&tb).then_with(|| a.as_bytes().cmp(b.as_bytes()))
        });

        // Compute adjacent-step `has_updates` across `ordered`, respecting the new manual edge's
        // `has_updates` and existing adjacent edges so transitive closure is exact in 3+ chains.
        let direct_lo = ordered.iter().position(|id| id == &direct_orig).unwrap_or(0);
        let direct_hi = ordered.iter().position(|id| id == &direct_reb).unwrap_or(0);
        let mut step_updates = vec![false; ordered.len()];
        for hi in 1..ordered.len() {
            step_updates[hi] = if hi - 1 == direct_lo && hi == direct_hi {
                has_updates
            } else {
                existing_by_pair
                    .get(&(ordered[hi - 1].clone(), ordered[hi].clone()))
                    .is_some_and(|ex| ex.status == LinkStatus::Linked && ex.has_updates)
            };
        }
        if direct_lo + 1 < direct_hi
            && has_updates
            && !step_updates[direct_lo + 1..=direct_hi].iter().any(|&u| u)
        {
            step_updates[direct_hi] = true;
        }
        let explicit_unupdated_adj =
            (direct_lo + 1 == direct_hi && !has_updates).then_some(direct_hi);
        preserve_previously_adjacent_updates(
            &ordered,
            &existing_by_pair,
            &mut step_updates,
            explicit_unupdated_adj,
        );

        let mut primary_result: Option<RebroadcastLink> = None;
        for lo in 0..ordered.len() {
            for hi in (lo + 1)..ordered.len() {
                let pair = (ordered[lo].clone(), ordered[hi].clone());
                let rev_pair = (pair.1.clone(), pair.0.clone());
                let is_direct = pair.0 == direct_orig && pair.1 == direct_reb;
                let existing = existing_by_pair.get(&pair);
                let cumulative_updates = step_updates[lo + 1..=hi].iter().any(|&u| u);

                // Reject any reverse-direction active edge so 2-cycles can never form.
                if let Some(rev_ex) = existing_by_pair.get(&rev_pair)
                    && rev_ex.status == LinkStatus::Linked
                {
                    let rev_hlc = tx.next_hlc().await?;
                    let rev_snap = RebroadcastLinkMergeSnapshot {
                        status: LinkStatus::Rejected,
                        origin: RebroadcastLinkOrigin::Manual,
                        confidence: rev_ex.confidence,
                        match_tier: rev_ex.match_tier,
                        reasons_json: rev_ex.reasons_json.clone(),
                        has_updates: rev_ex.has_updates,
                        update_reasons_json: rev_ex.update_reasons_json.clone(),
                        updated_at: now,
                        hlc: rev_hlc,
                    };
                    Self::write_link_row_in_tx(
                        tx.conn(),
                        (&rev_pair.0, &rev_pair.1),
                        None,
                        &rev_snap,
                    )
                    .await?;
                }

                if !is_direct
                    && existing.is_some_and(|ex| {
                        ex.status == LinkStatus::Linked && ex.has_updates == cumulative_updates
                    })
                {
                    continue;
                }
                let next_hlc = tx.next_hlc().await?;
                let snap = RebroadcastLinkMergeSnapshot {
                    status: LinkStatus::Linked,
                    origin: RebroadcastLinkOrigin::Manual,
                    confidence: if is_direct {
                        Some(1.0)
                    } else {
                        existing.and_then(|ex| ex.confidence).or(Some(1.0))
                    },
                    match_tier: existing.and_then(|ex| ex.match_tier),
                    reasons_json: if is_direct {
                        r#"["manual"]"#.to_owned()
                    } else {
                        existing.map_or_else(
                            || r#"["transitive_chain"]"#.to_owned(),
                            |ex| ex.reasons_json.clone(),
                        )
                    },
                    has_updates: cumulative_updates,
                    update_reasons_json: existing
                        .map_or_else(|| "[]".to_owned(), |ex| ex.update_reasons_json.clone()),
                    updated_at: now,
                    hlc: next_hlc.clone(),
                };
                Self::write_link_row_in_tx(
                    tx.conn(),
                    (&pair.0, &pair.1),
                    existing.is_none().then_some(now),
                    &snap,
                )
                .await?;
                if is_direct {
                    primary_result = Some(RebroadcastLink {
                        original_entry_id: pair.0,
                        rebroadcast_entry_id: pair.1,
                        status: snap.status,
                        origin: snap.origin,
                        confidence: snap.confidence,
                        match_tier: snap.match_tier,
                        reasons_json: snap.reasons_json,
                        has_updates: snap.has_updates,
                        update_reasons_json: snap.update_reasons_json,
                        created_at: existing.map_or(now, |ex| ex.created_at),
                        updated_at: now,
                        hlc: next_hlc,
                    });
                }
            }
        }

        let mut swapped_latest_ids: HashSet<String> = HashSet::new();
        let _ = reconcile_chain_up_next_in_tx(
            &mut tx,
            &ordered,
            &step_updates,
            &meta_by_id,
            None,
            now,
            &mut swapped_latest_ids,
        )
        .await?;

        tx.commit().await?;
        primary_result.ok_or_else(|| DbError::NotFound("Rebroadcast link".to_owned()))
    }

    /// Marks all active `rebroadcast_links` incident to `entry_id` as `status = 'rejected'`
    /// (non-destructive unlink that prevents future automatic re-matching).
    pub async fn unlink_entry_from_chain(&self, entry_id: &str) -> DbResult<(String, usize)> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))?;

        let incident: Vec<RebroadcastLink> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE (original_entry_id = ? OR rebroadcast_entry_id = ?)
               AND status = 'linked'",
        )
        .bind(&canon)
        .bind(&canon)
        .fetch_all(tx.conn())
        .await?;

        let mut count = 0usize;
        for row in incident {
            let next_hlc = tx.next_hlc().await?;
            let snap = RebroadcastLinkMergeSnapshot {
                status: LinkStatus::Rejected,
                origin: RebroadcastLinkOrigin::Manual,
                confidence: row.confidence,
                match_tier: row.match_tier,
                reasons_json: row.reasons_json,
                has_updates: row.has_updates,
                update_reasons_json: row.update_reasons_json,
                updated_at: now,
                hlc: next_hlc,
            };
            Self::write_link_row_in_tx(
                tx.conn(),
                (&row.original_entry_id, &row.rebroadcast_entry_id),
                None,
                &snap,
            )
            .await?;
            count += 1;
        }

        // Also reject any stale detected standalone cue on `canon` so marking an entry as
        // "Not a rebroadcast" doesn't immediately fall back to a standalone rebroadcast badge.
        let active_cue: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ? AND status = 'detected'",
        )
        .bind(&canon)
        .fetch_optional(tx.conn())
        .await?;
        if let Some(cue) = active_cue {
            let cue_hlc = tx.next_hlc().await?;
            let cue_snap = RebroadcastCueMergeSnapshot {
                status: RebroadcastCueStatus::Rejected,
                cues_json: cue.cues_json,
                has_updates: cue.has_updates,
                update_reasons_json: cue.update_reasons_json,
                original_air_hint: cue.original_air_hint,
                updated_at: now,
                hlc: cue_hlc,
            };
            Self::write_cue_row_in_tx(tx.conn(), &canon, None, &cue_snap).await?;
        }

        tx.commit().await?;
        Ok((canon, count))
    }

    /// Detaches `second_id` from `first_id`'s active rebroadcast chain by marking all active
    /// edges between `second_id` and `first_id`'s component (in either direction) as
    /// `status = 'rejected'`, preserving transitive closure across remaining chain members.
    pub async fn unlink_pair(&self, first_id: &str, second_id: &str) -> DbResult<(String, bool)> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let canon_first = CatalogRepo::follow_merged_id_in_tx(tx.conn(), first_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{first_id}'")))?;
        let canon_second = CatalogRepo::follow_merged_id_in_tx(tx.conn(), second_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{second_id}'")))?;

        let direct_rows: Vec<RebroadcastLink> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE ((original_entry_id = ? AND rebroadcast_entry_id = ?)
                 OR (original_entry_id = ? AND rebroadcast_entry_id = ?))
               AND status = 'linked'",
        )
        .bind(&canon_first)
        .bind(&canon_second)
        .bind(&canon_second)
        .bind(&canon_first)
        .fetch_all(tx.conn())
        .await?;

        if direct_rows.is_empty() {
            return Ok((canon_first, false));
        }

        // Reject all active edges incident to `canon_second` so the remaining chain stays
        // transitively closed instead of leaving a broken triangle.
        let incident: Vec<RebroadcastLink> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE (original_entry_id = ? OR rebroadcast_entry_id = ?)
               AND status = 'linked'",
        )
        .bind(&canon_second)
        .bind(&canon_second)
        .fetch_all(tx.conn())
        .await?;

        for row in incident {
            let next_hlc = tx.next_hlc().await?;
            let snap = RebroadcastLinkMergeSnapshot {
                status: LinkStatus::Rejected,
                origin: RebroadcastLinkOrigin::Manual,
                confidence: row.confidence,
                match_tier: row.match_tier,
                reasons_json: row.reasons_json,
                has_updates: row.has_updates,
                update_reasons_json: row.update_reasons_json,
                updated_at: now,
                hlc: next_hlc,
            };
            Self::write_link_row_in_tx(
                tx.conn(),
                (&row.original_entry_id, &row.rebroadcast_entry_id),
                None,
                &snap,
            )
            .await?;
        }

        // Reject any stale detected standalone cue on `canon_second`, and on `canon_first` if
        // `canon_first` no longer belongs to any active rebroadcast chain after this unlink.
        Self::reject_active_cue_if_present_in_tx(&mut tx, &canon_second, now).await?;
        let first_remaining: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM rebroadcast_links
             WHERE (original_entry_id = ? OR rebroadcast_entry_id = ?)
               AND status = 'linked'
             LIMIT 1",
        )
        .bind(&canon_first)
        .bind(&canon_first)
        .fetch_optional(tx.conn())
        .await?;
        if first_remaining.is_none() {
            Self::reject_active_cue_if_present_in_tx(&mut tx, &canon_first, now).await?;
        }

        tx.commit().await?;
        Ok((canon_first, true))
    }

    async fn reject_active_cue_if_present_in_tx(
        tx: &mut WriteTx<'_>,
        entry_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let active_cue: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ? AND status = 'detected'",
        )
        .bind(entry_id)
        .fetch_optional(tx.conn())
        .await?;
        if let Some(cue) = active_cue {
            let cue_hlc = tx.next_hlc().await?;
            let cue_snap = RebroadcastCueMergeSnapshot {
                status: RebroadcastCueStatus::Rejected,
                cues_json: cue.cues_json,
                has_updates: cue.has_updates,
                update_reasons_json: cue.update_reasons_json,
                original_air_hint: cue.original_air_hint,
                updated_at: now,
                hlc: cue_hlc,
            };
            Self::write_cue_row_in_tx(tx.conn(), entry_id, None, &cue_snap).await?;
        }
        Ok(())
    }

    /// Dismisses a standalone self-declared rebroadcast cue (`status = 'rejected'`) so false
    /// standalone badges never reappear after future scans.
    pub async fn dismiss_standalone_cue(&self, entry_id: &str) -> DbResult<(String, bool)> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;
        let canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))?;

        let existing: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ?",
        )
        .bind(&canon)
        .fetch_optional(tx.conn())
        .await?;

        let Some(row) = existing else {
            return Ok((canon, false));
        };
        if row.status == RebroadcastCueStatus::Rejected {
            return Ok((canon, false));
        }

        let next_hlc = tx.next_hlc().await?;
        let snap = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Rejected,
            cues_json: row.cues_json,
            has_updates: row.has_updates,
            update_reasons_json: row.update_reasons_json,
            original_air_hint: row.original_air_hint,
            updated_at: now,
            hlc: next_hlc,
        };
        Self::write_cue_row_in_tx(tx.conn(), &canon, None, &snap).await?;
        tx.commit().await?;
        Ok((canon, true))
    }

    /// Loads the active (`status = 'detected'`) standalone rebroadcast cue for `entry_id`.
    pub async fn get_standalone_cue(&self, entry_id: &str) -> DbResult<Option<RebroadcastCue>> {
        let row: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ? AND status = 'detected'",
        )
        .bind(entry_id)
        .fetch_optional(self.pool)
        .await?;
        Ok(row)
    }

    /// Resolves `entry_id` through any `entries.merged_into_id` redirect chain.
    pub async fn resolve_canonical_entry_id(&self, entry_id: &str) -> DbResult<Option<String>> {
        let mut conn = self.pool.acquire().await?;
        Ok(CatalogRepo::follow_merged_id_in_tx(&mut conn, entry_id.trim()).await?)
    }

    /// Loads the complete chronologically ordered rebroadcast edition chain (`[oldest, ..., newest]`)
    /// containing `entry_id`, or `None` if `entry_id` has no live linked rebroadcast peers.
    pub async fn get_edition_chain(
        &self,
        entry_id: &str,
    ) -> DbResult<Option<RebroadcastChainView>> {
        let mut conn = self.pool.acquire().await?;
        let Some(canon_id) =
            CatalogRepo::follow_merged_id_in_tx(&mut conn, entry_id.trim()).await?
        else {
            return Ok(None);
        };
        // Bounded 2-hop BFS over active links so concurrent peer-sync chains stay connected
        // cleanly without risking unbounded traversal.
        let mut member_ids: HashSet<String> = HashSet::new();
        member_ids.insert(canon_id.clone());
        let mut frontier: Vec<String> = vec![canon_id.clone()];
        for _ in 0..2 {
            if frontier.is_empty() || member_ids.len() >= MAX_REBROADCAST_CHAIN_SIZE {
                break;
            }
            let hop_links = Self::load_incident_links_in_tx(&mut conn, &frontier).await?;
            let mut next_frontier: Vec<String> = Vec::new();
            for e in hop_links {
                if e.status != LinkStatus::Linked {
                    continue;
                }
                for endpoint in [e.original_entry_id, e.rebroadcast_entry_id] {
                    if member_ids.len() < MAX_REBROADCAST_CHAIN_SIZE
                        && member_ids.insert(endpoint.clone())
                    {
                        next_frontier.push(endpoint);
                    }
                }
            }
            frontier = next_frontier;
        }
        if member_ids.len() < 2 {
            return Ok(None);
        }
        let member_vec: Vec<String> = member_ids.into_iter().collect();

        // Load all active edges among chain members so adjacent edge metadata & updates are exact.
        let mut chain_edges_qb = QueryBuilder::<Sqlite>::new(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE status = 'linked'
               AND original_entry_id IN (",
        );
        push_bound_id_list(&mut chain_edges_qb, &member_vec);
        chain_edges_qb.push(") AND rebroadcast_entry_id IN (");
        push_bound_id_list(&mut chain_edges_qb, &member_vec);
        chain_edges_qb.push(")");
        let active_edges: Vec<RebroadcastLink> =
            chain_edges_qb.build_query_as::<RebroadcastLink>().fetch_all(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.id AS entry_id,
                    i.url,
                    i.title, ",
        );
        qb.push(CONTENT_HTML_VALUE_SQL)
            .push(" AS content_html, ")
            .push(ENTRY_DURATION_SUBQUERY_SQL_I)
            .push(
                " AS duration,
                    i.published_at,
                    i.created_at,
                    COALESCE(es.progress, 0.0) AS read_progress,
                    es.interaction_updated_at, ",
            )
            .push(IS_GROUP_CONSUMED_SQL_I)
            .push(
                " AS is_consumed
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.merged_into_id IS NULL AND ",
            )
            .push(IS_LIVE_ITEM_SQL)
            .push(" AND i.id IN (");
        push_bound_id_list(&mut qb, &member_vec);
        qb.push(")");

        let mut rows: Vec<RawEditionRow> =
            qb.build_query_as::<RawEditionRow>().fetch_all(&mut *conn).await?;
        if rows.len() < 2 {
            return Ok(None);
        }

        let live_id_set: HashSet<&str> = rows.iter().map(|r| r.entry_id.as_str()).collect();
        let active_edges: Vec<RebroadcastLink> = active_edges
            .into_iter()
            .filter(|e| {
                live_id_set.contains(e.original_entry_id.as_str())
                    && live_id_set.contains(e.rebroadcast_entry_id.as_str())
            })
            .collect();
        if active_edges.is_empty() {
            return Ok(None);
        }

        rows.sort_by(|a, b| {
            let ta = a.published_at.unwrap_or(a.created_at);
            let tb = b.published_at.unwrap_or(b.created_at);
            ta.cmp(&tb).then_with(|| a.entry_id.as_bytes().cmp(b.entry_id.as_bytes()))
        });

        let editions = build_edition_summaries(&rows, &active_edges);
        let canonical_latest_id = editions.last().map_or(canon_id, |e| e.entry_id.clone());

        Ok(Some(RebroadcastChainView { editions, canonical_latest_id, active_edges }))
    }

    /// Searches same-feed reader-openable entries not already in `entry_id`'s rebroadcast chain
    /// for manual "Link as Rebroadcast" selection.
    pub async fn search_rebroadcast_candidates(
        &self,
        entry_id: &str,
        query: Option<&str>,
        limit: usize,
    ) -> DbResult<Vec<LinkCandidateRow>> {
        let cap = i64::try_from(limit.clamp(1, 50)).unwrap_or(20);
        let mut conn = self.pool.acquire().await?;
        let canon = CatalogRepo::follow_merged_id_in_tx(&mut conn, entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))?;

        let feed_id: Option<String> = sqlx::query_scalar(
            "SELECT ce_f.collection_id
             FROM collection_entries ce_f
             JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
             WHERE ce_f.entry_id = ?
             ORDER BY ce_f.added_at ASC, ce_f.collection_id ASC
             LIMIT 1",
        )
        .bind(&canon)
        .fetch_optional(&mut *conn)
        .await?;
        let Some(feed_id) = feed_id else {
            return Ok(Vec::new());
        };

        let mut excluded: HashSet<String> = HashSet::new();
        excluded.insert(canon.clone());
        let linked_peers: Vec<(String, String)> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id
             FROM rebroadcast_links
             WHERE (original_entry_id = ? OR rebroadcast_entry_id = ?)
               AND status = 'linked'",
        )
        .bind(&canon)
        .bind(&canon)
        .fetch_all(&mut *conn)
        .await?;
        for (a, b) in linked_peers {
            excluded.insert(a);
            excluded.insert(b);
        }
        let excluded_vec: Vec<String> = excluded.into_iter().collect();

        let bounded_q: Option<String> = query
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().take(MAX_SEARCH_QUERY_CHARS).collect());

        let mut qb = QueryBuilder::<Sqlite>::new("");
        push_link_candidate_select(&mut qb);
        qb.push(
            " FROM collection_entries ce
             JOIN entries i ON i.id = ce.entry_id
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id ",
        )
        .push(ENTRY_PRIMARY_FEED_JOIN_SQL_I)
        .push(" WHERE ce.collection_id = ")
        .push_bind(feed_id)
        .push(
            " AND i.merged_into_id IS NULL
                  AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
                  AND ",
        )
        .push(IS_LIVE_ITEM_SQL)
        .push(" AND i.id NOT IN (");
        push_bound_id_list(&mut qb, &excluded_vec);
        qb.push(")");

        if let Some(q) = bounded_q {
            let like_pat = format!("%{}%", escape_like_literal(&q));
            qb.push(" AND (i.title LIKE ")
                .push_bind(like_pat.clone())
                .push(" ESCAPE '\\' OR COALESCE(i.summary, '') LIKE ")
                .push_bind(like_pat)
                .push(" ESCAPE '\\')");
        }

        qb.push(
            " ORDER BY COALESCE(
                strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.published_at), '')),
                strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.created_at), ''))
            ) DESC, i.id DESC
            LIMIT ",
        )
        .push_bind(cap);

        Ok(qb.build_query_as::<LinkCandidateRow>().fetch_all(&mut *conn).await?)
    }

    /// Returns true if any entry in `entry_ids` has a `'consumed'` diary log row.
    pub(crate) async fn any_entry_has_consumed_log_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> std::result::Result<bool, sqlx::Error> {
        if entry_ids.is_empty() {
            return Ok(false);
        }
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT 1 FROM consumption_log WHERE status = 'consumed' AND entry_id IN (",
        );
        push_bound_id_list(&mut qb, entry_ids);
        qb.push(") LIMIT 1");
        let found: Option<i64> = qb.build_query_scalar().fetch_optional(&mut *conn).await?;
        Ok(found.is_some())
    }

    async fn list_composed_rebroadcast_ids_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
        direct_query_sql: &'static str,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        let mut sources: Vec<String> = vec![entry_id.to_owned()];
        sources
            .extend(crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(conn, entry_id).await?);
        let mut base_ids: Vec<String> = Vec::new();
        for src in &sources {
            let rows: Vec<String> = sqlx::query_scalar(direct_query_sql)
                .bind(src)
                .bind(src)
                .fetch_all(&mut *conn)
                .await?;
            base_ids.extend(rows);
        }

        let mut all: Vec<String> = Vec::with_capacity(base_ids.len());
        let mut seen: HashSet<String> = HashSet::new();
        seen.insert(entry_id.to_owned());
        for bid in base_ids {
            if seen.insert(bid.clone()) {
                all.push(bid.clone());
            }
            for sim in crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(conn, &bid).await? {
                if seen.insert(sim.clone()) {
                    all.push(sim);
                }
            }
        }
        Ok(all)
    }

    /// Returns all live entry IDs **satisfied BY** consuming/dismissing `entry_id` (composed with
    /// 1-hop simulcasts on both sides: `S(entry_id) -> R_satisfied -> S`).
    pub(crate) async fn list_satisfied_rebroadcast_ids_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        Self::list_composed_rebroadcast_ids_in_tx(
            conn,
            entry_id,
            "SELECT e.id
             FROM rebroadcast_links rl
             JOIN entries e ON e.id = rl.original_entry_id
             WHERE rl.rebroadcast_entry_id = ?
               AND rl.status = 'linked'
               AND e.merged_into_id IS NULL
             UNION
             SELECT e.id
             FROM rebroadcast_links rl
             JOIN entries e ON e.id = rl.rebroadcast_entry_id
             WHERE rl.original_entry_id = ?
               AND rl.status = 'linked'
               AND rl.has_updates = 0
               AND e.merged_into_id IS NULL",
        )
        .await
    }

    /// Returns all live entry IDs that **satisfy** `entry_id` when they are consumed/dismissed
    /// (composed with 1-hop simulcasts on both sides: `S(entry_id) -> R_satisfying -> S`).
    pub(crate) async fn list_satisfying_rebroadcast_ids_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        Self::list_composed_rebroadcast_ids_in_tx(
            conn,
            entry_id,
            "SELECT e.id
             FROM rebroadcast_links rl
             JOIN entries e ON e.id = rl.rebroadcast_entry_id
             WHERE rl.original_entry_id = ?
               AND rl.status = 'linked'
               AND e.merged_into_id IS NULL
             UNION
             SELECT e.id
             FROM rebroadcast_links rl
             JOIN entries e ON e.id = rl.original_entry_id
             WHERE rl.rebroadcast_entry_id = ?
               AND rl.status = 'linked'
               AND rl.has_updates = 0
               AND e.merged_into_id IS NULL",
        )
        .await
    }

    /// Returns the most recently consumed live entry `(id, kind)` that satisfies `entry_id` via
    /// rebroadcast links (composed with 1-hop simulcasts), used by Reader ranking when `entry_id`
    /// inherits `is_consumed` from another edition.
    pub async fn find_consumed_satisfying_member(
        &self,
        entry_id: &str,
    ) -> DbResult<Option<(String, EntryKind)>> {
        let mut conn = self.pool.acquire().await?;
        let Some(canon) = CatalogRepo::follow_merged_id_in_tx(&mut conn, entry_id.trim()).await?
        else {
            return Ok(None);
        };
        let satisfying = Self::list_satisfying_rebroadcast_ids_in_tx(&mut conn, &canon).await?;
        if satisfying.is_empty() {
            return Ok(None);
        }
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.id, e.kind
             FROM consumption_log cl
             JOIN entries e ON e.id = cl.entry_id
             WHERE cl.status = 'consumed'
               AND e.merged_into_id IS NULL
               AND cl.entry_id IN (",
        );
        push_bound_id_list(&mut qb, &satisfying);
        qb.push(") ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, e.id ASC LIMIT 1");
        let row: Option<(String, EntryKind)> =
            qb.build_query_as().fetch_optional(&mut *conn).await?;
        Ok(row)
    }

    /// Chunked batch version of [`Self::list_satisfying_rebroadcast_ids_in_tx`] (`S -> R_sat -> S`)
    /// so `ItemRepo::restore_batch` avoids N+1 queries inside a `WriteTx`.
    pub(crate) async fn list_satisfying_rebroadcast_ids_batch_in_tx(
        conn: &mut SqliteConnection,
        entry_ids: &[String],
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        if entry_ids.is_empty() {
            return Ok(Vec::new());
        }
        let mut sources: HashSet<String> = entry_ids.iter().cloned().collect();
        let sim_a: Vec<String> = fetch_chunked_scalar_with_builder(conn, entry_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM entry_links el
                 JOIN entries e ON e.id = el.entry_b_id
                 WHERE el.status = 'linked' AND e.merged_into_id IS NULL AND el.entry_a_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        let sim_b: Vec<String> = fetch_chunked_scalar_with_builder(conn, entry_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM entry_links el
                 JOIN entries e ON e.id = el.entry_a_id
                 WHERE el.status = 'linked' AND e.merged_into_id IS NULL AND el.entry_b_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        sources.extend(sim_a);
        sources.extend(sim_b);
        let source_vec: Vec<String> = sources.into_iter().collect();

        let newer_sat: Vec<String> = fetch_chunked_scalar_with_builder(conn, &source_vec, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM rebroadcast_links rl
                 JOIN entries e ON e.id = rl.rebroadcast_entry_id
                 WHERE rl.status = 'linked' AND e.merged_into_id IS NULL AND rl.original_entry_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        let older_sat: Vec<String> = fetch_chunked_scalar_with_builder(conn, &source_vec, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM rebroadcast_links rl
                 JOIN entries e ON e.id = rl.original_entry_id
                 WHERE rl.status = 'linked' AND rl.has_updates = 0 AND e.merged_into_id IS NULL AND rl.rebroadcast_entry_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        let mut base_set: HashSet<String> =
            HashSet::with_capacity(newer_sat.len() + older_sat.len());
        base_set.extend(newer_sat);
        base_set.extend(older_sat);
        if base_set.is_empty() {
            return Ok(Vec::new());
        }
        let base_vec: Vec<String> = base_set.iter().cloned().collect();
        let expanded_a: Vec<String> = fetch_chunked_scalar_with_builder(conn, &base_vec, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM entry_links el
                 JOIN entries e ON e.id = el.entry_b_id
                 WHERE el.status = 'linked' AND e.merged_into_id IS NULL AND el.entry_a_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        let expanded_b: Vec<String> = fetch_chunked_scalar_with_builder(conn, &base_vec, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT DISTINCT e.id
                 FROM entry_links el
                 JOIN entries e ON e.id = el.entry_a_id
                 WHERE el.status = 'linked' AND e.merged_into_id IS NULL AND el.entry_b_id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;
        base_set.extend(expanded_a);
        base_set.extend(expanded_b);
        for req in entry_ids {
            base_set.remove(req);
        }
        Ok(base_set.into_iter().collect())
    }

    /// Rewrites `rebroadcast_links` and `rebroadcast_cues` referencing `dup_resolved` onto
    /// `canon_resolved` during duplicate-entry merge, resolving collisions via CRDT LWW merge.
    pub(crate) async fn rewrite_rebroadcast_rows_for_merged_entry_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        Self::rewrite_rebroadcast_links_for_merged_entry_in_tx(
            tx,
            dup_resolved,
            canon_resolved,
            now,
        )
        .await?;
        Self::rewrite_rebroadcast_cue_for_merged_entry_in_tx(tx, dup_resolved, canon_resolved, now)
            .await
    }

    async fn rewrite_rebroadcast_links_for_merged_entry_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let rows: Vec<RebroadcastLink> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE original_entry_id = ? OR rebroadcast_entry_id = ?
             ORDER BY original_entry_id ASC, rebroadcast_entry_id ASC",
        )
        .bind(dup_resolved)
        .bind(dup_resolved)
        .fetch_all(tx.conn())
        .await?;
        if rows.is_empty() {
            return Ok(());
        }

        sqlx::query(
            "DELETE FROM rebroadcast_links
             WHERE original_entry_id = ? OR rebroadcast_entry_id = ?",
        )
        .bind(dup_resolved)
        .bind(dup_resolved)
        .execute(tx.conn())
        .await?;

        let mut had_active_link = false;
        for row in rows {
            let new_orig = if row.original_entry_id == dup_resolved {
                canon_resolved
            } else {
                row.original_entry_id.as_str()
            };
            let new_reb = if row.rebroadcast_entry_id == dup_resolved {
                canon_resolved
            } else {
                row.rebroadcast_entry_id.as_str()
            };
            if new_orig == new_reb {
                continue;
            }
            let effective_hlc =
                if row.hlc.trim().is_empty() { tx.next_hlc().await? } else { row.hlc };
            let inc = RebroadcastLinkMergeSnapshot {
                status: row.status,
                origin: row.origin,
                confidence: row.confidence,
                match_tier: row.match_tier,
                reasons_json: row.reasons_json,
                has_updates: row.has_updates,
                update_reasons_json: row.update_reasons_json,
                updated_at: row.updated_at,
                hlc: effective_hlc,
            };
            let existing: Option<RebroadcastLink> = sqlx::query_as(
                "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                        match_tier, reasons_json, has_updates, update_reasons_json,
                        created_at, updated_at, hlc
                 FROM rebroadcast_links
                 WHERE original_entry_id = ? AND rebroadcast_entry_id = ?",
            )
            .bind(new_orig)
            .bind(new_reb)
            .fetch_optional(tx.conn())
            .await?;
            let ex_snap = existing.as_ref().map(|ex| RebroadcastLinkMergeSnapshot {
                status: ex.status,
                origin: ex.origin,
                confidence: ex.confidence,
                match_tier: ex.match_tier,
                reasons_json: ex.reasons_json.clone(),
                has_updates: ex.has_updates,
                update_reasons_json: ex.update_reasons_json.clone(),
                updated_at: ex.updated_at,
                hlc: ex.hlc.clone(),
            });
            let merged = resolve_merged_rebroadcast_link(ex_snap.as_ref(), &inc, now, true);
            if existing.is_none() || merged.changed {
                Self::write_link_row_in_tx(
                    tx.conn(),
                    (new_orig, new_reb),
                    existing.is_none().then_some(row.created_at),
                    &merged.state,
                )
                .await?;
            }
            if merged.state.status == LinkStatus::Linked {
                had_active_link = true;
                Self::resolve_reverse_link_after_merge_in_tx(
                    tx.conn(),
                    new_orig,
                    new_reb,
                    &merged.state,
                )
                .await?;
            }
        }
        if had_active_link {
            Self::reclose_component_after_merge_in_tx(tx, canon_resolved, now).await?;
        }
        Ok(())
    }

    async fn reclose_component_after_merge_in_tx(
        tx: &mut WriteTx<'_>,
        seed_id: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let mut members: HashSet<String> = HashSet::new();
        members.insert(seed_id.to_owned());
        let mut frontier: Vec<String> = vec![seed_id.to_owned()];
        for _ in 0..2 {
            if frontier.is_empty() || members.len() >= MAX_REBROADCAST_CHAIN_SIZE {
                break;
            }
            let links = Self::load_incident_links_in_tx(tx.conn(), &frontier).await?;
            let mut next: Vec<String> = Vec::new();
            for row in links {
                if row.status != LinkStatus::Linked {
                    continue;
                }
                for ep in [row.original_entry_id, row.rebroadcast_entry_id] {
                    if members.len() < MAX_REBROADCAST_CHAIN_SIZE && members.insert(ep.clone()) {
                        next.push(ep);
                    }
                }
            }
            frontier = next;
        }
        if members.len() < 3 {
            return Ok(());
        }
        let member_vec: Vec<String> = members.into_iter().collect();
        let meta_by_id = Self::load_entry_chrono_meta_in_tx(tx.conn(), &member_vec).await?;
        let mut ordered: Vec<String> = meta_by_id.keys().cloned().collect();
        if ordered.len() < 3 {
            return Ok(());
        }
        ordered.sort_by(|a, b| {
            meta_by_id[a]
                .effective_ts()
                .cmp(&meta_by_id[b].effective_ts())
                .then_with(|| a.as_bytes().cmp(b.as_bytes()))
        });
        let all_links = Self::load_incident_links_in_tx(tx.conn(), &ordered).await?;
        let existing_by_pair: HashMap<(String, String), RebroadcastLink> = all_links
            .into_iter()
            .map(|r| ((r.original_entry_id.clone(), r.rebroadcast_entry_id.clone()), r))
            .collect();
        let rejected_undirected = build_user_rejected_undirected_pairs(&existing_by_pair);

        let mut step_updates = vec![false; ordered.len()];
        for hi in 1..ordered.len() {
            step_updates[hi] = existing_by_pair
                .get(&(ordered[hi - 1].clone(), ordered[hi].clone()))
                .is_some_and(|ex| ex.status == LinkStatus::Linked && ex.has_updates);
        }
        preserve_previously_adjacent_updates(&ordered, &existing_by_pair, &mut step_updates, None);

        for lo in 0..ordered.len() {
            for hi in (lo + 1)..ordered.len() {
                let pair = (ordered[lo].clone(), ordered[hi].clone());
                if existing_by_pair.get(&pair).is_some_and(|ex| ex.status == LinkStatus::Linked)
                    || rejected_undirected.contains(&pair)
                {
                    continue;
                }
                let rev_pair = (pair.1.clone(), pair.0.clone());
                if existing_by_pair.get(&rev_pair).is_some_and(|ex| ex.status == LinkStatus::Linked)
                {
                    continue;
                }
                let cumulative_updates = step_updates[lo + 1..=hi].iter().any(|&u| u);
                let next_hlc = tx.next_hlc().await?;
                let snap = RebroadcastLinkMergeSnapshot {
                    status: LinkStatus::Linked,
                    origin: RebroadcastLinkOrigin::AutoMatch,
                    confidence: Some(0.90),
                    match_tier: Some(RebroadcastTier::TitleAndStructure),
                    reasons_json: r#"["transitive_chain"]"#.to_owned(),
                    has_updates: cumulative_updates,
                    update_reasons_json: "[]".to_owned(),
                    updated_at: now,
                    hlc: next_hlc,
                };
                Self::write_link_row_in_tx(
                    tx.conn(),
                    (&pair.0, &pair.1),
                    (!existing_by_pair.contains_key(&pair)).then_some(now),
                    &snap,
                )
                .await?;
            }
        }
        Ok(())
    }

    async fn resolve_reverse_link_after_merge_in_tx(
        conn: &mut SqliteConnection,
        new_orig: &str,
        new_reb: &str,
        fwd_state: &RebroadcastLinkMergeSnapshot,
    ) -> std::result::Result<(), sqlx::Error> {
        let reverse: Option<RebroadcastLink> = sqlx::query_as(
            "SELECT original_entry_id, rebroadcast_entry_id, status, origin, confidence,
                    match_tier, reasons_json, has_updates, update_reasons_json,
                    created_at, updated_at, hlc
             FROM rebroadcast_links
             WHERE original_entry_id = ? AND rebroadcast_entry_id = ? AND status = 'linked'",
        )
        .bind(new_reb)
        .bind(new_orig)
        .fetch_optional(&mut *conn)
        .await?;
        let Some(rev) = reverse else {
            return Ok(());
        };
        let keep_fwd = is_forward_rebroadcast_cycle_winner(
            &fwd_state.hlc,
            new_orig,
            new_reb,
            &rev.hlc,
            new_reb,
            new_orig,
        );
        let (lose_orig, lose_reb, lose_snap) = if keep_fwd {
            (
                new_reb,
                new_orig,
                RebroadcastLinkMergeSnapshot {
                    status: LinkStatus::Rejected,
                    origin: rev.origin,
                    confidence: rev.confidence,
                    match_tier: rev.match_tier,
                    reasons_json: rev.reasons_json,
                    has_updates: rev.has_updates,
                    update_reasons_json: rev.update_reasons_json,
                    updated_at: fwd_state.updated_at.max(rev.updated_at),
                    hlc: fwd_state.hlc.clone(),
                },
            )
        } else {
            (
                new_orig,
                new_reb,
                RebroadcastLinkMergeSnapshot {
                    status: LinkStatus::Rejected,
                    updated_at: fwd_state.updated_at.max(rev.updated_at),
                    hlc: rev.hlc,
                    ..fwd_state.clone()
                },
            )
        };
        Self::write_link_row_in_tx(conn, (lose_orig, lose_reb), None, &lose_snap).await
    }

    async fn rewrite_rebroadcast_cue_for_merged_entry_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let dup_cue: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ?",
        )
        .bind(dup_resolved)
        .fetch_optional(tx.conn())
        .await?;
        let Some(cue) = dup_cue else {
            return Ok(());
        };
        sqlx::query("DELETE FROM rebroadcast_cues WHERE entry_id = ?")
            .bind(dup_resolved)
            .execute(tx.conn())
            .await?;
        let existing: Option<RebroadcastCue> = sqlx::query_as(
            "SELECT entry_id, status, cues_json, has_updates, update_reasons_json,
                    original_air_hint, created_at, updated_at, hlc
             FROM rebroadcast_cues
             WHERE entry_id = ?",
        )
        .bind(canon_resolved)
        .fetch_optional(tx.conn())
        .await?;
        let effective_cue_hlc =
            if cue.hlc.trim().is_empty() { tx.next_hlc().await? } else { cue.hlc };
        let inc = RebroadcastCueMergeSnapshot {
            status: cue.status,
            cues_json: cue.cues_json,
            has_updates: cue.has_updates,
            update_reasons_json: cue.update_reasons_json,
            original_air_hint: cue.original_air_hint,
            updated_at: cue.updated_at,
            hlc: effective_cue_hlc,
        };
        let ex_snap = existing.as_ref().map(|ex| RebroadcastCueMergeSnapshot {
            status: ex.status,
            cues_json: ex.cues_json.clone(),
            has_updates: ex.has_updates,
            update_reasons_json: ex.update_reasons_json.clone(),
            original_air_hint: ex.original_air_hint.clone(),
            updated_at: ex.updated_at,
            hlc: ex.hlc.clone(),
        });
        let merged = resolve_merged_rebroadcast_cue(ex_snap.as_ref(), &inc, now, true);
        if existing.is_none() || merged.changed {
            Self::write_cue_row_in_tx(
                tx.conn(),
                canon_resolved,
                existing.is_none().then_some(cue.created_at),
                &merged.state,
            )
            .await?;
        }
        Ok(())
    }
}

fn build_user_rejected_undirected_pairs(
    existing_by_pair: &HashMap<(String, String), RebroadcastLink>,
) -> HashSet<(String, String)> {
    let mut rejected = HashSet::new();
    for ((a, b), row) in existing_by_pair {
        if row.status != LinkStatus::Rejected {
            continue;
        }
        let rev_active = existing_by_pair
            .get(&(b.clone(), a.clone()))
            .is_some_and(|r| r.status == LinkStatus::Linked);
        if !rev_active {
            rejected.insert((a.clone(), b.clone()));
            rejected.insert((b.clone(), a.clone()));
        }
    }
    rejected
}

const fn find_uf_root(parent: &mut [usize], mut x: usize) -> usize {
    while parent[x] != x {
        parent[x] = parent[parent[x]];
        x = parent[x];
    }
    x
}

fn union_rebroadcast_nodes(
    a: &str,
    b: &str,
    node_idx: &HashMap<&str, usize>,
    parent: &mut [usize],
    comp_members: &mut [Vec<usize>],
) {
    let (Some(&ia), Some(&ib)) = (node_idx.get(a), node_idx.get(b)) else {
        return;
    };
    let ra = find_uf_root(parent, ia);
    let rb = find_uf_root(parent, ib);
    if ra == rb {
        return;
    }
    let (keep, merge) = if ra < rb { (ra, rb) } else { (rb, ra) };
    parent[merge] = keep;
    let moved = std::mem::take(&mut comp_members[merge]);
    comp_members[keep].extend(moved);
}

fn can_union_without_rejected_cross_pair(
    a: &str,
    b: &str,
    node_idx: &HashMap<&str, usize>,
    parent: &mut [usize],
    comp_members: &[Vec<usize>],
    node_list: &[String],
    rejected_undirected: &HashSet<(String, String)>,
) -> bool {
    let (Some(&ia), Some(&ib)) = (node_idx.get(a), node_idx.get(b)) else {
        return false;
    };
    let ra = find_uf_root(parent, ia);
    let rb = find_uf_root(parent, ib);
    if ra == rb {
        return true;
    }
    for &x in &comp_members[ra] {
        for &y in &comp_members[rb] {
            if rejected_undirected.contains(&(node_list[x].clone(), node_list[y].clone())) {
                return false;
            }
        }
    }
    true
}

struct AutoChainWriteState<'a> {
    existing_by_pair: HashMap<(String, String), RebroadcastLink>,
    rejected_undirected: HashSet<(String, String)>,
    direct_auto_by_pair: BTreeMap<(String, String), &'a AutoRebroadcastEdgeInput>,
    now: UtcDateTime,
    outcome: ApplyRebroadcastScanOutcome,
    newly_linked_rebroadcast_pairs: Vec<(String, String)>,
}

/// Filters incoming auto-detected edges against live reader-openable entries and user-rejected
/// undirected pairs, canonically ordering each pair by chronological timestamp.
fn filter_incoming_auto_edges<'a>(
    edges: &'a [AutoRebroadcastEdgeInput],
    meta_by_id: &HashMap<String, EntryChronoMeta>,
    rejected_undirected: &HashSet<(String, String)>,
) -> BTreeMap<(String, String), &'a AutoRebroadcastEdgeInput> {
    let mut direct_auto_by_pair: BTreeMap<(String, String), &'a AutoRebroadcastEdgeInput> =
        BTreeMap::new();
    for edge in edges {
        let Some((orig, reb)) = canonical_directed_rebroadcast_pair(
            &edge.original_entry_id,
            &edge.rebroadcast_entry_id,
        ) else {
            continue;
        };
        let (Some(m_orig), Some(m_reb)) = (meta_by_id.get(&orig), meta_by_id.get(&reb)) else {
            continue;
        };
        if !m_orig.is_live_item
            || !m_reb.is_live_item
            || !m_orig.kind.is_reader_openable()
            || !m_reb.kind.is_reader_openable()
        {
            continue;
        }
        let Some((ord_orig, ord_reb)) = order_directed_rebroadcast_pair(
            &orig,
            m_orig.effective_ts(),
            &reb,
            m_reb.effective_ts(),
        ) else {
            continue;
        };
        if rejected_undirected.contains(&(ord_orig.clone(), ord_reb.clone())) {
            continue;
        }
        direct_auto_by_pair.insert((ord_orig, ord_reb), edge);
    }
    direct_auto_by_pair
}

/// Runs union-find over active existing edges + accepted incoming auto edges, refusing to merge
/// components across any user-rejected pair so partial cliques cannot form, and removes any
/// rejected bridge edges from `direct_auto_by_pair`.
fn build_auto_scan_components(
    existing_by_pair: &HashMap<(String, String), RebroadcastLink>,
    meta_by_id: &HashMap<String, EntryChronoMeta>,
    rejected_undirected: &HashSet<(String, String)>,
    direct_auto_by_pair: &mut BTreeMap<(String, String), &AutoRebroadcastEdgeInput>,
) -> Vec<Vec<String>> {
    let mut node_list: Vec<String> = meta_by_id.keys().cloned().collect();
    node_list.sort();
    let node_idx: HashMap<&str, usize> =
        node_list.iter().enumerate().map(|(i, id)| (id.as_str(), i)).collect();
    let mut parent: Vec<usize> = (0..node_list.len()).collect();
    let mut comp_members: Vec<Vec<usize>> = (0..node_list.len()).map(|i| vec![i]).collect();

    for ((a, b), row) in existing_by_pair {
        if row.status == LinkStatus::Linked {
            union_rebroadcast_nodes(a, b, &node_idx, &mut parent, &mut comp_members);
        }
    }
    let mut sorted_auto_pairs: Vec<(String, String)> =
        direct_auto_by_pair.keys().cloned().collect();
    sorted_auto_pairs.sort_by(|(a1, b1), (a2, b2)| {
        let c1 = direct_auto_by_pair.get(&(a1.clone(), b1.clone())).map_or(0.0, |e| e.confidence);
        let c2 = direct_auto_by_pair.get(&(a2.clone(), b2.clone())).map_or(0.0, |e| e.confidence);
        c2.total_cmp(&c1)
            .then_with(|| meta_by_id[a1].effective_ts().cmp(&meta_by_id[a2].effective_ts()))
            .then_with(|| meta_by_id[b1].effective_ts().cmp(&meta_by_id[b2].effective_ts()))
            .then_with(|| a1.as_bytes().cmp(a2.as_bytes()))
            .then_with(|| b1.as_bytes().cmp(b2.as_bytes()))
    });
    let mut rejected_bridge_pairs: Vec<(String, String)> = Vec::new();
    for (a, b) in &sorted_auto_pairs {
        if can_union_without_rejected_cross_pair(
            a,
            b,
            &node_idx,
            &mut parent,
            &comp_members,
            &node_list,
            rejected_undirected,
        ) {
            union_rebroadcast_nodes(a, b, &node_idx, &mut parent, &mut comp_members);
        } else {
            rejected_bridge_pairs.push((a.clone(), b.clone()));
        }
    }
    for pair in rejected_bridge_pairs {
        direct_auto_by_pair.remove(&pair);
    }

    let mut components: BTreeMap<usize, Vec<String>> = BTreeMap::new();
    for (i, id) in node_list.iter().enumerate() {
        let r = find_uf_root(&mut parent, i);
        components.entry(r).or_default().push(id.clone());
    }
    components.into_values().collect()
}

/// Computes adjacent-step `has_updates` flags for an auto-scanned edition chain:
/// - Active `Manual` rows are authoritative (auto-scan never overrides them).
/// - Fresh `direct_auto_by_pair` adjacent edges govern `AutoMatch` steps (no sticky one-way
///   ratchet when an earlier scan over-flagged `has_updates = true`).
/// - Unscanned adjacent steps keep their existing active `has_updates`.
fn compute_auto_chain_step_updates(
    members: &[String],
    existing_by_pair: &HashMap<(String, String), RebroadcastLink>,
    direct_auto_by_pair: &BTreeMap<(String, String), &AutoRebroadcastEdgeInput>,
) -> Vec<bool> {
    let m_len = members.len();
    let mut step_updates = vec![false; m_len];
    let mut step_is_manual = vec![false; m_len];
    for hi in 1..m_len {
        let adj_pair = (members[hi - 1].clone(), members[hi].clone());
        if let Some(ex) = existing_by_pair.get(&adj_pair)
            && ex.status == LinkStatus::Linked
            && ex.origin == RebroadcastLinkOrigin::Manual
        {
            step_updates[hi] = ex.has_updates;
            step_is_manual[hi] = true;
        } else if let Some(d) = direct_auto_by_pair.get(&adj_pair) {
            step_updates[hi] = d.has_updates;
        } else if let Some(ex) = existing_by_pair.get(&adj_pair)
            && ex.status == LinkStatus::Linked
        {
            step_updates[hi] = ex.has_updates;
        }
    }
    // If a direct non-adjacent auto match reported updates and no intervening adjacent
    // step already accounts for it (and the span is not entirely manual), attribute the
    // update to the newest non-manual step in `(lo..=hi)`.
    for hi in 2..m_len {
        for lo in 0..(hi - 1) {
            let pair = (members[lo].clone(), members[hi].clone());
            if direct_auto_by_pair.get(&pair).is_some_and(|e| e.has_updates)
                && !step_updates[lo + 1..=hi].iter().any(|&u| u)
                && let Some(target_step) = ((lo + 1)..=hi).rev().find(|&s| !step_is_manual[s])
            {
                step_updates[target_step] = true;
            }
        }
    }
    // Preserve `has_updates = true` on previously-adjacent existing edges when a new
    // intermediate edition is inserted between `lo` and `hi` on rescan/backfill.
    preserve_previously_adjacent_updates(members, existing_by_pair, &mut step_updates, None);
    step_updates
}

fn resolve_auto_pair_metadata(
    direct: Option<&AutoRebroadcastEdgeInput>,
    existing: Option<&RebroadcastLink>,
) -> (Option<f64>, Option<RebroadcastTier>, String, String) {
    direct.map_or_else(
        || {
            existing.map_or_else(
                || {
                    (
                        Some(0.90),
                        Some(RebroadcastTier::TitleAndStructure),
                        r#"["transitive_chain"]"#.to_owned(),
                        "[]".to_owned(),
                    )
                },
                |ex| {
                    (
                        ex.confidence,
                        ex.match_tier,
                        ex.reasons_json.clone(),
                        ex.update_reasons_json.clone(),
                    )
                },
            )
        },
        |d| {
            let r_json = serde_json::to_string(&d.reasons)
                .map_or_else(|_| "[]".to_owned(), |s| sanitize_rebroadcast_reason_json(&s));
            let u_json = serde_json::to_string(&d.update_reasons)
                .map_or_else(|_| "[]".to_owned(), |s| sanitize_rebroadcast_reason_json(&s));
            (sanitize_link_confidence(Some(d.confidence)), Some(d.match_tier), r_json, u_json)
        },
    )
}

async fn reconcile_scan_up_next_in_tx(
    tx: &mut WriteTx<'_>,
    touched_chains: &[(Vec<String>, Vec<bool>)],
    newly_linked_rebroadcast_pairs: &[(String, String)],
    meta_by_id: &HashMap<String, EntryChronoMeta>,
    newly_polled_ids: Option<&HashSet<String>>,
    now: UtcDateTime,
    outcome: &mut ApplyRebroadcastScanOutcome,
) -> std::result::Result<(), sqlx::Error> {
    // Audio Up Next maintenance:
    // Reconcile each touched edition chain (in-place swap only for genuinely unhandled older
    // editions not superseded by an intermediate consumed/dismissed edition; prune superseded
    // older editions and auto-queued rebroadcasts of handled originals).
    let mut swapped_latest_ids: HashSet<String> = HashSet::new();
    for (chain, step_updates) in touched_chains {
        let (swapped, pruned) = reconcile_chain_up_next_in_tx(
            tx,
            chain,
            step_updates,
            meta_by_id,
            newly_polled_ids,
            now,
            &mut swapped_latest_ids,
        )
        .await?;
        outcome.queue_swapped += swapped;
        outcome.queue_pruned += pruned;
    }

    // Belt-and-suspenders post-poll prune for any newly linked rebroadcast matching an already
    // consumed/dismissed original that wasn't part of a valid unread swap.
    if let Some(polled) = newly_polled_ids {
        let mut to_prune: HashSet<String> = HashSet::new();
        for (orig_id, reb_id) in newly_linked_rebroadcast_pairs {
            if !polled.contains(reb_id) || swapped_latest_ids.contains(reb_id) {
                continue;
            }
            if let Some(orig_meta) = meta_by_id.get(orig_id)
                && (orig_meta.is_simulcast_consumed || orig_meta.is_simulcast_dismissed)
            {
                to_prune.insert(reb_id.clone());
            }
        }
        for reb_id in to_prune {
            if remove_entry_from_audio_queue_in_tx(tx, &reb_id, now).await? {
                outcome.queue_pruned += 1;
            }
        }
    }
    Ok(())
}

/// Preserves `has_updates = true` for existing linked edges `(ordered[lo], ordered[hi])` that
/// were previously adjacent (no intermediate `mid` already linked to `ordered[lo]` in
/// `existing_by_pair`) when a brand-new intermediate edition is inserted between `lo` and `hi`.
fn preserve_previously_adjacent_updates(
    ordered: &[String],
    existing_by_pair: &HashMap<(String, String), RebroadcastLink>,
    step_updates: &mut [bool],
    explicit_unupdated_adj_hi: Option<usize>,
) {
    let n = ordered.len();
    for hi in 2..n {
        for lo in 0..(hi - 1) {
            let pair = (ordered[lo].clone(), ordered[hi].clone());
            let prev_updated = existing_by_pair
                .get(&pair)
                .is_some_and(|ex| ex.status == LinkStatus::Linked && ex.has_updates);
            if !prev_updated || step_updates[lo + 1..=hi].iter().any(|&u| u) {
                continue;
            }
            let had_linked_intermediate = ((lo + 1)..hi).any(|mid| {
                existing_by_pair
                    .get(&(ordered[lo].clone(), ordered[mid].clone()))
                    .is_some_and(|ex| ex.status == LinkStatus::Linked)
            });
            if !had_linked_intermediate {
                let target_step = if explicit_unupdated_adj_hi == Some(hi) { lo + 1 } else { hi };
                step_updates[target_step] = true;
            }
        }
    }
}

async fn entries_share_feed_in_tx(
    conn: &mut SqliteConnection,
    first_id: &str,
    second_id: &str,
) -> std::result::Result<bool, sqlx::Error> {
    let found: Option<i64> = sqlx::query_scalar(
        "SELECT 1
         FROM collection_entries ce1
         JOIN collection_entries ce2 ON ce2.collection_id = ce1.collection_id
         JOIN feed_sources fs ON fs.collection_id = ce1.collection_id
         WHERE ce1.entry_id = ? AND ce2.entry_id = ?
         LIMIT 1",
    )
    .bind(first_id)
    .bind(second_id)
    .fetch_optional(&mut *conn)
    .await?;
    Ok(found.is_some())
}

async fn reconcile_chain_up_next_in_tx(
    tx: &mut WriteTx<'_>,
    chain: &[String],
    step_updates: &[bool],
    meta_by_id: &HashMap<String, EntryChronoMeta>,
    newly_polled_ids: Option<&HashSet<String>>,
    now: UtcDateTime,
    swapped_latest_ids: &mut HashSet<String>,
) -> std::result::Result<(usize, usize), sqlx::Error> {
    let Some(latest_id) = chain.last() else {
        return Ok((0, 0));
    };
    let Some(latest_meta) = meta_by_id.get(latest_id) else {
        return Ok((0, 0));
    };
    let mut swapped_count = 0usize;
    let mut pruned_count = 0usize;

    let is_handled = |idx: usize| -> bool {
        meta_by_id
            .get(&chain[idx])
            .is_some_and(|m| m.is_simulcast_consumed || m.is_simulcast_dismissed)
    };
    let latest_idx = chain.len() - 1;
    let latest_handled = is_handled(latest_idx);
    let newest_handled_older = (0..latest_idx).rev().find(|&i| is_handled(i));

    // If the latest edition itself is already consumed/dismissed, prune all older editions.
    if latest_handled {
        for old_id in &chain[..latest_idx] {
            if remove_entry_from_audio_queue_in_tx(tx, old_id, now).await? {
                pruned_count += 1;
            }
        }
        return Ok((swapped_count, pruned_count));
    }

    // Check whether the latest edition is satisfied by a handled earlier edition (no updates since)
    // OR newly polled on a feed where an earlier edition was already handled (updated rebroadcasts
    // surface in Inbox only, never auto-queuing into Up Next).
    let updates_since_handled = newest_handled_older
        .is_some_and(|h_idx| step_updates[h_idx + 1..=latest_idx].iter().any(|&u| u));
    let latest_satisfied_by_earlier = newest_handled_older.is_some() && !updates_since_handled;
    let latest_newly_polled_after_handled = newest_handled_older.is_some()
        && newly_polled_ids.is_some_and(|polled| polled.contains(latest_id));

    // Only older editions strictly NEWER than the newest handled earlier edition (and with an
    // update separating them from that handled edition) are genuinely unhandled and eligible to
    // swap in-place into `latest_id`.
    let swap_floor_idx = newest_handled_older.map_or(0, |h_idx| h_idx + 1);
    let is_playable =
        |idx: usize| -> bool { meta_by_id.get(&chain[idx]).is_some_and(|m| m.is_playable) };
    let is_unhandled_edition = |idx: usize| -> bool {
        idx >= swap_floor_idx
            && !is_handled(idx)
            && !latest_satisfied_by_earlier
            && newest_handled_older
                .is_none_or(|h_idx| step_updates[h_idx + 1..=idx].iter().any(|&u| u))
    };

    // Select the newest *playable* unhandled edition as the Up Next swap target. If the canonical
    // latest edition has no playable enclosure, preserve (or swap into) the newest playable
    // unhandled edition instead of deleting a queued playable episode.
    let swap_target_idx = if latest_satisfied_by_earlier {
        None
    } else if latest_meta.is_playable {
        Some(latest_idx)
    } else {
        (swap_floor_idx..latest_idx)
            .rev()
            .find(|&idx| is_unhandled_edition(idx) && is_playable(idx))
    };

    let mut swapped_this_chain = false;
    for idx in (0..latest_idx).rev() {
        let old_id = &chain[idx];
        if swap_target_idx == Some(idx) {
            // This edition IS the newest playable unhandled edition in the chain; keep it in Up Next.
            continue;
        }
        let eligible_for_swap =
            is_unhandled_edition(idx) && swap_target_idx.is_some_and(|target_idx| idx < target_idx);

        if eligible_for_swap
            && !swapped_this_chain
            && let Some(target_idx) = swap_target_idx
        {
            let target_id = &chain[target_idx];
            if replace_audio_queue_entry_in_tx(tx, old_id, target_id, now).await? {
                swapped_this_chain = true;
                swapped_latest_ids.insert(target_id.clone());
                swapped_count += 1;
            }
        } else if remove_entry_from_audio_queue_in_tx(tx, old_id, now).await? {
            pruned_count += 1;
        }
    }

    if !swapped_this_chain
        && (latest_satisfied_by_earlier || latest_newly_polled_after_handled)
        && remove_entry_from_audio_queue_in_tx(tx, latest_id, now).await?
    {
        pruned_count += 1;
    }

    Ok((swapped_count, pruned_count))
}

fn build_edition_summaries(
    rows: &[RawEditionRow],
    active_edges: &[RebroadcastLink],
) -> Vec<RebroadcastEditionSummary> {
    let edge_map: HashMap<(&str, &str), &RebroadcastLink> = active_edges
        .iter()
        .map(|e| ((e.original_entry_id.as_str(), e.rebroadcast_entry_id.as_str()), e))
        .collect();

    rows.iter()
        .enumerate()
        .map(|(idx, row)| {
            let incoming_edge = if idx > 0 {
                let prev_id = rows[idx - 1].entry_id.as_str();
                edge_map.get(&(prev_id, row.entry_id.as_str())).copied().or_else(|| {
                    active_edges.iter().find(|e| e.rebroadcast_entry_id == row.entry_id)
                })
            } else {
                None
            };
            let has_updates = incoming_edge.is_some_and(|e| e.has_updates);
            let update_reasons = incoming_edge
                .map_or_default(|e| parse_rebroadcast_reason_json(&e.update_reasons_json));
            RebroadcastEditionSummary {
                entry_id: row.entry_id.clone(),
                url: row.url.clone(),
                title: row.title.clone(),
                content_html: row.content_html.clone(),
                duration: row.duration,
                published_at: row.published_at,
                read_progress: row.read_progress,
                interaction_updated_at: row.interaction_updated_at,
                is_consumed: row.is_consumed,
                has_updates,
                update_reasons,
                link_origin: incoming_edge.map(|e| e.origin),
            }
        })
        .collect()
}
