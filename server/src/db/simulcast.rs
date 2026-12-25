use std::collections::{BTreeSet, HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    identity::UP_NEXT_COLLECTION_ID,
    simulcast::{
        EntryLinkMergeSnapshot, EntryLinkOrigin, FeedLinkMergeSnapshot, FeedLinkOrigin, LinkStatus,
        MAX_SIMULCAST_GROUP_SIZE, canonical_link_pair, resolve_merged_entry_link,
        resolve_merged_feed_link, sanitize_link_confidence, sanitize_static_video_feed_id,
        simulcast_primary_rank,
    },
};
use serde::{Deserialize, Serialize};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection, SqlitePool};

use super::{
    CatalogRepo, ContentType, DbError, DbResult, EntryKind, FeedRepo, FeedType, Item, ItemFilter,
    WriteLock, WriteTx,
    content_codec::{CONTENT_HTML_VALUE_SQL, DecodedContentHtml},
    entries_core::{
        ENTRY_AUDIO_URL_SUBQUERY_SQL_I, ENTRY_DEFAULT_CONTENT_TYPE_SQL,
        ENTRY_DURATION_SUBQUERY_SQL_I, ENTRY_PRIMARY_FEED_JOIN_SQL_I,
        ENTRY_VIDEO_URL_SUBQUERY_SQL_I, IS_GROUP_CONSUMED_SQL_I, IS_GROUP_DISMISSED_SQL_I,
        IS_IN_ANY_WANT_QUEUE_SQL_I, IS_LIVE_ITEM_SQL,
    },
    escape_like_literal,
    items::MAX_SEARCH_QUERY_CHARS,
    query_util::{SQLITE_BIND_CHUNK, push_bound_id_list},
    search_sql,
};
use crate::util::clock::now_utc;

/// Raw row from `feed_links`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
pub struct FeedLink {
    pub feed_a_id: String,
    pub feed_b_id: String,
    pub status: LinkStatus,
    pub origin: FeedLinkOrigin,
    pub static_video_feed_id: Option<String>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Hydrated feed-link pair returned by `GET/POST/PATCH /api/v1/feed-links`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, sqlx::FromRow)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct FeedLinkView {
    pub feed_a_id: String,
    pub feed_a_title: Option<String>,
    pub feed_a_type: FeedType,
    #[serde(default)]
    pub feed_a_thumbnail_url: Option<String>,
    #[serde(skip)]
    pub feed_a_url: String,
    #[serde(skip)]
    pub feed_a_site_url: Option<String>,
    #[serde(default)]
    #[sqlx(skip)]
    pub feed_a_favicon_candidates: Vec<String>,
    pub feed_b_id: String,
    pub feed_b_title: Option<String>,
    pub feed_b_type: FeedType,
    #[serde(default)]
    pub feed_b_thumbnail_url: Option<String>,
    #[serde(skip)]
    pub feed_b_url: String,
    #[serde(skip)]
    pub feed_b_site_url: Option<String>,
    #[serde(default)]
    #[sqlx(skip)]
    pub feed_b_favicon_candidates: Vec<String>,
    pub status: LinkStatus,
    pub origin: FeedLinkOrigin,
    pub static_video_feed_id: Option<String>,
    pub updated_at: UtcDateTime,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    #[sqlx(skip)]
    pub newly_linked_entries: Option<usize>,
}

/// Raw row from `entry_links`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, sqlx::FromRow)]
pub struct EntryLink {
    pub entry_a_id: String,
    pub entry_b_id: String,
    pub status: LinkStatus,
    pub origin: EntryLinkOrigin,
    pub confidence: Option<f64>,
    pub created_at: UtcDateTime,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Result of [`SimulcastRepo::link_entries`], returning the resolved canonical entry ID for the
/// primary argument alongside the canonical `entry_links` row.
#[derive(Debug, Clone, PartialEq)]
pub struct LinkEntriesOutcome {
    pub resolved_entry_id: String,
    pub link: EntryLink,
}

/// Result of [`SimulcastRepo::split_entry_from_group`], returning the resolved canonical entry ID
/// and the number of incident active edges marked `'rejected'`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SplitEntryOutcome {
    pub resolved_entry_id: String,
    pub split_count: usize,
}

/// Hydrated live `'linked'` sibling of an entry, carrying all metadata needed for unified Reader
/// rendering (`linked_sources`, `audio_source`, `video_source`, prose/chapters fallback, and
/// `group_progress`) in a single hydrated query.
#[derive(Debug, Clone)]
pub struct LinkedEntrySummary {
    pub entry_id: String,
    pub feed_id: Option<String>,
    pub feed_title: Option<String>,
    pub feed_type: Option<FeedType>,
    pub feed_thumbnail_url: Option<String>,
    pub feed_url: Option<String>,
    pub feed_site_url: Option<String>,
    pub url: Option<String>,
    pub title: String,
    pub entry_kind: EntryKind,
    pub content_type: ContentType,
    pub summary: Option<String>,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub audio_media_id: Option<String>,
    pub video_media_id: Option<String>,
    pub duration: Option<i64>,
    pub read_progress: f64,
    pub interaction_updated_at: Option<UtcDateTime>,
    pub in_audio_queue: bool,
    pub metadata_json: String,
    pub link_origin: EntryLinkOrigin,
}

/// Feed snapshot row loaded for simulcast discovery and matching scans.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct ScanFeedRow {
    pub id: String,
    pub title: String,
    pub source_type: FeedType,
    pub feed_url: String,
    pub site_url: Option<String>,
    pub thumbnail_url: Option<String>,
}

/// Entry snapshot row loaded for Tier-1 / Tier-2 simulcast matching scans.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct ScanEntryRow {
    pub id: String,
    pub kind: EntryKind,
    pub title: String,
    pub summary: Option<String>,
    pub url: Option<String>,
    pub url_match_key: Option<String>,
    pub published_at: Option<UtcDateTime>,
    pub created_at: UtcDateTime,
    pub duration: Option<i64>,
    pub feed_id: String,
    pub has_link_source: bool,
}

#[derive(Debug, sqlx::FromRow)]
struct ScanEntryHtmlRow {
    entry_id: String,
    #[sqlx(try_from = "DecodedContentHtml")]
    content_html: Option<String>,
}

#[derive(Debug, Clone, sqlx::FromRow)]
struct RawLinkedEntryRow {
    entry_id: String,
    feed_id: Option<String>,
    feed_title: Option<String>,
    feed_type: Option<FeedType>,
    feed_thumbnail_url: Option<String>,
    feed_url: Option<String>,
    feed_site_url: Option<String>,
    url: Option<String>,
    title: String,
    entry_kind: EntryKind,
    content_type: ContentType,
    summary: Option<String>,
    #[sqlx(try_from = "crate::db::content_codec::DecodedContentHtml")]
    content_html: Option<String>,
    thumbnail_url: Option<String>,
    audio_url: Option<String>,
    video_url: Option<String>,
    audio_media_id: Option<String>,
    video_media_id: Option<String>,
    duration: Option<i64>,
    read_progress: f64,
    interaction_updated_at: Option<UtcDateTime>,
    in_audio_queue: bool,
    metadata_json: String,
}

impl RawLinkedEntryRow {
    fn into_summary(self, link_origin: EntryLinkOrigin) -> LinkedEntrySummary {
        LinkedEntrySummary {
            entry_id: self.entry_id,
            feed_id: self.feed_id,
            feed_title: self.feed_title,
            feed_type: self.feed_type,
            feed_thumbnail_url: self.feed_thumbnail_url,
            feed_url: self.feed_url,
            feed_site_url: self.feed_site_url,
            url: self.url,
            title: self.title,
            entry_kind: self.entry_kind,
            content_type: self.content_type,
            summary: self.summary,
            content_html: self.content_html,
            thumbnail_url: self.thumbnail_url,
            audio_url: self.audio_url,
            video_url: self.video_url,
            audio_media_id: self.audio_media_id,
            video_media_id: self.video_media_id,
            duration: self.duration,
            read_progress: self.read_progress,
            interaction_updated_at: self.interaction_updated_at,
            in_audio_queue: self.in_audio_queue,
            metadata_json: self.metadata_json,
            link_origin,
        }
    }
}

#[derive(Debug, Clone, sqlx::FromRow)]
struct EntryEligibilityRow {
    kind: EntryKind,
    is_live_item: bool,
}

/// Search candidate row for manual cross-feed entry linking (`GET /api/v1/entries/{id}/link-candidates`).
#[derive(Debug, Clone, Serialize, sqlx::FromRow)]
pub struct LinkCandidateRow {
    pub entry_id: String,
    pub title: String,
    pub url: Option<String>,
    pub thumbnail_url: Option<String>,
    pub feed_id: Option<String>,
    pub feed_title: Option<String>,
    pub feed_type: Option<FeedType>,
    pub feed_thumbnail_url: Option<String>,
    pub feed_url: Option<String>,
    pub feed_site_url: Option<String>,
    pub entry_kind: EntryKind,
    pub content_type: ContentType,
    pub published_at: Option<UtcDateTime>,
    pub duration: Option<i64>,
}

macro_rules! feed_link_view_select_sql {
    () => {
        "SELECT fl.feed_a_id,
                COALESCE(NULLIF(TRIM(fs_a.feed_title), ''), NULLIF(TRIM(e_a.title), ''), fs_a.feed_url) AS feed_a_title,
                fs_a.source_type AS feed_a_type,
                e_a.thumbnail_url AS feed_a_thumbnail_url,
                fs_a.feed_url AS feed_a_url,
                fs_a.site_url AS feed_a_site_url,
                fl.feed_b_id,
                COALESCE(NULLIF(TRIM(fs_b.feed_title), ''), NULLIF(TRIM(e_b.title), ''), fs_b.feed_url) AS feed_b_title,
                fs_b.source_type AS feed_b_type,
                e_b.thumbnail_url AS feed_b_thumbnail_url,
                fs_b.feed_url AS feed_b_url,
                fs_b.site_url AS feed_b_site_url,
                fl.status,
                fl.origin,
                fl.static_video_feed_id,
                fl.updated_at
         FROM feed_links fl
         JOIN feed_sources fs_a ON fs_a.collection_id = fl.feed_a_id
         JOIN entries e_a ON e_a.id = fl.feed_a_id
         JOIN feed_sources fs_b ON fs_b.collection_id = fl.feed_b_id
         JOIN entries e_b ON e_b.id = fl.feed_b_id"
    };
}

/// Resolves the most recently interacted positive playback/reading progress across an entry and
/// its live linked simulcast siblings (clamped to `[0.0, 1.0]`, deterministic tie-breaking by
/// highest progress then lexical `entry_id`).
#[must_use]
pub fn compute_group_progress(item: &Item, linked_siblings: &[LinkedEntrySummary]) -> f64 {
    let mut best: Option<(Option<UtcDateTime>, f64, &str)> = None;
    let candidates =
        std::iter::once((item.read_progress, item.interaction_updated_at, item.id.as_str())).chain(
            linked_siblings
                .iter()
                .map(|sib| (sib.read_progress, sib.interaction_updated_at, sib.entry_id.as_str())),
        );

    for (progress, ts, id) in candidates {
        if !progress.is_finite() || progress <= 0.0 {
            continue;
        }
        let clamped = progress.clamp(0.0, 1.0);
        let replace = match best {
            None => true,
            Some((best_ts, best_p, best_id)) => {
                ts > best_ts
                    || (ts == best_ts
                        && (clamped > best_p
                            || ((clamped - best_p).abs() <= f64::EPSILON
                                && id.as_bytes() < best_id.as_bytes())))
            }
        };
        if replace {
            best = Some((ts, clamped, id));
        }
    }
    best.map_or(0.0, |(_, p, _)| p)
}

#[derive(Debug, Clone, Copy)]
pub struct SimulcastRepo<'a> {
    pool: &'a SqlitePool,
    write_lock: &'a WriteLock,
}

/// Maximum BFS depth when reading a simulcast group (resolves concurrent peer-sync 2-hop chains
/// symmetrically while staying strictly bounded).
const READ_COMPONENT_MAX_DEPTH: usize = 2;
/// Maximum BFS depth and node cap when validating combined component size in `link_entries`.
const WRITE_COMPONENT_MAX_DEPTH: usize = 3;
const WRITE_COMPONENT_MAX_NODES: usize = 16;

impl<'a> SimulcastRepo<'a> {
    #[must_use]
    pub(crate) const fn new(pool: &'a SqlitePool, write_lock: &'a WriteLock) -> Self {
        Self { pool, write_lock }
    }

