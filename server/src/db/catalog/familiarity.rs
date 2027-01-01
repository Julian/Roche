use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

use roche_core::{
    UtcDateTime,
    album_completion::{
        AlbumCompletionConfig, AlbumConsumptionSummary, AlbumTrackPlay, AlbumTracklistSpec,
        infer_album_completions,
    },
    ranking::{EntryFamiliarity, FAMILIARITY_CACHE_VERSION},
};
use sqlx::{QueryBuilder, Sqlite, SqliteConnection};

use super::CatalogRepo;
use crate::{
    db::{DbResult, WriteTx},
    domain::EntryKind,
    util::clock::now_utc,
};

const FAMILIARITY_CACHE_WRITE_LOCK_TIMEOUT: Duration = Duration::from_millis(75);
const FAMILIARITY_MEMBER_IN_QUERY_THRESHOLD: usize = 1_000;
const FAMILIARITY_INSERT_BATCH_SIZE: usize = 200;

fn cache_scope_for_kind(kind: EntryKind) -> String {
    if kind == EntryKind::Album { "album".to_owned() } else { format!("direct:{}", kind.as_str()) }
}

fn parse_optional_ts_ms(raw: Option<String>) -> Option<i64> {
    let text = raw?;
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    UtcDateTime::parse_sqlite_or_rfc3339(trimmed).map(UtcDateTime::timestamp_millis)
}

/// O(1) single-row PK lookup of the trigger-maintained familiarity clock on `sync_clock`.
async fn compute_source_revision_in_tx(
    conn: &mut SqliteConnection,
    is_album_scope: bool,
) -> DbResult<String> {
    let (restore_epoch, familiarity_version, album_familiarity_version): (i64, i64, i64) =
        sqlx::query_as(
            "SELECT restore_epoch, familiarity_version, album_familiarity_version
             FROM sync_clock
             WHERE id = 1",
        )
        .fetch_one(&mut *conn)
        .await?;
    if is_album_scope {
        Ok(format!("e{restore_epoch}:a{album_familiarity_version}"))
    } else {
        Ok(format!("e{restore_epoch}:f{familiarity_version}"))
    }
}

async fn compute_direct_kind_familiarity_in_tx(
    conn: &mut SqliteConnection,
    kind: EntryKind,
) -> DbResult<HashMap<String, EntryFamiliarity>> {
    let rows: Vec<(String, i64, Option<String>)> = if kind == EntryKind::Song {
        // Group `consumption_log` first via covering index `idx_consumption_log_entry_ts_iso`
        // (zero base-table reads, zero temp B-tree) and probe `entries` once per distinct entry.
        sqlx::query_as(
            "SELECT agg.entry_id, agg.cnt, agg.max_ts
             FROM (
                 SELECT cl.entry_id, COUNT(*) AS cnt, MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)) AS max_ts
                 FROM consumption_log cl
                 WHERE cl.status = 'consumed'
                 GROUP BY cl.entry_id
             ) agg
             CROSS JOIN entries e ON e.id = agg.entry_id
             WHERE e.kind = 'song' AND e.merged_into_id IS NULL",
        )
        .fetch_all(&mut *conn)
        .await?
    } else {
        // Drive from `entries` by `kind` so 200k+ song scrobbles are never touched for non-song
        // kinds (`book`, `movie`, `article`, etc.), reading `consumption_log` purely from the
        // covering index `idx_consumption_log_entry_ts_iso`.
        sqlx::query_as(
            "SELECT e.id, COUNT(*), MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts))
             FROM entries e INDEXED BY idx_entries_kind_lower_title_id
             CROSS JOIN consumption_log cl ON cl.entry_id = e.id
             WHERE e.kind = ? AND e.merged_into_id IS NULL AND cl.status = 'consumed'
             GROUP BY +e.id",
        )
        .bind(kind)
        .fetch_all(&mut *conn)
        .await?
    };

    let mut out = HashMap::with_capacity(rows.len());
    for (entry_id, raw_count, raw_ts) in rows {
        let play_count = u32::try_from(raw_count).unwrap_or(u32::MAX);
        if play_count > 0 {
            out.insert(
                entry_id,
                EntryFamiliarity { play_count, last_consumed_ms: parse_optional_ts_ms(raw_ts) },
            );
        }
    }
    Ok(out)
}

