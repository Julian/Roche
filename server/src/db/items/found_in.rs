use std::collections::{HashMap, HashSet};

use roche_core::{
    UtcDateTime,
    found_in::{
        FoundInSource, extract_found_in_from_metadata_json, is_self_reference,
        merge_found_in_into_metadata_json,
    },
    identity::{STARRED_COLLECTION_ID, canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{extract_arxiv_id, extract_youtube_video_id, strip_arxiv_version},
    rebroadcast::MAX_REBROADCAST_CHAIN_SIZE,
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    ENTRY_PRIMARY_FEED_JOIN_SQL_I, IS_ANY_FEED_ITEM_SQL, IS_GROUP_CONSUMED_SQL_I,
    IS_GROUP_DISMISSED_SQL_I, IS_IN_ANY_WANT_QUEUE_SQL_I, IS_LIVE_ITEM_SQL,
    IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I, Item, ItemContentProjection, ItemRepo,
    item_select_query_builder, set_collection_flag_membership_in_tx,
};
use crate::{
    db::{
        CatalogRepo, DbResult as Result, FeedRepo, WriteTx,
        entries_core::{self, DEDUP_CONTAINER_KINDS_SQL, ENTRY_DEFAULT_CONTENT_TYPE_SQL},
        query_util::{fetch_chunked_with_builder, push_bound_id_list},
    },
    domain::{ContentType, EntryKind, InboxState},
    util::clock::now_utc,
};

const MAX_MERGE_FOLLOW_HOPS: usize = 32;

/// Database projection returned by [`ItemRepo::lookup_by_canonical_url`].
#[derive(Debug, Clone)]
#[allow(clippy::struct_excessive_bools)]
pub struct ItemUrlLookupMatch {
    pub entry_id: String,
    pub title: String,
    pub feed_title: Option<String>,
    pub entry_kind: EntryKind,
    pub content_type: ContentType,
    pub in_queue: bool,
    pub is_finished: bool,
    pub is_dismissed: bool,
    pub in_inbox: bool,
    pub is_starred: bool,
    pub found_in: Vec<FoundInSource>,
}

/// Outcome returned by [`ItemRepo::attach_found_in`].
#[derive(Debug, Clone)]
pub struct AttachFoundInOutcome {
    pub item: Item,
    pub in_queue: bool,
    pub found_in: Vec<FoundInSource>,
}

/// Live reader-openable entry snapshot used to resolve `"Found in"` provenance links.
#[derive(Debug, Clone)]
pub struct ResolvedFoundInTarget {
    pub id: String,
    pub title: String,
    pub url: Option<String>,
    pub feed_title: Option<String>,
}

/// Batch resolution output for [`ItemRepo::resolve_found_in_targets`].
#[derive(Debug, Default, Clone)]
pub struct FoundInTargetResolution {
    /// Maps each requested `FoundInSource.entry_id` (following `merged_into_id`) to its live
    /// reader-openable entry, when one exists.
    pub by_raw_id: HashMap<String, ResolvedFoundInTarget>,
    /// Maps each requested `url_match_key` (for URL-only sources) to the unique live
    /// reader-openable entry, when exactly one distinct live canonical target matches.
    pub by_url_match_key: HashMap<String, ResolvedFoundInTarget>,
}

#[derive(sqlx::FromRow)]
#[allow(clippy::struct_excessive_bools)]
struct RawUrlLookupRow {
    entry_id: String,
    title: String,
    raw_feed_title: Option<String>,
    raw_feed_entry_title: Option<String>,
    raw_feed_url: Option<String>,
    entry_kind: EntryKind,
    content_type: ContentType,
    in_queue: bool,
    is_finished: bool,
    is_dismissed: bool,
    in_inbox: bool,
    is_starred: bool,
    metadata_json: String,
}

#[derive(sqlx::FromRow)]
struct RawFoundInTargetRow {
    id: String,
    title: String,
    url: Option<String>,
    raw_feed_title: Option<String>,
    raw_feed_entry_title: Option<String>,
    raw_feed_url: Option<String>,
}

#[derive(sqlx::FromRow)]
struct LiveLookupCandidateRow {
    id: String,
    kind: EntryKind,
    priority_rank: i64,
    created_at: UtcDateTime,
}

fn resolve_opt_real_feed_title(
    feed_title: Option<&str>,
    entry_title: Option<&str>,
    feed_url: Option<&str>,
) -> Option<String> {
    let feed_url = feed_url?;
    let entry_title = entry_title.unwrap_or("");
    FeedRepo::resolve_real_feed_title(feed_title, entry_title, feed_url).map(str::to_owned)
}

fn escape_sqlite_like(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if matches!(ch, '\\' | '%' | '_') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

/// Returns `true` when an entry should be queued into `"want:videos"` rather than `"want:read"`,
/// matching Android `ensureWantQueueForSavedItemInTx` and `attachEntryToWantQueueInTx`.
pub(super) fn is_video_want_queue_target(
    entry_kind: EntryKind,
    content_type: ContentType,
    urls: &[Option<&str>],
) -> bool {
    entry_kind == EntryKind::Video
        || content_type == ContentType::Video
        || urls.iter().flatten().any(|raw| {
            url::Url::parse(raw).is_ok_and(|parsed| extract_youtube_video_id(&parsed).is_some())
        })
}

/// Normalizes a [`FoundInSource`] and stamps `saved_at` with `now` when blank or invalid.
pub(super) fn prepare_found_in_source(
    raw: &FoundInSource,
    now: UtcDateTime,
) -> Option<FoundInSource> {
    let mut normalized = raw.normalized()?;
    if normalized.saved_at.is_none() {
        normalized.saved_at = Some(now.to_rfc3339_secs());
    }
    Some(normalized)
}

fn json_metadata_equal(a: &str, b: &str) -> bool {
    if a == b {
        return true;
    }
    match (
        serde_json::from_str::<serde_json::Value>(a),
        serde_json::from_str::<serde_json::Value>(b),
    ) {
        (Ok(va), Ok(vb)) => va == vb,
        _ => false,
    }
}

async fn collect_self_group_entry_ids_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
) -> std::result::Result<HashSet<String>, sqlx::Error> {
    let mut group: HashSet<String> = HashSet::new();
    let trimmed = entry_id.trim();
    if trimmed.is_empty() {
        return Ok(group);
    }
    group.insert(trimmed.to_owned());

    // 1. Live simulcast siblings of `entry_id`.
    for sib in crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(&mut *conn, trimmed).await? {
        group.insert(sib);
    }

    // 2. Bounded 2-hop BFS over active `rebroadcast_links` (both directions, regardless of
    //    `has_updates`) starting from `entry_id` and its simulcast siblings.
    let mut frontier: Vec<String> = group.iter().cloned().collect();
    let mut rebroadcast_members: HashSet<String> = group.clone();
    for _ in 0..2 {
        if frontier.is_empty() || rebroadcast_members.len() >= MAX_REBROADCAST_CHAIN_SIZE {
            break;
        }
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT DISTINCT neighbor_id FROM (
                 SELECT rl.rebroadcast_entry_id AS neighbor_id
                 FROM rebroadcast_links rl
                 JOIN entries e ON e.id = rl.rebroadcast_entry_id
                 WHERE rl.status = 'linked'
                   AND e.merged_into_id IS NULL
                   AND rl.original_entry_id IN (",
        );
        push_bound_id_list(&mut qb, &frontier);
        qb.push(
            ")
                 UNION
                 SELECT rl.original_entry_id AS neighbor_id
                 FROM rebroadcast_links rl
                 JOIN entries e ON e.id = rl.original_entry_id
                 WHERE rl.status = 'linked'
                   AND e.merged_into_id IS NULL
                   AND rl.rebroadcast_entry_id IN (",
        );
        push_bound_id_list(&mut qb, &frontier);
        qb.push("))");
        let neighbors: Vec<String> = qb.build_query_scalar().fetch_all(&mut *conn).await?;

        let mut next_frontier = Vec::new();
        for nid in neighbors {
            if rebroadcast_members.len() >= MAX_REBROADCAST_CHAIN_SIZE {
                break;
            }
            if rebroadcast_members.insert(nid.clone()) {
                next_frontier.push(nid);
            }
        }
        frontier = next_frontier;
    }

    // 3. Compose simulcast siblings of any newly discovered rebroadcast chain editions.
    let newly_discovered: Vec<String> =
        rebroadcast_members.into_iter().filter(|id| group.insert(id.clone())).collect();
    for member_id in newly_discovered {
        for sib in
            crate::db::SimulcastRepo::list_linked_entry_ids_in_tx(&mut *conn, &member_id).await?
        {
            group.insert(sib);
        }
    }

    Ok(group)
}

async fn source_matches_entry_secondary_identity_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
    source: &FoundInSource,
) -> std::result::Result<bool, sqlx::Error> {
    let Some(src_url) = source.url.as_deref() else {
        return Ok(false);
    };

    let src_arxiv = extract_arxiv_id(src_url);
    let src_arxiv_base = src_arxiv.as_deref().map(strip_arxiv_version);

    let idents: Vec<(String, String)> = sqlx::query_as(
        "SELECT scheme, value FROM entry_identifiers
         WHERE entry_id = ? AND scheme IN ('url', 'arxiv')",
    )
    .bind(entry_id)
    .fetch_all(&mut *conn)
    .await?;

    for (scheme, val) in idents {
        if scheme == "url" && is_self_reference(source, None, Some(&val)) {
            return Ok(true);
        }
        if scheme == "arxiv"
            && let Some(src_base) = src_arxiv_base
            && strip_arxiv_version(&val).eq_ignore_ascii_case(src_base)
        {
            return Ok(true);
        }
    }

    if let Some(mk) = canonicalize_url_match_key(src_url) {
        let rows: Vec<(String, Option<String>)> =
            sqlx::query_as("SELECT id, merged_into_id FROM entries WHERE url_match_key = ?")
                .bind(&mk)
                .fetch_all(&mut *conn)
                .await?;
        let mut merged_ids: Vec<String> = Vec::new();
        for (row_id, merged_into) in rows {
            if row_id == entry_id {
                return Ok(true);
            }
            if merged_into.is_some() {
                merged_ids.push(row_id);
            }
        }
        if !merged_ids.is_empty() {
            let resolved = batch_follow_merged_ids_in_conn(&mut *conn, &merged_ids).await?;
            if resolved.values().any(|canon| canon == entry_id) {
                return Ok(true);
            }
        }
    }

    Ok(false)
}

/// Merges a single `found_in` provenance source into a live entry's `entries.metadata_json`,
/// skipping self-references (including merged aliases, same simulcast/rebroadcast group
/// counterparts, and — for URL-only sources — secondary `'url'`/`'arxiv'` identifiers) and
/// ticking `updated_at` and `hlc` only when `metadata_json` actually changes.
pub(super) async fn merge_entry_found_in_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    raw_source: &FoundInSource,
    extra_target_url: Option<&str>,
    now: UtcDateTime,
) -> std::result::Result<bool, sqlx::Error> {
    let Some(source) = prepare_found_in_source(raw_source, now) else {
        return Ok(false);
    };
    let Some((existing_url, cur_meta)): Option<(Option<String>, String)> = sqlx::query_as(
        "SELECT url, metadata_json FROM entries WHERE id = ? AND merged_into_id IS NULL",
    )
    .bind(entry_id)
    .fetch_optional(tx.conn())
    .await?
    else {
        return Ok(false);
    };

    if is_self_reference(&source, Some(entry_id), existing_url.as_deref())
        || extra_target_url.is_some_and(|u| is_self_reference(&source, Some(entry_id), Some(u)))
    {
        return Ok(false);
    }

    let self_group = collect_self_group_entry_ids_in_tx(tx.conn(), entry_id).await?;

    if let Some(src_eid) = source.entry_id.as_deref() {
        // When `source.entry_id` is present, identity is determined strictly by canonical ID
        // (following `merged_into_id`) and simulcast/rebroadcast group membership — never by
        // secondary URL equality, so two distinct podcast episodes sharing a show homepage URL
        // are not falsely rejected.
        let resolved_src = CatalogRepo::follow_merged_id_in_tx(tx.conn(), src_eid)
            .await?
            .unwrap_or_else(|| src_eid.to_owned());
        if resolved_src == entry_id || self_group.contains(&resolved_src) {
            return Ok(false);
        }
    } else {
        // URL-only provenance: guard against secondary `'url'`/`'arxiv'` identifiers, merged
        // aliases, and URL matches against simulcast/rebroadcast counterparts in the same group.
        if source_matches_entry_secondary_identity_in_tx(tx.conn(), entry_id, &source).await? {
            return Ok(false);
        }
        for peer_id in &self_group {
            if peer_id == entry_id {
                continue;
            }
            let peer_url: Option<String> = sqlx::query_scalar(
                "SELECT url FROM entries WHERE id = ? AND merged_into_id IS NULL",
            )
            .bind(peer_id)
            .fetch_optional(tx.conn())
            .await?
            .flatten();
            if peer_url.as_deref().is_some_and(|u| is_self_reference(&source, None, Some(u)))
                || source_matches_entry_secondary_identity_in_tx(tx.conn(), peer_id, &source)
                    .await?
            {
                return Ok(false);
            }
        }
    }

    let next_meta = merge_found_in_into_metadata_json(&cur_meta, std::slice::from_ref(&source));
    if json_metadata_equal(&cur_meta, &next_meta) {
        return Ok(false);
    }

    let entry_hlc = tx.next_hlc().await?;
    sqlx::query("UPDATE entries SET metadata_json = ?, updated_at = ?, hlc = ? WHERE id = ?")
        .bind(&next_meta)
        .bind(now)
        .bind(&entry_hlc)
        .bind(entry_id)
        .execute(tx.conn())
        .await?;
    Ok(true)
}

async fn batch_follow_merged_ids_in_conn(
    conn: &mut SqliteConnection,
    raw_ids: &[String],
) -> std::result::Result<HashMap<String, String>, sqlx::Error> {
    let mut parent_map: HashMap<String, Option<String>> = HashMap::new();
    let mut frontier: Vec<String> = Vec::new();
    let mut queued: HashSet<String> = HashSet::new();

    for id in raw_ids {
        let trimmed = id.trim();
        if !trimmed.is_empty() && queued.insert(trimmed.to_owned()) {
            frontier.push(trimmed.to_owned());
        }
    }

    for _ in 0..MAX_MERGE_FOLLOW_HOPS {
        if frontier.is_empty() {
            break;
        }
        let rows: Vec<(String, Option<String>)> =
            fetch_chunked_with_builder(conn, &frontier, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT id, merged_into_id FROM entries WHERE id IN (",
                );
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;

        let mut next_frontier = Vec::new();
        for (id, merged_into) in rows {
            if let Some(ref next_id) = merged_into
                && !parent_map.contains_key(next_id)
                && queued.insert(next_id.clone())
            {
                next_frontier.push(next_id.clone());
            }
            parent_map.insert(id, merged_into);
        }
        frontier = next_frontier;
    }

    let mut resolved = HashMap::new();
    for raw_id in raw_ids {
        let trimmed = raw_id.trim();
        if trimmed.is_empty() || resolved.contains_key(trimmed) {
            continue;
        }
        let mut cur = trimmed;
        let mut visited: HashSet<&str> = HashSet::with_capacity(4);
        for _ in 0..MAX_MERGE_FOLLOW_HOPS {
            if !visited.insert(cur) {
                break;
            }
            match parent_map.get(cur) {
                Some(None) => {
                    resolved.insert(trimmed.to_owned(), cur.to_owned());
                    break;
                }
                Some(Some(next)) => cur = next.as_str(),
                None => break,
            }
        }
    }

    Ok(resolved)
}

async fn collect_url_lookup_candidates_in_tx(
    conn: &mut SqliteConnection,
    canonical_url: &str,
    raw_url: &str,
    url_match_key: Option<&str>,
    arxiv_id: Option<&str>,
) -> std::result::Result<Vec<String>, sqlx::Error> {
    let mut live_ids: Vec<String> = Vec::with_capacity(6);
    let mut seen_live: HashSet<String> = HashSet::with_capacity(6);
    let mut to_follow: Vec<String> = Vec::new();
    let mut seen_follow: HashSet<String> = HashSet::new();

    if let Some(mk) = url_match_key.filter(|s| !s.is_empty()) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "SELECT id, merged_into_id FROM entries WHERE url_match_key = ",
        );
        qb.push_bind(mk).push(" AND kind NOT IN ").push(DEDUP_CONTAINER_KINDS_SQL);
        let rows: Vec<(String, Option<String>)> = qb.build_query_as().fetch_all(&mut *conn).await?;
        for (id, merged_into_id) in rows {
            if merged_into_id.is_none() {
                if seen_live.insert(id.clone()) {
                    live_ids.push(id);
                }
            } else if seen_follow.insert(id.clone()) {
                to_follow.push(id);
            }
        }
    }

    let raw_canon = canonicalize_sync_url(raw_url);
    let mut url_keys: Vec<&str> = Vec::with_capacity(2);
    if !canonical_url.is_empty() {
        url_keys.push(canonical_url);
    }
    if !raw_canon.is_empty() && raw_canon != canonical_url {
        url_keys.push(&raw_canon);
    }
    for key in url_keys {
        if let Some(raw_id) =
            entries_core::find_entry_id_by_identifier_in_tx(&mut *conn, "url", key).await?
            && seen_follow.insert(raw_id.clone())
        {
            to_follow.push(raw_id);
        }
    }

    if let Some(aid) = arxiv_id.filter(|s| !s.is_empty()) {
        let base = strip_arxiv_version(aid);
        let like_pattern = format!("{}v%", escape_sqlite_like(&base.to_ascii_lowercase()));
        let rows: Vec<(String, String)> = sqlx::query_as(
            "SELECT entry_id, value
             FROM entry_identifiers
             WHERE scheme = 'arxiv'
               AND (value = ? OR value = ? OR LOWER(value) LIKE ? ESCAPE '\\')",
        )
        .bind(aid)
        .bind(base)
        .bind(&like_pattern)
        .fetch_all(&mut *conn)
        .await?;
        for (raw_id, val) in rows {
            if strip_arxiv_version(&val).eq_ignore_ascii_case(base)
                && seen_follow.insert(raw_id.clone())
            {
                to_follow.push(raw_id);
            }
        }
    }

    if !to_follow.is_empty() {
        let resolved = batch_follow_merged_ids_in_conn(&mut *conn, &to_follow).await?;
        for canon in resolved.into_values() {
            if seen_live.insert(canon.clone()) {
                live_ids.push(canon);
            }
        }
    }

    Ok(live_ids)
}

