use std::collections::HashSet;

use roche_core::{
    hlc::HlcTimestamp,
    hrw::SERVER_PEER_ID,
    identity::{
        CollectionMembershipsDigestHasher, UP_NEXT_COLLECTION_ID, collection_entry_natural_key,
    },
    url_guard::{is_syncable_public_url, is_syncable_tombstone},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::{
    super::{
        CachedMembershipDigest, MembershipDigestCache, MembershipDigestCacheKey,
        models::{
            MAX_REPAIR_GENERATORS, MAX_REPAIR_PAIRS, SyncCollectionEntryRecord,
            SyncCollectionGeneratorRecord, SyncCollectionMembershipGroup,
            SyncCollectionMembershipsSnapshot, SyncEntryRecord, SyncMembershipRepairPair,
            SyncMembershipRepairRequest, SyncMembershipRepairResponse,
        },
        tombstones::SyncTombstone,
    },
    RawSyncEntryRow, SyncRepo,
    delta::filter_non_public_feed_generators,
};
use crate::db::{
    ActivityEntityType, DbError, DbResult as Result,
    query_util::{fetch_chunked_by_ids, fetch_chunked_with_builder, push_bound_id_list},
};

const MEMBERSHIP_SCAN_CHUNK_SIZE: usize = 4_096;
const MAX_SNAPSHOT_MEMBERSHIPS: usize = 250_000;
const MAX_REPAIR_CONTENT_HTML_BYTES: usize = 16 * 1024 * 1024;

pub(in crate::db::sync) const LIVE_MANUAL_COLLECTION_IDS_SQL: &str = "
    SELECT cs.collection_id
    FROM collection_specs cs
    JOIN entries c ON c.id = cs.collection_id
    WHERE cs.collection_role IN ('list', 'want')
      AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
      AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
";

pub(in crate::db::sync) const LIVE_COLLECTION_MEMBERS_FIRST_SQL: &str = "
    SELECT ce.entry_id, fs.feed_url
    FROM collection_entries ce
    CROSS JOIN entries e ON e.id = ce.entry_id
    LEFT JOIN feed_sources fs ON fs.collection_id = ce.entry_id
    WHERE ce.collection_id = ?
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
    ORDER BY ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

pub(in crate::db::sync) const LIVE_COLLECTION_MEMBERS_AFTER_SQL: &str = "
    SELECT ce.entry_id, fs.feed_url
    FROM collection_entries ce
    CROSS JOIN entries e ON e.id = ce.entry_id
    LEFT JOIN feed_sources fs ON fs.collection_id = ce.entry_id
    WHERE ce.collection_id = ?
      AND ce.entry_id COLLATE BINARY > ?
      AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
    ORDER BY ce.entry_id COLLATE BINARY ASC
    LIMIT ?
";

impl SyncRepo<'_> {
    /// Returns the authoritative snapshot of all live syncable manual/want collection
    /// memberships along with the current `sync_seq` and canonical SHA-256 digest.
    pub async fn list_collection_memberships_snapshot(
        &self,
    ) -> Result<SyncCollectionMembershipsSnapshot> {
        let mut tx = crate::db::begin_read(self.pool).await?;
        let (sync_seq, restore_epoch, memberships_version): (i64, i64, i64) = sqlx::query_as(
            "SELECT current_seq, restore_epoch, memberships_version
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(tx.conn())
        .await?;
        let cache_key = MembershipDigestCacheKey { restore_epoch, memberships_version };
        let collection_ids = Self::load_live_manual_collection_ids_in_tx(tx.conn()).await?;
        let mut hasher = CollectionMembershipsDigestHasher::new();
        let mut collections: Vec<SyncCollectionMembershipGroup> = Vec::new();
        let mut total_rows = 0usize;

        for collection_id in collection_ids {
            let mut entry_ids: Vec<String> = Vec::new();
            let mut last_entry_id: Option<String> = None;
            loop {
                let raw_chunk = Self::fetch_live_collection_members_chunk_in_tx(
                    tx.conn(),
                    &collection_id,
                    last_entry_id.as_deref(),
                )
                .await?;
                if raw_chunk.is_empty() {
                    break;
                }
                let raw_len = raw_chunk.len();
                last_entry_id = raw_chunk.last().map(|(e, _)| e.clone());
                for (entry_id, entry_feed_url) in raw_chunk {
                    if entry_feed_url.as_deref().is_some_and(|u| !is_syncable_public_url(u)) {
                        continue;
                    }
                    total_rows = total_rows.saturating_add(1);
                    if total_rows > MAX_SNAPSHOT_MEMBERSHIPS {
                        self.memberships_digest_cache.put(cache_key, None);
                        return Err(crate::db::DbError::InvalidInput(format!(
                            "Collection memberships snapshot exceeds limit ({MAX_SNAPSHOT_MEMBERSHIPS})"
                        )));
                    }
                    hasher.update(&collection_id, &entry_id);
                    entry_ids.push(entry_id);
                }
                if raw_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                    break;
                }
            }
            if !entry_ids.is_empty() {
                collections.push(SyncCollectionMembershipGroup { collection_id, entry_ids });
            }
        }
        tx.commit().await?;

        let digest = hasher.finalize();
        self.memberships_digest_cache.put(cache_key, Some(digest.clone()));
        Ok(SyncCollectionMembershipsSnapshot { sync_seq, digest, collections })
    }

    pub(super) async fn load_collection_memberships_digest_in_tx(
        conn: &mut SqliteConnection,
        cache_key: MembershipDigestCacheKey,
        cache: &MembershipDigestCache,
    ) -> Result<Option<String>> {
        if let CachedMembershipDigest::Hit(hit) = cache.get(cache_key) {
            return Ok(hit);
        }
        let digest = Self::compute_collection_memberships_digest_in_tx(conn).await?;
        cache.put(cache_key, digest.clone());
        Ok(digest)
    }

    async fn compute_collection_memberships_digest_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<Option<String>> {
        let collection_ids = Self::load_live_manual_collection_ids_in_tx(conn).await?;
        let mut hasher = CollectionMembershipsDigestHasher::new();
        let mut total_rows = 0usize;
        for collection_id in &collection_ids {
            let mut last_entry_id: Option<String> = None;
            loop {
                let raw_chunk = Self::fetch_live_collection_members_chunk_in_tx(
                    conn,
                    collection_id,
                    last_entry_id.as_deref(),
                )
                .await?;
                if raw_chunk.is_empty() {
                    break;
                }
                let raw_len = raw_chunk.len();
                last_entry_id = raw_chunk.last().map(|(e, _)| e.clone());
                for (entry_id, entry_feed_url) in &raw_chunk {
                    if entry_feed_url.as_deref().is_some_and(|u| !is_syncable_public_url(u)) {
                        continue;
                    }
                    total_rows = total_rows.saturating_add(1);
                    if total_rows > MAX_SNAPSHOT_MEMBERSHIPS {
                        return Ok(None);
                    }
                    hasher.update(collection_id, entry_id);
                }
                if raw_len < MEMBERSHIP_SCAN_CHUNK_SIZE {
                    break;
                }
            }
        }
        Ok(Some(hasher.finalize()))
    }

    async fn load_live_manual_collection_ids_in_tx(
        conn: &mut SqliteConnection,
    ) -> Result<Vec<String>> {
        let mut collection_ids: Vec<String> =
            sqlx::query_scalar(LIVE_MANUAL_COLLECTION_IDS_SQL).fetch_all(&mut *conn).await?;
        collection_ids.sort_unstable_by(|a, b| a.as_bytes().cmp(b.as_bytes()));
        Ok(collection_ids)
    }

    async fn fetch_live_collection_members_chunk_in_tx(
        conn: &mut SqliteConnection,
        collection_id: &str,
        after_entry_id: Option<&str>,
    ) -> Result<Vec<(String, Option<String>)>> {
        let limit = i64::try_from(MEMBERSHIP_SCAN_CHUNK_SIZE).unwrap_or(4096);
        let rows: Vec<(String, Option<String>)> = if let Some(entry_id) = after_entry_id {
            sqlx::query_as(LIVE_COLLECTION_MEMBERS_AFTER_SQL)
                .bind(collection_id)
                .bind(entry_id)
                .bind(limit)
                .fetch_all(&mut *conn)
                .await?
        } else {
            sqlx::query_as(LIVE_COLLECTION_MEMBERS_FIRST_SQL)
                .bind(collection_id)
                .bind(limit)
                .fetch_all(&mut *conn)
                .await?
        };
        Ok(rows)
    }

    /// Targeted anti-entropy repair returning exact live memberships, generators, tombstones, and
    /// full-content entries (including merge-redirect targets) for a bounded set of drifted
    /// `(collection_id, entry_id)` pairs and generator collection IDs inside a single lock-free
    /// `ReadTx`.
    pub async fn repair_collection_memberships(
        &self,
        req: &SyncMembershipRepairRequest,
    ) -> Result<SyncMembershipRepairResponse> {
        self.repair_collection_memberships_with_html_cap(req, MAX_REPAIR_CONTENT_HTML_BYTES).await
    }

    pub(in crate::db::sync) async fn repair_collection_memberships_with_html_cap(
        &self,
        req: &SyncMembershipRepairRequest,
        max_total_html_bytes: usize,
    ) -> Result<SyncMembershipRepairResponse> {
        if req.pairs.len() > MAX_REPAIR_PAIRS {
            return Err(DbError::InvalidInput(format!(
                "Repair request exceeds maximum pairs limit ({MAX_REPAIR_PAIRS})"
            )));
        }
        if req.generator_collection_ids.len() > MAX_REPAIR_GENERATORS {
            return Err(DbError::InvalidInput(format!(
                "Repair request exceeds maximum generators limit ({MAX_REPAIR_GENERATORS})"
            )));
        }

        let mut tx = crate::db::begin_read(self.pool).await?;
        let (sync_seq, last_hlc): (i64, String) =
            sqlx::query_as("SELECT current_seq, last_hlc FROM sync_clock WHERE id = 1")
                .fetch_one(tx.conn())
                .await?;
        let now = crate::util::clock::now_utc();
        let server_hlc = if last_hlc.is_empty() {
            HlcTimestamp::new(now.timestamp_millis(), 0, SERVER_PEER_ID).encode()
        } else {
            last_hlc
        };

        let non_public_feed_ids = Self::load_non_public_feed_ids_in_tx(tx.conn()).await?;
        let pairs = deduplicate_repair_pairs(&req.pairs, &non_public_feed_ids);
        let gen_ids =
            deduplicate_repair_gen_ids(&req.generator_collection_ids, &non_public_feed_ids);

        if pairs.is_empty() && gen_ids.is_empty() {
            tx.commit().await?;
            return Ok(SyncMembershipRepairResponse {
                server_peer_id: SERVER_PEER_ID.to_owned(),
                sync_seq,
                server_hlc,
                sync_timestamp: now,
                entries: Vec::new(),
                collection_entries: Vec::new(),
                collection_generators: Vec::new(),
                tombstones: Vec::new(),
            });
        }

        let mut collection_entries =
            Self::load_repair_collection_entries_in_tx(tx.conn(), &pairs).await?;
        let mut collection_generators =
            Self::load_repair_generators_in_tx(tx.conn(), &gen_ids).await?;
        filter_non_public_feed_generators(&non_public_feed_ids, &mut collection_generators);
        Self::append_missing_generator_memberships_in_tx(
            tx.conn(),
            &mut collection_entries,
            &collection_generators,
        )
        .await?;
        if !non_public_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !non_public_feed_ids.contains(&ce.collection_id)
                    && !non_public_feed_ids.contains(&ce.entry_id)
            });
        }

        let tombstones = Self::load_repair_tombstones_in_tx(tx.conn(), &pairs, &gen_ids).await?;
        let (entries, skipped_feed_ids) = Self::load_repair_entries_in_tx(
            tx.conn(),
            &pairs,
            &gen_ids,
            &collection_entries,
            &collection_generators,
            &non_public_feed_ids,
            max_total_html_bytes,
        )
        .await?;
        if !skipped_feed_ids.is_empty() {
            collection_entries.retain(|ce| {
                !skipped_feed_ids.contains(&ce.collection_id)
                    && !skipped_feed_ids.contains(&ce.entry_id)
            });
            filter_non_public_feed_generators(&skipped_feed_ids, &mut collection_generators);
        }
        tx.commit().await?;

        Ok(SyncMembershipRepairResponse {
            server_peer_id: SERVER_PEER_ID.to_owned(),
            sync_seq,
            server_hlc,
            sync_timestamp: now,
            entries,
            collection_entries,
            collection_generators,
            tombstones,
        })
    }

    async fn load_repair_collection_entries_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
    ) -> Result<Vec<SyncCollectionEntryRecord>> {
        let mut out = Vec::new();
        for chunk in pairs.chunks(200) {
            let mut qb = QueryBuilder::<Sqlite>::new("WITH k(cid, eid) AS (");
            qb.push_values(chunk, |mut b, (cid, eid)| {
                b.push_bind(cid).push_bind(eid);
            });
            qb.push(
                ") SELECT ce.collection_id, ce.entry_id, ce.position, ce.added_at, ce.hlc
                   FROM k
                   JOIN collection_entries ce
                     ON ce.collection_id = k.cid AND ce.entry_id = k.eid
                   JOIN collection_specs cs ON cs.collection_id = ce.collection_id
                   JOIN entries c ON c.id = ce.collection_id
                   JOIN entries e ON e.id = ce.entry_id
                   WHERE cs.collection_role IN ('list', 'want')
                     AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
                     AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
                     AND (e.merged_into_id IS NULL OR e.merged_into_id = '')
                   ORDER BY ce.collection_id ASC, ce.entry_id ASC",
            );
            let rows: Vec<SyncCollectionEntryRecord> =
                qb.build_query_as().persistent(chunk.len() == 200).fetch_all(&mut *conn).await?;
            out.extend(rows);
        }
        Ok(out)
    }

    async fn load_repair_generators_in_tx(
        conn: &mut SqliteConnection,
        gen_ids: &[String],
    ) -> Result<Vec<SyncCollectionGeneratorRecord>> {
        if gen_ids.is_empty() {
            return Ok(Vec::new());
        }
        let rows: Vec<SyncCollectionGeneratorRecord> = fetch_chunked_by_ids(
            conn,
            gen_ids,
            "SELECT cg.collection_id, cg.enabled, cg.current_entry_id, cg.drawn_at,
                    cg.updated_at, cg.hlc
             FROM collection_generators cg
             JOIN collection_specs cs ON cs.collection_id = cg.collection_id
             JOIN entries c ON c.id = cg.collection_id
             WHERE cs.collection_role IN ('list', 'want')
               AND (cs.rule_json IS NULL OR TRIM(cs.rule_json) = '')
               AND (c.merged_into_id IS NULL OR c.merged_into_id = '')
               AND cg.collection_id IN (",
            ") ORDER BY cg.collection_id ASC",
        )
        .await?;
        Ok(rows)
    }

    async fn load_repair_tombstones_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
        gen_ids: &[String],
    ) -> Result<Vec<SyncTombstone>> {
        let mut tombstones = Vec::new();
        if !pairs.is_empty() {
            let ce_keys: Vec<String> =
                pairs.iter().map(|(cid, eid)| collection_entry_natural_key(cid, eid)).collect();
            let ce_rows: Vec<SyncTombstone> = fetch_chunked_with_builder(conn, &ce_keys, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entity_type, natural_key, deleted_at, hlc
                     FROM sync_tombstones
                     WHERE entity_type = ",
                );
                qb.push_bind(ActivityEntityType::CollectionEntry).push(" AND natural_key IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
            tombstones.extend(ce_rows);
        }

        let mut entry_keys: Vec<String> = Vec::new();
        let mut seen_entry_keys: HashSet<&str> = HashSet::new();
        for (cid, eid) in pairs {
            if seen_entry_keys.insert(cid.as_str()) {
                entry_keys.push(cid.clone());
            }
            if seen_entry_keys.insert(eid.as_str()) {
                entry_keys.push(eid.clone());
            }
        }
        for gid in gen_ids {
            if seen_entry_keys.insert(gid.as_str()) {
                entry_keys.push(gid.clone());
            }
        }
        if !entry_keys.is_empty() {
            let entry_rows: Vec<SyncTombstone> =
                fetch_chunked_with_builder(conn, &entry_keys, |chunk| {
                    let mut qb = QueryBuilder::<Sqlite>::new(
                        "SELECT entity_type, natural_key, deleted_at, hlc
                         FROM sync_tombstones
                         WHERE entity_type = ",
                    );
                    qb.push_bind(ActivityEntityType::Entry).push(" AND natural_key IN (");
                    push_bound_id_list(&mut qb, chunk);
                    qb.push(")");
                    qb
                })
                .await?;
            tombstones.extend(entry_rows);
        }

        if !gen_ids.is_empty() {
            let gen_rows: Vec<SyncTombstone> = fetch_chunked_with_builder(conn, gen_ids, |chunk| {
                let mut qb = QueryBuilder::<Sqlite>::new(
                    "SELECT entity_type, natural_key, deleted_at, hlc
                         FROM sync_tombstones
                         WHERE entity_type = ",
                );
                qb.push_bind(ActivityEntityType::CollectionGenerator).push(" AND natural_key IN (");
                push_bound_id_list(&mut qb, chunk);
                qb.push(")");
                qb
            })
            .await?;
            tombstones.extend(gen_rows);
        }

        tombstones.retain(|t| is_syncable_tombstone(t.entity_type.as_str(), &t.natural_key));
        Ok(tombstones)
    }

    async fn load_repair_entries_in_tx(
        conn: &mut SqliteConnection,
        pairs: &[(String, String)],
        gen_ids: &[String],
        collection_entries: &[SyncCollectionEntryRecord],
        collection_generators: &[SyncCollectionGeneratorRecord],
        non_public_feed_ids: &HashSet<String>,
        max_total_html_bytes: usize,
    ) -> Result<(Vec<SyncEntryRecord>, HashSet<String>)> {
        let mut candidate_ids: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        let mut push_id = |id: &str| {
            let trimmed = id.trim();
            if !trimmed.is_empty()
                && trimmed != UP_NEXT_COLLECTION_ID
                && !non_public_feed_ids.contains(trimmed)
                && seen.insert(trimmed.to_owned())
            {
                candidate_ids.push(trimmed.to_owned());
            }
        };
        for (cid, eid) in pairs {
            push_id(cid);
            push_id(eid);
        }
        for gid in gen_ids {
            push_id(gid);
        }
        for ce in collection_entries {
            push_id(&ce.collection_id);
            push_id(&ce.entry_id);
        }
        for g in collection_generators {
            push_id(&g.collection_id);
            if let Some(ref cur) = g.current_entry_id {
                push_id(cur);
            }
        }
        if candidate_ids.is_empty() {
            return Ok((Vec::new(), HashSet::new()));
        }

        let mut raw_entries =
            Self::fetch_referenced_entries_in_tx(conn, &candidate_ids, None, None)
                .await?
                .map_or_else(Vec::new, |(rows, _)| rows);

        // Follow `merged_into_id` chains so repairing peers always receive canonical merge targets
        // alongside any merged duplicate entries.
        let mut present_ids: HashSet<String> = raw_entries.iter().map(|r| r.id.clone()).collect();
        let mut next_targets =
            collect_repair_merge_targets(&raw_entries, &present_ids, non_public_feed_ids);
        for _ in 0..16 {
            if next_targets.is_empty() {
                break;
            }
            let hop_rows = Self::fetch_referenced_entries_in_tx(conn, &next_targets, None, None)
                .await?
                .map_or_else(Vec::new, |(rows, _)| rows);
            if hop_rows.is_empty() {
                break;
            }
            for row in &hop_rows {
                present_ids.insert(row.id.clone());
            }
            next_targets =
                collect_repair_merge_targets(&hop_rows, &present_ids, non_public_feed_ids);
            raw_entries.extend(hop_rows);
        }

        if !non_public_feed_ids.is_empty() {
            raw_entries.retain(|r| !non_public_feed_ids.contains(&r.id));
        }
        let private_feed_member_ids = Self::filter_pure_private_feed_entries_in_tx(
            conn,
            &mut raw_entries,
            non_public_feed_ids,
        )
        .await?;
        let empty_future = HashSet::new();
        Self::hydrate_outgoing_entries(
            conn,
            raw_entries,
            &empty_future,
            0,
            &private_feed_member_ids,
            Some(max_total_html_bytes),
        )
        .await
    }
}