async fn compute_album_familiarity_in_tx(
    conn: &mut SqliteConnection,
) -> DbResult<HashMap<String, EntryFamiliarity>> {
    // 1. Direct `'consumed'` logs on live albums (pure covering index probe on `consumption_log`).
    let direct_rows: Vec<(String, Option<String>)> = sqlx::query_as(
        "SELECT e.id, strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)
         FROM entries e INDEXED BY idx_entries_kind_lower_title_id
         CROSS JOIN consumption_log cl ON cl.entry_id = e.id
         WHERE e.kind = 'album' AND e.merged_into_id IS NULL AND cl.status = 'consumed'",
    )
    .fetch_all(&mut *conn)
    .await?;

    let mut direct_by_album: HashMap<String, Vec<i64>> = HashMap::new();
    let mut undated_direct_by_album: HashMap<String, u32> = HashMap::new();
    for (album_id, raw_ts) in direct_rows {
        if let Some(ts_ms) = parse_optional_ts_ms(raw_ts) {
            direct_by_album.entry(album_id).or_default().push(ts_ms);
        } else {
            let entry = undated_direct_by_album.entry(album_id).or_insert(0);
            *entry = entry.saturating_add(1);
        }
    }

    // 2. Child-song `'consumed'` plays for live albums, using covering index lookups throughout.
    let track_play_rows: Vec<(String, String, Option<String>)> = sqlx::query_as(
        "SELECT ce.collection_id, ce.entry_id, strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)
         FROM entries alb INDEXED BY idx_entries_kind_lower_title_id
         CROSS JOIN collection_entries ce ON ce.collection_id = alb.id
         CROSS JOIN entries s ON s.id = ce.entry_id
         CROSS JOIN consumption_log cl ON cl.entry_id = s.id
         WHERE alb.kind = 'album' AND alb.merged_into_id IS NULL
           AND s.kind = 'song' AND s.merged_into_id IS NULL
           AND cl.status = 'consumed'",
    )
    .fetch_all(&mut *conn)
    .await?;

    let mut plays_by_album: HashMap<String, Vec<AlbumTrackPlay>> = HashMap::new();
    for (album_id, song_id, raw_ts) in track_play_rows {
        if let Some(ts_ms) = parse_optional_ts_ms(raw_ts) {
            plays_by_album
                .entry(album_id)
                .or_default()
                .push(AlbumTrackPlay { track_id: song_id, ts_ms });
        }
    }

    if direct_by_album.is_empty() && undated_direct_by_album.is_empty() && plays_by_album.is_empty()
    {
        return Ok(HashMap::new());
    }

    // 3. Load `(title, metadata_json, linked_child_song_count)` ONLY for albums with activity.
    //    `CROSS JOIN` pins `collection_entries` PK lookup (`collection_id = e.id`) so SQLite never
    //    flips the correlated subquery into an O(active_albums * all_songs) scan.
    let mut active_album_ids: Vec<String> = HashSet::<&str>::from_iter(
        direct_by_album
            .keys()
            .chain(undated_direct_by_album.keys())
            .chain(plays_by_album.keys())
            .map(String::as_str),
    )
    .into_iter()
    .map(ToOwned::to_owned)
    .collect();
    active_album_ids.sort_unstable();

    let album_meta_rows: Vec<(String, String, String, i64)> =
        crate::db::query_util::fetch_chunked_by_ids(
            &mut *conn,
            &active_album_ids,
            "SELECT e.id, e.title, e.metadata_json,
                    (SELECT COUNT(*)
                     FROM collection_entries ce
                     CROSS JOIN entries s ON s.id = ce.entry_id
                     WHERE ce.collection_id = e.id
                       AND s.kind = 'song'
                       AND s.merged_into_id IS NULL)
             FROM entries e
             WHERE e.merged_into_id IS NULL AND e.id IN (",
            ")",
        )
        .await?;

    let cfg = AlbumCompletionConfig::default();
    let mut out = HashMap::with_capacity(album_meta_rows.len());
    for (album_id, title, metadata_json, linked_raw) in album_meta_rows {
        let linked_count = usize::try_from(linked_raw).unwrap_or(0);
        let spec = AlbumTracklistSpec::from_entry_metadata(&title, &metadata_json, linked_count);
        let plays = plays_by_album.get(&album_id).map_or(&[][..], Vec::as_slice);
        let direct = direct_by_album.get(&album_id).map_or(&[][..], Vec::as_slice);
        let undated = undated_direct_by_album.get(&album_id).copied().unwrap_or(0);
        let summary = infer_album_completions(&spec, plays, direct, &cfg);
        let total_count = summary.completion_count.saturating_add(undated);
        if total_count > 0 {
            out.insert(
                album_id,
                EntryFamiliarity {
                    play_count: total_count,
                    last_consumed_ms: summary.last_completion_ms,
                },
            );
        }
    }
    Ok(out)
}

async fn persist_familiarity_scope_in_tx(
    tx: &mut WriteTx<'_>,
    kind: EntryKind,
    scope: &str,
    source_revision: &str,
    entries: &HashMap<String, EntryFamiliarity>,
) -> DbResult<()> {
    sqlx::query("DELETE FROM entry_familiarity_cache WHERE entry_kind = ?")
        .bind(kind.as_str())
        .execute(tx.conn())
        .await?;

    if !entries.is_empty() {
        let rows: Vec<(&str, EntryFamiliarity)> =
            entries.iter().map(|(id, &sig)| (id.as_str(), sig)).collect();
        for chunk in rows.chunks(FAMILIARITY_INSERT_BATCH_SIZE) {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "INSERT INTO entry_familiarity_cache (entry_kind, entry_id, play_count, last_consumed_ms) ",
            );
            qb.push_values(chunk, |mut b, &(entry_id, sig)| {
                b.push_bind(kind.as_str())
                    .push_bind(entry_id)
                    .push_bind(i64::from(sig.play_count))
                    .push_bind(sig.last_consumed_ms);
            });
            qb.push(
                " ON CONFLICT(entry_kind, entry_id) DO UPDATE SET
                    play_count = excluded.play_count,
                    last_consumed_ms = excluded.last_consumed_ms",
            );
            qb.build()
                .persistent(chunk.len() == FAMILIARITY_INSERT_BATCH_SIZE)
                .execute(tx.conn())
                .await?;
        }
    }

    let now_secs = now_utc().timestamp_secs();
    sqlx::query(
        "INSERT INTO entry_familiarity_cache_meta (cache_scope, cache_version, source_revision, updated_at)
         VALUES (?, ?, ?, ?)
         ON CONFLICT(cache_scope) DO UPDATE SET
             cache_version = excluded.cache_version,
             source_revision = excluded.source_revision,
             updated_at = excluded.updated_at",
    )
    .bind(scope)
    .bind(FAMILIARITY_CACHE_VERSION)
    .bind(source_revision)
    .bind(now_secs)
    .execute(tx.conn())
    .await?;

    Ok(())
}