/// Filters `candidates` strictly to live reader items (`IS_LIVE_ITEM_SQL`, `merged_into_id IS NULL`,
/// non-container), rejects shared-URL ambiguity (2+ live `podcast_episode`s or 2+ live entries
/// belonging to the same feed), and picks the best candidate in bounded chunked queries.
async fn pick_best_live_lookup_entry_id_in_tx(
    conn: &mut SqliteConnection,
    candidates: &[String],
) -> std::result::Result<Option<String>, sqlx::Error> {
    if candidates.is_empty() {
        return Ok(None);
    }

    let live_rows: Vec<LiveLookupCandidateRow> =
        fetch_chunked_with_builder(&mut *conn, candidates, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT i.id,
                        i.kind,
                        CASE
                            WHEN EXISTS (
                                SELECT 1 FROM consumption_log cl_c
                                WHERE cl_c.entry_id = i.id AND cl_c.status = 'consumed'
                            ) AND EXISTS (
                                SELECT 1 FROM collection_entries ce_f
                                JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                                WHERE ce_f.entry_id = i.id
                            ) THEN 0
                            WHEN EXISTS (
                                SELECT 1 FROM consumption_log cl_c
                                WHERE cl_c.entry_id = i.id AND cl_c.status = 'consumed'
                            ) THEN 1
                            WHEN es.inbox_state = 'unread' AND EXISTS (
                                SELECT 1 FROM collection_entries ce_f
                                JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                                WHERE ce_f.entry_id = i.id
                            ) THEN 2
                            WHEN EXISTS (
                                SELECT 1 FROM collection_entries ce_f
                                JOIN feed_sources fs_f ON fs_f.collection_id = ce_f.collection_id
                                WHERE ce_f.entry_id = i.id
                            ) THEN 3
                            ELSE 4
                        END AS priority_rank,
                        i.created_at
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.merged_into_id IS NULL
                   AND i.kind NOT IN ",
            );
            qb.push(DEDUP_CONTAINER_KINDS_SQL)
                .push(" AND ")
                .push(IS_LIVE_ITEM_SQL)
                .push(" AND i.id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;

    if live_rows.is_empty() {
        return Ok(None);
    }

    if live_rows.len() >= 2 {
        let podcast_ep_count =
            live_rows.iter().filter(|r| r.kind == EntryKind::PodcastEpisode).count();
        if podcast_ep_count >= 2 {
            return Ok(None);
        }
        let live_ids: Vec<&str> = live_rows.iter().map(|r| r.id.as_str()).collect();
        let feed_pairs: Vec<(String, String)> =
            fetch_chunked_with_builder(&mut *conn, &live_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT ce.collection_id, ce.entry_id
                     FROM collection_entries ce
                     JOIN feed_sources fs ON fs.collection_id = ce.collection_id
                     WHERE ce.entry_id IN (",
                );
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        let mut by_feed: HashMap<String, HashSet<String>> = HashMap::new();
        for (feed_id, entry_id) in feed_pairs {
            let set = by_feed.entry(feed_id).or_default();
            set.insert(entry_id);
            if set.len() >= 2 {
                return Ok(None);
            }
        }
    }

    let best = live_rows.into_iter().min_by(|a, b| {
        a.priority_rank
            .cmp(&b.priority_rank)
            .then_with(|| a.created_at.cmp(&b.created_at))
            .then_with(|| a.id.cmp(&b.id))
    });
    Ok(best.map(|r| r.id))
}

async fn load_url_lookup_row_in_tx(
    conn: &mut SqliteConnection,
    entry_id: &str,
) -> std::result::Result<Option<RawUrlLookupRow>, sqlx::Error> {
    let mut qb = QueryBuilder::<Sqlite>::new(
        "SELECT i.id AS entry_id,
                i.title,
                fs_primary.feed_title AS raw_feed_title,
                fe_primary.title AS raw_feed_entry_title,
                fs_primary.feed_url AS raw_feed_url,
                i.kind AS entry_kind, ",
    );
    qb.push(ENTRY_DEFAULT_CONTENT_TYPE_SQL)
        .push(" AS content_type, ")
        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
        .push(" AS in_queue, ")
        .push(IS_GROUP_CONSUMED_SQL_I)
        .push(" AS is_finished, (NOT ")
        .push(IS_GROUP_CONSUMED_SQL_I)
        .push(" AND NOT ")
        .push(IS_IN_ANY_WANT_QUEUE_SQL_I)
        .push(" AND (")
        .push(IS_GROUP_DISMISSED_SQL_I)
        .push(" OR (COALESCE(es.inbox_state, 'none') = 'none' AND es.read_at IS NOT NULL))) AS is_dismissed, (")
        .push(IS_ANY_FEED_ITEM_SQL)
        .push(" AND es.inbox_state = 'unread' AND NOT ")
        .push(IS_GROUP_DISMISSED_SQL_I)
        .push(" AND NOT ")
        .push(IS_GROUP_CONSUMED_SQL_I)
        .push(" AND NOT ")
        .push(IS_SHADOWED_BY_NEWER_REBROADCAST_SQL_I)
        .push(
            ") AS in_inbox,
             EXISTS (
                 SELECT 1 FROM collection_entries ce_fav
                 WHERE ce_fav.collection_id = ",
        )
        .push_bind(STARRED_COLLECTION_ID)
        .push(
            " AND ce_fav.entry_id = i.id
             ) AS is_starred,
             COALESCE(i.metadata_json, '{}') AS metadata_json
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             LEFT JOIN entry_content ec ON ec.entry_id = i.id ",
        )
        .push(ENTRY_PRIMARY_FEED_JOIN_SQL_I)
        .push(" WHERE i.id = ")
        .push_bind(entry_id)
        .push(" AND i.merged_into_id IS NULL AND i.kind NOT IN ")
        .push(DEDUP_CONTAINER_KINDS_SQL)
        .push(" AND ")
        .push(IS_LIVE_ITEM_SQL);

    qb.build_query_as().fetch_optional(conn).await
}

async fn load_live_reader_found_in_targets_in_tx(
    conn: &mut SqliteConnection,
    candidate_ids: &[String],
) -> std::result::Result<HashMap<String, ResolvedFoundInTarget>, sqlx::Error> {
    if candidate_ids.is_empty() {
        return Ok(HashMap::new());
    }
    let rows: Vec<RawFoundInTargetRow> =
        fetch_chunked_with_builder(conn, candidate_ids, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT i.id,
                        i.title,
                        i.url,
                        fs_primary.feed_title AS raw_feed_title,
                        fe_primary.title AS raw_feed_entry_title,
                        fs_primary.feed_url AS raw_feed_url
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id ",
            );
            qb.push(ENTRY_PRIMARY_FEED_JOIN_SQL_I).push(" WHERE i.id IN (");
            push_bound_id_list(&mut qb, chunk);
            qb.push(") AND i.merged_into_id IS NULL AND i.kind NOT IN ")
                .push(DEDUP_CONTAINER_KINDS_SQL)
                .push(" AND ")
                .push(IS_LIVE_ITEM_SQL)
                .push(
                    " AND (i.url IS NOT NULL
                           OR ec.content_html_zstd IS NOT NULL
                           OR NULLIF(TRIM(ec.content_html), '') IS NOT NULL
                           OR EXISTS (
                               SELECT 1 FROM entry_media em
                               WHERE em.entry_id = i.id
                                 AND (
                                     em.local_path IS NOT NULL
                                     OR (em.remote_url IS NOT NULL AND em.media_type IN ('audio', 'video', 'pdf'))
                                 )
                           ))",
                );
            qb
        })
        .await?;
    Ok(rows
        .into_iter()
        .map(|r| {
            let feed_title = resolve_opt_real_feed_title(
                r.raw_feed_title.as_deref(),
                r.raw_feed_entry_title.as_deref(),
                r.raw_feed_url.as_deref(),
            );
            (
                r.id.clone(),
                ResolvedFoundInTarget { id: r.id, title: r.title, url: r.url, feed_title },
            )
        })
        .collect())
}