    /// Bounded BFS over live (`merged_into_id IS NULL`) active `'linked'` edges starting at `root`.
    ///
    /// Returns `(visited_nodes, sibling_origins)` where `visited_nodes` includes `root` and
    /// `sibling_origins` maps every discovered sibling (`!= root`) to its connecting origin.
    async fn collect_connected_component_in_tx(
        conn: &mut SqliteConnection,
        root: &str,
        max_depth: usize,
        max_nodes: usize,
    ) -> std::result::Result<(BTreeSet<String>, HashMap<String, EntryLinkOrigin>), sqlx::Error>
    {
        let trimmed = root.trim();
        let mut visited: BTreeSet<String> = BTreeSet::new();
        let mut edge_origins: HashMap<String, EntryLinkOrigin> = HashMap::new();
        if trimmed.is_empty() || max_nodes == 0 {
            return Ok((visited, edge_origins));
        }
        visited.insert(trimmed.to_owned());
        let mut frontier: Vec<String> = vec![trimmed.to_owned()];

        for _ in 0..max_depth {
            if frontier.is_empty() || visited.len() >= max_nodes {
                break;
            }
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT neighbor_id, origin FROM (
                     SELECT el.entry_b_id AS neighbor_id, el.origin
                     FROM entry_links el
                     JOIN entries e ON e.id = el.entry_b_id
                     WHERE el.entry_a_id IN (",
            );
            push_bound_id_list(&mut qb, &frontier);
            qb.push(
                ") AND el.status = 'linked'
                   AND e.merged_into_id IS NULL
                     UNION ALL
                     SELECT el.entry_a_id AS neighbor_id, el.origin
                     FROM entry_links el
                     JOIN entries e ON e.id = el.entry_a_id
                     WHERE el.entry_b_id IN (",
            );
            push_bound_id_list(&mut qb, &frontier);
            qb.push(
                ") AND el.status = 'linked'
                   AND e.merged_into_id IS NULL
                 )
                 ORDER BY neighbor_id ASC",
            );

            let rows: Vec<(String, EntryLinkOrigin)> =
                qb.build_query_as().fetch_all(&mut *conn).await?;

            let mut next_frontier = Vec::new();
            for (neighbor_id, origin) in rows {
                if visited.contains(&neighbor_id) {
                    continue;
                }
                if visited.len() >= max_nodes {
                    break;
                }
                visited.insert(neighbor_id.clone());
                edge_origins.entry(neighbor_id.clone()).or_insert(origin);
                next_frontier.push(neighbor_id);
            }
            frontier = next_frontier;
        }

        Ok((visited, edge_origins))
    }

    async fn fetch_entry_eligibility_in_tx(
        conn: &mut SqliteConnection,
        first_id: &str,
        second_id: &str,
    ) -> std::result::Result<Vec<EntryEligibilityRow>, sqlx::Error> {
        let mut qb = QueryBuilder::<Sqlite>::new("SELECT i.kind, ");
        qb.push(IS_LIVE_ITEM_SQL)
            .push(
                " AS is_live_item
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.id IN (",
            )
            .push_bind(first_id)
            .push(", ")
            .push_bind(second_id)
            .push(") AND i.merged_into_id IS NULL");
        qb.build_query_as().fetch_all(&mut *conn).await
    }

    /// Returns all live (`merged_into_id IS NULL`) `'linked'` sibling IDs in `entry_id`'s
    /// bounded connected component (depth <= 2, cap `MAX_SIMULCAST_GROUP_SIZE`), ordered
    /// deterministically by `id ASC`.
    pub(crate) async fn list_linked_entry_ids_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<Vec<String>, sqlx::Error> {
        let trimmed = entry_id.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let (mut visited, _) = Self::collect_connected_component_in_tx(
            conn,
            trimmed,
            READ_COMPONENT_MAX_DEPTH,
            MAX_SIMULCAST_GROUP_SIZE,
        )
        .await?;
        visited.remove(trimmed);
        Ok(visited.into_iter().collect())
    }

    /// Resolves which entry inside `entry_id`'s simulcast group holds a `'consumed'` diary log
    /// (preferring `entry_id` itself when directly consumed, otherwise returning the most recently
    /// consumed live linked sibling) along with its [`EntryKind`].
    pub async fn find_consumed_group_member(
        &self,
        entry_id: &str,
    ) -> DbResult<Option<(String, EntryKind)>> {
        let trimmed = entry_id.trim();
        if trimmed.is_empty() {
            return Ok(None);
        }
        let mut conn = self.pool.acquire().await?;
        let self_consumed: Option<(String, EntryKind)> = sqlx::query_as(
            "SELECT e.id, e.kind
             FROM entries e
             WHERE e.id = ?
               AND e.merged_into_id IS NULL
               AND EXISTS (
                   SELECT 1 FROM consumption_log cl
                   WHERE cl.entry_id = e.id AND cl.status = 'consumed'
               )
             LIMIT 1",
        )
        .bind(trimmed)
        .fetch_optional(&mut *conn)
        .await?;
        if self_consumed.is_some() {
            return Ok(self_consumed);
        }

        let sibling_ids = Self::list_linked_entry_ids_in_tx(&mut conn, trimmed).await?;
        if sibling_ids.is_empty() {
            return Ok(None);
        }
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT e.id, e.kind
             FROM consumption_log cl
             JOIN entries e ON e.id = cl.entry_id
             WHERE cl.status = 'consumed'
               AND e.merged_into_id IS NULL
               AND e.id IN (",
        );
        push_bound_id_list(&mut qb, &sibling_ids);
        qb.push(") ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, e.id ASC LIMIT 1");
        Ok(qb.build_query_as().fetch_optional(&mut *conn).await?)
    }

    /// Links two live reader-openable entries (`article`, `paper`, `video`, `podcast_episode`)
    /// non-destructively and closes the combined connected component into a clique.
    ///
    /// - Validates both endpoints satisfy `kind.is_reader_openable()` and [`IS_LIVE_ITEM_SQL`].
    /// - Computes the full connected component (bounded BFS depth <= 3 / cap 16) of both endpoints
    ///   and enforces `total_size <= MAX_SIMULCAST_GROUP_SIZE` (6).
    /// - For automatic origins (`AutoUrl` / `AutoMatch`), rejects (`DbError::Conflict`) if any
    ///   edge between the two components is `'rejected'`, and never overrides `'rejected'` edges.
    /// - For `Manual` origin, closes the full combined clique so 1-hop SQL predicates remain exact
    ///   and symmetric across every member.
    #[allow(clippy::too_many_lines)]
    pub async fn link_entries(
        &self,
        a: &str,
        b: &str,
        origin: EntryLinkOrigin,
        confidence: Option<f64>,
    ) -> DbResult<LinkEntriesOutcome> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let first_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), a.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{a}'")))?;
        let second_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), b.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{b}'")))?;

        let Some((min_id, max_id)) = canonical_link_pair(&first_canon, &second_canon) else {
            return Err(DbError::InvalidInput("Cannot link an entry with itself".to_owned()));
        };

        let eligibility = Self::fetch_entry_eligibility_in_tx(tx.conn(), &min_id, &max_id).await?;
        if eligibility.len() != 2 {
            return Err(DbError::NotFound("One or both entries do not exist".to_owned()));
        }
        if eligibility.iter().any(|row| !row.kind.is_reader_openable() || !row.is_live_item) {
            return Err(DbError::InvalidInput(
                "Only live reader-openable entries (article, paper, video, podcast_episode) can be linked"
                    .to_owned(),
            ));
        }

        let (comp_first, _) = Self::collect_connected_component_in_tx(
            tx.conn(),
            &min_id,
            WRITE_COMPONENT_MAX_DEPTH,
            WRITE_COMPONENT_MAX_NODES,
        )
        .await?;
        let (comp_second, _) = Self::collect_connected_component_in_tx(
            tx.conn(),
            &max_id,
            WRITE_COMPONENT_MAX_DEPTH,
            WRITE_COMPONENT_MAX_NODES,
        )
        .await?;

        let mut group: BTreeSet<String> = comp_first.clone();
        group.extend(comp_second.iter().cloned());

        if group.len() > MAX_SIMULCAST_GROUP_SIZE {
            return Err(DbError::InvalidInput(format!(
                "Simulcast group cannot exceed {MAX_SIMULCAST_GROUP_SIZE} linked entries"
            )));
        }

        // Reject automatic linking over any already-linked or explicitly rejected pair.
        if origin != EntryLinkOrigin::Manual {
            let direct_status: Option<LinkStatus> = sqlx::query_scalar(
                "SELECT status FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?",
            )
            .bind(&min_id)
            .bind(&max_id)
            .fetch_optional(tx.conn())
            .await?;
            if let Some(status) = direct_status {
                let msg = match status {
                    LinkStatus::Linked => "This entry pair is already linked",
                    LinkStatus::Rejected => "This entry pair was explicitly unlinked",
                };
                return Err(DbError::Conflict(msg.to_owned()));
            }
            for x in &comp_first {
                for y in &comp_second {
                    let Some((ca, cb)) = canonical_link_pair(x, y) else {
                        continue;
                    };
                    let existing_status: Option<LinkStatus> = sqlx::query_scalar(
                        "SELECT status FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?",
                    )
                    .bind(&ca)
                    .bind(&cb)
                    .fetch_optional(tx.conn())
                    .await?;
                    if existing_status == Some(LinkStatus::Rejected) {
                        return Err(DbError::Conflict(
                            "This entry pair was explicitly unlinked".to_owned(),
                        ));
                    }
                }
            }
        }

        let clean_conf = sanitize_link_confidence(confidence);
        let pair_hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
             VALUES (?, ?, 'linked', ?, ?, ?, ?, ?)
             ON CONFLICT(entry_a_id, entry_b_id) DO UPDATE SET
                 status = 'linked',
                 origin = excluded.origin,
                 confidence = excluded.confidence,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(&min_id)
        .bind(&max_id)
        .bind(origin)
        .bind(clean_conf)
        .bind(now)
        .bind(now)
        .bind(&pair_hlc)
        .execute(tx.conn())
        .await?;

        Self::close_entry_clique_in_tx(&mut tx, &group, &min_id, &max_id, origin, now).await?;

        let link: EntryLink = sqlx::query_as(
            "SELECT entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc
             FROM entry_links
             WHERE entry_a_id = ? AND entry_b_id = ?",
        )
        .bind(&min_id)
        .bind(&max_id)
        .fetch_one(tx.conn())
        .await?;