fn deduplicate_repair_pairs(
    pairs: &[SyncMembershipRepairPair],
    non_public_feed_ids: &HashSet<String>,
) -> Vec<(String, String)> {
    let mut out = Vec::with_capacity(pairs.len());
    let mut seen: HashSet<(String, String)> = HashSet::with_capacity(pairs.len());
    for pair in pairs {
        let cid = pair.collection_id.trim();
        let eid = pair.entry_id.trim();
        if cid.is_empty()
            || eid.is_empty()
            || cid == UP_NEXT_COLLECTION_ID
            || non_public_feed_ids.contains(cid)
            || non_public_feed_ids.contains(eid)
        {
            continue;
        }
        let key = (cid.to_owned(), eid.to_owned());
        if seen.insert(key.clone()) {
            out.push(key);
        }
    }
    out
}

fn deduplicate_repair_gen_ids(
    gen_ids: &[String],
    non_public_feed_ids: &HashSet<String>,
) -> Vec<String> {
    let mut out = Vec::with_capacity(gen_ids.len());
    let mut seen: HashSet<String> = HashSet::with_capacity(gen_ids.len());
    for raw in gen_ids {
        let gid = raw.trim();
        if gid.is_empty() || gid == UP_NEXT_COLLECTION_ID || non_public_feed_ids.contains(gid) {
            continue;
        }
        if seen.insert(gid.to_owned()) {
            out.push(gid.to_owned());
        }
    }
    out
}

fn collect_repair_merge_targets(
    rows: &[RawSyncEntryRow],
    present_ids: &HashSet<String>,
    non_public_feed_ids: &HashSet<String>,
) -> Vec<String> {
    let mut missing = HashSet::new();
    for row in rows {
        if let Some(target) = row.merged_into_id.as_deref().map(str::trim).filter(|t| {
            !t.is_empty()
                && *t != UP_NEXT_COLLECTION_ID
                && !present_ids.contains(*t)
                && !non_public_feed_ids.contains(*t)
        }) {
            missing.insert(target.to_owned());
        }
    }
    missing.into_iter().collect()
}