/// Resolves an existing entry for manual URL saving (`save_manual_input_with_outcome`) with full
/// parity with [`ItemRepo::lookup_by_canonical_url`] and Android `findExistingItemForSavedUrl`:
/// 1. Direct deterministic ID match (following `merged_into_id`): matches live reader items or an
///    unmerged reader-openable entry directly owning `det_item_id` (such as a previously deleted
///    manual item preserved for catalog history).
/// 2. Canonical URL / `url_match_key` / versioned arXiv lookup strictly restricted to live reader
///    items (`IS_LIVE_ITEM_SQL`, excluding non-live catalog works like `Book`/`Movie`/`Game` and
///    containers) and rejecting shared-URL ambiguity (2+ live `podcast_episode`s or 2+ live
///    entries sharing the same feed).
pub(super) async fn resolve_live_manual_save_dedup_id_in_tx(
    conn: &mut SqliteConnection,
    det_item_id: &str,
    canonical_url: &str,
    raw_url: &str,
    url_match_key: Option<&str>,
    arxiv_id: Option<&str>,
) -> std::result::Result<Option<String>, sqlx::Error> {
    if !det_item_id.is_empty()
        && let Some(resolved_id) =
            CatalogRepo::follow_merged_id_in_tx(&mut *conn, det_item_id).await?
    {
        let mut qb = QueryBuilder::<Sqlite>::new("SELECT i.kind, (");
        qb.push(IS_LIVE_ITEM_SQL)
            .push(
                ") AS is_live
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.id = ",
            )
            .push_bind(&resolved_id)
            .push(" AND i.merged_into_id IS NULL AND i.kind NOT IN ")
            .push(DEDUP_CONTAINER_KINDS_SQL);
        let row: Option<(EntryKind, bool)> = qb.build_query_as().fetch_optional(&mut *conn).await?;
        if let Some((kind, is_live)) = row
            && (is_live || (resolved_id == det_item_id && kind.is_reader_openable()))
        {
            return Ok(Some(resolved_id));
        }
    }

    let candidates = collect_url_lookup_candidates_in_tx(
        &mut *conn,
        canonical_url,
        raw_url,
        url_match_key,
        arxiv_id,
    )
    .await?;
    pick_best_live_lookup_entry_id_in_tx(&mut *conn, &candidates).await
}