        tx.commit().await?;
        Ok(LinkEntriesOutcome { resolved_entry_id: first_canon, link })
    }

    async fn close_entry_clique_in_tx(
        tx: &mut WriteTx<'_>,
        group: &BTreeSet<String>,
        explicit_min: &str,
        explicit_max: &str,
        origin: EntryLinkOrigin,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        let members: Vec<&str> = group.iter().map(String::as_str).collect();
        for i in 0..members.len() {
            for j in (i + 1)..members.len() {
                let x = members[i];
                let y = members[j];
                if x == explicit_min && y == explicit_max {
                    continue;
                }
                let existing: Option<LinkStatus> = sqlx::query_scalar(
                    "SELECT status FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?",
                )
                .bind(x)
                .bind(y)
                .fetch_optional(tx.conn())
                .await?;
                match existing {
                    None => {
                        let closure_hlc = tx.next_hlc().await?;
                        sqlx::query(
                            "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
                             VALUES (?, ?, 'linked', ?, NULL, ?, ?, ?)",
                        )
                        .bind(x)
                        .bind(y)
                        .bind(origin)
                        .bind(now)
                        .bind(now)
                        .bind(&closure_hlc)
                        .execute(tx.conn())
                        .await?;
                    }
                    Some(LinkStatus::Rejected) if origin == EntryLinkOrigin::Manual => {
                        // Manual linking explicitly merges the two components; close previously
                        // rejected cross-edges so 1-hop SQL predicates remain symmetric.
                        let closure_hlc = tx.next_hlc().await?;
                        sqlx::query(
                            "UPDATE entry_links
                             SET status = 'linked',
                                 origin = 'manual',
                                 confidence = NULL,
                                 updated_at = ?,
                                 hlc = ?
                             WHERE entry_a_id = ? AND entry_b_id = ?",
                        )
                        .bind(now)
                        .bind(&closure_hlc)
                        .bind(x)
                        .bind(y)
                        .execute(tx.conn())
                        .await?;
                    }
                    Some(LinkStatus::Linked | LinkStatus::Rejected) => {}
                }
            }
        }
        Ok(())
    }

    /// Non-destructively unlinks `b` from `a`'s simulcast group.
    ///
    /// - Marks `(a, b)` as `status = 'rejected'` (`origin = 'manual'`).
    /// - If `a` and `b` belong to a >2-node group, also marks all active `'linked'` edges between
    ///   `b` and every other member of `a`'s component as `'rejected'`, cleanly removing `b` from
    ///   the group while keeping the remaining members linked as a symmetric clique (avoiding
    ///   asymmetric 2-hop chains).
    /// - Returns the resolved canonical ID for `a`.
    pub async fn unlink_entry_pair(&self, a: &str, b: &str) -> DbResult<String> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let first_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), a.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{a}'")))?;
        let second_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), b.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{b}'")))?;

        let Some((min_id, max_id)) = canonical_link_pair(&first_canon, &second_canon) else {
            return Err(DbError::InvalidInput("Cannot unlink an entry from itself".to_owned()));
        };

        let eligibility = Self::fetch_entry_eligibility_in_tx(tx.conn(), &min_id, &max_id).await?;
        if eligibility.len() != 2 {
            return Err(DbError::NotFound("One or both entries do not exist".to_owned()));
        }
        let has_existing_row: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ? LIMIT 1",
        )
        .bind(&min_id)
        .bind(&max_id)
        .fetch_optional(tx.conn())
        .await?;
        if eligibility.iter().any(|row| {
            !row.kind.is_reader_openable() || (!row.is_live_item && has_existing_row.is_none())
        }) {
            return Err(DbError::InvalidInput(
                "Only live reader-openable entries can be unlinked".to_owned(),
            ));
        }

        // Collect all edges to reject: always `(min_id, max_id)`, plus any active `'linked'` edges
        // between `second_canon` and other members of `first_canon`'s connected component.
        let (comp_first, _) = Self::collect_connected_component_in_tx(
            tx.conn(),
            &first_canon,
            READ_COMPONENT_MAX_DEPTH,
            MAX_SIMULCAST_GROUP_SIZE,
        )
        .await?;

        let mut pairs_to_reject: BTreeSet<(String, String)> = BTreeSet::new();
        pairs_to_reject.insert((min_id, max_id));
        if comp_first.contains(&second_canon) {
            for member in &comp_first {
                if member == &second_canon || member == &first_canon {
                    continue;
                }
                if let Some((ca, cb)) = canonical_link_pair(member, &second_canon) {
                    let is_linked: Option<i64> = sqlx::query_scalar(
                        "SELECT 1 FROM entry_links
                         WHERE entry_a_id = ? AND entry_b_id = ? AND status = 'linked'
                         LIMIT 1",
                    )
                    .bind(&ca)
                    .bind(&cb)
                    .fetch_optional(tx.conn())
                    .await?;
                    if is_linked.is_some() {
                        pairs_to_reject.insert((ca, cb));
                    }
                }
            }
        }

        for (ca, cb) in pairs_to_reject {
            let hlc = tx.next_hlc().await?;
            sqlx::query(
                "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
                 VALUES (?, ?, 'rejected', 'manual', NULL, ?, ?, ?)
                 ON CONFLICT(entry_a_id, entry_b_id) DO UPDATE SET
                     status = 'rejected',
                     origin = 'manual',
                     confidence = NULL,
                     updated_at = excluded.updated_at,
                     hlc = excluded.hlc",
            )
            .bind(&ca)
            .bind(&cb)
            .bind(now)
            .bind(now)
            .bind(&hlc)
            .execute(tx.conn())
            .await?;
        }

        tx.commit().await?;
        Ok(first_canon)
    }

    /// Splits `entry_id` out of its simulcast group by marking all active `'linked'` edges
    /// incident to `entry_id` as `status = 'rejected'` with fresh HLCs, leaving all remaining
    /// siblings linked to each other.
    pub async fn split_entry_from_group(&self, entry_id: &str) -> DbResult<SplitEntryOutcome> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), entry_id.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Entry '{entry_id}'")))?;

        let active_edges: Vec<(String, String)> = sqlx::query_as(
            "SELECT entry_a_id, entry_b_id
             FROM entry_links
             WHERE (entry_a_id = ? OR entry_b_id = ?)
               AND status = 'linked'
             ORDER BY entry_a_id ASC, entry_b_id ASC",
        )
        .bind(&canon)
        .bind(&canon)
        .fetch_all(tx.conn())
        .await?;

        for (ea, eb) in &active_edges {
            let hlc = tx.next_hlc().await?;
            sqlx::query(
                "UPDATE entry_links
                 SET status = 'rejected',
                     origin = 'manual',
                     confidence = NULL,
                     updated_at = ?,
                     hlc = ?
                 WHERE entry_a_id = ? AND entry_b_id = ?",
            )
            .bind(now)
            .bind(&hlc)
            .bind(ea)
            .bind(eb)
            .execute(tx.conn())
            .await?;
        }

        tx.commit().await?;
        Ok(SplitEntryOutcome { resolved_entry_id: canon, split_count: active_edges.len() })
    }

    /// Returns all live `'linked'` siblings in `entry_id`'s bounded connected component
    /// (depth <= 2, cap `MAX_SIMULCAST_GROUP_SIZE`), ordered deterministically by
    /// `(simulcast_primary_rank(kind), entry_id ASC)`.
    pub async fn list_linked_entries(&self, entry_id: &str) -> DbResult<Vec<LinkedEntrySummary>> {
        let mut conn = self.pool.acquire().await?;
        Ok(Self::list_linked_entries_in_tx(&mut conn, entry_id).await?)
    }

    pub(crate) async fn list_linked_entries_in_tx(
        conn: &mut SqliteConnection,
        entry_id: &str,
    ) -> std::result::Result<Vec<LinkedEntrySummary>, sqlx::Error> {
        let trimmed = entry_id.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let (mut visited, edge_meta) = Self::collect_connected_component_in_tx(
            conn,
            trimmed,
            READ_COMPONENT_MAX_DEPTH,
            MAX_SIMULCAST_GROUP_SIZE,
        )
        .await?;
        visited.remove(trimmed);
        if visited.is_empty() {
            return Ok(Vec::new());
        }
        let sibling_ids: Vec<String> = visited.into_iter().collect();

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.id AS entry_id,
                    fs_primary.collection_id AS feed_id,
                    COALESCE(NULLIF(TRIM(fs_primary.feed_title), ''), NULLIF(TRIM(fe_primary.title), ''), fs_primary.feed_url) AS feed_title,
                    fs_primary.source_type AS feed_type,
                    fe_primary.thumbnail_url AS feed_thumbnail_url,
                    fs_primary.feed_url AS feed_url,
                    fs_primary.site_url AS feed_site_url,
                    i.url,
                    i.title,
                    i.kind AS entry_kind, ",
        );
        qb.push(ENTRY_DEFAULT_CONTENT_TYPE_SQL)
            .push(" AS content_type, i.summary, ")
            .push(super::content_codec::CONTENT_HTML_VALUE_SQL)
            .push(" AS content_html, i.thumbnail_url, ")
            .push(ENTRY_AUDIO_URL_SUBQUERY_SQL_I)
            .push(" AS audio_url, ")
            .push(ENTRY_VIDEO_URL_SUBQUERY_SQL_I)
            .push(
                " AS video_url,
                    (SELECT m.id
                     FROM entry_media m
                     WHERE m.entry_id = i.id AND m.media_type = 'audio' AND m.local_path IS NOT NULL
                     ORDER BY m.created_at DESC
                     LIMIT 1) AS audio_media_id,
                    (SELECT m.id
                     FROM entry_media m
                     WHERE m.entry_id = i.id AND m.media_type = 'video' AND m.local_path IS NOT NULL
                     ORDER BY m.created_at DESC
                     LIMIT 1) AS video_media_id, ",
            )
            .push(ENTRY_DURATION_SUBQUERY_SQL_I)
            .push(
                " AS duration,
                    COALESCE(es.progress, 0.0) AS read_progress,
                    es.interaction_updated_at,
                    (EXISTS (
                        SELECT 1 FROM collection_entries ce_q
                        WHERE ce_q.collection_id = ",
            )
            .push_bind(UP_NEXT_COLLECTION_ID)
            .push(" AND ce_q.entry_id = i.id) AND NOT ")
            .push(IS_GROUP_DISMISSED_SQL_I)
            .push(" AND NOT (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL AND NOT ")
            .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
            .push(") AND NOT ")
            .push(IS_GROUP_CONSUMED_SQL_I)
            .push(
                ") AS in_audio_queue,
                    COALESCE(i.metadata_json, '{}') AS metadata_json
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id ",
            )
            .push(ENTRY_PRIMARY_FEED_JOIN_SQL_I)
            .push(" WHERE i.merged_into_id IS NULL AND i.id IN (");
        push_bound_id_list(&mut qb, &sibling_ids);
        qb.push(")");

        let raw_rows: Vec<RawLinkedEntryRow> =
            qb.build_query_as::<RawLinkedEntryRow>().fetch_all(&mut *conn).await?;

        let mut rows: Vec<LinkedEntrySummary> = raw_rows
            .into_iter()
            .map(|r| {
                let link_origin =
                    edge_meta.get(&r.entry_id).copied().unwrap_or(EntryLinkOrigin::Manual);
                r.into_summary(link_origin)
            })
            .collect();

        rows.sort_by(|a, b| {
            simulcast_primary_rank(a.entry_kind)
                .cmp(&simulcast_primary_rank(b.entry_kind))
                .then_with(|| a.entry_id.as_bytes().cmp(b.entry_id.as_bytes()))
        });
        Ok(rows)
    }

    /// Searches live reader-openable entries not identical to and not already in `entry_id`'s
    /// linked simulcast group, preferring different feeds, different entry kinds, and recency.
    ///
    /// Caps query length at [`MAX_SEARCH_QUERY_CHARS`] (256) and uses a two-phase `LIMIT` CTE
    /// backed by `entries_fts` before hydrating feed and media metadata.
    #[allow(clippy::too_many_lines)]
    pub async fn search_link_candidates(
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

        let source_meta: Option<(EntryKind, Option<String>)> = sqlx::query_as(
            "SELECT i.kind,
                    (SELECT ce_f.collection_id
                     FROM collection_entries ce_f
                     JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                     WHERE ce_f.entry_id = i.id
                     ORDER BY ce_f.added_at ASC, ce_f.collection_id ASC
                     LIMIT 1) AS feed_id
             FROM entries i
             WHERE i.id = ? AND i.merged_into_id IS NULL",
        )
        .bind(&canon)
        .fetch_optional(&mut *conn)
        .await?;
        let Some((source_kind, source_feed_id)) = source_meta else {
            return Err(DbError::NotFound(format!("Entry '{entry_id}'")));
        };

        let (excluded_set, _) = Self::collect_connected_component_in_tx(
            &mut conn,
            &canon,
            READ_COMPONENT_MAX_DEPTH,
            MAX_SIMULCAST_GROUP_SIZE,
        )
        .await?;
        let excluded_ids: Vec<String> = excluded_set.into_iter().collect();

        let bounded_q: Option<String> = query.map(str::trim).filter(|s| !s.is_empty()).map(|s| {
            let pre_bounded: String = s.chars().take(MAX_SEARCH_QUERY_CHARS * 2).collect();
            let nfc = roche_core::identity_norm::normalize_nfc(&pre_bounded);
            nfc.chars().take(MAX_SEARCH_QUERY_CHARS).collect()
        });
        let search_terms = bounded_q.as_deref().map_or_default(ItemFilter::tokenize_search_terms);
        let fts_query = ItemFilter::join_fts_terms(&search_terms);
        let matched_feeds = if search_terms.is_empty() {
            search_sql::MatchedCollectionIds::default()
        } else {
            FeedRepo::find_matching_feed_ids_in_conn(&mut conn, &search_terms).await?
        };
        let all_feeds_json = matched_feeds.all_terms_json();
        let any_feeds_json =
            (search_terms.len() > 1).then(|| matched_feeds.any_term_json()).flatten();

        // Two-phase CTE: filter/sort/LIMIT IDs first using `entries_fts` and indexed membership
        // checks, then hydrate `fs_primary` / `entry_media` only for the `<= 50` returned rows.
        let mut qb = QueryBuilder::<Sqlite>::new(
            "WITH candidate_ids(id, ord) AS MATERIALIZED (
                 SELECT c_inner.id, ROW_NUMBER() OVER () AS ord
                 FROM (
                     SELECT i.id
                     FROM entries i
                     LEFT JOIN entry_state es ON es.entry_id = i.id
                     LEFT JOIN entry_content ec ON ec.entry_id = i.id
                     WHERE i.merged_into_id IS NULL
                       AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
                       AND ",
        );
        qb.push(IS_LIVE_ITEM_SQL).push(" AND i.id NOT IN (");
        push_bound_id_list(&mut qb, &excluded_ids);
        qb.push(")");

        if let Some(ref q) = bounded_q {
            let pattern = format!("%{}%", escape_like_literal(q));
            if let Some(ref fq) = fts_query {
                qb.push(" AND (i.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ")
                    .push_bind(fq.clone())
                    .push(") OR COALESCE(i.url, '') LIKE ")
                    .push_bind(pattern)
                    .push(r" ESCAPE '\'");
                if let Some(ref all_json) = all_feeds_json {
                    qb.push(" OR ");
                    search_sql::append_entry_in_json_collection_ids(&mut qb, "i.id", all_json);
                }
                if let Some(ref any_json) = any_feeds_json {
                    qb.push(" OR (");
                    search_sql::append_entry_in_json_collection_ids(&mut qb, "i.id", any_json);
                    for (idx, term) in search_terms.iter().enumerate() {
                        qb.push(
                            " AND (i.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH ",
                        )
                        .push_bind(term.fts_clause.clone())
                        .push(") OR COALESCE(i.url, '') LIKE ")
                        .push_bind(term.like_pattern.clone())
                        .push(r" ESCAPE '\'");
                        if let Some(pt_json) = matched_feeds.per_term_json(idx) {
                            qb.push(" OR ");
                            search_sql::append_entry_in_json_collection_ids(
                                &mut qb, "i.id", &pt_json,
                            );
                        }
                        qb.push(")");
                    }
                    qb.push(")");
                }
                qb.push(")");
            } else {
                qb.push(" AND 1 = 0");
            }
        }

        qb.push(" ORDER BY ");
        if let Some(ref sfid) = source_feed_id {
            qb.push(
                "CASE WHEN EXISTS (
                     SELECT 1 FROM collection_entries ce_sf
                     WHERE ce_sf.entry_id = i.id AND ce_sf.collection_id = ",
            )
            .push_bind(sfid)
            .push(") THEN 1 ELSE 0 END ASC, ");
        }
        qb.push("CASE WHEN i.kind != ")
            .push_bind(source_kind)
            .push(
                " THEN 0 ELSE 1 END ASC,
                 COALESCE(
                     strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.published_at), '')),
                     strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.created_at), ''))
                 ) DESC,
                 i.id DESC
                 LIMIT ",
            )
            .push_bind(cap)
            .push(
                ") c_inner)
             SELECT i.id AS entry_id,
                    i.title,
                    i.url,
                    i.thumbnail_url,
                    fs_primary.collection_id AS feed_id,
                    COALESCE(NULLIF(TRIM(fs_primary.feed_title), ''), NULLIF(TRIM(fe_primary.title), ''), fs_primary.feed_url) AS feed_title,
                    fs_primary.source_type AS feed_type,
                    fe_primary.thumbnail_url AS feed_thumbnail_url,
                    fs_primary.feed_url AS feed_url,
                    fs_primary.site_url AS feed_site_url,
                    i.kind AS entry_kind, ",
            )
            .push(ENTRY_DEFAULT_CONTENT_TYPE_SQL)
            .push(" AS content_type, i.published_at, ")
            .push(ENTRY_DURATION_SUBQUERY_SQL_I)
            .push(
                " AS duration
             FROM candidate_ids c
             JOIN entries i ON i.id = c.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id ",
            )
            .push(ENTRY_PRIMARY_FEED_JOIN_SQL_I)
            .push(" ORDER BY c.ord ASC");

        Ok(qb.build_query_as::<LinkCandidateRow>().fetch_all(&mut *conn).await?)
    }

    /// Creates or updates a linked feed pair in `feed_links`.
    pub async fn link_feeds(
        &self,
        a: &str,
        b: &str,
        origin: FeedLinkOrigin,
        static_video_feed_id: Option<&str>,
    ) -> DbResult<FeedLinkView> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let first_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), a.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{a}'")))?;
        let second_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), b.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{b}'")))?;

        let Some((min_id, max_id)) = canonical_link_pair(&first_canon, &second_canon) else {
            return Err(DbError::InvalidInput("Cannot link a feed with itself".to_owned()));
        };

        let feed_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE fs.collection_id IN (?, ?) AND e.merged_into_id IS NULL",
        )
        .bind(&min_id)
        .bind(&max_id)
        .fetch_one(tx.conn())
        .await?;
        if feed_count != 2 {
            return Err(DbError::NotFound("One or both feeds do not exist".to_owned()));
        }

        let resolved_static = Self::validate_static_video_feed_id_in_tx(
            tx.conn(),
            static_video_feed_id,
            &min_id,
            &max_id,
        )
        .await?;

        if origin == FeedLinkOrigin::Auto {
            let existing_status: Option<LinkStatus> = sqlx::query_scalar(
                "SELECT status FROM feed_links WHERE feed_a_id = ? AND feed_b_id = ?",
            )
            .bind(&min_id)
            .bind(&max_id)
            .fetch_optional(tx.conn())
            .await?;
            if let Some(status) = existing_status {
                let msg = match status {
                    LinkStatus::Linked => "This feed pair is already linked",
                    LinkStatus::Rejected => "This feed pair was explicitly unlinked",
                };
                return Err(DbError::Conflict(msg.to_owned()));
            }
        }

        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT INTO feed_links
             (feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc)
             VALUES (?, ?, 'linked', ?, ?, ?, ?, ?)
             ON CONFLICT(feed_a_id, feed_b_id) DO UPDATE SET
                 status = 'linked',
                 origin = excluded.origin,
                 static_video_feed_id = excluded.static_video_feed_id,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(&min_id)
        .bind(&max_id)
        .bind(origin)
        .bind(resolved_static.as_deref())
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;

        let view = Self::get_feed_link_view_in_tx(tx.conn(), &min_id, &max_id)
            .await?
            .ok_or_else(|| DbError::Internal("Feed link disappeared after upsert".to_owned()))?;

        tx.commit().await?;
        Ok(view)
    }

    /// Updates `static_video_feed_id` on an active `'linked'` feed pair.
    pub async fn update_feed_link(
        &self,
        a: &str,
        b: &str,
        static_video_feed_id: Option<&str>,
    ) -> DbResult<FeedLinkView> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let first_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), a.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{a}'")))?;
        let second_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), b.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{b}'")))?;

        let Some((min_id, max_id)) = canonical_link_pair(&first_canon, &second_canon) else {
            return Err(DbError::InvalidInput(
                "Cannot update a self-referential feed link".to_owned(),
            ));
        };

        let existing_status: Option<LinkStatus> = sqlx::query_scalar(
            "SELECT status FROM feed_links WHERE feed_a_id = ? AND feed_b_id = ?",
        )
        .bind(&min_id)
        .bind(&max_id)
        .fetch_optional(tx.conn())
        .await?;
        if existing_status != Some(LinkStatus::Linked) {
            return Err(DbError::NotFound("Feed link not found".to_owned()));
        }

        let resolved_static = Self::validate_static_video_feed_id_in_tx(
            tx.conn(),
            static_video_feed_id,
            &min_id,
            &max_id,
        )
        .await?;

        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE feed_links
             SET static_video_feed_id = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE feed_a_id = ? AND feed_b_id = ?",
        )
        .bind(resolved_static.as_deref())
        .bind(now)
        .bind(&hlc)
        .bind(&min_id)
        .bind(&max_id)
        .execute(tx.conn())
        .await?;

        let view = Self::get_feed_link_view_in_tx(tx.conn(), &min_id, &max_id)
            .await?
            .ok_or_else(|| DbError::NotFound("Feed link not found".to_owned()))?;

        tx.commit().await?;
        Ok(view)
    }

    /// Non-destructively unlinks two feeds by marking their `feed_links` row `'rejected'` with a
    /// fresh HLC.
    pub async fn unlink_feeds(&self, a: &str, b: &str) -> DbResult<bool> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let first_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), a.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{a}'")))?;
        let second_canon = CatalogRepo::follow_merged_id_in_tx(tx.conn(), b.trim())
            .await?
            .ok_or_else(|| DbError::NotFound(format!("Feed '{b}'")))?;

        let Some((min_id, max_id)) = canonical_link_pair(&first_canon, &second_canon) else {
            return Err(DbError::InvalidInput("Cannot unlink a feed from itself".to_owned()));
        };

        let feed_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM feed_sources WHERE collection_id IN (?, ?)")
                .bind(&min_id)
                .bind(&max_id)
                .fetch_one(tx.conn())
                .await?;
        if feed_count != 2 {
            return Err(DbError::NotFound("One or both feeds do not exist".to_owned()));
        }

        let hlc = tx.next_hlc().await?;
        sqlx::query(
            "INSERT INTO feed_links
             (feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc)
             VALUES (?, ?, 'rejected', 'manual', NULL, ?, ?, ?)
             ON CONFLICT(feed_a_id, feed_b_id) DO UPDATE SET
                 status = 'rejected',
                 origin = 'manual',
                 static_video_feed_id = NULL,
                 updated_at = excluded.updated_at,
                 hlc = excluded.hlc",
        )
        .bind(&min_id)
        .bind(&max_id)
        .bind(now)
        .bind(now)
        .bind(&hlc)
        .execute(tx.conn())
        .await?;

        tx.commit().await?;
        Ok(true)
    }

    /// Lists all active (`status = 'linked'`) feed link pairs between live feeds.
    pub async fn list_feed_links(&self) -> DbResult<Vec<FeedLinkView>> {
        const SQL: &str = concat!(
            feed_link_view_select_sql!(),
            " WHERE fl.status = 'linked'
                AND e_a.merged_into_id IS NULL
                AND e_b.merged_into_id IS NULL
              ORDER BY LOWER(COALESCE(NULLIF(TRIM(fs_a.feed_title), ''), e_a.title, fs_a.feed_url)) ASC,
                       LOWER(COALESCE(NULLIF(TRIM(fs_b.feed_title), ''), e_b.title, fs_b.feed_url)) ASC,
                       fl.feed_a_id ASC,
                       fl.feed_b_id ASC"
        );
        Ok(sqlx::query_as::<_, FeedLinkView>(SQL).fetch_all(self.pool).await?)
    }

    /// Returns `true` when `feed_id` is marked as `static_video_feed_id` in any active `'linked'`
    /// `feed_links` pair with one of `linked_feed_ids`.
    pub async fn is_feed_marked_static_video(
        conn: &mut SqliteConnection,
        feed_id: &str,
        linked_feed_ids: &[String],
    ) -> std::result::Result<bool, sqlx::Error> {
        let clean_feed_id = feed_id.trim();
        if clean_feed_id.is_empty() || linked_feed_ids.is_empty() {
            return Ok(false);
        }
        let mut peers: Vec<&str> = Vec::with_capacity(linked_feed_ids.len());
        let mut seen: HashSet<&str> = HashSet::new();
        for raw in linked_feed_ids {
            let trimmed = raw.trim();
            if !trimmed.is_empty() && trimmed != clean_feed_id && seen.insert(trimmed) {
                peers.push(trimmed);
            }
        }
        if peers.is_empty() {
            return Ok(false);
        }

        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT 1 FROM feed_links
             WHERE status = 'linked'
               AND static_video_feed_id = ",
        );
        qb.push_bind(clean_feed_id).push(" AND (feed_a_id IN (");
        push_bound_id_list(&mut qb, &peers);
        qb.push(") OR feed_b_id IN (");
        push_bound_id_list(&mut qb, &peers);
        qb.push(")) LIMIT 1");

        let found: Option<i64> = qb.build_query_scalar().fetch_optional(&mut *conn).await?;
        Ok(found.is_some())
    }

    /// Pool-backed convenience wrapper around [`Self::is_feed_marked_static_video`].
    pub async fn is_feed_marked_static_video_for_group(
        &self,
        feed_id: &str,
        linked_feed_ids: &[String],
    ) -> DbResult<bool> {
        let mut conn = self.pool.acquire().await?;
        Ok(Self::is_feed_marked_static_video(&mut conn, feed_id, linked_feed_ids).await?)
    }

    async fn validate_static_video_feed_id_in_tx(
        conn: &mut SqliteConnection,
        raw: Option<&str>,
        first_feed_id: &str,
        second_feed_id: &str,
    ) -> DbResult<Option<String>> {
        let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let resolved = CatalogRepo::follow_merged_id_in_tx(&mut *conn, trimmed)
            .await?
            .unwrap_or_else(|| trimmed.to_owned());
        sanitize_static_video_feed_id(Some(&resolved), first_feed_id, second_feed_id).map_or_else(
            || {
                Err(DbError::InvalidInput(
                    "static_video_feed_id must be one of the two linked feeds".to_owned(),
                ))
            },
            |valid| Ok(Some(valid)),
        )
    }

    async fn get_feed_link_view_in_tx(
        conn: &mut SqliteConnection,
        first_feed_id: &str,
        second_feed_id: &str,
    ) -> std::result::Result<Option<FeedLinkView>, sqlx::Error> {
        const SQL: &str =
            concat!(feed_link_view_select_sql!(), " WHERE fl.feed_a_id = ? AND fl.feed_b_id = ?");
        sqlx::query_as(SQL)
            .bind(first_feed_id)
            .bind(second_feed_id)
            .fetch_optional(&mut *conn)
            .await
    }

    /// Rewrites `entry_links` and `feed_links` referencing `dup_resolved` onto `canon_resolved`
    /// during [`CatalogRepo::fold_live_duplicate_in_tx`], canonicalizing pairs, dropping
    /// self-loops, and resolving collisions via LWW HLC (preferring `'rejected'` on equal HLC).
    #[allow(clippy::too_many_lines)]
    pub(crate) async fn rewrite_links_for_merged_entry_in_tx(
        tx: &mut WriteTx<'_>,
        dup_resolved: &str,
        canon_resolved: &str,
        now: UtcDateTime,
    ) -> std::result::Result<(), sqlx::Error> {
        // 1. Rewrite `entry_links`
        let dup_entry_links: Vec<EntryLink> = sqlx::query_as(
            "SELECT entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc
             FROM entry_links
             WHERE entry_a_id = ? OR entry_b_id = ?",
        )
        .bind(dup_resolved)
        .bind(dup_resolved)
        .fetch_all(tx.conn())
        .await?;

        if !dup_entry_links.is_empty() {
            sqlx::query("DELETE FROM entry_links WHERE entry_a_id = ? OR entry_b_id = ?")
                .bind(dup_resolved)
                .bind(dup_resolved)
                .execute(tx.conn())
                .await?;

            // Deduplicate rewritten target edges in case multiple rows collapsed onto the same pair.
            let mut merged_by_pair: HashMap<
                (String, String),
                (UtcDateTime, EntryLinkMergeSnapshot),
            > = HashMap::new();
            for row in dup_entry_links {
                let other_id = if row.entry_a_id == dup_resolved {
                    row.entry_b_id.as_str()
                } else {
                    row.entry_a_id.as_str()
                };
                let Some((first_id, second_id)) = canonical_link_pair(canon_resolved, other_id)
                else {
                    continue;
                };
                let snap = EntryLinkMergeSnapshot {
                    status: row.status,
                    origin: row.origin,
                    confidence: row.confidence,
                    updated_at: row.updated_at,
                    hlc: row.hlc,
                };
                merged_by_pair
                    .entry((first_id, second_id))
                    .and_modify(|(created, cur)| {
                        *created = (*created).min(row.created_at);
                        let outcome = resolve_merged_entry_link(Some(cur), &snap, now, true);
                        *cur = outcome.state;
                    })
                    .or_insert((row.created_at, snap));
            }

            let mut sorted_pairs: Vec<((String, String), (UtcDateTime, EntryLinkMergeSnapshot))> =
                merged_by_pair.into_iter().collect();
            sorted_pairs.sort_by(|(k1, _), (k2, _)| k1.cmp(k2));

            for ((first_id, second_id), (created_at, incoming_snap)) in sorted_pairs {
                let existing: Option<EntryLink> = sqlx::query_as(
                    "SELECT entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc
                     FROM entry_links
                     WHERE entry_a_id = ? AND entry_b_id = ?",
                )
                .bind(&first_id)
                .bind(&second_id)
                .fetch_optional(tx.conn())
                .await?;

                match existing {
                    None => {
                        let preserved_hlc = if incoming_snap.hlc.trim().is_empty() {
                            tx.next_hlc().await?
                        } else {
                            incoming_snap.hlc.trim().to_owned()
                        };
                        sqlx::query(
                            "INSERT INTO entry_links
                             (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc)
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        )
                        .bind(&first_id)
                        .bind(&second_id)
                        .bind(incoming_snap.status)
                        .bind(incoming_snap.origin)
                        .bind(sanitize_link_confidence(incoming_snap.confidence))
                        .bind(created_at)
                        .bind(incoming_snap.updated_at)
                        .bind(&preserved_hlc)
                        .execute(tx.conn())
                        .await?;
                    }
                    Some(ex) => {
                        let ex_snap = EntryLinkMergeSnapshot {
                            status: ex.status,
                            origin: ex.origin,
                            confidence: ex.confidence,
                            updated_at: ex.updated_at,
                            hlc: ex.hlc,
                        };
                        let outcome =
                            resolve_merged_entry_link(Some(&ex_snap), &incoming_snap, now, true);
                        if outcome.changed {
                            let preserved_hlc = if outcome.state.hlc.trim().is_empty() {
                                tx.next_hlc().await?
                            } else {
                                outcome.state.hlc.trim().to_owned()
                            };
                            sqlx::query(
                                "UPDATE entry_links
                                 SET status = ?, origin = ?, confidence = ?, updated_at = ?, hlc = ?
                                 WHERE entry_a_id = ? AND entry_b_id = ?",
                            )
                            .bind(outcome.state.status)
                            .bind(outcome.state.origin)
                            .bind(outcome.state.confidence)
                            .bind(outcome.state.updated_at)
                            .bind(&preserved_hlc)
                            .bind(&first_id)
                            .bind(&second_id)
                            .execute(tx.conn())
                            .await?;
                        }
                    }
                }
            }
        }

        // 2. Rewrite `feed_links`
        let dup_feed_links: Vec<FeedLink> = sqlx::query_as(
            "SELECT feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc
             FROM feed_links
             WHERE feed_a_id = ? OR feed_b_id = ? OR static_video_feed_id = ?",
        )
        .bind(dup_resolved)
        .bind(dup_resolved)
        .bind(dup_resolved)
        .fetch_all(tx.conn())
        .await?;

        if !dup_feed_links.is_empty() {
            sqlx::query(
                "DELETE FROM feed_links
                 WHERE feed_a_id = ? OR feed_b_id = ? OR static_video_feed_id = ?",
            )
            .bind(dup_resolved)
            .bind(dup_resolved)
            .bind(dup_resolved)
            .execute(tx.conn())
            .await?;

            let mut merged_by_pair: HashMap<
                (String, String),
                (UtcDateTime, FeedLinkMergeSnapshot),
            > = HashMap::new();
            for row in dup_feed_links {
                let raw_first = if row.feed_a_id == dup_resolved {
                    canon_resolved
                } else {
                    row.feed_a_id.as_str()
                };
                let raw_second = if row.feed_b_id == dup_resolved {
                    canon_resolved
                } else {
                    row.feed_b_id.as_str()
                };
                let Some((first_id, second_id)) = canonical_link_pair(raw_first, raw_second) else {
                    continue;
                };
                let remapped_static = row
                    .static_video_feed_id
                    .map(|s| if s == dup_resolved { canon_resolved.to_owned() } else { s });
                let clean_static = sanitize_static_video_feed_id(
                    remapped_static.as_deref(),
                    &first_id,
                    &second_id,
                );
                let snap = FeedLinkMergeSnapshot {
                    status: row.status,
                    origin: row.origin,
                    static_video_feed_id: clean_static,
                    updated_at: row.updated_at,
                    hlc: row.hlc,
                };
                merged_by_pair
                    .entry((first_id.clone(), second_id.clone()))
                    .and_modify(|(created, cur)| {
                        *created = (*created).min(row.created_at);
                        let outcome = resolve_merged_feed_link(
                            Some(cur),
                            &snap,
                            &first_id,
                            &second_id,
                            now,
                            true,
                        );
                        *cur = outcome.state;
                    })
                    .or_insert((row.created_at, snap));
            }

            let mut sorted_pairs: Vec<((String, String), (UtcDateTime, FeedLinkMergeSnapshot))> =
                merged_by_pair.into_iter().collect();
            sorted_pairs.sort_by(|(k1, _), (k2, _)| k1.cmp(k2));

            for ((first_id, second_id), (created_at, incoming_snap)) in sorted_pairs {
                let valid_feed_count: i64 = sqlx::query_scalar(
                    "SELECT COUNT(*) FROM feed_sources WHERE collection_id IN (?, ?)",
                )
                .bind(&first_id)
                .bind(&second_id)
                .fetch_one(tx.conn())
                .await?;
                if valid_feed_count != 2 {
                    continue;
                }

                let existing: Option<FeedLink> = sqlx::query_as(
                    "SELECT feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc
                     FROM feed_links
                     WHERE feed_a_id = ? AND feed_b_id = ?",
                )
                .bind(&first_id)
                .bind(&second_id)
                .fetch_optional(tx.conn())
                .await?;

                match existing {
                    None => {
                        let preserved_hlc = if incoming_snap.hlc.trim().is_empty() {
                            tx.next_hlc().await?
                        } else {
                            incoming_snap.hlc.trim().to_owned()
                        };
                        sqlx::query(
                            "INSERT INTO feed_links
                             (feed_a_id, feed_b_id, status, origin, static_video_feed_id, created_at, updated_at, hlc)
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        )
                        .bind(&first_id)
                        .bind(&second_id)
                        .bind(incoming_snap.status)
                        .bind(incoming_snap.origin)
                        .bind(incoming_snap.static_video_feed_id.as_deref())
                        .bind(created_at)
                        .bind(incoming_snap.updated_at)
                        .bind(&preserved_hlc)
                        .execute(tx.conn())
                        .await?;
                    }
                    Some(ex) => {
                        let ex_snap = FeedLinkMergeSnapshot {
                            status: ex.status,
                            origin: ex.origin,
                            static_video_feed_id: ex.static_video_feed_id,
                            updated_at: ex.updated_at,
                            hlc: ex.hlc,
                        };
                        let outcome = resolve_merged_feed_link(
                            Some(&ex_snap),
                            &incoming_snap,
                            &first_id,
                            &second_id,
                            now,
                            true,
                        );
                        if outcome.changed {
                            let preserved_hlc = if outcome.state.hlc.trim().is_empty() {
                                tx.next_hlc().await?
                            } else {
                                outcome.state.hlc.trim().to_owned()
                            };
                            sqlx::query(
                                "UPDATE feed_links
                                 SET status = ?, origin = ?, static_video_feed_id = ?, updated_at = ?, hlc = ?
                                 WHERE feed_a_id = ? AND feed_b_id = ?",
                            )
                            .bind(outcome.state.status)
                            .bind(outcome.state.origin)
                            .bind(outcome.state.static_video_feed_id.as_deref())
                            .bind(outcome.state.updated_at)
                            .bind(&preserved_hlc)
                            .bind(&first_id)
                            .bind(&second_id)
                            .execute(tx.conn())
                            .await?;
                        }
                    }
                }
            }
        }

        Ok(())
    }

    // --- Stage 2: Simulcast Discovery & Matching Read Queries ---

    /// Lists all live subscribed feeds with title, source type, feed URL, and site URL.
    pub async fn list_scan_feeds(&self) -> DbResult<Vec<ScanFeedRow>> {
        let rows: Vec<ScanFeedRow> = sqlx::query_as(
            "SELECT fs.collection_id AS id,
                    COALESCE(NULLIF(TRIM(fs.feed_title), ''), NULLIF(TRIM(e.title), ''), fs.feed_url) AS title,
                    fs.source_type,
                    fs.feed_url,
                    fs.site_url,
                    e.thumbnail_url
             FROM feed_sources fs
             JOIN entries e ON e.id = fs.collection_id
             WHERE e.merged_into_id IS NULL
             ORDER BY fs.collection_id ASC",
        )
        .fetch_all(self.pool)
        .await?;
        Ok(rows)
    }

    /// Returns `(all_existing_pairs, active_linked_pairs)` from `feed_links` (canonical `(a < b)`).
    pub async fn list_existing_feed_link_pairs(
        &self,
    ) -> DbResult<(HashSet<(String, String)>, HashSet<(String, String)>)> {
        let rows: Vec<(String, String, LinkStatus)> =
            sqlx::query_as("SELECT feed_a_id, feed_b_id, status FROM feed_links")
                .fetch_all(self.pool)
                .await?;
        let mut all_pairs = HashSet::with_capacity(rows.len());
        let mut active_pairs = HashSet::new();
        for (first, second, status) in rows {
            if let Some(pair) = canonical_link_pair(&first, &second) {
                if status == LinkStatus::Linked {
                    active_pairs.insert(pair.clone());
                }
                all_pairs.insert(pair);
            }
        }
        Ok((all_pairs, active_pairs))
    }

    /// Returns `(all_existing_pairs, active_linked_pairs)` from `entry_links` (canonical `(a < b)`).
    pub async fn list_existing_entry_link_pairs(
        &self,
    ) -> DbResult<(HashSet<(String, String)>, HashSet<(String, String)>)> {
        let rows: Vec<(String, String, LinkStatus)> =
            sqlx::query_as("SELECT entry_a_id, entry_b_id, status FROM entry_links")
                .fetch_all(self.pool)
                .await?;
        let mut all_pairs = HashSet::with_capacity(rows.len());
        let mut active_pairs = HashSet::new();
        for (first, second, status) in rows {
            if let Some(pair) = canonical_link_pair(&first, &second) {
                if status == LinkStatus::Linked {
                    active_pairs.insert(pair.clone());
                }
                all_pairs.insert(pair);
            }
        }
        Ok((all_pairs, active_pairs))
    }

    /// Returns `(paired_in_first, paired_in_second)` containing entry IDs that ALREADY have an
    /// active `'linked'` partner between `first_feed_id` and `second_feed_id`.
    pub async fn list_entry_ids_with_active_partner_in_feed(
        &self,
        first_feed_id: &str,
        second_feed_id: &str,
    ) -> DbResult<(HashSet<String>, HashSet<String>)> {
        let rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT ce1.entry_id AS first_entry_id, ce2.entry_id AS second_entry_id
             FROM collection_entries ce1
             JOIN entry_links el ON el.entry_a_id = ce1.entry_id AND el.status = 'linked'
             JOIN collection_entries ce2 ON ce2.collection_id = ? AND ce2.entry_id = el.entry_b_id
             JOIN entries e1 ON e1.id = ce1.entry_id AND e1.merged_into_id IS NULL
             JOIN entries e2 ON e2.id = ce2.entry_id AND e2.merged_into_id IS NULL
             WHERE ce1.collection_id = ?
             UNION ALL
             SELECT ce1.entry_id AS first_entry_id, ce2.entry_id AS second_entry_id
             FROM collection_entries ce1
             JOIN entry_links el ON el.entry_b_id = ce1.entry_id AND el.status = 'linked'
             JOIN collection_entries ce2 ON ce2.collection_id = ? AND ce2.entry_id = el.entry_a_id
             JOIN entries e1 ON e1.id = ce1.entry_id AND e1.merged_into_id IS NULL
             JOIN entries e2 ON e2.id = ce2.entry_id AND e2.merged_into_id IS NULL
             WHERE ce1.collection_id = ?",
        )
        .bind(second_feed_id)
        .bind(first_feed_id)
        .bind(second_feed_id)
        .bind(first_feed_id)
        .fetch_all(self.pool)
        .await?;

        let mut paired_first = HashSet::with_capacity(rows.len());
        let mut paired_second = HashSet::with_capacity(rows.len());
        for (e1, e2) in rows {
            paired_first.insert(e1);
            paired_second.insert(e2);
        }
        Ok((paired_first, paired_second))
    }

    /// Counts live active cross-feed `entry_links` grouped by canonical `(feed_a_id, feed_b_id)`.
    pub async fn count_existing_cross_feed_entry_links(
        &self,
    ) -> DbResult<HashMap<(String, String), usize>> {
        let rows: Vec<(Option<String>, Option<String>)> = sqlx::query_as(
            "SELECT
                 (SELECT ce_a.collection_id
                  FROM collection_entries ce_a
                  JOIN feed_sources fs_a ON fs_a.collection_id = ce_a.collection_id
                  WHERE ce_a.entry_id = el.entry_a_id
                  ORDER BY ce_a.added_at ASC, ce_a.collection_id ASC
                  LIMIT 1) AS feed_a,
                 (SELECT ce_b.collection_id
                  FROM collection_entries ce_b
                  JOIN feed_sources fs_b ON fs_b.collection_id = ce_b.collection_id
                  WHERE ce_b.entry_id = el.entry_b_id
                  ORDER BY ce_b.added_at ASC, ce_b.collection_id ASC
                  LIMIT 1) AS feed_b
             FROM entry_links el
             JOIN entries ea ON ea.id = el.entry_a_id
             JOIN entries eb ON eb.id = el.entry_b_id
             WHERE el.status = 'linked'
               AND ea.merged_into_id IS NULL
               AND eb.merged_into_id IS NULL",
        )
        .fetch_all(self.pool)
        .await?;

        let mut counts: HashMap<(String, String), usize> = HashMap::new();
        for (fa, fb) in rows {
            if let (Some(fa), Some(fb)) = (fa, fb)
                && let Some(pair) = canonical_link_pair(&fa, &fb)
            {
                *counts.entry(pair).or_insert(0) += 1;
            }
        }
        Ok(counts)
    }

    fn new_scan_entry_select_qb() -> QueryBuilder<Sqlite> {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT i.id,
                    i.kind,
                    i.title,
                    i.summary,
                    i.url,
                    i.url_match_key,
                    i.published_at,
                    i.created_at, ",
        );
        qb.push(ENTRY_DURATION_SUBQUERY_SQL_I).push(" AS duration, ");
        qb
    }

    /// Lists live reader-openable feed entries (optionally restricted by feed IDs and/or date range).
    pub async fn list_scan_entries_for_feeds(
        &self,
        restrict_feed_ids: Option<&[String]>,
        min_published: Option<UtcDateTime>,
        max_published: Option<UtcDateTime>,
    ) -> DbResult<Vec<ScanEntryRow>> {
        const NORM_TS_SQL: &str = "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.published_at), '')), strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.created_at), '')))";

        let mut qb = Self::new_scan_entry_select_qb();
        qb.push(
            "ce.collection_id AS feed_id,
                    (ec.content_html_zstd IS NOT NULL
                     OR instr(COALESCE(ec.content_html, ''), 'http') > 0
                     OR instr(COALESCE(i.summary, ''), 'http') > 0) AS has_link_source
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             JOIN entries i ON i.id = ce.entry_id
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.merged_into_id IS NULL
               AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
               AND ",
        )
        .push(IS_LIVE_ITEM_SQL);
        if let Some(fids) = restrict_feed_ids {
            if fids.is_empty() {
                return Ok(Vec::new());
            }
            qb.push(" AND ce.collection_id IN (");
            push_bound_id_list(&mut qb, fids);
            qb.push(")");
        }
        if let Some(min_ts) = min_published {
            qb.push(" AND ")
                .push(NORM_TS_SQL)
                .push(" >= strftime('%Y-%m-%dT%H:%M:%fZ', ")
                .push_bind(min_ts)
                .push(")");
        }
        if let Some(max_ts) = max_published {
            qb.push(" AND ")
                .push(NORM_TS_SQL)
                .push(" <= strftime('%Y-%m-%dT%H:%M:%fZ', ")
                .push_bind(max_ts)
                .push(")");
        }
        qb.push(" ORDER BY ce.collection_id ASC, ce.added_at ASC, i.id ASC");

        Ok(qb.build_query_as::<ScanEntryRow>().fetch_all(self.pool).await?)
    }

    /// Loads decoded `content_html` for a batch of entry IDs (chunked safely for SQLite limits).
    pub async fn load_scan_content_html_map(
        &self,
        entry_ids: &[String],
    ) -> DbResult<HashMap<String, Option<String>>> {
        if entry_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut out = HashMap::with_capacity(entry_ids.len());
        for chunk in entry_ids.chunks(SQLITE_BIND_CHUNK) {
            let mut qb = QueryBuilder::<Sqlite>::new("SELECT ec.entry_id, ");
            qb.push(CONTENT_HTML_VALUE_SQL)
                .push(" AS content_html FROM entry_content ec WHERE ec.entry_id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            let rows: Vec<ScanEntryHtmlRow> = qb.build_query_as().fetch_all(self.pool).await?;
            for row in rows {
                out.insert(row.entry_id, row.content_html);
            }
        }
        Ok(out)
    }

    /// Loads specific live reader-openable entries by ID attributed to `feed_id`.
    pub async fn list_scan_entries_by_ids(
        &self,
        entry_ids: &[String],
        feed_id: &str,
    ) -> DbResult<Vec<ScanEntryRow>> {
        let mut out = Vec::new();
        for chunk in entry_ids.chunks(SQLITE_BIND_CHUNK) {
            let mut qb = Self::new_scan_entry_select_qb();
            qb.push_bind(feed_id)
                .push(
                    " AS feed_id,
                        1 AS has_link_source
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.merged_into_id IS NULL
                   AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
                   AND ",
                )
                .push(IS_LIVE_ITEM_SQL)
                .push(" AND i.id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(") ORDER BY i.id ASC");
            let rows: Vec<ScanEntryRow> = qb.build_query_as().fetch_all(self.pool).await?;
            out.extend(rows);
        }
        Ok(out)
    }

    /// Indexed lookup of live feed entries in other feeds matching any of `keys` on
    /// `entries.url_match_key`.
    pub async fn list_scan_entries_by_url_match_keys(
        &self,
        keys: &[String],
        exclude_feed_id: &str,
    ) -> DbResult<Vec<ScanEntryRow>> {
        let mut out = Vec::new();
        for chunk in keys.chunks(SQLITE_BIND_CHUNK) {
            let mut qb = Self::new_scan_entry_select_qb();
            qb.push(
                "ce.collection_id AS feed_id,
                        0 AS has_link_source
                 FROM entries i
                 JOIN collection_entries ce ON ce.entry_id = i.id
                 JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.merged_into_id IS NULL
                   AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
                   AND ",
            )
            .push(IS_LIVE_ITEM_SQL)
            .push(" AND ce.collection_id != ")
            .push_bind(exclude_feed_id)
            .push(" AND i.url_match_key IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(") ORDER BY ce.collection_id ASC, ce.added_at ASC, i.id ASC");
            let rows: Vec<ScanEntryRow> = qb.build_query_as().fetch_all(self.pool).await?;
            out.extend(rows);
        }
        Ok(out)
    }

    /// Lists bounded recent cross-type entries from other feeds that contain HTTP links in HTML
    /// or summary, ordered deterministically by normalized UTC timestamp descending.
    pub async fn list_recent_link_source_entries(
        &self,
        exclude_feed_id: &str,
        exclude_source_type: FeedType,
        win_start: UtcDateTime,
        win_end: UtcDateTime,
        limit: i64,
    ) -> DbResult<Vec<ScanEntryRow>> {
        const NORM_TS_SQL: &str = "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.published_at), '')), strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(i.created_at), '')))";

        let mut qb = Self::new_scan_entry_select_qb();
        qb.push(
            "ce.collection_id AS feed_id,
                    1 AS has_link_source
             FROM collection_entries ce
             JOIN feed_sources fs ON fs.collection_id = ce.collection_id
             JOIN entries i ON i.id = ce.entry_id
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id
             WHERE i.merged_into_id IS NULL
               AND i.kind IN ('article', 'paper', 'video', 'podcast_episode')
               AND ",
        )
        .push(IS_LIVE_ITEM_SQL)
        .push(" AND ce.collection_id != ")
        .push_bind(exclude_feed_id)
        .push(" AND fs.source_type != ")
        .push_bind(exclude_source_type)
        .push(
            " AND (ec.content_html_zstd IS NOT NULL
                   OR instr(COALESCE(ec.content_html, ''), 'http') > 0
                   OR instr(COALESCE(i.summary, ''), 'http') > 0)
              AND ",
        )
        .push(NORM_TS_SQL)
        .push(" >= strftime('%Y-%m-%dT%H:%M:%fZ', ")
        .push_bind(win_start)
        .push(") AND ")
        .push(NORM_TS_SQL)
        .push(" <= strftime('%Y-%m-%dT%H:%M:%fZ', ")
        .push_bind(win_end)
        .push(") ORDER BY ")
        .push(NORM_TS_SQL)
        .push(" DESC, ce.collection_id ASC, i.id DESC LIMIT ")
        .push_bind(limit);
        Ok(qb.build_query_as::<ScanEntryRow>().fetch_all(self.pool).await?)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::domain::{
        ArchiveBatchOptions, ArchiveBatchScope, AudioQueuePlacement, ContentType, EntryKind,
        FeedType, InboxState, ItemStatus, ItemStatusFilter,
    };
    use url::Url;

    use super::*;
    use crate::db::{CreateFeedParams, Db, ItemFilter, NewItem, UpsertEntryInput};

    async fn seed_feed_with_item(
        db: &Db,
        feed_type: FeedType,
        feed_url: &str,
        feed_title: &str,
        item_title: &str,
        item_url: &str,
        content_type: ContentType,
    ) -> (String, String) {
        let parsed_feed_url = Url::parse(feed_url).unwrap();
        let feed = db
            .feeds()
            .create_with_params(
                feed_type,
                &parsed_feed_url,
                CreateFeedParams {
                    title: Some(feed_title),
                    poll_interval: 30,
                    show_in_inbox: Some(true),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        let parsed_item_url = Url::parse(item_url).unwrap();
        let item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: item_title,
                url: &parsed_item_url,
                author: Some("Host"),
                published_at: None,
                summary: Some("Summary"),
                content_type,
            })
            .await
            .unwrap();
        (feed.id, item.id)
    }

    #[tokio::test]
    async fn test_link_split_relink_clique_closure_group_cap_and_merge_rewrite() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_, pod_id) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod.example.com/feed.xml",
            "My Pod",
            "Episode 1",
            "https://pod.example.com/ep1",
            ContentType::Audio,
        )
        .await;
        let (_, yt_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
            "My YT",
            "Episode 1 Video",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ContentType::Video,
        )
        .await;
        let (_, web_id) = seed_feed_with_item(
            &db,
            FeedType::Rss,
            "https://blog.example.com/rss.xml",
            "My Blog",
            "Episode 1 Notes",
            "https://blog.example.com/ep1",
            ContentType::Article,
        )
        .await;

        // Self-link rejected
        assert!(matches!(
            db.simulcast().link_entries(&pod_id, &pod_id, EntryLinkOrigin::Manual, None).await,
            Err(DbError::InvalidInput(_))
        ));

        // Non-reader-openable catalog book rejected
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(matches!(
            db.simulcast().link_entries(&pod_id, &book.id, EntryLinkOrigin::Manual, None).await,
            Err(DbError::InvalidInput(_))
        ));

        // Bare catalog stub (reader-openable kind `Article` without reader state/content/want/list,
        // failing `IS_LIVE_ITEM_SQL`) is rejected by both `link_entries` and `unlink_entry_pair`.
        let bare_article = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Bare Catalog Article".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        assert!(matches!(
            db.simulcast()
                .link_entries(&pod_id, &bare_article.id, EntryLinkOrigin::Manual, None)
                .await,
            Err(DbError::InvalidInput(_))
        ));
        assert!(matches!(
            db.simulcast().unlink_entry_pair(&pod_id, &bare_article.id).await,
            Err(DbError::InvalidInput(_))
        ));
        assert!(matches!(
            db.simulcast().unlink_entry_pair(&pod_id, &book.id).await,
            Err(DbError::InvalidInput(_))
        ));

        // 1. Link Pod <-> YT, then link Pod <-> Web => 3-way clique closure links YT <-> Web!
        let l1 = db
            .simulcast()
            .link_entries(&pod_id, &yt_id, EntryLinkOrigin::AutoMatch, Some(0.92))
            .await
            .unwrap();
        assert_eq!(l1.resolved_entry_id, pod_id);
        assert_eq!(l1.link.status, LinkStatus::Linked);
        assert_eq!(l1.link.origin, EntryLinkOrigin::AutoMatch);
        assert_eq!(l1.link.confidence, Some(0.92));

        let _ = db
            .simulcast()
            .link_entries(&pod_id, &web_id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();

        let yt_siblings = db.simulcast().list_linked_entries(&yt_id).await.unwrap();
        let yt_sib_ids: Vec<&str> = yt_siblings.iter().map(|s| s.entry_id.as_str()).collect();
        assert_eq!(yt_sib_ids.len(), 2);
        assert!(yt_sib_ids.contains(&pod_id.as_str()));
        assert!(yt_sib_ids.contains(&web_id.as_str()));

        // 2. Split Pod from group -> Pod has 0 links, while YT <-> Web remain linked!
        let split_out = db.simulcast().split_entry_from_group(&pod_id).await.unwrap();
        assert_eq!(split_out.resolved_entry_id, pod_id);
        assert_eq!(split_out.split_count, 2);
        assert!(db.simulcast().list_linked_entries(&pod_id).await.unwrap().is_empty());
        let yt_after_split = db.simulcast().list_linked_entries(&yt_id).await.unwrap();
        assert_eq!(yt_after_split.len(), 1);
        assert_eq!(yt_after_split[0].entry_id, web_id);

        // 3. Auto re-link over rejected edge fails with Conflict, while Manual re-link cleanly
        //    re-closes the full symmetric clique {Pod, YT, Web}!
        assert!(matches!(
            db.simulcast()
                .link_entries(&pod_id, &yt_id, EntryLinkOrigin::AutoMatch, Some(0.99))
                .await,
            Err(DbError::Conflict(_))
        ));
        let _ = db
            .simulcast()
            .link_entries(&pod_id, &yt_id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        let pod_siblings = db.simulcast().list_linked_entries(&pod_id).await.unwrap();
        assert_eq!(
            pod_siblings.len(),
            2,
            "manual re-link into a linked clique closes the full symmetric group"
        );

        // 3b. `unlink_entry_pair(pod, web)` cleanly removes `web` from `{pod, yt, web}` without
        //     leaving an asymmetric 2-hop chain (`yt` also drops `web`, `pod <-> yt` remain linked).
        let unlinked_canon = db.simulcast().unlink_entry_pair(&pod_id, &web_id).await.unwrap();
        assert_eq!(unlinked_canon, pod_id);
        assert!(db.simulcast().list_linked_entries(&web_id).await.unwrap().is_empty());
        let yt_after_unlink = db.simulcast().list_linked_entries(&yt_id).await.unwrap();
        assert_eq!(yt_after_unlink.len(), 1);
        assert_eq!(yt_after_unlink[0].entry_id, pod_id);

        // Re-link `web` manually so group size returns to 3 for cap testing below.
        let _ = db
            .simulcast()
            .link_entries(&pod_id, &web_id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();

        // 4. Enforce MAX_SIMULCAST_GROUP_SIZE (6)
        let mut extra_ids = Vec::new();
        for idx in 0..5 {
            let url = Url::parse(&format!("https://extra.example.com/post-{idx}")).unwrap();
            let item = db
                .items()
                .create(&NewItem {
                    feed_id: None,
                    title: &format!("Extra {idx}"),
                    url: &url,
                    author: None,
                    published_at: None,
                    summary: None,
                    content_type: ContentType::Article,
                })
                .await
                .unwrap();
            extra_ids.push(item.id);
        }
        // Group currently has {yt_id, pod_id, web_id} (size 3). Link 3 more -> size 6 OK.
        for extra in &extra_ids[..3] {
            db.simulcast()
                .link_entries(&yt_id, extra, EntryLinkOrigin::Manual, None)
                .await
                .unwrap();
        }
        // 7th entry exceeds MAX_SIMULCAST_GROUP_SIZE -> InvalidInput!
        assert!(matches!(
            db.simulcast().link_entries(&yt_id, &extra_ids[3], EntryLinkOrigin::Manual, None).await,
            Err(DbError::InvalidInput(_))
        ));

        // 5. fold_live_duplicate_in_tx rewrites entry_links onto canonical and drops self-loops
        let dup_url = Url::parse("https://dup.example.com/item").unwrap();
        let dup_item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Dup Item",
                url: &dup_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let canon_url = Url::parse("https://canon.example.com/item").unwrap();
        let canon_item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Canon Item",
                url: &canon_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();
        let peer_url = Url::parse("https://peer.example.com/item").unwrap();
        let peer_item = db
            .items()
            .create(&NewItem {
                feed_id: None,
                title: "Peer Item",
                url: &peer_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Video,
            })
            .await
            .unwrap();
        db.simulcast()
            .link_entries(&dup_item.id, &peer_item.id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();
        // Stamp an older historical HLC/updated_at onto `(dup, peer)` to verify M5a:
        // merge rewrite must preserve original HLC & updated_at rather than inflating to `now`.
        let historical_hlc = "001700000000000-0001-old-peer";
        let historical_ts = "2024-01-15T12:00:00+00:00";
        let (dup_min, dup_max) = canonical_link_pair(&dup_item.id, &peer_item.id).unwrap();
        sqlx::query(
            "UPDATE entry_links SET hlc = ?, updated_at = ? WHERE entry_a_id = ? AND entry_b_id = ?",
        )
        .bind(historical_hlc)
        .bind(historical_ts)
        .bind(&dup_min)
        .bind(&dup_max)
        .execute(db.pool())
        .await
        .unwrap();
        // Insert a direct raw `(dup, canon)` edge (without clique-closing `(canon, peer)`) to also
        // verify self-loops are cleanly dropped upon merge while `(dup, peer) -> (canon, peer)`
        // inserts with preserved `historical_hlc`!
        let (self_min, self_max) = canonical_link_pair(&dup_item.id, &canon_item.id).unwrap();
        sqlx::query(
            "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, created_at, updated_at, hlc)
             VALUES (?, ?, 'linked', 'manual', ?, ?, ?)",
        )
        .bind(&self_min)
        .bind(&self_max)
        .bind(historical_ts)
        .bind(historical_ts)
        .bind(historical_hlc)
        .execute(db.pool())
        .await
        .unwrap();

        db.catalog().merge_entries(&dup_item.id, &canon_item.id).await.unwrap();
        let canon_links = db.simulcast().list_linked_entries(&canon_item.id).await.unwrap();
        assert_eq!(canon_links.len(), 1);
        assert_eq!(canon_links[0].entry_id, peer_item.id);
        let (canon_min, canon_max) = canonical_link_pair(&canon_item.id, &peer_item.id).unwrap();
        let (rewritten_hlc, rewritten_updated): (String, String) = sqlx::query_as(
            "SELECT hlc, updated_at FROM entry_links WHERE entry_a_id = ? AND entry_b_id = ?",
        )
        .bind(&canon_min)
        .bind(&canon_max)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(
            rewritten_hlc, historical_hlc,
            "merge rewrite must preserve historical HLC without inflating to now"
        );
        assert_eq!(rewritten_updated, historical_ts);
        let leftover_dup_links: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entry_links WHERE entry_a_id = ? OR entry_b_id = ?",
        )
        .bind(&dup_item.id)
        .bind(&dup_item.id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(leftover_dup_links, 0);
    }

    #[tokio::test]
    async fn test_inbox_dedup_hidden_podcast_suppression_per_feed_and_capability_filters() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (pod_feed, pod_id) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod2.example.com/feed.xml",
            "Pod Show",
            "Episode 42",
            "https://pod2.example.com/ep42",
            ContentType::Audio,
        )
        .await;
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:ep42', ?, 'audio', 'https://cdn.example.com/ep42.mp3', 1800)",
        )
        .bind(&pod_id)
        .execute(db.pool())
        .await
        .unwrap();

        let (yt_feed, yt_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC2234567890123456789012",
            "YT Show",
            "Episode 42 Video",
            "https://www.youtube.com/watch?v=9bZkp7q19f0",
            ContentType::Video,
        )
        .await;

        // Before link: Global Inbox has 2 items
        assert_eq!(db.items().count_unread().await.unwrap(), 2);

        // Link Podcast + YouTube
        db.simulcast().link_entries(&pod_id, &yt_id, EntryLinkOrigin::Manual, None).await.unwrap();

        // Global Inbox collapses to 1 item (Podcast primary) with dual-format hints!
        let global_inbox = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(global_inbox.len(), 1);
        assert_eq!(global_inbox[0].id, pod_id);
        assert_eq!(global_inbox[0].linked_count, 1);
        assert!(global_inbox[0].has_linked_video);
        assert!(!global_inbox[0].has_linked_audio);
        assert_eq!(db.items().count_unread().await.unwrap(), 1);

        // Global Inbox filtered by content_type = Video surfaces Podcast primary (group has video!)
        let video_global = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                content_type: Some(ContentType::Video),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(video_global.len(), 1);
        assert_eq!(video_global[0].id, pod_id);

        // Per-feed view of YouTube feed does NOT shadow and supports has_audio / podcast_only filters!
        let yt_feed_items = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                feed_id: Some(yt_feed.clone()),
                has_audio: Some(true),
                podcast_only: Some(true),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(yt_feed_items.len(), 1);
        assert_eq!(yt_feed_items[0].id, yt_id);
        assert_eq!(yt_feed_items[0].linked_count, 1);
        assert!(yt_feed_items[0].has_linked_audio);

        // Q2 rule: hide Podcast feed from Global Inbox (`show_in_inbox = 0`), keep YouTube `show_in_inbox = 1`.
        // The linked group MUST stay hidden from Global Inbox while remaining visible per-feed and in Audio Up Next!
        sqlx::query("UPDATE feed_sources SET show_in_inbox = 0 WHERE collection_id = ?")
            .bind(&pod_feed)
            .execute(db.pool())
            .await
            .unwrap();
        db.audio_queue().add_to_audio_queue(&pod_id, AudioQueuePlacement::End, None).await.unwrap();

        let hidden_global = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            hidden_global.is_empty(),
            "hidden Podcast primary must suppress linked YouTube in Global Inbox (Q2 rule)"
        );
        assert_eq!(db.items().count_unread().await.unwrap(), 0);

        // Per-feed views still show both items!
        let yt_direct = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                feed_id: Some(yt_feed.clone()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(yt_direct.len(), 1);
        assert_eq!(yt_direct[0].id, yt_id);

        let pod_direct = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                feed_id: Some(pod_feed.clone()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(pod_direct.len(), 1);
        assert_eq!(pod_direct[0].id, pod_id);

        // Audio Up Next still contains the hidden podcast episode!
        let queue = db.audio_queue().list_audio_queue().await.unwrap();
        assert_eq!(queue.len(), 1);
        assert_eq!(queue[0].id, pod_id);
    }

    #[tokio::test]
    async fn test_group_triage_finished_dismissed_mark_new_unfinish_and_non_destructive_split() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (pod_feed, pod_id) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod3.example.com/feed.xml",
            "Pod Triage",
            "Ep Triage",
            "https://pod3.example.com/ep1",
            ContentType::Audio,
        )
        .await;
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:triage1', ?, 'audio', 'https://cdn.example.com/triage1.mp3', 1200)",
        )
        .bind(&pod_id)
        .execute(db.pool())
        .await
        .unwrap();

        let (yt_feed, yt_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC3234567890123456789012",
            "YT Triage",
            "Ep Triage YT",
            "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            ContentType::Video,
        )
        .await;

        db.simulcast().link_entries(&pod_id, &yt_id, EntryLinkOrigin::Manual, None).await.unwrap();
        db.audio_queue().add_to_audio_queue(&pod_id, AudioQueuePlacement::End, None).await.unwrap();

        // 1. Dismiss YouTube ONLY -> Podcast inherits dismissed state non-destructively!
        assert!(db.items().dismiss(&yt_id).await.unwrap());
        let pod_view = db.items().get(&pod_id).await.unwrap().unwrap();
        assert_eq!(pod_view.status, ItemStatus::Archived);
        assert_eq!(
            pod_view.inbox_state,
            InboxState::Unread,
            "untouched sibling raw inbox_state must stay unread for lossless split"
        );
        assert_eq!(db.feeds().get(&pod_feed).await.unwrap().unwrap().unread_count, 0);
        assert_eq!(db.feeds().get(&yt_feed).await.unwrap().unwrap().unread_count, 0);
        assert!(db.audio_queue().list_audio_queue().await.unwrap().is_empty());

        // 2. Split -> untouched Podcast recovers cleanly to Unread + reappears in Audio Up Next!
        db.simulcast().split_entry_from_group(&yt_id).await.unwrap();
        let pod_after_split = db.items().get(&pod_id).await.unwrap().unwrap();
        assert_eq!(pod_after_split.status, ItemStatus::Unread);
        assert_eq!(db.feeds().get(&pod_feed).await.unwrap().unwrap().unread_count, 1);
        assert_eq!(db.audio_queue().list_audio_queue().await.unwrap().len(), 1);

        // 3. Re-link (YouTube is still dismissed) -> Mark New (`unarchive`) on Podcast clears
        //    dismissed state on YouTube too!
        db.simulcast().link_entries(&pod_id, &yt_id, EntryLinkOrigin::Manual, None).await.unwrap();
        assert_eq!(db.items().get(&pod_id).await.unwrap().unwrap().status, ItemStatus::Archived);
        assert!(db.items().unarchive(&pod_id).await.unwrap());
        assert_eq!(db.items().get(&pod_id).await.unwrap().unwrap().status, ItemStatus::Unread);
        assert_eq!(db.items().get(&yt_id).await.unwrap().unwrap().status, ItemStatus::Unread);
        assert_eq!(db.feeds().get(&pod_feed).await.unwrap().unwrap().unread_count, 1);
        assert_eq!(db.feeds().get(&yt_feed).await.unwrap().unwrap().unread_count, 1);

        // 4. Finish Podcast -> YouTube inherits is_finished, feed unread counts drop to 0,
        //    Podcast is removed from Audio Up Next, and finishing YouTube again creates ZERO
        //    duplicate Diary rows!
        let _ = db.items().finish_reader_item(&pod_id, Some("Great episode")).await.unwrap();
        assert!(db.items().get(&yt_id).await.unwrap().unwrap().is_finished);
        assert_eq!(db.feeds().get(&yt_feed).await.unwrap().unwrap().unread_count, 0);
        assert!(db.audio_queue().list_audio_queue().await.unwrap().is_empty());

        let _ = db.items().finish_reader_item(&yt_id, None).await.unwrap();
        let consumed_rows: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM consumption_log WHERE entry_id IN (?, ?) AND status = 'consumed'",
        )
        .bind(&pod_id)
        .bind(&yt_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(consumed_rows, 1, "group finish must never duplicate Diary rows");

        // 5. Unfinish from YouTube clears Podcast's consumed log AND restores Podcast to unread!
        assert!(db.items().unfinish_reader_item(&yt_id).await.unwrap());
        assert!(!db.items().get(&pod_id).await.unwrap().unwrap().is_finished);
        assert!(!db.items().get(&yt_id).await.unwrap().unwrap().is_finished);
        assert_eq!(db.items().get(&pod_id).await.unwrap().unwrap().status, ItemStatus::Unread);
        assert_eq!(db.items().get(&yt_id).await.unwrap().unwrap().status, ItemStatus::Unread);

        // 6. Batch dismiss AllUnread only mutates primary representative (count == 1)
        let batch_outcome = db
            .items()
            .archive_batch(&ArchiveBatchScope::AllUnread, ArchiveBatchOptions::default())
            .await
            .unwrap();
        assert_eq!(batch_outcome.archived_count, 1);
        assert_eq!(batch_outcome.archived_ids, vec![pod_id.clone()]);
        assert_eq!(batch_outcome.protected_count, 0);
        let yt_raw: InboxState =
            sqlx::query_scalar("SELECT inbox_state FROM entry_state WHERE entry_id = ?")
                .bind(&yt_id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert_eq!(yt_raw, InboxState::Unread, "shadowed sibling raw state stays untouched");
    }

    #[tokio::test]
    async fn test_feed_links_crud_and_static_video_flag() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (pod_feed, _) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod4.example.com/feed.xml",
            "Pod Four",
            "Ep",
            "https://pod4.example.com/ep1",
            ContentType::Audio,
        )
        .await;
        let (yt_feed, _) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC4234567890123456789012",
            "YT Four",
            "Vid",
            "https://www.youtube.com/watch?v=M7lc1UVf-VE",
            ContentType::Video,
        )
        .await;

        // Invalid static_video_feed_id rejected
        assert!(matches!(
            db.simulcast()
                .link_feeds(&pod_feed, &yt_feed, FeedLinkOrigin::Manual, Some("unrelated"))
                .await,
            Err(DbError::InvalidInput(_))
        ));

        let linked = db
            .simulcast()
            .link_feeds(&yt_feed, &pod_feed, FeedLinkOrigin::Manual, Some(&yt_feed))
            .await
            .unwrap();
        assert!(linked.feed_a_id < linked.feed_b_id);
        assert_eq!(linked.status, LinkStatus::Linked);
        assert_eq!(linked.static_video_feed_id.as_deref(), Some(yt_feed.as_str()));

        assert!(
            db.simulcast()
                .is_feed_marked_static_video_for_group(&yt_feed, std::slice::from_ref(&pod_feed))
                .await
                .unwrap()
        );
        assert!(
            !db.simulcast()
                .is_feed_marked_static_video_for_group(&pod_feed, std::slice::from_ref(&yt_feed))
                .await
                .unwrap()
        );

        let cleared = db.simulcast().update_feed_link(&pod_feed, &yt_feed, None).await.unwrap();
        assert_eq!(cleared.static_video_feed_id, None);
        assert!(
            !db.simulcast()
                .is_feed_marked_static_video_for_group(&yt_feed, std::slice::from_ref(&pod_feed))
                .await
                .unwrap()
        );

        assert_eq!(db.simulcast().list_feed_links().await.unwrap().len(), 1);
        assert!(db.simulcast().unlink_feeds(&pod_feed, &yt_feed).await.unwrap());
        assert_eq!(db.simulcast().list_feed_links().await.unwrap(), Vec::new());

        // M5b: re-link feeds, create catalog history on `pod_feed` so feed delete preserves the
        // `entries` row, and confirm deleting `pod_feed` cascades & deletes the `feed_links` row!
        let _ = db
            .simulcast()
            .link_feeds(&pod_feed, &yt_feed, FeedLinkOrigin::Manual, Some(&yt_feed))
            .await
            .unwrap();
        let _ = db
            .catalog()
            .log_consumption(&pod_feed, crate::db::ConsumptionStatus::Started, None, None)
            .await
            .unwrap();
        assert!(db.feeds().delete(&pod_feed).await.unwrap());
        let remaining_feed_links: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM feed_links")
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(
            remaining_feed_links, 0,
            "deleting a feed with catalog history must cascade-delete its feed_links rows"
        );
    }

    #[tokio::test]
    async fn test_b1_b2_want_isolation_all_content_types_orthogonal_filters_and_tag_counts() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        // B1: Manually saved Want article (`inbox_state = 'none'`) linked to a Feed YouTube item
        // must NEVER shadow or hide the Feed YouTube item from Global Inbox!
        let (_yt_feed, yt_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC5234567890123456789012",
            "Quantum Channel",
            "Quantum Gravity Explained",
            "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            ContentType::Video,
        )
        .await;
        let (manual_art, _) = db
            .items()
            .save_manual_input_with_tags(&crate::db::ManualItemInput {
                title: "Quantum Companion Essay",
                url: &Url::parse("https://notes.example.com/quantum").unwrap(),
                content_html: Some("<p>Detailed companion paper notes.</p>"),
                summary: Some("Companion essay"),
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Paper,
                tags: &[],
            })
            .await
            .unwrap();
        db.simulcast()
            .link_entries(&manual_art.id, &yt_id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();

        let inbox_after_want_link = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(
            inbox_after_want_link.len(),
            1,
            "manual Want item (inbox_state='none') must never hide a Feed Inbox item"
        );
        assert_eq!(inbox_after_want_link[0].id, yt_id);
        assert_eq!(db.items().count_unread().await.unwrap(), 1);

        // B2a: ContentType::Paper filter matches the YouTube feed item via linked Paper sibling!
        let paper_inbox = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                content_type: Some(ContentType::Paper),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(paper_inbox.len(), 1);
        assert_eq!(paper_inbox[0].id, yt_id);

        // Now add a Podcast feed item linked to a second YouTube feed item to test orthogonal
        // filters (`in_progress_only`, `search`, `is_favorite`, `tag_id`) and `TagRepo`.
        let (pod_feed, pod_id) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod5.example.com/feed.xml",
            "Physics Pod",
            "Episode 300",
            "https://pod5.example.com/ep300",
            ContentType::Audio,
        )
        .await;
        let (_physics_vid_feed, physics_vid_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC6234567890123456789012",
            "Physics YT",
            "Holographic Principle Deep Dive",
            "https://www.youtube.com/watch?v=ScMzIvxBSi4",
            ContentType::Video,
        )
        .await;
        db.simulcast()
            .link_entries(&pod_id, &physics_vid_id, EntryLinkOrigin::Manual, None)
            .await
            .unwrap();

        // B2: `in_progress_only = Some(true)` surfaces YouTube (progress = 0.45) even though
        // higher-ranked Podcast has progress = 0.0!
        db.items()
            .update(
                &physics_vid_id,
                None,
                Some(true),
                Some(0.45),
                crate::db::ReadAtPatch::Unchanged,
            )
            .await
            .unwrap();
        let in_prog = db
            .items()
            .list_filtered(&ItemFilter { in_progress_only: Some(true), ..Default::default() })
            .await
            .unwrap();
        assert_eq!(in_prog.len(), 1);
        assert_eq!(in_prog[0].id, physics_vid_id);
        assert!((in_prog[0].read_progress - 0.45).abs() < 1e-6);

        // If BOTH are in progress, global list deduplicates to 1 row (Podcast primary).
        db.items()
            .update(&pod_id, None, None, Some(0.30), crate::db::ReadAtPatch::Unchanged)
            .await
            .unwrap();
        let both_prog = db
            .items()
            .list_filtered(&ItemFilter { in_progress_only: Some(true), ..Default::default() })
            .await
            .unwrap();
        assert_eq!(both_prog.len(), 1);
        assert_eq!(both_prog[0].id, pod_id);

        // B2: `search` in Global Inbox matches shadowed YouTube title `"Holographic"`!
        let search_inbox = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                search: Some("Holographic".to_owned()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(search_inbox.len(), 1);
        assert_eq!(search_inbox[0].id, physics_vid_id);

        // Q2 preserved during `search`: hiding Podcast feed (`show_in_inbox = 0`) suppresses
        // `"Holographic"` in Global Inbox!
        sqlx::query("UPDATE feed_sources SET show_in_inbox = 0 WHERE collection_id = ?")
            .bind(&pod_feed)
            .execute(db.pool())
            .await
            .unwrap();
        let hidden_search = db
            .items()
            .list_filtered(&ItemFilter {
                inbox_only: Some(true),
                search: Some("Holographic".to_owned()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(
            hidden_search.is_empty(),
            "hidden podcast feed must suppress linked YouTube during Global Inbox search"
        );

        // B2: `TagRepo` unread_count matches `list_filtered(tag_id, status=Unread)`.
        let tag = db.tags().add_named_to_item(&physics_vid_id, "physics").await.unwrap();
        assert_eq!(tag.unread_count, 1);
        // Tagging Podcast too deduplicates count to 1 (matching list_filtered!).
        db.tags().add_to_item(&pod_id, &tag.id).await.unwrap();
        assert_eq!(db.tags().get(&tag.id).await.unwrap().unwrap().unread_count, 1);
        let tag_items = db
            .items()
            .list_filtered(&ItemFilter {
                tag_id: Some(tag.id.clone()),
                status: Some(ItemStatusFilter::Unread),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(tag_items.len(), 1);
        assert_eq!(tag_items[0].id, pod_id);

        // Finishing Podcast drops tag unread_count to 0!
        let _ = db.items().finish_reader_item(&pod_id, None).await.unwrap();
        assert_eq!(db.tags().get(&tag.id).await.unwrap().unwrap().unread_count, 0);
    }

    #[tokio::test]
    async fn test_m2_connected_component_bfs_cap_two_hop_symmetry_and_fts_candidates() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let mut ids = Vec::new();
        for idx in 0..7 {
            let item = db
                .items()
                .create(&NewItem {
                    feed_id: None,
                    title: &format!("Chain Node {idx} UniqueToken{idx}"),
                    url: &Url::parse(&format!("https://chain.example.com/n/{idx}")).unwrap(),
                    author: None,
                    published_at: None,
                    summary: None,
                    content_type: ContentType::Article,
                })
                .await
                .unwrap();
            ids.push(item.id);
        }

        // Simulate concurrent peer-synced 2-hop chain: `ids[0] -- ids[1] -- ids[2]`
        // without materialized `(ids[0], ids[2])` edge.
        let now = now_utc();
        for (x, y) in [(&ids[0], &ids[1]), (&ids[1], &ids[2])] {
            let (ca, cb) = canonical_link_pair(x, y).unwrap();
            sqlx::query(
                "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, created_at, updated_at, hlc)
                 VALUES (?, ?, 'linked', 'manual', ?, ?, '001780000000001-0001-peer')",
            )
            .bind(&ca)
            .bind(&cb)
            .bind(now)
            .bind(now)
            .execute(db.pool())
            .await
            .unwrap();
        }

        // Depth-2 BFS resolves symmetric group `{0, 1, 2}` from EVERY node!
        let from_0: Vec<String> = db
            .simulcast()
            .list_linked_entries(&ids[0])
            .await
            .unwrap()
            .into_iter()
            .map(|s| s.entry_id)
            .collect();
        assert_eq!(from_0.len(), 2);
        assert!(from_0.contains(&ids[1]) && from_0.contains(&ids[2]));

        // Simulate second non-clique chain `{ids[3] -- ids[4] -- ids[5] -- ids[6]}` (size 4).
        for (x, y) in [(&ids[3], &ids[4]), (&ids[4], &ids[5]), (&ids[5], &ids[6])] {
            let (ca, cb) = canonical_link_pair(x, y).unwrap();
            sqlx::query(
                "INSERT INTO entry_links (entry_a_id, entry_b_id, status, origin, created_at, updated_at, hlc)
                 VALUES (?, ?, 'linked', 'manual', ?, ?, '001780000000002-0001-peer')",
            )
            .bind(&ca)
            .bind(&cb)
            .bind(now)
            .bind(now)
            .execute(db.pool())
            .await
            .unwrap();
        }

        // Trying to link `ids[0]` (component size 3) to `ids[3]` (component size 4) -> total 7 > 6
        // must be rejected by full connected-component BFS cap!
        assert!(matches!(
            db.simulcast().link_entries(&ids[0], &ids[3], EntryLinkOrigin::Manual, None).await,
            Err(DbError::InvalidInput(_))
        ));

        // Minor 10: `search_link_candidates` uses FTS5, excludes 2-hop siblings, and caps >256-char query.
        let found =
            db.simulcast().search_link_candidates(&ids[0], Some("UniqueToken4"), 10).await.unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].entry_id, ids[4]);

        let excluded_2hop =
            db.simulcast().search_link_candidates(&ids[0], Some("UniqueToken2"), 10).await.unwrap();
        assert!(excluded_2hop.is_empty(), "2-hop linked sibling must be excluded from candidates");

        let oversized_q = format!("UniqueToken5 {}", "x".repeat(400));
        let capped =
            db.simulcast().search_link_candidates(&ids[0], Some(&oversized_q), 10).await.unwrap();
        assert!(capped.len() <= 10);
    }

    #[tokio::test]
    async fn test_m4_triage_notes_backfill_unfinish_no_requeue_dismiss_reset_catalog_detach_and_archived_count()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let (_pod_feed, pod_id) = seed_feed_with_item(
            &db,
            FeedType::Podcast,
            "https://pod6.example.com/feed.xml",
            "Pod M4",
            "Ep M4",
            "https://pod6.example.com/ep1",
            ContentType::Audio,
        )
        .await;
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, duration)
             VALUES ('enclosure:m4', ?, 'audio', 'https://cdn.example.com/m4.mp3', 900)",
        )
        .bind(&pod_id)
        .execute(db.pool())
        .await
        .unwrap();
        let (_yt_feed, yt_id) = seed_feed_with_item(
            &db,
            FeedType::Youtube,
            "https://www.youtube.com/feeds/videos.xml?channel_id=UC7234567890123456789012",
            "YT M4",
            "Vid M4",
            "https://www.youtube.com/watch?v=kJQP7kiw5Fk",
            ContentType::Video,
        )
        .await;

        db.simulcast().link_entries(&pod_id, &yt_id, EntryLinkOrigin::Manual, None).await.unwrap();
        db.audio_queue().add_to_audio_queue(&pod_id, AudioQueuePlacement::End, None).await.unwrap();
        assert!(db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());

        // 1. Finish Podcast without notes -> finishing YouTube with notes backfills onto Podcast's
        //    existing log without duplicating Diary rows!
        let _ = db.items().finish_reader_item(&pod_id, None).await.unwrap();
        let yt_log =
            db.items().finish_reader_item(&yt_id, Some("Backfilled note")).await.unwrap().unwrap();
        assert_eq!(yt_log.notes.as_deref(), Some("Backfilled note"));
        assert!(!db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());

        // 2. `unfinish_reader_item_with_options(&yt_id, false)` restores dismissed Podcast sibling
        //    AND resets Podcast's progress to 0.0 / read_at to NULL!
        assert!(db.items().unfinish_reader_item_with_options(&yt_id, false).await.unwrap());
        let pod_after_unfinish = db.items().get(&pod_id).await.unwrap().unwrap();
        assert_eq!(pod_after_unfinish.inbox_state, InboxState::Unread);
        assert!((pod_after_unfinish.read_progress - 0.0).abs() < 1e-6);
        assert!(pod_after_unfinish.read_at.is_none());

        // 3. Finish Podcast, then dismiss YouTube -> Podcast's consumed log is deleted and
        //    Podcast's progress resets to 0.0 / read_at to NULL while raw inbox_state stays unread.
        let _ = db.items().finish_reader_item(&pod_id, None).await.unwrap();
        assert!(db.items().dismiss(&yt_id).await.unwrap());
        let pod_after_dismiss = db.items().get(&pod_id).await.unwrap().unwrap();
        assert!(!pod_after_dismiss.is_finished);
        assert!((pod_after_dismiss.read_progress - 0.0).abs() < 1e-6);
        assert!(pod_after_dismiss.read_at.is_none());

        // 3b. Restore, enqueue Podcast, dismiss YouTube -> `is_entry_in_audio_queue(&pod_id)` is
        //     `false` while group-dismissed, and `true` again once restored!
        assert!(db.items().unarchive(&yt_id).await.unwrap());
        db.audio_queue().add_to_audio_queue(&pod_id, AudioQueuePlacement::End, None).await.unwrap();
        assert!(db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());
        assert!(db.items().dismiss(&yt_id).await.unwrap());
        assert!(!db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());

        // 4. `CatalogRepo::log_consumption` on YouTube prunes linked Podcast from Audio Up Next!
        assert!(db.items().unarchive(&yt_id).await.unwrap());
        assert!(db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());
        let _ = db
            .catalog()
            .log_consumption(&yt_id, crate::db::ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();
        assert!(!db.audio_queue().is_entry_in_audio_queue(&pod_id).await.unwrap());
        let raw_queue_rows: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM collection_entries WHERE collection_id = ? AND entry_id = ?",
        )
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(&pod_id)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(
            raw_queue_rows, 0,
            "CatalogRepo consumed log must physically prune linked siblings from Audio Up Next"
        );

        // 4b. MAJOR-2: Editing a `Started` log on YouTube to `Consumed` via
        //     `CatalogRepo::update_consumption_log` detaches linked Podcast from Want AND Up Next!
        let _ = db.items().unfinish_reader_item(&yt_id).await.unwrap();
        db.audio_queue().add_to_audio_queue(&pod_id, AudioQueuePlacement::End, None).await.unwrap();
        db.catalog()
            .add_collection_entry(roche_core::identity::WANT_TO_READ_COLLECTION_ID, &pod_id, None)
            .await
            .unwrap();
        let started_log = db
            .catalog()
            .log_consumption(&yt_id, crate::db::ConsumptionStatus::Started, None, None)
            .await
            .unwrap();
        let _ = db
            .catalog()
            .update_consumption_log(
                &started_log.id,
                Some(crate::db::ConsumptionStatus::Consumed),
                crate::util::Patch::Unchanged,
                None,
            )
            .await
            .unwrap();
        let remaining_pod_queues: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM collection_entries
             WHERE entry_id = ? AND collection_id IN (?, ?)",
        )
        .bind(&pod_id)
        .bind(UP_NEXT_COLLECTION_ID)
        .bind(roche_core::identity::WANT_TO_READ_COLLECTION_ID)
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(
            remaining_pod_queues, 0,
            "promoting a Started log to Consumed must detach linked siblings from Want and Audio Up Next"
        );
    }
}