impl CatalogRepo<'_> {
    /// Infers full direct + imputed completion events for a single album entry.
    ///
    /// Reusable across ranking familiarity and any future album-completion UI/diary features.
    pub async fn infer_album_consumption_summary(
        &self,
        album_id: &str,
    ) -> DbResult<AlbumConsumptionSummary> {
        let Some(canon_id) = self.follow_merged_id(album_id).await? else {
            return Ok(AlbumConsumptionSummary::default());
        };
        let mut tx = crate::db::begin_read(self.pool).await?;
        let meta: Option<(String, String, i64)> = sqlx::query_as(
            "SELECT e.title, e.metadata_json,
                    (SELECT COUNT(*)
                     FROM collection_entries ce
                     CROSS JOIN entries s ON s.id = ce.entry_id
                     WHERE ce.collection_id = e.id
                       AND s.kind = 'song'
                       AND s.merged_into_id IS NULL)
             FROM entries e
             WHERE e.id = ? AND e.kind = 'album' AND e.merged_into_id IS NULL",
        )
        .bind(&canon_id)
        .fetch_optional(tx.conn())
        .await?;
        let Some((title, metadata_json, linked_raw)) = meta else {
            tx.commit().await?;
            return Ok(AlbumConsumptionSummary::default());
        };

        let direct_raw: Vec<Option<String>> = sqlx::query_scalar(
            "SELECT strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)
             FROM consumption_log cl
             WHERE cl.entry_id = ? AND cl.status = 'consumed'",
        )
        .bind(&canon_id)
        .fetch_all(tx.conn())
        .await?;
        let direct_ts: Vec<i64> = direct_raw.into_iter().filter_map(parse_optional_ts_ms).collect();

        let track_raw: Vec<(String, Option<String>)> = sqlx::query_as(
            "SELECT ce.entry_id, strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)
             FROM collection_entries ce
             CROSS JOIN entries s ON s.id = ce.entry_id
             CROSS JOIN consumption_log cl ON cl.entry_id = s.id
             WHERE ce.collection_id = ?
               AND s.kind = 'song'
               AND s.merged_into_id IS NULL
               AND cl.status = 'consumed'",
        )
        .bind(&canon_id)
        .fetch_all(tx.conn())
        .await?;
        tx.commit().await?;

        let track_plays: Vec<AlbumTrackPlay> = track_raw
            .into_iter()
            .filter_map(|(track_id, raw_ts)| {
                parse_optional_ts_ms(raw_ts).map(|ts_ms| AlbumTrackPlay { track_id, ts_ms })
            })
            .collect();
        let spec = AlbumTracklistSpec::from_entry_metadata(
            &title,
            &metadata_json,
            usize::try_from(linked_raw).unwrap_or(0),
        );
        Ok(infer_album_completions(
            &spec,
            &track_plays,
            &direct_ts,
            &AlbumCompletionConfig::default(),
        ))
    }

    /// Ensures the local `entry_familiarity_cache` scope for `kind` is fresh for the current
    /// `sync_clock` familiarity version.
    ///
    /// Returns `Ok(None)` on a warm cache hit (caller reads from SQLite), or `Ok(Some(computed))`
    /// on a miss (after best-effort atomic write-back so callers reuse the freshly computed map in
    /// memory without re-reading SQLite).
    async fn ensure_familiarity_scope_fresh(
        &self,
        kind: EntryKind,
    ) -> DbResult<Option<HashMap<String, EntryFamiliarity>>> {
        let scope = cache_scope_for_kind(kind);
        let include_album_version = kind == EntryKind::Album;

        let mut read_tx = crate::db::begin_read(self.pool).await?;
        let current_rev =
            compute_source_revision_in_tx(read_tx.conn(), include_album_version).await?;
        let meta: Option<(i64, String)> = sqlx::query_as(
            "SELECT cache_version, source_revision
             FROM entry_familiarity_cache_meta
             WHERE cache_scope = ?",
        )
        .bind(&scope)
        .fetch_optional(read_tx.conn())
        .await?;
        if let Some((ver, stored_rev)) = meta
            && ver == FAMILIARITY_CACHE_VERSION
            && stored_rev == current_rev
        {
            read_tx.commit().await?;
            return Ok(None);
        }

        let computed = if kind == EntryKind::Album {
            compute_album_familiarity_in_tx(read_tx.conn()).await?
        } else {
            compute_direct_kind_familiarity_in_tx(read_tx.conn(), kind).await?
        };
        read_tx.commit().await?;

        if let Some(mut write_tx) = WriteTx::try_begin_with_timeout(
            self.pool,
            self.write_lock,
            FAMILIARITY_CACHE_WRITE_LOCK_TIMEOUT,
        )
        .await?
        {
            let latest_rev =
                compute_source_revision_in_tx(write_tx.conn(), include_album_version).await?;
            let existing_meta: Option<(i64, String)> = sqlx::query_as(
                "SELECT cache_version, source_revision
                 FROM entry_familiarity_cache_meta
                 WHERE cache_scope = ?",
            )
            .bind(&scope)
            .fetch_optional(write_tx.conn())
            .await?;
            let already_persisted = existing_meta
                .is_some_and(|(ver, rev)| ver == FAMILIARITY_CACHE_VERSION && rev == current_rev);
            if latest_rev == current_rev && !already_persisted {
                persist_familiarity_scope_in_tx(
                    &mut write_tx,
                    kind,
                    &scope,
                    &current_rev,
                    &computed,
                )
                .await?;
                write_tx.commit().await?;
            } else {
                write_tx.rollback().await?;
            }
        }

        Ok(Some(computed))
    }

    async fn resolve_distinct_kinds_for_ids(
        &self,
        member_ids: &[String],
    ) -> DbResult<Vec<EntryKind>> {
        if member_ids.is_empty() {
            return Ok(Vec::new());
        }
        let mut conn = self.pool.acquire().await?;
        let raw_kinds: Vec<EntryKind> = crate::db::query_util::fetch_chunked_scalar_by_ids(
            &mut conn,
            member_ids,
            "SELECT DISTINCT kind FROM entries WHERE merged_into_id IS NULL AND id IN (",
            ")",
        )
        .await?;
        let mut kinds: Vec<EntryKind> = Vec::with_capacity(raw_kinds.len());
        for k in raw_kinds {
            if !kinds.contains(&k) {
                kinds.push(k);
            }
        }
        Ok(kinds)
    }

    /// Loads per-entry familiarity (`play_count`, `last_consumed_ms`) for `member_ids`, lazily
    /// refreshing only the touched kind scope(s) in `entry_familiarity_cache`.
    pub async fn load_familiarity_signals_for_collection(
        &self,
        member_ids: &[String],
        known_kinds: &[EntryKind],
    ) -> DbResult<HashMap<String, EntryFamiliarity>> {
        if member_ids.is_empty() {
            return Ok(HashMap::new());
        }

        let kinds: Vec<EntryKind> = if known_kinds.is_empty() {
            self.resolve_distinct_kinds_for_ids(member_ids).await?
        } else {
            let mut dedup = Vec::with_capacity(known_kinds.len());
            for &k in known_kinds {
                if !dedup.contains(&k) {
                    dedup.push(k);
                }
            }
            dedup
        };
        if kinds.is_empty() {
            return Ok(HashMap::new());
        }

        let mut in_memory_kinds: HashMap<EntryKind, HashMap<String, EntryFamiliarity>> =
            HashMap::new();
        let mut cached_kinds: Vec<EntryKind> = Vec::with_capacity(kinds.len());
        for kind in kinds {
            if let Some(fresh_map) = self.ensure_familiarity_scope_fresh(kind).await? {
                in_memory_kinds.insert(kind, fresh_map);
            } else {
                cached_kinds.push(kind);
            }
        }

        let member_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();
        let mut out: HashMap<String, EntryFamiliarity> = HashMap::new();

        for fresh_map in in_memory_kinds.into_values() {
            for (id, sig) in fresh_map {
                if member_set.contains(id.as_str()) {
                    out.insert(id, sig);
                }
            }
        }

        if cached_kinds.is_empty() {
            return Ok(out);
        }

        let mut tx = crate::db::begin_read(self.pool).await?;
        let mut rows: Vec<(String, i64, Option<i64>)> = Vec::new();
        if member_ids.len() <= FAMILIARITY_MEMBER_IN_QUERY_THRESHOLD {
            for &kind in &cached_kinds {
                let kind_str = kind.as_str();
                let kind_rows: Vec<(String, i64, Option<i64>)> =
                    crate::db::query_util::fetch_chunked_with_builder(
                        tx.conn(),
                        member_ids,
                        |chunk| {
                            let mut qb = QueryBuilder::<Sqlite>::new(
                                "SELECT entry_id, play_count, last_consumed_ms
                                 FROM entry_familiarity_cache
                                 WHERE entry_kind = ",
                            );
                            qb.push_bind(kind_str);
                            qb.push(" AND entry_id IN (");
                            crate::db::query_util::push_bound_id_list(&mut qb, chunk);
                            qb.push(")");
                            qb
                        },
                    )
                    .await?;
                rows.extend(kind_rows);
            }
        } else {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "SELECT entry_id, play_count, last_consumed_ms
                 FROM entry_familiarity_cache
                 WHERE entry_kind IN (",
            );
            {
                let mut sep = qb.separated(", ");
                for kind in &cached_kinds {
                    sep.push_bind(kind.as_str());
                }
            }
            qb.push(")");
            rows = qb.build_query_as().fetch_all(tx.conn()).await?;
        }
        tx.commit().await?;

        for (id, raw_count, last_consumed_ms) in rows {
            if !member_set.contains(id.as_str()) || out.contains_key(&id) {
                continue;
            }
            let play_count = u32::try_from(raw_count).unwrap_or(u32::MAX);
            if play_count > 0 {
                out.insert(id, EntryFamiliarity { play_count, last_consumed_ms });
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use jiff::SignedDuration;

    use crate::{
        db::{Db, UpdateEntryInput, UpsertEntryInput},
        domain::{ConsumptionStatus, EntryKind},
        service::{CatalogService, RankSessionRequest},
        util::clock::now_utc,
    };

    async fn link_child(db: &Db, parent_id: &str, child_id: &str) {
        sqlx::query(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at)
             VALUES (?, ?, ?)",
        )
        .bind(parent_id)
        .bind(child_id)
        .bind(now_utc().to_rfc3339())
        .execute(db.pool())
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn familiarity_cache_reuses_across_comparisons_and_invalidates_on_mutations() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();

        let s1 = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Favorite Track".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let s2 = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "One-Off Track".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();

        let base_ts = now_utc() - SignedDuration::from_hours(48);
        let mut s1_log_ids = Vec::new();
        for i in 0..5i64 {
            let log = repo
                .log_consumption(
                    &s1.id,
                    ConsumptionStatus::Consumed,
                    None,
                    Some(base_ts + SignedDuration::from_hours(i)),
                )
                .await
                .unwrap();
            s1_log_ids.push(log.id);
        }
        repo.log_consumption(&s2.id, ConsumptionStatus::Consumed, None, Some(base_ts))
            .await
            .unwrap();

        let member_ids = vec![s1.id.clone(), s2.id.clone()];
        let first = repo
            .load_familiarity_signals_for_collection(&member_ids, &[EntryKind::Song])
            .await
            .unwrap();
        assert_eq!(first[&s1.id].play_count, 5);
        assert_eq!(first[&s2.id].play_count, 1);

        let rev_before: String = sqlx::query_scalar(
            "SELECT source_revision FROM entry_familiarity_cache_meta WHERE cache_scope = 'direct:song'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();

        // Recording a ranking comparison OR polling an unrelated RSS article must NOT invalidate.
        repo.append_comparison(None, &[vec![s1.id.clone()], vec![s2.id.clone()]], None)
            .await
            .unwrap();
        let _article = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Fresh RSS Article".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let second = repo
            .load_familiarity_signals_for_collection(&member_ids, &[EntryKind::Song])
            .await
            .unwrap();
        assert_eq!(second, first);
        let rev_after_unrelated: String = sqlx::query_scalar(
            "SELECT source_revision FROM entry_familiarity_cache_meta WHERE cache_scope = 'direct:song'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(rev_after_unrelated, rev_before);

        // 1. New consumption log invalidates and increments play_count.
        let newer_ts = now_utc() - SignedDuration::from_hours(1);
        repo.log_consumption(&s1.id, ConsumptionStatus::Consumed, None, Some(newer_ts))
            .await
            .unwrap();
        let third = repo
            .load_familiarity_signals_for_collection(&member_ids, &[EntryKind::Song])
            .await
            .unwrap();
        assert_eq!(third[&s1.id].play_count, 6);
        assert_eq!(third[&s1.id].last_consumed_ms, Some(newer_ts.timestamp_millis()));

        // 2. Deleting a log invalidates and decrements play_count.
        sqlx::query("DELETE FROM consumption_log WHERE id = ?")
            .bind(&s1_log_ids[0])
            .execute(db.pool())
            .await
            .unwrap();
        let fourth = repo
            .load_familiarity_signals_for_collection(&member_ids, &[EntryKind::Song])
            .await
            .unwrap();
        assert_eq!(fourth[&s1.id].play_count, 5);

        // 3. Updating status from `'consumed'` to `'abandoned'` invalidates and decrements.
        sqlx::query("UPDATE consumption_log SET status = 'abandoned' WHERE id = ?")
            .bind(&s1_log_ids[1])
            .execute(db.pool())
            .await
            .unwrap();
        let fifth = repo
            .load_familiarity_signals_for_collection(&member_ids, &[EntryKind::Song])
            .await
            .unwrap();
        assert_eq!(fifth[&s1.id].play_count, 4);
    }

    #[tokio::test]
    async fn kind_change_does_not_leak_stale_album_familiarity_into_book_scope() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();
        let now = now_utc();

        // Create an album with 4 tracks and 3 child song plays (1 imputed completion, 0 direct).
        let entry = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Initially Album".to_owned(),
                metadata: Some(serde_json::json!({
                    "tracks": [{"title":"T1"},{"title":"T2"},{"title":"T3"},{"title":"T4"}]
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        for t in 0..3i64 {
            let song = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: format!("Track {t}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &entry.id, &song.id).await;
            repo.log_consumption(
                &song.id,
                ConsumptionStatus::Consumed,
                None,
                Some(now - SignedDuration::from_mins(20 - t * 4)),
            )
            .await
            .unwrap();
        }

        // Warm album cache -> entry has imputed play_count = 1 under entry_kind = 'album'.
        let as_album = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&entry.id),
                &[EntryKind::Album],
            )
            .await
            .unwrap();
        assert_eq!(as_album[&entry.id].play_count, 1);

        // Change entry.kind to Book (zero direct logs) -> loading Books must NOT return stale
        // album familiarity even on the <= 1_000 small-collection path.
        repo.update_entry(
            &entry.id,
            &UpdateEntryInput { kind: Some(EntryKind::Book), ..UpdateEntryInput::default() },
        )
        .await
        .unwrap();
        let as_book = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&entry.id),
                &[EntryKind::Book],
            )
            .await
            .unwrap();
        assert!(
            !as_book.contains_key(&entry.id),
            "changing kind from album to book must not leak stale album familiarity: {as_book:?}"
        );
    }

    #[tokio::test]
    async fn busy_write_lock_falls_back_in_memory_without_stalling() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();
        let s1 = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Song),
                title: "Busy Lock Song".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(&s1.id, ConsumptionStatus::Consumed, None, Some(now_utc()))
            .await
            .unwrap();

        // Hold the DB write lock so cache persistence times out after 75ms and falls back.
        let held_tx = db.begin_write().await.unwrap();
        let signals = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&s1.id),
                &[EntryKind::Song],
            )
            .await
            .unwrap();
        assert_eq!(signals[&s1.id].play_count, 1);
        held_tx.rollback().await.unwrap();

        let meta_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM entry_familiarity_cache_meta WHERE cache_scope = 'direct:song'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(meta_count, 0, "busy write lock should skip persistence rather than block");
    }

    #[tokio::test]
    async fn familiarity_queries_use_indexed_plans_before_and_after_analyze() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();

        // Seed skewed RSS-feed fanout so `ANALYZE` reflects production table skew.
        let feed = repo
            .create_manual_collection(
                "Big Feed",
                None,
                crate::domain::CollectionRole::List,
                None,
                None,
            )
            .await
            .unwrap();
        for i in 0..80 {
            let art = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Article),
                    title: format!("Art {i}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &feed.id, &art.id).await;
        }
        let alb = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Plan Test LP".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        for i in 0..10 {
            let song = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: format!("Song {i}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &alb.id, &song.id).await;
            repo.log_consumption(&song.id, ConsumptionStatus::Consumed, None, Some(now_utc()))
                .await
                .unwrap();
        }

        let check_plans = |phase: &str, song_plan: &[String], album_meta_plan: &[String]| {
            let song_joined = song_plan.join(" | ");
            assert!(
                song_joined.contains("CO-ROUTINE agg")
                    && song_joined.contains("idx_consumption_log_entry_ts_iso"),
                "{phase}: song query must stream via idx_consumption_log_entry_ts_iso, got: {song_joined}"
            );
            assert!(
                !song_joined.contains("TEMP B-TREE"),
                "{phase}: song query must not use temp B-tree, got: {song_joined}"
            );
            let alb_joined = album_meta_plan.join(" | ");
            assert!(
                alb_joined.contains("SEARCH ce USING PRIMARY KEY (collection_id=?)"),
                "{phase}: album metadata subquery must drive from ce PK, got: {alb_joined}"
            );
        };

        for phase in ["pre-ANALYZE", "post-ANALYZE"] {
            if phase == "post-ANALYZE" {
                sqlx::query("ANALYZE").execute(db.pool()).await.unwrap();
            }
            let song_rows: Vec<(i64, i64, i64, String)> = sqlx::query_as(
                "EXPLAIN QUERY PLAN
                 SELECT agg.entry_id, agg.cnt, agg.max_ts
                 FROM (
                     SELECT cl.entry_id, COUNT(*) AS cnt, MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)) AS max_ts
                     FROM consumption_log cl
                     WHERE cl.status = 'consumed'
                     GROUP BY cl.entry_id
                 ) agg
                 CROSS JOIN entries e ON e.id = agg.entry_id
                 WHERE e.kind = 'song' AND e.merged_into_id IS NULL",
            )
            .fetch_all(db.pool())
            .await
            .unwrap();
            let song_plan: Vec<String> = song_rows.into_iter().map(|r| r.3).collect();

            let alb_rows: Vec<(i64, i64, i64, String)> = sqlx::query_as(
                "EXPLAIN QUERY PLAN
                 SELECT e.id, e.title, e.metadata_json,
                        (SELECT COUNT(*)
                         FROM collection_entries ce
                         CROSS JOIN entries s ON s.id = ce.entry_id
                         WHERE ce.collection_id = e.id
                           AND s.kind = 'song'
                           AND s.merged_into_id IS NULL)
                 FROM entries e
                 WHERE e.merged_into_id IS NULL AND e.id = ?",
            )
            .bind(&alb.id)
            .fetch_all(db.pool())
            .await
            .unwrap();
            let alb_plan: Vec<String> = alb_rows.into_iter().map(|r| r.3).collect();
            check_plans(phase, &song_plan, &alb_plan);
        }
    }

    #[tokio::test]
    async fn album_familiarity_imputes_completions_from_child_songs_and_guides_ranking() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();
        let service = CatalogService::new(&db);

        let now = now_utc();
        let recent = now - SignedDuration::from_hours(4);
        let old = now - SignedDuration::from_hours(24 * 600);

        let mut cal_ids = Vec::new();
        for i in 0..6 {
            let alb = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Album),
                    title: format!("Calibrated Album {i}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            repo.log_consumption(&alb.id, ConsumptionStatus::Consumed, None, Some(old))
                .await
                .unwrap();
            cal_ids.push(alb.id);
        }
        let cal_tiers: Vec<Vec<String>> = cal_ids.iter().map(|id| vec![id.clone()]).collect();
        repo.append_comparison(None, &cal_tiers, None).await.unwrap();

        let deep_album = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Deeply Played LP".to_owned(),
                metadata: Some(serde_json::json!({
                    "tracks": [
                        {"title": "T1"},
                        {"title": "T2"},
                        {"title": "T3"},
                        {"title": "T4"}
                    ]
                })),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        for t in 0..3i64 {
            let song = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: format!("Deep Track {t}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &deep_album.id, &song.id).await;
            repo.log_consumption(
                &song.id,
                ConsumptionStatus::Consumed,
                None,
                Some(old + SignedDuration::from_mins(t * 4)),
            )
            .await
            .unwrap();
            repo.log_consumption(
                &song.id,
                ConsumptionStatus::Consumed,
                None,
                Some(recent + SignedDuration::from_mins(t * 4)),
            )
            .await
            .unwrap();
        }

        for a in 0..25 {
            let alb = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Album),
                    title: format!("Shuffle Only Album {a}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            let hit = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: format!("Shuffle Hit {a}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &alb.id, &hit.id).await;
            for r in 0..10i64 {
                repo.log_consumption(
                    &hit.id,
                    ConsumptionStatus::Consumed,
                    None,
                    Some(recent + SignedDuration::from_mins(r * 3)),
                )
                .await
                .unwrap();
            }
        }

        let summary = repo.infer_album_consumption_summary(&deep_album.id).await.unwrap();
        assert_eq!(summary.completion_count, 2);
        assert!(summary.completions.iter().all(|c| !c.is_direct_log));

        let mut deep_hits = 0usize;
        for trial in 0..25usize {
            let session = service
                .prepare_rank_session(
                    &RankSessionRequest {
                        slug_or_id: "albums",
                        want: false,
                        kind: None,
                        effective_k: 5,
                        round: 2 + trial * 3,
                        max_rounds: 12,
                        min_rounds: 0,
                        random: false,
                        skip_count: 0,
                        done: false,
                        focus_id: None,
                        excluded_tokens: None,
                        session_faced_tokens: None,
                    },
                    |id| id,
                    |_| false,
                )
                .await
                .unwrap();
            if session.cluster.priority_ids.first().map(String::as_str)
                == Some(deep_album.id.as_str())
            {
                deep_hits += 1;
            }
        }
        assert!(
            deep_hits >= 15,
            "expected album with imputed completions to dominate backlog over 25 single-track shuffle albums, got {deep_hits}/25"
        );
    }

    #[tokio::test]
    async fn album_cache_is_decoupled_from_article_finishes_and_invalidates_on_enrichment_and_merge()
     {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let repo = db.catalog();
        let now = now_utc();

        // Create an unenriched album with 3 played tracks (0 completions under unenriched floor 6->4).
        let alb = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Enrichable Album".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        let dup_alb = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Album),
                title: "Duplicate Album".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        for t in 0..3i64 {
            let song = repo
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Song),
                    title: format!("T{t}"),
                    ..UpsertEntryInput::default()
                })
                .await
                .unwrap();
            link_child(&db, &alb.id, &song.id).await;
            repo.log_consumption(
                &song.id,
                ConsumptionStatus::Consumed,
                None,
                Some(now - SignedDuration::from_mins(15 - t * 4)),
            )
            .await
            .unwrap();
        }

        let initial = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&alb.id),
                &[EntryKind::Album],
            )
            .await
            .unwrap();
        assert!(!initial.contains_key(&alb.id));
        let alb_rev_before: String = sqlx::query_scalar(
            "SELECT source_revision FROM entry_familiarity_cache_meta WHERE cache_scope = 'album'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();

        // Finishing an RSS article must NOT invalidate the album cache revision.
        let article = repo
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Article),
                title: "Finished Article".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .unwrap();
        repo.log_consumption(&article.id, ConsumptionStatus::Consumed, None, Some(now))
            .await
            .unwrap();
        let _ = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&alb.id),
                &[EntryKind::Album],
            )
            .await
            .unwrap();
        let alb_rev_after_article: String = sqlx::query_scalar(
            "SELECT source_revision FROM entry_familiarity_cache_meta WHERE cache_scope = 'album'",
        )
        .fetch_one(db.pool())
        .await
        .unwrap();
        assert_eq!(
            alb_rev_after_article, alb_rev_before,
            "finishing an article must not invalidate album_familiarity_version"
        );

        // Enriching album metadata_json with a 4-track list lowers threshold to 3 -> invalidates
        // album cache via `entries_album_meta_familiarity_au` and yields 1 imputed completion.
        sqlx::query("UPDATE entries SET metadata_json = ? WHERE id = ?")
            .bind(r#"{"tracks":[{"title":"1"},{"title":"2"},{"title":"3"},{"title":"4"}]}"#)
            .bind(&alb.id)
            .execute(db.pool())
            .await
            .unwrap();
        let after_enrich = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&alb.id),
                &[EntryKind::Album],
            )
            .await
            .unwrap();
        assert_eq!(after_enrich[&alb.id].play_count, 1);

        // Merging a duplicate album with a direct consumption log invalidates album cache too.
        repo.log_consumption(
            &dup_alb.id,
            ConsumptionStatus::Consumed,
            None,
            Some(now - SignedDuration::from_hours(48)),
        )
        .await
        .unwrap();
        let _ = repo.merge_entries(&dup_alb.id, &alb.id).await.unwrap();
        let after_merge = repo
            .load_familiarity_signals_for_collection(
                std::slice::from_ref(&alb.id),
                &[EntryKind::Album],
            )
            .await
            .unwrap();
        assert_eq!(after_merge[&alb.id].play_count, 2);
    }
}