pub(super) async fn restore_dismissed_non_feed_state_in_tx(
    tx: &mut WriteTx<'_>,
    entry_id: &str,
    now: UtcDateTime,
) -> std::result::Result<(), sqlx::Error> {
    let has_feed_source: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM collection_entries ce
         JOIN feed_sources fs ON fs.collection_id = ce.collection_id
         WHERE ce.entry_id = ? LIMIT 1",
    )
    .bind(entry_id)
    .fetch_optional(tx.conn())
    .await?;
    if has_feed_source.is_some() {
        return Ok(());
    }

    let mut state_qb = QueryBuilder::<Sqlite>::new(
        "SELECT COALESCE(es.inbox_state, 'none') AS inbox_state, es.read_at, ",
    );
    state_qb
        .push(IS_GROUP_CONSUMED_SQL_I)
        .push(
            " AS is_finished
             FROM entries i
             LEFT JOIN entry_state es ON es.entry_id = i.id
             WHERE i.id = ",
        )
        .push_bind(entry_id);
    let state_row: Option<(InboxState, Option<UtcDateTime>, bool)> =
        state_qb.build_query_as().fetch_optional(tx.conn()).await?;
    if let Some((cur_inbox, cur_read_at, is_finished)) = state_row
        && !is_finished
        && (cur_inbox == InboxState::Dismissed || cur_read_at.is_some())
    {
        let state_hlc = tx.next_hlc().await?;
        sqlx::query(
            "UPDATE entry_state
             SET inbox_state = 'none',
                 read_at = NULL,
                 interaction_updated_at = ?,
                 updated_at = ?,
                 hlc = ?
             WHERE entry_id = ?",
        )
        .bind(now)
        .bind(now)
        .bind(&state_hlc)
        .bind(entry_id)
        .execute(tx.conn())
        .await?;
    }
    Ok(())
}

fn build_found_in_target_resolution(
    raw_entry_ids: &[String],
    canon_by_raw: &HashMap<String, String>,
    key_candidates: HashMap<String, Vec<(String, bool)>>,
    live_targets: &HashMap<String, ResolvedFoundInTarget>,
) -> FoundInTargetResolution {
    let mut by_raw_id = HashMap::new();
    for raw_id in raw_entry_ids {
        let trimmed = raw_id.trim();
        if let Some(canon_id) = canon_by_raw.get(trimmed)
            && let Some(target) = live_targets.get(canon_id)
        {
            by_raw_id.insert(trimmed.to_owned(), target.clone());
        }
    }

    let mut by_url_match_key = HashMap::new();
    for (mk, cand_pairs) in key_candidates {
        let mut distinct_live: HashSet<&str> = HashSet::new();
        let mut single_target: Option<&ResolvedFoundInTarget> = None;
        for (id, is_merged) in cand_pairs {
            let resolved = if is_merged {
                canon_by_raw.get(&id).map(String::as_str)
            } else {
                Some(id.as_str())
            };
            if let Some(cid) = resolved
                && let Some(target) = live_targets.get(cid)
                && distinct_live.insert(target.id.as_str())
            {
                single_target = Some(target);
            }
        }
        if distinct_live.len() == 1
            && let Some(target) = single_target
        {
            by_url_match_key.insert(mk, target.clone());
        }
    }

    FoundInTargetResolution { by_raw_id, by_url_match_key }
}

async fn fetch_live_group_edges_for_frontier_in_tx(
    conn: &mut SqliteConnection,
    frontier: &[String],
) -> std::result::Result<Vec<(String, String)>, sqlx::Error> {
    let mut edges = Vec::new();
    for sql_prefix in [
        "SELECT el.entry_a_id, el.entry_b_id
         FROM entry_links el
         JOIN entries ea ON ea.id = el.entry_a_id
         JOIN entries eb ON eb.id = el.entry_b_id
         WHERE el.status = 'linked'
           AND ea.merged_into_id IS NULL
           AND eb.merged_into_id IS NULL
           AND el.entry_a_id IN (",
        "SELECT el.entry_a_id, el.entry_b_id
         FROM entry_links el
         JOIN entries ea ON ea.id = el.entry_a_id
         JOIN entries eb ON eb.id = el.entry_b_id
         WHERE el.status = 'linked'
           AND ea.merged_into_id IS NULL
           AND eb.merged_into_id IS NULL
           AND el.entry_b_id IN (",
        "SELECT rl.original_entry_id, rl.rebroadcast_entry_id
         FROM rebroadcast_links rl
         JOIN entries eo ON eo.id = rl.original_entry_id
         JOIN entries er ON er.id = rl.rebroadcast_entry_id
         WHERE rl.status = 'linked'
           AND eo.merged_into_id IS NULL
           AND er.merged_into_id IS NULL
           AND rl.original_entry_id IN (",
        "SELECT rl.original_entry_id, rl.rebroadcast_entry_id
         FROM rebroadcast_links rl
         JOIN entries eo ON eo.id = rl.original_entry_id
         JOIN entries er ON er.id = rl.rebroadcast_entry_id
         WHERE rl.status = 'linked'
           AND eo.merged_into_id IS NULL
           AND er.merged_into_id IS NULL
           AND rl.rebroadcast_entry_id IN (",
    ] {
        let rows: Vec<(String, String)> =
            fetch_chunked_with_builder(&mut *conn, frontier, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(sql_prefix);
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
        edges.extend(rows);
    }
    Ok(edges)
}

impl ItemRepo<'_> {
    /// Looks up a live reader/content entry in the library matching canonical URL keys
    /// (`url_match_key`, `entry_identifiers(scheme='url')`, or `entry_identifiers(scheme='arxiv')`),
    /// following `merged_into_id` chains, enforcing [`IS_LIVE_ITEM_SQL`], excluding container kinds
    /// (`publication`, `podcast`, `channel`, `collection`, `artist`), and returning `Ok(None)` when
    /// multiple distinct podcast episodes or same-feed entries ambiguously share the URL.
    pub async fn lookup_by_canonical_url(
        &self,
        canonical_url: &str,
        raw_url: &str,
        url_match_key: Option<&str>,
        arxiv_id: Option<&str>,
    ) -> Result<Option<ItemUrlLookupMatch>> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let candidates = collect_url_lookup_candidates_in_tx(
            tx.conn(),
            canonical_url,
            raw_url,
            url_match_key,
            arxiv_id,
        )
        .await?;
        let Some(best_id) = pick_best_live_lookup_entry_id_in_tx(tx.conn(), &candidates).await?
        else {
            tx.commit().await?;
            return Ok(None);
        };
        let row = load_url_lookup_row_in_tx(tx.conn(), &best_id).await?;
        tx.commit().await?;

        Ok(row.map(|r| {
            let found_in = extract_found_in_from_metadata_json(&r.metadata_json);
            let feed_title = resolve_opt_real_feed_title(
                r.raw_feed_title.as_deref(),
                r.raw_feed_entry_title.as_deref(),
                r.raw_feed_url.as_deref(),
            );
            ItemUrlLookupMatch {
                entry_id: r.entry_id,
                title: r.title,
                feed_title,
                entry_kind: r.entry_kind,
                content_type: r.content_type,
                in_queue: r.in_queue,
                is_finished: r.is_finished,
                is_dismissed: r.is_dismissed,
                in_inbox: r.in_inbox,
                is_starred: r.is_starred,
                found_in,
            }
        }))
    }

    /// Attaches `"Found in"` provenance to an existing live reader entry (following
    /// `merged_into_id`) and optionally adds it to the appropriate Want queue (`want:videos` for
    /// video entries, `want:read` for all others) while preserving feed inbox state and
    /// `consumption_log` history.
    ///
    /// Returns `Ok(None)` when `id` does not resolve to a live reader item (`IS_LIVE_ITEM_SQL`).
    pub async fn attach_found_in(
        &self,
        id: &str,
        found_in: &FoundInSource,
        add_to_queue: bool,
    ) -> Result<Option<AttachFoundInOutcome>> {
        let now = now_utc();
        let mut tx = crate::db::begin_write(self.pool, self.write_lock).await?;

        let Some(canon_id) = CatalogRepo::follow_merged_id_in_tx(tx.conn(), id).await? else {
            return Ok(None);
        };

        let mut meta_qb = QueryBuilder::<Sqlite>::new("SELECT i.kind, ");
        meta_qb
            .push(ENTRY_DEFAULT_CONTENT_TYPE_SQL)
            .push(
                " AS content_type, i.url
                 FROM entries i
                 LEFT JOIN entry_state es ON es.entry_id = i.id
                 LEFT JOIN entry_content ec ON ec.entry_id = i.id
                 WHERE i.id = ",
            )
            .push_bind(&canon_id)
            .push(" AND i.merged_into_id IS NULL AND i.kind NOT IN ")
            .push(DEDUP_CONTAINER_KINDS_SQL)
            .push(" AND ")
            .push(IS_LIVE_ITEM_SQL);
        let Some((entry_kind, content_type, entry_url)): Option<(
            EntryKind,
            ContentType,
            Option<String>,
        )> = meta_qb.build_query_as().fetch_optional(tx.conn()).await?
        else {
            return Ok(None);
        };

        let _ = merge_entry_found_in_in_tx(&mut tx, &canon_id, found_in, None, now).await?;

        if add_to_queue {
            let queue_kind =
                if is_video_want_queue_target(entry_kind, content_type, &[entry_url.as_deref()]) {
                    EntryKind::Video
                } else {
                    EntryKind::Article
                };
            let want_col_id =
                entries_core::resolve_default_want_collection_id_in_tx(&mut tx, queue_kind, now)
                    .await?;
            set_collection_flag_membership_in_tx(&mut tx, &want_col_id, &canon_id, true, now)
                .await?;
            restore_dismissed_non_feed_state_in_tx(&mut tx, &canon_id, now).await?;
        }

        let mut item_qb = item_select_query_builder(ItemContentProjection::Full);
        item_qb.push(" WHERE i.id = ").push_bind(&canon_id);
        let item: Item = item_qb.build_query_as().fetch_one(tx.conn()).await?;

        let raw_meta: String = sqlx::query_scalar("SELECT metadata_json FROM entries WHERE id = ?")
            .bind(&canon_id)
            .fetch_one(tx.conn())
            .await?;
        let resolved_found_in = extract_found_in_from_metadata_json(&raw_meta);
        let in_queue = item.in_want_to_read;

        tx.commit().await?;
        Ok(Some(AttachFoundInOutcome { item, in_queue, found_in: resolved_found_in }))
    }

    /// Batch-loads sanitized `found_in` provenance arrays for the given live `entry_ids`.
    /// Entries without any valid provenance are omitted from the returned map.
    pub async fn load_found_in_for_entry_ids(
        &self,
        entry_ids: &[String],
    ) -> Result<HashMap<String, Vec<FoundInSource>>> {
        let mut unique: Vec<&str> = Vec::with_capacity(entry_ids.len());
        let mut seen: HashSet<&str> = HashSet::with_capacity(entry_ids.len());
        for id in entry_ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed) {
                unique.push(trimmed);
            }
        }
        if unique.is_empty() {
            return Ok(HashMap::new());
        }

        let mut conn = self.pool.acquire().await?;
        let rows: Vec<(String, String)> = fetch_chunked_with_builder(&mut conn, &unique, |chunk| {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT id, metadata_json
                 FROM entries
                 WHERE merged_into_id IS NULL
                   AND metadata_json LIKE '%\"found_in\"%'
                   AND id IN (",
            );
            push_bound_id_list(&mut qb, chunk);
            qb.push(")");
            qb
        })
        .await?;

        let mut out = HashMap::new();
        for (id, meta_json) in rows {
            let sources = extract_found_in_from_metadata_json(&meta_json);
            if !sources.is_empty() {
                out.insert(id, sources);
            }
        }
        Ok(out)
    }

    /// Batch-resolves `"Found in"` provenance targets to live reader-openable entries (no N+1
    /// queries): follows `merged_into_id` chains for `raw_entry_ids` and resolves `url_match_keys`
    /// for URL-only provenance records (inserting into `by_url_match_key` only when exactly 1
    /// distinct live canonical target matches).
    pub async fn resolve_found_in_targets(
        &self,
        raw_entry_ids: &[String],
        url_match_keys: &[String],
    ) -> Result<FoundInTargetResolution> {
        if raw_entry_ids.is_empty() && url_match_keys.is_empty() {
            return Ok(FoundInTargetResolution::default());
        }

        let mut tx = crate::db::begin_read(self.pool).await?;

        let mut unique_keys: Vec<&str> = Vec::with_capacity(url_match_keys.len());
        let mut seen_keys: HashSet<&str> = HashSet::with_capacity(url_match_keys.len());
        for mk in url_match_keys {
            let trimmed = mk.trim();
            if !trimmed.is_empty() && seen_keys.insert(trimmed) {
                unique_keys.push(trimmed);
            }
        }

        let mut key_candidates: HashMap<String, Vec<(String, bool)>> = HashMap::new();
        let mut ids_to_follow: Vec<String> = raw_entry_ids.to_vec();
        if !unique_keys.is_empty() {
            let rows: Vec<(String, String, Option<String>)> =
                fetch_chunked_with_builder(tx.conn(), &unique_keys, |chunk| {
                    let mut qb = QueryBuilder::<Sqlite>::new(
                        "SELECT e.url_match_key, e.id, e.merged_into_id
                         FROM entries e
                         WHERE e.kind NOT IN ",
                    );
                    qb.push(DEDUP_CONTAINER_KINDS_SQL).push(" AND e.url_match_key IN (");
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    qb
                })
                .await?;
            for (mk, eid, merged_into) in rows {
                let is_merged = merged_into.is_some();
                if is_merged {
                    ids_to_follow.push(eid.clone());
                }
                key_candidates.entry(mk).or_default().push((eid, is_merged));
            }
        }

        let canon_by_raw = if ids_to_follow.is_empty() {
            HashMap::new()
        } else {
            batch_follow_merged_ids_in_conn(tx.conn(), &ids_to_follow).await?
        };

        let mut all_candidate_ids: Vec<String> = Vec::new();
        let mut seen_cand: HashSet<String> = HashSet::new();
        for raw_id in raw_entry_ids {
            if let Some(canon_id) = canon_by_raw.get(raw_id.trim())
                && seen_cand.insert(canon_id.clone())
            {
                all_candidate_ids.push(canon_id.clone());
            }
        }
        for pairs in key_candidates.values() {
            for (eid, is_merged) in pairs {
                let resolved = if *is_merged {
                    canon_by_raw.get(eid).map(String::as_str)
                } else {
                    Some(eid.as_str())
                };
                if let Some(cid) = resolved
                    && seen_cand.insert(cid.to_owned())
                {
                    all_candidate_ids.push(cid.to_owned());
                }
            }
        }

        let live_targets =
            load_live_reader_found_in_targets_in_tx(tx.conn(), &all_candidate_ids).await?;
        tx.commit().await?;

        Ok(build_found_in_target_resolution(
            raw_entry_ids,
            &canon_by_raw,
            key_candidates,
            &live_targets,
        ))
    }

    /// Batch-loads live simulcast siblings and rebroadcast chain counterparts for each entry ID in
    /// `entry_ids` (using bounded batched SQL queries, zero N+1) so read-time provenance projection
    /// on Queue/Home/Reader never displays an entry's own linked counterpart.
    pub async fn load_self_group_ids_for_entries(
        &self,
        entry_ids: &[String],
    ) -> Result<HashMap<String, HashSet<String>>> {
        let mut unique: Vec<String> = Vec::with_capacity(entry_ids.len());
        let mut seen: HashSet<&str> = HashSet::with_capacity(entry_ids.len());
        for id in entry_ids {
            let trimmed = id.trim();
            if !trimmed.is_empty() && seen.insert(trimmed) {
                unique.push(trimmed.to_owned());
            }
        }
        if unique.is_empty() {
            return Ok(HashMap::new());
        }

        let mut tx = crate::db::begin_read(self.pool).await?;
        let mut adj: HashMap<String, HashSet<String>> = HashMap::new();
        let mut record_edge = |a: String, b: String| {
            adj.entry(a.clone()).or_default().insert(b.clone());
            adj.entry(b).or_default().insert(a);
        };

        let mut frontier: Vec<String> = unique.clone();
        let mut expanded: HashSet<String> = unique.iter().cloned().collect();
        for _ in 0..2 {
            if frontier.is_empty() {
                break;
            }
            let pairs = fetch_live_group_edges_for_frontier_in_tx(tx.conn(), &frontier).await?;
            let mut next_frontier = Vec::new();
            for (a, b) in pairs {
                if expanded.insert(a.clone()) {
                    next_frontier.push(a.clone());
                }
                if expanded.insert(b.clone()) {
                    next_frontier.push(b.clone());
                }
                record_edge(a, b);
            }
            frontier = next_frontier;
        }
        tx.commit().await?;

        let mut out = HashMap::new();
        for root in unique {
            let mut visited: HashSet<String> = HashSet::new();
            let mut stack: Vec<String> = vec![root.clone()];
            visited.insert(root.clone());
            while let Some(cur) = stack.pop() {
                if let Some(neighbors) = adj.get(&cur) {
                    for n in neighbors {
                        if visited.len() < 16 && visited.insert(n.clone()) {
                            stack.push(n.clone());
                        }
                    }
                }
            }
            visited.remove(&root);
            if !visited.is_empty() {
                out.insert(root, visited);
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use roche_core::identity::WANT_TO_READ_COLLECTION_ID;
    use url::Url;

    use super::*;
    use crate::{
        db::{Db, ManualItemInput, NewItem, UpsertEntryInput},
        domain::{ConsumptionStatus, FeedType, ItemStatus, MediaType},
    };

    #[tokio::test]
    async fn attach_found_in_restores_dismissed_manual_item_clears_read_at_and_skips_spurious_hlc_bump()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let url = Url::parse("https://example.com/dismissed-manual").unwrap();
        let (saved, _) =
            db.items().save_manual_with_tags(&url, "Dismissed Manual", &[]).await.unwrap();
        assert!(db.items().dismiss(&saved.id).await.unwrap());

        let read_at_when_dismissed: Option<String> =
            sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
                .bind(&saved.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(read_at_when_dismissed.is_some(), "dismissing manual item sets read_at");

        let lookup_dismissed = db
            .items()
            .lookup_by_canonical_url(
                url.as_str(),
                url.as_str(),
                canonicalize_url_match_key(url.as_str()).as_deref(),
                None,
            )
            .await
            .unwrap()
            .unwrap();
        assert!(lookup_dismissed.is_dismissed);
        assert!(!lookup_dismissed.in_queue);

        let src = FoundInSource {
            entry_id: Some("src-1".to_owned()),
            title: "Source Article".to_owned(),
            url: Some("https://source.example.com/1".to_owned()),
            source_name: None,
            saved_at: Some("2026-12-28T10:00:00Z".to_owned()),
        };
        let outcome = db.items().attach_found_in(&saved.id, &src, true).await.unwrap().unwrap();
        assert!(outcome.in_queue);
        assert_eq!(outcome.item.status, ItemStatus::Unread);
        assert_eq!(outcome.found_in.len(), 1);

        // `entry_state.read_at` MUST be cleared so removing from want:read does not snap back to Dismissed.
        let read_at_after: Option<String> =
            sqlx::query_scalar("SELECT read_at FROM entry_state WHERE entry_id = ?")
                .bind(&saved.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(read_at_after.is_none(), "re-queueing dismissed manual item must clear read_at");

        db.catalog().remove_collection_entry(WANT_TO_READ_COLLECTION_ID, &saved.id).await.unwrap();
        let after_remove = db
            .items()
            .lookup_by_canonical_url(
                url.as_str(),
                url.as_str(),
                canonicalize_url_match_key(url.as_str()).as_deref(),
                None,
            )
            .await
            .unwrap()
            .unwrap();
        assert!(!after_remove.in_queue);
        assert!(!after_remove.is_dismissed, "cleared read_at must stay un-dismissed after removal");

        // Re-attaching the exact same source with a later saved_at must keep the earlier saved_at
        // and not spuriously bump entries.hlc when metadata_json did not change.
        let hlc_before: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&saved.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        let dup_later = FoundInSource { saved_at: Some("2026-12-28T15:00:00Z".to_owned()), ..src };
        let _ = db.items().attach_found_in(&saved.id, &dup_later, false).await.unwrap().unwrap();
        let hlc_after: String = sqlx::query_scalar("SELECT hlc FROM entries WHERE id = ?")
            .bind(&saved.id)
            .fetch_one(db.pool())
            .await
            .unwrap();
        assert_eq!(hlc_after, hlc_before, "idempotent re-attach must not spuriously bump HLC");
    }

    #[tokio::test]
    async fn attach_found_in_routes_content_type_video_to_want_videos() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let url = Url::parse("https://cdn.example.com/talk.mp4").unwrap();
        let entry = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Direct Talk".to_owned(),
                url: Some(url.as_str().to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query("INSERT INTO entry_content (entry_id, content_type) VALUES (?, 'video')")
            .bind(&entry.id)
            .execute(db.pool())
            .await
            .unwrap();

        let src = FoundInSource {
            entry_id: Some("src-2".to_owned()),
            title: "Show Notes".to_owned(),
            url: Some("https://source.example.com/2".to_owned()),
            source_name: None,
            saved_at: None,
        };
        let outcome = db.items().attach_found_in(&entry.id, &src, true).await.unwrap().unwrap();
        assert!(outcome.in_queue);
        let in_want_videos: Option<i64> = sqlx::query_scalar(
            "SELECT 1 FROM collection_entries ce
             JOIN collection_specs cs ON cs.collection_id = ce.collection_id
             WHERE cs.slug = 'want:videos' AND ce.entry_id = ?",
        )
        .bind(&entry.id)
        .fetch_optional(db.pool())
        .await
        .unwrap();
        assert!(in_want_videos.is_some());
    }

    #[tokio::test]
    async fn resolve_found_in_targets_handles_local_pdf_ambiguity_and_skips_non_reader_entries() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        // URL-less local PDF entry with entry_content + local entry_media -> reader-openable.
        let local_pdf = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Paper),
                title: "Local Lecture Notes".to_owned(),
                url: None,
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query("INSERT INTO entry_content (entry_id, content_type) VALUES (?, 'pdf')")
            .bind(&local_pdf.id)
            .execute(db.pool())
            .await
            .unwrap();
        db.media()
            .create(&local_pdf.id, MediaType::Pdf, "/tmp/local-notes.pdf", Some(1024), None)
            .await
            .unwrap();

        // Thumbnail-only URL-less entry without content_html or local file -> NOT reader-openable.
        let thumb_only = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Thumb Only".to_owned(),
                url: None,
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        sqlx::query("INSERT INTO entry_content (entry_id, content_type) VALUES (?, 'article')")
            .bind(&thumb_only.id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO entry_media (id, entry_id, media_type, remote_url, created_at)
             VALUES ('thumb-1', ?, 'thumbnail', 'https://cdn.example.com/t.jpg', ?)",
        )
        .bind(&thumb_only.id)
        .bind(now_utc())
        .execute(db.pool())
        .await
        .unwrap();

        // Title-only catalog Book without content/media -> NOT reader-openable.
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Dune".to_owned(),
                url: None,
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        // Shared show homepage URL across 2 podcast episodes -> ambiguous, MUST NOT resolve in
        // either resolve_found_in_targets or lookup_by_canonical_url.
        let pod_feed_url = Url::parse("https://podcast.example.com/feed.xml").unwrap();
        let pod_feed = db
            .feeds()
            .create(FeedType::Podcast, &pod_feed_url, Some("Systems Cast"), None)
            .await
            .unwrap();
        let shared_home = "https://podcast.example.com/";
        let shared_mk = canonicalize_url_match_key(shared_home).unwrap();
        for (idx, title) in ["Episode 1", "Episode 2"].into_iter().enumerate() {
            let ep = db
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::PodcastEpisode),
                    title: title.to_owned(),
                    url: Some(format!("https://podcast.example.com/ep-{idx}")),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            sqlx::query("UPDATE entries SET url = ?, url_match_key = ? WHERE id = ?")
                .bind(shared_home)
                .bind(&shared_mk)
                .bind(&ep.id)
                .execute(db.pool())
                .await
                .unwrap();
            sqlx::query(
                "INSERT INTO entry_state (entry_id, inbox_state, progress, updated_at, hlc)
                 VALUES (?, 'unread', 0.0, ?, 'hlc-ep')",
            )
            .bind(&ep.id)
            .bind(now_utc())
            .execute(db.pool())
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc)
                 VALUES (?, ?, ?, 'hlc-ce')",
            )
            .bind(&pod_feed.id)
            .bind(&ep.id)
            .bind(now_utc())
            .execute(db.pool())
            .await
            .unwrap();
        }

        let manual_url = Url::parse("https://example.com/from-pdf").unwrap();
        let (manual_item, _) = db
            .items()
            .save_manual_input_with_tags(&ManualItemInput {
                url: &manual_url,
                title: "Cited Paper",
                summary: None,
                content_html: None,
                thumbnail_url: None,
                audio_url: None,
                duration: None,
                content_type: ContentType::Article,
                tags: &[],
                found_in: Some(&FoundInSource {
                    entry_id: Some(local_pdf.id.clone()),
                    title: "Local Lecture Notes".to_owned(),
                    url: Some("localpdf://notes-1".to_owned()),
                    source_name: None,
                    saved_at: None,
                }),
            })
            .await
            .unwrap();

        let loaded = db
            .items()
            .load_found_in_for_entry_ids(std::slice::from_ref(&manual_item.id))
            .await
            .unwrap();
        assert_eq!(loaded.get(&manual_item.id).unwrap().len(), 1);
        assert_eq!(loaded.get(&manual_item.id).unwrap()[0].url, None);

        let resolution = db
            .items()
            .resolve_found_in_targets(
                &[local_pdf.id.clone(), thumb_only.id.clone(), book.id.clone()],
                std::slice::from_ref(&shared_mk),
            )
            .await
            .unwrap();
        assert!(resolution.by_raw_id.contains_key(&local_pdf.id));
        assert!(!resolution.by_raw_id.contains_key(&thumb_only.id));
        assert!(!resolution.by_raw_id.contains_key(&book.id));
        assert!(
            !resolution.by_url_match_key.contains_key(&shared_mk),
            "shared show homepage URL across 2 podcast episodes must not resolve arbitrarily"
        );

        let ambig_lookup = db
            .items()
            .lookup_by_canonical_url(shared_home, shared_home, Some(&shared_mk), None)
            .await
            .unwrap();
        assert!(
            ambig_lookup.is_none(),
            "lookup_by_canonical_url must return None when 2+ podcast episodes share url_match_key"
        );
    }

    #[tokio::test]
    async fn non_live_catalog_entries_never_match_or_shadow_and_private_feed_promotion_bumps_seq() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        // 1. Finished non-live Book with URL must NOT match lookup and MUST return None on attach_found_in.
        let shared_url = Url::parse("https://example.com/shared-book-and-article").unwrap();
        let book = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Finished Book".to_owned(),
                url: Some(shared_url.as_str().to_owned()),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        db.catalog()
            .log_consumption(&book.id, ConsumptionStatus::Consumed, None, None)
            .await
            .unwrap();

        let mk = canonicalize_url_match_key(shared_url.as_str()).unwrap();
        assert!(
            db.items()
                .lookup_by_canonical_url(shared_url.as_str(), shared_url.as_str(), Some(&mk), None)
                .await
                .unwrap()
                .is_none(),
            "non-live Book must not match lookup"
        );
        let prov = FoundInSource {
            entry_id: Some("origin-1".to_owned()),
            title: "Origin".to_owned(),
            url: Some("https://origin.example.com/1".to_owned()),
            source_name: None,
            saved_at: None,
        };
        assert!(
            db.items().attach_found_in(&book.id, &prov, true).await.unwrap().is_none(),
            "non-live Book must return None on attach_found_in"
        );

        // Now add a live Article at the same URL — finished Book MUST NOT shadow the live Article!
        let feed_url = Url::parse("https://blog.example.com/feed.xml").unwrap();
        let feed = db.feeds().create(FeedType::Rss, &feed_url, Some("Blog"), None).await.unwrap();
        let live_art = db
            .items()
            .create(&NewItem {
                feed_id: Some(&feed.id),
                title: "Live Article Review",
                url: &shared_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        let found = db
            .items()
            .lookup_by_canonical_url(shared_url.as_str(), shared_url.as_str(), Some(&mk), None)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(found.entry_id, live_art.id, "finished Book must not shadow live Article");

        // 2. Promoting an item from a private (non-public) feed via attach_found_in bumps sync_seq
        //    AND content_sync_seq!
        let priv_feed_url = Url::parse("http://127.0.0.1:8080/private-rss.xml").unwrap();
        let priv_feed = db
            .feeds()
            .create(FeedType::Rss, &priv_feed_url, Some("Private Feed"), None)
            .await
            .unwrap();
        let priv_item_url = Url::parse("https://public.example.com/promoted-from-private").unwrap();
        let priv_item = db
            .items()
            .create(&NewItem {
                feed_id: Some(&priv_feed.id),
                title: "Private Feed Item",
                url: &priv_item_url,
                author: None,
                published_at: None,
                summary: None,
                content_type: ContentType::Article,
            })
            .await
            .unwrap();

        let (sync_before, content_before): (i64, i64) =
            sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
                .bind(&priv_item.id)
                .fetch_one(db.pool())
                .await
                .unwrap();

        let outcome =
            db.items().attach_found_in(&priv_item.id, &prov, true).await.unwrap().unwrap();
        assert!(outcome.in_queue);

        let (sync_after, content_after): (i64, i64) =
            sqlx::query_as("SELECT sync_seq, content_sync_seq FROM entries WHERE id = ?")
                .bind(&priv_item.id)
                .fetch_one(db.pool())
                .await
                .unwrap();
        assert!(sync_after > sync_before, "sync_seq must advance on private-feed promotion");
        assert!(
            content_after > content_before,
            "content_sync_seq must advance on private-feed promotion"
        );
    }

    #[tokio::test]
    async fn self_ref_blocked_for_secondary_identifiers_and_merged_url_and_cycles_safe() {
        let db = Db::connect("sqlite::memory:").await.unwrap();

        // Entry with secondary URL + arXiv identifier (and a merged duplicate with another URL).
        let main_url = Url::parse("https://example.com/canonical-paper").unwrap();
        let (canon, _) =
            db.items().save_manual_with_tags(&main_url, "Canon Paper", &[]).await.unwrap();
        let dup_url = Url::parse("https://example.com/legacy-paper-url").unwrap();
        let (dup, _) =
            db.items().save_manual_with_tags(&dup_url, "Legacy Paper", &[]).await.unwrap();
        db.catalog().merge_entries(&dup.id, &canon.id).await.unwrap();

        sqlx::query(
            "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('arxiv', '2301.07041v1', ?)",
        )
        .bind(&canon.id)
        .execute(db.pool())
        .await
        .unwrap();

        // Attaching provenance pointing to the merged legacy URL variant OR arXiv v2 variant
        // must be treated as a self-reference and ignored.
        for self_src in [
            FoundInSource {
                entry_id: None,
                title: "Legacy Alias".to_owned(),
                url: Some("http://www.example.com/legacy-paper-url/?utm_source=hn".to_owned()),
                source_name: None,
                saved_at: None,
            },
            FoundInSource {
                entry_id: None,
                title: "arXiv v2 Variant".to_owned(),
                url: Some("https://arxiv.org/pdf/2301.07041v2.pdf".to_owned()),
                source_name: None,
                saved_at: None,
            },
        ] {
            let out =
                db.items().attach_found_in(&canon.id, &self_src, false).await.unwrap().unwrap();
            assert!(out.found_in.is_empty(), "secondary/merged self-ref must be skipped");
        }

        // Versioned arXiv lookup: stored '2301.07041v1' matched by 'https://arxiv.org/pdf/2301.07041v2.pdf'
        let ar_match = db
            .items()
            .lookup_by_canonical_url(
                "https://arxiv.org/pdf/2301.07041v2.pdf",
                "https://arxiv.org/pdf/2301.07041v2.pdf",
                canonicalize_url_match_key("https://arxiv.org/pdf/2301.07041v2.pdf").as_deref(),
                Some("2301.07041v2"),
            )
            .await
            .unwrap()
            .unwrap();
        assert_eq!(ar_match.entry_id, canon.id);

        // Multi-hop merge chain (A -> B -> C) and cycle (X -> Y -> X).
        let url_a = Url::parse("https://example.com/chain-a").unwrap();
        let url_b = Url::parse("https://example.com/chain-b").unwrap();
        let url_c = Url::parse("https://example.com/chain-c").unwrap();
        let (ea, _) = db.items().save_manual_with_tags(&url_a, "Chain A", &[]).await.unwrap();
        let (eb, _) = db.items().save_manual_with_tags(&url_b, "Chain B", &[]).await.unwrap();
        let (ec, _) = db.items().save_manual_with_tags(&url_c, "Chain C", &[]).await.unwrap();
        sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
            .bind(&eb.id)
            .bind(&ea.id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
            .bind(&ec.id)
            .bind(&eb.id)
            .execute(db.pool())
            .await
            .unwrap();

        let url_x = Url::parse("https://example.com/cycle-x").unwrap();
        let url_y = Url::parse("https://example.com/cycle-y").unwrap();
        let (ex, _) = db.items().save_manual_with_tags(&url_x, "Cycle X", &[]).await.unwrap();
        let (ey, _) = db.items().save_manual_with_tags(&url_y, "Cycle Y", &[]).await.unwrap();
        sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
            .bind(&ey.id)
            .bind(&ex.id)
            .execute(db.pool())
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET merged_into_id = ? WHERE id = ?")
            .bind(&ex.id)
            .bind(&ey.id)
            .execute(db.pool())
            .await
            .unwrap();

        // Lookup follows A -> B -> C, and handles cycle X -> Y -> X cleanly without hanging.
        let chain_lookup = db
            .items()
            .lookup_by_canonical_url(
                url_a.as_str(),
                url_a.as_str(),
                canonicalize_url_match_key(url_a.as_str()).as_deref(),
                None,
            )
            .await
            .unwrap()
            .unwrap();
        assert_eq!(chain_lookup.entry_id, ec.id);

        let cycle_lookup = db
            .items()
            .lookup_by_canonical_url(
                url_x.as_str(),
                url_x.as_str(),
                canonicalize_url_match_key(url_x.as_str()).as_deref(),
                None,
            )
            .await
            .unwrap();
        assert!(cycle_lookup.is_none());

        // attach_found_in follows A -> B -> C and returns None on cycle.
        let src = FoundInSource {
            entry_id: Some("external-src".to_owned()),
            title: "External".to_owned(),
            url: Some("https://ext.example.com/1".to_owned()),
            source_name: None,
            saved_at: None,
        };
        let chain_attach = db.items().attach_found_in(&ea.id, &src, false).await.unwrap().unwrap();
        assert_eq!(chain_attach.item.id, ec.id);
        assert!(db.items().attach_found_in(&ex.id, &src, false).await.unwrap().is_none());

        // resolve_found_in_targets resolves A -> C and drops cycle X cleanly.
        let resolved = db
            .items()
            .resolve_found_in_targets(&[ea.id.clone(), ex.id.clone()], &[])
            .await
            .unwrap();
        assert_eq!(resolved.by_raw_id.get(&ea.id).map(|t| t.id.as_str()), Some(ec.id.as_str()));
        assert!(!resolved.by_raw_id.contains_key(&ex.id));
    }
}
